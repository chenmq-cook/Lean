package cn.lean.journal;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/** Explicit native additions only. New rows have an independent owner/restore-epoch durable lane. */
final class NativeExerciseOutbox {
    private static final int CAP=16;
    private final File meta;
    private final String table;
    private final Journal journal;
    private final SessionSignOutFence.DirectorySync durable;
    private final JournalFirstPullStore ownerState;
    private final NativeSessionAuthority authority;
    private final AndroidR1Transport transport;
    private final AtomicBoolean draining=new AtomicBoolean();
    NativeExerciseOutbox(Journal journal,File meta,SessionSignOutFence.DirectorySync sync,
                        NativeSessionAuthority auth,AndroidR1Transport transport){
        this(journal,meta,sync,auth,transport,"exercises");
    }
    NativeExerciseOutbox(Journal journal,File meta,SessionSignOutFence.DirectorySync sync,NativeSessionAuthority auth,
                         AndroidR1Transport transport,String table){
        this.table=table;
        this.journal=journal;this.meta=meta;this.durable=sync;this.authority=auth;this.transport=transport;
        ownerState=new JournalFirstPullStore(journal,meta);
    }
    static void protectGenericSave(Map<String,Object> before,Map<String,Object> next)throws IOException{
        for(String entity:Arrays.asList("exercises","weights","customFoods")){
            Object list=before.get(entity);
            if(!(list instanceof List))continue;
            for(Object item:(List<?>)list){
                if(!(item instanceof Map))continue;
                Object id=R1Json.map(item).get("id");
                if(id instanceof String&&NativeMealDeletions.validId((String)id)&&NativeRecordGate.rawRow(next,entity,(String)id)==null)
                    throw new IOException("请使用对应记录的删除按钮。");
            }
            if(next.get(entity) instanceof List)for(Object item:(List<?>)next.get(entity)){
                if(!(item instanceof Map))continue;
                Object id=R1Json.map(item).get("id");
                if(id instanceof String&&NativeMealDeletions.validId((String)id)&&marked(before,entity,(String)id))
                    throw new IOException("这条记录已在云端删除。");
            }
        }
    }
    private Path removals(String owner,String epoch,boolean create)throws Exception{
        if(!OwnerCloudArea.validOwner(owner)||epoch==null||!owner.equals(ownerState.inspect().boundOwner))return null;
        Path root=child(meta.toPath(),"exercises".equals(table)?"lean-exercise-removals-v1":"lean-scoped-"+table+"-removals-v1",create);
        return root==null?null:child(root,SessionSignOutFence.ownerDigest("exercise_"+owner+"_"+epoch),create);
    }
    private Path upsertProof(String owner,String epoch,String id,boolean create)throws Exception{
        if(!NativeMealDeletions.validId(id)||!owner.equals(ownerState.inspect().boundOwner)||
           !epoch.equals(new NativeMealJournal(journal,meta,durable).restoreEpoch()))return null;
        Path root=child(meta.toPath(),"lean-record-ack-"+table+"-v1",create);
        if(root==null)return null;
        Path bind=child(root,SessionSignOutFence.ownerDigest("exercise_"+owner+"_"+epoch),create);
        return bind==null?null:bind.resolve(id+".json");
    }
    private boolean sameDeletionRow(Map<String,Object> a,Map<String,Object> b){
        Map<String,Object> left=new LinkedHashMap<>(a),right=new LinkedHashMap<>(b);
        left.remove("photo");right.remove("photo");
        if("customFoods".equals(table)){left.remove("uses");right.remove("uses");}
        return VerifiedBatch.same(left,right);
    }
    private static Long proofRevision(Object value){
        if(!(value instanceof Long||value instanceof Integer))return null;
        long n=((Number)value).longValue();
        return n>=0&&n<=RebuiltSync.SAFE_REV?n:null;
    }
    private Long acknowledgedVersion(String owner,String epoch,String id,Map<String,Object> row)throws Exception{
        Path p=upsertProof(owner,epoch,id,false);
        if(p==null||!Files.isRegularFile(p,LinkOption.NOFOLLOW_LINKS))return null;
        Map<String,Object> proof=R1Json.object(Journal.read(Files.newInputStream(p,LinkOption.NOFOLLOW_LINKS),128*1024));
        return owner.equals(proof.get("owner"))&&epoch.equals(proof.get("epoch"))&&table.equals(proof.get("entity"))&&
            id.equals(proof.get("id"))&&proof.get("row") instanceof Map&&sameDeletionRow(row,R1Json.map(proof.get("row")))?
            proofRevision(proof.get("revision")):null;
    }
    private void rememberUpsert(String owner,String epoch,String id,Map<String,Object> request,AndroidR1Transport.Ack ack)throws Exception{
        synchronized(journal){
            if(!table.equals(request.get("entity"))||!id.equalsIgnoreCase(String.valueOf(request.get("id")))||!"upsert".equals(request.get("op"))||
               !(request.get("row") instanceof Map))throw new IOException("记录回执需核对");
            Path p=upsertProof(owner,epoch,id,true);
            if(p==null)throw new IOException("记录回执归属已变化");
            Map<String,Object> proof=new LinkedHashMap<>();
            proof.put("owner",owner);proof.put("epoch",epoch);proof.put("entity",table);proof.put("id",id);
            proof.put("revision",ack.revision);
            Map<String,Object> row=new LinkedHashMap<>(R1Json.map(request.get("row")));
            row.remove("photo");
            proof.put("row",row);
            saveRemoval(p,proof);
        }
    }
    private Path cloudChoice(AndroidR1Foreground.Binding s,String id,boolean make)throws Exception{
        Path root=child(meta.toPath(),"lean-record-cloud-choice-"+table+"-v1",false);
        if(root==null&&!make)return null;
        if(!NativeMealDeletions.validId(id)||!s.owner.equals(ownerState.inspect().boundOwner)||
           !s.restoreEpoch.equals(new NativeMealJournal(journal,meta,durable).restoreEpoch()))return null;
        if(root==null)root=child(meta.toPath(),"lean-record-cloud-choice-"+table+"-v1",true);
        Path dir=child(root,SessionSignOutFence.ownerDigest("exercise_"+s.owner+"_"+s.restoreEpoch),make);
        return dir==null?null:dir.resolve(id.toLowerCase(Locale.ROOT)+".json");
    }
    ScopedRecordReceive.Accepted cloudChoice(AndroidR1Foreground.Binding s,String id)throws Exception{
        Path path=cloudChoice(s,id,false);
        if(path==null||SessionSignOutFence.attributes(path)==null)return null;
        if(!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS))throw new IOException("本机冲突处理记录需核对");
        Map<String,Object> p=R1Json.object(Journal.read(Files.newInputStream(path,LinkOption.NOFOLLOW_LINKS),128*1024));
        Long rev=proofRevision(p.get("revision"));
        if(!s.owner.equals(p.get("owner"))||!s.restoreEpoch.equals(p.get("epoch"))||!table.equals(p.get("entity"))||
           !id.equalsIgnoreCase(String.valueOf(p.get("id")))||rev==null||!(p.get("row") instanceof Map))
            throw new IOException("本机冲突处理记录需核对");
        return new ScopedRecordReceive.Accepted(rev,R1Json.map(p.get("row")));
    }
    private void rememberChoice(AndroidR1Foreground.Binding s,String id,Map<String,Object> row,long rev)throws Exception{
        Path path=cloudChoice(s,id,true);
        if(path==null)throw new IOException("账本已切换");
        Map<String,Object> proof=new LinkedHashMap<>();
        proof.put("owner",s.owner);proof.put("epoch",s.restoreEpoch);proof.put("entity",table);
        proof.put("id",id);proof.put("revision",rev);proof.put("row",row);
        saveRemoval(path,proof);
    }
    private static boolean held(Map<String,Object> t){
        return t!=null&&!t.containsKey("ack")&&(t.get("reviewReason") instanceof String||Boolean.TRUE.equals(t.get("rejected")));
    }
    private static boolean restorable(Map<String,Object> t){
        // A durable request with unknown outcome might still commit. Never race it.
        return held(t)&&(!t.containsKey("request")||Boolean.TRUE.equals(t.get("rejected")));
    }
    static final class Review {
        final String localHash,ticketHash;
        final Map<String,Object> prior;
        Review(String a,String b,Map<String,Object> row){localHash=a;ticketHash=b;prior=row;}
    }
    boolean acceptsReviewCloud(AndroidR1Foreground.Binding s,AndroidR1Transport.Ledger proof){
        return acceptsRemovalProof(s.owner,s.restoreEpoch,proof);
    }
    private boolean inFlight(AndroidR1Foreground.Binding s,String id)throws Exception{
        Path a=scope(s.owner,s.restoreEpoch,false);
        return a!=null&&!"noPending".equals(entry(a.resolve(id+".json")).pendingState());
    }
    List<Map<String,Object>> reviewRows(AndroidR1Foreground.Binding s)throws Exception{
        synchronized(journal){
            List<Map<String,Object>> out=new ArrayList<>();
            if(!journal.readyForExplicitMeal())return out;
            for(Path path:removalFiles(removals(s.owner,s.restoreEpoch,false)))try{
                Map<String,Object> task=recoverRemoval(path,s.owner,s.restoreEpoch);
                if(!held(task)||!(task.get("expected") instanceof Map))continue;
                Map<String,Object> row=R1Json.map(task.get("expected"));
                String label="weights".equals(table)?"体重记录":NativeScopedDeleteReview.text(row.get("customFoods".equals(table)?"n":"name"));
                String date="customFoods".equals(table)?"":NativeScopedDeleteReview.text(row.get("date"));
                Map<String,Object> info=new LinkedHashMap<>();
                info.put("table",table);info.put("id",task.get("id"));info.put("label",label);info.put("date",date);out.add(info);
            }catch(IOException invalid){/* a damaged intent is not an actionable locator */}
            return out;
        }
    }
    Review review(AndroidR1Foreground.Binding s,String id)throws Exception{
        synchronized(journal){
            Path dir=removals(s.owner,s.restoreEpoch,false);
            if(dir==null||!journal.readyForExplicitMeal()||inFlight(s,id))return null;
            Map<String,Object> task=recoverRemoval(dir.resolve(id+".json"),s.owner,s.restoreEpoch);
            return !restorable(task)||!(task.get("expected") instanceof Map)?null:
                new Review(stamp(Journal.read(journal.data)),stamp(R1Json.bytes(task,128*1024)),R1Json.map(task.get("expected")));
        }
    }
    private static boolean sameNatural(String t,Map<String,Object> x,Map<String,Object> y){
        String key="weights".equals(t)?"date":"customFoods".equals(t)?"n":null;
        return key!=null&&x.get(key) instanceof String&&y.get(key) instanceof String&&
            ((String)x.get(key)).trim().equalsIgnoreCase(((String)y.get(key)).trim());
    }
    static Map<String,Object> cloudReviewRow(String t,String id,Map<String,Object> doc)throws IOException{
        if(doc==null||!NativeScopedDeleteReview.TABLES.contains(t)||!NativeMealDeletions.validId(id)||
           !NativeRecordGate.strictMarks(doc,t,id))return null;
        Map<String,Object> row=NativeRecordGate.rawRow(doc,t,id);
        if(row==null||row.get("photo")!=null&&!"".equals(row.get("photo")))return null;
        String label="customFoods".equals(t)?"n":"date";
        if(!(row.get(label) instanceof String)||((String)row.get(label)).trim().isEmpty())return null;
        for(Object x:(List<?>)doc.get(t))if(x!=row&&sameNatural(t,row,R1Json.map(x)))return null;
        return row;
    }
    boolean applyReview(AndroidR1Foreground.Binding s,String id,Review prior,AndroidR1Transport.Ledger cloud)throws Exception{
        if(!draining.compareAndSet(false,true))return false;
        try{synchronized(journal){
            Path dir=removals(s.owner,s.restoreEpoch,false);
            if(dir==null||!journal.readyForExplicitMeal()||!acceptsReviewCloud(s,cloud)||inFlight(s,id))return false;
            Path path=dir.resolve(id+".json");
            Map<String,Object> task=recoverRemoval(path,s.owner,s.restoreEpoch);
            if(!restorable(task)||!prior.ticketHash.equals(stamp(R1Json.bytes(task,128*1024))))return false;
            byte[] before=Journal.read(journal.data);
            if(!prior.localHash.equals(stamp(before)))return false;
            Map<String,Object> local=R1Json.object(before),row=cloudReviewRow(table,id,cloud.data());
            if(row==null||!NativeRecordGate.strictMarks(local,table,id)||NativeRecordGate.rawRow(local,table,id)!=null)return false;
            ScopedRecordReceive.Accepted known=cloudChoice(s,id);
            if(known!=null&&(cloud.revision<known.revision||cloud.revision==known.revision&&!VerifiedBatch.same(known.row,row)))return false;
            List<Object> records=new ArrayList<>((List<?>)local.get(table));
            for(Object x:records)if(!(x instanceof Map)||sameNatural(table,row,R1Json.map(x)))return false;
            records.add(row);Map<String,Object> next=new LinkedHashMap<>(local);next.put(table,records);
            byte[] after=R1Json.bytes(next,Journal.MAX_DOC);
            task.put("phase","restoring");task.put("restoreBefore",prior.localHash);
            task.put("restoreAfter",stamp(after));task.put("restoreRevision",cloud.revision);
            saveRemoval(path,task);
            return journal.applyExplicitNativeRecord(before,after)&&recoverRemoval(path,s.owner,s.restoreEpoch)==null;
        }}finally{draining.set(false);}
    }
    private static String stamp(byte[] data)throws Exception{
        StringBuilder out=new StringBuilder();
        for(byte b:java.security.MessageDigest.getInstance("SHA-256").digest(data))out.append(String.format(Locale.ROOT,"%02x",b&255));
        return out.toString();
    }
    private void saveRemoval(Path file,Map<String,Object> value)throws Exception{
        Journal.put(file.toFile(),R1Json.bytes(value,128*1024));durable.sync(file.getParent());
    }
    private void clearRemoval(Path file)throws Exception{
        Files.deleteIfExists(file);durable.sync(file.getParent());
    }
    private Map<String,Object> recoverRemoval(Path file,String owner,String epoch)throws Exception{
        if(SessionSignOutFence.attributes(file)==null)return null;
        if(!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS))throw new IOException("运动删除凭据需核对");
        Map<String,Object> task=new LinkedHashMap<>(R1Json.object(Journal.read(Files.newInputStream(file,LinkOption.NOFOLLOW_LINKS),128*1024)));
        String id=(String)task.get("id");
        if(!owner.equals(task.get("owner"))||!epoch.equals(task.get("epoch"))||
           !table.equals(task.containsKey("entity")?task.get("entity"):"exercises")||
           !NativeMealDeletions.validId(id)||!file.getFileName().toString().equals(id+".json")||
           !NativeMealDeletions.validId((String)task.get("op")))throw new IOException("运动删除归属需核对");
        if("restoring".equals(task.get("phase"))){
            byte[] current=Journal.read(journal.data);String hash=stamp(current);
            if(hash.equals(task.get("restoreBefore"))){
                task.put("phase","committed");task.remove("restoreBefore");task.remove("restoreAfter");task.remove("restoreRevision");saveRemoval(file,task);
            }else if(hash.equals(task.get("restoreAfter"))){
                Map<String,Object> row=cloudReviewRow(table,id,R1Json.object(current));
                Long rev=proofRevision(task.get("restoreRevision"));
                if(row==null||rev==null)throw new IOException("恢复这条记录需核对");
                durable.sync(journal.home.toPath());
                rememberChoice(new AndroidR1Foreground.Binding(owner,epoch),id,row,rev);
                if(journal.previous.isFile()){
                    byte[] b=Journal.read(journal.previous);
                    if(stamp(b).equals(task.get("restoreBefore")))NativeSaveEvidence.remember(meta,owner,b,current,durable);
                }
                clearRemoval(file);return null;
            }else throw new IOException("恢复这条记录需核对");
        }
        if("prepared".equals(task.get("phase"))){
            String actual=stamp(Journal.read(journal.data));
            if(actual.equals(task.get("before"))){clearRemoval(file);return null;}
            if(!actual.equals(task.get("after")))throw new IOException("运动删除需核对");
            durable.sync(journal.home.toPath());task.put("phase","committed");saveRemoval(file,task);
        }
        if(!"committed".equals(task.get("phase"))||
            NativeRecordGate.rawRow(R1Json.object(Journal.read(journal.data)),table,id)!=null)
            throw new IOException("运动删除状态需核对");
        if(task.containsKey("ack")&&marked(R1Json.object(Journal.read(journal.data)),table,id)){
            clearRemoval(file);return null;
        }
        if(task.get("cancelOp") instanceof String){
            Path parent=scope(owner,epoch,false);
            if(parent!=null&&!entry(parent.resolve(id+".json")).discardExplicitlyCanceledRecord(owner,table,id,(String)task.get("cancelOp")))
                throw new IOException("已发出的运动不能当作本机取消");
            clearRemoval(file);return null;
        }
        return task;
    }
    NativeMealJournal.LocalSave remove(String owner,String epoch,String day,String id)throws Exception{
        synchronized(journal){
            if(!NativeMealDeletions.validId(id)||!journal.readyForExplicitMeal())return new NativeMealJournal.LocalSave("localReview",null);
            Path parent=removals(owner,epoch,true);
            if(parent==null)return new NativeMealJournal.LocalSave("localReview",null);
            Path file=parent.resolve(id+".json");
            recoverRemovals(owner,epoch);
            if(recoverRemoval(file,owner,epoch)!=null)return new NativeMealJournal.LocalSave("localPending",id);
            if(removalFiles(parent).size()>=512)return new NativeMealJournal.LocalSave("localPendingReview",null);
            byte[] before=Journal.read(journal.data);
            Map<String,Object> local=R1Json.object(before),row=NativeRecordGate.rawRow(local,table,id);
            if(row==null||!id.equals(row.get("id"))||!(("customFoods".equals(table)?row.get("n"):row.get("date")) instanceof String)||
               !day.equals("customFoods".equals(table)?row.get("n"):row.get("date"))||
               !NativeRecordGate.strictMarks(local,table,id))return new NativeMealJournal.LocalSave("localReview",null);
            Path addition=scope(owner,epoch,false);
            Map<String,Object> queued=addition==null?null:entry(addition.resolve(id+".json")).recordCancellation(owner,table,id);
            boolean cancel=queued!=null&&Boolean.FALSE.equals(queued.get("attempted"))&&queued.get("old")==null;
            final List<Object> rows=new ArrayList<>((List<?>)local.get(table));rows.remove(row);
            Map<String,Object> next=new LinkedHashMap<>(local);next.put(table,rows);
            byte[] after=R1Json.bytes(next,Journal.MAX_DOC);
            Map<String,Object> task=new LinkedHashMap<>();
            task.put("owner",owner);task.put("epoch",epoch);task.put("entity",table);task.put("id",id);task.put("op",UUID.randomUUID().toString());
            task.put("expected",new LinkedHashMap<>(row));task.put("phase","prepared");
            if(!cancel){
                Map<String,Object> original=queued!=null&&queued.get("old") instanceof Map?
                    R1Json.map(queued.get("old")):row;
                if(original!=row)task.put("pendingEdit",true);
                Long version=new ConfirmedForegroundBase(journal,meta,durable,(ignored,commit)->null)
                    .deletionRevision(new AndroidR1Foreground.Binding(owner,epoch),table,id,original);
                Long ackVersion;
                try{ackVersion=acknowledgedVersion(owner,epoch,id,original);}
                catch(IOException damaged){ackVersion=null;}
                if(ackVersion!=null&&(version==null||ackVersion>version))version=ackVersion;
                ScopedRecordReceive.Accepted chosen=cloudChoice(new AndroidR1Foreground.Binding(owner,epoch),id);
                if(chosen!=null&&sameDeletionRow(chosen.row,original)&&(version==null||chosen.revision>version))version=chosen.revision;
                if(version!=null)task.put("originalRevision",version);
            }
            task.put("before",stamp(before));task.put("after",stamp(after));
            if(cancel)task.put("cancelOp",queued.get("op"));
            // Prepared is durable before exposing absence; markAttempt cannot race this journal lock.
            saveRemoval(file,task);
            if(!journal.applyExplicitNativeRecord(before,after))return new NativeMealJournal.LocalSave("localReview",null);
            NativeSaveEvidence.remember(meta,owner,before,after,durable);
            recoverRemoval(file,owner,epoch);
            return new NativeMealJournal.LocalSave(cancel?"localCanceled":"localPending",id);
        }
    }
    private List<Path> removalFiles(Path scope)throws Exception{
        List<Path> files=new ArrayList<>();
        if(scope!=null)try(DirectoryStream<Path> stream=Files.newDirectoryStream(scope,"*.json")){
            for(Path p:stream){
                if(files.size()>=512)throw new IOException("运动删除过多，请先联网核对");
                files.add(p);
            }
        }
        Collections.sort(files);return files;
    }
    boolean holdsRemoval(String owner,String epoch,String id)throws Exception{
        synchronized(journal){
            Path parent=removals(owner,epoch,false);
            return parent!=null&&recoverRemoval(parent.resolve(id+".json"),owner,epoch)!=null;
        }
    }
    void recoverRemovals(String owner,String epoch)throws Exception{
        synchronized(journal){
            for(Path file:removalFiles(removals(owner,epoch,false)))recoverRemoval(file,owner,epoch);
        }
    }
    static boolean marked(Map<String,Object> document,String table,String id)throws IOException{
        if(document==null||document.get("_tombstones")==null)return false;
        Object marks=document.get("_tombstones");
        if(!(marks instanceof List))throw new IOException("运动删除标记需核对");
        for(Object item:(List<?>)marks){
            if(!(item instanceof Map))throw new IOException("运动删除标记需核对");
            Map<String,Object> mark=R1Json.map(item);
            if(table.equals(mark.get("entity"))&&id.equalsIgnoreCase(String.valueOf(mark.get("id"))))return true;
        }
        return false;
    }
    private boolean priorAddSettled(NativeMealJournal slot,String owner,AndroidR1Transport.Ledger fresh,Map<String,Object> remote,String id)throws Exception{
        if("noPending".equals(slot.pendingState()))return true;
        OldMealReadback.Attempt old=slot.oldUnknownAttempt(owner);
        if(old==null||!id.equals(old.id)||!table.equals(old.table)||fresh.revision<old.floor)return false;
        if(remote==null&&!marked(fresh.data(),table,id))return false;
        if(remote!=null&&!VerifiedBatch.same(SevenRecordProjection.businessRow(table,remote),old.target))return false;
        // A real authenticated matching row or marker settles this superseded upsert. Never re-POST an ADD after deletion.
        return slot.retireObservedOld(old);
    }
    private boolean acceptsRemovalProof(String owner,String epoch,AndroidR1Transport.Ledger read){
        return new ConfirmedForegroundBase(journal,meta,durable,(ignored,commit)->null)
            .acceptsAuthenticatedProof(new AndroidR1Foreground.Binding(owner,epoch),read);
    }
    private NativeRecordGate.Outcome sendRemoval(Path file,String owner,String epoch,long floor,BooleanSupplier live)throws Exception{
        final Map<String,Object> task;
        synchronized(journal){task=recoverRemoval(file,owner,epoch);}
        if(task==null||task.containsKey("ack"))return NativeRecordGate.Outcome.KIND_UNSUPPORTED;
        final boolean pendingReview=held(task);
        final NativeSessionAuthority.Lease cap=authority.leaseForBoundRead(owner);
        if(cap==null||!live.getAsBoolean())return NativeRecordGate.Outcome.STALE;
        final AndroidR1Transport.Verified who=authority.read(cap,session->{
            try{return transport.verify(AndroidR1Transport.fromBoundSession(session.owner,session.token,session.expires),owner);}
            catch(AndroidR1Transport.Failure e){throw AndroidR1Wiring.fault(e);}
        });
        if(!who.recordMutations)return NativeRecordGate.Outcome.REVIEW; // old server: do not upload a smaller ledger
        AndroidR1Transport.Ledger checked=authority.read(cap,session->{
            try{return transport.get(who,floor);}
            catch(AndroidR1Transport.Failure e){throw AndroidR1Wiring.fault(e);}
        });
        if(!acceptsRemovalProof(owner,epoch,checked))return NativeRecordGate.Outcome.UNCONFIRMED;
        final String id=(String)task.get("id");
        Long ancestor=proofRevision(task.get("originalRevision"));
        boolean missing=ancestor!=null&&checked.revision>ancestor&&NativeRecordGate.rawRow(checked.data(),table,id)==null&&
            !marked(checked.data(),table,id);
        if(pendingReview&&!missing&&NativeRecordGate.rawRow(checked.data(),table,id)!=null){
            // Legacy park: a cloud edit no longer parks a non-meal delete
            // in review (same rule as meals). Clear the park, mint a fresh
            // op for the rebuilt request, and fall through to delete by
            // id against the cloud row as it currently exists.
            synchronized(journal){
                if(!task.equals(recoverRemoval(file,owner,epoch)))
                    return NativeRecordGate.Outcome.STALE;
                task.remove("reviewReason");task.remove("rejected");task.remove("request");
                task.put("op",UUID.randomUUID().toString());
                saveRemoval(file,task);
            }
        }else if(pendingReview||missing){
            // A peer can independently remove the previously conflicting row.
            // Recheck through authenticated GET only; a rejected POST is never replayed.
            if(!missing&&marked(checked.data(),table,id)==false&&
               NativeRecordGate.rawRow(checked.data(),table,id)==null)
                return NativeRecordGate.Outcome.UNCONFIRMED;
            final AndroidR1Transport.Ledger proof=checked;
            final boolean[] current={false};
            authority.apply(cap,()->current[0]=live.getAsBoolean()&&acceptsRemovalProof(owner,epoch,proof));
            synchronized(journal){
                if(!current[0]||!live.getAsBoolean()||!task.equals(recoverRemoval(file,owner,epoch)))
                    return NativeRecordGate.Outcome.STALE;
                if(missing){
                    Path lane=scope(owner,epoch,false);
                    if(lane!=null){
                        NativeMealJournal prior=entry(lane.resolve(id+".json"));
                        if(!"noPending".equals(prior.pendingState())){
                            OldMealReadback.Attempt sent=prior.oldUnknownAttempt(owner);
                            if(sent!=null?proof.revision<sent.floor||!prior.retireObservedOld(sent):
                                !prior.retireKnownUnsentOrRejected(owner))return NativeRecordGate.Outcome.UNCONFIRMED;
                        }
                    }
                    clearRemoval(file);return NativeRecordGate.Outcome.ALREADY_VISIBLE;
                }
                task.put("ack",proof.revision);saveRemoval(file,task);
                recoverRemoval(file,owner,epoch);
                return NativeRecordGate.Outcome.ALREADY_VISIBLE;
            }
        }
        final Map<String,Object> replay;
        synchronized(journal){
            Path lane=scope(owner,epoch,false);
            NativeMealJournal earlier=lane==null?null:entry(lane.resolve(id+".json"));
            OldMealReadback.Attempt prior=earlier==null?null:earlier.oldUnknownAttempt(owner);
            Map<String,Object> stored=prior==null?null:earlier.attemptedRecordMutation(prior,table);
            Map<String,Object> observed=NativeRecordGate.rawRow(checked.data(),table,id);
            // Replay only the exact authorized upsert: at its preimage, or
            // when its matching postimage can recover a durable receipt.
            replay=stored!=null&&!marked(checked.data(),table,id)&&
                (observed==null?stored.get("expected")==null:
                    VerifiedBatch.same(observed,stored.get("row"))||
                    stored.get("base_revision") instanceof Number&&checked.revision==((Number)stored.get("base_revision")).longValue()&&
                    prior.floor==checked.revision+1&&VerifiedBatch.same(observed,stored.get("expected")))?stored:null;
        }
        Long replayedRevision=null;
        if(replay!=null){
            final boolean[] same={false};
            AndroidR1Transport.Ledger readBeforeRetry=checked;
            authority.apply(cap,()->same[0]=live.getAsBoolean()&&acceptsRemovalProof(owner,epoch,readBeforeRetry));
            if(!same[0])return NativeRecordGate.Outcome.STALE;
            try{
                AndroidR1Transport.Ack upsert=transport.mutateRecord(who,replay);
                replayedRevision=upsert.revision;
                checked=authority.read(cap,session->{
                    try{return transport.get(who,Math.max(floor,upsert.revision));}
                    catch(AndroidR1Transport.Failure e){throw AndroidR1Wiring.fault(e);}
                });
            }catch(AndroidR1Transport.Failure e){
                // A cloud edit rejecting the replayed upsert does not park
                // the delete: fall through and delete by id against the
                // cloud row. Other failures keep the intent pending.
                if(e.problem!=AndroidR1Transport.Problem.RECORD_REVIEW)
                    return NativeRecordGate.Outcome.UNCONFIRMED;
            }
        }
        final AndroidR1Transport.Ledger fresh=checked;
        if(!acceptsRemovalProof(owner,epoch,fresh))return NativeRecordGate.Outcome.UNCONFIRMED;
        final Map<String,Object> body;
        final boolean alreadyDeleted;
        synchronized(journal){
            if(!live.getAsBoolean()||!epoch.equals(entry(file).restoreEpoch())||
               !task.equals(recoverRemoval(file,owner,epoch)))return NativeRecordGate.Outcome.STALE;
            Map<String,Object> remote=NativeRecordGate.rawRow(fresh.data(),table,id);
            if(replayedRevision!=null&&remote!=null&&VerifiedBatch.same(remote,replay.get("row"))){
                task.put("upsertRevision",replayedRevision);saveRemoval(file,task);
            }
            Path parent=scope(owner,epoch,false);
            if(parent!=null){
                NativeMealJournal slot=entry(parent.resolve(id+".json"));
                if(!priorAddSettled(slot,owner,fresh,remote,id)){
                    Map<String,Object> base=slot.removedEditBase(owner,table,id,R1Json.map(task.get("expected")),fresh.revision);
                    if(base==null)return NativeRecordGate.Outcome.UNCONFIRMED;
                    if(remote==null&&!marked(fresh.data(),table,id))return NativeRecordGate.Outcome.UNCONFIRMED;
                    // Cloud edit wins as the delete preimage: the recorded
                    // intent deletes by id whatever the row now contains.
                    if(remote!=null)base=remote;
                    // Persist the checked baseline before retiring the edit. A crash
                    // between writes can repeat this check against the same saved row.
                    if(task.containsKey("request")){
                        task.remove("request");task.put("op",UUID.randomUUID().toString());
                    }
                    task.put("editBase",base);saveRemoval(file,task);
                    OldMealReadback.Attempt attempt=slot.oldUnknownAttempt(owner);
                    if(!(attempt==null?slot.retireKnownUnsentOrRejected(owner):slot.retireObservedOld(attempt)))
                        return NativeRecordGate.Outcome.UNCONFIRMED;
                }
            }
            alreadyDeleted=remote==null&&marked(fresh.data(),table,id);
            if(alreadyDeleted){
                task.put("ack",fresh.revision);saveRemoval(file,task);return NativeRecordGate.Outcome.ALREADY_VISIBLE;
            }
            if(remote==null)return NativeRecordGate.Outcome.UNCONFIRMED;
            // Delete by id, cloud row as expected preimage, fresh revision
            // as base: a peer edit, a missing ancestor version, or a stale
            // stored request never parks this in review (meals already
            // work this way). A rebuilt request gets a fresh op so a
            // previously rejected op_id is never replayed with a new body.
            Map<String,Object> rebuilt=AndroidR1Transport.recordRequest(
                (String)task.get("op"),table,id,fresh.revision,remote,null);
            if(task.get("request") instanceof Map&&
               VerifiedBatch.same(R1Json.map(task.get("request")),rebuilt)){
                body=rebuilt;
            }else{
                if(task.get("request") instanceof Map){
                    task.put("op",UUID.randomUUID().toString());
                    rebuilt=AndroidR1Transport.recordRequest(
                        (String)task.get("op"),table,id,fresh.revision,remote,null);
                }
                body=rebuilt;
                task.remove("reviewReason");task.remove("rejected");
                task.put("request",body);saveRemoval(file,task);
            }
        }
        boolean[] current={false};
        authority.apply(cap,()->current[0]=live.getAsBoolean()&&acceptsRemovalProof(owner,epoch,fresh));
        if(!current[0])return NativeRecordGate.Outcome.STALE;
        final AndroidR1Transport.Ack ack;
        try{ack=transport.mutateRecord(who,body);}
        catch(AndroidR1Transport.Failure bad){
            if(bad.problem==AndroidR1Transport.Problem.RECORD_REVIEW){
                // Raced a cloud edit between GET and POST. Never park:
                // drop the stale request, mint a fresh op, and let the
                // retry lane re-GET and delete by id against the new row.
                synchronized(journal){
                    if(task.equals(recoverRemoval(file,owner,epoch))){
                        if(alreadyDeleted){
                            task.put("ack",fresh.revision);saveRemoval(file,task);return NativeRecordGate.Outcome.ALREADY_VISIBLE;
                        }
                        task.remove("request");task.remove("reviewReason");task.remove("rejected");
                        task.put("op",UUID.randomUUID().toString());
                        saveRemoval(file,task);
                    }
                }
                return NativeRecordGate.Outcome.UNCONFIRMED;
            }
            if(bad.problem==AndroidR1Transport.Problem.WRITE_UNCONFIRMED)return NativeRecordGate.Outcome.UNCONFIRMED;
            throw AndroidR1Wiring.fault(bad);
        }
        authority.apply(cap,()->current[0]=live.getAsBoolean()&&epoch.equals(entry(file).restoreEpoch()));
        synchronized(journal){
            if(!current[0]||!task.equals(recoverRemoval(file,owner,epoch)))return NativeRecordGate.Outcome.STALE;
            task.put("ack",ack.revision);saveRemoval(file,task);return NativeRecordGate.Outcome.APPLIED_CLOUD;
        }
    }
    private Path child(Path parent,String name,boolean make)throws Exception{
        Path p=parent.resolve(name);
        if(SessionSignOutFence.attributes(p)==null){
            if(!make)return null;
            Files.createDirectory(p);durable.sync(parent);
        }
        if(!Files.isDirectory(p,LinkOption.NOFOLLOW_LINKS))throw new IOException("本机运动同步队列需核对。");
        return p;
    }
    private Path scope(String owner,String epoch,boolean create)throws Exception{
        if(!OwnerCloudArea.validOwner(owner)||epoch==null||!owner.equals(ownerState.inspect().boundOwner))return null;
        Path root=child(meta.toPath(),"exercises".equals(table)?"lean-exercise-outbox-v1":"lean-scoped-"+table+"-v1",create);
        return root==null?null:child(root,SessionSignOutFence.ownerDigest("exercise_"+owner+"_"+epoch),create);
    }
    private List<Path> entries(Path scope)throws Exception{
        if(scope==null)return Collections.emptyList();
        List<Path> items=new ArrayList<>();
        try(DirectoryStream<Path> stream=Files.newDirectoryStream(scope)){
            int counted=0;
            for(Path item:stream){
                String name=item.getFileName().toString();
                if(++counted>CAP*4)throw new IOException("本机运动同步队列需核对。");
                // An interrupted atomic file writer can leave a .part. It is never an operation.
                if(name.matches("lean-[0-9]+\\.part")&&Files.isRegularFile(item,LinkOption.NOFOLLOW_LINKS))continue;
                if(!name.endsWith(".json")||!NativeMealDeletions.validId(name.substring(0,name.length()-5))||
                   !Files.isRegularFile(item,LinkOption.NOFOLLOW_LINKS)||items.size()>=CAP)
                    throw new IOException("本机运动同步队列需核对。");
                items.add(item);
            }
        }
        Collections.sort(items);
        return items;
    }
    private NativeMealJournal entry(Path path){return new NativeMealJournal(journal,meta,durable,path.toFile());}
    NativeMealJournal.LocalSave add(String owner,String epoch,byte[] before,String id,Map<String,Object> row,
                                    Map<String,Object> template)throws Exception{
        synchronized(journal){
            if(!NativeMealDeletions.validId(id))return new NativeMealJournal.LocalSave("localReview",null);
            recoverRemovals(owner,epoch);
            Path parent=scope(owner,epoch,true);
            if(parent==null)return new NativeMealJournal.LocalSave("localReview",null);
            Path item=parent.resolve(id+".json");
            // Finish (or discard definitively unwritten) only this queue's prepared ticket.
            for(Path old:entries(parent)){
                String name=old.getFileName().toString();
                entry(old).retireMarkedRecord(owner,epoch,table,name.substring(0,name.length()-5));
            }
            if(SessionSignOutFence.attributes(item)==null&&entries(parent).size()>=CAP)
                return new NativeMealJournal.LocalSave("exerciseQueueFull",null);
            return entry(item).confirmScopedRecord(owner,table,before,id,row,template);
        }
    }
    /**
     * Queue a stranded local row (legacy saveData form) with an explicit
     * old image. An existing ticket or a pending removal always wins;
     * adoption never replaces either.
     */
    NativeMealJournal.LocalSave adopt(String owner,String epoch,String id,Map<String,Object> oldImage,
                                      boolean emptyBinding)throws Exception{
        synchronized(journal){
            if(!NativeMealDeletions.validId(id))return new NativeMealJournal.LocalSave("localReview",null);
            recoverRemovals(owner,epoch);
            if(holdsRemoval(owner,epoch,id))return new NativeMealJournal.LocalSave("localReview",null);
            Path parent=scope(owner,epoch,true);
            if(parent==null)return new NativeMealJournal.LocalSave("localReview",null);
            Path item=parent.resolve(id+".json");
            for(Path old:entries(parent)){
                String name=old.getFileName().toString();
                entry(old).retireMarkedRecord(owner,epoch,table,name.substring(0,name.length()-5));
            }
            if(SessionSignOutFence.attributes(item)!=null)
                return new NativeMealJournal.LocalSave("localReview",null);
            if(entries(parent).size()>=CAP)
                return new NativeMealJournal.LocalSave("exerciseQueueFull",null);
            return entry(item).adoptScopedRecord(owner,table,id,oldImage,emptyBinding);
        }
    }
    boolean refreshUnsent(String owner,String epoch,String id,Map<String,Object> row)throws Exception{
        synchronized(journal){
            Path parent=scope(owner,epoch,false);
            return parent!=null&&entry(parent.resolve(id+".json")).refreshUnsent(owner,table,id,row);
        }
    }
    boolean holdsTicket(String owner,String epoch,String id)throws Exception{
        synchronized(journal){
            Path parent=scope(owner,epoch,false);
            return parent!=null&&SessionSignOutFence.attributes(parent.resolve(id+".json"))!=null;
        }
    }
    boolean pending(String owner,String epoch)throws Exception{
        synchronized(journal){
            if(!entries(scope(owner,epoch,false)).isEmpty())return true;
            for(Path file:removalFiles(removals(owner,epoch,false))){
                Map<String,Object> task=recoverRemoval(file,owner,epoch);
                if(task!=null&&!task.containsKey("ack"))return true;
            }
            return false;
        }
    }
    void protectPendingRemovals(String owner,String epoch,Map<String,Object> next)throws Exception{
        synchronized(journal){
            for(Path file:removalFiles(removals(owner,epoch,false))){
                Map<String,Object> task=recoverRemoval(file,owner,epoch);
                if(task!=null&&NativeRecordGate.rawRow(next,table,(String)task.get("id"))!=null)
                    throw new IOException("这条运动已删除，请重新打开账本。");
            }
        }
    }
    NativeRecordGate.Outcome send(String owner,String epoch,String id,long floor,BooleanSupplier live)throws Exception{
        if(id!=null&&!NativeMealDeletions.validId(id))return NativeRecordGate.Outcome.REVIEW;
        if(!live.getAsBoolean()||!draining.compareAndSet(false,true))return NativeRecordGate.Outcome.STALE;
        try{
            final List<Path> removes,work;
            synchronized(journal){
                Path deletionScope=removals(owner,epoch,false);
                removes=id==null?removalFiles(deletionScope):deletionScope==null?Collections.emptyList():
                    Collections.singletonList(deletionScope.resolve(id+".json"));
            }
            NativeRecordGate.Outcome overall=NativeRecordGate.Outcome.KIND_UNSUPPORTED;
            for(Path deletion:removes){
                if(!live.getAsBoolean())return NativeRecordGate.Outcome.STALE;
                try{
                    NativeRecordGate.Outcome result=sendRemoval(deletion,owner,epoch,floor,live);
                    if(id!=null&&result!=NativeRecordGate.Outcome.KIND_UNSUPPORTED)return result;
                    if(result==NativeRecordGate.Outcome.UNCONFIRMED||
                       overall!=NativeRecordGate.Outcome.UNCONFIRMED&&
                       (result==NativeRecordGate.Outcome.REVIEW||
                        overall!=NativeRecordGate.Outcome.REVIEW&&result!=NativeRecordGate.Outcome.KIND_UNSUPPORTED))overall=result;
                }catch(IOException uncertain){if(id!=null)return NativeRecordGate.Outcome.UNCONFIRMED;overall=NativeRecordGate.Outcome.UNCONFIRMED;}
            }
            synchronized(journal){
                Path parent=scope(owner,epoch,false);
                if(parent==null)return overall;
                if(id!=null){
                    if(!NativeMealDeletions.validId(id))return NativeRecordGate.Outcome.REVIEW;
                    Path file=parent.resolve(id+".json");
                    if(SessionSignOutFence.attributes(file)==null)return NativeRecordGate.Outcome.KIND_UNSUPPORTED;
                    if(!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS))return NativeRecordGate.Outcome.REVIEW;
                    work=Collections.singletonList(file);
                }else work=entries(parent);
            }
            for(Path path:work){
                if(!live.getAsBoolean())return NativeRecordGate.Outcome.STALE;
                NativeRecordGate.Outcome item;
                try{item=sendOne(entry(path),path.getFileName().toString(),owner,epoch,floor,live);}
                catch(NativeSessionAuthority.Failure lost){throw lost;}
                catch(IOException uncertain){item=NativeRecordGate.Outcome.UNCONFIRMED;}
                // Do not turn a success of another queued row into a receipt for an unresolved row.
                if(overall==NativeRecordGate.Outcome.REVIEW||overall==NativeRecordGate.Outcome.UNCONFIRMED)continue;
                if(item!=NativeRecordGate.Outcome.KIND_UNSUPPORTED)overall=item;
            }
            return overall;
        }finally{draining.set(false);}
    }
    private NativeRecordGate.Outcome sendOne(NativeMealJournal slot,String file,String owner,String epoch,long floor,BooleanSupplier live)
        throws Exception{
        BooleanSupplier same=()->live.getAsBoolean()&&epoch.equals(slot.restoreEpoch());
        if(!same.getAsBoolean())return NativeRecordGate.Outcome.STALE;
        String id=file.substring(0,file.length()-5);
        if(holdsRemoval(owner,epoch,id))return NativeRecordGate.Outcome.UNCONFIRMED;
        if(slot.retireMarkedRecord(owner,epoch,table,id))return NativeRecordGate.Outcome.ALREADY_VISIBLE;
        NativeRecordGate.Edit edit=slot.readExplicitSave();
        if(edit==null)return "noPending".equals(slot.pendingState())?
            NativeRecordGate.Outcome.KIND_UNSUPPORTED:NativeRecordGate.Outcome.REVIEW;
        if(!table.equals(edit.table)||!owner.equals(edit.owner)||
             !file.equals(edit.id+".json")||edit.rejected)return NativeRecordGate.Outcome.REVIEW;
        if(edit.attempted&&slot.mutation(edit)==null){
            OldMealReadback read=new OldMealReadback(authority,transport,new OldMealReadback.Journal(){
                public OldMealReadback.Attempt oldAttempt(String account){
                    OldMealReadback.Attempt old=slot.oldUnknownAttempt(account);
                    return old!=null&&owner.equals(old.owner)&&epoch.equals(old.restoreEpoch)&&
                        file.equals(old.id+".json")&&table.equals(old.table)?old:null;
                }
                public String restoreEpoch(){return slot.restoreEpoch();}
                public boolean retireOldIfUnchanged(OldMealReadback.Attempt old){
                    return same.getAsBoolean()&&slot.retireObservedOld(old);
                }
            });
            OldMealReadback.Outcome seen=read.reconcile(owner,same);
            return seen==OldMealReadback.Outcome.MATCH_OBSERVED?NativeRecordGate.Outcome.ALREADY_VISIBLE:
                seen==OldMealReadback.Outcome.STALE?NativeRecordGate.Outcome.STALE:NativeRecordGate.Outcome.UNCONFIRMED;
        }
        NativeRecordGate gate=new NativeRecordGate(authority,transport,slot,true,
            (request,ack)->rememberUpsert(owner,epoch,id,request,ack));
        NativeRecordGate.Outcome result=gate.submit(floor,same,edit);
        if(result==NativeRecordGate.Outcome.STALE&&same.getAsBoolean()){
            NativeRecordGate.Edit retry=slot.readExplicitSave();
            if(retry!=null&&!retry.attempted&&!retry.rejected&&retry.generation==edit.generation&&edit.samePayload(retry))
                result=gate.submit(floor,same,retry);
        }
        if(same.getAsBoolean())slot.settle(edit,result);
        return result;
    }
}
