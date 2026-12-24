package dev.autotether.car.vpn;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import dev.autotether.car.Discovery;

/**
 * The VPN's packet path end to end on the desk: a pretend app (TCP segments written by hand, as the head unit's
 * kernel would send them through the tun device), TcpEngine, and a small SOCKS5 server standing in for the phone.
 */
public class TcpEngineTest {
    static final String CODE = "7K3M9QX2RT5VW8HJ4NPA";
    static final int APP = Discovery.toInt("198.19.0.1");

    /** The pretend phone: SOCKS5 with no-auth or user/password; destinations by name or address. */
    static final class Phone {
        final ServerSocket ss;
        volatile boolean requireAuth;
        volatile int refuse;                     // a SOCKS reply code other than 0 to give
        final List<String> requests = new CopyOnWriteArrayList<>();
        final LinkedBlockingQueue<byte[]> received = new LinkedBlockingQueue<>();
        volatile byte[] serve;                   // what "big.test" sends, then closes

        Phone() throws IOException {
            ss = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
            Thread t = new Thread(() -> {
                while (!ss.isClosed()) {
                    try { Socket s = ss.accept(); new Thread(() -> handle(s)).start(); } catch (IOException e) { return; }
                }
            });
            t.setDaemon(true);
            t.start();
        }

        int port() { return ss.getLocalPort(); }

        void handle(Socket s) {
            try (Socket x = s) {
                DataInputStream in = new DataInputStream(x.getInputStream());
                OutputStream out = x.getOutputStream();
                int ver = in.read(), n = in.read();
                byte[] methods = new byte[n];
                in.readFully(methods);
                boolean noAuth = false, up = false;
                for (byte m : methods) { if (m == 0) noAuth = true; if (m == 2) up = true; }
                if (requireAuth || !noAuth) {
                    if (!up) { out.write(new byte[] { 5, (byte) 0xff }); return; }
                    out.write(new byte[] { 5, 2 });
                    in.read();
                    byte[] u = new byte[in.read()]; in.readFully(u);
                    byte[] p = new byte[in.read()]; in.readFully(p);
                    boolean ok = "autotether".equals(new String(u, StandardCharsets.US_ASCII)) && CODE.equals(new String(p, StandardCharsets.US_ASCII));
                    out.write(new byte[] { 1, (byte) (ok ? 0 : 1) });
                    if (!ok) return;
                } else {
                    out.write(new byte[] { 5, 0 });
                }
                in.read(); in.read(); in.read();
                int atyp = in.read();
                String dest;
                if (atyp == 3) { byte[] h = new byte[in.read()]; in.readFully(h); dest = new String(h, StandardCharsets.US_ASCII); }
                else { byte[] a = new byte[4]; in.readFully(a); dest = InetAddress.getByAddress(a).getHostAddress(); }
                int port = in.readUnsignedShort();
                requests.add(dest + ":" + port);
                if (refuse != 0) { out.write(new byte[] { 5, (byte) refuse, 0, 1, 0, 0, 0, 0, 0, 0 }); return; }
                out.write(new byte[] { 5, 0, 0, 1, 127, 0, 0, 1, 0, 1 });
                out.flush();
                if (dest.equals("big.test")) {
                    out.write(serve);
                    out.flush();
                    x.shutdownOutput();
                    while (in.read() >= 0) { }
                    return;
                }
                // echo, upper case, until the car's side ends; then end too
                byte[] buf = new byte[8192];
                int r;
                ByteArrayOutputStream all = new ByteArrayOutputStream();
                while ((r = in.read(buf)) > 0) {
                    all.write(buf, 0, r);
                    out.write(new String(buf, 0, r, StandardCharsets.ISO_8859_1).toUpperCase().getBytes(StandardCharsets.ISO_8859_1));
                    out.flush();
                }
                received.add(all.toByteArray());
            } catch (IOException ignored) { }
        }
    }

