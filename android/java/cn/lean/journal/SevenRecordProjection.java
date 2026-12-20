package cn.lean.journal;
import java.util.*;
import java.util.regex.Pattern;
import java.time.LocalDate;
import java.math.BigDecimal;

/** Candidate-only overlay. Native transaction, not a bridge request, supplies before/after. */
final class SevenRecordProjection {
    private static final Map<String,List<String>> FIELDS=new LinkedHashMap<>();
    static{
        fields("meals","date ts meal name grams servings unit kcal carbs fat protein");
        fields("exercises","date ts name minutes qty unit kcal");
        fields("weights","date kg");
        fields("customFoods","n k c f p g");
        fields("customExercises","n per kcalPer unit kcalPerHour");
        fields("feed","ts text kg");
        fields("favorites","");
    }
    private static void fields(String name,String value){FIELDS.put(name,Arrays.asList(value.split(" ")));}
    private static final Set<String> TEXT=new HashSet<>(Arrays.asList("date","meal","name","unit","n","text"));
    private static final Pattern ID=Pattern.compile("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}",Pattern.CASE_INSENSITIVE);
    private static boolean id(Object o){return o instanceof String&&ID.matcher((String)o).matches();}
    private static boolean text(Object o){return o instanceof String&&!((String)o).trim().isEmpty()&&((String)o).length()<=2048;}
    private static boolean num(Object o){
        if(!(o instanceof Number))return false;
        try{BigDecimal d=new BigDecimal(o.toString());return d.signum()>=0&&d.compareTo(BigDecimal.valueOf(9007199254740991L))<=0;}
        catch(NumberFormatException e){return false;}
    }
    private static boolean day(Object o){
        if(!(o instanceof String)||!((String)o).matches("[0-9]{4}-[0-9]{2}-[0-9]{2}"))return false;
        try{return LocalDate.parse((String)o).getYear()>0;}catch(RuntimeException e){return false;}
    }
    private static boolean same(Map<?,?> a,Map<?,?> b,String k){
        if(a.containsKey(k)!=b.containsKey(k))return false;
        Object x=a.get(k),y=b.get(k);
        if(x instanceof Number&&y instanceof Number)try{return new BigDecimal(x.toString()).compareTo(new BigDecimal(y.toString()))==0;}
        catch(NumberFormatException nonFinite){return false;}
        return Objects.equals(x,y);
    }
    static boolean manualTemplate(String table){return "customFoods".equals(table)||"customExercises".equals(table);}
    static boolean optionalAddTable(String table){return manualTemplate(table)||"feed".equals(table);}
    private static boolean foodLinksPermit(Map<String,Object> raw,Map<?,?> earlier,Map<?,?> next){
        if(earlier!=null&&same(earlier,next,"n"))return true;
        if(raw.containsKey("favorites")){
            Object favorites=raw.get("favorites");
            if(!(favorites instanceof List))return false;
            for(Object key:(List<?>)favorites){
                if(!(key instanceof String)||Objects.equals(key,next.get("n"))||
                    earlier!=null&&Objects.equals(key,earlier.get("n")))return false;
            }
        }
        if(!raw.containsKey("_leanFavoriteLinksV1"))return true;
        Object links=raw.get("_leanFavoriteLinksV1");
        if(!(links instanceof List))return false;
        for(Object item:(List<?>)links){
            if(!(item instanceof Map))return false;
            Map<?,?> link=(Map<?,?>)item;
            if(!(link.get("key") instanceof String)||!(link.get("id") instanceof String))return false;
            if(Objects.equals(link.get("key"),next.get("n"))||
                next.get("id").toString().equalsIgnoreCase(link.get("id").toString()))return false;
        }
        return true;
    }
    static int mode(Map<?,?> row){
        boolean any=row.containsKey("unit")||row.containsKey("per")||row.containsKey("kcalPer");
        if(row.containsKey("kcalPerHour"))return any?0:1;
        return row.containsKey("unit")&&row.containsKey("per")&&row.containsKey("kcalPer")?2:0;
    }
    private static boolean shape(String table,Map<?,?> row,List<String> f){
        if(!id(row.get("id")))return false;
        for(Object k:row.keySet())if(!"id".equals(k)&&!f.contains(k))return false;
        for(String k:f)if(row.containsKey(k)){
            Object v=row.get(k);if(!(TEXT.contains(k)?text(v):num(v)||"feed".equals(table)&&"kg".equals(k)&&v==null))return false;
        }
        if(("meals".equals(table)||"weights".equals(table)||"exercises".equals(table))&&!day(row.get("date")))return false;
        switch(table){
          case "meals":return text(row.get("name"))&&num(row.get("kcal"))&&Arrays.asList("breakfast","lunch","dinner","snack").contains(row.get("meal"));
          case "exercises":return text(row.get("name"))&&num(row.get("kcal"))&&(row.containsKey("minutes")||row.containsKey("qty"));
          case "weights":return num(row.get("kg"))&&((Number)row.get("kg")).doubleValue()>0;
          case "customFoods":return text(row.get("n"))&&num(row.get("k"));
          case "customExercises":return text(row.get("n"))&&mode(row)!=0;
          case "feed":return text(row.get("text"))&&num(row.get("ts"))&&new BigDecimal(row.get("ts").toString()).stripTrailingZeros().scale()<=0;
          default:return false;
        }
    }
    /** All and only supported business fields, without converting absence or null. */
    static Map<String,Object> businessRow(String table,Map<String,Object> physical){
        List<String> fields=FIELDS.get(table);
        if(fields==null||"favorites".equals(table))throw new IllegalArgumentException("unsupported table");
        Map<String,Object> known=new LinkedHashMap<>();
        if(physical.containsKey("id"))known.put("id",physical.get("id"));
        for(String field:fields)if(physical.containsKey(field))known.put(field,physical.get(field));
        return known;
    }
    static Map<String,Object> overlay(Map<String,Object> raw,String table,Object before,Object after){
        return overlay(raw,table,before,after,true);
    }
    static Map<String,Object> overlay(Map<String,Object> raw,String table,Object before,Object after,boolean feedPrepend){
        List<String> f=FIELDS.get(table);
        if(raw==null||f==null||!Objects.equals(raw.get("version"),3L)&&!Objects.equals(raw.get("version"),3)
           ||!(raw.get(table) instanceof List)&&!(optionalAddTable(table)&&!raw.containsKey(table)&&before==null))return null;
        List<?> rows=raw.get(table) instanceof List?(List<?>)raw.get(table):Collections.emptyList();
        if("favorites".equals(table)){
            if(before!=null||!text(after))return null;
            Set<Object> seen=new HashSet<>();for(Object x:rows)if(!text(x)||!seen.add(x))return null;
            if(seen.contains(after))return raw;
            List<Object> next=new ArrayList<>(rows);next.add(after);return replace(raw,table,next);
        }
        if(!(after instanceof Map)||before!=null&&!(before instanceof Map))return null;
        Map<?,?> requested=(Map<?,?>)after, prior=(Map<?,?>)before;
        if(!shape(table,requested,f))return null;
        String id=(String)requested.get("id");
        if(prior!=null&&!id.equals(prior.get("id")))return null;
        if("meals".equals(table)){
            return NativeRecordGate.candidate(raw,new NativeRecordGate.Edit("native-verified",id,0,
                  prior==null?null:R1Json.map(prior),R1Json.map(requested),false,false));
        }
        Object markers=raw.get("_tombstones");
        if(markers!=null){
            if(!(markers instanceof List))return null;
            for(Object mark:(List<?>)markers){
                if(!(mark instanceof Map))return null;
                Map<?,?> marker=(Map<?,?>)mark;
                if(!(marker.get("entity") instanceof String)||!(marker.get("id") instanceof String)||
                  table.equals(marker.get("entity"))&&id.equalsIgnoreCase((String)marker.get("id")))return null;
            }
        }
        if("weights".equals(table)&&prior!=null&&!same(prior,requested,"date"))return null;
        int found=-1;
        for(int i=0;i<rows.size();i++){
            if(!(rows.get(i) instanceof Map))return null;
            Map<?,?> r=(Map<?,?>)rows.get(i);Object key=r.get("id");
            if(key instanceof String&&id.equalsIgnoreCase((String)key)){
                if(!id.equals(key)||found!=-1)return null;found=i;
            }else if("weights".equals(table)&&same(r,requested,"date")||
                ("customFoods".equals(table)||"customExercises".equals(table))&&same(r,requested,"n"))return null;
        }
        if("customFoods".equals(table)&&!foodLinksPermit(raw,found<0?null:(Map<?,?>)rows.get(found),requested))return null;
        List<Object> next=new ArrayList<>(rows);
        if(found<0){if(prior!=null)return null;next.add("feed".equals(table)&&feedPrepend?0:next.size(),new LinkedHashMap<>(requested));return replace(raw,table,next);}
        Map<?,?> old=(Map<?,?>)rows.get(found);
        if(prior==null){for(String k:f)if(!same(old,requested,k))return null;return raw;}
        Map<Object,Object> updated=new LinkedHashMap<>(old);boolean changed=false;
        for(String k:f)if(!same(prior,requested,k)){
            if(!same(old,prior,k)&&!same(old,requested,k))return null;
            if(!same(old,requested,k)){
                if(requested.containsKey(k))updated.put(k,requested.get(k));
                else if("customFoods".equals(table)||"exercises".equals(table))updated.remove(k);
                else return null;
                changed=true;
            }
        }
        if(!changed)return raw;
        if("customExercises".equals(table)&&mode(updated)!=mode(requested))return null;
        next.set(found,updated);return replace(raw,table,next);
    }
    private static Map<String,Object> replace(Map<String,Object> raw,String table,List<?> rows){
        Map<String,Object> next=new LinkedHashMap<>(raw);next.put(table,rows);return next;
    }
}
