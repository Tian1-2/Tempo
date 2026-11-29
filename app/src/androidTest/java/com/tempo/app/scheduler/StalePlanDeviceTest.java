package com.tempo.app.scheduler;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.tempo.app.DeviceTestSupport;
import com.tempo.app.FocusClock;
import com.tempo.app.FocusSessionState;
import com.tempo.app.database.TaskDao;
import com.tempo.app.database.UserProfileDao;
import com.tempo.app.model.Task;
import com.tempo.app.model.UserProfile;
import com.tempo.app.repository.RepositoryProvider;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * P1-08 on a real device: the real AutoScheduler (serial executor, main-thread callbacks) and the
 * database triggers. A plan blocked by a running timer stays stale and is planned once the session
 * ends; a successful plan clears it.
 */
@RunWith(AndroidJUnit4.class)
public class StalePlanDeviceTest {
    private Context context;
    private TaskDao tasks;
    private SharedPreferences timer;
    private DeviceTestSupport.SavedPreferences savedTimer;
    private int taskId = -1;
    private boolean addedProfile;

    @Before public void setUp() {
        context = DeviceTestSupport.context();
        tasks = new TaskDao(RepositoryProvider.getDatabaseHelper());
        timer = context.getSharedPreferences(FocusSessionState.PREFS, Context.MODE_PRIVATE);
        savedTimer = new DeviceTestSupport.SavedPreferences(timer);
        timer.edit().clear().commit();
        UserProfileDao profiles = new UserProfileDao(RepositoryProvider.getDatabaseHelper());
        if (profiles.getProfile() == null) {
            UserProfile p = new UserProfile(); p.setWakeTime("00:05"); p.setSleepTime("23:55"); p.setFocusDuration(25);
            p.setBreakDuration(5); p.setDailyCapacity(240); p.setPreferredStartTime("09:00");
            profiles.saveProfile(p);
            addedProfile = true;
        }
    }

    @After public void tearDown() {
        if (taskId > 0) tasks.deleteTask(taskId);
        if (addedProfile) DeviceTestSupport.db().delete("user_profile", null, null);
        savedTimer.restore();
        String failure = replan();
        if (failure != null && !AutoScheduler.NO_PROFILE.equals(failure)) throw new AssertionError("clean-up plan failed: " + failure);
    }

    private static boolean dirty() { return ScheduleState.read(DeviceTestSupport.db()).dirty(); }

    /** Runs the real AutoScheduler and waits for its callback; returns the failure or null. */
    private String replan() {
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<String> failure = new AtomicReference<>();
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> AutoScheduler.replan(context, new AutoScheduler.Listener() {
            @Override public void onScheduled(ScheduleGenerator.Result result) { done.countDown(); }
            @Override public void onFailed(String message) { failure.set(message); done.countDown(); }
        }));
        try { assertTrue(done.await(30, TimeUnit.SECONDS)); } catch (InterruptedException e) { throw new AssertionError(e); }
        return failure.get();
    }

    @Test public void savedChangeStaysStaleUntilAPlanSucceeds() throws Exception {
        taskId = (int) tasks.insertTask(new Task("Device stale plan", "Work", 45, 3, 3, 0));
        assertTrue("a saved task marks the plan stale", dirty());
        assertEquals(null, replan());
        assertFalse("a successful plan clears it", dirty());

        // A running timer blocks planning: the change stays stale and nothing is lost.
        assertTrue(FocusSessionState.begin(timer, taskId, FocusClock.of(context)).owned());
        Task edited = tasks.getTaskById(taskId); edited.setEstimatedDuration(60); tasks.updateTask(edited);
        assertEquals(AutoScheduler.TIMER_ACTIVE, replan());
        assertTrue("blocked plan keeps the stale mark", dirty());
        assertEquals("the saved edit is kept", 60, tasks.getTaskById(taskId).getEstimatedDuration());

        // The session ends; the next app start / Home visit retries through ensureFresh.
        FocusSessionState.clear(timer, taskId, FocusSessionState.token(timer));
        AutoScheduler.ensureFresh(context);
        assertTrue("retried and planned after the session ended", DeviceTestSupport.eventually(20_000, () -> !dirty()));
    }
}
