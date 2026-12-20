package cn.lean.journal;

import java.io.IOException;
import java.time.LocalDate;
import java.util.*;

/**
 * Search/favorite "add this food" in the cloud ledger. The renderer only
 * names the food (bundled catalogue index+name, or a custom-food id/name in
 * the bound journal), the day, the meal slot and the quantity the user
 * typed. Every nutrient value is resolved natively from the packaged
 * catalogue or the journal itself, mirroring addFoodEntry in app.js:
 * same day + same meal + same name + same metering merges into the visible
 * row, otherwise a new row is appended. The result always enters the
 * NativeQuickOutbox lane; nothing here writes the journal directly.
 */
final class NativeCatalogMeal {
    private NativeCatalogMeal(){}

    static final class Plan {
        final String editId;                 // null = brand-new row
        final Map<String,Object> fields;     // row without id
        final boolean adopt;                 // enqueue with an explicit old image
        final Map<String,Object> old;        // adopt only; null = new to cloud
        final boolean emptyBinding;          // adopt only; confirmed head is rev0
        Plan(String editId,Map<String,Object> fields,boolean adopt,Map<String,Object> old,boolean emptyBinding){
            this.editId=editId;this.fields=fields;this.adopt=adopt;this.old=old;this.emptyBinding=emptyBinding;
        }
    }

    private static void require(boolean ok)throws IOException{
        if(!ok)throw new IOException("这次添加需核对，未保存。");
    }
    private static double number(Map<String,Object> row,String key){
        Object v=row.get(key);
        return v instanceof Number?((Number)v).doubleValue():Double.NaN;
    }
    private static double round1(double v){return Math.round(v*10d)/10d;}
    private static double round2(double v){return Math.round(v*100d)/100d;}
    private static boolean validAmount(double v){return Double.isFinite(v)&&v>=0&&v<=9007199254740991d;}

