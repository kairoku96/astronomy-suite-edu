import java.awt.*;
import java.awt.event.KeyEvent;
import java.awt.geom.RoundRectangle2D;
import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The cinema: cinematic scripts (see {@link Cinematic}) played live in the app, a shot or a
 * playlist of them (a tour), in the script's frame — letterboxed to its aspect, with its lens,
 * clock and exposure — so a shot can be watched, scrubbed and judged before it is rendered.
 * Rendering runs the offline renderer in a separate process, so the app stays usable and its
 * frames are exactly those of {@code -Dsss.cine}. The live picture is the same scene without the
 * render's supersampling and motion blur.
 *
 * <p>The simulation owns the camera and the clock; this class keeps the shot time, the timeline
 * and the controls, and draws the bars and the player over the finished frame.</p>
 */
final class CinemaMode {

    /** One shot: a parsed script, the file it came from (or null), and a title card (or null). */
    record Shot(Cinematic.Script script, File file, String title, String subtitle) { }

    /** What the cinema needs from the simulation. */
    interface Host {
        /** Leave the cinema and put the app back as it was. */
        void leave();
        /** The clock (sim seconds after J2000) and exposure (stops) of the frame on screen. */
        double clock();
        double ev();
        void repaint();
    }

    private final Host host;
    final List<Shot> shots;
    int index;
    /** Shot time (s) of the frame being shown. */
    double t;
    boolean playing = true, loop;
    /** The exposure adapts from frame to frame, as in a render; NaN until the first reading. */
    final Cinematic.AutoExposure ae = new Cinematic.AutoExposure();
    /** Counts cuts and jumps: the exposure meters the new scene afresh after each. */
    int cuts;
    private long lastPointer = System.nanoTime();
    private boolean uiHidden, dragging;
    private int pointerX = -1, pointerY = -1;
    private String message;
    private long messageUntil;
    /** One render at a time, app-wide; it outlives the cinema that started it. */
    private static RenderJob job;

    CinemaMode(Host host, List<Shot> shots) {
        if (shots.isEmpty()) throw new IllegalArgumentException("no shots");
        this.host = host;
        this.shots = new ArrayList<>(shots);
    }

    Shot shot() { return shots.get(index); }
    Cinematic.Script script() { return shot().script(); }

    /** Advance the shot time by {@code dt} real seconds; at the end of a shot go on to the next. */
    void tick(double dt) {
        if (!playing || dragging) return;
        t += dt;
        double d = script().duration();
        if (t > d) {
            if (index + 1 < shots.size()) { go(index + 1); }
            else if (loop) { go(shots.size() > 1 ? 0 : index); }
            else { t = d; playing = false; }
        }
    }

    /** Jump to shot i, at its start. */
    void go(int i) {
        index = Math.floorMod(i, shots.size());
        t = 0;
        ae.ev = Double.NaN;                   // a cut: meter the new scene at once
        cuts++;
    }

    /** Jump to shot time x in this shot. */
    void seek(double x) {
        double nt = Math.max(0, Math.min(script().duration(), x));
        if (Math.abs(nt - t) > 0.5) { ae.ev = Double.NaN; cuts++; }   // a jump, not a step: the eye has no history there
        t = nt;
    }

    /**
     * The picture's rectangle {x, y, w, h} in a {@code w × h} view: the script's aspect, as large
     * as fits, centred (the bars fill the rest).
     */
    int[] frame(int w, int h) {
        double a = (double) script().width / script().height;
        int fw = w, fh = (int) Math.round(w / a);
        if (fh > h) { fh = h; fw = (int) Math.round(h * a); }
        return new int[]{(w - fw) / 2, (h - fh) / 2, fw, fh};
    }

    void flash(String text) {
        message = text;
        messageUntil = System.nanoTime() + 3_500_000_000L;
        host.repaint();
    }

    // ------------------------------------------------------------------------------- input

