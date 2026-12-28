package dev.autotether.phone;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Android Auto on the cable: how the car gets a Wi-Fi link to the phone. The rules only (plain Java, desk-tested);
 * Cable is the Android side. The phone decides, the car app does its part and reports, over Chan (Bluetooth).
 *
 * A session runs while the phone is in USB accessory mode (or was started on the screen). The ways, first to last:
 *   LINK      a link that is there already: the car keeps its own Wi-Fi hotspot open and the phone is on it. Always
 *             looked at first, whatever the choice: it costs nothing.
 *   own       the phone opens a local-only hotspot for the car. Android gives it a new name and password each time;
 *             they are sent to the car, which joins.
 *   hotspot   the phone's ordinary hotspot, name and password entered once: sent to the car, switched on by the user
 *             (or by the hotspot switch, if allowed). Android shares the internet itself.
 *   car       the car opens a hotspot, sends name and password, the phone joins.
 * With "auto" a way that fails is followed by the next; with a way chosen, only that one is tried. When none is left,
 * the reason that can be put right is shown (Words), and everything is tried again after a while, or at once when
 * something relevant changes. A Bluetooth drop never ends a link that works.
 *
 * Phone to car:  say (code, choice), join (id, ssid, pass, sec, kind, gw, port), leave, ap (open, known), serve (ip, port)
 * Car to phone:  st (wifi, ap, apip, online, link, jid, err, vpn, canap), apinfo (ok, ssid, pass, sec, err),
 *                choose (way), try
 */
final class Plan {
    static final String LINK = "link", OWN = Words.OWN, HOTSPOT = Words.HOTSPOT, CARS = Words.CARS;
    static final String T_CHAN = "chan", T_STEP = "step", T_RETRY = "retry";
    static final long CHAN_MS = 25_000, OPEN_MS = 30_000, JOIN_MS = 60_000, LOGIN_MS = 30_000, JOIN_CAR_MS = 90_000;
    private static final long[] RETRY_MS = {30_000, 60_000, 120_000, 300_000};

    interface Host {
        void later(String timer, long ms);
        void cancel(String timer);
        void log(String line);
        /** To the car; dropped when the connection is not up (the state is sent again when it is). */
        void send(Msg m);
        /** The state for this phone's screen and notification (a Words code; null: none). */
        void show(String code);

        boolean mayBluetooth();
        /** The phone is on the car's own Wi-Fi (its gateway is this address): share there. {ip, port}, or null. */
        String[] serveOnCarWifi(String carIp);
        void endServe();

        boolean mayOpenOwn();
        /** onOwn follows. */
        void openOwn();
        void closeOwn();

        /** Name and password of the phone's ordinary hotspot, as entered once; null when not. */
        String[] savedHotspot();
        boolean hotspotUp();
        boolean dataSaver();
        /** Switches it on by the hotspot switch if that is allowed (true), else asks the user (false). onHotspot follows. */
        boolean hotspotOn();
        /** The session ends, or another way was chosen: off again, if AutoTether switched it on. */
        void hotspotOff();
        /** The phone's address on its ordinary hotspot, or null. */
        String hotspotAddress();

        /** Name and password of the car's ordinary hotspot, when entered on the phone; else null. */
        String[] savedCarHotspot();
        /** onJoinedCar follows. */
        void joinCar(String ssid, String pass, String sec);
        void leaveCar();

        /** The car's screen changed the choice. */
        void choice(String c);
    }

    private final Host host;
    private String choice;
    private boolean session, forced, chanUp, chanLate, online = true;
    private String chanWhy = "";
    private Msg car;

    private String way;                          // null: none under way
    private enum Phase { OPENING, JOINING, LOGIN, DONE }
    private Phase phase;
    /** Which join is meant (never the number of an earlier process: the car may still be on that one). */
    private int id = (int) (System.nanoTime() & 0xFFFFFF);
    private boolean joinSent, retrying, pausing;
    /** The car's first word on a new connection is still to come: what got lost with the old one is then sent again. */
    private boolean fresh;
    private Msg join, serve;
    private final Map<String, String> failed = new HashMap<>();
    private int retries;
    private String code;

