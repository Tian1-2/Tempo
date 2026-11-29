package android.content;
import java.util.*;
/** Test-only in-memory SharedPreferences; an edit is applied atomically on commit, like Android's. */
public final class MemoryPreferences implements SharedPreferences {
    private final Map<String, Object> values = new HashMap<>();
    /** Test switch: commit() fails (returns false, nothing written), like a full or broken disk. */
    public volatile boolean failCommits;
    public synchronized Map<String, ?> getAll() { return new HashMap<>(values); }
    public synchronized String getString(String k, String d) { Object v = values.get(k); return v == null ? d : (String) v; }
    @SuppressWarnings("unchecked")
    public synchronized Set<String> getStringSet(String k, Set<String> d) { Object v = values.get(k); return v == null ? d : new HashSet<>((Set<String>) v); }
    public synchronized int getInt(String k, int d) { Object v = values.get(k); return v == null ? d : (Integer) v; }
    public synchronized long getLong(String k, long d) { Object v = values.get(k); return v == null ? d : (Long) v; }
    public synchronized boolean getBoolean(String k, boolean d) { Object v = values.get(k); return v == null ? d : (Boolean) v; }
    public synchronized boolean contains(String k) { return values.containsKey(k); }
    public Editor edit() {
        return new Editor() {
            private final Map<String, Object> pending = new HashMap<>();
            private final Set<String> removed = new HashSet<>();
            private boolean clear;
            public Editor putString(String k, String v) { pending.put(k, v); return this; }
            public Editor putStringSet(String k, Set<String> v) { pending.put(k, new HashSet<>(v)); return this; }
            public Editor putInt(String k, int v) { pending.put(k, v); return this; }
            public Editor putLong(String k, long v) { pending.put(k, v); return this; }
            public Editor putBoolean(String k, boolean v) { pending.put(k, v); return this; }
            public Editor remove(String k) { removed.add(k); return this; }
            public Editor clear() { clear = true; return this; }
            public boolean commit() {
                if (failCommits) return false;
                synchronized (MemoryPreferences.this) {
                    if (clear) values.clear();
                    for (String k : removed) values.remove(k);
                    values.putAll(pending);
                }
                return true;
            }
            public void apply() { commit(); }
        };
    }
}
