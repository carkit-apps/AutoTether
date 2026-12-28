package dev.autotether.car.vpn;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.nio.charset.StandardCharsets;

import dev.autotether.car.Discovery;

/** The car's side of a SOCKS5 CONNECT, byte by byte. */
public class Socks5Test {
    static final String CODE = "7K3M9QX2RT5VW8HJ4NPA";

    static byte[] b(int... v) { byte[] r = new byte[v.length]; for (int i = 0; i < v.length; i++) r[i] = (byte) v[i]; return r; }

    @Test public void noAuth_name() {
        Socks5 s = new Socks5("example.com", 0, 443, CODE);
        assertArrayEquals(b(5, 2, 0, 2), s.start());
        byte[] req = s.feed(b(5, 0), 0, 2);
        byte[] want = new byte[7 + 11];
        want[0] = 5; want[1] = 1; want[3] = 3; want[4] = 11;
        System.arraycopy("example.com".getBytes(StandardCharsets.US_ASCII), 0, want, 5, 11);
        want[16] = 1; want[17] = (byte) 0xbb;
        assertArrayEquals(want, req);
        assertEquals(0, s.feed(b(5, 0, 0, 1, 1, 2, 3, 4, 0, 80), 0, 10).length);
        assertTrue(s.done());
        assertEquals(0, s.reply());
        assertEquals(0, s.rest().length);
    }

    @Test public void userPass_address_answerInPieces_dataAfter() {
        Socks5 s = new Socks5(null, Discovery.toInt("1.2.3.4"), 80, CODE);
        s.start();
        byte[] auth = s.feed(b(5), 0, 1);
        assertEquals(0, auth.length);
        auth = s.feed(b(2), 0, 1);
        assertEquals(1, auth[0]);
        assertEquals(10, auth[1]);
        assertEquals("autotether", new String(auth, 2, 10, StandardCharsets.US_ASCII));
        assertEquals(20, auth[12]);
        assertEquals(CODE, new String(auth, 13, 20, StandardCharsets.US_ASCII));
        byte[] req = s.feed(b(1, 0), 0, 2);
        assertArrayEquals(b(5, 1, 0, 1, 1, 2, 3, 4, 0, 80), req);
        s.feed(b(5, 0, 0, 3, 4, 'a', 'b'), 0, 7);
        assertFalse(s.done());
        s.feed(b('c', 'd', 0, 80, 'H', 'I'), 0, 6);
        assertTrue(s.done());
        assertArrayEquals(b('H', 'I'), s.rest());
    }

    @Test public void refusals() {
        Socks5 s = new Socks5("x.test", 0, 1, CODE);
        s.start();
        s.feed(b(5, 0xff), 0, 2);
        assertTrue(s.failed());
        assertTrue(s.why().contains("credentials"));

        s = new Socks5("x.test", 0, 1, CODE);
        s.start();
        s.feed(b(5, 2), 0, 2);
        s.feed(b(1, 1), 0, 2);
        assertTrue(s.failed());

        s = new Socks5("x.test", 0, 1, CODE);
        s.start();
        s.feed(b(5, 0), 0, 2);
        s.feed(b(5, 3, 0, 1, 0, 0, 0, 0, 0, 0), 0, 10);
        assertTrue(s.failed());
        assertEquals(3, s.reply());
        assertTrue(s.why().contains("no internet"));

        s = new Socks5("x.test", 0, 1, null);
        assertArrayEquals(b(5, 1, 0), s.start());
        s.feed(b(5, 2), 0, 2);
        assertTrue("no code: user/password cannot be answered", s.failed());

        s = new Socks5("x.test", 0, 1, CODE);
        s.start();
        s.feed(b(4, 0), 0, 2);
        assertTrue(s.failed());
    }
}
