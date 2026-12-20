package cn.lean.journal;

import org.json.JSONObject;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.time.*;

/** Private, scoped first-pull proof and narrow native receiver. Not a general import/merge API. */
final class ConfirmedForegroundBase implements AndroidR1Foreground.TimedReceiver {
    private static final int LIMIT=48*1024*1024;
    private static final List<String> HOLDS=Arrays.asList("lean-explicit-meal-v1.json","lean-explicit-meal-overflow-v1.json",
        "lean-explicit-settings-v1.json","lean-formal-sync-v2.json","lean-formal-session-v2.enc");
    interface CleanEditFence {
        /**
         * A real native edit gate must atomically exclude both renderer drafting
         * and save-in-flight until commit finishes. The caller must not expose
         * this to arbitrary JS or represent unverified idle as true.
         */
        AndroidR1Foreground.Notice whileClean(AndroidR1Foreground.Binding scope,CleanCommit commit)throws Exception;
    }
    interface CleanCommit { AndroidR1Foreground.Notice apply() throws Exception; }
    static final class Adoption {
        final NativeBootstrap.Outcome result;
        final boolean baselineSaved;
        Adoption(NativeBootstrap.Outcome result,boolean saved){this.result=result;this.baselineSaved=saved;}
    }
    private static final class Head {
        final long revision;
        final Map<String,Object> raw;
        final LocalExerciseTemplateProof localOnly;
        Head(long revision,Map<String,Object> raw){this(revision,raw,null);}
        Head(long revision,Map<String,Object> raw,LocalExerciseTemplateProof proof){
            this.revision=revision;this.raw=raw;this.localOnly=proof;
        }
    }

    private final Journal journal;
    private final JournalFirstPullStore owners;
    private final NativeMealJournal epochSource;
    private final File metadata;
    private final SessionSignOutFence.DirectorySync durable;
    private final CleanEditFence clean;
    private final Clock clock;
    ConfirmedForegroundBase(Journal journal,File metadata,SessionSignOutFence.DirectorySync durable,CleanEditFence clean){
        this(journal,metadata,durable,clean,Clock.systemUTC());
    }
    ConfirmedForegroundBase(Journal journal,File metadata,SessionSignOutFence.DirectorySync durable,CleanEditFence clean,Clock clock){
        this.journal=Objects.requireNonNull(journal);
        this.clock=Objects.requireNonNull(clock);this.metadata=Objects.requireNonNull(metadata);
        this.durable=Objects.requireNonNull(durable);this.clean=Objects.requireNonNull(clean);
        owners=new JournalFirstPullStore(journal,metadata);
        epochSource=new NativeMealJournal(journal,metadata,durable);
    }
    String epoch(){return epochSource.restoreEpoch();}
    // A later read may look identical even though another device changed this row twice.
    Long deletionRevision(AndroidR1Foreground.Binding scope,String table,String id,Map<String,Object> expected)throws Exception{
        synchronized(journal){
            // During a partial receive the confirmed head is frozen at the
            // conflicting ancestor, but rows that already converged live in
            // the received ancestor. A delete of such a row must version
            // against that newer ancestor or it can never upload.
            Head head=effectiveHead(scope);
            if(head==null||!(head.raw.get(table) instanceof List))return null;
            Map<String,Object> row=NativeRecordGate.rawRow(head.raw,table,id);
            if(row==null)return null;
            Map<String,Object> a=new LinkedHashMap<>(row),b=new LinkedHashMap<>(expected);
            a.remove("photo");b.remove("photo");
            if("customFoods".equals(table)){a.remove("uses");b.remove("uses");}
            return VerifiedBatch.same(a,b)?head.revision:null;
        }
    }
    boolean acceptsAuthenticatedProof(AndroidR1Foreground.Binding scope,AndroidR1Transport.Ledger fresh){
        synchronized(journal){try{
            if(!fresh.readForOwner(scope.owner)||!scope.restoreEpoch.equals(epochSource.restoreEpoch())||
                !scope.owner.equals(owners.inspect().boundOwner))return false;
            if(!abovePartialFloor(scope,fresh))return false;
            Head disk=load(scope,null);
            if(disk!=null)return fresh.revision>disk.revision||
                fresh.revision==disk.revision&&VerifiedBatch.same(disk.raw,fresh.data());
            // An absent current head is a valid bootstrap/legacy case. A
            // damaged present head is not authority to lower this owner's floor.
            return SessionSignOutFence.attributes(key(scope.owner))==null;
        }catch(Exception untrusted){return false;}}
    }
    boolean provesNewMarker(AndroidR1Foreground.Binding scope,String id,AndroidR1Transport.Ledger fresh)throws Exception{
        synchronized(journal){
            if(!sameBound(scope)||!fresh.readForOwner(scope.owner)||fresh.data()==null)return false;
            Head base=readAncestor(scope);
            return base!=null&&base.localOnly==null&&fresh.revision>base.revision&&
                !NativeMealDeletions.marked(base.raw,id)&&NativeMealDeletions.marked(fresh.data(),id)&&
                NativeMealDeletions.row(fresh.data(),id)==null&&
                VerifiedMealRemovals.prove(base.raw,base.raw,fresh.data(),fresh.revision-base.revision)!=null;
        }
    }
    // An unsent edit can be canceled with no cloud revision change. Bind
    // ONLY the exact, proven projection of our existing authenticated head.
    // Never issue transport, grant an edit, infer absence, or create a head.
    void rebindRetirement(AndroidR1Foreground.Binding scope)throws Exception{
        synchronized(journal){
            if(!sameBound(scope)||holdsRequireReview()||!journal.readyForExplicitMeal())return;
            Head active=load(scope,null);
            if(active==null||active.localOnly!=null)return;
            byte[] bytes=Journal.read(journal.data);
            if(!NativeSaveEvidence.matches(metadata,scope,bytes))return;
            Map<String,Object> disk=R1Json.object(bytes);
            boolean retain=NativeSaveEvidence.retainTemplates(active.raw,disk,active.raw);
            if(!NativeSaveEvidence.aligned(disk,active.raw,retain))return;
            persist(scope,active,digest(bytes));
        }
    }
    boolean anchorViable(AndroidR1Foreground.Binding scope){
        synchronized(journal){
            try{return !holdsRequireReview()&&(initialEmpty(scope)||sameBound(scope)&&load(scope,localHash())!=null);}
            catch(Exception bad){return false;}
        }
    }
    static final class HeadSnapshot {
        final long revision;final Map<String,Object> raw;
        HeadSnapshot(long revision,Map<String,Object> raw){this.revision=revision;this.raw=raw;}
    }
    /**
     * Read-only view of the confirmed cloud head for diffing stranded local
     * rows. During a partial receive this is the received ancestor (the
     * converged part of the newer cloud state), not the frozen head:
     * diffing against the frozen head re-adopts already-received rows as
     * stranded edits and manufactures conflicts. This never creates or
     * advances a head; a missing/damaged head returns null and the caller
     * must not guess absence from it.
     */
    HeadSnapshot confirmedHead(AndroidR1Foreground.Binding scope){
        synchronized(journal){
            try{
                if(!sameBound(scope))return null;
                Head head=effectiveHead(scope);
                if(head!=null)return new HeadSnapshot(head.revision,head.raw);
                // Confirmed-empty binding: the marker alone proves the cloud
                // was empty for this owner/epoch. Local rows added since are
                // exactly the stranded rows the diff exists to find, so the
                // evidence-match requirement of readAncestor must not hide
                // them. The gate still re-reads the cloud before writing.
                if(SessionSignOutFence.attributes(key(scope.owner))==null&&
                   isPlain(initialEmptyMarker(),false)&&Arrays.equals(
                       new JsonMarker(scope.owner,scope.restoreEpoch).bytes(),
                       Journal.read(Files.newInputStream(initialEmptyMarker(),LinkOption.NOFOLLOW_LINKS),256))){
                    Map<String,Object> empty=new LinkedHashMap<>();empty.put("version",3L);
                    for(String table:Arrays.asList("meals","exercises","weights","customFoods"))
                        empty.put(table,Collections.emptyList());
                    return new HeadSnapshot(0,empty);
                }
                return null;
            }catch(Exception untrusted){return null;}
        }
    }
    /**
     * The sole seed path uses the actual Authority, Bootstrap, a read permit
     * created by real /me→GET, and its exact Journal install call. Ordinary GET,
     * an existing occupied local, a boolean from callers, and empty rev0 are not seed capabilities.
     */
    Adoption firstConnection(NativeSessionAuthority authority,AndroidR1Transport wire,String username,char[] password,
                            boolean resumeBound,String expectedOwner){
        return firstConnection(authority,wire,username,password,resumeBound,expectedOwner,()->true);
    }
    Adoption firstConnection(NativeSessionAuthority authority,AndroidR1Transport wire,String username,char[] password,
                            boolean resumeBound,String expectedOwner,java.util.function.BooleanSupplier current){
        FirstCapture verified=new FirstCapture(wire);
        NativeBootstrap boot=new NativeBootstrap(authority,verified,verified);
        NativeBootstrap.Outcome out=boot.adopt(resumeBound,username,password,expectedOwner,current);
        if(!out.localRecovered||!out.vaultSaved||verified.installedHash==null||verified.session==null)
            return new Adoption(out,false);
        final boolean[] saved={false};
        try{
            NativeSessionAuthority.Lease lease=authority.lease();
            if(!lease.owner.equals(verified.session.owner)||!lease.token.equals(verified.session.token))
                return new Adoption(out,false);
            authority.apply(lease,()->{
                synchronized(journal){
                    try{
                        AndroidR1Foreground.Binding scope=new AndroidR1Foreground.Binding(lease.owner,verified.installedEpoch);
                        if(!sameBound(scope)||holdsRequireReview()||!verified.installedHash.equals(localHash()))return;
                        persist(scope,new Head(verified.proof.revision,verified.proof.data()),verified.installedHash);
                        saved[0]=true;
                    }catch(Exception failed){/* Recovery succeeded, durable compare proof did not. */}
                }
            });
        }catch(NativeSessionAuthority.Failure old){return new Adoption(out,false);}
        return new Adoption(out,saved[0]);
    }
    boolean transferFirstConnection(NativeBootstrap source,NativeBootstrap.PreparedPreview preview,
                                    NativeSessionAuthority newAuth,java.util.function.BooleanSupplier current)throws Exception{
        if(!current.getAsBoolean()||!journal.initializeVacantCloud())throw new IOException("isolated cloud area is not fresh");
        final String capturedEpoch=epochSource.restoreEpoch();
        RebuiltSync.Snapshot exact=source.transferPreview(preview,newAuth,owners,current);
        NativeSessionAuthority.Lease lease=newAuth.lease();
        final boolean[] seeded={false};
        newAuth.apply(lease,()->{
            synchronized(journal){
                try{
                    AndroidR1Foreground.Binding scope=new AndroidR1Foreground.Binding(lease.owner,capturedEpoch);
                    if(!current.getAsBoolean()||!lease.owner.equals(preview.owner())||!sameBound(scope)||
                        holdsRequireReview()||!Arrays.equals(exact.bytes(),Journal.read(journal.data)))return;
                    persist(scope,new Head(exact.revision,R1Json.object(exact.bytes())),localHash());
                    seeded[0]=true;
                }catch(Exception invalid){/* Fail closed; never mount a recovered zone without its first anchor. */}
            }
        });
        if(!seeded[0])throw new IOException("initial cloud baseline not saved");
        return true;
    }
    void seedCloudPrimaryInitial(CloudPrimaryLogin.InitialRead verified,NativeSessionAuthority target,
                                 java.util.function.BooleanSupplier current)throws Exception{
        NativeSessionAuthority.Lease lease=target.lease();
        String epoch=epochSource.restoreEpoch();
        if(epoch==null||!lease.owner.equals(verified.owner())||!current.getAsBoolean())
            throw new IOException("initial ledger proof expired");
        AndroidR1Foreground.Binding scope=new AndroidR1Foreground.Binding(lease.owner,epoch);
        byte[] bytes=verified.bytes();
        synchronized(journal){
            if(!current.getAsBoolean()||holdsRequireReview())throw new IOException("initial ledger scope changed");
            if(bytes==null){
                RebuiltSync.LocalView local=owners.inspect();
                if(verified.revision()!=0||!local.empty||!lease.owner.equals(local.boundOwner))
                    throw new IOException("initial empty ledger not confirmed");
                saveInitialEmpty(scope);
            }else{
                if(!sameBound(scope)||!Arrays.equals(bytes,Journal.read(journal.data)))
                    throw new IOException("initial owner ledger does not match");
                persist(scope,new Head(verified.revision(),R1Json.object(bytes)),localHash());
            }
        }
    }
    private Path initialEmptyMarker(){return metadata.toPath().resolve("lean-confirmed-empty-cloud-v2.json");}
    private void saveInitialEmpty(AndroidR1Foreground.Binding scope)throws Exception{
        JsonMarker marker=new JsonMarker(scope.owner,scope.restoreEpoch);
        Journal.put(initialEmptyMarker().toFile(),marker.bytes());durable.sync(metadata.toPath());
    }
    private static final class JsonMarker{
        final String owner,epoch;
        JsonMarker(String owner,String epoch){this.owner=owner;this.epoch=epoch;}
        byte[] bytes()throws IOException{
            Map<String,Object> fields=new TreeMap<>();fields.put("owner",owner);fields.put("restoreEpoch",epoch);fields.put("revision",0);
            return R1Json.bytes(fields,256);
        }
    }
    private boolean initialEmpty(AndroidR1Foreground.Binding scope){
        try{
            return scope.owner.equals(owners.boundOwnerForFavoriteView())&&scope.restoreEpoch.equals(epochSource.restoreEpoch())&&
                journal.firstPullEmpty()&&isPlain(initialEmptyMarker(),false)&&
                Arrays.equals(new JsonMarker(scope.owner,scope.restoreEpoch).bytes(),
                    Journal.read(Files.newInputStream(initialEmptyMarker(),LinkOption.NOFOLLOW_LINKS),256));
        }catch(Exception unreadable){return false;}
    }
    private final class FirstCapture implements NativeBootstrap.Local, NativeBootstrap.ReadWire {
        private final AndroidR1Transport wire;
        private NativeSessionAuthority.Session session;
        private AndroidR1Transport.Ledger proof;
        private RebuiltSync.Snapshot handoff;
        private String installedHash,installedEpoch;
        FirstCapture(AndroidR1Transport wire){this.wire=Objects.requireNonNull(wire);}
        @Override public synchronized NativeBootstrap.ReadPermit verify(NativeSessionAuthority.Session s)throws NativeSessionAuthority.Failure{
            if(session!=null)throw new NativeSessionAuthority.Failure(NativeSessionAuthority.Kind.STALE);
            final AndroidR1Transport.Verified identity;
            try{identity=wire.verify(AndroidR1Transport.fromBoundSession(s.owner,s.token,s.expires),s.owner);}
            catch(AndroidR1Transport.Failure f){throw AndroidR1Wiring.fault(f);}
            session=s;
            return new NativeBootstrap.ReadPermit(){
                private boolean consumed;
                public RebuiltSync.Identity identity(){return new RebuiltSync.Identity(identity.ownerId,identity.revision);}
                public synchronized RebuiltSync.Snapshot get(NativeSessionAuthority.Session same)throws NativeSessionAuthority.Failure{
                    if(consumed||same!=s)throw new NativeSessionAuthority.Failure(NativeSessionAuthority.Kind.STALE);
                    consumed=true;
                    try{
                        proof=wire.get(identity,identity.revision);
                        handoff=new RebuiltSync.Snapshot(proof.revision,proof.data()==null?null:R1Json.bytes(proof.data(),Journal.MAX_DOC));
                        return handoff;
                    }catch(AndroidR1Transport.Failure f){throw AndroidR1Wiring.fault(f);}
                    catch(IOException fault){throw new NativeSessionAuthority.Failure(NativeSessionAuthority.Kind.UNKNOWN);}
                }
            };
        }
        @Override public RebuiltSync.LocalView inspect()throws Exception{return owners.inspect();}
        @Override public boolean bindFirstEmpty(RebuiltSync.LocalView expected,String owner)throws Exception{
            return owners.bindFirstEmpty(expected,owner);
        }
        @Override public boolean installFirst(RebuiltSync.LocalView expected,String owner,RebuiltSync.Snapshot image)throws Exception{
            synchronized(journal){
                String epoch=epochSource.restoreEpoch();
                if(session==null||!owner.equals(session.owner)||proof==null||proof.data()==null||image!=handoff||epoch==null)
                    return false;
                if(!owners.installFirst(expected,owner,image))return false;
                // Keep install result honest if only metadata fails: seed is optional.
                try{
                    Map<String,Object> local=R1Json.object(Journal.read(journal.data));
                    if(proof.data().equals(local)&&epoch.equals(epochSource.restoreEpoch())){
                        installedEpoch=epoch;installedHash=localHash();
                    }
                }catch(Exception unreadable){installedHash=null;}
                return true;
            }
        }
    }

