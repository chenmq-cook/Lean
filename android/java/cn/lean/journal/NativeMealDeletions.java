package cn.lean.journal;

import java.io.*;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.function.BooleanSupplier;

/**
 * Delete journal. One tap deletes: the intent is durable, the renderer hides
 * the row and its calories immediately, and drain deletes the cloud row by
 * stable id whatever its current content is. There is no review/approval
 * state: a mismatch, an unsettled edit or a legacy "review" intent can only
 * keep the delete pending for the next reconnect, never resurrect the row.
 * The physical local row stays until the authenticated tombstone is
 * installed, because the foreground receive proof needs base/local alignment;
 * it is invisible and uncounted from the moment the intent is recorded.
 */
final class NativeMealDeletions {
    private static final int LIMIT=1024*1024;
    private final Journal journal;
    private final File file,metadata;
    private final JournalFirstPullStore owners;
    private final NativeMealJournal scope;
    private final SessionSignOutFence.DirectorySync durable;
    private final NativeSessionAuthority authority;
    private final AndroidR1Transport wire;
    private final Object sending=new Object();
    NativeMealDeletions(Journal j,File meta,SessionSignOutFence.DirectorySync d,
                        NativeSessionAuthority auth,AndroidR1Transport t){
        journal=j;metadata=meta;owners=new JournalFirstPullStore(j,meta);scope=new NativeMealJournal(j,meta,d);
        file=new File(meta,"lean-explicit-meal-removals-v1.json");durable=d;authority=auth;wire=t;
    }
    private static void require(boolean ok)throws IOException{
        if(!ok)throw new IOException("饮食记录已变化，请核对后再试。");
    }
    static boolean validId(String id){
        return id!=null&&id.matches("[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}");
    }
    // Intent keys are always the lowercase spelling. Row ids in the ledger
    // or cloud may carry another case; every lookup/write goes through here
    // so a case drift can never split one delete into two intents or write
    // an entry the reader then rejects.
    static String key(String id){return id==null?null:id.toLowerCase(Locale.ROOT);}
    private boolean readHealed;
    private void quarantine(String otherOwner)throws Exception{
        String tag=ConfirmedForegroundBase.digest(
            otherOwner.getBytes(java.nio.charset.StandardCharsets.UTF_8)).substring(0,16);
        File aside=new File(metadata,file.getName()+".quarantine-"+tag);
        if(aside.exists())
            aside=new File(metadata,file.getName()+".quarantine-"+tag+"-"+System.nanoTime());
        Files.move(file.toPath(),aside.toPath());
        durable.sync(metadata.toPath());
    }
    static Map<String,Object> row(Map<String,Object> data,String id)throws IOException{
        require(data!=null&&data.get("meals") instanceof List&&validId(id));
        Map<String,Object> hit=null;
        for(Object o:(List<?>)data.get("meals")){
            require(o instanceof Map);
            Object key=R1Json.map(o).get("id");
            if(key instanceof String&&id.equalsIgnoreCase((String)key)){
                require(hit==null);hit=R1Json.map(o);
            }
        }
        return hit;
    }
    static boolean marked(Map<String,Object> data,String id)throws IOException{
        require(data!=null&&validId(id));
        Object list=data.get("_tombstones");
        if(list==null)return false;
        require(list instanceof List);
        boolean found=false;
        for(Object o:(List<?>)list){
            require(o instanceof Map);
            Map<String,Object> mark=R1Json.map(o);
            require(mark.get("id") instanceof String&&validId((String)mark.get("id"))&&mark.get("entity") instanceof String);
            if("meals".equals(mark.get("entity"))&&id.equalsIgnoreCase((String)mark.get("id"))){
                require(!found);found=true;
            }
        }
        return found;
    }
    // The only ignored difference is an absent/null/empty legacy image
    // field; an identical non-empty photo is of course the same row (a
    // self-comparison must never reject a meal that carries a photo).
    static boolean sameRow(Map<String,Object> x,Map<String,Object> y){
        if(x==null||y==null)return false;
        Map<String,Object> a=new LinkedHashMap<>(x),b=new LinkedHashMap<>(y);
        Object p=a.remove("photo"),q=b.remove("photo");
        boolean photoSame=Objects.equals(p,q)||
            (p==null||"".equals(p))&&(q==null||"".equals(q));
        return photoSame&&VerifiedBatch.same(a,b);
    }
    // Renderer saves can never author markers, resurrect a marked UUID, or
    // silently turn row disappearance into a local-only cloud deletion.
    static void protectGenericSave(Map<String,Object> before,Map<String,Object> next)throws IOException{
        Object prior=before.get("_tombstones"),proposed=next.get("_tombstones");
        require(VerifiedBatch.same(prior,proposed)&&before.get("meals") instanceof List&&next.get("meals") instanceof List);
        Set<String> marked=new HashSet<>(),now=new HashSet<>();
        if(prior!=null){
            require(prior instanceof List);
            for(Object value:(List<?>)prior){
                require(value instanceof Map);
                Map<String,Object> mark=R1Json.map(value);
                if(!"meals".equals(mark.get("entity")))continue;
                Object key=mark.get("id");
                require(key instanceof String&&validId((String)key)&&marked.add(((String)key).toLowerCase(Locale.ROOT)));
            }
        }
        for(Object o:(List<?>)next.get("meals")){
            require(o instanceof Map);
            Object id=R1Json.map(o).get("id");
            if(!(id instanceof String)||!validId((String)id))continue;
            String key=((String)id).toLowerCase(Locale.ROOT);
            require(!marked.contains(key)&&now.add(key));
        }
        for(Object o:(List<?>)before.get("meals")){
            require(o instanceof Map);
            Object id=R1Json.map(o).get("id");
            if(id instanceof String&&validId((String)id))require(now.contains(((String)id).toLowerCase(Locale.ROOT)));
        }
    }
    static final class Choice {
        final NativeSessionAuthority.LocalEditScope proof;
        final String id,epoch;
        final Map<String,Object> expected;
        final String prior;
        Map<String,Object> ticket;
        boolean localChanged;
        String detail(){
            return "删除后立即从列表和合计消失，联网后自动同步到其他设备。";
        }
        final long expires=System.nanoTime()+60_000_000_000L;
        private boolean used;
        Choice(NativeSessionAuthority.LocalEditScope p,String e,String k,Map<String,Object> original,String previous){
            proof=p;epoch=e;id=k;expected=original;prior=previous;
        }
    }
    // Self-healing read. This file is written by older builds and by paths
    // racing ledger installs, so one malformed entry (case-drifted key,
    // expected.id not matching its key, unknown state, corrupt JSON, a
    // previous owner/epoch) must never brick every later status/choose/
    // confirm/drain. Heal what can be healed in memory — the recorded
    // delete intent itself is kept whenever its id is usable — drop only
    // entries with no usable id, and let status() persist the healed form.
    private Map<String,Object> read(String owner,String epoch)throws Exception{
        readHealed=false;
        if(owner==null||epoch==null||!owner.equals(owners.inspect().boundOwner)||
                !epoch.equals(scope.restoreEpoch()))return new LinkedHashMap<>();
        java.nio.file.attribute.BasicFileAttributes stat=SessionSignOutFence.attributes(file.toPath());
        if(stat==null){
            // Switching back to an owner whose intents were quarantined
            // while another account was bound: restore them, never lose.
            String tag=ConfirmedForegroundBase.digest(
                owner.getBytes(java.nio.charset.StandardCharsets.UTF_8)).substring(0,16);
            File aside=new File(metadata,file.getName()+".quarantine-"+tag);
            if(aside.isFile()){
                Files.move(aside.toPath(),file.toPath());
                durable.sync(metadata.toPath());
                stat=SessionSignOutFence.attributes(file.toPath());
            }
            if(stat==null)return new LinkedHashMap<>();
        }
        // Fail closed on a table we cannot read: returning an empty map
        // here let status()/confirm() persist that empty map over the
        // file, wiping every recorded delete intent and resurrecting the
        // rows. Throwing keeps the renderer's last known intents and
        // blocks adopt/catalog (deleteHeldIds()==null) until repaired;
        // the file itself is preserved untouched for salvage.
        if(!stat.isRegularFile()||stat.size()>LIMIT)
            throw new IOException("删除记录需核对，未改动原记录。");
        byte[] raw=Journal.read(Files.newInputStream(file.toPath(),LinkOption.NOFOLLOW_LINKS),LIMIT);
        Map<String,Object> doc;
        try{doc=R1Json.object(raw);}
        catch(IOException corrupt){
            throw new IOException("删除记录需核对，未改动原记录。");
        }
        if(doc.get("owner") instanceof String&&!owner.equals(doc.get("owner"))){
            // Another account's intents: never apply them to this owner
            // and never delete them. Quarantine the file aside intact so
            // switching back (or manual salvage) can recover them.
            quarantine((String)doc.get("owner"));
            // Same call must surface this owner's quarantined intents,
            // not an empty table (that one empty read could upload a
            // row this owner already deleted).
            return read(owner,epoch);
        }
        if(!(doc.get("owner") instanceof String)||!(doc.get("rows") instanceof Map))
            throw new IOException("删除记录需核对，未改动原记录。");
        // Same owner but schema/epoch drift: the per-row healing below
        // salvages every usable intent and status() rewrites the header.
        if(!Long.valueOf(1).equals(doc.get("schema"))||!epoch.equals(doc.get("epoch")))
            readHealed=true;
        if(doc.size()!=4)readHealed=true;
        Map<String,Object> rows=new LinkedHashMap<>();
        for(Map.Entry<String,Object> pair:R1Json.map(doc.get("rows")).entrySet()){
            if(!validId(pair.getKey())){readHealed=true;continue;}
            String id=key(pair.getKey());
            Map<String,Object> t=pair.getValue() instanceof Map?R1Json.map(pair.getValue()):null;
            Object state=t==null?null:t.get("state");
            if(!"pending".equals(state)&&!"review".equals(state)&&!"observed".equals(state)){
                state="pending";readHealed=true;
            }
            Object op=t==null?null:t.get("op");
            if(!(op instanceof String)||!validId((String)op)){op=UUID.randomUUID().toString();readHealed=true;}
            Map<String,Object> expected;
            if(t!=null&&t.get("expected") instanceof Map){
                expected=new LinkedHashMap<>(R1Json.map(t.get("expected")));
                if(!id.equals(expected.get("id"))){expected.put("id",id);readHealed=true;}
            }else{expected=new LinkedHashMap<>();expected.put("id",id);readHealed=true;}
            if(t==null||t.size()!=3||!id.equals(pair.getKey()))readHealed=true;
            Map<String,Object> item=new LinkedHashMap<>();
            item.put("op",op);item.put("state",state);item.put("expected",expected);
            Map<String,Object> prior=R1Json.map(rows.get(id));
            if(prior==null){
                if(rows.size()>=512){readHealed=true;continue;}
                rows.put(id,item);
            }else{
                // Case-variant duplicates of one delete: pending wins over
                // observed, because drain can still settle it either way.
                readHealed=true;
                if("observed".equals(prior.get("state"))&&!"observed".equals(state))rows.put(id,item);
            }
        }
        return rows;
    }
    private void write(String owner,String epoch,Map<String,Object> rows)throws Exception{
        // Normalize on the way out too: no caller can persist a poison entry.
        Map<String,Object> clean=new LinkedHashMap<>();
        for(Map.Entry<String,Object> pair:rows.entrySet()){
            if(!validId(pair.getKey())||!(pair.getValue() instanceof Map))continue;
            String id=key(pair.getKey());
            Map<String,Object> t=new LinkedHashMap<>(R1Json.map(pair.getValue()));
            if(t.get("expected") instanceof Map){
                Map<String,Object> expected=new LinkedHashMap<>(R1Json.map(t.get("expected")));
                expected.put("id",id);t.put("expected",expected);
            }
            clean.put(id,t);
        }
        if(clean.isEmpty()){Files.deleteIfExists(file.toPath());}
        else{
            Map<String,Object> doc=new LinkedHashMap<>();
            doc.put("schema",1L);doc.put("owner",owner);doc.put("epoch",epoch);doc.put("rows",clean);
            Journal.put(file,R1Json.bytes(doc,LIMIT));
        }
        durable.sync(metadata.toPath());
    }
    private Map<String,Object> local()throws Exception{
        require(journal.readyForExplicitMeal()&&journal.data.isFile());return R1Json.object(Journal.read(journal.data));
    }
    Map<String,String> status()throws Exception{
        synchronized(journal){
            String owner=owners.inspect().boundOwner,epoch=scope.restoreEpoch();
            // No bound owner/epoch yet: keep the old failure contract so the
            // renderer keeps its last known intents instead of unhiding rows.
            require(owner!=null&&epoch!=null);
            Map<String,Object> rows=read(owner,epoch);
            boolean dirty=readHealed;
            Map<String,String> answer=new LinkedHashMap<>();
            if(rows.isEmpty()){
                if(dirty)write(owner,epoch,rows);
                return answer;
            }
            Map<String,Object> local=local();
            Iterator<Map.Entry<String,Object>> iterator=rows.entrySet().iterator();
            while(iterator.hasNext()){
                Map.Entry<String,Object> t=iterator.next();String id=t.getKey();
                Map<String,Object> stored=R1Json.map(t.getValue()),here=row(local,id);
                // Retire once the row is gone locally and the cloud side is
                // settled: either its tombstone is installed, or drain
                // observed an authenticated cloud doc with neither row nor
                // tombstone (never uploaded / already gone). Retiring also
                // removes any edit slot, which could otherwise outlive the
                // intent and park in REVIEW when it tries to upload.
                if(here==null&&(marked(local,id)||"observed".equals(stored.get("state")))){
                    iterator.remove();dirty=true;retireSlot(id);continue;
                }
                // Legacy builds parked mismatched deletes in "review" and the
                // row stayed visible and counted forever. A recorded delete
                // intent is final: migrate it back to pending so the next
                // drain pushes it, and always report pending (hidden).
                if("review".equals(stored.get("state"))){
                    Map<String,Object> healed=new LinkedHashMap<>(stored);
                    healed.put("state","pending");t.setValue(healed);dirty=true;
                }
                answer.put(id,"pending");
            }
            if(dirty)write(owner,epoch,rows);
            return answer;
        }
    }
    boolean holds(String id)throws Exception{
        Map<String,String> all=status();
        if(id==null)return !all.isEmpty();
        for(String x:all.keySet())if(id.equalsIgnoreCase(x))return true;
        return false;
    }
    private File slot(String id)throws Exception{
        return NativeQuickOutbox.inspect(metadata).get(id.toLowerCase(Locale.ROOT));
    }
    private Map<String,Object> deletionTicket(String owner,String id)throws Exception{
        File path=slot(id);
        return path==null?null:new NativeMealJournal(journal,metadata,durable,path).deletionTicket(owner,id);
    }
    private static String hash(byte[] doc)throws Exception{return ConfirmedForegroundBase.digest(doc);}
    private static Map<String,Object> original(Map<String,Object> ticket,Map<String,Object> current)throws Exception{
        require(VerifiedBatch.same(NativeQuickMeal.project(current),ticket.get("saved"))&&
            (ticket.containsKey("extras")?NativeQuickMeal.opaqueDigest(current).equals(ticket.get("extras")):
                NativeQuickMeal.extra(current).isEmpty())&&sameRow(current,current));
        if(ticket.get("old")==null){require(NativeQuickMeal.extra(current).isEmpty());return null;}
        require(ticket.get("old") instanceof Map);
        Map<String,Object> old=R1Json.map(ticket.get("old"));
        require(NativeRecordGate.valid(new NativeRecordGate.Edit((String)ticket.get("owner"),
            (String)ticket.get("id"),0,null,old,false,false)));
        Map<String,Object> out=new LinkedHashMap<>(current);
        out.keySet().removeAll(NativeQuickMeal.project(current).keySet());
        out.putAll(old);return out;
    }
    // Retire only a never-dispatched edit. First store the confirmed inverse
    // in its own UUID slot. A writer that took an earlier snapshot can no
    // longer markAttempt. Every following durable step can be replayed.
    private static byte[] undo(Map<String,Object> p,byte[] before)throws Exception{
        String id=(String)p.get("id");
        Map<String,Object> data=new LinkedHashMap<>(R1Json.object(before)),here=row(data,id);
        require(here!=null&&!marked(data,id));
        List<Object> meals=new ArrayList<>((List<?>)data.get("meals"));
        Map<String,Object> old=original(p,here);
        if(old==null)meals.remove(here);else meals.set(meals.indexOf(here),old);
        data.put("meals",meals);return R1Json.bytes(data,Journal.MAX_DOC);
    }
    private void retire(Choice c,String owner,Map<String,Object> ticket)throws Exception{
        require(c.prior==null&&Boolean.FALSE.equals(ticket.get("attempted"))&&!ticket.containsKey("rejected")&&
            !ticket.containsKey("quickReview")&&!ticket.containsKey("floor"));
        byte[] before=Journal.read(journal.data),after=undo(ticket,before);
        AndroidR1Foreground.Binding binding=new AndroidR1Foreground.Binding(owner,c.epoch);
        Map<String,Object> retiring=new LinkedHashMap<>(ticket);
        retiring.put("phase","retiring");retiring.put("retireBefore",hash(before));
        retiring.put("retireOp",UUID.randomUUID().toString());
        retiring.put("retireProof",NativeSaveEvidence.transition(metadata,binding,before,after));
        File path=slot(c.id);
        require(path!=null);
        Journal.put(path,R1Json.bytes(retiring,16384));durable.sync(path.getParentFile().toPath());
        finishRetiring(path,retiring,(String)ticket.get("id"));
        c.localChanged=true;
    }
    private void finishRetiring(File path,Map<String,Object> p,String id)throws Exception{
        String owner=(String)p.get("owner"),epoch=(String)p.get("restoreEpoch"),op=(String)p.get("retireOp");
        require("meal-v1".equals(p.get("shortcut"))&&"retiring".equals(p.get("phase"))&&
            validId(id)&&id.equals(p.get("id"))&&validId(op)&&Boolean.FALSE.equals(p.get("attempted"))&&
            !p.containsKey("rejected")&&!p.containsKey("quickReview")&&!p.containsKey("floor")&&
            p.equals(R1Json.object(Journal.read(Files.newInputStream(path.toPath(),LinkOption.NOFOLLOW_LINKS),16384)))&&
            journal.readyForExplicitMeal()&&journal.data.isFile());
        Map<String,Object> rows=read(owner,epoch),prior=R1Json.map(rows.get(key(id)));
        require(prior==null||op.equals(prior.get("op")));
        AndroidR1Foreground.Binding binding=new AndroidR1Foreground.Binding(owner,epoch);
        Map<String,Object> proof=R1Json.map(p.get("retireProof"));
        byte[] local=Journal.read(journal.data);
        if(hash(local).equals(p.get("retireBefore"))){
            byte[] next=undo(p,local);
            require(NativeSaveEvidence.transition(metadata,binding,local,next).equals(proof)&&
                journal.applyExplicitNativeRecord(local,next));
            local=Journal.read(journal.data);
        }
        durable.sync(journal.home.toPath());
        NativeSaveEvidence.finishTransition(metadata,binding,local,proof,durable);
        new NativeSettingsJournal(journal,metadata,durable::sync).preserveRetiredMeal(owner,epoch,(String)p.get("retireBefore"),local);
        Map<String,Object> data=R1Json.object(local),expected=row(data,id);
        require(!marked(data,id));
        if(p.get("old")!=null){
            require(expected!=null&&VerifiedBatch.same(NativeQuickMeal.project(expected),p.get("old"))&&
                sameRow(expected,expected)&&(prior!=null||rows.size()<512));
            Map<String,Object> item=new LinkedHashMap<>();
            item.put("op",op);item.put("state","pending");item.put("expected",expected);
            rows.put(key(id),item);write(owner,epoch,rows);
        }else require(expected==null&&prior==null);
        Files.delete(path.toPath());durable.sync(path.getParentFile().toPath());
        try{
            new ConfirmedForegroundBase(journal,metadata,durable,(ignored,commit)->null).rebindRetirement(binding);
        }catch(Exception changed){/* authenticated GET can still rebind an exact cancellation */}
    }
    void recoverRetiring(){
        synchronized(journal){
            try{
                for(Map.Entry<String,File> e:NativeQuickOutbox.inspect(metadata).entrySet()){
                    try{
                        Map<String,Object> p=R1Json.object(Journal.read(Files.newInputStream(e.getValue().toPath(),LinkOption.NOFOLLOW_LINKS),16384));
                        if("retiring".equals(p.get("phase"))&&e.getKey().equalsIgnoreCase((String)p.get("id")))
                            finishRetiring(e.getValue(),p,(String)p.get("id"));
                        else if(p.containsKey("approvedAfter")&&e.getKey().equalsIgnoreCase((String)p.get("id")))
                            new NativeMealJournal(journal,metadata,durable,e.getValue()).recoverApproved(
                                owners.inspect().boundOwner,(String)p.get("id"));
                    }catch(Exception changed){/* unproved replacement stays held; never retry as an insertion */}
                }
            }catch(Exception damaged){/* damaged index stays held */}
        }
    }
    Choice choose(String day,String id)throws Exception{
        String who=owners.inspect().boundOwner;
        NativeSessionAuthority.LocalEditScope proof=authority.captureLocalEditScope(who);
        synchronized(journal){
            String epoch=scope.restoreEpoch();
            Map<String,Object> rows=read(who,epoch),data=local(),expected=row(data,id);
            require(expected!=null&&id!=null&&id.equalsIgnoreCase((String)expected.get("id"))&&
                day!=null&&day.equals(expected.get("date"))&&
                !marked(data,id)&&sameRow(expected,expected));
            Map<String,Object> previous=R1Json.map(rows.get(key(id)));
            require(previous!=null||rows.size()<512);
            Choice result=new Choice(proof,epoch,key(id),expected,previous==null?null:(String)previous.get("op"));
            // An unsettled or damaged edit slot must never block the delete;
            // drain deletes by id and retires the slot.
            try{result.ticket=deletionTicket(who,(String)expected.get("id"));}
            catch(Exception unsettled){result.ticket=null;}
            return result;
        }
    }
    void confirm(Choice c,BooleanSupplier live)throws Exception{
        final Exception[] failure={null};
        authority.commitLocalEdit(c.proof,()->{
            synchronized(journal){
                try{
                    require(!c.used&&live.getAsBoolean()&&System.nanoTime()-c.expires<0);
                    c.used=true;
                    String owner=c.proof.documentOwner;
                    Map<String,Object> rows=read(owner,c.epoch),data=local();
                    Map<String,Object> prior=R1Json.map(rows.get(key(c.id)));
                    // The tap is final. Content drift since choose(), a changed
                    // edit ticket or an already-recorded intent never turn the
                    // delete into a review; only a missing row with no intent
                    // (nothing to delete) or a full journal can fail it.
                    require(!marked(data,c.id)&&(row(data,c.id)!=null||prior!=null)&&
                        (prior!=null||rows.size()<512));
                    if(prior==null&&c.ticket!=null&&Boolean.FALSE.equals(c.ticket.get("attempted"))){
                        try{retire(c,owner,c.ticket);return;}
                        catch(Exception unretired){/* fall through to a pending intent */}
                        rows=read(owner,c.epoch);
                        if(R1Json.map(rows.get(key(c.id)))!=null){c.localChanged=true;return;}
                    }
                    // The local row may have been reinstalled with another
                    // id case since choose(); store expected under the
                    // normalized key with a matching id, never a poison
                    // entry whose expected.id disagrees with its key.
                    Map<String,Object> current=row(data,c.id);
                    Map<String,Object> expected=new LinkedHashMap<>(current!=null?current:c.expected);
                    expected.put("id",key(c.id));
                    Map<String,Object> item=new LinkedHashMap<>();
                    item.put("op",prior!=null?(String)prior.get("op"):UUID.randomUUID().toString());
                    item.put("state","pending");
                    item.put("expected",expected);
                    rows.put(key(c.id),item);write(owner,c.epoch,rows);
                    c.localChanged=true;
                }catch(Exception stale){failure[0]=stale;}
            }
        });
        if(failure[0]!=null)throw failure[0];
    }
    // A committed PUT can be acknowledged by GET and then removed by POST
    // before the renderer ever consumes that intermediate receipt. Mask only
    // explicitly confirmed post-images with a real new marker in the next
    // authenticated ledger. The caller still validates the full delta.
    Map<String,Object> maskConfirmed(AndroidR1Foreground.Binding binding,Map<String,Object> base,
                         Map<String,Object> physical,Map<String,Object> cloud)throws Exception{
        List<Object> rows=new ArrayList<>((List<?>)physical.get("meals"));
        for(Map.Entry<String,Object> pair:read(binding.owner,binding.restoreEpoch).entrySet()){
            String id=pair.getKey();
            // Settled cloud-side by a tombstone in this doc, or by drain
            // having observed an authenticated doc with neither row nor
            // tombstone (never uploaded): either way the row must not
            // block installing the cloud doc that lacks it.
            boolean observed="observed".equals(R1Json.map(pair.getValue()).get("state"));
            if(row(cloud,id)!=null||!(marked(cloud,id)||observed)||
                marked(base,id)||marked(physical,id))continue;
            // The cloud tombstone plus our recorded intent settle this row
            // whatever either copy currently contains; projecting it back to
            // the base image (or out, if it was never in the base) lets the
            // ordinary receiver install the deletion instead of reviewing it.
            Map<String,Object> here=row(physical,id),old=row(base,id);
            if(here==null)continue;
            int at=rows.indexOf(here);require(at>=0);
            // A matching explicit tap, settled by drain, permits removal of
            // the backing row even when a never-uploaded meal has no marker.
            // Never delegate this case to general missing-row inference.
            if(old==null||observed&&!marked(cloud,id))rows.remove(at);
            else rows.set(at,old);
        }
        Map<String,Object> projected=new LinkedHashMap<>(physical);projected.put("meals",rows);
        return projected;
    }
    // "observed" means an authenticated cloud doc settled this delete
    // (tombstone present, or row and tombstone both absent). Only the clean
    // receiver removes the backing row; status() then retires the intent.
    // If the row reappears in the cloud, drain flips it back to pending and
    // deletes it, so observed is never a dead end.
    boolean superseded(AndroidR1Foreground.Binding binding,String id,AndroidR1Transport.Ledger fresh,boolean marker)throws Exception{
        Map<String,Object> rows=read(binding.owner,binding.restoreEpoch),item=R1Json.map(rows.get(key(id)));
        if(item==null||!marker)return false;
        // An authenticated tombstone agrees with the recorded intent; the
        // unsettled edit for this id is superseded, never reviewed.
        Map<String,Object> updated=new LinkedHashMap<>(item);updated.put("state","observed");
        rows.put(key(id),updated);write(binding.owner,binding.restoreEpoch,rows);return true;
    }
    /** Flip one intent's state under the journal lock, if it is still ours. */
    private void setState(String owner,String epoch,String id,Map<String,Object> item,String state){
        synchronized(journal){
            try{
                Map<String,Object> rows=read(owner,epoch),current=R1Json.map(rows.get(key(id)));
                if(current==null||!item.equals(current))return;
                Map<String,Object> updated=new LinkedHashMap<>(current);updated.put("state",state);
                rows.put(key(id),updated);write(owner,epoch,rows);
                item.clear();item.putAll(updated);
            }catch(Exception ignored){/* next drain/status retries; row stays hidden */}
        }
    }
    // A recorded delete is never relinquished by an edit-conflict resolution:
    // adopting the cloud copy of an edited row must not resurrect a row the
    // user already deleted. Drain still removes it by id afterwards.
    String reviewedProof(AndroidR1Foreground.Binding binding,String id,Map<String,Object> previous)throws Exception{
        return null;
    }
    void relinquishReviewed(AndroidR1Foreground.Binding binding,String id,String digest)throws Exception{
    }
    private boolean stillIntent(String owner,String epoch,String id,Map<String,Object> item)throws Exception{
        synchronized(journal){
            return item.equals(read(owner,epoch).get(id));
        }
    }
    /** After the tombstone is observed, the row's edit slot can never land. */
    private void retireSlot(String id){
        synchronized(journal){
            try{
                File path=slot(id);
                if(path!=null&&Files.deleteIfExists(path.toPath()))
                    durable.sync(path.getParentFile().toPath());
            }catch(Exception ignored){/* a leftover slot is inert: uploads of a deleted id are suppressed */}
        }
    }
    // No local data mutation here. Only the ordinary verified foreground receiver
    // may install the authenticated response, with clean UI and same-account CAS.
    // The recorded intent is the authority: delete the cloud row by id using
    // the row as it currently exists in the cloud as the server's expected
    // preimage. Local snapshot drift, a remote edit, an unsettled edit slot
    // or a legacy "review" state never block or review the delete; failures
    // only keep it pending for the next reconnect/retry.
    AndroidR1Transport.Ledger drain(String owner,long floor,BooleanSupplier live)throws Exception{
        synchronized(sending){
            if(owner==null||!live.getAsBoolean())return null;
            String epoch=scope.restoreEpoch();
            final Map<String,Object> rows;
            synchronized(journal){rows=read(owner,epoch);}
            if(rows.isEmpty())return null;
            NativeSessionAuthority.Lease lease=authority.leaseForBoundRead(owner);
            if(lease==null||!owner.equals(lease.owner))return null;
            AndroidR1Transport.Ledger fresh=NativeQuickReview.get(authority,wire,lease,live);
            if(fresh.revision<floor||fresh.data()==null)return null;
            for(Map.Entry<String,Object> pair:rows.entrySet()){
                String id=pair.getKey();
                Map<String,Object> item=R1Json.map(pair.getValue());
                if("observed".equals(item.get("state"))){
                    // Settled unless the row reappeared in the cloud (a
                    // stale copy uploaded after we observed it absent):
                    // then it is a live delete again, never a dead intent.
                    Map<String,Object> remote=row(fresh.data(),id);
                    if(remote==null||marked(fresh.data(),id)){retireSlot(id);continue;}
                    setState(owner,epoch,id,item,"pending");
                    if(!"pending".equals(item.get("state")))continue;
                }
                for(int retry=0;retry<3;retry++){
                    if(!live.getAsBoolean())return null;
                    Map<String,Object> remote=row(fresh.data(),id);
                    if(remote==null){
                        // Authenticated cloud doc has no such row: deleted
                        // elsewhere (tombstone) or never uploaded (none).
                        // Either way the delete is settled cloud-side; mark
                        // observed so the receiver can install the doc and
                        // status() can retire the intent instead of it
                        // accumulating forever and blocking restore.
                        setState(owner,epoch,id,item,"observed");
                        retireSlot(id);break;
                    }
                    if(marked(fresh.data(),id))break; // contradictory cloud; retry next round
                    if(!stillIntent(owner,epoch,id,item))break;
                    final boolean[] ready={false};
                    authority.apply(lease,()->ready[0]=live.getAsBoolean());
                    if(!ready[0]||!live.getAsBoolean())return null;
                    long minimum=fresh.revision;
                    try{
                        // Pass the cloud row's own id spelling; the server
                        // compares expected to its current row exactly.
                        AndroidR1Transport.Ack ack=wire.deleteMeal(fresh,(String)remote.get("id"),remote);
                        minimum=ack.revision;
                    }catch(AndroidR1Transport.Failure bad){
                        if(bad.problem==AndroidR1Transport.Problem.STALE_REVISION)minimum=bad.revision;
                        else if(bad.problem==AndroidR1Transport.Problem.UNAUTHORIZED||
                                bad.problem==AndroidR1Transport.Problem.EXPIRED_LOCAL||
                                bad.problem==AndroidR1Transport.Problem.OWNER_MISMATCH)throw bad;
                        else if(bad.problem!=AndroidR1Transport.Problem.WRITE_UNCONFIRMED){
                            // Unsupported/rejected for now: stay pending and
                            // let the bounded retry/reconnect lane try again.
                            // Never park the row in a user-facing review.
                            break;
                        }
                    }
                    fresh=NativeQuickReview.get(authority,wire,lease,live);
                    if(fresh.revision<minimum||fresh.data()==null)return null;
                    if(row(fresh.data(),id)==null&&marked(fresh.data(),id)){
                        setState(owner,epoch,id,item,"observed");retireSlot(id);break;
                    }
                }
            }
            return live.getAsBoolean()?fresh:null;
        }
    }
}
