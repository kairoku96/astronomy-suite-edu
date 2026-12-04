import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** The Sun seen past bodies in front of it, by rays from the eye ({@link SunSight}). */
class SunSightTest {

    private static final double SUN = 0.00465;          // the Sun's angular radius from Earth, rad

    /** Unit vector at angle a (rad) from −z toward +x. */
    private static double[] off(double a) { return new double[]{Math.sin(a), 0, -Math.cos(a)}; }

    @Test
    void nothingInFrontShowsTheWholeDisc() {
        double[] v = SunSight.visible(off(0), SUN, List.of(), 24);
        for (int c = 0; c < 3; c++) {
            assertEquals(1, v[3 + c], 1e-12);
            assertEquals(1, v[6 + c], 1e-12);
        }
    }

    @Test
    void aBodyWhoseEdgeCrossesTheCentreHidesHalfTheLight() {
        // A body 0.2 rad in radius (k = 1/sin 0.2) whose outline passes through the Sun's centre.
        double beta = 0.2, k = 1 / Math.sin(beta);
        double[] c = off(beta);
        SunSight.Occluder o = new SunSight.Occluder(c[0], c[1], c[2], k, null);
        double[] v = SunSight.visible(off(0), SUN, List.of(o), 48);
        assertEquals(0.5, v[4], 0.03);
        assertEquals(1, v[7], 0.05, "what is seen keeps its brightness");
        assertTrue(v[0] < 0, "the light seen is on the side away from the body");
    }

    @Test
    void theSunJustBehindEarthsLimbIsBentIntoViewReddened() {
        // Earth from 3 radii; the Sun's centre 0.003 rad inside its solid outline: straight rays
        // would see none of it, but the air bends rays by up to 0.0197 rad.
        Atmosphere.Limb L = Atmosphere.forPlanet(2).limb();
        double k = 3, beta = Math.asin(1 / k);
        double[] c = off(beta - 0.003 - SUN);
        double[] cAir = c;
        SunSight.Occluder earth = new SunSight.Occluder(cAir[0], cAir[1], cAir[2], k, L);
        SunSight.Occluder bare = new SunSight.Occluder(c[0], c[1], c[2], k, null);
        double[] straight = SunSight.visible(off(0), SUN, List.of(bare), 48);
        assertEquals(0, straight[4], 0, "airless: hidden");
        double[] v = SunSight.visible(off(0), SUN, List.of(earth), 48);
        assertTrue(v[4] > 1e-4 && v[4] < 0.2, "bent into view, squashed and dimmed: " + v[4]);
        assertTrue(v[3] > 1.5 * v[5], "reddened: " + v[3] + " vs " + v[5]);
        // Its image lies outside the solid outline.
        double t = SunSight.angle(v[0], v[1], v[2], c[0], c[1], c[2]);
        assertTrue(t > beta, "lifted above the limb: " + t + " vs " + beta);
    }

    /** The glare of the Sun at the middle of a w × h view of focal length f px, past {@code occ}. */
    private static float[] glare(int w, int h, double f, List<SunSight.Occluder> occ, double e) {
        float[] b = new float[w * h * 3];
        SunSight.Seen s = SunSight.trace(off(0), SUN, occ, 32);
        new SunSight.Glare(s, w / 2.0, h / 2.0, f, e, e, e).draw(b, w, 0, h, w / 2.0, h / 2.0, 1e9);
        return b;
    }

    @Test
    void theGlareOfTheWholeDiscIsTheDiscHalo() {
        // Nothing in front: the rays' halos summed match the disc's halo away from the disc (near
        // it the disc halo, an upper bound, runs a few per cent over the true sum).
        int w = 240, h = 200;
        double f = 2000, r = SUN * f, e = 5e4;
        float[] a = new float[w * h * 3];
        SkyLight.discHalo(a, w, 0, h, w / 2.0, h / 2.0, r, 1e9, e, e, e);
        float[] b = glare(w, h, f, List.of(), e);
        for (int y = 0; y < h; y++)
            for (int x = 0; x < w; x++) {
                if (Math.hypot(x + 0.5 - w / 2.0, y + 0.5 - h / 2.0) < 4 * r) continue;
                int o = (y * w + x) * 3;
                assertEquals(a[o], b[o], 0.05 * a[o], "at " + x + "," + y);
            }
    }

