package dev.autotether.car;

/**
 * The car's part of a cable session (plain Java, tested together with the phone's Plan). The phone decides; this side
 * does what it is asked (join a Wi-Fi, open this car's hotspot, look for the phone at an address) and says how things
 * are here, each time something changes. Messages: see the phone app's Plan.
 */
public final class CarSide {
    public interface Host {
        /** Joins the phone's hotspot; the facts then say joining, joined or failed. */
        void join(Join j);
        /** Leaves it (and forgets the phone's one-off hotspot). */
        void leave();
        /** Opens this car's hotspot (known: the phone has the name and password of its ordinary one); hotspotOpen follows. */
        void openHotspot(boolean known);
        void closeHotspot();
        /** The phone is on this car's Wi-Fi, at this address. */
        void phoneAt(String ip, int port);
        /** What the screen says (a Words code, or null for nothing) and the choice, as the phone has it. */
        void show(String code, String choice);
        boolean send(Msg m);
        void log(String line);
    }

    /** A hotspot of the phone's to join: own = opened for this car only (new name each time). */
    public static final class Join {
        public final String id, ssid, pass, sec, gateway;
        public final int port;
        public final boolean own;
        Join(Msg m) {
            id = m.get("id", "");
            ssid = m.get("ssid", "");
            pass = m.get("pass", "");
            sec = m.get("sec", "psk");
            gateway = m.get("gw");
            port = m.num("port", Contract.PROXY_PORT);
            own = Words.OWN.equals(m.get("kind"));
        }
    }

    /** How things are here. */
    public static final class Facts {
        /** Wi-Fi switched on; this car online over a Wi-Fi that is not the phone's; this app may open a hotspot. */
        public boolean wifi, online, canHotspot;
        /** This car's own hotspot: "none", "car" (Android Auto's or the user's) or "ours", and its address. */
        public String hotspot = "none", hotspotIp;
        /** "none", "joining", "joined", "failed", "connected" (through the phone's proxy) or "shared" (the phone's ordinary hotspot). */
        public String link = "none";
        /** Which join it is about ("" for none), and why it failed: wifi-off, wifi-busy, refused, password, not-found, lost. */
        public String join = "", error;
        /** "ok", or "ask" when Android has to allow the VPN (or the system proxy) first. */
        public String vpn = "ok";

        Msg message() {
            return new Msg("st").put("wifi", wifi).put("ap", hotspot).put("apip", hotspotIp).put("online", online).put("link", link)
                    .put("jid", join).put("err", error).put("vpn", vpn).put("canap", canHotspot);
        }
    }

    private final Host host;
    private Msg sent, now;
    private boolean up;
    private String pendingChoice;

    public CarSide(Host host) { this.host = host; }

    public boolean up() { return up; }

    public void channelUp() {
        up = true;
        sent = null;
        if (pendingChoice != null && host.send(new Msg("choose").put("way", pendingChoice))) pendingChoice = null;
        push();
    }

    public void channelDown() { up = false; }

    public void facts(Facts f) {
        now = f.message();
        push();
    }

    private void push() {
        if (!up || now == null || now.equals(sent)) return;
        if (host.send(now)) sent = now;
    }

    public void message(Msg m) {
        switch (m.kind()) {
            case "say": {
                String c = m.get("code");
                host.show("idle".equals(c) ? null : c, pendingChoice != null ? pendingChoice : Words.choice(m.get("choice")));
                break;
            }
            case "join": {
                Join j = new Join(m);
                if (j.ssid.isEmpty() || j.ssid.length() > 32 || j.id.isEmpty()) { host.log("the phone's hotspot has no usable name"); return; }
                host.join(j);
                break;
            }
            case "leave": host.leave(); break;
            case "ap": if (m.is("open")) host.openHotspot(m.is("known")); else host.closeHotspot(); break;
            case "serve": {
                String ip = m.get("ip", "");
                if (ip.matches("\\d{1,3}(\\.\\d{1,3}){3}")) host.phoneAt(ip, m.num("port", Contract.PROXY_PORT));
                sent = null;                       // answered even when nothing changes: this car may be online through the phone already
                push();
                break;
            }
            default: break;
        }
    }

    /** This car's hotspot is open; ssid null: the ordinary one, whose name the phone has. */
    public void hotspotOpen(String ssid, String pass, String sec) {
        host.send(new Msg("apinfo").put("ok", true).put("ssid", ssid).put("pass", pass).put("sec", sec));
    }

    /** why: grant, busy, or a text. */
    public void hotspotFailed(String why) { host.send(new Msg("apinfo").put("ok", false).put("err", why)); }

    /** Chosen on this screen: the phone keeps the choice; told now, or when it next connects. */
    public void choose(String way) {
        pendingChoice = Words.choice(way);
        if (up && host.send(new Msg("choose").put("way", pendingChoice))) pendingChoice = null;
    }

    /** "Try again now" on this screen. */
    public void again() { host.send(new Msg("try")); }
}
