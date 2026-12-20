package cn.lean.journal;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;
import java.util.regex.Pattern;

/** Narrow native lane. No JavaScript bridge export, background or snapshot authorization. */
final class NativeRecordGate {
    interface Journal {
        long generation();
        boolean confirmedEmptyBinding(String stableOwner,long localGeneration);
        // Native UI router must supply the completed, durable explicit save;
        // this is not JavaScript's put flag or a generic journal event.
        Edit readExplicitSave() throws IOException;
        boolean markAttempt(Edit edit,long firstPossibleRevision) throws IOException;
        default boolean acceptsOutbound(Edit edit,AndroidR1Transport.Ledger raw){return raw.readForOwner(edit.owner);}
        default String operation(Edit edit){return null;}
        default Map<String,Object> mutation(Edit edit){return null;}
        default boolean markMutation(Edit edit,long firstPossibleRevision,Map<String,Object> request)throws IOException{return false;}
        void notSent(Edit edit);
        void rejected(Edit edit);
    }
    interface ScopedReceipt {
        void remember(Map<String,Object> request,AndroidR1Transport.Ack ack)throws Exception;
    }
    static final class Edit {
        final String owner,table,id; final long generation;
        final boolean attempted,rejected,exactMeal;
        final Map<String,Object> oldRow,newRow;
        final String favoriteKey;final List<String> favoriteEvidence;
        Edit(String owner,String id,long generation,Map<String,Object> before,Map<String,Object> after,boolean attempted,boolean rejected){
            this(owner,"meals",id,generation,before,after,attempted,rejected);
        }
        Edit(String owner,String table,String id,long generation,Map<String,Object> before,Map<String,Object> after,boolean attempted,boolean rejected){
            this(owner,table,id,generation,before,after,attempted,rejected,false);
        }
        Edit(String owner,String table,String id,long generation,Map<String,Object> before,Map<String,Object> after,
             boolean attempted,boolean rejected,boolean exact){
            this.exactMeal=exact;
            this.owner=owner;this.table=table;this.id=id;this.generation=generation;this.attempted=attempted;this.rejected=rejected;
            oldRow=before==null?null:project(before);
            newRow=project(after);favoriteKey=null;favoriteEvidence=null;
        }
        private Edit(String owner,long generation,String key,List<String> evidence,boolean tried,boolean rejected){
            if(!FavoriteStringTicket.validEvidence(key,evidence))throw new IllegalArgumentException();
            this.owner=owner;exactMeal=false;table="favorites";id=null;this.generation=generation;attempted=tried;this.rejected=rejected;
            oldRow=null;newRow=null;favoriteKey=key;favoriteEvidence=Collections.unmodifiableList(new ArrayList<>(evidence));
        }
        static Edit favorite(String owner,long generation,String key,List<String> evidence,boolean tried,boolean rejected){
            return new Edit(owner,generation,key,evidence,tried,rejected);
        }
        boolean samePayload(Edit other){
            if(!table.equals(other.table)||exactMeal!=other.exactMeal)return false;
            return favoriteKey!=null?favoriteKey.equals(other.favoriteKey)&&favoriteEvidence.equals(other.favoriteEvidence):
                Objects.equals(id,other.id)&&sameProjected(newRow,other.newRow);
        }
        private static Map<String,Object> project(Map<String,Object> row){
            Map<String,Object> wire=new LinkedHashMap<>(row);
            wire.remove("photo");
            return Collections.unmodifiableMap(wire);
        }
    }
    static Map<String,Object> rawRow(Map<String,Object> raw,String table,String id)throws IOException{
        if(raw==null)return null;
        if(!(raw.get(table) instanceof List))throw new IOException("记录表需核对");
        Map<String,Object> found=null;
        for(Object item:(List<?>)raw.get(table)){
            if(!(item instanceof Map))throw new IOException("记录需核对");
            Map<String,Object> row=R1Json.map(item);
            if(id.equalsIgnoreCase(String.valueOf(row.get("id")))){
                if(found!=null)throw new IOException("重复记录需核对");
                found=row;
            }
        }
        return found;
    }
    static boolean mutationTable(String table){return Arrays.asList("meals","exercises","weights","customFoods").contains(table);}
    enum Outcome { APPLIED_CLOUD, ALREADY_VISIBLE, KIND_UNSUPPORTED, STALE, REVIEW, OFFLINE, UNCONFIRMED }
    private static final Pattern UUID=Pattern.compile("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}",Pattern.CASE_INSENSITIVE);
    private static final Set<String> FIELDS=new HashSet<>(Arrays.asList("id","date","meal","name","grams","kcal","carbs","fat","protein","servings","unit","ts"));
    private final NativeSessionAuthority authority; private final AndroidR1Transport wire; private final Journal journal;
    private final boolean retryExerciseAdds;
    private final ScopedReceipt scopedReceipt;
    NativeRecordGate(NativeSessionAuthority a,AndroidR1Transport t,Journal j){this(a,t,j,false);}
    NativeRecordGate(NativeSessionAuthority a,AndroidR1Transport t,Journal j,boolean retryExerciseAdds){
        this(a,t,j,retryExerciseAdds,null);
    }
    NativeRecordGate(NativeSessionAuthority a,AndroidR1Transport t,Journal j,boolean retryExerciseAdds,ScopedReceipt scopedReceipt){
        authority=a;wire=t;journal=j;this.retryExerciseAdds=retryExerciseAdds;this.scopedReceipt=scopedReceipt;
    }
    static boolean typed(String table){return "weights".equals(table)||"exercises".equals(table)||SevenRecordProjection.manualTemplate(table)||"feed".equals(table);}
    static boolean strictMarks(Map<String,Object> raw,String table,String id){
        Object marks=raw.get("_tombstones");
        if(marks==null)return true;
        if(!(marks instanceof List))return false;
        Set<String> known=new HashSet<>(Arrays.asList("meals","exercises","weights","customFoods","customExercises","feed","favorites"));
        for(Object mark:(List<?>)marks){
            if(!(mark instanceof Map))return false;
            Map<?,?> entry=(Map<?,?>)mark;
            Object type=entry.get("entity"), k=entry.get("id");
            if(!known.contains(type)||!(k instanceof String)||!UUID.matcher((String)k).matches()||
                table.equals(type)&&id.equalsIgnoreCase((String)k))return false;
        }
        return true;
    }
    static boolean valid(Edit edit){
        if("feed".equals(edit.table)&&edit.oldRow!=null||edit.id==null||!UUID.matcher(edit.id).matches()||!edit.id.equals(edit.newRow.get("id"))||
           !FIELDS.containsAll(edit.newRow.keySet())||!(edit.newRow.get("name") instanceof String)||
           ((String)edit.newRow.get("name")).trim().isEmpty())return false;
        Object day=edit.newRow.get("date");try{if(!(day instanceof String)||!LocalDate.parse((String)day).toString().equals(day))return false;}
        catch(RuntimeException invalid){return false;}
        if(!Arrays.asList("breakfast","lunch","dinner","snack").contains(edit.newRow.get("meal")))return false;
        for(String k:Arrays.asList("grams","kcal","carbs","fat","protein","servings","ts"))if(edit.newRow.containsKey(k)){
            Object v=edit.newRow.get(k);
            if(!(v instanceof Number)||!Double.isFinite(((Number)v).doubleValue())||
               ((Number)v).doubleValue()<0||((Number)v).doubleValue()>AndroidR1Transport.MAX_REVISION)return false;
        }
        Object unit=edit.newRow.get("unit");
        return !edit.newRow.containsKey("unit")||unit instanceof String&&((String)unit).length()<=32;
    }
    private static boolean same(Map<String,Object> a,Map<String,Object> b,String k){
        if(a.containsKey(k)!=b.containsKey(k))return false;
        Object x=a.get(k),y=b.get(k);
        if(x instanceof Number&&y instanceof Number){
            try{return new BigDecimal(x.toString()).compareTo(new BigDecimal(y.toString()))==0;}
            catch(NumberFormatException bad){return false;}
        }
        return Objects.equals(x,y);
    }
    static boolean sameProjected(Map<String,Object> left,Map<String,Object> right){
        if(!left.keySet().equals(right.keySet()))return false;
        for(String k:left.keySet())if(!same(left,right,k))return false;
        return true;
    }
    // On a pre-existing row, require each edited field's original or desired value.
    // Only fields present in the preimage may be explicitly cleared.
    static Map<String,Object> candidate(Map<String,Object> raw,Edit edit){
        if(raw==null)return null;
        if(edit.favoriteKey!=null){
            FavoriteStringTicket.Proposal p=FavoriteStringTicket.projectDurable(raw,edit.favoriteKey,edit.favoriteEvidence);
            return p.state==FavoriteStringTicket.State.ALREADY_PRESENT?raw:p.document;
        }
        if(typed(edit.table)){
            if("feed".equals(edit.table)&&edit.oldRow!=null||edit.id==null||!UUID.matcher(edit.id).matches()||!edit.id.equals(edit.newRow.get("id"))||
               !strictMarks(raw,edit.table,edit.id))return null;
            return SevenRecordProjection.overlay(raw,edit.table,edit.oldRow,edit.newRow);
        }
        if(!"meals".equals(edit.table)||!valid(edit)||!(raw.get("meals") instanceof List))return null;
        if(raw.containsKey("_tombstones")){
            Object marks=raw.get("_tombstones");
            if(marks!=null){
                if(!(marks instanceof List))return null;
                for(Object mark:(List<?>)marks){
                    if(!(mark instanceof Map))return null;
                    Map<?,?> x=(Map<?,?>)mark;
                    if(!(x.get("entity") instanceof String)||!(x.get("id") instanceof String)
                        ||!UUID.matcher((String)x.get("id")).matches())return null;
                    if("meals".equals(x.get("entity"))&&edit.id.equalsIgnoreCase((String)x.get("id")))return null;
                }
            }
        }
        List<Object> meals=new ArrayList<>((List<?>)raw.get("meals"));
        int found=-1;
        for(int i=0;i<meals.size();i++){
            Object v=meals.get(i);
            if(!(v instanceof Map))return null;
            Object id=((Map<?,?>)v).get("id");
            // Non-target legacy rows are carried byte-for-byte in the snapshot.
            if(id instanceof String&&edit.id.equalsIgnoreCase((String)id)){if(found!=-1)return null;found=i;}
        }
        if(found<0){
            if(edit.oldRow!=null)return null;
            meals.add(new LinkedHashMap<>(edit.newRow));
        }else{
            Map<String,Object> actual=R1Json.map(meals.get(found));
            if(!edit.id.equals(actual.get("id")))return null;
            if(edit.exactMeal){
                Map<String,Object> visible=NativeQuickMeal.project(actual);
                if(sameProjected(visible,edit.newRow))return raw;
                if(edit.oldRow==null||!sameProjected(visible,edit.oldRow))return null;
            }
            if(edit.oldRow==null){
                for(String k:FIELDS)if(!same(actual,edit.newRow,k))return null;
                return raw;
            }
            if(!edit.id.equals(edit.oldRow.get("id")))return null;
            Map<String,Object> changed=new LinkedHashMap<>(actual);
            for(String k:FIELDS)if(!same(edit.oldRow,edit.newRow,k)){
                if(!same(edit.oldRow,actual,k)&&!same(edit.newRow,actual,k))return null;
                if(edit.newRow.containsKey(k))changed.put(k,edit.newRow.get(k));
                else if("kcal".equals(k))return null;
                else changed.remove(k);
            }
            if(changed.equals(actual))return raw;
            meals.set(found,changed);
        }
        Map<String,Object> next=new LinkedHashMap<>(raw);next.put("meals",meals);return next;
    }
    Outcome submit(long floor)throws IOException,NativeSessionAuthority.Failure{
        return submit(floor,()->true,null);
    }
    Outcome submit(long floor,java.util.function.BooleanSupplier live,Edit exactUnsent)throws IOException,NativeSessionAuthority.Failure{
        if(!live.getAsBoolean())return Outcome.STALE;
        Edit edit=journal.readExplicitSave();
        if(edit==null)return Outcome.KIND_UNSUPPORTED;
        if(exactUnsent!=null&&(edit.attempted!=exactUnsent.attempted||!edit.owner.equals(exactUnsent.owner)||
            edit.generation!=exactUnsent.generation||!edit.samePayload(exactUnsent)))return Outcome.STALE;
        if(edit.rejected)return Outcome.REVIEW;
        NativeSessionAuthority.Lease cap=authority.leaseForBoundRead(edit.owner);
        if(cap==null||!cap.owner.equals(edit.owner)||journal.generation()!=edit.generation)return Outcome.STALE;
        final AndroidR1Transport.Verified owner;
        final AndroidR1Transport.Ledger raw;
        try{
            owner=authority.read(cap,session->{
                if(!live.getAsBoolean())throw new NativeSessionAuthority.Failure(NativeSessionAuthority.Kind.STALE);
                try{return wire.verify(AndroidR1Transport.fromBoundSession(session.owner,session.token,session.expires),session.owner);}
                catch(AndroidR1Transport.Failure fail){
                    if(fail.problem==AndroidR1Transport.Problem.PROTOCOL)
                        throw new NativeSessionAuthority.Failure(NativeSessionAuthority.Kind.WRONG_OWNER);
                    throw AndroidR1Wiring.fault(fail);
                }
            });
            if(!live.getAsBoolean()||journal.generation()!=edit.generation)return Outcome.STALE;
            raw=authority.read(cap,session->{
                if(!live.getAsBoolean())throw new NativeSessionAuthority.Failure(NativeSessionAuthority.Kind.STALE);
                try{return wire.get(owner,floor);}
                catch(AndroidR1Transport.Failure fail){throw AndroidR1Wiring.fault(fail);}
            });
        }catch(NativeSessionAuthority.Failure fail){
            if(!live.getAsBoolean())return Outcome.STALE;
            if(fail.kind==NativeSessionAuthority.Kind.OFFLINE)return edit.attempted?Outcome.UNCONFIRMED:Outcome.OFFLINE;
            throw fail;
        }
        if(!live.getAsBoolean()||journal.generation()!=edit.generation)return Outcome.STALE;
        if(!journal.acceptsOutbound(edit,raw))return edit.attempted?Outcome.UNCONFIRMED:Outcome.REVIEW;
        // Check the authenticated deletion before retrying even an uncertain mutation.
        if(NativeExerciseOutbox.marked(raw.data(),edit.table,edit.id))
            return rawRow(raw.data(),edit.table,edit.id)==null?Outcome.ALREADY_VISIBLE:Outcome.REVIEW;
        Map<String,Object> replay=edit.attempted?journal.mutation(edit):null;
        if(replay!=null)return owner.recordMutations?mutateChecked(cap,owner,edit,replay,()->live.getAsBoolean()&&journal.acceptsOutbound(edit,raw)):Outcome.UNCONFIRMED;
        Map<String,Object> cloud=raw.data();
        if(cloud==null){
            if(edit.attempted)return Outcome.UNCONFIRMED;
            if(raw.revision!=0||edit.oldRow!=null||!journal.confirmedEmptyBinding(cap.owner,edit.generation))
                return Outcome.REVIEW;
            cloud=new LinkedHashMap<>();
            cloud.put("version",3);
            for(String table:Arrays.asList("meals","exercises","weights","customFoods"))cloud.put(table,Collections.emptyList());
        }
        if(!raw.supportsRecordMutations()&&(retryExerciseAdds&&!"exercises".equals(edit.table)||
            "exercises".equals(edit.table)&&edit.oldRow!=null))return Outcome.REVIEW;
        Map<String,Object> body=candidate(cloud,edit);
        if(body==null)return edit.attempted?Outcome.UNCONFIRMED:Outcome.REVIEW;
        if(body==cloud)return Outcome.ALREADY_VISIBLE;
        // A previous send has no reliable rejection receipt: GET can prove
        // presence, but not absence or that replay would be safe.
        if(edit.attempted)return Outcome.UNCONFIRMED;
        if(raw.revision>=AndroidR1Transport.MAX_REVISION)return Outcome.REVIEW;
        final boolean[] stillCurrent={false};
        authority.apply(cap,()->stillCurrent[0]=live.getAsBoolean()&&journal.generation()==edit.generation&&journal.acceptsOutbound(edit,raw));
        if(raw.supportsRecordMutations()&&mutationTable(edit.table)){
            String op=journal.operation(edit);
            if(op==null||!stillCurrent[0])return Outcome.STALE;
            Map<String,Object> request=AndroidR1Transport.recordRequest(op,edit.table,edit.id,raw.revision,
                rawRow(raw.data(),edit.table,edit.id),rawRow(body,edit.table,edit.id));
            if(!live.getAsBoolean()||!journal.markMutation(edit,raw.revision+1,request))return Outcome.STALE;
            return mutateChecked(cap,owner,edit,request,()->live.getAsBoolean()&&journal.acceptsOutbound(edit,raw));
        }
        if(!stillCurrent[0]||!live.getAsBoolean()||!journal.markAttempt(edit,raw.revision+1))return Outcome.STALE;
        try{authority.apply(cap,()->stillCurrent[0]=live.getAsBoolean()&&journal.generation()==edit.generation&&journal.acceptsOutbound(edit,raw));}
        catch(NativeSessionAuthority.Failure stale){journal.notSent(edit);throw stale;}
        if(!stillCurrent[0]||!live.getAsBoolean()){journal.notSent(edit);return Outcome.STALE;}
        try{wire.legacyPut(raw,body);}
        catch(AndroidR1Transport.Failure e){
            if(e.problem==AndroidR1Transport.Problem.WRITE_UNCONFIRMED)return Outcome.UNCONFIRMED;
            if((edit.exactMeal||retryExerciseAdds&&"exercises".equals(edit.table)&&edit.oldRow==null)&&
               e.problem==AndroidR1Transport.Problem.STALE_REVISION){
                journal.notSent(edit);return Outcome.STALE;
            }
            if(e.problem==AndroidR1Transport.Problem.STALE_REVISION||
                e.problem==AndroidR1Transport.Problem.SNAPSHOT_REVIEW||e.problem==AndroidR1Transport.Problem.DELETION_UNSUPPORTED){
                journal.rejected(edit);return Outcome.REVIEW;
            }
            throw e;
        }
        authority.apply(cap,()->stillCurrent[0]=live.getAsBoolean()&&journal.generation()==edit.generation);
        return stillCurrent[0]?Outcome.APPLIED_CLOUD:Outcome.STALE;
    }
    private Outcome mutateChecked(NativeSessionAuthority.Lease cap,AndroidR1Transport.Verified who,Edit edit,
                                 Map<String,Object> request,java.util.function.BooleanSupplier live)
            throws NativeSessionAuthority.Failure {
        final boolean[] current={false};
        authority.apply(cap,()->current[0]=live.getAsBoolean()&&journal.generation()==edit.generation);
        if(!current[0])return Outcome.STALE;
        final AndroidR1Transport.Ack ack;
        try{ack=wire.mutateRecord(who,request);}
        catch(AndroidR1Transport.Failure failure){
            if(failure.problem==AndroidR1Transport.Problem.RECORD_REVIEW){journal.rejected(edit);return Outcome.REVIEW;}
            if(failure.problem==AndroidR1Transport.Problem.WRITE_UNCONFIRMED)return Outcome.UNCONFIRMED;
            throw AndroidR1Wiring.fault(failure);
        }
        final boolean[] receiptSaved={true};
        authority.apply(cap,()->{
            current[0]=live.getAsBoolean()&&journal.generation()==edit.generation;
            if(current[0]&&scopedReceipt!=null)try{scopedReceipt.remember(request,ack);}
            catch(Exception unavailable){receiptSaved[0]=false;}
        });
        return !current[0]?Outcome.STALE:receiptSaved[0]?Outcome.APPLIED_CLOUD:Outcome.UNCONFIRMED;
    }

}
