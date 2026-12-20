package cn.lean.journal;

/** Holds a verified notice across the renderer's initial async status handshake, not across views. */
final class ForegroundDelivery {
    private long activity=-1,page=-1;
    private boolean ready,delivered;
    private AndroidR1Foreground.Notice latest;
    private long floor=-1;
    private String consumed;
    synchronized void activate(long epoch,long document){
        if(activity==epoch&&page==document)return;
        activity=epoch;page=document;ready=false;clear();
    }
    synchronized void clear(){latest=null;delivered=false;floor=-1;consumed=null;}
    synchronized boolean stage(long epoch,long document,AndroidR1Foreground.Notice value){
        if(activity!=epoch||page!=document)return false;
        // Delivery may run later than the originating read. Keep the high-water
        // mark after consumption, but never mask offline/session-loss notices.
        if(value.revision>=0){
            if(value.revision<floor)return false;
            if(value.code==AndroidR1Foreground.Notice.Code.CANDIDATE&&value.offerId!=null){
                if(value.offerId.equals(consumed)||latest!=null&&value.offerId.equals(latest.offerId))return false;
            }
            floor=value.revision;
        }
        latest=value;delivered=false;return ready;
    }
    synchronized AndroidR1Foreground.Notice renderedReady(long epoch,long document){
        if(activity!=epoch||page!=document)return null;
        ready=true;
        return take(epoch,document);
    }
    synchronized AndroidR1Foreground.Notice take(long epoch,long document){
        if(activity!=epoch||page!=document||!ready||delivered||latest==null)return null;
        delivered=true;return latest;
    }
    synchronized boolean consume(long epoch,long document,String offerId){
        if(activity!=epoch||page!=document||!ready||!delivered||latest==null||
            latest.code!=AndroidR1Foreground.Notice.Code.CANDIDATE||latest.offerId==null||!latest.offerId.equals(offerId))return false;
        consumed=offerId;latest=null;delivered=false;return true;
    }
}
