package cn.lean.journal;
import java.io.IOException;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;

/** Native-only: build nothing from UI defaults or a generic blob. */
final class NativeSettingsGate {
    enum Status { ACK, CLOUD_MATCH, REVIEW, OUTCOME_UNKNOWN, DATE, STALE }
    interface Journal {
        // Version changes on any newer draft/restore and must be replay-safe across process loss.
        long generation();
        // Durable compare-and-set for exactly this id and generation, before any PATCH.
        boolean markDispatched(String intentId,long generation) throws IOException;
    }
    static final class Baseline {
        final NativeSessionAuthority.Lease lease;
        final AndroidR1Transport.Ledger raw;
        private Baseline(NativeSessionAuthority.Lease l,AndroidR1Transport.Ledger r){lease=l;raw=r;}
    }
    static final class Ticket {
        final String id; final long generation;
        final String scopedOwner;
        final Baseline initial;
        final Map<String,Object> edits, goal;
        final Set<String> resets;
        final LocalDate day;
        private Ticket(String id,long g,Baseline b,Map<String,Object> p,Set<String> r,LocalDate d,Map<String,Object> goals){
            this.id=id;generation=g;initial=b;scopedOwner=b.lease.owner;edits=p;resets=r;day=d;goal=goals;
        }
    }
    private static final Set<String> PROFILE=new HashSet<>(Arrays.asList("sex","birthday","age","height","activity","tdeeOverride","deficit","exerciseCredit","proTarget","carbTarget","carbRange","kcalFuzz","kcalLow","targetWeight"));
    private static final Set<String> RESET=new HashSet<>(Arrays.asList("birthday","tdeeOverride","proTarget","targetWeight"));
    private static final Set<String> GOAL=new HashSet<>(Arrays.asList("baseline","deficit","exerciseCredit","kcalFuzz","kcalLow"));
    private final NativeSessionAuthority authority;private final AndroidR1Transport wire;private final Clock clock;private final Journal journal;
    NativeSettingsGate(NativeSessionAuthority a,AndroidR1Transport t,Clock c,Journal j){authority=a;wire=t;clock=c;journal=j;}
    private LocalDate today(){return clock.instant().atOffset(ZoneOffset.ofHours(8)).toLocalDate();}
    private static Map<String,Object> scalars(Map<String,Object> in){
        Map<String,Object> m=new LinkedHashMap<>(in);
        for(Object val:m.values())if(!(val instanceof String||val instanceof Number))throw new IllegalArgumentException();
        return Collections.unmodifiableMap(m);
    }
    private static Object slot(Map<String,Object> data,String key){
        if(data!=null&&data.get("profile") instanceof Map){
            Map<?,?> p=(Map<?,?>)data.get("profile");
            if(p.containsKey(key))return Arrays.asList(true,p.get(key));
        }
        return Collections.singletonList(false);
    }
    static Object effective(Map<String,Object> data,LocalDate day){
        if(data==null||!(data.get("goalHistory") instanceof Map))return null;
        Map<?,?> history=(Map<?,?>)data.get("goalHistory");LocalDate last=null;
        for(Object s:history.keySet())if(s instanceof String)try{
            LocalDate d=LocalDate.parse((String)s);
            if(d.toString().equals(s)&&!d.isAfter(day)&&(last==null||last.isBefore(d)))last=d;
        }catch(DateTimeException invalid){}
        if(last==null)return null;
        Object v=history.get(last.toString());if(!(v instanceof Map))return Arrays.asList(last.toString(),v);
        Map<String,Object> known=new LinkedHashMap<>();
        for(String key:GOAL)if(((Map<?,?>)v).containsKey(key))known.put(key,((Map<?,?>)v).get(key));
        return Arrays.asList(last.toString(),known);
    }
    static boolean eq(Object a,Object b){
        if(a instanceof Number&&b instanceof Number){
            try{return new java.math.BigDecimal(a.toString()).compareTo(new java.math.BigDecimal(b.toString()))==0;}
            catch(NumberFormatException nonFinite){return false;}
        }
        if(a instanceof List&&b instanceof List){
            List<?> x=(List<?>)a,y=(List<?>)b;if(x.size()!=y.size())return false;
            for(int i=0;i<x.size();i++)if(!eq(x.get(i),y.get(i)))return false;
            return true;
        }
        if(a instanceof Map&&b instanceof Map){
            Map<?,?> x=(Map<?,?>)a,y=(Map<?,?>)b;if(!x.keySet().equals(y.keySet()))return false;
            for(Object k:x.keySet())if(!eq(x.get(k),y.get(k)))return false;
            return true;
        }
        return Objects.equals(a,b);
    }
    private Baseline fresh(String boundOwner,long floor)throws IOException,NativeSessionAuthority.Failure{
        NativeSessionAuthority.Lease cap=authority.leaseForBoundRead(boundOwner);
        if(cap==null)throw new NativeSessionAuthority.Failure(NativeSessionAuthority.Kind.UNAUTHORIZED);
        AndroidR1Transport.Verified identity=authority.read(cap,s->{
            try{return wire.verify(AndroidR1Transport.fromBoundSession(s.owner,s.token,s.expires),boundOwner);}
            catch(AndroidR1Transport.Failure failure){
                if(failure.problem==AndroidR1Transport.Problem.PROTOCOL)
                    throw new NativeSessionAuthority.Failure(NativeSessionAuthority.Kind.WRONG_OWNER);
                throw AndroidR1Wiring.fault(failure);
            }
        });
        AndroidR1Transport.Ledger got=authority.read(cap,s->{
            try{return wire.get(identity,floor);}
            catch(AndroidR1Transport.Failure bad){throw AndroidR1Wiring.fault(bad);}
        });
        return new Baseline(cap,got);
    }
    Baseline read(String boundOwner,long floor)throws IOException,NativeSessionAuthority.Failure{return fresh(boundOwner,floor);}
    Baseline confirmedReadProof(NativeSessionAuthority.Lease lease,AndroidR1Transport.Ledger raw)
        throws NativeSessionAuthority.Failure{
        if(raw==null||!raw.readForOwner(lease.owner))throw new NativeSessionAuthority.Failure(NativeSessionAuthority.Kind.WRONG_OWNER);
        authority.apply(lease,()->{});return new Baseline(lease,raw);
    }
    Object priorSlot(Baseline base,String key){if(!PROFILE.contains(key))throw new IllegalArgumentException();return slot(base.raw.data(),key);}
    Object priorGoal(Baseline base,LocalDate day){return day==null?null:effective(base.raw.data(),day);}
    /** Trusted native control-event boundary, not a JS bridge method. */
    Ticket explicitEdit(String id,long generation,Baseline original,Map<String,Object> edits,Set<String> resets,LocalDate day,Map<String,Object> goal){
        if(id==null||id.isEmpty()||original==null)throw new IllegalArgumentException();
        Map<String,Object> e=scalars(edits),g=goal==null?null:scalars(goal);
        Set<String> r=Collections.unmodifiableSet(new HashSet<>(resets));
        if(!PROFILE.containsAll(e.keySet())||!RESET.containsAll(r)||!Collections.disjoint(e.keySet(),r)||
          ((day==null)!=(g==null))||g!=null&&!g.keySet().equals(GOAL)||e.isEmpty()&&r.isEmpty()&&g==null)
           throw new IllegalArgumentException();
        return new Ticket(id,generation,original,e,r,day,g);
    }
    private static Map<String,Object> desired(Ticket t){
        Map<String,Object> m=new LinkedHashMap<>(t.edits);
        for(String k:t.resets)m.put(k,null);
        return m;
    }
    boolean invalidRoot(Ticket edit,Baseline fresh){
        Map<String,Object> raw=fresh.raw.data();
        return raw!=null&&(((!edit.edits.isEmpty()||!edit.resets.isEmpty())&&raw.containsKey("profile")&&!(raw.get("profile") instanceof Map))||
            (edit.day!=null&&raw.containsKey("goalHistory")&&!(raw.get("goalHistory") instanceof Map)));
    }
    boolean outcomeMatches(Ticket edit,Baseline fresh){return matches(edit,fresh.raw.data());}
    boolean consideredValid(Ticket t){
        if(t.day!=null&&!today().equals(t.day))return false;
        return true;
    }
    LocalDate currentDay(){return today();}
    private boolean current(Ticket t)throws NativeSessionAuthority.Failure{
        final boolean[] result={false};
        authority.apply(t.initial.lease,()->result[0]=journal.generation()==t.generation);return result[0];
    }
    static boolean fulfilled(Ticket t,Map<String,Object> raw,String key){
        Object observed=slot(raw,key);
        return t.resets.contains(key)?eq(observed,Collections.singletonList(false))||eq(observed,Arrays.asList(true,null)):
            t.edits.containsKey(key)&&eq(observed,Arrays.asList(true,t.edits.get(key)));
    }
    private static boolean matches(Ticket t,Map<String,Object> raw){
        for(Map.Entry<String,Object> e:desired(t).entrySet()){
            if(!fulfilled(t,raw,e.getKey()))return false;
        }
        if(t.day==null)return true;
        Object g=effective(raw,t.day);
        return g instanceof List&&eq(((List<?>)g).get(1),t.goal);
    }
    Status submit(Ticket t)throws IOException,NativeSessionAuthority.Failure{
        if(!current(t))return Status.STALE;
        if(t.day!=null&&!t.day.equals(today()))return Status.DATE;
        Baseline latest=fresh(t.scopedOwner,t.initial.raw.revision);
        if(!current(t))return Status.STALE;
        Map<String,Object> old=t.initial.raw.data(),raw=latest.raw.data();
        if(invalidRoot(t,t.initial)||invalidRoot(t,latest)||
            latest.raw.revision==t.initial.raw.revision&&!eq(old,raw))return Status.REVIEW;
        if(matches(t,raw))return Status.CLOUD_MATCH;
        for(Map.Entry<String,Object> e:desired(t).entrySet()){
            Object s=slot(raw,e.getKey());
            if(!eq(s,slot(old,e.getKey()))&&!fulfilled(t,raw,e.getKey()))return Status.REVIEW;
        }
        if(t.day!=null&&!eq(effective(old,t.day),effective(raw,t.day)))return Status.REVIEW;
        // A concurrent measurement can change a computed budget even when none
        // of the submitted fields or goal history changed. Never submit a goal
        // computed for another profile/weight basis or silently reprice it.
        if(latest.raw.revision!=t.initial.raw.revision&&!budgetMatches(t,latest))return Status.REVIEW;
        if(t.day!=null&&!t.day.equals(today()))return Status.DATE;
        return sendChecked(t,latest,()->true);
    }
    boolean budgetMatches(Ticket t,Baseline latest){
        if(t.day==null)return true;
        Map<String,Object> raw=latest.raw.data();
        if(raw==null||!(raw.get("profile") instanceof Map)||!(raw.get("weights") instanceof List))return false;
        GoalTodaySnapshot.Result check=GoalTodaySnapshot.derive(t.scopedOwner,latest.lease.owner,true,
            clock.instant(),R1Json.map(raw.get("profile")),(List<?>)raw.get("weights"),
            raw.get("goalHistory"),raw.containsKey("goalHistory"),t.edits,t.resets);
        return t.day.equals(check.day)&&check.state==GoalTodaySnapshot.State.READY&&eq(check.value,t.goal);
    }
    /** Only a native offline keeper may call this, after verifying previous and current settings inputs. */
    Status submitOffline(Ticket t,java.util.function.BooleanSupplier scope)throws IOException,NativeSessionAuthority.Failure{
        return sendChecked(t,t.initial,scope);
    }
    private Status sendChecked(Ticket t,Baseline latest,java.util.function.BooleanSupplier scope)throws IOException,NativeSessionAuthority.Failure{
        if(!scope.getAsBoolean()||!current(t))return Status.STALE;
        if(!consideredValid(t))return Status.DATE;
        if(!journal.markDispatched(t.id,t.generation)||!current(t)||!scope.getAsBoolean())return Status.STALE;
        if(!consideredValid(t))return Status.DATE;
        try{wire.patchSettings(latest.raw,t.edits,t.resets,t.day,t.goal);}
        catch(AndroidR1Transport.Failure e){
            if(e.problem==AndroidR1Transport.Problem.WRITE_UNCONFIRMED)return Status.OUTCOME_UNKNOWN;
            if(e.problem==AndroidR1Transport.Problem.STALE_REVISION||e.problem==AndroidR1Transport.Problem.SNAPSHOT_REVIEW)return Status.REVIEW;
            if(e.problem==AndroidR1Transport.Problem.GOAL_DATE_NOT_EDITABLE)return Status.DATE;
            throw e;
        }
        return current(t)&&scope.getAsBoolean()?Status.ACK:Status.STALE;
    }
    /** Lost reply / old draft: read only; a match is not evidence of who wrote it. */
    Status readBack(Ticket t)throws IOException,NativeSessionAuthority.Failure{
        if(!current(t))return Status.STALE;
        Baseline latest=fresh(t.scopedOwner,t.initial.raw.revision);
        if(!current(t))return Status.STALE;
        if(invalidRoot(t,t.initial)||invalidRoot(t,latest)||
            latest.raw.revision==t.initial.raw.revision&&!eq(t.initial.raw.data(),latest.raw.data()))return Status.REVIEW;
        return matches(t,latest.raw.data())?Status.CLOUD_MATCH:Status.REVIEW;
    }
}
