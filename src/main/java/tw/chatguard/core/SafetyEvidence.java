package tw.chatguard.core;

import java.util.*;

/** Bounded, independent-event evidence. No automatic attribution based on TPS or proximity. */
public final class SafetyEvidence<K> {
    public enum Result { FIRST, TRACKING, READY, CAPACITY }
    private static final class Entry {
        long first,last,bucket=Long.MIN_VALUE;
        int buckets,count;
        final Set<String> types=new HashSet<>();
        boolean emitted;
        Entry(long now){first=last=now;}
    }
    private final int capacity,minBuckets,minCount;
    private final long window,grace;
    private final Map<K,Entry> map=new HashMap<>();
    private long sweep=Long.MIN_VALUE;
    public SafetyEvidence(int capacity,long window,long grace,int minBuckets,int minCount){
        if(capacity<1||window<=grace||grace<0||minBuckets<2||minCount<2)throw new IllegalArgumentException();
        this.capacity=capacity;this.window=window;this.grace=grace;this.minBuckets=minBuckets;this.minCount=minCount;
    }
    public synchronized Result hit(K key,String type,long now,boolean eligible){
        if(type==null||!type.matches("[A-Z_]{1,40}"))throw new IllegalArgumentException("invalid evidence type");
        if(sweep==Long.MIN_VALUE||now<sweep||now-sweep>=1000){
            map.entrySet().removeIf(e->now<e.getValue().first||now-e.getValue().first>=window);
            sweep=now;
        }
        Entry e=map.get(key);
        if(e==null||now<e.first||now-e.first>=window){
            if(e==null&&map.size()>=capacity)return Result.CAPACITY;
            e=new Entry(now);map.put(key,e);
            if(grace>0)return Result.FIRST;
        }
        e.last=now;
        if(now-e.first<grace)return Result.TRACKING;
        if(e.types.size()<8)e.types.add(type);
        if(e.count<Integer.MAX_VALUE)e.count++;
        long bucket=now/1000;
        if(bucket!=e.bucket){e.bucket=bucket;e.buckets++;}
        if(eligible&&!e.emitted&&e.types.size()>=2&&e.buckets>=minBuckets&&e.count>=minCount){
            e.emitted=true;return Result.READY;
        }
        return Result.TRACKING;
    }
    public synchronized void clear(K key){map.remove(key);}
}
