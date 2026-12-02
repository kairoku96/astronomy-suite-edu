import org.junit.jupiter.api.Test;

import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;

import static org.junit.jupiter.api.Assertions.*;

/** Cinematic scripts: parsing, the keyframe curves, auto exposure and frame averaging. */
class CinematicTest {

    /** Bodies standing still: Earth at the origin, the Moon 384 400 km along +x, the Sun along −y. */
    private static final Cinematic.Bodies STILL = new Cinematic.Bodies() {
        @Override public double[] position(String n) {
            return n.equalsIgnoreCase("Moon") ? new double[]{3.844e8, 0, 0} : new double[]{0, 0, 0};
        }
        @Override public double radius(String n) { return n.equalsIgnoreCase("Moon") ? 1.7374e6 : 6.371e6; }
        @Override public double sunAzimuth(String n) { return -90; }
    };

    @Test
    void aScriptFillsEachKeyFromTheOneBefore() {
        Cinematic.Script s = Cinematic.parse("""
                size 1280 720   # a comment
                fps 24
                supersample 2
                motionblur 0.5 3
                start 2025-09-07T16:00Z
                at 0    target Earth span 3 R yaw 10 pitch 70 exposure auto+1
                at 0:05 span 500 km date +1h30m
                at 8s   target Moon exposure -2
                """, "test");
        assertEquals(1280, s.width);
        assertEquals(24, s.fps);
        assertEquals(2, s.supersample);
        assertEquals(3, s.samples);
        assertEquals(8 * 24 + 1, s.frames());
        Cinematic.Key k1 = s.keys.get(1), k2 = s.keys.get(2);
        assertEquals(5, k1.t);
        assertEquals("Earth", k1.target);
        assertEquals(10, k1.yaw);
        assertEquals(1, k1.auto);
        assertEquals(1, k1.ev);
        assertEquals(s.start + 5400, k1.clock, 1e-6);
        assertEquals(k1.clock, k2.clock, 0);              // a key without a date keeps the clock
        assertEquals(500, k2.span);
        assertEquals("km", k2.spanUnit);
        assertEquals(0, k2.auto);
        assertEquals(-2, k2.ev);
        assertTrue(s.usesAuto());
        assertEquals(java.time.Duration.between(java.time.Instant.parse("2000-01-01T12:00:00Z"),
                java.time.Instant.parse("2025-09-07T16:00:00Z")).getSeconds(), s.start, 1e-6);
    }

