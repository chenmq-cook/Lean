package cn.lean.journal;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONObject;

/** A narrow local first-pull CAS; never merges, claims or replaces an existing ledger. */
final class JournalFirstPullStore implements NativeBootstrap.Local {
    private final Journal journal;
    private final File ownerFile,legacyState,legacySession,metadata;

    JournalFirstPullStore(Journal journal,File noBackupDirectory) {
        this.journal=journal;this.metadata=noBackupDirectory;
        this.ownerFile=new File(noBackupDirectory,"lean-rebuilt-owner.v1");
        // These exact filenames occur in formal 1.5.20. Presence is a hold,
        // not permission to inspect, import, delete or reuse either file.
        this.legacyState=new File(noBackupDirectory,"lean-formal-sync-v2.json");
        this.legacySession=new File(noBackupDirectory,"lean-formal-session-v2.enc");
    }

    /** Read the trusted local binding for a presentation-only feature, never a credential. */
    String boundOwnerForFavoriteView()throws Exception{
        synchronized(journal){
            java.nio.file.attribute.BasicFileAttributes stat=SessionSignOutFence.attributes(ownerFile.toPath());
            if(stat==null)return null;
            Journal.require(stat.isRegularFile(),"owner state requires review");
            String owner=Journal.text(Journal.read(java.nio.file.Files.newInputStream(ownerFile.toPath(),java.nio.file.LinkOption.NOFOLLOW_LINKS),160));
            Journal.require(owner.matches("[A-Za-z0-9_-]{1,160}"),"owner state requires review");
            return owner;
        }
    }

