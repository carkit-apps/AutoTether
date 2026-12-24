package dev.autotether.phone;

/**
 * Wired Android Auto, the rules only (plain Java, desk-tested). With the phone plugged in, Android Auto runs over USB
 * (accessory mode) and there is no Wi-Fi link to the car. Two ways to make one:
 *  - MODE_OWN: the phone opens a hotspot of its own, a "local-only hotspot" (no internet sharing by
 *    Android; the proxy is the only way out), with a name and password both apps work out from the pairing code, so
 *    the car app can keep it as a saved Wi-Fi and Android on the head unit joins it by itself.
 *  - MODE_CAR: the phone joins the head unit's own hotspot as a local-only network (WifiNetworkSpecifier), for head
 *    units that have a hotspot.
 * Either way mobile data stays the phone's default network and the proxy runs on that Wi-Fi only.
 *  - MODE_PHONE_HOTSPOT (the default, recommended): the phone's ordinary hotspot (Android's own tethering, which shares the internet itself) is
 *    switched on, and off again on unplugging if AutoTether switched it on. The car joins it once in its own Wi-Fi
 *    settings and remembers it; no proxy, no car app. A stock app cannot switch tethering on through Android's API
 *    (Android 16 refuses "Modify system settings" for it: README), so the ways are tried in order: the Quick Settings
 *    tile through AutoTether's accessibility service, then the switch on Android's hotspot settings screen through the
 *    same service, then a notification that opens the hotspot settings.
 */
final class Wired {
    private Wired() { }

    static final String MODE_OWN = "own", MODE_CAR = "car", MODE_PHONE_HOTSPOT = "hotspot";

    /**
     * The stored mode. Nothing stored (no way chosen on the screen yet, also in prefs from older versions) or an unknown
     * value reads as the default, the recommended MODE_PHONE_HOTSPOT; a way the user chose is kept.
     */
    static String mode(String stored) {
        return MODE_CAR.equals(stored) || MODE_OWN.equals(stored) ? stored : MODE_PHONE_HOTSPOT;
    }

    /**
     * Is the way shown under "Advanced" on the screen? Only the private hotspot (MODE_OWN): the main choices are the
     * phone's ordinary hotspot (recommended) and the car's own hotspot. A 1.3.0 choice of it is kept as it was.
     */
    static boolean advanced(String mode) { return MODE_OWN.equals(mode); }

    // ------------------------------------------------------------------ wireless and wired, both allowed at once

    /**
     * Setup step 3 lets the user tick wireless and wired Android Auto, one or both. Each session follows how Android
     * Auto is really connected: with wired ticked and the phone in USB accessory mode it is a wired session (the wired
     * way runs, the car's Wi-Fi is not looked for); otherwise, with wireless ticked, a wireless one (the car's Wi-Fi).
     */
    static boolean wirelessSession(boolean wirelessOn, boolean wiredOn, boolean accessory) {
        return wirelessOn && !(wiredOn && accessory);
    }

    /**
     * Wireless ticked, for prefs that do not say (written before the two boxes existed). 1.3.0 drafts kept "connChosen"
     * (null: not stored): wireless was the choice when it was made and wired was off. Before that (1.2.x) the car's Wi-Fi
     * was always looked for: whoever had a pairing code and wired off was using wireless Android Auto.
     */
    static boolean wirelessDefault(Boolean connChosen, boolean wiredOn, boolean haveCode) {
        if (connChosen != null) return connChosen && !wiredOn;
        return !wiredOn && haveCode;
    }

    /** Step 3 done: at least one of the two ticked. */
    static boolean connDone(boolean wirelessOn, boolean wiredOn) { return wirelessOn || wiredOn; }

    /**
     * Do the ticked ways need the pairing code (and the proxy's permissions)? Every way but the phone's ordinary hotspot
     * does; with nothing ticked yet, wireless (the recommended one) is assumed.
     */
    static boolean needsCode(boolean wirelessOn, boolean wiredOn, String mode) {
        if (!wirelessOn && !wiredOn) return true;
        return wirelessOn || !MODE_PHONE_HOTSPOT.equals(mode);
    }

    /**
     * Is the hotspot switch (the accessibility service) needed at all? Only with AutoTether on, wired Android Auto
     * ticked and the phone's ordinary hotspot as the wired way; otherwise it switches itself off (HotspotTileService).
     */
    static boolean tileWanted(boolean enabled, boolean wiredOn, String mode) {
        return enabled && wiredOn && MODE_PHONE_HOTSPOT.equals(mode);
    }

    // ------------------------------------------------------------------ MODE_PHONE_HOTSPOT

