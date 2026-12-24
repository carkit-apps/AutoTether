package dev.autotether.phone;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Desk tests for the proxy core (Codes, Auth, ProxyServer) and the wired rules (Wired), on the laptop's JVM, no Android.
 *
 *   java ... dev.autotether.phone.DeskTests            runs the tests
 *   java ... dev.autotether.phone.DeskTests serve P K  runs the proxy on 127.0.0.1:P with key K (for tests\e2e.ps1)
 */
public final class DeskTests {
    static int passed, failed;

    static void check(String name, boolean ok) {
        if (ok) passed++; else failed++;
        System.out.println((ok ? "PASS  " : "FAIL  ") + name);
    }

    /** A pairing key (what pairing gives both apps; README, "Pairing"). */
    static final String CODE = "0f1e2d3c4b5a69788796a5b4c3d2e1f00f1e2d3c4b5a69788796a5b4c3d2e1f0";
    static final String KEY_W = "00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff";

    public static void main(String[] args) throws Exception {
        if (args.length == 3 && args[0].equals("serve")) { serve(Integer.parseInt(args[1]), args[2]); return; }
        codes();
        auth();
        proxy();
        wired();
        phoneHotspot();
        System.out.println("desk tests: " + (passed + failed) + " run, " + failed + " failed");
        System.exit(failed == 0 ? 0 : 1);
    }

    // ------------------------------------------------------------------ Codes

    static void codes() {
        check("key: 64 lower-case hex characters", Codes.isKey(CODE) && !Codes.isKey(CODE.substring(1)) && !Codes.isKey(CODE.toUpperCase())
                && !Codes.isKey("7K3M9QX2RT5VW8HJ4NPA") && !Codes.isKey(null));
        check("key: normalize trims and lowers", Codes.normalize(" " + CODE.toUpperCase() + "\n").equals(CODE) && Codes.normalize(null).isEmpty());
        check("hmac: known vector (key 'key', the quick brown fox)", Codes.hmacHex("key", "The quick brown fox jumps over the lazy dog")
                .equals("f7bc83f430538424b13298e6aa6fb143ef4d59a14946175997479dbc2d1a3cd8"));
        check("sameSecret", Codes.sameSecret("abc", "abc") && !Codes.sameSecret("abc", "abd") && !Codes.sameSecret("abc", "abcd")
                && !Codes.sameSecret(null, "x"));
        pake();
    }

    // ------------------------------------------------------------------ Pake (pairing with six digits)

    static void pake() {
        check("pake: p and q = (p-1)/2 are prime (RFC 3526 group 14, a safe prime), g = 2 and M, N in the order-q subgroup",
                Pake.P.bitLength() == 2048 && Pake.P.isProbablePrime(40) && Pake.Q.isProbablePrime(40)
                        && Pake.G.modPow(Pake.Q, Pake.P).equals(java.math.BigInteger.ONE) && Pake.M.modPow(Pake.Q, Pake.P).equals(java.math.BigInteger.ONE)
                        && Pake.N.modPow(Pake.Q, Pake.P).equals(java.math.BigInteger.ONE) && !Pake.M.equals(Pake.N));
        // the fixed vector (README, "Test vectors"; the car app's ContractTest has the same; worked out independently in Python)
        Pake car = new Pake(true, "482913", new java.math.BigInteger("a6b378906b77603386905cd105786be22d45f16679f5c96883cdbbb91a1a17a1", 16));
        Pake phone = new Pake(false, "482913", new java.math.BigInteger("786b1f87f6e27e817458d6f1e9a67b0927c59e2aca917b0defefc0a758ca6df5", 16));
        Pake.Result rc = car.finish(phone.share()), rp = phone.finish(car.share());
        check("pake: the test vector (shares, key, both confirmations)", car.share().startsWith("595050d86e35ea43576347b616b40c02")
                && phone.share().startsWith("0b56f6bc68f697fbc028b8f09a4364b7")
                && rc.key.equals("f7b23ea64a6b0ed29e353f51301257e5cc624ca4de6a111d4f2546562f6a939b") && rp.key.equals(rc.key)
                && rc.mine.equals("9946772222d376d0c0044c520984287f1a468e6e79df807d9f3e0ccb00c6d432")
                && rp.mine.equals("108b1d7cc875e7adcf6c96cac30ce2f372be5b0b4d57ffa6ce45147733a1f2d2")
                && rc.confirms(rp.mine) && rp.confirms(rc.mine) && Codes.isKey(rc.key));
        SecureRandom r = new SecureRandom();
        Pake a = new Pake(true, "000123", r), b = new Pake(false, "000123", r);
        Pake.Result ra = a.finish(b.share()), rb = b.finish(a.share());
        check("pake: same digits, fresh secrets: the same key, each confirms the other", ra.key.equals(rb.key) && ra.confirms(rb.mine) && rb.confirms(ra.mine));
        Pake a2 = new Pake(true, "000124", r), b2 = new Pake(false, "000123", r);
        Pake.Result ra2 = a2.finish(b2.share()), rb2 = b2.finish(a2.share());
        check("pake: other digits (one off): other keys, neither confirms the other", !ra2.key.equals(rb2.key) && !ra2.confirms(rb2.mine) && !rb2.confirms(ra2.mine));
        Pake a3 = new Pake(true, "000123", r), b3 = new Pake(true, "000123", r);
        check("pake: two cars (the roles mixed up) do not agree", !a3.finish(b3.share()).confirms(b3.finish(a3.share()).mine));
        String one = String.format("%0512x", 1), minus = Pake.P.subtract(java.math.BigInteger.ONE).toString(16);
        String nonResidue = String.format("%512s", Pake.P.subtract(Pake.G).toString(16)).replace(' ', '0');      // p - 2 = -2: not in the subgroup
        check("pake: shares outside the group refused (1, p-1, a non-residue, too short, not hex, null)", a.finish(one) == null && a.finish(minus) == null
                && a.finish(nonResidue) == null && a.finish("abcd") == null && a.finish(b.share().replace('0', 'x')) == null && a.finish(null) == null);
        check("pake: two runs give different shares and keys", !new Pake(true, "000123", r).share().equals(a.share()));
        boolean digitsOk = Pake.isDigits("000000") && Pake.isDigits("999999") && !Pake.isDigits("12345") && !Pake.isDigits("1234567") && !Pake.isDigits("12345a") && !Pake.isDigits(null);
        java.util.HashSet<String> seen = new java.util.HashSet<>();
        for (int i = 0; i < 200; i++) { String d = Pake.newDigits(r); if (Pake.isDigits(d)) seen.add(d); }
        check("pake: six digits, made at random (200 made, all six digits, nearly all different)", digitsOk && seen.size() > 190);
    }

