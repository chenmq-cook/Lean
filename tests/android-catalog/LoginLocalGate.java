package cn.lean.journal;

import static cn.lean.journal.CatalogAddGate.*;
import java.util.*;
import java.util.concurrent.*;
import java.io.*;
import java.net.URI;
import java.nio.file.*;

/** Run with a temporary work directory, CatalogAddGate and org.json. */
public final class LoginLocalGate {
    public static void main(String[] args)throws Exception{
        Path root=Files.createTempDirectory(Paths.get(args[0]),"login-local-");
        State s=new State(root.resolve("pending"));
        LocalActionQueue lanes=new LocalActionQueue();
        ExecutorService jobs=Executors.newSingleThreadExecutor();
        CountDownLatch started=new CountDownLatch(1),release=new CountDownLatch(1);
        try{
            Future<?> network=jobs.submit(()->s.auth.read(s.auth.lease(),session->{
                started.countDown();
                try{release.await(20,TimeUnit.SECONDS);}catch(InterruptedException e){Thread.currentThread().interrupt();}
                return null;
            }));
            eq("network started",started.await(3,TimeUnit.SECONDS),true);
            FutureTask<Boolean> delayed=new FutureTask<>(()->true);
            lanes.forRequest("syncRead",jobs).execute(delayed);
            for(String request:new String[]{"syncLogin","openMealDeletion","deleteRecord","deleteExercise"}){
                FutureTask<Boolean> task=new FutureTask<>(()->{
                    if(request.equals("openMealDeletion")){
                        NativeMealDeletions deletes=s.actions.deletes;
                        deletes.confirm(deletes.choose(DAY,A),()->true);
                        eq("144 kcal removal persisted",deletes.status().containsKey(A),true);
                    }
                    return true;
                });
                lanes.forRequest(request,jobs).execute(task);
                eq(request,task.get(5,TimeUnit.SECONDS),true);
            }
            eq("transport still blocked",delayed.isDone(),false);
            release.countDown();network.get(5,TimeUnit.SECONDS);
            System.out.println("PASS login dispatch and durable meal removal while authenticated network read is blocked");
        }finally{release.countDown();lanes.close();jobs.shutdownNow();}
        Path home=Files.createDirectory(root.resolve("accounts"));
        OwnerCloudArea areas=new OwnerCloudArea(home.toFile(),Files.createDirectory(home.resolve("meta")).toFile(),p->{});
        Map<File,Vault> vaults=new HashMap<>();
        OwnerCloudArea.VaultFactory factory=p->vaults.computeIfAbsent(p.root,k->new Vault());
        Cloud cloud=new Cloud();
        find(cloud.cloud,A).put("photo","");
        find(cloud.cloud,B).put("photo",null);
        cloud.cloud.put("exercises",Arrays.asList(row("id",S,"name","walk","date",DAY,"kcal",12L,"minutes",3L,"photo","")));
        CloudPrimaryLogin login=new CloudPrimaryLogin(areas,new AndroidR1Transport(URI.create("https://isolation.invalid/"),CLOCK,cloud),
            cloud,factory,CLOCK,p->{});
        eq("cloud open",login.login(areas.read(),"fake",new char[0],()->true).code,"readOnly");
        OwnerCloudArea.Selection account=areas.read();
        File diary=new File(areas.open(account,factory,CLOCK).journal,"data.json");
        Map<String,Object> doc=R1Json.object(Journal.read(diary));
        eq("meals",((List<?>)doc.get("meals")).size(),2);
        eq("exercises",((List<?>)doc.get("exercises")).size(),1);
        areas.logout(account);
        eq("guest",areas.read().cloud,false);
        eq("guest separate",areas.guest().journal.equals(diary.getParentFile()),false);
        eq("returning account",login.login(areas.read(),"fake",new char[0],()->true).code,"localLedgerResumed");
        eq("same directory",OwnerCloudArea.same(account,areas.read()),true);
        System.out.println("PASS empty photos, full first read, guest isolation and original owner resume");
    }
}
