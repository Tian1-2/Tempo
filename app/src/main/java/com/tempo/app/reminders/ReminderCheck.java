package com.tempo.app.reminders;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

/**
 * Decides, from the database as it is now, whether a reminder may be shown (P1-05, P1-08).
 *
 * <p>An alarm carries the slot it was armed for, that slot's start time and the reminder time
 * computed when it was armed. By the time it fires the slot may have been moved, deleted,
 * completed or archived, the lead time may have changed, the plan may be stale, or the alarm may be
 * delivered twice. Only an alarm that still matches the current slot exactly, within a minute of
 * its reminder time and before the slot starts, produces a notification; anything else is dropped
 * without marking the (possibly new) slot as reminded, and the next valid reminder is armed again.</p>
 */
public final class ReminderCheck {
    private ReminderCheck() { }

    /** How far from the expected reminder time a delivery still counts (alarm batching, doze). */
    public static final long TOLERANCE_MILLIS = 60_000L;

    public enum Decision { FIRE, DISABLED, GONE, MOVED, LEAD_CHANGED, STALE_PLAN, EARLY, LATE, DUPLICATE,
        /** Valid, but notifications are off (permission, app switch or channel): not shown, not marked as sent. */
        BLOCKED }

    /**
     * How long a sent reminder is remembered (P2-R08): as long as a delivery of it may still fire,
     * i.e. until {@link #TOLERANCE_MILLIS} after the slot's start, so a repeated or late duplicate
     * inside that window is recognised.
     */
    public static boolean remembered(long start, long now) { return start + TOLERANCE_MILLIS >= now; }

    /** A planned slot of a task that is still open, as stored now. */
    public static final class Slot {
        public final long id, start, end, deadline;
        public final int taskId, minutes;
        public final String title;
        public final boolean manual;
        Slot(long id, int taskId, String title, long start, long end, int minutes, boolean manual, long deadline) {
            this.id = id; this.taskId = taskId; this.title = title; this.start = start; this.end = end;
            this.minutes = minutes; this.manual = manual; this.deadline = deadline;
        }
    }

    /** The slot if it is still PLANNED for a task that is neither archived nor completed; else null. */
    public static Slot currentSlot(SQLiteDatabase db, long slotId) {
        if (slotId <= 0) return null;
        try (Cursor c = db.rawQuery("SELECT s.schedule_id, t.task_id, t.title, s.start_time, s.end_time, "
                + "t.predicted_duration, t.estimated_duration, COALESCE(s.is_manually_edited, 0), COALESCE(t.deadline, 0) "
                + "FROM schedule_items s JOIN tasks t ON t.task_id = s.task_id "
                + "WHERE s.schedule_id = ? AND s.status = 'PLANNED' AND t.archived = 0 "
                + "AND t.status IN ('PENDING','IN_PROGRESS')", new String[]{String.valueOf(slotId)})) {
            if (!c.moveToFirst()) return null;
            int minutes = c.getInt(5) > 0 ? c.getInt(5) : c.getInt(6);
            return new Slot(c.getLong(0), c.getInt(1), c.getString(2), c.getLong(3), c.getLong(4), minutes, c.getInt(7) == 1, c.getLong(8));
        }
    }

    /**
     * Whether a slot the user placed still respects the hard limits as they are now (P2-R12): inside
     * the waking day of the current routine, clear of weekly commitments and before the task's
     * deadline. A stale plan may still remind of such a slot, never of one that broke a limit.
     */
    public static boolean fitsHardLimits(com.tempo.app.model.UserProfile profile, Slot slot) {
        if (slot.deadline > 0 && slot.end > slot.deadline) return false;
        if (profile == null) return true;
        java.util.Calendar day = java.util.Calendar.getInstance();
        day.setTimeInMillis(slot.start);
        long wake = at(day, profile.getWakeTime()), sleep = at(day, profile.getSleepTime());
        if (wake >= 0 && sleep > wake && (slot.start < wake || slot.end > sleep)) return false;
        for (com.tempo.app.scheduler.ScheduleGenerator.Interval block :
                com.tempo.app.scheduler.FixedBlocks.intervals(profile.getFixedBlocks(), slot.start)) {
            if (slot.start < block.end && block.start < slot.end) return false;
        }
        return true;
    }

    private static long at(java.util.Calendar day, String hhmm) {
        if (hhmm == null || !hhmm.matches("(?:[01]\\d|2[0-3]):[0-5]\\d")) return -1;
        java.util.Calendar c = (java.util.Calendar) day.clone();
        c.set(java.util.Calendar.HOUR_OF_DAY, Integer.parseInt(hhmm.substring(0, 2)));
        c.set(java.util.Calendar.MINUTE, Integer.parseInt(hhmm.substring(3, 5)));
        c.set(java.util.Calendar.SECOND, 0); c.set(java.util.Calendar.MILLISECOND, 0);
        return c.getTimeInMillis();
    }

