package dev.autotether.phone;

import android.app.KeyguardManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.net.wifi.WifiManager;
import android.os.PowerManager;
import android.provider.Settings;

/**
 * Wired Android Auto, MODE_PHONE_HOTSPOT: switches the phone's ordinary hotspot on while Android Auto runs on the
 * cable, and off again on unplugging if AutoTether switched it on (Wired.hotspotStep; "ours" kept in Prefs). Runs on
 * the main thread, only while the car is connected (CarWatch) or a switch is under way.
 *
 * The ways, in order (Wired.ways), and the log names the one that worked:
 *   - the Hotspot tile in Quick Settings, tapped by HotspotTileService (screen on, service switched on by the user);
 *     a tap counts only if Android reports the new hotspot state within Wired.TILE_WAIT_MS;
 *   - the hotspot switch on Android's hotspot settings screen, tapped by the same service (screen on and unlocked),
 *     when there is no Hotspot tile or its tap did nothing; the same wait;
 *   - a notification that opens the hotspot settings.
 * Android's own tethering call is not among them: Android 16 refuses it to apps with only "Modify system settings"
 * (README).
 *
 * The hotspot's state: Android's broadcast android.net.wifi.WIFI_AP_STATE_CHANGED (sticky; extra "wifi_state"), and
 * when it says nothing, WifiManager.getWifiApState() by name.
 */
final class PhoneHotspot {
    static final String AP_STATE = "android.net.wifi.WIFI_AP_STATE_CHANGED";
    private static final String CHANNEL = "hotspot";
    private static final int NOTE_ID = 2;

    private final App app;
    private BroadcastReceiver rx;
    private boolean watching, tried;
    /** A switch under way: the wanted state, and what to do when Android reports it (or not). */
    private Boolean pendingWant;
    private Runnable pendingTimeout;
    private Boolean noteWant;

    PhoneHotspot(App app) { this.app = app; }

    // ------------------------------------------------------------------ the hotspot's state

    /** Wired.AP_* or -1. */
    int state() {
        try {
            Intent i = app.registerReceiver(null, new IntentFilter(AP_STATE), Context.RECEIVER_EXPORTED);
            int s = i == null ? -1 : i.getIntExtra("wifi_state", -1);
            if (s >= 0) { source("Android's broadcast"); return s; }
        } catch (RuntimeException ignored) { }
        try {
            WifiManager wm = app.getSystemService(WifiManager.class);
            int s = (Integer) WifiManager.class.getMethod("getWifiApState").invoke(wm);
            source("WifiManager.getWifiApState");
            return s;
        } catch (Exception | LinkageError e) {
            source("nowhere (" + e.getClass().getSimpleName() + ")");
            return -1;
        }
    }

    private String source;

    /** Logged once per process and whenever it changes: where the hotspot's state comes from on this phone. */
    private void source(String s) {
        if (s.equals(source)) return;
        source = s;
        app.log("the hotspot's state is read from " + s);
    }

    boolean up() { return Wired.apUp(state()); }

    /** While the car is connected with the wired setting on: follow the hotspot's state (who switched it off, etc.). */
    void watch(boolean on) {
        watching = on;
        receiver();
    }

    private void receiver() {
        boolean need = watching || pendingWant != null || noteWant != null;
        if (need && rx == null) {
            rx = new BroadcastReceiver() {
                @Override public void onReceive(Context c, Intent i) { changed(i.getIntExtra("wifi_state", -1)); }
            };
            // the action is protected: only the system sends it
            app.registerReceiver(rx, new IntentFilter(AP_STATE), null, app.main, Context.RECEIVER_EXPORTED);
        } else if (!need && rx != null) {
            try { app.unregisterReceiver(rx); } catch (IllegalArgumentException ignored) { }
            rx = null;
        }
    }

