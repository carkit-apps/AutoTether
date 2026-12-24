package dev.autotether.phone;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;

/**
 * The phone, played on the laptop for tests\emulator.ps1: the phone app's own proxy core (ProxyServer, Auth, Codes,
 * compiled from ..\..\app\src) on 127.0.0.1:<port>, which the emulator reaches as 10.0.2.2:<port>.
 *
 *   java dev.autotether.phone.PhoneSim <port> <key or -> <announce-udp-port or 0> <announce-phone-port> [<six digits>]
 *
 * With six digits: pairing is open with them, as after "Pair with the car app…" on the phone; prints "paired <key>" once
 * the car has paired (the phone's own Auth and Pake do the work). Key "-": not paired yet.
 *
 * Names ending in ".test" resolve to 127.0.0.1 on this side (any other name: the real DNS), and loopback
 * destinations are allowed, so three small services on this laptop stand in for the internet:
 *   web  (HTTP/1.0: GET /hello -> "autotether-e2e-ok"),
 *   big  (raw: sends BIG bytes of a fixed pattern, then closes),
 *   echo (raw: sends back in upper case what it gets, until the other side ends).
 * Prints "services web=<p> big=<p> echo=<p>", then one line per event ("host <name>" for each name asked for).
 * With an announce port: sends the phone's announce ("autotether/2 announce 10.0.2.2 <announce-phone-port> ...") to
 * 127.0.0.1:<announce-udp-port> (the emulator's UDP redirect to its 29081) at 0, 2, 5 and 15 s, as the phone does.
 */
public final class PhoneSim {
    static final int BIG = 5 * 1024 * 1024;

    public static void main(String[] a) throws Exception {
        int port = Integer.parseInt(a[0]);
        String code = "-".equals(a[1]) ? null : a[1];
        int announce = Integer.parseInt(a[2]);
        int announcePhonePort = a.length > 3 ? Integer.parseInt(a[3]) : port;
        ServerSocket web = service(s -> {
            InputStream in = s.getInputStream();
            StringBuilder req = new StringBuilder();
            int c;
            while ((c = in.read()) >= 0) { req.append((char) c); if (req.toString().endsWith("\r\n\r\n")) break; }
            String body = req.toString().startsWith("GET /hello") ? "autotether-e2e-ok" : "not found";
            s.getOutputStream().write(("HTTP/1.0 200 OK\r\nContent-Length: " + body.length() + "\r\n\r\n" + body).getBytes(StandardCharsets.US_ASCII));
        });
        ServerSocket big = service(s -> {
            byte[] chunk = new byte[64 * 1024];
            for (int i = 0; i < chunk.length; i++) chunk[i] = (byte) ('a' + i % 26);
            OutputStream out = s.getOutputStream();
            for (int sent = 0; sent < BIG; sent += chunk.length) out.write(chunk, 0, Math.min(chunk.length, BIG - sent));
            out.flush();
        });
        ServerSocket echo = service(s -> {
            InputStream in = s.getInputStream();
            OutputStream out = s.getOutputStream();
            byte[] b = new byte[8192];
            int n;
            while ((n = in.read(b)) > 0) out.write(new String(b, 0, n, StandardCharsets.ISO_8859_1).toUpperCase().getBytes(StandardCharsets.ISO_8859_1));
        });
        System.out.println("services web=" + web.getLocalPort() + " big=" + big.getLocalPort() + " echo=" + echo.getLocalPort());

        ProxyServer.Config cfg = new ProxyServer.Config();
        cfg.listen.add(new InetSocketAddress("127.0.0.1", port));
        cfg.debugHosts = true;
        cfg.allowLocalDestinations = true;
        Auth auth = new Auth(code, System::currentTimeMillis);
        final String[] key = {code};
        auth.setListener(new Auth.Listener() {
            public void pairingChanged(String digits, long until, int tries) { }
            public void paired(String k) { key[0] = k; System.out.println("paired " + k); System.out.flush(); }
        });
        if (a.length > 4) auth.restorePairing(a[4], System.currentTimeMillis() + Auth.PAIR_MS, Auth.PAIR_TRIES);
        ProxyServer s = new ProxyServer(cfg, auth, new ProxyServer.Upstream() {
            public boolean available() { return true; }
            public InetAddress[] resolve(String host) throws java.io.IOException {
                if (host.endsWith(".test")) return new InetAddress[] { InetAddress.getLoopbackAddress() };
                return InetAddress.getAllByName(host);
            }
            public void prepare(SocketChannel ch) { }
        }, new ProxyServer.Events() {
            public void info(String m) { System.out.println("info " + m); System.out.flush(); }
            public void host(String h) { System.out.println("host " + h); System.out.flush(); }
        });
        s.start();
        System.out.println("serving " + s.boundAddresses());
        System.out.flush();
        if (announce > 0 && key[0] != null) {
            try (DatagramSocket d = new DatagramSocket()) {
                long start = System.currentTimeMillis();
                for (long at : new long[] { 0, 2000, 5000, 15000 }) {
                    long wait = start + at - System.currentTimeMillis();
                    if (wait > 0) Thread.sleep(wait);
                    String line = "autotether/2 announce 10.0.2.2 " + announcePhonePort + " " + System.currentTimeMillis();
                    byte[] p = (line + " " + Codes.hmacHex(key[0], line)).getBytes(StandardCharsets.US_ASCII);
                    d.send(new DatagramPacket(p, p.length, InetAddress.getLoopbackAddress(), announce));
                    System.out.println("announced");
                    System.out.flush();
                }
            }
        }
        Thread.sleep(Long.MAX_VALUE);
    }

    interface Handler { void handle(Socket s) throws Exception; }

    static ServerSocket service(Handler h) throws Exception {
        ServerSocket ss = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        Thread t = new Thread(() -> {
            while (true) {
                try {
                    Socket s = ss.accept();
                    new Thread(() -> { try (Socket x = s) { h.handle(x); } catch (Exception ignored) { } }).start();
                } catch (Exception e) { return; }
            }
        });
        t.setDaemon(true);
        t.start();
        return ss;
    }
}
