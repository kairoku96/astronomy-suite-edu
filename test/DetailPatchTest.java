import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Detail patches ({@link GLSphereRenderer.Patch}): the map coordinates a patch is chosen by must
 * be those the sphere shader samples, checked against independent ray casting; a patch must
 * cover its own ground across the longitude seam; and the committed patches must parse.
 */
class DetailPatchTest {

    /** A sphere centred at (500, 400) in a 1000×800 frame, outline radius 200 px, pole up, longitude 0 facing the eye. */
    private static GLSphereRenderer.Sphere sphere(double tanA, double k) {
        GLSphereRenderer.Sphere s = new GLSphereRenderer.Sphere();
        s.cx = 500; s.cy = 400; s.radX = s.radY = 200;
        s.tanA = tanA; s.k = k;
        s.pole = new double[]{0, 1, 0};
        s.a = new double[]{0, 0, 1};             // longitude 0 toward the eye
        s.b = new double[]{1, 0, 0};             // east to the right
        return s;
    }

    /** Independent: (u, v) of the surface the ray through normalised screen point (x, y) meets, or null. */
    private static double[] cast(double x, double y, double tanA, double k, double spin) {
        double nx, ny, nz;
        if (tanA > 0) {
            double dx = x * tanA, dy = y * tanA, dz = -1, dn = Math.sqrt(dx * dx + dy * dy + 1);
            dx /= dn; dy /= dn; dz /= dn;
            double bq = k * dz, c = k * k - 1, disc = bq * bq - c;   // |(0,0,k) + t d|² = 1
            if (disc < 0) return null;
            double t = -bq - Math.sqrt(disc);
            nx = t * dx; ny = t * dy; nz = k + t * dz;
        } else {
            if (x * x + y * y >= 1) return null;
            nx = x; ny = y; nz = Math.sqrt(1 - x * x - y * y);
        }
        double lat = Math.asin(ny), lon = Math.atan2(nx, nz) - spin;
        double u = 0.5 + lon / (2 * Math.PI);
        return new double[]{u - Math.floor(u), 0.5 - lat / Math.PI};
    }

    @Test
    void mapCoordIsWhereTheRayMeetsTheSurface() {
        Random rnd = new Random(3);
        for (double[] lens : new double[][]{{0, 0}, {Math.tan(Math.toRadians(20)), 1 / Math.sin(Math.toRadians(20))},
                                            {Math.tan(Math.toRadians(70)), 1.063}}) {
            for (double spin : new double[]{0, 2.5, 1e4}) {
                GLSphereRenderer.Sphere s = sphere(lens[0], lens[1]);
                s.spin = spin;
                for (int n = 0; n < 2000; n++) {
                    double x = rnd.nextDouble() * 2.2 - 1.1, y = rnd.nextDouble() * 2.2 - 1.1;
                    // Fragment coordinates are y up from the bottom of the 800-pixel frame.
                    double[] got = GLSphereRenderer.mapCoord(s, 500 + 200 * x, 800 - 400 + 200 * y, 800);
                    double[] want = cast(x, y, lens[0], lens[1], Math.IEEEremainder(spin, 2 * Math.PI));
                    if (want == null) { assertNull(got, "miss at " + x + ", " + y); continue; }
                    assertNotNull(got, "hit at " + x + ", " + y);
                    double du = got[0] - want[0];
                    assertEquals(0, du - Math.rint(du), 1e-9);
                    assertEquals(want[1], got[1], 1e-9);
                }
            }
        }
    }

    @Test
    void centreAndCompassPointsLandWhereExpected() {
        GLSphereRenderer.Sphere s = sphere(0, 0);
        double[] c = GLSphereRenderer.mapCoord(s, 500, 400, 800);
        assertEquals(0.5, c[0], 1e-12);                          // longitude 0
        assertEquals(0.5, c[1], 1e-12);                          // the equator
        assertTrue(GLSphereRenderer.mapCoord(s, 600, 400, 800)[0] > 0.5, "east is to the right");
        assertTrue(GLSphereRenderer.mapCoord(s, 500, 500, 800)[1] < 0.5, "north is up (rows from the north)");
    }

    @Test
    void aPatchCoversItsGroundAcrossTheSeam() {
        GLSphereRenderer.Patch p = new GLSphereRenderer.Patch("t", 170, 200, 10, 20, "n.jpg", null);
        java.util.function.BiPredicate<Double, Double> at = (lon, lat) -> p.covers(0.5 + lon / 360, 0.5 - lat / 180);
        assertTrue(at.test(175.0, 15.0));
        assertTrue(at.test(-170.0, 15.0));                       // 190°E, past the seam
        assertFalse(at.test(-155.0, 15.0));                      // 205°E
        assertFalse(at.test(165.0, 15.0));
        assertFalse(at.test(175.0, 21.0));
        assertFalse(at.test(175.0, 9.0));
    }

    @Test
    void theCommittedPatchesParse() {
        List<GLSphereRenderer.Patch> ps = GLSphereRenderer.readPatches("moon");
        GLSphereRenderer.Patch p = ps.stream().filter(q -> q.name().equals("moon_earthrise")).findFirst().orElseThrow();
        assertEquals(-114, p.lon0()); assertEquals(-63, p.lon1());
        assertEquals(69, p.lat0()); assertEquals(78, p.lat1());
        assertTrue(Assets.file("textures/patches/" + p.normal()).isFile());
        assertTrue(Assets.file("textures/patches/" + p.diffuse()).isFile());
        assertTrue(GLSphereRenderer.readPatches("earth").isEmpty());
    }
}
