package cn.lean.journal;
import java.io.*;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import org.json.*;
public class StorageTest {
    interface Action {void run() throws Exception;}
    static int n=0;
    static void check(boolean b,String label) { if(!b)throw new AssertionError(label); System.out.println(++n+" PASS "+label); }
    static void fail(Action a,String label) throws Exception { boolean error=false; try{ a.run(); } catch(Exception e){ error=true; } check(error,label); }
    static byte[] bytes(String t){return t.getBytes(StandardCharsets.UTF_8);}
    static JSONObject doc(){try{return new JSONObject("{\"version\":3,\"profile\":{},\"meals\":[],\"weights\":[],\"exercises\":[],\"customFoods\":[],\"customExercises\":[],\"feed\":[],\"favorites\":[]}");}catch(Exception e){throw new RuntimeException(e);}}
    static ByteArrayInputStream input(String s){return new ByteArrayInputStream(bytes(s));}
    static final String DAY="2026-12-12";
    static JSONObject day() throws Exception { return new JSONObject().put("date",DAY); }
    static JSONObject bundle(JSONObject d,JSONObject photos) throws Exception {
        return new JSONObject().put("format","Lean-backup-1").put("data",d).put("photos",photos);
    }
    static JSONObject apply(Journal j,JSONObject d) throws Exception {
        j.restore(j.inspect(input(d.toString())));
        return (JSONObject)j.load();
    }
    static void emptyRestoreGuard(File dir) throws Exception {
        Journal a=new Journal(new File(dir,"guard")); a.load();
        check(apply(a,new JSONObject().put("profile",new JSONObject().put("age",28))).getJSONObject("profile").getInt("age")==28,
            "empty to empty profile migration");
        Journal.Backup pending=a.inspect(input(doc().toString()));
        check(pending.info().getBoolean("ok"),"preview allows a fresh empty target");
        String pic=a.addImage("data:image/png;base64,AQID");
        JSONObject live=doc(); live.getJSONArray("feed").put(new JSONObject().put("img",pic));
        a.save(live);
        byte[] prior=Journal.read(a.data), backup=Journal.read(a.previous);
        int snapshots=a.localFiles().size();
        fail(()->a.restore(pending),"save after preview is rechecked under lock");
        JSONObject unused=doc().put("days",new JSONObject().put(DAY,new JSONArray()));
        unused.getJSONArray("meals").put(day().put("id","placeholder").put("kcal",0));
        unused.getJSONArray("exercises").put(day().put("name","　 ").put("minutes",0));
        unused.getJSONArray("weights").put(day().put("kg",0));
        unused.getJSONArray("feed").put(new JSONObject().put("text"," \n ").put("ts",100));
        unused.getJSONArray("customFoods").put(new JSONObject().put("n","测试模板").put("photo","new.png"));
        unused.getJSONArray("favorites").put("测试模板");
        for(JSONObject empty:new JSONObject[]{doc(),new JSONObject().put("profile",new JSONObject().put("age",21)),unused,
                bundle(unused,new JSONObject().put("new.png","AAAB"))}) {
            Journal.Backup b=a.inspect(input(empty.toString()));
            check(b.records==0 && !b.info().getBoolean("ok") && Journal.EMPTY_RESTORE.equals(b.info().getString("error")),"empty backup preview refused");
            fail(()->a.restore(b),"empty backup cannot bypass preview");
        }
        check(java.util.Arrays.equals(prior,Journal.read(a.data)) && java.util.Arrays.equals(backup,Journal.read(a.previous)) &&
              a.localFiles().size()==snapshots && !a.image("new.png").exists() && a.images.list().length==1 &&
              a.readImage(pic).endsWith(",AQID"), "no snapshot, log, revision or picture writes on refusal");
        JSONObject active=doc(); active.getJSONArray("weights").put(day().put("kg",70));
        a.save(active); a.save(active); Journal.put(a.data,bytes("{bad"));
        a.load();
        check(!a.inspect(input(unused.toString())).info().getBoolean("ok"),"valid previous revision protected in fallback");
        Journal.put(a.previous,bytes("{bad"));a.load();
        fail(()->a.restore(a.inspect(input(doc().toString()))),"unreadable current data never assumed empty");
        check(apply(a,live).getJSONArray("feed").length()==1,"non-empty recovery still available");
    }
    static void mergeCases(File dir) throws Exception {
        Journal j=new Journal(new File(dir,"merge")); j.load();j.save(doc());
        JSONObject phone=doc().put("localExtra","phone");
        String file=j.addImage("data:image/png;base64,AQID");
        phone.getJSONObject("profile").put("birthday","2002-02-02").put("age",24);
        phone.getJSONArray("meals").put(day().put("id","pm").put("name","下午餐").put("meal","lunch").put("kcal",180).put("photo",file));
        phone.getJSONArray("weights").put(day().put("kg",65));
        phone.getJSONArray("feed").put(new JSONObject().put("id","post1").put("text","本地").put("ts",10));
        phone.getJSONArray("customFoods").put(new JSONObject().put("id","mine").put("n","自建").put("k",12));
        phone.getJSONArray("favorites").put("自建");
        phone.put("tipByDate",new JSONObject().put(DAY,3));
        JSONObject other=doc().put("otherExtra","desktop");
        other.getJSONObject("profile").put("birthday","1990-03-03").put("age",36);
        other.getJSONArray("meals").put(day().put("id","am").put("name","上午餐").put("meal","lunch").put("kcal",120).put("photo",file))
            .put(day().put("id","pm").put("name","被更改的同一餐").put("kcal",999));
        other.getJSONArray("weights").put(day().put("kg",78)).put(new JSONObject().put("date","2026-12-09").put("kg",66));
        other.getJSONArray("exercises").put(day().put("name","篮球").put("minutes",30));
        other.getJSONArray("feed").put(new JSONObject().put("id","post2").put("ts",20).put("img",file));
        other.getJSONArray("customFoods").put(new JSONObject().put("id","different").put("n","自建").put("k",75));
        other.getJSONArray("customExercises").put(new JSONObject().put("id","e").put("n","投篮"));
        other.getJSONArray("favorites").put("自建").put("米饭");
        other.put("tipByDate",new JSONObject().put(DAY,7).put("2026-12-09",8));
        JSONObject all=bundle(other,new JSONObject().put(file,"BAUG"));
        Journal.Backup preview=j.inspect(input(all.toString()));
        j.save(phone); // Most recent saved afternoon log must survive even if added after preview.
        j.restore(preview);
        JSONObject merged=(JSONObject)j.load();
        JSONArray meals=merged.getJSONArray("meals");
        check(meals.length()==2 && meals.getJSONObject(0).getInt("kcal")==180 && meals.getJSONObject(1).getInt("kcal")==120,
            "morning backup + phone afternoon same-day same-meal, local ID wins");
        check(merged.getJSONArray("weights").length()==2 && merged.getJSONArray("weights").getJSONObject(0).getInt("kg")==65,
            "weight conflicts resolved by day, phone first");
        check(merged.getJSONObject("profile").getString("birthday").equals("2002-02-02") && merged.getString("otherExtra").equals("desktop") &&
              merged.getString("localExtra").equals("phone"), "preserve local birthday and unknown metadata");
        check(merged.getJSONArray("favorites").length()==2 && merged.getJSONArray("customFoods").length()==1 &&
              merged.getJSONArray("customFoods").getJSONObject(0).getInt("k")==12 && merged.getJSONArray("customExercises").length()==1 &&
              merged.getJSONObject("tipByDate").getInt(DAY)==3 && merged.getJSONObject("tipByDate").length()==2,
            "union favorites, custom definitions and daily tips without overriding");
        String renamed=meals.getJSONObject(1).getString("photo");
        check(!renamed.equals(file) && j.readImage(file).endsWith(",AQID") && j.readImage(renamed).endsWith(",BAUG") &&
              merged.getJSONArray("feed").getJSONObject(0).getString("img").equals(renamed),"collision-safe new image and shared references");
        JSONObject again=apply(j,all);
        check(merged.toString().equals(again.toString()) && j.images.list().length==2,"repeated bundle is idempotent including photos");
        ByteArrayOutputStream out=new ByteArrayOutputStream();j.exportBundle(out);
        check(j.inspect(input(Journal.text(out.toByteArray()))).info().getInt("photos")==2,"post-merge photos export together");
        JSONObject legacy=doc();
        legacy.getJSONArray("meals").put(day().put("name","水").put("kcal",0)).put(day().put("name","水").put("kcal",0));
        JSONObject raw=apply(j,legacy);
        legacy.getJSONArray("meals").put(0,new JSONObject().put("kcal",0).put("name","水").put("date",DAY));
        check(raw.getJSONArray("meals").length()==4 && raw.toString().equals(apply(j,legacy).toString()),
            "raw id-less duplicate occurrences retained; key order independent, repeated import safe");
        check(!raw.getJSONArray("meals").getJSONObject(2).getString("id").equals(raw.getJSONArray("meals").getJSONObject(3).getString("id")),
            "legacy duplicates individually editable");
        Journal fresh=new Journal(new File(dir,"fresh"));fresh.load(); fresh.save(doc().put("profile",new JSONObject().put("activity",1.375).put("age",25)));
        check(apply(fresh,all).getJSONObject("profile").getString("birthday").equals("1990-03-03"),"new phone imports original profile and birthday");
        Journal configured=new Journal(new File(dir,"configured"));configured.load();configured.save(doc().put("profile",new JSONObject().put("age",32)));
        JSONObject kept=apply(configured,all).getJSONObject("profile");
        check(!kept.has("birthday") && kept.getInt("age")==32,"manual local age is not replaced even when logs were initially empty");
    }

