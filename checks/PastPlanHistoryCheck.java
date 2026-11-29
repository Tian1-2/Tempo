import android.content.Context;
import android.database.Cursor;
import com.tempo.app.database.*;
import com.tempo.app.home.DailyReview;
import com.tempo.app.learning.LearningStore;
import com.tempo.app.model.*;
import com.tempo.app.repository.RepositoryProvider;
import com.tempo.app.scheduler.*;
import java.text.SimpleDateFormat;
import java.util.*;

/** Writes a history row's plan size directly (fixtures only). */
final class DailyReviewSeed {
    static void setPlanMinutes(AppDatabaseHelper helper, int scheduleId, int minutes) {
        android.content.ContentValues v = new android.content.ContentValues(); v.put("plan_minutes", minutes);
        helper.getWritableDatabase().update("schedule_items", v, "schedule_id=?", new String[]{String.valueOf(scheduleId)});
    }
}

/**
 * P1-02: re-planning must keep what was planned earlier today. A missed automatic slot becomes
 * PAST_PLAN history (an ongoing one up to now), never reserves future time, is not duplicated by
 * repeated re-plans, rolls back with a failed plan and is counted once by the daily review.
 */
public final class PastPlanHistoryCheck {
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
    private static long nowMinute() { return Math.floorDiv(System.currentTimeMillis(), MINUTE) * MINUTE; }
    private static void reset() {
        for (Task t : tasks.getTasksWithHistory()) tasks.deleteTask(t.getTaskId());
        UserProfile p = new UserProfile(); p.setWakeTime("07:00"); p.setSleepTime("23:30"); p.setFocusDuration(25);
        p.setBreakDuration(5); p.setDailyCapacity(240); p.setPreferredStartTime("09:00");
        new UserProfileDao(helper).saveProfile(p);
    }
    private static int task(int minutes) { return (int) tasks.insertTask(new Task("History " + minutes, "Study", minutes, 3, 3, 0)); }
    private static int slot(int task, long start, long end, boolean manual, String status) {
        ScheduleItem s = new ScheduleItem(); s.setTaskId(task); s.setScheduledDate(date(start)); s.setStartTime(start);
        s.setEndTime(end); s.setManuallyEdited(manual); s.setStatus(status);
        return (int) slots.insertScheduleItem(s);
    }
    private static ScheduleGenerator.Result plan(boolean light) {
        return new ScheduleService().generateRange(ScheduleService.HORIZON_DAYS, new DefaultScheduleConstraints(), light);
    }
    private static List<ScheduleItem> rows(int taskId, String status) {
        List<ScheduleItem> out = new ArrayList<>();
        for (int i = -1; i < ScheduleService.HORIZON_DAYS; i++) for (ScheduleItem item : slots.getScheduleByDate(date(day(i))))
            if (item.getTaskId() == taskId && status.equals(item.getStatus())) out.add(item);
        return out;
    }
    private static int minutes(List<ScheduleItem> items) {
        int total = 0; for (ScheduleItem item : items) total += (item.getEndTime() - item.getStartTime()) / MINUTE; return total;
    }
    private static int outstanding(int taskId) {
        long now = System.currentTimeMillis(); int total = 0;
        for (ScheduleItem item : rows(taskId, "PLANNED")) if (item.getEndTime() > now)
            total += (item.getEndTime() - Math.max(item.getStartTime(), now)) / MINUTE;
        return total;
    }