    Plan(Host host, String choice) { this.host = host; this.choice = Words.choice(choice); }

    // ------------------------------------------------------------------ what happens

    /** Android Auto is on the cable (or, forced, "Try it now" on the screen: also while the car has internet already). */
    void start(boolean forced) {
        this.forced |= forced;
        if (session) { if (forced) again(); return; }
        session = true;
        chanLate = false;
        retries = 0;
        failed.clear();
        host.later(T_CHAN, CHAN_MS);
        evaluate();
    }

    void stop(String why) {
        if (!session) return;
        host.log("the cable session ends: " + why);
        drop();
        host.hotspotOff();
        session = forced = retrying = pausing = false;
        failed.clear();
        for (String t : new String[] {T_CHAN, T_STEP, T_RETRY}) host.cancel(t);
        code = null;
        host.show(null);
        host.send(new Msg("say").put("code", "idle").put("choice", choice));
    }

    boolean session() { return session; }
    boolean forced() { return forced; }
    String code() { return code; }
    String way() { return way; }
    boolean working() { return way != null && phase == Phase.DONE; }

    void channelUp() {
        chanUp = true;
        chanWhy = "";
        chanLate = false;
        car = null;
        fresh = true;
        host.cancel(T_CHAN);
        host.send(new Msg("say").put("code", code == null ? session ? "looking" : "idle" : code).put("choice", choice));
        evaluate();
    }

    /** The connection ended or could not be made; why: a Chan reason, or a text. It is tried again by the host. */
    void channelDown(String why) {
        boolean was = chanUp;
        chanUp = false;
        chanWhy = why;
        if (!session) return;
        if (was) { chanLate = false; host.later(T_CHAN, CHAN_MS); }
        evaluate();
    }

    void message(Msg m) {
        switch (m.kind()) {
            case "st": status(m); break;
            case "apinfo": carHotspot(m); break;
            case "choose":
                host.log("chosen on the car: " + Words.choiceTitle(Words.choice(m.get("way"))));
                host.choice(Words.choice(m.get("way")));
                setChoice(m.get("way"));
                break;
            case "try": again(); break;
            default: break;
        }
    }

    void setChoice(String c) {
        c = Words.choice(c);
        boolean same = c.equals(choice);
        choice = c;
        host.send(new Msg("say").put("code", code == null ? "idle" : code).put("choice", choice));
        if (!session) return;
        failed.clear();
        retries = 0;
        if (!same && !LINK.equals(way)) {
            if (HOTSPOT.equals(way)) host.hotspotOff();
            drop();
        }
        evaluate();
    }

    /** "Try again now", on either screen. */
    void again() {
        failed.clear();
        retries = 0;
        noRetry();
        if (session) evaluate();
    }

    /** Something changed on the phone that may help: a permission, the saved hotspot, Data Saver, its Wi-Fi. */
    void changed() {
        if (!session) return;
        boolean mine = false;
        for (String w : new String[] {OWN, HOTSPOT}) {
            String r = failed.get(w);
            if (r != null && (r.startsWith("phone-") || r.startsWith("hotspot-"))) { failed.remove(w); mine = true; }
        }
        if (mine) retries = 0;
        evaluate();
    }

    /** The phone's own internet came or went. */
    void online(boolean on) {
        if (on == online) return;
        online = on;
        if (session && working()) done();
    }

