package com.tempo.app.scheduler;

import android.content.ContentValues;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

/**
 * Whether the saved plan still reflects the data it was made from (P1-08).
 *
 * <p>{@code revision} counts changes to anything planning depends on. SQLite triggers raise it in
 * the same transaction as the change itself (tasks, feedback, profile, weekly commitments,
 * remaining-time overrides and manual slot moves), so no write path can forget it and a crash
 * cannot separate the two. {@code planned_revision} is the revision the last successful plan was
 * made from; it is written inside the planning transaction, so a plan that fails or rolls back
 * leaves the state dirty. A change made after planning read the revision raises it again, so an
 * older plan can never clear a newer change.</p>
 *
 * <p>Planning's own writes (generated slots, history, refreshed predictions, released locks) do not
 * raise the revision; otherwise every plan would immediately mark itself stale again.</p>
 */
public final class ScheduleState {
    private ScheduleState() { }

    /** A failed plan is not retried automatically for this long unless the data changes again. */
    public static final long RETRY_COOLDOWN_MILLIS = 10 * 60_000L;

    public static final class Snapshot {
        public final long revision, plannedRevision, failedRevision, attemptedAt;
        public final String lastError;
        /** Something planning changed that the user should know about (P2-R07); null when none. */
        public final String notice;
        /**
         * Local day (yyyy-MM-dd) of the last successful plan; null before any. Kept apart from
         * {@code attemptedAt}, which a failed attempt also writes.
         */
        public final String plannedDay;
        Snapshot(long revision, long plannedRevision, long failedRevision, long attemptedAt, String lastError, String notice,
                 String plannedDay) {
            this.revision = revision; this.plannedRevision = plannedRevision; this.failedRevision = failedRevision;
            this.attemptedAt = attemptedAt; this.lastError = lastError; this.notice = notice; this.plannedDay = plannedDay;
        }
        /** The saved plan predates a change; it is kept but may be out of date. */
        public boolean dirty() { return revision != plannedRevision; }
        /**
         * An automatic retry is useful: the plan is stale, and either this revision has not failed yet
         * or the cooldown after its failure has passed. Retries only happen on events (app start,
         * opening a page, finishing a timer), never in a loop.
         */
        public boolean shouldRetry(long now) {
            if (!dirty()) return false;
            return failedRevision != revision || now - attemptedAt >= RETRY_COOLDOWN_MILLIS || now < attemptedAt;
        }
        /**
         * The data is unchanged but the last successful plan was made on another local day, so the
         * rolling week has moved on: yesterday's leftover work and the new seventh day need a light
         * refresh. A failed refresh of this revision waits for the same cooldown as other failures.
         */
        public boolean needsDailyRefresh(long now) {
            if (dirty() || localDay(now).equals(plannedDay)) return false;
            return failedRevision != revision || now - attemptedAt >= RETRY_COOLDOWN_MILLIS || now < attemptedAt;
        }
    }

    /** The local calendar day of {@code millis}, as stored in {@code planned_day}. */
    public static String localDay(long millis) {
        return new java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(new java.util.Date(millis));
    }

    private static final String[] TRIGGERS = {
            // Tasks: anything that changes what or when work can be planned. predicted_duration is
            // refreshed by planning itself and is deliberately not listed.
            "CREATE TRIGGER IF NOT EXISTS schedule_dirty_task_insert AFTER INSERT ON tasks BEGIN %s END",
            "CREATE TRIGGER IF NOT EXISTS schedule_dirty_task_delete AFTER DELETE ON tasks BEGIN %s END",
            "CREATE TRIGGER IF NOT EXISTS schedule_dirty_task_update AFTER UPDATE OF estimated_duration, difficulty, "
                    + "importance, deadline, status, archived, category, task_type ON tasks BEGIN %s END",
            "CREATE TRIGGER IF NOT EXISTS schedule_dirty_feedback_insert AFTER INSERT ON task_feedback BEGIN %s END",
            "CREATE TRIGGER IF NOT EXISTS schedule_dirty_feedback_update AFTER UPDATE ON task_feedback BEGIN %s END",
            "CREATE TRIGGER IF NOT EXISTS schedule_dirty_feedback_delete AFTER DELETE ON task_feedback BEGIN %s END",
            "CREATE TRIGGER IF NOT EXISTS schedule_dirty_profile_insert AFTER INSERT ON user_profile BEGIN %s END",
            "CREATE TRIGGER IF NOT EXISTS schedule_dirty_profile_update AFTER UPDATE ON user_profile BEGIN %s END",
            "CREATE TRIGGER IF NOT EXISTS schedule_dirty_profile_delete AFTER DELETE ON user_profile BEGIN %s END",
            "CREATE TRIGGER IF NOT EXISTS schedule_dirty_fixed_insert AFTER INSERT ON fixed_commitments BEGIN %s END",
            "CREATE TRIGGER IF NOT EXISTS schedule_dirty_fixed_update AFTER UPDATE ON fixed_commitments BEGIN %s END",
            "CREATE TRIGGER IF NOT EXISTS schedule_dirty_fixed_delete AFTER DELETE ON fixed_commitments BEGIN %s END",
            "CREATE TRIGGER IF NOT EXISTS schedule_dirty_remaining AFTER UPDATE OF remaining_override ON learning_snapshots "
                    + "WHEN OLD.remaining_override IS NOT NEW.remaining_override BEGIN %s END",
            // Slots: only the user's own changes. Generated slots, history and released locks are
            // written by planning (is_manually_edited = 0) and do not count.
            "CREATE TRIGGER IF NOT EXISTS schedule_dirty_manual_insert AFTER INSERT ON schedule_items "
                    + "WHEN NEW.is_manually_edited = 1 BEGIN %s END",
            "CREATE TRIGGER IF NOT EXISTS schedule_dirty_manual_move AFTER UPDATE OF start_time, end_time ON schedule_items "
                    + "WHEN NEW.is_manually_edited = 1 AND (OLD.start_time <> NEW.start_time OR OLD.end_time <> NEW.end_time) "
                    + "BEGIN %s END",
    };
    private static final String BUMP = "UPDATE schedule_state SET revision = revision + 1 WHERE id = 1;";

