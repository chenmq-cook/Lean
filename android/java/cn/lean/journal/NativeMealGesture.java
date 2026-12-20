package cn.lean.journal;

import java.util.UUID;

/** A short-lived, one-shot native WebView touch, never the JS event alone.
 * This class only qualifies hits in the bundled renderer, not general Web content. */
final class NativeMealGesture {
    private static final class Tap {
        final long activity,page,down;
        final double x,y,width,height,slop;
        long up=-1;
        String locator,token;
        Tap(long a,long p,long t,double x,double y,double w,double h,double slop){
            activity=a;page=p;down=t;this.x=x;this.y=y;width=w;height=h;this.slop=slop;
        }
    }
    private Tap tap;
    synchronized void clear(){tap=null;}
    synchronized void down(long activity,long page,long at,double x,double y,double width,double height,double slop){
        tap=new Tap(activity,page,at,x,y,width,height,slop);
    }
    synchronized void move(long activity,long page,long at,double x,double y,boolean up){
        Tap t=tap;
        if(t==null)return;
        if(t.activity!=activity||t.page!=page||at<t.down||at-t.down>650||t.up>=0||
           Math.hypot(x-t.x,y-t.y)>t.slop){clear();return;}
        if(up)t.up=at;
    }
    synchronized String bind(long activity,long page,long at,String locator,double[] box){
        Tap t=tap;
        if(t==null||t.activity!=activity||t.page!=page||at<t.down||at-t.down>800||t.token!=null||
           box==null||box.length!=6||locator==null||locator.length()>3072)return null;
        for(double v:box)if(!Double.isFinite(v))return null;
        double x=box[0],y=box[1],w=box[2],h=box[3],vw=box[4],vh=box[5],scale=t.width/vw;
        if(vw<220||vw>1800||vh<100||vh>2600||!Double.isFinite(scale)||scale<=0||
           Math.abs(vh*scale-t.height)>Math.max(8,t.height*.03)||w<20||h<20||h>180||w>vw+1||
           t.x<x*scale-1||t.y<y*scale-1||t.x>(x+w)*scale+1||t.y>(y+h)*scale+1)return null;
        t.locator=locator;t.token=UUID.randomUUID().toString();return t.token;
    }
    synchronized String consume(long activity,long page,long at,String token){
        Tap t=tap;clear();
        return t!=null&&t.up>=0&&at>=t.up&&at-t.up<=700&&t.activity==activity&&t.page==page&&
            t.token!=null&&t.token.equals(token)?t.locator:null;
    }
}
