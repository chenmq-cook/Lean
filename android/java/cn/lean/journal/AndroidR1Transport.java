package cn.lean.journal;

import java.io.*;
import java.math.BigDecimal;
import java.net.*;
import java.nio.charset.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Pattern;
import javax.net.ssl.HttpsURLConnection;

/** R1 wire only. No default host, retained account, disk access, merge, retry or UI access. */
public final class AndroidR1Transport {
    public static final long MAX_REVISION=9_007_199_254_740_991L;
    static final int AUTH_LIMIT=16*1024, WRITE_LIMIT=20*1024*1024, READ_LIMIT=24*1024*1024;
    private static final int CONNECT_MS=6000, READ_MS=8500, WRITE_MS=30000, STREAM_IDLE_MS=32000, STREAM_MAX_MS=90000;
    private static final Pattern OWNER=Pattern.compile("own_[0-9a-f]{32}");
    private static final Pattern TOKEN=Pattern.compile("[A-Za-z0-9_.~+/=-]{8,4096}");
    private static final Pattern USER=Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private static final Pattern DNS=Pattern.compile("(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z][a-z0-9-]{0,62}");
    private static final Set<String> BASE=set("meals","exercises","weights","customFoods");
    private static final Set<String> ENTITIES=set("meals","exercises","weights","customFoods","customExercises","feed","favorites","_tombstones");
    private static final Set<String> RESET=set("birthday","tdeeOverride","proTarget","targetWeight");
    private static final Set<String> GOAL=set("baseline","deficit","exerciseCredit","kcalFuzz","kcalLow");
    private static final Set<String> PROFILE=set("sex","birthday","age","height","activity","tdeeOverride","deficit","exerciseCredit","proTarget","carbTarget","carbRange","kcalFuzz","kcalLow","targetWeight");
    private static Set<String> set(String... x){return Collections.unmodifiableSet(new HashSet<>(Arrays.asList(x)));}
    public enum Problem { INPUT, TLS, INVALID_RECOVERY, SESSION_NOT_FOUND, EXPIRED_LOCAL, UNAUTHORIZED, INVALID_CREDENTIALS, OWNER_MISMATCH,
        STALE_REVISION, RECORD_REVIEW, GOAL_DATE_NOT_EDITABLE, SNAPSHOT_REVIEW, REVISION_EXHAUSTED, DELETION_UNSUPPORTED,
        RATE_LIMITED, HTTP_REJECTED, REDIRECT, UNAVAILABLE, PLATFORM_UNSUPPORTED, PROTOCOL, IO, WRITE_UNCONFIRMED, AUTH_RESULT_UNKNOWN }
    public static final class Failure extends IOException {
        public final Problem problem;public final int httpStatus;public final Long revision;public final LocalDate ledgerDate;
        private Failure(Problem p,int h,Long r,LocalDate d){super(p.name());problem=p;httpStatus=h;revision=r;ledgerDate=d;}
    }
    private static Failure fail(Problem p){return new Failure(p,0,null,null);}
    private static Failure fail(Problem p,int h){return new Failure(p,h,null,null);}
    private static Failure protocol(){return fail(Problem.PROTOCOL);}
    private enum Route {
        LOGIN("POST","/api/auth/login"), REFRESH("POST","/api/auth/refresh"), LOGOUT("POST","/api/auth/logout"),
        ME("GET","/api/me"), GET("GET","/api/data"), PUT("PUT","/api/data"), DELETE_MEAL("POST","/api/data/meals/delete"), PATCH("PATCH","/api/data/settings"), MUTATE("POST","/api/data/records/mutate"),
        EVENTS("GET","/api/events"), SESSIONS("GET","/api/auth/sessions"),
        REVOKE("DELETE","/api/auth/sessions/"), CHANGE_PASSWORD("POST","/api/auth/change-password"),
        RECOVERY_REQUEST("POST","/api/auth/recovery/request"), RECOVERY_RESET("POST","/api/auth/recovery/reset");
        final String method,path;
        Route(String m,String p){method=m;path=p;}
        boolean write(){return this==PUT||this==PATCH||this==DELETE_MEAL||this==MUTATE;}
        boolean authChange(){return this==LOGIN||this==REFRESH||this==LOGOUT||this==REVOKE||this==CHANGE_PASSWORD||this==RECOVERY_REQUEST||this==RECOVERY_RESET;}
    }
    private final URI origin;
    private final Clock clock;
    private final Engine engine;

