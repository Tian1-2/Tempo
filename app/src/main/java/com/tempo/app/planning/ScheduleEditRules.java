package com.tempo.app.planning;

import com.tempo.app.model.ScheduleItem;
import java.util.List;

/** Page-side validation; cancelled history must not reserve time or manual capacity. */
public final class ScheduleEditRules {
    private ScheduleEditRules() { }

    private static boolean isOtherActive(ScheduleItem other, ScheduleItem edited) {
        return !"CANCELLED".equals(other.getStatus()) && !ScheduleItem.PAST_PLAN.equals(other.getStatus())
                && other != edited
                && !(edited.getScheduleId() > 0 && other.getScheduleId() == edited.getScheduleId());
    }

    public static boolean overlaps(List<ScheduleItem> day, ScheduleItem edited, long start, long end) {
        for (ScheduleItem other : day) {
            if (isOtherActive(other, edited) && start < other.getEndTime() && other.getStartTime() < end) return true;
        }
        return false;
    }

    /**
     * Soft limits a manual slot may break on purpose, but only with a warning (P2-R07): covering a
     * meal (the plan normally keeps meals free) and putting more locked task time on a day than the
     * daily task limit. Hard limits (weekly commitments, deadline, waking day) are refused elsewhere.
     * Returns a sentence to confirm, or null when nothing soft is broken.
     */
    public static String softWarning(com.tempo.app.model.UserProfile routine, List<ScheduleItem> day, ScheduleItem edited,
                                     long start, long end, long dayStart) {
        if (routine == null) return null;
        StringBuilder warning = new StringBuilder();
        String[][] meals = {{"breakfast", routine.getBreakfastTime()}, {"lunch", routine.getLunchTime()}, {"dinner", routine.getDinnerTime()}};
        for (String[] meal : meals) {
            if (meal[1] == null || !meal[1].matches("(?:[01]\\d|2[0-3]):[0-5]\\d")) continue;
            long mealStart = dayStart + (Integer.parseInt(meal[1].substring(0, 2)) * 60L + Integer.parseInt(meal[1].substring(3, 5))) * 60_000L;
            long mealEnd = mealStart + com.tempo.app.scheduler.DefaultScheduleConstraints.MEAL_MINUTES * 60_000L;
            if (start < mealEnd && mealStart < end) {
                warning.append("This time covers ").append(meal[0]).append(" (").append(meal[1]).append("). ");
            }
        }
        long locked = (end - start) / 60_000L;
        for (ScheduleItem other : day) {
            if (isOtherActive(other, edited) && "PLANNED".equals(other.getStatus()) && other.isManuallyEdited())
                locked += (other.getEndTime() - other.getStartTime()) / 60_000L;
        }
        if (routine.getDailyCapacity() > 0 && locked > routine.getDailyCapacity()) {
            warning.append("Your adjusted slots on this day add up to ").append(locked).append(" min, more than your daily task time of ")
                    .append(routine.getDailyCapacity()).append(" min. ");
        }
        return warning.length() == 0 ? null : warning.append("Keep this time anyway?").toString();
    }

    public static int futureMinutes(long start, long end, long now) {
        long boundary = Math.floorDiv(now + 59_999L, 60_000L) * 60_000L;
        return (int) Math.max(0L, (end - Math.max(start, boundary)) / 60_000L);
    }

    /** Count the proposed slot and all other future manual reservations for this task on every date. */
    public static int lockedMinutes(List<ScheduleItem> taskSlots, ScheduleItem edited, long start, long end, long now) {
        int total = futureMinutes(start, end, now);
        for (ScheduleItem other : taskSlots) {
            if (isOtherActive(other, edited) && "PLANNED".equals(other.getStatus())
                    && other.getTaskId() == edited.getTaskId() && other.isManuallyEdited())
                total += futureMinutes(other.getStartTime(), other.getEndTime(), now);
        }
        return total;
    }

    public static int lockedMinutes(List<ScheduleItem> day, ScheduleItem edited, long start, long end) {
        return lockedMinutes(day, edited, start, end, Long.MIN_VALUE);
    }
}
