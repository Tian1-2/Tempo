package com.tempo.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.widget.EditText;

import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;

import com.tempo.app.database.UserProfileDao;
import com.tempo.app.model.UserProfile;
import com.tempo.app.repository.RepositoryProvider;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.lang.reflect.Field;
import java.util.concurrent.atomic.AtomicReference;

/** P2-R14 on a real device: unsaved routine edits survive a rebuilt page and are not overwritten. */
@RunWith(AndroidJUnit4.class)
public class ProfileDeviceTest {
    private static Object field(Object target, String name) {
        try { Field f = target.getClass().getDeclaredField(name); f.setAccessible(true); return f.get(target); }
        catch (ReflectiveOperationException e) { throw new AssertionError(e); }
    }
    private static EditText input(ProfileSettingsActivity page, String fieldName) {
        return (EditText) field(field(page, fieldName), "input");
    }

    @Test public void unsavedEditsSurviveRotation() throws Exception {
        DeviceTestSupport.context();
        UserProfile before = new UserProfileDao(RepositoryProvider.getDatabaseHelper()).getProfile();
        try (ActivityScenario<ProfileSettingsActivity> page = ActivityScenario.launch(ProfileSettingsActivity.class)) {
            Thread.sleep(1500); // the saved profile has been read into the form
            String focus = before != null && before.getFocusDuration() == 45 ? "50" : "45";
            // Typed into a focused field, as the keyboard does (only focused edits count as changes).
            page.onActivity(a -> { EditText e = input(a, "focus"); e.requestFocus(); e.setText(focus); });
            page.onActivity(a -> { EditText e = input(a, "wake"); e.requestFocus(); e.setText("06:4"); }); // half-typed
            page.recreate();
            Thread.sleep(1500); // the profile read of the rebuilt page has finished
            AtomicReference<String> focusText = new AtomicReference<>(), wakeText = new AtomicReference<>();
            AtomicReference<Boolean> dirty = new AtomicReference<>();
            page.onActivity(a -> {
                focusText.set(input(a, "focus").getText().toString());
                wakeText.set(input(a, "wake").getText().toString());
                dirty.set((Boolean) field(a, "dirty"));
            });
            assertEquals("the edited focus length is kept", focus, focusText.get());
            assertEquals("even half-typed input is kept", "06:4", wakeText.get());
            assertTrue("still marked unsaved", dirty.get());
        }
        UserProfile after = new UserProfileDao(RepositoryProvider.getDatabaseHelper()).getProfile();
        assertEquals("nothing was saved behind the user's back",
                before == null ? -1 : before.getFocusDuration(), after == null ? -1 : after.getFocusDuration());
    }
}