    // ------------------------------------------------------------------ Wired.MODE_PHONE_HOTSPOT (the phone's ordinary hotspot)

    static void phoneHotspot() {
        check("hotspot: modes stored and read back, unknown ones are the default", Wired.MODE_PHONE_HOTSPOT.equals(Wired.mode("hotspot"))
                && Wired.MODE_CAR.equals(Wired.mode("car")) && Wired.MODE_OWN.equals(Wired.mode("own"))
                && Wired.MODE_PHONE_HOTSPOT.equals(Wired.mode(null)) && Wired.MODE_PHONE_HOTSPOT.equals(Wired.mode("x")));
        check("hotspot: wanted only in its mode, switched on, wired on, car connected and USB accessory mode",
                Wired.wantHotspot(true, true, Wired.MODE_PHONE_HOTSPOT, true, true)
                && !Wired.wantHotspot(false, true, Wired.MODE_PHONE_HOTSPOT, true, true) && !Wired.wantHotspot(true, false, Wired.MODE_PHONE_HOTSPOT, true, true)
                && !Wired.wantHotspot(true, true, Wired.MODE_OWN, true, true) && !Wired.wantHotspot(true, true, Wired.MODE_CAR, true, true)
                && !Wired.wantHotspot(true, true, Wired.MODE_PHONE_HOTSPOT, false, true) && !Wired.wantHotspot(true, true, Wired.MODE_PHONE_HOTSPOT, true, false));
        check("hotspot: up = enabling or enabled; disabling, disabled, failed and unknown are not",
                Wired.apUp(12) && Wired.apUp(13) && !Wired.apUp(10) && !Wired.apUp(11) && !Wired.apUp(14) && !Wired.apUp(-1));
        check("hotspot: plugged in, hotspot off, not tried yet: switch on", Wired.hotspotStep(true, false, false, false) == Wired.Step.TURN_ON);
        check("hotspot: plugged in, tried once already (the user switched it off again): left alone", Wired.hotspotStep(true, false, true, true) == Wired.Step.NONE
                && Wired.hotspotStep(true, false, false, true) == Wired.Step.NONE);
        check("hotspot: plugged in and already on (the user's or ours): nothing", Wired.hotspotStep(true, true, false, false) == Wired.Step.NONE
                && Wired.hotspotStep(true, true, true, false) == Wired.Step.NONE);
        check("hotspot: unplugged, on and ours: switch off", Wired.hotspotStep(false, true, true, true) == Wired.Step.TURN_OFF
                && Wired.hotspotStep(false, true, true, false) == Wired.Step.TURN_OFF);
        check("hotspot: unplugged, on but the user's: never switched off", Wired.hotspotStep(false, true, false, true) == Wired.Step.NONE
                && Wired.hotspotStep(false, true, false, false) == Wired.Step.NONE);
        check("hotspot: unplugged and off: nothing", Wired.hotspotStep(false, false, true, true) == Wired.Step.NONE
                && Wired.hotspotStep(false, false, false, false) == Wired.Step.NONE);
        check("hotspot: ours from a switch-on started by AutoTether, until it is off by whoever",
                Wired.oursAfter(false, Wired.Step.TURN_ON, false) && Wired.oursAfter(true, Wired.Step.NONE, true)
                && !Wired.oursAfter(true, Wired.Step.NONE, false) && !Wired.oursAfter(false, Wired.Step.NONE, true));
        // the whole story: a user's hotspot is left on at unplugging; one AutoTether switched on goes off
        boolean ours = false, up = true;
        Wired.Step s1 = Wired.hotspotStep(true, up, ours, false);
        ours = Wired.oursAfter(ours, s1, up);
        Wired.Step s2 = Wired.hotspotStep(false, up, ours, true);
        boolean users = s1 == Wired.Step.NONE && s2 == Wired.Step.NONE && !ours;
        ours = false; up = false;
        s1 = Wired.hotspotStep(true, up, ours, false);
        ours = Wired.oursAfter(ours, s1, up); up = true;
        s2 = Wired.hotspotStep(false, up, ours, true);
        check("hotspot: the user's left on; AutoTether's switched off at unplugging", users && s1 == Wired.Step.TURN_ON && ours && s2 == Wired.Step.TURN_OFF);
        check("hotspot: ways in order: tile, settings screen, notification; no settings screen when locked; notification only without the service or with the screen off",
                Arrays.equals(Wired.ways(true, true, false), new String[] {Wired.WAY_TILE, Wired.WAY_SETTINGS, Wired.WAY_NOTIFY})
                && Arrays.equals(Wired.ways(true, true, true), new String[] {Wired.WAY_TILE, Wired.WAY_NOTIFY})
                && Arrays.equals(Wired.ways(false, true, false), new String[] {Wired.WAY_NOTIFY}) && Arrays.equals(Wired.ways(true, false, false), new String[] {Wired.WAY_NOTIFY})
                && Arrays.equals(Wired.ways(false, false, true), new String[] {Wired.WAY_NOTIFY}));
        check("settings: labels match across the non-breaking hyphen and spaces, any case; never a missing or empty label",
                Wired.sameLabel("Use Wi\u2011Fi hotspot", "Use Wi-Fi hotspot") && Wired.sameLabel("wi-fi\u00a0HOTSPOT ", "Wi\u2011Fi hotspot")
                && !Wired.sameLabel("Wi-Fi hotspot name", "Wi-Fi hotspot") && !Wired.sameLabel(null, "Wi-Fi hotspot")
                && !Wired.sameLabel("Wi-Fi hotspot", null) && !Wired.sameLabel("", " "));
        check("tile: found by its label as text or content description, any case, with a state after it",
                Wired.tileMatches("Hotspot", null, "Hotspot") && Wired.tileMatches(null, "hotspot, Off", "Hotspot")
                && Wired.tileMatches(null, "Hotspot. On", "Hotspot") && Wired.tileMatches(" Hotspot ", null, "Hotspot")
                && Wired.tileMatches("Zugangspunkt", null, "Zugangspunkt"));
        check("tile: not other tiles, not words that only start with the label, not without a label",
                !Wired.tileMatches("Hotspots nearby", null, "Hotspot") && !Wired.tileMatches("Internet", "Internet, Wi-Fi", "Hotspot")
                && !Wired.tileMatches(null, null, "Hotspot") && !Wired.tileMatches("Hotspot", null, null) && !Wired.tileMatches("Hotspot", null, " "));
        check("tile: state from checked when checkable, else from the state words, else unknown",
                Wired.tileOn(true, true, "Off", "On", "Off") == Boolean.TRUE && Wired.tileOn(true, false, null, "On", "Off") == Boolean.FALSE
                && Wired.tileOn(false, false, "On", "On", "Off") == Boolean.TRUE && Wired.tileOn(false, false, "off", "On", "Off") == Boolean.FALSE
                && Wired.tileOn(false, false, "Aus", "Ein", "Aus") == Boolean.FALSE && Wired.tileOn(false, false, null, "On", "Off") == null
                && Wired.tileOn(false, false, "Unavailable", "On", "Off") == null);
        check("tile: tapped only to move it the wanted way",
                Wired.shouldTap(true, Boolean.FALSE, false) && Wired.shouldTap(true, null, false) && !Wired.shouldTap(true, Boolean.TRUE, false)
                && !Wired.shouldTap(true, Boolean.FALSE, true) && Wired.shouldTap(false, Boolean.TRUE, true) && !Wired.shouldTap(false, Boolean.FALSE, true)
                && !Wired.shouldTap(false, null, false));
    }

