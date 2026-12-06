package tw.chatguard.core;

import java.util.HashMap;
import java.util.Map;

/** Bounded fixed windows. No eviction of live entries to bypass a limit. */
public final class WindowLimiter<K> {
    public enum Result { ALLOW, LIMIT, CAPACITY }
    private record Window(long start, int count) {}
    private final Map<K,Window> windows = new HashMap<>();
    private final int capacity;
    private long lastSweep = Long.MIN_VALUE;
    public WindowLimiter(int capacity) { if (capacity < 1) throw new IllegalArgumentException(); this.capacity=capacity; }
    public synchronized Result hit(K key, long now, long interval, int max) {
        if (interval<=0 || max<=0) throw new IllegalArgumentException();
        if (lastSweep == Long.MIN_VALUE || now-lastSweep>=interval || now<lastSweep) {
            windows.entrySet().removeIf(e -> now < e.getValue().start || now-e.getValue().start>=interval);
            lastSweep=now;
        }
        Window w=windows.get(key);
        if (w==null || now<w.start || now-w.start>=interval) {
            if (w==null && windows.size()>=capacity) return Result.CAPACITY;
            windows.put(key,new Window(now,1)); return Result.ALLOW;
        }
        if (w.count>=max) return Result.LIMIT;
        windows.put(key,new Window(w.start,w.count+1)); return Result.ALLOW;
    }
}