    /** A morning slot nobody started survives an afternoon re-plan as history; the work moves on. */
    private static void missedMorning(boolean light) {
        reset();
        int id = task(60);
        int morning = slot(id, today + 540 * MINUTE, today + 600 * MINUTE, false, "PLANNED"); // 09:00–10:00
        plan(light);
        List<ScheduleItem> past = rows(id, ScheduleItem.PAST_PLAN);
        check(past.size() == 1 && past.get(0).getScheduleId() == morning && past.get(0).getStartTime() == today + 540 * MINUTE
                && past.get(0).getEndTime() == today + 600 * MINUTE, (light ? "light" : "full") + ": morning plan kept as PAST_PLAN");
        check(outstanding(id) == 60, (light ? "light" : "full") + ": history does not reserve or replace future work (" + outstanding(id) + ")");
        for (ScheduleItem item : rows(id, "PLANNED")) check(item.getStartTime() >= nowMinute(), "re-planned work lies ahead");
    }

    private static void tenReplans() {
        reset();
        int id = task(60);
        slot(id, today + 540 * MINUTE, today + 570 * MINUTE, false, "PLANNED");
        slot(id, today + 575 * MINUTE, today + 600 * MINUTE, false, "PLANNED");
        for (int i = 0; i < 10; i++) plan(i % 2 == 1);
        List<ScheduleItem> past = rows(id, ScheduleItem.PAST_PLAN);
        check(past.size() == 2 && minutes(past) == 55, "ten re-plans keep the two morning pieces exactly once (" + past.size() + ")");
        check(outstanding(id) == 60, "and plan the work once");
    }

    /** A slot that has started but not ended: the part until now is history, the rest is re-planned. */
    private static void ongoing() {
        reset();
        int id = task(60);
        long start = nowMinute() - 20 * MINUTE;
        slot(id, start, start + 60 * MINUTE, false, "PLANNED");
        plan(false);
        List<ScheduleItem> past = rows(id, ScheduleItem.PAST_PLAN);
        long boundary = Math.floorDiv(System.currentTimeMillis() + MINUTE - 1, MINUTE) * MINUTE;
        check(past.size() == 1 && past.get(0).getStartTime() == start && past.get(0).getEndTime() <= boundary
                && past.get(0).getEndTime() > start, "ongoing slot kept up to now");
        check(outstanding(id) == 60, "its work is planned again from now on");
    }

    private static void completedAndManual() {
        reset();
        int done = task(30), open = task(45), manual = task(40);
        slot(done, today + 480 * MINUTE, today + 510 * MINUTE, false, "COMPLETED");
        slot(open, today + 515 * MINUTE, today + 545 * MINUTE, false, "PLANNED");
        int manualPast = slot(manual, today + 600 * MINUTE, today + 620 * MINUTE, true, "PLANNED");
        long later = nowMinute() + 120 * MINUTE;
        int manualFuture = slot(manual, later, later + 20 * MINUTE, true, "PLANNED");
        plan(false);
        check(rows(done, "COMPLETED").size() == 1 && rows(done, ScheduleItem.PAST_PLAN).isEmpty(), "completed slot untouched");
        check(rows(open, ScheduleItem.PAST_PLAN).size() == 1 && outstanding(open) == 45, "missed automatic slot kept, work re-planned");
        boolean pastKept = false, futureKept = false;
        for (ScheduleItem item : rows(manual, "PLANNED")) {
            pastKept |= item.getScheduleId() == manualPast && item.isManuallyEdited();
            futureKept |= item.getScheduleId() == manualFuture && item.isManuallyEdited();
        }
        check(pastKept && futureKept, "manual slots, past and future, keep their status and lock");
        check(rows(manual, ScheduleItem.PAST_PLAN).isEmpty(), "manual slots are not turned into automatic history");
    }

    /** A failed plan (here: two slots placed by hand overlap) must leave every row as it was. */
    private static void rollback() {
        reset();
        int id = task(60), small = task(50), other = task(45);
        int morning = slot(id, today + 540 * MINUTE, today + 600 * MINUTE, false, "PLANNED");
        long later = nowMinute() + 60 * MINUTE;
        slot(small, later, later + 45 * MINUTE, true, "PLANNED");
        slot(other, later + 30 * MINUTE, later + 75 * MINUTE, true, "PLANNED"); // overlaps the slot above
        try { plan(false); throw new AssertionError("expected a planning failure"); }
        catch (IllegalArgumentException expected) { check(true, "plan fails"); }
        check(rows(id, ScheduleItem.PAST_PLAN).isEmpty(), "failed plan converts nothing");
        boolean intact = false;
        for (ScheduleItem item : rows(id, "PLANNED")) intact |= item.getScheduleId() == morning;
        check(intact, "failed plan keeps the original morning row");
    }