    /**
     * Creates the table and its triggers (idempotent). A new or upgraded database starts dirty, so
     * the first launch plans once from the current data.
     */
    public static void createTable(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS schedule_state (id INTEGER PRIMARY KEY CHECK (id = 1), "
                + "revision INTEGER NOT NULL DEFAULT 1, planned_revision INTEGER NOT NULL DEFAULT 0, "
                + "failed_revision INTEGER NOT NULL DEFAULT -1, attempted_at INTEGER NOT NULL DEFAULT 0, last_error TEXT)");
        boolean hasNotice = false, hasPlannedDay = false;
        try (Cursor c = db.rawQuery("PRAGMA table_info(schedule_state)", null)) {
            while (c.moveToNext()) {
                hasNotice |= "notice".equalsIgnoreCase(c.getString(1));
                hasPlannedDay |= "planned_day".equalsIgnoreCase(c.getString(1));
            }
        }
        if (!hasNotice) db.execSQL("ALTER TABLE schedule_state ADD COLUMN notice TEXT");
        // Added for the daily rolling refresh; existing rows start NULL and refresh once.
        if (!hasPlannedDay) db.execSQL("ALTER TABLE schedule_state ADD COLUMN planned_day TEXT");
        db.execSQL("INSERT OR IGNORE INTO schedule_state (id, revision, planned_revision) VALUES (1, 1, 0)");
        for (String trigger : TRIGGERS) db.execSQL(String.format(trigger, BUMP));
    }

    public static Snapshot read(SQLiteDatabase db) {
        try (Cursor c = db.rawQuery("SELECT revision, planned_revision, failed_revision, attempted_at, last_error, notice, planned_day "
                + "FROM schedule_state WHERE id = 1", null)) {
            if (!c.moveToFirst()) return new Snapshot(1, 0, -1, 0, null, null, null);
            return new Snapshot(c.getLong(0), c.getLong(1), c.getLong(2), c.getLong(3), c.isNull(4) ? null : c.getString(4),
                    c.isNull(5) ? null : c.getString(5), c.isNull(6) ? null : c.getString(6));
        }
    }

    /**
     * Marks the plan stale without a data change (P2-R11): after the time zone or the clock changed,
     * slots and dates computed for the old local time must be planned again.
     */
    public static void markStale(SQLiteDatabase db) {
        db.execSQL("UPDATE schedule_state SET revision = revision + 1 WHERE id = 1");
    }

    /** Leaves a message for the schedule page (P2-R07); written in the planning transaction. */
    public static void setNotice(SQLiteDatabase db, String notice) {
        ContentValues values = new ContentValues();
        if (notice == null) values.putNull("notice"); else values.put("notice", notice);
        db.update("schedule_state", values, "id = 1", null);
    }

    /**
     * Records a successful plan made from {@code revision}. Call inside the planning transaction,
     * with the revision read in that same transaction.
     */
    public static void markPlanned(SQLiteDatabase db, long revision, long now) {
        ContentValues values = new ContentValues();
        values.put("planned_revision", revision);
        values.put("failed_revision", -1);
        values.putNull("last_error");
        values.put("attempted_at", now);
        values.put("planned_day", localDay(now));
        // Never move backwards: an older plan finishing late must not hide a newer successful one.
        db.update("schedule_state", values, "id = 1 AND planned_revision <= ?", new String[]{String.valueOf(revision)});
    }

    /**
     * Records a failed attempt at {@code attemptedRevision} (the revision the plan was made from, not
     * whatever is current afterwards, so a newer change is retried at once). The saved data and the
     * last good plan stay as they are.
     */
    public static void markFailed(SQLiteDatabase db, long attemptedRevision, String error, long now) {
        ContentValues values = new ContentValues();
        values.put("failed_revision", attemptedRevision);
        values.put("attempted_at", now);
        values.put("last_error", error == null ? "Planning failed" : error);
        db.update("schedule_state", values, "id = 1", null);
    }
}
