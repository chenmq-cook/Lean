package cn.lean.journal;

import static cn.lean.journal.CatalogAddGate.*;
import java.util.*;
import java.io.*;
import java.time.*;
import java.net.URI;
import java.nio.file.*;
import java.util.concurrent.*;

public final class RealtimeGate {
    static final AndroidR1Foreground.Binding scope=new AndroidR1Foreground.Binding(OWNER,EPOCH);
    static ConfirmedForegroundBase receiver(State s){
        return new ConfirmedForegroundBase(s.journal,s.meta,x->{},(binding,commit)->commit.apply(),CLOCK);
    }
    static AndroidR1Transport.Ledger read(State s)throws Exception{
        return NativeQuickReview.get(s.auth,s.wire,s.auth.lease(),()->true);
    }
    static void await(BlockingQueue<Long> seen,long revision,long timeout)throws Exception{
        long until=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(timeout);
        while(System.nanoTime()<until){
            Long next=seen.poll(until-System.nanoTime(),TimeUnit.NANOSECONDS);
            if(next!=null&&next==revision)return;
        }
        throw new AssertionError("missing revision "+revision);
    }
    public static void main(String... args)throws Exception{
        Path root=Paths.get(args[0]);
        for(boolean food:new boolean[]{true,false}){
            test("R3 native rename preserves fractional "+(food?"food values":"exercise rate"),()->{
                State s=new State(root.resolve("template-"+food));
                Map<String,Object> doc=document();
                String table=food?"customFoods":"customExercises";
                doc.put(table,Arrays.asList(food?row("id",CF,"n","原名","k",231.4,"g",87.5):
                    row("id",S,"n","原名","kcalPerHour",125.4)));
                s.plantLocal(doc);
                NativeFixtureActions.RecordEdit edit=s.actions.recordEditor(food?"customFood":"customExercise",DAY,food?CF:S);
                Map<String,String> input=new LinkedHashMap<>();
                input.put("n","新名");
                String key=food?"k":"kcalPerHour";
                input.put(key,food?"231.40":"125.4");
                if(food)input.put("g","87.5");else input.put("mode","time");
                Map<String,Object> result=s.actions.recordValues(edit,input).row;
                eq("name",result.get("n"),"新名");
                eq("unchanged",num(result,key),food?231.4:125.4);
                if(food){eq("grams",num(result,"g"),87.5);eq("protein absent",result.containsKey("p"),false);}
                input.put(key,"99.8");
                eq("changed rounds as before",num(s.actions.recordValues(edit,input).row,key),100d);
            });
        }
        test("R3 UTC+8 meal boundaries match the renderer across New Year",()->{
            Instant midnight=Instant.parse("2026-12-31T16:00:00Z");
            for(int hour:new int[]{0,9,10,14,15,20,21,23}){
                Instant at=midnight.plusSeconds(3600L*hour);
                eq("slot "+hour,NativeQuickMeal.mealAt(at),hour<10?"breakfast":hour<15?"lunch":hour<21?"dinner":"snack");
            }
        });
        test("R3 manual zero-kcal timestamp reaches the cloud once",()->{
            State s=new State(root.resolve("manual-zero-time"));
            NativeMealJournal.LocalSave saved=s.actions.saveMeal(s.actions.mealEditor(null),null,
                row("date",DAY,"name","茶","meal","snack","kcal",0L,"grams",0L,"servings",0L));
            eq("queued",saved.code,"localPending");
            eq("local timestamp",find(s.local(),saved.id).get("ts"),CLOCK.millis());
            s.restart();
            eq("sent",s.actions.syncExactRecord("meals",saved.id,()->true),NativeRecordGate.Outcome.APPLIED_CLOUD);
            eq("cloud timestamp",find(s.backend.cloud,saved.id).get("ts"),CLOCK.millis());
            eq("zero",num(find(s.backend.cloud,saved.id),"kcal"),0d);
            eq("one send",s.backend.mutates,1);
        });
        for(String mode:Arrays.asList("sparse-online","sparse-offline","complete")){
            test("R1 formula reset "+mode+" sends explicit fields without inventing today's budget",()->{
                State s=new State(root.resolve("formula-"+mode));
                Map<String,Object> head=document();
                Map<String,Object> profile=row("tdeeOverride",2400L,"proTarget",180L,"deficit",600L,"carbTarget",125L);
                if("complete".equals(mode)){
                    profile.putAll(row("sex","male","age",36L,"height",180L,"activity",1.5,"exerciseCredit",1L,"kcalFuzz",100L,"kcalLow",70L));
                    head.put("weights",Arrays.asList(row("date",DAY,"id",S,"kg",70L)));
                }
                head.put("profile",profile);s.seedHead(head,7);s.backend.cloud=head;s.plantLocal(head);s.compose();
                Map<String,Object> edits=new LinkedHashMap<>();Set<String> resets=new LinkedHashSet<>();
                NativeProfileFields.resetFormula(edits,resets);
                LocalDate today=LocalDate.parse(DAY);
                NativeSettingsJournal.Local staged;
                if(mode.endsWith("offline")){
                    VerifiedOfflineSettings offline=new VerifiedOfflineSettings(s.auth,s.actions.settings,s.journal,s.meta,x->{},CLOCK);
                    offline.remember(scope,s.actions.settingsGate.read(OWNER,7),()->true);
                    s.backend.offline=true;
                    staged=offline.save(OWNER,EPOCH,edits,resets,today,()->true);s.backend.offline=false;
                }else{
                    eq("online",s.actions.recheckIdentity().code,"readOnly");
                    staged=s.actions.saveProfileAndBudget(s.actions.settingsEditor(),edits,resets,today);
                }
                eq("queued",staged.code,"localSettingsPending");
                s.restart();
                eq("ack",s.actions.settings.resume(s.actions.settingsGate,OWNER,EPOCH,7,()->true),NativeSettingsGate.Status.ACK);
                Map<String,Object> updated=R1Json.map(s.backend.cloud.get("profile"));
                eq("reset",updated.get("tdeeOverride"),null);eq("protein",updated.get("proTarget"),null);
                eq("deficit",updated.get("deficit"),500L);eq("untouched",updated.get("carbTarget"),125L);
                eq("goal from real inputs only",s.backend.cloud.containsKey("goalHistory"),mode.equals("complete"));
                eq("one patch",s.backend.patches,1);
            });
        }
        test("R1 first login, logout, second owner and original offline ledger resume",()->{
            Path home=Files.createDirectories(root.resolve("accounts"));
            OwnerCloudArea areas=new OwnerCloudArea(home.toFile(),Files.createDirectory(home.resolve("meta")).toFile(),p->{});
            Map<File,Vault> vaults=new HashMap<>();
            OwnerCloudArea.VaultFactory factory=paths->vaults.computeIfAbsent(paths.root,k->new Vault());
            Cloud cloud=new Cloud();
            AndroidR1Transport transport=new AndroidR1Transport(URI.create("https://isolation.invalid/"),CLOCK,cloud);
            CloudPrimaryLogin flow=new CloudPrimaryLogin(areas,transport,cloud,factory,CLOCK,p->{});
            File guest=areas.guest().journal;Files.createDirectories(guest.toPath());
            File guestFile=new File(guest,"data.json");Journal.put(guestFile,R1Json.bytes(document(),Journal.MAX_DOC));
            byte[] guestBefore=Journal.read(guestFile);
            eq("first",flow.login(areas.read(),"fake",new char[0],()->true).code,"readOnly");
            OwnerCloudArea.Selection first=areas.read();
            OwnerCloudArea.Paths a=areas.open(first,factory,CLOCK);
            File diary=new File(a.journal,"data.json");
            Map<String,Object> local=R1Json.map(canonical(R1Json.object(Journal.read(diary))));find(local,A).put("kcal",333L);
            Journal.put(diary,R1Json.bytes(local,Journal.MAX_DOC));
            Journal opened=new Journal(a.journal);opened.load();
            NativeSettingsJournal journal=new NativeSettingsJournal(opened,a.meta,p->{});
            NativeSessionAuthority auth=new NativeSessionAuthority(cloud,factory.open(a),CLOCK);
            auth.bind(OWNER);auth.login("fake",new char[0]);
            NativeSettingsGate gate=new NativeSettingsGate(auth,transport,CLOCK,journal);
            eq("draft",journal.stageExplicit(gate,gate.read(OWNER,7),row("targetWeight",60L),Collections.emptySet(),null,null).code,"localSettingsPending");
            areas.logout(first);
            eq("guest",areas.read().cloud,false);eq("guest bytes",Arrays.equals(guestBefore,Journal.read(guestFile)),true);
            eq("old inactive",areas.isActive(first,a),false);
            cloud.account="own_00000000000000000000000000000002";
            eq("second",flow.login(areas.read(),"fake",new char[0],()->true).code,"readOnly");
            OwnerCloudArea.Paths b=areas.open(areas.read(),factory,CLOCK);
            eq("isolated",a.root.equals(b.root),false);
            eq("second meal",find(R1Json.object(Journal.read(new File(b.journal,"data.json"))),A).get("kcal"),144L);
            eq("no draft",new NativeSettingsJournal(new Journal(b.journal),b.meta,p->{}).hasPending(),false);
            cloud.account=OWNER;
            eq("resumed",flow.login(areas.read(),"fake",new char[0],()->true).code,"localLedgerResumed");
            eq("selection",OwnerCloudArea.same(first,areas.read()),true);
            eq("unsent meal",find(R1Json.object(Journal.read(diary)),A).get("kcal"),333L);
            eq("unsent draft",journal.hasPending(),true);
            eq("no writes during login",cloud.mutates+cloud.patches,0);
        });
        test("R1 session revoked or expired, previous read cannot apply across owners",()->{
            Cloud cloud=new Cloud();Vault vault=new Vault();
            NativeSessionAuthority auth=new NativeSessionAuthority(cloud,vault,CLOCK);
            auth.bind(OWNER);auth.login("fake",new char[0]);
            NativeSessionAuthority.Lease old=auth.lease();
            try{auth.read(old,x->{throw new NativeSessionAuthority.Failure(NativeSessionAuthority.Kind.UNAUTHORIZED);});
                throw new AssertionError("revoked accepted");
            }catch(NativeSessionAuthority.Failure e){eq("revoked",e.kind,NativeSessionAuthority.Kind.UNAUTHORIZED);}
            eq("forgot revoked",vault.s,null);
            auth.bind("own_00000000000000000000000000000002");
            try{auth.apply(old,()->{throw new AssertionError("stale read committed");});throw new AssertionError("lease reused");}
            catch(NativeSessionAuthority.Failure e){eq("owner switched",e.kind,NativeSessionAuthority.Kind.STALE);}
            vault.s=cloud.login("fake",new char[0]);
            NativeSessionAuthority later=new NativeSessionAuthority(cloud,vault,Clock.offset(CLOCK,Duration.ofHours(1)));
            later.bind(OWNER);
            try{later.leaseForBoundRead(OWNER);throw new AssertionError("expired");}
            catch(NativeSessionAuthority.Failure e){eq("expired",e.kind,NativeSessionAuthority.Kind.UNAUTHORIZED);}
            eq("expired cleared",vault.s,null);
        });
        test("R1 restore epoch invalidates previous record ticket and read proof",()->{
            State s=new State(root.resolve("epoch-fence"));
            Map<String,Object> local=document();find(local,A).put("kcal",155L);s.plantLocal(local);
            eq("queued",s.actions.adoptStrandedMeals(()->true),1);
            AndroidR1Transport.Ledger previous=read(s);
            new NativeMealJournal(s.journal,s.meta,p->{}).advanceRestoreEpoch();
            s.restart();eq("old proof",receiver(s).acceptsAuthenticatedProof(scope,previous),false);
            s.actions.syncExactRecord("meals",A,()->true);
            eq("no old POST",s.backend.mutates,0);
        });
        for(String table:Arrays.asList("meals","customFoods","exercises")){
            test("R1 optional managed field removal reaches cloud on "+table+" and preserves extensions",()->{
                State s=new State(root.resolve("optional-"+table));
                Map<String,Object> head=document();
                if(table.equals("exercises"))head.put(table,Arrays.asList(row("id",S,"date",DAY,"name","run","minutes",30L,"unit","min","kcal",120L)));
                String id=table.equals("customFoods")?CF:table.equals("meals")?A:S;
                String field=table.equals("customFoods")?"g":table.equals("meals")?"grams":"unit";
                NativeRecordGate.rawRow(head,table,id).put("ext","cloud");
                s.seedHead(head,7);s.backend.cloud=head;s.compose();
                Map<String,Object> local=R1Json.map(canonical(head));
                NativeRecordGate.rawRow(local,table,id).remove(field);
                s.plantLocal(local);eq("queued",s.actions.adoptStrandedMeals(()->true),1);
                eq("sent",s.actions.syncExactRecord(table,id,()->true),NativeRecordGate.Outcome.APPLIED_CLOUD);
                Map<String,Object> saved=NativeRecordGate.rawRow(s.backend.cloud,table,id);
                eq("removed",saved.containsKey(field),false);eq("unknown extension",saved.get("ext"),"cloud");
            });
        }
        for(String scenario:Arrays.asList("partial","reset","equivocation","peer","interrupted")){
            test("R1 restarted explicit settings "+scenario,()->{
                State s=new State(root.resolve("explicit-"+scenario));
                Map<String,Object> head=document();head.put("profile",row("targetWeight",60L,"carbTarget",150L));
                s.backend.cloud=head;s.plantLocal(head);s.seedHead(head,7);s.compose();
                if(scenario.equals("interrupted")){
                    NativeSettingsJournal cut=new NativeSettingsJournal(s.journal,s.meta,path->{throw new IOException("synthetic cut");});
                    NativeSettingsGate.Baseline base=s.actions.settingsGate.read(OWNER,7);
                    try{cut.stageExplicit(s.actions.settingsGate,base,row("targetWeight",65L),Collections.emptySet(),null,null);
                        throw new AssertionError("expected interruption");
                    }catch(IOException expected){eq("cut",expected.getMessage(),"synthetic cut");}
                    s.restart();
                    eq("no orphaned ticket",s.actions.settings.hasPending(),false);
                    eq("ledger unchanged",s.local().get("profile"),head.get("profile"));return;
                }
                boolean reset=scenario.equals("reset");
                NativeSettingsJournal.Local staged=s.actions.settings.stageExplicit(s.actions.settingsGate,s.actions.settingsGate.read(OWNER,7),
                    reset?Collections.emptyMap():row("targetWeight",65L,"carbTarget",120L),
                    reset?Collections.singleton("targetWeight"):Collections.emptySet(),null,null);
                eq("staged",staged.code,"localSettingsPending");
                s.restart();
                if(scenario.equals("equivocation"))find(head,B).put("kcal",911L);
                else{
                    s.backend.revision++;
                    head.put("profile",reset?row("carbTarget",150L):
                        row("targetWeight",scenario.equals("peer")?66L:65L,"carbTarget",150L));
                }
                NativeSettingsGate.Status got=s.actions.settings.resume(s.actions.settingsGate,OWNER,EPOCH,7,()->true);
                boolean conflict=scenario.equals("equivocation")||scenario.equals("peer");
                eq("readback",got,conflict?NativeSettingsGate.Status.REVIEW:
                     reset?NativeSettingsGate.Status.CLOUD_MATCH:NativeSettingsGate.Status.ACK);
                eq("patches",s.backend.patches,scenario.equals("partial")?1:0);
                eq("pending",s.actions.settings.hasPending(),conflict);
            });
        }
        test("R1 birthday-only profile derives budget at ledger midnight",()->{
            Map<String,Object> p=row("sex","male","birthday","1990-12-19","height",180L,"activity",1.5,
                "deficit",500L,"exerciseCredit",1L,"kcalFuzz",100L,"kcalLow",70L);
            GoalTodaySnapshot.Result r=GoalTodaySnapshot.derive(OWNER,OWNER,true,Instant.parse("2026-12-18T16:00:01Z"),
                p,Arrays.asList(row("date",DAY,"kg",70L)),null,false,row("activity",1.6),Collections.emptySet());
            eq("state",r.state,GoalTodaySnapshot.State.READY);
            eq("baseline",r.value.get("baseline"),2640d);
            p.put("age",40L);eq("explicit age wins",GoalTodaySnapshot.age(p,r.day),40);
        });
        for(String table:Arrays.asList("meals","weights","exercises","customFoods")){
            test("R1 second legacy offline save replaces the unsent "+table+" projection across restart",()->{
                State s=new State(root.resolve("legacy-chain-"+table));
                String key="meals".equals(table)?A:"customFoods".equals(table)?CF:S;
                String field="weights".equals(table)?"kg":"customFoods".equals(table)?"k":"kcal";
                Map<String,Object> local=document();
                if("weights".equals(table))local.put(table,Arrays.asList(row("id",key,"date",DAY,"kg",72L)));
                if("exercises".equals(table))local.put(table,Arrays.asList(row("id",key,"date",DAY,"name","run","minutes",12L,"kcal",72L)));
                Map<String,Object> target=NativeRecordGate.rawRow(local,table,key);
                target.put(field,72L);target.put("photo","private.jpg");
                s.plantLocal(local);
                eq("first scan",s.actions.adoptStrandedMeals(()->true),1);
                target.put(field,69L);
                s.plantLocal(local);s.restart();s.actions.adoptStrandedMeals(()->true);
                eq("send latest",s.actions.syncExactRecord(table,key,()->true),NativeRecordGate.Outcome.APPLIED_CLOUD);
                Map<String,Object> cloud=NativeRecordGate.rawRow(s.backend.cloud,table,key);
                eq("latest landed",cloud.get(field),69L);eq("no photo sent",cloud.containsKey("photo"),false);
                eq("photo retained",NativeRecordGate.rawRow(s.local(),table,key).get("photo"),"private.jpg");
                eq("single mutation",s.backend.mutates,1);
            });
        }
        test("R1 manual meal creates an immediate independent custom-food ticket",()->{
            State s=new State(root.resolve("auto-template"));
            NativeMealJournal.LocalSave meal=s.actions.saveMeal(s.actions.mealEditor(null),null,
                row("date",DAY,"name","手工配方","meal","lunch","kcal",231L,"grams",0L,"servings",0L));
            eq("saved",meal.code,"localPending");
            eq("food queued before next poll",s.actions.pendingRecords(),true);
            eq("meal push",s.actions.syncExactRecord("meals",meal.id,()->true),NativeRecordGate.Outcome.APPLIED_CLOUD);
            s.actions.syncStrandedRecords(()->true);
            eq("remote food",((List<?>)s.backend.cloud.get("customFoods")).size(),2);
            eq("both pushed",s.backend.mutates,2);
        });
        test("R1 sparse custom food with zero kcal can be logged",()->{
            State s=new State(root.resolve("sparse"));
            Map<String,Object> local=document();
            local.put("customFoods",Arrays.asList(row("id",CF,"n","茶","k",0L)));
            s.plantLocal(local);
            NativeMealJournal.LocalSave saved=s.catalog("{\"op\":\"catalogAdd\",\"day\":\""+DAY+"\",\"meal\":\"lunch\",\"qty\":1,\"food\":{\"kind\":\"custom\",\"id\":\""+CF+"\"}}");
            eq("queued",saved.code,"localPending");
            eq("push",s.actions.syncExactRecord("meals",saved.id,()->true),NativeRecordGate.Outcome.APPLIED_CLOUD);
            eq("zero kcal",num(find(s.backend.cloud,saved.id),"kcal"),0d);
        });
        test("R1 photo meal plus, undo, repeat retain one private attachment and correct calories",()->{
            State s=new State(root.resolve("photo-shortcut"));
            Map<String,Object> local=document();find(local,A).put("photo","private.jpg");s.plantLocal(local);
            for(String op:Arrays.asList("plus","undo","repeat")){
                String locator=new String(R1Json.bytes(row("op",op,"day",DAY,"seen",NativeQuickMeal.project(find(s.local(),A))),8192),"UTF-8");
                NativeMealJournal.LocalSave saved=s.actions.saveShortcut(s.actions.chooseShortcut(locator),0,()->true);
                eq("queued",saved.code,"localPending");
                eq("push",s.actions.syncExactRecord("meals",saved.id,()->true),NativeRecordGate.Outcome.APPLIED_CLOUD);
                eq("no photo",find(s.backend.cloud,saved.id).get("photo"),null);
                eq("source photo",find(s.local(),A).get("photo"),"private.jpg");
                eq("calories",num(find(s.backend.cloud,saved.id),"kcal"),op.equals("plus")?288d:144d);
            }
            eq("one new row",mealCount(s.backend.cloud),3);
        });
        test("R1 weighed addition never merges into a hand-entered unmeasured meal",()->{
            State s=new State(root.resolve("hand-weighed"));
            Map<String,Object> local=document(),original=find(local,A);
            original.put("name","米饭");original.put("servings",0L);s.plantLocal(local);
            NativeMealJournal.LocalSave saved=s.catalog(s.builtin(0,"米饭",100,"breakfast"));
            ok("separate identity",saved.id!=null&&!saved.id.equals(A));
            eq("grams",num(find(s.local(),saved.id),"grams"),100d);
            eq("manual unchanged",num(find(s.local(),A),"kcal"),144d);
        });
        test("JVM meal upload reaches Windows, Windows delete and add return to Android",()->{
            State s=new State(root.resolve("roundtrip"));
            NativeMealJournal.LocalSave added=s.catalog(s.builtin(0,"米饭",200,"lunch"));
            eq("push",s.actions.syncExactRecord("meals",added.id,()->true),NativeRecordGate.Outcome.APPLIED_CLOUD);
            Path exchange=root.resolve("roundtrip.json");
            Files.write(exchange,R1Json.bytes(row("base",document(),"remote",s.backend.cloud,
                "revision",s.backend.revision,"added",added.id),Journal.MAX_DOC));
            Process pc=new ProcessBuilder("node",args[1],"--android-roundtrip",exchange.toString()).inheritIO().start();
            eq("Windows session",pc.waitFor(),0);
            Map<String,Object> result=R1Json.object(Files.readAllBytes(exchange));
            s.backend.cloud=R1Json.map(result.get("remote"));s.backend.revision=((Number)result.get("revision")).intValue();
            eq("no conflict",receiver(s).observe(scope,read(s)).retainedConflicts,0);
            s.restart();eq("PC deletion",find(s.local(),added.id),null);
            ok("PC addition",find(s.local(),"50505050-5050-4050-8050-000000000042")!=null);
            eq("no resurrection",s.actions.adoptStrandedMeals(()->true),0);
        });
        test("SSE wakes before poll, silent stream polls, EOF reconnects and background stops",()->{
            State s=new State(root.resolve("events"));
            BlockingQueue<PipedOutputStream> connections=new LinkedBlockingQueue<>();
            BlockingQueue<Long> seen=new LinkedBlockingQueue<>();
            AndroidR1Transport wire=new AndroidR1Transport(URI.create("https://isolation.invalid/"),CLOCK,(req,stream)->{
                if(!stream)return s.backend.exchange(req,false);
                PipedInputStream input=new PipedInputStream();
                connections.add(new PipedOutputStream(input));
                return new AndroidR1Transport.Reply(200,"text/event-stream",null,-1,input,()->{});
            });
            try(AndroidR1Foreground runner=new AndroidR1Foreground(s.auth,wire,receiver(s),n->seen.add(n.revision),CLOCK,900)){
                runner.networkValidated(true);runner.foreground(scope);
                await(seen,7,2500);
                PipedOutputStream output=connections.poll(2,TimeUnit.SECONDS);
                s.backend.deleteRemotely(A);
                output.write(("id: 8\nevent: ledger.changed\ndata: {\"revision\":8,\"entities\":[\"meals\"],\"origin_device\":null}\n\n").getBytes("UTF-8"));
                output.flush();await(seen,8,700);eq("pushed",find(s.local(),A),null);
                s.backend.deleteRemotely(B);await(seen,9,2500);eq("polled",mealCount(s.local()),0);
                output.close();ok("reconnect",connections.poll(4,TimeUnit.SECONDS)!=null);
                runner.background();int count=s.backend.gets;Thread.sleep(1050);eq("stopped",s.backend.gets,count);
            }
        });
        test("mixed remote missing row and settings install on disk, reject stale GET after restart",()->{
            State s=new State(root.resolve("mixed"));AndroidR1Transport.Ledger stale=read(s);
            s.backend.deleteRemotely(A);s.backend.cloud.remove("_tombstones");s.backend.cloud.put("profile",row("targetWeight",65L));
            AndroidR1Foreground.Notice n=receiver(s).observe(scope,read(s));
            eq("applied",n.code,AndroidR1Foreground.Notice.Code.APPLIED);eq("conflicts",n.retainedConflicts,1);
            s.restart();eq("retained",find(s.local(),A)!=null,true);
            eq("settings",s.local().get("profile"),row("targetWeight",65L));
            eq("stale proof",receiver(s).acceptsAuthenticatedProof(scope,stale),false);
        });
        test("observed unmarked deletion removes edited backing row without review",()->{
            State s=new State(root.resolve("observed"));
            Map<String,Object> local=document();find(local,A).put("kcal",300L);s.plantLocal(local);
            s.actions.deletes.confirm(s.actions.deletes.choose(DAY,A),()->true);
            s.backend.deleteRemotely(A);s.backend.cloud.remove("_tombstones");
            AndroidR1Transport.Ledger checked=s.actions.deletes.drain(OWNER,7,()->true);
            AndroidR1Foreground.Notice n=receiver(s).observe(scope,checked);
            eq("removed",find(s.local(),A),null);eq("no overlap",n.retainedConflicts,0);
        });
        test("partial receive persists its revision floor but retains the conflicting ancestor",()->{
            State s=new State(root.resolve("partial"));AndroidR1Transport.Ledger stale=read(s);
            Map<String,Object> local=document();find(local,B).put("kcal",900L);s.plantLocal(local);
            s.backend.deleteRemotely(A);find(s.backend.cloud,B).put("kcal",800L);
            AndroidR1Foreground.Notice n=receiver(s).observe(scope,read(s));
            eq("one real overlap",n.retainedConflicts,1);eq("gone",find(s.local(),A),null);
            s.restart();eq("older",receiver(s).acceptsAuthenticatedProof(scope,stale),false);
            eq("same",receiver(s).acceptsAuthenticatedProof(scope,read(s)),true);
            find(s.backend.cloud,B).put("kcal",810L);
            eq("contradiction",receiver(s).acceptsAuthenticatedProof(scope,read(s)),false);
            eq("received ancestor revision",receiver(s).confirmedHead(scope).revision,8L);
            eq("conflicting row keeps base in ancestor",find(receiver(s).confirmedHead(scope).raw,B).get("kcal"),700L);
            eq("pending edit",find(s.local(),B).get("kcal"),900L);
            s.backend.cloud.put("meals",Arrays.asList(find(s.backend.cloud,B),meal(S,"梨",111,"lunch")));
            s.backend.revision++;receiver(s).observe(scope,read(s));s.restart();
            eq("independent insert",find(s.local(),S).get("kcal"),111L);
            find(s.backend.cloud,S).put("kcal",222L);s.backend.revision++;
            eq("still one overlap",receiver(s).observe(scope,read(s)).retainedConflicts,1);
            eq("second independent edit",find(s.local(),S).get("kcal"),222L);
            s.backend.cloud.put("meals",Collections.singletonList(find(s.backend.cloud,B)));s.backend.revision++;
            receiver(s).observe(scope,read(s));eq("unmarked loss during conflict",find(s.local(),S).get("kcal"),222L);
            s.restart();
            s.backend.cloud.put("meals",Arrays.asList(find(s.backend.cloud,B),meal(S,"梨",223,"lunch")));
            s.backend.revision++;receiver(s).observe(scope,read(s));
            eq("restored snapshot resumes receiving edits",find(s.local(),S).get("kcal"),223L);
            s.backend.deleteRemotely(S);receiver(s).observe(scope,read(s));
            eq("explicit deletion still applied",find(s.local(),S),null);
        });
        test("newer unmarked absence settles a queued custom food deletion",()->{
            State s=new State(root.resolve("food-deletion"));
            NativeExerciseOutbox q=s.actions.meals.recordOutbox("customFoods");
            eq("queued",q.remove(OWNER,EPOCH,"自制鸡胸",CF).code,"localPending");
            s.backend.cloud.put("customFoods",Collections.emptyList());s.backend.revision++;
            eq("settled",q.send(OWNER,EPOCH,CF,8,()->true),NativeRecordGate.Outcome.ALREADY_VISIBLE);
            eq("empty",q.pending(OWNER,EPOCH),false);eq("no replay",s.backend.mutates,0);
        });
        test("no head still consumes authenticated tombstone without fake conflicts",()->{
            State s=new State(root.resolve("legacy"));
            Files.delete(s.meta.toPath().resolve("lean-foreground-anchor-v1").resolve(SessionSignOutFence.ownerDigest(OWNER)+".json"));
            s.backend.deleteRemotely(A);
            AndroidR1Foreground.Notice n=receiver(s).observe(scope,read(s));
            eq("conflicts",n.retainedConflicts,0);eq("removed",find(s.local(),A),null);eq("preserved",mealCount(s.local()),1);
        });
        test("offline setting survives unrelated meal write and restart, lost ACK read back once",()->{
            State s=new State(root.resolve("setting"));
            VerifiedOfflineSettings offline=new VerifiedOfflineSettings(s.auth,s.actions.settings,s.journal,s.meta,x->{},CLOCK);
            offline.remember(scope,s.actions.settingsGate.read(OWNER,7),()->true);s.backend.offline=true;
            eq("queued",offline.save(OWNER,EPOCH,row("targetWeight",65L),Collections.emptySet(),LocalDate.parse(DAY),()->true).code,"localSettingsPending");
            eq("revised",offline.save(OWNER,EPOCH,row("targetWeight",64L),Collections.emptySet(),LocalDate.parse(DAY),()->true).code,"localSettingsPending");
            Map<String,Object> local=document();local.put("profile",s.local().get("profile"));
            find(local,B).put("kcal",800L);s.plantLocal(local);s.restart();
            s.backend.offline=false;s.backend.loseAck=true;
            eq("wrong epoch",s.actions.settings.resume(s.actions.settingsGate,OWNER,"other",7,()->true),NativeSettingsGate.Status.STALE);
            eq("uncertain",s.actions.settings.resume(s.actions.settingsGate,OWNER,EPOCH,7,()->true),NativeSettingsGate.Status.OUTCOME_UNKNOWN);
            s.restart();eq("confirmed",s.actions.settings.resume(s.actions.settingsGate,OWNER,EPOCH,7,()->true),NativeSettingsGate.Status.CLOUD_MATCH);
            eq("latest value",s.backend.cloud.get("profile"),row("targetWeight",64L));eq("single PATCH",s.backend.patches,1);eq("settled",s.actions.settings.hasPending(),false);
        });
        test("repeated offline weight edit coalesces and cloud marker retires the queue",()->{
            State s=new State(root.resolve("weight"));NativeExerciseOutbox q=s.actions.meals.recordOutbox("weights");
            for(long kg:new long[]{68,67})
                eq("queued",q.add(OWNER,EPOCH,Journal.read(s.journal.data),S,row("date",DAY,"kg",kg),null).code,"localPending");
            eq("latest",NativeRecordGate.rawRow(s.local(),"weights",S).get("kg"),67L);
            s.backend.cloud.put("_tombstones",Arrays.asList(row("entity","weights","id",S)));s.backend.revision++;
            receiver(s).observe(scope,read(s));q.send(OWNER,EPOCH,null,8,()->true);
            eq("gone",NativeRecordGate.rawRow(s.local(),"weights",S),null);eq("retired",q.pending(OWNER,EPOCH),false);
            eq("no replay",s.backend.mutates,0);
        });

        test("complete receive with stranded local row binds head to installed bytes, no REVIEW loop",()->{
            State s=new State(root.resolve("complete-local-sha"));
            Map<String,Object> local=document();
            List<Object> rows=new ArrayList<>((List<?>)local.get("meals"));
            rows.add(meal(S,"红提",111,"dinner"));
            local.put("meals",rows);s.plantLocal(local);
            find(s.backend.cloud,B).put("kcal",800L);s.backend.revision++;
            eq("applied",receiver(s).observe(scope,read(s)).code,AndroidR1Foreground.Notice.Code.APPLIED);
            eq("stranded kept",find(s.local(),S)!=null,true);
            eq("cloud edit installed",find(s.local(),B).get("kcal"),800L);
            ok("anchor viable on installed bytes",receiver(s).anchorViable(scope));
            s.restart();
            eq("second poll local pending, not review",receiver(s).observe(scope,read(s)).code,
                AndroidR1Foreground.Notice.Code.LOCAL_PENDING);
        });
        test("no head: cloud additions install, head rebuilds, stranded row then sweeps",()->{
            State s=new State(root.resolve("no-head-rebuild"));
            Files.delete(s.meta.toPath().resolve("lean-foreground-anchor-v1")
                .resolve(SessionSignOutFence.ownerDigest(OWNER)+".json"));
            Map<String,Object> local=document();
            List<Object> localRows=new ArrayList<>((List<?>)local.get("meals"));
            localRows.add(meal(T,"本地餐",222,"dinner"));local.put("meals",localRows);
            s.plantLocal(local);
            List<Object> cloudRows=new ArrayList<>((List<?>)s.backend.cloud.get("meals"));
            cloudRows.add(meal(S,"云端餐",111,"dinner"));
            s.backend.cloud.put("meals",cloudRows);s.backend.revision++;
            AndroidR1Foreground.Notice n=receiver(s).observe(scope,read(s));
            eq("applied",n.code,AndroidR1Foreground.Notice.Code.APPLIED);
            eq("cloud addition installed",find(s.local(),S)!=null,true);
            eq("local stranded preserved",find(s.local(),T)!=null,true);
            eq("head rebuilt",receiver(s).confirmedHead(scope).revision,8L);
            s.restart();
            eq("second poll signals stranded, not current",receiver(s).observe(scope,read(s)).code,
                AndroidR1Foreground.Notice.Code.LOCAL_PENDING);
            eq("stranded adopted after rebuild",s.actions.adoptStrandedMeals(()->true),1);
            eq("stranded pushes",s.actions.syncShortcuts(()->true),NativeRecordGate.Outcome.APPLIED_CLOUD);
            eq("stranded in cloud",find(s.backend.cloud,T)!=null,true);
        });
        test("head rebuild with nothing to install signals stranded sweep at once",()->{
            State s=new State(root.resolve("no-head-stranded-only"));
            Files.delete(s.meta.toPath().resolve("lean-foreground-anchor-v1")
                .resolve(SessionSignOutFence.ownerDigest(OWNER)+".json"));
            Map<String,Object> local=document();
            List<Object> localRows=new ArrayList<>((List<?>)local.get("meals"));
            localRows.add(meal(T,"本地餐",222,"dinner"));local.put("meals",localRows);
            s.plantLocal(local);
            // Cloud unchanged: receive installs nothing, rebuilds the
            // head, and must report LOCAL_PENDING so the sweep runs now
            // instead of waiting for another stimulus.
            AndroidR1Foreground.Notice n=receiver(s).observe(scope,read(s));
            eq("local pending after rebuild",n.code,AndroidR1Foreground.Notice.Code.LOCAL_PENDING);
            eq("head rebuilt",receiver(s).confirmedHead(scope).revision,7L);
            eq("stranded adopted",s.actions.adoptStrandedMeals(()->true),1);
            eq("stranded pushes",s.actions.syncShortcuts(()->true),NativeRecordGate.Outcome.APPLIED_CLOUD);
            eq("stranded in cloud",find(s.backend.cloud,T)!=null,true);
        });
        test("partial received row versions deletes and is not re-adopted as stranded",()->{
            State s=new State(root.resolve("partial-received"));
            Map<String,Object> local=document();find(local,B).put("kcal",900L);s.plantLocal(local);
            find(s.backend.cloud,B).put("kcal",800L);s.backend.revision++;
            eq("one overlap",receiver(s).observe(scope,read(s)).retainedConflicts,1);
            List<Object> cloudRows=new ArrayList<>((List<?>)s.backend.cloud.get("meals"));
            cloudRows.add(meal(S,"梨",111,"lunch"));s.backend.cloud.put("meals",cloudRows);
            s.backend.revision++;
            eq("still one overlap",receiver(s).observe(scope,read(s)).retainedConflicts,1);
            eq("received row installed",find(s.local(),S)!=null,true);
            eq("deletion versions against received ancestor",
                receiver(s).deletionRevision(scope,"meals",S,find(s.local(),S)),9L);
            eq("confirmed head is received ancestor",receiver(s).confirmedHead(scope).revision,9L);
            ok("received row in ancestor",find(receiver(s).confirmedHead(scope).raw,S)!=null);
        });
        test("legacy saveData non-meal rows with photo queue and push",()->{
            State s=new State(root.resolve("legacy-records"));
            Map<String,Object> local=document();
            String ex="66666666-6666-4666-8666-666666666666";
            String wt="77777777-7777-4777-8777-777777777777";
            String fd="88888888-8888-4888-8888-888888888888";
            local.put("exercises",new ArrayList<>(Arrays.asList(row("id",ex,"date",DAY,"name","跑步",
                "minutes",30L,"kcal",300L,"ts",1766000000000L,"photo","ex.jpg"))));
            local.put("weights",new ArrayList<>(Arrays.asList(row("id",wt,"date",DAY,"kg",64.3,"photo","wt.jpg"))));
            List<Object> foods=new ArrayList<>((List<?>)local.get("customFoods"));
            foods.add(row("id",fd,"n","自制酸奶","k",90L,"c",5L,"f",3L,"p",8L,"g",100L,"uses",1L,"photo","fd.jpg"));
            local.put("customFoods",foods);
            s.plantLocal(local);
            eq("three stranded records adopted",s.actions.adoptStrandedRecords(()->true),3);
            eq("second sweep adopts none",s.actions.adoptStrandedRecords(()->true),0);
            eq("drain",s.actions.syncStrandedRecords(()->true),NativeRecordGate.Outcome.APPLIED_CLOUD);
            eq("exercise in cloud",NativeRecordGate.rawRow(s.backend.cloud,"exercises",ex)!=null,true);
            eq("weight in cloud",NativeRecordGate.rawRow(s.backend.cloud,"weights",wt)!=null,true);
            eq("food in cloud",NativeRecordGate.rawRow(s.backend.cloud,"customFoods",fd)!=null,true);
            eq("cloud rows carry no photo",NativeRecordGate.rawRow(s.backend.cloud,"weights",wt).containsKey("photo"),false);
            eq("local photo kept",NativeRecordGate.rawRow(s.local(),"weights",wt).get("photo"),"wt.jpg");
            eq("queues settled",s.actions.pendingRecords(),false);
        });
        test("non-meal delete against cloud edit deletes by id, legacy park self-heals",()->{
            State s=new State(root.resolve("scoped-delete-cloud-edit"));
            NativeExerciseOutbox q=s.actions.meals.recordOutbox("customFoods");
            eq("queued",q.remove(OWNER,EPOCH,"自制鸡胸",CF).code,"localPending");
            // Plant a legacy review park with a stale stored request.
            Path taskFile=null;
            try(java.util.stream.Stream<Path> walk=Files.walk(s.meta.toPath())){
                for(Path candidate:(Iterable<Path>)walk::iterator)
                    if(candidate.getFileName().toString().equals(CF+".json")&&
                       candidate.toString().contains("removals"))taskFile=candidate;
            }
            ok("removal task found",taskFile!=null);
            Map<String,Object> task=new LinkedHashMap<>(R1Json.object(Files.readAllBytes(taskFile)));
            task.put("reviewReason","cloudChanged");task.put("rejected",true);
            task.put("request",row("op_id",task.get("op"),"entity","customFoods","id",CF,
                "base_revision",7L,"op","delete","expected",task.get("expected")));
            Journal.put(taskFile.toFile(),R1Json.bytes(task,128*1024));
            // Peer edits the row after our delete tap.
            R1Json.map(((List<?>)s.backend.cloud.get("customFoods")).get(0)).put("k",250L);
            s.backend.revision++;
            eq("deletes by id",q.send(OWNER,EPOCH,CF,8,()->true),NativeRecordGate.Outcome.APPLIED_CLOUD);
            eq("cloud row gone",NativeRecordGate.rawRow(s.backend.cloud,"customFoods",CF),null);
            eq("queue settled",q.pending(OWNER,EPOCH),false);
            eq("no review rows",q.reviewRows(scope).size(),0);
        });
        test("offline basis refreshes on same-revision reads, survives past 7 days",()->{
            State s=new State(root.resolve("offline-refresh"));
            VerifiedOfflineSettings day0=new VerifiedOfflineSettings(s.auth,s.actions.settings,s.journal,s.meta,x->{},CLOCK);
            day0.remember(scope,s.actions.settingsGate.read(OWNER,7),()->true);
            Clock plus6=Clock.fixed(CLOCK.instant().plus(Duration.ofDays(6)),ZoneOffset.UTC);
            VerifiedOfflineSettings day6=new VerifiedOfflineSettings(s.auth,s.actions.settings,s.journal,s.meta,x->{},plus6);
            day6.remember(scope,s.actions.settingsGate.read(OWNER,7),()->true);
            Clock plus8=Clock.fixed(CLOCK.instant().plus(Duration.ofDays(8)),ZoneOffset.UTC);
            VerifiedOfflineSettings day8=new VerifiedOfflineSettings(s.auth,s.actions.settings,s.journal,s.meta,x->{},plus8);
            s.backend.offline=true;
            eq("offline save still queued at day 8",
                day8.save(OWNER,EPOCH,row("targetWeight",65L),Collections.emptySet(),
                    LocalDate.parse(DAY).plusDays(8),()->true).code,"localSettingsPending");
        });
        test("cross-day offline draft merges, goal history preserved, profile uploads",()->{
            State s=new State(root.resolve("offline-cross-day"));
            Map<String,Object> profile=row("sex","male","age",30L,"height",173L,"activity",1.5,
                "tdeeOverride",2400L,"deficit",500L,"exerciseCredit",0L,"kcalFuzz",100L,
                "kcalLow",70L,"targetWeight",70L);
            Map<String,Object> local=document();local.put("profile",new LinkedHashMap<>(profile));
            s.plantLocal(local);
            s.backend.cloud.put("profile",new LinkedHashMap<>(profile));
            Map<String,Object> head=document();head.put("profile",new LinkedHashMap<>(profile));
            s.seedHead(head,7);s.compose();
            VerifiedOfflineSettings day0=new VerifiedOfflineSettings(s.auth,s.actions.settings,s.journal,s.meta,x->{},CLOCK);
            day0.remember(scope,s.actions.settingsGate.read(OWNER,7),()->true);
            s.backend.offline=true;
            eq("day0 budget draft",day0.save(OWNER,EPOCH,row("deficit",300L),Collections.emptySet(),
                LocalDate.parse(DAY),()->true).code,"localSettingsPending");
            Clock plus1=Clock.fixed(CLOCK.instant().plus(Duration.ofDays(1)),ZoneOffset.UTC);
            VerifiedOfflineSettings day1=new VerifiedOfflineSettings(s.auth,s.actions.settings,s.journal,s.meta,x->{},plus1);
            eq("day1 profile merge queued",day1.save(OWNER,EPOCH,row("targetWeight",65L),
                Collections.emptySet(),LocalDate.parse(DAY).plusDays(1),()->true).code,"localSettingsPending");
            Map<String,Object> history=R1Json.map(s.local().get("goalHistory"));
            ok("day0 goal history preserved",history.containsKey(DAY));
            eq("merged profile local",R1Json.map(s.local().get("profile")).get("targetWeight"),65L);
            eq("merged deficit local",R1Json.map(s.local().get("profile")).get("deficit"),300L);
            s.backend.offline=false;
            NativeSettingsGate gate1=new NativeSettingsGate(s.auth,s.wire,plus1,s.actions.settings);
            eq("resume uploads merged profile",
                s.actions.settings.resume(gate1,OWNER,EPOCH,7,()->true),NativeSettingsGate.Status.ACK);
            eq("cloud deficit",R1Json.map(s.backend.cloud.get("profile")).get("deficit"),300L);
            eq("cloud targetWeight",R1Json.map(s.backend.cloud.get("profile")).get("targetWeight"),65L);
            eq("ticket settled",s.actions.settings.hasPending(),false);
        });
        test("cross-day save merges past-day draft even if its goal entry changed or vanished",()->{
            for(boolean vanish:new boolean[]{false,true}){
                State s=new State(root.resolve(vanish?"offline-cross-day-goal-gone":"offline-cross-day-goal-changed"));
                Map<String,Object> profile=row("sex","male","age",30L,"height",173L,"activity",1.5,
                    "tdeeOverride",2400L,"deficit",500L,"exerciseCredit",0L,"kcalFuzz",100L,
                    "kcalLow",70L,"targetWeight",70L);
                Map<String,Object> local=document();local.put("profile",new LinkedHashMap<>(profile));
                s.plantLocal(local);
                s.backend.cloud.put("profile",new LinkedHashMap<>(profile));
                Map<String,Object> head=document();head.put("profile",new LinkedHashMap<>(profile));
                s.seedHead(head,7);s.compose();
                VerifiedOfflineSettings day0=new VerifiedOfflineSettings(s.auth,s.actions.settings,s.journal,s.meta,x->{},CLOCK);
                day0.remember(scope,s.actions.settingsGate.read(OWNER,7),()->true);
                s.backend.offline=true;
                eq("day0 budget draft",day0.save(OWNER,EPOCH,row("deficit",300L),Collections.emptySet(),
                    LocalDate.parse(DAY),()->true).code,"localSettingsPending");
                // Overnight the past day's derived goal entry is removed /
                // recomputed in the journal; the profile draft must still
                // merge into today's save instead of falling back unqueued.
                Map<String,Object> overnight=new LinkedHashMap<>(s.local());
                Map<String,Object> history=new LinkedHashMap<>(R1Json.map(overnight.get("goalHistory")));
                if(vanish)history.remove(DAY);
                else{
                    Map<String,Object> changed=new LinkedHashMap<>(R1Json.map(history.get(DAY)));
                    changed.put("baseline",9999L);history.put(DAY,changed);
                }
                overnight.put("goalHistory",history);s.plantLocal(overnight);
                Clock plus1=Clock.fixed(CLOCK.instant().plus(Duration.ofDays(1)),ZoneOffset.UTC);
                VerifiedOfflineSettings day1=new VerifiedOfflineSettings(s.auth,s.actions.settings,s.journal,s.meta,x->{},plus1);
                eq("day1 merge queued despite past goal",day1.save(OWNER,EPOCH,row("targetWeight",65L),
                    Collections.emptySet(),LocalDate.parse(DAY).plusDays(1),()->true).code,"localSettingsPending");
                eq("merged deficit local",R1Json.map(s.local().get("profile")).get("deficit"),300L);
                eq("merged targetWeight local",R1Json.map(s.local().get("profile")).get("targetWeight"),65L);
                s.backend.offline=false;
                NativeSettingsGate gate1=new NativeSettingsGate(s.auth,s.wire,plus1,s.actions.settings);
                eq("resume uploads merged profile",
                    s.actions.settings.resume(gate1,OWNER,EPOCH,7,()->true),NativeSettingsGate.Status.ACK);
                eq("cloud deficit",R1Json.map(s.backend.cloud.get("profile")).get("deficit"),300L);
                eq("cloud targetWeight",R1Json.map(s.backend.cloud.get("profile")).get("targetWeight"),65L);
                eq("ticket settled",s.actions.settings.hasPending(),false);
            }
        });
        test("past-day goal does not bind profile on resume",()->{
            State s=new State(root.resolve("offline-past-goal"));
            Map<String,Object> profile=row("sex","male","age",30L,"height",173L,"activity",1.5,
                "tdeeOverride",2400L,"deficit",500L,"exerciseCredit",0L,"kcalFuzz",100L,
                "kcalLow",70L,"targetWeight",70L);
            Map<String,Object> local=document();local.put("profile",new LinkedHashMap<>(profile));
            s.plantLocal(local);
            s.backend.cloud.put("profile",new LinkedHashMap<>(profile));
            Map<String,Object> head=document();head.put("profile",new LinkedHashMap<>(profile));
            s.seedHead(head,7);s.compose();
            VerifiedOfflineSettings day0=new VerifiedOfflineSettings(s.auth,s.actions.settings,s.journal,s.meta,x->{},CLOCK);
            day0.remember(scope,s.actions.settingsGate.read(OWNER,7),()->true);
            s.backend.offline=true;
            eq("budget draft",day0.save(OWNER,EPOCH,row("deficit",300L),Collections.emptySet(),
                LocalDate.parse(DAY),()->true).code,"localSettingsPending");
            s.backend.offline=false;
            Clock plus2=Clock.fixed(CLOCK.instant().plus(Duration.ofDays(2)),ZoneOffset.UTC);
            NativeSettingsGate gate2=new NativeSettingsGate(s.auth,s.wire,plus2,s.actions.settings);
            eq("profile uploads despite past goal",
                s.actions.settings.resume(gate2,OWNER,EPOCH,7,()->true),NativeSettingsGate.Status.ACK);
            eq("cloud deficit",R1Json.map(s.backend.cloud.get("profile")).get("deficit"),300L);
            eq("ticket settled",s.actions.settings.hasPending(),false);
            ok("journal goal history untouched",
                R1Json.map(s.local().get("goalHistory")).containsKey(DAY));
        });
        test("SSE hint with lagging GET retries short, not 30s poll",()->{
            State s=new State(root.resolve("sse-lag"));
            BlockingQueue<PipedOutputStream> connections=new LinkedBlockingQueue<>();
            BlockingQueue<Long> seen=new LinkedBlockingQueue<>();
            java.util.concurrent.atomic.AtomicInteger lag=new java.util.concurrent.atomic.AtomicInteger();
            AndroidR1Transport wire=new AndroidR1Transport(URI.create("https://isolation.invalid/"),CLOCK,(req,stream)->{
                if(stream){
                    PipedInputStream input=new PipedInputStream();
                    connections.add(new PipedOutputStream(input));
                    return new AndroidR1Transport.Reply(200,"text/event-stream",null,-1,input,()->{});
                }
                if(req.uri.getPath().equals("/api/data")&&req.method.equals("GET")&&lag.getAndDecrement()>0){
                    byte[] b=R1Json.bytes(row("revision",7,"data",document()),Journal.MAX_DOC);
                    return new AndroidR1Transport.Reply(200,"application/json",null,b.length,
                        new ByteArrayInputStream(b),()->{});
                }
                return s.backend.exchange(req,false);
            });
            try(AndroidR1Foreground runner=new AndroidR1Foreground(s.auth,wire,receiver(s),n->seen.add(n.revision),CLOCK,30000)){
                runner.networkValidated(true);runner.foreground(scope);
                await(seen,7,2500);
                PipedOutputStream output=connections.poll(2,TimeUnit.SECONDS);
                s.backend.deleteRemotely(A);
                lag.set(1);
                output.write(("id: 8\nevent: ledger.changed\ndata: {\"revision\":8,\"entities\":[\"meals\"],\"origin_device\":null}\n\n").getBytes("UTF-8"));
                output.flush();
                await(seen,8,4000);
                eq("deletion installed after lag retry",find(s.local(),A),null);
            }
        });

        if(failed)throw new AssertionError("realtime gate");
    }
}
