package com.tempo.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.content.Context;

import androidx.test.core.app.ActivityScenario;
import androidx.test.espresso.Espresso;
import androidx.test.espresso.action.ViewActions;
import androidx.test.espresso.matcher.ViewMatchers;
import androidx.test.ext.junit.runners.AndroidJUnit4;

import com.tempo.app.repository.RepositoryProvider;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.util.UUID;

/** P1-06 on a real device: Save tapped repeatedly, the page rebuilt right after Save. */
@RunWith(AndroidJUnit4.class)
public class AddTaskDeviceTest {
    private String title;

    @Before public void setUp() {
        DeviceTestSupport.context();
        title = "Device add " + UUID.randomUUID().toString().substring(0, 8);
    }

    @After public void tearDown() {
        com.tempo.app.database.TaskDao dao = new com.tempo.app.database.TaskDao(RepositoryProvider.getDatabaseHelper());
        try (android.database.Cursor c = DeviceTestSupport.db().rawQuery("SELECT task_id FROM tasks WHERE title=?", new String[]{title})) {
            while (c.moveToNext()) dao.deleteTask(c.getInt(0));
        }
    }

    private int saved(String name) { return DeviceTestSupport.count("SELECT COUNT(*) FROM tasks WHERE title=?", name); }

    private void fill(String name) {
        Espresso.onView(ViewMatchers.withHint("Task name")).perform(ViewActions.replaceText(name));
        Espresso.closeSoftKeyboard();
    }

    @Test public void rotationRightAfterSaveCreatesOneTask() throws Exception {
        try (ActivityScenario<AddTaskActivity> page = ActivityScenario.launch(AddTaskActivity.class)) {
            fill(title);
            Espresso.onView(ViewMatchers.withText("Save and plan")).perform(ViewActions.click());
            page.recreate(); // before or after the insert committed
            assertTrue(DeviceTestSupport.eventually(8000, () -> saved(title) == 1));
            Thread.sleep(1500);
            page.recreate(); // and again on the next screen
            Thread.sleep(1500);
            assertEquals("one Save is one task, whatever the rotations", 1, saved(title));
        }
    }

    @Test public void fastDoubleTapCreatesOneTask() throws Exception {
        try (ActivityScenario<AddTaskActivity> page = ActivityScenario.launch(AddTaskActivity.class)) {
            fill(title);
            // Two taps delivered straight to the button, before its first tap can disable it.
            Espresso.onView(ViewMatchers.withText("Save and plan")).perform(new androidx.test.espresso.ViewAction() {
                @Override public org.hamcrest.Matcher<android.view.View> getConstraints() { return ViewMatchers.isDisplayed(); }
                @Override public String getDescription() { return "tap twice at once"; }
                @Override public void perform(androidx.test.espresso.UiController ui, android.view.View view) {
                    view.performClick(); view.performClick();
                }
            });
            assertTrue(DeviceTestSupport.eventually(8000, () -> saved(title) >= 1));
            Thread.sleep(1500);
            assertEquals(1, saved(title));
        }
    }

    @Test public void separatePagesMayCreateTasksWithTheSameName() throws Exception {
        for (int i = 0; i < 2; i++) {
            try (ActivityScenario<AddTaskActivity> page = ActivityScenario.launch(AddTaskActivity.class)) {
                fill(title);
                Espresso.onView(ViewMatchers.withText("Save and plan")).perform(ViewActions.click());
                int expected = i + 1;
                assertTrue(DeviceTestSupport.eventually(8000, () -> saved(title) == expected));
            }
        }
        assertEquals("two separate add actions, two tasks with the same name", 2, saved(title));
    }

    /** P3-R20: an estimate beyond a week is refused before anything is saved. */
    @Test public void outOfRangeEstimateSavesNothing() throws Exception {
        try (ActivityScenario<AddTaskActivity> page = ActivityScenario.launch(AddTaskActivity.class)) {
            fill(title);
            Espresso.onView(ViewMatchers.withHint("min")).perform(ViewActions.replaceText("20000"));
            Espresso.closeSoftKeyboard();
            Espresso.onView(ViewMatchers.withText("Save and plan")).perform(ViewActions.click());
            Thread.sleep(1500);
            assertEquals("nothing saved", 0, saved(title));
            Espresso.onView(ViewMatchers.withText("Save and plan")).check(androidx.test.espresso.assertion.ViewAssertions.matches(ViewMatchers.isEnabled()));
        }
    }
}
