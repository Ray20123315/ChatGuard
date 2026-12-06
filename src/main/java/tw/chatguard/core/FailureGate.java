package tw.chatguard.core;

/** One half-open probe after cooldown; late results cannot reset a newer breaker generation. */
public final class FailureGate {
    public record Ticket(long generation,boolean probe){}
    private final int threshold;private final long cooldownNanos;
    private int failures;private long reopenAt,generation;private boolean open,probing;
    public FailureGate(int threshold,long cooldownNanos){if(threshold<1||cooldownNanos<1)throw new IllegalArgumentException();this.threshold=threshold;this.cooldownNanos=cooldownNanos;}
    public synchronized Ticket enter(long now){
        if(!open)return new Ticket(generation,false);
        if(now-reopenAt<0||probing)return null;
        probing=true;return new Ticket(generation,true);
    }
    public synchronized void complete(Ticket t,boolean ok,long now){
        if(t==null||t.generation!=generation)return;
        if(t.probe){probing=false;generation++;if(ok){open=false;failures=0;}else{open=true;reopenAt=now+cooldownNanos;}return;}
        if(open)return;
        if(ok)failures=0;else if(++failures>=threshold){open=true;reopenAt=now+cooldownNanos;generation++;}
    }
    /** Local budget exhaustion is not a provider failure. Release any half-open slot. */
    public synchronized void abandon(Ticket t){if(t!=null&&t.probe&&t.generation==generation)probing=false;}
}