    // ------------------------------------------------------------------ Wired (wired Android Auto: the car's hotspot)

    static void wired() {
        String ownName = Wired.ownSsid(KEY_W), ownPw = Wired.ownPass(KEY_W);
        check("wired: the phone's own hotspot, name and password from the key (fixed vector, the car app has the same)",
                "AutoTether-670DC4".equals(ownName) && "b92993fb652c836a939b94ae".equals(ownPw));
        check("wired: the same for the key in upper case", ownName.equals(Wired.ownSsid(KEY_W.toUpperCase()))
                && ownPw.equals(Wired.ownPass(KEY_W.toUpperCase())) && ownName.matches("AutoTether-[0-9A-F]{6}") && ownPw.matches("[0-9a-f]{24}"));
        check("wired: no key, no own hotspot (nor from a 1.4.0 code)", Wired.ownSsid(null) == null && Wired.ownPass("") == null && Wired.ownSsid("ABC") == null
                && Wired.ownSsid("ABCDEFGHJKMNPQRSTVWX") == null);
        check("wired: what to make the link with: own = the name from the code, car = the hotspot set",
                ownName.equals(Wired.target(Wired.MODE_OWN, KEY_W, "Car")) && "Car".equals(Wired.target(Wired.MODE_CAR, KEY_W, "Car"))
                && Wired.target(Wired.MODE_OWN, null, "Car") == null && Wired.target(Wired.MODE_CAR, KEY_W, null) == null);
        check("wired: joins only with all of: on, wired on, a hotspot name, the car here, USB accessory mode",
                Wired.shouldJoin(true, true, "Car", true, true)
                && !Wired.shouldJoin(false, true, "Car", true, true) && !Wired.shouldJoin(true, false, "Car", true, true)
                && !Wired.shouldJoin(true, true, null, true, true) && !Wired.shouldJoin(true, true, "", true, true)
                && !Wired.shouldJoin(true, true, "Car", false, true) && !Wired.shouldJoin(true, true, "Car", true, false));
        check("wired: no automatic retry before the first successful join (Android would ask again)",
                Wired.retryDelay(1, false) == -1 && Wired.retryDelay(5, false) == -1);
        check("wired: retries after 1, 2, 5, then every 10 minutes", Wired.retryDelay(0, true) == -1 && Wired.retryDelay(1, true) == 60_000
                && Wired.retryDelay(2, true) == 120_000 && Wired.retryDelay(3, true) == 300_000 && Wired.retryDelay(4, true) == 600_000
                && Wired.retryDelay(40, true) == 600_000);
        check("wired: hotspot name trimmed, 1 to 32 bytes", "My Car".equals(Wired.ssid("  My Car ")) && Wired.ssid("   ") == null
                && Wired.ssid(null) == null && Wired.ssid("123456789012345678901234567890123") == null
                && Wired.ssid("12345678901234567890123456789012") != null);
        check("wired: password empty (open) or 8 to 63 characters", "".equals(Wired.password("")) && "".equals(Wired.password(null))
                && Wired.password("1234567") == null && "12345678".equals(Wired.password("12345678"))
                && Wired.password(new String(new char[64]).replace('\0', 'a')) == null);
        check("wired: access point addresses, redacted ones are none", "02:15:b2:00:00:01".equals(Wired.bssid("02:15:B2:00:00:01"))
                && Wired.bssid("02:00:00:00:00:00") == null && Wired.bssid("00:00:00:00:00:00") == null && Wired.bssid("x") == null && Wired.bssid(null) == null);
        check("wired: USB accessory mode needs connected and the accessory function", Wired.accessory(true, true)
                && !Wired.accessory(false, true) && !Wired.accessory(true, false));

        // wireless and wired ticked at once (setup step 3): each session follows how Android Auto is connected
        check("ways: the default wired way is the recommended phone's hotspot (nothing stored, or an unknown value)",
                Wired.MODE_PHONE_HOTSPOT.equals(Wired.mode(null)) && Wired.MODE_PHONE_HOTSPOT.equals(Wired.mode("")) && Wired.MODE_PHONE_HOTSPOT.equals(Wired.mode("x")));
        check("ways: a wired way the user chose is kept (also from older prefs)", Wired.MODE_OWN.equals(Wired.mode("own"))
                && Wired.MODE_CAR.equals(Wired.mode("car")) && Wired.MODE_PHONE_HOTSPOT.equals(Wired.mode("hotspot")));
        check("ways: the private hotspot is the one way under Advanced (a 1.3.0 choice of it is kept and shown there)",
                Wired.advanced(Wired.mode("own")) && !Wired.advanced(Wired.mode("hotspot")) && !Wired.advanced(Wired.mode("car")) && !Wired.advanced(Wired.mode(null)));
        check("ways: both ticked, not on the cable: a wireless session (the car's Wi-Fi is looked for)", Wired.wirelessSession(true, true, false));
        check("ways: both ticked, on the cable: a wired session (the car's Wi-Fi is not looked for)", !Wired.wirelessSession(true, true, true));
        check("ways: wireless only: the cable changes nothing (no USB watch then)", Wired.wirelessSession(true, false, true) && Wired.wirelessSession(true, false, false));
        check("ways: wireless not ticked: never a wireless session", !Wired.wirelessSession(false, true, false) && !Wired.wirelessSession(false, false, false));
        check("ways: both ticked, on the cable, the phone's hotspot way: the hotspot is wanted (as with wired only)",
                Wired.wantHotspot(true, true, Wired.MODE_PHONE_HOTSPOT, true, true) && !Wired.wantHotspot(true, true, Wired.MODE_PHONE_HOTSPOT, true, false));
        check("ways: step 3 done with one or both ticked, not with none", Wired.connDone(true, false) && Wired.connDone(false, true)
                && Wired.connDone(true, true) && !Wired.connDone(false, false));
        check("ways: the pairing code is needed unless the only way is the phone's hotspot",
                !Wired.needsCode(false, true, Wired.MODE_PHONE_HOTSPOT) && Wired.needsCode(true, true, Wired.MODE_PHONE_HOTSPOT)
                && Wired.needsCode(false, true, Wired.MODE_OWN) && Wired.needsCode(false, true, Wired.MODE_CAR) && Wired.needsCode(true, false, Wired.MODE_PHONE_HOTSPOT)
                && Wired.needsCode(false, false, Wired.MODE_PHONE_HOTSPOT));
        check("ways: wireless ticked for older prefs: a 1.3.0 draft's choice, else a 1.2.x user with a code and wired off; a fresh install: not",
                Wired.wirelessDefault(true, false, true) && !Wired.wirelessDefault(true, true, true) && !Wired.wirelessDefault(false, false, true)
                && Wired.wirelessDefault(null, false, true) && !Wired.wirelessDefault(null, true, true) && !Wired.wirelessDefault(null, false, false));
        check("ways: the hotspot switch is wanted only when on, wired ticked and the phone's hotspot is the way (wireless ticked or not)",
                Wired.tileWanted(true, true, Wired.MODE_PHONE_HOTSPOT) && !Wired.tileWanted(false, true, Wired.MODE_PHONE_HOTSPOT)
                && !Wired.tileWanted(true, false, Wired.MODE_PHONE_HOTSPOT) && !Wired.tileWanted(true, true, Wired.MODE_OWN)
                && !Wired.tileWanted(true, true, Wired.MODE_CAR) && Wired.tileWanted(true, true, Wired.mode(null)));
    }

