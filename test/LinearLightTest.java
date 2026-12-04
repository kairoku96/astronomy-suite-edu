import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** The linear-light pipeline and the photometric functions in {@link LinearLight}. */
class LinearLightTest {

    @Test
    void decodeThenEncodeReturnsEveryCodeBelowTheShoulder() {
        int knee = (int) Math.floor(255 * LinearLight.toSrgb(LinearLight.KNEE));   // 243
        for (int c = 0; c <= knee; c++)
            assertEquals(c, LinearLight.encode(LinearLight.DECODE[c]), "code " + c);
        for (int c = 0; c < 256; c++)                                               // maps: no shoulder
            assertEquals(c, LinearLight.toCode(LinearLight.DECODE[c]), "code " + c);
        assertEquals(251, LinearLight.encode(1.0));   // full white, lit straight on, keeps headroom
    }

    @Test
    void halfTheLightIsNotHalfTheCode() {
        // A surface lit at 60° incidence gets half the sunlight; in sRGB that is code 188 of 255,
        // not 128 (which carries about a fifth of the light).
        assertEquals(188, LinearLight.encode(0.5), 1);
        assertEquals(0.214, LinearLight.DECODE[128], 0.002);
    }

    @Test
    void shoulderIsSmoothMonotonicAndNeverClips() {
        assertEquals(0.5, LinearLight.tone(0.5), 0);                                   // identity below the knee
        double k = LinearLight.KNEE, e = 1e-6;
        assertEquals(1.0, (LinearLight.tone(k + e) - LinearLight.tone(k)) / e, 1e-4);   // slope 1 at the knee
        double prev = 0;
        for (double x = 0; x < 20; x += 0.01) {
            double t = LinearLight.tone(x);
            assertTrue(t >= prev && t <= 1 && (x > 3 || t < 1), "tone(" + x + ") = " + t);
            prev = t;
        }
        assertTrue(LinearLight.encode(1.0) < 255 && LinearLight.encode(3.0) > LinearLight.encode(1.0));
    }

    @Test
    void lunarLambertSpansLommelSeeligerToLambert() {
        assertEquals(1.0, LinearLight.lunarL(0), 1e-12);                 // full phase: Lommel–Seeliger
        assertEquals(0.186, LinearLight.lunarL(Math.toRadians(90)), 0.002);
        assertEquals(0.0, LinearLight.lunarL(Math.toRadians(150)), 0);   // clamped, not negative
        // Normal light and view gives the map's own value, whatever L is.
        for (double L : new double[]{0, 0.3, 1}) assertEquals(1.0, LinearLight.photometric(1, 1, L), 1e-12);
        // L = 0 is Lambert; at full phase L = 1 makes the disc flat (no limb darkening).
        assertEquals(0.3, LinearLight.photometric(0.3, 0.9, 0), 1e-12);
        assertEquals(1.0, LinearLight.photometric(0.2, 0.2, 1), 1e-12);
        assertEquals(0.0, LinearLight.photometric(-0.1, 0.5, 1), 0);     // night side
    }

    @Test
    void sunglintPeaksSoftlyAtTheMirrorPoint() {
        // Sun and viewer overhead: the facets are level, Fresnel is that of water at normal incidence.
        double peak = LinearLight.oceanGlint(1, 1, 1);
        assertEquals(Math.PI * 0.02 / (4 * Math.PI * LinearLight.OCEAN_SLOPE2), peak, 1e-12);
        assertTrue(peak > 0.1 && peak < 0.2, "peak I/F " + peak);
        // Facets tilted 10° are far less common; at 30° there is almost no glint.
        double c10 = Math.cos(Math.toRadians(10)), c30 = Math.cos(Math.toRadians(30));
        assertTrue(LinearLight.oceanGlint(c10, 1, 1) < 0.5 * peak);
        assertTrue(LinearLight.oceanGlint(c30, 1, 1) < 1e-3 * peak);
    }

    @Test
    void sunLimbAndPlanetPhase() {
        assertEquals(1.0, LinearLight.sunLimb(1), 1e-12);
        assertEquals(0.4, LinearLight.sunLimb(0), 1e-12);
        assertEquals(1.0, LinearLight.lambertPhase(0), 1e-12);
        assertEquals(1 / Math.PI, LinearLight.lambertPhase(Math.PI / 2), 1e-12);   // half phase
        assertEquals(0.0, LinearLight.lambertPhase(Math.PI), 1e-12);
    }

    @Test
    void aMapsFullDiscAlbedoIsTwoThirdsOfItForLambertAndAllOfItForRegolith() {
        // SolarSystemSimulation.albedoGain calibrates each map from these: the geometric albedo
        // of a sphere of reflectance A is (1/π)∫ I/F over its disc at full phase.
        for (boolean regolith : new boolean[]{false, true}) {
            double L = regolith ? LinearLight.lunarL(0) : 0, sum = 0;
            int n = 2000;
            for (int j = 0; j < n; j++)
                for (int i = 0; i < n; i++) {
                    double u = (i + 0.5) * 2.0 / n - 1, v = (j + 0.5) * 2.0 / n - 1, rr = u * u + v * v;
                    if (rr >= 1) continue;
                    double mu = Math.sqrt(1 - rr);
                    sum += LinearLight.photometric(mu, mu, L) * 4.0 / ((double) n * n);
                }
            assertEquals(regolith ? 1.0 : 2.0 / 3, sum / Math.PI, 1e-3, regolith ? "lunar-Lambert" : "Lambert");
        }
    }

    @Test
    void regolithFollowsTheMoonsMeasuredPhaseCurve() {
        assertEquals(1, LinearLight.regolithPhase(0), 1e-12);
        for (double deg : new double[]{30, 60, 90, 120}) {
            double g = Math.toRadians(deg), L = LinearLight.lunarL(g), sum = 0;
            int n = 200;
            for (int j = 0; j < n; j++)
                for (int i = 0; i < n; i++) {
                    double u = (i + 0.5) * 2.0 / n - 1, v = (j + 0.5) * 2.0 / n - 1, rr = u * u + v * v;
                    if (rr >= 1) continue;
                    double nz = Math.sqrt(1 - rr);
                    sum += LinearLight.photometric(u * Math.sin(g) + nz * Math.cos(g), nz, L);
                }
            double disc = sum * 4.0 / (n * n) / Math.PI * LinearLight.regolithPhase(g);
            double moon = Math.pow(10, -0.4 * (0.026 * deg + 4e-9 * Math.pow(deg, 4)));
            assertEquals(moon, disc, 0.03 * moon, "at " + deg + "°");
        }
    }
}
