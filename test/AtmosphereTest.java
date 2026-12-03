import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** The single-scattering atmosphere tables of {@link Atmosphere}, against closed-form physics. */
class AtmosphereTest {

    private static final double SUN = 0.00465;   // the Sun's angular radius seen from Earth, rad

    @Test
    void thinGasMatchesTheSingleScatteringFormula() {
        // An optically thin layer seen and lit straight on (the disc centre at full phase): the
        // scattering angle is 180°, Rayleigh's phase is 1.5, and I/F = ω·P·τ / (4μ).
        double tau = 1e-3;
        Atmosphere a = Atmosphere.of("thin", 60 / 6371.0, false, Atmosphere.gas(6371, 8, tau));
        Atmosphere.Slice s = a.slice(1, SUN, 1 / 2000.0);
        double[] o = new double[4];
        s.inscatter(0, 1, o);
        for (int c = 0; c < 3; c++) {
            double tauC = a.sp[0].tau[c];
            assertEquals(1.5 * tauC / 4, o[c], 0.02 * 1.5 * tauC / 4, "channel " + c);
        }
    }

    @Test
    void verticalTransmittanceIsBeerLambert() {
        Atmosphere earth = Atmosphere.forPlanet(2);
        Atmosphere.Slice s = earth.slice(0.5, SUN, 1 / 500.0);
        double[] g = new double[4];
        s.ground(0, g);
        for (int c = 0; c < 3; c++) {
            double tau = 0;
            for (Atmosphere.Species sp : earth.sp) tau += sp.tau[c];
            assertEquals(Math.exp(-tau), g[c], 0.005, "channel " + c);
        }
        assertEquals(1, g[3], 1e-9);   // the surface fills the pixel
    }

    @Test
    void earthsSkyIsBlueAndItsLowSunIsRed() {
        Atmosphere.Slice s = Atmosphere.forPlanet(2).slice(1, SUN, 1 / 500.0);
        double[] o = new double[4];
        s.inscatter(0.3, 1, o);
        assertTrue(o[2] > o[1] && o[1] > o[0], "haze over the disc is blue");
        double[] hi = new double[4], lo = new double[4];
        s.sunAtSurface(1, hi);
        s.sunAtSurface(0.08, lo);
        assertTrue(lo[0] / lo[2] > 3 * hi[0] / hi[2], "sunlight near the terminator is reddened");
        s.sunAtSurface(-0.01, lo);
        assertEquals(0, lo[0], 1e-6);   // the Sun is below the horizon
    }

    @Test
    void venusHazeRingsTheNightSideNearInferiorConjunction() {
        // The Sun 8° from straight behind: the haze over the sunward limb scatters forward, very
        // brightly, and the far limb (in the planet's shadow) stays dark.
        Atmosphere.Slice s = Atmosphere.forPlanet(1).slice(Math.cos(Math.toRadians(172)), 0.0078, 1 / 1000.0);
        double[] near = new double[4], side = new double[4], far = new double[4];
        s.inscatter(1.0005, 1, near);
        s.inscatter(1.0005, 0, side);
        s.inscatter(1.0005, -1, far);
        assertTrue(near[1] > 0.5, "sunward limb I/F " + near[1]);
        assertTrue(side[1] > 0.02, "the ring reaches round the sides: " + side[1]);
        assertTrue(far[1] < 0.01 * near[1], "far limb in shadow: " + far[1]);
        double[] disc = new double[4];
        s.inscatter(0.5, 1, disc);
        assertEquals(0, disc[1], 1e-4);   // over the night side, nothing
    }

    @Test
    void titanAloneOfTheMoonsHasAHazeAndItRingsTheDiscWhenBackLit() {
        assertNull(Atmosphere.forMoon(2, 0));                      // Earth's Moon
        assertNull(Atmosphere.forMoon(5, 1));                      // Enceladus
        Atmosphere titan = Atmosphere.forMoon(5, 0);
        assertNotNull(titan);
        // Back-lit (the Sun 10° from straight behind, 0.0047° across at Saturn): the haze over the
        // sunward limb scatters forward, brightly.
        Atmosphere.Slice s = titan.slice(Math.cos(Math.toRadians(170)), 8.2e-5, 1 / 500.0);
        double[] near = new double[4];
        s.inscatter(1.02, 1, near);
        assertTrue(near[1] > 0.05, "sunward limb I/F " + near[1]);
    }

    @Test
    void saturnHasThinGasAboveItsDeck() {
        // Seen at full phase, the gas just above the limb glows faintly, blue (Rayleigh).
        Atmosphere.Slice s = Atmosphere.forPlanet(5).slice(1, 8.2e-5, 1 / 500.0);
        double[] limb = new double[4];
        s.inscatter(1.001, 1, limb);
        assertTrue(limb[1] > 0 && limb[1] < 0.5, "limb I/F " + limb[1]);
        assertTrue(limb[2] > limb[0], "blue over red: " + limb[2] + " vs " + limb[0]);
    }

