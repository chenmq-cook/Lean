package cn.lean.journal;
import java.util.*;

/**
 * Targeted matrix for ScopedRecordReceive.project (authenticated cloud
 * receive): tombstone vs locally-edited / photo / old==null rows, same-name
 * different-id, cloud-missing without tombstone, cross add/edit/delete.
 * Pure in-memory docs; no network, no production ledger.
 */
public final class MatrixGate {
    static final String DAY="2026-12-18";
    static final String A="11111111-1111-4111-8111-111111111111";
    static final String B="22222222-2222-4222-8222-222222222222"; // same name+kcal as A
    static final String C="33333333-3333-4333-8333-333333333333";
    static final String D="44444444-4444-4444-8444-444444444444";
    static final String E="55555555-5555-4555-8555-555555555555";
    static boolean failed;
    interface Test{void run()throws Exception;}
    static void test(String name,Test f){
        try{f.run();System.out.println("PASS "+name);}
        catch(Throwable e){failed=true;System.out.println("FAIL "+name+": "+e);}
    }
    static void eq(String label,Object actual,Object expected){
        if(!Objects.equals(actual,expected))throw new AssertionError(label+": got "+actual+", expected "+expected);
    }
    static Map<String,Object> row(Object... p){
        Map<String,Object> m=new LinkedHashMap<>();for(int i=0;i<p.length;i+=2)m.put((String)p[i],p[i+1]);return m;
    }
    static Map<String,Object> meal(String id,long kcal){return meal(id,kcal,"剑盾面包");}
    static Map<String,Object> meal(String id,long kcal,String name){
        return row("id",id,"name",name,"date",DAY,"meal","breakfast","kcal",kcal,
                   "carbs",21.7,"fat",1.2,"protein",9L,"servings",1L,"grams",0L,"ts",1766000000000L);
    }
    @SafeVarargs static Map<String,Object> doc(Map<String,Object>... meals){
        return doc(new ArrayList<>(Arrays.asList(meals)),new ArrayList<>(),new ArrayList<>(),new ArrayList<>(),null);
    }
    static Map<String,Object> doc(List<Object> meals,List<Object> exercises,List<Object> weights,
                                  List<Object> foods,List<Object> marks){
        Map<String,Object> d=row("version",3L,"meals",meals,"exercises",exercises,
            "weights",weights,"customFoods",foods);
        if(marks!=null)d.put("_tombstones",marks);
        return d;
    }
    static List<Object> list(Object... rows){return new ArrayList<>(Arrays.asList(rows));}
    static List<Object> marks(String table,String id){return list(row("entity",table,"id",id));}
    static boolean has(Map<String,Object> doc,String table,String id){
        for(Object o:(List<?>)doc.get(table))if(id.equals(R1Json.map(o).get("id")))return true;
        return false;
    }
    static Map<String,Object> get(Map<String,Object> doc,String table,String id){
        for(Object o:(List<?>)doc.get(table))if(id.equals(R1Json.map(o).get("id")))return R1Json.map(o);
        return null;
    }
    static ScopedRecordReceive.Plan project(Map<String,Object> base,Map<String,Object> local,
                                            Map<String,Object> fresh)throws Exception{
        return ScopedRecordReceive.project(base,local,fresh,(t,id)->false);
    }

