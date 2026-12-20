package cn.lean.journal;

import java.io.File;
import java.util.Map;
import java.util.Set;

/** Restricted two-slot synthetic coordinator. It never replaces the ordinary WebView Save entry. */
final class NativeMealTwoSlots implements OldMealReadback.Journal {
    final NativeMealJournal primary,overflow; // backward-compatible draining and non-meal records only
    final NativeQuickOutbox queue;
    final NativeExerciseOutbox exerciseOutbox,weightOutbox,foodOutbox;
    private final Set<String> catalogue;
    private final NativeRecordGate firstGate,secondGate;
    private final NativeSessionAuthority authority;
    private final AndroidR1Transport wire;
    private final OldMealReadback receipts;
    private final Journal journal;
    private final File metadata;
    private final SessionSignOutFence.DirectorySync fsync;
    private final JournalFirstPullStore owner;
    NativeMealTwoSlots(Journal journal,File noBackup,SessionSignOutFence.DirectorySync fsync,
                       NativeSessionAuthority a,AndroidR1Transport transport){
        this(journal,noBackup,fsync,a,transport,null);
    }
    NativeMealTwoSlots(Journal journal,File noBackup,SessionSignOutFence.DirectorySync fsync,
                       NativeSessionAuthority a,AndroidR1Transport transport,java.util.Set<String> foodNames){
        this.journal=journal;metadata=noBackup;this.fsync=fsync;authority=a;wire=transport;owner=new JournalFirstPullStore(journal,noBackup);
        queue=new NativeQuickOutbox(a,transport,journal,noBackup,fsync);
        exerciseOutbox=new NativeExerciseOutbox(journal,noBackup,fsync,a,transport);
        weightOutbox=new NativeExerciseOutbox(journal,noBackup,fsync,a,transport,"weights");
        foodOutbox=new NativeExerciseOutbox(journal,noBackup,fsync,a,transport,"customFoods");
        catalogue=foodNames==null?null:java.util.Collections.unmodifiableSet(new java.util.HashSet<>(foodNames));
        primary=new NativeMealJournal(journal,noBackup,fsync,false,foodNames);
        overflow=new NativeMealJournal(journal,noBackup,fsync,true,foodNames);
        firstGate=new NativeRecordGate(a,transport,primary);
        secondGate=new NativeRecordGate(a,transport,overflow);
        receipts=new OldMealReadback(a,transport,this);
    }
    static final class NativeConfirmation {
        private final NativeSessionAuthority.LocalEditScope local;
        private final String restoreEpoch;
        private boolean used;
        private final boolean newMealOnly, newExerciseOnly;
        private final byte[] opened;
        private NativeConfirmation(NativeSessionAuthority.LocalEditScope local,String epoch,byte[] opened,boolean newMealOnly,boolean newExerciseOnly){
            this.local=local;this.restoreEpoch=epoch;this.opened=opened;
            this.newMealOnly=newMealOnly;this.newExerciseOnly=newExerciseOnly;
        }
    }
    NativeConfirmation captureNativeConfirmation(String stableOwner)throws Exception{
        return captureNativeConfirmation(stableOwner,false,false);
    }
    NativeConfirmation captureNativeNewMealConfirmation(String stableOwner)throws Exception{
        return captureNativeConfirmation(stableOwner,true,false);
    }
    NativeConfirmation captureNativeNewExerciseConfirmation(String stableOwner)throws Exception{
        return captureNativeConfirmation(stableOwner,false,true);
    }
    private NativeConfirmation captureNativeConfirmation(String stableOwner,boolean newMeal,boolean newExercise)throws Exception{
        NativeSessionAuthority.LocalEditScope active=newMeal?authority.captureNewLocalMealScope(stableOwner):
            newExercise?authority.captureNewLocalExerciseScope(stableOwner):authority.captureLocalEditScope(stableOwner);
        synchronized(journal){
            String epoch=restoreEpoch();
            if(epoch==null||!stableOwner.equals(owner.inspect().boundOwner))throw new NativeSessionAuthority.Failure(NativeSessionAuthority.Kind.STALE);
            return new NativeConfirmation(active,epoch,newMeal||newExercise||!journal.data.isFile()?null:Journal.read(journal.data),newMeal,newExercise);
        }
    }
    NativeMealJournal.LocalSave confirmNative(String stableOwner,String originalId,Map<String,Object> manual)throws Exception{
        return confirmNative(captureNativeConfirmation(stableOwner),originalId,manual);
    }
    NativeMealJournal.LocalSave confirmNative(NativeConfirmation confirmation,String originalId,Map<String,Object> manual)throws Exception{
        final NativeMealJournal.LocalSave[] result={null};final Exception[] failure={null};
        if(confirmation.newExerciseOnly||confirmation.newMealOnly&&originalId!=null)throw new NativeSessionAuthority.Failure(NativeSessionAuthority.Kind.STALE);
        Runnable persist=()->{
            synchronized(journal){
                try{
                    if(confirmation.used||!confirmation.restoreEpoch.equals(restoreEpoch())||
                        !confirmation.local.documentOwner.equals(owner.inspect().boundOwner))
                        throw new NativeSessionAuthority.Failure(NativeSessionAuthority.Kind.STALE);
                    confirmation.used=true;
                    final String stableOwner=confirmation.local.documentOwner;
                    // Capture is not transport authority. Every send still needs a
                    // live lease, /me, owner and current generation checks.
                    String first=primary.companionForMeal(stableOwner),second=overflow.companionForMeal(stableOwner);
                    if(first==null||second==null){
                        result[0]=new NativeMealJournal.LocalSave("busy",null);return;
                    }
                    if(originalId!=null){
                        if(confirmation.opened==null||!journal.data.isFile()||
                            !NativeMealDeletions.sameRow(NativeMealDeletions.row(R1Json.object(confirmation.opened),originalId),
                                NativeMealDeletions.row(R1Json.object(Journal.read(journal.data)),originalId))){
                            result[0]=new NativeMealJournal.LocalSave("stale",null);return;
                        }
                    }
                    // Auto-remembering a meal can edit a pending custom food
                    // or change which template a pending favorite refers to.
                    boolean deferTemplate=originalId==null&&catalogue!=null&&
                        ("customFoods".equals(first)||"customFoods".equals(second)||
                         "favorites".equals(first)||"favorites".equals(second));
                    result[0]=queue.manual(stableOwner,originalId,manual,deferTemplate?null:catalogue);
                    if(deferTemplate&&result[0].id!=null)result[0].templateReview(true);
                }catch(Exception bad){failure[0]=bad;}
            }
        };
        if(confirmation.newMealOnly)authority.commitNewLocalMeal(confirmation.local,persist);
        else authority.commitLocalEdit(confirmation.local,persist);
        if(failure[0]!=null)throw failure[0];
        return result[0];
    }
    NativeMealJournal.LocalSave confirmTyped(NativeConfirmation confirm,String table,byte[] before,String id,
                                           Map<String,Object> row,Map<String,Object> template)throws Exception{
        final NativeMealJournal.LocalSave[] result={null};final Exception[] failure={null};
        if(confirm.newExerciseOnly&&!"exercises".equals(table))throw new NativeSessionAuthority.Failure(NativeSessionAuthority.Kind.STALE);
        Runnable persist=()->{
            synchronized(journal){
                try{
                    String stable=confirm.local.documentOwner;
                    if(confirm.used||!confirm.restoreEpoch.equals(restoreEpoch())||!stable.equals(owner.inspect().boundOwner))
                        throw new NativeSessionAuthority.Failure(NativeSessionAuthority.Kind.STALE);
                    confirm.used=true;
                    if("exercises".equals(table)){
                        result[0]=authority.canRecordExerciseIntent(stable)?
                            exerciseOutbox.add(stable,confirm.restoreEpoch,before,id,row,template):
                            primary.confirmTyped(stable,table,before,id,row,template,false);
                        return;
                    }
                    boolean identity;
                    try{identity=stable.equals(authority.lease().owner);}
                    catch(NativeSessionAuthority.Failure absent){identity=false;}
                    NativeExerciseOutbox lane=recordOutbox(table);
                    if(lane!=null&&authority.canRecordExerciseIntent(stable)){
                        result[0]=lane.add(stable,confirm.restoreEpoch,before,id,row,template);return;
                    }
                    String first=primary.pendingState(),second=overflow.pendingState();
                    if(identity&&"noPending".equals(first)&&"noPending".equals(second))
                        result[0]=primary.confirmTyped(stable,table,before,id,row,template,true);
                    else if(identity&&"noPending".equals(second))
                        result[0]=overflow.confirmTyped(stable,table,before,id,row,template,true);
                    else result[0]=primary.confirmTyped(stable,table,before,id,row,template,false);
                }catch(Exception bad){failure[0]=bad;}
            }
        };
        if(confirm.newExerciseOnly)authority.commitNewLocalExercise(confirm.local,persist);
        else authority.commitLocalEdit(confirm.local,persist);
        if(failure[0]!=null)throw failure[0];return result[0];
    }
    /** Serialize final catalogue comparison and action with the same authority/Journal locks as the ticket. */
    interface FavoriteAction {String run()throws Exception;}
    String withNativeFavoriteWindow(NativeConfirmation confirm,java.util.function.BooleanSupplier live,
                                    FavoriteAction action)throws Exception{
        final String[] out={"stale"};final Exception[] failure={null};
        authority.commitLocalEdit(confirm.local,()->{
            synchronized(journal){
                try{
                    if(!live.getAsBoolean()||confirm.used||!confirm.restoreEpoch.equals(restoreEpoch())||
                        !confirm.local.documentOwner.equals(owner.inspect().boundOwner))return;
                    out[0]=action.run();
                }catch(Exception error){failure[0]=error;}
            }
        });
        if(failure[0]!=null)throw failure[0];return out[0];
    }
    // Package-local native Host seam. No JavaScript motion, generic Save or automation calls here.
    NativeMealJournal.LocalSave confirmFavorite(NativeConfirmation confirmation,FavoriteStringTicket.Ticket proof,
                                                FavoriteStringTicket.Scope current)throws Exception{
        NativeMealJournal.LocalSave[] out={null};Exception[] fail={null};
        authority.commitLocalEdit(confirmation.local,()->{
            synchronized(journal){
                try{
                    String stable=checkedFavorite(confirmation,proof,current);
                    if(primary.hiddenFavorites.read(stable).contains(proof.naturalKey())){
                        // If a prior removal was interrupted, purge a never-dispatched old favorite
                        // before any new action reveals it. Attempted entries stay read-only.
                        primary.cancelFavoriteTicket(stable,proof.naturalKey());
                        overflow.cancelFavoriteTicket(stable,proof.naturalKey());
                    }
                    boolean identity;
                    try{identity=stable.equals(authority.lease().owner);}
                    catch(NativeSessionAuthority.Failure missing){identity=false;}
                    String first=primary.pendingState(),second=overflow.pendingState();
                    if(identity&&"noPending".equals(first)&&"noPending".equals(second))
                        out[0]=primary.confirmFavorite(stable,proof,current,true);
                    else if(identity&&"noPending".equals(second))
                        out[0]=overflow.confirmFavorite(stable,proof,current,true);
                    else out[0]=primary.confirmFavorite(stable,proof,current,false);
                }catch(Exception failure){fail[0]=failure;}
            }
        });
        if(fail[0]!=null)throw fail[0];return out[0];
    }
    String hideFavorite(NativeConfirmation confirmation,FavoriteStringTicket.Ticket proof,
                        FavoriteStringTicket.Scope current)throws Exception{
        String[] out={null};Exception[] fail={null};
        authority.commitLocalEdit(confirmation.local,()->{
            synchronized(journal){
                try{
                    String stable=checkedFavorite(confirmation,proof,current);
                    if(!journal.data.isFile()||!journal.readyForExplicitMeal())throw new java.io.IOException("本地账本需核对");
                    Map<String,Object> raw=R1Json.object(Journal.read(journal.data));
                    if(FavoriteStringTicket.consumeNativeStar(proof,current,raw).state!=FavoriteStringTicket.State.ALREADY_PRESENT){
                        out[0]="localReview";return;
                    }
                    String key=proof.naturalKey();
                    Set<String> before=primary.hiddenFavorites.read(stable);
                    Set<String> next=new java.util.HashSet<>(before);next.add(key);
                    if(!primary.hiddenFavorites.replaceIfMatching(stable,before,next)){
                        out[0]="localReview";return;
                    }
                    try{
                        String first=primary.cancelFavoriteTicket(stable,key), second=overflow.cancelFavoriteTicket(stable,key);
                        out[0]="awaitingReadback".equals(first)||"awaitingReadback".equals(second)?"localHiddenAwaitingReadback":"localHidden";
                    }catch(Exception deferred){
                        // Already durable hidden; readExplicitSave still refuses this key on restart.
                        out[0]="localHiddenPendingReview";
                    }
                }catch(Exception failure){fail[0]=failure;}
            }
        });
        if(fail[0]!=null)throw fail[0];return out[0];
    }
    private String checkedFavorite(NativeConfirmation c,FavoriteStringTicket.Ticket proof,FavoriteStringTicket.Scope current)throws Exception{
        String stable=c.local.documentOwner;
        if(c.used||proof==null||current==null||!proof.canUse(current)||!stable.equals(current.owner)||
            !c.restoreEpoch.equals(current.restore)||!c.restoreEpoch.equals(restoreEpoch())||!stable.equals(owner.inspect().boundOwner))
            throw new NativeSessionAuthority.Failure(NativeSessionAuthority.Kind.STALE);
        c.used=true;return stable;
    }

