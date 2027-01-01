package dev.autotether.car;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;

/** When the car uses the phone: the system proxy is set only while logged in and never left behind; the VPN likewise. */
public class LinkRulesTest {
    static final class Car implements LinkRules.Host {
        long now = 1_800_000_000_000L;
        String proxy = "";
        Contract.Phone vpn;
        int probes, logins, checks, clears, sets, vpnStarts, vpnStops;
        final List<String> log = new ArrayList<>();
        final TreeMap<String, Long> timers = new TreeMap<>();
        LinkRules rules;
        @Override public long now() { return now; }
        @Override public void probe() { probes++; }
        @Override public void login(Contract.Phone p) { logins++; }
        @Override public void check(Contract.Phone p) { checks++; }
        @Override public void setProxy(String v) { sets++; proxy = v; }
        @Override public void clearProxy(String why) { clears++; proxy = ""; }
        @Override public void startVpn(Contract.Phone p) { vpnStarts++; vpn = p; }
        @Override public void stopVpn(String why) { vpnStops++; vpn = null; }
        @Override public void later(String t, long ms) { timers.put(t, now + ms); }
        @Override public void cancel(String t) { timers.remove(t); }
        @Override public void log(String line) { log.add(line); }
        void pass(long ms) {
            long end = now + ms;
            for (;;) {
                String next = null;
                for (String t : timers.keySet()) if (timers.get(t) <= end && (next == null || timers.get(t) < timers.get(next))) next = t;
                if (next == null) break;
                now = timers.remove(next);
                rules.onTimer(next);
            }
            now = end;
        }
    }

    static LinkRules.Config on(String kind) {
        LinkRules.Config c = new LinkRules.Config();
        c.on = true;
        c.codeSet = true;
        c.kind = kind;
        return c;
    }

    static final Contract.Phone PHONE = new Contract.Phone("192.168.43.7", 29080);

    Car started(LinkRules.Config c) {
        Car car = new Car();
        car.rules = new LinkRules(car, c);
        car.rules.start();
        return car;
    }

    Car connected(String kind) {
        Car car = started(on(kind));
        car.rules.onHotspot(true);
        car.rules.onFound(PHONE, "the probe");
        car.rules.onLogin(PHONE, true, "", true);
        return car;
    }

    // ------------------------------------------------------------------ system proxy: the clearing rules (kept from the first car-side client)

    @Test public void start_clearsAnyLeftover() {
        Car car = started(new LinkRules.Config());
        assertEquals(1, car.clears);
        assertEquals(LinkRules.OFF, car.rules.status().state);
    }

    @Test public void hotspot_probe_found_login_proxySet_thenHotspotGone_cleared() {
        Car car = started(on(LinkRules.SYSTEM));
        assertEquals(LinkRules.NO_HOTSPOT, car.rules.status().state);
        car.rules.onHotspot(true);
        assertEquals(1, car.probes);
        car.rules.onFound(PHONE, "the probe");
        assertEquals(1, car.logins);
        assertEquals("nothing set before the login", "", car.proxy);
        car.rules.onLogin(PHONE, true, "", true);
        assertEquals("192.168.43.7:29080", car.proxy);
        LinkRules.Status s = car.rules.status();
        assertTrue(s.connected);
        assertTrue(s.loggedIn);
        assertTrue(s.phoneFound);
        assertEquals(0, car.vpnStarts);
        car.rules.onHotspot(false);
        assertEquals("", car.proxy);
        assertFalse(car.rules.status().connected);
        assertEquals(LinkRules.NO_HOTSPOT, car.rules.status().state);
    }

    @Test public void loginRefused_noProxy_lookAgainLater() {
        Car car = started(on(LinkRules.SYSTEM));
        car.rules.onHotspot(true);
        car.rules.onFound(PHONE, "its announce");
        car.rules.onLogin(PHONE, false, "refused (403)", false);
        assertEquals("", car.proxy);
        assertTrue(car.rules.status().lastError.contains("403"));
        car.pass(LinkRules.SOON_MS);
        assertEquals(2, car.probes);
    }

