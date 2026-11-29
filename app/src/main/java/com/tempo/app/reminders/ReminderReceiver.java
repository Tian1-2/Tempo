package com.tempo.app.reminders;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;

import com.tempo.app.FocusSessionState;
import com.tempo.app.FocusTimerActivity;
import com.tempo.app.HomeActivity;
import com.tempo.app.R;
import com.tempo.app.SchedulePreviewActivity;
import com.tempo.app.repository.RepositoryProvider;

import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.Locale;

/** Posts the "up next" notification for one slot, then arms the next reminder. */
public class ReminderReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        if (intent == null || !Reminders.ACTION_FIRE.equals(intent.getAction())) return;
        long slotId = intent.getLongExtra(Reminders.EXTRA_SLOT, -1);
        long expectedStart = intent.getLongExtra(Reminders.EXTRA_START, -1);
        long expectedAt = intent.getLongExtra(Reminders.EXTRA_AT, -1);
        int armedLead = intent.getIntExtra(Reminders.EXTRA_LEAD, -1);
        PendingResult result = goAsync();
        Context app = context.getApplicationContext();
        Reminders.EXECUTOR.execute(() -> {
            try { post(app, slotId, expectedStart, expectedAt, armedLead); Reminders.refreshSync(app); }
            finally { result.finish(); }
        });
    }

    /** Shows the reminder only if the alarm still matches the slot as stored now (see ReminderCheck). */
    static ReminderCheck.Decision post(Context c, long slotId, long expectedStart, long expectedAt, int armedLead) {
        RepositoryProvider.init(c);
        long now = System.currentTimeMillis();
        ReminderCheck.Slot slot = ReminderCheck.currentSlot(RepositoryProvider.getDatabaseHelper().getReadableDatabase(), slotId);
        boolean dirty = slot != null && Reminders.planDirty();
        boolean fits = slot == null || !dirty || ReminderCheck.fitsHardLimits(
                new com.tempo.app.database.UserProfileDao(RepositoryProvider.getDatabaseHelper()).getProfile(), slot);
        ReminderCheck.Decision decision = ReminderCheck.decide(Reminders.enabled(c), slot, expectedStart, expectedAt,
                armedLead, Reminders.leadMinutes(c), dirty, fits,
                slot != null && Reminders.wasNotified(c, slot.id, slot.start, now), now);
        if (decision != ReminderCheck.Decision.FIRE) {
            // A stale, early, late or repeated alarm: nothing is shown and nothing is marked, so the
            // slot's real reminder is still armed by refreshSync().
            android.util.Log.i("ReminderReceiver", "Reminder for slot " + slotId + " dropped: " + decision);
            return decision;
        }
        int taskId = slot.taskId; String title = slot.title; long start = slot.start, end = slot.end; int minutes = slot.minutes;
        boolean timerBusy = c.getSharedPreferences(FocusSessionState.PREFS, Context.MODE_PRIVATE)
                .getInt("taskId", Integer.MIN_VALUE) != Integer.MIN_VALUE;
        Reminders.ensureChannel(c);
        NotificationManager manager = c.getSystemService(NotificationManager.class);
        if (manager == null || !Reminders.deliverable(c)) {
            // Valid but cannot be shown (P2-R09): recorded as blocked, not as sent, and not re-armed.
            Reminders.markBlocked(c, slotId, start, now);
            return ReminderCheck.Decision.BLOCKED;
        }
        Reminders.markNotified(c, slotId, start, now);

        // Tapping opens the focus timer for this task (Home underneath), or the schedule if
        // another session is still open and must be finished first.
        Intent home = new Intent(c, HomeActivity.class);
        Intent target;
        if (timerBusy) {
            Calendar day = Calendar.getInstance(); day.setTimeInMillis(start);
            target = new Intent(c, SchedulePreviewActivity.class).putExtra("selectedDayMillis", day.getTimeInMillis());
        } else {
            target = new Intent(c, FocusTimerActivity.class)
                    .putExtra("taskId", taskId).putExtra("title", title).putExtra("targetMinutes", minutes);
        }
        PendingIntent open = PendingIntent.getActivities(c, (int) slotId, new Intent[]{
                home.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK), target},
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        SimpleDateFormat clock = new SimpleDateFormat("HH:mm", Locale.US);
        Notification.Builder builder = android.os.Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(c, Reminders.CHANNEL) : new Notification.Builder(c);
        builder.setSmallIcon(R.drawable.ic_stat_tempo)
                .setContentTitle(title)
                // The header already counts down to the start ("in 4m"), so the text gives the slot.
                .setContentText(clock.format(new Date(start)) + "–" + clock.format(new Date(end))
                        + (timerBusy ? " · Finish your open session first" : " · Tap to start focusing"))
                .setCategory(Notification.CATEGORY_REMINDER)
                .setContentIntent(open)
                .setAutoCancel(true)
                .setWhen(start).setShowWhen(true);
        manager.notify("task-reminder", (int) slotId, builder.build());
        return decision;
    }
}
