# Local verification

Run python checks/run_checks.py at the project root with Python 3 and a JDK.

The runner compiles production Java models, learning/analytics, DAOs, repositories, scheduling services, Home review and the explicit demo fixture. A test-only Android database shim executes real SQLite through Python. Its files stay outside Android app source sets.

Expected result: **24 programs, 802 assertions**, every line `PASS`.

| Program | Area | Assertions |
|---|---|---:|
| InsightsStatsCheck | Insights | 24 |
| GenerationEntryCheck | Generation entry and preflight | 25 |
| DurationLearningCheck | Duration learning and remaining work | 25 |
| TimelineScaleCheck | Timeline geometry | 15 |
| SessionTimingCheck | Timing, time of day and task types | 29 |
| WorkflowCheck | Persistence workflows | 54 |
| EvaluationEligibilityCheck | Evaluation eligibility | 55 |
| ScheduleEditRulesCheck | Manual scheduling rules | 13 |
| IntegratedReleaseCheck | Integrated seven-day release workflows | 64 |
| DailyReviewHistoryCheck | Home frozen historical evaluation | 21 |
| InternDemoCheck | Internship demonstration fixture | 27 |
| FixedScheduleCheck | V6 migration and stable re-plan | 17 |
| CategoryCheck | Categories | 13 |
| ScheduleRobustnessCheck | Scheduling robustness (C3–C7) | 66 |
| CrossDayPlanningCheck | Cross-day remaining work (P1-01) | 60 |
| PastPlanHistoryCheck | Past-plan history (P1-02) | 34 |
| ScheduleStateCheck | Stale-plan state (P1-08) | 43 |
| ReminderAlarmCheck | Stale alarms (P1-05) | 32 |
| FocusSessionCheck | Focus-session ownership and restart (P1-03, P1-04) | 52 |
| LearningSnapshotCheck | Learning snapshot timing (P1-07) | 20 |
| TaskSubmissionCheck | Add-task idempotency (P1-06) | 21 |
| LockConflictCheck | Locked-time conflicts (Bug 01) | 39 |
| DailyRefreshCheck | Daily rolling refresh (Bug 02) | 32 |
| SQLite contracts (Python) | Migration, aggregation, receipt, replan and preview | 21 |

DailyReviewHistoryCheck reproduces the false 60→120 minute “spot on” result and covers shared D eligibility, missing/backfilled time, manual logs, positive corrections, future completions, archive and deletion.

InternDemoCheck uses production persistence, an explicit 2026-11-23 local clock and the production scheduling algorithm. It validates commitments, focus limits, locked preferences, repeated planning, the on-screen new task, sample counts and recording-result numbers. It prints the reference timeline. Separate integrated release checks exercise the real seven-day service with the host clock.

These checks do not emulate Activities, input methods, Android lifecycle/thread behavior, screen layout or APK building. Run Android Gradle tasks and the device checklist in DEMO-GUIDE.md before recording.
