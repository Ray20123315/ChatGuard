package tw.chatguard.core;

public enum SecurityViolation {
    ILLEGAL_ITEM_CREATION, LAG_MACHINE_CREATION;
    public static final long DAY_MS=86_400_000L;
    public static long extend(long now,long previous){
        if(now<0||previous<0)throw new IllegalArgumentException("negative timestamp");
        return Math.addExact(Math.max(now,previous),DAY_MS);
    }
}