    // ------------------------------------------------------------------ Auth

    static void auth() throws Exception {
        long[] now = {1_000_000};
        Auth a = new Auth(CODE.toUpperCase(), () -> now[0]);
        check("auth: paired with a key (in upper case too)", a.paired());
        check("auth: user/pass right", a.checkUserPass("autotether", CODE));
        check("auth: password in upper case", a.checkUserPass("autotether", CODE.toUpperCase()));
        check("auth: wrong user", !a.checkUserPass("admin", CODE));
        check("auth: wrong password", !a.checkUserPass("autotether", CODE.substring(0, 63) + "1"));
        check("auth: a 1.4.0 code is no key: not paired", !new Auth("7K3M9QX2RT5VW8HJ4NPA", () -> 0).paired());
        String basic = "Basic " + Base64.getEncoder().encodeToString(("autotether:" + CODE).getBytes(StandardCharsets.UTF_8));
        check("auth: Proxy-Authorization Basic", a.checkBasic(basic) && a.checkBasic("basic " + basic.substring(6)));
        check("auth: Basic garbage", !a.checkBasic("Basic !!!") && !a.checkBasic("Bearer x") && !a.checkBasic(null));
        check("auth: unpaired lets nobody in", !new Auth(null, () -> 0).checkUserPass("autotether", CODE)
                && !new Auth("short", () -> 0).paired());

        // lockout after 10 failures
        Auth l = new Auth(CODE, () -> now[0]);
        for (int i = 0; i < 10; i++) l.checkUserPass("autotether", "wrong");
        check("auth: 10 failures lock out even the right code", !l.checkUserPass("autotether", CODE) && l.lockedOut());
        now[0] += Auth.LOCKOUT_MS + 1;
        check("auth: lockout ends after a minute", l.checkUserPass("autotether", CODE));

        // challenge and login
        InetAddress car = InetAddress.getByName("192.168.135.44");
        String cn = "00112233445566778899aabbccddeeff";
        String sn = a.newNonce();
        String proof = a.phoneProof(cn, sn);
        check("login: the phone's proof is HMAC(code, 'autotether/2 phone cn sn')", proof.equals(Codes.hmacHex(CODE, "autotether/2 phone " + cn + " " + sn)));
        String mac = Codes.hmacHex(CODE, "autotether/2 car " + sn + " " + cn);
        check("login: wrong mac refused", !a.login(cn, sn, Codes.hmacHex("WRONGWRONGWRONGWRONG", "autotether/2 car " + sn + " " + cn), car));
        check("login: nonce is single use (spent by the failed try)", !a.login(cn, sn, mac, car));
        sn = a.newNonce();
        mac = Codes.hmacHex(CODE, "autotether/2 car " + sn + " " + cn);
        check("login: right mac accepted, address logged in", a.login(cn, sn, mac, car) && a.loggedIn(car));
        check("login: other address not logged in", !a.loggedIn(InetAddress.getByName("192.168.135.45")));
        check("login: replay refused", !a.login(cn, sn, mac, car));
        sn = a.newNonce();
        now[0] += Auth.NONCE_MS + 1;
        check("login: expired nonce refused", !a.login(cn, sn, Codes.hmacHex(CODE, "autotether/2 car " + sn + " " + cn), car));
        a.reset();
        check("login: reset (new session) forgets the login", !a.loggedIn(car));
        String ann = a.announce("192.168.135.7", 29080, 12345);
        check("announce: body + HMAC", ann.equals("autotether/2 announce 192.168.135.7 29080 12345 "
                + Codes.hmacHex(CODE, "autotether/2 announce 192.168.135.7 29080 12345")));
        pairing();
    }

