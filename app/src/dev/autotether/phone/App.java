package dev.autotether.phone;

import android.app.Application;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.util.Log;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;

/**
 * Process-wide state. The process exists only while one of these holds: the screen is open, the car
 * is connected (Android binds CarPresenceService), or the proxy runs (or the user has switched the hotspot tile
 * switch, an accessibility service, on: Android then keeps the process). When none holds any more, the
 * process ends itself instead of lingering as a cached process.
 */
public final class App extends Application {
    static final String TAG = "AutoTether";
    static App app;

    Prefs prefs;
    Auth auth;
    CarWatch watch;
    PhoneHotspot hotspot;
    PairListener pairs;
    CarCall call;
    final Handler main = new Handler(Looper.getMainLooper());
    private final ArrayDeque<String> ring = new ArrayDeque<>();

    int uiVisible;
    boolean carPresent;
    /** The cars (association ids) whose Bluetooth is connected, the latest last. */
    final java.util.LinkedHashSet<Integer> here = new java.util.LinkedHashSet<>();
    /** True while Android holds CarPresenceService bound. Ending the process then would count as a
     *  crash: Android would start it again and keep it, car or no car (seen on Android 16). */
    boolean presenceBound;
    volatile ProxyService service;

    @Override
    public void onCreate() {
        super.onCreate();
        app = this;
        prefs = new Prefs(this);
        auth = new Auth(prefs.code(), System::currentTimeMillis);
        auth.restorePairing(prefs.pairDigits(), prefs.pairUntil(), prefs.pairTries());
        auth.setListener(new Auth.Listener() {
            @Override public void pairingChanged(String digits, long until, int triesLeft) { prefs.pairing(digits, until, triesLeft); main.post(() -> { pairs.update(); call.update(); follow(false); }); }
            @Override public void paired(String key) {
                prefs.code(key);
                log("paired with AutoTether on the car: a new key");
                main.post(() -> call.redial());
            }
        });
        prefs.migrateCable(HotspotTileService.enabled(this));
        hotspot = new PhoneHotspot(this);
        watch = new CarWatch(this);
        pairs = new PairListener(this);
        call = new CarCall(this);
    }

    /** Events (never destinations: those go through {@link #host}, and only when debug is on). */
    void log(String s) {
        Log.i(TAG, s);
        addLine(s);
    }

    void host(String h) {
        if (!prefs.debug()) return;
        Log.d(TAG, "host " + h);
        addLine("host " + h);
    }

    private synchronized void addLine(String s) {
        ring.addLast(new SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(new Date()) + "  " + s);
        while (ring.size() > 200) ring.removeFirst();
    }

    synchronized String logText(int lines) {
        StringBuilder sb = new StringBuilder();
        int skip = Math.max(0, ring.size() - lines), i = 0;
        for (String s : ring) if (i++ >= skip) sb.append(s).append('\n');
        return sb.toString();
    }

    private final Runnable exit = () -> {
        if (idle()) {
            Log.i(TAG, "nothing to do: the process ends");
            Process.killProcess(Process.myPid());
        }
    };

    /**
     * (A hotspot switch under way also keeps it: it ends within seconds. So does the tile switch, when the user has
     * switched it on: Android keeps an accessibility service bound all the time, and ending its process would only
     * make Android start it again.)
     */
    private boolean idle() {
        return uiVisible == 0 && !carPresent && !presenceBound && service == null && !hotspot.busy() && HotspotTileService.running == null;
    }

    /** Call on the main thread whenever one of the three conditions may have ended. */
    void idleCheck() {
        main.removeCallbacks(exit);
        if (idle()) main.postDelayed(exit, 2_000);
    }

    /**
     * With several cars: the one whose Bluetooth is connected is the one in use. Main thread; also after a session or a
     * pairing ends. arrived: a car has just connected: it goes before a pairing left open for another one (that window then
     * closes), or this drive would have no internet.
     */
    void follow(boolean arrived) {
        int now = prefs.assocId();
        boolean busy = service != null || "running".equals(auth.pairLast()) || (!arrived && auth.pairing());
        int to = new CarBook(prefs.othersText()).pick(now, here, busy);
        if (to == now) return;
        auth.closePairing();
        useCar(to);
    }

    /** Changes to another of the cars: its key, its Wi-Fi and its choices are the ones from now on. */
    void useCar(int id) {
        if (!prefs.useCar(id)) return;
        log("the car in use: " + prefs.carBtName());
        carChanged();
    }

    /** The car in use is another one now. */
    void carChanged() {
        auth.setCode(prefs.code());
        call.redial();
        call.update();
        if (carPresent) watch.settingsChanged();
        HotspotTileService.check();
    }

    /** Whose hotspot on the cable, chosen: a session under way changes over, and the car's screen follows. */
    void choose(String way) {
        String c = Words.choice(way);
        prefs.choice(c);
        log("on the cable: " + Words.choiceTitle(c));
        ProxyService s = ProxyService.current();
        if (s != null && s.cable() != null) s.cable().plan.setChoice(c);
        HotspotTileService.check();
    }
}