    @Override public RebuiltSync.LocalView inspect() throws Exception {
        synchronized(journal){
            String owner=null;
            if(ownerFile.exists()){
                Journal.require(ownerFile.isFile(),"owner state requires review");
                owner=Journal.text(Journal.read(new FileInputStream(ownerFile),160));
                Journal.require(owner.matches("[A-Za-z0-9_-]{1,160}"),"owner state requires review");
            }
            MessageDigest stamp=MessageDigest.getInstance("SHA-256");
            hashFile(stamp,journal.data);hashFile(stamp,journal.previous);
            final boolean legacy=hasLegacyEvidence(owner);
            final boolean empty=journal.firstPullEmpty()&&!legacy;
            stamp.update((byte)(empty?1:0));
            stamp.update((byte)(legacy?1:0));
            if(owner!=null)stamp.update(owner.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex=new StringBuilder(64);
            for(byte b:stamp.digest())hex.append(String.format(Locale.ROOT,"%02x",b&0xff));
            return new RebuiltSync.LocalView(owner,empty,hex.toString());
        }
    }

    // A fast UI routing hint, not authorization. The actual operation still
    // repeats the full owner/disk proof, including the journal byte stamp.
    String loginMode(){
        synchronized(journal){
            try{
                String owner=boundOwnerForFavoriteView();
                if(owner!=null)return "bound";
                return journal.firstPullEmpty()&&!hasLegacyEvidence(null)?"restore":"preview";
            }catch(Exception unreadable){return "blocked";}
        }
    }
    private boolean hasLegacyEvidence(String owner)throws Exception{
        if(legacyState.exists()||legacySession.exists())return true;
        String[] names=metadata.list();
        if(names==null)return true;
        for(String name:names)
            if(!name.equals(ownerFile.getName())&&!ownedVault(owner,name)&&!ownedInitialEmpty(owner,name)&&
               !emptyOwnedQueue(owner,name))return true;
        return false;
    }

    private boolean emptyOwnedQueue(String owner,String name)throws Exception{
        if(owner==null||!"lean-quick-meals-v2".equals(name)||!ownedInitialEmpty(owner,"lean-confirmed-empty-cloud-v2.json"))return false;
        File queue=new File(metadata,name);
        String[] files=queue.list();
        return files!=null&&files.length==0&&queue.isDirectory()&&queue.getCanonicalFile().equals(new File(metadata.getCanonicalFile(),name));
    }
    private boolean ownedInitialEmpty(String owner,String name){
        if(owner==null||!"lean-confirmed-empty-cloud-v2.json".equals(name))return false;
        try{
            java.nio.file.Path p=new File(metadata,name).toPath();
            if(!java.nio.file.Files.isRegularFile(p,java.nio.file.LinkOption.NOFOLLOW_LINKS))return false;
            JSONObject d=new JSONObject(Journal.text(Journal.read(java.nio.file.Files.newInputStream(p,java.nio.file.LinkOption.NOFOLLOW_LINKS),256)));
            return d.length()==3&&owner.equals(d.opt("owner"))&&Integer.valueOf(0).equals(d.opt("revision"))&&
                d.optString("restoreEpoch").matches("before-first-restore|[0-9a-f-]{36}");
        }catch(Exception malformed){return false;}
    }

    private boolean ownedVault(String owner,String name)throws Exception{
        if(owner==null||!"lean-rebuild-session-v1".equals(name))return false;
        File dir=new File(metadata,name);
        String[] children=dir.list();
        if(children==null||!dir.isDirectory()||!dir.getCanonicalFile().equals(new File(metadata.getCanonicalFile(),name)))return false;
        String expected=SessionSignOutFence.ownerDigest(owner);
        for(String entry:children){
            File file=new File(dir,entry);
            if((!entry.equals(expected+".bin")&&!entry.equals(expected+".signedout"))
                ||!file.isFile()||!file.getCanonicalFile().equals(new File(dir.getCanonicalFile(),entry)))return false;
        }
        return true; // Check only existence and filename, never decrypt in the journal.
    }

    @Override public boolean bindFirstEmpty(RebuiltSync.LocalView expected,String owner)throws Exception{
        if(owner==null||!owner.matches("[A-Za-z0-9_-]{1,160}"))return false;
        synchronized(journal){
            RebuiltSync.LocalView now=inspect();
            if(!expected.same(now)||!now.empty||now.boundOwner!=null&&!now.boundOwner.equals(owner))return false;
            if(now.boundOwner==null)Journal.put(ownerFile,owner.getBytes(StandardCharsets.UTF_8));
            return true;
        }
    }

    private static void hashFile(MessageDigest digest,File file) throws IOException{
        if(!file.exists()){digest.update((byte)0);return;}
        Journal.require(file.isFile(),"journal path requires review");
        byte[] bytes=Journal.read(file);
        digest.update((byte)1);
        // Delimit the two files so their joint hash cannot hide a changed boundary.
        for(int n=3;n>=0;n--)digest.update((byte)(bytes.length>>>(8*n)));
        digest.update(bytes);
    }

    @Override public boolean installFirst(RebuiltSync.LocalView expected,String owner,RebuiltSync.Snapshot remote) throws Exception {
        if(remote==null||remote.absent()||owner==null||!owner.matches("[A-Za-z0-9_-]{1,160}"))return false;
        synchronized(journal){
            RebuiltSync.LocalView now=inspect();
            if(!expected.same(now)||!now.empty||now.boundOwner!=null&&!now.boundOwner.equals(owner))return false;
            byte[] bytes=remote.bytes();
            Journal.require(bytes.length<=Journal.MAX_DOC,"remote snapshot too large");
            JSONObject data=new JSONObject(Journal.text(bytes));
            Journal.require(Integer.valueOf(3).equals(data.opt("version")),"snapshot version requires review");
            for(String key:new String[]{"meals","weights","exercises","customFoods"})
                Journal.require(data.optJSONArray(key)!=null,"snapshot is missing a required array");
            for(String table:Journal.PHOTO_TABLES){
                JSONArray rows=data.optJSONArray(table);
                if(rows==null)continue;
                String imageKey="feed".equals(table)?"img":"photo";
                for(int i=0;i<rows.length();i++)
                    Journal.require(rows.getJSONObject(i).isNull(imageKey)||"".equals(rows.getJSONObject(i).opt(imageKey)),"remote photo references require review");
            }
            java.util.Map<String,Object> full=R1Json.object(bytes);
            java.util.Set<String> identifiers=new java.util.HashSet<>();
            java.util.Set<String> deleted=new java.util.HashSet<>();
            Object marks=full.get("_tombstones");
            if(marks!=null){
                Journal.require(marks instanceof java.util.List,"invalid tombstones");
                for(Object item:(java.util.List<?>)marks){
                    Journal.require(item instanceof java.util.Map,"invalid tombstone");
                    java.util.Map<String,Object> mark=R1Json.map(item);
                    if(!"meals".equals(mark.get("entity")))continue;
                    Journal.require(mark.get("id") instanceof String&&NativeMealDeletions.validId((String)mark.get("id"))&&
                        deleted.add(((String)mark.get("id")).toLowerCase(Locale.ROOT)),"invalid meal tombstone");
                }
            }
            for(Object item:(java.util.List<?>)full.get("meals")){
                Journal.require(item instanceof java.util.Map,"invalid meal");
                Object id=R1Json.map(item).get("id");
                if(id instanceof String&&NativeMealDeletions.validId((String)id)){
                    String key=((String)id).toLowerCase(Locale.ROOT);
                    Journal.require(identifiers.add(key)&&!deleted.contains(key),"ambiguous meal identity");
                }
            }
            Journal.check(data);
            // On interruption this may leave only the binding. That is safe:
            // another owner can never claim the ledger, and this owner may retry.
            // Do not create a binding if the snapshot fails validation.
            if(now.boundOwner==null)Journal.put(ownerFile,owner.getBytes(StandardCharsets.UTF_8));
            journal.installVerifiedFirstSnapshot(bytes);
            return true;
        }
    }
}
