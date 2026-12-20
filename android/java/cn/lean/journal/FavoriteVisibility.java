package cn.lean.journal;

import java.io.IOException;
import java.util.*;

/** Sidecar boundary only. Never becomes part of a Journal sync/backup document. */
final class FavoriteVisibility {
    interface DevicePreferences {
        Set<String> read(String stableOwner)throws IOException;
        // Compare under transaction lock and replace atomically. Missing is empty; corrupt is error.
        boolean replaceIfMatching(String stableOwner,Set<String> expected,Set<String> updated)throws IOException;
    }
    private final DevicePreferences preferences;
    FavoriteVisibility(DevicePreferences p){preferences=Objects.requireNonNull(p);}

    // A view projection only: the original favorites remains available unchanged for ordinary Journal persistence.
    List<String> visible(String stableOwner,List<String> raw)throws IOException{
        Set<String> hidden=hidden(stableOwner);
        List<String> result=new ArrayList<>();
        for(String key:raw)if(!hidden.contains(key))result.add(key);
        return Collections.unmodifiableList(result);
    }
    private Set<String> hidden(String owner)throws IOException{
        if(owner==null||owner.isEmpty())throw new IOException("stable owner not known");
        Set<String> stored=preferences.read(owner);
        if(stored==null)throw new IOException("favorite visibility not verified");
        Set<String> out=new HashSet<>(stored);
        for(String key:out)if(!FavoriteStringTicket.key(key))throw new IOException("invalid favorite visibility");
        return out;
    }
    // Invoke in the same native scope lock as confirmation; no raw document mutation.
    boolean setHidden(FavoriteStringTicket.Scope frozen,FavoriteStringTicket.Scope now,
                      String resolvedNativeKey,List<String> raw,boolean hide)throws IOException{
        if(frozen==null||!frozen.matches(now)||!FavoriteStringTicket.key(resolvedNativeKey))return false;
        if(hide&&Collections.frequency(raw,resolvedNativeKey)!=1)return false;
        Set<String> before=hidden(frozen.owner);
        Set<String> next=new HashSet<>(before);
        if(hide?!next.add(resolvedNativeKey):!next.remove(resolvedNativeKey))return true;
        return preferences.replaceIfMatching(frozen.owner,Collections.unmodifiableSet(before),Collections.unmodifiableSet(next));
    }
}
