package com.tempo.app.scheduler;

import android.os.Looper;
import android.database.Cursor;
import com.tempo.app.learning.LearningStore;
import com.tempo.app.planning.ScheduleEditRules;
import com.tempo.app.model.Task;

import com.tempo.app.model.ScheduleItem;
import com.tempo.app.model.UserProfile;
import com.tempo.app.repository.RepositoryProvider;
import com.tempo.app.repository.ScheduleRepository;
import com.tempo.app.scheduler.ScheduleGenerator.Interval;

import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Reads the repositories, schedules one day, and saves generated rows. Call off the UI thread. */
public final class ScheduleService {
    private static final long MINUTE = 60_000L;

    /** The revision the most recent plan of this instance was made from (P1-R01); -1 before any. */
    public long attemptedRevision = -1;
    /**
     * Test seam (P1-R01): runs right after a plan has read the revision it is made from, while its
     * transaction is open. Null in the app.
     */
    public Runnable afterRevisionRead;
    /** Test seam (P1-R01): runs after planAll() has read the pending tasks, before it decides. */
    public Runnable afterPendingRead;

    /** What {@link #planAll} did. */
    public static final class Outcome {
        public final ScheduleGenerator.Result result;
        public final boolean noProfile, nothingToPlan;
        public final String problem;
        public final long revision;
        private Outcome(ScheduleGenerator.Result result, boolean noProfile, boolean nothingToPlan, String problem, long revision) {
            this.result = result; this.noProfile = noProfile; this.nothingToPlan = nothingToPlan;
            this.problem = problem; this.revision = revision;
        }
    }

