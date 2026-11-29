import android.content.MemoryPreferences;
import android.content.SharedPreferences;
import com.tempo.app.FocusSessionState;
import com.tempo.app.FocusSessionState.Claim;
import com.tempo.app.FocusSessionState.Recovery;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * P1-03 and P1-04: at most one focus session exists, owned by one task and one token, whatever the
 * order of competing requests; a restart or clock change never produces negative, invented or
 * duplicated time and never leaves a session that blocks planning forever. Uses the production
 * FocusSessionState with an in-memory SharedPreferences and a controllable clock.
 */
public final class FocusSessionCheck {
    private static final long SECOND = 1000L, MINUTE = 60_000L;
    private static int checks;

    private static void check(boolean value, String label) {
        if (!value) throw new AssertionError(label);
        checks++;
    }

    static final class TestClock implements FocusSessionState.Clock {
        volatile long monotonic = 10 * MINUTE, wall = 1_800_000_000_000L; volatile int boot = 7;
        public long monotonic() { return monotonic; }
        public long wall() { return wall; }
        public int bootCount() { return boot; }
        void advance(long millis) { monotonic += millis; wall += millis; }
        /** The device restarts after being off for {@code off}: uptime starts again from a few seconds. */
        void reboot(long off, boolean knownBootCount) { wall += off; monotonic = 15 * SECOND; boot = knownBootCount ? boot + 1 : -1; }
    }

