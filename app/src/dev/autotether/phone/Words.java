package dev.autotether.phone;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * What both screens say while Android Auto is on the cable: one table, so that the phone and the car always tell the
 * same story: what the phone does, what the car does, and, when something is in the way, whose turn it is and the one
 * thing to do. The phone decides the code (Plan) and sends it to the car. Plain Java. The same file is in both apps
 * (only the package differs; the desk tests compare them).
 */
public final class Words {
    private Words() { }

    public static final int WORKING = 0, GOOD = 1, PROBLEM = 2;
    public static final String PHONE = "phone", CAR = "car", EITHER = "either", NOBODY = "";

    /** What a button does (each app knows its own ones). */
    public static final String B_TRY = "try", B_PAIR = "pair", B_VPN = "vpn", B_WIFI = "wifi", B_GRANT = "grant", B_HOTSPOT = "hotspot",
            B_ENTER = "enter", B_SAVER = "saver", B_AP = "ap", B_DATA = "data";

    public static final class W {
        public final int kind;
        /** The big line; what the phone does; what the car does. For a problem: what is wrong and what to do is in todo. */
        public final String title, phone, car, todo;
        /** Whose turn it is, the button there, and what it does. */
        public final String who, button, action;
        W(int kind, String title, String phone, String car, String todo, String who, String button, String action) {
            this.kind = kind; this.title = title; this.phone = phone; this.car = car; this.todo = todo;
            this.who = who; this.button = button; this.action = action;
        }
        /** The button is on this screen. */
        public boolean here(boolean onPhone) { return action != null && (EITHER.equals(who) || (onPhone ? PHONE : CAR).equals(who)); }
        /** The lines under the title. */
        public String lines() { return kind == PROBLEM ? todo : "Phone: " + phone + "\nCar: " + car; }
    }

    private static final Map<String, W> ALL = new LinkedHashMap<>();

    private static void work(String code, String title, String phone, String car) { ALL.put(code, new W(WORKING, title, phone, car, "", NOBODY, null, null)); }
    private static void good(String code, String title, String phone, String car) { ALL.put(code, new W(GOOD, title, phone, car, "", NOBODY, null, null)); }
    private static void bad(String code, String who, String title, String todo, String button, String action) {
        ALL.put(code, new W(PROBLEM, title, "", "", todo, who, button, action));
    }

