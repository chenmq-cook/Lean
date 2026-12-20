package cn.lean.journal;

import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
import java.util.Objects;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

/** Source-only session controller. Vault implementations own encryption and durability. */
public final class NativeSessionAuthority {
    public interface Wire {
        Session login(String username, char[] password) throws Failure;
        default String me(String token)throws Failure{throw new Failure(Kind.UNKNOWN);}
        default Session refresh(String token)throws Failure{throw new Failure(Kind.UNKNOWN);}
        default void revoke(String token)throws Failure{throw new Failure(Kind.UNKNOWN);}
        default String me(Session session)throws Failure{return me(session.token);}
        default Session refresh(Session session)throws Failure{return refresh(session.token);}
        default void revoke(Session session)throws Failure{revoke(session.token);} // remote-confirmed
    }
    public interface Vault {
        Session load(String boundOwner) throws Failure;
        void save(String boundOwner, Session session) throws Failure;
        void clear(String boundOwner) throws Failure;
        /** True for a committed or indeterminate sign-out marker. A read error must fail closed. */
        boolean blocksRestore(String boundOwner) throws Failure;
        void persistSignOut(String boundOwner) throws Failure;
        void clearSignOut(String boundOwner) throws Failure;
        default void invalidateOwnerKey(String boundOwner)throws Failure{throw new Failure(Kind.STORAGE);}
        default boolean hasStoredSessionForSignOut(String boundOwner)throws Failure{return load(boundOwner)!=null;}
    }
    public enum Kind { UNAUTHORIZED, OFFLINE, UNKNOWN, WRONG_OWNER, STALE, BUSY, STORAGE, INVALID_LOGIN_INPUT, LOGIN_RATE_LIMITED, LOGIN_TLS, LOGIN_RESPONSE_UNCONFIRMED, LOGIN_SERVICE_UNAVAILABLE }
    public static final class Failure extends Exception {
        public final Kind kind;
        public final boolean revokeUnconfirmed,localRestoreBlocked;
        public Failure(Kind k) { this(k,false); }
        Failure(Kind k,boolean revokeUnconfirmed){this(k,revokeUnconfirmed,false);}
        Failure(Kind k,boolean revokeUnconfirmed,boolean localRestoreBlocked){
            super(k.name());kind=k;this.revokeUnconfirmed=revokeUnconfirmed;
            this.localRestoreBlocked=localRestoreBlocked;
        }
    }
    public static final class Session {
        public final String owner, token;
        public final Instant expires;
        public Session(String owner,String token,Instant expires) {
            this.owner=owner;this.token=token;this.expires=expires;
        }
    }
    public static final class Lease {
        public final String owner, token;
        private final UUID generation;
        private Lease(Session s,UUID g){owner=s.owner;token=s.token;generation=g;}
    }
    private final Wire wire;
    private final Vault vault;
    private final Clock clock;
    private UUID generation=UUID.randomUUID();
    private UUID newMealGeneration=UUID.randomUUID();
    private String owner;
    private final Set<String> locallySignedOutOwners=new HashSet<>();
    // A confirmed user's previous attempt was fenced in process but not on disk.
    // This only keeps an explicit local retry possible; it cannot restore a lease.
    private final Set<String> localSignOutRetry=new HashSet<>();
    private Session live;
    private UUID refreshing,provisionalAttempt;
    public NativeSessionAuthority(Wire w,Vault v,Clock c) {
        wire=Objects.requireNonNull(w);vault=Objects.requireNonNull(v);clock=Objects.requireNonNull(c);
    }
    public synchronized void bind(String stableOwner) {
        owner=stableOwner; invalidate();
    }
    private void resetTransport(){
        live=null;generation=UUID.randomUUID();refreshing=null;provisionalAttempt=null;
    }
    private void invalidate(){newMealGeneration=UUID.randomUUID();resetTransport();}
    private void current(UUID g,String o)throws Failure{
        if(!generation.equals(g)||!Objects.equals(owner,o))throw new Failure(Kind.STALE);
    }
    private void valid(Session s,String bound)throws Failure{
        if(bound==null || s==null || !bound.equals(s.owner))throw new Failure(Kind.WRONG_OWNER);
        if(s.token==null||s.token.isEmpty()||s.expires==null||!s.expires.isAfter(clock.instant()))throw new Failure(Kind.UNAUTHORIZED);
    }
    private void verify(Session s,String bound)throws Failure{
        valid(s,bound);
        if(!bound.equals(wire.me(s)))throw new Failure(Kind.WRONG_OWNER);
    }
    public void login(String username,char[] password)throws Failure{
        final UUID g; final String o;
        try {
            synchronized(this){o=owner;if(o==null)throw new Failure(Kind.WRONG_OWNER);invalidate();g=generation;}
            char[] copy=password.clone();
            Session s;
            try{s=wire.login(username,copy);}finally{Arrays.fill(copy,'\0');}
            synchronized(this){current(g,o);}
            verify(s,o);
            synchronized(this){current(g,o);saveExplicitLogin(o,s);}
        }finally{Arrays.fill(password,'\0');}
    }
    private void saveExplicitLogin(String owner,Session verified)throws Failure{
        vault.save(owner,verified);
        // An explicit, verified login may reactivate only after its new
        // encrypted session is durable. A refresh must never remove the gate.
        vault.clearSignOut(owner);
        locallySignedOutOwners.remove(owner);
        localSignOutRetry.remove(owner);
        live=verified;
    }
    public interface AdoptionPolicy {
        /** Under the authority lock, atomically check local provenance and bind an eligible ledger. */
        boolean tryAcceptOwner(String stableOwner) throws Failure;
    }
    // The provisional bearer stays in native code and is never saved or
    // exposed to the renderer before explicit adoption.
    interface ProvisionalRead<T> { T read(String stableOwner,String bearer)throws Failure; }
    interface NativeRead<T> { T read(Session session)throws Failure; }
    public synchronized void cancelProvisional(){if(provisionalAttempt!=null)invalidate();}
    public final class Provisional {
        private final UUID at;
        private final String priorOwner;
        private Session held;
        private Provisional(UUID at,String priorOwner,Session s){this.at=at;this.priorOwner=priorOwner;held=s;}
        <T> T read(ProvisionalRead<T> action)throws Failure{
            return readSession(session->action.read(session.owner,session.token));
        }
        <T> T readSession(NativeRead<T> action)throws Failure{
            final Session s;
            synchronized(NativeSessionAuthority.this){
                current(at,priorOwner);s=held;
                if(s==null)throw new Failure(Kind.STALE);
                valid(s,s.owner);
            }
            final T result;
            try{result=action.read(s);}
            catch(Failure f){
                synchronized(NativeSessionAuthority.this){
                    current(at,priorOwner);
                    if(held!=s)throw new Failure(Kind.STALE);
                }
                throw f;
            }
            synchronized(NativeSessionAuthority.this){
                current(at,priorOwner);
                if(held!=s)throw new Failure(Kind.STALE);
                valid(s,s.owner);
            }
            return result;
        }
        public void accept(AdoptionPolicy policy)throws Failure{
            synchronized(NativeSessionAuthority.this){
                current(at,priorOwner);
                if(held==null)throw new Failure(Kind.STALE);
                Session s=held;
                valid(s,s.owner);
                if(!policy.tryAcceptOwner(s.owner))throw new Failure(Kind.WRONG_OWNER);
                owner=s.owner;
                invalidate();
                // Keep the provisional handle available for best-effort
                // revocation if encrypted vault persistence fails.
                saveExplicitLogin(owner,s);
                held=null;
            }
        }
        // The verified bearer moves only to the private Vault of a different,
        // freshly reserved ledger and never becomes live in the legacy ledger.
        void acceptInto(NativeSessionAuthority target,AdoptionPolicy policy)throws Failure{
            if(target==null||target==NativeSessionAuthority.this)throw new Failure(Kind.STALE);
            synchronized(NativeSessionAuthority.this){
                current(at,priorOwner);
                if(held==null||priorOwner!=null)throw new Failure(Kind.STALE);
                valid(held,held.owner);
                target.acceptTransferred(held,policy);
                invalidate();
                held=null;
            }
        }
        public void discard()throws Failure{
            final Session s;
            synchronized(NativeSessionAuthority.this){
                s=held;held=null;
                if(at.equals(provisionalAttempt))provisionalAttempt=null;
            }
            if(s!=null)wire.revoke(s);
        }
    }
    private synchronized void acceptTransferred(Session session,AdoptionPolicy policy)throws Failure{
        if(owner!=null||live!=null||refreshing!=null||provisionalAttempt!=null)throw new Failure(Kind.STALE);
        valid(session,session.owner);
        if(!policy.tryAcceptOwner(session.owner))throw new Failure(Kind.STALE);
        owner=session.owner;invalidate();saveExplicitLogin(owner,session);
    }
    public Provisional provisionalLogin(String username,char[] password)throws Failure{
        return provisionalLoginForOwner(null,username,password);
    }
    Provisional provisionalLoginForOwner(String locallyBoundOwner,String username,char[] password)throws Failure{
        return provisionalLoginForOwner(locallyBoundOwner,username,password,()->true);
    }
    Provisional provisionalLoginForOwner(String locallyBoundOwner,String username,char[] password,
        java.util.function.BooleanSupplier window)throws Failure{
        UUID at=null;final String prior;
        Session s=null;
        try{
            synchronized(this){
                prior=owner;
                if(!window.getAsBoolean())throw new Failure(Kind.STALE);
                if(prior!=null&&!prior.equals(locallyBoundOwner))throw new Failure(Kind.WRONG_OWNER);
                invalidate();at=generation;provisionalAttempt=at;
            }
            char[] copy=password.clone();
            try{s=wire.login(username,copy);}finally{Arrays.fill(copy,'\0');}
            synchronized(this){current(at,prior);}
            if(!window.getAsBoolean())throw new Failure(Kind.STALE);
            verify(s,locallyBoundOwner!=null?locallyBoundOwner:s==null?null:s.owner);
            synchronized(this){current(at,prior);if(!window.getAsBoolean())throw new Failure(Kind.STALE);return new Provisional(at,prior,s);}
        }catch(Failure f){
            synchronized(this){if(at!=null&&at.equals(provisionalAttempt))provisionalAttempt=null;}
            if(s!=null&&s.token!=null)try{wire.revoke(s);}
            catch(Failure pending){throw new Failure(f.kind,true);}
            throw f;
        }finally{Arrays.fill(password,'\0');}
    }
    public boolean restore()throws Failure{return restoreFor(null);}
    private boolean restoreFor(String expected)throws Failure{
        final UUID g; final String o; final Session s;
        synchronized(this){
            o=owner;
            if(expected!=null&&!expected.equals(o))throw new Failure(Kind.STALE);
            if(o==null||locallySignedOutOwners.contains(o))return false;
            if(live!=null)return true;
            if(refreshing!=null||provisionalAttempt!=null)throw new Failure(Kind.BUSY);
            // Same-owner passive verification can change a transport lease, not an open new-meal form.
            resetTransport();g=generation;
            // Check durable sign-out before reading a bearer or contacting /me.
            if(vault.blocksRestore(o))return false;
            s=vault.load(o);if(s==null)return false;
        }
        try{verify(s,o);}catch(Failure f){
            synchronized(this){current(g,o);rejectReadIdentity(o,f);}
            throw f;
        }
        synchronized(this){current(g,o);live=s;return true;}
    }
    private void rejectReadIdentity(String o,Failure f)throws Failure{
        if(f.kind==Kind.UNAUTHORIZED||f.kind==Kind.WRONG_OWNER){
            invalidate();locallySignedOutOwners.add(o);
            // Do not let a storage error disguise an unverifiable identity or
            // re-authorize this process. Disk failure remains a separate risk.
            try{vault.clear(o);}catch(Failure cleanup){}
        }
    }
    Lease leaseForBoundRead(String stableOwner)throws Failure{
        synchronized(this){
            if(stableOwner==null)throw new Failure(Kind.WRONG_OWNER);
            if(provisionalAttempt!=null)throw new Failure(Kind.BUSY);
            if(owner==null){owner=stableOwner;resetTransport();}
            if(!stableOwner.equals(owner))throw new Failure(Kind.WRONG_OWNER);
            if(live!=null)return lease();
        }
        if(!restoreFor(stableOwner))return null;
        synchronized(this){
            if(!stableOwner.equals(owner))throw new Failure(Kind.STALE);
            return lease();
        }
    }
    private Session readLease(Lease authority)throws Failure{
        current(authority.generation,authority.owner);
        if(live==null||!live.token.equals(authority.token)||refreshing!=null)throw new Failure(Kind.STALE);
        valid(live,owner);
        return live;
    }
    <T> T read(Lease authority,NativeRead<T> action)throws Failure{
        final Session s;
        synchronized(this){s=readLease(authority);}
        final T result;
        try{result=action.read(s);}catch(Failure f){
            synchronized(this){readLease(authority);rejectReadIdentity(authority.owner,f);}
            throw f;
        }
        synchronized(this){if(readLease(authority)!=s)throw new Failure(Kind.STALE);}
        return result;
    }
    synchronized boolean hasLocalSignOutCandidate(String boundOwner){
        if(boundOwner==null||(owner!=null&&!owner.equals(boundOwner))||provisionalAttempt!=null)return false;
        if(locallySignedOutOwners.contains(boundOwner))return false;
        if(live!=null&&boundOwner.equals(live.owner))return true;
        try{return !vault.blocksRestore(boundOwner)&&vault.hasStoredSessionForSignOut(boundOwner);}
        catch(Failure unconfirmed){return false;}
    }
    synchronized void suspendLocalActivity(){
        generation=UUID.randomUUID();newMealGeneration=UUID.randomUUID();refreshing=null;provisionalAttempt=null;
    }
    /** Native local editor scope only; not a bearer or networking permission. */
    static final class LocalEditScope {
        private final UUID generation,newMeal,newExercise;
        private final String active;
        final String documentOwner;
        private LocalEditScope(UUID g,String active,String document,UUID newMeal){
            this(g,active,document,newMeal,null);
        }
        private LocalEditScope(UUID g,String active,String document,UUID newMeal,UUID newExercise){
            generation=g;this.active=active;documentOwner=document;this.newMeal=newMeal;this.newExercise=newExercise;
        }
    }
    synchronized LocalEditScope captureLocalEditScope(String documentOwner)throws Failure{
        if(documentOwner==null||owner!=null&&!owner.equals(documentOwner)||provisionalAttempt!=null)
            throw new Failure(Kind.STALE);
        return new LocalEditScope(generation,owner,documentOwner,null);
    }
    // This only permits recording an explicit local intent. The send still requires
    // its own live same-owner lease, verified GET, stamp and generation.
    synchronized boolean canRecordExerciseIntent(String documentOwner){
        try{requireNewMealOwner(documentOwner);return OwnerCloudArea.validOwner(documentOwner);}
        catch(Failure unsafe){return false;}
    }
    synchronized void commitLocalEdit(LocalEditScope scope,Runnable nativeCommit)throws Failure{
        if(scope==null||scope.newMeal!=null||scope.newExercise!=null)throw new Failure(Kind.STALE);
        current(scope.generation,scope.active);
        if(provisionalAttempt!=null||owner!=null&&!owner.equals(scope.documentOwner))throw new Failure(Kind.STALE);
        nativeCommit.run();
    }
    // Only a trusted manual new-meal editor may use this local-only fence. All existing editor,
    // receive, delete, and remote-write callers keep the original transport-generation checks.
    synchronized LocalEditScope captureNewLocalMealScope(String documentOwner)throws Failure{
        requireNewMealOwner(documentOwner);
        return new LocalEditScope(generation,owner,documentOwner,newMealGeneration);
    }
    // Same-owner passive readback may rotate networking proofs but cannot change
    // the attached diary. New exercises use their own local-only scope variant.
    synchronized LocalEditScope captureNewLocalExerciseScope(String documentOwner)throws Failure{
        requireNewMealOwner(documentOwner);
        if(!OwnerCloudArea.validOwner(documentOwner))throw new Failure(Kind.STALE);
        return new LocalEditScope(generation,owner,documentOwner,null,newMealGeneration);
    }
    synchronized void commitNewLocalExercise(LocalEditScope scope,Runnable nativeCommit)throws Failure{
        if(scope==null||!newMealGeneration.equals(scope.newExercise))throw new Failure(Kind.STALE);
        requireNewMealOwner(scope.documentOwner);
        nativeCommit.run();
    }
    private void requireNewMealOwner(String documentOwner)throws Failure{
        if(documentOwner==null||owner!=null&&!owner.equals(documentOwner)||provisionalAttempt!=null||
            locallySignedOutOwners.contains(documentOwner)||vault.blocksRestore(documentOwner))throw new Failure(Kind.STALE);
    }
    synchronized void commitNewLocalMeal(LocalEditScope scope,Runnable nativeCommit)throws Failure{
        if(scope==null||!newMealGeneration.equals(scope.newMeal))throw new Failure(Kind.STALE);
        requireNewMealOwner(scope.documentOwner);
        nativeCommit.run();
    }
    public synchronized Lease lease()throws Failure{
        valid(live,owner);if(refreshing!=null)throw new Failure(Kind.BUSY);
        return new Lease(live,generation);
    }
    /** Call again before applying results; execute the local commit under the same fence. */
    public synchronized void apply(Lease lease,Runnable localCommit)throws Failure{
        current(lease.generation,lease.owner);
        if(live==null||!live.token.equals(lease.token)||refreshing!=null)throw new Failure(Kind.STALE);
        valid(live,owner);localCommit.run();
    }
    public void refresh()throws Failure{
        final Lease prior;final Session currentSession;
        synchronized(this){prior=lease();currentSession=live;refreshing=prior.generation;}
        try{
            Session next=wire.refresh(currentSession);
            // Revocation, sign-out or owner change may happen while the server
            // has committed rotation but the ACK is still held. A late token
            // must not be used even for an additional identity request.
            synchronized(this){current(prior.generation,prior.owner);}
            if(next!=null&&prior.token.equals(next.token))throw new Failure(Kind.UNKNOWN);
            verify(next,prior.owner);
            synchronized(this){
                current(prior.generation,prior.owner);vault.save(owner,next);live=next;
                generation=UUID.randomUUID();newMealGeneration=UUID.randomUUID();refreshing=null;
            }
        }catch(Failure f){
            synchronized(this){
                current(prior.generation,prior.owner);
                // A transport failure may follow a committed rotation. Do not retry the old token;
                // restore performs only readback /me, not refresh.
                invalidate();
                if(f.kind==Kind.UNAUTHORIZED||f.kind==Kind.WRONG_OWNER)vault.clear(owner);
            }
            throw f;
        }
    }
    /** A trusted native owner/restore check wraps the entire local invalidation. */
    interface SignOutFence { void withinCurrentDocument(Runnable persist)throws Failure; }
    private static final class LocalSignOut {
        Session revocation;
        boolean storageError,localBlocked;
        UUID generation;
    }
    synchronized boolean offerExplicitSignOut(String bound){
        return bound!=null&&(owner==null||owner.equals(bound))&&provisionalAttempt==null&&
            (localSignOutRetry.contains(bound)||hasLocalSignOutCandidate(bound));
    }
    synchronized LocalEditScope captureBoundSignOut(String bound)throws Failure{
        if(!offerExplicitSignOut(bound))throw new Failure(Kind.STALE);
        return captureLocalEditScope(bound);
    }
    void logoutBound(LocalEditScope scope,SignOutFence fence,Runnable stopped,
                     java.util.function.BooleanSupplier remoteCurrent)throws Failure{
        final LocalSignOut local=new LocalSignOut();
        synchronized(this){
            if(scope==null||scope.newMeal!=null||scope.newExercise!=null)throw new Failure(Kind.STALE);
            current(scope.generation,scope.active);
            final String o=scope.documentOwner;
            if(!offerExplicitSignOut(o))throw new Failure(Kind.STALE);
            fence.withinCurrentDocument(()->{
                // A previously verified live session alone can authorize remote revocation.
                // Never make a cold session live or load its bearer just to say it was revoked.
                if(o.equals(owner)&&live!=null&&o.equals(live.owner)&&refreshing==null&&
                   live.token!=null&&!live.token.isEmpty()&&live.expires!=null&&live.expires.isAfter(clock.instant()))
                    local.revocation=live;
                invalidate();
                local.generation=generation;
                locallySignedOutOwners.add(o);
                try{vault.persistSignOut(o);local.localBlocked=true;}catch(Failure bad){local.storageError=true;}
                try{vault.clear(o);local.localBlocked=true;}catch(Failure bad){local.storageError=true;}
                if(!local.localBlocked)try{vault.invalidateOwnerKey(o);local.localBlocked=true;}
                catch(Failure bad){local.storageError=true;}
                if(local.localBlocked)localSignOutRetry.remove(o);else localSignOutRetry.add(o);
            });
        }
        if(local.generation==null)throw new Failure(Kind.STALE);
        stopped.run();
        boolean canRevoke;
        synchronized(this){canRevoke=local.revocation!=null&&local.generation.equals(generation)&&remoteCurrent.getAsBoolean();}
        if(!canRevoke)throw new Failure(local.storageError?Kind.STORAGE:Kind.UNKNOWN,true,local.localBlocked);
        try{wire.revoke(local.revocation);}
        catch(Failure pending){throw new Failure(local.storageError?Kind.STORAGE:pending.kind,true,local.localBlocked);}
        if(local.storageError)throw new Failure(Kind.STORAGE,false,local.localBlocked);
    }
    /** Invalidate immediately, then report local and remote assurances separately. */
    public void logout()throws Failure{
        Session candidate;
        boolean storageError=false,localBlocked=false;
        synchronized(this){
            final String o=owner;
            candidate=live;
            invalidate();
            if(o!=null){
                locallySignedOutOwners.add(o);
                // On explicit logout only, a cached bearer may be read solely
                // to attempt revocation, never to reauthorize the account.
                try{vault.persistSignOut(o);localBlocked=true;}catch(Failure bad){storageError=true;}
                if(candidate==null)try{candidate=vault.load(o);}catch(Failure bad){storageError=true;}
                if(candidate!=null&&(!o.equals(candidate.owner)||candidate.token==null||candidate.token.isEmpty()))candidate=null;
                try{vault.clear(o);localBlocked=true;}catch(Failure bad){storageError=true;}
                // New, owner-specific AndroidKeyStore alias only; no access to
                // formal or other owners' aliases. If this also fails, honesty
                // about cold-start safety takes priority over claiming logout.
                if(!localBlocked)try{vault.invalidateOwnerKey(o);localBlocked=true;}
                catch(Failure bad){storageError=true;}
            }
        }
        if(candidate==null)throw new Failure(storageError?Kind.STORAGE:Kind.UNKNOWN,true,localBlocked);
        try{wire.revoke(candidate);}
        catch(Failure pending){throw new Failure(storageError?Kind.STORAGE:pending.kind,true,localBlocked);}
        if(storageError)throw new Failure(Kind.STORAGE,false,localBlocked);
    }
}
