package com.tempo.app.scheduler;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import com.tempo.app.FocusSessionState;
import com.tempo.app.repository.RepositoryProvider;

import java.text.SimpleDateFormat;
import java.util.Date;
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
     * When nothing changed but the last successful plan was made on an earlier local day, the
     * rolling week is brought up to date with a light {@link #refresh}.
     */
    public static void ensureFresh(Context context) {
        final Context appContext = context.getApplicationContext();
        EXECUTOR.execute(() -> {
            try {
                RepositoryProvider.init(appContext);
                ScheduleState.Snapshot state = ScheduleState.read(
                        RepositoryProvider.getDatabaseHelper().getReadableDatabase());
                long now = System.currentTimeMillis();
                if (state.shouldRetry(now)) planNow(appContext, null, false);
                // Same data, new local day: a light refresh moves yesterday's leftover work forward and
                // extends the week, keeping upcoming slots and manual locks (once per day on success).
                else if (state.needsDailyRefresh(now)) planNow(appContext, null, true);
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
        ScheduleService service = new ScheduleService();
        try {
            // A timer may have started while this request waited behind another one. The plan stays
            // marked stale and is retried once the session ends.
            if (FocusSessionState.isRunning(appContext)) {
                post(listener, null, TIMER_ACTIVE);
                return;
            }
            RepositoryProvider.init(appContext);
            ScheduleService.Outcome outcome = service.planAll(keepUpcoming, new DefaultScheduleConstraints());
            com.tempo.app.reminders.Reminders.refresh(appContext);
            if (outcome.noProfile) post(listener, null, NO_PROFILE);
            else if (outcome.problem != null) post(listener, null, outcome.problem);
            else { notifyPlanChanged(); post(listener, outcome.result, null); }
        } catch (Exception e) {
            Log.w(TAG, "Schedule generation failed for " + date, e);
            String message = "Auto-scheduling failed: " + e.getMessage();
            if (service.attemptedRevision >= 0) {
                try {
                    ScheduleState.markFailed(RepositoryProvider.getDatabaseHelper().getWritableDatabase(),
                            service.attemptedRevision, message, System.currentTimeMillis());
                } catch (RuntimeException recordError) {
                    Log.w(TAG, "Could not record the planning failure", recordError);
                }
            }
            // Reminders now skip automatic slots of the stale plan (see Reminders).
            com.tempo.app.reminders.Reminders.refresh(appContext);
            post(listener, null, message);
        }
    }

    /** Pages that show the plan (Home) refresh when a plan was saved, also one nobody asked for (P2-R04). */
    public interface PlanObserver { void onPlanChanged(); }
    private static final java.util.Set<PlanObserver> OBSERVERS = new java.util.concurrent.CopyOnWriteArraySet<>();
    /** Call on the main thread; pair with {@link #removeObserver}. */
    public static void addObserver(PlanObserver observer) { OBSERVERS.add(observer); }
    public static void removeObserver(PlanObserver observer) { OBSERVERS.remove(observer); }
    private static void notifyPlanChanged() {
        MAIN.post(() -> { for (PlanObserver observer : OBSERVERS) observer.onPlanChanged(); });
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
