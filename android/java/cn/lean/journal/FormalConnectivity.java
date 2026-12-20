package cn.lean.journal;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Handler;
import android.os.Looper;
import java.util.function.Consumer;

/** Gates platform transport on the current validated Android default network and foreground generation. */
final class FormalConnectivity {
    private final ConnectivityManager manager;
    private final Handler ui=new Handler(Looper.getMainLooper());
    private final Consumer<Boolean> listener;
    private volatile ConnectivityManager.NetworkCallback registered;
    private volatile long generation;
    // Only the UI looper changes subscription and notified availability.
    private boolean notified;
    FormalConnectivity(Context context,Consumer<Boolean> listener){
        this.manager=(ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        this.listener=listener;
    }
    void start(){
        stop();
        if(manager==null)return;
        final long epoch=generation;
        ConnectivityManager.NetworkCallback callback=new ConnectivityManager.NetworkCallback(){
            @Override public void onAvailable(Network network){schedule(epoch,this);}
            @Override public void onCapabilitiesChanged(Network network,NetworkCapabilities capabilities){schedule(epoch,this);}
            @Override public void onLost(Network network){schedule(epoch,this);}
            @Override public void onUnavailable(){schedule(epoch,this);}
        };
        registered=callback;
        try{
            manager.registerDefaultNetworkCallback(callback);
            schedule(epoch,callback);
        }catch(RuntimeException denied){
            registered=null;
            ++generation;
        }
    }
    void stop(){
        ++generation;
        ConnectivityManager.NetworkCallback old=registered;
        registered=null;
        if(old!=null&&manager!=null)try{manager.unregisterNetworkCallback(old);}catch(RuntimeException stopped){}
        if(notified){notified=false;listener.accept(false);}
    }
    private void schedule(long epoch,ConnectivityManager.NetworkCallback source){
        ui.post(()->{
            if(generation!=epoch||registered!=source)return;
            boolean next=validatedNow();
            if(generation!=epoch||registered!=source||next==notified)return;
            notified=next;
            listener.accept(next);
        });
    }
    boolean validatedNow(){
        final long epoch=generation;
        final ConnectivityManager.NetworkCallback callback=registered;
        return callback!=null&&validatedDefaultForCleanup()&&callback==registered&&epoch==generation;
    }
    boolean validatedDefaultForCleanup(){
        if(manager==null)return false;
        try{
            Network n=manager.getActiveNetwork();
            if(n==null)return false;
            NetworkCapabilities c=manager.getNetworkCapabilities(n);
            return c!=null&&c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)&&
                c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)&&n.equals(manager.getActiveNetwork());
        }catch(RuntimeException unknown){return false;}
    }
}
