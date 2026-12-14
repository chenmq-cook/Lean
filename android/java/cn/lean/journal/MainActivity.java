package cn.lean.journal;

import android.annotation.SuppressLint;
import android.app.*;
import android.content.*;
import android.database.Cursor;
import android.net.Uri;
import android.os.*;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import android.view.*;
import android.webkit.*;
import android.widget.FrameLayout;

import org.json.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.*;

/** Only serves our bundled renderer; no network permission, no externally navigable WebView. */
public final class MainActivity extends Activity {
    static final String HOME = "https://appassets.androidplatform.net/renderer/index.html";
    static final int PHOTO=11,PICK=12,DIR=13,CSV=14,COPY=15;
    private final ExecutorService jobs=Executors.newSingleThreadExecutor();
    private final Map<String,Uri> choices=new HashMap<>();
    private final Map<String,File> localChoices=new HashMap<>();
    private Journal journal;
    private WebView web;
    private SharedPreferences prefs;
    private ValueCallback<Uri[]> photo;
    private int jobId = -1;
    private String csv;
    private volatile boolean gone;
    private Journal.Backup inspected;
    private String inspectedToken;

    @SuppressLint("SetJavaScriptEnabled")
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        prefs=getSharedPreferences("lean",MODE_PRIVATE);
        try { journal=new Journal(new File(getFilesDir(),"journal")); }
        catch (Exception e) {
            new AlertDialog.Builder(this).setTitle("Lean").setMessage("无法打开手机存储。检查可用空间后重试。")
                .setPositiveButton("关闭",(dialog,which)->finish()).setCancelable(false).show(); return;
        }
        boolean night=(getResources().getConfiguration().uiMode & 48)==32;
        int surface=night?0xff111d18:0xfff5f7f3;
        // API 30+ has edge-to-edge insets. Match the area underneath the gesture bar to our tabs.
        FrameLayout root=new FrameLayout(this) {
            final android.graphics.Paint bar=new android.graphics.Paint();
            @Override protected void onDraw(android.graphics.Canvas c) {
                super.onDraw(c);
                if (getPaddingBottom()>0) {
                    bar.setColor(night?0xff1b2b23:0xffffffff);
                    c.drawRect(0,getHeight()-getPaddingBottom(),getWidth(),getHeight(),bar);
                }
            }
        };
        root.setWillNotDraw(false);
        if (Build.VERSION.SDK_INT==26 && !night) {
            View decor=getWindow().getDecorView();
            decor.setSystemUiVisibility(decor.getSystemUiVisibility()|View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        }
        root.setBackgroundColor(surface);
        web=new WebView(this);
        web.setBackgroundColor(surface);
        root.addView(web, new FrameLayout.LayoutParams(-1,-1));
        if(Build.VERSION.SDK_INT>=30) fit(root);
        setContentView(root);
        WebSettings s=web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(true); // Only user-selected image URIs are handed to file inputs.
        s.setAllowFileAccessFromFileURLs(false); s.setAllowUniversalAccessFromFileURLs(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        s.setSupportMultipleWindows(false);
        s.setTextZoom(100);
        s.setCacheMode(WebSettings.LOAD_NO_CACHE);
        s.setJavaScriptCanOpenWindowsAutomatically(false);
        web.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView v,WebResourceRequest req) { return !HOME.equals(req.getUrl().toString()); }
            @Override public WebResourceResponse shouldInterceptRequest(WebView v,WebResourceRequest req) {
                Uri u=req.getUrl();
                if ("https".equals(u.getScheme()) && "appassets.androidplatform.net".equals(u.getAuthority()) && "GET".equals(req.getMethod())) {
                    String path=u.getPath();
                    if (path!=null && path.matches("/(?:renderer/(?:index[.]html|(?:app|mobile|tips|android|picker|birthday|goals)[.]js|(?:mobile|style|picker|birthday)[.]css)|assets/lean-avocado[.]png)")) {
                        String type=path.endsWith(".html")?"text/html":path.endsWith(".css")?"text/css":path.endsWith(".js")?"application/javascript":"image/png";
                        try { return new WebResourceResponse(type,type.startsWith("image")?null:"UTF-8",getAssets().open(path.substring(1))); }
                        catch(Exception ignored){}
                    }
                }
                return new WebResourceResponse("text/plain","UTF-8",403,"Blocked",Collections.emptyMap(),new ByteArrayInputStream(new byte[0]));
            }
            @Override public void onReceivedError(WebView v,WebResourceRequest req,WebResourceError error) {
                if(req.isForMainFrame() && !gone) new AlertDialog.Builder(MainActivity.this).setTitle("无法加载 Lean")
                    .setMessage("请检查 Android 系统 WebView 是否可用。").setPositiveButton("重试",(dialog,which)->v.loadUrl(HOME)).show();
            }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override public boolean onShowFileChooser(WebView v,ValueCallback<Uri[]> out,FileChooserParams opts) {
                if(photo!=null || jobId!=-1) { out.onReceiveValue(null); return true; }
                photo=out;
                Intent i=new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("image/*").addCategory(Intent.CATEGORY_OPENABLE);
                i.putExtra(Intent.EXTRA_MIME_TYPES,new String[]{"image/jpeg","image/png","image/webp"});
                try { startActivityForResult(i,PHOTO); } catch(Exception e) { photo=null; out.onReceiveValue(null); }
                return true;
            }
            @Override public boolean onJsConfirm(WebView v,String url,String msg,JsResult result) {
                if(!HOME.equals(url)||gone) { result.cancel(); return true; }
                new AlertDialog.Builder(MainActivity.this).setTitle("Lean").setMessage(msg)
                    .setPositiveButton("确认",(d,w)->result.confirm()).setNegativeButton("取消",(d,w)->result.cancel())
                    .setOnCancelListener(d->result.cancel()).show();
                return true;
            }
        });
        web.addJavascriptInterface(new Adapter(),"LeanAndroid");
        web.loadUrl(HOME);
    }
    @android.annotation.TargetApi(30)
    private void fit(FrameLayout root) {
        getWindow().setDecorFitsSystemWindows(false);
        root.setOnApplyWindowInsetsListener((v,wi)->{
            android.graphics.Insets i=wi.getInsets(WindowInsets.Type.systemBars()|WindowInsets.Type.displayCutout()|WindowInsets.Type.ime());
            v.setPadding(i.left,i.top,i.right,i.bottom);
            return WindowInsets.CONSUMED;
        });
    }
    private void js(String script) {
        runOnUiThread(()->{ if(!gone && web!=null) web.evaluateJavascript(script,null); });
    }
    @Override protected void onPause() {
        if (web!=null) js("window.leanFlush && window.leanFlush()");
        super.onPause();
    }
    @Override public void onBackPressed() {
        if(web==null) { finish(); return; }
        web.evaluateJavascript("!!(window.leanBack && window.leanBack())", r -> {
            if(!"true".equals(r) && !gone) {
                js("window.leanFlush && window.leanFlush()");
                moveTaskToBack(true);
            }
        });
    }
    @Override protected void onDestroy() {
        gone=true; jobs.shutdown();
        if(photo!=null) { photo.onReceiveValue(null); photo=null; }
        if(web!=null){ web.removeJavascriptInterface("LeanAndroid"); ((ViewGroup)web.getParent()).removeView(web); web.destroy(); web=null; }
        super.onDestroy();
    }
    static JSONObject ok() throws Exception { return new JSONObject().put("ok",true); }
    static String reply(Object value) throws Exception { return ok().put("value",value==null?JSONObject.NULL:value).toString(); }
    static String fail(Exception e) {
        String msg=e.getMessage();
        if(e instanceof JSONException || e instanceof IllegalArgumentException) msg="文件格式有误，请选择有效的 Lean 记录。";
        if(e instanceof SecurityException) msg="文件访问授权失效，请重新选择文件夹。";
        if(msg==null || msg.isEmpty() || msg.length()>150) msg="读写失败，请检查文件和可用空间。";
        return "{\"ok\":false,\"error\":"+ JSONObject.quote(msg)+"}";
    }
    private void answer(int id,String response) {
        if(!gone) js("window.leanResult && window.leanResult("+id+","+response+")");
    }
    private String asset(String p) throws Exception { return Journal.text(Journal.read(getAssets().open(p),4*1024*1024)); }
    public final class Adapter {
        @JavascriptInterface public String call(String op,String args) {
            try {
                JSONArray a=new JSONArray(args);
                switch(op) {
                    case "loadData": return reply(journal.load());
                    case "canAutoSaveGoals": return reply(journal.canAutoSaveGoals());
                    case "saveData": journal.save(a.getJSONObject(0)); return reply(true);
                    case "loadFoods": return "{\"ok\":true,\"value\":"+asset("data/foods.json")+"}";
                    case "loadExercises": return "{\"ok\":true,\"value\":"+asset("data/exercises.json")+"}";
                    case "addImage": return reply(ok().put("file",journal.addImage(a.getString(0))));
                    case "readImage": return reply(journal.readImage(a.getString(0)));
                    case "deleteImage": return reply(journal.discard(a.getString(0)));
                    case "about":
                        String note="Lean · 1.5.17 Android 公开版\n记录保存在当前手机的应用私有目录，备份与导出使用系统文件选择器。\n\n"+asset("NOTICE.md")+"\n\n"+asset("LICENSE");
                        runOnUiThread(()->{ if(!gone) new AlertDialog.Builder(MainActivity.this).setTitle("许可与数据来源").setMessage(note).setPositiveButton("关闭",null).show(); });
                        return reply(true);
                    default: throw new IOException("不支持的操作");
                }
            } catch(Exception e) { return fail(e); }
        }
        @JavascriptInterface public void request(int id,String op,String args) {
            if (gone) return;
            jobs.execute(()->{
                try {
                    JSONArray a=new JSONArray(args);
                    Object val;
                    switch(op) {
                        case "backupInfo": val=info(); break;
                        case "listBackups": val=listBackups(); break;
                        case "collectImages": val=ok().put("removed",journal.collect(a.getJSONArray(0))); break;
                        case "inspectBackup":
                            inspected=null; inspectedToken=null;
                            String key=a.getString(0);
                            InputStream in;
                            if (localChoices.containsKey(key)) in=new FileInputStream(localChoices.get(key));
                            else if(choices.containsKey(key)) in=getContentResolver().openInputStream(choices.get(key));
                            else throw new IOException("请从备份列表选择文件");
                            inspected=journal.inspect(in); inspectedToken=key; val=inspected.info(); break;
                        case "restoreBackup":
                            Journal.require(inspected!=null && a.getString(0).equals(inspectedToken),"请重新检查备份");
                            journal.restore(inspected); inspected=null; inspectedToken=null;
                            val=ok(); break;
                        case "chooseBackupDir": openPicker(id,DIR,null); return;
                        case "pickBackup": openPicker(id,PICK,null); return;
                        case "exportCsv": openPicker(id,CSV,a.getString(0)); return;
                        case "backupNow":
                            journal.exportReady();
                            Uri tree=tree();
                            if(tree==null || !info().optBoolean("valid")) { openPicker(id,COPY,null); return; }
                            val=exportToFolder(tree); break;
                        default: throw new IOException("不支持的操作");
                    }
                    answer(id,reply(val));
                } catch(Exception e) { answer(id,fail(e)); }
            });
        }
    }
    private Uri tree() { String uri=prefs.getString("tree",""); return uri.isEmpty()?null:Uri.parse(uri); }
    static Uri root(Uri t) { return DocumentsContract.buildDocumentUriUsingTree(t,DocumentsContract.getTreeDocumentId(t)); }
    private JSONObject info() throws Exception {
        Uri t=tree(); JSONObject out=new JSONObject().put("dir",t==null?"":"已选择的备份目录").put("valid",false);
        if(t==null) return out;
        try(Cursor c=getContentResolver().query(root(t), new String[]{Document.COLUMN_DISPLAY_NAME,Document.COLUMN_FLAGS},null,null,null)) {
            if(c!=null && c.moveToFirst()) out.put("dir",c.getString(0)).put("valid",(c.getInt(1)&Document.FLAG_DIR_SUPPORTS_CREATE)!=0);
        } catch(Exception ignored) { }
        return out;
    }
    private JSONObject listBackups() throws Exception {
        localChoices.clear();
        choices.keySet().removeIf(k -> !k.startsWith("picked:"));
        JSONArray items=new JSONArray();
        Uri t=tree();
        if(t!=null) {
            TreeMap<String,Uri> sorted=new TreeMap<>(Collections.reverseOrder());
            Uri child=DocumentsContract.buildChildDocumentsUriUsingTree(t,DocumentsContract.getTreeDocumentId(t));
            try (Cursor c=getContentResolver().query(child,new String[]{Document.COLUMN_DOCUMENT_ID,Document.COLUMN_DISPLAY_NAME},null,null,null)) {
                while(c!=null && c.moveToNext()) {
                    String n=c.getString(1);
                    if(n!=null && n.matches("lean-backup-[0-9]{4}-[0-9]{2}-[0-9]{2}.*[.]json"))
                        sorted.put(n,DocumentsContract.buildDocumentUriUsingTree(t,c.getString(0)));
                }
            } catch(Exception ignored) { /* Local snapshots stay accessible if an external provider is offline. */ }
            for(Map.Entry<String,Uri> e:sorted.entrySet()) {
                String k=UUID.randomUUID().toString();
                choices.put(k,e.getValue());
                items.put(new JSONObject().put("name",e.getKey()).put("path",k));
            }
        }
        for(File f:journal.localFiles()) {
            String k=UUID.randomUUID().toString();
            localChoices.put(k,f);
            items.put(new JSONObject().put("name",f.getName()).put("path",k).put("local",true));
        }
        return ok().put("files",items);
    }
    String backupName() {
        return "lean-backup-"+LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd-HHmmss",Locale.ROOT))+".json";
    }
    private JSONObject exportToFolder(Uri t) throws Exception {
        // Create a fresh document; never truncate a previous backup on a failed write.
        Uri dest=DocumentsContract.createDocument(getContentResolver(),root(t),"application/json",backupName());
        Journal.require(dest!=null,"文件夹不允许写入，请重新选择。");
        return export(dest);
    }
    private JSONObject export(Uri dest) throws Exception {
        journal.exportReady();
        try(OutputStream out=getContentResolver().openOutputStream(dest,"wt")) {
            Journal.require(out!=null,"无法写入选定位置"); journal.exportBundle(out);
        }
        return ok();
    }
    private void openPicker(int id,int kind,String payload) {
        runOnUiThread(()->{
            if(gone) return;
            if (jobId!=-1 || photo!=null) { answer(id,fail(new IOException("请先完成上一次文件选择"))); return; }
            jobId=id; csv=payload;
            try {
                Intent i;
                if (kind==DIR) i=new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION|Intent.FLAG_GRANT_READ_URI_PERMISSION|Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                else if(kind==PICK) i=new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*");
                else i=new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                    .setType(kind==CSV?"text/csv":"application/json")
                    .putExtra(Intent.EXTRA_TITLE,kind==CSV?"lean-"+LocalDate.now()+".csv":backupName());
                startActivityForResult(i,kind);
            } catch(Exception ex) { jobId=-1; csv=null; answer(id,fail(ex)); }
        });
    }
    @Override protected void onActivityResult(int kind,int result,Intent data) {
        super.onActivityResult(kind,result,data);
        Uri uri=result==RESULT_OK && data!=null ? data.getData() : null;
        boolean valid=uri!=null && "content".equals(uri.getScheme());
        if(kind==PHOTO) {
            ValueCallback<Uri[]> cb=photo; photo=null;
            if(cb!=null) cb.onReceiveValue(valid ? new Uri[]{uri}:null);
            return;
        }
        int id=jobId; jobId=-1; String payload=csv; csv=null;
        if (id==-1 || gone) return;
        jobs.execute(()->{
            try {
                Object val;
                if (!valid) val=(kind==DIR || kind==COPY)? new JSONObject().put("ok",false).put("canceled",true):JSONObject.NULL;
                else if(kind==DIR) {
                    int flags=data.getFlags() & (Intent.FLAG_GRANT_READ_URI_PERMISSION|Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                    getContentResolver().takePersistableUriPermission(uri,flags);
                    Uri old=tree(); prefs.edit().putString("tree",uri.toString()).apply();
                    if(old!=null && !old.equals(uri)) {
                        try { getContentResolver().releasePersistableUriPermission(old,Intent.FLAG_GRANT_READ_URI_PERMISSION|Intent.FLAG_GRANT_WRITE_URI_PERMISSION); } catch(Exception ignored){}
                    }
                    val=ok();
                } else if(kind==PICK) {
                    choices.keySet().removeIf(k->k.startsWith("picked:"));
                    String key="picked:"+UUID.randomUUID(); choices.put(key,uri); val=key;
                } else if(kind==CSV) {
                    try(OutputStream out=getContentResolver().openOutputStream(uri,"wt")) {
                        Journal.require(out!=null,"无法写入选定文件");
                        out.write(("\ufeff"+payload).getBytes(StandardCharsets.UTF_8)); out.flush();
                    }
                    val="所选位置";
                } else val=export(uri);
                answer(id,reply(val));
            } catch(Exception e) { answer(id,fail(e)); }
        });
    }
}
