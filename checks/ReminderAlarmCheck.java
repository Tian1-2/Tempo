import android.content.Context;
import android.database.sqlite.SQLiteDatabase;
import com.tempo.app.database.*;
import com.tempo.app.learning.LearningStore;
import com.tempo.app.model.*;
import com.tempo.app.reminders.ReminderCheck;
import com.tempo.app.reminders.ReminderCheck.Decision;
import com.tempo.app.repository.RepositoryProvider;
import com.tempo.app.scheduler.ScheduleState;
import java.text.SimpleDateFormat;
import java.util.*;

/**
 * P1-05: an alarm armed for one version of a slot must not produce a notification for another.
 * Exercises ReminderCheck against real SQLite rows: moved, brought forward, deleted, archived and
 * completed slots, a changed lead time, a repeated delivery, a stale plan, and the next valid
 * reminder still being found.
 */
public final class ReminderAlarmCheck {
    private static final long MINUTE = 60000L;
    private static int checks;
    private static AppDatabaseHelper helper;
    private static SQLiteDatabase db;
    private static TaskDao tasks;
    private static ScheduleDao slots;

    private static void check(boolean value, String label) {
        if (!value) throw new AssertionError(label);
        checks++;
    }
    private static String date(long time) { return new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date(time)); }
    private static int slot(int task, long start, int minutes, boolean manual) {
        ScheduleItem s = new ScheduleItem(); s.setTaskId(task); s.setScheduledDate(date(start)); s.setStartTime(start);
        s.setEndTime(start + minutes * MINUTE); s.setManuallyEdited(manual); s.setStatus("PLANNED");
        return (int) slots.insertScheduleItem(s);
    }
    /** What the receiver would decide when an alarm armed for (start, lead) arrives at {@code now}. */
    private static Decision fire(long slotId, long armedStart, int armedLead, int leadNow, long now, boolean reminded) {
        long at = armedStart - armedLead * MINUTE;
        ReminderCheck.Slot current = ReminderCheck.currentSlot(db, slotId);
        boolean dirty = ScheduleState.read(db).dirty();
        return ReminderCheck.decide(true, current, armedStart, at, armedLead, leadNow, dirty, reminded, now);
    }
    private static void markPlanned() {
        db.beginTransaction();
        try { ScheduleState.markPlanned(db, ScheduleState.read(db).revision, System.currentTimeMillis()); db.setTransactionSuccessful(); }
        finally { db.endTransaction(); }
    }
    private static void move(int id, long start, int minutes) {
        android.content.ContentValues v = new android.content.ContentValues();
        v.put("start_time", start); v.put("end_time", start + minutes * MINUTE);
        db.update("schedule_items", v, "schedule_id=?", new String[]{String.valueOf(id)});
    }

    /** P2-R08..R12: dedupe window, blocked reminders, continuation, stale manual slots, clock changes. */
    private static void reminderRules(long earlierBase) {
        long base = earlierBase + 2 * 24 * 60 * MINUTE; // a day with no slots from the earlier scenarios
        // Nothing before base + 500 min may compete: the earlier scenarios' slots lie before base.
        // R08: a reminder delivered just after the start is still remembered, so its duplicate is caught.
        long start = base + 900 * MINUTE;
        check(ReminderCheck.remembered(start, start + 30_000) && !ReminderCheck.remembered(start, start + 61_000),
                "R08: a sent reminder is remembered exactly as long as it may still fire (old rule forgot it at the start)");
        int task = (int) tasks.insertTask(new Task("Two parts", "Study", 60, 3, 3, 0));
        int first = slot(task, base + 600 * MINUTE, 25, false), second = slot(task, base + 630 * MINUTE, 25, false);
        int other = (int) tasks.insertTask(new Task("Later", "Work", 30, 3, 3, 0));
        int later = slot(other, base + 700 * MINUTE, 30, false);
        markPlanned();
        Set<String> none = new HashSet<>();
        long now = base + 500 * MINUTE;
        ReminderCheck.Next n = ReminderCheck.next(db, now, none, none, false, Integer.MIN_VALUE, null);
        if (n != null && n.id != first) throw new AssertionError("unexpected earlier candidate " + n.id + " at " + n.start);
        check(n != null && n.id == first, "the first part is reminded first");
        // R10: the second part is skipped only if the first really reached the user.
        Set<String> sentFirst = new HashSet<>(Collections.singleton(ReminderCheck.key(first, base + 600 * MINUTE)));
        n = ReminderCheck.next(db, now, sentFirst, none, false, Integer.MIN_VALUE, null);
        check(n != null && n.id == later, "R10: after the first part was reminded, its continuation is not");
        n = ReminderCheck.next(db, base + 605 * MINUTE, none, none, false, Integer.MIN_VALUE, null);
        check(n != null && n.id == second, "R10: a first part that was never reminded (missed) does not silence the second");
        n = ReminderCheck.next(db, base + 605 * MINUTE, none, none, false, task, null);
        check(n != null && n.id == later, "R10: while the task's timer runs, its next part is not announced");
        // R09: a blocked reminder is not armed again while blocked, but is not "sent" either.
        Set<String> blockedFirst = new HashSet<>(Collections.singleton(ReminderCheck.key(first, base + 600 * MINUTE)));
        n = ReminderCheck.next(db, now, none, blockedFirst, false, Integer.MIN_VALUE, null);
        check(n != null && n.id == second, "R09: a blocked reminder is skipped (no alarm loop) and does not count as sent");
        // R12: a stale plan reminds only manual slots that still respect the hard limits.
        int manualTask = (int) tasks.insertTask(new Task("Manual call", "Life", 30, 3, 3, 0));
        long manualStart = base + 800 * MINUTE;
        int manual = slot(manualTask, manualStart, 30, true);
        check(ScheduleState.read(db).dirty(), "plan is stale");
        UserProfile p = new UserProfile(); p.setWakeTime("00:05"); p.setSleepTime("23:55"); p.setFocusDuration(25);
        p.setBreakDuration(5); p.setDailyCapacity(240); p.setPreferredStartTime("09:00");
        n = ReminderCheck.next(db, now, none, none, true, Integer.MIN_VALUE, p);
        check(n != null && n.id == manual, "R12: a valid manual slot is still reminded from a stale plan");
        Calendar c = Calendar.getInstance(); c.setTimeInMillis(manualStart);
        int minute = c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE);
        if (minute < 1400) {
            p.setFixedBlocks(com.tempo.app.scheduler.FixedBlocks.add("", c.get(Calendar.DAY_OF_WEEK) - 1, minute, minute + 30));
            n = ReminderCheck.next(db, now, none, none, true, Integer.MIN_VALUE, p);
            check(n == null || n.id != manual, "R12: a manual slot now covered by a weekly commitment is not reminded");
            check(ReminderCheck.decide(true, ReminderCheck.currentSlot(db, manual), manualStart, manualStart - 5 * MINUTE, 5, 5, true,
                    ReminderCheck.fitsHardLimits(p, ReminderCheck.currentSlot(db, manual)), false, manualStart - 5 * MINUTE)
                    == Decision.STALE_PLAN, "R12: and an alarm already armed for it stays silent");
        }
        // R11: a clock or time zone change marks the plan stale so it is redone in local time.
        markPlanned();
        ScheduleState.markStale(db);
        check(ScheduleState.read(db).dirty(), "R11: after a time zone change the plan is planned again");
        markPlanned();
    }

    public static void main(String[] args) throws Exception {
        RepositoryProvider.init(new Context());
        helper = RepositoryProvider.getDatabaseHelper(); db = helper.getWritableDatabase();
        tasks = new TaskDao(helper); slots = new ScheduleDao(helper);
        try {
            long base = Math.floorDiv(System.currentTimeMillis(), MINUTE) * MINUTE + 24 * 60 * MINUTE; // tomorrow, same time
            int task = (int) tasks.insertTask(new Task("Essay", "Study", 120, 3, 3, 0));
            int id = slot(task, base + 240 * MINUTE, 30, false); // "14:00"
            markPlanned();
            long armedStart = base + 240 * MINUTE;
            long dueAt = armedStart - 5 * MINUTE; // "13:55"
            check(fire(id, armedStart, 5, 5, dueAt, false) == Decision.FIRE, "a current alarm at its time fires");
            check(fire(id, armedStart, 5, 5, dueAt + 30_000, false) == Decision.FIRE, "within a minute is still on time");
            check(fire(id, armedStart, 5, 5, dueAt - 10 * MINUTE, false) == Decision.EARLY, "too early does not fire");
            check(fire(id, armedStart, 5, 5, armedStart + 2 * MINUTE, false) == Decision.LATE, "after the start does not fire");
            check(fire(id, armedStart, 5, 5, dueAt, true) == Decision.DUPLICATE, "a repeated delivery does not fire twice");

            // Moved later (14:00 -> 18:00): the queued 13:55 alarm must stay silent; the new one fires.
            move(id, base + 480 * MINUTE, 30); markPlanned();
            check(fire(id, armedStart, 5, 5, dueAt, false) == Decision.MOVED, "old alarm after the slot moved later");
            check(fire(id, base + 480 * MINUTE, 5, 5, base + 475 * MINUTE, false) == Decision.FIRE, "the new 17:55 alarm fires");
            // Brought forward (18:00 -> 12:00).
            move(id, base + 120 * MINUTE, 30); markPlanned();
            check(fire(id, base + 480 * MINUTE, 5, 5, base + 475 * MINUTE, false) == Decision.MOVED, "old alarm after the slot moved earlier");
            check(fire(id, base + 120 * MINUTE, 5, 5, base + 115 * MINUTE, false) == Decision.FIRE, "the earlier slot's alarm fires");
            // Same id, different start: the old start must not mark or notify the new version.
            check(fire(id, armedStart, 5, 5, dueAt, true) == Decision.MOVED, "an alarm for an old start is moved even if that start was reminded");
            // Lead time changed from 5 to 15 minutes.
            check(fire(id, base + 120 * MINUTE, 5, 15, base + 115 * MINUTE, false) == Decision.LEAD_CHANGED, "lead change drops the old alarm");
            // A legacy alarm without a version.
            check(ReminderCheck.decide(true, ReminderCheck.currentSlot(db, id), -1, -1, -1, 5, false, false, base) == Decision.MOVED,
                    "an alarm without a version is not trusted");
            check(ReminderCheck.decide(false, ReminderCheck.currentSlot(db, id), base + 120 * MINUTE, base + 115 * MINUTE, 5, 5, false, false,
                    base + 115 * MINUTE) == Decision.DISABLED, "reminders switched off");

            // Completed, archived, deleted.
            int done = (int) tasks.insertTask(new Task("Done", "Work", 30, 3, 3, 0));
            int doneSlot = slot(done, base + 300 * MINUTE, 30, false);
            LearningStore learning = new LearningStore(helper);
            learning.prepare(done, System.currentTimeMillis());
            learning.save("alarm-done", done, 30, 3, true, null, System.currentTimeMillis());
            markPlanned();
            check(fire(doneSlot, base + 300 * MINUTE, 5, 5, base + 295 * MINUTE, false) == Decision.GONE, "completed task: no reminder");
            int archived = (int) tasks.insertTask(new Task("Archived", "Work", 30, 3, 3, 0));
            int archivedSlot = slot(archived, base + 360 * MINUTE, 30, false);
            tasks.archiveTask(archived); markPlanned();
            check(fire(archivedSlot, base + 360 * MINUTE, 5, 5, base + 355 * MINUTE, false) == Decision.GONE, "archived task: no reminder");
            int deleted = (int) tasks.insertTask(new Task("Deleted", "Work", 30, 3, 3, 0));
            int deletedSlot = slot(deleted, base + 420 * MINUTE, 30, false);
            slots.deleteScheduleByTaskId(deleted); tasks.deleteTask(deleted); markPlanned();
            check(fire(deletedSlot, base + 420 * MINUTE, 5, 5, base + 415 * MINUTE, false) == Decision.GONE, "deleted task: no reminder");

            // A stale plan (P1-08): automatic slots are not reminded, manual ones still are.
            int manualTask = (int) tasks.insertTask(new Task("Call", "Life", 30, 3, 3, 0));
            int manual = slot(manualTask, base + 600 * MINUTE, 30, true);
            check(ScheduleState.read(db).dirty(), "the plan is stale after those changes");
            check(fire(id, base + 120 * MINUTE, 5, 5, base + 115 * MINUTE, false) == Decision.STALE_PLAN, "automatic slot of a stale plan is silent");
            check(fire(manual, base + 600 * MINUTE, 5, 5, base + 595 * MINUTE, false) == Decision.FIRE, "the user's manual slot still reminds");
            try (android.database.Cursor c = db.rawQuery(ReminderCheck.candidatesSql(true), new String[]{String.valueOf(System.currentTimeMillis())})) {
                boolean onlyManual = true, sawManual = false;
                while (c.moveToNext()) { onlyManual &= c.getLong(0) == manual; sawManual |= c.getLong(0) == manual; }
                check(onlyManual && sawManual, "next reminder from a stale plan is armed for manual slots only");
            }
            markPlanned();
            try (android.database.Cursor c = db.rawQuery(ReminderCheck.candidatesSql(false), new String[]{String.valueOf(System.currentTimeMillis())})) {
                check(c.moveToFirst() && c.getLong(0) == id, "after a successful plan the next valid reminder is armed again");
            }
            reminderRules(base);
        } finally { helper.close(); }
        System.out.println("PASS: " + checks + " stale-alarm assertions (P1-05) on real SQLite.");
    }
}
