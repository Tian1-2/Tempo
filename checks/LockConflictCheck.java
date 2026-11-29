import android.content.Context;
import android.database.Cursor;
import com.tempo.app.database.*;
import com.tempo.app.learning.LearningStore;
import com.tempo.app.model.*;
import com.tempo.app.repository.RepositoryProvider;
import com.tempo.app.scheduler.*;
import java.text.SimpleDateFormat;
import java.util.*;

/**
 * Bug 01: slots placed by hand that reserve more time than a task still needs (after partial
 * feedback, a lower estimate or remaining time, a corrected record or a learned prediction) must not
 * block the seven-day plan. The slots stay where the user put them, remaining work is not raised,
 * the conflict is reported per task, other tasks still plan, and the user can shorten the slots.
 */
public final class LockConflictCheck {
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
    private static void reset() {
        for (Task t : tasks.getTasksWithHistory()) { slots.deleteScheduleByTaskId(t.getTaskId()); tasks.deleteTask(t.getTaskId()); }
        UserProfile p = new UserProfile(); p.setWakeTime("07:00"); p.setSleepTime("23:30"); p.setFocusDuration(25);
        p.setBreakDuration(5); p.setDailyCapacity(240); p.setPreferredStartTime("09:00");
        new UserProfileDao(helper).saveProfile(p);
    }
    private static int task(String title, int minutes) { return (int) tasks.insertTask(new Task(title, "Study", minutes, 3, 3, 0)); }
    private static int lock(int task, long start, int minutes) {
        ScheduleItem s = new ScheduleItem(); s.setTaskId(task); s.setScheduledDate(date(start)); s.setStartTime(start);
        s.setEndTime(start + minutes * MINUTE); s.setManuallyEdited(true); s.setStatus("PLANNED");
        return (int) slots.insertScheduleItem(s);
    }
    private static ScheduleGenerator.Result plan(boolean light) {
        return new ScheduleService().generateRange(ScheduleService.HORIZON_DAYS, new DefaultScheduleConstraints(), light);
    }
    private static ScheduleItem row(int scheduleId) {
        for (int i = -1; i < ScheduleService.HORIZON_DAYS; i++) for (ScheduleItem item : slots.getScheduleByDate(date(day(i))))
            if (item.getScheduleId() == scheduleId) return item;
        return null;
    }
    private static List<ScheduleItem> future(int taskId, boolean manual) {
        long now = System.currentTimeMillis(); List<ScheduleItem> out = new ArrayList<>();
        for (int i = 0; i < ScheduleService.HORIZON_DAYS; i++) for (ScheduleItem item : slots.getScheduleByDate(date(day(i))))
            if (item.getTaskId() == taskId && "PLANNED".equals(item.getStatus()) && item.getEndTime() > now
                    && item.isManuallyEdited() == manual) out.add(item);
        return out;
    }
    private static int outstanding(int taskId) {
        long now = System.currentTimeMillis(); int total = 0;
        for (boolean manual : new boolean[]{true, false}) for (ScheduleItem item : future(taskId, manual))
            total += (item.getEndTime() - Math.max(item.getStartTime(), now)) / MINUTE;
        return total;
    }
    private static ScheduleService.LockConflict conflict(int taskId) {
        for (ScheduleService.LockConflict c : ScheduleService.lockConflicts(System.currentTimeMillis())) if (c.taskId == taskId) return c;
        return null;
    }
    private static String describe(int taskId) {
        StringBuilder out = new StringBuilder("now=" + System.currentTimeMillis() / 1000 % 86400);
        for (int i = -1; i < ScheduleService.HORIZON_DAYS; i++) for (ScheduleItem item : slots.getScheduleByDate(date(day(i))))
            if (item.getTaskId() == taskId) out.append(" ").append(item.getStatus()).append(item.isManuallyEdited() ? "*" : "")
                    .append("@").append(item.getStartTime() / 1000 % 86400).append("-").append(item.getEndTime() / 1000 % 86400);
        return out.toString();
    }
    private static int remaining(int taskId) { return learning.editContext(taskId).remaining; }
    private static int feedbackRows(int taskId) {
        try (Cursor c = helper.getReadableDatabase().rawQuery("SELECT COUNT(*) FROM task_feedback WHERE task_id=?",
                new String[]{String.valueOf(taskId)})) { c.moveToFirst(); return c.getInt(0); }
    }
    private static boolean dirty() { return ScheduleState.read(helper.getReadableDatabase()).dirty(); }
    private static LearningStore.Saved feedback(int taskId, String token, int minutes, boolean complete, Integer left) {
        long now = System.currentTimeMillis();
        learning.prepare(taskId, now);
        return learning.save(token, taskId, minutes, 3, complete, left, now);
    }

