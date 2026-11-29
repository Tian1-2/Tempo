package com.tempo.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.SystemClock;

import androidx.test.core.app.ActivityScenario;
import androidx.test.espresso.Espresso;
import androidx.test.espresso.action.ViewActions;
import androidx.test.espresso.matcher.ViewMatchers;
import androidx.test.ext.junit.runners.AndroidJUnit4;

import com.tempo.app.database.TaskDao;
import com.tempo.app.model.Task;
import com.tempo.app.repository.RepositoryProvider;
import com.tempo.app.scheduler.AutoScheduler;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * P1-03, P1-04, P1-07 on a real device: real SharedPreferences, SystemClock and boot counter,
 * and the focus timer page being rebuilt or closed while the start request is in flight.
 */
@RunWith(AndroidJUnit4.class)
public class FocusSessionDeviceTest {
    private Context context;
    private SharedPreferences prefs;
    private DeviceTestSupport.SavedPreferences saved;
    private TaskDao tasks;
    private int taskId = -1;

    @Before public void setUp() {
        context = DeviceTestSupport.context();
        prefs = context.getSharedPreferences(FocusSessionState.PREFS, Context.MODE_PRIVATE);
        saved = new DeviceTestSupport.SavedPreferences(prefs);
        prefs.edit().clear().commit();
        tasks = new TaskDao(RepositoryProvider.getDatabaseHelper());
        taskId = (int) tasks.insertTask(new Task("Device timer test", "Study", 30, 3, 3, 0));
    }

    @After public void tearDown() {
        if (taskId > 0) tasks.deleteTask(taskId);
        saved.restore();
    }

    private boolean hasSnapshot() {
        return DeviceTestSupport.count("SELECT COUNT(*) FROM learning_snapshots WHERE task_id=?", String.valueOf(taskId)) == 1;
    }
    private Intent timer() {
        return new Intent(context, FocusTimerActivity.class).putExtra("taskId", taskId).putExtra("title", "Device timer test");
    }

    @Test public void realClocksMeasureAndBootCounterIsKnown() throws Exception {
        FocusClock clock = FocusClock.of(context);
        assertTrue("the emulator exposes the boot counter", clock.bootCount() >= 0);
        assertEquals(FocusSessionState.Claim.STARTED, FocusSessionState.begin(prefs, taskId, clock));
        Thread.sleep(1200);
        long elapsed = FocusSessionState.elapsed(prefs, taskId, clock);
        assertTrue("real monotonic time is counted: " + elapsed, elapsed >= 1000 && elapsed < 10_000);
        assertTrue(FocusSessionState.isRunning(context));
    }

    /** A session written in an earlier boot (other boot count, start beyond today's uptime). */
    @Test public void sessionFromAnEarlierBootIsPausedAndUnblocksPlanning() throws Exception {
        FocusClock clock = FocusClock.of(context);
        long uptime = SystemClock.elapsedRealtime();
        prefs.edit().putInt("taskId", taskId).putString("sessionToken", "before-reboot")
                .putLong("elapsed", 12 * 60_000L).putLong("started", uptime + 3_600_000L)
                .putLong("startedWall", System.currentTimeMillis() - 30 * 60_000L)
                .putInt("startedBoot", Math.max(0, clock.bootCount() - 1)).putBoolean("timingTrusted", true).commit();
        assertFalse("after a restart the session no longer counts as running", FocusSessionState.isRunning(context));
        assertEquals("the 12 known minutes are kept", 12 * 60_000L, FocusSessionState.elapsed(prefs, taskId, clock));
        assertTrue(FocusSessionState.needsReview(prefs));
        assertFalse(prefs.getBoolean("timingTrusted", true));
        assertEquals("same token: saving it later cannot create a second record", "before-reboot", FocusSessionState.token(prefs));
        // The scheduler is not blocked by the stale session.
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<String> failure = new AtomicReference<>();
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().runOnMainSync(() ->
                AutoScheduler.replan(context, new AutoScheduler.Listener() {
                    @Override public void onScheduled(com.tempo.app.scheduler.ScheduleGenerator.Result result) { done.countDown(); }
                    @Override public void onFailed(String message) { failure.set(message); done.countDown(); }
                }));
        assertTrue(done.await(20, TimeUnit.SECONDS));
        assertFalse("planning is not refused because of a timer", AutoScheduler.TIMER_ACTIVE.equals(failure.get()));
    }