    @Test
    void badScriptsSayWhatIsWrong() {
        assertThrows(IllegalArgumentException.class, () -> Cinematic.parse("at 0 span 3 R", "x"));       // no target
        assertThrows(IllegalArgumentException.class, () -> Cinematic.parse("start 2025-01-01\n", "x"));  // no keys
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> Cinematic.parse(
                "start 2025-01-01\nat 0 target Earth span 3 R\nat 0 span 2 R", "x"));
        assertTrue(e.getMessage().startsWith("line 3"), e.getMessage());
        assertThrows(IllegalArgumentException.class, () -> Cinematic.parse(
                "start 2025-01-01\nat 0 target Earth span 3 R date +3x", "x"));
        assertThrows(IllegalArgumentException.class, () -> Cinematic.parse(
                "start 2025-01-01\nat 0 target Earth span 3 parsecs", "x"));
    }

    @Test
    void curvesNeverOvershootAKey() {
        double[] t = {0, 1, 2, 5, 6}, v = {0, 10, 10.5, -4, -4};
        for (boolean ease : new boolean[]{true, false})
            for (double x = 0; x <= 6; x += 0.001) {
                double y = Cinematic.track(t, v, x, ease);
                int k = Math.min(3, (int) Math.floor(x < 2 ? x : x < 5 ? 2 : 3));
                double lo = Math.min(v[k], v[k + 1]), hi = Math.max(v[k], v[k + 1]);
                assertTrue(y >= lo - 1e-9 && y <= hi + 1e-9, "at " + x + ": " + y);
            }
        for (int i = 0; i < t.length; i++) assertEquals(v[i], Cinematic.track(t, v, t[i], true), 1e-12);
    }

    @Test
    void aSteadyClockKeepsItsRateAndTheCameraEasesInAndOut() {
        double[] t = {0, 4, 10}, v = {0, 400, 1000};       // 100 units a second throughout
        for (double x = 0; x <= 10; x += 0.25) assertEquals(100 * x, Cinematic.track(t, v, x, false), 1e-9);
        double e = 1e-4;
        assertEquals(0, (Cinematic.track(t, v, e, true) - Cinematic.track(t, v, 0, true)) / e, 0.1);
        assertEquals(0, (Cinematic.track(t, v, 10, true) - Cinematic.track(t, v, 10 - e, true)) / e, 0.1);
        // Smooth: the slope is continuous across a key.
        double left = (Cinematic.track(t, v, 4, true) - Cinematic.track(t, v, 4 - e, true)) / e;
        double right = (Cinematic.track(t, v, 4 + e, true) - Cinematic.track(t, v, 4, true)) / e;
        assertEquals(left, right, 0.05 * Math.abs(left));
    }

    @Test
    void theCameraHoldsOnItsTargetAndZoomsGeometrically() {
        Cinematic.Script s = Cinematic.parse("""
                start 2025-01-01
                at 0  target Earth span 2 R
                at 4  span 200 R
                at 8  target Moon span 3 R
                """, "x");
        for (double x = 0; x <= 4; x += 0.5) {
            double[] v = s.viewAt(x, STILL);
            assertEquals(0, v[0], 1e-6);                     // locked on Earth while both keys say Earth
        }
        assertEquals(Math.sqrt(2 * 200) * 6.371e6, s.viewAt(2, STILL)[3], 1e-6 * 6.371e6 * 20);   // halfway in log
        double[] end = s.viewAt(8, STILL);
        assertEquals(3.844e8, end[0], 1);
        assertEquals(3 * 1.7374e6, end[3], 1);
    }

    @Test
    void aBearingFromTheSunTurnsTheShortWay() {
        Cinematic.Script s = Cinematic.parse("""
                start 2025-01-01
                at 0  target Earth span 2 R yaw sun+0
                at 4  yaw sun+170
                at 8  yaw sun-170
                """, "x");
        // Sun at azimuth −90°: sun+φ is yaw 180 − φ.
        assertEquals(180, s.yawAt(0, STILL), 1e-9);
        assertEquals(10, s.yawAt(4, STILL), 1e-9);
        assertEquals(-10, s.yawAt(8, STILL), 1e-9);          // 20° on through the back, not 340° round
    }

    @Test
    void autoExposureMetersTheLitPartAndAdaptsSmoothly() {
        // A disc at the key: 0 EV however much of the frame is dark.
        double L = Cinematic.AutoExposure.KEY;
        for (int lit : new int[]{100, 10_000})
            assertEquals(0, Cinematic.AutoExposure.metered(lit * L, lit * L * L), 1e-9);
        // 2^-12 as bright: 12 stops more.
        double d = L / 4096;
        assertEquals(12, Cinematic.AutoExposure.metered(500 * d, 500 * d * d), 1e-9);
        assertTrue(Double.isNaN(Cinematic.AutoExposure.metered(0, 0)));
        Cinematic.AutoExposure ae = new Cinematic.AutoExposure();
        assertEquals(0, ae.adapt(Double.NaN, 1, 1), 0);        // nothing metered yet
        assertEquals(4, ae.adapt(4, 1 / 30.0, 0.5), 0);        // the first reading is taken at once
        double prev = 4;
        for (int f = 1; f <= 60; f++) {
            double ev = ae.adapt(10, 1 / 30.0, 0.5);
            assertTrue(ev > prev && ev < 10);
            prev = ev;
        }
        assertEquals(10 - 6 * Math.exp(-2 / 0.5), prev, 1e-9);   // after 2 s, 4 time constants
    }

    @Test
    void framesAverageInLinearLight() {
        // One frame through the accumulator comes back unchanged.
        BufferedImage img = new BufferedImage(4, 2, BufferedImage.TYPE_INT_RGB);
        int[] px = ((DataBufferInt) img.getRaster().getDataBuffer()).getData();
        for (int i = 0; i < px.length; i++) px[i] = (i * 37 % 256) << 16 | (i * 91 % 256) << 8 | (255 - i * 13);
        Cinematic.Accum a = new Cinematic.Accum(4, 2, 1);
        a.add(px, 4);
        int[] back = ((DataBufferInt) a.image().getRaster().getDataBuffer()).getData();
        assertArrayEquals(px, back);
        // A 2×2 block of black and white averages to half the light: code 188, not 128.
        int[] bw = {0xFFFFFF, 0, 0, 0xFFFFFF};
        Cinematic.Accum s = new Cinematic.Accum(1, 1, 2);
        s.add(bw, 2);
        assertEquals(188, s.image().getRGB(0, 0) & 0xFF, 1);
    }

    @Test
    void subFramesSpreadOverTheOpenShutter() {
        Cinematic.Script s = Cinematic.parse("fps 10\nmotionblur 0.5 4\nstart 2025-01-01\nat 0 target Earth span 2 R\nat 2 span 3 R", "x");
        double[] ts = Cinematic.subFrameTimes(s, 10);         // frame at t = 1 s; shutter open 0.05 s
        assertArrayEquals(new double[]{0.98125, 0.99375, 1.00625, 1.01875}, ts, 1e-12);
        assertEquals(0, Cinematic.subFrameTimes(s, 0)[0], 0);   // kept inside the shot
    }
}
