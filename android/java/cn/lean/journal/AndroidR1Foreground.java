package cn.lean.journal;

import java.util.*;
import java.time.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import java.util.concurrent.atomic.AtomicBoolean;

/** Native-only, foreground receive coordinator. Cannot call a ledger write route. */
final class AndroidR1Foreground implements AutoCloseable {
    static final class Binding {
        final String owner,restoreEpoch;
        Binding(String owner,String restoreEpoch){
            if(owner==null||!owner.matches("[A-Za-z0-9_-]{1,160}")||restoreEpoch==null||restoreEpoch.isEmpty())
                throw new IllegalArgumentException("established local binding required");
            this.owner=owner;this.restoreEpoch=restoreEpoch;
        }
        @Override public boolean equals(Object x){return x instanceof Binding&&owner.equals(((Binding)x).owner)&&restoreEpoch.equals(((Binding)x).restoreEpoch);}
        @Override public int hashCode(){return Objects.hash(owner,restoreEpoch);}
    }
    static final class Notice {
        enum Code { APPLIED, CANDIDATE, CURRENT, EXPIRED, REVIEW, LOCAL_PENDING, OFFLINE, REJECTED, NO_SESSION }
        final Code code;
        final long revision;
        final int added;
        final String offerId;
        Notice(Code code,long revision,int added){this(code,revision,added,null);}
        final int retainedConflicts;
        Notice(Code code,long revision,int added,String id){this(code,revision,added,id,0);}
        Notice(Code code,long revision,int added,String id,int pending){
            this.code=code;this.revision=revision;this.added=added;offerId=id;retainedConflicts=pending;
        }
        static Notice of(Code code,long revision){return new Notice(code,revision,0);}
    }
    interface Receiver {
        /** Atomic local CAS; check genuine baseline, dirty renderer, queue, owner and recovery scope. */
        Notice observe(Binding binding,AndroidR1Transport.Ledger remote) throws Exception;
    }
    interface TimedReceiver extends Receiver {
        Notice observe(Binding binding,AndroidR1Transport.Ledger remote,Instant readStarted)throws Exception;
        default Notice observeAndResume(Binding scope,AndroidR1Transport.Ledger data,Instant started,boolean opening)throws Exception{
            return observe(scope,data,started);
        }
    }
    private final Object lock=new Object();
    private final Clock clock;
    private final long pollMillis;
    private final NativeSessionAuthority authority;
    private final AndroidR1Transport r1;
    private final Receiver receiver;
    private final Consumer<Notice> ui;
    private final ScheduledExecutorService reads;
    private final ExecutorService events, closing;
    private Binding foreground,seenScope;
    private Run run;
    private boolean network,stopped;
    private long observed=-1;
    private Map<String,Object> observedDocument;
    private static final class Run {
        final Binding binding;
        boolean reading, opening;
        int failures, streamFailures, lagRetries;
        long hint=-1, serial, restartDelay, lastResume;
        ScheduledFuture<?> work;
        Future<?> eventWork;
        StreamCap stream;
        Run(Binding binding){this.binding=binding;}
    }
    private static final class StreamCap {
        final AndroidR1Transport.WakeStream wire;
        final AtomicBoolean closed=new AtomicBoolean();
        StreamCap(AndroidR1Transport.WakeStream wire){this.wire=wire;}
        void close(){if(closed.compareAndSet(false,true))wire.close();}
    }
    AndroidR1Foreground(NativeSessionAuthority authority,AndroidR1Transport r1,Receiver receiver,Consumer<Notice> ui){
        this(authority,r1,receiver,ui,Clock.systemUTC());
    }
    AndroidR1Foreground(NativeSessionAuthority authority,AndroidR1Transport r1,Receiver receiver,Consumer<Notice> ui,Clock clock){
        this(authority,r1,receiver,ui,clock,12000);
    }
    AndroidR1Foreground(NativeSessionAuthority authority,AndroidR1Transport r1,Receiver receiver,Consumer<Notice> ui,Clock clock,long pollMillis){
        this.pollMillis=pollMillis;
        this.authority=Objects.requireNonNull(authority);this.r1=Objects.requireNonNull(r1);
        this.clock=Objects.requireNonNull(clock);
        this.receiver=Objects.requireNonNull(receiver);this.ui=Objects.requireNonNull(ui);
        reads=Executors.newSingleThreadScheduledExecutor(worker("lean-r1-read"));
        events=Executors.newSingleThreadExecutor(worker("lean-r1-events"));
        closing=Executors.newSingleThreadExecutor(worker("lean-r1-close"));
    }
    private static ThreadFactory worker(String name){
        return body->{Thread thread=new Thread(body,name);thread.setDaemon(true);return thread;};
    }
    /** Call only from trusted native owner/recovery scope, not from JavaScript. */
    void foreground(Binding binding){
        Objects.requireNonNull(binding);
        synchronized(lock){
            if(stopped)return;
            if(binding.equals(foreground))return;
            stopLocked();foreground=binding;
            if(!binding.equals(seenScope)){observed=-1;observedDocument=null;seenScope=binding;}
            startLocked();
        }
    }
    /** Trusted transport availability. Repeated events are no-ops; true after false always reads. */
    void networkValidated(boolean usable){
        synchronized(lock){
            if(stopped||network==usable)return;
            network=usable;
            if(!usable)stopLocked();else startLocked();
        }
    }
    /** Trigger only after a native login/refresh succeeded, never from SSE or failed read. */
    void identityReady(Binding binding){
        synchronized(lock){
            if(stopped||!binding.equals(foreground))return;
            stopLocked();startLocked();
        }
    }
    void background(){
        synchronized(lock){foreground=null;stopLocked();}
    }
    /** Call before sign-out/binding loss, and on explicit cancel. */
    void invalidateBinding(){
        synchronized(lock){foreground=null;seenScope=null;observed=-1;observedDocument=null;stopLocked();}
    }
    private void startLocked(){
        if(network&&foreground!=null&&run==null){
            run=new Run(foreground);scheduleLocked(run,0);
        }
    }
    private void stopLocked(){
        Run old=run;run=null;
        if(old==null)return;
        if(old.work!=null)old.work.cancel(true);
        if(old.eventWork!=null)old.eventWork.cancel(true);
        StreamCap oldStream=old.stream;old.stream=null;
        // Do not let a potentially blocking platform body close occupy the UI or state lock.
        if(oldStream!=null)closing.execute(oldStream::close);
    }
    private boolean active(Run item){synchronized(lock){return run==item&&!stopped;}}
    private void scheduleLocked(Run item,long delay){
        if(run!=item||stopped||item.reading)return;
        if(item.work!=null&&!item.work.isDone()){
            if(delay>0&&item.work.getDelay(TimeUnit.MILLISECONDS)<=delay)return;
            item.work.cancel(false);
        }
        final long serial=++item.serial;
        item.work=reads.schedule(()->pull(item,serial,delay>0),delay,TimeUnit.MILLISECONDS);
    }
    private void pull(Run item,long serial,boolean scheduledRetry){
        final long floor;
        synchronized(lock){
            if(run!=item||stopped||item.reading||serial!=item.serial)return;
            item.work=null;item.reading=true;
            floor=Math.max(0,Math.max(observed,item.hint));
        }
        NativeSessionAuthority.Lease lease=null;
        long fetched=-1;
        boolean retry=false;
        long lagDelay=0;
        try{
            if(!active(item))return;
            lease=authority.leaseForBoundRead(item.binding.owner);
            if(!active(item))return;
            if(lease==null){publishPassive(item,Notice.Code.NO_SESSION);return;}
            final AndroidR1Transport.Verified proof=scopedRead(item,lease,s->{
                if(!active(item))throw stale();
                try{return r1.verify(AndroidR1Transport.fromBoundSession(s.owner,s.token,s.expires),item.binding.owner);}
                catch(AndroidR1Transport.Failure e){throw mapped(e,true);}
            });
            if(!active(item))return;
            final Instant began=clock.instant();
            final AndroidR1Transport.Ledger remote=scopedRead(item,lease,s->{
                if(!active(item))throw stale();
                try{return r1.get(proof,floor);}
                catch(AndroidR1Transport.Failure e){throw mapped(e,false);}
            });
            fetched=remote.revision;
            final NativeSessionAuthority.Lease current=lease;
            authority.apply(lease,()->{
                synchronized(lock){
                    if(run!=item||!item.binding.owner.equals(current.owner)||remote.revision<item.hint)return;
                    if(observed==remote.revision&&!Objects.equals(observedDocument,remote.data())){
                        ui.accept(Notice.of(Notice.Code.REVIEW,remote.revision));return;
                    }
                    observed=remote.revision;observedDocument=remote.data();item.failures=0;item.lagRetries=0;
                    Notice data;
                    try{
                        if(receiver instanceof TimedReceiver){
                            TimedReceiver timed=(TimedReceiver)receiver;
                            long now=System.nanoTime();
                            if(scheduledRetry||!item.opening&&item.stream==null||
                               now-item.lastResume>=TimeUnit.MILLISECONDS.toNanos(pollMillis)){
                                item.lastResume=now;
                                data=timed.observeAndResume(item.binding,remote,began,!item.opening&&item.stream==null);
                            }else data=timed.observe(item.binding,remote,began);
                        }else data=receiver.observe(item.binding,remote);
                    }catch(Exception failed){data=Notice.of(Notice.Code.REVIEW,remote.revision);}
                    ui.accept(data);
                    if(!item.opening&&item.stream==null){
                        item.opening=true;item.restartDelay=0;
                        item.eventWork=events.submit(()->stream(item,current,proof,remote.revision));
                    }
                }
            });
        }catch(NativeSessionAuthority.Failure f){
            if(f.kind==NativeSessionAuthority.Kind.STALE)return;
            // SSE hint ahead of the GET (read-your-writes lag): the GET
            // revision is below the hinted floor and transport reports
            // PROTOCOL/UNKNOWN. Retry on a short backoff instead of
            // parking until the safety poll; bounded so a genuinely
            // malformed response still surfaces as REVIEW.
            synchronized(lock){
                if(run==item&&f.kind==NativeSessionAuthority.Kind.UNKNOWN&&
                   floor>Math.max(observed,fetched)&&item.lagRetries<6){
                    lagDelay=Math.min(4000L,500L<<item.lagRetries++);
                    retry=true;
                }
            }
            if(retry)return;
            if(f.kind==NativeSessionAuthority.Kind.BUSY){retry=true;return;}
            if(f.kind==NativeSessionAuthority.Kind.UNAUTHORIZED||f.kind==NativeSessionAuthority.Kind.WRONG_OWNER)
                expire(item);
            else if(f.kind==NativeSessionAuthority.Kind.OFFLINE){publishPassive(item,Notice.Code.OFFLINE);retry=true;}
            else publishPassive(item,Notice.Code.REVIEW);
        }finally{
            synchronized(lock){
                item.reading=false;
                if(run==item&&retry&&lagDelay>0)scheduleLocked(item,lagDelay);
                else if(run==item&&retry)scheduleLocked(item,backoff(item));
                else if(run==item&&fetched>=0&&item.hint>fetched)scheduleLocked(item,0);
                else if(run==item&&item.restartDelay>0)scheduleLocked(item,item.restartDelay);
                // A connected stream can silently miss a change. Keep one
                // foreground safety read even after a stale/failed callback.
                else if(run==item)scheduleLocked(item,item.stream==null?Math.min(4000L,pollMillis):pollMillis);
            }
        }
    }
    private <T>T scopedRead(Run item,NativeSessionAuthority.Lease lease,NativeSessionAuthority.NativeRead<T> action)
            throws NativeSessionAuthority.Failure{
        final NativeSessionAuthority.Failure[] delayed={null};
        T result=authority.read(lease,session->{
            if(!active(item))throw stale();
            try{return action.read(session);}
            catch(NativeSessionAuthority.Failure f){delayed[0]=f;return null;}
        });
        if(delayed[0]!=null){
            final NativeSessionAuthority.Failure[] current={null};
            // Deliberately deliver a rejecting auth result only while both
            // authority and this network/lifecycle generation still match.
            authority.apply(lease,()->{
                synchronized(lock){
                    if(run!=item)return;
                    try{authority.read(lease,unused->{throw delayed[0];});}
                    catch(NativeSessionAuthority.Failure f){current[0]=f;}
                }
            });
            if(current[0]==null)throw stale();
            throw current[0];
        }
        if(!active(item))throw stale();
        return result;
    }
    private static long backoff(Run a){return Math.min(30000,750L<<Math.min(6,a.failures++));}
    private void stream(Run item,NativeSessionAuthority.Lease lease,AndroidR1Transport.Verified proof,long after){
        final StreamCap[] opened={null};
        StreamCap connected=null;
        boolean retry=false;
        try{
            if(!active(item))return;
            connected=scopedRead(item,lease,s->{
                if(!active(item))throw stale();
                try{return opened[0]=new StreamCap(r1.openEvents(proof,after));}
                catch(AndroidR1Transport.Failure e){throw mapped(e,false);}
            });
            synchronized(lock){
                if(run!=item)return;
                item.stream=connected;
            }
            final StreamCap stream=connected;
            while(active(item)){
                Long revision=scopedRead(item,lease,s->{
                    try{return stream.wire.nextRevision();}
                    catch(AndroidR1Transport.Failure e){throw mapped(e,false);}
                });
                if(revision==null){retry=true;return;}
                authority.apply(lease,()->{
                    synchronized(lock){
                        if(run==item)item.streamFailures=0;
                        if(run==item&&revision>Math.max(observed,item.hint)){
                            item.hint=revision;
                            scheduleLocked(item,0);
                        }
                    }
                });
            }
        }catch(NativeSessionAuthority.Failure f){
            if(f.kind==NativeSessionAuthority.Kind.UNAUTHORIZED||f.kind==NativeSessionAuthority.Kind.WRONG_OWNER)expire(item);
            else retry=true;
        }finally{
            // Even when authority.read discarded its successful return after a
            // binding change, the connection opened inside it must be closed.
            if(opened[0]!=null)opened[0].close();
            synchronized(lock){
                item.opening=false;item.stream=null;
                if(run==item&&retry){
                    // A successful data GET alone does not prove the event stream recovered.
                    item.restartDelay=Math.min(4000L,750L<<Math.min(3,item.streamFailures++));
                    scheduleLocked(item,item.restartDelay);
                }
            }
        }
    }
    private void expire(Run item){
        synchronized(lock){
            if(run!=item)return;
            ui.accept(Notice.of(Notice.Code.REJECTED,-1));
            stopLocked(); // no automatic restore after rejected identity
        }
    }
    private void publishPassive(Run item,Notice.Code code){
        synchronized(lock){if(run==item)ui.accept(Notice.of(code,-1));}
    }
    private static NativeSessionAuthority.Failure stale(){return new NativeSessionAuthority.Failure(NativeSessionAuthority.Kind.STALE);}
    private static NativeSessionAuthority.Failure mapped(AndroidR1Transport.Failure f,boolean identity){
        if(identity&&f.problem==AndroidR1Transport.Problem.PROTOCOL)
            return new NativeSessionAuthority.Failure(NativeSessionAuthority.Kind.WRONG_OWNER);
        return AndroidR1Wiring.fault(f);
    }
    @Override public void close(){
        synchronized(lock){
            if(stopped)return;
            stopLocked();stopped=true;foreground=null;seenScope=null;observed=-1;observedDocument=null;
        }
        reads.shutdownNow();events.shutdownNow();closing.shutdown();
    }
}
