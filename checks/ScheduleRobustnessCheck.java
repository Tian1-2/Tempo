import android.content.Context;
import com.tempo.app.database.*;
import com.tempo.app.model.*;
import com.tempo.app.repository.RepositoryProvider;
import com.tempo.app.scheduler.*;
import com.tempo.app.scheduler.ScheduleGenerator.Interval;
import java.text.SimpleDateFormat;
import java.util.*;

/**
 * Regression checks for the P0 scheduling failures in the code review: kept breaks against locked
 * slots (C3), locks that no longer fit the routine, a commitment or a deadline (C5), fragments from
 * the reserved block (C6) and focus lengths below the crumb size (C7). C4 is in IntegratedReleaseCheck.
 */
public final class ScheduleRobustnessCheck {
    private static final long MINUTE = 60000L;
    private static int checks;
    private static AppDatabaseHelper helper;
    private static TaskDao tasks;
    private static ScheduleDao slots;
    private static long today;

    private static void check(boolean value, String label) {
        if (!value) throw new AssertionError(label);
        checks++;
    }
    private static String date(long time) { return new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date(time)); }
    private static long day(int offset) {
        Calendar c = Calendar.getInstance(); c.setTimeInMillis(today); c.add(Calendar.DATE, offset); return c.getTimeInMillis();
    }
    private static UserProfile routine() {
        UserProfile p = new UserProfile(); p.setWakeTime("07:00"); p.setSleepTime("23:00"); p.setFocusDuration(30);
        p.setBreakDuration(5); p.setDailyCapacity(240); p.setPreferredStartTime("11:45"); return p;
    }
    private static void save(UserProfile p) { new UserProfileDao(helper).saveProfile(p); }
    private static int task(int minutes, long deadline) {
        return (int) tasks.insertTask(new Task("Robustness test", "Study", minutes, 3, 3, deadline));
    }
    private static int slot(int task, long start, int minutes, boolean locked, String status) {
        ScheduleItem s = new ScheduleItem(); s.setTaskId(task); s.setScheduledDate(date(start)); s.setStartTime(start);
        s.setEndTime(start + minutes * MINUTE); s.setManuallyEdited(locked); s.setStatus(status);
        return (int) slots.insertScheduleItem(s);
    }
    private static ScheduleItem byId(long when, int id) {
        for (ScheduleItem item : slots.getScheduleByDate(date(when))) if (item.getScheduleId() == id) return item;
        return null;
    }
    private static ScheduleGenerator.Result plan() {
        return new ScheduleService().generateRange(7, new DefaultScheduleConstraints());
    }
    private static void reset() {
        for (Task t : tasks.getTasksWithHistory()) tasks.deleteTask(t.getTaskId());
        save(routine());
    }

    /** C3: a slot finished at 10:30 and a lock right at 10:30; the break must not cause a conflict. */
    private static void breakBeforeLock() {
        reset();
        long tomorrow = day(1);
        int done = task(30, 0), next = task(120, 0);
        slot(done, tomorrow + 600 * MINUTE, 30, false, "COMPLETED");
        int locked = slot(next, tomorrow + 630 * MINUTE, 30, true, "PLANNED");
        plan();
        ScheduleItem kept = byId(tomorrow, locked);
        check(kept != null && kept.isManuallyEdited() && kept.getStartTime() == tomorrow + 630 * MINUTE,
                "back-to-back lock after a completed slot is kept and planning succeeds");
        for (ScheduleItem item : slots.getScheduleByDate(date(tomorrow))) {
            if (item.getScheduleId() == locked || !"PLANNED".equals(item.getStatus())) continue;
            check(item.getStartTime() >= tomorrow + 665 * MINUTE || item.getEndTime() <= tomorrow + 595 * MINUTE,
                    "new work keeps a break around the kept slots");
        }
    }

    /** C5: locks outside the waking day, on a new commitment or past a shortened deadline. */
    private static void staleLocks() {
        reset();
        long tomorrow = day(1);
        Calendar c = Calendar.getInstance(); c.setTimeInMillis(tomorrow);
        int weekday = c.get(Calendar.DAY_OF_WEEK) - 1;
        int early = task(120, 0), meeting = task(120, 0), due = task(120, tomorrow + 720 * MINUTE);
        int beforeWake = slot(early, tomorrow + 360 * MINUTE, 30, true, "PLANNED");    // 06:00, wake is 07:00
        int onCommitment = slot(meeting, tomorrow + 540 * MINUTE, 30, true, "PLANNED"); // 09:00
        int afterDeadline = slot(due, tomorrow + 780 * MINUTE, 30, true, "PLANNED");  // 13:00, due 12:00
        UserProfile p = routine(); p.setFixedBlocks(FixedBlocks.add("", weekday, 9 * 60, 10 * 60)); save(p);
        plan();
        for (int id : new int[]{beforeWake, onCommitment, afterDeadline}) {
            ScheduleItem item = byId(tomorrow, id);
            check(item == null || !item.isManuallyEdited(), "conflicting lock " + id + " is released");
        }
        for (ScheduleItem item : slots.getScheduleByDate(date(tomorrow))) {
            if (!"PLANNED".equals(item.getStatus())) continue;
            check(item.getStartTime() >= tomorrow + 420 * MINUTE, "nothing planned before wake-up");
            check(item.getEndTime() <= tomorrow + 540 * MINUTE || item.getStartTime() >= tomorrow + 600 * MINUTE,
                    "nothing planned on the weekly commitment");
            if (item.getTaskId() == due) check(item.getEndTime() <= tomorrow + 720 * MINUTE, "deadline respected");
        }
        check(plan() != null, "planning stays stable on the next run");
    }

    /** P2-R07: released locks leave a notice; soft limits (meals, daily time) only warn. */
    private static void constraintNotices() {
        reset();
        long tomorrow = day(1);
        int early = task(120, 0);
        slot(early, tomorrow + 360 * MINUTE, 30, true, "PLANNED"); // before wake-up: will be released
        plan();
        ScheduleState.Snapshot state = ScheduleState.read(helper.getWritableDatabase());
        check(state.notice != null && state.notice.contains("planned again"), "R07: a released lock is not silent: " + state.notice);
        slots.clearPlanNotice();
        check(ScheduleState.read(helper.getWritableDatabase()).notice == null, "R07: the notice is shown once");

        UserProfile p = routine(); p.setLunchTime("12:30"); p.setBreakfastTime("08:00"); p.setDinnerTime("18:30"); p.setDailyCapacity(60);
        java.util.List<ScheduleItem> day = new java.util.ArrayList<>();
        ScheduleItem edited = new ScheduleItem(); edited.setScheduleId(99); edited.setStatus("PLANNED"); edited.setManuallyEdited(true);
        String meal = com.tempo.app.planning.ScheduleEditRules.softWarning(p, day, edited, tomorrow + 735 * MINUTE, tomorrow + 765 * MINUTE, tomorrow);
        check(meal != null && meal.contains("lunch"), "R07: covering lunch asks first");
        check(com.tempo.app.planning.ScheduleEditRules.softWarning(p, day, edited, tomorrow + 600 * MINUTE, tomorrow + 630 * MINUTE, tomorrow) == null,
                "R07: an ordinary slot asks nothing");
        ScheduleItem other = new ScheduleItem(); other.setScheduleId(7); other.setStatus("PLANNED"); other.setManuallyEdited(true);
        other.setStartTime(tomorrow + 900 * MINUTE); other.setEndTime(tomorrow + 945 * MINUTE); day.add(other);
        String capacity = com.tempo.app.planning.ScheduleEditRules.softWarning(p, day, edited, tomorrow + 600 * MINUTE, tomorrow + 630 * MINUTE, tomorrow);
        check(capacity != null && capacity.contains("75 min"), "R07: more locked time than the daily limit asks first: " + capacity);
    }

    /** P3-R20: the largest allowed estimate, and larger legacy values, plan quickly and report the rest. */
    private static void hugeTasks() {
        for (int minutes : new int[]{10_080, 1_000_000}) {
            reset();
            int id = task(minutes, 0);
            long started = System.nanoTime();
            ScheduleGenerator.Result r = plan();
            long millis = (System.nanoTime() - started) / 1_000_000L;
            int missing = 0; for (ScheduleGenerator.UnscheduledTask u : r.unscheduledTasks) if (u.taskId == id) missing += u.remainingMinutes;
            int planned = 0;
            for (int i = 0; i < 8; i++) for (ScheduleItem item : slots.getScheduleByDate(date(day(i))))
                if (item.getTaskId() == id && "PLANNED".equals(item.getStatus()) && item.getEndTime() > System.currentTimeMillis())
                    planned += (item.getEndTime() - Math.max(item.getStartTime(), System.currentTimeMillis())) / MINUTE;
            check(millis < 60_000 && planned + missing == minutes && planned <= 7 * 240,
                    "R20: " + minutes + " min plans within the daily limits and reports the rest (" + planned + " + " + missing + ", " + millis + " ms)");
        }
    }

    /** C5: a manual edit outside wake-up and bedtime is rejected up front. */
    private static void editOutsideRoutine() {
        reset();
        long tomorrow = day(1);
        int id = task(120, 0);
        int s = slot(id, tomorrow + 600 * MINUTE, 30, false, "PLANNED");
        try {
            slots.updatePlannedTime(s, date(tomorrow), tomorrow + 300 * MINUTE, tomorrow + 330 * MINUTE);
            throw new AssertionError("expected routine conflict");
        } catch (IllegalArgumentException e) { check(e.getMessage().contains("wake-up"), "edit before wake-up rejected"); }
        try {
            slots.updatePlannedTime(s, date(tomorrow), tomorrow + 1410 * MINUTE, tomorrow + 1440 * MINUTE);
            throw new AssertionError("expected routine conflict");
        } catch (IllegalArgumentException e) { check(e.getMessage().contains("bedtime"), "edit ending at 24:00 rejected"); }
        check(slots.updatePlannedTime(s, date(tomorrow), tomorrow + 480 * MINUTE, tomorrow + 510 * MINUTE) == 1,
                "edit inside the routine still saves");
    }

    private static ScheduleGenerator.Result generate(int minutes, int focus, int breakMinutes, int capacity, Interval... windows) {
        long base = 1_000_000L * MINUTE;
        return new ScheduleGenerator().generate(new ScheduleGenerator.Request(new Interval(base, base + 1440 * MINUTE), base,
                Collections.singletonList(new ScheduleGenerator.Task(1, minutes, null, 3, 2)), Arrays.asList(windows),
                new ArrayList<>(), new ArrayList<>(), new ArrayList<>(), focus, breakMinutes, capacity));
    }
    private static Interval at(int fromMinute, int toMinute) {
        long base = 1_000_000L * MINUTE;
        return new Interval(base + fromMinute * MINUTE, base + toMinute * MINUTE);
    }
    private static int total(ScheduleGenerator.Result r) {
        int sum = 0; for (ScheduleGenerator.Session s : r.sessions) sum += (s.interval.end - s.interval.start) / MINUTE; return sum;
    }

    /** C6: the review's counter-examples; no piece under 10 minutes and the later window is used. */
    private static void noFragments() {
        for (int minutes : new int[]{26, 34, 61}) for (int cap : new int[]{25, 60, 240}) {
            ScheduleGenerator.Result r = generate(minutes, 25, 5, cap, at(540, 565), at(600, 720));
            for (ScheduleGenerator.Session s : r.sessions) {
                long length = (s.interval.end - s.interval.start) / MINUTE;
                check(length >= ScheduleGenerator.MIN_SESSION_MINUTES, minutes + "/" + cap + ": no piece below 10 min (" + length + ")");
            }
            // P1-01: a 1–9 minute spill past today's limit is rebalanced into a 10-minute piece for a
            // later day; otherwise today's limit is used in full. Nothing is lost either way.
            int expected = Math.min(minutes, cap), spill = minutes - expected;
            if (spill > 0 && spill < 10 && expected - (10 - spill) >= 10) expected -= 10 - spill;
            check(total(r) == expected, minutes + "/" + cap + ": planned " + total(r) + " of " + expected + " min");
            int missing = 0; for (ScheduleGenerator.UnscheduledTask u : r.unscheduledTasks) missing += u.remainingMinutes;
            check(total(r) + missing == minutes, minutes + "/" + cap + ": planned + unscheduled = whole task");
        }
    }

    /** C7: focus lengths of 1–4 minutes still plan work. */
    private static void shortFocus() {
        for (int focus = 1; focus <= 4; focus++) {
            ScheduleGenerator.Result r = generate(30, focus, 1, 240, at(540, 1020));
            check(total(r) == 30, "focus " + focus + " min plans all 30 min");
            check(r.unscheduledTasks.isEmpty(), "focus " + focus + " leaves nothing unplanned");
        }
    }

    public static void main(String[] args) throws Exception {
        int hour = Calendar.getInstance(TimeZone.getTimeZone("UTC")).get(Calendar.HOUR_OF_DAY);
        TimeZone.setDefault(new SimpleTimeZone((6 - hour) * 3600000, "TestMorning"));
        RepositoryProvider.init(new Context());
        helper = RepositoryProvider.getDatabaseHelper(); tasks = new TaskDao(helper); slots = new ScheduleDao(helper);
        Calendar c = Calendar.getInstance(); c.set(Calendar.HOUR_OF_DAY, 0); c.set(Calendar.MINUTE, 0); c.set(Calendar.SECOND, 0); c.set(Calendar.MILLISECOND, 0);
        today = c.getTimeInMillis();
        try { breakBeforeLock(); staleLocks(); editOutsideRoutine(); noFragments(); shortFocus(); constraintNotices(); hugeTasks(); }
        finally { helper.close(); }
        System.out.println("PASS: " + checks + " scheduling robustness assertions (C3–C7) on real SQLite.");
    }
}
