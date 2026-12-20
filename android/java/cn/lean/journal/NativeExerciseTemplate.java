package cn.lean.journal;

import java.util.*;
import java.math.BigDecimal;
import java.math.RoundingMode;

/** Local, original hand-entry rememberExercise/rememberUnitExercise semantics; no transport. */
final class NativeExerciseTemplate {
    private NativeExerciseTemplate(){}
    static Map<String,Object> remember(Map<String,Object> doc, Map<String,Object> input){
        return remember(doc,input,()->UUID.randomUUID().toString());
    }
    static Map<String,Object> remember(Map<String,Object> doc,Map<String,Object> input,java.util.function.Supplier<String> newId){
        String name=(String)input.get("n");
        if(name==null||name.isEmpty()||name.length()>240)return null;
        boolean units=input.containsKey("unit");
        Set<String> expected=new HashSet<>(units?Arrays.asList("n","unit","per","kcalPer"):Arrays.asList("n","kcalPerHour"));
        if(!expected.equals(input.keySet()))return null;
        Object raw=doc.get("customExercises");
        if(doc.containsKey("customExercises")&&!(raw instanceof List))return null;
        List<Object> list=raw==null?new ArrayList<>():new ArrayList<>((List<?>)raw);
        int row=-1;
        for(int i=0;i<list.size();i++){
            if(!(list.get(i) instanceof Map))return null;
            if(name.equals(((Map<?,?>)list.get(i)).get("n"))){if(row>=0)return null;row=i;}
        }
        Map<String,Object> template=row>=0?new LinkedHashMap<>(R1Json.map(list.get(row))):new LinkedHashMap<>();
        if(row<0)template.put("id",newId.get());
        template.put("n",name);
        if(units){
            if(!(input.get("unit") instanceof String)||!(input.get("per") instanceof Number)||!(input.get("kcalPer") instanceof Number))return null;
            template.remove("kcalPerHour");template.put("unit",input.get("unit"));
            template.put("per",input.get("per"));template.put("kcalPer",input.get("kcalPer"));
        }else{
            if(!(input.get("kcalPerHour") instanceof Number))return null;
            template.remove("unit");template.remove("per");template.remove("kcalPer");
            template.put("kcalPerHour",new BigDecimal(input.get("kcalPerHour").toString()).setScale(0,RoundingMode.HALF_UP));
        }
        if(row>=0)list.set(row,template);else list.add(template);
        Map<String,Object> result=new LinkedHashMap<>(doc);result.put("customExercises",list);
        return result;
    }
}
