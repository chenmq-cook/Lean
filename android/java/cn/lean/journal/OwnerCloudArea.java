package cn.lean.journal;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Clock;
import java.util.*;
import java.util.function.BooleanSupplier;
import org.json.JSONObject;

/** v2 owner generations. Never read or repoint the v1 selector or touch the old local diary. */
final class OwnerCloudArea {
    static final String GUEST_HOST="appassets.androidplatform.net";
    private static final String SELECT="lean-cloud-primary-v2.json";
    private final File files,guestMeta;
    private final SessionSignOutFence.DirectorySync durable;

    static final class Selection {
        final String owner,generation,accountName;
        final boolean cloud;
        private Selection(String owner,String generation,String accountName){
            this.owner=owner;this.generation=generation;this.accountName=accountName;cloud=owner!=null;
        }
        static Selection guest(){return new Selection(null,null,null);}
    }
    static final class Paths {
        final File journal,meta,root;
        final String host,preferences,namespace;
        final boolean cloud;
        private Paths(File root,File journal,File meta,String host,String preferences,String namespace,boolean cloud){
            this.root=root;this.journal=journal;this.meta=meta;this.host=host;this.preferences=preferences;this.namespace=namespace;this.cloud=cloud;
        }
    }
    @FunctionalInterface interface VaultFactory {
        NativeSessionAuthority.Vault open(Paths area);
    }
    OwnerCloudArea(File appFiles,File originalNoBackup,SessionSignOutFence.DirectorySync sync)throws IOException{
        files=appFiles.getCanonicalFile();guestMeta=originalNoBackup;durable=Objects.requireNonNull(sync);
    }
    static boolean validOwner(String s){return s!=null&&s.matches("own_[0-9a-f]{32}");}
    static boolean validName(String s){return s!=null&&s.matches("[A-Za-z0-9_-]{1,64}");}
    private static boolean generation(String s){return s!=null&&s.matches("[0-9a-f]{32}");}
    private static String hash(String s)throws Exception{return SessionSignOutFence.ownerDigest(s);}
    private File pointer(){return new File(files,SELECT);}
    // A bookmark is not a credential. Only a formerly published generation may be
    // bookmarked. Never infer an owner from a login name or enumerate orphaned dirs.
    private File bookmark(String owner)throws Exception{
        return new File(files,"lean-cloud-resume-v2-"+hash(owner));
    }
    private void remember(Selection selected)throws Exception{
        if(!selected.cloud)return;
        File target=bookmark(selected.owner);
        Journal.put(target,selected.generation.getBytes(StandardCharsets.US_ASCII));
        durable.sync(files.toPath());
    }
    synchronized Selection read()throws Exception{
        Path p=pointer().toPath();
        java.nio.file.attribute.BasicFileAttributes a=SessionSignOutFence.attributes(p);
        if(a==null)return Selection.guest();
        if(!a.isRegularFile())throw new IOException("invalid active ledger marker");
        JSONObject json=new JSONObject(Journal.text(Journal.read(Files.newInputStream(p,LinkOption.NOFOLLOW_LINKS),512)));
        if(!Integer.valueOf(2).equals(json.opt("version")))throw new IOException("invalid active ledger version");
        if(json.length()==1)return Selection.guest();
        if(json.length()!=4||!(json.opt("owner") instanceof String)||!(json.opt("generation") instanceof String)
            ||!(json.opt("accountName") instanceof String))throw new IOException("invalid active ledger marker");
        String owner=json.getString("owner"), gen=json.getString("generation"), account=json.getString("accountName");
        if(!validOwner(owner)||!generation(gen)||!validName(account))throw new IOException("invalid active ledger scope");
        return new Selection(owner,gen,account);
    }
    static boolean same(Selection a,Selection b){
        return a!=null&&b!=null&&Objects.equals(a.owner,b.owner)&&Objects.equals(a.generation,b.generation)&&Objects.equals(a.accountName,b.accountName);
    }
    Paths guest(){return new Paths(files,new File(files,"journal"),guestMeta,GUEST_HOST,"lean",null,false);}
    private File child(File parent,String name,boolean create)throws IOException{
        File dir=new File(parent,name);Path p=dir.toPath();
        if(SessionSignOutFence.attributes(p)==null&&create)Files.createDirectory(p);
        if(!Files.isDirectory(p,LinkOption.NOFOLLOW_LINKS)||!dir.getCanonicalFile().equals(dir))throw new IOException("invalid private owner directory");
        return dir;
    }
    private Paths directories(Selection row,boolean create)throws Exception{
        String ownerHash=hash(row.owner);
        File container=child(files,"lean-cloud-primary-v2",create), group=child(container,ownerHash,create);
        File root=new File(group,row.generation);
        if(create)Files.createDirectory(root.toPath()); // collision cannot adopt any known or orphaned data
        root=child(group,row.generation,false);
        File j=child(root,"journal",create),m=child(root,"metadata",create);
        String ns=hash("area_v2_"+ownerHash+"_"+row.generation);
        String host=ns.substring(0,32)+"."+ns.substring(32)+".cloud.appassets.androidplatform.net";
        return new Paths(root,j,m,host,"lean-cloud-primary-"+ns,ns,true);
    }
    NewArea stage(String owner,String verifiedName,BooleanSupplier current)throws Exception{
        if(!current.getAsBoolean()||!validOwner(owner)||!validName(verifiedName))throw new IOException("invalid account scope");
        Selection selected=new Selection(owner,UUID.randomUUID().toString().replace("-",""),verifiedName);
        Paths planned=directories(selected,true);
        return new NewArea(selected,planned);
    }
    static final class NewArea {
        final Selection selected;
        final Paths paths;
        private NewArea(Selection s,Paths p){selected=s;paths=p;}
    }
    private static String bound(Paths paths)throws IOException{
        Path p=paths.meta.toPath().resolve("lean-rebuilt-owner.v1");
        java.nio.file.attribute.BasicFileAttributes facts=SessionSignOutFence.attributes(p);
        if(facts==null||!facts.isRegularFile())throw new IOException("owner marker missing");
        String owner=Journal.text(Journal.read(Files.newInputStream(p,LinkOption.NOFOLLOW_LINKS),160));
        if(!validOwner(owner))throw new IOException("owner marker invalid");
        return owner;
    }
    static final class Reauthenticate extends IOException {}
    private static void matchingSession(Selection row,Paths paths,VaultFactory factory,Clock clock)throws Exception{
        if(!row.owner.equals(bound(paths)))throw new IOException("owner marker differs");
        NativeSessionAuthority.Vault vault=factory.open(paths);
        NativeSessionAuthority.Session held=vault.blocksRestore(row.owner)?null:vault.load(row.owner);
        if(held==null||!row.owner.equals(held.owner)||held.token==null||held.token.isEmpty()||
            held.expires==null||!clock.instant().isBefore(held.expires))throw new Reauthenticate();
    }
    Paths open(Selection row,VaultFactory factory,Clock clock)throws Exception{
        if(!row.cloud)return guest();
        Paths paths=directories(row,false);
        matchingSession(row,paths,factory,clock);
        validateJournal(row,paths);
        return paths;
    }
    private static void validateJournal(Selection row,Paths paths)throws Exception{
        File primary=new File(paths.journal,"data.json");
        if(SessionSignOutFence.attributes(primary.toPath())!=null){
            if(!Files.isRegularFile(primary.toPath(),LinkOption.NOFOLLOW_LINKS))throw new IOException("cloud data path invalid");
            Journal.check(new JSONObject(Journal.text(Journal.read(primary))));
        }else{
            Path empty=paths.meta.toPath().resolve("lean-confirmed-empty-cloud-v2.json");
            if(!Files.isRegularFile(empty,LinkOption.NOFOLLOW_LINKS)||Files.exists(new File(paths.journal,"data.json.bak").toPath(),LinkOption.NOFOLLOW_LINKS))
                throw new IOException("cloud data missing");
            JSONObject proof=new JSONObject(Journal.text(Journal.read(Files.newInputStream(empty,LinkOption.NOFOLLOW_LINKS),256)));
            if(proof.length()!=3||!row.owner.equals(proof.opt("owner"))||!Integer.valueOf(0).equals(proof.opt("revision")))
                throw new IOException("empty cloud proof invalid");
        }
    }
    // Only called after authentication, /me and an owner-bound ledger read.
    synchronized NewArea recoverable(Selection prior,CloudPrimaryLogin.InitialRead proof,String accountName)throws Exception{
        if(!same(prior,read())||!validOwner(proof.owner())||!validName(accountName))
            throw new IOException("account selection changed");
        String owner=proof.owner(),gen;
        if(owner.equals(prior.owner))gen=prior.generation;
        else{
            Path path=bookmark(owner).toPath();
            java.nio.file.attribute.BasicFileAttributes attrs=SessionSignOutFence.attributes(path);
            if(attrs==null)return null;
            if(!attrs.isRegularFile()||attrs.size()!=32)throw new IOException("invalid ledger bookmark");
            gen=Journal.text(Journal.read(Files.newInputStream(path,LinkOption.NOFOLLOW_LINKS),32));
            if(!generation(gen))throw new IOException("invalid ledger generation");
        }
        Selection selected=new Selection(owner,gen,accountName);
        Paths paths=directories(selected,false);
        if(!owner.equals(bound(paths)))throw new IOException("different local owner");
        validateJournal(selected,paths);
        return new NewArea(selected,paths);
    }
    synchronized void resume(Selection prior,NewArea original,CloudPrimaryLogin.InitialRead proof,
                             VaultFactory factory,Clock clock,BooleanSupplier current)throws Exception{
        if(!current.getAsBoolean())throw new IOException("closed login");
        NewArea checked=recoverable(prior,proof,original.selected.accountName);
        if(checked==null||!same(original.selected,checked.selected)||!checked.paths.root.equals(original.paths.root))
            throw new IOException("local ledger changed");
        matchingSession(checked.selected,checked.paths,factory,clock);
        activate(prior,checked.selected,current);
    }
    boolean isActive(Selection exact,Paths paths){
        if(exact==null||paths==null||!exact.cloud||!paths.cloud)return false;
        try{return same(exact,read())&&exact.owner.equals(bound(paths));}
        catch(Exception invalid){return false;}
    }
    synchronized void publish(Selection prior,NewArea staged,CloudPrimaryLogin.InitialRead proof,VaultFactory factory,Clock clock,BooleanSupplier current)throws Exception{
        if(!current.getAsBoolean()||proof==null||!staged.selected.owner.equals(proof.owner())||!same(prior,read())||
            !Objects.equals(directories(staged.selected,false).root,staged.paths.root))throw new IOException("active ledger changed");
        open(staged.selected,factory,clock);
        byte[] expected=proof.bytes();
        if(expected!=null&&!Arrays.equals(expected,Journal.read(new File(staged.paths.journal,"data.json"))))
            throw new IOException("staged cloud ledger does not match the verified snapshot");
        for(File dir:new File[]{staged.paths.journal,staged.paths.meta,staged.paths.root,staged.paths.root.getParentFile(),
            staged.paths.root.getParentFile().getParentFile()})durable.sync(dir.toPath());
        activate(prior,staged.selected,current);
    }
    private void activate(Selection prior,Selection next,BooleanSupplier current)throws Exception{
        if(!current.getAsBoolean()||!same(prior,read()))throw new IOException("login window closed");
        if(prior.cloud&&!prior.owner.equals(next.owner))remember(prior);
        if(!current.getAsBoolean())throw new IOException("login window closed");
        save(next);
        if(!current.getAsBoolean()){
            save(prior);
            throw new IOException("login window closed");
        }
    }
    synchronized void logout(Selection exact)throws Exception{
        if(!exact.cloud||!same(exact,read()))throw new IOException("active ledger changed");
        remember(exact);
        save(Selection.guest());
    }
    private void save(Selection row)throws Exception{
        JSONObject json=new JSONObject().put("version",2);
        if(row.cloud)json.put("owner",row.owner).put("generation",row.generation).put("accountName",row.accountName);
        File target=pointer();byte[] prior=Files.exists(target.toPath(),LinkOption.NOFOLLOW_LINKS)?Journal.read(target):null;
        boolean changed=false;
        try{
            Journal.put(target,json.toString().getBytes(StandardCharsets.UTF_8));changed=true;durable.sync(files.toPath());
        }catch(Exception fault){
            if(changed)try{
                if(prior==null)Files.deleteIfExists(target.toPath());else Journal.put(target,prior);
                durable.sync(files.toPath());
            }catch(Exception noRollback){fault.addSuppressed(noRollback);}
            throw fault;
        }
    }
}