    @Test public void vpnFailsEachTime_notTriedEveryTwoSeconds() {
        Car car = started(on(LinkRules.VPN));
        car.rules.onHotspot(true);
        long from = car.now;
        for (int i = 0; i < 6; i++) {
            car.rules.onFound(PHONE, "the probe");
            car.rules.onLogin(PHONE, true, "", true);
            car.rules.onVpnFailed("test");
            int p = car.probes;
            while (car.probes == p) car.pass(1000);
        }
        assertTrue("" + (car.now - from), car.now - from >= 120_000);
    }

    @Test public void phoneStopsAnswering_proxyCleared_lookingAgain() {
        Car car = connected(LinkRules.SYSTEM);
        car.pass(LinkRules.CHECK_MS);
        assertEquals(1, car.checks);
        car.rules.onCheck(PHONE, false, false, false, "no answer");
        assertEquals("", car.proxy);
        assertEquals("the phone no longer answers", car.rules.status().lastError);
        assertEquals(LinkRules.LOOKING, car.rules.status().state);
        assertEquals(2, car.probes);
    }

    @Test public void loginEnds_onThePhone_loggedInAgain_proxyKept() {
        Car car = connected(LinkRules.SYSTEM);
        car.pass(LinkRules.CHECK_MS);
        car.rules.onCheck(PHONE, true, false, true, "");
        assertEquals(2, car.logins);
        car.rules.onLogin(PHONE, true, "", true);
        assertEquals("192.168.43.7:29080", car.proxy);
        assertTrue(car.rules.status().connected);
    }

    @Test public void check_putsTheProxyBackIfChanged() {
        Car car = connected(LinkRules.SYSTEM);
        car.proxy = "";
        car.pass(LinkRules.CHECK_MS);
        car.rules.onCheck(PHONE, true, true, true, "");
        assertEquals("192.168.43.7:29080", car.proxy);
    }

    @Test public void switchedOff_cleared() {
        Car car = connected(LinkRules.SYSTEM);
        car.rules.setConfig(new LinkRules.Config());
        assertEquals("", car.proxy);
        assertEquals(LinkRules.OFF, car.rules.status().state);
    }

    @Test public void stop_cleared() {
        Car car = connected(LinkRules.SYSTEM);
        car.rules.stop("the app stopped");
        assertEquals("", car.proxy);
    }

    @Test public void modeChangedToVpn_proxyCleared_vpnStartedAfterLogin() {
        Car car = connected(LinkRules.SYSTEM);
        car.rules.setConfig(on(LinkRules.VPN));
        assertEquals("", car.proxy);
        assertEquals(2, car.probes);
        car.rules.onFound(PHONE, "the probe");
        car.rules.onLogin(PHONE, true, "", true);
        assertEquals(PHONE, car.vpn);
        assertEquals("", car.proxy);
    }

    @Test public void systemWithoutGrant_nothingDone() {
        LinkRules.Config c = on(LinkRules.SYSTEM);
        c.mayWriteSettings = false;
        Car car = started(c);
        car.rules.onHotspot(true);
        assertEquals(LinkRules.NEEDS_GRANT, car.rules.status().state);
        assertEquals(0, car.probes);
        c = on(LinkRules.SYSTEM);
        car.rules.setConfig(c);                    // granted meanwhile
        assertEquals(1, car.probes);
    }

    @Test public void noCode_nothingDone() {
        LinkRules.Config c = on(LinkRules.SYSTEM);
        c.codeSet = false;
        Car car = started(c);
        car.rules.onHotspot(true);
        assertEquals(LinkRules.NO_CODE, car.rules.status().state);
        assertEquals(0, car.probes);
    }