    /** Pass a trusted application-configured origin, never a URL from the renderer or a response. */
    public AndroidR1Transport(URI approvedOrigin,Clock clock){this(approvedOrigin,clock,new PlatformHttps());}
    AndroidR1Transport(URI approvedOrigin,Clock clock,Engine injection){
        origin=checkedOrigin(approvedOrigin);this.clock=Objects.requireNonNull(clock);engine=Objects.requireNonNull(injection);
    }
    private static URI checkedOrigin(URI u){
        if(u==null||!"https".equals(u.getScheme())||u.isOpaque()||u.getRawUserInfo()!=null||
           u.getRawQuery()!=null||u.getRawFragment()!=null||u.getHost()==null)throw new IllegalArgumentException("HTTPS origin required");
        String h=u.getHost().toLowerCase(Locale.ROOT);
        int port=u.getPort();
        String path=u.getRawPath();
        if(!DNS.matcher(h).matches()||h.length()>253||(port!=-1&&port!=443)||
           (path!=null&&!path.isEmpty()&&!"/".equals(path)))throw new IllegalArgumentException("Expected HTTPS DNS origin on 443");
        return URI.create("https://"+h+"/");
    }
    public static final class Lease {
        public final String ownerId, username;
        public final Instant expiresAt;
        private final String bearer;
        private Lease(String o,String u,String t,Instant e){ownerId=o;username=u;bearer=t;expiresAt=e;}
        /** Authority may persist this value if its independently approved encrypted store allows it. */
        public String bearerForAuthority(){return bearer;}
        @Override public String toString(){return "Lease(redacted)";}
    }
    public static final class Verified {
        private final AndroidR1Transport transport;private final Lease lease;
        public final String ownerId, verifiedUsername;public final long revision;
        final boolean recordMutations;
        private Verified(AndroidR1Transport t,Lease l,long r,String name,boolean mutations){transport=t;lease=l;ownerId=l.ownerId;revision=r;verifiedUsername=name;recordMutations=mutations;}
        @Override public String toString(){return "Verified(revision="+revision+")";}
    }
    public static final class Ledger {
        private final Verified proof;
        public final long revision;
        private final Map<String,Object> data;
        private Ledger(Verified p,long r,Map<String,Object> d){proof=p;revision=r;data=d;}
        public Map<String,Object> data(){return data;} // Deep immutable; null is a proved empty cloud envelope only.
        boolean supportsRecordMutations(){return proof!=null&&proof.recordMutations;}
        boolean readForOwner(String expected){return proof!=null&&proof.ownerId.equals(expected);}
        @Override public String toString(){return "Ledger(revision="+revision+")";}
    }
    public static final class Ack {
        public final long revision;public final boolean changed;
        private Ack(long r,boolean c){revision=r;changed=c;}
    }
    public static Lease restoredLease(String owner,String username,String bearer,Instant expiry) throws Failure {
        if(!good(OWNER,owner)||!good(USER,username)||!good(TOKEN,bearer)||expiry==null)throw fail(Problem.INPUT);
        return new Lease(owner,username,bearer,expiry);
    }
    /** Package-native vault restoration. The display name remains absent until checked /me. */
    static Lease fromBoundSession(String owner,String bearer,Instant expiry)throws Failure{
        if(!good(OWNER,owner)||!good(TOKEN,bearer)||expiry==null)throw fail(Problem.INPUT);
        return new Lease(owner,null,bearer,expiry);
    }
    public Lease login(String username,char[] password,String deviceName) throws Failure {
        if(!good(USER,username)||password==null||password.length<1||Character.codePointCount(password,0,password.length)>1024||
           deviceName==null||deviceName.codePointCount(0,deviceName.length())>256||deviceName.indexOf('\0')>=0)throw fail(Problem.INPUT);
        char[] secret=password.clone();
        try{
            Map<String,Object> req=object("username",username,"password",secret,"device_name",deviceName);
            return leaseResult(request(Route.LOGIN,null,req,AUTH_LIMIT,null),null);
        } finally {Arrays.fill(secret,'\0');}
    }
    public Lease refresh(Lease lease) throws Failure {
        String token=active(lease);
        return leaseResult(request(Route.REFRESH,token,Collections.emptyMap(),AUTH_LIMIT,null),lease.ownerId);
    }
    public void logout(Lease lease) throws Failure {
        String token=active(lease);
        Map<String,Object> r=request(Route.LOGOUT,token,Collections.emptyMap(),AUTH_LIMIT,null);
        if(!Boolean.TRUE.equals(r.get("ok")))throw fail(Problem.AUTH_RESULT_UNKNOWN);
    }
    public Verified verify(Lease lease,String expectedOwner) throws Failure {
        if(!good(OWNER,expectedOwner))throw fail(Problem.INPUT);
        String token=active(lease);
        if(!lease.ownerId.equals(expectedOwner))throw fail(Problem.OWNER_MISMATCH);
        Map<String,Object> r=request(Route.ME,token,null,AUTH_LIMIT,null);
        if(!expectedOwner.equals(r.get("owner_id")))throw fail(Problem.OWNER_MISMATCH);
        if(!(r.get("username") instanceof String)||!good(USER,(String)r.get("username")))throw protocol();
        Object capabilities=r.get("capabilities");
        boolean mutations=capabilities instanceof Map&&Boolean.TRUE.equals(R1Json.map(capabilities).get("record_mutation_v1"));
        return new Verified(this,lease,revision(r.get("revision")),(String)r.get("username"),mutations);
    }
    public Ledger get(Verified verified,long minimumRevision) throws Failure {
        if(!isRevision(minimumRevision))throw fail(Problem.INPUT);
        Map<String,Object> r=request(Route.GET,bearer(verified),null,READ_LIMIT,null);
        long n=revision(r.get("revision"));
        if(n<Math.max(verified.revision,minimumRevision)||!r.containsKey("data"))throw protocol();
        Object v=r.get("data");
        if(v==null){if(n!=0)throw protocol();return new Ledger(verified,n,null);}
        if(!(v instanceof Map))throw protocol();
        Map<String,Object> data=R1Json.map(v);
        if(!validLedger(data))throw protocol();
        return new Ledger(verified,n,data);
    }
    /** The supplied ledger is mutable business-layer output, not an SSE record. The anchor is a typed prior GET. */
    public Ack legacyPut(Ledger anchor,Map<String,Object> replacement) throws Failure {
        if(anchor==null||!validLedger(replacement)||anchor.revision==MAX_REVISION)throw fail(Problem.INPUT);
        String token=bearer(anchor.proof);
        try { // Freeze the caller's worksheet before shape/marker checks.
            replacement=R1Json.object(R1Json.bytes(replacement,WRITE_LIMIT));
        } catch(IOException|RuntimeException e){throw fail(Problem.INPUT);}
        if(!validLedger(replacement))throw fail(Problem.INPUT);
        // Do not manufacture, modify or restore deletion markers. Server still enforces per-row guards.
        if(replacement.containsKey("_tombstones")!=(anchor.data!=null&&anchor.data.containsKey("_tombstones"))||
           !Objects.equals(anchor.data==null?null:anchor.data.get("_tombstones"),replacement.get("_tombstones")))
            throw fail(Problem.INPUT);
        long base=anchor.revision;
        Map<String,Object> r=request(Route.PUT,token,object("base_revision",base,"data",replacement),AUTH_LIMIT,base);
        return completedWrite(r,base,false);
    }
    static Map<String,Object> recordRequest(String op,String entity,String id,long revision,
                                            Map<String,Object> expected,Map<String,Object> row){
        Map<String,Object> body=object("op_id",op,"entity",entity,"id",id.toLowerCase(Locale.ROOT),
            "base_revision",revision,"op",row==null?"delete":"upsert","expected",expected);
        if(row!=null)body.put("row",row);
        return body;
    }
    Ack mutateRecord(Verified checked,Map<String,Object> body)throws Failure{
        if(checked==null||!checked.recordMutations)throw fail(Problem.DELETION_UNSUPPORTED);
        Object entity=body.get("entity"), op=body.get("op_id"),id=body.get("id");
        if(!BASE.contains(entity)||!(op instanceof String)||!(id instanceof String)||
            !NativeMealDeletions.validId((String)op)||!NativeMealDeletions.validId((String)id))throw fail(Problem.INPUT);
        long base=revision(body.get("base_revision"));
        Request request=make(Route.MUTATE,bearer(checked),body,"");
        try(Reply reply=engine.exchange(request,false)){
            if(reply.status==409){
                Map<String,Object> rejection=json(reply,AUTH_LIMIT);
                if(set("record_conflict","record_deleted","record_link_conflict","record_identity_changed","op_id_reused").contains(rejection.get("error"))){
                    if(!op.equals(rejection.get("op_id"))||!entity.equals(rejection.get("entity"))||!id.equals(rejection.get("id"))||
                       revision(rejection.get("revision"))<base)throw fail(Problem.WRITE_UNCONFIRMED);
                    throw fail(Problem.RECORD_REVIEW,409);
                }
                if("snapshot_requires_review".equals(rejection.get("error")))
                    throw fail(Problem.RECORD_REVIEW,409);
                throw fail(Problem.WRITE_UNCONFIRMED);
            }
            if(reply.status!=200)throw checkedError(Route.MUTATE,reply,base);
            Map<String,Object> response=json(reply,AUTH_LIMIT);
            if(!Boolean.TRUE.equals(response.get("ok"))||!op.equals(response.get("op_id"))||
                !entity.equals(response.get("entity"))||!id.equals(response.get("id"))||
                !(response.get("changed") instanceof Boolean))throw fail(Problem.WRITE_UNCONFIRMED);
            long n=revision(response.get("revision"));
            boolean changed=Boolean.TRUE.equals(response.get("changed"));
            if(n<base||changed&&n<=base)throw fail(Problem.WRITE_UNCONFIRMED);
            return new Ack(n,changed);
        }catch(Failure e){
            if(e.problem==Problem.RECORD_REVIEW||e.problem==Problem.UNAUTHORIZED||e.problem==Problem.EXPIRED_LOCAL)throw e;
            throw fail(Problem.WRITE_UNCONFIRMED);
        }catch(IOException|RuntimeException e){throw fail(Problem.WRITE_UNCONFIRMED);}
        finally{Arrays.fill(request.body,(byte)0);}
    }
    /** Never accept a renderer body or infer a delete from a smaller snapshot. */
    Ack deleteMeal(Ledger anchor,String id,Map<String,Object> expected)throws Failure {
        if(anchor==null||anchor.data==null||anchor.revision>=MAX_REVISION||!NativeMealDeletions.validId(id)||
           expected==null||!id.equals(expected.get("id")))throw fail(Problem.INPUT);
        try{
            if(expected!=NativeMealDeletions.row(anchor.data,id)||NativeMealDeletions.marked(anchor.data,id))
                throw fail(Problem.INPUT);
        }catch(IOException invalid){throw fail(Problem.INPUT);}
        long base=anchor.revision;
        Map<String,Object> body=object("base_revision",base,"id",id.toLowerCase(Locale.ROOT),"expected",expected);
        Map<String,Object> response=request(Route.DELETE_MEAL,bearer(anchor.proof),body,AUTH_LIMIT,base);
        return completedWrite(response,base,false);
    }
    /** Explicit typed settings only; never sends or rewrites a complete ledger. */
    public Ack patchSettings(Ledger anchor,Map<String,Object> profile,Set<String> resets,LocalDate goalDate,
                             Map<String,Object> goalValues) throws Failure {
        if(anchor==null)throw fail(Problem.INPUT);
        String token=bearer(anchor.proof);
        try{
            profile=profile==null?Collections.emptyMap():new LinkedHashMap<>(profile);
            resets=resets==null?Collections.emptySet():new LinkedHashSet<>(resets);
            goalValues=goalValues==null?null:new LinkedHashMap<>(goalValues);
            if(profile.isEmpty()&&resets.isEmpty()&&goalValues==null)throw fail(Problem.INPUT);
            if(!PROFILE.containsAll(profile.keySet())||!RESET.containsAll(resets)||!Collections.disjoint(resets,profile.keySet())||
               ((goalDate==null)!=(goalValues==null)))throw fail(Problem.INPUT);
        }catch(RuntimeException e){throw fail(Problem.INPUT);}
        for(Map.Entry<String,Object> e:profile.entrySet())validateProfile(e.getKey(),e.getValue());
        Map<String,Object> req=object("base_revision",anchor.revision);
        if(!profile.isEmpty())req.put("profile",profile);
        if(!resets.isEmpty())req.put("reset_profile",new ArrayList<>(resets));
        if(goalValues!=null){
            if(goalDate.getYear()<1||goalDate.getYear()>9999||!goalValues.keySet().equals(GOAL)||
               !bounded(goalValues.get("baseline"),0,MAX_REVISION)||!bounded(goalValues.get("deficit"),-MAX_REVISION,MAX_REVISION)||
               !bounded(goalValues.get("exerciseCredit"),0,1)||!bounded(goalValues.get("kcalFuzz"),0,MAX_REVISION)||
               !bounded(goalValues.get("kcalLow"),0,100))throw fail(Problem.INPUT);
            req.put("goal_today",object("date",goalDate.toString(),"value",goalValues));
        }
        return completedWrite(request(Route.PATCH,token,req,AUTH_LIMIT,anchor.revision),anchor.revision,true);
    }
    /** Movement of this cursor is strictly a read-invalidation hint, never settlement or visible journal data. */
    public WakeStream openEvents(Verified verified,long afterRevision) throws Failure {
        if(!isRevision(afterRevision))throw fail(Problem.INPUT);
        String token=bearer(verified);
        Reply reply=null;
        try{
            reply=engine.exchange(make(Route.EVENTS,token,null,""),true);
            if(reply.status!=200)throw checkedError(Route.EVENTS,reply,null);
            if(!type(reply,"text/event-stream")||!identityEncoding(reply))throw protocol();
            return new WakeStream(reply,Math.max(verified.revision,afterRevision));
        }catch(Failure e){close(reply);throw e;}
        catch(IOException|RuntimeException e){close(reply);throw fail(Problem.IO);}
    }
    public static final class WakeStream implements Closeable {
        private volatile Reply reply;private long after;
        private WakeStream(Reply r,long n){reply=r;after=n;}
        public Long nextRevision() throws Failure {
            Reply current=reply;
            if(current==null)return null;
            try {
                for(;;){
                    String id=null, event=null, data=null;int lines=0;
                    for(;;){
                        byte[] b=line(current.body);
                        if(b==null){close();return null;}
                        if(++lines>48)throw protocol();
                        String s=utf8(b);
                        if(s.isEmpty())break;
                        if(s.charAt(0)==':')continue;
                        int i=s.indexOf(':');
                        if(i<1)continue;
                        String v=s.substring(i+1);if(v.startsWith(" "))v=v.substring(1);
                        switch(s.substring(0,i)){
                            case "id":if(id!=null)throw protocol();id=v;break;
                            case "event":if(event!=null)throw protocol();event=v;break;
                            case "data":if(data!=null)throw protocol();data=v;break;
                            default:break; // No reconnect or delay directives are accepted from SSE.
                        }
                    }
                    if(!"ledger.changed".equals(event))continue;
                    if(id==null||data==null||!id.matches("(?:0|[1-9][0-9]{0,15})"))throw protocol();
                    Map<String,Object> v;
                    try{v=R1Json.object(data.getBytes(StandardCharsets.UTF_8));}catch(IOException malformed){throw protocol();}
                    long rev=revision(v.get("revision"));
                    if(Long.parseLong(id)!=rev||!(v.get("entities") instanceof List)||!v.containsKey("origin_device")||
                       (v.get("origin_device")!=null&&!(v.get("origin_device") instanceof String)))throw protocol();
                    List<?> list=(List<?>)v.get("entities");
                    if(!ENTITIES.containsAll(list)||list.size()>ENTITIES.size()||new HashSet<>(list).size()!=list.size())throw protocol();
                    if(rev<=after)continue;
                    after=rev;return rev;
                }
            }catch(Failure e){close();throw e;}
            catch(IOException|RuntimeException e){close();throw fail(Problem.IO);}
        }
        @Override public void close(){AndroidR1Transport.close(reply);reply=null;}
    }
    private static byte[] line(InputStream stream)throws IOException{
        ByteArrayOutputStream b=new ByteArrayOutputStream();
        for(;;){int x=stream.read();
            if(x<0)return null;
            if(x=='\n'){
                byte[] raw=b.toByteArray();
                return raw.length>0&&raw[raw.length-1]=='\r'?Arrays.copyOf(raw,raw.length-1):raw;
            }
            if(b.size()>=8192)throw protocol();
            b.write(x);
        }
    }
    private static String utf8(byte[] b)throws IOException{
        return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(java.nio.ByteBuffer.wrap(b)).toString();
    }
    private static Map<String,Object> object(Object... items){
        Map<String,Object> map=new LinkedHashMap<>();
        for(int i=0;i<items.length;i+=2)map.put((String)items[i],items[i+1]);return map;
    }
    private static boolean good(Pattern p,String v){return v!=null&&p.matcher(v).matches();}
    private static boolean isRevision(long r){return r>=0&&r<=MAX_REVISION;}
    private static long revision(Object o)throws Failure{
        if(!(o instanceof Long)||!isRevision((Long)o))throw protocol();return (Long)o;
    }
    private static boolean validLedger(Map<String,Object> data){
        if(data==null||!Arrays.asList(3,3L).contains(data.get("version")))return false;
        for(String k:BASE)if(!(data.get(k) instanceof List))return false;return true;
    }
    private static boolean bounded(Object v,long lo,long hi){
        if(!(v instanceof Number)||((v instanceof Double||v instanceof Float)&&!Double.isFinite(((Number)v).doubleValue())))return false;
        try{BigDecimal d=new BigDecimal(v.toString());return d.compareTo(BigDecimal.valueOf(lo))>=0&&d.compareTo(BigDecimal.valueOf(hi))<=0;}
        catch(RuntimeException e){return false;}
    }
    private static boolean integral(Object v){return v instanceof Byte||v instanceof Short||v instanceof Integer||v instanceof Long||v instanceof java.math.BigInteger;}
    private static void validateProfile(String k,Object v)throws Failure{
        boolean ok;
        switch(k){
            case "sex":ok="male".equals(v)||"female".equals(v);break;
            case "birthday":ok=calendar(v)!=null;break;
            case "age":ok=integral(v)&&bounded(v,0,150);break;
            case "height":ok=bounded(v,50,300);break;
            case "activity":ok=bounded(v,1,3);break;
            case "exerciseCredit":ok=bounded(v,0,1);break;
            case "kcalLow":ok=integral(v)&&bounded(v,0,100);break;
            case "targetWeight":ok=bounded(v,20,400);break;
            case "deficit":ok=integral(v)&&bounded(v,-100000,100000);break;
            case "tdeeOverride":ok=integral(v)&&bounded(v,1,100000);break;
            case "proTarget":ok=integral(v)&&bounded(v,1,10000);break;
            case "carbRange":case "carbTarget":ok=bounded(v,0,10000);break;
            case "kcalFuzz":ok=bounded(v,0,100000);break;
            default:ok=false;
        }
        if(!ok)throw fail(Problem.INPUT);
    }
    private static LocalDate calendar(Object d){
        if(!(d instanceof String)||!((String)d).matches("[0-9]{4}-[0-9]{2}-[0-9]{2}"))return null;
        try{LocalDate date=LocalDate.parse((String)d);return date.getYear()==0?null:date;}catch(DateTimeException e){return null;}
    }
    private String active(Lease l)throws Failure{
        if(l==null)throw fail(Problem.INPUT);
        if(!clock.instant().isBefore(l.expiresAt))throw fail(Problem.EXPIRED_LOCAL);return l.bearer;
    }
    private String bearer(Verified v)throws Failure{
        if(v==null||v.transport!=this)throw fail(Problem.OWNER_MISMATCH);return active(v.lease);
    }
    private Lease leaseResult(Map<String,Object> v,String expectedOwner)throws Failure{
        if(!(v.get("user") instanceof Map)||!(v.get("expires_at") instanceof String)||
          !(v.get("session_token") instanceof String))throw fail(Problem.AUTH_RESULT_UNKNOWN);
        Map<String,Object> u=R1Json.map(v.get("user"));
        if(!(u.get("owner_id") instanceof String)||!(u.get("username") instanceof String))throw fail(Problem.AUTH_RESULT_UNKNOWN);
        String owner=(String)u.get("owner_id");
        if(expectedOwner!=null&&!expectedOwner.equals(owner))throw fail(Problem.OWNER_MISMATCH);
        try{
            Instant end=OffsetDateTime.parse((String)v.get("expires_at")).toInstant();
            if(!clock.instant().isBefore(end))throw fail(Problem.AUTH_RESULT_UNKNOWN);
            return restoredLease(owner,(String)u.get("username"),(String)v.get("session_token"),end);
        }catch(DateTimeException|Failure e){throw fail(Problem.AUTH_RESULT_UNKNOWN);}
    }
    private static Ack completedWrite(Map<String,Object> r,long base,boolean patch)throws Failure{
        try{
            if(!Boolean.TRUE.equals(r.get("ok"))||(patch&&!(r.get("changed") instanceof Boolean)))throw protocol();
            boolean changed=!patch||(Boolean)r.get("changed");
            long n=revision(r.get("revision"));
            if(n!=(changed?base+1:base))throw protocol();return new Ack(n,changed);
        }catch(Failure e){throw fail(Problem.WRITE_UNCONFIRMED);}
    }
    private static boolean passwordSize(char[] text,int minimum){
        if(text==null)return false;
        int size=Character.codePointCount(text,0,text.length);
        return size>=minimum&&size<=1024;
    }
    private static final Pattern SESSION_ID=Pattern.compile("[A-Za-z0-9_-]{8,128}");
    Map<String,Object> securitySessions(Verified current)throws Failure{
        return request(Route.SESSIONS,bearer(current),null,AUTH_LIMIT,null);
    }
    Map<String,Object> securityRevoke(Verified current,String id)throws Failure{
        if(id==null||!SESSION_ID.matcher(id).matches())throw fail(Problem.INPUT);
        return request(Route.REVOKE,bearer(current),null,AUTH_LIMIT,null,id);
    }
    Map<String,Object> securityChange(Verified current,char[] old,char[] next)throws Failure{
        try{
            if(!passwordSize(old,1)||!passwordSize(next,8))throw fail(Problem.INPUT);
            return request(Route.CHANGE_PASSWORD,bearer(current),object("current_password",old,"new_password",next),AUTH_LIMIT,null);
        }finally{if(old!=null)Arrays.fill(old,'\0');if(next!=null)Arrays.fill(next,'\0');}
    }
    Map<String,Object> securityRecoveryRequest(String username)throws Failure{
        if(username==null||!USER.matcher(username).matches())throw fail(Problem.INPUT);
        return request(Route.RECOVERY_REQUEST,null,object("username",username),AUTH_LIMIT,null);
    }
    Map<String,Object> securityRecoveryReset(char[] code,char[] next)throws Failure{
        try{
            if(code==null||!TOKEN.matcher(java.nio.CharBuffer.wrap(code)).matches()||!passwordSize(next,8))throw fail(Problem.INPUT);
            return request(Route.RECOVERY_RESET,null,object("recovery_token",code,"new_password",next),AUTH_LIMIT,null);
        }finally{if(code!=null)Arrays.fill(code,'\0');if(next!=null)Arrays.fill(next,'\0');}
    }
    private Request make(Route route,String token,Map<String,Object> data,String suffix)throws Failure{
        try{return new Request(origin.resolve(route.path.substring(1)+suffix),route.method,token,
             data==null?null:R1Json.bytes(data,route==Route.PUT||route==Route.DELETE_MEAL?WRITE_LIMIT:AUTH_LIMIT));}
        catch(IOException|RuntimeException e){throw fail(Problem.INPUT);}
    }
    private Map<String,Object> request(Route route,String token,Map<String,Object> data,int limit,Long base)throws Failure{
        return request(route,token,data,limit,base,"");
    }
    private Map<String,Object> request(Route route,String token,Map<String,Object> data,int limit,Long base,String suffix)throws Failure{
        Request request=make(route,token,data,suffix);
        Reply reply=null;
        try{
            reply=engine.exchange(request,false);
            if(reply.status!=200)throw checkedError(route,reply,base);
            return json(reply,limit);
        }catch(Failure e){
            if(e.problem!=Problem.PROTOCOL)throw e;
            if(route.write())throw fail(Problem.WRITE_UNCONFIRMED,e.httpStatus);
            if(route.authChange())throw fail(Problem.AUTH_RESULT_UNKNOWN,e.httpStatus);
            throw e;
        }catch(javax.net.ssl.SSLException e){
            if(route==Route.LOGIN||route==Route.ME||route==Route.GET)throw fail(Problem.TLS);
            if(route.write())throw fail(Problem.WRITE_UNCONFIRMED);
            if(route.authChange())throw fail(Problem.AUTH_RESULT_UNKNOWN);
            throw fail(Problem.IO);
        }catch(IOException|RuntimeException e){
            if(route.write())throw fail(Problem.WRITE_UNCONFIRMED);
            if(route.authChange())throw fail(Problem.AUTH_RESULT_UNKNOWN);
            throw fail(Problem.IO);
        }finally{close(reply);if(request.body!=null)Arrays.fill(request.body,(byte)0);}
    }
    private static boolean type(Reply r,String expected){
        return r.mime!=null&&expected.equals(r.mime.split(";",2)[0].trim().toLowerCase(Locale.ROOT));
    }
    private static boolean identityEncoding(Reply r){return r.encoding==null||"identity".equalsIgnoreCase(r.encoding.trim());}
    private static Map<String,Object> json(Reply r,int limit)throws Failure{
        if(!type(r,"application/json")||!identityEncoding(r)||r.body==null||r.length>limit)throw fail(Problem.PROTOCOL,r.status);
        try{
            ByteArrayOutputStream b=new ByteArrayOutputStream();byte[] block=new byte[8192];
            for(int n;(n=r.body.read(block))!=-1;){
                if(n==0)throw protocol();if(n>limit-b.size())throw protocol();b.write(block,0,n);
            }
            if(r.length>=0&&r.length!=b.size())throw protocol();
            return R1Json.object(b.toByteArray());
        }catch(IOException|RuntimeException e){throw fail(Problem.PROTOCOL,r.status);}
    }
    private static Failure checkedError(Route route,Reply r,Long base)throws Failure{
        int status=r.status;
        if(status>=300&&status<400)return fail(Problem.REDIRECT,status);
        if((route==Route.CHANGE_PASSWORD&&status==401)||(route==Route.RECOVERY_RESET&&status==400)||(route==Route.REVOKE&&status==404)){
            Object label=json(r,AUTH_LIMIT).get("error");
            if("invalid_credentials".equals(label))return fail(Problem.INVALID_CREDENTIALS,status);
            if("invalid_recovery_token".equals(label))return fail(Problem.INVALID_RECOVERY,status);
            if("session_not_found".equals(label))return fail(Problem.SESSION_NOT_FOUND,status);
        }
        if(status==401)return fail(route==Route.LOGIN?Problem.INVALID_CREDENTIALS:Problem.UNAUTHORIZED,status);
        if(status==429)return fail(Problem.RATE_LIMITED,status);
        if(status>=500&&route==Route.LOGIN)return fail(Problem.UNAVAILABLE,status);
        if(status>=500)return fail(route.write()?Problem.WRITE_UNCONFIRMED:route.authChange()?Problem.AUTH_RESULT_UNKNOWN:Problem.UNAVAILABLE,status);
        if(status==409&&base!=null){
            Map<String,Object> value=json(r,AUTH_LIMIT);
            Object error=value.get("error");
            if("stale base_revision".equals(error)){
                long fresh=revision(value.get("revision"));
                if(fresh<=base)return fail(Problem.PROTOCOL,status);
                return new Failure(Problem.STALE_REVISION,status,fresh,null);
            }
            if(route==Route.PATCH&&"goal_date_not_editable".equals(error)){
                LocalDate d=calendar(value.get("ledger_date"));
                if(d==null)return fail(Problem.PROTOCOL,status);
                return new Failure(Problem.GOAL_DATE_NOT_EDITABLE,status,null,d);
            }
            if("snapshot_requires_review".equals(error))return fail(Problem.SNAPSHOT_REVIEW,status);
            if("revision_exhausted".equals(error))return fail(Problem.REVISION_EXHAUSTED,status);
            if("deletion_not_supported".equals(error))return fail(Problem.DELETION_UNSUPPORTED,status);
        }
        if(status>=400&&status<=499)return fail(Problem.HTTP_REJECTED,status);
        return fail(Problem.PROTOCOL,status);
    }
    private static void close(Reply r){if(r!=null)try{r.close();}catch(IOException ignored){}}