    public static void main(String... args)throws Exception{
        test("R1 cloud removes an unchanged setting and history day during a mixed update",()->{
            Map<String,Object> base=doc(meal(A,100)),local=doc(meal(A,100)),remote=doc(meal(A,120));
            for(Map<String,Object> d:Arrays.asList(base,local)){
                d.put("profile",row("targetWeight",62L,"age",30L,"localExtension","keep"));
                d.put("goalHistory",row("2025-10-01",row("baseline",1800L,"deficit",500L,"exerciseCredit",1L,"kcalFuzz",100L,"kcalLow",70L)));
            }
            R1Json.map(local.get("profile")).put("age",32L);
            remote.put("opaque","unknown");
            ScopedRecordReceive.Plan p=project(base,local,remote);
            eq("removed resettable",p.document.get("profile"),row("age",32L,"localExtension","keep"));
            eq("removed day",p.document.containsKey("goalHistory"),false);
            eq("business divergence",p.overlaps,1);
            eq("meal",get(p.document,"meals",A).get("kcal"),120L);
        });
        test("R1 local nutrition edit and cloud uses-only drift do not overlap",()->{
            Map<String,Object> base=doc(),local=doc(),cloud=doc();
            base.put("customFoods",list(row("id",A,"n","米","k",30L,"uses",2L)));
            local.put("customFoods",list(row("id",A,"n","米","k",35L,"uses",7L)));
            cloud.put("customFoods",list(row("id",A,"n","米","k",30L,"uses",8L)));
            ScopedRecordReceive.Plan p=project(base,local,cloud);
            eq("no false conflict",p.overlaps,0);
            eq("local unchanged",p.document.get("customFoods"),local.get("customFoods"));
        });
        test("R1 device extension permits an update while an unmarked loss is held",()->{
            Map<String,Object> local=doc(meal(A,144),meal(B,100));
            for(String id:Arrays.asList(A,B))get(local,"meals",id).put("localTag","personal");
            ScopedRecordReceive.Plan p=project(doc(meal(A,144),meal(B,100)),local,doc(meal(A,150)));
            eq("overlaps",p.overlaps,1);
            eq("new kcal",get(p.document,"meals",A).get("kcal"),150L);
            eq("local tag",get(p.document,"meals",A).get("localTag"),"personal");
            eq("missing retained",has(p.document,"meals",B),true);
        });
        test("tombstone deletes locally-edited row directly, same-name row stays",()->{
            ScopedRecordReceive.Plan p=project(doc(meal(A,144),meal(B,144)),
                doc(meal(A,200),meal(B,144)),
                doc(list(meal(B,144)),list(),list(),list(),marks("meals",A)));
            eq("plan present",p!=null,true);
            eq("overlaps",p.overlaps,0);
            eq("A gone",has(p.document,"meals",A),false);
            eq("B stays",has(p.document,"meals",B),true);
            eq("mark carried locally",NativeMealDeletions.marked(p.document,A),true);
        });

        test("tombstone deletes photo row locally edited",()->{
            Map<String,Object> photo=meal(A,200);photo.put("photo","meal-a.jpg");
            ScopedRecordReceive.Plan p=project(doc(meal(A,144),meal(B,144)),
                doc(photo,meal(B,144)),
                doc(list(meal(B,144)),list(),list(),list(),marks("meals",A)));
            eq("overlaps",p.overlaps,0);
            eq("photo A gone",has(p.document,"meals",A),false);
            eq("B stays",has(p.document,"meals",B),true);
        });

        test("tombstone old==null: local-only row under a cloud tombstone is deleted",()->{
            ScopedRecordReceive.Plan p=project(doc(meal(B,144)),
                doc(meal(A,144),meal(B,144)),
                doc(list(meal(B,144)),list(),list(),list(),marks("meals",A)));
            eq("overlaps",p.overlaps,0);
            eq("A gone",has(p.document,"meals",A),false);
            eq("B stays",has(p.document,"meals",B),true);
        });

        test("tombstone for row absent locally: mark adopted, no overlap",()->{
            ScopedRecordReceive.Plan p=project(doc(meal(A,144),meal(B,144)),
                doc(meal(B,144)),
                doc(list(meal(B,144)),list(),list(),list(),marks("meals",A)));
            eq("overlaps",p.overlaps,0);
            eq("mark carried",NativeMealDeletions.marked(p.document,A),true);
            eq("B stays",has(p.document,"meals",B),true);
        });

        test("tombstone but fresh still carries the row: fail closed (null plan)",()->{
            ScopedRecordReceive.Plan p=project(doc(meal(A,144)),
                doc(meal(A,144)),
                doc(list(meal(A,144)),list(),list(),list(),marks("meals",A)));
            eq("plan null",p==null,true);
        });

        test("cloud missing row, no tombstone: retain unchanged row",()->{
            ScopedRecordReceive.Plan p=project(doc(meal(A,144),meal(B,144)),
                doc(meal(A,144),meal(B,144)),doc(meal(B,144)));
            eq("overlaps",p.overlaps,1);
            eq("A retained",has(p.document,"meals",A),true);
            eq("B stays",has(p.document,"meals",B),true);
        });

        test("cloud missing row, no tombstone, local edited: overlap, edited row kept",()->{
            ScopedRecordReceive.Plan p=project(doc(meal(A,144),meal(B,144)),
                doc(meal(A,200),meal(B,144)),doc(meal(B,144)));
            eq("overlaps",p.overlaps,1);
            eq("A kept at local edit",get(p.document,"meals",A).get("kcal"),200L);
        });

        test("old==null cloud add adopted; same-name local row untouched",()->{
            ScopedRecordReceive.Plan p=project(doc(meal(B,144)),
                doc(meal(B,144)),doc(meal(B,144),meal(A,144)));
            eq("overlaps",p.overlaps,0);
            eq("A adopted",has(p.document,"meals",A),true);
            eq("B stays",has(p.document,"meals",B),true);
        });

        test("old==null same id both sides, different content: overlap, local kept",()->{
            ScopedRecordReceive.Plan p=project(doc(),
                doc(meal(A,200)),doc(meal(A,300)));
            eq("overlaps",p.overlaps,1);
            eq("local content kept",get(p.document,"meals",A).get("kcal"),200L);
        });

        test("old==null same id both sides, same content: no-op",()->{
            ScopedRecordReceive.Plan p=project(doc(),
                doc(meal(A,144)),doc(meal(A,144)));
            eq("overlaps",p.overlaps,0);
            eq("changes",p.changes,0);
            eq("A present once",has(p.document,"meals",A),true);
        });

        test("cloud edit of photo row: content adopted, local photo preserved",()->{
            Map<String,Object> photo=meal(A,144);photo.put("photo","meal-a.jpg");
            ScopedRecordReceive.Plan p=project(doc(meal(A,144)),
                doc(photo),doc(meal(A,200)));
            eq("overlaps",p.overlaps,0);
            eq("kcal adopted",get(p.document,"meals",A).get("kcal"),200L);
            eq("photo preserved",get(p.document,"meals",A).get("photo"),"meal-a.jpg");
        });

        test("cloud edit vs local edit same row: overlap, local kept",()->{
            ScopedRecordReceive.Plan p=project(doc(meal(A,144)),
                doc(meal(A,200)),doc(meal(A,300)));
            eq("overlaps",p.overlaps,1);
            eq("local kept",get(p.document,"meals",A).get("kcal"),200L);
        });

        test("customFoods cloud add same name different id: overlap, no duplicate name",()->{
            Map<String,Object> foodB=row("id",B,"n","剑盾面包","k",144L,"c",21.7,"f",1.2,"p",9L,"g",60L);
            Map<String,Object> foodA=row("id",A,"n","剑盾面包","k",144L,"c",21.7,"f",1.2,"p",9L,"g",60L);
            ScopedRecordReceive.Plan p=project(
                doc(list(),list(),list(),list(foodB),null),
                doc(list(),list(),list(),list(foodB),null),
                doc(list(),list(),list(),list(foodB,foodA),null));
            eq("overlaps",p.overlaps,1);
            eq("only B present",has(p.document,"customFoods",A),false);
            eq("B stays",has(p.document,"customFoods",B),true);
        });

        test("weights tombstone deletes locally-edited weight",()->{
            Map<String,Object> w=row("id",A,"date",DAY,"kg",64.3);
            Map<String,Object> wEdited=row("id",A,"date",DAY,"kg",65.0);
            ScopedRecordReceive.Plan p=project(
                doc(list(),list(),list(w),list(),null),
                doc(list(),list(),list(wEdited),list(),null),
                doc(list(),list(),list(),list(),marks("weights",A)));
            eq("overlaps",p.overlaps,0);
            eq("weight gone",has(p.document,"weights",A),false);
        });

        test("exercises tombstone deletes locally-edited exercise even when suppressed-held",()->{
            Map<String,Object> ex=row("id",A,"name","跑步","date",DAY,"minutes",30L,"qty",0L,"unit","","kcal",300L,"ts",1766000000000L);
            Map<String,Object> exEdited=new LinkedHashMap<>(ex);exEdited.put("kcal",350L);
            ScopedRecordReceive.Plan p=ScopedRecordReceive.project(
                doc(list(),list(ex),list(),list(),null),
                doc(list(),list(exEdited),list(),list(),null),
                doc(list(),list(),list(),list(),marks("exercises",A)),
                (t,id)->true);
            eq("overlaps",p.overlaps,0);
            eq("exercise gone",has(p.document,"exercises",A),false);
        });

        test("cross add/edit/delete/edit-local in one receive: all land, overlaps 0",()->{
            // base A B E; local edits A, adds D, edits E; fresh tombstones A,
            // edits B, adds C, E unchanged in cloud.
            ScopedRecordReceive.Plan p=project(
                doc(meal(A,144),meal(B,144),meal(E,100,"牛肉面")),
                doc(meal(A,200),meal(B,144),meal(E,120,"牛肉面"),meal(D,50,"红提")),
                doc(list(meal(B,180),meal(E,100,"牛肉面"),meal(C,60,"炸平菇")),
                    list(),list(),list(),marks("meals",A)));
            eq("overlaps",p.overlaps,0);
            eq("A tombstoned away despite local edit",has(p.document,"meals",A),false);
            eq("B cloud edit adopted",get(p.document,"meals",B).get("kcal"),180L);
            eq("C cloud add adopted",has(p.document,"meals",C),true);
            eq("D local add kept",has(p.document,"meals",D),true);
            eq("E local edit kept",get(p.document,"meals",E).get("kcal"),120L);
        });

        test("suppressed cloud edit: overlap, local kept",()->{
            ScopedRecordReceive.Plan p=ScopedRecordReceive.project(
                doc(meal(A,144)),doc(meal(A,144)),doc(meal(A,200)),(t,id)->true);
            eq("overlaps",p.overlaps,1);
            eq("local kept",get(p.document,"meals",A).get("kcal"),144L);
        });

        test("unmarked losses across four tables ignore local photo/uses, never erase new UUID",()->{
            Map<String,Object> base=doc(list(meal(A,144)),list(row("id",B)),list(row("id",C)),list(row("id",D,"n","面")),null);
            Map<String,Object> local=doc(list(meal(A,144),meal(E,50)),list(row("id",B)),list(row("id",C)),list(row("id",D,"n","面","uses",3L)),null);
            get(local,"meals",A).put("photo","a.jpg");
            ScopedRecordReceive.Plan p=project(base,local,doc());
            eq("changes",p.changes,0);eq("overlaps",p.overlaps,4);
            eq("all rows and local metadata retained",p.document,local);
            eq("new local row",has(p.document,"meals",E),true);
            eq("second pass",project(doc(),p.document,doc()).changes,0);
        });
        test("settings apply while an unmarked loss is held",()->{
            Map<String,Object> base=doc(meal(A,100)),fresh=doc();
            fresh.put("profile",row("targetWeight",65L));
            ScopedRecordReceive.Plan p=project(base,base,fresh);
            eq("retained",has(p.document,"meals",A),true);
            eq("profile",p.document.get("profile"),fresh.get("profile"));eq("held",p.overlaps,1);
        });
        test("unrelated extension and favorite changes cannot veto tombstone",()->{
            Map<String,Object> base=doc(meal(A,100)),fresh=doc();
            fresh.put("_tombstones",marks("meals",A));fresh.put("opaque","new");fresh.put("favorites",list("梨"));
            ScopedRecordReceive.Plan p=project(base,doc(meal(A,200)),fresh);
            eq("deleted",has(p.document,"meals",A),false);
            eq("marked",NativeMealDeletions.marked(p.document,A),true);
            eq("extension not copied",p.document.containsKey("opaque"),false);
            eq("no fake overlap",p.overlaps,0);eq("partial",p.complete,false);
        });
        test("opaque extension and disputed preference do not block other settings or prior-day goals",()->{
            Map<String,Object> base=doc(),local=doc(),fresh=doc();
            base.put("profile",row("age",29L));local.put("profile",row("age",32L));
            fresh.put("profile",row("age",30L,"targetWeight",65L));fresh.put("extension",true);
            fresh.put("goalHistory",row("2025-01-02",row("baseline",1800L,"deficit",200L,"exerciseCredit",1L,"kcalFuzz",100L,"kcalLow",70L)));
            ScopedRecordReceive.Plan p=project(base,local,fresh);
            eq("profile",p.document.get("profile"),row("age",32L,"targetWeight",65L));
            eq("history",p.document.get("goalHistory"),fresh.get("goalHistory"));eq("real conflict",p.overlaps,1);
        });
        test("old revision cannot remove rows",()->{
            eq("refused",ScopedRecordReceive.project(doc(meal(A,100)),doc(meal(A,100)),doc(),
                (t,id)->false,8,7,(t,id)->null),null);
        });

        test("advance converges per field, conflict fields keep base ancestor",()->{
            Map<String,Object> base=doc(meal(A,144)),installed=doc(meal(A,200)),remote=doc(meal(A,300));
            base.put("profile",row("age",29L,"targetWeight",60L));
            installed.put("profile",row("age",32L,"targetWeight",65L));
            remote.put("profile",row("age",30L,"targetWeight",65L));
            base.put("goalHistory",row("2026-12-17",row("baseline",1800L),"2026-12-18",row("baseline",1800L)));
            installed.put("goalHistory",row("2026-12-17",row("baseline",1900L),"2026-12-18",row("baseline",1700L)));
            remote.put("goalHistory",row("2026-12-17",row("baseline",1900L),"2026-12-18",row("baseline",2000L)));
            base.put("favorites",list("梨"));
            installed.put("favorites",list("梨","苹果"));
            remote.put("favorites",list("梨","苹果","香蕉"));
            base.put("customExercises",list(row("id",B,"n","跑步","kcalPerHour",600L)));
            installed.put("customExercises",list(row("id",B,"n","跑步","kcalPerHour",650L),
                row("id",C,"n","本地","kcalPerHour",100L)));
            remote.put("customExercises",list(row("id",B,"n","跑步","kcalPerHour",650L)));
            base.put("feed",list(row("id",D,"ts",1L,"text","旧")));
            installed.put("feed",list(row("id",D,"ts",1L,"text","新")));
            remote.put("feed",list(row("id",D,"ts",1L,"text","新")));
            base.put("extension",row("x",1L,"y",1L));
            installed.put("extension",row("x",2L,"y",9L));
            remote.put("extension",row("x",2L,"y",3L));
            Map<String,Object> ancestor=ScopedRecordReceive.advance(base,installed,remote);
            eq("meal conflict keeps base",get(ancestor,"meals",A).get("kcal"),144L);
            eq("profile converged field advances, conflict stays",
                ancestor.get("profile"),row("age",29L,"targetWeight",65L));
            eq("goalHistory converged day advances, conflict day stays",
                ancestor.get("goalHistory"),
                row("2026-12-17",row("baseline",1900L),"2026-12-18",row("baseline",1800L)));
            eq("favorites converged element advances, uninstalled stays out",
                ancestor.get("favorites"),list("梨","苹果"));
            eq("customExercises converged row advances, local-only stays out",
                ancestor.get("customExercises"),list(row("id",B,"n","跑步","kcalPerHour",650L)));
            eq("feed converged row advances",ancestor.get("feed"),remote.get("feed"));
            eq("extension converged key advances, conflict key stays",
                ancestor.get("extension"),row("x",2L,"y",1L));
        });
        test("advance acknowledges opaque extension with no local competition",()->{
            Map<String,Object> base=doc(),installed=doc(),remote=doc();
            remote.put("opaque",row("v",2L));
            Map<String,Object> ancestor=ScopedRecordReceive.advance(base,installed,remote);
            eq("extension ancestor",ancestor.get("opaque"),row("v",2L));
            Map<String,Object> localProfile=doc();localProfile.put("profile",row("age",32L));
            Map<String,Object> remoteProfile=doc();remoteProfile.put("profile",row("age",30L));
            eq("competing profile never acknowledged",
                ScopedRecordReceive.advance(doc(),localProfile,remoteProfile).containsKey("profile"),false);
        });
        test("advance opaque ack is top-level only: nested profile/goalHistory keep base",()->{
            // installed == base everywhere: nothing was installed, so no
            // nested cloud change may be acknowledged into the ancestor.
            Map<String,Object> base=doc(),installed=doc(),remote=doc();
            base.put("profile",row("age",29L,"targetWeight",60L));
            installed.put("profile",row("age",29L,"targetWeight",60L));
            remote.put("profile",row("age",30L)); // changed + deleted field
            Map<String,Object> goal=row("baseline",1800L,"deficit",500L);
            base.put("goalHistory",row("2026-12-17",goal));
            installed.put("goalHistory",row("2026-12-17",row("baseline",1800L,"deficit",500L)));
            remote.put("goalHistory",row("2026-12-18",row("baseline",1900L,"deficit",400L)));
            remote.put("opaque",row("v",2L));
            Map<String,Object> ancestor=ScopedRecordReceive.advance(base,installed,remote);
            eq("profile nested change/deletion not acknowledged",
                ancestor.get("profile"),row("age",29L,"targetWeight",60L));
            eq("deleted goal day keeps base goal, new day not acknowledged, no {}",
                ancestor.get("goalHistory"),row("2026-12-17",goal));
            eq("top-level opaque still acknowledged",ancestor.get("opaque"),row("v",2L));
            // Whole goalHistory deleted in cloud, local unchanged: base
            // history stays whole instead of collapsing days to {}.
            Map<String,Object> gone=doc();
            eq("cloud-deleted goalHistory keeps base",
                ScopedRecordReceive.advance(base,installed,gone).get("goalHistory"),
                row("2026-12-17",goal));
            // No base/installed settings at all: remote profile/goalHistory
            // must not fabricate an ancestor slot (let alone {} days).
            Map<String,Object> freshRemote=doc();
            freshRemote.put("profile",row("age",30L));
            freshRemote.put("goalHistory",row("2026-12-18",row("baseline",1900L)));
            Map<String,Object> freshAncestor=ScopedRecordReceive.advance(doc(),doc(),freshRemote);
            eq("uninstalled profile not acknowledged",freshAncestor.containsKey("profile"),false);
            eq("uninstalled goalHistory not fabricated",freshAncestor.containsKey("goalHistory"),false);
            // Converged nested field still advances while its sibling
            // uninstalled change keeps base.
            Map<String,Object> mixedInstalled=doc(),mixedRemote=doc();
            mixedInstalled.put("profile",row("age",29L,"targetWeight",65L));
            mixedRemote.put("profile",row("age",30L,"targetWeight",65L));
            eq("converged nested field advances, uninstalled sibling keeps base",
                ScopedRecordReceive.advance(base,mixedInstalled,mixedRemote).get("profile"),
                row("age",29L,"targetWeight",65L));
        });
        test("advance tombstones mark by mark",()->{
            Map<String,Object> base=doc();base.put("_tombstones",marks("meals",A));
            Map<String,Object> installed=doc();
            installed.put("_tombstones",list(row("entity","meals","id",A),row("entity","meals","id",B)));
            Map<String,Object> remote=doc();
            remote.put("_tombstones",list(row("entity","meals","id",B),row("entity","weights","id",C)));
            Map<String,Object> ancestor=ScopedRecordReceive.advance(base,installed,remote);
            eq("converged mark advances, base mark one side kept, unseen mark out",
                ancestor.get("_tombstones"),
                list(row("entity","meals","id",A),row("entity","meals","id",B)));
        });

        if(failed)System.exit(1);
        System.out.println("ALL PASS");
    }
}
