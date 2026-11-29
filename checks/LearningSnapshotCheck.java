import android.content.Context;
import android.content.MemoryPreferences;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import com.tempo.app.FocusSessionState;
import com.tempo.app.database.*;
import com.tempo.app.learning.LearningStore;
import com.tempo.app.model.*;
import com.tempo.app.repository.RepositoryProvider;
import java.util.*;
import java.util.concurrent.*;

/**
 * P1-07: a learning snapshot is frozen only when the timer really starts for the task, from the
 * task as it is at that moment, and never changes afterwards. Looking at the timer page, leaving it,
 * losing the timer to another task or editing the estimate before starting leave no snapshot.
 * Uses LearningStore with real SQLite and the production FocusSessionState.
 */
public final class LearningSnapshotCheck {
    private static final long MINUTE = 60_000L;
    private static int checks;
    private static AppDatabaseHelper helper;
    private static SQLiteDatabase db;
    private static TaskDao tasks;
    private static LearningStore learning;

    private static void check(boolean value, String label) {
        if (!value) throw new AssertionError(label);
        checks++;
    }
    static final class Clock implements FocusSessionState.Clock {
        long mono = 10 * MINUTE, wall = System.currentTimeMillis();
        public long monotonic() { return mono; }
        public long wall() { return wall; }
        public int bootCount() { return 3; }
    }
    private static int[] snapshot(int taskId) {
        try (Cursor c = db.rawQuery("SELECT estimate, prediction, evaluable, captured_at FROM learning_snapshots WHERE task_id=?",
                new String[]{String.valueOf(taskId)})) {
            return c.moveToFirst() ? new int[]{c.getInt(0), c.getInt(1), c.getInt(2)} : null;
        }
    }
    private static LearningStore.OwnershipClaim claimFor(SharedPreferences prefs, int taskId, Clock clock) {
        return () -> {
            FocusSessionState.Claim claim = FocusSessionState.begin(prefs, taskId, clock);
            return !claim.owned() ? null : claim == FocusSessionState.Claim.STARTED;
        };
    }
    private static int task(String title, int minutes) { return (int) tasks.insertTask(new Task(title, "Study", minutes, 3, 3, 0)); }

