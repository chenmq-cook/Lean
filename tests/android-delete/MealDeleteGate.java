package cn.lean.journal;
import java.io.*;
import java.lang.reflect.Constructor;
import java.net.URI;
import java.nio.file.*;
import java.time.*;
import java.util.*;

/**
 * Isolated meal-deletion gate. Fake cloud implements the real server contract
 * for POST /api/data/meals/delete (base_revision + expected must equal the
 * current cloud row exactly; absent+tombstoned is idempotent 200).
 * No production ledger, no network.
 */
public final class MealDeleteGate {
    static final String OWNER="own_00000000000000000000000000000001";
    static final String DAY="2026-12-18", EPOCH="before-first-restore";
    static final String A="11111111-1111-4111-8111-111111111111"; // 144 kcal, to delete
    static final String B="22222222-2222-4222-8222-222222222222"; // same name+kcal, keep
    static final String L="aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"; // letter id: case tests need a-f
    static final Clock CLOCK=Clock.fixed(Instant.parse("2026-12-18T04:00:00Z"),ZoneOffset.UTC);
    static boolean failed;
    interface Test{void run()throws Exception;}
    static void test(String name,Test f){
        try{f.run();System.out.println("PASS "+name);}
        catch(Throwable e){failed=true;System.out.println("FAIL "+name+": "+e);e.printStackTrace(System.out);}
    }
    static void eq(String label,Object actual,Object expected){
        if(!Objects.equals(actual,expected))throw new AssertionError(label+": got "+actual+", expected "+expected);
    }
    static Map<String,Object> row(Object... p){
        Map<String,Object> m=new LinkedHashMap<>();for(int i=0;i<p.length;i+=2)m.put((String)p[i],p[i+1]);return m;
    }
    static Map<String,Object> meal(String id,long kcal){
        return row("id",id,"name","剑盾面包","date",DAY,"meal","breakfast","kcal",kcal,
                   "carbs",21.7,"fat",1.2,"protein",9L,"servings",1L,"grams",0L,"ts",1766000000000L);
    }
    static Map<String,Object> document(){
        return row("version",3L,
            "meals",new ArrayList<>(Arrays.asList(meal(A,144),meal(B,144))),
            "weights",new ArrayList<>(),"exercises",new ArrayList<>(),
            "customFoods",new ArrayList<>(),"customExercises",new ArrayList<>());
    }
    static boolean hasMeal(Map<String,Object> doc,String id){
        for(Object o:(List<?>)doc.get("meals"))if(id.equals(R1Json.map(o).get("id")))return true;
        return false;
    }
    static boolean marked(Map<String,Object> doc,String id)throws Exception{
        return NativeMealDeletions.marked(doc,id);
    }

