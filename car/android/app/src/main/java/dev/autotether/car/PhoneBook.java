package dev.autotether.car;

import java.util.ArrayList;
import java.util.List;

/**
 * The phones this car is paired with (plain Java, desk-tested): each with the key its pairing gave, when it was paired
 * and last used, and, once it has called over Bluetooth, its Bluetooth address and name. Which of them is here is never
 * guessed: a phone proves with its key which one it is. Kept as text, a line per phone.
 */
public final class PhoneBook {
    /** More than a family needs; the one not used for the longest time makes room. */
    public static final int MAX = 8;
    private static final long SEEN_STEP_MS = 3_600_000;

    public static final class Entry {
        public final String key;
        public final long pairedAt;
        public long seenAt;
        /** "" while not known (paired over Wi-Fi, or with a version that did not keep it). */
        public String address = "", name = "";
        Entry(String key, long pairedAt) { this.key = key; this.pairedAt = pairedAt; this.seenAt = pairedAt; }
    }

    private final List<Entry> phones = new ArrayList<>();

    public PhoneBook(String text) {
        if (text == null) return;
        for (String line : text.split("\n")) {
            String[] p = line.split("\t", -1);
            String key = p.length < 5 ? null : Contract.normalize(p[0]);
            if (key == null || find(key) != null) continue;
            try {
                Entry e = new Entry(key, Long.parseLong(p[1]));
                e.seenAt = Long.parseLong(p[2]);
                e.address = p[3];
                e.name = p[4];
                phones.add(e);
            } catch (NumberFormatException ignored) { }
        }
    }

    public String text() {
        StringBuilder s = new StringBuilder();
        for (Entry e : phones) s.append(e.key).append('\t').append(e.pairedAt).append('\t').append(e.seenAt).append('\t').append(e.address).append('\t').append(e.name).append('\n');
        return s.toString();
    }

    public List<Entry> list() { return new ArrayList<>(phones); }

    public List<String> keys() {
        List<String> out = new ArrayList<>();
        for (Entry e : phones) out.add(e.key);
        return out;
    }

    public Entry find(String key) {
        for (Entry e : phones) if (e.key.equals(key)) return e;
        return null;
    }

    /** A new pairing. The others stay; only the same phone's earlier pairing goes (the same Bluetooth address). False: not a key. */
    public boolean add(String key, long now, String address, String name) {
        String k = Contract.normalize(key);
        if (k == null) return false;
        remove(k);
        Entry e = new Entry(k, now);
        phones.add(e);
        know(e, address, name);
        while (phones.size() > MAX) {
            Entry oldest = null;
            for (Entry x : phones) if (x != e && (oldest == null || x.seenAt < oldest.seenAt)) oldest = x;
            phones.remove(oldest);
        }
        return true;
    }

    /** The phone with this key is here (address, name: as Bluetooth says, or null). True when there is something to store. */
    public boolean met(String key, long now, String address, String name) {
        Entry e = find(key);
        if (e == null) return false;
        boolean changed = know(e, address, name);
        if (Math.abs(now - e.seenAt) >= SEEN_STEP_MS) { e.seenAt = now; changed = true; }
        return changed;
    }

    public boolean remove(String key) {
        Entry e = find(key);
        return e != null && phones.remove(e);
    }

    private boolean know(Entry e, String address, String name) {
        boolean changed = false;
        String a = clean(address), n = clean(name);
        if (!a.isEmpty()) {
            changed = phones.removeIf(x -> x != e && x.address.equalsIgnoreCase(a));
            if (!a.equals(e.address)) { e.address = a; changed = true; }
        }
        if (!n.isEmpty() && !n.equals(e.name)) { e.name = n; changed = true; }
        return changed;
    }

    private static String clean(String s) { return s == null ? "" : s.replaceAll("\\p{Cntrl}", " ").trim(); }
}
