package com.tempo.app.reminders;

import android.Manifest;
import android.app.AlarmManager;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.os.Build;

import com.tempo.app.repository.RepositoryProvider;

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * "Up next" reminders: one alarm for the next planned slot, {@link #leadMinutes} before it starts.
 * Re-armed after every re-plan, after each reminder, on app start and after a reboot.
 */
public final class Reminders {
    public static final String CHANNEL = "task_reminders";
    static final String PREFS = "tempo_reminders";
    static final String ACTION_FIRE = "com.tempo.app.REMINDER";
    static final String EXTRA_SLOT = "scheduleId";
    /** The version of the alarm: the slot's start and reminder time, and the lead, when it was armed (P1-05). */
    static final String EXTRA_START = "expectedStart", EXTRA_AT = "expectedAt", EXTRA_LEAD = "leadMinutes";
    private static final String KEY_NOTIFIED = "notifiedSlots", KEY_BLOCKED = "blockedSlots";
    public static final int[] LEAD_CHOICES = {0, 5, 10, 15};

    static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "tempo-reminders");
        thread.setDaemon(true);
        return thread;
    });

    private Reminders() { }

    public static SharedPreferences prefs(Context c) { return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE); }
    public static boolean enabled(Context c) { return prefs(c).getBoolean("enabled", true); }
    public static int leadMinutes(Context c) { return prefs(c).getInt("lead", 5); }

    public static void setEnabled(Context c, boolean on) { prefs(c).edit().putBoolean("enabled", on).apply(); refresh(c); }
    public static void setLeadMinutes(Context c, int minutes) { prefs(c).edit().putInt("lead", minutes).apply(); refresh(c); }

    /** Android 13+ needs the runtime permission before notifications can show. */
    public static boolean canNotify(Context c) {
        return Build.VERSION.SDK_INT < 33
                || c.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED;
    }

    static void ensureChannel(Context c) {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager manager = c.getSystemService(NotificationManager.class);
        if (manager == null) return;
        NotificationChannel channel = new NotificationChannel(CHANNEL, "Task reminders", NotificationManager.IMPORTANCE_HIGH);
        channel.setDescription("A heads-up shortly before a planned task starts");
        manager.createNotificationChannel(channel);
    }

    /** Re-arms the alarm on a serialized background thread. Safe to call often. */
    public static void refresh(Context context) {
        Context app = context.getApplicationContext();
        EXECUTOR.execute(() -> refreshSync(app));
    }

    static synchronized void markNotified(Context c, long slotId, long start, long now) {
        Set<String> active = active(c, KEY_NOTIFIED, now);
        active.add(slotKey(slotId, start));
        Set<String> blocked = active(c, KEY_BLOCKED, now);
        blocked.remove(slotKey(slotId, start));
        prefs(c).edit().putStringSet(KEY_NOTIFIED, active).putStringSet(KEY_BLOCKED, blocked)
                .remove("notifiedSlot").remove("notifiedStart").apply();
    }

    /**
     * A valid reminder that could not be shown because notifications are off (P2-R09). It is not
     * "sent", but it is not armed again either (no alarm every second); once notifications are
     * possible again the blocked list is dropped and upcoming reminders are armed normally.
     */
    static synchronized void markBlocked(Context c, long slotId, long start, long now) {
        Set<String> blocked = active(c, KEY_BLOCKED, now);
        blocked.add(slotKey(slotId, start));
        prefs(c).edit().putStringSet(KEY_BLOCKED, blocked).apply();
    }

    /** Entries kept while a delivery of that reminder may still arrive (ReminderCheck.remembered, P2-R08). */
    private static Set<String> active(Context c, String key, long now) {
        SharedPreferences p = prefs(c);
        Set<String> kept = new HashSet<>();
        Set<String> saved = p.getStringSet(key, null);
        if (saved != null) {
            for (String entry : saved) {
                int colon = entry.indexOf(':');
                if (colon <= 0) continue;
                try {
                    long start = Long.parseLong(entry.substring(colon + 1));
                    if (ReminderCheck.remembered(start, now)) kept.add(entry);
                } catch (NumberFormatException ignored) { }
            }
        }
        if (KEY_NOTIFIED.equals(key)) {
            long legacySlot = p.getLong("notifiedSlot", -1);
            long legacyStart = p.getLong("notifiedStart", -1);
            if (legacySlot >= 0 && ReminderCheck.remembered(legacyStart, now)) kept.add(slotKey(legacySlot, legacyStart));
        }
        return kept;
    }

    static synchronized boolean wasNotified(Context c, long slotId, long start, long now) {
        return active(c, KEY_NOTIFIED, now).contains(slotKey(slotId, start));
    }

    /**
     * Whether a notification would really appear (P2-R09): the runtime permission (Android 13+), the
     * app's notification switch and the reminders channel all allow it.
     */
    static boolean deliverable(Context c) {
        if (!canNotify(c)) return false;
        NotificationManager manager = c.getSystemService(NotificationManager.class);
        if (manager == null || !manager.areNotificationsEnabled()) return false;
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel channel = manager.getNotificationChannel(CHANNEL);
            if (channel != null && channel.getImportance() == NotificationManager.IMPORTANCE_NONE) return false;
        }
        return true;
    }

    /** Whether the saved plan predates a change (P1-08); automatic slots are then not reminded. */
    static boolean planDirty() {
        return com.tempo.app.scheduler.ScheduleState.read(
                RepositoryProvider.getDatabaseHelper().getReadableDatabase()).dirty();
    }

    private static String slotKey(long slotId, long start) {
        return slotId + ":" + start;
    }

    static synchronized void refreshSync(Context c) {
        RepositoryProvider.init(c);
        AlarmManager alarms = c.getSystemService(AlarmManager.class);
        if (alarms == null) return;
        Intent cancelIntent = new Intent(c, ReminderReceiver.class).setAction(ACTION_FIRE);
        PendingIntent existing = PendingIntent.getBroadcast(c, 7506, cancelIntent,
                PendingIntent.FLAG_NO_CREATE | PendingIntent.FLAG_IMMUTABLE);
        if (existing != null) {
            alarms.cancel(existing);
            existing.cancel();
        }
        if (!enabled(c)) return;
        long now = System.currentTimeMillis();
        int leadMinutes = leadMinutes(c);
        long lead = leadMinutes * 60_000L;
        // Notifications possible again: reminders that were held back are considered afresh (P2-R09).
        if (deliverable(c)) prefs(c).edit().remove(KEY_BLOCKED).apply();
        android.content.SharedPreferences timer = c.getSharedPreferences(com.tempo.app.FocusSessionState.PREFS, Context.MODE_PRIVATE);
        int running = com.tempo.app.FocusSessionState.isRunning(timer) ? com.tempo.app.FocusSessionState.owner(timer) : Integer.MIN_VALUE;
        ReminderCheck.Next next = ReminderCheck.next(RepositoryProvider.getDatabaseHelper().getReadableDatabase(), now,
                active(c, KEY_NOTIFIED, now), active(c, KEY_BLOCKED, now), planDirty(), running,
                new com.tempo.app.database.UserProfileDao(RepositoryProvider.getDatabaseHelper()).getProfile());
        if (next == null) return;
        long at = Math.max(now + 1_000L, next.start - lead);
        PendingIntent fire = pendingFor(c, next.id, next.start, at, leadMinutes);
        if (Build.VERSION.SDK_INT >= 31 && !alarms.canScheduleExactAlarms()) {
            alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, fire);
        } else {
            try {
                alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, fire);
            } catch (SecurityException denied) {
                alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, fire);
            }
        }
    }

    private static PendingIntent pendingFor(Context c, long slotId, long start, long at, int leadMinutes) {
        Intent intent = new Intent(c, ReminderReceiver.class).setAction(ACTION_FIRE).putExtra(EXTRA_SLOT, slotId)
                .putExtra(EXTRA_START, start).putExtra(EXTRA_AT, at).putExtra(EXTRA_LEAD, leadMinutes);
        return PendingIntent.getBroadcast(c, 7506, intent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }
}
