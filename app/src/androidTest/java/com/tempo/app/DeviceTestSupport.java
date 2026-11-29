package com.tempo.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import androidx.test.platform.app.InstrumentationRegistry;

import com.tempo.app.repository.RepositoryProvider;

import java.util.Map;
import java.util.Set;

/** Shared helpers for device tests. Tests only add and remove their own rows and preferences. */
public final class DeviceTestSupport {
    private DeviceTestSupport() { }

    public static Context context() {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext().getApplicationContext();
        RepositoryProvider.init(context);
        return context;
    }

    public static SQLiteDatabase db() { return RepositoryProvider.getDatabaseHelper().getWritableDatabase(); }

    public static int count(String sql, String... args) {
        try (Cursor c = db().rawQuery(sql, args)) { c.moveToFirst(); return c.getInt(0); }
    }

    /** Waits up to {@code millis} for the condition, polling; returns whether it became true. */
    public static boolean eventually(long millis, java.util.function.BooleanSupplier condition) throws InterruptedException {
        long until = System.currentTimeMillis() + millis;
        while (System.currentTimeMillis() < until) {
            InstrumentationRegistry.getInstrumentation().waitForIdleSync();
            if (condition.getAsBoolean()) return true;
            Thread.sleep(100);
        }
        return condition.getAsBoolean();
    }

    /** Copy of a preferences file, so a test can restore whatever was there before it. */
    public static final class SavedPreferences {
        private final SharedPreferences prefs;
        private final Map<String, ?> values;
        public SavedPreferences(SharedPreferences prefs) { this.prefs = prefs; this.values = prefs.getAll(); }
        @SuppressWarnings("unchecked")
        public void restore() {
            SharedPreferences.Editor editor = prefs.edit().clear();
            for (Map.Entry<String, ?> e : values.entrySet()) {
                Object v = e.getValue();
                if (v instanceof String) editor.putString(e.getKey(), (String) v);
                else if (v instanceof Integer) editor.putInt(e.getKey(), (Integer) v);
                else if (v instanceof Long) editor.putLong(e.getKey(), (Long) v);
                else if (v instanceof Boolean) editor.putBoolean(e.getKey(), (Boolean) v);
                else if (v instanceof Float) editor.putFloat(e.getKey(), (Float) v);
                else if (v instanceof Set) editor.putStringSet(e.getKey(), (Set<String>) v);
            }
            editor.commit();
        }
    }
}
