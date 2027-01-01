package dev.autotether.car;

/**
 * When the car uses the phone's internet, with no Android in it (LinkService is the Android side). While switched on,
 * with a pairing code, and while the head unit is a Wi-Fi hotspot: find the phone (its announce, or a probe of the
 * hotspot's subnet), check its proof, log in, then
 *   - "system": set Android's global HTTP proxy to the phone, and clear it the moment the link goes (hotspot gone,
 *     the phone no longer answers, a login fails, switched off, the mode changed, the app stopped). A value of its own
 *     left by a crash is cleared at the start. Never someone else's proxy (SystemProxy.ours);
 *   - "vpn": start the VPN (TCP through the phone's SOCKS5), and stop it at the same moments.
 * While connected the phone is asked every CHECK_MS whether the login still holds (a hello); a new proxy session on
 * the phone means a new login. While no phone answers, the probe is repeated QUICK times every SOON_MS, then doubling up to
 * RETRY_MAX_MS (the phone's announce finds it at once anyway). Soon at first: the first probe runs the moment the link
 * has an address, when Android may not have its route yet, and the phone gives the car only half a minute to log in.
 *
 * SHARED: this car is on the phone's ordinary hotspot, which gives it the phone's internet by itself (Ways.shared).
 * Nothing to do then: no probe, no VPN, no proxy, whatever the code or the mode. When the ticked ways need no code
 * (wired, joining the phone's hotspot, alone: Config.proxyNeeded false), a missing code, grant or VPN consent is not
 * a step to do either: the state is then just waiting for the phone's hotspot (NO_HOTSPOT).
 */
public final class LinkRules {
    public static final String OFF = "off", NO_CODE = "no-code", NEEDS_GRANT = "needs-grant", NEEDS_CONSENT = "needs-consent",
            NO_HOTSPOT = "no-hotspot", LOOKING = "looking", FOUND = "found", LOGGED_IN = "logged-in", CONNECTED = "connected", ERROR = "error",
            SHARED = "shared";
    public static final String SYSTEM = "system", VPN = "vpn";
    public static final String T_PROBE = "probe", T_CHECK = "check";
    public static final int QUICK = 8;
    public static final long SOON_MS = 2_000, RETRY_MAX_MS = 300_000, CHECK_MS = 20_000;

    public interface Host {
        long now();
        /** Looks for the phone on the hotspot's subnet; onProbeDone follows (and onFound for a phone). */
        void probe();
        /** Hello and login at the phone; onLogin follows. */
        void login(Contract.Phone phone);
        /** A hello to the logged-in phone; onCheck follows. */
        void check(Contract.Phone phone);
        /** Sets Android's proxy (nothing when it already holds this value). */
        void setProxy(String value);
        /** Clears Android's proxy if this app set it. */
        void clearProxy(String why);
        /** Starts (or points at this phone) the VPN; onVpnFailed may follow. */
        void startVpn(Contract.Phone phone);
        void stopVpn(String why);
        void later(String timer, long ms);
        void cancel(String timer);
        void log(String line);
    }

    public static final class Config {
        public boolean on;
        public String kind = SYSTEM;
        public boolean codeSet;
        /** System proxy: WRITE_SECURE_SETTINGS is granted. */
        public boolean mayWriteSettings = true;
        /** VPN: the user has allowed it (Android's VPN dialog). */
        public boolean vpnAllowed = true;
        /** The ticked ways need the code and the VPN or proxy (Ways.needsCode). */
        public boolean proxyNeeded = true;

        boolean same(Config o) {
            return on == o.on && kind.equals(o.kind) && codeSet == o.codeSet && mayWriteSettings == o.mayWriteSettings && vpnAllowed == o.vpnAllowed
                    && proxyNeeded == o.proxyNeeded;
        }
        @Override public String toString() {
            return (on ? "on, " + kind : "off") + (proxyNeeded ? "" : ", only the phone's hotspot") + (codeSet ? "" : ", not paired")
                    + (SYSTEM.equals(kind) && !mayWriteSettings ? ", WRITE_SECURE_SETTINGS not granted" : "")
                    + (VPN.equals(kind) && !vpnAllowed ? ", VPN not allowed yet" : "");
        }
    }

