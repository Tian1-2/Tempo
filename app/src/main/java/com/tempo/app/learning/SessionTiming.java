package com.tempo.app.learning;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Wall-clock intervals for active timer segments only; pause gaps are never counted. */
public final class SessionTiming {
    public static final class Segment {
        public final long start, end;
        public Segment(long start, long end) { this.start = start; this.end = end; }
    }
    private SessionTiming() { }
    public static boolean clocksAgree(long wallStart, long elapsedStart, long wallEnd, long elapsedEnd) {
        return wallStart > 0 && elapsedStart >= 0 && elapsedEnd >= elapsedStart && wallEnd >= wallStart
                && Math.abs((wallEnd - wallStart) - (elapsedEnd - elapsedStart)) <= 2000;
    }
    public static List<Segment> decode(String value) {
        List<Segment> result = new ArrayList<>();
        if (value == null || value.isEmpty()) return result;
        try {
            long last = 0;
            for (String part : value.split(";")) {
                String[] pair = part.split(",");
                if (pair.length != 2) return Collections.emptyList();
                long start = Long.parseLong(pair[0]), end = Long.parseLong(pair[1]);
                if (start <= 0 || end <= start || start < last) return Collections.emptyList();
                result.add(new Segment(start, end)); last = end;
            }
        } catch (NumberFormatException error) { return Collections.emptyList(); }
        return result;
    }
    /**
     * Minutes of one record that fall in [from, to) (P2-R13). A verified timer session is split by
     * its wall-clock segments; rounding is cumulative over the session, so the parts on consecutive
     * days always add up to exactly the recorded minutes. Records without verified timing (manual,
     * adjusted, legacy) have no known time of day and stay whole on the day they were saved.
     */
    public static int minutesBetween(int minutes, long completedAt, long[] segments, long from, long to) {
        if (minutes <= 0 || from >= to) return 0;
        if (segments == null || segments.length < 2) return completedAt >= from && completedAt < to ? minutes : 0;
        long total = 0;
        for (int i = 0; i + 1 < segments.length; i += 2) total += Math.max(0, segments[i + 1] - segments[i]);
        if (total <= 0) return completedAt >= from && completedAt < to ? minutes : 0;
        return cumulative(minutes, segments, total, to) - cumulative(minutes, segments, total, from);
    }

    /** Recorded minutes attributed to the time before {@code t}. */
    private static int cumulative(int minutes, long[] segments, long total, long t) {
        long before = 0;
        for (int i = 0; i + 1 < segments.length; i += 2) {
            long start = segments[i], end = segments[i + 1];
            if (end > start) before += Math.max(0, Math.min(end, t) - start);
        }
        return (int) Math.round(minutes * (double) before / total);
    }

    public static long totalMillis(List<Segment> segments) {
        long result = 0;
        for (Segment s : segments) result = Math.addExact(result, s.end - s.start);
        return result;
    }
    public static boolean matchesRecordedMinutes(List<Segment> segments, Integer minutes, long now) {
        if (segments.isEmpty() || minutes == null || minutes <= 0) return false;
        for (Segment s : segments) if (s.end > now) return false;
        return (totalMillis(segments) + 59_999) / 60_000 == minutes;
    }
}
