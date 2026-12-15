import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/** The screen-aligned sphere renderer's building blocks: fast inverse trig and the texture sampler. */
class SphereRasterTest {

    @Test
    void fastAtan2MatchesMathToFourHundredthsOfAMicroradian() {
        Random r = new Random(1);
        double worst = 0;
        for (int k = 0; k < 2_000_000; k++) {
            double y = r.nextGaussian(), x = r.nextGaussian();
            worst = Math.max(worst, Math.abs(SphereRaster.atan2(y, x) - Math.atan2(y, x)));
        }
        // Axes and diagonals, where the range reduction switches branches.
        double[][] edge = {{0, 1}, {1, 0}, {0, -1}, {-1, 0}, {1, 1}, {-1, 1}, {1, -1}, {-1, -1}, {1e-300, 1}, {1, 1e-300}};
        for (double[] e : edge) worst = Math.max(worst, Math.abs(SphereRaster.atan2(e[0], e[1]) - Math.atan2(e[0], e[1])));
        assertTrue(worst < 4e-8, "atan2 error " + worst);
    }

    @Test
    void fastAsinMatchesMath() {
        double worst = 0;
        for (int k = -100_000; k <= 100_000; k++) {
            double s = k / 100_000.0;
            worst = Math.max(worst, Math.abs(SphereRaster.asin(s) - Math.asin(s)));
        }
        assertTrue(worst < 4e-8, "asin error " + worst);
        assertEquals(Math.PI / 2, SphereRaster.asin(1.0000001), 0);
    }

    @Test
    void bilinearReturnsTexelAtItsCentreAndWrapsInLongitude() {
        int tw = 8, th = 4;
        int[] t = new int[tw * th];
        for (int i = 0; i < t.length; i++) t[i] = 0xFF000000 | (i * 7 << 16) | (i * 3 << 8) | i;
        for (int y = 0; y < th; y++)
            for (int x = 0; x < tw; x++) {
                double u = (x + 0.5) / tw, v = (y + 0.5) / th;
                assertEquals(t[y * tw + x] & 0xFFFFFF, SphereRaster.bilinear(t, tw, th, u, v), "texel " + x + "," + y);
            }
        // Halfway across the u = 0 seam: the average of the last and first columns.
        int left = t[tw - 1], right = t[0];
        int mid = SphereRaster.bilinear(t, tw, th, 0.0, 0.5 / th);
        assertEquals(((left & 0xFF) + (right & 0xFF)) / 2, mid & 0xFF, 1);
    }

    @Test
    void mipLevelsAverageAndLevelChoiceKeepsAboutOneTexelPerPixel() {
        int tw = 64, th = 32;
        int[] t = new int[tw * th];
        for (int i = 0; i < t.length; i++) t[i] = ((i + i / tw) % 2 == 0) ? 0xFFFFFFFF : 0xFF000000;   // checkerboard
        SphereRaster.Tex tex = new SphereRaster.Tex(t, tw, th);
        assertEquals(32, tex.w[1]);
        assertEquals(16, tex.h[1]);
        int grey = tex.lv[1][5] & 0xFF;
        // A 2×2 block of the checkerboard averages in linear light: half the light of white,
        // which is sRGB code 188 (not 128, which is about a fifth of the light).
        assertEquals(188, grey, 1);
        // A disc whose centre shows w/(2πR) texels per pixel: radius 64/(2π) px → 1 texel/px → level 0.
        assertEquals(0, tex.levelFor(64 / (2 * Math.PI)));
        assertEquals(1, tex.levelFor(64 / (2 * Math.PI) / 2));    // 2 texels/px at level 0 → level 1
        assertEquals(2, tex.levelFor(64 / (2 * Math.PI) / 4.5));
        assertTrue(tex.magnified(64 / (2 * Math.PI) * 1.5));
    }
}
