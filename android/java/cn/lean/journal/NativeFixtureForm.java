package cn.lean.journal;

import android.app.AlertDialog;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.*;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Native form presented as a light-green bottom sheet, matching the WebView
 * food-entry sheet (mobile.css .modal-card): warm-white card, 23dp top
 * corners, ink-green title, rounded inputs, ghost cancel + filled save.
 * The sole save button is an Android control, even with keyboard or
 * accessibility. Styling only; field/save semantics are unchanged.
 */
final class NativeFixtureForm {
    interface Save { void once(Map<String,String> values)throws Exception; }
    // Palette mirrored from renderer style.css/mobile.css.
    private static final int CARD=0xFFFFFEFA, INK=0xFF174432, TEXT=0xFF20372E,
        TEXT2=0xFF4B6056, TEXT3=0xFF63756A, ACCENT=0xFF245A43,
        LINE_STRONG=0xFFC6D1C5, ERROR=0xFFA14335;
    private final MainActivity activity;
    private final LinearLayout fields;
    private final ScrollView panel;
    private final Map<String,EditText> values=new LinkedHashMap<>();
    private final Map<String,CheckBox> options=new LinkedHashMap<>();
    private Spinner meal;
    private EditText multiline;
    private final Map<String,Spinner> select=new LinkedHashMap<>();
    private final Map<String,String[]> choiceValues=new LinkedHashMap<>();
    private final TextView error;
    private int dp(float v){return Math.round(v*activity.getResources().getDisplayMetrics().density);}
    private GradientDrawable rounded(int fill,int stroke,float radiusDp){
        GradientDrawable d=new GradientDrawable();
        d.setColor(fill);d.setCornerRadius(dp(radiusDp));
        if(stroke!=0)d.setStroke(Math.max(1,dp(1)),stroke);
        return d;
    }
    private LinearLayout.LayoutParams block(int topDp){
        LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,LinearLayout.LayoutParams.WRAP_CONTENT);
        p.topMargin=dp(topDp);return p;
    }
    NativeFixtureForm(MainActivity a){
        activity=a;fields=new LinearLayout(a);fields.setOrientation(LinearLayout.VERTICAL);
        fields.setPadding(dp(20),dp(6),dp(20),dp(18));fields.setFocusableInTouchMode(true);
        panel=new ScrollView(a);panel.setFillViewport(true);panel.addView(fields);
        error=new TextView(a);
        error.setTextColor(ERROR);error.setTextSize(13);
        error.setVisibility(View.GONE);
        error.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
    }
    void caption(String info){
        TextView label=new TextView(activity);label.setText(info);
        label.setTextColor(TEXT2);label.setTextSize(14);
        fields.addView(label,block(fields.getChildCount()==0?2:12));
    }
    private void styleInput(EditText input){
        input.setTextColor(TEXT);input.setHintTextColor(TEXT3);input.setTextSize(16);
        input.setBackground(rounded(Color.WHITE,LINE_STRONG,13));
        input.setPadding(dp(14),dp(12),dp(14),dp(12));input.setMinHeight(dp(52));
    }
    void field(String key,String label,String raw,boolean number){
        TextView caption=new TextView(activity);caption.setText(label);
        caption.setTextColor(TEXT2);caption.setTextSize(13);
        fields.addView(caption,block(14));
        EditText input=new EditText(activity);input.setSingleLine(true);input.setHint(label);input.setContentDescription(label);
        input.setText(raw==null?"":raw);
        input.setInputType(number?InputType.TYPE_CLASS_NUMBER|InputType.TYPE_NUMBER_FLAG_DECIMAL|InputType.TYPE_NUMBER_FLAG_SIGNED:
            InputType.TYPE_CLASS_TEXT);
        input.setImeOptions(EditorInfo.IME_ACTION_NEXT);
        styleInput(input);
        fields.addView(input,block(6));values.put(key,input);
    }
    void multiline(String key,String label){
        caption(label);
        EditText input=new EditText(activity);input.setHint(label);input.setContentDescription(label);
        input.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_MULTI_LINE|InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        input.setSingleLine(false);input.setMinLines(3);input.setMaxLines(8);
        input.setImeOptions(EditorInfo.IME_FLAG_NO_ENTER_ACTION);styleInput(input);
        fields.addView(input,block(6));values.put(key,input);multiline=input;
    }
    private Spinner styledSpinner(String[] labels){
        Spinner list=new Spinner(activity);
        ArrayAdapter<String> adapter=new ArrayAdapter<>(activity,android.R.layout.simple_spinner_item,labels);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);list.setAdapter(adapter);
        list.setBackground(rounded(Color.WHITE,LINE_STRONG,13));
        list.setPadding(dp(14),dp(8),dp(14),dp(8));list.setMinimumHeight(dp(52));
        return list;
    }
    void select(String key,String title,String[] labels,String[] choices,String selected){
        caption(title);Spinner list=styledSpinner(labels);
        for(int i=0;i<choices.length;i++)if(choices[i].equals(selected))list.setSelection(i);
        fields.addView(list,block(6));select.put(key,list);choiceValues.put(key,choices);
    }
    void option(String key,String label){
        CheckBox check=new CheckBox(activity);check.setText(label);
        check.setTextColor(TEXT);check.setTextSize(15);
        check.setButtonTintList(ColorStateList.valueOf(ACCENT));
        fields.addView(check,block(10));options.put(key,check);
    }
    void meal(String existing){
        caption("餐别");meal=styledSpinner(new String[]{"早餐","午餐","晚餐","加餐"});
        String[] keys={"breakfast","lunch","dinner","snack"};
        for(int i=0;i<keys.length;i++)if(keys[i].equals(existing))meal.setSelection(i);
        fields.addView(meal,block(6));
    }
    private Button sheetButton(String text,boolean filled){
        Button b=new Button(activity);b.setText(text);b.setTextSize(16);
        b.setAllCaps(false);b.setMinHeight(dp(52));
        if(filled){
            b.setTextColor(Color.WHITE);b.setTypeface(Typeface.DEFAULT_BOLD);
            b.setBackground(rounded(ACCENT,0,14));
        }else{
            b.setTextColor(INK);
            b.setBackground(rounded(Color.WHITE,LINE_STRONG,14));
        }
        return b;
    }
    AlertDialog show(String title,Save save,Runnable dismissed){
        return show(title,save,dismissed,null);
    }
    AlertDialog show(String title,Save save,Runnable dismissed,Runnable useLocal){
        LinearLayout card=new LinearLayout(activity);card.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable sheet=new GradientDrawable();
        sheet.setColor(CARD);
        float r=dp(23);sheet.setCornerRadii(new float[]{r,r,r,r,0,0,0,0});
        card.setBackground(sheet);
        TextView head=new TextView(activity);head.setText(title);
        head.setTextColor(INK);head.setTextSize(20);head.setTypeface(Typeface.DEFAULT_BOLD);
        head.setPadding(dp(20),dp(20),dp(20),dp(4));
        card.addView(head);
        card.addView(panel,new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,LinearLayout.LayoutParams.WRAP_CONTENT));
        fields.addView(error,block(10));
        final Button accept=sheetButton("保存",true);
        final Button cancel=sheetButton("取消",false);
        Button local=null;
        if(useLocal!=null){
            local=new Button(activity);local.setText("用本机表单（可附图）");
            local.setTextColor(ACCENT);local.setTextSize(15);local.setAllCaps(false);
            local.setBackgroundColor(Color.TRANSPARENT);
            local.setGravity(Gravity.START|Gravity.CENTER_VERTICAL);
            local.setPadding(dp(20),dp(6),dp(20),dp(2));local.setMinHeight(dp(44));
            card.addView(local);
        }
        LinearLayout buttons=new LinearLayout(activity);buttons.setOrientation(LinearLayout.HORIZONTAL);
        buttons.setPadding(dp(20),dp(10),dp(20),dp(20));
        LinearLayout.LayoutParams cancelParams=new LinearLayout.LayoutParams(0,dp(52),1f);
        cancelParams.rightMargin=dp(8);
        buttons.addView(cancel,cancelParams);
        buttons.addView(accept,new LinearLayout.LayoutParams(0,dp(52),1.45f));
        card.addView(buttons);
        AlertDialog dlg=new AlertDialog.Builder(activity).setView(card)
            .setOnDismissListener(d->dismissed.run()).create();
        cancel.setOnClickListener(v->dlg.dismiss());
        if(local!=null){
            final Button localButton=local;
            // Original neutral button dismissed the dialog as it ran.
            localButton.setOnClickListener(v->{dlg.dismiss();useLocal.run();});
        }
        accept.setOnClickListener(v->{
            Map<String,String> body=new LinkedHashMap<>();
            for(Map.Entry<String,EditText> input:values.entrySet())body.put(input.getKey(),input.getValue().getText().toString().trim());
            for(Map.Entry<String,CheckBox> choice:options.entrySet())body.put(choice.getKey(),Boolean.toString(choice.getValue().isChecked()));
            for(Map.Entry<String,Spinner> choice:select.entrySet())
                body.put(choice.getKey(),choiceValues.get(choice.getKey())[choice.getValue().getSelectedItemPosition()]);
            if(meal!=null)body.put("meal",new String[]{"breakfast","lunch","dinner","snack"}[meal.getSelectedItemPosition()]);
            accept.setEnabled(false);
            try{save.once(body);dlg.dismiss();}
            catch(Exception bad){
                error.setVisibility(View.VISIBLE);error.setText(bad.getMessage()==null?"请核对输入后再保存。":bad.getMessage());
                accept.setEnabled(true);
            }
        });
        EditText last=null;for(EditText field:values.values())if(field!=multiline)last=field;
        if(last!=null){
            last.setImeOptions(EditorInfo.IME_ACTION_DONE);
            last.setOnEditorActionListener((v,a,event)->{
                if(a!=EditorInfo.IME_ACTION_DONE)return false;
                accept.performClick();return true;
            });
        }
        Window window=dlg.getWindow();
        if(window!=null){
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE|
                WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        }
        dlg.show();
        if(window!=null){
            WindowManager.LayoutParams attrs=window.getAttributes();
            attrs.gravity=Gravity.BOTTOM;attrs.width=WindowManager.LayoutParams.MATCH_PARENT;
            attrs.dimAmount=0.44f;window.setAttributes(attrs);
            window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        }
        fields.requestFocus();
        return dlg;
    }
    static BigDecimal number(Map<String,String> values,String key,String name,double min,double max,boolean optional){
        String value=values.get(key);
        if((value==null||value.isEmpty())&&optional)return BigDecimal.ZERO;
        try{
            BigDecimal n=new BigDecimal(value);
            if(n.precision()>16||Math.abs(n.scale())>12||n.compareTo(BigDecimal.valueOf(min))<0||
                n.compareTo(BigDecimal.valueOf(max))>0)throw new IllegalArgumentException();
            return n;
        }catch(Exception invalid){throw new IllegalArgumentException("请填写有效的"+name+"。");}
    }
}
