package android.content;
import java.util.HashMap;
import java.util.Map;
public class Context {
    public static final int MODE_PRIVATE = 0;
    private static final Map<String, MemoryPreferences> PREFS = new HashMap<>();
    public Context getApplicationContext() { return this; }
    /** Test-only: one in-memory store per name for the whole JVM, like one app process. */
    public SharedPreferences getSharedPreferences(String name, int mode) {
        synchronized (PREFS) { return PREFS.computeIfAbsent(name, n -> new MemoryPreferences()); }
    }
    public ContentResolver getContentResolver() { return new ContentResolver(); }
}
