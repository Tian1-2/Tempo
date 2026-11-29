package android.os;
/** Test-only: time since this JVM started, like time since boot. */
public final class SystemClock {
    private static final long BOOT = System.nanoTime();
    public static long elapsedRealtime() { return (System.nanoTime() - BOOT) / 1_000_000L + 1; }
}