    static JSONObject photoMeal(String id,String name) throws Exception {
        return day().put("id",id).put("name",id).put("photo",name).put("kcal",35);
    }
    static JSONObject photoDoc(String id,String name) throws Exception {
        JSONObject d=doc();
        d.getJSONArray("meals").put(photoMeal(id,name));
        return d;
    }
    static void reviewCases(File dir) throws Exception {
        final String name="shared.png";
        JSONObject own=photoDoc("mine",name);
        JSONObject foreign=bundle(photoDoc("other",name),new JSONObject().put(name,"BAUG"));
        Journal j=new Journal(new File(dir,"missing")); j.load(); j.save(doc()); j.save(own);
        byte[] revision=Journal.read(j.previous);
        j.save(own);
        check(java.util.Arrays.equals(revision,Journal.read(j.previous)),"unchanged save preserves previous distinct revision");
        JSONObject combined=apply(j,foreign);
        String second=combined.getJSONArray("meals").getJSONObject(1).getString("photo");
        check(!j.image(name).exists() && !second.equals(name) && j.readImage(second).endsWith(",BAUG"),
            "unrelated same-name file cannot fill a missing local photo");
        JSONObject matching=bundle(own,new JSONObject().put(name,"AQID"));
        JSONObject repaired=apply(j,matching);
        check(repaired.toString().equals(combined.toString()) && j.readImage(name).endsWith(",AQID") &&
            j.readImage(second).endsWith(",BAUG"),"only a matching owner can repair its missing photo without changing local data");
        int snapshots=j.localFiles().size();
        byte[] before=Journal.read(j.data),bak=Journal.read(j.previous);
        j.restore(j.inspect(input(foreign.toString())));
        fail(()->j.save(doc()),"no-op import still prevents stale lifecycle writes before reload");
        j.load(); apply(j,matching);
        check(j.localFiles().size()==snapshots && java.util.Arrays.equals(before,Journal.read(j.data)) &&
            java.util.Arrays.equals(bak,Journal.read(j.previous)),"identical reimports leave journal, revision and snapshots alone");

        Journal historic=new Journal(new File(dir,"historic")); historic.load();
        JSONObject old=photoDoc("old",name);
        old.getJSONArray("meals").put(photoMeal("previous-alt",second));
        historic.save(old); historic.save(doc()); historic.save(photoDoc("dummy","unrelated.jpg"));
        JSONObject seen=apply(historic,foreign);
        String safe=seen.getJSONArray("meals").getJSONObject(1).getString("photo");
        check(!historic.image(name).exists() && !historic.image(second).exists() && historic.readImage(safe).endsWith(",BAUG"),
            "historical snapshot reserves both primary and alternate missing names");
        Journal ambiguous=new Journal(new File(dir,"ambiguous")); ambiguous.load();
        JSONObject multi=photoDoc("mine",name);
        multi.getJSONArray("feed").put(new JSONObject().put("id","mine").put("img",name));
        ambiguous.save(multi); apply(ambiguous,matching);
        check(!ambiguous.image(name).exists() && ambiguous.images.list().length==0,"cross-table ID ambiguity prevents photo repair");
        Journal damage=new Journal(new File(dir,"damaged-history")); damage.load(); damage.save(doc());
        Journal.put(new File(damage.snapshots,"data-20240101.json"),bytes("{broken"));
        JSONObject after=apply(damage,foreign);
        String alt=after.getJSONArray("meals").getJSONObject(0).getString("photo");
        check(!alt.equals(name) && damage.readImage(alt).endsWith(",BAUG") && apply(damage,foreign).toString().equals(after.toString()),
            "damaged history still accepts recovery without guessing photo ownership");

        Journal dates=new Journal(new File(dir,"dates")); dates.load();
        JSONObject blank=doc().put("profile",new JSONObject().put("age",25).put("birthday",JSONObject.NULL));
        blank.getJSONArray("weights").put(day().put("kg",0));
        dates.save(blank);
        JSONObject measured=doc().put("profile",new JSONObject().put("birthday","2001-12-01"));
        measured.getJSONArray("weights").put(day().put("kg",72.4));
        JSONObject filled=apply(dates,measured);
        check(filled.getJSONArray("weights").length()==1 && filled.getJSONArray("weights").getJSONObject(0).getDouble("kg")==72.4,
            "real weight fills existing zero placeholder in place");
        check(filled.getJSONObject("profile").has("birthday") && filled.getJSONObject("profile").isNull("birthday"),
            "explicitly cleared birthday is retained even for default age and no logs");
        Journal fb=new Journal(new File(dir,"fallback-equal"));fb.load(); fb.save(measured);fb.save(blank);
        Journal.put(fb.data,bytes("{bad"));fb.load();apply(fb,measured);
        check(new JSONObject(Journal.text(Journal.read(fb.data))).getJSONArray("weights").getJSONObject(0).getDouble("kg")==72.4,
            "identical fallback import repairs damaged active journal");

        Journal limit=new Journal(new File(dir,"limit"));limit.load();
        JSONObject base=doc();
        for (int i=0;i<3;i++) {
            String file="large"+i+".png";
            try (RandomAccessFile f=new RandomAccessFile(limit.image(file),"rw")) { f.setLength(10L*1024*1024-1500); }
            base.getJSONArray("meals").put(photoMeal("original"+i,file)).put(photoMeal("shared"+i,file));
        }
        limit.save(doc());limit.save(base);limit.exportReady();
        byte[] active=Journal.read(limit.data),prior=Journal.read(limit.previous);
        int count=limit.localFiles().size();
        String payload=java.util.Base64.getEncoder().encodeToString(new byte[8192]);
        JSONObject tooLarge=bundle(photoDoc("new","more.png"),new JSONObject().put("more.png",payload));
        boolean blocked=false;
        try { apply(limit,tooLarge); } catch(IOException problem){blocked=problem.getMessage().contains("40 MiB");}
        check(blocked && java.util.Arrays.equals(active,Journal.read(limit.data)) &&
            java.util.Arrays.equals(prior,Journal.read(limit.previous)) && limit.localFiles().size()==count &&
            !limit.image("more.png").exists(),"post-merge size includes base64 photos; oversize rejected before writes");
        JSONObject skipped=bundle(photoDoc("original0","more.png"),new JSONObject().put("more.png",payload));
        apply(limit,skipped);
        check(!limit.image("more.png").exists() && limit.localFiles().size()==count,"unused conflict photo ignored; shared files counted once");
        Journal abort=new Journal(new File(dir,"abort"));abort.load();abort.save(doc());
        byte[] original=Journal.read(abort.data);
        if(!abort.previous.mkdir())throw new IOException("cannot prepare synthetic revision I/O failure");
        fail(()->apply(abort,foreign),"forced revision write failure after staging images");
        check(java.util.Arrays.equals(original,Journal.read(abort.data)) && abort.images.list().length==0,
            "failed commit rolls back newly staged image, keeps active data");
    }