    /**
     * @param doc bound journal document (version 3)
     * @param catalogue packaged foods.json rows, in asset order (may be null)
     * @param locator renderer locator map {op,day,meal,qty,food:{kind,...}}
     * @param head confirmed cloud head document, or null when unavailable
     * @param headRevision confirmed head revision (0 = confirmed empty cloud)
     * @param deleteHeld lowercase meal ids with a recorded delete intent
     * @param nowMillis row timestamp
     */
    static Plan plan(Map<String,Object> doc,List<Map<String,Object>> catalogue,Map<String,Object> locator,
                     Map<String,Object> head,long headRevision,Set<String> deleteHeld,long nowMillis)throws Exception{
        require(doc!=null&&Long.valueOf(3).equals(doc.get("version"))&&doc.get("meals") instanceof List);
        require(locator!=null&&"catalogAdd".equals(locator.get("op"))&&locator.size()==5);
        require(locator.get("day") instanceof String&&locator.get("meal") instanceof String&&
            locator.get("qty") instanceof Number&&locator.get("food") instanceof Map);
        String day=(String)locator.get("day"),meal=(String)locator.get("meal");
        require(day.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")&&LocalDate.parse(day).toString().equals(day));
        require(Arrays.asList("breakfast","lunch","dinner","snack").contains(meal));
        double qty=((Number)locator.get("qty")).doubleValue();
        require(Double.isFinite(qty)&&qty>0&&qty<=100000);
        Map<String,Object> foodRef=R1Json.map(locator.get("food"));

        final Map<String,Object> food;
        final boolean custom;
        if("builtin".equals(foodRef.get("kind"))){
            require(foodRef.size()==3&&foodRef.get("index") instanceof Number&&foodRef.get("name") instanceof String);
            require(catalogue!=null);
            double rawIndex=((Number)foodRef.get("index")).doubleValue();
            require(rawIndex==Math.floor(rawIndex)&&rawIndex>=0&&rawIndex<catalogue.size());
            food=catalogue.get((int)rawIndex);
            // The index is only a locator into the packaged catalogue; the
            // name must agree so a drifted renderer list can never silently
            // record a different food than the one displayed.
            require(food!=null&&foodRef.get("name").equals(food.get("n")));
            custom=false;
        }else if("custom".equals(foodRef.get("kind"))){
            require(doc.get("customFoods") instanceof List);
            Map<String,Object> hit=null;
            if(foodRef.get("id") instanceof String&&NativeMealDeletions.validId((String)foodRef.get("id"))){
                require(foodRef.size()==2);
                for(Object o:(List<?>)doc.get("customFoods")){
                    require(o instanceof Map);
                    Map<String,Object> row=R1Json.map(o);
                    if(foodRef.get("id").equals(row.get("id"))){require(hit==null);hit=row;}
                }
            }else if(foodRef.get("name") instanceof String){
                require(foodRef.size()==2);
                for(Object o:(List<?>)doc.get("customFoods")){
                    require(o instanceof Map);
                    Map<String,Object> row=R1Json.map(o);
                    if(foodRef.get("name").equals(row.get("n"))){require(hit==null);hit=row;}
                }
            }else require(false);
            require(hit!=null);
            food=hit;custom=true;
        }else{
            require(false);food=null;custom=false;
        }

        require(food.get("n") instanceof String&&!((String)food.get("n")).isEmpty()&&
            ((String)food.get("n")).length()<=240);
        String name=(String)food.get("n");
        boolean per=custom||Boolean.TRUE.equals(food.get("per"));
        // Mirror foodEntryQuantity: per-unit foods take servings (0.01 step),
        // weighed foods take whole grams.
        qty=per?Math.max(0.01,round2(qty)):Math.max(1,Math.round(qty));
        double ratio=per?qty:qty/100d;
        double gramsPer=number(food,"g");
        double newGrams=per?(gramsPer>0?round1(qty*gramsPer):0):qty;
        double newServings=per?qty:0;
        Map<String,Object> nutrients=new LinkedHashMap<>();
        nutrients.put("kcal",number(food,"k")*ratio);
        nutrients.put("carbs",(food.containsKey("c")?number(food,"c"):0)*ratio);
        nutrients.put("fat",(food.containsKey("f")?number(food,"f"):0)*ratio);
        nutrients.put("protein",(food.containsKey("p")?number(food,"p"):0)*ratio);
        require(validAmount(qty)&&validAmount(newGrams));
        for(Object v:nutrients.values())require(validAmount(((Number)v).doubleValue()));
        // Zero-kcal catalogue drinks are ordinary rows: they may merge
        // into an existing row or stand alone in the manual lane.
        require(((Number)nutrients.get("kcal")).doubleValue()<=100000);

        // Merge only into a visible row: never into a pending-delete or
        // tombstoned row, and never into a row without a syncable UUID
        // (that row stays as-is; the new serving becomes its own row).
        Map<String,Object> same=null;
        for(Object o:(List<?>)doc.get("meals")){
            require(o instanceof Map);
            Map<String,Object> row=R1Json.map(o);
            if(!day.equals(row.get("date"))||!meal.equals(row.get("meal"))||!name.equals(row.get("name")))continue;
            boolean rowPer=number(row,"servings")>0;
            if(rowPer!=(newServings>0)||!rowPer&&!(number(row,"grams")>0))continue;
            if(!(row.get("id") instanceof String)||!NativeMealDeletions.validId((String)row.get("id")))continue;
            String id=(String)row.get("id");
            if(deleteHeld!=null&&deleteHeld.contains(id.toLowerCase(Locale.ROOT)))continue;
            if(NativeMealDeletions.marked(doc,id))continue;
            same=row;break;
        }

        if(same==null){
            return new Plan(null,newRow(day,meal,name,newGrams,newServings,custom,per,food,nutrients,nowMillis),false,null,false);
        }

        String id=(String)same.get("id");
        Map<String,Object> target=NativeQuickMeal.project(same);
        target.remove("id");
        for(Map.Entry<String,Object> e:nutrients.entrySet()){
            double total=(target.containsKey(e.getKey())?number(target,e.getKey()):0)+((Number)e.getValue()).doubleValue();
            require(validAmount(total)&&total<=100000);
            target.put(e.getKey(),total);
        }
        if(number(same,"servings")>0)target.put("servings",round2(number(same,"servings")+newServings));
        if(number(same,"grams")>0&&newGrams>0)target.put("grams",number(same,"grams")+newGrams);
        target.put("ts",nowMillis);
        require(target.containsKey("date")&&target.containsKey("meal")&&target.containsKey("name"));

        if(head==null){
            // Without a confirmed head we cannot tell a cloud row from a
            // stranded local row; merging with the wrong old image would
            // park the ticket in review. Record a separate row instead:
            // totals are identical and the lane always lands.
            return new Plan(null,newRow(day,meal,name,newGrams,newServings,custom,per,food,nutrients,nowMillis),false,null,false);
        }
        if(NativeMealDeletions.marked(head,id)){
            // The merge target was deleted on another device (head
            // tombstone, no head row): adopting the merged row under the
            // tombstoned id would park in REVIEW. Record the new serving
            // as its own row instead; totals are identical.
            return new Plan(null,newRow(day,meal,name,newGrams,newServings,custom,per,food,nutrients,nowMillis),false,null,false);
        }
        Map<String,Object> headRow=head.get("meals") instanceof List?NativeMealDeletions.row(head,id):null;
        if(headRow!=null&&!id.equals(headRow.get("id"))){
            // Id case drift between head and journal: the gate CAS compares
            // exact spelling, so record a separate row instead of parking
            // a ticket in review. Foreground install resolves the drift.
            return new Plan(null,newRow(day,meal,name,newGrams,newServings,custom,per,food,nutrients,nowMillis),false,null,false);
        }
        if(headRow==null){
            // Stranded local row: adopt the merged row as new to the cloud.
            return new Plan(id,target,true,null,headRevision==0);
        }
        Map<String,Object> headProjected=NativeQuickMeal.project(headRow);
        if(NativeRecordGate.sameProjected(headProjected,NativeQuickMeal.project(same))){
            // Ordinary cloud row: the manual lane's old image is exact.
            return new Plan(id,target,false,null,false);
        }
        // Local row already diverged from the confirmed head (stranded
        // edit): adopt with the head row as the old image so the gate can
        // apply the changed fields onto the cloud row.
        return new Plan(id,target,true,headProjected,false);
    }
    private static Map<String,Object> newRow(String day,String meal,String name,double grams,double servings,
                                             boolean custom,boolean per,Map<String,Object> food,
                                             Map<String,Object> nutrients,long nowMillis){
        Map<String,Object> fields=new LinkedHashMap<>();
        fields.put("date",day);fields.put("ts",nowMillis);fields.put("meal",meal);fields.put("name",name);
        fields.put("grams",grams);fields.put("servings",servings);
        fields.put("unit",custom?"份":per?(food.get("u") instanceof String?(String)food.get("u"):"份"):"");
        fields.putAll(nutrients);
        return fields;
    }
}
