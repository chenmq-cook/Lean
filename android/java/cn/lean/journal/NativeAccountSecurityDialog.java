package cn.lean.journal;
import android.app.Activity;
import android.app.AlertDialog;
import android.text.InputType;
import android.text.Editable;
import android.widget.EditText;
import android.widget.LinearLayout;
import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/** Native-only controls. Activity may open this with a zero-argument appassets route. */
final class NativeAccountSecurityDialog {
    interface Host {
        /** Captures owner/session, current page/window and restore generation in an opaque object. */
        Object fence();
        boolean current(Object captured);
        boolean hasVerifiedSession();
        AndroidR1Transport.Verified verified(Object captured) throws IOException;
        /** Route only exact successful reset through existing local authority fence; never clear a ledger. */
        void resetConfirmed(Object captured);
        boolean online();
    }
    private final Activity activity;
    private final Executor jobs;
    private final AndroidR1AccountSecurity wire;
    private final Host host;
    private final AtomicBoolean busy=new AtomicBoolean();
    NativeAccountSecurityDialog(Activity a,Executor j,AndroidR1AccountSecurity w,Host h){activity=a;jobs=j;wire=w;host=h;}
    private AlertDialog menu;
    private final java.util.ArrayList<AlertDialog> children=new java.util.ArrayList<>();
    void close(){if(menu!=null)menu.dismiss();else closeChildren();}
    private void closeChildren(){
        for(AlertDialog child:new java.util.ArrayList<>(children))child.dismiss();
        children.clear();
    }
    private void showChild(AlertDialog child,Runnable cleanup){
        children.add(child);
        child.setOnDismissListener(x->{children.remove(child);if(cleanup!=null)cleanup.run();});
        child.show();
    }
    void open(Runnable closed){
        Object scope=host.fence();
        if(!host.current(scope)||activity.isFinishing()){closed.run();return;}
        boolean signed=host.hasVerifiedSession();
        String[] actions=signed?new String[]{"登录设备","修改密码"}:new String[]{"申请找回","已有恢复码，重置密码"};
        menu=new AlertDialog.Builder(activity).setTitle("账号安全").setItems(actions,null)
            .setNegativeButton("关闭",null).create();
        menu.setOnDismissListener(d->{menu=null;closeChildren();closed.run();});
        menu.show();
        menu.getListView().setOnItemClickListener((adapter,view,which,row)->{
            if(!host.current(scope))return;
            if(signed){if(which==0)devices(scope);else form(scope,1);}
            else form(scope,which==0?2:3);
        });
    }
    interface Job {Runnable run()throws Exception;}
    // Check after queueing, immediately before handing control to the transport.
    static Runnable dispatchQueued(BooleanSupplier current,BooleanSupplier online,Job work,Runnable offline)throws Exception{
        if(!current.getAsBoolean())return null;
        if(!online.getAsBoolean())return offline;
        return work.run();
    }
    private void perform(Object scope,Job work,Runnable cleanup){
        if(!host.current(scope)||!host.online()||!busy.compareAndSet(false,true)){
            cleanup.run();if(host.current(scope)&&!host.online())notice("当前离线，未发送。",scope);return;
        }
        try{
            jobs.execute(()->{
                Runnable result=null;
                try{result=dispatchQueued(()->host.current(scope),host::online,work,()->notice("当前离线，未发送。",scope));}
                catch(AndroidR1Transport.Failure error){result=()->notice(message(error.problem),scope);}
                catch(Exception failure){result=()->notice("未能确认结果。请先核对，不要重复提交。",scope);}
                finally{cleanup.run();busy.set(false);}
                Runnable finalResult=result;
                if(finalResult!=null)activity.runOnUiThread(()->{if(host.current(scope)&&!activity.isFinishing())finalResult.run();});
            });
        }catch(RuntimeException rejected){
            cleanup.run();busy.set(false);notice("这次操作未发送，请稍后再试。",scope);
        }
    }
    private AndroidR1Transport.Verified checked(Object scope)throws IOException{
        AndroidR1Transport.Verified verified=host.verified(scope);
        if(!host.current(scope))throw new IOException("stale native security scope");
        return verified;
    }
    private void devices(Object scope){
        perform(scope,()->{
            List<AndroidR1AccountSecurity.Device> rows=wire.sessions(checked(scope));
            return ()->{
                String[] titles=new String[rows.size()];
                for(int i=0;i<rows.size();i++){AndroidR1AccountSecurity.Device d=rows.get(i);titles[i]=d.name+(d.current?"（当前设备）":"");}
                showChild(new AlertDialog.Builder(activity).setTitle("登录设备").setItems(titles,(d,i)->{
                    AndroidR1AccountSecurity.Device item=rows.get(i);
                    if(item.current){notice("本机请从账号页退出。",scope);return;}
                    if(!host.current(scope))return;
                    showChild(new AlertDialog.Builder(activity).setTitle("移除此设备？").setMessage(item.name)
                        .setPositiveButton("移除",(x,y)->perform(scope,()->{
                            wire.revoke(checked(scope),item);return ()->notice("该设备已退出。",scope);
                        },()->{})).setNegativeButton("取消",null).create(),null);
                }).setNegativeButton("关闭",null).create(),null);
            };
        },()->{});
    }
    private EditText input(String label,boolean secret){
        EditText e=new EditText(activity);e.setHint(label);e.setSingleLine();
        if(secret){e.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_PASSWORD);
            e.setImportantForAutofill(android.view.View.IMPORTANT_FOR_AUTOFILL_NO);}
        return e;
    }
    private static char[] consume(EditText view){
        if(view==null)return new char[0];
        Editable value=view.getText();char[] chars=new char[value.length()];
        value.getChars(0,value.length(),chars,0);value.clear();return chars;
    }
    private void form(Object scope,int action){
        LinearLayout fields=new LinearLayout(activity);fields.setOrientation(LinearLayout.VERTICAL);
        EditText first=input(action==1?"当前密码":action==2?"账号":"人工核验后获得的恢复码",action!=2);
        EditText second=action==2?null:input("新密码",true);
        fields.addView(first);if(second!=null)fields.addView(second);
        String title=action==1?"修改密码":action==2?"申请找回":"重置密码";
        AlertDialog dialog=new AlertDialog.Builder(activity).setTitle(title).setView(fields)
            .setPositiveButton(action==2?"提交申请":"确认", (d,w)->{
                String username=action==2?first.getText().toString():null;
                final char[] a=consume(first),b=consume(second);
                perform(scope,()->{
                    if(action==1){
                        int count=wire.change(checked(scope),a,b);
                        return ()->notice("密码已改，当前设备保持登录；其他退出设备："+count+" 台。",scope);
                    }
                    if(action==2){wire.requestRecovery(username);return ()->notice("申请已受理。请按约定私下完成管理员核验；此处不会发码。",scope);}
                    wire.reset(a,b);
                    return ()->{notice("密码已重置，请重新登录。",scope);host.resetConfirmed(scope);};
                },()->{Arrays.fill(a,'\0');Arrays.fill(b,'\0');});
            }).setNegativeButton("取消",null).create();
        showChild(dialog,()->{first.getText().clear();if(second!=null)second.getText().clear();});
    }
    private void notice(String msg,Object scope){
        if(host.current(scope)&&!activity.isFinishing())showChild(new AlertDialog.Builder(activity).setMessage(msg).setPositiveButton("知道了",null).create(),null);
    }
    private static String message(AndroidR1Transport.Problem p){
        switch(p){
            case INVALID_CREDENTIALS:return "原密码不正确。";
            case INVALID_RECOVERY:return "恢复码不可用，请通过约定渠道重新核验。";
            case SESSION_NOT_FOUND:return "未找到该会话，请重新核对登录设备。";
            case UNAUTHORIZED:case EXPIRED_LOCAL:return "会话需要重新核验或登录。";
            case RATE_LIMITED:return "操作太频繁，请稍后再试。";
            case INPUT:return "输入不符合要求。";
            case AUTH_RESULT_UNKNOWN:return "网络回复未确认。请先核对，不要重复提交。";
            default:return "本次未能确认，请稍后核对。";
        }
    }
}