    void timer(String t) {
        if (!session) return;
        if (T_CHAN.equals(t)) { chanLate = true; evaluate(); }
        else if (T_RETRY.equals(t)) { retrying = pausing = false; failed.clear(); evaluate(); }
        else if (T_STEP.equals(t) && way != null && phase != Phase.DONE) {
            if (!chanUp && phase != Phase.OPENING) { host.later(T_STEP, LOGIN_MS); return; }   // Bluetooth is away: the car cannot say how it goes
            boolean opening = phase == Phase.OPENING, login = phase == Phase.LOGIN;
            switch (way) {
                case OWN: fail(opening ? "phone-hotspot-failed" : login ? "no-login" : "car-not-found"); break;
                case HOTSPOT: fail(opening ? "hotspot-on" : login ? "hotspot-no-internet" : "car-not-found"); break;
                case CARS: fail(opening ? "car-hotspot-failed" : login ? "no-login" : "phone-not-joined"); break;
                default: fail("no-login");
            }
        }
    }

    // ------------------------------------------------------------------ the phone's part

    void onOwn(String ssid, String pass, String sec, String ip, int port) {
        if (!OWN.equals(way) || phase != Phase.OPENING) return;
        join = new Msg("join").put("kind", OWN).put("ssid", ssid).put("pass", pass).put("sec", sec).put("gw", ip).put("port", port);
        askJoin();
    }

    /** It did not open (a Words code), or was closed by Android. */
    void onOwnGone(String reason) {
        if (!OWN.equals(way)) return;
        if (phase == Phase.OPENING) { fail(reason); return; }
        host.log("the phone's hotspot for the car was closed");
        drop();
        say("looking");
        retrying = pausing = true;                 // (a moment's rest, should Android close each one at once)
        host.later(T_RETRY, 3_000);
    }

    void onHotspot(boolean up) {
        if (!session) return;
        if (up) {
            if (HOTSPOT.equals(way) && phase == Phase.OPENING) { joinHotspot(); return; }
            failed.remove(HOTSPOT);
        } else {
            if (HOTSPOT.equals(way) && phase != Phase.OPENING) { host.log("the phone's hotspot went off"); drop(); }
            if ("phone-hotspot-busy".equals(failed.get(OWN))) failed.remove(OWN);
        }
        evaluate();
    }

    /** The car's Wi-Fi the phone was sharing on is gone. */
    void onServeGone() {
        if (!LINK.equals(way)) return;
        host.log("the phone is no longer on the car's Wi-Fi");
        drop();
        evaluate();
    }

    void onJoinedCar(String ip, int port) {
        if (!CARS.equals(way) || phase != Phase.JOINING) return;
        login(ip, port);
    }

    void onCarHotspotGone(String reason) {
        if (CARS.equals(way)) fail(reason);
    }

    // ------------------------------------------------------------------ the car's part

    private void status(Msg m) {
        Msg was = car;
        car = m;
        if (was != null) {
            boolean better = (m.is("wifi") && !was.is("wifi")) || ("car".equals(was.get("ap")) && !"car".equals(m.get("ap")))
                    || (m.is("canap") && !was.is("canap")) || (!m.is("online") && was.is("online"));
            if (better && failed.values().removeIf(r -> r.startsWith("car-"))) retries = 0;
        }
        if (!session) return;
        if (fresh) { fresh = false; if (catchUp(m)) return; }
        if (way != null && joinSent && Integer.toString(id).equals(m.get("jid"))) {
            String link = m.get("link", "");
            boolean linked = link.equals("connected") || link.equals("shared");
            if (link.equals("failed")) {
                if (phase == Phase.DONE) { host.log("the car lost the Wi-Fi link (" + m.get("err") + "): joining again"); askJoin(); return; }
                fail(joinError(m.get("err", ""))); return;
            }
            if (linked) { done(); return; }
            if (link.equals("joined") && phase != Phase.LOGIN) { phase = Phase.LOGIN; host.later(T_STEP, LOGIN_MS); say("login"); return; }
        } else if (way != null && !joinSent && (phase == Phase.LOGIN || phase == Phase.DONE)) {
            if ("connected".equals(m.get("link"))) { done(); return; }
            if (phase == Phase.DONE) { phase = Phase.LOGIN; host.later(T_STEP, LOGIN_MS); host.send(serve); say("login"); return; }
        }
        evaluate();
    }

