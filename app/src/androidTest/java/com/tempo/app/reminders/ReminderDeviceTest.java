package com.tempo.app.reminders;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.service.notification.StatusBarNotification;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.tempo.app.DeviceTestSupport;
import com.tempo.app.database.TaskDao;
import com.tempo.app.model.ScheduleItem;
import com.tempo.app.model.Task;
import com.tempo.app.repository.RepositoryProvider;
import com.tempo.app.scheduler.ScheduleState;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** P1-05 on a real device: real notifications and AlarmManager. */
@RunWith(AndroidJUnit4.class)
public class ReminderDeviceTest {
    private static final long MINUTE = 60_000L;
    private Context context;
    private NotificationManager notifications;
    private DeviceTestSupport.SavedPreferences savedReminders;
    private TaskDao tasks;
    private int taskId;
    private long slotId, start;

    @Before public void setUp() {
        context = DeviceTestSupport.context();
        if (Build.VERSION.SDK_INT >= 33) InstrumentationRegistry.getInstrumentation().getUiAutomation()
                .grantRuntimePermission(context.getPackageName(), Manifest.permission.POST_NOTIFICATIONS);
        notifications = context.getSystemService(NotificationManager.class);
        SharedPreferences prefs = Reminders.prefs(context);
        savedReminders = new DeviceTestSupport.SavedPreferences(prefs);
        prefs.edit().putBoolean("enabled", true).putInt("lead", 5).commit();
        tasks = new TaskDao(RepositoryProvider.getDatabaseHelper());
        taskId = (int) tasks.insertTask(new Task("Device reminder test", "Study", 60, 3, 3, 0));
        // A manual slot four minutes from now, so the plan's stale state does not matter.
        start = (System.currentTimeMillis() / MINUTE + 4) * MINUTE;
        ScheduleItem slot = new ScheduleItem(); slot.setTaskId(taskId);
        slot.setScheduledDate(new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date(start)));
        slot.setStartTime(start); slot.setEndTime(start + 30 * MINUTE); slot.setManuallyEdited(true); slot.setStatus("PLANNED");
        slotId = new com.tempo.app.database.ScheduleDao(RepositoryProvider.getDatabaseHelper()).insertScheduleItem(slot);
        notifications.cancel("task-reminder", (int) slotId);
    }

    @After public void tearDown() {
        notifications.cancel("task-reminder", (int) slotId);
        tasks.deleteTask(taskId);
        savedReminders.restore();
        Reminders.refreshSync(context);
    }

    private boolean shown() {
        for (StatusBarNotification n : notifications.getActiveNotifications())
            if ("task-reminder".equals(n.getTag()) && n.getId() == (int) slotId) return true;
        return false;
    }

    @Test public void currentAlarmNotifiesOnceStaleOnesNever() throws Exception {
        long at = start - 5 * MINUTE;
        // An alarm armed for 5 minutes before the slot, delivered now (within its minute).
        assertEquals(ReminderCheck.Decision.FIRE, ReminderReceiver.post(context, slotId, start, System.currentTimeMillis(), 5));
        // notify() is delivered asynchronously (and rate-limited), so wait for it to appear.
        assertTrue("the current alarm shows its reminder", DeviceTestSupport.eventually(5000, this::shown));
        notifications.cancel("task-reminder", (int) slotId);
        // cancel() is asynchronous too: wait until the first reminder is really gone.
        assertTrue("the first reminder can be dismissed", DeviceTestSupport.eventually(5000, () -> !shown()));
        assertEquals("the same alarm delivered again", ReminderCheck.Decision.DUPLICATE,
                ReminderReceiver.post(context, slotId, start, System.currentTimeMillis(), 5));
        Thread.sleep(1500);
        assertFalse("a repeated delivery shows nothing", shown());

        // The slot is moved: an alarm still carrying the old start stays silent.
        ContentValues moved = new ContentValues(); moved.put("start_time", start + 240 * MINUTE); moved.put("end_time", start + 270 * MINUTE);
        DeviceTestSupport.db().update("schedule_items", moved, "schedule_id=?", new String[]{String.valueOf(slotId)});
        assertEquals(ReminderCheck.Decision.MOVED, ReminderReceiver.post(context, slotId, start, at, 5));
        Thread.sleep(1500); // anything wrongly posted would have arrived by now
        assertFalse("no reminder at the old time for the new slot", shown());
        assertFalse("and the new slot is not marked as reminded", Reminders.wasNotified(context, slotId, start + 240 * MINUTE, System.currentTimeMillis()));

        // Lead changed to 15 minutes after the alarm was armed.
        Reminders.prefs(context).edit().putInt("lead", 15).commit();
        assertEquals(ReminderCheck.Decision.LEAD_CHANGED, ReminderReceiver.post(context, slotId, start + 240 * MINUTE, start + 235 * MINUTE, 5));
        // Task archived / completed / deleted.
        tasks.archiveTask(taskId);
        assertEquals(ReminderCheck.Decision.GONE, ReminderReceiver.post(context, slotId, start + 240 * MINUTE, start + 225 * MINUTE, 15));
        Thread.sleep(1500);
        assertFalse("an archived task's alarm shows nothing", shown());
    }

    /** What BootReceiver runs after a restart: the next valid reminder is armed again. */
    @Test public void nextReminderIsArmedAgain() {
        Intent probe = new Intent(context, ReminderReceiver.class).setAction(Reminders.ACTION_FIRE);
        PendingIntent armed = PendingIntent.getBroadcast(context, 7506, probe, PendingIntent.FLAG_NO_CREATE | PendingIntent.FLAG_IMMUTABLE);
        if (armed != null) { context.getSystemService(android.app.AlarmManager.class).cancel(armed); armed.cancel(); }
        Reminders.refreshSync(context);
        assertNotNull("an alarm is armed for the upcoming slot",
                PendingIntent.getBroadcast(context, 7506, probe, PendingIntent.FLAG_NO_CREATE | PendingIntent.FLAG_IMMUTABLE));
        assertTrue("the plan state is readable on the device", ScheduleState.read(DeviceTestSupport.db()).revision > 0);
    }
}
