package dev.autotether.car;

/**
 * How the phone connects (setup step 3), the rules only (plain Java, desk-tested). Two boxes, one or both ticked:
 * wireless Android Auto (the phone joins this car's own Wi-Fi hotspot, which Android Auto starts) and wired Android
 * Auto (USB), which needs a Wi-Fi link next to the cable, made one of three ways:
 *  - PHONE (the default, recommended): this car joins the phone's hotspot, whichever the phone uses. Usually the phone's
 *    ordinary hotspot (the phone app's recommended "Share the phone's hotspot"): this car joins it once in its own Wi-Fi
 *    settings, Android remembers it, and Android on the phone shares its internet. This app then has nothing to do: it
 *    recognises that Wi-Fi (Android's hotspot marks itself metered to its clients, see PhoneWifi.shared), says so,
 *    and stays out of the way: no VPN, no proxy, no saved Wi-Fi of its own. If this car is instead on a Wi-Fi without
 *    internet, its gateway is asked whether it is the phone (the private hotspot, joined by hand), as before.
 *  - PRIVATE (under "Advanced"): the phone's private hotspot for AutoTether, named from the pairing code; this app
 *    keeps it as a saved Wi-Fi and uses the phone through it (VPN or system proxy).
 *  - CAR: this car turns its own hotspot on for the phone to join.
 * Each session follows how the link really is: this car's hotspot up means the phone is on it; this car a client of
 * the phone's hotspot means the cable.
 */
public final class Ways {
    private Ways() { }

    public static final String PHONE = "phone", PRIVATE = "private", CAR = "car";

    /** The stored wired way (0.4.0 and later); anything else reads as the default, PHONE. */
    public static String way(String stored) {
        return PRIVATE.equals(stored) || CAR.equals(stored) ? stored : PHONE;
    }

    /**
     * The wired way from what older versions stored, when 0.4.0's own key is not there yet. 0.3.0 stored "phone" or
     * "car" only when the user tapped one, and its "phone" was the private hotspot, so a "phone" stored by 0.3.0 is
     * kept as PRIVATE; 0.2.0 had a switch for the private hotspot (phoneWifiOn) and one for this car's own hotspot
     * (hotspotOn). Nothing chosen: the default, PHONE.
     */
    public static String migrate(String stored030, boolean legacyOwnHotspot, boolean legacyPhoneWifi) {
        if (CAR.equals(stored030)) return CAR;
        if (PHONE.equals(stored030)) return PRIVATE;
        if (legacyPhoneWifi) return PRIVATE;
        if (legacyOwnHotspot) return CAR;
        return PHONE;
    }

    /** Wired ticked when nothing is stored: 0.2.0 had one switch per wired way. */
    public static boolean wiredDefault(boolean legacyPhoneWifi, boolean legacyOwnHotspot) {
        return legacyPhoneWifi || legacyOwnHotspot;
    }

    /** The way is shown under "Advanced" (only the private hotspot). */
    public static boolean advanced(String way) { return PRIVATE.equals(way); }

    /** Use this car's own hotspot as the link: it is up, and wireless is ticked or it is the wired way chosen. */
    public static boolean useOwnHotspot(boolean up, boolean wireless, boolean wired, String way) {
        return up && (wireless || (wired && CAR.equals(way)));
    }

    /** This car as a Wi-Fi client of the phone's hotspot (either kind) is how the cable session runs. */
    public static boolean usePhoneHotspot(boolean wired, String way) {
        return wired && (PHONE.equals(way) || PRIVATE.equals(way));
    }

    /** Keep the phone's private hotspot (its name and password from the code) as a saved Wi-Fi. */
    public static boolean keepPrivateWifi(boolean wired, String way) {
        return wired && PRIVATE.equals(way);
    }

    /** Turn this car's own hotspot on (HotspotRule decides when). */
    public static boolean turnOwnHotspotOn(boolean wired, String way) {
        return wired && CAR.equals(way);
    }

    /**
     * On the phone's hotspot, sharing: this car is a client of the phone's hotspot with working internet, which
     * Android gives it, and nothing else is the link. Nothing for this app to do then.
     */
    public static boolean shared(boolean wired, String way, boolean linked, boolean onPhoneHotspotWithInternet) {
        return usePhoneHotspot(wired, way) && !linked && onPhoneHotspotWithInternet;
    }

    /**
     * Do the ticked ways need the pairing code and the VPN or proxy (steps 1 and 2)? Every way but joining the phone's
     * hotspot alone does; with nothing ticked yet, wireless (the recommended one) is assumed.
     */
    public static boolean needsCode(boolean wireless, boolean wired, String way) {
        if (!wireless && !wired) return true;
        return wireless || !PHONE.equals(way);
    }

    /** Step 3 done: at least one ticked. */
    public static boolean done(boolean wireless, boolean wired) {
        return wireless || wired;
    }
}
