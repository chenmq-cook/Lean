package cn.lean.journal;

import java.io.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;
import java.util.function.BooleanSupplier;

/** Known-owner offline setting drafts: persisted input is evidence, never sending authority. */
final class VerifiedOfflineSettings {
    private static final int LIMIT=4*1024*1024;
    private static final Set<String> CONTEXT=new HashSet<>(Arrays.asList("profile","weights","goalHistory"));
    private final NativeSessionAuthority auth;
    private final NativeSettingsJournal drafts;
    private final Journal journal;
    private final File noBackup,base;
    private final SessionSignOutFence.DirectorySync sync;
    private final Clock clock;
    private static final class Base {
        final long revision;
        final Map<String,Object> inputs;
        final String sha;
        final Instant verifiedAt;
        Base(long revision,Map<String,Object> inputs,String sha,Instant verifiedAt){
            this.revision=revision;this.inputs=inputs;this.sha=sha;this.verifiedAt=verifiedAt;
        }
    }
    VerifiedOfflineSettings(NativeSessionAuthority auth,NativeSettingsJournal drafts,Journal journal,
                             File noBackup,SessionSignOutFence.DirectorySync sync,Clock clock){
        this.auth=auth;this.drafts=drafts;this.journal=journal;this.noBackup=noBackup;
        base=new File(noBackup,"lean-settings-verified-read-v1.json");this.sync=sync;this.clock=clock;
    }
    void remember(AndroidR1Foreground.Binding scope,NativeSettingsGate.Baseline checked,
                  BooleanSupplier current)throws Exception{
        if(!scope.owner.equals(checked.lease.owner)||!checked.raw.readForOwner(scope.owner)||checked.raw.data()==null)return;
        final Exception[] error={null};
        auth.apply(checked.lease,()->{
            synchronized(journal){
                if(!current.getAsBoolean()||!journal.readyForExplicitMeal()||!journal.data.isFile())return;
                try{
                    Base prior=read(scope.owner,scope.restoreEpoch,true);
                    String sha=hash(checked.raw.data());
                    if(prior!=null&&(checked.raw.revision<prior.revision||
                        checked.raw.revision==prior.revision&&!sha.equals(prior.sha)))
                        return; // never bless a contradictory or older read
                    // Same revision, same document: this authenticated read
                    // still proves the basis, so refresh verifiedAt instead
                    // of letting it age past the 7-day offline window while
                    // the user is online every day. Throttled to daily.
                    if(prior!=null&&checked.raw.revision==prior.revision&&
                       prior.verifiedAt.plus(Duration.ofDays(1)).isAfter(clock.instant()))return;
                    Map<String,Object> selected=new TreeMap<>();
                    for(String key:CONTEXT)if(checked.raw.data().containsKey(key))selected.put(key,checked.raw.data().get(key));
                    Map<String,Object> v=new LinkedHashMap<>();
                    v.put("schema",1);v.put("owner",scope.owner);v.put("epoch",scope.restoreEpoch);
                    v.put("revision",checked.raw.revision);v.put("verifiedAt",clock.instant().toString());
                    v.put("full",sha);v.put("inputs",selected);v.put("inputsHash",hash(selected));
                    java.nio.file.attribute.BasicFileAttributes old=SessionSignOutFence.attributes(base.toPath());
                    if(old!=null&&!old.isRegularFile())return;
                    Journal.put(base,R1Json.bytes(v,LIMIT));sync.sync(noBackup.toPath());
                }catch(Exception failed){error[0]=failed;}
            }
        });
        if(error[0]!=null)throw error[0];
    }
    private Base read(String owner,String epoch){return read(owner,epoch,false);}
    private Base read(String owner,String epoch,boolean allowExpired){
        try{
            java.nio.file.attribute.BasicFileAttributes attr=SessionSignOutFence.attributes(base.toPath());
            if(attr==null||!attr.isRegularFile())return null;
            Map<String,Object> v=R1Json.object(Journal.read(Files.newInputStream(base.toPath(),LinkOption.NOFOLLOW_LINKS),LIMIT));
            if(!v.keySet().equals(new HashSet<>(Arrays.asList("schema","owner","epoch","revision","verifiedAt","full","inputs","inputsHash")))||
               !Long.valueOf(1).equals(v.get("schema"))||!owner.equals(v.get("owner"))||!epoch.equals(v.get("epoch"))||
               !(v.get("revision") instanceof Long)||!(v.get("inputs") instanceof Map)||!(v.get("full") instanceof String)||
               !((String)v.get("full")).matches("[a-f0-9]{64}"))return null;
            long rev=(Long)v.get("revision");
            Instant readAt=Instant.parse((String)v.get("verifiedAt"));
            if(rev<0||rev>RebuiltSync.SAFE_REV||readAt.isAfter(clock.instant())||
               !allowExpired&&readAt.plus(Duration.ofDays(7)).isBefore(clock.instant()))return null;
            Map<String,Object> context=R1Json.map(v.get("inputs"));
            return CONTEXT.containsAll(context.keySet())&&hash(context).equals(v.get("inputsHash"))?
                new Base(rev,context,(String)v.get("full"),readAt):null;
        }catch(Exception invalid){return null;}
    }
    private static Object sorted(Object v){
        if(v instanceof Map){
            Map<String,Object> out=new TreeMap<>();
            for(Map.Entry<String,Object> item:R1Json.map(v).entrySet())out.put(item.getKey(),sorted(item.getValue()));
            return out;
        }
        if(v instanceof List){
            List<Object> out=new ArrayList<>();for(Object item:(List<?>)v)out.add(sorted(item));return out;
        }
        return v;
    }
    static String hash(Object raw)throws Exception{
        byte[] dig=MessageDigest.getInstance("SHA-256").digest(R1Json.bytes(sorted(raw),Journal.MAX_DOC));
        StringBuilder s=new StringBuilder(64);
        for(byte b:dig){s.append(Character.forDigit((b>>>4)&15,16));s.append(Character.forDigit(b&15,16));}
        return s.toString();
    }
    private static Map<String,Object> profile(Map<String,Object> v){
        Object p=v==null?null:v.get("profile");
        if(p instanceof Map)return R1Json.map(p);
        return v!=null&&!v.containsKey("profile")?Collections.emptyMap():null;
    }
    private static Object slot(Map<String,Object> p,String key){
        return p.containsKey(key)?Arrays.asList(true,p.get(key)):Collections.singletonList(false);
    }
    private static Set<String> keys(Map<String,Object> edits,Set<String> resets){
        Set<String> out=new LinkedHashSet<>(edits.keySet());out.addAll(resets);return out;
    }
    private LocalDate today(){return clock.instant().atOffset(RebuiltSync.LEDGER_ZONE).toLocalDate();}
    private GoalTodaySnapshot.Result project(String owner,Map<String,Object> d,Map<String,Object> edits,Set<String> resets){
        Object weights=d.get("weights");
        return GoalTodaySnapshot.derive(owner,owner,true,clock.instant(),profile(d),
               weights instanceof List?(List<?>)weights:null,d.get("goalHistory"),d.containsKey("goalHistory"),edits,resets);
    }
    static boolean sameProfileTargets(Map<String,Object> cloud,Map<String,Object> local,
                                      Map<String,Object> edits,Set<String> resets){
        Map<String,Object> known=profile(cloud),here=profile(local);
        if(known==null||here==null)return false;
        for(String key:keys(edits,resets))if(!NativeSettingsGate.eq(slot(known,key),slot(here,key)))return false;
        return true;
    }
    private static boolean sameBudget(GoalTodaySnapshot.Result a,GoalTodaySnapshot.Result b){
        return a.state==b.state&&a.state!=GoalTodaySnapshot.State.REVIEW&&NativeSettingsGate.eq(a.value,b.value);
    }
    /** Called only inside the genuine native Save and local-edit scope, before any session restore. */
    NativeSettingsJournal.Local save(String owner,String epoch,Map<String,Object> edits,Set<String> resets,LocalDate viewedDay,
                                    BooleanSupplier originalWindow)throws Exception{
        if(!originalWindow.getAsBoolean()||!auth.hasLocalSignOutCandidate(owner))return null;
        synchronized(journal){
            LocalDate saved=today();
            Base recent=read(owner,epoch);
            if(recent==null||!saved.equals(viewedDay)||
               !journal.readyForExplicitMeal()||!journal.data.isFile())return null;
            Map<String,Object> local=R1Json.object(Journal.read(journal.data));
            Map<String,Object> known=profile(recent.inputs),here=profile(local);
            if(known==null||here==null)return null;
            Map<String,Object> prior=drafts.undeliveredProfile(owner,epoch,saved);
            if(prior!=null){
                // Cross-day drafts merge: profile edits carry over, the
                // stale derived goal for a past day does not bind them.
                // Today's goal is recomputed below (or null, which leaves
                // journal goalHistory untouched instead of overwriting it).
                if(!epoch.equals(prior.get("restoreEpoch"))||!(prior.get("slots") instanceof Map)||
                   recent.revision<(Long)prior.get("revision"))return null;
                Map<String,Object> combined=new LinkedHashMap<>(R1Json.map(prior.get("profile")));
                Set<String> removed=new LinkedHashSet<>();
                for(Object k:(List<?>)prior.get("reset"))removed.add((String)k);
                for(String k:resets){combined.remove(k);removed.add(k);}
                removed.removeAll(edits.keySet());combined.putAll(edits);edits=combined;resets=removed;
            }
            for(String key:keys(edits,resets)){
                Object preimage=prior==null?null:R1Json.map(prior.get("slots")).get(key);
                if(!NativeSettingsGate.eq(slot(known,key),preimage==null?slot(here,key):preimage))return null;
            }
            // Local basis for the budget check: prior draft edits are
            // already applied in the journal, so deriving the combined
            // edits from the journal as-is yields NONE while the cloud
            // basis yields READY and the merge falls back unqueued.
            // Revert prior keys to their known cloud slots first.
            Map<String,Object> localBasis=local;
            if(prior!=null){
                localBasis=new LinkedHashMap<>(local);
                Map<String,Object> basisProfile=new LinkedHashMap<>(here);
                for(String key:R1Json.map(prior.get("slots")).keySet()){
                    List<?> knownSlot=(List<?>)slot(known,key);
                    if(Boolean.TRUE.equals(knownSlot.get(0)))basisProfile.put(key,knownSlot.get(1));
                    else basisProfile.remove(key);
                }
                localBasis.put("profile",basisProfile);
            }
            GoalTodaySnapshot.Result fromCloud=project(owner,recent.inputs,edits,resets),
                fromLocal=project(owner,localBasis,edits,resets);
            // goalHistory itself is not compared wholesale: a past day's
            // local entry (from the merged draft) legitimately differs
            // from the cloud basis and must not strand the profile. The
            // budget derivation above already validates today's entry
            // shape and that cloud/local compute the same goal.
            // Even without enough raw measurements to calculate a budget,
            // the explicit profile fields still have verified preimages.
            boolean profileOnly=fromCloud.state==GoalTodaySnapshot.State.REVIEW&&fromLocal.state==fromCloud.state&&
                (prior==null||prior.get("goal")==null)&&sameProfileTargets(recent.inputs,localBasis,edits,resets);
            if((!profileOnly&&!sameBudget(fromCloud,fromLocal))||!saved.equals(today())){
                String fallback=drafts.localExplicitOnly(owner,edits,resets,null,null);
                return new NativeSettingsJournal.Local("localSettingsUnqueued".equals(fallback)?"localSettingsBudgetReview":fallback,null);
            }
            Map<String,Object> previous=new LinkedHashMap<>();
            for(String key:keys(edits,resets))previous.put(key,slot(known,key));
            boolean staged=drafts.stageOffline(owner,epoch,saved,recent.revision,recent.sha,previous,
                edits,resets,fromCloud.state==GoalTodaySnapshot.State.READY?fromCloud.value:null,
                fromCloud.state==GoalTodaySnapshot.State.READY?NativeSettingsGate.effective(recent.inputs,saved):null,prior,originalWindow);
            return staged?new NativeSettingsJournal.Local("localSettingsPending",null):null;
        }
    }
}
