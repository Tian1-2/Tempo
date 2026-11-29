package com.tempo.app;

import android.content.Context;
import com.tempo.app.scheduler.FixedBlocks;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.Spinner;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.content.Intent;
import android.os.Bundle;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;

import com.tempo.app.home.DailyReview;
import com.tempo.app.home.SampleData;
import com.tempo.app.home.InternDemoData;
import com.tempo.app.ui.Ui;
import com.tempo.app.model.UserProfile;
import com.tempo.app.repository.RepositoryProvider;
import com.tempo.app.repository.TaskRepository;
import com.tempo.app.scheduler.AutoScheduler;
import com.tempo.app.scheduler.DefaultScheduleConstraints;

import java.util.Locale;

/** Profile settings: every value can be dragged on a slider or typed into its field. */
public class ProfileSettingsActivity extends AppCompatActivity implements com.tempo.app.ui.BottomNav.Guard {
    /** The system "save as" screen: no storage permission needed, the user picks where the file goes. */
    private final androidx.activity.result.ActivityResultLauncher<String> exportCsv = registerForActivityResult(
            new androidx.activity.result.contract.ActivityResultContracts.CreateDocument("text/csv"), uri -> {
                if (uri == null) return;
                new Thread(() -> {
                    boolean failed = false;
                    String error = null;
                    try (java.io.OutputStream out = getContentResolver().openOutputStream(uri)) {
                        if (out == null) throw new java.io.IOException("No file");
                        out.write(com.tempo.app.export.CsvExport.build(
                                RepositoryProvider.getDatabaseHelper().getReadableDatabase())
                                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    } catch (Exception e) {
                        failed = true;
                        error = e.getMessage() != null && !e.getMessage().isEmpty()
                                ? e.getMessage() : e.getClass().getSimpleName();
                    }
                    final boolean isError = failed;
                    final String failure = error;
                    runOnUiThread(() -> {
                        if (isFinishing() || isDestroyed()) return;
                        Toast.makeText(this, !isError ? "Exported" : "Could not export: " + failure,
                                Toast.LENGTH_LONG).show();
                    });
                }, "csv-export").start();
            });

    private final int BG = com.tempo.app.ui.Ui.BG;
    private final int INK = com.tempo.app.ui.Ui.INK;
    private final int MUTED = com.tempo.app.ui.Ui.MUTED;
    private final int MINT = com.tempo.app.ui.Ui.MINT;
    private final int MINT_SOFT = com.tempo.app.ui.Ui.MINT_SOFT;
    private final int GREEN = com.tempo.app.ui.Ui.GREEN;
    private final int BORDER = com.tempo.app.ui.Ui.LINE;
    private final int MEAL = com.tempo.app.ui.Ui.LIFE;

    private UserProfile profile;
    private LinearLayout body;
    private TextView save;
    private View saveBar;
    /** True once the person changed something that only applies after Save. */
    private boolean dirty;
    private DayStripView strip;
    private LinearLayout dayCard;
    private TextView summary;
    private TextView profileState, recommended;
    private String planningFailure;
    private String fixedBlocks = "";
    private LinearLayout commitments;
    private Field wake, sleep, breakfast, lunch, dinner, start, focus, rest, capacity;

    /** One slider + text input pair. Stored values are minutes; daily capacity is shown in hours. */
    private final class Field {
        final boolean time, hours;
        final int min, max, step;
        int value;
        EditText input;
        SeekBar bar;
        boolean syncing;

        Field(boolean time, int min, int max, int step, int value) {
            this(time, false, min, max, step, value);
        }

        Field(boolean time, boolean hours, int min, int max, int step, int value) {
            this.time = time; this.hours = hours;
            this.min = min; this.max = max; this.step = step; this.value = value;
        }

        String format(int minutes) {
            if (time) return String.format(Locale.US, "%02d:%02d", minutes / 60, minutes % 60);
            if (hours) return minutes % 60 == 0 ? String.valueOf(minutes / 60)
                    : String.format(Locale.US, "%.2f", minutes / 60.0).replaceAll("0+$", "").replaceAll("\\.$", "");
            return String.valueOf(minutes);
        }

        /** Parses typed text; returns null when it is not a valid value. */
        Integer parse(String text) {
            String t = text.trim();
            if (time) {
                if (!t.matches("\\d{1,2}:\\d{2}")) return null;
                int colon = t.indexOf(':');
                int h = Integer.parseInt(t.substring(0, colon));
                int m = Integer.parseInt(t.substring(colon + 1));
                return h <= 23 && m <= 59 ? h * 60 + m : null;
            }
            if (!t.matches(hours ? "\\d{1,2}(?:\\.\\d{1,2})?" : "\\d{1,4}")) return null;
            int v;
            if (hours) {
                double minutes = Double.parseDouble(t) * 60;
                v = (int) Math.round(minutes);
                if (Math.abs(minutes - v) > 0.000001 || v % step != 0) return null;
            } else v = Integer.parseInt(t);
            return v >= min && v <= max ? v : null;
        }

        void set(int minutes, boolean updateText) {
            value = minutes;
            syncing = true;
            bar.setProgress((Math.max(min, Math.min(max, minutes)) - min + step / 2) / step);
            if (updateText) input.setText(format(minutes));
            syncing = false;
            refreshSummary();
        }
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        RepositoryProvider.init(this);
        getOnBackPressedDispatcher().addCallback(this, new androidx.activity.OnBackPressedCallback(true) {
            @Override public void handleOnBackPressed() {
                if (canLeave(() -> { setEnabled(false); finish(); })) {
                    setEnabled(false);
                    finish();
                }
            }
        });
        getWindow().setStatusBarColor(BG);
        getWindow().getDecorView().setSystemUiVisibility(com.tempo.app.ui.Ui.isDark() ? 0 : View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);
        getWindow().setNavigationBarColor(BG);

        // Profile is a top-level tab: page = scrolling settings, a Save bar that appears only when
        // something changed, then the shared bottom bar. Save never covers the bar.
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);
        ScrollView scroll = new ScrollView(this);
        scroll.setVerticalScrollBarEnabled(false);
        body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(20), dp(20), dp(20), dp(24));
        scroll.addView(body);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        setContentView(root);
        com.tempo.app.ui.Ui.fitSystemBars(this);

