package cn.lean.journal;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.function.BooleanSupplier;
import org.json.JSONArray;
import org.json.JSONObject;

/** The renderer can obtain a display-only view. Only an actual native Button can pass a scoped confirmation. */
final class NativeFavoriteEntry {
    private final Journal journal;
    private final JournalFirstPullStore owners;
    private final FavoriteVisibilityFile visibility;
    private final List<Map<String,Object>> catalogue;
    private final Set<String> protectedKeys;
    static final class Choice {
        final int index;
        final String key,catalogueStamp;
        final FavoriteStringTicket.Scope scope;
        final boolean selected;
        Choice(int i,String k,String stamp,FavoriteStringTicket.Scope scope,boolean s){
            index=i;key=k;catalogueStamp=stamp;this.scope=scope;selected=s;
        }
        boolean same(Choice other){
            return other!=null&&index==other.index&&selected==other.selected&&key.equals(other.key)&&
                scope.matches(other.scope)&&catalogueStamp.equals(other.catalogueStamp);
        }
    }
    NativeFavoriteEntry(Journal j,File noBackup,SessionSignOutFence.DirectorySync sync,String bundled)throws Exception{
        journal=j;owners=new JournalFirstPullStore(j,noBackup);visibility=new FavoriteVisibilityFile(j,noBackup,sync);
        Map<String,Object> wrapper=R1Json.object(("{\"rows\":"+bundled+"}").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        List<Map<String,Object>> values=new ArrayList<>();Set<String> keys=new HashSet<>();
        for(Object row:(List<?>)wrapper.get("rows")){
            Map<String,Object> food=R1Json.map(row);
            if(!FavoriteStringTicket.key(food.get("n")))throw new IOException("目录名称需核对");
            // Immutable parse output. No renderer row or title is an identity source.
            values.add(food);keys.add((String)food.get("n"));
            if(food.get("legacy") instanceof List)for(Object old:(List<?>)food.get("legacy")){
                if(!FavoriteStringTicket.key(old))throw new IOException("目录历史键需核对");
                keys.add((String)old);
            }
        }
        catalogue=Collections.unmodifiableList(values);protectedKeys=Collections.unmodifiableSet(keys);
    }
    private static List<String> strings(Object raw)throws IOException{
        if(!(raw instanceof List))throw new IOException("本机常吃需核对");
        List<String> result=new ArrayList<>();Set<String> unique=new HashSet<>();
        for(Object key:(List<?>)raw){
            if(!FavoriteStringTicket.key(key)||!unique.add((String)key))throw new IOException("本机常吃需核对");
            result.add((String)key);
        }
        return result;
    }
    private Map<String,Object> raw()throws Exception{
        if(!journal.readyForExplicitMeal()||!journal.data.isFile())throw new IOException("本机账本需核对");
        return R1Json.object(Journal.read(journal.data));
    }
    JSONObject presentation()throws Exception{
        synchronized(journal){
            String owner=owners.boundOwnerForFavoriteView();
            if(owner==null)return new JSONObject().put("managed",false).put("ready",true);
            Map<String,Object> data=raw();
            List<String> list=data.containsKey("favorites")?strings(data.get("favorites")):Collections.emptyList();
            return new JSONObject().put("managed",true).put("ready",true).put("raw",new JSONArray(list))
                .put("hidden",new JSONArray(new TreeSet<>(visibility.read(owner))));
        }
    }
    /** A legacy renderer cannot delete or re-add any Native catalogue key through generic saveData. */
    void protectGenericSave(JSONObject payload)throws Exception{
        synchronized(journal){
            String owner=owners.boundOwnerForFavoriteView();
            if(owner==null||!journal.data.isFile())return;
            if(!journal.readyForExplicitMeal())throw new IOException("本机常吃需核对，未覆盖历史记录");
            Map<String,Object> existing=raw();
            List<String> old=existing.containsKey("favorites")?strings(existing.get("favorites")):Collections.emptyList();
            if(!payload.has("favorites")){
                if(existing.containsKey("favorites"))payload.put("favorites",new JSONArray(old));
                return;
            }
            JSONArray input=payload.optJSONArray("favorites");
            if(input==null)throw new IOException("本机常吃需核对");
            List<Object> specified=new ArrayList<>();
            for(int i=0;i<input.length();i++)specified.add(input.get(i));
            List<String> helper=strings(specified);
            Set<String> allowedLocal=new LinkedHashSet<>(helper);
            allowedLocal.removeAll(protectedKeys);
            List<String> result=new ArrayList<>();
            for(String key:old)if(protectedKeys.contains(key)||allowedLocal.remove(key))result.add(key);
            result.addAll(allowedLocal);
            payload.put("favorites",new JSONArray(result));
        }
    }
    Choice project(int index,String owner,String restore,long activity,long page)throws Exception{
        synchronized(journal){
            if(owner==null||restore==null||!owner.equals(owners.boundOwnerForFavoriteView())||activity<0||page<0)return null;
            Map<String,Object> local=raw();
            FavoriteStringTicket.Scope scope=new FavoriteStringTicket.Scope(owner,restore,activity,page);
            FavoriteStringTicket.Ticket lookup=FavoriteStringTicket.prepareForNativeStar(scope,catalogue,index);
            if(lookup==null)return null;
            String key=lookup.naturalKey();
            FavoriteStringTicket.Proposal existing=FavoriteStringTicket.projectDurable(local,key,FavoriteStringTicket.evidence(lookup));
            if(existing.state!=FavoriteStringTicket.State.APPLIED_CANDIDATE&&existing.state!=FavoriteStringTicket.State.ALREADY_PRESENT)return null;
            Set<String> hidden=visibility.read(owner);
            // Only the relevant exact catalogue/list state, not a renderer claim or a bearer.
            String stamp=JSONStamp.of(local,hidden);
            return new Choice(index,key,stamp,scope,existing.state==FavoriteStringTicket.State.ALREADY_PRESENT&&!hidden.contains(key));
        }
    }
    String performNativeStar(NativeFixtureActions flow,Choice expected,BooleanSupplier window)throws Exception{
        if(expected==null||!window.getAsBoolean())return "stale";
        return performNativeStar(flow,expected,window,window);
    }
    String performNativeStar(NativeFixtureActions flow,Choice expected,BooleanSupplier click,BooleanSupplier window)throws Exception{
        if(expected==null||!click.getAsBoolean()||!window.getAsBoolean())return "stale";
        return flow.confirmFavoriteEntry(this,expected,click,window);
    }
    FavoriteStringTicket.Ticket ticket(Choice actual){
        return FavoriteStringTicket.prepareForNativeStar(actual.scope,catalogue,actual.index);
    }
    private static final class JSONStamp {
        static String of(Map<String,Object> source,Set<String> hidden)throws Exception{
            Map<String,Object> slots=new LinkedHashMap<>();
            for(String key:Arrays.asList("favorites","customFoods","_leanFavoriteLinksV1","_tombstones"))
                if(source.containsKey(key))slots.put(key,source.get(key));
            slots.put("hidden",new ArrayList<>(new TreeSet<>(hidden)));
            byte[] sha=java.security.MessageDigest.getInstance("SHA-256").digest(R1Json.bytes(slots,Journal.MAX_DOC));
            StringBuilder out=new StringBuilder(64);
            for(byte b:sha)out.append(String.format(Locale.ROOT,"%02x",b&255));
            return out.toString();
        }
    }
}
