package com.tempo.app;

import android.content.Context;
import android.os.SystemClock;
import android.provider.Settings;

/** Android's clocks for {@link FocusSessionState}. */
public final class FocusClock implements FocusSessionState.Clock {
    private final Context context;

    private FocusClock(Context context) { this.context = context.getApplicationContext(); }

    public static FocusClock of(Context context) { return new FocusClock(context); }

    @Override public long monotonic() { return SystemClock.elapsedRealtime(); }

    @Override public long wall() { return System.currentTimeMillis(); }

    /** Android's boot counter; -1 where a device does not provide it. */
    @Override public int bootCount() {
        try { return Settings.Global.getInt(context.getContentResolver(), Settings.Global.BOOT_COUNT); }
        catch (Settings.SettingNotFoundException | RuntimeException unknown) { return -1; }
    }
}
