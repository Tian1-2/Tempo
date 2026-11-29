package com.tempo.app.repository;

import android.os.Handler;
import android.os.Looper;

import com.tempo.app.database.ScheduleDao;
import com.tempo.app.model.ScheduleItem;

import java.util.List;
import java.util.concurrent.ExecutorService;

public class ScheduleRepository {

    private final ExecutorService executor;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private final ScheduleDao scheduleDao;

    public ScheduleRepository(ScheduleDao scheduleDao) {
        this(scheduleDao, RepositoryProvider.getExecutor());
    }

    public ScheduleRepository(ScheduleDao scheduleDao, ExecutorService executor) {
        this.scheduleDao = scheduleDao;
        this.executor = executor;
    }

    // Reuses TaskRepository.Callback
    public void saveSchedule(List<ScheduleItem> items,
                             TaskRepository.Callback<Void> callback) {
        executor.execute(() -> {
            try {
                scheduleDao.insertScheduleItems(items);
                mainHandler.post(() -> callback.onSuccess(null));
            } catch (Exception e) {
                mainHandler.post(() -> callback.onError(e));
            }
        });
    }

    public void getScheduleByDate(String date,
                                  TaskRepository.Callback<List<ScheduleItem>> callback) {
        executor.execute(() -> {
            try {
                List<ScheduleItem> list = scheduleDao.getScheduleByDate(date);
                mainHandler.post(() -> callback.onSuccess(list));
            } catch (Exception e) {
                mainHandler.post(() -> callback.onError(e));
            }
        });
    }

    public void getScheduleByTaskId(int taskId,
                                    TaskRepository.Callback<List<ScheduleItem>> callback) {
        executor.execute(() -> {
            try {
                List<ScheduleItem> list = scheduleDao.getScheduleByTaskId(taskId);
                mainHandler.post(() -> callback.onSuccess(list));
            } catch (Exception e) {
                mainHandler.post(() -> callback.onError(e));
            }
        });
    }

    public void deleteScheduleByTaskId(int taskId,
                                       TaskRepository.Callback<Integer> callback) {
        executor.execute(() -> {
            try {
                int rows = scheduleDao.deleteScheduleByTaskId(taskId);
                mainHandler.post(() -> callback.onSuccess(rows));
            } catch (Exception e) {
                mainHandler.post(() -> callback.onError(e));
            }
        });
    }

    // Synchronous versions for the scheduler (called on a background thread)
    public void saveScheduleSync(List<ScheduleItem> items) {
        scheduleDao.insertScheduleItems(items);
    }

    public List<ScheduleItem> getScheduleByDateSync(String date) {
        return scheduleDao.getScheduleByDate(date);
    }

    public void replaceGeneratedForDateSync(String date, List<ScheduleItem> items) {
        scheduleDao.replaceGeneratedForDate(date, items);
    }

    /** Retires automatic slots that started before {@code keepFrom} as history, keeps later ones, inserts {@code items}. */
    public void replaceMissedGeneratedForDateSync(String date, List<ScheduleItem> items, long keepFrom) {
        scheduleDao.replaceMissedGeneratedForDate(date, items, keepFrom);
    }

    public void replaceMissedGeneratedForDateSync(String date, List<ScheduleItem> items, long keepFrom, long cutAt) {
        scheduleDao.replaceMissedGeneratedForDate(date, items, keepFrom, cutAt);
    }

    /** See {@link ScheduleDao#retireMissedGenerated}. */
    public int retireMissedGeneratedSync(String date, long before, long cutAt) {
        return scheduleDao.retireMissedGenerated(date, before, cutAt);
    }

    public void replaceGeneratedForDateSync(String date, List<ScheduleItem> items, long preserveBefore) {
        scheduleDao.replaceGeneratedForDate(date, items, preserveBefore);
    }

    public void clearPlanNotice() {
        executor.execute(() -> {
            try { scheduleDao.clearPlanNotice(); }
            catch (RuntimeException e) { android.util.Log.w("ScheduleRepository", "Could not clear the plan notice", e); }
        });
    }

    /** Tasks whose slots placed by hand exceed their remaining work, read on the database thread. */
    public void getLockConflicts(TaskRepository.Callback<List<com.tempo.app.scheduler.ScheduleService.LockConflict>> callback) {
        executor.execute(() -> {
            try {
                List<com.tempo.app.scheduler.ScheduleService.LockConflict> conflicts =
                        com.tempo.app.scheduler.ScheduleService.lockConflicts(System.currentTimeMillis());
                mainHandler.post(() -> callback.onSuccess(conflicts));
            } catch (Exception e) {
                mainHandler.post(() -> callback.onError(e));
            }
        });
    }

    /** Shortens a task's excess locked time after the user confirmed it (see ScheduleDao#trimExcessLocks). */
    public void trimExcessLocks(int taskId, TaskRepository.Callback<Integer> callback) {
        executor.execute(() -> {
            try {
                int changed = scheduleDao.trimExcessLocks(taskId);
                mainHandler.post(() -> callback.onSuccess(changed));
            } catch (Exception e) {
                mainHandler.post(() -> callback.onError(e));
            }
        });
    }

    /** Whether the saved plan is stale (P1-08), read on the database thread. */
    public void getPlanState(TaskRepository.Callback<com.tempo.app.scheduler.ScheduleState.Snapshot> callback) {
        executor.execute(() -> {
            try {
                com.tempo.app.scheduler.ScheduleState.Snapshot state = scheduleDao.planState();
                mainHandler.post(() -> callback.onSuccess(state));
            } catch (Exception e) {
                mainHandler.post(() -> callback.onError(e));
            }
        });
    }

    public void updatePlannedTime(int scheduleId, String date, long start, long end, TaskRepository.Callback<Integer> callback) {
        updatePlannedTime(scheduleId, date, start, end, null, callback);
    }

    public void updatePlannedTime(int scheduleId, String date, long start, long end,
                                  ScheduleDao.RemainingConflict confirmation, TaskRepository.Callback<Integer> callback) {
        executor.execute(() -> {
            try {
                int rows = scheduleDao.updatePlannedTime(scheduleId, date, start, end, confirmation);
                mainHandler.post(() -> callback.onSuccess(rows));
            } catch (Exception e) {
                mainHandler.post(() -> callback.onError(e));
            }
        });
    }
}