    /** Want the phone's hotspot on now? The same trigger as shouldJoin: the car's Bluetooth and USB accessory mode. */
    static boolean wantHotspot(boolean enabled, boolean wiredOn, String mode, boolean carPresent, boolean accessory) {
        return enabled && wiredOn && MODE_PHONE_HOTSPOT.equals(mode) && carPresent && accessory;
    }

    /** WifiManager.WIFI_AP_STATE_* (hidden): 10 disabling, 11 disabled, 12 enabling, 13 enabled, 14 failed. */
    static final int AP_DISABLING = 10, AP_DISABLED = 11, AP_ENABLING = 12, AP_ENABLED = 13, AP_FAILED = 14;

    /** On or coming on; -1 (not known) counts as off. */
    static boolean apUp(int state) { return state == AP_ENABLING || state == AP_ENABLED; }

    enum Step { TURN_ON, TURN_OFF, NONE }

    /**
     * What to do with the hotspot. ours: AutoTether switched it on (kept in Prefs, so it survives the process);
     * tried: a switch-on was already tried since accessory mode began (once per plug-in, never a loop; a user who
     * switches it off while plugged in is not overruled).
     *   wanted, off, not tried yet       -> TURN_ON
     *   not wanted, on, and ours         -> TURN_OFF
     *   everything else (a hotspot the user had on already is never ours, so it is never switched off) -> NONE
     */
    static Step hotspotStep(boolean want, boolean apUp, boolean ours, boolean tried) {
        if (want) return !apUp && !tried ? Step.TURN_ON : Step.NONE;
        return apUp && ours ? Step.TURN_OFF : Step.NONE;
    }

    /**
     * Whether the hotspot counts as AutoTether's after a state change. Becomes ours only when AutoTether starts a
     * switch-on with it off (also through the notification: the user did what AutoTether asked); stops being ours
     * as soon as it is off, by whoever.
     */
    static boolean oursAfter(boolean ours, Step started, boolean apUpNow) {
        if (started == Step.TURN_ON) return true;
        return ours && apUpNow;
    }

    /** The ways tried, in order. 1 (Android's tethering API with "Modify system settings") is not usable: README. */
    static final String WAY_TILE = "the Quick Settings tile", WAY_SETTINGS = "the hotspot settings screen", WAY_NOTIFY = "a notification";

    /**
     * The tile and the settings screen need the accessibility service connected and the screen on (neither can be
     * seen on a dark screen). The settings screen also needs the phone unlocked: Android shows no app's screen over the
     * lock screen. The tile comes first (fastest, and the user stays where they were); the settings screen when the
     * Hotspot tile is not in Quick Settings or did not do it; the notification last.
     */
    static String[] ways(boolean tileServiceOn, boolean screenOn, boolean locked) {
        if (!tileServiceOn || !screenOn) return new String[] {WAY_NOTIFY};
        return locked ? new String[] {WAY_TILE, WAY_NOTIFY} : new String[] {WAY_TILE, WAY_SETTINGS, WAY_NOTIFY};
    }

    /**
     * Is this label the wanted one? Settings writes "Wi-Fi" with a non-breaking hyphen (U+2011) and may use non-breaking
     * spaces: those count as "-" and " "; any case; surrounding spaces ignored. Never true for a missing label.
     */
    static boolean sameLabel(String seen, String wanted) {
        if (seen == null || wanted == null) return false;
        String a = plain(seen), b = plain(wanted);
        return !b.isEmpty() && a.equals(b);
    }

    private static String plain(String s) {
        return s.replace('\u2011', '-').replace('\u2010', '-').replace('\u00a0', ' ').replace('\u202f', ' ')
                .trim().toLowerCase(java.util.Locale.ROOT);
    }

    /** How long to wait for Android to report the hotspot's new state after the tile was tapped. */
    static final long TILE_WAIT_MS = 6_000;

    /**
     * Is this node the hotspot tile? label: SystemUI's own "quick_settings_hotspot_label" in the phone's language
     * ("Hotspot" when unreadable). A tile shows the label as its text, or a content description that starts with it
     * ("Hotspot", "Hotspot, Off", "Hotspot. On"); a longer word that merely starts with it is not the tile.
     */
    static boolean tileMatches(String text, String contentDescription, String label) {
        if (label == null || label.trim().isEmpty()) return false;
        String l = label.trim().toLowerCase(java.util.Locale.ROOT);
        for (String s : new String[] {text, contentDescription}) {
            if (s == null) continue;
            String t = s.trim().toLowerCase(java.util.Locale.ROOT);
            if (t.equals(l)) return true;
            if (t.startsWith(l) && t.length() > l.length()) {
                char c = t.charAt(l.length());
                if (c == ',' || c == '.' || c == ';' || c == ':' || c == '\n') return true;
            }
        }
        return false;
    }

