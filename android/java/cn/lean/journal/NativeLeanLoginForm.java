package cn.lean.journal;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Build;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.Arrays;
import java.util.Objects;

/**
 * Native view only. MainActivity retains the account checks, scoped async
 * operation, result handling and secret ownership. No renderer or network.
 */
final class NativeLeanLoginForm {
    private static final int MATCH=ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WRAP=ViewGroup.LayoutParams.WRAP_CONTENT;

    interface Submit {
        /** A successful call transfers the array to the native caller, which must clear it. */
        void submit(String account,char[] password);
    }

    static final class Handle {
        final Dialog dialog;
        private final EditText account,password;
        private final TextView accountError,passwordError,status;
        private final Button confirm,cancel;
        private final String buttonLabel;
        private final Palette colors;
        private boolean busy,finished;

        Handle(Dialog dialog,EditText account,EditText password,TextView accountError,
                TextView passwordError,TextView status,Button confirm,Button cancel,String buttonLabel,Palette colors) {
            this.dialog=dialog;this.account=account;this.password=password;
            this.accountError=accountError;this.passwordError=passwordError;
            this.status=status;this.confirm=confirm;this.cancel=cancel;this.buttonLabel=buttonLabel;this.colors=colors;
        }
        /** The whole confirmation can only enter once until the native caller reports back. */
        void setBusy(boolean pending) {
            if(finished)return;
            busy=pending;
            account.setEnabled(!busy);
            password.setEnabled(!busy);
            confirm.setEnabled(!busy);
            // Keep an honest cancellation/return path while the operation is pending.
            cancel.setEnabled(true);
            confirm.setText(busy?"正在核对…":buttonLabel);
            if(busy){
                setMessage(accountError,null);setMessage(passwordError,null);
                showStatus("正在核对账号。",false);
            }else setMessage(status,null);
        }
        /** A recoverable failure keeps the account filled but never the old password. */
        void showError(String message) {
            if(finished)return;
            setBusy(false);
            clearSecret();
            showStatus(message==null||message.trim().isEmpty()?"暂时无法核对，请重试。":message,true);
            status.post(()->{
                if(!finished&&status.getVisibility()==View.VISIBLE)
                    status.requestRectangleOnScreen(new android.graphics.Rect(0,0,status.getWidth(),status.getHeight()));
            });
        }
        void clearSecret(){password.getText().clear();}
        private void showStatus(String message,boolean error){
            status.setTextColor(error?colors.error:colors.accent);
            status.setBackground(fill(error?colors.notice:colors.button,dp(status.getContext(),10)));
            setMessage(status,message);
        }
        private void close(){
            finished=true;
            clearSecret();
        }
        private void send(Submit submit) {
            if(busy||finished||!dialog.isShowing())return;
            String user=account.getText().toString().trim();
            if(user.isEmpty()){
                setMessage(accountError,"请输入 Lean 账号。");
                account.requestFocus();
                return;
            }
            Editable entered=password.getText();
            if(entered.length()==0){
                setMessage(passwordError,"请输入密码。");
                password.requestFocus();
                return;
            }
            char[] secret=new char[entered.length()];
            boolean handedOff=false;
            try{
                entered.getChars(0,secret.length,secret,0);
                clearSecret();
                setBusy(true);
                // An explicit valid submission may close the keyboard; an
                // unavailable IME must not bypass secret cleanup or login.
                try{
                    android.view.inputmethod.InputMethodManager ime=(android.view.inputmethod.InputMethodManager)
                        password.getContext().getSystemService(Context.INPUT_METHOD_SERVICE);
                    if(ime!=null&&password.getWindowToken()!=null)
                        ime.hideSoftInputFromWindow(password.getWindowToken(),0);
                }catch(RuntimeException noKeyboard){}
                submit.submit(user,secret);
                handedOff=true;
            }catch(RuntimeException unavailable){
                showError("暂时无法核对，请重试。");
            }finally{
                if(!handedOff)Arrays.fill(secret,'\0');
            }
        }
        private void dismissByUser(){dialog.cancel();}
    }

