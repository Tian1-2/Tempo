package com.tempo.app;

import android.app.AlertDialog;
import android.content.Intent;
import com.tempo.app.learning.LearningRepository;
import com.tempo.app.learning.LearningStore;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;

import com.tempo.app.model.TaskFeedback;
import com.tempo.app.repository.RepositoryProvider;
import com.tempo.app.repository.TaskRepository;

import java.util.Locale;

/** Dedicated focus page. The clock keeps running while this page is closed. */
public class FocusTimerActivity extends AppCompatActivity {
    private final int INK = com.tempo.app.ui.Ui.INK;
    private final int BG = com.tempo.app.ui.Ui.BG;
    private final int MINT = com.tempo.app.ui.Ui.MINT;
    private static final String PREF = "tempo_focus_timer";
    private final Handler handler = new Handler(Looper.getMainLooper());
    private int taskId;
    private String title;
    private TextView clock;
    private TextView toggle;
    private TextView status;
    private TextView finishAction;
    private TextView targetLabel;
    private ProgressRingView progressRing;
    private int targetMinutes;
    private long previousFocusSeconds;
    private LearningRepository learning;
    private boolean preparing;
    private static final int REVIEW_SESSION = 42;
    /** The review page is open; a second tap on Finish must not open another one. */
    private boolean reviewOpen;
    private final Runnable tick = this::refresh;
    private FocusSessionState.Clock timeSource;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        RepositoryProvider.init(this);
        learning = new LearningRepository(this);
        timeSource = FocusClock.of(this);
        taskId = getIntent().getIntExtra("taskId", Integer.MIN_VALUE);
        title = getIntent().getStringExtra("title");
        targetMinutes = getIntent().getIntExtra("targetMinutes", 0);
        if (taskId == Integer.MIN_VALUE || title == null) { finish(); return; }
        getWindow().setStatusBarColor(BG);
        getWindow().getDecorView().setSystemUiVisibility(com.tempo.app.ui.Ui.isDark() ? 0 : View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);
        getWindow().setNavigationBarColor(BG);
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(0, dp(16), 0, dp(20));
        page.setBackgroundColor(BG);
        setContentView(page);
        com.tempo.app.ui.Ui.fitSystemBars(this);
        LinearLayout navigation = new LinearLayout(this);
        navigation.setGravity(Gravity.CENTER_VERTICAL);
        BackChevronView back = new BackChevronView(this, "Back");
        back.setOnClickListener(v -> finish());
        navigation.addView(back, new LinearLayout.LayoutParams(dp(48), dp(48)));
        TextView backLabel = text("Back", 14, com.tempo.app.ui.Ui.MUTED, false);
        backLabel.setGravity(Gravity.CENTER_VERTICAL);
        backLabel.setOnClickListener(v -> finish());
        backLabel.setIncludeFontPadding(false);
        LinearLayout.LayoutParams backLabelParams = new LinearLayout.LayoutParams(-2, dp(48));
        backLabelParams.leftMargin = -dp(8);
        navigation.addView(backLabel, backLabelParams);
        page.addView(navigation, new LinearLayout.LayoutParams(-1, dp(48)));

        LinearLayout center = new LinearLayout(this);
        center.setOrientation(LinearLayout.VERTICAL);
        center.setGravity(Gravity.CENTER);
        center.setPadding(dp(22), 0, dp(22), 0);
        page.addView(center, new LinearLayout.LayoutParams(-1, 0, 1));
        TextView kicker = text("FOCUS", 11, com.tempo.app.ui.Ui.GREEN, true);
        kicker.setGravity(Gravity.CENTER);
        kicker.setLetterSpacing(0.14f);
        center.addView(kicker);
        space(center, 12);
        TextView taskTitle = text(title, 27, INK, true);
        taskTitle.setGravity(Gravity.CENTER);
        taskTitle.setMaxLines(2);
        center.addView(taskTitle);
        space(center, 32);