    private void changed(int s) {
        if (s < 0) return;
        boolean up = Wired.apUp(s);
        if (s == Wired.AP_ENABLED || s == Wired.AP_DISABLED || s == Wired.AP_FAILED) {
            app.log("the phone's hotspot is " + (s == Wired.AP_ENABLED ? "on" : s == Wired.AP_FAILED ? "off (Android could not start it)" : "off"));
        }
        if (s == Wired.AP_ENABLING || s == Wired.AP_DISABLING) return;           // wait for where it ends
        boolean ours = app.prefs.hotspotOurs();
        boolean now = Wired.oursAfter(ours, Wired.Step.NONE, up);
        if (now != ours && pendingWant == null && noteWant == null) app.prefs.hotspotOurs(now);
        if (noteWant != null && noteWant == up) {
            app.log("hotspot " + (up ? "on" : "off") + ": by the user, from the notification");
            app.prefs.hotspotOurs(up);                   // switched on as AutoTether asked: ours to switch off
            cancelNote();
        }
        if (pendingWant != null && pendingWant == up) settle(true, null);
    }

    // ------------------------------------------------------------------ the rule

    /** Accessory mode began or ended: a new plug-in may try once more. */
    void plugChanged() { tried = false; }

    /** Applies Wired.hotspotStep for the trigger as it is now (want: Wired.wantHotspot). */
    void check(boolean want) {
        if (pendingWant != null) return;                 // one at a time; the next check comes with the next change
        boolean up = up(), ours = app.prefs.hotspotOurs();
        if (noteWant != null && noteWant != want) cancelNote();
        if (!up && ours && noteWant == null) { app.prefs.hotspotOurs(false); HotspotTileService.check(); }   // off by someone else while the process was gone
        Wired.Step s = Wired.hotspotStep(want, up, app.prefs.hotspotOurs(), tried);
        if (s == Wired.Step.NONE) {
            if (want && up && !ours && !tried) { tried = true; app.log("the phone's hotspot was on already: left alone (and not switched off later)"); }
            return;
        }
        if (s == Wired.Step.TURN_ON) tried = true;
        start(s == Wired.Step.TURN_ON, 0);
    }

    /** From the screen: switch it on now (it then counts as AutoTether's). */
    void onNow() {
        if (pendingWant != null) return;
        if (up()) { app.log("the phone's hotspot is on already"); return; }
        start(true, 0);
    }

    boolean busy() { return pendingWant != null; }

    /**
     * The tile switch (accessibility service) has just connected. After the process was restarted Android may
     * connect it a moment after the first check, which then fell back to the notification: tried again by the tile.
     */
    void tileConnected() {
        if (pendingWant != null || noteWant == null) return;
        boolean on = noteWant;
        if (up() == on) { cancelNote(); return; }
        app.log("hotspot " + (on ? "on" : "off") + ": the tile switch is connected now, tried again by it");
        start(on, 0);
    }

    // ------------------------------------------------------------------ the ways