    @Test
    void theGlareIsTheSumOfEveryRaysHalo() {
        // The tree of blocks against every ray summed one by one, near and on the disc.
        int w = 120, h = 100;
        double f = 2000, e = 5e4;
        float[] b = glare(w, h, f, List.of(), e);
        SunSight.Seen s = SunSight.trace(off(0), SUN, List.of(), 32);
        double k = SkyLight.HALO * 0.5 / (Math.PI * SkyLight.HALO_R0 * SkyLight.HALO_R0);
        for (int[] p : new int[][]{{60, 50}, {66, 50}, {71, 52}, {75, 40}, {90, 70}}) {
            double sum = 0, x = p[0] + 0.5, y = p[1] + 0.5;
            for (int i = 0; i < 32 * 32; i++) {
                double dz = -s.dir()[3 * i + 2];
                double qx = w / 2.0 + f * s.dir()[3 * i] / dz, qy = h / 2.0 - f * s.dir()[3 * i + 1] / dz;
                double q = 1 + ((x - qx) * (x - qx) + (y - qy) * (y - qy)) / (SkyLight.HALO_R0 * SkyLight.HALO_R0);
                sum += e * s.light()[3 * i] / s.full()[0] * k / (q * Math.sqrt(q));
            }
            assertEquals(sum, b[(p[1] * w + p[0]) * 3], 0.02 * sum, "at " + p[0] + "," + p[1]);
        }
    }

    @Test
    void theGlareOfAHalfHiddenSunIsRoundTheLightThatGetsThrough() {
        // A large body's edge through the Sun's centre: the glare is that of the half disc seen,
        // as bright over the body as beside it at the same distance (no edge cut into it), and
        // half the whole disc's far off.
        int w = 320, h = 240;
        double f = 2000, e = 5e4, beta = 0.2, k = 1 / Math.sin(beta);
        double[] c = off(beta);
        SunSight.Occluder o = new SunSight.Occluder(c[0], c[1], c[2], k, null);
        float[] whole = glare(w, h, f, List.of(), e), half = glare(w, h, f, List.of(o), e);
        double r = SUN * f, xc = w / 2.0 - 4 * r / (3 * Math.PI);     // the half disc's centroid
        int row = h / 2, d = 30;
        float over = half[(row * w + (int) (xc + d)) * 3], beside = half[(row * w + (int) (xc - d)) * 3];
        assertEquals(beside, over, 0.15 * beside, "over the body vs beside it");
        int far = (h / 2 - 100) * w + w / 2;
        assertEquals(0.5 * whole[far * 3], half[far * 3], 0.05 * whole[far * 3]);
    }

    @Test
    void noGlareComesFromASunTheBodyHides() {
        double beta = 0.2, k = 1 / Math.sin(beta);
        double[] c = off(beta - 2 * SUN);
        SunSight.Occluder o = new SunSight.Occluder(c[0], c[1], c[2], k, null);
        for (float v : glare(160, 120, 2000, List.of(o), 5e4)) assertEquals(0, v);
    }
    /** Light (channel c) in the annulus r1 ≤ r < r2 round (xc, yc). */
    private static double ring(float[] buf, int w, int h, double xc, double yc, double r1, double r2, int c) {
        double sum = 0;
        for (int y = 0; y < h; y++)
            for (int x = 0; x < w; x++) {
                double r = Math.hypot(x + 0.5 - xc, y + 0.5 - yc);
                if (r >= r1 && r < r2) sum += buf[(y * w + x) * 3 + c];
            }
        return sum;
    }

