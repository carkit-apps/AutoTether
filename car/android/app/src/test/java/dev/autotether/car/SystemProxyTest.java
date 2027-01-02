package dev.autotether.car;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** Which proxy values the app may clear: only its own. */
public class SystemProxyTest {
    @Test public void ours_onlyTheProxyThisAppSet() {
        assertTrue(SystemProxy.ours("192.168.43.7:29080", "192.168.43.7:29080"));
        assertTrue("a stale one from an earlier run", SystemProxy.ours("192.168.43.9:29080", ""));
        assertTrue("the one last set, whatever its port", SystemProxy.ours("192.168.43.9:3128", "192.168.43.9:3128"));
        assertFalse("someone else's proxy", SystemProxy.ours("proxy.example:8080", ""));
        assertFalse("someone else's, after ours was cleared", SystemProxy.ours("proxy.example:8080", "192.168.43.7:29080"));
        assertFalse(SystemProxy.ours(":0", ""));
        assertFalse(SystemProxy.ours("", ""));
        assertFalse(SystemProxy.ours(null, ""));
    }

    @Test public void empty() {
        assertTrue(SystemProxy.empty(null));
        assertTrue(SystemProxy.empty(":0"));
        assertTrue(SystemProxy.empty("null"));
        assertFalse(SystemProxy.empty("1.2.3.4:29080"));
    }
}
