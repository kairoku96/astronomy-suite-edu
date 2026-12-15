import java.awt.*;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Lesson: Moon Phases and Eclipses (AST101 Day 7). The real Moon (ELP/MPP02) going round the real
 * Earth: its phases from the Sun–Earth–Moon angle, its uniform spin that keeps one face toward us
 * (with the libration an eccentric orbit gives), and why the 5° tilt of its orbit lets only a
 * couple of new moons a year cast a shadow on Earth, shown on every new moon of 2026.
 */
final class MoonLesson extends LessonKit {

    MoonLesson(LessonStudio.Host host) { super(host); }

    static final double KMU = 1e6;                                  // scene unit: 1000 km
    static final double SYNODIC = 29.530589 * DAY, SIDEREAL = 27.321662 * DAY;
    /** A solar eclipse needs the new Moon within about this far (°) of the Sun line, seen from Earth. */
    static final double ECLIPSE_LIMIT = 1.5;
    static final String[] NEW_MOONS = {"Jan 18, 2026: no eclipse", "Feb 17, 2026: annular eclipse", "Aug 12, 2026: total eclipse"};
    static final int[][] NEW_MOON_DATES = {{2026, 1, 18}, {2026, 2, 17}, {2026, 8, 12}};

    double[][] orbitRel;            // the Moon's path relative to Earth over one month around now (m)
    double tSpin0;                  // when the "same face" step started
    double[] markNoSpin;            // the near side's direction then, held fixed: the Moon if it didn't spin
    int pick;
    int phasesView, faceView;       // phases: 0 = from Earth, 1 = from above; same face: 0 = from above, 1 = from Earth
    LessonStudio.Step phasesStep, faceStep;
    double[] newMoonT, newMoonLat;  // every new moon of 2026 and the Moon's ecliptic latitude at each
    double[] camGoal = {0, 0, 5.2e8, 25, 0};
    /** The earthshine step's exposure (stops over the view's own). */
    double shineEv = 6;
    /** The total lunar eclipse of 2026 March 3 (NASA/Espenak): umbra entered, totality, greatest, umbra left (UTC). */
    static final int[] ECL_U1 = {2026, 3, 3, 9, 50}, ECL_U2 = {2026, 3, 3, 11, 4}, ECL_MAX = {2026, 3, 3, 11, 33},
            ECL_U3 = {2026, 3, 3, 12, 3}, ECL_U4 = {2026, 3, 3, 13, 17};
    /** Earth's mean radius and geometric albedo (the light a full Earth returns, relative to a white Lambert disc). */
    static final double R_EARTH = 6.371e6, EARTH_GEOM_ALBEDO = 0.367;

    // ------------------------------------------------------------------ geometry

    /** The Moon now, in scene units. */
    double[] moonK() { double t = host.simTime(); return scaleV(add(earth(t), moonRel(t)), 1 / KMU); }

    double[] earth(double t) { return pos(host.stateAt("Earth", t)); }
    double[] moonRel(double t) { return sub(pos(host.stateAt("Moon", t)), earth(t)); }

    /** Angle Sun–Earth–Moon (°): 0 at new moon, 180 at full. */
    double elongation(double t) {
        double[] e = earth(t);
        return sep(scaleV(e, -1), moonRel(t));
    }
    /** How far the Moon is ahead of the Sun in ecliptic longitude (°, 0–360): under 180 while waxing. */
    double ahead(double t) {
        double d = eclLon(moonRel(t)) - eclLon(scaleV(earth(t), -1));
        return ((d % 360) + 360) % 360;
    }
    static String phaseName(double ahead) {
        String[] n = {"New moon", "Waxing crescent", "First quarter", "Waxing gibbous", "Full moon", "Waning gibbous", "Last quarter", "Waning crescent"};
        return n[(int) Math.floor(((ahead + 22.5) % 360) / 45)];
    }

