package tw.chatguard.core;

import java.time.*;
import java.time.temporal.TemporalAdjusters;
import java.util.*;

public final class Policy {
    public static final ZoneId ZONE = ZoneId.of("Asia/Taipei");
    public enum Mode { OBSERVE, PROTECT, ENFORCE }
    public enum Category { POLITICS, SEXUAL, INSULT, PROVOCATION, FLAMEBAIT, DISCRIMINATION, THREAT, DOXXING, SPAM }
    public enum Verdict { ALLOW, BLOCK, REVIEW, UNAVAILABLE }
    public record Decision(Verdict verdict, Category category) {
        public Decision {
            Objects.requireNonNull(verdict);
            if ((verdict == Verdict.BLOCK) != (category != null)) throw new IllegalArgumentException("invalid decision");
        }
        public static Decision of(Verdict v) { return new Decision(v, null); }
    }
    public record Outcome(boolean broadcast, boolean points, boolean mute, String status, Category category) {}
    public record Violation(long at, int points, boolean enforce) {
        public Violation { if (points <= 0) throw new IllegalArgumentException("points"); }
    }
    public record State(int points, long muteUntil) {}
    private Policy() {}
    public static long weekStart(long epochMillis) {
        return Instant.ofEpochMilli(epochMillis).atZone(ZONE).toLocalDate()
            .with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).atStartOfDay(ZONE).toInstant().toEpochMilli();
    }
    public static String day(long epochMillis) { return Instant.ofEpochMilli(epochMillis).atZone(ZONE).toLocalDate().toString(); }
    public static Outcome decide(Mode mode, Decision first, Decision second) {
        if (first.verdict == Verdict.ALLOW) return new Outcome(true,false,false,"ALLOW",null);
        boolean confirmed = second != null && second.verdict == Verdict.BLOCK &&
            first.verdict == Verdict.BLOCK && first.category == second.category;
        if (confirmed) return new Outcome(mode == Mode.OBSERVE, mode != Mode.OBSERVE, mode == Mode.ENFORCE,
            mode == Mode.OBSERVE ? "OBSERVED_BLOCK" : "BLOCK", second.category);
        String status = first.verdict == Verdict.UNAVAILABLE || second == null || second.verdict == Verdict.UNAVAILABLE
            ? "UNAVAILABLE" : "DISPUTED";
        return new Outcome(mode == Mode.OBSERVE,false,false,status,null);
    }
    public static State replay(List<Violation> rows, NavigableMap<Integer,Integer> thresholds, long now) {
        List<Violation> sorted = new ArrayList<>(rows); sorted.sort(Comparator.comparingLong(Violation::at));
        long week = Long.MIN_VALUE, muteUntil = 0; int running = 0, current = 0;
        for (Violation row : sorted) {
            if (row.at > now) continue;
            long rowWeek = weekStart(row.at);
            if (rowWeek != week) { week = rowWeek; running = 0; }
            running = Math.addExact(running,row.points);
            if (rowWeek == weekStart(now)) current = running;
            var threshold = thresholds.floorEntry(running);
            if (row.enforce && threshold != null) {
                long expiry = row.at + Duration.ofMinutes(threshold.getValue()).toMillis();
                if (expiry > now) muteUntil = Math.max(muteUntil,expiry);
            }
        }
        return new State(current,muteUntil);
    }
}
