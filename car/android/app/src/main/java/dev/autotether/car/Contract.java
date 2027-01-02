package dev.autotether.car;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.Map;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * The phone app's car-side contract (..\..\README.md, "Car-side contract"), with no Android in it: the pairing key,
 * the phone's announce, hello and login, all checked with HMAC-SHA256 keyed by the key; pairing with six digits (Pake)
 * gives the key. Nothing that depends on the key is sent to a phone that has not first proven it has the same key.
 */
public final class Contract {
    private Contract() { }

    public static final int PROXY_PORT = 29080, ANNOUNCE_PORT = 29081;
    /** The SOCKS5 / HTTP proxy user name; the password is the key. */
    public static final String USER = "autotether";
    /** The hello's protocol: 2 since pairing with six digits (phone app 1.5.0, car app 0.5.0). */
    public static final int PROTO = 2;

    /** A pairing key (64 hex characters, as pairing gives it) trimmed and in lower case, or null if it is not one. */
    public static String normalize(String key) {
        if (key == null) return null;
        String k = key.trim().toLowerCase(Locale.US);
        return k.matches("[0-9a-f]{64}") ? k : null;
    }

    public static byte[] hmac(byte[] key, byte[] message) {
        try {
            Mac m = Mac.getInstance("HmacSHA256");
            m.init(new SecretKeySpec(key, "HmacSHA256"));
            return m.doFinal(message);
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    public static String hex(byte[] b) {
        StringBuilder s = new StringBuilder(b.length * 2);
        for (byte x : b) s.append(Character.forDigit((x >> 4) & 15, 16)).append(Character.forDigit(x & 15, 16));
        return s.toString();
    }

    public static String hmacHex(String code, String message) {
        return hex(hmac(code.getBytes(StandardCharsets.US_ASCII), message.getBytes(StandardCharsets.UTF_8)));
    }

    static boolean same(String a, String b) {
        return a != null && b != null && MessageDigest.isEqual(a.toLowerCase(Locale.US).getBytes(StandardCharsets.US_ASCII), b.toLowerCase(Locale.US).getBytes(StandardCharsets.US_ASCII));
    }

    /** A phone's address and port, and the key with which it proved which paired phone it is (null: not asked). */
    public static final class Phone {
        public final String ip, key;
        public final int port;
        public Phone(String ip, int port) { this(ip, port, null); }
        public Phone(String ip, int port, String key) { this.ip = ip; this.port = port; this.key = key; }
        @Override public String toString() { return ip + ":" + port; }
        @Override public boolean equals(Object o) { return o instanceof Phone && o.toString().equals(toString()) && java.util.Objects.equals(((Phone) o).key, key); }
        @Override public int hashCode() { return toString().hashCode(); }
    }

    /**
     * An announce datagram ("autotether/2 announce <phone-ip> <port> <unix-ms> <mac>") from source address from: the
     * phone, or null when the mac is wrong, the address is not the source, or the line is not one.
     */
    public static Phone announce(String payload, String from, java.util.List<String> keys) {
        for (String key : keys) {
            Phone p = announce(payload, from, key);
            if (p != null) return p;
        }
        return null;
    }

    public static Phone announce(String payload, String from, String code) {
        if (payload == null || code == null) return null;
        String line = payload.trim();
        String[] p = line.split(" ");
        if (p.length != 6 || !"autotether/2".equals(p[0]) || !"announce".equals(p[1])) return null;
        int cut = line.lastIndexOf(' ');
        if (!same(hmacHex(code, line.substring(0, cut)), p[5])) return null;
        if (from == null || !from.equals(p[2])) return null;
        try {
            int port = Integer.parseInt(p[3]);
            Long.parseLong(p[4]);
            return port > 0 && port < 65536 ? new Phone(p[2], port, code) : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    public static String helloPath(String cn) { return "/autotether/hello?cn=" + cn; }

    public static String loginPath(String code, String cn, String sn) {
        return "/autotether/login?cn=" + cn + "&sn=" + sn + "&mac=" + hmacHex(code, "autotether/2 car " + sn + " " + cn);
    }

    /** A hello's answer as read. */
    public static final class Hello {
        public boolean ok, paired, internet, loggedIn, pairing, older;
        public String sn, key, why = "";
    }

    /**
     * The hello's JSON body for the car's cn: checks app, proto and the phone's proof (ok). Without a key (code null) it
     * is only read: whether the phone has pairing open, for pairing.
     */
    public static Hello hello(String body, String code, String cn) {
        return hello(body, code == null ? java.util.Collections.<String>emptyList() : java.util.Collections.singletonList(code), cn);
    }

    /** With several paired phones: key then says which of them answered. */
    public static Hello hello(String body, java.util.List<String> keys, String cn) {
        Hello h = new Hello();
        Map<String, Object> m = Json.parse(body);
        if (m == null || !"autotether".equals(Json.str(m, "app"))) { h.why = "not a AutoTether answer"; return h; }
        long proto = Json.num(m, "proto", 0);
        if (proto < PROTO) { h.older = true; h.why = "the phone app is older than 1.5.0: update it, then pair again"; return h; }
        if (proto != PROTO) { h.why = "the phone app speaks a newer protocol: update this app"; return h; }
        Boolean pairing = Json.bool(m, "pairing");
        h.pairing = pairing != null && pairing;
        Boolean paired = Json.bool(m, "paired");
        h.paired = paired != null && paired;
        Boolean internet = Json.bool(m, "internet");
        h.internet = internet != null && internet;
        Boolean in = Json.bool(m, "loggedIn");
        h.loggedIn = in != null && in;
        if (keys.isEmpty()) { h.why = "no key here yet"; return h; }
        if (!h.paired) { h.why = "the phone is not paired yet"; return h; }
        String sn = Json.str(m, "sn"), proof = Json.str(m, "proof");
        if (sn == null || !sn.matches("[0-9a-f]{32}") || proof == null) { h.why = "no proof in the answer"; return h; }
        for (String key : keys) if (same(hmacHex(key, "autotether/2 phone " + cn + " " + sn), proof)) h.key = key;
        if (h.key == null) { h.why = "the phone's proof is wrong (paired with another car, or forgotten here?)"; return h; }
        h.sn = sn;
        h.ok = true;
        return h;
    }

    /** Pairing (README, "Pairing"): the first message, this car's share. */
    public static String pairStartPath(String share) { return "/autotether/pair?share=" + share; }

    /** The second: this car's confirmation for the phone's run id. */
    public static String pairFinishPath(String id, String confirm) { return "/autotether/pair?id=" + id + "&confirm=" + confirm; }

    /** The phone's answer to the first message: {id, share, confirm}, or null. */
    public static String[] pairAnswer(String body) {
        Map<String, Object> m = Json.parse(body);
        if (m == null) return null;
        String id = Json.str(m, "id"), share = Json.str(m, "share"), confirm = Json.str(m, "confirm");
        if (id == null || !id.matches("[0-9a-f]{32}") || share == null || confirm == null || !confirm.matches("[0-9a-f]{64}")) return null;
        return new String[] {id, share, confirm};
    }

    /** The HTTP status code of a raw answer, or -1. */
    public static int status(String raw) {
        if (raw == null || !raw.startsWith("HTTP/1.")) return -1;
        try { return Integer.parseInt(raw.substring(9, 12)); } catch (RuntimeException e) { return -1; }
    }

    /** The body of a raw HTTP answer ("" when none). */
    public static String body(String raw) {
        if (raw == null) return "";
        int i = raw.indexOf("\r\n\r\n");
        return i < 0 ? "" : raw.substring(i + 4);
    }
}