    /** 60 min task, 25 min locked ahead, 45 min recorded and still in progress: 15 min left. */
    private static void partialFeedback() {
        reset();
        int a = task("Essay", 60), b = task("Reading", 30), c = task("Slides", 45);
        long lockStart = day(2) + 600 * MINUTE;
        int lockId = lock(a, lockStart, 25);
        int fitting = lock(c, day(3) + 600 * MINUTE, 45); // exactly what c needs: no conflict
        plan(false);
        feedback(a, "partial-1", 45, false, null);
        check(remaining(a) == 15, "60 − 45 leaves 15 min (" + remaining(a) + ")");
        ScheduleGenerator.Result result;
        try { result = plan(false); } catch (IllegalArgumentException blocked) { throw new AssertionError("over-lock blocked the week: " + blocked.getMessage()); }
        check(result != null && !dirty(), "the full plan succeeds and is recorded");
        try { plan(true); } catch (IllegalArgumentException blocked) { throw new AssertionError("light refresh blocked: " + blocked.getMessage()); }
        check(true, "the light refresh succeeds too");
        ScheduleService.LockConflict found = conflict(a);
        check(found != null && found.lockedMinutes == 25 && found.remainingMinutes == 15, "the task is marked as over-locked");
        check(conflict(b) == null && conflict(c) == null, "only that task is marked");
        ScheduleItem kept = row(lockId);
        check(kept != null && kept.isManuallyEdited() && "PLANNED".equals(kept.getStatus()) && kept.getStartTime() == lockStart
                && kept.getEndTime() == lockStart + 25 * MINUTE, "the slot keeps the user's place and length");
        check(future(a, false).isEmpty(), "no automatic time is added to the over-locked task");
        check(remaining(a) == 15, "remaining work is not raised to fit the lock");
        check(feedbackRows(a) == 1, "saved feedback is kept");
        check(outstanding(b) == 30, "another task still gets all its time");
        ScheduleItem fit = row(fitting);
        check(fit != null && fit.isManuallyEdited() && outstanding(c) == 45 && future(c, false).isEmpty(), "a fitting lock stays as before");

        // Keep for now: planning again keeps both the slot and the marker.
        plan(false);
        check(conflict(a) != null && row(lockId).getEndTime() == lockStart + 25 * MINUTE, "conflict kept until resolved");

        // The user confirms: the slot is shortened to 15 min at the same start.
        check(slots.trimExcessLocks(a) == 1, "one slot shortened");
        ScheduleItem trimmed = row(lockId);
        check(trimmed.isManuallyEdited() && trimmed.getStartTime() == lockStart && trimmed.getEndTime() == lockStart + 15 * MINUTE,
                "shortened to the remaining 15 min, start unchanged");
        check(dirty(), "the shortened slot asks for a new plan");
        plan(false);
        check(!dirty() && conflict(a) == null, "conflict resolved and the plan is current");
        check(outstanding(a) == 15 && outstanding(b) == 30 && remaining(a) == 15, "plan matches the remaining work");
        check(feedbackRows(a) == 1, "feedback still kept");
    }

    /** Lowering the estimate of a task not started yet below its locked time. */
    private static void estimateLowered() {
        reset();
        int a = task("Lab", 60), b = task("Notes", 40);
        int lockId = lock(a, day(2) + 600 * MINUTE, 50);
        plan(false);
        Task edited = tasks.getTaskById(a); edited.setEstimatedDuration(30);
        learning.updateTask(edited, null, System.currentTimeMillis());
        plan(false);
        ScheduleService.LockConflict found = conflict(a);
        check(found != null && found.lockedMinutes == 50 && found.remainingMinutes == 30, "lower estimate is marked, not failed");
        check(row(lockId).getEndTime() - row(lockId).getStartTime() == 50 * MINUTE, "slot untouched until confirmed");
        check(outstanding(b) == 40, "other task planned");
    }

