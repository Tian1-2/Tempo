package com.tempo.app.repository;

import android.os.Handler;
import android.os.Looper;

import com.tempo.app.database.UserProfileDao;
import com.tempo.app.model.UserProfile;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class UserProfileRepository {

    private final ExecutorService executor;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private final UserProfileDao userProfileDao;

    /** Own worker thread; prefer {@link RepositoryProvider}, which shares one. */
    public UserProfileRepository(UserProfileDao userProfileDao) {
        this(userProfileDao, Executors.newSingleThreadExecutor());
    }

    public UserProfileRepository(UserProfileDao userProfileDao, ExecutorService executor) {
        this.executor = executor;
        this.userProfileDao = userProfileDao;
    }

    public void getProfile(TaskRepository.Callback<UserProfile> callback) {
        executor.execute(() -> {
            try {
                UserProfile profile = userProfileDao.getProfile();
                mainHandler.post(() -> callback.onSuccess(profile));
            } catch (Exception e) {
                mainHandler.post(() -> callback.onError(e));
            }
        });
    }

    public void saveProfile(UserProfile profile,
                            TaskRepository.Callback<Long> callback) {
        executor.execute(() -> {
            try {
                long id = userProfileDao.saveProfile(profile);
                mainHandler.post(() -> callback.onSuccess(id));
            } catch (Exception e) {
                mainHandler.post(() -> callback.onError(e));
            }
        });
    }

    // Synchronous version for the scheduler
    public UserProfile getProfileSync() {
        return userProfileDao.getProfile();
    }
}