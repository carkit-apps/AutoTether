package dev.autotether.car;

import android.content.Context;
import android.net.ConnectivityManager;
import android.os.Handler;
import android.provider.Settings;

import java.lang.reflect.Method;

/**
 * Turns the head unit's Wi-Fi hotspot (Android's own tethering hotspot, with the name and password set in the head
 * unit's settings) on. Android 9 to 11 offer no public call for it. This uses the hidden
 * ConnectivityManager.startTethering(TETHERING_WIFI, ...) that Android's own Settings app uses; Android allows it to an
 * app that holds TETHER_PRIVILEGED (system apps only) or "Modify system settings" (WRITE_SETTINGS: the user allows it
 * in Android's settings, or `adb shell appops set <package> WRITE_SETTINGS allow`). The hidden call works on builds
 * that leave it open to apps that target API 28 (Android's hidden API rules); where it is closed or refused, the
 * result says so and the user turns the hotspot on by hand.
 */
public final class Tether {
    private Tether() { }

    /** ConnectivityManager.TETHERING_WIFI (hidden). */
    static final int TETHERING_WIFI = 0;

    public interface Result { void done(boolean ok, String what); }

    /** "Modify system settings" allowed (WRITE_SETTINGS). */
    public static boolean allowed(Context c) {
        try { return Settings.System.canWrite(c); } catch (RuntimeException e) { return false; }
    }

    /** Asks Android to turn the hotspot on; the answer comes on handler's thread (or at once, when it cannot ask). */
    public static void start(Context context, Handler handler, final Result result) {
        if (!allowed(context)) { result.done(false, "\"Modify system settings\" is not allowed for this app"); return; }
        final boolean[] answered = {false};
        try {
            ConnectivityManager cm = context.getSystemService(ConnectivityManager.class);
            Class<?> cb = Class.forName("android.net.ConnectivityManager$OnStartTetheringCallback");
            Method m = ConnectivityManager.class.getMethod("startTethering", int.class, boolean.class, cb, Handler.class);
            Object callback = new Callback() {
                @Override public void onTetheringStarted() { if (!answered[0]) { answered[0] = true; result.done(true, "Android turned the hotspot on"); } }
                @Override public void onTetheringFailed() { if (!answered[0]) { answered[0] = true; result.done(false, "Android refused to turn the hotspot on"); } }
            };
            m.invoke(cm, TETHERING_WIFI, false, callback, handler);
            handler.postDelayed(() -> { if (!answered[0]) { answered[0] = true; result.done(false, "no answer from Android within 20 s"); } }, 20_000);
        } catch (java.lang.reflect.InvocationTargetException e) {
            Throwable t = e.getCause() == null ? e : e.getCause();
            result.done(false, "Android refused: " + t.getClass().getSimpleName() + (t.getMessage() == null ? "" : " (" + t.getMessage() + ")"));
        } catch (Throwable t) {          // NoSuchMethodException, NoSuchMethodError, ClassNotFoundException: closed on this build
            result.done(false, "not possible on this car: " + t.getClass().getSimpleName() + (t.getMessage() == null ? "" : " (" + t.getMessage() + ")"));
        }
    }

    /** Turns the hotspot this app turned on off again; what came of it, for the log. */
    public static String stop(Context context) {
        try {
            ConnectivityManager.class.getMethod("stopTethering", int.class).invoke(context.getSystemService(ConnectivityManager.class), TETHERING_WIFI);
            return "turned off again";
        } catch (Throwable t) {
            return "could not be turned off again (" + t.getClass().getSimpleName() + ")";
        }
    }

    /** The hidden callback class, subclassed (compile-time stand-in in ..\stubs). */
    private abstract static class Callback extends android.net.ConnectivityManager$OnStartTetheringCallback { }
}
