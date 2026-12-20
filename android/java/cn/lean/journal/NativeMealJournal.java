package cn.lean.journal;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import org.json.JSONArray;
import org.json.JSONObject;

/** Narrow, private pending edit. Not a general upload queue and not exported to WebView. */
final class NativeMealJournal implements NativeRecordGate.Journal {
    private static final int MAX_INTENT=16*1024;
    private final Journal journal;
    private final JournalFirstPullStore ownerState;
    private final File intent;
    private final SessionSignOutFence.DirectorySync durable;
    private final File scopeEpoch;
    private final boolean rowScopedAfterCommit;
    private final Set<String> localFoodCatalogue;
    final FavoriteVisibilityFile hiddenFavorites;
    java.util.function.Consumer<String> favoriteConfirmed=op->{};
    NativeMealJournal(Journal j,File noBackup,SessionSignOutFence.DirectorySync durable){
        this(j,noBackup,durable,false);
    }
    NativeMealJournal(Journal j,File noBackup,SessionSignOutFence.DirectorySync durable,boolean overflow){
        this(j,noBackup,durable,overflow,null);
    }
    NativeMealJournal(Journal j,File noBackup,SessionSignOutFence.DirectorySync durable,boolean overflow,Set<String> builtin){
        journal=j;ownerState=new JournalFirstPullStore(j,noBackup);rowScopedAfterCommit=overflow;
        localFoodCatalogue=builtin==null?null:Collections.unmodifiableSet(new HashSet<>(builtin));
        intent=new File(noBackup,overflow?"lean-explicit-meal-overflow-v1.json":"lean-explicit-meal-v1.json");
        scopeEpoch=new File(noBackup,"lean-meal-restore-epoch-v1");
        this.durable=durable;
        hiddenFavorites=new FavoriteVisibilityFile(j,noBackup,durable);
    }
    NativeMealJournal(Journal j,File noBackup,SessionSignOutFence.DirectorySync sync,File quickFile){
        this(j,noBackup,sync,quickFile,null);
    }
    NativeMealJournal(Journal j,File noBackup,SessionSignOutFence.DirectorySync sync,File quickFile,Set<String> catalogue){
        journal=j;ownerState=new JournalFirstPullStore(j,noBackup);rowScopedAfterCommit=true;
        localFoodCatalogue=catalogue;intent=quickFile;durable=sync;
        scopeEpoch=new File(noBackup,"lean-meal-restore-epoch-v1");
        hiddenFavorites=new FavoriteVisibilityFile(j,noBackup,sync);
    }
    String restoreEpoch(){
        synchronized(journal){
            try{
                java.nio.file.attribute.BasicFileAttributes a=SessionSignOutFence.attributes(scopeEpoch.toPath());
                if(a==null)return "before-first-restore";
                if(!a.isRegularFile())return null;
                String epoch=Journal.text(Journal.read(new FileInputStream(scopeEpoch),64));
                return epoch.equals(UUID.fromString(epoch).toString())?epoch:null;
            }catch(Exception invalid){return null;}
        }
    }
    void advanceRestoreEpoch()throws Exception{
        synchronized(journal){
            Journal.put(scopeEpoch,UUID.randomUUID().toString().getBytes(StandardCharsets.US_ASCII));
            durable.sync(scopeEpoch.getParentFile().toPath());
        }
    }
    static final class LocalSave {
        final String code,id;boolean templateNeedsReview;
        String newFavoriteOperation; // native-only, for the matching confirmed append
        LocalSave(String code,String id){this.code=code;this.id=id;}
        LocalSave templateReview(boolean needed){this.templateNeedsReview=needed;return this;}
    }
    /** Called after a trusted native confirmation; no default JS operation calls this. */
    LocalSave confirm(String owner,String editId,Map<String,Object> typed)throws Exception{return confirm(owner,editId,typed,true);}
    LocalSave saveLocalOnly(String owner,String editId,Map<String,Object> typed)throws Exception{return confirm(owner,editId,typed,false);}
    private LocalSave confirm(String owner,String editId,Map<String,Object> typed,boolean authorizesQueue)throws Exception{
        return confirm(owner,editId,typed,authorizesQueue,null);
    }
    LocalSave storeManual(String owner,String editId,Map<String,Object> typed,String queueId)throws Exception{
        if(!NativeMealDeletions.validId(queueId)||editId!=null&&!editId.equals(queueId))return new LocalSave("stale",null);
        return confirm(owner,editId,typed,true,queueId);
    }
    /**
     * Adopt a row that already exists in the local journal but was never
     * queued (search/favorite add on an older build, or a merge into such a
     * row). The ticket's old image is explicit: null means new to the cloud,
     * otherwise it is the confirmed-head row the gate must CAS against.
     * The local row itself is rewritten with the same projected values, so
     * the prepared/committed evidence chain is identical to a manual save.
     */
    LocalSave storeAdopted(String owner,String id,Map<String,Object> typed,
                           Map<String,Object> oldImage,boolean emptyBinding)throws Exception{
        if(!NativeMealDeletions.validId(id))return new LocalSave("stale",null);
        return confirm(owner,id,typed,true,id,oldImage,true,emptyBinding);
    }
    private LocalSave confirm(String owner,String editId,Map<String,Object> typed,boolean authorizesQueue,String queueId)throws Exception{
        return confirm(owner,editId,typed,authorizesQueue,queueId,null,false,false);
    }
    private LocalSave confirm(String owner,String editId,Map<String,Object> typed,boolean authorizesQueue,String queueId,
                              Map<String,Object> adoptOld,boolean adopt,boolean emptyBinding)throws Exception{
        synchronized(journal){
            Map<String,Object> prior=null;
            if(authorizesQueue&&SessionSignOutFence.attributes(intent.toPath())!=null){
                if(queueId==null)return new LocalSave(pendingState(),null);
                if(editId==null||!canChainShortcut(owner,editId,true))return new LocalSave("quickReview",null);
                prior=pending();
            }
            RebuiltSync.LocalView before=ownerState.inspect();
            if(owner==null||!owner.equals(before.boundOwner)||!journal.readyForExplicitMeal())
                return new LocalSave("localReview",null);
            final String id=queueId!=null?queueId:editId==null?UUID.randomUUID().toString():editId;
            Map<String,Object> target=new LinkedHashMap<>(typed);
            if(target.containsKey("id")||target.containsKey("photo"))return new LocalSave("notSupported",null);
            target.put("id",id);
            JSONObject local;
            if(before.empty){
                if(editId!=null)return new LocalSave("notSupported",null);
                local=new JSONObject();
                local.put("version",3);
                for(String k:Arrays.asList("meals","exercises","weights","customFoods"))local.put(k,new JSONArray());
            }else{
                if(!journal.data.isFile())return new LocalSave("localReview",null);
                local=Journal.check(new JSONObject(Journal.text(Journal.read(journal.data))));
                if(local.getInt("version")!=3)return new LocalSave("notSupported",null);
            }
            JSONArray meals=local.getJSONArray("meals");
            int match=-1;
            JSONObject replaced=null;
            Map<String,Object> old=null;
            for(int i=0;i<meals.length();i++){
                JSONObject item=meals.getJSONObject(i);
                String previousId=item.optString("id","");
                if(previousId.equalsIgnoreCase(id)){
                    if(match>=0||!previousId.equals(id)||editId==null)return new LocalSave("localReview",null);
                    match=i;replaced=item;
                }
            }
            if(editId!=null&&match<0)return new LocalSave("notSupported",null);
            // Fixture accepts only a real complete manual row. Existing extra
            // fields (including photo) stay in the local raw row, not the ticket.
            if(replaced!=null){
                old=R1Json.object(replaced.toString().getBytes(StandardCharsets.UTF_8));
                if(!target.keySet().containsAll(fieldsPresent(old)))return new LocalSave("notSupported",null);
            }
            NativeRecordGate.Edit proposed=new NativeRecordGate.Edit(owner,id,0L,old,target,false,false);
            if(!NativeRecordGate.valid(proposed)||!target.containsKey("kcal")||
                ((Number)target.get("kcal")).doubleValue()<0||
                ((String)target.get("name")).length()>240)return new LocalSave("notSupported",null);
            if(replaced==null){replaced=new JSONObject();meals.put(replaced);}
            JSONObject update=new JSONObject(new String(R1Json.bytes(target,MAX_INTENT),StandardCharsets.UTF_8));
            java.util.Iterator<String> keys=update.keys();
            while(keys.hasNext()){String k=keys.next();replaced.put(k,update.get(k));}
            boolean templateNeedsReview=false;
            if(localFoodCatalogue!=null&&editId==null){
                try{
                    // Use a throwaway copy of the *same* pending local
                    // document. Known helper failure still allows the valid
                    // meal to be saved without inventing a completed template.
                    JSONObject staged=new JSONObject(local.toString());
                    if(!staged.has("customFoods"))staged.put("customFoods",new JSONArray());
                    Map<String,Object> normalized=new LinkedHashMap<>(target);
                    for(String k:Arrays.asList("carbs","fat","protein"))if(!normalized.containsKey(k))normalized.put(k,0L);
                    LocalManualFoodTemplate.apply(staged,localFoodCatalogue,normalized,true,()->UUID.randomUUID().toString());
                    local=staged;
                }catch(Exception badTemplate){templateNeedsReview=true;}
            }
            if(!authorizesQueue){
                journal.save(local);
                return new LocalSave("localSavedUnqueued",id).templateReview(templateNeedsReview);
            }
            final String epoch=restoreEpoch();
            if(epoch==null)return new LocalSave("localReview",null);
            final byte[] priorPhysical=before.empty?null:Journal.read(journal.data);
            final byte[] planned=local.toString().getBytes(StandardCharsets.UTF_8);
            if(adopt&&prior!=null)return new LocalSave("quickReview",null);
            Map<String,Object> entry=new LinkedHashMap<>();
            entry.put("op",UUID.randomUUID().toString());entry.put("owner",owner);entry.put("id",id);entry.put("restoreEpoch",epoch);
            entry.put("stamp",digest(planned));entry.put("empty",before.empty||adopt&&emptyBinding);entry.put("attempted",false);
            entry.put("phase","prepared");
            entry.put("old",adopt?(adoptOld==null?null:project(adoptOld)):old==null?null:project(old));
            entry.put("saved",target);
            if(queueId!=null){
                if(!NativeRecordGate.strictMarks(R1Json.object(planned),"meals",id))return new LocalSave("stale",null);
                entry.put("shortcut","meal-v1");entry.put("manualSave",true);
                if(editId==null&&priorPhysical!=null&&NativeSaveEvidence.fromConfirmedEmpty(scopeEpoch.getParentFile(),
                    new AndroidR1Foreground.Binding(owner,epoch),priorPhysical))entry.put("empty",true);
                if(old!=null)entry.put("extras",NativeQuickMeal.opaqueDigest(old));
                if(priorPhysical!=null)entry.put("prior",digest(priorPhysical));
                else entry.put("vacantBefore",true);
                if(prior!=null){
                    entry.put("old",prior.get("old"));entry.put("empty",prior.get("empty"));
                    entry.put("fallback",prior);
                }
            }
            try{write(entry);}
            catch(Exception failure){return new LocalSave("notSavedPendingReview",id);}
            journal.save(local);
            final byte[] persisted=Journal.read(journal.data);
            final Object saved=R1Json.object(persisted).get("meals");
            int row=match<0?meals.length()-1:match;
            if(!Arrays.equals(planned,persisted)||!(saved instanceof List)||
                !( ((List<?>)saved).get(row) instanceof Map))return new LocalSave("localPendingReview",id).templateReview(templateNeedsReview);
            // Derive the upload row from actual persisted local bytes, not the proposal.
            Map<String,Object> persistedRow=project(R1Json.map(((List<?>)saved).get(row)));
            if(!target.keySet().equals(persistedRow.keySet())||!id.equals(persistedRow.get("id")))
                return new LocalSave("localPendingReview",id).templateReview(templateNeedsReview);
            NativeSaveEvidence.remember(scopeEpoch.getParentFile(),owner,priorPhysical,persisted,durable);
            entry.remove("fallback");entry.remove("prior");entry.remove("vacantBefore");
            entry.put("phase","committed");entry.put("saved",persistedRow);
            entry.put("nativeMealRow",digest(R1Json.bytes(((List<?>)saved).get(row),Journal.MAX_DOC)));
            try{
                durable.sync(journal.home.toPath());
                write(entry);
                return new LocalSave("localPending",id).templateReview(templateNeedsReview);
            }catch(Exception failure){
                // Keep the prepared evidence. Future reads must prove the
                // exact durable journal target (owner, UUID, content hash).
                return new LocalSave("localPendingReview",id).templateReview(templateNeedsReview);
            }
        }
    }
    /**
     * A narrow typed record uses the same durable slots, transaction and receipt rules as a meal.
     * It may carry a locally remembered exercise template in that same disk transaction; only
     * the verified business row can reach the existing PUT lane.
     */
    LocalSave confirmTyped(String owner,String table,byte[] before,String id,Map<String,Object> business,
                           Map<String,Object> template,boolean queueAllowed)throws Exception{
        return confirmTyped(owner,table,before,id,business,template,queueAllowed,false);
    }
    boolean vacantExerciseProof(String owner)throws Exception{
        synchronized(journal){
            String epoch=restoreEpoch();
            if(!OwnerCloudArea.validOwner(owner)||epoch==null||!journal.firstPullEmpty()||
                !owner.equals(ownerState.inspect().boundOwner))return false;
            Path marker=scopeEpoch.getParentFile().toPath().resolve("lean-confirmed-empty-cloud-v2.json");
            if(!Files.isRegularFile(marker,LinkOption.NOFOLLOW_LINKS))return false;
            Map<String,Object> proof=R1Json.object(Journal.read(Files.newInputStream(marker,LinkOption.NOFOLLOW_LINKS),256));
            return proof.size()==3&&owner.equals(proof.get("owner"))&&Long.valueOf(0).equals(proof.get("revision"))&&
                epoch.equals(proof.get("restoreEpoch"));
        }
    }
    static Map<String,Object> vacantExerciseDocument(){
        Map<String,Object> d=new LinkedHashMap<>();
        d.put("version",3L);
        for(String table:Arrays.asList("meals","exercises","weights","customFoods"))d.put(table,Collections.emptyList());
        return d;
    }
    LocalSave confirmExercise(String owner,byte[] before,String id,Map<String,Object> business,
                              Map<String,Object> template)throws Exception{
        return confirmScopedRecord(owner,"exercises",before,id,business,template);
    }
    LocalSave confirmScopedRecord(String owner,String table,byte[] before,String id,Map<String,Object> business,Map<String,Object> template)throws Exception{
        return confirmTyped(owner,table,before,id,business,template,true,true);
    }
    /**
     * Adopt a non-meal row that already exists locally but was never queued
     * (legacy form saved through generic saveData, photo included: the
     * photo stays local, only the business projection is ticketed). The
     * old image is explicit: null means new to the cloud, otherwise it is
     * the confirmed-head row the gate must CAS against. The journal bytes
     * do not change; the committed ticket is the only new state, and it
     * must prove itself against the current journal before returning.
     */
    LocalSave adoptScopedRecord(String owner,String table,String id,Map<String,Object> oldImage,
                                boolean emptyBinding)throws Exception{
        synchronized(journal){
            if(!Arrays.asList("exercises","weights","customFoods").contains(table)||
               !NativeMealDeletions.validId(id)||!owner.equals(ownerState.inspect().boundOwner)||
               !journal.readyForExplicitMeal()||!journal.data.isFile()||
               SessionSignOutFence.attributes(intent.toPath())!=null)
                return new LocalSave("localReview",null);
            String epoch=restoreEpoch();
            if(epoch==null)return new LocalSave("localReview",null);
            byte[] current=Journal.read(journal.data);
            Map<String,Object> doc=R1Json.object(current);
            if(!Long.valueOf(3).equals(doc.get("version"))||!(doc.get(table) instanceof List)||
               !NativeRecordGate.strictMarks(doc,table,id))
                return new LocalSave("localReview",null);
            Map<String,Object> row=NativeRecordGate.rawRow(doc,table,id);
            if(row==null||!id.equals(row.get("id")))return new LocalSave("localReview",null);
            Map<String,Object> saved=SevenRecordProjection.businessRow(table,row);
            Map<String,Object> old=oldImage==null?null:SevenRecordProjection.businessRow(table,oldImage);
            if(old!=null&&!id.equals(old.get("id")))return new LocalSave("localReview",null);
            if(old!=null&&NativeRecordGate.sameProjected(old,saved))
                return new LocalSave("noLocalChange",null);
            // Validate shape and natural-key collisions exactly as a
            // native save would: replay old -> saved on a copy whose row
            // is the old image (or absent for a new row).
            Map<String,Object> replay=new LinkedHashMap<>(doc);
            List<Object> rows=new ArrayList<>();
            for(Object item:(List<?>)doc.get(table)){
                Map<String,Object> other=R1Json.map(item);
                if(id.equals(other.get("id"))){if(old!=null)rows.add(new LinkedHashMap<>(old));}
                else rows.add(item);
            }
            replay.put(table,rows);
            if(NativeRecordGate.candidate(replay,
                    new NativeRecordGate.Edit(owner,table,id,0,old,saved,false,false))==null)
                return new LocalSave("localReview",null);
            Map<String,Object> ticket=new LinkedHashMap<>();
            ticket.put("op",UUID.randomUUID().toString());ticket.put("owner",owner);
            ticket.put("table",table);ticket.put("id",id);ticket.put("restoreEpoch",epoch);
            ticket.put("stamp",digest(current));ticket.put("priorStamp",digest(current));
            ticket.put("empty",emptyBinding);ticket.put("attempted",false);
            ticket.put("phase","committed");ticket.put("queueKind","exercise-v1");
            ticket.put("recordScope","row-v1");ticket.put("old",old);ticket.put("saved",saved);
            write(ticket);
            if(!"previousEditPending".equals(pendingState())){
                deleteConfirmed();
                return new LocalSave("localReview",null);
            }
            return new LocalSave("localPending",id);
        }
    }
    private LocalSave confirmTyped(String owner,String table,byte[] before,String id,Map<String,Object> business,
                                   Map<String,Object> template,boolean queueAllowed,boolean freshExercise)throws Exception{
        synchronized(journal){
            RebuiltSync.LocalView identity=ownerState.inspect();
            boolean vacant=freshExercise&&"exercises".equals(table)&&before==null&&vacantExerciseProof(owner);
            if(!NativeRecordGate.typed(table)||!owner.equals(identity.boundOwner)||!journal.readyForExplicitMeal()||
               !vacant&&(!journal.data.isFile()||!Arrays.equals(before,Journal.read(journal.data))))
                return new LocalSave("localReview",null);
            Map<String,Object> raw=vacant?vacantExerciseDocument():R1Json.object(before);
            Object history=raw.get(table);
            if(!(history instanceof List)&&!(SevenRecordProjection.optionalAddTable(table)&&!raw.containsKey(table)))return new LocalSave("localReview",null);
            Map<String,Object> original=null;
            for(Object item:history instanceof List?(List<?>)history:Collections.emptyList()){
                if(!(item instanceof Map))return new LocalSave("localReview",null);
                Map<String,Object> physical=R1Json.map(item);
                if(id.equalsIgnoreCase(String.valueOf(physical.get("id")))){
                    if(original!=null||!id.equals(physical.get("id")))return new LocalSave("localReview",null);
                    original=SevenRecordProjection.businessRow(table,physical);
                }
            }
            Map<String,Object> target=new LinkedHashMap<>(business);
            if(target.containsKey("id"))return new LocalSave("localReview",null);
            target.put("id",id);
            Map<String,Object> narrowed=NativeRecordGate.candidate(raw,new NativeRecordGate.Edit(owner,table,id,0,original,target,false,false));
            if(narrowed==null)return new LocalSave("localReview",null);
            if(narrowed==raw)return new LocalSave("noLocalChange",null);
            Map<String,Object> next=narrowed;
            boolean templateNeedsReview=false;
            if(template!=null&&"exercises".equals(table)&&original==null){
                next=NativeExerciseTemplate.remember(narrowed,template);
                if(next==null){next=narrowed;templateNeedsReview=true;}
            }
            Map<String,Object> previous=freshExercise?pending():null;
            if(previous!=null&&(!current(previous)||!"exercise-v1".equals(previous.get("queueKind"))||
               !owner.equals(previous.get("owner"))||!table.equals(table(previous))||!id.equals(previous.get("id"))||
               !Boolean.FALSE.equals(previous.get("attempted"))||Boolean.TRUE.equals(previous.get("rejected"))))
                return new LocalSave("localReview",null);
            boolean canStage=queueAllowed&&(previous!=null||SessionSignOutFence.attributes(intent.toPath())==null);
            String epoch=restoreEpoch();
            byte[] planned=R1Json.bytes(next,Journal.MAX_DOC);
            Map<String,Object> ticket=null;
            boolean sidecarFault=false;
            if(canStage&&epoch!=null){
                ticket=new LinkedHashMap<>();
                ticket.put("op",UUID.randomUUID().toString());ticket.put("owner",owner);ticket.put("table",table);
                ticket.put("id",id);ticket.put("restoreEpoch",epoch);ticket.put("stamp",digest(planned));
                ticket.put("empty",vacant);ticket.put("attempted",false);ticket.put("phase","prepared");
                ticket.put("old",original);ticket.put("saved",target);
                if(freshExercise){
                    ticket.put("queueKind","exercise-v1");
                    if(previous!=null){
                        // Coalesce only a never-dispatched edit, retaining the first cloud preimage.
                        ticket.put("old",previous.get("old"));ticket.put("fallback",previous);
                        ticket.put("empty",previous.get("empty"));
                    }
                    if(vacant)ticket.put("vacantBefore",true);else ticket.put("priorStamp",digest(before));
                }
                try{write(ticket);}
                catch(Exception failed){
                    if(freshExercise)return new LocalSave("localNeedsReview",null);
                    ticket=null;sidecarFault=true;
                }
            }
            if(freshExercise&&ticket==null)return new LocalSave("localNeedsReview",null);
            if(vacant)journal.installVerifiedFirstSnapshot(planned);
            else if(!journal.applyExplicitNativeRecord(before,planned))return new LocalSave("localReview",null);
            // A manual meal can be queued on either side of this native save.
            // Carry its proof forward only from an exact authenticated ancestor.
            NativeSaveEvidence.remember(scopeEpoch.getParentFile(),owner,before,planned,durable);
            if(ticket==null)return new LocalSave(sidecarFault?"localPendingReview":"localSavedUnqueued",id).templateReview(templateNeedsReview);
            try{
                byte[] physical=Journal.read(journal.data);
                if(!Arrays.equals(planned,physical))return new LocalSave("localPendingReview",id).templateReview(templateNeedsReview);
                Map<String,Object> disk=null;
                for(Object row:(List<?>)R1Json.object(physical).get(table))
                    if(row instanceof Map&&id.equals(((Map<?,?>)row).get("id")))
                        disk=SevenRecordProjection.businessRow(table,R1Json.map(row));
                if(disk==null||!NativeRecordGate.sameProjected(target,disk))return new LocalSave("localPendingReview",id).templateReview(templateNeedsReview);
                durable.sync(journal.home.toPath());
                ticket.remove("fallback");ticket.put("phase","committed");ticket.put("saved",disk);
                ticket.put("recordScope","row-v1");write(ticket);
                return new LocalSave("localPending",id).templateReview(templateNeedsReview);
            }catch(Exception failed){return new LocalSave("localPendingReview",id).templateReview(templateNeedsReview);}
        }
    }
    private static boolean favorite(Map<String,Object> p){return "favorite-add".equals(p.get("type"));}
    private static final Set<String> FAVORITE_INTENT=new HashSet<>(Arrays.asList(
        "type","op","owner","restoreEpoch","stamp","empty","attempted","phase","favoriteKey","aliases","floor","rejected","recordScope"));
    @SuppressWarnings("unchecked")
    private static List<String> favoriteEvidence(Map<String,Object> p){
        if(!favorite(p)||!FAVORITE_INTENT.containsAll(p.keySet())||!(p.get("aliases") instanceof List)||
            p.containsKey("recordScope")&&!"row-v1".equals(p.get("recordScope"))||
            !(p.get("favoriteKey") instanceof String)||!(p.get("op") instanceof String)||!(p.get("owner") instanceof String)||
            !(p.get("restoreEpoch") instanceof String)||!(p.get("stamp") instanceof String)||!((String)p.get("stamp")).matches("[a-f0-9]{64}")||
            !Boolean.FALSE.equals(p.get("empty"))||!(p.get("attempted") instanceof Boolean)||
            !Arrays.asList("prepared","committed","restoreHold").contains(p.get("phase"))||
            p.containsKey("rejected")&&!Boolean.TRUE.equals(p.get("rejected"))||
            Boolean.TRUE.equals(p.get("attempted"))&&(!(p.get("floor") instanceof Long)||(Long)p.get("floor")<1||(Long)p.get("floor")>RebuiltSync.SAFE_REV)||
            p.containsKey("rejected")&&!Boolean.TRUE.equals(p.get("attempted"))||
            !FavoriteStringTicket.validEvidence((String)p.get("favoriteKey"),(List<?>)p.get("aliases")))return null;
        try{
            if(!UUID.fromString((String)p.get("op")).toString().equals(p.get("op")))return null;
        }catch(RuntimeException bad){return null;}
        return (List<String>)p.get("aliases");
    }
    String cancelFavoriteTicket(String owner,String key)throws Exception{
        synchronized(journal){
            Map<String,Object> p=pending();
            if(p==null||favoriteEvidence(p)==null||!scopeMatches(p)||!owner.equals(p.get("owner"))||
                !key.equals(p.get("favoriteKey")))return "unrelated";
            if(Boolean.TRUE.equals(p.get("attempted"))&&!Boolean.TRUE.equals(p.get("rejected")))return "awaitingReadback";
            deleteConfirmed();return "revoked";
        }
    }
    LocalSave confirmFavorite(String owner,FavoriteStringTicket.Ticket proof,FavoriteStringTicket.Scope current,boolean queue)throws Exception{
        synchronized(journal){
            if(!owner.equals(current.owner)||!owner.equals(ownerState.inspect().boundOwner)||!current.restore.equals(restoreEpoch())||
                !journal.readyForExplicitMeal()||!journal.data.isFile())return new LocalSave("localReview",null);
            byte[] before=Journal.read(journal.data);
            Map<String,Object> raw=R1Json.object(before);
            String key=proof.naturalKey();
            Set<String> hidden=hiddenFavorites.read(owner);
            boolean readd=hidden.contains(key);
            FavoriteStringTicket.Proposal result=FavoriteStringTicket.consumeNativeStar(proof,current,raw);
            if(result.state==FavoriteStringTicket.State.ALREADY_PRESENT&&!readd)return new LocalSave("noLocalChange",null);
            if(result.state!=FavoriteStringTicket.State.APPLIED_CANDIDATE&&
                result.state!=FavoriteStringTicket.State.ALREADY_PRESENT)return new LocalSave("localReview",null);
            byte[] next=result.document==null?before:R1Json.bytes(result.document,Journal.MAX_DOC);
            boolean canStage=queue&&pending()==null;
            Map<String,Object> p=null;
            if(canStage){
                p=new LinkedHashMap<>();p.put("type","favorite-add");p.put("op",UUID.randomUUID().toString());
                p.put("owner",owner);p.put("restoreEpoch",current.restore);p.put("favoriteKey",key);p.put("aliases",FavoriteStringTicket.evidence(proof));
                p.put("stamp",digest(next));p.put("empty",false);p.put("attempted",false);p.put("phase","prepared");
                write(p);
            }
            if(result.document!=null&&!journal.applyExplicitNativeRecord(before,next))return new LocalSave("localReview",null);
            if(!Arrays.equals(next,Journal.read(journal.data)))return new LocalSave("localPendingReview",null);
            NativeSaveEvidence.remember(scopeEpoch.getParentFile(),owner,before,next,durable);
            if(p!=null){
                if(result.document!=null&&!FavoriteStringTicket.confirmLocalAppend(proof,current,raw,R1Json.object(Journal.read(journal.data))))
                    return new LocalSave("localPendingReview",null);
                durable.sync(journal.home.toPath());p.put("phase","committed");p.put("recordScope","row-v1");write(p);
            }
            if(readd){
                Set<String> updated=new HashSet<>(hidden);updated.remove(key);
                if(!hiddenFavorites.replaceIfMatching(owner,hidden,updated))return new LocalSave("localPendingReview",null);
            }
            LocalSave saved=new LocalSave(p==null?"localSavedUnqueued":"localPending",null);
            if(p!=null&&result.document!=null)saved.newFavoriteOperation=(String)p.get("op");
            return saved;
        }
    }
    private static String table(Map<String,Object> pending){
        if(pending.containsKey("type"))return favoriteEvidence(pending)==null?null:"favorites";
        if(!pending.containsKey("table"))return "meals"; // older tickets use the same slot and spelling
        Object value=pending.get("table");
        return value instanceof String&&NativeRecordGate.typed((String)value)?(String)value:null;
    }
    private static Map<String,Object> forTable(String table,Map<String,Object> row){
        return "meals".equals(table)?project(row):SevenRecordProjection.businessRow(table,row);
    }
    private static Set<String> fieldsPresent(Map<String,Object> row){
        Set<String> all=new LinkedHashSet<>(row.keySet());all.retainAll(FIELDS);return all;
    }
    private static final Set<String> FIELDS=new HashSet<>(Arrays.asList("id","date","meal","name","grams","kcal","carbs","fat","protein","servings","unit","ts"));
    private static Map<String,Object> project(Map<String,Object> row){
        Map<String,Object> out=new LinkedHashMap<>(row);out.keySet().retainAll(FIELDS);return out;
    }
    private static String digest(byte[] data)throws Exception{
        StringBuilder buf=new StringBuilder(64);
        for(byte b:MessageDigest.getInstance("SHA-256").digest(data))buf.append(String.format(Locale.ROOT,"%02x",b&255));
        return buf.toString();
    }
    private static boolean shortcut(Map<String,Object> p){return p!=null&&"meal-v1".equals(p.get("shortcut"));}
    // Generic saves commit the ledger before the sweep. If a second save
    // changed an unsent row, replace just its postimage atomically. Keep
    // the first preimage and never change a request already sent or held.
    boolean refreshUnsent(String owner,String entity,String id,Map<String,Object> row)throws Exception{
        synchronized(journal){
            Map<String,Object> p=pending();
            boolean meal="meals".equals(entity);
            if(!rowScopedAfterCommit||p==null||!scopeMatches(p)||!owner.equals(p.get("owner"))||
               !entity.equals(table(p))||!id.equals(p.get("id"))||!"committed".equals(p.get("phase"))||
               !Boolean.FALSE.equals(p.get("attempted"))||p.containsKey("mutation")||
               p.containsKey("rejected")||p.containsKey("quickReview")||p.containsKey("approvedAfter")||
               !(meal?shortcut(p):"exercise-v1".equals(p.get("queueKind"))))return false;
            Map<String,Object> saved=forTable(entity,row);
            if(NativeRecordGate.sameProjected(saved,R1Json.map(p.get("saved")))&&
               (!meal||!manualProofRequired(owner)))return false;
            if(meal&&(!saved.containsKey("kcal")||
               !NativeRecordGate.valid(new NativeRecordGate.Edit(owner,id,0,null,saved,false,false))))return false;
            byte[] bytes=Journal.read(journal.data);
            if(!NativeRecordGate.strictMarks(R1Json.object(bytes),entity,id))return false;
            Map<String,Object> updated=new LinkedHashMap<>(p);
            updated.put("saved",saved);updated.put("stamp",digest(bytes));
            updated.put("op",UUID.randomUUID().toString());
            if(meal){
                updated.put("manualSave",true);
                updated.put("nativeMealRow",digest(R1Json.bytes(row,Journal.MAX_DOC)));
                updated.put("extras",NativeQuickMeal.opaqueDigest(row));
            }
            if(!sameTarget(updated))return false;
            write(updated);return true;
        }
    }
    boolean retireMarkedRecord(String owner,String epoch,String entity,String id)throws Exception{
        synchronized(journal){
            Map<String,Object> p=pending();
            if(p==null||!"exercise-v1".equals(p.get("queueKind"))||!"committed".equals(p.get("phase"))||
               !owner.equals(p.get("owner"))||!epoch.equals(p.get("restoreEpoch"))||!scopeMatches(p)||
               !owner.equals(ownerState.inspect().boundOwner)||!entity.equals(table(p))||!id.equals(p.get("id")))return false;
            Map<String,Object> local=R1Json.object(Journal.read(journal.data));
            if(!NativeExerciseOutbox.marked(local,entity,id)||NativeRecordGate.rawRow(local,entity,id)!=null)return false;
            deleteConfirmed();return true;
        }
    }
    private Map<String,Object> pending()throws Exception{
        Map<String,Object> p=rawPending();
        if(p!=null&&"exercise-v1".equals(p.get("queueKind"))&&"prepared".equals(p.get("phase"))&&
            scopeMatches(p)&&Arrays.asList("exercises","weights","customFoods").contains(table(p))&&p.get("owner") instanceof String&&
            p.get("owner").equals(ownerState.inspect().boundOwner)){
            if(!journal.data.isFile()){
                if(Boolean.TRUE.equals(p.get("vacantBefore"))&&vacantExerciseProof((String)p.get("owner"))){
                    deleteConfirmed();return null;
                }
                return p;
            }
            String actual=digest(Journal.read(journal.data));
            if(actual.equals(p.get("priorStamp"))){
                if(p.get("fallback") instanceof Map){
                    Map<String,Object> prior=R1Json.map(p.get("fallback"));write(prior);return prior;
                }
                deleteConfirmed();return null;
            }
            if(actual.equals(p.get("stamp"))){
                Map<String,Object> finished=new LinkedHashMap<>(p);
                finished.remove("fallback");finished.put("phase","committed");finished.put("recordScope","row-v1");
                if(sameTarget(finished)){durable.sync(journal.home.toPath());write(finished);return finished;}
            }
            return p;
        }
        if(!shortcut(p)||!"prepared".equals(p.get("phase"))||!scopeMatches(p))return p;
        if(!journal.data.isFile()){
            if(Boolean.TRUE.equals(p.get("vacantBefore"))&&Boolean.TRUE.equals(p.get("manualSave"))&&
               !p.containsKey("fallback")&&journal.firstPullEmpty()&&p.get("owner").equals(ownerState.inspect().boundOwner)){
                deleteConfirmed();return null;
            }
            return p;
        }
        String stamp=digest(Journal.read(journal.data));
        if(stamp.equals(p.get("stamp"))&&sameTarget(p)){
            Map<String,Object> next=new LinkedHashMap<>(p);next.put("phase","committed");
            if(Boolean.TRUE.equals(p.get("manualSave"))){
                Map<String,Object> row=NativeMealDeletions.row(R1Json.object(Journal.read(journal.data)),(String)p.get("id"));
                if(row==null)return p;
                // The prepared ticket already proves the exact full postimage.
                // Preserve a row-only proof on restart without requiring a separate anchor write.
                next.put("nativeMealRow",digest(R1Json.bytes(row,Journal.MAX_DOC)));
            }
            next.remove("fallback");next.remove("prior");durable.sync(journal.home.toPath());write(next);return next;
        }
        if(stamp.equals(p.get("prior"))&&p.get("owner").equals(ownerState.inspect().boundOwner)){
            if(p.get("fallback") instanceof Map){
                Map<String,Object> prior=R1Json.map(p.get("fallback"));
                if(shortcut(prior)&&p.get("owner").equals(prior.get("owner"))&&p.get("id").equals(prior.get("id"))&&
                    "committed".equals(prior.get("phase"))&&scopeMatches(prior)&&sameTarget(prior)){
                    write(prior);return prior;
                }
            }else if(!p.containsKey("fallback")){deleteConfirmed();return null;}
        }
        return p;
    }
    private Map<String,Object> rawPending()throws Exception{
        java.nio.file.attribute.BasicFileAttributes attributes=SessionSignOutFence.attributes(intent.toPath());
        if(attributes==null)return null;
        if(!attributes.isRegularFile())throw new IOException("本机待同步凭据需核对");
        return R1Json.object(Journal.read(new FileInputStream(intent),MAX_INTENT));
    }
    private boolean current(Map<String,Object> p)throws Exception{
        return p!=null&&scopeMatches(p)&&("prepared".equals(p.get("phase"))||"committed".equals(p.get("phase")))&&sameTarget(p);
    }
    private boolean scopeMatches(Map<String,Object> p){
        String now=restoreEpoch();
        return now!=null&&now.equals(p.get("restoreEpoch"));
    }
    // Only verified non-meal commits may coexist with an independent meal.
    // Do not reinterpret legacy primary stamps or prepared / restored tickets.
    private boolean independentRecord(Map<String,Object> p){
        String t=table(p);
        return "committed".equals(p.get("phase"))&&t!=null&&!"meals".equals(t)&&
            !shortcut(p)&&(rowScopedAfterCommit||"row-v1".equals(p.get("recordScope")));
    }
    String companionForMeal(String owner)throws Exception{
        synchronized(journal){
            Map<String,Object> p=pending();
            if(p==null)return "empty";
            return owner.equals(p.get("owner"))&&independentRecord(p)&&current(p)?table(p):null;
        }
    }
    private boolean sameTarget(Map<String,Object> p)throws Exception{
        if(p==null||!journal.readyForExplicitMeal()||!journal.data.isFile()||!(p.get("owner") instanceof String))return false;
        if(!p.get("owner").equals(ownerState.inspect().boundOwner))return false;
        final byte[] bytes=Journal.read(journal.data);
        // Both slots still prove owner, restore epoch, unique target, deletion
        // markers and the full business projection below on every read.
        if(!independentRecord(p)&&!(rowScopedAfterCommit&&"committed".equals(p.get("phase")))&&!digest(bytes).equals(p.get("stamp"))){
            if(!"committed".equals(p.get("phase"))||p.containsKey("table")||p.containsKey("type")||
               shortcut(p)||favorite(p)||!(p.get("nativeMealRow") instanceof String)||
               Boolean.TRUE.equals(p.get("rejected")))return false;
            String owner=(String)p.get("owner"),id=(String)p.get("id");
            Map<String,Object> data=R1Json.object(bytes),row=NativeMealDeletions.row(data,id);
            if(row==null||!NativeRecordGate.strictMarks(data,"meals",id)||
               !digest(R1Json.bytes(row,Journal.MAX_DOC)).equals(p.get("nativeMealRow"))||
               !NativeSaveEvidence.matches(scopeEpoch.getParentFile(),
                   new AndroidR1Foreground.Binding(owner,restoreEpoch()),bytes))return false;
        }
        String scope=table(p);
        if(scope==null||NativeRecordGate.typed(scope)&&!"committed".equals(p.get("phase")))return false;
        Map<String,Object> raw=R1Json.object(bytes);
        if(favorite(p))
            return "committed".equals(p.get("phase"))&&!hiddenFavorites.read((String)p.get("owner")).contains(p.get("favoriteKey"))&&
                FavoriteStringTicket.projectDurable(raw,(String)p.get("favoriteKey"),favoriteEvidence(p)).state==FavoriteStringTicket.State.ALREADY_PRESENT;
        Object rows=raw.get(scope);
        if(!(rows instanceof List)||NativeRecordGate.typed(scope)&&!NativeRecordGate.strictMarks(raw,scope,(String)p.get("id")))return false;
        List<?> meals=(List<?>)rows;
        Map<String,Object> expected=R1Json.map(p.get("saved"));
        int matches=0;
        int dayMatches=0;
        for(Object object:meals){
            Map<String,Object> row=R1Json.map(object);
            if("weights".equals(scope)&&Objects.equals(row.get("date"),expected.get("date")))dayMatches++;
            Object identity=row.get("id");
            if(identity instanceof String&&((String)p.get("id")).equalsIgnoreCase((String)identity)){
                if(!p.get("id").equals(identity)||!NativeRecordGate.sameProjected(forTable(scope,row),expected))return false;
                matches++;
            }
        }
        if("weights".equals(scope)&&dayMatches!=1)return false;
        return matches==1;
    }
    boolean recoverApproved(String owner,String id)throws Exception{
        synchronized(journal){
            Map<String,Object> p=pending();
            if(owner==null||!shortcut(p)||!Boolean.TRUE.equals(p.get("quickReview"))||
                !(Boolean.FALSE.equals(p.get("attempted"))||NativeQuickReview.inDoubt(p))||
                !id.equals(p.get("id"))||!"committed".equals(p.get("phase"))||!scopeMatches(p)||
                !owner.equals(p.get("owner"))||!owner.equals(ownerState.inspect().boundOwner)||
                !(p.get("approvedAfter") instanceof String)||!journal.readyForExplicitMeal()||
                !digest(Journal.read(journal.data)).equals(p.get("approvedAfter")))return false;
            if(p.containsKey("approvedBefore")&&!new ConfirmedForegroundBase(journal,scopeEpoch.getParentFile(),durable,
                (ignored,commit)->null).completeMealApproval(new AndroidR1Foreground.Binding(owner,restoreEpoch()),id,p))return false;
            deleteConfirmed();return true;
        }
    }
    String shortcutStatus(String owner,String id)throws Exception{
        synchronized(journal){
            Map<String,Object> p=pending();
            if(!shortcut(p)||!owner.equals(p.get("owner"))||!id.equalsIgnoreCase((String)p.get("id"))||
               !current(p)||!"committed".equals(p.get("phase"))||Boolean.TRUE.equals(p.get("rejected"))||
               Boolean.TRUE.equals(p.get("quickReview")))return "review";
            return Boolean.TRUE.equals(p.get("attempted"))?"unconfirmed":"pending";
        }
    }
    Map<String,Object> deletionTicket(String owner,String id)throws Exception{
        synchronized(journal){
            Map<String,Object> p=pending();
            String state=shortcutStatus(owner,id);
            if(!rowScopedAfterCommit||p==null||!id.equals(p.get("id"))||!"committed".equals(p.get("phase"))||
               !("pending".equals(state)||"unconfirmed".equals(state))||!(p.get("attempted") instanceof Boolean)||
               !(p.get("op") instanceof String)||!NativeMealDeletions.validId((String)p.get("op"))||
               !NativeSaveEvidence.matches(scopeEpoch.getParentFile(),
                    new AndroidR1Foreground.Binding(owner,restoreEpoch()),Journal.read(journal.data)))
                throw new IOException("请先核对这条饮食。");
            return p;
        }
    }
    boolean manualProofRequired(String owner)throws Exception{
        synchronized(journal){
            Map<String,Object> p=pending();
            if(p==null||!Boolean.TRUE.equals(p.get("manualSave"))||!Boolean.FALSE.equals(p.get("attempted"))||
                Boolean.TRUE.equals(p.get("quickReview")))return false;
            if(!owner.equals(p.get("owner"))||!scopeMatches(p)||!"committed".equals(p.get("phase"))||!current(p))return true;
            Map<String,Object> here=R1Json.object(Journal.read(journal.data));
            String id=(String)p.get("id");
            Map<String,Object> target=NativeMealDeletions.row(here,id);
            if(target!=null&&NativeRecordGate.strictMarks(here,"meals",id)&&
                digest(R1Json.bytes(target,Journal.MAX_DOC)).equals(p.get("nativeMealRow")))return false;
            return !NativeSaveEvidence.matches(scopeEpoch.getParentFile(),
                new AndroidR1Foreground.Binding(owner,restoreEpoch()),Journal.read(journal.data));
        }
    }
    boolean canChainShortcut(String owner,String id,boolean row)throws Exception{
        synchronized(journal){
            Map<String,Object> p=pending();
            return p!=null&&"pending".equals(shortcutStatus(owner,id))&&id.equals(p.get("id"))&&
                (!row||rowScopedAfterCommit);
        }
    }
    void holdShortcut(NativeRecordGate.Edit edit)throws Exception{
        synchronized(journal){
            Map<String,Object> p=pending();
            if(!shortcut(p)||generation(p)!=edit.generation||!edit.owner.equals(p.get("owner"))||
                !Boolean.FALSE.equals(p.get("attempted"))||!current(p))return;
            Map<String,Object> held=new LinkedHashMap<>(p);held.put("quickReview",true);write(held);
        }
    }
    LocalSave confirmShortcut(NativeQuickMeal.Chosen choice,Map<String,Object> target)throws Exception{
        synchronized(journal){
            String owner=choice.scope.documentOwner,id=(String)target.get("id");
            if(!owner.equals(ownerState.inspect().boundOwner)||!choice.epoch.equals(restoreEpoch())||
                !journal.readyForExplicitMeal()||!Arrays.equals(choice.before,Journal.read(journal.data)))
                return new LocalSave("stale",null);
            boolean repeat="repeat".equals(choice.action);
            Map<String,Object> doc=new LinkedHashMap<>(R1Json.object(choice.before));
            Map<String,Object> source=NativeMealDeletions.row(doc,choice.id);
            if(source==null||!NativeRecordGate.sameProjected(project(source),choice.source)||
               !NativeRecordGate.strictMarks(doc,"meals",id)||
               !NativeRecordGate.valid(new NativeRecordGate.Edit(owner,id,0,null,target,false,false)))return new LocalSave("stale",null);
            Map<String,Object> prior=pending();
            if(prior!=null&&(repeat||!canChainShortcut(owner,id,true)))return new LocalSave("busy",null);
            List<Object> rows=new ArrayList<>((List<?>)doc.get("meals"));
            if(repeat){
                if(NativeMealDeletions.row(doc,id)!=null)return new LocalSave("stale",null);
                rows.add(target);
            }else{
                if(!choice.id.equals(id)||!target.keySet().containsAll(project(source).keySet()))return new LocalSave("stale",null);
                Map<String,Object> next=new LinkedHashMap<>(source);next.putAll(target);rows.set(rows.indexOf(source),next);
            }
            doc.put("meals",rows);byte[] after=R1Json.bytes(doc,Journal.MAX_DOC);
            Map<String,Object> ticket=new LinkedHashMap<>();
            ticket.put("shortcut","meal-v1");ticket.put("id",id);ticket.put("owner",owner);
            ticket.put("restoreEpoch",choice.epoch);ticket.put("op",UUID.randomUUID().toString());
            ticket.put("phase","prepared");ticket.put("empty",false);ticket.put("attempted",false);
            ticket.put("stamp",digest(after));ticket.put("prior",digest(choice.before));
            ticket.put("saved",target);ticket.put("old",prior!=null?prior.get("old"):repeat?null:choice.source);
            if(!repeat)ticket.put("extras",NativeQuickMeal.opaqueDigest(source));
            if(prior!=null){
                ticket.put("fallback",prior);
                if(Boolean.TRUE.equals(prior.get("manualSave"))){
                    ticket.put("manualSave",true);ticket.put("empty",prior.get("empty"));
                }
            }
            write(ticket);
            if(!journal.applyExplicitNativeRecord(choice.before,after))return new LocalSave("stale",null);
            NativeSaveEvidence.remember(scopeEpoch.getParentFile(),owner,choice.before,after,durable);
            try{
                durable.sync(journal.home.toPath());
                ticket.remove("prior");ticket.remove("fallback");ticket.put("phase","committed");
                write(ticket);return new LocalSave("localPending",id);
            }catch(Exception uncertain){return new LocalSave("localPendingReview",id);}
        }
    }
    boolean holdsRecord(String owner,String entity,String id)throws Exception{
        synchronized(journal){
            Map<String,Object> p=pending();
            return p!=null&&scopeMatches(p)&&owner.equals(p.get("owner"))&&entity.equals(table(p))&&
                id.equalsIgnoreCase(String.valueOf(p.get("id")));
        }
    }
    // Called under the journal lock after a committed local removal. Keep the
    // original opaque fields so a concurrent remote change fails the raw CAS.
    Map<String,Object> removedEditBase(String owner,String table,String id,Map<String,Object> expected,long revision)throws Exception{
        synchronized(journal){
            Map<String,Object> p=pending();
            if(p==null||!"exercise-v1".equals(p.get("queueKind"))||!"committed".equals(p.get("phase"))||
                !scopeMatches(p)||!owner.equals(p.get("owner"))||!table.equals(table(p))||!id.equals(p.get("id"))||
                !(p.get("old") instanceof Map)||!(p.get("attempted") instanceof Boolean)||
                NativeRecordGate.rawRow(R1Json.object(Journal.read(journal.data)),table,id)!=null)return null;
            if(Boolean.TRUE.equals(p.get("attempted"))&&(!(p.get("floor") instanceof Number)||
                revision<((Number)p.get("floor")).longValue()))return null;
            Map<String,Object> visible=SevenRecordProjection.businessRow(table,expected),old=R1Json.map(p.get("old"));
            if(!id.equals(old.get("id"))||!VerifiedBatch.same(visible,p.get("saved")))return null;
            Map<String,Object> base=new LinkedHashMap<>(expected);
            for(String field:visible.keySet())base.remove(field);
            base.putAll(old);return base;
        }
    }
    Map<String,Object> recordCancellation(String owner,String table,String id)throws Exception{
        synchronized(journal){
            Map<String,Object> p=pending();
            if(p==null)return null;
            if(!"exercise-v1".equals(p.get("queueKind"))||!owner.equals(p.get("owner"))||
                !id.equals(p.get("id"))||!table.equals(table(p))||!current(p)||!"committed".equals(p.get("phase"))||
                !(p.get("attempted") instanceof Boolean))throw new IOException("请先核对这条运动。");
            return new LinkedHashMap<>(p);
        }
    }
    Map<String,Object> attemptedRecordMutation(OldMealReadback.Attempt proof,String table)throws Exception{
        synchronized(journal){
            Map<String,Object> p=rawPending();
            OldMealReadback.Attempt live=oldUnknownAttempt(proof.owner);
            if(live==null||!live.op.equals(proof.op)||!live.samePayload(proof)||live.floor!=proof.floor||
                !table.equals(live.table)||!(p.get("mutation") instanceof Map))return null;
            Map<String,Object> stored=R1Json.map(p.get("mutation"));
            if(!live.op.equals(stored.get("op_id"))||!live.id.equalsIgnoreCase(String.valueOf(stored.get("id")))||
                !table.equals(stored.get("entity"))||!"upsert".equals(stored.get("op"))||
                !(stored.get("row") instanceof Map))return null;
            return stored;
        }
    }
    boolean discardExplicitlyCanceledRecord(String owner,String table,String id,String op)throws Exception{
        synchronized(journal){
            Map<String,Object> p=rawPending();
            if(p==null)return true;
            if(!"exercise-v1".equals(p.get("queueKind"))||!scopeMatches(p)||!owner.equals(p.get("owner"))||
                !id.equals(p.get("id"))||!table.equals(table(p))||!op.equals(p.get("op"))||!Boolean.FALSE.equals(p.get("attempted"))||
                p.get("old")!=null)return false;
            if(NativeRecordGate.rawRow(R1Json.object(Journal.read(journal.data)),table,id)!=null)return false;
            deleteConfirmed();return true;
        }
    }
    String pendingState(){
        synchronized(journal){
            try{
                Map<String,Object> p=pending();
                if(p==null)return "noPending";
                if("restoreHold".equals(p.get("phase")))return "previousEditRestoreReview";
                if(Boolean.TRUE.equals(p.get("rejected")))return "previousEditRejected";
                if(Boolean.TRUE.equals(p.get("attempted")))return "previousEditUnconfirmed";
                if(current(p))return "previousEditPending";
                return "previousEditNeedsReview";
            }catch(Exception bad){return "previousEditNeedsReview";}
        }
    }
    private static long generation(Map<String,Object> p){return UUID.fromString((String)p.get("op")).getMostSignificantBits();}
    public long generation(){
        synchronized(journal){
            try{Map<String,Object> p=pending();return current(p)?generation(p):0L;}
            catch(Exception stale){return 0L;}
        }
    }
    public boolean confirmedEmptyBinding(String o,long generation){
        synchronized(journal){
            try{
                Map<String,Object> p=pending();
                return current(p)&&o.equals(p.get("owner"))&&generation(p)==generation&&Boolean.TRUE.equals(p.get("empty"));
            }catch(Exception stale){return false;}
        }
    }
    public NativeRecordGate.Edit readExplicitSave()throws IOException{
        synchronized(journal){
            try{
                Map<String,Object> p=pending();
                if(!current(p))return null;
                if(favorite(p))return NativeRecordGate.Edit.favorite((String)p.get("owner"),generation(p),(String)p.get("favoriteKey"),
                    favoriteEvidence(p),Boolean.TRUE.equals(p.get("attempted")),Boolean.TRUE.equals(p.get("rejected")));
                return new NativeRecordGate.Edit((String)p.get("owner"),table(p),(String)p.get("id"),generation(p),
                    p.get("old")==null?null:R1Json.map(p.get("old")),R1Json.map(p.get("saved")),Boolean.TRUE.equals(p.get("attempted")),Boolean.TRUE.equals(p.get("rejected")),shortcut(p));
            }catch(Exception bad){throw new IOException("本机待同步凭据需核对");}
        }
    }
    private void write(Map<String,Object> pending)throws Exception{
        Journal.put(intent,R1Json.bytes(pending,MAX_INTENT));
        durable.sync(intent.getParentFile().toPath());
    }
    public boolean acceptsOutbound(NativeRecordGate.Edit edit,AndroidR1Transport.Ledger proof){
        synchronized(journal){
            String epoch=restoreEpoch();
            return epoch!=null&&new ConfirmedForegroundBase(journal,scopeEpoch.getParentFile(),durable,
                (ignored,commit)->null).acceptsAuthenticatedProof(new AndroidR1Foreground.Binding(edit.owner,epoch),proof);
        }
    }
    public String operation(NativeRecordGate.Edit edit){
        synchronized(journal){
            try{Map<String,Object> p=pending();return current(p)&&generation(p)==edit.generation?(String)p.get("op"):null;}
            catch(Exception stale){return null;}
        }
    }
    public Map<String,Object> mutation(NativeRecordGate.Edit edit){
        synchronized(journal){
            try{Map<String,Object> p=pending();return current(p)&&generation(p)==edit.generation&&p.get("mutation") instanceof Map?
                R1Json.map(p.get("mutation")):null;}
            catch(Exception stale){return null;}
        }
    }
    public boolean markAttempt(NativeRecordGate.Edit edit,long firstPossibleRevision)throws IOException{
        return markMutation(edit,firstPossibleRevision,null);
    }
    public boolean markMutation(NativeRecordGate.Edit edit,long firstPossibleRevision,Map<String,Object> request)throws IOException{
        synchronized(journal){
            try{
                Map<String,Object> prior=pending();
                if(!current(prior)||!edit.owner.equals(prior.get("owner"))||generation(prior)!=edit.generation||
                   Boolean.TRUE.equals(prior.get("attempted")))return false;
                if(favorite(prior)&&!edit.samePayload(readExplicitSave()))return false;
                durable.sync(journal.home.toPath());
                Map<String,Object> attempted=new LinkedHashMap<>(prior);
                if(firstPossibleRevision<1||firstPossibleRevision>RebuiltSync.SAFE_REV)return false;
                attempted.put("attempted",true);attempted.put("phase","committed");
                attempted.put("floor",firstPossibleRevision);
                if(request!=null)attempted.put("mutation",request);
                write(attempted);
                return true;
            }catch(Exception failure){throw new IOException("本机待同步凭据未落盘");}
        }
    }
    OldMealReadback.Attempt oldUnknownAttempt(String owner){
        synchronized(journal){
            try{
                Map<String,Object> p=pending();
                if(p==null||!"committed".equals(p.get("phase"))||!scopeMatches(p)||
                    !owner.equals(p.get("owner"))||!owner.equals(ownerState.inspect().boundOwner)||
                    !Boolean.TRUE.equals(p.get("attempted"))||Boolean.TRUE.equals(p.get("rejected"))||
                    !(p.get("floor") instanceof Number))return null;
                if(favorite(p)){
                    List<String> evidence=favoriteEvidence(p);
                    return evidence==null?null:OldMealReadback.Attempt.favorite((String)p.get("op"),owner,(String)p.get("restoreEpoch"),
                        (String)p.get("favoriteKey"),((Number)p.get("floor")).longValue(),evidence);
                }
                return new OldMealReadback.Attempt((String)p.get("op"),owner,(String)p.get("restoreEpoch"),table(p),(String)p.get("id"),
                    ((Number)p.get("floor")).longValue(),R1Json.map(p.get("saved")));
            }catch(Exception invalid){return null;}
        }
    }
    // Under the checked read lease. Retain attempted=true, the original
    // op/floor and both post-images. A later revision is NOT our write ACK.
    void isolateUnknown(OldMealReadback.Attempt expected,AndroidR1Transport.Ledger fresh){
        synchronized(journal){
            try{
                Map<String,Object> p=pending();
                OldMealReadback.Attempt live=oldUnknownAttempt(expected.owner);
                if(!rowScopedAfterCommit||!shortcut(p)||!current(p)||live==null||
                    !live.op.equals(expected.op)||!live.restoreEpoch.equals(expected.restoreEpoch)||
                    live.floor!=expected.floor||!live.samePayload(expected)||!"meals".equals(live.table)||
                    !fresh.readForOwner(live.owner)||fresh.revision<live.floor||fresh.data()==null||
                    p.containsKey("quickReview")||p.containsKey("rejected")||p.containsKey("approvedAfter"))return;
                File meta=scopeEpoch.getParentFile();
                AndroidR1Foreground.Binding binding=new AndroidR1Foreground.Binding(live.owner,live.restoreEpoch);
                if(!NativeSaveEvidence.matches(meta,binding,Journal.read(journal.data)))return;
                Map<String,Object> remote=NativeMealDeletions.row(fresh.data(),live.id);
                boolean marker=NativeMealDeletions.marked(fresh.data(),live.id);
                if((remote==null)!=marker||remote!=null&&(!live.id.equals(remote.get("id"))||
                     !NativeMealDeletions.sameRow(remote,remote)||
                     VerifiedBatch.same(NativeQuickMeal.project(remote),live.target)))return;
                NativeMealDeletions deletes=new NativeMealDeletions(journal,meta,durable,null,null);
                if(deletes.superseded(binding,live.id,fresh,marker)){
                    // A user-confirmed delete and an authenticated remote marker
                    // agree. Only that observed deletion remains for the normal
                    // receiver. The unknown PUT is never marked successful.
                    deleteConfirmed();return;
                }
                Map<String,Object> held=new LinkedHashMap<>(p);
                held.put("quickReview",true);held.put("conflictAt",fresh.revision);
                write(held);
            }catch(Exception changed){/* keep the original ambiguous, non-replayable ticket */}
        }
    }
    boolean retireObservedOld(OldMealReadback.Attempt expected){
        synchronized(journal){
            try{
                OldMealReadback.Attempt live=oldUnknownAttempt(expected.owner);
                if(live==null||!live.op.equals(expected.op)||!live.restoreEpoch.equals(expected.restoreEpoch)||
                    live.floor!=expected.floor||!live.samePayload(expected))return false;
                deleteConfirmed();
                if(live.favoriteKey!=null)favoriteConfirmed.accept(live.op);
                return true;
            }catch(Exception unavailable){return false;}
        }
    }
    public void notSent(NativeRecordGate.Edit edit){recordBeforeSettlement(edit,false);}
    public void rejected(NativeRecordGate.Edit edit){recordBeforeSettlement(edit,true);}
    private void recordBeforeSettlement(NativeRecordGate.Edit edit,boolean rejection){
        synchronized(journal){
            try{
                Map<String,Object> prior=pending();
                if(!current(prior)||!edit.owner.equals(prior.get("owner"))||generation(prior)!=edit.generation)return;
                Map<String,Object> next=new LinkedHashMap<>(prior);
                next.put("attempted",rejection);
                if(rejection)next.put("rejected",true);
                else {next.remove("floor");next.remove("mutation");} // definite not-sent or CAS rejection; no uncertain receipt
                write(next);
            }catch(Exception cannotRecord){
                // Keep the attempted marker conservative if physical storage
                // cannot record either definite absence or server rejection.
            }
        }
    }
    boolean retireKnownUnsentOrRejected(String owner)throws IOException{
        synchronized(journal){
            try{
                final Map<String,Object> p=pending();
                if(p==null||!owner.equals(p.get("owner")))return false;
                if(Boolean.TRUE.equals(p.get("attempted"))&&!Boolean.TRUE.equals(p.get("rejected")))return false;
                deleteConfirmed();return true;
            }catch(Exception failure){throw new IOException("无法处置本机待同步凭据");}
        }
    }
    void settle(NativeRecordGate.Edit edit,NativeRecordGate.Outcome state)throws IOException{
        if(state!=NativeRecordGate.Outcome.APPLIED_CLOUD&&state!=NativeRecordGate.Outcome.ALREADY_VISIBLE)return;
        synchronized(journal){
            try{
                Map<String,Object> p=pending();
                if(current(p)&&edit.owner.equals(p.get("owner"))&&generation(p)==edit.generation){
                    String proven=state==NativeRecordGate.Outcome.APPLIED_CLOUD&&favorite(p)?(String)p.get("op"):null;
                    deleteConfirmed();
                    if(proven!=null)favoriteConfirmed.accept(proven);
                }
            }catch(Exception failure){throw new IOException("已核对云端，但本机待同步状态清理失败");}
        }
    }
    private void deleteConfirmed()throws Exception{
        if(Files.deleteIfExists(intent.toPath()))durable.sync(intent.getParentFile().toPath());
    }
    static final class RestoreHold {
        private final Map<String,Object> original;
        private final String savedDigest;
        RestoreHold(Map<String,Object> p,String savedDigest){original=p;this.savedDigest=savedDigest;}
    }
    RestoreHold holdBeforeRestore()throws IOException{
        synchronized(journal){
            try{
                Map<String,Object> p=pending();
                if(p==null||"restoreHold".equals(p.get("phase")))return null;
                final String before=journal.data.isFile()?digest(Journal.read(journal.data)):null;
                Map<String,Object> hold=new LinkedHashMap<>(p);
                hold.put("phase","restoreHold");
                write(hold);
                return new RestoreHold(p,before);
            }catch(Exception failure){throw new IOException("暂时无法保护本机同步凭据，恢复未开始");}
        }
    }
    void resumeAfterFailedRestore(RestoreHold held)throws IOException{
        if(held==null)return;
        synchronized(journal){
            try{
                Map<String,Object> now=pending();
                if(now!=null&&"restoreHold".equals(now.get("phase"))&&
                    Objects.equals(now.get("op"),held.original.get("op"))&&scopeMatches(held.original)&&
                    held.savedDigest!=null&&journal.data.isFile()&&held.savedDigest.equals(digest(Journal.read(journal.data)))&&
                    sameTarget(held.original))
                    write(held.original);
                // If a failed restore may have changed the file, keep the old
                // intent isolated and report review, never resurrect its send.
            }catch(Exception failure){throw new IOException("恢复未完成，原同步凭据仍保留待核");}
        }
    }
}
