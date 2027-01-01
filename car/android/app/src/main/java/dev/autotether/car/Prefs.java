package dev.autotether.car;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * The settings, in the app's private storage ("settings"): on (default off), kind ("system" or "vpn", default
 * "vpn": it needs no ADB), phones (the phones it is paired with, PhoneBook; until 0.6.2 a single "key", taken over;
 * until 0.4.0 a 20-character "code" typed in, dropped by 0.5.0, which then says once to pair again: "repair"). Written by the app itself: lastSet (the
 * http_proxy value it last set, so that one of its own left by a crash is recognised and cleared). Tests only:
 * testPhone ("ip:port", tried before the probe), testHotspot ("<own ip>/<prefix>": a pretend hotspot, for an
 * emulator, which has none), testLan (the same: a pretend Wi-Fi this car is a client of, for pairing; the test
 * emulator's own Wi-Fi does not stay connected), testChannel (a TCP port on 127.0.0.1 in the place of Bluetooth).
 */
public final class Prefs {
    private static final Object BOOK = new Object();
    private final SharedPreferences p;

    public Prefs(Context context) {
        p = context.getApplicationContext().getSharedPreferences("settings", Context.MODE_PRIVATE);
        if (p.contains("code")) {         // 0.4.0 or before: the old code no longer works; pairing is six digits now
            boolean had = !p.getString("code", "").isEmpty();
            p.edit().remove("code").putBoolean("repair", had).commit();
        }
        if (p.contains("key")) synchronized (BOOK) {          // 0.6.2 or before: one phone; it stays paired
            if (p.contains("key")) {
                PhoneBook b = book();
                b.add(p.getString("key", ""), p.getLong("keyTime", 0), null, null);
                p.edit().putString("phones", b.text()).remove("key").remove("keyTime").commit();
            }
        }
    }

    public boolean on() { return p.getBoolean("on", false); }
    public void setOn(boolean on) { p.edit().putBoolean("on", on).commit(); }

    public String kind() { return LinkRules.SYSTEM.equals(p.getString("kind", LinkRules.VPN)) ? LinkRules.SYSTEM : LinkRules.VPN; }
    public void setKind(String kind) { p.edit().putString("kind", LinkRules.SYSTEM.equals(kind) ? LinkRules.SYSTEM : LinkRules.VPN).commit(); }

    private PhoneBook book() { return new PhoneBook(p.getString("phones", "")); }

    /** The paired phones, in the order they were paired. */
    public java.util.List<PhoneBook.Entry> phones() { return book().list(); }
    public java.util.List<String> keys() { return book().keys(); }
    public boolean paired() { return !keys().isEmpty(); }

    /** A phone paired now; the others stay. address, name: its Bluetooth ones, or null. */
    public boolean addPhone(String key, String address, String name) {
        synchronized (BOOK) {
            PhoneBook b = book();
            if (!b.add(key, System.currentTimeMillis(), address, name)) return false;
            return p.edit().putString("phones", b.text()).remove("repair").commit();
        }
    }

    /** The phone with this key has just proven itself. */
    public void metPhone(String key, String address, String name) {
        synchronized (BOOK) {
            PhoneBook b = book();
            if (b.met(key, System.currentTimeMillis(), address, name)) p.edit().putString("phones", b.text()).commit();
        }
    }

    public void forgetPhone(String key) {
        synchronized (BOOK) {
            PhoneBook b = book();
            if (b.remove(key)) p.edit().putString("phones", b.text()).commit();
        }
    }

    /** Over ADB, for the tests: this key alone ("" = none); false (nothing stored) when it is not one. */
    public boolean setCode(String key) {
        synchronized (BOOK) {
            PhoneBook b = new PhoneBook("");
            if (key != null && !key.trim().isEmpty() && !b.add(key, System.currentTimeMillis(), null, null)) return false;
            return p.edit().putString("phones", b.text()).commit();
        }
    }

    /** Paired with a 20-character code before 0.5.0: to be paired again (said on the screen until done). */
    public boolean repair() { return p.getBoolean("repair", false); }

    public String lastSet() { return p.getString("lastSet", ""); }
    public void setLastSet(String v) { p.edit().putString("lastSet", v == null ? "" : v).commit(); }

    /** Wireless Android Auto ticked (setup step 3; on by default): this car's hotspot, once it is up, is where the phone is. */
    public boolean wireless() { return p.getBoolean("wireless", true); }
    public void setWireless(boolean on) { p.edit().putBoolean("wireless", on).commit(); }

    /** Wired Android Auto ticked (on by default): the phone may call over Bluetooth and make the link with this car. */
    public boolean wired() { return p.getBoolean("wired", true); }
    public void setWired(boolean on) { p.edit().putBoolean("wired", on).commit(); }

    /** Whose hotspot with the cable (a Words choice). The phone keeps it; this is the last this car heard or chose. */
    public String choice() { return Words.choice(p.getString("cable", null)); }
    public void setChoice(String c) { p.edit().putString("cable", Words.choice(c)).commit(); }

    /** The saved Wi-Fi this app added for the phone's one-off hotspot: Android's network id (-1 = none) and its name. */
    public int phoneWifiId() { return p.getInt("phoneWifiId", -1); }
    public String phoneWifiSsid() { return p.getString("phoneWifiSsid", ""); }
    public void setPhoneWifi(int id, String ssid) { p.edit().putInt("phoneWifiId", id).putString("phoneWifiSsid", ssid == null ? "" : ssid).commit(); }

    public String testPhone() { return p.getString("testPhone", ""); }
    public String testHotspot() { return p.getString("testHotspot", ""); }
    public String testLan() { return p.getString("testLan", ""); }
    public String testChannel() { return p.getString("testChannel", ""); }
    public void setTest(String key, String value) { p.edit().putString(key, value == null ? "" : value).commit(); }
}
