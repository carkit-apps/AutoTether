package dev.autotether.phone;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * The pairing key and the small bits of cryptography around it. Plain Java (desk-tested).
 *
 * The key is what pairing with six digits gives both apps (Pake): 32 bytes, kept as 64 lower-case hex characters. It
 * is the HMAC key of the announce, the hello's proof and the login, the proxy password, and where the private
 * hotspot's name and password come from. (Until 1.4.0 a 20-character code typed into the car played this part.)
 */
public final class Codes {
    private Codes() {}

    public static final int KEY_LENGTH = 64;

    /** The key as stored or typed: trimmed, lower case. */
    public static String normalize(String key) {
        return key == null ? "" : key.trim().toLowerCase(java.util.Locale.ROOT);
    }

    public static boolean isKey(String key) { return isHex(key, KEY_LENGTH, KEY_LENGTH); }

    /** Compares in time that does not depend on where the strings differ, nor on their lengths. */
    public static boolean sameSecret(String a, String b) {
        if (a == null || b == null) return false;
        return MessageDigest.isEqual(sha256(a), sha256(b));
    }

    static byte[] sha256(String s) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** HMAC-SHA256(key = the key's ASCII bytes, message), lower-case hex. */
    public static String hmacHex(String code, String message) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(code.getBytes(StandardCharsets.US_ASCII), "HmacSHA256"));
            return hex(mac.doFinal(message.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public static String hex(byte[] b) {
        char[] out = new char[b.length * 2];
        final String digits = "0123456789abcdef";
        for (int i = 0; i < b.length; i++) {
            out[2 * i] = digits.charAt((b[i] >> 4) & 15);
            out[2 * i + 1] = digits.charAt(b[i] & 15);
        }
        return new String(out);
    }

    public static String randomHex(SecureRandom random, int bytes) {
        byte[] b = new byte[bytes];
        random.nextBytes(b);
        return hex(b);
    }

    static boolean isHex(String s, int minLen, int maxLen) {
        if (s == null || s.length() < minLen || s.length() > maxLen) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return false;
        }
        return true;
    }
}
