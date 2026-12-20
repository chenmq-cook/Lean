package cn.lean.journal;

import java.io.IOException;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.*;
import java.util.regex.Pattern;

/** Independently rebuilt core. No URL, credential persistence, WebView or network client. */
final class RebuiltSync {
    static final long SAFE_REV = 9_007_199_254_740_991L;
    static final ZoneOffset LEDGER_ZONE = ZoneOffset.ofHours(8);
    private static final Pattern OWNER = Pattern.compile("[A-Za-z0-9_-]{1,160}");
    private static final Set<String> RESET = immutable("birthday","tdeeOverride","proTarget","targetWeight");
    private static final Set<String> GOALS = immutable("baseline","deficit","exerciseCredit","kcalFuzz","kcalLow");
    private final Wire wire;
    private final Store store;
    private final Clock clock;
    private final Object lock = new Object();
    private Session session;
    private Verified verified;
    private long leaseEpoch;

    interface Wire {
        Identity me(String sessionToken) throws IOException;
        Snapshot get(String sessionToken) throws IOException;
        PatchResult patch(String sessionToken,long baseRevision,Map<String,Object> requestFields) throws IOException;
    }
    interface Store {
        LocalView inspect() throws Exception;
        boolean installFirst(LocalView expected,String owner,Snapshot snapshot) throws Exception;
    }
    static final class Identity {
        final String owner; final long revision;
        Identity(String owner,long revision){this.owner=owner;this.revision=revision;}
    }
    static final class Snapshot {
        final long revision; private final byte[] ledger;
        Snapshot(long revision,byte[] ledger){this.revision=revision;this.ledger=ledger==null?null:ledger.clone();}
        byte[] bytes(){return ledger==null?null:ledger.clone();}
        boolean absent(){return ledger==null;}
    }
    static final class PatchResult {
        final String code; final long revision; final boolean changed; final String ledgerDate;
        PatchResult(String code,long revision,boolean changed,String ledgerDate){
            this.code=code;this.revision=revision;this.changed=changed;this.ledgerDate=ledgerDate;
        }
    }
    static final class LocalView {
        final String boundOwner; final boolean empty; final String stamp;
        LocalView(String boundOwner,boolean empty,String stamp){
            this.boundOwner=boundOwner;this.empty=empty;this.stamp=Objects.requireNonNull(stamp);
        }
        boolean same(LocalView other){
            return other!=null && empty==other.empty && stamp.equals(other.stamp) && Objects.equals(boundOwner,other.boundOwner);
        }
    }
    static final class Result {
        final String code; final long revision; final boolean changed; final String ledgerDate;
        Result(String code,long revision,boolean changed,String ledgerDate){
            this.code=code;this.revision=revision;this.changed=changed;this.ledgerDate=ledgerDate;
        }
    }
    private static final class Session {
        final String owner, token;
        Session(String owner,String token){this.owner=owner;this.token=token;}
    }
    private static final class Verified {
        final Session session; final long epoch; final long revision; final LocalView local;
        Verified(Session session,long epoch,long revision,LocalView local){
            this.session=session;this.epoch=epoch;this.revision=revision;this.local=local;
        }
    }
    static final class Intent {
        private final Verified basedOn;
        private final Map<String,Object> fields;
        private final LocalDate goalDay;
        private boolean consumed;
        private Intent(Verified basedOn,Map<String,Object> fields,LocalDate goalDay){
            this.basedOn=basedOn;this.fields=fields;this.goalDay=goalDay;
        }
    }
    RebuiltSync(Wire wire,Store store,Clock clock){
        this.wire=Objects.requireNonNull(wire);this.store=Objects.requireNonNull(store);this.clock=Objects.requireNonNull(clock);
    }
    LocalDate ledgerToday(){return clock.instant().atOffset(LEDGER_ZONE).toLocalDate();}
    boolean active(){synchronized(lock){return session!=null;}}
    // Called only by the future native account authority, never with renderer arguments.
    boolean bindSession(String owner,String bearer){
        synchronized(lock){
            verified=null;++leaseEpoch;
            if(!validOwner(owner)||bearer==null||bearer.isEmpty()||bearer.length()>4096){session=null;return false;}
            session=new Session(owner,bearer);return true;
        }
    }
    void invalidateVerified(){synchronized(lock){verified=null;++leaseEpoch;}}
    void signOut(){synchronized(lock){session=null;verified=null;++leaseEpoch;}}
    private boolean current(Session s,long epoch){return s!=null&&session==s&&leaseEpoch==epoch;}
    private Result currentOutcome(Session s,long epoch,String code){
        synchronized(lock){return result(current(s,epoch)?code:"stale");}
    }
    private boolean validIdentity(Session s,Identity id){
        return id!=null&&validOwner(id.owner)&&s.owner.equals(id.owner)&&revision(id.revision);
    }
    private Result rejectIdentity(Session s,long epoch){
        synchronized(lock){if(current(s,epoch)){session=null;verified=null;++leaseEpoch;}}
        return result("wrongAccount");
    }
    Result pull(){
        final Session s;
        final long epoch;
        synchronized(lock){s=session;verified=null;epoch=++leaseEpoch;}
        if(s==null)return result("off");
        try {
            final LocalView opened=store.inspect();
            if(opened.boundOwner!=null&&!s.owner.equals(opened.boundOwner))return rejectIdentity(s,epoch);
            Identity id=wire.me(s.token);
            synchronized(lock){if(!current(s,epoch))return result("stale");}
            if(!validIdentity(s,id))return rejectIdentity(s,epoch);
            Snapshot remote=wire.get(s.token);
            if(remote==null||!revision(remote.revision)||remote.revision<id.revision||
               (remote.absent()&&remote.revision!=0)||(!remote.absent()&&remote.bytes().length==0))return result("review");
            synchronized(lock){
                if(!current(s,epoch))return result("stale");
                LocalView now=store.inspect();
                if(!opened.same(now))return result("stale");
                if(!remote.absent()&&opened.empty){
                    if(!store.installFirst(opened,s.owner,remote))return result("stale");
                    LocalView saved=store.inspect();
                    if(saved.empty||!s.owner.equals(saved.boundOwner))return result("review");
                    verified=new Verified(s,epoch,remote.revision,saved);
                    return new Result("recovered",remote.revision,false,null);
                }
                // Occupied or damaged unowned stores are never changed or claimed.
                if(opened.boundOwner==null&&!opened.empty)return new Result("localReview",remote.revision,false,null);
                verified=new Verified(s,epoch,remote.revision,opened);
                return new Result(remote.absent()?"cloudEmpty":"readOnly",remote.revision,false,null);
            }
        } catch(IOException e){return currentOutcome(s,epoch,"offline");}
          catch(Exception e){return currentOutcome(s,epoch,"review");}
    }
    Intent beginSettings(Map<String,Object> profile,List<String> reset,Map<String,Object> goalToday){
        final Verified base;
        synchronized(lock){base=verified;if(base==null||!current(base.session,base.epoch))throw new IllegalStateException("needs verified owner and revision");}
        final LocalDate today=ledgerToday();
        LinkedHashMap<String,Object> p=new LinkedHashMap<>();
        for(Map.Entry<String,Object> e:profile.entrySet()){
            String k=e.getKey();Object value=e.getValue();
            if(!validProfile(k,value,today))throw new IllegalArgumentException("invalid profile field");
            p.put(k,value);
        }
        LinkedHashSet<String> cleared=new LinkedHashSet<>();
        for(String k:reset)if(!RESET.contains(k)||p.containsKey(k)||!cleared.add(k))throw new IllegalArgumentException("invalid explicit reset");
        LinkedHashMap<String,Object> fields=new LinkedHashMap<>();
        if(!p.isEmpty())fields.put("profile",Collections.unmodifiableMap(p));
        if(!cleared.isEmpty())fields.put("reset_profile",Collections.unmodifiableList(new ArrayList<>(cleared)));
        LocalDate day=null;
        if(!goalToday.isEmpty()){
            if(goalToday.size()!=6||!(goalToday.get("date") instanceof String))throw new IllegalArgumentException("incomplete goal");
            day=isoDay((String)goalToday.get("date"));
            if(!today.equals(day))throw new IllegalArgumentException("goal date is not today");
            LinkedHashMap<String,Object> goal=new LinkedHashMap<>();
            for(String key:GOALS){
                double lo="deficit".equals(key)?-SAFE_REV:0;
                double hi="exerciseCredit".equals(key)?1:"kcalLow".equals(key)?100:SAFE_REV;
                if(!bounded(goalToday.get(key),lo,hi,false))throw new IllegalArgumentException("invalid goal field");
                goal.put(key,goalToday.get(key));
            }
            Map<String,Object> dated=new LinkedHashMap<>();
            dated.put("date",day.toString());
            dated.put("value",Collections.unmodifiableMap(goal));
            fields.put("goal_today",Collections.unmodifiableMap(dated));
        }
        if(fields.isEmpty())throw new IllegalArgumentException("empty intent");
        return new Intent(base,Collections.unmodifiableMap(fields),day);
    }
    Result patchSettings(Intent intent){
        if(intent==null)return result("review");
        final Verified base=intent.basedOn;
        final Session s=base.session;
        synchronized(lock){
            if(intent.consumed||verified!=base||!current(s,base.epoch))return result("stale");
            intent.consumed=true;
            verified=null; // NO automatic replay, including on a lost acknowledgment.
        }
        String today=ledgerToday().toString();
        if(intent.goalDay!=null&&!today.equals(intent.goalDay.toString()))return new Result("goal_date_not_editable",-1,false,today);
        try {
            if(!base.local.same(store.inspect()))return result("stale");
            Identity id=wire.me(s.token);
            synchronized(lock){if(!current(s,base.epoch))return result("stale");}
            if(!validIdentity(s,id))return rejectIdentity(s,base.epoch);
            if(id.revision!=base.revision)return new Result("stale base_revision",id.revision,false,null);
            if(intent.goalDay!=null&&!ledgerToday().equals(intent.goalDay))return new Result("goal_date_not_editable",-1,false,ledgerToday().toString());
            if(!base.local.same(store.inspect()))return result("stale");
            // Do not expose bearer or owner in the request object. Only explicit intent fields.
            synchronized(lock){if(!current(s,base.epoch))return result("stale");}
            final PatchResult reply=wire.patch(s.token,base.revision,intent.fields);
            synchronized(lock){if(!current(s,base.epoch))return result("stale");}
            if(reply==null)return result("unconfirmed");
            if("ok".equals(reply.code)){
                long expected=reply.changed?base.revision+1:base.revision;
                if(!revision(reply.revision)||reply.revision!=expected)return result("unconfirmed");
                return new Result("confirmed",reply.revision,reply.changed,null);
            }
            if("stale base_revision".equals(reply.code)&&revision(reply.revision)&&reply.revision>base.revision)
                return new Result(reply.code,reply.revision,false,null);
            if("goal_date_not_editable".equals(reply.code)&&isoDay(reply.ledgerDate)!=null)
                return new Result(reply.code,-1,false,reply.ledgerDate);
            if(Arrays.asList("snapshot_requires_review","revision_exhausted","bad_request").contains(reply.code))return result(reply.code);
            if("unauthorized".equals(reply.code))return rejectIdentity(s,base.epoch);
            return result("unconfirmed");
        }catch(IOException e){return currentOutcome(s,base.epoch,"unconfirmed");}
         catch(Exception e){return currentOutcome(s,base.epoch,"review");}
    }
    private static boolean validOwner(String s){return s!=null&&OWNER.matcher(s).matches();}
    private static boolean revision(long r){return r>=0&&r<=SAFE_REV;}
    private static Result result(String code){return new Result(code,-1,false,null);}
    private static Set<String> immutable(String... names){return Collections.unmodifiableSet(new LinkedHashSet<>(Arrays.asList(names)));}
    private static LocalDate isoDay(String day){
        if(day==null||!day.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}"))return null;
        try{return LocalDate.parse(day);}catch(RuntimeException e){return null;}
    }
    private static boolean bounded(Object x,double lo,double hi,boolean integer){
        if(!(x instanceof Integer||x instanceof Long||x instanceof Float||x instanceof Double))return false;
        double n=((Number)x).doubleValue();
        return Double.isFinite(n)&&n>=lo&&n<=hi&&(!integer||Math.floor(n)==n);
    }
    private static boolean validProfile(String k,Object v,LocalDate today){
        switch(k){
            case "sex":return "male".equals(v)||"female".equals(v);
            case "birthday":
                if(!(v instanceof String))return false;
                LocalDate day=isoDay((String)v);return day!=null&&day.getYear()>=1900&&!day.isAfter(today);
            case "age":return bounded(v,0,150,true);
            case "height":return bounded(v,50,300,false);
            case "activity":return bounded(v,1,3,false);
            case "tdeeOverride":return bounded(v,1,100000,true);
            case "deficit":return bounded(v,-100000,100000,true);
            case "exerciseCredit":return bounded(v,0,1,false);
            case "proTarget":return bounded(v,1,10000,true);
            case "carbTarget":case "carbRange":return bounded(v,0,10000,false);
            case "kcalFuzz":return bounded(v,0,100000,false);
            case "kcalLow":return bounded(v,0,100,true);
            case "targetWeight":return bounded(v,20,400,false);
            default:return false;
        }
    }
}
