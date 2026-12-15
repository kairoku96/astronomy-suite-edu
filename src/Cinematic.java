import java.awt.image.BufferedImage;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Cinematic shots: a script of camera keyframes, played back at a fixed frame rate and written
 * to image files (see {@code SolarSystemSimulation.renderCinematic}). Frames depend only on the
 * script, never on how long a frame took to draw, so a render is the same every time.
 *
 * <p>A script is plain text, one setting or keyframe per line ({@code #} starts a comment):</p>
 * <pre>
 * size 1920 1080          # output pixels
 * fps 30
 * supersample 2           # draw at 2× and average down (in linear light)
 * motionblur 0.5 4        # shutter open for half of each frame, 4 sub-frames averaged
 * start 2025-09-07T16:00Z # the clock at the first key, UTC
 * labels off              # (default off; likewise "orbits")
 * adapt 0.5               # auto exposure: eye-adaptation time constant, seconds
 * sky eye                 # the stars as a dark-adapted eye sees them (default), or "camera":
 *                         # at the bodies' exposure, so a shot of a sunlit planet shows none
 * aperture 9 f/11 curve 0.3  # under "sky camera", the iris whose diffraction puts rays round
 *                         # the Sun: blades, f-number and how curved the blades are, 0 (straight:
 *                         # thin spikes) to 1 (a circle: none). Default 9 at f/11, curve 0.3:
 *                         # 18 soft rays, as in photographs from the ISS. "aperture round": none
 *
 * at 0   target Earth span 3 R yaw 20 pitch 70 exposure 0
 * at 6   span 1.5 R yaw 60
 * at 12  target Moon span 4 R date +2h exposure auto
 * </pre>
 * <p>{@code at} gives a key's time in the shot (seconds, or m:ss). Its fields are the camera's
 * target body; {@code span}, the height of the view at the target (in {@code km}, {@code AU} or
 * {@code R}, the target's radii); {@code yaw} and {@code pitch} in degrees as the app uses them
 * (pitch 0 looks straight down on the ecliptic, 90 lies in it), or yaw as {@code sun+φ}, the
 * camera's bearing φ round from the Sun as seen from the target (0 shows it full, 90 half lit,
 * 180 lit from behind), which follows the target round its orbit; {@code date}, the clock
 * (UTC, or {@code +3h} / {@code -2d} … from {@code start}); and {@code exposure}, either a
 * fixed value in stops (EV, 0 = the app's own look) or {@code auto}, metered from the scene,
 * optionally with a bias such as {@code auto+1}; and {@code fov}, the lens's vertical field of
 * view in degrees (default 34.7, the app's own lens), or {@code lens} and a focal length in mm on
 * a full-frame camera (24 mm tall). A key that keeps its span and changes its field of view moves
 * the eye to hold the framing, so the depth between things changes as with a real dolly zoom.
 * A field a key leaves out keeps the previous key's value. The first key needs a target and a
 * span (or a {@code from}).</p>
 *
 * <p>{@code from <body> alt <h> [rise <deg>]} puts the eye {@code h} (km, AU or R, that body's
 * radii) above another body, looking at the target, in place of span, yaw and pitch. Without
 * {@code rise} the eye is over the point facing the target, so that body is behind the camera;
 * with it, the eye moves round until the target stands {@code rise} degrees above that body's
 * horizon (the dip of the horizon at that height included) and the horizon lies across the
 * bottom of the view — Earthrise from lunar orbit is
 * {@code at 0 target Earth from Moon alt 110 km rise 4}. {@code toward sun} moves the eye over
 * the body's sunlit side instead (the ground below in daylight) and rolls the picture to keep
 * the horizon along the bottom; {@code toward sun+<deg>} turns that side the given angle about
 * the line to the target, lowering the Sun at the eye toward the terminator for long shadows
 * ({@code sun+90} puts the eye on it when the Sun is square to that line); {@code toward <deg>}
 * moves it that far round from the view's
 * "down". A key with span, yaw or pitch leaves the body; between the two kinds the camera eases
 * as between any keys. {@code roll <deg>} banks an ordinary key's picture about the view axis.</p>
 *
 * <p>Between keys every channel follows a monotone cubic (Fritsch–Butland tangents): smooth,
 * and never overshooting a key, so the camera doesn't swing past where it was told to stop. The
 * camera eases out of its first key and into its last; the clock doesn't, so a clock running at
 * a steady rate keeps that rate. The target's path is drawn between the keys' bodies as they
 * stand at each frame's time, so a camera told to hold on a moving planet stays on it.</p>
 */
final class Cinematic {
    private Cinematic() { }

    /** J2000.0, the sim's time origin (treated as UTC, as the app does). */
    static final Instant J2000 = LocalDateTime.of(2000, 1, 1, 12, 0).toInstant(ZoneOffset.UTC);

    // ------------------------------------------------------------------------------- script

    /** One keyframe. Fields left out in the script are filled from the previous key. */
    static final class Key {
        int line;               // where it is in the script, for messages
        double t;
        String target;
        double span = Double.NaN;
        String spanUnit;
        double yaw = Double.NaN, pitch = Double.NaN;
        boolean yawFromSun;     // yaw is the camera's bearing from the Sun's direction (sun+φ)
        String date;            // as written: absolute, or relative to the script's start
        double clock;           // sim seconds after J2000, resolved from date
        double ev = Double.NaN; // stops
        double auto = Double.NaN;   // 1 = metered (plus ev), 0 = fixed ev
        double fov = Double.NaN;    // vertical field of view, degrees
        String from;            // the eye is over this body (span, yaw and pitch then unused)
        double alt = Double.NaN;    // ... this high above it
        String altUnit;
        double rise = Double.NaN;   // ... with the target this far above its horizon (deg), or NaN
        String toward;          // ... the eye over that body's side toward this: "sun", or degrees round the view
        double roll = Double.NaN;   // the picture turned about the view axis (deg)
        boolean orbitFields;    // the key itself gives span, yaw or pitch
    }

    /** The app's own lens: 34.7° tall (focal length 1.6 view heights). */
    static final double DEFAULT_FOV = Math.toDegrees(2 * Math.atan(0.5 / 1.6));

    /** Where the camera is at one instant: the point it looks at, from where, and through what lens. */
    static final class Pose {
        /** The target (world metres): the eye looks at it from {@link #dist} along (yaw, pitch). */
        double x, y, z;
        /** Degrees, as the app uses them: pitch 0 looks down on the ecliptic, 90 lies in it. */
        double yaw, pitch;
        /** Degrees the picture is turned about the view axis (counter-clockwise on screen). */
        double roll;
        /** Eye to target (m), and the height of the view at the target (m). */
        double dist, span;
        /** Vertical field of view (deg). */
        double fov;

        /** Focal length in view heights. */
        double focalK() {
            if (Math.abs(fov - DEFAULT_FOV) < 1e-9) return 1.6;    // exactly the app's own lens
            return 0.5 / Math.tan(Math.toRadians(fov) / 2);
        }

        /** The eye (world metres). */
        double[] eye() {
            double y = Math.toRadians(yaw), p = Math.toRadians(pitch);
            return new double[]{x + dist * Math.sin(y) * Math.sin(p), this.y + dist * Math.cos(y) * Math.sin(p),
                    z + dist * Math.cos(p)};
        }
    }

    /** A parsed script. */
    static final class Script {
        String name = "shot";
        /** The script's text, as parsed. */
        String source = "";
        int width = 1920, height = 1080;
        double fps = 30;
        int supersample = 1;
        double shutter = 0;     // fraction of a frame the shutter is open
        int samples = 1;        // sub-frames averaged over the open shutter
        boolean labels = false, orbits = false;
        String video = "auto";  // write an MP4 with ffmpeg: auto (if found), on, off
        double adapt = 0.5;     // auto-exposure time constant (s)
        boolean skyCamera = false;   // sky at the frame's exposure (camera) or as the eye sees it
        int apertureBlades = 9;      // the camera's iris: its blades (0: none), for its diffraction rays
        double apertureF = 11;       // its f-number
        double apertureCurve = 0.3;  // and how curved its blades are (0: straight, thin spikes; 1: a circle)
        double start = Double.NaN;
        final List<Key> keys = new ArrayList<>();

        double duration() { return keys.get(keys.size() - 1).t; }

        /** Frames in the shot: one at t = 0 and one every 1/fps up to and including its end. */
        int frames() { return (int) Math.floor(duration() * fps + 1e-6) + 1; }

        boolean usesAuto() {
            for (Key k : keys) if (k.auto > 0) return true;
            return false;
        }

        // Per-channel samples, filled by resolve().
        private double[] ts, clock, pitch, ev, auto;

        /** The clock (sim seconds after J2000) at shot time t. */
        double clockAt(double t) { return track(ts, clock, t, false); }

        /** Yaw (deg) at shot time t; see {@link #poseAt}. */
        double yawAt(double t, Bodies b) { return poseAt(t, b).yaw; }

        double pitchAt(double t, Bodies b) { return poseAt(t, b).pitch; }

        /** Exposure offset (stops) and the weight of the metered exposure (0 … 1) at time t. */
        double evAt(double t) { return track(ts, ev, t, true); }

        double autoAt(double t) { return Math.max(0, Math.min(1, track(ts, auto, t, true))); }

        /**
         * The camera's target point (world metres) and view height (metres) at shot time t, the
         * clock having been set to {@link #clockAt}(t).
         */
        double[] viewAt(double t, Bodies b) {
            Pose p = poseAt(t, b);
            return new double[]{p.x, p.y, p.z, p.span};
        }

        /**
         * The camera at shot time t, the clock having been set to {@link #clockAt}(t). Each key
         * is first resolved for the bodies as they stand now — a {@code sun+φ} bearing to a yaw,
         * a {@code from} eye to the yaw, pitch and span it implies — so a camera told to hold a
         * view of moving bodies keeps it. Then every channel follows its curve: the target point,
         * yaw (the short way round), pitch, the span and the lens's tan(fov/2) in log scale.
         */
        Pose poseAt(double t, Bodies b) {
            int n = keys.size();
            double[] px = new double[n], py = new double[n], pz = new double[n];
            double[] y = new double[n], p = new double[n], ls = new double[n], lf = new double[n], ro = new double[n];
            for (int i = 0; i < n; i++) {
                Key k = keys.get(i);
                double[] q = b.position(k.target);
                px[i] = q[0]; py[i] = q[1]; pz[i] = q[2];
                double tanH = Math.tan(Math.toRadians(k.fov) / 2);
                lf[i] = Math.log(tanH);
                if (k.from != null) {
                    double[] v = fromView(k, q, b);              // {yaw, pitch, eye distance, roll}
                    y[i] = v[0]; p[i] = v[1];
                    ls[i] = Math.log(2 * v[2] * tanH);
                    ro[i] = v[3];
                } else {
                    y[i] = Double.isNaN(k.yaw) ? y[i - 1]
                            : k.yawFromSun ? 90 - b.sunAzimuth(k.target) - k.yaw : k.yaw;
                    p[i] = Double.isNaN(k.pitch) ? p[i - 1] : k.pitch;
                    ls[i] = Double.isNaN(k.span) ? ls[i - 1] : Math.log(spanMetres(k, b));
                    ro[i] = Double.isNaN(k.roll) ? (i > 0 ? ro[i - 1] : 0) : k.roll;
                }
                if (i > 0) y[i] -= 360 * Math.rint((y[i] - y[i - 1]) / 360);
                if (i > 0) ro[i] -= 360 * Math.rint((ro[i] - ro[i - 1]) / 360);
            }
            Pose o = new Pose();
            o.x = track(ts, px, t, true); o.y = track(ts, py, t, true); o.z = track(ts, pz, t, true);
            o.yaw = track(ts, y, t, true);
            o.pitch = Math.max(0, Math.min(180, track(ts, p, t, true)));
            o.roll = track(ts, ro, t, true);
            o.span = Math.exp(track(ts, ls, t, true));
            double tanH = Math.exp(track(ts, lf, t, true));
            o.fov = Math.toDegrees(2 * Math.atan(tanH));
            o.dist = o.span / (2 * tanH);
            return o;
        }

        private void resolve() {
            int n = keys.size();
            ts = new double[n]; clock = new double[n]; pitch = new double[n];
            ev = new double[n]; auto = new double[n];
            for (int i = 0; i < n; i++) {
                Key k = keys.get(i);
                ts[i] = k.t; clock[i] = k.clock; pitch[i] = k.pitch;
                ev[i] = k.ev; auto[i] = k.auto;
            }
        }
    }

    /**
     * A {@code from} key's camera, for the bodies as they stand: {yaw°, pitch°, eye-to-target
     * distance m}. The eye is {@code alt} above the body, over the point facing the target; with
     * {@code rise}, swung from there in the plane of the target's direction and the view's
     * vertical until the target stands that far above the visible horizon, seen from the eye
     * itself (so the target's own parallax is included).
     */
    static double[] fromView(Key k, double[] target, Bodies b) {
        double[] f = b.position(k.from);
        double R = b.radius(k.from);
        double h = switch (k.altUnit) {
            case "km" -> k.alt * 1e3;
            case "au" -> k.alt * Astro.AU_M;
            default -> k.alt * R;
        };
        double rh = R + h;
        double[] u = unit(target[0] - f[0], target[1] - f[1], target[2] - f[2]);
        double[] e = u.clone();
        if (!Double.isNaN(k.rise)) {
            // Which way from the line to the target the eye is moved — the body's horizon then
            // lies that way on screen, and the picture is rolled to put it along the bottom: by
            // default the view's own "down" (no roll), with "toward sun" the body's sunlit side
            // (the ground under the eye in daylight), or a number of degrees round from "down".
            double[] w = awayFrom(k, u, f, b);
            double dip = Math.acos(R / rh);
            double th = Math.PI / 2 + dip - Math.toRadians(k.rise);
            for (int it = 0; it < 6; it++) {
                double c = Math.cos(th), s = Math.sin(th);
                e = new double[]{c * u[0] - s * w[0], c * u[1] - s * w[1], c * u[2] - s * w[2]};
                double[] g = unit(target[0] - f[0] - rh * e[0], target[1] - f[1] - rh * e[1], target[2] - f[2] - rh * e[2]);
                double elev = Math.asin(Math.max(-1, Math.min(1, g[0] * e[0] + g[1] * e[1] + g[2] * e[2])));
                double err = elev + dip - Math.toRadians(k.rise);   // > 0: the target stands too high
                th += err;
                if (Math.abs(err) < 1e-10) break;
            }
            double c = Math.cos(th), s = Math.sin(th);
            e = new double[]{c * u[0] - s * w[0], c * u[1] - s * w[1], c * u[2] - s * w[2]};
        }
        double ex = f[0] + rh * e[0], ey = f[1] + rh * e[1], ez = f[2] + rh * e[2];
        double vx = ex - target[0], vy = ey - target[1], vz = ez - target[2];
        double d = Math.sqrt(vx * vx + vy * vy + vz * vz);
        double yaw = Math.toDegrees(Math.atan2(vx, vy));
        double pitch = Math.toDegrees(Math.acos(Math.max(-1, Math.min(1, vz / d))));
        // The roll that brings the body's centre straight below the view's centre.
        double roll = 0;
        if (!Double.isNaN(k.rise) && k.toward != null) {
            double[] sc = screenAxes(yaw, pitch);                  // {right, down} in world axes
            double cx = f[0] - ex, cy = f[1] - ey, cz = f[2] - ez;
            double xr = cx * sc[0] + cy * sc[1] + cz * sc[2], xd = cx * sc[3] + cy * sc[4] + cz * sc[5];
            roll = -Math.toDegrees(Math.atan2(xr, xd));          // turns (xr, xd) onto (0, +): see the app's roll
        }
        return new double[]{yaw, pitch, d, roll};
    }

    /** The view's screen axes {right, down} (world, unit) for a camera at (yaw, pitch) degrees, no roll. */
    static double[] screenAxes(double yawDeg, double pitchDeg) {
        double cy = Math.cos(Math.toRadians(yawDeg)), sy = Math.sin(Math.toRadians(yawDeg));
        double cp = Math.cos(Math.toRadians(pitchDeg)), sp = Math.sin(Math.toRadians(pitchDeg));
        return new double[]{-cy, sy, 0, sy * cp, cy * cp, -sp};
    }

    /**
     * The direction (world, unit, perpendicular to u) the eye is moved away from: the body's
     * horizon goes this way. u is the body-to-target direction.
     */
    private static double[] awayFrom(Key k, double[] u, double[] f, Bodies b) {
        double yaw = Math.toDegrees(Math.atan2(-u[0], -u[1]));
        double pitch = Math.toDegrees(Math.acos(Math.max(-1, Math.min(1, -u[2]))));
        double[] sc = screenAxes(yaw, pitch);
        double[] right = {sc[0], sc[1], sc[2]}, down = {sc[3], sc[4], sc[5]};
        if (Math.hypot(u[0], u[1]) < 1e-6) down = new double[]{0, 1, 0};
        double[] w;
        if (k.toward == null) {
            w = down;
        } else if (k.toward.startsWith("sun")) {
            double[] sun = b.position("Sun");
            double[] q = unit(sun[0] - f[0], sun[1] - f[1], sun[2] - f[2]);
            double qu = q[0] * u[0] + q[1] * u[1] + q[2] * u[2];
            double[] perp = {q[0] - qu * u[0], q[1] - qu * u[1], q[2] - qu * u[2]};
            double pn = Math.sqrt(perp[0] * perp[0] + perp[1] * perp[1] + perp[2] * perp[2]);
            if (pn < 1e-9) return down;                               // the Sun straight behind the target
            w = new double[]{-perp[0] / pn, -perp[1] / pn, -perp[2] / pn};   // the eye moves sunward
            if (k.toward.length() > 3) {
                // "sun+deg": turned that far about the line to the target, toward the screen's
                // right (w × u is "right" when w is "down"); the Sun then stands lower at the eye.
                double a = Math.toRadians(Double.parseDouble(k.toward.substring(3)));
                double[] r = {w[1] * u[2] - w[2] * u[1], w[2] * u[0] - w[0] * u[2], w[0] * u[1] - w[1] * u[0]};
                w = new double[]{Math.cos(a) * w[0] + Math.sin(a) * r[0], Math.cos(a) * w[1] + Math.sin(a) * r[1],
                        Math.cos(a) * w[2] + Math.sin(a) * r[2]};
            }
        } else {
            double a = Math.toRadians(Double.parseDouble(k.toward));
            w = new double[]{Math.cos(a) * down[0] + Math.sin(a) * right[0], Math.cos(a) * down[1] + Math.sin(a) * right[1],
                    Math.cos(a) * down[2] + Math.sin(a) * right[2]};
        }
        double wu = w[0] * u[0] + w[1] * u[1] + w[2] * u[2];
        return unit(w[0] - wu * u[0], w[1] - wu * u[1], w[2] - wu * u[2]);
    }

    private static double[] unit(double x, double y, double z) {
        double n = Math.sqrt(x * x + y * y + z * z);
        return new double[]{x / n, y / n, z / n};
    }

    /** Where the bodies are, for the clock as it stands. */
    interface Bodies {
        /** World position (m) of the named body, or null if there is none by that name. */
        double[] position(String name);

        /** Its mean radius (m). */
        double radius(String name);

        /** Direction (deg, in the app's world x-y plane) from the body to the Sun. */
        double sunAzimuth(String name);
    }

    static double spanMetres(Key k, Bodies b) {
        return switch (k.spanUnit) {
            case "km" -> k.span * 1e3;
            case "au" -> k.span * Astro.AU_M;
            case "r" -> k.span * b.radius(k.target);
            default -> throw new IllegalStateException(k.spanUnit);
        };
    }

    /** Parse a script; {@code name} names the output when the script doesn't. */
    static Script parse(String text, String name) { return parse(text, name, Double.NaN); }

    /**
     * Parse a script whose clock starts at {@code start} (sim seconds after J2000) unless it gives
     * its own: a snippet played inside the app, as a lesson step's intro or a mission's shot of
     * an event, where {@code date +2m} counts from the moment it is played.
     */
    static Script parse(String text, String name, double start) {
        Script s = new Script();
        s.name = name;
        s.start = start;
        s.source = text;
        String[] lines = text.split("\r?\n");
        for (int ln = 0; ln < lines.length; ln++) {
            String line = lines[ln];
            int hash = line.indexOf('#');
            if (hash >= 0) line = line.substring(0, hash);
            line = line.trim();
            if (line.isEmpty()) continue;
            String[] w = line.split("\\s+");
            try {
                int before = s.keys.size();
                parseLine(s, w);
                if (s.keys.size() > before) s.keys.get(before).line = ln + 1;
            } catch (RuntimeException e) {
                throw new IllegalArgumentException("line " + (ln + 1) + ": " + e.getMessage(), e);
            }
        }
        finish(s);
        return s;
    }

    private static void parseLine(Script s, String[] w) {
        String cmd = w[0].toLowerCase(Locale.ROOT);
        switch (cmd) {
            case "name" -> s.name = arg(w, 1);
            case "size" -> { s.width = posInt(arg(w, 1)); s.height = posInt(arg(w, 2)); }
            case "fps" -> s.fps = positive(arg(w, 1));
            case "supersample" -> s.supersample = Math.min(4, posInt(arg(w, 1)));
            case "motionblur" -> {
                s.shutter = Double.parseDouble(arg(w, 1));
                if (s.shutter < 0 || s.shutter > 1) throw new IllegalArgumentException("shutter must be 0 … 1");
                s.samples = w.length > 2 ? posInt(w[2]) : 4;
                if (s.shutter == 0) s.samples = 1;
            }
            case "start" -> s.start = absoluteClock(arg(w, 1));
            case "labels" -> s.labels = onOff(arg(w, 1));
            case "orbits" -> s.orbits = onOff(arg(w, 1));
            case "video" -> {
                s.video = arg(w, 1).toLowerCase(Locale.ROOT);
                if (!s.video.matches("auto|on|off")) throw new IllegalArgumentException("video auto, on or off");
            }
            case "adapt" -> s.adapt = Double.parseDouble(arg(w, 1));
            case "sky" -> s.skyCamera = switch (arg(w, 1).toLowerCase(java.util.Locale.ROOT)) {
                case "camera" -> true;
                case "eye" -> false;
                default -> throw new IllegalArgumentException("sky is eye or camera, not " + arg(w, 1));
            };
            case "aperture" -> {
                if (arg(w, 1).equalsIgnoreCase("round")) { s.apertureBlades = 0; break; }
                s.apertureBlades = posInt(arg(w, 1));
                if (s.apertureBlades < 3) throw new IllegalArgumentException("aperture needs 3 or more blades, or round");
                for (int i = 2; i < w.length; i++) {
                    String f = w[i].toLowerCase(Locale.ROOT);
                    if (f.equals("curve")) {
                        s.apertureCurve = Double.parseDouble(arg(w, ++i));
                        if (s.apertureCurve < 0 || s.apertureCurve > 1) throw new IllegalArgumentException("aperture curve must be 0 … 1");
                    } else s.apertureF = positive(f.startsWith("f/") ? f.substring(2) : f);
                }
            }
            case "at" -> s.keys.add(parseKey(w));
            default -> throw new IllegalArgumentException("unknown setting '" + w[0] + "'");
        }
    }

    private static Key parseKey(String[] w) {
        Key k = new Key();
        k.t = shotTime(arg(w, 1));
        for (int i = 2; i < w.length; i++) {
            String f = w[i].toLowerCase(Locale.ROOT);
            switch (f) {
                case "target" -> k.target = arg(w, ++i);
                case "span" -> {
                    k.span = positive(arg(w, ++i));
                    k.spanUnit = arg(w, ++i).toLowerCase(Locale.ROOT);
                    if (!k.spanUnit.matches("km|au|r")) throw new IllegalArgumentException("span unit km, AU or R");
                }
                case "yaw" -> {
                    String y = arg(w, ++i).toLowerCase(Locale.ROOT);
                    k.yawFromSun = y.startsWith("sun");
                    k.yaw = k.yawFromSun ? (y.length() > 3 ? Double.parseDouble(y.substring(3)) : 0) : Double.parseDouble(y);
                }
                case "pitch" -> k.pitch = Double.parseDouble(arg(w, ++i));
                case "fov" -> {
                    k.fov = positive(arg(w, ++i));
                    if (k.fov >= 170) throw new IllegalArgumentException("fov under 170°");
                }
                case "lens" -> {
                    String m = arg(w, ++i).toLowerCase(Locale.ROOT);
                    double mm = positive(m.endsWith("mm") ? m.substring(0, m.length() - 2) : m);
                    k.fov = Math.toDegrees(2 * Math.atan(12 / mm));
                }
                case "from" -> k.from = arg(w, ++i);
                case "alt" -> {
                    k.alt = Double.parseDouble(arg(w, ++i));
                    if (!(k.alt >= 0)) throw new IllegalArgumentException("alt must be 0 or more");
                    k.altUnit = arg(w, ++i).toLowerCase(Locale.ROOT);
                    if (!k.altUnit.matches("km|au|r")) throw new IllegalArgumentException("alt unit km, AU or R");
                }
                case "rise" -> k.rise = Double.parseDouble(arg(w, ++i));
                case "toward" -> {
                    k.toward = arg(w, ++i).toLowerCase(Locale.ROOT);
                    // "sun", "sun+deg" / "sun-deg", or a number of degrees; anything else throws
                    Double.parseDouble(k.toward.startsWith("sun") ? (k.toward.length() > 3 ? k.toward.substring(3) : "0") : k.toward);
                }
                case "roll" -> k.roll = Double.parseDouble(arg(w, ++i));
                case "date" -> k.date = arg(w, ++i);
                case "exposure" -> {
                    String e = arg(w, ++i).toLowerCase(Locale.ROOT);
                    if (e.startsWith("auto")) {
                        k.auto = 1;
                        k.ev = e.length() > 4 ? Double.parseDouble(e.substring(4)) : 0;
                    } else {
                        k.auto = 0;
                        k.ev = Double.parseDouble(e);
                    }
                }
                default -> throw new IllegalArgumentException("unknown key field '" + w[i] + "'");
            }
        }
        k.orbitFields = !Double.isNaN(k.span) || !Double.isNaN(k.yaw) || !Double.isNaN(k.pitch);
        if (k.orbitFields && k.from != null)
            throw new IllegalArgumentException("a 'from' key sets the camera itself: no span, yaw or pitch");
        if (k.from != null && !Double.isNaN(k.roll))
            throw new IllegalArgumentException("a 'from' key sets its own roll (see toward)");
        return k;
    }

    /** Fill each key's missing fields from the one before and check the whole. */
    private static void finish(Script s) {
        if (s.keys.isEmpty()) throw new IllegalArgumentException("no keys ('at …' lines)");
        Key prev = null;
        for (Key k : s.keys) {
            try {
                fill(s, k, prev);
            } catch (RuntimeException e) {
                throw new IllegalArgumentException("line " + k.line + ": " + e.getMessage(), e);
            }
            prev = k;
        }
        if (s.keys.size() == 1 && s.keys.get(0).t != 0)
            throw new IllegalArgumentException("line " + s.keys.get(0).line + ": a single key must be at 0");
        s.resolve();
    }

    private static void fill(Script s, Key k, Key prev) {
        if (prev == null) {
            if (k.target == null || (Double.isNaN(k.span) && k.from == null))
                throw new IllegalArgumentException("the first key needs a target and a span (or a 'from')");
            if (k.from == null) {
                if (Double.isNaN(k.yaw)) k.yaw = 0;
                if (Double.isNaN(k.pitch)) k.pitch = 24;
                if (Double.isNaN(k.roll)) k.roll = 0;
            }
            if (Double.isNaN(k.ev)) { k.ev = 0; k.auto = 0; }
            if (Double.isNaN(k.fov)) k.fov = DEFAULT_FOV;
            if (k.date == null && Double.isNaN(s.start))
                throw new IllegalArgumentException("give a 'start' date or a date on the first key");
            if (Double.isNaN(s.start)) s.start = absoluteClock(k.date);
            k.clock = k.date == null ? s.start : clockOf(k.date, s.start);
        } else {
            if (k.t <= prev.t) throw new IllegalArgumentException("key at " + k.t + " s is not after " + prev.t + " s");
            if (k.target == null) k.target = prev.target;
            if (k.from == null && !k.orbitFields && prev.from != null) {   // still over the same body
                k.from = prev.from;
            }
            if (k.from == null) {
                // A field left out keeps the previous key's; after a 'from' key there is no
                // number to copy, so it is taken from that key's camera frame by frame (NaN here).
                if (Double.isNaN(k.span)) { k.span = prev.span; k.spanUnit = prev.spanUnit; }
                if (Double.isNaN(k.yaw)) { k.yaw = prev.yaw; k.yawFromSun = prev.yawFromSun; }
                if (Double.isNaN(k.pitch)) k.pitch = prev.pitch;
                if (Double.isNaN(k.roll)) k.roll = prev.roll;
            }
            if (Double.isNaN(k.ev)) { k.ev = prev.ev; k.auto = prev.auto; }
            if (Double.isNaN(k.fov)) k.fov = prev.fov;
            k.clock = k.date == null ? prev.clock : clockOf(k.date, s.start);
        }
        if (k.from == null && (!Double.isNaN(k.alt) || !Double.isNaN(k.rise) || k.toward != null))
            throw new IllegalArgumentException("alt, rise and toward go with 'from'");
        if (k.from != null) {
            if (k.from.equalsIgnoreCase(k.target)) throw new IllegalArgumentException("'from' the target itself");
            if (Double.isNaN(k.alt)) {
                if (prev == null || prev.from == null || !prev.from.equalsIgnoreCase(k.from))
                    throw new IllegalArgumentException("'from " + k.from + "' needs an alt");
                k.alt = prev.alt; k.altUnit = prev.altUnit;
            }
            boolean same = prev != null && prev.from != null && prev.from.equalsIgnoreCase(k.from);
            if (Double.isNaN(k.rise) && same) k.rise = prev.rise;
            if (k.toward == null && same) k.toward = prev.toward;
            if (k.toward != null && Double.isNaN(k.rise)) throw new IllegalArgumentException("toward goes with rise");
        }
    }

    /** Shot time: seconds ({@code 12}, {@code 12.5s}) or minutes and seconds ({@code 1:30}). */
    static double shotTime(String a) {
        String v = a.endsWith("s") ? a.substring(0, a.length() - 1) : a;
        int c = v.indexOf(':');
        double t = c >= 0 ? Integer.parseInt(v.substring(0, c)) * 60 + Double.parseDouble(v.substring(c + 1))
                          : Double.parseDouble(v);
        if (t < 0) throw new IllegalArgumentException("negative time " + a);
        return t;
    }

    /** A date: relative ({@code +3h}, {@code -1.5d}, {@code +1h45m}, {@code +20s}) or absolute UTC. */
    static double clockOf(String a, double start) {
        if (!(a.startsWith("+") || a.startsWith("-"))) return absoluteClock(a);
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(\\d+(?:\\.\\d*)?)([dhms])")
                .matcher(a.substring(1).toLowerCase(Locale.ROOT));
        double sec = 0;
        int end = 0;
        while (m.find()) {
            if (m.start() != end) break;
            double unit = switch (m.group(2)) { case "d" -> 86400; case "h" -> 3600; case "m" -> 60; default -> 1; };
            sec += Double.parseDouble(m.group(1)) * unit;
            end = m.end();
        }
        if (end == 0 || end != a.length() - 1)
            throw new IllegalArgumentException("relative date like +3h, -2d or +1h45m: " + a);
        return start + (a.charAt(0) == '-' ? -sec : sec);
    }

    /** Sim seconds after J2000 of a UTC date such as {@code 2025-09-07T18:11Z} or {@code 2025-09-07}. */
    static double absoluteClock(String a) {
        String v = a.trim();
        if (v.endsWith("Z") || v.endsWith("z")) v = v.substring(0, v.length() - 1);
        LocalDateTime dt = v.length() == 10 ? java.time.LocalDate.parse(v).atStartOfDay() : LocalDateTime.parse(v);
        Duration d = Duration.between(J2000, dt.toInstant(ZoneOffset.UTC));
        return d.getSeconds() + d.getNano() * 1e-9;
    }

    private static String arg(String[] w, int i) {
        if (i >= w.length) throw new IllegalArgumentException("'" + w[0] + "' is missing a value");
        return w[i];
    }

    private static int posInt(String a) {
        int v = Integer.parseInt(a);
        if (v <= 0) throw new IllegalArgumentException("must be positive: " + a);
        return v;
    }

    private static double positive(String a) {
        double v = Double.parseDouble(a);
        if (!(v > 0)) throw new IllegalArgumentException("must be positive: " + a);
        return v;
    }

    private static boolean onOff(String a) {
        return switch (a.toLowerCase(Locale.ROOT)) {
            case "on", "yes", "true" -> true;
            case "off", "no", "false" -> false;
            default -> throw new IllegalArgumentException("on or off: " + a);
        };
    }

    // ------------------------------------------------------------------------------- writing

    /** A UTC date as a script writes it, to the second: {@code 2025-09-07T18:11:05Z}. */
    static String isoDate(double clock) {
        LocalDateTime d = LocalDateTime.ofInstant(J2000.plusMillis(Math.round(clock * 1000)), ZoneOffset.UTC);
        return String.format(Locale.ROOT, "%04d-%02d-%02dT%02d:%02d:%02dZ", d.getYear(), d.getMonthValue(),
                d.getDayOfMonth(), d.getHour(), d.getMinute(), d.getSecond());
    }

    /** The settings that open a script recorded in the app (a 1080p render with motion blur). */
    static String header(String title) {
        return "# " + title + "\n"
                + "# Recorded in the app: each key is a view as it was on screen. Play it in the cinema,\n"
                + "# or render it with  -Dsss.cine=<this file>  (see Cinematic for the fields).\n\n"
                + "size 1920 1080\nfps 30\nsupersample 2\nmotionblur 0.5 4\n\n";
    }

    /**
     * One key, as the camera stands: looking at {@code target} (radius {@code radiusM}) with a
     * view {@code spanM} tall there, from bearing {@code sunBearing} round from its Sun direction
     * (NaN: write the absolute {@code yaw}), at {@code pitch}, on the clock, with an exposure in
     * stops and a field of view (written only when it isn't the app's own).
     */
    static String keyLine(double t, String target, double spanM, double radiusM, double sunBearing, double yaw,
                          double pitch, double clock, double ev, double fov) {
        StringBuilder b = new StringBuilder();
        b.append(String.format(Locale.ROOT, "at %-6s target %s span ", num(t, 2), target));
        if (radiusM > 0 && spanM < 200 * radiusM) b.append(num(spanM / radiusM, 3)).append(" R");
        else if (spanM > 0.01 * Astro.AU_M) b.append(num(spanM / Astro.AU_M, 4)).append(" AU");
        else b.append(num(spanM / 1e3, 0)).append(" km");
        if (Double.isNaN(sunBearing)) b.append(" yaw ").append(num(yaw, 1));
        else {
            double f = Math.IEEEremainder(sunBearing, 360);
            b.append(" yaw sun").append(f < 0 ? "-" : "+").append(num(Math.abs(f), 1));
        }
        b.append(" pitch ").append(num(pitch, 1));
        b.append(" date ").append(isoDate(clock));
        b.append(" exposure ").append(num(ev, 1));
        if (Math.abs(fov - DEFAULT_FOV) > 0.05) b.append(" fov ").append(num(fov, 2));
        return b.toString();
    }

    /** x with at most {@code d} decimals and no trailing zeros. */
    static String num(double x, int d) {
        String v = String.format(Locale.ROOT, "%." + d + "f", x);
        if (v.contains(".")) v = v.replaceAll("0+$", "").replaceAll("\\.$", "");
        return v.equals("-0") ? "0" : v;
    }

    // ------------------------------------------------------------------------------- tracks

    /**
     * The monotone cubic through (ts[i], vs[i]) at t, held at the ends outside them. Tangents are
     * Fritsch–Butland's weighted harmonic means, zero where the data turns, so no segment
     * overshoots its keys; a run of keys with a steady rate is reproduced exactly. With
     * {@code ease} the end tangents are zero (the motion starts and stops gently); without, they
     * follow the first and last segments.
     */
    static double track(double[] ts, double[] vs, double t, boolean ease) {
        int n = ts.length;
        if (n == 1 || t <= ts[0]) return vs[0];
        if (t >= ts[n - 1]) return vs[n - 1];
        int k = 0;
        while (t > ts[k + 1]) k++;
        double h = ts[k + 1] - ts[k];
        double m0 = tangent(ts, vs, k, ease), m1 = tangent(ts, vs, k + 1, ease);
        double u = (t - ts[k]) / h, u2 = u * u, u3 = u2 * u;
        return (2 * u3 - 3 * u2 + 1) * vs[k] + (u3 - 2 * u2 + u) * h * m0
             + (-2 * u3 + 3 * u2) * vs[k + 1] + (u3 - u2) * h * m1;
    }

    private static double tangent(double[] ts, double[] vs, int i, boolean ease) {
        int n = ts.length;
        if (i == 0) return ease ? 0 : (vs[1] - vs[0]) / (ts[1] - ts[0]);
        if (i == n - 1) return ease ? 0 : (vs[n - 1] - vs[n - 2]) / (ts[n - 1] - ts[n - 2]);
        double h0 = ts[i] - ts[i - 1], h1 = ts[i + 1] - ts[i];
        double d0 = (vs[i] - vs[i - 1]) / h0, d1 = (vs[i + 1] - vs[i]) / h1;
        if (d0 * d1 <= 0) return 0;
        double w0 = 2 * h1 + h0, w1 = h1 + 2 * h0;
        return (w0 + w1) / (w0 / d0 + w1 / d1);
    }

    // ------------------------------------------------------------------------------- exposure

    /**
     * Auto exposure. The meter reads the bodies' light before exposure as Σ L and Σ L² over the
     * frame's pixels; their ratio is the luminance-weighted mean, the brightness of the lit part
     * of the scene however much of the frame is dark sky or night side. The exposure brings that
     * to {@link #KEY}, chosen so a fully lit planet of ordinary albedo keeps the app's own look
     * (0 EV), and follows changes like an eye adapting, with time constant {@code adapt} in the
     * shot's time and {@link #CAMERA_TAU} in the scene's (see {@link #adapt(double, double, double, double)}). It is
     * never let past the {@link #ceiling} that keeps the highlights off white, which also reads
     * Σ L³.
     */
    static final class AutoExposure {
        /** The luminance-weighted mean light auto exposure aims for. */
        static final double KEY = 0.30;
        static final double MIN_EV = -6, MAX_EV = 16;
        double ev = Double.NaN;

        /** The exposure (stops) that would bring sums (Σ L, Σ L²) to the key, or NaN for a dark frame. */
        static double metered(double sumL, double sumL2) {
            if (!(sumL > 1e-12) || !(sumL2 > 0)) return Double.NaN;
            double ev = Math.log(KEY * sumL / sumL2) / Math.log(2);
            return Math.max(MIN_EV, Math.min(MAX_EV, ev));
        }

        /**
         * The highest exposure (stops) that keeps the scene's highlights off white, or +∞ when
         * nothing is metered. The highlights are the light weighted by its own square,
         * Σ L³ / Σ L²: in a scene of one brightness it is that brightness, and a small part far
         * brighter than the rest (a sunlit crescent beside the eclipsed Moon, a planet's disc
         * beside a point) carries it. Held at {@link #HIGHLIGHT}, the brightest parts stay
         * on the display curve's shoulder, short of white. It applies at once, not adapted: a
         * camera that has the light on its sensor never needs to wait to stop it down.
         */
        static double ceiling(double sumL2, double sumL3) {
            if (!(sumL2 > 1e-24) || !(sumL3 > 0)) return Double.POSITIVE_INFINITY;
            return Math.max(MIN_EV, Math.log(HIGHLIGHT * sumL2 / sumL3) / Math.log(2));
        }

        /** The light the highlights (Σ L³ / Σ L²) are held at, at most. */
        static final double HIGHLIGHT = 0.6;

        /**
         * Exposure {@code ev} (stops) held under {@code ceiling} in the measure {@code auto}
         * (0 … 1) that it is metered: a fixed exposure is the script's to set.
         */
        static double capped(double ev, double ceiling, double auto) {
            return ev > ceiling ? ev - auto * (ev - ceiling) : ev;
        }

        /**
         * How fast the camera itself follows a change in the light, in the scene's own time
         * (seconds): about a second, as an eye or a camera's meter does.
         */
        static final double CAMERA_TAU = 1;

        /** Move toward a newly metered exposure over {@code dt} seconds; the first reading is taken at once. */
        double adapt(double target, double dt, double tau) { return adapt(target, dt, tau, 0); }

        /**
         * Move toward a newly metered exposure over {@code dt} seconds of the shot, in which the
         * scene's clock ran {@code sceneDt} seconds; the first reading is taken at once. The
         * script's {@code tau} smooths what the camera's moves change, in the shot's time. Light
         * that changes because the clock runs (an eclipse played as hours in seconds) is followed
         * in the scene's time, at {@link #CAMERA_TAU}, as the camera filming it would.
         */
        double adapt(double target, double dt, double tau, double sceneDt) {
            if (Double.isNaN(target)) return Double.isNaN(ev) ? 0 : ev;
            if (Double.isNaN(ev) || tau <= 0) { ev = target; return ev; }
            double rate = dt / tau + Math.abs(sceneDt) / CAMERA_TAU;
            ev += (target - ev) * (1 - Math.exp(-rate));
            return ev;
        }
    }

    // ------------------------------------------------------------------------------- frames

    /**
     * Averages drawn frames in linear light: each supersampled frame is box-filtered down to the
     * output size, and the sub-frames of a motion-blurred frame are averaged, as the light from
     * a pixel's area during the open shutter would be.
     */
    static final class Accum {
        final int w, h, ss;
        private final float[] rgb;
        private int n;

        Accum(int w, int h, int ss) {
            this.w = w; this.h = h; this.ss = ss;
            rgb = new float[w * h * 3];
        }

        /** Add a frame drawn at ss× the output size (packed RGB, row stride {@code stride}). */
        void add(int[] px, int stride) {
            float[] D = LinearLight.DECODE;
            java.util.stream.IntStream.range(0, h).parallel().forEach(y -> {
                for (int x = 0; x < w; x++) {
                    float r = 0, g = 0, b = 0;
                    for (int j = 0; j < ss; j++) {
                        int row = (y * ss + j) * stride + x * ss;
                        for (int i = 0; i < ss; i++) {
                            int c = px[row + i];
                            r += D[(c >> 16) & 0xFF]; g += D[(c >> 8) & 0xFF]; b += D[c & 0xFF];
                        }
                    }
                    int o = (y * w + x) * 3;
                    rgb[o] += r; rgb[o + 1] += g; rgb[o + 2] += b;
                }
            });
            n++;
        }

        /** The average, encoded for display. */
        BufferedImage image() {
            BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
            int[] out = ((java.awt.image.DataBufferInt) img.getRaster().getDataBuffer()).getData();
            double k = 1.0 / (n * ss * ss);
            for (int i = 0; i < w * h; i++) {
                out[i] = (LinearLight.toCode(rgb[3 * i] * k) << 16) | (LinearLight.toCode(rgb[3 * i + 1] * k) << 8)
                        | LinearLight.toCode(rgb[3 * i + 2] * k);
            }
            return img;
        }
    }

    /**
     * The shot times of output frame f's sub-frames: spread evenly over the open shutter, which
     * is centred on the frame's own time, and kept inside the shot.
     */
    static double[] subFrameTimes(Script s, int f) {
        double t = f / s.fps, open = s.shutter / s.fps;
        double[] out = new double[s.samples];
        for (int i = 0; i < s.samples; i++) {
            double ti = s.samples == 1 ? t : t + open * ((i + 0.5) / s.samples - 0.5);
            out[i] = Math.max(0, Math.min(s.duration(), ti));
        }
        return out;
    }
}