    public static final class Status {
        public String state = OFF, kind = SYSTEM, phone = "", lastError = "";
        public boolean on, codeSet, hotspot, phoneFound, loggedIn, connected, shared;
        public Boolean phoneInternet;
        public long lastErrorAt;
    }

    private final Host host;
    private Config config;
    private boolean hotspot, shared, probing, proxySet, vpnUp;
    private String state = OFF;
    private Contract.Phone phone;
    private Boolean internet;
    private String lastError = "";
    private long lastErrorAt, retryMs = SOON_MS;
    private int quick = QUICK;

    public LinkRules(Host host, Config config) {
        this.host = host;
        this.config = config;
    }

    public void start() {
        host.clearProxy("the app started");
        host.log("started: " + config);
        evaluate();
    }

    public void stop(String why) {
        host.cancel(T_PROBE);
        host.cancel(T_CHECK);
        unset(why);
    }

    public void setConfig(Config c) {
        Config was = config;
        config = c;
        if (was.same(c)) return;
        host.log("settings: " + c);
        reset("the settings changed");
        evaluate();
    }

    public void onHotspot(boolean up) {
        if (up == hotspot) return;
        hotspot = up;
        retryMs = SOON_MS;
        quick = QUICK;
        if (config.on) host.log(up ? "the Wi-Fi link to the phone is up" : "the Wi-Fi link is gone");
        if (!up) reset("the Wi-Fi link is gone");
        evaluate();
    }

    /** This car is (or is no longer) on the phone's ordinary hotspot, which gives it internet by itself (Ways.shared). */
    public void onShared(boolean on) {
        if (on == shared) return;
        shared = on;
        if (config.on) host.log(on ? "on the phone's hotspot: Android gives this car the phone's internet; nothing for AutoTether to do"
                : "no longer on the phone's hotspot");
        evaluate();
    }

    public void onFound(Contract.Phone p, String how) {
        if (!active()) return;
        if (phone != null && phone.equals(p) && !LOOKING.equals(state)) return;
        phone = p;
        probing = false;
        host.cancel(T_PROBE);
        state = FOUND;
        host.log("the phone answered at " + p + " (" + how + ", its proof checked): logging in");
        host.login(p);
    }

    /** The keys of the paired phones changed: a phone in use that is no longer one of them is dropped. */
    public void onKeys(java.util.Collection<String> keys) {
        if (phone == null || phone.key == null || keys.contains(phone.key)) return;
        reset("its pairing is gone");
        evaluate();
    }

    /** The key of the phone in use (found, logged in or connected), or null. */
    public String phoneKey() { return phone == null ? null : phone.key; }

    public void onProbeDone(boolean found) {
        probing = false;
        if (!active() || found || !LOOKING.equals(state)) return;
        host.log("no phone found on the hotspot; looking again in " + (retryMs / 1000) + " s");
        host.later(T_PROBE, retryMs);
        if (quick > 0) quick--;
        else retryMs = Math.min(RETRY_MAX_MS, retryMs * 2);
    }

    public void onLogin(Contract.Phone p, boolean ok, String error, boolean phoneHasInternet) {
        if (!active() || phone == null || !phone.equals(p)) return;
        if (!ok) { error("the login at " + p + " failed: " + error); return; }
        internet = phoneHasInternet;
        boolean wasConnected = CONNECTED.equals(state) || vpnUp || proxySet;
        state = LOGGED_IN;
        host.log("logged in at the phone " + p + (phoneHasInternet ? "" : " (the phone says it has no internet right now)"));
        if (SYSTEM.equals(config.kind)) {
            host.setProxy(p.toString());
            if (!proxySet) host.log("Android's HTTP proxy set to " + p + ": apps that use the system proxy go through the phone");
            proxySet = true;
        } else {
            if (!vpnUp) host.log("starting the VPN through " + p);
            host.startVpn(p);
            vpnUp = true;
        }
        state = CONNECTED;
        if (wasConnected) host.log("connected again");
        host.later(T_CHECK, CHECK_MS);
    }

