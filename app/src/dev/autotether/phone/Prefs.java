package dev.autotether.phone;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** The few things kept between runs. Private to the app; no backup (allowBackup=false). */
final class Prefs {
    private final SharedPreferences p;

    Prefs(Context c) {
        p = c.getSharedPreferences("autotether", Context.MODE_PRIVATE);
        // Once, at the first start of a version with the two boxes in setup step 3: "wireless" is set from what the older
        // prefs say (Wired.wirelessDefault), before anything new is written; a fresh install gets both ticked.
        if (!p.contains("wireless")) {
            boolean fresh = p.getAll().isEmpty();
            boolean w = fresh || Wired.wirelessDefault(p.contains("connChosen") ? p.getBoolean("connChosen", false) : null, p.getBoolean("wired", false), p.getString("code", null) != null || code() != null);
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

    // ------------------------------------------------------------------ several cars: one in use (the values here), the others in CarBook

    /** What belongs to a car and goes with it: text, yes/no, and (the rest) numbers. */
    private static final String[] TEXT = {"carBt", "carBtName", "key", "carSsid", "carBssid", "cable", "hotspotSsid", "hotspotPass"};
    private static final String[] YES_NO = {"wireless", "wired", "repair"};

    private CarBook book() { return new CarBook(othersText()); }

    String othersText() { return p.getString("otherCars", null); }

    /** The cars that are not in use. */
    List<Map<String, String>> otherCars() { return book().list(); }

    private Map<String, String> inUse() {
        Map<String, String> c = new TreeMap<>();
        for (String k : TEXT) if (p.getString(k, null) != null) c.put(k, p.getString(k, null));
        for (String k : YES_NO) if (p.contains(k)) c.put(k, String.valueOf(p.getBoolean(k, false)));
        c.put("keyTime", String.valueOf(codeTime()));
        c.put("assocId", String.valueOf(assocId()));
        return c;
    }

    private void write(CarBook others, Map<String, String> car) {
        SharedPreferences.Editor e = p.edit();
        for (String k : TEXT) if (car.get(k) != null) e.putString(k, car.get(k)); else e.remove(k);
        for (String k : YES_NO) if (car.get(k) != null) e.putBoolean(k, Boolean.parseBoolean(car.get(k))); else e.remove(k);
        long t = 0;
        try { t = Long.parseLong(String.valueOf(car.get("keyTime"))); } catch (NumberFormatException ignored) { }
        e.putLong("keyTime", t).putInt("assocId", CarBook.id(car)).putString("otherCars", others.text()).commit();
    }

    /** Another of the cars becomes the one in use; false when it is not one of them. */
    boolean useCar(int id) {
        CarBook b = book();
        Map<String, String> c = b.take(id);
        if (c == null) return false;
        b.put(inUse());
        write(b, c);
        return true;
    }

    /**
     * A car was chosen on the screen. Known already (its Bluetooth address): it is used again, with its pairing. New: it is
     * added, and used, with nothing but its name; only a car that was never paired makes room for it. Returns the
     * association that is no longer needed, or -1.
     */
    int chooseCar(int id, String address, String name) {
        int was = assocId();
        if (was == -1 || address.equalsIgnoreCase(carBt())) { car(id, address, name); return was == id ? -1 : was; }
        CarBook b = book();
        Map<String, String> c = b.byAddress(address);
        int gone = -1;
        if (c != null) {
            gone = CarBook.id(c);
            b.take(gone);
        } else {
            c = new TreeMap<>();
            c.put("wireless", "true");
            c.put("wired", "true");
            c.put("cable", Words.AUTO);
        }
        c.put("assocId", String.valueOf(id));
        c.put("carBt", address);
        if (name != null) c.put("carBtName", name);
        if (code() != null || gone != -1) b.put(inUse()); else gone = was;
        write(b, c);
        return gone == id ? -1 : gone;
    }

    /** A car made known outside the screen waits with the others. */
    void addCar(int id, String address) {
        CarBook b = book();
        Map<String, String> c = b.byAddress(address);
        if (c == null) { c = new TreeMap<>(); c.put("wireless", "true"); c.put("wired", "true"); c.put("cable", Words.AUTO); c.put("carBt", address); }
        c = new TreeMap<>(c);
        c.put("assocId", String.valueOf(id));
        b.put(c);
        p.edit().putString("otherCars", b.text()).commit();
    }

    /** A car and its pairing go; when it was the one in use, another takes its place. */
    void forgetCar(int id) {
        CarBook b = book();
        if (id == assocId()) {
            List<Map<String, String>> l = b.list();
            if (l.isEmpty()) return;
            write(b, b.take(CarBook.id(l.get(l.size() - 1))));
        } else {
            b.take(id);
            p.edit().putString("otherCars", b.text()).commit();
        }
    }

    /** Is there a car, in use or not, for which the hotspot switch is needed? */
    boolean tileWanted() {
        if (Wired.tileWanted(enabled(), wired(), choice())) return true;
        for (Map<String, String> c : otherCars()) if (Wired.tileWanted(enabled(), !"false".equals(c.get("wired")), Words.choice(c.get("cable")))) return true;
        return false;
    }

    String carSsid() { return p.getString("carSsid", null); }
    String carBssid() { return p.getString("carBssid", null); }
    void carWifi(String ssid, String bssid) { p.edit().putString("carSsid", ssid).putString("carBssid", bssid).commit(); }

    /** Wireless Android Auto ticked (setup step 3): the car's Wi-Fi is looked for while the car is connected. */
    boolean wireless() { return p.getBoolean("wireless", false); }
    void wireless(boolean on) { p.edit().putBoolean("wireless", on).commit(); }

    /** Wired Android Auto ticked (setup step 3; on unless unticked): Cable runs while in USB accessory mode. */
    boolean wired() { return p.getBoolean("wired", true); }
    void wired(boolean on) { p.edit().putBoolean("wired", on).commit(); }

    /** How the car gets its link on the cable: a Words choice (auto, own, hotspot, car). */
    String choice() { return Words.choice(p.getString("cable", null)); }
    void choice(String c) { p.edit().putString("cable", Words.choice(c)).commit(); }

    /**
     * Once, from 1.5.1 or before ("wiredMode"): everything becomes "automatic", except the phone's ordinary hotspot for
     * somebody who had allowed the hotspot switch for it. A car hotspot's name and password entered then are kept.
     */
    void migrateCable(boolean tileAllowed) {
        if (p.contains("cable")) return;
        String old = p.getString("wiredMode", null);
        p.edit().putString("cable", "hotspot".equals(old) && tileAllowed ? Words.HOTSPOT : Words.AUTO).remove("wiredMode").commit();
    }

    /** AutoTether switched the phone's ordinary hotspot on (by the hotspot switch), so it switches it off again. */
    boolean hotspotOurs() { return p.getBoolean("hotspotOurs", false); }
    void hotspotOurs(boolean b) { p.edit().putBoolean("hotspotOurs", b).commit(); }

    /** The phone's ordinary hotspot, as entered once: {name, password ("" for none)}, or null. */
    String[] myHotspot() { return two("mySsid", "myPass"); }
    void myHotspot(String ssid, String pass) { p.edit().putString("mySsid", ssid).putString("myPass", pass).commit(); }

    /** The car's ordinary hotspot, if entered: Android then asks only the first time (its name stays the same). */
    String[] carHotspot() { return two("hotspotSsid", "hotspotPass"); }
    void carHotspot(String ssid, String pass) { p.edit().putString("hotspotSsid", ssid).putString("hotspotPass", pass).remove("hotspotBssid").remove("joinedOnce").commit(); }

    private String[] two(String ssid, String pass) {
        String s = p.getString(ssid, null);
        return s == null ? null : new String[] {s, p.getString(pass, "")};
    }

    /** Tests only: "host:port", a TCP connection to the car app in the place of Bluetooth. */
    String testChannel() { return p.getString("testChannel", null); }

    boolean debug() { return p.getBoolean("debug", false); }
    void debug(boolean on) { p.edit().putBoolean("debug", on).commit(); }

    String lastSession() { return p.getString("lastSession", null); }
    void lastSession(String s) { p.edit().putString("lastSession", s).commit(); }

    String lastProblem() { return p.getString("lastProblem", null); }
    void lastProblem(String s) { p.edit().putString("lastProblem", s).commit(); }
}
