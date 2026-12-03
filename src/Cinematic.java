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
 * optionally with a bias such as {@code auto+1}. A field a key leaves out keeps the previous
 * key's value. The first key needs a target and a span.</p>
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
    }

    /** A parsed script. */
    static final class Script {
        String name = "shot";
        int width = 1920, height = 1080;
        double fps = 30;
        int supersample = 1;
        double shutter = 0;     // fraction of a frame the shutter is open
        int samples = 1;        // sub-frames averaged over the open shutter
        boolean labels = false, orbits = false;
        String video = "auto";  // write an MP4 with ffmpeg: auto (if found), on, off
        double adapt = 0.5;     // auto-exposure time constant (s)
        boolean skyCamera = false;   // sky at the frame's exposure (camera) or as the eye sees it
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

        /**
         * Yaw (deg) at shot time t. A key's {@code sun+φ} bearing becomes the yaw that puts the
         * camera φ round from the target's Sun direction (in the ecliptic), for the clock as it
         * stands; the keys' yaws are unwrapped so the camera turns the short way between them.
         */
        double yawAt(double t, Bodies b) {
            int n = keys.size();
            double[] y = new double[n];
            for (int i = 0; i < n; i++) {
                Key k = keys.get(i);
                y[i] = k.yawFromSun ? 90 - b.sunAzimuth(k.target) - k.yaw : k.yaw;
                if (i > 0) y[i] -= 360 * Math.rint((y[i] - y[i - 1]) / 360);
            }
            return track(ts, y, t, true);
        }

        double pitchAt(double t) { return track(ts, pitch, t, true); }

        /** Exposure offset (stops) and the weight of the metered exposure (0 … 1) at time t. */
        double evAt(double t) { return track(ts, ev, t, true); }

        double autoAt(double t) { return Math.max(0, Math.min(1, track(ts, auto, t, true))); }

        /**
         * The camera's target point (world metres) and view height (metres) at shot time t, the
         * clock having been set to {@link #clockAt}(t).
         */
        double[] viewAt(double t, Bodies b) {
            int n = keys.size();
            double[][] p = new double[3][n];
            double[] ls = new double[n];
            for (int i = 0; i < n; i++) {
                Key k = keys.get(i);
                double[] q = b.position(k.target);
                for (int c = 0; c < 3; c++) p[c][i] = q[c];
                ls[i] = Math.log(spanMetres(k, b));
            }
            return new double[]{track(ts, p[0], t, true), track(ts, p[1], t, true), track(ts, p[2], t, true),
                    Math.exp(track(ts, ls, t, true))};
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
    static Script parse(String text, String name) {
        Script s = new Script();
        s.name = name;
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
            if (k.target == null || Double.isNaN(k.span))
                throw new IllegalArgumentException("the first key needs a target and a span");
            if (Double.isNaN(k.yaw)) k.yaw = 0;
            if (Double.isNaN(k.pitch)) k.pitch = 24;
            if (Double.isNaN(k.ev)) { k.ev = 0; k.auto = 0; }
            if (k.date == null && Double.isNaN(s.start))
                throw new IllegalArgumentException("give a 'start' date or a date on the first key");
            if (Double.isNaN(s.start)) s.start = absoluteClock(k.date);
            k.clock = k.date == null ? s.start : clockOf(k.date, s.start);
        } else {
            if (k.t <= prev.t) throw new IllegalArgumentException("key at " + k.t + " s is not after " + prev.t + " s");
            if (k.target == null) k.target = prev.target;
            if (Double.isNaN(k.span)) { k.span = prev.span; k.spanUnit = prev.spanUnit; }
            if (Double.isNaN(k.yaw)) { k.yaw = prev.yaw; k.yawFromSun = prev.yawFromSun; }
            if (Double.isNaN(k.pitch)) k.pitch = prev.pitch;
            if (Double.isNaN(k.ev)) { k.ev = prev.ev; k.auto = prev.auto; }
            k.clock = k.date == null ? prev.clock : clockOf(k.date, s.start);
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
     * (0 EV), and follows changes like an eye adapting, with time constant {@code adapt}.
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

        /** Move toward a newly metered exposure over {@code dt} seconds; the first reading is taken at once. */
        double adapt(double target, double dt, double tau) {
            if (Double.isNaN(target)) return Double.isNaN(ev) ? 0 : ev;
            if (Double.isNaN(ev) || tau <= 0) ev = target;
            else ev += (target - ev) * (1 - Math.exp(-dt / tau));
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
