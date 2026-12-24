package dev.autotether.car;

/**
 * When the car app turns the head unit's own Wi-Fi hotspot on (wired Android Auto: the phone joins that hotspot).
 * Plain Java, desk-tested.
 *
 * Only while the setting is on (off by default), only when the hotspot is off, and never in a loop: it tries when the
 * service starts (head unit started, app updated, switched on), when the screen comes on (the head unit wakes from
 * standby) and when asked on the screen; at most MAX_TRIES times an hour, at least MIN_GAP_MS apart. It never turns
 * the hotspot off, and does not fight a user who turned it off: that takes no new try until the next wake-up.
 */
public final class HotspotRule {
    private HotspotRule() { }

    public static final int MAX_TRIES = 3;
    public static final long WINDOW_MS = 60 * 60_000L, MIN_GAP_MS = 20_000;

    /** The moments a try is considered. */
    public enum Why { START, WAKE, SCREEN }

    /** tries: the times of earlier tries (newest last); only those inside the window count. */
    public static boolean shouldTry(boolean settingOn, boolean hotspotUp, Why why, long now, long[] tries) {
        if (!settingOn || hotspotUp) return false;
        int recent = 0;
        long last = Long.MIN_VALUE;
        for (long t : tries) {
            if (now - t < WINDOW_MS) recent++;
            if (t > last) last = t;
        }
        if (why == Why.SCREEN) return now - last >= 2_000;              // asked by hand: only no double tap
        return recent < MAX_TRIES && (last == Long.MIN_VALUE || now - last >= MIN_GAP_MS);
    }
}
