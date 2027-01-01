package dev.autotether.phone;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import dev.autotether.car.CarSide;

/**
 * The cable session on the desk: the phone app's Plan and the car app's CarSide talk over the real channel (Chan) of
 * each app, with a TCP connection in the place of Bluetooth; the Wi-Fi of both sides is pretended.
 */
final class CableTests {
    private CableTests() { }

    static final String KEY = DeskTests.CODE;
    static final SecureRandom RND = new SecureRandom();

    static void check(String name, boolean ok) { DeskTests.check("cable: " + name, ok); }

    static void run() throws Exception {
        sameFiles();
        messages();
        channel();
        pairing();
        negotiation();
    }

    // ------------------------------------------------------------------ the shared files and messages

    static void sameFiles() throws IOException {
        Path phone = Paths.get("app/src/dev/autotether/phone"), car = Paths.get("car/android/app/src/main/java/dev/autotether/car");
        for (String f : new String[] {"Msg", "Chan", "Words", "Pake"}) {
            String a = new String(Files.readAllBytes(phone.resolve(f + ".java")), "UTF-8").replace("\r", ""), b = new String(Files.readAllBytes(car.resolve(f + ".java")), "UTF-8").replace("\r", "");
            check(f + ".java is the same in both apps", a.substring(a.indexOf('\n')).equals(b.substring(b.indexOf('\n'))));
        }
    }

    static void messages() {
        Msg m = new Msg("join").put("ssid", "Caf\u00e9 & Co = 100%").put("pass", "a b+c").put("empty", "").put("none", (String) null).put("n", 7);
        Msg r = Msg.parse(m.encode());
        check("a message comes back as it was", m.equals(r) && r.num("n", 0) == 7 && r.get("empty").isEmpty() && r.get("none") == null);
        check("a message in the log shows no value", !m.toString().contains("a b") && m.toString().contains("pass"));
        for (String bad : new String[] {"", "x", "a=1", "t=x&t=y", "t=%", "t=%zz", "=x", "t=a b"}) check("not a message: \"" + bad + "\"", Msg.parse(bad) == null);
        for (String c : Words.codes()) {
            Words.W w = Words.of(c);
            check("words for " + c, !w.title.isEmpty() && (w.kind == Words.PROBLEM ? w.todo.length() > 20 && !w.who.isEmpty() : w.phone.length() > 3 && w.car.length() > 3)
                    && (w.action == null) == (w.button == null));
        }
    }

    // ------------------------------------------------------------------ the channel

    static final class End implements Chan.Events {
        volatile boolean up, open;
        volatile String down;
        final LinkedBlockingQueue<Msg> got = new LinkedBlockingQueue<>();
        @Override public void hello(String v, boolean p) { open = p; }
        @Override public void up() { up = true; }
        @Override public void message(Msg m) { got.add(m); }
        @Override public void down(String why) { down = why; }
    }

    static Socket[] pair() throws IOException {
        try (ServerSocket ss = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Socket a = new Socket(ss.getInetAddress(), ss.getLocalPort());
            Socket b = ss.accept();
            a.setTcpNoDelay(true); b.setTcpNoDelay(true);
            return new Socket[] {a, b};
        }
    }

    static void closeQuietly(Socket s) { try { s.close(); } catch (IOException ignored) { } }

    static void until(BooleanSupplier b) throws InterruptedException {
        for (int i = 0; i < 500 && !b.getAsBoolean(); i++) Thread.sleep(10);
    }

    static Thread bg(Runnable r) { Thread t = new Thread(r); t.setDaemon(true); t.start(); return t; }

    /** A phone and a car channel over TCP: the two ends' events after the handshake. */
    static Object[] connect(String phoneKey, String carKey) throws Exception {
        Socket[] s = pair();
        End p = new End();
        End c = new End();
        Chan phone = new Chan(true, phoneKey, "1", false, null, s[0].getInputStream(), s[0].getOutputStream(), RND, p);
        Chan car = new Chan(false, carKey, "1", false, null, s[1].getInputStream(), s[1].getOutputStream(), RND, c);
        phone.onClose(() -> closeQuietly(s[0]));
        car.onClose(() -> closeQuietly(s[1]));
        bg(phone::run);
        bg(car::run);
        until(() -> (p.up && c.up) || (p.down != null && c.down != null));
        return new Object[] {phone, car, p, c};
    }

