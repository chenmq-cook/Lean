package cn.lean.journal;

import java.io.IOException;
import java.util.Arrays;
import java.util.Objects;

/** First connection only. May read an account; never remotely writes a ledger or a setting. */
final class NativeBootstrap {
    interface Local extends RebuiltSync.Store {
        boolean bindFirstEmpty(RebuiltSync.LocalView expected,String owner)throws Exception;
    }
    static final class Outcome {
        final String code; final boolean localRecovered,localBound,vaultSaved,revokeUnconfirmed,localRestoreBlocked;
        final String previewOwner; // Native only, never serialized to the renderer.
        Outcome(String code,boolean localRecovered,boolean localBound,boolean vaultSaved,boolean revokeUnconfirmed){
            this(code,localRecovered,localBound,vaultSaved,revokeUnconfirmed,false);
        }
        Outcome(String code,boolean localRecovered,boolean localBound,boolean vaultSaved,boolean revokeUnconfirmed,boolean localRestoreBlocked){
            this(code,localRecovered,localBound,vaultSaved,revokeUnconfirmed,localRestoreBlocked,null);
        }
        Outcome(String code,boolean localRecovered,boolean localBound,boolean vaultSaved,boolean revokeUnconfirmed,
                boolean localRestoreBlocked,String previewOwner){
            this.code=code;this.localRecovered=localRecovered;this.localBound=localBound;this.vaultSaved=vaultSaved;
            this.revokeUnconfirmed=revokeUnconfirmed;this.localRestoreBlocked=localRestoreBlocked;this.previewOwner=previewOwner;
        }
    }
    interface ReadWire {
        ReadPermit verify(NativeSessionAuthority.Session session)throws NativeSessionAuthority.Failure;
    }
    interface ReadPermit {
        RebuiltSync.Identity identity();
        RebuiltSync.Snapshot get(NativeSessionAuthority.Session same)throws NativeSessionAuthority.Failure;
    }
    private final NativeSessionAuthority authority;
    private final ReadWire readWire;
    private final Local store;
    private final java.util.concurrent.atomic.AtomicLong reads=new java.util.concurrent.atomic.AtomicLong();
    NativeBootstrap(NativeSessionAuthority authority,RebuiltSync.Wire fixture,Local store) {
        this(authority,(ReadWire)session->new ReadPermit(){
            private final RebuiltSync.Identity checked=fixtureIdentity(fixture,session);
            public RebuiltSync.Identity identity(){return checked;}
            public RebuiltSync.Snapshot get(NativeSessionAuthority.Session same)throws NativeSessionAuthority.Failure{
                if(same!=session)throw new NativeSessionAuthority.Failure(NativeSessionAuthority.Kind.STALE);
                try{return fixture.get(same.token);}catch(IOException e){throw new NativeSessionAuthority.Failure(NativeSessionAuthority.Kind.OFFLINE);}
            }
        },store);
    }
    NativeBootstrap(NativeSessionAuthority authority,ReadWire readWire,Local store) {
        this.authority=Objects.requireNonNull(authority);this.readWire=Objects.requireNonNull(readWire);
        this.store=Objects.requireNonNull(store);
    }
    private static RebuiltSync.Identity fixtureIdentity(RebuiltSync.Wire wire,NativeSessionAuthority.Session session)throws NativeSessionAuthority.Failure{
        try{return wire.me(session.token);}catch(IOException e){throw new NativeSessionAuthority.Failure(NativeSessionAuthority.Kind.OFFLINE);}
    }
    void cancel(){reads.incrementAndGet();authority.cancelProvisional();}
    static final class ReadResult {
        final String code;final long revision;
        ReadResult(String code,long revision){this.code=code;this.revision=revision;}
    }
    // Refresh for instrumented active/old page. Only a current, bound owner
    // can read this lane. Never installs a snapshot or creates a write ticket.
    ReadResult refreshBound(){
        final long entered=reads.incrementAndGet();
        try{
            final RebuiltSync.LocalView before=store.inspect();
            if(before.boundOwner==null)return new ReadResult("off",-1);
            final NativeSessionAuthority.Lease lease=authority.leaseForBoundRead(before.boundOwner);
            if(entered!=reads.get())return new ReadResult("stale",-1);
            if(lease==null)return new ReadResult("off",-1);
            final ReadPermit permit=authority.read(lease,this::authorizedIdentity);
            if(entered!=reads.get())return new ReadResult("stale",-1);
            final RebuiltSync.Snapshot cloud=authority.read(lease,session->authorizedSnapshot(permit,session));
            if(entered!=reads.get()||!before.same(store.inspect()))return new ReadResult("stale",-1);
            return new ReadResult(cloud.absent()?"cloudEmpty":"readOnly",cloud.revision);
        }catch(NativeSessionAuthority.Failure f){
            if(entered!=reads.get())return new ReadResult("stale",-1);
            switch(f.kind){
                case WRONG_OWNER:return new ReadResult("wrongAccount",-1);
                case UNAUTHORIZED:return new ReadResult("revoked",-1);
                case OFFLINE:return new ReadResult("offline",-1);
                case STALE:case BUSY:return new ReadResult("stale",-1);
                default:return new ReadResult("review",-1);
            }
        }catch(Exception e){return new ReadResult("review",-1);}
    }
    @FunctionalInterface private interface ConfirmedExit {void run()throws NativeSessionAuthority.Failure;}
    Outcome logout(){
        reads.incrementAndGet();
        return logoutResult(authority::logout);
    }
    Outcome logoutBound(NativeSessionAuthority.LocalEditScope scope,NativeSessionAuthority.SignOutFence fence,
                        Runnable stopped,java.util.function.BooleanSupplier remoteCurrent){
        return logoutResult(()->authority.logoutBound(scope,write->fence.withinCurrentDocument(()->{
            reads.incrementAndGet();write.run();
        }),stopped,remoteCurrent));
    }
    private Outcome logoutResult(ConfirmedExit confirmed){
        try{
            confirmed.run();
            return new Outcome("off",false,false,false,false,true);
        }catch(NativeSessionAuthority.Failure failure){
            if(failure.kind==NativeSessionAuthority.Kind.STALE&&!failure.localRestoreBlocked&&!failure.revokeUnconfirmed)
                return new Outcome("stale",false,false,false,false);
            String code=!failure.localRestoreBlocked?
                failure.revokeUnconfirmed?"logoutPersistenceUnknown":"logoutRemoteOnly":
                failure.revokeUnconfirmed?"localLogout":"logoutNeedsReview";
            return new Outcome(code,false,false,false,failure.revokeUnconfirmed,failure.localRestoreBlocked);
        }
    }
    private ReadPermit authorizedIdentity(NativeSessionAuthority.Session session)throws NativeSessionAuthority.Failure{
        final ReadPermit permit=readWire.verify(session);
        RebuiltSync.Identity remote=permit==null?null:permit.identity();
        if(remote==null||!session.owner.equals(remote.owner))throw new NativeSessionAuthority.Failure(NativeSessionAuthority.Kind.WRONG_OWNER);
        if(remote.revision<0||remote.revision>RebuiltSync.SAFE_REV)throw new NativeSessionAuthority.Failure(NativeSessionAuthority.Kind.UNKNOWN);
        return permit;
    }
    private RebuiltSync.Snapshot authorizedSnapshot(ReadPermit permit,NativeSessionAuthority.Session session)throws NativeSessionAuthority.Failure{
        RebuiltSync.Snapshot snap=permit.get(session);
        if(snap==null||snap.revision<permit.identity().revision||snap.revision>RebuiltSync.SAFE_REV||
           (snap.absent()&&snap.revision!=0)||(!snap.absent()&&snap.bytes().length==0))
            throw new NativeSessionAuthority.Failure(NativeSessionAuthority.Kind.UNKNOWN);
        return snap;
    }
    /** On an occupied, unbound device, explicit credentials may prove only
     *  their own cloud account. Never adopt local data, save a login, expose
     *  a snapshot/token to WebView, or start continuous sync from this lane. */
    static final class PreparedPreview {
        private final NativeSessionAuthority.Provisional provisional;
        private final RebuiltSync.LocalView legacyBefore;
        private final RebuiltSync.Snapshot snapshot;
        private final String owner;
        private boolean consumed;
        private PreparedPreview(NativeSessionAuthority.Provisional p,RebuiltSync.LocalView original,
                                RebuiltSync.Snapshot records,String stableOwner){
            provisional=p;legacyBefore=original;snapshot=records;owner=stableOwner;
        }
        String owner(){return owner;}
        void discard()throws NativeSessionAuthority.Failure{provisional.discard();}
    }
    static final class Preview {
        final String code;final PreparedPreview proof;
        private Preview(String status,PreparedPreview held){code=status;proof=held;}
    }
    Preview prepareUnboundPreview(String username,char[] password,java.util.function.BooleanSupplier current){
        NativeSessionAuthority.Provisional proof=null;
        String code="legacyPreviewUnknown";
        try{
            final RebuiltSync.LocalView before=store.inspect();
            if(before==null||before.empty||before.boundOwner!=null||!current.getAsBoolean())
                return new Preview("stale",null);
            proof=authority.provisionalLoginForOwner(null,username,password,current);
            final ReadPermit permit=proof.readSession(session->{requireCurrent(current);return authorizedIdentity(session);});
            final RebuiltSync.Snapshot cloud=proof.readSession(session->{requireCurrent(current);return authorizedSnapshot(permit,session);});
            code=current.getAsBoolean()&&before.same(store.inspect())?readOnlyPreviewCode(cloud):"stale";
            if("legacyPreviewPresent".equals(code)){
                PreparedPreview result=new PreparedPreview(proof,before,cloud,permit.identity().owner);
                proof=null;
                return new Preview(code,result);
            }
        }catch(NativeSessionAuthority.Failure f){
            code=f.revokeUnconfirmed?"legacyPreviewSessionUnknown":failureCode(f,"legacyPreviewUnknown");
        }catch(Exception unreadable){code="legacyPreviewUnknown";}
        finally{if(password!=null)Arrays.fill(password,'\0');}
        if(proof!=null)try{proof.discard();}catch(NativeSessionAuthority.Failure pending){code="legacyPreviewSessionUnknown";}
        return new Preview(current.getAsBoolean()?code:"stale",null);
    }
    Outcome previewUnboundAccount(String username,char[] password,java.util.function.BooleanSupplier current){
        Preview preview=prepareUnboundPreview(username,password,current);
        if(preview.proof==null)return new Outcome(preview.code,false,false,false,"legacyPreviewSessionUnknown".equals(preview.code));
        try{
            preview.proof.discard();
            return new Outcome(preview.code,false,false,false,false,false,preview.proof.owner());
        }catch(NativeSessionAuthority.Failure pending){
            return new Outcome(preview.code,false,false,false,true);
        }
    }
    /** Consumes one genuine native proof and installs that snapshot only in a separate empty destination. */
    RebuiltSync.Snapshot transferPreview(PreparedPreview prepared,NativeSessionAuthority target,
        Local separate,java.util.function.BooleanSupplier current)throws Exception{
        if(prepared==null||target==authority||separate==store)throw new IOException("stale cloud proof");
        synchronized(prepared){if(prepared.consumed)throw new IOException("used cloud proof");prepared.consumed=true;}
        requireCurrent(current);
        if(!prepared.legacyBefore.same(store.inspect()))throw new IOException("original ledger changed");
        RebuiltSync.LocalView dest=separate.inspect();
        if(!dest.empty||dest.boundOwner!=null)throw new IOException("cloud destination not empty");
        prepared.provisional.acceptInto(target,owner->{
            requireCurrent(current);
            if(!prepared.owner.equals(owner))throw new NativeSessionAuthority.Failure(NativeSessionAuthority.Kind.WRONG_OWNER);
            try{return separate.installFirst(dest,owner,prepared.snapshot);}
            catch(Exception invalid){throw new NativeSessionAuthority.Failure(NativeSessionAuthority.Kind.STORAGE);}
        });
        return prepared.snapshot;
    }
    private static void requireCurrent(java.util.function.BooleanSupplier current)throws NativeSessionAuthority.Failure{
        if(!current.getAsBoolean())throw new NativeSessionAuthority.Failure(NativeSessionAuthority.Kind.STALE);
    }
    static String failureCode(NativeSessionAuthority.Failure f,String unknown){
        switch(f.kind){
            case WRONG_OWNER:return "wrongAccount";
            case UNAUTHORIZED:return "rejected";
            case OFFLINE:return "offline";
            case INVALID_LOGIN_INPUT:return "loginInvalidInput";
            case LOGIN_RATE_LIMITED:return "loginRateLimited";
            case LOGIN_TLS:return "loginTls";
            case LOGIN_RESPONSE_UNCONFIRMED:return "loginResponseUnconfirmed";
            case LOGIN_SERVICE_UNAVAILABLE:return "loginUnavailable";
            case BUSY:case STALE:return "stale";
            default:return unknown;
        }
    }
    private static String readOnlyPreviewCode(RebuiltSync.Snapshot snapshot)throws IOException{
        if(snapshot.absent())return "legacyPreviewEmpty";
        java.util.Map<String,Object> root=R1Json.object(snapshot.bytes());
        boolean any=false;
        for(String key:new String[]{"meals","exercises","weights","customFoods","customExercises","feed","favorites"}){
            boolean required=key.equals("meals")||key.equals("exercises")||key.equals("weights")||key.equals("customFoods");
            if(!root.containsKey(key)&&!required)continue;
            Object rows=root.get(key);
            if(!(rows instanceof java.util.List))return "legacyPreviewUnknown";
            if(!((java.util.List<?>)rows).isEmpty())any=true;
        }
        return any?"legacyPreviewPresent":"legacyPreviewNoRecords";
    }
    Outcome adoptFirst(String username,char[] password){return adopt(false,username,password,null,()->true);}
    Outcome resumeBoundAccount(String username,char[] password){return adopt(true,username,password,null,()->true);}
    Outcome adoptWithExpectedOwner(boolean resume,String username,char[] password,String expectedOwner){
        if(expectedOwner==null||!expectedOwner.matches("own_[0-9a-f]{32}")){
            if(password!=null)Arrays.fill(password,'\0');
            return new Outcome("wrongAccount",false,false,false,false);
        }
        return adopt(resume,username,password,expectedOwner,()->true);
    }
    Outcome adopt(boolean resume,String username,char[] password,String expectedOwner,
                  java.util.function.BooleanSupplier current){
        NativeSessionAuthority.Provisional provisional=null;
        final boolean[] installed={false},bound={false};
        boolean vaulted=false,revokeUnconfirmed=false;
        String code="review";
        try{
            // Damaged/old/occupied material is a review state, not consent.
            final RebuiltSync.LocalView before=store.inspect();
            if(resume?before.boundOwner==null:!before.empty||before.boundOwner!=null)
                return new Outcome("localReview",false,false,false,false);
            if(resume&&expectedOwner!=null&&!expectedOwner.equals(before.boundOwner))
                return new Outcome("wrongAccount",false,false,false,false);
            final String allowed=resume?before.boundOwner:expectedOwner;
            requireCurrent(current);
            provisional=authority.provisionalLoginForOwner(allowed,username,password,current);
            final ReadPermit permit=provisional.readSession(session->{requireCurrent(current);return authorizedIdentity(session);});
            final RebuiltSync.Snapshot cloud=provisional.readSession(session->{requireCurrent(current);return authorizedSnapshot(permit,session);});
            provisional.accept(owner->{
                try{
                    requireCurrent(current);
                    if(resume&&!before.empty){
                        // Only a successful read. An occupied bound ledger is
                        // never replaced here, even when the cloud is blank.
                        bound[0]=owner.equals(before.boundOwner)&&before.same(store.inspect());
                    }else if(!cloud.absent()){
                        installed[0]=store.installFirst(before,owner,cloud);
                        bound[0]=installed[0];
                    }else bound[0]=store.bindFirstEmpty(before,owner);
                    if(!bound[0])throw new NativeSessionAuthority.Failure(NativeSessionAuthority.Kind.STALE);
                    return true;
                }catch(NativeSessionAuthority.Failure e){throw e;}
                 catch(Exception e){
                    // The owner file is fsynced before opening the new ledger.
                    // On a subsequent file failure, report the binding that did
                    // persist, rather than deleting it or claiming recovery.
                    try{bound[0]=owner.equals(store.inspect().boundOwner);}catch(Exception unreadable){}
                    throw new NativeSessionAuthority.Failure(NativeSessionAuthority.Kind.STORAGE);
                 }
            });
            vaulted=true;
            code=installed[0]?"recovered":resume&&!before.empty?"readOnly":"cloudEmpty";
        }catch(NativeSessionAuthority.Failure f){
            revokeUnconfirmed=f.revokeUnconfirmed;
            code=f.kind==NativeSessionAuthority.Kind.STORAGE?
                bound[0]?"localBoundReauthenticate":"loginRestoreReview":failureCode(f,"loginCloudUnconfirmed");
        }catch(Exception e){code="review";}
        finally {
            if(password!=null)Arrays.fill(password,'\0');
            if(!vaulted&&provisional!=null){
                try{provisional.discard();}
                catch(NativeSessionAuthority.Failure pending){revokeUnconfirmed=true;}
            }
        }
        return new Outcome(code,installed[0],bound[0],vaulted,revokeUnconfirmed);
    }
}
