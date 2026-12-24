package dev.autotether.phone;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Pairing with six digits: SPAKE2 (Abdalla and Pointcheval, 2005; the message flow and key confirmation of RFC 9382)
 * in the prime-order subgroup of the 2048-bit MODP group of RFC 3526 (group 14, g = 2), with SHA-256 and HMAC-SHA256.
 * Plain Java, no library: the same file in both apps (only the package line differs); both desk tests check the same
 * test vector (README, "Pairing").
 *
 * The car is A, the phone is B. Each side mixes the digits into its share (T = g^x M^w, S = g^y N^w), so a share says
 * nothing about them, and the key both work out depends on the digits each used. An attacker who talks to one side gets
 * one guess at the digits per run (that side then refuses the confirmation); a recorded run gives nothing to test digits
 * against offline. The result is a 256-bit key the two apps keep; the digits are not used again.
 */
public final class Pake {
    /** RFC 3526, 2048-bit MODP group (14): p = 2^2048 - 2^1984 - 1 + 2^64 * (floor(2^1918 pi) + 124476). */
    static final BigInteger P = new BigInteger(
            "FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD129024E088A67CC74020BBEA63B139B22514A08798E3404DD"
          + "EF9519B3CD3A431B302B0A6DF25F14374FE1356D6D51C245E485B576625E7EC6F44C42E9A637ED6B0BFF5CB6F406B7ED"
          + "EE386BFB5A899FA5AE9F24117C4B1FE649286651ECE45B3DC2007CB8A163BF0598DA48361C55D39A69163FA8FD24CF5F"
          + "83655D23DCA3AD961C62F356208552BB9ED529077096966D670C354E4ABC9804F1746C08CA18217C32905E462E36CE3B"
          + "E39E772C180E86039B2783A2EC07A28FB5C55DF06F4C52C9DE2BCBF6955817183995497CEA956AE515D2261898FA0510"
          + "15728E5A8AACAA68FFFFFFFFFFFFFFFF", 16);
    /** The subgroup's order: p is a safe prime, (p - 1) / 2 is prime too. */
    static final BigInteger Q = P.shiftRight(1);
    static final BigInteger G = BigInteger.valueOf(2);
    /** M and N: elements nobody knows a logarithm of (hashed into the group from a fixed text, then squared). */
    static final BigInteger M = element("autotether/2 pake M"), N = element("autotether/2 pake N");
    static final int BYTES = 256;
    public static final int DIGITS = 6;
    static final byte[] ID_CAR = ascii("autotether car"), ID_PHONE = ascii("autotether phone");

    private final boolean car;
    private final BigInteger w, x, share;

    /** car: this side is the car (A); digits: the six digits; a fresh secret from random. */
    public Pake(boolean car, String digits, SecureRandom random) { this(car, digits, secret(random)); }

    /** With a given secret: the test vectors only. */
    Pake(boolean car, String digits, BigInteger x) {
        if (!isDigits(digits)) throw new IllegalArgumentException("not six digits");
        this.car = car;
        this.w = new BigInteger(1, sha256(ascii("autotether/2 pake w " + digits))).mod(Q);
        this.x = x;
        this.share = G.modPow(x, P).multiply((car ? M : N).modPow(w, P)).mod(P);
    }