        FrameLayout dial = new FrameLayout(this);
        GradientDrawable dialBackground = new GradientDrawable();
        dialBackground.setShape(GradientDrawable.OVAL);
        dialBackground.setColor(com.tempo.app.ui.Ui.CARD);
        dialBackground.setStroke(dp(1), com.tempo.app.ui.Ui.LINE);
        dial.setBackground(dialBackground);
        progressRing = new ProgressRingView();
        dial.addView(progressRing, new FrameLayout.LayoutParams(-1, -1));
        LinearLayout digits = new LinearLayout(this);
        digits.setOrientation(LinearLayout.VERTICAL);
        digits.setGravity(Gravity.CENTER);
        status = text("Ready", 13, com.tempo.app.ui.Ui.GREEN, true);
        status.setGravity(Gravity.CENTER);
        digits.addView(status);
        space(digits, 12);
        clock = text("00:00:00", 39, INK, false);
        clock.setTypeface(Typeface.create("sans-serif-light", Typeface.NORMAL));
        clock.setGravity(Gravity.CENTER);
        digits.addView(clock);
        space(digits, 12);
        TextView elapsedLabel = text("Focused", 12, com.tempo.app.ui.Ui.MUTED, false);
        elapsedLabel.setGravity(Gravity.CENTER);
        digits.addView(elapsedLabel);
        space(digits, 8);
        targetLabel = text("Loading target…", 12, com.tempo.app.ui.Ui.MUTED, false);
        targetLabel.setGravity(Gravity.CENTER);
        digits.addView(targetLabel);
        dial.addView(digits, new FrameLayout.LayoutParams(-1, -1));
        center.addView(dial, new LinearLayout.LayoutParams(dp(264), dp(264)));

