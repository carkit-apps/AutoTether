package dev.autotether.phone;

/**
 * Small rules around Android Auto on the cable (plain Java, desk-tested): when a session is a cable session, the hotspot
 * switch, and what a Wi-Fi name and password may be. How the car gets its link is Plan.
 */
final class Wired {
    private Wired() { }

    // ------------------------------------------------------------------ wireless and wired, both allowed at once

    /**
     * Setup step 3 lets the user tick wireless and wired Android Auto, one or both. Each session follows how Android
     * Auto is really connected: with wired ticked and the phone in USB accessory mode it is a wired session (Plan
     * runs, the car's Wi-Fi is not looked for by itself); otherwise, with wireless ticked, a wireless one (the car's Wi-Fi).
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
     * Is the hotspot switch (the accessibility service) needed at all? Only with AutoTether on, wired Android Auto
     * ticked and the phone's ordinary hotspot chosen; otherwise it switches itself off (HotspotTileService).
     */
    static boolean tileWanted(boolean enabled, boolean wiredOn, String choice) {
        return enabled && wiredOn && Words.HOTSPOT.equals(choice);
    }

    // ------------------------------------------------------------------ the phone's ordinary hotspot

    /** WifiManager.WIFI_AP_STATE_* (hidden): 10 disabling, 11 disabled, 12 enabling, 13 enabled, 14 failed. */
    static final int AP_DISABLING = 10, AP_DISABLED = 11, AP_ENABLING = 12, AP_ENABLED = 13, AP_FAILED = 14;

    /** On or coming on; -1 (not known) counts as off. */
    static boolean apUp(int state) { return state == AP_ENABLING || state == AP_ENABLED; }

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