    @Override public AndroidR1Foreground.Notice observe(AndroidR1Foreground.Binding scope,AndroidR1Transport.Ledger remote)throws Exception{
        return observe(scope,remote,clock.instant());
    }
    @Override public AndroidR1Foreground.Notice observe(AndroidR1Foreground.Binding scope,AndroidR1Transport.Ledger remote,Instant readStarted)throws Exception{
        if(!remote.readForOwner(scope.owner))return review(remote.revision);
        AndroidR1Foreground.Notice result=clean.whileClean(scope,()->{
            synchronized(journal){
                if(initialEmpty(scope)&&!holdsRequireReview()){
                    if(remote.data()==null||remote.revision<1)return AndroidR1Foreground.Notice.of(AndroidR1Foreground.Notice.Code.CURRENT,remote.revision);
                    byte[] first=R1Json.bytes(remote.data(),Journal.MAX_DOC);
                    RebuiltSync.LocalView empty=owners.inspect();
                    if(!owners.installFirst(empty,scope.owner,new RebuiltSync.Snapshot(remote.revision,first)))return review(remote.revision);
                    durable.sync(journal.home.toPath());
                    persist(scope,new Head(remote.revision,remote.data()),localHash());
                    Files.deleteIfExists(initialEmptyMarker());durable.sync(metadata.toPath());
                    return AndroidR1Foreground.Notice.of(AndroidR1Foreground.Notice.Code.APPLIED,remote.revision);
                }
                if(!sameBound(scope)||!journal.readyForExplicitMeal()||!acceptsAuthenticatedProof(scope,remote))return review(remote.revision);
                final byte[] localBytes=Journal.read(journal.data);
                if(remote.data()!=null){
                    ScopedRecordReceive.Plan receive=planScoped(scope,remote,localBytes,readStarted);
                    if(receive!=null&&receive.changes>0){
                        byte[] next=R1Json.bytes(receive.document,Journal.MAX_DOC);
                        if(!journal.applyVerifiedForeground(localBytes,next))return review(remote.revision);
                        durable.sync(journal.home.toPath());
                        NativeSaveEvidence.remember(metadata,scope.owner,localBytes,next,durable);
                        // localSha binds the head to the bytes actually
                        // installed locally, which may legitimately differ
                        // from the cloud document (stranded rows, photo,
                        // uses). Storing the cloud digest here made every
                        // later load(scope,digest(local)) miss and report
                        // REVIEW on each poll.
                        if(receive.complete)persist(scope,new Head(remote.revision,remote.data()),digest(next));
                        else rememberPartial(scope,remote,receive.document);
                        return new AndroidR1Foreground.Notice(AndroidR1Foreground.Notice.Code.APPLIED,remote.revision,receive.changes,null,receive.overlaps);
                    }
                    if(receive!=null&&!holdsRequireReview()){
                        Head current=load(scope,null);
                        Head effective=effectiveHead(scope);
                        if(receive.complete&&(current==null||remote.revision>current.revision)){
                            // Converged with nothing to install: rebuild /
                            // advance the confirmed head from this
                            // authenticated GET. Without this a missing
                            // head (or a partial whose conflict the peer
                            // reverted) stays frozen forever.
                            persist(scope,new Head(remote.revision,remote.data()),digest(localBytes));
                            // The rebuilt head is what the stranded sweep
                            // diffs against; a remaining local diff must
                            // signal LOCAL_PENDING now (the sweep could
                            // not run before the head existed), not wait
                            // for a later poll/resume to notice it.
                            boolean stranded=!sameModuloLocalOnly(R1Json.object(localBytes),remote.data());
                            return AndroidR1Foreground.Notice.of(stranded?
                                AndroidR1Foreground.Notice.Code.LOCAL_PENDING:
                                AndroidR1Foreground.Notice.Code.CURRENT,remote.revision);
                        }
                        if(receive.complete&&current!=null&&remote.revision==current.revision&&
                           VerifiedBatch.same(current.raw,remote.data())){
                            // Cloud is converged; any remaining local diff
                            // is stranded outbound work for the sweep, not
                            // a review conflict. Photo/uses-only diffs are
                            // local-only metadata and count as current.
                            boolean stranded=!sameModuloLocalOnly(R1Json.object(localBytes),remote.data());
                            return AndroidR1Foreground.Notice.of(stranded?
                                AndroidR1Foreground.Notice.Code.LOCAL_PENDING:
                                AndroidR1Foreground.Notice.Code.CURRENT,remote.revision);
                        }
                        if(!receive.complete&&(current==null||
                                effective!=null&&effective.revision>current.revision||
                                remote.revision>current.revision)){
                            // No document change, but fields may have
                            // converged (e.g. local already equals cloud):
                            // advance the received ancestor so the next
                            // pull starts from what is actually settled.
                            rememberPartial(scope,remote,R1Json.object(localBytes));
                        }
                        if(!receive.complete&&receive.overlaps>0)
                            return new AndroidR1Foreground.Notice(AndroidR1Foreground.Notice.Code.REVIEW,
                                remote.revision,0,null,receive.overlaps);
                    }
                }
                if(holdsRequireReview()){
                    PendingProfile isolated=projectProfile(scope,remote,localBytes,readStarted);
                    if(isolated!=null){
                        if(isolated.candidate==null)return isolated.notice;
                        byte[] after=R1Json.bytes(isolated.candidate,Journal.MAX_DOC);
                        if(!journal.applyVerifiedForeground(localBytes,after))return review(remote.revision);
                        durable.sync(journal.home.toPath());
                        isolated.settings.retainConflict(isolated.ticket,localBytes,after,scope.restoreEpoch,isolated.count);
                        persist(scope,new Head(remote.revision,remote.data()),digest(after));
                        return isolated.notice;
                    }
                    NativeQuickReview.Plan split=reviewed(scope,remote,localBytes,readStarted);
                    if(split==null)return pendingStatus(scope,remote,readStarted,localBytes);
                    boolean changed=!VerifiedBatch.same(split.visible,R1Json.object(localBytes));
                    if(changed){
                        if(!journal.applyVerifiedForeground(localBytes,R1Json.bytes(split.visible,Journal.MAX_DOC)))return review(remote.revision);
                        durable.sync(journal.home.toPath());
                        if(!VerifiedBatch.same(split.visible,R1Json.object(Journal.read(journal.data))))return review(remote.revision);
                    }
                    // Never grant the ordinary receiver a digest for mixed,
                    // unresolved physical bytes. The hash covers the exact
                    // cloud projection after masking only private hold rows.
                    Map<String,Object> mask=NativeQuickReview.mask(split.visible,remote.data(),NativeQuickReview.holds(metadata,scope,split.visible));
                    persist(scope,new Head(remote.revision,remote.data()),digest(R1Json.bytes(mask,Journal.MAX_DOC)));
                    if(!changed)return review(remote.revision);
                    return new AndroidR1Foreground.Notice(AndroidR1Foreground.Notice.Code.APPLIED,remote.revision,split.added);
                }
                final Head old=load(scope,digest(localBytes));
                Map<String,Object> physical=R1Json.object(localBytes);
                Map<String,Object> local=old==null||old.localOnly==null?physical:old.localOnly.mask(old.raw,physical);
                if(local==null)return review(remote.revision);
                ForegroundMealPlan.Plan plan=old==null?witnessedCatchup(scope,remote,localBytes,readStarted):
                    ForegroundMealPlan.computeAt(scope,scope,old.revision,old.raw,local,remote.revision,remote.data(),false,true,readStarted,clock.instant());
                if(plan==null||old==null&&plan.candidate==null)return review(remote.revision);
                Map<String,Object> target=plan.candidate;
                int added=plan.added;
                if(target==null){
                    // A newer equivalent GET raises the *durable* revision floor. An
                    // old SSE receipt must not reapply the intermediate change after restart.
                    if(old!=null&&plan.kind==AndroidR1Foreground.Notice.Code.CURRENT&&
                        remote.revision>old.revision&&VerifiedBatch.same(old.raw,remote.data()))
                        persist(scope,new Head(remote.revision,remote.data(),old.localOnly),digest(localBytes));
                    // CURRENT only proves the cloud side converged; a
                    // remaining local diff is stranded outbound work.
                    // Signal it so the sweep queues it instead of the
                    // row waiting for the next resume/save stimulus
                    // (e.g. the poll after a head rebuild installed
                    // cloud rows beside a stranded local row).
                    if(plan.kind==AndroidR1Foreground.Notice.Code.CURRENT&&remote.data()!=null&&
                       !sameModuloLocalOnly(local,remote.data()))
                        return AndroidR1Foreground.Notice.of(
                            AndroidR1Foreground.Notice.Code.LOCAL_PENDING,remote.revision);
                    return AndroidR1Foreground.Notice.of(plan.kind,remote.revision);
                }
                if(old!=null&&old.localOnly!=null){
                    target=old.localOnly.keep(old.raw,remote.data(),physical,target);
                    if(target==null)return review(remote.revision);
                }
                byte[] candidate=R1Json.bytes(target,Journal.MAX_DOC);
                if(!journal.applyVerifiedForeground(localBytes,candidate))return review(remote.revision);
                durable.sync(journal.home.toPath());
                byte[] installed=Journal.read(journal.data);
                if(!VerifiedBatch.same(target,R1Json.object(installed)))return review(remote.revision);
                // Interrupted or failed metadata commit is fail closed next open:
                // old marker's local hash will not match the newer local journal.
                persist(scope,new Head(remote.revision,remote.data(),old==null?null:old.localOnly),digest(installed));
                return new AndroidR1Foreground.Notice(AndroidR1Foreground.Notice.Code.APPLIED,remote.revision,added);
            }
        });
        return result==null?review(remote.revision):result;
    }
    private ScopedRecordReceive.Plan planScoped(AndroidR1Foreground.Binding scope,AndroidR1Transport.Ledger fresh,
                                                 byte[] before,Instant started)throws Exception{
        if(!sameBound(scope)||fresh.data()==null||!acceptsAuthenticatedProof(scope,fresh))return null;
        Head old=readAncestor(scope);
        if(old==null){
            // No confirmed head yet (absent, not damaged: a damaged head
            // already failed acceptsAuthenticatedProof above). Rebuild
            // from this authenticated GET against the partial received
            // ancestor if one exists, else an empty ancestor: cloud
            // additions install, explicit tombstones remove local rows,
            // and local-only rows survive as stranded edits for the
            // sweep. Consuming only tombstones here left additions
            // uninstalled and no head was ever rebuilt.
            Head effective=effectiveHead(scope);
            Map<String,Object> ancestor=effective!=null?effective.raw:emptyAncestor(fresh.data());
            long ancestorRevision=effective!=null?effective.revision:0;
            if(fresh.revision<ancestorRevision)return null;
            Map<String,Object> physical=R1Json.object(before),masked=physical;
            try{masked=new NativeMealDeletions(journal,metadata,durable,null,null)
                    .maskConfirmed(scope,ancestor,physical,fresh.data());}
            catch(IOException invalid){/* A damaged delete queue cannot veto independent incoming changes. */}
            ScopedRecordReceive.Plan plan=ScopedRecordReceive.project(ancestor,masked,fresh.data(),
                (table,id)->!"meals".equals(table)&&new NativeExerciseOutbox(journal,metadata,durable,null,null,table)
                     .holdsRemoval(scope.owner,scope.restoreEpoch,id),ancestorRevision,fresh.revision,
                (table,id)->"meals".equals(table)?null:new NativeExerciseOutbox(journal,metadata,durable,null,null,table).cloudChoice(scope,id),started,clock.instant());
            if(plan!=null&&plan.changes==0&&!VerifiedBatch.same(physical,plan.document))
                return new ScopedRecordReceive.Plan(plan.document,1,plan.overlaps,plan.complete);
            return plan;
        }
        if(fresh.revision<old.revision||fresh.revision==old.revision&&!VerifiedBatch.same(old.raw,fresh.data()))return null;
        Map<String,Object> ancestor=receiveAncestor(scope,old);
        Map<String,Object> physical=R1Json.object(before),masked=physical;
        try{masked=new NativeMealDeletions(journal,metadata,durable,null,null).maskConfirmed(scope,ancestor,physical,fresh.data());}
        catch(IOException invalid){/* A damaged delete queue cannot veto independent incoming changes. */}
        ScopedRecordReceive.Plan plan=ScopedRecordReceive.project(ancestor,masked,fresh.data(),
            (table,id)->!"meals".equals(table)&&new NativeExerciseOutbox(journal,metadata,durable,null,null,table)
                 .holdsRemoval(scope.owner,scope.restoreEpoch,id),old.revision,fresh.revision,
            (table,id)->"meals".equals(table)?null:new NativeExerciseOutbox(journal,metadata,durable,null,null,table).cloudChoice(scope,id),started,clock.instant());
        if(plan!=null&&plan.changes==0&&!VerifiedBatch.same(physical,plan.document))
            return new ScopedRecordReceive.Plan(plan.document,1,plan.overlaps,plan.complete);
        return plan;
    }
    boolean canOfferScoped(AndroidR1Foreground.Binding scope,AndroidR1Transport.Ledger fresh){
        synchronized(journal){try{
            if(!journal.readyForExplicitMeal())return false;
            ScopedRecordReceive.Plan result=planScoped(scope,fresh,Journal.read(journal.data),clock.instant());
            return result!=null&&result.changes>0;
        }catch(Exception invalid){return false;}}
    }
    AndroidR1Foreground.Notice classifyPending(AndroidR1Foreground.Binding scope,AndroidR1Transport.Ledger remote,
                                                Instant began)throws Exception{
        synchronized(journal){
            if(!remote.readForOwner(scope.owner))return review(remote.revision);
            if(initialEmpty(scope))return holdsRequireReview()?review(remote.revision):null;
            if(!sameBound(scope))return review(remote.revision);
            if(!holdsRequireReview())return null;
            byte[] local=Journal.read(journal.data);
            PendingProfile isolated=projectProfile(scope,remote,local,began);
            if(isolated!=null)return isolated.candidate==null?isolated.notice:null;
            if(reviewed(scope,remote,local,began)!=null)return null;
            return pendingStatus(scope,remote,began,local);
        }
    }
    private static final class PendingProfile {
        final NativeSettingsJournal settings;final Map<String,Object> ticket,candidate;
        final int count;final AndroidR1Foreground.Notice notice;
        PendingProfile(NativeSettingsJournal store,Map<String,Object> held,Map<String,Object> target,int n,long revision,int added){
            settings=store;ticket=held;candidate=target;count=n;
            notice=target==null?new AndroidR1Foreground.Notice(n>0?AndroidR1Foreground.Notice.Code.LOCAL_PENDING:
                AndroidR1Foreground.Notice.Code.REVIEW,revision,n):
                new AndroidR1Foreground.Notice(AndroidR1Foreground.Notice.Code.APPLIED,revision,added,null,n);
        }
    }
    // Never turn an unresolved profile into permission to send it. Only the
    // exact local draft slots are projected out during receive and put back.
    // The newly authenticated remote value lives in the ancestor, the local
    // value and original base remain in the draft for an explicit resolution.
    private PendingProfile projectProfile(AndroidR1Foreground.Binding scope,AndroidR1Transport.Ledger fresh,
                                          byte[] before,Instant started){
        try{
            if(!fresh.readForOwner(scope.owner)||fresh.data()==null||!sameBound(scope))return null;
            for(String file:HOLDS)if(!file.equals("lean-explicit-settings-v1.json")&&
                SessionSignOutFence.attributes(new File(metadata,file).toPath())!=null)return null;
            NativeSettingsJournal store=new NativeSettingsJournal(journal,metadata,durable::sync);
            Map<String,Object> ticket=store.undeliveredProfile(scope.owner,scope.restoreEpoch);
            Head base=load(scope,null);
            if(ticket==null||base==null||base.localOnly!=null||fresh.revision<base.revision||
               (Long)ticket.get("revision")>base.revision||!(ticket.get("slots") instanceof Map)||
               !(fresh.data().get("profile") instanceof Map)||!(base.raw.get("profile") instanceof Map))return null;
            boolean proven=NativeSaveEvidence.matches(metadata,scope,before);
            if(!proven&&load(scope,digest(before))==null)return null;
            Map<String,Object> disk=R1Json.object(before),here=new LinkedHashMap<>(disk);
            Map<String,NativeQuickReview.Row> holds=NativeQuickOutbox.holds(metadata,null)?
                NativeQuickReview.holds(metadata,scope,disk):Collections.emptyMap();
            if(!holds.isEmpty()){
                NativeQuickReview.requireFloor(holds,fresh.revision);
                here=NativeQuickReview.mask(here,base.raw,holds);
            }
            if(proven)here=new NativeMealDeletions(journal,metadata,durable,null,null).maskConfirmed(scope,base.raw,here,fresh.data());
            Map<String,Object> fields=new LinkedHashMap<>(R1Json.map(ticket.get("profile")));
            for(Object key:(List<?>)ticket.get("reset"))fields.put((String)key,null);
            if(fields.isEmpty()||!fields.keySet().equals(R1Json.map(ticket.get("slots")).keySet()))return null;
            Map<String,Object> local=R1Json.map(disk.get("profile"));
            Map<String,Object> prior=R1Json.map(base.raw.get("profile"));
            Map<String,Object> remote=R1Json.map(fresh.data().get("profile"));
            Map<String,Object> masked=new LinkedHashMap<>(local);
            int count=0;
            for(String key:fields.keySet()){
                if(!local.containsKey(key)||!VerifiedBatch.same(fields.get(key),local.get(key)))return null;
                Object previous=R1Json.map(ticket.get("slots")).get(key);
                Object latest=remote.containsKey(key)?Arrays.asList(true,remote.get(key)):Collections.singletonList(false);
                if(!VerifiedBatch.same(previous,latest)&&!VerifiedBatch.same(Arrays.asList(true,local.get(key)),latest))count++;
                if(prior.containsKey(key))masked.put(key,prior.get(key));else masked.remove(key);
            }
            // A peer may have reverted a previously conflicting setting. Its
            // conflict count is now zero, but the draft is still local. Carry
            // it across independent meal changes without reauthorizing a write.
            if(count==0&&holds.isEmpty()&&!ticket.containsKey("isolatedConflicts"))return null;
            here.put("profile",masked);
            String day=(String)ticket.get("day");Object goal=null;
            if(day!=null){
                Map<String,Object> history=new LinkedHashMap<>(R1Json.map(disk.get("goalHistory")));
                goal=history.get(day);
                if(!(goal instanceof Map)||!(ticket.get("goal") instanceof Map))return null;
                for(Map.Entry<String,Object> pair:R1Json.map(ticket.get("goal")).entrySet())
                    if(!VerifiedBatch.same(R1Json.map(goal).get(pair.getKey()),pair.getValue()))return null;
                Map<String,Object> past=base.raw.containsKey("goalHistory")?
                    R1Json.map(base.raw.get("goalHistory")):Collections.emptyMap();
                if(past.containsKey(day))history.put(day,past.get(day));else history.remove(day);
                if(history.isEmpty()&&!base.raw.containsKey("goalHistory"))here.remove("goalHistory");else here.put("goalHistory",history);
            }
            boolean keep=NativeSaveEvidence.retainTemplates(base.raw,here,fresh.data());
            ForegroundMealPlan.Plan plan=NativeSaveEvidence.aligned(here,base.raw,keep)?
                ForegroundMealPlan.computeAt(scope,scope,base.revision,base.raw,here,fresh.revision,fresh.data(),false,true,started,clock.instant()):
                proven?NativeQuickMeal.catchup(scope,base.revision,base.raw,here,fresh.revision,fresh.data(),started,clock.instant(),true):null;
            if(plan==null)return null;
            if(plan.candidate==null)return plan.kind==AndroidR1Foreground.Notice.Code.CURRENT?
                new PendingProfile(store,ticket,null,count,fresh.revision,0):null;
            Map<String,Object> next=new LinkedHashMap<>(plan.candidate);
            if(!NativeSaveEvidence.aligned(next,fresh.data(),keep))return null;
            if(!holds.isEmpty()){
                next=NativeQuickReview.overlay(next,holds);
                if(!NativeSaveEvidence.aligned(NativeQuickReview.mask(next,fresh.data(),holds),fresh.data(),keep))return null;
            }
            Map<String,Object> resolved=new LinkedHashMap<>(R1Json.map(next.get("profile")));
            resolved.putAll(fields);next.put("profile",resolved);
            if(day!=null){
                Map<String,Object> history=next.containsKey("goalHistory")?new LinkedHashMap<>(R1Json.map(next.get("goalHistory"))):new LinkedHashMap<>();
                history.put(day,goal);next.put("goalHistory",history);
            }
            // A pure profile conflict only changes the badge, not the ledger.
            // A simultaneous row conflict may need a newer cloud preimage for
            // its review, even when both overlays leave every local byte equal.
            boolean offer=!VerifiedBatch.same(next,disk)||!holds.isEmpty()&&base.revision<fresh.revision;
            return new PendingProfile(store,ticket,offer?next:null,count,fresh.revision,plan.added);
        }catch(Exception stale){return null;}
    }
    private AndroidR1Foreground.Notice pendingStatus(AndroidR1Foreground.Binding scope,AndroidR1Transport.Ledger remote,
                                                      Instant readStarted,byte[] local)throws Exception{
        Head prior=load(scope,null); // classify only; NEVER authorize a commit from this unbound local digest.
        if(prior==null||remote.revision<=prior.revision)return review(remote.revision);
        ForegroundSettingsPlan.Change delta=ForegroundSettingsPlan.compute(prior.raw,prior.raw,remote.data(),readStarted,clock.instant());
        if(delta==null)return review(remote.revision);
        Path draft=metadata.toPath().resolve("lean-explicit-settings-v1.json");
        if(!isPlain(draft,false))return review(remote.revision);
        try{
            Map<String,Object> saved=R1Json.object(Journal.read(Files.newInputStream(draft,LinkOption.NOFOLLOW_LINKS),32*1024));
            if(Boolean.TRUE.equals(saved.get("restoreHold"))||!scope.owner.equals(saved.get("owner"))||!digest(local).equals(saved.get("after")))
                return review(remote.revision);
            if(!(saved.get("revision") instanceof Long)||!Long.valueOf(prior.revision).equals(saved.get("revision"))||
                saved.containsKey("restoreEpoch")&&!scope.restoreEpoch.equals(saved.get("restoreEpoch"))||
                saved.containsKey("phase")&&!"committed".equals(saved.get("phase")))return review(remote.revision);
            Map<String,Object> physical=R1Json.object(local);
            Set<String> localKeys=new HashSet<>();
            if(saved.get("profile") instanceof Map)localKeys.addAll(R1Json.map(saved.get("profile")).keySet());
            if(saved.get("reset") instanceof List)for(Object key:(List<?>)saved.get("reset"))if(key instanceof String)localKeys.add((String)key);
            int count=0;
            for(String key:delta.profile)if(localKeys.contains(key)&&differs(physical,remote.data(),"profile",key))count++;
            if(delta.goalDay!=null&&delta.goalDay.equals(saved.get("day"))&&differs(physical,remote.data(),"goalHistory",delta.goalDay))count++;
            return count>0?new AndroidR1Foreground.Notice(AndroidR1Foreground.Notice.Code.LOCAL_PENDING,remote.revision,count):review(remote.revision);
        }catch(Exception unknown){return review(remote.revision);}
    }
    private static boolean differs(Map<String,Object> local,Map<String,Object> cloud,String table,String key){
        if(!(local.get(table) instanceof Map)||!(cloud.get(table) instanceof Map))return false;
        Map<String,Object> a=R1Json.map(local.get(table)),b=R1Json.map(cloud.get(table));
        return a.containsKey(key)!=b.containsKey(key)||!Objects.equals(a.get(key),b.get(key));
    }
    private NativeQuickReview.Plan reviewed(AndroidR1Foreground.Binding scope,AndroidR1Transport.Ledger fresh,
                                            byte[] local,Instant started){
        try{
            if(!sameBound(scope)||!journal.readyForExplicitMeal()||legacyHolds()||!NativeQuickOutbox.holds(metadata,null))return null;
            Head old=readAncestor(scope);
            if(old==null||old.localOnly!=null)return null;
            Map<String,Object> disk=R1Json.object(local);
            boolean nativeProof=NativeSaveEvidence.matches(metadata,scope,local);
            if(!nativeProof){
                Map<String,Object> masked=NativeQuickReview.mask(disk,old.raw,NativeQuickReview.holds(metadata,scope,disk));
                nativeProof=load(scope,digest(R1Json.bytes(masked,Journal.MAX_DOC)))!=null;
            }
            return NativeQuickReview.compute(metadata,scope,old.revision,old.raw,disk,fresh,started,clock.instant(),nativeProof);
        }catch(Exception unproven){return null;}
    }
    NativeQuickReview.Prompt inspectReview(AndroidR1Foreground.Binding scope,NativeSessionAuthority.Lease lease,
                            AndroidR1Transport.Ledger remote,String day,String id)throws Exception{
        synchronized(journal){
            if(!sameBound(scope)||!journal.readyForExplicitMeal()||!remote.readForOwner(scope.owner))
                throw new IOException("请先联网并等待同步完成。");
            byte[] before=Journal.read(journal.data);
            Map<String,Object> local=R1Json.object(before);
            Map<String,NativeQuickReview.Row> held=NativeQuickReview.holds(metadata,scope,local);
            NativeQuickReview.requireFloor(held,remote.revision);
            NativeQuickReview.Row row=held.get(id);
            if(row==null||!day.equals(row.local.get("date")))throw new IOException("这条记录已变化。");
            Map<String,Object> masked=NativeQuickReview.mask(local,remote.data(),held);
            boolean mixed=legacyHolds();
            Head active=load(scope,digest(mixed?before:R1Json.bytes(masked,Journal.MAX_DOC)));
            PendingProfile pending=mixed?projectProfile(scope,remote,before,clock.instant()):null;
            if(active==null||active.localOnly!=null||active.revision!=remote.revision||
                !VerifiedBatch.same(active.raw,remote.data())||(mixed?pending==null||pending.candidate!=null:
                    !NativeSaveEvidence.aligned(masked,remote.data(),
                        NativeSaveEvidence.retainTemplates(active.raw,masked,remote.data()))))
                throw new IOException("云端记录有变化，请刷新后重试。");
            return new NativeQuickReview.Prompt(row,scope,lease,remote,before);
        }
    }
    // Called only under the original lease, at the synchronous clean-renderer boundary.
    Map<String,Object> acceptReview(NativeQuickReview.Prompt p)throws Exception{
        synchronized(journal){
            if(!p.consume()||!Arrays.equals(p.before,Journal.read(journal.data)))return null;
            NativeQuickReview.Prompt checked=inspectReview(p.scope,p.lease,p.remote,(String)p.hold.local.get("date"),p.id);
            if(!checked.hold.file.equals(p.hold.file)||!checked.hold.document.equals(p.hold.document))return null;
            boolean mixed=legacyHolds();
            PendingProfile pending=mixed?projectProfile(p.scope,p.remote,p.before,clock.instant()):null;
            if(mixed&&(pending==null||pending.candidate!=null))return null;
            Map<String,Object> local=R1Json.object(p.before);
            Map<String,NativeQuickReview.Row> holds=NativeQuickReview.holds(metadata,p.scope,local);
            Map<String,Object> masked=NativeQuickReview.mask(local,p.remote.data(),holds);
            holds.remove(p.id);
            Map<String,Object> chosen=NativeQuickReview.overlay(masked,holds);
            if(!NativeQuickReview.mask(chosen,p.remote.data(),holds).equals(masked))return null;
            byte[] next=R1Json.bytes(chosen,Journal.MAX_DOC);
            // A crash between local CAS and unlink retires only this ticket,
            // and only when the installed bytes match the exact approved image.
            Map<String,Object> approved=new LinkedHashMap<>(checked.hold.document);
            approved.remove("approvedDelete");approved.remove("approvedProfile");
            approved.put("approvedBefore",digest(p.before));approved.put("approvedAfter",digest(next));
            approved.put("approvedRevision",p.remote.revision);
            approved.put("approvedCloud",digest(R1Json.bytes(canonical(p.remote.data()),Journal.MAX_DOC)));
            if(pending!=null)approved.put("approvedProfile",NativeSettingsJournal.approvalHash(pending.ticket));
            if(NativeQuickReview.inDoubt(approved)){
                String review=new NativeMealDeletions(journal,metadata,durable,null,null)
                    .reviewedProof(p.scope,p.id,checked.hold.local);
                if(review!=null)approved.put("approvedDelete",review);
            }
            Journal.put(p.hold.file,R1Json.bytes(approved,16384));durable.sync(p.hold.file.getParentFile().toPath());
            if(!Arrays.equals(p.before,next)&&!journal.applyVerifiedForeground(p.before,next))return null;
            durable.sync(journal.home.toPath());
            if(!Arrays.equals(next,Journal.read(journal.data)))return null;
            if(!completeMealApproval(p.scope,p.id,approved))return null;
            Files.delete(p.hold.file.toPath());durable.sync(p.hold.file.getParentFile().toPath());
            return chosen;
        }
    }
    // Called under the diary lock, after the explicitly approved image is
    // already on disk. No network or diary write; never rerun the user choice.
    boolean completeMealApproval(AndroidR1Foreground.Binding binding,String id,Map<String,Object> approved)throws Exception{
        synchronized(journal){
            if(!sameBound(binding)||!journal.readyForExplicitMeal()||!id.equals(approved.get("id"))||
               !binding.owner.equals(approved.get("owner"))||!binding.restoreEpoch.equals(approved.get("restoreEpoch"))||
               !(approved.get("approvedBefore") instanceof String)||!localHash().equals(approved.get("approvedAfter")))return false;
            Head active=load(binding,null);
            if(active==null||active.localOnly!=null||!Long.valueOf(active.revision).equals(approved.get("approvedRevision"))||
               !digest(R1Json.bytes(canonical(active.raw),Journal.MAX_DOC)).equals(approved.get("approvedCloud")))return false;
            if(approved.get("approvedProfile") instanceof String){
                String current=(String)approved.get("approvedAfter");
                boolean settled=load(binding,current)!=null;
                if(!settled&&load(binding,(String)approved.get("approvedBefore"))==null)return false;
                new NativeSettingsJournal(journal,metadata,durable::sync).completeMealApproval(binding,approved);
                if(!settled)persist(binding,active,current);
            }
            if(approved.get("approvedDelete") instanceof String&&NativeQuickReview.inDoubt(approved))
                new NativeMealDeletions(journal,metadata,durable,null,null).relinquishReviewed(binding,id,(String)approved.get("approvedDelete"));
            return true;
        }
    }
    // This sidecar is a receipt for offering a delta, never a new cloud head.
    // Retain it across process death; a new head, owner, restore or byte change
    // invalidates it. It contains hashes only, no rows or session credentials.
    private Path receiptPath(String owner)throws Exception{
        return directory().resolve(SessionSignOutFence.ownerDigest(owner)+".quick-pull");
    }
    private Map<String,Object> receipt(AndroidR1Foreground.Binding scope,byte[] local,long floor,String remoteHash)throws Exception{
        Map<String,Object> fields=new TreeMap<>();
        fields.put("schema",1L);fields.put("owner",scope.owner);fields.put("restoreEpoch",scope.restoreEpoch);
        fields.put("base",digest(Journal.read(Files.newInputStream(key(scope.owner),LinkOption.NOFOLLOW_LINKS),LIMIT)));
        fields.put("local",digest(local));fields.put("floor",floor);fields.put("remote",remoteHash);
        return fields;
    }
    // V3 emptiness is used solely as the proof projection of a real rev0
    // cloud-primary GET (data:null). It is never stored as a cloud snapshot.
    private Head readAncestor(AndroidR1Foreground.Binding scope)throws Exception{
        Head confirmed=load(scope,null);
        if(confirmed!=null)return confirmed;
        if(SessionSignOutFence.attributes(key(scope.owner))!=null||!sameBound(scope)||
            !isPlain(initialEmptyMarker(),false)||!Arrays.equals(new JsonMarker(scope.owner,scope.restoreEpoch).bytes(),
                Journal.read(Files.newInputStream(initialEmptyMarker(),LinkOption.NOFOLLOW_LINKS),256))||
            !NativeSaveEvidence.matches(metadata,scope,Journal.read(journal.data)))return null;
        Map<String,Object> empty=new LinkedHashMap<>();empty.put("version",3L);
        for(String table:Arrays.asList("meals","exercises","weights","customFoods"))empty.put(table,Collections.emptyList());
        return new Head(0,empty);
    }
    private ForegroundMealPlan.Plan witnessedCatchup(AndroidR1Foreground.Binding scope,AndroidR1Transport.Ledger fresh,
                                                      byte[] local,Instant started){
        try{
            if(!fresh.readForOwner(scope.owner)||fresh.data()==null||!sameBound(scope)||
               !journal.readyForExplicitMeal()||holdsRequireReview())return null;
            Head old=readAncestor(scope);
            Path file=receiptPath(scope.owner);
            if(old==null||old.localOnly!=null)return null;
            if(NativeSaveEvidence.matches(metadata,scope,local)){
                Map<String,Object> physical=R1Json.object(local);
                Map<String,Object> check=new NativeMealDeletions(journal,metadata,durable,null,null)
                    .maskConfirmed(scope,old.raw,physical,fresh.data());
                boolean retain=NativeSaveEvidence.retainTemplates(old.raw,check,fresh.data());
                ForegroundMealPlan.Plan verified=NativeSaveEvidence.aligned(check,old.raw,retain)?
                    ForegroundMealPlan.computeAt(scope,scope,old.revision,old.raw,check,
                        fresh.revision,fresh.data(),false,true,started,clock.instant()):
                    NativeQuickMeal.catchup(scope,old.revision,old.raw,check,fresh.revision,fresh.data(),started,clock.instant(),true);
                if(verified!=null&&verified.candidate!=null&&
                   (!retain||VerifiedBatch.same(physical.get("customFoods"),verified.candidate.get("customFoods"))))return verified;
            }
            if(!isPlain(file,false))return null;
            Map<String,Object> saved=R1Json.object(Journal.read(Files.newInputStream(file,LinkOption.NOFOLLOW_LINKS),2048));
            long floor=(Long)saved.get("floor");
            String hash=(String)saved.get("remote");
            if(floor<=old.revision||fresh.revision<floor||!hash.matches("[0-9a-f]{64}")||
               !saved.equals(receipt(scope,local,floor,hash))||
               fresh.revision==floor&&!hash.equals(digest(R1Json.bytes(canonical(fresh.data()),Journal.MAX_DOC))))return null;
            return NativeQuickMeal.catchup(scope,old.revision,old.raw,R1Json.object(local),fresh.revision,fresh.data(),started,clock.instant());
        }catch(Exception invalid){return null;}
    }
    boolean canOfferQuickCatchup(AndroidR1Foreground.Binding scope,AndroidR1Transport.Ledger fresh,Instant started){
        synchronized(journal){
            try{
                byte[] bytes=Journal.read(journal.data);
                return witnessedCatchup(scope,fresh,bytes,started)!=null||reviewed(scope,fresh,bytes,started)!=null||
                    projectProfile(scope,fresh,bytes,started)!=null;
            }
            catch(Exception unavailable){return false;}
        }
    }
    /** An existing bound baseline can advance after our confirmed write only
     * on a full same-account exact GET. Never install an unrelated local record. */
    void recheckExactMeals(NativeSessionAuthority authority,AndroidR1Transport wire,
                           AndroidR1Foreground.Binding scope,java.util.function.BooleanSupplier live,
                           java.util.function.BiConsumer<AndroidR1Transport.Ledger,Instant> offer)throws Exception{
        final NativeSessionAuthority.Lease lease=authority.lease();
        final Instant started=clock.instant();
        final boolean[] staged={false};
        if(!scope.owner.equals(lease.owner)||!live.getAsBoolean())return;
        final Head old;
        synchronized(journal){
            if(!sameBound(scope)||!journal.readyForExplicitMeal()||legacyHolds())return;
            if(NativeQuickOutbox.holds(metadata,null)){
                if(offer==null)return;
                NativeQuickReview.holds(metadata,scope,R1Json.object(Journal.read(journal.data)));
            }
            old=readAncestor(scope);
            if(old==null||old.localOnly!=null)return;
        }
        final AndroidR1Transport.Ledger fresh=NativeQuickReview.get(authority,wire,lease,live);
        if(fresh.revision<old.revision||fresh.data()==null||!fresh.readForOwner(scope.owner))return;
        if(fresh.revision==old.revision){
            if(!VerifiedBatch.same(old.raw,fresh.data()))return;
            authority.apply(lease,()->{
                try{if(live.getAsBoolean()&&!anchorViable(scope))rebindRetirement(scope);}
                catch(Exception changed){/* unchanged head is not permission to overwrite */}
            });
            return;
        }
        authority.apply(lease,()->{
            synchronized(journal){
                try{
                    if(!live.getAsBoolean()||legacyHolds()||!sameBound(scope)||!journal.readyForExplicitMeal())return;
                    if(NativeQuickOutbox.holds(metadata,null)){
                        staged[0]=offer!=null&&reviewed(scope,fresh,Journal.read(journal.data),started)!=null;
                        return;
                    }
                    Head active=readAncestor(scope);
                    if(active==null||active.localOnly!=null||active.revision!=old.revision||!VerifiedBatch.same(active.raw,old.raw))return;
                    byte[] local=Journal.read(journal.data);
                    Map<String,Object> disk=R1Json.object(local);
                    if(NativeQuickMeal.exactLedger(disk,fresh.data())){
                        persist(scope,new Head(fresh.revision,fresh.data()),digest(local));
                        return;
                    }
                    if(NativeSaveEvidence.matches(metadata,scope,local)){
                        ForegroundMealPlan.Plan checked=NativeQuickMeal.catchup(scope,old.revision,old.raw,disk,
                            fresh.revision,fresh.data(),started,clock.instant(),true);
                        if(checked!=null&&checked.candidate!=null){
                            // Device-only learned templates never enter the remote ancestor.
                            if(VerifiedBatch.same(checked.candidate,disk))
                                persist(scope,new Head(fresh.revision,fresh.data()),digest(local));
                            else staged[0]=offer!=null;
                            return;
                        }
                    }
                    if(offer==null||NativeQuickMeal.catchup(scope,old.revision,old.raw,disk,
                        fresh.revision,fresh.data(),started,clock.instant())==null)return;
                    Path file=receiptPath(scope.owner);
                    if(SessionSignOutFence.attributes(file)!=null&&!isPlain(file,false))return;
                    String hash=digest(R1Json.bytes(canonical(fresh.data()),Journal.MAX_DOC));
                    Journal.put(file.toFile(),R1Json.bytes(receipt(scope,local,fresh.revision,hash),2048));
                    durable.sync(directory());staged[0]=true;
                }catch(Exception unavailable){/* old metadata remains fail-closed */}
            }
        });
        if(staged[0]&&live.getAsBoolean())authority.apply(lease,()->{
            if(live.getAsBoolean())offer.accept(fresh,started);
        });
    }

