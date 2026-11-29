package com.tempo.app.export;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Builds a CSV of every saved activity record (one row per focus session or manual entry), with
 * the task it belongs to. Opens directly in Excel, Numbers or Google Sheets. Call off the UI thread.
 */
public final class CsvExport {
    /**
     * One row per record. Category, type, estimate and deadline are the task's values today (the
     * headers say so, P3-R19); "Estimate at first start" is the estimate frozen in the task's
     * learning snapshot when work on it first started, empty when there is none (never guessed).
     */
    public static final String[] HEADER = {"Date", "Time", "Task", "Category (current)", "Type (current)", "Minutes",
            "Outcome", "Difficulty (1-5)", "Estimate at first start (min)", "Current estimate (min)", "Current deadline",
            "Archived", "Notes"};

    private CsvExport() {}

    public static String build(SQLiteDatabase db) {
        StringBuilder out = new StringBuilder("\uFEFF"); // byte-order mark: Excel then reads UTF-8 (e.g. Chinese) correctly
        line(out, HEADER);
        SimpleDateFormat day = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
        SimpleDateFormat clock = new SimpleDateFormat("HH:mm", Locale.US);
        SimpleDateFormat stamp = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US);
        try (Cursor c = db.rawQuery("SELECT f.completed_at, t.title, t.category, t.task_type, f.actual_duration, "
                + "f.completion_status, f.actual_difficulty, t.estimated_duration, t.deadline, t.archived, f.notes, s.estimate "
                + "FROM task_feedback f JOIN tasks t ON t.task_id = f.task_id LEFT JOIN learning_snapshots s ON s.task_id = t.task_id "
                + "ORDER BY f.completed_at, f.feedback_id", null)) {
            while (c.moveToNext()) {
                long at = c.getLong(0);
                long deadline = c.isNull(8) ? 0 : c.getLong(8);
                line(out, new String[]{
                        at > 0 ? day.format(new Date(at)) : "", at > 0 ? clock.format(new Date(at)) : "",
                        text(c, 1), text(c, 2), text(c, 3), text(c, 4), outcome(text(c, 5)),
                        c.isNull(6) || c.getInt(6) <= 0 ? "" : String.valueOf(c.getInt(6)), text(c, 11), text(c, 7),
                        deadline > 0 ? stamp.format(new Date(deadline)) : "", c.getInt(9) != 0 ? "yes" : "no", text(c, 10)});
            }
        }
        return out.toString();
    }

    private static String text(Cursor c, int i) { return c.isNull(i) ? "" : c.getString(i); }

    private static String outcome(String status) {
        if ("COMPLETED".equals(status)) return "Finished";
        if ("IN_PROGRESS".equals(status) || "PARTIAL".equals(status)) return "In progress";
        return status == null ? "" : status;
    }

    static void line(StringBuilder out, String[] cells) {
        for (int i = 0; i < cells.length; i++) {
            if (i > 0) out.append(',');
            out.append(escape(cells[i]));
        }
        out.append("\r\n");
    }

    /** RFC 4180: quote cells containing a comma, quote or line break, doubling inner quotes. */
    public static String escape(String value) {
        if (value == null) return "";
        String safe = formulaLike(value) ? "'" + value : value;
        if (safe.contains(",") || safe.contains("\"") || safe.contains("\n") || safe.contains("\r")) {
            return "\"" + safe.replace("\"", "\"\"") + "\"";
        }
        return safe;
    }

    /**
     * Text a spreadsheet could run as a formula (P3-R18): starting with = + - @, a tab or a carriage
     * return, also after leading spaces (some spreadsheets trim them), or with a full-width = or +.
     * A plain number such as -5 or 2.5 stays a number.
     */
    static boolean formulaLike(String value) {
        if (value.isEmpty()) return false;
        if (value.matches("-?\\d+(\\.\\d+)?")) return false;
        char first = value.charAt(0);
        if (first == '\t' || first == '\r') return true;
        String trimmed = value.replaceFirst("^[ \\u00A0\\u3000]+", "");
        return !trimmed.isEmpty() && "=+-@\uFF1D\uFF0B".indexOf(trimmed.charAt(0)) >= 0;
    }
}
