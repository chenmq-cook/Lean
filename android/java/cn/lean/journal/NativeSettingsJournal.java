package cn.lean.journal;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.util.*;
import org.json.JSONObject;

/** Durable native settings intents scoped to the saved owner and restore epoch. */
final class NativeSettingsJournal implements NativeSettingsGate.Journal {
    interface Sync {void directory(Path directory)throws Exception;}
    private static final int MAX=8*1024;
    private final Journal journal;
    private final JournalFirstPullStore ownerState;
    private final File sidecar;
    private final Sync durable;
    NativeSettingsJournal(Journal journal,File metadata,Sync sync){
        this.journal=journal;ownerState=new JournalFirstPullStore(journal,metadata);
        this.durable=sync;sidecar=new File(metadata,"lean-explicit-settings-v1.json");
    }
    static final class Local {
        final String code;final NativeSettingsGate.Ticket currentGrant;
        Local(String code,NativeSettingsGate.Ticket grant){this.code=code;this.currentGrant=grant;}
    }
    private Map<String,Object> load()throws Exception{
        java.nio.file.attribute.BasicFileAttributes attr=SessionSignOutFence.attributes(sidecar.toPath());
        if(attr==null)return null;
        if(!attr.isRegularFile())throw new IOException("本机设置凭据需核对");
        Map<String,Object> p=R1Json.object(Journal.read(new FileInputStream(sidecar),MAX));
        if("prepared".equals(p.get("phase"))&&journal.data.isFile()){
            String sha=stamp(Journal.read(journal.data));
            if(sha.equals(p.get("after"))){
                p=new LinkedHashMap<>(p);p.remove("fallback");p.put("phase","committed");
                durable.directory(journal.home.toPath());write(p);
            }else if(sha.equals(p.get("before"))){
                if(p.get("fallback") instanceof Map){p=R1Json.map(p.get("fallback"));write(p);}
                else{java.nio.file.Files.deleteIfExists(sidecar.toPath());durable.directory(sidecar.getParentFile().toPath());return null;}
            }
        }
        return p;
    }
    private void write(Map<String,Object> p)throws Exception{
        Journal.put(sidecar,R1Json.bytes(p,MAX));durable.directory(sidecar.getParentFile().toPath());
    }
    private static String stamp(byte[] bytes)throws Exception{
        StringBuilder hex=new StringBuilder(64);
        for(byte x:MessageDigest.getInstance("SHA-256").digest(bytes))hex.append(String.format(Locale.ROOT,"%02x",x&255));
        return hex.toString();
    }
    private static long revId(Map<String,Object> p){return UUID.fromString((String)p.get("intent")).getMostSignificantBits();}
    private boolean current(Map<String,Object> p)throws Exception{return current(p,false);}
    // ignoreGoal: a past day's derived goal may already be gone from the
    // journal; the profile fields alone prove the draft is still present.
    private boolean current(Map<String,Object> p,boolean ignoreGoal)throws Exception{
        if(p==null||Boolean.TRUE.equals(p.get("restoreHold"))||!journal.readyForExplicitMeal()||!journal.data.isFile()||
           (Boolean.TRUE.equals(p.get("offline"))||p.containsKey("phase"))&&!"committed".equals(p.get("phase")))return false;
        if(!Objects.equals(p.get("owner"),ownerState.inspect().boundOwner))return false;
        byte[] local=Journal.read(journal.data);
        if(stamp(local).equals(p.get("after")))return true;
        // An intervening diary write does not invalidate an explicit setting.
        // Only the actual target fields can establish that the edit is still present.
        if(!p.containsKey("restoreEpoch")||!(p.get("slots") instanceof Map))return false;
        Map<String,Object> data=R1Json.object(local);
        if(!(data.get("profile") instanceof Map))return false;
        Map<String,Object> profile=R1Json.map(data.get("profile"));
        for(Map.Entry<String,Object> e:R1Json.map(p.get("profile")).entrySet())
            if(!NativeSettingsGate.eq(profile.get(e.getKey()),e.getValue()))return false;
        for(Object k:(List<?>)p.get("reset"))if(profile.get(k)!=null)return false;
        if(p.get("day")!=null&&!ignoreGoal){
            if(!(data.get("goalHistory") instanceof Map))return false;
            Object goal=R1Json.map(data.get("goalHistory")).get(p.get("day"));
            if(!(goal instanceof Map))return false;
            for(Map.Entry<String,Object> e:R1Json.map(p.get("goal")).entrySet())
                if(!NativeSettingsGate.eq(R1Json.map(goal).get(e.getKey()),e.getValue()))return false;
        }
        return true;
    }
    void preserveAfterQuickMeal(byte[] prior,byte[] after)throws Exception{
        preserveAfterRecords(prior,after);
    }
    void preserveAfterRecords(byte[] prior,byte[] after)throws Exception{
        synchronized(journal){
            Map<String,Object> p=load();
            if(p==null||!stamp(prior).equals(p.get("after"))||!Arrays.equals(after,Journal.read(journal.data))||
               !Objects.equals(p.get("owner"),ownerState.inspect().boundOwner)||Boolean.TRUE.equals(p.get("restoreHold")))return;
            Map<String,Object> left=new LinkedHashMap<>(R1Json.object(prior)),right=new LinkedHashMap<>(R1Json.object(after));
            for(String key:Arrays.asList("meals","exercises","weights","customFoods","_tombstones")){
                left.remove(key);right.remove(key);
            }
            if(!VerifiedBatch.same(left,right))return;
            Map<String,Object> next=new LinkedHashMap<>(p);next.put("after",stamp(after));write(next);
        }
    }
    Map<String,Object> undeliveredProfile(String owner,String epoch)throws Exception{
        return undeliveredProfile(owner,epoch,null);
    }
    // today != null (cross-day save merging a prior draft): a past day's
    // derived goal no longer binds the profile edits, even if that day's
    // goalHistory entry was since removed or recomputed in the journal.
    // The profile fields alone prove the draft is still present; today's
    // goal is recomputed by the caller.
    Map<String,Object> undeliveredProfile(String owner,String epoch,LocalDate today)throws Exception{
        synchronized(journal){
            Map<String,Object> p=load();
            boolean pastGoal=false;
            if(today!=null&&p!=null&&p.get("day") instanceof String){
                try{pastGoal=LocalDate.parse((String)p.get("day")).isBefore(today);}
                catch(RuntimeException invalid){pastGoal=false;}
            }
            if(!current(p,pastGoal)||!owner.equals(p.get("owner"))||!Boolean.FALSE.equals(p.get("dispatched"))||
               p.containsKey("restoreEpoch")&&!epoch.equals(p.get("restoreEpoch"))||
               p.containsKey("phase")&&!"committed".equals(p.get("phase"))||!(p.get("revision") instanceof Long)||
               !(p.get("profile") instanceof Map)||!(p.get("reset") instanceof List))return null;
            return p;
        }
    }
    // A confirmed native edit/delete supersession has a write-ahead ticket
    // with both full diary hashes, including the unchanged profile.
    void preserveRetiredMeal(String owner,String epoch,String before,byte[] now)throws Exception{
        synchronized(journal){
            Map<String,Object> prior=load();
            if(prior==null||!before.equals(prior.get("after"))||!owner.equals(prior.get("owner"))||
                prior.containsKey("restoreEpoch")&&!epoch.equals(prior.get("restoreEpoch"))||
                Boolean.TRUE.equals(prior.get("restoreHold"))||!Arrays.equals(now,Journal.read(journal.data)))return;
            Map<String,Object> copy=new LinkedHashMap<>(prior);
            copy.put("after",stamp(now));write(copy);
        }
    }
    static String approvalHash(Map<String,Object> p)throws Exception{
        return stamp(R1Json.bytes(p,MAX));
    }
    // Approval changes meal rows only. Carry the original profile draft,
    // without refreshing, dispatching, or acknowledging it. This is idempotent
    // across the journal, profile, and anchor directory synchronization points.
    void completeMealApproval(AndroidR1Foreground.Binding binding,Map<String,Object> approved)throws Exception{
        synchronized(journal){
            Map<String,Object> stored=load();
            if(stored==null||!binding.owner.equals(stored.get("owner"))||
                stored.containsKey("restoreEpoch")&&!binding.restoreEpoch.equals(stored.get("restoreEpoch"))||
                Boolean.TRUE.equals(stored.get("restoreHold"))||!Boolean.FALSE.equals(stored.get("dispatched"))||
                !binding.owner.equals(ownerState.inspect().boundOwner)||
                !stamp(Journal.read(journal.data)).equals(approved.get("approvedAfter")))
                throw new IOException("设置待核对凭据已变化");
            Map<String,Object> next=new LinkedHashMap<>(stored);
            if(!Objects.equals(stored.get("after"),approved.get("approvedBefore"))&&
               !Objects.equals(stored.get("after"),approved.get("approvedAfter")))
                throw new IOException("设置草稿已变化");
            next.put("after",approved.get("approvedBefore"));
            if(!approvalHash(next).equals(approved.get("approvedProfile")))
                throw new IOException("设置操作已变化");
            if(!Objects.equals(stored.get("after"),approved.get("approvedAfter"))){
                next.put("after",approved.get("approvedAfter"));write(next);
            }
        }
    }
    void retainConflict(Map<String,Object> expected,byte[] before,byte[] now,String epoch,int count)throws Exception{
        synchronized(journal){
            Map<String,Object> prior=load();
            if(!expected.equals(prior)||!stamp(before).equals(prior.get("after"))||
               !Arrays.equals(now,Journal.read(journal.data)))throw new IOException("设置冲突凭据已变化");
            Map<String,Object> copy=new LinkedHashMap<>(prior);
            copy.put("after",stamp(now));copy.put("restoreEpoch",epoch);copy.put("isolatedConflicts",count);
            write(copy);
        }
    }
    public long generation(){
        synchronized(journal){try{Map<String,Object> p=load();return current(p)?revId(p):0;}
        catch(Exception bad){return 0;}}
    }
    public boolean markDispatched(String id,long generation)throws IOException{
        synchronized(journal){
            try{
                Map<String,Object> p=load();
                if(!current(p)||!id.equals(p.get("intent"))||revId(p)!=generation||!Boolean.FALSE.equals(p.get("dispatched")))return false;
                Map<String,Object> next=new LinkedHashMap<>(p);next.put("dispatched",true);
                durable.directory(journal.home.toPath());write(next);return true;
            }catch(Exception bad){throw new IOException("本机设置发送凭据未落盘",bad);}
        }
    }
    private static JSONObject asJson(Map<String,Object> p)throws Exception{
        return new JSONObject(Journal.text(R1Json.bytes(p,MAX)));
    }
    private static void validInput(Map<String,Object> edits,Set<String> resets,Map<String,Object> goals){
        // This schema check must not substitute wall clock for the caller's
        // Beijing-date intent. Future-day validation is separately done by
        // the native editor/clock before this storage helper is called.
        NativeProfileFields.validate(edits,resets,LocalDate.of(9999,12,31));
        if(goals!=null)for(Object value:goals.values())if(!(value instanceof Number)||!Double.isFinite(((Number)value).doubleValue()))
            throw new IllegalArgumentException("invalid goal value");
    }
    private JSONObject makeExplicitDocument(byte[] before,Map<String,Object> edits,Set<String> resets,
                                            LocalDate day,Map<String,Object> goal)throws Exception{
            JSONObject local=Journal.check(new JSONObject(Journal.text(before)));
            if(local.optInt("version")!=3)throw new IOException("settingsNeedReview");
            if(day!=null&&local.has("goalHistory")){
                Object archive=local.opt("goalHistory");
                if(!(archive instanceof JSONObject))throw new IOException("oldGoalDataNeedsReview");
                JSONObject goals=(JSONObject)archive;
                if(goals.has(day.toString())&&!(goals.opt(day.toString()) instanceof JSONObject))
                    throw new IOException("oldGoalDataNeedsReview");
            }
            if(!edits.isEmpty()||!resets.isEmpty()){
                JSONObject profile=local.optJSONObject("profile");
                if(profile==null)profile=new JSONObject();
                JSONObject changed=asJson(edits);
                Iterator<String> keys=changed.keys();
                while(keys.hasNext()){String k=keys.next();profile.put(k,changed.get(k));}
                for(String clear:resets)profile.put(clear,JSONObject.NULL);
                local.put("profile",profile);
            }
            if(day!=null){
                JSONObject history=local.optJSONObject("goalHistory");
                if(history==null)history=new JSONObject();
                JSONObject exact=history.optJSONObject(day.toString());
                if(exact==null)exact=new JSONObject();
                JSONObject changed=asJson(goal);
                Iterator<String> keys=changed.keys();
                while(keys.hasNext()){String k=keys.next();exact.put(k,changed.get(k));}
                history.put(day.toString(),exact);local.put("goalHistory",history);
            }
        return local;
    }
    String localExplicitOnly(String owner,Map<String,Object> edits,Set<String> resets,LocalDate day,Map<String,Object> goal)throws Exception{
        synchronized(journal){
            if(owner==null||!owner.equals(ownerState.inspect().boundOwner)||!journal.readyForExplicitMeal()||!journal.data.isFile())
                return "settingsNeedReview";
            validInput(edits,resets,goal);
            byte[] before=Journal.read(journal.data);
            final JSONObject local;
            try{local=makeExplicitDocument(before,edits,resets,day,goal);}
            catch(IOException known){if("oldGoalDataNeedsReview".equals(known.getMessage()))return known.getMessage();throw known;}
            if(Arrays.equals(before,local.toString().getBytes(StandardCharsets.UTF_8)))return "noLocalChange";
            journal.save(local);
            return "localSettingsUnqueued";
        }
    }
    /** Stages only a confirmed synthetic native action, attached to its genuine preceding owner/revision. */
    Local stageExplicit(NativeSettingsGate gate,NativeSettingsGate.Baseline base,Map<String,Object> edits,Set<String> resets,
                        LocalDate day,Map<String,Object> goal)throws Exception{
        synchronized(journal){
            if(load()!=null)return new Local("previousSettingsPending",null);
            if(base==null||!base.lease.owner.equals(ownerState.inspect().boundOwner)||!journal.readyForExplicitMeal()||!journal.data.isFile())
                return new Local("settingsNeedReview",null);
            validInput(edits,resets,goal);
            UUID id=UUID.randomUUID();long generation=id.getMostSignificantBits();
            NativeSettingsGate.Ticket ticket=gate.explicitEdit(id.toString(),generation,base,edits,resets,day,goal);
            if(!gate.consideredValid(ticket))return new Local("goalDateNotEditable",null);
            final byte[] before=Journal.read(journal.data);
            final JSONObject local;
            try{local=makeExplicitDocument(before,edits,resets,day,goal);}
            catch(IOException known){if("oldGoalDataNeedsReview".equals(known.getMessage()))return new Local(known.getMessage(),null);throw known;}
            byte[] planned=local.toString().getBytes(StandardCharsets.UTF_8);
            if(Arrays.equals(before,planned))return new Local("noLocalChange",null);
            Map<String,Object> next=new LinkedHashMap<>(),slots=new LinkedHashMap<>();
            next.put("intent",id.toString());next.put("owner",base.lease.owner);next.put("revision",base.raw.revision);
            next.put("restoreEpoch",new NativeMealJournal(journal,sidecar.getParentFile(),durable::directory).restoreEpoch());
            next.put("before",stamp(before));next.put("phase","prepared");
            next.put("basisHash",VerifiedOfflineSettings.hash(base.raw.data()));
            next.put("after",stamp(planned));next.put("dispatched",false);next.put("profile",edits);
            next.put("reset",new ArrayList<>(resets));next.put("day",day==null?null:day.toString());next.put("goal",goal);
            Set<String> checked=new LinkedHashSet<>(edits.keySet());checked.addAll(resets);
            for(String k:checked)slots.put(k,gate.priorSlot(base,k));
            next.put("slots",slots);next.put("priorGoal",gate.priorGoal(base,day));
            write(next);
            journal.save(local);
            if(!Arrays.equals(planned,Journal.read(journal.data)))return new Local("localSettingsNeedReview",null);
            durable.directory(journal.home.toPath());
            NativeSaveEvidence.remember(sidecar.getParentFile(),base.lease.owner,before,planned,durable::directory);
            next.put("phase","committed");write(next);
            return new Local("localSettingsPending",ticket);
        }
    }
    boolean stageOffline(String owner,String epoch,LocalDate saved,long floor,String basisHash,Map<String,Object> previous,
                              Map<String,Object> edits,Set<String> resets,Map<String,Object> goal,Object priorGoal,Map<String,Object> prior,java.util.function.BooleanSupplier current)throws Exception{
        synchronized(journal){
            if(!current.getAsBoolean()||!Objects.equals(load(),prior)||!owner.equals(ownerState.inspect().boundOwner)||
               !journal.readyForExplicitMeal()||!journal.data.isFile())return false;
            validInput(edits,resets,goal);
            byte[] before=Journal.read(journal.data);
            JSONObject write=makeExplicitDocument(before,edits,resets,goal==null?null:saved,goal);
            byte[] planned=write.toString().getBytes(StandardCharsets.UTF_8);
            if(Arrays.equals(before,planned)||!current.getAsBoolean())return false;
            String op=UUID.randomUUID().toString();

            Map<String,Object> ticket=new LinkedHashMap<>();
            ticket.put("intent",op);ticket.put("owner",owner);ticket.put("revision",floor);
            ticket.put("before",stamp(before));
            if(prior!=null)ticket.put("fallback",prior);
            ticket.put("priorGoal",priorGoal);ticket.put("after",stamp(planned));ticket.put("dispatched",false);ticket.put("offline",true);
            ticket.put("basisHash",basisHash);ticket.put("slots",previous);
            ticket.put("restoreEpoch",epoch);ticket.put("savedDay",saved.toString());ticket.put("phase","prepared");
            ticket.put("profile",edits);ticket.put("reset",new ArrayList<>(resets));ticket.put("day",goal==null?null:saved.toString());ticket.put("goal",goal);
            write(ticket);
            journal.save(write);
            if(!Arrays.equals(planned,Journal.read(journal.data)))throw new IOException("offline draft journal not durable");
            durable.directory(journal.home.toPath());
            NativeSaveEvidence.remember(sidecar.getParentFile(),owner,before,planned,durable::directory);
            ticket.remove("fallback");ticket.put("phase","committed");write(ticket);
            return true;
        }
    }
    @SuppressWarnings("unchecked")
    private NativeSettingsGate.Ticket ticket(NativeSettingsGate gate,NativeSettingsGate.Baseline now,Map<String,Object> p){
        return gate.explicitEdit((String)p.get("intent"),revId(p),now,R1Json.map(p.get("profile")),
            new LinkedHashSet<>((List<String>)p.get("reset")),p.get("day")==null?null:LocalDate.parse((String)p.get("day")),
            p.get("goal")==null?null:R1Json.map(p.get("goal")));
    }
    // Rebuild only from a committed native draft, never from a renderer snapshot.
    // The new authenticated read must still match the original field preimages.
    NativeSettingsGate.Status resume(NativeSettingsGate gate,String owner,String epoch,long floor,
                                     java.util.function.BooleanSupplier live)throws Exception{
        final Map<String,Object> saved;
        final boolean pastGoal;
        synchronized(journal){
            saved=load();
            if(saved==null)return null;
            boolean past=false;
            if(saved.get("day") instanceof String){
                try{past=LocalDate.parse((String)saved.get("day")).isBefore(gate.currentDay());}
                catch(RuntimeException invalid){return NativeSettingsGate.Status.REVIEW;}
            }
            pastGoal=past;
            if(!current(saved,pastGoal)||!owner.equals(saved.get("owner"))||!epoch.equals(saved.get("restoreEpoch")))
                return NativeSettingsGate.Status.STALE;
        }
        // Self-heal a cross-day draft: the derived goal belongs to a past
        // day and can never be submitted again, but it must not bind the
        // profile edits forever. Drop day/goal from the durable ticket
        // (journal goalHistory is untouched) and upload the profile.
        Map<String,Object> effective=saved;
        if(saved.get("day") instanceof String){
            LocalDate day;
            try{day=LocalDate.parse((String)saved.get("day"));}
            catch(RuntimeException invalid){return NativeSettingsGate.Status.REVIEW;}
            if(day.isBefore(gate.currentDay())){
                synchronized(journal){
                    if(!saved.equals(load())||!current(saved,true))return NativeSettingsGate.Status.STALE;
                    Map<String,Object> healed=new LinkedHashMap<>(saved);
                    healed.put("day",null);healed.put("goal",null);healed.put("priorGoal",null);
                    write(healed);effective=healed;
                }
            }
        }
        final Map<String,Object> draftSaved=effective;
        NativeSettingsGate.Baseline fresh=gate.read(owner,Math.max(floor,((Number)draftSaved.get("revision")).longValue()));
        if(!live.getAsBoolean())return NativeSettingsGate.Status.STALE;
        if(fresh.raw.revision==((Number)draftSaved.get("revision")).longValue()&&draftSaved.get("basisHash") instanceof String&&
            !draftSaved.get("basisHash").equals(VerifiedOfflineSettings.hash(fresh.raw.data())))return NativeSettingsGate.Status.REVIEW;
        NativeSettingsGate.Ticket draft=ticket(gate,fresh,draftSaved);
        if(gate.invalidRoot(draft,fresh))return NativeSettingsGate.Status.REVIEW;
        NativeSettingsGate.Status state;
        if(gate.outcomeMatches(draft,fresh))state=NativeSettingsGate.Status.CLOUD_MATCH;
        else{
            if(!gate.consideredValid(draft))return NativeSettingsGate.Status.DATE;
            if(!matchesCloudScope(gate,fresh,draftSaved,draft)||!gate.budgetMatches(draft,fresh))
                return NativeSettingsGate.Status.REVIEW;
            synchronized(journal){
                if(!draftSaved.equals(load())||!current(draftSaved)||!live.getAsBoolean())return NativeSettingsGate.Status.STALE;
                // Even a lost ACK is safe to retry under the freshly read
                // revision CAS, after checking the original field values.
                if(Boolean.TRUE.equals(draftSaved.get("dispatched"))){
                    Map<String,Object> retry=new LinkedHashMap<>(draftSaved);retry.put("dispatched",false);write(retry);
                }
            }
            state=gate.submitOffline(draft,live);
        }
        if(live.getAsBoolean())settleVerified(draft,state);
        return state;
    }
    private static boolean matchesCloudScope(NativeSettingsGate gate,NativeSettingsGate.Baseline now,
                                             Map<String,Object> p,NativeSettingsGate.Ticket draft){
        for(Map.Entry<String,Object> prior:R1Json.map(p.get("slots")).entrySet())
            if(!NativeSettingsGate.eq(prior.getValue(),gate.priorSlot(now,prior.getKey()))&&
               !NativeSettingsGate.fulfilled(draft,now.raw.data(),prior.getKey()))return false;
        return NativeSettingsGate.eq(p.get("priorGoal"),gate.priorGoal(now,draft.day));
    }
    /** A real same-generation ACK/result may retire only its own draft, never an uncertain send. */
    boolean settleVerified(NativeSettingsGate.Ticket ticket,NativeSettingsGate.Status state)throws Exception{
        if(state!=NativeSettingsGate.Status.ACK&&state!=NativeSettingsGate.Status.CLOUD_MATCH)return false;
        synchronized(journal){
            Map<String,Object> p=load();
            if(!current(p)||!ticket.scopedOwner.equals(p.get("owner"))||
                !ticket.id.equals(p.get("intent"))||ticket.generation!=revId(p))return false;
            if(java.nio.file.Files.deleteIfExists(sidecar.toPath()))durable.directory(sidecar.getParentFile().toPath());
            return true;
        }
    }
    boolean hasPending(){
        synchronized(journal){try{return load()!=null;}catch(Exception unreadable){return true;}}
    }
    void quarantineBeforeRestore()throws Exception{
        synchronized(journal){
            Map<String,Object> p=load();if(p==null)return;
            Map<String,Object> next=new LinkedHashMap<>(p);next.put("restoreHold",true);write(next);
        }
    }
}
