import android.content.ContentValues;
import android.content.Context;
import android.database.sqlite.SQLiteDatabase;
import com.tempo.app.database.*;
import com.tempo.app.learning.LearningStore;
import com.tempo.app.model.*;
import com.tempo.app.repository.RepositoryProvider;
import com.tempo.app.scheduler.*;
import java.text.SimpleDateFormat;
import java.util.*;

/**
 * Bug 02: the rolling week follows the local day even when no data changed. The last successful
 * plan records its local day; on another day a light refresh moves yesterday's leftover work
 * forward, keeps upcoming automatic slots and manual locks, extends the week by a day, and records
 * the new day only when it succeeds. Within the same day nothing is re-planned.
 */
public final class DailyRefreshCheck {
    private static final long MINUTE = 60000L, DAY = 24 * 60 * MINUTE;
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
    private static void reset(int capacity) {
        for (Task t : tasks.getTasksWithHistory()) { slots.deleteScheduleByTaskId(t.getTaskId()); tasks.deleteTask(t.getTaskId()); }
        UserProfile p = new UserProfile(); p.setWakeTime("07:00"); p.setSleepTime("23:30"); p.setFocusDuration(30);
        p.setBreakDuration(5); p.setDailyCapacity(capacity); p.setPreferredStartTime("09:00");
        new UserProfileDao(helper).saveProfile(p);
    }
    private static int task(String title, int minutes) { return (int) tasks.insertTask(new Task(title, "Study", minutes, 3, 3, 0)); }
    private static int slot(int task, long start, int minutes, boolean manual) {
        ScheduleItem s = new ScheduleItem(); s.setTaskId(task); s.setScheduledDate(date(start)); s.setStartTime(start);
        s.setEndTime(start + minutes * MINUTE); s.setManuallyEdited(manual); s.setStatus("PLANNED");
        return (int) slots.insertScheduleItem(s);
    }
    private static ScheduleItem row(int scheduleId) {
        for (int i = -1; i < ScheduleService.HORIZON_DAYS; i++) for (ScheduleItem item : slots.getScheduleByDate(date(day(i))))
            if (item.getScheduleId() == scheduleId) return item;
        return null;
    }
    private static int outstanding(int taskId) {
        long now = System.currentTimeMillis(); int total = 0;
        for (int i = 0; i < ScheduleService.HORIZON_DAYS; i++) for (ScheduleItem item : slots.getScheduleByDate(date(day(i))))
            if (item.getTaskId() == taskId && "PLANNED".equals(item.getStatus()) && item.getEndTime() > now)
                total += (item.getEndTime() - Math.max(item.getStartTime(), now)) / MINUTE;
        return total;
    }
    private static boolean plannedOn(int taskId, int offset) {
        for (ScheduleItem item : slots.getScheduleByDate(date(day(offset))))
            if (item.getTaskId() == taskId && "PLANNED".equals(item.getStatus())) return true;
        return false;
    }
    private static Set<String> upcoming() {
        long now = System.currentTimeMillis(); Set<String> out = new TreeSet<>();
        for (int i = 0; i < ScheduleService.HORIZON_DAYS; i++) for (ScheduleItem item : slots.getScheduleByDate(date(day(i))))
            if ("PLANNED".equals(item.getStatus()) && item.getStartTime() > now)
                out.add(item.getScheduleId() + ":" + item.getStartTime() + "-" + item.getEndTime());
        return out;
    }
    /** The plan as it was saved yesterday: same revision, yesterday's local day. */
    private static void lastPlannedYesterday() {
        ContentValues v = new ContentValues(); v.put("planned_day", date(day(-1)));
        db.update("schedule_state", v, "id = 1", null);
    }
    /** What AutoScheduler.ensureFresh does on Home start / resume (without the Android executor). */
    private static boolean ensureFresh() {
        long now = System.currentTimeMillis();
        ScheduleState.Snapshot s = state();
        ScheduleService service = new ScheduleService();
        try {
            if (s.shouldRetry(now)) service.planAll(false, new DefaultScheduleConstraints());
            else if (s.needsDailyRefresh(now)) service.planAll(true, new DefaultScheduleConstraints());
            else return false;
        } catch (RuntimeException e) {
            ScheduleState.markFailed(db, service.attemptedRevision, "Auto-scheduling failed: " + e.getMessage(), now);
        }
        return true;
    }

    /** The day of a successful plan is recorded; a failed attempt never records it. */
    private static void stateDay() {
        reset(240);
        task("Any", 30);
        long now = System.currentTimeMillis();
        new ScheduleService().generateRange(ScheduleService.HORIZON_DAYS, new DefaultScheduleConstraints());
        ScheduleState.Snapshot s = state();
        check(date(now).equals(s.plannedDay) && ScheduleState.localDay(now).equals(s.plannedDay), "plan records today's local day");
        check(!s.needsDailyRefresh(now), "same day: no refresh");
        check(s.needsDailyRefresh(now + DAY), "next day: refresh needed without any data change");
        check(!s.dirty(), "the revision alone does not show the day change");
        ScheduleState.markFailed(db, s.revision, "Auto-scheduling failed: test", now + DAY);
        ScheduleState.Snapshot failed = state();
        check(date(now).equals(failed.plannedDay), "a failed attempt keeps the last successful day");
        check(!failed.needsDailyRefresh(now + DAY + MINUTE), "a failed daily refresh waits for the cooldown");
        check(failed.needsDailyRefresh(now + DAY + ScheduleState.RETRY_COOLDOWN_MILLIS), "then it is retried");
    }

