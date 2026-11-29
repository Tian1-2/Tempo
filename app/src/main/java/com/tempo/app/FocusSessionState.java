package com.tempo.app;

import android.content.SharedPreferences;

import com.tempo.app.learning.SessionTiming;

import java.util.Calendar;
import java.util.UUID;

/**
 * The one focus session that may exist at a time, stored in {@link #PREFS} (P1-03, P1-04).
 *
 * <p>Every read-modify-write of the session goes through the synchronized methods here, so checking
 * that no other task owns the timer and writing the new owner is one atomic step, whichever page,
 * thread or callback asks. Changes are committed synchronously. A session belongs to a task and to a
 * session token; pausing, finishing and clearing require both, so a page that still holds an older
 * session cannot touch a newer one.</p>
 *
 * <p>The running segment is measured with the monotonic clock, which is only valid within the boot
 * that started it. {@link #normalize} turns a session that cannot continue (the device restarted, or
 * the wall clock jumped) into a paused one that needs review: time already known is kept, time that
 * cannot be known is not invented, and the timing is marked untrusted for the feedback page.</p>
 */
public final class FocusSessionState {
    public static final String PREFS = "tempo_focus_timer";
    private static final int NONE = Integer.MIN_VALUE;

    private FocusSessionState() { }

    /** The clocks a session is measured with; {@link FocusClock} supplies Android's. */
    public interface Clock {
        long monotonic();   // SystemClock.elapsedRealtime()
        long wall();        // System.currentTimeMillis()
        int bootCount();    // Settings.Global.BOOT_COUNT, or -1 when unknown
    }

    public enum Claim {
        /** A new session for this task started now. */
        STARTED,
        /** This task's paused session continues; its earlier time and token are kept. */
        RESUMED,
        /** This task's session is already running (another page started it); nothing changed. */
        ALREADY_RUNNING,
        /** Another task owns the timer; nothing changed. */
        OTHER_TASK,
        /** The request was withdrawn (its page closed) before it could claim; nothing changed. */
        CANCELLED,
        /** The session could not be saved (SharedPreferences commit failed); nothing changed. */
        NOT_SAVED;
        public boolean owned() { return this == STARTED || this == RESUMED || this == ALREADY_RUNNING; }
    }

    public enum Recovery { NONE, CLOCK_CHANGED, RESTARTED }

    // ---------------------------------------------------------------- reads