    static class Cloud implements AndroidR1Transport.Engine,NativeSessionAuthority.Wire{
        Map<String,Object> cloud=document();int revision=7,deletes,gets;
        boolean offline;
        public NativeSessionAuthority.Session login(String s,char[] p){
            return new NativeSessionAuthority.Session(OWNER,"synthetic-verified",CLOCK.instant().plusSeconds(1800));
        }
        public String me(String token){return OWNER;}
        public AndroidR1Transport.Reply exchange(AndroidR1Transport.Request req,boolean stream)throws IOException{
            if(offline)throw new IOException("synthetic offline");
            String u=req.uri.getPath();int status=200;Map<String,Object> reply;
            try{
                if(u.equals("/api/me"))reply=row("username","fake","owner_id",OWNER,"revision",revision,
                    "capabilities",row("record_mutation_v1",true));
                else if(u.equals("/api/data")&&req.method.equals("GET")){gets++;reply=row("revision",revision,"data",cloud);}
                else if(u.equals("/api/data/meals/delete")&&req.method.equals("POST")){
                    deletes++;
                    Map<String,Object> body=R1Json.object(req.body);
                    String id=(String)body.get("id");
                    List<Object> rows=new ArrayList<>((List<?>)cloud.get("meals"));
                    List<Object> marks=cloud.get("_tombstones") instanceof List?
                        new ArrayList<>((List<?>)cloud.get("_tombstones")):new ArrayList<>();
                    Map<String,Object> hit=null;
                    for(Object o:rows)if(id.equalsIgnoreCase(String.valueOf(R1Json.map(o).get("id"))))hit=R1Json.map(o);
                    boolean mark=false;
                    for(Object o:marks){Map<String,Object> m=R1Json.map(o);
                        if("meals".equals(m.get("entity"))&&id.equalsIgnoreCase(String.valueOf(m.get("id"))))mark=true;}
                    long base=((Number)body.get("base_revision")).longValue();
                    if(hit==null&&mark&&base<=revision)reply=row("ok",true,"revision",revision);
                    else if(base!=revision){status=409;reply=row("error","stale base_revision","revision",revision);}
                    else if(hit==null||mark||!VerifiedBatch.same(hit,body.get("expected"))){
                        status=409;reply=row("error","snapshot_requires_review","revision",revision);
                    }else{
                        rows.remove(hit);marks.add(row("entity","meals","id",id));
                        cloud=new LinkedHashMap<>(cloud);cloud.put("meals",rows);cloud.put("_tombstones",marks);
                        reply=row("ok",true,"revision",++revision);
                    }
                }
                else throw new AssertionError("unexpected route "+req.method+" "+u);
                byte[] b=R1Json.bytes(reply,Journal.MAX_DOC);
                return new AndroidR1Transport.Reply(status,"application/json",null,b.length,
                    new ByteArrayInputStream(b),()->{});
            }catch(IOException e){throw e;}catch(Exception e){throw new IOException(e);}
        }
        /** Another device edits the row: cloud content no longer matches the phone snapshot. */
        void editRemotely(String id,long kcal){
            List<Object> rows=new ArrayList<>();
            for(Object o:(List<?>)cloud.get("meals")){
                Map<String,Object> r=new LinkedHashMap<>(R1Json.map(o));
                if(id.equals(r.get("id")))r.put("kcal",kcal);
                rows.add(r);
            }
            cloud=new LinkedHashMap<>(cloud);cloud.put("meals",rows);revision++;
        }
    }
    static class Vault implements NativeSessionAuthority.Vault{
        NativeSessionAuthority.Session s;
        public NativeSessionAuthority.Session load(String o){return s;}
        public void save(String o,NativeSessionAuthority.Session n){s=n;}
        public void clear(String o){s=null;}
        public boolean blocksRestore(String o){return false;}
        public void persistSignOut(String o){}
        public void clearSignOut(String o){}
    }
    static class State{
        final Cloud backend=new Cloud();final File meta;
        final AndroidR1Transport wire;
        final NativeSessionAuthority auth;
        final AndroidR1Wiring wiring;
        Journal journal;NativeFixtureActions actions;
        State(Path dir)throws Exception{
            Files.createDirectories(dir);
            meta=Files.createDirectory(dir.resolve("meta")).toFile();
            journal=new Journal(dir.resolve("ledger").toFile());
            eq("vacant",journal.initializeVacantCloud(),true);
            journal.installVerifiedFirstSnapshot(R1Json.bytes(document(),Journal.MAX_DOC));
            Journal.put(new File(meta,"lean-rebuilt-owner.v1"),OWNER.getBytes("UTF-8"));
            wire=new AndroidR1Transport(URI.create("https://isolation.invalid/"),CLOCK,backend);
            auth=new NativeSessionAuthority(backend,new Vault(),CLOCK);
            auth.bind(OWNER);auth.login("fake",new char[0]);
            Constructor<AndroidR1Wiring> ctor=AndroidR1Wiring.class.getDeclaredConstructor(AndroidR1Transport.class);
            ctor.setAccessible(true);wiring=ctor.newInstance(wire);
            compose();
        }
        void compose()throws Exception{
            NativeBootstrap b=new NativeBootstrap(auth,wiring,new JournalFirstPullStore(journal,meta));
            actions=new NativeFixtureActions(b,auth,wiring,journal,meta,CLOCK,x->{});
            actions.networkForIsolatedFixture(true);
        }
        void restart()throws Exception{
            journal=new Journal(journal.home);journal.load();compose();
        }
        Map<String,Object> local()throws Exception{return R1Json.object(Journal.read(journal.data));}
        void plantLocal(Map<String,Object> doc)throws Exception{
            byte[] before=Journal.read(journal.data);
            eq("plant",journal.applyVerifiedForeground(before,R1Json.bytes(doc,Journal.MAX_DOC)),true);
        }
        void tapDelete(String id)throws Exception{
            NativeMealDeletions.Choice c=actions.deletes.choose(DAY,id);
            actions.deletes.confirm(c,()->true);
        }
        /** Simulate the foreground receiver installing the authenticated cloud doc. */
        void installCloudLocally()throws Exception{
            byte[] before=Journal.read(journal.data);
            byte[] next=R1Json.bytes(backend.cloud,Journal.MAX_DOC);
            if(!Arrays.equals(before,next))eq("install",journal.applyVerifiedForeground(before,next),true);
        }
    }