    static void channel() throws Exception {
        Object[] x = connect(KEY, KEY);
        Chan phone = (Chan) x[0], car = (Chan) x[1];
        End p = (End) x[2], c = (End) x[3];
        check("both with the same key: up", p.up && c.up);
        for (int i = 0; i < 50; i++) { phone.send(new Msg("a").put("i", i)); car.send(new Msg("b").put("i", i)); }
        boolean order = true;
        for (int i = 0; i < 50; i++) {
            Msg a = c.got.poll(3, TimeUnit.SECONDS), b = p.got.poll(3, TimeUnit.SECONDS);
            order &= a != null && b != null && a.num("i", -1) == i && b.num("i", -1) == i;
        }
        check("messages both ways, in order", order);
        car.close();
        until(() -> p.down != null && c.down != null);
        check("the end is told to both", p.down != null && "closed here".equals(c.down) && !phone.send(new Msg("late")));

        x = connect(KEY, DeskTests.KEY_W);
        check("another key: refused on both sides", Chan.BAD_KEY.equals(((End) x[3]).down) && Chan.BAD_KEY.equals(((End) x[2]).down));
        Socket[] w = pair();          // a car paired with two phones: each gets in with its own key, and the car knows which it is
        End pe = new End(), ce = new End();
        Chan second = new Chan(true, KEY, "1", false, null, w[0].getInputStream(), w[0].getOutputStream(), RND, pe);
        Chan both = new Chan(false, java.util.Arrays.asList(DeskTests.KEY_W, KEY), "1", false, null, w[1].getInputStream(), w[1].getOutputStream(), RND, ce);
        second.onClose(() -> closeQuietly(w[0])); both.onClose(() -> closeQuietly(w[1]));
        bg(second::run); bg(both::run);
        until(() -> (pe.up && ce.up) || ce.down != null);
        second.send(new Msg("a").put("i", 1));
        check("the car's second phone: up, and known by its key", pe.up && ce.up && KEY.equals(both.key()) && ce.got.poll(3, TimeUnit.SECONDS) != null);
        second.close();
        x = connect(null, KEY);
        check("the phone not paired: said so", Chan.NOT_PAIRED.equals(((End) x[3]).down) && Chan.NOT_PAIRED.equals(((End) x[2]).down));
        x = connect(KEY, null);
        check("the car not paired: said so", Chan.NOT_PAIRED.equals(((End) x[3]).down) && Chan.NOT_PAIRED.equals(((End) x[2]).down));

        // what goes over the wire: nothing readable after the proofs, and a stranger who talks like a phone gets no proof
        Socket[] s = pair();
        End e = new End();
        Chan carEnd = new Chan(false, KEY, "1", false, null, s[1].getInputStream(), s[1].getOutputStream(), RND, e);
        carEnd.onClose(() -> closeQuietly(s[1]));
        bg(carEnd::run);
        java.io.DataInputStream in = new java.io.DataInputStream(s[0].getInputStream());
        byte[] hello = frame(in);
        write(s[0], 0, new Msg("hello").put("ch", 1).put("role", "phone").put("v", "1").put("n", "00000000000000000000000000000000").put("paired", true).encode());
        write(s[0], 0, new Msg("proof").put("mac", DeskTests.KEY_W).encode());
        byte[] more = frame(in);
        check("a stranger gets the hello and nothing else", hello != null && more == null && !e.up);
        closeQuietly(s[0]);

        // an unencrypted message after the proofs ends the connection
        Socket[] t = pair();
        End e2 = new End();
        Chan car2 = new Chan(false, KEY, "1", false, null, t[1].getInputStream(), t[1].getOutputStream(), RND, e2);
        car2.onClose(() -> closeQuietly(t[1]));
        bg(car2::run);
        in = new java.io.DataInputStream(t[0].getInputStream());
        Msg h = Msg.parse(new String(frame(in), "UTF-8"));
        String pn = "00000000000000000000000000000001";
        write(t[0], 0, new Msg("hello").put("ch", 1).put("role", "phone").put("v", "1").put("n", pn).put("paired", true).encode());
        write(t[0], 0, new Msg("proof").put("mac", Codes.hmacHex(KEY, "autotether/2 bt phone " + h.get("n") + " " + pn)).encode());
        Msg proof = Msg.parse(new String(frame(in), "UTF-8"));
        check("the car's proof is the one written down", Codes.hmacHex(KEY, "autotether/2 bt car " + pn + " " + h.get("n")).equals(proof.get("mac")));
        until(() -> e2.up);
        write(t[0], 0, new Msg("join").put("ssid", "x").encode());
        until(() -> e2.down != null);
        check("an unencrypted message afterwards ends it", e2.up && e2.down != null && e2.got.isEmpty());
        closeQuietly(t[0]);
    }

