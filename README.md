# Tempo — an adaptive study and task planner for Android

Tempo is a time-management app for students. You describe your daily routine and add tasks with an
estimate, difficulty, importance and an optional deadline. Tempo plans the next seven days around your
meals, classes and meetings, times your focus sessions, and adjusts later duration estimates using
completed tasks' recorded time.

COMP7506 group project. Native Android, Java, no network access and no account: all data stays in an
on-device SQLite database.

## Features

| Area | What it does |
|---|---|
| **Home** | Greeting, today's progress, the next task and today's timeline. Between 07:00 and 09:00 the first visit of the day opens on yesterday's review (score from completion, recorded time and estimate accuracy). |
| **Profile** | Wake-up and bed time, meals, best focus time, focus/break length and daily task hours (0.5–12 h), plus weekly classes, categories, reminders, CSV export and links to History, Tasks and the Guide. A Save bar appears above the bottom bar only when something changed; leaving with unsaved changes asks first. |
| **Fixed schedule** | Weekly classes and meetings (e.g. Tuesday 14:00–16:00), named and edited in Profile. Tasks are never planned on top of them; the schedule shows them as Fixed blocks and can jump to them. |
| **Automatic planning** | Re-plans the next 7 days whenever a task, the profile or the fixed schedule changes, or a focus session ends. Keeps breaks between tasks, prefers one continuous block per task, respects deadlines and the daily limit, and normally targets pieces of at least 10 minutes, although shorter allocations may occur when the remaining daily capacity is limited (a 34-minute task with 25-minute focus becomes 17 + 17, not 25 + 9). If time you placed by hand exceeds what a task still needs, that task's slots stay where you put them and the rest of the week still plans; the Schedule page marks the task and offers to shorten the slots. On a new day the week rolls forward on its own, even if nothing changed. |
| **Stable plan** | Opening the schedule does not move suggestions you have already seen. A slot is moved only when it is more than 15 minutes past its start and still not done. |
| **Schedule** | Week strip and a 24-hour timeline. Tap a block to start a focus timer, move a slot with time wheels, or archive a task (its past plan and history are kept; it can be restored). Past days show the plan as it was. |
| **Categories** | Study, Work and Life to start with; add your own (e.g. Club), pick a colour, rename it (tasks and history follow). The colour marks the task on Home, the schedule and History. |
| **Reminders** | A notification shortly before each planned task (at start, or 5/10/15 min before); tapping it opens the focus timer. Works after a reboot. |
| **Focus timer** | Start, pause and resume; the session review records minutes, difficulty and whether the task is done. |
| **Getting started** | On first launch Home shows three steps: set your routine, add weekly classes (optional), add a first task. Home also has shortcuts to Tasks, History and the Guide. |
| **Navigation** | Four top-level pages share one bottom bar: Home · Schedule · + · Insights · Profile. Home stays underneath; the other tabs replace each other, so Back returns to Home. Secondary pages (Tasks, History, Add task, Categories, Guide, Focus timer) have Back and no bar. |
| **Tasks** | Every task in one page with To do / Done / Archived filters, category colour, estimate, deadline and status (Planned, Not planned, Overdue). Edit, archive, restore or delete from an action sheet. Opened from Home, Schedule (*Manage tasks*) or Profile. |
| **Guide and tips** | *How Tempo works* explains every feature with numbered steps and a button to each page. Home offers a one-minute tour to new users, and Schedule, Insights, Profile and Tasks show a one-time tip card. |
| **Dark mode** | Follows the phone's light/dark setting on every page, including the Home web page. |
| **Export** | Profile → *Export CSV* saves every activity record as a spreadsheet file (no storage permission needed). |
| **Insights** | Three tabs: Overview (7-day recorded time, completion, categories), Estimates (your estimate vs Tempo's prediction, MAE) and Patterns (days, difficulty, time of day, deadlines). Plus an editable activity history. |

## Requirements

- Android Studio (recent stable) or the command line with **JDK 17 or newer**
- Android SDK Platform **37** (`compileSdk 37`, `targetSdk 37`); runs on Android 7.0+ (`minSdk 24`)
- The included Gradle wrapper downloads Gradle 9.5.0 on first use; internet access is needed for the
  initial Gradle and Android dependency download

## Build and run

**Android Studio:** *File → Open* this folder (the one containing `settings.gradle.kts`), wait for Gradle
sync, pick an Android 7.0+ emulator or USB device and press **Run 'app'**. The launch screen is Home.

**Command line (macOS/Linux):**

```bash
./gradlew :app:assembleDebug          # APK at app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell am start -n com.tempo.app/.HomeActivity
```

**Command line (Windows PowerShell):**

```powershell
.\gradlew.bat :app:assembleDebug
adb devices
adb install -r .\app\build\outputs\apk\debug\app-debug.apk
adb shell am start -n com.tempo.app/.HomeActivity
```

`adb devices` must show an attached device. If `adb` is not on your `PATH`, run the copy in your
Android SDK's `platform-tools` directory. The debug APK is generated under
`app/build/outputs/apk/debug/`; it is not committed to the repository.

If Gradle cannot find the SDK, create `local.properties` with `sdk.dir=/path/to/Android/sdk`.

### First launch

1. Open **Profile** from Home, fill in your routine (or tap *Use recommended routine*) and **Save**.
2. Optionally add your weekly classes under **Fixed weekly commitments** in Profile, then **Save**.
3. Add a task with **+**. Tempo saves it and suggests a time right away.

**Demo data (debug builds only):** on the Profile page, long-press the **Profile** title and choose:

- **General sample week** — a week of sample tasks, focus history, a weekly lecture and a custom "Club" category.
- **Internship + evening classes** — the recording scenario in [DEMO-GUIDE.md](DEMO-GUIDE.md) (needs Monday 07:00–08:25; suggested emulator time 2026-11-23 08:00).

Both only work on an app with no tasks. For a separate demo emulator, clear Tempo's app storage to
start again; this removes its local tasks, profile and history.

**Permissions:** notifications (asked once on first launch, Android 13+) and exact alarms, so reminders
arrive on time. Tempo has no internet permission.

## Tests

```bash
./gradlew :app:testDebugUnitTest      # JUnit: scheduler, constraints, daily review, morning review, categories
python3 checks/run_checks.py          # DAO and SQLite checks with a small Android shim (needs JDK + Python 3)
```

`checks/run_checks.py` runs the production database code against real SQLite without an emulator;
see [checks/README.md](checks/README.md).

## Project structure

```
app/src/main/java/com/tempo/app/
  HomeActivity, SchedulePreviewActivity, AddTaskActivity,
  ProfileSettingsActivity, CategoriesActivity,
  FocusTimerActivity, TaskFeedbackActivity,
  InsightsActivity, SessionHistoryActivity,
  ManageTasksActivity, GuideActivity           screens
  scheduler/    ScheduleGenerator (pure Java planner), ScheduleService (7-day window),
                AutoScheduler (background entry point), DefaultScheduleConstraints,
                FixedBlocks (weekly commitments stored in the profile)
  learning/     duration learning, remaining work, feedback storage
  insights/     statistics and charts
  database/     SQLiteOpenHelper (version 11) and DAOs (tasks, feedback, profile, schedule, categories)
  repository/   async repositories used by the screens
  model/        Task, ScheduleItem, UserProfile, TaskFeedback, Category
  reminders/    alarm scheduling, notification and reboot receivers
  export/       CSV export of activity records
  ui/           shared light/dark palette, bottom bar, tip cards, category colour cache and dialogs
app/src/main/assets/home/   home page (HTML rendered in a WebView)
checks/                     JVM + SQLite verification scripts
```

## More documentation

- [OPTIMIZATION-CHANGELOG.md](OPTIMIZATION-CHANGELOG.md) — scheduling and editing changes (Chinese)
- [README-D-Insights.md](README-D-Insights.md) — learning, feedback and insights module (Chinese)
- [README-C-integration.md](README-C-integration.md) — scheduling algorithm integration notes (Chinese)
- [DEMO-GUIDE.md](DEMO-GUIDE.md) — recording script for the internship scenario, plus an A-module section (Chinese)
- [CHANGELOG-INTEGRATED.md](CHANGELOG-INTEGRATED.md), [R4-CHANGE-SUMMARY.md](R4-CHANGE-SUMMARY.md) — integration history (Chinese)
- [页面功能设计与交接.md](页面功能设计与交接.md) — every page and its hand-over notes (Chinese)
- [docs/REPORT-DRAFT.md](docs/REPORT-DRAFT.md) — draft of the written report (competitors, design, features)
