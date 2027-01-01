package dev.autotether.car;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.net.VpnService;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.provider.Settings;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import dev.autotether.car.vpn.CarVpnService;

/**
 * The app's one long-running part while it is switched on: a foreground service (started at boot, after an update,
 * and from the screen) that watches for the head unit's hotspot and runs LinkRules, and that answers the phone's calls over
 * Bluetooth when Android Auto is on the cable (PhoneLine, CarSide, Joiner, CarHotspot). While there is no hotspot it does
 * nothing but wait for Android's hotspot broadcast (and look at the interfaces every HOTSPOT_POLL_MS). With the
 * hotspot up it listens for the phone's announce (UDP 29081) and probes the subnet now and then (LinkRules' back-off).
 * Switched off, the service ends.
 *
 * The network work (probe, hello, login, the announce listener) runs on threads of its own; the results come back
 * to the service's worker thread, where LinkRules lives.
 */
public final class LinkService extends Service implements LinkRules.Host, CarSide.Host, PhoneLine.Host {
    public static final String ACTION_SETTINGS = "settings", ACTION_RETRY = "retry", ACTION_VPN_FAILED = "vpn-failed", ACTION_CHOOSE = "choose",
            ACTION_AGAIN = "again", ACTION_PAIR = "pair";
    public static final String EXTRA_WHY = "why", EXTRA_DIGITS = "digits", EXTRA_CHOICE = "choice";
    /** Pairing, as it is now: "" (nothing asked), "looking", "pairing", "paired", "wrong", "none", "older", "no-link". */
    public static final String P_LOOKING = "looking", P_PAIRING = "pairing", P_PAIRED = "paired", P_WRONG = "wrong", P_NONE = "none",
            P_OLDER = "older", P_NO_LINK = "no-link";
    private static volatile String pairState = "";
    private final java.util.concurrent.atomic.AtomicBoolean pairRunning = new java.util.concurrent.atomic.AtomicBoolean();
    private static final String CHANNEL = "running";
    private static final long HOTSPOT_POLL_MS = 30_000;
    private static final int MAX_ANSWER = 16_384;

    private static volatile LinkService instance;

    private HandlerThread thread;
    private Handler handler;
    private Prefs prefs;
    private LinkRules rules;
    private ExecutorService net;
    private BroadcastReceiver receiver;
    private PhoneLine line;
    private CarSide side;
    private Joiner joiner;
    private CarHotspot hotspot;
    /** What the phone says this screen should say (a Words code), or null; since when the phone is away (0: it is there). */
    private volatile String sayCode;
    private long awaySince;
    private static final long AWAY_MS = 90_000;
    private android.net.ConnectivityManager.NetworkCallback wifiCb;
    private final Runnable lookSoon = () -> { if (this.running) look(); };
    private final Map<String, Runnable> timers = new HashMap<>();
    private final SecureRandom random = new SecureRandom();
    private volatile DatagramSocket announce;
    private boolean running;
    private String shownState = "";
    private volatile LinkRules.Status status = new LinkRules.Status();
    private final Runnable poll = new Runnable() {
        @Override public void run() {
            if (!running) return;
            away();
            look();
            handler.postDelayed(this, HOTSPOT_POLL_MS);
        }
    };

    /** Starts the service (or hands it a command). */
    public static void start(Context context, String action) {
        Intent i = new Intent(context, LinkService.class);
        if (action != null) i.setAction(action);
        try { context.startForegroundService(i); } catch (RuntimeException e) { AppLog.write("the service could not be started: " + e); }
    }

    public static boolean isRunning() { return instance != null; }

    /** Pairs with the phone that has pairing open, with the six digits it shows (README, "Pairing"). */
    public static void pair(Context context, String digits) {
        Intent i = new Intent(context, LinkService.class).setAction(ACTION_PAIR).putExtra(EXTRA_DIGITS, digits);
        pairState = P_LOOKING;
        try { context.startForegroundService(i); } catch (RuntimeException e) { AppLog.write("the service could not be started: " + e); }
    }

    /** Whose hotspot with the cable, chosen on this screen; the phone is told, now or when it next calls. */
    public static void choose(Context context, String choice) {
        new Prefs(context).setChoice(choice);
        try { context.startForegroundService(new Intent(context, LinkService.class).setAction(ACTION_CHOOSE).putExtra(EXTRA_CHOICE, choice)); }
        catch (RuntimeException e) { AppLog.write("the service could not be started: " + e); }
    }

    public static String pairState() { return pairState; }

    /** The status as JSON (also when the service is not running). */
    public static String statusJson(Context context) {
        LinkService s = instance;
        if (s != null) return s.json();
        try {
            JSONObject o = new JSONObject();
            o.put("service", false);
            o.put("on", new Prefs(context).on());
            o.put("state", LinkRules.OFF);
            return o.toString();
        } catch (JSONException e) { return "{}"; }
    }