    static byte[] frame(java.io.DataInputStream in) {
        try {
            int n = in.readUnsignedShort();
            in.readUnsignedByte();
            byte[] b = new byte[n];
            in.readFully(b);
            return b;
        } catch (IOException e) { return null; }
    }

    static void write(Socket s, int kind, String text) throws IOException {
        byte[] b = text.getBytes("UTF-8");
        java.io.DataOutputStream o = new java.io.DataOutputStream(s.getOutputStream());
        o.writeShort(b.length);
        o.writeByte(kind);
        o.write(b);
        o.flush();
    }

    // ------------------------------------------------------------------ pairing over the channel

    static void pairing() throws Exception {
        Auth auth = new Auth(null, System::currentTimeMillis);
        String digits = auth.openPairing(RND);
        String wrong = digits.equals("000000") ? "000001" : "000000";
        for (String typed : new String[] {wrong, digits}) {
            Socket[] s = pair();
            End p = new End();
            AtomicReference<String> key = new AtomicReference<>("none");
            Chan phone = new Chan(true, (String) null, "1", true, new Chan.Pairing() {
                @Override public String[] start(String share) { return auth.pairStart(share); }
                @Override public boolean finish(String id, String confirm) { return auth.pairFinish(id, confirm); }
            }, s[0].getInputStream(), s[0].getOutputStream(), RND, p);
            phone.onClose(() -> closeQuietly(s[0]));
            // the car app's own class, as on the car
            boolean[] open = {false};
            dev.autotether.car.Chan car = new dev.autotether.car.Chan(false, (String) null, "1", false, null, s[1].getInputStream(), s[1].getOutputStream(), RND, new dev.autotether.car.Chan.Events() {
                @Override public void hello(String v, boolean o) { open[0] = o; }
                @Override public void up() { }
                @Override public void message(dev.autotether.car.Msg m) { }
                @Override public void down(String why) { }
            });
            car.onClose(() -> closeQuietly(s[1]));
            bg(phone::run);
            bg(car::run);
            until(() -> open[0]);
            check("pairing: the car sees that it is open", car.pairingOpen());
            car.pair(typed, RND, key::set);
            until(() -> !"none".equals(key.get()));
            if (typed.equals(digits)) {
                until(() -> p.down != null);
                check("pairing: the right digits give both the same key", key.get() != null && auth.paired() && Chan.PAIRED_NOW.equals(p.down)
                        && key.get().equals(savedKey(auth, key.get())));
            } else {
                check("pairing: other digits give none, and cost a try", key.get() == null && !auth.paired() && auth.pairTriesLeft() == Auth.PAIR_TRIES - 1);
            }
            car.close();
            phone.close();
        }
    }

    /** The key again if the phone has the same one (Auth keeps it to itself: asked with a proof). */
    static String savedKey(Auth a, String key) { return Codes.hmacHex(key, "autotether/2 phone aa bb").equals(a.phoneProof("aa", "bb")) ? key : null; }

    // ------------------------------------------------------------------ the negotiation

    /** The pretended world: both devices' Wi-Fi, one event queue, timers fired by the test. */
    static final class World implements Plan.Host, CarSide.Host {
        final LinkedBlockingQueue<Runnable> q = new LinkedBlockingQueue<>();
        final List<String> log = new ArrayList<>(), did = new ArrayList<>(), codes = new ArrayList<>();
        final Map<String, Long> timers = new HashMap<>();
        Plan plan;
        CarSide side = new CarSide(this);
        CarSide.Facts f = new CarSide.Facts();
        Chan phone;
        dev.autotether.car.Chan car;
        String phoneShows, carShows, choice;
        // the phone
        boolean bluetooth = true, nearby = true, ordinaryUp, saver, tile, onCarWifi, ownFails, ownSlow;
        String[] saved, savedCar;
        int own;
        // the car
        boolean joinWorks = true, internet = true, wifiStuck, apFails, apSlow;
        CarSide.Join joined;

