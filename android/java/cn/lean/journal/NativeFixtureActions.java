package cn.lean.journal;

import java.io.File;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.*;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.io.IOException;
import org.json.JSONObject;
import org.json.JSONArray;

/** Active native test-entry coordinator. Never instantiated by the default Activity. */
final class NativeFixtureActions {
    private final NativeBootstrap boot;
    private final NativeSessionAuthority auth;
    final Journal journal;
    final JournalFirstPullStore owners;
    final Clock clock;
    final NativeMealTwoSlots meals;
    final NativeSettingsJournal settings;
    final NativeSettingsGate settingsGate;
    private final VerifiedOfflineSettings offlineSettings;
    final File noBackup;
    private final AndroidR1Transport transport;
    final NativeMealDeletions deletes;
    final NativeQuickOutbox quick;
    final NativeScopedDeleteReview scopedDeleteReview;
    private NativeQuickMeal.Undo undo;
    private final NativeForegroundOffers receives;
    private final AndroidR1Foreground runner;
    private volatile long lifecycle=-1;
    private volatile BiConsumer<Long,AndroidR1Foreground.Notice> foregroundSink=(e,n)->{};
    private volatile BiConsumer<Long,ReconnectPermit> outgoingSink=(e,p)->{};
    private final Object outgoingScope=new Object();
    private long outgoingEpoch;
    private boolean usableTransport, transportReported;
    final class ReconnectPermit {
        private final AndroidR1Foreground.Binding binding;
        private final long navigation,generation,revision;
        private boolean used, settingsUsed, deletesUsed;
        private ReconnectPermit(AndroidR1Foreground.Binding scope,long nav,long epoch,long stableRevision){
            binding=scope;navigation=nav;generation=epoch;revision=stableRevision;
        }
    }
    private volatile NativeSettingsGate.Baseline baseline;
    private final java.util.concurrent.atomic.AtomicReference<ConfirmedForegroundBase.LocalWriteWitness> scopedAnchor=new java.util.concurrent.atomic.AtomicReference<>();
    private static final class FavoriteAnchor {
        final String operation,key;
        final ConfirmedForegroundBase.LocalWriteWitness witness;
        final long activity;
        final java.util.function.BooleanSupplier window;
        volatile boolean confirmed;
        FavoriteAnchor(String op,String key,ConfirmedForegroundBase.LocalWriteWitness proof,long activity,java.util.function.BooleanSupplier window){
            operation=op;this.key=key;witness=proof;this.activity=activity;this.window=window;
        }
    }
    private final java.util.concurrent.atomic.AtomicReference<FavoriteAnchor> favoriteAnchor=new java.util.concurrent.atomic.AtomicReference<>();
    private volatile boolean verified,locallyExited;
    private volatile long expiresAt;
    private final List<Map<String,Object>> builtinFoods;
    NativeFixtureActions(NativeBootstrap b,NativeSessionAuthority a,AndroidR1Wiring w,Journal j,File m,Clock clock,
                         SessionSignOutFence.DirectorySync sync){
        this(b,a,w,j,m,clock,sync,null,null);
    }
    NativeFixtureActions(NativeBootstrap b,NativeSessionAuthority a,AndroidR1Wiring w,Journal j,File m,Clock clock,
                         SessionSignOutFence.DirectorySync sync,Set<String> builtins){
        this(b,a,w,j,m,clock,sync,builtins,null);
    }
    NativeFixtureActions(NativeBootstrap b,NativeSessionAuthority a,AndroidR1Wiring w,Journal j,File m,Clock clock,
                         SessionSignOutFence.DirectorySync sync,Set<String> builtins,
                         List<Map<String,Object>> builtinFoods){
        this.builtinFoods=builtinFoods;
        boot=b;auth=a;journal=j;noBackup=m;this.clock=clock;owners=new JournalFirstPullStore(j,m);
        meals=w.isolatedTwoMealSlots(a,j,m,sync,builtins);
        meals.onFavoriteReceipt(op->{
            FavoriteAnchor pinned=favoriteAnchor.get();
            if(pinned!=null&&pinned.operation.equals(op))pinned.confirmed=true;
        });
        settings=new NativeSettingsJournal(j,m,sync::sync);
        settingsGate=w.settingsGate(a,clock,settings);
        offlineSettings=new VerifiedOfflineSettings(a,settings,j,m,sync,clock);
        transport=w.onlyIsolatedTransport();
        deletes=new NativeMealDeletions(j,m,sync,a,transport);
        deletes.recoverRetiring();
        quick=meals.queue;
        scopedDeleteReview=new NativeScopedDeleteReview(this,a,transport,clock);
        receives=new NativeForegroundOffers(a,j,m,sync,clock);
        runner=new AndroidR1Foreground(a,transport,new AndroidR1Foreground.TimedReceiver(){
            @Override public AndroidR1Foreground.Notice observe(AndroidR1Foreground.Binding bind,AndroidR1Transport.Ledger read)throws Exception{
                return observe(bind,read,clock.instant());
            }
            @Override public AndroidR1Foreground.Notice observe(AndroidR1Foreground.Binding binding,AndroidR1Transport.Ledger remote,
                                                               java.time.Instant started)throws Exception{
                NativeSessionAuthority.Lease lease=a.lease();
                if(!binding.owner.equals(lease.owner)||lifecycle<0||!receives.acceptsAuthenticatedProof(binding,remote))
                    return AndroidR1Foreground.Notice.of(AndroidR1Foreground.Notice.Code.REVIEW,-1);
                NativeSettingsGate.Baseline proof=settingsGate.confirmedReadProof(lease,remote);
                synchronized(this){if(lifecycle>=0)baseline=proof;}
                final long startedIn=lifecycle;
                try{offlineSettings.remember(binding,proof,()->startedIn>=0&&lifecycle==startedIn&&transportUsable());}
                catch(Exception unproved){/* Local evidence only; foreground receiving remains independent. */}
                return receives.observe(binding,remote,started);
            }
            @Override public AndroidR1Foreground.Notice observeAndResume(AndroidR1Foreground.Binding binding,
                AndroidR1Transport.Ledger remote,java.time.Instant started,boolean opening)throws Exception{
                AndroidR1Foreground.Notice incoming=observe(binding,remote,started);
                // A verified safety read can resume a transiently failed
                // write even when SSE never disconnects. APPLIED /
                // LOCAL_PENDING also enqueue: a receive that rebuilt or
                // advanced the confirmed head may have just made stranded
                // local rows adoptable (they have no ticket, so
                // hasPendingWrites cannot see them), and the reconnect
                // wake runs the stranded sweep before draining.
                if(receives.acceptsAuthenticatedProof(binding,remote)&&(opening||hasPendingWrites(binding)||
                   incoming.code==AndroidR1Foreground.Notice.Code.APPLIED||
                   incoming.code==AndroidR1Foreground.Notice.Code.LOCAL_PENDING))
                    enqueueReconnect(binding,remote.revision);
                return incoming;
            }
        },this::nativeNotice,clock);
    }
    private boolean hasPendingWrites(AndroidR1Foreground.Binding binding){
        try{
            if(!recordSlotsClear()||quick.pending()||settings.hasPending()||deletes.holds(null))return true;
            for(String table:Arrays.asList("exercises","weights","customFoods"))
                if(meals.recordOutbox(table).pending(binding.owner,binding.restoreEpoch))return true;
            return false;
        }catch(Exception unreadable){return true;} // Let each lane check its own tickets.
    }
    private void nativeNotice(AndroidR1Foreground.Notice notice){
        final long originating=lifecycle;
        if(originating<0)return;
        switch(notice.code){
            case REJECTED:case NO_SESSION:case OFFLINE:invalidateOutgoing();markUnverified();receives.discard();break;
            default:
                // The event loop already completed authenticated /me and GET.
                if(notice.revision>=0)synchronized(this){verified=true;expiresAt=clock.millis()+60_000L;}
        }
        if(lifecycle==originating)foregroundSink.accept(originating,notice);
    }
    void setReconnectSink(BiConsumer<Long,ReconnectPermit> sink){outgoingSink=Objects.requireNonNull(sink);}
    private void invalidateOutgoing(){synchronized(outgoingScope){outgoingEpoch++;}}
    private void enqueueReconnect(AndroidR1Foreground.Binding binding,long minimum){
        final ReconnectPermit once;
        synchronized(outgoingScope){
            if(!usableTransport||lifecycle<0)return;
            once=new ReconnectPermit(binding,lifecycle,++outgoingEpoch,minimum);
        }
        outgoingSink.accept(once.navigation,once);
    }
    private boolean reconnectStillCurrent(ReconnectPermit permit,java.util.function.BooleanSupplier window){
        synchronized(outgoingScope){
            if(!usableTransport||permit.navigation!=lifecycle||permit.generation!=outgoingEpoch)return false;
        }
        if(!window.getAsBoolean()||!permit.binding.owner.equals(documentOwner())||
           !permit.binding.restoreEpoch.equals(receives.restoreEpoch()))return false;
        synchronized(outgoingScope){return usableTransport&&permit.navigation==lifecycle&&permit.generation==outgoingEpoch;}
    }
    NativeRecordGate.Outcome resumeKnownRecords(ReconnectPermit permit,java.util.function.BooleanSupplier window)throws Exception{
        if(permit==null)return NativeRecordGate.Outcome.STALE;
        synchronized(outgoingScope){if(permit.used)return NativeRecordGate.Outcome.STALE;permit.used=true;}
        if(!reconnectStillCurrent(permit,window))return NativeRecordGate.Outcome.STALE;
        java.util.function.BooleanSupplier fresh=()->reconnectStillCurrent(permit,window);
        NativeRecordGate.Outcome sent=meals.reconnect(permit.binding.owner,permit.revision,fresh);
        boolean quickReceipt=sent==NativeRecordGate.Outcome.APPLIED_CLOUD||sent==NativeRecordGate.Outcome.ALREADY_VISIBLE;
        if(sent==NativeRecordGate.Outcome.APPLIED_CLOUD||sent==NativeRecordGate.Outcome.ALREADY_VISIBLE||
           sent==NativeRecordGate.Outcome.KIND_UNSUPPORTED)settleScopedAnchor(fresh,quickReceipt);
        else if(sent==NativeRecordGate.Outcome.REVIEW&&quick.pending())settleScopedAnchor(fresh,true);
        return sent;
    }
    NativeRecordGate.Outcome resumeExerciseOutbox(ReconnectPermit permit,java.util.function.BooleanSupplier window)throws Exception{
        if(permit==null||!reconnectStillCurrent(permit,window))return NativeRecordGate.Outcome.STALE;
        BooleanSupplier exact=()->reconnectStillCurrent(permit,window);
        NativeRecordGate.Outcome result=meals.exerciseOutbox.send(permit.binding.owner,permit.binding.restoreEpoch,null,permit.revision,exact);
        if(result==NativeRecordGate.Outcome.APPLIED_CLOUD||result==NativeRecordGate.Outcome.ALREADY_VISIBLE)settleScopedAnchor(exact);
        return result;
    }
    NativeRecordGate.Outcome syncNativeExerciseOnly(String id,java.util.function.BooleanSupplier live)throws Exception{
        final long activeWindow=lifecycle;
        final String owner=documentOwner(),epoch=meals.restoreEpoch();
        if(owner==null||epoch==null||!transportUsable())return NativeRecordGate.Outcome.OFFLINE;
        BooleanSupplier exact=()->live.getAsBoolean()&&activeWindow==lifecycle&&
            transportUsable()&&owner.equals(documentOwner())&&epoch.equals(meals.restoreEpoch());
        NativeRecordGate.Outcome result=meals.exerciseOutbox.send(owner,epoch,id,0,exact);
        if(result==NativeRecordGate.Outcome.APPLIED_CLOUD||result==NativeRecordGate.Outcome.ALREADY_VISIBLE)settleScopedAnchor(exact);
        return result;
    }
    void resumeKnownDeletes(ReconnectPermit permit,java.util.function.BooleanSupplier window)throws Exception{
        if(permit==null)return;
        synchronized(outgoingScope){if(permit.deletesUsed)return;permit.deletesUsed=true;}
        syncDeletes(permit.revision,()->reconnectStillCurrent(permit,window));
    }
    void syncDeletes(long floor,java.util.function.BooleanSupplier live)throws Exception{
        String owner=documentOwner(),epoch=meals.restoreEpoch();
        if(owner==null||epoch==null||!transportUsable()||!live.getAsBoolean())return;
        java.time.Instant started=clock.instant();
        final AndroidR1Foreground.Binding binding=new AndroidR1Foreground.Binding(owner,epoch);
        final java.util.function.BooleanSupplier active=()->live.getAsBoolean()&&transportUsable()&&
            owner.equals(documentOwner())&&epoch.equals(meals.restoreEpoch());
        AndroidR1Transport.Ledger fresh=deletes.drain(owner,floor,active);
        if(fresh==null||!active.getAsBoolean())return;
        AndroidR1Foreground.Notice offer=receives.observe(binding,fresh,started);
        if(active.getAsBoolean())nativeNotice(offer);
    }
    NativeQuickMeal.Chosen chooseShortcut(String locator)throws Exception{
        if(locator==null||locator.length()>3072)throw new IOException("饮食记录选择无效");
        String owner=documentOwner();
        NativeSessionAuthority.LocalEditScope scope=auth.captureLocalEditScope(owner);
        synchronized(journal){
            if(!journal.readyForExplicitMeal()||!owner.equals(documentOwner()))throw new IOException("账本未就绪");
            return NativeQuickMeal.choose(R1Json.object(locator.getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                Journal.read(journal.data),scope,meals.restoreEpoch());
        }
    }
    NativeMealJournal.LocalSave saveShortcut(NativeQuickMeal.Chosen c,double custom,
                                              java.util.function.BooleanSupplier live)throws Exception{
        final NativeMealJournal.LocalSave[] saved={null};
        final Exception[] failure={null};
        auth.commitLocalEdit(c.scope,()->{
            synchronized(journal){
                try{
                    if(!live.getAsBoolean()||c.consumed||!c.epoch.equals(meals.restoreEpoch())||
                        !c.scope.documentOwner.equals(documentOwner())||deletes.holds(c.id)){
                        saved[0]=new NativeMealJournal.LocalSave("busy",null);return;
                    }
                    c.consumed=true;
                    Map<String,Object> target=NativeQuickMeal.target(c,custom,undo,clock.instant().atZone(RebuiltSync.LEDGER_ZONE));
                    saved[0]=quick.commit(c,target);
                    if("localPending".equals(saved[0].code)||"localPendingReview".equals(saved[0].code)){
                        undo="undo".equals(c.action)||"repeat".equals(c.action)?null:
                            new NativeQuickMeal.Undo(c,target,System.nanoTime());
                        try{settings.preserveAfterQuickMeal(c.before,Journal.read(journal.data));}
                        catch(Exception stale){/* leave stale settings proof blocked; meal itself is already durable */}
                    }
                }catch(Exception ex){failure[0]=ex;}
            }
        });
        if(failure[0]!=null)throw failure[0];
        return saved[0];
    }
    private Set<String> deleteHeldIds(){
        try{return new HashSet<>(deletes.status().keySet());}
        catch(Exception unreadable){return null;}
    }
    /**
     * Search/favorite add in the cloud ledger. The locator names the food
     * and quantity only; NativeCatalogMeal resolves values natively and
     * the row enters the same outbox lane as a manual save, so the caller
     * can syncExactRecord it immediately. Guest area never reaches here.
     */
    NativeMealJournal.LocalSave addCatalogMeal(String locator,java.util.function.BooleanSupplier live)throws Exception{
        if(locator==null||locator.length()>3072)throw new IOException("饮食记录选择无效");
        String owner=documentOwner();
        if(owner==null||!live.getAsBoolean())return new NativeMealJournal.LocalSave("busy",null);
        NativeSessionAuthority.LocalEditScope scope=auth.captureLocalEditScope(owner);
        final NativeMealJournal.LocalSave[] saved={null};
        final Exception[] failure={null};
        auth.commitLocalEdit(scope,()->{
            synchronized(journal){
                try{
                    if(!live.getAsBoolean()||!owner.equals(documentOwner())||
                       !journal.readyForExplicitMeal()||!journal.data.isFile()){
                        saved[0]=new NativeMealJournal.LocalSave("busy",null);return;
                    }
                    byte[] before=Journal.read(journal.data);
                    Map<String,Object> doc=R1Json.object(before);
                    Set<String> held=deleteHeldIds();
                    if(held==null){saved[0]=new NativeMealJournal.LocalSave("busy",null);return;}
                    ConfirmedForegroundBase.HeadSnapshot head=receives.confirmedHead(owner);
                    NativeCatalogMeal.Plan plan=NativeCatalogMeal.plan(doc,builtinFoods,
                        R1Json.object(locator.getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                        head==null?null:head.raw,head==null?-1:head.revision,held,clock.millis());
                    if(plan.editId!=null&&deletes.holds(plan.editId)){
                        saved[0]=new NativeMealJournal.LocalSave("busy",null);return;
                    }
                    // Catalogue adds never auto-remember a template: the food
                    // already exists in the catalogue or customFoods, and
                    // rewriting its per-serving values with meal totals
                    // would corrupt it. Hence catalogue=null in both lanes.
                    // A pending ticket for the merge target chains through
                    // the manual lane (keeping its oldest old image) instead
                    // of adoption, which must never replace a live ticket.
                    saved[0]=plan.adopt&&!quick.holdsId(plan.editId)
                        ?quick.manualAdopt(owner,plan.editId,plan.fields,plan.old,plan.emptyBinding)
                        :quick.manual(owner,plan.editId,plan.fields,null);
                    if("localPending".equals(saved[0].code)){
                        try{settings.preserveAfterQuickMeal(before,Journal.read(journal.data));}
                        catch(Exception stale){/* meal is durable; settings proof stays blocked */}
                    }
                }catch(Exception ex){failure[0]=ex;}
            }
        });
        if(failure[0]!=null)throw failure[0];
        return saved[0];
    }
    /**
     * Startup/foreground self-check: local meal rows that differ from the
     * confirmed cloud head and have no ticket are stranded (added by a path
     * that only saved locally). Queue each one with the head row as its old
     * image (null when the head has no such row) so the normal drain pushes
     * it. Tombstoned, delete-held, already-queued and non-UUID rows are
     * never adopted. Returns how many rows were newly queued.
     */
    int adoptStrandedMeals(java.util.function.BooleanSupplier live){
        // Legacy forms strand non-meal rows the same way; one sweep queues
        // both, so a saveData-only custom food / exercise / weight (photo
        // included) is never left without a ticket.
        return adoptStrandedMealRows(live)+adoptStrandedRecords(live);
    }
    private int adoptStrandedMealRows(java.util.function.BooleanSupplier live){
        try{
            String owner=documentOwner();
            if(owner==null||!live.getAsBoolean())return 0;
            ConfirmedForegroundBase.HeadSnapshot head=receives.confirmedHead(owner);
            if(head==null||!(head.raw.get("meals") instanceof List))return 0;
            NativeSessionAuthority.LocalEditScope scope=auth.captureLocalEditScope(owner);
            final int[] adopted={0};
            auth.commitLocalEdit(scope,()->{
                synchronized(journal){
                    try{
                        if(!live.getAsBoolean()||!owner.equals(documentOwner())||
                           !journal.readyForExplicitMeal()||!journal.data.isFile())return;
                        Map<String,Object> doc=R1Json.object(Journal.read(journal.data));
                        if(!Long.valueOf(3).equals(doc.get("version"))||!(doc.get("meals") instanceof List))return;
                        Set<String> held=deleteHeldIds();
                        if(held==null)return;
                        Map<String,Map<String,Object>> headRows=new HashMap<>();
                        for(Object o:(List<?>)head.raw.get("meals")){
                            if(!(o instanceof Map))return;
                            Map<String,Object> row=R1Json.map(o);
                            if(row.get("id") instanceof String)
                                headRows.put(((String)row.get("id")).toLowerCase(Locale.ROOT),row);
                        }
                        Set<String> seen=new HashSet<>(),duplicates=new HashSet<>();
                        List<Map<String,Object>> rows=new ArrayList<>();
                        for(Object o:(List<?>)doc.get("meals")){
                            if(!(o instanceof Map))return;
                            Map<String,Object> row=R1Json.map(o);
                            rows.add(row);
                            if(row.get("id") instanceof String&&NativeMealDeletions.validId((String)row.get("id"))){
                                String key=((String)row.get("id")).toLowerCase(Locale.ROOT);
                                if(!seen.add(key))duplicates.add(key);
                            }
                        }
                        for(Map<String,Object> row:rows){
                            if(!live.getAsBoolean())return;
                            if(!(row.get("id") instanceof String)||!NativeMealDeletions.validId((String)row.get("id")))continue;
                            String id=(String)row.get("id"),key=id.toLowerCase(Locale.ROOT);
                            if(duplicates.contains(key)||held.contains(key))continue;
                            // A head tombstone means another device already
                            // deleted this row: adopting it as new-to-cloud
                            // (old=null) parks the ticket in REVIEW forever.
                            // Leave it for the foreground install to remove.
                            if(NativeMealDeletions.marked(doc,id)||
                               NativeMealDeletions.marked(head.raw,id))continue;
                            if(quick.holdsId(id)){
                                if(quick.refreshUnsent(owner,id,row))adopted[0]++;
                                continue;
                            }
                            if(meals.primary.holdsRecord(owner,"meals",id)||
                               meals.overflow.holdsRecord(owner,"meals",id))continue;
                            Map<String,Object> projected=NativeQuickMeal.project(row);
                            Map<String,Object> headRow=headRows.get(key);
                            // Id case drift: gate CAS compares exact spelling;
                            // foreground install resolves it, adoption would
                            // only park a ticket in review.
                            if(headRow!=null&&!id.equals(headRow.get("id")))continue;
                            Map<String,Object> old=null;
                            if(headRow!=null){
                                if(NativeRecordGate.sameProjected(NativeQuickMeal.project(headRow),projected))continue;
                                old=NativeQuickMeal.project(headRow);
                            }
                            Map<String,Object> fields=new LinkedHashMap<>(projected);
                            fields.remove("id");
                            // The manual lane only carries complete, valid rows;
                            // anything else stays local for the user to review
                            // instead of parking a ticket in review forever.
                            if(!(fields.get("kcal") instanceof Number)||
                               ((Number)fields.get("kcal")).doubleValue()<0)continue;
                            NativeRecordGate.Edit probe=new NativeRecordGate.Edit(owner,id,0,old,projected,false,false);
                            if(!NativeRecordGate.valid(probe))continue;
                            NativeMealJournal.LocalSave result=
                                quick.manualAdopt(owner,id,fields,old,head.revision==0);
                            if("localPending".equals(result.code))adopted[0]++;
                            else if("quickFull".equals(result.code))return;
                        }
                    }catch(Exception ignored){/* next foreground/reconnect retries the sweep */}
                }
            });
            return adopted[0];
        }catch(Exception unavailable){return 0;}
    }
    /**
     * Same sweep for exercises/weights/customFoods: rows a legacy form
     * saved through generic saveData (with or without a local photo) diff
     * against the confirmed/received head and get a row ticket with the
     * head row as old image, so the normal lane drain pushes them.
     */
    int adoptStrandedRecords(java.util.function.BooleanSupplier live){
        try{
            String owner=documentOwner(),epoch=meals.restoreEpoch();
            if(owner==null||epoch==null||!live.getAsBoolean())return 0;
            ConfirmedForegroundBase.HeadSnapshot head=receives.confirmedHead(owner);
            if(head==null)return 0;
            NativeSessionAuthority.LocalEditScope scope=auth.captureLocalEditScope(owner);
            final int[] adopted={0};
            auth.commitLocalEdit(scope,()->{
                synchronized(journal){
                    try{
                        if(!live.getAsBoolean()||!owner.equals(documentOwner())||
                           !journal.readyForExplicitMeal()||!journal.data.isFile())return;
                        Map<String,Object> doc=R1Json.object(Journal.read(journal.data));
                        if(!Long.valueOf(3).equals(doc.get("version")))return;
                        for(String table:Arrays.asList("exercises","weights","customFoods")){
                            if(!(doc.get(table) instanceof List))continue;
                            NativeExerciseOutbox lane=meals.recordOutbox(table);
                            Map<String,Map<String,Object>> headRows=new HashMap<>();
                            if(head.raw.get(table) instanceof List)
                                for(Object o:(List<?>)head.raw.get(table)){
                                    if(!(o instanceof Map))continue;
                                    Map<String,Object> row=R1Json.map(o);
                                    if(row.get("id") instanceof String)
                                        headRows.put(((String)row.get("id")).toLowerCase(Locale.ROOT),row);
                                }
                            Set<String> seen=new HashSet<>(),duplicates=new HashSet<>();
                            List<Map<String,Object>> rows=new ArrayList<>();
                            for(Object o:(List<?>)doc.get(table)){
                                if(!(o instanceof Map))continue;
                                Map<String,Object> row=R1Json.map(o);
                                rows.add(row);
                                if(row.get("id") instanceof String&&NativeMealDeletions.validId((String)row.get("id"))){
                                    String key=((String)row.get("id")).toLowerCase(Locale.ROOT);
                                    if(!seen.add(key))duplicates.add(key);
                                }
                            }
                            for(Map<String,Object> row:rows){
                                if(!live.getAsBoolean())return;
                                if(!(row.get("id") instanceof String)||
                                   !NativeMealDeletions.validId((String)row.get("id")))continue;
                                String id=(String)row.get("id"),key=id.toLowerCase(Locale.ROOT);
                                if(duplicates.contains(key))continue;
                                if(NativeExerciseOutbox.marked(doc,table,id)||
                                   NativeExerciseOutbox.marked(head.raw,table,id))continue;
                                if(lane.holdsRemoval(owner,epoch,id))continue;
                                if(lane.holdsTicket(owner,epoch,id)){
                                    if(lane.refreshUnsent(owner,epoch,id,row))adopted[0]++;
                                    continue;
                                }
                                if(meals.primary.holdsRecord(owner,table,id)||
                                   meals.overflow.holdsRecord(owner,table,id))continue;
                                Map<String,Object> headRow=headRows.get(key);
                                if(headRow!=null&&!id.equals(headRow.get("id")))continue;
                                Map<String,Object> saved=SevenRecordProjection.businessRow(table,row);
                                Map<String,Object> old=headRow==null?null:
                                    SevenRecordProjection.businessRow(table,headRow);
                                if(old!=null&&NativeRecordGate.sameProjected(old,saved))continue;
                                NativeMealJournal.LocalSave result=
                                    lane.adopt(owner,epoch,id,old,head.revision==0);
                                if("localPending".equals(result.code))adopted[0]++;
                                else if("exerciseQueueFull".equals(result.code))break;
                            }
                        }
                    }catch(Exception ignored){/* next foreground/reconnect retries the sweep */}
                }
            });
            return adopted[0];
        }catch(Exception unavailable){return 0;}
    }
    boolean pendingRecords(){
        try{
            String owner=documentOwner(),epoch=meals.restoreEpoch();
            if(owner==null||epoch==null)return false;
            for(String table:Arrays.asList("exercises","weights","customFoods"))
                if(meals.recordOutbox(table).pending(owner,epoch))return true;
            return false;
        }catch(Exception unreadable){return true;}
    }
    /** Drain every non-meal lane; used after the stranded sweep queues rows. */
    NativeRecordGate.Outcome syncStrandedRecords(java.util.function.BooleanSupplier live)throws Exception{
        String owner=documentOwner(),epoch=meals.restoreEpoch();
        if(owner==null||epoch==null||!live.getAsBoolean())return NativeRecordGate.Outcome.STALE;
        if(!transportUsable())return NativeRecordGate.Outcome.OFFLINE;
        NativeRecordGate.Outcome overall=NativeRecordGate.Outcome.KIND_UNSUPPORTED;
        for(String table:Arrays.asList("exercises","weights","customFoods")){
            if(!live.getAsBoolean())return NativeRecordGate.Outcome.STALE;
            NativeRecordGate.Outcome result=meals.recordOutbox(table).send(owner,epoch,null,0,live);
            if(result==NativeRecordGate.Outcome.UNCONFIRMED)overall=result;
            else if(result==NativeRecordGate.Outcome.REVIEW&&overall!=NativeRecordGate.Outcome.UNCONFIRMED)overall=result;
            else if(result!=NativeRecordGate.Outcome.KIND_UNSUPPORTED&&
                    overall!=NativeRecordGate.Outcome.UNCONFIRMED&&overall!=NativeRecordGate.Outcome.REVIEW)
                overall=result;
        }
        if((overall==NativeRecordGate.Outcome.APPLIED_CLOUD||
            overall==NativeRecordGate.Outcome.ALREADY_VISIBLE)&&live.getAsBoolean())
            settleScopedAnchor(live);
        return overall;
    }
    NativeQuickReview.Prompt openQuickReview(String day,String id,java.util.function.BooleanSupplier live)throws Exception{
        return receives.openReview(transport,day,id,live);
    }
    boolean confirmQuickReview(NativeQuickReview.Prompt p,java.util.function.BooleanSupplier live)throws Exception{
        return receives.confirmReview(transport,p,live);
    }
    Map<String,Object> acceptQuickReview(String token,java.util.function.BooleanSupplier live)throws Exception{
        return receives.acceptReview(token,live);
    }
    NativeRecordGate.Outcome syncShortcuts(java.util.function.BooleanSupplier live)throws Exception{
        if(!live.getAsBoolean())return NativeRecordGate.Outcome.STALE;
        if(!transportUsable())return NativeRecordGate.Outcome.OFFLINE;
        NativeRecordGate.Outcome result=quick.drain(documentOwner(),0,live);
        if((result==NativeRecordGate.Outcome.APPLIED_CLOUD||result==NativeRecordGate.Outcome.ALREADY_VISIBLE||
            result==NativeRecordGate.Outcome.REVIEW)&&recordSlotsClear()&&live.getAsBoolean())settleScopedAnchor(live,true);
        return result;
    }

    NativeSettingsGate.Status resumeKnownSettings(ReconnectPermit permit,java.util.function.BooleanSupplier window)throws Exception{
        if(permit==null)return NativeSettingsGate.Status.STALE;
        synchronized(outgoingScope){if(permit.settingsUsed)return NativeSettingsGate.Status.STALE;permit.settingsUsed=true;}
        if(!reconnectStillCurrent(permit,window))return NativeSettingsGate.Status.STALE;
        return settings.resume(settingsGate,permit.binding.owner,permit.binding.restoreEpoch,permit.revision,
            ()->reconnectStillCurrent(permit,window));
    }
    private boolean recordSlotsClear(){
        return "noPending".equals(meals.primary.pendingState())&&"noPending".equals(meals.overflow.pendingState());
    }
    boolean transportUsable(){synchronized(outgoingScope){return usableTransport;}}
    private boolean transportKnownOffline(){synchronized(outgoingScope){return transportReported&&!usableTransport;}}
    void setForegroundSink(BiConsumer<Long,AndroidR1Foreground.Notice> sink){foregroundSink=Objects.requireNonNull(sink);}
    void networkForIsolatedFixture(boolean available){
        synchronized(outgoingScope){transportReported=true;if(usableTransport!=available){usableTransport=available;outgoingEpoch++;}}
        receives.availability(available);
        runner.networkValidated(available);
        if(!available)markUnverified();
    }
    void enterForeground(long epoch){
        synchronized(outgoingScope){if(lifecycle!=epoch){lifecycle=epoch;outgoingEpoch++;}}
        final String owner=documentOwner(),restore=receives.restoreEpoch();
        if(owner==null||restore==null){receives.background();runner.background();return;}
        AndroidR1Foreground.Binding binding=new AndroidR1Foreground.Binding(owner,restore);
        receives.foreground(binding,epoch);runner.foreground(binding);
    }
    void foregroundIdentityReady(long epoch){
        if(lifecycle!=epoch)return;
        final String owner=documentOwner(),restore=receives.restoreEpoch();
        if(owner==null||restore==null)return;
        final AndroidR1Foreground.Binding binding=new AndroidR1Foreground.Binding(owner,restore);
        receives.foreground(binding,epoch);runner.foreground(binding);runner.identityReady(binding);
    }
    NativeBootstrap.Outcome loginAndSeedOnlyIfInstalled(String user,char[] password,boolean resume){
        return loginAndSeedOnlyIfInstalled(user,password,resume,null);
    }
    NativeBootstrap.Outcome loginAndSeedOnlyIfInstalled(String user,char[] password,boolean resume,String expectedOwner){
        return loginAndSeedOnlyIfInstalled(user,password,resume,expectedOwner,()->true);
    }
    NativeBootstrap.Outcome loginAndSeedOnlyIfInstalled(String user,char[] password,boolean resume,String expectedOwner,
                                                   java.util.function.BooleanSupplier current){

        if(receives==null){if(password!=null)Arrays.fill(password,'\0');return new NativeBootstrap.Outcome("disabled",false,false,false,false);}
        return receives.firstConnection(transport,user,password,resume,expectedOwner,current).result;
    }
    NativeForegroundOffers.Accepted acceptForeground(String id,long epoch)throws Exception{
        if(epoch!=lifecycle)return new NativeForegroundOffers.Accepted(
            AndroidR1Foreground.Notice.of(AndroidR1Foreground.Notice.Code.REVIEW,-1),null);
        return receives.accept(id,epoch);
    }
    void closeForeground(){lifecycle=-1;invalidateOutgoing();receives.background();runner.close();}
    void cancelForegroundWindow(){invalidateOutgoing();receives.background();runner.background();}

    String documentOwner(){try{return owners.inspect().boundOwner;}catch(Exception unreadable){return null;}}
    boolean hasLocalOwner(){return documentOwner()!=null;}
    boolean initialAnchorViable(String owner){return owner!=null&&owner.equals(documentOwner())&&receives.initialAnchorViable(owner);}
    boolean canSignOut(){return auth.offerExplicitSignOut(documentOwner());}
    static final class LogoutEdit {
        private final NativeSessionAuthority.LocalEditScope scope;
        private final String restore;
        private final long pageActivity;
        private LogoutEdit(NativeSessionAuthority.LocalEditScope scope,String restore,long activity){
            this.scope=scope;this.restore=restore;pageActivity=activity;
        }
    }
    LogoutEdit logoutEditor(long activity,java.util.function.BooleanSupplier window)throws NativeSessionAuthority.Failure{
        final String owner=documentOwner(),restore=meals.restoreEpoch();
        if(owner==null||restore==null||activity<0||activity!=lifecycle||!window.getAsBoolean())
            throw new NativeSessionAuthority.Failure(NativeSessionAuthority.Kind.STALE);
        return new LogoutEdit(auth.captureBoundSignOut(owner),restore,activity);
    }
    NativeBootstrap.Outcome logout(LogoutEdit action,java.util.function.BooleanSupplier window){
        if(action==null)return new NativeBootstrap.Outcome("stale",false,false,false,false);
        return boot.logoutBound(action.scope,write->{
            synchronized(journal){
                if(!window.getAsBoolean()||lifecycle!=action.pageActivity||
                   !action.restore.equals(meals.restoreEpoch())||!action.scope.documentOwner.equals(documentOwner()))
                    throw new NativeSessionAuthority.Failure(NativeSessionAuthority.Kind.STALE);
                // Exclude a reconnect commit before the local vault fence runs.
                markUnverified();locallyExited=true;
                write.run();
            }
        },()->{
            // Do not hold the Journal/Authority locks while stopping stream delivery.
            scopedAnchor.set(null);favoriteAnchor.set(null);receives.background();invalidateOutgoing();runner.invalidateBinding();
        },()->window.getAsBoolean()&&action.pageActivity==lifecycle&&transportUsable());
    }
    boolean active(){
        if(!verified||locallyExited||clock.millis()>expiresAt)return false;
        try{return auth.lease().owner.equals(documentOwner());}
        catch(NativeSessionAuthority.Failure notCurrent){return false;}
    }
    private long statusEpoch;
    synchronized void markUnverified(){statusEpoch++;verified=false;baseline=null;expiresAt=0;}
    void onBackground(){
        scopedDeleteReview.invalidate();
        favoriteAnchor.set(null);lifecycle=-1;invalidateOutgoing();receives.background();runner.background();
        markUnverified();auth.suspendLocalActivity();
    }
    void rememberConfirmedSignIn(NativeBootstrap.Outcome result,java.util.function.BooleanSupplier current){
        if(!result.vaultSaved){markUnverified();return;}
        synchronized(this){
            if(!current.getAsBoolean())return;
            statusEpoch++;locallyExited=false;verified=true;expiresAt=clock.millis()+60_000L;
        }
    }
    NativeBootstrap.ReadResult recheckIdentity(){return recheckIdentity(()->true);}
    NativeBootstrap.ReadResult recheckIdentity(java.util.function.BooleanSupplier current){
        final long epoch;
        synchronized(this){
            if(!current.getAsBoolean())return new NativeBootstrap.ReadResult("stale",-1);
            epoch=statusEpoch;
        }
        final NativeBootstrap.ReadResult read=boot.refreshBound();
        if(!"readOnly".equals(read.code)&&!"cloudEmpty".equals(read.code)){
            synchronized(this){if(epoch==statusEpoch&&current.getAsBoolean())markUnverified();}
            return read;
        }
        final String owner=documentOwner();
        if(owner==null)return new NativeBootstrap.ReadResult("localReview",-1);
        NativeSettingsGate.Baseline fresh=null;
        String unknown="offline";
        try{fresh=settingsGate.read(owner,read.revision);}
        catch(NativeSessionAuthority.Failure uncertain){
            if(uncertain.kind==NativeSessionAuthority.Kind.WRONG_OWNER)unknown="wrongAccount";
            else if(uncertain.kind==NativeSessionAuthority.Kind.UNAUTHORIZED)unknown="revoked";
            else if(uncertain.kind==NativeSessionAuthority.Kind.STALE)unknown="stale";
        }catch(Exception ignored){}
        synchronized(this){
            if(epoch!=statusEpoch||!current.getAsBoolean())return new NativeBootstrap.ReadResult("stale",-1);
            if(fresh==null){markUnverified();return new NativeBootstrap.ReadResult(unknown,-1);}
            baseline=fresh;verified=true;expiresAt=clock.millis()+60_000L;locallyExited=false;
            return read;
        }
    }
    static final class SettingsEdit {
        final NativeSessionAuthority.LocalEditScope scope;final String epoch;
        boolean used;
        SettingsEdit(NativeSessionAuthority.LocalEditScope scope,String epoch){this.scope=scope;this.epoch=epoch;}
    }
    NativeMealTwoSlots.NativeConfirmation mealEditor()throws Exception{
        return meals.captureNativeConfirmation(documentOwner());
    }
    NativeMealTwoSlots.NativeConfirmation mealEditor(String id)throws Exception{
        return id==null?meals.captureNativeNewMealConfirmation(documentOwner()):mealEditor();
    }
    SettingsEdit settingsEditor()throws Exception{
        final String owner=documentOwner(),epoch=meals.restoreEpoch();
        if(owner==null||epoch==null)throw new NativeSessionAuthority.Failure(NativeSessionAuthority.Kind.STALE);
        return new SettingsEdit(auth.captureLocalEditScope(owner),epoch);
    }
    JSONObject currentRecord(String id)throws Exception{
        synchronized(journal){
            if(!journal.data.isFile())return new JSONObject();
            JSONObject d=Journal.check(new JSONObject(Journal.text(Journal.read(journal.data))));
            if(id==null)return d;
            JSONArray rows=d.getJSONArray("meals");JSONObject result=null;
            for(int i=0;i<rows.length();i++){
                JSONObject row=rows.getJSONObject(i);
                if(id.equals(row.optString("id"))){
                    if(result!=null)throw new IOException("本机记录需核对");
                    result=row;
                }
            }
            if(result==null)throw new IOException("记录已失效");
            return result;
        }
    }
    static final class RecordEdit {
        final NativeMealTwoSlots.NativeConfirmation confirm;
        final byte[] before;
        final String table,day,id,selected;
        final Map<String,Object> seed;
        RecordEdit(NativeMealTwoSlots.NativeConfirmation confirm,byte[] before,String table,String day,String id,String selected,Map<String,Object> seed){
            this.confirm=confirm;this.before=before;this.table=table;this.day=day;this.id=id;this.selected=selected;
            this.seed=Collections.unmodifiableMap(seed);
        }
    }
    private static boolean recordId(Object value){return value instanceof String&&((String)value).matches("[a-fA-F0-9]{8}(?:-[a-fA-F0-9]{4}){3}-[a-fA-F0-9]{12}");}
    RecordEdit recordEditor(String kind,String day,String locator)throws Exception{
        return recordEditor(kind,day,locator,null);
    }
    RecordEdit recordEditor(String kind,String day,String locator,Map<String,Object> builtin)throws Exception{
        boolean exerciseEdit="exercise".equals(kind)&&locator!=null&&locator.startsWith("edit:")&&recordId(locator.substring(5));
        boolean fromBuiltin="exercise".equals(kind)&&NativeBuiltinExercise.locator(locator)&&builtin!=null;
        if(builtin!=null&&!fromBuiltin)throw new IOException("请选择有效的运动。");
        String table="exercise".equals(kind)?"exercises":"weight".equals(kind)?"weights":"customFood".equals(kind)?"customFoods":"customExercise".equals(kind)?"customExercises":"feedText".equals(kind)?"feed":null;
        if(table==null||day==null||!day.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")||LocalDate.parse(day).getYear()<1||
            locator!=null&&(!("exercises".equals(table)||SevenRecordProjection.manualTemplate(table))||!recordId(locator)&&!fromBuiltin&&!exerciseEdit))throw new IOException("记录入口需核对");
        if("feed".equals(table)&&!day.equals(clock.instant().atOffset(ZoneOffset.ofHours(8)).toLocalDate().toString()))
            throw new IOException("日期已变，请重新打开动态编辑。");
        NativeMealTwoSlots.NativeConfirmation scope="exercises".equals(table)?
            meals.captureNativeNewExerciseConfirmation(documentOwner()):mealEditor();
        synchronized(journal){
            if(!journal.readyForExplicitMeal())return null;
            byte[] bytes=journal.data.isFile()?Journal.read(journal.data):null;
            if(bytes==null&&(!"exercises".equals(table)||!meals.primary.vacantExerciseProof(documentOwner())))return null;
            Map<String,Object> raw=bytes==null?NativeMealJournal.vacantExerciseDocument():R1Json.object(bytes),seed=new LinkedHashMap<>();
            String stable=UUID.randomUUID().toString();
            if(!(raw.get(table) instanceof List)&&!(SevenRecordProjection.optionalAddTable(table)&&locator==null&&!raw.containsKey(table)))return null;
            if("feed".equals(table)){
                Object kg=latestFeedWeight(raw,day);
                if(kg!=null)seed.put("kg",kg);
            }else if("weights".equals(table)){
                Map<String,Object> existing=null;
                for(Object item:(List<?>)raw.get(table)){
                    if(!(item instanceof Map))throw new IOException("体重记录需核对");
                    Map<String,Object> row=R1Json.map(item);
                    if(day.equals(row.get("date"))){
                        if(existing!=null)throw new IOException("这一天有多条体重，请先核对。");
                        existing=row;
                    }
                }
                if(existing!=null){
                    if(!recordId(existing.get("id")))return null;
                    stable=(String)existing.get("id");seed.putAll(existing);
                }
            }else if(exerciseEdit){
                stable=locator.substring(5);
                Map<String,Object> existing=NativeRecordGate.rawRow(raw,table,stable);
                if(existing==null||!day.equals(existing.get("date")))return null;
                seed.putAll(existing);
            }else if(fromBuiltin){
                seed.put("n",builtin.get("n"));seed.put("kcalPerHour",NativeBuiltinExercise.rate(builtin,raw,
                    clock.instant().atOffset(ZoneOffset.ofHours(8)).toLocalDate().toString()));
            }else if(locator!=null){
                final String sourceTable=SevenRecordProjection.manualTemplate(table)?table:"customExercises";
                if(!(raw.get(sourceTable) instanceof List))return null;
                Map<String,Object> match=null;
                for(Object item:(List<?>)raw.get(sourceTable)){
                    if(!(item instanceof Map))throw new IOException("运动模板需核对");
                    Map<String,Object> row=R1Json.map(item);
                    if(locator.equalsIgnoreCase(String.valueOf(row.get("id")))){
                        if(match!=null||!locator.equals(row.get("id")))throw new IOException("运动模板需核对");
                        match=row;
                    }
                }
                if(match==null)return null;
                if(!NativeRecordGate.strictMarks(raw,sourceTable,locator))throw new IOException("模板已失效");
                if(SevenRecordProjection.manualTemplate(table))stable=locator;
                seed.putAll(match);
            }
            if(!NativeRecordGate.strictMarks(raw,table,stable))throw new IOException("这条记录需核对");
            return new RecordEdit(scope,bytes,table,day,stable,locator,seed);
        }
    }
    private static java.math.BigDecimal field(Object value,int minimum,int maximum,String label)throws IOException{
        try{
            java.math.BigDecimal n=new java.math.BigDecimal(value.toString());
            if(n.precision()>16||Math.abs(n.scale())>12||n.compareTo(java.math.BigDecimal.valueOf(minimum))<0||
              n.compareTo(java.math.BigDecimal.valueOf(maximum))>0)throw new IllegalArgumentException();
            return n;
        }catch(Exception error){throw new IOException("请填写有效的"+label+"。");}
    }
    private static final java.math.RoundingMode HALF_UP=java.math.RoundingMode.HALF_UP;
    static final class RecordValues {
        final Map<String,Object> row,template;
        RecordValues(Map<String,Object> row,Map<String,Object> template){this.row=row;this.template=template;}
    }
    RecordValues recordValues(RecordEdit edit,Map<String,String> input)throws Exception{
        if(SevenRecordProjection.manualTemplate(edit.table))return manualTemplateValues(edit,input);
        if("feed".equals(edit.table))return feedValues(edit,input);
        Map<String,Object> row=new LinkedHashMap<>();row.put("date",edit.day);
        if("weights".equals(edit.table)){
            // Same decimal value; avoid meaningless trailing zeros producing a
            // different JSON number spelling from normal R1 serialization.
            java.math.BigDecimal kg=field(input.get("kg"),20,400,"体重").setScale(2,HALF_UP);
            row.put("kg",new java.math.BigDecimal(kg.stripTrailingZeros().toPlainString()));
            return new RecordValues(row,null);
        }
        if(edit.selected!=null&&edit.selected.startsWith("edit:")){
            row.putAll(SevenRecordProjection.businessRow("exercises",edit.seed));row.remove("id");
            String given=input.get("name");
            if(given==null||given.trim().isEmpty()||given.length()>240)throw new IOException("请填写运动名称。");
            row.put("name",given.trim());
            if(row.containsKey("minutes"))row.put("minutes",field(input.get("amount"),1,1440,"运动分钟"));
            else row.put("qty",field(input.get("amount"),1,100000,"完成数量"));
            row.put("kcal",field(input.get("kcal"),0,100000,"本次消耗"));
            return new RecordValues(row,null);
        }
        Object name=edit.selected!=null?edit.seed.get("n"):input.get("name");
        if(!(name instanceof String)||((String)name).trim().isEmpty()||((String)name).length()>240)throw new IOException("请填写运动名称。");
        row.put("name",((String)name).trim());
        boolean units=edit.selected!=null?edit.seed.containsKey("unit"):"unit".equals(input.get("mode"));
        Map<String,Object> template=edit.selected==null?new LinkedHashMap<>():null;
        if(template!=null)template.put("n",row.get("name"));
        if(units){
            Object unit=edit.selected!=null?edit.seed.get("unit"):input.get("unit");
            if(!(unit instanceof String)||((String)unit).trim().isEmpty()||((String)unit).length()>32)throw new IOException("请填写有效的运动单位。");
            java.math.BigDecimal per=field(edit.selected!=null?edit.seed.get("per"):input.get("per"),1,100000,"动作计量"),
                kcal=field(edit.selected!=null?edit.seed.get("kcalPer"):input.get("kcalPer"),0,100000,"每份消耗"),
                qty=field(input.get("qty"),1,100000,"完成数量");
            if(kcal.signum()<=0)throw new IOException("每份消耗应大于零。");
            row.put("qty",qty);row.put("unit",unit);
            row.put("kcal",kcal.multiply(qty).divide(per,0,HALF_UP));
            if(template!=null){template.put("unit",unit);template.put("per",per);template.put("kcalPer",kcal);}
        }else{
            java.math.BigDecimal rate=field(edit.selected!=null?edit.seed.get("kcalPerHour"):input.get("kcalPerHour"),0,100000,"每小时消耗"),
                mins=field(input.get("minutes"),1,1440,"运动分钟");
            if(rate.signum()<=0)throw new IOException("每小时消耗应大于零。");
            row.put("minutes",mins);row.put("unit","分钟");
            String override=NativeBuiltinExercise.locator(edit.selected)?input.get("overrideKcal"):null;
            row.put("kcal",override==null||override.trim().isEmpty()?rate.multiply(mins).divide(java.math.BigDecimal.valueOf(60),0,HALF_UP):
                field(override,0,100000,"本次消耗"));
            if(template!=null)template.put("kcalPerHour",rate);
        }
        return new RecordValues(row,template);
    }
    private static Object latestFeedWeight(Map<String,Object> raw,String today){
        if(!(raw.get("weights") instanceof List))return null;
        String last=null;Object latest=null;boolean unique=false;
        for(Object item:(List<?>)raw.get("weights")){
            if(!(item instanceof Map))return null;
            Map<String,Object> row=R1Json.map(item);
            Object date=row.get("date");
            if(!(date instanceof String)||!((String)date).matches("[0-9]{4}-[0-9]{2}-[0-9]{2}"))return null;
            try{if(LocalDate.parse((String)date).getYear()<1)return null;}catch(RuntimeException bad){return null;}
            if(((String)date).compareTo(today)>0)continue;
            if(last!=null&&last.compareTo((String)date)>0)continue;
            if(date.equals(last)){unique=false;continue;}
            last=(String)date;latest=row.get("kg");unique=true;
        }
        if(!unique||!(latest instanceof Number))return null;
        try{return field(latest,20,400,"体重");}catch(IOException invalid){return null;}
    }
    private RecordValues feedValues(RecordEdit edit,Map<String,String> input)throws IOException{
        if(!Arrays.asList("text","withWeight").containsAll(input.keySet()))throw new IOException("该入口只接受文字。");
        java.time.Instant now=clock.instant();
        if(!edit.day.equals(now.atOffset(ZoneOffset.ofHours(8)).toLocalDate().toString()))
            throw new IOException("日期已变，请重新打开动态编辑。");
        String text=input.get("text");
        if(text==null||text.trim().isEmpty()||text.trim().length()>2048||
            java.util.regex.Pattern.compile("(?i)(?:content|file):/{1,3}").matcher(text).find())
            throw new IOException("请输入不超过 2048 字的纯文字；本机文件和图片请走本机图文。");
        boolean include="true".equals(input.get("withWeight"));
        if(include&&!edit.seed.containsKey("kg"))throw new IOException("没有可核对的体重，请只保存文字。");
        Map<String,Object> row=new LinkedHashMap<>();
        row.put("text",text.trim());row.put("ts",now.toEpochMilli());
        row.put("kg",include?edit.seed.get("kg"):null);
        return new RecordValues(row,null);
    }
    // Round new entries as before, without changing the value of a field
    // merely because the user reopened the form to rename a template.
    private static java.math.BigDecimal templateAmount(RecordEdit edit,String key,java.math.BigDecimal parsed){
        Object prior=edit.seed.get(key);
        if(edit.selected!=null&&prior instanceof Number&&parsed.compareTo(new java.math.BigDecimal(prior.toString()))==0)
            return parsed;
        return parsed.setScale(0,HALF_UP);
    }
    // Only called with values from the native form; the renderer can provide a locator, never values.
    private RecordValues manualTemplateValues(RecordEdit edit,Map<String,String> input)throws IOException{
        final boolean food="customFoods".equals(edit.table);
        Map<String,Object> row=new LinkedHashMap<>();
        String name=input.get("n");
        if(name==null||name.trim().isEmpty()||name.trim().length()>240)throw new IOException("请填写模板名称。");
        row.put("n",name.trim());
        if(food){
            if(!Arrays.asList("n","k","c","f","p","g").containsAll(input.keySet()))throw new IOException("此入口不修改照片或其他字段。");
            row.put("k",templateAmount(edit,"k",field(input.get("k"),0,100000,"热量")));
            for(String fieldName:Arrays.asList("c","f","p","g")){
                String value=input.get(fieldName);
                boolean grams="g".equals(fieldName);
                if(edit.selected!=null&&(value==null||value.trim().isEmpty())){
                    if(edit.seed.containsKey(fieldName))row.put(fieldName,edit.seed.get(fieldName));
                    continue;
                }
                java.math.BigDecimal parsed=field(value,grams?1:0,100000,grams?"每份克重":"营养值");
                row.put(fieldName,grams?templateAmount(edit,"g",parsed):parsed);
            }
        }else{
            if(!Arrays.asList("n","mode","kcalPerHour","per","kcalPer","unit").containsAll(input.keySet()))throw new IOException("此入口只修改运动模板。");
            String mode=input.get("mode");
            int chosen="time".equals(mode)?1:"unit".equals(mode)?2:0;
            if(chosen==0||edit.selected!=null&&SevenRecordProjection.mode(edit.seed)!=chosen)
                throw new IOException("此入口不切换旧模板的计量方式。");
            if(chosen==1){
                row.put("kcalPerHour",templateAmount(edit,"kcalPerHour",field(input.get("kcalPerHour"),1,100000,"每小时消耗")));
            }else{
                String unit=input.get("unit");
                if(unit==null||unit.trim().isEmpty()||unit.trim().length()>32)throw new IOException("请填写有效的运动单位。");
                row.put("unit",unit.trim());row.put("per",field(input.get("per"),1,100000,"每份数量"));
                java.math.BigDecimal kcal=field(input.get("kcalPer"),0,100000,"每份消耗");
                if(kcal.signum()<=0)throw new IOException("每份消耗应大于零。");
                row.put("kcalPer",kcal);
            }
        }
        return new RecordValues(row,null);
    }
    String confirmFavoriteEntry(NativeFavoriteEntry entry,NativeFavoriteEntry.Choice expected,
                                java.util.function.BooleanSupplier click,java.util.function.BooleanSupplier window)throws Exception{
        String owner=documentOwner();
        if(owner==null||!click.getAsBoolean()||!window.getAsBoolean()||lifecycle!=expected.scope.activity)return "stale";
        NativeMealTwoSlots.NativeConfirmation confirm=meals.captureNativeConfirmation(owner);
        return meals.withNativeFavoriteWindow(confirm,click,()->{
            NativeFavoriteEntry.Choice checked=entry.project(expected.index,owner,meals.restoreEpoch(),lifecycle,expected.scope.attachment);
            if(!expected.same(checked)||!click.getAsBoolean()||!window.getAsBoolean())return "stale";
            FavoriteStringTicket.Ticket proof=entry.ticket(checked);
            if(proof==null||!checked.key.equals(proof.naturalKey()))return "localReview";
            if(checked.selected){
                String result=meals.hideFavorite(confirm,proof,checked.scope);
                FavoriteAnchor previous=favoriteAnchor.get();
                if(result.startsWith("localHidden")&&previous!=null&&previous.key.equals(checked.key))
                    favoriteAnchor.compareAndSet(previous,null); // never treat this cancellation as a new reconciliation grant
                return result;
            }
            ConfirmedForegroundBase.LocalWriteWitness witness=null;
            try{witness=receives.pinScopedFavorite(proof,checked.scope);}
            catch(Exception noOldAnchor){/* The safe local/remote append path remains available. */}
            NativeMealJournal.LocalSave saved=meals.confirmFavorite(confirm,proof,checked.scope);
            if(witness!=null&&saved.newFavoriteOperation!=null&&window.getAsBoolean())
                favoriteAnchor.set(new FavoriteAnchor(saved.newFavoriteOperation,checked.key,witness,checked.scope.activity,window));
            return saved.code;
        });
    }
    void protectPendingRecordRemovals(Map<String,Object> next)throws Exception{
        String stable=documentOwner(),epoch=meals.restoreEpoch();
        if(stable!=null&&epoch!=null)for(String table:Arrays.asList("exercises","weights","customFoods"))
            meals.recordOutbox(table).protectPendingRemovals(stable,epoch,next);
    }
    NativeMealJournal.LocalSave deleteExercise(String day,String id)throws Exception{
        return deleteRecord("exercises",day,id);
    }
    NativeMealJournal.LocalSave deleteRecord(String table,String label,String id)throws Exception{
        final String stable=documentOwner(),epoch=meals.restoreEpoch();
        final NativeExerciseOutbox lane=meals.recordOutbox(table);
        if(stable==null||epoch==null||lane==null||!NativeMealDeletions.validId(id)||label==null||label.trim().isEmpty()||
           (!"customFoods".equals(table)&&!LocalDate.parse(label).toString().equals(label)))
            return new NativeMealJournal.LocalSave("localReview",null);
        NativeSessionAuthority.LocalEditScope scope=auth.captureLocalEditScope(stable);
        NativeMealJournal.LocalSave[] result={null}; Exception[] failure={null};
        auth.commitLocalEdit(scope,()->{
            synchronized(journal){try{
                if(stable.equals(documentOwner())&&epoch.equals(meals.restoreEpoch())&&
                   !meals.primary.holdsRecord(stable,table,id)&&!meals.overflow.holdsRecord(stable,table,id))
                    result[0]=lane.remove(stable,epoch,label,id);
            }catch(Exception e){failure[0]=e;}}
        });
        if(failure[0]!=null)throw failure[0];
        return result[0]==null?new NativeMealJournal.LocalSave("localReview",null):result[0];
    }
    NativeMealJournal.LocalSave saveRecord(RecordEdit edit,RecordValues typed)throws Exception{
        ConfirmedForegroundBase.LocalWriteWitness witness=null;
        if(("weights".equals(edit.table)||"feed".equals(edit.table))&&typed.template==null||
           "exercises".equals(edit.table)&&typed.template!=null)
            try{witness=receives.pinScopedRecord(documentOwner(),edit.before,edit.table,edit.id,typed.row,typed.template);}
            catch(Exception cannotPin){/* explicit local save remains available */}
        NativeMealJournal.LocalSave local=meals.confirmTyped(edit.confirm,edit.table,edit.before,edit.id,typed.row,typed.template);
        if(witness!=null&&"localPending".equals(local.code)&&!local.templateNeedsReview)
            try{if(receives.attestScopedTemplate(witness))scopedAnchor.set(witness);}
            catch(Exception unavailable){/* record is already safely saved; leave unknown diff unanchored */}
        return local;
    }
    NativeMealJournal.LocalSave saveMeal(NativeMealTwoSlots.NativeConfirmation chosen,String id,Map<String,Object> entry)throws Exception{
        if(id!=null&&deletes.holds(id))return new NativeMealJournal.LocalSave("busy",null);
        byte[] before;
        synchronized(journal){before=journal.data.isFile()?Journal.read(journal.data):null;}
        String owner=documentOwner(),epoch=meals.restoreEpoch();
        if(id==null&&!entry.containsKey("ts")){
            entry=new LinkedHashMap<>(entry);
            entry.put("ts",clock.millis());
        }
        NativeMealJournal.LocalSave saved=meals.confirmNative(chosen,id,entry);
        // A new manual meal may also have created or updated a template
        // in the same disk transaction. Stage it before the first send.
        if(id==null&&owner!=null&&epoch!=null&&"localPending".equals(saved.code)&&!saved.templateNeedsReview)
            adoptStrandedRecords(()->epoch.equals(meals.restoreEpoch())&&owner.equals(documentOwner()));
        if(before!=null&&"localPending".equals(saved.code)){
            try{settings.preserveAfterQuickMeal(before,Journal.read(journal.data));}
            catch(Exception stale){/* never retire a draft just because its proof is stale */}
        }
        return saved;
    }
    private void settleScopedAnchor(java.util.function.BooleanSupplier live){settleScopedAnchor(live,false);}
    private void settleScopedAnchor(java.util.function.BooleanSupplier live,boolean quickReceipt){
        FavoriteAnchor favorite=favoriteAnchor.get();
        if(favorite!=null&&favorite.confirmed){
            java.util.function.BooleanSupplier exact=()->favoriteAnchor.get()==favorite&&favorite.activity==lifecycle&&
                !locallyExited&&favorite.window.getAsBoolean()&&live.getAsBoolean();
            try{if(exact.getAsBoolean()&&receives.recheckScopedWrite(favorite.witness,transport,exact))
                favoriteAnchor.compareAndSet(favorite,null);}
            catch(Exception unproved){/* An exact confirmed append still does not prove a current global base. */}
        }
        ConfirmedForegroundBase.LocalWriteWitness witness=scopedAnchor.get();
        if(live.getAsBoolean()){
            try{receives.recheckExactMeals(documentOwner(),transport,live,this::nativeNotice);}
            catch(Exception stale){/* unauthenticated or superseded read */}
        }
        if(witness==null||!live.getAsBoolean())return;
        try{if(receives.recheckScopedWrite(witness,transport,live))scopedAnchor.compareAndSet(witness,null);}
        catch(Exception unavailable){/* do not modify the diary or the true write/receipt outcome */}
    }
    NativeRecordGate.Outcome syncExactRecord(String table,String id,BooleanSupplier live)throws Exception{
        final String owner=documentOwner(),epoch=meals.restoreEpoch();
        final long entered=lifecycle;
        if(owner==null||epoch==null||!transportUsable()||id==null)return NativeRecordGate.Outcome.OFFLINE;
        BooleanSupplier same=()->live.getAsBoolean()&&entered==lifecycle&&transportUsable()&&
            owner.equals(documentOwner())&&epoch.equals(meals.restoreEpoch());
        NativeRecordGate.Outcome selected="exercises".equals(table)?meals.exerciseOutbox.send(owner,epoch,id,0,same):
            meals.sendExact(owner,table,id,0,same);
        if(selected==NativeRecordGate.Outcome.APPLIED_CLOUD||selected==NativeRecordGate.Outcome.ALREADY_VISIBLE)
            settleScopedAnchor(same);
        return selected;
    }
    NativeRecordGate.Outcome syncNativeMealOnly()throws Exception{
        final long activeWindow=lifecycle;
        return syncNativeMealOnly(()->activeWindow==lifecycle&&!locallyExited);
    }
    NativeRecordGate.Outcome syncNativeMealOnly(java.util.function.BooleanSupplier live)throws Exception{
        final String owner=documentOwner();
        if(owner==null)return NativeRecordGate.Outcome.KIND_UNSUPPORTED;
        OldMealReadback.Outcome old=meals.inspectOldOnly(owner);
        if(old==OldMealReadback.Outcome.REVIEW||old==OldMealReadback.Outcome.STALE)return NativeRecordGate.Outcome.REVIEW;
        NativeRecordGate.Outcome first=meals.sendPrimary(0);
        NativeRecordGate.Outcome selected=first!=NativeRecordGate.Outcome.KIND_UNSUPPORTED?first:meals.sendOverflow(0);
        if(selected==NativeRecordGate.Outcome.KIND_UNSUPPORTED&&quick.pending()&&recordSlotsClear())selected=quick.drain(owner,0,live);
        if(selected==NativeRecordGate.Outcome.APPLIED_CLOUD||selected==NativeRecordGate.Outcome.ALREADY_VISIBLE||
           selected==NativeRecordGate.Outcome.REVIEW&&quick.pending()||old==OldMealReadback.Outcome.MATCH_OBSERVED)settleScopedAnchor(live);
        return selected;
    }
    NativeSettingsJournal.Local saveProfileAndBudget(SettingsEdit edit,Map<String,Object> delta,Set<String> resets,
                                                     LocalDate viewedDay)throws Exception{
        return saveProfileAndBudget(edit,delta,resets,viewedDay,()->true);
    }
    NativeSettingsJournal.Local saveProfileAndBudget(SettingsEdit edit,Map<String,Object> delta,Set<String> resets,
                                    LocalDate viewedDay,java.util.function.BooleanSupplier window)throws Exception{
        final NativeSettingsJournal.Local[] out={null};final Exception[] error={null};
        auth.commitLocalEdit(edit.scope,()->{
            synchronized(journal){
                try{out[0]=saveProfileUnderAuthority(edit,delta,resets,viewedDay,window);}
                catch(Exception failure){error[0]=failure;}
            }
        });
        if(error[0]!=null)throw error[0];return out[0];
    }
    private NativeSettingsJournal.Local saveProfileUnderAuthority(SettingsEdit edit,Map<String,Object> delta,Set<String> resets,
                                                                  LocalDate viewedDay,java.util.function.BooleanSupplier window)throws Exception{
        if(!window.getAsBoolean()||edit.used||!edit.epoch.equals(meals.restoreEpoch())||!edit.scope.documentOwner.equals(documentOwner()))
            throw new NativeSessionAuthority.Failure(NativeSessionAuthority.Kind.STALE);
        final java.time.Instant attempt=clock.instant();
        final LocalDate now=attempt.atOffset(ZoneOffset.ofHours(8)).toLocalDate();
        NativeProfileFields.validate(delta,resets,now);
        if(transportKnownOffline()||baseline==null||!active()||settings.hasPending()){
            final long entered=lifecycle;
            NativeSettingsJournal.Local stage=offlineSettings.save(edit.scope.documentOwner,edit.epoch,delta,resets,viewedDay,
                ()->entered>=0&&entered==lifecycle&&window.getAsBoolean());
            edit.used=true;
            if(stage!=null)return stage;
            return new NativeSettingsJournal.Local(settings.localExplicitOnly(edit.scope.documentOwner,delta,resets,null,null),null);
        }
        final NativeSettingsGate.Baseline fresh=baseline;
        if(fresh==null||!fresh.lease.owner.equals(edit.scope.documentOwner)||!active())
            return saveSetting(edit,delta,resets,null,null);
        final Map<String,Object> cloud=fresh.raw.data();
        final Map<String,Object> existing;
        synchronized(journal){
            existing=journal.data.isFile()?R1Json.object(Journal.read(journal.data)):null;
        }
        GoalTodaySnapshot.Result fromCloud=projectBudget(edit.scope.documentOwner,fresh.lease.owner,attempt,cloud,delta,resets);
        GoalTodaySnapshot.Result fromLocal=projectBudget(edit.scope.documentOwner,fresh.lease.owner,attempt,existing,delta,resets);
        // Do not strand explicit resets on a sparse profile. The server
        // accepts a field-only PATCH. No inferred goal or defaults are sent.
        if(fromCloud.state==GoalTodaySnapshot.State.REVIEW&&fromLocal.state==fromCloud.state&&now.equals(viewedDay)&&
           VerifiedOfflineSettings.sameProfileTargets(cloud,existing,delta,resets))
            return saveSetting(edit,delta,resets,null,null);
        if(fromCloud.state!=fromLocal.state||fromCloud.state==GoalTodaySnapshot.State.REVIEW||
            fromCloud.state==GoalTodaySnapshot.State.READY&&(!now.equals(viewedDay)||
               !NativeSettingsGate.eq(fromCloud.value,fromLocal.value))){
            return localBudgetReview(edit,delta,resets);
        }
        return saveSetting(edit,delta,resets,fromCloud.state==GoalTodaySnapshot.State.READY?now:null,fromCloud.value);
    }
    @SuppressWarnings("unchecked")
    private GoalTodaySnapshot.Result projectBudget(String owner,String verified,java.time.Instant now,Map<String,Object> data,
                                                   Map<String,Object> delta,Set<String> resets){
        Map<String,Object> profile=data!=null&&data.get("profile") instanceof Map?R1Json.map(data.get("profile")):null;
        List<?> weights=data!=null&&data.get("weights") instanceof List?(List<?>)data.get("weights"):null;
        return GoalTodaySnapshot.derive(owner,verified,true,now,profile,weights,data==null?null:data.get("goalHistory"),
            data!=null&&data.containsKey("goalHistory"),delta,resets);
    }
    private NativeSettingsJournal.Local localBudgetReview(SettingsEdit edit,Map<String,Object> delta,Set<String> resets)throws Exception{
        final NativeSettingsJournal.Local[] result={null};final Exception[] failure={null};
        auth.commitLocalEdit(edit.scope,()->{
            try{
                if(edit.used||!edit.epoch.equals(meals.restoreEpoch())||!edit.scope.documentOwner.equals(documentOwner()))
                    throw new NativeSessionAuthority.Failure(NativeSessionAuthority.Kind.STALE);
                edit.used=true;
                String local=settings.localExplicitOnly(edit.scope.documentOwner,delta,resets,null,null);
                result[0]=new NativeSettingsJournal.Local("localSettingsUnqueued".equals(local)?"localSettingsBudgetReview":local,null);
            }catch(Exception e){failure[0]=e;}
        });
        if(failure[0]!=null)throw failure[0];return result[0];
    }
    NativeSettingsJournal.Local saveSetting(SettingsEdit edit,Map<String,Object> delta,Set<String> resets,LocalDate today,
                                            Map<String,Object> goals)throws Exception{
        final NativeSettingsJournal.Local[] result={null};
        final Exception[] error={null};
        auth.commitLocalEdit(edit.scope,()->{
            try{
                if(edit.used||!edit.epoch.equals(meals.restoreEpoch())||!edit.scope.documentOwner.equals(documentOwner()))
                    throw new NativeSessionAuthority.Failure(NativeSessionAuthority.Kind.STALE);
                edit.used=true;
                if(today!=null&&!today.equals(clock.instant().atOffset(ZoneOffset.ofHours(8)).toLocalDate())){
                    result[0]=new NativeSettingsJournal.Local("goalDateNotEditable",null);
                    return;
                }
                NativeSettingsGate.Baseline safe=baseline;
                if(safe==null||!safe.lease.owner.equals(edit.scope.documentOwner)||!active()){
                    result[0]=new NativeSettingsJournal.Local(settings.localExplicitOnly(edit.scope.documentOwner,delta,resets,today,goals),null);
                    return;
                }
                result[0]=settings.stageExplicit(settingsGate,safe,delta,resets,today,goals);
                if("previousSettingsPending".equals(result[0].code))
                    result[0]=new NativeSettingsJournal.Local(settings.localExplicitOnly(edit.scope.documentOwner,delta,resets,today,goals),null);
            }catch(Exception failed){error[0]=failed;}
        });
        if(error[0]!=null)throw error[0];
        return result[0];
    }
    NativeSettingsGate.Status sendPendingSettings(java.util.function.BooleanSupplier window)throws Exception{
        String owner=documentOwner(),epoch=meals.restoreEpoch();
        if(owner==null||epoch==null)return NativeSettingsGate.Status.STALE;
        return settings.resume(settingsGate,owner,epoch,0,()->window.getAsBoolean()&&transportUsable()&&
            owner.equals(documentOwner())&&epoch.equals(meals.restoreEpoch()));
    }
    NativeSettingsGate.Status syncNativeSettingOnly(NativeSettingsGate.Ticket ticket)throws Exception{
        if(ticket==null)return NativeSettingsGate.Status.REVIEW;
        final NativeSettingsGate.Status status=settingsGate.submit(ticket);
        if(status==NativeSettingsGate.Status.ACK||status==NativeSettingsGate.Status.CLOUD_MATCH)
            {
                settings.settleVerified(ticket,status);
                final long original=lifecycle;
                settleScopedAnchor(()->original>=0&&lifecycle==original&&!locallyExited&&transportUsable());
            }
        return status;
    }
    void restoreThroughNative(NativeMealTwoSlots.Restoration restore)throws Exception{
        // Do not mutate the journal or either pending sidecar in the test
        // editor when any experiment still has an unresolved write.
        synchronized(journal){
            if(settings.hasPending()||quick.pending()||deletes.holds(null)||meals.exerciseOutbox.pending(documentOwner(),meals.restoreEpoch())||
                meals.weightOutbox.pending(documentOwner(),meals.restoreEpoch())||meals.foodOutbox.pending(documentOwner(),meals.restoreEpoch())||
                !"noPending".equals(meals.primary.pendingState())||
                !"noPending".equals(meals.overflow.pendingState()))
                throw new IOException("仍有待核对的同步记录。当前联测入口未开始恢复。");

            markUnverified();
            scopedAnchor.set(null);favoriteAnchor.set(null);
            receives.background();
            meals.restoreThroughNativeFixture(restore);
        }
    }
    NativeBootstrap.Outcome logout(){
        scopedDeleteReview.invalidate();
        lifecycle=-1;scopedAnchor.set(null);favoriteAnchor.set(null);receives.background();invalidateOutgoing();runner.invalidateBinding();
        markUnverified();locallyExited=true;
        return boot.logout();
    }
}