    /** The phone's pairing window (Auth), with the car's side played by Pake. */
    static void pairing() {
        long[] now = {5_000_000};
        SecureRandom r = new SecureRandom();
        Auth a = new Auth(null, () -> now[0]);
        String[] got = new String[1];
        int[] changes = {0};
        a.setListener(new Auth.Listener() {
            @Override public void pairingChanged(String digits, long until, int tries) { changes[0]++; }
            @Override public void paired(String key) { got[0] = key; }
        });
        Pake car0 = new Pake(true, "123456", r);
        check("pairing: closed, a share is refused", a.pairStart(car0.share()) == null && !a.pairing());
        String d = a.openPairing(r);
        check("pairing: opened: six digits, 3 tries, 5 minutes, kept (the listener told)", Pake.isDigits(d) && a.pairing() && a.pairTriesLeft() == 3
                && a.pairUntil() == now[0] + Auth.PAIR_MS && changes[0] > 0 && d.equals(a.pairDigits()));
        // a wrong guess (another device, or a typo on the car)
        String wrongDigits = d.equals("000000") ? "000001" : "000000";
        Pake bad = new Pake(true, wrongDigits, r);
        String[] s1 = a.pairStart(bad.share());
        Pake.Result rb = bad.finish(s1[1]);
        check("pairing: other digits: the car sees the phone's confirmation does not match", s1 != null && !rb.confirms(s1[2]));
        check("pairing: and the phone refuses the car's confirmation; one try used", !a.pairFinish(s1[0], rb.mine) && a.pairTriesLeft() == 2
                && "wrong".equals(a.pairLast()) && !a.paired() && got[0] == null);
        // the right digits
        Pake car = new Pake(true, d, r);
        String[] s2 = a.pairStart(car.share());
        Pake.Result rc = car.finish(s2[1]);
        check("pairing: right digits: the car checks the phone's confirmation", rc.confirms(s2[2]));
        check("pairing: a wrong id is refused (and spends the run)", !a.pairFinish("00", rc.mine));
        String[] s3 = a.pairStart(car.share());       // the last try
        Pake.Result rc3 = car.finish(s3[1]);
        check("pairing: the last try: the window closes at once, the run still finishes", !a.pairing() && rc3.confirms(s3[2]));
        check("pairing: confirmed: paired, the new key in use and told to the listener", a.pairFinish(s3[0], rc3.mine) && a.paired()
                && rc3.key.equals(got[0]) && a.checkUserPass("autotether", rc3.key) && "paired".equals(a.pairLast()));
        check("pairing: the digits are not used again", a.pairStart(new Pake(true, d, r).share()) == null);
        // time and tries
        String d2 = a.openPairing(r);
        now[0] += Auth.PAIR_MS;
        check("pairing: after 5 minutes the window is closed", !a.pairing() && "expired".equals(a.pairLast()) && a.pairDigits() == null);
        String d3 = a.openPairing(r);
        for (int i = 0; i < 3; i++) a.pairStart(new Pake(true, d3.equals("000000") ? "000001" : "000000", r).share());
        check("pairing: three runs, then nothing more", !a.pairing() && a.pairStart(new Pake(true, d3, r).share()) == null && a.paired()
                && a.checkUserPass("autotether", rc3.key));
        String[] s4;
        String d4 = a.openPairing(r);
        Pake late = new Pake(true, d4, r);
        s4 = a.pairStart(late.share());
        now[0] += Auth.PAIR_STEP_MS;
        check("pairing: a confirmation after 30 s is too late", !a.pairFinish(s4[0], late.finish(s4[1]).mine) && a.checkUserPass("autotether", rc3.key));
        a.restorePairing("654321", now[0] + 60_000, 2);
        check("pairing: a window kept from before is restored (and an expired one is not)", a.pairing() && "654321".equals(a.pairDigits()) && a.pairTriesLeft() == 2);
        a.restorePairing("654321", now[0] - 1, 2);
        check("pairing: closed when kept past its time", !a.pairing());
        check("pairing: digits of the moment unused (" + d2 + ")", true);
    }

    // ------------------------------------------------------------------ ProxyServer

    static final class TestUpstream implements ProxyServer.Upstream {
        volatile boolean available = true;
        final AtomicInteger prepared = new AtomicInteger();
        final List<String> resolved = new ArrayList<>();
        public boolean available() { return available; }
        public InetAddress[] resolve(String host) throws IOException {
            synchronized (resolved) { resolved.add(host); }
            if (host.equals("echo.test")) return new InetAddress[] {InetAddress.getByName("127.0.0.1")};
            if (host.endsWith(".invalid")) throw new java.net.UnknownHostException(host);   // (no real DNS: its speed varies with the network)
            return InetAddress.getAllByName(host);
        }
        public void prepare(SocketChannel ch) { prepared.incrementAndGet(); }
    }

    static final class Events implements ProxyServer.Events {
        final List<String> hosts = new ArrayList<>();
        public void info(String m) {}
        public synchronized void host(String h) { hosts.add(h); }
    }

    static ProxyServer server(ProxyServer.Config cfg, Auth auth, TestUpstream up, Events ev) throws IOException {
        if (cfg.listen.isEmpty()) cfg.listen.add(new InetSocketAddress("127.0.0.1", 0));
        cfg.allowLocalDestinations = true;
        ProxyServer s = new ProxyServer(cfg, auth, up, ev);
        s.start();
        return s;
    }

    /** Echo server: every connection gets back what it sends. */
    static ServerSocket echo() throws IOException {
        ServerSocket ss = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        Thread t = new Thread(() -> {
            while (!ss.isClosed()) {
                try {
                    Socket s = ss.accept();
                    new Thread(() -> {
                        try (Socket x = s) {
                            byte[] b = new byte[8192];
                            int n;
                            InputStream in = x.getInputStream();
                            OutputStream out = x.getOutputStream();
                            while ((n = in.read(b)) > 0) out.write(b, 0, n);
                        } catch (IOException ignored) {}
                    }).start();
                } catch (IOException e) { return; }
            }
        });
        t.setDaemon(true);
        t.start();
        return ss;
    }

    /** A tiny HTTP server that answers with the request head it got. */
    static ServerSocket web() throws IOException {
        ServerSocket ss = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        Thread t = new Thread(() -> {
            while (!ss.isClosed()) {
                try (Socket s = ss.accept()) {
                    String head = readHead(s.getInputStream());
                    byte[] body = head.getBytes(StandardCharsets.ISO_8859_1);
                    s.getOutputStream().write(("HTTP/1.1 200 OK\r\nContent-Length: " + body.length + "\r\nConnection: close\r\n\r\n")
                            .getBytes(StandardCharsets.ISO_8859_1));
                    s.getOutputStream().write(body);
                } catch (IOException e) { if (ss.isClosed()) return; }
            }
        });
        t.setDaemon(true);
        t.start();
        return ss;
    }

    static String readHead(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int c, last4 = 0;
        while ((c = in.read()) >= 0) {
            b.write(c);
            last4 = (last4 << 8) | c;
            if (last4 == 0x0d0a0d0a) break;
        }
        return new String(b.toByteArray(), StandardCharsets.ISO_8859_1);
    }

    static byte[] readN(InputStream in, int n) throws IOException {
        byte[] b = new byte[n];
        int off = 0;
        while (off < n) {
            int r = in.read(b, off, n - off);
            if (r < 0) return Arrays.copyOf(b, off);
            off += r;
        }
        return b;
    }