    /** One real existing anchor + exact pre-save native bytes; not a write authorization. */
    final class LocalWriteWitness {
        private final AndroidR1Foreground.Binding scope;
        private final NativeSessionAuthority authority;
        private final NativeSessionAuthority.Lease lease;
        private final Head before;
        private final String beforeHash;
        private final Map<String,Object> expected,remember;
        private Map<String,Object> physicalAfter;
        private LocalExerciseTemplateProof localOnly;
        private byte[] strictFavoriteAfter;
        private boolean used;
        private LocalWriteWitness(AndroidR1Foreground.Binding scope,NativeSessionAuthority authority,NativeSessionAuthority.Lease lease,
                              Head before,String sha,Map<String,Object> expected,Map<String,Object> remember){
            this.scope=scope;this.authority=authority;this.lease=lease;this.before=before;this.beforeHash=sha;
            this.expected=expected;this.remember=remember;
            physicalAfter=remember==null?expected:null;
        }
    }
    LocalWriteWitness pinExplicitRecord(NativeSessionAuthority authority,AndroidR1Foreground.Binding scope,byte[] localBefore,
                            String table,String id,Map<String,Object> row,Map<String,Object> localTemplate)throws Exception{
        final boolean pureFeed="feed".equals(table)&&localTemplate==null;
        if(!(pureFeed||"weights".equals(table)&&localTemplate==null||"exercises".equals(table)&&localTemplate!=null))return null;
        final NativeSessionAuthority.Lease lease=authority.lease();
        if(!scope.owner.equals(lease.owner))return null;
        final LocalWriteWitness[] answer={null};final Exception[] fault={null};
        authority.apply(lease,()->{
            synchronized(journal){
                try{
                    if(!sameBound(scope)||!journal.readyForExplicitMeal()||holdsRequireReview()||
                        !Arrays.equals(localBefore,Journal.read(journal.data)))return;
                    final String sha=digest(localBefore);
                    Head old=load(scope,sha);
                    if(old==null||old.revision>=RebuiltSync.SAFE_REV||!old.raw.equals(R1Json.object(localBefore))||
                       old.localOnly!=null)return;
                    List<?> rows=old.raw.get(table) instanceof List?(List<?>)old.raw.get(table):
                        pureFeed&&!old.raw.containsKey(table)?Collections.emptyList():null;
                    if(rows==null)return;
                    Map<String,Object> prior=null;
                    for(Object item:rows){
                        if(!(item instanceof Map))return;
                        Map<String,Object> found=R1Json.map(item);
                        if(id.equalsIgnoreCase(String.valueOf(found.get("id")))){
                            if(prior!=null||!id.equals(found.get("id")))return;
                            prior=SevenRecordProjection.businessRow(table,found);
                        }
                    }
                    if((localTemplate!=null||pureFeed)&&prior!=null)return;
                    Map<String,Object> normalized=new LinkedHashMap<>(row);
                    if(normalized.containsKey("id"))return;
                    normalized.put("id",id);
                    Map<String,Object> projected=NativeRecordGate.candidate(old.raw,
                        new NativeRecordGate.Edit(scope.owner,table,id,0,prior,normalized,false,false));
                    if(projected==null||projected==old.raw||projected.equals(old.raw))return;
                    Map<String,Object> exact=R1Json.object(R1Json.bytes(projected,Journal.MAX_DOC));
                    answer[0]=new LocalWriteWitness(scope,authority,lease,old,sha,exact,localTemplate==null?null:new LinkedHashMap<>(localTemplate));
                }catch(Exception failed){fault[0]=failed;}
            }
        });
        if(fault[0]!=null)throw fault[0];
        return answer[0];
    }
    /** Capture only a new literal native favourite under an already authenticated common anchor. */
    LocalWriteWitness pinFavoriteAppend(NativeSessionAuthority authority,AndroidR1Foreground.Binding scope,
                                        FavoriteStringTicket.Ticket ticket,FavoriteStringTicket.Scope clicked)throws Exception{
        if(ticket==null||clicked==null||!ticket.canUse(clicked)||!scope.owner.equals(clicked.owner)||
            !scope.restoreEpoch.equals(clicked.restore))return null;
        final NativeSessionAuthority.Lease lease=authority.lease();
        if(!scope.owner.equals(lease.owner))return null;
        final LocalWriteWitness[] out={null};final Exception[] fault={null};
        authority.apply(lease,()->{
            synchronized(journal){
                try{
                    if(!sameBound(scope)||!journal.readyForExplicitMeal()||holdsRequireReview())return;
                    byte[] physical=Journal.read(journal.data);String sha=digest(physical);
                    Head old=load(scope,sha);
                    Map<String,Object> disk=R1Json.object(physical);
                    if(old==null||old.revision>=RebuiltSync.SAFE_REV||old.localOnly!=null||!old.raw.equals(disk))return;
                    String key=ticket.naturalKey();List<String> evidence=FavoriteStringTicket.evidence(ticket);
                    FavoriteStringTicket.Proposal cloud=FavoriteStringTicket.projectDurable(old.raw,key,evidence);
                    FavoriteStringTicket.Proposal local=FavoriteStringTicket.projectDurable(disk,key,evidence);
                    if(cloud.state!=FavoriteStringTicket.State.APPLIED_CANDIDATE||local.state!=cloud.state||
                       cloud.document==null||!cloud.document.equals(local.document))return;
                    // The anchor canonicalizes object key order; Journal preserves its original byte order.
                    // Build the two outputs from the verified respective inputs, not one reserialization.
                    LocalWriteWitness witness=new LocalWriteWitness(scope,authority,lease,old,sha,cloud.document,null);
                    witness.strictFavoriteAfter=R1Json.bytes(local.document,Journal.MAX_DOC);out[0]=witness;
                }catch(Exception bad){fault[0]=bad;}
            }
        });
        if(fault[0]!=null)throw fault[0];return out[0];
    }
    private boolean exactlyPhysical(LocalWriteWitness witness,byte[] actual)throws Exception{
        return witness.physicalAfter!=null&&(witness.strictFavoriteAfter==null||
            Arrays.equals(witness.strictFavoriteAfter,actual))&&witness.physicalAfter.equals(R1Json.object(actual));
    }
    boolean attestCommittedLocalTemplate(LocalWriteWitness once)throws Exception{
        if(once==null)return false;
        synchronized(journal){
            if(once.remember==null)return true;
            if(!sameBound(once.scope)||once.used||once.physicalAfter!=null||!journal.readyForExplicitMeal())return false;
            Map<String,Object> disk=R1Json.object(Journal.read(journal.data));
            LocalExerciseTemplateProof found=LocalExerciseTemplateProof.attest(once.expected,disk,once.remember);
            if(found==null)return false;
            once.localOnly=found;once.physicalAfter=disk;return true;
        }
    }
    /**
     * After the true native receipt is settled (or exact readback settled it), only
     * advance the existing anchor metadata. No renderer offer and no journal/backup write.
     */
    boolean advanceKnownNativeWrite(LocalWriteWitness once,AndroidR1Transport wire,java.util.function.BooleanSupplier live)throws Exception{
        if(once==null||!live.getAsBoolean())return false;
        synchronized(journal){
            if(once.used||!sameBound(once.scope)||holdsRequireReview()||!journal.readyForExplicitMeal()||
               !exactlyPhysical(once,Journal.read(journal.data)))return false;
        }
        final long revision=once.before.revision+1;
        final AndroidR1Transport.Verified auth=once.authority.read(once.lease,s->{
            if(!live.getAsBoolean())throw new NativeSessionAuthority.Failure(NativeSessionAuthority.Kind.STALE);
            try{return wire.verify(AndroidR1Transport.fromBoundSession(s.owner,s.token,s.expires),once.scope.owner);}
            catch(AndroidR1Transport.Failure f){throw AndroidR1Wiring.fault(f);}
        });
        if(!live.getAsBoolean()||auth.revision!=revision)return false;
        final AndroidR1Transport.Ledger fresh=once.authority.read(once.lease,s->{
            if(!live.getAsBoolean())throw new NativeSessionAuthority.Failure(NativeSessionAuthority.Kind.STALE);
            try{return wire.get(auth,revision);}
            catch(AndroidR1Transport.Failure f){throw AndroidR1Wiring.fault(f);}
        });
        if(!fresh.readForOwner(once.scope.owner)||fresh.revision!=revision||!once.expected.equals(fresh.data()))return false;
        final boolean[] committed={false};final Exception[] fault={null};
        once.authority.apply(once.lease,()->{
            synchronized(journal){
                try{
                    if(once.used||!live.getAsBoolean()||!sameBound(once.scope)||holdsRequireReview()||
                       !journal.readyForExplicitMeal())return;
                    Head active=load(once.scope,once.beforeHash);
                    if(active==null||active.revision!=once.before.revision||!active.raw.equals(once.before.raw))return;
                    byte[] local=Journal.read(journal.data);
                    if(!exactlyPhysical(once,local))return;
                    persist(once.scope,new Head(fresh.revision,fresh.data(),once.localOnly),digest(local));
                    once.used=true;committed[0]=true;
                }catch(Exception failure){fault[0]=failure;}
            }
        });
        if(fault[0]!=null)throw fault[0];
        return committed[0];
    }
    private static AndroidR1Foreground.Notice review(long n){
        return AndroidR1Foreground.Notice.of(AndroidR1Foreground.Notice.Code.REVIEW,n);
    }
    private boolean holdsRequireReview()throws IOException{
        return legacyHolds()||NativeQuickOutbox.holds(metadata,null);
    }
    private boolean legacyHolds()throws IOException{
        for(String name:HOLDS)if(SessionSignOutFence.attributes(new File(metadata,name).toPath())!=null)return true;
        return false;
    }
    private boolean sameBound(AndroidR1Foreground.Binding scope)throws Exception{
        return scope.restoreEpoch.equals(epochSource.restoreEpoch())&&scope.owner.equals(owners.inspect().boundOwner)&&journal.data.isFile();
    }
    private String localHash()throws Exception{return digest(Journal.read(journal.data));}
    private Path directory(){return metadata.toPath().resolve("lean-foreground-anchor-v1");}
    private Path key(String owner)throws Exception{return directory().resolve(SessionSignOutFence.ownerDigest(owner)+".json");}
    private static boolean isPlain(Path p,boolean dir)throws IOException{
        java.nio.file.attribute.BasicFileAttributes a=SessionSignOutFence.attributes(p);
        return a!=null&&(dir?a.isDirectory():a.isRegularFile());
    }
    // A partial apply must not advance the common ancestor of a conflicting
    // row. Keep the authenticated revision floor separately across restarts.
    private Path partial(String owner)throws Exception{
        return directory().resolve(SessionSignOutFence.ownerDigest(owner)+".partial");
    }
    private Map<String,Object> partialState(AndroidR1Foreground.Binding scope)throws Exception{
        Path file=partial(scope.owner);
        if(SessionSignOutFence.attributes(file)==null)return null;
        if(!isPlain(file,false))throw new IOException("invalid partial baseline");
        Map<String,Object> prior=R1Json.object(Journal.read(Files.newInputStream(file,LinkOption.NOFOLLOW_LINKS),LIMIT));
        return scope.restoreEpoch.equals(prior.get("epoch"))?prior:null;
    }
    private Map<String,Object> receiveAncestor(AndroidR1Foreground.Binding scope,Head old)throws Exception{
        Map<String,Object> prior=partialState(scope);
        if(prior==null||!(prior.get("received") instanceof Map)||(Long)prior.get("revision")<=old.revision)return old.raw;
        return R1Json.map(prior.get("received"));
    }
    // The newest ancestor we can honestly diff/delete against: the partial
    // received ancestor when it is ahead of the frozen confirmed head.
    private Head effectiveHead(AndroidR1Foreground.Binding scope)throws Exception{
        Head head=readAncestor(scope);
        Map<String,Object> prior=partialState(scope);
        if(prior!=null&&prior.get("received") instanceof Map&&prior.get("revision") instanceof Long){
            long revision=(Long)prior.get("revision");
            if(head==null||revision>head.revision)
                return new Head(revision,R1Json.map(prior.get("received")));
        }
        return head;
    }
    // Ancestor for a first authenticated GET with no confirmed head yet:
    // empty tables, so cloud rows install as additions, tombstones still
    // remove local rows, and local-only rows survive as stranded edits
    // for the sweep instead of being overwritten by the cloud snapshot.
    private static Map<String,Object> emptyAncestor(){return emptyAncestor(null);}
    private static Map<String,Object> emptyAncestor(Map<String,Object> fresh){
        Map<String,Object> empty=new LinkedHashMap<>();empty.put("version",3L);
        for(String table:Arrays.asList("meals","exercises","weights","customFoods"))
            empty.put(table,Collections.emptyList());
        // Match the cloud slot shape for the snapshot-only tables: an
        // ancestor feed/favorites=[] against a cloud document without
        // those slots made the merge unsupported, so a stranded-only
        // bootstrap never rebuilt the head (REVIEW instead of sweep).
        for(String table:Arrays.asList("customExercises","feed","favorites"))
            if(fresh==null||fresh.get(table) instanceof List)
                empty.put(table,Collections.emptyList());
        return empty;
    }
    private boolean abovePartialFloor(AndroidR1Foreground.Binding scope,AndroidR1Transport.Ledger fresh)throws Exception{
        Map<String,Object> prior=partialState(scope);
        if(prior==null)return true;
        long revision=(Long)prior.get("revision");
        return fresh.revision>revision||fresh.revision==revision&&
            digest(R1Json.bytes(canonical(fresh.data()),Journal.MAX_DOC)).equals(prior.get("hash"));
    }
    private void rememberPartial(AndroidR1Foreground.Binding scope,AndroidR1Transport.Ledger fresh,Map<String,Object> installed)throws Exception{
        if(SessionSignOutFence.attributes(directory())==null)Files.createDirectory(directory());
        if(!isPlain(directory(),true))throw new IOException("invalid baseline directory");
        Map<String,Object> floor=new LinkedHashMap<>();
        floor.put("epoch",scope.restoreEpoch);floor.put("revision",fresh.revision);
        floor.put("hash",digest(R1Json.bytes(canonical(fresh.data()),Journal.MAX_DOC)));
        Head old=readAncestor(scope);
        // Even with no confirmed head yet, persist the received ancestor:
        // it is the only record of which cloud rows already installed, and
        // without it the next pull starts from nothing and no head is
        // ever rebuilt.
        Map<String,Object> ancestor=old!=null?receiveAncestor(scope,old):
            effectiveHead(scope)!=null?effectiveHead(scope).raw:emptyAncestor();
        floor.put("received",ScopedRecordReceive.advance(ancestor,installed,fresh.data()));
        Map<String,Object> existing=partialState(scope);
        if(existing!=null&&floor.get("revision").equals(existing.get("revision"))&&
           floor.get("hash").equals(existing.get("hash"))&&
           VerifiedBatch.same(floor.get("received"),existing.get("received")))return;
        Journal.put(partial(scope.owner).toFile(),R1Json.bytes(floor,LIMIT));
        durable.sync(directory());durable.sync(metadata.toPath());
    }
    private Head load(AndroidR1Foreground.Binding scope,String localSha){
        try{
            if(!isPlain(directory(),true)||!isPlain(key(scope.owner),false))return null;
            Map<String,Object> doc=R1Json.object(Journal.read(Files.newInputStream(key(scope.owner),LinkOption.NOFOLLOW_LINKS),LIMIT));
            Set<String> allowed=new HashSet<>(Arrays.asList("schema","owner","restoreEpoch","revision","localSha256","cloudSha256","raw"));
            if(doc.containsKey("localTemplate"))allowed.add("localTemplate");
            if(!doc.keySet().equals(allowed)||
               !Long.valueOf(1).equals(doc.get("schema"))||!scope.owner.equals(doc.get("owner"))||
               !scope.restoreEpoch.equals(doc.get("restoreEpoch"))||
               !(doc.get("localSha256") instanceof String)||!((String)doc.get("localSha256")).matches("[0-9a-f]{64}")||
               localSha!=null&&!localSha.equals(doc.get("localSha256"))||
               !(doc.get("revision") instanceof Long)||!(doc.get("raw") instanceof Map))return null;
            long n=(Long)doc.get("revision");
            Map<String,Object> raw=R1Json.map(doc.get("raw"));
            if(n<0||n>RebuiltSync.SAFE_REV||!digest(R1Json.bytes(canonical(raw),Journal.MAX_DOC)).equals(doc.get("cloudSha256")))return null;
            LocalExerciseTemplateProof proof=null;
            if(doc.containsKey("localTemplate")){
                Map<String,Object> stored=R1Json.map(doc.get("localTemplate"));
                if(!stored.keySet().equals(new HashSet<>(Arrays.asList("id","sha"))))return null;
                proof=new LocalExerciseTemplateProof((String)stored.get("id"),(String)stored.get("sha"));
            }
            return new Head(n,raw,proof);
        }catch(Exception invalid){return null;}
    }
    private void persist(AndroidR1Foreground.Binding scope,Head head,String sha)throws Exception{
        if(!sameBound(scope)||head.raw==null||head.revision<0||head.revision>RebuiltSync.SAFE_REV)
            throw new IOException("baseline scope requires review");
        Path directory=directory();
        if(SessionSignOutFence.attributes(directory)==null)Files.createDirectory(directory);
        if(!isPlain(directory,true)||SessionSignOutFence.attributes(key(scope.owner))!=null&&!isPlain(key(scope.owner),false))
            throw new IOException("baseline path requires review");
        Map<String,Object> doc=new TreeMap<>();
        doc.put("schema",1);doc.put("owner",scope.owner);doc.put("restoreEpoch",scope.restoreEpoch);
        doc.put("revision",head.revision);doc.put("localSha256",sha);
        if(head.localOnly!=null){
            Map<String,Object> proof=new TreeMap<>();proof.put("id",head.localOnly.id);proof.put("sha",head.localOnly.sha);
            doc.put("localTemplate",proof);
        }
        doc.put("raw",canonical(head.raw));doc.put("cloudSha256",digest(R1Json.bytes(doc.get("raw"),Journal.MAX_DOC)));
        Journal.put(key(scope.owner).toFile(),R1Json.bytes(doc,LIMIT));
        if(head.revision>0&&isPlain(initialEmptyMarker(),false)){
            durable.sync(directory);
            Files.deleteIfExists(initialEmptyMarker());durable.sync(metadata.toPath());
        }
        durable.sync(directory);durable.sync(metadata.toPath());
    }
    private static Object canonical(Object x){
        if(x instanceof Map){
            Map<String,Object> out=new TreeMap<>();
            for(Map.Entry<String,Object> e:R1Json.map(x).entrySet())out.put(e.getKey(),canonical(e.getValue()));
            return out;
        }
        if(x instanceof List){
            List<Object> out=new ArrayList<>();
            for(Object item:(List<?>)x)out.add(canonical(item));
            return out;
        }
        return x;
    }
    private static boolean sameModuloLocalOnly(Map<String,Object> local,Map<String,Object> remote){
        Map<String,Object> stripped=new LinkedHashMap<>(local);
        for(String table:Arrays.asList("meals","exercises","weights","customFoods")){
            if(!(local.get(table) instanceof List))continue;
            List<Object> rows=new ArrayList<>();
            for(Object item:(List<?>)local.get(table)){
                if(item instanceof Map){
                    Map<String,Object> row=new LinkedHashMap<>(R1Json.map(item));
                    row.remove("photo");
                    if("customFoods".equals(table))row.remove("uses");
                    rows.add(row);
                }else rows.add(item);
            }
            stripped.put(table,rows);
        }
        Map<String,Object> cloud=new LinkedHashMap<>(remote);
        for(String table:Arrays.asList("meals","exercises","weights","customFoods")){
            if(!(remote.get(table) instanceof List))continue;
            List<Object> rows=new ArrayList<>();
            for(Object item:(List<?>)remote.get(table)){
                if(item instanceof Map){
                    Map<String,Object> row=new LinkedHashMap<>(R1Json.map(item));
                    row.remove("photo");
                    if("customFoods".equals(table))row.remove("uses");
                    rows.add(row);
                }else rows.add(item);
            }
            cloud.put(table,rows);
        }
        return VerifiedBatch.same(stripped,cloud);
    }
    static String digest(byte[] bytes)throws Exception{
        byte[] hash=MessageDigest.getInstance("SHA-256").digest(bytes);
        StringBuilder out=new StringBuilder(64);
        for(byte x:hash){out.append(Character.forDigit((x>>>4)&15,16));out.append(Character.forDigit(x&15,16));}
        return out.toString();
    }
}