    private static void competingTasks() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        for (int round = 0; round < 300; round++) {
            SharedPreferences prefs = new MemoryPreferences();
            TestClock clock = new TestClock();
            CyclicBarrier together = new CyclicBarrier(2);
            Future<Claim> a = pool.submit(() -> { together.await(); return FocusSessionState.begin(prefs, 1, clock); });
            Future<Claim> b = pool.submit(() -> { together.await(); return FocusSessionState.begin(prefs, 2, clock); });
            Claim ca = a.get(), cb = b.get();
            boolean oneWinner = (ca == Claim.STARTED) != (cb == Claim.STARTED);
            int winner = ca == Claim.STARTED ? 1 : 2;
            if (!oneWinner || (ca != Claim.STARTED && ca != Claim.OTHER_TASK) || FocusSessionState.owner(prefs) != winner)
                throw new AssertionError("round " + round + ": " + ca + " / " + cb + " owner " + FocusSessionState.owner(prefs));
        }
        pool.shutdown();
        check(true, "300 simultaneous starts of two tasks: always exactly one owner, the loser changes nothing");
    }

    /**
     * The old FocusTimerActivity flow, replayed step by step: start() checked the stored owner, then
     * prepare() ran asynchronously, then beginClock() wrote the session unconditionally. Two pages
     * pass the check before either writes; both then "start", and the later write silently replaces
     * the first page's session (task id, start and token).
     */
    private static void oldFlowRace() {
        SharedPreferences prefs = new MemoryPreferences();
        boolean pageAPasses = prefs.getInt("taskId", Integer.MIN_VALUE) == Integer.MIN_VALUE; // page A: start()
        boolean pageBPasses = prefs.getInt("taskId", Integer.MIN_VALUE) == Integer.MIN_VALUE; // page B: start()
        if (pageAPasses) prefs.edit().putInt("taskId", 1).putLong("started", 100).putString("sessionToken", "A").commit(); // A: beginClock()
        if (pageBPasses) prefs.edit().putInt("taskId", 2).putLong("started", 200).putString("sessionToken", "B").commit(); // B: beginClock()
        check(pageAPasses && pageBPasses && FocusSessionState.owner(prefs) == 2,
                "reproduced: the old check-then-write flow lets two tasks start and the second overwrites the first");
        SharedPreferences fixed = new MemoryPreferences();
        TestClock clock = new TestClock();
        Claim a = FocusSessionState.begin(fixed, 1, clock), b = FocusSessionState.begin(fixed, 2, clock);
        check(a == Claim.STARTED && b == Claim.OTHER_TASK && FocusSessionState.owner(fixed) == 1,
                "with begin() the second request is refused and the first session stays intact");
    }

    private static void sameTaskTwiceAndFastTaps() throws Exception {
        SharedPreferences prefs = new MemoryPreferences();
        TestClock clock = new TestClock();
        ExecutorService pool = Executors.newFixedThreadPool(8);
        List<Future<Claim>> taps = new ArrayList<>();
        CountDownLatch go = new CountDownLatch(1);
        for (int i = 0; i < 8; i++) taps.add(pool.submit(() -> { go.await(); return FocusSessionState.begin(prefs, 5, clock); }));
        go.countDown();
        int started = 0, running = 0;
        for (Future<Claim> tap : taps) { Claim c = tap.get(); if (c == Claim.STARTED) started++; if (c == Claim.ALREADY_RUNNING) running++; }
        pool.shutdown();
        check(started == 1 && running == 7, "eight fast Start taps start one session (" + started + "/" + running + ")");
        long start = prefs.getLong("started", 0); String token = FocusSessionState.token(prefs);
        clock.advance(5 * MINUTE);
        check(FocusSessionState.begin(prefs, 5, clock) == Claim.ALREADY_RUNNING, "opening the same task's timer again");
        check(prefs.getLong("started", 0) == start && token.equals(FocusSessionState.token(prefs)), "keeps its start and token");
        check(FocusSessionState.elapsed(prefs, 5, clock) == 5 * MINUTE, "and its time");
        check(FocusSessionState.begin(prefs, 6, clock) == Claim.OTHER_TASK && FocusSessionState.owner(prefs) == 5,
                "another task cannot take over a running session");
    }

    private static void tokensProtectSessions() {
        SharedPreferences prefs = new MemoryPreferences();
        TestClock clock = new TestClock();
        FocusSessionState.begin(prefs, 3, clock);
        String old = FocusSessionState.token(prefs);
        clock.advance(2 * MINUTE);
        check(FocusSessionState.clear(prefs, 3, old), "the owner clears its session");
        FocusSessionState.begin(prefs, 3, clock);
        String fresh = FocusSessionState.token(prefs);
        check(!fresh.equals(old), "a new session gets a new token");
        check(!FocusSessionState.clear(prefs, 3, old) && FocusSessionState.owner(prefs) == 3, "an old page cannot clear the new session");
        check(!FocusSessionState.pause(prefs, 3, old, clock) && FocusSessionState.isRunning(prefs), "nor pause it");
        check(!FocusSessionState.clear(prefs, 4, fresh), "a different task id with the token is refused");
        check(!FocusSessionState.clear(prefs, 9, fresh) && FocusSessionState.owner(prefs) == 3, "an orphan clean-up for another task is refused");
    }

    private static void pauseResume() {
        SharedPreferences prefs = new MemoryPreferences();
        TestClock clock = new TestClock();
        FocusSessionState.begin(prefs, 8, clock);
        String token = FocusSessionState.token(prefs);
        clock.advance(10 * MINUTE);
        check(FocusSessionState.pause(prefs, 8, token, clock), "pause");
        clock.advance(30 * MINUTE); // paused time is not counted
        check(FocusSessionState.elapsed(prefs, 8, clock) == 10 * MINUTE, "paused time is not counted");
        check(FocusSessionState.begin(prefs, 8, clock) == Claim.RESUMED && token.equals(FocusSessionState.token(prefs)), "resume keeps the token");
        clock.advance(5 * MINUTE);
        check(FocusSessionState.elapsed(prefs, 8, clock) == 15 * MINUTE, "resumed time adds up");
        check(prefs.getBoolean("timingTrusted", false), "uninterrupted timing stays trusted");
        // Page rebuilt or process killed: the same stored session simply continues.
        clock.advance(MINUTE);
        check(FocusSessionState.normalize(prefs, clock) == Recovery.NONE && FocusSessionState.elapsed(prefs, 8, clock) == 16 * MINUTE,
                "page rebuild or process death in the same boot loses nothing");
    }

    private static void restarts(boolean knownBootCount) {
        String label = knownBootCount ? "boot counter" : "no boot counter";
        // Running when the device restarts.
        SharedPreferences prefs = new MemoryPreferences();
        TestClock clock = new TestClock();
        clock.monotonic = 3 * 60 * MINUTE; // the device was up for three hours
        if (!knownBootCount) clock.boot = -1;
        FocusSessionState.begin(prefs, 1, clock);
        String token = FocusSessionState.token(prefs);
        clock.advance(20 * MINUTE);
        FocusSessionState.pause(prefs, 1, token, clock);
        FocusSessionState.begin(prefs, 1, clock); // 20 minutes known, then running again
        clock.advance(7 * MINUTE);
        clock.reboot(10 * MINUTE, knownBootCount);
        check(!FocusSessionState.isRunning(prefs) || FocusSessionState.normalize(prefs, clock) == Recovery.RESTARTED,
                label + ": a restart is detected");
        check(!FocusSessionState.isRunning(prefs), label + ": after a restart nothing runs, so planning is not blocked");
        long kept = FocusSessionState.elapsed(prefs, 1, clock);
        check(kept == 20 * MINUTE, label + ": the 20 known minutes are kept, the unknown running part is not invented (" + kept / MINUTE + ")");
        check(!prefs.getBoolean("timingTrusted", true) && FocusSessionState.needsReview(prefs), label + ": marked untrusted, needs review");
        check(token.equals(FocusSessionState.ensureToken(prefs, 1)), label + ": same session token, so saving it cannot create a second record");
        clock.advance(MINUTE);
        check(FocusSessionState.elapsed(prefs, 1, clock) == 20 * MINUTE, label + ": the time does not keep growing after the restart");
        check(FocusSessionState.begin(prefs, 1, clock) == Claim.RESUMED, label + ": it can be resumed");
        clock.advance(2 * MINUTE);
        check(FocusSessionState.elapsed(prefs, 1, clock) == 22 * MINUTE, label + ": and counts on from the new boot");

        // Paused when the device restarts.
        SharedPreferences paused = new MemoryPreferences();
        TestClock c2 = new TestClock(); if (!knownBootCount) c2.boot = -1;
        FocusSessionState.begin(paused, 2, c2);
        c2.advance(12 * MINUTE);
        FocusSessionState.pause(paused, 2, FocusSessionState.token(paused), c2);
        c2.reboot(60 * MINUTE, knownBootCount);
        check(FocusSessionState.normalize(paused, c2) == Recovery.NONE && FocusSessionState.elapsed(paused, 2, c2) == 12 * MINUTE,
                label + ": a paused session survives a restart unchanged");
    }

    private static void wallClockChanges() {
        SharedPreferences prefs = new MemoryPreferences();
        TestClock clock = new TestClock();
        FocusSessionState.begin(prefs, 4, clock);
        clock.advance(10 * MINUTE);
        clock.wall -= 60 * MINUTE; // the user sets the clock back an hour
        check(FocusSessionState.normalize(prefs, clock) == Recovery.CLOCK_CHANGED, "a manual clock change is detected");
        long kept = FocusSessionState.elapsed(prefs, 4, clock);
        check(kept == 10 * MINUTE, "the monotonic 10 minutes are kept, never a negative or hour-long value (" + kept / MINUTE + ")");
        check(!prefs.getBoolean("timingTrusted", true), "the wall-clock segment is not trusted");
        // Clock moved far forward without a boot counter: treated as unknown time, not invented time.
        SharedPreferences forward = new MemoryPreferences();
        TestClock c2 = new TestClock(); c2.boot = -1;
        FocusSessionState.begin(forward, 4, c2);
        c2.advance(5 * MINUTE);
        c2.wall += 24 * 60 * MINUTE;
        FocusSessionState.normalize(forward, c2);
        long known = FocusSessionState.elapsed(forward, 4, c2);
        check(known >= 0 && known <= 5 * MINUTE, "a forward jump never adds time that was not measured (" + known / MINUTE + ")");
    }

    /** P1-R02: failed persistence, withdrawn requests and undone claims never leave a wrong timer. */
    private static void persistenceAndLifecycle() {
        MemoryPreferences prefs = new MemoryPreferences();
        TestClock clock = new TestClock();
        prefs.failCommits = true;
        check(FocusSessionState.begin(prefs, 1, clock) == Claim.NOT_SAVED && !FocusSessionState.hasSession(prefs),
                "a start that cannot be saved is reported as NOT_SAVED and leaves no session");
        prefs.failCommits = false;
        check(FocusSessionState.begin(prefs, 1, clock, () -> false) == Claim.CANCELLED && !FocusSessionState.hasSession(prefs),
                "a request whose page already closed never claims the timer");
        check(FocusSessionState.begin(prefs, 1, clock, () -> true) == Claim.STARTED, "an open page's request does");
        String token = FocusSessionState.token(prefs);
        clock.advance(4 * MINUTE);
        prefs.failCommits = true;
        check(!FocusSessionState.pause(prefs, 1, token, clock) && FocusSessionState.isRunning(prefs),
                "a pause that cannot be saved is reported as failed; the timer keeps running");
        check(!FocusSessionState.clear(prefs, 1, token) && FocusSessionState.owner(prefs) == 1, "so is a failed clear");
        prefs.failCommits = false;
        check(FocusSessionState.pause(prefs, 1, token, clock) && FocusSessionState.elapsed(prefs, 1, clock) == 4 * MINUTE, "retrying works, time kept");
        // Undoing a claim whose database work failed.
        check(FocusSessionState.begin(prefs, 1, clock) == Claim.RESUMED, "resume");
        clock.advance(MINUTE);
        check(FocusSessionState.undoClaim(prefs, 1, token, Claim.RESUMED, clock) && !FocusSessionState.isRunning(prefs)
                && FocusSessionState.elapsed(prefs, 1, clock) >= 4 * MINUTE, "an undone resume is paused again, earlier time kept");
        MemoryPreferences fresh = new MemoryPreferences();
        FocusSessionState.begin(fresh, 2, clock);
        check(FocusSessionState.undoClaim(fresh, 2, FocusSessionState.token(fresh), Claim.STARTED, clock) && !FocusSessionState.hasSession(fresh),
                "an undone new session is removed");
        // Two pages of the same task: the older page holds the token of a session that was replaced.
        MemoryPreferences shared = new MemoryPreferences();
        FocusSessionState.begin(shared, 3, clock);
        String pageA = FocusSessionState.token(shared);
        FocusSessionState.clear(shared, 3, pageA);
        FocusSessionState.begin(shared, 3, clock); // page B starts a new session for the same task
        check(!FocusSessionState.pause(shared, 3, pageA, clock) && !FocusSessionState.clear(shared, 3, pageA) && FocusSessionState.isRunning(shared),
                "page A cannot pause or clear page B's newer session of the same task");
    }

    public static void main(String[] args) throws Exception {
        oldFlowRace();
        competingTasks();
        sameTaskTwiceAndFastTaps();
        tokensProtectSessions();
        pauseResume();
        restarts(true);
        restarts(false);
        wallClockChanges();
        persistenceAndLifecycle();
        System.out.println("PASS: " + checks + " focus-session ownership and restart assertions (P1-03, P1-04).");
    }
}
