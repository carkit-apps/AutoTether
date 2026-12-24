package dev.autotether.car;

/**
 * How much larger than Android's own density the screen is drawn, with no Android in it (MainActivity applies it).
 *
 * The screen is laid out for a landscape car screen of about 1280 x 720 dp (a 1920 x 1080 screen at 240 dpi). Many
 * head units report the lowest density (160 dpi, "mdpi") whatever their size, so a large screen such as 2560 x 1600 at
 * 160 is 2560 dp wide: everything comes out half the size it should be, small on a screen read at arm's length. Such a
 * screen is drawn as if its density were higher, by the number of times the reference screen fits into it both ways
 * (2560 x 1600 at 160: 2, so 1280 x 800 dp). Phones, tablets and screens whose density already fits get 1: nothing
 * changes. In quarter steps (a whole density in dpi), at most MAX.
 */
public final class Scale {
    private Scale() { }

    static final float REF_LONG = 1280f, REF_SHORT = 720f, MIN = 1.15f, MAX = 3f;

    /** The factor for a screen of width x height pixels at density (1 = 160 dpi). */
    public static float factor(int widthPx, int heightPx, float density) {
        if (widthPx <= 0 || heightPx <= 0 || density <= 0) return 1f;
        float longDp = Math.max(widthPx, heightPx) / density, shortDp = Math.min(widthPx, heightPx) / density;
        float f = Math.min(longDp / REF_LONG, shortDp / REF_SHORT);
        if (f < MIN) return 1f;
        return Math.min(MAX, Math.round(f * 4f) / 4f);
    }
}