    // A recorded meal delete wins over an unsettled edit of the same id:
    // uploading it would resurrect the deleted row.
    private boolean deletePending(NativeRecordGate.Edit edit){
        if(edit==null||!"meals".equals(edit.table)||edit.id==null)return false;
        try{return new NativeMealDeletions(journal,metadata,fsync,null,null).holds(edit.id);}
        catch(Exception unreadable){return true;}
    }
    NativeRecordGate.Outcome sendPrimary(long floor)throws Exception{
        NativeRecordGate.Edit p=primary.readExplicitSave();
        if(p==null)return NativeRecordGate.Outcome.KIND_UNSUPPORTED;
        if(deletePending(p))return NativeRecordGate.Outcome.REVIEW;
        NativeRecordGate.Outcome result=firstGate.submit(floor);
        primary.settle(p,result);return result;
    }
    NativeRecordGate.Outcome sendOverflow(long floor)throws Exception{
        // Keep the next slot local while a previous attempt is still only
        // uncertain. Reconciliation never calls this method implicitly.
        if(!"noPending".equals(primary.pendingState()))return NativeRecordGate.Outcome.REVIEW;
        NativeRecordGate.Edit p=overflow.readExplicitSave();
        if(p==null)return NativeRecordGate.Outcome.KIND_UNSUPPORTED;
        if(deletePending(p))return NativeRecordGate.Outcome.REVIEW;
        NativeRecordGate.Outcome result=secondGate.submit(floor);
        overflow.settle(p,result);return result;
    }
    NativeExerciseOutbox recordOutbox(String table){
        return "exercises".equals(table)?exerciseOutbox:"weights".equals(table)?weightOutbox:"customFoods".equals(table)?foodOutbox:null;
    }
    NativeRecordGate.Outcome sendExact(String owner,String table,String id,long floor,
                                      java.util.function.BooleanSupplier live)throws Exception{
        if(!live.getAsBoolean()||owner==null||!owner.equals(this.owner.inspect().boundOwner))return NativeRecordGate.Outcome.STALE;
        if("meals".equals(table))return queue.sendOne(owner,id,floor,live);
        NativeExerciseOutbox lane=recordOutbox(table);
        if(lane!=null){
            NativeRecordGate.Outcome exact=lane.send(owner,restoreEpoch(),id,floor,live);
            if(exact!=NativeRecordGate.Outcome.KIND_UNSUPPORTED)return exact;
        }
        for(NativeMealJournal target:new NativeMealJournal[]{primary,overflow}){
            NativeRecordGate.Edit known=target.readExplicitSave();
            if(known!=null&&owner.equals(known.owner)&&table.equals(known.table)&&id.equals(known.id))
                return processSlot(target,owner,floor,live);
        }
        return NativeRecordGate.Outcome.KIND_UNSUPPORTED;
    }
    private NativeRecordGate.Outcome processSlot(NativeMealJournal target,String owner,long floor,
                                                  java.util.function.BooleanSupplier live)throws Exception{
        if(!live.getAsBoolean())return NativeRecordGate.Outcome.STALE;
        NativeRecordGate.Edit stored=target.readExplicitSave();
        if(deletePending(stored))return NativeRecordGate.Outcome.REVIEW;
        if(stored!=null&&stored.attempted&&!stored.rejected&&target.mutation(stored)!=null){
            NativeRecordGate.Outcome replayed=(target==primary?firstGate:secondGate).submit(floor,live,stored);
            if(live.getAsBoolean())target.settle(stored,replayed);
            return replayed;
        }
        OldMealReadback.Attempt tried=target.oldUnknownAttempt(owner);
        if(tried!=null){
            OldMealReadback read=new OldMealReadback(authority,wire,new OldMealReadback.Journal(){
                public OldMealReadback.Attempt oldAttempt(String who){return target.oldUnknownAttempt(who);}
                public String restoreEpoch(){return target.restoreEpoch();}
                public boolean retireOldIfUnchanged(OldMealReadback.Attempt a){return target.retireObservedOld(a);}
            });
            OldMealReadback.Outcome seen=read.reconcile(owner,live);
            return seen==OldMealReadback.Outcome.MATCH_OBSERVED?NativeRecordGate.Outcome.ALREADY_VISIBLE:
                seen==OldMealReadback.Outcome.STALE?NativeRecordGate.Outcome.STALE:NativeRecordGate.Outcome.UNCONFIRMED;
        }
        String pending=target.pendingState();
        if("noPending".equals(pending))return NativeRecordGate.Outcome.KIND_UNSUPPORTED;
        if(!"previousEditPending".equals(pending))return NativeRecordGate.Outcome.REVIEW;
        NativeRecordGate.Edit known=target.readExplicitSave();
        if(known==null||known.attempted||known.rejected||!owner.equals(known.owner))return NativeRecordGate.Outcome.REVIEW;
        NativeRecordGate.Outcome result=(target==primary?firstGate:secondGate).submit(floor,live,known);
        if(!live.getAsBoolean())return NativeRecordGate.Outcome.STALE;
        target.settle(known,result);
        return result;
    }
    /** Reconnect is a queue summary, never a receipt for the currently submitted row. */
    NativeRecordGate.Outcome reconnect(String owner,long verifiedRevision,java.util.function.BooleanSupplier live)throws Exception{
        if(owner==null||!owner.equals(this.owner.inspect().boundOwner))return NativeRecordGate.Outcome.STALE;
        NativeRecordGate.Outcome aggregate=NativeRecordGate.Outcome.KIND_UNSUPPORTED;
        for(NativeMealJournal slot:new NativeMealJournal[]{primary,overflow}){
            if(!live.getAsBoolean())return NativeRecordGate.Outcome.STALE;
            NativeRecordGate.Outcome result;
            try{result=processSlot(slot,owner,verifiedRevision,live);}
            catch(java.io.IOException uncertain){result=NativeRecordGate.Outcome.UNCONFIRMED;}
            aggregate=combine(aggregate,result);
        }
        if(queue.pending()&&live.getAsBoolean())aggregate=combine(aggregate,queue.drain(owner,verifiedRevision,live));
        for(NativeExerciseOutbox lane:new NativeExerciseOutbox[]{weightOutbox,foodOutbox})
            if(live.getAsBoolean())aggregate=combine(aggregate,lane.send(owner,restoreEpoch(),null,verifiedRevision,live));
        return aggregate;
    }
    private static NativeRecordGate.Outcome combine(NativeRecordGate.Outcome a,NativeRecordGate.Outcome b){
        if(a==NativeRecordGate.Outcome.UNCONFIRMED||b==NativeRecordGate.Outcome.UNCONFIRMED)return NativeRecordGate.Outcome.UNCONFIRMED;
        if(a==NativeRecordGate.Outcome.REVIEW||b==NativeRecordGate.Outcome.REVIEW)return NativeRecordGate.Outcome.REVIEW;
        return b==NativeRecordGate.Outcome.KIND_UNSUPPORTED?a:b;
    }
    void onFavoriteReceipt(java.util.function.Consumer<String> sink){
        primary.favoriteConfirmed=sink;overflow.favoriteConfirmed=sink;
    }
    OldMealReadback.Outcome inspectOldOnly(String stableOwner)throws Exception{
        if(stableOwner==null||!stableOwner.equals(owner.inspect().boundOwner))return OldMealReadback.Outcome.STALE;
        return receipts.reconcile(stableOwner);
    }
    public OldMealReadback.Attempt oldAttempt(String stableOwner){
        synchronized(journal){
            OldMealReadback.Attempt old=primary.oldUnknownAttempt(stableOwner);
            return old!=null?old:overflow.oldUnknownAttempt(stableOwner);
        }
    }
    public String restoreEpoch(){return primary.restoreEpoch();}
    public boolean retireOldIfUnchanged(OldMealReadback.Attempt expected){
        synchronized(journal){return primary.retireObservedOld(expected)||overflow.retireObservedOld(expected);}
    }
    interface Restoration {void restore()throws Exception;}
    void restoreThroughNativeFixture(Restoration action)throws Exception{
        synchronized(journal){
            NativeMealJournal.RestoreHold first=primary.holdBeforeRestore(),second;
            try{second=overflow.holdBeforeRestore();}
            catch(Exception badHold){
                // The restore has not started; do not silently strand or
                // delete the first queue if the second hold failed.
                primary.resumeAfterFailedRestore(first);
                throw badHold;
            }
            try{action.restore();}
            catch(Exception failed){
                primary.resumeAfterFailedRestore(first);overflow.resumeAfterFailedRestore(second);throw failed;
            }
            primary.advanceRestoreEpoch();
        }
    }
}
