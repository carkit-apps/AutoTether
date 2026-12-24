package dev.autotether.car;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * The settings, in the app's private storage ("settings"): on (default off), kind ("system" or "vpn", default
 * "vpn": it needs no ADB), key (what pairing with the phone gave, Contract.normalize; "" = none; until 0.4.0 a 20-character
 * "code" typed in, dropped by 0.5.0, which then says once to pair again: "repair"). Written by the app itself: lastSet (the
 * http_proxy value it last set, so that one of its own left by a crash is recognised and cleared). Tests only:
 * testPhone ("ip:port", tried before the probe), testHotspot ("<own ip>/<prefix>": a pretend hotspot, for an
 * emulator, which has none), testLan (the same: a pretend Wi-Fi this car is a client of, for pairing; the test
 * emulator's own Wi-Fi does not stay connected).
 */
public final class Prefs {
    private final SharedPreferences p;

    public Prefs(Context context) {
        p = context.getApplicationContext().getSharedPreferences("settings", Context.MODE_PRIVATE);
        if (p.contains("code")) {         // 0.4.0 or before: the old code no longer works; pairing is six digits now
            boolean had = !p.getString("code", "").isEmpty();
            p.edit().remove("code").putBoolean("repair", had).commit();
        }
    }

    public boolean on() { return p.getBoolean("on", false); }
    public void setOn(boolean on) { p.edit().putBoolean("on", on).commit(); }

    public String kind() { return LinkRules.SYSTEM.equals(p.getString("kind", LinkRules.VPN)) ? LinkRules.SYSTEM : LinkRules.VPN; }
    public void setKind(String kind) { p.edit().putString("kind", LinkRules.SYSTEM.equals(kind) ? LinkRules.SYSTEM : LinkRules.VPN).commit(); }

    /** The pairing key, or null when not paired. (Called code() as the 20-character code was until 0.4.0.) */
    public String code() { return Contract.normalize(p.getString("key", "")); }

    /** When the pairing was made (ms), 0 if never. */
    public long pairedAt() { return p.getLong("keyTime", 0); }

    /** Stores a key (normalised); false (nothing stored) when it is not one. "" clears it (forgets the pairing). */
    public boolean setCode(String key) {
        if (key == null || key.trim().isEmpty()) { p.edit().putString("key", "").remove("keyTime").commit(); return true; }
        String n = Contract.normalize(key);
        if (n == null) return false;
        p.edit().putString("key", n).putLong("keyTime", System.currentTimeMillis()).remove("repair").commit();
        return true;
    }

    /** Paired with a 20-character code before 0.5.0: to be paired again (said on the screen until done). */
    public boolean repair() { return p.getBoolean("repair", false); }

    public String lastSet() { return p.getString("lastSet", ""); }
    public void setLastSet(String v) { p.edit().putString("lastSet", v == null ? "" : v).commit(); }

    /** Wireless Android Auto ticked (setup step 3; on by default, as in 0.2.0, which always used the car's hotspot). */
    public boolean wireless() { return p.getBoolean("wireless", true); }
    public void setWireless(boolean on) { p.edit().putBoolean("wireless", on).commit(); }

    /** Wired Android Auto ticked (off by default; 0.2.0's "hotspotOn" or "phoneWifiOn" count as ticked). */
    public boolean wired() {
        return p.contains("wired") ? p.getBoolean("wired", false) : Ways.wiredDefault(p.getBoolean("phoneWifiOn", false), p.getBoolean("hotspotOn", false));
    }
    public void setWired(boolean on) { p.edit().putBoolean("wired", on).commit(); }

    /**
     * The wired way: Ways.PHONE (join the phone's hotspot, the default), Ways.PRIVATE (the phone's private hotspot, under
     * "Advanced") or Ways.CAR (this car's own hotspot). Kept under "way" since 0.4.0; before that from what 0.3.0 or
     * 0.2.0 stored (Ways.migrate: a private hotspot chosen then stays chosen).
     */
    public String wiredWay() {
        String s = p.getString("way", null);
        if (s != null) return Ways.way(s);
        return Ways.migrate(p.getString("wiredWay", null), p.getBoolean("hotspotOn", false), p.getBoolean("phoneWifiOn", false));
    }
    public void setWiredWay(String way) { p.edit().putString("way", Ways.way(way)).commit(); }
    /** Tests only: as 0.3.0 left it (its "wiredWay", no "way"). */
    public void setLegacyWiredWay(String v) { p.edit().remove("way").putString("wiredWay", v).commit(); }

    /** Wired, this car's own hotspot: turn it on (needs "Modify system settings"). */
    public boolean hotspotOn() { return Ways.turnOwnHotspotOn(wired(), wiredWay()); }

    /** Wired, the phone's private hotspot: keep it as a saved Wi-Fi, so this car joins it. */
    public boolean privateOn() { return Ways.keepPrivateWifi(wired(), wiredWay()); }

    /** Wired, either of the phone's hotspots: this car as its Wi-Fi client is the link. */
    public boolean phoneHotspotOn() { return Ways.usePhoneHotspot(wired(), wiredWay()); }

    /** Steps 1 and 2 (the pairing code, VPN or proxy) are needed for the ways ticked. */
    public boolean needsCode() { return Ways.needsCode(wireless(), wired(), wiredWay()); }
    /** The saved Wi-Fi this app added for it: Android's network id (-1 = none) and the name it was added with. */
    public int phoneWifiId() { return p.getInt("phoneWifiId", -1); }
    public String phoneWifiSsid() { return p.getString("phoneWifiSsid", ""); }
    public void setPhoneWifi(int id, String ssid) { p.edit().putInt("phoneWifiId", id).putString("phoneWifiSsid", ssid == null ? "" : ssid).commit(); }

    public String testPhone() { return p.getString("testPhone", ""); }
    public String testHotspot() { return p.getString("testHotspot", ""); }
    public String testLan() { return p.getString("testLan", ""); }
    public void setTest(String key, String value) { p.edit().putString(key, value == null ? "" : value).commit(); }
}