    @Test
    void aPhotographedMapShowsAsItselfStraightOn() {
        // Mars' map already shows the planet through its dust: straight overhead, at full phase,
        // surface light × view transmittance gives back the map (inscatter aside).
        Atmosphere.Slice s = Atmosphere.forPlanet(3).slice(1, 0.0031, 1 / 500.0);
        double[] t = new double[4], e = new double[4], g = new double[4];
        s.sunAtSurface(1, t);
        s.skyAtSurface(1, e);
        s.ground(0, g);
        for (int c = 0; c < 3; c++) assertEquals(1, (t[c] + e[c]) * g[c], 0.01, "channel " + c);
    }

    @Test
    void pixelAveragingKeepsTheLight() {
        // A thin bright shell narrower than a pixel: averaging over the pixel conserves its
        // integral, and a vanishing pixel returns the profile itself.
        int n = 400;
        double[] b = new double[n], f = new double[n];
        for (int i = 0; i < n; i++) { b[i] = i / (double) (n - 1) * 1.02; f[i] = Math.exp(-Math.abs(b[i] - 1.005) / 0.0005); }
        double[] F = Atmosphere.boxFilter(b, f, 0.01);
        double in = 0, out = 0;
        for (int i = 1; i < n; i++) {
            in += 0.5 * (f[i] + f[i - 1]) * (b[i] - b[i - 1]);
            out += 0.5 * (F[i] + F[i - 1]) * (b[i] - b[i - 1]);
        }
        assertEquals(in, out, 0.02 * in);
        double[] same = Atmosphere.boxFilter(b, f, 1e-9);
        for (int i = 0; i < n; i++) assertEquals(f[i], same[i], 1e-6);
    }

    @Test
    void thePerPixelLookupsMatchTheTable() {
        Atmosphere.Slice s = Atmosphere.forPlanet(2).slice(-0.3, SUN, 1 / 700.0);
        double[] g = new double[4], k = new double[4], g2 = new double[4], k2 = new double[4];
        java.util.Random rnd = new java.util.Random(7);
        for (int n = 0; n < 2000; n++) {
            double b = rnd.nextDouble() * (1 + s.topF), phi = rnd.nextDouble() * Math.PI;
            double mu = b < 1 ? Math.sqrt(1 - b * b) : 0, scale = 0.1 + rnd.nextDouble();
            s.air(b, mu, scale * Math.cos(phi), scale * Math.sin(phi), g, k);
            s.ground(b, g2); s.inscatter(b, Math.cos(phi), k2);
            for (int c = 0; c < 4; c++) assertEquals(g2[c], g[c], 1e-5 + 1e-4 * g2[c], "ground b=" + b);
            for (int c = 0; c < 3; c++) assertEquals(k2[c], k[c], 1e-5 + 1e-4 * k2[c], "sky b=" + b + " phi=" + phi);
            double mu0 = -1 + 2 * rnd.nextDouble();
            s.surface(mu0, g, k);
            s.sunAtSurface(mu0, g2); s.skyAtSurface(mu0, k2);
            for (int c = 0; c < 3; c++) {
                assertEquals(g2[c], g[c], 1e-6, "sun mu0=" + mu0);
                assertEquals(k2[c], k[c], 1e-6, "sky mu0=" + mu0);
            }
        }
    }

    @Test
    void aDriftingSunBlendsBetweenTablesSmoothly() {
        // Frame by frame along an orbit the table is blended from a grid in the scattering angle;
        // it must stay close to a table built at the exact angle.
        Atmosphere a = Atmosphere.of("drift", 0.02, false, Atmosphere.gas(6371, 8, 0.0973));
        double[] o = new double[4], e = new double[4];
        Atmosphere.Slice blended = null;
        for (int f = 0; f <= 40; f++) blended = a.slice(Math.cos(1.2 + 1e-4 * f), SUN, 1 / 500.0);
        Atmosphere exact = Atmosphere.of("exact", 0.02, false, Atmosphere.gas(6371, 8, 0.0973));
        Atmosphere.Slice x = exact.slice(Math.cos(1.2 + 40e-4), SUN, 1 / 500.0);
        double worst = 0, peak = 0;
        for (int i = 0; i <= 400; i++)
            for (int p = 0; p <= 12; p++) {
                double b = 1.03 * i / 400, cp = Math.cos(Math.PI * p / 12);
                blended.inscatter(b, cp, o); x.inscatter(b, cp, e);
                for (int c = 0; c < 3; c++) { worst = Math.max(worst, Math.abs(o[c] - e[c])); peak = Math.max(peak, e[c]); }
            }
        assertTrue(worst < 0.02 * peak, "worst " + worst + " of peak " + peak);
    }

    @Test
    void phaseFunctionsAreNormalised() {
        for (double g : new double[]{0, 0.5, 0.7, 0.85}) {
            double sum = 0; int n = 20000;
            for (int i = 0; i < n; i++) { double mu = -1 + (i + 0.5) * 2.0 / n; sum += Atmosphere.henyeyGreenstein(g, mu); }
            assertEquals(1, sum / n, 2e-3, "g = " + g);
        }
        double sum = 0; int n = 20000;
        for (int i = 0; i < n; i++) { double mu = -1 + (i + 0.5) * 2.0 / n; sum += Atmosphere.rayleighPhase(mu); }
        assertEquals(1, sum / n, 1e-6);
    }
}
