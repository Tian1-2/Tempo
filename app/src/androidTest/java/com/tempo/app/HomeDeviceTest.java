package com.tempo.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.SharedPreferences;
import android.webkit.WebView;

import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;

import com.tempo.app.database.TaskDao;
import com.tempo.app.database.UserProfileDao;
import com.tempo.app.model.Task;
import com.tempo.app.model.UserProfile;
import com.tempo.app.repository.RepositoryProvider;
import com.tempo.app.scheduler.AutoScheduler;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.lang.reflect.Field;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/** P2-R04 / P2-R05 on a real device, with the real WebView page. */
@RunWith(AndroidJUnit4.class)
public class HomeDeviceTest {
    private Context context;
    private SharedPreferences home;
    private DeviceTestSupport.SavedPreferences savedHome;
    private TaskDao tasks;
    private int taskId = -1;
    private boolean addedProfile;

    @Before public void setUp() {
        context = DeviceTestSupport.context();
        home = context.getSharedPreferences("tempo_home", Context.MODE_PRIVATE);
        savedHome = new DeviceTestSupport.SavedPreferences(home);
        tasks = new TaskDao(RepositoryProvider.getDatabaseHelper());
        UserProfileDao profiles = new UserProfileDao(RepositoryProvider.getDatabaseHelper());
        if (profiles.getProfile() == null) {
            UserProfile p = new UserProfile(); p.setWakeTime("00:05"); p.setSleepTime("23:55"); p.setFocusDuration(25);
            p.setBreakDuration(5); p.setDailyCapacity(600); p.setPreferredStartTime("09:00");
            profiles.saveProfile(p);
            addedProfile = true;
        }
    }

    @After public void tearDown() {
        if (taskId > 0) tasks.deleteTask(taskId);
        if (addedProfile) DeviceTestSupport.db().delete("user_profile", null, null);
        savedHome.restore();
    }

    private static Object field(Object target, String name) {
        try { Field f = target.getClass().getDeclaredField(name); f.setAccessible(true); return f.get(target); }
        catch (ReflectiveOperationException e) { throw new AssertionError(e); }
    }
    private static void setField(Object target, String name, Object value) {
        try { Field f = target.getClass().getDeclaredField(name); f.setAccessible(true); f.set(target, value); }
        catch (ReflectiveOperationException e) { throw new AssertionError(e); }
    }
    private static String json(ActivityScenario<HomeActivity> page) {
        AtomicReference<String> out = new AtomicReference<>();
        page.onActivity(a -> out.set((String) field(a, "json")));
        return out.get();
    }
    private static boolean ready(ActivityScenario<HomeActivity> page) {
        AtomicReference<Boolean> out = new AtomicReference<>(false);
        page.onActivity(a -> out.set((Boolean) field(a, "pageReady") && field(a, "json") != null));
        return out.get();
    }

    /** The review is marked as seen only after the page has really drawn it, for its own day. */
    private static String pageText(ActivityScenario<HomeActivity> page) throws InterruptedException {
        AtomicReference<String> text = new AtomicReference<>();
        page.onActivity(a -> ((WebView) field(a, "web")).evaluateJavascript("document.body.innerText", text::set));
        DeviceTestSupport.eventually(3_000, () -> text.get() != null);
        return text.get() == null ? "" : text.get();
    }

    @Test public void reviewIsMarkedOnlyWhenThePageShowsIt() throws Exception {
        home.edit().remove("greetedDate").commit();
        java.util.Calendar now = java.util.Calendar.getInstance();
        String today = new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(now.getTime());
        boolean due = com.tempo.app.home.MorningReview.due(now.get(java.util.Calendar.HOUR_OF_DAY), today, "");
        try (ActivityScenario<HomeActivity> page = ActivityScenario.launch(HomeActivity.class)) {
            assertTrue("page loads", DeviceTestSupport.eventually(15_000, () -> ready(page)));
            if (due) {
                // Morning: the page opens the review by itself; the day is marked once it is drawn.
                assertTrue("marked after the review was drawn",
                        DeviceTestSupport.eventually(5_000, () -> today.equals(home.getString("greetedDate", ""))));
                assertTrue("and the review is really on screen", pageText(page).contains("Start my day"));
            } else {
                Thread.sleep(1_000);
                assertEquals("nothing due, nothing drawn, nothing marked", "", home.getString("greetedDate", ""));
            }
            // Hand the page a review for the next day without drawing it: not marked yet.
            java.util.Calendar next = (java.util.Calendar) now.clone(); next.add(java.util.Calendar.DATE, 1);
            String tomorrow = new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(next.getTime());
            String withReview = new JSONObject(json(page)).put("showReview", true).put("dayKey", tomorrow).toString();
            page.onActivity(a -> setField(a, "json", withReview));
            Thread.sleep(500);
            assertTrue("data that was not drawn is not marked", !tomorrow.equals(home.getString("greetedDate", "")));
            page.onActivity(a -> ((WebView) field(a, "web")).evaluateJavascript("window.tempoRender(false)", null));
            assertTrue("drawing the review marks exactly its day",
                    DeviceTestSupport.eventually(5_000, () -> tomorrow.equals(home.getString("greetedDate", ""))));
            assertTrue("the review is on screen", pageText(page).contains("Start my day"));
        }
    }

    /** A plan saved in the background reaches Home without leaving the page. */
    @Test public void backgroundPlanRefreshesHome() throws Exception {
        // Home lists today's slots; late in the evening a new task may only fit tomorrow.
        org.junit.Assume.assumeTrue(java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY) < 22);
        String title = "Home refresh " + UUID.randomUUID().toString().substring(0, 6);
        try (ActivityScenario<HomeActivity> page = ActivityScenario.launch(HomeActivity.class)) {
            assertTrue("page loads", DeviceTestSupport.eventually(15_000, () -> ready(page)));
            assertTrue("not shown before it exists", !json(page).contains(title));
            taskId = (int) tasks.insertTask(new Task(title, "Work", 20, 3, 3, 0));
            androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> AutoScheduler.replan(context, null));
            assertTrue("Home shows the newly planned task by itself",
                    DeviceTestSupport.eventually(20_000, () -> json(page) != null && json(page).contains(title)));
        }
    }
}