    public void onCheck(Contract.Phone p, boolean reachable, boolean loggedIn, boolean phoneHasInternet, String error) {
        if (!active() || phone == null || !phone.equals(p)) return;
        if (!reachable) {
            reset("the phone no longer answers (" + error + ")");
            lastError = "the phone no longer answers";
            lastErrorAt = host.now();
            evaluate();
            return;
        }
        internet = phoneHasInternet;
        if (!loggedIn) {
            host.log("the phone's login ended (a new proxy session on the phone): logging in again");
            state = FOUND;
            host.login(p);
            return;
        }
        retryMs = SOON_MS;          // it holds (not at the login already: a VPN that fails each time is not tried every 2 s)
        if (proxySet) host.setProxy(p.toString());      // put back if something else changed it
        host.later(T_CHECK, CHECK_MS);
    }

    /** The VPN could not be started or broke down. */
    public void onVpnFailed(String why) {
        if (!vpnUp) return;
        vpnUp = false;
        error("the VPN failed: " + why);
    }

    public void onTimer(String t) {
        if (T_PROBE.equals(t)) {
            if (active() && LOOKING.equals(state)) startProbe();
        } else if (T_CHECK.equals(t)) {
            if (active() && phone != null && (CONNECTED.equals(state) || LOGGED_IN.equals(state))) host.check(phone);
        }
    }

    /** Look again now (asked on the screen). */
    public void retry() {
        retryMs = SOON_MS;
        if (active() && LOOKING.equals(state) && !probing) { host.cancel(T_PROBE); startProbe(); }
        else if (ERROR.equals(state)) evaluate();
    }

    public Status status() {
        Status s = new Status();
        s.on = config.on;
        s.kind = config.kind;
        s.codeSet = config.codeSet;
        s.state = state;
        s.hotspot = hotspot;
        s.shared = SHARED.equals(state);
        s.phoneFound = phone != null;
        s.phone = phone == null ? "" : phone.toString();
        s.loggedIn = LOGGED_IN.equals(state) || CONNECTED.equals(state);
        s.connected = CONNECTED.equals(state);
        s.phoneInternet = internet;
        s.lastError = lastError;
        s.lastErrorAt = lastErrorAt;
        return s;
    }

    // ------------------------------------------------------------------ inside

    private boolean ready() {
        return config.on && config.codeSet && (SYSTEM.equals(config.kind) ? config.mayWriteSettings : config.vpnAllowed);
    }

    private boolean active() { return ready() && hotspot; }

    private void evaluate() {
        if (!config.on) { state = OFF; return; }
        if (shared && !hotspot) { state = SHARED; return; }
        String missing = !config.codeSet ? NO_CODE : SYSTEM.equals(config.kind) && !config.mayWriteSettings ? NEEDS_GRANT
                : VPN.equals(config.kind) && !config.vpnAllowed ? NEEDS_CONSENT : null;
        if (missing != null) { state = config.proxyNeeded ? missing : NO_HOTSPOT; return; }
        if (!hotspot) { state = NO_HOTSPOT; return; }
        if (OFF.equals(state) || NO_CODE.equals(state) || NEEDS_GRANT.equals(state) || NEEDS_CONSENT.equals(state) || NO_HOTSPOT.equals(state)
                || SHARED.equals(state) || ERROR.equals(state) || LOOKING.equals(state)) {
            state = LOOKING;
            if (!probing) startProbe();
        }
    }

    private void startProbe() {
        probing = true;
        state = LOOKING;
        host.log("looking for the phone on the hotspot");
        host.probe();
    }

    private void error(String why) {
        lastError = why;
        lastErrorAt = host.now();
        host.log(why);
        reset(why);
        host.later(T_PROBE, retryMs);
        retryMs = Math.min(RETRY_MAX_MS, retryMs * 2);
        state = LOOKING;
    }

    private void reset(String why) {
        host.cancel(T_CHECK);
        host.cancel(T_PROBE);
        phone = null;
        probing = false;
        internet = null;
        unset(why);
        state = config.on ? (hotspot ? LOOKING : NO_HOTSPOT) : OFF;
    }

    private void unset(String why) {
        if (proxySet) {
            proxySet = false;
            host.clearProxy(why);
            host.log("Android's HTTP proxy cleared (" + why + ")");
        }
        if (vpnUp) {
            vpnUp = false;
            host.stopVpn(why);
            host.log("the VPN stopped (" + why + ")");
        }
    }
}
