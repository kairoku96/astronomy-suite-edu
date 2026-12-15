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
    void theHighlightsAreKeptOffWhite() {
        // A disc of one brightness: its highlights are that brightness, held at HIGHLIGHT.
        double L = 0.01, n = 1000;
        double c = Cinematic.AutoExposure.ceiling(n * L * L, n * L * L * L);
        assertEquals(Math.log(Cinematic.AutoExposure.HIGHLIGHT / L) / Math.log(2), c, 1e-9);
        // The eclipsed Moon's red disc with a sliver of sunlight 10 000 times brighter, on a
        // hundredth of it: the sliver sets the ceiling, near what it alone would.
        double red = 1e-4, sun = 1;
        double s2 = 9900 * red * red + 100 * sun * sun, s3 = 9900 * red * red * red + 100 * sun * sun * sun;
        double sliver = Math.log(Cinematic.AutoExposure.HIGHLIGHT / sun) / Math.log(2);
        assertEquals(sliver, Cinematic.AutoExposure.ceiling(s2, s3), 0.01);
        // Nothing metered: no ceiling. An exposure is held under it as far as it is metered.
        assertEquals(Double.POSITIVE_INFINITY, Cinematic.AutoExposure.ceiling(0, 0));
        assertEquals(3, Cinematic.AutoExposure.capped(10, 3, 1), 0);
        assertEquals(10, Cinematic.AutoExposure.capped(10, 3, 0), 0);
        assertEquals(2, Cinematic.AutoExposure.capped(2, 3, 1), 0);
    }

    @Test
    void lightTheClockChangesIsFollowedInTheScenesTime() {
        // Hours of eclipse in seconds of shot: a frame spans 500 s of the scene, far beyond the
        // camera's own second, so the exposure is where the meter says; with the clock still,
        // the shot's own time constant smooths it as before.
        Cinematic.AutoExposure fast = new Cinematic.AutoExposure(), still = new Cinematic.AutoExposure();
        fast.adapt(14, 0, 0); still.adapt(14, 0, 0);
        assertEquals(2, fast.adapt(2, 1 / 30.0, 0.6, 500), 1e-9);
        assertEquals(14 - 12 * (1 - Math.exp(-1 / 30.0 / 0.6)), still.adapt(2, 1 / 30.0, 0.6, 0), 1e-9);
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
    @Test
    void aFromKeyPutsTheEyeAboveTheOtherBodyWithTheTargetAtItsRise() {
        // Earthrise: the eye 110 km above the Moon, Earth standing 4° over the lunar horizon.
        Cinematic.Script s = Cinematic.parse("""
                start 2025-01-01
                at 0  target Earth from Moon alt 110 km rise 4
                at 6  date +1h
                """, "x");
        Cinematic.Pose p = s.poseAt(3, STILL);
        double[] eye = p.eye(), moon = {3.844e8, 0, 0};
        double R = 1.7374e6, h = 110e3;
        double ex = eye[0] - moon[0], ey = eye[1] - moon[1], ez = eye[2] - moon[2];
        double r = Math.sqrt(ex * ex + ey * ey + ez * ez);
        assertEquals(R + h, r, 1);                                         // 110 km up
        // The Earth's elevation above the local horizontal plus the horizon's dip is the rise.
        double gx = -eye[0], gy = -eye[1], gz = -eye[2], gn = Math.sqrt(gx * gx + gy * gy + gz * gz);
        double elev = Math.toDegrees(Math.asin((gx * ex + gy * ey + gz * ez) / (gn * r)));
        double dip = Math.toDegrees(Math.acos(R / (R + h)));
        assertEquals(4, elev + dip, 1e-6);
        // The camera looks at Earth: the eye lies along (yaw, pitch) from it at the pose's distance.
        assertEquals(Math.sqrt(eye[0] * eye[0] + eye[1] * eye[1] + eye[2] * eye[2]), p.dist, 1e-3);
        // The Moon is below the view's centre: "down" on screen points toward it.
        double yr = Math.toRadians(p.yaw), pr = Math.toRadians(p.pitch);
        double[] down = {Math.sin(yr) * Math.cos(pr), Math.cos(yr) * Math.cos(pr), -Math.sin(pr)};
        assertTrue(-(down[0] * ex + down[1] * ey + down[2] * ez) > 0.3 * r);
        // Without rise, the eye is over the point facing Earth.
        Cinematic.Pose q = Cinematic.parse("start 2025-01-01\nat 0 target Earth from Moon alt 1 R", "y").poseAt(0, STILL);
        assertEquals(3.844e8 - 2 * R, q.eye()[0], 1);
        assertThrows(IllegalArgumentException.class, () -> Cinematic.parse(
                "start 2025-01-01\nat 0 target Earth from Moon alt 1 R span 3 R", "z"));
        assertThrows(IllegalArgumentException.class, () -> Cinematic.parse(
                "start 2025-01-01\nat 0 target Earth from Moon", "z"));             // no alt
    }

    /** Earth at the origin, the Moon along x, the Sun square to that line (the Moon at quarter). */
    private static final Cinematic.Bodies QUARTER = new Cinematic.Bodies() {
        @Override public double[] position(String n) {
            return n.equalsIgnoreCase("Moon") ? new double[]{3.844e8, 0, 0}
                    : n.equalsIgnoreCase("Sun") ? new double[]{0, 1.496e11, 0} : new double[]{0, 0, 0};
        }
        @Override public double radius(String n) { return n.equalsIgnoreCase("Moon") ? 1.7374e6 : 6.371e6; }
        @Override public double sunAzimuth(String n) { return 90; }
    };

    @Test
    void towardSunLevelsTheHorizonAndSunPlusLowersTheSun() {
        double R = 1.7374e6, h = 110e3, dip = Math.toDegrees(Math.acos(R / (R + h)));
        double[] moon = QUARTER.position("Moon"), sun = QUARTER.position("Sun");
        double[] elev = new double[3];
        String[] toward = {"sun", "sun+75", "sun-75"};
        for (int j = 0; j < 3; j++) {
            Cinematic.Pose p = Cinematic.parse("start 2025-01-01\nat 0 target Earth from Moon alt 110 km rise 3 toward "
                    + toward[j], "x").poseAt(0, QUARTER);
            double[] eye = p.eye();
            double nx = eye[0] - moon[0], ny = eye[1] - moon[1], nz = eye[2] - moon[2];
            double n = Math.sqrt(nx * nx + ny * ny + nz * nz);
            assertEquals(R + h, n, 1);
            // Earth still stands at its rise over the horizon.
            double gx = -eye[0], gy = -eye[1], gz = -eye[2], g = Math.sqrt(gx * gx + gy * gy + gz * gz);
            assertEquals(3, Math.toDegrees(Math.asin((gx * nx + gy * ny + gz * nz) / (g * n))) + dip, 1e-6);
            // The Sun's elevation at the eye.
            double qx = sun[0] - eye[0], qy = sun[1] - eye[1], qz = sun[2] - eye[2], q = Math.sqrt(qx * qx + qy * qy + qz * qz);
            elev[j] = Math.toDegrees(Math.asin((qx * nx + qy * ny + qz * nz) / (q * n)));
            // Rolled, the Moon's centre lies straight down the picture: the horizon is level.
            double[] sc = Cinematic.screenAxes(p.yaw, p.pitch);
            double cx = -nx, cy = -ny, cz = -nz;
            double xr = cx * sc[0] + cy * sc[1] + cz * sc[2], xd = cx * sc[3] + cy * sc[4] + cz * sc[5];
            double cr = Math.cos(Math.toRadians(p.roll)), sr = Math.sin(Math.toRadians(p.roll));
            assertEquals(0, xr * cr + xd * sr, 1e-6 * n);
            assertTrue(-xr * sr + xd * cr > 0.3 * n);
        }
        // "toward sun": the eye is on the line from the target's direction toward the Sun, so the
        // Sun stands at 90° − dip + rise; turned 75° about the line to Earth, at asin(cos 75° · that).
        double top = 90 - dip + 3;
        assertEquals(top, elev[0], 0.2);
        assertEquals(Math.toDegrees(Math.asin(Math.cos(Math.toRadians(75)) * Math.sin(Math.toRadians(top)))), elev[1], 0.2);
        assertEquals(elev[1], elev[2], 0.2);
        assertThrows(IllegalArgumentException.class, () -> Cinematic.parse(
                "start 2025-01-01\nat 0 target Earth from Moon alt 110 km rise 3 toward sunset", "z"));
    }

    @Test
    void aLensChangeAtAFixedSpanIsADollyZoom() {
        Cinematic.Script s = Cinematic.parse("""
                start 2025-01-01
                at 0  target Earth span 3 R
                at 4  fov 5
                at 8  lens 50mm
                """, "x");
        double span = 3 * 6.371e6;
        for (double t = 0; t <= 8; t += 0.5) {
            Cinematic.Pose p = s.poseAt(t, STILL);
            assertEquals(span, p.span, 1e-6 * span);                       // the framing holds
            assertEquals(span / (2 * Math.tan(Math.toRadians(p.fov) / 2)), p.dist, 1e-6 * p.dist);   // the eye moves
        }
        assertEquals(Cinematic.DEFAULT_FOV, s.poseAt(0, STILL).fov, 1e-9);
        assertEquals(1.6, s.poseAt(0, STILL).focalK(), 0);
        assertEquals(5, s.poseAt(4, STILL).fov, 1e-9);
        assertEquals(Math.toDegrees(2 * Math.atan(12 / 50.0)), s.poseAt(8, STILL).fov, 1e-9);
    }

    @Test
    void aRecordedKeyPlaysBackAsTheViewItWasTakenFrom() {
        String line = Cinematic.keyLine(0, "Moon", 4.2 * 1.7374e6, 1.7374e6, 70.25, 0, 81.5,
                Cinematic.absoluteClock("2025-10-01T09:00:00Z"), -1.25, 20);
        Cinematic.Script s = Cinematic.parse(Cinematic.header("test") + line + "\n", "x");
        Cinematic.Key k = s.keys.get(0);
        assertEquals("Moon", k.target);
        assertEquals(4.2, k.span, 1e-9);
        assertEquals("r", k.spanUnit);
        assertTrue(k.yawFromSun);
        assertEquals(70.3, k.yaw, 1e-9);                                   // to a tenth of a degree
        assertEquals(81.5, k.pitch, 1e-9);
        assertEquals(Cinematic.absoluteClock("2025-10-01T09:00:00Z"), k.clock, 1e-6);
        assertEquals(-1.3, k.ev, 1e-9);
        assertEquals(20, k.fov, 1e-9);
        assertEquals("2025-10-01T09:00:00Z", Cinematic.isoDate(k.clock));
        // The app's own lens isn't written; a span too wide for radii goes in AU.
        assertFalse(Cinematic.keyLine(0, "Sun", 3 * Astro.AU_M, 6.957e8, Double.NaN, 12, 30, 0, 0,
                Cinematic.DEFAULT_FOV).contains("fov"));
        assertTrue(Cinematic.keyLine(0, "Sun", 3 * Astro.AU_M, 6.957e8, Double.NaN, 12, 30, 0, 0,
                Cinematic.DEFAULT_FOV).contains("span 3 AU yaw 12"));
    }
}
