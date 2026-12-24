package dev.autotether.car;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import dev.autotether.car.HotspotRule.Why;

public class HotspotRuleTest {
    static final long T = 10_000_000L;

    @Test public void onlyWhenSwitchedOnAndTheHotspotIsOff() {
        assertTrue(HotspotRule.shouldTry(true, false, Why.START, T, new long[0]));
        assertFalse("setting off", HotspotRule.shouldTry(false, false, Why.START, T, new long[0]));
        assertFalse("already on", HotspotRule.shouldTry(true, true, Why.START, T, new long[0]));
        assertFalse("already on, by hand", HotspotRule.shouldTry(true, true, Why.SCREEN, T, new long[0]));
        assertFalse("setting off, by hand", HotspotRule.shouldTry(false, false, Why.SCREEN, T, new long[0]));
    }

    @Test public void neverInALoop() {
        assertFalse("20 s apart at least", HotspotRule.shouldTry(true, false, Why.WAKE, T, new long[] {T - 5_000}));
        assertTrue(HotspotRule.shouldTry(true, false, Why.WAKE, T, new long[] {T - 25_000}));
        long[] three = {T - 50 * 60_000L, T - 30 * 60_000L, T - 60_000};
        assertFalse("3 an hour at most", HotspotRule.shouldTry(true, false, Why.WAKE, T, three));
        assertTrue("older tries no longer count", HotspotRule.shouldTry(true, false, Why.WAKE, T + 11 * 60_000L, three));
    }

    @Test public void byHandAlwaysButNoDoubleTap() {
        long[] three = {T - 50 * 60_000L, T - 30 * 60_000L, T - 60_000};
        assertTrue("the limit is for automatic tries only", HotspotRule.shouldTry(true, false, Why.SCREEN, T, three));
        assertFalse("a double tap", HotspotRule.shouldTry(true, false, Why.SCREEN, T, new long[] {T - 1_000}));
    }
}
