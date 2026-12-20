package cn.lean.journal;
import java.io.*;
import java.lang.reflect.Constructor;
import java.net.URI;
import java.nio.file.*;
import java.time.*;
import java.util.*;

/**
 * Isolated catalog-add / stranded-row gate. Fake cloud implements the real
 * record-mutation contract (base_revision + expected CAS, tombstone wins,
 * op_id idempotency). No production ledger, no network, no snapshot PUT.
 */
public final class CatalogAddGate {
    static final String OWNER="own_00000000000000000000000000000001";
    static final String DAY="2026-12-18", EPOCH="before-first-restore";
    static final String A="11111111-1111-4111-8111-111111111111"; // 剑盾面包 144 in cloud+head
    static final String B="22222222-2222-4222-8222-222222222222"; // 牛肉面 700 in cloud+head
    static final String CF="33333333-3333-4333-8333-333333333333"; // custom food template
    static final String S="44444444-4444-4444-8444-444444444444"; // stranded local row
    static final String T="55555555-5555-4555-8555-555555555555"; // tombstoned local row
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
    static void ok(String label,boolean value){
        if(!value)throw new AssertionError(label);
    }
    static Map<String,Object> row(Object... p){
        Map<String,Object> m=new LinkedHashMap<>();for(int i=0;i<p.length;i+=2)m.put((String)p[i],p[i+1]);return m;
    }
    static Map<String,Object> meal(String id,String name,long kcal,String slot){
        return row("id",id,"name",name,"date",DAY,"meal",slot,"kcal",kcal,
                   "carbs",21.7,"fat",1.2,"protein",9L,"servings",1L,"grams",0L,"ts",1766000000000L);
    }
    static Map<String,Object> document(){
        return row("version",3L,
            "meals",new ArrayList<>(Arrays.asList(meal(A,"剑盾面包",144,"breakfast"),meal(B,"牛肉面",700,"lunch"))),
            "weights",new ArrayList<>(),"exercises",new ArrayList<>(),
            "customFoods",new ArrayList<>(Arrays.asList(
                row("id",CF,"n","自制鸡胸","k",200L,"c",0L,"f",4L,"p",40L,"g",150L,"uses",3L))),
            "customExercises",new ArrayList<>());
    }
    static List<Map<String,Object>> catalogue(){
        return Arrays.asList(
            row("n","米饭","k",116L,"c",25L,"f",0.4,"p",3L,"g",150L,"u","份"),
            row("n","剑盾面包","k",144L,"c",21.7,"f",1.2,"p",9L,"per",true,"u","个","g",80L),
            row("n","无糖可乐","k",0L,"c",0L,"f",0L,"p",0L,"per",true,"u","罐","g",330L));
    }
    static Map<String,Object> find(Map<String,Object> doc,String id){
        for(Object o:(List<?>)doc.get("meals")){
            Map<String,Object> r=R1Json.map(o);
            if(id.equals(r.get("id")))return r;
        }
        return null;
    }
    static int mealCount(Map<String,Object> doc){return ((List<?>)doc.get("meals")).size();}
    static double num(Map<String,Object> r,String k){return ((Number)r.get(k)).doubleValue();}

