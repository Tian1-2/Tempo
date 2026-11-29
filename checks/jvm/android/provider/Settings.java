package android.provider;
import android.content.ContentResolver;
/** Test-only: the boot counter is unknown, as on devices without it. */
public final class Settings {
    public static class SettingNotFoundException extends Exception {
        public SettingNotFoundException(String name) { super(name); }
    }
    public static final class Global {
        public static final String BOOT_COUNT = "boot_count";
        public static int getInt(ContentResolver resolver, String name) throws SettingNotFoundException {
            throw new SettingNotFoundException(name);
        }
    }
}
