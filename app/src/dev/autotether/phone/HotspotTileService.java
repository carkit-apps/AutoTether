package dev.autotether.phone;

import android.accessibilityservice.AccessibilityService;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.res.Resources;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import java.util.ArrayDeque;
import java.util.List;

/**
 * Android Auto on the cable with "My phone's hotspot" chosen: taps the Hotspot tile in Quick Settings, or the hotspot switch on Android's
 * hotspot settings screen, because Android gives an ordinary app no way to switch its hotspot on (README, "Turn on the
 * phone's own hotspot"). The user switches this service on in Android's accessibility settings, after AutoTether's
 * screen has said what it does.
 *
 * It acts only when PhoneHotspot asks it to:
 *  - flip(): opens Quick Settings, looks in SystemUI's windows only for the tile whose label is SystemUI's own word for
 *    "Hotspot" (in the phone's language), turns the page if the tile is not on the first one, reads the tile's state
 *    and taps it only to move it the wanted way, then closes the shade;
 *  - flipInSettings() (when there is no Hotspot tile, or it did nothing): opens Android's hotspot settings screen, looks
 *    in the Settings app's windows only for the hotspot switch, labelled with the Settings app's own words ("Wi-Fi
 *    hotspot" on the tethering page, "Use Wi-Fi hotspot" on the hotspot page; one tap into the hotspot page if the
 *    switch is not on the first), taps it only to move it the wanted way, and goes back out of the screens it opened.
 * It receives events from SystemUI and Settings only (packageNames in res\xml\hotspot_tile.xml) and ignores them; it
 * reads no other app. It cannot work with the screen off; on the lock screen Android may ask to unlock for the tile,
 * and shows no settings screen at all (PhoneHotspot does not try it then): PhoneHotspot sees no change and falls back
 * to the notification.
 */
public final class HotspotTileService extends AccessibilityService {
    static final String SYSTEMUI = "com.android.systemui", SETTINGS = "com.android.settings";
    /** The running service, connected by Android (null when the user has not switched it on). */
    static volatile HotspotTileService running;

    interface Done { void done(boolean tapped, String what); }

    private final Handler h = new Handler(Looper.getMainLooper());
    private boolean busy;

    @Override
    protected void onServiceConnected() {
        boolean again = running != null;
        running = this;
        if (App.app != null && !again) App.app.log("hotspot tile switch (accessibility service): connected");
        releaseIfUnwanted(0);
        if (App.app != null && App.app.hotspot != null && wanted(App.app.prefs)) App.app.hotspot.tileConnected();
    }

    /**
     * Is the tile switch needed at all? Only with AutoTether on, wired Android Auto ticked and the phone's ordinary
     * hotspot as the wired way (Wired.tileWanted; wireless ticked as well changes nothing). Otherwise the service
     * switches itself off (disableSelf), so that Android stops keeping the app's process alive for it; the user
     * switches it on again with "Allow the hotspot switch" when choosing that way.
     */
    static boolean wanted(Prefs p) {
        return Wired.tileWanted(p.enabled(), p.wired(), p.choice());
    }

    /** After a settings change: the running service checks whether it is still wanted (a turn-off may come first). */
    static void check() {
        HotspotTileService s = running;
        if (s != null) s.releaseIfUnwanted(4_000);
    }

    private void releaseIfUnwanted(long delayMs) {
        h.postDelayed(() -> {
            App a = App.app;
            if (a == null || busy) return;
            if (wanted(a.prefs)) return;
            if (a.prefs.hotspotOurs()) return;            // a hotspot AutoTether switched on must be switched off first
            a.log("hotspot tile switch not needed (wired Android Auto with the phone's hotspot is off): switching itself off");
            disableSelf();
        }, delayMs);
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent e) { }      // nothing is read from events

    @Override
    public void onInterrupt() { }

    @Override
    public void onDestroy() {
        if (running == this) running = null;
        h.removeCallbacksAndMessages(null);
        if (App.app != null) App.app.idleCheck();      // switched off by the user: the process may end again when idle
        super.onDestroy();
    }