        World(String choice) { plan = new Plan(this, choice); f.wifi = true; }

        void bluetoothUp() throws Exception { bluetoothUp(KEY, KEY); }

        void bluetoothUp(String pk, String ck) throws Exception {
            Socket[] s = pair();
            phone = new Chan(true, pk, "1", false, null, s[0].getInputStream(), s[0].getOutputStream(), RND, new Chan.Events() {
                @Override public void hello(String v, boolean o) { }
                @Override public void up() { q.add(plan::channelUp); }
                @Override public void message(Msg m) { q.add(() -> plan.message(m)); }
                @Override public void down(String why) { q.add(() -> plan.channelDown(why)); }
            });
            car = new dev.autotether.car.Chan(false, ck, "1", false, null, s[1].getInputStream(), s[1].getOutputStream(), RND, new dev.autotether.car.Chan.Events() {
                @Override public void hello(String v, boolean o) { }
                @Override public void up() { q.add(() -> { side.channelUp(); }); }
                @Override public void message(dev.autotether.car.Msg m) { q.add(() -> side.message(m)); }
                @Override public void down(String why) { q.add(side::channelDown); }
            });
            phone.onClose(() -> closeQuietly(s[0]));
            car.onClose(() -> closeQuietly(s[1]));
            bg(phone::run);
            bg(car::run);
        }

        void bluetoothDown() { phone.close(); car.close(); }

        void facts() { side.facts(f); }

        /** Runs what happens until nothing has for a while. */
        World settle() throws Exception {
            Runnable r;
            while ((r = q.poll(120, TimeUnit.MILLISECONDS)) != null) r.run();
            return this;
        }

        World fire(String t) throws Exception {
            if (timers.remove(t) == null) throw new IllegalStateException("no timer " + t + " (" + timers + ")");
            plan.timer(t);
            return settle();
        }

        boolean at(String code) { return code.equals(phoneShows) && code.equals(carShows); }
        boolean seen(String... c) { return java.util.Collections.indexOfSubList(codes, java.util.Arrays.asList(c)) >= 0; }

        // --- the phone
        @Override public void later(String t, long ms) { timers.put(t, ms); }
        @Override public void cancel(String t) { timers.remove(t); }
        @Override public void log(String l) { log.add(l); }
        @Override public void send(Msg m) { if (phone != null) phone.send(m); }
        @Override public void show(String c) { phoneShows = c; codes.add(c); }
        @Override public boolean mayBluetooth() { return bluetooth; }
        @Override public String[] serveOnCarWifi(String ip) { if (!onCarWifi) return null; did.add("serve on " + ip); return new String[] {"192.168.5.20", "29080"}; }
        @Override public void endServe() { did.add("end serve"); }
        @Override public boolean mayOpenOwn() { return nearby; }
        @Override public void openOwn() {
            did.add("open own");
            int n = ++own;
            if (ownSlow) return;
            q.add(() -> { if (ownFails) plan.onOwnGone("phone-hotspot-failed"); else plan.onOwn("AndroidShare_" + n, "secret" + n + "xx", "psk", "192.168.40.1", 29080); });
        }
        @Override public void closeOwn() { did.add("close own"); }
        @Override public String[] savedHotspot() { return saved; }
        @Override public boolean hotspotUp() { return ordinaryUp; }
        @Override public boolean dataSaver() { return saver; }
        @Override public boolean hotspotOn() { did.add("hotspot on"); if (tile) q.add(() -> { ordinaryUp = true; plan.onHotspot(true); }); return tile; }
        @Override public void hotspotOff() { did.add("hotspot off"); }
        @Override public String hotspotAddress() { return null; }
        @Override public String[] savedCarHotspot() { return savedCar; }
        @Override public void joinCar(String ssid, String pass, String sec) { did.add("join car " + ssid + " " + pass + " " + sec); q.add(() -> plan.onJoinedCar("192.168.60.7", 29080)); }
        @Override public void leaveCar() { did.add("leave car"); }
        @Override public void choice(String c) { choice = c; }

