import android.content.Context;
import com.tempo.app.database.*;
import com.tempo.app.learning.LearningStore;
import com.tempo.app.model.*;
import com.tempo.app.repository.RepositoryProvider;
import com.tempo.app.scheduler.*;
import java.text.SimpleDateFormat;
import java.util.*;

/**
 * P1-01: work left over when a day's limit cuts a task must never disappear. For every pending
 * task, after a seven-day plan: remaining work = outstanding planned minutes + reported unscheduled
 * minutes, with no piece counted twice. Runs the production service against SQLite.
 */
public final class CrossDayPlanningCheck {
    private static final long MINUTE = 60000L;
    private static int checks;
    private static AppDatabaseHelper helper;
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
    private static void routine(int capacity) {
        UserProfile p = new UserProfile(); p.setWakeTime("07:00"); p.setSleepTime("23:00"); p.setFocusDuration(25);
        p.setBreakDuration(5); p.setDailyCapacity(capacity); p.setPreferredStartTime("09:00");
        new UserProfileDao(helper).saveProfile(p);
    }
    private static int task(int minutes, long deadline) {
        return (int) tasks.insertTask(new Task("Cross-day " + minutes, "Study", minutes, 3, 3, deadline));
    }
    private static void reset(int capacity) {
        for (Task t : tasks.getTasksWithHistory()) tasks.deleteTask(t.getTaskId());
        routine(capacity);
    }
    private static ScheduleGenerator.Result plan() {
        return new ScheduleService().generateRange(ScheduleService.HORIZON_DAYS, new DefaultScheduleConstraints());
    }
    /** Planned minutes still ahead (the part of a slot that has not passed yet). */
    private static int outstanding(int taskId, long now) {
        int total = 0;
        for (int i = 0; i < ScheduleService.HORIZON_DAYS + 1; i++) {
            for (ScheduleItem item : slots.getScheduleByDate(date(day(i)))) {
                if (item.getTaskId() != taskId || !"PLANNED".equals(item.getStatus()) || item.getEndTime() <= now) continue;
                total += (item.getEndTime() - Math.max(item.getStartTime(), now)) / MINUTE;
            }
        }
        return total;
    }
    private static int unscheduled(ScheduleGenerator.Result result, int taskId) {
        int total = 0;
        for (ScheduleGenerator.UnscheduledTask u : result.unscheduledTasks) if (u.taskId == taskId) total += u.remainingMinutes;
        return total;
    }
    private static int shortestPiece(int taskId) {
        int shortest = Integer.MAX_VALUE;
        for (int i = 0; i < ScheduleService.HORIZON_DAYS; i++) for (ScheduleItem item : slots.getScheduleByDate(date(day(i)))) {
            if (item.getTaskId() == taskId && "PLANNED".equals(item.getStatus()))
                shortest = Math.min(shortest, (int) ((item.getEndTime() - item.getStartTime()) / MINUTE));
        }
        return shortest;
    }
    /** The invariant for every pending task; returns the result for further checks. */
    private static ScheduleGenerator.Result planAndBalance(String label) {
        ScheduleGenerator.Result result = plan();
        long now = System.currentTimeMillis();
        List<Task> pending = tasks.getPendingTasks();
        Map<Integer, Integer> remaining = learning.remaining(pending, 25);
        for (Task t : pending) {
            int left = remaining.get(t.getTaskId()), planned = outstanding(t.getTaskId(), now), missing = unscheduled(result, t.getTaskId());
            check(left == planned + missing, label + ": task " + t.getTitle() + " remaining " + left
                    + " = planned " + planned + " + unscheduled " + missing);
        }
        return result;
    }

    /** 34 and 31 minutes against a 25-minute day, and every 1–9 minute spill in between. */
    private static void spills() {
        for (int minutes = 26; minutes <= 34; minutes++) {
            reset(25);
            int id = task(minutes, 0);
            ScheduleGenerator.Result result = planAndBalance(minutes + " min / 25 min day");
            check(unscheduled(result, id) == 0, minutes + " min fits in two days, nothing reported missing");
            check(outstanding(id, System.currentTimeMillis()) == minutes, minutes + " min all planned");
            check(shortestPiece(id) >= ScheduleGenerator.MIN_SESSION_MINUTES,
                    minutes + " min: the next day gets a useful piece, not a crumb (" + shortestPiece(id) + ")");
        }
    }

    private static void manyTasksAndDays() {
        reset(60);
        task(100, 0); task(70, 0); task(45, 0); task(33, 0); task(12, 0);
        ScheduleGenerator.Result result = planAndBalance("five tasks / 60 min days");
        check(result.unscheduledTasks.isEmpty(), "260 min fits into seven 60-min days");
        planAndBalance("five tasks, planned again");
        planAndBalance("five tasks, planned a third time");
    }

    private static void seventhDayStillShort() {
        reset(60);
        int id = task(500, 0);
        ScheduleGenerator.Result result = planAndBalance("500 min / 7 x 60 min");
        check(outstanding(id, System.currentTimeMillis()) + unscheduled(result, id) == 500, "no minute of a long task vanishes");
        check(unscheduled(result, id) >= 500 - 7 * 60, "work beyond the seventh day is reported (" + unscheduled(result, id) + ")");
    }

    private static void withManualLock() {
        reset(25);
        int id = task(40, 0);
        ScheduleItem locked = new ScheduleItem(); locked.setTaskId(id); locked.setScheduledDate(date(day(1)));
        locked.setStartTime(day(1) + 600 * MINUTE); locked.setEndTime(day(1) + 615 * MINUTE);
        locked.setManuallyEdited(true); locked.setStatus("PLANNED");
        slots.insertScheduleItem(locked);
        planAndBalance("40 min with a 15-min lock");
        check(outstanding(id, System.currentTimeMillis()) == 40, "lock counted once, rest planned around it");
    }

    private static void deadlineTooEarly() {
        reset(60);
        int id = task(150, day(1) + 600 * MINUTE); // due tomorrow 10:00
        ScheduleGenerator.Result result = planAndBalance("150 min due tomorrow 10:00");
        check(unscheduled(result, id) > 0, "work that cannot fit before the deadline is reported");
        boolean deadlineReason = false;
        for (ScheduleGenerator.UnscheduledTask u : result.unscheduledTasks) if (u.taskId == id) deadlineReason |= u.reason == ScheduleGenerator.Reason.DEADLINE;
        check(deadlineReason, "reported with the deadline reason");
    }

    public static void main(String[] args) throws Exception {
        int hour = Calendar.getInstance(TimeZone.getTimeZone("UTC")).get(Calendar.HOUR_OF_DAY);
        TimeZone.setDefault(new SimpleTimeZone((6 - hour) * 3600000, "TestMorning"));
        RepositoryProvider.init(new Context());
        helper = RepositoryProvider.getDatabaseHelper(); tasks = new TaskDao(helper); slots = new ScheduleDao(helper);
        learning = new LearningStore(helper);
        Calendar c = Calendar.getInstance(); c.set(Calendar.HOUR_OF_DAY, 0); c.set(Calendar.MINUTE, 0); c.set(Calendar.SECOND, 0); c.set(Calendar.MILLISECOND, 0);
        today = c.getTimeInMillis();
        try { spills(); manyTasksAndDays(); seventhDayStillShort(); withManualLock(); deadlineTooEarly(); }
        finally { helper.close(); }
        System.out.println("PASS: " + checks + " cross-day remaining-work assertions (P1-01) on real SQLite.");
    }
}