    /** Switched on in Android's accessibility settings (it may not be connected yet). */
    static boolean enabled(Context c) {
        String list = Settings.Secure.getString(c.getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (list == null) return false;
        ComponentName me = new ComponentName(c, HotspotTileService.class);
        for (String s : list.split(":")) {
            ComponentName cn = ComponentName.unflattenFromString(s);
            if (me.equals(cn)) return true;
        }
        return false;
    }

    /** SystemUI's own words: the tile's label, and its state words for off and on. */
    static final class Words {
        String label = "Hotspot", on = "On", off = "Off";
        boolean fromSystemUi;
    }

    static Words words(Context c) {
        Words w = new Words();
        try {
            Resources r = c.getPackageManager().getResourcesForApplication(SYSTEMUI);
            int id = r.getIdentifier("quick_settings_hotspot_label", "string", SYSTEMUI);
            if (id != 0) { w.label = r.getString(id); w.fromSystemUi = true; }
            int states = r.getIdentifier("tile_states_hotspot", "array", SYSTEMUI);    // unavailable, off, on
            if (states != 0) {
                String[] s = r.getStringArray(states);
                if (s.length >= 3) { w.off = s[1]; w.on = s[2]; }
            }
        } catch (Exception ignored) {          // SystemUI not visible or renamed: the English words
        }
        return w;
    }

    /** The Settings app's own words: the hotspot entry on the tethering page, and the switch on the hotspot page. */
    static final class SettingsWords {
        String entry = "Wi-Fi hotspot", main = "Use Wi-Fi hotspot", on = "On", off = "Off";
        boolean fromSettings;
    }

    static SettingsWords settingsWords(Context c) {
        SettingsWords w = new SettingsWords();
        try {
            Resources r = c.getPackageManager().getResourcesForApplication(SETTINGS);
            int id = r.getIdentifier("wifi_hotspot_checkbox_text", "string", SETTINGS);
            if (id != 0) { w.entry = r.getString(id); w.fromSettings = true; }
            id = r.getIdentifier("use_wifi_hotsopt_main_switch_title", "string", SETTINGS);     // (sic: AOSP's own spelling)
            if (id == 0) id = r.getIdentifier("use_wifi_hotspot_main_switch_title", "string", SETTINGS);
            if (id != 0) w.main = r.getString(id);
            id = r.getIdentifier("switch_on_text", "string", SETTINGS);
            if (id != 0) w.on = r.getString(id);
            id = r.getIdentifier("switch_off_text", "string", SETTINGS);
            if (id != 0) w.off = r.getString(id);
        } catch (Exception ignored) {          // Settings not visible or renamed: the English words
        }
        return w;
    }

    /** Moves the tile to wantOn (apUp: the hotspot's state as Android reports it now). The answer comes on the main thread. */
    void flip(boolean wantOn, boolean apUp, Done done) {
        h.post(() -> {
            if (busy) { done.done(false, "the tile switch is busy"); return; }
            busy = true;
            Words w = words(this);
            if (!performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)) { finish(done, false, "Quick Settings did not open"); return; }
            h.postDelayed(() -> look(wantOn, apUp, w, 0, done), 900);
        });
    }

    private void look(boolean wantOn, boolean apUp, Words w, int page, Done done) {
        AccessibilityNodeInfo found = find(w.label);
        if (found == null) {
            if (page < 6 && turnPage()) { h.postDelayed(() -> look(wantOn, apUp, w, page + 1, done), 700); return; }
            finish(done, false, "no \"" + w.label + "\" tile in Quick Settings" + (page > 0 ? " (" + (page + 1) + " pages)" : "")
                    + (w.fromSystemUi ? "" : "; SystemUI's own word could not be read"));
            return;
        }
        AccessibilityNodeInfo target = clickable(found);
        AccessibilityNodeInfo st = target != null && (target.isCheckable() || target.getStateDescription() != null) ? target : found;
        CharSequence sd = st.getStateDescription();
        Boolean on = Wired.tileOn(st.isCheckable(), st.isChecked(), sd == null ? null : sd.toString(), w.on, w.off);
        if (!Wired.shouldTap(wantOn, on, apUp)) {
            finish(done, false, "the tile already shows " + (on == null ? (apUp ? "on" : "off") : on ? "on" : "off"));
            return;
        }
        boolean ok = target != null && target.performAction(AccessibilityNodeInfo.ACTION_CLICK);
        h.postDelayed(() -> finish(done, ok, ok ? "tapped the tile (it showed " + (on == null ? "?" : on ? "on" : "off") + ")"
                : "the tile did not take the tap"), 700);
    }

