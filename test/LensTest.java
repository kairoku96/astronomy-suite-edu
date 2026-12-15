import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The perspective a sphere is drawn with ({@link SolarSystemSimulation.Lens}): every pixel's ray
 * from the eye must meet the sphere where a true pinhole camera at that distance would see it,
 * the outline must be the eye's horizon, and the line-of-sight rotation must face the body
 * toward the eye. Checked against independent ray casting, not the Lens's own formulas.
 */
class LensTest {

    /** A body at the centre of a 1000×800 view, focal 1600 px, eye {@code k} radii away. */
    private static SolarSystemSimulation.Lens centred(double k) {
        double f = 1600, pr = f / Math.sqrt(k * k - 1);           // f·tan α with sin α = 1/k
        return SolarSystemSimulation.Lens.of(500, 400, pr, 1000, 800, f);
    }

    @Test
    void recoversTheEyeDistance() {
        for (double k : new double[]{1.2, 1.3, 2, 5.8, 40}) {
            assertEquals(k, centred(k).k, 1e-9 * k, "k = " + k);
            assertTrue(centred(k).persp());
        }
    }

    @Test
    void raysMeetTheSphereWhereAPinholeSeesIt() {
        Random rnd = new Random(7);
        double[] o = new double[6];
        for (double k : new double[]{1.3, 2, 6}) {
            SolarSystemSimulation.Lens L = centred(k);
            for (int n = 0; n < 2000; n++) {
                double x = rnd.nextDouble() * 2 - 1, y = rnd.nextDouble() * 2 - 1;
                double b = L.ray(x, y, o);
                // Independent: the pixel's direction from the eye at (0, 0, k), pinhole with tan α.
                double dx = x * L.tanA, dy = y * L.tanA, dz = -1, dn = Math.sqrt(dx * dx + dy * dy + 1);
                dx /= dn; dy /= dn; dz /= dn;
                assertEquals(-dx, o[3], 1e-12); assertEquals(-dy, o[4], 1e-12); assertEquals(-dz, o[5], 1e-12);
                double bc = dz * k;                                   // d · (eye − centre), eye = (0, 0, k)
                double c = k * k - 1, disc = bc * bc - c;
                boolean hits = disc >= 0;
                assertEquals(hits, b < 1, "hit/miss at (" + x + ", " + y + ")");
                if (!hits) continue;
                double t = -bc - Math.sqrt(disc);
                assertEquals(dx * t, o[0], 1e-9); assertEquals(dy * t, o[1], 1e-9); assertEquals(k + dz * t, o[2], 1e-9);
                // The cosine of the view angle there is √(1 − b²).
                double mu = o[0] * o[3] + o[1] * o[4] + o[2] * o[5];
                assertEquals(Math.sqrt(1 - b * b), mu, 1e-9);
            }
        }
    }

    @Test
    void theOutlineIsTheHorizon() {
        double[] o = new double[6];
        for (double k : new double[]{1.3, 3, 10}) {
            SolarSystemSimulation.Lens L = centred(k);
            assertEquals(1, L.ray(1, 0, o), 1e-12);                   // the outline's ray grazes the sphere
            assertEquals(0, o[0] * o[3] + o[1] * o[4] + o[2] * o[5], 1e-6);
            // ... at the horizon circle, cos⁻¹(1/k) from the point under the eye.
            assertEquals(1 / k, o[2], 1e-6);
            assertEquals(1.0, L.screenOfB(1), 1e-12);
        }
    }

    @Test
    void screenOfBInvertsTheImpactParameter() {
        SolarSystemSimulation.Lens L = centred(1.5);
        double[] o = new double[6];
        for (double b : new double[]{0.2, 0.9, 1.0, 1.05, 1.2}) {
            double r = L.screenOfB(b);
            assertEquals(b, L.ray(r, 0, o), 1e-9, "b = " + b);
        }
    }

    @Test
    void farAwayItIsTheOrthographicGlobe() {
        SolarSystemSimulation.Lens L = SolarSystemSimulation.Lens.of(500, 400, 3, 1000, 800, 1600);
        assertFalse(L.persp());
        assertEquals(1.2, L.screenOfB(1.2), 0);
        assertEquals(1, L.nadirGain(), 0);
    }