    @Test public void probeBacksOff_upToFiveMinutes_andAnAnnounceStillFindsThePhone() {
        Car car = started(on(LinkRules.VPN));
        car.rules.onHotspot(true);
        long[] waits = { 2_000, 2_000, 2_000, 2_000, 2_000, 2_000, 2_000, 2_000, 2_000, 4_000, 8_000, 16_000, 32_000, 64_000, 128_000, 256_000, 300_000, 300_000 };
        for (int i = 0; i < waits.length; i++) {
            car.rules.onProbeDone(false);
            assertEquals("wait " + i, car.now + waits[i], (long) car.timers.get(LinkRules.T_PROBE));
            car.pass(waits[i]);
            assertEquals(i + 2, car.probes);
        }
        car.rules.onFound(PHONE, "its announce");
        assertEquals(1, car.logins);
        assertNull(car.timers.get(LinkRules.T_PROBE));
    }

    @Test public void hotspotAgain_probesAtOnce() {
        Car car = started(on(LinkRules.VPN));
        car.rules.onHotspot(true);
        car.rules.onProbeDone(false);
        car.rules.onHotspot(false);
        assertNull(car.timers.get(LinkRules.T_PROBE));
        car.rules.onHotspot(true);
        assertEquals(2, car.probes);
    }

    // ------------------------------------------------------------------ VPN

    @Test public void vpn_startedAfterLogin_stoppedWhenTheHotspotGoes() {
        Car car = connected(LinkRules.VPN);
        assertEquals(1, car.vpnStarts);
        assertEquals(PHONE, car.vpn);
        assertEquals("", car.proxy);
        assertTrue(car.rules.status().connected);
        car.rules.onHotspot(false);
        assertNull(car.vpn);
        assertEquals(1, car.vpnStops);
    }

    @Test public void vpn_stoppedWhenThePhoneStopsAnswering() {
        Car car = connected(LinkRules.VPN);
        car.pass(LinkRules.CHECK_MS);
        car.rules.onCheck(PHONE, false, false, false, "no answer");
        assertNull(car.vpn);
    }

    @Test public void vpn_keptOverANewLogin() {
        Car car = connected(LinkRules.VPN);
        car.pass(LinkRules.CHECK_MS);
        car.rules.onCheck(PHONE, true, false, true, "");
        car.rules.onLogin(PHONE, true, "", true);
        assertEquals(PHONE, car.vpn);
        assertEquals(0, car.vpnStops);
    }

    @Test public void vpn_failed_lookingAgainLater() {
        Car car = connected(LinkRules.VPN);
        car.rules.onVpnFailed("switched off by Android");
        assertTrue(car.rules.status().lastError.contains("switched off"));
        assertFalse(car.rules.status().connected);
        car.pass(LinkRules.SOON_MS);
        assertEquals(2, car.probes);
    }

    @Test public void vpn_notAllowed_nothingDone() {
        LinkRules.Config c = on(LinkRules.VPN);
        c.vpnAllowed = false;
        Car car = started(c);
        car.rules.onHotspot(true);
        assertEquals(LinkRules.NEEDS_CONSENT, car.rules.status().state);
        assertEquals(0, car.probes);
        assertEquals(0, car.vpnStarts);
    }

    @Test public void vpn_switchedOff_stopped() {
        Car car = connected(LinkRules.VPN);
        car.rules.setConfig(new LinkRules.Config());
        assertNull(car.vpn);
        car.rules.stop("x");
        assertEquals(1, car.vpnStops);
    }

