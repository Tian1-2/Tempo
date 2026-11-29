package com.tempo.app.database;

import android.content.ContentValues;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import com.tempo.app.model.TaskFeedback;

import java.util.ArrayList;
import java.util.List;

public class TaskFeedbackDao {

    private final AppDatabaseHelper dbHelper;

    public TaskFeedbackDao(AppDatabaseHelper dbHelper) {
        this.dbHelper = dbHelper;
    }

    private TaskFeedback cursorToFeedback(Cursor cursor) {
        TaskFeedback fb = new TaskFeedback();
        fb.setFeedbackId(cursor.getInt(cursor.getColumnIndexOrThrow("feedback_id")));
        fb.setTaskId(cursor.getInt(cursor.getColumnIndexOrThrow("task_id")));
        fb.setActualDuration(cursor.getInt(cursor.getColumnIndexOrThrow("actual_duration")));
        fb.setActualDifficulty(cursor.getInt(cursor.getColumnIndexOrThrow("actual_difficulty")));
        fb.setCompletionStatus(cursor.getString(cursor.getColumnIndexOrThrow("completion_status")));
        fb.setCompletedAt(cursor.getLong(cursor.getColumnIndexOrThrow("completed_at")));
        fb.setNotes(cursor.getString(cursor.getColumnIndexOrThrow("notes")));
        return fb;
    }

    public long insertFeedback(TaskFeedback fb) {
        SQLiteDatabase db = dbHelper.getWritableDatabase();
        ContentValues values = new ContentValues();
        values.put("task_id", fb.getTaskId());
        values.put("actual_duration", fb.getActualDuration());
        values.put("actual_difficulty", fb.getActualDifficulty());
        values.put("completion_status", fb.getCompletionStatus());
        values.put("completed_at", fb.getCompletedAt());
        values.put("notes", fb.getNotes());
        return db.insert("task_feedback", null, values);
    }

    public List<TaskFeedback> getFeedbackByTaskId(int taskId) {
        List<TaskFeedback> list = new ArrayList<>();
        SQLiteDatabase db = dbHelper.getReadableDatabase();
        try (Cursor cursor = db.query("task_feedback", null,
                "task_id = ?", new String[]{String.valueOf(taskId)},
                null, null, "completed_at DESC")) {
            while (cursor.moveToNext()) {
                list.add(cursorToFeedback(cursor));
            }
        }
        return list;
    }

    public List<TaskFeedback> getAllFeedback() {
        List<TaskFeedback> list = new ArrayList<>();
        SQLiteDatabase db = dbHelper.getReadableDatabase();
        try (Cursor cursor = db.query("task_feedback", null,
                null, null, null, null, "completed_at DESC")) {
            while (cursor.moveToNext()) {
                list.add(cursorToFeedback(cursor));
            }
        }
        attachTrustedSegments(db, list);
        return list;
    }

    /** Verified timer segments, so daily totals can split a session across midnight (P2-R13). */
    private static void attachTrustedSegments(SQLiteDatabase db, List<TaskFeedback> list) {
        java.util.Map<Integer, java.util.List<Long>> byId = new java.util.HashMap<>();
        try (Cursor c = db.rawQuery("SELECT g.feedback_id, g.started_at, g.ended_at FROM session_segments g "
                + "JOIN session_details d ON d.feedback_id = g.feedback_id WHERE d.timing_valid = 1 "
                + "ORDER BY g.feedback_id, g.segment_index", null)) {
            while (c.moveToNext()) {
                java.util.List<Long> values = byId.computeIfAbsent(c.getInt(0), k -> new java.util.ArrayList<>());
                values.add(c.getLong(1)); values.add(c.getLong(2));
            }
        }
        for (TaskFeedback f : list) {
            java.util.List<Long> values = byId.get(f.getFeedbackId());
            if (values == null) continue;
            long[] segments = new long[values.size()];
            for (int i = 0; i < segments.length; i++) segments[i] = values.get(i);
            f.setTrustedSegments(segments);
        }
    }
}