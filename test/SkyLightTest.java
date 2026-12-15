import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** The sky's photometry, point spread function and colours in {@link SkyLight}. */
class SkyLightTest {

    @Test
    void unitsFollowFromTheSunAndTheMagnitudeScale() {
        // A white diffuse surface in full sunlight at 1 AU: V = 1.07 mag/arcsec².
        assertEquals(1.07, SkyLight.WHITE_MAG, 0.01);
        // One 10th-magnitude star per square degree: 27.78 mag/arcsec², 2.08e-11 of that.
        assertEquals(27.78, SkyLight.S10_MAG, 0.005);
        assertEquals(2.08e-11, SkyLight.S10, 0.01e-11);
    }

    @Test
    void aStarsLightIsAllDrawn() {
        // Core and halo together put the star's whole light on the pixels (the halo stops only
        // where it can no longer change a display code, a tenth of a percent of a bright star).
        int w = 600, h = 600;
        for (double[] at : new double[][]{{300.5, 300.5}, {300.13, 299.71}}) {
            float[] buf = new float[w * h * 3];
            SkyLight.splat(buf, w, h, at[0], at[1], 1000, 500, 250);
            double r = 0, g = 0, b = 0;
            for (int i = 0; i < w * h; i++) { r += buf[3 * i]; g += buf[3 * i + 1]; b += buf[3 * i + 2]; }
            assertEquals(1000, r, 3);
            assertEquals(500, g, 1.5);
            assertEquals(250, b, 0.8);
        }
    }

    @Test
    void aDiscsHaloFallsOffAsAPointsFarAway() {
        int w = 801, h = 1;
        float[] disc = new float[w * h * 3], point = new float[w * h * 3];
        SkyLight.discHalo(disc, w, 0, 1, 0.5, 0.5, 10, 900, 1e6, 1e6, 1e6);
        SkyLight.discHalo(point, w, 0, 1, 0.5, 0.5, 0, 900, 1e6, 1e6, 1e6);
        assertTrue(disc[3 * 5] >= disc[3 * 10] && disc[3 * 10] > 0);      // it veils the disc too
        assertTrue(disc[3 * 11] > disc[3 * 40]);                           // falling off from the limb
        assertEquals(1, disc[3 * 800] / point[3 * 800], 0.001);           // a point, far off
    }

    @Test
    void aLargeDiscsHaloIsAHalfPlanesAtItsLimb() {
        // A disc of radius 300 px and surface brightness 1: at the limb it gets half the halo's
        // share of its surface brightness, deep inside all of it (the halo's light from every side).
        int w = 700;
        double r = 300, cx = 350.5, cy = 0.5;
        float[] buf = new float[w * 3];
        SkyLight.discHalo(buf, w, 0, 1, cx, cy, r, 1000, Math.PI * r * r, Math.PI * r * r, Math.PI * r * r);
        assertEquals(SkyLight.HALO / 2, buf[3 * 50], SkyLight.HALO * 0.02);          // x = 50: the limb (pixel centre 50.5)
        assertEquals(SkyLight.HALO, buf[3 * 350], SkyLight.HALO * 0.01);             // the centre
        assertTrue(buf[3 * 40] < SkyLight.HALO * 0.05);                              // 10 px out: mostly gone
    }

    @Test
    void blackbodyColours() {
        double[] c = new double[3];
        SkyLight.blackbody(6504, c);          // D65 is daylight, not a blackbody: white within a few %
        assertEquals(1, c[0], 0.06); assertEquals(1, c[1], 0.06); assertEquals(1, c[2], 0.06);
        SkyLight.blackbody(3500, c);                                       // an M star: orange
        assertTrue(c[0] > c[1] && c[1] > c[2]);
        SkyLight.blackbody(20000, c);                                      // a B star: blue-white
        assertTrue(c[2] > c[1] && c[1] > c[0]);
        assertEquals(1, 0.2126 * c[0] + 0.7152 * c[1] + 0.0722 * c[2], 1e-9);
        // Hotter is brighter, per unit area: about T⁴ overall, faster in the visible.
        assertTrue(SkyLight.blackbody(6000, c) > SkyLight.blackbody(5000, c) * 1.5);
    }

    @Test
    void diffuseLightMatchesMeasuredSurfaceBrightness() {
        SkyLight sky = SkyLight.get();
        assertNotNull(sky, "assets/sky is missing");
        double[] s = new double[3];
        // The Large Sagittarius Star Cloud (RA 18h 05m, Dec −29°): about 20.5 mag/arcsec².
        sky.sample(dir(271.25, -29.0)[0], dir(271.25, -29.0)[1], dir(271.25, -29.0)[2], Math.toRadians(1), s);
        double mag = SkyLight.S10_MAG - 2.5 * Math.log10(0.2126 * s[0] + 0.7152 * s[1] + 0.0722 * s[2]);
        assertEquals(20.6, mag, 0.5);
        // The north galactic pole (RA 12h 51m, Dec +27.1°): only faint stars, a few S10.
        double[] p = dir(192.86, 27.13);
        sky.sample(p[0], p[1], p[2], Math.toRadians(2), s);
        double y = 0.2126 * s[0] + 0.7152 * s[1] + 0.0722 * s[2];
        assertTrue(y > 0.5 && y < 15, "galactic pole: " + y + " S10");
    }

    private static double[] dir(double raDeg, double decDeg) {
        double ra = Math.toRadians(raDeg), de = Math.toRadians(decDeg);
        return new double[]{Math.cos(de) * Math.cos(ra), Math.cos(de) * Math.sin(ra), Math.sin(de)};
    }
}