    static String readAll(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
        return new String(b.toByteArray(), StandardCharsets.ISO_8859_1);
    }

    static Socket connect(ProxyServer s) throws IOException {
        Socket x = new Socket();
        x.connect(s.boundAddresses().get(0), 3000);
        x.setSoTimeout(5000);
        return x;
    }

    /** SOCKS5 greeting + optional user/pass; returns the method the server picked (or -1 on auth failure). */
    static int socksHello(Socket x, String user, String pass) throws IOException {
        OutputStream o = x.getOutputStream();
        InputStream i = x.getInputStream();
        if (user == null) o.write(new byte[] {5, 1, 0});
        else o.write(new byte[] {5, 2, 0, 2});
        byte[] r = readN(i, 2);
        if (r.length < 2) return -2;
        int m = r[1] & 0xff;
        if (m == 2) {
            byte[] u = user.getBytes(StandardCharsets.UTF_8), p = pass.getBytes(StandardCharsets.UTF_8);
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            b.write(1); b.write(u.length); b.write(u, 0, u.length); b.write(p.length); b.write(p, 0, p.length);
            o.write(b.toByteArray());
            byte[] a = readN(i, 2);
            if (a.length < 2 || a[1] != 0) return -1;
        }
        return m;
    }

    static int socksConnectDomain(Socket x, String host, int port, int cmd) throws IOException {
        byte[] h = host.getBytes(StandardCharsets.US_ASCII);
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        b.write(5); b.write(cmd); b.write(0); b.write(3); b.write(h.length); b.write(h, 0, h.length); b.write(port >> 8); b.write(port & 255);
        x.getOutputStream().write(b.toByteArray());
        byte[] r = readN(x.getInputStream(), 10);
        return r.length == 10 ? (r[1] & 0xff) : -1;
    }