    @Test public void wallClockChangeKeepsMonotonicTimeOnly() throws Exception {
        FocusClock clock = FocusClock.of(context);
        FocusSessionState.begin(prefs, taskId, clock);
        Thread.sleep(1500);
        // As if the user had set the clock forward by an hour after starting.
        prefs.edit().putLong("startedWall", prefs.getLong("startedWall", 0) - 3_600_000L).commit();
        assertEquals(FocusSessionState.Recovery.CLOCK_CHANGED, FocusSessionState.normalize(prefs, clock));
        long kept = FocusSessionState.elapsed(prefs, taskId, clock);
        assertTrue("only the measured ~1.5 s, not an hour: " + kept, kept >= 1000 && kept < 10_000);
    }

    /** Start tapped, then the page is rotated or closed before the request finishes. */
    @Test public void rotationOrExitWhileStartingNeverSplitsSessionAndSnapshot() throws Exception {
        for (boolean close : new boolean[]{false, true}) {
            prefs.edit().clear().commit();
            RepositoryProvider.getDatabaseHelper().getWritableDatabase()
                    .delete("learning_snapshots", "task_id=?", new String[]{String.valueOf(taskId)});
            try (ActivityScenario<FocusTimerActivity> page = ActivityScenario.launch(timer())) {
                Espresso.onView(ViewMatchers.withText("Start focus")).perform(ViewActions.click());
                if (close) page.close(); else page.recreate();
                // Settled: the in-flight request either claimed (session and snapshot) or did nothing.
                assertTrue((close ? "closed" : "rotated") + ": the start request settles consistently",
                        DeviceTestSupport.eventually(8000, () -> (FocusSessionState.owner(prefs) == taskId) == hasSnapshot()));
                Thread.sleep(1000);
                boolean owned = FocusSessionState.owner(prefs) == taskId;
                assertEquals((close ? "closed" : "rotated") + ": still consistent a second later (no late claim)",
                        owned, hasSnapshot());
                if (!close && owned) {
                    long started = prefs.getLong("started", 0);
                    String token = FocusSessionState.token(prefs);
                    try (ActivityScenario<FocusTimerActivity> again = ActivityScenario.launch(timer())) {
                        // launch() returns once the page is resumed and has drawn its first state.
                        assertEquals("reopening the timer does not restart it", started, prefs.getLong("started", 0));
                        assertEquals(token, FocusSessionState.token(prefs));
                    }
                }
            }
        }
    }

    /** P1-R02: a timer that really started is not lost or restarted by rotating its page. */
    @Test public void startedTimerSurvivesRotation() throws Exception {
        try (ActivityScenario<FocusTimerActivity> page = ActivityScenario.launch(timer())) {
            Espresso.onView(ViewMatchers.withText("Start focus")).perform(ViewActions.click());
            assertTrue("the timer starts", DeviceTestSupport.eventually(8000, () -> FocusSessionState.isRunning(prefs) && hasSnapshot()));
            long started = prefs.getLong("started", 0);
            String token = FocusSessionState.token(prefs);
            page.recreate();
            Thread.sleep(1000);
            assertTrue("still running after rotation", FocusSessionState.isRunning(prefs));
            assertEquals("same start", started, prefs.getLong("started", 0));
            assertEquals("same session", token, FocusSessionState.token(prefs));
            Espresso.onView(ViewMatchers.withText("Pause")).check(androidx.test.espresso.assertion.ViewAssertions.matches(ViewMatchers.isDisplayed()));
        }
    }

    @Test public void otherTaskCannotTakeTheTimer() {
        int other = (int) tasks.insertTask(new Task("Device timer other", "Study", 30, 3, 3, 0));
        try {
            FocusClock clock = FocusClock.of(context);
            assertEquals(FocusSessionState.Claim.STARTED, FocusSessionState.begin(prefs, taskId, clock));
            assertEquals(FocusSessionState.Claim.OTHER_TASK, FocusSessionState.begin(prefs, other, clock));
            assertEquals(taskId, FocusSessionState.owner(prefs));
            String token = FocusSessionState.token(prefs);
            assertNotNull(token);
            assertFalse("an old page's token cannot clear it", FocusSessionState.clear(prefs, taskId, "stale-token"));
            assertTrue(FocusSessionState.clear(prefs, taskId, token));
        } finally { tasks.deleteTask(other); }
    }
}
