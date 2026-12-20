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

/** The WebView serves bundled UI only. Native verified HTTPS is isolated from renderer requests. */
public final class MainActivity extends Activity {
    private LedgerScreen screen;
    private boolean resumed;

    @Override public void onCreate(Bundle state){
        super.onCreate(state);
        screen=new LedgerScreen();
        screen.open();
    }
    @Override protected void onResume(){
        super.onResume();
        resumed=true;
        screen.resume();
    }
    @Override protected void onPause(){
        resumed=false;
        screen.pause();
        super.onPause();
    }
    @Override public void onBackPressed(){screen.back();}
    @Override protected void onDestroy(){
        screen.close();
        super.onDestroy();
    }
    @Override protected void onActivityResult(int kind,int result,Intent data){
        super.onActivityResult(kind,result,data);
        screen.activityResult(kind,result,data);
    }

    private static final List<String> FIXTURE_EDITOR_KINDS=NativeProfileFields.nativeKinds();

    // Isolated source candidate: without a reviewed native account transport,
    // fail closed. No URL, token, password or network permission is compiled in.
    private static final RebuiltSync.Wire NO_WIRE=new RebuiltSync.Wire() {
        public RebuiltSync.Identity me(String unused)throws IOException{throw new IOException("offline only");}
        public RebuiltSync.Snapshot get(String unused)throws IOException{throw new IOException("offline only");}
        public RebuiltSync.PatchResult patch(String unused,long rev,Map<String,Object> fields)throws IOException{throw new IOException("offline only");}
    };
    private static final Set<String> UI_ASSETS=Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
        "/renderer/index.html","/renderer/android.js","/renderer/tips.js","/renderer/picker.js",
        "/renderer/birthday.js","/renderer/goals.js","/renderer/lean-sync-core.js",
        "/renderer/lean-account-ui.js","/renderer/account.js","/renderer/app.js","/renderer/mobile.js",
        "/renderer/style.css","/renderer/mobile.css","/renderer/picker.css","/renderer/birthday.css",
        "/renderer/lean-account-ui.css","/assets/lean-avocado.png")));
    static boolean isBundledUiAsset(String path){return path!=null&&UI_ASSETS.contains(path);}


    static JSONObject ok() throws Exception { return new JSONObject().put("ok",true); }
    static String reply(Object value) throws Exception { return ok().put("value",value==null?JSONObject.NULL:value).toString(); }
    static String fail(Exception e) {
        String msg=e.getMessage();
        if(e instanceof JSONException || e instanceof IllegalArgumentException) msg="文件格式有误，请选择有效的 Lean 记录。";
        if(e instanceof SecurityException) msg="文件访问授权失效，请重新选择文件夹。";
        if(msg==null || msg.isEmpty() || msg.length()>150) msg="读写失败，请检查文件和可用空间。";
        return "{\"ok\":false,\"error\":"+ JSONObject.quote(msg)+"}";
    }

    static Uri root(Uri t) { return DocumentsContract.buildDocumentUriUsingTree(t,DocumentsContract.getTreeDocumentId(t)); }

    // All mutable state below belongs to one ledger. Late work captures
    // this instance and can never resolve a path or reply in the next one.
    private final class LedgerScreen {
    private String homeUrl;
    private String assetHost;
    private OwnerCloudArea areas;
    private OwnerCloudArea.Selection selection;
    private OwnerCloudArea.Paths area;
    private File activeMetadata;
    private volatile boolean switching, areaReadFailed,reauthenticate;
    private volatile CloudPrimaryLogin cloudPrimary;
    private volatile String pullState="offline";
    private final java.util.concurrent.atomic.AtomicBoolean accountChanging=new java.util.concurrent.atomic.AtomicBoolean();
    private volatile int verifiedConflictCount;
    private volatile String verifiedConflictState="unknown";
    static final int PHOTO=11,PICK=12,DIR=13,CSV=14,COPY=15;
    private final ExecutorService jobs=Executors.newSingleThreadExecutor();
    private final LocalActionQueue localActions=new LocalActionQueue();
    private final Map<String,Uri> choices=new HashMap<>();
    private final Map<String,File> localChoices=new HashMap<>();
    private Journal journal;
    private RebuiltSync rebuilt;
    private volatile NativeBootstrap isolatedBootstrap;
    private NativeSessionAuthority isolatedAuthority;
    private NativeMealJournal isolatedMeals;
    private NativeFixtureActions fixtureActions;
    private volatile AndroidR1Wiring securityWiring;
    private volatile boolean securityNetworkValidated;
    private FormalConnectivity formalConnectivity; // lifecycle, UI thread
    private NativeAccountSecurityDialog securityDialog; // UI thread only
    private final java.util.concurrent.atomic.AtomicLong fixtureActivityEpoch=new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong fixturePageEpoch=new java.util.concurrent.atomic.AtomicLong();
    private final ForegroundDelivery fixtureDelivery=new ForegroundDelivery();
    private volatile boolean fixturePageNeedsRead;
    private final java.util.concurrent.atomic.AtomicBoolean fixturePrompt=new java.util.concurrent.atomic.AtomicBoolean();
    private volatile boolean fixtureForeground;
    private volatile boolean boundResume;
    private volatile String isolatedStatus="off";
    private android.app.Dialog nativeLoginDialog; // UI thread
    private final java.util.concurrent.atomic.AtomicBoolean loginDialogActive=new java.util.concurrent.atomic.AtomicBoolean();
    // Only an explicit formal manifest gate can enable network composition.
    // No intent, renderer action, test connector, override value or stored preference can enable it.
    private void composeFormalProfile(){
        if(area==null)return;
        try{
            if(!"cn.lean.journal".equals(getPackageName())||
               (getApplicationInfo().flags&android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE)!=0)return;
            android.content.pm.ApplicationInfo local=getPackageManager().getApplicationInfo(getPackageName(),android.content.pm.PackageManager.GET_META_DATA);
            if(local.metaData==null||!local.metaData.getBoolean("cn.lean.journal.FORMAL_SYNC_PROFILE_VERIFIED",false))return;
        }catch(Exception unverified){return;}
        if(journal==null||gone)throw new IllegalStateException("storage not available");
        File privateMeta=activeMetadata;
        java.time.Clock clock=java.time.Clock.systemUTC();
        FormalConnectivity network=new FormalConnectivity(MainActivity.this,this::formalNetworkChanged);
        AndroidR1Wiring wiring=AndroidR1Wiring.production(clock,()->fixtureForeground&&!gone&&!switching&&
            currentZoneMayConnect()&&network.validatedNow(),network::validatedDefaultForCleanup,
            ()->area.cloud&&!accountChanging.get()&&!switching);
        formalConnectivity=network;
        securityWiring=wiring;securityNetworkValidated=false;
        cloudPrimary=new CloudPrimaryLogin(areas,wiring.onlyIsolatedTransport(),wiring,AndroidSessionVault::new,clock,
            AndroidSessionVault::syncAndroidDirectory);
        if(!area.cloud)return; // guest never attaches an outbox, stream, or session to its historical local files.
        isolatedAuthority=wiring.sessionAuthority(new AndroidSessionVault(area),clock);
        isolatedMeals=new NativeMealJournal(journal,privateMeta,AndroidSessionVault::syncAndroidDirectory);
        isolatedBootstrap=new NativeBootstrap(isolatedAuthority,wiring,new JournalFirstPullStore(journal,privateMeta));
        boundResume=true;isolatedStatus="off";
        fixtureActions=new NativeFixtureActions(isolatedBootstrap,isolatedAuthority,wiring,journal,privateMeta,clock,
            AndroidSessionVault::syncAndroidDirectory,fixtureCatalogue(),fixtureFoods());
        fixtureActions.setForegroundSink(this::publishForegroundOffer);
        fixtureActions.setReconnectSink(this::wakeNativeOutbox);
        isolatedFavoriteHost=favoriteEntry==null?null:favoriteHost(fixtureActions,favoriteEntry);
        fixtureDelivery.activate(fixtureActivityEpoch.get(),fixturePageEpoch.get());
    }
    private Set<String> fixtureCatalogue(){
        try{
            JSONArray rows=new JSONArray(asset("data/foods.json"));
            Set<String> names=new HashSet<>();
            for(int i=0;i<rows.length();i++){
                Object n=rows.getJSONObject(i).opt("n");
                if(n instanceof String&&!((String)n).isEmpty())names.add((String)n);
            }
            if(names.isEmpty())throw new IOException("missing bundled food data");
            return names;
        }catch(Exception invalid){throw new IllegalStateException("bundled food catalogue unavailable",invalid);}
    }
    // Packaged catalogue rows in asset order, for native catalog-add value
    // resolution. The renderer locator index refers to this exact order.
    private List<Map<String,Object>> fixtureFoods(){
        try{
            JSONArray rows=new JSONArray(asset("data/foods.json"));
            List<Map<String,Object>> foods=new ArrayList<>();
            for(int i=0;i<rows.length();i++){
                JSONObject row=rows.getJSONObject(i);
                Map<String,Object> food=new LinkedHashMap<>();
                for(String key:new String[]{"n","k","c","f","p","g","u","per"}){
                    Object value=row.opt(key);
                    if(value instanceof String||value instanceof Number||value instanceof Boolean)
                        food.put(key,value);
                }
                foods.add(food);
            }
            if(foods.isEmpty())throw new IOException("missing bundled food data");
            return foods;
        }catch(Exception invalid){throw new IllegalStateException("bundled food catalogue unavailable",invalid);}
    }
    private WebView web;
    private NativeFavoriteHeader favoriteHeader; // UI thread
    private volatile NativeFavoriteHeader.Host isolatedFavoriteHost;
    private NativeFavoriteEntry favoriteEntry;
    private NativeFavoriteHeader.Host favoriteHost(NativeFixtureActions flow,NativeFavoriteEntry catalogue){
        return new NativeFavoriteHeader.Host(){
            private NativeFavoriteEntry.Choice current(int index)throws Exception{
                long activity=fixtureActivityEpoch.get(),page=fixturePageEpoch.get();
                if(flow!=fixtureActions||favoriteHeader==null||fixturePrompt.get()||loginDialogActive.get()||
                   !fixtureCurrent(activity))return null;
                return catalogue.project(index,flow.documentOwner(),flow.meals.restoreEpoch(),activity,page);
            }
            public NativeFavoriteHeader.Choice project(int index){
                try{
                    NativeFavoriteEntry.Choice live=current(index);
                    return live==null?null:new NativeFavoriteHeader.Choice(index,live.key,live,live.selected);
                }catch(Exception unavailable){return null;}
            }
            public boolean stillCurrent(NativeFavoriteHeader.Choice choice){
                if(choice==null||!(choice.nativeBinding instanceof NativeFavoriteEntry.Choice))return false;
                try{
                    NativeFavoriteEntry.Choice live=current(choice.index);
                    return ((NativeFavoriteEntry.Choice)choice.nativeBinding).same(live)&&choice.canonicalName.equals(live.key);
                }catch(Exception unavailable){return false;}
            }
            public void toggleFromNativeStar(NativeFavoriteHeader.Choice choice,Runnable finished){
                if(!stillCurrent(choice)){finished.run();return;}
                final NativeFavoriteEntry.Choice intended=(NativeFavoriteEntry.Choice)choice.nativeBinding;
                final NativeFavoriteHeader widget=favoriteHeader;
                final long activity=fixtureActivityEpoch.get(),page=fixturePageEpoch.get();
                final java.util.function.BooleanSupplier sameWindow=()->flow==fixtureActions&&favoriteHeader==widget&&
                    fixtureCurrent(activity)&&page==fixturePageEpoch.get()&&!loginDialogActive.get();
                final java.util.function.BooleanSupplier open=()->sameWindow.getAsBoolean()&&widget.ownsClick(choice)&&!fixturePrompt.get();
                try{
                    jobs.execute(()->{
                        try{
                            if(!open.getAsBoolean())return;
                            String code=catalogue.performNativeStar(flow,intended,open,sameWindow);
                            if("stale".equals(code))return;
                            if(fixtureCurrent(activity)&&page==fixturePageEpoch.get())js("window.leanNativeFavoriteChanged?.()");
                            if("localPending".equals(code)){
                                try{if(fixtureCurrent(activity)&&page==fixturePageEpoch.get())
                                    publishFixtureNetworkState(activity,backgroundRecordStatus(flow.syncNativeMealOnly(()->fixtureCurrent(activity)&&page==fixturePageEpoch.get())));}
                                catch(Exception unconfirmed){if(fixtureCurrent(activity)&&page==fixturePageEpoch.get())publishFixtureNetworkState(activity,"UNCONFIRMED");}
                            }else if("localSavedUnqueued".equals(code))favoriteNotice(activity,"已加入本机常吃，未确认同步。");
                            else if("localReview".equals(code)||"localPendingReview".equals(code))favoriteNotice(activity,"本机常吃需核对。");
                        }catch(Exception failure){favoriteNotice(activity,"这次未确认，返回详情后再试。");}
                        finally{finished.run();}
                    });
                }catch(java.util.concurrent.RejectedExecutionException unavailable){finished.run();}
            }
        };
    }
    private void favoriteNotice(long activity,String text){
        runOnUiThread(()->{
            if(fixtureCanPresent(activity))android.widget.Toast.makeText(MainActivity.this,text,android.widget.Toast.LENGTH_SHORT).show();
        });
    }
    private SharedPreferences prefs;
    private ValueCallback<Uri[]> photo;
    private int jobId = -1;
    private String csv;
    private volatile boolean gone;
    private Journal.Backup inspected;
    private String inspectedToken;

    @SuppressLint("SetJavaScriptEnabled")
    void open() {
        try {
            areas=new OwnerCloudArea(getFilesDir(),getNoBackupFilesDir(),AndroidSessionVault::syncAndroidDirectory);
            selection=OwnerCloudArea.Selection.guest();
            try{
                OwnerCloudArea.Selection chosen=areas.read();
                try{
                    area=areas.open(chosen,AndroidSessionVault::new,java.time.Clock.systemUTC());selection=chosen;
                    pullState=chosen.cloud?"ready":"offline";
                }catch(OwnerCloudArea.Reauthenticate expired){
                    // Preserve the published generation before making the separate guest area writable.
                    areas.logout(chosen);
                    area=areas.guest();reauthenticate=true;pullState="offline";
                }
            }catch(Exception unavailable){areaReadFailed=true;area=areas.guest();pullState="failed";}
            activeMetadata=area.meta;assetHost=area.host;
            homeUrl="https://"+assetHost+"/renderer/index.html";
            prefs=getSharedPreferences(area.preferences,MODE_PRIVATE);
            journal=new Journal(area.journal);
            if(area.cloud)journal.initializeVacantCloud();
            try{favoriteEntry=new NativeFavoriteEntry(journal,activeMetadata,AndroidSessionVault::syncAndroidDirectory,asset("data/foods.json"));}
            catch(Exception unavailable){favoriteEntry=null;}
            rebuilt=new RebuiltSync(NO_WIRE,new JournalFirstPullStore(journal,activeMetadata),java.time.Clock.systemUTC());
        }
        catch (Exception e) {
            new AlertDialog.Builder(MainActivity.this).setTitle("Lean").setMessage("无法打开手机存储。检查可用空间后重试。")
                .setPositiveButton("关闭",(dialog,which)->finish()).setCancelable(false).show(); return;
        }
        boolean night=(getResources().getConfiguration().uiMode & 48)==32;
        int surface=night?0xff111d18:0xfff5f7f3;
        // API 30+ has edge-to-edge insets. Match the area underneath the gesture bar to our tabs.
        FrameLayout root=new FrameLayout(MainActivity.this) {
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
        web=new WebView(MainActivity.this);
        web.setOnTouchListener((view,ev)->{
            long life=fixtureActivityEpoch.get(),page=fixturePageEpoch.get(),at=ev.getEventTime();
            if(!shortcutReady(life,page)||ev.getPointerCount()!=1||fixturePrompt.get()||
                (ev.getFlags()&MotionEvent.FLAG_WINDOW_IS_OBSCURED)!=0){mealTouch.clear();return false;}
            switch(ev.getActionMasked()){
                case MotionEvent.ACTION_DOWN:mealTouch.down(life,page,at,ev.getX(),ev.getY(),view.getWidth(),view.getHeight(),
                    ViewConfiguration.get(MainActivity.this).getScaledTouchSlop());break;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_MOVE:mealTouch.move(life,page,at,ev.getX(),ev.getY(),
                    ev.getActionMasked()==MotionEvent.ACTION_UP);break;
                default:mealTouch.clear();
            }
            return false;
        });
        web.setBackgroundColor(surface);
        root.addView(web, new FrameLayout.LayoutParams(-1,-1));
        favoriteHeader=new NativeFavoriteHeader(MainActivity.this,root,web,night,(serial,index,done)->{
            if(gone||!fixtureForeground||web==null||!homeUrl.equals(web.getUrl())){done.accept(false);return;}
            web.evaluateJavascript("!!window.leanNativeFavoriteLayoutGuard?.("+serial+","+index+")",
                result->done.accept("true".equals(result)));
        });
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
            @Override public void onPageStarted(WebView v,String url,android.graphics.Bitmap icon){
                super.onPageStarted(v,url,icon);
                if(gone||switching)return;
                final long page=fixturePageEpoch.incrementAndGet();
                if(favoriteHeader!=null)favoriteHeader.resetPage();
                if(cloudPrimary!=null)cloudPrimary.cancel();
                closeLoginDialog();
                invalidateScopedDeleteReviewUi();
                if(isolatedBootstrap!=null)isolatedBootstrap.cancel();
                if(securityDialog!=null)securityDialog.close();
                fixtureDelivery.activate(fixtureActivityEpoch.get(),page);
                if(fixtureActions!=null){fixtureActions.cancelForegroundWindow();fixturePageNeedsRead=true;}
            }
            @Override public boolean shouldOverrideUrlLoading(WebView v,WebResourceRequest req) { return !req.isForMainFrame() || !homeUrl.equals(req.getUrl().toString()); }
            @Override public WebResourceResponse shouldInterceptRequest(WebView v,WebResourceRequest req) {
                Uri u=req.getUrl();
                if ("https".equals(u.getScheme()) && assetHost.equals(u.getAuthority()) && "GET".equals(req.getMethod())) {
                    String path=u.getPath();
                    if (u.getEncodedQuery()==null && u.getEncodedFragment()==null &&
                        isBundledUiAsset(path) && path.equals(u.getEncodedPath()) &&
                        (!"/renderer/index.html".equals(path) || req.isForMainFrame())) {
                        String type=path.endsWith(".html")?"text/html":path.endsWith(".css")?"text/css":path.endsWith(".js")?"application/javascript":"image/png";
                        try { return new WebResourceResponse(type,type.startsWith("image")?null:"UTF-8",getAssets().open(path.substring(1))); }
                        catch(Exception ignored){}
                    }
                }
                return new WebResourceResponse("text/plain","UTF-8",403,"Blocked",Collections.emptyMap(),new ByteArrayInputStream(new byte[0]));
            }
            @Override public void onReceivedError(WebView v,WebResourceRequest req,WebResourceError error) {
                if(req.isForMainFrame() && !gone) new AlertDialog.Builder(MainActivity.this).setTitle("无法加载 Lean")
                    .setMessage("请检查 Android 系统 WebView 是否可用。").setPositiveButton("重试",(dialog,which)->v.loadUrl(homeUrl)).show();
            }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override public boolean onShowFileChooser(WebView v,ValueCallback<Uri[]> out,FileChooserParams opts) {
                if(gone||switching||photo!=null || jobId!=-1) { out.onReceiveValue(null); return true; }
                photo=out;
                Intent i=new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("image/*").addCategory(Intent.CATEGORY_OPENABLE);
                i.putExtra(Intent.EXTRA_MIME_TYPES,new String[]{"image/jpeg","image/png","image/webp"});
                try { startActivityForResult(i,PHOTO); } catch(Exception e) { photo=null; out.onReceiveValue(null); }
                return true;
            }
            @Override public boolean onJsConfirm(WebView v,String url,String msg,JsResult result) {
                if(!homeUrl.equals(url)||gone) { result.cancel(); return true; }
                new AlertDialog.Builder(MainActivity.this).setTitle("Lean").setMessage(msg)
                    .setPositiveButton("确认",(d,w)->result.confirm()).setNegativeButton("取消",(d,w)->result.cancel())
                    .setOnCancelListener(d->result.cancel()).show();
                return true;
            }
        });
        web.addJavascriptInterface(new Adapter(),"LeanAndroid");
        composeFormalProfile();
        web.loadUrl(homeUrl);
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
    private boolean currentZoneMayConnect(){return area!=null&&(!area.cloud||areas.isActive(selection,area));}
    private boolean pendingCloud(){return false;} // Unpublished generations are not exposed to any Activity or renderer.
    private JSONObject cloudAreaStatus()throws Exception{
        return ok().put("cloud",area.cloud).put("ready",area.cloud).put("ledgerMode",area.cloud?"cloud":"guest")
            .put("pullState",pullState).put("accountName",area.cloud?selection.accountName:JSONObject.NULL)
            .put("previouslyApproved",false).put("canCreate",false).put("recovering",false)
            .put("selectionNeedsReview",areaReadFailed).put("reauthenticate",reauthenticate);
    }
    private void switchLedger(){
        if(gone||switching||screen!=this||isFinishing()||isDestroyed())return;
        switching=true;
        if(formalConnectivity!=null)formalConnectivity.stop();
        fixtureActivityEpoch.incrementAndGet();fixtureDelivery.clear();
        if(fixtureActions!=null)fixtureActions.onBackground();
        // The pointer is already committed. Keep the window but give the
        // new ledger its own origin, bridge, executor and foreground scope.
        close();
        screen=new LedgerScreen();
        screen.open();
        if(resumed)screen.resume();
    }
    private String nativeLoginFeedback(String code){
        switch(code){
            case "offline":return "未能连接 Lean。检查手机网络后，可在这里重新提交。";
            case "rejected":return "账号或密码未通过核验。检查大小写后重试。";
            case "loginInvalidInput":return "账号须为 1–64 位英文字母、数字、下划线或短横线。请核对输入。";
            case "loginRateLimited":return "账号服务暂时限制登录。请稍等，不要连续重试；也可以在已登录设备上检查会话。";
            case "loginTls":return "未能建立可信的加密连接。请检查手机日期和网络，不要忽略证书警告。";
            case "loginResponseUnconfirmed":return "没有收到可核验的登录回执。不会自动重试，也未写入本机记录。";
            case "loginUnavailable":return "账号服务暂不可用。请稍后重试。";
            case "wrongAccount":return "这个账号与当前账本不一致。请登录原账号；账本未被替换。";
            case "loginLocalChanged":return "登录期间本机资料发生变化。请关闭这个窗口后重新进入。";
            case "legacyPreviewSessionUnknown":return "未确认临时会话已撤销。没有保存这次登录或修改账本，可从已登录设备核查。";
            case "legacyPreviewUnknown":case "loginCloudUnconfirmed":return "未能核对云端账本。这次没有上传或覆盖记录，请稍后再试。";
            case "localBoundReauthenticate":return "本机记录保留，但登录会话未能安全保存。请重试。";
            case "loginRestoreReview":return "云端记录还不能安全恢复到此处。原记录未覆盖或上传。";
            case "cloudAreaActivationPending":return "尚未确认云账区可用。可以再试，或返回本机记录。";
            case "loginWindowUnavailable":case "stale":return "这次登录已中断。需要时请重新提交。";
            default:return "登录没有完成。本机记录未上传。请核对后重试。";
        }
    }
    private void pauseOldAccount(){
        accountChanging.set(true);clearConflictEvidence();
        if(fixtureActions!=null)fixtureActions.networkForIsolatedFixture(false);
        fixtureDelivery.clear();
    }
    private void resumeOldAccount(){
        accountChanging.set(false);
        if(fixtureActions!=null&&!switching&&fixtureForeground&&currentZoneMayConnect())
            fixtureActions.networkForIsolatedFixture(securityNetworkValidated);
    }
    private void sourceLogin(int id,long activity,long page){
        final CloudPrimaryLogin flow=cloudPrimary;
        if(flow==null){sourceReply(id,"disabled");return;}
        if(accountChanging.get()||fixturePrompt.get()||!loginDialogActive.compareAndSet(false,true)){sourceReply(id,"loginBusy");return;}
        final java.util.concurrent.atomic.AtomicBoolean abandoned=new java.util.concurrent.atomic.AtomicBoolean();
        final java.util.concurrent.atomic.AtomicBoolean terminal=new java.util.concurrent.atomic.AtomicBoolean();
        final java.util.concurrent.atomic.AtomicBoolean inFlight=new java.util.concurrent.atomic.AtomicBoolean();
        final java.util.function.BooleanSupplier current=()->!abandoned.get()&&fixtureCurrent(activity)&&
            flow==cloudPrimary&&page==fixturePageEpoch.get();
        final java.util.function.Consumer<String> reply=code->replyLoginPage(id,page,code);
        runOnUiThread(()->{
            if(!current.getAsBoolean()||!fixtureCanPresent(activity)||fixturePrompt.get()||accountChanging.get()){
                loginDialogActive.set(false);reply.accept("loginWindowUnavailable");return;
            }
            final NativeLeanLoginForm.Handle[] form=new NativeLeanLoginForm.Handle[1];
            final java.util.function.Consumer<String> fail=code->runOnUiThread(()->{
                if(!current.getAsBoolean()||nativeLoginDialog!=form[0].dialog)return;
                inFlight.set(false);
                pullState=area.cloud?"ready":"failed";
                resumeOldAccount();
                if(current.getAsBoolean()&&form[0]!=null&&form[0].dialog.isShowing())form[0].showError(nativeLoginFeedback(code));
            });
            try{
                form[0]=NativeLeanLoginForm.create(MainActivity.this,false,"",(username,secret)->{
                    if(!current.getAsBoolean()||!inFlight.compareAndSet(false,true)){Arrays.fill(secret,'\0');return;}
                    pullState="pulling";pauseOldAccount();
                    try{jobs.execute(()->{
                        try{
                            if(!current.getAsBoolean())return;
                            if(!securityNetworkValidated){fail.accept("offline");return;}
                            OwnerCloudArea.Selection before=areas.read();
                            CloudPrimaryLogin.Result result=flow.login(before,username,secret,()->current.getAsBoolean()&&securityNetworkValidated);
                            if(!result.switched){fail.accept(result.code);return;}
                            runOnUiThread(()->{
                                if(gone)return;
                                terminal.set(true);
                                if(form[0].dialog.isShowing())form[0].dialog.dismiss();
                                switchLedger();
                            });
                        }catch(Exception failed){fail.accept("loginCloudUnconfirmed");}
                        finally{Arrays.fill(secret,'\0');}
                    });}catch(RejectedExecutionException stopped){Arrays.fill(secret,'\0');fail.accept("loginWindowUnavailable");}
                },()->{
                    if(nativeLoginDialog==form[0].dialog)nativeLoginDialog=null;
                    form[0].clearSecret();loginDialogActive.set(false);
                    if(!terminal.get()){
                        abandoned.set(true);flow.cancel();pullState=area.cloud?"ready":"offline";resumeOldAccount();
                        reply.accept(fixtureCurrent(activity)?"loginCanceled":"loginWindowUnavailable");
                    }
                });
                nativeLoginDialog=form[0].dialog;
                form[0].dialog.show();
            }catch(RuntimeException unavailable){
                abandoned.set(true);terminal.set(true);loginDialogActive.set(false);closeLoginDialog();reply.accept("loginWindowUnavailable");
            }
        });
    }
    private void closeLoginDialog(){
        android.app.Dialog opened=nativeLoginDialog;
        if(opened!=null){nativeLoginDialog=null;opened.dismiss();}
    }
    // FormalConnectivity supplies real, current callback scope. It never grants ledger authority.
    private void formalNetworkChanged(boolean validated){
        if(gone||validated&&!fixtureForeground)return;
        securityNetworkValidated=validated;
        NativeFixtureActions flow=fixtureActions;
        if(!validated){fixtureDelivery.clear();clearConflictEvidence();}
        if(flow!=null)flow.networkForIsolatedFixture(validated&&!accountChanging.get());
    }
    private void wakeNativeOutbox(long opened,NativeFixtureActions.ReconnectPermit permit){
        final long page=fixturePageEpoch.get();
        final NativeFixtureActions flow=fixtureActions;
        if(flow==null||pendingCloud()||!fixtureCurrent(opened))return;
        try{
            jobs.execute(()->{
                java.util.function.BooleanSupplier same=()->fixtureActions==flow&&!pendingCloud()&&fixtureCurrent(opened)&&page==fixturePageEpoch.get();
                if(!same.getAsBoolean())return;
                try{
                    NativeRecordGate.Outcome exercise=flow.resumeExerciseOutbox(permit,same);
                    if(same.getAsBoolean()&&exercise!=NativeRecordGate.Outcome.KIND_UNSUPPORTED&&exercise!=NativeRecordGate.Outcome.STALE)
                        publishFixtureNetworkState(opened,backgroundRecordStatus(exercise));
                }catch(Exception uncertain){
                    if(same.getAsBoolean())publishFixtureNetworkState(opened,"UNCONFIRMED");
                }
                if(!same.getAsBoolean())return;
                // Queue stranded local rows first so this same reconnect
                // permit drains them instead of waiting for another cycle.
                try{flow.adoptStrandedMeals(same);}catch(Exception ignored){}
                if(!same.getAsBoolean())return;
                try{
                    NativeRecordGate.Outcome sent=flow.resumeKnownRecords(permit,same);
                    // Stranded exercises queued by the sweep above drain in
                    // this same reconnect cycle, not the next one.
                    if(same.getAsBoolean())flow.resumeExerciseOutbox(permit,same);
                    if(same.getAsBoolean()&&sent!=NativeRecordGate.Outcome.KIND_UNSUPPORTED&&sent!=NativeRecordGate.Outcome.STALE)
                        publishFixtureNetworkState(opened,backgroundRecordStatus(sent));
                }catch(Exception uncertain){
                    if(same.getAsBoolean())publishFixtureNetworkState(opened,"UNCONFIRMED");
                }
                if(!same.getAsBoolean())return;
                try{
                    flow.resumeKnownDeletes(permit,same);
                }catch(Exception uncertain){/* keep durable intents with the originating owner */}
                if(!same.getAsBoolean())return;
                notifyDeletion(opened,page);
                retryDeleteIfNeeded(flow,opened,page,0);
                retryMealDrainIfNeeded(flow,opened,page,0);
                try{
                    NativeSettingsGate.Status saved=flow.resumeKnownSettings(permit,same);
                    if(saved!=null&&same.getAsBoolean()&&saved!=NativeSettingsGate.Status.STALE)
                        publishFixtureNetworkState(opened,saved.name());
                }catch(Exception uncertain){
                    if(same.getAsBoolean())publishFixtureNetworkState(opened,"UNCONFIRMED");
                }
            });
        }catch(java.util.concurrent.RejectedExecutionException gone){}
    }
    private void publishForegroundOffer(long opened,AndroidR1Foreground.Notice changed){
        final long page=fixturePageEpoch.get();
        if(pendingCloud()||!fixtureCurrent(opened))return;
        if(fixtureDelivery.stage(opened,page,changed))runOnUiThread(()->{
            if(pendingCloud()||!fixtureCanPresent(opened)||page!=fixturePageEpoch.get())return;
            AndroidR1Foreground.Notice ready=fixtureDelivery.take(opened,page);
            if(ready==null)return;
            try{js("window.leanForegroundOffer && window.leanForegroundOffer("+fixtureNotice(ready)+")");}
            catch(Exception ignored){}
        });
    }
    private void clearConflictEvidence(){verifiedConflictCount=0;verifiedConflictState="unknown";}
    private void recordConflictEvidence(AndroidR1Foreground.Notice checked){
        if(!area.cloud||accountChanging.get()||checked.revision<0){clearConflictEvidence();return;}
        if(checked.retainedConflicts>0){
            verifiedConflictCount=checked.retainedConflicts;verifiedConflictState="confirmed";
        }else if(checked.code==AndroidR1Foreground.Notice.Code.LOCAL_PENDING&&checked.added>0){
            verifiedConflictCount=checked.added;verifiedConflictState="confirmed";
        }else if(checked.code==AndroidR1Foreground.Notice.Code.CURRENT||checked.code==AndroidR1Foreground.Notice.Code.APPLIED){
            verifiedConflictCount=0;verifiedConflictState="clear";
        }else clearConflictEvidence();
    }
    private JSONObject fixtureNotice(AndroidR1Foreground.Notice changed)throws Exception{
            String code;
            recordConflictEvidence(changed);
            switch(changed.code){
                case CANDIDATE:code="candidate";isolatedStatus="readOnly";break;
                case CURRENT:code="current";isolatedStatus=changed.revision==0?"cloudEmpty":"readOnly";break;
                case LOCAL_PENDING:code="localPending";isolatedStatus="localPending";break;
                case REJECTED:code="wrongAccount";isolatedStatus="wrongAccount";break;
                case OFFLINE:code="offline";isolatedStatus="offline";break;
                case NO_SESSION:code="off";isolatedStatus="off";break;
                default:code="review";isolatedStatus="review";
            }
            return new JSONObject().put("code",code).put("revision",changed.revision).put("offerId",changed.offerId);
    }
    private void guestSecurityDialog(int id){
        final AndroidR1Wiring wiring=securityWiring;
        final long page=fixturePageEpoch.get(),activity=fixtureActivityEpoch.get();
        if(area.cloud||wiring==null){sourceReply(id,"disabled");return;}
        if(loginDialogActive.get()||!fixturePrompt.compareAndSet(false,true)){sourceReply(id,"busy");return;}
        runOnUiThread(()->{
            if(!fixtureCanPresent(activity)||page!=fixturePageEpoch.get()){fixturePrompt.set(false);replyLoginPage(id,page,"stale");return;}
            final Object scope=new Object();
            final java.util.concurrent.atomic.AtomicBoolean dialogOpen=new java.util.concurrent.atomic.AtomicBoolean(true);
            NativeAccountSecurityDialog.Host host=new NativeAccountSecurityDialog.Host(){
                public Object fence(){return scope;}
                public boolean current(Object token){return token==scope&&dialogOpen.get()&&!area.cloud&&fixtureCurrent(activity)&&page==fixturePageEpoch.get();}
                public boolean hasVerifiedSession(){return false;}
                public AndroidR1Transport.Verified verified(Object token)throws IOException{throw new IOException("guest has no authenticated session");}
                public void resetConfirmed(Object token){} // a guest has no cloud session or data to clear
                public boolean online(){return securityNetworkValidated;}
            };
            securityDialog=new NativeAccountSecurityDialog(MainActivity.this,jobs,new AndroidR1AccountSecurity(wiring.onlyIsolatedTransport()),host);
            securityDialog.open(()->{dialogOpen.set(false);securityDialog=null;fixturePrompt.set(false);});
            replyLoginPage(id,page,"editorOpened");
        });
    }
    private void nativeSecurityDialog(int id){
        final NativeFixtureActions flow=fixtureActions;
        final NativeSessionAuthority authority=isolatedAuthority;
        final AndroidR1Wiring wiring=securityWiring;
        final long opened=fixtureActivityEpoch.get(),page=fixturePageEpoch.get();
        if(flow==null||authority==null||wiring==null||!fixtureCurrent(opened)){sourceReply(id,"disabled");return;}
        if(loginDialogActive.get()||!fixturePrompt.compareAndSet(false,true)){sourceReply(id,"busy");return;}
        final boolean signed=flow.active();
        if(!signed&&flow.canSignOut()){fixturePrompt.set(false);sourceReply(id,"needsVerification");return;}
        final String owner=flow.documentOwner();
        final String restored=isolatedMeals.restoreEpoch();
        final NativeSessionAuthority.Lease lease;
        try{lease=signed?authority.lease():null;}
        catch(NativeSessionAuthority.Failure changed){fixturePrompt.set(false);sourceReply(id,"stale");return;}
        final Object fence=new Object();
        final java.util.concurrent.atomic.AtomicBoolean dialogOpen=new java.util.concurrent.atomic.AtomicBoolean(true);
        runOnUiThread(()->{
            if(!fixtureCanPresent(opened)||page!=fixturePageEpoch.get()){
                fixturePrompt.set(false);sourceReply(id,"stale");return;
            }
            NativeAccountSecurityDialog.Host host=new NativeAccountSecurityDialog.Host(){
                public Object fence(){return fence;}
                public boolean current(Object captured){
                    if(captured!=fence||!dialogOpen.get()||!fixtureCurrent(opened)||page!=fixturePageEpoch.get()||
                       flow!=fixtureActions||!Objects.equals(owner,flow.documentOwner())||
                       !Objects.equals(restored,isolatedMeals.restoreEpoch()))return false;
                    if(!signed)return !flow.canSignOut();
                    try{authority.apply(lease,()->{});return flow.active();}
                    catch(NativeSessionAuthority.Failure stale){return false;}
                }
                public boolean hasVerifiedSession(){return signed;}
                public boolean online(){return securityNetworkValidated;}
                public AndroidR1Transport.Verified verified(Object captured)throws IOException{
                    if(!signed||!current(captured))throw new IOException("stale account security scope");
                    try{
                        AndroidR1Transport.Verified proof=authority.read(lease,s->{
                            try{return wiring.onlyIsolatedTransport().verify(AndroidR1Transport.fromBoundSession(s.owner,s.token,s.expires),s.owner);}
                            catch(AndroidR1Transport.Failure bad){throw AndroidR1Wiring.fault(bad);}
                        });
                        if(!current(captured))throw new IOException("stale account security scope");
                        return proof;
                    }catch(NativeSessionAuthority.Failure bad){throw new IOException("account security needs verification");}
                }
                public void resetConfirmed(Object captured){
                    // This dialog is available for recovery only without a current/cached session.
                    // Never revoke a different local owner or touch its data.
                    if(!signed&&current(captured))flow.markUnverified();
                }
            };
            securityDialog=new NativeAccountSecurityDialog(MainActivity.this,jobs,new AndroidR1AccountSecurity(wiring.onlyIsolatedTransport()),host);
            securityDialog.open(()->{dialogOpen.set(false);securityDialog=null;fixturePrompt.set(false);});
            sourceReply(id,"editorOpened");
        });
    }
    private void nativeLogoutDialog(int id){
        final NativeFixtureActions active=fixtureActions;
        final long opened=fixtureActivityEpoch.get(),page=fixturePageEpoch.get();
        final java.util.function.BooleanSupplier same=()->active==fixtureActions&&fixtureCurrent(opened)&&page==fixturePageEpoch.get();
        if(active==null||!area.cloud||!fixtureForeground){replyLoginPage(id,page,"disabled");return;}
        if(loginDialogActive.get()||!fixturePrompt.compareAndSet(false,true)){replyLoginPage(id,page,"busy");return;}
        NativeFixtureActions.LogoutEdit pending=null;
        try{pending=active.logoutEditor(opened,same);}catch(NativeSessionAuthority.Failure notAuthorized){}
        final NativeFixtureActions.LogoutEdit consent=pending;
        final OwnerCloudArea.Selection old=selection;
        runOnUiThread(()->{
            if(!same.getAsBoolean()||!fixtureCanPresent(opened)){fixturePrompt.set(false);replyLoginPage(id,page,"stale");return;}
            final java.util.concurrent.atomic.AtomicBoolean accepted=new java.util.concurrent.atomic.AtomicBoolean();
            new AlertDialog.Builder(MainActivity.this).setTitle("退出 Lean 账号")
                .setMessage("本机记录和未同步修改会保留。重新登录同一账号即可继续核对，卸载或清除应用数据会丢失未同步的记录。")
                .setPositiveButton("退出账号",(d,w)->{
                    if(!accepted.compareAndSet(false,true))return;
                    if(!same.getAsBoolean()){fixturePrompt.set(false);replyLoginPage(id,page,"stale");return;}
                    fixtureDelivery.clear();
                    jobs.execute(()->{
                        try{
                            // A pause invalidates the foreground epoch without replacing
                            // the page. Its pending logout still needs a terminal reply.
                            if(!same.getAsBoolean()){replyLoginPage(id,page,"stale");return;}
                            accountChanging.set(true);clearConflictEvidence();
                            try{areas.logout(old);}catch(Exception notSaved){resumeOldAccount();throw notSaved;}
                            // Guest selection is durable. A failed revocation must
                            // never leave the old cloud screen active.
                            boolean remoteUnconfirmed;
                            try{
                                if(consent!=null){
                                    NativeBootstrap.Outcome result=active.logout(consent,same);
                                    remoteUnconfirmed=result.revokeUnconfirmed||"stale".equals(result.code);
                                }else{
                                    isolatedAuthority.bind(old.owner);
                                    isolatedAuthority.logout();
                                    remoteUnconfirmed=false;
                                }
                            }catch(Exception unconfirmed){remoteUnconfirmed=true;}
                            final boolean verifyRemotely=remoteUnconfirmed;
                            runOnUiThread(()->{
                                if(gone)return;
                                if(verifyRemotely)android.widget.Toast.makeText(MainActivity.this,
                                    "已切换本机离线账本。云端会话撤销未确认。",android.widget.Toast.LENGTH_LONG).show();
                                switchLedger();
                            });
                        }catch(Exception bad){replyLoginPage(id,page,"logoutFailed");}
                        finally{fixturePrompt.set(false);}
                    });
                })
                .setNegativeButton("取消",(d,w)->replyLoginPage(id,page,"cancelled"))
                .setOnCancelListener(d->replyLoginPage(id,page,"cancelled"))
                .setOnDismissListener(d->{if(!accepted.get())fixturePrompt.set(false);}).show();
        });
    }
    private boolean fixtureCurrent(long opened){
        return !gone&&!switching&&fixtureForeground&&opened==fixtureActivityEpoch.get();
    }
    private boolean fixtureCanPresent(long opened){
        return fixtureCurrent(opened)&&web!=null&&homeUrl.equals(web.getUrl());
    }
    private String rawField(JSONObject fields,String key){
        if(fields==null||fields.isNull(key))return "";
        Object v=fields.opt(key);return v instanceof String||v instanceof Number?v.toString():"";
    }
    private void finishEditorPrompt(long opened){
        fixturePrompt.set(false);
        runOnUiThread(()->{
            if(fixtureCanPresent(opened))js("window.leanRetryForegroundWhenClean && window.leanRetryForegroundWhenClean()");
        });
    }
    private AlertDialog quickReviewDialog;
    private String shortMeal(Map<String,Object> row){
        if(row==null)return "已删除";
        String name=String.valueOf(row.get("name")).replaceAll("[\\p{Cntrl}\\p{Cf}]"," ");
        if(name.codePointCount(0,name.length())>80)name=name.substring(0,name.offsetByCodePoints(0,80))+"…";
        String qty=NativeQuickMeal.number(row,"servings")>0?" · "+row.get("servings")+" 份":"";
        String grams=NativeQuickMeal.number(row,"grams")>0?" · "+row.get("grams")+" 克":"";
        return row.get("date")+"  "+name+qty+grams+(row.get("kcal")!=null?" · "+row.get("kcal")+" kcal":"");
    }
    private void quickReviewForm(int request,String day,String id){
        final NativeFixtureActions flow=fixtureActions;
        final long opened=fixtureActivityEpoch.get(),page=fixturePageEpoch.get();
        final java.util.function.BooleanSupplier same=()->flow==fixtureActions&&shortcutReady(opened,page)&&
            flow.transportUsable()&&currentZoneMayConnect();
        if(flow==null||!same.getAsBoolean()||!NativeMealDeletions.validId(id)){sourceReply(request,"reviewOffline");return;}
        if(!fixturePrompt.compareAndSet(false,true)){sourceReply(request,"busy");return;}
        final NativeQuickReview.Prompt p;
        try{p=flow.openQuickReview(day,id,same);}
        catch(Exception stale){
            finishEditorPrompt(opened);replyLoginPage(request,page,"reviewOffline");
            if(same.getAsBoolean())flow.foregroundIdentityReady(opened);
            return;
        }
        runOnUiThread(()->{
            if(!same.getAsBoolean()||!fixtureCanPresent(opened)){
                finishEditorPrompt(opened);replyLoginPage(request,page,"stale");return;
            }
            final java.util.concurrent.atomic.AtomicBoolean approving=new java.util.concurrent.atomic.AtomicBoolean();
            try{
                quickReviewDialog=new AlertDialog.Builder(MainActivity.this).setTitle("核对饮食冲突")
                    .setMessage("本机："+shortMeal(p.hold.local)+"\n\n云端："+shortMeal(p.cloud)+
                        (NativeQuickReview.inDoubt(p.hold.document)?"\n\n上次保存未收到确认，云端记录已变化。":"")+
                        "\n\n采用云端会放弃本机对这条记录的修改和待处理的删除。其他记录不受影响。")
                    .setNegativeButton("稍后处理",null)
                    .setPositiveButton(p.cloud==null?"接受云端删除":"采用云端记录",(d,w)->{
                        if(!same.getAsBoolean()||!approving.compareAndSet(false,true))return;
                        try{jobs.execute(()->{
                            boolean approved=false;
                            try{approved=flow.confirmQuickReview(p,same);}
                            catch(Exception stale){/* keep the held record */}
                            final boolean ok=approved;
                            runOnUiThread(()->{
                                fixturePrompt.set(false);
                                if(!same.getAsBoolean()||!fixtureCanPresent(opened))return;
                                js("window.leanQuickReviewConfirmed?.("+(ok?JSONObject.quote(p.token):"null")+")");
                                js("window.leanRetryForegroundWhenClean?.()");
                            });
                        });}catch(RejectedExecutionException closing){finishEditorPrompt(opened);}
                    }).setOnDismissListener(d->{quickReviewDialog=null;if(!approving.get())finishEditorPrompt(opened);}).show();
                replyLoginPage(request,page,"editorOpened");
            }catch(Exception unavailable){finishEditorPrompt(opened);replyLoginPage(request,page,"stale");}
        });
    }
    private AlertDialog scopedDeleteReviewDialog; // UI thread only
    private final java.util.concurrent.atomic.AtomicReference<Object> scopedDeleteUiOwner=
        new java.util.concurrent.atomic.AtomicReference<>();
    private boolean scopedDeleteReviewCurrent(NativeFixtureActions flow,long activity,long page){
        return flow!=null&&flow==fixtureActions&&shortcutReady(activity,page)&&flow.transportUsable()&&currentZoneMayConnect();
    }
    private void releaseScopedDeleteReview(Object own,long activity){
        if(scopedDeleteUiOwner.compareAndSet(own,null))finishEditorPrompt(activity);
    }
    private void invalidateScopedDeleteReviewUi(){
        Object own=scopedDeleteUiOwner.getAndSet(null);
        if(own!=null)fixturePrompt.set(false);
        NativeFixtureActions flow=fixtureActions;
        if(flow!=null)flow.scopedDeleteReview.invalidate();
        if(scopedDeleteReviewDialog!=null)scopedDeleteReviewDialog.dismiss();
    }
    private void scopedDeleteReviewResult(long activity,long page,NativeFixtureActions flow,
                                         String table,String id,String code,String token){
        if(!fixtureCanPresent(activity)||flow!=fixtureActions||!shortcutReady(activity,page))return;
        js("window.leanScopedDeleteReviewConfirmed?.("+JSONObject.quote(table)+","+JSONObject.quote(id)+","+
            JSONObject.quote(code)+","+(token==null?"null":JSONObject.quote(token))+")");
    }
    private void scopedDeleteReviewForm(int request,String table,String id){
        final NativeFixtureActions flow=fixtureActions;
        final long activity=fixtureActivityEpoch.get(),page=fixturePageEpoch.get();
        final Object own=new Object();
        final java.util.function.BooleanSupplier live=()->scopedDeleteUiOwner.get()==own&&
            scopedDeleteReviewCurrent(flow,activity,page);
        if(!NativeScopedDeleteReview.TABLES.contains(table)||!NativeMealDeletions.validId(id)||
           !scopedDeleteReviewCurrent(flow,activity,page)){
            replyLoginPage(request,page,"reviewOffline");return;
        }
        if(!fixturePrompt.compareAndSet(false,true)){replyLoginPage(request,page,"busy");return;}
        if(!scopedDeleteUiOwner.compareAndSet(null,own)){
            fixturePrompt.set(false);replyLoginPage(request,page,"busy");return;
        }
        final NativeScopedDeleteReview.Prompt prompt;
        try{prompt=flow.scopedDeleteReview.open(table,id,live);}
        catch(Exception stale){releaseScopedDeleteReview(own,activity);replyLoginPage(request,page,"reviewOffline");return;}
        if(prompt==null){releaseScopedDeleteReview(own,activity);replyLoginPage(request,page,"reviewOffline");return;}
        runOnUiThread(()->{
            if(!live.getAsBoolean()||!fixtureCanPresent(activity)){
                releaseScopedDeleteReview(own,activity);replyLoginPage(request,page,"stale");return;
            }
            final java.util.concurrent.atomic.AtomicBoolean approving=new java.util.concurrent.atomic.AtomicBoolean();
            try{
                scopedDeleteReviewDialog=new AlertDialog.Builder(MainActivity.this)
                    .setTitle("核对这条删除")
                    .setMessage("手机删除前："+NativeScopedDeleteReview.describe(table,prompt.held.prior)+
                        "\n\n云端当前："+NativeScopedDeleteReview.describe(table,prompt.remote)+
                        "\n\n以云端为准会撤销这次删除，并把这一条恢复到手机。不改动云端或其他记录。")
                    .setNegativeButton("先不处理",null)
                    .setPositiveButton("以云端为准",(d,w)->{
                        if(!live.getAsBoolean()||!approving.compareAndSet(false,true))return;
                        try{jobs.execute(()->{
                            String token=null;
                            try{token=flow.scopedDeleteReview.confirm(prompt,live);}
                            catch(Exception stale){/* no local write; retain the held row */}
                            final String confirmed=token;
                            runOnUiThread(()->{
                                boolean current=live.getAsBoolean()&&fixtureCanPresent(activity);
                                // Do not re-enter foreground reconciliation before the renderer
                                // accepts this token with its navigation/draft fence.
                                if(!scopedDeleteUiOwner.compareAndSet(own,null))return;
                                fixturePrompt.set(false);
                                scopedDeleteReviewResult(activity,page,flow,table,id,
                                    !current||confirmed==null?"stale":"confirmed",current?confirmed:null);
                                if(fixtureCanPresent(activity)&&page==fixturePageEpoch.get())
                                    js("window.leanRetryForegroundWhenClean?.()");
                            });
                        });}catch(RejectedExecutionException closed){releaseScopedDeleteReview(own,activity);}
                    })
                    .setOnDismissListener(d->{
                        if(scopedDeleteReviewDialog==d)scopedDeleteReviewDialog=null;
                        if(!approving.get()&&scopedDeleteUiOwner.get()==own){
                            flow.scopedDeleteReview.invalidate();
                            releaseScopedDeleteReview(own,activity);
                            scopedDeleteReviewResult(activity,page,flow,table,id,"cancelled",null);
                        }
                    }).show();
                replyLoginPage(request,page,"editorOpened");
            }catch(Exception unavailable){releaseScopedDeleteReview(own,activity);replyLoginPage(request,page,"stale");}
        });
    }
    private AlertDialog shortcutDialog;
    private final NativeMealGesture mealTouch=new NativeMealGesture();
    private boolean shortcutReady(long activity,long page){
        return fixtureCurrent(activity)&&fixturePageEpoch.get()==page&&fixtureActions!=null&&
            area!=null&&area.cloud&&!areaReadFailed&&!accountChanging.get()&&!loginDialogActive.get()&&!pendingCloud();
    }
    private final java.util.concurrent.atomic.AtomicLong deleteRetry=new java.util.concurrent.atomic.AtomicLong();
    private void retryDeleteIfNeeded(NativeFixtureActions flow,long activity,long page,int round){
        if(flow==null||round>=4||!flow.transportUsable())return;
        final java.util.function.BooleanSupplier valid=()->flow==fixtureActions&&shortcutReady(activity,page)&&
            currentZoneMayConnect()&&flow.transportUsable();
        try{
            if(!valid.getAsBoolean()||!flow.deletes.status().containsValue("pending"))return;
        }catch(Exception stale){return;}
        final long ticket=deleteRetry.incrementAndGet();
        long delay=new long[]{750,3000,12000,45000}[round];
        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(()->{
            if(deleteRetry.get()!=ticket||!valid.getAsBoolean())return;
            try{jobs.execute(()->{
                if(deleteRetry.get()!=ticket||!valid.getAsBoolean())return;
                try{flow.syncDeletes(0,valid);}catch(Exception wait){/* durable ticket; bounded delay below */}
                if(valid.getAsBoolean()){
                    notifyDeletion(activity,page);
                    if(deleteRetry.get()==ticket)retryDeleteIfNeeded(flow,activity,page,round+1);
                }
            });}catch(RejectedExecutionException closed){/* closed activity */}
        },delay);
    }
    private final java.util.concurrent.atomic.AtomicLong mealDrainRetry=new java.util.concurrent.atomic.AtomicLong();
    // Pending meal tickets must not wait for the next reconnect event: a
    // transient failure (stale revision, brief offline) retries with the
    // same bounded backoff as delete drain. Each round also re-runs the
    // stranded-row sweep so rows stranded while foreground get queued.
    private void retryMealDrainIfNeeded(NativeFixtureActions flow,long activity,long page,int round){
        if(flow==null||round>=4)return;
        final java.util.function.BooleanSupplier valid=()->flow==fixtureActions&&shortcutReady(activity,page)&&
            currentZoneMayConnect();
        try{
            if(!valid.getAsBoolean()||!flow.quick.pending()&&!flow.pendingRecords())return;
        }catch(Exception stale){return;}
        final long ticket=mealDrainRetry.incrementAndGet();
        long delay=new long[]{750,3000,12000,45000}[round];
        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(()->{
            if(mealDrainRetry.get()!=ticket||!valid.getAsBoolean())return;
            try{jobs.execute(()->{
                if(mealDrainRetry.get()!=ticket||!valid.getAsBoolean())return;
                try{
                    flow.adoptStrandedMeals(valid);
                    if(flow.transportUsable()){
                        if(flow.quick.pending())flow.syncShortcuts(valid);
                        if(flow.pendingRecords())flow.syncStrandedRecords(valid);
                    }
                }catch(Exception wait){/* durable tickets; bounded delay below */}
                if(valid.getAsBoolean()){
                    runOnUiThread(()->{
                        if(shortcutReady(activity,page)&&fixtureCanPresent(activity))
                            js("window.leanRefreshQuickStatus?.()");
                    });
                    if(mealDrainRetry.get()==ticket)retryMealDrainIfNeeded(flow,activity,page,round+1);
                }
            });}catch(RejectedExecutionException closed){/* closed activity */}
        },delay);
    }
    // Foreground entry / startup: queue stranded local rows, push pending
    // tickets, then arm the bounded retry if anything is still pending.
    private void sweepAndDrainMeals(){
        final NativeFixtureActions flow=fixtureActions;
        final long activity=fixtureActivityEpoch.get(),page=fixturePageEpoch.get();
        if(flow==null||area==null||!area.cloud)return;
        java.util.function.BooleanSupplier valid=()->flow==fixtureActions&&shortcutReady(activity,page)&&
            currentZoneMayConnect();
        try{jobs.execute(()->{
            if(!valid.getAsBoolean())return;
            try{
                flow.adoptStrandedMeals(valid);
                if(flow.transportUsable()&&flow.quick.pending())flow.syncShortcuts(valid);
                if(flow.transportUsable()&&flow.pendingRecords())flow.syncStrandedRecords(valid);
            }catch(Exception wait){/* durable tickets; retry below */}
            if(valid.getAsBoolean()){
                runOnUiThread(()->{
                    if(shortcutReady(activity,page)&&fixtureCanPresent(activity))
                        js("window.leanRefreshQuickStatus?.()");
                });
                retryMealDrainIfNeeded(flow,activity,page,0);
            }
        });}catch(RejectedExecutionException closed){/* closed activity */}
    }
    private void notifyDeletion(long activity,long page){
        runOnUiThread(()->{
            if(shortcutReady(activity,page)&&fixtureCanPresent(activity))
                js("window.leanMealDeletionChanged?.()");
        });
    }
    // One tap deletes. No confirmation/review dialog: the durable intent is
    // recorded locally (works offline), the row vanishes from the list and
    // totals at once, and the delete is pushed automatically when online.
    private void nativeDeleteDialog(int request,String day,String id,long active,long page){
        final NativeFixtureActions flow=fixtureActions;
        final java.util.function.BooleanSupplier same=()->shortcutReady(active,page)&&fixtureActions==flow;
        if(flow==null||!same.getAsBoolean()||!NativeMealDeletions.validId(id)){sourceReply(request,"rejected");return;}
        if(!fixturePrompt.compareAndSet(false,true)){sourceReply(request,"busy");return;}
        final NativeMealDeletions.Choice c;
        try{c=flow.deletes.choose(day,id);}
        catch(Exception blocked){finishEditorPrompt(active);replyLoginPage(request,page,"rejected");return;}
        replyLoginPage(request,page,"editorOpened");
        try{
            boolean committed=false;
            try{flow.deletes.confirm(c,same);committed=true;}
            catch(Exception changed){runOnUiThread(()->{
                if(same.getAsBoolean()){
                    android.widget.Toast.makeText(MainActivity.this,
                        "删除未保存，请重试。",android.widget.Toast.LENGTH_SHORT).show();
                    // Roll back the renderer's optimistic hide for this row.
                    js("window.leanMealDeletionFailed?.("+JSONObject.quote(c.id)+")");
                }
            });}
            finally{
                finishEditorPrompt(active);
                if(c.localChanged)runOnUiThread(()->{
                    if(shortcutReady(active,page)&&fixtureCanPresent(active)&&fixtureActions==flow)
                        js("window.leanNativeSaveResult?.({kind:'meal',savedLocal:true,code:'deleted'})");
                });
                notifyDeletion(active,page);
            }
            if(committed&&same.getAsBoolean())jobs.execute(()->{
                if(!same.getAsBoolean()||!flow.transportUsable()||!currentZoneMayConnect())return;
                try{flow.syncDeletes(0,()->same.getAsBoolean()&&currentZoneMayConnect());}
                catch(Exception waiting){/* durable intent; reconnect/retry lane pushes it */}
                notifyDeletion(active,page);
                retryDeleteIfNeeded(flow,active,page,0);
            });
        }catch(RejectedExecutionException stopped){
            // Only transport dispatch can fail here. A durable deletion must
            // survive shutdown and be retried by the next foreground session.
        }
    }
    private void queueShortcutSync(NativeFixtureActions flow,long active,long page,String receipt,String rowId){
        java.util.function.BooleanSupplier same=()->shortcutReady(active,page)&&fixtureActions==flow&&currentZoneMayConnect();
        try{jobs.execute(()->{
            if(!same.getAsBoolean())return;
            String outcome;
            try{outcome=flow.syncExactRecord("meals",rowId,same).name();}catch(Exception uncertain){outcome="UNCONFIRMED";}
            final String result=outcome;
            runOnUiThread(()->{
                if(same.getAsBoolean()&&fixtureCanPresent(active))js("window.leanQuickSyncResult?.("+
                    JSONObject.quote(receipt)+","+JSONObject.quote(result)+","+JSONObject.quote(rowId)+")");
            });
            // A failed immediate push stays queued; arm bounded retries
            // instead of waiting for the next reconnect/foreground cycle.
            if(same.getAsBoolean())retryMealDrainIfNeeded(flow,active,page,0);
        });}catch(RejectedExecutionException closed){/* durable outbox */}
    }
    private void nativeShortcutForm(int request,String locator){
        final long active=fixtureActivityEpoch.get(),page=fixturePageEpoch.get();
        final NativeFixtureActions flow=fixtureActions;
        final java.util.function.BooleanSupplier same=()->shortcutReady(active,page)&&fixtureActions==flow&&currentZoneMayConnect();
        if(!same.getAsBoolean()){sourceReply(request,"rejected");return;}
        if(!fixturePrompt.compareAndSet(false,true)){sourceReply(request,"busy");return;}
        final NativeQuickMeal.Chosen c;
        try{c=flow.chooseShortcut(locator);}
        catch(Exception stale){finishEditorPrompt(active);replyLoginPage(request,page,"stale");return;}
        runOnUiThread(()->{
            if(!same.getAsBoolean()||!fixtureCanPresent(active)){
                finishEditorPrompt(active);replyLoginPage(request,page,"stale");return;
            }
            try{
                NativeFixtureForm form=new NativeFixtureForm(MainActivity.this);
                form.caption(shortMeal(c.source));
                boolean custom="custom".equals(c.action);
                if(custom)form.field("servings","份数",String.valueOf(Math.max(1,NativeQuickMeal.number(c.source,"servings"))),true);
                else form.caption("repeat".equals(c.action)?"在 "+c.day+" 再记一份。":
                    "undo".equals(c.action)?"撤销刚才的份数修改。":
                    "修改后："+shortMeal(NativeQuickMeal.target(c,0,null,java.time.ZonedDateTime.now(RebuiltSync.LEDGER_ZONE))));
                shortcutDialog=form.show("核对饮食记录",fields->{
                    if(!same.getAsBoolean())throw new IOException("编辑窗口已失效。");
                    double qty=custom?NativeFixtureForm.number(fields,"servings","份数",0.01,100000,false).doubleValue():0;
                    NativeMealJournal.LocalSave result=flow.saveShortcut(c,qty,same);
                    publishNativeSave(active,"meal",result.code,result.id,false);
                    if("localPending".equals(result.code))queueShortcutSync(flow,active,page,"form",result.id);
                },()->{shortcutDialog=null;finishEditorPrompt(active);});
                replyLoginPage(request,page,"editorOpened");
            }catch(Exception stale){finishEditorPrompt(active);replyLoginPage(request,page,"stale");}
        });
    }

    private void nativeMealDialog(int request,String day,String id)throws Exception{
        final NativeFixtureActions flow=fixtureActions;
        final long opened=fixtureActivityEpoch.get(),page=fixturePageEpoch.get();
        java.util.function.BooleanSupplier current=()->fixtureCurrent(opened)&&
            (id!=null||page==fixturePageEpoch.get()&&flow==fixtureActions&&currentZoneMayConnect());
        if(flow==null||!current.getAsBoolean()){sourceReply(request,"disabled");return;}
        if(id!=null&&!id.matches("[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")){
            sourceReply(request,"rejected");return;
        }
        final java.time.LocalDate date=java.time.LocalDate.parse(day);
        if(!day.equals(date.toString())||date.getYear()<1||date.getYear()>9999){sourceReply(request,"rejected");return;}
        if(loginDialogActive.get()||!fixturePrompt.compareAndSet(false,true)){sourceReply(request,"busy");return;}
        final NativeMealTwoSlots.NativeConfirmation confirm;
        final JSONObject seed;
        try{
            confirm=flow.mealEditor(id);
            seed=id==null?new JSONObject():flow.currentRecord(id);
            if(id!=null&&!day.equals(seed.optString("date"))){
                fixturePrompt.set(false);sourceReply(request,"rejected");return;
            }
        }catch(Exception blocked){
            fixturePrompt.set(false);sourceReply(request,"rejected");return;
        }
        runOnUiThread(()->{
            if(!current.getAsBoolean()||!fixtureCanPresent(opened)){fixturePrompt.set(false);sourceReply(request,"stale");return;}
            NativeFixtureForm form=new NativeFixtureForm(MainActivity.this);
            form.caption(date.toString());
            form.field("name","食物名称",rawField(seed,"name"),false);
            form.meal(id==null?NativeQuickMeal.mealAt(java.time.Instant.now()):rawField(seed,"meal"));
            form.field("kcal","热量（kcal）",rawField(seed,"kcal"),true);
            form.field("carbs","碳水（克）",rawField(seed,"carbs"),true);
            form.field("fat","脂肪（克）",rawField(seed,"fat"),true);
            form.field("protein","蛋白质（克）",rawField(seed,"protein"),true);
            final java.util.concurrent.atomic.AtomicBoolean saving=new java.util.concurrent.atomic.AtomicBoolean();
            form.show(id==null?"手填饮食":"编辑饮食",fields->{
                if(!current.getAsBoolean())throw new IOException(id==null?expiredNewMealMessage():"这个编辑窗口已失效，请重新打开。");
                String name=fields.get("name");
                if(name.isEmpty()||name.length()>240)throw new IOException("请填写食物名称。");
                Map<String,Object> row=new LinkedHashMap<>();
                row.put("name",name);row.put("date",date.toString());row.put("meal",fields.get("meal"));
                row.put("kcal",NativeFixtureForm.number(fields,"kcal","热量",0,100000,false));
                for(String k:new String[]{"carbs","fat","protein"}){
                    String prior=rawField(seed,k),given=fields.get(k);
                    if(id!=null&&given.isEmpty()&&!prior.isEmpty())row.put(k,new java.math.BigDecimal(prior));
                    else if(id==null||!given.isEmpty())row.put(k,NativeFixtureForm.number(fields,k,"营养素",0,100000,true));
                }
                if(id==null){row.put("grams",0);row.put("servings",0);}
                else for(String k:new String[]{"grams","servings","ts","unit"}){
                    Object v=seed.opt(k);if(v instanceof Number||v instanceof String)row.put(k,v);
                }
                if(!saving.compareAndSet(false,true))return;
                jobs.execute(()->{
                    try{
                        if(!current.getAsBoolean()){
                            if(id==null)publishNativeSave(opened,"meal","localMealFormExpired",null);
                            return;
                        }
                        NativeMealJournal.LocalSave result=flow.saveMeal(confirm,id,row);
                        publishNativeSave(opened,"meal",result.code,result.id,result.templateNeedsReview);
                        if("localPending".equals(result.code)&&fixtureCurrent(opened)){
                            try{publishRecordReceipt(opened,page,"meals",result.id,
                                flow.syncExactRecord("meals",result.id,current).name());}
                            catch(Exception uncertain){publishRecordReceipt(opened,page,"meals",result.id,"UNCONFIRMED");}
                            if(id==null&&current.getAsBoolean()&&flow.pendingRecords()){
                                try{flow.syncStrandedRecords(current);}catch(Exception waiting){/* retry below */}
                            }
                            retryMealDrainIfNeeded(flow,opened,page,0);
                        }
                    }catch(NativeSessionAuthority.Failure failed){
                        publishNativeSave(opened,"meal",id==null&&failed.kind==NativeSessionAuthority.Kind.STALE?
                            "localMealFormExpired":"localNeedsReview",null);
                    }catch(Exception failed){publishNativeSave(opened,"meal","localNeedsReview",null);}
                    finally{finishEditorPrompt(opened);}
                });
            },()->{if(!saving.get())finishEditorPrompt(opened);});
            sourceReply(request,"editorOpened");
        });
    }
    private void nativeRecordDialog(int request,String kind,String day,String selection)throws Exception{
        final NativeFixtureActions flow=fixtureActions;
        final long opened=fixtureActivityEpoch.get(),page=fixturePageEpoch.get();
        if(flow==null||!fixtureCurrent(opened)){sourceReply(request,"disabled");return;}
        if(!fixturePrompt.compareAndSet(false,true)){sourceReply(request,"busy");return;}
        final NativeFixtureActions.RecordEdit edit;
        try{edit=flow.recordEditor(kind,day,selection,
                "exercise".equals(kind)&&NativeBuiltinExercise.locator(selection)?
                    NativeBuiltinExercise.resolve(asset("data/exercises.json").getBytes(java.nio.charset.StandardCharsets.UTF_8),selection):null);}
        catch(Exception blocked){fixturePrompt.set(false);sourceReply(request,"rejected");return;}
        if(edit==null){fixturePrompt.set(false);sourceReply(request,"disabled");return;}
        runOnUiThread(()->{
            if(!fixtureCanPresent(opened)||page!=fixturePageEpoch.get()){fixturePrompt.set(false);sourceReply(request,"stale");return;}
            final boolean weight="weight".equals(kind);
            final boolean catalog=SevenRecordProjection.manualTemplate(edit.table);
            final boolean food="customFoods".equals(edit.table);
            final boolean feed="feed".equals(edit.table);
            NativeFixtureForm form=new NativeFixtureForm(MainActivity.this);
            if(!catalog)form.caption(day);
            if(feed){
                form.caption("纯文字可同步。图片请用动态页的「本机图文」。");
                form.multiline("text","动态内容");
                if(edit.seed.containsKey("kg"))form.option("withWeight","附上最近一次体重（"+formRaw(edit.seed.get("kg"))+" kg）");
            }else if(catalog)catalogFields(form,edit,food);
            else if(weight)form.field("kg","体重（kg）",formRaw(edit.seed.get("kg")),true);
            else if(edit.selected!=null&&edit.selected.startsWith("edit:")){
                form.field("name","运动名称",formRaw(edit.seed.get("name")),false);
                boolean timed=edit.seed.containsKey("minutes");
                form.field("amount",timed?"运动分钟":"完成数量",formRaw(edit.seed.get(timed?"minutes":"qty")),true);
                form.field("kcal","本次消耗（千卡）",formRaw(edit.seed.get("kcal")),true);
            }else if(edit.selected!=null){
                form.caption(formRaw(edit.seed.get("n")));
                if(edit.seed.containsKey("unit"))
                    form.field("qty","完成数量（"+formRaw(edit.seed.get("unit"))+"）",formRaw(edit.seed.get("per")),true);
                else {
                    form.field("minutes","运动分钟","60",true);
                    if(NativeBuiltinExercise.locator(edit.selected)){
                        form.caption("每小时估算 "+formRaw(edit.seed.get("kcalPerHour"))+" 千卡。附图请选本机表单，不会自动同步。");
                        form.field("overrideKcal","本次消耗（千卡）· 留空按分钟估算","",true);
                    }
                }
            }else{
                form.field("name","运动名称","",false);
                form.select("mode","计量方式",new String[]{"按时长","按数量"},new String[]{"time","unit"},"time");
                form.caption("只填写所选计量方式的数值。手填运动模板仅保存在本机。");
                form.field("kcalPerHour","按时长 · 每小时消耗（kcal）","",true);
                form.field("minutes","按时长 · 运动分钟","60",true);
                form.field("per","按数量 · 每份数量","10",true);
                form.field("unit","按数量 · 单位","次",false);
                form.field("kcalPer","按数量 · 每份消耗（kcal）","",true);
                form.field("qty","按数量 · 完成数量","10",true);
            }
            final java.util.concurrent.atomic.AtomicBoolean saving=new java.util.concurrent.atomic.AtomicBoolean();
            form.show(feed?"发文字动态":catalog?(food?"自建食物":"自建运动"):weight?"记录体重":"记录运动",fields->{
                if(!fixtureCurrent(opened)||page!=fixturePageEpoch.get())throw new IOException("这个编辑窗口已失效，请重新打开。");
                final NativeFixtureActions.RecordValues confirmed=flow.recordValues(edit,fields);
                if(!saving.compareAndSet(false,true))return;
                jobs.execute(()->{
                    try{
                        if(!fixtureCurrent(opened)||page!=fixturePageEpoch.get())return;
                        NativeMealJournal.LocalSave result=flow.saveRecord(edit,confirmed);
                        publishNativeSave(opened,kind,result.code,result.id,result.templateNeedsReview);
                        if("localPending".equals(result.code)&&fixtureCurrent(opened)&&page==fixturePageEpoch.get()){
                            try{
                                java.util.function.BooleanSupplier same=()->fixtureCurrent(opened)&&page==fixturePageEpoch.get();
                                NativeRecordGate.Outcome sent=flow.syncExactRecord(edit.table,result.id,same);
                                publishRecordReceipt(opened,page,edit.table,result.id,sent.name());
                            }catch(Exception uncertain){publishRecordReceipt(opened,page,edit.table,result.id,"UNCONFIRMED");}
                        }
                    }catch(Exception failed){publishNativeSave(opened,kind,"localNeedsReview",null);}
                    finally{finishEditorPrompt(opened);}
                });
            },()->{if(!saving.get())finishEditorPrompt(opened);},weight||feed||edit.selected!=null&&edit.selected.startsWith("edit:")?null:()->{
                if(fixtureCanPresent(opened)&&page==fixturePageEpoch.get()){
                    String id=selection==null?"null":JSONObject.quote(selection);
                    if(catalog) js("window.leanRestoreLegacyCatalogEditor && window.leanRestoreLegacyCatalogEditor("+
                        JSONObject.quote(kind)+","+JSONObject.quote(day)+","+id+")");
                    else js("window.leanRestoreLegacyExerciseEditor && window.leanRestoreLegacyExerciseEditor("+JSONObject.quote(day)+","+id+")");
                }
            });
            sourceReply(request,"editorOpened");
        });
    }
    private void catalogFields(NativeFixtureForm form,NativeFixtureActions.RecordEdit edit,boolean food){
        form.field("n","名称",formRaw(edit.seed.get("n")),false);
        if(food){
            form.caption("配照片可用本机表单。本入口只保存模板资料。");
            form.field("k","热量（kcal）",formRaw(edit.seed.get("k")),true);
            form.field("g","每份克重",edit.selected!=null?formRaw(edit.seed.get("g")):"100",true);
            String[] keys={"c","f","p"},labels={"碳水（g）","脂肪（g）","蛋白质（g）"};
            for(int i=0;i<keys.length;i++)form.field(keys[i],labels[i],edit.selected!=null?formRaw(edit.seed.get(keys[i])):"0",true);
        }else{
            boolean units=SevenRecordProjection.mode(edit.seed)==2;
            form.caption("已有模板如需切换计量方式，请用本机表单。");
            form.select("mode","计量方式",new String[]{"按时长","按数量"},new String[]{"time","unit"},units?"unit":"time");
            form.field("kcalPerHour","按时长 · 每小时消耗（kcal）",formRaw(edit.seed.get("kcalPerHour")),true);
            form.field("per","按数量 · 每份数量",units?formRaw(edit.seed.get("per")):"10",true);
            form.field("unit","按数量 · 单位",units?formRaw(edit.seed.get("unit")):"次",false);
            form.field("kcalPer","按数量 · 每份消耗（kcal）",formRaw(edit.seed.get("kcalPer")),true);
        }
    }
    private String formRaw(Object value){return value instanceof String||value instanceof Number?value.toString():"";}
    private void nativeSettingsDialog(int request,String kind)throws Exception{
        final NativeFixtureActions flow=fixtureActions;
        final long opened=fixtureActivityEpoch.get(),page=fixturePageEpoch.get();
        final java.util.function.BooleanSupplier same=()->fixtureActions==flow&&fixtureCurrent(opened)&&page==fixturePageEpoch.get();
        if(flow==null||!fixtureCurrent(opened)){sourceReply(request,"disabled");return;}
        if(!FIXTURE_EDITOR_KINDS.contains(kind)||"meal".equals(kind)){sourceReply(request,"rejected");return;}
        if(loginDialogActive.get()||!fixturePrompt.compareAndSet(false,true)){sourceReply(request,"busy");return;}
        final NativeFixtureActions.SettingsEdit confirm;
        final JSONObject doc;
        try{confirm=flow.settingsEditor();doc=flow.currentRecord(null);}
        catch(Exception blocked){fixturePrompt.set(false);sourceReply(request,"rejected");return;}
        final java.time.LocalDate today=rebuilt.ledgerToday();
        final JSONObject profile=doc.optJSONObject("profile");
        final List<NativeProfileFields.Field> requested=NativeProfileFields.controls(kind);
        final boolean recalculate="resetAuto".equals(kind);
        if(recalculate!=requested.isEmpty()){fixturePrompt.set(false);sourceReply(request,"rejected");return;}
        runOnUiThread(()->{
            if(!fixtureCanPresent(opened)||!same.getAsBoolean()){fixturePrompt.set(false);sourceReply(request,"stale");return;}
            NativeFixtureForm form=new NativeFixtureForm(MainActivity.this);
            if(recalculate)form.caption("每日消耗和蛋白质下限改为自动计算，热量缺口恢复为 500 kcal。今天起生效，过去的目标不变。");
            for(NativeProfileFields.Field field:requested){
                String prior=rawField(profile,field.key);
                if("sex".equals(field.key))form.select(field.key,field.label,new String[]{"请选择","男","女"},
                    new String[]{"","male","female"},prior);
                else form.field(field.key,field.label,prior,field.number);
                if(field.canReset())form.option("reset:"+field.key,"明确清除"+field.label);
            }
            final java.util.concurrent.atomic.AtomicBoolean saving=new java.util.concurrent.atomic.AtomicBoolean();
            form.show(recalculate?"按公式重算":kind.equals("weightGoal")?"体重目标":requested.get(0).label,fields->{
                if(!same.getAsBoolean())throw new IOException("这个编辑窗口已失效，请重新打开。");
                Map<String,Object> changes=new LinkedHashMap<>();
                Set<String> resets=new LinkedHashSet<>();
                if(recalculate){
                    if(!fields.isEmpty()||!today.equals(rebuilt.ledgerToday()))throw new IOException("日期已变化，请重新打开。");
                    NativeProfileFields.resetFormula(changes,resets);
                }
                for(NativeProfileFields.Field field:requested){
                    String value=fields.get(field.key),prior=rawField(profile,field.key);
                    if("true".equals(fields.get("reset:"+field.key)))resets.add(field.key);
                    else if(value!=null&&!value.equals(prior)&&!value.isEmpty())changes.put(field.key,field.parse(value,today));
                    else if(requested.size()==1&&value!=null&&value.isEmpty()&&!prior.isEmpty())
                        throw new IOException("留空不等于清除。请填写数值或明确选择清除。");
                }
                if(changes.isEmpty()&&resets.isEmpty())throw new IOException("没有需要保存的改动。");
                if(!saving.compareAndSet(false,true))return;
                jobs.execute(()->{
                    try{
                        if(!same.getAsBoolean())return;
                        NativeSettingsJournal.Local result=flow.saveProfileAndBudget(confirm,changes,resets,today,same);
                        publishNativeSave(opened,kind,result.code,null);
                        if("localSettingsPending".equals(result.code)&&same.getAsBoolean()&&flow.transportUsable()){
                            try{
                                NativeSettingsGate.Status sent=result.currentGrant==null?flow.sendPendingSettings(same):
                                    flow.syncNativeSettingOnly(result.currentGrant);
                                if(sent!=null)publishFixtureNetworkState(opened,sent.name());
                            }
                            catch(Exception uncertain){publishFixtureNetworkState(opened,"UNCONFIRMED");}
                        }
                    }catch(Exception failed){publishNativeSave(opened,kind,"localNeedsReview",null);}
                    finally{finishEditorPrompt(opened);}
                });
            },()->{if(!saving.get())finishEditorPrompt(opened);});
            sourceReply(request,"editorOpened");
        });
    }
    private String expiredNewMealMessage(){return "编辑窗口已失效。这条饮食没有保存，请返回当前账本重新记录。";}
    private void publishNativeSave(long opened,String kind,String code,String rowId){publishNativeSave(opened,kind,code,rowId,false);}
    private void publishNativeSave(long opened,String kind,String code,String rowId,boolean templateNeedsReview){
        if(!fixtureCurrent(opened))return;
        boolean saved=Arrays.asList("recovered","localPending","localSavedUnqueued","localPendingReview","localSettingsPending","localSettingsUnqueued","localSettingsBudgetReview").contains(code);
        runOnUiThread(()->{
            if(!fixtureCanPresent(opened))return;
            String message=saved?"已保存在本机，未确认同步。":
                "localMealFormExpired".equals(code)?expiredNewMealMessage():
                "exerciseQueueFull".equals(code)?"运动待同步队列已满。请先联网核对；这次没有保存。":
                "quickFull".equals(code)?"已有 512 条待同步饮食，请联网同步后再记。这次没有保存。":
                "quickReview".equals(code)?"请先核对这条饮食的同步冲突。这次没有保存。":
                "这次修改需核对，没有确认同步。";
            if(saved&&templateNeedsReview)message+="exercise".equals(kind)?"本机运动模板需核对。":"本机食物模板需核对。";
            if(templateNeedsReview||code.endsWith("Review")||code.endsWith("Unqueued")||
               !saved&&!"noLocalChange".equals(code))
                android.widget.Toast.makeText(MainActivity.this,message,android.widget.Toast.LENGTH_SHORT).show();
            try{
                String cloud=code.endsWith("Unqueued")?"localOnly":code.endsWith("Review")?"review":saved?"unconfirmed":"review";
                String value=new JSONObject().put("kind",kind).put("code",code).put("savedLocal",saved)
                    .put("cloud",cloud).put("id",rowId).put("templateNeedsReview",templateNeedsReview).toString();
                js("window.leanNativeSaveResult && window.leanNativeSaveResult("+value+")");
            }catch(Exception ignored){}
        });
    }
    private String backgroundRecordStatus(NativeRecordGate.Outcome status){
        return status==NativeRecordGate.Outcome.APPLIED_CLOUD||status==NativeRecordGate.Outcome.ALREADY_VISIBLE?
            "BACKGROUND_RECORDS_CONFIRMED":status.name();
    }
    private void publishRecordReceipt(long opened,long page,String table,String id,String code){
        if(id==null)return;
        runOnUiThread(()->{
            if(fixtureCanPresent(opened)&&page==fixturePageEpoch.get())
                js("window.leanNativeSyncResult?.("+JSONObject.quote(code)+",{id:"+JSONObject.quote(id)+",table:"+JSONObject.quote(table)+"})");
        });
    }
    private void nativeRecordDelete(int request,String table,String label,String id,long opened,long page){
        final NativeFixtureActions flow=fixtureActions;
        java.util.function.BooleanSupplier same=()->fixtureActions==flow&&shortcutReady(opened,page);
        if(flow==null||!same.getAsBoolean()||!NativeMealDeletions.validId(id)){sourceReply(request,"rejected");return;}
        if(!fixturePrompt.compareAndSet(false,true)){replyLoginPage(request,page,"busy");return;}
        try{
            if(!same.getAsBoolean()){replyLoginPage(request,page,"stale");return;}
            final NativeMealJournal.LocalSave result;
            try{result=flow.deleteRecord(table,label,id);}
            catch(Exception failed){replyLoginPage(request,page,"localNeedsReview");return;}
            replyLoginPage(request,page,result.code);
            if(result.id!=null&&same.getAsBoolean()&&"localPending".equals(result.code)){
                jobs.execute(()->{
                    if(!same.getAsBoolean())return;
                    try{publishRecordReceipt(opened,page,table,id,flow.syncExactRecord(table,id,same).name());}
                    catch(Exception uncertain){publishRecordReceipt(opened,page,table,id,"UNCONFIRMED");}
                });
            }
        }catch(RejectedExecutionException stopped){/* durable local result already returned */}
        finally{finishEditorPrompt(opened);}
    }
    private void publishFixtureNetworkState(long opened,String code){
        runOnUiThread(()->{
            if(fixtureCanPresent(opened))js("window.leanNativeSyncResult && window.leanNativeSyncResult("+JSONObject.quote(code)+")");
        });
    }
    private void replyLoginPage(int id,long page,String code){
        runOnUiThread(()->{if(!gone&&web!=null&&page==fixturePageEpoch.get()&&homeUrl.equals(web.getUrl()))
            sourceReply(id,code);});
    }
    private void sourceReply(int id,String code){
        try{answer(id,reply(ok().put("code",code)));}catch(Exception failure){answer(id,fail(failure));}
    }

    private void js(String script) {
        runOnUiThread(()->{ if(!gone && web!=null) web.evaluateJavascript(script,null); });
    }
    void resume() {
        fixtureForeground=true;
        if(formalConnectivity!=null)formalConnectivity.start();
        fixtureDelivery.activate(fixtureActivityEpoch.get(),fixturePageEpoch.get());
        if(fixtureActions!=null){
            if(!pendingCloud())fixtureActions.enterForeground(fixtureActivityEpoch.get());
            sweepAndDrainMeals();
            js("window.leanSyncLifecycle && window.leanSyncLifecycle(true)");
        }
    }
    void pause() {
        fixtureForeground=false;clearConflictEvidence();
        mealTouch.clear();
        if(quickReviewDialog!=null)quickReviewDialog.dismiss();
        invalidateScopedDeleteReviewUi();
        if(shortcutDialog!=null)shortcutDialog.dismiss();
        if(cloudPrimary!=null)cloudPrimary.cancel();
        if(formalConnectivity!=null)formalConnectivity.stop();
        closeLoginDialog();
        if(favoriteHeader!=null)favoriteHeader.hide(false);
        if(securityDialog!=null)securityDialog.close();
        fixtureDelivery.activate(fixtureActivityEpoch.incrementAndGet(),fixturePageEpoch.get());
        if(fixtureActions!=null)fixtureActions.onBackground();
        if(rebuilt!=null)rebuilt.invalidateVerified();
        if(isolatedBootstrap!=null)isolatedBootstrap.cancel();
        if (web!=null) js("window.leanFlush && window.leanFlush()");
    }
    void back() {
        if(switching||gone||accountChanging.get())return;
        if(web==null) { finish(); return; }
        if(favoriteHeader!=null)favoriteHeader.hide(true);
        web.evaluateJavascript("typeof window.leanBack === 'function' ? window.leanBack() : null", r -> {
            if("false".equals(r) && !gone && !switching && !accountChanging.get() && fixtureForeground) {
                js("window.leanFlush && window.leanFlush()");
                moveTaskToBack(true);
            }
        });
    }
    void close() {
        localActions.close();
        if(formalConnectivity!=null)formalConnectivity.stop();
        gone=true; invalidateScopedDeleteReviewUi(); if(cloudPrimary!=null)cloudPrimary.cancel(); closeLoginDialog(); fixtureForeground=false; fixtureActivityEpoch.incrementAndGet(); if(securityDialog!=null)securityDialog.close(); if(fixtureActions!=null)fixtureActions.closeForeground(); if(isolatedBootstrap!=null)isolatedBootstrap.cancel(); if(rebuilt!=null)rebuilt.signOut(); jobs.shutdown();
        if(photo!=null) { photo.onReceiveValue(null); photo=null; }
        if(favoriteHeader!=null){favoriteHeader.hide(false);favoriteHeader=null;}
        if(web!=null){
            web.removeJavascriptInterface("LeanAndroid");
            if(web.getParent() instanceof ViewGroup)((ViewGroup)web.getParent()).removeView(web);
            web.destroy();web=null;
        }
    }
    private void answer(int id,String response) {
        if(!gone) js("window.leanResult && window.leanResult("+id+","+response+")");
    }
    private String asset(String p) throws Exception { return Journal.text(Journal.read(getAssets().open(p),4*1024*1024)); }
    public final class Adapter {
        @JavascriptInterface public String call(String op,String args) {
            try {
                if(switching||gone)throw new IOException("正在切换账本，请稍候");
                JSONArray a=new JSONArray(args);
                if(pendingCloud()&&!Arrays.asList("cloudAreaInfo","loadData","loadFoods","loadExercises","canAutoSaveGoals",
                    "foregroundRendererReady","favoriteLocalPresentation","syncCancel","about").contains(op))
                    throw new IOException("请先恢复独立云账，或返回本机记录");
                switch(op) {
                    case "cloudAreaInfo":
                        if(a.length()!=0)throw new IOException("不支持的操作");
                        return reply(cloudAreaStatus());
                    case "mealDeletionStatus":{
                        if(a.length()!=0||areaReadFailed||area==null)throw new IOException("当前账本未就绪。");
                        if(!area.cloud)return reply(null);
                        if(fixtureActions==null)throw new IOException("当前同步不可用。");
                        return reply(new JSONObject(fixtureActions.deletes.status()));
                    }
                    case "acceptMealDeletions":{
                        if(a.length()!=0||area==null||!area.cloud||fixtureActions==null)return reply(ok().put("code","review"));
                        if(fixturePrompt.get()||loginDialogActive.get())return reply(ok().put("code","waitForEditor"));
                        // Status pings never mutate the journal. Rendering uses the regular authenticated offer.
                        return reply(ok().put("code","current"));
                    }
                    case "acceptQuickReview":{
                        final long activity=fixtureActivityEpoch.get(),screen=fixturePageEpoch.get();
                        if(!shortcutReady(activity,screen)||fixturePrompt.get()||a.length()!=1||!(a.opt(0) instanceof String))
                            return reply(ok().put("code","review"));
                        Map<String,Object> chosen=fixtureActions.acceptQuickReview(a.getString(0),()->
                            shortcutReady(activity,screen)&&!fixturePrompt.get()&&currentZoneMayConnect());
                        if(chosen==null)return reply(ok().put("code","review"));
                        return reply(ok().put("code","applied").put("localData",
                            new JSONObject(Journal.text(R1Json.bytes(chosen,Journal.MAX_DOC)))));
                    }
                    case "scopedDeleteReviewRows":{
                        NativeFixtureActions flow=fixtureActions;
                        long activity=fixtureActivityEpoch.get(),screen=fixturePageEpoch.get();
                        if(a.length()!=0||flow==null||!shortcutReady(activity,screen)||!flow.active())
                            return reply(new JSONArray());
                        List<Map<String,Object>> rows=flow.scopedDeleteReview.list();
                        if(!shortcutReady(activity,screen)||flow!=fixtureActions||!flow.active())
                            return reply(new JSONArray());
                        return reply(new JSONArray(rows));
                    }
                    case "acceptScopedDeleteReview":{
                        NativeFixtureActions flow=fixtureActions;
                        long activity=fixtureActivityEpoch.get(),screen=fixturePageEpoch.get();
                        java.util.function.BooleanSupplier live=()->
                            !fixturePrompt.get()&&scopedDeleteReviewCurrent(flow,activity,screen);
                        if(!live.getAsBoolean()||a.length()!=1||!(a.opt(0) instanceof String)||
                           !NativeMealDeletions.validId(a.getString(0)))
                            return reply(ok().put("code","review"));
                        boolean applied=flow.scopedDeleteReview.apply(a.getString(0),live);
                        return reply(ok().put("code",applied?"applied":"review"));
                    }
                    case "quickMealStatus":{
                        return reply(a.length()==0&&fixtureActions!=null?new JSONObject(fixtureActions.quick.status()):new JSONObject());
                    }
                    case "mealShortcutBegin":{
                        final long life=fixtureActivityEpoch.get(),screen=fixturePageEpoch.get();
                        if(!shortcutReady(life,screen)||fixturePrompt.get()||a.length()!=2||
                            !(a.opt(0) instanceof String)||a.optJSONArray(1)==null||a.getJSONArray(1).length()!=6)return reply(null);
                        double[] rect=new double[6];for(int i=0;i<6;i++)rect[i]=a.getJSONArray(1).getDouble(i);
                        return reply(mealTouch.bind(life,screen,SystemClock.uptimeMillis(),a.getString(0),rect));
                    }
                    case "mealShortcutTap":{
                        final long life=fixtureActivityEpoch.get(),screen=fixturePageEpoch.get();
                        NativeFixtureActions flow=fixtureActions;
                        java.util.function.BooleanSupplier open=()->fixtureActions==flow&&shortcutReady(life,screen)&&
                            !fixturePrompt.get()&&currentZoneMayConnect();
                        if(!open.getAsBoolean()||a.length()!=1||!(a.opt(0) instanceof String))return reply(ok().put("code","stale"));
                        String locator=mealTouch.consume(life,screen,SystemClock.uptimeMillis(),a.getString(0));
                        if(locator==null)return reply(ok().put("code","stale"));
                        NativeQuickMeal.Chosen chosen=flow.chooseShortcut(locator);
                        if("custom".equals(chosen.action))return reply(ok().put("code","stale"));
                        NativeMealJournal.LocalSave result=flow.saveShortcut(chosen,0,open);
                        String receipt=UUID.randomUUID().toString();
                        if("localPending".equals(result.code))queueShortcutSync(flow,life,screen,receipt,result.id);
                        return reply(ok().put("code",result.code).put("id",result.id).put("receipt",receipt));
                    }
                    case "catalogMealTap":{
                        final long life=fixtureActivityEpoch.get(),screen=fixturePageEpoch.get();
                        NativeFixtureActions flow=fixtureActions;
                        java.util.function.BooleanSupplier open=()->fixtureActions==flow&&shortcutReady(life,screen)&&
                            !fixturePrompt.get()&&currentZoneMayConnect();
                        if(!open.getAsBoolean()||a.length()!=1||!(a.opt(0) instanceof String))return reply(ok().put("code","stale"));
                        String locator=mealTouch.consume(life,screen,SystemClock.uptimeMillis(),a.getString(0));
                        if(locator==null)return reply(ok().put("code","stale"));
                        NativeMealJournal.LocalSave result=flow.addCatalogMeal(locator,open);
                        String receipt=UUID.randomUUID().toString();
                        if("localPending".equals(result.code))queueShortcutSync(flow,life,screen,receipt,result.id);
                        return reply(ok().put("code",result.code).put("id",result.id).put("receipt",receipt));
                    }
                    case "loadData": return reply(pendingCloud()?null:journal.load());
                    case "ledgerDate": return reply(rebuilt.ledgerToday().toString());
                    case "syncCancel":
                        if(cloudPrimary!=null)cloudPrimary.cancel();
                        rebuilt.invalidateVerified();
                        NativeBootstrap canceling=isolatedBootstrap;
                        if(canceling!=null)canceling.cancel();
                        return reply(true);
                    case "foregroundRendererReady":
                        if(pendingCloud())return reply(null);
                        if(fixtureActions==null||!fixtureForeground||a.length()!=0)return reply(null);
                        final long current=fixtureActivityEpoch.get(),page=fixturePageEpoch.get();
                        AndroidR1Foreground.Notice ready=fixtureDelivery.renderedReady(current,page);
                        if(fixturePageNeedsRead){
                            fixturePageNeedsRead=false;
                            jobs.execute(()->{if(!pendingCloud()&&fixtureCurrent(current)&&page==fixturePageEpoch.get())fixtureActions.enterForeground(current);});
                        }
                        return reply(ready==null?null:fixtureNotice(ready));
                    case "acceptForeground":
                        if(fixtureActions==null||!fixtureForeground||a.length()!=1||!(a.opt(0) instanceof String))
                            return reply(ok().put("code","review"));
                        if(fixturePrompt.get()||loginDialogActive.get())return reply(ok().put("code","waitForEditor"));
                        final long taking=fixtureActivityEpoch.get();
                        if(!fixtureDelivery.consume(taking,fixturePageEpoch.get(),a.getString(0)))return reply(ok().put("code","review"));
                        final NativeForegroundOffers.Accepted applied=fixtureActions.acceptForeground(a.getString(0),taking);
                        if(fixtureCurrent(taking))recordConflictEvidence(applied.notice);
                        if(applied.notice.code==AndroidR1Foreground.Notice.Code.EXPIRED){
                            jobs.execute(()->{if(fixtureCurrent(taking))fixtureActions.foregroundIdentityReady(taking);});
                            return reply(ok().put("code","review").put("revision",applied.notice.revision));
                        }
                        if(applied.local==null)return reply(ok().put("code",
                            applied.notice.code==AndroidR1Foreground.Notice.Code.CURRENT?"current":
                            applied.notice.code==AndroidR1Foreground.Notice.Code.LOCAL_PENDING?"localPending":"review")
                            .put("revision",applied.notice.revision));
                        return reply(ok().put("code","applied").put("revision",applied.notice.revision).put("localData",
                            new JSONObject(Journal.text(R1Json.bytes(applied.local,Journal.MAX_DOC)))));
                    case "syncFinish": return reply(ok().put("code","disabled"));
                    case "canAutoSaveGoals": return reply(journal.canAutoSaveGoals());
                    case "favoriteLocalPresentation":
                        if(a.length()!=0)throw new IOException("不支持的操作");
                        if(pendingCloud())return reply(new JSONObject().put("managed",false));
                        try{
                            if(favoriteEntry==null)throw new IOException("本机常吃需核对");
                            return reply(favoriteEntry.presentation());
                        }catch(Exception inspect){
                            return reply(new JSONObject().put("managed",true).put("ready",false));
                        }
                    case "saveData": {
                        boolean changedRecords=false;
                        synchronized(journal){
                            JSONObject payload=a.getJSONObject(0);
                            if(favoriteEntry!=null)favoriteEntry.protectGenericSave(payload);
                            else if(new JournalFirstPullStore(journal,activeMetadata).boundOwnerForFavoriteView()!=null)
                                throw new IOException("本机常吃需核对");
                            if(area==null||areaReadFailed)throw new IOException("当前账本未就绪。");
                            if(area.cloud){
                                Map<String,Object> prior=journal.data.isFile()?R1Json.object(Journal.read(journal.data)):
                                    Collections.singletonMap("meals",Collections.emptyList());
                                Map<String,Object> next=R1Json.object(payload.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
                                NativeMealDeletions.protectGenericSave(prior,next);
                                for(String table:java.util.Arrays.asList("meals","exercises","weights","customFoods"))
                                    if(!VerifiedBatch.same(prior.get(table),next.get(table)))changedRecords=true;
                                NativeExerciseOutbox.protectGenericSave(prior,next);
                                if(fixtureActions!=null)fixtureActions.protectPendingRecordRemovals(next);
                            }
                            journal.save(payload);
                        }
                        // Legacy editors can still use saveData for meals
                        // and for custom foods / exercises / weights (photo
                        // included). Recover any changed record table
                        // through the stranded sweep, after releasing the
                        // Journal lock, so those rows get tickets and push.
                        if(changedRecords&&fixtureActions!=null)sweepAndDrainMeals();
                        return reply(true);
                    }
                    case "loadFoods": return "{\"ok\":true,\"value\":"+asset("data/foods.json")+"}";
                    case "loadExercises": return "{\"ok\":true,\"value\":"+asset("data/exercises.json")+"}";
                    case "addImage": return reply(ok().put("file",journal.addImage(a.getString(0))));
                    case "readImage": return reply(journal.readImage(a.getString(0)));
                    case "deleteImage": return reply(journal.discard(a.getString(0)));
                    case "about":
                        String installedVersion=getPackageManager().getPackageInfo(getPackageName(),0).versionName;
                        String note="Lean"+(installedVersion==null||installedVersion.trim().isEmpty()?"":" · "+installedVersion)+" Android\n记录保存在当前手机的应用私有目录，备份与导出使用系统文件选择器。\n\n"+asset("NOTICE.md")+"\n\n"+asset("LICENSE");
                        runOnUiThread(()->{ if(!gone) new AlertDialog.Builder(MainActivity.this).setTitle("许可与数据来源").setMessage(note).setPositiveButton("关闭",null).show(); });
                        return reply(true);
                    default: throw new IOException("不支持的操作");
                }
            } catch(Exception e) { return fail(e); }
        }
        @JavascriptInterface public void request(int id,String op,String args) {
            final long sourcePage=fixturePageEpoch.get();
            if(gone)return;
            if(switching){replyLoginPage(id,sourcePage,"cloudAreaSwitching");return;}
            final long sourceActivity=fixtureActivityEpoch.get();
            final Executor executor=localActions.forRequest(op,jobs);
            try{executor.execute(()->{
                try {
                    if(gone||sourcePage!=fixturePageEpoch.get())return;
                    if(executor!=jobs&&!fixtureCurrent(sourceActivity)){replyLoginPage(id,sourcePage,"stale");return;}
                    if(switching){replyLoginPage(id,sourcePage,"cloudAreaSwitching");return;}
                    JSONArray a=new JSONArray(args);
                    if(pendingCloud()&&!Arrays.asList("cloudAreaSwitch","syncStatus","syncLogin","syncSignOut",
                        "backupInfo").contains(op)){
                        sourceReply(id,"cloudAreaActivationPending");return;
                    }
                    Object val;
                    switch(op) {
                        case "cloudAreaSwitch":
                            if(a.length()!=0){val=ok().put("code","rejected");break;}
                            val=ok().put("code","disabled");break;
                        case "syncStatus":
                            boolean injected=cloudPrimary!=null;
                            boolean verified=area.cloud&&fixtureActions!=null&&fixtureActions.active();
                            boolean canSignOut=area.cloud;
                            boolean nativeEditors=area.cloud&&fixtureActions!=null&&fixtureActions.hasLocalOwner();
                            String statusCode=injected?(area.cloud?(verified?isolatedStatus:"offline"):areaReadFailed?"loginCloudUnconfirmed":"off"):"disabled";
                            val=ok().put("code",statusCode).put("loginMode",area.cloud?"bound":"restore").put("active",verified).put("available",injected)
                                .put("ledgerMode",area.cloud?"cloud":"guest").put("pullState",pullState)
                                .put("accountName",area.cloud?selection.accountName:JSONObject.NULL)
                                .put("canSignOut",canSignOut).put("nativeEditors",nativeEditors)
                                .put("nativeEditorKinds",nativeEditors?new JSONArray(FIXTURE_EDITOR_KINDS):new JSONArray())
                                .put("recordEditorKinds",nativeEditors?new JSONArray(Arrays.asList("exercise","weight","customFood","customExercise","feedText")):new JSONArray())
                                .put("nativeFavoriteHeader",nativeEditors&&isolatedFavoriteHost!=null)
                                .put("nativeManagedSync",injected).put("offlineUnverified",canSignOut&&!verified)
                                .put("conflictState",verified?verifiedConflictState:"unknown")
                                .put("conflictSameAccount",verified&&!"unknown".equals(verifiedConflictState))
                                .put("securityAvailable",injected)
                                .put("conflictCount",verified?verifiedConflictCount:0);break;
                        case "favoriteHeaderLayout": {
                            if(a.length()!=4||!(a.opt(0) instanceof Number)||!(a.opt(1) instanceof Number)||
                               !(a.opt(3) instanceof Boolean)){val=false;break;}
                            final long serial=a.getLong(0),openEpoch=fixtureActivityEpoch.get(),page=fixturePageEpoch.get();
                            final int index=a.getInt(1);
                            final boolean focused=a.getBoolean(3);
                            final JSONArray b=a.optJSONArray(2);
                            final NativeFavoriteHeader.Slot slot=b!=null&&b.length()==6 ?
                                new NativeFavoriteHeader.Slot(b.optDouble(0),b.optDouble(1),b.optDouble(2),
                                    b.optDouble(3),b.optDouble(4),b.optDouble(5)):null;
                            runOnUiThread(()->{
                                final NativeFavoriteHeader.Host host=isolatedFavoriteHost;
                                boolean shown=false;
                                try {
                                    if(web!=null&&favoriteHeader!=null&&page==fixturePageEpoch.get()&&
                                       openEpoch==fixtureActivityEpoch.get()&&fixtureForeground&&homeUrl.equals(web.getUrl()))
                                        shown=favoriteHeader.show(host,index,serial,slot,focused);
                                    answer(id,reply(shown));
                                }catch(Exception unavailable){
                                    if(favoriteHeader!=null)favoriteHeader.hide(true);
                                    try{answer(id,reply(false));}catch(Exception ignored){}
                                }
                            });
                            return;
                        }
                        // Native owns account fields and the fixed endpoint. This bridge action carries no data.
                        case "syncLogin":
                            if(a.length()!=0){val=ok().put("code","rejected");break;}
                            sourceLogin(id,sourceActivity,sourcePage);return;
                        case "syncSecurity":
                            if(a.length()!=0){val=ok().put("code","rejected");break;}
                            if(area.cloud)nativeSecurityDialog(id);else guestSecurityDialog(id);
                            return;
                        case "syncEvents": case "syncRestartEvents":
                        case "syncPrepare": val=ok().put("code","disabled"); break;
                        case "syncSignOut":
                            if(a.length()!=0){val=ok().put("code","rejected");break;}
                            if(fixtureActions==null){val=ok().put("code","disabled");break;}
                            nativeLogoutDialog(id);return;
                        case "deleteExercise":
                            if(!area.cloud||a.length()!=2||!(a.opt(0) instanceof String)||!(a.opt(1) instanceof String)){
                                val=ok().put("code","rejected");break;
                            }
                            nativeRecordDelete(id,"exercises",a.getString(0),a.getString(1),sourceActivity,sourcePage);return;
                        case "deleteRecord":
                            if(!area.cloud||a.length()!=3||!(a.opt(0) instanceof String)||!(a.opt(1) instanceof String)||!(a.opt(2) instanceof String)){
                                val=ok().put("code","rejected");break;
                            }
                            nativeRecordDelete(id,a.getString(0),a.getString(1),a.getString(2),sourceActivity,sourcePage);return;
                        case "openMealDeletion":
                            if(a.length()!=2||!(a.opt(0) instanceof String)||!(a.opt(1) instanceof String)){
                                val=ok().put("code","rejected");break;
                            }
                            nativeDeleteDialog(id,a.getString(0),a.getString(1),sourceActivity,sourcePage);return;
                        case "openScopedDeleteReview":
                            if(a.length()!=2||!(a.opt(0) instanceof String)||!(a.opt(1) instanceof String)){
                                val=ok().put("code","rejected");break;
                            }
                            scopedDeleteReviewForm(id,a.getString(0),a.getString(1));return;
                        case "openQuickReview":
                            if(a.length()!=2||!(a.opt(0) instanceof String)||!(a.opt(1) instanceof String)){
                                val=ok().put("code","rejected");break;
                            }
                            quickReviewForm(id,a.getString(0),a.getString(1));return;
                        case "openQuickMealForm":
                            if(a.length()!=1||!(a.opt(0) instanceof String)){val=ok().put("code","rejected");break;}
                            nativeShortcutForm(id,a.getString(0));return;
                        case "openFixtureMealEditor":
                            if(a.length()!=2||!(a.opt(0) instanceof String)||!(a.isNull(1)||a.opt(1) instanceof String)){
                                val=ok().put("code","rejected");break;
                            }
                            nativeMealDialog(id,a.getString(0),a.isNull(1)?null:a.getString(1));return;
                        case "openFixtureRecordEditor":
                            if(a.length()!=3||!(a.opt(0) instanceof String)||!(a.opt(1) instanceof String)||!(a.isNull(2)||a.opt(2) instanceof String)){
                                val=ok().put("code","rejected");break;
                            }
                            nativeRecordDialog(id,a.getString(0),a.getString(1),a.isNull(2)?null:a.getString(2));return;
                        case "openFixtureSettingsEditor":
                            if(a.length()!=1||!(a.opt(0) instanceof String)){val=ok().put("code","rejected");break;}
                            nativeSettingsDialog(id,a.getString(0));return;
                        case "syncRead":
                            final long reading=fixtureActivityEpoch.get();
                            NativeBootstrap checking=isolatedBootstrap;
                            if(checking!=null){
                                NativeBootstrap.ReadResult read=fixtureActions==null?checking.refreshBound():fixtureActions.recheckIdentity(()->fixtureCurrent(reading));
                                if(fixtureCurrent(reading)&&!"stale".equals(read.code))isolatedStatus=read.code;
                                val=ok().put("code",read.code).put("revision",read.revision);
                            }else{
                                RebuiltSync.Result pulled=rebuilt.pull();
                                val=ok().put("code",pulled.code).put("revision",pulled.revision);
                            }
                            break;
                        case "backupInfo": val=pendingCloud()?ok().put("valid",false):info(); break;
                        case "listBackups": val=listBackups(); break;
                        case "collectImages":
                            // An unverified orphan can prove prior local storage. Do not quietly erase it
                            // and then present the device as empty on a later restore attempt.
                            val=ok().put("removed",journal.collectAutomatic(a.getJSONArray(0),fixtureActions!=null&&fixtureActions.active()));
                            break;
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
                            Journal.require(!loginDialogActive.get()&&!accountChanging.get()&&fixturePrompt.compareAndSet(false,true),
                                "请等待当前记录保存或登录结束。");
                            try{
                                rebuilt.invalidateVerified();
                                if(isolatedBootstrap!=null)isolatedBootstrap.cancel();
                                if(fixtureActions!=null)fixtureActivityEpoch.incrementAndGet();
                                if(fixtureActions!=null)fixtureActions.restoreThroughNative(()->journal.restore(inspected));
                                else journal.restore(inspected);
                                inspected=null; inspectedToken=null;
                            }finally{fixturePrompt.set(false);}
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
            });}catch(RejectedExecutionException stopped){replyLoginPage(id,sourcePage,"stale");}
        }
    }
    private Uri tree() { String uri=prefs.getString("tree",""); return uri.isEmpty()?null:Uri.parse(uri); }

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
                    .putExtra(Intent.EXTRA_TITLE,kind==CSV?"lean-"+LocalDate.now(RebuiltSync.LEDGER_ZONE)+".csv":backupName());
                startActivityForResult(i,kind);
            } catch(Exception ex) { jobId=-1; csv=null; answer(id,fail(ex)); }
        });
    }
    void activityResult(int kind,int result,Intent data) {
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
}
