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
        Reminders.EXECUTOR.execute(() -> {
            try { Reminders.refreshSync(app); }
            finally { result.finish(); }
        });
    }
}
