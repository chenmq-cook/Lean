package cn.lean.journal;

import java.io.File;
import java.nio.file.*;
import java.util.*;

/**
 * Local native edit provenance. No data payload, UI/transport access, or grant to
 * issue a write. This only qualifies an exact post-image for further read proof.
 * The original authenticated ancestor is kept unchanged until a receive CAS.
 */
final class NativeSaveEvidence {
    private static final int ANCHOR_LIMIT=48*1024*1024;
    private static byte[] read(Path path,int max)throws Exception{
        if(!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS))throw new java.io.IOException("missing evidence");
        return Journal.read(Files.newInputStream(path,LinkOption.NOFOLLOW_LINKS),max);
    }
    private static String hash(byte[] bytes)throws Exception{return ConfirmedForegroundBase.digest(bytes);}
    private static Path root(File metadata)throws Exception{
        Path dir=metadata.toPath().resolve("lean-foreground-anchor-v1");
        if(!Files.isDirectory(dir,LinkOption.NOFOLLOW_LINKS))throw new java.io.IOException("missing anchor");
        return dir;
    }
    private static Path proof(File meta,String owner)throws Exception{
        return root(meta).resolve(SessionSignOutFence.ownerDigest(owner)+".native-save");
    }
    private static byte[] ancestor(File meta,String owner)throws Exception{
        Path key=root(meta).resolve(SessionSignOutFence.ownerDigest(owner)+".json");
        if(SessionSignOutFence.attributes(key)!=null)return read(key,ANCHOR_LIMIT);
        // Only a genuine cloud-primary rev0 marker may authorize the first
        // local save. Missing/damaged non-empty anchors are never synthesized.
        return read(meta.toPath().resolve("lean-confirmed-empty-cloud-v2.json"),256);
    }
    private static Map<String,Object> claim(String owner,String epoch,byte[] ancestor,byte[] local)throws Exception{
        Map<String,Object> doc=new LinkedHashMap<>();
        doc.put("schema",1L);doc.put("owner",owner);doc.put("epoch",epoch);
        doc.put("ancestor",hash(ancestor));doc.put("after",hash(local));return doc;
    }
    static boolean matches(File meta,AndroidR1Foreground.Binding scope,byte[] local){
        try{
            Map<String,Object> saved=R1Json.object(read(proof(meta,scope.owner),2048));
            return saved.equals(claim(scope.owner,scope.restoreEpoch,ancestor(meta,scope.owner),local));
        }catch(Exception noProof){return false;}
    }
    static boolean fromConfirmedEmpty(File meta,AndroidR1Foreground.Binding scope,byte[] local){
        try{
            Map<String,Object> m=R1Json.object(ancestor(meta,scope.owner));
            return m.size()==3&&Long.valueOf(0).equals(m.get("revision"))&&scope.owner.equals(m.get("owner"))&&
                scope.restoreEpoch.equals(m.get("restoreEpoch"))&&matches(meta,scope,local);
        }catch(Exception noProof){return false;}
    }
    static Map<String,Object> transition(File meta,AndroidR1Foreground.Binding scope,byte[] local,byte[] after)throws Exception{
        if(!matches(meta,scope,local))throw new java.io.IOException("饮食待同步凭据已变化");
        return claim(scope.owner,scope.restoreEpoch,ancestor(meta,scope.owner),after);
    }
    static void finishTransition(File meta,AndroidR1Foreground.Binding scope,byte[] after,
                                 Map<String,Object> proof,SessionSignOutFence.DirectorySync durable)throws Exception{
        if(!claim(scope.owner,scope.restoreEpoch,ancestor(meta,scope.owner),after).equals(proof))
            throw new java.io.IOException("饮食同步代际已变化");
        Journal.put(proof(meta,scope.owner).toFile(),R1Json.bytes(proof,2048));
        durable.sync(root(meta));
    }
    // Called under the diary lock after an exact native commit. Only the old
    // authenticated local hash or an uninterrupted chain may seed another proof.
    static void remember(File meta,String owner,byte[] before,byte[] after,SessionSignOutFence.DirectorySync durable){
        try{
            if(after==null||Arrays.equals(before,after))return;
            if(before==null){
                Path dir=meta.toPath().resolve("lean-foreground-anchor-v1");
                if(SessionSignOutFence.attributes(dir)==null){Files.createDirectory(dir);durable.sync(meta.toPath());}
            }
            byte[] anchor=ancestor(meta,owner);
            Map<String,Object> head=R1Json.object(anchor);
            if(!owner.equals(head.get("owner"))||!(head.get("restoreEpoch") instanceof String))return;
            String epoch=(String)head.get("restoreEpoch");
            if(before==null){
                if(!Long.valueOf(0).equals(head.get("revision"))||head.size()!=3||
                   SessionSignOutFence.attributes(root(meta).resolve(SessionSignOutFence.ownerDigest(owner)+".json"))!=null)return;
            }else if(!hash(before).equals(head.get("localSha256"))&&
                !claim(owner,epoch,anchor,before).equals(R1Json.object(read(proof(meta,owner),2048))))return;
            Journal.put(proof(meta,owner).toFile(),R1Json.bytes(claim(owner,epoch,anchor,after),2048));
            durable.sync(root(meta));
        }catch(Exception noProof){/* leave old anchor fail-closed, not a reason to discard a saved meal */}
    }
    // Only reset local *echoes* in a temporary proof projection. Every changed
    // slot has to exist in the authenticated GET with exactly its post-save value.
    static int restoreEchoes(Map<String,Object> base,Map<String,Object> here,Map<String,Object> cloud){
        int count=0;
        for(String key:Arrays.asList("profile","goalHistory")){
            if(base.containsKey(key)==here.containsKey(key)&&VerifiedBatch.same(base.get(key),here.get(key)))continue;
            if(base.containsKey(key)&&!(base.get(key) instanceof Map)||
               !(here.get(key) instanceof Map)||!(cloud.get(key) instanceof Map))return -1;
            Map<String,Object> prior=base.containsKey(key)?R1Json.map(base.get(key)):Collections.emptyMap();
            Map<String,Object> local=R1Json.map(here.get(key)),fresh=R1Json.map(cloud.get(key));
            if(!local.keySet().containsAll(prior.keySet()))return -1;
            for(String field:local.keySet()){
                if(prior.containsKey(field)&&VerifiedBatch.same(prior.get(field),local.get(field)))continue;
                if(!fresh.containsKey(field)||!VerifiedBatch.same(local.get(field),fresh.get(field)))return -1;
                count++;
            }
            if(base.containsKey(key))here.put(key,prior);else here.remove(key);
        }
        return count;
    }
    static boolean retainTemplates(Map<String,Object> base,Map<String,Object> here,Map<String,Object> cloud){
        return here.get("customFoods") instanceof List&&base.get("customFoods") instanceof List&&
           !VerifiedBatch.same(base.get("customFoods"),here.get("customFoods"))&&
           VerifiedBatch.same(base.get("customFoods"),cloud.get("customFoods"))&&
           VerifiedBatch.same(base.get("favorites"),cloud.get("favorites"));
    }
    static boolean aligned(Map<String,Object> local,Map<String,Object> cloud,boolean retain){
        if(!retain)return NativeQuickMeal.exactLedger(local,cloud);
        Map<String,Object> candidate=new LinkedHashMap<>(local);
        candidate.put("customFoods",cloud.get("customFoods"));
        return NativeQuickMeal.exactLedger(candidate,cloud);
    }
}

