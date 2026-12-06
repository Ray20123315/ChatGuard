package tw.chatguard.core;

import java.nio.file.*;
import java.time.*;
import java.util.*;
import static tw.chatguard.core.Policy.*;

/** Executed by Gradle with the real SQLite JDBC runtime. */
public final class StoreTest {
    private static int count;
    private static void check(boolean v,String msg){if(!v)throw new AssertionError(msg);count++;}
    private static Store.Message msg(String sender,String status,Set<String> viewers,long now){return new Store.Message(UUID.randomUUID().toString(),sender,"Test","sample",status,null,now,viewers,"model-a","model-b","prompt-id");}
    public static void main(String[] args)throws Exception{
        Class.forName("org.sqlite.JDBC");Path tmp=Files.createTempDirectory("chatguard-test-");Path db=tmp.resolve("test.db");String a=UUID.randomUUID().toString(),b=UUID.randomUUID().toString(),outsider=UUID.randomUUID().toString();long now=OffsetDateTime.parse("2026-12-07T12:00:00+08:00").toInstant().toEpochMilli();long v;
        TreeMap<Integer,Integer> thresholds=new TreeMap<>(Map.of(3,5,5,30));EnumMap<Category,Integer> points=new EnumMap<>(Category.class);for(Category c:Category.values())points.put(c,3);
        try(Store s=new Store(db)){
            check(!s.consented(a,"v1"),"initial consent");s.accept(a,"v1",now);check(s.consented(a,"v1")&&!s.consented(a,"v2"),"versioned consent");
            v=s.block(msg(a,"BLOCK",Set.of(),now),Category.INSULT,3,true,now);check(s.state(a,thresholds,now+1).points()==3,"persist violation");
            check(s.state(a,thresholds,now+1).muteUntil()==now+300000,"persist mute");long appeal=s.appeal(a,v,now+1);check(s.appeal(a,v,now+2)==appeal,"appeal idempotent");
            try{s.appeal(b,v,now+1);throw new AssertionError("other user's appeal accepted");}catch(IllegalArgumentException expected){count++;}
            s.resolve(appeal,false,"admin","false positive",points,Mode.ENFORCE,now+3);check(s.state(a,thresholds,now+4).points()==0&&s.state(a,thresholds,now+4).muteUntil()==0,"revoke replays");
            Store.Message m=msg(a,"ALLOW",Set.of(b),now+5);s.record(m);check(s.visible(b,45).size()==1&&s.visible(outsider,45).isEmpty(),"viewer-restricted reports");
            try{s.report(outsider,m.id(),Category.INSULT,now+6);throw new AssertionError("private message report leak");}catch(IllegalArgumentException expected){count++;}
            long report=s.report(b,m.id(),Category.INSULT,now+6);check(s.report(b,m.id(),Category.INSULT,now+7)==report,"report idempotent");s.resolve(report,true,"admin","manual evidence",points,Mode.ENFORCE,now+8);check(s.state(a,thresholds,now+9).points()==3,"confirmed report adds once");
            long hold=s.hold(msg(b,"UNAVAILABLE",Set.of(),now+9),now+9);long hAppeal=s.appeal(b,hold,now+10);s.resolve(hAppeal,false,"admin","API failure",points,Mode.ENFORCE,now+11);check(s.get(hold).state().equals("REVOKED")&&s.state(b,thresholds,now+12).points()==0,"hold appeal no penalty");
            check(s.reserveRequest(Policy.day(now),2)&&s.reserveRequest(Policy.day(now),2)&&!s.reserveRequest(Policy.day(now),2),"persistent quota");
            long incident=s.incident("COMMAND_RATE",a,"w:1,1","admin evidence required",now);check(s.confirmAttack(incident,"admin","confirmed attack",now).equals(a)&&s.banned(a)&&s.bannedPlayers().equals(Set.of(UUID.fromString(a))),"UUID denylist");
        }
        try(Store s=new Store(db)){check(s.consented(a,"v1")&&s.banned(a)&&!s.reserveRequest(Policy.day(now),2),"restart persists state");check(s.unban(a,"admin","appeal accepted",now+20)&&!s.banned(a)&&s.bannedPlayers().isEmpty(),"reversible security ban");}
        try(var paths=Files.walk(tmp)){for(Path p:paths.sorted(Comparator.reverseOrder()).toList())Files.delete(p);}
        System.out.println("PASS: "+count+" SQLite JDBC assertions");
    }
}
