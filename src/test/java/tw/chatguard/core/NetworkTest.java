package tw.chatguard.core;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import static tw.chatguard.core.Policy.*;

public final class NetworkTest {
    private static int n;
    static void check(boolean b,String m){if(!b)throw new AssertionError(m);n++;}
    public static void main(String[] args)throws Exception{
        Class.forName("org.sqlite.JDBC");
        Path dir=Files.createTempDirectory("cg-network"),db=dir.resolve("shared.db");
        long now=System.currentTimeMillis();
        String player=UUID.randomUUID().toString(),admin=UUID.randomUUID().toString();
        var thresholds=new TreeMap<>(Map.of(3,5));
        try(Store a=new Store(db);Store b=new Store(db)){
            a.accept(player,"1",now);check(b.consented(player,"1"),"shared consent");
            String hash="policy-one";check(a.registerNode("lobby","A",hash,now),"node A");
            check(b.registerNode("survival","B",hash,now),"node B");
            check(!b.registerNode("lobby","B",hash,now),"duplicate node rejected");
            try{b.registerNode("bad","C","wrong",now);throw new AssertionError("policy mismatch");}catch(IllegalStateException ok){n++;}
            check(b.readyNodes(now).equals(Set.of("lobby","survival")),"ready nodes");
            check(a.heartbeatNode("lobby","A",now+1000),"heartbeat");
            check(!b.heartbeatNode("lobby","B",now+1000),"owner only heartbeat");
            check(!a.readyNodes(now+NetworkSession.NODE_TTL+1001).contains("lobby"),"stale node");
            check(a.acquireChatLease(player,"A",now),"chat lease");
            check(!b.acquireChatLease(player,"B",now),"no double chat");
            b.releaseChatLease(player,"B");check(!b.acquireChatLease(player,"B",now),"owner only release");
            a.releaseChatLease(player,"A");check(b.acquireChatLease(player,"B",now),"release");
            check(a.acquireChatLease(player,"C",now+NetworkSession.CHAT_TTL),"expiry");
            a.releaseChatLease(player,"C");
            ExecutorService pool=Executors.newFixedThreadPool(2);
            try{
                var start=new CountDownLatch(1);
                var fa=pool.submit(()->{start.await();return a.reserveRequest("test",1);});
                var fb=pool.submit(()->{start.await();return b.reserveRequest("test",1);});
                start.countDown();check(fa.get()!=fb.get(),"atomic shared daily cap");
            }finally{pool.shutdownNow();}
            Store.Message m=new Store.Message(UUID.randomUUID().toString(),player,"test","test","BLOCK","THREAT",now,Set.of(),"a","b",hash);
            long id=a.block(m,Category.THREAT,5,true,now);
            check(b.state(player,thresholds,now+1).points()==5&&b.state(player,thresholds,now+1).muteUntil()>now,"shared points/mute");
            b.resolve(id,false,admin,"test appeal",Map.of(Category.THREAT,5),Mode.ENFORCE,now+2);
            check(a.state(player,thresholds,now+3).points()==0,"shared revocation");
            long incident=a.incident("TEST",player,"","test evidence",now);
            b.confirmAttack(incident,admin,"confirmed test",now);check(a.banned(player),"shared ban");
            a.unban(player,admin,"test",now);check(!b.banned(player),"shared unban");
            a.releaseNode("lobby","A");check(!b.readyNodes(now).contains("lobby"),"node shutdown");
        }finally{try(var walk=Files.walk(dir)){for(Path p:walk.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(p);}}
        System.out.println("PASS: "+n+" cross-connection network assertions");
    }
}