    private void start(boolean on, int way) {
        if (way == 0) cancelNote();                      // a notification from an earlier try is out of date
        if (on) app.prefs.hotspotOurs(true);             // Wired.oursAfter(.., TURN_ON, ..): from now on it is ours
        PowerManager pm = app.getSystemService(PowerManager.class);
        KeyguardManager km = app.getSystemService(KeyguardManager.class);
        boolean screenOn = pm != null && pm.isInteractive(), locked = km != null && km.isKeyguardLocked();
        String[] ways = Wired.ways(HotspotTileService.running != null, screenOn, locked);
        if (way == 0 && ways.length == 1) {
            app.log("hotspot " + (on ? "on" : "off") + ": the tile cannot be used ("
                    + (HotspotTileService.running == null ? "the tile switch is not allowed in the accessibility settings" : "the screen is off") + ")");
        }
        if (way >= ways.length) return;
        String w = ways[way];
        HotspotTileService svc = HotspotTileService.running;
        if ((Wired.WAY_TILE.equals(w) || Wired.WAY_SETTINGS.equals(w)) && svc == null) { start(on, way + 1); return; }
        if (Wired.WAY_TILE.equals(w) || Wired.WAY_SETTINGS.equals(w)) {
            boolean tile = Wired.WAY_TILE.equals(w);
            app.log("hotspot " + (on ? "on" : "off") + ": trying " + w + (tile && locked ? " (the phone is locked: Android may ask to unlock)" : ""));
            pendingWant = on;
            pendingWayName = w;
            receiver();
            final int next = way + 1;
            HotspotTileService.Done after = (tapped, what) -> {
                if (pendingWant == null) return;
                app.log((tile ? "hotspot tile: " : "hotspot settings: ") + what);
                if (!tapped) {
                    if (up() == on) { settle(true, "the hotspot is " + (on ? "on" : "off") + " already"); return; }
                    fallBack(on, next);
                    return;
                }
                pendingTimeout = () -> {
                    if (pendingWant == null) return;
                    if (up() == on) settle(true, null);
                    else { app.log("hotspot " + (on ? "on" : "off") + ": no change within " + Wired.TILE_WAIT_MS / 1000 + " s after the tap"); fallBack(on, next); }
                };
                app.main.postDelayed(pendingTimeout, Wired.TILE_WAIT_MS);
            };
            if (tile) svc.flip(on, up(), after); else svc.flipInSettings(on, up(), after);
        } else {
            note(on);
        }
    }

    private String pendingWayName;

    private void fallBack(boolean on, int next) {
        clearPending();
        start(on, next);
        app.idleCheck();
    }

    private void settle(boolean ok, String why) {
        Boolean want = pendingWant;
        String way = pendingWayName;
        clearPending();
        if (want != null) {
            app.log("hotspot " + (want ? "on" : "off") + ": " + (why != null ? why : "done, by " + way));
            if (!want) { app.prefs.hotspotOurs(false); HotspotTileService.check(); }
        }
        receiver();
        app.idleCheck();
    }

    private void clearPending() {
        if (pendingTimeout != null) app.main.removeCallbacks(pendingTimeout);
        pendingTimeout = null;
        pendingWant = null;
        pendingWayName = null;
    }

    // ------------------------------------------------------------------ the notification

    private void note(boolean on) {
        NotificationManager nm = app.getSystemService(NotificationManager.class);
        if (nm.getNotificationChannel(CHANNEL) == null) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, app.getString(R.string.hs_channel), NotificationManager.IMPORTANCE_HIGH);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
        Intent open = settingsIntent(app);
        Notification n = new Notification.Builder(app, CHANNEL)
                .setSmallIcon(R.drawable.i_share)
                .setContentTitle(app.getString(on ? R.string.hs_note_on : R.string.hs_note_off))
                .setContentText(app.getString(on ? R.string.hs_note_on_text : R.string.hs_note_off_text))
                .setCategory(Notification.CATEGORY_RECOMMENDATION)
                .setAutoCancel(true)
                .setContentIntent(PendingIntent.getActivity(app, 1, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT))
                .build();
        if (!nm.areNotificationsEnabled()) {
            app.log("hotspot " + (on ? "on" : "off") + ": a notification was wanted, but notifications are not allowed for AutoTether");
            return;
        }
        nm.notify(NOTE_ID, n);
        noteWant = on;
        receiver();
        app.log("hotspot " + (on ? "on" : "off") + ": asked the user (" + Wired.WAY_NOTIFY + ", opens " + open.getAction() + ")");
    }

    private void cancelNote() {
        if (noteWant == null) return;
        noteWant = null;
        app.getSystemService(NotificationManager.class).cancel(NOTE_ID);
        receiver();
    }

    /** The hotspot settings screen: the hotspot page, else the tethering page, else the network settings. */
    static Intent settingsIntent(Context c) {
        PackageManager pm = c.getPackageManager();
        for (String a : new String[] {"android.settings.WIFI_TETHER_SETTINGS", "android.settings.TETHER_SETTINGS"}) {
            Intent i = new Intent(a).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            if (i.resolveActivity(pm) != null) return i;
        }
        return new Intent(Settings.ACTION_WIRELESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
    }
}