    static {
        // under way
        work("talking", "Connecting the two apps", "calling AutoTether on the car over Bluetooth…", "not heard yet.");
        work("looking", "Connecting", "looking for the quickest way…", "ready.");
        work("own-opening", "Connecting", "opening a hotspot for the car…", "ready.");
        work("own-joining", "Connecting", "its hotspot is open.", "joining it…");
        work("hotspot-opening", "Connecting", "switching its hotspot on…", "ready.");
        work("hotspot-joining", "Connecting", "its hotspot is on.", "joining it…");
        work("car-opening", "Connecting", "ready.", "opening its hotspot…");
        work("car-joining", "Connecting", "joining the car's hotspot. If Android asks, tap Connect.", "its hotspot is open.");
        work("login", "Almost there", "on the same Wi-Fi as the car.", "connecting to the phone…");
        // done
        good("ok-link", "The car is online through the phone", "sharing over the car's own Wi-Fi.", "online.");
        good("ok-own", "The car is online through the phone", "sharing over its hotspot for the car.", "online.");
        good("ok-hotspot", "The car is online through the phone", "sharing its hotspot.", "online.");
        good("ok-car", "The car is online through the phone", "sharing over the car's hotspot.", "online.");
        good("car-online", "The car already has internet", "ready, not needed now.", "online over another Wi-Fi.");
        // somebody's turn
        bad("no-answer", CAR, "The car app does not answer", "On the car: open AutoTether and switch it on. The phone keeps calling it over Bluetooth.", null, null);
        bad("bluetooth", PHONE, "The phone may not use Bluetooth", "On the phone: allow \"Nearby devices\" for AutoTether, so that it can talk to the car.", "Allow Nearby devices…", B_GRANT);
        bad("not-paired", PHONE, "The two apps are not paired yet", "On the phone: tap Pair, then type the 6 digits on the car.", "Pair…", B_PAIR);
        bad("bad-key", PHONE, "The two apps must be paired again", "One of them was reset or paired with another device. On the phone: tap Pair, then type the 6 digits on the car.", "Pair…", B_PAIR);
        bad("other-version", EITHER, "The two apps do not fit together", "Update AutoTether on the phone and on the car to the same release.", null, null);
        bad("car-vpn", CAR, "The car has to allow the VPN once", "On the car: tap Allow VPN in AutoTether, then OK. It is how the car's apps reach the phone.", "Allow VPN…", B_VPN);
        bad("car-wifi-off", CAR, "The car's Wi-Fi is off", "On the car: switch Wi-Fi on in the car's settings. AutoTether then goes on by itself.", "Wi-Fi settings…", B_WIFI);
        bad("car-wifi-busy", CAR, "The car's Wi-Fi is taken", "The car keeps its own Android Auto hotspot open, so it cannot join the phone. On the car: switch Wi-Fi on in the car's settings. AutoTether then goes on by itself.", "Wi-Fi settings…", B_WIFI);
        bad("car-refused", CAR, "The car did not accept the phone's hotspot", "Android on the car did not let AutoTether add it. On the car: open the Wi-Fi settings and join the phone's hotspot there.", "Wi-Fi settings…", B_WIFI);
        bad("car-not-found", EITHER, "The car could not join the phone's hotspot", "The hotspot is open, but the car did not get onto it. AutoTether tries again by itself.", "Try again now", B_TRY);
        bad("no-login", EITHER, "The car is on the hotspot but cannot reach the phone", "AutoTether tries again by itself.", "Try again now", B_TRY);
        bad("phone-grant", PHONE, "The phone may not open a hotspot yet", "On the phone: allow \"Nearby Wi-Fi devices\" for AutoTether.", "Allow Nearby Wi-Fi devices…", B_GRANT);
        bad("phone-hotspot-busy", PHONE, "The phone's own hotspot is in the way", "Android runs one hotspot at a time. On the phone: switch the hotspot off, or choose \"My phone's hotspot\" in AutoTether.", "Hotspot settings…", B_HOTSPOT);
        bad("phone-hotspot-failed", EITHER, "The phone could not open a hotspot", "Android refused it just now. AutoTether tries again by itself. If it keeps failing, switch the phone's Wi-Fi off.", "Try again now", B_TRY);
        bad("phone-hotspot-forbidden", PHONE, "This phone does not allow hotspots", "It is blocked by whoever manages the phone. Choose \"The car's hotspot\" in AutoTether.", null, null);
        bad("hotspot-enter", PHONE, "Your hotspot's name and password are missing", "On the phone: enter them once in AutoTether. It then sends them to the car by itself.", "Name and password…", B_ENTER);
        bad("hotspot-saver", PHONE, "Data Saver blocks your phone's hotspot", "On the phone: switch Data Saver off, or choose \"A hotspot just for the car\", which works with it.", "Data Saver…", B_SAVER);
        bad("hotspot-on", PHONE, "Switch your phone's hotspot on", "Android lets only you do this. On the phone: switch the hotspot on. The car then joins by itself.", "Hotspot settings…", B_HOTSPOT);
        bad("hotspot-password", PHONE, "The hotspot's password is not right", "The car could not join with the password saved in AutoTether. On the phone: enter it again.", "Name and password…", B_ENTER);
        bad("hotspot-no-internet", PHONE, "Your phone's hotspot gives no internet", "The car is on it, but nothing comes through. Check mobile data, or choose \"A hotspot just for the car\".", "Hotspot settings…", B_HOTSPOT);
        bad("car-hotspot-grant", CAR, "The car may not open a hotspot yet", "On the car: allow Location for AutoTether, \"Allow all the time\" (Android asks for it before any app may open a hotspot), and switch location on.", "Allow location…", B_AP);
        bad("car-hotspot-busy", CAR, "The car's Wi-Fi is taken", "The car keeps its own Android Auto hotspot open. On the car: switch Wi-Fi on in the car's settings, or choose a hotspot on the phone.", "Wi-Fi settings…", B_WIFI);
        bad("car-hotspot-failed", EITHER, "The car could not open a hotspot", "Android on the car refused it. Choose a hotspot on the phone, or try again.", "Try again now", B_TRY);
        bad("phone-not-joined", PHONE, "The phone did not join the car's hotspot", "Android asks on the phone each time: tap Connect. If another message from Android is in the way there, close it, then tap the button here.", "Try again now", B_TRY);
        bad("phone-offline", PHONE, "The phone has no internet itself", "The car is connected to the phone, but the phone is offline. On the phone: check mobile data.", "Mobile data…", B_DATA);
    }

    /** The words for a code; for one of a newer version, a plain "Connecting". */
    public static W of(String code) {
        W w = ALL.get(code);
        return w != null ? w : ALL.get("looking");
    }

    public static boolean known(String code) { return ALL.containsKey(code); }

    public static Iterable<String> codes() { return ALL.keySet(); }

    /** The four choices, as both screens name them. */
    public static final String AUTO = "auto", OWN = "own", HOTSPOT = "hotspot", CARS = "car";

    public static String choice(String stored) { return OWN.equals(stored) || HOTSPOT.equals(stored) || CARS.equals(stored) ? stored : AUTO; }

    public static String choiceTitle(String c) {
        return OWN.equals(c) ? "A hotspot just for the car" : HOTSPOT.equals(c) ? "My phone's hotspot" : CARS.equals(c) ? "The car's hotspot" : "Automatic";
    }

    public static String choiceText(String c) {
        return OWN.equals(c) ? "The phone opens a hotspot of its own for the car and closes it afterwards. Nothing to set or type."
                : HOTSPOT.equals(c) ? "The hotspot you already use, so other devices can share it too. Android lets only you switch it on."
                : CARS.equals(c) ? "The car opens the hotspot and the phone joins it, so the phone stays cooler. Android asks on the phone each time."
                : "The phone and the car agree on the best way each time, and try the next one if it fails.";
    }
}
