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

    public enum Decision { FIRE, DISABLED, GONE, MOVED, LEAD_CHANGED, STALE_PLAN, EARLY, LATE, DUPLICATE }

    /** A planned slot of a task that is still open, as stored now. */
    public static final class Slot {
        public final long id, start, end;
        public final int taskId, minutes;
        public final String title;
        public final boolean manual;
        Slot(long id, int taskId, String title, long start, long end, int minutes, boolean manual) {
            this.id = id; this.taskId = taskId; this.title = title; this.start = start; this.end = end;
            this.minutes = minutes; this.manual = manual;
        }
    }

    /** The slot if it is still PLANNED for a task that is neither archived nor completed; else null. */
    public static Slot currentSlot(SQLiteDatabase db, long slotId) {
        if (slotId <= 0) return null;
        try (Cursor c = db.rawQuery("SELECT s.schedule_id, t.task_id, t.title, s.start_time, s.end_time, "
                + "t.predicted_duration, t.estimated_duration, COALESCE(s.is_manually_edited, 0) "
                + "FROM schedule_items s JOIN tasks t ON t.task_id = s.task_id "
                + "WHERE s.schedule_id = ? AND s.status = 'PLANNED' AND t.archived = 0 "
                + "AND t.status IN ('PENDING','IN_PROGRESS')", new String[]{String.valueOf(slotId)})) {
            if (!c.moveToFirst()) return null;
            int minutes = c.getInt(5) > 0 ? c.getInt(5) : c.getInt(6);
            return new Slot(c.getLong(0), c.getInt(1), c.getString(2), c.getLong(3), c.getLong(4), minutes, c.getInt(7) == 1);
        }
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
        if (!enabled) return Decision.DISABLED;
        if (slot == null) return Decision.GONE;
        if (expectedStart < 0 || slot.start != expectedStart) return Decision.MOVED;
        if (armedLead != leadNow) return Decision.LEAD_CHANGED;
        if (planDirty && !slot.manual) return Decision.STALE_PLAN;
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
        return "SELECT s.schedule_id, s.start_time FROM schedule_items s JOIN tasks t ON t.task_id = s.task_id "
                + "WHERE s.status = 'PLANNED' AND t.archived = 0 AND t.status IN ('PENDING','IN_PROGRESS') AND s.start_time > ? "
                + (planDirty ? "AND COALESCE(s.is_manually_edited, 0) = 1 " : "")
                // No second reminder for the next part of the same task right after its break.
                + "AND NOT EXISTS (SELECT 1 FROM schedule_items p WHERE p.task_id = s.task_id "
                + "AND p.schedule_id <> s.schedule_id AND p.status IN ('PLANNED','COMPLETED') "
                + "AND p.end_time <= s.start_time AND p.end_time >= s.start_time - 900000) "
                + "ORDER BY s.start_time LIMIT 50";
    }
}
