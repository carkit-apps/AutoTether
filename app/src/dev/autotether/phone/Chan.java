package dev.autotether.phone;

import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * One connection between the two apps: over Bluetooth (RFCOMM) in the car, over TCP in the tests. Plain Java. The same
 * file is in both apps (only the package differs; the desk tests compare them).
 *
 * That the two devices are paired in Android's Bluetooth settings proves nothing here: each app first proves that it
 * has the pairing key (made with the six digits, Pake). Until both have, nothing but the messages below is taken or sent;
 * afterwards every message is encrypted (AES-256-GCM) with keys made from the pairing key and both nonces.
 *
 *   frame     2 bytes length, 1 byte kind (0 plain, 1 encrypted), the bytes
 *   both      hello  ch=1, role, v (the app's version), n (32 hex, random), paired, pairing (the phone: six digits shown)
 *   phone     proof  mac = HMAC(key, "autotether/2 bt phone " + car's n + " " + phone's n)
 *   car       proof  mac = HMAC(key, "autotether/2 bt car " + phone's n + " " + car's n)
 *   keys      HMAC(key, "autotether/2 bt key phone " ... ) for what the phone sends, "... car " for what the car sends;
 *             the nonce of each message is its number (each connection has keys of its own, so none is used twice).
 *
 * With pairing open on the phone the connection is for pairing only: the car sends pair1 (its share), the phone pair2
 * (id, share, confirm), the car pair3 (id, confirm), the phone pair4 (ok). The connection then ends, and the next one
 * uses the new key.
 */
public final class Chan {
    public static final int VERSION = 1, MAX = 16_000;
    /** The Bluetooth service (RFCOMM) the car app offers and the phone app calls. */
    public static final String SERVICE = "5b1c1f0e-7d0a-4a57-9b3e-2f6d8c4e9a71", SERVICE_NAME = "AutoTether";
    /** Why a connection cannot be used; the others are the text of an I/O problem. */
    public static final String NOT_PAIRED = "not-paired", BAD_KEY = "bad-key", OTHER_VERSION = "other-version", PAIRED_NOW = "paired-now";

    public interface Events {
        /** The other side has said hello (its version, and whether pairing is open on the phone). */
        void hello(String version, boolean pairingOpen);
        /** Both have proven the key: messages may be sent. */
        void up();
        void message(Msg m);
        /** The connection has ended (run returns after this). */
        void down(String why);
    }

    /** The phone's half of pairing (Auth); null on the car. */
    public interface Pairing {
        /** {id, share, confirm}, or null when refused. */
        String[] start(String share);
        boolean finish(String id, String confirm);
    }

    private final boolean phone;
    private final java.util.List<String> keys;
    private final String version;
    /** The key both have proven (the car: which of its phones this is). */
    private volatile String key;
    private final boolean pairing;
    private final Pairing pair;
    private final DataInputStream in;
    private final OutputStream out;
    private final Events events;
    private final String mine;
    private volatile boolean up, closed;
    private byte[] sendKey, readKey;
    private long sent, read;
    private Runnable closer;

    /** The car's side of a pairing under way. */
    private Pake pake;
    private Pake.Result pakeResult;
    private PairDone pairDone;
    private boolean otherPairing;

    public interface PairDone { void done(String key); }

    /**
     * @param keys     the pairing keys (64 hex): the phone's one, or one for each phone the car is paired with; none: empty
     * @param pairing  the phone: six digits are shown now, so this connection is for pairing
     */
    public Chan(boolean phone, java.util.List<String> keys, String version, boolean pairing, Pairing pair, InputStream in, OutputStream out, SecureRandom random, Events events) {
        this.phone = phone;
        this.keys = keys;
        this.key = phone && !keys.isEmpty() ? keys.get(0) : null;
        this.version = version;
        this.pairing = pairing;
        this.pair = pair;
        this.in = new DataInputStream(in);
        this.out = out;
        this.events = events;
        byte[] n = new byte[16];
        random.nextBytes(n);
        mine = hex(n);
    }

    /** With one key, or none (null). */
    public Chan(boolean phone, String key, String version, boolean pairing, Pairing pair, InputStream in, OutputStream out, SecureRandom random, Events events) {
        this(phone, key == null ? java.util.Collections.<String>emptyList() : java.util.Collections.singletonList(key), version, pairing, pair, in, out, random, events);
    }

    /** What closes the connection underneath (reading and writing then end). */
    public void onClose(Runnable r) { closer = r; }

    public boolean isUp() { return up && !closed; }

    public void close() {
        closed = true;
        up = false;
        Runnable r = closer;
        if (r != null) r.run();
    }

    /** Reads until the connection ends; call it on a thread of its own. */
    public void run() {
        String why;
        try {
            why = talk();
        } catch (EOFException e) {
            why = "closed by the other side";
        } catch (IOException e) {
            why = String.valueOf(e.getMessage());
        } catch (GeneralSecurityException | RuntimeException e) {
            why = BAD_KEY;                        // a message that does not decrypt: not from the other app
        }
        boolean here = closed;
        close();
        answer(null);                             // a pairing cut short
        events.down(here ? "closed here" : why);
    }

    private String talk() throws IOException, GeneralSecurityException {
        plain(new Msg("hello").put("ch", VERSION).put("role", phone ? "phone" : "car").put("v", version).put("n", mine)
                .put("paired", !keys.isEmpty()).put("pairing", pairing));
        Msg h = next(false);
        String n = h.get("n");
        if (!"hello".equals(h.kind()) || !(phone ? "car" : "phone").equals(h.get("role")) || n == null || !n.matches("[0-9a-f]{32}")) return "not AutoTether";
        otherPairing = h.is("pairing");
        events.hello(h.get("v", "?"), otherPairing);
        if (h.num("ch", 0) != VERSION) return OTHER_VERSION;
        if (pairing || otherPairing) return pairOnly();
        if (keys.isEmpty() || !h.is("paired")) return NOT_PAIRED;

        String pn = phone ? mine : n, cn = phone ? n : mine;
        String textPhone = "autotether/2 bt phone " + cn + " " + pn, textCar = "autotether/2 bt car " + pn + " " + cn;
        if (phone) {
            plain(new Msg("proof").put("mac", mac(textPhone)));
            if (!proof(textCar)) return BAD_KEY;
        } else {                                  // the car says nothing that depends on the key before the phone has proven it
            if (!proof(textPhone)) return BAD_KEY;
            plain(new Msg("proof").put("mac", mac(textCar)));
        }
        byte[] kp = raw("autotether/2 bt key phone " + cn + " " + pn), kc = raw("autotether/2 bt key car " + pn + " " + cn);
        synchronized (this) { sendKey = phone ? kp : kc; }
        readKey = phone ? kc : kp;
        up = true;
        events.up();
        while (true) events.message(next(true));
    }

    /** Reads the other side's proof of this text; key is then the one it was made with. */
    private boolean proof(String text) throws IOException, GeneralSecurityException {
        Msg m;
        try { m = next(false); } catch (EOFException e) { return false; }      // the other side did not like ours
        String mac = m.get("mac");
        if (!"proof".equals(m.kind()) || mac == null) return false;
        for (String k : keys) {
            if (!MessageDigest.isEqual(hex(raw(k, text)).getBytes(StandardCharsets.US_ASCII), mac.getBytes(StandardCharsets.US_ASCII))) continue;
            key = k;
            return true;
        }
        return false;
    }

    // ------------------------------------------------------------------ messages

    /** Sends a message (encrypted); false when the connection is not up or has just ended. */
    public boolean send(Msg m) {
        if (!isUp()) return false;
        try {
            synchronized (this) {
                Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
                c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(sendKey, "AES"), nonce(sent++));
                frame(1, c.doFinal(m.encode().getBytes(StandardCharsets.UTF_8)));
            }
            return true;
        } catch (IOException | GeneralSecurityException e) {
            close();
            return false;
        }
    }

    private void plain(Msg m) throws IOException { synchronized (this) { frame(0, m.encode().getBytes(StandardCharsets.UTF_8)); } }

    private void frame(int kind, byte[] b) throws IOException {
        if (b.length > MAX) throw new IOException("message too long");
        byte[] f = new byte[b.length + 3];
        f[0] = (byte) (b.length >> 8);
        f[1] = (byte) b.length;
        f[2] = (byte) kind;
        System.arraycopy(b, 0, f, 3, b.length);
        out.write(f);
        out.flush();
    }

    private Msg next(boolean encrypted) throws IOException, GeneralSecurityException {
        int len = in.readUnsignedShort(), kind = in.readUnsignedByte();
        if (len > MAX) throw new IOException("message too long");
        byte[] b = new byte[len];
        in.readFully(b);
        if (kind != (encrypted ? 1 : 0)) throw new GeneralSecurityException("unexpected kind");
        if (encrypted) {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(readKey, "AES"), nonce(read++));
            b = c.doFinal(b);
        }
        Msg m = Msg.parse(new String(b, StandardCharsets.UTF_8));
        if (m == null) throw new IOException("not a message");
        return m;
    }

    private static GCMParameterSpec nonce(long number) { return new GCMParameterSpec(128, ByteBuffer.allocate(12).putInt(0).putLong(number).array()); }

    // ------------------------------------------------------------------ pairing with the six digits

    private String pairOnly() throws IOException, GeneralSecurityException {
        boolean paired = false;                   // the phone: the car ends the connection once it has read pair4
        while (true) {
            Msg m;
            try { m = next(false); } catch (IOException e) { if (paired) return PAIRED_NOW; throw e; }
            if (phone && "pair1".equals(m.kind())) {
                String[] a = pair == null ? null : pair.start(m.get("share", ""));
                plain(a == null ? new Msg("pair2").put("ok", false) : new Msg("pair2").put("ok", true).put("id", a[0]).put("share", a[1]).put("confirm", a[2]));
            } else if (phone && "pair3".equals(m.kind())) {
                boolean ok = pair != null && pair.finish(m.get("id", ""), m.get("confirm", ""));
                plain(new Msg("pair4").put("ok", ok));
                if (ok) paired = true;
            } else if (!phone && "pair2".equals(m.kind())) {
                Pake p;
                synchronized (this) { p = pake; pake = null; }
                Pake.Result r = p == null || !m.is("ok") ? null : p.finish(m.get("share", ""));
                if (r == null || !r.confirms(m.get("confirm", ""))) { answer(null); continue; }      // other digits: nothing more is said
                pakeResult = r;
                plain(new Msg("pair3").put("id", m.get("id", "")).put("confirm", r.mine));
            } else if (!phone && "pair4".equals(m.kind())) {
                Pake.Result r = pakeResult;
                pakeResult = null;
                if (r != null && m.is("ok")) { answer(r.key); return PAIRED_NOW; }
                answer(null);
            } else {
                return "unexpected message";
            }
        }
    }

    private void answer(String newKey) {
        PairDone d;
        synchronized (this) { d = pairDone; pairDone = null; }
        if (d != null) d.done(newKey);
    }

    /** The car: pairing is open on the phone at the other end of this connection. */
    public boolean pairingOpen() { return !closed && otherPairing; }

    /** The car: starts pairing with these digits; done gets the new key, or null when the digits were not the phone's. */
    public boolean pair(String digits, SecureRandom random, PairDone done) {
        if (phone || !pairingOpen()) return false;
        Pake p = new Pake(true, digits, random);
        synchronized (this) {
            if (pairDone != null) return false;
            pake = p;
            pairDone = done;
        }
        try {
            plain(new Msg("pair1").put("share", p.share()));
            return true;
        } catch (IOException e) {
            synchronized (this) { pairDone = null; }
            close();
            return false;
        }
    }

    // ------------------------------------------------------------------ helpers

    /** Once up: the key this connection rests on. */
    public String key() { return key; }

    private byte[] raw(String text) throws GeneralSecurityException { return raw(key, text); }

    private static byte[] raw(String key, String text) throws GeneralSecurityException {
        Mac m = Mac.getInstance("HmacSHA256");
        m.init(new SecretKeySpec(key.getBytes(StandardCharsets.US_ASCII), "HmacSHA256"));
        return m.doFinal(text.getBytes(StandardCharsets.US_ASCII));
    }

    private String mac(String text) throws GeneralSecurityException { return hex(raw(text)); }

    private static String hex(byte[] b) {
        StringBuilder s = new StringBuilder(b.length * 2);
        for (byte x : b) s.append(Character.forDigit((x >> 4) & 15, 16)).append(Character.forDigit(x & 15, 16));
        return s.toString();
    }
}