    private void finish(Done done, boolean tapped, String what) {
        performGlobalAction(GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE);
        // On the lock screen the shade may stay open (seen on the Android 16 emulator with a PIN): "back" then, but only
        // while the tile is still on screen, so that it never goes back in the app in front.
        String label = words(this).label;
        h.postDelayed(() -> {
            if (find(label) != null) performGlobalAction(GLOBAL_ACTION_BACK);
            busy = false;
            releaseIfUnwanted(4_000);                      // e.g. the turn-off that followed switching the way off
            done.done(tapped, what);                       // (after: the next way may use this service at once)
        }, 600);
    }

    // ------------------------------------------------------------------ the hotspot settings screen

    /**
     * Moves the switch on Android's hotspot settings screen to wantOn. Opens the screen (PhoneHotspot.settingsIntent),
     * finds the switch, taps it only to move it the wanted way, then goes back once per screen it opened (only while
     * the Settings app is still in front, so it never goes back in another app). The answer comes on the main thread.
     */
    void flipInSettings(boolean wantOn, boolean apUp, Done done) {
        h.post(() -> {
            if (busy) { done.done(false, "the tile switch is busy"); return; }
            busy = true;
            SettingsWords w = settingsWords(this);
            Intent i = PhoneHotspot.settingsIntent(this);
            try {
                startActivity(i);
            } catch (RuntimeException e) {
                busy = false;
                done.done(false, "the hotspot settings did not open (" + e.getClass().getSimpleName() + ")");
                return;
            }
            h.postDelayed(() -> lookInSettings(wantOn, apUp, w, 1, 0, done), 1500);
        });
    }

