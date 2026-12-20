package cn.lean.journal;

import java.io.IOException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.regex.Pattern;

/** Native UI only. No URL, bearer, or credential is returned by this adapter. */
final class AndroidR1AccountSecurity {
    private static final Pattern SID=Pattern.compile("[A-Za-z0-9_-]{8,128}");
    enum Problem { MALFORMED_READ, OUTCOME_UNKNOWN }
    static final class Protocol extends IOException {
        final Problem problem;
        Protocol(Problem p){super(p.name());problem=p;}
    }
    static final class Device {
        final String id,name; final Instant created,lastSeen; final boolean current;
        Device(String i,String n,Instant c,Instant s,boolean t){id=i;name=n;created=c;lastSeen=s;current=t;}
    }
    private final AndroidR1Transport transport;
    AndroidR1AccountSecurity(AndroidR1Transport t){transport=Objects.requireNonNull(t);}
    List<Device> sessions(AndroidR1Transport.Verified scope)throws IOException{
        Object raw=transport.securitySessions(scope).get("sessions");
        if(!(raw instanceof List)||((List<?>)raw).size()>64)throw new Protocol(Problem.MALFORMED_READ);
        List<Device> devices=new ArrayList<>();
        Set<String> unique=new HashSet<>();
        int currents=0;
        for(Object x:(List<?>)raw){
            if(!(x instanceof Map))throw new Protocol(Problem.MALFORMED_READ);
            Map<?,?> m=(Map<?,?>)x;
            Object id=m.get("session_id"),name=m.get("device_name"),current=m.get("current");
            if(!(id instanceof String)||!SID.matcher((String)id).matches()||!unique.add((String)id)||
               !(name instanceof String)||((String)name).length()>64||!(current instanceof Boolean)||
               !current.equals(m.get("is_current")))throw new Protocol(Problem.MALFORMED_READ);
            if(Boolean.TRUE.equals(current))currents++;
            devices.add(new Device((String)id,(String)name,utc(m.get("created_at")),m.get("last_seen_at")==null?
                null:utc(m.get("last_seen_at")),(Boolean)current));
        }
        if(currents!=1)throw new Protocol(Problem.MALFORMED_READ);
        return Collections.unmodifiableList(devices);
    }
    private static Instant utc(Object raw)throws Protocol{
        try{return OffsetDateTime.parse((String)raw).toInstant();}
        catch(RuntimeException malformed){throw new Protocol(Problem.MALFORMED_READ);}
    }
    void revoke(AndroidR1Transport.Verified scope,Device d)throws IOException{
        if(d==null||d.current)throw new IllegalArgumentException("Use logout for the current device");
        ok(transport.securityRevoke(scope,d.id));
    }
    int change(AndroidR1Transport.Verified scope,char[] old,char[] next)throws IOException{
        Map<String,Object> r=transport.securityChange(scope,old,next);ok(r);
        Object count=r.get("sessions_revoked");int n=count instanceof Number?((Number)count).intValue():-1;
        if(!Boolean.FALSE.equals(r.get("reauth_required"))||n<0||n>63||
           ((Number)count).doubleValue()!=n)throw new Protocol(Problem.OUTCOME_UNKNOWN);
        return n;
    }
    void requestRecovery(String username)throws IOException{ok(transport.securityRecoveryRequest(username));}
    void reset(char[] recoveryCode,char[] newPassword)throws IOException{ok(transport.securityRecoveryReset(recoveryCode,newPassword));}
    private static void ok(Map<String,Object> r)throws Protocol{
        if(!Boolean.TRUE.equals(r.get("ok")))throw new Protocol(Problem.OUTCOME_UNKNOWN);
    }
}
