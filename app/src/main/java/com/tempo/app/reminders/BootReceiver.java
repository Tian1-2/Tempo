package com.tempo.app.reminders;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Alarms are cleared on reboot or app update, and an alarm set for a wall-clock time is wrong after
 * the clock or time zone changes; arm the next reminder again in each case.
 */
public class BootReceiver extends BroadcastReceiver {
    /** AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED (API 31). */
    static final String EXACT_ALARM_PERMISSION_CHANGED =
            "android.app.action.SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED";

    @Override public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(action) && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)
                && !Intent.ACTION_TIME_CHANGED.equals(action) && !Intent.ACTION_TIMEZONE_CHANGED.equals(action)
                && !EXACT_ALARM_PERMISSION_CHANGED.equals(action)) return;
        // Keep the process alive until the alarm is armed again.
        PendingResult result = goAsync();
        Context app = context.getApplicationContext();
        boolean clockOrZone = Intent.ACTION_TIME_CHANGED.equals(action) || Intent.ACTION_TIMEZONE_CHANGED.equals(action);
        Reminders.EXECUTOR.execute(() -> {
            try {
                if (clockOrZone) {
                    // P2-R11: a running timer keeps only its monotonic time; dates, routine times and
                    // weekly commitments are local, so the plan is redone for the new local time.
                    // Recorded history keeps its absolute timestamps.
                    com.tempo.app.repository.RepositoryProvider.init(app);
                    com.tempo.app.FocusSessionState.normalize(
                            app.getSharedPreferences(com.tempo.app.FocusSessionState.PREFS, Context.MODE_PRIVATE),
                            com.tempo.app.FocusClock.of(app));
                    com.tempo.app.scheduler.ScheduleState.markStale(
                            com.tempo.app.repository.RepositoryProvider.getDatabaseHelper().getWritableDatabase());
                    com.tempo.app.scheduler.AutoScheduler.ensureFresh(app); // re-arms reminders when done
                }
                Reminders.refreshSync(app);
            } finally { result.finish(); }
        });
    }
}
