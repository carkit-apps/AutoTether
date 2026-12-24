package dev.autotether.car;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** Setup step 3: wireless and wired ticked, one or both; each session follows how the link really is. */
public class WaysTest {
    @Test public void bothTickedEachSessionAsItIs() {
        // wireless Android Auto: this car's hotspot is up (the phone joined it)
        assertTrue(Ways.useOwnHotspot(true, true, true, Ways.PHONE));
        // the cable: no hotspot of its own; the phone's hotspot is the link
        assertFalse(Ways.useOwnHotspot(false, true, true, Ways.PHONE));
        assertTrue(Ways.usePhoneHotspot(true, Ways.PHONE));
        assertTrue(Ways.usePhoneHotspot(true, Ways.PRIVATE));
    }

    @Test public void wirelessOnly() {
        assertTrue(Ways.useOwnHotspot(true, true, false, Ways.PHONE));
        assertFalse("wired not ticked: the phone's hotspot is not used", Ways.usePhoneHotspot(false, Ways.PHONE));
        assertFalse("wired not ticked: no private hotspot kept", Ways.keepPrivateWifi(false, Ways.PRIVATE));
        assertFalse("wired not ticked: this car's hotspot is not turned on", Ways.turnOwnHotspotOn(false, Ways.CAR));
    }

    @Test public void wiredOnly() {
        assertFalse("wireless not ticked: this car's hotspot is not used for the phone's way", Ways.useOwnHotspot(true, false, true, Ways.PHONE));
        assertTrue("but it is when it is the wired way", Ways.useOwnHotspot(true, false, true, Ways.CAR));
        assertTrue(Ways.turnOwnHotspotOn(true, Ways.CAR));
        assertFalse(Ways.turnOwnHotspotOn(true, Ways.PHONE));
        assertFalse(Ways.usePhoneHotspot(true, Ways.CAR));
        assertFalse("nothing ticked: nothing used", Ways.useOwnHotspot(true, false, false, Ways.CAR));
    }

    @Test public void onlyThePrivateWayKeepsASavedWifi() {
        // joining the phone's ordinary hotspot leaves Android's own Wi-Fi joining alone: nothing saved by this app
        assertFalse(Ways.keepPrivateWifi(true, Ways.PHONE));
        assertFalse(Ways.keepPrivateWifi(true, Ways.CAR));
        assertTrue(Ways.keepPrivateWifi(true, Ways.PRIVATE));
        assertTrue("the private hotspot is shown under Advanced", Ways.advanced(Ways.PRIVATE));
        assertFalse(Ways.advanced(Ways.PHONE));
        assertFalse(Ways.advanced(Ways.CAR));
    }

    @Test public void onThePhonesOrdinaryHotspotNothingToDo() {
        assertTrue("wired, the phone's hotspot, a Wi-Fi with internet marked metered: shared", Ways.shared(true, Ways.PHONE, false, true));
        assertTrue("also with the private way chosen (the car joined the ordinary one)", Ways.shared(true, Ways.PRIVATE, false, true));
        assertFalse("not on such a Wi-Fi", Ways.shared(true, Ways.PHONE, false, false));
        assertFalse("a link is up (this car's own hotspot, or the private hotspot): that one counts", Ways.shared(true, Ways.PHONE, true, true));
        assertFalse("wired not ticked: not this app's business", Ways.shared(false, Ways.PHONE, false, true));
        assertFalse("this car's own hotspot is the wired way", Ways.shared(true, Ways.CAR, false, true));
    }

    @Test public void theCodeIsNeededForEveryWayButThePhonesHotspotAlone() {
        assertFalse(Ways.needsCode(false, true, Ways.PHONE));
        assertTrue(Ways.needsCode(true, true, Ways.PHONE));
        assertTrue(Ways.needsCode(false, true, Ways.PRIVATE));
        assertTrue(Ways.needsCode(false, true, Ways.CAR));
        assertTrue(Ways.needsCode(true, false, Ways.PHONE));
        assertTrue("nothing ticked: wireless assumed", Ways.needsCode(false, false, Ways.PHONE));
    }

    @Test public void doneWithOneOrBoth() {
        assertTrue(Ways.done(true, false));
        assertTrue(Ways.done(false, true));
        assertTrue(Ways.done(true, true));
        assertFalse(Ways.done(false, false));
    }

    @Test public void theWiredWayDefaultsToThePhonesHotspot() {
        assertEquals(Ways.PHONE, Ways.way(null));
        assertEquals(Ways.PHONE, Ways.way("x"));
        assertEquals(Ways.CAR, Ways.way("car"));
        assertEquals(Ways.PRIVATE, Ways.way("private"));
        assertEquals(Ways.PHONE, Ways.way("phone"));
    }

    @Test public void carriedOverFrom030() {
        assertEquals("nothing chosen in 0.3.0: the new default", Ways.PHONE, Ways.migrate(null, false, false));
        assertEquals("0.3.0's \"phone\" was the private hotspot: kept", Ways.PRIVATE, Ways.migrate("phone", false, false));
        assertEquals(Ways.CAR, Ways.migrate("car", false, false));
        assertEquals("a choice made in 0.3.0 wins over 0.2.0's switches", Ways.CAR, Ways.migrate("car", false, true));
    }

    @Test public void fromTheSwitchesOf020() {
        assertFalse(Ways.wiredDefault(false, false));
        assertTrue(Ways.wiredDefault(true, false));
        assertTrue(Ways.wiredDefault(false, true));
        assertEquals("its own hotspot alone: that way", Ways.CAR, Ways.migrate(null, true, false));
        assertEquals("the private hotspot's switch: that way", Ways.PRIVATE, Ways.migrate(null, false, true));
        assertEquals("both: the private hotspot (0.2.0 used the phone's Wi-Fi first)", Ways.PRIVATE, Ways.migrate(null, true, true));
    }
}