    @Override public void onCreate() {
        super.onCreate();
        AppLog.init(this);
        prefs = new Prefs(this);
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, getString(R.string.channel_running), NotificationManager.IMPORTANCE_LOW));
        startForeground(1, notification(getString(R.string.state_waiting)));
        thread = new HandlerThread("autotether-link");
        thread.start();
        handler = new Handler(thread.getLooper());
        net = Executors.newCachedThreadPool();
        running = true;
        instance = this;
        handler.post(() -> {
            AppLog.write("service started: version " + BuildConfig.VERSION_NAME + " (" + BuildConfig.VERSION_CODE + ")");
            hotspot = new CarHotspot(this, handler);
            joiner = new Joiner(this, handler, prefs, this::joined);
            joiner.forgetOneOff();            // (left by a crash, or by a version before 0.6.0)
            side = new CarSide(this);
            rules = new LinkRules(this, config());
            rules.start();
            receiver = new BroadcastReceiver() {
                // (again a little later: a new hotspot gets its address from Android's tethering only after the broadcast)
                @Override public void onReceive(Context c, Intent i) {
                    if (!running) return;
                    look();
                    handler.removeCallbacks(lookSoon);
                    handler.postDelayed(lookSoon, 3_000);
                }
            };
            try { registerReceiver(receiver, new IntentFilter(SoftAp.ACTION), null, handler); } catch (RuntimeException e) { receiver = null; }
            wifiCb = new android.net.ConnectivityManager.NetworkCallback() {     // the head unit joined or left a Wi-Fi (the phone's hotspot?)
                @Override public void onAvailable(android.net.Network n) { soon(); }
                @Override public void onLost(android.net.Network n) { soon(); }
                @Override public void onCapabilitiesChanged(android.net.Network n, android.net.NetworkCapabilities c) { soon(); }
                private void soon() { handler.removeCallbacks(lookSoon); handler.postDelayed(lookSoon, 2_000); }
            };
            try {
                getSystemService(android.net.ConnectivityManager.class).registerNetworkCallback(new android.net.NetworkRequest.Builder()
                        .addTransportType(android.net.NetworkCapabilities.TRANSPORT_WIFI).build(), wifiCb, handler);
            } catch (RuntimeException e) { wifiCb = null; }
            handler.postDelayed(poll, HOTSPOT_POLL_MS);
            line();
            look();
            if (!prefs.on()) stopSelf();
        });
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        final String action = intent == null ? null : intent.getAction();
        final String why = intent == null ? null : intent.getStringExtra(EXTRA_WHY);
        handler.post(() -> {
            if (rules == null || !running) return;
            if (ACTION_SETTINGS.equals(action)) {
                line();
                keysChanged();
                rules.setConfig(config());
                look();
                if (!prefs.on()) { AppLog.write("switched off: the service ends"); stopSelf(); }
            } else if (ACTION_PAIR.equals(action)) {
                pairNow(intent.getStringExtra(EXTRA_DIGITS));
            } else if (ACTION_CHOOSE.equals(action)) {
                AppLog.write("chosen here: " + Words.choiceTitle(intent.getStringExtra(EXTRA_CHOICE)));
                side.choose(intent.getStringExtra(EXTRA_CHOICE));
                if (!prefs.on()) stopSelf();
            } else if (ACTION_AGAIN.equals(action)) {
                side.again();
            } else if (ACTION_RETRY.equals(action)) {
                AppLog.write("look again (asked on the screen)");
                rules.setConfig(config());
                look();
                rules.retry();
                publish();
            } else if (ACTION_VPN_FAILED.equals(action)) {
                rules.onVpnFailed(why == null ? "unknown" : why);
                rules.setConfig(config());           // the VPN may no longer be allowed
                publish();
            } else if (!prefs.on()) {
                stopSelf();
            }
        });
        return START_STICKY;
    }

    @Override public void onDestroy() {
        running = false;
        instance = null;
        final java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        handler.post(() -> {
            if (line != null) { line.stop(); line = null; }
            if (joiner != null) joiner.leave();
            if (hotspot != null) hotspot.close();
            if (rules != null) rules.stop("the app stopped");
            if (receiver != null) { try { unregisterReceiver(receiver); } catch (RuntimeException ignored) { } }
            if (wifiCb != null) { try { getSystemService(android.net.ConnectivityManager.class).unregisterNetworkCallback(wifiCb); } catch (RuntimeException ignored) { } }
            handler.removeCallbacks(poll);
            handler.removeCallbacks(lookSoon);
            for (Runnable r : timers.values()) handler.removeCallbacks(r);
            timers.clear();
            stopAnnounce();
            done.countDown();
        });
        try { done.await(3, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
        net.shutdownNow();
        thread.quitSafely();
        AppLog.write("service stopped");
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    // ------------------------------------------------------------------ the state

    private LinkRules.Config config() {
        LinkRules.Config c = new LinkRules.Config();
        c.on = prefs.on();
        c.kind = prefs.kind();
        c.codeSet = prefs.paired();
        c.mayWriteSettings = mayWriteSettings(this);
        c.vpnAllowed = vpnAllowed(this);
        return c;
    }

    public static boolean mayWriteSettings(Context c) {
        return c.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED;
    }

    public static boolean vpnAllowed(Context c) {
        try { return VpnService.prepare(c) == null; } catch (RuntimeException e) { return false; }
    }

    /**
     * The car's side of the link, as it really is now: the phone's hotspot joined for a cable session; else this car's own
     * hotspot (wireless Android Auto, or a cable session on it); else a Wi-Fi without internet whose gateway may be the
     * phone. (The phone's ordinary hotspot has internet: it is not a link but "shared", see look().)
     */
    private SoftAp.Info link() {
        if (joiner != null && joiner.link() != null) { PhoneWifi.use(joiner.network()); return joiner.link(); }
        SoftAp.Info ap = hotspot != null && hotspot.info() != null ? hotspot.info() : SoftAp.info(this);
        if (ap != null && (prefs.wireless() || sayCode != null)) { PhoneWifi.forget(); return ap; }
        if (!prefs.wired()) { PhoneWifi.forget(); return null; }
        return PhoneWifi.info(this);
    }

    private void look() {
        boolean up = link() != null;
        rules.onHotspot(up);
        // on the phone's ordinary hotspot: Android gives this car the phone's internet; nothing to do but say so
        rules.onShared(!up && prefs.wired() && (joiner.shared() || PhoneWifi.shared(this)));
        if (up && prefs.paired() && prefs.on()) startAnnounce(); else stopAnnounce();
        publish();
    }

    // ------------------------------------------------------------------ the cable session (the phone calls over Bluetooth)

    /** Listens for the phone, or not, as the settings are now. */
    private void line() {
        boolean want = prefs.on() && prefs.wired();
        String test = prefs.testChannel();
        if (line != null && (!want || !test.equals(lineTest))) { line.stop(); line = null; lineDown("switched off"); }
        if (want && line == null) {
            lineTest = test;
            line = new PhoneLine(this, handler, test, this);
            line.start();
        }
    }

    private String lineTest = "";

    @Override public List<String> keys() { return prefs.keys(); }

    /**
     * The keys a phone may prove itself with now: while a phone is on the cable (on the line), that phone's alone, so that
     * the internet always comes from the phone Android Auto runs on; otherwise any paired phone's: the phone app
     * answers on the car's Wi-Fi only.
     */
    private List<String> wanted() {
        String on = line == null ? null : line.upKey();
        return on != null ? java.util.Collections.singletonList(on) : prefs.keys();
    }

    /** A phone was paired or forgotten: what rests on a key that is gone ends. */
    private void keysChanged() {
        List<String> keys = prefs.keys();
        rules.onKeys(keys);
        String on = line == null ? null : line.upKey();
        if (on != null && !keys.contains(on)) line.hangUp();
    }

    @Override public void lineUp(String key, String address, String name) {
        prefs.metPhone(key, address, name);
        awaySince = 0;
        facts();
        side.channelUp();
    }

    @Override public void lineDown(String why) {
        side.channelDown();
        if (awaySince == 0) awaySince = System.currentTimeMillis();
        publish();
    }

    @Override public void lineMessage(Msg m) { side.message(m); publish(); }

    /** The phone is gone for good, and the link with it: this car goes back to how it was. */
    private void away() {
        if (awaySince == 0 || line != null && line.isUp()) return;
        if (System.currentTimeMillis() - awaySince < AWAY_MS || LinkRules.CONNECTED.equals(rules.status().state) || joiner.shared()) return;
        if (sayCode == null && joiner.state() == Joiner.State.NONE && !hotspot.isOpen()) return;
        AppLog.write("the phone is gone: the cable session ends here");
        sayCode = null;
        joiner.leave();
        hotspot.close();
    }

    private void joined() {
        if (!running) return;
        look();
        if (joiner.link() != null) phoneAt(joiner.link().gateway, joiner.port());
    }

    @Override public void join(CarSide.Join j) { joiner.join(j); }
    @Override public void leave() { joiner.leave(); }

    @Override public void openHotspot(boolean known) {
        hotspot.open(known, new CarHotspot.Result() {
            @Override public void open(String ssid, String pass, String sec) { look(); side.hotspotOpen(ssid, pass, sec); }
            @Override public void failed(String why) { side.hotspotFailed(why); look(); }
            @Override public void closed() { look(); }
        });
    }

    @Override public void closeHotspot() { hotspot.close(); look(); }

    /** The phone said (or the joined hotspot shows) where it is: asked there at once, a few times (a phone just joined can be slow). */
    @Override public void phoneAt(final String ip, final int port) {
        final List<String> keys = wanted();
        look();
        if (keys.isEmpty()) return;
        net.execute(() -> {
            for (int i = 0; i < 6 && running; i++) {
                Contract.Hello h = hello(new Contract.Phone(ip, port), keys, newCn());
                if (h != null) {
                    final Contract.Phone p = new Contract.Phone(ip, port, h.key);
                    handler.post(() -> { if (running) { look(); rules.onFound(p, "told over Bluetooth"); publish(); } });
                    return;
                }
                try { Thread.sleep(1_000); } catch (InterruptedException e) { return; }
            }
        });
    }

    @Override public void show(String code, String choice) {
        if (code != null && !code.equals(sayCode)) AppLog.write("cable: " + code);
        sayCode = code;
        if (!choice.equals(prefs.choice())) prefs.setChoice(choice);
    }

    @Override public boolean send(Msg m) { return line != null && line.send(m); }

    /** Tells the phone how things are here (CarSide sends only what changed). */
    private void facts() {
        if (side == null || rules == null) return;
        CarSide.Facts f = new CarSide.Facts();
        android.net.wifi.WifiManager wm = getApplicationContext().getSystemService(android.net.wifi.WifiManager.class);
        f.wifi = wm.isWifiEnabled();
        SoftAp.Info own = hotspot.info(), ap = own != null ? own : SoftAp.info(this);
        f.hotspot = hotspot.isOpen() ? "ours" : ap != null || SoftAp.realUp(this) ? "car" : "none";
        f.hotspotIp = ap == null ? null : ap.address;
        f.online = PhoneWifi.online(this, joiner.network());
        f.canHotspot = CarHotspot.allowed(this) && !"car".equals(f.hotspot);
        f.vpn = (LinkRules.VPN.equals(prefs.kind()) ? vpnAllowed(this) : mayWriteSettings(this)) ? "ok" : "ask";
        String st = rules.status().state;
        String on = line == null ? null : line.upKey();          // (told to the phone on the line: through it, not through another one)
        boolean connected = LinkRules.CONNECTED.equals(st) && (on == null || on.equals(rules.phoneKey()));
        f.join = joiner.id();
        switch (joiner.state()) {
            case JOINING: f.link = "joining"; break;
            case JOINED: f.link = joiner.shared() ? "shared" : connected ? "connected" : "joined"; break;
            case FAILED: f.link = "failed"; f.error = joiner.error(); break;
            default: f.join = ""; f.link = connected ? "connected" : LinkRules.SHARED.equals(st) ? "shared" : "none";
        }
        side.facts(f);
    }

    private void publish() {
        if (rules == null) return;
        status = rules.status();
        inUse = status.connected || status.loggedIn ? rules.phoneKey() : null;
        if (inUse != null) prefs.metPhone(inUse, null, null);
        facts();
        String code = sayCode;
        String text = code != null ? Words.of(code).title : stateText(status.state);
        if (!text.equals(shownState)) {
            shownState = text;
            getSystemService(NotificationManager.class).notify(1, notification(text));
        }
    }

    /** The key of the phone whose internet this car uses now, or null (kept in memory for the screen; never logged). */
    private volatile String inUse;
    public static String inUse() { LinkService s = instance; return s == null ? null : s.inUse; }

    private String phoneName(String key) {
        if (key != null) for (PhoneBook.Entry e : prefs.phones()) if (e.key.equals(key)) return e.name;
        return "";
    }

    private String stateText(String state) {
        switch (state) {
            case LinkRules.CONNECTED: return getString(R.string.state_connected);
            case LinkRules.SHARED: return getString(R.string.state_shared);
            case LinkRules.NO_HOTSPOT: return getString(R.string.state_waiting);
            case LinkRules.LOOKING: case LinkRules.FOUND: case LinkRules.LOGGED_IN: return getString(R.string.state_looking);
            case LinkRules.NO_CODE: return getString(R.string.state_no_code);
            case LinkRules.NEEDS_GRANT: return getString(R.string.state_needs_grant);
            case LinkRules.NEEDS_CONSENT: return getString(R.string.state_needs_consent);
            default: return getString(R.string.state_off);
        }
    }

    private Notification notification(String text) {
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle(getString(R.string.app_name))
                .setContentText(text)
                .setContentIntent(PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE))
                .setOngoing(true)
                .build();
    }

    private String json() {
        try {
            LinkRules.Status s = status;
            JSONObject o = new JSONObject();
            o.put("service", true);
            o.put("version", BuildConfig.VERSION_NAME);
            o.put("on", s.on);
            o.put("kind", s.kind);
            o.put("state", s.state);
            o.put("codeSet", s.codeSet);
            o.put("pair", pairState);
            o.put("hotspot", s.hotspot);
            o.put("phoneFound", s.phoneFound);
            o.put("phone", s.phone);
            o.put("phoneName", phoneName(inUse));
            o.put("phones", prefs.keys().size());
            o.put("loggedIn", s.loggedIn);
            o.put("connected", s.connected);
            o.put("phoneInternet", s.phoneInternet == null ? JSONObject.NULL : (Object) s.phoneInternet);
            o.put("lastError", s.lastError);
            o.put("lastErrorAt", s.lastErrorAt);
            o.put("mayWriteSettings", mayWriteSettings(this));
            o.put("vpnAllowed", vpnAllowed(this));
            String now;
            try { now = Settings.Global.getString(getContentResolver(), SystemProxy.SETTING); } catch (RuntimeException e) { now = null; }
            o.put("httpProxy", now == null ? "" : now);
            o.put("announce", announce != null);
            o.put("wireless", prefs.wireless());
            o.put("wired", prefs.wired());
            o.put("cable", prefs.choice());
            o.put("say", sayCode == null ? "" : sayCode);
            o.put("line", line == null ? "closed" : line.isUp() ? "up" : line.pairingOpen() ? "pairing" : line.state());
            o.put("join", joiner == null ? "" : joiner.state().toString().toLowerCase(java.util.Locale.US) + (joiner.error() == null ? "" : ": " + joiner.error()));
            o.put("ownHotspotOpen", hotspot != null && hotspot.isOpen());
            o.put("mayOpenHotspot", CarHotspot.allowed(this));
            o.put("carOnline", PhoneWifi.online(this, joiner == null ? null : joiner.network()));
            o.put("shared", s.shared);
            o.put("meteredWifi", PhoneWifi.shared(this));       // the raw sign: a Wi-Fi with internet that Android marks metered
            o.put("phoneWifiId", prefs.phoneWifiId());
            SoftAp.Info l = link();
            o.put("link", l == null ? "" : l.toString());
            o.put("linkKind", l == null ? "" : l.gateway != null ? "phone-hotspot" : "own-hotspot");
            o.put("vpn", CarVpnService.statusJson());
            return o.toString();
        } catch (JSONException e) {
            return "{}";
        }
    }

    // ------------------------------------------------------------------ pairing with six digits

    /**
     * Finds the phone with pairing open and runs SPAKE2 with it (Pake): the share, the phone's share and confirmation
     * (checked here first: a phone that does not know the digits gets nothing more), then this car's confirmation. The
     * key both worked out is kept next to those of the other phones (PhoneBook). Service thread.
     *
     * Over Bluetooth first (the phone calls while it shows the digits; PhoneLine), given PAIR_LINE_MS. Else over Wi-Fi, where
     * it looks at: the link (the same places the probe looks: this car's hotspot, or the phone's), then every Wi-Fi
     * this car is a client of (PhoneWifi.lans: home Wi-Fi too), each socket bound to that Wi-Fi. The phone answers
     * pairing on all its Wi-Fi addresses while its window is open (phone app 1.5.1 and later), so a car and a phone on
     * the same home Wi-Fi pair without Android Auto.
     */
    private void pairNow(final String digits) {
        if (!Pake.isDigits(digits)) { pairState = P_WRONG; return; }
        if (!prefs.on()) { pairState = ""; return; }
        if (!pairRunning.compareAndSet(false, true)) return;
        final String test = prefs.testPhone();
        final SoftAp.Info ap = link();
        final List<PhoneWifi.Lan> lans = PhoneWifi.lans(this);
        String testLan = prefs.testLan();
        if (!testLan.isEmpty()) {         // tests only: a pretend Wi-Fi (as testHotspot), its sockets not bound
            try { String[] t = testLan.split("/"); Discovery.toInt(t[0]); lans.add(new PhoneWifi.Lan(new SoftAp.Info(t[0], t.length > 1 ? Integer.parseInt(t[1]) : 24, "test"), null)); }
            catch (RuntimeException ignored) { }
        }
        if (ap != null) for (java.util.Iterator<PhoneWifi.Lan> it = lans.iterator(); it.hasNext(); ) if (it.next().info.address.equals(ap.address)) it.remove();
        pairState = P_LOOKING;
        final PhoneLine bt = line;
        final boolean noWifi = ap == null && lans.isEmpty() && test.isEmpty();
        if (noWifi) AppLog.write("pairing: waiting for the phone's call over Bluetooth (no Wi-Fi to look on)");
        else AppLog.write("pairing: looking for the phone with pairing open on " + (ap == null ? "" : "the link " + ap + (lans.isEmpty() ? "" : " and "))
                + (lans.isEmpty() ? "" : "the Wi-Fi " + lans));
        net.execute(() -> {
            String result = P_NONE;
            try {
                Boolean called = pairOnLine(bt, digits, noWifi ? 3 * PAIR_LINE_MS : PAIR_LINE_MS);
                if (called != null) { result = called ? P_PAIRED : P_WRONG; return; }
                if (noWifi) { result = P_NO_LINK; AppLog.write("pairing: the phone did not call over Bluetooth"); return; }
                Map<Contract.Phone, android.net.Network> found = new java.util.LinkedHashMap<>();
                boolean[] older = {false};
                // twice: quickly, then (nothing found) slowly: a phone in Wi-Fi power saving can take longer than 300 ms to
                // answer a connection from a host it has not talked to yet (seen on the car: missed, then found at once)
                for (int pass = 0; pass < 2 && found.isEmpty() && running; pass++) {
                    final int ms = pass == 0 ? Discovery.CONNECT_MS : Discovery.SLOW_CONNECT_MS;
                    if (pass > 0) AppLog.write("pairing: nothing at once; looking again, more slowly");
                    if (!test.isEmpty()) {
                        String[] t = test.split(":");
                        try { for (Contract.Phone p : pairingPhones(java.util.Collections.singletonList(t[0]), t.length > 1 ? Integer.parseInt(t[1]) : Contract.PROXY_PORT, older, null, ms)) found.put(p, null); }
                        catch (NumberFormatException ignored) { }
                    }
                    if (found.isEmpty() && ap != null) {
                        List<String> hosts = ap.gateway != null ? java.util.Collections.singletonList(ap.gateway) : Discovery.hosts(ap.address, ap.prefix);
                        for (Contract.Phone p : pairingPhones(hosts, Contract.PROXY_PORT, older, null, ms)) found.put(p, null);
                    }
                    for (PhoneWifi.Lan lan : lans) {
                        if (!found.isEmpty()) break;
                        for (Contract.Phone p : pairingPhones(Discovery.hosts(lan.info.address, lan.info.prefix), Contract.PROXY_PORT, older, lan.network, ms)) found.put(p, lan.network);
                    }
                }
                if (found.isEmpty()) result = older[0] ? P_OLDER : P_NONE;
                for (Map.Entry<Contract.Phone, android.net.Network> e : found.entrySet()) {
                    Contract.Phone phone = e.getKey();
                    android.net.Network via = e.getValue();
                    pairState = P_PAIRING;
                    Pake car = new Pake(true, digits, random);
                    String raw = get(phone, Contract.pairStartPath(car.share()), via);
                    String[] answer = Contract.status(raw) == 200 ? Contract.pairAnswer(Contract.body(raw)) : null;
                    Pake.Result r = answer == null ? null : car.finish(answer[1]);
                    if (r == null || !r.confirms(answer[2])) { result = P_WRONG; AppLog.write("pairing: " + phone.ip + " does not have these digits"); continue; }
                    raw = get(phone, Contract.pairFinishPath(answer[0], r.mine), via);
                    if (Contract.status(raw) != 200) { result = P_WRONG; AppLog.write("pairing: " + phone.ip + " did not take the confirmation"); continue; }
                    prefs.addPhone(r.key, null, null);
                    result = P_PAIRED;
                    AppLog.write("pairing: done with the phone at " + phone.ip + ": a new key");
                    break;
                }
                if (P_NONE.equals(result)) AppLog.write("pairing: no phone with pairing open found");
                if (P_OLDER.equals(result)) AppLog.write("pairing: the phone app is older than 1.5.0");
            } finally {
                pairState = result;
                pairRunning.set(false);
                handler.post(() -> {
                    if (!running) return;
                    keysChanged();
                    rules.setConfig(config());
                    look();
                    rules.retry();
                    publish();
                });
            }
        });
    }

    private static final long PAIR_LINE_MS = 6_000;

    /** Pairs over Bluetooth if the phone is on the line with pairing open within waitMs: true or false (other digits); null: it was not. */
    private Boolean pairOnLine(PhoneLine l, String digits, long waitMs) {
        if (l == null) return null;
        long end = System.currentTimeMillis() + waitMs;
        while (!l.pairingOpen()) {
            if (!running || System.currentTimeMillis() > end) return null;
            try { Thread.sleep(200); } catch (InterruptedException e) { return null; }
        }
        pairState = P_PAIRING;
        final java.util.concurrent.LinkedBlockingQueue<String> got = new java.util.concurrent.LinkedBlockingQueue<>();
        String[] who = l.pairingWho();
        if (!l.pair(digits, key -> got.add(key == null ? "" : key))) return null;
        String key;
        try { key = got.poll(25, TimeUnit.SECONDS); } catch (InterruptedException e) { return null; }
        if (key == null || key.isEmpty()) { AppLog.write("pairing: the phone does not have these digits"); return false; }
        prefs.addPhone(key, who[0], who[1]);
        AppLog.write("pairing: done over Bluetooth: a new key");
        return true;
    }

    /** The hosts (port) whose hello says pairing is open. */
    private List<Contract.Phone> pairingPhones(List<String> hosts, final int port, final boolean[] older, final android.net.Network via, final int connectMs) {
        final List<Contract.Phone> out = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        ExecutorService pool = Executors.newFixedThreadPool(Discovery.PARALLEL);
        for (final String ip : hosts) {
            pool.execute(() -> {
                if (!running) return;
                Contract.Phone p = new Contract.Phone(ip, port);
                String raw = get(p, Contract.helloPath(newCn()), via, connectMs);
                if (Contract.status(raw) != 200) return;
                Contract.Hello h = Contract.hello(Contract.body(raw), (String) null, "");
                if (h.older) older[0] = true;
                if (h.pairing) out.add(p);
            });
        }
        pool.shutdown();
        try { pool.awaitTermination(60, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
        pool.shutdownNow();
        return new java.util.ArrayList<>(out);
    }

    // ------------------------------------------------------------------ the phone's announces (UDP 29081)

    private void startAnnounce() {
        if (announce != null) return;
        final DatagramSocket s;
        try {
            s = new DatagramSocket(null);
            s.setReuseAddress(true);
            s.bind(new InetSocketAddress(Contract.ANNOUNCE_PORT));
        } catch (Exception e) {
            AppLog.write("the announce port " + Contract.ANNOUNCE_PORT + " could not be opened (" + e.getMessage() + "): the probe alone finds the phone");
            return;
        }
        announce = s;
        Thread t = new Thread(() -> {
            byte[] buf = new byte[512];
            while (announce == s) {
                try {
                    DatagramPacket p = new DatagramPacket(buf, buf.length);
                    s.receive(p);
                    final String text = new String(p.getData(), 0, p.getLength(), StandardCharsets.US_ASCII);
                    final String from = p.getAddress().getHostAddress();
                    handler.post(() -> {
                        if (!running) return;
                        Contract.Phone phone = Contract.announce(text, from, wanted());
                        if (phone == null) { AppLog.write("an announce from " + from + " was not taken (not a paired phone, or not the one on the cable)"); return; }
                        rules.onFound(phone, "its announce");
                        publish();
                    });
                } catch (Exception e) {
                    if (announce != s) return;
                }
            }
        }, "autotether-announce");
        t.setDaemon(true);
        t.start();
    }

    private void stopAnnounce() {
        DatagramSocket s = announce;
        announce = null;
        if (s != null) s.close();
    }

    // ------------------------------------------------------------------ LinkRules.Host

    @Override public long now() { return System.currentTimeMillis(); }

    @Override public void probe() {
        final List<String> keys = wanted();
        final String test = prefs.testPhone();
        final SoftAp.Info ap = link();
        if (keys.isEmpty() || (ap == null && test.isEmpty())) { rules.onProbeDone(false); return; }
        net.execute(() -> {
            Contract.Phone found = null;
            if (!test.isEmpty()) {
                String[] p = test.split(":");
                try {
                    Contract.Phone t = new Contract.Phone(p[0], p.length > 1 ? Integer.parseInt(p[1]) : Contract.PROXY_PORT);
                    Contract.Hello h = hello(t, keys, newCn());
                    if (h != null) found = new Contract.Phone(t.ip, t.port, h.key);
                } catch (NumberFormatException ignored) { }
            }
            if (found == null && ap != null) found = scan(ap, keys);
            final Contract.Phone f = found;
            handler.post(() -> {
                if (!running) return;
                if (f != null) rules.onFound(f, "the probe");
                rules.onProbeDone(f != null);
                publish();
            });
        });
    }

    /** Every host of the hotspot's subnet (Discovery.hosts) on port 29080, PARALLEL at a time; the first proven phone. */
    private Contract.Phone scan(SoftAp.Info ap, final List<String> keys) {
        // on the phone's own hotspot the phone is the gateway: only it is asked
        List<String> hosts = ap.gateway != null ? java.util.Collections.singletonList(ap.gateway) : Discovery.hosts(ap.address, ap.prefix);
        noAnswer = "not the phone's proof";
        final int ms = ap.gateway != null ? Discovery.SLOW_CONNECT_MS : Discovery.CONNECT_MS;
        ExecutorService pool = Executors.newFixedThreadPool(Discovery.PARALLEL);
        final AtomicReference<Contract.Phone> hit = new AtomicReference<>();
        for (final String ip : hosts) {
            pool.execute(() -> {
                if (hit.get() != null || !running) return;
                Contract.Phone p = new Contract.Phone(ip, Contract.PROXY_PORT);
                Contract.Hello h = hello(p, keys, newCn(), ms);
                if (h != null) hit.compareAndSet(null, new Contract.Phone(p.ip, p.port, h.key));
            });
        }
        pool.shutdown();
        try { pool.awaitTermination(60, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
        pool.shutdownNow();
        if (hit.get() == null && ap.gateway != null) AppLog.write("no answer from the phone: " + noAnswer);
        return hit.get();
    }

    @Override public void login(final Contract.Phone phone) {
        final String code = phone.key;
        if (code == null) return;
        net.execute(() -> {
            String cn = newCn();
            Contract.Hello h = hello(phone, java.util.Collections.singletonList(code), cn);
            boolean ok = false;
            String error;
            if (h == null) error = "no answer";
            else {
                String raw = get(phone, Contract.loginPath(code, cn, h.sn));
                int st = Contract.status(raw);
                ok = st == 200;
                error = ok ? "" : st == 403 ? "refused (403)" : st < 0 ? "no answer" : "HTTP " + st;
            }
            final boolean fOk = ok;
            final String fError = error;
            final boolean internet = h != null && h.internet;
            handler.post(() -> { if (running) { rules.onLogin(phone, fOk, fError, internet); publish(); } });
        });
    }

    @Override public void check(final Contract.Phone phone) {
        if (phone.key == null) return;
        net.execute(() -> {
            Contract.Hello h = hello(phone, java.util.Collections.singletonList(phone.key), newCn());
            handler.post(() -> {
                if (!running) return;
                rules.onCheck(phone, h != null, h != null && h.loggedIn, h != null && h.internet, h == null ? "no answer to the hello" : "");
                publish();
            });
        });
    }

    @Override public void setProxy(String value) {
        try {
            String now = Settings.Global.getString(getContentResolver(), SystemProxy.SETTING);
            if (value.equals(now)) return;
            prefs.setLastSet(value);
            if (!Settings.Global.putString(getContentResolver(), SystemProxy.SETTING, value)) AppLog.write("http_proxy NOT set: refused");
            else if (!SystemProxy.empty(now) && !SystemProxy.ours(now, "")) AppLog.write("note: http_proxy held another value before");
        } catch (SecurityException e) {
            AppLog.write("http_proxy NOT set: WRITE_SECURE_SETTINGS is not granted");
        }
    }

    /** Clears http_proxy, only when it holds a value this app set (never someone else's proxy). */
    @Override public void clearProxy(String why) {
        try {
            String now = Settings.Global.getString(getContentResolver(), SystemProxy.SETTING);
            if (SystemProxy.ours(now, prefs.lastSet())) {
                Settings.Global.putString(getContentResolver(), SystemProxy.SETTING, SystemProxy.NONE);
                AppLog.write("http_proxy " + now + " cleared (" + why + ")");
            }
            prefs.setLastSet("");
        } catch (SecurityException e) {
            if (!prefs.lastSet().isEmpty()) AppLog.write("http_proxy NOT cleared (" + why + "): WRITE_SECURE_SETTINGS is not granted");
        }
    }

    @Override public void startVpn(Contract.Phone phone) {
        SoftAp.Info ap = link();
        CarVpnService.start(this, phone.ip, phone.port, phone.key, ap == null ? "" : Discovery.subnet(ap.address, ap.prefix));
    }

    @Override public void stopVpn(String why) { CarVpnService.stop(this, why); }

    @Override public void later(final String timer, long ms) {
        cancel(timer);
        Runnable r = new Runnable() {
            @Override public void run() {
                if (timers.get(timer) != this) return;
                timers.remove(timer);
                if (!running) return;
                rules.onTimer(timer);
                publish();
            }
        };
        timers.put(timer, r);
        handler.postDelayed(r, ms);
    }

    @Override public void cancel(String timer) {
        Runnable r = timers.remove(timer);
        if (r != null) handler.removeCallbacks(r);
    }

    @Override public void log(String line) { AppLog.write(line); }

    // ------------------------------------------------------------------ HTTP to the phone

    private String newCn() {
        byte[] b = new byte[16];
        random.nextBytes(b);
        return Contract.hex(b);
    }

    /** The phone's checked hello (proven with one of these keys: Hello.key), or null. */
    private static Contract.Hello hello(Contract.Phone p, List<String> keys, String cn) { return hello(p, keys, cn, Discovery.SLOW_CONNECT_MS); }

    private static Contract.Hello hello(Contract.Phone p, List<String> keys, String cn, int connectMs) {
        String raw = get(p, Contract.helloPath(cn), null, connectMs);
        if (Contract.status(raw) != 200) return null;
        Contract.Hello h = Contract.hello(Contract.body(raw), keys, cn);
        return h.ok ? h : null;
    }

    private static String get(Contract.Phone p, String path) { return get(p, path, null, Discovery.SLOW_CONNECT_MS); }

    private static String get(Contract.Phone p, String path, android.net.Network via) { return get(p, path, via, Discovery.SLOW_CONNECT_MS); }

    /** One GET to the phone; via: the Wi-Fi to bind the socket to (null: the phone's hotspot when on it, else as Android routes). */
    private static String get(Contract.Phone p, String path, android.net.Network via, int connectMs) {
        try (Socket s = new Socket()) {
            if (via != null) via.bindSocket(s); else PhoneWifi.bind(s);
            s.connect(new InetSocketAddress(InetAddress.getByName(p.ip), p.port), connectMs);
            s.setSoTimeout(Discovery.READ_MS);
            OutputStream out = s.getOutputStream();
            out.write(("GET " + path + " HTTP/1.1\r\nHost: " + p + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            out.flush();
            InputStream in = s.getInputStream();
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[2048];
            int n;
            while ((n = in.read(buf)) > 0 && b.size() < MAX_ANSWER) b.write(buf, 0, n);
            return new String(b.toByteArray(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            noAnswer = p + ": " + e.getMessage();
            return null;
        }
    }

    /** Why the last request had no answer (the log names it when only the phone's own address was asked). */
    private static volatile String noAnswer = "";
}
