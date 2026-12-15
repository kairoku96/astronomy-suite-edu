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

    @Test
    void aFanMatchesTheSingleTableAtItsGridAngles() {
        // Per-ray tables (Atmosphere.Fan) sit on a grid in the scattering angle; at a grid angle a
        // ray reads exactly the table a parallel view at that angle builds.
        Atmosphere a = Atmosphere.of("fan", 0.02, false, Atmosphere.gas(6371, 8, 0.0973));
        Atmosphere b = Atmosphere.of("one", 0.02, false, Atmosphere.gas(6371, 8, 0.0973));
        double th = 20 * Atmosphere.FAN_STEP;
        Atmosphere.Fan f = a.fan(th - 0.1, th + 0.1, SUN, 1 / 500.0);
        Atmosphere.Slice s = b.slice(-Math.cos(th), SUN, 1 / 500.0);
        double[] g = new double[4], k = new double[4], g2 = new double[4], k2 = new double[4], t = new double[4];
        java.util.Random rnd = new java.util.Random(3);
        for (int n = 0; n < 500; n++) {
            double bb = rnd.nextDouble() * (1 + s.topF), phi = rnd.nextDouble() * Math.PI;
            double mu = bb < 1 ? Math.sqrt(1 - bb * bb) : 0;
            f.air(bb, mu, Math.cos(phi), Math.sin(phi), th, g, k, t);
            s.air(bb, mu, Math.cos(phi), Math.sin(phi), g2, k2);
            for (int c = 0; c < 4; c++) assertEquals(g2[c], g[c], 1e-6, "ground b=" + bb);
            for (int c = 0; c < 3; c++) assertEquals(k2[c], k[c], 1e-6 + 1e-6 * k2[c], "sky b=" + bb);
        }
        // Between grid angles the sky is blended from the two tables either side.
        Atmosphere.Slice s1 = b.slice(-Math.cos(th + Atmosphere.FAN_STEP), SUN, 1 / 500.0);
        double[] k3 = new double[4];
        f.air(1.004, 0, 0.3, 0.5, th + 0.25 * Atmosphere.FAN_STEP, g, k, t);
        s.air(1.004, 0, 0.3, 0.5, g2, k2);
        s1.air(1.004, 0, 0.3, 0.5, g2, k3);
        for (int c = 0; c < 3; c++) assertEquals(0.75 * k2[c] + 0.25 * k3[c], k[c], 1e-6 + 1e-5 * k[c]);
    }

    @Test
    void aDistantEyesRaysSeeTheParallelTable() {
        // From far away every pixel's ray is nearly parallel to the line of sight: reading the air
        // ray by ray (SolarSystemSimulation.airAlongRay) must give what the one table for the
        // line of sight gives at the same point of the disc.
        Atmosphere a = Atmosphere.of("rays", 0.02, false, Atmosphere.gas(6371, 8, 0.0973));
        Atmosphere b = Atmosphere.of("para", 0.02, false, Atmosphere.gas(6371, 8, 0.0973));
        double th = 30 * Atmosphere.FAN_STEP, az = Math.toRadians(35);
        double lx = Math.sin(th) * Math.cos(az), ly = Math.sin(th) * Math.sin(az), lz = -Math.cos(th);
        // 150 radii: the farthest eye the lens still draws in perspective; its rays are within
        // 0.4° of the line of sight, which moves the sky at the bright limb by about 1%; a wrong
        // angle about the ray or a flipped Θ would be wrong by the whole of it.
        double k = 150, f = 1600;
        SolarSystemSimulation.Lens lens = SolarSystemSimulation.Lens.of(500, 400, f / Math.sqrt(k * k - 1), 1000, 800, f);
        assertTrue(lens.persp());
        Atmosphere.Fan fan = a.fan(th - 0.01, th + 0.01, SUN, 1 / 500.0);
        Atmosphere.Slice s = b.slice(lz, SUN, 1 / 500.0);
        double ln = Math.hypot(lx, ly), lsx = lx / ln, lsy = ly / ln;
        double[] ray = new double[6], g = new double[4], sky = new double[4], t = new double[4], g2 = new double[4], k2 = new double[4];
        double worst = 0, peak = 0;
        for (int i = 0; i <= 200; i++)
            for (int j = 0; j < 24; j++) {
                double r = 1.02 * i / 200, w = 2 * Math.PI * j / 24, x = r * Math.cos(w), y = r * Math.sin(w);
                double bb = lens.ray(x, y, ray), mu = bb < 1 ? Math.sqrt(1 - bb * bb) : 0;
                SolarSystemSimulation.airAlongRay(fan, lens.k, lx, ly, lz, ray, bb, mu, g, sky, t);
                s.air(bb, mu, x * lsx + y * lsy, Math.abs(x * lsy - y * lsx), g2, k2);
                for (int c = 0; c < 3; c++) { worst = Math.max(worst, Math.abs(sky[c] - k2[c])); peak = Math.max(peak, k2[c]); }
                assertEquals(g2[3], g[3], 1e-6);
            }
        assertTrue(peak > 0.1 && worst < 0.02 * peak, "worst " + worst + " of peak " + peak);
    }

    @Test
    void anEyeInThePlanetsShadowSeesNoSunlitAirOverTheNearLimb() {
        // The Sun 8.6° behind the centre of a planet that spans 9.75° in radius from the eye
        // (Venus from 5.9 radii) is hidden: the eye is in the umbra. A ray from it to the disc has
        // both ends in the shadow's cylinder, and so all of it, so even at the limb on the Sun's
        // side the air in front of the disc is dark. A parallel-ray table, which puts the eye at
        // infinity, sees that air lit.
        Atmosphere a = Atmosphere.of("umbra", 0.02, false, Atmosphere.gas(6052, 15.9, 0.05));
        Atmosphere b = Atmosphere.of("para", 0.02, false, Atmosphere.gas(6052, 15.9, 0.05));
        double sunOff = Math.toRadians(8.64);
        double lx = -Math.sin(sunOff), ly = 0, lz = -Math.cos(sunOff);
        double k = 5.9, f = 1600;
        SolarSystemSimulation.Lens lens = SolarSystemSimulation.Lens.of(500, 400, f / Math.sqrt(k * k - 1), 1000, 800, f);
        Atmosphere.Fan fan = a.fan(0, Math.toRadians(20), SUN, 1 / 500.0);
        Atmosphere.Slice s = b.slice(lz, SUN, 1 / 500.0);
        double[] ray = new double[6], g = new double[4], sky = new double[4], t = new double[4], g2 = new double[4], k2 = new double[4];
        double x = -0.995, bb = lens.ray(x, 0, ray), mu = bb < 1 ? Math.sqrt(1 - bb * bb) : 0;
        SolarSystemSimulation.airAlongRay(fan, lens.k, lx, ly, lz, ray, bb, mu, g, sky, t);
        s.air(bb, mu, 1, 0, g2, k2);
        assertTrue(k2[1] > 0.05, "the parallel table lights it: " + k2[1]);
        assertTrue(sky[1] < 0.01 * k2[1], "from the umbra: " + sky[1] + " vs " + k2[1]);
    }

    @Test
    void earthsLimbRaysBendAndRedden() {
        Atmosphere.Limb L = Atmosphere.forPlanet(2).limb();
        // Bouguer: the grazing ray's impact parameter is n(0) radii; its bending is UmbraLight's.
        assertEquals(1 + UmbraLight.REFRACTIVITY, L.b0, 1e-9);
        assertEquals(UmbraLight.deflection(0), L.t[3], 1e-6);
        double[] lo = new double[4], hi = new double[4];
        L.at(1 + 10 / 6371.0 + UmbraLight.REFRACTIVITY * Math.exp(-10 / 8.0), lo);   // lowest point ~10 km
        assertEquals(UmbraLight.deflection(10), lo[3], 0.02 * UmbraLight.deflection(10));
        assertTrue(lo[0] > 2 * lo[2], "reddened: " + lo[0] + " vs " + lo[2]);
        L.at(L.b1, hi);
        assertEquals(1, hi[1], 1e-9);
        assertEquals(0, hi[3], 1e-9);
        for (int i = 1; i < Atmosphere.Limb.N; i++)
            assertTrue(L.t[4 * i + 1] >= L.t[4 * i - 3] - 1e-6, "clearer higher up, row " + i);
    }

    /** The view ray (outline radii x, 0) of an eye k radii away: unit direction from the eye. */
    private static double[] viewRay(double x, double tanA) {
        double t = x * tanA, n = Math.sqrt(1 + t * t);
        return new double[]{t / n, 0, -1 / n};
    }

    /** Outline radii at which the eye's ray has impact parameter b. */
    private static double screenOf(double b, double k, double tanA) { return Math.tan(Math.asin(b / k)) / tanA; }

    @Test
    void theSunBehindTheAirIsSeenAlongBentRays() {
        double k = 10, tanA = 1 / Math.sqrt(k * k - 1), alpha = SUN, pixQ = 1e-4;
        Atmosphere.Limb L = Atmosphere.forPlanet(2).limb();
        double[] o = new double[3], lt = new double[4], sl = new double[3];
        // Above the air: the disc as it is, and it hides the sphere drawn behind.
        double xs = screenOf(1.05, k, tanA);
        SolarSystemSimulation.SunBehind up = new SolarSystemSimulation.SunBehind(viewRay(xs, tanA), alpha, tanA, k, L, pixQ, 1 - 1 / (k * k));
        assertTrue(up.through(xs, 0, pixQ, o, lt, sl));
        SolarDisc.limb(1, sl);
        assertEquals(SolarDisc.RADIANCE * sl[1], o[1], 0.01 * SolarDisc.RADIANCE * sl[1]);
        // Straight behind the solid limb by more than its radius (all of it hidden to a straight
        // ray) but less than the bending: seen in the low air, dimmed and reddened.
        double xh = screenOf(0.95, k, tanA);
        SolarSystemSimulation.SunBehind low = new SolarSystemSimulation.SunBehind(viewRay(xh, tanA), alpha, tanA, k, L, pixQ, 1 - 1 / (k * k));
        double peak = 0, lowR = 0, lowB = 0, topR = 0, topB = 0;
        boolean straight = false;
        for (double bb = L.b0; bb < L.b1; bb += 2e-5) {
            double x = screenOf(bb, k, tanA);
            straight |= low.through(x, 0, pixQ, o, lt, sl);
            peak = Math.max(peak, o[1]);
            if (o[1] > 1e-6 * SolarDisc.RADIANCE) {
                if (lowR == 0) { lowR = o[0]; lowB = o[2]; }     // the lowest ray that sees it
                topR = o[0]; topB = o[2];                         // ... and the highest
            }
        }
        assertFalse(straight, "none of it lies straight behind the air");
        assertTrue(peak > 1e-3 * SolarDisc.RADIANCE, "bent into view: " + peak);
        // Its bottom, seen through the deepest air, is red; its top, through thin air, is not.
        assertTrue(lowR > 3 * lowB, "reddened below: " + lowR + " vs " + lowB);
        assertTrue(topB > 0.5 * topR, "white above: " + topR + " vs " + topB);
        // Further behind than any ray is bent: nothing.
        double xd = screenOf(0.7, k, tanA);
        SolarSystemSimulation.SunBehind deep = new SolarSystemSimulation.SunBehind(viewRay(xd, tanA), alpha, tanA, k, L, pixQ, 1 - 1 / (k * k));
        for (double bb = L.b0; bb < L.b1; bb += 2e-5) {
            deep.through(screenOf(bb, k, tanA), 0, pixQ, o, lt, sl);
            assertEquals(0, o[1], 0, "at b " + bb);
        }
    }
}
