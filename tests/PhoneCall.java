package dev.autotether.phone;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.Socket;
import java.security.SecureRandom;

/**
 * The phone's end of the Bluetooth channel for trying the car app: calls it over TCP (its test setting "testChannel"),
 * proves the key and sends the lines of standard input as messages ("join id=1 kind=own ssid=..."; "sleep 10" waits).
 * What the car says is printed. Tests only.
 *
 *   java -cp <classes> dev.autotether.phone.PhoneCall 127.0.0.1:29190 <64-hex key, or "pair": pairing open, the digits printed> [file to write to]
 */
public final class PhoneCall {
    public static void main(String[] a) throws Exception {
        if (a.length > 2) System.setOut(new java.io.PrintStream(new java.io.FileOutputStream(a[2]), true, "UTF-8"));
        final boolean pair = "pair".equals(a[1]);
        final Auth auth = new Auth(null, System::currentTimeMillis);
        if (pair) System.out.println("digits " + auth.openPairing(new SecureRandom()));
        String[] at = a[0].split(":");
        Socket s = new Socket(at[0], Integer.parseInt(at[1]));
        s.setTcpNoDelay(true);
        final long t0 = System.currentTimeMillis();
        final java.util.concurrent.CountDownLatch up = new java.util.concurrent.CountDownLatch(1);
        Chan c = new Chan(true, pair ? null : a[1], "test", pair, !pair ? null : new Chan.Pairing() {
            @Override public String[] start(String share) { return auth.pairStart(share); }
            @Override public boolean finish(String id, String confirm) { return auth.pairFinish(id, confirm); }
        }, s.getInputStream(), s.getOutputStream(), new SecureRandom(), new Chan.Events() {
            void say(String x) { System.out.printf("%6.1f  %s%n", (System.currentTimeMillis() - t0) / 1000.0, x); }
            @Override public void hello(String v, boolean p) { say("car app " + v); }
            @Override public void up() { say("up"); up.countDown(); }
            @Override public void message(Msg m) { say(m.encode()); }
            @Override public void down(String why) { say("down: " + why); up.countDown(); }
        });
        c.onClose(() -> { try { s.close(); } catch (java.io.IOException ignored) { } });
        Thread t = new Thread(c::run);
        t.setDaemon(true);
        t.start();
        up.await();
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in));
        for (String line; (line = in.readLine()) != null; ) {
            String[] w = line.trim().split(" ");
            if (w[0].isEmpty()) continue;
            if (w[0].equals("sleep")) { Thread.sleep(Long.parseLong(w[1]) * 1000); continue; }
            Msg m = new Msg(w[0]);
            for (int i = 1; i < w.length; i++) m.put(w[i].substring(0, w[i].indexOf('=')), w[i].substring(w[i].indexOf('=') + 1));
            System.out.println("        -> " + w[0] + " " + c.send(m));
        }
        c.close();
        Thread.sleep(300);
    }
}
