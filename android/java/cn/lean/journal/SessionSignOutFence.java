package cn.lean.journal;

import java.io.File;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.util.Locale;

/** Non-secret, owner-scoped durable deny marker; absent is an affirmative filesystem result. */
final class SessionSignOutFence {
    interface DirectorySync { void sync(Path path)throws Exception; }
    private final Path root;
    private final DirectorySync durability;
    SessionSignOutFence(File directory){this(directory,SessionSignOutFence::syncJvmDirectory);}
    SessionSignOutFence(File directory,DirectorySync durability){
        root=directory.toPath();this.durability=durability;
    }
    static String ownerDigest(String owner)throws Exception{
        if(owner==null||!owner.matches("[A-Za-z0-9_-]{1,160}"))throw new IOException("invalid owner");
        byte[] hash=MessageDigest.getInstance("SHA-256").digest(owner.getBytes(StandardCharsets.UTF_8));
        StringBuilder out=new StringBuilder(64);
        for(byte b:hash)out.append(String.format(Locale.ROOT,"%02x",b&255));
        return out.toString();
    }
    private Path marker(String owner)throws Exception{return root.resolve(ownerDigest(owner)+".signedout");}
    static BasicFileAttributes attributes(Path path)throws IOException{
        try{return Files.readAttributes(path,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);}
        catch(NoSuchFileException absent){return null;}
    }
    boolean directory()throws IOException{
        BasicFileAttributes flags=attributes(root);
        if(flags!=null&&!flags.isDirectory())throw new IOException("invalid session directory");
        return flags!=null;
    }
    private static void syncJvmDirectory(Path path)throws IOException{
        try(FileChannel dir=FileChannel.open(path,StandardOpenOption.READ)){dir.force(true);}
    }
    boolean blocks(String owner)throws Exception{
        Path mark=marker(owner);
        // A corrupt, symlink, or empty marker is still a deny. Never read it.
        return directory()&&attributes(mark)!=null;
    }
    void ensureDirectory()throws Exception{
        if(!directory()){
            try{Files.createDirectory(root);}catch(FileAlreadyExistsException already){}
            if(!directory())throw new IOException("missing session directory");
            durability.sync(root.getParent());
        }
    }
    void persist(String owner)throws Exception{
        Path mark=marker(owner);
        ensureDirectory();
        try{Files.createFile(mark);}catch(FileAlreadyExistsException already){}
        if(attributes(mark)==null)throw new IOException("missing sign-out marker");
        // Marker has no data to flush; sync the containing directory entry.
        sync();
    }
    void clear(String owner)throws Exception{
        Path mark=marker(owner);
        if(directory()&&Files.deleteIfExists(mark))sync();
    }
    void requireCleared(String owner)throws Exception{
        Path base=root.resolve(ownerDigest(owner)+".bin");
        if(!directory())return;
        for(String suffix:new String[]{"",".bak",".new"}){
            if(attributes(base.resolveSibling(base.getFileName().toString()+suffix))!=null)
                throw new IOException("encrypted session still present");
        }
        sync();
    }
    void sync()throws Exception{durability.sync(root);}
}
