import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/** The Sun's photosphere ({@link SolarDisc}) and the view's metering on it. */
class SolarDiscTest {

    @Test
    void discRadianceIsTheSunsIlluminanceOverItsSolidAngle() {
        // A white surface at 1 AU has radiance E/π; the disc E/(π (R☉/AU)²).
        assertEquals(46_240, SolarDisc.RADIANCE, 10);
    }

    @Test
    void theDiscsMeanLuminanceIsOne() {
        double[] c = new double[3];
        double m = 0;
        int n = 20000;
        for (int i = 0; i < n; i++) {
            double mu = (i + 0.5) / n;
            SolarDisc.limb(mu, c);
            m += 2 * (0.2126 * c[0] + 0.7152 * c[1] + 0.0722 * c[2]) * mu / n;
        }
        assertEquals(1, m, 0.002);
    }

    @Test
    void limbIsDarkerAndRedderAsMeasured() {
        double[] centre = new double[3], limb = new double[3], half = new double[3];
        SolarDisc.limb(1, centre);
        SolarDisc.limb(0.1, limb);
        SolarDisc.limb(0.5, half);
        // Green (≈ 550 nm): I(0.1)/I(1) ≈ 0.37 and I(0.5)/I(1) ≈ 0.66 (Neckel & Labs 1994).
        assertEquals(0.40, limb[1] / centre[1], 0.04);
        assertEquals(0.67, half[1] / centre[1], 0.04);
        // Darkening is stronger in blue than in red.
        assertTrue(limb[2] / centre[2] < limb[1] / centre[1]);
        assertTrue(limb[1] / centre[1] < limb[0] / centre[0]);
        // A 5772 K star in D65 balance: faintly warm, red above blue.
        assertTrue(centre[0] > centre[2] * 0.9 && limb[0] > limb[2]);
    }

    @Test
    void granulationHasTheMeasuredContrastAndAveragesOut() {
        Random rnd = new Random(7);
        double s = 0, s2 = 0;
        int n = 40000;
        for (int i = 0; i < n; i++) {
            double z = rnd.nextDouble() * 2 - 1, a = rnd.nextDouble() * 2 * Math.PI, q = Math.sqrt(1 - z * z);
            double g = SolarDisc.granulation(q * Math.cos(a), q * Math.sin(a), z, 1, 1e6);
            s += g; s2 += g * g;
        }
        double mean = s / n, rms = Math.sqrt(s2 / n - mean * mean);
        assertEquals(1, mean, 0.01);
        assertEquals(SolarDisc.GRANULE_CONTRAST, rms, 0.015);
        // Smaller than a pixel, a cell can't be seen: the disc is smooth.
        assertEquals(1, SolarDisc.granulation(0.3, 0.4, Math.sqrt(0.75), 1, 200), 0);
    }

    @Test
    void cellFeaturePointsLieInTheirCells() {
        double[] h = new double[3];
        for (int x = -600; x <= 600; x += 37)
            for (int y = -600; y <= 600; y += 41) {
                SolarDisc.hash(x, y, 17, h);
                for (double v : h) assertTrue(v >= 0 && v < 1);
            }
    }

    @Test
    void meterLeavesASmallSunAloneAndExposesALargeOneForItsSurface() {
        int w = 1600, h = 1000;
        assertEquals(1, SolarSystemSimulation.sunAdaptation(800, 500, 3, w, h), 0);
        assertEquals(1, SolarSystemSimulation.sunAdaptation(100, 100, 120, w, h), 0);   // off to the side
        double full = SolarSystemSimulation.sunAdaptation(800, 500, 400, w, h);
        assertEquals(SolarSystemSimulation.SUN_METER_TARGET / SolarDisc.RADIANCE, full, 1e-12);
        double part = SolarSystemSimulation.sunAdaptation(800, 500, 80, w, h);
        assertTrue(part < 1 && part > full);
    }

    @Test
    void circleOverlap() {
        assertEquals(0, SolarSystemSimulation.circleOverlap(1, 1, 2.5), 0);
        assertEquals(Math.PI, SolarSystemSimulation.circleOverlap(1, 3, 1), 1e-12);
        // Two unit circles one radius apart share 2π/3 − √3/2.
        assertEquals(2 * Math.PI / 3 - Math.sqrt(3) / 2, SolarSystemSimulation.circleOverlap(1, 1, 1), 1e-12);
    }
}
