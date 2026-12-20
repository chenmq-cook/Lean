package cn.lean.journal;

import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.*;
import java.util.function.BooleanSupplier;

/** Only a native confirmation can authorize restoring a single cloud row locally. */
final class NativeScopedDeleteReview {
    static final List<String> TABLES=Collections.unmodifiableList(Arrays.asList("exercises","weights","customFoods"));
    private final NativeFixtureActions flow;
    private final NativeSessionAuthority auth;
    private final AndroidR1Transport transport;
    private final Clock clock;
    private final AtomicReference<Approval> approved=new AtomicReference<>();
    NativeScopedDeleteReview(NativeFixtureActions f,NativeSessionAuthority a,AndroidR1Transport t,Clock c){
        flow=f;auth=a;transport=t;clock=c;
    }
    static final class Prompt {
        final String table,id,token=UUID.randomUUID().toString();
        final NativeExerciseOutbox.Review held;
        final AndroidR1Foreground.Binding scope;
        final NativeSessionAuthority.Lease lease;
        final Instant expires;
        final Map<String,Object> remote;
        final long revision;
        final AtomicBoolean used=new AtomicBoolean();
        Prompt(String t,String id,NativeExerciseOutbox.Review h,AndroidR1Foreground.Binding s,NativeSessionAuthority.Lease l,
               Instant e,Map<String,Object> row,long r){
            table=t;this.id=id;held=h;scope=s;lease=l;expires=e;remote=row;revision=r;
        }
    }
    private static final class Approval {
        final Prompt prompt; final AndroidR1Transport.Ledger read; final Instant expires;
        Approval(Prompt p,AndroidR1Transport.Ledger r,Instant e){prompt=p;read=r;expires=e;}
    }
    void invalidate(){approved.set(null);}
    private AndroidR1Foreground.Binding binding(){
        String o=flow.documentOwner(),e=flow.meals.restoreEpoch();
        return o==null||e==null?null:new AndroidR1Foreground.Binding(o,e);
    }
    private boolean live(AndroidR1Foreground.Binding s,BooleanSupplier current){
        return current.getAsBoolean()&&flow.transportUsable()&&s.owner.equals(flow.documentOwner())&&
            s.restoreEpoch.equals(flow.meals.restoreEpoch());
    }
    private AndroidR1Transport.Ledger read(NativeSessionAuthority.Lease lease,long floor)throws Exception{
        return auth.read(lease,session->{
            try{return transport.get(transport.verify(AndroidR1Transport.fromBoundSession(session.owner,session.token,session.expires),session.owner),floor);}
            catch(AndroidR1Transport.Failure x){throw AndroidR1Wiring.fault(x);}
        });
    }
    private boolean noOtherTicket(AndroidR1Foreground.Binding s,String t,String id)throws Exception{
        return !flow.meals.primary.holdsRecord(s.owner,t,id)&&!flow.meals.overflow.holdsRecord(s.owner,t,id);
    }
    List<Map<String,Object>> list()throws Exception{
        AndroidR1Foreground.Binding s=binding(); List<Map<String,Object>> rows=new ArrayList<>();
        if(s!=null)for(String t:TABLES)rows.addAll(flow.meals.recordOutbox(t).reviewRows(s));
        return rows;
    }
    Prompt open(String table,String id,BooleanSupplier current)throws Exception{
        invalidate();
        AndroidR1Foreground.Binding s=binding();
        if(s==null||!TABLES.contains(table)||!NativeMealDeletions.validId(id)||!live(s,current))return null;
        NativeSessionAuthority.Lease lease=auth.leaseForBoundRead(s.owner);
        if(lease==null)return null;
        AndroidR1Transport.Ledger wire=read(lease,0); NativeExerciseOutbox lane=flow.meals.recordOutbox(table);
        if(!live(s,current)||!wire.supportsRecordMutations()||!lane.acceptsReviewCloud(s,wire))return null;
        NativeExerciseOutbox.Review held=lane.review(s,id); Map<String,Object> row=NativeExerciseOutbox.cloudReviewRow(table,id,wire.data());
        return held==null||row==null||!noOtherTicket(s,table,id)?null:
            new Prompt(table,id,held,s,lease,clock.instant().plusSeconds(60),row,wire.revision);
    }
    String confirm(Prompt p,BooleanSupplier current)throws Exception{
        if(p==null||!p.used.compareAndSet(false,true)||!p.expires.isAfter(clock.instant())||!live(p.scope,current))return null;
        AndroidR1Transport.Ledger read=read(p.lease,p.revision);
        if(!p.expires.isAfter(clock.instant())||!live(p.scope,current)||!read.supportsRecordMutations()||
           !flow.meals.recordOutbox(p.table).acceptsReviewCloud(p.scope,read)||
           !VerifiedBatch.same(p.remote,NativeExerciseOutbox.cloudReviewRow(p.table,p.id,read.data())))return null;
        approved.set(new Approval(p,read,clock.instant().plusSeconds(5)));return p.token;
    }
    boolean apply(String token,BooleanSupplier current)throws Exception{
        Approval a=approved.get();
        if(a==null||!a.prompt.token.equals(token)||!approved.compareAndSet(a,null))return false;
        Prompt p=a.prompt;
        if(!a.expires.isAfter(clock.instant())||!p.expires.isAfter(clock.instant())||!live(p.scope,current))return false;
        boolean[] applied={false};Exception[] problem={null};
        auth.apply(p.lease,()->{synchronized(flow.journal){try{
            if(live(p.scope,current)&&a.expires.isAfter(clock.instant())&&p.expires.isAfter(clock.instant())&&noOtherTicket(p.scope,p.table,p.id))
                applied[0]=flow.meals.recordOutbox(p.table).applyReview(p.scope,p.id,p.held,a.read);
        }catch(Exception failure){problem[0]=failure;}}});
        if(problem[0]!=null)throw problem[0];return applied[0];
    }
    static String text(Object value){
        if(!(value instanceof String)&&!(value instanceof Number))return "";
        String s=value.toString().replaceAll("[\\p{Cntrl}\\p{Cf}]"," ").trim();
        return s.codePointCount(0,s.length())>64?s.substring(0,s.offsetByCodePoints(0,64))+"…":s;
    }
    private static String one(Map<String,Object> r,String k,String unit){
        String v=text(r.get(k)); return v.isEmpty()?"":" · "+v+unit;
    }
    static String describe(String t,Map<String,Object> r){
        if("weights".equals(t))return text(r.get("date"))+one(r,"kg"," kg");
        if("customFoods".equals(t))return text(r.get("n"))+one(r,"g"," 克")+one(r,"k"," kcal");
        return text(r.get("date"))+" · "+text(r.get("name"))+one(r,"minutes"," 分钟")+one(r,"kcal"," kcal");
    }
}