    /** The new moon (least elongation) within 16 days of {@code t}. */
    double newMoonNear(double t) {
        double best = 1e9, bt = t;
        for (double x = t - 16 * DAY; x <= t + 16 * DAY; x += 3 * 3600) {
            double el = elongation(x);
            if (el < best) { best = el; bt = x; }
        }
        for (double x = bt - 3 * 3600; x <= bt + 3 * 3600; x += 120) {
            double el = elongation(x);
            if (el < best) { best = el; bt = x; }
        }
        return bt;
    }

    void findNewMoons() {
        if (newMoonT != null) return;
        newMoonT = new double[12];
        newMoonLat = new double[12];
        double t = secondsOf(2026, 1, 18);
        for (int k = 0; k < 12; k++) {
            t = newMoonNear(t);
            newMoonT[k] = t;
            newMoonLat[k] = eclLat(moonRel(t));
            t += SYNODIC;
        }
    }

    static double secondsOf(int y, int m, int d) {
        return java.time.Duration.between(LocalDateTime.of(2000, 1, 1, 12, 0), LocalDateTime.of(y, m, d, 12, 0)).getSeconds();
    }
    static String dateOf(double t) {
        return LocalDateTime.of(2000, 1, 1, 12, 0).plusSeconds(Math.round(t)).format(DateTimeFormatter.ofPattern("MMM d", Locale.ENGLISH));
    }

    double orbitT0;

    void sampleOrbit() {
        orbitT0 = host.simTime();
        int n = 120;
        orbitRel = new double[n][];
        for (int i = 0; i < n; i++) orbitRel[i] = moonRel(orbitT0 + SIDEREAL * (i / (double) n - 0.5));
    }

    /**
     * Look at the real Moon from the Earth's side, the sim rendering its real surface and sunlit half:
     * a 1.5° field, so the disc keeps its true apparent size as the Moon's distance changes.
     */
    void frameFromEarth() {
        double[] u = norm(scaleV(moonRel(host.simTime()), -1));
        camGoal = new double[]{0, 0, len(moonRel(host.simTime())) * Math.tan(Math.toRadians(0.75)),
                Math.toDegrees(Math.acos(clamp(u[2], -1, 1))), Math.toDegrees(Math.atan2(u[0], u[1])), 0};
    }

    /**
     * The direction of the Moon's near side from uniform spin: it turns once per sidereal month,
     * keeping pace with its mean motion, so it faces where the Earth would be on a circular orbit.
     * Mean longitude (Meeus 47.1), brought back from the equinox of date to J2000.
     */
    double[] nearSide(double t) {
        double T = t / (36525 * DAY);
        double L = 218.3164477 + 481267.88123421 * T - 1.3969713 * T + 180;
        double r = Math.toRadians(L);
        return v(Math.sin(r), -Math.cos(r), 0);                       // ecliptic (cos L, sin L, 0) in world axes
    }

    /** Sunlight arrows, coming in from the Sun's side of the Earth. */
    static void sunlight(LessonStudio.R3 r, double[] e, double[] sunDir) {
        double[] p = norm(v(-sunDir[1], sunDir[0], 0));
        for (int i = -1; i <= 1; i++) {
            double[] from = add(e, add(scaleV(sunDir, 560), scaleV(p, 160 * i)));
            r.arrow(from, add(from, scaleV(sunDir, -110)), new Color(255, 214, 120, 200), 2.2f);
        }
        r.label(add(e, scaleV(sunDir, 600)), "sunlight", SUN_C, 12.5f, 0, -16);
    }

    /**
     * From above the Earth, the Sun always on the same side of the picture (a bearing of 15° from
     * the Sun: as yaw 0 shows it in October), so a phase is always in the same place on screen.
     */
    void frameEarth(double pitch) { camGoal = sunGoal(0, 0, 0, 5.4e8, pitch, -15); }

    /** Side-on to the Sun line (the Sun to the left), so the Moon's tilt above and below it shows; as the Moon will be at {@code t}. */
    void frameSide(double t) {
        double[] half = scaleV(moonRel(t), 0.5);                                     // centred between the Earth and the Moon
        camGoal = sunGoal(half[0], half[1], half[2], 2.9e8, 88, -90);
    }