    /**
     * Creates but does not show the dialog. accountHint is optional placeholder
     * copy, not an account value. The Runnable is called once on actual dismiss.
     */
    static Handle create(Activity activity,boolean lookup,String accountHint,
                         Submit submit,Runnable dismissed) {
        Objects.requireNonNull(activity);Objects.requireNonNull(submit);
        final Palette colors=new Palette(isNight(activity));
        final Dialog dialog=new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setCancelable(true);
        dialog.setCanceledOnTouchOutside(false);

        final LinearLayout card=new LinearLayout(activity);
        card.setOrientation(LinearLayout.VERTICAL);
        int pad=dp(activity,22);
        card.setPadding(pad,pad,pad,dp(activity,18));
        card.setFocusableInTouchMode(true);
        card.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        card.setBackground(fill(colors.surface,dp(activity,24)));
        card.setClipToOutline(true);

        ScrollView scroll=new ScrollView(activity);
        scroll.setFillViewport(false);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setClipToPadding(false);
        LinearLayout body=new LinearLayout(activity);
        body.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(body,new ScrollView.LayoutParams(MATCH,WRAP));
        // Under adjustResize the form can scroll without losing the footer.
        card.addView(scroll,new LinearLayout.LayoutParams(MATCH,WRAP,1));

        LinearLayout brand=new LinearLayout(activity);
        brand.setGravity(Gravity.CENTER_VERTICAL);
        tintBrand(activity,brand,colors);
        body.addView(brand,new LinearLayout.LayoutParams(MATCH,WRAP));
        TextView heading=text(activity,lookup?"查看云账":"登录 Lean",27,colors.ink,true);
        if(Build.VERSION.SDK_INT>=28)heading.setAccessibilityHeading(true);
        add(body,heading,12);
        TextView note=text(activity,lookup?
            "仅核对云端，不恢复、不上传。本机记录、照片和草稿不变。":
            "登录后加载这个账号的云端账本。本机离线账本会保留，不会上传。",14,colors.muted,false);
        note.setLineSpacing(dp(activity,2),1.0f);
        add(body,note,7);

        EditText account=field(activity,colors,false,EditorInfo.IME_ACTION_NEXT,
            accountHint==null||accountHint.trim().isEmpty()?"输入 Lean 账号":accountHint);
        EditText password=field(activity,colors,true,EditorInfo.IME_ACTION_DONE,"输入密码");
        TextView accountError=message(activity,colors);
        TextView passwordError=message(activity,colors);
        addField(body,"Lean 账号",account,accountError,colors,20);
        addField(body,"密码",password,passwordError,colors,14);
        TextView status=message(activity,colors);
        status.setPadding(dp(activity,10),dp(activity,7),dp(activity,10),dp(activity,7));
        status.setBackground(fill(colors.notice,dp(activity,10)));
        add(body,status,8);

        final String action=lookup?"登录并查看云端":"登录";
        Button confirm=button(activity,action,colors,true);
        Button cancel=button(activity,"取消",colors,false);
        confirm.setId(View.generateViewId());
        cancel.setId(View.generateViewId());
        account.setNextFocusForwardId(password.getId());
        password.setNextFocusForwardId(confirm.getId());
        confirm.setNextFocusForwardId(cancel.getId());
        boolean stack=stackFooter(activity.getResources().getConfiguration().screenWidthDp,
                activity.getResources().getConfiguration().fontScale);
        LinearLayout footer=new LinearLayout(activity);
        footer.setGravity(Gravity.END|Gravity.CENTER_VERTICAL);
        footer.setOrientation(stack?LinearLayout.VERTICAL:LinearLayout.HORIZONTAL);
        if(stack){
            footer.addView(confirm,new LinearLayout.LayoutParams(MATCH,WRAP));
            LinearLayout.LayoutParams back=new LinearLayout.LayoutParams(MATCH,WRAP);
            back.topMargin=dp(activity,4);footer.addView(cancel,back);
        }else{
            footer.addView(cancel,new LinearLayout.LayoutParams(0,WRAP,1));
            LinearLayout.LayoutParams main=new LinearLayout.LayoutParams(0,WRAP,2.2f);
            main.leftMargin=dp(activity,8);footer.addView(confirm,main);
        }
        add(card,footer,18);
        dialog.setContentView(card);

        Handle result=new Handle(dialog,account,password,accountError,passwordError,
            status,confirm,cancel,action,colors);
        confirm.setOnClickListener(v->result.send(submit));
        cancel.setOnClickListener(v->result.dismissByUser());
        account.setOnEditorActionListener((v,id,event)->{
            if(!editorAction(id,event,EditorInfo.IME_ACTION_NEXT))return false;
            password.requestFocus();
            return true;
        });
        password.setOnEditorActionListener((v,id,event)->{
            if(!editorAction(id,event,EditorInfo.IME_ACTION_DONE))return false;
            result.send(submit);
            return true;
        });
        clearOnChange(account,accountError,status);
        clearOnChange(password,passwordError,status);

        dialog.setOnDismissListener(ignored->{
            result.close();
            if(dismissed!=null)dismissed.run();
        });
        Window w=dialog.getWindow();
        if(w!=null){
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            w.setDimAmount(.35f);
            w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE|
                WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
            w.setGravity(Gravity.CENTER);
        }
        // No initial focus/IME grab; touch or hardware navigation enters input.
        card.requestFocus();
        dialog.setOnShowListener(ignored->{
            if(w!=null)w.setLayout(dialogWidth(activity),WRAP);
        });
        return result;
    }