    private void lookInSettings(boolean wantOn, boolean apUp, SettingsWords w, int opened, int tries, Done done) {
        if (!settingsInFront()) {     // (a busy phone can take seconds to show it)
            if (tries < 14) { h.postDelayed(() -> lookInSettings(wantOn, apUp, w, opened, tries + 1, done), 600); return; }
            finishSettings(done, false, "the hotspot settings screen did not come to the front", opened);
            return;
        }
        AccessibilityNodeInfo[] sw = settingsSwitch(w);
        if (sw == null) {
            AccessibilityNodeInfo entry = opened == 1 ? clickable(findText(SETTINGS, w.entry)) : null;
            if (entry != null && entry.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {     // into the hotspot page
                h.postDelayed(() -> lookInSettings(wantOn, apUp, w, 2, 0, done), 1200);
                return;
            }
            if (tries < 5) { h.postDelayed(() -> lookInSettings(wantOn, apUp, w, opened, tries + 1, done), 600); return; }
            finishSettings(done, false, "no hotspot switch on the settings screen (\"" + w.entry + "\", \"" + w.main + "\")"
                    + (w.fromSettings ? "" : "; the Settings app's own words could not be read"), opened);
            return;
        }
        AccessibilityNodeInfo target = sw[0], state = sw[1];
        CharSequence sd = state.getStateDescription();
        Boolean on = Wired.tileOn(state.isCheckable(), state.isChecked(), sd == null ? null : sd.toString(), w.on, w.off);
        if (!Wired.shouldTap(wantOn, on, apUp)) {
            finishSettings(done, false, "the hotspot switch already shows " + (on == null ? (apUp ? "on" : "off") : on ? "on" : "off"), opened);
            return;
        }
        boolean ok = target.performAction(AccessibilityNodeInfo.ACTION_CLICK);
        h.postDelayed(() -> finishSettings(done, ok, ok ? "tapped the hotspot switch in the settings (it showed " + (on == null ? "?" : on ? "on" : "off") + ")"
                : "the hotspot switch did not take the tap", opened), 900);
    }

    private void finishSettings(Done done, boolean tapped, String what, int opened) {
        back(opened, () -> done.done(tapped, what));
    }

    /** "Back" once per screen opened, each only while the Settings app is in front; then free for the next job. */
    private void back(int left, Runnable then) {
        if (left <= 0 || !settingsInFront()) {
            h.postDelayed(() -> { busy = false; releaseIfUnwanted(4_000); then.run(); }, 300);
            return;
        }
        performGlobalAction(GLOBAL_ACTION_BACK);
        h.postDelayed(() -> back(left - 1, then), 600);
    }

    /** Is the Settings app the window in front (the active or focused application window)? */
    private boolean settingsInFront() {
        try {
            for (AccessibilityWindowInfo win : getWindows()) {
                if (win.getType() != AccessibilityWindowInfo.TYPE_APPLICATION || !(win.isActive() || win.isFocused())) continue;
                AccessibilityNodeInfo r = win.getRoot();
                return r != null && r.getPackageName() != null && SETTINGS.contentEquals(r.getPackageName());
            }
        } catch (RuntimeException ignored) { }
        return false;
    }

    /**
     * The hotspot switch on the Settings screen in front: {node to tap, node that holds the state}, or null.
     *  - the hotspot page: the main switch bar titled "Use Wi-Fi hotspot" (the bar is the clickable, the switch in it holds
     *    the state);
     *  - the tethering page: the switch next to "Wi-Fi hotspot", which carries that label as its content description.
     */
    private AccessibilityNodeInfo[] settingsSwitch(SettingsWords w) {
        AccessibilityNodeInfo title = findText(SETTINGS, w.main);
        AccessibilityNodeInfo bar = clickable(title);
        if (bar != null) {
            AccessibilityNodeInfo st = checkableIn(bar);
            return new AccessibilityNodeInfo[] {bar, st != null ? st : bar};
        }
        ArrayDeque<AccessibilityNodeInfo> q = roots(SETTINGS);
        int seen = 0;
        while (!q.isEmpty() && seen++ < 3000) {
            AccessibilityNodeInfo n = q.poll();
            if (n.isVisibleToUser() && n.isCheckable() && Wired.sameLabel(str(n.getContentDescription()), w.entry)) {
                AccessibilityNodeInfo t = n.isClickable() ? n : clickable(n);
                if (t != null) return new AccessibilityNodeInfo[] {t, n};
            }
            for (int i = 0; i < n.getChildCount(); i++) { AccessibilityNodeInfo c = n.getChild(i); if (c != null) q.add(c); }
        }
        return null;
    }

    /** A visible node of that app's windows whose text (or content description) is exactly the label. */
    private AccessibilityNodeInfo findText(String pkg, String label) {
        ArrayDeque<AccessibilityNodeInfo> q = roots(pkg);
        int seen = 0;
        while (!q.isEmpty() && seen++ < 3000) {
            AccessibilityNodeInfo n = q.poll();
            if (n.isVisibleToUser() && (Wired.sameLabel(str(n.getText()), label))) return n;
            for (int i = 0; i < n.getChildCount(); i++) { AccessibilityNodeInfo c = n.getChild(i); if (c != null) q.add(c); }
        }
        return null;
    }

    private static AccessibilityNodeInfo checkableIn(AccessibilityNodeInfo root) {
        ArrayDeque<AccessibilityNodeInfo> q = new ArrayDeque<>();
        q.add(root);
        int seen = 0;
        while (!q.isEmpty() && seen++ < 200) {
            AccessibilityNodeInfo n = q.poll();
            if (n.isCheckable()) return n;
            for (int i = 0; i < n.getChildCount(); i++) { AccessibilityNodeInfo c = n.getChild(i); if (c != null) q.add(c); }
        }
        return null;
    }

    // ------------------------------------------------------------------ windows

    /** SystemUI's windows only: the shade and Quick Settings. */
    private ArrayDeque<AccessibilityNodeInfo> roots() { return roots(SYSTEMUI); }

    /** That app's windows only. */
    private ArrayDeque<AccessibilityNodeInfo> roots(String pkg) {
        ArrayDeque<AccessibilityNodeInfo> q = new ArrayDeque<>();
        List<AccessibilityWindowInfo> ws;
        try { ws = getWindows(); } catch (RuntimeException e) { return q; }
        for (AccessibilityWindowInfo win : ws) {
            AccessibilityNodeInfo r = win.getRoot();
            if (r != null && r.getPackageName() != null && pkg.contentEquals(r.getPackageName())) q.add(r);
        }
        return q;
    }

    /**
     * The tile: of the visible SystemUI nodes labelled "Hotspot" that sit in something clickable and are at least 40 dp
     * both ways, the largest. (The status bar's hotspot icon, shown while the hotspot is on, carries the same label but
     * is a small icon; it is never taken for the tile.)
     */
    private AccessibilityNodeInfo find(String label) {
        ArrayDeque<AccessibilityNodeInfo> q = roots();
        AccessibilityNodeInfo best = null;
        long bestArea = -1;
        Rect r = new Rect();
        int minTile = (int) (40 * getResources().getDisplayMetrics().density);    // a tile is at least 40 dp both ways
        int seen = 0;
        while (!q.isEmpty() && seen++ < 3000) {
            AccessibilityNodeInfo n = q.poll();
            if (n.isVisibleToUser() && Wired.tileMatches(str(n.getText()), str(n.getContentDescription()), label) && clickable(n) != null) {
                n.getBoundsInScreen(r);
                long area = (long) Math.max(0, r.width()) * Math.max(0, r.height());
                if (Math.min(r.width(), r.height()) >= minTile && area > bestArea) { best = n; bestArea = area; }
            }
            for (int i = 0; i < n.getChildCount(); i++) { AccessibilityNodeInfo c = n.getChild(i); if (c != null) q.add(c); }
        }
        return best;
    }

    /** The node itself or its nearest clickable ancestor (a tile's label is often a text inside the clickable tile). */
    private static AccessibilityNodeInfo clickable(AccessibilityNodeInfo n) {
        for (int i = 0; n != null && i < 6; i++, n = n.getParent()) if (n.isClickable()) return n;
        return null;
    }

    /** The next page of tiles: a pager's "page right", else forward on a pager, else on the first scrollable node. */
    private boolean turnPage() {
        AccessibilityNodeInfo pageRight = null, pager = null, any = null;
        ArrayDeque<AccessibilityNodeInfo> q = roots();
        int seen = 0;
        while (!q.isEmpty() && seen++ < 3000) {
            AccessibilityNodeInfo n = q.poll();
            if (n.isVisibleToUser()) {
                if (pageRight == null && n.getActionList().contains(AccessibilityNodeInfo.AccessibilityAction.ACTION_PAGE_RIGHT)) pageRight = n;
                if (n.isScrollable() && n.getActionList().contains(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)) {
                    String cls = str(n.getClassName());
                    if (pager == null && cls != null && cls.contains("Pager")) pager = n;
                    if (any == null) any = n;
                }
            }
            for (int i = 0; i < n.getChildCount(); i++) { AccessibilityNodeInfo c = n.getChild(i); if (c != null) q.add(c); }
        }
        if (pageRight != null && pageRight.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_PAGE_RIGHT.getId())) return true;
        AccessibilityNodeInfo s = pager != null ? pager : any;
        return s != null && s.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD);
    }

    private static String str(CharSequence c) { return c == null ? null : c.toString(); }
}