    /** Remaining time set below two locked slots: the first is kept, the second released (not deleted). */
    private static void remainingLowered() {
        reset();
        int a = task("Project", 60), b = task("Review", 30);
        int first = lock(a, day(2) + 600 * MINUTE, 20), second = lock(a, day(3) + 600 * MINUTE, 20);
        plan(false);
        feedback(a, "remaining-1", 10, false, 20);
        check(remaining(a) == 20, "remaining set to 20 min");
        plan(false);
        ScheduleService.LockConflict found = conflict(a);
        check(found != null && found.lockedMinutes == 40 && found.remainingMinutes == 20, "40 locked vs 20 left is marked");
        check(outstanding(b) == 30, "other task planned");
        check(slots.trimExcessLocks(a) == 1, "only the excess slot changes");
        check(row(first).isManuallyEdited() && "PLANNED".equals(row(first).getStatus())
                && row(first).getEndTime() - row(first).getStartTime() == 20 * MINUTE, "earliest slot kept whole");
        check(row(second) != null && "CANCELLED".equals(row(second).getStatus()), "the later slot is released as a cancelled row");
        plan(false);
        check(conflict(a) == null && outstanding(a) == 20 && remaining(a) == 20 && !dirty(), "resolved and planned");
    }

    /** Correcting a recorded session moves the remaining plan both ways. */
    private static void historyCorrected() {
        reset();
        int a = task("Thesis", 60);
        int lockId = lock(a, day(2) + 600 * MINUTE, 30);
        LearningStore.Saved saved = feedback(a, "history-1", 20, false, null);
        plan(false);
        check(conflict(a) == null && outstanding(a) == 40, "40 min left: 30 locked + 10 automatic");
        learning.correctRecord(saved.feedbackId, 0, 40, 3, System.currentTimeMillis());
        check(remaining(a) == 20, "corrected record leaves 20 min");
        plan(false);
        check(conflict(a) != null && conflict(a).remainingMinutes == 20, "correction marked as conflict, plan not failed");
        check(future(a, false).isEmpty() && row(lockId).isManuallyEdited(), "no automatic time, lock kept");
        learning.correctRecord(saved.feedbackId, 1, 20, 3, System.currentTimeMillis());
        plan(false);
        check(conflict(a) == null && outstanding(a) == 40, "correcting back restores the remaining plan");
    }

    /** A completed task releases its future slots, manual ones included. */
    private static void completed() {
        reset();
        int a = task("Done soon", 60), b = task("Other", 30);
        int lockId = lock(a, day(2) + 600 * MINUTE, 25);
        plan(false);
        feedback(a, "complete-1", 45, true, null);
        plan(false);
        check("CANCELLED".equals(row(lockId).getStatus()), "the locked slot is released");
        check(outstanding(a) == 0 && conflict(a) == null && feedbackRows(a) == 1, "nothing planned, feedback kept");
        // Duration learning re-predicts the other Study task from this completion; it is planned in full.
        check(outstanding(b) == remaining(b) && remaining(b) > 0, "other task planned (" + outstanding(b) + ", " + describe(b) + ")");
    }

    /** Without any conflict the plan is the same as before. */
    private static void noConflict() {
        reset();
        int a = task("Normal", 60), b = task("Second", 45);
        int lockId = lock(a, day(2) + 600 * MINUTE, 25);
        plan(false);
        List<String> before = new ArrayList<>();
        for (int id : new int[]{a, b}) for (ScheduleItem s : future(id, false)) before.add(id + "@" + s.getStartTime() + "-" + s.getEndTime());
        plan(false);
        List<String> after = new ArrayList<>();
        for (int id : new int[]{a, b}) for (ScheduleItem s : future(id, false)) after.add(id + "@" + s.getStartTime() + "-" + s.getEndTime());
        check(ScheduleService.lockConflicts(System.currentTimeMillis()).isEmpty(), "no conflict reported");
        check(outstanding(a) == 60 && outstanding(b) == 45 && row(lockId).isManuallyEdited(), "lock counted once, rest planned");
        check(before.equals(after), "repeated plans give the same slots");
    }

    public static void main(String[] args) throws Exception {
        // An afternoon local clock: the morning is in the past and there is time left today.
        int hour = Calendar.getInstance(TimeZone.getTimeZone("UTC")).get(Calendar.HOUR_OF_DAY);
        TimeZone.setDefault(new SimpleTimeZone((14 - hour) * 3600000, "TestAfternoon"));
        RepositoryProvider.init(new Context());
        helper = RepositoryProvider.getDatabaseHelper(); tasks = new TaskDao(helper); slots = new ScheduleDao(helper);
        learning = new LearningStore(helper);
        Calendar c = Calendar.getInstance(); c.set(Calendar.HOUR_OF_DAY, 0); c.set(Calendar.MINUTE, 0); c.set(Calendar.SECOND, 0); c.set(Calendar.MILLISECOND, 0);
        today = c.getTimeInMillis();
        try { partialFeedback(); estimateLowered(); remainingLowered(); historyCorrected(); completed(); noConflict(); }
        finally { helper.close(); }
        System.out.println("PASS: " + checks + " locked-time conflict assertions (Bug 01) on real SQLite.");
    }
}