    public static boolean isDigits(String s) {
        if (s == null || s.length() != DIGITS) return false;
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) < '0' || s.charAt(i) > '9') return false;
        return true;
    }

    /** Six digits from random, "000000" to "999999". */
    public static String newDigits(SecureRandom random) {
        return String.format(java.util.Locale.ROOT, "%06d", random.nextInt(1_000_000));
    }

    /** This side's share, to send: 512 lower-case hex characters. */
    public String share() { return hex(fixed(share)); }

    /** What a run gives: the key, this side's confirmation (to send) and the other side's (to compare with). */
    public static final class Result {
        public final String key, mine, theirs;
        Result(String key, String mine, String theirs) { this.key = key; this.mine = mine; this.theirs = theirs; }
        /** Compares the other side's confirmation in time that does not depend on where they differ. */
        public boolean confirms(String got) {
            return got != null && MessageDigest.isEqual(theirs.getBytes(StandardCharsets.US_ASCII), got.toLowerCase(java.util.Locale.ROOT).getBytes(StandardCharsets.US_ASCII));
        }
    }

    /** The other side's share (hex) taken in: the result, or null when it is not an element of the group. */
    public Result finish(String theirsHex) {
        if (theirsHex == null || theirsHex.length() != 2 * BYTES || !theirsHex.matches("[0-9a-fA-F]+")) return null;
        BigInteger other = new BigInteger(theirsHex, 16);
        if (other.compareTo(BigInteger.ONE) <= 0 || other.compareTo(P.subtract(BigInteger.ONE)) >= 0 || !other.modPow(Q, P).equals(BigInteger.ONE)) return null;
        BigInteger unblind = (car ? N : M).modPow(w, P).modInverse(P);
        BigInteger k = other.multiply(unblind).mod(P).modPow(x, P);
        BigInteger t = car ? share : other, s = car ? other : share;
        byte[] tt = concat(ID_CAR, ID_PHONE, fixed(t), fixed(s), fixed(k), fixed(w));
        byte[] h = sha256(tt);
        byte[] key = hmac(h, ascii("autotether/2 key"));
        byte[] ca = hmac(hmac(h, ascii("autotether/2 confirm car")), tt);
        byte[] cb = hmac(hmac(h, ascii("autotether/2 confirm phone")), tt);
        return new Result(hex(key), hex(car ? ca : cb), hex(car ? cb : ca));
    }

    // ------------------------------------------------------------------ inside

    private static BigInteger secret(SecureRandom random) {
        BigInteger x;
        do { x = new BigInteger(Q.bitLength(), random); } while (x.signum() == 0 || x.compareTo(Q) >= 0);
        return x;
    }

    static BigInteger element(String seed) {
        byte[] wide = new byte[9 * 32];
        for (int i = 0; i < 9; i++) System.arraycopy(sha256(ascii(seed + " " + i)), 0, wide, 32 * i, 32);
        BigInteger e = new BigInteger(1, wide).mod(P);
        return e.multiply(e).mod(P);
    }

    /** RFC 9382's transcript: each part as its length (8 bytes, little-endian) and its bytes. */
    private static byte[] concat(byte[]... parts) {
        int n = 0;
        for (byte[] p : parts) n += 8 + p.length;
        byte[] out = new byte[n];
        int o = 0;
        for (byte[] p : parts) {
            long len = p.length;
            for (int i = 0; i < 8; i++) out[o++] = (byte) (len >>> (8 * i));
            System.arraycopy(p, 0, out, o, p.length);
            o += p.length;
        }
        return out;
    }

    /** A group element (or the digits' w) as 256 bytes, big-endian. */
    static byte[] fixed(BigInteger v) {
        byte[] b = v.toByteArray(), out = new byte[BYTES];
        int n = Math.min(b.length, BYTES);
        System.arraycopy(b, b.length - n, out, BYTES - n, n);
        return out;
    }

    static byte[] sha256(byte[] b) {
        try { return MessageDigest.getInstance("SHA-256").digest(b); } catch (Exception e) { throw new IllegalStateException(e); }
    }

    static byte[] hmac(byte[] key, byte[] message) {
        try {
            Mac m = Mac.getInstance("HmacSHA256");
            m.init(new SecretKeySpec(key, "HmacSHA256"));
            return m.doFinal(message);
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    private static byte[] ascii(String s) { return s.getBytes(StandardCharsets.US_ASCII); }

    static String hex(byte[] b) {
        StringBuilder s = new StringBuilder(b.length * 2);
        for (byte v : b) s.append(Character.forDigit((v >> 4) & 15, 16)).append(Character.forDigit(v & 15, 16));
        return s.toString();
    }
}
