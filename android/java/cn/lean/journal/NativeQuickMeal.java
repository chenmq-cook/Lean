package cn.lean.journal;

import java.io.IOException;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.util.*;

/** One meal from the native bound journal. Displayed fields are a read precondition only. */
final class NativeQuickMeal {
    private static final Set<String> FIELDS=new LinkedHashSet<>(Arrays.asList(
        "id","date","meal","name","grams","kcal","carbs","fat","protein","servings","unit","ts"));
    static final class Chosen {
        final String action,day,id;
        final byte[] before;
        final Map<String,Object> source;
        final NativeSessionAuthority.LocalEditScope scope;
        final String epoch;
        boolean consumed;
        Chosen(String op,String date,String key,byte[] prior,Map<String,Object> stored,
               NativeSessionAuthority.LocalEditScope scope,String epoch){
            action=op;day=date;id=key;before=prior;source=stored;this.scope=scope;this.epoch=epoch;
        }
    }
    static final class Undo {
        final String owner,epoch;
        final Map<String,Object> prior,after;
        final long until;
        Undo(Chosen edit,Map<String,Object> row,long now){
            owner=edit.scope.documentOwner;epoch=edit.epoch;prior=edit.source;after=row;until=now+8_000_000_000L;
        }
    }
    static Map<String,Object> extra(Map<String,Object> row){
        Map<String,Object> extra=new TreeMap<>(row);
        extra.keySet().removeAll(FIELDS);
        if(extra.get("photo")==null||"".equals(extra.get("photo")))extra.remove("photo");
        return extra;
    }
    static String opaqueDigest(Map<String,Object> row)throws Exception{
        return ConfirmedForegroundBase.digest(R1Json.bytes(extra(row),Journal.MAX_DOC));
    }
    static Map<String,Object> project(Map<String,Object> row){
        Map<String,Object> m=new LinkedHashMap<>(row);m.keySet().retainAll(FIELDS);return m;
    }
    private static void require(boolean ok)throws IOException{if(!ok)throw new IOException("原记录已变化或不支持，请核对后重试。");}
    static Chosen choose(Map<String,Object> locator,byte[] before,NativeSessionAuthority.LocalEditScope scope,String epoch)throws Exception{
        require(locator.size()==3&&locator.get("op") instanceof String&&locator.get("day") instanceof String&&
            locator.get("seen") instanceof Map&&epoch!=null&&scope!=null);
        String op=(String)locator.get("op"),day=(String)locator.get("day");
        require(Arrays.asList("plus","minus","double","half","custom","repeat","undo").contains(op));
        require(day.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")&&LocalDate.parse(day).getYear()>0);
        Map<String,Object> seen=R1Json.map(locator.get("seen"));
        require(seen.get("id") instanceof String);
        String id=(String)seen.get("id");
        Map<String,Object> data=R1Json.object(before);
        require(Long.valueOf(3).equals(data.get("version"))&&data.get("meals") instanceof List&&
            NativeRecordGate.strictMarks(data,"meals",id));
        Map<String,Object> source=null;
        for(Object meal:(List<?>)data.get("meals")){
            require(meal instanceof Map);
            Map<String,Object> row=R1Json.map(meal);
            if(row.get("id") instanceof String&&id.equalsIgnoreCase((String)row.get("id"))){
                require(source==null&&id.equals(row.get("id")));
                source=project(row);
            }
        }
        require(source!=null&&NativeRecordGate.sameProjected(source,seen)&&
            ("repeat".equals(op)||day.equals(source.get("date")))&&
            NativeRecordGate.valid(new NativeRecordGate.Edit(scope.documentOwner,id,0,null,source,false,false))&&
            ((String)source.get("name")).length()<=240&&source.containsKey("kcal")&&number(source,"kcal")>=0);
        return new Chosen(op,day,id,before,source,scope,epoch);
    }
    static double number(Map<String,Object> row,String key){
        Object value=row.get(key);return value instanceof Number?((Number)value).doubleValue():0;
    }
    private static double round(double quantity){return Math.round(quantity*100d)/100d;}
    static String mealAt(java.time.Instant time){
        int h=time.atOffset(RebuiltSync.LEDGER_ZONE).getHour();
        return h<10?"breakfast":h<15?"lunch":h<21?"dinner":"snack";
    }
    static Map<String,Object> target(Chosen edit,double custom,Undo last,ZonedDateTime now)throws Exception{
        Map<String,Object> source=edit.source,to=new LinkedHashMap<>(source);
        if("repeat".equals(edit.action)){
            to.put("id",UUID.randomUUID().toString());to.put("date",edit.day);
            to.put("meal",mealAt(now.toInstant()));
            to.put("ts",now.toInstant().toEpochMilli());
        }else if("undo".equals(edit.action)){
            require(last!=null&&last.owner.equals(edit.scope.documentOwner)&&last.epoch.equals(edit.epoch)&&
                System.nanoTime()-last.until<=0&&NativeRecordGate.sameProjected(source,last.after));
            to=new LinkedHashMap<>(last.prior);
            // The wire never deletes a legacy field. Zero denotes the original hand-entered unit.
            if(!to.containsKey("servings"))to.put("servings",0L);
        }else{
            double base=number(source,"servings"),grams=number(source,"grams");
            if(base<=0){require(grams<=0&&"plus".equals(edit.action));base=1;}
            double next;
            switch(edit.action){
                case "plus":next=round(base+1);break;
                case "minus":require(base>1);next=round(base-1);break;
                case "double":next=round(base*2);break;
                case "half":next=round(base/2);break;
                case "custom":next=round(custom);break;
                default:throw new IOException("无法识别本次操作。");
            }
            require(next>0&&next<=100000&&next!=base);
            double scale=next/base;
            to.put("servings",next);
            if(grams>0)to.put("grams",Math.max(1,Math.round(grams*scale)));
            for(String key:Arrays.asList("kcal","carbs","fat","protein"))
                if(source.containsKey(key))to.put(key,number(source,key)*scale);
        }
        require(NativeRecordGate.valid(new NativeRecordGate.Edit(edit.scope.documentOwner,(String)to.get("id"),0,
            null,to,false,false))&&to.containsKey("kcal")&&number(to,"kcal")>=0&&number(to,"kcal")<=100000);
        return R1Json.object(R1Json.bytes(to,8192));
    }
    /**
     * Replay authenticated, supported remote changes from the real common base.
     * A quick receipt is not authority to overwrite the diary. First prove that
     * every local change is a quantity or repeat already present in this GET.
     * Present the old quantities to the normal typed planner, retaining any
     * physical attachment. Repeat rows are re-inserted in server order exactly
     * once. A mismatch, missing ID, opaque change or unknown lane stops the plan.
     */
    static ForegroundMealPlan.Plan catchup(AndroidR1Foreground.Binding scope,long revision,
        Map<String,Object> base,Map<String,Object> disk,long next,Map<String,Object> cloud,
        java.time.Instant started,java.time.Instant now){
        return catchup(scope,revision,base,disk,next,cloud,started,now,false);
    }
    static ForegroundMealPlan.Plan catchup(AndroidR1Foreground.Binding scope,long revision,
        Map<String,Object> base,Map<String,Object> disk,long next,Map<String,Object> cloud,
        java.time.Instant started,java.time.Instant now,boolean nativeProof){
        if(next<=revision||cloud==null||!(cloud.get("meals") instanceof List))return null;
        Map<String,Object> old=new LinkedHashMap<>(base),here=new LinkedHashMap<>(disk);
        int settings=nativeProof?NativeSaveEvidence.restoreEchoes(base,here,cloud):0;
        if(settings<0)return null;
        boolean retain=nativeProof&&NativeSaveEvidence.retainTemplates(base,disk,cloud);
        if(retain)here.put("customFoods",base.get("customFoods"));
        Object b=old.remove("meals"),l=here.remove("meals");
        if(!(b instanceof List)||!(l instanceof List)||!VerifiedBatch.same(old,here))return null;
        List<?> before=(List<?>)b,current=(List<?>)l;
        if(current.size()<before.size())return null;
        Map<String,Map<String,Object>> incoming=new HashMap<>();
        for(Object o:(List<?>)cloud.get("meals")){
            if(!(o instanceof Map))return null;
            Map<String,Object> row=R1Json.map(o);
            if(!row.containsKey("id")||row.get("id")==null||"".equals(row.get("id")))continue;
            if(!(row.get("id") instanceof String)||incoming.put((String)row.get("id"),row)!=null)return null;
        }
        List<Object> masked=new ArrayList<>();
        Set<String> seen=new HashSet<>();
        List<String> amounts=Arrays.asList("servings","grams","kcal","carbs","fat","protein");
        int repeats=0,changed=settings;
        for(int i=0;i<current.size();i++){
            if(!(current.get(i) instanceof Map))return null;
            Map<String,Object> actual=new LinkedHashMap<>(R1Json.map(current.get(i)));
            if(!actual.containsKey("id")||actual.get("id")==null||"".equals(actual.get("id"))){
                if(i>=before.size()||!VerifiedBatch.same(actual,before.get(i)))return null;
                masked.add(before.get(i));continue;
            }
            if(!(actual.get("id") instanceof String))return null;
            String id=(String)actual.get("id");
            if(!seen.add(id.toLowerCase(Locale.ROOT)))return null;
            Object photo=actual.remove("photo");
            if(i<before.size()){
                if(!(before.get(i) instanceof Map))return null;
                Map<String,Object> prior=new LinkedHashMap<>(R1Json.map(before.get(i)));
                Object attached=prior.remove("photo");
                if(attached!=null&&!"".equals(attached))return null;
                Map<String,Object> view=new LinkedHashMap<>(R1Json.map(before.get(i)));
                if(photo!=null)view.put("photo",photo);
                masked.add(view);
                if(VerifiedBatch.same(prior,actual))continue;
                if(!actual.keySet().containsAll(prior.keySet()))return null;
                Map<String,Object> untouched=new LinkedHashMap<>(actual);
                untouched.keySet().removeAll(amounts);prior.keySet().removeAll(amounts);
                if(nativeProof){untouched.remove("name");prior.remove("name");}
                if(!VerifiedBatch.same(untouched,prior))return null;
            }else{
                // A repeat never carries a private photo or unreviewed extension.
                if(photo!=null&&!"".equals(photo)||!FIELDS.containsAll(actual.keySet()))return null;
                repeats++;
            }
            if(!incoming.containsKey(id))return null;
            Map<String,Object> echoed=new LinkedHashMap<>(incoming.get(id));
            Object remotePhoto=echoed.remove("photo");
            if(remotePhoto!=null&&!"".equals(remotePhoto)||!VerifiedBatch.same(actual,echoed))return null;
            changed++;
        }
        if(changed==0)return null;
        if(retain)here.put("customFoods",disk.get("customFoods"));
        here.put("meals",masked);
        ForegroundMealPlan.Plan plan=ForegroundMealPlan.computeAt(scope,scope,revision,base,here,next,cloud,false,true,started,now);
        if(plan.kind!=AndroidR1Foreground.Notice.Code.APPLIED||plan.candidate==null||
           plan.added<repeats||retain&&!VerifiedBatch.same(plan.candidate.get("customFoods"),disk.get("customFoods"))||
           !NativeSaveEvidence.aligned(plan.candidate,cloud,retain))return null;
        return new ForegroundMealPlan.Plan(plan.kind,plan.added-repeats,plan.candidate);
    }

    /** Only local attachments and numeric JSON representation may differ. */
    static boolean exactLedger(Map<String,Object> local,Map<String,Object> remote){
        Map<String,Object> a=new LinkedHashMap<>(local),b=new LinkedHashMap<>(remote);
        Object left=a.remove("meals"),right=b.remove("meals");
        if(!VerifiedBatch.same(a,b)||!(left instanceof List)||!(right instanceof List))return false;
        List<?> x=(List<?>)left,y=(List<?>)right;
        if(x.size()!=y.size())return false;
        Set<String> ids=new HashSet<>();
        for(int i=0;i<x.size();i++){
            if(!(x.get(i) instanceof Map)||!(y.get(i) instanceof Map))return false;
            Map<String,Object> actual=new LinkedHashMap<>(R1Json.map(x.get(i)));
            Map<String,Object> expected=new LinkedHashMap<>(R1Json.map(y.get(i)));
            actual.remove("photo");
            Object photo=expected.remove("photo");
            if(photo!=null&&!"".equals(photo))return false;
            if(!actual.containsKey("id")||actual.get("id")==null||"".equals(actual.get("id"))){
                if(!VerifiedBatch.same(x.get(i),y.get(i)))return false;
                continue;
            }
            if(!(actual.get("id") instanceof String)||!ids.add(((String)actual.get("id")).toLowerCase(Locale.ROOT))||
                !NativeRecordGate.sameProjected(actual,expected))return false;
        }
        return true;
    }
}
