package cn.lean.journal;

import java.io.*;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.function.BooleanSupplier;

/** Isolate proven, unsent portion conflicts. Opaque, attempted or in-flight
 * edits never qualify. Only a native choice can relinquish one exact row. */
final class NativeQuickReview {
    private static void require(boolean ok)throws IOException{
        if(!ok)throw new IOException("记录已有变化，请联网后重新核对。");
    }
    private static final List<String> AMOUNTS=Arrays.asList("servings","grams","kcal","carbs","fat","protein");
    static final class Plan {
        final Map<String,Object> visible,masked;
        final int added;
        Plan(Map<String,Object> visible,Map<String,Object> masked,int added){
            this.visible=visible;this.masked=masked;this.added=added;
        }
    }
    static final class Row {
        final String id,op;
        final Map<String,Object> document,local;
        final File file;
        final int index;
        Row(File path,Map<String,Object> doc,Map<String,Object> row,int pos){
            id=(String)doc.get("id");op=(String)doc.get("op");document=doc;local=row;file=path;index=pos;
        }
    }
    static final class Prompt {
        final String id,token=UUID.randomUUID().toString();
        final Row hold;
        final AndroidR1Foreground.Binding scope;
        final NativeSessionAuthority.Lease lease;
        final AndroidR1Transport.Ledger remote;
        final Map<String,Object> cloud;
        final byte[] before;
        final long timeout=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(60);
        private boolean used;
        Prompt(Row row,AndroidR1Foreground.Binding scope,NativeSessionAuthority.Lease lease,
               AndroidR1Transport.Ledger remote,byte[] before)throws Exception{
            id=row.id;hold=row;this.scope=scope;this.lease=lease;this.remote=remote;this.before=before;
            cloud=NativeMealDeletions.row(remote.data(),id);
            require(cloud!=null||NativeMealDeletions.marked(remote.data(),id));
        }
        synchronized boolean consume(){if(used||System.nanoTime()-timeout>=0)return false;used=true;return true;}
    }
    static boolean inDoubt(Map<String,Object> p){
        return Boolean.TRUE.equals(p.get("attempted"))&&Boolean.TRUE.equals(p.get("quickReview"))&&
            p.get("floor") instanceof Long&&p.get("conflictAt") instanceof Long&&(Long)p.get("floor")>0&&
            (Long)p.get("conflictAt")>=(Long)p.get("floor")&&(Long)p.get("conflictAt")<=RebuiltSync.SAFE_REV;
    }
    static void requireFloor(Map<String,Row> holds,long revision)throws IOException{
        for(Row r:holds.values())if(inDoubt(r.document))require(revision>=(Long)r.document.get("conflictAt"));
    }
    static Map<String,Row> holds(File metadata,AndroidR1Foreground.Binding scope,Map<String,Object> local)throws Exception{
        Map<String,Row> result=new LinkedHashMap<>();
        for(Map.Entry<String,File> slot:NativeQuickOutbox.inspect(metadata).entrySet()){
            File file=slot.getValue();
            Map<String,Object> ticket=R1Json.object(Journal.read(Files.newInputStream(file.toPath(),LinkOption.NOFOLLOW_LINKS),16384));
            String id=slot.getKey();
            require("meal-v1".equals(ticket.get("shortcut"))&&"committed".equals(ticket.get("phase"))&&
                Boolean.TRUE.equals(ticket.get("quickReview"))&&(inDoubt(ticket)||
                    Boolean.FALSE.equals(ticket.get("attempted"))&&!ticket.containsKey("conflictAt"))&&
                !ticket.containsKey("rejected")&&!ticket.containsKey("table")&&!ticket.containsKey("type")&&
                scope.owner.equals(ticket.get("owner"))&&scope.restoreEpoch.equals(ticket.get("restoreEpoch"))&&
                id.equals(ticket.get("id"))&&NativeMealDeletions.validId((String)ticket.get("op"))&&
                (ticket.get("old") instanceof Map||inDoubt(ticket)&&ticket.containsKey("old")&&ticket.get("old")==null)&&
                ticket.get("saved") instanceof Map);
            Map<String,Object> current=NativeMealDeletions.row(local,id);
            require(current!=null&&!NativeMealDeletions.marked(local,id));
            Map<String,Object> target=new LinkedHashMap<>(R1Json.map(ticket.get("saved")));
            boolean inserted=ticket.get("old")==null;
            if(inserted)require(inDoubt(ticket)&&NativeQuickMeal.extra(current).isEmpty());
            Map<String,Object> old=new LinkedHashMap<>(inserted?target:R1Json.map(ticket.get("old")));
            require((ticket.containsKey("extras")?NativeQuickMeal.opaqueDigest(current).equals(ticket.get("extras")):
                NativeQuickMeal.extra(current).isEmpty())&&NativeMealDeletions.sameRow(current,current)&&
                VerifiedBatch.same(NativeQuickMeal.project(current),target)&&
                NativeRecordGate.valid(new NativeRecordGate.Edit(scope.owner,id,0,null,old,false,false))&&
                NativeRecordGate.valid(new NativeRecordGate.Edit(scope.owner,id,0,null,target,false,false)));
            old.keySet().removeAll(AMOUNTS);target.keySet().removeAll(AMOUNTS);
            if(Boolean.TRUE.equals(ticket.get("manualSave"))){old.remove("name");target.remove("name");}
            require(old.equals(target));
            result.put(id,new Row(file,ticket,current,((List<?>)local.get("meals")).indexOf(current)));
        }
        require(!result.isEmpty());return result;
    }
    private static List<Object> marks(Map<String,Object> doc,Set<String> skip)throws Exception{
        List<Object> rest=new ArrayList<>();
        if(doc.get("_tombstones")==null)return rest;
        require(doc.get("_tombstones") instanceof List);
        for(Object item:(List<?>)doc.get("_tombstones")){
            Map<String,Object> m=R1Json.map(item);
            if(!"meals".equals(m.get("entity"))||!skip.contains(m.get("id")))rest.add(item);
        }
        return rest;
    }
    // Substitute only exact held rows with their last authenticated remote
    // counterparts. All other physical values still require normal proof.
    static Map<String,Object> mask(Map<String,Object> local,Map<String,Object> base,Map<String,Row> holds)throws Exception{
        require(marks(local,Collections.emptySet()).equals(marks(base,holds.keySet())));
        Map<String,Object> masked=new LinkedHashMap<>(local);
        List<Object> rows=new ArrayList<>((List<?>)local.get("meals"));
        for(Row item:holds.values()){
            int index=rows.indexOf(item.local);require(index>=0);
            Map<String,Object> remote=NativeMealDeletions.row(base,item.id);
            if(remote==null){
                // A new, previously dispatched insertion does not yet exist
                // in its original ancestor. This projection is never a delete:
                // overlay() still requires a real row or explicit new marker.
                require(NativeMealDeletions.marked(base,item.id)||
                    inDoubt(item.document)&&item.document.get("old")==null);
                rows.remove(index);
            }
            else{
                require(!NativeMealDeletions.marked(base,item.id)&&NativeMealDeletions.sameRow(remote,remote)&&
                    VerifiedBatch.same(NativeQuickMeal.extra(item.local),NativeQuickMeal.extra(remote)));
                rows.set(index,remote);
            }
        }
        masked.put("meals",rows);
        if(base.containsKey("_tombstones"))masked.put("_tombstones",base.get("_tombstones"));
        else masked.remove("_tombstones");
        return masked;
    }
    static Map<String,Object> overlay(Map<String,Object> complete,Map<String,Row> holds)throws Exception{
        if(holds.isEmpty())return complete;
        Map<String,Object> out=new LinkedHashMap<>(complete);
        List<Object> rows=new ArrayList<>((List<?>)complete.get("meals"));
        List<Row> ordered=new ArrayList<>(holds.values());ordered.sort(Comparator.comparingInt(h->h.index));
        boolean hidden=false;
        for(Row item:ordered){
            Map<String,Object> remote=NativeMealDeletions.row(complete,item.id);
            if(remote==null){
                require(NativeMealDeletions.marked(complete,item.id));
                rows.add(Math.min(rows.size(),item.index),item.local);hidden=true;
            }else{
                require(!NativeMealDeletions.marked(complete,item.id));
                int index=rows.indexOf(remote);require(index>=0);rows.set(index,item.local);
            }
        }
        out.put("meals",rows);
        if(hidden)out.put("_tombstones",marks(complete,holds.keySet()));
        return out;
    }
    static Plan compute(File metadata,AndroidR1Foreground.Binding scope,long oldRevision,Map<String,Object> old,
                        Map<String,Object> physical,AndroidR1Transport.Ledger fresh,Instant started,Instant now,boolean nativeProof)throws Exception{
        require(fresh.readForOwner(scope.owner)&&fresh.data()!=null&&fresh.revision>=oldRevision);
        Map<String,Row> blocked=holds(metadata,scope,physical);
        requireFloor(blocked,fresh.revision);
        Map<String,Object> local=mask(physical,old,blocked),complete;
        int added=0;
        boolean retain=nativeProof&&NativeSaveEvidence.retainTemplates(old,local,fresh.data());
        if(NativeSaveEvidence.aligned(local,old,retain)){
            if(VerifiedBatch.same(old,fresh.data()))complete=local;
            else{
                ForegroundMealPlan.Plan plan=ForegroundMealPlan.computeAt(scope,scope,oldRevision,old,local,fresh.revision,fresh.data(),false,true,started,now);
                complete=plan.candidate;added=plan.added;
            }
        }else{
            ForegroundMealPlan.Plan plan=NativeQuickMeal.catchup(scope,oldRevision,old,local,fresh.revision,fresh.data(),started,now,nativeProof);
            require(plan!=null);complete=plan.candidate;added=plan.added;
        }
        require(complete!=null&&NativeSaveEvidence.aligned(complete,fresh.data(),retain)&&
            (!retain||VerifiedBatch.same(local.get("customFoods"),complete.get("customFoods"))));
        Map<String,Object> visible=overlay(complete,blocked);
        require(NativeSaveEvidence.aligned(mask(visible,fresh.data(),blocked),fresh.data(),retain));
        return new Plan(visible,complete,added);
    }
    // No write. Verify the live account twice: at preview, then once more
    // after the user chooses this exact cloud version from native UI.
    static AndroidR1Transport.Ledger get(NativeSessionAuthority auth,AndroidR1Transport wire,
            NativeSessionAuthority.Lease lease,BooleanSupplier live)throws Exception{
        return auth.read(lease,s->{
            try{
                if(!live.getAsBoolean())throw new NativeSessionAuthority.Failure(NativeSessionAuthority.Kind.STALE);
                AndroidR1Transport.Verified v=wire.verify(AndroidR1Transport.fromBoundSession(s.owner,s.token,s.expires),lease.owner);
                if(!live.getAsBoolean())throw new NativeSessionAuthority.Failure(NativeSessionAuthority.Kind.STALE);
                AndroidR1Transport.Ledger fresh=wire.get(v,v.revision);
                if(!fresh.readForOwner(lease.owner)||fresh.revision!=v.revision||!live.getAsBoolean())
                    throw new NativeSessionAuthority.Failure(NativeSessionAuthority.Kind.STALE);
                return fresh;
            }catch(AndroidR1Transport.Failure bad){throw AndroidR1Wiring.fault(bad);}
        });
    }
}