    /** A key from the app; true if the cinema used it (all keys go to it while it is open). */
    boolean key(int code, boolean shift) {
        poke();
        double frame = 1 / script().fps;
        switch (code) {
            case KeyEvent.VK_SPACE, KeyEvent.VK_P -> {
                if (!playing && t >= script().duration() && index + 1 >= shots.size()) go(loop ? 0 : index);
                playing = !playing;
            }
            case KeyEvent.VK_LEFT -> { playing = false; seek(t - (shift ? frame : 1)); }
            case KeyEvent.VK_RIGHT -> { playing = false; seek(t + (shift ? frame : 1)); }
            case KeyEvent.VK_COMMA -> { playing = false; seek(t - frame); }
            case KeyEvent.VK_PERIOD -> { playing = false; seek(t + frame); }
            case KeyEvent.VK_HOME -> seek(0);
            case KeyEvent.VK_END -> seek(script().duration());
            case KeyEvent.VK_PAGE_DOWN, KeyEvent.VK_N -> go(index + 1);
            case KeyEvent.VK_PAGE_UP -> go(index - 1);
            case KeyEvent.VK_L -> { loop = !loop; flash(loop ? "Loop on" : "Loop off"); }
            case KeyEvent.VK_H -> uiHidden = !uiHidden;
            case KeyEvent.VK_R -> render();
            case KeyEvent.VK_ESCAPE, KeyEvent.VK_Q -> host.leave();
            default -> { }
        }
        host.repaint();
        return true;
    }

    private void poke() { lastPointer = System.nanoTime(); }

    /** Pointer pressed at (x, y): on the timeline it scrubs. Always consumed (the camera is the script's). */
    void press(int x, int y, int w, int h) {
        poke();
        pointerX = x; pointerY = y;
        Rectangle bar = timeline(w, h);
        if (bar.contains(x, y)) {
            dragging = true;
            seekTo(x, bar);
        } else if (y < h - 80) {
            playing = !playing;               // a click on the picture plays or pauses
        }
        host.repaint();
    }

    void drag(int x, int y, int w, int h) {
        poke();
        pointerX = x; pointerY = y;
        if (dragging) seekTo(x, timeline(w, h));
        host.repaint();
    }

    void release() { dragging = false; }

    void move(int x, int y) {
        poke();
        pointerX = x; pointerY = y;
        host.repaint();
    }

    private void seekTo(int x, Rectangle bar) {
        seek((x - bar.x) / (double) bar.width * script().duration());
    }

    /** The scrub bar's hit area (view pixels). */
    private static Rectangle timeline(int w, int h) {
        return new Rectangle(28, h - 46, Math.max(40, w - 56), 22);
    }

    // ------------------------------------------------------------------------------- drawing

