import javax.swing.*;
import javax.swing.Timer;
import javax.swing.tree.*;
import java.awt.*;
import java.awt.event.*;
import java.awt.geom.AffineTransform;
import java.awt.geom.Area;
import java.awt.geom.Ellipse2D;
import java.awt.geom.Path2D;
import java.awt.geom.Point2D;
import java.awt.geom.Rectangle2D;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import javax.imageio.ImageIO;
import com.formdev.flatlaf.FlatDarkLaf;

/**
 * Solar System Simulation – a real-date, 3-D model of the Solar System with textures,
 * smooth camera, moon-following and auto-zoom.
 *
 * <p>Dynamics:
 * <ul>
 *   <li>Planets, dwarf planets, comets and asteroids move under mutual gravity, integrated by
 *       a symplectic Wisdom–Holman map from JPL Horizons J2000 states ({@link NBodyEphemeris}),
 *       including the Sun's general-relativistic term.</li>
 *   <li>Earth's Moon follows the ELP/MPP02 lunar theory ({@link MoonEphemeris}); every other
 *       moon a mean-element theory fitted to JPL's satellite ephemerides ({@link SatelliteEphemeris}).</li>
 *   <li>Each planet's centre sits off its system barycentre by its moons' reflex (Earth by
 *       ~4700 km, Pluto by ~2100 km), so planet and moons orbit their common centre of mass.</li>
 *   <li>Orbit rings are the osculating ellipses of the bodies' current states.</li>
 * </ul>
 *
 * @author Ethan Lin (original)
 * @version 4.0
 */

public class SolarSystemSimulation extends JPanel
        implements ActionListener, MouseWheelListener, MouseListener, MouseMotionListener {

    /* ==============================
       PHYSICAL CONSTANTS (SI UNITS)
       ============================== */
    /** 1 astronomical unit in metres (IAU 2012 definition, the unit the ephemerides use) */
    private static final double AU  = Astro.AU_M;
    /** Seconds in one Earth day */
    static final double DAY = 86_400.0;
    /** Seconds in one Earth year */
    static final double YEAR = 365.25 * DAY;
    /** Gravitational constant (m³ kg⁻¹ s⁻²) */
    private static final double G   = 6.67430e-11;
    /** Mass of the Sun (kg) */
    private static final double M_SUN = 1.98847e30;
    /** Mutable Sun mass used in simulation (can be changed at runtime) */
    private final double sunMass = M_SUN;

    /** Conversion factor: meters → screen pixels at base zoom (250 px per AU) */
    static final double METERS_TO_PIXELS = 250.0 / AU;

    /* ==============================
       CAMERA SYSTEM
       ============================== */
    /** Index of currently selected planet (-1 = none) */
    int selectedPlanet = -1;
    /** Whether camera is locked to a planet */
    boolean followingPlanet = false;
    /** Index of planet currently tracked by camera */
    int     cameraFocusIndex = -1;
    /** Current camera center in world coordinates (meters) */
    double  camX = 0, camY = 0;
    /** Camera-centre height above the ecliptic (m); tracks a followed body's Z so it stays centred. */
    private double  camZ = 0;

    /**
     * View pitch: how far the camera is tilted off straight-down (radians). 0 = top-down from
     * above the ecliptic (elevation +90°); 90° = edge-on (in the plane); 180° = straight-down
     * from below the plane (elevation −90°). Sweeping the full range lets you view the system
     * from 90° above to 90° below. Free-dragged with the mouse (or [ / ] keys).
     * {@link #viewCosP}/{@link #viewSinP} cache its cos/sin and are refreshed by {@link #setViewPitch}.
     */
    private double viewPitchRad = 0.0;
    private double viewCosP = 1.0, viewSinP = 0.0;
    static final double MAX_PITCH_RAD = Math.PI;   // top-down (0) → edge-on (π/2) → bottom-up (π)
    /**
     * View yaw (azimuth): rotation of the camera around the vertical (ecliptic-normal) axis
     * through the camera target, so you can swing fully around the system. 0 = the original
     * orientation. Free-dragged horizontally with the mouse; {@link #viewCosY}/{@link #viewSinY}
     * cache its cos/sin and are refreshed by {@link #setViewYaw}.
     */
    private double viewYawRad = 0.0;
    private double viewCosY = 1.0, viewSinY = 0.0;
    /**
     * Roll: the picture turned about the view axis (radians; a cinematic's bank, 0 otherwise).
     * Screen (right, down) becomes (x·cos + d·sin, −x·sin + d·cos). Every place that turns world
     * directions into the view applies it, only when it isn't zero.
     */
    private double viewRollRad = 0.0, viewCosR = 1.0, viewSinR = 0.0;
    /** Interactive launches start slightly oblique so the scene reads as 3-D; press \ for top-down. */
    private static final double DEFAULT_VIEW_PITCH_DEG = 24.0;

    /**
     * One on-screen text label, collected during the paint pass and placed afterwards by
     * {@link #drawPendingLabels} so labels never overlap: higher-priority / nearer bodies claim
     * their spot first and lower-priority ones that can't find clear space are dropped.
     */
    private static final class LabelReq {
        final String text; final double ax, ay, bodyR, depth; final Color color;
        final float size; final boolean bold; final int priority;
        LabelReq(String text, double ax, double ay, double bodyR, Color color,
                 float size, boolean bold, int priority, double depth) {
            this.text = text; this.ax = ax; this.ay = ay; this.bodyR = bodyR; this.color = color;
            this.size = size; this.bold = bold; this.priority = priority; this.depth = depth;
        }
    }
    private final java.util.ArrayList<LabelReq> pendingLabels = new java.util.ArrayList<>();
    /** Reusable per-frame buffers for projecting an orbit ring (sized to the max adaptive segments). */
    private double[] ringSX = new double[16386], ringSY = new double[16386];

    /** True if camera is still moving toward target (smooth approach) */
    private boolean cameraIsApproaching = false;
    /** Distance threshold (m) to stop smoothing camera motion */
    private static final double ARRIVAL_THRESHOLD = 1e7;

    // ----- Moon selection -----
    /** Index of selected moon on current planet */
    int selectedMoon = -1;
    /** Index of moon being tracked by camera */
    int   cameraFocusMoon = -1;
    /** Camera center when following a moon */
    private double moonCamX = 0, moonCamY = 0;
    /** Whether camera is locked to a moon */
    boolean followingMoon = false;
    /** True if moon camera is approaching target */
    private boolean moonCameraIsApproaching = false;

    // ----- Visibility & UI toggles -----
    /** Whether to draw all planet orbits */
    boolean showPlanetOrbits = true;
    /** Whether to draw planetary rings (e.g., Saturn) */
    boolean showRings = true;
    /** Whether to draw text labels for bodies */
    boolean showLabels = true;
    /** If true, only the selected planet (and its moons) is rendered */
    boolean showOnlySelected = false;
    /** If true, show a small Sun info panel (toggled with U) */
    private boolean showSunInfo = false;

    // ----- Asteroid and Debris Belt Visibility -----
    /** Whether to draw the asteroid belt */
    boolean showAsteroidBelt = false;
    /** Whether to draw the Kuiper belt */
    boolean showKuiperBelt = false;
    /** Whether to draw ice lines (frost line) */
    boolean showIceLines = false;

    // ----- Visibility toggles for individual planets -----
    /** Array tracking whether each planet should be visible */
    final boolean[] planetVisible = new boolean[12];

    // ----- UI components -----
    /** Reference to the main menu bar for toggling visibility */
    JFrame parentFrame;
    /** Whether menu bar is currently visible */
    private boolean menuBarVisible = true;
    /** Reference to the search bar panel for toggling visibility */
    JPanel searchBarPanel;
    /** Reference to the sidebar/navigation panel for toggling visibility */
    JPanel sidebarPanel;
    /** Education: lessons docked on the right; while one runs it drives this simulation. */
    LessonStudio lessonStudio;

    boolean lessonActive() { return lessonStudio != null && lessonStudio.isLessonActive(); }

    // ----- Lesson camera: eases to each step's framing until the user takes the view -----
    /** {centreX m, centreY m, radius m, pitch deg, yaw deg}, or null. */
    private double[] lessonAimGoal;
    private boolean lessonSteer;
    /** When set, the only catalogued small body a lesson shows (e.g. Halley's Comet). */
    private String lessonOnlyBody;
    /** Everything a lesson changes, captured when it starts so leaving restores the sim exactly. */
    private Object[] lessonSaved;

    /**
     * A lesson started (true) or ended (false). The object sidebar (with the time controls) and
     * the search bar step aside during a lesson, and on the way out every setting the lesson
     * touched — visibility, clock, date, camera, overlays — is put back as it was.
     */
    void onLessonActiveChanged(boolean active) {
        if (active && missionPlayer.isActive()) missionPlayer.stop();
        if (active) {
            lessonSaved = new Object[]{
                planetVisible.clone(), showPlanetOrbits, showLabels, showComets, showAsteroids,
                showDistantBodies, showAsteroidBelt, showKuiperBelt, showIceLines, showPerihelionAphelion,
                showVelocityVectors, showVelocityComparison, showKeplersLaw, showOnlySelected, barycentricFrame,
                timeScale, simulationPaused, simTimeSec, camX, camY, camZ, currentZoom, targetZoom,
                autoZoomEnabled, zoomMode, followingPlanet, followingMoon, cameraFocusIndex, cameraFocusMoon,
                selectedPlanet, selectedMoon, viewPitchRad, viewYawRad, showSunInfo,
                skyViewActive, skyView().snapshot(), apparentPositions};
            if (earthExplorerActive) exitEarthExplorer();
            showPerihelionAphelion = showVelocityVectors = showVelocityComparison = showKeplersLaw = false;
            showOnlySelected = false;
            showSunInfo = false;
            if (apparentPositions) { apparentPositions = false; updateEphemeris(); }   // lessons draw where things are now, not light-time
            barycentricFrame = false;
            simulationPaused = false;
            computeBarycenter();
        } else if (lessonSaved != null) {
            cutShot();
            glideTarget = Double.NaN;
            setLessonExposure(0, 0);
            skyView().darkAdaptTau = 0;
            Object[] s = lessonSaved;
            int k = 0;
            System.arraycopy((boolean[]) s[k++], 0, planetVisible, 0, planetVisible.length);
            showPlanetOrbits = (Boolean) s[k++]; showLabels = (Boolean) s[k++]; showComets = (Boolean) s[k++];
            showAsteroids = (Boolean) s[k++]; showDistantBodies = (Boolean) s[k++]; showAsteroidBelt = (Boolean) s[k++];
            showKuiperBelt = (Boolean) s[k++]; showIceLines = (Boolean) s[k++]; showPerihelionAphelion = (Boolean) s[k++];
            showVelocityVectors = (Boolean) s[k++]; showVelocityComparison = (Boolean) s[k++]; showKeplersLaw = (Boolean) s[k++];
            showOnlySelected = (Boolean) s[k++]; barycentricFrame = (Boolean) s[k++];
            double ts = (Double) s[k++];
            simulationPaused = (Boolean) s[k++];
            goToSimTime((Double) s[k++]);
            setTimeScaleAndSync(ts);
            camX = (Double) s[k++]; camY = (Double) s[k++]; camZ = (Double) s[k++];
            currentZoom = (Double) s[k++]; targetZoom = (Double) s[k++];
            autoZoomEnabled = (Boolean) s[k++]; zoomMode = (Integer) s[k++];
            followingPlanet = (Boolean) s[k++]; followingMoon = (Boolean) s[k++];
            cameraFocusIndex = (Integer) s[k++]; cameraFocusMoon = (Integer) s[k++];
            selectedPlanet = (Integer) s[k++]; selectedMoon = (Integer) s[k++];
            setViewPitch((Double) s[k++]); setViewYaw((Double) s[k++]);
            showSunInfo = (Boolean) s[k++];
            skyViewActive = (Boolean) s[k++];
            skyView().restore((Object[]) s[k++]);
            apparentPositions = (Boolean) s[k++];
            updateEphemeris();
            moonCamX = camX; moonCamY = camY;
            cameraIsApproaching = moonCameraIsApproaching = false;
            lessonSaved = null;
            lessonAimGoal = null;
            lessonFlight = lessonSkyFlight = null;
            lessonAimBody = null;
            lessonSkyGoal = null;
            lessonSkyTrack = null;
            lessonOnlyBody = null;
            computeBarycenter();
            updateTimeScaleLabel();
        }
        boolean showPanels = !active && uiPanelsVisible;
        if (sidebarPanel != null) sidebarPanel.setVisible(showPanels);
        if (searchBarPanel != null) searchBarPanel.setVisible(showPanels);
        Container p = getParent();
        if (p != null) { p.revalidate(); p.repaint(); }
        requestFocusInWindow();
        repaint();
    }

    /** The lesson camera's timed move to a new framing, or null once it has arrived (then it just tracks). */
    private ZoomPath lessonFlight;
    /** The view the move started from and the goal it is flying to: {cx, cy, cz, radius m, pitch°, yaw°}. */
    private double[] lessonFlightFrom, lessonFlightTo;
    /** The body the move's centres are measured from (null = the world). */
    private String lessonFlightBody;
    /** A new goal arrived: decide on the next frame whether it needs a move or just tracking. */
    private boolean lessonRetarget;

    /**
     * True when two lesson views {centre…, radius, angles…} are too far apart to simply ease
     * between: the centre moves more than a fraction of the view, the zoom changes by more than
     * ~30%, or the angles turn by more than a few degrees.
     */
    private static boolean viewsApart(double[] a, double[] b, int nCentre) {
        double d2 = 0;
        for (int c = 0; c < nCentre; c++) d2 += (b[c] - a[c]) * (b[c] - a[c]);
        double r = Math.min(a[nCentre], b[nCentre]);
        if (Math.sqrt(d2) > 0.15 * r || Math.abs(Math.log(b[nCentre] / a[nCentre])) > 0.25) return true;
        for (int c = nCentre + 1; c < a.length; c++)
            if (Math.abs(Math.IEEEremainder(b[c] - a[c], 360)) > 8) return true;
        return false;
    }

    /**
     * Move the lesson camera toward its goal. A new framing is flown to on a {@link ZoomPath}
     * (about a second at any scale); after that, and for small goal changes such as a slider
     * moving the subject, the view eases toward the goal with the pan measured in view widths,
     * so a zoom-in never leaves the subject sliding across the screen.
     */
    private void steerLessonCamera(double dtReal) {
        double[] g = lessonAimGoal;
        double[] b = lessonAimBody != null ? lessonBodyWorld(lessonAimBody) : null;
        double minDim = Math.max(1, Math.min(getWidth(), getHeight()));
        // Centred on a moving body, the centre is the offset from it, so the camera keeps up
        // with the body however fast the clock runs.
        double[] cur = {b != null ? lessonCamOffX : camX, b != null ? lessonCamOffY : camY, lessonCamOffZ,
                0.40 * minDim / (currentZoom * METERS_TO_PIXELS), Math.toDegrees(viewPitchRad), Math.toDegrees(viewYawRad)};
        double yaw = g[4];
        if (g.length > 6 && g[6] != 0) {
            // A bearing from the Sun (sun+φ, as in the scripts), seen from the followed body or the
            // goal's centre: the lighting on the subject holds whatever the date.
            double[] q = b != null ? b : new double[]{g[0], g[1], g.length > 5 ? g[5] : 0};
            yaw = 90 - Math.toDegrees(Math.atan2(sunBarycenterY - q[1], sunBarycenterX - q[0])) - g[4];
        }
        double[] goal = {g[0], g[1], g.length > 5 ? g[5] : 0, g[2], Math.max(0, Math.min(Math.toDegrees(MAX_PITCH_RAD), g[3])), yaw};
        if (lessonRetarget) {
            lessonRetarget = false;
            boolean flyingThere = lessonFlight != null && java.util.Objects.equals(lessonFlightBody, lessonAimBody)
                    && !viewsApart(lessonFlightTo, goal, 3);
            if (!flyingThere && viewsApart(cur, goal, 3)) {
                double dist = Math.sqrt(Math.pow(goal[0] - cur[0], 2) + Math.pow(goal[1] - cur[1], 2) + Math.pow(goal[2] - cur[2], 2));
                lessonFlight = new ZoomPath(dist, cur[3], goal[3]);
                lessonFlightFrom = cur;
                lessonFlightTo = goal;
                lessonFlightBody = lessonAimBody;
            } else if (!flyingThere) lessonFlight = null;
        }
        double[] next = new double[6];
        if (lessonFlight != null) {
            boolean done = lessonFlight.advance(dtReal);
            double p = lessonFlight.pan(), f = lessonFlight.ease();
            double[] a = lessonFlightFrom, z = lessonFlightTo;
            for (int c = 0; c < 3; c++) next[c] = a[c] + (z[c] - a[c]) * p;
            next[3] = lessonFlight.width();
            next[4] = a[4] + (z[4] - a[4]) * f;
            next[5] = a[5] + Math.IEEEremainder(z[5] - a[5], 360) * f;
            if (done) lessonFlight = null;
        } else {
            double k = 1 - Math.exp(-5.0 * dtReal);
            next[3] = Math.exp(Math.log(cur[3]) + Math.log(goal[3] / cur[3]) * k);
            double keep = (1 - k) * Math.min(1, next[3] / cur[3]);      // the same share of the view each frame
            for (int c = 0; c < 3; c++) next[c] = goal[c] + (cur[c] - goal[c]) * keep;
            next[4] = cur[4] + (goal[4] - cur[4]) * k;
            next[5] = cur[5] + Math.IEEEremainder(goal[5] - cur[5], 360) * k;
        }
        lessonCamOffZ = next[2];                                       // height of the centre (above the body)
        if (b != null) {
            lessonCamOffX = next[0];
            lessonCamOffY = next[1];
            camX = b[0] + lessonCamOffX;
            camY = b[1] + lessonCamOffY;
        } else {
            camX = next[0];
            camY = next[1];
        }
        moonCamX = camX; moonCamY = camY;
        currentZoom = 0.40 * minDim / (next[3] * METERS_TO_PIXELS);
        targetZoom = currentZoom;
        setViewPitch(Math.toRadians(next[4]));
        setViewYaw(Math.toRadians(next[5]));
    }

    /**
     * Debug (-Dsss.aligncheck): for every 3-D step of the course, turn the camera through yaw 0–330°
     * and pitch 0–180° in 30° steps, and measure how far (px) the lessons' overlay puts each visible
     * planet, moon and orbit ring from where the sim itself draws them. Prints the worst gap per
     * step; returns how many steps exceed half a pixel. {@code apparent} turns the light-time view
     * on first, as if the user had pressed T before starting.
     */
    int alignCheck(boolean apparent) {
        LessonHost h = new LessonHost();
        double[] o = new double[4];
        int bad = 0;
        for (int li = 0; li < lessonStudio.lessonCount(); li++) {
            if (apparent && li == 0) { apparentPositions = true; updateEphemeris(); }   // the user pressed T before starting
            lessonStudio.startLesson(li);
            for (int k = 0; k < lessonStudio.stepCount(); k++) {
                lessonStudio.goStep(k);
                cutShot();                                               // no intro: the step's own framing
                for (int fr = 0; fr < 60; fr++) advanceFrame(1 / 30.0);
                if (lessonStudio.skyStep()) continue;
                double worst = 0;
                String worstWhat = "";
                lessonSteer = false;                                     // hold the angles we set
                for (int yaw = 0; yaw < 360; yaw += 30)
                    for (int pitch = 0; pitch <= 180; pitch += 30) {
                        setViewYaw(Math.toRadians(yaw));
                        setViewPitch(Math.toRadians(pitch));
                        for (int i = 0; i < NAMES.length; i++) {
                            if (!planetVisible[i]) continue;
                            double wx = planetX[i] + sunBarycenterX, wy = planetY[i] + sunBarycenterY, wz = planetZ[i];
                            double[] st = h.stateAt(NAMES[i], simTimeSec);
                            if (inFront(wx, wy, wz) && h.project(st[0], st[1], st[2], o)) {
                                double d = Math.hypot(o[0] - projX(wx, wy, wz), o[1] - projY(wx, wy, wz));
                                if (d > worst) { worst = d; worstWhat = NAMES[i] + String.format(" at yaw %d pitch %d, %.0f km apart in 3-D, t=%.0f vs ephem", yaw, pitch,
                                        Math.hypot(Math.hypot(st[0] + sunBarycenterX - wx, st[1] + sunBarycenterY - wy), st[2] - wz) / 1e3, simTimeSec); }
                            }
                            // The orbit ring a lesson draws (planetOrbit) against the ring the sim draws.
                            double[] ring = planetOrbitPoint(i, oscEanom[i] + 1.0), lr = h.planetOrbit(i, oscEanom[i] + 1.0);
                            if (inFront(ring[0] + sunBarycenterX, ring[1] + sunBarycenterY, ring[2]) && h.project(lr[0], lr[1], lr[2], o)) {
                                double d = Math.hypot(o[0] - projX(ring[0] + sunBarycenterX, ring[1] + sunBarycenterY, ring[2]),
                                                      o[1] - projY(ring[0] + sunBarycenterX, ring[1] + sunBarycenterY, ring[2]));
                                if (d > worst) { worst = d; worstWhat = NAMES[i] + "'s orbit ring" + String.format(" at yaw %d pitch %d", yaw, pitch); }
                            }
                            for (int m = 0; m < MOON_NAMES[i].length; m++) {
                                double[] rel = moonRelPos(i, m);
                                double mx = wx + rel[0], my = wy + rel[1], mz = wz + rel[2];
                                double[] ms = h.stateAt(MOON_NAMES[i][m], simTimeSec);
                                if (inFront(mx, my, mz) && h.project(ms[0], ms[1], ms[2], o)) {
                                    double d = Math.hypot(o[0] - projX(mx, my, mz), o[1] - projY(mx, my, mz));
                                    if (d > worst) { worst = d; worstWhat = MOON_NAMES[i][m] + String.format(" at yaw %d pitch %d", yaw, pitch); }
                                }
                            }
                        }
                    }
                if (worst > 0.5) bad++;
                System.out.printf("%-6s %7.2f px  %s%s%n", worst > 0.5 ? "OFF" : "ok", worst, lessonStudio.where(),
                        worst > 0.5 ? "   (worst: " + worstWhat + ")" : "");
            }
        }
        System.out.println(bad + " step(s) misaligned by more than 0.5 px");
        return bad;
    }

    /** The simulation as seen by the lessons (see {@link LessonStudio.Host}). */
    final class LessonHost implements LessonStudio.Host {
        public int planet(String name) {
            for (int i = 0; i < NAMES.length; i++) if (NAMES[i].equals(name)) return i;
            return -1;
        }
        public void showOnly(String smallBody, String... planets) {
            java.util.Arrays.fill(planetVisible, false);
            for (String n : planets) { int i = planet(n); if (i >= 0) planetVisible[i] = true; }
            lessonOnlyBody = smallBody;
            showAsteroidBelt = showKuiperBelt = showIceLines = false;
            showComets = showAsteroids = showDistantBodies = false;
        }
        public void setOrbits(boolean orbits, boolean labels) { showPlanetOrbits = orbits; showLabels = labels; }
        public void setTime(double s) {
            simulationPaused = s <= 0;
            if (s > 0) setTimeScaleAndSync(s);
            updateTimeScaleLabel();
        }
        public double timeScale() { return simulationPaused ? 0 : timeScale; }
        public void goToDate(int y, int m, int d) { SolarSystemSimulation.this.goToDate(java.time.LocalDateTime.of(y, m, d, 12, 0)); }
        public String dateString() { return simDateString(); }
        public double simTime() { return simTimeSec; }
        public void aim(double[] goal) {
            followingPlanet = followingMoon = false;
            cameraFocusIndex = cameraFocusMoon = -1;
            selectedPlanet = selectedMoon = -1;
            cameraIsApproaching = moonCameraIsApproaching = false;
            autoZoomEnabled = false;
            lessonAimGoal = goal.clone();
            if (lessonAimBody != null) lessonCamOffZ = camZ;   // continue smoothly from the followed body's height
            lessonAimBody = null;
            if (!lessonSteer) lessonFlight = null;              // the user moved the view: start afresh from there
            lessonSteer = lessonRetarget = true;
        }
        public double sunRadiusM() { return SUN_RADIUS_M; }

        // The lessons draw the ellipse a body is on right now: its osculating orbit.
        public double planetA(int i) { return oscA[i]; }
        public double planetEcc(int i) { return oscE[i]; }
        public double planetEccAnomaly(int i) { return oscEanom[i]; }
        public double[] planetOrbit(int i, double E) { return planetOrbitPoint(i, E); }
        private SmallBody body(String name) {
            for (SmallBody sb : smallBodies) if (sb.name.equals(name)) return sb;
            throw new IllegalArgumentException("no small body " + name);
        }
        public double bodyA(String n) { return body(n).aM; }
        public double bodyEcc(String n) { return body(n).ecc; }
        public double bodyEccAnomaly(String n) { return body(n).eccAnom; }
        public double[] bodyOrbit(String n, double E) {
            SmallBody sb = body(n);
            return keplerXYZ(sb.aM, sb.ecc, E, sb.inclRad, sb.omegaRad, sb.varpiRad);
        }

        public boolean project(double x, double y, double z, double[] o) {
            double wx = x + sunBarycenterX, wy = y + sunBarycenterY;
            if (!inFront(wx, wy, z)) return false;
            o[0] = projX(wx, wy, z);
            o[1] = projY(wx, wy, z);
            o[2] = cameraDistanceMeters() - viewDepth(wx, wy, z);
            o[3] = perspScaleAt(wx, wy, z);
            return true;
        }
        public double[] eye() {
            double d = cameraDistanceMeters();
            return new double[]{camX - sunBarycenterX + viewSinY * viewSinP * d,
                                camY - sunBarycenterY + viewCosY * viewSinP * d,
                                camZ + viewCosP * d};
        }
        public double[] sunDisc() {
            double sx = sunBarycenterX, sy = sunBarycenterY;
            if (!inFront(sx, sy, 0)) return null;
            return new double[]{projX(sx, sy, 0), projY(sx, sy, 0), discRadiusPx(SUN_RADIUS_M, sx, sy, 0),
                                cameraDistanceMeters() - viewDepth(sx, sy, 0)};
        }

        // ---- dynamics, in the lessons' heliocentric world frame (m, m/s) ----

        /** Heliocentric ecliptic state (AU, AU/day) -> world {x, y, z, vx, vy, vz} (m, m/s). */
        private double[] world(double[] s) {
            double[] p = eclToWorld(s[0] * AU, s[1] * AU, s[2] * AU), v = eclToWorld(s[3] * AU / DAY, s[4] * AU / DAY, s[5] * AU / DAY);
            return new double[]{p[0], p[1], p[2], v[0], v[1], v[2]};
        }
        public double[] stateAt(String body, double t) {
            int i = planet(body);
            if (i >= 0) return world(planetStateAU(i, t));
            for (int p = 0; p < MOON_NAMES.length; p++)
                for (int m = 0; m < MOON_NAMES[p].length; m++) {
                    if (!MOON_NAMES[p][m].equals(body)) continue;
                    double[] w = world(planetStateAU(p, t));
                    double[] c = moonOffsetWorld(p, m, t), a = moonOffsetWorld(p, m, t - 30), b = moonOffsetWorld(p, m, t + 30);
                    return new double[]{w[0] + c[0], w[1] + c[1], w[2] + c[2],
                                        w[3] + (b[0] - a[0]) / 60, w[4] + (b[1] - a[1]) / 60, w[5] + (b[2] - a[2]) / 60};
                }
            throw new IllegalArgumentException("no body " + body);
        }
        public double[] systemBaryAt(String planetName, double t) {
            int i = planet(planetName);
            double[] s = planetStateAU(i, t), o = centreOffsetAU(i, t);
            if (o != null) {
                double[] a = centreOffsetAU(i, t - 60), b = centreOffsetAU(i, t + 60);
                for (int c = 0; c < 3; c++) { s[c] -= o[c]; s[3 + c] -= (b[c] - a[c]) / (120.0 / DAY); }
            }
            return world(s);
        }
        public double[] sunBaryAt(double t) {
            double[] s = new double[6 * NBodyEphemeris.N_BODIES];
            NBodyEphemeris.shared().heliocentric(Astro.ttSeconds(t), s);
            double total = NBodyEphemeris.GM_SUN;
            for (int i = 0; i < NBodyEphemeris.N_MASSIVE; i++) total += NBodyEphemeris.GM[i];
            double[] b = new double[6];
            for (int i = 0; i < NBodyEphemeris.N_MASSIVE; i++)
                for (int c = 0; c < 6; c++) b[c] -= NBodyEphemeris.GM[i] * s[6 * i + c] / total;
            return world(b);
        }
        public double gm(String body) {
            double k = AU * AU * AU / (DAY * DAY);           // AU³/day² -> m³/s²
            if (body.equals("Sun")) return NBodyEphemeris.GM_SUN * k;
            return NBodyEphemeris.GM[planet(body)] * k;
        }
        public void setBarycentric(boolean on) { barycentricFrame = on; computeBarycenter(); }
        public void aim(double[] goal, String follow) {
            aim(goal);
            lessonAimBody = follow;
            if (follow != null) {
                double[] b = lessonBodyWorld(follow);
                lessonCamOffX = camX - b[0];
                lessonCamOffY = camY - b[1];
                lessonCamOffZ = camZ - b[2];
            }
        }

        // ---- the sky from a place on Earth ----

        public void sky(boolean on) {
            SkyView sv = skyView();
            sv.lessonMode = on;
            if (on && !skyViewActive) { if (earthExplorerActive) exitEarthExplorer(); skyViewActive = true; }
            if (!on && skyViewActive) skyViewActive = false;
            if (!on) { lessonSkyGoal = null; lessonSkyTrack = null; }
        }
        public void skyPlace(String name, double lat, double lon, String zone) {
            skyView().setLocation(name, lat, lon, java.time.ZoneId.of(zone), false);
        }
        public void skyAim(double[] azAltFov) { skyAim(azAltFov, null); }
        public void skyAim(double[] goal, String track) {
            if (track == null || !track.equals(lessonSkyTrack)) lessonSkyTrackPrev = null;
            if (!lessonSteer || !java.util.Objects.equals(track, lessonSkyTrack)) lessonSkyFlight = null;
            lessonSkyGoal = goal.clone(); lessonSkyTrack = track; lessonSteer = lessonSkyRetarget = true;
        }
        public void skyLayers(boolean altAzGrid, boolean eqGrid, boolean constellations, boolean ground) {
            SkyView sv = skyView();
            sv.showAltAzGrid = altAzGrid; sv.showEqGrid = eqGrid;
            sv.showConstLines = sv.showConstNames = constellations;
            sv.showStarNames = true;
            sv.showGround = ground;
            sv.showEcliptic = false;
        }
        public void skyOptics(double limitMag, double apertureMm, java.util.function.DoublePredicate starFilter) {
            SkyView sv = skyView();
            sv.limitOverride = limitMag; sv.apertureMm = apertureMm; sv.starFilter = starFilter;
        }
        public void skyAir(double density) { skyView().airDensity = density; }
        public void skyNorthUp(boolean on) { skyView().northUp = on; }
        public double[] skyBody(String name) { return skyView().bodyInfo(name, simTimeSec); }
        public double[] skyBodyAt(String name, double t) { return skyView().bodyInfo(name, t); }
        public double[] skyEnu(String name) { return skyView().enuOf(name, simTimeSec); }
        public double[] skyEnuRaDec(double raH, double decDeg) { return skyView().enuOfRaDec(raH, decDeg, simTimeSec); }
        public boolean skyProject(double[] enu, double[] out) { return skyView().projectEnu(enu, out); }
        public double skyLst() { return skyView().lstHours(simTimeSec); }
        public double skyLat() { return skyView().latDeg; }
        public double skyLimit() { return skyView().limitMag(simTimeSec); }
        public double skySunAlt() { return skyView().sunAltDeg(simTimeSec); }
        public double skyEclipsed() { return skyView().eclipsed(simTimeSec); }
        public double[] skyRiseTransitSet(String name) { return skyView().riseTransitSetOf(name, simTimeSec); }
        public String skyLocalTime() { return skyView().localTimeOf(simTimeSec); }
        public String skyClock(double simSec) { return skyView().clockOf(simSec); }
        public void goToUTC(int y, int mo, int d, int h, int mi) {
            SolarSystemSimulation.this.goToDate(java.time.LocalDateTime.of(y, mo, d, h, mi));
        }

        // ---- cinematic steps ----
        public boolean playIntro(String script, java.util.function.Consumer<Boolean> done) {
            return playShot(script, "intro", null, null, done);
        }
        public void cutIntro() { cutShot(); }
        public void glideTo(double simSec, double seconds) { SolarSystemSimulation.this.glideTo(simSec, seconds); }
        public boolean gliding() { return SolarSystemSimulation.this.gliding(); }
        public void exposure(double ev, double auto) { setLessonExposure(ev, auto); }
        public double exposureEv() { return restEv(); }
        public void skyDarkAdapt(double tauSec) { skyView().darkAdaptTau = tauSec; }
    }

    /** Body a lesson's camera goal is centred on (its centre moves with it), or null. */
    private String lessonAimBody;
    /**
     * The lesson camera's eased offset (m) from {@link #lessonAimBody}; the z part is the height of
     * the view centre (goal element 5) above the body, or above the ecliptic when nothing is followed.
     */
    private double lessonCamOffX, lessonCamOffY, lessonCamOffZ;

    /**
     * World position (m) of a body a lesson follows: a planet, "Sun", "Moon", any planet's moon
     * by name, or "bary:Pluto" for a planet system's barycentre.
     */
    private double[] lessonBodyWorld(String name) {
        if (name.startsWith("bary:")) {
            int i = java.util.Arrays.asList(NAMES).indexOf(name.substring(5));
            double[] o = centreOffsetAU(i, bodyTime(i));
            double[] w = o == null ? new double[3] : eclToWorld(o[0] * AU, o[1] * AU, o[2] * AU);
            return new double[]{planetX[i] + sunBarycenterX - w[0], planetY[i] + sunBarycenterY - w[1], planetZ[i] - w[2]};
        }
        double[] w = bodyWorld(name);
        if (w != null) return w;
        for (int p = 0; p < MOON_NAMES.length; p++)
            for (int m = 0; m < MOON_NAMES[p].length; m++)
                if (MOON_NAMES[p][m].equals(name)) {
                    double[] rel = moonRelPos(p, m);
                    return new double[]{planetX[p] + sunBarycenterX + rel[0], planetY[p] + sunBarycenterY + rel[1], planetZ[p] + rel[2]};
                }
        return new double[]{sunBarycenterX, sunBarycenterY, 0};
    }
    /** A lesson's sky-view goal {azimuth°, altitude°, field°}, eased toward until the user takes the view. */
    private double[] lessonSkyGoal;
    /** Body the lesson's sky view tracks, like a telescope's drive (the goal is then an offset from it), or null. */
    private String lessonSkyTrack;

    /** The sky view's timed move to a new goal, or null once it has arrived. */
    private ZoomPath lessonSkyFlight;
    /** Where the sky move started, {azimuth°, altitude°, field°}, measured from the tracked body like the goal. */
    private double[] lessonSkyFrom, lessonSkyTo;
    private boolean lessonSkyRetarget;

    /** Unit east-north-up vector of an {azimuth°, altitude°} direction. */
    private static double[] enu(double azDeg, double altDeg) {
        double az = Math.toRadians(azDeg), alt = Math.toRadians(altDeg);
        return new double[]{Math.cos(alt) * Math.sin(az), Math.cos(alt) * Math.cos(az), Math.sin(alt)};
    }
    /** Angle (degrees) between two {azimuth°, altitude°} directions. */
    private static double skyAngle(double[] a, double[] b) {
        double[] p = enu(a[0], a[1]), q = enu(b[0], b[1]);
        double c = p[0] * q[0] + p[1] * q[1] + p[2] * q[2];
        double[] x = {p[1] * q[2] - p[2] * q[1], p[2] * q[0] - p[0] * q[2], p[0] * q[1] - p[1] * q[0]};
        return Math.toDegrees(Math.atan2(Math.sqrt(x[0] * x[0] + x[1] * x[1] + x[2] * x[2]), c));
    }

    /**
     * Move the sky view toward the lesson's goal: a new goal is flown to on a {@link ZoomPath}
     * along the great circle (widening the field first when the target is far outside it), then
     * small changes are eased with the pan measured in fields of view. A tracked body is followed
     * like a telescope's clock drive: once the view has swung onto it, it stays locked on however
     * fast the sky turns.
     */
    private void steerLessonSky(double dtReal) {
        SkyView sv = skyView();
        double[] cur = sv.view();
        double baz = 0, balt = 0;
        if (lessonSkyTrack != null) {
            double[] b = sv.bodyInfo(lessonSkyTrack, simTimeSec);
            if (b != null) { baz = b[1]; balt = b[0]; }
        }
        double[] goal = {lessonSkyGoal[0] + baz, lessonSkyGoal[1] + balt, Math.max(0.02, Math.min(200, lessonSkyGoal[2]))};
        if (lessonSkyRetarget) {
            lessonSkyRetarget = false;
            double[] flyingTo = lessonSkyFlight == null ? null : new double[]{lessonSkyTo[0] + baz, lessonSkyTo[1] + balt, lessonSkyTo[2]};
            boolean flyingThere = flyingTo != null && skyAngle(flyingTo, goal) < 0.15 * goal[2]
                    && Math.abs(Math.log(goal[2] / flyingTo[2])) < 0.25;
            if (!flyingThere && (skyAngle(cur, goal) > 0.15 * Math.min(cur[2], goal[2]) || Math.abs(Math.log(goal[2] / cur[2])) > 0.25)) {
                lessonSkyFlight = new ZoomPath(skyAngle(cur, goal), cur[2], goal[2]);
                lessonSkyFrom = new double[]{cur[0] - baz, cur[1] - balt, cur[2]};
                lessonSkyTo = new double[]{goal[0] - baz, goal[1] - balt, goal[2]};
            } else if (!flyingThere) lessonSkyFlight = null;
        }
        if (lessonSkyFlight != null) {
            boolean done = lessonSkyFlight.advance(dtReal);
            double p = lessonSkyFlight.pan();
            // Slerp between the two ends, both carried along with the tracked body.
            double[] a = enu(lessonSkyFrom[0] + baz, lessonSkyFrom[1] + balt), z = enu(lessonSkyTo[0] + baz, lessonSkyTo[1] + balt);
            double th = Math.toRadians(skyAngle(new double[]{lessonSkyFrom[0] + baz, lessonSkyFrom[1] + balt},
                    new double[]{lessonSkyTo[0] + baz, lessonSkyTo[1] + balt}));
            double wa = th < 1e-9 ? 1 - p : Math.sin((1 - p) * th) / Math.sin(th), wz = th < 1e-9 ? p : Math.sin(p * th) / Math.sin(th);
            double[] d = {wa * a[0] + wz * z[0], wa * a[1] + wz * z[1], wa * a[2] + wz * z[2]};
            double alt = Math.toDegrees(Math.atan2(d[2], Math.hypot(d[0], d[1])));
            double az = Math.hypot(d[0], d[1]) < 1e-12 ? cur[0] : Math.toDegrees(Math.atan2(d[0], d[1]));
            sv.look(az, alt);
            sv.setFov(lessonSkyFlight.width());
            if (done) lessonSkyFlight = null;
            return;
        }
        double k = 1 - Math.exp(-5.0 * dtReal);
        double fov = Math.exp(Math.log(cur[2]) + Math.log(goal[2] / cur[2]) * k);
        double keep = (1 - k) * Math.min(1, fov / cur[2]);        // the same share of the field each frame
        sv.look(goal[0] - Math.IEEEremainder(goal[0] - cur[0], 360) * keep, goal[1] - (goal[1] - cur[1]) * keep);
        sv.setFov(fov);
    }

    /** The tracked body's {altitude°, azimuth°} last frame, for the clock drive. */
    private double[] lessonSkyTrackPrev;

    /** Clock drive: turn the view with the tracked body as the sky rotates (also while the user aims). */
    private void driveLessonSky() {
        SkyView sv = skyView();
        double[] b = sv.bodyInfo(lessonSkyTrack, simTimeSec);
        if (b == null) return;
        if (lessonSkyTrackPrev != null) {
            double[] cur = sv.view();
            sv.look(cur[0] + Math.IEEEremainder(b[1] - lessonSkyTrackPrev[1], 360), cur[1] + b[0] - lessonSkyTrackPrev[0]);
        }
        lessonSkyTrackPrev = new double[]{b[0], b[1]};
    }
    /* ==============================
       SPACECRAFT MISSIONS (played back inside this view)
       ============================== */
    /** Plays spacecraft missions: trails, markers, the mission panel, auto camera and pacing. */
    final MissionPlayer missionPlayer = new MissionPlayer(new MissionHost());

    /** Docked transfer planner and sky-events panels (created with the window; null head-less). */
    TransferPlanner transferPlanner;
    EventsPanel eventsPanel;

    /** Show one of the docked tool panels (or none), keeping the lesson panel as it is. */
    void showDockPanel(JComponent which) {
        if (transferPlanner != null) transferPlanner.setVisible(which == transferPlanner);
        if (eventsPanel != null) eventsPanel.setVisible(which == eventsPanel);
        if (which == transferPlanner && transferPlanner != null) transferPlanner.open();
        Container p = getParent();
        if (p != null) { p.revalidate(); p.repaint(); }
        repaint();
    }

    /** World position (m) of a body by name, as the scene draws it now. */
    double[] bodyWorld(String body) {
        if (body.equals("Sun")) return new double[]{sunBarycenterX, sunBarycenterY, 0};
        if (body.equals("Moon")) {
            double[] rel = moonRelPos(EARTH_INDEX, 0);
            return new double[]{planetX[EARTH_INDEX] + sunBarycenterX + rel[0],
                    planetY[EARTH_INDEX] + sunBarycenterY + rel[1], planetZ[EARTH_INDEX] + rel[2]};
        }
        for (int i = 0; i < NAMES.length; i++)
            if (NAMES[i].equals(body)) return new double[]{planetX[i] + sunBarycenterX, planetY[i] + sunBarycenterY, planetZ[i]};
        return null;
    }

    /** A mission's glide back from an event's shot: its progress (1 = none), the view's offset from the craft and zoom when it began. */
    private double blendT = 1, blendZoom;
    private double[] blendOff;

    /** The simulation as seen by the mission player. */
    final class MissionHost implements MissionPlayer.Host {
        public double simTime() { return simTimeSec; }
        public void jumpTo(double s) { goToSimTime(s); }
        public double timeScale() { return timeScale; }
        public void setTimeScale(double s) { setTimeScaleAndSync(s); }
        public boolean paused() { return simulationPaused; }
        public void setPaused(boolean p) { simulationPaused = p; updateTimeScaleLabel(); }
        public double[] centreWorld(String body) { return bodyWorld(body); }
        public boolean project(double wx, double wy, double wz, double[] out) {
            if (!inFront(wx, wy, wz)) return false;
            out[0] = projX(wx, wy, wz);
            out[1] = projY(wx, wy, wz);
            return true;
        }
        public int width() { return getWidth(); }
        public int height() { return getHeight(); }
        public void aimCamera(double wx, double wy, double wz, double radius, double dtReal) {
            followingPlanet = followingMoon = false;
            cameraFocusIndex = cameraFocusMoon = -1;
            cameraIsApproaching = moonCameraIsApproaching = false;
            autoZoomEnabled = false;
            double zoom = radius > 0 ? 0.40 * Math.max(1, Math.min(getWidth(), getHeight())) / (radius * METERS_TO_PIXELS) : currentZoom;
            if (blendT < 1) {
                // Back from an event's shot: glide from where it left the view onto the craft.
                if (blendOff == null) blendOff = new double[]{camX - wx, camY - wy, camZ - wz};
                blendT = Math.min(1, blendT + dtReal / 1.6);
                double e = LessonStudio.smooth(blendT), k = 1 - e;
                wx += blendOff[0] * k; wy += blendOff[1] * k; wz += blendOff[2] * k;
                zoom = Math.exp(Math.log(blendZoom) + Math.log(zoom / blendZoom) * e);
            }
            camX = moonCamX = wx; camY = moonCamY = wy; camZ = wz;
            if (radius > 0 || blendT < 1) {
                currentZoom = zoom;
                targetZoom = currentZoom;
            }
        }
        public boolean playShot(String script, double start, String title, String subtitle, Runnable done) {
            return SolarSystemSimulation.this.playShot(script, "event", start, title, subtitle, completed -> {
                blendT = 0;
                blendOff = null;
                blendZoom = currentZoom;
                done.run();
            });
        }
        public void ensureVisible(String... bodies) {
            for (String b : bodies) for (int i = 0; i < NAMES.length; i++) if (NAMES[i].equals(b)) planetVisible[i] = true;
            showOnlySelected = false;
            updateTreeVisibility();
        }
        public void missionEnded() { repaint(); }
    }

    /** Whether search bar and sidebar are currently visible */
    private boolean uiPanelsVisible = true;
    /** Text field used by the top search bar to jump to bodies */
    JTextField searchField;
    /** Popup list of name suggestions for the search field */
    JPopupMenu searchSuggestionsPopup;
    /** List component that shows filtered planet/moon names */
    JList<String> searchSuggestionsList;
    /** Tree navigation of planets and moons */
    JTree bodyTree;
    /** Tree model for navigator */
    DefaultTreeModel bodyTreeModel;
    /** Root node of the tree */
    DefaultMutableTreeNode treeRootNode;
    /** Array of planet tree nodes */
    DefaultMutableTreeNode[] planetTreeNodes;
    /** Cached paths to planet nodes */
    TreePath[] planetTreePaths;
    /** Cached paths to moon nodes */
    TreePath[][] moonTreePaths;
    /** Guard to prevent recursive selection syncing */
    private boolean suppressTreeSelection;

    // ----- Time controls -----
    static final double TIME_SCALE_MIN = 1.0; // minimum 1.0 s/s
    private static final double TIME_SCALE_MAX = 100 * YEAR;
    static final int TIME_SLIDER_MIN = 0;
    static final int TIME_SLIDER_MAX = 1000;
    /** True when the simulation clock is paused */
    boolean simulationPaused = false;
    /** Slider used to adjust time scale linearly */
    JSlider timeScaleSlider;
    /** Label reflecting the current time scale and pause state */
    JLabel timeScaleLabel;
    /** Prevent slider event loops when syncing from code */
    boolean suppressTimeSliderEvents = false;
    /** Editable numeric field for the time-scale magnitude (paired with the unit combo). */
    JTextField timeScaleValueField;
    /** Dropdown selecting the unit the value field is expressed in (s/s, hr/s, day/s, ...). */
    JComboBox<String> timeScaleUnitCombo;
    /** Guards against feedback loops while syncing the value field / unit combo from code. */
    boolean suppressTimeFieldEvents = false;
    /** Selectable time-scale units and their length in real seconds; index-aligned. */
    static final String[] TS_UNIT_NAMES   = {"s/s", "min/s", "hr/s", "day/s", "week/s", "month/s", "yr/s"};
    private static final double[] TS_UNIT_SECONDS = {1.0, 60.0, 3600.0, DAY, 7 * DAY, 30 * DAY, YEAR};


    // ----- Scale ruler dragging -----
    /** Current X position of scale ruler (default bottom-left) */
    private int scaleRulerX = 20;
    /** Current Y position of scale ruler (default bottom-left) */
    private int scaleRulerY = -60; // Relative to bottom (negative)
    /** Whether scale ruler is being dragged */
    private boolean scaleDragging = false;
    /** Mouse offset when dragging scale ruler */
    private int scaleDragOffsetX = 0, scaleDragOffsetY = 0;

    // ----- Barycenter motion variables -----
    /** Sun's X position offset due to barycentric motion */
    private double sunBarycenterX = 0.0;
    /** Sun's Y position offset due to barycentric motion */
    private double sunBarycenterY = 0.0;
    /**
     * When true the whole system is drawn in the barycentric frame, so the Sun (and
     * with it every Sun-centred orbit ring) performs its real reflex wobble around the
     * system barycentre. Off by default: in a barycentric frame that wobble — ~1.2 M km,
     * dominated by Jupiter+Saturn — makes the Sun and all orbit rings visibly swing at
     * high time-acceleration, which reads as the planets "oscillating off their orbits".
     * With it off the Sun is fixed at the origin (heliocentric frame) and planets glide
     * on perfectly stationary rings.
     */
    boolean barycentricFrame = false;

    /** Toggle: auto-adjust zoom when following bodies */
    private boolean autoZoomEnabled = false;
    /** Target zoom level (auto-computed) */
    private double targetZoom = 1.0;
    /** Current zoom level (smoothly interpolated) */
    double currentZoom = 1.0;
    /** Speed of zoom interpolation (higher = faster) */
    private static final double ZOOM_SPEED = 10.0;
    private int zoomMode = 0;                   // 0=Planet, 1=Orbit, 2=Manual

    /* ==============================
       EARTH EXPLORER  ("Google Earth" mode)
       ==============================
       A self-contained, offline pan/zoom globe you drop into when you zoom into
       Earth. It orthographically ray-casts the full-resolution Earth map centred
       on a geographic point (geLat/geLon) at an arbitrary zoom (geZoom): far out
       it reads as a globe hanging in space, and as you zoom in the visible cap
       flattens into a smooth, keep-zooming-forever ground view — like Google
       Earth, but sampled from the local textures with no network. */
    /** Active while zoomed into Earth's surface. */
    boolean earthExplorerActive = false;

    /* ==============================
       SKY FROM EARTH (planetarium)
       ============================== */
    /** The planetarium view of the real sky from a place on Earth (see {@link SkyView}). */
    SkyView skyView;
    boolean skyViewActive = false;

    SkyView skyView() {
        if (skyView == null) {
            skyView = new SkyView(new SkyView.Host() {
                public double simTimeSec() { return simTimeSec; }
                public void repaint() { SolarSystemSimulation.this.repaint(); }
                public Component component() { return SolarSystemSimulation.this; }
                public void goToNow() { goToDate(java.time.LocalDateTime.now(java.time.ZoneOffset.UTC)); }
            });
        }
        return skyView;
    }

    /** Switch the canvas to the sky as seen from the observer's location. */
    void enterSkyView() {
        if (earthExplorerActive) exitEarthExplorer();
        skyView();
        skyViewActive = true;
        draggingView = false;
        requestFocusInWindow();
        repaint();
    }

    /** Look at the sky from a given place (e.g. the Earth Explorer's map centre). */
    void enterSkyViewAt(String name, double lat, double lon) {
        skyView().setLocation(name, lat, lon);
        enterSkyView();
    }

    void exitSkyView() {
        skyViewActive = false;
        repaint();
    }
    /** Geographic point (deg) under the centre of the explorer view. */
    private double geLat = 20.0, geLon = 0.0;
    /** Zoom: 1.0 ≈ whole globe fits the frame; grows without bound as you zoom in. */
    private double geZoom = 1.0, geTargetZoom = 1.0;
    /** Entry/exit zoom: zooming back out past this leaves the explorer for the solar view. */
    private static final double GE_MIN_ZOOM = 0.50;
    /** Deep enough for street level once satellite tiles kick in (bounded only by over-zoom blur). */
    private static final double GE_MAX_ZOOM = 5.0e5;
    /** Cross-fade band (in geZoom) from the local-texture globe to the streamed satellite tiles.
     *  geZoom ≈ 2·R_earth / (view-width); 3.3 ≈ 3900 km across, 5.8 ≈ 2200 km — so satellite
     *  imagery starts fading in around a ~3000 km-wide view and is fully in a bit closer. */
    private static final double GE_GLOBE_MAX = 3.3;    // below: pure globe
    private static final double GE_TILE_MIN  = 5.8;    // above: pure tiles (globe ray-cast skipped)
    /** Smooth fly-in transition when entering the explorer (0→1). */
    private double geTransition = 0.0;
    /** Screen-roll (rad) of Earth's axial tilt at the moment of entry, straightened to north-up
     *  as you zoom in — so the hand-off keeps the tilted globe and only levels out on the way down. */
    private double geRoll0 = 0.0;
    /** Index of the body the explorer shows (Earth). */
    private static final int EARTH_INDEX = 2;
    /** Full-resolution Earth maps for the explorer (loaded once, uncapped by the 2K sim cap). */
    private int[] geDiffuse, geNight, geClouds;
    private int geDiffW, geDiffH, geNightW, geNightH, geCloudW, geCloudH;
    private boolean geTexTried = false;
    /** Reused offscreen raster the globe is ray-cast into (scaled to the panel on blit). */
    private BufferedImage geBuf;
    private int geBufW = -1, geBufH = -1;
    /** Cached on-screen radius (internal-buffer px) of the globe last frame, for pan scaling. */
    private double geLastRadiusPx = 1.0;
    /** Ray-cast cache: reuse the last raster when the view + lighting are unchanged (idle frames). */
    private boolean geBufValid = false;
    private double geRLat, geRLon, geRZoom, geRSunX, geRSunY, geRSunZ;
    private boolean geRShade, geRNight, geRClouds;
    /** Sim time the cached raster's eclipse shadow was drawn for (NaN: no shadow on it). */
    private double geREclT = Double.NaN;

    // ---- Solar eclipses on the explorer globe (see SolarEclipse) ----
    /** The solar eclipse around the current date, once computed (background thread). */
    private volatile SolarEclipse.Path eclPath;
    /** Syzygy the path was (or is being) computed for, so each eclipse is computed once. */
    private double eclPathFor = Double.NaN;
    private volatile boolean eclComputing;
    /** Next solar eclipse at or after {@link #eclCheckedFrom} (cached search). */
    private double eclCheckedFrom = Double.NaN, eclNextAt = Double.NaN;
    /** Local circumstances at the map centre, cached by place and path. */
    private double[] eclLocal;
    private double eclLocalLat = Double.NaN, eclLocalLon = Double.NaN;
    private SolarEclipse.Path eclLocalPath;

    // ---- Satellite tile streaming (Esri World Imagery, Web-Mercator XYZ) for street-level zoom ----
    // Three transparent-overlay layers, each {z}/{y}/{x}, 256 px tiles: satellite base, place +
    // boundary labels, and road/transport labels — the "Google Maps hybrid" stack.
    private static final int LYR_IMAGERY = 0, LYR_PLACES = 1, LYR_ROADS = 2;
    private static final String[] GE_LAYER_URL = {
        "https://server.arcgisonline.com/ArcGIS/rest/services/World_Imagery/MapServer/tile/",
        "https://services.arcgisonline.com/arcgis/rest/services/Reference/World_Boundaries_and_Places/MapServer/tile/",
        "https://services.arcgisonline.com/arcgis/rest/services/Reference/World_Transportation/MapServer/tile/",
    };
    private static final String GE_TILE_ATTRIB = "Imagery © Esri, Maxar, Earthstar Geographics";
    /** Overlay place/road labels on the satellite map (toggle with L in the explorer). */
    private boolean geLabels = true;
    /** Reused low-res buffer for the day/night terminator drawn over the tiles. */
    private BufferedImage geLightBuf;
    private static final int GE_TILE_PX = 256;
    private static final int GE_MAX_TILE_Z = 19;                 // Esri World Imagery max detail
    private static final double GE_EARTH_CIRC = 2 * Math.PI * 6_378_137.0;   // WGS84 equator (m)
    /** In-memory LRU tile cache (bounded) shared with the fetch workers. */
    private final Map<Long, BufferedImage> tileCache =
            Collections.synchronizedMap(new LinkedHashMap<>(1024, 0.75f, true) {
                @Override protected boolean removeEldestEntry(Map.Entry<Long, BufferedImage> e) {
                    return size() > 768;
                }
            });
    private final Set<Long> tileLoading = ConcurrentHashMap.newKeySet();
    private final Set<Long> tileFailed = ConcurrentHashMap.newKeySet();
    private ExecutorService tilePool;      // parallel fetch workers (LIFO: newest view first)
    private ExecutorService tileDiskPool;  // off-thread disk-cache writes (kept off the fetch path)
    private HttpClient tileHttp;           // shared HTTP/2 client: connection reuse + multiplexing
    private File tileCacheDir;
    private volatile boolean tilesReachable = true;   // flips false after repeated network failures
    private int tileFailStreak = 0;

    // ----- Educational overlays (Education > Overlays) -----
    boolean showKeplersLaw = false;     // Show Kepler's 3rd Law calculations
    boolean showPerihelionAphelion = false; // Highlight perihelion/aphelion points
    boolean showVelocityVectors = false;    // Show velocity vectors on planets
    boolean showVelocityComparison = false; // Show velocity comparison at perihelion vs aphelion

    // ----- UI Size Settings -----
    enum UISize { SMALL, NORMAL, LARGE }
    UISize uiSize = UISize.NORMAL;  // Default to normal (previously small)

    // ----- Orbit visibility thresholds -----
    /** Zoom level at which orbits become visible */
    private static final double ORBIT_VISIBLE_ZOOM = 5.0;

    /* ==============================
       SIMULATION STATE
       ============================== */
    /** Time acceleration factor (1 = real-time, 1000 = 1000× faster) */
    double timeScale  = DAY;
    /** Total simulated time elapsed (seconds) */
    double simTimeSec = 0;
    /** Timestamp of last frame (nanoseconds) */
    private long   lastNanos;

    /* ==============================
       PLANET DATA (physical; orbits are integrated)
       ============================== */
    /** Names of celestial bodies */
    static final String[] NAMES = {
            "Mercury", "Venus", "Earth", "Mars",
            "Jupiter", "Saturn", "Uranus", "Neptune", "Pluto",
            "Ceres", "Haumea", "Eris"
    };

    /** Body type classification for orbit coloring (planet, gas_giant, dwarf_planet) */
    private static final String[] BODY_TYPE = {
            "planet", "planet", "planet", "planet",
            "gas_giant", "gas_giant", "gas_giant", "gas_giant", "dwarf_planet",
            "dwarf_planet", "dwarf_planet", "dwarf_planet"
    };

    /**
     * Nominal mean distance from the Sun (m) — used only to size the UI (orbit tessellation,
     * zoom framing). The real orbit is integrated (see {@link NBodyEphemeris}); its current
     * osculating elements are in {@link #oscA} etc.
     */
    private static final double[] A_METERS = {
            5.7909e10, 1.0821e11, 1.495978707e11, 2.2794e11,
            7.7854e11, 1.4298e12, 2.8725e12, 4.5045e12, 5.9064e12,
            2.766496 * AU, 42.909258 * AU, 68.139869 * AU
    };

    /** Physical radius (m) */
    static final double[] RADIUS_M = {
            2.439e6, 6.052e6, 6.371e6, 3.390e6,
            6.9911e7, 5.8232e7, 2.5362e7, 2.4622e7, 1.1883e6,
            4.697e5, 8.16e5, 1.163e6
    };

    /** Sun's radius (m) */
    private static final double SUN_RADIUS_M = 6.9634e8;

    /** Visual color for each planet */
    private static final Color[] COLORS = {
            new Color(169, 169, 169),   // Mercury – dark gray, rocky
            new Color(210, 180, 140),   // Venus – pale tan/yellowish beige
            new Color(81, 150, 208),    // Earth – bluish with some green tones
            new Color(188, 39, 50),     // Mars – reddish ochre
            new Color(255, 204, 102),   // Jupiter – light orange-brown (cloud bands)
            new Color(194, 178, 128),   // Saturn – muted golden tan
            new Color(173, 216, 230),   // Uranus – light cyan with a hint of green
            new Color(72, 118, 255),    // Neptune – deep azure blue
            new Color(233, 226, 214),   // Pluto – pale off-white/icy beige
            new Color(180, 200, 210),   // Ceres – muted light gray/blue
            new Color(210, 230, 255),   // Haumea – icy bluish-white
            new Color(190, 205, 220)    // Eris – cold pale blue-gray
    };

    /** Orbit colors based on body type */
    private static final java.util.Map<String, Color> ORBIT_COLORS_BY_TYPE = java.util.Collections.unmodifiableMap(
            new java.util.HashMap<>() {{
                put("planet", new Color(200, 100, 150, 100));          // Purple/magenta for terrestrial planets
                put("gas_giant", new Color(210, 170, 80, 100));        // Golden/tan for gas giants
                put("dwarf_planet", new Color(180, 140, 180, 100));    // Purple-gray for dwarf planets
            }}
    );

    static final double[] PLANET_MASS = {
            3.3011e23, 4.8675e24, 5.97237e24, 6.4171e23,
            1.8982e27, 5.6834e26, 8.6810e25, 1.02413e26, 1.303e22,
            9.3835e20, 4.006e21, 1.6466e22
    };

    /** Sidereal rotation period (hours); negative = retrograde spin. NASA fact sheets. */
    private static final double[] ROTATION_PERIOD_H = {
            1407.6, -5832.6, 23.9345, 24.6229,
            9.9250, 10.656, -17.24, 16.11, -153.29,
            9.07, 3.92, 25.9
    };

    /** Axial tilt / obliquity to orbit (deg). NASA fact sheets. */
    private static final double[] OBLIQUITY_DEG = {
            0.034, 177.36, 23.44, 25.19,
            3.13, 26.73, 97.77, 28.32, 122.53,
            4.0, 0.0, 0.0
    };

    // ============================================================================
    // IAU / WGCCRE (2015) rotation model for the eight planets (indices 0..7).
    //
    // The report fixes each body's orientation in inertial space with three angles:
    //   pole right ascension  a0 = A0 + A0_T * T        (deg, ICRF/J2000 equatorial)
    //   pole declination      d0 = D0 + D0_T * T        (deg)
    //   prime meridian        W  = W0 + WDOT * d         (deg, measured east from the
    //                                                     node of the ICRF equator)
    // with d = days of TT since J2000 and T = d / 36525 Julian centuries. Ẇ is the
    // true sidereal spin rate (negative = retrograde: Venus, Uranus). Small periodic
    // libration terms (Mercury, Neptune's sinN, Jupiter's magnetosphere wobble) are
    // dropped — well below the sim's other approximations. Values: Archinal et al.,
    // "Report of the IAU WGCCRE 2015", Celest. Mech. Dyn. Astron. 130:22 (2018).
    //
    // These anchor the on-screen spin to a REAL orientation datum: at any date the
    // sub-solar meridian rendered on a planet is the meridian the Sun truly stands
    // over, instead of an arbitrary phase. See iauSubSolarEastLon / bodySpinAngle.
    // ============================================================================
    /** Pole right ascension a0 at J2000 (deg) and its per-century rate. */
    private static final double[] IAU_RA0   = {281.0103, 272.76, 0.00,     317.269,  268.056595, 40.589, 257.311, 299.36};
    private static final double[] IAU_RA0_T = {  0.0,      0.0,  -0.641,    -0.106,   -0.006499,  -0.036,  0.0,     0.0 };
    /** Pole declination d0 at J2000 (deg) and its per-century rate. */
    private static final double[] IAU_DEC0   = {61.4155, 67.16, 90.00,   54.432,  64.495303, 83.537, -15.175, 43.46};
    private static final double[] IAU_DEC0_T = { 0.0,     0.0,  -0.557,  -0.061,   0.002413, -0.004,   0.0,    0.0 };
    /** Prime-meridian angle W at J2000 (deg) and its rate (deg/day); negative = retrograde. */
    private static final double[] IAU_W0   = {329.5988, 160.20, 190.147, 176.049863, 284.95,   38.90,   203.81,   253.18};
    private static final double[] IAU_WDOT = {  6.1385108, -1.4813688, 360.9856235, 350.891982443297, 870.5360000, 810.7939024, -501.1600928, 536.3128492};
    /** Obliquity of the ecliptic (deg) used to rotate the sim's ecliptic vectors into the ICRF equatorial frame the IAU pole is given in. */
    private static final double ECLIPTIC_OBLIQUITY_DEG = 23.43929111;

    /** Sidereal rotation of the Sun at the equator (hours). */
    private static final double SUN_ROTATION_H = 609.12;
    /** Moon (Luna) sidereal rotation (tidally locked) and obliquity to ecliptic. */
    private static final double MOON_ROTATION_H = 655.72;
    private static final double MOON_OBLIQUITY_DEG = 6.68;

    /* ==============================
       MOON DATA
       ============================== */
    /**
     * Mean semi-major axis of each moon about its planet (m). Nominal values for UI sizing and
     * the info panel; positions come from {@link MoonEphemeris} (Earth's Moon) and
     * {@link SatelliteEphemeris} (all others).
     */
    static final double[][] MOON_A_M = {
            {}, {}, {3.844e8},
            {9.377e6, 2.356e7},
            {4.217e8, 6.71e8, 1.07e9, 1.883e9},
            {1.222e9, 2.38e8, 5.27e8, 1.861e8, 2.946e8, 3.774e8, 3.561e9},
            {4.363e8, 5.835e8, 2.660e8, 1.913e8, 1.299e8},
            {3.547e8}, {1.9596e7}, {}, {}, {}
    };

    /** Moon sidereal orbital period (Earth days). */
    static final double[][] MOON_PERIOD_DAYS = {
            {}, {}, {27.321661},
            {0.318910, 1.26244},
            {1.769278, 3.551181, 7.154552, 16.689018},
            {15.94542, 1.370218, 4.518212, 0.942422, 1.887802, 2.736915, 79.3215},
            {8.706234, 13.46339, 4.144176, 2.520379, 1.413479},
            {5.876854}, {6.38723}, {}, {}, {}
    };

    /**
     * Mean radius of each moon (m), JPL / IAU values. (An earlier table mixed ratios to
     * Earth's radius with made-up ones and scaled them by the parent, drawing e.g. Io at
     * 20 000 km instead of 1 822 km; these are the real sizes.)
     */
    private static final double[][] MOON_RADIUS_M = {
            {}, {}, {1737.4e3},
            {11.08e3, 6.2e3},
            {1821.6e3, 1560.8e3, 2634.1e3, 2410.3e3},
            {2574.7e3, 252.1e3, 763.8e3, 198.2e3, 531.1e3, 561.4e3, 734.5e3},
            {788.9e3, 761.4e3, 584.7e3, 578.9e3, 235.8e3},
            {1353.4e3}, {606.0e3},
            {}, {}, {}
    };

    /**
     * Airless, dusty surfaces, shaded with the lunar-Lambert function (see
     * {@link LinearLight#photometric}): Mercury and the dwarf planets. Every moon but Titan is
     * one too. The planets with atmospheres keep Lambert — for Jupiter and Saturn the measured
     * Minnaert exponent in visible light is about 1, which is Lambert.
     */
    private static final boolean[] REGOLITH = {
            true, false, false, false,
            false, false, false, false, true,
            true, true, true
    };

    /**
     * Geometric albedo per body (NASA planetary fact sheets; for the dwarf planets the albedos
     * measured from their occultations and thermal emission): the brightness of its full disc. It
     * sets how much light a planet throws onto its moons and how bright each map is drawn (see
     * {@link #albedoGain}). Saturn's is its globe's, without the rings.
     */
    private static final double[] GEOM_ALBEDO = {
            0.142, 0.689, 0.434, 0.170,
            0.538, 0.499, 0.488, 0.442, 0.52,
            0.09, 0.51, 0.96
    };

    /**
     * Geometric albedo per moon, in {@link #MOON_NAMES} order (JPL's satellite physical
     * parameters). Iapetus is two-faced, 0.05 on its leading side and 0.5 on its trailing side,
     * and is given the mean of the two.
     */
    private static final double[][] MOON_GEOM_ALBEDO = {
            {}, {}, {0.12},
            {0.071, 0.068},
            {0.63, 0.67, 0.43, 0.22},
            {0.22, 1.375, 0.949, 0.962, 1.229, 0.998, 0.28},
            {0.35, 0.31, 0.26, 0.53, 0.32},
            {0.76}, {0.38}, {}, {}, {}
    };

    /** Names of moons per planet */
    static final String[][] MOON_NAMES = {
            {}, {}, {"Moon"},
            {"Phobos", "Deimos"},
            {"Io", "Europa", "Ganymede", "Callisto"},
            {"Titan", "Enceladus", "Rhea", "Mimas", "Tethys", "Dione", "Iapetus"},
            {"Titania", "Oberon", "Umbriel", "Ariel", "Miranda"},
            {"Triton"}, {"Charon"}, {}, {}, {}
    };

    /** Moon radius as a ratio of its parent planet's radius (the eclipse-shadow geometry's unit). */
    private static final double[][] MOON_SIZE_RATIO = new double[NAMES.length][];
    static {
        for (int i = 0; i < NAMES.length; i++) {
            MOON_SIZE_RATIO[i] = new double[MOON_RADIUS_M[i].length];
            for (int m = 0; m < MOON_RADIUS_M[i].length; m++) MOON_SIZE_RATIO[i][m] = MOON_RADIUS_M[i][m] / RADIUS_M[i];
        }
    }

    // ---- Read-only body data for the planetarium (SkyView) ----
    static int bodyCount() { return NAMES.length; }
    static String bodyName(int i) { return NAMES[i]; }
    static double bodyRadiusM(int i) { return RADIUS_M[i]; }
    static double moonRadiusM(int i, int m) { return MOON_RADIUS_M[i][m]; }

    /* ==============================
       ORBITAL STATE
       ============================== */
    /**
     * Osculating heliocentric elements of each planet's centre at the current sim time
     * (from {@link #updateEphemeris}): semi-major axis (m), eccentricity, inclination, node Ω,
     * longitude of perihelion ϖ, mean and eccentric anomaly (radians), and period (years).
     * These are the ellipse the planet is on right now — the orbit ring, the perihelion /
     * aphelion markers, Kepler's-law overlay and the lessons all use them.
     */
    private final double[] oscA = new double[NAMES.length], oscE = new double[NAMES.length],
            oscI = new double[NAMES.length], oscNode = new double[NAMES.length],
            oscVarpi = new double[NAMES.length], oscM = new double[NAMES.length],
            oscEanom = new double[NAMES.length], oscPeriodY = new double[NAMES.length];
    /** Translation (world, m) that puts each osculating ellipse through the planet's own centre. */
    private final double[] oscShift = new double[3 * NAMES.length];
    /** The massive bodies' system-barycentre states this frame (layout of {@link #ephemerisStates}). */
    private final double[] ephemBary = new double[6 * NBodyEphemeris.N_MASSIVE];

    /** Built-in catalog of real minor bodies (comets, asteroids, distant objects). */
    private final java.util.List<SmallBody> smallBodies = new java.util.ArrayList<>();
    boolean showComets = false;     // comets off by default (toggle in the Objects menu)
    boolean showAsteroids = false;  // asteroids / near-Earth objects off by default
    boolean showDistantBodies = false;  // far centaurs/TNOs off by default (huge orbits)
    boolean showSmallBodyLabels = true;

    /** Number of points to use when drawing orbits */
    private static final int ORBIT_RESOLUTION = 10000;

    /** Current world position of planets (m) */
    private final double[] planetX = new double[NAMES.length];
    private final double[] planetY = new double[NAMES.length];
    /** Height above the ecliptic reference plane (m); non-zero once orbits are inclined. */
    private final double[] planetZ = new double[NAMES.length];
    /** Distance from Sun (m) */
    private final double[] planetDistM = new double[NAMES.length];
    /** Orbital speed (km/s) */
    private final double[] planetSpeedKmS = new double[NAMES.length];

    /* ==============================
   SHADING SYSTEM
   ============================== */
    boolean shadingEnabled = true;
    /** Atmospheric limb glow (thin scattering shell on bodies with an atmosphere). */
    boolean showAtmosphere = true;

    /**
     * Exposure: the factor the bodies' linear light is scaled by before the display curve, as a
     * camera's exposure would (1 = the default look: a surface lit by the full Sun overhead shows
     * its map). Set by the cinematic renderer; see {@link Cinematic}.
     */
    double exposure = 1.0;
    /**
     * The interactive view's adaptation to the Sun (see {@link #sunAdaptation}): 1 unless the
     * Sun's disc fills the middle of the view. A cinematic sets its own exposure and leaves it 1.
     */
    double sunAdapt = 1;
    /** The exposure this frame is drawn with: {@link #exposure} times {@link #sunAdapt}. */
    double viewExposure() { return exposure * sunAdapt * bodyAdapt; }
    /** The Sun on screen this frame (view pixels): its glare, and whether it is drawn as a disc. */
    private boolean sunGlare, sunDisc;
    /** The Sun is drawn this frame as a shaded sphere (its photosphere), so air in front of it shows it bent (see SunBehind). */
    private boolean sunSphere;
    private double sunGX, sunGY, sunGR;
    /** Bodies drawn this frame in front of the Sun: they hide its light, or bend and dim it (see SunSight). */
    private final java.util.List<SunSight.Occluder> sunOccluders = new ArrayList<>();
    /** The unit view-frame direction from the eye to the Sun's centre this frame, and its angular radius. */
    private final double[] sunDir = {0, 0, -1};
    private double sunAlphaEye;

    /** The unit view-frame direction from the eye through the view point (x, y) px. */
    private double[] viewDir(double x, double y) {
        double f = skyFocalPx(), vx = (x - getWidth() / 2.0) / f, vy = -(y - getHeight() / 2.0) / f;
        double n = Math.sqrt(1 + vx * vx + vy * vy);
        return new double[]{vx / n, vy / n, -1 / n};
    }

    /**
     * Note a body drawn at (x, y) with outline radius r (view pixels) and its air (or null), if it
     * is in front of part of the Sun: as the cone it fills seen from the eye (see SunSight).
     */
    private void noteSunOccluder(double x, double y, double r, Atmosphere atmo) {
        if (!sunGlare) return;
        Lens lens = lensFor(x, y, r);
        if (!(lens.k < Double.POSITIVE_INFINITY)) return;
        Atmosphere.Limb limb = atmo != null && lens.k > 1.02 * (1 + atmo.top) ? atmo.limb() : null;
        double[] d = viewDir(x, y);
        SunSight.Occluder o = new SunSight.Occluder(d[0], d[1], d[2], lens.k, limb);
        if (SunSight.angle(d[0], d[1], d[2], sunDir[0], sunDir[1], sunDir[2]) < o.reach() + sunAlphaEye) sunOccluders.add(o);
    }
    /**
     * Light refracted into Earth's shadow for the next sphere drawn (see {@link UmbraLight}), or
     * null, and that sphere's radius in Earth radii; set just before drawing Earth's Moon.
     */
    private UmbraLight.Table nextUmbra;
    private double nextUmbraScale;
    /**
     * Sunlight at the next sphere drawn, relative to 1 AU from the Sun: (1 AU / r)². Set just
     * before drawing a planet or moon and used up by it; anything else drawn is lit as at 1 AU.
     */
    private double nextIrr = 1;
    /** The next sphere's map calibration ({@link #albedoGain}), set and used up with {@link #nextIrr}. */
    private double nextGain = 1;
    /** The view's exposure compensation for the light its bodies return (see {@link #bodyAdaptation}). */
    double bodyAdapt = 1;
    /** The exposure this view would have on its own, before a lesson's stops or a meter's ({@link #restEv}). */
    private double restExposure = 1;

    /**
     * How much brighter than its map a body is drawn, so its full disc has the measured geometric
     * albedo {@code p}: the maps are pictures, each stretched for display (Neptune's is five times
     * too dark, the Moon's nearly three times too bright), and only their colour and contrast are
     * kept. A map of mean reflectance A (luminance, by area) gives a full disc of albedo
     * (2/3)·A under Lambert's law and A under lunar-Lambert's, which is flat at full phase (see
     * {@link LinearLight#photometric}). Earth is built from measured layers (surface, clouds,
     * air) and keeps 1, as does a body of unknown albedo.
     */
    private double albedoGain(String key, double p, boolean regolith) {
        if (!(p > 0)) return 1;
        double[] a = mapAlbedo(key);
        double y = 0.2126 * a[0] + 0.7152 * a[1] + 0.0722 * a[2];
        return y > 1e-4 ? p / (y * (regolith ? 1 : 2.0 / 3)) : 1;
    }

    /** {@link #albedoGain} for planet {@code i} drawn with map {@code key}. */
    private double planetGain(int i, String key) {
        return i == EARTH_INDEX ? 1 : albedoGain(key, GEOM_ALBEDO[i], REGOLITH[i]);
    }

    /** The map planet {@code i} is drawn with (its own, or its flat colour). */
    private String planetMapKey(int i) {
        String k = NAMES[i].toLowerCase();
        return hasTexture(k) ? k : ensureFlatTexture(COLORS[i].getRGB());
    }

    /** The map moon {@code m} of planet {@code i} is drawn with. */
    private String moonMapKey(int i, int m) {
        String k = MOON_NAMES[i][m].toLowerCase();
        return hasTexture(k) ? k : ensureFlatTexture(i == 5 && m == 0 ? TITAN_FLAT_RGB : MOON_FLAT_RGB);
    }

    /** {@link #albedoGain} for moon {@code m} of planet {@code i}. */
    private double moonGain(int i, int m) {
        return albedoGain(moonMapKey(i, m), MOON_GEOM_ALBEDO[i][m], !(i == 5 && m == 0));
    }

    /**
     * The interactive view's exposure for the light its bodies return: 1 / q̄, q̄ the sunlight
     * ({@link #irradianceAt}) times the map's calibration ({@link #albedoGain}) averaged over the
     * bodies whose discs are on screen, weighted by how much of the screen each covers. A view of
     * one planet then looks as its map at 1 AU, as the eye adapts to what it looks at, while
     * bodies in the same view keep their true brightness ratio; the weights change smoothly as
     * the camera moves from one body to another. With no disc on screen it is 1. Scripts keep
     * their own exposure (the real light, metered by {@code exposure auto}).
     */
    private double bodyAdaptation() {
        int w = getWidth(), h = getHeight();
        double sw = 0, sq = 0;
        for (int i = 0; i < NAMES.length; i++) {
            if (isPlanetVisible(i)) continue;
            double x = planetX[i] + sunBarycenterX, y = planetY[i] + sunBarycenterY, z = planetZ[i];
            if (inFront(x, y, z)) {
                double pr = discRadiusPx(RADIUS_M[i], x, y, z);
                boolean symbol = lessonActive() && pr < (i == EARTH_INDEX ? 6.0 : 5.0);   // enlarged: lit as at 1 AU
                if (symbol) pr = i == EARTH_INDEX ? 6.0 : 5.0;
                double a = discScreenArea(projX(x, y, z), projY(x, y, z), pr, w, h);
                if (a > 0) { sw += a; sq += a * (symbol ? 1 : irradianceAt(x, y, z) * planetGain(i, planetMapKey(i))); }
            }
            if (currentZoom > 10)
                for (int m = 0; m < MOON_A_M[i].length; m++) {
                    double[] r = moonRelPos(i, m);
                    double mx = x + r[0], my = y + r[1], mz = z + r[2];
                    if (!inFront(mx, my, mz)) continue;
                    double a = discScreenArea(projX(mx, my, mz), projY(mx, my, mz),
                            discRadiusPx(MOON_RADIUS_M[i][m], mx, my, mz), w, h);
                    if (a > 0) { sw += a; sq += a * irradianceAt(mx, my, mz) * moonGain(i, m); }
                }
        }
        return sw > 0 && sq > 0 ? sw / sq : 1;
    }

    /** About how much of a w × h view a disc of radius r (px) at (x, y) covers; 0 for one under two pixels. */
    private static double discScreenArea(double x, double y, double r, int w, int h) {
        if (!(r > 2)) return 0;
        double x0 = Math.max(0, x - r), x1 = Math.min(w, x + r), y0 = Math.max(0, y - r), y1 = Math.min(h, y + r);
        return x1 > x0 && y1 > y0 ? (x1 - x0) * (y1 - y0) * (Math.PI / 4) : 0;
    }

    /** Sunlight at a world point relative to 1 AU: (1 AU / r)², r its distance from the Sun. */
    private double irradianceAt(double worldX, double worldY, double worldZ) {
        double dx = worldX - sunBarycenterX, dy = worldY - sunBarycenterY;
        double r2 = dx * dx + dy * dy + worldZ * worldZ;
        return r2 > 1 ? Astro.AU_M * Astro.AU_M / r2 : 1;
    }

    /** A cinematic frame: the scene only, without the HUD, the scale ruler or the info panels. */
    boolean cinematicFrame = false;
    /** While true, each frame measures its bodies' light before exposure into {@link #meterSums}. */
    boolean metering = false;
    /** Σ L, Σ L² and Σ L³ over the last frame's body pixels (L: luminance of the linear light, before exposure). */
    final double[] meterSums = new double[3];
    /**
     * The frame the meter is reading ({@link #meterFrame}, counted up each tick and each
     * head-less paint) and the one its sums were last cleared for. A wide window is painted by
     * Swing in strips, one {@code paintComponent} call each, and the strips of one frame must
     * add up: clearing the sums in every call left only the last strip's light (often bare sky),
     * so the exposure metered nothing and the highlight ceiling held nothing back.
     */
    private long meterFrame, meterCleared = -1;

    /** Start metering a new frame: the next paint clears the sums before it adds its light. */
    private void nextMeterFrame() { meterFrame++; }

    /** Add one block of pixels' light sums to the frame's meter (any thread). */
    void addMeter(double sumL, double sumL2, double sumL3) {
        synchronized (meterSums) { meterSums[0] += sumL; meterSums[1] += sumL2; meterSums[2] += sumL3; }
    }
    /** Mutual eclipse shadows between a planet and its moons (shadow transits + lunar eclipses). */
    boolean showEclipses = true;
    /** Emissive city lights on the night side of bodies with a night map (Earth). */
    boolean showNightLights = true;
    /** Rotating cloud layer on bodies with a cloud map (Earth). */
    boolean showClouds = true;
    /**
     * Draw the bodies of the 3-D view on the GPU ({@link GLSphereRenderer}, one pass per frame;
     * see {@link #beginGpuFrame}) instead of shading them per pixel on the CPU. On by default;
     * the CPU path stays as the fallback, used automatically if no GL context can be made.
     * Toggled by key <b>G</b> / the View menu; {@code -Dsss.cpu} starts on the CPU.
     */
    boolean gpuSpheres = System.getProperty("sss.cpu") == null;
    /** Lazily-created off-screen GPU sphere shader; null until first needed, then cached. */
    private GLSphereRenderer glSpheres;
    private boolean glSpheresTried = false;

    /** The GPU frame being recorded while the 3-D view paints, or null when bodies draw directly. */
    private GpuFrame gpuFrame;
    /** A GPU frame's canvas: the sky, then the bodies and the overlay blended in (device pixels). */
    private BufferedImage gpuCanvas;
    /** A GPU frame's overlay: everything painted after the sky (device pixels, premultiplied). */
    private BufferedImage gpuOverlay;
    /** False if a frame stopped before blending (and so clearing) its overlay. */
    private boolean gpuOverlayClean;
    private final java.util.List<Rectangle> gpuRects = new ArrayList<>();

    /** A frame being recorded: the screen it ends on (and its transform), its canvas and overlay. */
    private record GpuFrame(Graphics2D screen, AffineTransform at, Graphics2D canvas, Graphics2D overlay,
                            int[] canvasPx, int[] overlayPx, int w, int h, GLSphereRenderer gl) { }

    /**
     * Start recording the 3-D view's bodies for the GPU. The sky is painted next, into the
     * returned canvas; {@link #toGpuOverlay} then switches to an overlay the size of the view for
     * the rest of the scene, in which each body, when it is drawn, only clears its own disc —
     * the body itself goes to the GPU. {@link #endGpuFrame} lays the GPU's bodies over the sky
     * and the overlay over them, so whatever was painted before a body (its orbit line, a
     * farther body's markers) stays hidden behind it, and whatever came after shows on top —
     * the same back-to-front order as drawing everything in turn. Returns {@code screen}
     * unchanged (draw directly, on the CPU) when the GPU is off or unavailable.
     */
    private Graphics2D beginGpuFrame(Graphics2D screen) {
        gpuFrame = null;
        if (!gpuSpheres) return screen;
        GLSphereRenderer r = gpuRenderer();
        if (r == null || !r.isAvailable()) { gpuSpheres = false; return screen; }
        AffineTransform at = screen.getTransform();
        if (at.getShearX() != 0 || at.getShearY() != 0 || at.getScaleX() <= 0 || at.getScaleY() <= 0) return screen;
        double sx = at.getScaleX(), sy = at.getScaleY();
        int dw = (int) Math.ceil(getWidth() * sx), dh = (int) Math.ceil(getHeight() * sy);
        if (dw < 1 || dh < 1) return screen;
        if (gpuCanvas == null || gpuCanvas.getWidth() != dw || gpuCanvas.getHeight() != dh) {
            gpuCanvas = new BufferedImage(dw, dh, BufferedImage.TYPE_INT_RGB);
            gpuOverlay = new BufferedImage(dw, dh, BufferedImage.TYPE_INT_ARGB_PRE);
            gpuOverlayClean = true;
        }
        int[] ov = ((DataBufferInt) gpuOverlay.getRaster().getDataBuffer()).getData();
        if (!gpuOverlayClean) Arrays.fill(ov, 0);
        gpuOverlayClean = false;
        Graphics2D c = layerGraphics(gpuCanvas, screen, sx, sy), o = layerGraphics(gpuOverlay, screen, sx, sy);
        r.setExposure(viewExposure());
        r.setMetering(metering);
        r.begin(dw, dh);
        gpuFrame = new GpuFrame(screen, at, c, o,
                ((DataBufferInt) gpuCanvas.getRaster().getDataBuffer()).getData(), ov, dw, dh, r);
        return c;
    }

    /** Graphics for a frame layer, set up like {@code screen} but drawing in the layer's own device pixels. */
    private static Graphics2D layerGraphics(BufferedImage img, Graphics2D screen, double sx, double sy) {
        Graphics2D g = img.createGraphics();
        g.setRenderingHints(screen.getRenderingHints());
        g.scale(sx, sy);
        g.setClip(screen.getClip());
        g.setFont(screen.getFont());
        g.setPaint(screen.getPaint());
        g.setStroke(screen.getStroke());
        g.setBackground(screen.getBackground());
        g.setComposite(screen.getComposite());
        return g;
    }

    /** The sky is done: the rest of a GPU frame paints into its overlay (see {@link #beginGpuFrame}). */
    private Graphics2D toGpuOverlay(Graphics2D g2) {
        return gpuFrame != null ? gpuFrame.overlay() : g2;
    }

    /**
     * Draw the recorded frame (see {@link #beginGpuFrame}) onto the screen and return the screen
     * graphics to go on painting with. If the GPU fails, the frame's bodies are lost, the view
     * switches to the CPU and repaints.
     */
    private Graphics2D endGpuFrame(Graphics2D g2) {
        GpuFrame f = gpuFrame;
        if (f == null) return g2;
        gpuFrame = null;
        f.canvas().dispose();
        f.overlay().dispose();
        int[] cv = f.canvasPx(), ov = f.overlayPx();
        int w = f.w();
        boolean drawn = f.gl().end(gpuRects, cv, w);        // the bodies, blended straight onto the sky
        if (metering && drawn) { double[] m = f.gl().meter(); addMeter(m[0], m[1], m[2]); }
        if (!drawn) {
            System.err.println("GPU frame failed, using the CPU path: " + f.gl().lastError());
            gpuSpheres = false;
            repaint();
        }
        parallelRows(0, f.h(), w, (y0, y1) -> blendOver(ov, w, cv, w, 0, w, y0, y1, true));
        gpuOverlayClean = true;
        Graphics2D s = f.screen();
        s.setTransform(new AffineTransform());
        s.drawImage(gpuCanvas, (int) Math.round(f.at().getTranslateX()), (int) Math.round(f.at().getTranslateY()), null);
        s.setTransform(f.at());
        return s;
    }

    /**
     * Premultiplied {@code src} "over" opaque {@code dst} for columns [x0, x1) of rows [y0, y1);
     * {@code clear} zeroes each source pixel once used (the overlay, ready for the next frame).
     */
    private static void blendOver(int[] src, int sStride, int[] dst, int dStride, int x0, int x1, int y0, int y1, boolean clear) {
        for (int y = y0; y < y1; y++)
            blendRowOver(src, y * sStride + x0, dst, y * dStride + x0, x1 - x0, clear);
    }

    /** {@link #blendOver} for {@code n} pixels of one row: {@code src[si…]} over {@code dst[di…]}. */
    static void blendRowOver(int[] src, int si, int[] dst, int di, int n, boolean clear) {
        for (int e = si + n; si < e; si++, di++) {
            int s = src[si];
            if (s == 0) continue;
            if (clear) src[si] = 0;
            int a = s >>> 24;
            if (a == 255) { dst[di] = s & 0xFFFFFF; continue; }
            int d = dst[di], ia = 255 - a;
            int r = ((s >> 16) & 0xFF) + (((d >> 16) & 0xFF) * ia + 127) / 255;
            int g = ((s >> 8) & 0xFF) + (((d >> 8) & 0xFF) * ia + 127) / 255;
            int b = (s & 0xFF) + ((d & 0xFF) * ia + 127) / 255;
            dst[di] = (Math.min(255, r) << 16) | (Math.min(255, g) << 8) | Math.min(255, b);
        }
    }

    /**
     * Clear a body's disc (centre {@code cx, cy}, radii {@code radX, radY}, device pixels) out of
     * the GPU frame's overlay, as painting it opaque over the overlay would: fully inside, and
     * by the GPU's own edge coverage at the limb, so the two meet without a seam.
     */
    private void clearFromOverlay(double cx, double cy, double radX, double radY) {
        GpuFrame f = gpuFrame;
        int[] ov = f.overlayPx();
        int w = f.w(), h = f.h();
        double rad = 0.5 * (radX + radY), ix = 1.0 / radX, iy = 1.0 / radY;
        double rIn = Math.max(0, 1 - 0.5 / rad), rOut = 1 + 0.5 / rad;     // coverage 1 inside rIn, 0 past rOut
        int ya = Math.max(0, (int) Math.floor(cy - radY * rOut)), yb = Math.min(h, (int) Math.ceil(cy + radY * rOut) + 1);
        if (ya >= yb) return;
        parallelRows(ya, yb, (int) Math.min(w, 2 * radX + 2), (y0, y1) -> {
            for (int y = y0; y < y1; y++) {
                double ny = (y + 0.5 - cy) * iy, ny2 = ny * ny;
                if (ny2 >= rOut * rOut) continue;
                double ho = Math.sqrt(rOut * rOut - ny2) * radX;            // half-width of the touched span
                int xa = Math.max(0, (int) Math.floor(cx - ho)), xb = Math.min(w, (int) Math.ceil(cx + ho) + 1);
                double hi2 = rIn * rIn - ny2;
                int fa = xb, fb = xb;                                         // [fa, fb): fully covered
                if (hi2 > 0) {
                    double hi = Math.sqrt(hi2) * radX;
                    fa = Math.max(xa, (int) Math.ceil(cx - hi - 0.5));
                    fb = Math.min(xb, (int) Math.floor(cx + hi - 0.5) + 1);
                    if (fb < fa) fb = fa;
                }
                int row = y * w;
                if (fb > fa) Arrays.fill(ov, row + fa, row + fb, 0);
                for (int x = xa; x < xb; x++) {
                    if (x >= fa && x < fb) { x = fb - 1; continue; }
                    int p = ov[row + x];
                    if (p == 0) continue;
                    double nx = (x + 0.5 - cx) * ix;
                    double cov = (1 - Math.sqrt(nx * nx + ny2)) * rad + 0.5;
                    if (cov <= 0) continue;
                    if (cov >= 1) { ov[row + x] = 0; continue; }
                    int k = (int) ((1 - cov) * 256);
                    int rb = (((p & 0x00FF00FF) * k) >>> 8) & 0x00FF00FF;
                    int ag = (((p >>> 8) & 0x00FF00FF) * k) & 0xFF00FF00;
                    ov[row + x] = ag | rb;
                }
            }
        });
    }

    /**
     * The raster window of a body seen through an {@link Lens#exact exact} lens: round the true
     * outline of its shell {@code rho} radii (surface, air or rings) on screen, or the whole view
     * when that outline opens past the edge of the field; the disc centre stays at (px, py).
     */
    private SphereRaster.Window exactWindow(Graphics2D g2, Lens lens, double px, double py, double rho) {
        int w = getWidth(), h = getHeight();
        double[] b = lens.box(rho, w, h, skyFocalPx());
        if (b == null) b = new double[]{0, 0, w, h};
        return SphereRaster.window(g2, px, py, b[0], b[1], b[2], b[3], w, h);
    }

    /**
     * {@link #clearFromOverlay(double, double, double, double)} for a body seen through an exact
     * lens: each overlay pixel in its window is tested along its own ray, out to {@code rOut}
     * outline radii (its air's outline, or 1), with the same edge coverage.
     */
    private void clearFromOverlay(SphereRaster.Window win, Lens lens, double radX, double radY, double rOut) {
        GpuFrame f = gpuFrame;
        int[] ov = f.overlayPx();
        int w = f.w();
        int xa = Math.max(0, win.x0), xb = Math.min(w, win.x0 + win.w);
        int ya = Math.max(0, win.y0), yb = Math.min(f.h(), win.y0 + win.h);
        if (xa >= xb || ya >= yb) return;
        double rad = 0.5 * (radX + radY), ix = 1.0 / radX, iy = 1.0 / radY;
        parallelRows(ya, yb, xb - xa, (y0, y1) -> {
            double[] q = new double[2];
            for (int y = y0; y < y1; y++) {
                int row = y * w;
                double ny = -(y + 0.5 - win.cy) * iy;
                for (int x = xa; x < xb; x++) {
                    int p = ov[row + x];
                    if (p == 0) continue;
                    lens.local((x + 0.5 - win.cx) * ix, ny, q);
                    double cov = (rOut - Math.hypot(q[0], q[1])) * rad + 0.5;
                    if (cov <= 0) continue;
                    if (cov >= 1) { ov[row + x] = 0; continue; }
                    int k = (int) ((1 - cov) * 256);
                    int rb = (((p & 0x00FF00FF) * k) >>> 8) & 0x00FF00FF;
                    int ag = (((p >>> 8) & 0x00FF00FF) * k) & 0xFF00FF00;
                    ov[row + x] = ag | rb;
                }
            }
        });
    }

    /**
     * The GPU sphere renderer, created on first use. Returns null (and leaves
     * {@link #gpuSpheres} logically inert) if an off-screen GL context can't be made,
     * so the caller silently keeps the CPU path.
     */
    GLSphereRenderer gpuRenderer() {
        if (glSpheres == null && !glSpheresTried) {
            glSpheresTried = true;
            try {
                glSpheres = new GLSphereRenderer();
                glSpheres.setMapLoading(SYNC_TEXTURE_LOADS, this::repaint);
                if (!glSpheres.isAvailable()) {
                    System.err.println("GPU spheres unavailable, using CPU path: " + glSpheres.lastError());
                }
            } catch (Throwable t) {
                System.err.println("GPU sphere renderer init failed, using CPU path: " + t);
                glSpheres = null;
            }
        }
        return glSpheres;
    }

    /** True once creating the GPU renderer has been tried and failed. */
    boolean gpuKnownUnavailable() {
        return glSpheresTried && (glSpheres == null || !glSpheres.isAvailable());
    }

    /**
     * Start the slow one-time setup the first frame needs on background threads, so it runs
     * while the window is built rather than one piece after another inside the first paint:
     * JOGL's global initialisation (on Windows about 2–3 s of driver and native-library
     * probing) and the star catalogue and sky maps. Each is a synchronized singleton, so the
     * first frame just waits for whatever has not finished and nothing is built twice.
     */
    private static void warmUpInBackground() {
        Thread sky = new Thread(() -> { StarCatalog.get(); SkyLight.get(); }, "sky-warmup");
        sky.setDaemon(true);
        sky.start();
        // The GL half only where it is tested: elsewhere JOGL is first touched by the first frame.
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");
        if (windows && System.getProperty("sss.cpu") == null) {
            Thread gl = new Thread(() -> {
                try { com.jogamp.opengl.GLProfile.initSingleton(); } catch (Throwable ignored) { }  // the first frame reports it
            }, "gl-warmup");
            gl.setDaemon(true);
            gl.start();
        }
    }


    /* ==============================
       CONSTRUCTOR
       ============================== */
    /**
     * Initializes the simulation panel, sets up UI, precomputes orbits,
     * and starts the animation timer.
     */
    public SolarSystemSimulation() {
        setBackground(Color.BLACK);
        setPreferredSize(new Dimension(1200, 800));
        addMouseWheelListener(this);
        addMouseListener(this);
        addMouseMotionListener(this);

        // All planets and dwarf planets (Pluto, Ceres, Haumea, Eris) visible by default.
        Arrays.fill(planetVisible, true);

        // Load the built-in catalog of real comets, asteroids and distant objects, then place
        // everything at its integrated state for the starting sim time (J2000.0).
        smallBodies.addAll(buildBodyCatalog());
        updateEphemeris();

        // Key listener: Z toggles auto-zoom, S toggles shading.
        setFocusable(true);
        // Direct listener so the canvas responds when it holds focus.
        addKeyListener(new KeyAdapter() {
            @Override public void keyPressed(KeyEvent e) {
                keyShift = e.isShiftDown();
                if (!isMenuShortcut(e) && handleGlobalKey(e.getKeyCode())) e.consume();
            }
        });
        // App-wide dispatcher so the toggle keys work no matter which widget
        // (tree, sliders, buttons, canvas) currently holds focus. Typing into a
        // text field is left untouched so the search box still works.
        KeyboardFocusManager.getCurrentKeyboardFocusManager().addKeyEventDispatcher(e -> {
            if (e.getID() != KeyEvent.KEY_PRESSED) return false;
            Component focusOwner = KeyboardFocusManager.getCurrentKeyboardFocusManager().getFocusOwner();
            if (focusOwner instanceof javax.swing.text.JTextComponent) return false;
            // Only act while this simulation's window is the active one.
            Window w = SwingUtilities.getWindowAncestor(this);
            if (w == null || !w.isActive()) return false;
            if (isMenuShortcut(e)) return false;
            keyShift = e.isShiftDown();
            return handleGlobalKey(e.getKeyCode());
        });
        // Start 60 FPS timer (skipped in off-screen screenshot mode, where the sim
        // is stepped explicitly and a background tick would fight the staged camera).
        // Optional initial view tilt (degrees off top-down), e.g. -Dsss.pitch=25 or for shots.
        try {
            String pitchProp = System.getProperty("sss.pitch");
            if (pitchProp != null) {
                setViewPitch(Math.toRadians(Double.parseDouble(pitchProp)));
            } else if (System.getProperty("sss.shot") == null
                    && System.getProperty("sss.lessonshot") == null) {
                // Interactive launch: start slightly oblique for an immediate sense of depth.
                // (Head-less showcase/lesson renders stay top-down so their framing is unchanged.)
                setViewPitch(Math.toRadians(DEFAULT_VIEW_PITCH_DEG));
            }
            String yawProp = System.getProperty("sss.yaw");   // optional initial azimuth (deg)
            if (yawProp != null) setViewYaw(Math.toRadians(Double.parseDouble(yawProp)));
        } catch (NumberFormatException ignored) { }
        lastNanos = System.nanoTime();
        if (System.getProperty("sss.shot") == null && System.getProperty("sss.lessonshot") == null
                && System.getProperty("sss.missionshot") == null && System.getProperty("sss.bench") == null
                && System.getProperty("sss.cine") == null) {
            Timer timer = new Timer(16, this);
            timer.start();
            watchInput();
        }
    }

    /**
     * Ctrl, Alt or Meta held: a menu shortcut (Ctrl+G) or mnemonic (Alt+V), which must not also
     * toggle the plain-letter setting. Ctrl+Alt together is AltGr, which types characters.
     */
    /** Shift was held with the key being handled. */
    private boolean keyShift;

    private static boolean isMenuShortcut(KeyEvent e) {
        boolean ctrl = e.isControlDown(), alt = e.isAltDown();
        return e.isMetaDown() || ctrl != alt;
    }

    /**
     * Central handler for the global toggle keybinds. Returns true when the key
     * was one we handle (so callers can consume the event). Used by both the
     * canvas KeyListener and the app-wide KeyEventDispatcher, so the same keys
     * behave identically regardless of which component holds focus.
     */
    boolean handleGlobalKey(int code) {
        if (cinema != null) return cinema.key(code, keyShift);   // while it is open, every key is the cinema's
        if (shot != null && code != KeyEvent.VK_SHIFT && code != KeyEvent.VK_CONTROL && code != KeyEvent.VK_ALT
                && code != KeyEvent.VK_META) cutShot();         // any key takes the view back (and still does its job)
        if (code == KeyEvent.VK_F7) { recordCinemaKey(); return true; }
        if (code == KeyEvent.VK_F8) { playRecorded(); return true; }
        if (lessonActive() && lessonStudio.handleKey(code)) return true;
        if (skyViewActive) {
            if (code == KeyEvent.VK_ESCAPE || code == KeyEvent.VK_BACK_SPACE || code == KeyEvent.VK_K) { exitSkyView(); return true; }
            if (skyView().handleKey(code)) return true;
            if (code != KeyEvent.VK_SPACE && code != KeyEvent.VK_P && code != KeyEvent.VK_H) return false;
        } else if (code == KeyEvent.VK_K && !lessonActive()) {
            enterSkyView();
            return true;
        }
        if (earthExplorerActive) {
            double step = 6.0 / Math.max(0.5, geZoom);   // pan step shrinks as you zoom in
            switch (code) {
                case KeyEvent.VK_ESCAPE, KeyEvent.VK_BACK_SPACE -> { exitEarthExplorer(); return true; }
                case KeyEvent.VK_LEFT  -> { geLon = wrapLonDeg(geLon - step); repaint(); return true; }
                case KeyEvent.VK_RIGHT -> { geLon = wrapLonDeg(geLon + step); repaint(); return true; }
                case KeyEvent.VK_UP    -> { geLat = Math.min(89.9, geLat + step); repaint(); return true; }
                case KeyEvent.VK_DOWN  -> { geLat = Math.max(-89.9, geLat - step); repaint(); return true; }
                case KeyEvent.VK_EQUALS, KeyEvent.VK_PLUS, KeyEvent.VK_ADD ->
                        { geTargetZoom = Math.min(GE_MAX_ZOOM, geTargetZoom * 1.3); return true; }
                case KeyEvent.VK_MINUS, KeyEvent.VK_SUBTRACT -> {
                    geTargetZoom /= 1.3;
                    if (geTargetZoom < GE_MIN_ZOOM) exitEarthExplorer();
                    return true;
                }
                case KeyEvent.VK_L -> { geLabels = !geLabels; repaint(); return true; }   // map labels
                case KeyEvent.VK_V -> {                                                     // look up from here
                    enterSkyViewAt(String.format("Map centre (%.2f°, %.2f°)", geLat, geLon), geLat, geLon);
                    return true;
                }
                default -> { /* fall through to the shared S/C/I/pause toggles below */ }
            }
        }
        switch (code) {
            case KeyEvent.VK_Z -> {
                autoZoomEnabled = !autoZoomEnabled;
                if (!autoZoomEnabled) targetZoom = currentZoom;
            }
            case KeyEvent.VK_X -> {
                // Cycle zoom mode: Planet -> Orbit -> Manual
                if (followingPlanet && cameraFocusIndex >= 0) {
                    zoomMode = (zoomMode + 1) % 3;
                    autoZoomEnabled = true;          // (Manual turns it back off)
                    zoomGoal = Double.NaN;
                    updateAutoZoomTarget();
                }
            }
            case KeyEvent.VK_S -> shadingEnabled = !shadingEnabled;
            case KeyEvent.VK_A -> showAtmosphere = !showAtmosphere;
            case KeyEvent.VK_E -> showEclipses = !showEclipses;
            case KeyEvent.VK_C -> showClouds = !showClouds;
            case KeyEvent.VK_I -> showNightLights = !showNightLights;
            case KeyEvent.VK_G -> {
                gpuSpheres = !gpuSpheres;
                if (gpuSpheres) {
                    GLSphereRenderer r = gpuRenderer();
                    if (r == null || !r.isAvailable()) gpuSpheres = false;  // no GPU: stay on CPU
                }
            }
            // View pitch: [ tilts back toward top-down, ] tilts toward edge-on, \ resets. The
            // view glides there (see easeView) rather than jumping, and repeats stack up.
            case KeyEvent.VK_OPEN_BRACKET  -> turnViewBy(0, -Math.toRadians(KEY_TURN_DEG));
            case KeyEvent.VK_CLOSE_BRACKET -> turnViewBy(0, Math.toRadians(KEY_TURN_DEG));
            case KeyEvent.VK_COMMA         -> turnViewBy(-Math.toRadians(KEY_TURN_DEG), 0);  // orbit left
            case KeyEvent.VK_PERIOD        -> turnViewBy(Math.toRadians(KEY_TURN_DEG), 0);   // orbit right
            case KeyEvent.VK_BACK_SLASH    -> {                                              // reset view
                spinYawV = spinPitchV = 0;
                yawGoal = viewYawRad - Math.IEEEremainder(viewYawRad, 2 * Math.PI);    // the nearest way round
                pitchGoal = 0.0;
            }
            // + / - dolly the camera in and out, as the wheel does.
            case KeyEvent.VK_EQUALS, KeyEvent.VK_PLUS, KeyEvent.VK_ADD -> { if (!lessonActive()) dollyBy(WHEEL_STEP); }
            case KeyEvent.VK_MINUS, KeyEvent.VK_SUBTRACT -> { if (!lessonActive()) dollyBy(1 / WHEEL_STEP); }
            case KeyEvent.VK_O -> showPlanetOrbits = !showPlanetOrbits;
            case KeyEvent.VK_R -> showRings = !showRings;
            case KeyEvent.VK_L -> showLabels = !showLabels;
            case KeyEvent.VK_B -> showOnlySelected = !showOnlySelected;
            case KeyEvent.VK_SPACE, KeyEvent.VK_P -> {
                simulationPaused = !simulationPaused;
                updateTimeScaleLabel();
            }
            case KeyEvent.VK_M -> {
                // Cycle the selected planet (its mass/stats show in the info panel)
                for (int i = 0; i < NAMES.length; i++) {
                    if (selectedPlanet == i) { selectedPlanet = -1; break; }
                }
                selectedPlanet = (selectedPlanet + 1) % NAMES.length;
            }
            case KeyEvent.VK_U -> showSunInfo = !showSunInfo;
            case KeyEvent.VK_T -> { if (!lessonActive()) { apparentPositions = !apparentPositions; updateEphemeris(); } }   // lessons stay geometric
            case KeyEvent.VK_H -> toggleMenuBarVisibility();
            default -> { return false; }
        }
        repaint();
        return true;
    }

    // Helper: whether a given planet should be drawn under current visibility settings
    private boolean isPlanetVisible(int planetIndex) {
        // Check individual planet visibility toggle
        if (planetIndex >= 0 && planetIndex < planetVisible.length && !planetVisible[planetIndex]) {
            return true;
        }
        // Check showOnlySelected mode
        if (!showOnlySelected) return false;
        if (selectedPlanet == -1) return false;
        return planetIndex != selectedPlanet;
    }

    /* ==============================
       INPUT HANDLING
       ============================== */
    @Override
    public void mouseWheelMoved(MouseWheelEvent e) {
        if (cinema != null) return;                     // the script frames the shot
        cutShot();
        lessonSteer = false;                     // the user is framing the view now
        if (e.isControlDown()) {
            // Ctrl+Scroll: adjust time scale
            double proposed = e.getPreciseWheelRotation() < 0 ? timeScale * 2 : timeScale / 2;
            proposed = Math.max(1.0, proposed); // clamp to 1.0 s/s minimum
            setTimeScaleAndSync(proposed);
        } else if (skyViewActive) {
            skyView().zoom(e.getPreciseWheelRotation());
        } else if (earthExplorerActive) {
            // Earth Explorer: scroll dives toward / pulls back from the surface, by as much as
            // the wheel turned.
            geTargetZoom = Math.min(geTargetZoom * Math.pow(1.30, -e.getPreciseWheelRotation()), GE_MAX_ZOOM);
            if (geTargetZoom < GE_MIN_ZOOM) { exitEarthExplorer(); return; }
            repaint();
        } else if (e.getPreciseWheelRotation() < 0 && followingPlanet && !followingMoon
                && cameraFocusIndex == EARTH_INDEX && hasTexture("earth")
                && earthScreenRadiusPx() >= 0.26 * Math.min(getWidth(), getHeight())) {
            // Zooming in on a well-framed Earth hands off to the Google-Earth-style explorer.
            enterEarthExplorer();
        } else if (missionPlayer.wheel(e.getX(), e.getY(), e.getWheelRotation())) {
            repaint();                               // scrolled the mission timeline
        } else {
            // Normal scroll: dolly the camera, by as much as the wheel turned (trackpads send
            // fractions of a notch), gliding there over the next frames.
            missionPlayer.userTookCamera();
            dollyBy(Math.pow(WHEEL_STEP, -e.getPreciseWheelRotation()));
        }
    }

    /* ---------- The feel of the camera controls ---------- */

    /** Dolly per wheel notch or +/- press: the eye's height above a followed body (or its distance) shrinks by this. */
    static final double WHEEL_STEP = 1.25;
    /** How fast a dolly glides to its goal (1/s): about 90 % of the way in 0.16 s. */
    static final double ZOOM_EASE = 14.0;
    /** View turn per [ ] , . press (degrees). */
    static final double KEY_TURN_DEG = 7.5;
    /** How fast keyboard turns glide to their goal (1/s). */
    static final double TURN_EASE = 12.0;
    /** Orbit drag: view turn per pixel dragged (radians), the same both ways. */
    static final double DRAG_RAD_PER_PX = 0.0065;
    /** A flung view keeps turning, slowing with this time constant (s)... */
    static final double SPIN_DECAY_S = 0.25;
    /** ... from at most this rate (rad/s), so even a hard flick coasts no more than ~35°. */
    static final double SPIN_MAX = 2.5;
    /** A press that moves less than this (px) before release is a click, not a drag. */
    static final int CLICK_SLOP_PX = 5;

    /** The zoom a dolly is gliding toward, or NaN when none is. */
    private double zoomGoal = Double.NaN;
    /** The zoom the glide last set; if something else has changed it since, the glide gives way. */
    private double zoomEased = Double.NaN;
    /** View angles a keyboard turn is gliding toward, or NaN. */
    private double yawGoal = Double.NaN, pitchGoal = Double.NaN;
    /** The turn rate (rad/s) a released drag carries on with, decaying. */
    private double spinYawV, spinPitchV;

    /**
     * Move the eye toward the target ({@code factor > 1}) or away. Near a followed body the
     * steps are taken in height above its surface, so each notch closes the same share of the
     * remaining gap and the approach slows smoothly as the ground comes up, as a real descent
     * does, instead of stopping hard at the closest allowed distance. The camera glides to the
     * new distance (see {@link #easeCamera}); the user is framing the view now, so auto-framing
     * stops pulling it back.
     */
    void dollyBy(double factor) {
        lessonSteer = false;
        autoZoomEnabled = false;
        double rf = followedRadiusMeters();
        double f = focalPx() / METERS_TO_PIXELS;                     // eye distance = f / zoom
        double from = Double.isNaN(zoomGoal) ? currentZoom : zoomGoal;
        double alt = Math.max(f / from - rf, 1e-9);
        double z = f / (rf + alt / factor);
        double max = missionPlayer.controlsCamera() ? 2e8 : maxManualZoom();
        zoomGoal = Math.max(0.02, Math.min(z, max));
        targetZoom = zoomGoal;
    }

    /** Glide the view by (dYaw, dPitch) radians from where it is heading. */
    private void turnViewBy(double dYaw, double dPitch) {
        lessonSteer = false;
        spinYawV = spinPitchV = 0;
        if (dYaw != 0) yawGoal = (Double.isNaN(yawGoal) ? viewYawRad : yawGoal) + dYaw;
        if (dPitch != 0) pitchGoal = Math.max(0, Math.min(MAX_PITCH_RAD, (Double.isNaN(pitchGoal) ? viewPitchRad : pitchGoal) + dPitch));
    }

    /**
     * One frame of the camera's own motion: a dolly gliding to its distance (in log height above
     * a followed body, so it reads as a steady approach), keyboard turns gliding to their angles,
     * and a flung orbit-drag coasting to a stop.
     */
    private void easeCamera(double dt) {
        if (!Double.isNaN(zoomGoal)) {
            if (!Double.isNaN(zoomEased) && currentZoom != zoomEased) {
                zoomGoal = Double.NaN;                               // a click, lesson or mission took the camera
            } else {
                double rf = followedRadiusMeters();
                double f = focalPx() / METERS_TO_PIXELS;
                double hc = Math.max(f / currentZoom - rf, 1e-9), hg = Math.max(f / zoomGoal - rf, 1e-9);
                double k = 1 - Math.exp(-ZOOM_EASE * dt);
                double lg = Math.log(hg / hc);
                if (Math.abs(lg) < 1e-3) { currentZoom = zoomGoal; zoomGoal = Double.NaN; }
                else currentZoom = f / (rf + hc * Math.exp(lg * k));
            }
        }
        zoomEased = Double.isNaN(zoomGoal) ? Double.NaN : currentZoom;

        if (lessonSteer) { yawGoal = pitchGoal = Double.NaN; spinYawV = spinPitchV = 0; }
        double k = 1 - Math.exp(-TURN_EASE * dt);
        if (!Double.isNaN(yawGoal)) {
            double d = yawGoal - viewYawRad;
            d = Math.IEEEremainder(d, 2 * Math.PI);                    // the short way round
            if (Math.abs(d) < 1e-4) { setViewYaw(yawGoal); yawGoal = Double.NaN; }
            else setViewYaw(viewYawRad + d * k);
        }
        if (!Double.isNaN(pitchGoal)) {
            double d = pitchGoal - viewPitchRad;
            if (Math.abs(d) < 1e-4) { setViewPitch(pitchGoal); pitchGoal = Double.NaN; }
            else setViewPitch(viewPitchRad + d * k);
        }
        if (!draggingView && (spinYawV != 0 || spinPitchV != 0)) {
            setViewYaw(viewYawRad + spinYawV * dt);
            setViewPitch(viewPitchRad + spinPitchV * dt);
            double decay = Math.exp(-dt / SPIN_DECAY_S);
            spinYawV *= decay; spinPitchV *= decay;
            if (Math.abs(spinYawV) < 0.01 && Math.abs(spinPitchV) < 0.01) spinYawV = spinPitchV = 0;
        }
    }

    /**
     * Handles click logic: select planet → moon → unfollow
     */
    private void handleClick(int mx, int my) {
        exitSearchModeIfActive();
        if (skyViewActive) { lessonSteer = false; skyView().click(mx, my); return; }
        if (earthExplorerActive) return;   // clicks don't select bodies while exploring Earth
        int cx = getWidth() / 2, cy = getHeight() / 2;

        // MOON CLICK (only when zoomed in and following planet)
        if (followingPlanet && cameraFocusIndex >= 0 && currentZoom > 10) {
            int p = cameraFocusIndex;
            for (int m = 0; m < MOON_A_M[p].length; m++) {
                // Compute moon world position (3-D), matching the draw projection
                double[] rel = moonRelPos(p, m);
                double moonWorldX = planetX[p] + sunBarycenterX + rel[0];
                double moonWorldY = planetY[p] + sunBarycenterY + rel[1];
                double moonWorldZ = planetZ[p] + rel[2];
                if (!inFront(moonWorldX, moonWorldY, moonWorldZ)) continue;

                double mpx = projX(moonWorldX, moonWorldY, moonWorldZ);
                double mpy = projY(moonWorldX, moonWorldY, moonWorldZ);
                double mr  = Math.max(discRadiusPx(MOON_RADIUS_M[p][m], moonWorldX, moonWorldY, moonWorldZ), 2.0);

                double dx = mx - mpx, dy = my - mpy;
                if (dx * dx + dy * dy < mr * mr * 4) {
                    if (cameraFocusMoon == m && followingMoon) {
                        // Unfollow moon → back to planet
                        followingMoon = false;
                        cameraFocusMoon = -1;
                        selectedMoon = -1;
                        moonCameraIsApproaching = false;
                        // Use barycentric coordinates
                        camX = planetX[p] + sunBarycenterX;
                        camY = planetY[p] + sunBarycenterY;
                        // Snap immediately back to planet view
                        focusPlanetImmediate(p);
                    } else {
                        // Follow moon
                        followingMoon = true;
                        moonCameraIsApproaching = false; // we'll snap immediately
                        cameraFocusMoon = m;
                        selectedMoon = m;
                        cameraIsApproaching = false;
                        // Snap immediately to moon position and zoom
                        focusMoonImmediate(p, m);
                    }
                    return;
                }
            }
        }

        // PLANET CLICK
        for (int i = 0; i < NAMES.length; i++) {
            // Use barycentric coordinates for click detection
            if (!inFront(planetX[i] + sunBarycenterX, planetY[i] + sunBarycenterY, planetZ[i])) continue;
            double px = projX(planetX[i] + sunBarycenterX, planetY[i] + sunBarycenterY, planetZ[i]);
            double py = projY(planetX[i] + sunBarycenterX, planetY[i] + sunBarycenterY, planetZ[i]);
            double pr = Math.max(discRadiusPx(RADIUS_M[i], planetX[i] + sunBarycenterX, planetY[i] + sunBarycenterY, planetZ[i]), 4);

            double dx = mx - px, dy = my - py;
            if (dx * dx + dy * dy < pr * pr * 4) {
                if (cameraFocusIndex == i && followingPlanet && !followingMoon) {
                    // Unfollow everything
                    followingPlanet = false;
                    cameraFocusIndex = -1;
                    cameraFocusMoon = -1;
                    selectedPlanet = -1;
                    selectedMoon = -1;
                    cameraIsApproaching = false;
                    moonCameraIsApproaching = false;
                    autoZoomEnabled = false;
                    currentZoom = 1.0;
                } else {
                    // Follow planet
                    missionPlayer.releaseCamera();
                    followingPlanet = true;
                    followingMoon = false;
                    cameraFocusIndex = i;
                    selectedPlanet = i;
                    selectedMoon = -1;
                    cameraFocusMoon = -1;
                    autoZoomEnabled = true;
                    // Snap immediately to planet position and zoom
                    focusPlanetImmediate(i);
                }
                return;
            }
        }

        // CLICKED EMPTY SPACE → return to Sun (unless a mission's camera is on its spacecraft)
        if (missionPlayer.controlsCamera()) return;
        followingPlanet = followingMoon = false;
        cameraFocusIndex = cameraFocusMoon = -1;
        selectedPlanet = selectedMoon = -1;
        cameraIsApproaching = moonCameraIsApproaching = false;
        currentZoom = 1.0;
    }

    /*
     * Clicks are taken on release, as long as the pointer stayed within a few pixels of where
     * it went down (Swing's own mouseClicked needs it not to move at all, so a click with the
     * slightest jitter used to be lost). A press that travels further is a drag.
     */
    @Override public void mouseClicked(MouseEvent e) {}
    @Override public void mousePressed(MouseEvent e) {
        requestFocusInWindow();                  // so the keys act on the view after a click
        if (cinema != null) { cinema.press(e.getX(), e.getY(), getWidth(), getHeight()); return; }
        cutShot();                               // a click takes the view back from a shot in place
        pressX = e.getX(); pressY = e.getY();
        pressMoved = false;
        pressOnRuler = handleScaleRulerClick(e.getX(), e.getY(), getHeight());
        pressOnButton = !skyViewActive && !earthExplorerActive && !lessonActive() && missionPlayer.hitAt(e.getX(), e.getY());
        draggingView = !pressOnRuler && !pressOnButton;   // otherwise a bare drag orbits the view
        spinYawV = spinPitchV = 0;               // catching a spinning view stops it
        yawGoal = pitchGoal = Double.NaN;
        dragVYaw = dragVPitch = 0;
        lastDragX = e.getX();
        lastDragY = e.getY();
        lastDragNanos = System.nanoTime();
        missionPlayer.setPointer(e.getX(), e.getY(), pressOnButton);
        repaint();
    }
    @Override public void mouseReleased(MouseEvent e) {
        if (cinema != null) { cinema.release(); return; }
        boolean click = !pressMoved && SwingUtilities.isLeftMouseButton(e);
        stopScaleRulerDrag();
        if (draggingView && pressMoved && System.nanoTime() - lastDragNanos < 60_000_000L) {
            double v = Math.hypot(dragVYaw, dragVPitch), cap = v > SPIN_MAX ? SPIN_MAX / v : 1;
            spinYawV = dragVYaw * cap; spinPitchV = dragVPitch * cap;   // a flick: the view coasts on
        }
        draggingView = false;
        missionPlayer.setPointer(e.getX(), e.getY(), false);
        if (click && !pressOnRuler) {
            if (lessonActive() && e.getClickCount() == 2) { lessonStudio.reaim(); }   // back to the step's view
            else if (!skyViewActive && !earthExplorerActive && !lessonActive() && missionPlayer.click(e.getX(), e.getY())) { /* a mission button or craft */ }
            else handleClick(e.getX(), e.getY());
        }
        updateHoverCursor(e.getX(), e.getY());
        repaint();
    }
    @Override public void mouseEntered(MouseEvent e) {}
    @Override public void mouseExited(MouseEvent e) {
        missionPlayer.setPointer(-1, -1, false);
        repaint();
    }

    private int pressX, pressY;
    private boolean pressMoved, pressOnRuler, pressOnButton;
    /** Smoothed orbit-drag rate (rad/s), handed to the spin on release. */
    private double dragVYaw, dragVPitch;
    private long lastDragNanos;

    /** The pointer's shape says what a press there would do: a hand over buttons and bodies. */
    private void updateHoverCursor(int mx, int my) {
        int type = Cursor.DEFAULT_CURSOR;
        if (!skyViewActive && !earthExplorerActive && !lessonActive() && missionPlayer.hitAt(mx, my)) type = Cursor.HAND_CURSOR;
        else if (getScaleRulerBounds(getHeight()).contains(mx, my)) type = Cursor.MOVE_CURSOR;
        else if (!skyViewActive && !earthExplorerActive && bodyUnder(mx, my)) type = Cursor.HAND_CURSOR;
        if (getCursor().getType() != type) setCursor(Cursor.getPredefinedCursor(type));
    }

    /** True if a click at (mx, my) would pick a planet or (when zoomed in on one) one of its moons. */
    private boolean bodyUnder(int mx, int my) {
        if (followingPlanet && cameraFocusIndex >= 0 && currentZoom > 10) {
            int p = cameraFocusIndex;
            for (int m = 0; m < MOON_A_M[p].length; m++) {
                double[] rel = moonRelPos(p, m);
                double wx = planetX[p] + sunBarycenterX + rel[0], wy = planetY[p] + sunBarycenterY + rel[1], wz = planetZ[p] + rel[2];
                if (!inFront(wx, wy, wz)) continue;
                double r = Math.max(discRadiusPx(MOON_RADIUS_M[p][m], wx, wy, wz), 2.0);
                double dx = mx - projX(wx, wy, wz), dy = my - projY(wx, wy, wz);
                if (dx * dx + dy * dy < r * r * 4) return true;
            }
        }
        for (int i = 0; i < NAMES.length; i++) {
            double wx = planetX[i] + sunBarycenterX, wy = planetY[i] + sunBarycenterY, wz = planetZ[i];
            if (!inFront(wx, wy, wz)) continue;
            double r = Math.max(discRadiusPx(RADIUS_M[i], wx, wy, wz), 4);
            double dx = mx - projX(wx, wy, wz), dy = my - projY(wx, wy, wz);
            if (dx * dx + dy * dy < r * r * 4) return true;
        }
        return false;
    }

    @Override public void mouseDragged(MouseEvent e) {
        if (cinema != null) { cinema.drag(e.getX(), e.getY(), getWidth(), getHeight()); return; }
        if (!pressMoved && Math.abs(e.getX() - pressX) <= CLICK_SLOP_PX && Math.abs(e.getY() - pressY) <= CLICK_SLOP_PX) {
            return;                              // still a click: don't nudge the view yet
        }
        if (!pressMoved) {
            pressMoved = true;
            if (pressOnButton) missionPlayer.setPointer(e.getX(), e.getY(), false);   // dragged off: no click
        }
        if (skyViewActive) {
            lessonSteer = false;                 // the user is aiming the sky now
            skyView().drag(e.getX() - lastDragX, e.getY() - lastDragY);
            lastDragX = e.getX();
            lastDragY = e.getY();
            return;
        }
        if (earthExplorerActive) {
            // Grab-and-drag the surface: convert panel-pixel motion to a rotation of the
            // globe about the point under the cursor (scaled by the current zoom).
            double sx = (double) geBufW / Math.max(1, getWidth());
            double dxn = (e.getX() - lastDragX) * sx / Math.max(1.0, geLastRadiusPx);
            double dyn = (e.getY() - lastDragY) * sx / Math.max(1.0, geLastRadiusPx);
            double cphi = Math.max(0.15, Math.cos(Math.toRadians(geLat)));
            geLon -= Math.toDegrees(dxn / cphi);
            geLat += Math.toDegrees(dyn);
            geLat = Math.max(-89.9, Math.min(89.9, geLat));
            geLon = ((geLon + 180) % 360 + 360) % 360 - 180;
            lastDragX = e.getX();
            lastDragY = e.getY();
            repaint();
            return;
        }
        if (draggingView) {
            lessonSteer = false;                 // the user is framing the view now
            // Free-orbit the camera: horizontal drag swings the azimuth (yaw) around the system;
            // vertical drag pitches from top-down toward edge-on (reveals orbital inclination and
            // the out-of-plane oscillation).
            int dx = e.getX() - lastDragX;
            int dy = e.getY() - lastDragY;
            setViewYaw(viewYawRad + dx * DRAG_RAD_PER_PX);
            setViewPitch(viewPitchRad + dy * DRAG_RAD_PER_PX);
            // The drag's turn rate, smoothed over the last few events, for a flick on release.
            long now = System.nanoTime();
            double dt = Math.max(1e-3, (now - lastDragNanos) / 1e9);
            double w = Math.min(1, dt / 0.05);
            dragVYaw += (dx * DRAG_RAD_PER_PX / dt - dragVYaw) * w;
            dragVPitch += (dy * DRAG_RAD_PER_PX / dt - dragVPitch) * w;
            lastDragNanos = now;
            lastDragX = e.getX();
            lastDragY = e.getY();
            if (getCursor().getType() != Cursor.MOVE_CURSOR) setCursor(Cursor.getPredefinedCursor(Cursor.MOVE_CURSOR));
        } else {
            updateScaleRulerDrag(e.getX(), e.getY());
        }
        repaint();
    }

    /** Mouse-drag view-orbit state (see {@link #mouseDragged}). */
    private boolean draggingView = false;
    private int lastDragY = 0;
    private int lastDragX = 0;

    @Override public void mouseMoved(MouseEvent e) {
        if (cinema != null) { cinema.move(e.getX(), e.getY()); return; }
        if (missionPlayer.setPointer(e.getX(), e.getY(), false)) repaint();   // a button lit up or went out
        updateHoverCursor(e.getX(), e.getY());
    }

    /* ==============================
       RENDERING
       ============================== */
    // ----- The real sky: Yale Bright Star Catalogue + Milky Way, fixed at infinity -----
    /** Draw the real star field (and Milky Way) behind the system; off = plain deep-space gradient. */
    boolean showRealStars = true;
    /** Constellation stick figures on the background sky (View menu). */
    boolean showConstellations = false;
    /** Star directions in world axes for {@link #starEpochYears} (proper motion applied). */
    private double[] starWX, starWY, starWZ;
    private double starEpochYears = Double.NaN;
    /** Low-resolution Milky Way backdrop, re-rendered only when the view orientation/size changes. */
    private BufferedImage mwBackdrop;
    private String mwBackdropKey = "";

    /** Faintest magnitude drawn in the 3-D view's background sky. */
    private static final double SKY_LIMIT_MAG = 6.2;

    /** Refresh the cached star directions when the date has moved by more than a year. */
    private void ensureStarDirections(StarCatalog cat) {
        double years = simTimeSec / (365.25 * DAY);
        if (starWX != null && Math.abs(years - starEpochYears) < 1.0) return;
        starEpochYears = years;
        starWX = new double[cat.n]; starWY = new double[cat.n]; starWZ = new double[cat.n];
        for (int i = 0; i < cat.n; i++) {
            double[] d = cat.directionAt(i, years);
            double[] w = eclToWorld(d[0], d[1], d[2]);
            starWX[i] = w[0]; starWY[i] = w[1]; starWZ[i] = w[2];
        }
    }

    /**
     * Focal length (px) for points at infinity: the same perspective the bodies get, so stars
     * stay fixed relative to the scene's directions as the camera turns.
     */
    private double skyFocalPx() { return METERS_TO_PIXELS * currentZoom * cameraDistanceMeters(); }

    /**
     * Deep-space background with the real sky: the Milky Way and the Yale Bright Star Catalogue
     * (every naked-eye star, at its true direction, brightness and colour), seen through the
     * current camera. Stars are infinitely far away, so they turn with the view but never
     * parallax as the camera moves through the system.
     */
    private void drawStarfield(Graphics2D g2, int w, int h) {
        StarCatalog cat = showRealStars ? StarCatalog.get() : null;
        if (cat != null) ensureStarDirections(cat);
        drawBackground(g2, w, h, skyFocalPx(), cat);
    }

    /** The constellation figures (when shown), drawn into the cached sky background. */
    private void drawConstellations(Graphics2D g2, int w, int h, double f, StarCatalog cat) {
        double cx = w / 2.0, cy = h / 2.0;
        Object oldAA = g2.getRenderingHint(RenderingHints.KEY_ANTIALIASING);
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        if (showConstellations) {
            g2.setStroke(new BasicStroke(1f));
            g2.setColor(new Color(90, 130, 200, 70));
            for (StarCatalog.Figure fig : cat.figures) {
                Path2D.Double path = new Path2D.Double();
                boolean pen = false;
                for (double[] d : fig.points()) {
                    double[] wv = eclToWorld(d[0], d[1], d[2]);
                    double[] s = skyToScreen(wv[0], wv[1], wv[2], f, cx, cy);
                    if (s == null) { pen = false; continue; }
                    if (!pen) { path.moveTo(s[0], s[1]); pen = true; } else path.lineTo(s[0], s[1]);
                }
                g2.draw(path);
            }
        }
        if (oldAA != null) g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, oldAA);
    }

    /** The bright stars as sprites: the sky without {@link SkyLight}'s maps. */
    private void drawStars(Graphics2D g2, int w, int h, double f, StarCatalog cat) {
        double cx = w / 2.0, cy = h / 2.0;
        Object oldAA = g2.getRenderingHint(RenderingHints.KEY_ANTIALIASING);
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        for (int i = 0; i < cat.n; i++) {
            if (cat.vmag[i] > SKY_LIMIT_MAG + 0.5) continue;
            double[] s = skyToScreen(starWX[i], starWY[i], starWZ[i], f, cx, cy);
            if (s == null || s[0] < -4 || s[1] < -4 || s[0] > w + 4 || s[1] > h + 4) continue;
            double[] sp = StarCatalog.pointSprite(cat.vmag[i], SKY_LIMIT_MAG);
            if (sp[1] < 0.03) continue;
            int rgb = cat.rgb[i];
            g2.setColor(new Color((rgb >> 16) & 0xFF, (rgb >> 8) & 0xFF, rgb & 0xFF, (int) (255 * sp[1])));
            double r = sp[0];
            if (r < 0.9) g2.fill(new Rectangle2D.Double(s[0] - 0.6, s[1] - 0.6, 1.2, 1.2));
            else g2.fill(new Ellipse2D.Double(s[0] - r, s[1] - r, 2 * r, 2 * r));
        }
        if (oldAA != null) g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, oldAA);
    }

    /**
     * See the sky with the camera's exposure (cinematic {@code sky camera}): a photograph exposed
     * for sunlit bodies shows no stars. Off, the sky is drawn as a dark-adapted eye sees it.
     */
    boolean skyCamera = false;
    /**
     * The camera's iris under {@link #skyCamera}: its blades (under 3: none, no rays), f-number
     * and how curved the blades are (0 straight: thin spikes), which make the diffraction rays
     * round the Sun (see SunSight.Spikes).
     */
    int apertureBlades = 9;
    double apertureF = 11, apertureCurve = 0.3;

    /** Radius of the Sun meter's spot, in the window's shorter sides. */
    static final double SUN_METER_SPOT = 0.15;
    /** Mean disc radiance the meter brings the Sun to when it fills the spot. */
    static final double SUN_METER_TARGET = 0.6;

    /**
     * Exposure factor for a Sun of radius {@code r} at (cx, cy) in a w × h view: a spot meter
     * at the middle of the view, as the eye fixing on the Sun or a camera metering on it.
     * The spot (radius {@link #SUN_METER_SPOT} of the shorter side) averages the logarithm of
     * the light: c of it is the Sun's disc (46 000), the rest the usual scene (exposure 1), so
     * the factor is (target / 46 000)^c. The meter gives the Sun priority, as one does for a
     * bright subject: c counts the Sun's share of the spot double, so a disc over half the
     * spot sets the exposure. A small Sun leaves the exposure alone; once its disc fills the
     * middle of the view, the disc shows its surface, the planets and stars go dark, as they
     * do in any photograph of the Sun.
     */
    static double sunAdaptation(double cx, double cy, double r, int w, int h) {
        double rho = SUN_METER_SPOT * Math.max(1, Math.min(w, h));
        double c = circleOverlap(r, rho, Math.hypot(cx - w / 2.0, cy - h / 2.0)) / (Math.PI * rho * rho);
        c = (c - 0.02) / 0.48;                              // a Sun of a few pixels isn't metered
        return c <= 0 ? 1 : Math.pow(SUN_METER_TARGET / SolarDisc.RADIANCE, Math.min(1, c));
    }

    /** In a lesson, a Sun at least this many pixels in radius is what the viewer looks at. */
    static final double LESSON_SUN_METER_R = 8;

    /** Area shared by two discs of radii a and b whose centres are d apart. */
    static double circleOverlap(double a, double b, double d) {
        if (d >= a + b) return 0;
        if (d <= Math.abs(a - b)) { double m = Math.min(a, b); return Math.PI * m * m; }
        double ca = Math.max(-1, Math.min(1, (d * d + a * a - b * b) / (2 * d * a)));
        double cb = Math.max(-1, Math.min(1, (d * d + b * b - a * a) / (2 * d * b)));
        double k = (-d + a + b) * (d + a - b) * (d - a + b) * (d + a + b);
        return a * a * Math.acos(ca) + b * b * Math.acos(cb) - 0.5 * Math.sqrt(Math.max(0, k));
    }

    /** The camera as {@link SkyLight} wants it: equatorial (ICRS) directions to camera axes. */
    private SkyLight.View skyView(double f, double cx, double cy) {
        double[] rot = new double[9];
        for (int k = 0; k < 3; k++) {
            double[] e = Astro.eqToEcl(k == 0 ? 1 : 0, k == 1 ? 1 : 0, k == 2 ? 1 : 0);
            double[] wv = eclToWorld(e[0], e[1], e[2]);
            double xv = -(wv[0] * viewCosY - wv[1] * viewSinY);    // as skyToScreen
            double yr = wv[0] * viewSinY + wv[1] * viewCosY;
            double sd = yr * viewCosP - wv[2] * viewSinP;
            if (viewSinR != 0) { double r = xv * viewCosR + sd * viewSinR; sd = -xv * viewSinR + sd * viewCosR; xv = r; }
            rot[k] = xv;
            rot[3 + k] = sd;
            rot[6 + k] = yr * viewSinP + wv[2] * viewCosP;
        }
        return new SkyLight.View(rot, f, cx, cy);
    }

    /** Screen position of a direction at infinity (world axes), or null if it's behind the camera. */
    private double[] skyToScreen(double wx, double wy, double wz, double f, double cx, double cy) {
        double xv = -(wx * viewCosY - wy * viewSinY);       // screen right (see projX)
        double yr = wx * viewSinY + wy * viewCosY;
        double zv = yr * viewSinP + wz * viewCosP;          // toward the viewer
        if (zv > -1e-3) return null;
        double sd = yr * viewCosP - wz * viewSinP;
        if (viewSinR != 0) { double r = xv * viewCosR + sd * viewSinR; sd = -xv * viewSinR + sd * viewCosR; xv = r; }
        return new double[]{ cx + f * xv / -zv, cy + f * sd / -zv };
    }

    /**
     * The whole sky behind the system — the deep-space gradient, the Milky Way, the stars and the
     * constellation figures — at the screen's own resolution. They sit at infinity, so they move
     * only when the view turns, zooms or resizes (or the date moves the stars by a year of proper
     * motion, or a toggle changes); it is redrawn then and copied as is every other frame.
     */
    private BufferedImage skyBackground;
    /** The sky's linear light while it is drawn (kept between redraws). */
    private float[] skyLinear;
    private String skyBackgroundKey = "";

    /** Paint the sky from the cache above (drawn with the very operations a frame would do). */
    private void drawBackground(Graphics2D g2, int w, int h, double f, StarCatalog cat) {
        if (w <= 0 || h <= 0) return;
        // Device pixels, so the stars stay single-pixel sharp on a HiDPI screen.
        AffineTransform at = g2.getTransform();
        boolean device = at.getShearX() == 0 && at.getShearY() == 0 && at.getScaleX() > 0 && at.getScaleY() > 0;
        double sx = device ? at.getScaleX() : 1, sy = device ? at.getScaleY() : 1;
        int dw = (int) Math.ceil(w * sx), dh = (int) Math.ceil(h * sy);
        SkyLight sky = cat != null ? SkyLight.get() : null;
        String key = dw + "x" + dh + ":" + (float) sx + ":" + (float) sy + (cat == null ? ":plain"
                : ":" + (float) viewYawRad + ":" + (float) viewPitchRad + ":" + (float) viewRollRad + ":" + (float) f + ":" + starEpochYears + ":" + showConstellations
                  + (skyCamera ? ":camera" + (float) viewExposure() : ":eye" + (float) eyeAdapt()));
        if (skyBackground == null || !key.equals(skyBackgroundKey)) {
            if (skyBackground == null || skyBackground.getWidth() != dw || skyBackground.getHeight() != dh)
                skyBackground = new BufferedImage(dw, dh, BufferedImage.TYPE_INT_RGB);
            if (sky != null) {
                // The sky in linear light (SkyLight): seen by the dark-adapted eye, or (in a
                // cinematic that asks for it) by the camera at the bodies' own exposure.
                if (skyLinear == null || skyLinear.length != dw * dh * 3) skyLinear = new float[dw * dh * 3];
                else java.util.Arrays.fill(skyLinear, 0f);
                float[] lin = skyLinear;
                double scale = SkyLight.S10 * (skyCamera ? viewExposure() : Math.pow(2, SkyLight.EYE_EV) * eyeAdapt());
                sky.render(lin, dw, dh, skyView(f * sx, dw / 2.0, dh / 2.0), scale, !skyCamera, Math.sqrt(sx * sy),
                        cat, simTimeSec / (365.25 * DAY));
                SkyLight.encode(lin, ((java.awt.image.DataBufferInt) skyBackground.getRaster().getDataBuffer()).getData(), dw, dh);
            }
            Graphics2D bg = skyBackground.createGraphics();
            bg.setRenderingHints(g2.getRenderingHints());
            bg.setComposite(AlphaComposite.SrcOver);
            if (sx != 1 || sy != 1) bg.scale(sx, sy);
            if (sky == null) {
                bg.setPaint(new GradientPaint(0, 0, new Color(6, 8, 16), 0, h, new Color(3, 4, 10)));
                bg.fillRect(0, 0, w, h);
                if (cat != null) {
                    drawMilkyWayBackdrop(bg, w, h, f, cat);
                    drawStars(bg, w, h, f, cat);
                }
            }
            if (cat != null) drawConstellations(bg, w, h, f, cat);
            bg.dispose();
            skyBackgroundKey = key;
        }
        boolean dev = device && (sx != 1 || sy != 1);
        int ox = dev ? (int) Math.round(at.getTranslateX()) : 0, oy = dev ? (int) Math.round(at.getTranslateY()) : 0;
        if (dev) g2.setTransform(new AffineTransform());
        g2.drawImage(skyBackground, ox, oy, null);
        if (dev) g2.setTransform(at);
    }

    /** The Sun adaptation as the sky's cached image uses it: rounded to an eighth of a stop. */
    private double eyeAdapt() {
        return Math.pow(2, Math.round(Math.log(sunAdapt) / Math.log(2) * 8) / 8.0);
    }

    private BufferedImage glareImage;
    private float[] glareLinear;
    /** The Sun's colour, a 5772 K blackbody (D65 white balance, unit luminance): faintly warm white. */
    private static final double[] SUN_RGB = new double[3];
    static { SkyLight.blackbody(5772, SUN_RGB); }

    /**
     * The Sun's glare: the halo of the same point spread function the stars have
     * ({@link SkyLight#splat}), carrying the light of the whole disc at the frame's exposure, in
     * the Sun's colour. A disc under two pixels across is drawn here as a point, core and halo; a
     * larger one gets the halo round its edge (the disc itself is a sphere, drawn with the bodies).
     * With a body in front of the Sun, the halo is that of each ray of the disc traced past it
     * ({@link SunSight.Glare}): it lies round the light that gets through, and none comes from
     * the part the body hides.
     * Glare is light scattered in the eye or the lens, so it is laid over the whole finished scene,
     * the orbits and the bodies too: lines that pass near the Sun are lost in its glow, as anything
     * faint beside it would be. Laid over in display values as a screen blend (the glare's light
     * added, then held under white).
     */
    private void drawSunGlare(Graphics2D g2) {
        AffineTransform at = g2.getTransform();
        boolean device = at.getShearX() == 0 && at.getShearY() == 0 && at.getScaleX() > 0 && at.getScaleY() > 0;
        double sx = device ? at.getScaleX() : 1, sy = device ? at.getScaleY() : 1;
        int dw = (int) Math.ceil(getWidth() * sx), dh = (int) Math.ceil(getHeight() * sy);
        // Only the light that the bodies in front let through gives glare (see visibleSun).
        double[] vis = visibleSun();
        double vmax = Math.max(vis[2], Math.max(vis[3], vis[4]));
        if (vmax <= 0) return;
        boolean point = sunGR <= 2;
        double cx = point ? vis[0] * sx : sunGX * sx, cy = point ? vis[1] * sy : sunGY * sy, r = sunGR * Math.sqrt(sx * sy);
        double e = viewExposure() * SolarDisc.RADIANCE * Math.PI * sunGR * sunGR * sx * sy * vmax;   // the light that reaches us
        double reach0 = SkyLight.haloReach(e, point ? 0 : r);
        final double reach = point ? Math.min(reach0, 256 + 4) : reach0;
        boolean spikes = skyCamera && apertureBlades >= 3;   // a camera's iris: the rays round the Sun
        // The rays reach across the frame.
        int x0 = spikes ? 0 : Math.max(0, (int) Math.floor(cx - reach)), x1 = spikes ? dw : Math.min(dw, (int) Math.ceil(cx + reach) + 1);
        int y0 = spikes ? 0 : Math.max(0, (int) Math.floor(cy - reach)), y1 = spikes ? dh : Math.min(dh, (int) Math.ceil(cy + reach) + 1);
        if (dw < 1 || dh < 1 || x0 >= x1 || y0 >= y1 || e < 1e-4) return;
        if (glareLinear == null || glareLinear.length != dw * dh * 3) glareLinear = new float[dw * dh * 3];
        int bw = x1 - x0, bh = y1 - y0;
        if (glareImage == null || glareImage.getWidth() < bw || glareImage.getHeight() < bh)
            glareImage = new BufferedImage(Math.max(bw, glareImage == null ? 0 : glareImage.getWidth()),
                    Math.max(bh, glareImage == null ? 0 : glareImage.getHeight()), BufferedImage.TYPE_INT_ARGB_PRE);
        float[] gl = glareLinear;
        double e0 = e / vmax;                                     // the whole disc's light
        double er = e0 * SUN_RGB[0] * vis[2], eg = e0 * SUN_RGB[1] * vis[3], eb = e0 * SUN_RGB[2] * vis[4];
        double fd = skyFocalPx() * Math.sqrt(sx * sy), vx = getWidth() / 2.0 * sx, vy = getHeight() / 2.0 * sy;
        SunSight.Seen seen = null;
        int n = 32;
        if (point) SkyLight.splat(gl, dw, dh, cx, cy, er, eg, eb);
        else if (sunOccluders.isEmpty())
            java.util.stream.IntStream.range(y0, y1).parallel().forEach(y -> SkyLight.discHalo(gl, dw, y, y + 1, cx, cy, r, reach, er, eg, eb));
        else {
            // The halo of each traced ray of the disc that gets past the bodies, from where it is
            // seen (SunSight.Glare): rays a grid step no wider than the halo's core apart.
            while (n < 64 && 2 * r / n > SkyLight.HALO_R0) n *= 2;
            seen = SunSight.trace(sunDir, sunAlphaEye, sunOccluders, n);
            SunSight.Glare glare = new SunSight.Glare(seen, vx, vy, fd, e0 * SUN_RGB[0], e0 * SUN_RGB[1], e0 * SUN_RGB[2]);
            java.util.stream.IntStream.range(y0, y1).parallel().forEach(y -> glare.draw(gl, dw, y, y + 1, cx, cy, reach));
        }
        if (spikes) {
            // The frame is a full-frame sensor, 24 mm tall (as the cinematic lens is given).
            SunSight.Spikes sp = new SunSight.Spikes(apertureBlades, apertureF, 0.024 / dh, apertureCurve);
            sp.knee = SunSight.Spikes.KNEE;
            if (point) sp.draw(gl, dw, dh, new double[]{cx}, new double[]{cy}, new double[]{er, eg, eb}, 0);
            else {
                if (seen == null) seen = SunSight.trace(sunDir, sunAlphaEye, java.util.List.of(), n);
                int cells = seen.n() * seen.n(), m = 0;
                double[] px = new double[cells], py = new double[cells], li = new double[3 * cells];
                double[] k = {e0 * SUN_RGB[0] / seen.full()[0], e0 * SUN_RGB[1] / seen.full()[1], e0 * SUN_RGB[2] / seen.full()[2]};
                for (int i = 0; i < cells; i++) {
                    // Only cells that carry light and lie in front of the lens are imaged (a cell
                    // at the lens's plane would project to infinity).
                    double dz = seen.dir()[3 * i + 2];
                    if (!(dz < -1e-6) || !(seen.light()[3 * i] + seen.light()[3 * i + 1] + seen.light()[3 * i + 2] > 0)) continue;
                    px[m] = vx + fd * seen.dir()[3 * i] / -dz;
                    py[m] = vy - fd * seen.dir()[3 * i + 1] / -dz;
                    for (int c = 0; c < 3; c++) li[3 * m + c] = seen.light()[3 * i + c] * k[c];
                    m++;
                }
                if (m > 0) sp.draw(gl, dw, dh, java.util.Arrays.copyOf(px, m), java.util.Arrays.copyOf(py, m),
                        java.util.Arrays.copyOf(li, 3 * m), 2 * r / seen.n());
            }
        }
        int[] dst = ((DataBufferInt) glareImage.getRaster().getDataBuffer()).getData();
        int stride = glareImage.getWidth();
        java.util.stream.IntStream.range(y0, y1).parallel().forEach(y -> {
            double[] c = new double[3];
            for (int x = x0, o = (y * dw + x0) * 3, d = (y - y0) * stride; x < x1; x++, o += 3, d++) {
                c[0] = gl[o]; c[1] = gl[o + 1]; c[2] = gl[o + 2];
                if (c[0] == 0 && c[1] == 0 && c[2] == 0) { dst[d] = 0; continue; }
                gl[o] = gl[o + 1] = gl[o + 2] = 0;
                int cr = LinearLight.encode(c[0]), cg = LinearLight.encode(c[1]), cb = LinearLight.encode(c[2]);
                int a = Math.max(cr, Math.max(cg, cb));
                dst[d] = a << 24 | cr << 16 | cg << 8 | cb;
            }
        });
        Composite comp = g2.getComposite();
        g2.setComposite(AlphaComposite.SrcOver);
        boolean dev = device && (sx != 1 || sy != 1);
        int ox = dev ? (int) Math.round(at.getTranslateX()) : 0, oy = dev ? (int) Math.round(at.getTranslateY()) : 0;
        if (dev) g2.setTransform(new AffineTransform());
        g2.drawImage(glareImage.getSubimage(0, 0, bw, bh), ox + x0, oy + y0, null);
        if (dev) g2.setTransform(at);
        g2.setComposite(comp);
    }

    /** Mean linear albedo (RGB) of each map, by area on the sphere, from its smallest level. */
    private final Map<String, double[]> meanAlbedo = new HashMap<>();

    /** The mean linear albedo (RGB) of map {@code key} by area on the sphere (0.3 grey if it has none). */
    private double[] mapAlbedo(String key) {
        return meanAlbedo.computeIfAbsent(key, kk -> {
            SphereRaster.Tex t = hasTexture(kk) ? texMip(kk) : null;
            if (t == null) return new double[]{0.3, 0.3, 0.3};
            int n = t.lv.length - 1, w = t.w[n], h = t.h[n];
            int[] q = t.lv[n];
            double[] a = new double[3];
            double sw = 0;
            for (int y = 0; y < h; y++) {
                double cw = Math.cos(((y + 0.5) / h - 0.5) * Math.PI);   // a row's share of the sphere
                for (int x = 0; x < w; x++) {
                    int c = q[y * w + x];
                    a[0] += cw * LinearLight.DECODE[(c >> 16) & 0xFF];
                    a[1] += cw * LinearLight.DECODE[(c >> 8) & 0xFF];
                    a[2] += cw * LinearLight.DECODE[c & 0xFF];
                }
                sw += cw * w;
            }
            for (int c = 0; c < 3; c++) a[c] /= sw;
            return a;
        });
    }

    /**
     * A body too small to show a disc (a radius of two pixels or less), photographed: a point of
     * the stars' spread ({@link SkyLight#splat}) carrying the light its disc would have, so it
     * fades smoothly into the resolved sphere as it grows. That light is the disc's area times the
     * map's mean albedo times the surface's photometric function averaged over the disc at this
     * phase, integrated over a grid on the disc with the same function the spheres are shaded with
     * ({@link LinearLight#photometric}, lunar-Lambert for regolith), times the sunlight there
     * and the map's calibration {@code irr} (relative to 1 AU; see {@link #albedoGain}), at the
     * frame's exposure. Saturn's rings and Earth's clouds
     * are left out of it, so those two are a little faint.
     */
    private void drawPointBody(Graphics2D g2, String key, double px, double py, double pr,
                               double lx, double ly, double lz, boolean regolith, double irr) {
        double ln = Math.sqrt(lx * lx + ly * ly + lz * lz);
        if (!(ln > 1e-12)) return;
        double[] L = {lx / ln, ly / ln, lz / ln};
        lensFor(px, py, pr).turn(L, 0);                       // along the body's own line of sight
        double lunarL = regolith ? LinearLight.lunarL(Math.acos(Math.max(-1, Math.min(1, L[2])))) : 0;
        final int N = 32;
        double cell = 4.0 / (N * N), phot = 0;                 // ∫ over the unit disc of the photometric function
        for (int j = 0; j < N; j++)
            for (int k = 0; k < N; k++) {
                double u = (k + 0.5) * 2.0 / N - 1, v = (j + 0.5) * 2.0 / N - 1, rr = u * u + v * v;
                if (rr >= 1) continue;
                double nz = Math.sqrt(1 - rr);
                phot += LinearLight.photometric(u * L[0] + v * L[1] + nz * L[2], nz, lunarL) * cell;
            }
        if (regolith) phot *= LinearLight.regolithPhase(Math.acos(Math.max(-1, Math.min(1, L[2]))));
        if (!(phot > 0)) return;
        double[] alb = mapAlbedo(key);
        AffineTransform at = g2.getTransform();
        boolean device = at.getShearX() == 0 && at.getShearY() == 0 && at.getScaleX() > 0 && at.getScaleY() > 0;
        double sx = device ? at.getScaleX() : 1, sy = device ? at.getScaleY() : 1;
        double E = viewExposure();
        double light = phot * pr * pr * sx * sy * irr;         // device pixels' worth of a lit albedo-1 surface
        double er = E * light * alb[0], eg = E * light * alb[1], eb = E * light * alb[2];
        double emax = Math.max(er, Math.max(eg, eb));
        if (emax < 1e-4 && !metering) return;
        double cx = px * sx, cy = py * sy;
        int reach = (int) Math.ceil(Math.min(SkyLight.haloReach(emax, 0), 96));
        int x0 = (int) Math.floor(cx) - reach, y0 = (int) Math.floor(cy) - reach, bw = 2 * reach + 1, bh = bw;
        float[] buf = new float[bw * bh * 3];
        SkyLight.splat(buf, bw, bh, cx - x0, cy - y0, er, eg, eb);
        Rectangle clip = g2.getClipBounds();                   // a strip of a wide window: the point is metered
        boolean meterHere = clip == null || clip.contains(px, py);   // in the one strip that holds it
        if (metering && E > 0 && meterHere) {                  // the meter reads the light before exposure
            double sL = 0, sL2 = 0, sL3 = 0;
            for (int o = 0; o < buf.length; o += 3) {
                double Y = (0.2126 * buf[o] + 0.7152 * buf[o + 1] + 0.0722 * buf[o + 2]) / E;
                sL += Y; sL2 += Y * Y; sL3 += Y * Y * Y;
            }
            addMeter(sL, sL2, sL3);
        }
        BufferedImage img = new BufferedImage(bw, bh, BufferedImage.TYPE_INT_ARGB_PRE);
        int[] dst = ((DataBufferInt) img.getRaster().getDataBuffer()).getData();
        boolean any = false;
        for (int o = 0, d = 0; d < dst.length; o += 3, d++) {
            int cr = LinearLight.encode(buf[o]), cg = LinearLight.encode(buf[o + 1]), cb = LinearLight.encode(buf[o + 2]);
            int a = Math.max(cr, Math.max(cg, cb));
            if (a > 0) any = true;
            dst[d] = a << 24 | cr << 16 | cg << 8 | cb;
        }
        if (!any) return;
        Composite comp = g2.getComposite();
        g2.setComposite(AlphaComposite.SrcOver);
        boolean dev = device && (sx != 1 || sy != 1);
        int ox = dev ? (int) Math.round(at.getTranslateX()) : 0, oy = dev ? (int) Math.round(at.getTranslateY()) : 0;
        if (dev) g2.setTransform(new AffineTransform());
        g2.drawImage(img, ox + x0, oy + y0, null);
        if (dev) g2.setTransform(at);
        g2.setComposite(comp);
    }

    /**
     * The Sun's light that the bodies in front let through (see {@link SunSight#visible}): {x, y,
     * er, eg, eb, tr, tg, tb}, the centroid of the light seen (view pixels), the share of the
     * whole disc's light seen per channel and the brightness of what is seen relative to the
     * disc's, per channel.
     */
    private double[] visibleSun() {
        if (sunOccluders.isEmpty()) return new double[]{sunGX, sunGY, 1, 1, 1, 1, 1, 1};
        double[] v = SunSight.visible(sunDir, sunAlphaEye, sunOccluders, sunGR < 0.5 ? 1 : 24);
        double f = skyFocalPx(), z = Math.min(-1e-9, v[2]);
        return new double[]{getWidth() / 2.0 + f * v[0] / -z, getHeight() / 2.0 - f * v[1] / -z,
                v[3], v[4], v[5], v[6], v[7], v[8]};
    }

    /**
     * {@code g2}'s clip with the Sun's disc left out, or null when the Sun is not drawn as a disc:
     * orbits, belts and the like are drawn with it, so their lines do not cross the photosphere.
     */
    private Shape clipOutSun(Graphics2D g2) {
        if (!sunDisc) return null;
        Shape c = g2.getClip();
        Area a = new Area(c != null ? c : new Rectangle(0, 0, getWidth(), getHeight()));
        a.subtract(new Area(new Ellipse2D.Double(sunGX - sunGR, sunGY - sunGR, 2 * sunGR, 2 * sunGR)));
        return a;
    }

    /**
     * The Milky Way, rendered per pixel from the brightness map at quarter resolution and
     * smoothed up — cached, so it costs nothing until the view turns or the window resizes.
     */
    private void drawMilkyWayBackdrop(Graphics2D g2, int w, int h, double f, StarCatalog cat) {
        int bw = Math.max(1, w / 4), bh = Math.max(1, h / 4);
        String key = bw + "x" + bh + ":" + (float) viewYawRad + ":" + (float) viewPitchRad + ":" + (float) viewRollRad + ":" + (float) f;
        if (!key.equals(mwBackdropKey) || mwBackdrop == null) {
            mwBackdropKey = key;
            mwBackdrop = new BufferedImage(bw, bh, BufferedImage.TYPE_INT_ARGB);
            double fs = f / 4.0, cx = bw / 2.0, cy = bh / 2.0;
            int[] px = new int[bw * bh];
            for (int y = 0; y < bh; y++) {
                for (int x = 0; x < bw; x++) {
                    // View ray (xv, sd, zv = −focal) → world direction (inverse of skyToScreen's rotation).
                    double xv = -(x + 0.5 - cx), sd = y + 0.5 - cy, zv = -fs;   // un-flip screen x (see skyToScreen)
                    if (viewSinR != 0) {                                      // un-roll
                        double xs = -xv, r = xs * viewCosR - sd * viewSinR;
                        sd = xs * viewSinR + sd * viewCosR; xv = -r;
                    }
                    double yr = sd * viewCosP + zv * viewSinP;
                    double wz = -sd * viewSinP + zv * viewCosP;
                    double wx = xv * viewCosY + yr * viewSinY;
                    double wy = -xv * viewSinY + yr * viewCosY;
                    double n = Math.sqrt(wx * wx + wy * wy + wz * wz);
                    double[] q = Astro.eclToEq(-wy / n, wx / n, wz / n);     // world {ye,−xe,ze} → ecliptic → ICRF
                    float b = cat.milkyWay(q[0], q[1], q[2]);
                    int a = (int) (95 * Math.pow(b, 0.85));
                    px[y * bw + x] = (a << 24) | (178 << 16) | (192 << 8) | 228;
                }
            }
            mwBackdrop.setRGB(0, 0, bw, bh, px, 0, bw);
        }
        Object oldI = g2.getRenderingHint(RenderingHints.KEY_INTERPOLATION);
        g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g2.drawImage(mwBackdrop, 0, 0, w, h, null);
        if (oldI != null) g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, oldI);
    }

    private static int clamp255(int v) { return v < 0 ? 0 : v > 255 ? 255 : v; }

    @Override
    protected void paintComponent(Graphics g) {
        super.paintComponent(g);
        Graphics2D g2 = (Graphics2D) g;
        g2.setComposite(AlphaComposite.SrcOver);
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g2.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
        g2.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);

        int cx = getWidth() / 2, cy = getHeight() / 2;
        pendingLabels.clear();   // collected during this paint, placed non-overlapping at the end
        gpuFrame = null;         // (a frame cut short by an exception is dropped)
        if (meterCleared != meterFrame) {             // the first strip of a new frame (see meterFrame)
            meterCleared = meterFrame;
            synchronized (meterSums) { meterSums[0] = meterSums[1] = meterSums[2] = 0; }
        }

        lastPaint3D = !earthExplorerActive && !skyViewActive;
        // Google-Earth-style surface explorer takes over the whole canvas when active.
        if (earthExplorerActive) { drawEarthExplorer(g2); return; }
        // The planetarium likewise takes over the canvas.
        if (skyViewActive) {
            skyView().paint(g2, getWidth(), getHeight());
            if (lessonActive()) lessonStudio.paintOverlay(g2, getWidth(), getHeight());
            return;
        }

        // The Sun on screen (at the origin, offset by the barycentre), and the exposure the
        // view takes from it: both are needed before anything is drawn.
        double sunWorldX = sunBarycenterX;
        double sunWorldY = sunBarycenterY;
        double sunR = discRadiusPx(SUN_RADIUS_M, sunWorldX, sunWorldY, 0);
        boolean sunVisible = inFront(sunWorldX, sunWorldY, 0);   // behind the camera when zoomed onto a day-side
        double sunCX = projX(sunWorldX, sunWorldY, 0);
        double sunCY = projY(sunWorldX, sunWorldY, 0);
        double sunXpix = sunCX - sunR;
        double sunYpix = sunCY - sunR;
        bodyAdapt = cinematicFrame ? 1 : bodyAdaptation();
        double bodyAdapt0 = bodyAdapt;
        if (autoWeight > 0) bodyAdapt = Math.pow(bodyAdapt, 1 - autoWeight);   // a metered exposure takes its place
        // In a lesson the Sun, when it is shown resolved, is the subject: the meter reads it
        // wherever it is on the stage, so its disc shows its surface rather than a glare. Only
        // on the stage: a Sun off the screen (beside a crescent Moon seen from Earth) is not
        // looked at, and an intro is exposed as a camera would be, with the Sun as glare.
        sunAdapt = cinematicFrame || !sunVisible || !shadingEnabled ? 1
                : lessonActive() && shot == null && sunR >= LESSON_SUN_METER_R
                        && discScreenArea(sunCX, sunCY, sunR, getWidth(), getHeight()) > 0 ? SUN_METER_TARGET / SolarDisc.RADIANCE
                : sunAdaptation(sunCX, sunCY, sunR, getWidth(), getHeight());
        restExposure = bodyAdapt0 * sunAdapt;   // the view's own, before a meter weighs in
        if (autoWeight > 0) sunAdapt = Math.pow(sunAdapt, 1 - autoWeight);
        sunGlare = sunVisible && shadingEnabled;
        sunDisc = sunVisible && sunR >= 1;
        sunSphere = false;
        sunGX = sunCX; sunGY = sunCY; sunGR = sunR;
        sunOccluders.clear();
        System.arraycopy(viewDir(sunCX, sunCY), 0, sunDir, 0, 3);
        sunAlphaEye = sunR > 0 ? Math.asin(Math.min(1, 1 / lensFor(sunCX, sunCY, sunR).k)) : 0;

        // The bodies go to the GPU, if it is on: the sky into its canvas, the rest of the scene
        // into an overlay laid over the bodies at the end (see beginGpuFrame).
        g2 = beginGpuFrame(g2);

        // Deep-space background + starfield.
        drawStarfield(g2, getWidth(), getHeight());

        // From here on the scene paints into the GPU frame's overlay.
        g2 = toGpuOverlay(g2);

        // Sun body: textured (emissive, slow equatorial spin) when a map exists,
        // otherwise a hot-core radial gradient.
        Paint oldPaint = g2.getPaint();
        boolean sunTextured = sunVisible && sunR > 2 && drawTexturedSphere(g2, "sun", sunCX, sunCY, sunR,
                obliquityPole(0.0), spinAngle(SUN_ROTATION_H), true, 0, 0, 1);   // emissive: light direction unused
        sunSphere = sunTextured && shadingEnabled;
        if (sunVisible && !sunTextured && !(shadingEnabled && sunR <= 2)) {   // (a point Sun is drawn with its glare)
            g2.setPaint(new RadialGradientPaint(
                    new Point2D.Double(sunCX - sunR * 0.25, sunCY - sunR * 0.25), (float) Math.max(1.0, sunR),
                    new float[]{0f, 0.6f, 1f},
                    new Color[]{new Color(255, 248, 220), new Color(255, 190, 70), new Color(240, 140, 30)}));
            g2.fill(new Ellipse2D.Double(sunXpix, sunYpix, 2*sunR, 2*sunR));
            g2.setPaint(oldPaint);
        }

        // Lines in the scene (belts, ice lines, orbits) stop at the Sun's disc.
        Shape sceneClip = g2.getClip(), sunClip = clipOutSun(g2);

        // Draw asteroid belt and Kuiper belt as rings
        if (sunClip != null) g2.setClip(sunClip);
        drawAsteroidBeltRing(g2, cx, cy);
        drawKuiperBeltRing(g2, cx, cy);

        // Draw ice lines
        drawIceLines(g2, cx, cy);
        if (sunClip != null) g2.setClip(sceneClip);

        // Draw planets and moons, far side first so nearer bodies occlude farther ones
        // (painter's algorithm) — the depth cue that makes the tilted view read as 3-D.
        Integer[] drawOrder = new Integer[NAMES.length];
        for (int k = 0; k < drawOrder.length; k++) drawOrder[k] = k;
        Arrays.sort(drawOrder, (p, q) -> Double.compare(
                viewDepth(planetX[p] + sunBarycenterX, planetY[p] + sunBarycenterY, planetZ[p]),
                viewDepth(planetX[q] + sunBarycenterX, planetY[q] + sunBarycenterY, planetZ[q])));
        for (int oi = 0; oi < drawOrder.length; oi++) {
            int i = drawOrder[oi];
            if (isPlanetVisible(i)) continue;

            // Planet positions are heliocentric, so add Sun's barycentric offset
            double worldX = planetX[i] + sunBarycenterX;
            double worldY = planetY[i] + sunBarycenterY;
            double worldZ = planetZ[i];
            if (!inFront(worldX, worldY, worldZ)) {           // behind the camera (zoomed in elsewhere)...
                if (MOON_NAMES[i].length > 0 && currentZoom > 10) {   // ...but its moons may be right in view
                    double dS = Math.sqrt(planetX[i] * planetX[i] + planetY[i] * planetY[i] + planetZ[i] * planetZ[i]);
                    drawMoonBodies(g2, i, worldX, worldY, worldZ, 0, 0, 0, dS > 1e-3 ? SUN_RADIUS_M / dS : 0, false, 0);
                }
                continue;
            }
            double px = projX(worldX, worldY, worldZ);
            double py = projY(worldX, worldY, worldZ);
            double pr = discRadiusPx(RADIUS_M[i], worldX, worldY, worldZ);   // its true outline under perspective
            // In a lesson the planets are the demonstration, so never let one shrink below a few
            // pixels (at orbit scale a true-size planet is far smaller than a pixel).
            double truePr = pr;
            if (lessonActive()) pr = Math.max(pr, i == EARTH_INDEX ? 6.0 : 5.0);
            // Its sunlight, by its distance from the Sun; a planet enlarged into a symbol for a
            // lesson is lit as at 1 AU, as all symbols are.
            double irr = pr > truePr ? 1 : irradianceAt(worldX, worldY, worldZ);
            // Its map's calibration to its measured albedo (a symbol shows its map as it is).
            // (Only for a body drawn as a disc or a point: finding it loads the map.)
            double gain = pr > truePr || !(pr > 2 || skyCamera) ? 1 : planetGain(i, planetMapKey(i));
            // Sun→planet light: exact view-frame direction for the sphere, eclipse and atmosphere.
            double[] pL = viewLight(worldX, worldY, worldZ);
            // Sun's angular radius (radians) as seen from this planet, from its true heliocentric
            // distance. This is what sizes an eclipse: the Moon's umbra shrinks to a thin track
            // because the Moon and Sun subtend almost the same angle from Earth.
            double distToSun = Math.sqrt(planetX[i] * planetX[i]
                    + planetY[i] * planetY[i] + planetZ[i] * planetZ[i]);
            double sunAngR = distToSun > 1e-3 ? SUN_RADIUS_M / distToSun : 0;

            // Draw orbit (respect visibility toggle). drawOrbitRing culls by the ring's true
            // projected bounding box and returns whether it is on screen, so a tilted/zoomed-in
            // orbit stays visible instead of being wrongly hidden.
            if (sunClip != null) g2.setClip(sunClip);
            boolean orbitShown = showPlanetOrbits && drawOrbitRing(g2, i);
            if (sunClip != null) g2.setClip(sceneClip);
            if (orbitShown) {
                // Perihelion (E=0) and aphelion (E=π) of the current inclined ellipse,
                // projected through the same 3-D transform as the orbit ring.
                if (showPerihelionAphelion) {
                    {
                        double[] periW = planetOrbitPoint(i, 0.0);
                        double[] apoW = planetOrbitPoint(i, Math.PI);
                        double periX = projX(periW[0] + sunBarycenterX, periW[1] + sunBarycenterY, periW[2]);
                        double periY = projY(periW[0] + sunBarycenterX, periW[1] + sunBarycenterY, periW[2]);
                        double apoX = projX(apoW[0] + sunBarycenterX, apoW[1] + sunBarycenterY, apoW[2]);
                        double apoY = projY(apoW[0] + sunBarycenterX, apoW[1] + sunBarycenterY, apoW[2]);

                        // Smart marker sizing: scale with zoom but maintain minimum visibility
                        // At low zoom (zoomed out), markers are smaller but still visible
                        double baseMarkerSize = 6.0;
                        double zoomFactor = Math.max(0.3, Math.min(1.5, currentZoom / 5.0));
                        double markerSize = baseMarkerSize * zoomFactor;

                        // Calculate opacity based on screen distance from center (fade markers that are far off-screen)
                        double periDistFromCenter = Math.hypot(periX - cx, periY - cy);
                        double apoDistFromCenter = Math.hypot(apoX - cx, apoY - cy);
                        double maxScreenDist = Math.hypot(getWidth(), getHeight()) / 2.0;

                        Font oldFont = g2.getFont();
                        float fontSize = (float)(9f + 4f * zoomFactor);

                        // Draw perihelion marker (red, closest to Sun)
                        if (periDistFromCenter < maxScreenDist * 1.5) {
                            int alpha = (int)(220 * Math.max(0.4, 1.0 - periDistFromCenter / (maxScreenDist * 1.5)));
                            g2.setColor(new Color(255, 80, 80, alpha));
                            g2.setStroke(new BasicStroke((float)(2.0f * zoomFactor)));
                            g2.draw(new Ellipse2D.Double(periX - markerSize, periY - markerSize,
                                                          2*markerSize, 2*markerSize));
                            g2.setFont(oldFont.deriveFont(Font.BOLD, fontSize));
                            g2.drawString("P", (int)(periX + markerSize + 3), (int)(periY - markerSize + 1));
                        }

                        // Draw aphelion marker (blue, farthest from Sun)
                        if (apoDistFromCenter < maxScreenDist * 1.5) {
                            int alpha = (int)(220 * Math.max(0.4, 1.0 - apoDistFromCenter / (maxScreenDist * 1.5)));
                            g2.setColor(new Color(80, 150, 255, alpha));
                            g2.setStroke(new BasicStroke((float)(2.0f * zoomFactor)));
                            g2.draw(new Ellipse2D.Double(apoX - markerSize, apoY - markerSize,
                                                          2*markerSize, 2*markerSize));
                            g2.setFont(oldFont.deriveFont(Font.BOLD, fontSize));
                            g2.drawString("A", (int)(apoX + markerSize + 3), (int)(apoY - markerSize + 1));
                        }

                        g2.setFont(oldFont);
                    }
                }
            }

            // (Saturn's rings are rendered together with its body by drawSaturn.)

            // Selection ring (drawn AFTER rings, BEFORE planet body so it doesn't get too thick from rotation)
            if (i == selectedPlanet) {
                g2.setColor(Color.YELLOW);
                g2.setStroke(new BasicStroke(2f));
                g2.draw(new Ellipse2D.Double(px - pr - 3, py - pr - 3, 2*pr + 6, 2*pr + 6));
            }

            // Draw planet body
            Ellipse2D.Double planetEllipse = new Ellipse2D.Double(px - pr, py - pr, 2*pr, 2*pr);

            // Prefer a textured 3-D sphere (correct tilt + sidereal spin, Sun-lit);
            // fall back to flat shading / color when no map exists for the body.

            // Eclipse occluders: this planet's moons cast shadow transits onto its disc
            // (e.g. Io's shadow on Jupiter, the Moon's shadow on Earth during a solar eclipse).
            // Positions are in planet-radius units in the view frame (x right, y up, z toward
            // viewer); the orbital plane is the screen plane, so z = 0. Radius = true ratio.
            // A moon is only included when its shadow can actually reach the disc, so the
            // per-pixel shadow test is skipped entirely in the (near-always) no-eclipse case.
            double[] pOcc = null; int pOccN = 0;
            if (showEclipses && shadingEnabled && MOON_A_M[i].length > 0 && currentZoom > 10) {
                int nm = MOON_A_M[i].length;
                double invR = 1.0 / RADIUS_M[i];
                double lpx = pL[0], lpy = pL[1], lpz = pL[2];   // view-frame Sun direction
                // worldToView is a proper rotation, so the occluder is used exactly where the
                // ephemeris puts it: the umbra is a pure ray-trace of the real lunar ephemeris.
                for (int m = 0; m < nm; m++) {
                    double[] rel = moonRelPos(i, m);
                    double[] v = worldToView(rel[0], rel[1], rel[2]);   // moon offset in the view frame
                    double[] occM = { v[0] * invR, v[1] * invR, v[2] * invR, 0 };
                    double mx = occM[0], my = occM[1], mz = occM[2];
                    double along = mx * lpx + my * lpy + mz * lpz;
                    if (along <= 0) continue;                 // moon not between disc and Sun
                    double rm = MOON_SIZE_RATIO[i][m];
                    double perp2 = mx * mx + my * my + mz * mz - along * along;
                    if (perp2 > (1 + rm) * (1 + rm)) continue; // shadow axis misses the disc
                    if (pOcc == null) pOcc = new double[nm * 4];
                    pOcc[4 * pOccN]     = mx;
                    pOcc[4 * pOccN + 1] = my;
                    pOcc[4 * pOccN + 2] = mz;
                    pOcc[4 * pOccN + 3] = rm;
                    pOccN++;
                }
                if (pOccN == 0) pOcc = null;
            }

            // The planet's atmosphere (Rayleigh and aerosol scattering, see Atmosphere), shaded
            // with the body in the same pass.
            Atmosphere atmo = showAtmosphere && shadingEnabled && pr > 2 ? Atmosphere.forPlanet(i) : null;

            // Moons beyond the planet first, so its disc and air lie over them (the nearer ones
            // are drawn after it, below).
            if (MOON_NAMES[i].length > 0 && currentZoom > 10)
                drawMoonBodies(g2, i, worldX, worldY, worldZ, px, py, pr, sunAngR, true, -1);

            String texKey = NAMES[i].toLowerCase();
            boolean textured = false;
            if (pr > 2 && hasTexture(texKey)) {
                nextIrr = irr; nextGain = gain;
                if (i == 5) {   // Saturn: raytraced sphere + textured ring + mutual shadows
                    textured = drawSaturn(g2, px, py, pr, planetSpin(i),
                            !shadingEnabled, showRings, pL[0], pL[1], pL[2], atmo, sunAngR);
                } else {
                    // Spin anchored to the body's real orientation: Earth is phase-locked to the
                    // wall clock, the other planets to their IAU prime-meridian model, so the
                    // meridian facing the Sun is the one truly at local noon for the current date.
                    double spin = planetSpin(i);
                    textured = drawTexturedSphere(g2, texKey, px, py, pr,
                            planetPole(i), spin,
                            !shadingEnabled, pL[0], pL[1], pL[2], pOcc, pOccN, sunAngR, atmo,
                            REGOLITH[i], null);
                }
            }
            if (!textured) {
                // Untextured bodies (dwarf/minor planets) still get a true 3-D ray-traced
                // terminator + eclipse shadows by pushing a flat-colour sphere through the SAME
                // shader the mapped planets and moons use (see the moon path above). The shadow
                // is derived from the view-frame Sun direction and per-pixel surface normals, so
                // it stays correct under any camera yaw/pitch, spin rate or orbital motion —
                // unlike the old screen-space gradient, which skewed when the camera rotated.
                boolean flatShaded = false;
                if (shadingEnabled && pr > 2) {
                    String flatKey = ensureFlatTexture(COLORS[i].getRGB());
                    nextIrr = irr; nextGain = gain;
                    flatShaded = drawTexturedSphere(g2, flatKey, px, py, pr,
                            planetPole(i), planetSpin(i),
                            false, pL[0], pL[1], pL[2], pOcc, pOccN, sunAngR, atmo,
                            REGOLITH[i], null);
                }
                if (!flatShaded && skyCamera && shadingEnabled && pr > 0) {   // photographed: a point of its true light
                    drawPointBody(g2, hasTexture(texKey) ? texKey : ensureFlatTexture(COLORS[i].getRGB()),
                            px, py, pr, pL[0], pL[1], pL[2], REGOLITH[i], irr * gain);
                } else if (!flatShaded) {
                    g2.setColor(COLORS[i]);
                    g2.fill(planetEllipse);
                }
            }

            // Light-time view: a hollow marker where the body really is now, joined to where it
            // is seen — the gap is how far it moved while its light was on the way to Earth.
            if (apparentPositions && i != EARTH_INDEX) {
                double tx = trueX[i] + sunBarycenterX, ty = trueY[i] + sunBarycenterY, tz = trueZ[i];
                if (inFront(tx, ty, tz)) {
                    double gx = projX(tx, ty, tz), gy = projY(tx, ty, tz);
                    double gr = Math.max(pr, 3.5);
                    g2.setColor(new Color(150, 220, 255, 150));
                    g2.setStroke(new BasicStroke(1f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER, 1f, new float[]{3f, 3f}, 0f));
                    if (Math.hypot(gx - px, gy - py) > gr + pr) g2.draw(new java.awt.geom.Line2D.Double(px, py, gx, gy));
                    g2.setStroke(new BasicStroke(1f));
                    g2.draw(new Ellipse2D.Double(gx - gr, gy - gr, 2 * gr, 2 * gr));
                }
            }

            // Queue the name for the non-overlapping label pass. Major planets outrank dwarf
            // planets, and the selected/followed body outranks everything, so crowded views drop
            // the least important labels rather than letting them collide.
            if (showLabels) {
                int pri = (i < 8) ? 80 : 62;
                if (i == selectedPlanet || i == cameraFocusIndex) pri += 40;
                float labelSize = (float)(11f + Math.min(3f, currentZoom * 0.5f));
                String label = NAMES[i];
                if (apparentPositions && i != EARTH_INDEX) label += "  · seen " + formatDuration(lightTimeSec[i]) + " ago";
                pendingLabels.add(new LabelReq(label, px, py, pr, Color.WHITE,
                        labelSize, i < 8, pri, viewDepth(worldX, worldY, worldZ)));
            }


            // Draw moons (same as before)
            if (MOON_NAMES[i].length > 0) {
                // Moon orbit rings: trace the SAME 3-D inclined orbit the moon body follows, so the
                // moon sits exactly on its ring and the ring shows its real orbital tilt.
                if (currentZoom > ORBIT_VISIBLE_ZOOM && (!(cinematicFrame || shot != null) || showPlanetOrbits))
                for (int m = 0; m < MOON_A_M[i].length; m++) {
                    if (!moonRingMayShow(i, m, worldX, worldY, worldZ)) continue;
                    int seg = orbitSegments(MOON_A_M[i][m]);
                    Path2D.Double mpath = new Path2D.Double();
                    boolean pen = false;
                    double periodSec = MOON_PERIOD_DAYS[i][m] * DAY;
                    for (int j = 0; j <= seg; j++) {
                        // Trace the moon's real path over one orbit centred on now, so the ring
                        // and the ephemeris-driven body coincide (and show any precession).
                        double[] off = moonOffsetWorld(i, m, simTimeSec + (j / (double) seg - 0.5) * periodSec);
                        double wx = worldX + off[0], wy = worldY + off[1], wz = worldZ + off[2];
                        if (!inFront(wx, wy, wz)) { pen = false; continue; }   // clip behind-camera arc
                        double x = projX(wx, wy, wz), y = projY(wx, wy, wz);
                        if (!pen) { mpath.moveTo(x, y); pen = true; } else mpath.lineTo(x, y);
                    }
                    g2.setColor(new Color(100, 150, 100, 80));  // Green-tinted for moon orbits
                    g2.setStroke(new BasicStroke(0.8f));
                    g2.draw(mpath);
                }

                // Draw moon bodies (only when zoomed in)
                if (currentZoom > 10) drawMoonBodies(g2, i, worldX, worldY, worldZ, px, py, pr, sunAngR, true, 1);
            }
        }

        // Draw user-added comets / asteroids (with anti-sunward tails for comets)
        if (!smallBodies.isEmpty()) {
            drawSmallBodies(g2);
        }

        // Draw velocity vectors for planets (educational feature)
        if (showVelocityVectors) {
            drawVelocityVectors(g2, cx, cy);
        }

        // Spacecraft: trails and markers of the playing mission (and of any craft in flight),
        // and the planner's transfer arc.
        if (!lessonActive() && !((cinematicFrame || shot != null) && !showLabels)) {   // spacecraft markers go with the labels
            missionPlayer.paintScene(g2);
            if (transferPlanner != null && transferPlanner.isVisible()) transferPlanner.paintScene(g2);
        }

        // The scene is complete: draw its bodies and lay the overlay over them.
        g2 = endGpuFrame(g2);

        // The Sun's glare, over the finished scene (or, when its disc is under two pixels
        // across, the Sun itself as a point).
        if (sunGlare) drawSunGlare(g2);

        // Place all collected body labels in one non-overlapping pass (over every body).
        drawPendingLabels(g2);
        if (cinematicFrame) {
            if (cinema != null) cinema.paint(g2, getWidth(), getHeight());
            return;
        }
        drawNotice(g2);

        // A shot in place: the scene alone, its title card and how to take the view back.
        if (shot != null) {
            if (lessonActive()) lessonStudio.paintOverlay(g2, getWidth(), getHeight());   // (subtitles in present mode)
            paintShotCard(g2);
            return;
        }

        // During a lesson its annotations and readouts take the place of the sim's own HUD panels.
        if (lessonActive()) {
            lessonStudio.paintOverlay(g2, getWidth(), getHeight());
            drawDynamicScale(g2, getHeight());
            return;
        }

        // Draw dynamic scale ruler at bottom-left
        drawDynamicScale(g2, getHeight());

        // Modern HUD (top-left status panel)
        drawHud(g2);

        // Optional Sun info panel (toggled with U)
        if (showSunInfo) drawSunInfo(g2);

        // A playing mission's panel takes the right-hand side.
        if (missionPlayer.isActive()) { missionPlayer.paintOverlay(g2); return; }

        // Info panel
        if (selectedPlanet != -1) {
            int i = selectedPlanet;

            // Dynamic sizing based on uiSize setting
            int panelWidth, marginRight, marginTop;
            float headerFontSize, normalFontSize;
            int lineSpacing, topPadding, sidePadding;

            switch (uiSize) {
                case SMALL:
                    panelWidth = 240;
                    marginRight = 12;
                    marginTop = 12;
                    headerFontSize = 9f;
                    normalFontSize = 8f;
                    lineSpacing = 12;
                    topPadding = 18;
                    sidePadding = 10;
                    break;
                case NORMAL:
                    panelWidth = 280;
                    marginRight = 15;
                    marginTop = 15;
                    headerFontSize = 11f;
                    normalFontSize = 10f;
                    lineSpacing = 14;
                    topPadding = 22;
                    sidePadding = 12;
                    break;
                case LARGE:
                default:
                    panelWidth = 340;
                    marginRight = 18;
                    marginTop = 18;
                    headerFontSize = 12f;
                    normalFontSize = 11f;
                    lineSpacing = 16;
                    topPadding = 25;
                    sidePadding = 15;
                    break;
            }

            // Calculate dynamic height based on actual content
            int baseLines = 12;  // Header + Name + Radius + Distance + Speed + a/e + Peri/Apo + Period + Orbit progress + Central mass + Moons count
            int extraKeplerLines = showKeplersLaw ? 6 : 0;  // Header + divider + 3 calculation steps + result with error
            int extraMoonLines = 0;
            if (selectedMoon >= 0 && selectedMoon < MOON_NAMES[i].length) {
                extraMoonLines = 7;  // Moon header, spacing, name, a/e, peri/apo, sidereal, synodic
            }

            int totalLines = baseLines + extraKeplerLines + extraMoonLines;
            int w = panelWidth;
            int h = (topPadding + 10) + (totalLines * lineSpacing) + 10;  // Top padding + lines + bottom padding
            int x0 = getWidth() - w - marginRight, y0 = marginTop;

            // Modern gradient panel background
            GradientPaint gradient = new GradientPaint(
                x0, y0, new Color(20, 25, 40, 240),
                x0, y0 + h, new Color(15, 20, 35, 240)
            );
            g2.setPaint(gradient);
            g2.fillRoundRect(x0, y0, w, h, 15, 15);

            // Accent border with glow effect
            g2.setColor(new Color(100, 150, 255, 180));
            g2.setStroke(new BasicStroke(2f));
            g2.drawRoundRect(x0, y0, w, h, 15, 15);
            g2.setColor(new Color(100, 150, 255, 60));
            g2.setStroke(new BasicStroke(4f));
            g2.drawRoundRect(x0 - 1, y0 - 1, w + 2, h + 2, 16, 16);

            // Use a modern, clean font
            Font oldFont = g2.getFont();
            g2.setFont(oldFont.deriveFont(Font.PLAIN, normalFontSize));

            int lineY = y0 + topPadding;
            int lineStep = lineSpacing;
            int colX = x0 + sidePadding;

            // Header with accent color
            g2.setFont(oldFont.deriveFont(Font.BOLD, headerFontSize));
            g2.setColor(new Color(120, 180, 255));
            g2.drawString("PLANET", colX, lineY);
            lineY += lineStep + 4;

            g2.setFont(oldFont.deriveFont(Font.PLAIN, normalFontSize));
            g2.setColor(new Color(255, 255, 255));
            g2.drawString("Name: " + NAMES[i], colX, lineY); lineY += lineStep;

            // Planet core properties with improved colors
            g2.setColor(new Color(220, 230, 250));
            g2.drawString(String.format("Radius: %.0f km", RADIUS_M[i]/1_000), colX, lineY); lineY += lineStep;
            if (Double.isFinite(planetDistM[i])) {
                g2.drawString(String.format("Distance: %.3f AU (%.0f km)",
                        planetDistM[i]/AU, planetDistM[i]/1_000.0), colX, lineY);
                lineY += lineStep;
            }
            g2.drawString(String.format("Speed: %.2f km/s", planetSpeedKmS[i]), colX, lineY); lineY += lineStep;
            if (i != EARTH_INDEX) {
                g2.drawString("Light-time to Earth: " + formatDuration(lightTimeSec[i]), colX, lineY); lineY += lineStep;
            }

            // Osculating orbit: the ellipse the planet is on right now (it slowly changes as
            // the other planets pull on it).
            double a_m = oscA[i];
            double e = oscE[i];
            double periodYears = oscPeriodY[i];
            double periodDays = periodYears * 365.25;
            double peri_m = a_m * (1.0 - e);
            double apo_m  = a_m * (1.0 + e);

            double M = oscM[i];
            double frac = (M % (2 * Math.PI)) / (2 * Math.PI);
            if (frac < 0) frac += 1.0;
            double pct = frac * 100.0;

            g2.drawString(String.format("a: %.3f AU  e: %.3f", a_m / AU, e), colX, lineY); lineY += lineStep;
            g2.drawString(String.format("Peri: %.3f AU  Apo: %.3f AU", peri_m / AU, apo_m / AU), colX, lineY); lineY += lineStep;
            g2.drawString(String.format("Period: %.1f d (%.2f y)", periodDays, periodYears), colX, lineY); lineY += lineStep;

            // Kepler's 3rd Law overlay (Education > Overlays) with the worked calculation
            if (showKeplersLaw) {
                double aAU = a_m / AU;
                double pSquared = periodYears * periodYears;
                double aCubed = aAU * aAU * aAU;
                double ratio = pSquared / aCubed;

                // Add spacing before Kepler's Law section
                lineY += (int)(lineStep * 0.3);

                // Draw prominent header with divider line
                g2.setFont(oldFont.deriveFont(Font.BOLD, headerFontSize));
                g2.setColor(new Color(255, 200, 80));
                g2.drawString("KEPLER'S 3RD LAW", colX, lineY);
                lineY += lineStep;

                // Draw divider line under header
                g2.setColor(new Color(255, 200, 80, 150));
                g2.setStroke(new BasicStroke(1.5f));
                g2.drawLine(colX, lineY - (int)(lineStep * 0.7), colX + w - (sidePadding * 2) - 8, lineY - (int)(lineStep * 0.7));

                // Show calculation steps with emphasis
                g2.setFont(oldFont.deriveFont(Font.PLAIN, normalFontSize * 0.95f));
                g2.setColor(new Color(230, 230, 250));

                // Step 1: Show P² calculation
                g2.drawString(String.format("P² = (%.2f y)² = %.4f y²", periodYears, pSquared), colX, lineY);
                lineY += lineStep;

                // Step 2: Show a³ calculation
                g2.drawString(String.format("a³ = (%.3f AU)³ = %.4f AU³", aAU, aCubed), colX, lineY);
                lineY += lineStep;

                // Step 3: Show the ratio calculation with highlight
                int boxHeight = (int)(lineStep * 1.3);
                {
                    g2.setColor(new Color(255, 200, 50, 60));
                    g2.fillRoundRect(colX - 6, lineY - (int)(lineStep * 0.85), w - (sidePadding * 2), boxHeight, 8, 8);

                    // Draw border around result
                    g2.setColor(new Color(255, 220, 80, 200));
                    g2.setStroke(new BasicStroke(2.0f));
                    g2.drawRoundRect(colX - 6, lineY - (int)(lineStep * 0.85), w - (sidePadding * 2), boxHeight, 8, 8);
                }

                // Final ratio with larger, bold text
                g2.setFont(oldFont.deriveFont(Font.BOLD, normalFontSize * 1.15f));
                g2.setColor(new Color(255, 230, 100));
                g2.drawString(String.format("P² / a³ = %.4f", ratio), colX, lineY);

                // Show comparison to ideal value
                g2.setFont(oldFont.deriveFont(Font.PLAIN, normalFontSize * 0.9f));
                g2.setColor(new Color(180, 220, 255));
                double percentError = Math.abs(ratio - 1.0) * 100.0;
                g2.drawString(String.format("(%.2f%% from 1.000)", percentError), colX + (int)(w * 0.55), lineY);

                g2.setFont(oldFont.deriveFont(Font.PLAIN, normalFontSize));
                g2.setColor(new Color(220, 230, 250));
                lineY += lineStep + (int)(lineStep * 0.3);
            }

            g2.drawString(String.format("Orbit progress: %.1f%%", pct), colX, lineY); lineY += lineStep;

            g2.setColor(new Color(180, 200, 230));
            g2.drawString(String.format("Central mass: %.3e kg", sunMass), colX, lineY); lineY += lineStep;
            if (MOON_NAMES[i].length > 0) {
                g2.drawString(String.format("Moons: %d", MOON_NAMES[i].length), colX, lineY); lineY += lineStep;
            }

            // Moon metadata block when a moon is selected
            if (selectedMoon >= 0 && selectedMoon < MOON_NAMES[i].length) {
                int m = selectedMoon;
                lineY += lineStep + 2; // spacing before moon section

                g2.setFont(oldFont.deriveFont(Font.BOLD, headerFontSize));
                g2.setColor(new Color(150, 200, 255));
                g2.drawString("MOON", colX, lineY);
                lineY += lineStep + 2;

                g2.setFont(oldFont.deriveFont(Font.PLAIN, normalFontSize));
                g2.setColor(new Color(255, 255, 255));
                g2.drawString("Name: " + MOON_NAMES[i][m], colX, lineY); lineY += lineStep;

                double aMoon = MOON_A_M[i][m];
                double eMoon = moonEcc(i, m);
                double periodSidDays = MOON_PERIOD_DAYS[i][m];
                double periMoon = aMoon * (1.0 - eMoon);
                double apoMoon  = aMoon * (1.0 + eMoon);

                // Approx synodic period relative to parent: 1 / (1/P_moon - 1/P_planet)
                double synodicDays;
                if (periodSidDays > 0 && periodDays > 0 && Math.abs(1.0/periodSidDays - 1.0/periodDays) > 1e-9) {
                    synodicDays = 1.0 / (1.0/periodSidDays - 1.0/periodDays);
                } else {
                    synodicDays = Double.NaN;
                }

                g2.setColor(new Color(220, 230, 250));
                g2.drawString(String.format("a: %.0f km  e: %.3f", aMoon/1_000.0, eMoon), colX, lineY); lineY += lineStep;
                g2.drawString(String.format("Peri: %.0f km  Apo: %.0f km", periMoon/1_000.0, apoMoon/1_000.0), colX, lineY); lineY += lineStep;
                g2.drawString(String.format("Sidereal period: %.2f d", periodSidDays), colX, lineY); lineY += lineStep;
                if (!Double.isNaN(synodicDays)) {
                    g2.drawString(String.format("Synodic vs %s: %.2f d", NAMES[i], synodicDays), colX, lineY);
                }
            }

            // Restore font
            g2.setFont(oldFont);
        }

    }

    /**
     * Modern top-left HUD: a translucent rounded status panel with an accent
     * title bar and clean key/value rows. Replaces the old plain white text.
     */
    private void drawHud(Graphics2D g2) {
        // Dynamic sizing
        float titleSize, rowSize;
        int pad, rowStep;
        switch (uiSize) {
            case SMALL -> { titleSize = 10f; rowSize = 10f; pad = 10; rowStep = 15; }
            case LARGE -> { titleSize = 14f; rowSize = 13f; pad = 16; rowStep = 21; }
            default    -> { titleSize = 12f; rowSize = 11.5f; pad = 13; rowStep = 18; }
        }

        // Build rows
        java.util.List<String[]> rows = new ArrayList<>();
        rows.add(new String[]{"Zoom", String.format("%.2f×  %s", currentZoom,
                followingPlanet && autoZoomEnabled ? "Auto" : "Manual")});
        rows.add(new String[]{"Time", formatTimeScale(timeScale)});
        String local = simLocalDateString();
        rows.add(new String[]{"Date", local != null ? local : simDateString()});
        if (local != null) rows.add(new String[]{"UTC", simDateString()});
        rows.add(new String[]{"Elapsed", String.format("%.2f yr", simTimeSec / (365.25 * DAY))});
        rows.add(new String[]{"Positions", apparentPositions ? "as seen from Earth  (T)" : "true  (T)"});
        if (viewPitchRad > 1e-4) {
            rows.add(new String[]{"View tilt", String.format("%.0f°  ( [ ]  \\ )", Math.toDegrees(viewPitchRad))});
        }
        if (followingMoon && cameraFocusIndex >= 0 && cameraFocusMoon >= 0) {
            rows.add(new String[]{"Tracking", NAMES[cameraFocusIndex] + " → " + MOON_NAMES[cameraFocusIndex][cameraFocusMoon]});
            rows.add(new String[]{"Moon r", String.format("%.0f km", MOON_RADIUS_M[cameraFocusIndex][cameraFocusMoon] / 1_000)});
        } else if (followingPlanet && cameraFocusIndex >= 0) {
            rows.add(new String[]{"Tracking", NAMES[cameraFocusIndex]});
            rows.add(new String[]{"Moons", String.valueOf(MOON_NAMES[cameraFocusIndex].length)});
        }

        Font oldFont = g2.getFont();
        Font titleFont = oldFont.deriveFont(Font.BOLD, titleSize);
        Font labelFont = oldFont.deriveFont(Font.PLAIN, rowSize);
        Font valueFont = oldFont.deriveFont(Font.BOLD, rowSize);

        // Measure width
        FontMetrics fmL = g2.getFontMetrics(labelFont);
        FontMetrics fmV = g2.getFontMetrics(valueFont);
        int labelCol = 0;
        for (String[] r : rows) labelCol = Math.max(labelCol, fmL.stringWidth(r[0]));
        int valueCol = 0;
        for (String[] r : rows) valueCol = Math.max(valueCol, fmV.stringWidth(r[1]));
        int gap = 12;
        String title = "SOLAR SYSTEM";
        int titleW = g2.getFontMetrics(titleFont).stringWidth(title);
        int contentW = Math.max(titleW, labelCol + gap + valueCol);
        int w = pad + contentW + pad;
        int titleBarH = (int) titleSize + pad;
        int h = titleBarH + rows.size() * rowStep + pad;
        int x0 = 14, y0 = 14;

        // Panel background (soft shadow + gradient + accent border)
        g2.setColor(new Color(0, 0, 0, 70));
        g2.fillRoundRect(x0 + 2, y0 + 3, w, h, 16, 16);
        g2.setPaint(new GradientPaint(x0, y0, new Color(20, 25, 40, 235),
                x0, y0 + h, new Color(14, 18, 32, 235)));
        g2.fillRoundRect(x0, y0, w, h, 16, 16);
        g2.setColor(new Color(100, 150, 255, 120));
        g2.setStroke(new BasicStroke(1.4f));
        g2.drawRoundRect(x0, y0, w, h, 16, 16);

        // Accent title
        int tx = x0 + pad;
        int ty = y0 + pad + (int) titleSize - 2;
        g2.setFont(titleFont);
        g2.setColor(new Color(120, 180, 255));
        g2.drawString(title, tx, ty);
        // Divider under title
        g2.setColor(new Color(100, 150, 255, 70));
        g2.setStroke(new BasicStroke(1f));
        g2.drawLine(x0 + pad, y0 + titleBarH - 2, x0 + w - pad, y0 + titleBarH - 2);

        // Rows
        int ry = y0 + titleBarH + (int) rowSize + 2;
        for (String[] r : rows) {
            g2.setFont(labelFont);
            g2.setColor(new Color(150, 165, 195));
            g2.drawString(r[0], x0 + pad, ry);
            g2.setFont(valueFont);
            g2.setColor(new Color(230, 238, 252));
            g2.drawString(r[1], x0 + pad + labelCol + gap, ry);
            ry += rowStep;
        }
        g2.setFont(oldFont);
    }

    /**
     * Small Sun information panel (toggled with U), styled to match the HUD.
     * Centered along the top edge.
     */
    private void drawSunInfo(Graphics2D g2) {
        float titleSize, rowSize;
        int pad, rowStep;
        switch (uiSize) {
            case SMALL -> { titleSize = 10f; rowSize = 10f; pad = 10; rowStep = 15; }
            case LARGE -> { titleSize = 14f; rowSize = 13f; pad = 16; rowStep = 21; }
            default    -> { titleSize = 12f; rowSize = 11.5f; pad = 13; rowStep = 18; }
        }

        String[][] rows = {
            {"Mass", String.format("%.4e kg", sunMass)},
            {"Radius", String.format("%,.0f km", SUN_RADIUS_M / 1_000.0)},
            {"Type", "G2V main-sequence star"},
        };
        String title = "SUN";

        Font oldFont = g2.getFont();
        Font titleFont = oldFont.deriveFont(Font.BOLD, titleSize);
        Font labelFont = oldFont.deriveFont(Font.PLAIN, rowSize);
        Font valueFont = oldFont.deriveFont(Font.BOLD, rowSize);

        FontMetrics fmL = g2.getFontMetrics(labelFont);
        FontMetrics fmV = g2.getFontMetrics(valueFont);
        int labelCol = 0, valueCol = 0;
        for (String[] r : rows) {
            labelCol = Math.max(labelCol, fmL.stringWidth(r[0]));
            valueCol = Math.max(valueCol, fmV.stringWidth(r[1]));
        }
        int gap = 12;
        int contentW = Math.max(g2.getFontMetrics(titleFont).stringWidth(title), labelCol + gap + valueCol);
        int w = pad + contentW + pad;
        int titleBarH = (int) titleSize + pad;
        int h = titleBarH + rows.length * rowStep + pad;
        int x0 = (getWidth() - w) / 2, y0 = 14;

        g2.setColor(new Color(0, 0, 0, 70));
        g2.fillRoundRect(x0 + 2, y0 + 3, w, h, 16, 16);
        g2.setPaint(new GradientPaint(x0, y0, new Color(40, 30, 16, 235),
                x0, y0 + h, new Color(28, 20, 10, 235)));
        g2.fillRoundRect(x0, y0, w, h, 16, 16);
        g2.setColor(new Color(255, 190, 90, 150));
        g2.setStroke(new BasicStroke(1.4f));
        g2.drawRoundRect(x0, y0, w, h, 16, 16);

        g2.setFont(titleFont);
        g2.setColor(new Color(255, 200, 110));
        g2.drawString(title, x0 + pad, y0 + pad + (int) titleSize - 2);
        g2.setColor(new Color(255, 190, 90, 70));
        g2.setStroke(new BasicStroke(1f));
        g2.drawLine(x0 + pad, y0 + titleBarH - 2, x0 + w - pad, y0 + titleBarH - 2);

        int ry = y0 + titleBarH + (int) rowSize + 2;
        for (String[] r : rows) {
            g2.setFont(labelFont);
            g2.setColor(new Color(200, 175, 140));
            g2.drawString(r[0], x0 + pad, ry);
            g2.setFont(valueFont);
            g2.setColor(new Color(252, 240, 220));
            g2.drawString(r[1], x0 + pad + labelCol + gap, ry);
            ry += rowStep;
        }
        g2.setFont(oldFont);
    }

    /**
     * Draw Kuiper belt (beyond Neptune)
     * Draw as a ring using concentric circles
     */
    // Stable, world-space belt particle distributions (angle + radius in AU).
    private double[] astAng, astRad, kuiAng, kuiRad;

    private void ensureBeltParticles() {
        if (astAng == null) {
            Random r = new Random(0xA57E401D);
            int n = 1100;
            astAng = new double[n]; astRad = new double[n];
            for (int i = 0; i < n; i++) {
                astAng[i] = r.nextDouble() * 2 * Math.PI;
                // concentrate mass toward the middle of the band
                double t = (r.nextDouble() + r.nextDouble()) / 2.0;
                astRad[i] = 2.15 + t * (3.25 - 2.15);
            }
        }
        if (kuiAng == null) {
            Random r = new Random(0x0CE1CE);
            int n = 1600;
            kuiAng = new double[n]; kuiRad = new double[n];
            for (int i = 0; i < n; i++) {
                kuiAng[i] = r.nextDouble() * 2 * Math.PI;
                double t = (r.nextDouble() + r.nextDouble()) / 2.0;
                kuiRad[i] = 30.0 + t * (55.0 - 30.0);
            }
        }
    }

    /**
     * Render a debris belt as a soft radial-gradient annulus overlaid with a
     * stable scatter of tiny particles that sit in world space (so they scale
     * and pan with the rest of the scene).
     */
    private void drawBelt(Graphics2D g2, int cx, int cy,
                          double innerAU, double outerAU,
                          Color band, Color dot,
                          double[] ang, double[] rad) {
        double pxPerAU = AU * METERS_TO_PIXELS * currentZoom;
        double innerPx = innerAU * pxPerAU;
        double outerPx = outerAU * pxPerAU;
        if (outerPx < 1.0) return;

        double sunScreenX = projX(sunBarycenterX, sunBarycenterY, 0);
        double sunScreenY = projY(sunBarycenterX, sunBarycenterY, 0);

        // Soft annulus glow (transparent core -> band color -> transparent edge)
        if (outerPx > 4) {
            float innerFrac = (float) Math.max(0.001, Math.min(0.98, innerPx / outerPx));
            float midFrac = Math.min(0.999f, (innerFrac + 1f) / 2f);
            Paint old = g2.getPaint();
            g2.setPaint(new RadialGradientPaint(
                    new Point2D.Double(sunScreenX, sunScreenY), (float) outerPx,
                    new float[]{0f, innerFrac, midFrac, 1f},
                    new Color[]{new Color(band.getRed(), band.getGreen(), band.getBlue(), 0),
                                new Color(band.getRed(), band.getGreen(), band.getBlue(), 0),
                                band,
                                new Color(band.getRed(), band.getGreen(), band.getBlue(), 0)}));
            g2.fill(new Ellipse2D.Double(sunScreenX - outerPx, sunScreenY - outerPx, 2 * outerPx, 2 * outerPx));
            g2.setPaint(old);
        }

        // Particle scatter
        int w = getWidth(), h = getHeight();
        for (int i = 0; i < ang.length; i++) {
            double rPx = rad[i] * pxPerAU;
            double sx = sunScreenX + Math.cos(ang[i]) * rPx;
            double sy = sunScreenY + Math.sin(ang[i]) * rPx;
            if (sx < -4 || sy < -4 || sx > w + 4 || sy > h + 4) continue;
            int alpha = 120 + ((i * 37) % 110);
            g2.setColor(new Color(dot.getRed(), dot.getGreen(), dot.getBlue(), alpha));
            int size = (i % 11 == 0) ? 2 : 1;
            g2.fillRect((int) sx, (int) sy, size, size);
        }
    }

    private void drawKuiperBeltRing(Graphics2D g2, int cx, int cy) {
        if (!showKuiperBelt) return;
        ensureBeltParticles();
        drawBelt(g2, cx, cy, 30.0, 55.0,
                new Color(150, 180, 215, 55),
                new Color(200, 220, 240),
                kuiAng, kuiRad);
    }

    /**
     * Draw asteroid belt (between Mars and Jupiter) as a soft particle band.
     */
    private void drawAsteroidBeltRing(Graphics2D g2, int cx, int cy) {
        if (!showAsteroidBelt) return;
        ensureBeltParticles();
        drawBelt(g2, cx, cy, 2.2, 3.2,
                new Color(200, 150, 90, 55),
                new Color(220, 180, 130),
                astAng, astRad);
    }

    /**
     * Draw frost lines for H2O and CO2
     * Shows regions where different volatile compounds can condense
     */
    private void drawIceLines(Graphics2D g2, int cx, int cy) {
        if (!showIceLines) return;

        // Center on Sun's barycentric position
        double sunScreenX = projX(sunBarycenterX, sunBarycenterY, 0);
        double sunScreenY = projY(sunBarycenterX, sunBarycenterY, 0);

        // H2O frost line (water ice): ~4.85 AU
        double h2oFrostLineAU = 4.85;
        double h2oFrostLinePx = h2oFrostLineAU * AU * METERS_TO_PIXELS * currentZoom;

        // CO2 frost line (dry ice): ~30.0 AU
        double co2FrostLineAU = 30.0;
        double co2FrostLinePx = co2FrostLineAU * AU * METERS_TO_PIXELS * currentZoom;

        // Only draw if visible
        if (h2oFrostLinePx > 1.0) {
            // H2O frost line: bright cyan with cyan label
            drawFrostLine(g2, sunScreenX, sunScreenY, h2oFrostLinePx, new Color(100, 200, 255, 120), "H2O Frost Line");
        }

        if (co2FrostLinePx > 1.0) {
            // CO2 frost line: pale blue with blue label
            drawFrostLine(g2, sunScreenX, sunScreenY, co2FrostLinePx, new Color(150, 180, 220, 100), "CO2 Frost Line");
        }
    }

    /**
     * Helper: Draw a single frost line with label and fade effect
     */
    private void drawFrostLine(Graphics2D g2, double cx, double cy, double radiusPx, Color color, String label) {
        // Draw main line
        g2.setColor(color);
        g2.setStroke(new BasicStroke(2f));
        Ellipse2D.Double circle = new Ellipse2D.Double(cx - radiusPx, cy - radiusPx, 2*radiusPx, 2*radiusPx);
        g2.draw(circle);

        // Draw fade/glow effect (3 circles with decreasing opacity)
        for (int i = 1; i <= 3; i++) {
            float alpha = color.getAlpha() / 255f * (1.0f - i / 4.0f);
            g2.setColor(new Color(color.getRed(), color.getGreen(), color.getBlue(), (int)(alpha * 255)));
            g2.setStroke(new BasicStroke(0.5f));
            double fadeRadius = radiusPx + i * 2;
            Ellipse2D.Double fadeCircle = new Ellipse2D.Double(cx - fadeRadius, cy - fadeRadius, 2*fadeRadius, 2*fadeRadius);
            g2.draw(fadeCircle);
        }

        // Draw label at top of frost line circle
        if (label != null) {
            g2.setColor(color);  // Use same color as line for label
            Font oldFont = g2.getFont();
            g2.setFont(oldFont.deriveFont(Font.BOLD, 11f));
            FontMetrics fm = g2.getFontMetrics();
            int labelWidth = fm.stringWidth(label);
            int labelX = (int)(cx - (double) labelWidth / 2);
            int labelY = (int)(cy - radiusPx - 5);  // Slightly above the line
            g2.drawString(label, labelX, labelY);
            g2.setFont(oldFont);
        }
    }

    /** Build planet {@code i}'s orbit as a projected screen path from its current osculating
     *  3-D ellipse (the orbit it is on right now), so the ring passes exactly through the
     *  planet, shows the real inclination, and tilts with the view. */
    private boolean drawOrbitRing(Graphics2D g2, int i) {
        double a = oscA[i];
        int seg = orbitSegments(a);
        double[] coef = orbitCoefficients(i);
        int W = getWidth(), H = getHeight();
        double m = 48;
        double minX = 1e18, minY = 1e18, maxX = -1e18, maxY = -1e18;
        // Build the ring as a projected polyline, lifting the pen across any arc that falls
        // behind the camera (which happens once you dolly inside the orbit) so it never wraps
        // to a garbage line. Bounding box is taken over the visible arc only.
        //
        // Zoomed in, the ring needs thousands of points to stay smooth but only a short arc of
        // it is on screen. So the ring is first sampled coarsely, on every k-th point of the
        // same grid, and only the coarse spans that can reach the screen are filled in with
        // the fine points between them. A span is skipped only when both its ends are in front
        // of the camera and its box, grown by its own chord length (far more than the arc can
        // bow away from its chord over 1/256 of an orbit), stays out of the view and its
        // margin. The fine points that are drawn are exactly the ones the full ring would use.
        int k = Math.max(1, seg / 256);
        Path2D.Double path = new Path2D.Double(Path2D.WIND_NON_ZERO, Math.min(seg + 2, 4096));
        double[] pt = new double[3];
        boolean pen = false, any = false;
        double px0 = 0, py0 = 0; boolean in0 = false;
        for (int j0 = 0; j0 <= seg; j0 += k) {
            int j1 = Math.min(j0 + k, seg);
            if (j0 == 0) {                                   // first coarse point
                in0 = orbitScreenPoint(coef, 2 * Math.PI * 0 / seg, pt);
                px0 = pt[0]; py0 = pt[1];
            }
            if (j1 == j0) {                                  // the closing point when k divides seg
                if (j0 == 0) {                               // (a ring of a single point: seg == 0)
                    if (in0) { path.moveTo(px0, py0); any = true; minX = maxX = px0; minY = maxY = py0; }
                }
                break;
            }
            boolean in1 = orbitScreenPoint(coef, 2 * Math.PI * j1 / seg, pt);
            double px1 = pt[0], py1 = pt[1];
            boolean refine = true;
            if (in0 && in1) {
                double grow = Math.hypot(px1 - px0, py1 - py0);
                double lo = Math.min(px0, px1) - grow, hi = Math.max(px0, px1) + grow;
                double tp = Math.min(py0, py1) - grow, bt = Math.max(py0, py1) + grow;
                refine = !(hi < -m || lo > W + m || bt < -m || tp > H + m);
                // The skipped span still counts toward the ring's extent, through its ends.
                for (int e = 0; e < 2 && !refine; e++) {
                    double sx = e == 0 ? px0 : px1, sy = e == 0 ? py0 : py1;
                    if (sx < minX) minX = sx; if (sx > maxX) maxX = sx;
                    if (sy < minY) minY = sy; if (sy > maxY) maxY = sy;
                    any = true;
                }
            }
            if (refine) {
                for (int j = j0; j <= j1; j++) {
                    if (j == j0 && j0 > 0 && pen) continue;      // already placed as the previous span's end
                    boolean in;
                    double sx, sy;
                    if (j == j0) { in = in0; sx = px0; sy = py0; }
                    else if (j == j1) { in = in1; sx = px1; sy = py1; }
                    else { in = orbitScreenPoint(coef, 2 * Math.PI * j / seg, pt); sx = pt[0]; sy = pt[1]; }
                    if (!in) { pen = false; continue; }
                    if (sx < minX) minX = sx; if (sx > maxX) maxX = sx;
                    if (sy < minY) minY = sy; if (sy > maxY) maxY = sy;
                    if (!pen) { path.moveTo(sx, sy); pen = true; } else path.lineTo(sx, sy);
                    any = true;
                }
            } else {
                pen = false;                                 // the next drawn span starts a new run
            }
            px0 = px1; py0 = py1; in0 = in1;
        }
        if (!any) return false;
        // Cull by the ring's TRUE projected bounding box (tilt/yaw-aware), so a foreshortened,
        // zoomed-in orbit is not wrongly hidden — the bug the old Sun-radius test had under tilt.
        if (maxX < -m || minX > W + m || maxY < -m || minY > H + m) return false;

        g2.setStroke(new BasicStroke(1f));
        g2.setColor(getOrbitColor(i));
        g2.draw(path);
        return true;
    }

    /**
     * Planet {@code i}'s current osculating ellipse as the constants of {@link #keplerXYZ}
     * (the rotation into world axes and the shift onto the planet's true position), so a ring
     * of thousands of points costs one cos and one sin per point:
     * {a, e, b, x←xr, x←yr, y←xr, y←yr, z←xr, z←yr, shiftX, shiftY, shiftZ} in world axes.
     */
    private double[] orbitCoefficients(int i) {
        double a = oscA[i], e = oscE[i], incl = oscI[i], Omega = oscNode[i], varpi = oscVarpi[i];
        double b = a * Math.sqrt(1 - e * e);
        double omega = varpi - Omega;
        double cO = Math.cos(Omega), sO = Math.sin(Omega);
        double cw = Math.cos(omega), sw = Math.sin(omega);
        double ci = Math.cos(incl), si = Math.sin(incl);
        double exX = (cO * cw - sO * sw * ci), exY = (-cO * sw - sO * cw * ci);
        double eyX = (sO * cw + cO * sw * ci), eyY = (-sO * sw + cO * cw * ci);
        double ezX = (sw * si), ezY = (cw * si);
        // eclToWorld: world = {ye, −xe, ze}
        return new double[]{ a, e, b, eyX, eyY, exX, exY, ezX, ezY,
                oscShift[3 * i], oscShift[3 * i + 1], oscShift[3 * i + 2] };
    }

    /**
     * Screen position of the orbit point at eccentric anomaly {@code E} into {@code out[0..1]};
     * false if it is behind the camera. Same arithmetic as {@link #planetOrbitPoint}.
     */
    private boolean orbitScreenPoint(double[] c, double E, double[] out) {
        double xr = c[0] * (Math.cos(E) - c[1]), yr = c[2] * Math.sin(E);
        double ye = c[3] * xr + c[4] * yr, xe = c[5] * xr + c[6] * yr, ze = c[7] * xr + c[8] * yr;
        double wx = ye + c[9] + sunBarycenterX, wy = -xe + c[10] + sunBarycenterY, wz = ze + c[11];
        if (!inFront(wx, wy, wz)) return false;
        out[0] = projX(wx, wy, wz); out[1] = projY(wx, wy, wz);
        return true;
    }

    /**
     * Number of straight segments to approximate an orbit of semi-major axis {@code aMeters}
     * so the polyline stays visually smooth <em>at the current zoom</em>. A fixed segment count
     * (the old 512) is fine zoomed out, but when zoomed in on a body the chords of a coarse
     * polygon bow visibly inside the true ellipse — the chord sagitta grows with on-screen
     * radius — so the planet, which is drawn at its exact position, appears to sit off its own
     * ring and to "oscillate" toward and away from it as it crosses successive chords. Scaling
     * the count with the on-screen size keeps the chord error sub-pixel: sagitta ≈ R·(π/seg)²/2,
     * so seg ≈ π·√(R_px / targetSagitta). Clamped so it is cheap zoomed out and bounded when
     * zoomed extremely far in (only on-screen orbits are ever tessellated, see the cull in paint).
     */
    private int orbitSegments(double aMeters) {
        double rPx = aMeters * METERS_TO_PIXELS * currentZoom;   // on-screen semi-major axis (px)
        int seg = (int) Math.ceil(Math.PI * Math.sqrt(Math.max(1.0, rPx) / 0.3));
        return Math.max(256, Math.min(seg, 16384));
    }



    // ------- Real-date planetarium mapping (simTimeSec = 0 is the J2000.0 epoch) -------

    /** J2000.0 = 2000-01-01 12:00 TT, treated as UTC here (the ~64 s offset is irrelevant visually). */
    private static final java.time.Instant J2000_INSTANT =
            java.time.LocalDateTime.of(2000, 1, 1, 12, 0, 0).toInstant(java.time.ZoneOffset.UTC);
    private static final java.time.format.DateTimeFormatter SIM_DATE_FMT =
            java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd  HH:mm");

    /** The simulated calendar instant for the current elapsed sim time (UTC), or null if out of range. */
    private java.time.LocalDateTime simDateTime() {
        try {
            return java.time.LocalDateTime.ofInstant(
                    J2000_INSTANT.plusSeconds((long) simTimeSec), java.time.ZoneOffset.UTC);
        } catch (Exception e) {
            return null;   // beyond the representable range at extreme time offsets
        }
    }

    /** Human-readable simulated date (UTC), or an elapsed-years fallback at extreme offsets. */
    private String simDateString() {
        java.time.LocalDateTime dt = simDateTime();
        if (dt == null) return String.format("J2000 %+.0f yr", simTimeSec / (365.25 * DAY));
        return dt.format(SIM_DATE_FMT);
    }

    /**
     * Time zone that dates are typed and shown in: the computer's own zone, like a desk clock
     * (and like Stellarium). The sim clock itself is UTC; this is only the human-facing label.
     */
    private final java.time.ZoneId displayZone = java.time.ZoneId.systemDefault();

    /** The sim instant in {@link #displayZone}, e.g. "2026-10-02  20:01 EDT", or null if out of range. */
    private String simLocalDateString() {
        try {
            java.time.ZonedDateTime z = J2000_INSTANT.plusSeconds((long) simTimeSec).atZone(displayZone);
            return z.format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd  HH:mm zzz"));
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * A plain-text snapshot of the live simulation state, injected into the AI
     * assistant's prompt so it can answer questions like "what planet am I
     * looking at?" or "how fast is time running?" accurately.
     */
    String aiContextSnapshot() {
        // The assistant asks from a background thread; the sim, sky and lesson state belong to
        // the Swing thread, so read them there.
        if (javax.swing.SwingUtilities.isEventDispatchThread()) return aiContextSnapshotNow();
        String[] out = new String[1];
        try { javax.swing.SwingUtilities.invokeAndWait(() -> out[0] = aiContextSnapshotNow()); }
        catch (Exception e) { return null; }
        return out[0];
    }

    private String aiContextSnapshotNow() {
        StringBuilder b = new StringBuilder(4096);
        b.append("Current view: ").append(skyViewActive ? "Sky from Earth (planetarium)"
                : earthExplorerActive ? "Earth Explorer (zoomed-in globe)" : "3-D Solar System").append('\n');
        b.append("Simulated date/time (UTC): ").append(simDateString()).append('\n');
        String local = simLocalDateString();
        if (local != null) b.append("Same instant in the user's time zone (").append(displayZone).append("): ").append(local).append('\n');
        b.append("Elapsed since J2000 epoch: ")
         .append(String.format("%.2f years", simTimeSec / (365.25 * DAY))).append('\n');
        b.append("Time speed: ").append(formatTimeScale(timeScale))
         .append(simulationPaused ? " (PAUSED)" : " (running)").append('\n');

        String selName = (selectedPlanet >= 0 && selectedPlanet < NAMES.length)
                ? NAMES[selectedPlanet] : "none";
        b.append("Selected body: ").append(selName).append('\n');

        // Which planet's moon system is active (the one being followed, else selected).
        int moonParent = (cameraFocusIndex >= 0) ? cameraFocusIndex : selectedPlanet;
        if (selectedMoon >= 0 && moonParent >= 0 && moonParent < MOON_NAMES.length
                && selectedMoon < MOON_NAMES[moonParent].length) {
            b.append("Selected moon: ").append(MOON_NAMES[moonParent][selectedMoon])
             .append(" (of ").append(NAMES[moonParent]).append(")\n");
        }

        if (followingMoon && moonParent >= 0 && cameraFocusMoon >= 0
                && cameraFocusMoon < MOON_NAMES[moonParent].length) {
            b.append("Camera is following: moon ")
             .append(MOON_NAMES[moonParent][cameraFocusMoon])
             .append(" of ").append(NAMES[moonParent]).append('\n');
        } else if (followingPlanet && cameraFocusIndex >= 0 && cameraFocusIndex < NAMES.length) {
            b.append("Camera is following: ").append(NAMES[cameraFocusIndex]).append('\n');
        } else {
            b.append("Camera is following: nothing (free / whole-system view)\n");
        }

        b.append("Zoom mode: ")
         .append(switch (zoomMode) { case 0 -> "Planet"; case 1 -> "Orbit"; default -> "Manual"; })
         .append("; auto-zoom ").append(autoZoomEnabled ? "on" : "off").append('\n');
        b.append("Planet orbits shown: ").append(showPlanetOrbits ? "yes" : "no")
         .append("; labels shown: ").append(showLabels ? "yes" : "no")
         .append("; barycentric (Sun-wobble) frame: ").append(barycentricFrame ? "on" : "off")
         .append('\n');
        if (lessonStudio != null) {
            b.append("\n=== LESSON STUDIO ===\n");
            try { b.append(lessonStudio.aiContext()); } catch (Exception e) { b.append("(lesson state unavailable)\n"); }
        }
        b.append("\n=== LOCAL SKY (from the observer's location at the simulated time; ")
         .append(skyViewActive ? "the user is looking at this sky right now" : "the Sky from Earth view is not open, so this is what it would show")
         .append(") ===\n");
        try { b.append(skyView().aiDescribe(simTimeSec, skyViewActive)); } catch (Exception e) { b.append("(sky unavailable)\n"); }
        return b.toString();
    }

    /**
     * Jump the whole simulation to a real calendar date/time: sets sim time and places every
     * body at the state it has then — planets, dwarf planets and minor bodies from the N-body
     * integration, Earth's Moon from {@link MoonEphemeris}, other moons from
     * {@link SatelliteEphemeris}. Works while paused, so it acts as a date scrubber.
     */
    void goToDate(java.time.LocalDateTime dt) {
        long secs = java.time.Duration.between(J2000_INSTANT,
                dt.toInstant(java.time.ZoneOffset.UTC)).getSeconds();
        goToSimTime(secs);
    }

    /** Place every body at its state {@code secs} seconds after J2000 (see {@link #goToDate}). */
    void goToSimTime(double secs) {
        glideTarget = Double.NaN;                // a jump ends any glide
        simTimeSec = secs;
        // A jump of centuries means integrating that far from the nearest cached checkpoint
        // (~0.4 s per century the first time); show a busy cursor meanwhile.
        Cursor old = getCursor();
        setCursor(Cursor.getPredefinedCursor(Cursor.WAIT_CURSOR));
        try { updateEphemeris(); } finally { setCursor(old); }
        updateTimeScaleLabel();
        repaint();
    }

    // ------- Ephemeris: integrated heliocentric states (see NBodyEphemeris) -------

    /** GM(Moon) / GM(Earth + Moon), DE440: how far Earth's centre sits from the Earth–Moon barycentre. */
    private static final double MOON_MASS_FRACTION = 4902.800118 / 403503.235502;
    private static final double AU_KM = AU / 1000.0;

    /** Ecliptic-J2000 vector (x → equinox, z → ecliptic north) to the sim's world axes {ye, −xe, ze}. */
    static double[] eclToWorld(double x, double y, double z) { return new double[]{ y, -x, z }; }

    /**
     * Offset (AU, ecliptic J2000) of planet {@code i}'s centre from its system barycentre — the
     * reflex of its moons (Earth: the Moon from the lunar theory) — or null if it has none.
     */
    private static double[] centreOffsetAU(int i, double simSec) {
        if (i == EARTH_INDEX) {
            double[] m = MoonEphemeris.geocentricEclipticAU(simSec);
            return new double[]{ -MOON_MASS_FRACTION * m[0], -MOON_MASS_FRACTION * m[1], -MOON_MASS_FRACTION * m[2] };
        }
        if (SatelliteEphemeris.count(i) == 0) return null;
        double[] o = SatelliteEphemeris.centreOffsetKm(i, Astro.ttSeconds(simSec));
        return new double[]{ o[0] / AU_KM, o[1] / AU_KM, o[2] / AU_KM };
    }

    /** Move body {@code i}'s state in {@code s} from its system barycentre to the planet's centre. */
    private static void toPlanetCentre(double[] s, int i, double simSec) {
        double[] o = centreOffsetAU(i, simSec);
        if (o == null) return;
        double[] a = centreOffsetAU(i, simSec - 60), b = centreOffsetAU(i, simSec + 60);
        for (int c = 0; c < 3; c++) {
            s[6 * i + c] += o[c];
            s[6 * i + 3 + c] += (b[c] - a[c]) / (120.0 / DAY);   // AU/day
        }
    }

    /**
     * Heliocentric ecliptic-J2000 states {x,y,z,vx,vy,vz} (AU, AU/day) of every integrated body
     * at UTC sim time {@code simSec} — planets at their own centres, minor bodies as integrated —
     * followed by the Sun's position relative to the Solar-System barycentre (3 more doubles, AU).
     */
    static double[] ephemerisStates(double simSec) { return ephemerisStates(simSec, null); }

    /** As {@link #ephemerisStates(double)}, also copying the massive bodies' system-barycentre states into {@code bary}. */
    static double[] ephemerisStates(double simSec, double[] bary) {
        int n = NBodyEphemeris.N_BODIES;
        double[] s = new double[6 * n + 3];
        NBodyEphemeris.shared().heliocentric(Astro.ttSeconds(simSec), s);
        double[] sun = NBodyEphemeris.sunBarycentric(s);   // from the barycentres, before re-centring
        System.arraycopy(sun, 0, s, 6 * n, 3);
        if (bary != null) System.arraycopy(s, 0, bary, 0, 6 * NBodyEphemeris.N_MASSIVE);
        for (int i = 0; i < NAMES.length; i++) toPlanetCentre(s, i, simSec);
        return s;
    }

    /** Heliocentric ecliptic-J2000 state (AU, AU/day) of planet {@code i}'s centre. */
    static double[] planetStateAU(int i, double simSec) {
        double[] s = new double[6 * NBodyEphemeris.N_BODIES];
        NBodyEphemeris.shared().heliocentric(Astro.ttSeconds(simSec), s);
        toPlanetCentre(s, i, simSec);
        return java.util.Arrays.copyOfRange(s, 6 * i, 6 * i + 6);
    }

    /**
     * Heliocentric ecliptic-J2000 position (AU) of planet {@code i}'s centre at elapsed (UTC) sim
     * time, as {x, y, z} with x toward the vernal equinox and z toward ecliptic north — the
     * frame JPL Horizons reports, so the accuracy tests compare it directly.
     */
    static double[] planetEclipticAU(int i, double simTimeSec) {
        double[] s = planetStateAU(i, simTimeSec);
        return new double[]{ s[0], s[1], s[2] };
    }

    /** Integrated heliocentric states at the current sim time (layout of {@link #ephemerisStates}). */
    private double[] ephem;

    /**
     * Light-time view: draw every body where it <em>appears</em> from Earth rather than where it
     * is. Light leaving Jupiter now reaches us ~35–52 minutes later, so what we see is Jupiter
     * (its moons, its rotation) as it was then. Off = true (geometric) positions.
     */
    boolean apparentPositions = false;
    /** One-way light-time (s) from each body to the Earth, refreshed every frame. */
    private final double[] lightTimeSec = new double[NAMES.length];
    /** True (geometric) world positions, kept so the apparent view can mark where bodies really are. */
    private final double[] trueX = new double[NAMES.length], trueY = new double[NAMES.length], trueZ = new double[NAMES.length];
    private static final double C_LIGHT = 299_792_458.0;

    /** The instant a body is seen at: now, or now minus its light-time in the apparent view. */
    private double bodyTime(int i) {
        return apparentPositions && i >= 0 && i < NAMES.length ? simTimeSec - lightTimeSec[i] : simTimeSec;
    }

    /**
     * Heliocentric position (AU) a body had {@code tau} days ago, from its state now: a
     * second-order Taylor step under the Sun's gravity. For light-times up to Pluto's ~5.5 h the
     * neglected jerk term is well under a kilometre.
     */
    private static double[] retarded(double[] s, int o, double tau) {
        double x = s[o], y = s[o + 1], z = s[o + 2];
        double r3 = Math.pow(x * x + y * y + z * z, 1.5);
        double k = 0.5 * tau * tau * NBodyEphemeris.GM_SUN / r3;
        return new double[]{x - s[o + 3] * tau - k * x, y - s[o + 4] * tau - k * y, z - s[o + 5] * tau - k * z};
    }

    /** Light-time (days) from a heliocentric point to the Earth's position now, iterated to convergence. */
    private static double lightDays(double[] s, int o, double ex, double ey, double ez) {
        double cAud = C_LIGHT * DAY / AU;
        double tau = 0;
        for (int it = 0; it < 3; it++) {
            double[] p = retarded(s, o, tau);
            tau = Math.sqrt((p[0] - ex) * (p[0] - ex) + (p[1] - ey) * (p[1] - ey) + (p[2] - ez) * (p[2] - ez)) / cAud;
        }
        return tau;
    }
    /** The Sun's offset from the Solar-System barycentre, world axes (m). */
    private double sunBaryWX, sunBaryWY;

    /**
     * Pull every body's state for the current sim time from the ephemerides: planet positions,
     * speeds and osculating elements, the minor bodies, and the Sun's barycentric offset.
     */
    void updateEphemeris() {
        double[] s = ephemerisStates(simTimeSec, ephemBary);
        ephem = s;
        double ex = s[12], ey = s[13], ez = s[14];
        for (int i = 0; i < NAMES.length; i++) {
            int o = 6 * i;
            double[] w = eclToWorld(s[o] * AU, s[o + 1] * AU, s[o + 2] * AU);
            trueX[i] = w[0]; trueY[i] = w[1]; trueZ[i] = w[2];
            double tau = i == EARTH_INDEX ? 0 : lightDays(s, o, ex, ey, ez);
            lightTimeSec[i] = tau * DAY;
            if (apparentPositions && tau > 0) {
                double[] r = retarded(s, o, tau);
                w = eclToWorld(r[0] * AU, r[1] * AU, r[2] * AU);
            }
            planetX[i] = w[0]; planetY[i] = w[1]; planetZ[i] = w[2];
            planetDistM[i] = Math.sqrt(s[o] * s[o] + s[o + 1] * s[o + 1] + s[o + 2] * s[o + 2]) * AU;
            double v = Math.sqrt(s[o + 3] * s[o + 3] + s[o + 4] * s[o + 4] + s[o + 5] * s[o + 5]);
            planetSpeedKmS[i] = v * AU / DAY / 1000.0;
            double[] el = jacobiElements(ephemBary, i);
            double mu = el[7];
            oscA[i] = el[0] * AU; oscE[i] = el[1]; oscI[i] = el[2]; oscNode[i] = el[3];
            oscVarpi[i] = el[4]; oscM[i] = el[5]; oscEanom[i] = el[6];
            oscPeriodY[i] = 2 * Math.PI * Math.sqrt(el[0] * el[0] * el[0] / mu) / 365.25;
            double[] k = keplerXYZ(oscA[i], oscE[i], oscEanom[i], oscI[i], oscNode[i], oscVarpi[i]);
            oscShift[3 * i] = trueX[i] - k[0]; oscShift[3 * i + 1] = trueY[i] - k[1]; oscShift[3 * i + 2] = trueZ[i] - k[2];
        }
        for (SmallBody sb : smallBodies) {
            sb.update(s);
            if (apparentPositions) {
                double[] r = retarded(s, 6 * sb.index, lightDays(s, 6 * sb.index, ex, ey, ez));
                double[] w = eclToWorld(r[0] * AU, r[1] * AU, r[2] * AU);
                sb.x = w[0]; sb.y = w[1]; sb.z = w[2];
            }
        }
        int n = NBodyEphemeris.N_BODIES;
        double[] sun = eclToWorld(s[6 * n] * AU, s[6 * n + 1] * AU, s[6 * n + 2] * AU);
        sunBaryWX = sun[0]; sunBaryWY = sun[1];
        computeBarycenter();
    }

    /** What {@link #updateEphemeris} depends on: the clock, the light-time view, the Sun's frame and the minor-body list. */
    private long ephemerisKey() {
        long h = Double.doubleToLongBits(simTimeSec);
        h = h * 31 + (apparentPositions ? 1 : 0);
        h = h * 31 + (barycentricFrame ? 1 : 0);
        h = h * 31 + System.identityHashCode(smallBodies) * 31L + smallBodies.size();
        return h;
    }
    private long lastEphemerisKey = Long.MIN_VALUE;

    /** Point at eccentric anomaly {@code E} on planet {@code i}'s current osculating orbit (world, m, heliocentric). */
    private double[] planetOrbitPoint(int i, double E) {
        double[] p = keplerXYZ(oscA[i], oscE[i], E, oscI[i], oscNode[i], oscVarpi[i]);
        p[0] += oscShift[3 * i]; p[1] += oscShift[3 * i + 1]; p[2] += oscShift[3 * i + 2];
        return p;
    }

    /**
     * Osculating elements of planet {@code i}'s system barycentre in Jacobi coordinates: relative
     * to the centre of mass of the Sun and every massive body inside its orbit, under their
     * combined GM plus its own. Elements of the planet's centre about the Sun wobble with its
     * moons (Earth's a by ±0.001 AU every month, Pluto's by ±0.5 AU every 6.4 days) and, past
     * Jupiter, with the Sun's own swing around Jupiter (Neptune's a by ±0.05 AU); these change
     * only as the planets really pull on each other. {a, e, i, Ω, ϖ, M, E, μ} in
     * {@link NBodyEphemeris#elements}' units.
     */
    private static double[] jacobiElements(double[] bary, int i) {
        double m0 = NBodyEphemeris.GM_SUN;
        double[] cm = new double[6];
        for (int j = 0; j < NAMES.length; j++)
            if (A_METERS[j] < A_METERS[i]) {
                for (int c = 0; c < 6; c++) cm[c] += NBodyEphemeris.GM[j] * bary[6 * j + c];
                m0 += NBodyEphemeris.GM[j];
            }
        double[] x = new double[6];
        for (int c = 0; c < 6; c++) x[c] = bary[6 * i + c] - cm[c] / m0;
        double mu = m0 + NBodyEphemeris.GM[i];
        double[] el = NBodyEphemeris.elements(mu, x[0], x[1], x[2], x[3], x[4], x[5]);
        return new double[]{ el[0], el[1], el[2], el[3], el[4], el[5], el[6], mu };
    }

    /** Newton solve of Kepler's equation M = E - e sinE for the eccentric anomaly E. */
    private static double solveEccentricAnomaly(double M, double e) {
        double E = M;
        for (int it = 0; it < 40; it++) {
            double f = E - e * Math.sin(E) - M;
            double fp = 1 - e * Math.cos(E);
            E -= f / fp;
            if (Math.abs(f) < 1e-12) break;
        }
        return E;
    }

    /**
     * Heliocentric position for a point on an inclined Keplerian ellipse, returned in the
     * sim's world convention {@code {wx, wy, wz}} where wx,wy lie in the ecliptic reference
     * plane and wz is height above it. The perifocal point is rotated by the argument of
     * perihelion, inclined by {@code incl} about the node line, and swung by the node
     * {@code Omega}, then mapped to world axes by {@link #eclToWorld}.
     */
    private static double[] keplerXYZ(double a, double e, double E, double incl, double Omega, double varpi) {
        double b = a * Math.sqrt(1 - e * e);
        double xr = a * (Math.cos(E) - e), yr = b * Math.sin(E);   // perifocal (z = 0)
        double omega = varpi - Omega;                              // argument of perihelion
        double cO = Math.cos(Omega), sO = Math.sin(Omega);
        double cw = Math.cos(omega), sw = Math.sin(omega);
        double ci = Math.cos(incl), si = Math.sin(incl);
        double xe = (cO * cw - sO * sw * ci) * xr + (-cO * sw - sO * cw * ci) * yr;
        double ye = (sO * cw + cO * sw * ci) * xr + (-sO * sw + cO * cw * ci) * yr;
        double ze = (sw * si) * xr + (cw * si) * yr;
        return eclToWorld(xe, ye, ze);
    }

    // ------- IAU rotation model: real prime-meridian orientation of a planet -------

    /** Prime-meridian angle W = W0 + Ẇ·d (deg, unwrapped) for planet i at elapsed sim time. */
    static double iauPrimeMeridianDeg(int i, double simTimeSec) {
        return IAU_W0[i] + IAU_WDOT[i] * (simTimeSec / DAY);
    }

    /**
     * The planet's north-pole unit vector at time {@code simTimeSec}, expressed in the
     * ecliptic-J2000 frame the sim's positions live in (x → vernal equinox, z → ecliptic
     * north). Built from the IAU pole (a0, d0) given in ICRF equatorial coords, then
     * rotated by the obliquity of the ecliptic into the ecliptic frame.
     */
    static double[] iauPoleEcliptic(int i, double simTimeSec) {
        double T = simTimeSec / (36525.0 * DAY);
        double a0 = Math.toRadians(IAU_RA0[i]  + IAU_RA0_T[i]  * T);
        double d0 = Math.toRadians(IAU_DEC0[i] + IAU_DEC0_T[i] * T);
        // Pole in equatorial J2000.
        double ex = Math.cos(d0) * Math.cos(a0);
        double ey = Math.cos(d0) * Math.sin(a0);
        double ez = Math.sin(d0);
        return equatorialToEcliptic(ex, ey, ez);
    }

    /** Rotate an equatorial-J2000 vector into the ecliptic-J2000 frame (−ε about x). */
    private static double[] equatorialToEcliptic(double x, double y, double z) {
        double e = Math.toRadians(ECLIPTIC_OBLIQUITY_DEG), c = Math.cos(e), s = Math.sin(e);
        return new double[]{ x, c * y + s * z, -s * y + c * z };
    }

    /** Rotate an ecliptic-J2000 vector into the equatorial-J2000 frame (+ε about x). */
    private static double[] eclipticToEquatorial(double x, double y, double z) {
        double e = Math.toRadians(ECLIPTIC_OBLIQUITY_DEG), c = Math.cos(e), s = Math.sin(e);
        return new double[]{ x, c * y - s * z, s * y + c * z };
    }

    /**
     * Real sub-solar planetographic <em>east</em> longitude (radians, prime meridian = 0)
     * for planet i at elapsed sim time — the geographic longitude the Sun stands directly
     * over. This is the physical datum the on-screen texture is anchored to, so the meridian
     * lit at local noon on the rendered globe is the one truly in noon at that instant.
     *
     * <p>Computed from the full IAU body-to-inertial rotation R = Rz(a0+90°)·Rx(90°−d0)·Rz(W):
     * the Sun direction is transformed into the body-fixed frame with Rᵀ and its longitude
     * read off. Frame- and camera-independent, and a pure function of {@code simTimeSec}, so
     * it holds at any time-warp speed.
     */
    static double iauSubSolarEastLon(int i, double simTimeSec) {
        // Planet → Sun direction in ecliptic J2000 (Sun at heliocentric origin).
        double[] p = planetEclipticAU(i, simTimeSec);
        double[] sEq = eclipticToEquatorial(-p[0], -p[1], -p[2]);
        double n = Math.sqrt(sEq[0]*sEq[0] + sEq[1]*sEq[1] + sEq[2]*sEq[2]);
        if (n < 1e-12) return 0;
        double sx = sEq[0]/n, sy = sEq[1]/n, sz = sEq[2]/n;

        double T = simTimeSec / (36525.0 * DAY);
        double a0 = Math.toRadians(IAU_RA0[i]  + IAU_RA0_T[i]  * T) + Math.PI / 2;   // node RA + 90°
        double d0 = Math.toRadians(IAU_DEC0[i] + IAU_DEC0_T[i] * T);
        double W  = Math.toRadians(iauPrimeMeridianDeg(i, simTimeSec));

        // Body-fixed Sun vector = Rᵀ·s = Rz(−W)·Rx(−(90°−d0))·Rz(−a0)·s.
        double[] v = rotZ(sx, sy, sz, -a0);
        v = rotX(v[0], v[1], v[2], -(Math.PI / 2 - d0));
        v = rotZ(v[0], v[1], v[2], -W);
        return Math.atan2(v[1], v[0]);   // east longitude from the prime meridian
    }

    private static double[] rotZ(double x, double y, double z, double a) {
        double c = Math.cos(a), s = Math.sin(a);
        return new double[]{ c * x - s * y, s * x + c * y, z };
    }
    private static double[] rotX(double x, double y, double z, double a) {
        double c = Math.cos(a), s = Math.sin(a);
        return new double[]{ x, c * y - s * z, s * y + c * z };
    }

    /** Which built-in catalog a minor body belongs to (drives the View toggles). */
    enum BodyClass { COMET, ASTEROID, DISTANT }

    /**
     * A real minor body — comet, asteroid, or distant object — integrated as a test particle
     * of the N-body system ({@link NBodyEphemeris}) from its JPL Horizons J2000 state, so it
     * feels Jupiter and the other planets. Comets are flagged so they get an anti-sunward tail.
     * Its osculating elements (refreshed every frame) give the orbit ring.
     */
    static final class SmallBody {
        final String name;
        final boolean comet;
        final BodyClass cls;
        final Color color;
        /** Index of this body in {@link NBodyEphemeris}. */
        final int index;
        double x, y, z;                  // current heliocentric position (world axes, m)
        // Current osculating heliocentric orbit (m, radians).
        double aM, ecc, inclRad, omegaRad, varpiRad, meanAnom, eccAnom;

        SmallBody(String name, BodyClass cls, Color color) {
            this.name = name;
            this.cls = cls;
            this.comet = (cls == BodyClass.COMET);
            this.color = color;
            this.index = NBodyEphemeris.indexOf(name);
            if (index < NBodyEphemeris.N_MASSIVE) throw new IllegalArgumentException("not an integrated minor body: " + name);
        }

        /** Take this body's state from a set of states laid out as {@link #ephemerisStates}. */
        void update(double[] s) {
            int o = 6 * index;
            double[] w = eclToWorld(s[o] * AU, s[o + 1] * AU, s[o + 2] * AU);
            x = w[0]; y = w[1]; z = w[2];
            double[] el = NBodyEphemeris.elements(NBodyEphemeris.GM_SUN, s[o], s[o + 1], s[o + 2], s[o + 3], s[o + 4], s[o + 5]);
            aM = el[0] * AU; ecc = el[1]; inclRad = el[2]; omegaRad = el[3]; varpiRad = el[4];
            meanAnom = el[5]; eccAnom = el[6];
        }

        /** Position (world, m) {@code days} from now along the current osculating orbit. */
        double[] positionAfter(double days) {
            double aAU = aM / AU;
            double n = Math.sqrt(NBodyEphemeris.GM_SUN / (aAU * aAU * aAU));   // rad/day
            double E = solveEccentricAnomaly(meanAnom + n * days, ecc);
            return keplerXYZ(aM, ecc, E, inclRad, omegaRad, varpiRad);
        }

        /** Heliocentric distance (m) — drives comet-tail length/brightness. */
        double sunDistM() { return Math.sqrt(x * x + y * y + z * z); }
    }

    private static final Color COMET_COLOR = new Color(180, 230, 255);
    private static final Color ASTEROID_COLOR = new Color(205, 200, 175);
    private static final Color DISTANT_COLOR = new Color(200, 190, 225);

    /**
     * The catalog of real Solar-System minor bodies. Their states come from the N-body
     * integration (JPL Horizons initial conditions, see {@link NBodyEphemeris#TEST}).
     */
    private static java.util.List<SmallBody> buildBodyCatalog() {
        java.util.List<SmallBody> c = new java.util.ArrayList<>();
        // ---- Comets (get tails near the Sun) ----
        for (String n : new String[]{"1P/Halley", "2P/Encke", "55P/Tempel-Tuttle", "109P/Swift-Tuttle", "C/1995 O1 Hale-Bopp"})
            c.add(new SmallBody(n, BodyClass.COMET, COMET_COLOR));
        // ---- Asteroids / near-Earth objects ----
        for (String n : new String[]{"4 Vesta", "2 Pallas", "3 Juno", "10 Hygiea", "433 Eros", "101955 Bennu"})
            c.add(new SmallBody(n, BodyClass.ASTEROID, ASTEROID_COLOR));
        // ---- Distant objects (centaurs / TNOs; off by default — very large orbits) ----
        for (String n : new String[]{"2060 Chiron", "50000 Quaoar", "90377 Sedna"})
            c.add(new SmallBody(n, BodyClass.DISTANT, DISTANT_COLOR));
        return c;
    }

    /** True when body {@code sb} should be shown/updated under the current category toggles. */
    private boolean bodyVisible(SmallBody sb) {
        if (lessonActive() && lessonOnlyBody != null) return sb.name.equals(lessonOnlyBody);
        return switch (sb.cls) {
            case COMET -> showComets;
            case ASTEROID -> showAsteroids;
            case DISTANT -> showDistantBodies;
        };
    }

    /** Draw the enabled real minor bodies: orbit ring, anti-sunward tail (comets), nucleus + label. */
    private void drawSmallBodies(Graphics2D g2) {
        double sunSX = projX(sunBarycenterX, sunBarycenterY, 0), sunSY = projY(sunBarycenterX, sunBarycenterY, 0);
        Object oldAA = g2.getRenderingHint(RenderingHints.KEY_ANTIALIASING);
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        Font oldFont = g2.getFont();
        for (SmallBody sb : smallBodies) {
            if (!bodyVisible(sb)) continue;

            // Orbit ring — skipped for very large orbits (a > 90 AU) whose ellipse would be absurd.
            if (showPlanetOrbits && sb.aM / AU <= 90.0) {
                Path2D.Double path = new Path2D.Double();
                int seg = orbitSegments(sb.aM);   // zoom-adaptive so the ring stays smooth up close
                boolean pen = false;
                for (int j = 0; j <= seg; j++) {
                    double E = 2 * Math.PI * j / seg;
                    double[] w = keplerXYZ(sb.aM, sb.ecc, E, sb.inclRad, sb.omegaRad, sb.varpiRad);
                    double wx = w[0] + sunBarycenterX, wy = w[1] + sunBarycenterY, wz = w[2];
                    if (!inFront(wx, wy, wz)) { pen = false; continue; }
                    double sx = projX(wx, wy, wz), sy = projY(wx, wy, wz);
                    if (!pen) { path.moveTo(sx, sy); pen = true; } else path.lineTo(sx, sy);
                }
                g2.setColor(new Color(sb.color.getRed(), sb.color.getGreen(), sb.color.getBlue(), 55));
                g2.setStroke(new BasicStroke(1f));
                g2.draw(path);
            }

            if (!inFront(sb.x + sunBarycenterX, sb.y + sunBarycenterY, sb.z)) continue;   // nucleus behind camera
            double px = projX(sb.x + sunBarycenterX, sb.y + sunBarycenterY, sb.z), py = projY(sb.x + sunBarycenterX, sb.y + sunBarycenterY, sb.z);

            if (sb.comet) drawCometTail(g2, sb, px, py, sunSX, sunSY);

            double r = sb.comet ? 2.6 : 2.4;
            g2.setColor(sb.color);
            g2.fill(new Ellipse2D.Double(px - r, py - r, 2 * r, 2 * r));
            if (showSmallBodyLabels) {
                // Lowest priority: minor-body labels yield to planets/moons and are dropped first.
                int pri = (sb.cls == BodyClass.DISTANT) ? 12 : 18;
                pendingLabels.add(new LabelReq(sb.name, px, py, r, new Color(225, 232, 245, 220),
                        10.5f, false, pri, viewDepth(sb.x + sunBarycenterX, sb.y + sunBarycenterY, sb.z)));
            }
        }
        g2.setFont(oldFont);
        if (oldAA != null) g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, oldAA);
    }

    /**
     * A physically-styled comet head + twin tails, built from many soft translucent
     * specks so it reads as a diffuse gas/dust stream rather than a solid shape:
     *   • a straight, narrow, bluish ION tail pointing almost exactly anti-sunward,
     *   • a broader, warm DUST tail that curves back toward the comet's orbital wake,
     *   • a fuzzy green-white COMA glow around the nucleus.
     * Length and density grow as the comet nears the Sun (sublimation).
     */
    private void drawCometTail(Graphics2D g2, SmallBody sb, double px, double py, double sunSX, double sunSY) {
        double dx = px - sunSX, dy = py - sunSY, dlen = Math.hypot(dx, dy);
        if (dlen < 1e-6) return;
        double ux = dx / dlen, uy = dy / dlen;                        // anti-sunward
        double rAU = sb.sunDistM() / AU;
        double activity = Math.max(0.0, Math.min(1.0, (3.5 - rAU) / 3.5));
        if (activity <= 0.02) return;
        // TRUE physical tail lengths (AU -> px at the current zoom), so the tail is drawn at
        // actual size and scales with everything else — no fixed on-screen enlargement.
        double pxPerAU = METERS_TO_PIXELS * currentZoom * AU;
        double ionLenPx  = 0.30 * activity * pxPerAU;   // ion tail up to ~0.30 AU near perihelion
        double dustLenPx = 0.16 * activity * pxPerAU;   // dust tail up to ~0.16 AU
        if (ionLenPx < 3 && dustLenPx < 3) return;      // too far away to be worth drawing
        double visLen = Math.max(ionLenPx, dustLenPx);
        double densf = Math.max(0.25, Math.min(1.0, visLen / 200.0));  // fewer specks when short

        // Comet's screen-space motion direction (dust lags toward the orbital wake).
        double dtv = 5.0 * 86400.0;
        double[] pFut = sb.positionAfter(dtv / DAY);
        double fx = projX(pFut[0] + sunBarycenterX, pFut[1] + sunBarycenterY, pFut[2]), fy = projY(pFut[0] + sunBarycenterX, pFut[1] + sunBarycenterY, pFut[2]);
        double mvx = fx - px, mvy = fy - py, mvl = Math.hypot(mvx, mvy);
        double trailx = mvl > 1e-6 ? -mvx / mvl : ux, traily = mvl > 1e-6 ? -mvy / mvl : uy;

        Graphics2D gg = (Graphics2D) g2.create();
        gg.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        // Stable per-comet speckle pattern so the tail flows smoothly instead of flickering.
        java.util.Random rnd = new java.util.Random(sb.name.hashCode() * 0x9E3779B97F4A7C15L + 17);

        // ---- Dust tail: curved fan of warm specks (widths are a fraction of its length) ----
        int nDust = (int) ((40 + 260 * activity) * densf);
        for (int i = 0; i < nDust; i++) {
            double s = Math.pow(rnd.nextDouble(), 1.8);               // dense near the head
            double curve = 0.60 * s;                                  // older dust curves toward the wake
            double dirx = ux * (1 - curve) + trailx * curve;
            double diry = uy * (1 - curve) + traily * curve;
            double dl = Math.hypot(dirx, diry); dirx /= dl; diry /= dl;
            double perpx = -diry, perpy = dirx;
            double spread = (0.02 + 0.12 * s) * dustLenPx;            // widens downstream, physical
            double j = gauss(rnd) * spread;
            double along = s * dustLenPx;
            double x = px + dirx * along + perpx * j;
            double y = py + diry * along + perpy * j;
            double fall = (1 - s) * (1 - s);
            int alpha = (int) (60 * fall * activity);
            if (alpha < 3) continue;
            double rad = 1.0 + 2.0 * fall;
            gg.setColor(new Color(255, 226, 168, Math.min(90, alpha)));
            gg.fill(new Ellipse2D.Double(x - rad, y - rad, 2 * rad, 2 * rad));
        }

        // ---- Ion tail: straight, narrow, bluish ----
        int nIon = (int) ((30 + 200 * activity) * densf);
        double perpIx = -uy, perpIy = ux;
        for (int i = 0; i < nIon; i++) {
            double s = Math.pow(rnd.nextDouble(), 1.3);
            double along = s * ionLenPx;
            double spread = (0.006 + 0.03 * s) * ionLenPx;           // stays close to the axis
            double j = gauss(rnd) * spread;
            double x = px + ux * along + perpIx * j;
            double y = py + uy * along + perpIy * j;
            double fall = (1 - s);
            int alpha = (int) (55 * fall * fall * activity);
            if (alpha < 3) continue;
            double rad = 0.8 + 1.3 * fall;
            gg.setColor(new Color(150, 195, 255, Math.min(85, alpha)));
            gg.fill(new Ellipse2D.Double(x - rad, y - rad, 2 * rad, 2 * rad));
        }

        // ---- Coma: soft radial glow around the head (greenish, like real comets) ----
        float comaR = (float) Math.max(2.5, Math.min(60.0, 0.006 * activity * pxPerAU));
        gg.setPaint(new RadialGradientPaint(new Point2D.Double(px, py), comaR,
                new float[]{0f, 0.45f, 1f},
                new Color[]{new Color(205, 255, 215, (int) (170 * activity)),
                            new Color(150, 235, 205, (int) (70 * activity)),
                            new Color(150, 235, 205, 0)}));
        gg.fill(new Ellipse2D.Double(px - comaR, py - comaR, 2 * comaR, 2 * comaR));
        gg.dispose();
    }

    /** Approximately-normal random in ~[-1,1] (sum of two uniforms), for tail speckle spread. */
    private static double gauss(java.util.Random r) {
        return (r.nextDouble() + r.nextDouble() - 1.0);
    }

    /* ---------- Real-date scrubbing + adding minor bodies (UI) ---------- */

    /** Parse "YYYY-MM-DD" or "YYYY-MM-DD HH:MM" (also accepting 'T') to a LocalDateTime, or null. */
    /**
     * Read "YYYY-MM-DD[ HH:MM]" optionally followed by a zone — "UTC"/"Z", an offset like
     * "+09:00" / "-5", a region like "Asia/Tokyo", or the zone abbreviation the dialog
     * prefills — interpreting a bare time in {@code defaultZone}. Returns the instant as a UTC
     * date-time (what {@link #goToDate} takes), or null if unreadable.
     */
    static java.time.LocalDateTime parseDateTimeInZone(String s, java.time.ZoneId defaultZone) {
        if (s == null) return null;
        // ISO "2026-10-03T00:01" → a space; only a T between digits, so "UTC" etc. survive.
        String[] parts = s.trim().replaceFirst("(\\d)T(\\d)", "$1 $2").split("\\s+");
        java.time.ZoneId zone = defaultZone;
        int n = parts.length;
        if (n >= 2) {
            java.time.ZoneId z = parseZone(parts[n - 1], defaultZone);
            if (z != null) { zone = z; n--; }
        }
        java.time.LocalDateTime local = parseDateTime(String.join(" ", java.util.Arrays.copyOf(parts, n)));
        if (local == null) return null;
        return local.atZone(zone).withZoneSameInstant(java.time.ZoneOffset.UTC).toLocalDateTime();
    }

    /** A zone token: UTC/GMT/Z, ±H[H][:MM], a region ID, or the default zone's own abbreviation; else null. */
    private static java.time.ZoneId parseZone(String t, java.time.ZoneId defaultZone) {
        String u = t.toUpperCase(java.util.Locale.ROOT);
        if (u.equals("UTC") || u.equals("GMT") || u.equals("Z") || u.equals("UT")) return java.time.ZoneOffset.UTC;
        try {
            if (u.matches("(UTC|GMT)?[+-]\\d{1,2}(:?\\d{2})?")) {
                String o = u.replaceFirst("^(UTC|GMT)", "");
                if (o.matches("[+-]\\d")) o = o.charAt(0) + "0" + o.charAt(1);
                return java.time.ZoneOffset.of(o);
            }
            if (t.contains("/")) return java.time.ZoneId.of(t);
        } catch (Exception ignored) { }
        for (java.time.format.TextStyle st : new java.time.format.TextStyle[]{java.time.format.TextStyle.SHORT, java.time.format.TextStyle.FULL})
            if (defaultZone.getDisplayName(st, java.util.Locale.getDefault()).equalsIgnoreCase(t)) return defaultZone;
        // Daylight-time abbreviations (e.g. "EDT") aren't the zone's generic name; accept any that
        // the default zone actually uses at some point in the year.
        java.time.format.DateTimeFormatter abbr = java.time.format.DateTimeFormatter.ofPattern("zzz");
        java.time.ZonedDateTime probe = java.time.ZonedDateTime.now(defaultZone);
        for (int m = 0; m < 12; m++)
            if (probe.plusMonths(m).format(abbr).equalsIgnoreCase(t)) return defaultZone;
        return null;
    }

    private static java.time.LocalDateTime parseDateTime(String s) {
        if (s == null) return null;
        // Collapse any run of whitespace to one space: the dialog prefills the date with the
        // double-spaced SIM_DATE_FMT, and the patterns below expect a single date/time separator.
        s = s.trim().replaceFirst("(\\d)T(\\d)", "$1 $2").replaceAll("\\s+", " ");
        String[] dt = {"yyyy-M-d H:m", "yyyy-M-d HH:mm", "yyyy-MM-dd HH:mm", "yyyy-MM-dd H:m"};
        for (String p : dt) {
            try { return java.time.LocalDateTime.parse(s, java.time.format.DateTimeFormatter.ofPattern(p)); }
            catch (Exception ignored) { }
        }
        try { return java.time.LocalDate.parse(s.split("\\s+")[0]).atStartOfDay(); }
        catch (Exception ignored) { }
        return null;
    }

    /** Ask for a real date and scrub the whole system to it (pauses so it holds on that date). */
    void promptGoToDate(Window owner) {
        String zoneName = displayZone.getDisplayName(java.time.format.TextStyle.FULL, java.util.Locale.getDefault());
        String prefill = simLocalDateString();
        String input = (String) JOptionPane.showInputDialog(owner,
                "Jump to a real date — the whole system moves to its configuration then.\n"
                + "Format:  YYYY-MM-DD   or   YYYY-MM-DD HH:MM\n"
                + "Times are in your time zone (" + zoneName + ", " + displayZone + ").\n"
                + "Add UTC, an offset (+09:00) or a zone (Asia/Tokyo) to use another.",
                "Go to Date", JOptionPane.QUESTION_MESSAGE, null, null,
                (prefill != null ? prefill : simDateString()).trim().replaceAll("\\s+", " "));
        if (input == null || input.isBlank()) return;
        java.time.LocalDateTime dt = parseDateTimeInZone(input, displayZone);
        if (dt == null) {
            JOptionPane.showMessageDialog(owner,
                    "Couldn't read \"" + input + "\".\nUse YYYY-MM-DD or YYYY-MM-DD HH:MM, optionally followed by a zone.",
                    "Invalid date", JOptionPane.WARNING_MESSAGE);
            return;
        }
        simulationPaused = true;
        goToDate(dt);
    }

    // ------- View projection (world -> screen), pitch-aware -------

    /** Set the view pitch (radians, clamped) and refresh cached cos/sin + the sphere-frame cache. */
    private void setViewPitch(double rad) {
        double p = Math.max(0.0, Math.min(MAX_PITCH_RAD, rad));
        if (p == viewPitchRad) return;
        viewPitchRad = p;
        viewCosP = Math.cos(p);
        viewSinP = Math.sin(p);
    }

    /** Set the view yaw/azimuth (radians, wrapped) and refresh cached cos/sin. */
    void setViewRoll(double rad) {
        if (rad == viewRollRad) return;
        viewRollRad = rad;
        viewCosR = Math.cos(rad);
        viewSinR = rad == 0 ? 0 : Math.sin(rad);
    }

    private void setViewYaw(double rad) {
        double y = rad % (2 * Math.PI);
        if (y == viewYawRad) return;
        viewYawRad = y;
        viewCosY = Math.cos(y);
        viewSinY = Math.sin(y);
    }

    /** Rows {@code [y0, y1)} of a raster job, run in parallel bands when the raster is big enough to be worth it. */
    interface RowJob { void rows(int y0, int y1); }

    static void parallelRows(int y0, int y1, int pixelsPerRow, RowJob job) {
        int rows = y1 - y0;
        long work = (long) rows * Math.max(1, pixelsPerRow);
        int threads = Math.min(Runtime.getRuntime().availableProcessors(), rows / 8);
        if (work < 40_000 || threads < 2) { job.rows(y0, y1); return; }
        int bands = threads * 3;                     // a few bands per core balances uneven rows (disc edges)
        java.util.stream.IntStream.range(0, bands).parallel().forEach(b -> {
            int a = y0 + (int) ((long) rows * b / bands), z = y0 + (int) ((long) rows * (b + 1) / bands);
            if (z > a) job.rows(a, z);
        });
    }

    // ===================== Earth Explorer ("Google Earth" mode) =====================
    // A self-contained surface explorer: when you zoom into Earth we ray-cast the
    // full-resolution equirectangular map as an orthographic globe centred on a
    // geographic point (geLat/geLon) at an arbitrary zoom (geZoom). Zoomed out it is
    // a globe hanging in the solar system; as geZoom climbs the visible cap flattens
    // into a smooth, keep-zooming ground view. Pan by dragging, zoom with the wheel,
    // Esc to pop back to the solar-system view. No network — detail is bounded only by
    // the texture you drop in (a higher-res earth_diffuse.jpg is used at full size).

    private static double wrapLonDeg(double lon) {
        return ((lon + 180) % 360 + 360) % 360 - 180;
    }

    /** On-screen radius (px) of Earth right now under the current follow/zoom. */
    private double earthScreenRadiusPx() {
        double wx = planetX[EARTH_INDEX] + sunBarycenterX;
        double wy = planetY[EARTH_INDEX] + sunBarycenterY;
        double wz = planetZ[EARTH_INDEX];
        return discRadiusPx(RADIUS_M[EARTH_INDEX], wx, wy, wz);
    }

    /**
     * Geographic (lat, lon) in degrees of the point on Earth currently facing the camera,
     * derived with exactly the sphere renderer's orientation math so the hand-off into the
     * explorer lands on the same face the user was looking at.
     */
    private double[] earthSubViewerLatLon() {
        double[] fr = bodyFrame(planetPole(EARTH_INDEX));   // pole,a,b in view space
        double lat = Math.asin(Math.max(-1, Math.min(1, fr[2])));           // N·pole with N=(0,0,1)
        double lon0 = Math.atan2(fr[8], fr[5]);                             // atan2(N·b, N·a)
        double lonGeo = renderedEastLon(lon0, planetSpin(EARTH_INDEX));
        return new double[]{ Math.toDegrees(lat), Math.toDegrees(lonGeo) };
    }

    /**
     * Sub-solar direction in the Earth-fixed frame (Z=north), for a date-accurate terminator:
     * the apparent Sun from the ephemeris, through precession, nutation and sidereal time (so
     * the equation of time and the true declination are in it).
     */
    private double[] earthSunDirGeo() {
        return SolarEclipse.sunDirEarthFixed(simTimeSec);
    }

    /**
     * The solar eclipse whose penumbra is on the Earth within an hour of now, or null. Finding
     * the next eclipse is cached until the clock passes it; its path is computed once, in the
     * background (about 0.2 s), and the explorer starts drawing it when it arrives.
     */
    private SolarEclipse.Path eclipseNow() {
        double t = simTimeSec;
        if (Double.isNaN(eclCheckedFrom) || t < eclCheckedFrom || t > eclNextAt + DAY) {
            eclCheckedFrom = t;
            double n = nextEarthEclipse(true, t - DAY, +1);
            eclNextAt = Double.isNaN(n) ? t + 5 * 365.25 * DAY : n;
        }
        SolarEclipse.Path have = eclPath;
        boolean haveIt = have != null && Math.abs(have.tGreatest() - eclNextAt) < 0.5 * DAY;
        if (Math.abs(eclNextAt - t) < 0.5 * DAY && eclNextAt != eclPathFor && !haveIt && !eclComputing) {
            eclPathFor = eclNextAt;
            eclComputing = true;
            final double tn = eclNextAt;
            Thread th = new Thread(() -> {
                try { eclPath = SolarEclipse.compute(tn); }
                finally { eclComputing = false; repaint(); }
            }, "eclipse-path");
            th.setDaemon(true);
            th.start();
        }
        SolarEclipse.Path p = eclPath;
        return p != null && t > p.start() - 3600 && t < p.end() + 3600 ? p : null;
    }

    /**
     * Jump to a solar eclipse and show it on the explorer globe, centred on the point of
     * greatest eclipse at that instant, with its path, limits and the shadow.
     */
    void showSolarEclipseOnGlobe(double tNear) {
        SolarEclipse.Path p = SolarEclipse.compute(tNear);
        if (p == null || !ensureEarthExplorerTextures()) return;
        eclPath = p; eclPathFor = tNear;
        if (skyViewActive) exitSkyView();
        simulationPaused = true;
        goToSimTime(p.tGreatest());
        followingPlanet = true; followingMoon = false;
        cameraFocusIndex = EARTH_INDEX; cameraFocusMoon = -1;
        selectedPlanet = EARTH_INDEX; selectedMoon = -1;
        geLat = p.greatest()[0];
        geLon = p.greatest()[1];
        if (!earthExplorerActive) {
            geRoll0 = 0;
            geZoom = 1.0;
            geTransition = 0.0;
            earthExplorerActive = true;
            draggingView = false;
        }
        geTargetZoom = 1.4;
        geBufValid = false;
        requestFocusInWindow();
        repaint();
    }

    private void enterEarthExplorer() {
        if (!ensureEarthExplorerTextures()) return;   // no Earth map on disk: stay in the solar view
        double[] c = earthSubViewerLatLon();
        geLat = c[0];
        geLon = c[1];
        // Freeze the solar view's on-screen tilt (roll of local north at the sub-viewer point) so
        // the globe starts leaning exactly like it did in the solar view, then straightens on descent.
        double[] fr = bodyFrame(planetPole(EARTH_INDEX));   // pole in view space (x right, y up)
        geRoll0 = Math.atan2(fr[0], fr[1]);
        // Seed the explorer's camera at exactly the solar view's distance from Earth, so the globe
        // keeps its size and perspective through the hand-off, then glide in while the UI fades up.
        double minHalf = Math.min(getWidth(), getHeight()) * 0.5;
        double pr = earthScreenRadiusPx(), f = skyFocalPx();
        double k = pr > 0 ? Math.sqrt(1 + (f / pr) * (f / pr)) : 0;
        double entryZoom = minHalf > 0 && k > 1 ? geZoomForEye(k) : 1.0;
        geZoom = Math.max(GE_MIN_ZOOM, Math.min(entryZoom, 1.6));
        geTargetZoom = 1.15;
        geTransition = 0.0;
        earthExplorerActive = true;
        draggingView = false;
        repaint();
    }

    void exitEarthExplorer() {
        if (!earthExplorerActive) return;
        earthExplorerActive = false;
        // Match Earth's solar-view size to the globe we were showing, then let auto-zoom glide it
        // back to the normal framing — a smooth zoom-out rather than a jump.
        double matched = zoomForEyeDistance(RADIUS_M[EARTH_INDEX] * geEyeK());   // the same eye, in the solar view
        currentZoom = Math.max(0.02, Math.min(matched, maxManualZoom()));
        autoZoomEnabled = true;         // resume the ordinary followed-Earth framing
        if (cameraFocusIndex == EARTH_INDEX) updateAutoZoomTarget();
        repaint();
    }

    /** Zoom limit of the free solar view (nothing followed). */
    static final double FREE_MAX_ZOOM = 50000;
    /**
     * Highest zoom the wheel may reach: a followed body until the eye is
     * {@link #MIN_ALT_RADII} of its radius above the surface; otherwise the free view's limit.
     * Earth's wheel zoom hands over to the Earth explorer long before this (at a radius of 0.26
     * window sides), so the explorer's own zoom is unaffected.
     */
    double maxManualZoom() {
        double r = followedRadiusMeters();
        if (r <= 0) return FREE_MAX_ZOOM;
        return zoomForEyeDistance(r * (1 + MIN_ALT_RADII));
    }

    /** The zoom that puts the eye {@code d} metres from the target. */
    double zoomForEyeDistance(double d) { return focalPx() / (METERS_TO_PIXELS * d); }

    /**
     * The zoom at which a sphere of radius {@code r} centred on the target shows a disc of
     * {@code pr} pixels: the eye at {@code r·√(1 + (f/pr)²)} (from {@code pr = f·tan α},
     * {@code sin α = r/d}).
     */
    double zoomForDisc(double r, double pr) {
        double f = focalPx();
        return zoomForEyeDistance(r * Math.sqrt(1 + (f / pr) * (f / pr)));
    }

    /** Load the full-resolution Earth maps once (uncapped, so higher-res drop-ins add detail). */
    private boolean ensureEarthExplorerTextures() {
        if (geDiffuse != null) return true;
        if (geTexTried) return false;
        geTexTried = true;
        final int MAX_W = 8192;
        int[][] px = new int[1][]; int[] wh = new int[2];
        if (loadRawTexture("earth_diffuse.jpg", MAX_W, px, wh)) {
            geDiffuse = px[0]; geDiffW = wh[0]; geDiffH = wh[1];
        } else if (loadTexture("earth")) {                       // fall back to the sim's 2K copy
            geDiffuse = texPixels.get("earth");
            geDiffW = texSize.get("earth")[0]; geDiffH = texSize.get("earth")[1];
        }
        if (geDiffuse == null) return false;
        int[][] n = new int[1][]; int[] nwh = new int[2];
        if (loadRawTexture("earth_night.jpg", MAX_W, n, nwh)) { geNight = n[0]; geNightW = nwh[0]; geNightH = nwh[1]; }
        int[][] cl = new int[1][]; int[] cwh = new int[2];
        if (loadRawTexture("earth_clouds.jpg", MAX_W, cl, cwh)) { geClouds = cl[0]; geCloudW = cwh[0]; geCloudH = cwh[1]; }
        return true;
    }

    /** Read an equirectangular map at up to {@code maxW} wide into {@code outPix}/{@code outWH}. */
    private boolean loadRawTexture(String fileName, int maxW, int[][] outPix, int[] outWH) {
        File f = Assets.file("textures/" + fileName);
        if (!f.isFile()) return false;
        try {
            BufferedImage img = ImageIO.read(f);
            if (img == null) return false;
            if (img.getWidth() > maxW) {
                int nw = maxW, nh = Math.max(1, img.getHeight() * maxW / img.getWidth());
                BufferedImage small = new BufferedImage(nw, nh, BufferedImage.TYPE_INT_RGB);
                Graphics2D sg = small.createGraphics();
                sg.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                sg.drawImage(img, 0, 0, nw, nh, null);
                sg.dispose();
                img = small;
            }
            int w = img.getWidth(), h = img.getHeight();
            outPix[0] = Pixels.argb(img);
            outWH[0] = w; outWH[1] = h;
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** Bilinear equirectangular sample (u wraps, v clamps); returns packed RGB. */
    private static int sampleBilin(int[] tex, int tw, int th, double u, double v) {
        u -= Math.floor(u);
        if (v < 0) v = 0; else if (v > 1) v = 1;
        double fx = u * tw - 0.5, fy = v * (th - 1);
        int x0 = (int) Math.floor(fx), y0 = (int) Math.floor(fy);
        double tx = fx - x0, ty = fy - y0;
        int x1 = x0 + 1;
        x0 = ((x0 % tw) + tw) % tw; x1 = ((x1 % tw) + tw) % tw;
        int y1 = Math.min(th - 1, Math.max(0, y0 + 1));
        y0 = Math.min(th - 1, Math.max(0, y0));
        int c00 = tex[y0 * tw + x0], c10 = tex[y0 * tw + x1];
        int c01 = tex[y1 * tw + x0], c11 = tex[y1 * tw + x1];
        double r = (((c00 >> 16) & 0xFF) * (1 - tx) + ((c10 >> 16) & 0xFF) * tx) * (1 - ty)
                 + (((c01 >> 16) & 0xFF) * (1 - tx) + ((c11 >> 16) & 0xFF) * tx) * ty;
        double g = (((c00 >> 8) & 0xFF) * (1 - tx) + ((c10 >> 8) & 0xFF) * tx) * (1 - ty)
                 + (((c01 >> 8) & 0xFF) * (1 - tx) + ((c11 >> 8) & 0xFF) * tx) * ty;
        double b = (((c00) & 0xFF) * (1 - tx) + ((c10) & 0xFF) * tx) * (1 - ty)
                 + (((c01) & 0xFF) * (1 - tx) + ((c11) & 0xFF) * tx) * ty;
        return ((int) r << 16) | ((int) g << 8) | (int) b;
    }

    /** Nearest equirectangular sample (cheap; used for low-frequency night/cloud layers). */
    private static int sampleNearest(int[] tex, int tw, int th, double u, double v) {
        u -= Math.floor(u);
        if (v < 0) v = 0; else if (v > 1) v = 1;
        int x = (int) (u * tw); if (x >= tw) x = tw - 1;
        int y = (int) (v * (th - 1));
        return tex[y * tw + x];
    }

    /**
     * The explorer's camera: its eye {@code k} Earth radii from the centre, seen through the same
     * lens as the solar view. {@code geZoom} sets the ground scale straight below the eye —
     * {@code geZoom · min(W,H)/2} pixels per radian of arc, as the orthographic globe it once was
     * had at its centre — so the satellite tiles, which take over at that scale, line up. A
     * pinhole {@code f} pixels deep sees the ground below at {@code f/(k − 1)} pixels per
     * radian, hence {@code k = 1 + f / (geZoom · min(W,H)/2)}: zooming in brings the eye down
     * toward the surface, the horizon closing in around the view, until the flat map takes over.
     */
    private double geEyeK() { return geEyeK(geZoom); }
    private double geEyeK(double zoom) {
        double minHalf = Math.max(1, Math.min(getWidth(), getHeight()) * 0.5);
        return 1 + focalPx() / (minHalf * zoom);
    }
    /** The explorer zoom that puts its eye {@code k} Earth radii from the centre. */
    private double geZoomForEye(double k) {
        double minHalf = Math.max(1, Math.min(getWidth(), getHeight()) * 0.5);
        return focalPx() / ((k - 1) * minHalf);
    }

    /** Render the whole canvas as the Earth explorer globe. */
    private void drawEarthExplorer(Graphics2D g2) {
        int W = getWidth(), H = getHeight();
        if (W <= 0 || H <= 0) return;
        if (geDiffuse == null && !ensureEarthExplorerTextures()) { exitEarthExplorer(); return; }

        if (geZoom < GE_TILE_MIN) drawStarfield(g2, W, H);   // space behind the globe (hidden once tiles fill)

        // Internal raster: cap the long side so the per-pixel ray-cast stays real-time,
        // then bilinear-upscale to the panel.
        final int CAP = 820;
        int bw, bh;
        if (W >= H) { bw = Math.min(W, CAP); bh = Math.max(1, (int) Math.round(bw * (double) H / W)); }
        else        { bh = Math.min(H, CAP); bw = Math.max(1, (int) Math.round(bh * (double) W / H)); }
        if (geBuf == null || geBufW != bw || geBufH != bh) {
            geBuf = new BufferedImage(bw, bh, BufferedImage.TYPE_INT_ARGB);
            geBufW = bw; geBufH = bh; geBufValid = false;
        }
        int[] out = ((DataBufferInt) geBuf.getRaster().getDataBuffer()).getData();

        double half = Math.min(bw, bh) * 0.5;
        double Rpx = half * geZoom;                 // ground scale below the eye, internal-buffer px per radian
        geLastRadiusPx = Rpx;
        // Perspective (see geEyeK and Lens): the globe's outline, and the lens that maps each
        // pixel inside it to the point of the ground its ray meets.
        final Lens geLens = new Lens();
        geLens.k = geEyeK();
        geLens.tanA = 1 / Math.sqrt(geLens.k * geLens.k - 1);
        double discPx = FOCAL_K * bh * geLens.tanA;  // the outline's radius, internal-buffer px
        double bcx = bw * 0.5, bcy = bh * 0.5, invR = 1.0 / discPx;

        double[] sun = earthSunDirGeo();
        double sunX = sun[0], sunY = sun[1], sunZ = sun[2];
        boolean lit = shadingEnabled;
        // A solar eclipse in progress: sunlight on each pixel is cut to the fraction of the
        // (limb-darkened) Sun the Moon leaves uncovered there, penumbra and umbra alike.
        SolarEclipse.Path ecl = eclipseNow();
        SolarEclipse.Geometry eg = ecl != null && simTimeSec > ecl.start() && simTimeSec < ecl.end()
                ? SolarEclipse.at(simTimeSec) : null;
        double[] eAxis = eg != null ? eg.axis() : null;
        double eSM = eg != null ? SolarEclipse.norm(SolarEclipse.sub(eg.moon(), eg.sun())) : 0;

        boolean drawGlobe = geZoom < GE_TILE_MIN;                        // above the band: pure tiles
        double tileAlpha = smoothstep(GE_GLOBE_MAX, GE_TILE_MIN, geZoom); // globe → satellite cross-fade

        if (drawGlobe) {
        // Reuse the last raster on idle frames (view + lighting unchanged) — the timer
        // repaints at 60 FPS, but a static globe need not be ray-cast every time.
        boolean reuse = geBufValid
                && geRLat == geLat && geRLon == geLon && geRZoom == geZoom
                && geRShade == lit && geRNight == showNightLights && geRClouds == showClouds
                && Math.abs(geRSunX - sunX) + Math.abs(geRSunY - sunY) + Math.abs(geRSunZ - sunZ) < 3e-3
                && (eg == null ? Double.isNaN(geREclT) : geREclT == simTimeSec);
        if (!reuse) {
        // Orthonormal view basis in the Earth-fixed frame (Z=north pole, X=Greenwich equator).
        double phi0 = Math.toRadians(geLat), lam0 = Math.toRadians(geLon);
        double cP = Math.cos(phi0), sP = Math.sin(phi0), cL = Math.cos(lam0), sL = Math.sin(lam0);
        double ctrX = cP * cL, ctrY = cP * sL, ctrZ = sP;         // toward camera
        double norX = -sP * cL, norY = -sP * sL, norZ = cP;       // screen up (north)
        double easX = -sL, easY = cL, easZ = 0;                   // screen right (east)

        // Roll the globe to the frozen axial tilt near entry, straightening to north-up by the
        // time the flat tile map takes over — so both hand-offs (solar↔globe, globe↔tiles) line up.
        double roll = geRoll0 * (1.0 - smoothstep(1.0, GE_GLOBE_MAX, geZoom));
        double cR = Math.cos(roll), sR = Math.sin(roll);

        final double AMB = 0.13;

        int[] dif = geDiffuse; int dW = geDiffW, dH = geDiffH;
        int[] night = showNightLights ? geNight : null; int nW = geNightW, nH = geNightH;
        int[] cloud = showClouds ? geClouds : null; int cW = geCloudW, cH = geCloudH;
        final double TWO_PI = 2 * Math.PI;
        final double[] ray = new double[6];

        for (int py = 0; py < bh; py++) {
            double y0 = -(py - bcy) * invR;          // north-up (pre-roll)
            int rowoff = py * bw;
            for (int px = 0; px < bw; px++) {
                double x0 = (px - bcx) * invR;        // east (pre-roll)
                double x = x0 * cR - y0 * sR;         // apply screen roll
                double y = x0 * sR + y0 * cR;
                double rr = x * x + y * y;
                if (rr > 1.0) { out[rowoff + px] = 0x00000000; continue; }
                geLens.ray(x, y, ray);                // where this pixel's ray meets the ground
                x = ray[0]; y = ray[1];
                double nz = ray[2];
                // Earth-fixed unit surface point.
                double Px = x * easX + y * norX + nz * ctrX;
                double Py = x * easY + y * norY + nz * ctrY;
                double Pz = x * easZ + y * norZ + nz * ctrZ;
                double lat = Math.asin(Pz > 1 ? 1 : (Pz < -1 ? -1 : Pz));
                double lon = Math.atan2(Py, Px);
                double u = lon / TWO_PI + 0.5;
                double v = 0.5 - lat / Math.PI;

                int base = sampleBilin(dif, dW, dH, u, v);
                double cr = (base >> 16) & 0xFF, cg = (base >> 8) & 0xFF, cb = base & 0xFF;

                // Clouds over the surface.
                if (cloud != null) {
                    int cp = sampleNearest(cloud, cW, cH, u, v);
                    double ca = (((cp >> 16) & 0xFF) + ((cp >> 8) & 0xFF) + (cp & 0xFF)) / 765.0;
                    ca = Math.max(0.0, (ca - 0.12) / 0.88);
                    cr += (255 - cr) * ca; cg += (255 - cg) * ca; cb += (255 - cb) * ca;
                }

                double dot = lit ? (Px * sunX + Py * sunY + Pz * sunZ) : 1.0;
                double sunlit = lit ? Math.max(0.0, dot) : 1.0;
                if (eg != null && lit && dot > 0) sunlit *= SolarEclipse.sunlightAt(eg, eAxis, eSM, lat, lon);
                double shade = lit ? (AMB + (1 - AMB) * sunlit) : 1.0;
                cr *= shade; cg *= shade; cb *= shade;

                // City lights on the night side.
                if (night != null && lit && dot < 0.18) {
                    double nw = Math.min(1.0, (0.18 - dot) / 0.30);
                    int np = sampleNearest(night, nW, nH, u, v);
                    cr += ((np >> 16) & 0xFF) * 1.6 * nw;
                    cg += ((np >> 8) & 0xFF) * 1.6 * nw;
                    cb += (np & 0xFF) * 1.6 * nw;
                }

                int r = cr > 255 ? 255 : (int) cr;
                int g = cg > 255 ? 255 : (int) cg;
                int b = cb > 255 ? 255 : (int) cb;
                out[rowoff + px] = 0xFF000000 | (r << 16) | (g << 8) | b;
            }
        }
        geBufValid = true;
        geRLat = geLat; geRLon = geLon; geRZoom = geZoom;
        geRShade = lit; geRNight = showNightLights; geRClouds = showClouds;
        geRSunX = sunX; geRSunY = sunY; geRSunZ = sunZ;
        geREclT = eg != null ? simTimeSec : Double.NaN;
        }  // end if (!reuse)

        // Soft atmosphere rim while the globe is small enough to see space around it
        // (faded out as the satellite tiles take over, and up during the fly-in).
        double panelR = discPx * (double) W / bw;
        double pcx = W * 0.5, pcy = H * 0.5;
        int atmA = (int) Math.round(90 * (1 - tileAlpha) * Math.min(1.0, geTransition));
        if (panelR < Math.hypot(W, H) && atmA > 1) {
            Paint old = g2.getPaint();
            float inner = (float) Math.max(0.0, (panelR - 2) / (panelR * 1.09));
            g2.setPaint(new RadialGradientPaint(
                    new Point2D.Double(pcx, pcy), (float) (panelR * 1.09),
                    new float[]{ Math.min(0.999f, inner), 0.955f, 1f },
                    new Color[]{ new Color(120, 170, 255, 0),
                                 new Color(120, 170, 255, atmA),
                                 new Color(120, 170, 255, 0) }));
            g2.fill(new Ellipse2D.Double(pcx - panelR * 1.09, pcy - panelR * 1.09,
                    panelR * 2.18, panelR * 2.18));
            g2.setPaint(old);
        }

        // Blit the globe over space + atmosphere.
        Object oldInterp = g2.getRenderingHint(RenderingHints.KEY_INTERPOLATION);
        g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g2.drawImage(geBuf, 0, 0, W, H, null);
        if (oldInterp != null) g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, oldInterp);
        }  // end if (drawGlobe)

        // Streamed satellite tiles take over for street-level detail (drawn over the globe,
        // cross-fading in through the band and fully opaque once we're close to the ground).
        if (tileAlpha > 0.004) {
            double zf = mercatorZoomFor(geZoom, geLat, Math.min(W, H) * 0.5);
            drawTileMap(g2, W, H, zf, (float) tileAlpha);
        }

        if (ecl != null) drawEclipseOverlay(g2, W, H, ecl, eg, tileAlpha);
        drawDynamicScale(g2, H);              // surface scale + coordinates on the existing ruler
        drawEarthExplorerHud(g2, W, H, tileAlpha);
    }

    /** Fractional Web-Mercator zoom that matches the globe's on-screen ground scale (see notes). */
    private double mercatorZoomFor(double gZoom, double lat, double minHalfPx) {
        double cosLat = Math.max(0.02, Math.cos(Math.toRadians(lat)));
        double val = gZoom * minHalfPx * cosLat * 2 * Math.PI / GE_TILE_PX;
        return Math.max(0.0, Math.log(val) / Math.log(2));
    }

    // ---- Web-Mercator slippy-map of streamed satellite tiles ----

    private static long tileKey(int layer, int z, int x, int y) {
        return ((long) layer << 47) | ((long) z << 42) | ((long) x << 21) | y;
    }

    /** Draw the satellite map centred on geLat/geLon at fractional zoom {@code zf}: imagery,
     *  then the day/night terminator, then the place + road label overlays. */
    private void drawTileMap(Graphics2D g2, int W, int H, double zf, float alpha) {
        // Imagery at the matched zoom level.
        int z = Math.max(0, Math.min(GE_MAX_TILE_Z, (int) Math.floor(zf)));
        double s = Math.pow(2, zf - z);                 // fractional over-zoom (>=1)
        int n = 1 << z;
        double mercY = mercatorY(geLat);
        double cxw = (geLon + 180.0) / 360.0 * n * GE_TILE_PX;
        double cyw = mercY * n * GE_TILE_PX;

        drawTileLayer(g2, W, H, z, s, cxw, cyw, n, LYR_IMAGERY, alpha, true);
        if (shadingEnabled) drawTileDayNight(g2, W, H, z, s, cxw, cyw, n, alpha);

        if (geLabels) {
            // Labels one level finer (drawn at half size) so place/road text stays map-sized
            // rather than doubling with the imagery's over-zoom.
            int lz = Math.max(0, Math.min(GE_MAX_TILE_Z, (int) Math.floor(zf) + 1));
            double ls = Math.pow(2, zf - lz);
            int ln = 1 << lz;
            double lcxw = (geLon + 180.0) / 360.0 * ln * GE_TILE_PX;
            double lcyw = mercY * ln * GE_TILE_PX;
            // Roads (lines + street names) UNDER place/boundary labels, so area names — cities,
            // airports, parks — sit on top of every road line and road label, never buried by them.
            drawTileLayer(g2, W, H, lz, ls, lcxw, lcyw, ln, LYR_ROADS, alpha, false);
            drawTileLayer(g2, W, H, lz, ls, lcxw, lcyw, ln, LYR_PLACES, alpha, false);
        }
    }

    /** Normalised Web-Mercator Y (0 at +85°, 1 at −85°) for a latitude in degrees. */
    private static double mercatorY(double latDeg) {
        double latR = Math.toRadians(Math.max(-85.05, Math.min(85.05, latDeg)));
        return (1 - Math.log(Math.tan(latR) + 1.0 / Math.cos(latR)) / Math.PI) / 2.0;
    }

    /** Blit one tile layer across the viewport. {@code base} enables the ancestor/neutral fallback
     *  (imagery); overlay label layers just skip a tile that has not arrived. */
    private void drawTileLayer(Graphics2D g2, int W, int H, int z, double s,
                               double cxw, double cyw, int n, int layer, float alpha, boolean base) {
        double scx = W / 2.0, scy = H / 2.0;
        int minTx = (int) Math.floor((cxw - scx / s) / GE_TILE_PX), maxTx = (int) Math.floor((cxw + (W - scx) / s) / GE_TILE_PX);
        int minTy = (int) Math.floor((cyw - scy / s) / GE_TILE_PX), maxTy = (int) Math.floor((cyw + (H - scy) / s) / GE_TILE_PX);
        int dw = (int) Math.ceil(GE_TILE_PX * s) + 1;

        Composite oldC = g2.getComposite();
        if (alpha < 0.999f) g2.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER, alpha));
        Object oldI = g2.getRenderingHint(RenderingHints.KEY_INTERPOLATION);
        g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        for (int ty = minTy; ty <= maxTy; ty++) {
            if (ty < 0 || ty >= n) continue;                 // no vertical wrap (poles)
            int dsty = (int) Math.floor((ty * GE_TILE_PX - cyw) * s + scy);
            for (int tx = minTx; tx <= maxTx; tx++) {
                int wx = ((tx % n) + n) % n;                 // longitude wraps
                int dstx = (int) Math.floor((tx * GE_TILE_PX - cxw) * s + scx);
                BufferedImage img = getTile(layer, z, wx, ty);
                if (img != null) {
                    g2.drawImage(img, dstx, dsty, dw, dw, null);
                } else if (base) {
                    drawTileFallback(g2, z, wx, ty, dstx, dsty, dw);
                }
            }
        }
        g2.setComposite(oldC);
        if (oldI != null) g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, oldI);
    }

    /**
     * Day/night terminator over the satellite map: build a small buffer of dark-blue night with
     * per-pixel alpha = (1 − shade) from the sub-solar geometry (the same Sun the globe uses),
     * then upscale it as a darkening overlay so the map fades into night exactly where the globe does.
     */
    private void drawTileDayNight(Graphics2D g2, int W, int H, int z, double s,
                                  double cxw, double cyw, int n, float alpha) {
        final int LW = 256, LH = 144;
        if (geLightBuf == null) geLightBuf = new BufferedImage(LW, LH, BufferedImage.TYPE_INT_ARGB);
        int[] lm = ((DataBufferInt) geLightBuf.getRaster().getDataBuffer()).getData();
        double[] sun = earthSunDirGeo();
        double sunX = sun[0], sunY = sun[1], sunZ = sun[2];
        SolarEclipse.Path ecl = eclipseNow();
        SolarEclipse.Geometry eg = ecl != null && simTimeSec > ecl.start() && simTimeSec < ecl.end()
                ? SolarEclipse.at(simTimeSec) : null;
        double[] eAxis = eg != null ? eg.axis() : null;
        double eSM = eg != null ? SolarEclipse.norm(SolarEclipse.sub(eg.moon(), eg.sun())) : 0;
        double scx = W / 2.0, scy = H / 2.0, span = n * GE_TILE_PX;
        boolean anyNight = false;
        for (int j = 0; j < LH; j++) {
            double sy = (j + 0.5) / LH * H;
            double myn = (cyw + (sy - scy) / s) / span;                 // mercator y in [0,1]
            double lat = Math.atan(Math.sinh(Math.PI * (1 - 2 * myn)));
            double cLat = Math.cos(lat), sLat = Math.sin(lat);
            for (int i = 0; i < LW; i++) {
                double sx = (i + 0.5) / LW * W;
                double lon = ((cxw + (sx - scx) / s) / span) * 2 * Math.PI - Math.PI;
                double dot = (cLat * Math.cos(lon)) * sunX + (cLat * Math.sin(lon)) * sunY + sLat * sunZ;
                double day = smoothstep(-0.12, 0.12, dot);
                if (eg != null && dot > 0) day *= SolarEclipse.sunlightAt(eg, eAxis, eSM, lat, lon);
                int a = (int) ((1 - (0.30 + 0.70 * day)) * 255);        // night floor 0.30
                if (a > 0) anyNight = true;
                lm[j * LW + i] = (a << 24) | 0x0A1226;                  // dark night-blue tint
            }
        }
        if (!anyNight) return;                                          // fully daylit: no overlay
        Composite oldC = g2.getComposite();
        g2.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER, alpha));
        Object oldI = g2.getRenderingHint(RenderingHints.KEY_INTERPOLATION);
        g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g2.drawImage(geLightBuf, 0, 0, W, H, null);
        g2.setComposite(oldC);
        if (oldI != null) g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, oldI);
    }

    /** While an imagery tile loads, upsample the nearest cached ancestor; else a neutral fill. */
    private void drawTileFallback(Graphics2D g2, int z, int x, int y, int dx, int dy, int dw) {
        for (int k = 1; k <= 6; k++) {
            int pz = z - k;
            if (pz < 0) break;
            int mask = (1 << k) - 1, sub = GE_TILE_PX >> k;
            if (sub < 1) break;
            BufferedImage p = tileCache.get(tileKey(LYR_IMAGERY, pz, x >> k, y >> k));
            if (p != null) {
                int ox = (x & mask) * sub, oy = (y & mask) * sub;
                g2.drawImage(p, dx, dy, dx + dw, dy + dw, ox, oy, ox + sub, oy + sub, null);
                return;
            }
        }
        g2.setColor(new Color(26, 34, 48));
        g2.fillRect(dx, dy, dw, dw);
    }

    /** Cached tile, or null (kicking off an async fetch on first miss). */
    private BufferedImage getTile(int layer, int z, int x, int y) {
        long k = tileKey(layer, z, x, y);
        BufferedImage im = tileCache.get(k);
        if (im != null) return im;
        requestTile(layer, z, x, y, k);
        return null;
    }

    private void requestTile(int layer, int z, int x, int y, long k) {
        Long ft = tileFailAt.get(k);
        if (ft != null && System.currentTimeMillis() - ft < 5000) return;   // brief back-off after a failure
        if (tileLoading.size() > 200 || !tileLoading.add(k)) return;        // already loading / flood guard
        ensureTilePool();
        Runnable body = () -> {
            try {
                BufferedImage im = loadTileBlocking(layer, z, x, y);
                if (im != null) {
                    tileCache.put(k, im);
                    tileFailAt.remove(k);
                    tileFailStreak = 0;
                    tilesReachable = true;
                } else {
                    tileFailAt.put(k, System.currentTimeMillis());
                }
            } catch (Throwable t) {
                tileFailAt.put(k, System.currentTimeMillis());
                if (layer == LYR_IMAGERY && ++tileFailStreak > 8) tilesReachable = false;
            } finally {
                tileLoading.remove(k);
                if (earthExplorerActive) repaint();
            }
        };
        // Priority: satellite base first, then place labels, then roads; newest view first within a layer.
        ((ThreadPoolExecutor) tilePool).execute(new TileTask(layer, tileSeq.incrementAndGet(), body));
    }

    private final AtomicLong tileSeq = new AtomicLong();

    /** A prioritised fetch job: lower {@code layer} runs first; ties break to the most recent request. */
    private static final class TileTask implements Runnable, Comparable<TileTask> {
        final int layer; final long seq; final Runnable body;
        TileTask(int layer, long seq, Runnable body) { this.layer = layer; this.seq = seq; this.body = body; }
        @Override public void run() { body.run(); }
        @Override public int compareTo(TileTask o) {
            if (layer != o.layer) return Integer.compare(layer, o.layer);   // imagery(0) < places(1) < roads(2)
            return Long.compare(o.seq, seq);                                // newer request first
        }
    }

    /** Lazily build the fetch pool (imagery-first, newest-view-first), disk-writer and shared
     *  HTTP/2 client. Called only from the EDT (paint), so no init race. */
    private void ensureTilePool() {
        if (tilePool != null) return;
        ThreadPoolExecutor ex = new ThreadPoolExecutor(16, 16, 30, TimeUnit.SECONDS,
                new PriorityBlockingQueue<>(256), r -> {
            Thread t = new Thread(r, "earth-tile-fetch");
            t.setDaemon(true);
            return t;
        });
        ex.allowCoreThreadTimeOut(true);
        tilePool = ex;
        tileDiskPool = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "earth-tile-disk");
            t.setDaemon(true);
            t.setPriority(Thread.MIN_PRIORITY);
            return t;
        });
        tileHttp = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_2)          // multiplex many tiles over few connections
                .connectTimeout(Duration.ofSeconds(6))
                .build();
        tileCacheDir = new File(System.getProperty("java.io.tmpdir", "."), "astro-earth-tiles");
    }

    private final Map<Long, Long> tileFailAt = new ConcurrentHashMap<>();

    /** Fetch one layer's tile from disk cache or the network (blocking; runs on a worker thread).
     *  Uses the shared HTTP/2 client for connection reuse, and writes the disk cache off-thread so
     *  the decoded tile reaches the screen without waiting on disk I/O. */
    private BufferedImage loadTileBlocking(int layer, int z, int x, int y) throws Exception {
        String ext = layer == LYR_IMAGERY ? ".jpg" : ".png";
        File cf = (tileCacheDir != null) ? new File(tileCacheDir, layer + "/" + z + "/" + x + "_" + y + ext) : null;
        if (cf != null && cf.isFile()) {
            try { BufferedImage im = ImageIO.read(cf); if (im != null) return im; } catch (Exception ignore) { }
        }
        String url = GE_LAYER_URL[layer] + z + "/" + y + "/" + x;   // ArcGIS order is {z}/{y}/{x}
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .header("User-Agent", "Orrerium/1.0 (Earth Explorer)")
                .timeout(Duration.ofSeconds(12))
                .GET().build();
        HttpResponse<byte[]> resp = tileHttp.send(req, HttpResponse.BodyHandlers.ofByteArray());
        if (resp.statusCode() != 200) throw new java.io.IOException("HTTP " + resp.statusCode());
        byte[] bytes = resp.body();
        BufferedImage im = ImageIO.read(new ByteArrayInputStream(bytes));
        if (im != null && cf != null) {
            final File f = cf;
            tileDiskPool.submit(() -> {
                try { f.getParentFile().mkdirs(); Files.write(f.toPath(), bytes); } catch (Exception ignore) { }
            });
        }
        return im;
    }

    /** Explorer overlays: just the controls hint and the imagery attribution — the position and
     *  scale live on the existing scale ruler, not in a separate panel. */
    private void drawEarthExplorerHud(Graphics2D g2, int W, int H, double tileAlpha) {
        float fade = (float) Math.max(0.0, Math.min(1.0, geTransition));   // fly-in fade of the UI
        if (fade <= 0.02f) return;
        float rowSize = switch (uiSize) { case SMALL -> 10f; case LARGE -> 13f; default -> 11f; };

        Font oldFont = g2.getFont();

        // Bottom hint bar.
        String hint = "Drag to pan  •  Scroll to zoom  •  L labels  •  Esc to exit";
        g2.setFont(oldFont.deriveFont(Font.PLAIN, rowSize));
        FontMetrics hfm = g2.getFontMetrics();
        int hw = hfm.stringWidth(hint) + 24;
        int hx = (W - hw) / 2, hy = H - hfm.getHeight() - 16;
        g2.setColor(new Color(10, 16, 30, (int) (190 * fade)));
        g2.fillRoundRect(hx, hy, hw, hfm.getHeight() + 10, 12, 12);
        g2.setColor(new Color(210, 225, 245, (int) (255 * fade)));
        g2.drawString(hint, hx + 12, hy + hfm.getAscent() + 5);

        // Imagery attribution (required when satellite tiles are on screen).
        if (tileAlpha > 0.05) {
            String attrib = GE_TILE_ATTRIB;
            int aw = hfm.stringWidth(attrib) + 12;
            int ax = W - aw - 8, ay = hy - hfm.getHeight() - 6;
            g2.setColor(new Color(0, 0, 0, (int) (150 * tileAlpha)));
            g2.fillRoundRect(ax, ay, aw, hfm.getHeight() + 6, 8, 8);
            g2.setColor(new Color(220, 228, 240, (int) (210 * tileAlpha)));
            g2.drawString(attrib, ax + 6, ay + hfm.getAscent() + 3);
        }
        g2.setFont(oldFont);
    }

    // ---- Solar eclipse overlay on the explorer ----

    /**
     * Panel position of a geodetic point (deg) in the explorer, or null when it is on the far
     * side of the globe. Uses the globe's orthographic projection (with its entry roll) while
     * the globe shows, and the Web-Mercator tile map once the tiles have taken over.
     */
    private double[] geProject(double latDeg, double lonDeg, int W, int H, double tileAlpha) {
        if (tileAlpha < 0.5) {
            double phi0 = Math.toRadians(geLat), lam0 = Math.toRadians(geLon);
            double cP = Math.cos(phi0), sP = Math.sin(phi0), cL = Math.cos(lam0), sL = Math.sin(lam0);
            double la = Math.toRadians(latDeg), lo = Math.toRadians(lonDeg);
            double px = Math.cos(la) * Math.cos(lo), py = Math.cos(la) * Math.sin(lo), pz = Math.sin(la);
            double depth = px * cP * cL + py * cP * sL + pz * sP;
            double k = geEyeK();
            if (depth < 1 / k) return null;                          // beyond the horizon
            double x = -px * sL + py * cL;                          // · east
            double y = -px * sP * cL - py * sP * sL + pz * cP;      // · north
            double roll = geRoll0 * (1.0 - smoothstep(1.0, GE_GLOBE_MAX, geZoom));
            double cR = Math.cos(roll), sR = Math.sin(roll);
            double x0 = x * cR + y * sR, y0 = -x * sR + y * cR;
            double R = FOCAL_K * H / (k - depth);                   // the pinhole at the eye
            return new double[]{W * 0.5 + x0 * R, H * 0.5 - y0 * R};
        }
        double zf = mercatorZoomFor(geZoom, geLat, Math.min(W, H) * 0.5);
        double world = Math.pow(2, zf) * GE_TILE_PX;
        double dLon = ((lonDeg - geLon) % 360 + 540) % 360 - 180;   // nearest copy of the point
        return new double[]{W * 0.5 + dLon / 360.0 * world, H * 0.5 + (mercatorY(latDeg) - mercatorY(geLat)) * world};
    }

    /** Polyline through the projected points, broken wherever a point is hidden or jumps. */
    private void strokeGeoLine(Graphics2D g2, java.util.List<double[]> pts, int W, int H, double tileAlpha) {
        Path2D.Double path = new Path2D.Double();
        double[] prev = null;
        double jump = Math.max(W, H) * 0.5;
        for (double[] ll : pts) {
            double[] q = ll == null ? null : geProject(ll[0], ll[1], W, H, tileAlpha);
            if (q == null) { prev = null; continue; }
            if (prev == null || Math.hypot(q[0] - prev[0], q[1] - prev[1]) > jump) path.moveTo(q[0], q[1]);
            else path.lineTo(q[0], q[1]);
            prev = q;
        }
        g2.draw(path);
    }

    private static String hhmmss(double sim) {
        return java.time.LocalTime.ofSecondOfDay(Math.floorMod(Math.round(sim) + 43_200L, 86_400L)).toString();
    }

    private static String latLon(double[] ll) {
        return String.format("%.2f°%s %.2f°%s", Math.abs(ll[0]), ll[0] >= 0 ? "N" : "S", Math.abs(ll[1]), ll[1] >= 0 ? "E" : "W");
    }

    private static String minSec(double sec) {
        long t = Math.round(sec);
        return t >= 60 ? (t / 60) + "m " + String.format("%02d", t % 60) + "s" : t + "s";
    }

    /**
     * The eclipse on the map: the band of totality (or annularity) between its limits, the
     * central line ticked every 10 minutes (UTC), the limits of the partial phase, the point
     * under the Sun–Moon line right now, and an info box with the local circumstances at the
     * map centre. The shadow itself is in the globe's and the map's lighting.
     */
    private void drawEclipseOverlay(Graphics2D g2, int W, int H, SolarEclipse.Path ecl,
                                    SolarEclipse.Geometry eg, double tileAlpha) {
        float fade = (float) Math.max(0.0, Math.min(1.0, geTransition));
        if (fade <= 0.02f) return;
        Object oldAA = g2.getRenderingHint(RenderingHints.KEY_ANTIALIASING);
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        Stroke oldS = g2.getStroke();
        boolean total = ecl.type() != SolarEclipse.Type.ANNULAR;
        Color band = total ? new Color(255, 120, 60) : new Color(255, 200, 60);

        // The band: one quad per pair of consecutive samples with both limits on view.
        java.util.List<SolarEclipse.Sample> cs = ecl.central();
        g2.setColor(new Color(band.getRed(), band.getGreen(), band.getBlue(), (int) (70 * fade)));
        for (int i = 0; i + 1 < cs.size(); i++) {
            SolarEclipse.Sample a = cs.get(i), b = cs.get(i + 1);
            if (a.north() == null || a.south() == null || b.north() == null || b.south() == null) continue;
            double[] p1 = geProject(a.north()[0], a.north()[1], W, H, tileAlpha), p2 = geProject(b.north()[0], b.north()[1], W, H, tileAlpha);
            double[] p3 = geProject(b.south()[0], b.south()[1], W, H, tileAlpha), p4 = geProject(a.south()[0], a.south()[1], W, H, tileAlpha);
            if (p1 == null || p2 == null || p3 == null || p4 == null) continue;
            double span = Math.max(Math.hypot(p1[0] - p3[0], p1[1] - p3[1]), Math.hypot(p2[0] - p4[0], p2[1] - p4[1]));
            if (span > Math.max(W, H)) continue;                    // wrapped across the map seam
            Path2D.Double q = new Path2D.Double();
            q.moveTo(p1[0], p1[1]); q.lineTo(p2[0], p2[1]); q.lineTo(p3[0], p3[1]); q.lineTo(p4[0], p4[1]); q.closePath();
            g2.fill(q);
        }
        java.util.List<double[]> north = new ArrayList<>(), south = new ArrayList<>(), centre = new ArrayList<>();
        for (SolarEclipse.Sample c : cs) { north.add(c.north()); south.add(c.south()); centre.add(c.centre()); }
        g2.setColor(new Color(band.getRed(), band.getGreen(), band.getBlue(), (int) (230 * fade)));
        g2.setStroke(new BasicStroke(1.6f));
        strokeGeoLine(g2, north, W, H, tileAlpha);
        strokeGeoLine(g2, south, W, H, tileAlpha);
        g2.setStroke(new BasicStroke(1.2f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_ROUND, 1f, new float[]{6f, 4f}, 0f));
        strokeGeoLine(g2, centre, W, H, tileAlpha);
        // Partial-phase limits (where they exist; elsewhere the penumbra runs off the limb).
        g2.setColor(new Color(230, 230, 240, (int) (120 * fade)));
        g2.setStroke(new BasicStroke(1.0f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_ROUND, 1f, new float[]{2f, 4f}, 0f));
        strokeGeoLine(g2, ecl.partialNorth(), W, H, tileAlpha);
        strokeGeoLine(g2, ecl.partialSouth(), W, H, tileAlpha);
        g2.setStroke(oldS);

        // Times along the central line, every 10 minutes.
        Font oldF = g2.getFont();
        g2.setFont(oldF.deriveFont(Font.PLAIN, 10f));
        g2.setColor(new Color(255, 235, 215, (int) (220 * fade)));
        for (SolarEclipse.Sample c : cs) {
            long sec = Math.floorMod(Math.round(c.t()) + 43_200L, 86_400L);
            if (sec % 600 >= 60) continue;                           // samples are a minute apart
            double[] q = geProject(c.centre()[0], c.centre()[1], W, H, tileAlpha);
            if (q == null || q[0] < 0 || q[1] < 0 || q[0] > W || q[1] > H) continue;
            g2.fill(new Ellipse2D.Double(q[0] - 2, q[1] - 2, 4, 4));
            g2.drawString(hhmmss(c.t()).substring(0, 5), (float) q[0] + 5, (float) q[1] - 4);
        }

        // Under the Sun–Moon line right now.
        double[] now = null;
        if (eg != null) {
            double[] c = SolarEclipse.intersect(eg.moon(), eg.axis());
            if (c != null) {
                now = SolarEclipse.geodetic(c);
                // The umbra's footprint right now.
                Path2D.Double fp = new Path2D.Double();
                boolean first = true;
                for (double[] ll : SolarEclipse.footprint(eg)) {
                    double[] q = geProject(ll[0], ll[1], W, H, tileAlpha);
                    if (q == null) continue;
                    if (first) fp.moveTo(q[0], q[1]); else fp.lineTo(q[0], q[1]);
                    first = false;
                }
                if (!first) {
                    fp.closePath();
                    g2.setColor(new Color(0, 0, 0, (int) (150 * fade)));
                    g2.fill(fp);
                    g2.setColor(new Color(255, 255, 255, (int) (200 * fade)));
                    g2.setStroke(new BasicStroke(1.2f));
                    g2.draw(fp);
                    g2.setStroke(oldS);
                }
                double[] q = geProject(now[0], now[1], W, H, tileAlpha);
                if (q != null) {
                    g2.setColor(new Color(255, 255, 255, (int) (230 * fade)));
                    g2.setStroke(new BasicStroke(1.5f));
                    g2.draw(new Ellipse2D.Double(q[0] - 6, q[1] - 6, 12, 12));
                    g2.setStroke(oldS);
                }
            }
        }

        // Info box: the eclipse, now, and the local circumstances at the map centre.
        if (Math.abs(geLat - eclLocalLat) > 0.02 || Math.abs(geLon - eclLocalLon) > 0.02 || eclLocalPath != ecl) {
            eclLocal = SolarEclipse.local(ecl, geLat, geLon);
            eclLocalLat = geLat; eclLocalLon = geLon; eclLocalPath = ecl;
        }
        String kind = switch (ecl.type()) {
            case TOTAL -> "Total"; case ANNULAR -> "Annular"; case HYBRID -> "Hybrid"; case PARTIAL -> "Partial";
        };
        java.time.LocalDate day = java.time.LocalDateTime.ofInstant(J2000_INSTANT.plusSeconds(Math.round(ecl.tGreatest())), java.time.ZoneOffset.UTC).toLocalDate();
        java.util.List<String> lines = new ArrayList<>();
        lines.add(kind + " solar eclipse  " + day);
        String ge = "Greatest " + hhmmss(ecl.tGreatest()) + " UTC at " + latLon(ecl.greatest());
        if (!cs.isEmpty()) {
            double best = 0;
            for (SolarEclipse.Sample c : cs) best = Math.max(best, c.durationSec());
            ge += ", up to " + minSec(best);
        }
        lines.add(ge);
        lines.add("Now " + hhmmss(simTimeSec) + " UTC" + (now != null ? ", central line at " + latLon(now) : ""));
        double[] L = eclLocal;
        String here = "Map centre: ";
        if (L == null || Double.isNaN(L[0])) here += "no eclipse here";
        else {
            here += "partial " + hhmmss(L[0]).substring(0, 5) + "–" + hhmmss(L[4]).substring(0, 5)
                    + String.format(", max %.0f%% at %s", 100 * L[5], hhmmss(L[2]));
            if (!Double.isNaN(L[1])) here += ", " + (total ? "totality " : "annularity ") + minSec(L[3] - L[1]);
            if (L[6] < 0) here += " (Sun below the horizon)";
        }
        lines.add(here);
        g2.setFont(oldF.deriveFont(Font.PLAIN, 12f));
        FontMetrics fm = g2.getFontMetrics();
        int bw = 0;
        for (String l : lines) bw = Math.max(bw, fm.stringWidth(l));
        int lh = fm.getHeight(), bx = 12, by = 12, pad = 8;
        g2.setColor(new Color(10, 16, 30, (int) (200 * fade)));
        g2.fillRoundRect(bx, by, bw + 2 * pad, lines.size() * lh + 2 * pad - 2, 12, 12);
        for (int i = 0; i < lines.size(); i++) {
            g2.setColor(i == 0 ? new Color(band.getRed(), band.getGreen(), band.getBlue(), (int) (255 * fade))
                               : new Color(215, 225, 240, (int) (255 * fade)));
            g2.drawString(lines.get(i), bx + pad, by + pad + fm.getAscent() + i * lh);
        }
        g2.setFont(oldF);
        if (oldAA != null) g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, oldAA);
    }

    /** Camera elevation above the ecliptic used by the sphere lighting frame (deg); 90 = top-down. */
    private double viewElevDeg() { return 90.0 - Math.toDegrees(viewPitchRad); }

    // ---- Perspective camera: yaw (about the vertical axis) then pitch (about the screen X axis),
    // with a real perspective divide so zooming reads as the camera dollying forward through 3-D
    // rather than a flat magnification. The camera sits `cameraDistanceMeters()` behind the target
    // along the view axis; `currentZoom` still sets the on-screen scale AT the target plane, so all
    // the framing / focus / ruler logic is unchanged, but off-plane depth now foreshortens and
    // parallaxes. A very large focal length would reduce this back to the old orthographic look. ----

    /** Focal length in pixels; ties the field of view to the viewport height (FOV ≈ 34°).
     *  Larger = gentler perspective and the camera stays farther back for the same framing,
     *  so distant companions (a planet's moon) stay in front of the camera as you zoom in. */
    private static final double FOCAL_K = 1.6;
    /**
     * The lens's focal length in heights of the frame (FOCAL_K: 34.7° tall); a cinematic sets its
     * own. {@link #lensFrameH}, when set, is the frame's height in view pixels — the picture
     * inside the cinema's letterbox bars — so a shot frames the same in any window.
     */
    double focalK = FOCAL_K;
    int lensFrameH = 0;
    private double focalPx() { int h = lensFrameH > 0 ? lensFrameH : getHeight(); return focalK * (h > 0 ? h : 1000); }
    /**
     * Distance (m) from the camera to the target plane: {@code focalPx / (m2px * zoom)}, so the
     * target-plane scale equals the zoom and the lens never changes. Zooming is a real dolly —
     * the eye moves toward the target, nearer bodies grow faster than farther ones, moons swing
     * past and out of view as you close in, and the stars, being at infinity, keep their size.
     * (The eye used to be held outside a followed body's whole moon system and the field of view
     * narrowed instead, which only magnified the same picture.) The one floor is the followed
     * body itself: the eye stays above its surface (see {@link #minEyeDistanceMeters}).
     */
    private double cameraDistanceMeters() {
        double base = focalPx() / (METERS_TO_PIXELS * currentZoom);
        return Math.max(base, minEyeDistanceMeters());
    }

    /**
     * The closest the wheel brings the eye to a followed body: this many of its radii above the
     * surface (Earth: 2,550 km). The ground below then fills the view, and an 8K map's texel
     * covers two or three screen pixels at the nadir — the detail the maps hold. (The horizon
     * comes into the corners of the view from about one radius up.)
     */
    static final double MIN_ALT_RADII = 0.4;
    /** Hard floor for the eye (scripted cameras included): never inside a followed body or its air. */
    static final double MIN_EYE_RADII = 1.15;

    /** Radius (m) of the body the camera is following, or 0. */
    double followedRadiusMeters() {
        int i = cameraFocusIndex;
        if (i < 0) return 0.0;
        if (followingMoon && cameraFocusMoon >= 0 && cameraFocusMoon < MOON_RADIUS_M[i].length) return MOON_RADIUS_M[i][cameraFocusMoon];
        if (followingPlanet) return RADIUS_M[i];
        return 0.0;
    }
    private double minEyeDistanceMeters() { return followedRadiusMeters() * MIN_EYE_RADII; }

    /**
     * On-screen radius (px) of a sphere of radius {@code r} (m) centred at a world point: the
     * exact size of its outline under the perspective camera, {@code f·tan α} with
     * {@code sin α = r / distance}. This is larger than {@code r·f/distance} by the factor
     * {@code 1/√(1 − (r/d)²)} — negligible far away, but up close a globe swells to fill the view
     * as its horizon closes in. Zero when the eye is (nearly) inside the sphere.
     */
    private double discRadiusPx(double r, double worldX, double worldY, double worldZ) {
        double camDist = cameraDistanceMeters();
        double zv = viewDepth(worldX, worldY, worldZ);
        double d = camDist - zv;                                     // along the view axis
        // Off the axis the centre is farther than d: c = d / D is the cosine of its angle off
        // the axis, and the outline radius Lens.of expects is f·tan α / c, sin α = r / D. On the
        // axis this is f·r / √(d² − r²).
        double dx = worldX - camX, dy = worldY - camY, dz = worldZ - camZ;
        double lat2 = Math.max(0, dx * dx + dy * dy + dz * dz - zv * zv);
        double D2 = d * d + lat2;
        double q = d * d - (d * d / D2) * r * r;
        if (d <= 0 || D2 <= r * r * (1 + 1e-6) || q <= 1e-6 * d * d) return 0;
        return METERS_TO_PIXELS * currentZoom * camDist * r / Math.sqrt(q);
    }
    /** Pixels per metre for a point at view-depth {@code zv} (m toward the viewer from the target). */
    private double perspScale(double zv) {
        double camDist = cameraDistanceMeters();
        double s = METERS_TO_PIXELS * currentZoom;      // target-plane scale (framing invariant)
        double d = camDist - zv;                        // distance from the camera along the view axis
        double near = camDist * 1e-3;
        if (d < near) d = near;                         // near clamp: never divide by ~0 behind the eye
        return s * camDist / d;                          // == s at the target plane (zv = 0)
    }
    /** True if a world point is in front of the near plane (safe to project / draw). */
    private boolean inFront(double worldX, double worldY, double worldZ) {
        return viewDepth(worldX, worldY, worldZ) < cameraDistanceMeters() * (1.0 - 1e-3);
    }

    /** Pixels per metre at a body's centre — its on-screen size scale under perspective. */
    private double perspScaleAt(double worldX, double worldY, double worldZ) {
        return perspScale(viewDepth(worldX, worldY, worldZ));
    }

    /**
     * Project a world point to screen x (px). Needs Z because the perspective divide uses depth.
     *
     * <p>Screen right is {@code −(dx·cos yaw − dy·sin yaw)}: with screen up along −world-y at zero
     * yaw and the eye on the +z side, a right-handed view frame (right × up = toward the eye)
     * needs right = −world-x. (The sign was once +, which drew the whole scene mirror-imaged —
     * the planets went round clockwise seen from ecliptic north and the constellations were
     * reversed.)
     */
    private double projX(double worldX, double worldY, double worldZ) {
        double dx = worldX - camX, dy = worldY - camY, dz = worldZ - camZ;
        double xv = -(dx * viewCosY - dy * viewSinY);
        double yr = dx * viewSinY + dy * viewCosY;
        double zv = yr * viewSinP + dz * viewCosP;
        if (viewSinR != 0) xv = xv * viewCosR + (yr * viewCosP - dz * viewSinP) * viewSinR;
        return getWidth() / 2.0 + xv * perspScale(zv);
    }
    /** Project a world point to screen y (px): yaw rotates in-plane, pitch tilts, then perspective. */
    private double projY(double worldX, double worldY, double worldZ) {
        double dx = worldX - camX, dy = worldY - camY, dz = worldZ - camZ;
        double yr = dx * viewSinY + dy * viewCosY;
        double zv = yr * viewSinP + dz * viewCosP;
        double screenDown = yr * viewCosP - dz * viewSinP;
        if (viewSinR != 0) screenDown = (dx * viewCosY - dy * viewSinY) * viewSinR + screenDown * viewCosR;
        return getHeight() / 2.0 + screenDown * perspScale(zv);
    }
    /**
     * Camera-forward depth of a world point (metres along the view direction); larger = nearer the
     * viewer. Drives the painter's-algorithm draw order so nearer bodies occlude farther ones —
     * the main depth cue once the view is tilted off top-down.
     */
    private double viewDepth(double worldX, double worldY, double worldZ) {
        double dx = worldX - camX, dy = worldY - camY, dz = worldZ - camZ;
        double yr = dx * viewSinY + dy * viewCosY;
        return yr * viewSinP + dz * viewCosP;
    }

    // ===================== Textured 3-D sphere rendering =====================
    // Planets are drawn as software-rendered lit spheres. The camera looks down
    // on the orbital plane but from a fixed elevation (VIEW_ELEV_DEG) above it, so
    // each body reads as a 3-D globe and its axial tilt shows as a real lean of the
    // spin axis rather than the pole pointing straight at the viewer. An
    // equirectangular NASA-derived map is orthographically projected onto the
    // visible hemisphere, spun at the body's sidereal rate, and lit by the Sun in
    // 3-D (the Sun sits in the orbital plane, giving a correct day/night
    // terminator). Saturn is rendered by a small raytracer that adds a textured
    // ring with mutual planet/ring shadows. Bodies with no map fall back to flat
    // shading.
    private final java.util.Map<String, int[]> texPixels = new HashMap<>();
    private final java.util.Map<String, int[]> texSize = new HashMap<>();   // {w, h}
    private final java.util.Set<String> texMissing = new HashSet<>();
    /** Mip pyramids of the loaded maps, built on first draw (see {@link SphereRaster.Tex}). */
    private final java.util.Map<String, SphereRaster.Tex> texMips = new HashMap<>();
    /** Maps whose file is wider than the working copy kept in {@link #texPixels}: cache key → file name. */
    private final java.util.Map<String, String> texHiFile = new HashMap<>();
    /** Full-resolution maps for close-ups, a few at a time (least recently used go first). */
    private final LinkedHashMap<String, TexLevel> texHi = new LinkedHashMap<>(8, 0.75f, true);
    private final java.util.Set<String> texHiPending = new HashSet<>();
    private static final int TEX_HI_KEEP = 4;
    /** Loads full-resolution maps off the event thread, so zooming in never stalls a frame. */
    private static final ExecutorService TEX_LOADER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "texture-loader");
        t.setDaemon(true);
        t.setPriority(Thread.NORM_PRIORITY - 1);
        return t;
    });
    /** Head-less renders and benchmarks load full-resolution maps at once, so their frames don't depend on timing. */
    private static final boolean SYNC_TEXTURE_LOADS = System.getProperty("sss.shot") != null
            || System.getProperty("sss.bench") != null || System.getProperty("sss.lessonshot") != null
            || System.getProperty("sss.missionshot") != null || System.getProperty("sss.cine") != null;
    // Spheres and Saturn's rings are shaded straight onto the screen's pixels (see SphereRaster),
    // over just the part on screen, so they need no raster cap of their own.
    private static final double INV_2PI = 1.0 / (2 * Math.PI);
    /**
     * Camera elevation above each body's orbital plane (deg). 90 = straight
     * top-down (perpendicular to the orbital plane), looking from near the
     * north pole; each body's spin axis then tilts by its true obliquity off
     * this vertical (e.g. Earth's pole sits ~23° off-centre, seen from above).
     *
     * <p>This is no longer a fixed constant: it tracks the view pitch so the sphere
     * lighting/orientation stays consistent as the camera tilts toward edge-on
     * ({@code elevation = 90° - pitch}); {@link #viewElevDeg()} is the live value.
     * Top-down (pitch 0) reproduces the original 90°.</p>
     */
    private static final double VIEW_ELEV_DEG = 90.0;
    /** Saturn ring inner/outer radius in planet radii (D-ring inner to A-ring outer). */
    private static final double RING_INNER = 1.11, RING_OUTER = 2.27;
    private int[] ringLut;              // radial ARGB profile of the ring, or null
    private boolean ringLutTried = false;

    private boolean loadTexture(String key) {
        return loadTextureFile(key, key + "_diffuse.jpg");
    }

    /** Flat surface colour for moons that have no texture map (a neutral rock grey). */
    private static final int MOON_FLAT_RGB = 0xFFB5B0A8;
    /**
     * Titan's disc, the top of its haze: reflectance 1.5 × its geometric albedo (a Lambert disc's
     * ratio) of 0.26, 0.20 and 0.10 at 650, 550 and 440 nm (Karkoschka 1994), as sRGB codes.
     */
    private static final int TITAN_FLAT_RGB = 0xFFA8956C;

    /**
     * Register (once) a tiny solid-colour texture so a body without a surface map can still be
     * drawn by {@link #drawTexturedSphere} — the same lit sphere with a real terminator and true
     * ray-traced eclipse shadows — instead of a flat gradient. Returns the cache key to pass as
     * the texture key. Keyed by colour, so all moons sharing a colour reuse one entry.
     */
    private String ensureFlatTexture(int argb) {
        String key = "flat_" + Integer.toHexString(argb);
        if (!texPixels.containsKey(key)) {
            texPixels.put(key, new int[]{argb, argb, argb, argb});   // 2x2 solid
            texSize.put(key, new int[]{2, 2});
        }
        return key;
    }

    /**
     * Load an equirectangular texture from {@code assets/textures/<fileName>} into the
     * pixel cache under {@code cacheKey}. Used for both the {@code *_diffuse} surface
     * maps and Earth's extra {@code _night} / {@code _clouds} layers. Missing files are
     * remembered so they are not re-probed each frame.
     */
    private boolean loadTextureFile(String cacheKey, String fileName) {
        if (texPixels.containsKey(cacheKey)) return true;
        if (texMissing.contains(cacheKey)) return false;
        File f = Assets.file("textures/" + fileName);
        if (!f.isFile()) { texMissing.add(cacheKey); return false; }
        try {
            BufferedImage img = ImageIO.read(f);
            if (img == null) { texMissing.add(cacheKey); return false; }
            // Working copy at most 2K wide: with its mip levels it covers every view until a
            // planet is so close that 2K would be magnified; then the full-resolution file is
            // loaded on demand (hiResTexture), so the common views never pay its memory traffic.
            final int MAX_TEX_W = 2048;
            if (img.getWidth() > MAX_TEX_W) {
                texHiFile.put(cacheKey, fileName);       // the full map is loaded when a close-up needs it
                int nw = MAX_TEX_W, nh = Math.max(1, img.getHeight() * MAX_TEX_W / img.getWidth());
                BufferedImage small = new BufferedImage(nw, nh, BufferedImage.TYPE_INT_RGB);
                Graphics2D sg = small.createGraphics();
                sg.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                sg.drawImage(img, 0, 0, nw, nh, null);
                sg.dispose();
                img = small;
            }
            int w = img.getWidth(), h = img.getHeight();
            int[] px = Pixels.argb(img);
            texPixels.put(cacheKey, px);
            texSize.put(cacheKey, new int[]{w, h});
            return true;
        } catch (Exception e) {
            texMissing.add(cacheKey);
            return false;
        }
    }

    private boolean hasTexture(String key) { return loadTexture(key); }

    /** Radial ARGB profile of Saturn's ring (x = inner..outer, alpha = gaps), or null. */
    private int[] loadRingLut() {
        if (ringLut != null || ringLutTried) return ringLut;
        ringLutTried = true;
        File f = Assets.file("textures/saturn_ring.png");
        if (!f.isFile()) return null;
        try {
            BufferedImage im = ImageIO.read(f);
            if (im == null) return null;
            int w = im.getWidth(), h = im.getHeight();
            ringLut = im.getRGB(0, h / 2, w, 1, null, 0, w);  // middle scanline (ARGB)
        } catch (Exception ignored) { }
        return ringLut;
    }

    /** Accumulated spin angle (rad) for a body given its sidereal period in hours. */
    private double spinAngle(double rotationPeriodHours) {
        if (rotationPeriodHours == 0) return 0;
        return 2 * Math.PI * simTimeSec / (rotationPeriodHours * 3600.0);
    }

    /**
     * Spin angle for Earth, phase-locked to real time so the geography lines up with the clock:
     * the sub-solar point (local solar noon) sits at longitude 0° at 12:00 UTC and moves 15°/hour
     * west after that. We take the true Sun direction (Earth's real orbital position) to find which
     * body-longitude currently faces the Sun, then choose the spin that places the correct
     * geographic longitude there — so "jump to today" shows the hemisphere that is actually in
     * daylight now. The map is equirectangular with 0° (Greenwich) at its centre (u = 0.5), and the
     * surface samples u = frac(-(lon + spin)/2π); solving u for the wanted longitude gives the spin
     * below. Rotation rate still comes out right because the Sun direction drifts with the orbit.
     */
    private double earthSpinAngle() {
        // Wanted sub-solar geographic longitude (mean sun): 0 at 12:00 UTC, -15°/h afterwards.
        java.time.LocalDateTime dt = simDateTime();
        double utcH = (dt != null)
                ? dt.getHour() + dt.getMinute() / 60.0 + dt.getSecond() / 3600.0
                : 12.0;
        double lambda = -(utcH - 12.0) * Math.PI / 12.0;   // radians, east positive
        return subSolarSpin(planetPole(EARTH_INDEX), -planetX[2], -planetY[2], -planetZ[2], lambda);
    }

    // ---- Pure texture-orientation mapping (static, so the render datum is testable) ----

    /**
     * Longitude (rad) in a body's tilt frame that currently faces the Sun; {@code (sx,sy,sz)}
     * is the body→Sun direction in world coords. This is the basis {@code drawTexturedSphere}
     * uses (A = worldX leaned by obliquity, B = worldY); the view rotation cancels here.
     */
    static double frameSubSolarLon(double obliquityDeg, double sx, double sy, double sz) {
        return frameSubSolarLon(obliquityPole(obliquityDeg), sx, sy, sz);
    }

    /**
     * Longitude (rad) in the body frame of spin pole {@code pole} (world axes) that faces the
     * direction (sx, sy, sz): the frame's reference A is world +x with its pole component
     * removed, B = pole × A — the same basis {@link #bodyFrame(double[])} builds.
     */
    static double frameSubSolarLon(double[] pole, double sx, double sy, double sz) {
        double[] ab = poleBasis(pole);
        return Math.atan2(sx * ab[3] + sy * ab[4] + sz * ab[5], sx * ab[0] + sy * ab[1] + sz * ab[2]);
    }

    /** {A, B} (6 doubles) of a pole's equatorial basis in world axes; see {@link #frameSubSolarLon(double[], double, double, double)}. */
    static double[] poleBasis(double[] p) {
        double dot = p[0];                                         // worldX · pole
        double ax = 1 - dot * p[0], ay = -dot * p[1], az = -dot * p[2];
        double al = Math.sqrt(ax * ax + ay * ay + az * az);
        if (al < 1e-6) { ax = 0; ay = 1; az = 0; al = 1; }       // pole along world x: use world y
        ax /= al; ay /= al; az /= al;
        return new double[]{ax, ay, az, p[1] * az - p[2] * ay, p[2] * ax - p[0] * az, p[0] * ay - p[1] * ax};
    }

    /** The older tilt convention: the pole leaned off the ecliptic normal toward world +x by the obliquity. */
    static double[] obliquityPole(double obliquityDeg) {
        double e = Math.toRadians(obliquityDeg);
        return new double[]{Math.sin(e), 0, Math.cos(e)};
    }

    /**
     * Spin pole (unit, world axes) of body {@code i}: the real IAU pole for the eight planets — so
     * Saturn's rings open and close on the right dates and every planet's equator is where it
     * really is — and the obliquity convention for the bodies with no IAU model here.
     */
    double[] planetPole(int i) {
        if (i >= 0 && i < IAU_RA0.length) {
            double[] q = iauPoleEcliptic(i, bodyTime(i));
            return eclToWorld(q[0], q[1], q[2]);
        }
        return obliquityPole(OBLIQUITY_DEG[i]);
    }

    /** The Moon's spin pole (world axes) from its IAU orientation model. */
    private double[] lunaPole() {
        double[] M = MoonEphemeris.bodyToEcliptic(Astro.ttSeconds(bodyTime(EARTH_INDEX)));
        return eclToWorld(M[2], M[5], M[8]);
    }

    /**
     * Spin for the Moon that puts its real sub-solar selenographic longitude (from the IAU
     * orientation model, librations included) at the Sun-facing point — so the near side faces
     * the Earth and Tranquility Base is where Apollo 11 left it.
     */
    private double lunaSpin(double moonWX, double moonWY, double moonWZ) {
        double t = Astro.ttSeconds(bodyTime(EARTH_INDEX));
        double[] M = MoonEphemeris.bodyToEcliptic(t);
        // Moon→Sun direction, world axes (Sun at the heliocentric origin), then into the body frame.
        double sx = sunBarycenterX - moonWX, sy = sunBarycenterY - moonWY, sz = -moonWZ;
        double ex = -sy, ey = sx, ez = sz;                         // world {ye,−xe,ze} → ecliptic
        double bx = M[0] * ex + M[3] * ey + M[6] * ez, by = M[1] * ex + M[4] * ey + M[7] * ez;
        double lambda = Math.atan2(by, bx);
        return subSolarSpin(lunaPole(), sx, sy, sz, lambda);
    }

    /**
     * Spin angle (rad) that makes the renderer place geographic east longitude {@code lambda}
     * at the sub-solar point, given the body→Sun direction. Inverse of {@link #renderedEastLon}.
     */
    static double subSolarSpin(double obliquityDeg, double sx, double sy, double sz, double lambda) {
        return frameSubSolarLon(obliquityDeg, sx, sy, sz) - lambda;
    }

    /** {@link #subSolarSpin(double, double, double, double, double)} for a body with spin pole {@code pole}. */
    static double subSolarSpin(double[] pole, double sx, double sy, double sz, double lambda) {
        return frameSubSolarLon(pole, sx, sy, sz) - lambda;
    }

    /**
     * Geographic east longitude (rad, wrapped to ±π) the shader samples at tilt-frame longitude
     * {@code lon0} under {@code spin}: the prime meridian sits at frame longitude {@code spin}, so
     * λ = lon0 − spin, and the map lookup is {@code u = ½ + (lon0 − spin)/2π} (Greenwich at the
     * map centre). Used to verify the sub-solar meridian lands where it should.
     */
    static double renderedEastLon(double lon0, double spin) {
        double v = (lon0 - spin) % (2 * Math.PI);
        if (v < -Math.PI) v += 2 * Math.PI;
        else if (v > Math.PI) v -= 2 * Math.PI;
        return v;
    }

    /**
     * Spin angle for planet {@code i} (0..7), anchored to its real IAU orientation so the
     * meridian rendered facing the Sun is the one truly at local noon. Generalises
     * {@link #earthSpinAngle}: the wanted sub-solar geographic longitude comes from the IAU
     * prime-meridian model ({@link #iauSubSolarEastLon}) instead of the wall clock, and is
     * placed at the Sun-facing point of the sim's tilt frame with the same construction. As
     * with Earth, the rotation <em>rate</em> falls out correct because the Sun direction
     * drifts with the orbit — and the whole thing is a pure function of {@code simTimeSec},
     * so it stays right at any time-warp speed and under any camera rotation.
     */
    private double bodySpinAngle(int i) {
        double lambda = iauSubSolarEastLon(i, bodyTime(i));           // real sub-solar east longitude (as seen, in the light-time view)
        return subSolarSpin(planetPole(i), -planetX[i], -planetY[i], -planetZ[i], lambda);
    }

    /**
     * Spin angle used by the renderer for body {@code i}: Earth stays phase-locked to the
     * civil clock, the other seven planets use their IAU-anchored real orientation, and any
     * further body (dwarf/minor planets with no rotation datum) keeps a steady sidereal spin.
     */
    private double planetSpin(int i) {
        if (i == 2) return earthSpinAngle();
        if (i >= 0 && i < IAU_W0.length) return bodySpinAngle(i);
        double p = ROTATION_PERIOD_H[i];
        return p == 0 ? 0 : 2 * Math.PI * bodyTime(i) / (p * 3600.0);
    }

    /**
     * Orthonormal body frame in view space (x right, y up, z toward viewer):
     * returns {poleX,poleY,poleZ, ax,ay,az, bx,by,bz}. The spin axis is the true
     * obliquity off the ecliptic normal, and both it and the longitude reference
     * (world +x) are carried into view space through the SAME yaw+pitch rotation
     * the projection uses — so orbiting the camera (yaw) turns the globe to show a
     * new face, instead of leaving the texture pinned to the screen while only the
     * shadow moves.
     */
    private double[] bodyFrame(double obliquityDeg) { return bodyFrame(obliquityPole(obliquityDeg)); }

    /** {@link #bodyFrame(double)} for a spin pole given directly (unit vector, world axes). */
    private double[] bodyFrame(double[] poleW) {
        double[] ab = poleBasis(poleW);
        double[] pole = worldToView(poleW[0], poleW[1], poleW[2]);
        double[] a = worldToView(ab[0], ab[1], ab[2]);
        double[] b = worldToView(ab[3], ab[4], ab[5]);
        return new double[]{pole[0], pole[1], pole[2], a[0], a[1], a[2], b[0], b[1], b[2]};
    }

    /**
     * Rotate a world direction (x,y in the ecliptic plane, z up) into the view
     * frame (x right, y up, z toward viewer) using the current yaw + pitch — the
     * exact rotation behind {@link #projX}/{@link #projY} (screen y is down there,
     * so the up axis is negated here).
     */
    private double[] worldToView(double wx, double wy, double wz) {
        double inPlane = wx * viewSinY + wy * viewCosY;       // component that pitch tilts
        double xv = -(wx * viewCosY - wy * viewSinY);         // proper rotation (see projX)
        double sd = inPlane * viewCosP - wz * viewSinP;       // screen down
        if (viewSinR != 0) { double r = xv * viewCosR + sd * viewSinR; sd = -xv * viewSinR + sd * viewCosR; xv = r; }
        double yv = -sd;                                      // view up = -(screen down)
        double zv = inPlane * viewSinP + wz * viewCosP;       // toward the viewer
        return new double[]{xv, yv, zv};
    }

    /**
     * Unit Sun→body light direction in the view frame (x right, y up, z toward
     * viewer). Computed from the true world Sun-to-body vector, so day/night
     * terminators and eclipse-shadow geometry are exact from any camera angle —
     * not an elevation-only screen reconstruction.
     */
    private double[] viewLight(double bodyX, double bodyY, double bodyZ) {
        double[] v = worldToView(sunBarycenterX - bodyX, sunBarycenterY - bodyY, -bodyZ);
        double n = Math.sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2]);
        if (n < 1e-9) return new double[]{0, 0, 1};
        return new double[]{v[0] / n, v[1] / n, v[2] / n};
    }

    /**
     * Draw a body as a lit, textured 3-D sphere. Returns false (drawing nothing)
     * when no diffuse map exists for {@code key}, so the caller can fall back.
     */
    private boolean drawTexturedSphere(Graphics2D g2, String key, double px, double py,
                                       double pr, double[] pole, double spin,
                                       boolean emissive, double lx, double ly, double lz) {
        return drawTexturedSphere(g2, key, px, py, pr, pole, spin, emissive,
                lx, ly, lz, null, 0, 0);
    }

    /**
     * As {@link #drawTexturedSphere}, plus optional eclipse shadows: {@code occ} is a
     * flat {@code [cx,cy,radius, ...]} list of occluding bodies in screen pixels
     * ({@code occN} entries). Any surface pixel whose ray toward the Sun passes behind
     * an occluder's disc is darkened, giving moon shadow-transits on a planet and a
     * planet's shadow falling across a moon (lunar eclipse).
     */
    private boolean drawTexturedSphere(Graphics2D g2, String key, double px, double py,
                                       double pr, double[] pole, double spin,
                                       boolean emissive, double lx0, double ly0, double lz0,
                                       double[] occ, int occN, double sunAlpha) {
        return drawTexturedSphere(g2, key, px, py, pr, pole, spin, emissive, lx0, ly0, lz0, occ, occN, sunAlpha, null, false, null);
    }

    /**
     * As above, with the body's atmosphere ({@code atmo}, or null: see {@link Atmosphere}) shaded
     * with it in the same pass, its surface's photometry ({@code regolith}: lunar-Lambert for airless dusty
     * surfaces, else Lambert) and the light reflected onto it by its planet ({@code shine}, see
     * {@link #planetshine}, or null).
     */
    private boolean drawTexturedSphere(Graphics2D g2, String key, double px, double py,
                                       double pr, double[] pole, double spin,
                                       boolean emissive, double lx0, double ly0, double lz0,
                                       double[] occ, int occN, double sunAlpha, Atmosphere atmo,
                                       boolean regolith, double[] shine) {
        UmbraLight.Table umbra = nextUmbra;        // meant for this sphere only
        double umbraScale = nextUmbraScale;
        nextUmbra = null;
        double irr = emissive ? 1 : nextIrr * nextGain;   // so are the sunlight it gets and its map's calibration
        nextIrr = 1; nextGain = 1;
        if (!loadTexture(key)) return false;
        int R = (int) Math.ceil(pr);
        if (R < 2) return false;
        if (!emissive) noteSunOccluder(px, py, pr, atmo);

        // The body is shaded straight onto the screen's pixel grid, over only the part of its
        // disc (and glow) that is on screen — in device pixels, so HiDPI displays get their full
        // detail. A body wholly off screen is culled here, before anything is shaded.
        if (emissive) atmo = null;
        // Seen along its own line of sight, in perspective from its true distance (see Lens).
        Lens lens = lensFor(px, py, pr);
        double airR = atmo != null ? lens.screenOfB(1 + atmo.top) : 1;   // the air's outline, disc radii
        double half = atmo != null ? pr * airR + 1.5 : pr;
        SphereRaster.Window win = lens.exact ? exactWindow(g2, lens, px, py, atmo != null ? 1 + atmo.top : 1)
                : SphereRaster.window(g2, px, py, half, half, getWidth(), getHeight());
        if (win == null) return true;
        double radX = pr * win.sx, radY = pr * win.sy;            // disc radius, device pixels
        double rad = 0.5 * (radX + radY) / win.step;               // ... raster pixels (edge ramp)
        double radTex = rad * lens.nadirGain();                    // ... as the map is magnified (texture level)

        double ln = Math.sqrt(lx0 * lx0 + ly0 * ly0 + lz0 * lz0);
        if (ln < 1e-9) ln = 1;
        double[] L = { lx0 / ln, ly0 / ln, lz0 / ln };   // view-frame Sun direction (exact)
        lens.turn(L, 0);                                 // ... along the body's line of sight
        if (lens.m != null) {
            if (shine != null) { shine = shine.clone(); lens.turn(shine, 0); }
            if (occ != null) { occ = occ.clone(); for (int k = 0; k < occN; k++) lens.turn(occ, 4 * k); }
        }
        // Photometry: the lunar-Lambert weight at this phase angle (the viewer looks down −z, so
        // cos g = L·z), 0 for a Lambert surface. The Sun's own disc is limb-darkened. There is no
        // ambient term: a night side is lit only by its planet (shine) or its own city lights.
        double lunarL = regolith ? LinearLight.lunarL(Math.acos(Math.max(-1, Math.min(1, L[2])))) : 0;
        double shineL = regolith && shine != null ? LinearLight.lunarL(Math.acos(Math.max(-1, Math.min(1, shine[2])))) : 0;
        // Regolith's overall fall with phase (LinearLight.regolithPhase), for sunlight and for
        // the planet's light at its own phase.
        double phaseA = regolith ? LinearLight.regolithPhase(Math.acos(Math.max(-1, Math.min(1, L[2])))) : 1;
        double shineA = regolith && shine != null ? LinearLight.regolithPhase(Math.acos(Math.max(-1, Math.min(1, shine[2])))) : 1;
        boolean sunLimb = emissive && shadingEnabled && key.equals("sun");

        // Eclipse shadows use a true 3-D ray-vs-sphere test (see eclipseFactor); occ holds
        // each occluder as {x, y, z, radius} in receiver-radius units in the view frame.
        boolean doShadows = !emissive && occ != null && occN > 0;

        // Earth-style extra layers (night city lights, drifting clouds, ocean sun-glint):
        // active only for a shaded body that actually has the maps on disk.
        boolean earthLike = !emissive && key.equals("earth");
        TexLevel night = null, clouds = null;
        if (earthLike && showNightLights && loadTextureFile("earth_night", "earth_night.jpg")) night = texLevel("earth_night", radTex);
        if (earthLike && showClouds && loadTextureFile("earth_clouds", "earth_clouds.jpg")) clouds = texLevel("earth_clouds", radTex);
        boolean oceanGlint = earthLike;
        // Clouds drift slowly eastward relative to the surface (a full lap ~25 days).
        double cloudSpin = spin - (2 * Math.PI * simTimeSec / (25.0 * 24.0 * 3600.0));
        // Blinn half-vector (light + view), view dir = +z toward the camera.
        double hlx = L[0], hly = L[1], hlz = L[2] + 1.0;
        double hln = Math.sqrt(hlx * hlx + hly * hly + hlz * hlz);
        if (hln > 1e-9) { hlx /= hln; hly /= hln; hlz /= hln; }

        double[] fr = bodyFrame(pole);
        if (lens.m != null) { fr = fr.clone(); lens.turn(fr, 0); lens.turn(fr, 3); lens.turn(fr, 6); }
        // The Sun's direction on screen in the disc's axes (x right, y up), for the atmosphere's
        // per-pixel angle from it.
        double lsn = Math.hypot(L[0], L[1]);
        double lsx = lsn > 1e-12 ? L[0] / lsn : 1, lsy = lsn > 1e-12 ? L[1] / lsn : 0;

        // --- GPU: queue the same sphere (body frame, light, spin, Earth layers, eclipse
        // occluders) for this frame's GPU pass, at full device resolution, and clear its disc
        // out of the overlay so what was painted before it ends up behind it. Bodies without a
        // *_normal/_specular map shade exactly as the CPU loop below does. ---
        if (gpuFrame != null) {
            double radDev = 0.5 * (radX + radY);                    // device pixels: the GPU shades every one
            double radDevTex = radDev * lens.nadirGain();
            GLSphereRenderer.Sphere s = new GLSphereRenderer.Sphere();
            s.x0 = win.x0; s.y0 = win.y0; s.w = win.w; s.h = win.h;
            s.cx = win.cx; s.cy = win.cy; s.radX = radX; s.radY = radY;
            s.tanA = lens.tanA; s.k = lens.k; s.lens = lens.exact ? lens : null;
            TexLevel top = texFinest(key, radDevTex);
            s.key = key; s.rgb = top.px(); s.texW = top.w(); s.texH = top.h(); s.lod = lod(top, radDevTex);
            s.pole = new double[]{fr[0], fr[1], fr[2]};
            s.a = new double[]{fr[3], fr[4], fr[5]};
            s.b = new double[]{fr[6], fr[7], fr[8]};
            s.light = L;
            s.irr = irr;
            s.spin = spin; s.cloudSpin = cloudSpin; s.lunarL = lunarL; s.phaseA = phaseA; s.shineA = shineA;
            s.emissive = emissive; s.earth = earthLike; s.oceanGlint = oceanGlint; s.sunLimb = sunLimb;
            if (shine != null && !emissive) {
                s.shineDir = new double[]{shine[0], shine[1], shine[2]};
                s.shineRGB = new double[]{shine[3], shine[4], shine[5]};
                s.shineL = shineL;
            }
            if (night != null) {
                TexLevel t = texFinest("earth_night", radDevTex);
                s.nightRGB = t.px(); s.nightW = t.w(); s.nightH = t.h(); s.nightLod = lod(t, radDevTex);
            }
            if (clouds != null) {
                TexLevel t = texFinest("earth_clouds", radDevTex);
                s.cloudRGB = t.px(); s.cloudW = t.w(); s.cloudH = t.h(); s.cloudLod = lod(t, radDevTex);
            }
            s.occ = doShadows ? occ : null; s.occN = doShadows ? occN : 0; s.sunAlpha = sunAlpha;
            if (atmo != null && !emissive) s.sun = sunBehind(atmo, lens, px, py, pr, 1 / radDev);
            if (doShadows && occN > 0 && umbra != null) { s.umbra = umbra; s.umbraScale = umbraScale; }
            if (atmo != null) {
                Atmosphere.Fan fan = airFan(atmo, lens, L, px, py, pr, sunAlpha, lens.cos2A / radDev);
                s.atmo = fan != null ? fan.first() : atmo.slice(L[2], sunAlpha, lens.cos2A / radDev);   // a pixel's width in b at the limb
                s.fan = fan;
                s.atmoKey = atmo.name; s.lsx = lsx; s.lsy = lsy;
            }
            gpuFrame.gl().sphere(s);
            if (lens.exact) clearFromOverlay(win, lens, radX, radY, airR);
            else clearFromOverlay(win.cx, win.cy, radX * airR, radY * airR);
            return true;
        }

        int[] out = SphereRaster.raster(win.rw, win.rh);
        int stride = SphereRaster.stride();
        {
            TexLevel t = texLevel(key, radTex);
            SphereShader sh = new SphereShader();
            sh.out = out; sh.stride = stride; sh.win = win;
            sh.invRx = 1.0 / radX; sh.invRy = 1.0 / radY; sh.rad = rad;
            if (lens.persp()) sh.lens = lens;
            sh.pX = fr[0]; sh.pY = fr[1]; sh.pZ = fr[2]; sh.aX = fr[3]; sh.aY = fr[4]; sh.aZ = fr[5];
            sh.bX = fr[6]; sh.bY = fr[7]; sh.bZ = fr[8];
            sh.tex = t.px(); sh.tw = t.w(); sh.th = t.h(); sh.spin = spin; sh.emissive = emissive;
            sh.lx = L[0]; sh.ly = L[1]; sh.lz = L[2]; sh.lunarL = lunarL; sh.sunLimb = sunLimb;
            sh.phaseA = phaseA; sh.shineA = shineA;
            if (shine != null && !emissive) { sh.shine = shine; sh.shineL = shineL; }
            sh.doShadows = doShadows; sh.occ = occ; sh.occN = occN; sh.sunAlpha = sunAlpha;
            if (doShadows && occN > 0 && umbra != null) { sh.umbra = umbra; sh.umbraScale = umbraScale; }
            sh.earthLike = earthLike; sh.oceanGlint = oceanGlint; sh.hlx = hlx; sh.hly = hly; sh.hlz = hlz;
            if (clouds != null) { sh.cloudTex = clouds.px(); sh.cTw = clouds.w(); sh.cTh = clouds.h(); }
            if (oceanGlint && loadTextureFile("earth_water", "earth_water.png")) {
                SphereRaster.Tex wt = texMip("earth_water");
                sh.waterTex = wt.lv[0]; sh.wTw = wt.w[0]; sh.wTh = wt.h[0];
            }
            sh.cloudSpin = cloudSpin;
            if (night != null) { sh.nightTex = night.px(); sh.nTw = night.w(); sh.nTh = night.h(); }
            if (atmo != null) {
                sh.fan = airFan(atmo, lens, L, px, py, pr, sunAlpha, lens.cos2A / rad);
                sh.atmo = sh.fan != null ? sh.fan.first() : atmo.slice(L[2], sunAlpha, lens.cos2A / rad);
                sh.lsx = lsx; sh.lsy = lsy; sh.airR = lens.screenOfB(1 + sh.atmo.topF);
            }
            sh.exposure = viewExposure();
            sh.irr = irr;
            if (atmo != null && !emissive) {
                sh.pixQ = win.step / radX;
                sh.sun = sunBehind(atmo, lens, px, py, pr, sh.pixQ);
            }
            sh.meter = metering ? this : null;
            parallelRows(0, win.rh, win.rw, sh::rows);
        }

        SphereRaster.blit(g2, win);
        return true;
    }

    /**
     * How the camera sees one sphere: from where, and through what perspective.
     *
     * <p><b>Line of sight.</b> The shaders work in a frame with x right, y up and z toward the
     * viewer. A body off the centre of the view is seen along its own line of sight, which is
     * tilted from the view axis by its angle off-axis, so the vectors that describe it (its pole
     * and prime-meridian axes, the Sun's direction, planetshine, occluders) are turned by the
     * rotation {@link #m} that takes the body-to-eye direction onto +z. Without it a planet at the
     * edge of a wide view would show the phase and face it has from the centre of the screen.
     *
     * <p><b>Perspective.</b> From a distance of {@code k} radii the eye sees less than a
     * hemisphere: the outline is the horizon circle at {@code cos⁻¹(1/k)} from the sub-eye point,
     * at angular radius {@code α = sin⁻¹(1/k)}. A pixel at {@code ρ} outline-radii from the disc
     * centre looks along a ray {@code tan θ = ρ·tan α} off the line of sight; its impact parameter
     * {@code b = k sin θ} (radii) is what the atmosphere's tables are indexed by — exact, since a
     * straight ray's path through spherical shells depends on {@code b} alone — and where it meets
     * the sphere gives the surface point, with a view direction that now varies across the disc.
     * As {@code k → ∞} this is the orthographic globe; when the difference is under a twentieth of a
     * pixel, the orthographic code runs unchanged ({@code tanA = 0}).
     */
    static final class Lens {
        /** tan α (0: orthographic), the eye's distance k in body radii, cos² α. */
        double tanA, k = Double.POSITIVE_INFINITY, cos2A = 1;
        /** Row-major rotation into the body's line-of-sight frame, or null when it is the view axis. */
        double[] m;
        /**
         * Exact rays for a body off the view axis (see {@link #local}): the view-frame ray to the
         * disc centre is (ox, oy, −1), and an outline radius on screen is pf of the focal length.
         */
        boolean exact;
        double ox, oy, pf;

        /**
         * The lens for a sphere whose outline is drawn at ({@code px}, {@code py}) with radius
         * {@code pr} px, in a {@code w}×{@code h} view of focal length {@code f} px.
         */
        static Lens of(double px, double py, double pr, int w, int h, double f) {
            Lens L = new Lens();
            if (!(f > 0) || !(pr > 0)) return L;
            double sx = (px - w / 2.0) / f, sy = -(py - h / 2.0) / f;   // the ray to the centre: (sx, sy, -1)
            double n = Math.sqrt(1 + sx * sx + sy * sy);
            double ex = -sx / n, ey = -sy / n, c = 1 / n;                // body -> eye, unit
            double s = Math.sqrt(ex * ex + ey * ey);
            if (s > 1e-9) {                                             // Rodrigues about e × z
                double ux = ey / s, uy = -ex / s, t = 1 - c;
                L.m = new double[]{ c + t * ux * ux, t * ux * uy,     s * uy,
                                    t * ux * uy,     c + t * uy * uy, -s * ux,
                                    -s * uy,         s * ux,          c };
            }
            double tanA = pr * c / f;                                   // the outline's angular radius
            double k = Math.sqrt(1 + 1 / (tanA * tanA));
            L.k = k;
            if (pr / k >= 0.05) {
                L.tanA = tanA; L.cos2A = 1 - 1 / (k * k);
                if (L.m != null) { L.exact = true; L.ox = sx; L.oy = sy; L.pf = pr / f; }
            }
            return L;
        }

        /**
         * Where the ray through the pixel {@code (x, y)} outline-radii from the disc centre lies
         * on the disc as it would look straight down the line of sight ({@code o}, outline radii).
         * The screen is flat, so a body off the view axis is drawn stretched away from the centre
         * of the view — a little at the edge of an ordinary view, into a long ellipse or an open
         * horizon when it is near the eye and far off the axis (the ground under a camera looking
         * out at the horizon). Turning each pixel's own ray (x·pf + ox, y·pf + oy, −1) into the
         * line-of-sight frame gives that exactly; everything after works on the result as on an
         * on-axis disc. Rays that leave away from the body go far outside it.
         */
        void local(double x, double y, double[] o) {
            double dx = ox + x * pf, dy = oy + y * pf;
            double lx = m[0] * dx + m[1] * dy - m[2];
            double ly = m[3] * dx + m[4] * dy - m[5];
            double lz = m[6] * dx + m[7] * dy - m[8];
            double q = 1e4;
            if (lz < 0) {
                double s = 1 / (-lz * tanA);
                o[0] = lx * s; o[1] = ly * s;
                double r = Math.hypot(o[0], o[1]);
                if (!(r <= q)) { o[0] *= q / r; o[1] *= q / r; }
            } else {
                double r = Math.hypot(lx, ly);
                o[0] = r > 0 ? q * lx / r : q; o[1] = r > 0 ? q * ly / r : 0;
            }
        }

        /**
         * The view-pixel box {x0, y0, x1, y1} round the outline of the shell {@code rho} body radii
         * (1: the surface) of an {@link #exact} lens in a {@code w}×{@code h} view of focal length
         * {@code f}, or null when part of it reaches behind the eye (it may then fill any of the view).
         */
        double[] box(double rho, int w, int h, double f) {
            double s = rho / k;
            if (s >= 1) return null;
            double c = Math.sqrt(1 - s * s);
            double x0 = Double.POSITIVE_INFINITY, y0 = x0, x1 = Double.NEGATIVE_INFINITY, y1 = x1;
            final int N = 96;
            for (int j = 0; j < N; j++) {
                double ph = 2 * Math.PI * j / N;
                double ax = s * Math.cos(ph), ay = s * Math.sin(ph), az = -c;          // line-of-sight frame
                double vx = m[0] * ax + m[3] * ay + m[6] * az;                            // ... back to the view (mᵀ)
                double vy = m[1] * ax + m[4] * ay + m[7] * az;
                double vz = m[2] * ax + m[5] * ay + m[8] * az;
                if (vz > -1e-6) return null;
                double X = w / 2.0 + f * vx / -vz, Y = h / 2.0 - f * vy / -vz;
                x0 = Math.min(x0, X); x1 = Math.max(x1, X); y0 = Math.min(y0, Y); y1 = Math.max(y1, Y);
            }
            double pad = 2 + 0.01 * Math.max(x1 - x0, y1 - y0);   // the outline bulges a little between samples
            return new double[]{x0 - pad, y0 - pad, x1 + pad, y1 + pad};
        }

        boolean persp() { return tanA > 0; }

        /** {@code v[o..o+2]} turned into the line-of-sight frame, in place. */
        void turn(double[] v, int o) {
            if (m == null) return;
            double x = v[o], y = v[o + 1], z = v[o + 2];
            v[o]     = m[0] * x + m[1] * y + m[2] * z;
            v[o + 1] = m[3] * x + m[4] * y + m[5] * z;
            v[o + 2] = m[6] * x + m[7] * y + m[8] * z;
        }

        /** Screen distance (outline radii) of the ray with impact parameter {@code b} (radii). */
        double screenOfB(double b) {
            if (!persp()) return b;
            double s = b / k;
            if (s >= 0.999) return 1e4;                               // the eye is inside that shell
            return s / Math.sqrt(1 - s * s) / tanA;
        }

        /**
         * How much the map is magnified at the sub-eye point relative to an orthographic globe of
         * the same outline: {@code √((k+1)/(k−1))}, which picks the texture level up close.
         */
        double nadirGain() { return persp() ? Math.sqrt((k + 1) / (k - 1)) : 1; }

        /**
         * The ray through a pixel {@code (x, y)} outline-radii from the disc centre: fills
         * {@code o} with {surface point (on the sphere; at its horizon for a ray that misses),
         * view direction toward the eye} and returns the ray's impact parameter b (radii).
         * The cosine of the view angle at the surface is {@code √(1 − b²)}.
         */
        double ray(double x, double y, double[] o) {
            double tx = x * tanA, ty = y * tanA, s2 = tx * tx + ty * ty;
            double inv = 1 / Math.sqrt(1 + s2);
            o[3] = -tx * inv; o[4] = -ty * inv; o[5] = inv;
            double b = k * Math.sqrt(s2) * inv;
            if (b < 1) {
                double t = k * inv - Math.sqrt(1 - b * b);              // distance from the eye to the hit
                o[0] = t * tx * inv; o[1] = t * ty * inv; o[2] = k - t * inv;
            } else {
                double sn = Math.sqrt(s2 * (1 + s2));                   // the ray's closest point, normalised
                o[0] = tx / sn; o[1] = ty / sn; o[2] = s2 / sn;
            }
            return b;
        }
    }

    /**
     * Per-ray air tables ({@link Atmosphere#fan}) for a sphere seen through {@code lens} with the
     * Sun along {@code L} (its line-of-sight frame), when the rays that reach its air in view meet
     * the Sun at angles spread over more than {@link Atmosphere#FAN_MIN_SPREAD}; null otherwise
     * (then one table at the line of sight's own angle is exact enough), and null when the eye is
     * in the air itself. The spread is found from the rays through a grid over the part of the
     * view the air can cover.
     */
    private Atmosphere.Fan airFan(Atmosphere atmo, Lens lens, double[] L, double px, double py, double pr,
                                  double sunAlpha, double pixel) {
        if (!lens.persp()) return null;
        double rho = 1 + atmo.top;
        if (!(lens.k > rho * 1.000001)) return null;
        if (2 * Math.asin(rho / lens.k) < Atmosphere.FAN_MIN_SPREAD) return null;   // the cone of rays is narrower
        int w = getWidth(), h = getHeight();
        double x0 = 0, y0 = 0, x1 = w, y1 = h;
        if (lens.exact) {
            double[] bx = lens.box(rho, w, h, skyFocalPx());
            if (bx != null) { x0 = Math.max(0, bx[0]); y0 = Math.max(0, bx[1]); x1 = Math.min(w, bx[2]); y1 = Math.min(h, bx[3]); }
        } else {
            double e = pr * lens.screenOfB(rho);
            x0 = Math.max(0, px - e); y0 = Math.max(0, py - e); x1 = Math.min(w, px + e); y1 = Math.min(h, py + e);
        }
        if (!(x1 > x0 && y1 > y0)) return null;
        final int N = 40;
        double lo = Double.POSITIVE_INFINITY, hi = Double.NEGATIVE_INFINITY;
        double[] lq = new double[2], ray = new double[6];
        for (int j = 0; j <= N; j++)
            for (int i = 0; i <= N; i++) {
                double x = ((x0 + (x1 - x0) * i / N) - px) / pr, y = -((y0 + (y1 - y0) * j / N) - py) / pr;
                if (lens.exact) { lens.local(x, y, lq); x = lq[0]; y = lq[1]; }
                double b = lens.ray(x, y, ray);
                if (b > rho) continue;
                double th = Math.acos(Math.max(-1, Math.min(1, -(L[0] * ray[3] + L[1] * ray[4] + L[2] * ray[5]))));
                lo = Math.min(lo, th); hi = Math.max(hi, th);
            }
        if (!(hi - lo > Atmosphere.FAN_MIN_SPREAD)) return null;
        // A live view gets them built in the background and repaints when they land.
        return atmo.fan(lo, hi, sunAlpha, pixel, SYNC_TEXTURE_LOADS ? null : this::repaint);
    }

    /**
     * The air along one pixel's ray, read from the fan at the ray's own scattering angle: the
     * ray (from {@link Lens#ray}: {@code ray[3..5]} the unit direction back to the eye, which sits
     * at {@code k} radii on +z) meets the Sun ({@code lx, ly, lz}) at Θ = acos(−L·V), and the angle
     * about the ray from the Sun to the ray's closest point to the centre is the table's φ.
     */
    static void airAlongRay(Atmosphere.Fan fan, double k, double lx, double ly, double lz, double[] ray,
                            double b, double mu, double[] ground, double[] sky, double[] tmp) {
        double vx = ray[3], vy = ray[4], vz = ray[5];
        double lv = lx * vx + ly * vy + lz * vz;
        double theta = Math.acos(Math.max(-1, Math.min(1, -lv)));
        double cx = -vx * k * vz, cy = -vy * k * vz, cz = k * (1 - vz * vz);      // the closest point
        double px = lx - lv * vx, py = ly - lv * vy, pz = lz - lv * vz;           // the Sun, across the ray
        double cosPhi = cx * px + cy * py + cz * pz;
        double qx = cy * pz - cz * py, qy = cz * px - cx * pz, qz = cx * py - cy * px;
        double sinPhi = Math.sqrt(qx * qx + qy * qy + qz * qz);
        fan.air(b, mu, cosPhi, sinPhi, theta, ground, sky, tmp);
    }

    /** The lens through which a sphere drawn at (px, py) with outline radius pr is seen. */
    private Lens lensFor(double px, double py, double pr) {
        return Lens.of(px, py, pr, getWidth(), getHeight(), skyFocalPx());
    }

    /**
     * The Sun's disc behind the air of a sphere drawn at (px, py) with outline radius pr (view
     * pixels), seen through {@code lens}, for shading pixels {@code pixQ} outline radii wide; or
     * null when the Sun isn't drawn as a disc, the eye is in the air, or the Sun is nowhere near
     * the air. Its centre and edge are taken from where the Sun is drawn on screen, so the light
     * the air lets through lines up with the disc it hides.
     */
    private SunBehind sunBehind(Atmosphere atmo, Lens lens, double px, double py, double pr, double pixQ) {
        if (!sunSphere || atmo == null || !(lens.k < Double.POSITIVE_INFINITY) || lens.k < 1.02 * (1 + atmo.top)) return null;
        double tanA = lens.persp() ? lens.tanA : 1 / Math.sqrt(lens.k * lens.k - 1);
        double[] c = sunRay(lens, (sunGX - px) / pr, -(sunGY - py) / pr, tanA);
        double[] e = sunRay(lens, (sunGX + sunGR - px) / pr, -(sunGY - py) / pr, tanA);
        if (c == null || e == null) return null;
        double alpha = Math.acos(Math.max(-1, Math.min(1, c[0] * e[0] + c[1] * e[1] + c[2] * e[2])));
        Atmosphere.Limb limb = atmo.limb();
        double bend = limb.t[3];                                         // the most any ray is bent
        double pixAng = pixQ * tanA;
        // Nowhere near: the Sun's centre further from the planet's centre than the air's outline
        // by more than its radius and the bending.
        double off = Math.acos(Math.max(-1, Math.min(1, -c[2])));
        if (off > Math.asin(Math.min(1, limb.b1 / lens.k)) + alpha + bend + 4 * pixAng) return null;
        return new SunBehind(c, alpha, tanA, lens.k, limb, pixQ, 1 - 1 / (lens.k * lens.k));
    }

    /** The unit direction of the ray through the point (x, y) outline radii from a sphere's centre, in its line-of-sight frame. */
    private static double[] sunRay(Lens lens, double x, double y, double tanA) {
        if (lens.exact) {
            double[] o = new double[2];
            lens.local(x, y, o);
            if (Math.hypot(o[0], o[1]) >= 1e4 * 0.999) return null;     // behind the eye or far off
            x = o[0]; y = o[1];
        }
        double tx = x * tanA, ty = y * tanA, n = Math.sqrt(1 + tx * tx + ty * ty);
        return new double[]{tx / n, ty / n, -1 / n};
    }

    /** One level of a map: its pixels and size. */
    record TexLevel(int[] px, int w, int h) { }

    /**
     * The level of map {@code key} to sample for a disc of {@code radPx} raster pixels: the mip
     * level with about one texel per pixel, or — when even the working map would be magnified —
     * the map at its full file resolution, once it has been loaded (see {@link #hiResTexture}).
     */
    private TexLevel texLevel(String key, double radPx) {
        SphereRaster.Tex t = texMip(key);
        if (t.magnified(radPx)) {
            TexLevel hi = hiResTexture(key);
            if (hi != null) return hi;
        }
        int k = t.levelFor(radPx);
        return new TexLevel(t.lv[k], t.w[k], t.h[k]);
    }

    /** The finest map available for {@code key} at this size (the GPU builds its own mip levels from it). */
    private TexLevel texFinest(String key, double radPx) {
        SphereRaster.Tex t = texMip(key);
        if (t.magnified(radPx)) {
            TexLevel hi = hiResTexture(key);
            if (hi != null) return hi;
        }
        return new TexLevel(t.lv[0], t.w[0], t.h[0]);
    }

    /** Mip level (fractional) for sampling {@code t} on a disc of {@code radPx} pixels: log₂ of texels per pixel, ≥ 0. */
    private static float lod(TexLevel t, double radPx) {
        double texelsPerPx = t.w() / (2 * Math.PI * Math.max(1e-9, radPx));
        return (float) Math.max(0, Math.log(texelsPerPx) / Math.log(2));
    }

    /** The mip pyramid of a loaded map, built on first use. */
    private SphereRaster.Tex texMip(String key) {
        SphereRaster.Tex t = texMips.get(key);
        if (t == null) {
            int[] wh = texSize.get(key);
            t = new SphereRaster.Tex(texPixels.get(key), wh[0], wh[1]);
            texMips.put(key, t);
        }
        return t;
    }

    /**
     * Map {@code key} at its file's full resolution, or null if the file is no wider than the
     * working copy or is still loading. The first request starts a background load (synchronous
     * in head-less renders) and the view repaints when it lands; until then the working copy is
     * drawn, so a close-up sharpens a moment after you arrive rather than stalling on the way.
     */
    private TexLevel hiResTexture(String key) {
        TexLevel t = texHi.get(key);
        if (t != null) return t;
        String file = texHiFile.get(key);
        if (file == null || texHiPending.contains(key)) return null;
        texHiPending.add(key);
        Runnable load = () -> {
            int[][] px = new int[1][]; int[] wh = new int[2];
            boolean ok = loadRawTexture(file, 16384, px, wh);
            Runnable store = () -> {
                texHiPending.remove(key);
                if (!ok) { texHiFile.remove(key); return; }
                texHi.put(key, new TexLevel(px[0], wh[0], wh[1]));
                while (texHi.size() > TEX_HI_KEEP) {
                    Iterator<String> it = texHi.keySet().iterator();
                    it.next(); it.remove();
                }
                repaint();
            };
            if (SYNC_TEXTURE_LOADS) store.run(); else SwingUtilities.invokeLater(store);
        };
        if (SYNC_TEXTURE_LOADS) { load.run(); return texHi.get(key); }
        TEX_LOADER.execute(load);
        return null;
    }

    /**
     * The per-pixel shading of {@link #drawTexturedSphere}, one band of raster rows at a time so
     * the bands can run on several cores. Each pixel is the centre of a device pixel (or of a
     * raster cell over the pixel budget), mapped onto the unit sphere; its latitude and longitude
     * in the body frame pick the texel, and the pixels straddling the limb get partial coverage.
     */
    /** Linear cloud-map value of the faint haze floor (code 0.12), which counts as clear sky. */
    static final double CLOUD_FLOOR = 0.0134;
    /**
     * City-light gain in linear light. earth_night.jpg is NASA's Black Marble, a picture of the
     * VIIRS night-time radiance. At the exposure that shows the day side, real city light (some
     * 10⁻⁵ of sunlit ground) would be invisible, so the night side shows that picture as a
     * dark-adapted eye would see it: brightened until a large city's core (the map's 99.9th
     * percentile texel, 0.29) reaches about 3, which the tone curve takes to near white.
     */
    static final double NIGHT_GAIN = 10;

    /**
     * The Sun's disc seen through a planet's air (both renderers: this is the CPU's, the GPU
     * shader mirrors it). The Sun sphere is drawn first, behind the planet; on its own a planet
     * drawn over it would show it cut off by a straight-edged circle, the air in front of it a
     * grey veil. The light that really comes through the limb is the Sun as each eye ray sees it
     * along its own bent path (see {@link Atmosphere.Limb}): its transmittance dims and reddens
     * it, and its bending shows the part of the disc already behind the planet, squashed into the
     * lowest layers of air. So where the straight-line Sun lies behind a pixel of air the pixel
     * hides it (it is made opaque) and adds the Sun as its bent rays see it instead, integrated
     * over the pixel: finely across the limb, where transmittance and bending change within a few
     * km, coarsely along it. Granulation, a few percent and only drawn on a disc hundreds of
     * pixels across, is left out.
     */
    static final class SunBehind {
        /** Sub-samples of a pixel along the limb. */
        static final int ALONG = 4;
        /** The unit direction from the eye to the Sun's centre (the sphere's line-of-sight frame). */
        final double dx, dy, dz;
        /**
         * Squared chords |D − S|² between unit directions, which keep the Sun's small angles exact
         * in the GPU's floats as cosines would not: of the Sun's angular radius α (a ray inside it
         * meets the disc), of α plus a pixel (a pixel's ray inside it has some of the disc straight
         * behind it), and of α plus the most bending and two pixels (a pixel further off gets none
         * of its light). And sin² α.
         */
        final double chordA2, chordStraight2, chordZone2, sin2A;
        /** tan of the angle per outline radius, the eye's distance (radii), the limb's rays. */
        final double tanA, k;
        final Atmosphere.Limb limb;
        /** Sub-samples across the limb, and a pixel's width in impact parameter (radii). */
        final int across;
        final double cellB;

        SunBehind(double[] dir, double alpha, double tanA, double k, Atmosphere.Limb limb, double pixQ, double cos2A) {
            dx = dir[0]; dy = dir[1]; dz = dir[2];
            double pixAng = pixQ * tanA;
            chordA2 = chord2(alpha);
            chordStraight2 = chord2(alpha + pixAng);
            chordZone2 = chord2(alpha + limb.t[3] + 2 * pixAng);
            sin2A = Math.sin(alpha) * Math.sin(alpha);
            this.tanA = tanA; this.k = k; this.limb = limb;
            cellB = pixQ * cos2A;
            // Steps across the limb no coarser than 1/64 of the air's depth (Earth: 1.6 km).
            across = (int) Math.max(4, Math.min(32, Math.ceil(cellB / ((limb.b1 - limb.b0) / 64))));
        }

        private static double chord2(double a) { double c = 2 * Math.sin(Math.min(Math.PI, a) / 2); return c * c; }

        /** Does a pixel at impact parameter b need {@link #through}? */
        boolean near(double b) { return b > limb.b0 - cellB && b < limb.b1 + cellB; }

        /**
         * The Sun's light (linear, the renderer's unit) through the pixel at (x, y) outline radii
         * from the sphere's centre, {@code pixQ} outline radii wide, into {@code o}; true when part
         * of the disc lies straight behind the pixel (it must then hide the Sun sphere drawn there).
         * {@code lt} (4) and {@code sl} (3) are scratch.
         */
        boolean through(double x, double y, double pixQ, double[] o, double[] lt, double[] sl) {
            o[0] = o[1] = o[2] = 0;
            double tx = x * tanA, ty = y * tanA, in0 = 1 / Math.sqrt(1 + tx * tx + ty * ty);
            double ex = tx * in0 - dx, ey = ty * in0 - dy, ez = -in0 - dz;
            if (ex * ex + ey * ey + ez * ez > chordZone2) return false;
            double rho = Math.hypot(x, y);
            double ux = rho > 0 ? x / rho : 1, uy = rho > 0 ? y / rho : 0;
            boolean straight = false;
            double r = 0, g = 0, bl = 0;
            for (int i = 0; i < across; i++) {
                double du = ((i + 0.5) / across - 0.5) * pixQ;
                for (int j = 0; j < ALONG; j++) {
                    double dv = ((j + 0.5) / ALONG - 0.5) * pixQ;
                    double sx = (x + ux * du - uy * dv) * tanA, sy = (y + uy * du + ux * dv) * tanA;
                    double s2 = sx * sx + sy * sy, inv = 1 / Math.sqrt(1 + s2);
                    double vx = sx * inv, vy = sy * inv, vz = -inv;      // the ray, from the eye
                    ex = vx - dx; ey = vy - dy; ez = vz - dz;
                    if (ex * ex + ey * ey + ez * ez < chordStraight2) straight = true;
                    double b = k * Math.sqrt(s2) * inv;
                    if (b < limb.b0) continue;                           // it meets the ground
                    limb.at(b, lt);
                    if (lt[3] > 0) {
                        // Bent toward the planet: away from its closest point (sx, sy, s2)/√(s2(1+s2)).
                        double pn = 1 / Math.sqrt(s2 * (1 + s2)), c = Math.cos(lt[3]), sn = Math.sin(lt[3]) * pn;
                        ex = c * vx - sn * sx - dx; ey = c * vy - sn * sy - dy; ez = c * vz - sn * s2 - dz;
                    }
                    double c2 = ex * ex + ey * ey + ez * ez;
                    if (c2 >= chordA2) continue;
                    double sin2 = c2 * (1 - 0.25 * c2);                  // sin² of the angle from the Sun's centre
                    SolarDisc.limb(Math.sqrt(Math.max(0, 1 - sin2 / sin2A)), sl);
                    r += sl[0] * lt[0]; g += sl[1] * lt[1]; bl += sl[2] * lt[2];
                }
            }
            double w = SolarDisc.RADIANCE / (across * ALONG);
            o[0] = r * w; o[1] = g * w; o[2] = bl * w;
            return straight;
        }
    }

    static final class SphereShader {
        int[] out; int stride; SphereRaster.Window win;
        double invRx, invRy, rad;
        double pX, pY, pZ, aX, aY, aZ, bX, bY, bZ;
        int[] tex; int tw, th; double spin; boolean emissive;
        double lx, ly, lz, lunarL; boolean sunLimb;
        double phaseA = 1, shineA = 1;     // regolith's fall with phase, for sunlight and planetshine (LinearLight.regolithPhase)
        double[] shine; double shineL;      // planetshine {dir xyz, linear rgb} or null
        boolean doShadows; double[] occ; int occN; double sunAlpha;
        boolean earthLike, oceanGlint; double hlx, hly, hlz;
        int[] cloudTex; int cTw, cTh; double cloudSpin;
        /** Open water (earth_water.png: 1 water, 0 land), or null to tell water by its blue. */
        int[] waterTex; int wTw, wTh;
        int[] nightTex; int nTw, nTh;
        Atmosphere.Slice atmo; double lsx, lsy;   // the atmosphere's table (or null), the Sun's screen direction
        Atmosphere.Fan fan;                        // per-ray tables for an eye near the planet (see airFan), or null
        double airR = 1;                           // the air's outline, in disc radii
        Lens lens;                                 // perspective (see Lens), or null: orthographic
        double exposure = 1;                       // see SolarSystemSimulation.exposure
        double irr = 1;                            // sunlight here relative to 1 AU (see nextIrr)
        UmbraLight.Table umbra; double umbraScale; // light refracted into Earth's shadow (occluder 0), or null
        SolarSystemSimulation meter;               // adds this body's light sums when metering, or null
        SunBehind sun; double pixQ;                // the Sun behind the air (or null), a pixel's width (outline radii)

        void rows(int y0, int y1) {
            final double cx = win.cx, cy = win.cy;
            final double[] np = new double[3], gr = new double[4], sky = new double[4];
            final double[] ts = new double[4], es = new double[4], ub = new double[3];
            final boolean air = atmo != null;
            final double inner = rad > 0.5 ? (1 - 0.5 / rad) * (1 - 0.5 / rad) : 0;   // fully covered inside this r²
            final double outer = air ? airR * airR                                      // nothing drawn outside this r²
                                     : (1 + 0.5 / rad) * (1 + 0.5 / rad);
            final boolean persp = lens != null;
            final double[] ray = new double[6];
            final float[] DEC = LinearLight.DECODE;
            final double E = exposure;
            final double[] sl = new double[3], lq = new double[2], ft = new double[4];
            final boolean exact = persp && lens.exact;
            final double[] st = new double[3], lt = new double[4];
            double sumL = 0, sumL2 = 0, sumL3 = 0;
            for (int iy = y0; iy < y1; iy++) {
                final int rowBase = iy * stride;
                final double ny0 = -(win.py(iy) - cy) * invRy;
                for (int ix = 0; ix < win.rw; ix++) {
                    int p = rowBase + ix;
                    double nx = (win.px(ix) - cx) * invRx, ny = ny0;
                    if (exact) { lens.local(nx, ny, lq); nx = lq[0]; ny = lq[1]; }
                    final double qx = nx, qy = ny;
                    double rr = nx * nx + ny * ny;
                    if (rr >= outer) { out[p] = 0; continue; }          // outside the disc (and air) -> transparent
                    // What the surface contributes to the pixel per channel (its coverage, times the
                    // air's transmittance over it), the pixel's opacity, and the sky's own light.
                    double fr, fg, fb, opacity, sr0 = 0, sg0 = 0, sb0 = 0, b = 0;
                    double nz, mu = 0, vx = 0, vy = 0, vz = 1;   // mu: cos of the view angle at the surface; v: toward the eye
                    if (persp) {
                        // Perspective: the pixel's ray (see Lens) gives the impact parameter for the
                        // air, the surface point it meets and the direction back to the eye.
                        b = lens.ray(nx, ny, ray);
                        mu = b < 1 ? Math.sqrt(1 - b * b) : 0;
                        if (air && fan != null) {
                            airAlongRay(fan, lens.k, lx, ly, lz, ray, b, mu, gr, sky, ft);
                            fr = gr[0]; fg = gr[1]; fb = gr[2]; opacity = gr[3];
                            sr0 = sky[0]; sg0 = sky[1]; sb0 = sky[2];
                        } else if (air) {
                            atmo.air(b, mu, nx * lsx + ny * lsy, Math.abs(nx * lsy - ny * lsx), gr, sky);
                            fr = gr[0]; fg = gr[1]; fb = gr[2]; opacity = gr[3];
                            sr0 = sky[0]; sg0 = sky[1]; sb0 = sky[2];
                        } else {
                            double cov = rr <= inner ? 1 : (1 - Math.sqrt(rr)) * rad + 0.5;
                            if (cov <= 0) { out[p] = 0; continue; }
                            if (cov > 1) cov = 1;
                            fr = fg = fb = opacity = cov;
                        }
                        nx = ray[0]; ny = ray[1]; nz = ray[2];
                        vx = ray[3]; vy = ray[4]; vz = ray[5];
                    } else if (air) {
                        b = Math.sqrt(rr);
                        nz = b < 1 ? Math.sqrt(1.0 - rr) : 0;
                        atmo.air(b, nz, nx * lsx + ny * lsy, Math.abs(nx * lsy - ny * lsx), gr, sky);
                        fr = gr[0]; fg = gr[1]; fb = gr[2]; opacity = gr[3];
                        sr0 = sky[0]; sg0 = sky[1]; sb0 = sky[2];
                        if (b > 1) { nx /= b; ny /= b; }
                    } else if (rr <= inner) {
                        nz = Math.sqrt(1.0 - rr);
                        fr = fg = fb = opacity = 1;
                    } else {                                             // the limb: partial coverage
                        double r = Math.sqrt(rr);
                        double cov = (1 - r) * rad + 0.5;
                        if (cov <= 0) { out[p] = 0; continue; }
                        if (cov > 1) cov = 1;
                        fr = fg = fb = opacity = cov;
                        if (r > 1) { nx /= r; ny /= r; nz = 0; } else nz = Math.sqrt(1.0 - rr);
                    }
                    if (!persp) mu = nz;
                    double lr = 0, lg = 0, lb = 0, ecl = 1;
                    if (fr > 0 || fg > 0 || fb > 0) {
                        double lat = SphereRaster.asin(nx * pX + ny * pY + nz * pZ);
                        double lon = SphereRaster.atan2(nx * bX + ny * bY + nz * bZ, nx * aX + ny * aY + nz * aZ);
                        // Frame longitude increases eastward (right-handed about the pole); the prime meridian
                        // sits at frame longitude `spin`, and Greenwich is the map's centre column.
                        double u = 0.5 + (lon - spin) * INV_2PI;
                        u -= Math.floor(u);
                        double v = 0.5 - lat / Math.PI;
                        int rgb = SphereRaster.bilinear(tex, tw, th, u, v);
                        int sr = (rgb >> 16) & 0xFF, sg = (rgb >> 8) & 0xFF, sb = rgb & 0xFF;
                        if (emissive && sunLimb) {
                            // The photosphere (SolarDisc): its true radiance, limb darkening per
                            // channel, and granulation turning with the Sun.
                            SolarDisc.limb(mu, sl);
                            double q = Math.cos(lat), lo = lon - spin;
                            double k = SolarDisc.RADIANCE * SolarDisc.granulation(q * Math.cos(lo), q * Math.sin(lo), Math.sin(lat), mu, rad);
                            lr = sl[0] * k; lg = sl[1] * k; lb = sl[2] * k;
                        } else if (emissive) {
                            lr = DEC[sr]; lg = DEC[sg]; lb = DEC[sb];
                        } else {
                            // Linear light (see LinearLight): the map's codes decode to reflectance, the
                            // surface's photometric function weighs the sunlight, and the cast shadow takes
                            // the share of the Sun's disc the occluder hides (exact geometry). The shadow
                            // dims sunlight only: planetshine and city lights carry on inside it.
                            double d = nx * lx + ny * ly + nz * lz;
                            double sun = LinearLight.photometric(Math.max(d, 0), mu, lunarL) * phaseA;
                            double phot = sun;
                            ecl = doShadows && sun > 0 ? eclipseFactor(nx, ny, nz, lx, ly, lz, occ, occN, sunAlpha) : 1;
                            sun *= ecl;
                            // Through air the direct sunlight is dimmed and reddened along its slant path,
                            // and the sky adds diffuse light (the atmosphere's surface rows).
                            double tr = 1, tg = 1, tb = 1, kr = sun, kg = sun, kb = sun;
                            if (air) {
                                atmo.surface(d, ts, es);
                                tr = ts[0]; tg = ts[1]; tb = ts[2];
                                kr = sun * tr + es[0] * ecl; kg = sun * tg + es[1] * ecl; kb = sun * tb + es[2] * ecl;
                            }
                            if (umbra != null && phot > 0) {         // sunlight bent into the shadow by Earth's air
                                double wx = occ[0] - nx, wy = occ[1] - ny, wz = occ[2] - nz;
                                double along = wx * lx + wy * ly + wz * lz;
                                if (along > 0) {
                                    double perp = Math.sqrt(Math.max(0, wx * wx + wy * wy + wz * wz - along * along));
                                    umbra.at(perp * umbraScale, ub);
                                    kr += phot * ub[0]; kg += phot * ub[1]; kb += phot * ub[2];
                                }
                            }
                            if (shine != null) {
                                double f = LinearLight.photometric(nx * shine[0] + ny * shine[1] + nz * shine[2], mu, shineL) * shineA;
                                kr += shine[3] * f; kg += shine[4] * f; kb += shine[5] * f;
                            }
                            if (!earthLike) {
                                lr = DEC[sr] * kr; lg = DEC[sg] * kg; lb = DEC[sb] * kb;
                            } else {
                                // --- Earth: clouds over surface, then light, then glint + night lights ---
                                double cr = DEC[sr], cg = DEC[sg], cb = DEC[sb];
                                double cloud = 0;
                                if (cloudTex != null) {
                                    double cu = 0.5 + (lon - cloudSpin) * INV_2PI; cu -= Math.floor(cu);   // same mapping as the surface
                                    int cp = SphereRaster.bilinear(cloudTex, cTw, cTh, cu, v);
                                    // The cloud map is a photo of white cloud over black: its linear value is the
                                    // cover (less the faint haze floor).
                                    cloud = (DEC[(cp >> 16) & 0xFF] + DEC[(cp >> 8) & 0xFF] + DEC[cp & 0xFF]) / 3.0;
                                    cloud = clamp01((cloud - CLOUD_FLOOR) / (1 - CLOUD_FLOOR));
                                    cr += (1 - cr) * cloud; cg += (1 - cg) * cloud; cb += (1 - cb) * cloud;
                                }
                                lr = cr * kr; lg = cg * kg; lb = cb * kb;

                                // Sunglint on open water (the GEBCO water mask; without it, blue map
                                // pixels), where cloud lets the Sun through: the Sun mirrored by the wave
                                // facets (LinearLight.oceanGlint), dimmed by the eclipse and the air as the
                                // rest of the direct sunlight is.
                                double water = waterTex != null ? (SphereRaster.bilinear(waterTex, wTw, wTh, u, v) & 0xFF) / 255.0
                                        : sb > sr + 8 && sb > sg + 4 ? 1 : 0;
                                if (oceanGlint && sun > 0 && water > 0) {
                                    double hx = hlx, hy = hly, hz = hlz;    // Blinn half-vector of the Sun and the eye
                                    if (persp) {
                                        hx = lx + vx; hy = ly + vy; hz = lz + vz;
                                        double hn = Math.sqrt(hx * hx + hy * hy + hz * hz);
                                        if (hn > 1e-9) { hx /= hn; hy /= hn; hz /= hn; }
                                    }
                                    double glint = LinearLight.oceanGlint(nx * hx + ny * hy + nz * hz, lx * hx + ly * hy + lz * hz, mu)
                                            * water * (1 - cloud) * ecl;
                                    lr += glint * tr; lg += glint * tg; lb += glint * tb;
                                }
                                // Night-side city lights (emissive), dimmed under cloud cover. Driven only by
                                // the day/night terminator — an eclipse umbra darkens the ground but does not
                                // switch city lights on, so a day-side umbra reads as a plain dark shadow disc.
                                if (nightTex != null) {
                                    double nightW = 1.0 - smoothstep(0.02, 0.22, Math.max(d, 0));
                                    if (nightW > 0.001) {
                                        nightW *= (1 - cloud * 0.7);
                                        SphereRaster.bilinearLinear(nightTex, nTw, nTh, u, v, np);   // same longitude as surface
                                        double nb = NIGHT_GAIN * nightW / irr;   // (not sunlight: irr is undone)
                                        lr += np[0] * nb; lg += np[1] * nb; lb += np[2] * nb;
                                    }
                                }
                            }
                        }
                    }
                    double se = air && b < 1 ? ecl : 1;                  // the Moon's shadow dims the air over it too
                    double R = (lr * fr + sr0 * se) * irr, G = (lg * fg + sg0 * se) * irr, B = (lb * fb + sb0 * se) * irr;
                    double Y = 0.2126 * R + 0.7152 * G + 0.0722 * B;
                    sumL += Y; sumL2 += Y * Y; sumL3 += Y * Y * Y;
                    if (sun != null && air && sun.near(b)) {             // the Sun through the air (not metered: it is the Sun's)
                        if (sun.through(qx, qy, pixQ, st, lt, sl)) opacity = 1;
                        R += st[0]; G += st[1]; B += st[2];
                    }
                    out[p] = pixel(R * E, G * E, B * E, opacity);
                }
            }
            if (meter != null) meter.addMeter(sumL, sumL2, sumL3);
        }

        /**
         * ARGB (not premultiplied) of a pixel whose light is linear (r, g, b), premultiplied by its
         * coverage, and whose opacity is {@code a}: the light is encoded as it is (exact over black
         * space), with the opacity raised to at least the encoded value so a glowing atmosphere,
         * which adds more light than it hides, stays representable. Mirror of the GPU display pass.
         */
        static int pixel(double r, double g, double b, double a) {
            int er = LinearLight.encode(r), eg = LinearLight.encode(g), eb = LinearLight.encode(b);
            if (a >= 1) return 0xFF000000 | (er << 16) | (eg << 8) | eb;
            int m = Math.max(er, Math.max(eg, eb));
            int ai = Math.max((int) (a * 255 + 0.5), m);
            if (ai <= 0) return 0;
            if (ai >= 255) return 0xFF000000 | (er << 16) | (eg << 8) | eb;
            double k = 255.0 / ai;
            return (ai << 24) | (Math.min(255, (int) (er * k + 0.5)) << 16)
                    | (Math.min(255, (int) (eg * k + 0.5)) << 8) | Math.min(255, (int) (eb * k + 0.5));
        }
    }

    /** Rec. 709 luminance of a packed sRGB colour's linear light. */
    static double lum(int rgb) {
        float[] D = LinearLight.DECODE;
        return 0.2126 * D[(rgb >> 16) & 0xFF] + 0.7152 * D[(rgb >> 8) & 0xFF] + 0.0722 * D[rgb & 0xFF];
    }

    /**
     * Sun-visibility multiplier (≈0 in the umbra, 1 in full sun) for a lit surface point,
     * modelling the Sun as a real <em>extended disc</em> rather than a point source — the
     * physics that sizes an eclipse correctly. The point sits on the unit sphere at
     * ({@code nx,ny,nz}) in the receiver's view frame; {@code (lx,ly,lz)} is the unit Sun
     * direction; {@code occ} lists occluders as {x, y, z, radius} in receiver-radius units;
     * {@code sunAlpha} is the Sun's angular radius (radians) as seen from the receiver.
     *
     * <p>As seen from the surface point, the occluder is a disc of angular radius
     * {@code α_o = radius / distance} whose centre sits {@code θ = miss / distance} from the
     * Sun's centre. The factor returned is {@code 1 − (fraction of the Sun's disc the
     * occluder covers)}. This makes the geometry emergent and real:
     * <ul>
     *   <li><b>Total</b> (α_o ≥ sunAlpha, θ ≤ α_o − sunAlpha): Sun fully hidden → 0. The
     *       full-shadow footprint is a near-point when α_o ≈ sunAlpha, so the Moon's umbra
     *       on Earth is a thin track — not a disc a third of the planet wide.</li>
     *   <li><b>Annular</b> (α_o &lt; sunAlpha, on-axis): a bright ring of Sun remains, so the
     *       factor bottoms out at {@code 1 − (α_o/sunAlpha)²} instead of reaching 0.</li>
     *   <li><b>Partial/penumbra</b>: the wide, soft region of fractional coverage.</li>
     * </ul>
     * The result depends only on relative geometry, so it is invariant under camera rotation.
     */
    static double eclipseFactor(double nx, double ny, double nz,
                                double lx, double ly, double lz,
                                double[] occ, int occN, double sunAlpha) {
        double factor = 1.0;
        double rs = sunAlpha > 1e-9 ? sunAlpha : 1e-9;   // Sun angular radius (guard div-by-zero)
        double rs2 = rs * rs;
        for (int k = 0; k < occN; k++) {
            double ox = occ[4 * k], oy = occ[4 * k + 1], oz = occ[4 * k + 2], orad = occ[4 * k + 3];
            // Vector from the surface point to the occluder centre.
            double wx = ox - nx, wy = oy - ny, wz = oz - nz;
            double along = wx * lx + wy * ly + wz * lz;   // distance toward the Sun
            if (along <= 0) continue;                     // occluder is not sunward -> no shadow
            double perp2 = wx * wx + wy * wy + wz * wz - along * along;
            if (perp2 < 0) perp2 = 0;
            // Angular geometry as seen from this surface point.
            double ro = orad / along;                     // occluder angular radius
            double d  = Math.sqrt(perp2) / along;          // angular separation of the two disc centres
            double blocked;                                // fraction of the Sun's disc hidden
            if (d >= rs + ro) {
                continue;                                  // discs disjoint -> no shadow
            } else if (d <= Math.abs(rs - ro)) {
                double rmin = Math.min(rs, ro);
                blocked = (rmin * rmin) / rs2;             // one disc fully inside the other (total/annular core)
            } else {
                double ro2 = ro * ro, d2 = d * d;          // partial overlap: area of the circular lens
                double a1 = Math.acos(Math.max(-1, Math.min(1, (d2 + rs2 - ro2) / (2 * d * rs))));
                double a2 = Math.acos(Math.max(-1, Math.min(1, (d2 + ro2 - rs2) / (2 * d * ro))));
                double tri = 0.5 * Math.sqrt(Math.max(0,
                        (-d + rs + ro) * (d + rs - ro) * (d - rs + ro) * (d + rs + ro)));
                double lens = rs2 * a1 + ro2 * a2 - tri;
                blocked = lens / (Math.PI * rs2);
            }
            if (blocked < 0) blocked = 0; else if (blocked > 1) blocked = 1;   // guard FP cancellation
            factor *= 1.0 - blocked;
        }
        return factor;
    }

    private static double clamp01(double v) { return v < 0 ? 0 : (v > 1 ? 1 : v); }

    /** Hermite smoothstep: 0 below {@code e0}, 1 above {@code e1}, eased in between. */
    private static double smoothstep(double e0, double e1, double x) {
        if (e1 <= e0) return x < e0 ? 0 : 1;
        double t = clamp01((x - e0) / (e1 - e0));
        return t * t * (3 - 2 * t);
    }


    /*
     * Raytraced ringed planet (Saturn, drawSaturn). One pass over the pixels of the ring
     * system renders the lit textured sphere and the textured ring together, resolving
     * front/back occlusion by depth and casting real shadow rays: the planet shadows the ring
     * (ring point -> Sun ray blocked by the sphere) and the ring shadows the planet (surface
     * point -> Sun ray crossing the ring).
     */

    /** Normal optical depth of the ring from the ring map's opacity (alpha = 1 − e^(−τ) face-on). */
    static double ringTau(int alpha255) {
        double a = Math.min(0.995, alpha255 / 255.0);
        return -Math.log(1 - a);
    }

    /**
     * Brightness (I/F up to a constant) of a ring slab with normal optical depth τ, lit at
     * μ0 = sin(Sun elevation) and seen at μ = sin(viewer elevation): Lommel–Seeliger
     * single scattering, reflected on the lit face and diffusely transmitted on the unlit face.
     */
    static double ringReflect(double tau, double mu0, double mu, boolean litSide) {
        if (litSide) return mu0 / (mu0 + mu) * (1 - Math.exp(-tau * (1 / mu0 + 1 / mu)));
        if (Math.abs(mu0 - mu) < 1e-6) return tau / mu * Math.exp(-tau / mu);
        return mu0 / (mu0 - mu) * (Math.exp(-tau / mu0) - Math.exp(-tau / mu));
    }

    /**
     * Saturn's ring-opening angles (degrees) at a UTC sim time, from its IAU pole: {B, B′} —
     * the elevation of the Earth and of the Sun above the ring plane. B′ = 0 is Saturn's
     * equinox (rings edge-on to the Sun, dark); B = 0 a ring-plane crossing seen from Earth.
     */
    static double[] saturnRingTilts(double simSec) {
        double[] pole = iauPoleEcliptic(5, simSec);
        double[] sat = planetEclipticAU(5, simSec), earth = planetEclipticAU(EARTH_INDEX, simSec);
        double[] toE = {earth[0] - sat[0], earth[1] - sat[1], earth[2] - sat[2]};
        double[] toS = {-sat[0], -sat[1], -sat[2]};
        return new double[]{elevationDeg(pole, toE), elevationDeg(pole, toS)};
    }

    private static double elevationDeg(double[] pole, double[] v) {
        double n = Math.sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2]);
        return Math.toDegrees(Math.asin((pole[0] * v[0] + pole[1] * v[1] + pole[2] * v[2]) / n));
    }

    private boolean drawSaturn(Graphics2D g2, double px, double py, double pr,
                               double spin, boolean emissive, boolean drawRing,
                               double lx0, double ly0, double lz0, Atmosphere atmo, double sunAlpha) {
        // The sunlight it gets and its map's calibration (see nextIrr, nextGain). The rings take
        // the globe's calibration too: their brightness is set relative to the globe's map
        // (refShade below), not from their measured reflectance.
        double irr = emissive ? 1 : nextIrr * nextGain;
        nextIrr = 1; nextGain = 1;
        if (!loadTexture("saturn")) return false;
        int[] lut = drawRing ? loadRingLut() : null;
        int lutN = (lut != null) ? lut.length : 0;
        if (emissive) atmo = null;

        // Seen along its own line of sight, in perspective from its true distance (see Lens).
        final Lens lens = lensFor(px, py, pr);
        final boolean persp = lens.persp();
        // Half-extent in planet radii on screen: the rings lie inside a sphere of their outer
        // radius, whose outline bounds them (the whole view when the eye is inside it).
        double half = (lut != null) ? lens.screenOfB(RING_OUTER) : 1.05;
        if (atmo != null) half = Math.max(half, lens.screenOfB(1 + atmo.top) + 1.5 / pr);
        if ((int) Math.ceil(2 * Math.min(half, 1e4) * pr) + 1 < 4) return false;
        noteSunOccluder(px, py, pr, emissive ? null : atmo);
        // Shaded straight onto the screen's pixel grid over the part of the system on screen;
        // culled before anything is shaded when none of it is.
        SphereRaster.Window win = lens.exact
                ? exactWindow(g2, lens, px, py, Math.max(lut != null ? RING_OUTER : 1.05, atmo != null ? 1 + atmo.top : 0))
                : SphereRaster.window(g2, px, py, half * pr, half * pr, getWidth(), getHeight());
        if (win == null) return true;
        double radX = pr * win.sx, radY = pr * win.sy, rad = 0.5 * (radX + radY) / win.step;
        double invRx = 1.0 / radX, invRy = 1.0 / radY;

        double[] poleW = planetPole(5);
        double[] fr = bodyFrame(poleW);
        if (lens.m != null) { fr = fr.clone(); lens.turn(fr, 0); lens.turn(fr, 3); lens.turn(fr, 6); }
        double pX = fr[0], pY = fr[1], pZ = fr[2];
        double aX = fr[3], aY = fr[4], aZ = fr[5];
        double bX = fr[6], bY = fr[7], bZ = fr[8];
        double ln = Math.sqrt(lx0 * lx0 + ly0 * ly0 + lz0 * lz0);
        if (ln < 1e-9) ln = 1;
        double[] Lv = { lx0 / ln, ly0 / ln, lz0 / ln };       // view-frame Sun direction (exact)
        lens.turn(Lv, 0);                                     // ... along Saturn's line of sight
        double lx = Lv[0], ly = Lv[1], lz = Lv[2];
        double lDotPole = lx * pX + ly * pY + lz * pZ;
        double lsn = Math.hypot(lx, ly);
        final double lsx = lsn > 1e-12 ? lx / lsn : 1, lsy = lsn > 1e-12 ? ly / lsn : 0;
        // Ring photometry: a thin slab of single-scattering particles (Chandrasekhar's
        // Lommel–Seeliger slab). μ0 = sine of the Sun's elevation above the ring plane,
        // μ = the viewer's; τ (normal optical depth) comes from the ring map's opacity. The lit
        // face reflects μ0/(μ0+μ)·(1−e^(−τ(1/μ0+1/μ))); the unlit face is seen only by light that
        // diffused through, μ0/(μ0−μ)·(e^(−τ/μ0)−e^(−τ/μ)). So the rings go dark as the Sun reaches
        // the ring plane (Saturn's equinox) and glow faintly when seen from their unlit side.
        double mu0 = Math.max(1e-4, Math.abs(lDotPole));
        double mu = Math.max(1e-3, Math.abs(pZ));
        boolean litSide = lDotPole * pZ > 0;
        // Normalise so a mid-opacity ring lit and seen at 30° keeps the look it had when shading
        // scaled display codes by 0.9 — about 0.9^2.2 in linear light.
        final double refShade = Math.pow(0.9, 2.2) / ringReflect(0.5, 0.5, 0.5, true);
        final boolean ringPlane = lut != null && (persp || Math.abs(pZ) > 1e-6);
        final boolean ringShadow = lut != null && Math.abs(lDotPole) > 1e-6;

        // --- GPU: the same planet and rings, shaded by the sphere shader's ring mode at full
        // device resolution. The overlay loses the disc (and its air) as for any body, and is
        // dimmed under the rings by their opacity, so what was painted before Saturn shows
        // through the ring gaps and the Cassini division as it would behind the CPU's rings. ---
        if (gpuFrame != null) {
            double radDev = 0.5 * (radX + radY);
            double radDevTex = radDev * lens.nadirGain();
            GLSphereRenderer.Sphere s = new GLSphereRenderer.Sphere();
            s.x0 = win.x0; s.y0 = win.y0; s.w = win.w; s.h = win.h;
            s.cx = win.cx; s.cy = win.cy; s.radX = radX; s.radY = radY;
            s.tanA = lens.tanA; s.k = lens.k; s.lens = lens.exact ? lens : null;
            TexLevel top = texFinest("saturn", radDevTex);
            s.key = "saturn"; s.rgb = top.px(); s.texW = top.w(); s.texH = top.h(); s.lod = lod(top, radDevTex);
            s.pole = new double[]{pX, pY, pZ};
            s.a = new double[]{aX, aY, aZ};
            s.b = new double[]{bX, bY, bZ};
            s.light = Lv;
            s.irr = irr;
            s.spin = spin; s.cloudSpin = spin; s.emissive = emissive;
            s.sunAlpha = sunAlpha;
            double airOut = 1;
            if (atmo != null) {
                Atmosphere.Fan fan = airFan(atmo, lens, Lv, px, py, pr, sunAlpha, lens.cos2A / radDev);
                s.atmo = fan != null ? fan.first() : atmo.slice(lz, sunAlpha, lens.cos2A / radDev);   // a pixel's width in b at the limb
                s.fan = fan;
                s.atmoKey = atmo.name; s.lsx = lsx; s.lsy = lsy;
                airOut = lens.screenOfB(1 + s.atmo.topF);
            }
            if (lut != null) {
                s.ringLut = lut; s.ringIn = RING_INNER; s.ringOut = RING_OUTER;
                s.ringMu0 = mu0; s.ringMu = mu; s.ringLit = litSide; s.ringLDotPole = lDotPole;
                s.ringRefShade = refShade; s.ringFill = RING_SHADOW_FILL;
                s.ringPlane = ringPlane; s.ringShadow = ringShadow;
            }
            gpuFrame.gl().sphere(s);
            if (lens.exact) clearFromOverlay(win, lens, radX, radY, airOut);
            else clearFromOverlay(win.cx, win.cy, radX * airOut, radY * airOut);
            if (ringPlane) dimOverlayUnderRings(win, lens, radX, radY, pX, pY, pZ, mu, lut);
            return true;
        }

        // The atmosphere (see Atmosphere), as drawTexturedSphere shades it: its light and its
        // dimming of the cloud deck under it, against the Sun's direction on screen.
        final Atmosphere.Fan airFan = atmo != null ? airFan(atmo, lens, Lv, px, py, pr, sunAlpha, lens.cos2A / rad) : null;
        final Atmosphere.Slice air = airFan != null ? airFan.first() : atmo != null ? atmo.slice(lz, sunAlpha, lens.cos2A / rad) : null;

        // Per-frame tables over the ring map's 256 opacity levels: the line-of-sight opacity,
        // the slab photometry and the sunlight let through to the planet depend only on the
        // opacity and this frame's Sun and view elevations, so each is evaluated once per level
        // instead of once per pixel.
        final int[] losAlpha = new int[256];
        final double[] ringShade = new double[256], sunThrough = new double[256];
        for (int a = 0; a < 256; a++) {
            double tau = ringTau(a);
            losAlpha[a] = (int) Math.round(255 * (1 - Math.exp(-tau / mu)));
            ringShade[a] = refShade * ringReflect(tau, mu0, mu, litSide);
            sunThrough[a] = Math.exp(-ringTau(a) / mu0);
        }

        TexLevel t = texLevel("saturn", rad * lens.nadirGain());
        final int[] tex = t.px(); final int tw = t.w(), th = t.h();
        int[] out = SphereRaster.raster(win.rw, win.rh);
        int stride = SphereRaster.stride();
        final double inner = rad > 0.5 ? (1 - 0.5 / rad) * (1 - 0.5 / rad) : 0;
        final double airR = air != null ? lens.screenOfB(1 + air.topF) : 1;
        final double outer = air != null ? airR * airR : (1 + 0.5 / rad) * (1 + 0.5 / rad);
        final double kEye = lens.k;
        final double ringScale = (lutN - 1) / (RING_OUTER - RING_INNER);

        final double E = viewExposure() * irr;           // all of Saturn's light is sunlight
        final boolean meterOn = metering;
        parallelRows(0, win.rh, win.rw, (y0, y1) -> {
            double sumL = 0, sumL2 = 0, sumL3 = 0;
            final double[] gr = new double[4], sky = new double[4], ts = new double[4], es = new double[4];
            final double[] ray = new double[6], lq = new double[2], ft = new double[4];
            final float[] DEC = LinearLight.DECODE;
            for (int iy = y0; iy < y1; iy++) {
                double y0r = -(win.py(iy) - win.cy) * invRy;
                int rowBase = iy * stride;
                for (int ix = 0; ix < win.rw; ix++) {
                    double x = (win.px(ix) - win.cx) * invRx, y = y0r;
                    if (lens.exact) { lens.local(x, y, lq); x = lq[0]; y = lq[1]; }
                    // Perspective: this pixel's ray from the eye at (0, 0, k) — the surface point it
                    // meets, its impact parameter and the way back to the eye (see Lens.ray).
                    double bP = persp ? lens.ray(x, y, ray) : 0;
                    // --- Sphere: coverage (anti-aliased limb), lit texture, ring shadow ---
                    int sColor = 0, sCov = 0; double zS = 0;
                    double r2 = x * x + y * y;
                    if (air != null && r2 < outer) {
                        // Through the air: the deck's share of the pixel per channel (coverage
                        // times the air's transmittance), the pixel's opacity and the air's light.
                        double b, nx, ny, nz, muv;
                        if (persp) { b = bP; nx = ray[0]; ny = ray[1]; nz = ray[2]; muv = b < 1 ? Math.sqrt(1 - b * b) : 0; }
                        else { b = Math.sqrt(r2); nx = x; ny = y; nz = b < 1 ? Math.sqrt(1.0 - r2) : 0; muv = nz; }
                        if (airFan != null) airAlongRay(airFan, kEye, lx, ly, lz, ray, b, muv, gr, sky, ft);
                        else air.air(b, muv, x * lsx + y * lsy, Math.abs(x * lsy - y * lsx), gr, sky);
                        if (!persp && b > 1) { nx /= b; ny /= b; }
                        // The rings' shadow falls on the gas over the deck as on the deck itself.
                        double shade = ringShadow ? ringShadow(nx, ny, nz, lx, ly, lz, pX, pY, pZ, lDotPole, lut, ringScale, sunThrough) : 1;
                        double R = sky[0] * shade, G = sky[1] * shade, B = sky[2] * shade;
                        if (gr[0] > 0 || gr[1] > 0 || gr[2] > 0) {
                            double lat = SphereRaster.asin(nx * pX + ny * pY + nz * pZ);
                            double lon = SphereRaster.atan2(nx * bX + ny * bY + nz * bZ, nx * aX + ny * aY + nz * aZ);
                            double u = 0.5 + (lon - spin) * INV_2PI; u -= Math.floor(u);
                            int rgb = SphereRaster.bilinear(tex, tw, th, u, 0.5 - lat / Math.PI);
                            double d = nx * lx + ny * ly + nz * lz;
                            air.surface(d, ts, es);
                            double sun = Math.max(d, 0) * shade;
                            R += DEC[(rgb >> 16) & 0xFF] * (sun * ts[0] + es[0] * shade) * gr[0];
                            G += DEC[(rgb >> 8) & 0xFF] * (sun * ts[1] + es[1] * shade) * gr[1];
                            B += DEC[rgb & 0xFF] * (sun * ts[2] + es[2] * shade) * gr[2];
                        }
                        if (meterOn) {
                            double Y = 0.2126 * R + 0.7152 * G + 0.0722 * B;
                            sumL += Y; sumL2 += Y * Y; sumL3 += Y * Y * Y;
                        }
                        int argb = SphereShader.pixel(R * E, G * E, B * E, gr[3]);
                        sCov = argb >>> 24; sColor = argb & 0xFFFFFF;
                        zS = persp ? -Math.sqrt(nx * nx + ny * ny + (nz - kEye) * (nz - kEye)) : nz;   // nearer = larger
                    } else if (r2 < outer) {
                        double nx = x, ny = y, nz;
                        sCov = 255;
                        if (r2 <= inner) nz = Math.sqrt(1.0 - r2);
                        else {
                            double r = Math.sqrt(r2), cov = (1 - r) * rad + 0.5;
                            sCov = cov <= 0 ? 0 : cov >= 1 ? 255 : (int) (cov * 255 + 0.5);
                            if (r > 1) { nx /= r; ny /= r; nz = 0; } else nz = Math.sqrt(1.0 - r2);
                        }
                        if (persp) { nx = ray[0]; ny = ray[1]; nz = ray[2]; }
                        if (sCov > 0) {
                            zS = persp ? -Math.sqrt(nx * nx + ny * ny + (nz - kEye) * (nz - kEye)) : nz;
                            double lat = SphereRaster.asin(nx * pX + ny * pY + nz * pZ);
                            double lon = SphereRaster.atan2(nx * bX + ny * bY + nz * bZ, nx * aX + ny * aY + nz * aZ);
                            double u = 0.5 + (lon - spin) * INV_2PI; u -= Math.floor(u);
                            int rgb = SphereRaster.bilinear(tex, tw, th, u, 0.5 - lat / Math.PI);
                            if (emissive) {
                                sColor = rgb;
                            } else {
                                // Lambert in linear light: Saturn's measured Minnaert k is ≈ 1.
                                double d = nx * lx + ny * ly + nz * lz; if (d < 0) d = 0;
                                double shade = d;
                                if (ringShadow) shade *= ringShadow(nx, ny, nz, lx, ly, lz, pX, pY, pZ, lDotPole, lut, ringScale, sunThrough);
                                if (meterOn) {
                                    double Y = shade * lum(rgb) * sCov / 255.0;
                                    sumL += Y; sumL2 += Y * Y; sumL3 += Y * Y * Y;
                                }
                                sColor = LinearLight.scaleRGB(rgb, shade * E);
                            }
                        }
                    }

                    // --- Ring: where this pixel's ray meets the ring plane ---
                    int rColor = 0, rA = 0; double zR = 0;
                    // Where the ring plane is met: (qx, qy, qz) in planet radii, and its depth (nearer = larger).
                    double qx = x, qy = y, qz = 0; boolean hit = ringPlane;
                    double rmu = mu; boolean rLit = litSide;           // view elevation over the rings, side seen
                    if (ringPlane && persp) {
                        double dn = -(pX * ray[3] + pY * ray[4] + pZ * ray[5]);   // pole · ray direction
                        double tr = Math.abs(dn) > 1e-12 ? -pZ * kEye / dn : -1;
                        hit = tr > 0;
                        if (hit) {
                            qx = -tr * ray[3]; qy = -tr * ray[4]; qz = kEye - tr * ray[5];
                            zR = -tr;
                            rmu = Math.max(1e-3, Math.abs(dn));
                            rLit = lDotPole * -dn > 0;                  // the eye on the Sun's side of the plane
                        }
                    } else if (ringPlane) {
                        zR = -(x * pX + y * pY) / pZ;
                        qz = zR;
                    }
                    if (hit) {
                        double mag2 = qx * qx + qy * qy + qz * qz;
                        double rr = Math.sqrt(mag2);
                        if (rr >= RING_INNER && rr <= RING_OUTER) {
                            // Linear between the profile's samples, so the ringlets stay smooth up close.
                            double f = (rr - RING_INNER) * ringScale;
                            int i0 = (int) f, i1 = Math.min(lutN - 1, i0 + 1);
                            int lc = lerpARGB(lut[i0], lut[i1], f - i0);
                            int a0 = (lc >>> 24) & 0xFF;
                            if (a0 > 0) {
                                // Opacity along the line of sight grows as the rings turn edge-on.
                                double rshade;
                                if (persp) {                            // the view angle varies across the rings
                                    double tau = ringTau(a0);
                                    rA = (int) Math.round(255 * (1 - Math.exp(-tau / rmu)));
                                    rshade = emissive ? 1.0 : refShade * ringReflect(tau, mu0, rmu, rLit);
                                } else {
                                    rA = losAlpha[a0];
                                    rshade = emissive ? 1.0 : ringShade[a0];
                                }
                                if (!emissive) {                        // planet shadow on ring
                                    double bb = qx * lx + qy * ly + qz * lz;
                                    double cc = mag2 - 1.0;
                                    double disc = bb * bb - cc;
                                    // In the planet's shadow: the faint fill it had before linear
                                    // light (0.04 of the display code). The real fill is light
                                    // from Saturn's day side, not modelled yet.
                                    if (disc > 0 && bb < 0) rshade *= RING_SHADOW_FILL;
                                }
                                if (meterOn) {
                                    double Y = rshade * lum(lc) * rA / 255.0;
                                    sumL += Y; sumL2 += Y * Y; sumL3 += Y * Y * Y;
                                }
                                rColor = LinearLight.scaleRGB(lc & 0xFFFFFF, rshade * (emissive ? 1 : E));
                            }
                        }
                    }

                    // --- Composite by depth (the nearer of sphere and ring goes over the other) ---
                    int sPix = sCov > 0 ? (sCov << 24) | sColor : 0;
                    int rPix = rA > 0 ? (rA << 24) | rColor : 0;
                    int outc;
                    if (sPix == 0) outc = rPix;
                    else if (rPix == 0) outc = sPix;
                    else if (zS >= zR) outc = overARGB(sPix, rPix);
                    else outc = overARGB(rPix, sPix);
                    out[rowBase + ix] = outc;
                }
            }
            if (meterOn) addMeter(sumL * irr, sumL2 * irr * irr, sumL3 * irr * irr * irr);
        });

        SphereRaster.blit(g2, win);
        return true;
    }

    /**
     * Dim the GPU frame's overlay under Saturn's rings by their opacity along each pixel's line
     * of sight, as drawing them over it would (see {@link #drawSaturn}): the same ray to the ring
     * plane and the same profile, for just the overlay pixels that hold something.
     */
    private void dimOverlayUnderRings(SphereRaster.Window win, Lens lens, double radX, double radY,
                                      double pX, double pY, double pZ, double mu, int[] lut) {
        GpuFrame f = gpuFrame;
        int[] ov = f.overlayPx();
        int w = f.w();
        int xa = Math.max(0, win.x0), xb = Math.min(w, win.x0 + win.w);
        int ya = Math.max(0, win.y0), yb = Math.min(f.h(), win.y0 + win.h);
        if (xa >= xb || ya >= yb) return;
        final boolean persp = lens.persp();
        final double k = lens.k, ix = 1.0 / radX, iy = 1.0 / radY;
        final int lutN = lut.length;
        final double ringScale = (lutN - 1) / (RING_OUTER - RING_INNER);
        parallelRows(ya, yb, xb - xa, (y0, y1) -> {
            double[] ray = new double[6], lq = new double[2];
            for (int y = y0; y < y1; y++) {
                int row = y * w;
                double ny0 = -(y + 0.5 - win.cy) * iy;
                for (int x = xa; x < xb; x++) {
                    int p = ov[row + x];
                    if (p == 0) continue;
                    double nx = (x + 0.5 - win.cx) * ix, ny = ny0;
                    if (lens.exact) { lens.local(nx, ny, lq); nx = lq[0]; ny = lq[1]; }
                    double qx = nx, qy = ny, qz, rmu = mu;
                    if (persp) {
                        lens.ray(nx, ny, ray);
                        double dn = -(pX * ray[3] + pY * ray[4] + pZ * ray[5]);
                        if (Math.abs(dn) <= 1e-12) continue;
                        double tr = -pZ * k / dn;
                        if (tr <= 0) continue;
                        qx = -tr * ray[3]; qy = -tr * ray[4]; qz = k - tr * ray[5];
                        rmu = Math.max(1e-3, Math.abs(dn));
                    } else {
                        qz = -(nx * pX + ny * pY) / pZ;
                    }
                    double rr = Math.sqrt(qx * qx + qy * qy + qz * qz);
                    if (rr < RING_INNER || rr > RING_OUTER) continue;
                    double fr = (rr - RING_INNER) * ringScale;
                    int i0 = (int) fr, i1 = Math.min(lutN - 1, i0 + 1);
                    int a0 = (lerpARGB(lut[i0], lut[i1], fr - i0) >>> 24) & 0xFF;
                    if (a0 == 0) continue;
                    double ra = 1 - Math.exp(-ringTau(a0) / rmu);
                    int kk = (int) ((1 - ra) * 256);
                    int rb = (((p & 0x00FF00FF) * kk) >>> 8) & 0x00FF00FF;
                    int ag = (((p >>> 8) & 0x00FF00FF) * kk) & 0xFF00FF00;
                    ov[row + x] = ag | rb;
                }
            }
        });
    }

    /**
     * The share of sunlight the rings let through to Saturn's point n (view frame, planet radii)
     * along the Sun's direction l: e^(−τ/μ0) where that ray crosses the ring slab, else 1.
     */
    private static double ringShadow(double nx, double ny, double nz, double lx, double ly, double lz,
                                     double pX, double pY, double pZ, double lDotPole,
                                     int[] lut, double ringScale, double[] sunThrough) {
        double tt = -(nx * pX + ny * pY + nz * pZ) / lDotPole;
        if (tt <= 0) return 1;
        double hx = nx + tt * lx, hy = ny + tt * ly, hz = nz + tt * lz;
        double hr = Math.sqrt(hx * hx + hy * hy + hz * hz);
        if (hr < RING_INNER || hr > RING_OUTER) return 1;
        int a = (lut[(int) ((hr - RING_INNER) * ringScale)] >>> 24) & 0xFF;
        return sunThrough[a];                    // sunlight crossing the ring slab obliquely
    }

    /** Linear-light fill of the rings inside Saturn's shadow: 0.04 of a display code, as before. */
    private static final double RING_SHADOW_FILL = Math.pow(0.04, 2.2);

    /** {@code a + (b − a)·f} per channel (alpha included) of two ARGB colours. */
    private static int lerpARGB(int a, int b, double f) {
        if (a == b || f <= 0) return a;
        int w = (int) (f * 256), iw = 256 - w;
        int ag = ((((a >>> 8) & 0x00FF00FF) * iw + ((b >>> 8) & 0x00FF00FF) * w)) & 0xFF00FF00;
        int rb = ((((a & 0x00FF00FF) * iw + (b & 0x00FF00FF) * w)) >>> 8) & 0x00FF00FF;
        return ag | rb;
    }

    /** Source-over of two non-premultiplied ARGB colours. */
    private static int overARGB(int src, int dst) {
        int sa = src >>> 24;
        if (sa == 255) return src;
        int da = dst >>> 24;
        if (sa == 0) return dst;
        int ia = 255 - sa;
        int oa = sa + (da * ia + 127) / 255;
        if (oa <= 0) return 0;
        int dw = da * ia;                                            // destination weight ×255
        int r = (((src >> 16) & 0xFF) * sa * 255 + ((dst >> 16) & 0xFF) * dw) / (oa * 255);
        int g = (((src >> 8) & 0xFF) * sa * 255 + ((dst >> 8) & 0xFF) * dw) / (oa * 255);
        int b = ((src & 0xFF) * sa * 255 + (dst & 0xFF) * dw) / (oa * 255);
        return (Math.min(255, oa) << 24) | (Math.min(255, r) << 16) | (Math.min(255, g) << 8) | Math.min(255, b);
    }

    /**
     * Get the bounding rectangle of the scale ruler for hit detection.
     */
    private Rectangle getScaleRulerBounds(int canvasHeight) {
        int scaleY = (scaleRulerY < 0) ? (canvasHeight + scaleRulerY) : scaleRulerY;
        int panelWidth = 200;
        int panelHeight = 65;
        return new Rectangle(scaleRulerX - 5, scaleY - 5, panelWidth, panelHeight);
    }

    /**
     * Check if a click is within the scale ruler bounds and start dragging if so.
     */
    private boolean handleScaleRulerClick(int mx, int my, int canvasHeight) {
        Rectangle bounds = getScaleRulerBounds(canvasHeight);
        if (bounds.contains(mx, my)) {
            scaleDragging = true;
            scaleDragOffsetX = mx - scaleRulerX;
            scaleDragOffsetY = my - (scaleRulerY < 0 ? (canvasHeight + scaleRulerY) : scaleRulerY);
            return true;
        }
        return false;
    }

    /**
     * Update scale ruler position during dragging.
     */
    private void updateScaleRulerDrag(int mx, int my) {
        if (!scaleDragging) return;
        scaleRulerX = mx - scaleDragOffsetX;

        // Convert back to relative coordinates if near bottom, absolute if moved away
        scaleRulerY = my - scaleDragOffsetY;
    }

    /**
     * Stop dragging the scale ruler.
     */
    private void stopScaleRulerDrag() {
        scaleDragging = false;
    }

    /**
     * Draw a dynamic scale ruler at the bottom-left, showing distances in AU and light-seconds/minutes/hours.
     * Similar to Google Maps scale. Position is draggable.
     */
    private void drawDynamicScale(Graphics2D g2, int canvasHeight) {
        // Position: calculate Y based on bottom offset or fixed position
        int scaleX = scaleRulerX;
        int scaleY = (scaleRulerY < 0) ? (canvasHeight + scaleRulerY) : scaleRulerY;

        // Determine the scale distance in pixels, choosing a nice round number in a unit
        // appropriate to the current zoom: AU out at planetary scales, kilometres closer in,
        // metres when zoomed onto a surface. A second line always shows the light-travel time
        // across the bar (light-hours down to light-nanoseconds), so "ls" is covered too.
        // In the Earth Explorer the on-screen scale is set by geZoom (globe and tile views share the
        // same ground scale by construction), so the same ruler reads out km/m across the surface.
        double pixelsPerMeter = earthExplorerActive
                ? (Math.min(getWidth(), getHeight()) * 0.5 * geZoom) / RADIUS_M[EARTH_INDEX]
                : METERS_TO_PIXELS * currentZoom;
        double minPixels = 80.0; // Minimum pixels for the scale bar
        double maxPixels = 150.0; // Maximum pixels for the scale bar

        double minMeters = minPixels / pixelsPerMeter;   // shortest physical length the bar may show

        double unitMeters; String unitName;
        if (minMeters >= 0.001 * AU)  { unitMeters = AU;     unitName = "AU"; }
        else if (minMeters >= 1000.0) { unitMeters = 1000.0; unitName = "km"; }
        else                          { unitMeters = 1.0;    unitName = "m";  }

        // Smallest nice 1-2-5 count in that unit whose bar is at least minPixels, then halved
        // as needed so it never exceeds maxPixels.
        double niceCount = findNiceRoundNumber(minMeters / unitMeters);
        double scaleMeters = niceCount * unitMeters;
        double scalePixels = scaleMeters * pixelsPerMeter;
        while (scalePixels > maxPixels && niceCount > 1e-12) {
            niceCount /= 2.0;
            scaleMeters = niceCount * unitMeters;
            scalePixels = scaleMeters * pixelsPerMeter;
        }

        String distanceLabel = formatScaleCount(niceCount, unitName);
        // Second line: light-travel time normally, or the surface coordinates in the explorer.
        String timeLightLabel;
        if (earthExplorerActive) {
            timeLightLabel = String.format("%.4f°%s  %.4f°%s",
                    Math.abs(geLat), geLat >= 0 ? "N" : "S",
                    Math.abs(geLon), geLon >= 0 ? "E" : "W");
        } else {
            timeLightLabel = formatLightTime(scaleMeters);
        }
        String caption = earthExplorerActive
                ? (geZoom > GE_GLOBE_MAX ? (tilesReachable ? "EARTH · ESRI" : "EARTH · OFFLINE") : "EARTH")
                : "SCALE";

        // Modern panel: soft shadow, gradient fill, subtle accent border
        int panelWidth = 200;
        int panelHeight = 65;
        int px = scaleX - 5, py = scaleY - 5;
        g2.setColor(new Color(0, 0, 0, 60));
        g2.fillRoundRect(px + 2, py + 3, panelWidth, panelHeight, 14, 14);
        g2.setPaint(new GradientPaint(px, py, new Color(20, 25, 40, 225),
                px, py + panelHeight, new Color(14, 18, 32, 225)));
        g2.fillRoundRect(px, py, panelWidth, panelHeight, 14, 14);
        g2.setColor(new Color(100, 150, 255, 110));
        g2.setStroke(new BasicStroke(1.2f));
        g2.drawRoundRect(px, py, panelWidth, panelHeight, 14, 14);

        int barY = scaleY + 20;
        int barStartX = scaleX + 12;
        int barEndX = (int) (barStartX + scalePixels);

        Font oldFont = g2.getFont();

        // Small caption
        g2.setFont(oldFont.deriveFont(Font.BOLD, 9f));
        g2.setColor(new Color(120, 150, 200));
        g2.drawString(caption, barStartX, scaleY + 4);

        // Accent scale bar with rounded caps and end ticks
        g2.setColor(new Color(120, 180, 255));
        g2.setStroke(new BasicStroke(2.5f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        g2.drawLine(barStartX, barY, barEndX, barY);
        int tickHeight = 5;
        g2.setStroke(new BasicStroke(2.0f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        g2.drawLine(barStartX, barY - tickHeight, barStartX, barY + tickHeight);
        g2.drawLine(barEndX, barY - tickHeight, barEndX, barY + tickHeight);

        // Distance label above the bar
        g2.setFont(oldFont.deriveFont(Font.BOLD, 11.5f));
        g2.setColor(new Color(232, 240, 255));
        FontMetrics fmB = g2.getFontMetrics();
        int auLabelWidth = fmB.stringWidth(distanceLabel);
        g2.drawString(distanceLabel, barStartX + (int) (scalePixels / 2) - auLabelWidth / 2, barY - 7);

        // Second line below the bar: light-time (centred) or coordinates (left-aligned) in the explorer.
        g2.setFont(oldFont.deriveFont(Font.PLAIN, 10f));
        g2.setColor(new Color(160, 180, 215));
        FontMetrics fmP = g2.getFontMetrics();
        int lightLabelWidth = fmP.stringWidth(timeLightLabel);
        int secondX = earthExplorerActive ? barStartX
                : barStartX + (int) (scalePixels / 2) - lightLabelWidth / 2;
        g2.drawString(timeLightLabel, secondX, barY + 18);

        g2.setFont(oldFont);
    }

    /**
     * Find a nice round number >= target for scale display.
     * Examples: 1, 2, 5, 10, 20, 50, 100, 200, 500, 1000, etc.
     */
    private double findNiceRoundNumber(double target) {
        if (target <= 0) return 1.0;

        double magnitude = Math.pow(10, Math.floor(Math.log10(target)));
        double normalized = target / magnitude;

        double[] roundNumbers = {1, 2, 5, 10};
        for (double num : roundNumbers) {
            if (num >= normalized) {
                return num * magnitude;
            }
        }
        return 10 * magnitude;
    }

    /** Format a scale-bar count with its unit, trimming trailing zeros (e.g. "2 km", "0.5 AU"). */
    private String formatScaleCount(double v, String unit) {
        String num = (v >= 1000.0) ? String.format("%,.0f", v) : trimZeros(String.format("%.4f", v));
        return num + " " + unit;
    }

    private static String trimZeros(String s) {
        if (s.indexOf('.') >= 0) {
            s = s.replaceAll("0+$", "");
            if (s.endsWith(".")) s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    /**
     * Light-travel time across a physical length, in the most readable unit — light-hours out
     * at planetary distances, down through light-seconds to light-nanoseconds when zoomed in
     * onto a surface (1 m of light-travel ≈ 3.3 light-ns).
     */
    /** "43.2 min", "5.3 h", "12 s" for a duration in seconds. */
    static String formatDuration(double s) {
        if (s < 90) return String.format("%.0f s", s);
        if (s < 5400) return String.format("%.1f min", s / 60);
        return String.format("%.2f h", s / 3600);
    }

    private String formatLightTime(double meters) {
        double ls = meters / 299_792_458.0;                     // light-seconds
        if (ls >= 3600.0) return String.format("%.2f light-hours",   ls / 3600.0);
        if (ls >= 60.0)   return String.format("%.2f light-minutes", ls / 60.0);
        if (ls >= 1.0)    return String.format("%.2f light-seconds", ls);
        if (ls >= 1e-3)   return String.format("%.2f light-ms", ls * 1e3);
        if (ls >= 1e-6)   return String.format("%.2f light-µs", ls * 1e6);
        return String.format("%.2f light-ns", ls * 1e9);
    }

    /**
     * Place and draw every label collected during the paint pass so none overlap. Labels are
     * honoured in priority order (Sun/planets &gt; dwarf planets &gt; moons &gt; minor bodies, with the
     * selected body boosted, ties broken by nearer depth): each claims the first of several
     * candidate slots around its body that is on-screen and clear of already-placed labels, and
     * any label that can't find room is dropped. This declutters crowded views instead of letting
     * names pile on top of each other.
     */
    private void drawPendingLabels(Graphics2D g2) {
        if (pendingLabels.isEmpty()) return;
        pendingLabels.sort((a, b) -> {
            if (a.priority != b.priority) return Integer.compare(b.priority, a.priority);
            if (a.depth != b.depth)       return Double.compare(b.depth, a.depth);   // nearer first
            return Double.compare(b.bodyR, a.bodyR);
        });
        // Candidate directions around a body, tried in order (right, left, up, down, diagonals).
        final double[][] dirs = {{1, 0}, {-1, 0}, {0, -1}, {0, 1}, {1, -1}, {-1, -1}, {1, 1}, {-1, 1}};
        final int W = getWidth(), H = getHeight();
        java.util.ArrayList<Rectangle> placed = new java.util.ArrayList<>();
        Font baseFont = g2.getFont();
        for (LabelReq L : pendingLabels) {
            g2.setFont(baseFont.deriveFont(L.bold ? Font.BOLD : Font.PLAIN, L.size));
            FontMetrics fm = g2.getFontMetrics();
            int tw = fm.stringWidth(L.text), th = fm.getHeight();
            double gap = L.bodyR + 6;
            Rectangle chosen = null;
            search:
            for (int ring = 0; ring < 3 && chosen == null; ring++) {
                double off = gap + ring * (th + 5);
                for (double[] d : dirs) {
                    double ax = L.ax + d[0] * off, ay = L.ay + d[1] * off;
                    int lx = (d[0] > 0) ? (int) ax : (d[0] < 0) ? (int) (ax - tw) : (int) (ax - tw / 2.0);
                    int top = (int) (ay - th / 2.0);
                    Rectangle box = new Rectangle(lx, top, tw, th);
                    if (box.x < 3 || box.y < 3 || box.x + box.width > W - 3 || box.y + box.height > H - 3)
                        continue;
                    boolean clear = true;
                    for (Rectangle r : placed) if (r.intersects(box)) { clear = false; break; }
                    if (clear) { chosen = box; break search; }
                }
            }
            if (chosen == null) continue;   // no room — drop this label
            placed.add(chosen);
            int baseline = chosen.y + fm.getAscent();
            g2.setColor(new Color(0, 0, 0, 170));
            g2.drawString(L.text, chosen.x + 1, baseline + 1);
            g2.setColor(L.color);
            g2.drawString(L.text, chosen.x, baseline);
        }
        g2.setFont(baseFont);
    }

    /** Re-calculates targetZoom according to the current zoomMode */
    private void updateAutoZoomTarget() {
        if (cameraFocusIndex < 0 || followingMoon) return;

        int i = cameraFocusIndex;
        int screen = Math.min(getWidth(), getHeight());
        // Zoom cap high enough that even the smallest bodies (dwarf planets,
        // Mercury) fill the frame; the divisor scales with the body's true size.
        final double MAX_ZOOM = 3.0e6;

        double maxRadius;

        if (zoomMode == 0) {                         // 0 = Planet fills the view
            maxRadius = RADIUS_M[i];                 // planet diameter ~55 % of the smaller side
            targetZoom = zoomForDisc(maxRadius, screen * 0.275);
            targetZoom = Math.max(5.0, Math.min(targetZoom, MAX_ZOOM));

        } else if (zoomMode == 1) {                  // 1 = Planet + its moons
            double desired = screen * 0.8;           // fit the moon system in the frame
            maxRadius = RADIUS_M[i] * 3.0;           // fall back to a few planet radii if no moons
            for (int m = 0; m < MOON_A_M[i].length; m++) {
                double moonDist = MOON_A_M[i][m] * 1.2;
                if (moonDist > maxRadius) maxRadius = moonDist;
            }
            targetZoom = desired / (maxRadius * METERS_TO_PIXELS * 2);
            targetZoom = Math.max(5.0, Math.min(targetZoom, MAX_ZOOM));

        } else {                                     // 2 = Manual – keep current
            targetZoom = currentZoom;
            autoZoomEnabled = false;
        }
    }

    /**
     * Toggles the visibility of the menu bar, search bar, and sidebar.
     * Called when user presses the 'H' key.
     */
    private void toggleMenuBarVisibility() {
        if (parentFrame == null) return;

        menuBarVisible = !menuBarVisible;
        uiPanelsVisible = !uiPanelsVisible;

        // Toggle menu bar
        JMenuBar menuBar = parentFrame.getJMenuBar();
        if (menuBar != null) {
            menuBar.setVisible(menuBarVisible);
        }

        // Toggle search bar
        if (searchBarPanel != null) {
            searchBarPanel.setVisible(uiPanelsVisible);
        }

        // Toggle sidebar
        if (sidebarPanel != null) {
            sidebarPanel.setVisible(uiPanelsVisible);
        }

        // Revalidate to update layout
        parentFrame.revalidate();
        parentFrame.repaint();
    }

    /* ==============================
       Time slider ↔ timescale helpers & UI sync
       ============================== */
    /** Slider -> timeScale mapping: slider value is exponent*100, timeScale = 10^(val/100) */
    double sliderValueToTimeScale(int sliderVal) {
        int clamped = Math.max(TIME_SLIDER_MIN, Math.min(sliderVal, TIME_SLIDER_MAX));
        double fraction = (clamped - TIME_SLIDER_MIN) / (double)(TIME_SLIDER_MAX - TIME_SLIDER_MIN);
        double ts = TIME_SCALE_MIN + fraction * (TIME_SCALE_MAX - TIME_SCALE_MIN);
        return Math.max(TIME_SCALE_MIN, Math.min(ts, TIME_SCALE_MAX));
    }

    int timeScaleToSliderValue(double ts) {
        double clamped = Math.max(TIME_SCALE_MIN, Math.min(ts, TIME_SCALE_MAX));
        double fraction = (clamped - TIME_SCALE_MIN) / (TIME_SCALE_MAX - TIME_SCALE_MIN);
        return (int)Math.round(TIME_SLIDER_MIN + fraction * (TIME_SLIDER_MAX - TIME_SLIDER_MIN));
    }

    private void updateSliderFromTimeScale() {
        if (timeScaleSlider == null) return;
        suppressTimeSliderEvents = true;
        try {
            int val = timeScaleToSliderValue(timeScale);
            timeScaleSlider.setValue(val);
        } finally {
            suppressTimeSliderEvents = false;
        }
    }

    void updateTimeScaleLabel() {
        if (timeScaleLabel != null) {
            String prefix = simulationPaused ? "Paused" : "Time";
            timeScaleLabel.setText(prefix + " " + formatTimeScale(timeScale));
        }
        updateTimeFieldsFromScale();
    }

    /** Index of the largest unit in {@link #TS_UNIT_SECONDS} whose value is still >= 1 (matches formatTimeScale). */
    static int bestTimeUnitIndex(double ts) {
        if (!Double.isFinite(ts) || ts <= 0) return 0;
        int idx = 0;
        for (int i = 0; i < TS_UNIT_SECONDS.length; i++) {
            if (ts >= TS_UNIT_SECONDS[i]) idx = i;
        }
        return idx;
    }

    /** Reflect the current timeScale into the editable number field + unit combo, without firing their listeners. */
    private void updateTimeFieldsFromScale() {
        if (timeScaleValueField == null || timeScaleUnitCombo == null) return;
        suppressTimeFieldEvents = true;
        try {
            int idx = timeScaleUnitCombo.getSelectedIndex();
            if (idx < 0) idx = bestTimeUnitIndex(timeScale);   // no user choice yet: pick a readable unit
            double value = timeScale / TS_UNIT_SECONDS[idx];
            double abs = Math.abs(value);
            String fmt = abs < 1 ? "%.4f" : abs < 10 ? "%.3f" : abs < 1000 ? "%.2f" : "%.1f";
            timeScaleUnitCombo.setSelectedIndex(idx);
            timeScaleValueField.setText(String.format(fmt, value));
        } finally {
            suppressTimeFieldEvents = false;
        }
    }

    /** Apply the user-typed number against the selected unit, clamping to the allowed range. */
    void applyTimeFieldInput() {
        if (timeScaleValueField == null || timeScaleUnitCombo == null) return;
        int idx = timeScaleUnitCombo.getSelectedIndex();
        if (idx < 0) idx = 0;
        double value;
        try {
            value = Double.parseDouble(timeScaleValueField.getText().trim());
        } catch (NumberFormatException ex) {
            updateTimeFieldsFromScale();   // unreadable entry: snap back to the current scale
            return;
        }
        setTimeScaleAndSync(value * TS_UNIT_SECONDS[idx]);
    }

    /**
     * Formats the timeScale (in seconds per real second) into a human-friendly
     * unit: s/s, min/s, hr/s, day/s, week/s, month/s, yr/s depending on magnitude.
     */
    private String formatTimeScale(double ts) {
        if (!Double.isFinite(ts)) ts = 0;
        final double MINUTE = 60.0;
        final double HOUR = 3600.0;
        final double WEEK = 7 * DAY;
        final double MONTH = 30 * DAY;
        // Choose the most suitable unit
        String unit;
        double value;
        if (ts < MINUTE) { // seconds per second
            unit = "s/s";
            value = ts;
        } else if (ts < HOUR) { // minutes per second
            unit = "min/s";
            value = ts / MINUTE;
        } else if (ts < DAY) { // hours per second
            unit = "hr/s";
            value = ts / HOUR;
        } else if (ts < WEEK) { // days per second
            unit = "day/s";
            value = ts / DAY;
        } else if (ts < MONTH) { // weeks per second
            unit = "week/s";
            value = ts / WEEK;
        } else if (ts < YEAR) { // months per second (approx 30 days)
            unit = "month/s";
            value = ts / MONTH;
        } else { // years per second
            unit = "yr/s";
            value = ts / YEAR;
        }
        // Use 3 decimals for small values, 2 for medium, 1 for large
        String fmt;
        double abs = Math.abs(value);
        if (abs < 1) fmt = "%.3f"; else if (abs < 10) fmt = "%.2f"; else fmt = "%.1f";
        return String.format(fmt + " %s", value, unit);
    }

    void setTimeScaleAndSync(double newScale) {
        timeScale = Math.max(TIME_SCALE_MIN, Math.min(newScale, TIME_SCALE_MAX));
        updateSliderFromTimeScale();
        updateTimeScaleLabel();
    }

    /**
     * Gets the orbit color for a given planet based on its body type.
     */
    private Color getOrbitColor(int planetIndex) {
        if (planetIndex < 0 || planetIndex >= BODY_TYPE.length) {
            return new Color(100, 100, 100, 100);
        }
        String type = BODY_TYPE[planetIndex];
        return ORBIT_COLORS_BY_TYPE.getOrDefault(type, new Color(100, 100, 100, 100));
    }

    @Override
    public void actionPerformed(ActionEvent ev) {
        long now = System.nanoTime();
        double dtReal = (now - lastNanos) / 1e9;  // Real delta time (seconds)
        lastNanos = now;
        advanceFrame(dtReal);
    }

    /**
     * One simulation frame of {@code dtReal} real seconds (also driven directly for head-less renders).
     *
     * <p>The frame pipeline, in order:
     * <ol>
     *   <li>Input has already been handled by the Swing listeners on this same thread.</li>
     *   <li>Clock: sim time advances by {@code dtReal × timeScale} (not at all when paused).</li>
     *   <li>Physics: the bodies' states for the new instant ({@link #updateEphemeris}), skipped when
     *       nothing they depend on changed. The N-body integration itself runs on its own fixed
     *       0.5-day step ({@link NBodyEphemeris}) and each frame interpolates between steps, so the
     *       physics never depends on the frame rate.</li>
     *   <li>Camera and animation: following, auto-zoom, lessons, missions (real time).</li>
     *   <li>Render: requested only if the picture can have changed ({@link #frameNeedsPaint}).
     *       Painting culls what is off screen, draws the cached sky, then the bodies (each shaded
     *       only over its visible device pixels, at a texture level matched to its size), then
     *       labels and panels.</li>
     * </ol>
     */
    void advanceFrame(double dtReal) {
        nextMeterFrame();                                       // what is painted after this tick is a new frame
        if (cinema != null) { cinemaFrame(dtReal); return; }   // the script has the clock and the camera
        if (shot != null) {                                     // a shot in place: likewise, while it plays
            shotFrame(dtReal);
            if (lessonStudio != null) lessonStudio.tick(dtReal);
            repaint();
            return;
        }

        // When paused, sim time (and thus orbits + spin) freezes; the camera and
        // UI animations still use real time below so they stay responsive. A glide moves
        // the clock itself, paused or not.
        double dtSim = simulationPaused ? 0.0 : dtReal * timeScale;
        if (!Double.isNaN(glideTarget)) dtSim = glideStep(dtReal);
        simTimeSec += dtSim;

        // Every body's state for the new sim time: integrated planets / minor bodies, the
        // theory-driven moons, and the Sun's barycentric offset (see updateEphemeris). Skipped
        // when nothing it depends on has changed since the last update (a paused clock).
        long ek = ephemerisKey();
        if (ek != lastEphemerisKey) {
            updateEphemeris();
            lastEphemerisKey = ek;
        }

        /* ----- CAMERA & AUTO-ZOOM ----- */
        // A playing mission steers the camera onto its spacecraft (and paces the clock).
        missionPlayer.tick(dtReal);
        boolean missionCam = missionPlayer.controlsCamera();
        if (missionCam) {
            cameraIsApproaching = moonCameraIsApproaching = false;
        } else if (followingMoon && cameraFocusIndex >= 0 && cameraFocusMoon >= 0) {
            /* ---------- MOON FOLLOWING ---------- */
            int p = cameraFocusIndex, m = cameraFocusMoon;
            double[] rel = moonRelPos(p, m);   // lunar theory for Earth's Moon, satellite theory otherwise
            // Use barycentric coordinates for camera target
            double targetX = planetX[p] + sunBarycenterX + rel[0];
            double targetY = planetY[p] + sunBarycenterY + rel[1];

            double dx = targetX - moonCamX;
            double dy = targetY - moonCamY;
            double dist = Math.hypot(dx, dy);

            if (moonCameraIsApproaching) {
                if (dist <= ARRIVAL_THRESHOLD) {
                    moonCamX = targetX; moonCamY = targetY;
                    moonCameraIsApproaching = false;
                } else {
                    double speed = 12.0;
                    double lerp = 1 - Math.exp(-speed * dtReal);
                    moonCamX += dx * lerp;
                    moonCamY += dy * lerp;
                }
            } else {
                moonCamX = targetX; moonCamY = targetY;
            }
            camX = moonCamX; camY = moonCamY;

            /* moon auto-zoom (unchanged) */
            if (autoZoomEnabled) {
                double moonRadius = MOON_RADIUS_M[p][m];
                int screen = Math.min(getWidth(), getHeight());
                targetZoom = zoomForDisc(moonRadius, screen * 0.2);   // the moon's diameter 40 % of the view
                targetZoom = Math.max(50.0, Math.min(targetZoom, FREE_MAX_ZOOM));
            }

        } else if (followingPlanet && cameraFocusIndex >= 0) {
            /* ---------- PLANET FOLLOWING ---------- */
            // Use barycentric coordinates for camera target
            double targetX = planetX[cameraFocusIndex] + sunBarycenterX;
            double targetY = planetY[cameraFocusIndex] + sunBarycenterY;
            double dx = targetX - camX;
            double dy = targetY - camY;
            double dist = Math.hypot(dx, dy);

            if (cameraIsApproaching) {
                if (dist <= ARRIVAL_THRESHOLD) {
                    camX = targetX; camY = targetY;
                    cameraIsApproaching = false;
                } else {
                    double speed = 12.0;
                    double lerp = 1 - Math.exp(-speed * dtReal);
                    camX += dx * lerp;
                    camY += dy * lerp;
                }
            } else {
                camX = targetX; camY = targetY;
            }

            /* ---------- AUTO-ZOOM (Planet / Orbit / Manual) ---------- */
            if (autoZoomEnabled) {
                updateAutoZoomTarget();               // <-- NEW CALL
            }

        } else if (lessonActive() && lessonAimGoal != null) {
            /* ---------- LESSON FRAMING ---------- */
            if (lessonSteer) steerLessonCamera(dtReal);
            else if (lessonAimBody != null) {          // the user has the view: keep riding along
                double[] b = lessonBodyWorld(lessonAimBody);
                camX = b[0] + lessonCamOffX;
                camY = b[1] + lessonCamOffY;
            }
            moonCamX = camX; moonCamY = camY;
            cameraIsApproaching = moonCameraIsApproaching = false;
        } else {
            /* ---------- NO FOLLOW – return to Sun ---------- */
            double speed = 8.0;
            double lerp = 1 - Math.exp(-speed * dtReal);
            camX *= (1 - lerp);
            camY *= (1 - lerp);
            moonCamX = camX; moonCamY = camY;

            targetZoom = 1.0;
            cameraIsApproaching = moonCameraIsApproaching = false;
            autoZoomEnabled = false;                 // auto-zoom off when not following
        }

        // Keep the followed body vertically centred under an oblique (tilted) view, so its
        // out-of-plane height doesn't push it off-screen when zoomed in.
        if (missionCam) {
            // camZ was set on the spacecraft by the mission player.
        } else if (followingMoon && cameraFocusIndex >= 0 && cameraFocusMoon >= 0) {
            camZ = planetZ[cameraFocusIndex] + moonRelPos(cameraFocusIndex, cameraFocusMoon)[2];
        } else if (followingPlanet && cameraFocusIndex >= 0) {
            camZ = planetZ[cameraFocusIndex];
        } else if (lessonActive() && lessonAimGoal != null) {
            camZ = (lessonAimBody != null ? lessonBodyWorld(lessonAimBody)[2] : 0) + lessonCamOffZ;
        } else {
            camZ = 0;
        }
        if (lessonActive() && skyViewActive && lessonSkyTrack != null) driveLessonSky();
        if (lessonActive() && skyViewActive && lessonSkyGoal != null && lessonSteer) steerLessonSky(dtReal);

        /* ----- SMOOTH ZOOM INTERPOLATION ----- */
        // Auto-framing glides in log scale: a flight from the whole system to one planet is a
        // steady approach, not a lurch most of the way in the first frame.
        if (autoZoomEnabled && Double.isNaN(zoomGoal) && targetZoom > 0 && currentZoom > 0) {
            double lerp = 1 - Math.exp(-ZOOM_SPEED * dtReal);
            currentZoom *= Math.exp(Math.log(targetZoom / currentZoom) * lerp);
        }
        easeCamera(dtReal);
        if (earthExplorerActive) {
            double lerp = 1 - Math.exp(-ZOOM_SPEED * dtReal);
            geZoom *= Math.exp(Math.log(geTargetZoom / geZoom) * lerp);   // a steady descent, in log scale
            if (Math.abs(geTargetZoom - geZoom) < geTargetZoom * 1e-4) geZoom = geTargetZoom;  // settle → cache hits
            if (geTransition < 1.0) {                       // fly-in fade of the atmosphere + HUD
                geTransition = Math.min(1.0, geTransition + dtReal / 0.45);
            }
        }

        if (lessonStudio != null) lessonStudio.tick(dtReal);
        easeExposure(dtReal, dtSim);
        easeLens(dtReal);

        if (frameNeedsPaint()) repaint();
    }

    /*
     * Idle frames. With the clock paused and nothing moving, every frame would paint exactly the
     * same picture, so the animation timer skips those paints: no CPU, GPU or fan for a still
     * scene. A frame is painted whenever the clock runs; a lesson, the sky view, the Earth
     * explorer or a mission is up; the camera, zoom, view angle, selection or window changed;
     * or there was mouse or keyboard input anywhere in the app in the last 1.5 s (which covers
     * every menu, button and toggle). Explicit repaint() calls (a texture or map tile arriving)
     * are never skipped, and even a still scene repaints twice a second as a safety net.
     */
    private static volatile long lastInputNanos = System.nanoTime();
    private long lastPaintNanos, lastPaintSig;
    private static final long INPUT_GRACE_NS = 1_500_000_000L, IDLE_REPAINT_NS = 500_000_000L;

    /** Record app-wide input, so the idle-frame check repaints while the user is doing anything. */
    private static void watchInput() {
        try {
            Toolkit.getDefaultToolkit().addAWTEventListener(_ -> lastInputNanos = System.nanoTime(),
                    AWTEvent.MOUSE_EVENT_MASK | AWTEvent.MOUSE_MOTION_EVENT_MASK | AWTEvent.MOUSE_WHEEL_EVENT_MASK
                            | AWTEvent.KEY_EVENT_MASK | AWTEvent.WINDOW_EVENT_MASK | AWTEvent.COMPONENT_EVENT_MASK);
        } catch (Throwable ignored) { }   // no listener: lastInputNanos never advances, and idle frames still repaint at 2 Hz
    }

    /** True if this tick should paint (see above). */
    private boolean frameNeedsPaint() {
        long now = System.nanoTime();
        long sig = sceneSignature();
        boolean live = !simulationPaused || lessonActive() || skyViewActive || earthExplorerActive
                || missionPlayer.isActive() || now - lastInputNanos < INPUT_GRACE_NS;
        if (live || sig != lastPaintSig || now - lastPaintNanos > IDLE_REPAINT_NS) {
            lastPaintSig = sig;
            lastPaintNanos = now;
            return true;
        }
        return false;
    }

    /** A hash of what the 3-D view is drawn from (the clock, the camera, the view and the selection). */
    private long sceneSignature() {
        long h = 17;
        double[] d = { simTimeSec, camX, camY, camZ, currentZoom, viewYawRad, viewPitchRad, timeScale };
        for (double v : d) h = h * 31 + Double.doubleToLongBits(v);
        int[] k = { getWidth(), getHeight(), selectedPlanet, selectedMoon, cameraFocusIndex, cameraFocusMoon,
                followingPlanet ? 1 : 0, followingMoon ? 1 : 0, apparentPositions ? 1 : 0, gpuSpheres ? 1 : 0 };
        for (int v : k) h = h * 31 + v;
        return h;
    }

    /**
     * False only when moon {@code m}'s whole orbit ring is certainly off screen, so its points
     * (a satellite-theory solve each) need not be computed. The ring lies inside a sphere about
     * the planet of twice the moon's apoapsis; that sphere's screen footprint is bounded using
     * the largest perspective scale any point of it can have. Anything near or behind the eye
     * is always drawn.
     */
    private boolean moonRingMayShow(int i, int m, double worldX, double worldY, double worldZ) {
        double r = 2.0 * MOON_A_M[i][m] * (1.0 + moonEcc(i, m));
        double camDist = cameraDistanceMeters();
        double zc = viewDepth(worldX, worldY, worldZ);
        if (camDist - (zc + r) < camDist * 0.01) return true;          // the sphere reaches near the eye
        // Screen offset of a point = (view-plane offset) × (perspective scale at its depth). Over
        // the sphere the offset spans centre ± r and the scale spans [far, near] scale, so the
        // footprint lies within the products at those four corners.
        double sC = perspScale(zc), sNear = perspScale(zc + r), sFar = perspScale(zc - r);
        double w2 = getWidth() / 2.0, h2 = getHeight() / 2.0, mgn = 8;
        double xc = (projX(worldX, worldY, worldZ) - w2) / sC, yc = (projY(worldX, worldY, worldZ) - h2) / sC;
        double xlo = Math.min((xc - r) * sNear, (xc - r) * sFar), xhi = Math.max((xc + r) * sNear, (xc + r) * sFar);
        double ylo = Math.min((yc - r) * sNear, (yc - r) * sFar), yhi = Math.max((yc + r) * sNear, (yc + r) * sFar);
        return !(xhi < -w2 - mgn || xlo > w2 + mgn || yhi < -h2 - mgn || ylo > h2 + mgn);
    }

    /**
     * True when a sphere of radius {@code r} at {@code (mx, my, mz)} lies wholly inside the
     * outline of a sphere of radius {@code R} at {@code (px, py, pz)} as seen from the eye:
     * the angle between their centres is less than the near sphere's angular radius less the
     * far one's. Says nothing of which is nearer; the caller checks that.
     */
    private boolean hiddenBehind(double px, double py, double pz, double R, double mx, double my, double mz, double r) {
        double d = cameraDistanceMeters();
        double ex = camX + viewSinY * viewSinP * d, ey = camY + viewCosY * viewSinP * d, ez = camZ + viewCosP * d;
        double ax = px - ex, ay = py - ey, az = pz - ez, bx = mx - ex, by = my - ey, bz = mz - ez;
        double da = Math.sqrt(ax * ax + ay * ay + az * az), db = Math.sqrt(bx * bx + by * by + bz * bz);
        if (da <= R || db <= r) return false;
        double cx = ay * bz - az * by, cy = az * bx - ax * bz, cz = ax * by - ay * bx;
        double sep = Math.atan2(Math.sqrt(cx * cx + cy * cy + cz * cz), ax * bx + ay * by + az * bz);
        return sep < Math.asin(R / da) - Math.asin(r / db);
    }

    /**
     * Draw the moons of planet {@code i} (planet centre at world (worldX, worldY, worldZ), drawn at
     * (px, py) with radius pr). Called even when the planet itself is behind the camera, so that a
     * view from beside a moon (with its planet behind the eye) still shows the moon. {@code side}
     * picks the moons: −1 those beyond the planet's centre (drawn before it, so its disc and air
     * cover them), +1 the nearer ones (drawn after it), 0 all.
     */
    private void drawMoonBodies(Graphics2D g2, int i, double worldX, double worldY, double worldZ,
                                double px, double py, double pr, double sunAngR, boolean planetOnScreen, int side) {
        double planetDepth0 = viewDepth(worldX, worldY, worldZ);
        for (int m = 0; m < MOON_A_M[i].length; m++) {
            // Solve moon position (3-D, including its own orbital inclination)
            double[] rel = moonRelPos(i, m);
            double rx = rel[0], ry = rel[1], rz = rel[2];
            // Moon position relative to planet's barycentric position
            double moonWorldX = planetX[i] + sunBarycenterX + rx;
            double moonWorldY = planetY[i] + sunBarycenterY + ry;
            double moonWorldZ = planetZ[i] + rz;   // planet height + moon out-of-plane
            if (!inFront(moonWorldX, moonWorldY, moonWorldZ)) continue;   // moon behind the camera
            if (side != 0 && (viewDepth(moonWorldX, moonWorldY, moonWorldZ) < planetDepth0) != (side < 0)) continue;   // the other pass

            double mpx = projX(moonWorldX, moonWorldY, moonWorldZ);
            double mpy = projY(moonWorldX, moonWorldY, moonWorldZ);
            double mr = discRadiusPx(MOON_RADIUS_M[i][m], moonWorldX, moonWorldY, moonWorldZ);   // its true outline under perspective
            double[] mL = viewLight(moonWorldX, moonWorldY, moonWorldZ);   // exact view-frame Sun direction

            // A moon on the far side of the planet whose whole disc lies inside the planet's,
            // as seen from the eye, is hidden behind it: skip it rather than drawing it on top.
            // Tested by angles at the eye, not by circles on screen: far off the axis a near
            // planet's outline is no circle about its projected centre (low orbit, say, with
            // the planet's centre far outside the picture).
            double moonDepth = viewDepth(moonWorldX, moonWorldY, moonWorldZ);
            double planetDepth = viewDepth(worldX, worldY, worldZ);
            if (planetOnScreen && moonDepth < planetDepth
                    && hiddenBehind(worldX, worldY, worldZ, RADIUS_M[i], moonWorldX, moonWorldY, moonWorldZ, MOON_RADIUS_M[i][m])) {
                continue;
            }

            // Ray-traced lit sphere for every moon: a real surface map when one exists
            // (Luna), otherwise a flat-colour sphere pushed through the SAME shader, so
            // untextured moons still get a correct 3-D terminator and true ray-traced
            // eclipse shadows (fully black in the parent planet's umbra) rather than the
            // old flat half-black gradient.
            String moonKey = MOON_NAMES[i][m].toLowerCase();
            boolean moonDrawn = false;
            if (mr > 2) {
                boolean titan = i == 5 && m == 0;   // the one moon with a thick (hazy) atmosphere
                String key = hasTexture(moonKey) ? moonKey : ensureFlatTexture(titan ? TITAN_FLAT_RGB : MOON_FLAT_RGB);
                Atmosphere mAtmo = showAtmosphere && shadingEnabled ? Atmosphere.forMoon(i, m) : null;
                // Parent planet occludes the Sun -> shadow falls on the moon
                // (a lunar eclipse when the moon crosses the planet's shadow).
                // Occluder = the planet, at offset -rel from the moon, in the view frame,
                // scaled to moon-radius units.
                double ratio = MOON_SIZE_RATIO[i][m];
                double invMr = 1.0 / (RADIUS_M[i] * ratio);
                double[] mOcc = null;
                UmbraLight.Table umbra = null;
                boolean earthsMoon = i == EARTH_INDEX;
                if (showEclipses && shadingEnabled) {
                    double[] pv = worldToView(-rx, -ry, -rz);   // planet relative to the moon, view frame
                    // Earth's air passes light above UmbraLight.H_TOP_KM straight through: below
                    // that it bends it into the shadow (added as umbra light), so the plain shadow
                    // is cast by Earth that much larger.
                    double orad = (1.0 / ratio) * (earthsMoon ? 1 + UmbraLight.H_TOP_KM / UmbraLight.R_KM : 1);
                    double ocx = pv[0] * invMr, ocy = pv[1] * invMr, ocz = pv[2] * invMr;
                    double al = ocx * mL[0] + ocy * mL[1] + ocz * mL[2];
                    double pp = ocx * ocx + ocy * ocy + ocz * ocz - al * al;
                    double reach = orad + 1 + al * Math.tan(sunAngR);   // the penumbra's outer edge
                    if (al > 0 && pp <= reach * reach) {               // the moon is in the shadow
                        mOcc = new double[]{ocx, ocy, ocz, orad};
                        if (earthsMoon) umbra = UmbraLight.earth(al * RADIUS_M[i] * ratio / 1000.0, sunAngR);
                    }
                }
                nextUmbra = umbra; nextUmbraScale = ratio;
                nextIrr = irradianceAt(moonWorldX, moonWorldY, moonWorldZ);
                nextGain = moonGain(i, m);
                boolean luna = i == EARTH_INDEX && m == 0;
                moonDrawn = drawTexturedSphere(g2, key, mpx, mpy, mr,
                        luna ? lunaPole() : obliquityPole(MOON_OBLIQUITY_DEG),
                        luna ? lunaSpin(moonWorldX, moonWorldY, moonWorldZ) : spinAngle(MOON_ROTATION_H),
                        !shadingEnabled, mL[0], mL[1], mL[2],
                        mOcc, mOcc != null ? 1 : 0, sunAngR, mAtmo,
                        !titan, shadingEnabled ? planetshine(i, rx, ry, rz) : null);
            }
            if (!moonDrawn && skyCamera && shadingEnabled && mr > 0) {   // photographed: a point of its true light
                boolean titan = i == 5 && m == 0;
                drawPointBody(g2, hasTexture(moonKey) ? moonKey : ensureFlatTexture(titan ? TITAN_FLAT_RGB : MOON_FLAT_RGB),
                        mpx, mpy, mr, mL[0], mL[1], mL[2], !titan,
                        irradianceAt(moonWorldX, moonWorldY, moonWorldZ) * moonGain(i, m));
                moonDrawn = true;
            }
            if (!moonDrawn) {   // sub-pixel moon: a simple dot
                g2.setColor(Color.LIGHT_GRAY);
                g2.fill(new Ellipse2D.Double(mpx - mr, mpy - mr, 2*mr, 2*mr));
            }

            g2.setColor(Color.WHITE);
            if (!(cinematicFrame || shot != null) || showLabels) g2.drawString(MOON_NAMES[i][m], (int)(mpx + mr + 4), (int)(mpy - mr - 2));

            if (followingPlanet && selectedMoon == m) {
                g2.setColor(Color.YELLOW);
                g2.draw(new Ellipse2D.Double(mpx - mr - 3, mpy - mr - 3, 2*mr + 6, 2*mr + 6));
            }
        }
    }

    /**
     * Light that planet {@code i} reflects onto a moon at {@code (rx, ry, rz)} from its centre
     * (world axes, metres): {view-frame unit direction to the planet, linear irradiance in
     * r, g, b as a fraction of the sunlight's}, or null when negligible. The planet is treated
     * as a Lambert sphere of its geometric albedo p seen at phase angle α from the moon, so the
     * irradiance is p·(R/D)²·Φ(α) (exact for a sphere at normal incidence), coloured by the
     * planet's mean surface colour. Jupiter lights Io's night side at about 1.5% of sunlight;
     * earthshine on the Moon is about 10⁻⁴, far below what one exposure for the day side shows.
     */
    private double[] planetshine(int i, double rx, double ry, double rz) {
        double d2 = rx * rx + ry * ry + rz * rz, R = RADIUS_M[i];
        if (GEOM_ALBEDO[i] <= 0 || d2 <= R * R) return null;
        double d = Math.sqrt(d2);
        double sx = -planetX[i], sy = -planetY[i], sz = -planetZ[i];   // planet → Sun
        double sn = Math.sqrt(sx * sx + sy * sy + sz * sz);
        if (sn < 1e-9) return null;
        double cosA = (rx * sx + ry * sy + rz * sz) / (d * sn);
        double alpha = Math.acos(Math.max(-1, Math.min(1, cosA)));     // phase of the planet seen from the moon
        double e = GEOM_ALBEDO[i] * (R * R / d2) * LinearLight.lambertPhase(alpha);
        if (e < 1e-6) return null;
        double[] hue = planetHue(i);
        double[] v = worldToView(-rx / d, -ry / d, -rz / d);
        return new double[]{v[0], v[1], v[2], e * hue[0], e * hue[1], e * hue[2]};
    }

    private final Map<Integer, double[]> planetHues = new HashMap<>();

    /**
     * Planet {@code i}'s mean colour in linear light, scaled to unit luminance (Rec. 709
     * weights): its map's average, or its flat colour when it has no map.
     */
    private double[] planetHue(int i) {
        double[] h = planetHues.get(i);
        if (h != null) return h;
        String key = NAMES[i].toLowerCase();
        double r = 0, g = 0, b = 0; int n = 0;
        int[] px = hasTexture(key) && loadTexture(key) ? texPixels.get(key) : null;
        if (px != null) {
            float[] dec = LinearLight.DECODE;
            for (int k = 0; k < px.length; k += 61) {
                int c = px[k];
                r += dec[(c >> 16) & 0xFF]; g += dec[(c >> 8) & 0xFF]; b += dec[c & 0xFF]; n++;
            }
        } else {
            int c = COLORS[i].getRGB();
            r = LinearLight.DECODE[(c >> 16) & 0xFF]; g = LinearLight.DECODE[(c >> 8) & 0xFF]; b = LinearLight.DECODE[c & 0xFF]; n = 1;
        }
        double lum = (0.2126 * r + 0.7152 * g + 0.0722 * b) / n;
        h = lum > 1e-9 ? new double[]{r / n / lum, g / n / lum, b / n / lum} : new double[]{1, 1, 1};
        planetHues.put(i, h);
        return h;
    }

    /**
     * Position of moon {@code m} of planet {@code i} relative to the planet's centre, in world
     * axes (metres) — the real 3-D position, including the moon's tilt to the ecliptic (so
     * shadows land at real latitudes and eclipses happen only near a node). Earth's Moon comes
     * from the ELP/MPP02 lunar theory, every other moon from {@link SatelliteEphemeris}.
     */
    private double[] moonRelPos(int i, int m) {
        // Asked for several times per moon per frame (eclipse occluders, the body, the camera);
        // the theory is evaluated once per moon per sim instant. Callers get their own copy.
        double t = bodyTime(i);
        if (moonMemo == null) {
            moonMemo = new double[MOON_A_M.length][][];
            moonMemoT = new double[MOON_A_M.length][];
            for (int p = 0; p < MOON_A_M.length; p++) {
                moonMemo[p] = new double[MOON_A_M[p].length][];
                moonMemoT[p] = new double[MOON_A_M[p].length];
            }
        }
        double[] v = moonMemo[i][m];
        if (v == null || moonMemoT[i][m] != t) {
            v = moonOffsetWorld(i, m, t);
            moonMemo[i][m] = v; moonMemoT[i][m] = t;
        }
        return v.clone();
    }
    private double[][][] moonMemo;
    private double[][] moonMemoT;

    /** {@link #moonRelPos} at an arbitrary sim time (used to trace the orbit ring). */
    private double[] moonOffsetWorld(int i, int m, double timeSec) {
        if (i == EARTH_INDEX && m == 0) return earthMoonOffsetWorld(timeSec);
        double[] k = SatelliteEphemeris.positionKm(i, m, Astro.ttSeconds(timeSec));
        return eclToWorld(k[0] * 1000.0, k[1] * 1000.0, k[2] * 1000.0);
    }

    /** Mean orbital eccentricity of moon {@code m} of planet {@code i}. */
    private static double moonEcc(int i, int m) {
        return (i == EARTH_INDEX && m == 0) ? 0.0549 : SatelliteEphemeris.eccentricity(i, m);
    }

    /**
     * Earth-Moon offset in the sim's world convention ({@code {ye, -xe, ze}}, metres) at the
     * given sim time, from the geocentric ELP ephemeris. Added to Earth's world position to
     * place the Moon body, its orbit ring and its eclipse shadow.
     */
    private double[] earthMoonOffsetWorld(double timeSec) {
        double[] s = MoonEphemeris.geocentric(timeSec);
        double lam = s[0], bet = s[1], dm = s[2];
        double cb = Math.cos(bet);
        double xe = dm * cb * Math.cos(lam);   // ecliptic-J2000: x -> vernal equinox
        double ye = dm * cb * Math.sin(lam);
        double ze = dm * Math.sin(bet);
        return new double[]{ ye, -xe, ze };    // world = {ye, -xe, ze}, matching keplerXYZ
    }

    /**
     * Geocentric ecliptic-J2000 position of the Moon (AU) at elapsed sim time, as
     * {@code {x, y, z}} toward the vernal equinox / ecliptic north — the frame JPL Horizons
     * reports geocentric vectors in. Static and pure, for the accuracy tests.
     */
    static double[] moonGeocentricEclipticAU(double simTimeSec) {
        return MoonEphemeris.geocentricEclipticAU(simTimeSec);
    }

    /** Compute system barycenter and set sunBarycenterX/Y accordingly. */
    void computeBarycenter() {
        // Heliocentric frame (default): Sun fixed at the origin, no reflex wobble, so
        // planets sit rock-steady on their orbit rings at any time-acceleration.
        if (!barycentricFrame) {
            sunBarycenterX = 0.0;
            sunBarycenterY = 0.0;
            return;
        }
        // The Sun's real offset from the Solar-System barycentre, from the integrated system.
        sunBarycenterX = sunBaryWX;
        sunBarycenterY = sunBaryWY;
    }

    /**
     * Stage and jump to a real Earth eclipse: pauses the sim, positions the Moon, and
     * frames Earth (solar) or the Moon (lunar). Live-app counterpart of the headless shots.
     */
    /**
     * Advance the sim clock to the next real Earth eclipse of the requested kind (the Moon is
     * on its true ephemeris, so eclipses land on their actual calendar dates — no faking).
     */
    private void jumpToEclipse(boolean solar) {
        double t = nextEarthEclipse(solar, simTimeSec, +1);
        if (!Double.isNaN(t)) goToDate(java.time.LocalDateTime.ofInstant(
                J2000_INSTANT.plusSeconds((long) t), java.time.ZoneOffset.UTC));
    }

    void showEclipse(boolean solar) {
        simulationPaused = true;
        jumpToEclipse(solar);
        updateTimeScaleLabel();
        autoZoomEnabled = false;
        cameraIsApproaching = moonCameraIsApproaching = false;
        int screen = Math.max(1, Math.min(getWidth(), getHeight()));
        if (solar) {
            followingPlanet = true; followingMoon = false;
            cameraFocusIndex = 2; cameraFocusMoon = -1;
            selectedPlanet = 2; selectedMoon = -1;
            camX = planetX[2] + sunBarycenterX;
            camY = planetY[2] + sunBarycenterY;
            currentZoom = zoomForDisc(RADIUS_M[2], 0.42 * screen);
        } else {
            followingPlanet = true; followingMoon = true;
            cameraFocusIndex = 2; cameraFocusMoon = 0;
            selectedPlanet = 2; selectedMoon = 0;
            double[] rel = moonRelPos(2, 0);
            moonCamX = planetX[2] + sunBarycenterX + rel[0];
            moonCamY = planetY[2] + sunBarycenterY + rel[1];
            camX = moonCamX; camY = moonCamY;
            currentZoom = zoomForDisc(MOON_RADIUS_M[2][0], 0.30 * screen);
        }
        targetZoom = currentZoom;
        repaint();
    }

    /** Sun's geocentric ecliptic-J2000 longitude (radians) at sim time {@code t}. */
    private static double sunGeoLon(double t) {
        double[] e = planetEclipticAU(EARTH_INDEX, t);        // Earth heliocentric ecliptic
        return wrapAngle(Math.atan2(e[1], e[0]) + Math.PI);   // Sun is 180° opposite
    }

    /** Signed Moon-Sun ecliptic longitude difference in [-π,π]; 0 at new moon, ±π at full. */
    private static double syzygyPhase(double t, boolean solar) {
        double d = MoonEphemeris.geocentric(t)[0] - sunGeoLon(t) - (solar ? 0.0 : Math.PI);
        return wrapAngle(d);
    }

    /**
     * Sim time (s from J2000) of the next real Earth eclipse of the requested kind, scanning
     * from {@code fromSec} in direction {@code dir} (+1 forward). A solar eclipse is a new moon
     * and a lunar eclipse a full moon occurring while the Moon is close enough to a node for
     * its shadow cone to reach (|latitude| under the ecliptic-limit thresholds below). Returns
     * {@code NaN} if none is found within a few years.
     */
    static double nextEarthEclipse(boolean solar, double fromSec, int dir) {
        // A solar eclipse (somewhere on Earth) is possible for |β| up to ~1.58° at conjunction;
        // any lunar eclipse (incl. penumbral) up to ~1.55° at opposition. Use limits just inside
        // those so every real event is caught without spurious near-misses.
        double latLimit = Math.toRadians(solar ? 1.50 : 1.45);
        double step = 6.0 * 3600.0 * Math.signum(dir == 0 ? 1 : dir);
        double t0 = fromSec + step;                 // start just off the current instant
        double p0 = syzygyPhase(t0, solar);
        long maxSteps = (long) Math.ceil((5.0 * 365.25 * DAY) / Math.abs(step));
        for (long k = 1; k <= maxSteps; k++) {
            double t1 = fromSec + (k + 1) * step;
            double p1 = syzygyPhase(t1, solar);
            // Syzygy = phase crosses zero; ignore the ±π wrap discontinuity.
            boolean cross = (p0 <= 0 && p1 > 0) || (p0 >= 0 && p1 < 0);
            if (cross && Math.abs(p1 - p0) < Math.PI) {
                double tS = refineSyzygy(Math.min(t0, t1), Math.max(t0, t1), solar);
                if (Math.abs(MoonEphemeris.geocentric(tS)[1]) < latLimit) return tS;
            }
            t0 = t1; p0 = p1;
        }
        return Double.NaN;
    }

    /** Bisection root of {@link #syzygyPhase} between two straddling times. */
    private static double refineSyzygy(double ta, double tb, boolean solar) {
        double pa = syzygyPhase(ta, solar);
        for (int it = 0; it < 40; it++) {
            double tm = 0.5 * (ta + tb);
            double pm = syzygyPhase(tm, solar);
            if (pa <= 0 && pm >= 0 || pa >= 0 && pm <= 0) { tb = tm; } else { ta = tm; pa = pm; }
            if (tb - ta < 1.0) break;
        }
        return 0.5 * (ta + tb);
    }

    /** Wrap an angle (radians) to [-π, π]. */
    private static double wrapAngle(double a) {
        a %= 2 * Math.PI;
        if (a > Math.PI) a -= 2 * Math.PI;
        if (a < -Math.PI) a += 2 * Math.PI;
        return a;
    }


    /**
     * Custom checkbox menu item that doesn't close the menu
     */
    static class StayOpenCheckBoxMenuItem extends JCheckBoxMenuItem {

        public StayOpenCheckBoxMenuItem(String text, boolean selected) {
            super(text, selected);
        }

        @Override
        protected void processMouseEvent(MouseEvent evt) {
            if (evt.getID() == MouseEvent.MOUSE_RELEASED) {
                // Capture current menu path BEFORE the default click closes menus.
                final MenuSelectionManager msm = MenuSelectionManager.defaultManager();
                final MenuElement[] oldPath = msm.getSelectedPath();

                // Let Swing do the normal toggle + ActionListener firing order.
                super.doClick(0);

                // Re-apply the previous selection path on the next tick to keep the menu open.
                SwingUtilities.invokeLater(() -> {
                    if (oldPath != null && oldPath.length > 0) {
                        msm.setSelectedPath(oldPath);
                    }
                });

                evt.consume();
            } else {
                super.processMouseEvent(evt);
            }
        }

        /** The accelerator is only shown: the key itself goes through {@link #handleGlobalKey}. */
        @Override
        protected boolean processKeyBinding(KeyStroke ks, KeyEvent e, int condition, boolean pressed) {
            return condition != WHEN_IN_FOCUSED_WINDOW && super.processKeyBinding(ks, e, condition, pressed);
        }
    }

    /**
     * Menu item whose accelerator is only shown, not bound. The plain-letter keys belong to
     * {@link #handleGlobalKey}, which gives them other meanings in the sky view, the Earth
     * Explorer and lessons; a real binding would also fire while typing in the search box.
     */
    static class KeyHintMenuItem extends JMenuItem {
        KeyHintMenuItem(String text, int keyCode) {
            super(text);
            setAccelerator(KeyStroke.getKeyStroke(keyCode, 0));
        }

        @Override
        protected boolean processKeyBinding(KeyStroke ks, KeyEvent e, int condition, boolean pressed) {
            return condition != WHEN_IN_FOCUSED_WINDOW && super.processKeyBinding(ks, e, condition, pressed);
        }
    }

    /**
     * Custom radio button menu item that doesn't close the menu
     */
    static class StayOpenRadioButtonMenuItem extends JRadioButtonMenuItem {
        public StayOpenRadioButtonMenuItem(String text, boolean selected) {
            super(text, selected);
        }

        @Override
        protected void processMouseEvent(MouseEvent evt) {
            if (evt.getID() == MouseEvent.MOUSE_RELEASED) {
                // Capture current menu path BEFORE the default click closes menus.
                final MenuSelectionManager msm = MenuSelectionManager.defaultManager();
                final MenuElement[] oldPath = msm.getSelectedPath();

                // Let Swing do the normal toggle + ActionListener firing order.
                super.doClick(0);

                // Re-apply the previous selection path on the next tick to keep the menu open.
                SwingUtilities.invokeLater(() -> {
                    if (oldPath != null && oldPath.length > 0) {
                        msm.setSelectedPath(oldPath);
                    }
                });

                evt.consume();
            } else {
                super.processMouseEvent(evt);
            }
        }
    }

    /* ==============================
       MAIN
       ============================== */
    /* ==============================
       HEADLESS SCREENSHOTS  (-Dsss.shot=<dir>)
       ============================== */
    /**
     * Renders a fixed set of showcase frames to PNG files off-screen (no window),
     * so rendering changes can be verified without a live display. Triggered by the
     * {@code sss.shot} system property. Run from the project root so
     * {@code assets/textures/*} resolve.
     */
    private void renderHeadlessShots(String dir) {
        final int W = 1600, H = 1000;
        try { new File(dir).mkdirs(); } catch (Exception ignored) { }
        setSize(W, H);
        shadingEnabled = true; showAtmosphere = true; showEclipses = true;
        showRings = true; showLabels = false;
        computeBarycenter();

        // A) Earth: blue limb glow + day/night terminator.
        focusPlanetHeadless(2, W, H, 0.60);
        writeShot(dir + "/shot_earth_atmo.png", W, H);

        // B) Solar eclipse: jump to the next real solar eclipse; Moon's umbra falls on Earth.
        jumpToEclipse(true);
        focusPlanetHeadless(2, W, H, 0.85);
        writeShot(dir + "/shot_solar_eclipse.png", W, H);


        // C) Lunar eclipse: jump to the next real lunar eclipse; Moon in Earth's shadow cone.
        jumpToEclipse(false);
        focusMoonHeadless(2, 0, W, H, 0.45);
        writeShot(dir + "/shot_lunar_eclipse.png", W, H);

        // D) Venus: thick, high sulphuric haze (strong halo).
        focusPlanetHeadless(1, W, H, 0.55);
        writeShot(dir + "/shot_venus_atmo.png", W, H);

        // E) Saturn: verify the halo coexists with the ring raytrace.
        focusPlanetHeadless(5, W, H, 0.45);
        writeShot(dir + "/shot_saturn.png", W, H);

        // F) Earth night side: spin so city-rich longitudes fall into shadow, to
        //    showcase the emissive night lights + clouds over the terminator.
        goToSimTime(9.0 * 3600.0);
        focusPlanetHeadless(2, W, H, 0.70);
        writeShot(dir + "/shot_earth_night.png", W, H);
        goToSimTime(0.0);

        // G) Mars: shows off the GPU normal-map hook (real surface relief near the
        //    terminator). Only visibly different when the GPU path is on AND a
        //    mars_normal map exists; identical to the CPU look otherwise.
        focusPlanetHeadless(3, W, H, 0.70);
        writeShot(dir + "/shot_mars_relief.png", W, H);

        // H) Inner system, tilted ~32° off top-down: orbit planes fan apart by their real
        //    inclinations and each planet sits above/below the ecliptic by its current phase.
        showLabels = true; showPlanetOrbits = true;
        focusSystemHeadless(3.3 * AU, W, H, 0.45);
        setViewPitch(Math.toRadians(32));
        writeShot(dir + "/shot_tilt_inner.png", W, H);

        // I) Wide view to Pluto (incl 17.1°, ecc 0.25), tilted ~35°: its orbit rides well out
        //    of the ecliptic and crosses Neptune's — the clearest showcase of genuine tilt.
        focusSystemHeadless(42.0 * AU, W, H, 0.45);
        setViewPitch(Math.toRadians(35));
        writeShot(dir + "/shot_tilt_pluto.png", W, H);
        setViewPitch(0.0);
        showLabels = false;

        // J–N) Sky from Earth: the planetarium on real dates.
        renderSkyShot(dir + "/shot_sky_eclipse_dallas.png", W, H, "Dallas, USA", 32.7767, -96.7970,
                java.time.LocalDateTime.of(2024, 4, 8, 18, 41), "Sun", 2.0);            // total solar eclipse
        renderSkyShot(dir + "/shot_sky_orion_greenwich.png", W, H, "Greenwich, UK", 51.4779, -0.0015,
                java.time.LocalDateTime.of(2025, 1, 20, 21, 0), null, 110);             // winter evening, looking south
        renderSkyShot(dir + "/shot_sky_jupiter_moons.png", W, H, "Greenwich, UK", 51.4779, -0.0015,
                java.time.LocalDateTime.of(2025, 1, 20, 21, 0), "Jupiter", 0.18);       // Galilean moons
        renderSkyShot(dir + "/shot_sky_moon.png", W, H, "Greenwich, UK", 51.4779, -0.0015,
                java.time.LocalDateTime.of(2025, 3, 3, 19, 0), "Moon", 1.2);            // waxing crescent
        renderSkyShot(dir + "/shot_sky_twilight.png", W, H, "Greenwich, UK", 51.4779, -0.0015,
                java.time.LocalDateTime.of(2025, 3, 3, 18, 20), null, 120);             // just after sunset, looking west
        skyViewActive = false;

        // O–P) The 2024 total solar eclipse on the Earth Explorer globe: the path of totality
        //      and its limits, the partial-phase limits, and the shadow in the lighting.
        double t2024 = java.time.LocalDateTime.of(2024, 4, 8, 18, 17).toEpochSecond(java.time.ZoneOffset.UTC)
                - J2000_INSTANT.getEpochSecond();
        showSolarEclipseOnGlobe(t2024);
        goToSimTime(java.time.LocalDateTime.of(2024, 4, 8, 18, 41).toEpochSecond(java.time.ZoneOffset.UTC)
                - J2000_INSTANT.getEpochSecond());
        geTransition = 1.0;
        geLat = 30; geLon = -95; geZoom = geTargetZoom = 1.15;
        writeShot(dir + "/shot_eclipse_globe.png", W, H);
        geLat = 32.78; geLon = -96.80; geZoom = geTargetZoom = 4.5;
        writeShot(dir + "/shot_eclipse_texas.png", W, H);
        earthExplorerActive = false;

        // Q–S) Atmospheres at the angles where scattering shows: Venus near inferior conjunction
        //      (its haze lit from behind rings the night side), Earth back-lit, and a close-up of
        //      Earth's limb (the surface under the haze at grazing angles).
        goToSimTime(0.0);
        focusPlanetHeadless(1, W, H, 0.55);
        aimPhaseHeadless(1, 172);
        writeShot(dir + "/shot_venus_crescent.png", W, H);
        focusPlanetHeadless(2, W, H, 0.55);
        aimPhaseHeadless(2, 150);
        writeShot(dir + "/shot_earth_backlit.png", W, H);
        focusPlanetHeadless(2, W, H, 6.0);
        aimPhaseHeadless(2, 80);
        {   // turn the camera, from where it is, toward the sunward limb: 93% of Earth's angular radius off its centre
            double cd = cameraDistanceMeters();
            double vx = viewSinY * viewSinP, vy = viewCosY * viewSinP, vz = viewCosP;    // target → eye
            double ex = camX + vx * cd, ey = camY + vy * cd, ez = camZ + vz * cd;
            double[] c = {camX - ex, camY - ey, camZ - ez};
            double D = Math.sqrt(c[0] * c[0] + c[1] * c[1] + c[2] * c[2]);
            for (int k = 0; k < 3; k++) c[k] /= D;
            double[] sv = {sunBarycenterX - camX, sunBarycenterY - camY, -camZ};
            double sc = sv[0] * c[0] + sv[1] * c[1] + sv[2] * c[2];
            double[] q = {sv[0] - sc * c[0], sv[1] - sc * c[1], sv[2] - sc * c[2]};
            double qn = Math.sqrt(q[0] * q[0] + q[1] * q[1] + q[2] * q[2]);
            double b = 0.93 * Math.asin(RADIUS_M[2] / D);
            double[] g = new double[3];
            for (int k = 0; k < 3; k++) g[k] = Math.cos(b) * c[k] + Math.sin(b) * q[k] / qn;
            double[] keep = {camX, camY, camZ, viewYawRad, viewPitchRad};
            setViewPitch(Math.acos(-g[2]));
            setViewYaw(Math.atan2(-g[0], -g[1]));
            camX = ex + g[0] * cd; camY = ey + g[1] * cd; camZ = ez + g[2] * cd;
            writeShot(dir + "/shot_earth_limb_closeup.png", W, H);
            camX = keep[0]; camY = keep[1]; camZ = keep[2];
            setViewYaw(keep[3]); setViewPitch(keep[4]);
        }

        // T–U) Up close through the perspective camera (see Lens): Earth from 1.2 radii up, less
        //      than a hemisphere in view with the horizon curving through the corners, and Saturn
        //      from a few radii out, its rings widening toward the eye.
        focusPlanetHeadless(2, W, H, 1.0);
        aimPhaseHeadless(2, 60);
        currentZoom = zoomForEyeDistance(RADIUS_M[2] * 2.2);
        writeShot(dir + "/shot_earth_close.png", W, H);
        focusPlanetHeadless(5, W, H, 1.0);
        aimPhaseHeadless(5, 35);
        currentZoom = zoomForEyeDistance(RADIUS_M[5] * 3.2);
        writeShot(dir + "/shot_saturn_close.png", W, H);
        setViewPitch(0.0);
        setViewYaw(0.0);
    }

    /**
     * Turn the head-less camera edge-on to the ecliptic and round so that planet {@code i} is seen
     * at phase angle {@code phaseDeg} (0 = full, 180 = the Sun straight behind it).
     */
    private void aimPhaseHeadless(int i, double phaseDeg) {
        setViewPitch(Math.PI / 2);
        double theta = Math.atan2(-planetY[i], -planetX[i]);    // planet → Sun, ecliptic plane
        // Edge-on, the view-frame z of a world direction at angle θ is sin(θ + yaw): the Sun is
        // seen at phase g when that is cos g.
        setViewYaw(Math.asin(Math.cos(Math.toRadians(phaseDeg))) - theta);
    }

    /**
     * Head-less mission frames ({@code -Dsss.missionshot=<dir>[,id,id…]}): each mission at each
     * timeline event, after letting the auto camera and pacing settle for two seconds.
     */
    private void renderMissionShots(String spec) {
        final int W = 1600, H = 1000;
        String[] parts = spec.split(",");
        String dir = parts[0];
        new File(dir).mkdirs();
        setSize(W, H);
        shadingEnabled = true; showLabels = true;
        setViewPitch(Math.toRadians(DEFAULT_VIEW_PITCH_DEG));
        boolean events = Boolean.getBoolean("sss.missionshot.events");
        for (Missions.Mission m : Missions.all()) {
            if (parts.length > 1 && !java.util.Arrays.asList(parts).contains(m.id)) continue;
            missionPlayer.start(m);
            missionPlayer.eventShots = false;              // the event frames as before; the shots below
            if (events) { renderEventShots(m, dir, W, H); missionPlayer.stop(); continue; }
            int k = 0;
            for (Missions.Event e : m.timeline()) {
                double lead = m.kind == Missions.Kind.LUNAR ? 90 : 1.5 * DAY;
                goToSimTime(Math.max(e.sim - lead, m.span()[0] + 1));
                simulationPaused = false;
                for (int f = 0; f < 150; f++) advanceFrame(1.0 / 60);
                writeShot(String.format("%s/%s_%02d.png", dir, m.id, k++), W, H);
            }
            missionPlayer.stop();
        }
    }

    /** Head-less: draw the frame off screen, as the app would each frame, so a metered exposure has its readings. */
    void paintForMeter() {
        if (!metering) return;
        nextMeterFrame();
        int w = Math.max(1, getWidth()), h = Math.max(1, getHeight());
        if (meterScratch == null || meterScratch.getWidth() != w || meterScratch.getHeight() != h)
            meterScratch = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = meterScratch.createGraphics();
        paint(g);
        g.dispose();
    }
    private BufferedImage meterScratch;

    /**
     * Head-less frames of a mission's event shots ({@code -Dsss.missionshot.events=true}): each
     * shot played in place from its start, a frame at every quarter of it, then one 2 s after it
     * hands the view back to the player.
     */
    private void renderEventShots(Missions.Mission m, String dir, int W, int H) {
        for (Missions.Event e : m.timeline()) {
            if (e.shot == null) continue;
            String id = e.title.toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z0-9]+", "-");
            goToSimTime(MissionPlayer.shotStart(e) - 30);
            simulationPaused = false;
            for (int f = 0; f < 60; f++) advanceFrame(1.0 / 30);
            if (!new MissionHost().playShot(e.shot, e.sim, e.title, e.text, () -> { })) { System.err.println("  " + id + ": no shot"); continue; }
            double d = shot.duration();
            int q = 0;
            for (int f = 0; ; f++) {
                double t = f / 30.0;
                if (shot == null || t >= q * d / 4 - 1e-9) {
                    writeShot(String.format("%s/%s_%s_%d.png", dir, m.id, id, q), W, H);
                    if (++q > 4 || shot == null) break;
                }
                advanceFrame(1.0 / 30);
                paintForMeter();
            }
            for (int f = 0; f < 60; f++) { advanceFrame(1.0 / 30); paintForMeter(); }
            writeShot(String.format("%s/%s_%s_after.png", dir, m.id, id), W, H);
        }
    }

    /** One planetarium frame: place, UTC instant, target to centre on (null = due south/west), field of view. */
    private void renderSkyShot(String path, int w, int h, String place, double lat, double lon,
                               java.time.LocalDateTime utc, String target, double fovDeg) {
        goToDate(utc);
        SkyView sv = skyView();
        sv.setLocation(place, lat, lon, false);
        sv.setFov(fovDeg);
        if (target == null || !sv.lookAt(target)) sv.look(path.contains("twilight") ? 270 : 180, 28);
        skyViewActive = true;
        writeShot(path, w, h);
    }

    /** Centre on the Sun and zoom so a half-extent of {@code spanMeters} spans {@code frac} of the view. */
    private void focusSystemHeadless(double spanMeters, int w, int h, double frac) {
        followingPlanet = followingMoon = false;
        selectedPlanet = -1; selectedMoon = -1; showOnlySelected = false;
        camX = sunBarycenterX; camY = sunBarycenterY; camZ = 0;
        currentZoom = (frac * Math.min(w, h)) / (spanMeters * METERS_TO_PIXELS);
    }

    /** Centre the camera on a planet and zoom so its disc spans {@code frac} of the view. */
    private void focusPlanetHeadless(int i, int w, int h, double frac) {
        followingPlanet = followingMoon = false;
        selectedPlanet = -1; selectedMoon = -1; showOnlySelected = false;
        camX = planetX[i] + sunBarycenterX;
        camY = planetY[i] + sunBarycenterY;
        camZ = planetZ[i];                       // centre on the body's height above the ecliptic too
        double targetPr = frac * Math.min(w, h) / 2.0;
        currentZoom = zoomForDisc(RADIUS_M[i], targetPr);   // its outline, under perspective, is targetPr
    }

    /** Centre the camera on a moon and zoom so its disc spans {@code frac} of the view. */
    private void focusMoonHeadless(int i, int m, int w, int h, double frac) {
        followingPlanet = followingMoon = false;
        selectedPlanet = -1; selectedMoon = -1; showOnlySelected = false;
        double[] rel = moonRelPos(i, m);
        camX = planetX[i] + sunBarycenterX + rel[0];
        camY = planetY[i] + sunBarycenterY + rel[1];
        camZ = planetZ[i] + rel[2];
        double moonR = MOON_RADIUS_M[i][m];
        double targetPr = frac * Math.min(w, h) / 2.0;
        currentZoom = zoomForDisc(moonR, targetPr);
    }

    /** Render the current scene to an off-screen PNG. */
    private void writeShot(String path, int w, int h) {
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setColor(Color.BLACK);
        g.fillRect(0, 0, w, h);
        paintComponent(g);
        g.dispose();
        try {
            ImageIO.write(img, "png", new File(path));
            System.out.println("  wrote " + path);
        } catch (Exception e) {
            System.err.println("  failed " + path + ": " + e);
        }
    }

    // ===================== The cinema (scripts played live) =====================

    /** The cinema while it is open (see {@link CinemaMode}), else null. */
    CinemaMode cinema;
    /** Everything the cinema changes, captured when it opens so leaving puts the app back. */
    private Object[] cinemaSaved;
    /** The exposure's metered part (stops) last used, held through a cut until the new scene is metered. */
    private double cinemaAutoEv;
    /** The highlights' ceiling (stops) read from the frame on screen (see Cinematic.AutoExposure#ceiling). */
    private double cinemaCeiling = Double.POSITIVE_INFINITY;
    /** Frames to wait before metering: the light sums of the frame on screen belong to the scene before a cut. */
    private int cinemaMeterSkip, cinemaCuts;
    private CinemaMode.Shot cinemaShot;

    private final CinemaMode.Host cinemaHost = new CinemaMode.Host() {
        @Override public void leave() { leaveCinema(); }
        @Override public double clock() { return simTimeSec; }
        @Override public double ev() { return Math.log(exposure) / Math.log(2); }
        @Override public void repaint() { SolarSystemSimulation.this.repaint(); }
    };

    /** A body a script names that the app doesn't know, or null when it knows them all. */
    private static String unknownBody(Cinematic.Script sc) {
        for (Cinematic.Key k : sc.keys) {
            if (bodyId(k.target) == null) return k.target;
            if (k.from != null && bodyId(k.from) == null) return k.from;
        }
        return null;
    }

    /**
     * Open the cinema on these shots: the app steps out of any lesson, mission, sky or Earth
     * view, hides its panels, and from now on the scripts drive the clock, camera and exposure.
     */
    void enterCinema(java.util.List<CinemaMode.Shot> shots) {
        for (CinemaMode.Shot s : shots) {
            String bad = unknownBody(s.script());
            if (bad != null) {
                JOptionPane.showMessageDialog(this, "The script " + s.script().name + " names '" + bad
                        + "', which isn't a body the app knows.", "Cinema", JOptionPane.WARNING_MESSAGE);
                return;
            }
        }
        if (cinema != null) leaveCinema();
        if (lessonActive()) lessonStudio.exitLesson();
        if (missionPlayer.isActive()) missionPlayer.stop();
        if (earthExplorerActive) exitEarthExplorer();
        if (skyViewActive) exitSkyView();
        cinemaSaved = new Object[]{
            showPlanetOrbits, showLabels, showOnlySelected, shadingEnabled, showAtmosphere, showRings,
            timeScale, simulationPaused, simTimeSec, camX, camY, camZ, currentZoom, targetZoom,
            autoZoomEnabled, followingPlanet, followingMoon, cameraFocusIndex, cameraFocusMoon,
            selectedPlanet, selectedMoon, viewPitchRad, viewYawRad, skyCamera, exposure, focalK};
        cinema = new CinemaMode(cinemaHost, shots);
        cinemaShot = null;
        cinemaAutoEv = 0;
        cinemaCeiling = Double.POSITIVE_INFINITY;
        cinemaMeterSkip = 1;
        followingPlanet = followingMoon = false;
        cameraFocusIndex = cameraFocusMoon = -1;
        selectedPlanet = selectedMoon = -1;
        cameraIsApproaching = moonCameraIsApproaching = false;
        autoZoomEnabled = false; showOnlySelected = false;
        zoomGoal = yawGoal = pitchGoal = Double.NaN;
        spinYawV = spinPitchV = 0;
        draggingView = false;
        shadingEnabled = showAtmosphere = showRings = true;
        simulationPaused = true;                     // the script keeps the clock
        cinematicFrame = true;
        if (sidebarPanel != null) sidebarPanel.setVisible(false);
        if (searchBarPanel != null) searchBarPanel.setVisible(false);
        Container p = getParent();
        if (p != null) { p.revalidate(); p.repaint(); }
        cinemaFrame(0);
        requestFocusInWindow();
    }

    /** Close the cinema and put everything it changed back. */
    void leaveCinema() {
        if (cinema == null) return;
        cinema = null;
        Object[] s = cinemaSaved;
        int k = 0;
        showPlanetOrbits = (Boolean) s[k++]; showLabels = (Boolean) s[k++]; showOnlySelected = (Boolean) s[k++];
        shadingEnabled = (Boolean) s[k++]; showAtmosphere = (Boolean) s[k++]; showRings = (Boolean) s[k++];
        double ts = (Double) s[k++];
        simulationPaused = (Boolean) s[k++];
        goToSimTime((Double) s[k++]);
        setTimeScaleAndSync(ts);
        camX = (Double) s[k++]; camY = (Double) s[k++]; camZ = (Double) s[k++];
        currentZoom = (Double) s[k++]; targetZoom = (Double) s[k++];
        autoZoomEnabled = (Boolean) s[k++];
        followingPlanet = (Boolean) s[k++]; followingMoon = (Boolean) s[k++];
        cameraFocusIndex = (Integer) s[k++]; cameraFocusMoon = (Integer) s[k++];
        selectedPlanet = (Integer) s[k++]; selectedMoon = (Integer) s[k++];
        setViewPitch((Double) s[k++]); setViewYaw((Double) s[k++]);
        skyCamera = (Boolean) s[k++]; exposure = (Double) s[k++]; focalK = (Double) s[k++];
        cinemaSaved = null;
        setViewRoll(0);
        cinematicFrame = false;
        metering = false;
        lensFrameH = 0;
        moonCamX = camX; moonCamY = camY;
        cameraIsApproaching = moonCameraIsApproaching = false;
        updateEphemeris();
        computeBarycenter();
        lastEphemerisKey = ephemerisKey();
        updateTimeScaleLabel();
        if (sidebarPanel != null) sidebarPanel.setVisible(uiPanelsVisible);
        if (searchBarPanel != null) searchBarPanel.setVisible(uiPanelsVisible);
        Container p = getParent();
        if (p != null) { p.revalidate(); p.repaint(); }
        requestFocusInWindow();
        repaint();
    }

    /**
     * One frame of the cinema: the shot time moves on, the exposure adapts to the light of the
     * frame just shown (as the renderer's does from frame to frame), and the clock and camera
     * are set from the script, in the frame the letterbox leaves.
     */
    private void cinemaFrame(double dt) {
        CinemaMode c = cinema;
        c.tick(dt);
        Cinematic.Script sc = c.script();
        if (c.cuts != cinemaCuts) { cinemaCuts = c.cuts; cinemaMeterSkip = 1; }   // a cut or a jump
        if (sc.usesAuto()) {
            if (cinemaMeterSkip > 0) cinemaMeterSkip--;
            else {
                cinemaCeiling = Cinematic.AutoExposure.ceiling(meterSums[1], meterSums[2]);
                double m = Math.min(Cinematic.AutoExposure.metered(meterSums[0], meterSums[1]), cinemaCeiling);
                c.ae.adapt(m, dt, sc.adapt, sc.clockAt(c.t) - sc.clockAt(Math.max(0, c.t - dt)));
                if (!Double.isNaN(c.ae.ev)) cinemaAutoEv = c.ae.ev;
            }
        }
        if (cinemaShot != c.shot()) {                // a new shot: its own settings
            cinemaShot = c.shot();
            showLabels = sc.labels; showPlanetOrbits = sc.orbits;
            skyCamera = sc.skyCamera;
            apertureBlades = sc.apertureBlades; apertureF = sc.apertureF; apertureCurve = sc.apertureCurve;
            metering = sc.usesAuto();
        }
        lensFrameH = c.frame(getWidth(), getHeight())[3];
        poseCinematic(sc, c.t);
        lastEphemerisKey = ephemerisKey();
        double ev = Cinematic.AutoExposure.capped(sc.evAt(c.t) + sc.autoAt(c.t) * cinemaAutoEv, cinemaCeiling, sc.autoAt(c.t));
        exposure = Math.pow(2, ev);
        repaint();
    }

    // ===================== Shots in place, clock glides and a lesson's exposure =====================

    /**
     * A short script played in place inside a lesson (a step's intro) or a mission (a shot of an
     * event), or null. Unlike the cinema it keeps the app as it is — its panels, the lesson's text,
     * the mission's track — and takes only the clock, the camera and the exposure, until it ends
     * or the user takes the view (any key, click, drag or scroll).
     */
    private Cinematic.Script shot;
    private double shotT;
    /** A title card over the shot's opening seconds (a mission event), or null. */
    private String shotTitle, shotSubtitle;
    /** Told true when the shot played to its end, false when the user cut it short. */
    private java.util.function.Consumer<Boolean> shotDone;
    private final Cinematic.AutoExposure shotAe = new Cinematic.AutoExposure();
    private int shotMeterSkip;
    private double shotCeiling = Double.POSITIVE_INFINITY;
    /** The lens the view had before the shot, eased back to after it (see {@link #easeLens}). */
    private double shotFocal0 = FOCAL_K;
    private boolean lensEasing;
    /** The labels and orbits the view had before the shot (a shot shows its script's: none unless it asks). */
    private boolean shotLabels0, shotOrbits0;
    /** Whether the last frame painted was the 3-D view (not the sky or the Earth explorer): its exposure is one to adapt from. */
    private boolean lastPaint3D;

    boolean playingShot() { return shot != null; }

    /** Size (m) a spacecraft is given as a script's body: {@code from apollo8 alt 0 km} is its own window. */
    static final double CRAFT_RADIUS_M = 5;

    /** The playing mission's craft named by its track file ("apollo8"), where it is now, or null. */
    private double[] craftWorld(String name) {
        Missions.Mission m = missionPlayer.active();
        if (m == null) return null;
        for (Missions.Craft c : m.craft)
            if (c.file.equalsIgnoreCase(name)) return missionPlayer.craftWorld(c, simTimeSec);
        return null;
    }

    /** The bodies a shot in place may name: the cinema's, and the playing mission's craft. */
    private final Cinematic.Bodies shotBodies = new Cinematic.Bodies() {
        @Override public double[] position(String name) {
            double[] c = craftWorld(name);
            return c != null ? c : cineBodies.position(name);
        }
        @Override public double radius(String name) { return craftWorld(name) != null ? CRAFT_RADIUS_M : cineBodies.radius(name); }
        @Override public double sunAzimuth(String name) {
            double[] q = position(name);
            return Math.toDegrees(Math.atan2(sunBarycenterY - q[1], sunBarycenterX - q[0]));
        }
    };

    /**
     * Play a script snippet in place, its clock starting now (so {@code date +5m} is five minutes
     * on). The planets it names are shown. {@code done} is told whether it played to the end;
     * false (and nothing played) if the script has a mistake, which is printed.
     */
    boolean playShot(String text, String name, String title, String subtitle, java.util.function.Consumer<Boolean> done) {
        return playShot(text, name, simTimeSec, title, subtitle, done);
    }

    /** {@link #playShot}, with the script's dates counted from {@code start} (sim s). */
    boolean playShot(String text, String name, double start, String title, String subtitle,
                     java.util.function.Consumer<Boolean> done) {
        Cinematic.Script sc;
        try {
            sc = Cinematic.parse(text, name, start);
            for (Cinematic.Key k : sc.keys) {
                if (shotBodies.position(k.target) == null) throw new IllegalArgumentException("no body named '" + k.target + "'");
                if (k.from != null && shotBodies.position(k.from) == null) throw new IllegalArgumentException("no body named '" + k.from + "'");
            }
        } catch (IllegalArgumentException e) {
            System.err.println("Shot " + name + ": " + e.getMessage());
            return false;
        }
        if (shot != null) endShot(false);
        if (cinema != null || earthExplorerActive) return false;
        for (Cinematic.Key k : sc.keys)
            for (String b : new String[]{k.target, k.from}) {
                int[] id = b == null ? null : bodyId(b);
                if (id != null && id[0] >= 0) planetVisible[id[0]] = true;
            }
        glideTarget = Double.NaN;
        shot = sc;
        shotT = 0;
        shotTitle = title;
        shotSubtitle = subtitle;
        shotDone = done;
        if (!lensEasing) shotFocal0 = focalK;
        lensEasing = false;
        // A metered shot starts from the exposure on screen and adapts from there, as an eye would;
        // after the sky view there is nothing to adapt from, and the first reading is taken at once.
        shotAe.ev = lastPaint3D ? viewEv() - sc.evAt(0) : Double.NaN;
        shotLabels0 = showLabels;
        shotOrbits0 = showPlanetOrbits;
        showLabels = sc.labels;
        showPlanetOrbits = sc.orbits;
        shotMeterSkip = 1;
        shotCeiling = Double.POSITIVE_INFINITY;
        metering = sc.usesAuto();
        followingPlanet = followingMoon = false;
        cameraFocusIndex = cameraFocusMoon = -1;
        cameraIsApproaching = moonCameraIsApproaching = false;
        autoZoomEnabled = false;
        zoomGoal = yawGoal = pitchGoal = Double.NaN;
        spinYawV = spinPitchV = 0;
        shotFrame(0);
        return true;
    }

    /** The user took the view: a shot in place stops where it is. */
    void cutShot() { if (shot != null) endShot(false); }

    /** One frame of a shot in place: like the cinema's, without its letterbox. */
    private void shotFrame(double dt) {
        Cinematic.Script sc = shot;
        shotT = Math.min(sc.duration(), shotT + dt);
        if (metering) {
            if (shotMeterSkip > 0) shotMeterSkip--;
            else {
                shotCeiling = Cinematic.AutoExposure.ceiling(meterSums[1], meterSums[2]);
                double m = Math.min(Cinematic.AutoExposure.metered(meterSums[0], meterSums[1]), shotCeiling);
                shotAe.adapt(m, dt, sc.adapt, sc.clockAt(shotT) - sc.clockAt(Math.max(0, shotT - dt)));
            }
        }
        lensFrameH = 0;
        poseCinematic(sc, shotT, shotBodies);
        lastEphemerisKey = ephemerisKey();
        double w = sc.autoAt(shotT);
        autoWeight = w;
        evFixed = sc.evAt(shotT);
        double ev = Cinematic.AutoExposure.capped(evFixed + w * (Double.isNaN(shotAe.ev) ? 0 : shotAe.ev), shotCeiling, w);
        exposure = Math.pow(2, ev);
        if (shotT >= sc.duration()) endShot(true);
    }

    private void endShot(boolean completed) {
        if (shot == null) return;
        shot = null;
        showLabels = shotLabels0;
        showPlanetOrbits = shotOrbits0;
        // From here the view eases back to its own exposure and lens.
        liveAe.ev = shotAe.ev;
        liveCeiling = shotCeiling;
        exposureEasing = true;
        lensEasing = true;
        java.util.function.Consumer<Boolean> d = shotDone;
        shotDone = null;
        shotTitle = shotSubtitle = null;
        if (d != null) d.accept(completed);
        repaint();
    }

    /** The shot's title card and a hint that any input takes the view back. */
    private void paintShotCard(Graphics2D g) {
        if (shot == null) return;
        Graphics2D g2 = (Graphics2D) g.create();
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        int w = getWidth(), h = getHeight();
        double t = shotT, d = shot.duration();
        if (shotTitle != null && t < 5) {
            float a = (float) Math.max(0, Math.min(1, Math.min(t / 0.6 + 0.2, (5 - t) / 1.0)));
            g2.setFont(new Font(LessonStudio.UI_FONT, Font.BOLD, 26));
            g2.setColor(new Color(1f, 1f, 1f, a));
            g2.drawString(shotTitle, 40, h - 92);
            if (shotSubtitle != null) {
                g2.setFont(new Font(LessonStudio.UI_FONT, Font.PLAIN, 15));
                g2.setColor(new Color(0.85f, 0.9f, 1f, 0.9f * a));
                g2.drawString(shotSubtitle, 40, h - 66);
            }
        }
        // A thin progress line and the hint, fading in after the first second.
        float a = (float) Math.max(0, Math.min(1, (t - 0.8) / 0.6)) * 0.75f;
        if (a > 0 && !(lessonStudio != null && lessonStudio.presenting())) {   // a lecture has its own progress
            String hint = "Click or press any key to take the view";
            g2.setFont(new Font(LessonStudio.UI_FONT, Font.PLAIN, 12));
            int tw = g2.getFontMetrics().stringWidth(hint);
            g2.setColor(new Color(0.8f, 0.86f, 0.95f, a));
            g2.drawString(hint, (w - tw) / 2, h - 18);
            g2.setColor(new Color(1f, 1f, 1f, 0.25f * a));
            g2.fillRect((w - 160) / 2, h - 10, 160, 2);
            g2.setColor(new Color(0.55f, 0.78f, 1f, a));
            g2.fillRect((w - 160) / 2, h - 10, (int) Math.round(160 * Math.min(1, t / Math.max(1e-6, d))), 2);
        }
        g2.dispose();
    }

    // ---- Clock glides ----

    /** The instant a glide of the clock is heading for (sim s), or NaN when none is under way. */
    private double glideTarget = Double.NaN;
    private double glideFrom, glideT, glideDur;

    /**
     * Move the clock to {@code target} over {@code seconds} of real time, speeding up and then
     * slowing down (the rate goes as 1 − cos, from rest to rest), so a jump of a month shows the
     * month going by. A jump ({@link #goToSimTime}) ends it; a paused clock glides all the same.
     */
    void glideTo(double target, double seconds) {
        if (!(seconds > 0) || Math.abs(target - simTimeSec) < 1) { goToSimTime(target); return; }
        glideFrom = simTimeSec;
        glideTarget = target;
        glideT = 0;
        glideDur = seconds;
    }

    boolean gliding() { return !Double.isNaN(glideTarget); }

    /** The glide's step (sim seconds) over {@code dt} seconds of real time. */
    private double glideStep(double dt) {
        glideT += dt;
        double u = Math.min(1, glideT / glideDur);
        double f = u - Math.sin(2 * Math.PI * u) / (2 * Math.PI);
        double next = u >= 1 ? glideTarget : glideFrom + (glideTarget - glideFrom) * f;
        if (u >= 1) glideTarget = Double.NaN;
        return next - simTimeSec;
    }

    // ---- The exposure a lesson asks for ----

    /** A lesson step's exposure: fixed stops on top of the view's own adaptation, and how much of it is metered (0 … 1). */
    private double lessonEvGoal, lessonAutoGoal;
    /** The exposure being eased toward that: its fixed part (stops) and metered share; the metered part itself is {@link #liveAe}. */
    private double evFixed, autoWeight;
    private final Cinematic.AutoExposure liveAe = new Cinematic.AutoExposure();
    private double liveCeiling = Double.POSITIVE_INFINITY;
    private int liveMeterSkip;
    /** Set while the exposure is away from the app's own or moving; at rest it is left alone. */
    private boolean exposureEasing;
    /** How fast the view's exposure follows a step's new setting (s): an eye's iris and a camera's dial. */
    static final double EXPOSURE_TAU = 0.6, LIVE_ADAPT_TAU = 0.5;

    /** A lesson's exposure: {@code ev} stops over the view's own, metered in the share {@code auto} (0 … 1). */
    void setLessonExposure(double ev, double auto) {
        auto = Math.max(0, Math.min(1, auto));
        if (ev == lessonEvGoal && auto == lessonAutoGoal) return;
        if (auto > 0 && autoWeight == 0) {
            // The meter starts from the exposure on screen, so the eye adapts from what it sees.
            liveAe.ev = lastPaint3D ? Math.log(Math.max(1e-30, sunAdapt * bodyAdapt)) / Math.log(2) : Double.NaN;
            liveMeterSkip = 1;
            liveCeiling = Double.POSITIVE_INFINITY;
        }
        lessonEvGoal = ev;
        lessonAutoGoal = auto;
        exposureEasing = true;
    }

    /** The exposure of the frame on screen, in stops over the app's own look (0). */
    double viewEv() { return Math.log(viewExposure()) / Math.log(2); }
    /** The stops the frame on screen is exposed over the view's own (its body and Sun adaptation). */
    double restEv() { return viewEv() - Math.log(restExposure) / Math.log(2); }

    /** Ease the exposure toward the lesson's (or back to the app's own, 0 stops, outside one). */
    private void easeExposure(double dt, double dtSim) {
        if (!exposureEasing) return;
        boolean lesson = lessonActive();
        double goalEv = lesson ? lessonEvGoal : 0, goalW = lesson ? lessonAutoGoal : 0;
        double k = -Math.expm1(-dt / EXPOSURE_TAU);
        evFixed += (goalEv - evFixed) * k;
        autoWeight += (goalW - autoWeight) * k;
        if (Math.abs(goalEv - evFixed) < 1e-3) evFixed = goalEv;
        if (Math.abs(goalW - autoWeight) < 1e-3) autoWeight = goalW;
        metering = autoWeight > 0;
        if (metering && !skyViewActive) {
            if (liveMeterSkip > 0) liveMeterSkip--;
            else {
                liveCeiling = Cinematic.AutoExposure.ceiling(meterSums[1], meterSums[2]);
                double m = Math.min(Cinematic.AutoExposure.metered(meterSums[0], meterSums[1]), liveCeiling);
                liveAe.adapt(m, dt, LIVE_ADAPT_TAU, dtSim);
            }
        }
        double ae = Double.isNaN(liveAe.ev) ? 0 : liveAe.ev;
        exposure = Math.pow(2, Cinematic.AutoExposure.capped(evFixed + autoWeight * ae, liveCeiling, autoWeight));
        if (evFixed == 0 && autoWeight == 0 && goalEv == 0 && goalW == 0) {   // back at the app's own: rest
            exposure = 1;
            exposureEasing = false;
            liveAe.ev = Double.NaN;
            liveCeiling = Double.POSITIVE_INFINITY;
        }
    }

    /** After a shot, bring the lens and the picture's roll back to the app's own, gently. */
    private void easeLens(double dt) {
        if (!lensEasing) return;
        double k = -Math.expm1(-dt / 0.35);
        focalK = Math.exp(Math.log(focalK) + Math.log(shotFocal0 / focalK) * k);
        double roll = viewRollRad * (1 - k);
        if (Math.abs(Math.log(shotFocal0 / focalK)) < 1e-4 && Math.abs(roll) < 1e-4) {
            focalK = shotFocal0;
            roll = 0;
            lensEasing = false;
        }
        setViewRoll(roll);
    }

    // ---- Recording a shot from the live view ----

    /** Keys recorded from the live view (script lines), and the shot time of the last. */
    private final java.util.List<String> recordedKeys = new ArrayList<>();
    private double recordedT;
    /** Seconds between recorded keys (edit the script to retime them). */
    static final double RECORD_GAP_S = 5;
    private String notice;
    private long noticeUntil;

    void flashNotice(String text) {
        notice = text;
        noticeUntil = System.nanoTime() + 4_000_000_000L;
        repaint();
    }

    int recordedKeyCount() { return recordedKeys.size(); }

    /**
     * Record the view on screen as the next key of a shot: the body it is centred on, the view's
     * height there, the camera's bearing from that body's Sun direction (so the lighting holds
     * if the date is changed), its tilt, the date, the exposure on screen and the lens.
     */
    void recordCinemaKey() {
        if (cinema != null) return;
        if (skyViewActive || earthExplorerActive) { flashNotice("Keys are recorded from the 3-D view"); return; }
        String target; double r;
        if (followingMoon && cameraFocusIndex >= 0 && cameraFocusMoon >= 0) {
            target = MOON_NAMES[cameraFocusIndex][cameraFocusMoon]; r = MOON_RADIUS_M[cameraFocusIndex][cameraFocusMoon];
        } else if (followingPlanet && cameraFocusIndex >= 0) {
            target = NAMES[cameraFocusIndex]; r = RADIUS_M[cameraFocusIndex];
        } else {                                     // the body nearest the point the view turns about
            target = "Sun"; r = SUN_RADIUS_M;
            double best = Math.hypot(Math.hypot(camX - sunBarycenterX, camY - sunBarycenterY), camZ);
            for (int i = 0; i < NAMES.length; i++) {
                double[] q = cineBodies.position(NAMES[i]);
                double d = Math.hypot(Math.hypot(camX - q[0], camY - q[1]), camZ - q[2]);
                if (d < best) { best = d; target = NAMES[i]; r = RADIUS_M[i]; }
            }
        }
        double h = getHeight();
        double span = h / (currentZoom * METERS_TO_PIXELS);                  // the view's height at the target
        double fov = Math.toDegrees(2 * Math.atan(0.5 * h / skyFocalPx()));  // the lens it is seen through
        double yawDeg = Math.toDegrees(viewYawRad);
        double bearing = target.equals("Sun") ? Double.NaN : 90 - yawDeg - cineBodies.sunAzimuth(target);
        double t = recordedKeys.isEmpty() ? 0 : recordedT + RECORD_GAP_S;
        recordedKeys.add(Cinematic.keyLine(t, target, span, r, bearing, yawDeg, Math.toDegrees(viewPitchRad),
                simTimeSec, Math.log(viewExposure()) / Math.log(2), fov));
        recordedT = t;
        double[] q = cineBodies.position(target);
        boolean off = Math.hypot(Math.hypot(camX - q[0], camY - q[1]), camZ - q[2]) > 0.05 * span;
        flashNotice("Key " + recordedKeys.size() + " at " + Cinematic.num(t, 1) + " s on " + target
                + (off ? " (centred on it)" : "") + " — F7 adds the next, F8 plays the shot");
    }

    /** The recorded keys as a script, or null when there are none. */
    String recordedScript() {
        if (recordedKeys.isEmpty()) return null;
        StringBuilder b = new StringBuilder(Cinematic.header("A shot recorded on " + java.time.LocalDate.now()));
        for (String k : recordedKeys) b.append(k).append('\n');
        return b.toString();
    }

    void clearRecordedKeys() {
        recordedKeys.clear();
        recordedT = 0;
        flashNotice("Recorded keys cleared");
    }

    /** Play the recorded keys in the cinema. */
    void playRecorded() {
        String text = recordedScript();
        if (text == null) { flashNotice("Record a key or two first (F7)"); return; }
        String name = "shot-" + java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
        playScriptText(text, name, null);
    }

    /** Parse and play a script; a mistake in it is shown, not thrown. */
    void playScriptText(String text, String name, File file) {
        try {
            Cinematic.Script sc = Cinematic.parse(text, name);
            enterCinema(java.util.List.of(new CinemaMode.Shot(sc, file, null, null)));
        } catch (IllegalArgumentException e) {
            JOptionPane.showMessageDialog(this, "The script " + name + " has a mistake: " + e.getMessage(),
                    "Cinema", JOptionPane.WARNING_MESSAGE);
        }
    }

    /** Play a script file. */
    void playScriptFile(File f) {
        try {
            playScriptText(java.nio.file.Files.readString(f.toPath()), f.getName().replaceFirst("\\.[^.]*$", ""), f);
        } catch (java.io.IOException e) {
            JOptionPane.showMessageDialog(this, "Could not read " + f + ": " + e.getMessage(), "Cinema", JOptionPane.WARNING_MESSAGE);
        }
    }

    /**
     * Find the coming events (two years from the clock) and play the tour of them (see
     * {@link CinemaTour}). The search runs off the UI thread.
     */
    void playTour() {
        double from = simTimeSec, to = from + 2 * 365.25 * 86400;
        flashNotice("Finding the coming events…");
        new SwingWorker<java.util.List<CinemaMode.Shot>, Void>() {
            @Override protected java.util.List<CinemaMode.Shot> doInBackground() {
                java.util.Set<EventFinder.Kind> kinds = java.util.EnumSet.of(EventFinder.Kind.ECLIPSE, EventFinder.Kind.TRANSIT,
                        EventFinder.Kind.OPPOSITION, EventFinder.Kind.ELONGATION, EventFinder.Kind.CONJUNCTION);
                return CinemaTour.shots(EventFinder.search(from, to, kinds), 8);
            }
            @Override protected void done() {
                try {
                    java.util.List<CinemaMode.Shot> shots = get();
                    if (shots.isEmpty()) flashNotice("No events to show in the next two years");
                    else { notice = null; enterCinema(shots); }
                } catch (Exception e) {
                    flashNotice("The event search failed: " + e.getMessage());
                }
            }
        }.execute();
    }

    /** The notice and a render's progress, over the interactive view. */
    private void drawNotice(Graphics2D g2) {
        String job = CinemaMode.jobStatus();
        boolean show = notice != null && System.nanoTime() < noticeUntil;
        if (!show && job == null) return;
        Font f0 = g2.getFont();
        g2.setFont(f0.deriveFont(Font.BOLD, 13f));
        FontMetrics fm = g2.getFontMetrics();
        int y = 18;
        for (String s : show ? (job != null ? new String[]{notice, job} : new String[]{notice}) : new String[]{job}) {
            int w = fm.stringWidth(s) + 28, x = (getWidth() - w) / 2;
            g2.setColor(new Color(12, 18, 32, 215));
            g2.fillRoundRect(x, y, w, 30, 15, 15);
            g2.setColor(new Color(225, 235, 250));
            g2.drawString(s, x + 14, y + 20);
            y += 36;
        }
        g2.setFont(f0);
        if (show || CinemaMode.jobStatus() != null) repaintSoon();
    }

    /** Keep repainting while a notice fades or a render reports progress. */
    private void repaintSoon() {
        if (noticeTimer == null) {
            noticeTimer = new Timer(250, _ -> repaint());
            noticeTimer.setRepeats(false);
        }
        noticeTimer.restart();
    }
    private Timer noticeTimer;

    // ===================== Cinematic renders =====================

    /**
     * {@code -Dsss.cine=<script>}: render a cinematic script (see {@link Cinematic}) to numbered
     * PNG frames, and to an MP4 if ffmpeg is on the PATH, in {@code -Dsss.cine.out} (default
     * {@code renders/<name>}). {@code -Dsss.cine.every=N} renders only every Nth frame, for a
     * quick look. Returns false if the script can't be read or rendered.
     */
    private static boolean runCinematic(String path) {
        Cinematic.Script sc;
        try {
            String text = java.nio.file.Files.readString(java.nio.file.Path.of(path));
            String base = new File(path).getName().replaceFirst("\\.[^.]*$", "");
            sc = Cinematic.parse(text, base);
        } catch (Exception e) {
            System.err.println("Cinematic script " + path + ": " + e.getMessage());
            return false;
        }
        File out = new File(System.getProperty("sss.cine.out", "renders/" + sc.name));
        int every = Math.max(1, Integer.getInteger("sss.cine.every", 1));
        SolarSystemSimulation sim = new SolarSystemSimulation();
        try {
            return sim.renderCinematic(sc, out, every);
        } catch (RuntimeException e) {
            System.err.println("Cinematic render failed: " + e);
            return false;
        }
    }

    /** Bodies by name for a cinematic script: planets, moons and the Sun, where they stand now. */
    private final Cinematic.Bodies cineBodies = new Cinematic.Bodies() {
        @Override public double[] position(String name) {
            int[] id = bodyId(name);
            if (id == null) return null;
            if (id[0] < 0) return new double[]{sunBarycenterX, sunBarycenterY, 0};
            double x = planetX[id[0]] + sunBarycenterX, y = planetY[id[0]] + sunBarycenterY, z = planetZ[id[0]];
            if (id[1] >= 0) {
                double[] rel = moonRelPos(id[0], id[1]);
                x += rel[0]; y += rel[1]; z += rel[2];
            }
            return new double[]{x, y, z};
        }

        @Override public double sunAzimuth(String name) {
            double[] q = position(name);
            return Math.toDegrees(Math.atan2(sunBarycenterY - q[1], sunBarycenterX - q[0]));
        }

        @Override public double radius(String name) {
            int[] id = bodyId(name);
            if (id == null) return Double.NaN;
            return id[0] < 0 ? SUN_RADIUS_M : id[1] < 0 ? RADIUS_M[id[0]] : MOON_RADIUS_M[id[0]][id[1]];
        }
    };

    /** {planet, moon} indices of a body name (moon −1 for a planet; planet −1 for the Sun), or null. */
    private static int[] bodyId(String name) {
        if (name.equalsIgnoreCase("Sun")) return new int[]{-1, -1};
        for (int i = 0; i < NAMES.length; i++) if (NAMES[i].equalsIgnoreCase(name)) return new int[]{i, -1};
        for (int i = 0; i < MOON_NAMES.length; i++)
            for (int m = 0; m < MOON_NAMES[i].length; m++)
                if (MOON_NAMES[i][m].equalsIgnoreCase(name)) return new int[]{i, m};
        return null;
    }

    /**
     * Set the clock and the camera to shot time {@code t}: the script's eye, direction and lens.
     * The view turns about a point on the line of sight — the target, unless the eye is close to
     * some body's surface, when it is a point no farther than 100 times that distance, so the
     * camera's near limit (a thousandth of the way to that point) stays well short of the ground
     * under a camera looking out from just above it. Where the turning point sits changes nothing
     * else in the picture.
     */
    void poseCinematic(Cinematic.Script sc, double t) { poseCinematic(sc, t, cineBodies); }

    void poseCinematic(Cinematic.Script sc, double t, Cinematic.Bodies bodies) {
        simTimeSec = sc.clockAt(t);
        updateEphemeris();
        computeBarycenter();
        Cinematic.Pose p = sc.poseAt(t, bodies);
        focalK = p.focalK();
        setViewYaw(Math.toRadians(p.yaw));
        setViewPitch(Math.toRadians(p.pitch));
        setViewRoll(Math.toRadians(p.roll));
        double[] eye = p.eye();
        double look = Math.min(p.dist, 100 * nearestSurfaceMeters(eye));
        if (look >= p.dist) {
            camX = p.x; camY = p.y; camZ = p.z;
            int h = lensFrameH > 0 ? lensFrameH : getHeight();
            currentZoom = targetZoom = h / (p.span * METERS_TO_PIXELS);
        } else {
            double vx = viewSinY * viewSinP, vy = viewCosY * viewSinP, vz = viewCosP;   // target → eye
            camX = eye[0] - vx * look; camY = eye[1] - vy * look; camZ = eye[2] - vz * look;
            currentZoom = targetZoom = focalPx() / (METERS_TO_PIXELS * look);
        }
    }

    /** The distance (m) from a world point to the nearest surface of the Sun, a planet or a moon. */
    private double nearestSurfaceMeters(double[] q) {
        double best = Math.hypot(Math.hypot(q[0] - sunBarycenterX, q[1] - sunBarycenterY), q[2]) - SUN_RADIUS_M;
        for (int i = 0; i < NAMES.length; i++) {
            double x = planetX[i] + sunBarycenterX, y = planetY[i] + sunBarycenterY, z = planetZ[i];
            best = Math.min(best, Math.hypot(Math.hypot(q[0] - x, q[1] - y), q[2] - z) - RADIUS_M[i]);
            for (int m = 0; m < MOON_NAMES[i].length; m++) {
                double[] r = moonRelPos(i, m);
                best = Math.min(best, Math.hypot(Math.hypot(q[0] - x - r[0], q[1] - y - r[1]), q[2] - z - r[2]) - MOON_RADIUS_M[i][m]);
            }
        }
        return Math.max(best, 1);
    }

    /**
     * Render {@code sc} into {@code out}: every frame at its exact shot time, drawn at the
     * script's supersampling and averaged over its sub-frames (see {@link Cinematic.Accum}),
     * with the exposure the script asks for — fixed, or metered from the scene and adapted from
     * frame to frame.
     */
    boolean renderCinematic(Cinematic.Script sc, File out, int every) {
        for (Cinematic.Key k : sc.keys)
            if (bodyId(k.target) == null) {
                System.err.println("Cinematic script: no body named '" + k.target + "'");
                return false;
            }
        out.mkdirs();
        int ss = sc.supersample, W = sc.width * ss, H = sc.height * ss;
        setSize(sc.width, sc.height);
        shadingEnabled = true; showAtmosphere = true; showRings = true;
        showLabels = sc.labels; showPlanetOrbits = sc.orbits;
        skyCamera = sc.skyCamera;
        apertureBlades = sc.apertureBlades; apertureF = sc.apertureF; apertureCurve = sc.apertureCurve;
        cinematicFrame = true;
        simulationPaused = true; autoZoomEnabled = false;
        followingPlanet = followingMoon = false; cameraIsApproaching = moonCameraIsApproaching = false;
        selectedPlanet = -1; selectedMoon = -1; showOnlySelected = false;
        cameraFocusIndex = -1; cameraFocusMoon = -1;
        metering = sc.usesAuto();

        BufferedImage img = new BufferedImage(W, H, BufferedImage.TYPE_INT_RGB);
        int[] px = ((DataBufferInt) img.getRaster().getDataBuffer()).getData();
        Cinematic.AutoExposure ae = new Cinematic.AutoExposure();
        double ceiling = Double.POSITIVE_INFINITY;
        int frames = sc.frames();
        System.out.printf("Rendering %s: %d frames of %d x %d at %.0f fps (%d x supersampled, %d sub-frames)%n",
                sc.name, frames, sc.width, sc.height, sc.fps, ss, sc.samples);
        if (metering) {   // the meter reads light before exposure: one look at the opening frame sets it
            poseCinematic(sc, 0);
            paintCinematic(img, ss);
            ceiling = Cinematic.AutoExposure.ceiling(meterSums[1], meterSums[2]);
            ae.adapt(Math.min(Cinematic.AutoExposure.metered(meterSums[0], meterSums[1]), ceiling), 0, 0);
        }
        long t0 = System.nanoTime();
        for (int f = 0; f < frames; f += every) {
            double t = f / sc.fps;
            double auto = sc.autoAt(t);
            double ev0 = sc.evAt(t) + auto * (Double.isNaN(ae.ev) ? 0 : ae.ev), ev;
            Cinematic.Accum acc;
            double sumL, sumL2, sumL3;
            // The highlights' ceiling is read from the frame before; a frame whose own light
            // turns out brighter (the Sun coming back from behind Earth) is shot again under its own.
            for (int pass = 0; ; pass++) {
                ev = Cinematic.AutoExposure.capped(ev0, ceiling, auto);
                exposure = Math.pow(2, ev);
                acc = new Cinematic.Accum(sc.width, sc.height, ss);
                sumL = sumL2 = sumL3 = 0;
                for (double ts : Cinematic.subFrameTimes(sc, f)) {
                    poseCinematic(sc, ts);
                    paintCinematic(img, ss);
                    acc.add(px, W);
                    sumL += meterSums[0]; sumL2 += meterSums[1]; sumL3 += meterSums[2];
                }
                if (!metering) break;
                ceiling = Cinematic.AutoExposure.ceiling(sumL2, sumL3);
                if (pass > 0 || Cinematic.AutoExposure.capped(ev0, ceiling, auto) > ev - 0.1) break;
            }
            if (metering) ae.adapt(Math.min(Cinematic.AutoExposure.metered(sumL, sumL2), ceiling), every / sc.fps, sc.adapt,
                    sc.clockAt(Math.min(sc.duration(), t + every / sc.fps)) - sc.clockAt(t));
            File file = new File(out, String.format("frame_%05d.png", f));
            try { ImageIO.write(acc.image(), "png", file); }
            catch (Exception e) { System.err.println("Could not write " + file + ": " + e); return false; }
            if (f % Math.max(every, (int) Math.round(sc.fps)) == 0 || f + every >= frames)
                System.out.printf("  frame %d / %d  (t = %.2f s, %+.1f EV)%n", f + 1, frames, t, ev);
        }
        System.out.printf("Rendered %d frames in %.1f s into %s%n", (frames + every - 1) / every,
                (System.nanoTime() - t0) / 1e9, out.getPath());
        if (every == 1) encodeVideo(sc, out);
        return true;
    }

    /** Draw the current scene into {@code img} at {@code ss}× the view's size. */
    private void paintCinematic(BufferedImage img, int ss) {
        nextMeterFrame();
        Graphics2D g = img.createGraphics();
        g.setColor(Color.BLACK);
        g.fillRect(0, 0, img.getWidth(), img.getHeight());
        g.scale(ss, ss);
        paintComponent(g);
        g.dispose();
    }

    /** Join the frames into an H.264 MP4 if the script allows it and ffmpeg is on the PATH. */
    private static void encodeVideo(Cinematic.Script sc, File out) {
        if (sc.video.equals("off")) return;
        File mp4 = new File(out, sc.name + ".mp4");
        java.util.List<String> cmd = java.util.List.of("ffmpeg", "-y", "-loglevel", "error",
                "-framerate", String.valueOf(sc.fps), "-i", new File(out, "frame_%05d.png").getPath(),
                "-c:v", "libx264", "-pix_fmt", "yuv420p", "-crf", "16", "-movflags", "+faststart", mp4.getPath());
        try {
            Process pr = new ProcessBuilder(cmd).inheritIO().start();
            if (pr.waitFor() == 0) System.out.println("Video: " + mp4.getPath());
            else System.err.println("ffmpeg failed; the frames are in " + out.getPath());
        } catch (Exception e) {
            if (sc.video.equals("on")) System.err.println("No video: ffmpeg is not on the PATH (" + e.getMessage() + ")");
            else System.out.println("(ffmpeg not found: frames only)");
        }
    }

    /**
     * {@code -Dsss.bench}: time whole frames (the per-frame update, then the paint) in typical
     * views with the clock running at its default rate, so the numbers reflect what the app does
     * while you watch it. The animation timer is not started in this mode, so nothing else moves
     * the clock or the camera mid-measurement.
     */
    private static void runBench() {
        final int W = 1600, H = 1000;
        SolarSystemSimulation p = new SolarSystemSimulation();
        p.setSize(W, H);
        p.computeBarycenter();
        BufferedImage bi = new BufferedImage(W, H, BufferedImage.TYPE_INT_RGB);
        Graphics2D bg = bi.createGraphics();
        record Scene(String label, Runnable setup) { }
        java.util.List<Scene> scenes = new java.util.ArrayList<>();
        double[] fracs = {0.55, 0.85, 1.6, 6.0};   // Earth fits / fills / overfills / close to the ground
        String[] labels = {"Earth fits", "Earth fills", "Earth overfills", "Earth close-up"};
        for (int c = 0; c < fracs.length; c++) {
            double frac = fracs[c];
            scenes.add(new Scene(labels[c], () -> p.benchFollow(2, -1, frac * H / (RADIUS_M[2] * METERS_TO_PIXELS))));
        }
        scenes.add(new Scene("Moon fills", () -> p.benchFollow(2, 0, 0.85 * H / (MOON_RADIUS_M[2][0] * METERS_TO_PIXELS))));
        scenes.add(new Scene("Jupiter system", () -> p.benchFollow(4, -1, 0.04 * H / (RADIUS_M[4] * METERS_TO_PIXELS))));
        scenes.add(new Scene("Saturn fills", () -> p.benchFollow(5, -1, 0.35 * H / (RADIUS_M[5] * METERS_TO_PIXELS))));
        scenes.add(new Scene("Inner system", () -> {
            p.benchFollow(-1, -1, 0.45 * H / (3.3 * AU * METERS_TO_PIXELS));
            p.setViewPitch(Math.toRadians(32));
        }));
        scenes.add(new Scene("Outer system", () -> {
            p.benchFollow(-1, -1, 0.45 * H / (42.0 * AU * METERS_TO_PIXELS));
            p.setViewPitch(Math.toRadians(35));
        }));
        scenes.add(new Scene("Paused, Earth", () -> {
            p.benchFollow(2, -1, 0.85 * H / (RADIUS_M[2] * METERS_TO_PIXELS));
            p.simulationPaused = true;
        }));
        // Last, as it leaves the cinema open. -Dsss.bench.cine: another script (e.g. without iris rays).
        scenes.add(new Scene("Earthrise cinema", () -> p.benchCinematic(
                System.getProperty("sss.bench.cine", "cinematics/earthrise.cine"), 8.0)));
        String only = System.getProperty("sss.bench.only");
        System.out.printf("%-16s %9s %9s %9s%n", "view", "update", "paint", "frame");
        for (Scene s : scenes) {
            if (only != null && !s.label().toLowerCase(Locale.ROOT).contains(only.toLowerCase(Locale.ROOT))) continue;
            p.goToSimTime(0.0);
            p.simulationPaused = false;
            p.setViewPitch(Math.toRadians(DEFAULT_VIEW_PITCH_DEG));
            s.setup().run();
            double dt = 1.0 / 60;
            for (int i = 0; i < 30; i++) { p.advanceFrame(dt); p.paintComponent(bg); }   // warm up
            int frames = Integer.getInteger("sss.bench.frames", 60);
            long upd = 0, pnt = 0;
            for (int i = 0; i < frames; i++) {
                long t0 = System.nanoTime();
                p.advanceFrame(dt);
                long t1 = System.nanoTime();
                p.paintComponent(bg);
                long t2 = System.nanoTime();
                upd += t1 - t0; pnt += t2 - t1;
            }
            double u = upd / 1e6 / frames, q = pnt / 1e6 / frames;
            System.out.printf("%-16s %6.2f ms %6.2f ms %6.2f ms  (~%.0f fps)%n", s.label(), u, q, u + q, 1000.0 / (u + q));
            String shotDir = System.getProperty("sss.bench.shot");   // optional: each view's last frame
            if (shotDir != null) {
                new File(shotDir).mkdirs();
                try { ImageIO.write(bi, "png", new File(shotDir, s.label().replace(' ', '_').replace(",", "") + ".png")); }
                catch (Exception ignored) { }
            }
        }
    }

    /** Bench framing: script {@code path} playing in the cinema, as F7 plays it, from {@code t} seconds in. */
    private void benchCinematic(String path, double t) {
        try {
            File f = new File(path);
            Cinematic.Script sc = Cinematic.parse(Files.readString(f.toPath()), f.getName().replaceFirst("\\.[^.]*$", ""));
            enterCinema(java.util.List.of(new CinemaMode.Shot(sc, f, sc.name, "")));
            cinema.seek(t);
        } catch (Exception e) {
            throw new IllegalStateException("bench script " + path, e);
        }
    }

    /** Bench framing: follow planet {@code i} (or moon {@code m} of it), or the Sun when i < 0, at a fixed zoom. */
    private void benchFollow(int i, int m, double zoom) {
        autoZoomEnabled = false;
        selectedPlanet = -1; selectedMoon = -1; showOnlySelected = false;
        followingPlanet = i >= 0;
        followingMoon = i >= 0 && m >= 0;
        cameraFocusIndex = i; cameraFocusMoon = m;
        cameraIsApproaching = moonCameraIsApproaching = false;
        if (i >= 0) {
            camX = planetX[i] + sunBarycenterX; camY = planetY[i] + sunBarycenterY; camZ = planetZ[i];
            if (m >= 0) {
                double[] rel = moonRelPos(i, m);
                camX += rel[0]; camY += rel[1]; camZ += rel[2];
                moonCamX = camX; moonCamY = camY;
            }
        } else {
            camX = sunBarycenterX; camY = sunBarycenterY; camZ = 0;
        }
        currentZoom = targetZoom = zoom;
    }

    /** {@code -Dsss.selftest}: print one line per check (assets, then JOGL natives); true if all pass. */
    private static boolean selfTest() {
        System.out.println("Java " + System.getProperty("java.version") + " (" + System.getProperty("java.home") + ")");
        System.out.println("working dir " + System.getProperty("user.dir"));
        System.out.println("assets dir  " + Assets.DIR);
        record Check(String name, java.util.concurrent.Callable<Object> test) { }
        java.util.List<Check> checks = java.util.List.of(
                new Check("assets folder", () -> Files.isDirectory(Assets.DIR)),
                new Check("star catalogue", () -> StarCatalog.get() != null),
                new Check("ELP/MPP02 lunar series", () -> Math.abs(MoonEphemeris.geocentric(0.0)[2] - 3.84e8) < 3e7),   // metres
                new Check("mission track", () -> SpacecraftTrack.load(Assets.path("missions", "juno.trk.gz")) != null),
                new Check("texture", () -> ImageIO.read(Assets.file("textures/earth_diffuse.jpg")) != null),
                new Check("asteroid table", () -> Files.isRegularFile(Assets.path("asteroids", "main_belt_a.csv"))),
                new Check("JOGL natives", () -> {
                    com.jogamp.opengl.GLProfile.initSingleton();
                    return com.jogamp.common.jvm.JNILibLoaderBase.isLoaded("gluegen_rt")
                        && com.jogamp.common.jvm.JNILibLoaderBase.isLoaded("jogl_desktop");
                }));
        boolean ok = true;
        for (Check c : checks) {
            String result;
            try { result = Boolean.TRUE.equals(c.test().call()) ? "ok" : "FAILED"; }
            catch (Throwable t) { result = "FAILED: " + t; }
            ok &= result.equals("ok");
            System.out.printf("  %-24s %s%n", c.name(), result);
        }
        // A GL context needs a GPU or a software renderer, which CI machines may lack: report only.
        try { System.out.println("  default GL profile       " + com.jogamp.opengl.GLProfile.getDefault()); }
        catch (Throwable t) { System.out.println("  default GL profile       unavailable (" + t.getMessage() + ")"); }
        System.out.println(ok ? "Self-test passed" : "Self-test FAILED");
        return ok;
    }

    public static void main(String[] args) {
        // JOGL also probes OpenGL ES (EGL) when it starts, which on Windows costs 1–2 s; only
        // desktop GL is ever used here. -Djogl.disable.opengles=false on the command line wins.
        if (System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows")
                && System.getProperty("jogl.disable.opengles") == null)
            System.setProperty("jogl.disable.opengles", "true");
        // The interactive app (no head-less mode below): start the first frame's setup now.
        if (java.util.stream.Stream.of("sss.icon", "sss.selftest", "sss.shot", "sss.missionshot", "sss.lessonshot",
                "sss.aligncheck", "sss.bench", "sss.cine").allMatch(k -> System.getProperty(k) == null))
            warmUpInBackground();
        // Icon mode: ray-trace Saturn as the 1024 px app icon (the .icns source, committed as
        // assets/icon/orrerium.png) and exit. It fills the 824 px grid Apple's icon template
        // leaves inside the canvas.
        String iconPath = System.getProperty("sss.icon");
        if (iconPath != null) {
            try {
                if (iconPath.toLowerCase(Locale.ROOT).endsWith(".ico")) SaturnIcon.writeIco(new File(iconPath));
                else ImageIO.write(SaturnIcon.render(1024, 824, 4), "png", new File(iconPath));
            }
            catch (Exception e) { System.err.println("Icon not written: " + e); System.exit(1); }
            System.out.println("Icon written: " + iconPath);
            System.exit(0);
        }
        // Self-test mode for packaged builds: can this install find its assets and load the
        // JOGL natives? Exit code 1 if anything is missing. CI runs the .app's launcher with it.
        if (System.getProperty("sss.selftest") != null) System.exit(selfTest() ? 0 : 1);
        // Off-screen screenshot mode: render showcase frames and exit (no UI).
        String shotDir = System.getProperty("sss.shot");
        if (shotDir != null) {
            new SolarSystemSimulation().renderHeadlessShots(shotDir);
            System.out.println("Headless shots complete: " + shotDir);
            System.exit(0);
        }
        String missionDir = System.getProperty("sss.missionshot");
        if (missionDir != null) {
            SolarSystemSimulation sim = new SolarSystemSimulation();
            sim.computeBarycenter();
            sim.renderMissionShots(missionDir);
            System.out.println("Mission shots complete: " + missionDir);
            System.exit(0);
        }
        String lessonDir = System.getProperty("sss.lessonshot");
        if (lessonDir != null) {
            try { FlatDarkLaf.setup(); } catch (Throwable ignored) { }   // match the real UI
            SolarSystemSimulation sim = new SolarSystemSimulation();
            sim.computeBarycenter();
            JPanel root = new JPanel(new BorderLayout());
            sim.lessonStudio = new LessonStudio(sim, sim.new LessonHost(), sim::onLessonActiveChanged);
            root.add(sim, BorderLayout.CENTER);
            root.add(sim.lessonStudio, BorderLayout.EAST);
            JFrame f = new JFrame();
            f.setUndecorated(true);
            f.setContentPane(root);
            f.setSize(1600, 960);
            f.addNotify();                                     // realise (never shown) so layout is complete
            sim.lessonStudio.aiSnapshot = sim::aiContextSnapshot;
            sim.lessonStudio.askTutor = _ -> { };              // no chat head-less, but show its links as the app does
            sim.lessonStudio.renderShots(lessonDir, root, dt -> { sim.advanceFrame(dt); sim.paintForMeter(); });
            f.dispose();
            System.out.println("Lesson shots complete: " + lessonDir);
            System.exit(0);
        }
        if (System.getProperty("sss.aligncheck") != null) {
            try { FlatDarkLaf.setup(); } catch (Throwable ignored) { }
            SolarSystemSimulation sim = new SolarSystemSimulation();
            sim.computeBarycenter();
            JPanel root = new JPanel(new BorderLayout());
            sim.lessonStudio = new LessonStudio(sim, sim.new LessonHost(), sim::onLessonActiveChanged);
            root.add(sim, BorderLayout.CENTER);
            root.add(sim.lessonStudio, BorderLayout.EAST);
            JFrame f = new JFrame();
            f.setUndecorated(true);
            f.setContentPane(root);
            f.setSize(1600, 960);
            f.addNotify();
            // On the event thread, so the sim's own animation timer can't move the clock mid-measurement.
            int[] bad = {0};
            try { SwingUtilities.invokeAndWait(() -> bad[0] = sim.alignCheck(Boolean.getBoolean("sss.aligncheck.apparent"))); }
            catch (Exception ex) { ex.printStackTrace(); bad[0] = -1; }
            f.dispose();
            System.exit(bad[0] == 0 ? 0 : 1);
        }
        if (System.getProperty("sss.bench") != null) {
            runBench();
            System.exit(0);
        }
        String cine = System.getProperty("sss.cine");
        if (cine != null) System.exit(runCinematic(cine) ? 0 : 1);

        AppWindow.open();
    }

    // Simple search function: focus camera on a planet or moon by name
    void searchAndFocus() {
        if (searchField == null) return;
        String query = searchField.getText();
        if (query == null) return;
        query = query.trim();
        if (query.isEmpty()) return;

        String qLower = query.toLowerCase();

        // 1) Try planets
        for (int i = 0; i < NAMES.length; i++) {
            if (NAMES[i].toLowerCase().equals(qLower)) {
                // Check if planet is visible
                if (!planetVisible[i]) {
                    JOptionPane.showMessageDialog(this,
                            NAMES[i] + " is currently hidden.\n\n" +
                            "Enable it in View > Planets > " + NAMES[i] + " to view it.",
                            "Object Hidden",
                            JOptionPane.INFORMATION_MESSAGE);
                    return;
                }
                followingPlanet = true;
                followingMoon = false;
                cameraFocusIndex = i;
                selectedPlanet = i;
                selectedMoon = -1;
                cameraFocusMoon = -1;
                autoZoomEnabled = true;
                focusPlanetImmediate(i);
                return;
            }
        }

        // 2) Try moons (check parent planet visibility)
        for (int i = 0; i < NAMES.length; i++) {
            for (int m = 0; m < MOON_NAMES[i].length; m++) {
                if (MOON_NAMES[i][m].toLowerCase().equals(qLower)) {
                    // Check if parent planet is visible
                    if (!planetVisible[i]) {
                        JOptionPane.showMessageDialog(this,
                                MOON_NAMES[i][m] + " (moon of " + NAMES[i] + ") is currently hidden.\n\n" +
                                "Enable " + NAMES[i] + " in View > Planets > " + NAMES[i] + " to view it.",
                                "Object Hidden",
                                JOptionPane.INFORMATION_MESSAGE);
                        return;
                    }
                    followingPlanet = true;
                    followingMoon = true;
                    cameraFocusIndex = i;
                    selectedPlanet = i;
                    cameraFocusMoon = m;
                    selectedMoon = m;
                    autoZoomEnabled = true;
                    focusMoonImmediate(i, m);
                    return;
                }
            }
        }

        // Nothing found – optional feedback: briefly flash background or use dialog
        JOptionPane.showMessageDialog(this,
                "'" + query + "' not found.\n\n" +
                "Try searching for a planet or moon name\n" +
                "(e.g., Earth, Mars, Titan, Europa)",
                "Object Not Found",
                JOptionPane.INFORMATION_MESSAGE);
    }

    private void exitSearchModeIfActive() {
        if (searchField == null) return;
        if (searchSuggestionsPopup != null) {
            searchSuggestionsPopup.setVisible(false);
        }
    }

    boolean isSearchUIComponent(Component c) {
        if (c == null) return false;
        if (c == searchField) return true;
        if (searchSuggestionsPopup != null) {
            if (c == searchSuggestionsPopup) return true;
            return SwingUtilities.isDescendingFrom(c, searchSuggestionsPopup);
        }
        return false;
    }

    private void focusPlanetImmediate(int planetIndex) {
        if (planetIndex < 0 || planetIndex >= NAMES.length) return;
        // Use barycentric coordinates
        camX = planetX[planetIndex] + sunBarycenterX;
        camY = planetY[planetIndex] + sunBarycenterY;
        moonCamX = camX;
        moonCamY = camY;
        cameraIsApproaching = false;
        moonCameraIsApproaching = false;
        if (autoZoomEnabled) {
            updateAutoZoomTarget();
            currentZoom = targetZoom;
        }
        if (bodyTree != null) syncTreeSelection();
    }

    private void focusMoonImmediate(int planetIndex, int moonIndex) {
        if (planetIndex < 0 || planetIndex >= NAMES.length) return;
        if (moonIndex < 0 || moonIndex >= MOON_A_M[planetIndex].length) return;
        double[] rel = moonRelPos(planetIndex, moonIndex);   // lunar theory for Earth's Moon, satellite theory otherwise
        // Use barycentric coordinates
        double targetX = planetX[planetIndex] + sunBarycenterX + rel[0];
        double targetY = planetY[planetIndex] + sunBarycenterY + rel[1];
        moonCamX = targetX;
        moonCamY = targetY;
        camX = moonCamX;
        camY = moonCamY;
        moonCameraIsApproaching = false;
        cameraIsApproaching = false;
        autoZoomEnabled = true;
        double moonRadius = MOON_RADIUS_M[planetIndex][moonIndex];
        int screen = Math.min(getWidth(), getHeight());
        targetZoom = zoomForDisc(moonRadius, screen * 0.2);   // as the moon auto-zoom frames it
        targetZoom = Math.max(50.0, Math.min(targetZoom, FREE_MAX_ZOOM));
        currentZoom = targetZoom;
        if (bodyTree != null) syncTreeSelection();
    }

    void handleTreeSelection(TreePath path) {
        if (suppressTreeSelection || path == null) return;
        Object last = ((DefaultMutableTreeNode) path.getLastPathComponent()).getUserObject();
        if (!(last instanceof TreeBody body)) return;
        if ("planet".equals(body.type)) {
            followingPlanet = true;
            followingMoon = false;
            cameraFocusIndex = body.planetIndex;
            selectedPlanet = body.planetIndex;
            selectedMoon = -1;
            cameraFocusMoon = -1;
            autoZoomEnabled = true;
            focusPlanetImmediate(body.planetIndex);
        } else if ("moon".equals(body.type)) {
            followingPlanet = true;
            followingMoon = true;
            cameraFocusIndex = body.planetIndex;
            selectedPlanet = body.planetIndex;
            cameraFocusMoon = body.moonIndex;
            selectedMoon = body.moonIndex;
            autoZoomEnabled = true;
            focusMoonImmediate(body.planetIndex, body.moonIndex);
        }
        repaint();
    }

    private void syncTreeSelection() {
        if (bodyTree == null) return;
        suppressTreeSelection = true;
        try {
            if (followingMoon && cameraFocusIndex >= 0 && cameraFocusMoon >= 0) {
                bodyTree.setSelectionPath(moonTreePaths[cameraFocusIndex][cameraFocusMoon]);
                bodyTree.scrollPathToVisible(moonTreePaths[cameraFocusIndex][cameraFocusMoon]);
            } else if (followingPlanet && cameraFocusIndex >= 0) {
                bodyTree.setSelectionPath(planetTreePaths[cameraFocusIndex]);
                bodyTree.scrollPathToVisible(planetTreePaths[cameraFocusIndex]);
            } else {
                bodyTree.clearSelection();
            }
        } finally {
            suppressTreeSelection = false;
        }
    }

    /**
     * Updates the tree to show/hide planets based on planetVisible array
     */
    void updateTreeVisibility() {
        if (bodyTreeModel == null || treeRootNode == null || planetTreeNodes == null) return;

        for (int i = 0; i < NAMES.length; i++) {
            DefaultMutableTreeNode planetNode = planetTreeNodes[i];
            boolean isCurrentlyInTree = treeRootNode.isNodeChild(planetNode);
            boolean shouldBeVisible = planetVisible[i];

            if (shouldBeVisible && !isCurrentlyInTree) {
                // Add planet to tree
                // Find correct position (maintain original order)
                int insertIndex = 0;
                for (int j = 0; j < i; j++) {
                    if (planetVisible[j]) {
                        insertIndex++;
                    }
                }
                bodyTreeModel.insertNodeInto(planetNode, treeRootNode, insertIndex);
            } else if (!shouldBeVisible && isCurrentlyInTree) {
                // Remove planet from tree
                bodyTreeModel.removeNodeFromParent(planetNode);
            }
        }

        // Expand all rows to show moons
        for (int i = 0; i < bodyTree.getRowCount(); i++) {
            bodyTree.expandRow(i);
        }
    }

    /**
     * Draw velocity vectors for planets to show Kepler's 2nd Law
     */
    private void drawVelocityVectors(Graphics2D g2, int cx, int cy) {
        for (int i = 0; i < NAMES.length; i++) {
            if (isPlanetVisible(i)) continue;

            // Planet position
            double worldX = planetX[i] + sunBarycenterX;
            double worldY = planetY[i] + sunBarycenterY;
            if (!inFront(worldX, worldY, planetZ[i])) continue;
            double px = projX(worldX, worldY, planetZ[i]);
            double py = projY(worldX, worldY, planetZ[i]);

            // Calculate velocity direction (perpendicular to radius vector)
            double dx = worldX - sunBarycenterX;
            double dy = worldY - sunBarycenterY;
            double dist = Math.sqrt(dx * dx + dy * dy);

            // Velocity is perpendicular to position vector (for circular approximation)
            // For elliptical orbits, we use the actual speed from vis-viva equation
            double vx = -dy / dist;  // perpendicular
            double vy = dx / dist;

            // Scale velocity vector by actual speed. Build the tip as a world-space point (in the
            // ecliptic plane) and project it, so the arrow rotates correctly with camera yaw/pitch
            // rather than being pinned to the screen axes. The world length is chosen so the
            // on-screen size matches the previous behaviour.
            double speed = planetSpeedKmS[i];
            double vLengthWorld = speed * 0.00015 / METERS_TO_PIXELS;
            double tipWX = worldX + vx * vLengthWorld;
            double tipWY = worldY + vy * vLengthWorld;
            double endX = projX(tipWX, tipWY, planetZ[i]);
            double endY = projY(tipWX, tipWY, planetZ[i]);

            // Dynamic arrow sizing based on UI size
            float arrowWidth = switch (uiSize) {
                case SMALL -> 2.0f;
                case NORMAL -> 2.5f;
                default -> 3.0f;
            };

            // Color based on speed (blue for slow, red for fast)
            double mu = G * (M_SUN + PLANET_MASS[i]);
            double circularSpeed = Math.sqrt(mu / dist) / 1000.0;  // km/s
            double speedRatio = speed / circularSpeed;

            // Color gradient: blue (slow) to green (circular) to red (fast)
            Color vectorColor;
            if (speedRatio < 1.0) {
                // Slower than circular: blue-ish
                int blue = 255;
                int green = (int)(speedRatio * 150);
                vectorColor = new Color(50, green, blue, 220);
            } else {
                // Faster than circular: yellow to red
                int red = Math.min(255, (int)((speedRatio - 1.0) * 400 + 200));
                int green = Math.max(100, 255 - (int)((speedRatio - 1.0) * 300));
                vectorColor = new Color(red, green, 50, 220);
            }

            g2.setColor(vectorColor);
            g2.setStroke(new BasicStroke(arrowWidth));
            g2.drawLine((int)px, (int)py, (int)endX, (int)endY);

            // Draw arrowhead
            double arrowHeadSize = 8.0 * (arrowWidth / 2.5);
            double angle = Math.atan2(endY - py, endX - px);
            int x1 = (int)(endX - arrowHeadSize * Math.cos(angle - Math.PI / 6));
            int y1 = (int)(endY - arrowHeadSize * Math.sin(angle - Math.PI / 6));
            int x2 = (int)(endX - arrowHeadSize * Math.cos(angle + Math.PI / 6));
            int y2 = (int)(endY - arrowHeadSize * Math.sin(angle + Math.PI / 6));

            g2.fillPolygon(new int[]{(int)endX, x1, x2}, new int[]{(int)endY, y1, y2}, 3);

            // Draw speed label if showing velocity comparison
            if (showVelocityComparison) {
                float labelFontSize = switch (uiSize) {
                    case SMALL -> 9f;
                    case NORMAL -> 11f;
                    default -> 13f;
                };

                Font oldFont = g2.getFont();
                g2.setFont(oldFont.deriveFont(Font.BOLD, labelFontSize));
                String speedLabel = String.format("%.1f km/s", speed);
                FontMetrics fm = g2.getFontMetrics();
                int labelWidth = fm.stringWidth(speedLabel);
                int labelHeight = fm.getHeight();

                // Position label near arrow tip
                int labelX = (int)endX + 10;
                int labelY = (int)endY - 5;

                // Background box
                g2.setColor(new Color(0, 0, 0, 180));
                g2.fillRoundRect(labelX - 3, labelY - labelHeight + 3, labelWidth + 6, labelHeight, 4, 4);

                // Text
                g2.setColor(vectorColor);
                g2.drawString(speedLabel, labelX, labelY);
                g2.setFont(oldFont);
            }
        }
    }

    static final class TreeBody {
        final String type;
        final int planetIndex;
        final int moonIndex;
        final String name;
        TreeBody(String type, int planetIndex, int moonIndex, String name) {
            this.type = type;
            this.planetIndex = planetIndex;
            this.moonIndex = moonIndex;
            this.name = name;
        }
        @Override public String toString() { return name; }
    }

    static final class BodyTreeRenderer extends DefaultTreeCellRenderer {
        @Override
        public Component getTreeCellRendererComponent(JTree tree, Object value, boolean sel,
                                                      boolean expanded, boolean leaf, int row, boolean hasFocus) {
            Component c = super.getTreeCellRendererComponent(tree, value, sel, expanded, leaf, row, hasFocus);
            if (value instanceof DefaultMutableTreeNode node && node.getUserObject() instanceof TreeBody body) {
                if ("moon".equals(body.type)) {
                    setIcon(UIManager.getIcon("FileView.fileIcon"));
                } else if ("planet".equals(body.type)) {
                    setIcon(UIManager.getIcon("FileView.directoryIcon"));
                }
            } else {
                setIcon(UIManager.getIcon("FileView.hardDriveIcon"));
            }
            return c;
        }
    }
}