        TextView heading = text("Profile", 30, INK, true);
        body.addView(heading);
        space(body, 4);
        body.addView(text("Your routine, weekly classes, reminders and data. Tempo plans your days around these.", 14, MUTED, false));
        space(body, 14);
        View tip = com.tempo.app.ui.Tips.card(this, com.tempo.app.ui.Tips.PROFILE, "Set it once, Tempo does the rest",
                Ui.LILAC, Ui.LILAC_SOFT,
                "Drag a slider or tap a value to type it. Save appears when you change something.",
                "Add classes under Fixed weekly commitments so Tempo never plans over them.",
                "Reminders, categories and CSV export are further down.");
        if (tip != null) { body.addView(tip); space(body, 14); }

        profileState = text("Loading your routine…", 14, MUTED, false);
        body.addView(profileState);
        recommended = Ui.secondary(this, "Use recommended routine");
        recommended.setOnClickListener(v -> useRecommendedRoutine());
        recommended.setVisibility(View.GONE);
        body.addView(recommended);
        space(body, 16);

        dayCard = card();
        dayCard.setPadding(dp(16), dp(16), dp(16), dp(16));
        dayCard.addView(eyebrow("YOUR DAY"));
        space(dayCard, 12);
        strip = new DayStripView(this);
        dayCard.addView(strip, new LinearLayout.LayoutParams(-1, dp(20)));
        space(dayCard, 4);
        LinearLayout axis = new LinearLayout(this);
        axis.addView(text("00:00", 11, MUTED, false), new LinearLayout.LayoutParams(0, -2, 1));
        TextView noon = text("12:00", 11, MUTED, false);
        noon.setGravity(Gravity.CENTER);
        axis.addView(noon, new LinearLayout.LayoutParams(0, -2, 1));
        TextView midnight = text("24:00", 11, MUTED, false);
        midnight.setGravity(Gravity.END);
        axis.addView(midnight, new LinearLayout.LayoutParams(0, -2, 1));
        dayCard.addView(axis);
        space(dayCard, 10);
        summary = text("", 13, INK, false);
        dayCard.addView(summary);
        body.addView(dayCard);

        wake = new Field(true, 0, 1435, 5, 7 * 60);
        sleep = new Field(true, 0, 1435, 5, 23 * 60 + 30);
        breakfast = new Field(true, 0, 1435, 5, 8 * 60);
        lunch = new Field(true, 0, 1435, 5, 12 * 60 + 30);
        dinner = new Field(true, 0, 1435, 5, 18 * 60 + 30);
        start = new Field(true, 0, 1435, 5, 9 * 60);
        focus = new Field(false, 5, 120, 5, 25);
        rest = new Field(false, 0, 30, 1, 5);
        capacity = new Field(false, true, 30, 720, 15, 240);

        section("ROUTINE", Ui.WARM);
        LinearLayout routine = card();
        addField(routine, wake, "Wake up", null, null);
        addField(routine, sleep, "Bedtime", "Must be later than wake-up", null);
        body.addView(routine);

        section("MEALS · " + DefaultScheduleConstraints.MEAL_MINUTES + " MIN EACH", Ui.LIFE);
        LinearLayout meals = card();
        addField(meals, breakfast, "Breakfast", null, null);
        addField(meals, lunch, "Lunch", null, null);
        addField(meals, dinner, "Dinner", null, null);
        body.addView(meals);

        section("FOCUS", GREEN);
        LinearLayout focusCard = card();
        addField(focusCard, start, "Best focus time", "Hard tasks go into the " + DefaultScheduleConstraints.PRODUCTIVE_MINUTES / 60 + " h after this", null);
        addField(focusCard, focus, "Focus session", "One block of deep work", "min");
        addField(focusCard, rest, "Break", "Rest between focus blocks", "min");
        addField(focusCard, capacity, "Daily task time", "Most Tempo will plan per day", "h");
        body.addView(focusCard);
        section("WEEKLY CLASSES", Ui.FIXED_INK);
        commitments = card();
        commitments.setPadding(dp(16), dp(18), dp(16), dp(16));
        body.addView(commitments);
        drawCommitments();

