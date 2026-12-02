import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** Sunlight refracted into Earth's shadow ({@link UmbraLight}). */
class UmbraLightTest {

    private static final double MOON_KM = 384_400, SUN = 0.00465;

    @Test
    void grazingRefractionIsTwiceTheHorizontalRefraction() {
        // Astronomical refraction at the horizon is about 34′; a grazing ray crosses the air twice.
        double arcmin = Math.toDegrees(UmbraLight.deflection(0)) * 60;
        assertEquals(68, arcmin, 4);
        assertEquals(UmbraLight.deflection(0) / Math.E, UmbraLight.deflection(UmbraLight.H_DENSITY_KM), 1e-4);
    }

    @Test
    void theUmbraIsDarkAndRedAndItsCentreIsDarkest() {
        UmbraLight.Table t = UmbraLight.earth(MOON_KM, SUN);
        double[] c = new double[3], e = new double[3];
        t.at(0, c);
        // Mid-totality the Moon gets about 10⁻⁵ … 10⁻⁴ of full sunlight (Danjon L ≈ 1 … 3).
        double lum = 0.2126 * c[0] + 0.7152 * c[1] + 0.0722 * c[2];
        assertTrue(lum > 1e-6 && lum < 1e-4, "centre " + lum);
        assertTrue(c[0] > 3 * c[1] && c[1] > 10 * c[2], "red, not white");
        double prev = 0;
        for (double rho = 0; rho <= 0.7; rho += 0.05) {       // brighter toward the edge
            t.at(rho, e);
            assertTrue(e[1] > prev, "at " + rho);
            prev = e[1];
        }
    }

    @Test
    void theShadowsEdgeIsWhereTheGeometrySaysAndBluerThanItsCore() {
        UmbraLight.Table t = UmbraLight.earth(MOON_KM, SUN);
        // The geometric umbra at the Moon's distance: R − D (α_sun − R / D_sun) ≈ 0.73 R.
        double edge = 1 - MOON_KM * (SUN - 6371.0 / 1.496e8) / 6371;
        double[] in = new double[3], fringe = new double[3], out = new double[3];
        t.at(edge - 0.25, in);
        t.at(edge - 0.02, fringe);
        t.at(edge + 0.08, out);
        assertTrue(out[1] > 5 * fringe[1], "the penumbra's refracted light is far brighter");
        assertTrue(in[0] > 3 * in[2], "the core is red");
        // Light reaching the edge crossed the air above the troposphere, through the ozone layer,
        // whose Chappuis band absorbs red and green: the fringe is bluer than sunlight itself.
        assertTrue(fringe[2] > fringe[0], "fringe r " + fringe[0] + " b " + fringe[2]);
    }

    @Test
    void tablesAreSharedAndCheap() {
        UmbraLight.Table a = UmbraLight.earth(MOON_KM, SUN), b = UmbraLight.earth(MOON_KM * 1.0004, SUN * 1.002);
        assertSame(a, b);                                       // within the rounding: the same table
        assertNotSame(a, UmbraLight.earth(MOON_KM * 1.01, SUN));
    }
}
