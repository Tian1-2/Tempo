import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import com.tempo.app.database.*;
import com.tempo.app.learning.LearningStore;
import com.tempo.app.model.*;
import com.tempo.app.repository.RepositoryProvider;
import com.tempo.app.scheduler.*;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.text.SimpleDateFormat;
import java.util.*;

/**
 * P1-08: a change that planning depends on marks the saved plan stale in the same transaction; only
 * a successful plan made from that change clears it; a failed plan keeps the data and the last good
 * plan and stays stale; planning's own writes never make it stale again.
 */
public final class ScheduleStateCheck {
    private static final long MINUTE = 60000L;
    private static int checks;
    private static AppDatabaseHelper helper;
    private static SQLiteDatabase db;
    private static TaskDao tasks;
    private static ScheduleDao slots;
    private static LearningStore learning;
    private static long today;

    private static void check(boolean value, String label) {
        if (!value) throw new AssertionError(label);
        checks++;
    }
    private static String date(long time) { return new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date(time)); }
    private static long day(int offset) {
        Calendar c = Calendar.getInstance(); c.setTimeInMillis(today); c.add(Calendar.DATE, offset); return c.getTimeInMillis();
    }
    private static ScheduleState.Snapshot state() { return ScheduleState.read(db); }
    private static boolean dirty() { return state().dirty(); }
    private static UserProfile routine() {
        UserProfile p = new UserProfile(); p.setWakeTime("07:00"); p.setSleepTime("23:00"); p.setFocusDuration(25);
        p.setBreakDuration(5); p.setDailyCapacity(240); p.setPreferredStartTime("09:00"); return p;
    }
    private static ScheduleGenerator.Result plan() {
        return new ScheduleService().generateRange(ScheduleService.HORIZON_DAYS, new DefaultScheduleConstraints());
    }
    private static int count(String sql) {
        try (Cursor c = db.rawQuery(sql, null)) { c.moveToFirst(); return c.getInt(0); }
    }

    public static void main(String[] args) throws Exception {
        int hour = Calendar.getInstance(TimeZone.getTimeZone("UTC")).get(Calendar.HOUR_OF_DAY);
        TimeZone.setDefault(new SimpleTimeZone((6 - hour) * 3600000, "TestMorning"));
        RepositoryProvider.init(new Context());
        helper = RepositoryProvider.getDatabaseHelper(); db = helper.getWritableDatabase();
        tasks = new TaskDao(helper); slots = new ScheduleDao(helper); learning = new LearningStore(helper);
        Calendar c = Calendar.getInstance(); c.set(Calendar.HOUR_OF_DAY, 0); c.set(Calendar.MINUTE, 0); c.set(Calendar.SECOND, 0); c.set(Calendar.MILLISECOND, 0);
        today = c.getTimeInMillis();
        try {
            check(dirty(), "a new database starts stale, so the first launch plans once");
            UserProfileDao profiles = new UserProfileDao(helper);
            profiles.saveProfile(routine());
            int a = (int) tasks.insertTask(new Task("Report", "Work", 60, 3, 3, 0));
            plan();
            check(!dirty(), "a successful plan clears the stale mark");
            plan();
            check(!dirty(), "planning's own writes (slots, predictions, history) do not mark it stale");
            learning.refreshPredictions(System.currentTimeMillis());
            check(!dirty(), "refreshing predictions alone does not mark it stale");

            // Every change planning depends on marks it stale.
            int b = (int) tasks.insertTask(new Task("Slides", "Study", 30, 3, 3, 0));
            check(dirty(), "new task"); plan();
            Task edited = tasks.getTaskById(b); edited.setEstimatedDuration(45); tasks.updateTask(edited);
            check(dirty(), "edited task"); plan();
            UserProfile p = profiles.getProfile(); p.setWakeTime("08:00"); profiles.saveProfile(p);
            check(dirty(), "profile change"); plan();
            p = profiles.getProfile(); p.setFixedBlocks(FixedBlocks.add("", 1, 600, 660)); profiles.saveProfile(p);
            check(dirty(), "weekly commitment change"); plan();
            learning.prepare(a, System.currentTimeMillis());
            learning.save("state-1", a, 20, 3, false, null, System.currentTimeMillis());
            check(dirty(), "saved focus feedback"); plan();
            tasks.archiveTask(b);
            check(dirty(), "archived task"); plan();
            ScheduleItem slot = null; int slotDay = -1;
            for (int i = 0; i < ScheduleService.HORIZON_DAYS && slot == null; i++)
                for (ScheduleItem item : slots.getScheduleByDate(date(day(i))))
                    if (item.getTaskId() == a && "PLANNED".equals(item.getStatus()) && item.getStartTime() > System.currentTimeMillis()) { slot = item; slotDay = i; }
            check(slot != null, "task a has an upcoming slot");
            slots.updatePlannedTime(slot.getScheduleId(), date(day(slotDay)), day(slotDay) + 1200 * MINUTE, day(slotDay) + 1220 * MINUTE);
            check(dirty(), "manual slot move"); plan();
            check(!dirty(), "planned again after the move");

            // A failed plan keeps every saved row and stays stale.
            int c1 = (int) tasks.insertTask(new Task("Tiny", "Life", 10, 3, 3, 0));
            ScheduleItem lock = new ScheduleItem(); lock.setTaskId(c1); lock.setScheduledDate(date(day(2)));
            lock.setStartTime(day(2) + 600 * MINUTE); lock.setEndTime(day(2) + 660 * MINUTE);
            lock.setManuallyEdited(true); lock.setStatus("PLANNED");
            long lockId = slots.insertScheduleItem(lock); // 60 min locked for a 10-min task: planning must fail
            int rowsBefore = count("SELECT COUNT(*) FROM schedule_items WHERE status='PLANNED'");
            boolean failed = false;
            try { plan(); } catch (IllegalArgumentException expected) { failed = true; }
            check(failed, "the plan fails");
            ScheduleState.markFailed(db, "Auto-scheduling failed: test", System.currentTimeMillis());
            ScheduleState.Snapshot afterFailure = state();
            check(afterFailure.dirty() && afterFailure.failedRevision == afterFailure.revision
                    && afterFailure.lastError.contains("test"), "failure recorded, plan still stale");
            check(tasks.getTaskById(c1) != null && count("SELECT COUNT(*) FROM schedule_items WHERE status='PLANNED'") == rowsBefore,
                    "saved task and the last good plan are kept");
            check(!afterFailure.shouldRetry(System.currentTimeMillis()), "the same failure is not retried right away");
            check(afterFailure.shouldRetry(System.currentTimeMillis() + ScheduleState.RETRY_COOLDOWN_MILLIS),
                    "but is retried after the cooldown");
            slots.deleteScheduleByTaskId(c1);
            tasks.deleteTask(c1);
            check(state().shouldRetry(System.currentTimeMillis()), "a new change allows an immediate retry");
            plan();
            check(!dirty() && state().lastError == null, "retry succeeds and clears the failure");

            // A change made after planning read the revision is not hidden by that older plan.
            long revision = state().revision;
            tasks.insertTask(new Task("Late change", "Work", 20, 3, 3, 0));
            db.beginTransaction();
            try { ScheduleState.markPlanned(db, revision, System.currentTimeMillis()); db.setTransactionSuccessful(); }
            finally { db.endTransaction(); }
            check(dirty(), "an older plan cannot clear a newer change");
            plan();
            check(!dirty(), "the next plan covers it");
            // Many quick changes: still one plan clears all of them.
            for (int i = 0; i < 20; i++) tasks.insertTask(new Task("Quick " + i, "Work", 10, 3, 3, 0));
            check(dirty(), "twenty quick changes"); plan();
            check(!dirty(), "one plan covers them");

            // Upgrade from V8: the table and triggers appear and the first launch plans once.
            try (SQLiteDatabase old = new SQLiteDatabase()) {
                old.setForeignKeyConstraintsEnabled(true);
                for (String line : Files.readAllLines(Paths.get("checks/fixtures/schema-v3.sql"))) old.execSQL(line);
                helper.onUpgrade(old, 3, 9);
                check(ScheduleState.read(old).dirty(), "upgraded database starts stale");
                long before = ScheduleState.read(old).revision;
                old.execSQL("INSERT INTO user_profile(wake_time,sleep_time,focus_duration,break_duration,daily_capacity) VALUES('07:00','23:00',25,5,240)");
                check(ScheduleState.read(old).revision == before + 1, "triggers work on the upgraded schema");
            }
        } finally { helper.close(); }
        System.out.println("PASS: " + checks + " stale-plan state assertions (P1-08) on real SQLite.");
    }
}
