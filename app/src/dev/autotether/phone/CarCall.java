package dev.autotether.phone;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothSocket;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.security.SecureRandom;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The phone's end of the Bluetooth connection to AutoTether on the car (Chan over RFCOMM). The phone calls, the car
 * listens: the phone knows when it matters (a cable session, or pairing with the six digits on the screen) and Android
 * lets it run then; the car app is always there to answer. Only the car chosen in step 1 is called.
 *
 * Calls again after a drop: at once, then 2, 4, 8, up to 15 seconds apart, as long as it is wanted. Main thread, except
 * the calling itself, which runs on a thread of its own.
 */
final class CarCall {
    /** A way to reach the car app: Bluetooth, or (tests) TCP. */
    interface Wire extends Closeable {
        InputStream in() throws IOException;
        OutputStream out() throws IOException;
        void close();
    }

    private static final long HANDSHAKE_MS = 15_000;

    private final App app;
    private final SecureRandom random = new SecureRandom();
    private final ExecutorService sender = Executors.newSingleThreadExecutor(r -> { Thread t = new Thread(r, "autotether-call-send"); t.setDaemon(true); return t; });
    private final Object nap = new Object();
    private Thread thread;
    private volatile boolean want, hurry;
    private volatile Wire wire;
    private volatile Chan chan;
    private String lastWhy;
    /** For the pairing screen: the car app is on the line, waiting for the digits. */
    private volatile boolean pairingLine;

    CarCall(App app) { this.app = app; }

    boolean pairingLine() { return pairingLine; }
    boolean up() { Chan c = chan; return c != null && c.isUp(); }

    private Plan plan() {
        ProxyService s = ProxyService.current();
        return s == null || s.cable() == null ? null : s.cable().plan;
    }

    /** Starts or stops calling, as things are now: a cable session, or pairing open on the screen in front. */
    void update() {
        boolean pairing = app.uiVisible > 0 && (app.auth.pairing() || "running".equals(app.auth.pairLast()));
        boolean w = (pairing || plan() != null) && (app.prefs.carBt() != null || app.prefs.testChannel() != null);
        if (w && !want) {
            want = true;
            lastWhy = null;
            if (thread == null) {
                thread = new Thread(this::loop, "autotether-call");
                thread.setDaemon(true);
                thread.start();
            }
        } else if (!w && want) {
            want = false;
            hangUp();
        } else if (w) {
            Chan c = chan;
            if (c != null && app.auth.pairing() && !pairingLine) redial();      // pairing just opened: a connection for that
        }
    }

    /** Ends the connection there is and calls again at once (a new key, pairing opened). */
    void redial() { hurry = true; hangUp(); }

    private void hangUp() {
        Wire w = wire;
        if (w != null) w.close();
        synchronized (nap) { nap.notifyAll(); }
    }

    void send(Msg m) { Chan c = chan; if (c != null && c.isUp()) sender.execute(() -> c.send(m)); }

    private void loop() {
        int failures = 0;
        while (want) {
            hurry = false;
            boolean up = false;
            String why;
            Wire w = null;
            try {
                w = dial();
                wire = w;
                if (!want) break;
                up = talk(w);
                why = ended;
            } catch (IOException | RuntimeException e) {      // (SecurityException without "Nearby devices")
                why = String.valueOf(e.getMessage());
            } finally {
                wire = null;
                if (w != null) w.close();
            }
            failures = up ? 0 : failures + 1;
            final String y = why;
            app.main.post(() -> down(y));
            long wait = app.auth.pairing() ? 1_500 : up || Chan.PAIRED_NOW.equals(why) ? 500 : Math.min(15_000, 1_000L << Math.min(failures, 4));
            synchronized (nap) {
                try { if (want && !hurry) nap.wait(wait); } catch (InterruptedException ignored) { }
            }
        }
        app.main.post(() -> { thread = null; if (want) { want = false; update(); } });
    }

    private void down(String why) {
        if (!why.equals(lastWhy)) app.log("the car over Bluetooth: " + why);
        lastWhy = why;
        Plan p = plan();
        if (p != null) p.channelDown(why);
    }

    private volatile String ended;

    /** One connection, until it ends; true when it was up (or paired). */
    private boolean talk(Wire w) throws IOException {
        final boolean[] up = {false};
        Chan c = new Chan(true, app.prefs.code(), version(), app.auth.pairing(), new Chan.Pairing() {
            @Override public String[] start(String share) { return app.auth.pairStart(share); }
            @Override public boolean finish(String id, String confirm) { return app.auth.pairFinish(id, confirm); }
        }, w.in(), w.out(), random, new Chan.Events() {
            @Override public void hello(String v, boolean open) {
                pairingLine = app.auth.pairing();
                app.main.post(() -> { app.log("AutoTether " + v + " on the car answers over Bluetooth"); lastWhy = null; });
            }
            @Override public void up() {
                up[0] = true;
                app.main.post(() -> { Plan p = plan(); if (p != null) p.channelUp(); });
            }
            @Override public void message(Msg m) { app.main.post(() -> { Plan p = plan(); if (p != null) p.message(m); }); }
            @Override public void down(String why) { ended = why; }
        });
        c.onClose(w::close);
        chan = c;
        Runnable late = () -> { if (!c.isUp() && !pairingLine) c.close(); };
        app.main.postDelayed(late, HANDSHAKE_MS);
        try {
            c.run();
        } finally {
            app.main.removeCallbacks(late);
            chan = null;
            pairingLine = false;
        }
        return up[0];
    }

    private String version() {
        try { return app.getPackageManager().getPackageInfo(app.getPackageName(), 0).versionName; } catch (Exception e) { return "?"; }
    }

    // ------------------------------------------------------------------ the wires

    private Wire dial() throws IOException {
        String test = app.prefs.testChannel();
        return test != null ? tcp(test) : bluetooth(app.prefs.carBt());
    }

    private Wire bluetooth(String address) throws IOException {
        BluetoothAdapter ad = app.getSystemService(BluetoothManager.class).getAdapter();
        if (ad == null || !ad.isEnabled()) throw new IOException("Bluetooth is off on the phone");
        BluetoothSocket s = ad.getRemoteDevice(address.toUpperCase(java.util.Locale.ROOT)).createRfcommSocketToServiceRecord(UUID.fromString(Chan.SERVICE));
        Wire w = new Wire() {
            @Override public InputStream in() throws IOException { return s.getInputStream(); }
            @Override public OutputStream out() throws IOException { return s.getOutputStream(); }
            @Override public void close() { try { s.close(); } catch (IOException ignored) { } }
        };
        wire = w;                    // so that hanging up ends a call that is still ringing
        try {
            s.connect();
        } catch (IOException | RuntimeException e) {
            w.close();
            throw e;
        }
        return w;
    }

    private static Wire tcp(String where) throws IOException {
        int colon = where.lastIndexOf(':');
        Socket s = new Socket();
        s.connect(new InetSocketAddress(where.substring(0, colon), Integer.parseInt(where.substring(colon + 1))), 5_000);
        s.setTcpNoDelay(true);
        return new Wire() {
            @Override public InputStream in() throws IOException { return s.getInputStream(); }
            @Override public OutputStream out() throws IOException { return s.getOutputStream(); }
            @Override public void close() { try { s.close(); } catch (IOException ignored) { } }
        };
    }
}