        // --- the car
        @Override public void join(CarSide.Join j) {
            did.add("car joins " + j.ssid + " " + j.pass + (j.own ? " (own)" : ""));
            f.join = j.id;
            if ("car".equals(f.hotspot) && wifiStuck) { f.link = "failed"; f.error = "wifi-busy"; facts(); return; }
            f.link = "joining"; f.error = null; facts();
            q.add(() -> {
                if (!joinWorks) { f.link = "failed"; f.error = "not-found"; facts(); return; }
                joined = j; f.link = "joined"; facts();
                q.add(() -> { if (internet) { f.link = j.own ? "connected" : "shared"; facts(); } });
            });
        }
        @Override public void leave() { did.add("car leaves"); f.link = "none"; f.join = ""; joined = null; facts(); }
        @Override public void openHotspot(boolean known) {
            did.add("car opens its hotspot" + (known ? " (known)" : ""));
            if (apSlow) return;
            q.add(() -> { if (apFails) side.hotspotFailed("busy"); else side.hotspotOpen(known ? null : "AndroidShare_7", known ? null : "carsecret", "psk"); });
        }
        @Override public void closeHotspot() { did.add("car closes its hotspot"); }
        @Override public void phoneAt(String ip, int port) { did.add("car looks at " + ip); q.add(() -> { if (internet) { f.link = "connected"; facts(); } }); }
        @Override public void show(String c, String ch) { carShows = c; }
        @Override public boolean send(dev.autotether.car.Msg m) { return car != null && car.send(m); }
    }

