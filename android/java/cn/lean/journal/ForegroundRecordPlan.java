package cn.lean.journal;

import java.util.*;
import java.util.regex.Pattern;

/** Proof direction is server -> local. It never treats a missing row as permission to delete. */
final class ForegroundRecordPlan {
    private static final Set<String> TABLES=new HashSet<>(Arrays.asList(
        "exercises","weights","customFoods","customExercises","feed","favorites"));
    private static final Set<String> MARKABLE=new HashSet<>(TABLES);
    static{MARKABLE.add("meals");}
    private static final Pattern ID=Pattern.compile("[a-fA-F0-9]{8}(?:-[a-fA-F0-9]{4}){3}-[a-fA-F0-9]{12}");
    static final class Change {
        final Map<String,Object> local;
        final String table;
        final int added;
        Change(Map<String,Object> local,String table,int added){this.local=local;this.table=table;this.added=added;}
    }
    private static boolean equalKey(Map<String,Object> a,Map<String,Object> b,String key){
        return a.containsKey(key)==b.containsKey(key)&&Objects.equals(a.get(key),b.get(key));
    }
    static Change prove(Map<String,Object> base,Map<String,Object> local,Map<String,Object> fresh){
        if(base==null||local==null||fresh==null||!markers(base)||!markers(local))return null;
        Set<String> union=new LinkedHashSet<>(base.keySet());union.addAll(fresh.keySet());
        String table=null;
        for(String key:union)if(!equalKey(base,fresh,key)){
            if(table!=null||!TABLES.contains(key))return null;
            table=key;
        }
        if(table==null||!(base.get(table) instanceof List)||!(fresh.get(table) instanceof List)||!(local.get(table) instanceof List))return null;
        List<?> old=(List<?>)base.get(table),seen=(List<?>)fresh.get(table),here=(List<?>)local.get(table);
        if(here.size()!=old.size()||seen.size()<old.size()||seen.size()>old.size()+1)return null;
        if("favorites".equals(table)){
            if(seen.size()!=old.size()+1||!old.equals(here)||!old.equals(seen.subList(0,old.size())))return null;
            Object row=seen.get(old.size());
            return apply(base,local,fresh,table,null,row,1);
        }
        if(!stableTable(old)||!stableTable(seen)||!stableTable(here))return null;
        final int additions=seen.size()-old.size();
        if(additions==1){
            // The only extra permitted layout is a single feed prepend, preserving every old row in order.
            boolean append=old.equals(seen.subList(0,old.size()));
            boolean prepend="feed".equals(table)&&old.equals(seen.subList(1,seen.size()));
            if(!append&&!prepend)return null;
            Map<String,Object> rawNew=R1Json.map(seen.get(append?old.size():0));
            return apply(base,local,fresh,table,null,SevenRecordProjection.businessRow(table,rawNew),1,!append);
        }
        int selected=-1;
        for(int i=0;i<old.size();i++)if(!Objects.equals(old.get(i),seen.get(i))){
            if(selected>=0)return null;
            selected=i;
        }
        if(selected<0)return null;
        Map<String,Object> prior=SevenRecordProjection.businessRow(table,R1Json.map(old.get(selected)));
        Map<String,Object> proposed=SevenRecordProjection.businessRow(table,R1Json.map(seen.get(selected)));
        Object identity=prior.get("id");
        if(!(identity instanceof String)||!ID.matcher((String)identity).matches()||!identity.equals(proposed.get("id")))return null;
        // Scope dirty guard is in the owning receiver; additionally require
        // exact original known fields at the one target, not whichever side saved last.
        Map<String,Object> hereRow=null;
        for(Object item:here)if(identity.equals(R1Json.map(item).get("id"))){
            if(hereRow!=null)return null;
            hereRow=SevenRecordProjection.businessRow(table,R1Json.map(item));
        }
        if(!prior.equals(hereRow))return null;
        return apply(base,local,fresh,table,prior,proposed,0);
    }
    private static Change apply(Map<String,Object> base,Map<String,Object> local,Map<String,Object> fresh,
                                String table,Map<String,Object> prior,Object after,int added){
        return apply(base,local,fresh,table,prior,after,added,true);
    }
    private static Change apply(Map<String,Object> base,Map<String,Object> local,Map<String,Object> fresh,
                                String table,Map<String,Object> prior,Object after,int added,boolean feedPrepend){
        // Gate on exact FULL server document, not merely a matching field.
        Map<String,Object> replay=SevenRecordProjection.overlay(base,table,prior,after,feedPrepend);
        if(replay==null||!replay.equals(fresh))return null;
        Map<String,Object> merged=SevenRecordProjection.overlay(local,table,prior,after,feedPrepend);
        if(merged==null||merged==local)return null;
        return new Change(merged,table,added);
    }
    private static boolean stableTable(List<?> rows){
        Set<String> known=new HashSet<>();
        for(Object row:rows){
            if(!(row instanceof Map))return false;
            Object key=((Map<?,?>)row).get("id");
            if(key instanceof String&&ID.matcher((String)key).matches()&&!known.add(((String)key).toLowerCase(Locale.ROOT)))return false;
        }
        return true;
    }
    private static boolean markers(Map<String,Object> ledger){
        Object m=ledger.get("_tombstones");
        if(m==null)return true; // old R1 null/absent means none, not a deletion.
        if(!(m instanceof List))return false;
        for(Object raw:(List<?>)m){
            if(!(raw instanceof Map))return false;
            Object type=((Map<?,?>)raw).get("entity"), id=((Map<?,?>)raw).get("id");
            if(!MARKABLE.contains(type)||!(id instanceof String)||!ID.matcher((String)id).matches())return false;
        }
        return true;
    }
}