    /** Yesterday: a missed plan kept as history plus the re-planned slot count as one plan. */
    private static void yesterdayReview() {
        reset();
        int id = task(60), other = task(30);
        long y = day(-1);
        slot(id, y + 540 * MINUTE, y + 565 * MINUTE, false, ScheduleItem.PAST_PLAN);
        slot(id, y + 570 * MINUTE, y + 595 * MINUTE, false, ScheduleItem.PAST_PLAN);
        slot(id, y + 900 * MINUTE, y + 950 * MINUTE, false, "PLANNED"); // re-planned 50 of the 60 minutes
        slot(other, y + 1000 * MINUTE, y + 1030 * MINUTE, false, ScheduleItem.PAST_PLAN); // archived later
        DailyReview review = DailyReview.compute(y, today, slots.getScheduleByDate(date(y)), tasks.getTasksWithHistory(),
                new TaskFeedbackDao(helper).getAllFeedback());
        check(review.plannedTasks == 2, "two tasks were planned yesterday");
        check(review.plannedMinutes == 50 + 30, "history and its re-plan are counted once (" + review.plannedMinutes + ")");
    }

    private static DailyReview reviewToday() {
        return DailyReview.compute(today, day(1), slots.getScheduleByDate(date(today)), tasks.getTasksWithHistory(),
                new TaskFeedbackDao(helper).getAllFeedback());
    }
    /** A re-plan at an earlier moment of today: slots before {@code minute} become history. */
    private static void retireAt(int minute) {
        slots.retireMissedGenerated(date(today), today + minute * MINUTE, today + minute * MINUTE);
    }

