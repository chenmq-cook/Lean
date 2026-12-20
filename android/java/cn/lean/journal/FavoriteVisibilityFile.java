package cn.lean.journal;

import java.io.*;
import java.util.*;

/** Device-private preferences. All repos created for the same Journal share its transaction monitor. */
final class FavoriteVisibilityFile implements FavoriteVisibility.DevicePreferences{
    private static final int LIMIT=128*1024;
    private final Object journalTransaction;
    private final File noBackup;
    private final SessionSignOutFence.DirectorySync sync;

    FavoriteVisibilityFile(Object txn,File noBackup,SessionSignOutFence.DirectorySync sync){
        this.journalTransaction=Objects.requireNonNull(txn);
        this.noBackup=Objects.requireNonNull(noBackup);
        this.sync=Objects.requireNonNull(sync);
    }
    private File path(String owner)throws IOException{
        try{return new File(noBackup,"lean-favorite-hidden-v1-"+SessionSignOutFence.ownerDigest(owner)+".json");}
        catch(Exception failed){throw new IOException("favorite owner not verified");}
    }
    @Override public Set<String> read(String stableOwner)throws IOException{
        synchronized(journalTransaction){
            File path=path(stableOwner);
            java.nio.file.attribute.BasicFileAttributes attributes=SessionSignOutFence.attributes(path.toPath());
            if(attributes==null)return Collections.emptySet();
            if(!attributes.isRegularFile())throw new IOException("favorite preference not a regular file");
            final Map<String,Object> body;
            try{body=R1Json.object(Journal.read(new FileInputStream(path),LIMIT));}
            catch(Exception malformed){throw new IOException("favorite preference not verified");}
            if(!body.keySet().equals(new HashSet<>(Arrays.asList("v","ownerHash","hidden")))||
                !Long.valueOf(1L).equals(body.get("v"))||!(body.get("hidden") instanceof List)||
                !path.getName().equals("lean-favorite-hidden-v1-"+body.get("ownerHash")+".json"))
                throw new IOException("favorite preference not verified");
            Set<String> hidden=new LinkedHashSet<>();
            for(Object entry:(List<?>)body.get("hidden")){
                if(!FavoriteStringTicket.key(entry)||!hidden.add((String)entry))throw new IOException("favorite key not verified");
            }
            return Collections.unmodifiableSet(hidden);
        }
    }
    @Override public boolean replaceIfMatching(String stableOwner,Set<String> before,Set<String> after)throws IOException{
        synchronized(journalTransaction){
            if(!read(stableOwner).equals(before))return false;
            if(after==null||after.size()>1000)throw new IOException("too many local-only hidden favorites");
            for(String item:after)if(!FavoriteStringTicket.key(item))throw new IOException("favorite key not verified");
            File target=path(stableOwner);
            try{
                Map<String,Object> payload=new LinkedHashMap<>();
                payload.put("v",1);payload.put("ownerHash",SessionSignOutFence.ownerDigest(stableOwner));payload.put("hidden",new ArrayList<>(new TreeSet<>(after)));
                Journal.put(target,R1Json.bytes(payload,LIMIT));
                sync.sync(noBackup.toPath());
                return true;
            }catch(Exception failed){throw new IOException("local favorite visibility update unconfirmed");}
        }
    }
}
