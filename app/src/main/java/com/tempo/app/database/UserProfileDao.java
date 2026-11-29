package com.tempo.app.database;

import android.content.ContentValues;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import com.tempo.app.model.UserProfile;

public class UserProfileDao {

    private final AppDatabaseHelper dbHelper;

    public UserProfileDao(AppDatabaseHelper dbHelper) {
        this.dbHelper = dbHelper;
    }

    private UserProfile cursorToProfile(Cursor cursor) {
        UserProfile p = new UserProfile();
        p.setProfileId(cursor.getInt(cursor.getColumnIndexOrThrow("profile_id")));
        p.setWakeTime(cursor.getString(cursor.getColumnIndexOrThrow("wake_time")));
        p.setSleepTime(cursor.getString(cursor.getColumnIndexOrThrow("sleep_time")));
        p.setBreakfastTime(cursor.getString(cursor.getColumnIndexOrThrow("breakfast_time")));
        p.setLunchTime(cursor.getString(cursor.getColumnIndexOrThrow("lunch_time")));
        p.setDinnerTime(cursor.getString(cursor.getColumnIndexOrThrow("dinner_time")));
        p.setFocusDuration(cursor.getInt(cursor.getColumnIndexOrThrow("focus_duration")));
        p.setBreakDuration(cursor.getInt(cursor.getColumnIndexOrThrow("break_duration")));
        p.setDailyCapacity(cursor.getInt(cursor.getColumnIndexOrThrow("daily_capacity")));
        p.setPreferredStartTime(cursor.getString(cursor.getColumnIndexOrThrow("preferred_start_time")));
        // Since V8 weekly commitments live in their own table (see FixedCommitmentDao).
        p.setFixedBlocks(FixedCommitmentDao.read(dbHelper.getReadableDatabase()));
        return p;
    }

    public UserProfile getProfile() {
        SQLiteDatabase db = dbHelper.getReadableDatabase();
        try (Cursor cursor = db.query("user_profile", null,
                null, null, null, null, "profile_id ASC", "1")) {
            if (cursor.moveToFirst()) {
                return cursorToProfile(cursor);
            }
        }
        return null;
    }

    public long saveProfile(UserProfile p) {
        SQLiteDatabase db = dbHelper.getWritableDatabase();
        ContentValues values = new ContentValues();
        values.put("wake_time", p.getWakeTime());
        values.put("sleep_time", p.getSleepTime());
        values.put("breakfast_time", p.getBreakfastTime());
        values.put("lunch_time", p.getLunchTime());
        values.put("dinner_time", p.getDinnerTime());
        values.put("focus_duration", p.getFocusDuration());
        values.put("break_duration", p.getBreakDuration());
        values.put("daily_capacity", p.getDailyCapacity());
        values.put("preferred_start_time", p.getPreferredStartTime());

        values.putNull("fixed_blocks"); // legacy column, kept empty since V8

        // Profile and commitments are saved together: a bad commitment leaves both unchanged.
        db.beginTransaction();
        try {
            UserProfile existing = getProfile();
            // A failed write must fail the whole save, never commit the commitments alone (P2-R15).
            long result;
            if (existing == null) {
                result = db.insertOrThrow("user_profile", null, values);
            } else {
                result = db.update("user_profile", values, "profile_id = ?", new String[]{String.valueOf(existing.getProfileId())});
                if (result != 1) throw new IllegalStateException("Could not save the profile.");
            }
            FixedCommitmentDao.replace(db, p.getFixedBlocks());
            db.setTransactionSuccessful();
            return result;
        } finally {
            db.endTransaction();
        }
    }
}