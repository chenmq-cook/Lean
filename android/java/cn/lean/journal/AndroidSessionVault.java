package cn.lean.journal;

import android.content.Context;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.AtomicFile;
import android.system.Os;
import android.system.OsConstants;
import java.nio.file.Path;
import java.io.*;
import java.security.*;
import javax.crypto.*;

public final class AndroidSessionVault implements NativeSessionAuthority.Vault {
    private static final String PREFIX="cn.lean.journal.rebuild.session.v1.";
    private final File root;
    private final SessionSignOutFence fence;
    private final String aliasPrefix;
    public AndroidSessionVault(Context c){this(c.getNoBackupFilesDir(),false);}
    AndroidSessionVault(File activeMetadata,boolean cloud){
        root=new File(activeMetadata,"lean-rebuild-session-v1");
        aliasPrefix=cloud?PREFIX+"cloud.":PREFIX;
        fence=new SessionSignOutFence(root,AndroidSessionVault::syncAndroidDirectory);
    }
    AndroidSessionVault(OwnerCloudArea.Paths area){
        if(area==null||!area.cloud||area.namespace==null||!area.namespace.matches("[0-9a-f]{64}"))
            throw new IllegalArgumentException("private owner generation required");
        root=new File(area.meta,"lean-rebuild-session-v1");
        aliasPrefix=PREFIX+"owner2."+area.namespace+".";
        fence=new SessionSignOutFence(root,AndroidSessionVault::syncAndroidDirectory);
    }
    static void syncAndroidDirectory(Path path)throws Exception{
        FileDescriptor directory=Os.open(path.toString(),OsConstants.O_RDONLY|OsConstants.O_NOFOLLOW|OsConstants.O_CLOEXEC,0);
        try{
            if(!OsConstants.S_ISDIR(Os.fstat(directory).st_mode))throw new IOException("invalid session directory");
            Os.fsync(directory);
        }finally{Os.close(directory);}
    }
    private AtomicFile file(String owner)throws Exception{
        return new AtomicFile(new File(root,SessionSignOutFence.ownerDigest(owner)+".bin"));
    }
    private static NativeSessionAuthority.Failure storage(){return new NativeSessionAuthority.Failure(NativeSessionAuthority.Kind.STORAGE);}
    public synchronized boolean blocksRestore(String owner)throws NativeSessionAuthority.Failure{
        try{return fence.blocks(owner);}catch(Exception failure){throw storage();}
    }
    public synchronized void persistSignOut(String owner)throws NativeSessionAuthority.Failure{
        try{fence.persist(owner);}catch(Exception failure){throw storage();}
    }
    public synchronized void clearSignOut(String owner)throws NativeSessionAuthority.Failure{
        try{fence.clear(owner);}catch(Exception failure){throw storage();}
    }
    private String alias(String owner)throws Exception{return aliasPrefix+SessionSignOutFence.ownerDigest(owner);}
    private static KeyStore keyStore()throws Exception{
        KeyStore store=KeyStore.getInstance("AndroidKeyStore");store.load(null);return store;
    }
    public synchronized void invalidateOwnerKey(String owner)throws NativeSessionAuthority.Failure{
        try{
            String alias=alias(owner);
            KeyStore store=keyStore();
            if(store.containsAlias(alias))store.deleteEntry(alias);
            if(keyStore().containsAlias(alias))throw new IOException();
        }catch(Exception failure){throw storage();}
    }
    private SecretKey key(String owner,boolean create)throws Exception{
        KeyStore k=keyStore();
        String alias=alias(owner);
        if(!k.containsAlias(alias)&&create){
            KeyGenerator g=KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,"AndroidKeyStore");
            g.init(new KeyGenParameterSpec.Builder(alias,KeyProperties.PURPOSE_ENCRYPT|KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true).setKeySize(256).build());
            return g.generateKey();
        }
        return (SecretKey)k.getKey(alias,null);
    }
    public synchronized boolean hasStoredSessionForSignOut(String owner)throws NativeSessionAuthority.Failure{
        try{
            if(!fence.directory()||!keyStore().containsAlias(alias(owner)))return false;
            final java.nio.file.Path main=file(owner).getBaseFile().toPath();
            for(String suffix:new String[]{"",".bak",".new"}){
                java.nio.file.attribute.BasicFileAttributes flags=SessionSignOutFence.attributes(main.resolveSibling(main.getFileName().toString()+suffix));
                if(flags!=null&&flags.isRegularFile())return true;
            }
            return false;
        }catch(Exception bad){throw storage();}
    }
    public synchronized NativeSessionAuthority.Session load(String owner)throws NativeSessionAuthority.Failure{
        try{
            if(!fence.directory())return null;
            try(FileInputStream in=file(owner).openRead()){
            byte[] bytes=new byte[18001];int used=0,n;
            while(used<bytes.length&&(n=in.read(bytes,used,bytes.length-used))>0)used+=n;
            SecretKey k=key(owner,false);
            if(k==null)return null;
            return SessionEnvelope.decode(k,owner,java.util.Arrays.copyOf(bytes,used));
            }
        }catch(FileNotFoundException absent){return null;}
        catch(Exception unusable){return null;} // reauth, never create a replacement key during read
    }
    public synchronized void save(String owner,NativeSessionAuthority.Session s)throws NativeSessionAuthority.Failure{
        try{
            fence.ensureDirectory();
            byte[] data=SessionEnvelope.encode(key(owner,true),owner,s);
            AtomicFile f=file(owner);FileOutputStream out=f.startWrite();
            try{out.write(data);out.getFD().sync();f.finishWrite(out);}
            catch(Exception failure){f.failWrite(out);throw failure;}
            // AtomicFile.finishWrite is void. Read back the committed envelope
            // before disabling a preexisting sign-out fence.
            NativeSessionAuthority.Session verified=load(owner);
            if(verified==null||!s.token.equals(verified.token)||!s.expires.equals(verified.expires))throw new IOException();
            fence.sync();
        }catch(Exception failure){throw new NativeSessionAuthority.Failure(NativeSessionAuthority.Kind.STORAGE);}
    }
    public synchronized void clear(String owner)throws NativeSessionAuthority.Failure{
        try{
            if(!fence.directory())return;
            AtomicFile f=file(owner);f.delete();
            fence.requireCleared(owner);
        }catch(Exception failure){throw new NativeSessionAuthority.Failure(NativeSessionAuthority.Kind.STORAGE);}
    }
}
