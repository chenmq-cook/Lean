package cn.lean.journal;

import org.json.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** Runs the exact Journal code on a JVM with synthetic storage; Android UI file dialogs are replaced. */
public final class TestBridge {
    public static void main(String[] args) throws Exception {
        File dir=Files.createTempDirectory("lean-smoke-").toFile();
        Journal store=new Journal(dir);
        BufferedReader in=new BufferedReader(new InputStreamReader(System.in,StandardCharsets.UTF_8));
        String line;
        byte[] bundle=null;
        Journal.Backup inspected=null;
        while((line=in.readLine())!=null) {
            JSONObject result=new JSONObject().put("ok",true);
            try {
                JSONArray input=new JSONArray(line);
                String name=input.getString(0); JSONArray a=input.getJSONArray(1);
                Object v=new JSONObject().put("ok",true);
                switch(name) {
                    case "loadData": v=store.load(); break;
                    case "canAutoSaveGoals": v=store.canAutoSaveGoals(); break;
                    case "saveData": store.save(a.getJSONObject(0)); v=true; break;
                    case "backupInfo": v=new JSONObject().put("dir","").put("valid",false); break;
                    case "backupNow": {ByteArrayOutputStream out=new ByteArrayOutputStream();store.exportBundle(out);bundle=out.toByteArray();
                        JSONObject emitted=new JSONObject(new String(bundle,StandardCharsets.UTF_8));
                        if (!"Lean-backup-1".equals(emitted.getString("format")) ||
                            emitted.getJSONObject("data").getJSONArray("meals").length()!=1 ||
                            emitted.getJSONObject("data").getJSONArray("exercises").length()!=1 ||
                            emitted.getJSONObject("data").getJSONArray("weights").length()!=1)
                            throw new IOException("Incomplete JSON records");
                        String photo=emitted.getJSONObject("data").getJSONArray("feed").getJSONObject(0).getString("img");
                        if(Base64.getDecoder().decode(emitted.getJSONObject("photos").getString(photo)).length==0)
                            throw new IOException("Missing embedded image");
                        break;}
                    case "pickBackup": v="test"; break;
                    case "testNewDevice":
                        store=new Journal(Files.createTempDirectory("lean-smoke-new-").toFile()); inspected=null;
                        break;
                    case "listBackups":
                        JSONObject empty=new JSONObject().put("name","空白快照").put("local",true).put("path","empty");
                        v=new JSONObject().put("files",new JSONArray().put(empty)); break;
                    case "inspectBackup":
                        byte[] data="empty".equals(a.getString(0)) ?
                            "{\"version\":3,\"profile\":{},\"meals\":[]}".getBytes(StandardCharsets.UTF_8) : bundle;
                        inspected=store.inspect(new ByteArrayInputStream(data));v=inspected.info();break;
                    case "restoreBackup": store.restore(inspected);break;
                    case "exportCsv":
                        String csv=a.getString(0);
                        if(!a.getString(1).endsWith(".csv") || !csv.startsWith("类型,日期,") || !csv.contains("篮球") ||
                           !csv.contains("测试苹果") || !csv.contains("67.45") || csv.contains("合成测试记录") || csv.contains("base64"))
                            throw new IOException("Unexpected CSV payload");
                        v="selected"; break;
                    case "addImage": v=new JSONObject().put("ok",true).put("file",store.addImage(a.getString(0)));break;
                    case "deleteImage": v=store.discard(a.getString(0));break;
                    case "readImage": v=store.readImage(a.getString(0));break;
                    case "collectImages": v=store.collect(a.getJSONArray(0));break;
                    default: throw new IOException(name);
                }
                result.put("value",v==null?JSONObject.NULL:v);
            } catch(Exception e) {result.put("ok",false).put("error",e.toString());}
            System.out.println(result.toString()); System.out.flush();
        }
    }
}