    static File intentFile(State s){return new File(s.meta,"lean-explicit-meal-removals-v1.json");}
    static void writeIntents(State s,String epoch,Map<String,Object> rows)throws Exception{
        Journal.put(intentFile(s),R1Json.bytes(
            row("schema",1L,"owner",OWNER,"epoch",epoch,"rows",rows),1024*1024));
    }
    static Path plantSlot(State s,String id)throws Exception{
        Path dir=Files.createDirectories(s.meta.toPath().resolve("lean-quick-meals-v2"));
        Path slot=dir.resolve("0000000000000001-"+id.toLowerCase(Locale.ROOT)+".json");
        Files.write(slot,R1Json.bytes(row("shortcut","meal-v1","id",id,"owner",OWNER,
            "restoreEpoch",EPOCH,"op",UUID.randomUUID().toString(),"phase","committed",
            "attempted",true,"saved",meal(id,999),"old",meal(id,144)),16384));
        return slot;
    }
    /** Rewrite the local ledger with one row's id in another case (install drift). */
    static void recaseLocal(State s,String id)throws Exception{
        byte[] before=Journal.read(s.journal.data);
        Map<String,Object> doc=R1Json.object(before);
        List<Object> rows=new ArrayList<>();
        for(Object o:(List<?>)doc.get("meals")){
            Map<String,Object> r=new LinkedHashMap<>(R1Json.map(o));
            if(id.equalsIgnoreCase(String.valueOf(r.get("id"))))
                r.put("id",String.valueOf(r.get("id")).toUpperCase(Locale.ROOT));
            rows.add(r);
        }
        doc=new LinkedHashMap<>(doc);doc.put("meals",rows);
        eq("recase install",s.journal.applyVerifiedForeground(before,R1Json.bytes(doc,Journal.MAX_DOC)),true);
    }
    /** Swap row A's id for a letter id in both local ledger and cloud. */
    static void replaceIdBoth(State s,String to)throws Exception{
        byte[] before=Journal.read(s.journal.data);
        Map<String,Object> doc=R1Json.object(before);
        List<Object> local=new ArrayList<>(),cloud=new ArrayList<>();
        for(Object o:(List<?>)doc.get("meals")){
            Map<String,Object> r=new LinkedHashMap<>(R1Json.map(o));
            if(A.equals(r.get("id")))r.put("id",to);
            local.add(r);
        }
        for(Object o:(List<?>)s.backend.cloud.get("meals")){
            Map<String,Object> r=new LinkedHashMap<>(R1Json.map(o));
            if(A.equals(r.get("id")))r.put("id",to);
            cloud.add(r);
        }
        doc=new LinkedHashMap<>(doc);doc.put("meals",local);
        eq("replace install",s.journal.applyVerifiedForeground(before,R1Json.bytes(doc,Journal.MAX_DOC)),true);
        s.backend.cloud=new LinkedHashMap<>(s.backend.cloud);s.backend.cloud.put("meals",cloud);
    }