    /** Opening Home ten times on the same day re-plans nothing and moves nothing. */
    private static void sameDay() {
        reset(240);
        int a = task("Steady", 90), b = task("Second", 60);
        ensureFresh();
        Set<String> first = upcoming();
        long revision = state().revision;
        int runs = 0;
        for (int i = 0; i < 10; i++) if (ensureFresh()) runs++;
        check(runs == 0, "ten same-day openings start no plan");
        check(first.equals(upcoming()) && state().revision == revision, "slots and state unchanged");
        check(outstanding(a) == 90 && outstanding(b) == 60, "work still fully planned");
    }

    /** Yesterday's missed work moves forward; kept slots and locks stay; the week reaches day 6. */
    private static void nextDay() {
        reset(30); // 30 min a day makes the seventh day visible
        int weekly = task("Weekly", 210), done = task("Finished", 30), locked = task("Locked", 60);
        long y = day(-1);
        int missed = slot(weekly, y + 600 * MINUTE, 30, false);            // planned yesterday, never done
        List<Integer> kept = new ArrayList<>();
        kept.add(slot(weekly, day(0) + 16 * 60 * MINUTE, 30, false));      // today, still ahead
        for (int i = 1; i <= 5; i++) kept.add(slot(weekly, day(i) + 600 * MINUTE, 30, false));
        int doneSlot = slot(done, y + 700 * MINUTE, 30, false);
        int lockId = slot(locked, day(3) + 18 * 60 * MINUTE, 60, true);
        learning.prepare(done, System.currentTimeMillis());
        learning.save("done-yesterday", done, 30, 3, true, null, System.currentTimeMillis());
        // Yesterday's successful plan covered these rows; nothing changed since.
        db.beginTransaction();
        try { ScheduleState.markPlanned(db, state().revision, System.currentTimeMillis()); db.setTransactionSuccessful(); }
        finally { db.endTransaction(); }
        lastPlannedYesterday();
        check(!state().dirty() && state().needsDailyRefresh(System.currentTimeMillis()), "day change detected with no data change");
        check(!plannedOn(weekly, 6), "the old week did not reach day 6");

        check(ensureFresh(), "Home start runs the daily refresh");
        ScheduleState.Snapshot after = state();
        check(date(System.currentTimeMillis()).equals(after.plannedDay) && !after.dirty() && after.lastError == null,
                "refresh succeeded and recorded today");
        check(outstanding(weekly) == 210, "yesterday's 30 min moved forward, nothing lost or doubled (" + outstanding(weekly) + ")");
        check(plannedOn(weekly, 6), "the rolling week now includes day 6");
        for (int id : kept) {
            ScheduleItem item = row(id);
            check(item != null && "PLANNED".equals(item.getStatus()) && !item.isManuallyEdited(), "upcoming automatic slot kept in place");
        }
        ScheduleItem lock = row(lockId);
        check(lock != null && lock.isManuallyEdited() && lock.getStartTime() == day(3) + 18 * 60 * MINUTE
                && lock.getEndTime() == day(3) + 19 * 60 * MINUTE, "manual lock unchanged");
        check(outstanding(locked) == 60, "locked task's remaining work planned once");
        check(row(missed) != null, "yesterday's plan row is kept as history");
        check(outstanding(done) == 0 && row(doneSlot) != null, "completed work is not planned again, its row kept");

        int runs = 0;
        for (int i = 0; i < 10; i++) if (ensureFresh()) runs++;
        check(runs == 0, "after the refresh the same day plans nothing more");
    }

    /** A failed daily refresh leaves the day unrecorded and the saved plan as it was. */
    private static void failedRefresh() {
        reset(240);
        int a = task("Clash A", 60), b = task("Clash B", 60);
        slot(a, day(2) + 600 * MINUTE, 60, true);
        slot(b, day(2) + 630 * MINUTE, 60, true); // overlapping locks make any plan fail
        db.beginTransaction();
        try { ScheduleState.markPlanned(db, state().revision, System.currentTimeMillis()); db.setTransactionSuccessful(); }
        finally { db.endTransaction(); }
        lastPlannedYesterday();
        Set<String> before = upcoming();
        check(ensureFresh(), "refresh attempted");
        ScheduleState.Snapshot s = state();
        check(date(day(-1)).equals(s.plannedDay) && s.lastError != null, "failure recorded, today not marked as planned");
        check(before.equals(upcoming()), "saved slots unchanged");
        check(!ensureFresh(), "not retried immediately");
        check(s.needsDailyRefresh(System.currentTimeMillis() + ScheduleState.RETRY_COOLDOWN_MILLIS), "retried after the cooldown");
    }

    public static void main(String[] args) throws Exception {
        // An afternoon local clock: the morning is in the past and there is time left today.
        int hour = Calendar.getInstance(TimeZone.getTimeZone("UTC")).get(Calendar.HOUR_OF_DAY);
        TimeZone.setDefault(new SimpleTimeZone((14 - hour) * 3600000, "TestAfternoon"));
        RepositoryProvider.init(new Context());
        helper = RepositoryProvider.getDatabaseHelper(); db = helper.getWritableDatabase();
        tasks = new TaskDao(helper); slots = new ScheduleDao(helper); learning = new LearningStore(helper);
        Calendar c = Calendar.getInstance(); c.set(Calendar.HOUR_OF_DAY, 0); c.set(Calendar.MINUTE, 0); c.set(Calendar.SECOND, 0); c.set(Calendar.MILLISECOND, 0);
        today = c.getTimeInMillis();
        try { stateDay(); sameDay(); nextDay(); failedRefresh(); }
        finally { helper.close(); }
        System.out.println("PASS: " + checks + " daily rolling refresh assertions (Bug 02) on real SQLite.");
    }
}