    /** Bluetooth is back: does the car still do what was asked? True: asked again, its answer follows. */
    private boolean catchUp(Msg m) {
        String jid = m.get("jid", "");
        if (joinSent && way != null) {
            if (jid.equals(Integer.toString(id))) return false;
            host.log("the car has not heard of the hotspot (or was restarted): asked again");
            sendJoin();
            return true;
        }
        if (!jid.isEmpty()) host.send(new Msg("leave").put("id", jid));           // it is still on one that is over
        if (CARS.equals(way) && phase == Phase.OPENING) askOpen();
        else if (phase == Phase.LOGIN && !"connected".equals(m.get("link"))) host.send(serve);
        return false;
    }

    private String joinError(String err) {
        switch (err) {
            case "wifi-busy": return "car-wifi-busy";
            case "wifi-off": return "car-wifi-off";
            case "refused": return "car-refused";
            case "password": return HOTSPOT.equals(way) ? "hotspot-password" : "car-not-found";
            default: return "car-not-found";
        }
    }

    private void carHotspot(Msg m) {
        if (!CARS.equals(way) || phase != Phase.OPENING) return;
        if (!m.is("ok")) {
            String e = m.get("err", "");
            fail("busy".equals(e) ? "car-hotspot-busy" : "grant".equals(e) ? "car-hotspot-grant" : "car-hotspot-failed");
            return;
        }
        String[] s = m.get("ssid") != null ? new String[] {m.get("ssid"), m.get("pass", "")} : host.savedCarHotspot();
        if (s == null) { fail("car-hotspot-failed"); return; }
        phase = Phase.JOINING;
        host.later(T_STEP, JOIN_CAR_MS);
        say("car-joining");
        host.joinCar(s[0], s[1], m.get("sec", s[1].isEmpty() ? "open" : "psk"));
    }

    // ------------------------------------------------------------------ the rules

    private void evaluate() {
        if (!session || pausing || working()) return;
        if (!chanUp) {
            if (way != null) return;                               // under way: Bluetooth comes back, or the step runs out
            if (!host.mayBluetooth()) say("bluetooth");
            else if (Chan.NOT_PAIRED.equals(chanWhy) || Chan.BAD_KEY.equals(chanWhy) || Chan.OTHER_VERSION.equals(chanWhy)) say(chanWhy);
            else say(chanLate ? "no-answer" : "talking");
            return;
        }
        if (car == null) { if (way == null) say("talking"); return; }
        // the link that is there already, before and instead of everything else
        if (!LINK.equals(way) && !failed.containsKey(LINK) && "car".equals(car.get("ap")) && car.get("apip") != null && ok(car.get("vpn"))) {
            String[] at = host.serveOnCarWifi(car.get("apip"));
            if (at != null) {
                if (way != null) drop();
                way = LINK;
                host.log("the phone is on the car's own Wi-Fi: sharing there");
                login(at[0], Integer.parseInt(at[1]));
                return;
            }
        }
        if (way != null) return;
        if (car.is("online") && !forced) { say("car-online"); return; }
        if (!HOTSPOT.equals(choice) && !ok(car.get("vpn"))) { say("car-vpn"); return; }
        List<String> order = order();
        for (String w : order) if (!failed.containsKey(w)) { begin(w); return; }
        String reason = failed.get(order.get(0));
        for (String w : order) if (Words.EITHER.equals(Words.of(reason).who) && !Words.EITHER.equals(Words.of(failed.get(w)).who)) reason = failed.get(w);
        say(reason);
        if (retrying) return;
        retrying = true;
        host.later(T_RETRY, RETRY_MS[Math.min(retries++, RETRY_MS.length - 1)]);
    }

    private static boolean ok(String vpn) { return "ok".equals(vpn); }

