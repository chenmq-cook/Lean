package cn.lean.journal;

import java.io.IOException;
import java.util.*;
import java.time.Instant;

/** Three-way receive of authenticated per-row mutations. Local overlap is not permission to replace any row. */
final class ScopedRecordReceive {
    private static final List<String> TABLES=Arrays.asList("meals","exercises","weights","customFoods");
    interface Suppressed {boolean holds(String table,String id)throws Exception;}
    interface CloudChoices {Accepted get(String table,String id)throws Exception;}
    static final class Accepted {
        final long revision;final Map<String,Object> row;
        Accepted(long r,Map<String,Object> row){revision=r;this.row=row;}
    }
    static final class Plan {
        final Map<String,Object> document;final int changes,overlaps;
        final boolean complete;
        Plan(Map<String,Object> doc,int edits,int held,boolean supported){
            document=doc;changes=edits;overlaps=held;complete=supported&&held==0;
        }
    }
    private static final String MARKS="_tombstones";
    private static String key(Object id){
        return id instanceof String&&NativeMealDeletions.validId((String)id)?((String)id).toLowerCase(Locale.ROOT):null;
    }
    private static Map<String,Map<String,Object>> rows(Object table)throws IOException{
        if(!(table instanceof List))throw new IOException();
        Map<String,Map<String,Object>> index=new LinkedHashMap<>();
        for(Object row:(List<?>)table){
            if(!(row instanceof Map))throw new IOException();
            Map<String,Object> data=R1Json.map(row);String id=key(data.get("id"));
            if(id!=null&&index.put(id,data)!=null)throw new IOException();
        }
        return index;
    }
    private static List<?> opaqueRows(Object value){
        List<Object> result=new ArrayList<>();
        for(Object row:(List<?>)value)if(key(R1Json.map(row).get("id"))==null)result.add(row);
        return result;
    }
    private static Map<String,Map<String,Object>> marks(Map<String,Object> raw)throws IOException{
        Map<String,Map<String,Object>> result=new LinkedHashMap<>();
        if(raw.get(MARKS)==null)return result;
        if(!(raw.get(MARKS) instanceof List))throw new IOException();
        for(Object value:(List<?>)raw.get(MARKS)){
            if(!(value instanceof Map))throw new IOException();
            Map<String,Object> mark=R1Json.map(value);
            Object entity=mark.get("entity");String id=key(mark.get("id"));
            if(id==null||!(entity instanceof String)||result.put(entity+":"+id,mark)!=null)throw new IOException();
        }
        return result;
    }
    private static Map<String,Object> wire(Map<String,Object> row){
        if(row==null)return null;
        Map<String,Object> copy=new LinkedHashMap<>(row);
        if(copy.get("photo")==null||"".equals(copy.get("photo")))copy.remove("photo");
        return copy;
    }
    private static Map<String,Object> comparable(String table,Map<String,Object> row){
        // Compare only synchronized business fields. Device extensions,
        // attachments and usage counters do not turn a cloud edit into a conflict.
        return row==null?null:SevenRecordProjection.businessRow(table,row);
    }
    private static boolean naturalCollision(String table,Map<String,Map<String,Object>> here,String id,Map<String,Object> incoming){
        String natural="weights".equals(table)?"date":"customFoods".equals(table)?"n":null;
        if(natural==null)return false;
        Object value=incoming.get(natural);if(!(value instanceof String))return true;
        for(Map.Entry<String,Map<String,Object>> row:here.entrySet())
            if(!row.getKey().equals(id)&&value.equals(row.getValue().get(natural)))return true;
        return false;
    }
    private static final String FAVORITES="favorites",LINKS="_leanFavoriteLinksV1";
    private static boolean sameSlot(Map<String,Object> a,Map<String,Object> b,String key){
        return a.containsKey(key)==b.containsKey(key)&&VerifiedBatch.same(a.get(key),b.get(key));
    }
    /** Only exact linked favorite removals accompanying individually marked food deletions. */
    private static Map<String,String> linkedRemoval(Map<String,Object> base,Map<String,Object> fresh,
                                                     Map<String,Map<String,Object>> marks)throws IOException{
        Map<String,String> result=new LinkedHashMap<>();
        if(sameSlot(base,fresh,FAVORITES)&&sameSlot(base,fresh,LINKS))return result;
        if(!(base.get(FAVORITES) instanceof List)||!(base.get(LINKS) instanceof List)||
           !(fresh.get(FAVORITES) instanceof List)||!(fresh.get(LINKS) instanceof List))return null;
        List<?> originalFavorites=(List<?>)base.get(FAVORITES),originalLinks=(List<?>)base.get(LINKS);
        List<Object> remainingNames=new ArrayList<>(originalFavorites),remainingLinks=new ArrayList<>(originalLinks);
        Map<String,Map<String,Object>> old=rows(base.get("customFoods")),after=rows(fresh.get("customFoods"));
        for(Object item:originalLinks){
            if(!(item instanceof Map))return null;
            Map<String,Object> link=R1Json.map(item);String id=key(link.get("id"));
            if(!(link.get("key") instanceof String)||id==null||link.size()!=2)return null;
            String name=(String)link.get("key");
            if(old.containsKey(id)&&!after.containsKey(id)&&marks.containsKey("customFoods:"+id)){
                if(Collections.frequency(originalFavorites,name)!=1||
                   originalLinks.stream().filter(x->name.equals(R1Json.map(x).get("key"))||
                       id.equals(key(R1Json.map(x).get("id")))).count()!=1)return null;
                result.put(id,name);remainingNames.remove(name);remainingLinks.remove(item);
            }
        }
        return VerifiedBatch.same(remainingNames,fresh.get(FAVORITES))&&VerifiedBatch.same(remainingLinks,fresh.get(LINKS))?result:null;
    }
    // Receive-only ancestor for the next partial pull. Advance just the
    // identities/fields that actually converged, including a previously
    // received insert that can subsequently be edited or deleted while
    // another row conflicts. Every top-level slot participates: the four
    // record tables row by row, profile/goalHistory field by field (goal
    // days recurse), favorites element by element, customExercises/feed/
    // favorite-links row by row, tombstones mark by mark, and any other
    // extension key by key. A slot that did not converge keeps its base
    // value, so the conflict stays visible on the next pull instead of
    // being silently acknowledged; a slot that did converge must not be
    // held back by an unrelated conflict elsewhere in the document.
    private static final Object ABSENT=new Object();
    private static Object slotValue(Map<String,Object> doc,String key){
        return doc.containsKey(key)?doc.get(key):ABSENT;
    }
    private static boolean sameValue(Object a,Object b){
        return a==ABSENT||b==ABSENT?a==b:VerifiedBatch.same(a,b);
    }
    private static boolean mapOrAbsent(Object v){return v==ABSENT||v instanceof Map;}
    private static boolean listOrAbsent(Object v){return v==ABSENT||v instanceof List;}
    static Map<String,Object> advance(Map<String,Object> base,Map<String,Object> installed,
                                      Map<String,Object> remote)throws IOException{
        Map<String,Object> out=new LinkedHashMap<>(base);
        for(String table:TABLES){
            if(!(base.get(table) instanceof List)||!(installed.get(table) instanceof List)||
               !(remote.get(table) instanceof List)){
                if(sameSlot(installed,remote,table)){
                    if(remote.containsKey(table))out.put(table,remote.get(table));else out.remove(table);
                }
                continue;
            }
            Map<String,Map<String,Object>> old=rows(base.get(table)),here=rows(installed.get(table)),next=rows(remote.get(table));
            Set<String> ids=new LinkedHashSet<>(old.keySet());ids.addAll(next.keySet());
            for(String id:ids){
                if(!VerifiedBatch.same(comparable(table,here.get(id)),comparable(table,next.get(id))))continue;
                if(next.containsKey(id))old.put(id,next.get(id));else old.remove(id);
            }
            List<Object> list=new ArrayList<>(opaqueRows(base.get(table)));list.addAll(old.values());out.put(table,list);
        }
        Set<String> keys=new LinkedHashSet<>(base.keySet());
        keys.addAll(installed.keySet());keys.addAll(remote.keySet());
        for(String key:keys){
            if(TABLES.contains(key))continue;
            Object advanced=advanceValue(key,slotValue(base,key),slotValue(installed,key),slotValue(remote,key),true);
            if(advanced==ABSENT)out.remove(key);else out.put(key,advanced);
        }
        return out;
    }
    private static Object advanceValue(String key,Object base,Object installed,Object remote,boolean top)throws IOException{
        if(sameValue(installed,remote))return remote;
        // Opaque acknowledgement is top-level only: the receiver never
        // copies an unknown extension slot, so with no local competition
        // the authenticated value may enter the ancestor or the next pull
        // can never complete. A nested value (profile/goalHistory field,
        // goal subfield, extension subkey) is never acknowledged this
        // way: installed != remote there keeps the base value, so an
        // uninstalled cloud change stays visible instead of being
        // silently consumed (and a deleted goal day keeps its base goal
        // instead of collapsing to {}).
        if(top&&!isKnownSlot(key)&&sameValue(installed,base))return remote;
        if(MARKS.equals(key)&&listOrAbsent(base)&&listOrAbsent(installed)&&listOrAbsent(remote))
            return advanceMarks(base,installed,remote);
        if(mapOrAbsent(base)&&mapOrAbsent(installed)&&mapOrAbsent(remote)&&
           (installed instanceof Map||remote instanceof Map)){
            Map<String,Object> prior=base instanceof Map?R1Json.map(base):Collections.emptyMap();
            Map<String,Object> here=installed instanceof Map?R1Json.map(installed):Collections.emptyMap();
            Map<String,Object> next=remote instanceof Map?R1Json.map(remote):Collections.emptyMap();
            Set<String> fields=new LinkedHashSet<>(prior.keySet());
            fields.addAll(here.keySet());fields.addAll(next.keySet());
            Map<String,Object> merged=new LinkedHashMap<>();
            for(String field:fields){
                Object value=advanceValue(field,slotValue(prior,field),slotValue(here,field),slotValue(next,field),false);
                if(value!=ABSENT)merged.put(field,value);
            }
            // No field converged and there was no base slot: do not
            // fabricate an empty ancestor slot the cloud never had.
            if(merged.isEmpty()&&base==ABSENT)return ABSENT;
            return merged;
        }
        if(listOrAbsent(base)&&listOrAbsent(installed)&&listOrAbsent(remote)){
            Object rows=advanceRows(key,base,installed,remote);
            if(rows!=null)return rows;
            Object elements=advanceElements(base,installed,remote);
            if(elements!=null)return elements;
        }
        return base;
    }
    private static boolean isKnownSlot(String key){
        return Arrays.asList("version","profile","goalHistory",FAVORITES,LINKS,
            "customExercises","feed",MARKS).contains(key);
    }
    // Id-keyed lists (customExercises, feed, favorite links): advance the
    // rows whose installed copy already equals the cloud copy.
    private static Object advanceRows(String key,Object base,Object installed,Object remote)throws IOException{
        for(Object v:Arrays.asList(base,installed,remote)){
            if(v==ABSENT)continue;
            Set<String> seen=new HashSet<>();
            for(Object item:(List<?>)v){
                if(!(item instanceof Map))return null;
                String id=key(R1Json.map(item).get("id"));
                if(id==null||!seen.add(id))return null;
            }
        }
        Map<String,Map<String,Object>> old=base==ABSENT?new LinkedHashMap<>():rows(base);
        Map<String,Map<String,Object>> here=installed==ABSENT?Collections.emptyMap():rows(installed);
        Map<String,Map<String,Object>> next=remote==ABSENT?Collections.emptyMap():rows(remote);
        Set<String> ids=new LinkedHashSet<>(old.keySet());ids.addAll(next.keySet());
        for(String id:ids){
            if(!VerifiedBatch.same(comparable(key,here.get(id)),comparable(key,next.get(id))))continue;
            if(next.containsKey(id))old.put(id,next.get(id));else old.remove(id);
        }
        if(old.isEmpty()&&base==ABSENT)return ABSENT;
        return new ArrayList<>(old.values());
    }
    // Plain element lists (favorites): an element advances when both
    // sides agree on it; a base element one side dropped while the other
    // kept it stays in the ancestor so the disagreement remains visible.
    private static Object advanceElements(Object base,Object installed,Object remote){
        for(Object v:Arrays.asList(base,installed,remote)){
            if(v==ABSENT)continue;
            for(Object item:(List<?>)v)if(item instanceof Map||item instanceof List)return null;
        }
        List<?> prior=base==ABSENT?Collections.emptyList():(List<?>)base;
        List<?> here=installed==ABSENT?Collections.emptyList():(List<?>)installed;
        List<?> next=remote==ABSENT?Collections.emptyList():(List<?>)remote;
        List<Object> out=new ArrayList<>();
        for(Object item:prior){
            boolean inHere=containsSame(here,item),inNext=containsSame(next,item);
            if(inHere==inNext){if(inHere)out.add(item);}
            else out.add(item);
        }
        for(Object item:next)
            if(!containsSame(prior,item)&&containsSame(here,item)&&!containsSame(out,item))out.add(item);
        if(out.isEmpty()&&base==ABSENT)return ABSENT;
        return out;
    }
    private static boolean containsSame(List<?> list,Object item){
        for(Object value:list)if(VerifiedBatch.same(value,item))return true;
        return false;
    }
    private static Object advanceMarks(Object base,Object installed,Object remote)throws IOException{
        Map<String,Map<String,Object>> prior=base==ABSENT?Collections.emptyMap():
            marks(Collections.singletonMap(MARKS,base));
        Map<String,Map<String,Object>> here=installed==ABSENT?Collections.emptyMap():
            marks(Collections.singletonMap(MARKS,installed));
        Map<String,Map<String,Object>> next=remote==ABSENT?Collections.emptyMap():
            marks(Collections.singletonMap(MARKS,remote));
        Map<String,Map<String,Object>> out=new LinkedHashMap<>();
        Set<String> ids=new LinkedHashSet<>(prior.keySet());
        ids.addAll(here.keySet());ids.addAll(next.keySet());
        for(String id:ids){
            if(here.containsKey(id)&&next.containsKey(id))out.put(id,next.get(id));
            else if(prior.containsKey(id)&&(here.containsKey(id)||next.containsKey(id)))
                out.put(id,prior.get(id));
        }
        if(out.isEmpty()&&base==ABSENT)return ABSENT;
        return new ArrayList<>(out.values());
    }
    static Plan project(Map<String,Object> base,Map<String,Object> local,Map<String,Object> fresh,Suppressed suppressed)throws Exception{
        return project(base,local,fresh,suppressed,0,0,(table,id)->null);
    }
    static Plan project(Map<String,Object> base,Map<String,Object> local,Map<String,Object> fresh,Suppressed suppressed,
                        long baseRev,long freshRev,CloudChoices choices)throws Exception{
        Instant now=Instant.now();
        return project(base,local,fresh,suppressed,baseRev,freshRev,choices,now,now);
    }
    static Plan project(Map<String,Object> base,Map<String,Object> local,Map<String,Object> fresh,Suppressed suppressed,
                        long baseRev,long freshRev,CloudChoices choices,Instant started,Instant now)throws Exception{
        if(base==null||local==null||fresh==null||freshRev<baseRev)return null;
        for(Map<String,Object> doc:Arrays.asList(base,local,fresh))
            if(!VerifiedBatch.same(doc.get("version"),3))return null;
        Map<String,Map<String,Object>> seen=marks(fresh),hereMarks=marks(local);
        Map<String,Object> output=new LinkedHashMap<>(local);
        int changes=0,overlaps=0;
        // Validate settings/other tables separately. An unrelated field cannot
        // veto an authenticated deletion, or be acknowledged without applying it.
        Map<String,String> linked=linkedRemoval(base,fresh,seen);
        Map<String,Object> other=new LinkedHashMap<>(fresh);
        for(String table:TABLES)other.put(table,base.get(table));
        if(linked!=null&&!linked.isEmpty()){
            other.put(FAVORITES,base.get(FAVORITES));other.put(LINKS,base.get(LINKS));
        }
        if(linked==null)linked=Collections.emptyMap();
        Map<String,Object> extra=new LinkedHashMap<>(local);
        boolean supported=VerifiedBatch.merge(base,local,other,extra,started,now)>=0;
        if(supported&&!VerifiedBatch.same(local,extra)){output=extra;changes++;}
        if(!supported){
            // An opaque extension, an older goal or a single disputed field
            // must not postpone other validated peer preferences.
            for(String key:Arrays.asList("profile","goalHistory")){
                if(fresh.containsKey(key)&&!(fresh.get(key) instanceof Map)||base.containsKey(key)&&!(base.get(key) instanceof Map)||
                   local.containsKey(key)&&!(local.get(key) instanceof Map))continue;
                Map<String,Object> prior=base.containsKey(key)?R1Json.map(base.get(key)):Collections.emptyMap();
                Map<String,Object> here=local.containsKey(key)?R1Json.map(local.get(key)):Collections.emptyMap();
                Map<String,Object> incoming=fresh.containsKey(key)?R1Json.map(fresh.get(key)):Collections.emptyMap();
                Map<String,Object> merged=new LinkedHashMap<>(here);
                java.time.LocalDate today=now.atOffset(RebuiltSync.LEDGER_ZONE).toLocalDate();
                // Only a known, unchanged slot can follow a peer removal. Leave
                // device extensions and any locally changed value untouched.
                for(String field:prior.keySet()){
                    if(incoming.containsKey(field)||!here.containsKey(field))continue;
                    Object previous=prior.get(field);
                    if("profile".equals(key)?!ForegroundSettingsPlan.validProfile(field,previous,today):
                       !ForegroundSettingsPlan.receivableGoal(field,previous,null,today))continue;
                    if(!sameSlot(prior,here,field)){overlaps++;continue;}
                    merged.remove(field);changes++;
                }
                for(String field:incoming.keySet()){
                    if(sameSlot(prior,incoming,field)||sameSlot(here,incoming,field))continue;
                    Object value=incoming.get(field);
                    if("profile".equals(key)?!ForegroundSettingsPlan.validProfile(field,value,today):
                       !ForegroundSettingsPlan.receivableGoal(field,value,prior.get(field),today))continue;
                    if(!sameSlot(prior,here,field)){overlaps++;continue;}
                    merged.put(field,value);changes++;
                }
                if(merged.isEmpty()&&!fresh.containsKey(key)&&base.containsKey(key))output.remove(key);
                else if(!VerifiedBatch.same(here,merged))output.put(key,merged);
            }
        }
        for(String table:TABLES){
            Map<String,Map<String,Object>> before=rows(base.get(table)),here=rows(local.get(table)),after=rows(fresh.get(table));
            if(!VerifiedBatch.same(opaqueRows(base.get(table)),opaqueRows(fresh.get(table))))supported=false;
            Set<String> ids=new LinkedHashSet<>(before.keySet());ids.addAll(after.keySet());
            // Tombstones can remove a locally hidden entry or a peer entry the old head did not contain.
            for(String name:seen.keySet())if(name.startsWith(table+":"))ids.add(name.substring(table.length()+1));
            // Remove old identities before testing same-day/name collisions.
            List<String> order=new ArrayList<>(ids);
            order.sort(Comparator.comparing(after::containsKey));
            for(String id:order){
                String marker=table+":"+id;
                Map<String,Object> old=before.get(id),disk=here.get(id),next=after.get(id);
                Accepted chosen;
                try{chosen=choices.get(table,id);}catch(IOException corrupt){overlaps++;continue;}
                if(chosen!=null&&chosen.revision>baseRev){
                    if(freshRev<chosen.revision||freshRev==chosen.revision&&!VerifiedBatch.same(wire(chosen.row),wire(next))){
                        overlaps++;continue;
                    }
                    old=chosen.row;
                }
                if(seen.containsKey(marker)){
                    if(next!=null)return null;
                    // Authenticated cloud tombstone is the newer state: apply
                    // the deletion directly even if the local row diverged
                    // from the ancestor. Never park it as a fake conflict.
                    if(disk!=null){here.remove(id);changes++;}
                    if(!hereMarks.containsKey(marker)){hereMarks.put(marker,seen.get(marker));changes++;}
                    continue;
                }
                if(VerifiedBatch.same(comparable(table,old),comparable(table,next)))continue;
                if(next==null){
                    // Absence alone is not a deletion. Retain this row and its
                    // ancestor until an explicit marker or local decision arrives.
                    // A confirmed local delete was already masked before project().
                    if(disk!=null)overlaps++;
                    continue;
                }
                if(suppressed.holds(table,id)){overlaps++;continue;}
                if(wire(next).containsKey("photo")||hereMarks.containsKey(marker)||
                   naturalCollision(table,here,id,next)){overlaps++;continue;}
                if(disk!=null&&VerifiedBatch.same(comparable(table,disk),comparable(table,next)))continue; // already reflected locally
                if(disk==null?old!=null:old==null||!VerifiedBatch.same(comparable(table,disk),comparable(table,old))){
                    overlaps++;continue;
                }
                Map<String,Object> merged=new LinkedHashMap<>(next);
                if(disk!=null){
                    Map<String,Object> business=comparable(table,disk);
                    for(String field:disk.keySet())
                        if(!old.containsKey(field)&&!business.containsKey(field))
                            merged.putIfAbsent(field,disk.get(field));
                    if(disk.containsKey("photo"))merged.put("photo",disk.get("photo"));
                }
                if("customFoods".equals(table)&&disk!=null&&disk.containsKey("uses"))merged.put("uses",disk.get("uses"));
                here.put(id,merged);changes++;
            }
            List<Object> list=new ArrayList<>();
            for(Object row:(List<?>)local.get(table)){
                String id=key(R1Json.map(row).get("id"));
                if(id==null)list.add(row);
                else if(here.containsKey(id))list.add(here.remove(id));
            }
            list.addAll(here.values());
            output.put(table,list);
        }
        if(!linked.isEmpty()){
            if(!(local.get(FAVORITES) instanceof List)||!(local.get(LINKS) instanceof List))overlaps+=linked.size();
            else{
                List<Object> favorites=new ArrayList<>((List<?>)local.get(FAVORITES)),links=new ArrayList<>((List<?>)local.get(LINKS));
                for(Map.Entry<String,String> deletion:linked.entrySet()){
                    String id=deletion.getKey(),name=deletion.getValue();
                    if(!hereMarks.containsKey("customFoods:"+id)){overlaps++;continue;}
                    Object matched=null;
                    boolean ambiguous=false;
                    for(Object item:links){
                        if(!(item instanceof Map)){ambiguous=true;break;}
                        Map<String,Object> link=R1Json.map(item);
                        if(id.equals(key(link.get("id")))||name.equals(link.get("key"))){
                            if(matched!=null||link.size()!=2||!id.equals(key(link.get("id")))||!name.equals(link.get("key"))){
                                ambiguous=true;break;
                            }
                            matched=item;
                        }
                    }
                    if(!ambiguous&&matched==null&&!favorites.contains(name))continue;
                    if(ambiguous||matched==null||Collections.frequency(favorites,name)!=1){overlaps++;continue;}
                    links.remove(matched);favorites.remove(name);changes++;
                }
                output.put(FAVORITES,favorites);output.put(LINKS,links);
            }
        }
        if(!hereMarks.isEmpty()||local.containsKey(MARKS)&&local.get(MARKS) instanceof List)
            output.put(MARKS,new ArrayList<>(hereMarks.values()));
        return new Plan(output,changes,overlaps,supported);
    }
}