        section("CATEGORIES", Ui.LILAC);
        LinearLayout categoryCard = card();
        categoryCard.setPadding(dp(16), dp(14), dp(16), dp(14));
        categoryCard.addView(text("Task labels and colours", 15, INK, true));
        space(categoryCard, 2);
        categoryCard.addView(text("Study, Work and Life to start with. Add your own, such as Club or Part-time job.",
                13, MUTED, false));
        space(categoryCard, 10);
        TextView editCategories = Ui.secondary(this, "Edit categories");
        editCategories.setBackground(Ui.round(Ui.LILAC_SOFT, dp(16)));
        editCategories.setTextColor(Ui.LILAC);
        editCategories.setOnClickListener(v -> startActivity(new Intent(this, CategoriesActivity.class)));
        categoryCard.addView(editCategories);
        body.addView(categoryCard);

        section("YOUR DATA", Ui.SKY);
        LinearLayout dataCard = card();
        dataCard.setPadding(dp(16), dp(14), dp(16), dp(14));
        dataCard.addView(text("Export to a spreadsheet", 15, INK, true));
        space(dataCard, 2);
        dataCard.addView(text("Saves every activity record (date, task, category, minutes, outcome) as a CSV file "
                + "you can open in Excel or Google Sheets. Everything else stays on this phone.", 13, MUTED, false));
        space(dataCard, 10);
        TextView export = Ui.secondary(this, "⬇  Export CSV");
        export.setBackground(Ui.round(Ui.SKY_SOFT, dp(16)));
        export.setTextColor(Ui.SKY);
        export.setOnClickListener(v -> {
            try {
                exportCsv.launch("tempo-export-"
                        + new java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(new java.util.Date()) + ".csv");
            } catch (android.content.ActivityNotFoundException e) {
                Toast.makeText(this, "No file picker available to export CSV", Toast.LENGTH_LONG).show();
            }
        });
        dataCard.addView(export);
        body.addView(dataCard);

        section("REMINDERS", Ui.WARM);
        reminderCard = card();
        reminderCard.setPadding(dp(16), dp(10), dp(16), dp(14));
        body.addView(reminderCard);
        renderReminders();

        section("MORE", Ui.MUTED);
        LinearLayout more = card();
        more.setPadding(dp(8), dp(6), dp(8), dp(6));
        more.addView(moreRow("🕘", "Activity history", "Every recorded session; tap one to correct it",
                Ui.SKY_SOFT, Ui.SKY, () -> startActivity(new Intent(this, SessionHistoryActivity.class))));
        more.addView(moreRow("☰", "All tasks", "Edit, archive, restore or delete",
                Ui.LILAC_SOFT, Ui.LILAC, () -> startActivity(new Intent(this, ManageTasksActivity.class))));
        more.addView(moreRow("📖", "How to use Tempo", "Step-by-step guide to every feature",
                Ui.PEACH_SOFT, Ui.WARM, () -> startActivity(new Intent(this, GuideActivity.class))));
        body.addView(more);

        // Demo seeding is available only through a hidden debug gesture.
        if ((getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            heading.setOnLongClickListener(v -> { confirmSampleData(); return true; });
        }

        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(20), dp(10), dp(20), 0);
        TextView unsaved = text("Unsaved changes", 13, Ui.WARM, true);
        bar.addView(unsaved, new LinearLayout.LayoutParams(0, -2, 1));
        save = text("Save", 15, Color.WHITE, true);
        save.setGravity(Gravity.CENTER);
        save.setPadding(dp(22), 0, dp(22), 0);
        save.setBackground(Ui.round(com.tempo.app.ui.Ui.ACTION, dp(14)));
        save.setOnClickListener(v -> save());
        bar.addView(save, new LinearLayout.LayoutParams(-2, dp(46)));
        saveBar = bar;
        saveBar.setVisibility(View.GONE);
        root.addView(saveBar, new LinearLayout.LayoutParams(-1, -2));
        root.addView(com.tempo.app.ui.BottomNav.create(this, com.tempo.app.ui.BottomNav.Tab.PROFILE, null));
        refreshSummary();

