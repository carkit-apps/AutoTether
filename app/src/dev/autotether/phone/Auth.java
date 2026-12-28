package dev.autotether.phone;

import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Who may use the proxy. Plain Java (desk-tested).
 *
 * Two ways in, both resting on the pairing key (Codes):
 *  - credentials on each connection: SOCKS5 username/password, or HTTP Proxy-Authorization: Basic
 *    (user {@link #USER}, password = the key);
 *  - a login by address: the car answers a challenge with HMAC(key), after which connections from
 *    that address need no credentials until the session ends (the car's Wi-Fi is lost). This is what
 *    makes Android's system proxy setting usable, since it cannot carry a password.
 *
 * After {@link #MAX_FAILURES} wrong answers in a session, every check fails for {@link #LOCKOUT_MS}.
 *
 * Pairing (README, "Pairing"): the phone shows six digits; while that window is open ({@link #PAIR_MS}, at most
 * {@link #PAIR_TRIES} runs), the car runs SPAKE2 with them (Pake) through /autotether/pair, and the key both work out
 * replaces the old one once the car has confirmed it. Each run the car starts uses up one try, whatever its outcome.
 */
public final class Auth {
    public static final String USER = "autotether";
    static final int MAX_FAILURES = 10;
    static final long LOCKOUT_MS = 60_000;
    static final long NONCE_MS = 60_000;
    static final int MAX_NONCES = 16;

    public interface Clock { long now(); }

    private final SecureRandom random = new SecureRandom();
    private final Clock clock;
    private volatile String code;                       // the key, normalized; null = not paired, nobody gets in
    private final Set<InetAddress> loggedIn = ConcurrentHashMap.newKeySet();
    private final LinkedHashMap<String, Long> nonces = new LinkedHashMap<>();
    private int failures;
    private long lockedUntil;

    public Auth(String code, Clock clock) {
        this.clock = clock;
        setCode(code);
    }

    public void setCode(String newKey) {
        String n = newKey == null ? null : Codes.normalize(newKey);
        code = (n != null && Codes.isKey(n)) ? n : null;
        reset();
    }

    public boolean paired() { return code != null; }

    /** A new session: forget logins, nonces and failures. */
    public synchronized void reset() {
        loggedIn.clear();
        nonces.clear();
        failures = 0;
        lockedUntil = 0;
    }

    public boolean loggedIn(InetAddress a) { return a != null && loggedIn.contains(a); }

    public synchronized boolean lockedOut() { return clock.now() < lockedUntil; }

    private synchronized void fail() {
        if (++failures >= MAX_FAILURES) {
            lockedUntil = clock.now() + LOCKOUT_MS;
            failures = 0;
        }
    }

    public boolean checkUserPass(String user, String pass) {
        String c = code;
        if (c == null || lockedOut()) return false;
        boolean ok = Codes.sameSecret(USER, user) & Codes.sameSecret(c, Codes.normalize(pass));
        if (!ok) fail();
        return ok;
    }

    /** The value of a Proxy-Authorization header. */
    public boolean checkBasic(String header) {
        if (header == null) return false;
        String h = header.trim();
        if (h.length() < 6 || !h.regionMatches(true, 0, "Basic ", 0, 6)) { fail(); return false; }
        String decoded;
        try {
            decoded = new String(Base64.getDecoder().decode(h.substring(6).trim()), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            fail();
            return false;
        }
        int colon = decoded.indexOf(':');
        if (colon < 0) { fail(); return false; }
        return checkUserPass(decoded.substring(0, colon), decoded.substring(colon + 1));
    }

    // ------------------------------------------------------------------ challenge and login

    /** A fresh server nonce for /autotether/hello, valid once for {@link #NONCE_MS}. */
    public synchronized String newNonce() {
        long now = clock.now();
        for (Iterator<Map.Entry<String, Long>> it = nonces.entrySet().iterator(); it.hasNext(); ) {
            if (it.next().getValue() < now) it.remove();
        }
        while (nonces.size() >= MAX_NONCES) { it0(); }
        String sn = Codes.randomHex(random, 16);
        nonces.put(sn, now + NONCE_MS);
        return sn;
    }

    private void it0() {
        Iterator<String> it = nonces.keySet().iterator();
        it.next();
        it.remove();
    }

    /** The phone's proof that it knows the code: HMAC(code, "autotether/2 phone " + cn + " " + sn). Null if unpaired. */
    public String phoneProof(String cn, String sn) {
        String c = code;
        return c == null ? null : Codes.hmacHex(c, "autotether/2 phone " + cn + " " + sn);
    }

    /** The car's answer: mac = HMAC(code, "autotether/2 car " + sn + " " + cn). Logs the address in on success. */
    public boolean login(String cn, String sn, String mac, InetAddress from) {
        String c = code;
        if (c == null || from == null || lockedOut()) return false;
        if (!Codes.isHex(cn, 16, 128) || !Codes.isHex(sn, 32, 32) || !Codes.isHex(mac, 64, 64)) { fail(); return false; }
        Long until;
        synchronized (this) { until = nonces.remove(sn); }                // single use
        if (until == null || until < clock.now()) { fail(); return false; }
        boolean ok = Codes.sameSecret(Codes.hmacHex(c, "autotether/2 car " + sn + " " + cn), mac);
        if (!ok) { fail(); return false; }
        loggedIn.add(from);
        return true;
    }

    // ------------------------------------------------------------------ pairing with six digits

    public static final long PAIR_MS = 5 * 60_000, PAIR_STEP_MS = 30_000;
    public static final int PAIR_TRIES = 3;

    /** Told when the window changes (to keep it across a restart of the process) and when a pairing succeeded. */
    public interface Listener {
        void pairingChanged(String digits, long until, int triesLeft);
        void paired(String key);
    }

    private Listener listener;
    private String pairDigits, pairId;
    private long pairUntil, pendingUntil;
    private int pairTries;
    private Pake.Result pending;
    /** What happened last, for the screen: "", "running", "paired", "wrong" (a run not confirmed), "used-up", "expired". */
    private String pairLast = "";

    public synchronized void setListener(Listener l) { listener = l; }

    /** Opens the window with new digits (the old ones stop working); returns them. */
    public synchronized String openPairing(SecureRandom r) {
        String d = Pake.newDigits(r);
        restorePairing(d, clock.now() + PAIR_MS, PAIR_TRIES);
        pairLast = "";
        changed();
        return d;
    }

    /** A window kept from before (the process was restarted). */
    public synchronized void restorePairing(String digits, long until, int tries) {
        pending = null;
        pairId = null;
        if (!Pake.isDigits(digits) || until <= clock.now() || tries <= 0) { pairDigits = null; return; }
        pairDigits = digits;
        pairUntil = until;
        pairTries = tries;
    }

    public synchronized void closePairing() {
        if (pairDigits == null) return;
        pairDigits = null;
        pending = null;
        pairId = null;
        changed();
    }

    /** The window is open: digits shown, time and tries left. */
    public synchronized boolean pairing() {
        long now = clock.now();
        if ("running".equals(pairLast) && now >= pendingUntil) { pending = null; pairLast = pairDigits == null ? "used-up" : "wrong"; }
        if (pairDigits != null && now >= pairUntil) { pairDigits = null; pending = null; pairLast = "expired"; changed(); }
        return pairDigits != null;
    }

    public synchronized String pairDigits() { return pairing() ? pairDigits : null; }
    public synchronized long pairUntil() { return pairUntil; }
    public synchronized int pairTriesLeft() { return pairing() ? pairTries : 0; }
    public synchronized String pairLast() { return pairLast; }

    /**
     * The car's first message, its share: this side's share and confirmation, and an id for the second message
     * ({id, share, confirm}); null when no window is open or the share is not one. Uses up one try.
     */
    public String[] pairStart(String carShare) {
        String digits;
        synchronized (this) {
            if (!pairing()) return null;
            digits = pairDigits;
            if (--pairTries <= 0) pairDigits = null;          // no run after this one
            pending = null;
            pairLast = "running";                              // until the car confirms
            pendingUntil = clock.now() + PAIR_STEP_MS;
            changed();
        }
        Pake b = new Pake(false, digits, random);
        Pake.Result r = b.finish(carShare);
        if (r == null) { synchronized (this) { pairLast = pairDigits == null ? "used-up" : "wrong"; } return null; }
        synchronized (this) {
            pending = r;
            pairId = Codes.randomHex(random, 16);
            pendingUntil = clock.now() + PAIR_STEP_MS;
            return new String[] {pairId, b.share(), r.mine};
        }
    }

    /** The car's confirmation: true = paired, the new key is the one from now on (the window closes). */
    public boolean pairFinish(String id, String confirm) {
        Pake.Result r;
        Listener l;
        synchronized (this) {
            r = pending;
            boolean ok = r != null && pairId != null && Codes.sameSecret(pairId, id) && clock.now() < pendingUntil && r.confirms(confirm);
            pending = null;
            pairId = null;
            if (!ok) {
                if (!"paired".equals(pairLast)) pairLast = pairDigits == null ? "used-up" : "wrong";
                changed();
                return false;
            }
            pairDigits = null;
            pairLast = "paired";
            l = listener;
        }
        setCode(r.key);
        if (l != null) l.paired(r.key);
        changed();
        return true;
    }

    private void changed() {
        Listener l;
        String d;
        long u;
        int t;
        synchronized (this) { l = listener; d = pairDigits; u = pairUntil; t = pairTries; }
        if (l != null) l.pairingChanged(d, u, t);
    }

    /** The announce datagram the phone sends to the car (see README, "Discovery"). */
    public String announce(String phoneIp, int port, long time) {
        String c = code;
        String body = "autotether/2 announce " + phoneIp + " " + port + " " + time;
        return c == null ? null : body + " " + Codes.hmacHex(c, body);
    }
}
