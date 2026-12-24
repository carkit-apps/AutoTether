package dev.autotether.phone;

import android.content.Context;
import android.content.SharedPreferences;

/** The few things kept between runs. Private to the app; no backup (allowBackup=false). */
final class Prefs {
    private final SharedPreferences p;

    Prefs(Context c) {
        p = c.getSharedPreferences("autotether", Context.MODE_PRIVATE);
        // Once, at the first start of a version with the two boxes in setup step 3: "wireless" is set from what the older
        // prefs say (Wired.wirelessDefault), before anything new is written; a fresh install gets "not ticked".
        if (!p.contains("wireless")) {
            boolean w = Wired.wirelessDefault(p.contains("connChosen") ? p.getBoolean("connChosen", false) : null, wired(), p.getString("code", null) != null || code() != null);
            p.edit().putBoolean("wireless", w).remove("connChosen").commit();
        }
        // Once, from 1.4.0 or before: the 20-character pairing code ("code") no longer works (pairing is six digits and a
        // key now): it is dropped, and the screen says once to pair again ("repair") until a pairing is done.
        if (p.contains("code")) {
            boolean had = p.getString("code", null) != null;
            p.edit().remove("code").remove("codeTime").putBoolean("repair", had).commit();
        }
    }

    boolean enabled() { return p.getBoolean("enabled", true); }
    void enabled(boolean on) { p.edit().putBoolean("enabled", on).commit(); }

    /** The pairing key (Codes), or null when not paired. */
    String code() { return p.getString("key", null); }
    long codeTime() { return p.getLong("keyTime", 0); }
    void code(String key) { p.edit().putString("key", key).putLong("keyTime", System.currentTimeMillis()).remove("repair").commit(); }
    /** Paired with a 20-character code before 1.5.0: to be paired again (said once on the screen until done). */
    boolean repair() { return p.getBoolean("repair", false); }

    /** The pairing window (Auth), kept across a restart of the process: the six digits, until when, tries left. */
    String pairDigits() { return p.getString("pairDigits", null); }
    long pairUntil() { return p.getLong("pairUntil", 0); }
    int pairTries() { return p.getInt("pairTries", 0); }
    void pairing(String digits, long until, int tries) {
        if (digits == null) p.edit().remove("pairDigits").remove("pairUntil").remove("pairTries").commit();
        else p.edit().putString("pairDigits", digits).putLong("pairUntil", until).putInt("pairTries", tries).commit();
    }

    int assocId() { return p.getInt("assocId", -1); }
    String carBt() { return p.getString("carBt", null); }
    String carBtName() { return p.getString("carBtName", null); }
    void car(int assocId, String address, String name) {
        p.edit().putInt("assocId", assocId).putString("carBt", address).putString("carBtName", name).commit();
    }

    String carSsid() { return p.getString("carSsid", null); }
    String carBssid() { return p.getString("carBssid", null); }
    void carWifi(String ssid, String bssid) { p.edit().putString("carSsid", ssid).putString("carBssid", bssid).commit(); }

    /** Wireless Android Auto ticked (setup step 3): the car's Wi-Fi is looked for while the car is connected. */
    boolean wireless() { return p.getBoolean("wireless", false); }
    void wireless(boolean on) { p.edit().putBoolean("wireless", on).commit(); }

    /** Wired Android Auto ticked (setup step 3; off by default): the wired way runs while in USB accessory mode. */
    boolean wired() { return p.getBoolean("wired", false); }
    void wired(boolean on) { p.edit().putBoolean("wired", on).commit(); }
    /** The wired way (one of three): Wired.MODE_PHONE_HOTSPOT (the default), MODE_OWN or MODE_CAR. */
    String wiredMode() { return Wired.mode(p.getString("wiredMode", null)); }
    /** Wired.MODE_PHONE_HOTSPOT: AutoTether switched the phone's hotspot on, so it may switch it off (and nothing else). */
    boolean hotspotOurs() { return p.getBoolean("hotspotOurs", false); }
    void hotspotOurs(boolean b) { p.edit().putBoolean("hotspotOurs", b).commit(); }
    void wiredMode(String m) { p.edit().putString("wiredMode", m).commit(); }
    String hotspotSsid() { return p.getString("hotspotSsid", null); }
    String hotspotPass() { return p.getString("hotspotPass", null); }
    String hotspotBssid() { return p.getString("hotspotBssid", null); }
    void hotspot(String ssid, String pass) {
        p.edit().putString("hotspotSsid", ssid).putString("hotspotPass", pass).remove("hotspotBssid").remove("joinedOnce").commit();
    }
    void hotspotBssid(String b) { p.edit().putString("hotspotBssid", b).commit(); }
    /** True once the hotspot was joined: Android has the user's approval, so a retry shows no dialog. */
    boolean joinedOnce() { return p.getBoolean("joinedOnce", false); }
    void joinedOnce(boolean b) { p.edit().putBoolean("joinedOnce", b).commit(); }

    boolean debug() { return p.getBoolean("debug", false); }
    void debug(boolean on) { p.edit().putBoolean("debug", on).commit(); }

    String lastSession() { return p.getString("lastSession", null); }
    void lastSession(String s) { p.edit().putString("lastSession", s).commit(); }

    String lastProblem() { return p.getString("lastProblem", null); }
    void lastProblem(String s) { p.edit().putString("lastProblem", s).commit(); }
}
