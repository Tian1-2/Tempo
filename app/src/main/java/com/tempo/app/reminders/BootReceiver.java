package com.tempo.app.reminders;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Alarms are cleared on reboot or app update; arm the next reminder again. */
public class BootReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        if (Intent.ACTION_BOOT_COMPLETED.equals(action) || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
            PendingResult result = goAsync();
            Context app = context.getApplicationContext();
            Reminders.EXECUTOR.execute(() -> {
                try { Reminders.refreshSync(app); }
                finally { result.finish(); }
            });
        }
    }
}