    public static void main(String... args)throws Exception{
        Path root=Paths.get(args[0]);

        test("cloud row edited elsewhere: one delete still deletes by id, no review loop",()->{
            State s=new State(root.resolve("edited"));
            s.backend.editRemotely(A,200); // local snapshot still says 144
            s.tapDelete(A);
            eq("status after tap (hidden pending, never review)",s.actions.deletes.status().get(A),"pending");
            s.actions.syncDeletes(0,()->true);
            eq("cloud row A gone",hasMeal(s.backend.cloud,A),false);
            eq("cloud tombstone A",marked(s.backend.cloud,A),true);
            eq("same-name row B untouched in cloud",hasMeal(s.backend.cloud,B),true);
            eq("status never review",s.actions.deletes.status().get(A),"pending");
            s.installCloudLocally();
            eq("local row A gone after install",hasMeal(s.local(),A),false);
            eq("local row B remains",hasMeal(s.local(),B),true);
            eq("intent retired",s.actions.deletes.status().containsKey(A),false);
        });

        test("offline delete stays pending across restart, auto-pushes when back online",()->{
            State s=new State(root.resolve("offline"));
            s.backend.offline=true;
            s.tapDelete(A);
            eq("pending offline",s.actions.deletes.status().get(A),"pending");
            eq("no delete sent offline",s.backend.deletes,0);
            s.restart();
            eq("pending survives restart",s.actions.deletes.status().get(A),"pending");
            s.backend.offline=false;
            s.actions.syncDeletes(0,()->true); // reconnect lane (resumeKnownDeletes -> syncDeletes)
            eq("cloud row A gone after reconnect",hasMeal(s.backend.cloud,A),false);
            eq("cloud tombstone A",marked(s.backend.cloud,A),true);
            eq("row B remains",hasMeal(s.backend.cloud,B),true);
        });

        test("pre-existing stuck review intent self-heals without another tap",()->{
            State s=new State(root.resolve("stuck"));
            s.backend.editRemotely(A,200);
            // Write the exact intent shape the old build left behind.
            Map<String,Object> item=row("op",UUID.randomUUID().toString(),"state","review","expected",meal(A,144));
            Map<String,Object> doc=row("schema",1L,"owner",OWNER,"epoch",EPOCH,
                "rows",row(A,item));
            Journal.put(new File(s.meta,"lean-explicit-meal-removals-v1.json"),R1Json.bytes(doc,1024*1024));
            eq("status reports pending, not review",s.actions.deletes.status().get(A),"pending");
            s.actions.syncDeletes(0,()->true);
            eq("cloud row A gone",hasMeal(s.backend.cloud,A),false);
            eq("cloud tombstone A",marked(s.backend.cloud,A),true);
        });

        test("unsettled edit slot for the row does not block or resurrect the delete",()->{
            State s=new State(root.resolve("slot"));
            Path dir=Files.createDirectory(s.meta.toPath().resolve("lean-quick-meals-v2"));
            Path slot=dir.resolve("0000000000000001-"+A+".json");
            Files.write(slot,R1Json.bytes(row("shortcut","meal-v1","id",A,"owner",OWNER,
                "restoreEpoch",EPOCH,"op",UUID.randomUUID().toString(),"phase","committed",
                "attempted",true,"saved",meal(A,999),"old",meal(A,144)),16384));
            s.tapDelete(A);
            eq("pending",s.actions.deletes.status().get(A),"pending");
            s.actions.syncDeletes(0,()->true);
            eq("cloud row A gone",hasMeal(s.backend.cloud,A),false);
            eq("cloud tombstone A",marked(s.backend.cloud,A),true);
            eq("stale edit slot removed",Files.exists(slot),false);
            eq("row B remains",hasMeal(s.backend.cloud,B),true);
        });

        test("already deleted on another device: drain is a no-op success, no review",()->{
            State s=new State(root.resolve("gone"));
            s.tapDelete(A);
            // Other device deletes first.
            List<Object> rows=new ArrayList<>((List<?>)s.backend.cloud.get("meals"));
            rows.removeIf(o->A.equals(R1Json.map(o).get("id")));
            s.backend.cloud=new LinkedHashMap<>(s.backend.cloud);
            s.backend.cloud.put("meals",rows);
            s.backend.cloud.put("_tombstones",new ArrayList<>(Arrays.asList(row("entity","meals","id",A))));
            s.backend.revision++;
            s.actions.syncDeletes(0,()->true);
            eq("status pending until local install",s.actions.deletes.status().get(A),"pending");
            s.installCloudLocally();
            eq("intent retired",s.actions.deletes.status().containsKey(A),false);
            eq("row B remains",hasMeal(s.local(),B),true);
        });

        test("never-uploaded meal: one tap hides it at once, cloud never sees it",()->{
            State s=new State(root.resolve("local-only"));
            NativeMealJournal.LocalSave added=s.actions.saveMeal(s.actions.mealEditor(),null,
                row("name","剑盾面包","date",DAY,"meal","breakfast","kcal",144,"grams",0,"servings",1));
            eq("staged locally",added.code,"localPending");
            eq("visible before delete",hasMeal(s.local(),added.id),true);
            s.tapDelete(added.id);
            // Hidden at once via the pending intent (renderer gate proves the
            // list/total side); with an intact evidence chain retire() also
            // removes the physical row, which this unseeded fixture lacks.
            eq("pending intent hides it",s.actions.deletes.status().get(added.id),"pending");
            s.actions.syncDeletes(0,()->true);
            eq("cloud never saw it",hasMeal(s.backend.cloud,added.id),false);
            // 中4: drain observed an authenticated doc with neither row nor
            // tombstone, so the intent is settled: still hidden until the
            // cloud doc installs, then it retires instead of accumulating
            // forever (blocking restore and eventually the 512 cap).
            eq("still hidden until install",s.actions.deletes.status().get(added.id),"pending");
            Map<String,Object> masked=s.actions.deletes.maskConfirmed(
                new AndroidR1Foreground.Binding(OWNER,EPOCH),document(),s.local(),s.backend.cloud);
            eq("mask projects the never-uploaded row out",hasMeal(masked,added.id),false);
            eq("mask keeps A and B",hasMeal(masked,A)&&hasMeal(masked,B),true);
            s.installCloudLocally();
            eq("intent retired after install",s.actions.deletes.status().containsKey(added.id),false);
            eq("no intent blocks restore",s.actions.deletes.holds(null),false);
            eq("same-name rows A and B remain",hasMeal(s.local(),A)&&hasMeal(s.local(),B),true);
        });

        test("高2 poison intent entries heal instead of bricking every delete",()->{
            State s=new State(root.resolve("poison"));
            replaceIdBoth(s,L);
            Map<String,Object> rows=new LinkedHashMap<>();
            // Case-drifted key, expected.id naming another row, bad op/state,
            // an extra field, plus a case-variant duplicate and a junk key:
            // the exact shapes that used to make read() throw forever.
            rows.put(L.toUpperCase(Locale.ROOT),row("op","bad","state","weird",
                "expected",meal(B,144),"extra",1L));
            rows.put(L,row("op",UUID.randomUUID().toString(),"state","observed","expected",meal(L,144)));
            rows.put("not-a-uuid",row("op",UUID.randomUUID().toString(),"state","pending","expected",meal(B,144)));
            rows.put(B,row("op",UUID.randomUUID().toString(),"state","review","expected",meal(B,144)));
            writeIntents(s,EPOCH,rows);
            eq("status heals, both pending",
                s.actions.deletes.status(),row(L,"pending",B,"pending"));
            Map<String,Object> healed=R1Json.object(Journal.read(intentFile(s)));
            Map<String,Object> healedRows=R1Json.map(healed.get("rows"));
            eq("healed keys normalized",healedRows.keySet(),new LinkedHashSet<>(Arrays.asList(L,B)));
            for(Map.Entry<String,Object> e:healedRows.entrySet()){
                Map<String,Object> t=R1Json.map(e.getValue());
                eq("expected.id matches key",R1Json.map(t.get("expected")).get("id"),e.getKey());
                eq("state healed pending",t.get("state"),"pending");
            }
            s.actions.syncDeletes(0,()->true);
            eq("cloud L deleted",hasMeal(s.backend.cloud,L),false);
            eq("cloud B deleted",hasMeal(s.backend.cloud,B),false);
            s.installCloudLocally();
            eq("intents retired",s.actions.deletes.status().isEmpty(),true);
        });

        test("corrupt intent file fails closed, never wiped; stale epoch salvages",()->{
            State s=new State(root.resolve("corrupt"));
            s.tapDelete(A); // pending intent recorded offline-style
            byte[] good=Journal.read(intentFile(s));
            Journal.put(intentFile(s),"{oops".getBytes("UTF-8"));
            boolean threw=false;
            try{s.actions.deletes.status();}catch(Exception expected){threw=true;}
            eq("corrupt status throws instead of unhiding",threw,true);
            eq("corrupt file preserved, not wiped",intentFile(s).exists(),true);
            eq("corrupt bytes untouched",
                new String(Journal.read(intentFile(s)),"UTF-8"),"{oops");
            // Confirming another delete must not overwrite the table either.
            boolean confirmThrew=false;
            try{s.tapDelete(B);}catch(Exception expected){confirmThrew=true;}
            eq("confirm fails closed on corrupt table",confirmThrew,true);
            eq("table still preserved after confirm attempt",
                new String(Journal.read(intentFile(s)),"UTF-8"),"{oops");
            // Restoring the good bytes revives the original intent.
            Journal.put(intentFile(s),good);
            eq("intent A still pending",s.actions.deletes.status().get(A),"pending");
            s.actions.syncDeletes(0,()->true);
            eq("cloud A deleted after salvage",hasMeal(s.backend.cloud,A),false);

            State t=new State(root.resolve("stale-epoch"));
            writeIntents(t,"some-old-epoch",row(A,row("op",UUID.randomUUID().toString(),
                "state","pending","expected",meal(A,144))));
            eq("stale-epoch intent salvaged, row stays hidden",
                t.actions.deletes.status().get(A),"pending");
            t.actions.syncDeletes(0,()->true);
            eq("salvaged intent deletes cloud A",hasMeal(t.backend.cloud,A),false);
            eq("tombstone written",marked(t.backend.cloud,A),true);
        });

        test("meal with photo deletes end to end",()->{
            State s=new State(root.resolve("photo-delete"));
            Map<String,Object> doc=s.local();
            List<Object> rows=new ArrayList<>();
            for(Object o:(List<?>)doc.get("meals")){
                Map<String,Object> r=new LinkedHashMap<>(R1Json.map(o));
                if(A.equals(r.get("id")))r.put("photo","meal-a.jpg");
                rows.add(r);
            }
            doc=new LinkedHashMap<>(doc);doc.put("meals",rows);
            s.plantLocal(doc);
            List<Object> cloudRows=new ArrayList<>();
            for(Object o:(List<?>)s.backend.cloud.get("meals")){
                Map<String,Object> r=new LinkedHashMap<>(R1Json.map(o));
                if(A.equals(r.get("id")))r.put("photo","meal-a.jpg");
                cloudRows.add(r);
            }
            s.backend.cloud=new LinkedHashMap<>(s.backend.cloud);
            s.backend.cloud.put("meals",cloudRows);
            s.tapDelete(A);
            eq("photo row hidden pending",s.actions.deletes.status().get(A),"pending");
            s.actions.syncDeletes(0,()->true);
            eq("cloud photo row deleted",hasMeal(s.backend.cloud,A),false);
            eq("tombstone written",marked(s.backend.cloud,A),true);
        });

        test("zero-kcal manual meal records and pushes",()->{
            State s=new State(root.resolve("zero-kcal"));
            NativeMealJournal.LocalSave added=s.actions.saveMeal(s.actions.mealEditor(),null,
                row("name","无糖可乐","date",DAY,"meal","snack","kcal",0,"grams",0,"servings",1));
            eq("zero-kcal queued",added.code,"localPending");
            eq("local zero-kcal row present",hasMeal(s.local(),added.id),true);
        });

        test("高2 confirm after local id case drift writes a clean intent",()->{
            State s=new State(root.resolve("drift"));
            replaceIdBoth(s,L);
            NativeMealDeletions.Choice c=s.actions.deletes.choose(DAY,L);
            recaseLocal(s,L); // foreground install re-spelled the row id
            s.actions.deletes.confirm(c,()->true);
            eq("pending under normalized key",s.actions.deletes.status().get(L),"pending");
            Map<String,Object> doc=R1Json.object(Journal.read(intentFile(s)));
            Map<String,Object> t=R1Json.map(R1Json.map(doc.get("rows")).get(L));
            eq("expected.id matches key",R1Json.map(t.get("expected")).get("id"),L);
            s.actions.syncDeletes(0,()->true);
            eq("cloud L deleted",hasMeal(s.backend.cloud,L),false);
            eq("row B remains",hasMeal(s.backend.cloud,B),true);
        });

        test("中3 uppercase row id deletes end to end under normalized key",()->{
            State s=new State(root.resolve("uppercase"));
            replaceIdBoth(s,L.toUpperCase(Locale.ROOT));
            s.tapDelete(L.toUpperCase(Locale.ROOT));
            eq("status key normalized",s.actions.deletes.status().keySet(),
                new LinkedHashSet<>(Arrays.asList(L)));
            s.actions.syncDeletes(0,()->true);
            eq("cloud uppercase row gone",hasMeal(s.backend.cloud,L.toUpperCase(Locale.ROOT)),false);
            eq("cloud tombstone",marked(s.backend.cloud,L),true);
            s.installCloudLocally();
            eq("intent retired",s.actions.deletes.status().isEmpty(),true);
            eq("row B remains",hasMeal(s.local(),B),true);
        });

        test("中4 observed intent deletes a row that reappears in the cloud",()->{
            State s=new State(root.resolve("reappears"));
            NativeMealJournal.LocalSave added=s.actions.saveMeal(s.actions.mealEditor(),null,
                row("name","剑盾面包","date",DAY,"meal","breakfast","kcal",144,"grams",0,"servings",1));
            s.tapDelete(added.id);
            s.actions.syncDeletes(0,()->true); // observed absent
            // A stale copy uploads the row after all.
            List<Object> rows=new ArrayList<>((List<?>)s.backend.cloud.get("meals"));
            rows.add(meal(added.id,144));
            s.backend.cloud=new LinkedHashMap<>(s.backend.cloud);
            s.backend.cloud.put("meals",rows);s.backend.revision++;
            s.actions.syncDeletes(0,()->true);
            eq("reappeared row deleted",hasMeal(s.backend.cloud,added.id),false);
            eq("tombstone written",marked(s.backend.cloud,added.id),true);
            s.installCloudLocally();
            eq("intent retired",s.actions.deletes.status().containsKey(added.id),false);
        });

        test("中5 edit slot orphaned by intent retirement is cleaned, never REVIEW",()->{
            // Variant 1: intent already retired, slot planted afterwards.
            State s=new State(root.resolve("orphan-after"));
            s.tapDelete(A);
            s.actions.syncDeletes(0,()->true);
            s.installCloudLocally();
            eq("intent retired",s.actions.deletes.status().isEmpty(),true);
            Path slot=plantSlot(s,A);
            eq("quick status has no review orphan",s.actions.quick.status().containsKey(A),false);
            eq("orphan slot removed",Files.exists(slot),false);
            eq("outbox not pending (restore unblocked)",s.actions.quick.pending(),false);

            // Variant 2: other device deletes; status() retires the intent
            // and must take the slot with it.
            State t=new State(root.resolve("orphan-status"));
            t.tapDelete(A);
            Path slot2=plantSlot(t,A);
            List<Object> rows=new ArrayList<>((List<?>)t.backend.cloud.get("meals"));
            rows.removeIf(o->A.equals(R1Json.map(o).get("id")));
            t.backend.cloud=new LinkedHashMap<>(t.backend.cloud);
            t.backend.cloud.put("meals",rows);
            t.backend.cloud.put("_tombstones",new ArrayList<>(Arrays.asList(row("entity","meals","id",A))));
            t.backend.revision++;
            t.installCloudLocally();
            eq("intent retired by status",t.actions.deletes.status().isEmpty(),true);
            eq("slot removed with intent",Files.exists(slot2),false);
            eq("outbox not pending",t.actions.quick.pending(),false);
        });

        if(failed)System.exit(1);
        System.out.println("ALL PASS");
    }
}