    private List<String> order() {
        List<String> l = new ArrayList<>();
        if (!Words.AUTO.equals(choice)) { l.add(choice); return l; }
        boolean saved = host.savedHotspot() != null, up = host.hotspotUp();
        if (saved && up) l.add(HOTSPOT);                           // it is on already, and Android runs one at a time
        l.add(OWN);
        if (car.is("canap")) l.add(CARS);
        return l;
    }

    private void begin(String w) {
        way = w;
        phase = Phase.OPENING;
        joinSent = false;
        host.log("trying: " + Words.choiceTitle(w));
        switch (w) {
            case OWN:
                if (host.hotspotUp()) { fail("phone-hotspot-busy"); return; }
                if (!host.mayOpenOwn()) { fail("phone-grant"); return; }
                host.later(T_STEP, OPEN_MS);
                say("own-opening");
                host.openOwn();
                break;
            case HOTSPOT:
                if (host.savedHotspot() == null) { fail("hotspot-enter"); return; }
                if (host.hotspotUp()) { joinHotspot(); return; }
                if (host.dataSaver()) { fail("hotspot-saver"); return; }
                host.later(T_STEP, OPEN_MS);
                say("hotspot-opening");
                if (!host.hotspotOn() && HOTSPOT.equals(way) && phase == Phase.OPENING) fail("hotspot-on");
                break;
            default:
                if (!car.is("canap")) { fail("car".equals(car.get("ap")) ? "car-hotspot-busy" : "car-hotspot-grant"); return; }
                host.later(T_STEP, OPEN_MS);
                say("car-opening");
                askOpen();
        }
    }

    private void askOpen() { host.send(new Msg("ap").put("open", true).put("known", host.savedCarHotspot() != null)); }

    private void joinHotspot() {
        String[] s = host.savedHotspot();
        if (s == null) { fail("hotspot-enter"); return; }
        join = new Msg("join").put("kind", HOTSPOT).put("ssid", s[0]).put("pass", s[1]).put("sec", s[1].isEmpty() ? "open" : "psk").put("gw", host.hotspotAddress());
        askJoin();
    }

    private void askJoin() {
        id++;
        joinSent = true;
        sendJoin();
    }

    private void sendJoin() {
        phase = Phase.JOINING;
        host.later(T_STEP, JOIN_MS);
        host.send(join.put("id", id));
        say(HOTSPOT.equals(way) ? "hotspot-joining" : "own-joining");
    }

    private void login(String ip, int port) {
        phase = Phase.LOGIN;
        host.later(T_STEP, LOGIN_MS);
        serve = new Msg("serve").put("ip", ip).put("port", port);
        host.send(serve);
        say("login");
    }

    private void done() {
        phase = Phase.DONE;
        failed.clear();
        retries = 0;
        host.cancel(T_STEP);
        noRetry();
        say(online ? "ok-" + way : "phone-offline");
    }

    private void noRetry() { retrying = pausing = false; host.cancel(T_RETRY); }

    private void fail(String reason) {
        String w = way;
        host.log(Words.choiceTitle(w) + ": " + reason);
        drop();
        failed.put(w, reason);
        evaluate();
    }

    /** Undoes what the way under way has done, on both sides. */
    private void drop() {
        String w = way;
        way = null;
        phase = null;
        host.cancel(T_STEP);
        if (w == null) return;
        if (joinSent) host.send(new Msg("leave").put("id", id));
        joinSent = false;
        join = null;
        switch (w) {
            case OWN: host.closeOwn(); break;
            case HOTSPOT: break;                                    // stays as it is until the session ends
            case CARS: host.leaveCar(); host.send(new Msg("ap").put("open", false)); break;
            default: host.endServe();
        }
    }

    private void say(String c) {
        if (c.equals(code)) return;
        code = c;
        host.log("state: " + c);
        host.show(c);
        host.send(new Msg("say").put("code", c).put("choice", choice));
    }
}
