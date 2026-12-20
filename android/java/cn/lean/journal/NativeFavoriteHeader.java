package cn.lean.journal;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.webkit.WebView;
import java.util.Objects;

/** One opaque Native detail title row in the renderer's reserved title slot.
 * No renderer action API; the actual Button is the only dispatch point. */
final class NativeFavoriteHeader {
    interface ViewGuard { void check(long serial,int index,java.util.function.Consumer<Boolean> result); }
    interface Host {
        // The Native host resolves a unique row using its own bundled catalogue
        // and current owner/restore/binding; the renderer only suggests index.
        Choice project(int index);
        boolean stillCurrent(Choice choice);
        void toggleFromNativeStar(Choice choice, Runnable finished);
    }
    static final class Choice {
        final int index;
        final String canonicalName;
        final Object nativeBinding;
        final boolean selected;
        Choice(int index,String name,Object nativeBinding,boolean selected) {
            this.index=index;this.canonicalName=Objects.requireNonNull(name);
            this.nativeBinding=Objects.requireNonNull(nativeBinding);this.selected=selected;
        }
    }
    static final class Slot {
        final double x,y,w,h,vw,vh;
        Slot(double x,double y,double w,double h,double vw,double vh) {
            this.x=x;this.y=y;this.w=w;this.h=h;this.vw=vw;this.vh=vh;
        }
        boolean valid() {
            return Double.isFinite(x)&&Double.isFinite(y)&&Double.isFinite(w)&&Double.isFinite(h)&&
                   Double.isFinite(vw)&&Double.isFinite(vh)&&x>=0&&y>=0&&w>=140&&h>=44&&
                   vw>=280&&vw<=1250&&vh>0&&vh<=2200&&x+w<=vw+.01&&y+h<=vh+.01;
        }
    }

    private final ViewGuard guard;
    private final WebView web;
    private final LinearLayout row;
    private final TextView title;
    private final Button star;
    private final int min, gap;
    private long serial=-1;
    private Host host;
    private volatile Choice active;
    private volatile boolean pending;