    Phone phone;
    TcpEngine engine;
    FakeDns dns;
    Thread thread;
    final LinkedBlockingQueue<byte[]> tun = new LinkedBlockingQueue<>();

    @Before public void up() throws IOException {
        phone = new Phone();
        dns = new FakeDns(Cidr.parse("198.19.0.0/16"));
        engine = new TcpEngine(tun::add, dns, new InetSocketAddress("127.0.0.1", phone.port()), CODE, s -> true, line -> { });
        engine.rtoMinMs = 150;
        thread = new Thread(engine);
        thread.start();
    }

    @After public void down() throws Exception {
        engine.stop();
        thread.join(3000);
        phone.ss.close();
    }

    // ------------------------------------------------------------------ the pretend app

    final class App {
        final int port, dst, dport;
        int seq = new Random().nextInt(), ack;
        int window = 65535;

        App(int dst, int dport) { this.port = 40000 + new Random().nextInt(20000); this.dst = dst; this.dport = dport; }

        void send(int flags, byte[] data) {
            byte[] p = Packet.tcp(APP, port, dst, dport, seq, ack, flags, window, (flags & Packet.SYN) != 0 ? 1460 : 0, data, 0, data == null ? 0 : data.length);
            engine.receive(p, p.length);
            seq += (data == null ? 0 : data.length) + ((flags & (Packet.SYN | Packet.FIN)) != 0 ? 1 : 0);
        }

        /** The next segment for this connection (checksums verified), or null after ms. */
        Packet.Ip next(long ms) throws InterruptedException {
            long end = System.currentTimeMillis() + ms;
            while (true) {
                long left = end - System.currentTimeMillis();
                if (left <= 0) return null;
                byte[] b = tun.poll(left, TimeUnit.MILLISECONDS);
                if (b == null) return null;
                Packet.Ip p = Packet.parse(b, b.length);
                if (p == null || p.protocol != Packet.TCP || p.dstPort != port) continue;
                assertEquals("IP checksum", 0, Packet.checksum(b, 0, 20, 0));
                assertEquals("TCP checksum", 0, Packet.transportChecksum(b, Packet.TCP, p.src, p.dst, 20, p.length - 20));
                assertEquals(dst, p.src);
                return p;
            }
        }

        /** SYN, the SYN-ACK, ACK. */
        Packet.Ip connect() throws InterruptedException {
            send(Packet.SYN, null);
            Packet.Ip sa = next(5000);
            assertNotNull("no SYN-ACK", sa);
            if (sa.has(Packet.RST)) return sa;
            assertTrue(sa.has(Packet.SYN) && sa.has(Packet.ACK));
            assertEquals(seq, sa.ack);
            assertEquals(TcpEngine.MSS, sa.mss);
            ack = sa.seq + 1;
            send(Packet.ACK, null);
            return sa;
        }

        /** Reads segments in order (acking each), until FIN or ms; what arrived. */
        byte[] readAll(long ms, boolean[] fin) throws InterruptedException {
            ByteArrayOutputStream got = new ByteArrayOutputStream();
            long end = System.currentTimeMillis() + ms;
            while (System.currentTimeMillis() < end) {
                Packet.Ip p = next(end - System.currentTimeMillis());
                if (p == null) break;
                if (p.seq == ack && p.dataLength > 0) {
                    got.write(p.buf, p.dataOffset, p.dataLength);
                    ack += p.dataLength;
                }
                if (p.has(Packet.FIN) && p.seq + p.dataLength == ack) {
                    ack++;
                    send(Packet.ACK, null);
                    if (fin != null) fin[0] = true;
                    break;
                }
                send(Packet.ACK, null);
            }
            return got.toByteArray();
        }
    }

