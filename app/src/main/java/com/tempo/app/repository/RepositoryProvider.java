package com.tempo.app.repository;

import android.content.Context;

import com.tempo.app.database.AppDatabaseHelper;
import com.tempo.app.database.ScheduleDao;
import com.tempo.app.database.TaskDao;
import com.tempo.app.database.TaskFeedbackDao;
import com.tempo.app.database.UserProfileDao;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * One database helper and one set of repositories for the whole process. All repositories share a
 * single background thread, so asynchronous reads and writes run in the order they were submitted.
 * {@link com.tempo.app.TempoApp} calls {@link #init} before any page or receiver runs, so the
 * helper also exists after Android recreates a page in a fresh process.
 */
public class RepositoryProvider {

    private static final ExecutorService DB = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "tempo-db");
        thread.setDaemon(true);
        return thread;
    });

    private static volatile AppDatabaseHelper helper;
    private static volatile TaskRepository taskRepository;
    private static volatile ScheduleRepository scheduleRepository;
    private static volatile UserProfileRepository userProfileRepository;

    public static void init(Context context) {
        if (helper != null) return;
        synchronized (RepositoryProvider.class) {
            if (helper != null) return;
            AppDatabaseHelper created = new AppDatabaseHelper(context.getApplicationContext());
            taskRepository = new TaskRepository(new TaskDao(created), new TaskFeedbackDao(created), DB);
            scheduleRepository = new ScheduleRepository(new ScheduleDao(created), DB);
            userProfileRepository = new UserProfileRepository(new UserProfileDao(created), DB);
            com.tempo.app.ui.Categories.reload(created);
            helper = created; // published last: callers that see it also see the repositories
        }
    }

    public static AppDatabaseHelper getDatabaseHelper() { return requireHelper(); }

    public static TaskRepository getTaskRepository() {
        requireHelper();
        return taskRepository;
    }

    public static ScheduleRepository getScheduleRepository() {
        requireHelper();
        return scheduleRepository;
    }

    public static com.tempo.app.database.CategoryDao getCategoryDao() { return new com.tempo.app.database.CategoryDao(requireHelper()); }

    public static UserProfileRepository getUserProfileRepository() {
        requireHelper();
        return userProfileRepository;
    }

    private static AppDatabaseHelper requireHelper() {
        AppDatabaseHelper current = helper;
        if (current == null) throw new IllegalStateException("RepositoryProvider.init() has not run");
        return current;
    }
}
