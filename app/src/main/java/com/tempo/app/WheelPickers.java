package com.tempo.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.NumberPicker;

import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.Locale;

/** NumberPicker wheels for task deadlines and manually adjusted schedule slots. */
public final class WheelPickers {
    private WheelPickers() { }

    public static void pickTime(Activity activity, EditText target, boolean allowEndOfDay) {
        Calendar selected = Calendar.getInstance();
        int initialHour = selected.get(Calendar.HOUR_OF_DAY);
        int initialMinute = selected.get(Calendar.MINUTE);
        String value = target.getText().toString().trim();
        if (allowEndOfDay && "24:00".equals(value)) {
            initialHour = 24;
            initialMinute = 0;
        } else if (value.matches("(?:[01]\\d|2[0-3]):[0-5]\\d")) {
            initialHour = Integer.parseInt(value.substring(0, 2));
            initialMinute = Integer.parseInt(value.substring(3));
        }
        showTime(activity, selected, initialHour, initialMinute, target, false, allowEndOfDay);
    }

    public static void pickDeadline(Activity activity, EditText target) {
        Calendar selected = Calendar.getInstance();
        SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US);
        format.setLenient(false);
        try {
            Date date = format.parse(target.getText().toString().trim());
            if (date != null) selected.setTime(date);
        } catch (ParseException ignored) { }

        LinearLayout wheels = row(activity);
        NumberPicker year = wheel(activity, selected.get(Calendar.YEAR), 2020, 2100);
        NumberPicker month = wheel(activity, selected.get(Calendar.MONTH) + 1, 1, 12);
        NumberPicker day = wheel(activity, selected.get(Calendar.DAY_OF_MONTH), 1,
                selected.getActualMaximum(Calendar.DAY_OF_MONTH));
        year.setOnValueChangedListener((picker, oldValue, newValue) -> updateDayMaximum(year, month, day));
        month.setOnValueChangedListener((picker, oldValue, newValue) -> updateDayMaximum(year, month, day));
        wheels.addView(year, weight()); wheels.addView(month, weight()); wheels.addView(day, weight());
        new AlertDialog.Builder(activity).setTitle("Choose deadline date").setView(wheels)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Next", (dialog, which) -> {
                    selected.set(year.getValue(), month.getValue() - 1, day.getValue());
                    showTime(activity, selected, selected.get(Calendar.HOUR_OF_DAY),
                            selected.get(Calendar.MINUTE), target, true, false);
                }).show();
    }

    private static void showTime(Activity activity, Calendar selected, int initialHour, int initialMinute,
                                 EditText target, boolean deadline, boolean allowEndOfDay) {
        LinearLayout wheels = row(activity);
        int maxHour = allowEndOfDay ? 24 : 23;
        int clampedHour = Math.max(0, Math.min(maxHour, initialHour));
        int clampedMinute = clampedHour == 24 ? 0 : Math.max(0, Math.min(59, initialMinute));
        NumberPicker hour = wheel(activity, clampedHour, 0, maxHour);
        NumberPicker minute = wheel(activity, clampedMinute, 0, 59);
        hour.setFormatter(value -> String.format(Locale.US, "%02d", value));
        minute.setFormatter(value -> String.format(Locale.US, "%02d", value));
        if (allowEndOfDay) {
            minute.setEnabled(clampedHour != 24);
            hour.setOnValueChangedListener((picker, oldValue, newValue) -> {
                if (newValue == 24) minute.setValue(0);
                minute.setEnabled(newValue != 24);
            });
        }
        wheels.addView(hour, weight()); wheels.addView(minute, weight());
        new AlertDialog.Builder(activity).setTitle(deadline ? "Choose deadline time" : "Choose time")
                .setView(wheels).setNegativeButton("Cancel", null)
                .setPositiveButton("Done", (dialog, which) -> {
                    if (deadline) {
                        selected.set(Calendar.HOUR_OF_DAY, hour.getValue());
                        selected.set(Calendar.MINUTE, minute.getValue());
                        target.setText(new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
                                .format(selected.getTime()));
                    } else {
                        target.setText(String.format(Locale.US, "%02d:%02d",
                                hour.getValue(), minute.getValue()));
                    }
                }).show();
    }

    private static void updateDayMaximum(NumberPicker year, NumberPicker month, NumberPicker day) {
        Calendar date = Calendar.getInstance();
        date.set(year.getValue(), month.getValue() - 1, 1);
        int maximum = date.getActualMaximum(Calendar.DAY_OF_MONTH);
        if (day.getValue() > maximum) day.setValue(maximum);
        day.setMaxValue(maximum);
    }

    private static NumberPicker wheel(Activity activity, int value, int min, int max) {
        NumberPicker picker = new NumberPicker(activity);
        picker.setMinValue(min); picker.setMaxValue(max); picker.setValue(value);
        picker.setWrapSelectorWheel(false);
        picker.setDescendantFocusability(NumberPicker.FOCUS_BLOCK_DESCENDANTS);
        return picker;
    }

    private static LinearLayout row(Activity activity) {
        LinearLayout layout = new LinearLayout(activity);
        layout.setOrientation(LinearLayout.HORIZONTAL);
        int horizontal = (int) (activity.getResources().getDisplayMetrics().density * 20);
        layout.setPadding(horizontal, 0, horizontal, 0);
        return layout;
    }

    private static LinearLayout.LayoutParams weight() {
        return new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1);
    }
}