    int resolve(String name) {
        byte[] q = FakeDns.query(99, name, FakeDns.QTYPE_A);
        byte[] u = Packet.udp(APP, 5353, dns.dnsAddress(), 53, q, 0, q.length);
        engine.receive(u, u.length);
        try {
            while (true) {
                byte[] b = tun.poll(3, TimeUnit.SECONDS);
                assertNotNull("no DNS answer", b);
                Packet.Ip p = Packet.parse(b, b.length);
                if (p != null && p.protocol == Packet.UDP && p.dstPort == 5353) {
                    assertEquals(dns.dnsAddress(), p.src);
                    assertEquals(0, Packet.transportChecksum(b, Packet.UDP, p.src, p.dst, 20, p.length - 20));
                    return Packet.s32(b, p.dataOffset + p.dataLength - 4);
                }
            }
        } catch (InterruptedException e) { throw new AssertionError(e); }
    }

    // ------------------------------------------------------------------ the tests

    @Test public void dns_thenConnectByName_dataBothWays_closeFromTheApp() throws Exception {
        int a = resolve("echo.test");
        App app = new App(a, 443);
        app.connect();
        app.send(Packet.ACK | Packet.PSH, "hello phone".getBytes(StandardCharsets.US_ASCII));
        Packet.Ip ackOrData = null;
        ByteArrayOutputStream got = new ByteArrayOutputStream();
        long end = System.currentTimeMillis() + 5000;
        while (got.size() < 11 && System.currentTimeMillis() < end) {
            ackOrData = app.next(5000);
            assertNotNull(ackOrData);
            if (ackOrData.dataLength > 0 && ackOrData.seq == app.ack) {
                got.write(ackOrData.buf, ackOrData.dataOffset, ackOrData.dataLength);
                app.ack += ackOrData.dataLength;
                app.send(Packet.ACK, null);
            }
        }
        assertEquals("HELLO PHONE", got.toString("US-ASCII"));
        assertEquals("the name went to the phone, not an address", "echo.test:443", phone.requests.get(0));
        app.send(Packet.FIN | Packet.ACK, null);
        boolean[] fin = new boolean[1];
        app.readAll(5000, fin);
        assertTrue("the FIN came back once the phone's side ended", fin[0]);
        assertArrayEquals("hello phone".getBytes(StandardCharsets.US_ASCII), phone.received.poll(3, TimeUnit.SECONDS));
        waitFor(() -> engine.connections() == 0);
        assertEquals(1, engine.total.get());
    }

    @Test public void download_1MB_smallWindow_inOrder() throws Exception {
        byte[] big = new byte[1024 * 1024];
        new Random(1).nextBytes(big);
        phone.serve = big;
        App app = new App(resolve("big.test"), 80);
        app.window = 8000;
        app.connect();
        boolean[] fin = new boolean[1];
        byte[] got = app.readAll(30_000, fin);
        assertEquals(big.length, got.length);
        assertArrayEquals(big, got);
        assertTrue(fin[0]);
        app.send(Packet.FIN | Packet.ACK, null);
        waitFor(() -> engine.connections() == 0);
        assertEquals(big.length, engine.bytesDown.get());
    }

    /** As the emulator test's download did it (toybox nc with its input at its end): the app ends its side at once,
     *  then reads 5 MB. All of it arrives, then the FIN; the engine's count says the same. */
    @Test public void download_5MB_appHalfClosedFirst_whole() throws Exception {
        byte[] big = new byte[5 * 1024 * 1024];
        new Random(5).nextBytes(big);
        phone.serve = big;
        App app = new App(resolve("big.test"), 80);
        app.connect();
        app.send(Packet.FIN | Packet.ACK, null);
        boolean[] fin = new boolean[1];
        byte[] got = app.readAll(60_000, fin);
        assertEquals(big.length, got.length);
        assertArrayEquals(big, got);
        assertTrue(fin[0]);
        waitFor(() -> engine.connections() == 0);
        assertEquals("big.test:80: 5242880 bytes from the phone, 5242880 taken by the app, ended", last());
    }

