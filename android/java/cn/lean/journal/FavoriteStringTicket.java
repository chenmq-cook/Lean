package cn.lean.journal;

import java.util.*;

/** Evidence-only seam. No bridge, queue, Android control, disk or network. */
final class FavoriteStringTicket {
    static final class Scope {
        final String owner,restore;final long activity,attachment;
        Scope(String o,String r,long a,long g){
            if(o==null||o.isEmpty()||r==null||r.isEmpty())throw new IllegalArgumentException();
            owner=o;restore=r;activity=a;attachment=g;
        }
        boolean matches(Scope x){
            return x!=null&&owner.equals(x.owner)&&restore.equals(x.restore)&&activity==x.activity&&attachment==x.attachment;
        }
    }
    private static final class Selection {
        final String key;final Set<String> keys;
        Selection(String k,Set<String> aliases){key=k;keys=Collections.unmodifiableSet(new HashSet<>(aliases));}
    }
    static final class Ticket {
        final Scope scope;private final Selection target;private boolean used,localCandidate,committed;
        private Ticket(Scope s,Selection t){scope=s;target=t;}
        String naturalKey(){return target.key;}
        synchronized boolean canUse(Scope current){return !used&&scope.matches(current);}
    }
    enum State { APPLIED_CANDIDATE, ALREADY_PRESENT, REVIEW, STALE }
    static final class Proposal {
        final State state;final Map<String,Object> document;
        Proposal(State s,Map<String,Object> d){state=s;document=d;}
    }
    static boolean key(Object o){
        if(!(o instanceof String))return false;
        String s=(String)o;
        return !s.isEmpty()&&s.length()<=240&&s.equals(s.trim())&&s.codePoints().noneMatch(Character::isISOControl);
    }
    private static Selection resolve(List<? extends Map<String,?>> catalogue,int selected){
        if(catalogue==null||selected<0||selected>=catalogue.size())return null;
        Map<String,?> row=catalogue.get(selected);
        if(row==null||!key(row.get("n")))return null;
        String name=(String)row.get("n");Set<String> related=new HashSet<>();related.add(name);
        Object old=row.get("legacy");
        if(row.containsKey("legacy")){
            if(!(old instanceof List))return null;
            for(Object alias:(List<?>)old){if(!key(alias))return null;related.add((String)alias);}
        }
        for(int i=0;i<catalogue.size();i++){
            if(i==selected)continue;
            Map<String,?> other=catalogue.get(i);
            if(other==null||!key(other.get("n"))||related.contains(other.get("n")))return null;
            if(other.containsKey("legacy")){
                if(!(other.get("legacy") instanceof List))return null;
                for(Object alias:(List<?>)other.get("legacy"))if(!key(alias)||related.contains(alias))return null;
            }
        }
        return new Selection(name,related);
    }
    /** Only native UI can supply its immutable bundled catalogue plus selected row index.
     *  Opening a panel must not stage or save; consumption still requires native star click. */
    static Ticket prepareForNativeStar(Scope nativeScope,List<? extends Map<String,?>> bundled,int selected){
        Selection choice=resolve(bundled,selected);
        return nativeScope==null||choice==null?null:new Ticket(nativeScope,choice);
    }
    static Proposal consumeNativeStar(Ticket ticket,Scope current,Map<String,Object> local){
        if(ticket==null)return new Proposal(State.REVIEW,null);
        synchronized(ticket){
            if(ticket.used||!ticket.scope.matches(current))return new Proposal(State.STALE,null);
            ticket.used=true;
            Proposal next=project(local,ticket.target);
            ticket.localCandidate=next.state==State.APPLIED_CANDIDATE;
            return next;
        }
    }
    // The native transaction, not its caller's Boolean, confirms an exact persisted append.
    static boolean confirmLocalAppend(Ticket t,Scope current,Map<String,Object> before,Map<String,Object> reread){
        if(t==null)return false;
        synchronized(t){
            if(!t.used||!t.localCandidate||t.committed||!t.scope.matches(current))return false;
            Proposal next=project(before,t.target);
            if(next.state!=State.APPLIED_CANDIDATE||!next.document.equals(reread))return false;
            t.committed=true;return true;
        }
    }
    /** Placeholder for future durable trusted native ticket: proves only structure.
     *   Caller must verify /me, fresh raw GET+CAS, and actual Journal append before calling. */
    static Proposal projectVerifiedCloud(Ticket ticket,Scope current,Map<String,Object> raw){
        if(ticket==null)return new Proposal(State.REVIEW,null);
        synchronized(ticket){
            if(!ticket.committed||!ticket.scope.matches(current))return new Proposal(State.STALE,null);
            return project(raw,ticket.target);
        }
    }
    static List<String> evidence(Ticket t){return new ArrayList<>(new TreeSet<>(t.target.keys));}
    static boolean validEvidence(String key,List<?> evidence){
        if(!key(key)||evidence==null||evidence.size()>50||!evidence.contains(key))return false;
        Set<Object> uniq=new HashSet<>();
        for(Object x:evidence)if(!key(x)||!uniq.add(x))return false;
        return true;
    }
    static Proposal projectDurable(Map<String,Object> raw,String key,List<String> evidence){
        if(!validEvidence(key,evidence))return new Proposal(State.REVIEW,null);
        return project(raw,new Selection(key,new HashSet<>(evidence)));
    }
    private static Proposal project(Map<String,Object> raw,Selection target){
        if(raw==null||!(Objects.equals(raw.get("version"),3)||Objects.equals(raw.get("version"),3L))||
            !(raw.get("favorites") instanceof List)||!(raw.get("customFoods") instanceof List))return new Proposal(State.REVIEW,null);
        for(Object row:(List<?>)raw.get("customFoods")){
            if(!(row instanceof Map)||!key(((Map<?,?>)row).get("n"))||target.keys.contains(((Map<?,?>)row).get("n")))
                return new Proposal(State.REVIEW,null);
        }
        if(raw.containsKey("_leanFavoriteLinksV1")){
            Object links=raw.get("_leanFavoriteLinksV1");
            if(!(links instanceof List))return new Proposal(State.REVIEW,null);
            for(Object row:(List<?>)links){
                if(!(row instanceof Map))return new Proposal(State.REVIEW,null);
                Map<?,?> link=(Map<?,?>)row;
                if(!key(link.get("key"))||!key(link.get("id"))||target.keys.contains(link.get("key")))return new Proposal(State.REVIEW,null);
            }
        }
        Object marks=raw.get("_tombstones");
        if(marks!=null){
            if(!(marks instanceof List))return new Proposal(State.REVIEW,null);
            for(Object row:(List<?>)marks){
                if(!(row instanceof Map))return new Proposal(State.REVIEW,null);
                Map<?,?> mark=(Map<?,?>)row;
                if(!Arrays.asList("meals","weights","exercises","customFoods","customExercises","feed","favorites").contains(mark.get("entity"))
                    ||!key(mark.get("id"))||"favorites".equals(mark.get("entity"))&&target.keys.contains(mark.get("id")))
                    return new Proposal(State.REVIEW,null);
            }
        }
        List<?> old=(List<?>)raw.get("favorites");Set<Object> seen=new HashSet<>();
        for(Object value:old)if(!key(value)||!seen.add(value)||target.keys.contains(value)&&!target.key.equals(value))
            return new Proposal(State.REVIEW,null);
        if(seen.contains(target.key))return new Proposal(State.ALREADY_PRESENT,null);
        List<Object> next=new ArrayList<>(old);next.add(target.key);
        Map<String,Object> proposed=new LinkedHashMap<>(raw);
        proposed.put("favorites",next);
        return new Proposal(State.APPLIED_CANDIDATE,proposed);
    }
}