    public static void main(String[] args) throws Exception {
        RepositoryProvider.init(new Context());
        helper = RepositoryProvider.getDatabaseHelper(); db = helper.getWritableDatabase();
        tasks = new TaskDao(helper); learning = new LearningStore(helper);
        long now = System.currentTimeMillis();
        try {
            // History so the model predicts something other than the estimate.
            for (int i = 0; i < 4; i++) {
                int done = task("Past essay " + i, 30);
                learning.prepare(done, now - (10 - i) * 24 * 60 * MINUTE);
                learning.save("history-" + i, done, 45, 3, true, null, now - (10 - i) * 24 * 60 * MINUTE + 50 * MINUTE);
            }
            SharedPreferences prefs = new MemoryPreferences();
            Clock clock = new Clock();

            // Looking at the timer page, then leaving it, freezes nothing.
            int essay = task("Essay", 30);
            LearningStore.Prepared preview = learning.preview(essay, now);
            check(preview.prediction > 0, "preview predicts");
            check(snapshot(essay) == null, "preview (page opened, left before starting) leaves no snapshot");
            check(!learning.editContext(essay).started, "and the task is not marked as started");
            learning.preview(essay, now); learning.preview(essay, now);
            check(snapshot(essay) == null, "several previews leave no snapshot");

            // Cancel, change the estimate, then start for real: the snapshot is from the real start.
            Task edited = tasks.getTaskById(essay); edited.setEstimatedDuration(50); tasks.updateTask(edited);
            learning.refreshPredictions(now);
            int expectedPrediction = tasks.getTaskById(essay).getPredictedDuration();
            LearningStore.Begun begun = learning.begin(essay, now, claimFor(prefs, essay, clock));
            int[] snap = snapshot(essay);
            check(begun.newSession && snap != null && snap[0] == 50, "the snapshot holds the estimate at the real start (" + (snap == null ? "none" : snap[0]) + ")");
            check(snap[1] == (expectedPrediction > 0 ? expectedPrediction : 50) && snap[2] == 1, "its prediction then, evaluable");
            check(FocusSessionState.owner(prefs) == essay, "the timer belongs to the task");

            // Another task cannot start while this one runs: no snapshot for it.
            int slides = task("Slides", 40);
            boolean refused = false;
            try { learning.begin(slides, now, claimFor(prefs, slides, clock)); } catch (IllegalStateException e) { refused = true; }
            check(refused && snapshot(slides) == null, "losing the timer to another task freezes nothing");
            check(FocusSessionState.owner(prefs) == essay, "and does not change the session");

            // Starting again (reopened page, resume) keeps the first snapshot, even after retraining.
            for (int i = 0; i < 3; i++) {
                int done = task("More history " + i, 20);
                learning.prepare(done, now - (3 - i) * 24 * 60 * MINUTE);
                learning.save("more-" + i, done, 60, 3, true, null, now - (3 - i) * 24 * 60 * MINUTE + 60 * MINUTE);
            }
            learning.refreshPredictions(now);
            learning.begin(essay, now + MINUTE, claimFor(prefs, essay, clock));
            check(Arrays.equals(snapshot(essay), snap), "the first start's snapshot is never replaced by a later start or a retrained model");
            // Changing the estimate after completing keeps the history intact.
            learning.save("essay-done", essay, 55, 3, true, null, now + 70 * MINUTE);
            FocusSessionState.clear(prefs, essay, FocusSessionState.token(prefs));
            Task after = tasks.getTaskById(essay); after.setEstimatedDuration(90); tasks.updateTask(after);
            check(Arrays.equals(Arrays.copyOf(snapshot(essay), 2), Arrays.copyOf(snap, 2)), "a completed task's snapshot survives later edits");

            // Two tasks asking at the same moment: one timer, one snapshot.
            int a = task("Race A", 25), b = task("Race B", 25);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            CyclicBarrier together = new CyclicBarrier(2);
            Future<Boolean> fa = pool.submit(() -> { together.await(); try { learning.begin(a, now, claimFor(prefs, a, clock)); return true; } catch (IllegalStateException e) { return false; } });
            Future<Boolean> fb = pool.submit(() -> { together.await(); try { learning.begin(b, now, claimFor(prefs, b, clock)); return true; } catch (IllegalStateException e) { return false; } });
            boolean wonA = fa.get(), wonB = fb.get();
            pool.shutdown();
            check(wonA != wonB, "exactly one of two simultaneous starts wins");
            check((snapshot(a) != null) == wonA && (snapshot(b) != null) == wonB, "only the winner has a snapshot");
            check(FocusSessionState.owner(prefs) == (wonA ? a : b), "and owns the timer");
            int winner = wonA ? a : b;
            FocusSessionState.clear(prefs, winner, FocusSessionState.token(prefs));

            // A session that already had time but lost its snapshot (crash between timer and commit).
            int crash = task("Crash", 30);
            FocusSessionState.begin(prefs, crash, clock);
            clock.mono += 5 * MINUTE;
            FocusSessionState.pause(prefs, crash, FocusSessionState.token(prefs), clock);
            learning.begin(crash, now, claimFor(prefs, crash, clock)); // resumes, snapshot was missing
            check(snapshot(crash) != null && snapshot(crash)[2] == 0, "a snapshot made after work began is not evaluable");

            // P1-R02: the timer was claimed but the transaction failed -> the claim is undone.
            int failing = task("Commit fails", 30);
            MemoryPreferences store = new MemoryPreferences();
            learning.afterClaim = () -> { throw new IllegalStateException("simulated database failure"); };
            String[] token = {null};
            LearningStore.OwnershipClaim claim = new LearningStore.OwnershipClaim() {
                FocusSessionState.Claim c;
                public Boolean claim() { c = FocusSessionState.begin(store, failing, clock); token[0] = FocusSessionState.token(store); return c.owned() ? c == FocusSessionState.Claim.STARTED : null; }
                public void undo() { FocusSessionState.undoClaim(store, failing, token[0], c, clock); }
            };
            boolean thrown = false;
            try { learning.begin(failing, now, claim); } catch (IllegalStateException e) { thrown = true; }
            learning.afterClaim = null;
            check(thrown && snapshot(failing) == null && !FocusSessionState.hasSession(store),
                    "claim succeeded but the database failed: no snapshot and no timer left behind");
            // SharedPreferences could not be written: nothing starts, nothing is frozen.
            store.failCommits = true;
            boolean refusedSave = false;
            try {
                learning.begin(failing, now, () -> {
                    FocusSessionState.Claim c = FocusSessionState.begin(store, failing, clock);
                    if (c == FocusSessionState.Claim.NOT_SAVED) throw new IllegalStateException("The timer could not be saved.");
                    return c.owned() ? c == FocusSessionState.Claim.STARTED : null;
                });
            } catch (IllegalStateException e) { refusedSave = e.getMessage().contains("could not be saved"); }
            store.failCommits = false;
            check(refusedSave && snapshot(failing) == null && !FocusSessionState.hasSession(store), "a timer that cannot be saved is reported, nothing frozen");
            // The page closed while the request waited: the claim is cancelled, nothing frozen.
            boolean cancelled = false;
            try {
                learning.begin(failing, now, () -> {
                    FocusSessionState.Claim c = FocusSessionState.begin(store, failing, clock, () -> false);
                    if (c == FocusSessionState.Claim.CANCELLED) throw new IllegalStateException("closed");
                    return c.owned() ? c == FocusSessionState.Claim.STARTED : null;
                });
            } catch (IllegalStateException e) { cancelled = true; }
            check(cancelled && snapshot(failing) == null && !FocusSessionState.hasSession(store), "a closed page's request freezes nothing");
            // Feedback saved twice with the same session token: one record.
            learning.begin(failing, now, claimFor(store, failing, clock));
            String session = FocusSessionState.token(store);
            learning.save(session, failing, 20, 3, false, null, now + 30 * MINUTE);
            learning.save(session, failing, 20, 3, false, null, now + 31 * MINUTE);
            try (Cursor c = db.rawQuery("SELECT COUNT(*) FROM task_feedback WHERE task_id=?", new String[]{String.valueOf(failing)})) {
                c.moveToFirst(); check(c.getInt(0) == 1, "repeated feedback for one session is saved once");
            }

            // Manual record vs timer record (existing rules unchanged).
            int manual = task("Manual", 30);
            learning.save("manual-1", manual, 30, 3, true, null, "MANUAL", "", false, now);
            check(snapshot(manual) != null && snapshot(manual)[2] == 0, "a manual record never yields an evaluable snapshot");
        } finally { helper.close(); }
        System.out.println("PASS: " + checks + " learning snapshot timing assertions (P1-07) on real SQLite.");
    }
}