    static class Cloud implements AndroidR1Transport.Engine,NativeSessionAuthority.Wire{
        volatile Map<String,Object> cloud=document();volatile int revision=7,mutates,gets,patches; boolean loseAck;
        boolean offline; String account=OWNER;
        final Set<String> seenOps=new HashSet<>();
        public NativeSessionAuthority.Session login(String s,char[] p){
            return new NativeSessionAuthority.Session(account,"synthetic-verified",CLOCK.instant().plusSeconds(1800));
        }
        public String me(String token){return account;}
        public AndroidR1Transport.Reply exchange(AndroidR1Transport.Request req,boolean stream)throws IOException{
            if(offline)throw new IOException("synthetic offline");
            String u=req.uri.getPath();int status=200;Map<String,Object> reply;
            try{
                if(u.equals("/api/me"))reply=row("username","fake","owner_id",account,"revision",revision,
                    "capabilities",row("record_mutation_v1",true));
                else if(u.equals("/api/data")&&req.method.equals("GET")){gets++;reply=row("revision",revision,"data",cloud);}
                else if(u.equals("/api/data/settings")&&req.method.equals("PATCH")){
                    patches++;
                    Map<String,Object> body=R1Json.object(req.body);
                    eq("settings CAS",body.get("base_revision"),(long)revision);
                    cloud=new LinkedHashMap<>(cloud);
                    Map<String,Object> profile=cloud.get("profile") instanceof Map?new LinkedHashMap<>(R1Json.map(cloud.get("profile"))):new LinkedHashMap<>();
                    if(body.containsKey("profile"))profile.putAll(R1Json.map(body.get("profile")));
                    if(body.containsKey("reset_profile"))for(Object key:(List<?>)body.get("reset_profile"))profile.put((String)key,null);
                    cloud.put("profile",profile);
                    if(body.containsKey("goal_today")){
                        Map<String,Object> point=R1Json.map(body.get("goal_today"));
                        Map<String,Object> history=cloud.get("goalHistory") instanceof Map?new LinkedHashMap<>(R1Json.map(cloud.get("goalHistory"))):new LinkedHashMap<>();
                        history.put((String)point.get("date"),point.get("value"));cloud.put("goalHistory",history);
                    }
                    reply=row("ok",true,"revision",++revision,"changed",true);
                    if(loseAck)throw new IOException("synthetic lost ACK");
                }
                else if(u.equals("/api/data/records/mutate")&&req.method.equals("POST")){
                    mutates++;
                    Map<String,Object> body=R1Json.object(req.body);
                    String id=(String)body.get("id"),op=(String)body.get("op_id");
                    String entity=(String)body.get("entity");
                    long base=((Number)body.get("base_revision")).longValue();
                    List<Object> rows=new ArrayList<>((List<?>)cloud.get(entity));
                    Map<String,Object> hit=null;
                    for(Object o:rows)if(id.equalsIgnoreCase(String.valueOf(R1Json.map(o).get("id"))))hit=R1Json.map(o);
                    boolean mark=NativeExerciseOutbox.marked(cloud,entity,id);
                    Map<String,Object> expected=body.get("expected") instanceof Map?R1Json.map(body.get("expected")):null;
                    Map<String,Object> next=body.get("row") instanceof Map?R1Json.map(body.get("row")):null;
                    if(seenOps.contains(op)){
                        reply=row("ok",true,"op_id",op,"entity",entity,"id",id,"revision",revision,"changed",false);
                    }else if(base!=revision||mark&&next!=null||expected==null&&hit!=null&&!VerifiedBatch.same(hit,next)||
                             expected!=null&&(hit==null||!VerifiedBatch.same(hit,expected))){
                        status=409;
                        reply=row("error",mark?"record_deleted":"record_conflict","op_id",op,
                                  "entity",entity,"id",id,"revision",revision);
                    }else if(next!=null&&VerifiedBatch.same(hit,next)){
                        seenOps.add(op);
                        reply=row("ok",true,"op_id",op,"entity",entity,"id",id,"revision",revision,"changed",false);
                    }else{
                        seenOps.add(op);
                        if(hit!=null)rows.remove(hit);
                        if(next!=null)rows.add(next);
                        cloud=new LinkedHashMap<>(cloud);cloud.put(entity,rows);
                        if(next==null){
                            List<Object> marks=cloud.get("_tombstones") instanceof List?
                                new ArrayList<>((List<?>)cloud.get("_tombstones")):new ArrayList<>();
                            marks.add(row("entity",entity,"id",id));cloud.put("_tombstones",marks);
                        }
                        reply=row("ok",true,"op_id",op,"entity",entity,"id",id,"revision",++revision,"changed",true);
                    }
                }
                else throw new AssertionError("unexpected route "+req.method+" "+u);
                byte[] b=R1Json.bytes(reply,Journal.MAX_DOC);
                return new AndroidR1Transport.Reply(status,"application/json",null,b.length,
                    new ByteArrayInputStream(b),()->{});
            }catch(IOException e){throw e;}catch(Exception e){throw new IOException(e);}
        }
        void deleteRemotely(String id){
            List<Object> rows=new ArrayList<>((List<?>)cloud.get("meals"));
            rows.removeIf(o->id.equals(R1Json.map(o).get("id")));
            List<Object> marks=cloud.get("_tombstones") instanceof List?
                new ArrayList<>((List<?>)cloud.get("_tombstones")):new ArrayList<>();
            marks.add(row("entity","meals","id",id));
            cloud=new LinkedHashMap<>(cloud);cloud.put("meals",rows);cloud.put("_tombstones",marks);
            revision++;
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
    static Object canonical(Object x){
        if(x instanceof Map){
            Map<String,Object> out=new TreeMap<>();
            for(Map.Entry<String,Object> e:R1Json.map(x).entrySet())out.put(e.getKey(),canonical(e.getValue()));
            return out;
        }
        if(x instanceof List){
            List<Object> out=new ArrayList<>();
            for(Object item:(List<?>)x)out.add(canonical(item));
            return out;
        }
        return x;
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
            seedHead(document(),7);
            compose();
        }
        void seedHead(Map<String,Object> raw,long revision)throws Exception{
            Path dir=Files.createDirectories(meta.toPath().resolve("lean-foreground-anchor-v1"));
            Map<String,Object> doc=new TreeMap<>();
            doc.put("schema",1L);doc.put("owner",OWNER);doc.put("restoreEpoch",EPOCH);
            doc.put("revision",revision);
            doc.put("localSha256","0000000000000000000000000000000000000000000000000000000000000000");
            doc.put("raw",canonical(raw));
            doc.put("cloudSha256",ConfirmedForegroundBase.digest(R1Json.bytes(doc.get("raw"),Journal.MAX_DOC)));
            Journal.put(dir.resolve(SessionSignOutFence.ownerDigest(OWNER)+".json").toFile(),
                R1Json.bytes(doc,Journal.MAX_DOC));
        }
        void compose()throws Exception{
            NativeBootstrap b=new NativeBootstrap(auth,wiring,new JournalFirstPullStore(journal,meta));
            Set<String> names=new HashSet<>(Arrays.asList("米饭","剑盾面包"));
            actions=new NativeFixtureActions(b,auth,wiring,journal,meta,CLOCK,x->{},names,catalogue());
            actions.networkForIsolatedFixture(true);
        }
        void restart()throws Exception{
            journal=new Journal(journal.home);journal.load();compose();
        }
        Map<String,Object> local()throws Exception{return R1Json.object(Journal.read(journal.data));}
        /** Simulate a generic renderer save that only landed locally. */
        void plantLocal(Map<String,Object> doc)throws Exception{
            byte[] before=Journal.read(journal.data);
            eq("plant",journal.applyVerifiedForeground(before,R1Json.bytes(doc,Journal.MAX_DOC)),true);
        }
        NativeMealJournal.LocalSave catalog(String locator)throws Exception{
            return actions.addCatalogMeal(locator,()->true);
        }
        String builtin(int index,String name,double qty,String slot){
            return "{\"op\":\"catalogAdd\",\"day\":\""+DAY+"\",\"meal\":\""+slot+"\",\"qty\":"+qty+
                ",\"food\":{\"kind\":\"builtin\",\"index\":"+index+",\"name\":\""+name+"\"}}";
        }
    }

