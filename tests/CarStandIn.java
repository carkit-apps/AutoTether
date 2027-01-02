package dev.autotether.phone;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.SecureRandom;

import dev.autotether.car.CarSide;

/**
 * The car on this computer, for trying the phone app alone: waits on a TCP port for the phone app's call (its test
 * setting "testChannel" = 10.0.2.2:port in an emulator), with the car app's own Chan and CarSide; its Wi-Fi is
 * pretended. Lines of standard input change it: "join ok|fail|busy", "ap <address>|none", "canap 0|1", "online 0|1",
 * "vpn ok|ask", "choose auto|own|hotspot|car", "try", "drop" (Bluetooth goes), "sleep n". What the phone says is
 * printed (no password). Tests only.
 *
 *   java -cp <classes> dev.autotether.phone.CarStandIn 29190 <64-hex key, or - for not paired> [file to write to]
 */
public final class CarStandIn implements CarSide.Host {
    private final long t0 = System.currentTimeMillis();
    private final CarSide side = new CarSide(this);
    private final CarSide.Facts f = new CarSide.Facts();
    private volatile dev.autotether.car.Chan chan;
    private String mode = "ok";

    private synchronized void say(String s) { System.out.printf("%6.1f  %s%n", (System.currentTimeMillis() - t0) / 1000.0, s); }

    public static void main(String[] a) throws Exception {
        if (a.length > 2) System.setOut(new java.io.PrintStream(new java.io.FileOutputStream(a[2]), true, "UTF-8"));
        new CarStandIn().run(Integer.parseInt(a[0]), "-".equals(a[1]) ? null : a[1]); }

    private void run(int port, String key) throws Exception {
        f.wifi = true;
        ServerSocket ss = new ServerSocket(port, 5, InetAddress.getLoopbackAddress());
        Thread t = new Thread(() -> {
            try {
                while (true) {
                    Socket s = ss.accept();
                    s.setTcpNoDelay(true);
                    dev.autotether.car.Chan c = new dev.autotether.car.Chan(false, key, "stand-in", false, null, s.getInputStream(), s.getOutputStream(), new SecureRandom(), new dev.autotether.car.Chan.Events() {
                        @Override public void hello(String v, boolean p) { say("the phone calls, version " + v + (p ? ", pairing open" : "")); }
                        @Override public void up() { say("up"); side.facts(f); side.channelUp(); }
                        @Override public void message(dev.autotether.car.Msg m) { say("<- " + ("say".equals(m.kind()) ? "say " + m.get("code") + " " + m.get("choice") : m)); side.message(m); }
                        @Override public void down(String why) { say("down: " + why); side.channelDown(); }
                    });
                    if (chan != null) chan.close();          // (a new call replaces the old one)
                    chan = c;
                    c.onClose(() -> { try { s.close(); } catch (java.io.IOException ignored) { } });
                    Thread r = new Thread(c::run);
                    r.setDaemon(true);
                    r.start();
                }
            } catch (Exception e) { say(e.toString()); }
        });
        t.setDaemon(true);
        t.start();
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in));
        for (String line; (line = in.readLine()) != null; ) {
            String[] w = line.trim().split(" ");
            if (w[0].isEmpty()) continue;
            if (!"sleep".equals(w[0])) say("** " + line.trim());
            switch (w[0]) {
                case "sleep": Thread.sleep(Long.parseLong(w[1]) * 1000); break;
                case "join": mode = w[1]; break;
                case "ap": f.hotspot = "none".equals(w[1]) ? "none" : "car"; f.hotspotIp = "none".equals(w[1]) ? null : w[1]; side.facts(f); break;
                case "canap": f.canHotspot = "1".equals(w[1]); side.facts(f); break;
                case "online": f.online = "1".equals(w[1]); side.facts(f); break;
                case "vpn": f.vpn = w[1]; side.facts(f); break;
                case "choose": side.choose(w[1]); break;
                case "try": side.again(); break;
                case "drop": if (chan != null) chan.close(); break;
                default: say("?"); break;
            }
        }
    }

    @Override public void join(CarSide.Join j) {
        say("   asked to join \"" + j.ssid + "\" (" + j.sec + ", password of " + j.pass.length() + ", " + (j.own ? "for this car" : "ordinary") + ", at " + j.gateway + ":" + j.port + ")");
        f.join = j.id;
        f.error = null;
        f.link = "joining";
        side.facts(f);
        if ("ok".equals(mode)) { f.link = "joined"; side.facts(f); f.link = j.own ? "connected" : "shared"; }
        else { f.link = "failed"; f.error = "busy".equals(mode) ? "wifi-busy" : "not-found"; }
        side.facts(f);
    }
    @Override public void leave() { say("   asked to leave"); f.link = "none"; f.join = ""; side.facts(f); }
    @Override public void openHotspot(boolean known) { say("   asked to open its hotspot"); side.hotspotOpen("AndroidWifi", "", "open"); }
    @Override public void closeHotspot() { say("   asked to close its hotspot"); }
    @Override public void phoneAt(String ip, int port) { say("   the phone is at " + ip + ":" + port); f.link = "connected"; side.facts(f); }
    @Override public void show(String code, String choice) { }
    @Override public boolean send(dev.autotether.car.Msg m) { dev.autotether.car.Chan c = chan; return c != null && c.send(m); }
    @Override public void log(String line) { say(line); }
}