    /** The app's window stays shut for longer than the resend limit (a paused player that stops reading): it answers
     *  every probe, so the connection is kept; once it reads again, every byte arrives. Before 0.5.3 the probes
     *  counted as unanswered resends, and the connection was reset after maxRetries of them (about 70 s). */
    @Test public void zeroWindow_longerThanTheResendLimit_kept() throws Exception {
        engine.rtoMaxMs = 300;
        engine.maxRetries = 3;
        byte[] data = new byte[200_000];
        new Random(6).nextBytes(data);
        phone.serve = data;
        App app = new App(resolve("big.test"), 80);
        app.window = 8000;
        app.connect();
        ByteArrayOutputStream got = new ByteArrayOutputStream();
        // take the first 8000 bytes, then shut the window (the app does not read)
        while (got.size() < 8000) {
            Packet.Ip p = app.next(5000);
            assertNotNull(p);
            if (p.seq == app.ack && p.dataLength > 0) { got.write(p.buf, p.dataOffset, p.dataLength); app.ack += p.dataLength; }
        }
        app.window = 0;
        app.send(Packet.ACK, null);
        // 3 s shut (10 times rtoMaxMs, several times the 3 resends allowed): every probe answered, nothing taken
        int probes = 0;
        long end = System.currentTimeMillis() + 3000;
        while (System.currentTimeMillis() < end) {
            Packet.Ip p = app.next(end - System.currentTimeMillis());
            if (p == null) break;
            assertTrue("no reset while the app answers", !p.has(Packet.RST));
            if (p.dataLength > 0) probes++;
            app.send(Packet.ACK, null);
        }
        assertTrue("probed (" + probes + ")", probes >= 4);
        assertEquals(1, engine.connections());
        app.window = 65535;
        app.send(Packet.ACK, null);
        boolean[] fin = new boolean[1];
        got.write(app.readAll(20_000, fin));
        assertArrayEquals(data, got.toByteArray());
        assertTrue(fin[0]);
    }

    /** The window opens after a probe the app did not take: the data comes again from where the app is, at once,
     *  not out of order (one byte past it) and then only after a resend timeout. */
    @Test public void zeroWindow_opens_dataFromWhereTheAppIs_atOnce() throws Exception {
        engine.rtoMinMs = 300;
        byte[] data = new byte[50_000];
        new Random(7).nextBytes(data);
        phone.serve = data;
        App app = new App(resolve("big.test"), 80);
        app.window = 3000;
        app.connect();
        ByteArrayOutputStream got = new ByteArrayOutputStream();
        while (got.size() < 3000) {
            Packet.Ip p = app.next(5000);
            assertNotNull(p);
            if (p.seq == app.ack && p.dataLength > 0) { got.write(p.buf, p.dataOffset, p.dataLength); app.ack += p.dataLength; }
        }
        app.window = 0;
        app.send(Packet.ACK, null);
        Packet.Ip probe = null;
        while (probe == null) {
            Packet.Ip p = app.next(5000);
            assertNotNull("a zero-window probe", p);
            if (p.dataLength > 0) probe = p;
        }
        assertEquals(app.ack, probe.seq);
        app.send(Packet.ACK, null);                         // not taken: the window is shut
        app.window = 65535;
        long t0 = System.currentTimeMillis();
        app.send(Packet.ACK, null);                         // the window opens
        Packet.Ip next = null;
        while (next == null) {
            Packet.Ip p = app.next(5000);
            assertNotNull(p);
            if (p.dataLength > 0) next = p;
        }
        long waited = System.currentTimeMillis() - t0;
        assertEquals("the next data starts where the app is", app.ack, next.seq);
        assertTrue("at once, not after a resend timeout (" + waited + " ms)", waited < 200);
        got.write(next.buf, next.dataOffset, next.dataLength);
        app.ack += next.dataLength;
        app.send(Packet.ACK, null);
        boolean[] fin = new boolean[1];
        got.write(app.readAll(20_000, fin));
        assertArrayEquals(data, got.toByteArray());
        assertTrue(fin[0]);
    }