    /**
     * The tile's state as read from its node: TRUE on, FALSE off, null not known. A checkable node (a switch) says
     * it with checked; otherwise its state description, compared with SystemUI's own words for on and off.
     */
    static Boolean tileOn(boolean checkable, boolean checked, String stateDescription, String onWord, String offWord) {
        if (checkable) return checked;
        if (stateDescription == null) return null;
        String s = stateDescription.trim().toLowerCase(java.util.Locale.ROOT);
        if (offWord != null && !offWord.isEmpty() && s.startsWith(offWord.trim().toLowerCase(java.util.Locale.ROOT))) return false;
        if (onWord != null && !onWord.isEmpty() && s.startsWith(onWord.trim().toLowerCase(java.util.Locale.ROOT))) return true;
        return null;
    }

    /**
     * Tap the tile? Only to move it the wanted way: not when the hotspot already is that way, nor when the tile shows
     * that way already (it may be switching). With the tile's state unknown, the hotspot's state decides.
     */
    static boolean shouldTap(boolean wantOn, Boolean tileOn, boolean apUp) {
        if (apUp == wantOn) return false;
        return tileOn == null || tileOn != wantOn;
    }

    /** The phone's own hotspot's name: "AutoTether-" and 6 characters from HMAC(key); null without a valid key. */
    static String ownSsid(String code) {
        String c = Codes.normalize(code);
        if (!Codes.isKey(c)) return null;
        return "AutoTether-" + Codes.hmacHex(c, "autotether/2 wifi name").substring(0, 6).toUpperCase(java.util.Locale.ROOT);
    }

    /** Its WPA2 password: 24 hex characters of HMAC(code) (96 bits); null without a valid key. */
    static String ownPass(String code) {
        String c = Codes.normalize(code);
        if (!Codes.isKey(c)) return null;
        return Codes.hmacHex(c, "autotether/2 wifi password").substring(0, 24);
    }

    /** What to make the link with: the name of the hotspot to open (own) or to join (car); null when there is none. */
    static String target(String mode, String code, String carHotspotSsid) {
        return MODE_CAR.equals(mode) ? carHotspotSsid : ownSsid(code);
    }

    /** How long one join request waits for the hotspot (Android's own dialog is answered within it the first time). */
    static final long JOIN_TIMEOUT_MS = 60_000, JOIN_TIMEOUT_SCREEN_MS = 120_000;
    /** Waits between attempts while still plugged in: 1, 2, 5, then every 10 minutes. */
    private static final long[] RETRY_MS = {60_000, 120_000, 300_000, 600_000};

    /** Join now? Only with the car's Bluetooth connected and the phone in USB accessory mode (Android Auto on a cable). */
    static boolean shouldJoin(boolean enabled, boolean wiredOn, String ssid, boolean carPresent, boolean accessory) {
        return enabled && wiredOn && ssid != null && !ssid.isEmpty() && carPresent && accessory;
    }

    /**
     * The wait before attempt number {@code failures + 1}, or -1 for none. Before the first successful join Android
     * may still have to ask the user, so there are no automatic retries then (a dialog would pop up again and again).
     */
    static long retryDelay(int failures, boolean joinedOnce) {
        if (!joinedOnce || failures < 1) return -1;
        return RETRY_MS[Math.min(failures - 1, RETRY_MS.length - 1)];
    }

    /** The name as typed, trimmed; null when empty or longer than Wi-Fi allows (32 bytes). */
    static String ssid(String typed) {
        if (typed == null) return null;
        String s = typed.trim();
        if (s.isEmpty() || s.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 32) return null;
        return s;
    }

    /** The password: "" for an open hotspot, else WPA2/WPA3 personal (8 to 63 characters); null when not valid. */
    static String password(String typed) {
        if (typed == null || typed.isEmpty()) return "";
        return typed.length() >= 8 && typed.length() <= 63 ? typed : null;
    }

    /** An access point address as Android shows it, lower case; null for none or the redacted 02:00:00:00:00:00. */
    static String bssid(String b) {
        if (b == null) return null;
        String s = b.trim().toLowerCase(java.util.Locale.ROOT);
        if (!s.matches("([0-9a-f]{2}:){5}[0-9a-f]{2}") || s.equals("02:00:00:00:00:00") || s.equals("00:00:00:00:00:00")) return null;
        return s;
    }

    /**
     * Android's USB_STATE broadcast (sticky; extras "connected" and one boolean per USB function): accessory mode is
     * what Android Auto uses on a cable.
     */
    static boolean accessory(boolean connected, boolean accessoryFunction) {
        return connected && accessoryFunction;
    }
}
