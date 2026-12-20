package cn.lean.journal;

import java.io.IOException;
import java.net.URI;
import java.time.Clock;
import java.util.Objects;

/** Package-only production composition. No WebView credential or endpoint selection. */
final class AndroidR1Wiring implements NativeSessionAuthority.Wire, NativeBootstrap.ReadWire {
    private final AndroidR1Transport r1;
    private static final URI PRODUCTION_ORIGIN=URI.create("https://lean.anthjail.de5.net/");
    private AndroidR1Wiring(AndroidR1Transport transport){r1=Objects.requireNonNull(transport);}
    static AndroidR1Wiring production(Clock clock,java.util.function.BooleanSupplier validated){
        return production(clock,validated,()->false);
    }
    static AndroidR1Wiring production(Clock clock,java.util.function.BooleanSupplier validated,
                                      java.util.function.BooleanSupplier cleanupNetwork){
        return production(clock,validated,cleanupNetwork,()->true);
    }
    static AndroidR1Wiring production(Clock clock,java.util.function.BooleanSupplier validated,
        java.util.function.BooleanSupplier cleanupNetwork,java.util.function.BooleanSupplier currentLedgerWrites){
        Objects.requireNonNull(validated);Objects.requireNonNull(cleanupNetwork);Objects.requireNonNull(currentLedgerWrites);
        final AndroidR1Transport.Engine platform=new AndroidR1Transport.PlatformHttps();
        return new AndroidR1Wiring(new AndroidR1Transport(PRODUCTION_ORIGIN,clock,(request,stream)->{
            // Runtime trust remains the original platform TLS/hostname verifier.
            // There is no build- or renderer-selected alternate endpoint in this profile.
            if((stream||"PUT".equals(request.method)||"PATCH".equals(request.method)||
                 "POST".equals(request.method)&&"/api/data/meals/delete".equals(request.uri.getPath()))&&!currentLedgerWrites.getAsBoolean())
                throw new IOException("current account is being replaced");
            boolean cleanup="POST".equals(request.method)&&request.bearer!=null&&
                "/api/auth/logout".equals(request.uri.getPath());
            if(!validated.getAsBoolean()&&!(cleanup&&cleanupNetwork.getAsBoolean()))
                throw new IOException("Android network is not validated");
            return platform.exchange(request,stream);
        }));
    }
    AndroidR1Transport onlyIsolatedTransport(){return r1;} // legacy internal method name; no test engine in this leaf
    NativeSessionAuthority sessionAuthority(NativeSessionAuthority.Vault vault,Clock clock){
        return new NativeSessionAuthority(this,vault,clock);
    }
    NativeBootstrap bootstrap(NativeSessionAuthority.Vault vault,Clock clock,NativeBootstrap.Local local){
        return new NativeBootstrap(sessionAuthority(vault,clock),this,local);
    }
    NativeRecordGate mealGate(NativeSessionAuthority authority,NativeMealJournal journal){
        return new NativeRecordGate(authority,r1,journal);
    }
    NativeSettingsGate settingsGate(NativeSessionAuthority authority,Clock clock,NativeSettingsGate.Journal draft){
        return new NativeSettingsGate(authority,r1,clock,draft);
    }
    NativeMealTwoSlots isolatedTwoMealSlots(NativeSessionAuthority authority,Journal journal,
                                          java.io.File noBackup,SessionSignOutFence.DirectorySync directory){
        return new NativeMealTwoSlots(journal,noBackup,directory,authority,r1);
    }
    NativeMealTwoSlots isolatedTwoMealSlots(NativeSessionAuthority authority,Journal journal,java.io.File noBackup,
        SessionSignOutFence.DirectorySync directory,java.util.Set<String> builtin){
        return new NativeMealTwoSlots(journal,noBackup,directory,authority,r1,builtin);
    }
    private static NativeSessionAuthority.Session session(AndroidR1Transport.Lease lease){
        return new NativeSessionAuthority.Session(lease.ownerId,lease.bearerForAuthority(),lease.expiresAt);
    }
    private static AndroidR1Transport.Lease transportLease(NativeSessionAuthority.Session session)throws AndroidR1Transport.Failure{
        return AndroidR1Transport.fromBoundSession(session.owner,session.token,session.expires);
    }
    static NativeSessionAuthority.Failure fault(AndroidR1Transport.Failure failure){
        NativeSessionAuthority.Kind kind;
        switch(failure.problem){
            case UNAUTHORIZED:case EXPIRED_LOCAL:case INVALID_CREDENTIALS:kind=NativeSessionAuthority.Kind.UNAUTHORIZED;break;
            case OWNER_MISMATCH:kind=NativeSessionAuthority.Kind.WRONG_OWNER;break;
            case UNAVAILABLE:case IO:kind=NativeSessionAuthority.Kind.OFFLINE;break;
            case TLS:kind=NativeSessionAuthority.Kind.LOGIN_TLS;break;
            default:kind=NativeSessionAuthority.Kind.UNKNOWN;
        }
        return new NativeSessionAuthority.Failure(kind);
    }
    public NativeSessionAuthority.Session login(String displayed,char[] password)throws NativeSessionAuthority.Failure{
        try{return session(r1.login(displayed,password,"Lean Android"));}
        catch(AndroidR1Transport.Failure f){
            switch(f.problem){
                case INPUT:throw new NativeSessionAuthority.Failure(NativeSessionAuthority.Kind.INVALID_LOGIN_INPUT);
                case RATE_LIMITED:throw new NativeSessionAuthority.Failure(NativeSessionAuthority.Kind.LOGIN_RATE_LIMITED);
                case AUTH_RESULT_UNKNOWN:case PROTOCOL:case REDIRECT:
                    throw new NativeSessionAuthority.Failure(NativeSessionAuthority.Kind.LOGIN_RESPONSE_UNCONFIRMED);
                case UNAVAILABLE:throw new NativeSessionAuthority.Failure(NativeSessionAuthority.Kind.LOGIN_SERVICE_UNAVAILABLE);
                default:throw fault(f);
            }
        }
    }
    public String me(NativeSessionAuthority.Session session)throws NativeSessionAuthority.Failure{
        return verified(session).ownerId;
    }
    public NativeSessionAuthority.Session refresh(NativeSessionAuthority.Session prior)throws NativeSessionAuthority.Failure{
        try{return session(r1.refresh(transportLease(prior)));}
        catch(AndroidR1Transport.Failure f){throw fault(f);}
    }
    public void revoke(NativeSessionAuthority.Session session)throws NativeSessionAuthority.Failure{
        try{r1.logout(transportLease(session));}
        catch(AndroidR1Transport.Failure f){throw fault(f);}
    }
    private AndroidR1Transport.Verified verified(NativeSessionAuthority.Session session)throws NativeSessionAuthority.Failure{
        try{return r1.verify(transportLease(session),session.owner);}
        catch(AndroidR1Transport.Failure f){
            if(f.problem==AndroidR1Transport.Problem.PROTOCOL)
                throw new NativeSessionAuthority.Failure(NativeSessionAuthority.Kind.WRONG_OWNER);
            throw fault(f);
        }
    }
    public NativeBootstrap.ReadPermit verify(NativeSessionAuthority.Session session)throws NativeSessionAuthority.Failure{
        final AndroidR1Transport.Verified proof=verified(session);
        final RebuiltSync.Identity identity=new RebuiltSync.Identity(proof.ownerId,proof.revision);
        return new NativeBootstrap.ReadPermit(){
            private boolean used;
            public RebuiltSync.Identity identity(){return identity;}
            public RebuiltSync.Snapshot get(NativeSessionAuthority.Session same)throws NativeSessionAuthority.Failure{
                synchronized(this){
                    if(same!=session||used)throw new NativeSessionAuthority.Failure(NativeSessionAuthority.Kind.STALE);
                    used=true;
                }
                try{
                    AndroidR1Transport.Ledger read=r1.get(proof,identity.revision);
                    return new RebuiltSync.Snapshot(read.revision,read.data()==null?null:
                        R1Json.bytes(read.data(),AndroidR1Transport.READ_LIMIT));
                }catch(AndroidR1Transport.Failure f){throw fault(f);}
                 catch(IOException failure){throw new NativeSessionAuthority.Failure(NativeSessionAuthority.Kind.UNKNOWN);}
            }
        };
    }
}
