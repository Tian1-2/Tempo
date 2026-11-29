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
 * Re-armed after every re-plan, after each reminder, on app start, after a reboot and after the
 * clock, time zone or exact-alarm permission changes.
 */
public final class Reminders {
    public static final String CHANNEL = "task_reminders";
    static final String PREFS = "tempo_reminders";
    static final String ACTION_FIRE = "com.tempo.app.REMINDER";
    static final String EXTRA_SLOT = "scheduleId";
    public static final int[] LEAD_CHOICES = {0, 5, 10, 15};
    /** Slots already reminded, as "scheduleId:startMillis"; a moved slot is reminded again. */
    private static final String REMINDED = "reminded";
    private static final int REQUEST_CODE = 7506;

    /** All re-arming runs here, one at a time, so an older refresh cannot overwrite a newer one. */
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "reminders");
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
        NotificationChannel channel = new NotificationChannel(CHANNEL, "Task reminders", NotificationManager.IMPORTANCE_HIGH);
        channel.setDescription("A heads-up shortly before a planned task starts");
        NotificationManager manager = c.getSystemService(NotificationManager.class);
        if (manager != null) manager.createNotificationChannel(channel);
    }

    /** Re-arms the alarm on the reminders thread. Safe to call often. */
    public static void refresh(Context context) {
        refresh(context, null);
    }

    /** Like {@link #refresh(Context)}; {@code done} runs on the reminders thread afterwards, even on failure. */
    public static void refresh(Context context, Runnable done) {
        Context app = context.getApplicationContext();
        WORKER.execute(() -> {
            try { refreshSync(app); }
            catch (RuntimeException error) { android.util.Log.w("Reminders", "Could not re-arm the reminder", error); }
            finally { if (done != null) done.run(); }
        });
    }

    /** Records that this slot (at this start time) was reminded, so it is not armed again. */
    static synchronized void markReminded(Context c, long slotId, long start) {
        Set<String> reminded = new HashSet<>(prefs(c).getStringSet(REMINDED, new HashSet<>()));
        reminded.add(slotId + ":" + start);
        prune(reminded, System.currentTimeMillis());
        prefs(c).edit().putStringSet(REMINDED, reminded).remove("notifiedSlot").remove("notifiedStart").apply();
    }

    /** Drops slots that have started; the query below never returns them again. */
    private static void prune(Set<String> reminded, long now) {
        reminded.removeIf(key -> {
            int colon = key.indexOf(':');
            try { return colon < 0 || Long.parseLong(key.substring(colon + 1)) <= now; }
            catch (NumberFormatException bad) { return true; }
        });
    }

    static synchronized void refreshSync(Context c) {
        RepositoryProvider.init(c);
        AlarmManager alarms = c.getSystemService(AlarmManager.class);
        if (alarms == null) return;
        PendingIntent existing = PendingIntent.getBroadcast(c, REQUEST_CODE, fireIntent(c, -1),
                PendingIntent.FLAG_NO_CREATE | PendingIntent.FLAG_IMMUTABLE);
        if (existing != null) { alarms.cancel(existing); existing.cancel(); }
        if (!enabled(c)) return;
        long now = System.currentTimeMillis();
        long lead = leadMinutes(c) * 60_000L;
        Set<String> reminded = new HashSet<>(prefs(c).getStringSet(REMINDED, new HashSet<>()));
        prune(reminded, now);
        try (Cursor cur = RepositoryProvider.getDatabaseHelper().getReadableDatabase().rawQuery(
                "SELECT s.schedule_id, s.start_time FROM schedule_items s JOIN tasks t ON t.task_id = s.task_id "
                        + "WHERE s.status = 'PLANNED' AND t.archived = 0 AND t.status IN ('PENDING','IN_PROGRESS') AND s.start_time > ? "
                        // No second reminder for the next part of the same task right after its break.
                        + "AND NOT EXISTS (SELECT 1 FROM schedule_items p WHERE p.task_id = s.task_id "
                        + "AND p.schedule_id <> s.schedule_id AND p.status IN ('PLANNED','COMPLETED') "
                        + "AND p.end_time <= s.start_time AND p.end_time >= s.start_time - 900000) "
                        + "ORDER BY s.start_time LIMIT 50", new String[]{String.valueOf(now)})) {
            while (cur.moveToNext()) {
                long id = cur.getLong(0), start = cur.getLong(1);
                if (reminded.contains(id + ":" + start)) continue; // already reminded
                long at = Math.max(now + 1_000L, start - lead);
                PendingIntent fire = PendingIntent.getBroadcast(c, REQUEST_CODE, fireIntent(c, id),
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
                arm(alarms, at, fire);
                return;
            }
        }
    }

    private static void arm(AlarmManager alarms, long at, PendingIntent fire) {
        if (Build.VERSION.SDK_INT >= 31 && !alarms.canScheduleExactAlarms()) {
            alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, fire);
            return;
        }
        try {
            alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, fire);
        } catch (SecurityException revoked) {
            // The exact-alarm permission can be withdrawn between the check and the call.
            alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, fire);
        }
    }

    private static Intent fireIntent(Context c, long slotId) {
        return new Intent(c, ReminderReceiver.class).setAction(ACTION_FIRE).putExtra(EXTRA_SLOT, slotId);
    }
}
