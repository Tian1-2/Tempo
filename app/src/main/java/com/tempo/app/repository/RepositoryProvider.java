package com.tempo.app.repository;

import android.content.Context;
import android.os.Looper;

import com.tempo.app.database.AppDatabaseHelper;
import com.tempo.app.database.CategoryDao;
import com.tempo.app.database.ScheduleDao;
import com.tempo.app.database.TaskDao;
import com.tempo.app.database.TaskFeedbackDao;
import com.tempo.app.database.UserProfileDao;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class RepositoryProvider {

    private static final ExecutorService DB_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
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
            if (helper == null) {
                AppDatabaseHelper created = new AppDatabaseHelper(context.getApplicationContext());
                taskRepository = new TaskRepository(new TaskDao(created), new TaskFeedbackDao(created), DB_EXECUTOR);
                scheduleRepository = new ScheduleRepository(new ScheduleDao(created), DB_EXECUTOR);
                userProfileRepository = new UserProfileRepository(new UserProfileDao(created), DB_EXECUTOR);
                // Published last: a thread that skips the lock because helper is set must also
                // see the repositories (otherwise getTaskRepository() could throw during startup).
                helper = created;
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    DB_EXECUTOR.execute(() -> com.tempo.app.ui.Categories.reload(created));
                } else {
                    com.tempo.app.ui.Categories.reload(created);
                }
            }
        }
    }

    public static ExecutorService getExecutor() { return DB_EXECUTOR; }

    public static AppDatabaseHelper getDatabaseHelper() { return helper; }

    public static TaskRepository getTaskRepository() {
        TaskRepository repo = taskRepository;
        if (repo == null) throw new IllegalStateException("RepositoryProvider.init() must be called first");
        return repo;
    }

    public static ScheduleRepository getScheduleRepository() {
        ScheduleRepository repo = scheduleRepository;
        if (repo == null) throw new IllegalStateException("RepositoryProvider.init() must be called first");
        return repo;
    }

    public static CategoryDao getCategoryDao() {
        AppDatabaseHelper db = helper;
        if (db == null) throw new IllegalStateException("RepositoryProvider.init() must be called first");
        return new CategoryDao(db);
    }

    /** Weekly classes and meetings; DAO calls must run off the UI thread. */

    public static UserProfileRepository getUserProfileRepository() {
        UserProfileRepository repo = userProfileRepository;
        if (repo == null) throw new IllegalStateException("RepositoryProvider.init() must be called first");
        return repo;
    }

}