    public static void main(String[] args) throws Exception {
        File dir=Files.createTempDirectory("lean-test-").toFile();
        Journal a=new Journal(new File(dir,"from"));
        check(a.load()==JSONObject.NULL,"empty");
        JSONObject d=doc().put("extra",new JSONObject().put("abc","测试"));
        String img=a.addImage("data:image/webp;base64,AQID/w==");
        check(img.endsWith(".webp")&&a.readImage(img).equals("data:image/webp;base64,AQID/w=="),"image encoding and retrieval");
        d.getJSONArray("meals").put(new JSONObject().put("date","2026-12-12").put("meal","lunch").put("name","苹果").put("kcal",200).put("photo",img));
        d.getJSONArray("weights").put(new JSONObject().put("date","2026-12-12").put("kg",70.25));
        d.getJSONArray("feed").put(new JSONObject().put("img",img).put("text","日记"));
        d.getJSONArray("exercises").put(new JSONObject().put("date","2026-12-12").put("name","篮球").put("minutes",20).put("kcal",150));
        a.save(d); check(((JSONObject)a.load()).getJSONObject("extra").getString("abc").equals("测试"),"unknown fields preserved");
        a.save(doc()); check(a.previous.isFile()&&a.localFiles().size()==1,"prior revision and daily snapshot");
        check(!a.discard(img),"photo retained by snapshot");
        a.save(d);
        ByteArrayOutputStream out=new ByteArrayOutputStream(); a.exportBundle(out);
        String encoded=Journal.text(out.toByteArray());
        JSONObject bundle=new JSONObject(encoded);
        check(bundle.getString("format").equals("Lean-backup-1")&&bundle.getJSONObject("photos").getString(img).equals("AQID/w=="),"desktop backup format");
        Journal b=new Journal(new File(dir,"to")); b.load(); b.save(doc());
        Journal.Backup transfer=b.inspect(input(encoded));
        check(transfer.info().getInt("photos")==1&&transfer.info().getInt("records")==4&&transfer.missing==0,"cross-table inspection and dedup");
        b.restore(transfer);
        fail(()->b.save(doc()),"stale save blocked until reload");
        check(((JSONObject)b.load()).getJSONArray("weights").getJSONObject(0).getDouble("kg")==70.25 && b.readImage(img).equals(a.readImage(img)),"restore photo and body mass");
        check(b.localFiles().size()>0,"pre-restore copy");
        bundle.put("photos",new JSONObject()); Journal.Backup incomplete=b.inspect(input(bundle.toString()));
        check(incomplete.info().getBoolean("incomplete"),"incomplete bundle warning");
        fail(()->b.restore(incomplete),"incomplete restore blocked");
        bundle.put("photos",new JSONObject().put(img,"AAA="));
        b.restore(b.inspect(input(bundle.toString())));
        check(((JSONObject)b.load()).getJSONArray("meals").length()==2,"distinct id-less entry with a different photo is retained");
        check(b.readImage(img).equals(a.readImage(img)),"original image unchanged");
        fail(()->b.readImage("../data.json"),"path restriction");
        b.save(d); Journal.put(b.data,bytes("{broken"));
        check(((JSONObject)b.load()).has("meals"),"fallback to previous");
        b.save(d); Journal.put(b.data,bytes("{bad")); Journal.put(b.previous,bytes("{bad"));
        check(((JSONObject)b.load()).optBoolean("recoveryRequired"),"damaged records locked");
        fail(()->b.save(doc()),"no overwrite in recovery mode");
        b.restore(b.inspect(input(encoded))); b.load();
        check(((JSONObject)b.load()).getJSONArray("meals").length()==1,"recovered from bundled backup");
        Journal.put(b.data,bytes("{\"version\":4,\"records\":[]}")); Journal.put(b.previous,bytes(d.toString()));
        check(((JSONObject)b.load()).optBoolean("upgradeRequired"),"future schema blocked even with older backup");
        fail(()->b.restore(transfer),"no restore over future data");
        fail(()->b.save(doc()),"no save over future data");
        Journal.put(b.data,bytes("{\"version\":1,\"profile\":{\"calTarget\":1800}}"));
        check(((JSONObject)b.load()).getInt("version")==1&&b.localFiles().stream().anyMatch(f->f.getName().startsWith("data-before-v3-")),"pre-migration archive");
        Journal c=new Journal(new File(dir,"legacy")); c.load();
        check(c.inspect(input(d.toString())).info().getInt("missing")==1,"old JSON missing image count");
        c.restore(c.inspect(input(d.toString()))); c.load();
        fail(()->c.exportBundle(new ByteArrayOutputStream()),"missing photo refuses backup");
        check(c.inspect(input("\ufeff"+doc().toString())).records==0,"UTF-8 BOM accepted");
        check(Journal.estimate(100,"a.jpg",4)==121,"base64 size preflight");
        fail(()->Journal.estimate(Journal.MAX_DOC-2,"photo.webp",5),"oversize backup refused before write");
        emptyRestoreGuard(dir);
        mergeCases(dir);
        reviewCases(dir);
        System.out.println("PASS total "+n);
    }
}