    String last() {
        List<String> r = engine.recent();
        return r.isEmpty() ? "" : r.get(r.size() - 1);
    }

    @Test public void lostSegment_sentAgain() throws Exception {
        byte[] data = new byte[3000];
        new Random(2).nextBytes(data);
        phone.serve = data;
        App app = new App(resolve("big.test"), 80);
        app.connect();
        Packet.Ip first = app.next(5000);
        assertNotNull(first);
        int seq0 = first.seq;
        // not acked: the segment counts as lost; the same bytes must come again
        Packet.Ip again = null;
        long end = System.currentTimeMillis() + 3000;
        while (System.currentTimeMillis() < end) {
            Packet.Ip p = app.next(3000);
            if (p != null && p.seq == seq0 && p.dataLength > 0) { again = p; break; }
        }
        assertNotNull("sent again after the timeout", again);
        boolean[] fin = new boolean[1];
        // now read it all, from the start
        ByteArrayOutputStream got = new ByteArrayOutputStream();
        got.write(again.buf, again.dataOffset, again.dataLength);
        app.ack = seq0 + again.dataLength;
        app.send(Packet.ACK, null);
        got.write(app.readAll(10_000, fin));
        assertArrayEquals(data, got.toByteArray());
        assertTrue(fin[0]);
    }

    @Test public void outOfOrderData_notTaken_untilInOrder() throws Exception {
        App app = new App(resolve("echo.test"), 7);
        app.connect();
        int s0 = app.seq;
        app.seq = s0 + 3;                                  // "def" before "abc"
        app.send(Packet.ACK | Packet.PSH, "def".getBytes(StandardCharsets.US_ASCII));
        Packet.Ip dup = app.next(3000);
        assertNotNull(dup);
        assertEquals("a duplicate ACK: still waiting for the first byte", s0, dup.ack);
        app.seq = s0;
        app.send(Packet.ACK | Packet.PSH, "abc".getBytes(StandardCharsets.US_ASCII));
        app.send(Packet.ACK | Packet.PSH, "def".getBytes(StandardCharsets.US_ASCII));
        app.send(Packet.FIN | Packet.ACK, null);
        boolean[] fin = new boolean[1];
        byte[] got = app.readAll(5000, fin);
        assertEquals("ABCDEF", new String(got, StandardCharsets.US_ASCII));
        assertArrayEquals("abcdef".getBytes(StandardCharsets.US_ASCII), phone.received.poll(3, TimeUnit.SECONDS));
    }

    @Test public void refusedByThePhone_rst() throws Exception {
        phone.refuse = 4;
        App app = new App(resolve("nowhere.test"), 443);
        Packet.Ip r = app.connect();
        assertTrue(r.has(Packet.RST));
        assertEquals(app.seq, r.ack);
        waitFor(() -> engine.connections() == 0);
        assertTrue(engine.lastFailure.contains("4"));
    }

    @Test public void phoneWantsTheCode_userPassword() throws Exception {
        phone.requireAuth = true;
        App app = new App(resolve("echo.test"), 443);
        Packet.Ip sa = app.connect();
        assertTrue(sa.has(Packet.SYN));
    }

    @Test public void wrongCode_rst() throws Exception {
        engine.setPhone(new InetSocketAddress("127.0.0.1", phone.port()), "0000000000000000000A");
        phone.requireAuth = true;
        App app = new App(resolve("echo.test"), 443);
        assertTrue(app.connect().has(Packet.RST));
    }

    @Test public void byAddress_whenNotAFakeOne() throws Exception {
        App app = new App(Discovery.toInt("93.184.215.14"), 80);
        assertTrue(app.connect().has(Packet.SYN));
        assertEquals("93.184.215.14:80", phone.requests.get(0));
    }

    @Test public void poolAddressWithoutAName_rst_andNothingSentToThePhone() throws Exception {
        App app = new App(dns.dnsAddress(), 853);
        assertTrue(app.connect().has(Packet.RST));
        assertTrue(phone.requests.isEmpty());
    }