    /** Glide the clock to a new moon: a month of phases goes by in about 6 seconds, longer gaps a little longer. */
    void glideToNewMoon(int k) {
        double t = newMoonNear(secondsOf(NEW_MOON_DATES[k][0], NEW_MOON_DATES[k][1], NEW_MOON_DATES[k][2]));
        double months = Math.abs(t - host.simTime()) / SYNODIC;
        frameSide(t);
        glideTo(t, Math.min(11, 3 + 3 * Math.sqrt(months)));
    }

    // ------------------------------------------------------------------ light on the Moon

    static double secondsOf(int[] utc) {
        return java.time.Duration.between(LocalDateTime.of(2000, 1, 1, 12, 0),
                LocalDateTime.of(utc[0], utc[1], utc[2], utc[3], utc[4])).getSeconds();
    }

    /** The share of a disc of angular radius a hidden by a disc of radius b whose centre is d away (all radians). */
    static double hidden(double a, double b, double d) {
        if (d >= a + b) return 0;
        if (d <= Math.abs(b - a)) return b >= a ? 1 : sq(b / a);
        double a2 = a * a, b2 = b * b;
        double x = Math.acos(clamp((d * d + a2 - b2) / (2 * d * a), -1, 1)), y = Math.acos(clamp((d * d + b2 - a2) / (2 * d * b), -1, 1));
        double area = a2 * (x - Math.sin(2 * x) / 2) + b2 * (y - Math.sin(2 * y) / 2);
        return area / (Math.PI * a2);
    }

    /**
     * Sunlight at the Moon's centre as a share of full sunlight: the part of the Sun's disc seen
     * past the Earth (and the lowest 60 km of its air), plus the light the air bends into the
     * shadow ({@link UmbraLight}, reddened; its luminance).
     */
    double sunlightOnMoon(double t) {
        double[] e = earth(t), rel = moonRel(t), m = add(e, rel);
        double aSun = Math.asin(R_SUN / len(m));
        double[] toE = sub(e, m);
        double aE = Math.asin(Math.min(1, (R_EARTH + UmbraLight.H_TOP_KM * 1e3) / len(toE)));
        double seen = 1 - hidden(aSun, aE, Math.toRadians(sep(scaleV(m, -1), toE)));
        double[] ax = norm(e);
        double along = dot(rel, ax);
        if (along <= 0) return seen;
        double off = len(sub(rel, scaleV(ax, along)));
        double[] rgb = new double[3];
        UmbraLight.earth(along / 1e3, aSun).at(off / (UmbraLight.R_KM * 1e3), rgb);
        return seen + 0.2126 * rgb[0] + 0.7152 * rgb[1] + 0.0722 * rgb[2];
    }

    /** "1 / 120,000" or "62%": a share of sunlight, readably. */
    static String share(double f) {
        if (f >= 0.01) return String.format("%.0f%%", 100 * f);
        double n = 1 / f, p = Math.pow(10, Math.floor(Math.log10(n)) - 1);
        return String.format("1 / %,.0f", Math.round(n / p) * p);
    }

    /**
     * Earthshine at the Moon as a share of sunlight: the Earth's disc, of geometric albedo p and
     * angular radius R/d, at phase angle α (Sun–Earth–Moon), lights it with p (R/d)² Φ(α),
     * Φ Lambert's phase law, (sin α + (π − α) cos α) / π.
     */
    double earthshine(double t) {
        double a = Math.toRadians(elongation(t)), d = len(moonRel(t));
        double phi = (Math.sin(a) + (Math.PI - a) * Math.cos(a)) / Math.PI;
        return EARTH_GEOM_ALBEDO * sq(R_EARTH / d) * phi;
    }

