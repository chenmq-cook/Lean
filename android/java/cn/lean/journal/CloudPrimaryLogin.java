package cn.lean.journal;

import java.io.IOException;
import java.time.Clock;
import java.util.Arrays;
import java.util.function.BooleanSupplier;

/** Explicit login. Guest data stays isolated. Resume only an authenticated owner's published v2 ledger. */
final class CloudPrimaryLogin {
    static final class Result {
        final String code;final boolean switched;
        Result(String code,boolean switched){this.code=code;this.switched=switched;}
    }
    static final class InitialRead {
        private final AndroidR1Transport.Ledger cloud;
        private final String owner;
        private final byte[] bytes;
        private InitialRead(AndroidR1Transport.Ledger cloud,String owner)throws IOException{
            if(!cloud.readForOwner(owner)||cloud.data()==null&&cloud.revision!=0)throw new IOException("snapshot identity does not match");
            this.cloud=cloud;this.owner=owner;
            this.bytes=cloud.data()==null?null:R1Json.bytes(cloud.data(),Journal.MAX_DOC);
        }
        String owner(){return owner;}
        long revision(){return cloud.revision;}
        byte[] bytes(){return bytes==null?null:bytes.clone();}
    }
    private final OwnerCloudArea areas;
    private final AndroidR1Transport wire;
    private final NativeSessionAuthority.Wire authorityWire;
    private final OwnerCloudArea.VaultFactory vaults;
    private final Clock clock;
    private final SessionSignOutFence.DirectorySync durable;
    private final NativeSessionAuthority provisional;
    CloudPrimaryLogin(OwnerCloudArea areas,AndroidR1Transport wire,NativeSessionAuthority.Wire authorityWire,
        OwnerCloudArea.VaultFactory vaults,Clock clock,SessionSignOutFence.DirectorySync durable){
        this.areas=areas;this.wire=wire;this.authorityWire=authorityWire;this.vaults=vaults;this.clock=clock;this.durable=durable;
        this.provisional=new NativeSessionAuthority(authorityWire,new NoVault(),clock);
    }
    void cancel(){provisional.cancelProvisional();}
    private static final class NoVault implements NativeSessionAuthority.Vault{
        private static NativeSessionAuthority.Failure prohibited(){return new NativeSessionAuthority.Failure(NativeSessionAuthority.Kind.STORAGE);}
        public NativeSessionAuthority.Session load(String owner)throws NativeSessionAuthority.Failure{throw prohibited();}
        public void save(String owner,NativeSessionAuthority.Session session)throws NativeSessionAuthority.Failure{throw prohibited();}
        public void clear(String owner)throws NativeSessionAuthority.Failure{throw prohibited();}
        public boolean blocksRestore(String owner){return true;}
        public void persistSignOut(String owner)throws NativeSessionAuthority.Failure{throw prohibited();}
        public void clearSignOut(String owner)throws NativeSessionAuthority.Failure{throw prohibited();}
    }
    private static void check(BooleanSupplier current)throws NativeSessionAuthority.Failure{
        if(!current.getAsBoolean())throw new NativeSessionAuthority.Failure(NativeSessionAuthority.Kind.STALE);
    }
    private AndroidR1Transport.Verified verify(NativeSessionAuthority.Session s)throws NativeSessionAuthority.Failure{
        try{return wire.verify(AndroidR1Transport.fromBoundSession(s.owner,s.token,s.expires),s.owner);}
        catch(AndroidR1Transport.Failure invalid){throw AndroidR1Wiring.fault(invalid);}
    }
    Result login(OwnerCloudArea.Selection prior,String username,char[] secret,BooleanSupplier current){
        NativeSessionAuthority.Provisional proof=null;
        NativeSessionAuthority target=null;
        boolean adopted=false,switched=false;
        String code="loginCloudUnconfirmed";
        try{
            check(current);
            if(prior==null||!OwnerCloudArea.same(prior,areas.read()))throw new NativeSessionAuthority.Failure(NativeSessionAuthority.Kind.STALE);
            proof=provisional.provisionalLoginForOwner(null,username,secret,current);
            AndroidR1Transport.Verified identity=proof.readSession(session->{check(current);return verify(session);});
            AndroidR1Transport.Ledger cloud=proof.readSession(session->{
                check(current);
                if(!session.owner.equals(identity.ownerId))throw new NativeSessionAuthority.Failure(NativeSessionAuthority.Kind.WRONG_OWNER);
                try{return wire.get(identity,identity.revision);}
                catch(AndroidR1Transport.Failure failed){throw AndroidR1Wiring.fault(failed);}
            });
            check(current);
            if(!cloud.readForOwner(identity.ownerId)||!OwnerCloudArea.validName(identity.verifiedUsername))
                throw new NativeSessionAuthority.Failure(NativeSessionAuthority.Kind.WRONG_OWNER);
            InitialRead verified=new InitialRead(cloud,identity.ownerId);
            code="loginRestoreReview";
            OwnerCloudArea.NewArea previous=areas.recoverable(prior,verified,identity.verifiedUsername);
            if(previous!=null){
                // Keep the original restore epoch, outboxes and confirmed baseline together.
                // The fresh GET proves the owner only. It does not acknowledge local changes
                // or authorize a replacement. Normal foreground readback handles divergence.
                target=new NativeSessionAuthority(authorityWire,vaults.open(previous.paths),clock);
                proof.acceptInto(target,owner->{
                    check(current);
                    return verified.owner().equals(owner)&&previous.selected.owner.equals(owner);
                });
                adopted=true;
                areas.resume(prior,previous,verified,vaults,clock,current);
                switched=true;
                return new Result("localLedgerResumed",true);
            }
            OwnerCloudArea.NewArea fresh=areas.stage(identity.ownerId,identity.verifiedUsername,current);
            Journal journal=new Journal(fresh.paths.journal);
            if(!journal.initializeVacantCloud())throw new IOException("fresh journal unavailable");
            JournalFirstPullStore store=new JournalFirstPullStore(journal,fresh.paths.meta);
            RebuiltSync.LocalView pending=store.inspect();
            if(!pending.empty||pending.boundOwner!=null)throw new IOException("fresh journal unavailable");
            target=new NativeSessionAuthority(authorityWire,vaults.open(fresh.paths),clock);
            proof.acceptInto(target,owner->{
                check(current);
                if(!owner.equals(verified.owner()))throw new NativeSessionAuthority.Failure(NativeSessionAuthority.Kind.WRONG_OWNER);
                try{
                    return verified.bytes==null?store.bindFirstEmpty(pending,owner):
                        store.installFirst(pending,owner,new RebuiltSync.Snapshot(verified.revision(),verified.bytes));
                }catch(Exception invalid){throw new NativeSessionAuthority.Failure(NativeSessionAuthority.Kind.STORAGE);}
            });
            adopted=true;
            ConfirmedForegroundBase anchor=new ConfirmedForegroundBase(journal,fresh.paths.meta,durable,
                (scope,commit)->AndroidR1Foreground.Notice.of(AndroidR1Foreground.Notice.Code.REVIEW,-1),clock);
            anchor.seedCloudPrimaryInitial(verified,target,current);
            areas.publish(prior,fresh,verified,vaults,clock,current);
            switched=true;code=verified.bytes==null?"cloudEmpty":"readOnly";
        }catch(NativeSessionAuthority.Failure failure){
            code=failure.revokeUnconfirmed?"legacyPreviewSessionUnknown":NativeBootstrap.failureCode(failure,code);
        }catch(Exception unavailable){
            // The previous view was not replaced; never reinterpret an unreadable or malformed cloud as empty.
        }finally{
            if(secret!=null)Arrays.fill(secret,'\0');
            if(!switched)try{
                if(adopted&&target!=null)target.logout();
                else if(proof!=null)proof.discard();
            }catch(NativeSessionAuthority.Failure uncertain){
                if(uncertain.revokeUnconfirmed||!adopted)code="legacyPreviewSessionUnknown";
            }
        }
        return new Result(code,switched);
    }
}