    public static boolean isRunning(android.content.Context context) {
        SharedPreferences prefs = context.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE);
        normalize(prefs, FocusClock.of(context));
        return isRunning(prefs);
    }

    /** Raw flag; callers outside the timer should prefer {@link #isRunning(android.content.Context)}. */
    public static boolean isRunning(SharedPreferences prefs) {
        return prefs.getInt("taskId", NONE) != NONE && prefs.getLong("started", 0) > 0;
    }

    public static boolean hasSession(SharedPreferences prefs) { return prefs.getInt("taskId", NONE) != NONE; }

    public static int owner(SharedPreferences prefs) { return prefs.getInt("taskId", NONE); }

    public static String token(SharedPreferences prefs) { return prefs.getString("sessionToken", null); }

    /** Focused time of {@code taskId}'s session so far; 0 when the session belongs to another task. */
    public static synchronized long elapsed(SharedPreferences prefs, int taskId, Clock clock) {
        if (prefs.getInt("taskId", NONE) != taskId) return 0;
        long started = prefs.getLong("started", 0);
        return prefs.getLong("elapsed", 0) + runningMillis(prefs, started, clock);
    }

    /** True when the running segment was cut by a restart or clock change and the time needs review. */
    public static boolean needsReview(SharedPreferences prefs) { return prefs.getBoolean("needsReview", false); }

    // ---------------------------------------------------------------- writes

    /**
     * Atomically checks that no other task owns the timer and starts or resumes {@code taskId}'s
     * session. A running session of the same task is left alone, so opening the page again or
     * tapping Start twice never resets its start.
     */
    public static synchronized Claim begin(SharedPreferences prefs, int taskId, Clock clock) {
        return begin(prefs, taskId, clock, null);
    }

    /**
     * Like {@link #begin(SharedPreferences, int, Clock)}; {@code stillWanted} is asked inside the same
     * lock, right before claiming, so a page that closed before this point can never start a timer
     * (pages close by setting their flag while holding this class's lock, see LearningRepository).
     */
    public static synchronized Claim begin(SharedPreferences prefs, int taskId, Clock clock,
                                           java.util.function.BooleanSupplier stillWanted) {
        if (stillWanted != null && !stillWanted.getAsBoolean()) return Claim.CANCELLED;
        normalize(prefs, clock);
        int active = prefs.getInt("taskId", NONE);
        if (active != NONE && active != taskId) return Claim.OTHER_TASK;
        if (active == taskId && prefs.getLong("started", 0) > 0) return Claim.ALREADY_RUNNING;
        long wall = clock.wall();
        SharedPreferences.Editor editor = prefs.edit().putInt("taskId", taskId)
                .putLong("started", Math.max(1, clock.monotonic())).putLong("startedWall", wall)
                .putInt("startedBoot", clock.bootCount()).remove("needsReview");
        if (!prefs.contains("sessionStartWall")) editor.putLong("sessionStartWall", wall);
        if (!prefs.contains("timingTrusted")) editor.putBoolean("timingTrusted", prefs.getLong("elapsed", 0) == 0);
        if (prefs.getString("sessionToken", null) == null) editor.putString("sessionToken", UUID.randomUUID().toString());
        if (!editor.commit()) return Claim.NOT_SAVED;
        return active == taskId ? Claim.RESUMED : Claim.STARTED;
    }

    /**
     * Undoes a claim that this caller made a moment ago when the work it belonged to failed (for
     * example the learning transaction did not commit, P1-R02): a new session is removed, a resumed
     * one is paused again. Only the session with {@code token} is touched; returns whether it was.
     */
    public static synchronized boolean undoClaim(SharedPreferences prefs, int taskId, String token, Claim claim, Clock clock) {
        if (claim == Claim.STARTED) return clear(prefs, taskId, token);
        if (claim == Claim.RESUMED) return pause(prefs, taskId, token, clock);
        return false;
    }

    /**
     * The token of {@code taskId}'s session, created for a session saved by an older version without
     * one; null when the session belongs to another task.
     */
    public static synchronized String ensureToken(SharedPreferences prefs, int taskId) {
        if (prefs.getInt("taskId", NONE) != taskId) return null;
        String token = prefs.getString("sessionToken", null);
        if (token == null) {
            token = UUID.randomUUID().toString();
                if (!prefs.edit().putString("sessionToken", token).commit()) return null;
        }
        return token;
    }

    /** Pauses the session if it is {@code taskId}'s with {@code token}; returns false otherwise. */
    public static synchronized boolean pause(SharedPreferences prefs, int taskId, String token, Clock clock) {
        if (!owns(prefs, taskId, token)) return false;
        long started = prefs.getLong("started", 0);
        if (started <= 0) return true;
        long wall = prefs.getLong("startedWall", 0), monotonic = clock.monotonic(), end = clock.wall();
        long running = runningMillis(prefs, started, clock);
        SharedPreferences.Editor edit = prefs.edit();
        if (running > 0 && SessionTiming.clocksAgree(wall, started, end, monotonic) && end > wall) {
            String segments = prefs.getString("segments", "");
            edit.putString("segments", segments + (segments.isEmpty() ? "" : ";") + wall + "," + (wall + running));
        } else edit.putBoolean("timingTrusted", false);
        return edit.putLong("elapsed", prefs.getLong("elapsed", 0) + running).putLong("started", 0).putLong("startedWall", 0).commit();
    }

    /** Ends the session (saved or discarded) if it is {@code taskId}'s with {@code token}. */
    public static synchronized boolean clear(SharedPreferences prefs, int taskId, String token) {
        if (!owns(prefs, taskId, token)) return false;
        return prefs.edit().clear().commit();
    }

    /**
     * Makes a stored session consistent with the clocks now (P1-04). Within the boot that started it
     * a running session simply continues. If the device restarted, the old monotonic start means
     * nothing: the running segment is unknown, so only the time paused before is kept and the session
     * is paused for review. If the wall clock jumped, the monotonic time is still right and is kept,
     * but the wall-clock segment is not trusted. Idempotent; safe from any thread or component.
     */
    public static synchronized Recovery normalize(SharedPreferences prefs, Clock clock) {
        long started = prefs.getLong("started", 0);
        if (prefs.getInt("taskId", NONE) == NONE || started <= 0) return Recovery.NONE;
        long monotonic = clock.monotonic(), wall = clock.wall(), startedWall = prefs.getLong("startedWall", 0);
        boolean sameBoot = sameBoot(prefs, started, clock);
        if (sameBoot && SessionTiming.clocksAgree(startedWall, started, wall, monotonic)) return Recovery.NONE;
        long kept = prefs.getLong("elapsed", 0) + (sameBoot ? Math.max(0, monotonic - started) : 0);
        if (!prefs.edit().putLong("elapsed", kept).putLong("started", 0).putLong("startedWall", 0)
                .putBoolean("timingTrusted", false).putBoolean("needsReview", true).commit()) {
            // Not saved: the stored session is unchanged and is normalized again on the next read.
            return Recovery.NONE;
        }
        return sameBoot ? Recovery.CLOCK_CHANGED : Recovery.RESTARTED;
    }

    // ---------------------------------------------------------------- helpers

    private static boolean owns(SharedPreferences prefs, int taskId, String token) {
        return prefs.getInt("taskId", NONE) == taskId && token != null && token.equals(prefs.getString("sessionToken", null));
    }

    private static long runningMillis(SharedPreferences prefs, long started, Clock clock) {
        if (started <= 0) return 0;
        return sameBoot(prefs, started, clock) ? Math.max(0, clock.monotonic() - started) : 0;
    }

    /**
     * Whether the running segment started in this boot. The boot counter decides when both values
     * are known. Without it, a monotonic clock below the start, or a boot (wall now minus uptime)
     * after the start, means a restart; a wall clock moved forward can look like a restart too, which
     * only loses unverifiable time and is reviewed, never invents it.
     */
    static boolean sameBoot(SharedPreferences prefs, long started, Clock clock) {
        long monotonic = clock.monotonic();
        if (monotonic < started) return false;
        int bootAtStart = prefs.getInt("startedBoot", -1), bootNow = clock.bootCount();
        if (bootAtStart >= 0 && bootNow >= 0) return bootAtStart == bootNow;
        long startedWall = prefs.getLong("startedWall", 0);
        if (startedWall <= 0) return true;
        long bootedAt = clock.wall() - monotonic;
        return bootedAt <= startedWall + 5_000L;
    }

    public static boolean isFromEarlierDay(SharedPreferences prefs, long now) {
        if (prefs.getInt("taskId", NONE) == NONE) return false;
        long started = prefs.getLong("sessionStartWall", 0);
        if (started <= 0) started = prefs.getLong("startedWall", 0);
        if (started <= 0) {
            String segments = prefs.getString("segments", "");
            int comma = segments == null ? -1 : segments.indexOf(',');
            if (comma > 0) try { started = Long.parseLong(segments.substring(0, comma)); }
                catch (NumberFormatException ignored) { }
        }
        // Old paused sessions without a trustworthy start date need review too.
        if (started <= 0) return prefs.getLong("elapsed", 0) > 0;
        Calendar day = Calendar.getInstance();
        day.setTimeInMillis(now);
        day.set(Calendar.HOUR_OF_DAY, 0);
        day.set(Calendar.MINUTE, 0);
        day.set(Calendar.SECOND, 0);
        day.set(Calendar.MILLISECOND, 0);
        return started < day.getTimeInMillis();
    }
}