    NativeFavoriteHeader(Context c,FrameLayout root,WebView web,boolean night,ViewGuard guard) {
        this.web=web;this.guard=guard;
        final float density=c.getResources().getDisplayMetrics().density;
        min=Math.round(44*density);gap=Math.round(8*density);
        row=new LinearLayout(c);
        row.setOrientation(LinearLayout.HORIZONTAL);row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackgroundColor(night?0xff24342c:0xfffbfdf9);
        row.setVisibility(View.GONE);
        row.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        title=new TextView(c);
        title.setTextColor(night?0xffeaf4ea:0xff204131);
        title.setTextSize(16);title.setTypeface(Typeface.DEFAULT,Typeface.BOLD);
        if(android.os.Build.VERSION.SDK_INT>=28)title.setAccessibilityHeading(true);
        title.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        LinearLayout.LayoutParams copy=new LinearLayout.LayoutParams(0,ViewGroup.LayoutParams.WRAP_CONTENT,1);
        copy.rightMargin=gap;row.addView(title,copy);
        star=new Button(c);
        star.setAllCaps(false);star.setTextSize(22);star.setTextColor(night?0xffcdecd7:0xff235f44);
        star.setMinWidth(min);star.setMinHeight(min);star.setPadding(0,0,0,0);
        star.setFocusable(true);star.setClickable(true);
        star.setAccessibilityDelegate(new View.AccessibilityDelegate(){
            @Override public void onInitializeAccessibilityNodeInfo(View view,android.view.accessibility.AccessibilityNodeInfo info){
                super.onInitializeAccessibilityNodeInfo(view,info);
                info.setCheckable(true);info.setChecked(star.isSelected());
            }
        });
        final int neutralBg=night?0xff2c4034:0xffeef7ef, focus=night?0xffd2ecd4:0xff246449;
        android.graphics.drawable.StateListDrawable decoration=new android.graphics.drawable.StateListDrawable();
        decoration.addState(new int[]{android.R.attr.state_focused},badge(neutralBg,focus,Math.max(2,Math.round(2*density)),density));
        decoration.addState(new int[]{android.R.attr.state_pressed},badge(neutralBg,focus,Math.max(1,Math.round(density)),density));
        decoration.addState(new int[0],badge(neutralBg,Color.TRANSPARENT,0,density));
        star.setBackground(decoration);
        star.setOnClickListener(v->onNativeStarClick());
        row.addView(star,new LinearLayout.LayoutParams(min,min));
        root.addView(row,new FrameLayout.LayoutParams(0,0));
        // The root's actual bounds/insets changed. Don't leave the old hitbox
        // in place waiting for CSS to catch up.
        web.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob)->{
            if(l!=ol||t!=ot||r!=or||b!=ob){
                hide(true);
                if(web.isShown())web.evaluateJavascript("window.leanNativeFavoriteLayoutLost?.()",null);
            }
        });
    }

    private static GradientDrawable badge(int bg,int line,int stroke,float density) {
        GradientDrawable d=new GradientDrawable();d.setColor(bg);d.setCornerRadius(Math.round(8*density));
        if(stroke>0)d.setStroke(stroke,line);return d;
    }

    boolean show(Host candidate,int index,long layoutSerial,Slot slot,boolean focusStar) {
        if(layoutSerial<=serial)return false;
        serial=layoutSerial;
        if(candidate==null||index<0||slot==null||!slot.valid()||!web.isShown()) { hide(false);return false; }
        if(pending) { hide(false);return false; }
        final Choice state=candidate.project(index);
        if(state==null||state.index!=index||state.canonicalName.trim().isEmpty()||!candidate.stillCurrent(state)){
            hide(false);return false;
        }
        // This is geometry, not authorization. No tap from the old DOM can be
        // converted into a Native click, even when the slot is mounted.
        final double scale=web.getWidth()/slot.vw;
        final int x=(int)Math.round(slot.x*scale), y=(int)Math.round(slot.y*scale);
        final int w=(int)Math.round(slot.w*scale), h=(int)Math.round(slot.h*scale);
        if(!Double.isFinite(scale)||scale<=0||w<min*3||h<min||x+w>web.getWidth()||y+h>web.getHeight()){
            hide(false);return false;
        }
        title.setText(state.canonicalName);
        title.measure(View.MeasureSpec.makeMeasureSpec(w-min-gap,View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0,View.MeasureSpec.UNSPECIFIED));
        if(title.getMeasuredHeight()>h){hide(false);return false;}
        FrameLayout.LayoutParams place=new FrameLayout.LayoutParams(w,h,Gravity.TOP|Gravity.LEFT);
        place.leftMargin=x;place.topMargin=y;
        row.setLayoutParams(place);host=candidate;active=state;
        renderSelection(state);
        row.setVisibility(View.VISIBLE);
        if(focusStar)star.requestFocus();
        return true;
    }

    boolean ownsClick(Choice choice){return pending&&active==choice;}
    void resetPage(){ hide(false);serial=-1; }
    void hide(boolean returnWebFocus){
        final boolean owned=star.hasFocus();
        if(owned)star.clearFocus();
        active=null;host=null;row.setVisibility(View.GONE);
        if(returnWebFocus&&owned)web.requestFocus();
    }
    private void renderSelection(Choice state){
        title.setText(state.canonicalName);
        star.setText(state.selected?"★":"☆");
        star.setSelected(state.selected);
        star.setContentDescription((state.selected?"从本机常吃移除：":"加入常吃：")+state.canonicalName);
    }
    private void onNativeStarClick(){
        final Choice choice=active;
        final Host target=host;
        if(pending||choice==null||target==null||!row.isShown()||!star.isShown()||
           !target.stillCurrent(choice))return;
        pending=true;star.setEnabled(false);
        final long seen=serial;
        // DOM is a presentation veto only, not evidence of a star click.
        guard.check(seen,choice.index,stillVisible->{
            if(!Boolean.TRUE.equals(stillVisible)||serial!=seen||active!=choice||host!=target||
               !row.isShown()||!target.stillCurrent(choice)){
                pending=false;star.setEnabled(true);return;
            }
            dispatch(choice,target);
        });
    }
    private void dispatch(Choice choice,Host target){
        // No ordinary saveData/payload is reachable from the visible device
        // surface. The host must revalidate the lease during its transaction.
        try {
            target.toggleFromNativeStar(choice,()->row.post(()->{
                pending=false;star.setEnabled(true);
                if(active!=choice||host!=target||!row.isShown())return;
                Choice after=target.project(choice.index);
                if(after==null||!target.stillCurrent(after)||!after.canonicalName.equals(choice.canonicalName))
                    hide(true);
                else {active=after;renderSelection(after);}
            }));
        } catch(RuntimeException unavailable) {
            pending=false;star.setEnabled(true);
            android.widget.Toast.makeText(web.getContext(),"本次未确认，请回到详情重试。",android.widget.Toast.LENGTH_SHORT).show();
        }
    }
}