    @Test public void phoneNotThere_rst() throws Exception {
        ServerSocket gone = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
        int port = gone.getLocalPort();
        gone.close();
        engine.setPhone(new InetSocketAddress("127.0.0.1", port), CODE);
        App app = new App(resolve("echo.test"), 443);
        assertTrue(app.connect().has(Packet.RST));
    }

    @Test public void appResets_connectionGone() throws Exception {
        App app = new App(resolve("echo.test"), 443);
        app.connect();
        waitFor(() -> engine.connections() == 1);
        app.send(Packet.RST, null);
        waitFor(() -> engine.connections() == 0);
    }

    @Test public void unknownConnection_rst() throws Exception {
        App app = new App(Discovery.toInt("93.184.215.14"), 80);
        app.ack = 12345;
        app.send(Packet.ACK, "x".getBytes(StandardCharsets.US_ASCII));
        Packet.Ip r = app.next(3000);
        assertNotNull(r);
        assertTrue(r.has(Packet.RST));
        assertEquals(12345, r.seq);
    }

    @Test public void udpOtherThanDns_icmpUnreachable_dnsToAnyServerAnswered() throws Exception {
        byte[] quic = Packet.udp(APP, 50000, Discovery.toInt("142.250.1.1"), 443, new byte[50], 0, 50);
        engine.receive(quic, quic.length);
        byte[] b = tun.poll(3, TimeUnit.SECONDS);
        assertNotNull(b);
        assertEquals(Packet.ICMP, b[9]);
        assertEquals(3, b[20]);
        assertEquals(3, b[21]);
        assertEquals(1, engine.udpDropped.get());
        byte[] q = FakeDns.query(5, "example.com", FakeDns.QTYPE_A);
        byte[] u = Packet.udp(APP, 5000, Discovery.toInt("8.8.8.8"), 53, q, 0, q.length);
        engine.receive(u, u.length);
        b = tun.poll(3, TimeUnit.SECONDS);
        Packet.Ip p = Packet.parse(b, b.length);
        assertEquals(Packet.UDP, p.protocol);
        assertEquals("answered as the server the app asked", Discovery.toInt("8.8.8.8"), p.src);
        assertEquals("example.com", dns.nameFor(Packet.s32(b, p.dataOffset + p.dataLength - 4)));
    }

    @Test public void manyConnectionsAtOnce() throws Exception {
        int a = resolve("echo.test");
        App[] apps = new App[40];
        for (int i = 0; i < apps.length; i++) { apps[i] = new App(a, 443); }
        // distinct ports
        for (int i = 0; i < apps.length; i++) for (int j = 0; j < i; j++) if (apps[i].port == apps[j].port) return;
        for (App app : apps) app.send(Packet.SYN, null);
        int synAcks = 0;
        long end = System.currentTimeMillis() + 10_000;
        while (synAcks < apps.length && System.currentTimeMillis() < end) {
            byte[] b = tun.poll(1, TimeUnit.SECONDS);
            if (b == null) continue;
            Packet.Ip p = Packet.parse(b, b.length);
            if (p != null && p.protocol == Packet.TCP && p.has(Packet.SYN)) synAcks++;
        }
        assertEquals(apps.length, synAcks);
        assertEquals(apps.length, engine.connections());
    }

    @Test public void stop_resetsOpenConnections() throws Exception {
        App app = new App(resolve("echo.test"), 443);
        app.connect();
        engine.stop();
        thread.join(3000);
        Packet.Ip r = app.next(3000);
        assertNotNull(r);
        assertTrue(r.has(Packet.RST));
        assertNull(app.next(200));
    }

    interface Cond { boolean ok(); }

    static void waitFor(Cond c) throws InterruptedException {
        long end = System.currentTimeMillis() + 5000;
        while (!c.ok()) {
            if (System.currentTimeMillis() > end) throw new AssertionError("timed out");
            Thread.sleep(20);
        }
    }
}