    @Test
    void anOffAxisBodyIsTurnedToFaceTheEye() {
        double f = 1600;
        double px = 900, py = 150;                                  // up and to the right of the centre
        SolarSystemSimulation.Lens L = SolarSystemSimulation.Lens.of(px, py, 20, 1000, 800, f);
        assertNotNull(L.m);
        // The body-to-eye direction in the view frame (x right, y up, z toward the viewer).
        double sx = (px - 500) / f, sy = -(py - 400) / f, n = Math.sqrt(1 + sx * sx + sy * sy);
        double[] e = {-sx / n, -sy / n, 1 / n};
        L.turn(e, 0);
        assertEquals(0, e[0], 1e-12); assertEquals(0, e[1], 1e-12); assertEquals(1, e[2], 1e-12);
        // A rotation: lengths and handedness kept.
        double[] a = {1, 0, 0}, b = {0, 1, 0};
        L.turn(a, 0); L.turn(b, 0);
        double cz = a[0] * b[1] - a[1] * b[0];
        double[] c = {0, 0, 1}; L.turn(c, 0);
        assertEquals(c[2], cz, 1e-12);
        assertEquals(1, Math.sqrt(a[0] * a[0] + a[1] * a[1] + a[2] * a[2]), 1e-12);
        // At the centre of the view there is nothing to turn.
        assertNull(SolarSystemSimulation.Lens.of(500, 400, 20, 1000, 800, f).m);
    }
    /**
     * A sphere far off the view axis and near the eye — the ground under a camera looking out at
     * the horizon — through an exact lens: each pixel's own ray, cast independently from the eye
     * through the flat screen, must hit or miss the sphere as {@link SolarSystemSimulation.Lens#local}
     * says (inside or outside the unit disc), and the window box must hold every pixel that hits.
     */
    @Test
    void anOffAxisSphereIsDrawnAlongEachPixelsOwnRay() {
        int w = 1600, h = 1000;
        double f = 1600;
        Random rnd = new Random(11);
        double[][] centres = {{1.2, 0.5, -2.5}, {-0.6, -0.9, -0.9}, {0.2, 0.1, -1.4}};   // view frame, sphere radius 1
        for (double[] c : centres) {
            double D = Math.sqrt(c[0] * c[0] + c[1] * c[1] + c[2] * c[2]), d = -c[2];
            double px = w / 2.0 + f * c[0] / d, py = h / 2.0 - f * c[1] / d;
            double pr = f * (1 / Math.sqrt(D * D - 1)) / (d / D);                    // f·tan α / cos(off-axis)
            SolarSystemSimulation.Lens L = SolarSystemSimulation.Lens.of(px, py, pr, w, h, f);
            assertEquals(D, L.k, 1e-9 * D);
            assertTrue(L.exact || L.m == null);
            if (!L.exact) continue;
            double[] box = L.box(1, w, h, f);
            double[] q = new double[2];
            int hits = 0;
            for (int n = 0; n < 20000; n++) {
                double X = rnd.nextDouble() * w, Y = rnd.nextDouble() * h;
                double dx = (X - w / 2.0) / f, dy = -(Y - h / 2.0) / f, dz = -1;      // the pixel's ray
                double dn = Math.sqrt(dx * dx + dy * dy + 1);
                double t = (dx * c[0] + dy * c[1] + dz * c[2]) / dn;                   // closest approach
                double miss2 = D * D - t * t;
                boolean hit = t > 0 && miss2 < 1;
                L.local((X - px) / pr, -(Y - py) / pr, q);
                double r = Math.hypot(q[0], q[1]);
                if (Math.abs(miss2 - 1) > 1e-3) assertEquals(hit, r < 1, "pixel " + X + ", " + Y);
                if (hit) {
                    hits++;
                    if (box != null) assertTrue(X >= box[0] && X <= box[2] && Y >= box[1] && Y <= box[3]);
                }
            }
            assertTrue(hits > 100, "the sphere is in view");
        }
    }
}
