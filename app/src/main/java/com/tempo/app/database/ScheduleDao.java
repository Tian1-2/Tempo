package com.tempo.app.database;

import android.content.ContentValues;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import com.tempo.app.model.ScheduleItem;

import java.util.ArrayList;
import java.util.List;

public class ScheduleDao {

    private final AppDatabaseHelper dbHelper;

    public ScheduleDao(AppDatabaseHelper dbHelper) {
        this.dbHelper = dbHelper;
    }

    private ScheduleItem cursorToItem(Cursor cursor) {
        ScheduleItem item = new ScheduleItem();
        item.setScheduleId(cursor.getInt(cursor.getColumnIndexOrThrow("schedule_id")));
        item.setTaskId(cursor.getInt(cursor.getColumnIndexOrThrow("task_id")));
        item.setScheduledDate(cursor.getString(cursor.getColumnIndexOrThrow("scheduled_date")));
        item.setStartTime(cursor.getLong(cursor.getColumnIndexOrThrow("start_time")));
        item.setEndTime(cursor.getLong(cursor.getColumnIndexOrThrow("end_time")));
        item.setManuallyEdited(cursor.getInt(cursor.getColumnIndexOrThrow("is_manually_edited")) == 1);
        item.setStatus(cursor.getString(cursor.getColumnIndexOrThrow("status")));
        int plan = cursor.getColumnIndex("plan_minutes");
        if (plan >= 0 && !cursor.isNull(plan)) item.setPlanMinutes(cursor.getInt(plan));
        return item;
    }

    public long insertScheduleItem(ScheduleItem item) {
        SQLiteDatabase db = dbHelper.getWritableDatabase();
        ContentValues values = new ContentValues();
        values.put("task_id", item.getTaskId());
        values.put("scheduled_date", item.getScheduledDate());
        values.put("start_time", item.getStartTime());
        values.put("end_time", item.getEndTime());
        values.put("is_manually_edited", item.isManuallyEdited() ? 1 : 0);
        values.put("status", item.getStatus());
        if (item.getPlanMinutes() != null) values.put("plan_minutes", item.getPlanMinutes());
        return db.insert("schedule_items", null, values);
    }