    @Test
    void anIrisRayCarriesItsEdgesDiffractedLightCurvedOrNot() {
        // A point of light through 9 blades at f/11: 18 rays, each carrying K E / r² per pixel of
        // its length, so K E (1/r1 − 1/r2) between r1 and r2, whether the blades are straight
        // (thin spikes) or curved (wedges): curving the blades spreads the light, keeps its amount.
        int w = 801, h = 801;
        double pitch = 0.024 / h, E = 1e8, r1 = 60, r2 = 200;
        for (double curve : new double[]{0, 0.3}) {
            SunSight.Spikes sp = new SunSight.Spikes(9, 11, pitch, curve);
            float[] buf = new float[w * h * 3];
            sp.draw(buf, w, h, new double[]{400.5}, new double[]{400.5}, new double[]{E, E, E}, 0);
            for (int c = 0; c < 3; c++) {
                double K = sp.strength(Atmosphere.LAMBDA_NM[c] * 1e-9);
                double want = 18 * K * E * (1 / r1 - 1 / r2);
                assertEquals(want, ring(buf, w, h, 400.5, 400.5, r1, r2, c), 0.03 * want, "curve " + curve + ", channel " + c);
            }
            // Longer waves spread further: the rays are redder.
            assertTrue(ring(buf, w, h, 400.5, 400.5, r1, r2, 0) > 1.4 * ring(buf, w, h, 400.5, 400.5, r1, r2, 2));
        }
    }

    @Test
    void curvedBladesFanEachRayOutAndDimItsFarEnd() {
        int w = 801, h = 801;
        double pitch = 0.024 / h, E = 1e8;
        float[] thin = new float[w * h * 3], fan = new float[w * h * 3];
        new SunSight.Spikes(9, 11, pitch, 0).draw(thin, w, h, new double[]{400.5}, new double[]{400.5}, new double[]{E, E, E}, 0);
        new SunSight.Spikes(9, 11, pitch, 0.3).draw(fan, w, h, new double[]{400.5}, new double[]{400.5}, new double[]{E, E, E}, 0);
        // 300 px straight up (along a ray), and 12 px to its side.
        int on = (100 * w + 400) * 3 + 1, side = (100 * w + 412) * 3 + 1;
        assertTrue(fan[on] < 0.2 * thin[on], "a wedge's axis is dimmer than a spike's");
        assertEquals(0, thin[side], 1e-6, "a spike is thin");
        assertTrue(fan[side] > 0.5 * fan[on], "a wedge is wide out there");
    }
    @Test
    void aSunFarAboveTheKneeThrowsRaysOnlyLogarithmicallyStronger() {
        int w = 801, h = 801;
        double pitch = 0.024 / h, k = 1e5, r1 = 60, r2 = 200;
        for (double E : new double[]{5e4, 1e8}) {
            SunSight.Spikes plain = new SunSight.Spikes(9, 11, pitch, 0.3), soft = new SunSight.Spikes(9, 11, pitch, 0.3);
            soft.knee = k;
            float[] a = new float[w * h * 3], b = new float[w * h * 3];
            plain.draw(a, w, h, new double[]{400.5}, new double[]{400.5}, new double[]{E, E, E}, 0);
            soft.draw(b, w, h, new double[]{400.5}, new double[]{400.5}, new double[]{E, E, E}, 0);
            double want = E > k ? k * (1 + Math.log(E / k)) / E : 1;
            assertEquals(want, ring(b, w, h, 400.5, 400.5, r1, r2, 1) / ring(a, w, h, 400.5, 400.5, r1, r2, 1), 0.01 * want, "E " + E);
        }
    }

    @Test
    void raysIgnoreSourcesWithNoLightOrNoPlace() {
        // Cells off the disc carry no light and, near the lens's plane, project to ~1e12 px: they
        // must neither size the bins (an overflow once) nor move the rays.
        int w = 201, h = 201;
        SunSight.Spikes sp = new SunSight.Spikes(9, 11, 0.024 / h, 0.3);
        float[] clean = new float[w * h * 3], noisy = new float[w * h * 3];
        sp.draw(clean, w, h, new double[]{100.5}, new double[]{100.5}, new double[]{1e6, 1e6, 1e6}, 1);
        sp.draw(noisy, w, h, new double[]{100.5, 1e12, -3e12, Double.NaN}, new double[]{100.5, 2e12, 5e11, 7},
                new double[]{1e6, 1e6, 1e6, 0, 0, 0, 0, 0, 0, 5, 5, 5}, 1);
        assertArrayEquals(clean, noisy);
    }
}