    /** P1-R03: every missed slot is kept, each plan version counts once, nothing grows or vanishes. */
    private static void historySemantics() {
        // Missed, re-planned, missed again, re-planned again: three versions of the same 60 minutes.
        reset();
        int id = task(60);
        slot(id, today + 540 * MINUTE, today + 600 * MINUTE, false, "PLANNED");   // 09:00-10:00
        retireAt(630);
        slot(id, today + 660 * MINUTE, today + 720 * MINUTE, false, "PLANNED");   // 11:00-12:00
        retireAt(750);
        slot(id, today + 780 * MINUTE, today + 840 * MINUTE, false, "PLANNED");   // 13:00-14:00 (current)
        check(rows(id, ScheduleItem.PAST_PLAN).size() == 2, "R03: a task missed twice keeps both history slots, none deleted");
        check(reviewToday().plannedMinutes == 60, "R03: the same 60 minutes re-planned twice count once (" + reviewToday().plannedMinutes + ")");
        // The same situation re-planned ten times within a minute adds nothing.
        for (int i = 0; i < 10; i++) retireAt(750);
        check(rows(id, ScheduleItem.PAST_PLAN).size() == 2 && reviewToday().plannedMinutes == 60, "R03: ten re-plans add no history and no minutes");

        // Two real pieces of one task in the original plan, the second still running at the re-plan.
        reset();
        int split = task(50);
        slot(split, today + 540 * MINUTE, today + 565 * MINUTE, false, "PLANNED"); // 09:00-09:25
        slot(split, today + 570 * MINUTE, today + 595 * MINUTE, false, "PLANNED"); // 09:30-09:55
        retireAt(580); // 09:40: the second piece is cut, but the plan held 50 minutes
        slot(split, today + 600 * MINUTE, today + 640 * MINUTE, false, "PLANNED");
        check(rows(split, ScheduleItem.PAST_PLAN).size() == 2, "R03: both pieces kept");
        check(reviewToday().plannedMinutes == 50, "R03: the plan's real size (50) is kept although one piece was cut (" + reviewToday().plannedMinutes + ")");

        // Partly done, then re-planned for the rest; then the remaining estimate is raised.
        reset();
        int partial = task(60);
        slot(partial, today + 540 * MINUTE, today + 600 * MINUTE, false, "PLANNED");
        learning.prepare(partial, today + 540 * MINUTE);
        learning.save("r03-partial", partial, 20, 3, false, 40, today + 560 * MINUTE);
        retireAt(630);
        slot(partial, today + 660 * MINUTE, today + 700 * MINUTE, false, "PLANNED"); // the remaining 40
        DailyReview afterPartial = reviewToday();
        check(afterPartial.plannedMinutes == 60 && afterPartial.focusMinutes == 20, "R03: partly done: plan 60, focused 20, not 100");
        slots.deleteScheduleByTaskId(partial);
        slot(partial, today + 540 * MINUTE, today + 600 * MINUTE, false, ScheduleItem.PAST_PLAN);
        ScheduleItem v1 = rows(partial, ScheduleItem.PAST_PLAN).get(0);
        DailyReviewSeed.setPlanMinutes(helper, v1.getScheduleId(), 60);
        slot(partial, today + 660 * MINUTE, today + 750 * MINUTE, false, "PLANNED"); // remaining raised to 90
        check(reviewToday().plannedMinutes == 90, "R03: more remaining work planned later counts (" + reviewToday().plannedMinutes + ")");

        // Finished early: the completed slot is history of what was done, the plan size stays.
        reset();
        int early = task(60);
        slot(early, today + 540 * MINUTE, today + 600 * MINUTE, false, "PLANNED");
        learning.prepare(early, today + 540 * MINUTE);
        learning.save("r03-early", early, 30, 3, true, null, today + 570 * MINUTE);
        DailyReview done = reviewToday();
        check(done.completedTasks == 1 && done.focusMinutes == 30, "R03: early completion counted as completed with its real time");

        // Manual and automatic slots of one task: the manual slot is part of the version size.
        reset();
        int mixed = task(60);
        slot(mixed, today + 540 * MINUTE, today + 570 * MINUTE, false, "PLANNED");
        slot(mixed, today + 900 * MINUTE, today + 930 * MINUTE, true, "PLANNED");
        retireAt(600);
        slot(mixed, today + 840 * MINUTE, today + 870 * MINUTE, false, "PLANNED");
        check(reviewToday().plannedMinutes == 60, "R03: manual + automatic counted once (" + reviewToday().plannedMinutes + ")");
        check(rows(mixed, "PLANNED").stream().anyMatch(ScheduleItem::isManuallyEdited), "R03: the manual slot itself is untouched");

        // A corrected history record changes the time focused, not the plan.
        reset();
        int corrected = task(60);
        slot(corrected, today + 540 * MINUTE, today + 600 * MINUTE, false, "PLANNED");
        learning.prepare(corrected, today + 540 * MINUTE);
        LearningStore.Saved saved = learning.save("r03-corrected", corrected, 30, 3, false, 30, today + 580 * MINUTE);
        learning.correctRecord(saved.feedbackId, 0, 45, 3, today + 590 * MINUTE);
        DailyReview afterCorrection = reviewToday();
        check(afterCorrection.plannedMinutes == 60 && afterCorrection.focusMinutes == 45, "R03: a correction updates focus (45), plan stays 60");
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
        try { missedMorning(false); missedMorning(true); tenReplans(); ongoing(); completedAndManual(); rollback(); yesterdayReview(); historySemantics(); }
        finally { helper.close(); }
        System.out.println("PASS: " + checks + " past-plan history assertions (P1-02) on real SQLite.");
    }
}
