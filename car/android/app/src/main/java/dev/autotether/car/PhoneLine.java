package dev.autotether.car;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothServerSocket;
import android.bluetooth.BluetoothSocket;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Handler;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.SecureRandom;
import java.util.UUID;

/**
 * The car's end of the Bluetooth connection to AutoTether on the phone (Chan over RFCOMM): it listens as long as the app
 * is switched on, and costs nothing while nobody calls. Android lets only devices paired in the Bluetooth settings in; who
 * is the phone is decided by the pairing key (Chan). A new caller takes the place of the one before only once it has
 * proven the key.
 */
final class PhoneLine {
    /** All on the service's thread. */
    interface Host {
        /** The keys of the paired phones. */
        java.util.List<String> keys();
        /** One of them is on the line: its key, and its Bluetooth address and name (null in the tests). */
        void lineUp(String key, String address, String name);
        void lineDown(String why);
        void lineMessage(Msg m);
    }

    private interface Door extends Closeable { Wire accept() throws IOException; void close(); }
    private interface Wire extends Closeable { InputStream in() throws IOException; OutputStream out() throws IOException; void close(); String address(); String name(); }

    private static final long HANDSHAKE_MS = 15_000;

    private final Context context;
    private final Handler handler;
    private final Host host;
    private final String testPort;
    private final SecureRandom random = new SecureRandom();
    private final Object nap = new Object();
    private volatile boolean open;
    private volatile Door door;
    private volatile Chan up, pairing;
    private volatile Wire pairingWire;
    private volatile String state = "closed";
    private final BroadcastReceiver bluetooth = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) { synchronized (nap) { nap.notifyAll(); } }
    };

    /** testPort: tests only, a TCP port instead of Bluetooth ("" for none). */
    PhoneLine(Context context, Handler handler, String testPort, Host host) {
        this.context = context;
        this.handler = handler;
        this.testPort = testPort;
        this.host = host;
    }

    /** For the status: "closed", "listening", or why it cannot listen. */
    String state() { return state; }
    boolean isUp() { return up != null; }

    void start() {
        if (open) return;
        open = true;
        try { context.registerReceiver(bluetooth, new IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)); } catch (RuntimeException ignored) { }
        Thread t = new Thread(this::listen, "autotether-line");
        t.setDaemon(true);
        t.start();
    }

    void stop() {
        if (!open) return;
        open = false;
        try { context.unregisterReceiver(bluetooth); } catch (RuntimeException ignored) { }
        hangUp();
        Door d = door;
        if (d != null) d.close();
        synchronized (nap) { nap.notifyAll(); }
        state = "closed";
    }

    /** Ends the connections there are (a new key); the phone calls again. */
    void hangUp() {
        Chan c = up;
        if (c != null) c.close();
        c = pairing;
        if (c != null) c.close();
    }

    /** The key of the phone on the line, or null. */
    String upKey() { Chan c = up; return c == null ? null : c.key(); }

    /** The phone that has pairing open on the line: its Bluetooth address and name (null each when not known). */
    String[] pairingWho() { Wire w = pairingWire; return w == null ? new String[2] : new String[] {w.address(), w.name()}; }

    boolean send(Msg m) { Chan c = up; return c != null && c.send(m); }

    /** The phone is on the line with pairing open: the six digits can be tried. */
    boolean pairingOpen() { Chan c = pairing; return c != null && c.pairingOpen(); }

    boolean pair(String digits, Chan.PairDone done) { Chan c = pairing; return c != null && c.pair(digits, random, done); }

    private void listen() {
        String said = "";
        while (open) {
            try {
                Door d = testPort.isEmpty() ? bluetoothDoor() : tcpDoor(Integer.parseInt(testPort));
                door = d;
                state = "listening";
                if (!"listening".equals(said)) AppLog.write("waiting for the phone's call over " + (testPort.isEmpty() ? "Bluetooth" : "TCP (test)"));
                said = state;
                while (open) {
                    Wire w = d.accept();
                    Thread t = new Thread(() -> talk(w), "autotether-line-talk");
                    t.setDaemon(true);
                    t.start();
                }
            } catch (IOException | RuntimeException e) {
                if (!open) break;
                state = String.valueOf(e.getMessage());
                if (!state.equals(said) && !"listening".equals(said)) AppLog.write("cannot wait for the phone's call: " + state);
                said = state;
            } finally {
                Door d = door;
                door = null;
                if (d != null) d.close();
            }
            synchronized (nap) { try { if (open) nap.wait(10_000); } catch (InterruptedException ignored) { } }      // (or Bluetooth comes on)
        }
    }

    private void talk(Wire w) {
        Chan[] me = {null};
        boolean[] was = {false};
        try {
            Chan c = new Chan(false, host.keys(), BuildConfig.VERSION_NAME, false, null, w.in(), w.out(), random, new Chan.Events() {
                @Override public void hello(String version, boolean pairingOpen) {
                    AppLog.write("AutoTether " + version + " on the phone calls" + (pairingOpen ? ", with pairing open" : ""));
                    if (!pairingOpen) return;
                    Chan old = pairing;
                    pairingWire = w;
                    pairing = me[0];
                    if (old != null && old != me[0]) old.close();
                }
                @Override public void up() {
                    Chan old = up;
                    up = me[0];
                    was[0] = true;
                    if (old != null) old.close();
                    handler.post(() -> { if (open && up == me[0]) host.lineUp(me[0].key(), w.address(), w.name()); });
                }
                @Override public void message(Msg m) { handler.post(() -> { if (open && up == me[0]) host.lineMessage(m); }); }
                @Override public void down(String why) {
                    if (pairing == me[0]) pairing = null;
                    boolean mine = up == me[0];
                    if (mine) up = null;
                    AppLog.write("the phone's call ended: " + why);
                    if (mine || !was[0]) handler.post(() -> { if (open && up == null) host.lineDown(why); });
                }
            });
            me[0] = c;
            c.onClose(w::close);
            handler.postDelayed(() -> { if (up != c && pairing != c) c.close(); }, HANDSHAKE_MS);
            c.run();
        } catch (IOException e) {
            w.close();
        }
    }

    // ------------------------------------------------------------------ Bluetooth, or TCP in the tests

    private static Door bluetoothDoor() throws IOException {
        BluetoothAdapter a = BluetoothAdapter.getDefaultAdapter();
        if (a == null) throw new IOException("no Bluetooth in this car");
        if (!a.isEnabled()) throw new IOException("Bluetooth is off");
        BluetoothServerSocket s = a.listenUsingRfcommWithServiceRecord(Chan.SERVICE_NAME, UUID.fromString(Chan.SERVICE));
        if (s == null) throw new IOException("Bluetooth does not offer a connection");
        return new Door() {
            @Override public Wire accept() throws IOException {
                BluetoothSocket c = s.accept();
                return new Wire() {
                    @Override public InputStream in() throws IOException { return c.getInputStream(); }
                    @Override public OutputStream out() throws IOException { return c.getOutputStream(); }
                    @Override public void close() { try { c.close(); } catch (IOException ignored) { } }
                    @Override public String address() { return c.getRemoteDevice().getAddress(); }
                    @Override public String name() { try { return c.getRemoteDevice().getName(); } catch (RuntimeException e) { return null; } }
                };
            }
            @Override public void close() { try { s.close(); } catch (IOException ignored) { } }
        };
    }

    private static Door tcpDoor(int port) throws IOException {
        ServerSocket s = new ServerSocket();
        s.setReuseAddress(true);
        s.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port));
        return new Door() {
            @Override public Wire accept() throws IOException {
                Socket c = s.accept();
                c.setTcpNoDelay(true);
                return new Wire() {
                    @Override public InputStream in() throws IOException { return c.getInputStream(); }
                    @Override public OutputStream out() throws IOException { return c.getOutputStream(); }
                    @Override public void close() { try { c.close(); } catch (IOException ignored) { } }
                    @Override public String address() { return null; }
                    @Override public String name() { return null; }
                };
            }
            @Override public void close() { try { s.close(); } catch (IOException ignored) { } }
        };
    }
}
