package dev.autotether.car;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** The phone app's car-side contract (..\..\README.md), with its test vectors. */
public class ContractTest {
    static final String CODE = "0f1e2d3c4b5a69788796a5b4c3d2e1f00f1e2d3c4b5a69788796a5b4c3d2e1f0";
    static final String OTHER = "1f1e2d3c4b5a69788796a5b4c3d2e1f00f1e2d3c4b5a69788796a5b4c3d2e1f0";
    static final String CN = "00112233445566778899aabbccddeeff";
    static final String SN = "ffeeddccbbaa99887766554433221100";

    @Test public void hmac_vector() {
        assertEquals("f7bc83f430538424b13298e6aa6fb143ef4d59a14946175997479dbc2d1a3cd8", Contract.hmacHex("key", "The quick brown fox jumps over the lazy dog"));
    }

    @Test public void hex() {
        assertEquals("00ff7f80", Contract.hex(new byte[] { 0, -1, 127, -128 }));
    }

    @Test public void key_normalised() {
        assertEquals(CODE, Contract.normalize(" " + CODE.toUpperCase() + "\n"));
        assertNull(Contract.normalize(CODE.substring(1)));
        assertNull("a 0.4.0 code is no key", Contract.normalize("7K3M9QX2RT5VW8HJ4NPA"));
        assertNull(Contract.normalize(CODE.replace('0', 'g')));
        assertNull(Contract.normalize(null));
    }

    @Test public void announce_checked() {
        String payload = "autotether/2 announce 192.168.43.7 29080 1800000000000";
        String line = payload + " " + Contract.hmacHex(CODE, payload);
        Contract.Phone p = Contract.announce(line, "192.168.43.7", CODE);
        assertNotNull(p);
        assertEquals("192.168.43.7:29080", p.toString());
        assertNotNull("upper-case mac", Contract.announce(payload + " " + Contract.hmacHex(CODE, payload).toUpperCase(), "192.168.43.7", CODE));
        assertNull("another source", Contract.announce(line, "192.168.43.8", CODE));
        assertEquals("one of two", CODE, Contract.announce(line, "192.168.43.7", java.util.Arrays.asList(OTHER, CODE)).key);
        assertNull("another code", Contract.announce(line, "192.168.43.7", OTHER));
        assertNull("not one", Contract.announce("hello", "192.168.43.7", CODE));
        assertNull("a bad port", Contract.announce("autotether/2 announce 192.168.43.7 70000 1 " + Contract.hmacHex(CODE, "autotether/2 announce 192.168.43.7 70000 1"), "192.168.43.7", CODE));
    }

    static String helloBody(String code, boolean loggedIn) {
        String proof = Contract.hmacHex(code, "autotether/2 phone " + CN + " " + SN);
        return "{\"app\":\"autotether\",\"proto\":2,\"pairing\":false,\"port\":29080,\"paired\":true,\"internet\":true,\"loggedIn\":" + loggedIn + ",\"you\":\"192.168.43.1\",\"sn\":\"" + SN + "\",\"proof\":\"" + proof + "\"}";
    }

    @Test public void hello_proofChecked() {
        java.util.List<String> two = java.util.Arrays.asList(OTHER, CODE);       // two paired phones: the proof says which one answers
        assertEquals(CODE, Contract.hello(helloBody(CODE, false), two, CN).key);
        assertEquals(OTHER, Contract.hello(helloBody(OTHER, false), two, CN).key);
        Contract.Hello h = Contract.hello(helloBody(CODE, false), CODE, CN);
        assertTrue(h.why, h.ok);
        assertEquals(SN, h.sn);
        assertTrue(h.internet);
        assertFalse(h.loggedIn);
        assertTrue(Contract.hello(helloBody(CODE, true), CODE, CN).loggedIn);
        assertFalse("another code", Contract.hello(helloBody(CODE, false), OTHER, CN).ok);
        assertFalse("another cn", Contract.hello(helloBody(CODE, false), CODE, "00112233445566778899aabbccddeef0").ok);
        assertFalse("not paired", Contract.hello(helloBody(CODE, false).replace("\"paired\":true", "\"paired\":false"), CODE, CN).ok);
        assertFalse("another app", Contract.hello("{\"app\":\"other\"}", CODE, CN).ok);
        Contract.Hello old = Contract.hello(helloBody(CODE, false).replace("\"proto\":2", "\"proto\":1"), CODE, CN);
        assertTrue("an older phone app (1.4.0, protocol 1): said so", !old.ok && old.older);
        assertFalse("a newer protocol", Contract.hello(helloBody(CODE, false).replace("\"proto\":2", "\"proto\":3"), CODE, CN).ok);
        assertFalse("not JSON", Contract.hello("<html>", CODE, CN).ok);
    }

    @Test public void hello_forPairing() {
        Contract.Hello h = Contract.hello(helloBody(CODE, false).replace("\"pairing\":false", "\"pairing\":true"), (String) null, "");
        assertTrue("read without a key: pairing open", h.pairing && !h.ok);
        assertFalse(Contract.hello(helloBody(CODE, false), (String) null, "").pairing);
    }

    @Test public void pair_messages() {
        assertEquals("/autotether/pair?share=ab", Contract.pairStartPath("ab"));
        assertEquals("/autotether/pair?id=01&confirm=02", Contract.pairFinishPath("01", "02"));
        String id = "0123456789abcdef0123456789abcdef", confirm = CODE;
        String[] a = Contract.pairAnswer("{\"ok\":true,\"id\":\"" + id + "\",\"share\":\"" + "ab" + "\",\"confirm\":\"" + confirm + "\"}");
        assertNotNull(a);
        assertEquals(id, a[0]);
        assertEquals(confirm, a[2]);
        assertNull(Contract.pairAnswer("{\"ok\":false}"));
        assertNull(Contract.pairAnswer("<html>"));
    }

    @Test public void login_path() {
        assertEquals("/autotether/login?cn=" + CN + "&sn=" + SN + "&mac=" + Contract.hmacHex(CODE, "autotether/2 car " + SN + " " + CN), Contract.loginPath(CODE, CN, SN));
        assertEquals("/autotether/hello?cn=" + CN, Contract.helloPath(CN));
    }

    @Test public void http_parts() {
        String raw = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n\r\n{\"ok\":true}";
        assertEquals(200, Contract.status(raw));
        assertEquals("{\"ok\":true}", Contract.body(raw));
        assertEquals(-1, Contract.status(null));
        assertEquals(-1, Contract.status("SSH-2.0-x"));
        assertEquals(403, Contract.status("HTTP/1.1 403 Forbidden\r\n\r\n"));
    }
}