    void drawOrbit(LessonStudio.R3 r, double[] ek) {
        if (orbitRel == null) return;
        if (Math.abs(host.simTime() - orbitT0) > 5 * DAY) sampleOrbit();     // the orbit drifts: keep the month around now
        double[][] p = new double[orbitRel.length][];
        for (int i = 0; i < p.length; i++) p[i] = add(ek, scaleV(orbitRel[i], 1 / KMU));
        r.polyline(p, true, new Color(200, 210, 230, 110), 1.3f, true);
    }

    LessonStudio.LessonDef build() {
        List<LessonStudio.Step> s = new ArrayList<>();

        s.add(phasesStep = step("Phases: the Moon is always half lit", """
                The Sun always lights half of the Moon, the half facing it, just as it lights half
                of the Earth. What changes through the month is how much of that lit half faces
                **us**.

                At **new moon** the Moon sits between us and the Sun, and its lit half faces away. A
                week later, a quarter of the way round, we see half the disc lit: **first quarter**.
                At **full moon** it is on the far side of the Earth and we see its whole lit face.
                Then it wanes back to new, after 29.5 days.

                The Moon makes no light of its own; a phase is just the Sun–Earth–Moon angle.

                > This is the real Moon, lit by the real Sun, seen from the Earth, at 1 day per
                second. Switch to "From above" to see where it is in its orbit at each phase.
                """)
                .watch(this::moonK)
                .unit(KMU)
                .cam("Moon", () -> camGoal)
                // Round the Moon from the Sun's side to the far side: full, half, then new, as the
                // narration explains; the step then looks from the Earth, where tonight it is new.
                .intro("""
                        at 0    target Moon span 4.5 R yaw sun+0 pitch 84
                        at 4    yaw sun+90 span 4 R
                        at 8    yaw sun+180 span 3.6 R pitch 86
                        """)
                .enter(() -> {
                    host.showOnly(null, "Earth"); host.setOrbits(false, true); host.setTime(DAY);
                    host.goToUTC(2026, 10, 10, 12, 0);                    // a new moon: watch a whole month of phases
                    sampleOrbit();
                    phasesStep.follow = phasesView == 0 ? "Moon" : "Earth";
                })
                .live(() -> { if (phasesView == 0) frameFromEarth(); else frameEarth(25); })
                .controls(c -> {
                    c.choices("View", new String[]{"From Earth", "From above"}, () -> phasesView, k -> {
                        phasesView = k;
                        phasesStep.follow = k == 0 ? "Moon" : "Earth";
                    });
                    timeSlider(c, "days", DAY, 3);
                })
                .scene((r, hud, t) -> {
                    double now = host.simTime();
                    double[] e = earth(now), ek = scaleV(e, 1 / KMU), mk = moonK();
                    double[] sun = norm(scaleV(e, -1));
                    double el = elongation(now), ah = ahead(now), lit = (1 - Math.cos(Math.toRadians(el))) / 2;
                    if (phasesView == 0) {
                        double[] from = add(mk, scaleV(sun, 6)), to = add(mk, scaleV(sun, 2.4));
                        r.arrow(from, to, new Color(255, 214, 120, 210), 2.4f);
                        r.label(from, "sunlight", SUN_C, 12.5f, 0, -14);
                    } else {
                        drawOrbit(r, ek);
                        sunlight(r, ek, sun);
                        r.line(ek, mk, alpha(INK, 90), 1f, true);
                        r.ring(mk, 9, alpha(INK, 200), 1.6f);
                        r.ring(ek, 11, new Color(130, 180, 240, 200), 1.6f);
                        r.label(mk, phaseName(ah), INK, 12.5f, 0, -24);
                    }
                    hud.title("The Moon tonight", ACCENT);
                    hud.row("date", host.dateString());
                    hud.row("phase", phaseName(ah), ACCENT);
                    hud.row("lit part of the face we see", String.format("%.0f%%", 100 * lit));
                    hud.row("angle Sun–Earth–Moon", String.format("%.0f°", el));
                    hud.row("days since new moon", String.format("about %.0f", ah / 360 * 29.53));
                    hud.formula("phase = how much of the lit half faces us");
                }));

        s.add(step("Earthshine: the dark part isn't black", """
                Look at a thin crescent Moon in a dark sky and you can often make out the rest of
                its disc, glowing a faint grey: {k:earthshine}. Sunlight bounces off the Earth,
                lights the Moon's night side, and comes back to us. Seen from the Moon at new moon
                the Earth is nearly full and almost four times as wide as the Moon looks to us, so
                it lights the lunar night far more than our full Moon lights ours.

                Still, earthshine is only about **1/10,000** of sunlight on the Moon. To show it,
                this view is exposed **6 stops** brighter than usual: 2⁶ = 64 times the light. The
                sunlit crescent then gets 64 times too much and burns out to plain white. That is
                why every photograph of earthshine shows a blown-out crescent, and why your eye,
                which adapts to the dark part, sees the crescent glaring white beside it: "the old
                Moon in the new Moon's arms", as an old ballad has it.

                > Turn the exposure down to 0 and the night side disappears; up to 10 and even the
                rough maria show in earthshine.
                """)
                .watch(this::moonK)
                .unit(KMU)
                .cam("Moon", () -> camGoal)
                .exposure(() -> shineEv)
                .enter(() -> {
                    host.showOnly(null, "Earth"); host.setOrbits(false, true); host.setTime(0);
                    jumpTo(newMoonNear(secondsOf(2026, 10, 10)) + 2.6 * DAY);   // a waxing crescent, three days old
                    frameFromEarth();
                })
                .controls(c -> c.slider("Exposure", 0, 10, () -> shineEv, x -> shineEv = x,
                        x -> String.format("+%.1f stops (%,.0f× the light)", x, Math.pow(2, x))))
                .scene((r, hud, t) -> {
                    double now = host.simTime(), el = elongation(now), lit = (1 - Math.cos(Math.toRadians(el))) / 2;
                    double shine = earthshine(now);
                    hud.title("Earthshine", ACCENT);
                    hud.row("date", host.dateString());
                    hud.row("Moon's face lit by the Sun", String.format("%.0f%%", 100 * lit));
                    hud.row("Earth's face lit, seen from the Moon", String.format("%.0f%%", 100 * (1 - lit)), ACCENT);
                    hud.row("earthshine on the Moon", share(shine) + " of sunlight", ACCENT);
                    hud.row("exposure", signed("%+.1f stops", host.exposureEv()));
                    hud.formula("earthshine ≈ albedo(Earth) × (R(Earth) / d)² × phase ≈ 1/10,000 of sunlight");
                }));

        s.add(faceStep = step("The same face, always", """
                From Earth we always see the same face of the Moon: the "man in the Moon". That
                does not mean it doesn't spin. It spins **exactly once per orbit**, 27.3 days for
                each, so the same side keeps turning toward us. This is {k:synchronous rotation},
                and Earth's tides locked the Moon into it long ago.

                The red line points from the middle of the Moon's near side. The dashed line shows
                where that face would point if the Moon didn't spin at all: within two weeks we'd be
                looking at its far side.

                The spin is perfectly steady but the orbit is not a circle, so the Moon runs a
                little ahead and behind. The near side rocks a few degrees either way, the
                {k:libration}, and over a month we see 59% of the Moon's surface.

                > Switch to "From Earth" and watch the real Moon's craters stay put, rocking gently,
                while the phases sweep across them.
                """)
                .watch(() -> add(moonK(), scaleV(nearSide(host.simTime()), 30)))
                .unit(KMU)
                .cam("Earth", () -> camGoal)
                .enter(() -> {
                    host.showOnly(null, "Earth"); host.setOrbits(false, true); host.setTime(DAY);
                    host.goToUTC(2026, 10, 10, 12, 0);
                    sampleOrbit();
                    faceStep.follow = faceView == 1 ? "Moon" : "Earth";
                    tSpin0 = host.simTime(); markNoSpin = nearSide(tSpin0);
                })
                .live(() -> { if (faceView == 1) frameFromEarth(); else frameEarth(18); })
                .controls(c -> {
                    c.choices("View", new String[]{"From above", "From Earth"}, () -> faceView, k -> {
                        faceView = k;
                        faceStep.follow = k == 1 ? "Moon" : "Earth";
                    });
                    timeSlider(c, "days", DAY, 3);
                })
                .scene((r, hud, t) -> {
                    double now = host.simTime();
                    double[] e = earth(now), ek = scaleV(e, 1 / KMU), rel = moonRel(now), mk = moonK();
                    double[] near = nearSide(now);
                    if (faceView == 0) {
                        drawOrbit(r, ek);
                        r.ring(mk, 9, alpha(INK, 200), 1.6f);
                        r.ring(ek, 11, new Color(130, 180, 240, 200), 1.6f);
                        r.line(mk, add(mk, scaleV(near, 120)), PERI_C, 3f, false);
                        r.label(add(mk, scaleV(near, 132)), "near side", PERI_C, 11.5f, 0, 0);
                        r.line(mk, add(mk, scaleV(markNoSpin, 120)), alpha(INK, 170), 1.6f, true);
                        r.label(add(mk, scaleV(markNoSpin, 136)), "if it didn't spin", alpha(INK, 200), 11.5f, 0, 0);
                    }
                    double spun = (now - tSpin0) / SIDEREAL * 360;
                    double toEarth = eclLon(scaleV(rel, -1)), lib = Math.IEEEremainder(eclLon(near) - toEarth, 360);
                    hud.title("Spin and orbit", ACCENT);
                    hud.row("days since this step began", String.format("%.1f", (now - tSpin0) / DAY));
                    hud.row("turned on its axis", String.format("%.0f°", spun), PERI_C);
                    hud.row("one spin = one orbit", "27.3 days each");
                    hud.row("libration now (near side vs Earth)", signed("%+.1f°", lib));
                    hud.formula("spin period = orbit period: one face toward Earth");
                }));

        s.add(step("Why not an eclipse every month?", """
                At every new moon the Moon passes between the Earth and the Sun, so why isn't every
                new moon a solar eclipse? Because the Moon's orbit is tilted **5°** to the plane of
                Earth's orbit. Here you look at it edge-on: the line through the Earth is the
                direction of the Sun.

                At most new moons the Moon passes a little above or below the Sun line, and its
                shadow (dashed) misses the Earth. Only when new moon falls near one of the two
                places where the tilted orbit crosses the Sun line does the shadow land: about twice
                a year, in {k:eclipse seasons}. Full moons work the same way for lunar eclipses.

                > Pick a new moon. The inset lists every new moon of 2026, with how far the Moon was
                from the Sun line.
                """)
                .watch(this::moonK)
                .unit(KMU)
                .cam("Earth", () -> camGoal)
                .enter(() -> {
                    host.showOnly(null, "Earth"); host.setOrbits(false, true); host.setTime(0);
                    findNewMoons();
                    jumpTo(newMoonNear(secondsOf(NEW_MOON_DATES[pick][0], NEW_MOON_DATES[pick][1], NEW_MOON_DATES[pick][2])));
                    sampleOrbit(); frameSide(host.simTime());
                })
                .controls(c -> c.choices("New moon", NEW_MOONS, () -> pick, k -> {
                    pick = k;
                    glideToNewMoon(k);                                    // the months between go by on screen
                }))
                .scene((r, hud, t) -> {
                    double now = host.simTime();
                    double[] e = earth(now), ek = scaleV(e, 1 / KMU), rel = moonRel(now), mk = add(ek, scaleV(rel, 1 / KMU));
                    double[] sun = norm(scaleV(e, -1));
                    drawOrbit(r, ek);
                    r.line(add(ek, scaleV(sun, 470)), add(ek, scaleV(sun, -170)), alpha(SUN_C, 170), 1.4f, false);
                    r.label(add(ek, scaleV(sun, 470)), "toward the Sun", SUN_C, 12f, 0, -14);
                    r.ring(mk, 7, alpha(INK, 200), 1.4f);                                         // the sim draws both at true size
                    // The shadow runs straight back from the Moon, away from the Sun.
                    double[] q = add(mk, scaleV(sun, -dot(sub(ek, mk), scaleV(sun, -1)) - 60));
                    r.line(mk, q, alpha(INK, 190), 1.6f, true);
                    double beta = eclLat(rel);
                    boolean hits = Math.abs(beta) < ECLIPSE_LIMIT;
                    r.label(mk, String.format("Moon %.1f° %s the Sun line", Math.abs(beta), beta >= 0 ? "above" : "below"), INK, 12.5f, 0, beta >= 0 ? -20 : 24);
                    hud.title(hits ? "The shadow lands on Earth: an eclipse" : "The shadow misses Earth", hits ? SUN_C : DIM);
                    hud.row("date", host.dateString());
                    hud.row("Moon above / below the Sun line", signed("%+.2f°", beta), hits ? SUN_C : INK);
                    hud.row("needed for a solar eclipse", String.format("within about %.1f°", ECLIPSE_LIMIT));
                    hud.row("tilt of the Moon's orbit", "5.1°");
                    hud.inset("New moons of 2026", 230, 300, (g, b) -> {
                        g.setFont(LessonStudio.uiFont(Font.PLAIN, 11.5f));
                        for (int k = 0; k < 12; k++) {
                            boolean ecl = Math.abs(newMoonLat[k]) < ECLIPSE_LIMIT;
                            g.setColor(ecl ? SUN_C : DIM);
                            float y = (float) (b.y + 18 + k * 22);
                            g.drawString(dateOf(newMoonT[k]), b.x + 10, y);
                            g.drawString(signed("%+.1f°", newMoonLat[k]), b.x + 80, y);
                            if (ecl) g.drawString("eclipse", b.x + 140, y);
                        }
                    });
                }));

        s.add(step("The Moon in Earth's shadow", """
                On **March 3, 2026** the full Moon passes through the middle of Earth's shadow: a
                total lunar eclipse, seen from the Pacific side of the world. As the shadow creeps
                across, this view adapts as your eye or a camera on automatic would, opening up to
                keep the Moon in sight.

                Inside the dark core of the shadow, the {k:umbra}, no sunlight reaches the Moon
                directly. What does reach it has skimmed the edge of the Earth through its
                atmosphere: the light of every sunrise and sunset on Earth at once. The air bends it
                into the shadow and scatters the blue out of it on the way, so the eclipsed Moon
                turns red.

                That light is feeble. At mid-eclipse the middle of the Moon gets about
                **1/13,000** of full sunlight, so the exposure rises by about 13 stops
                (2¹³ = 8,192) to show it; a deeper eclipse, or one seen through a cloudier or
                dustier atmosphere, can be ten or a hundred times darker still. To an eye that
                didn't adapt, the Moon would all but vanish.

                > Time runs at 3 minutes per second. "Go to mid-eclipse" lets the clock run there;
                watch the exposure readout climb as the shadow covers the Moon.
                """)
                .watch(this::moonK)
                .unit(KMU)
                .cam("Moon", () -> camGoal)
                .autoExposure(0)
                .enter(() -> {
                    host.showOnly(null, "Earth"); host.setOrbits(false, true); host.setTime(180);
                    host.goToUTC(2026, 3, 3, 9, 30);
                    frameFromEarth();
                })
                .live(this::frameFromEarth)
                .controls(c -> {
                    timeSlider(c, "min", 60, 10);
                    c.button("Go to mid-eclipse (11:33 UTC)", () -> glideTo(secondsOf(ECL_MAX), 5));
                    c.button("Back to the start (09:30 UTC)", () -> glideTo(secondsOf(new int[]{2026, 3, 3, 9, 30}), 4));
                })
                .scene((r, hud, t) -> {
                    double now = host.simTime(), f = sunlightOnMoon(now);
                    String stage = now < secondsOf(ECL_U1) ? "before: in the faint outer shadow"
                            : now < secondsOf(ECL_U2) ? "partial: the umbra moving across"
                            : now < secondsOf(ECL_U3) ? "total: all of it in the umbra"
                            : now < secondsOf(ECL_U4) ? "partial: the umbra moving off" : "after";
                    hud.title("Total lunar eclipse, 2026 March 3", PERI_C);
                    hud.row("time", host.dateString());
                    hud.row("stage", stage, now >= secondsOf(ECL_U2) && now < secondsOf(ECL_U3) ? PERI_C : INK);
                    hud.row("sunlight on the Moon's centre", share(f), PERI_C);
                    hud.row("exposure (the eye opening up)", signed("%+.1f stops", host.exposureEv()));
                    hud.formula("+1 stop = 2× the light;   +13 stops ≈ 8,000×");
                }));

        s.add(step("Check: a first-quarter Moon", """
                Tonight the Moon is at **first quarter**: exactly half of its face is lit.
                """)
                .reviews("Phases: the Moon is always half lit")
                .unit(KMU)
                .cam("Earth", () -> camGoal)
                .enter(() -> { host.showOnly(null, "Earth"); host.setOrbits(false, true); host.setTime(0); sampleOrbit(); frameEarth(25); })
                .quiz("Seen from Earth, what angle separates the Moon from the Sun?", 2,
                      "At first quarter the Moon is a quarter of the way round its orbit from new moon, so the Sun and "
                    + "the Moon are 90° apart in our sky. We see half of the lit half: half the disc. It is high in the "
                    + "south at sunset.",
                      "0°: it's next to the Sun", "45°", "90°", "180°: it's opposite the Sun")
                .why("Next to the Sun, the Moon turns its dark side to us: that's new moon.",
                     "At 45° from the Sun we'd see a crescent, less than half the disc lit. Follow the Moon farther round its orbit in the scene.",
                     null,
                     "Opposite the Sun, the Moon shows us its whole lit side: that's full moon.")
                .scene((r, hud, t) -> drawOrbit(r, scaleV(earth(host.simTime()), 1 / KMU))));

        s.add(step("Check: eclipses and phases", """
                A solar eclipse needs the Moon's shadow to fall on Earth, and a lunar eclipse needs
                Earth's shadow to fall on the Moon.
                """)
                .reviews("Why not an eclipse every month?")
                .unit(KMU)
                .cam("Earth", () -> camGoal)
                .enter(() -> { host.showOnly(null, "Earth"); host.setOrbits(false, true); host.setTime(0); sampleOrbit(); frameEarth(25); })
                .quiz("At which phases can solar and lunar eclipses happen?", 0,
                      "A solar eclipse needs the Moon between the Sun and the Earth: new moon. A lunar eclipse needs the "
                    + "Earth between the Sun and the Moon: full moon. And only when that new or full moon falls near "
                    + "the Sun line, about twice a year.",
                      "Solar at new moon, lunar at full moon", "Solar at full moon, lunar at new moon",
                      "Both at any phase", "Both only at first quarter")
                .why(null,
                     "Swapped: at full moon the Moon is on the far side of Earth from the Sun, so it can't get in front of the Sun.",
                     "Sun, Earth and Moon have to line up for a shadow to land. At most phases the Moon is off to one side.",
                     "At first quarter the Moon is 90° from the Sun in our sky: nothing is in line to cast a shadow.")
                .scene((r, hud, t) -> drawOrbit(r, scaleV(earth(host.simTime()), 1 / KMU))));

        return new LessonStudio.LessonDef("Beginner", "Moon Phases and Eclipses",
                "Phases, the Moon's one face, and why eclipses are rare",
                "Follow the real Moon around the real Earth: see where its phases come from, why it always "
              + "shows us one face, and why only a couple of 2026's twelve new moons put a shadow on Earth.",
                new Color(220, 220, 235), s, _ -> { });
    }
}
