package tw.chatguard.core;

import java.nio.ByteBuffer;
import java.time.*;
import java.util.*;
import java.util.concurrent.Flow;
import static tw.chatguard.core.Policy.*;

public final class CoreTest {
    private static int count;
    private static void check(boolean ok,String message){if(!ok)throw new AssertionError(message);count++;}
    private static long at(String value){return OffsetDateTime.parse(value).toInstant().toEpochMilli();}
    public static void main(String[] args)throws Exception{
        long monday=at("2026-12-07T00:00:00+08:00"),sunday=monday-60000;
        check(weekStart(monday)==monday,"Monday boundary");
        check(weekStart(monday-1)==monday-Duration.ofDays(7).toMillis(),"Sunday boundary");
        check(day(monday).equals("2026-12-07"),"Taipei date");
        TreeMap<Integer,Integer> thresholds=new TreeMap<>(Map.of(3,5,5,30,8,120,12,1440,16,10080));
        State old=Policy.replay(List.of(new Violation(sunday,3,true)),thresholds,sunday+1000);
        check(old.points()==3&&old.muteUntil()==sunday+300000,"mute triggered");
        State next=Policy.replay(List.of(new Violation(sunday,3,true)),thresholds,monday);
        check(next.points()==0&&next.muteUntil()==sunday+300000,"reset points but not active mute");
        check(Policy.replay(List.of(new Violation(sunday,3,true)),thresholds,sunday+300001).muteUntil()==0,"mute expiry");
        check(Policy.replay(List.of(new Violation(monday,20,false)),thresholds,monday).muteUntil()==0,"protect never auto-mutes");
        List<Violation> violations=List.of(new Violation(monday,2,true),new Violation(monday+1000,1,true),new Violation(monday+2000,2,true));
        State state=Policy.replay(violations,thresholds,monday+3000);
        check(state.points()==5&&state.muteUntil()==monday+2000+1800000,"5 points 30m non-stacking");
        State revoked=Policy.replay(violations.subList(1,3),thresholds,monday+3000);
        check(revoked.points()==3&&revoked.muteUntil()==monday+2000+300000,"revoke recalculates mute");
        check(Policy.replay(List.of(),thresholds,monday+3000).muteUntil()==0,"all revoked");
        Decision block=new Decision(Verdict.BLOCK,Category.POLITICS),other=new Decision(Verdict.BLOCK,Category.INSULT),allow=Decision.of(Verdict.ALLOW),review=Decision.of(Verdict.REVIEW),error=Decision.of(Verdict.UNAVAILABLE);
        check(Policy.decide(Mode.ENFORCE,allow,null).broadcast(),"allow");
        check(Policy.decide(Mode.ENFORCE,block,block).points()&&Policy.decide(Mode.ENFORCE,block,block).mute(),"two agreeing blocks");
        check(!Policy.decide(Mode.ENFORCE,block,allow).broadcast()&&!Policy.decide(Mode.ENFORCE,block,allow).points(),"disagreement hold");
        check(!Policy.decide(Mode.ENFORCE,block,other).points(),"category mismatch no points");
        check(!Policy.decide(Mode.ENFORCE,review,block).points(),"one block insufficient");
        check(!Policy.decide(Mode.ENFORCE,error,null).broadcast()&&!Policy.decide(Mode.ENFORCE,error,null).points(),"API failure fail closed no penalty");
        check(Policy.decide(Mode.OBSERVE,block,block).broadcast()&&!Policy.decide(Mode.OBSERVE,block,block).points(),"observe no punishment");
        check(!Policy.decide(Mode.PROTECT,block,block).broadcast()&&Policy.decide(Mode.PROTECT,block,block).points()&&!Policy.decide(Mode.PROTECT,block,block).mute(),"protect points only");
        check(StrictDecision.parse(" { \"decision\" : \"ALLOW\" } ").equals(allow),"valid allow");
        check(StrictDecision.parse("{\"decision\":\"BLOCK\",\"category\":\"POLITICS\"}").equals(block),"valid block");
        check(StrictDecision.parse("{\"category\":\"INSULT\",\"decision\":\"BLOCK\"}").equals(other),"key order");
        for(String bad:List.of("```json\n{\"decision\":\"ALLOW\"}\n```","{\"decision\":\"ALLOW\",\"decision\":\"BLOCK\"}","{\"decision\":\"ALLOW\",\"category\":\"SEXUAL\"}","{\"decision\":\"BLOCK\"}","{\"decision\":\"BLOCK\",\"category\":\"UNKNOWN\"}","{decision:ALLOW}","{\"decision\":\"ALLOW\"} extra","{\"decision\":\"ALLOW\",}","{\"decision\":\"UNAVAILABLE\"}","[{}]"))check(StrictDecision.parse(bad).equals(error),"reject invalid response: "+bad);
        WindowLimiter<String> limiter=new WindowLimiter<>(2);
        check(limiter.hit("a",0,100,2)==WindowLimiter.Result.ALLOW,"first request");
        check(limiter.hit("a",10,100,2)==WindowLimiter.Result.ALLOW,"second request");
        check(limiter.hit("a",20,100,2)==WindowLimiter.Result.LIMIT,"rate limit");
        check(limiter.hit("b",21,100,2)==WindowLimiter.Result.ALLOW,"other key");
        check(limiter.hit("c",22,100,2)==WindowLimiter.Result.CAPACITY,"bounded map");
        check(limiter.hit("a",100,100,2)==WindowLimiter.Result.ALLOW,"window expires");
        FailureGate gate=new FailureGate(2,100);var a=gate.enter(0);var b=gate.enter(1);var late=gate.enter(2);
        gate.complete(a,false,3);gate.complete(b,false,4);check(gate.enter(5)==null,"breaker open");
        gate.complete(late,true,6);check(gate.enter(7)==null,"late success ignored");
        var probe=gate.enter(104);check(probe!=null&&probe.probe(),"half-open probe");check(gate.enter(105)==null,"one probe");
        gate.abandon(probe);var again=gate.enter(106);check(again!=null&&again.probe(),"local budget does not poison breaker");
        gate.complete(again,true,107);check(gate.enter(108)!=null&&!gate.enter(109).probe(),"recovered");
        class Subscription implements Flow.Subscription{boolean cancelled;public void request(long n){}public void cancel(){cancelled=true;}}
        LimitedBody body=new LimitedBody(4);Subscription sub=new Subscription();body.onSubscribe(sub);body.onNext(List.of(ByteBuffer.wrap(new byte[]{1,2}),ByteBuffer.wrap(new byte[]{3,4})));body.onComplete();check(Arrays.equals(body.getBody().toCompletableFuture().get(),new byte[]{1,2,3,4}),"bounded body exact limit");
        LimitedBody oversized=new LimitedBody(4);Subscription sub2=new Subscription();oversized.onSubscribe(sub2);oversized.onNext(List.of(ByteBuffer.wrap(new byte[5])));check(sub2.cancelled&&oversized.getBody().toCompletableFuture().isCompletedExceptionally(),"body overflow rejected");
        System.out.println("PASS: "+count+" core assertions (no Paper or external API required)");
    }
}