    // Decision helpers are pure; isolated JVM QA can test small dimensions.
    static boolean stackFooter(int widthDp,float fontScale){return widthDp<300||fontScale>=1.3f;}
    static int widthDp(int available){return Math.max(1,Math.min(440,available-2*(available<360?12:20)));}
    private static int dialogWidth(Activity a){
        int width=a.getResources().getConfiguration().screenWidthDp;
        if(width<=0)width=(int)(a.getResources().getDisplayMetrics().widthPixels/a.getResources().getDisplayMetrics().density);
        if(Build.VERSION.SDK_INT>=30){
            int bounds=a.getWindowManager().getCurrentWindowMetrics().getBounds().width();
            if(bounds>0)width=Math.min(width,(int)(bounds/a.getResources().getDisplayMetrics().density));
        }
        return dp(a,widthDp(width));
    }
    private static boolean editorAction(int id,KeyEvent e,int expected){
        if(e!=null&&e.getKeyCode()==KeyEvent.KEYCODE_ENTER)
            return e.getAction()==KeyEvent.ACTION_UP&&!e.isCanceled();
        return id==expected;
    }
    private static void tintBrand(Activity c,LinearLayout brand,Palette p){
        int avocado=c.getResources().getIdentifier("avocado","drawable",c.getPackageName());
        if(avocado!=0){
            ImageView picture=new ImageView(c);
            picture.setImageResource(avocado);
            picture.setScaleType(ImageView.ScaleType.FIT_CENTER);
            picture.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            LinearLayout.LayoutParams box=new LinearLayout.LayoutParams(dp(c,34),dp(c,34));
            box.rightMargin=dp(c,7);brand.addView(picture,box);
        }
        TextView name=text(c,"Lean",16,p.accent,true);
        name.setLetterSpacing(.035f);
        brand.addView(name,new LinearLayout.LayoutParams(WRAP,WRAP));
    }
    private static void addField(LinearLayout parent,String name,EditText field,TextView error,Palette p,int top){
        TextView label=text(parent.getContext(),name,14,p.ink,true);
        label.setLabelFor(field.getId());
        add(parent,label,top);
        add(parent,field,5);
        add(parent,error,4);
    }
    private static EditText field(Activity a,Palette p,boolean secret,int action,String hint){
        EditText f=new EditText(a);
        f.setId(View.generateViewId());
        f.setInputType(InputType.TYPE_CLASS_TEXT|(secret?InputType.TYPE_TEXT_VARIATION_PASSWORD:InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS));
        f.setImeOptions(action|EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        f.setSingleLine(true);f.setSaveEnabled(false);
        f.setTextColor(p.ink);f.setHintTextColor(p.muted);
        f.setTextSize(16);f.setHint(hint);f.setMinHeight(dp(a,52));
        f.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        f.setBackground(fieldBackground(a,p));
        f.setPadding(dp(a,12),dp(a,9),dp(a,12),dp(a,9));
        return f;
    }
    private static Button button(Activity a,String label,Palette p,boolean primary){
        Button b=new Button(a);
        b.setAllCaps(false);b.setText(label);b.setTextSize(16);
        b.setTypeface(Typeface.DEFAULT,primary?Typeface.BOLD:Typeface.NORMAL);
        b.setTextColor(new android.content.res.ColorStateList(
            new int[][]{new int[]{-android.R.attr.state_enabled},new int[0]},
            new int[]{p.muted,primary?p.onAccent:p.accent}));
        b.setMinHeight(dp(a,48));b.setMinimumHeight(dp(a,48));b.setMinWidth(0);b.setMinimumWidth(0);
        b.setPadding(dp(a,9),dp(a,8),dp(a,9),dp(a,8));
        b.setBackground(buttonBackground(a,p,primary));
        b.setStateListAnimator(null);
        return b;
    }
    private static TextView text(Context c,String s,int sp,int color,boolean bold){
        TextView v=new TextView(c);
        v.setText(s);v.setTextSize(sp);v.setTextColor(color);
        if(bold)v.setTypeface(Typeface.DEFAULT,Typeface.BOLD);
        return v;
    }
    private static TextView message(Context c,Palette p){
        TextView v=text(c,"",13,p.error,false);
        v.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        v.setVisibility(View.GONE);
        return v;
    }
    private static void setMessage(TextView field,String value){
        field.setText(value==null?"":value);
        field.setVisibility(value==null||value.isEmpty()?View.GONE:View.VISIBLE);
        if(field.getVisibility()==View.VISIBLE)field.sendAccessibilityEvent(android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED);
    }
    private static void clearOnChange(EditText field,TextView error,TextView status){
        field.addTextChangedListener(new TextWatcher(){
            @Override public void beforeTextChanged(CharSequence s,int start,int count,int after){}
            @Override public void onTextChanged(CharSequence s,int start,int before,int count){
                setMessage(error,null);setMessage(status,null);
            }
            @Override public void afterTextChanged(Editable e){}
        });
    }
    private static void add(LinearLayout root,View view,int margin){
        LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(MATCH,WRAP);
        p.topMargin=dp(root.getContext(),margin);root.addView(view,p);
    }
    private static GradientDrawable fill(int color,int radius){
        GradientDrawable d=new GradientDrawable();d.setColor(color);d.setCornerRadius(radius);return d;
    }
    private static GradientDrawable outline(int color,int radius,int edge,int size){
        GradientDrawable d=fill(color,radius);d.setStroke(size,edge);return d;
    }
    private static StateListDrawable fieldBackground(Activity a,Palette p){
        StateListDrawable d=new StateListDrawable();int radius=dp(a,15);
        d.addState(new int[]{android.R.attr.state_focused},outline(p.field,radius,p.focus,dp(a,2)));
        d.addState(new int[0],outline(p.field,radius,p.line,dp(a,1)));
        return d;
    }
    private static StateListDrawable buttonBackground(Activity a,Palette p,boolean main){
        StateListDrawable d=new StateListDrawable();int r=dp(a,16);
        int fill=main?p.accent:p.button;
        d.addState(new int[]{-android.R.attr.state_enabled},fill(p.field,r));
        d.addState(new int[]{android.R.attr.state_focused},outline(fill,r,p.focus,dp(a,2)));
        d.addState(new int[]{android.R.attr.state_pressed},fill(main?p.pressed:p.field,r));
        d.addState(new int[0],fill(fill,r));
        return d;
    }
    private static int dp(Context c,int value){return Math.round(value*c.getResources().getDisplayMetrics().density);}
    private static boolean isNight(Activity a){
        return (a.getResources().getConfiguration().uiMode&android.content.res.Configuration.UI_MODE_NIGHT_MASK)
            ==android.content.res.Configuration.UI_MODE_NIGHT_YES;
    }
    static final class Palette {
        final int surface,ink,muted,accent,onAccent,field,line,focus,button,pressed,error,notice;
        Palette(boolean dark){
            surface=dark?0xff1b2b23:0xffffffff;ink=dark?0xfff0f6ea:0xff204131;
            muted=dark?0xffc8d9cd:0xff466652;accent=dark?0xffb6dda2:0xff286046;
            field=dark?0xff243a2e:0xfff2f7f1;line=dark?0xff83a08b:0xff748d7b;
            focus=dark?0xffc3e99e:0xff365f43;button=dark?0xff3e5b44:0xffd2e8d4;
            onAccent=dark?0xff173427:0xffffffff;
            pressed=dark?0xff9cc887:0xff1d503d;error=dark?0xffffb8ae:0xff943833;
            notice=dark?0xff382824:0xfffff0ee;
        }
    }
    private NativeLeanLoginForm(){}
}
