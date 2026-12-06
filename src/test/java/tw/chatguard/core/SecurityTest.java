package tw.chatguard.core;

import java.nio.file.*;
import java.util.*;

public final class SecurityTest {
    private static int n;
    private static void check(boolean b,String reason){if(!b)throw new AssertionError(reason);n++;}
    public static void main(String[] args)throws Exception{
        var s=new SafetyEvidence<String>(2,30000,5000,3,3);
        check(s.hit("A","COMMAND",10000,true)==SafetyEvidence.Result.FIRST,"warning first");
        check(s.hit("A","BLOCK",12000,true)==SafetyEvidence.Result.TRACKING,"grace");
        check(s.hit("A","COMMAND",15000,true)==SafetyEvidence.Result.TRACKING,"one signal");
        check(s.hit("A","COMMAND",16000,true)==SafetyEvidence.Result.TRACKING,"two seconds");
        check(s.hit("A","COMMAND",17000,true)==SafetyEvidence.Result.TRACKING,"one type not sufficient");
        check(s.hit("A","BLOCK",18000,false)==SafetyEvidence.Result.TRACKING,"opt in required");
        check(s.hit("A","BLOCK",19000,true)==SafetyEvidence.Result.READY,"corroborated sustained evidence");
        check(s.hit("A","BLOCK",20000,true)==SafetyEvidence.Result.TRACKING,"one escalation");
        check(s.hit("B","BLOCK",20000,true)==SafetyEvidence.Result.FIRST,"second tracked actor");
        check(s.hit("C","BLOCK",20000,true)==SafetyEvidence.Result.CAPACITY,"bounded state no false evidence");
        check(s.hit("C","BLOCK",50000,true)==SafetyEvidence.Result.FIRST,"expired state freed");
        var scope=new RecoveryScope(List.of("world:-10,-10,10,10"),List.of("world:-1,-1,1,1"));
        check(scope.allows("world",5,5)&&!scope.allows("world",0,0)&&!scope.allows("other",5,5),"explicit scope and deny priority");
        check(!new RecoveryScope(List.of(),List.of()).allows("world",5,5),"empty allowlist denies");
        Path root=Files.createTempDirectory("cg-security");
        try{
            Class.forName("org.sqlite.JDBC");
            String player=UUID.randomUUID().toString(),event=UUID.randomUUID().toString();
            try(Store a=new Store(root.resolve("a.db"));Store b=new Store(root.resolve("a.db"))){
                check(a.verifiedBan(player,"test-detector",event,"","verified fixture",10000),"persistent verified ban");
                check(b.banned(player),"ban visible across connections");
                check(!b.verifiedBan(player,"test-detector",event,"","same fixture",10001),"duplicate event");
                b.unban(player,"admin","fixture",10002);
                check(!a.verifiedBan(player,"test-detector",event,"","replay",10003)&&!a.banned(player),"replay after unban not applied");
                try{b.verifiedBan(UUID.randomUUID().toString(),"test-detector",event,"","collision",10004);throw new AssertionError("collision");}catch(IllegalArgumentException expected){n++;}
            }
            Path q=Files.createDirectory(root.resolve("queue")).toRealPath();
            RecoveryQueue queue=new RecoveryQueue(q.toString());
            queue.heartbeat();check(Long.parseLong(Files.readString(q.resolve("heartbeat")).trim())>0,"atomic heartbeat");
            UUID world=UUID.randomUUID();
            var job=queue.enqueue("world",world,-1,2,"CONFIRMED","fixture evidence");
            check(queue.pending().equals(List.of(job)),"durable queue");
            check(queue.enqueue("world",world,-1,2,"CONFIRMED","repeat").equals(job),"deduplication");
            try{queue.enqueue("../bad",world,0,0,"CONFIRMED","fixture");throw new AssertionError("unsafe world");}catch(IllegalArgumentException expected){n++;}
            check(Files.readString(q.resolve(job.id()+".job")).contains("mode=repair\nparent=\n"),"offline queue schema");
        }finally{try(var walk=Files.walk(root)){for(Path p:walk.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(p);}}
        System.out.println("PASS: "+n+" security and recovery queue assertions");
    }
}
