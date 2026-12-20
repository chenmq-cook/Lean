package cn.lean.journal;

import java.io.File;
import java.time.*;
import java.util.*;

/** Stage authenticated receive; only the current local UI stack can consume the exact proof. */
final class NativeForegroundOffers implements AndroidR1Foreground.TimedReceiver {
    private final NativeSessionAuthority authority;
    private final Journal journal;
    private final Clock clock;
    private final ConfirmedForegroundBase store;
    private final ThreadLocal<Offer> applying=new ThreadLocal<>();
    private Offer staged;
    private AndroidR1Foreground.Binding binding;
    private long foregroundEpoch;
    private boolean usable;
    static final class Offer {
        final String token=UUID.randomUUID().toString();
        final long viewEpoch;
        final long expires=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(60);
        final AndroidR1Foreground.Binding binding;
        final NativeSessionAuthority.LocalEditScope nativeScope;
        final AndroidR1Transport.Ledger remote;
        final Instant readStarted;
        Offer(long viewEpoch,AndroidR1Foreground.Binding binding,NativeSessionAuthority.LocalEditScope nativeScope,
              AndroidR1Transport.Ledger remote,Instant readStarted){
            this.viewEpoch=viewEpoch;this.binding=binding;this.nativeScope=nativeScope;this.remote=remote;this.readStarted=readStarted;
        }
    }
    static final class Accepted {
        final AndroidR1Foreground.Notice notice;
        final Object local;
        Accepted(AndroidR1Foreground.Notice n,Object local){notice=n;this.local=local;}
    }
    NativeForegroundOffers(NativeSessionAuthority auth,Journal journal,File privateMeta,SessionSignOutFence.DirectorySync sync,Clock clock){
        this.authority=auth;this.journal=journal;this.clock=Objects.requireNonNull(clock);
        this.store=new ConfirmedForegroundBase(journal,privateMeta,sync,(scope,commit)->{
            final Offer one=applying.get();
            synchronized(this){
                if(one==null||!one.binding.equals(scope)||!validScope(one))return review(-1);
                return commit.apply();
            }
        },clock);
    }
    ConfirmedForegroundBase.Adoption firstConnection(AndroidR1Transport wire,String user,char[] secret,boolean resume,String expectedOwner){
        return store.firstConnection(authority,wire,user,secret,resume,expectedOwner);
    }
    ConfirmedForegroundBase.Adoption firstConnection(AndroidR1Transport wire,String user,char[] secret,boolean resume,
        String expectedOwner,java.util.function.BooleanSupplier current){
        return store.firstConnection(authority,wire,user,secret,resume,expectedOwner,current);
    }
    String restoreEpoch(){return store.epoch();}
    ConfirmedForegroundBase.HeadSnapshot confirmedHead(String owner){
        String epoch=restoreEpoch();
        return owner==null||epoch==null?null:
            store.confirmedHead(new AndroidR1Foreground.Binding(owner,epoch));
    }
    boolean acceptsAuthenticatedProof(AndroidR1Foreground.Binding scope,AndroidR1Transport.Ledger read){
        return store.acceptsAuthenticatedProof(scope,read);
    }
    boolean initialAnchorViable(String owner){
        String restore=restoreEpoch();
        return owner!=null&&restore!=null&&store.anchorViable(new AndroidR1Foreground.Binding(owner,restore));
    }
    ConfirmedForegroundBase.LocalWriteWitness pinScopedRecord(String owner,byte[] before,String table,String id,Map<String,Object> fields,Map<String,Object> template)throws Exception{
        String epoch=restoreEpoch();
        return owner==null||epoch==null?null:store.pinExplicitRecord(authority,new AndroidR1Foreground.Binding(owner,epoch),before,table,id,fields,template);
    }
    ConfirmedForegroundBase.LocalWriteWitness pinScopedFavorite(FavoriteStringTicket.Ticket ticket,FavoriteStringTicket.Scope clicked)throws Exception{
        String epoch=restoreEpoch();
        if(clicked==null||epoch==null||!epoch.equals(clicked.restore))return null;
        return store.pinFavoriteAppend(authority,new AndroidR1Foreground.Binding(clicked.owner,epoch),ticket,clicked);
    }
    boolean attestScopedTemplate(ConfirmedForegroundBase.LocalWriteWitness proof)throws Exception{
        return store.attestCommittedLocalTemplate(proof);
    }
    boolean recheckScopedWrite(ConfirmedForegroundBase.LocalWriteWitness proof,AndroidR1Transport wire,
                                  java.util.function.BooleanSupplier live)throws Exception{
        return store.advanceKnownNativeWrite(proof,wire,live);
    }
    private volatile NativeQuickReview.Prompt confirmed;
    private NativeQuickReview.Prompt preview;
    private long reviewEpoch;
    private synchronized void invalidateReview(){++reviewEpoch;preview=null;confirmed=null;approvedWindow=null;}
    private synchronized boolean validReview(NativeQuickReview.Prompt p){
        return p!=null&&usable&&p.scope.equals(binding)&&System.nanoTime()-p.timeout<0&&
            (staged==null||staged.remote.revision<p.remote.revision||staged.remote.revision==p.remote.revision&&
                VerifiedBatch.same(staged.remote.data(),p.remote.data()));
    }
    private volatile java.util.function.BooleanSupplier approvedWindow;
    NativeQuickReview.Prompt openReview(AndroidR1Transport wire,String day,String id,java.util.function.BooleanSupplier live)throws Exception{
        final long generation;
        synchronized(this){invalidateReview();generation=reviewEpoch;}
        NativeSessionAuthority.Lease lease=authority.lease();
        AndroidR1Foreground.Binding scope=new AndroidR1Foreground.Binding(lease.owner,restoreEpoch());
        AndroidR1Transport.Ledger remote=NativeQuickReview.get(authority,wire,lease,live);
        NativeQuickReview.Prompt p=store.inspectReview(scope,lease,remote,day,id);
        authority.apply(lease,()->{});
        synchronized(this){
            if(!live.getAsBoolean()||reviewEpoch!=generation||!validReview(p))throw new java.io.IOException("请重新核对。");
            preview=p;return p;
        }
    }
    boolean confirmReview(AndroidR1Transport wire,NativeQuickReview.Prompt p,java.util.function.BooleanSupplier live)throws Exception{
        final long generation;
        synchronized(this){
            if(preview!=p||!validReview(p)||!live.getAsBoolean())return false;
            preview=null;generation=reviewEpoch;
        }
        AndroidR1Transport.Ledger remote=NativeQuickReview.get(authority,wire,p.lease,live);
        if(p.remote.revision!=remote.revision||!VerifiedBatch.same(p.remote.data(),remote.data()))return false;
        authority.apply(p.lease,()->{
            synchronized(this){
                if(reviewEpoch==generation&&validReview(p)&&live.getAsBoolean()){approvedWindow=live;confirmed=p;}
            }
        });
        return confirmed==p;
    }
    Map<String,Object> acceptReview(String token,java.util.function.BooleanSupplier live)throws Exception{
        NativeQuickReview.Prompt p=confirmed;
        if(p==null||!p.token.equals(token))return null;
        final java.util.concurrent.atomic.AtomicReference<Map<String,Object>> chosen=new java.util.concurrent.atomic.AtomicReference<>();
        authority.apply(p.lease,()->{
            synchronized(this){
                if(!validReview(p)||!live.getAsBoolean()||confirmed!=p||approvedWindow==null||!approvedWindow.getAsBoolean())return;
                invalidateReview();
                try{chosen.set(store.acceptReview(p));}catch(Exception changed){/* never guess */}
            }
        });
        return chosen.get();
    }
    void recheckExactMeals(String owner,AndroidR1Transport wire,java.util.function.BooleanSupplier live,
                           java.util.function.Consumer<AndroidR1Foreground.Notice> publish)throws Exception{
        String epoch=restoreEpoch();
        if(owner==null||epoch==null)return;
        final AndroidR1Foreground.Binding scope=new AndroidR1Foreground.Binding(owner,epoch);
        final AndroidR1Foreground.Notice[] ready={null};
        store.recheckExactMeals(authority,wire,scope,live,publish==null?null:(fresh,started)->{
            try{
                AndroidR1Foreground.Notice candidate=observe(scope,fresh,started);
                if(candidate.code==AndroidR1Foreground.Notice.Code.CANDIDATE&&live.getAsBoolean())ready[0]=candidate;
            }catch(Exception stale){/* later authenticated foreground GET can re-stage the receipt */}
        });
        if(ready[0]!=null&&live.getAsBoolean())publish.accept(ready[0]);
    }
    synchronized void foreground(AndroidR1Foreground.Binding newBinding,long epoch){
        invalidateReview();staged=null;binding=newBinding;foregroundEpoch=epoch;
    }
    synchronized void availability(boolean now){
        usable=now;
        if(!now){invalidateReview();staged=null;}
    }
    synchronized void background(){invalidateReview();binding=null;staged=null;}
    synchronized void discard(){invalidateReview();staged=null;}
    private synchronized boolean validScope(Offer offer){
        return usable&&binding!=null&&offer.binding.equals(binding)&&offer.viewEpoch==foregroundEpoch;
    }
    private static AndroidR1Foreground.Notice review(long n){
        return AndroidR1Foreground.Notice.of(AndroidR1Foreground.Notice.Code.REVIEW,n);
    }
    @Override public AndroidR1Foreground.Notice observe(AndroidR1Foreground.Binding owner,AndroidR1Transport.Ledger cloud)throws Exception{
        return observe(owner,cloud,clock.instant());
    }
    @Override public AndroidR1Foreground.Notice observe(AndroidR1Foreground.Binding owner,AndroidR1Transport.Ledger cloud,Instant readStarted)throws Exception{
        if(!cloud.readForOwner(owner.owner))return review(cloud.revision);
        synchronized(this){
            NativeQuickReview.Prompt open=confirmed!=null?confirmed:preview;
            if(open!=null&&owner.equals(open.scope)&&(cloud.revision>open.remote.revision||
                cloud.revision==open.remote.revision&&!VerifiedBatch.same(open.remote.data(),cloud.data())))invalidateReview();
        }
        if(cloud.revision==0&&cloud.data()==null)return AndroidR1Foreground.Notice.of(AndroidR1Foreground.Notice.Code.CURRENT,0);
        boolean scoped=store.canOfferScoped(owner,cloud);
        if(!scoped){
            AndroidR1Foreground.Notice pending=store.classifyPending(owner,cloud,readStarted);
            if(pending!=null)return pending;
            if(!store.anchorViable(owner)&&!store.canOfferQuickCatchup(owner,cloud,readStarted))return review(cloud.revision);
        }
        final NativeSessionAuthority.LocalEditScope scope=authority.captureLocalEditScope(owner.owner);
        synchronized(this){
            if(!usable||!owner.equals(binding))return review(cloud.revision);
            // The SSE reader and quick-write readback can finish in either order.
            // Do not replace a newer, still-unconsumed proof with an older GET.
            if(staged!=null&&validScope(staged)){
                if(cloud.revision<staged.remote.revision)return review(cloud.revision);
                if(cloud.revision==staged.remote.revision){
                    if(!VerifiedBatch.same(cloud.data(),staged.remote.data())){
                        staged=null;return review(cloud.revision);
                    }
                    // Both publishers must refer to the same single-use token.
                    if(System.nanoTime()-staged.expires<0)
                        return new AndroidR1Foreground.Notice(AndroidR1Foreground.Notice.Code.CANDIDATE,cloud.revision,0,staged.token);
                }
            }
            staged=new Offer(foregroundEpoch,owner,scope,cloud,readStarted);
            return new AndroidR1Foreground.Notice(AndroidR1Foreground.Notice.Code.CANDIDATE,cloud.revision,0,staged.token);
        }
    }
    Accepted accept(String candidate,long epoch)throws Exception{
        final Offer one;
        synchronized(this){
            one=staged;
            if(one==null||!one.token.equals(candidate)||one.viewEpoch!=epoch||!validScope(one))return new Accepted(review(-1),null);
            staged=null;
            if(System.nanoTime()-one.expires>=0)
                return new Accepted(AndroidR1Foreground.Notice.of(AndroidR1Foreground.Notice.Code.EXPIRED,one.remote.revision),null);
        }
        final Accepted[] result={new Accepted(review(one.remote.revision),null)};
        final Exception[] failure={null};
        authority.commitLocalEdit(one.nativeScope,()->{
            try{
                if(!validScope(one))return;
                applying.set(one);
                final AndroidR1Foreground.Notice notice=store.observe(one.binding,one.remote,one.readStarted);
                Map<String,Object> local=notice.code==AndroidR1Foreground.Notice.Code.APPLIED?
                    R1Json.object(Journal.read(journal.data)):null;
                result[0]=new Accepted(notice,local);
            }catch(Exception error){failure[0]=error;}
            finally{applying.remove();}
        });
        if(failure[0]!=null)throw failure[0];
        return result[0];
    }
}
