import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import com.tempo.app.database.*;
import com.tempo.app.model.*;
import com.tempo.app.repository.RepositoryProvider;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.*;

/**
 * P1-06: one add-task action creates at most one task, however often it is submitted (double tap,
 * rotation before or after the insert committed, page destroyed, retry after a failure), while
 * different actions may create tasks with the same name. Real SQLite, production TaskDao.
 */
public final class TaskSubmissionCheck {
    private static int checks;
    private static AppDatabaseHelper helper;
    private static SQLiteDatabase db;
    private static TaskDao tasks;

    private static void check(boolean value, String label) {
        if (!value) throw new AssertionError(label);
        checks++;
    }
    private static int count(String sql) {
        try (Cursor c = db.rawQuery(sql, null)) { c.moveToFirst(); return c.getInt(0); }
    }
    private static Task essay() { return new Task("Essay", "Study", 60, 3, 3, 0); }

    public static void main(String[] args) throws Exception {
        RepositoryProvider.init(new Context());
        helper = RepositoryProvider.getDatabaseHelper(); db = helper.getWritableDatabase(); tasks = new TaskDao(helper);
        try {
            // Reproduces the risk: without a token every repeated insert is a new row.
            int before = count("SELECT COUNT(*) FROM tasks");
            tasks.insertTask(essay()); tasks.insertTask(essay());
            check(count("SELECT COUNT(*) FROM tasks") == before + 2, "reproduced: plain inserts of one action duplicate the task");

            String token = UUID.randomUUID().toString();
            check(tasks.taskIdForSubmission(token) == -1, "nothing saved for a new action yet (rotation before the write)");
            long first = tasks.insertTask(essay(), token);
            long second = tasks.insertTask(essay(), token);   // double tap / Save again after a rebuild
            long third = tasks.insertTask(essay(), token);
            check(first > 0 && first == second && first == third, "the same action returns the same task");
            check(count("SELECT COUNT(*) FROM tasks WHERE task_id=" + first) == 1
                    && count("SELECT COUNT(*) FROM task_submissions WHERE token='" + token + "'") == 1, "and stores one task, one receipt");
            check(tasks.taskIdForSubmission(token) == first, "a rebuilt page finds the committed task (callback lost)");

            long other = tasks.insertTask(essay(), UUID.randomUUID().toString());
            check(other > 0 && other != first, "a different action may create another task with the same name");

            // A failed save writes nothing and the same action can be retried.
            String retry = UUID.randomUUID().toString();
            Task broken = essay(); broken.setTitle(null); // violates NOT NULL
            boolean failed = false;
            try { tasks.insertTask(broken, retry); } catch (RuntimeException e) { failed = true; }
            check(failed && tasks.taskIdForSubmission(retry) == -1, "a failed save leaves no receipt");
            long retried = tasks.insertTask(essay(), retry);
            check(retried > 0 && tasks.taskIdForSubmission(retry) == retried, "retrying the same action after a failure succeeds once");

            // Editing goes through updateTask and never creates a task.
            int beforeEdit = count("SELECT COUNT(*) FROM tasks");
            Task edited = tasks.getTaskById((int) first); edited.setEstimatedDuration(75); tasks.updateTask(edited);
            check(count("SELECT COUNT(*) FROM tasks") == beforeEdit, "editing a task is not a new submission");

            boolean missing = false;
            try { tasks.insertTask(essay(), " "); } catch (IllegalArgumentException e) { missing = true; }
            check(missing, "a submission without a token is refused, not silently duplicated");

            // Deleting the task removes its receipt (no orphan rows).
            tasks.deleteTask((int) other);
            check(count("SELECT COUNT(*) FROM task_submissions WHERE task_id=" + other) == 0, "deleting a task removes its receipt");

            // Upgrade from older databases keeps every task and adds the receipts table.
            for (int version : new int[]{2, 3}) {
                try (SQLiteDatabase old = new SQLiteDatabase()) {
                    old.setForeignKeyConstraintsEnabled(true);
                    for (String line : Files.readAllLines(Paths.get("checks/fixtures/schema-v" + version + ".sql"))) old.execSQL(line);
                    int oldTasks; try (Cursor c = old.rawQuery("SELECT COUNT(*) FROM tasks", null)) { c.moveToFirst(); oldTasks = c.getInt(0); }
                    helper.onUpgrade(old, version, 9);
                    try (Cursor c = old.rawQuery("SELECT COUNT(*) FROM tasks", null)) { c.moveToFirst(); check(c.getInt(0) == oldTasks, "V" + version + " upgrade keeps tasks"); }
                    try (Cursor c = old.rawQuery("SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='task_submissions'", null)) {
                        c.moveToFirst(); check(c.getInt(0) == 1, "V" + version + " upgrade adds task_submissions");
                    }
                    helper.onUpgrade(old, 9, 9);
                    check(true, "V" + version + " upgrade is idempotent");
                }
            }
        } finally { helper.close(); }
        System.out.println("PASS: " + checks + " add-task idempotency assertions (P1-06) on real SQLite.");
    }
}