    /** The bars and the player, over the finished frame. */
    void paint(Graphics2D g, int w, int h) {
        int[] fr = frame(w, h);
        g.setColor(Color.BLACK);
        if (fr[1] > 0) { g.fillRect(0, 0, w, fr[1]); g.fillRect(0, fr[1] + fr[3], w, h - fr[1] - fr[3]); }
        if (fr[0] > 0) { g.fillRect(0, 0, fr[0], h); g.fillRect(fr[0] + fr[2], 0, w - fr[0] - fr[2], h); }

        Object aa = g.getRenderingHint(RenderingHints.KEY_ANTIALIASING);
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        Font base = g.getFont();

        // The player: shown while paused, scrubbing or for a while after the pointer moves.
        double idle = (System.nanoTime() - lastPointer) / 1e9;
        float ui = uiHidden ? 0 : (!playing || dragging || jobNews()) ? 1 : (float) Math.max(0, Math.min(1, (3.0 - idle) / 0.6));

        // A tour's title card: the event's name over the opening seconds of its shot, lifted
        // clear of the player while that shows.
        Shot s = shot();
        if (s.title() != null && t < 4.5) {
            float a = (float) Math.min(1, Math.min(t / 0.6 + 0.3, (4.5 - t) / 1.0));
            g.setFont(base.deriveFont(Font.BOLD, 26f));
            FontMetrics fm = g.getFontMetrics();
            int x = fr[0] + 40, y = (int) Math.round(Math.min(fr[1] + fr[3] - 64, h - 64 - 76 * ui));
            g.setColor(new Color(1f, 1f, 1f, a));
            g.drawString(s.title(), x, y);
            if (s.subtitle() != null) {
                g.setFont(base.deriveFont(Font.PLAIN, 15f));
                g.setColor(new Color(0.85f, 0.9f, 1f, a * 0.9f));
                g.drawString(s.subtitle(), x, y + fm.getDescent() + 18);
            }
        }

        if (ui > 0) paintPlayer(g, w, h, ui);

        if (message != null && System.nanoTime() < messageUntil) {
            g.setFont(base.deriveFont(Font.BOLD, 14f));
            FontMetrics fm = g.getFontMetrics();
            int mw = fm.stringWidth(message) + 28, mx = (w - mw) / 2, my = 22;
            g.setColor(new Color(12, 18, 32, 215));
            g.fill(new RoundRectangle2D.Double(mx, my, mw, 32, 16, 16));
            g.setColor(new Color(225, 235, 250));
            g.drawString(message, mx + 14, my + 21);
        }
        g.setFont(base);
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, aa);
    }

    private void paintPlayer(Graphics2D g, int w, int h, float ui) {
        Cinematic.Script sc = script();
        Font base = g.getFont();
        // Panel behind the controls.
        g.setPaint(new GradientPaint(0, h - 120, new Color(0, 0, 0, 0), 0, h, new Color(0, 0, 0, (int) (190 * ui))));
        g.fillRect(0, h - 120, w, 120);

        // Line 1: what is playing.
        g.setFont(base.deriveFont(Font.BOLD, 14f));
        g.setColor(new Color(1f, 1f, 1f, ui));
        String name = (shots.size() > 1 ? (index + 1) + "/" + shots.size() + "  " : "") + sc.name;
        g.drawString(name, 28, h - 60);
        int nx = 28 + g.getFontMetrics().stringWidth(name) + 16;
        g.setFont(base.deriveFont(Font.PLAIN, 13f));
        g.setColor(new Color(0.8f, 0.86f, 0.95f, ui));
        String info = String.format(Locale.ROOT, "%s / %s   %s UTC   %+.1f EV   %d×%d %s fps%s",
                time(t), time(sc.duration()), date(host.clock()), host.ev(), sc.width, sc.height,
                trim(sc.fps), loop ? "   loop" : "");
        g.drawString(info, nx, h - 60);

        // Line 2: the timeline, with its keys.
        Rectangle bar = timeline(w, h);
        int ty = bar.y + bar.height / 2;
        g.setColor(new Color(1f, 1f, 1f, 0.22f * ui));
        g.fillRoundRect(bar.x, ty - 2, bar.width, 4, 4, 4);
        double d = Math.max(1e-9, sc.duration());
        int px = bar.x + (int) Math.round(t / d * bar.width);
        g.setColor(new Color(0.55f, 0.78f, 1f, ui));
        g.fillRoundRect(bar.x, ty - 2, px - bar.x, 4, 4, 4);
        g.setColor(new Color(1f, 0.85f, 0.45f, 0.9f * ui));
        for (Cinematic.Key k : sc.keys) {
            int kx = bar.x + (int) Math.round(k.t / d * bar.width);
            g.fillRect(kx - 1, ty - 7, 2, 14);
        }
        g.setColor(new Color(1f, 1f, 1f, ui));
        g.fillOval(px - 6, ty - 6, 12, 12);
        if (bar.contains(pointerX, pointerY) && !dragging) {
            double ht = (pointerX - bar.x) / (double) bar.width * d;
            String tip = time(ht);
            g.setFont(base.deriveFont(Font.PLAIN, 12f));
            int tw = g.getFontMetrics().stringWidth(tip);
            g.setColor(new Color(0, 0, 0, (int) (180 * ui)));
            g.fillRoundRect(pointerX - tw / 2 - 6, bar.y - 22, tw + 12, 18, 8, 8);
            g.setColor(new Color(1f, 1f, 1f, ui));
            g.drawString(tip, pointerX - tw / 2, bar.y - 9);
        }

        // Line 3: the keys, or the render's progress.
        g.setFont(base.deriveFont(Font.PLAIN, 12f));
        String help;
        if (jobNews()) {
            g.setColor(new Color(0.65f, 1f, 0.75f, ui));
            help = job.status();
        } else {
            g.setColor(new Color(0.7f, 0.76f, 0.86f, ui));
            help = (playing ? "Space pause" : "Space play") + "   ←/→ 1 s   ,/. one frame   Home/End"
                    + (shots.size() > 1 ? "   N/PgUp next/previous shot" : "")
                    + "   L loop   H hide   R render" + (shot().file() != null ? " " + shot().file().getName() : "")
                    + "   Esc leave";
        }
        g.drawString(help, 28, h - 10);
        g.setFont(base);
    }

    static String time(double s) {
        int m = (int) (s / 60);
        return String.format(Locale.ROOT, "%d:%04.1f", m, s - 60 * m);
    }

    static String date(double clock) {
        java.time.LocalDateTime d = java.time.LocalDateTime.ofInstant(
                Cinematic.J2000.plusMillis(Math.round(clock * 1000)), java.time.ZoneOffset.UTC);
        return String.format(Locale.ROOT, "%04d-%02d-%02d %02d:%02d:%02d", d.getYear(), d.getMonthValue(),
                d.getDayOfMonth(), d.getHour(), d.getMinute(), d.getSecond());
    }

    private static String trim(double x) {
        return x == Math.rint(x) ? String.valueOf((long) x) : String.valueOf(x);
    }

    // ------------------------------------------------------------------------------- rendering

    /** Render the current shot to frames (and an MP4 if ffmpeg is present) in a separate process. */
    void render() {
        Shot s = shot();
        try {
            File script = s.file();
            if (script == null) {                     // a recorded shot or a tour's: saved beside the others first
                script = new File(workDir("cinematics"), s.script().name + ".cine");
                Files.writeString(script.toPath(), s.script().source, StandardCharsets.UTF_8);
            }
            flash(renderFile(script, s.script(), host::repaint));
        } catch (Exception e) {
            flash("Could not start the render: " + e.getMessage());
        }
    }

    /**
     * Start rendering a script file ({@code sc}: it parsed, or null to parse it here); returns
     * what to tell the user. Only one render runs at a time.
     */
    static String renderFile(File script, Cinematic.Script sc, Runnable changed) throws Exception {
        if (job != null && job.running()) return "A render is already running: " + job.status();
        if (sc == null) sc = Cinematic.parse(Files.readString(script.toPath()), script.getName().replaceFirst("\\.[^.]*$", ""));
        File out = new File(workDir("renders"), sc.name);
        job = new RenderJob(script, out, sc.frames(), changed);
        job.start();
        return "Rendering " + sc.name + " into " + out.getPath();
    }

    /** A folder for scripts or renders: beside the app's own when it can write there, else in its settings folder. */
    static File workDir(String name) {
        File here = new File(System.getProperty("user.dir"), name);
        if ((here.isDirectory() || here.mkdirs()) && here.canWrite()) return here;
        File d = AppSettings.dir().resolve(name).toFile();
        d.mkdirs();
        return d;
    }

    /** A render running in its own JVM: {@code -Dsss.cine} with this app's runtime and class path. */
    static final class RenderJob {
        final File script, out;
        final int frames;
        private final Runnable changed;
        private volatile int done;
        private volatile String result;
        private volatile Process proc;
        volatile long finished;

        RenderJob(File script, File out, int frames, Runnable changed) {
            this.script = script; this.out = out; this.frames = frames; this.changed = changed;
        }

        static List<String> command(File script, File out) {
            String exe = System.getProperty("os.name").toLowerCase(Locale.ROOT).startsWith("windows") ? "java.exe" : "java";
            Path java = Path.of(System.getProperty("java.home"), "bin", exe);
            List<String> cmd = new ArrayList<>(List.of(java.toString(), "--enable-native-access=ALL-UNNAMED",
                    "-Xmx" + Math.max(1024, Runtime.getRuntime().maxMemory() / (1 << 20)) + "m",
                    "-Dsss.assets=" + Assets.DIR, "-Dsss.cine=" + script.getAbsolutePath(),
                    "-Dsss.cine.out=" + out.getAbsolutePath(),
                    "-cp", System.getProperty("java.class.path"), "SolarSystemSimulation"));
            return cmd;
        }

        void start() throws java.io.IOException {
            ProcessBuilder pb = new ProcessBuilder(command(script, out)).redirectErrorStream(true);
            proc = pb.start();
            Thread th = new Thread(() -> {
                String video = null;
                try (BufferedReader r = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    java.util.regex.Pattern fp = java.util.regex.Pattern.compile("frame (\\d+) / (\\d+)");
                    while ((line = r.readLine()) != null) {
                        java.util.regex.Matcher m = fp.matcher(line);
                        if (m.find()) { done = Integer.parseInt(m.group(1)); changed.run(); }
                        if (line.startsWith("Video: ")) video = line.substring(7).trim();
                    }
                    int code = proc.waitFor();
                    result = code == 0 ? "Rendered " + (video != null ? video : out.getPath() + " (frames; no ffmpeg for a video)")
                                       : "The render failed (exit " + code + "); see " + out.getPath();
                } catch (Exception e) {
                    finished = System.nanoTime();
                    result = "The render failed: " + e.getMessage();
                }
                finished = System.nanoTime();
                changed.run();
            }, "cinema-render");
            th.setDaemon(true);
            th.start();
        }

        boolean running() { return result == null; }

        String status() {
            if (result != null) return result;
            return String.format(Locale.ROOT, "Rendering %s: frame %d of %d (%.0f%%) — it keeps going if you leave the cinema",
                    script.getName(), done, frames, 100.0 * done / Math.max(1, frames));
        }
    }

    /** The render's status while it runs and for half a minute after, else null. */
    static String jobStatus() { return jobNews() ? job.status() : null; }

    private static boolean jobNews() {
        return job != null && (job.running() || System.nanoTime() - job.finished < 30_000_000_000L);
    }
}