    static void negotiation() throws Exception {
        World w = new World("auto");
        w.plan.start(false);
        check("before Bluetooth: talking", "talking".equals(w.phoneShows));
        w.facts();
        w.bluetoothUp();
        w.settle();
        check("automatic: the phone's own hotspot, both screens say so", w.at("ok-own") && w.seen("own-opening", "own-joining") && w.did.contains("car joins AndroidShare_1 secret1xx (own)"));
        check("the log never holds the password", !w.log.toString().contains("secret"));
        w.bluetoothDown();
        w.settle();
        check("Bluetooth away: the working link stays", w.phoneShows.equals("ok-own") && !w.did.contains("close own") && w.joined != null);
        w.bluetoothUp();
        w.settle();
        check("Bluetooth back: still the same link", w.at("ok-own") && w.own == 1);
        w.bluetoothDown(); w.settle(); w.f.link = "none"; w.f.join = ""; w.facts(); w.bluetoothUp(); w.settle();
        check("the car app was restarted meanwhile: joins the same hotspot again", w.at("ok-own") && w.own == 1 && java.util.Collections.frequency(w.did, "car joins AndroidShare_1 secret1xx (own)") == 2);
        w.f.link = "failed"; w.f.error = "lost"; w.facts(); w.settle();
        check("the car lost it: joins the same hotspot again", w.at("ok-own") && w.own == 1 && java.util.Collections.frequency(w.did, "car joins AndroidShare_1 secret1xx (own)") == 3);
        w.plan.onOwnGone("phone-hotspot-failed"); w.settle();
        w.fire(Plan.T_RETRY);
        check("Android closed the hotspot: a new one, with its new name", w.at("ok-own") && w.did.contains("car joins AndroidShare_2 secret2xx (own)"));
        w.plan.online(false); w.settle();
        check("the phone offline: said on both", w.at("phone-offline"));
        w.plan.online(true); w.settle();
        w.plan.stop("unplugged"); w.settle();
        check("unplugged: everything undone, nothing shown", w.did.contains("car leaves") && w.did.get(w.did.size() - 1).equals("car leaves") && w.phoneShows == null && w.carShows == null && w.timers.isEmpty());

        w = new World("auto");
        w.ownSlow = true;
        w.plan.start(false); w.facts(); w.bluetoothUp(); w.settle();
        w.bluetoothDown(); w.settle();
        w.plan.onOwn("AndroidShare_9", "secret9xx", "psk", "192.168.40.1", 29080); w.settle();
        check("Bluetooth away when the hotspot opens: nothing joined yet", w.joined == null && "own-joining".equals(w.phoneShows));
        w.bluetoothUp(); w.settle();
        check("... Bluetooth back: the car is asked then", w.at("ok-own") && w.did.contains("car joins AndroidShare_9 secret9xx (own)"));
        w.bluetoothDown(); w.settle(); w.plan.stop("unplugged"); w.settle();
        w.plan.start(false); w.ownSlow = true; w.bluetoothUp(); w.settle();
        check("the car still on the last session's hotspot: told to leave", w.did.contains("car leaves"));

        w = new World("car");
        w.f.canHotspot = true; w.apSlow = true;
        w.plan.start(false); w.facts(); w.bluetoothUp(); w.settle();
        w.bluetoothDown(); w.settle(); w.apSlow = false; w.bluetoothUp(); w.settle();
        check("Bluetooth away while the car opens its hotspot: asked again", w.at("ok-car"));

        w = new World("auto");
        w.f.hotspot = "car"; w.f.hotspotIp = "192.168.5.1"; w.onCarWifi = true; w.wifiStuck = true;
        w.plan.start(false); w.facts(); w.bluetoothUp(); w.settle();
        check("a link that is there already is used first", w.at("ok-link") && w.own == 0 && w.did.contains("serve on 192.168.5.1") && w.did.contains("car looks at 192.168.5.20"));
        w = new World("auto");
        w.f.hotspot = "car"; w.f.hotspotIp = "192.168.5.1"; w.f.link = "connected"; w.onCarWifi = true; w.wifiStuck = true;
        w.plan.start(false); w.facts(); w.bluetoothUp(); w.settle();
        check("the same with the car online over it already (wireless, then plugged in)", w.at("ok-link") && w.own == 0);

        w = new World("own");
        w.f.hotspot = "car"; w.f.hotspotIp = "192.168.5.1"; w.wifiStuck = true;
        w.plan.start(false); w.facts(); w.bluetoothUp(); w.settle();
        check("the car's Wi-Fi taken: the car's turn, plainly", w.at("car-wifi-busy") && Words.of("car-wifi-busy").here(false) && !Words.of("car-wifi-busy").here(true) && w.did.contains("close own"));
        w.onCarWifi = true; w.plan.changed(); w.settle();
        check("the phone gets onto the car's Wi-Fi meanwhile: used", w.at("ok-link"));
        w = new World("own");
        w.f.hotspot = "car"; w.f.hotspotIp = "192.168.5.1"; w.wifiStuck = true;
        w.plan.start(false); w.facts(); w.bluetoothUp(); w.settle();
        w.f.hotspot = "none"; w.f.hotspotIp = null; w.f.link = "none"; w.facts(); w.settle();
        check("the user switches the car's Wi-Fi on: goes on by itself", w.at("ok-own"));

        w = new World("auto");
        w.joinWorks = false; w.f.canHotspot = true;
        w.plan.start(false); w.facts(); w.bluetoothUp(); w.settle();
        check("automatic: the car cannot join, so the car opens one", w.at("ok-car") && w.did.contains("join car AndroidShare_7 carsecret psk") && w.did.contains("car looks at 192.168.60.7"));
        w.plan.stop("unplugged"); w.settle();
        check("unplugged: the car's hotspot closed, the phone off it", w.did.contains("leave car") && w.did.contains("car closes its hotspot"));

        w = new World("auto");
        w.joinWorks = false;
        w.plan.start(false); w.facts(); w.bluetoothUp(); w.settle();
        long first = w.timers.get(Plan.T_RETRY);
        check("nothing works: one problem, tried again later", w.at("car-not-found") && first == 30_000);
        w.f.online = false; w.facts(); w.plan.changed(); w.settle();
        check("small changes do not push the retry away", w.timers.get(Plan.T_RETRY) == first);
        w.fire(Plan.T_RETRY);
        check("the next wait is longer", w.at("car-not-found") && w.timers.get(Plan.T_RETRY) == 60_000);
        w.joinWorks = true; w.side.again(); w.settle();
        check("\"Try again now\" on the car", w.at("ok-own"));

        w = new World("hotspot");
        w.plan.start(false); w.facts(); w.bluetoothUp(); w.settle();
        check("my hotspot: name and password missing", w.at("hotspot-enter"));
        w.saved = new String[] {"My Phone", "mypassword"}; w.saver = true; w.plan.changed(); w.settle();
        check("my hotspot: Data Saver named as the reason", w.at("hotspot-saver"));
        w.saver = false; w.plan.changed(); w.settle();
        check("my hotspot: the user has to switch it on", w.at("hotspot-on") && w.did.contains("hotspot on"));
        w.ordinaryUp = true; w.plan.onHotspot(true); w.settle();
        check("my hotspot on: sent to the car, which joins; no proxy", w.at("ok-hotspot") && w.did.contains("car joins My Phone mypassword"));
        w.ordinaryUp = false; w.plan.onHotspot(false); w.settle();
        check("my hotspot switched off by the user: asked again", w.at("hotspot-on"));

        w = new World("hotspot");
        w.saved = new String[] {"My Phone", "mypassword"}; w.tile = true;
        w.plan.start(false); w.facts(); w.bluetoothUp(); w.settle();
        check("my hotspot with the switch allowed: no tap", w.at("ok-hotspot") && w.seen("hotspot-opening", "hotspot-joining"));
        w.plan.stop("unplugged"); w.settle();
        check("unplugged: the hotspot may go off", w.did.contains("hotspot off"));

        w = new World("hotspot");
        w.saved = new String[] {"My Phone", "mypassword"}; w.ordinaryUp = true; w.internet = false; w.f.vpn = "ask";
        w.plan.start(false); w.facts(); w.bluetoothUp(); w.settle();
        check("my hotspot needs no VPN on the car", w.at("login"));
        w.fire(Plan.T_STEP);
        check("my hotspot without internet: said so", w.at("hotspot-no-internet"));

        w = new World("auto");
        w.ordinaryUp = true;
        w.plan.start(false); w.facts(); w.bluetoothUp(); w.settle();
        check("automatic with my hotspot on but unknown: in the way", w.at("phone-hotspot-busy"));
        w.saved = new String[] {"My Phone", "mypassword"}; w.plan.changed(); w.settle();
        check("... and once entered, used", w.at("ok-hotspot"));

        w = new World("car");
        w.plan.start(false); w.facts(); w.bluetoothUp(); w.settle();
        check("the car's hotspot: not allowed on the car yet", w.at("car-hotspot-grant"));
        w.f.canHotspot = true; w.facts(); w.settle();
        check("... allowed: goes on by itself", w.at("ok-car"));
        w = new World("car");
        w.f.canHotspot = true; w.savedCar = new String[] {"My Car", "carpassword"};
        w.plan.start(false); w.facts(); w.bluetoothUp(); w.settle();
        check("the car's ordinary hotspot, known to the phone", w.at("ok-car") && w.did.contains("join car My Car carpassword psk"));
        w = new World("car");
        w.f.canHotspot = true; w.apFails = true;
        w.plan.start(false); w.facts(); w.bluetoothUp(); w.settle();
        check("the car's hotspot busy: said so", w.at("car-hotspot-busy"));

        w = new World("auto");
        w.f.online = true;
        w.plan.start(false); w.facts(); w.bluetoothUp(); w.settle();
        check("the car is online already: left alone", w.at("car-online") && w.own == 0);
        w.plan.start(true); w.settle();
        check("\"Try it now\": done all the same", w.at("ok-own"));

        w = new World("auto");
        w.f.vpn = "ask";
        w.plan.start(false); w.facts(); w.bluetoothUp(); w.settle();
        check("the VPN not allowed on the car: the car's turn", w.at("car-vpn") && w.own == 0);
        w.f.vpn = "ok"; w.facts(); w.settle();
        check("... allowed: goes on by itself", w.at("ok-own"));

        w = new World("auto");
        w.nearby = false;
        w.plan.start(false); w.facts(); w.bluetoothUp(); w.settle();
        check("the phone's permission missing: the phone's turn", w.at("phone-grant"));

        w = new World("auto");
        w.plan.start(false);
        w.fire(Plan.T_CHAN);
        check("no answer over Bluetooth: the car app to be opened", "no-answer".equals(w.phoneShows));
        w.facts(); w.bluetoothUp(); w.settle();
        check("... it answers: goes on", w.at("ok-own"));
        w = new World("auto");
        w.plan.start(false); w.facts(); w.bluetoothUp(KEY, DeskTests.KEY_W); w.settle();
        check("another key on the car: pair again", "bad-key".equals(w.phoneShows));
        w = new World("auto");
        w.plan.start(false); w.facts(); w.bluetoothUp(KEY, null); w.settle();
        check("the car not paired: pair", "not-paired".equals(w.phoneShows));

        w = new World("auto");
        w.plan.start(false); w.facts();
        w.side.choose("car"); w.f.canHotspot = true;
        w.facts(); w.bluetoothUp(); w.settle();
        check("chosen on the car before Bluetooth: kept and told", "car".equals(w.choice) && w.at("ok-car"));
        w.side.choose("own"); w.settle();
        check("chosen on the car during a session: changes over", "own".equals(w.choice) && w.at("ok-own") && w.did.contains("car closes its hotspot"));
    }
}