    public static String key(long slotId, long start) { return slotId + ":" + start; }

    /** The next reminder to arm, or null. */
    public static final class Next {
        public final long id, start;
        Next(long id, long start) { this.id = id; this.start = start; }
    }

    /**
     * Picks the next slot to remind (P2-R10, P2-R12): earliest first, skipping slots already
     * reminded or blocked, automatic slots of a stale plan, manual slots of a stale plan that broke a
     * hard limit, and a slot that only continues the same task right after its previous part, but
     * only when that previous part really reached the user (reminded, completed, or its timer runs).
     */
    public static Next next(SQLiteDatabase db, long now, java.util.Set<String> notified, java.util.Set<String> blocked,
                            boolean planDirty, int runningTaskId, com.tempo.app.model.UserProfile profile) {
        java.util.List<long[]> candidates = new java.util.ArrayList<>();
        try (Cursor c = db.rawQuery(candidatesSql(planDirty), new String[]{String.valueOf(now)})) {
            while (c.moveToNext()) candidates.add(new long[]{c.getLong(0), c.getLong(1), c.getLong(2)});
        }
        for (long[] row : candidates) {
            long id = row[0], start = row[1]; int taskId = (int) row[2];
            if (notified.contains(key(id, start)) || blocked.contains(key(id, start))) continue;
            if (planDirty) {
                Slot slot = currentSlot(db, id);
                if (slot == null || !fitsHardLimits(profile, slot)) continue;
            }
            if (continuesPrevious(db, id, taskId, start, notified, runningTaskId)) continue;
            return new Next(id, start);
        }
        return null;
    }

    /** The task's previous part ends at most 15 min before {@code start} and reached the user. */
    static boolean continuesPrevious(SQLiteDatabase db, long id, int taskId, long start, java.util.Set<String> notified, int runningTaskId) {
        try (Cursor c = db.rawQuery("SELECT schedule_id, start_time, status FROM schedule_items WHERE task_id = ? "
                + "AND schedule_id <> ? AND status IN ('PLANNED','COMPLETED') AND end_time <= ? AND end_time >= ?",
                new String[]{String.valueOf(taskId), String.valueOf(id), String.valueOf(start), String.valueOf(start - 900_000L)})) {
            while (c.moveToNext()) {
                if ("COMPLETED".equals(c.getString(2)) || runningTaskId == taskId || notified.contains(key(c.getLong(0), c.getLong(1)))) return true;
            }
        }
        return false;
    }

    /**
     * @param expectedStart the slot's start when the alarm was armed (-1 for an alarm from an older
     *                      version, which carries no version and is treated as stale)
     * @param expectedAt    the reminder time computed when the alarm was armed
     * @param armedLead     lead minutes used when the alarm was armed
     * @param leadNow       lead minutes configured now
     * @param planDirty     the saved plan predates a change (ScheduleState); only manual slots,
     *                      which the user placed themselves, are reminded from a stale plan
     */
    public static Decision decide(boolean enabled, Slot slot, long expectedStart, long expectedAt, int armedLead,
                                  int leadNow, boolean planDirty, boolean alreadyReminded, long now) {
        return decide(enabled, slot, expectedStart, expectedAt, armedLead, leadNow, planDirty, true, alreadyReminded, now);
    }

    /** @param stillFits for a stale plan: the manual slot still respects the hard limits (P2-R12) */
    public static Decision decide(boolean enabled, Slot slot, long expectedStart, long expectedAt, int armedLead,
                                  int leadNow, boolean planDirty, boolean stillFits, boolean alreadyReminded, long now) {
        if (!enabled) return Decision.DISABLED;
        if (slot == null) return Decision.GONE;
        if (expectedStart < 0 || slot.start != expectedStart) return Decision.MOVED;
        if (armedLead != leadNow) return Decision.LEAD_CHANGED;
        if (planDirty && (!slot.manual || !stillFits)) return Decision.STALE_PLAN;
        if (alreadyReminded) return Decision.DUPLICATE;
        if (now < expectedAt - TOLERANCE_MILLIS) return Decision.EARLY;
        if (now > slot.start + TOLERANCE_MILLIS) return Decision.LATE;
        return Decision.FIRE;
    }

    /**
     * Candidate slots for the next reminder, earliest first. Bind the current time. From a stale
     * plan only manual slots qualify.
     */
    public static String candidatesSql(boolean planDirty) {
        // Whether a slot merely continues the previous part is decided in next(), from what really
        // reached the user (P2-R10).
        return "SELECT s.schedule_id, s.start_time, s.task_id FROM schedule_items s JOIN tasks t ON t.task_id = s.task_id "
                + "WHERE s.status = 'PLANNED' AND t.archived = 0 AND t.status IN ('PENDING','IN_PROGRESS') AND s.start_time > ? "
                + (planDirty ? "AND COALESCE(s.is_manually_edited, 0) = 1 " : "")
                + "ORDER BY s.start_time LIMIT 50";
    }
}
