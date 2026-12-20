package cn.lean.journal;

import java.util.*;
import java.security.MessageDigest;

/** Exactly one locally remembered exercise template, proven by the original native transaction. */
final class LocalExerciseTemplateProof {
    static final String TABLE="customExercises";
    final String id,sha;
    LocalExerciseTemplateProof(String id,String sha){
        if(id==null||!id.matches("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")||sha==null||!sha.matches("[a-f0-9]{64}"))
            throw new IllegalArgumentException("local-only template witness invalid");
        this.id=id;this.sha=sha;
    }
    static LocalExerciseTemplateProof attest(Map<String,Object> expectedCloud,Map<String,Object> physical,
                                              Map<String,Object> input)throws Exception{
        if(input==null||!(input.get("n") instanceof String)||!(physical.get(TABLE) instanceof List))return null;
        Map<String,Object> found=null;
        for(Object item:(List<?>)physical.get(TABLE)){
            if(!(item instanceof Map))return null;
            if(input.get("n").equals(((Map<?,?>)item).get("n"))){
                if(found!=null)return null;
                found=R1Json.map(item);
            }
        }
        if(found==null||!(found.get("id") instanceof String))return null;
        String id=(String)found.get("id");
        if(!id.matches("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}"))return null;
        Map<String,Object> recomputed=NativeExerciseTemplate.remember(expectedCloud,input,()->id);
        if(recomputed==null||!R1Json.object(R1Json.bytes(recomputed,Journal.MAX_DOC)).equals(physical)||expectedCloud.equals(physical))
            return null;
        LocalExerciseTemplateProof proof=new LocalExerciseTemplateProof(id,digest(found));
        return proof.mask(expectedCloud,physical)!=null?proof:null;
    }
    Map<String,Object> mask(Map<String,Object> base,Map<String,Object> local)throws Exception{
        Map<String,Object> row=knownLocalRow(local);
        if(row==null)return null;
        Map<String,Object> recovered=putIfSafe(base,base,row);
        // Reconstruct the whole template table, not merely the held row.
        if(recovered==null||!Objects.equals(recovered.get(TABLE),local.get(TABLE)))return null;
        Map<String,Object> visible=new LinkedHashMap<>(local);
        if(base.containsKey(TABLE))visible.put(TABLE,base.get(TABLE));else visible.remove(TABLE);
        return visible;
    }
    Map<String,Object> keep(Map<String,Object> base,Map<String,Object> latest,Map<String,Object> local,
                            Map<String,Object> incomingCandidate)throws Exception{
        Map<String,Object> row=knownLocalRow(local);
        if(row==null||mask(base,local)==null||
           latest.containsKey(TABLE)!=incomingCandidate.containsKey(TABLE)||
           !Objects.equals(latest.get(TABLE),incomingCandidate.get(TABLE)))return null;
        Map<String,Object> safe=putIfSafe(base,latest,row);
        if(safe==null)return null;
        Map<String,Object> result=new LinkedHashMap<>(incomingCandidate);result.put(TABLE,safe.get(TABLE));return result;
    }
    private Map<String,Object> knownLocalRow(Map<String,Object> local)throws Exception{
        List<?> records=rows(local);
        Slot found=slot(records,id,null);
        return found==null||found.row==null||!sha.equals(digest(found.row))?null:found.row;
    }
    private Map<String,Object> putIfSafe(Map<String,Object> base,Map<String,Object> fresh,Map<String,Object> localRow){
        Object n=localRow.get("n");if(!(n instanceof String)||((String)n).isEmpty())return null;
        List<?> before=rows(base),next=rows(fresh);
        Slot old=slot(before,id,(String)n),current=slot(next,id,(String)n);
        // A change to the held template, its deletion, or a same-name different ID is not a distinct target.
        if(old==null||current==null||!Objects.equals(old.row,current.row))return null;
        if(!NativeRecordGate.strictMarks(base,TABLE,id)||!NativeRecordGate.strictMarks(fresh,TABLE,id))return null;
        List<Object> composed=new ArrayList<>(next);
        if(current.at<0)composed.add(localRow);else composed.set(current.at,localRow);
        Map<String,Object> out=new LinkedHashMap<>(fresh);out.put(TABLE,composed);return out;
    }
    private static List<?> rows(Map<String,Object> raw){
        if(!raw.containsKey(TABLE))return Collections.emptyList();
        return raw.get(TABLE) instanceof List?(List<?>)raw.get(TABLE):null;
    }
    private static final class Slot {
        final int at;final Map<String,Object> row;
        Slot(int at,Map<String,Object> row){this.at=at;this.row=row;}
    }
    private static Slot slot(List<?> list,String id,String name){
        if(list==null)return null;
        int at=-1;Map<String,Object> hit=null;
        for(int i=0;i<list.size();i++){
            if(!(list.get(i) instanceof Map))return null;
            Map<String,Object> row=R1Json.map(list.get(i));Object uuid=row.get("id");
            if(uuid instanceof String&&id.equalsIgnoreCase((String)uuid)){
                if(!id.equals(uuid)||hit!=null||name!=null&&!name.equals(row.get("n")))return null;
                at=i;hit=row;
            }else if(name!=null&&name.equals(row.get("n")))return null;
        }
        return new Slot(at,hit);
    }
    private static Object canonical(Object value){
        if(value instanceof Map){
            Map<String,Object> map=new TreeMap<>();
            for(Map.Entry<String,Object> e:R1Json.map(value).entrySet())map.put(e.getKey(),canonical(e.getValue()));
            return map;
        }
        if(value instanceof List){
            List<Object> out=new ArrayList<>();
            for(Object element:(List<?>)value)out.add(canonical(element));
            return out;
        }
        return value;
    }
    private static String digest(Map<String,Object> row)throws Exception{
        StringBuilder out=new StringBuilder(64);
        for(byte b:MessageDigest.getInstance("SHA-256").digest(R1Json.bytes(canonical(row),Journal.MAX_DOC)))
            out.append(String.format(Locale.ROOT,"%02x",b&255));
        return out.toString();
    }
}
