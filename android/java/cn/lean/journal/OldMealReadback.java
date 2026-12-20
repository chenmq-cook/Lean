package cn.lean.journal;
import java.io.IOException;
import java.math.BigDecimal;
import java.util.*;
import java.util.regex.Pattern;

/** Observes one old dispatched attempt; never authorizes or issues a PUT. */
final class OldMealReadback {
    enum Outcome { ABSENT, REVIEW, MATCH_OBSERVED, STALE }
    private static final Pattern UUID=Pattern.compile("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}",Pattern.CASE_INSENSITIVE);
    private static final Set<String> FIELDS=new HashSet<>(Arrays.asList("id","date","meal","name","grams","kcal","carbs","fat","protein","servings","unit","ts"));
    static final class Attempt {
        final String op,owner,restoreEpoch,table,id;
        final long floor;
        final Map<String,Object> target;
        final String favoriteKey;final List<String> favoriteEvidence;
        Attempt(String op,String owner,String restoreEpoch,String id,long floor,Map<String,Object> completeProjection){
            this(op,owner,restoreEpoch,"meals",id,floor,completeProjection);
        }
        Attempt(String op,String owner,String restoreEpoch,String table,String id,long floor,Map<String,Object> completeProjection){
            if(!UUID.matcher(id).matches()||!id.equals(completeProjection.get("id"))||floor<0||
               !("meals".equals(table)?FIELDS.containsAll(completeProjection.keySet()):
                 NativeRecordGate.typed(table)&&completeProjection.equals(SevenRecordProjection.businessRow(table,completeProjection))))
                throw new IllegalArgumentException();
            this.table=table;
            this.op=Objects.requireNonNull(op);this.owner=Objects.requireNonNull(owner);
            this.restoreEpoch=Objects.requireNonNull(restoreEpoch);this.id=id;this.floor=floor;
            this.target=Collections.unmodifiableMap(new LinkedHashMap<>(completeProjection));favoriteKey=null;favoriteEvidence=null;
        }
        private Attempt(String op,String owner,String restore,String key,long floor,List<String> evidence){
            if(!UUID.matcher(op).matches()||floor<1||!FavoriteStringTicket.validEvidence(key,evidence))throw new IllegalArgumentException();
            this.op=op;this.owner=owner;restoreEpoch=restore;table="favorites";id=null;this.floor=floor;target=null;
            favoriteKey=key;favoriteEvidence=Collections.unmodifiableList(new ArrayList<>(evidence));
        }
        static Attempt favorite(String op,String owner,String restore,String key,long floor,List<String> evidence){
            return new Attempt(op,owner,restore,key,floor,evidence);
        }
        boolean samePayload(Attempt other){
            if(!table.equals(other.table))return false;
            return favoriteKey!=null?favoriteKey.equals(other.favoriteKey)&&favoriteEvidence.equals(other.favoriteEvidence):
                Objects.equals(id,other.id)&&NativeRecordGate.sameProjected(target,other.target);
        }
    }
    interface Journal {
        // Only committed+attempted+unknown old op, not a fresh, rejected, or restoreHold ticket.
        Attempt oldAttempt(String owner);
        String restoreEpoch();
        // Atomic exact old-op CAS. May remove only oldAttempt; never write diary or remove newer intent.
        boolean retireOldIfUnchanged(Attempt expected);
        // Optional same-account, GET-only conflict quarantine. This never
        // converts an unknown result into a successful receipt.
        default void diverged(Attempt expected,AndroidR1Transport.Ledger fresh){}
    }
    private final NativeSessionAuthority authority;private final AndroidR1Transport transport;private final Journal journal;
    OldMealReadback(NativeSessionAuthority a,AndroidR1Transport t,Journal j){authority=a;transport=t;journal=j;}
    private boolean sameScope(NativeSessionAuthority.Lease lease,Attempt old)throws NativeSessionAuthority.Failure{
        final boolean[] v={false};
        authority.apply(lease,()->v[0]=old.owner.equals(lease.owner)&&old.restoreEpoch.equals(journal.restoreEpoch()));return v[0];
    }
    Outcome reconcile(String owner)throws IOException,NativeSessionAuthority.Failure{
        return reconcile(owner,()->true);
    }
    Outcome reconcile(String owner,java.util.function.BooleanSupplier live)throws IOException,NativeSessionAuthority.Failure{
        if(!live.getAsBoolean())return Outcome.STALE;
        NativeSessionAuthority.Lease access=authority.leaseForBoundRead(owner);
        if(access==null||!owner.equals(access.owner))return Outcome.STALE;
        Attempt old=journal.oldAttempt(access.owner);
        if(old==null)return Outcome.ABSENT;
        if(!live.getAsBoolean()||!sameScope(access,old))return Outcome.STALE;
        AndroidR1Transport.Verified verified=authority.read(access,session->{
            if(!live.getAsBoolean())throw new NativeSessionAuthority.Failure(NativeSessionAuthority.Kind.STALE);
            try{return transport.verify(AndroidR1Transport.fromBoundSession(session.owner,session.token,session.expires),owner);}
            catch(AndroidR1Transport.Failure f){
                if(f.problem==AndroidR1Transport.Problem.PROTOCOL)
                    throw new NativeSessionAuthority.Failure(NativeSessionAuthority.Kind.WRONG_OWNER);
                throw AndroidR1Wiring.fault(f);
            }
        });
        if(!live.getAsBoolean()||!sameScope(access,old))return Outcome.STALE;
        final AndroidR1Transport.Ledger cloud;
        try{
            cloud=authority.read(access,session->{
                if(!live.getAsBoolean())throw new NativeSessionAuthority.Failure(NativeSessionAuthority.Kind.STALE);
                try{return transport.get(verified,old.floor);}
                catch(AndroidR1Transport.Failure f){throw AndroidR1Wiring.fault(f);}
            });
        }catch(NativeSessionAuthority.Failure f){
            if(f.kind==NativeSessionAuthority.Kind.UNKNOWN||f.kind==NativeSessionAuthority.Kind.OFFLINE)return Outcome.REVIEW;
            throw f;
        }
        if(!live.getAsBoolean()||!sameScope(access,old))return Outcome.STALE;
        if(!matches(cloud.data(),old)){
            if(cloud.revision>=old.floor&&cloud.readForOwner(access.owner)&&cloud.data()!=null)
                authority.apply(access,()->{
                    if(live.getAsBoolean()&&old.restoreEpoch.equals(journal.restoreEpoch()))
                        journal.diverged(old,cloud);
                });
            return Outcome.REVIEW;
        }
        final boolean[] retired={false};
        authority.apply(access,()->{
            if(live.getAsBoolean()&&old.restoreEpoch.equals(journal.restoreEpoch()))retired[0]=journal.retireOldIfUnchanged(old);
        });
        return retired[0]?Outcome.MATCH_OBSERVED:Outcome.STALE;
    }
    static boolean matches(Map<String,Object> data,Attempt old){
        if(old.favoriteKey!=null)return FavoriteStringTicket.projectDurable(data,old.favoriteKey,old.favoriteEvidence).state==
            FavoriteStringTicket.State.ALREADY_PRESENT;
        if(data==null||!(data.get(old.table) instanceof List))return false;
        if(NativeRecordGate.typed(old.table)){
            if(!NativeRecordGate.strictMarks(data,old.table,old.id))return false;
            int exact=0,day=0;
            for(Object obj:(List<?>)data.get(old.table)){
                if(!(obj instanceof Map))return false;
                Map<String,Object> row=R1Json.map(obj);
                if("weights".equals(old.table)&&Objects.equals(row.get("date"),old.target.get("date")))day++;
                Object id=row.get("id");
                if(!(id instanceof String)||!old.id.equalsIgnoreCase((String)id))continue;
                if(!old.id.equals(id)||++exact!=1||!NativeRecordGate.sameProjected(SevenRecordProjection.businessRow(old.table,row),old.target))
                    return false;
            }
            return exact==1&&(!"weights".equals(old.table)||day==1);
        }
        Object markers=data.get("_tombstones");
        if(markers!=null){
            if(!(markers instanceof List))return false;
            for(Object raw:(List<?>)markers){
                if(!(raw instanceof Map))return false;
                Map<?,?> marker=(Map<?,?>)raw;
                if(!(marker.get("entity") instanceof String)||!(marker.get("id") instanceof String)||
                    !UUID.matcher((String)marker.get("id")).matches())return false;
                if("meals".equals(marker.get("entity"))&&old.id.equalsIgnoreCase((String)marker.get("id")))return false;
            }
        }
        int count=0;
        for(Object obj:(List<?>)data.get("meals")){
            if(!(obj instanceof Map))return false;
            Map<?,?> r=(Map<?,?>)obj;Object id=r.get("id");
            if(!(id instanceof String)||!old.id.equalsIgnoreCase((String)id))continue;
            if(!old.id.equals(id)||++count!=1)return false;
            for(String field:FIELDS)if(old.target.containsKey(field)!=r.containsKey(field)||!sameValue(old.target.get(field),r.get(field)))return false;
        }
        return count==1;
    }
    private static boolean sameValue(Object a,Object b){
        if(a instanceof Number&&b instanceof Number)try{
            return new BigDecimal(a.toString()).compareTo(new BigDecimal(b.toString()))==0;
        }catch(NumberFormatException nonfinite){return false;}
        return Objects.equals(a,b);
    }
}
