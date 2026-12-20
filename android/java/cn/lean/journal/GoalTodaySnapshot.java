package cn.lean.journal;
import java.time.*;
import java.util.*;

/** Calculates only from trusted raw profile and valid measurements, never display defaults. */
final class GoalTodaySnapshot {
    enum State { NONE, READY, REVIEW }
    static final Set<String> PROFILE=set("sex","birthday","age","height","activity","tdeeOverride","deficit","exerciseCredit","proTarget","carbTarget","carbRange","kcalFuzz","kcalLow","targetWeight");
    static final Set<String> RESET=set("birthday","tdeeOverride","proTarget","targetWeight");
    private static final Set<String> BUDGET=set("sex","age","height","activity","tdeeOverride","deficit","exerciseCredit","kcalFuzz","kcalLow","birthday");
    private static Set<String> set(String... a){return Collections.unmodifiableSet(new HashSet<>(Arrays.asList(a)));}
    static final class Result {
        final State state;final LocalDate day;final Map<String,Object> value;
        Result(State s,LocalDate d,Map<String,Object> v){state=s;day=d;value=v==null?null:Collections.unmodifiableMap(v);}
    }
    static Result derive(String requestedOwner,String verifiedOwner,boolean explicit,Instant time,
                         Map<String,?> profile,List<?> weights,Object history,boolean historyPresent,
                         Map<String,?> edits,Set<String> resets){
        LocalDate today=time.atOffset(ZoneOffset.ofHours(8)).toLocalDate();
        if(!explicit||requestedOwner==null||!requestedOwner.equals(verifiedOwner)||profile==null||
           !PROFILE.containsAll(edits.keySet())||!RESET.containsAll(resets)||!Collections.disjoint(edits.keySet(),resets))return new Result(State.REVIEW,today,null);
        if(Collections.disjoint(BUDGET,edits.keySet())&&Collections.disjoint(BUDGET,resets))return new Result(State.NONE,today,null);
        if(historyPresent&&!(history instanceof Map))return new Result(State.REVIEW,today,null);
        if(history instanceof Map&&((Map<?,?>)history).containsKey(today.toString())&&
            !(((Map<?,?>)history).get(today.toString()) instanceof Map))return new Result(State.REVIEW,today,null);
        Map<String,Object> next=new LinkedHashMap<>(profile);next.putAll(edits);for(String k:resets)next.put(k,null);
        Map<String,Object> a=compute(profile,weights,today),b=compute(next,weights,today);
        if(a==null||b==null)return new Result(State.REVIEW,today,null);
        return new Result(a.equals(b)?State.NONE:State.READY,today,a.equals(b)?null:b);
    }
    private static Double n(Object x,double min,double max){
        if(!(x instanceof Number))return null;
        double v=((Number)x).doubleValue();return Double.isFinite(v)&&v>=min&&v<=max?(v==0?0d:v):null;
    }
    static Integer age(Map<String,?> p,LocalDate day){
        if(p.containsKey("age")){
            Double explicit=n(p.get("age"),0,150);
            return explicit!=null&&explicit==explicit.intValue()?explicit.intValue():null;
        }
        Object b=p.get("birthday");
        if(b instanceof String)try{
            LocalDate d=LocalDate.parse((String)b);
            if(d.getYear()>=1900&&!d.isAfter(day))
                return day.getYear()-d.getYear()-(MonthDay.from(day).compareTo(MonthDay.from(d))<0?1:0);
        }catch(DateTimeException invalid){}
        else if(b!=null)return null;
        return null;
    }
    private static Double latest(List<?> rows,LocalDate today){
        if(rows==null)return null;
        LocalDate date=null;Double kg=null;
        for(Object raw:rows)if(raw instanceof Map){
            Map<?,?> row=(Map<?,?>)raw;Object d=row.get("date");
            if(!(d instanceof String)||(row.get("unit")!=null&&!"kg".equals(row.get("unit"))))continue;
            LocalDate day;try{day=LocalDate.parse((String)d);}catch(DateTimeException bad){continue;}
            Double v=n(row.get("kg"),0.000001,400);
            if(v==null||day.isAfter(today))continue;
            if(date==null||day.isAfter(date)){date=day;kg=v;}
            else if(day.equals(date)&&!Objects.equals(kg,v))kg=null;
        }
        return kg;
    }
    private static Map<String,Object> compute(Map<String,?> p,List<?> weights,LocalDate day){
        Double deficit=n(p.get("deficit"),-100000,100000),credit=n(p.get("exerciseCredit"),0,1),
               fuzz=n(p.get("kcalFuzz"),0,100000),low=n(p.get("kcalLow"),0,100);
        if(deficit==null||credit==null||fuzz==null||low==null)return null;
        Object override=p.get("tdeeOverride");Double t;
        if(override!=null){t=n(override,1,100000);if(t==null)return null;}
        else {
            Double w=latest(weights,day),h=n(p.get("height"),50,300),activity=n(p.get("activity"),1,3);
            Integer a=age(p,day);Object sex=p.get("sex");
            if(w==null||h==null||activity==null||a==null||!("male".equals(sex)||"female".equals(sex)))return null;
            long bmr=Math.round(10*w+6.25*h-5*a+("male".equals(sex)?5:-161));t=(double)Math.round(bmr*activity);
            if(t<0)return null;
        }
        Map<String,Object> result=new LinkedHashMap<>();
        result.put("baseline",t);result.put("deficit",deficit);result.put("exerciseCredit",credit);
        result.put("kcalFuzz",fuzz);result.put("kcalLow",low);return result;
    }
}
