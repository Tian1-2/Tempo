package com.tempo.app.scheduler;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import com.tempo.app.model.Task;
import com.tempo.app.FocusSessionState;
import com.tempo.app.model.UserProfile;
import com.tempo.app.planning.GenerationPreflight;
import com.tempo.app.repository.RepositoryProvider;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Entry point for pages: runs {@link ScheduleService} serially in the background and posts the result
 * to the main thread. Plans a rolling window of days; see {@link ScheduleService#generateRange}.
 */
public final class AutoScheduler {
    private static final String TAG = "AutoScheduler";
    public static final String NO_PROFILE = "Save your daily routine in Profile first to enable auto-scheduling.";
    public static final String TIMER_ACTIVE = "A focus timer is actively counting. Pause it to plan another task, or finish the session.";

    private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    public interface Listener {
        void onScheduled(ScheduleGenerator.Result result);
        void onFailed(String message);
    }

    private AutoScheduler() {}

    public static String today() {
        return new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date());
    }

    /**
     * Re-plans today and the next days ({@link ScheduleService#HORIZON_DAYS}); manually edited
     * and completed slots are kept, while incomplete automatic slots are refreshed. Work that
     * does not fit today continues on later days. Skipped while a focus timer is running.
     * Listener may be null; onScheduled receives null when there was nothing to schedule.
     */
    public static void replan(Context context, Listener listener) {
        run(context, listener, false);
    }

    /**
     * Light refresh for opening the schedule page: upcoming automatic slots keep their times, and
     * only slots more than 15 minutes past their start without being done, plus work not yet planned, are
     * placed again. Falls back to a full {@link #replan} when a kept slot no longer fits (for
     * example after the routine changed). Data changes (task saved or deleted, profile or fixed
     * schedule edited, focus feedback) should call {@link #replan} instead.
     */
    public static void refresh(Context context, Listener listener) {
        run(context, listener, true);
    }

    private static void run(Context context, Listener listener, boolean keepUpcoming) {
        if (FocusSessionState.isRunning(context)) {
            post(listener, null, TIMER_ACTIVE);
            return;
        }
        final Context appContext = context.getApplicationContext();
        EXECUTOR.execute(() -> planNow(appContext, listener, keepUpcoming));
    }

    /**
     * Re-plans in the background when the saved plan is stale (P1-08): after a change whose plan
     * failed, was blocked by a running timer, or never ran because the app was closed. Called on app
     * start and when Home or the schedule opens. A plan that failed for the current data is not
     * retried again within {@link ScheduleState#RETRY_COOLDOWN_MILLIS} unless the data changes.
     */
    public static void ensureFresh(Context context) {
        final Context appContext = context.getApplicationContext();
        EXECUTOR.execute(() -> {
            try {
                RepositoryProvider.init(appContext);
                ScheduleState.Snapshot state = ScheduleState.read(
                        RepositoryProvider.getDatabaseHelper().getReadableDatabase());
                if (!state.shouldRetry(System.currentTimeMillis())) return;
                planNow(appContext, null, false);
            } catch (RuntimeException error) {
                Log.w(TAG, "Could not check whether the plan is up to date", error);
            }
        });
    }

    /** The saved plan predates a change (read off the UI thread). */
    public static ScheduleState.Snapshot stateSync() {
        return ScheduleState.read(RepositoryProvider.getDatabaseHelper().getReadableDatabase());
    }

    /** Runs on {@link #EXECUTOR}, so plans never overlap. */
    private static void planNow(Context appContext, Listener listener, boolean keepUpcoming) {
        String date = today();
        try {
            // A timer may have started while this request waited behind another one. The plan stays
            // marked stale and is retried once the session ends.
            if (FocusSessionState.isRunning(appContext)) {
                post(listener, null, TIMER_ACTIVE);
                return;
            }
            RepositoryProvider.init(appContext);
            android.database.sqlite.SQLiteDatabase db = RepositoryProvider.getDatabaseHelper().getWritableDatabase();
            // Data changed since the last plan: kept slots may be wrong, so plan everything again.
            if (keepUpcoming && ScheduleState.read(db).dirty()) keepUpcoming = false;
            UserProfile profile = RepositoryProvider.getUserProfileRepository().getProfileSync();
            if (profile == null) {
                post(listener, null, NO_PROFILE);
                return;
            }
            List<Task> pending = RepositoryProvider.getTaskRepository().getPendingTasksSync();
            try {
                GenerationPreflight.check(profile, pending);
            } catch (GenerationPreflight.Problem problem) {
                if (problem.action == GenerationPreflight.Action.ADD_TASK) {
                    // Nothing pending: there is nothing to plan, so the current data is planned.
                    db.beginTransaction();
                    try {
                        ScheduleState.markPlanned(db, ScheduleState.read(db).revision, System.currentTimeMillis());
                        db.setTransactionSuccessful();
                    } finally { db.endTransaction(); }
                    com.tempo.app.reminders.Reminders.refresh(appContext);
                    post(listener, null, null);
                } else {
                    ScheduleState.markFailed(db, problem.getMessage(), System.currentTimeMillis());
                    com.tempo.app.reminders.Reminders.refresh(appContext);
                    post(listener, null, problem.getMessage());
                }
                return;
            }
            ScheduleGenerator.Result result;
            if (keepUpcoming) {
                try {
                    result = new ScheduleService().generateRange(ScheduleService.HORIZON_DAYS,
                            new DefaultScheduleConstraints(), true);
                } catch (IllegalArgumentException stale) {
                    Log.i(TAG, "Kept slots no longer fit; re-planning fully", stale);
                    result = new ScheduleService().generateRange(ScheduleService.HORIZON_DAYS,
                            new DefaultScheduleConstraints(), false);
                }
            } else {
                result = new ScheduleService().generateRange(ScheduleService.HORIZON_DAYS,
                        new DefaultScheduleConstraints(), false);
            }
            com.tempo.app.reminders.Reminders.refresh(appContext);
            post(listener, result, null);
        } catch (Exception e) {
            Log.w(TAG, "Schedule generation failed for " + date, e);
            String message = "Auto-scheduling failed: " + e.getMessage();
            try {
                ScheduleState.markFailed(RepositoryProvider.getDatabaseHelper().getWritableDatabase(),
                        message, System.currentTimeMillis());
            } catch (RuntimeException recordError) {
                Log.w(TAG, "Could not record the planning failure", recordError);
            }
            // Reminders now skip automatic slots of the stale plan (see Reminders).
            com.tempo.app.reminders.Reminders.refresh(appContext);
            post(listener, null, message);
        }
    }

    /** Minutes of the task that did not fit in this result; 0 when fully scheduled. */
    public static int remainingMinutes(ScheduleGenerator.Result result, long taskId) {
        if (result == null) return 0;
        for (ScheduleGenerator.UnscheduledTask task : result.unscheduledTasks) {
            if (task.taskId == taskId) return task.remainingMinutes;
        }
        return 0;
    }

    private static void post(Listener listener, ScheduleGenerator.Result result, String error) {
        if (listener == null) return;
        MAIN.post(() -> {
            if (error != null) listener.onFailed(error);
            else listener.onScheduled(result);
        });
    }
}