    // Batch insert (used after C generates a plan) in one transaction; all-or-nothing
    public void insertScheduleItems(List<ScheduleItem> items) {
        SQLiteDatabase db = dbHelper.getWritableDatabase();
        db.beginTransaction();
        try {
            for (ScheduleItem item : items) {
                ContentValues values = new ContentValues();
                values.put("task_id", item.getTaskId());
                values.put("scheduled_date", item.getScheduledDate());
                values.put("start_time", item.getStartTime());
                values.put("end_time", item.getEndTime());
                values.put("is_manually_edited", item.isManuallyEdited() ? 1 : 0);
                values.put("status", item.getStatus());
                db.insertOrThrow("schedule_items", null, values); // one failed row fails the batch (P2-R15)
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    /** Replaces only generated planned rows for one date; manual and completed rows survive. */
    public void replaceGeneratedForDate(String date, List<ScheduleItem> items) { replaceGeneratedForDate(date, items, Long.MIN_VALUE); }

    public void replaceGeneratedForDate(String date, List<ScheduleItem> items, long preserveBefore) {
        replaceGenerated(date, items, "scheduled_date = ? AND is_manually_edited = 0 AND status = ? AND start_time >= ?", preserveBefore);
    }

    public com.tempo.app.scheduler.ScheduleState.Snapshot planState() {
        return com.tempo.app.scheduler.ScheduleState.read(dbHelper.getReadableDatabase());
    }

    /** The schedule page has shown the notice (P2-R07). */
    public void clearPlanNotice() {
        com.tempo.app.scheduler.ScheduleState.setNotice(dbHelper.getWritableDatabase(), null);
    }

    /** Light refresh: keeps automatic slots from {@code keepFrom} on, retires earlier ones, inserts {@code items}. */
    public void replaceMissedGeneratedForDate(String date, List<ScheduleItem> items, long keepFrom) {
        replaceMissedGeneratedForDate(date, items, keepFrom, Math.floorDiv(System.currentTimeMillis() + 59_999L, 60_000L) * 60_000L);
    }

    /**
     * Light refresh: automatic slots that started before {@code keepFrom} are retired as history
     * ({@link #retireMissedGenerated}, cut at {@code cutAt}); later ones stay; {@code items} are added.
     */
    public void replaceMissedGeneratedForDate(String date, List<ScheduleItem> items, long keepFrom, long cutAt) {
        SQLiteDatabase db = dbHelper.getWritableDatabase();
        db.beginTransaction();
        try {
            retireMissedGenerated(date, keepFrom, cutAt);
            replaceGenerated(date, items, "scheduled_date = ? AND is_manually_edited = 0 AND status = ? AND start_time < ?", keepFrom);
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    /**
     * Keeps what was planned before a re-plan. Automatic PLANNED slots on {@code date} that started
     * before {@code before} become {@link ScheduleItem#PAST_PLAN} history ending at {@code cutAt} at
     * the latest, so an ongoing slot keeps only its elapsed part and the rest is planned again.
     * History never reserves time: the scheduler and every capacity query skip PAST_PLAN. Every missed
     * slot is kept (P1-R03); each records in {@code plan_minutes} how much work the whole plan held
     * for its task on that day at this moment (missed, upcoming, manual and completed slots), measured
     * before anything is cut. DailyReview then counts each plan version once, by its largest size,
     * so re-planning the same work never adds up and nothing is lost. Repeating a re-plan within the
     * same minute converts nothing new. Manual and completed slots are not touched. Returns the number
     * of slots kept as history.
     */
    public int retireMissedGenerated(String date, long before, long cutAt) {
        SQLiteDatabase db = dbHelper.getWritableDatabase();
        db.beginTransaction();
        try {
            List<long[]> missed = new ArrayList<>();
            try (Cursor c = db.rawQuery("SELECT schedule_id, task_id, start_time, end_time FROM schedule_items "
                    + "WHERE scheduled_date = ? AND is_manually_edited = 0 AND status = 'PLANNED' AND start_time < ?",
                    new String[]{date, String.valueOf(before)})) {
                while (c.moveToNext()) missed.add(new long[]{c.getLong(0), c.getLong(1), c.getLong(2), c.getLong(3)});
            }
            // The size of the current plan version per task, before any slot is cut.
            java.util.Map<Long, Long> version = new java.util.HashMap<>();
            try (Cursor c = db.rawQuery("SELECT task_id, COALESCE(SUM((end_time - start_time) / 60000), 0) FROM schedule_items "
                    + "WHERE scheduled_date = ? AND status IN ('PLANNED','COMPLETED','SKIPPED') GROUP BY task_id",
                    new String[]{date})) {
                while (c.moveToNext()) version.put(c.getLong(0), c.getLong(1));
            }
            int kept = 0;
            for (long[] row : missed) {
                String id = String.valueOf(row[0]);
                long end = Math.min(row[3], cutAt);
                if (end <= row[2]) { // nothing of it has passed: not history, it is simply re-planned
                    if (db.delete("schedule_items", "schedule_id = ?", new String[]{id}) != 1)
                        throw new IllegalStateException("Could not remove schedule item " + id);
                    continue;
                }
                ContentValues values = new ContentValues();
                values.put("status", ScheduleItem.PAST_PLAN);
                values.put("end_time", end);
                values.put("plan_minutes", version.getOrDefault(row[1], (row[3] - row[2]) / 60_000L));
                if (db.update("schedule_items", values, "schedule_id = ?", new String[]{id}) != 1)
                    throw new IllegalStateException("Could not keep schedule item " + id + " as history");
                kept++;
            }
            db.setTransactionSuccessful();
            return kept;
        } finally {
            db.endTransaction();
        }
    }

    private void replaceGenerated(String date, List<ScheduleItem> items, String where, long time) {
        SQLiteDatabase db = dbHelper.getWritableDatabase();
        db.beginTransaction();
        try {
            db.delete("schedule_items", where,
                    new String[]{date, "PLANNED", String.valueOf(time)});
            for (ScheduleItem item : items) {
                if (!date.equals(item.getScheduledDate()) || item.isManuallyEdited() || !"PLANNED".equals(item.getStatus())) {
                    throw new IllegalArgumentException("Expected generated PLANNED item for " + date);
                }
                ContentValues values = new ContentValues();
                values.put("task_id", item.getTaskId());
                values.put("scheduled_date", item.getScheduledDate());
                values.put("start_time", item.getStartTime());
                values.put("end_time", item.getEndTime());
                values.put("is_manually_edited", 0);
                values.put("status", "PLANNED");
                if (db.insertOrThrow("schedule_items", null, values) < 0) {
                    throw new IllegalStateException("Failed to insert schedule item");
                }
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    public List<ScheduleItem> getScheduleByDate(String date) {
        List<ScheduleItem> list = new ArrayList<>();
        SQLiteDatabase db = dbHelper.getReadableDatabase();
        try (Cursor cursor = db.query("schedule_items", null,
                "scheduled_date = ?", new String[]{date},
                null, null, "start_time ASC")) {
            while (cursor.moveToNext()) {
                list.add(cursorToItem(cursor));
            }
        }
        return list;
    }

    public List<ScheduleItem> getScheduleByTaskId(int taskId) {
        List<ScheduleItem> list = new ArrayList<>();
        SQLiteDatabase db = dbHelper.getReadableDatabase();
        try (Cursor cursor = db.query("schedule_items", null,
                "task_id = ?", new String[]{String.valueOf(taskId)},
                null, null, "start_time ASC")) {
            while (cursor.moveToNext()) {
                list.add(cursorToItem(cursor));
            }
        }
        return list;
    }

    /** A retry may update remaining work only if the same amounts are still current. */
    public static final class RemainingConflict extends IllegalArgumentException {
        public final int remaining;
        public final int required;
        public RemainingConflict(int remaining, int required) {
            super("This task has " + remaining + " min remaining. Its locked slots would reserve "
                    + required + " min across the schedule.");
            this.remaining = remaining;
            this.required = required;
        }
    }

    /** Move a slot and optionally confirm a corresponding increase in remaining work atomically. */
    public int updatePlannedTime(int scheduleId, String date, long start, long end) {
        return updatePlannedTime(scheduleId, date, start, end, null);
    }

    public int updatePlannedTime(int scheduleId, String date, long start, long end, RemainingConflict confirmation) {
        if (scheduleId <= 0 || date == null || start >= end || start % 60_000L != 0 || end % 60_000L != 0) {
            throw new IllegalArgumentException("Invalid schedule time");
        }
        SQLiteDatabase db = dbHelper.getWritableDatabase();
        db.beginTransaction();
        try (Cursor current = db.query("schedule_items", null,
                "schedule_id = ? AND scheduled_date = ? AND status = ?",
                new String[]{String.valueOf(scheduleId), date, "PLANNED"}, null, null, null);
             Cursor conflict = db.query("schedule_items", new String[]{"schedule_id"},
                "scheduled_date = ? AND schedule_id <> ? AND COALESCE(status, 'PLANNED') NOT IN ('CANCELLED', 'PAST_PLAN') AND start_time < ? AND end_time > ?",
                new String[]{date, String.valueOf(scheduleId), String.valueOf(end), String.valueOf(start)},
                null, null, null)) {
            com.tempo.app.model.UserProfile routine = new UserProfileDao(dbHelper).getProfile();
            if (routine != null) {
                checkRoutineBounds(routine, date, start, end);
                for (com.tempo.app.scheduler.ScheduleGenerator.Interval block :
                        com.tempo.app.scheduler.FixedBlocks.intervals(routine.getFixedBlocks(), start)) {
                    if (start < block.end && block.start < end)
                        throw new IllegalArgumentException("This time overlaps a fixed weekly commitment.");
                }
            }
            if (!current.moveToFirst()) throw new IllegalArgumentException("Planned session not found");
            if (conflict.moveToFirst()) throw new IllegalArgumentException("Time overlaps another session");
            ScheduleItem edited = cursorToItem(current);
            int taskId = edited.getTaskId();
            com.tempo.app.model.Task task = new TaskDao(dbHelper).getTaskById(taskId);
            if (task == null || task.isArchived() || "COMPLETED".equals(task.getStatus()))
                throw new IllegalArgumentException("This task is no longer available for planning.");
            if (task.getDeadline() > 0 && end > task.getDeadline())
                throw new IllegalArgumentException("The end time cannot be after the task deadline.");
            long now = System.currentTimeMillis();
            int required = com.tempo.app.planning.ScheduleEditRules.lockedMinutes(
                    getScheduleByTaskId(taskId), edited, start, end, now);
            com.tempo.app.learning.LearningStore learning = new com.tempo.app.learning.LearningStore(dbHelper);
            int remaining = learning.editContext(taskId).remaining;
            if (required > remaining) {
                if (confirmation == null || confirmation.remaining != remaining || confirmation.required != required)
                    throw new RemainingConflict(remaining, required);
                learning.setPlanningRemaining(taskId, required, now);
            }
            ContentValues values = new ContentValues();
            values.put("start_time", start);
            values.put("end_time", end);
            values.put("is_manually_edited", 1);
            int changed = db.update("schedule_items", values, "schedule_id = ?",
                    new String[]{String.valueOf(scheduleId)});
            db.setTransactionSuccessful();
            return changed;
        } finally {
            db.endTransaction();
        }
    }

    /**
     * Resolves an over-locked task once the user confirms it (Schedule page): its future slots placed
     * by hand are kept in order, earliest first, until they cover the remaining work; the slot where
     * the remaining work runs out is shortened, and later ones are cancelled (kept as cancelled rows,
     * not deleted). Remaining work, feedback and focus records are not touched. Start times never
     * move. Marks the plan stale so the next plan uses the freed time. Returns the slots changed.
     */
    public int trimExcessLocks(int taskId) {
        SQLiteDatabase db = dbHelper.getWritableDatabase();
        long now = System.currentTimeMillis();
        long boundary = Math.floorDiv(now + 59_999L, 60_000L) * 60_000L;
        db.beginTransaction();
        try {
            com.tempo.app.model.Task task = new TaskDao(dbHelper).getTaskById(taskId);
            if (task == null || task.isArchived() || "COMPLETED".equals(task.getStatus()))
                throw new IllegalArgumentException("This task is no longer available for planning.");
            int budget = new com.tempo.app.learning.LearningStore(dbHelper).editContext(taskId).remaining;
            List<long[]> slots = new ArrayList<>();
            try (Cursor c = db.rawQuery("SELECT schedule_id, start_time, end_time FROM schedule_items WHERE task_id = ? "
                    + "AND status = 'PLANNED' AND is_manually_edited = 1 AND end_time > ? ORDER BY start_time, schedule_id",
                    new String[]{String.valueOf(taskId), String.valueOf(now)})) {
                while (c.moveToNext()) slots.add(new long[]{c.getLong(0), c.getLong(1), c.getLong(2)});
            }
            int changed = 0;
            for (long[] slot : slots) {
                int future = com.tempo.app.planning.ScheduleEditRules.futureMinutes(slot[1], slot[2], now);
                if (future <= budget) { budget -= future; continue; }
                long end = Math.max(slot[1], boundary) + budget * 60_000L;
                budget = 0;
                ContentValues values = new ContentValues();
                if (end > slot[1]) values.put("end_time", end);
                else values.put("status", "CANCELLED");
                if (db.update("schedule_items", values, "schedule_id = ?", new String[]{String.valueOf(slot[0])}) != 1)
                    throw new IllegalStateException("Could not adjust slot " + slot[0]);
                changed++;
            }
            if (changed > 0) com.tempo.app.scheduler.ScheduleState.markStale(db);
            db.setTransactionSuccessful();
            return changed;
        } finally {
            db.endTransaction();
        }
    }

    private static void checkRoutineBounds(com.tempo.app.model.UserProfile routine, String date, long start, long end) {
        String wake = routine.getWakeTime(), sleep = routine.getSleepTime();
        if (wake == null || sleep == null || !date.matches("\\d{4}-\\d{2}-\\d{2}")
                || !wake.matches("(?:[01]\\d|2[0-3]):[0-5]\\d")
                || !sleep.matches("(?:[01]\\d|2[0-3]):[0-5]\\d")) return;
        java.util.Calendar day = java.util.Calendar.getInstance();
        day.set(Integer.parseInt(date.substring(0, 4)),
                Integer.parseInt(date.substring(5, 7)) - 1,
                Integer.parseInt(date.substring(8, 10)), 0, 0, 0);
        day.set(java.util.Calendar.MILLISECOND, 0);
        java.util.Calendar wakeCal = (java.util.Calendar) day.clone();
        wakeCal.set(java.util.Calendar.HOUR_OF_DAY, Integer.parseInt(wake.substring(0, 2)));
        wakeCal.set(java.util.Calendar.MINUTE, Integer.parseInt(wake.substring(3, 5)));
        java.util.Calendar sleepCal = (java.util.Calendar) day.clone();
        sleepCal.set(java.util.Calendar.HOUR_OF_DAY, Integer.parseInt(sleep.substring(0, 2)));
        sleepCal.set(java.util.Calendar.MINUTE, Integer.parseInt(sleep.substring(3, 5)));
        if (wakeCal.getTimeInMillis() < sleepCal.getTimeInMillis()
                && (start < wakeCal.getTimeInMillis() || end > sleepCal.getTimeInMillis())) {
            throw new IllegalArgumentException("This time is outside your wake-up and bedtime (" + wake + "–" + sleep + ").");
        }
    }

    // Removes every slot of a task before re-planning it
    public int deleteScheduleByTaskId(int taskId) {
        SQLiteDatabase db = dbHelper.getWritableDatabase();
        return db.delete("schedule_items", "task_id = ?",
                new String[]{String.valueOf(taskId)});
    }
}
