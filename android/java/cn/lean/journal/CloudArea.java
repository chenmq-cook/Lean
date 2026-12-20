package cn.lean.journal;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import org.json.JSONObject;

/** One separately approved cloud journal, never a rename or a copy of the local journal. */
final class CloudArea {
    static final String LOCAL_HOST="appassets.androidplatform.net";
    static final String CLOUD_HOST="cloud.appassets.androidplatform.net";
    private static final String SELECTION="lean-cloud-selection-v1.json";
    private final File files,oldMeta;
    private final SessionSignOutFence.DirectorySync durable;
    static final class Selection {
        final boolean cloud,ready;final String owner;
        Selection(boolean active,String one,boolean ready){cloud=active;owner=one;this.ready=ready;}
    }
    static final class Paths {
        final File journal,meta; final boolean cloud; final String host;
        Paths(File diary,File metadata,boolean cloud){
            this.journal=diary;this.meta=metadata;this.cloud=cloud;host=cloud?CLOUD_HOST:LOCAL_HOST;
        }
    }
    CloudArea(File appFiles,File previousMeta,SessionSignOutFence.DirectorySync sync)throws IOException{
        files=appFiles.getCanonicalFile();oldMeta=previousMeta;durable=java.util.Objects.requireNonNull(sync);
    }
    private static boolean owner(String input){return input!=null&&input.matches("own_[0-9a-f]{32}");}
    private File status(){return new File(files,SELECTION);}
    Selection read()throws Exception {
        File file=status();Path p=file.toPath();
        if(!Files.exists(p,LinkOption.NOFOLLOW_LINKS))return new Selection(false,null,false);
        Journal.require(Files.isRegularFile(p,LinkOption.NOFOLLOW_LINKS),"云账选择文件无法识别");
        JSONObject json=new JSONObject(Journal.text(Journal.read(Files.newInputStream(p,LinkOption.NOFOLLOW_LINKS),256)));
        Journal.require(json.length()==4&&Integer.valueOf(1).equals(json.opt("version"))&&json.opt("cloud") instanceof Boolean&&json.opt("ready") instanceof Boolean,"云账选择文件无效");
        String o=json.getString("owner");Journal.require(owner(o),"云账归属无效");
        return new Selection(json.getBoolean("cloud"),o,json.getBoolean("ready"));
    }
    Paths local(){return new Paths(new File(files,"journal"),oldMeta,false);}
    Paths open(Selection selection)throws IOException {
        if(!selection.cloud)return local();
        if(!owner(selection.owner))throw new IOException("云账归属无效");
        Paths selected=cloudPaths(false);
        requireCloudOwner(selected,selection.owner,selection.ready);
        return selected;
    }
    private static void requireCloudOwner(Paths paths,String expected,boolean requirePresent)throws IOException{
        Path marker=paths.meta.toPath().resolve("lean-rebuilt-owner.v1");
        java.nio.file.attribute.BasicFileAttributes attributes=SessionSignOutFence.attributes(marker);
        if(attributes==null){
            if(requirePresent)throw new IOException("已恢复云账缺少账号归属");
            return;
        }
        if(!attributes.isRegularFile())throw new IOException("云账账号归属无效");
        String actual=Journal.text(Journal.read(Files.newInputStream(marker,LinkOption.NOFOLLOW_LINKS),160));
        if(!owner(actual)||!actual.equals(expected))throw new IOException("云账账号归属不一致");
    }
    boolean canUseCloudOwner(Selection selection,Paths paths){
        if(selection==null||paths==null||!selection.cloud||!paths.cloud||!owner(selection.owner))return false;
        try{requireCloudOwner(paths,selection.owner,selection.ready);return true;}
        catch(IOException|RuntimeException invalid){return false;}
    }
    private File child(File parent,String name,boolean create)throws IOException{
        File dir=new File(parent,name);Path p=dir.toPath();
        if(!Files.exists(p,LinkOption.NOFOLLOW_LINKS)&&create)Files.createDirectory(p);
        if(!Files.isDirectory(p,LinkOption.NOFOLLOW_LINKS)||!dir.getCanonicalFile().equals(dir))
            throw new IOException("不能确认独立云账目录");
        return dir;
    }
    private Paths cloudPaths(boolean create)throws IOException {
        File root=child(files,"lean-cloud-v1",create);
        File j=child(root,"journal",create),m=child(root,"no_backup",create);
        // files/ and no_backup/ both excluded by existing manifest backup policy.
        return new Paths(j,m,true);
    }
    private static boolean empty(File f)throws IOException {
        String[] found=f.list();
        if(found==null)throw new IOException("云账目录无法检查");
        return found.length==0;
    }
    synchronized Selection reserveNewCloud(Selection exact,String verifiedOwner,java.util.function.BooleanSupplier current)throws Exception{
        Selection old=read();
        if(!current.getAsBoolean()||!same(old,exact)||old.cloud||old.owner!=null||!owner(verifiedOwner))
            throw new IOException("当前云账归属已变化");
        Paths paths=cloudPaths(true);
        if(!empty(paths.journal)||!empty(paths.meta)||!current.getAsBoolean())
            throw new IOException("已有未知云账资料，未接管");
        Selection reserved=new Selection(false,verifiedOwner,false);
        save(reserved);
        return reserved;
    }
    Paths openReserved(Selection reserved)throws Exception{
        Selection exact=read();
        if(!same(exact,reserved)||exact.cloud||exact.ready||!owner(exact.owner))
            throw new IOException("独立云账尚未获确认");
        Paths selected=cloudPaths(false);requireCloudOwner(selected,exact.owner,false);return selected;
    }
    synchronized Selection activateReserved(Selection exact,String owner,java.util.function.BooleanSupplier current)throws Exception{
        Selection old=read();
        if(!current.getAsBoolean()||!same(old,exact)||old.cloud||old.ready||!owner(owner)||!owner.equals(old.owner))
            throw new IOException("独立云账尚未获确认");
        requireCloudOwner(cloudPaths(false),owner,true);
        if(!current.getAsBoolean())throw new IOException("恢复窗口已关闭");
        Paths destination=cloudPaths(false);
        durable.sync(destination.journal.toPath());
        durable.sync(destination.meta.toPath());
        durable.sync(destination.journal.getParentFile().toPath());
        if(!current.getAsBoolean())throw new IOException("恢复窗口已关闭");
        Selection ready=new Selection(true,owner,true);save(ready);
        if(!current.getAsBoolean()){
            save(old);
            throw new IOException("恢复窗口已关闭");
        }
        return ready;
    }
    synchronized void selectCloud(Selection exact,String verifiedOwner)throws Exception{
        Selection old=read();
        if(!same(old,exact)||!owner(verifiedOwner)||old.owner!=null&&!old.owner.equals(verifiedOwner))
            throw new IOException("当前云账归属已变化");
        if(old.owner==null){
            Paths dirs=cloudPaths(true);
            if(!empty(dirs.journal)||!empty(dirs.meta))throw new IOException("已有未知云账资料，未接管");
        }else requireCloudOwner(cloudPaths(false),verifiedOwner,old.ready);
        save(new Selection(true,verifiedOwner,old.ready));
    }
    synchronized void selectLocal(Selection exact)throws Exception{
        Selection old=read();
        if(!same(old,exact)||!old.cloud||!owner(old.owner))throw new IOException("账本选择已变化");
        save(new Selection(false,old.owner,old.ready));
    }
    synchronized Selection markReady(Selection exact,String accountOwner)throws Exception{
        Selection old=read();
        if(!same(old,exact)||!old.cloud||!owner(accountOwner)||!accountOwner.equals(old.owner))
            throw new IOException("云账选择需要重新核对");
        requireCloudOwner(cloudPaths(false),accountOwner,true);
        if(old.ready)return old;
        Selection ready=new Selection(true,old.owner,true);save(ready);return ready;
    }
    private static boolean same(Selection a,Selection b){
        return a!=null&&b!=null&&a.cloud==b.cloud&&a.ready==b.ready&&java.util.Objects.equals(a.owner,b.owner);
    }
    private void save(Selection query)throws Exception{
        // Atomically replace only the separate view selection file. No journal path is moved.
        byte[] next=new JSONObject().put("version",1).put("cloud",query.cloud).put("owner",query.owner).put("ready",query.ready)
            .toString().getBytes(StandardCharsets.UTF_8);
        File marker=status();
        byte[] previous=Files.exists(marker.toPath(),LinkOption.NOFOLLOW_LINKS)?Journal.read(marker):null;
        boolean moved=false;
        try{
            Journal.put(marker,next);moved=true;
            durable.sync(files.toPath());
        }catch(Exception failure){
            if(moved)try{
                if(previous==null)Files.deleteIfExists(marker.toPath());
                else Journal.put(marker,previous);
                durable.sync(files.toPath());
            }catch(Exception rollback){failure.addSuppressed(rollback);}
            throw failure;
        }
    }
}