    /**
     * The whole "plan everything" step used by AutoScheduler (P1-R01). The revision, the profile and
     * the pending tasks are read in one transaction, so "nothing to plan" is decided and recorded for
     * exactly the data that was looked at: a task saved meanwhile waits for the transaction and raises
     * the revision afterwards, leaving the plan stale. A plan from a stale state is always a full one.
     * Throws when planning fails; {@link #attemptedRevision} then names the revision that failed.
     */
    public Outcome planAll(boolean keepUpcoming, ScheduleConstraintsProvider provider) {
        if (Looper.myLooper() == Looper.getMainLooper()) throw new IllegalStateException("ScheduleService must run on a background thread");
        android.database.sqlite.SQLiteDatabase db = RepositoryProvider.getDatabaseHelper().getWritableDatabase();
        long now = System.currentTimeMillis();
        long revision;
        db.beginTransaction();
        try {
            ScheduleState.Snapshot state = ScheduleState.read(db);
            revision = state.revision;
            attemptedRevision = revision;
            if (afterRevisionRead != null) afterRevisionRead.run();
            if (state.dirty()) keepUpcoming = false; // kept slots may no longer be right
            UserProfile profile = RepositoryProvider.getUserProfileRepository().getProfileSync();
            if (profile == null) { db.setTransactionSuccessful(); return new Outcome(null, true, false, null, revision); }
            List<Task> pending = RepositoryProvider.getTaskRepository().getPendingTasksSync();
            if (afterPendingRead != null) afterPendingRead.run();
            try {
                com.tempo.app.planning.GenerationPreflight.check(profile, pending);
            } catch (com.tempo.app.planning.GenerationPreflight.Problem problem) {
                if (problem.action != com.tempo.app.planning.GenerationPreflight.Action.ADD_TASK) {
                    ScheduleState.markFailed(db, revision, problem.getMessage(), now);
                    db.setTransactionSuccessful();
                    return new Outcome(null, false, false, problem.getMessage(), revision);
                }
                // Nothing pending: automatic slots still ahead can only belong to tasks that are no
                // longer open, so they go; then exactly this revision counts as planned.
                db.delete("schedule_items", "is_manually_edited = 0 AND status = 'PLANNED' AND start_time >= ? "
                        + "AND task_id NOT IN (SELECT task_id FROM tasks WHERE archived = 0 AND status IN ('PENDING','IN_PROGRESS'))",
                        new String[]{String.valueOf(now)});
                ScheduleState.markPlanned(db, revision, now);
                db.setTransactionSuccessful();
                return new Outcome(null, false, true, null, revision);
            }
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
        ScheduleGenerator.Result result;
        if (keepUpcoming) {
            try {
                result = generateRange(HORIZON_DAYS, provider, true);
            } catch (IllegalArgumentException stale) {
                android.util.Log.i("ScheduleService", "Kept slots no longer fit; re-planning fully", stale);
                result = generateRange(HORIZON_DAYS, provider, false);
            }
        } else {
            result = generateRange(HORIZON_DAYS, provider, false);
        }
        return new Outcome(result, false, false, null, attemptedRevision);
    }

    public ScheduleGenerator.Result generateAndSave(String date, List<Interval> fixedBusyIntervals) {
        return generateAndSave(date, new ScheduleConstraintsProvider.DayConstraints(
                fixedBusyIntervals, Collections.<Interval>emptyList()));
    }

    public ScheduleGenerator.Result generateAndSave(String date, ScheduleConstraintsProvider provider) {
        if (provider == null) throw new IllegalArgumentException("Constraints provider is null");
        return generateAndSave(date, provider.getForDate(date));
    }

    public ScheduleGenerator.Result generateAndSave(String date, ScheduleConstraintsProvider.DayConstraints constraints) {
        return generateAndSave(date, constraints, false);
    }

    /**
     * @param keepUpcoming when true, automatic slots that have not started yet stay where they are
     *                     and only missed slots and unplanned work are placed again. Used when the
     *                     schedule page is opened, so suggested times do not move under the user.
     */
    public ScheduleGenerator.Result generateAndSave(String date, ScheduleConstraintsProvider.DayConstraints constraints,
                                                   boolean keepUpcoming) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            throw new IllegalStateException("ScheduleService must run on a background thread");
        }
        if (constraints == null) throw new IllegalArgumentException("Constraints are null");
        LearningStore learning = new LearningStore(RepositoryProvider.getDatabaseHelper());
        long now = System.currentTimeMillis();
        learning.refreshPredictions(now);
        logLockConflicts(findLockConflicts(learning, now));
        return planDay(date, constraints, learning, now, keepUpcoming);
    }

    private ScheduleGenerator.Result planDay(String date, ScheduleConstraintsProvider.DayConstraints constraints,
            LearningStore learning, long now, boolean keepUpcoming) {
        UserProfile profile = RepositoryProvider.getUserProfileRepository().getProfileSync();
        if (profile == null) throw new IllegalStateException("Set a user profile before generating a schedule");
        ScheduleRepository schedules = RepositoryProvider.getScheduleRepository();
        List<ScheduleItem> existing = schedules.getScheduleByDateSync(date);
        Calendar start = parseDate(date);
        Calendar end = (Calendar) start.clone();
        end.add(Calendar.DAY_OF_MONTH, 1);
        Interval day = new Interval(start.getTimeInMillis(), end.getTimeInMillis());
        long wake = atTime(start, profile.getWakeTime());
        long sleep = atTime(start, profile.getSleepTime());
        if (wake >= sleep) throw new IllegalArgumentException("Wake time must precede sleep time on the same day");
        List<Interval> blocked = new ArrayList<>(constraints.fixedBusyIntervals);
        long earliest = Math.max(day.start, Math.floorDiv(now + MINUTE - 1, MINUTE) * MINUTE);
        if (day.start > now) earliest = day.start;
        // Completed and manual past slots remain; their following break is reserved further down,
        // once the locked slots are known.
        List<ScheduleItem> reserved = new ArrayList<>();
        for (ScheduleItem item : existing) {
            if (ScheduleItem.PAST_PLAN.equals(item.getStatus()) || "CANCELLED".equals(item.getStatus())
                    || ("PLANNED".equals(item.getStatus()) && !item.isManuallyEdited())) continue;
            if ("COMPLETED".equals(item.getStatus()) || "SKIPPED".equals(item.getStatus()) || item.getStartTime() < earliest) {
                reserved.add(item);
            }
        }
        List<Task> pending = RepositoryProvider.getTaskRepository().getPendingTasksSync();
        long usedToday = 0;
        try (Cursor c = RepositoryProvider.getDatabaseHelper().getReadableDatabase().rawQuery(
                "SELECT COALESCE(SUM(actual_duration),0) FROM task_feedback WHERE actual_duration>0 AND completed_at>=? AND completed_at<? AND completed_at<=?",
                new String[]{String.valueOf(day.start), String.valueOf(day.end), String.valueOf(now)})) {
            if (c.moveToFirst()) usedToday = c.getLong(0);
        }
        Map<Long, Integer> ongoingMinutes = ScheduleModelAdapter.ongoingMinutes(existing, earliest);
        for (int minutes : ongoingMinutes.values()) usedToday += minutes;
        int capacity = (int) Math.max(0, profile.getDailyCapacity() - usedToday);
        List<ScheduleGenerator.Session> lockedHere = ScheduleModelAdapter.lockedSessions(existing, earliest);
        // A slot only counts as missed once it is MISSED_AFTER_MINUTES past its start; until then
        // the user may simply be starting late, and moving it every minute would look jumpy.
        long keepFrom = earliest - MISSED_AFTER_MINUTES * MINUTE;
        if (keepUpcoming) lockedHere.addAll(ScheduleModelAdapter.upcomingAutoSessions(existing, keepFrom));
        Map<Long, Integer> lockedMinutes = new HashMap<>();
        for (ScheduleGenerator.Session s : lockedHere) {
            lockedMinutes.merge(s.taskId, (int) ((s.interval.end - s.interval.start) / MINUTE), Integer::sum);
        }
        // Only future work in an ongoing manual slot or on another date is still reserved.
        Map<Long, Integer> alreadyPlanned = plannedOnOtherDates(date, now);
        for (Map.Entry<Long, Integer> entry : ongoingMinutes.entrySet()) {
            alreadyPlanned.merge(entry.getKey(), entry.getValue(), Integer::sum);
        }
        List<ScheduleGenerator.Task> tasks = ScheduleModelAdapter.subtractPlanned(
                ScheduleModelAdapter.pendingTasks(pending, learning.remaining(pending, profile.getFocusDuration())),
                alreadyPlanned, lockedMinutes);
        Set<Long> pendingIds = new HashSet<>();
        for (ScheduleGenerator.Task task : tasks) pendingIds.add(task.id);
        for (ScheduleItem item : reserved) {
            Interval kept = withBreak(item, profile.getBreakDuration(), day.end, lockedHere);
            if (kept != null) blocked.add(kept);
        }
        List<ScheduleGenerator.Session> locked = new ArrayList<>();
        int lockedTotal = 0;
        for (ScheduleGenerator.Session session : lockedHere) {
            // A locked slot whose task is no longer pending (e.g. completed) still occupies time but is not re-planned.
            if (pendingIds.contains(session.taskId)) {
                locked.add(session);
                lockedTotal += (int) ((session.interval.end - session.interval.start) / MINUTE);
            } else blocked.add(session.interval);
        }
        // Time already recorded today (or a lowered daily limit) can leave less capacity than the
        // slots the user locked. Keep those slots; the generator then adds no further work today.
        int maxTaskMinutes = Math.max(capacity, lockedTotal);
        ScheduleGenerator.Request request = new ScheduleGenerator.Request(day, earliest,
                tasks,
                Collections.singletonList(new Interval(wake, sleep)), blocked,
                locked, constraints.productiveWindows,
                profile.getFocusDuration(), profile.getBreakDuration(), maxTaskMinutes);
        ScheduleGenerator.Result result = new ScheduleGenerator().generate(request);
        List<ScheduleItem> fresh = ScheduleModelAdapter.newScheduleItems(date, result);
        // Slots that already started stay as PAST_PLAN history (P1-02); an ongoing one up to now.
        if (keepUpcoming) schedules.replaceMissedGeneratedForDateSync(date, fresh, keepFrom, earliest);
        else {
            schedules.retireMissedGeneratedSync(date, earliest, earliest);
            schedules.replaceGeneratedForDateSync(date, fresh, Long.MIN_VALUE);
        }
        return result;
    }

    /**
     * A kept slot plus the break after it. The break is shortened where a locked slot starts
     * inside it: slots edited by hand may sit back to back, and a slot finished early ends sooner
     * than planned, so the break must not turn into an overlap the generator rejects.
     */
    static Interval withBreak(ScheduleItem item, int breakMinutes, long dayEnd,
                              List<ScheduleGenerator.Session> lockedHere) {
        long start = item.getStartTime(), end = item.getEndTime();
        long tailEnd = Math.min(dayEnd, end + breakMinutes * MINUTE);
        for (ScheduleGenerator.Session session : lockedHere) {
            if (session.interval.start >= end && session.interval.start < tailEnd) tailEnd = session.interval.start;
        }
        tailEnd = Math.max(end, tailEnd);
        return start < tailEnd ? new Interval(start, tailEnd) : null;
    }

    /** On a light refresh, an untouched automatic slot is re-placed this long after its start. */
    public static final int MISSED_AFTER_MINUTES = 15;

    /** Days covered by {@link #generateRange}: today plus the next six days. */
    public static final int HORIZON_DAYS = 7;

    /**
     * Plans today and the following days. Incomplete automatic slots are cleared first,
     * then each day is generated in order; every day only plans what earlier days left over, so a
     * task that does not fit today continues tomorrow instead of being planned twice. Manually
     * adjusted and completed slots are kept. Call off the UI thread.
     */
    public ScheduleGenerator.Result generateRange(int days, ScheduleConstraintsProvider provider) {
        return generateRange(days, provider, false);
    }

    /**
     * Like {@link #generateRange(int, ScheduleConstraintsProvider)}; with {@code keepUpcoming} the
     * automatic slots that have not started stay put (see {@link #generateAndSave(String,
     * ScheduleConstraintsProvider.DayConstraints, boolean)}). Throws IllegalArgumentException when
     * a kept slot no longer fits the constraints; callers then run a full re-plan.
     */
    public ScheduleGenerator.Result generateRange(int days, ScheduleConstraintsProvider provider, boolean keepUpcoming) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            throw new IllegalStateException("ScheduleService must run on a background thread");
        }
        if (days < 1) throw new IllegalArgumentException("days must be at least 1");
        if (provider == null) throw new IllegalArgumentException("Constraints provider is null");
        long now = System.currentTimeMillis();
        Calendar cursor = Calendar.getInstance();
        cursor.setTimeInMillis(now);
        List<String> dates = new ArrayList<>();
        SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
        for (int i = 0; i < days; i++) {
            dates.add(format.format(cursor.getTime()));
            cursor.add(Calendar.DAY_OF_MONTH, 1);
        }
        ScheduleRepository schedules = RepositoryProvider.getScheduleRepository();
        // One transaction: a conflict on any day leaves the previous plan untouched.
        android.database.sqlite.SQLiteDatabase db = RepositoryProvider.getDatabaseHelper().getWritableDatabase();
        db.beginTransaction();
        try {
            // The data this plan is made from (P1-08); later changes raise the revision again.
            long revision = ScheduleState.read(db).revision;
            attemptedRevision = revision;
            if (afterRevisionRead != null) afterRevisionRead.run();
            releaseConflictingLocks(dates, provider, now);
            LearningStore learning = new LearningStore(RepositoryProvider.getDatabaseHelper());
            learning.refreshPredictions(now);
            // An over-locked task no longer blocks the week (it is planned around, see findLockConflicts).
            logLockConflicts(findLockConflicts(learning, now));
            if (!keepUpcoming) {
                // What was planned before now is kept as history; only slots still ahead are cleared.
                long boundary = Math.floorDiv(now + MINUTE - 1, MINUTE) * MINUTE;
                for (String date : dates) {
                    schedules.retireMissedGeneratedSync(date, boundary, boundary);
                    schedules.replaceGeneratedForDateSync(date, Collections.<ScheduleItem>emptyList(), Long.MIN_VALUE);
                }
            }
            List<ScheduleGenerator.Result> results = new ArrayList<>();
            for (String date : dates) {
                try {
                    results.add(planDay(date, provider.getForDate(date), learning, now, keepUpcoming));
                } catch (IllegalArgumentException conflict) {
                    throw new IllegalArgumentException(date + " · " + conflict.getMessage(), conflict);
                }
            }
            ScheduleGenerator.Result combined = ScheduleGenerator.Result.combine(results);
            ScheduleState.markPlanned(db, revision, now);
            db.setTransactionSuccessful();
            return combined;
        } finally { db.endTransaction(); }
    }

    /**
     * A slot locked by hand can stop fitting after the routine, the weekly commitments or the task
     * deadline change. Kept as a lock it would make every re-plan of the week fail, so it becomes an
     * automatic slot again and is placed anew. Returns the number of released slots.
     */
    static int releaseConflictingLocks(List<String> dates, ScheduleConstraintsProvider provider, long now) {
        UserProfile profile = RepositoryProvider.getUserProfileRepository().getProfileSync();
        if (profile == null) return 0;
        android.database.sqlite.SQLiteDatabase db = RepositoryProvider.getDatabaseHelper().getWritableDatabase();
        List<Long> release = new ArrayList<>();
        for (String date : dates) {
            long wake, sleep;
            try {
                Calendar start = parseDate(date);
                wake = atTime(start, profile.getWakeTime());
                sleep = atTime(start, profile.getSleepTime());
            } catch (IllegalArgumentException invalidRoutine) {
                return 0; // planDay reports an invalid routine itself
            }
            List<Interval> busy = null;
            try (Cursor c = db.rawQuery("SELECT s.schedule_id, s.start_time, s.end_time, t.deadline "
                    + "FROM schedule_items s JOIN tasks t ON t.task_id = s.task_id "
                    + "WHERE s.scheduled_date = ? AND s.status = 'PLANNED' AND s.is_manually_edited = 1 "
                    + "AND s.start_time >= ? AND t.archived = 0 AND t.status IN ('PENDING','IN_PROGRESS')",
                    new String[]{date, String.valueOf(now)})) {
                while (c.moveToNext()) {
                    long id = c.getLong(0), start = c.getLong(1), end = c.getLong(2), deadline = c.getLong(3);
                    boolean conflict = start < wake || end > sleep || (deadline > 0 && end > deadline);
                    if (!conflict) {
                        if (busy == null) busy = provider.getForDate(date).fixedBusyIntervals;
                        for (Interval block : busy) if (start < block.end && block.start < end) { conflict = true; break; }
                    }
                    if (conflict) release.add(id);
                }
            }
        }
        for (long id : release) {
            android.content.ContentValues values = new android.content.ContentValues();
            values.put("is_manually_edited", 0);
            if (db.update("schedule_items", values, "schedule_id = ?", new String[]{String.valueOf(id)}) != 1)
                throw new IllegalStateException("Could not release locked slot " + id);
        }
        if (!release.isEmpty()) {
            // Never silent (P2-R07): the schedule page tells the user once.
            ScheduleState.setNotice(db, release.size() == 1
                    ? "One slot you placed no longer fit your routine, weekly commitments or the task's deadline, so it was planned again automatically."
                    : release.size() + " slots you placed no longer fit your routine, weekly commitments or the tasks' deadlines, so they were planned again automatically.");
        }
        return release.size();
    }

    /**
     * A task whose slots placed by hand reserve more future time than the task still needs, for
     * example after partial feedback, a lower estimate, a corrected session or a learned prediction.
     */
    public static final class LockConflict {
        public final int taskId;
        public final String title;
        public final int lockedMinutes, remainingMinutes;
        LockConflict(int taskId, String title, int lockedMinutes, int remainingMinutes) {
            this.taskId = taskId; this.title = title; this.lockedMinutes = lockedMinutes; this.remainingMinutes = remainingMinutes;
        }
        public String describe() {
            return title + ": " + lockedMinutes + " min placed by you, " + remainingMinutes + " min left";
        }
    }

    /** The current over-locked tasks, read on a background thread (Schedule page banner). */
    public static List<LockConflict> lockConflicts(long now) {
        return findLockConflicts(new LearningStore(RepositoryProvider.getDatabaseHelper()), now);
    }

    /**
     * Over-locked tasks. Planning no longer fails on them: their slots stay where the user put them,
     * the remaining work is not raised to fit, the task gets no extra automatic time, and every
     * other task is planned as usual. The Schedule page marks the conflict until the user shortens
     * the slots ({@link com.tempo.app.database.ScheduleDao#trimExcessLocks}) or the estimate.
     */
    static List<LockConflict> findLockConflicts(LearningStore learning, long now) {
        Map<Integer, Integer> locked = new HashMap<>();
        try (Cursor c = RepositoryProvider.getDatabaseHelper().getReadableDatabase().rawQuery(
                "SELECT task_id,start_time,end_time FROM schedule_items WHERE status='PLANNED' "
                        + "AND is_manually_edited=1 AND end_time>?", new String[]{String.valueOf(now)})) {
            while (c.moveToNext()) locked.merge(c.getInt(0),
                    ScheduleEditRules.futureMinutes(c.getLong(1), c.getLong(2), now), Integer::sum);
        }
        List<LockConflict> conflicts = new ArrayList<>();
        if (locked.isEmpty()) return conflicts;
        List<Task> pending = RepositoryProvider.getTaskRepository().getPendingTasksSync();
        UserProfile profile = RepositoryProvider.getUserProfileRepository().getProfileSync();
        Map<Integer, Integer> remaining = learning.remaining(pending, profile == null ? 25 : profile.getFocusDuration());
        for (Task task : pending) {
            int minutes = locked.getOrDefault(task.getTaskId(), 0);
            int left = remaining.get(task.getTaskId());
            if (minutes > left) conflicts.add(new LockConflict(task.getTaskId(), task.getTitle(), minutes, left));
        }
        return conflicts;
    }

    private static void logLockConflicts(List<LockConflict> conflicts) {
        for (LockConflict conflict : conflicts) {
            try { android.util.Log.i("ScheduleService", "Lock conflict kept: " + conflict.describe()); }
            catch (RuntimeException ignored) { /* plain JVM checks have no Android log */ }
        }
    }

    /** Minutes per task still planned (not started) on other dates from today on. */
    private static Map<Long, Integer> plannedOnOtherDates(String date, long now) {
        Map<Long, Integer> planned = new HashMap<>();
        String today = new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date(now));
        // "now" is a long, inlined as a number: a bound string would compare as text inside MAX().
        try (Cursor c = RepositoryProvider.getDatabaseHelper().getReadableDatabase().rawQuery(
                "SELECT task_id, SUM((end_time - MAX(start_time, " + now + ")) / 60000) FROM schedule_items "
                        + "WHERE status = 'PLANNED' AND scheduled_date <> ? AND scheduled_date >= ? AND end_time > " + now
                        + " GROUP BY task_id",
                new String[]{date, today})) {
            while (c.moveToNext()) planned.put(c.getLong(0), (int) Math.max(0, c.getLong(1)));
        }
        return planned;
    }

    private static Calendar parseDate(String value) {
        if (value == null || !value.matches("\\d{4}-\\d{2}-\\d{2}")) throw new IllegalArgumentException("Date must be yyyy-MM-dd");
        SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
        format.setLenient(false);
        try {
            Date parsed = format.parse(value);
            Calendar calendar = Calendar.getInstance();
            calendar.setTime(parsed);
            return calendar;
        } catch (ParseException e) {
            throw new IllegalArgumentException("Invalid date", e);
        }
    }

    private static long atTime(Calendar day, String hhmm) {
        if (hhmm == null || !hhmm.matches("(?:[01]\\d|2[0-3]):[0-5]\\d")) throw new IllegalArgumentException("Invalid profile time: " + hhmm);
        Calendar value = (Calendar) day.clone();
        value.set(Calendar.HOUR_OF_DAY, Integer.parseInt(hhmm.substring(0, 2)));
        value.set(Calendar.MINUTE, Integer.parseInt(hhmm.substring(3, 5)));
        return value.getTimeInMillis();
    }
}