    // Package-private test seam. Only the public factory uses the real platform HTTPS engine.
    interface Engine { Reply exchange(Request req,boolean stream)throws IOException; }
    static final class Request {
        final URI uri;final String method,bearer;final byte[] body;
        private Request(URI url,String m,String b,byte[] d){uri=url;method=m;bearer=b;body=d;}
        @Override public String toString(){return "R1 request (private)";}
    }
    static final class Reply implements Closeable {
        final int status;final String mime,encoding;final long length;final InputStream body;private final Closeable end;
        Reply(int s,String t,String e,long n,InputStream body,Closeable end){status=s;mime=t;encoding=e;length=n;this.body=body;this.end=end;}
        @Override public void close()throws IOException{try{if(body!=null)body.close();}finally{end.close();}}
    }
    interface ConnectionOpener { HttpsURLConnection open(URI uri)throws IOException; }
    static final class PlatformHttps implements Engine {
        private final ConnectionOpener opener;
        PlatformHttps(){
            this(new ConnectionOpener(){
                @Override public HttpsURLConnection open(URI uri)throws IOException {
                    return (HttpsURLConnection)uri.toURL().openConnection(Proxy.NO_PROXY);
                }
            });
        }
        PlatformHttps(ConnectionOpener o){opener=Objects.requireNonNull(o);}
        private static final ScheduledThreadPoolExecutor CLOCK=new ScheduledThreadPoolExecutor(1,new ThreadFactory(){
            @Override public Thread newThread(Runnable r){
                Thread t=new Thread(r,"lean-r1-https-deadline");t.setDaemon(true);return t;
            }
        });
        static {CLOCK.setRemoveOnCancelPolicy(true);}
        @Override public Reply exchange(Request req,boolean stream)throws IOException{
            // Platform trust manager and hostname verifier are untouched. No proxy, trust exceptions or redirects.
            HttpsURLConnection h=opener.open(req.uri);
            h.setInstanceFollowRedirects(false);h.setUseCaches(false);h.setAllowUserInteraction(false);
            h.setConnectTimeout(CONNECT_MS);h.setReadTimeout(stream?STREAM_IDLE_MS:READ_MS);
            h.setRequestProperty("Accept-Encoding","identity");h.setRequestProperty("Cache-Control","no-store");
            h.setRequestProperty("Connection","close");
            h.setRequestProperty("Accept",stream?"text/event-stream":"application/json");
            ScheduledFuture<?> deadline=CLOCK.schedule(new Runnable(){@Override public void run(){h.disconnect();}},
                stream?STREAM_MAX_MS:WRITE_MS,TimeUnit.MILLISECONDS);
            try{
                try{h.setRequestMethod(req.method);}catch(ProtocolException e){throw fail(Problem.PLATFORM_UNSUPPORTED);}
                if(req.bearer!=null)h.setRequestProperty("Authorization","Bearer "+req.bearer);
                if(req.body!=null){
                    h.setDoOutput(true);h.setRequestProperty("Content-Type","application/json; charset=utf-8");
                    h.setFixedLengthStreamingMode(req.body.length);
                    try(OutputStream os=h.getOutputStream()){os.write(req.body);}
                }
                int status=h.getResponseCode();
                InputStream in=status>=300&&status<400?null:status>=400?h.getErrorStream():h.getInputStream();
                return new Reply(status,h.getContentType(),h.getHeaderField("Content-Encoding"),h.getContentLengthLong(),in,
                    new Closeable(){@Override public void close(){deadline.cancel(false);h.disconnect();}});
            }catch(IOException|RuntimeException e){deadline.cancel(false);h.disconnect();throw e;}
        }
    }
}
