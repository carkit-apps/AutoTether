package dev.autotether.phone;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.wifi.WifiInfo;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Runs only while the car is connected (CarPresenceService bound): a network callback held by the
 * process, no timer, that starts the proxy when the car's Wi-Fi comes up.
 *
 * Which Wi-Fi is the car's:
 *  - learnt name (SSID) or access point (BSSID), when Android lets the app read them (location
 *    permission "all the time" and location on);
 *  - otherwise, or when nothing was learnt: a Wi-Fi that still has no internet 8 s after it came up
 *    (the car's never has any), while the car's Bluetooth is connected.
 * A Wi-Fi with validated internet is never the car's.
 *
 * Wireless and wired Android Auto are two boxes in setup step 3, one or both ticked. The car's Wi-Fi is looked for
 * only with wireless ticked, and not while a wired session runs (Wired.wirelessSession).
 *
 * Wired Android Auto (ticked; off by default): while the car is connected it also watches Android's
 * USB state broadcast (a receiver held by the process, only then). When the phone is in USB accessory
 * mode (Android Auto on a cable), the proxy service joins the head unit's hotspot itself (Wired), or, in
 * Wired.MODE_PHONE_HOTSPOT, PhoneHotspot switches the phone's ordinary hotspot on (and off again when unplugged).
 */
final class CarWatch {
    static final long NO_INTERNET_WAIT_MS = 8_000;
    /** android.hardware.usb.action.USB_STATE (UsbManager.ACTION_USB_STATE, hidden), sticky, sent by the system only. */
    static final String USB_STATE = "android.hardware.usb.action.USB_STATE";

    private final App app;
    private final ConnectivityManager cm;
    private ConnectivityManager.NetworkCallback cb;
    private final Map<Network, Runnable> waiting = new HashMap<>();
    private final Set<Network> refused = new HashSet<>();

    private BroadcastReceiver usb;
    private boolean accessory;
    private int joinFailures;
    private final Runnable retry = this::wiredCheck;

    CarWatch(App app) {
        this.app = app;
        cm = app.getSystemService(ConnectivityManager.class);
    }

    /** Every Wi-Fi, with or without internet, including one an other app (Android Auto) asked for. */
    static NetworkRequest wifiRequest() {
        return new NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .setIncludeOtherUidNetworks(true)
                .build();
    }

    void carPresent(boolean present) {
        app.main.post(() -> {
            app.carPresent = present;
            if (present && app.prefs.enabled()) start();
            else stop();
            app.idleCheck();
        });
    }

    /** The screen changed the ways (wireless, wired, the wired way): follow it now if the car is here. */
    void settingsChanged() {
        app.main.post(() -> {
            if (!app.prefs.wireless()) ProxyService.unserve(app, "wireless Android Auto is not ticked");
            if (cb == null) return;
            watchUsb(app.prefs.wired());
            joinFailures = 0;
            wiredCheck();
            rescan();
        });
    }

    /** Has the car's Wi-Fi looked at again (wireless just ticked while it is up): a new registration reports every Wi-Fi. */
    private void rescan() {
        if (cb == null) return;
        try { cm.unregisterNetworkCallback(cb); } catch (IllegalArgumentException ignored) {}
        for (Runnable r : waiting.values()) app.main.removeCallbacks(r);
        waiting.clear();
        refused.clear();
        cm.registerNetworkCallback(wifiRequest(), cb, app.main);
    }

    private void start() {
        if (cb != null) return;
        app.log("car connected: watching for its Wi-Fi");
        cb = new ConnectivityManager.NetworkCallback(ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO) {
            @Override
            public void onCapabilitiesChanged(Network n, NetworkCapabilities caps) {
                consider(n, caps);
            }

            @Override
            public void onLost(Network n) {
                Runnable r = waiting.remove(n);
                if (r != null) app.main.removeCallbacks(r);
                refused.remove(n);
            }
        };
        cm.registerNetworkCallback(wifiRequest(), cb, app.main);
        joinFailures = 0;
        watchUsb(app.prefs.wired());
    }

    void stop() {
        app.hotspot.check(false);                    // the car is gone: a hotspot AutoTether switched on goes off
        watchUsb(false);
        if (cb == null) return;
        app.log("car not connected: stopped watching");
        try { cm.unregisterNetworkCallback(cb); } catch (IllegalArgumentException ignored) {}
        cb = null;
        for (Runnable r : waiting.values()) app.main.removeCallbacks(r);
        waiting.clear();
        refused.clear();
        if (ProxyService.joinActive()) ProxyService.unjoin(app, "the car's Bluetooth is gone");
    }

    // ------------------------------------------------------------------ wired Android Auto

    private void watchUsb(boolean on) {
        if (on && usb == null) {
            usb = new BroadcastReceiver() {
                @Override public void onReceive(Context c, Intent i) {
                    boolean now = Wired.accessory(i.getBooleanExtra("connected", false), i.getBooleanExtra("accessory", false));
                    if (now == accessory) {
                        // the first (sticky) one: unplugged while the process was gone, a hotspot it switched on goes off
                        if (isInitialStickyBroadcast()) wiredCheck();
                        return;
                    }
                    accessory = now;
                    app.log(now ? "USB accessory mode (wired Android Auto)" : "USB accessory mode ended");
                    joinFailures = 0;
                    app.hotspot.plugChanged();
                    wiredCheck();
                }
            };
            accessory = false;
            // the action is protected: only the system sends it, so "exported" lets nothing else in
            app.registerReceiver(usb, new IntentFilter(USB_STATE), null, app.main, Context.RECEIVER_EXPORTED);
            app.hotspot.watch(true);
        } else if (!on && usb != null) {
            try { app.unregisterReceiver(usb); } catch (IllegalArgumentException ignored) {}
            usb = null;
            app.hotspot.watch(false);
            accessory = false;
            app.main.removeCallbacks(retry);
        }
    }

    /** Joins the head unit's hotspot, or lets it go, as the rules say; or switches the phone's own hotspot. */
    private void wiredCheck() {
        app.main.removeCallbacks(retry);
        Prefs p = app.prefs;
        // always asked, whatever the mode: a hotspot AutoTether switched on goes off when no longer wanted
        app.hotspot.check(Wired.wantHotspot(p.enabled(), p.wired(), p.wiredMode(), cb != null, accessory));
        if (Wired.MODE_PHONE_HOTSPOT.equals(p.wiredMode())) {
            if (ProxyService.joinActive() && !ProxyService.joinFromScreen()) ProxyService.unjoin(app, "the wired way is the phone's hotspot now");
            return;
        }
        boolean want = Wired.shouldJoin(p.enabled(), p.wired(), Wired.target(p.wiredMode(), p.code(), p.hotspotSsid()), cb != null, accessory);
        if (want && !ProxyService.joinActive()) {
            ProxyService.join(app, Wired.JOIN_TIMEOUT_MS);
        } else if (!want && ProxyService.joinActive() && !ProxyService.joinFromScreen()) {
            ProxyService.unjoin(app, "no longer in USB accessory mode");
        }
    }

    /** From the proxy service: a join ended (found = the hotspot was joined at some point). */
    void joinEnded(boolean found) {
        app.main.post(() -> {
            if (found) { joinFailures = 0; return; }
            joinFailures++;
            // the phone's own hotspot asks the user nothing, so it is always tried again
            long wait = Wired.retryDelay(joinFailures, Wired.MODE_OWN.equals(app.prefs.wiredMode()) || app.prefs.joinedOnce());
            if (wait > 0 && usb != null && accessory) {
                app.log("car hotspot: trying again in " + wait / 1000 + " s");
                app.main.postDelayed(retry, wait);
            }
        });
    }

    boolean accessory() { return accessory; }

    // ------------------------------------------------------------------ which Wi-Fi is the car's

    enum Verdict { CAR, NOT_CAR, WAIT }

    static final class Seen {
        String ssid, bssid;
        boolean validated;
    }

    static Seen read(NetworkCapabilities caps) {
        Seen s = new Seen();
        // A network without the INTERNET capability (a local-only one, such as a phone projection link Android
        // Auto asked for) is reported "validated" with no check at all: only validated internet counts.
        s.validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
        if (caps.getTransportInfo() instanceof WifiInfo) {
            WifiInfo wi = (WifiInfo) caps.getTransportInfo();
            String ssid = wi.getSSID();
            if (ssid != null && !ssid.equals(WifiManagerConst.UNKNOWN_SSID)) {
                if (ssid.length() >= 2 && ssid.startsWith("\"") && ssid.endsWith("\"")) ssid = ssid.substring(1, ssid.length() - 1);
                s.ssid = ssid;
            }
            s.bssid = Wired.bssid(wi.getBSSID());
        }
        return s;
    }

    static Verdict judge(Prefs p, Seen s) {
        if (s.validated) return Verdict.NOT_CAR;
        String ssid = p.carSsid(), bssid = p.carBssid();
        if (bssid != null && bssid.equalsIgnoreCase(s.bssid)) return Verdict.CAR;
        if (ssid != null && s.ssid != null) return ssid.equals(s.ssid) ? Verdict.CAR : Verdict.NOT_CAR;
        return Verdict.WAIT;
    }

    private void consider(Network n, NetworkCapabilities caps) {
        // while the service joins the head unit's hotspot itself, it alone decides
        if (cb == null || ProxyService.serving(n) || ProxyService.joinActive()) return;
        // each session as Android Auto is really connected: on the cable (wired ticked) the car's Wi-Fi is not looked for
        if (!Wired.wirelessSession(app.prefs.wireless(), app.prefs.wired(), accessory)) {
            cancelWait(n);
            if (refused.add(n)) app.log(app.prefs.wireless() ? "a Wi-Fi while Android Auto is on the cable: not looked at (wired session)"
                    : "a Wi-Fi: not looked at (wireless Android Auto is not ticked)");
            return;
        }
        Seen s = read(caps);
        Verdict v = judge(app.prefs, s);
        if (v == Verdict.CAR) {
            cancelWait(n);
            app.log("car Wi-Fi up (" + (s.ssid != null ? "name matches" : "access point matches") + ")");
            ProxyService.start(app, n);
        } else if (v == Verdict.NOT_CAR) {
            cancelWait(n);
            if (refused.add(n)) app.log("a Wi-Fi that is not the car's (" + (s.validated ? "has internet" : "other name") + ")");
        } else if (!waiting.containsKey(n)) {
            Runnable r = () -> {
                waiting.remove(n);
                NetworkCapabilities now = cm.getNetworkCapabilities(n);
                if (cb == null || now == null || ProxyService.serving(n) || ProxyService.joinActive()
                        || !Wired.wirelessSession(app.prefs.wireless(), app.prefs.wired(), accessory)) return;
                if (now.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) && now.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                    if (refused.add(n)) app.log("a Wi-Fi that is not the car's (has internet)");
                    return;
                }
                app.log("car Wi-Fi up (no internet after " + NO_INTERNET_WAIT_MS / 1000 + " s, name " + (s.ssid == null ? "not readable" : "not learnt") + ")");
                ProxyService.start(app, n);
            };
            waiting.put(n, r);
            app.main.postDelayed(r, NO_INTERNET_WAIT_MS);
        }
    }

    private void cancelWait(Network n) {
        Runnable r = waiting.remove(n);
        if (r != null) app.main.removeCallbacks(r);
    }

    /** WifiManager.UNKNOWN_SSID, without pulling WifiManager in. */
    static final class WifiManagerConst { static final String UNKNOWN_SSID = "<unknown ssid>"; }
}
