package cn.lean.journal;

import org.json.JSONArray;
import org.json.JSONObject;
import java.io.IOException;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/** Native, local-only. Caller stages the meal and this helper in the SAME unsaved Journal candidate. */
final class LocalManualFoodTemplate {
    enum Outcome { EDIT_UNCHANGED, BUILTIN_UNCHANGED, CREATED, UPDATED }
    private LocalManualFoodTemplate(){}
    static Outcome apply(JSONObject candidate,Set<String> builtin,Map<String,Object> meal,
                         boolean isNew,Supplier<String> newId)throws Exception {
        if(!isNew)return Outcome.EDIT_UNCHANGED;
        if(!(meal.get("name") instanceof String))throw new IOException("Invalid local template name");
        String name=trim((String)meal.get("name"));
        if(name.isEmpty())throw new IOException("Invalid local template name");
        JSONArray foods=candidate.optJSONArray("customFoods");
        if(foods==null)throw new IOException("Invalid local template list");
        JSONObject existing=null;
        for(int i=0;i<foods.length();i++){
            JSONObject food=foods.optJSONObject(i);
            if(food!=null&&name.equals(food.opt("n"))){existing=food;break;}
        }
        if(existing==null&&builtin.contains(name))return Outcome.BUILTIN_UNCHANGED;
        long kcal=Math.round(number(meal,"kcal"));
        double c=round1(number(meal,"carbs")),f=round1(number(meal,"fat")),p=round1(number(meal,"protein"));
        if(existing!=null){
            Object raw=existing.opt("uses");
            double previous=raw==null||raw==JSONObject.NULL?0:raw instanceof Number?((Number)raw).doubleValue():Double.NaN;
            if(!Double.isFinite(previous)||Math.abs(previous)>=9_007_199_254_740_991d)
                throw new IOException("Unclear local template usage count");
            existing.put("k",kcal).put("c",c).put("f",f).put("p",p).put("uses",previous+1);
            return Outcome.UPDATED;
        }
        String id=newId.get();
        if(id==null||id.isEmpty())throw new IOException("Missing local template identity");
        for(int i=0;i<foods.length();i++){
            JSONObject food=foods.optJSONObject(i);
            if(food!=null&&id.equals(food.opt("id")))throw new IOException("Duplicate local template identity");
        }
        foods.put(new JSONObject().put("id",id).put("n",name).put("k",kcal)
                .put("c",c).put("f",f).put("p",p).put("uses",1));
        return Outcome.CREATED;
    }
    private static double number(Map<String,Object> row,String name)throws IOException {
        Object r=row.get(name);
        double n=r instanceof Number?((Number)r).doubleValue():Double.NaN;
        if(!Double.isFinite(n)||n<0||n>100000)throw new IOException("Invalid local template nutrition");
        return n;
    }
    private static double round1(double n){return Math.round(n*10)/10d;}
    private static boolean space(char c){
        return (c>=0x0009&&c<=0x000D)||c==0x0020||c==0x00A0||c==0x1680||
               (c>=0x2000&&c<=0x200A)||c==0x2028||c==0x2029||c==0x202F||c==0x205F||c==0x3000||c==0xFEFF;
    }
    private static String trim(String s){
        int i=0,j=s.length();while(i<j&&space(s.charAt(i)))i++;while(j>i&&space(s.charAt(j-1)))j--;
        return s.substring(i,j);
    }
}
