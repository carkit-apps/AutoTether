package dev.autotether.phone;

import java.net.URLDecoder;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The cars this phone is paired with (plain Java, desk-tested). One is in use: its values are the ordinary ones of Prefs.
 * The others wait here, each with everything that belongs to a car: its Bluetooth, its pairing key, its Wi-Fi, how it runs
 * Android Auto. Which one is in use is never guessed: it is the one whose Bluetooth is connected. Kept as text, a line per car.
 */
public final class CarBook {
    private final List<Map<String, String>> cars = new ArrayList<>();

    public CarBook(String text) {
        if (text == null) return;
        for (String line : text.split("\n")) {
            Map<String, String> car = new TreeMap<>();
            try {
                for (String kv : line.split("&")) {
                    int eq = kv.indexOf('=');
                    if (eq > 0) car.put(kv.substring(0, eq), URLDecoder.decode(kv.substring(eq + 1), "UTF-8"));
                }
            } catch (java.io.UnsupportedEncodingException | IllegalArgumentException e) { continue; }
            if (id(car) != -1) cars.add(car);
        }
    }

    public String text() {
        StringBuilder s = new StringBuilder();
        for (Map<String, String> car : cars) {
            String sep = "";
            for (Map.Entry<String, String> e : car.entrySet()) {
                try { s.append(sep).append(e.getKey()).append('=').append(URLEncoder.encode(e.getValue(), "UTF-8")); } catch (java.io.UnsupportedEncodingException x) { throw new IllegalStateException(x); }
                sep = "&";
            }
            s.append('\n');
        }
        return s.toString();
    }

    public List<Map<String, String>> list() { return new ArrayList<>(cars); }

    public static int id(Map<String, String> car) {
        try { return Integer.parseInt(String.valueOf(car.get("assocId"))); } catch (NumberFormatException e) { return -1; }
    }

    public Map<String, String> find(int id) {
        for (Map<String, String> c : cars) if (id != -1 && id(c) == id) return c;
        return null;
    }

    public Map<String, String> byAddress(String address) {
        for (Map<String, String> c : cars) if (address != null && address.equalsIgnoreCase(c.get("carBt"))) return c;
        return null;
    }

    /** Puts a car aside (one with the same id or Bluetooth address is replaced). */
    public void put(Map<String, String> car) {
        if (id(car) == -1) return;
        cars.removeIf(c -> id(c) == id(car) || (car.get("carBt") != null && car.get("carBt").equalsIgnoreCase(c.get("carBt"))));
        cars.add(new TreeMap<>(car));
    }

    /** Takes a car out, to be the one in use; null when it is not here. */
    public Map<String, String> take(int id) {
        Map<String, String> c = find(id);
        if (c != null) cars.remove(c);
        return c;
    }

    /**
     * The car to use now. present: the cars whose Bluetooth is connected, the latest one last. The one in use stays while it
     * is here, and while busy (a session runs, or pairing is open: that pairing is for the car on the screen).
     */
    public int pick(int inUse, Collection<Integer> present, boolean busy) {
        if (busy || present.contains(inUse)) return inUse;
        int to = inUse;
        for (int id : present) if (find(id) != null) to = id;
        return to;
    }
}
