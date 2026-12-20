package cn.lean.journal;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.regex.*;

/**
 * Manual and quick meal edits share this lane. One durable, row-scoped
 * NativeMealJournal per UUID. The ordered filename IS the index: atomic ticket
 * replacement cannot leave an independently updated index pointing at stale data.
 * A conflict may freeze one UUID but does not grant or suppress its neighbours.
 */
final class NativeQuickOutbox {
    private static final String DIR="lean-quick-meals-v2";
    private static final Pattern FILE=Pattern.compile("([0-9]{16})-([0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12})[.]json");
    // Existing tickets cap at 16 KiB. Limit total private metadata to 8 MiB.
    static final int MAX=512;
    private final NativeSessionAuthority auth;
    private final AndroidR1Transport transport;
    private final Journal journal;
    private final File meta;
    private final SessionSignOutFence.DirectorySync durable;
    private final JournalFirstPullStore owners;
    NativeQuickOutbox(NativeSessionAuthority a,AndroidR1Transport wire,Journal j,File metadata,SessionSignOutFence.DirectorySync sync){
        auth=a;transport=wire;journal=j;meta=metadata;durable=sync;
        owners=new JournalFirstPullStore(journal,meta);
    }
    private static void require(boolean ok)throws IOException{
        if(!ok)throw new IOException("饮食待同步记录需核对");
    }
    static Map<String,File> inspect(File meta)throws IOException{
        Map<String,File> slots=new LinkedHashMap<>();
        File root=new File(meta,DIR);
        java.nio.file.attribute.BasicFileAttributes a=SessionSignOutFence.attributes(root.toPath());
        if(a==null)return slots;
        require(a.isDirectory()&&root.getCanonicalFile().equals(root.getAbsoluteFile()));
        String[] names=root.list();require(names!=null);Arrays.sort(names);
        String last="";
        for(String name:names){
            if(name.matches("lean-[a-zA-Z0-9_-]+[.]part"))continue; // interrupted Journal.put, never a ticket
            Matcher m=FILE.matcher(name);
            require(m.matches()&&slots.size()<MAX&&!m.group(1).equals(last));
            File file=new File(root,name);
            require(Files.isRegularFile(file.toPath(),LinkOption.NOFOLLOW_LINKS)&&slots.put(m.group(2),file)==null);
            last=m.group(1);
        }
        return slots;
    }
    static boolean holds(File meta,String id)throws IOException{
        Map<String,File> all=inspect(meta);return id==null?!all.isEmpty():all.containsKey(id.toLowerCase(Locale.ROOT));
    }
    // An edit slot whose row's tombstone is already installed locally can
    // never land: uploading it would only park in REVIEW, and its mere
    // presence blocks restore. This happens when the delete intent retired
    // before the slot was cleaned up. Remove such orphans wherever the
    // outbox is consulted; retiring/approved slots keep their own lane.
    private void retireOrphanSlots(){
        synchronized(journal){
            try{
                Map<String,File> all=inspect(meta);
                if(all.isEmpty()||!journal.readyForExplicitMeal()||!journal.data.isFile())return;
                Map<String,Object> local=R1Json.object(Journal.read(journal.data));
                for(Map.Entry<String,File> e:all.entrySet()){
                    try{
                        if(!NativeMealDeletions.marked(local,e.getKey()))continue;
                        Map<String,Object> p=R1Json.object(Journal.read(
                            Files.newInputStream(e.getValue().toPath(),LinkOption.NOFOLLOW_LINKS),16384));
                        if("retiring".equals(p.get("phase"))||p.containsKey("approvedAfter"))continue;
                        if(Files.deleteIfExists(e.getValue().toPath()))
                            durable.sync(e.getValue().getParentFile().toPath());
                    }catch(Exception ignored){/* one damaged slot must not block the rest */}
                }
            }catch(Exception ignored){/* cleanup is best-effort; upload lane still guards */}
        }
    }
    boolean pending(){
        synchronized(journal){
            retireOrphanSlots();
            try{return holds(meta,null);}catch(IOException bad){return true;}
        }
    }
    private NativeMealJournal slot(File file){return new NativeMealJournal(journal,meta,durable,file);}
    Map<String,String> status()throws Exception{
        synchronized(journal){
            retireOrphanSlots();
            Map<String,File> all=inspect(meta);
            if(all.isEmpty())return Collections.emptyMap();
            String owner=owners.inspect().boundOwner;
            Map<String,String> state=new LinkedHashMap<>();
            for(Map.Entry<String,File> e:all.entrySet()){
                String code="review";
                try{
                    NativeMealJournal item=slot(e.getValue());
                    if(item.recoverApproved(owner,e.getKey()))continue;
                    code=item.shortcutStatus(owner,e.getKey());
                }catch(Exception damaged){}
                state.put(e.getKey(),code);
            }
            return state;
        }
    }
    // Manual and shortcut edits share one durable ordered slot per UUID.
    // A newer local save may replace only an unsent, verified slot; its oldest
    // preimage, order, and owner/restore generation remain unchanged.
    NativeMealJournal.LocalSave manual(String owner,String editId,Map<String,Object> fields,Set<String> catalogue)throws Exception{
        synchronized(journal){
            require(owner.equals(owners.inspect().boundOwner));
            String id=editId==null?UUID.randomUUID().toString():editId;
            require(NativeMealDeletions.validId(id));
            Map<String,File> all=inspect(meta);
            File file=all.get(id.toLowerCase(Locale.ROOT));
            if(file==null){
                if(all.size()>=MAX)return new NativeMealJournal.LocalSave("quickFull",null);
                file=allocate(all,id.toLowerCase(Locale.ROOT));
            }else if(editId==null||slot(file).manualProofRequired(owner)||
                !slot(file).canChainShortcut(owner,id,true))return new NativeMealJournal.LocalSave("quickReview",null);
            return new NativeMealJournal(journal,meta,durable,file,catalogue).storeManual(owner,editId,fields,id);
        }
    }
    /**
     * Queue a row that already exists locally but has no ticket yet, with an
     * explicit old image (null = new to the cloud). Used by catalog-add
     * merges into stranded rows and by the stranded-row sweep. An existing
     * ticket always wins; adoption never replaces it.
     */
    NativeMealJournal.LocalSave manualAdopt(String owner,String id,Map<String,Object> fields,
                                            Map<String,Object> oldImage,boolean emptyBinding)throws Exception{
        synchronized(journal){
            require(owner.equals(owners.inspect().boundOwner));
            require(NativeMealDeletions.validId(id));
            Map<String,File> all=inspect(meta);
            if(all.containsKey(id.toLowerCase(Locale.ROOT)))
                return new NativeMealJournal.LocalSave("quickReview",null);
            if(all.size()>=MAX)return new NativeMealJournal.LocalSave("quickFull",null);
            File file=allocate(all,id.toLowerCase(Locale.ROOT));
            return slot(file).storeAdopted(owner,id,fields,oldImage,emptyBinding);
        }
    }
    boolean refreshUnsent(String owner,String id,Map<String,Object> row)throws Exception{
        synchronized(journal){
            File file=inspect(meta).get(id.toLowerCase(Locale.ROOT));
            return file!=null&&slot(file).refreshUnsent(owner,"meals",id,row);
        }
    }
    boolean holdsId(String id){
        synchronized(journal){
            try{return id!=null&&inspect(meta).containsKey(id.toLowerCase(Locale.ROOT));}
            catch(Exception damaged){return true;}
        }
    }
    private File allocate(Map<String,File> all,String id)throws Exception{
        File root=new File(meta,DIR);
        if(SessionSignOutFence.attributes(root.toPath())==null){
            Files.createDirectory(root.toPath());durable.sync(meta.toPath());
        }
        long seq=1;
        for(File f:all.values())seq=Long.parseLong(f.getName().substring(0,16))+1;
        require(seq<10000000000000000L);
        File file=new File(root,String.format(Locale.ROOT,"%016d-%s.json",seq,id));
        require(FILE.matcher(file.getName()).matches()&&SessionSignOutFence.attributes(file.toPath())==null);
        return file;
    }
    NativeMealJournal.LocalSave commit(NativeQuickMeal.Chosen choice,Map<String,Object> target)throws Exception{
        synchronized(journal){
            String owner=choice.scope.documentOwner;
            require(owner.equals(owners.inspect().boundOwner));
            Map<String,File> all=inspect(meta);
            String id=((String)target.get("id")).toLowerCase(Locale.ROOT);
            File file=all.get(id);
            if(file!=null){
                NativeMealJournal current=slot(file);
                if("repeat".equals(choice.action)||!"pending".equals(current.shortcutStatus(owner,id)))
                    return new NativeMealJournal.LocalSave("quickReview",null);
                if(!current.canChainShortcut(owner,choice.id,true))return new NativeMealJournal.LocalSave("busy",null);
                return current.confirmShortcut(choice,target);
            }
            if(all.size()>=MAX)return new NativeMealJournal.LocalSave("quickFull",null);
            file=allocate(all,id);
            return slot(file).confirmShortcut(choice,target);
        }
    }
    private NativeRecordGate.Outcome one(final NativeMealJournal s,String owner,String id,
                                          long floor,BooleanSupplier live)throws Exception{
        // A recorded meal delete wins over any unsettled edit of the same id:
        // never upload it again (that would resurrect the deleted row). The
        // delete drain retires this slot once the tombstone is observed.
        retireOrphanSlots();
        synchronized(journal){
            // The orphan cleanup may have just removed this very slot (its
            // tombstone is installed): that is a settled delete, not REVIEW.
            try{if(inspect(meta).get(id)==null)return NativeRecordGate.Outcome.ALREADY_VISIBLE;}
            catch(Exception ignored){}
        }
        try{
            if(new NativeMealDeletions(journal,meta,durable,null,null).holds(id))
                return NativeRecordGate.Outcome.REVIEW;
        }catch(Exception unreadable){return NativeRecordGate.Outcome.REVIEW;}
        if(s.recoverApproved(owner,id))return NativeRecordGate.Outcome.REVIEW;
        if(s.manualProofRequired(owner))return NativeRecordGate.Outcome.REVIEW;
        String phase=s.shortcutStatus(owner,id);
        if("review".equals(phase))return NativeRecordGate.Outcome.REVIEW;
        NativeRecordGate.Edit known=s.readExplicitSave();
        if(known==null||!known.exactMeal||!owner.equals(known.owner)||
            !id.equals(known.id.toLowerCase(Locale.ROOT))||!"meals".equals(known.table))return NativeRecordGate.Outcome.REVIEW;
        if(known.attempted&&s.mutation(known)==null){
            OldMealReadback reader=new OldMealReadback(auth,transport,new OldMealReadback.Journal(){
                public OldMealReadback.Attempt oldAttempt(String who){return s.oldUnknownAttempt(who);}
                public String restoreEpoch(){return s.restoreEpoch();}
                public boolean retireOldIfUnchanged(OldMealReadback.Attempt a){return s.retireObservedOld(a);}
                public void diverged(OldMealReadback.Attempt a,AndroidR1Transport.Ledger fresh){
                    if(live.getAsBoolean()&&fresh.revision>=floor)s.isolateUnknown(a,fresh);
                }
            });
            OldMealReadback.Outcome seen=reader.reconcile(owner,live);
            if(seen==OldMealReadback.Outcome.REVIEW&&"review".equals(s.shortcutStatus(owner,id)))
                return NativeRecordGate.Outcome.REVIEW;
            return seen==OldMealReadback.Outcome.MATCH_OBSERVED?NativeRecordGate.Outcome.ALREADY_VISIBLE:
                seen==OldMealReadback.Outcome.STALE?NativeRecordGate.Outcome.STALE:NativeRecordGate.Outcome.UNCONFIRMED;
        }
        NativeRecordGate.Outcome sent=NativeRecordGate.Outcome.STALE;
        for(int n=0;n<3&&live.getAsBoolean()&&sent==NativeRecordGate.Outcome.STALE;n++){
            if(s.generation()!=known.generation)return NativeRecordGate.Outcome.STALE;
            sent=new NativeRecordGate(auth,transport,s).submit(floor,live,known);
        }
        if(!live.getAsBoolean())return NativeRecordGate.Outcome.STALE;
        if(sent==NativeRecordGate.Outcome.REVIEW)s.holdShortcut(known);
        else s.settle(known,sent);
        return sent;
    }
    synchronized NativeRecordGate.Outcome sendOne(String owner,String id,long floor,BooleanSupplier live)throws Exception{
        if(owner==null||!NativeMealDeletions.validId(id)||!live.getAsBoolean())return NativeRecordGate.Outcome.STALE;
        String key=id.toLowerCase(Locale.ROOT);
        final File file;
        synchronized(journal){
            if(!owner.equals(owners.inspect().boundOwner))return NativeRecordGate.Outcome.STALE;
            file=inspect(meta).get(key);
        }
        return file==null?NativeRecordGate.Outcome.KIND_UNSUPPORTED:one(slot(file),owner,key,floor,live);
    }
    // Called only by a bound, foreground reconnect permit or a native shortcut save.
    // Snapshot under the journal lock, then do all transport work outside that lock.
    synchronized NativeRecordGate.Outcome drain(String owner,long floor,BooleanSupplier live)throws Exception{
        if(owner==null||!live.getAsBoolean())return NativeRecordGate.Outcome.STALE;
        final Map<String,File> all;
        synchronized(journal){
            if(!owner.equals(owners.inspect().boundOwner))return NativeRecordGate.Outcome.STALE;
            all=inspect(meta);
        }
        NativeRecordGate.Outcome latest=NativeRecordGate.Outcome.KIND_UNSUPPORTED;
        boolean review=false,unknown=false;
        for(Map.Entry<String,File> e:all.entrySet()){
            if(!live.getAsBoolean())return NativeRecordGate.Outcome.STALE;
            NativeRecordGate.Outcome result;
            try{result=one(slot(e.getValue()),owner,e.getKey(),floor,live);}
            catch(NativeSessionAuthority.Failure bad){
                if(bad.kind==NativeSessionAuthority.Kind.OFFLINE)return NativeRecordGate.Outcome.OFFLINE;
                throw bad; // never continue after an identity failure
            }catch(IOException bad){review=true;continue;}
            switch(result){
                case REVIEW:review=true;break;
                case UNCONFIRMED:unknown=true;break;
                case OFFLINE:case STALE:return result;
                case APPLIED_CLOUD:case ALREADY_VISIBLE:latest=result;break;
                default:review=true;
            }
        }
        if(unknown)return NativeRecordGate.Outcome.UNCONFIRMED;
        if(review||pending())return NativeRecordGate.Outcome.REVIEW;
        return latest;
    }
}
