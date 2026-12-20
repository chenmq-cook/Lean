package cn.lean.journal;

import java.math.BigDecimal;
import java.time.*;
import java.util.*;

/** Apply only exact R1 PATCH-shaped readback over a confirmed common document. */
final class ForegroundSettingsPlan {
    private static final Set<String> RESET=new HashSet<>(Arrays.asList("birthday","tdeeOverride","proTarget","targetWeight"));
    private static final Set<String> GOALS=new HashSet<>(Arrays.asList("baseline","deficit","exerciseCredit","kcalFuzz","kcalLow"));
    private static final String PROFILE="profile",HISTORY="goalHistory";
    private static final class Slot {
        final boolean present;final Object value;
        Slot(Map<String,Object> raw,String key){present=raw.containsKey(key);value=raw.get(key);}
        boolean same(Slot other){return present==other.present&&Objects.equals(value,other.value);}
    }
    static final class Change {
        final Map<String,Object> next;
        final Set<String> profile;
        final String goalDay;
        Change(Map<String,Object> next,Set<String> profile,String goalDay){this.next=next;this.profile=profile;this.goalDay=goalDay;}
    }

    static Change compute(Map<String,Object> base,Map<String,Object> local,Map<String,Object> fresh,
                          Instant started,Instant consumed){
        if(base==null||fresh==null||local==null||started==null||consumed==null||consumed.isBefore(started))return null;
        LocalDate today=consumed.atOffset(RebuiltSync.LEDGER_ZONE).toLocalDate();
        LocalDate readDay=started.atOffset(RebuiltSync.LEDGER_ZONE).toLocalDate();
        Map<String,Object> others=new LinkedHashMap<>(base),remoteOthers=new LinkedHashMap<>(fresh);
        others.remove(PROFILE);others.remove(HISTORY);remoteOthers.remove(PROFILE);remoteOthers.remove(HISTORY);
        if(!others.equals(remoteOthers))return null;
        // No silent merge from a renderer with uncommitted changes. All truly
        // local-only row fields remain in the output, but if they differ from
        // the exact backed cloud document this first receiver requires review.
        if(!base.equals(local))return null;
        Map<String,Object> next=new LinkedHashMap<>(local);
        Set<String> profile=profileChanges(base,fresh,today,next);
        if(profile==null)return null;
        String history=changeHistory(base,fresh,today,readDay,Duration.between(started,consumed),next);
        if(history==null||profile.isEmpty()&&history.isEmpty())return null;
        return new Change(next,profile,history.isEmpty()?null:history);
    }
    private static Map<String,Object> map(Slot s){
        if(!s.present)return Collections.emptyMap();
        return s.value instanceof Map?R1Json.map(s.value):null;
    }
    private static Set<String> profileChanges(Map<String,Object> base,Map<String,Object> fresh,LocalDate today,Map<String,Object> next){
        Slot before=new Slot(base,PROFILE),after=new Slot(fresh,PROFILE);
        if(before.same(after))return Collections.emptySet();
        Map<String,Object> left=map(before),right=map(after);
        if(left==null||right==null||!after.present||!right.keySet().containsAll(left.keySet()))return null;
        Set<String> changed=new LinkedHashSet<>();
        for(String key:right.keySet())if(!new Slot(left,key).same(new Slot(right,key))){
            if(!validProfile(key,right.get(key),today))return null;
            changed.add(key);
        }
        if(changed.isEmpty())return null; // e.g. absent -> explicitly empty map isn't a setting operation
        next.put(PROFILE,new LinkedHashMap<>(right));
        return changed;
    }
    private static String changeHistory(Map<String,Object> base,Map<String,Object> fresh,LocalDate today,
                                        LocalDate readDay,Duration elapsed,Map<String,Object> next){
        Slot before=new Slot(base,HISTORY),after=new Slot(fresh,HISTORY);
        if(before.same(after))return "";
        Map<String,Object> left=map(before),right=map(after);
        if(left==null||right==null||!after.present||!right.keySet().containsAll(left.keySet()))return null;
        String target=null;
        for(String key:right.keySet())if(!new Slot(left,key).same(new Slot(right,key))){
            if(target!=null)return null;
            target=key;
        }
        if(target==null)return null;
        LocalDate day=parseDay(target);
        if(day==null)return null;
        boolean justCrossed=today.minusDays(1).equals(day)&&day.equals(readDay)&&
            elapsed.compareTo(Duration.ofSeconds(90))<=0&&!left.containsKey(target);
        if(!today.equals(day)&&!justCrossed)return null;
        Map<String,Object> saved=map(new Slot(left,target)),incoming=map(new Slot(right,target));
        if(saved==null||incoming==null||!validGoal(incoming))return null;
        Map<String,Object> oldOpaque=new LinkedHashMap<>(saved),newOpaque=new LinkedHashMap<>(incoming);
        oldOpaque.keySet().removeAll(GOALS);newOpaque.keySet().removeAll(GOALS);
        if(!oldOpaque.equals(newOpaque))return null;
        next.put(HISTORY,new LinkedHashMap<>(right));
        return target;
    }
    static boolean validProfile(String key,Object val,LocalDate today){
        if(val==null)return RESET.contains(key);
        switch(key){
            case "sex":return "male".equals(val)||"female".equals(val);
            case "birthday": {
                LocalDate day=parseDay(val);
                return day!=null&&day.getYear()>=1900&&!day.isAfter(today);
            }
            case "age":return within(val,0,150,true);
            case "height":return within(val,50,300,false);
            case "activity":return within(val,1,3,false);
            case "tdeeOverride":return within(val,1,100000,true);
            case "deficit":return within(val,-100000,100000,true);
            case "exerciseCredit":return within(val,0,1,false);
            case "proTarget":return within(val,1,10000,true);
            case "carbTarget":case "carbRange":return within(val,0,10000,false);
            case "kcalFuzz":return within(val,0,100000,false);
            case "kcalLow":return within(val,0,100,true);
            case "targetWeight":return within(val,20,400,false);
            default:return false;
        }
    }
    static boolean receivableGoal(String key,Object value,Object previous,LocalDate today){
        LocalDate day=parseDay(key);
        if(day==null||day.isAfter(today)||!(value instanceof Map)||!validGoal(R1Json.map(value)))return false;
        Map<String,Object> old=previous instanceof Map?new LinkedHashMap<>(R1Json.map(previous)):new LinkedHashMap<>();
        Map<String,Object> next=new LinkedHashMap<>(R1Json.map(value));
        old.keySet().removeAll(GOALS);next.keySet().removeAll(GOALS);
        return VerifiedBatch.same(old,next);
    }
    private static boolean validGoal(Map<String,Object> goal){
        long max=RebuiltSync.SAFE_REV;
        return within(goal.get("baseline"),0,max,false)&&within(goal.get("deficit"),-max,max,false)&&
             within(goal.get("exerciseCredit"),0,1,false)&&within(goal.get("kcalFuzz"),0,max,false)&&
             within(goal.get("kcalLow"),0,100,false);
    }
    private static LocalDate parseDay(Object raw){
        if(!(raw instanceof String)||!((String)raw).matches("[0-9]{4}-[0-9]{2}-[0-9]{2}"))return null;
        try{LocalDate day=LocalDate.parse((String)raw);return day.getYear()>0?day:null;}
        catch(DateTimeException invalid){return null;}
    }
    private static boolean within(Object val,long min,long max,boolean integer){
        if(!(val instanceof Number)||integer&&!(val instanceof Long||val instanceof Integer))return false;
        try{BigDecimal n=new BigDecimal(val.toString());return n.compareTo(BigDecimal.valueOf(min))>=0&&n.compareTo(BigDecimal.valueOf(max))<=0;}
        catch(NumberFormatException invalid){return false;}
    }
}