        // Rebuilt page (rotation, dark mode switch, process death): unsaved input comes back, and the
        // profile read below keeps it because the page is dirty (P2-R14).
        if (state != null && state.getBoolean("draftDirty", false)) restoreDraft(state);
        RepositoryProvider.getUserProfileRepository().getProfile(new TaskRepository.Callback<UserProfile>() {
            @Override public void onSuccess(UserProfile value) {
                if (isFinishing() || isDestroyed()) return;
                profile = value;
                if (value == null) {
                    profileState.setText("No routine saved yet. Enter your own values or apply a recommended starting point, then save to enable planning.");
                    recommended.setVisibility(View.VISIBLE);
                    save.setText("Save routine");
                    ((TextView) ((LinearLayout) saveBar).getChildAt(0)).setText("Not saved yet");
                    saveBar.setVisibility(View.VISIBLE);
                    refreshSummary();
                    return;
                }
                profileState.setText("Your saved routine · edit any value below.");
                recommended.setVisibility(View.GONE);
                save.setText("Save changes");
                if (dirty) return; // keep edits the user already made before the initial read finished
                saveBar.setVisibility(View.GONE);
                fixedBlocks = value.getFixedBlocks();
                drawCommitments();
                load(wake, value.getWakeTime()); load(sleep, value.getSleepTime());
                load(breakfast, value.getBreakfastTime()); load(lunch, value.getLunchTime());
                load(dinner, value.getDinnerTime()); load(start, value.getPreferredStartTime());
                if (value.getFocusDuration() > 0) focus.set(value.getFocusDuration(), true);
                if (value.getBreakDuration() >= 0) rest.set(value.getBreakDuration(), true);
                if (value.getDailyCapacity() > 0) capacity.set(value.getDailyCapacity(), true);
            }
            @Override public void onError(Exception error) {
                if (isFinishing() || isDestroyed()) return;
                Toast.makeText(ProfileSettingsActivity.this, "Could not read your profile", Toast.LENGTH_SHORT).show();
            }
        });
    }

    private Field[] draftFields() { return new Field[]{wake, sleep, breakfast, lunch, dinner, start, focus, rest, capacity}; }
    private static final String[] DRAFT_KEYS = {"wake", "sleep", "breakfast", "lunch", "dinner", "start", "focus", "rest", "capacity"};

    /** Unsaved edits survive a rebuilt page (P2-R14): the typed text of every field and the commitments. */
    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        if (!dirty || wake == null) return;
        out.putBoolean("draftDirty", true);
        Field[] fields = draftFields();
        for (int i = 0; i < fields.length; i++) out.putString("draft_" + DRAFT_KEYS[i], fields[i].input.getText().toString());
        out.putString("draftFixed", fixedBlocks);
    }

    private void restoreDraft(Bundle state) {
        Field[] fields = draftFields();
        for (int i = 0; i < fields.length; i++) {
            String text = state.getString("draft_" + DRAFT_KEYS[i]);
            if (text == null) continue;
            Integer value = fields[i].parse(text);
            if (value != null) fields[i].set(value, false);
            fields[i].input.setText(text); // also an unfinished (not yet valid) value the user was typing
        }
        fixedBlocks = state.getString("draftFixed", fixedBlocks);
        drawCommitments();
        refreshSummary();
        markDirty();
    }

    private void load(Field field, String hhmm) {
        Integer minutes = hhmm == null ? null : field.parse(hhmm);
        if (minutes != null) field.set(minutes, true);
    }

    private void drawCommitments() {
        commitments.removeAllViews();
        commitments.addView(text("Fixed weekly commitments", 16, INK, true));
        space(commitments, 5);
        commitments.addView(text("Reserve time for recurring classes or meetings. Save your routine to apply.", 13, MUTED, false));
        for (FixedBlocks.Entry entry : FixedBlocks.entries(fixedBlocks)) {
            space(commitments, 10);
            LinearLayout row = new LinearLayout(this);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(12), dp(4), dp(4), dp(4));
            row.setBackground(Ui.fixedBackground(this));
            LinearLayout description = new LinearLayout(this);
            description.setOrientation(LinearLayout.VERTICAL);
            description.setGravity(Gravity.CENTER_VERTICAL);
            description.setMinimumHeight(dp(48));
            description.addView(text(entry.title(), 15, Ui.INK, true));
            description.addView(text(entry.weeklyTime(), 13, Ui.INK, false));
            description.setContentDescription("Edit " + entry.title() + ", " + entry.weeklyTime());
            description.setOnClickListener(v -> editCommitment(entry));
            description.setFocusable(true);
            row.addView(description, new LinearLayout.LayoutParams(0, -2, 1));
            Button remove = new Button(this, null, android.R.attr.borderlessButtonStyle);
            remove.setText("Remove");
            remove.setAllCaps(false);
            remove.setTextColor(Ui.GREEN);
            remove.setContentDescription("Remove " + entry.title() + ", " + entry.weeklyTime());
            remove.setOnClickListener(v -> {
                java.util.List<String> rows = FixedBlocks.lines(fixedBlocks);
                rows.remove(entry.row);
                fixedBlocks = FixedBlocks.join(rows);
                markDirty();
                drawCommitments();
            });
            row.addView(remove);
            commitments.addView(row);
        }
        space(commitments, 14);
        TextView add = Ui.secondary(this, "+  Add weekly commitment");
        add.setOnClickListener(v -> editCommitment(null));
        commitments.addView(add);
    }

    private void editCommitment(FixedBlocks.Entry original) {
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(20), dp(12), dp(20), dp(8));
        EditText name = new EditText(this);
        name.setSingleLine(true);
        name.setHint("Name (optional)");
        name.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(60)});
        name.setText(original == null ? "" : original.name);
        form.addView(name);
        space(form, 8);
        form.addView(text("Repeats every", 13, MUTED, false));
        Spinner day = new Spinner(this);
        ArrayAdapter<String> weekdays = new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, FixedBlocks.DAYS);
        day.setAdapter(weekdays);
        day.setSelection(original == null ? java.util.Calendar.getInstance().get(java.util.Calendar.DAY_OF_WEEK) - 1 : original.day);
        form.addView(day, new LinearLayout.LayoutParams(-1, dp(48)));
        int[] times = {original == null ? 540 : original.start, original == null ? 600 : original.end};
        for (int i = 0; i < times.length; i++) {
            final int index = i;
            String label = i == 0 ? "Start" : "End";
            space(form, 6);
            Button choose = new Button(this);
            choose.setAllCaps(false);
            choose.setText(label + "   " + FixedBlocks.clock(times[i]));
            choose.setOnClickListener(v -> {
                int initial = times[index] % 1440;
                new android.app.TimePickerDialog(this, (picker, hour, minute) -> {
                    int value = 60 * hour + minute;
                    times[index] = index == 1 && value == 0 ? 1440 : value;
                    choose.setText(label + "   " + FixedBlocks.clock(times[index]));
                }, initial / 60, initial % 60, true).show();
            });
            form.addView(choose);
        }
        TextView error = text("", 13, Ui.RED, false);
        error.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        form.addView(error);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(form);
        android.app.AlertDialog dialog = new android.app.AlertDialog.Builder(this)
                .setTitle(original == null ? "Add weekly commitment" : "Edit weekly commitment")
                .setView(scroll).setNegativeButton("Cancel", null).setPositiveButton("Done", null).create();
        dialog.setOnShowListener(d -> dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            try {
                fixedBlocks = FixedBlocks.save(fixedBlocks, original, day.getSelectedItemPosition(),
                        times[0], times[1], name.getText().toString());
                markDirty();
                drawCommitments();
                dialog.dismiss();
            } catch (IllegalArgumentException invalid) { error.setText(invalid.getMessage()); }
        }));
        dialog.show();
    }

    private void useRecommendedRoutine() {
        wake.set(7 * 60, true); sleep.set(23 * 60 + 30, true);
        breakfast.set(8 * 60, true); lunch.set(12 * 60 + 30, true);
        dinner.set(18 * 60 + 30, true); start.set(9 * 60, true);
        focus.set(25, true); rest.set(5, true); capacity.set(240, true);
        profileState.setText("Recommended values applied · review them, then tap Save routine.");
        markDirty();
        refreshSummary();
    }

    private void addField(LinearLayout card, Field field, String label, String hint, String unit) {
        if (card.getChildCount() > 0) {
            View rule = new View(this);
            rule.setBackgroundColor(BORDER);
            card.addView(rule, new LinearLayout.LayoutParams(-1, dp(1)));
        }
        LinearLayout block = new LinearLayout(this);
        block.setOrientation(LinearLayout.VERTICAL);
        block.setPadding(0, dp(14), 0, dp(10));

        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        titles.addView(text(label, 15, INK, true));
        if (hint != null) titles.addView(text(hint, 12, MUTED, false));
        top.addView(titles, new LinearLayout.LayoutParams(0, -2, 1));

        LinearLayout chip = new LinearLayout(this);
        chip.setGravity(Gravity.CENTER);
        chip.setPadding(dp(10), 0, dp(10), 0);
        GradientDrawable chipBg = new GradientDrawable();
        chipBg.setColor(MINT_SOFT);
        chipBg.setCornerRadius(dp(12));
        chip.setBackground(chipBg);
        EditText input = new EditText(this);
        input.setBackground(null);
        input.setPadding(0, 0, 0, 0);
        input.setSingleLine(true);
        input.setGravity(Gravity.CENTER);
        input.setTextSize(15);
        input.setTextColor(GREEN);
        input.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        input.setMinWidth(dp(field.time ? 52 : field.hours ? 44 : 34));
        input.setInputType(field.time ? InputType.TYPE_CLASS_DATETIME | InputType.TYPE_DATETIME_VARIATION_TIME
                : field.hours ? InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL
                : InputType.TYPE_CLASS_NUMBER);
        input.setImeOptions(EditorInfo.IME_ACTION_DONE);
        input.setHint("e.g. " + field.format(field.value));
        input.setHintTextColor(MUTED);
        input.setText("");
        chip.addView(input);
        if (unit != null) {
            TextView unitView = text(" " + unit, 13, GREEN, true);
            chip.addView(unitView);
        }
        top.addView(chip, new LinearLayout.LayoutParams(-2, dp(36)));
        block.addView(top);

        SeekBar bar = new SeekBar(this);
        bar.setMax((field.max - field.min) / field.step);
        bar.setProgressTintList(ColorStateList.valueOf(GREEN));
        bar.setThumbTintList(ColorStateList.valueOf(GREEN));
        bar.setProgressBackgroundTintList(ColorStateList.valueOf(BORDER));
        LinearLayout.LayoutParams barParams = new LinearLayout.LayoutParams(-1, dp(36));
        barParams.leftMargin = -dp(14);
        barParams.rightMargin = -dp(14);
        block.addView(bar, barParams);
        card.addView(block);

        field.input = input;
        field.bar = bar;
        field.set(field.value, false);
        bar.setProgress(0);

        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (!fromUser || field.syncing) return;
                field.value = field.min + progress * field.step;
                field.syncing = true;
                input.setText(field.format(field.value));
                field.syncing = false;
                markDirty();
                refreshSummary();
            }
            @Override public void onStartTrackingTouch(SeekBar seekBar) { input.clearFocus(); }
            @Override public void onStopTrackingTouch(SeekBar seekBar) {}
        });
        input.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable s) {
                if (field.syncing) return;
                Integer parsed = field.parse(s.toString());
                if (parsed != null) field.set(parsed, false);
                if (field.input != null && field.input.hasFocus()) markDirty();
            }
        });
        input.setOnFocusChangeListener((v, hasFocus) -> {
            // On leaving the field, show the last valid value again in its canonical form.
            if (!hasFocus && !input.getText().toString().trim().isEmpty()
                    && field.parse(input.getText().toString()) == null) {
                field.syncing = true;
                input.setText(field.format(field.value));
                field.syncing = false;
            }
        });
    }

    private void refreshSummary() {
        if (summary == null || capacity == null || capacity.bar == null) return;
        Field[] all = {wake, sleep, breakfast, lunch, dinner, start, focus, rest, capacity};
        for (Field field : all) if (field == null || field.input == null
                || field.parse(field.input.getText().toString()) == null) {
            dayCard.setVisibility(View.GONE);
            return;
        }
        dayCard.setVisibility(View.VISIBLE);
        int awake = sleep.value - wake.value;
        summary.setText(awake > 0
                ? DailyReview.formatMinutes(awake) + " awake · up to " + DailyReview.formatMinutes(capacity.value)
                        + " of tasks · " + focus.value + " / " + rest.value + " rhythm"
                : "Bedtime must be later than wake-up");
        summary.setTextColor(awake > 0 ? INK : com.tempo.app.ui.Ui.RED);
        strip.update(wake.value, sleep.value, start.value, DefaultScheduleConstraints.PRODUCTIVE_MINUTES,
                new int[]{breakfast.value, lunch.value, dinner.value});
    }

    private void save() { save(null); }

    private void save(Runnable afterSave) {
        Field[] all = {wake, sleep, breakfast, lunch, dinner, start, focus, rest, capacity};
        for (Field f : all) {
            if (f.parse(f.input.getText().toString()) == null) {
                f.input.requestFocus();
                Toast.makeText(this, f.time ? "Use HH:mm, e.g. 07:30"
                                : f.hours ? "Enter 0.5–12 hours in 0.25-hour steps"
                                : "Enter a number between " + f.min + " and " + f.max,
                        Toast.LENGTH_SHORT).show();
                return;
            }
        }
        if (wake.value >= sleep.value) {
            Toast.makeText(this, "Bedtime must be later than wake-up", Toast.LENGTH_SHORT).show();
            return;
        }
        UserProfile updated = profile == null ? new UserProfile() : profile;
        updated.setWakeTime(wake.format(wake.value));
        updated.setSleepTime(sleep.format(sleep.value));
        updated.setBreakfastTime(breakfast.format(breakfast.value));
        updated.setLunchTime(lunch.format(lunch.value));
        updated.setDinnerTime(dinner.format(dinner.value));
        updated.setPreferredStartTime(start.format(start.value));
        updated.setFocusDuration(focus.value);
        updated.setBreakDuration(rest.value);
        updated.setFixedBlocks(fixedBlocks);
        updated.setDailyCapacity(capacity.value);
        save.setEnabled(false);
        save.setText("Saving…");
        RepositoryProvider.getUserProfileRepository().saveProfile(updated, new TaskRepository.Callback<Long>() {
            @Override public void onSuccess(Long id) {
                boolean firstSave = profile == null;
                profile = updated;
                // The routine changed, so re-plan today before leaving.
                AutoScheduler.replan(ProfileSettingsActivity.this, new AutoScheduler.Listener() {
                    @Override public void onScheduled(com.tempo.app.scheduler.ScheduleGenerator.Result result) {
                        saved(firstSave, "Saved · your plan is updated", afterSave); }
                    @Override public void onFailed(String message) { planningFailure = message;
                        if (!isFinishing() && !isDestroyed()) new android.app.AlertDialog.Builder(ProfileSettingsActivity.this)
                                .setTitle("Routine saved · plan unchanged").setMessage(message)
                                .setCancelable(false).setPositiveButton("OK", (d,w) -> saved(firstSave, "Routine saved", afterSave)).show(); }
                });
            }
            @Override public void onError(Exception error) {
                if (isFinishing() || isDestroyed()) return;
                save.setEnabled(true);
                save.setText("Save");
                Toast.makeText(ProfileSettingsActivity.this, "Could not save: " + error.getMessage(), Toast.LENGTH_LONG).show();
            }
        });
    }

    private void confirmSampleData() {
        new android.app.AlertDialog.Builder(this)
                .setTitle("Choose demo data")
                .setItems(new String[]{"General sample week", "Internship + evening classes"},
                        (d,which) -> confirmSampleData(which==1))
                .setNegativeButton("Cancel", null).show();
    }

    private void confirmSampleData(boolean internship) {
        new android.app.AlertDialog.Builder(this)
                .setTitle(internship ? "Load internship demo?" : "Load sample data?")
                .setMessage(internship
                        ? "Use an empty demo installation set to Monday, 07:00–08:25. Suggested: 23 Nov 2026, 08:00. This replaces the routine and adds simulated history, a Monday meeting, 19:00–22:00 classes and two manually placed personal tasks."
                        : "Adds a week of simulated tasks and focus sessions, then plans the next seven days. This only works while the app has no tasks, including archived tasks.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Load", (d, w) -> loadSampleData(internship))
                .show();
    }

    private void loadSampleData(boolean internship) {
        save.setEnabled(false);
        java.util.concurrent.ExecutorService worker=java.util.concurrent.Executors.newSingleThreadExecutor();
        worker.execute(() -> {
            boolean failed = false;
            String error = null;
            try {
                if(internship) InternDemoData.seed(RepositoryProvider.getDatabaseHelper(),System.currentTimeMillis());
                else SampleData.seed();
            } catch (Exception e) {
                failed = true;
                error = e.getMessage() != null && !e.getMessage().isEmpty()
                        ? e.getMessage() : e.getClass().getSimpleName();
            } finally { worker.shutdown(); }
            boolean isError = failed;
            String failure = error;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (isError) {
                    save.setEnabled(true);
                    Toast.makeText(this, failure, Toast.LENGTH_LONG).show();
                    return;
                }
                AutoScheduler.replan(ProfileSettingsActivity.this, new AutoScheduler.Listener() {
                    @Override public void onScheduled(com.tempo.app.scheduler.ScheduleGenerator.Result result) { done("Sample data loaded"); }
                    @Override public void onFailed(String message) {
                        planningFailure=message;done("Sample data loaded; planning needs attention");
                    }
                });
            });
        });
    }

    /** First save (from the Get started guide) returns to Home; later saves stay on this tab. */
    private void saved(boolean firstSave, String message, Runnable afterSave) {
        if (isFinishing() || isDestroyed()) return;
        dirty = false;
        save.setEnabled(true);
        save.setText("Save changes");
        saveBar.setVisibility(View.GONE);
        profileState.setText("Your saved routine · edit any value below.");
        if (afterSave != null) {
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
            afterSave.run();
            return;
        }
        if (firstSave) { done(message); return; }
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }

    private void markDirty() {
        if (dirty || saveBar == null) return;
        dirty = true;
        saveBar.setVisibility(View.VISIBLE);
    }

    /** Leaving with unsaved changes asks first (Back and the bottom bar both come here). */
    @Override public boolean canLeave(Runnable leave) {
        if (!dirty) return true;
        new android.app.AlertDialog.Builder(this).setTitle("Discard changes?")
                .setMessage("Your routine changes are not saved yet.")
                .setNegativeButton("Keep editing", null)
                .setNeutralButton("Discard", (d, w) -> { dirty = false; leave.run(); })
                .setPositiveButton("Save", (d, w) -> save(leave)).show();
        return false;
    }

    private View moreRow(String glyph, String title, String subtitle, int surface, int accent, Runnable open) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(8), dp(10), dp(8), dp(10));
        row.setBackground(new android.graphics.drawable.RippleDrawable(ColorStateList.valueOf(surface), null,
                Ui.round(Color.WHITE, dp(14))));
        TextView badge = Ui.badge(this, glyph, surface, accent);
        LinearLayout.LayoutParams badgeParams = new LinearLayout.LayoutParams(dp(38), dp(38));
        badgeParams.rightMargin = dp(12);
        row.addView(badge, badgeParams);
        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        titles.addView(text(title, 15, INK, true));
        titles.addView(text(subtitle, 12, MUTED, false));
        row.addView(titles, new LinearLayout.LayoutParams(0, -2, 1));
        row.addView(text("›", 20, MUTED, false));
        row.setOnClickListener(v -> open.run());
        return row;
    }

    private void done(String message) {
        if (isFinishing() || isDestroyed()) return;
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
        android.content.Intent result = new android.content.Intent();
        if (planningFailure != null) result.putExtra("planningFailure", planningFailure);
        setResult(RESULT_OK, result);
        finish();
    }

    // ---------------------------------------------------------------- views

    /** A 24-hour strip: awake time, the productive window and meal markers. */
    private static final class DayStripView extends View {
        private final Paint track = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint awake = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint focusPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint meal = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private int wake, sleep, focusStart, focusMinutes;
        private int[] meals = new int[0];

        DayStripView(Context context) {
            super(context);
            track.setColor(com.tempo.app.ui.Ui.MINT_SOFT);
            awake.setColor(com.tempo.app.ui.Ui.MINT);
            focusPaint.setColor(com.tempo.app.ui.Ui.GREEN);
            meal.setColor(com.tempo.app.ui.Ui.LIFE);
        }

        void update(int wake, int sleep, int focusStart, int focusMinutes, int[] meals) {
            this.wake = wake; this.sleep = sleep; this.focusStart = focusStart;
            this.focusMinutes = focusMinutes; this.meals = meals;
            invalidate();
        }

        @Override protected void onDraw(Canvas canvas) {
            float w = getWidth(), h = getHeight();
            float barTop = h * 0.2f, barBottom = h * 0.8f, r = (barBottom - barTop) / 2f;
            rect.set(0, barTop, w, barBottom);
            canvas.drawRoundRect(rect, r, r, track);
            if (sleep > wake) {
                rect.set(x(wake, w), barTop, x(sleep, w), barBottom);
                canvas.drawRoundRect(rect, r, r, awake);
            }
            rect.set(x(focusStart, w), barTop, x(Math.min(1440, focusStart + focusMinutes), w), barBottom);
            canvas.drawRoundRect(rect, r, r, focusPaint);
            float half = h * 0.1f;
            for (int m : meals) {
                float cx = x(m, w);
                rect.set(cx - half, 0, cx + half, h);
                canvas.drawRoundRect(rect, half, half, meal);
            }
        }

        private static float x(int minutes, float width) { return width * minutes / 1440f; }
    }

    private LinearLayout reminderCard;

    @Override protected void onResume() {
        super.onResume();
        if (reminderCard != null) renderReminders(); // permission may have changed in Settings
    }

    /** Reminder switch and lead time; these apply at once and do not need Save. */
    private void renderReminders() {
        reminderCard.removeAllViews();
        android.widget.Switch toggle = new android.widget.Switch(this);
        toggle.setText("Remind me before each task");
        toggle.setTextSize(15);
        toggle.setTextColor(INK);
        toggle.setMinHeight(dp(48));
        toggle.setChecked(com.tempo.app.reminders.Reminders.enabled(this));
        toggle.setThumbTintList(new ColorStateList(new int[][]{{android.R.attr.state_checked}, {}}, new int[]{GREEN, Color.LTGRAY}));
        toggle.setTrackTintList(new ColorStateList(new int[][]{{android.R.attr.state_checked}, {}}, new int[]{MINT, Ui.LINE}));
        toggle.setOnCheckedChangeListener((b, on) -> {
            com.tempo.app.reminders.Reminders.setEnabled(this, on);
            if (on && android.os.Build.VERSION.SDK_INT >= 33 && !com.tempo.app.reminders.Reminders.canNotify(this)) {
                requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, 42);
            }
            renderReminders();
        });
        reminderCard.addView(toggle);
        if (!com.tempo.app.reminders.Reminders.enabled(this)) return;
        reminderCard.addView(text("A notification shortly before a planned task; tap it to start the focus timer. How early:",
                13, MUTED, false));
        space(reminderCard, 10);
        LinearLayout chips = new LinearLayout(this);
        int current = com.tempo.app.reminders.Reminders.leadMinutes(this);
        for (int minutes : com.tempo.app.reminders.Reminders.LEAD_CHOICES) {
            boolean selected = minutes == current;
            TextView chip = text(minutes == 0 ? "At start" : minutes + " min", 13, INK, selected);
            chip.setSingleLine(true);
            chip.setGravity(Gravity.CENTER);
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(selected ? MINT : MINT_SOFT);
            bg.setCornerRadius(dp(12));
            chip.setBackground(bg);
            chip.setOnClickListener(v -> { com.tempo.app.reminders.Reminders.setLeadMinutes(this, minutes); renderReminders(); });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(40), 1);
            lp.rightMargin = dp(6);
            chips.addView(chip, lp);
        }
        reminderCard.addView(chips);
        if (!com.tempo.app.reminders.Reminders.canNotify(this)) {
            space(reminderCard, 10);
            TextView fix = Ui.link(this, "Notifications are off for Tempo · Open settings");
            fix.setOnClickListener(v -> startActivity(new Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, getPackageName())));
            reminderCard.addView(fix);
        }
    }

    @Override public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(code, permissions, results);
        if (reminderCard != null) renderReminders();
    }

    private void section(String title, int color) {
        space(body, 22);
        body.addView(Ui.sectionLabel(this, title, color));
        space(body, 8);
    }

    private LinearLayout card() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(16), dp(2), dp(16), dp(4));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(com.tempo.app.ui.Ui.CARD);
        bg.setCornerRadius(dp(22));
        card.setBackground(bg);
        card.setElevation(dp(2));
        return card;
    }

    private TextView eyebrow(String value) {
        TextView view = text(value, 11, GREEN, true);
        view.setLetterSpacing(0.14f);
        return view;
    }

    private TextView text(String value, int size, int color, boolean bold) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        if (bold) view.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        return view;
    }

    private void space(LinearLayout parent, int size) {
        parent.addView(new View(this), new LinearLayout.LayoutParams(1, dp(size)));
    }

    private int dp(int size) { return Math.round(size * getResources().getDisplayMetrics().density); }
}