    public static void main(String... args)throws Exception{
        Path root=Paths.get(args[0]);

        test("search add weighed builtin queues and pushes immediately",()->{
            State s=new State(root.resolve("add"));
            NativeMealJournal.LocalSave added=s.catalog(s.builtin(0,"米饭",200,"lunch"));
            eq("queued",added.code,"localPending");
            ok("ticket pending before push",s.actions.quick.pending());
            eq("push",s.actions.syncExactRecord("meals",added.id,()->true),
               NativeRecordGate.Outcome.APPLIED_CLOUD);
            Map<String,Object> cloudRow=find(s.backend.cloud,added.id);
            ok("cloud row exists",cloudRow!=null);
            eq("kcal 116*2",num(cloudRow,"kcal"),232.0);
            eq("grams",num(cloudRow,"grams"),200.0);
            eq("servings",num(cloudRow,"servings"),0.0);
            eq("ticket settled",s.actions.quick.pending(),false);
            eq("local row present",find(s.local(),added.id)!=null,true);
        });

        test("merge same-name into cloud row updates it, no duplicate row",()->{
            State s=new State(root.resolve("merge-cloud"));
            NativeMealJournal.LocalSave added=s.catalog(s.builtin(1,"剑盾面包",1,"breakfast"));
            eq("queued merge",added.code,"localPending");
            eq("merged into A",added.id,A);
            eq("push",s.actions.syncExactRecord("meals",added.id,()->true),
               NativeRecordGate.Outcome.APPLIED_CLOUD);
            eq("cloud meals still 2",mealCount(s.backend.cloud),2);
            eq("cloud A kcal doubled",num(find(s.backend.cloud,A),"kcal"),288.0);
            eq("cloud A servings",num(find(s.backend.cloud,A),"servings"),2.0);
            eq("local meals still 2",mealCount(s.local()),2);
        });

        test("favorite custom add pushes and never rewrites the template",()->{
            State s=new State(root.resolve("fav-custom"));
            String locator="{\"op\":\"catalogAdd\",\"day\":\""+DAY+"\",\"meal\":\"dinner\",\"qty\":2,"+
                "\"food\":{\"kind\":\"custom\",\"id\":\""+CF+"\"}}";
            NativeMealJournal.LocalSave added=s.catalog(locator);
            eq("queued",added.code,"localPending");
            eq("push",s.actions.syncExactRecord("meals",added.id,()->true),
               NativeRecordGate.Outcome.APPLIED_CLOUD);
            Map<String,Object> cloudRow=find(s.backend.cloud,added.id);
            eq("kcal 200*2",num(cloudRow,"kcal"),400.0);
            eq("grams 150*2",num(cloudRow,"grams"),300.0);
            Map<String,Object> template=R1Json.map(((List<?>)s.local().get("customFoods")).get(0));
            eq("template k unchanged",num(template,"k"),200.0);
            eq("template uses unchanged",num(template,"uses"),3.0);
        });

        test("offline catalog add stays queued across restart, drains when back",()->{
            State s=new State(root.resolve("offline"));
            s.backend.offline=true;
            NativeMealJournal.LocalSave added=s.catalog(s.builtin(0,"米饭",150,"dinner"));
            eq("queued offline",added.code,"localPending");
            eq("push offline",s.actions.syncExactRecord("meals",added.id,()->true),
               NativeRecordGate.Outcome.OFFLINE);
            ok("still pending",s.actions.quick.pending());
            s.restart();
            ok("pending survives restart",s.actions.quick.pending());
            s.backend.offline=false;
            eq("drain",s.actions.syncShortcuts(()->true),NativeRecordGate.Outcome.APPLIED_CLOUD);
            ok("cloud row landed",find(s.backend.cloud,added.id)!=null);
            eq("ticket settled",s.actions.quick.pending(),false);
        });

        test("stranded local row is adopted by sweep and pushed; tombstone/delete-held skipped",()->{
            State s=new State(root.resolve("stranded"));
            Map<String,Object> doc=s.local();
            List<Object> rows=new ArrayList<>((List<?>)doc.get("meals"));
            rows.add(meal(S,"剑盾面包",144,"dinner"));       // stranded add
            rows.add(meal(T,"牛肉面",700,"dinner"));          // tombstoned locally
            doc=new LinkedHashMap<>(doc);doc.put("meals",rows);
            doc.put("_tombstones",new ArrayList<>(Arrays.asList(row("entity","meals","id",T))));
            s.plantLocal(doc);
            eq("adopted exactly one",s.actions.adoptStrandedMeals(()->true),1);
            eq("second sweep adopts none",s.actions.adoptStrandedMeals(()->true),0);
            eq("drain",s.actions.syncShortcuts(()->true),NativeRecordGate.Outcome.APPLIED_CLOUD);
            ok("stranded row in cloud",find(s.backend.cloud,S)!=null);
            eq("tombstoned row never uploaded",find(s.backend.cloud,T),null);
            eq("ticket settled",s.actions.quick.pending(),false);
        });

        test("merge into stranded row adopts merged row as new to cloud",()->{
            State s=new State(root.resolve("merge-stranded"));
            Map<String,Object> doc=s.local();
            List<Object> rows=new ArrayList<>((List<?>)doc.get("meals"));
            rows.add(meal(S,"剑盾面包",144,"dinner"));
            doc=new LinkedHashMap<>(doc);doc.put("meals",rows);
            s.plantLocal(doc);
            NativeMealJournal.LocalSave added=s.catalog(s.builtin(1,"剑盾面包",1,"dinner"));
            eq("queued",added.code,"localPending");
            eq("merged into stranded S",added.id,S);
            eq("push",s.actions.syncExactRecord("meals",added.id,()->true),
               NativeRecordGate.Outcome.APPLIED_CLOUD);
            eq("cloud S kcal doubled",num(find(s.backend.cloud,S),"kcal"),288.0);
            eq("cloud meals 3",mealCount(s.backend.cloud),3);
        });

        test("stranded edit diffing head adopts with head old image and lands",()->{
            State s=new State(root.resolve("stranded-edit"));
            Map<String,Object> doc=s.local();
            List<Object> rows=new ArrayList<>();
            for(Object o:(List<?>)doc.get("meals")){
                Map<String,Object> r=new LinkedHashMap<>(R1Json.map(o));
                if(A.equals(r.get("id")))r.put("kcal",200L);
                rows.add(r);
            }
            doc=new LinkedHashMap<>(doc);doc.put("meals",rows);
            s.plantLocal(doc);
            eq("adopted",s.actions.adoptStrandedMeals(()->true),1);
            eq("drain",s.actions.syncShortcuts(()->true),NativeRecordGate.Outcome.APPLIED_CLOUD);
            eq("cloud A edited",num(find(s.backend.cloud,A),"kcal"),200.0);
        });

        test("cloud tombstone wins over stranded edit: settles, no review, no resurrect",()->{
            State s=new State(root.resolve("tombstone-wins"));
            Map<String,Object> doc=s.local();
            List<Object> rows=new ArrayList<>();
            for(Object o:(List<?>)doc.get("meals")){
                Map<String,Object> r=new LinkedHashMap<>(R1Json.map(o));
                if(A.equals(r.get("id")))r.put("kcal",200L);
                rows.add(r);
            }
            doc=new LinkedHashMap<>(doc);doc.put("meals",rows);
            s.plantLocal(doc);
            s.backend.deleteRemotely(A); // cloud rev 8, head still rev 7 with A
            eq("adopted",s.actions.adoptStrandedMeals(()->true),1);
            eq("drain settles",s.actions.syncShortcuts(()->true),
               NativeRecordGate.Outcome.ALREADY_VISIBLE);
            eq("cloud A stays deleted",find(s.backend.cloud,A),null);
            eq("ticket settled, no review park",s.actions.quick.pending(),false);
            eq("no review status",s.actions.quick.status().containsValue("review"),false);
        });

        test("merge while a ticket is pending chains instead of review",()->{
            State s=new State(root.resolve("merge-pending"));
            s.backend.offline=true;
            NativeMealJournal.LocalSave first=s.catalog(s.builtin(1,"剑盾面包",1,"dinner"));
            eq("first queued",first.code,"localPending");
            NativeMealJournal.LocalSave second=s.catalog(s.builtin(1,"剑盾面包",1,"dinner"));
            eq("second queued by chaining",second.code,"localPending");
            eq("same row",second.id,first.id);
            s.backend.offline=false;
            eq("drain",s.actions.syncShortcuts(()->true),NativeRecordGate.Outcome.APPLIED_CLOUD);
            eq("one cloud row doubled",num(find(s.backend.cloud,first.id),"kcal"),288.0);
            eq("cloud meals 3",mealCount(s.backend.cloud),3);
            eq("ticket settled",s.actions.quick.pending(),false);
        });

        test("forged locators are rejected and save nothing",()->{
            State s=new State(root.resolve("forged"));
            String[] bad={
                s.builtin(0,"剑盾面包",100,"lunch"),              // index/name mismatch
                s.builtin(99,"米饭",100,"lunch"),                 // index out of range
                s.builtin(0,"米饭",100000,"lunch"),               // kcal over cap
                "{\"op\":\"catalogAdd\",\"day\":\""+DAY+"\",\"meal\":\"lunch\",\"qty\":1,"+
                    "\"food\":{\"kind\":\"custom\",\"id\":\""+S+"\"}}", // unknown custom id
                "{\"op\":\"catalogAdd\",\"day\":\""+DAY+"\",\"meal\":\"brunch\",\"qty\":1,"+
                    "\"food\":{\"kind\":\"builtin\",\"index\":0,\"name\":\"米饭\"}}",
            };
            for(String locator:bad){
                boolean rejected=false;
                try{s.catalog(locator);}catch(Exception expected){rejected=true;}
                ok("rejected: "+locator,rejected);
            }
            eq("local meals unchanged",mealCount(s.local()),2);
            eq("nothing queued",s.actions.quick.pending(),false);
            eq("cloud unchanged",mealCount(s.backend.cloud),2);
        });

        test("duplicate and non-UUID stranded rows are never adopted",()->{
            State s=new State(root.resolve("dupes"));
            Map<String,Object> doc=s.local();
            List<Object> rows=new ArrayList<>((List<?>)doc.get("meals"));
            rows.add(meal(S,"剑盾面包",144,"dinner"));
            rows.add(meal(S,"剑盾面包",144,"dinner"));
            Map<String,Object> legacy=meal(S,"牛肉面",700,"dinner");legacy.put("id","id-legacy1");
            rows.add(legacy);
            doc=new LinkedHashMap<>(doc);doc.put("meals",rows);
            s.plantLocal(doc);
            eq("adopted none",s.actions.adoptStrandedMeals(()->true),0);
            eq("nothing queued",s.actions.quick.pending(),false);
        });

        test("zero-kcal catalogue drink records as its own row and pushes",()->{
            State s=new State(root.resolve("zero-kcal"));
            NativeMealJournal.LocalSave added=s.catalog(s.builtin(2,"无糖可乐",1,"snack"));
            eq("queued",added.code,"localPending");
            eq("drain",s.actions.syncShortcuts(()->true),NativeRecordGate.Outcome.APPLIED_CLOUD);
            Map<String,Object> cloudRow=find(s.backend.cloud,added.id);
            ok("cloud row present",cloudRow!=null);
            eq("cloud kcal zero",num(cloudRow,"kcal"),0.0);
            eq("ticket settled",s.actions.quick.pending(),false);
        });

        test("head tombstone: stranded row is not adopted, no REVIEW park",()->{
            State s=new State(root.resolve("head-tombstone-adopt"));
            s.backend.deleteRemotely(A); // cloud rev 8 with tombstone
            Map<String,Object> head=document();
            List<Object> rows=new ArrayList<>((List<?>)head.get("meals"));
            rows.removeIf(o->A.equals(R1Json.map(o).get("id")));
            head.put("meals",rows);
            head.put("_tombstones",new ArrayList<>(Arrays.asList(row("entity","meals","id",A))));
            s.seedHead(head,8); s.compose();
            eq("adopted none",s.actions.adoptStrandedMeals(()->true),0);
            eq("nothing queued",s.actions.quick.pending(),false);
            eq("cloud A stays deleted",find(s.backend.cloud,A),null);
        });

        test("head tombstone: catalog merge records a fresh row, no park",()->{
            State s=new State(root.resolve("head-tombstone-catalog"));
            s.backend.deleteRemotely(A);
            Map<String,Object> head=document();
            List<Object> rows=new ArrayList<>((List<?>)head.get("meals"));
            rows.removeIf(o->A.equals(R1Json.map(o).get("id")));
            head.put("meals",rows);
            head.put("_tombstones",new ArrayList<>(Arrays.asList(row("entity","meals","id",A))));
            s.seedHead(head,8); s.compose();
            NativeMealJournal.LocalSave added=s.catalog(s.builtin(1,"剑盾面包",1,"breakfast"));
            eq("queued as fresh row",added.code,"localPending");
            ok("fresh id, not the tombstoned one",!A.equals(added.id));
            eq("drain",s.actions.syncShortcuts(()->true),NativeRecordGate.Outcome.APPLIED_CLOUD);
            ok("cloud fresh row present",find(s.backend.cloud,added.id)!=null);
            eq("cloud A stays deleted",find(s.backend.cloud,A),null);
            eq("ticket settled, no review park",s.actions.quick.pending(),false);
        });

        if(failed)System.exit(1);
        System.out.println("ALL PASS");
    }
}
