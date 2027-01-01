package dev.autotether.phone;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * One message between the two apps: a kind and a few named texts, written as "t=kind&name=value" with everything but
 * letters, digits, "-", "_" and "." as %XX of its UTF-8. Plain Java. The same file is in both apps (only the package
 * differs; the desk tests compare them).
 */
public final class Msg {
    private final Map<String, String> m = new LinkedHashMap<>();

    private Msg() { }

    public Msg(String kind) { m.put("t", kind); }

    public String kind() { return m.get("t"); }

    public Msg put(String name, String value) {
        if (value == null) m.remove(name); else m.put(name, value);
        return this;
    }

    public Msg put(String name, boolean value) { return put(name, value ? "1" : "0"); }

    public Msg put(String name, long value) { return put(name, Long.toString(value)); }

    public String get(String name) { return m.get(name); }

    public String get(String name, String otherwise) { String v = m.get(name); return v == null ? otherwise : v; }

    public boolean is(String name) { return "1".equals(m.get(name)); }

    public int num(String name, int otherwise) {
        try { return Integer.parseInt(m.get(name)); } catch (NumberFormatException e) { return otherwise; }
    }

    @Override public boolean equals(Object o) { return o instanceof Msg && ((Msg) o).m.equals(m); }
    @Override public int hashCode() { return m.hashCode(); }

    public String encode() {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : m.entrySet()) {
            if (sb.length() > 0) sb.append('&');
            escape(sb, e.getKey());
            sb.append('=');
            escape(sb, e.getValue());
        }
        return sb.toString();
    }

    /** The message, or null when the text is not one. */
    public static Msg parse(String text) {
        if (text == null || text.isEmpty()) return null;
        Msg r = new Msg();
        for (String part : text.split("&", -1)) {
            int eq = part.indexOf('=');
            if (eq < 1 || r.m.size() >= 64) return null;
            String k = unescape(part.substring(0, eq)), v = unescape(part.substring(eq + 1));
            if (k == null || v == null || r.m.put(k, v) != null) return null;
        }
        return r.kind() == null ? null : r;
    }

    private static void escape(StringBuilder sb, String s) {
        for (byte b : s.getBytes(StandardCharsets.UTF_8)) {
            int c = b & 0xff;
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '-' || c == '_' || c == '.') sb.append((char) c);
            else sb.append('%').append(Character.forDigit(c >> 4, 16)).append(Character.forDigit(c & 15, 16));
        }
    }

    private static String unescape(String s) {
        java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != '%') { if (c > 126 || c < 33) return null; b.write(c); continue; }
            if (i + 2 >= s.length()) return null;
            int h = Character.digit(s.charAt(i + 1), 16), l = Character.digit(s.charAt(i + 2), 16);
            if (h < 0 || l < 0) return null;
            b.write(h << 4 | l);
            i += 2;
        }
        return new String(b.toByteArray(), StandardCharsets.UTF_8);
    }

    /** For the log: the kind and the names, never the values (one of them is a Wi-Fi password). */
    @Override public String toString() { return kind() + m.keySet(); }
}
