package cn.lean.journal;

import java.io.IOException;
import java.util.*;

/** Native, package-owned catalogue and estimate. A renderer source locator contains no row data. */
final class NativeBuiltinExercise {
    static boolean locator(String value){return value!=null&&value.matches("builtin:(0|[1-9][0-9]{0,2})");}
    static Map<String,Object> resolve(byte[] bundled,String locator)throws Exception{
        if(!locator(locator))throw new IOException("请选择一个内置运动。");
        String input=new String(bundled,java.nio.charset.StandardCharsets.UTF_8);
        org.json.JSONArray rows=new org.json.JSONArray(input);
        int index=Integer.parseInt(locator.substring(8));
        if(rows.length()>128||index>=rows.length())throw new IOException("内置运动已变化，请重新选择。");
        org.json.JSONObject row=rows.getJSONObject(index);
        Object n=row.opt("n"),m=row.opt("met");
        if(!(n instanceof String)||((String)n).trim().isEmpty()||((String)n).length()>240||!(m instanceof Number))
            throw new IOException("内置运动资料需核对。");
        double met=((Number)m).doubleValue();
        if(!Double.isFinite(met)||met<=0||met>30)throw new IOException("内置运动资料需核对。");
        Map<String,Object> parsed=new LinkedHashMap<>();parsed.put("n",n);parsed.put("met",met);
        return parsed;
    }
    static long rate(Map<String,Object> item,Map<String,Object> diary,String today)throws IOException{
        double weight=70;
        String latest=null;
        if(diary.get("weights") instanceof List)for(Object row:(List<?>)diary.get("weights")){
            if(!(row instanceof Map))continue;
            Map<?,?> entry=(Map<?,?>)row;Object date=entry.get("date"),kg=entry.get("kg");
            if(!(date instanceof String)||((String)date).compareTo(today)>0||latest!=null&&((String)date).compareTo(latest)<0)
                continue;
            double value;
            try{value=Double.parseDouble(String.valueOf(kg));}catch(RuntimeException invalid){continue;}
            if(Double.isFinite(value)&&value>0){latest=(String)date;weight=value;}
        }
        long rate=Math.round(((Number)item.get("met")).doubleValue()*weight*1.05);
        if(rate<=0||rate>100000)throw new IOException("内置运动消耗需核对。");
        return rate;
    }
}
