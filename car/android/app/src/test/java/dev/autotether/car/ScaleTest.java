package dev.autotether.car;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class ScaleTest {
    @Test public void aLargeCarScreenAtTheLowestDensityIsDrawnTwiceAsLarge() {
        assertEquals(2f, Scale.factor(2560, 1600, 1f), 0f);        // the EX5: 2560 x 1600 at 160 dpi -> 1280 x 800 dp
        assertEquals(2f, Scale.factor(1600, 2560, 1f), 0f);        // the same in portrait
    }

    @Test public void fullHdAtTheLowestDensityOneAndAHalf() {
        assertEquals(1.5f, Scale.factor(1920, 1080, 1f), 0f);      // -> 1280 x 720 dp
    }

    @Test public void screensWhoseDensityAlreadyFitsStayAsTheyAre() {
        assertEquals(1f, Scale.factor(1920, 1080, 1.5f), 0f);      // 1280 x 720 dp: the reference
        assertEquals(1f, Scale.factor(2560, 1600, 2f), 0f);        // a tablet
        assertEquals(1f, Scale.factor(1080, 2400, 2.625f), 0f);    // a phone
        assertEquals(1f, Scale.factor(1920, 720, 1f), 0f);         // a wide, low head unit: its height decides
        assertEquals(1f, Scale.factor(1280, 800, 1f), 0f);
    }

    @Test public void quarterStepsAndAnUpperBound() {
        assertEquals(1.25f, Scale.factor(1600, 960, 1f), 0f);       // 1.25 exactly
        assertEquals(3f, Scale.factor(7680, 4320, 1f), 0f);         // 6 would be silly: at most 3
        assertEquals(1f, Scale.factor(0, 0, 1f), 0f);
        assertEquals(1f, Scale.factor(2560, 1600, 0f), 0f);
    }
}
