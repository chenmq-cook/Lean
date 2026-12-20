package cn.lean.journal;

import java.io.*;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.*;
import java.util.regex.*;
import org.json.JSONArray;
import org.json.JSONObject;

/** Private, offline record store. The original desktop data schema and bundle format are used unchanged. */
final class Journal {
    final File home, data, previous, images, snapshots;
    private String mode = "loading";
    static final int MAX_IMAGE = 12 * 1024 * 1024, MAX_DOC = 40 * 1024 * 1024;
    static final String[] TABLES = { "meals", "weights", "exercises", "feed", "customFoods", "customExercises" };
    static final String[] PHOTO_TABLES = { "meals", "exercises", "customFoods", "feed" };
    static final Pattern PHOTO_NAME = Pattern.compile("[a-zA-Z0-9_-]+[.](?:png|jpe?g|webp)",Pattern.CASE_INSENSITIVE);
    static final Pattern SNAP = Pattern.compile("(?:data-[0-9]{8}|data-before-(?:restore|v3)-[0-9]+)[.]json");
    static final class Newer extends IOException {
        final int ver;
        Newer(int v) { super("请用更新版本的 Lean 打开这份记录"); ver = v; }
    }
    Journal(File home) throws IOException {
        this.home = home;
        data = new File(home, "data.json");
        previous = new File(home, "data.json.bak");
        images = new File(home,"images");
        snapshots = new File(home,"snapshots");
        for (File dir : new File[]{ home, images, snapshots })
            if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("无法创建记录目录");
    }
    static String text(byte[] bytes) {
        String s = new String(bytes, StandardCharsets.UTF_8);
        return s.startsWith("\ufeff") ? s.substring(1) : s;
    }
    static byte[] read(InputStream stream, int max) throws IOException {
        if (stream == null) throw new IOException("文件无法读取");
        try (InputStream in = stream; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] tmp = new byte[16384];
            int n;
            while ((n=in.read(tmp))!=-1) {
                if (out.size()+n>max) throw new IOException("文件过大，超出手机导入上限");
                out.write(tmp,0,n);
            }
            return out.toByteArray();
        }
    }
    static byte[] read(File f) throws IOException { return read(new FileInputStream(f),MAX_DOC); }
    static void put(File f, byte[] bytes) throws IOException {
        File tmp = File.createTempFile("lean-",".part",f.getParentFile());
        try {
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(bytes); out.getFD().sync();
            }
            Files.move(tmp.toPath(),f.toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
        } finally { if (tmp.exists()) tmp.delete(); }
    }
    static void require(boolean b, String msg) throws IOException { if (!b) throw new IOException(msg); }
    static void checkFields(JSONObject row, String... fields) throws Exception {
        for (String field : fields) {
            if (!row.has(field) || row.isNull(field)) continue;
            Object value=row.get(field);
            require(value instanceof Number || (value instanceof String && ((String)value).matches("-?(?:[0-9]+(?:[.][0-9]+)?|[.][0-9]+)")), "记录数值格式异常：" + field);
            double x = Double.parseDouble(value.toString());
            require(!Double.isInfinite(x) && !Double.isNaN(x), "记录数值超出范围");
        }
    }
    static JSONObject check(JSONObject d) throws Exception {
        if (d!=null && d.has("version") && d.getInt("version")>3) throw new Newer(d.getInt("version"));
        require(d!=null && (d.has("meals") || d.has("profile") || d.has("weights") || d.has("exercises")), "无法识别记录格式");
        // R1 may retain an explicit null from an older saved snapshot.
        // Do not synthesize profile data, or accept arrays/scalars here.
        if (d.has("profile") && !d.isNull("profile")) {
            JSONObject p=d.getJSONObject("profile");
            checkFields(p,"age","height","activity","tdeeOverride","deficit","exerciseCredit","proTarget","carbTarget","carbRange","targetWeight","kcalFuzz","kcalLow","calTarget");
        }
        for (String table:TABLES) {
            if (!d.has(table)) continue;
            JSONArray rows=d.getJSONArray(table);
            for (int i=0;i<rows.length();i++) {
                JSONObject row=rows.getJSONObject(i);
                if ("meals".equals(table) || "weights".equals(table) || "exercises".equals(table)) {
                    require(row.opt("date") instanceof String && row.getString("date").matches("\\d{4}-\\d{2}-\\d{2}"),"记录日期无效：" + table);
                    LocalDate.parse(row.getString("date"));
                }
                if ("weights".equals(table)) require(row.opt("kg") instanceof Number, "体重值无效");
                if ("customFoods".equals(table) || "customExercises".equals(table)) require(row.opt("n") instanceof String, "自定义项目缺少名称");
                if (("meals".equals(table)||"exercises".equals(table)) && row.has("name")) require(row.opt("name") instanceof String,"记录缺少名称");
                checkFields(row,"kcal","protein","fat","carbs","kg","grams","qty","minutes","servings","k","c","f","p","per","kcalPer","kcalPerHour","met");
                for (String k:new String[]{"unit","u","meal","date"}) if (!row.isNull(k))
                    require(row.opt(k) instanceof String && !row.optString(k).matches("(?s).*[<>].*"),"记录字段格式异常："+k);
            }
        }
        if (d.has("favorites")) d.getJSONArray("favorites");
        if (d.has("tipByDate")) d.getJSONObject("tipByDate");
        names(d);
        return d;
    }
    static Set<String> names(JSONObject d) throws Exception {
        Set<String> result = new LinkedHashSet<>();
        for (String table:PHOTO_TABLES) {
            JSONArray list = d.optJSONArray(table);
            if (list==null) continue;
            String field = "feed".equals(table) ? "img" : "photo";
            for (int i=0;i<list.length();i++) {
                JSONObject row=list.getJSONObject(i);
                if (row.isNull(field)) continue;
                String n=row.optString(field);
                if (n.isEmpty() || n.startsWith("data:image/")) continue;
                require(PHOTO_NAME.matcher(n).matches(),"记录中的附图名无效");
                result.add(n);
            }
        }
        return result;
    }
    synchronized Object load() throws Exception {
        boolean broken = false;
        for (File f:new File[]{ data,previous }) {
            if (!f.isFile()) continue;
            try {
                byte[] raw=read(f);
                JSONObject d=check(new JSONObject(text(raw)));
                if (d.optInt("version",1)<3) {
                    try {
                        File c=new File(snapshots,"data-before-v3-"+f.lastModified()+".json");
                        if (!c.exists()) put(c,raw);
                        require(Arrays.equals(raw,read(c)), "迁移前备份校验失败");
                    } catch (Exception e) { mode="recovery"; return new JSONObject().put("backupFailed",true); }
                }
                mode=f.equals(data)?"ready":"fallback"; return d;
            } catch(Newer e) { mode="upgrade"; return new JSONObject().put("upgradeRequired",true).put("dataVersion",e.ver); }
            catch (Exception e) { broken=true; }
        }
        mode=broken?"recovery":"ready";
        return broken ? new JSONObject().put("recoveryRequired",true) : JSONObject.NULL;
    }
    // Only a primary, healthy store may automatically persist a new goal marker.
    // Rebuilt entry removes synthetic boot/day-switch persistence. Manual save
    // and media/backup operations retain their original local gates.
    synchronized boolean canAutoSaveGoals() { return false; }
    synchronized boolean firstPullEmpty() {return "ready".equals(mode)&&vacantFirstPullFiles();}
    // A separately reserved cloud tree does not call load() (which may migrate
    // old documents). Establish readiness only if its physical tree is empty.
    synchronized boolean initializeVacantCloud(){
        if(!"loading".equals(mode)||!vacantFirstPullFiles()||
            !Files.isDirectory(images.toPath(),LinkOption.NOFOLLOW_LINKS)||
            !Files.isDirectory(snapshots.toPath(),LinkOption.NOFOLLOW_LINKS))return false;
        mode="ready";return true;
    }
    private boolean vacantFirstPullFiles(){
        if(data.exists()||previous.exists())return false;
        String[] root=home.list(),oldImages=images.list(),oldSnapshots=snapshots.list();
        if(root==null||oldImages==null||oldSnapshots==null||oldImages.length!=0||oldSnapshots.length!=0)return false;
        for(String entry:root)if(!entry.equals("images")&&!entry.equals("snapshots"))return false;
        return true;
    }
    synchronized void installVerifiedFirstSnapshot(byte[] verified)throws Exception {
        require(firstPullEmpty(),"本机已不是空账本");
        require(verified!=null&&verified.length>0&&verified.length<=MAX_DOC,"云端账本大小不合规");
        check(new JSONObject(text(verified)));
        put(data,verified);mode="ready";
    }
    synchronized boolean applyVerifiedForeground(byte[] expected,byte[] next)throws Exception{
        if(!"ready".equals(mode)||!data.isFile()||next==null||next.length==0||next.length>MAX_DOC)return false;
        byte[] prior=read(data);
        if(!Arrays.equals(expected,prior))return false;
        check(new JSONObject(text(prior)));
        check(new JSONObject(text(next)));
        if(Arrays.equals(prior,next))return true;
        put(previous,prior);snapshot(prior);put(data,next);
        return Arrays.equals(next,read(data));
    }
    synchronized boolean applyExplicitNativeRecord(byte[] expected,byte[] next)throws Exception{
        return applyVerifiedForeground(expected,next);
    }
    synchronized boolean readyForExplicitMeal(){return "ready".equals(mode);}
    synchronized void save(JSONObject d) throws Exception {
        require("ready".equals(mode)||"fallback".equals(mode),"记录处于只读模式");
        check(d);
        byte[] raw=d.toString().getBytes(StandardCharsets.UTF_8);
        require(raw.length<=MAX_DOC,"记录过大，请先备份");
        if ("ready".equals(mode) && data.isFile()) {
            byte[] prior=read(data);
            check(new JSONObject(text(prior)));
            if (Arrays.equals(prior,raw)) return; // Keep the last distinct revision.
            put(previous,prior); snapshot(prior);
        }
        put(data,raw); mode="ready";
    }
    private void snapshot(byte[] raw) {
        try {
            File today=new File(snapshots,"data-"+LocalDate.now(RebuiltSync.LEDGER_ZONE).toString().replace("-","")+".json");
            if (!today.exists()) put(today,raw);
            List<String> days=new ArrayList<>();
            for(String n:snapshots.list()) if (n.matches("data-[0-9]{8}[.]json")) days.add(n);
            Collections.sort(days);
            for(int i=0;i<days.size()-30;i++) new File(snapshots,days.get(i)).delete();
        } catch(Exception ignored) { /* Daily snapshots are best effort; the previous revision is not. */ }
    }
    synchronized List<File> localFiles() {
        ArrayList<File> files=new ArrayList<>();
        File[] all=snapshots.listFiles();
        if(all!=null) for (File f:all) if(f.isFile() && SNAP.matcher(f.getName()).matches()) files.add(f);
        Collections.sort(files,(a,b)->Long.compare(b.lastModified(),a.lastModified()));
        return files;
    }
    static String mime(String n) {
        String t=n.substring(n.lastIndexOf('.')+1).toLowerCase(Locale.ROOT);
        return "image/"+("jpg".equals(t)?"jpeg":t);
    }
    File image(String n) throws IOException {
        require(PHOTO_NAME.matcher(n).matches(),"附图名无效");
        return new File(images,n);
    }
    private static byte[] decoded(String raw) throws IOException {
        require(raw.length()>0 && raw.length()<=MAX_IMAGE*4/3,"图片过大或为空");
        byte[] b=Base64.getDecoder().decode(raw);
        require(b.length>0 && b.length<=MAX_IMAGE && Base64.getEncoder().encodeToString(b).equals(raw),"附图编码无效");
        return b;
    }
    synchronized String addImage(String url) throws Exception {
        int comma=url.indexOf(',');
        require(comma>0 && url.substring(0,comma).matches("data:image/(png|jpeg|webp);base64"), "只支持 JPG、PNG、WebP");
        byte[] raw=decoded(url.substring(comma+1));
        String ext=url.substring(11,url.indexOf(';'));
        String name=UUID.randomUUID()+"."+("jpeg".equals(ext)?"jpg":ext);
        put(image(name),raw); return name;
    }
    synchronized String readImage(String n) throws Exception {
        File f=image(n);
        return f.isFile() ? "data:"+mime(n)+";base64,"+Base64.getEncoder().encodeToString(read(f)) : null;
    }
    private Set<String> retained() throws Exception {
        require("ready".equals(mode),"未进入正常模式");
        Set<String> keep=new HashSet<>();
        List<File> files=localFiles(); files.add(data); files.add(previous);
        for (File f:files) if (f.isFile()) keep.addAll(names(check(new JSONObject(text(read(f))))));
        return keep;
    }
    synchronized boolean discard(String n) throws Exception { return !retained().contains(n) && image(n).delete(); }
    synchronized int collectAutomatic(JSONArray used,boolean verifiedOwner) throws Exception {
        return verifiedOwner?collect(used):0;
    }
    synchronized int collect(JSONArray used) throws Exception {
        Set<String> keep=retained();
        for(int i=0;i<used.length();i++) keep.add(used.getString(i));
        int count=0;
        File[] files=images.listFiles();
        if (files!=null) for(File f:files) {
            if(PHOTO_NAME.matcher(f.getName()).matches() && !keep.contains(f.getName()) &&
                    System.currentTimeMillis()-f.lastModified()>3600000L && f.delete()) count++;
        }
        return count;
    }
    static long estimate(long current, String n, long photoSize) throws IOException {
        require(photoSize>0 && photoSize<=MAX_IMAGE, "附图无法备份，请确认图片完好且不大于 12 MiB");
        long next=current+8L+n.length()+4L*((photoSize+2L)/3L);
        require(next<=MAX_DOC,"完整备份超出手机 40 MiB 上限。记录未删除，可先导出 CSV。");
        return next;
    }
    synchronized JSONObject exportReady() throws Exception {
        JSONObject d=check(new JSONObject(text(read(data))));
        long size=64L+d.toString().getBytes(StandardCharsets.UTF_8).length;
        require(size<=MAX_DOC,"记录超过 40 MiB，无法生成可恢复的备份");
        for (String n:names(d)) {
            File f=image(n); require(f.isFile(),"缺少附图，备份未写入："+n);
            size=estimate(size,n,f.length());
        }
        return d;
    }
    /** Stream image payloads rather than concatenating a second copy of the whole photo album in memory. */
    synchronized void exportBundle(OutputStream out) throws Exception {
        JSONObject d=exportReady();
        Set<String> photos=names(d);
        out.write(("{\"format\":\"Lean-backup-1\",\"data\":"+d.toString()+",\"photos\":{").getBytes(StandardCharsets.UTF_8));
        boolean first=true;
        for(String n:photos) {
            out.write(((first?"":",")+"\""+n+"\":\"").getBytes(StandardCharsets.UTF_8));
            out.write(Base64.getEncoder().encode(read(image(n)))); out.write('"'); first=false;
        }
        out.write('}'); out.write('}'); out.flush();
    }
    static final String EMPTY_RESTORE = "这份备份没有记录，不能覆盖手机里的已有记录。";
    static final String[] LOGS={"meals","exercises","weights","feed"};
    private static final Pattern CONTENT=Pattern.compile("[^\\s\\p{Z}]");
    private static boolean filled(JSONObject row,String key) {
        Object value=row.opt(key);
        return value instanceof String && CONTENT.matcher((String)value).find();
    }
    // A day, UUID, template, or calorie budget alone is not a log. Older entries may omit names.
    static boolean isLog(String table,JSONObject r,Set<String> absent) {
        if ("weights".equals(table)) return r.optDouble("kg",0)>0;
        boolean post="feed".equals(table);
        String field=post?"img":"photo";
        if (filled(r,field) && !absent.contains(r.optString(field))) return true;
        if (post) return filled(r,"text");
        if (filled(r,"name") || r.optDouble("kcal",0)>0) return true;
        if ("exercises".equals(table)) return r.optDouble("minutes",0)>0 || r.optDouble("qty",0)>0;
        return r.optDouble("grams",0)>0 || r.optDouble("servings",0)>0 || r.optDouble("protein",0)>0 ||
            r.optDouble("fat",0)>0 || r.optDouble("carbs",0)>0;
    }
    static int countLogs(JSONObject doc,Set<String> absent) throws Exception {
        int count=0;
        for (String table:LOGS) {
            JSONArray rows=doc.optJSONArray(table);
            if (rows!=null) for (int i=0;i<rows.length();i++) if (isLog(table,rows.getJSONObject(i),absent)) count++;
        }
        return count;
    }
    // Never infer "no local records" from an unreadable journal. Only a nonempty backup
    // may recover a damaged store; save/restore keep the original protected snapshot.
    private JSONObject currentJournal() throws Exception {
        if ("recovery".equals(mode)) return new JSONObject();
        require("ready".equals(mode)||"fallback".equals(mode),"请先重新打开 Lean");
        if ("fallback".equals(mode)) return check(new JSONObject(text(read(previous))));
        if (data.isFile()) return check(new JSONObject(text(read(data))));
        require(!previous.exists() && !data.exists(),"无法读取本地记录");
        return new JSONObject();
    }
    private boolean protectCurrent() {
        if ("recovery".equals(mode)) return true;
        try { return countLogs(currentJournal(),Collections.emptySet())>0; }
        catch (Exception unreadable) { return true; }
    }
    private static String digest(byte[] raw) throws Exception {
        byte[] hash=java.security.MessageDigest.getInstance("SHA-256").digest(raw);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(hash);
    }
    private static String canonical(Object x) throws Exception {
        if (x instanceof JSONObject) {
            JSONObject o=(JSONObject)x;
            TreeSet<String> keys=new TreeSet<>();
            for (Iterator<String> it=o.keys();it.hasNext();) keys.add(it.next());
            StringBuilder b=new StringBuilder("{");
            for (String k:keys) b.append(JSONObject.quote(k)).append(':').append(canonical(o.get(k))).append(',');
            return b.append('}').toString();
        }
        if (x instanceof JSONArray) {
            JSONArray a=(JSONArray)x;
            StringBuilder b=new StringBuilder("[");
            for (int i=0;i<a.length();i++) b.append(canonical(a.get(i))).append(',');
            return b.append(']').toString();
        }
        if (x instanceof String) return JSONObject.quote((String)x);
        if (x instanceof Number) return JSONObject.numberToString((Number)x);
        return String.valueOf(x);
    }
    // For an id-less legacy row use content + occurrence within each side. Importing
    // the same file twice keeps two deliberate identical meals as two, not four.
    private static String rowId(JSONObject row,Map<String,Integer> seen) throws Exception {
        if (filled(row,"id") || row.opt("id") instanceof Number) return row.get("id").toString();
        JSONObject fields=new JSONObject();
        for (Iterator<String> it=row.keys();it.hasNext();) {
            String k=it.next(); if (!"id".equals(k)) fields.put(k,row.get(k));
        }
        String hash=digest(canonical(fields).getBytes(StandardCharsets.UTF_8));
        int n=seen.getOrDefault(hash,0)+1;
        seen.put(hash,n);
        return "legacy-"+hash+"-"+n;
    }
    // A first import follows saveNow(), which writes a full default profile even
    // when the user has never entered anything. A deliberate local edit always wins.
    private static boolean defaultProfile(JSONObject p) throws Exception {
        if (p==null) return true;
        JSONObject defaults=new JSONObject("{\"sex\":\"male\",\"age\":25,\"height\":175,\"activity\":1.375,\"tdeeOverride\":null,\"deficit\":500,\"exerciseCredit\":0.8,\"proTarget\":null,\"carbTarget\":150,\"carbRange\":25,\"kcalFuzz\":100,\"kcalLow\":70,\"targetWeight\":null}");
        for (Iterator<String> it=p.keys();it.hasNext();) {
            String k=it.next();
            if (!defaults.has(k) || !canonical(defaults.get(k)).equals(canonical(p.get(k)))) return false;
        }
        return true;
    }
    private static void fillMissing(JSONObject dest,JSONObject source) throws Exception {
        for (Iterator<String> it=source.keys();it.hasNext();) {
            String key=it.next(); if (!dest.has(key)) dest.put(key,source.get(key));
        }
    }
    // A name in a local record is reserved even if the image file has gone
    // missing. A single stable owner lets the same backup repair that file.
    // Distinct owners (or no stable ID) make repair ambiguous: keep it missing.
    private static void photoOwners(JSONObject doc,Map<String,String> owners) throws Exception {
        for (String table:PHOTO_TABLES) {
            JSONArray rows=doc.optJSONArray(table);
            if (rows==null) continue;
            String field="feed".equals(table)?"img":"photo";
            for (int i=0;i<rows.length();i++) {
                JSONObject row=rows.getJSONObject(i);
                if (row.isNull(field)) continue;
                String n=row.getString(field);
                if (n.isEmpty() || n.startsWith("data:image/")) continue;
                String owner=filled(row,"id") || row.opt("id") instanceof Number ? table+":"+row.get("id") : "";
                if (owners.containsKey(n) && !owner.equals(owners.get(n))) owner="";
                owners.put(n,owner);
            }
        }
    }
    private Map<String,String> picturePlan(Backup b,JSONObject local) throws Exception {
        Map<String,String> plan=new LinkedHashMap<>();
        if (!b.bundled || b.names.isEmpty()) return plan;
        Map<String,String> owners=new HashMap<>(), incoming=new HashMap<>();
        photoOwners(local,owners); photoOwners(b.data,incoming);
        Set<String> live=new HashSet<>(owners.keySet());
        boolean unknown=!"ready".equals(mode);
        List<File> history=localFiles();
        if (previous.isFile()) history.add(previous);
        for (File f:history) {
            try { photoOwners(check(new JSONObject(text(read(f)))),owners); }
            catch (Exception damaged) { unknown=true; } // Still allow recovery, but never guess a missing owner.
        }
        for (String n:b.names) {
            byte[] bytes=decoded(b.photos.getString(n));
            File file=image(n);
            String dest=n,owner=owners.get(n);
            boolean repair=!unknown && live.contains(n) && owner!=null && !owner.isEmpty() && owner.equals(incoming.get(n));
            boolean collision=file.exists() ? !Arrays.equals(read(file),bytes) : unknown || (owner!=null && !repair);
            if (collision) {
                String stem="merged-"+digest(bytes), ext=n.substring(n.lastIndexOf('.'));
                for (int suffix=0;;suffix++) {
                    dest=stem+(suffix==0?"":"-"+suffix)+ext;
                    if (b.names.contains(dest)) continue;
                    File alt=image(dest);
                    if (alt.exists() ? Arrays.equals(read(alt),bytes) : !owners.containsKey(dest)) break;
                }
            }
            plan.put(n,dest);
        }
        return plan;
    }
    // Charge each referenced image exactly once, including the encoded size of
    // files that do not exist yet. A legacy bare JSON may already have missing
    // attachments; do not invent files or reject a previously supported import.
    private Map<String,String> pendingPhotos(Backup b,Map<String,String> plan,JSONObject doc,int bytes) throws Exception {
        Set<String> used=names(doc);
        Map<String,String> pending=new LinkedHashMap<>();
        for (Map.Entry<String,String> e:plan.entrySet()) {
            String dest=e.getValue();
            if (used.contains(dest) && !image(dest).exists()) pending.put(dest,e.getKey());
        }
        long total=64L+bytes;
        String error="合并后的完整备份会超过 40 MiB，未修改记录";
        require(total<=MAX_DOC,error);
        for (String n:used) {
            long size;
            if (pending.containsKey(n)) {
                String encoded=b.photos.getString(pending.get(n)); // Strict base64 already checked in picturePlan.
                size=encoded.length()/4L*3L-(encoded.endsWith("==")?2:encoded.endsWith("=")?1:0);
            } else {
                File file=image(n);
                if (!file.isFile()) continue;
                size=file.length();
            }
            require(size>0 && size<=MAX_IMAGE,"附图无法备份，请确认图片完好且不大于 12 MiB");
            try { total=estimate(total,n,size); }
            catch (IOException tooLarge) { throw new IOException(error); }
        }
        return pending;
    }

    // Only these derived values can be imported as a target. Never copy profile
    // text or arbitrary extra fields into the time series. Keep invalid change
    // points as unknown, rather than extending the previous target over a gap.
    private static JSONObject goalValues(JSONObject row) throws Exception {
        if (row==null) return null;
        JSONObject out=new JSONObject();
        for (String k:new String[]{"baseline","deficit","exerciseCredit","kcalFuzz","kcalLow"}) {
            if (!(row.opt(k) instanceof Number)) return null;
            double n=row.getDouble(k);
            if (!Double.isFinite(n) || Math.abs(n)>9007199254740991d || (n<0 && !"deficit".equals(k)) ||
                ("exerciseCredit".equals(k) && n>1) || ("kcalLow".equals(k) && n>100)) return null;
            out.put(k,row.get(k));
        }
        return out;
    }
    private static boolean goalDate(String key) {
        if (!key.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) return false;
        try { LocalDate.parse(key); return true; }
        catch (java.time.DateTimeException badDate) { return false; }
    }
    private static void mergeGoals(JSONObject local,JSONObject source,boolean pristine) throws Exception {
        if (!source.has("goalHistory")) return;
        JSONObject history=local.optJSONObject("goalHistory"), other=source.optJSONObject("goalHistory");
        if (history==null) {
            if (local.has("goalHistory")) return;
            history=new JSONObject();
            local.put("goalHistory",history); // Also block the generic metadata copy below.
        }
        if (other==null) return;
        String today=LocalDate.now(RebuiltSync.LEDGER_ZONE).toString(), first=today;
        for (Iterator<String> it=history.keys();it.hasNext();) {
            String day=it.next();
            if (goalDate(day) && day.compareTo(first)<0) first=day;
        }
        // A sparse marker owns the whole subsequent interval. Inserting even
        // a non-colliding key inside it would silently change local past days.
        boolean fresh=pristine && first.equals(today);
        for (Iterator<String> it=other.keys();it.hasNext();) {
            String day=it.next();
            if (!goalDate(day) || day.compareTo(first)>0 || (!fresh && day.equals(first))) continue;
            JSONObject goal=goalValues(other.optJSONObject(day));
            if (goal!=null) history.put(day,goal);
            else if (!history.has(day)) history.put(day,JSONObject.NULL);
        }
    }
    private static JSONObject merge(JSONObject local,Backup b,Map<String,String> plan) throws Exception {
        boolean pristine=countLogs(local,Collections.emptySet())==0 && defaultProfile(local.optJSONObject("profile"));
        if (pristine && b.data.optJSONObject("profile")!=null) local.put("profile",b.data.getJSONObject("profile"));
        else if (!local.has("profile") && !pristine) local.put("profile",new JSONObject());
        for (String table:TABLES) {
            JSONArray other=b.data.optJSONArray(table);
            if (other==null) continue;
            JSONArray rows=local.optJSONArray(table);
            if (rows==null) { rows=new JSONArray(); local.put(table,rows); }
            boolean weight="weights".equals(table), custom=table.startsWith("custom");
            Set<String> ids=new HashSet<>(), names=new HashSet<>();
            Map<String,Integer> occurrences=new HashMap<>(), emptyWeight=new HashMap<>();
            for (int i=0;i<rows.length();i++) {
                JSONObject r=rows.getJSONObject(i);
                if (weight) {
                    String date=r.getString("date");
                    if (r.optDouble("kg",0)>0) ids.add(date);
                    else emptyWeight.putIfAbsent(date,i);
                    continue;
                }
                ids.add(rowId(r,occurrences));
                if (custom) names.add(r.getString("n").trim());
            }
            occurrences.clear();
            for (int i=0;i<other.length();i++) {
                JSONObject r=other.getJSONObject(i);
                if (custom ? !filled(r,"n") : !isLog(table,r,b.absent)) continue;
                if (weight) {
                    String date=r.getString("date");
                    if (ids.add(date)) {
                        // The UI reads the first matching day. Fill a placeholder
                        // in place, or it would hide the newly imported weight.
                        Integer slot=emptyWeight.get(date);
                        if (slot==null) rows.put(r); else rows.put(slot,r);
                    }
                    continue;
                }
                if (custom && names.contains(r.getString("n").trim())) continue;
                String field="feed".equals(table)?"img":"photo", original=r.optString(field,"");
                String renamed=plan.get(original);
                boolean legacy=!filled(r,"id") && !(r.opt("id") instanceof Number);
                if (legacy || (renamed!=null && !renamed.equals(original))) {
                    JSONObject copy=new JSONObject(); fillMissing(copy,r); r=copy;
                    if (renamed!=null) r.put(field,renamed);
                }
                String id=rowId(r,occurrences);
                if (!ids.add(id)) continue;
                if (legacy) r.put("id",id);
                if (custom) names.add(r.getString("n").trim());
                rows.put(r);
            }
            if ("feed".equals(table)) {
                List<JSONObject> posts=new ArrayList<>();
                for (int i=0;i<rows.length();i++) posts.add(rows.getJSONObject(i));
                Collections.sort(posts,(a,c)->Long.compare(c.optLong("ts",0),a.optLong("ts",0)));
                local.put(table,new JSONArray(posts));
            }
        }
        JSONArray favorites=local.optJSONArray("favorites"), incoming=b.data.optJSONArray("favorites");
        if (favorites!=null && incoming!=null) {
            Set<String> saved=new HashSet<>();
            for (int i=0;i<favorites.length();i++) saved.add(favorites.getString(i));
            for (int i=0;i<incoming.length();i++) if (saved.add(incoming.getString(i))) favorites.put(incoming.getString(i));
        }
        if (local.has("tipByDate") && b.data.has("tipByDate")) fillMissing(local.getJSONObject("tipByDate"),b.data.getJSONObject("tipByDate"));
        mergeGoals(local,b.data,pristine);
        fillMissing(local,b.data);
        return check(local);
    }

    static final class Backup {
        JSONObject data, photos;
        final Set<String> names;
        final boolean bundled;
        final int records,missing;
        final boolean blocked;
        final Set<String> absent=new HashSet<>();
        Backup(JSONObject raw, Journal store) throws Exception {
            bundled="Lean-backup-1".equals(raw.optString("format"));
            data=check(bundled?raw.getJSONObject("data"):raw);
            names=names(data);
            photos=bundled?raw.optJSONObject("photos"):null;
            for(String n:names) if (bundled ? photos==null || !(photos.opt(n) instanceof String) || photos.optString(n).isEmpty() : !store.image(n).isFile()) absent.add(n);
            missing=absent.size();
            records=countLogs(data,absent);
            blocked=records==0 && store.protectCurrent();
        }
        JSONObject info() throws Exception {
            if (blocked) return new JSONObject().put("ok",false).put("error",EMPTY_RESTORE);
            return new JSONObject().put("ok",true).put("records",records).put("photos",names.size()).put("missing",missing).put("incomplete",bundled && missing!=0);
        }
    }
    synchronized Backup inspect(InputStream input) throws Exception {
        return new Backup(new JSONObject(text(read(input,MAX_DOC))),this);
    }
    synchronized void restore(Backup b) throws Exception {
        require(!"upgrade".equals(mode),"请先更新 Lean");
        require(!b.bundled || b.missing==0,"备份内附图不完整");
        // The UI may have saved new records after preview. Read again under the same
        // lock used by save(), before writing photos, making snapshots, or replacing data.
        JSONObject local=currentJournal();
        require(b.records>0 || (!"recovery".equals(mode) && countLogs(local,Collections.emptySet())==0),EMPTY_RESTORE);
        Map<String,String> plan=picturePlan(b,local);
        JSONObject combined=merge(local,b,plan);
        byte[] encoded=combined.toString().getBytes(StandardCharsets.UTF_8);
        Map<String,String> pending=pendingPhotos(b,plan,combined,encoded.length);
        byte[] raw=data.exists()?read(data):null;
        if ("ready".equals(mode) && pending.isEmpty() && Arrays.equals(raw,encoded)) {
            mode="restored"; // The renderer reloads even when the merge made no change.
            return;
        }
        List<File> added=new ArrayList<>();
        try {
            for (Map.Entry<String,String> e:pending.entrySet()) {
                File dest=image(e.getKey());
                put(dest,decoded(b.photos.getString(e.getValue())));
                added.add(dest);
            }
            if (raw!=null) {
                long stamp=System.currentTimeMillis();
                File snap;
                do { snap=new File(snapshots,"data-before-restore-"+(stamp++)+".json"); } while (snap.exists());
                put(snap,raw);
                if ("ready".equals(mode)) put(previous,raw);
            }
            put(data,encoded);
        } catch (Exception failure) {
            // Nothing here was referenced by an existing file. Never remove an old image.
            for (File f:added) f.delete();
            throw failure;
        }
        mode="restored"; // Prevent stale lifecycle saves until the renderer reloads.
    }
}

