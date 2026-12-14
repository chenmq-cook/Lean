package cn.lean.journal;

import java.io.*;
import java.nio.file.Files;
import java.time.LocalDate;
import org.json.JSONObject;
import static cn.lean.journal.StorageTest.*;

/** Synthetic journals, never actual phone records. */
public class GoalHistoryTest {
    static JSONObject marker(int deficit) throws Exception {
        return new JSONObject().put("baseline",2300).put("deficit",deficit)
            .put("exerciseCredit",0.8).put("kcalLow",70).put("kcalFuzz",100);
    }
    public static void main(String[] args) throws Exception {
        File dir=Files.createTempDirectory("lean-goal-history-").toFile();
        LocalDate now=LocalDate.now();
        String older=now.minusDays(7).toString(), old=now.minusDays(6).toString(),
            first=now.minusDays(3).toString(), inside=now.minusDays(1).toString(), today=now.toString();
        Journal laptop=new Journal(new File(dir,"backup"));
        laptop.load();
        JSONObject incoming=doc();
        incoming.getJSONArray("meals").put(day().put("id","morning").put("kcal",1700));
        incoming.put("goalHistory",new JSONObject()
            .put(older,marker(500).put("note","not-an-allowed-goal-field"))
            .put(old,marker(450)).put(first,marker(440)).put(inside,marker(410)).put(today,marker(300))
            .put("2025-02-29",marker(1)).put(now.plusDays(2).toString(),marker(100)));
        laptop.save(incoming);
        ByteArrayOutputStream out=new ByteArrayOutputStream();
        laptop.exportBundle(out);
        JSONObject desktop=new JSONObject(Journal.text(out.toByteArray()));
        check(desktop.getJSONObject("data").getJSONObject("goalHistory").getJSONObject(old).getInt("deficit")==450,"JSON bundle carries historic settings");

        Journal phone=new Journal(new File(dir,"phone")); phone.load();
        JSONObject local=doc().put("goalHistory",new JSONObject().put(first,marker(500)).put(today,marker(100)));
        local.getJSONArray("meals").put(day().put("id","afternoon").put("kcal",130));
        phone.save(local);
        JSONObject result=apply(phone,desktop);
        JSONObject history=result.getJSONObject("goalHistory");
        check(history.length()==4 && history.has(older) && history.has(old) && !history.getJSONObject(older).has("note"),
            "eligible past targets imported without extensions, future or invalid dates");
        check(!history.has(inside) && history.getJSONObject(first).getInt("deficit")==500 &&
            history.getJSONObject(today).getInt("deficit")==100 && result.getJSONArray("meals").length()==2,
            "same-day targets and sparse local intervals protected while both meals merge");
        check(apply(phone,desktop).toString().equals(result.toString()),"repeat goal import idempotent");
        incoming.remove("goalHistory");
        check(apply(phone,incoming).getJSONObject("goalHistory").toString().equals(history.toString()),
            "legacy backups cannot clear a saved goal");

        Journal fresh=new Journal(new File(dir,"fresh")); fresh.load();
        fresh.save(doc().put("goalHistory",new JSONObject().put(today,marker(500))));
        JSONObject migrated=apply(fresh,desktop).getJSONObject("goalHistory");
        check(migrated.length()==5 && migrated.getJSONObject(today).getInt("deficit")==300,"first import replaces only the new-device placeholder");
        fresh.save(doc());Journal.put(fresh.data,bytes("{bad"));
        fresh.load();check(!fresh.canAutoSaveGoals(),"no automatic target writes in fallback");
        Journal.put(fresh.previous,bytes("{bad"));fresh.load();
        check(!fresh.canAutoSaveGoals(),"no automatic target writes in recovery");
        System.out.println("PASS goal history total "+n);
    }
}