        LinearLayout footer = new LinearLayout(this);
        footer.setOrientation(LinearLayout.VERTICAL);
        footer.setPadding(dp(22), 0, dp(22), 0);
        TextView note = text("The timer keeps running if you leave this page", 12, com.tempo.app.ui.Ui.MUTED, false);
        note.setGravity(Gravity.CENTER);
        footer.addView(note);
        space(footer, 18);
        toggle = action("Start focus", com.tempo.app.ui.Ui.ACTION, false);
        toggle.setTextColor(Color.WHITE); // app-wide primary action: dark button, white text
        toggle.setOnClickListener(v -> {
            if (FocusSessionState.isFromEarlierDay(prefs(), System.currentTimeMillis())) {
                reviewPreviousDaySession();
                return;
            }
            if (isRunning()) pause(); else start();
            refresh();
        });
        footer.addView(toggle, new LinearLayout.LayoutParams(-1, dp(56)));
        space(footer, 10);
        finishAction = action("Finish and review", com.tempo.app.ui.Ui.CARD, true); // CARD follows light/dark; INK text stays readable
        finishAction.setOnClickListener(v -> {
            if (elapsed() > 0) finishSession();
            else if (hasOwnSession()) offerDiscard();
        });
        footer.addView(finishAction, new LinearLayout.LayoutParams(-1, dp(54)));
        page.addView(footer);
        if (taskId > 0) RepositoryProvider.getTaskRepository().getTaskById(taskId, new TaskRepository.Callback<com.tempo.app.model.Task>() {
            @Override public void onSuccess(com.tempo.app.model.Task task) {
                if (task != null) {
                    targetMinutes = task.getPredictedDuration() > 0 ? task.getPredictedDuration() : task.getEstimatedDuration();
                    refresh();
                }
            }
            @Override public void onError(Exception error) { }
        });
        if (taskId > 0) RepositoryProvider.getTaskRepository().getFeedbackByTaskId(taskId,
                new TaskRepository.Callback<java.util.List<TaskFeedback>>() {
                    @Override public void onSuccess(java.util.List<TaskFeedback> feedback) {
                        long totalMinutes = 0;
                        for (TaskFeedback row : feedback) totalMinutes += Math.max(0, row.getActualDuration());
                        previousFocusSeconds = totalMinutes * 60;
                        refresh();
                    }
                    @Override public void onError(Exception error) { }
                });
        refresh();
        handler.post(this::reviewPreviousDaySession);
    }

    @Override protected void onStart() { super.onStart(); if (clock != null) refresh(); }
    @Override protected void onStop() { handler.removeCallbacks(tick); super.onStop(); }
    @Override protected void onDestroy() { handler.removeCallbacksAndMessages(null); if (learning != null) learning.close(); super.onDestroy(); }
    private boolean gone() { return isFinishing() || isDestroyed(); }
    private SharedPreferences prefs() { return getSharedPreferences(PREF, MODE_PRIVATE); }
    /** A session (running or paused, possibly with no time) belongs to this page's task. */
    private boolean hasOwnSession() { return FocusSessionState.owner(prefs()) == taskId; }
    private boolean isRunning() { return hasOwnSession() && FocusSessionState.isRunning(prefs()); }
    private long elapsed() { return FocusSessionState.elapsed(prefs(), taskId, timeSource); }
    /**
     * The session this page last showed (P1-R02). Actions use this token rather than re-reading it,
     * so if another page replaced the session in the meantime, the action is refused instead of being
     * applied to a session the user has not seen; the next refresh shows the new one.
     */
    private String shownToken;
    private String ownToken() { return shownToken; }
    private void offerDiscard() {
        String token = ownToken();
        new AlertDialog.Builder(this).setTitle("Discard this session?")
                .setMessage("No focus time was recorded for this session. Discarding it lets you record time manually and plan again.")
                .setNegativeButton("Keep", null)
                .setPositiveButton("Discard", (d, w) -> {
                    // Only the session shown when the dialog opened; a newer one is left alone.
                    if (FocusSessionState.clear(prefs(), taskId, token)) com.tempo.app.scheduler.AutoScheduler.replan(this, null);
                    refresh();
                }).show();
    }
    private void start() {
        if (preparing) return;
        int active = FocusSessionState.owner(prefs());
        if (active != Integer.MIN_VALUE && active != taskId) {
            new AlertDialog.Builder(this).setMessage("Finish the timer that is running for another task first.")
                    .setPositiveButton("OK", null).show(); return;
        }
        if (taskId <= 0) { // sample task: nothing is learned or saved
            FocusSessionState.Claim claim = FocusSessionState.begin(prefs(), taskId, timeSource);
            if (claim == FocusSessionState.Claim.NOT_SAVED) showMessage("The timer could not be saved. Please try again.");
            else if (!claim.owned()) showOtherTaskRunning();
            refresh();
            return;
        }
        preparing = true; refresh();
        final SharedPreferences store = prefs();
        final FocusSessionState.Clock clocks = timeSource;
        final LearningRepository repository = learning;
        // The ownership check and the session write happen together, on the learning thread, inside
        // the transaction that freezes the learning snapshot (P1-03, P1-07). The page's open state is
        // checked inside the claim itself, and a claim whose transaction fails is undone (P1-R02).
        learning.begin(taskId, new LearningStore.OwnershipClaim() {
            private FocusSessionState.Claim claim;
            private String token;
            @Override public Boolean claim() {
                claim = FocusSessionState.begin(store, taskId, clocks, repository::isOpen);
                if (claim == FocusSessionState.Claim.CANCELLED) throw new IllegalStateException("The timer page was closed before the timer started.");
                if (claim == FocusSessionState.Claim.NOT_SAVED) throw new IllegalStateException("The timer could not be saved. Please try again.");
                if (!claim.owned()) return null;
                token = FocusSessionState.token(store);
                return claim == FocusSessionState.Claim.STARTED;
            }
            @Override public void undo() { FocusSessionState.undoClaim(store, taskId, token, claim, clocks); }
        }, new TaskRepository.Callback<LearningStore.Begun>() {
            @Override public void onSuccess(LearningStore.Begun result) {
                preparing = false;
                targetMinutes = result.prepared.prediction; previousFocusSeconds = result.prepared.previousMinutes * 60;
                refresh();
            }
            @Override public void onError(Exception e) {
                preparing = false; refresh();
                if (!gone()) new AlertDialog.Builder(FocusTimerActivity.this).setMessage(e.getMessage()).setPositiveButton("OK", null).show();
            }
        });
    }
    private void showMessage(String message) {
        if (!gone()) new AlertDialog.Builder(this).setMessage(message).setPositiveButton("OK", null).show();
    }
    private void showOtherTaskRunning() {
        new AlertDialog.Builder(this).setMessage("Finish the timer that is running for another task first.")
                .setPositiveButton("OK", null).show();
    }
    private void pause() {
        if (!FocusSessionState.pause(prefs(), taskId, ownToken(), timeSource) && hasOwnSession())
            showMessage("The timer changed on another screen or could not be saved. Check it and try again.");
    }
    private void reviewPreviousDaySession() {
        SharedPreferences state = prefs();
        if (!FocusSessionState.isFromEarlierDay(state, System.currentTimeMillis()) || isFinishing()) return;
        int previousTask = FocusSessionState.owner(state);
        String previousToken = FocusSessionState.token(state);
        FocusSessionState.pause(state, previousTask, previousToken, timeSource);
        if (previousTask != taskId) {
            new AlertDialog.Builder(this).setTitle("Previous focus session")
                    .setMessage("A session from an earlier day is still open. Review or discard it before starting another timer. You can still add and plan tasks.")
                    .setPositiveButton("Open previous timer", (dialog, which) ->
                            RepositoryProvider.getTaskRepository().getTaskById(previousTask,
                                    new TaskRepository.Callback<com.tempo.app.model.Task>() {
                                        @Override public void onSuccess(com.tempo.app.model.Task task) {
                                            if (gone()) return;
                                            if (task == null) { discardOrphan(previousTask, previousToken); return; }
                                            Intent intent = new Intent(FocusTimerActivity.this, FocusTimerActivity.class);
                                            intent.putExtra("taskId", task.getTaskId());
                                            intent.putExtra("title", task.getTitle());
                                            startActivity(intent);
                                            finish();
                                        }
                                        @Override public void onError(Exception error) { }
                                    }))
                    .setNeutralButton("Discard session", (dialog, which) -> {
                        if (FocusSessionState.clear(prefs(), previousTask, previousToken))
                            com.tempo.app.scheduler.AutoScheduler.replan(this, null);
                        refresh();
                    })
                    .setNegativeButton("Later", (dialog, which) -> finish()).show();
            return;
        }
        new AlertDialog.Builder(this).setTitle("Previous focus session")
                .setMessage("This timer was started on an earlier day. Review its recorded time before saving, or discard the session. It will not resume automatically.")
                .setPositiveButton("Finish and review", (dialog, which) -> finishSession())
                .setNeutralButton("Discard session", (dialog, which) -> {
                    if (FocusSessionState.clear(prefs(), taskId, previousToken))
                        com.tempo.app.scheduler.AutoScheduler.replan(this, null);
                    finish();
                })
                .setNegativeButton("Later", (dialog, which) -> finish()).show();
    }
    /** The previous session's task was deleted or was a sample: nothing to open, so drop it. */
    private void discardOrphan(int orphanTask, String orphanToken) {
        new AlertDialog.Builder(this).setTitle("Previous session can't be opened")
                .setMessage("The task of the earlier focus session no longer exists. Discard that session to continue.")
                .setPositiveButton("Discard session", (d, w) -> {
                    // Only the session that was found orphaned (task and token), never a newer one.
                    if (FocusSessionState.clear(prefs(), orphanTask, orphanToken)) com.tempo.app.scheduler.AutoScheduler.replan(this, null);
                    refresh();
                })
                .setNegativeButton("Later", (d, w) -> finish()).show();
    }
    private void refresh() {
        if (gone()) return;
        // A restart or a clock change pauses the session for review (P1-04); known time is kept.
        FocusSessionState.Recovery recovery = FocusSessionState.normalize(prefs(), timeSource);
        if (recovery != FocusSessionState.Recovery.NONE && hasOwnSession()) {
            android.widget.Toast.makeText(this, elapsed() > 0
                    ? "Timer paused after a " + (recovery == FocusSessionState.Recovery.RESTARTED ? "restart" : "clock change")
                            + ". Review the recorded minutes before saving."
                    : "Timer stopped after a restart. Resume, or use Finish to discard the empty session.",
                    android.widget.Toast.LENGTH_LONG).show();
        }
        shownToken = hasOwnSession() ? FocusSessionState.ensureToken(prefs(), taskId) : null;
        long seconds = elapsed() / 1000;
        clock.setText(String.format(Locale.US, "%02d:%02d:%02d", seconds / 3600, (seconds / 60) % 60, seconds % 60));
        boolean running = isRunning();
        status.setText(running ? "Focusing" : seconds > 0 ? "Paused" : "Ready");
        if (targetMinutes > 0) {
            long targetSeconds = targetMinutes * 60L;
            long totalSeconds = previousFocusSeconds + seconds;
            progressRing.setProgress(Math.min(1f, totalSeconds / (float) targetSeconds));
            targetLabel.setText(totalSeconds > targetSeconds
                    ? ((totalSeconds - targetSeconds + 59) / 60) + " min over the expected time"
                    : (totalSeconds / 60) + " of " + targetMinutes + " min expected");
        } else {
            progressRing.setProgress(0f);
            targetLabel.setText("No expected time");
        }
        toggle.setEnabled(!preparing);
        finishAction.setEnabled(!preparing);
        toggle.setText(running ? "Pause" : seconds > 0 ? "Resume" : "Start focus");
        finishAction.setAlpha(seconds > 0 || (hasOwnSession() && !running) ? 1f : 0.48f);
        handler.removeCallbacks(tick);
        handler.postDelayed(tick, 1000);
    }
    private void finishSession() {
        if (preparing || reviewOpen || !hasOwnSession()) return;
        String token = ownToken();
        // The session must still be the one shown; otherwise show the current one first.
        if (token == null || !FocusSessionState.pause(prefs(), taskId, token, timeSource)) { refresh(); return; }
        refresh();
        if (taskId <= 0) {
            new AlertDialog.Builder(this).setMessage("This is a sample task, so nothing will be saved. Use a real task to record time.")
                    .setPositiveButton("End", (d, w) -> { FocusSessionState.clear(prefs(), taskId, token); finish(); })
                    .setNegativeButton("Back", null).show();
            return;
        }
        int minutes = (int) Math.min(Integer.MAX_VALUE, Math.max(1, (elapsed() + 59_999) / 60_000));
        Intent intent = new Intent(this, TaskFeedbackActivity.class);
        intent.putExtra("taskId", taskId); intent.putExtra("title", title);
        intent.putExtra("sessionToken", token); intent.putExtra("minutes", minutes);
        intent.putExtra("previousMinutes", previousFocusSeconds / 60);
        intent.putExtra("segments",prefs().getString("segments",""));
        intent.putExtra("timingTrusted",prefs().getBoolean("timingTrusted",false));
        reviewOpen = true;
        startActivityForResult(intent, REVIEW_SESSION);
    }
    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REVIEW_SESSION) reviewOpen = false;
        if (requestCode == REVIEW_SESSION && resultCode == RESULT_OK) finish();
        else refresh();
    }
    private TextView text(String value, int size, int color, boolean bold) {
        TextView v = new TextView(this); v.setText(value); v.setTextSize(size); v.setTextColor(color);
        if (bold) v.setTypeface(Typeface.DEFAULT, Typeface.BOLD); return v;
    }
    private TextView action(String value, int color, boolean outlined) {
        TextView view = text(value, 16, INK, true);
        view.setGravity(Gravity.CENTER);
        view.setBackground(rounded(color, 17, outlined));
        return view;
    }
    private GradientDrawable rounded(int color, int radius, boolean outlined) {
        GradientDrawable background = new GradientDrawable();
        background.setColor(color); background.setCornerRadius(dp(radius));
        if (outlined) background.setStroke(dp(1), com.tempo.app.ui.Ui.LINE);
        return background;
    }
    private final class ProgressRingView extends View {
        private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF bounds = new RectF();
        private float progress;
        ProgressRingView() { super(FocusTimerActivity.this); }
        void setProgress(float value) { progress = value; invalidate(); }
        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            if (progress <= 0f) return;
            float inset = dp(7);
            bounds.set(inset, inset, getWidth() - inset, getHeight() - inset);
            ringPaint.setColor(com.tempo.app.ui.Ui.GREEN);
            ringPaint.setStyle(Paint.Style.STROKE);
            ringPaint.setStrokeWidth(dp(5));
            ringPaint.setStrokeCap(Paint.Cap.ROUND);
            canvas.drawArc(bounds, -90, progress * 360f, false, ringPaint);
        }
    }
    private void space(LinearLayout page, int dp) { page.addView(new View(this), new LinearLayout.LayoutParams(1, dp(dp))); }
    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }
}
