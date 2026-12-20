package cn.lean.journal;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;

/** Frozen R1 profile/control registry. Device-only preferences never enter it. */
final class NativeProfileFields {
    static final class Field {
        final String key,label;final double low,high;final boolean integer;final boolean number;
        Field(String key,String label,double low,double high,boolean integer,boolean number){
            this.key=key;this.label=label;this.low=low;this.high=high;this.integer=integer;this.number=number;
        }
        boolean canReset(){return GoalTodaySnapshot.RESET.contains(key);}
        Object parse(String text,LocalDate today){
            if("sex".equals(key)){
                if(!"male".equals(text)&&!"female".equals(text))throw new IllegalArgumentException("请选择性别。");
                return text;
            }
            if("birthday".equals(key)){
                try{
                    if(!text.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}"))throw new IllegalArgumentException();
                    LocalDate b=LocalDate.parse(text);
                    if(b.getYear()<1||b.isAfter(today))throw new IllegalArgumentException();
                    return text;
                }catch(Exception e){throw new IllegalArgumentException("请填写 YYYY-MM-DD 格式的生日。");}
            }
            try{
                BigDecimal n=new BigDecimal(text);
                if(n.precision()>16||Math.abs(n.scale())>12||n.compareTo(BigDecimal.valueOf(low))<0||n.compareTo(BigDecimal.valueOf(high))>0)
                    throw new IllegalArgumentException();
                if(integer)return Long.valueOf(n.longValueExact());
                return n;
            }catch(Exception invalid){throw new IllegalArgumentException("请填写有效的"+label+"。");}
        }
        void validate(Object value,LocalDate today){
            if(number&&!(value instanceof Number)||!number&&!(value instanceof String))
                throw new IllegalArgumentException("请填写有效的"+label+"。");
            parse(value.toString(),today);
        }
    }
    private static final Map<String,Field> FIELDS;
    static{
        LinkedHashMap<String,Field> fields=new LinkedHashMap<>();
        put(fields,"sex","性别",0,0,false,false);
        put(fields,"birthday","生日",0,0,false,false);
        put(fields,"age","年龄",0,150,true,true);
        put(fields,"height","身高（厘米）",50,300,false,true);
        put(fields,"activity","活动系数（1–3）",1,3,false,true);
        put(fields,"tdeeOverride","每日消耗（kcal）",1,100000,true,true);
        put(fields,"deficit","热量缺口（kcal）",-100000,100000,true,true);
        put(fields,"exerciseCredit","运动抵扣比例（0–1）",0,1,false,true);
        put(fields,"proTarget","蛋白质下限（克）",1,10000,true,true);
        put(fields,"carbTarget","碳水目标（克）",0,10000,false,true);
        put(fields,"carbRange","碳水浮动（克）",0,10000,false,true);
        put(fields,"kcalFuzz","热量容差（kcal）",0,100000,false,true);
        put(fields,"kcalLow","记录偏少阈值（%）",0,100,true,true);
        put(fields,"targetWeight","目标体重（公斤）",20,400,false,true);
        if(!fields.keySet().equals(GoalTodaySnapshot.PROFILE))throw new ExceptionInInitializerError("profile whitelist divergence");
        FIELDS=Collections.unmodifiableMap(fields);
    }
    private static void put(Map<String,Field> m,String k,String l,double lo,double hi,boolean i,boolean n){m.put(k,new Field(k,l,lo,hi,i,n));}
    static Field get(String key){return FIELDS.get(key);}
    static List<Field> controls(String kind){
        if("weightGoal".equals(kind))return Arrays.asList(get("targetWeight"),get("deficit"));
        Field one=get(kind);return one==null?Collections.emptyList():Collections.singletonList(one);
    }
    // Compound command, never a profile field or a renderer-supplied value.
    static void resetFormula(Map<String,Object> edits,Set<String> resets){
        if(!edits.isEmpty()||!resets.isEmpty())throw new IllegalArgumentException();
        edits.put("deficit",500L);
        resets.add("tdeeOverride");resets.add("proTarget");
    }
    static List<String> nativeKinds(){
        List<String> kinds=new ArrayList<>();kinds.add("meal");kinds.addAll(FIELDS.keySet());kinds.add("weightGoal");kinds.add("resetAuto");
        return Collections.unmodifiableList(kinds);
    }
    static void validate(Map<String,Object> edits,Set<String> resets,LocalDate today){
        if(!FIELDS.keySet().containsAll(edits.keySet())||!GoalTodaySnapshot.RESET.containsAll(resets)||
            !Collections.disjoint(edits.keySet(),resets))throw new IllegalArgumentException("不支持的设置项。");
        for(Map.Entry<String,Object> e:edits.entrySet())get(e.getKey()).validate(e.getValue(),today);
    }
}