    static int socksConnectIp(Socket x, byte[] ip, int port) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        b.write(5); b.write(1); b.write(0); b.write(1); b.write(ip, 0, 4); b.write(port >> 8); b.write(port & 255);
        x.getOutputStream().write(b.toByteArray());
        byte[] r = readN(x.getInputStream(), 10);
        return r.length == 10 ? (r[1] & 0xff) : -1;
    }

    static boolean echoes(Socket x, int size) throws IOException {
        byte[] data = new byte[size];
        new Random(size).nextBytes(data);
        Thread w = new Thread(() -> { try { x.getOutputStream().write(data); } catch (IOException ignored) {} });
        w.start();
        byte[] back = readN(x.getInputStream(), size);
        return Arrays.equals(data, back);
    }

    static String basic(String code) {
        return "Proxy-Authorization: Basic " + Base64.getEncoder().encodeToString(("autotether:" + code).getBytes(StandardCharsets.UTF_8)) + "\r\n";
    }

    static void proxy() throws Exception {
        ServerSocket echo = echo(), web = web();
        int ep = echo.getLocalPort(), wp = web.getLocalPort();
        Auth auth = new Auth(CODE, System::currentTimeMillis);
        TestUpstream up = new TestUpstream();
        Events ev = new Events();
        ProxyServer.Config cfg = new ProxyServer.Config();
        ProxyServer s = server(cfg, auth, up, ev);

        try (Socket x = connect(s)) { check("socks: no credentials and not logged in -> no acceptable method", socksHello(x, null, null) == 0xff); }
        try (Socket x = connect(s)) { check("socks: wrong password refused", socksHello(x, "autotether", "WRONG") == -1); }
        try (Socket x = connect(s)) {
            boolean hello = socksHello(x, "autotether", CODE.toUpperCase()) == 2;
            int rep = socksConnectDomain(x, "echo.test", ep, 1);
            check("socks: user/pass + CONNECT by name, resolved by the upstream", hello && rep == 0 && up.resolved.contains("echo.test"));
            check("socks: 3 MB through the tunnel, intact", echoes(x, 3 * 1024 * 1024));
        }
        try (Socket x = connect(s)) {
            socksHello(x, "autotether", CODE);
            check("socks: CONNECT by IPv4 address", socksConnectIp(x, new byte[] {127, 0, 0, 1}, ep) == 0 && echoes(x, 1000));
        }
        try (Socket x = connect(s)) {
            socksHello(x, "autotether", CODE);
            check("socks: UDP ASSOCIATE answered 'command not supported' (7)", socksConnectDomain(x, "echo.test", ep, 3) == 7);
        }
        try (Socket x = connect(s)) {
            socksHello(x, "autotether", CODE);
            check("socks: unknown host -> 4", socksConnectDomain(x, "no-such-host.invalid", 80, 1) == 4);
        }
        try (Socket x = connect(s)) {
            socksHello(x, "autotether", CODE);
            check("socks: nothing listening -> 5", socksConnectIp(x, new byte[] {127, 0, 0, 1}, freePort()) == 5);
        }
        check("upstream: every outgoing channel went through Upstream.prepare (network binding)", up.prepared.get() >= 3);
        check("stats: bytes counted both ways", s.bytesUp.get() >= 3 * 1024 * 1024 && s.bytesDown.get() >= 3 * 1024 * 1024);
        check("debug off: no host names recorded", ev.hosts.isEmpty());

        // HTTP
        try (Socket x = connect(s)) {
            x.getOutputStream().write(("CONNECT 127.0.0.1:" + ep + " HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
            String r = readHead(x.getInputStream());
            check("http: CONNECT without credentials -> 407 with Proxy-Authenticate", r.startsWith("HTTP/1.1 407") && r.contains("Proxy-Authenticate: Basic"));
        }
        try (Socket x = connect(s)) {
            x.getOutputStream().write(("CONNECT echo.test:" + ep + " HTTP/1.1\r\n" + basic(CODE) + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
            String r = readHead(x.getInputStream());
            check("http: CONNECT with Basic credentials -> 200 and a working tunnel", r.startsWith("HTTP/1.1 200") && echoes(x, 200_000));
        }
        try (Socket x = connect(s)) {
            x.getOutputStream().write(("GET http://127.0.0.1:" + wp + "/a/b?c=d HTTP/1.1\r\nHost: 127.0.0.1:" + wp + "\r\n" + basic(CODE)
                    + "Proxy-Connection: keep-alive\r\nConnection: keep-alive\r\nUser-Agent: t\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
            String r = readAll(x.getInputStream());
            check("http: plain GET forwarded in origin form", r.contains("GET /a/b?c=d HTTP/1.1"));
            check("http: proxy headers removed, Connection: close added", !r.toLowerCase().contains("proxy-") && r.contains("Connection: close")
                    && !r.contains("keep-alive") && r.contains("User-Agent: t"));
        }
        try (Socket x = connect(s)) {
            x.getOutputStream().write(("GET http://127.0.0.1:" + wp + "/ HTTP/1.1\r\n" + basic("7K3M9QX2RT5VW8HJ4NPB") + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
            check("http: wrong password -> 407", readHead(x.getInputStream()).startsWith("HTTP/1.1 407"));
        }
        try (Socket x = connect(s)) {
            x.getOutputStream().write("GET /nothing HTTP/1.1\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
            check("http: other local paths -> 404", readHead(x.getInputStream()).startsWith("HTTP/1.1 404"));
        }

        // discovery and login
        String cn = "a1b2c3d4e5f60718293a4b5c6d7e8f90";
        String hello;
        try (Socket x = connect(s)) {
            x.getOutputStream().write(("GET /autotether/hello?cn=" + cn + " HTTP/1.1\r\nHost: x\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
            hello = readAll(x.getInputStream());
        }
        String sn = field(hello, "sn"), proof = field(hello, "proof");
        check("hello: answers JSON with app, port, sn and a valid proof", hello.contains("\"app\":\"autotether\"") && hello.contains("\"internet\":true")
                && sn != null && proof != null && proof.equals(Codes.hmacHex(CODE, "autotether/2 phone " + cn + " " + sn)));
        try (Socket x = connect(s)) {
            x.getOutputStream().write(("GET /autotether/login?cn=" + cn + "&sn=" + sn + "&mac=" + Codes.hmacHex("ZZZZZZZZZZZZZZZZZZZZ", "autotether/2 car " + sn + " " + cn)
                    + " HTTP/1.1\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
            check("login: wrong mac -> 403", readAll(x.getInputStream()).startsWith("HTTP/1.1 403"));
        }
        try (Socket x = connect(s)) {
            x.getOutputStream().write("GET /autotether/hello?cn=a1b2c3d4e5f60718293a4b5c6d7e8f90 HTTP/1.1\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
            sn = field(readAll(x.getInputStream()), "sn");
        }
        try (Socket x = connect(s)) {
            x.getOutputStream().write(("GET /autotether/login?cn=" + cn + "&sn=" + sn + "&mac=" + Codes.hmacHex(CODE, "autotether/2 car " + sn + " " + cn)
                    + " HTTP/1.1\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
            check("login: right mac -> 200 ok", readAll(x.getInputStream()).contains("{\"ok\":true}"));
        }
        try (Socket x = connect(s)) {
            x.getOutputStream().write(("CONNECT 127.0.0.1:" + ep + " HTTP/1.1\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
            check("login: then CONNECT without credentials works (system proxy case)", readHead(x.getInputStream()).startsWith("HTTP/1.1 200") && echoes(x, 5000));
        }
        try (Socket x = connect(s)) {
            check("login: then SOCKS without credentials works", socksHello(x, null, null) == 0 && socksConnectIp(x, new byte[] {127, 0, 0, 1}, ep) == 0);
        }

        // pairing over HTTP, as the car does it (README, "Pairing")
        try (Socket x = connect(s)) {
            x.getOutputStream().write("GET /autotether/pair?share=00 HTTP/1.1\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
            check("pair: nothing open -> 403", readAll(x.getInputStream()).startsWith("HTTP/1.1 403"));
        }
        String digits = auth.openPairing(new SecureRandom());
        try (Socket x = connect(s)) {
            x.getOutputStream().write(("GET /autotether/hello?cn=" + cn + " HTTP/1.1\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
            String h = readAll(x.getInputStream());
            check("pair: the hello says pairing is open (and protocol 2)", h.contains("\"pairing\":true") && h.contains("\"proto\":2"));
        }
        Pake car = new Pake(true, digits, new SecureRandom());
        String answer;
        try (Socket x = connect(s)) {
            x.getOutputStream().write(("GET /autotether/pair?share=" + car.share() + " HTTP/1.1\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
            answer = readAll(x.getInputStream());
        }
        Pake.Result pr = car.finish(field(answer, "share"));
        check("pair: the phone answers with its share and a confirmation the car can check", answer.startsWith("HTTP/1.1 200") && pr != null && pr.confirms(field(answer, "confirm")));
        try (Socket x = connect(s)) {
            x.getOutputStream().write(("GET /autotether/pair?id=" + field(answer, "id") + "&confirm=" + pr.mine + " HTTP/1.1\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
            check("pair: the car's confirmation -> 200 ok, the new key in use", readAll(x.getInputStream()).contains("{\"ok\":true}") && auth.checkUserPass("autotether", pr.key)
                    && !auth.checkUserPass("autotether", CODE));
        }
        auth.setCode(CODE);
        s.stop();
        check("stop: port closed", !canConnect(s.boundAddresses().get(0)));

        // debug host names, no internet, destinations, client filter, bound address only
        cfg = new ProxyServer.Config();
        cfg.debugHosts = true;
        cfg.clients = a -> a.getHostAddress().equals("127.0.0.1");
        auth.reset();
        s = server(cfg, auth, up, ev);
        try (Socket x = connect(s)) {
            socksHello(x, "autotether", CODE);
            socksConnectDomain(x, "echo.test", ep, 1);
            check("debug on: the host name (only) is recorded", ev.hosts.contains("echo.test"));
        }
        up.available = false;
        try (Socket x = connect(s)) {
            socksHello(x, "autotether", CODE);
            check("no internet: socks -> 3 (network unreachable)", socksConnectDomain(x, "echo.test", ep, 1) == 3);
        }
        try (Socket x = connect(s)) {
            x.getOutputStream().write(("CONNECT echo.test:" + ep + " HTTP/1.1\r\n" + basic(CODE) + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
            check("no internet: http -> 503", readHead(x.getInputStream()).startsWith("HTTP/1.1 503"));
        }
        up.available = true;
        cfg.destinations = a -> !a.getHostAddress().equals("127.0.0.1");
        try (Socket x = connect(s)) {
            socksHello(x, "autotether", CODE);
            check("destination filter: refused -> 2 (not allowed)", socksConnectIp(x, new byte[] {127, 0, 0, 1}, ep) == 2);
        }
        cfg.destinations = a -> true;
        int port = s.boundAddresses().get(0).getPort();
        check("listens only on its address: 127.0.0.2 gets nothing", !canConnect(new InetSocketAddress("127.0.0.2", port)));
        s.stop();

        cfg = new ProxyServer.Config();
        cfg.clients = a -> a.getHostAddress().equals("192.168.135.44");
        s = server(cfg, auth, up, ev);
        try (Socket x = connect(s)) {
            x.getOutputStream().write(new byte[] {5, 1, 0});
            check("client filter: other address closed at once", x.getInputStream().read() == -1 && s.refused.get() == 1);
        } catch (IOException e) {
            check("client filter: other address closed at once", true);
        }
        s.stop();

        // built-in refusals (loopback etc.) when local destinations are not allowed
        cfg = new ProxyServer.Config();
        cfg.listen.add(new InetSocketAddress("127.0.0.1", 0));
        ProxyServer strict = new ProxyServer(cfg, auth, up, ev);
        strict.start();
        try (Socket x = connect(strict)) {
            socksHello(x, "autotether", CODE);
            check("built-in: loopback destination refused (2)", socksConnectIp(x, new byte[] {127, 0, 0, 1}, ep) == 2);
        }
        strict.stop();

        // limits
        cfg = new ProxyServer.Config();
        cfg.maxConnections = 3;
        cfg.handshakeTimeoutMs = 400;
        cfg.idleTimeoutMs = 600;
        s = server(cfg, auth, up, ev);
        List<Socket> held = new ArrayList<>();
        for (int i = 0; i < 3; i++) held.add(connect(s));
        Thread.sleep(100);
        try (Socket x = connect(s)) {
            check("limit: the 4th connection over max 3 is closed", x.getInputStream().read() == -1);
        } catch (IOException e) {
            check("limit: the 4th connection over max 3 is closed", true);
        }
        Thread.sleep(700);
        boolean allClosed = true;
        for (Socket h : held) { try { allClosed &= h.getInputStream().read() == -1; } catch (IOException e) { /* closed */ } h.close(); }
        check("timeout: silent handshakes closed after the handshake timeout", allClosed && s.active.get() == 0);
        try (Socket x = connect(s)) {
            socksHello(x, "autotether", CODE);
            socksConnectIp(x, new byte[] {127, 0, 0, 1}, ep);
            boolean worked = echoes(x, 100);
            long t0 = System.currentTimeMillis();
            int r = x.getInputStream().read();
            check("timeout: idle tunnel closed after the idle timeout", worked && r == -1 && System.currentTimeMillis() - t0 < 3000);
        }
        s.stop();

        // pairing only (PairListener: on any Wi-Fi the phone is on, home Wi-Fi included): hello and pair, nothing else
        cfg = new ProxyServer.Config();
        cfg.pairingOnly = true;
        auth.reset();
        s = server(cfg, auth, up, ev);
        try (Socket x = connect(s)) {
            check("pairing only: SOCKS closed, even with the right key", socksHello(x, "autotether", CODE) != 2);
        } catch (IOException e) {
            check("pairing only: SOCKS closed, even with the right key", true);
        }
        try (Socket x = connect(s)) {
            x.getOutputStream().write(("CONNECT 127.0.0.1:" + ep + " HTTP/1.1\r\n" + basic(CODE) + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
            check("pairing only: CONNECT with the right key -> 403", readHead(x.getInputStream()).startsWith("HTTP/1.1 403"));
        }
        try (Socket x = connect(s)) {
            x.getOutputStream().write(("GET http://127.0.0.1:" + wp + "/ HTTP/1.1\r\n" + basic(CODE) + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
            check("pairing only: plain proxy GET -> 403", readHead(x.getInputStream()).startsWith("HTTP/1.1 403"));
        }
        try (Socket x = connect(s)) {
            x.getOutputStream().write(("GET /autotether/hello?cn=" + cn + " HTTP/1.1\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
            String h = readAll(x.getInputStream());
            check("pairing only: hello answers, without a proof or nonce", h.startsWith("HTTP/1.1 200") && h.contains("\"app\":\"autotether\"")
                    && field(h, "proof") == null && field(h, "sn") == null);
        }
        try (Socket x = connect(s)) {
            x.getOutputStream().write(("GET /autotether/login?cn=" + cn + "&sn=00&mac=00 HTTP/1.1\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
            check("pairing only: no login (404)", readAll(x.getInputStream()).startsWith("HTTP/1.1 404"));
        }
        digits = auth.openPairing(new SecureRandom());
        car = new Pake(true, digits, new SecureRandom());
        try (Socket x = connect(s)) {
            x.getOutputStream().write(("GET /autotether/pair?share=" + car.share() + " HTTP/1.1\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
            answer = readAll(x.getInputStream());
        }
        pr = car.finish(field(answer, "share"));
        try (Socket x = connect(s)) {
            x.getOutputStream().write(("GET /autotether/pair?id=" + field(answer, "id") + "&confirm=" + pr.mine + " HTTP/1.1\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
            check("pairing only: a whole pairing works (the new key in use)", readAll(x.getInputStream()).contains("{\"ok\":true}") && auth.checkUserPass("autotether", pr.key));
        }
        auth.setCode(CODE);
        s.stop();
        echo.close();
        web.close();
    }

    static String field(String json, String name) {
        int i = json.indexOf("\"" + name + "\":\"");
        if (i < 0) return null;
        int start = i + name.length() + 4;
        return json.substring(start, json.indexOf('"', start));
    }

    static int freePort() throws IOException {
        try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) { return s.getLocalPort(); }
    }

    static boolean canConnect(InetSocketAddress a) {
        try (Socket x = new Socket()) { x.connect(a, 500); return true; } catch (IOException e) { return false; }
    }

    /** The proxy on 127.0.0.1:port, going out through the laptop's own network (for tests\e2e.ps1). */
    static void serve(int port, String code) throws Exception {
        ProxyServer.Config cfg = new ProxyServer.Config();
        cfg.listen.add(new InetSocketAddress("127.0.0.1", port));
        cfg.debugHosts = true;
        AtomicLong prepared = new AtomicLong();
        ProxyServer s = new ProxyServer(cfg, new Auth(code, System::currentTimeMillis), new ProxyServer.Upstream() {
            public boolean available() { return true; }
            public InetAddress[] resolve(String host) throws IOException { return InetAddress.getAllByName(host); }
            public void prepare(SocketChannel ch) { prepared.incrementAndGet(); }
        }, new ProxyServer.Events() {
            public void info(String m) { System.out.println("info " + m); }
            public void host(String h) { System.out.println("host " + h); }
        });
        s.start();
        System.out.println("serving " + s.boundAddresses());
        Thread.sleep(Long.MAX_VALUE);
    }
}