    @Test public void twoPhones_sameAddress_areTwo_andAForgottenOneIsDropped() {
        Car car = started(on(LinkRules.VPN));
        car.rules.onHotspot(true);
        Contract.Phone mine = new Contract.Phone("192.168.43.7", 29080, "a"), other = new Contract.Phone("192.168.43.7", 29080, "b");
        car.rules.onFound(mine, "the probe");
        car.rules.onLogin(mine, true, "", true);
        car.rules.onFound(other, "its announce");
        assertEquals(2, car.logins);
        car.rules.onLogin(other, true, "", true);
        assertEquals("b", car.vpn.key);
        car.rules.onKeys(java.util.Arrays.asList("b", "c"));
        assertEquals("a phone not in use forgotten: nothing ends", LinkRules.CONNECTED, car.rules.status().state);
        int probes = car.probes;
        car.rules.onKeys(java.util.Collections.singletonList("a"));
        assertNull(car.vpn);
        assertEquals(LinkRules.LOOKING, car.rules.status().state);
        assertEquals("the other one is looked for", probes + 1, car.probes);
    }

    @Test public void announceFromAnotherPhone_whileConnected_switches() {
        Car car = connected(LinkRules.VPN);
        Contract.Phone other = new Contract.Phone("192.168.43.9", 29080);
        car.rules.onFound(other, "its announce");
        assertEquals(2, car.logins);
        car.rules.onLogin(other, true, "", true);
        assertEquals(other, car.vpn);
    }

    // ------------------------------------------------------------------ the phone's ordinary hotspot (wired): nothing to do

    @Test public void onThePhonesHotspot_sharedAndNothingStarted() {
        Car car = started(on(LinkRules.VPN));
        car.rules.onShared(true);
        assertEquals(LinkRules.SHARED, car.rules.status().state);
        assertTrue(car.rules.status().shared);
        assertEquals("no probe", 0, car.probes);
        assertEquals("no VPN", 0, car.vpnStarts);
        assertEquals("no proxy", 0, car.sets);
        car.rules.onShared(false);
        assertEquals(LinkRules.NO_HOTSPOT, car.rules.status().state);
        assertFalse(car.rules.status().shared);
    }

    @Test public void onThePhonesHotspot_evenWithoutCodeOrVpnConsent() {
        LinkRules.Config c = on(LinkRules.VPN);
        c.codeSet = false;
        c.vpnAllowed = false;
        Car car = started(c);
        assertEquals(LinkRules.NO_CODE, car.rules.status().state);
        car.rules.onShared(true);
        assertEquals("Android gives the car internet: no step is missing for that", LinkRules.SHARED, car.rules.status().state);
    }

    @Test public void aLinkWinsOverShared() {
        Car car = started(on(LinkRules.VPN));
        car.rules.onShared(true);
        car.rules.onHotspot(true);       // e.g. this car's own hotspot came up for wireless Android Auto
        assertEquals(LinkRules.LOOKING, car.rules.status().state);
        assertEquals(1, car.probes);
        car.rules.onFound(PHONE, "the probe");
        car.rules.onLogin(PHONE, true, "", true);
        assertEquals(LinkRules.CONNECTED, car.rules.status().state);
        car.rules.onHotspot(false);
        assertEquals("the link gone: VPN down, and back to shared", LinkRules.SHARED, car.rules.status().state);
        assertNull(car.vpn);
    }

    @Test public void thePhonesHotspotAlone_noCodeIsNoStepToDo() {
        LinkRules.Config c = on(LinkRules.SYSTEM);
        c.codeSet = false;
        c.mayWriteSettings = false;
        c.proxyNeeded = false;
        Car car = started(c);
        assertEquals("waiting for the phone's hotspot, not asking for a code", LinkRules.NO_HOTSPOT, car.rules.status().state);
        car.rules.onHotspot(true);       // a Wi-Fi without internet: without a code the phone cannot be asked
        assertEquals(LinkRules.NO_HOTSPOT, car.rules.status().state);
        assertEquals(0, car.probes);
        c = on(LinkRules.SYSTEM);
        c.mayWriteSettings = false;
        c.proxyNeeded = true;
        car.rules.setConfig(c);
        assertEquals("needed again (another way ticked): the missing grant is a step again", LinkRules.NEEDS_GRANT, car.rules.status().state);
    }
}
