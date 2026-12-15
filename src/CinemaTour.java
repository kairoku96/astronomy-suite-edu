import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * A tour of coming events: each event the {@link EventFinder} finds becomes a short shot, played
 * one after another in the cinema. Every shot is the event as it happens — the bodies where the
 * ephemerides put them on that date — framed the way the event is best seen:
 *
 * <ul>
 *   <li><b>Lunar eclipse</b> — the Moon from near Earth through four hours round the full Moon,
 *       auto exposure following it down into the red light of the umbra.</li>
 *   <li><b>Solar eclipse</b> — Earth from the sunward side as the Moon's shadow crosses it.</li>
 *   <li><b>Transit</b> — the Sun through a narrow lens from just above Earth, the planet's dark
 *       disc crossing it over six hours.</li>
 *   <li><b>Opposition, greatest elongation</b> — the planet up close, from where Earth sees it,
 *       then a dolly zoom back to Earth: the eye travels the whole distance while the lens
 *       narrows to keep the planet the same size, so it ends as Earth's own telescopic view of
 *       it, phase and all.</li>
 *   <li><b>Close conjunction</b> — the two planets through Earth's telescope over four days as
 *       they pass (none nearer the Sun than {@link #MIN_ELONGATION}°, lost in its glare), exposed
 *       five stops over the meter for the fainter planet (held under the highlight ceiling),
 *       as such pairs are photographed; a
 *       planet too small to show a disc there is a point of its true light.</li>
 * </ul>
 * Solar conjunctions (behind the Sun), occultations (seen only from part of Earth) and meteor
 * showers (no meteors are drawn) are left out.
 */
final class CinemaTour {
    private CinemaTour() { }

    /** Seconds each shot lasts. */
    static final double SHOT_S = 14;

    /**
     * The events that make shots, at most {@code max} of them, played in time order. When there
     * are more, the rarer kinds go first (eclipses and transits, then oppositions and close
     * pairings, then elongations), and each event title only once (Mercury's elongations come
     * round every few months), so the tour isn't the next few weeks of whatever is commonest.
     */
    static List<CinemaMode.Shot> shots(List<EventFinder.Found> events, int max) {
        List<EventFinder.Found> picked = new ArrayList<>();
        java.util.Set<String> titles = new java.util.HashSet<>();
        for (EventFinder.Found e : events)
            if (script(e) != null && titles.add(e.title())) picked.add(e);
        picked.sort(java.util.Comparator.comparingInt(CinemaTour::rank).thenComparingDouble(EventFinder.Found::sim));
        if (picked.size() > max) picked = new ArrayList<>(picked.subList(0, max));
        picked.sort(java.util.Comparator.comparingDouble(EventFinder.Found::sim));
        List<CinemaMode.Shot> out = new ArrayList<>();
        for (EventFinder.Found e : picked) {
            String name = "tour-" + Cinematic.isoDate(e.sim()).substring(0, 10) + "-" + slug(e.title());
            Cinematic.Script sc = Cinematic.parse(script(e), name);
            sc.name = name;
            out.add(new CinemaMode.Shot(sc, null, e.title(), CinemaMode.date(e.sim()).substring(0, 16) + " UTC — " + e.detail()));
        }
        return out;
    }

    /** Which kinds of event the tour keeps first when there are too many (lower first). */
    private static int rank(EventFinder.Found e) {
        return switch (e.kind()) {
            case ECLIPSE, TRANSIT -> 0;
            case OPPOSITION, CONJUNCTION -> 1;
            default -> 2;
        };
    }

    /** No pairing nearer the Sun than this (degrees) is shot: it is lost in the Sun's glare. */
    static final double MIN_ELONGATION = 15;

    /** The script for one event, or null for an event the tour leaves out. */
    static String script(EventFinder.Found e) {
        double t = e.sim();
        String title = e.title();
        StringBuilder b = new StringBuilder(Cinematic.header(title + ", " + CinemaMode.date(t).substring(0, 16) + " UTC"));
        switch (e.kind()) {
            case ECLIPSE -> {
                if (title.startsWith("Lunar")) {
                    b.append("start ").append(Cinematic.isoDate(t - 2 * 3600)).append("\nadapt 0.6\nsky camera\n\n");
                    b.append("at 0  target Moon span 3.2 R yaw sun+4 pitch 84 exposure auto\n");
                    b.append(at(SHOT_S)).append("date +4h span 2.9 R yaw sun+6\n");
                } else {
                    b.append("start ").append(Cinematic.isoDate(t - 2.5 * 3600)).append("\n\n");
                    b.append("at 0  target Earth span 2.7 R yaw sun+0 pitch 84 exposure 0\n");
                    b.append(at(SHOT_S)).append("date +5h span 2.5 R yaw sun+3\n");
                }
            }
            case TRANSIT -> {
                b.append("start ").append(Cinematic.isoDate(t - 3 * 3600)).append("\nsky camera\n\n");
                b.append("at 0  target Sun from Earth alt 1 R fov 0.8 exposure auto\n");
                b.append(at(SHOT_S)).append("date +6h\n");
            }
            case OPPOSITION, ELONGATION -> {
                int i = planet(e.target());
                if (i < 0) return null;
                dollyHome(b, i, t);
            }
            case CONJUNCTION -> {
                if (!title.startsWith("Conjunction — ")) return null;         // a planet with the Sun
                double sep = separationDeg(e.detail());
                if (!(sep < 1.5) || !(fromSunDeg(e.detail()) >= MIN_ELONGATION)) return null;
                double fov = Math.max(0.25, 2.6 * sep);
                b.append("start ").append(Cinematic.isoDate(t - 2 * 86400)).append("\nsky camera\n\n");
                b.append("at 0  target ").append(e.target()).append(" from Earth alt 1 R fov ")
                        .append(Cinematic.num(fov, 3)).append(" exposure auto+5\n");
                b.append(at(SHOT_S)).append("date +4d\n");
                // Both planets are points of the stars' spread there, in their true brightness
                // ratio. The meter reads the brighter one's spread, which puts its peak at about
                // 3% of white; five stops more bring that peak just under white, the most the
                // fainter one can be shown without the brighter one burning out. Where a planet
                // shows a disc (Jupiter, in a narrow field), the highlight ceiling holds the
                // exposure lower (Cinematic.AutoExposure.ceiling), so the disc is not burnt white.
            }
            default -> { return null; }
        }
        return b.toString();
    }

    /**
     * The planet close up from Earth's side, then the dolly zoom home: the span held, the eye
     * carried back to Earth and the lens narrowed to match, on a steady clock over a day.
     */
    private static void dollyHome(StringBuilder b, int i, double t) {
        double[] S = EventFinder.states(t);
        double[] p = {S[6 * i], S[6 * i + 1], S[6 * i + 2]}, e = {S[12], S[13], S[14]};
        double[] v = {e[0] - p[0], e[1] - p[1], e[2] - p[2]};                 // planet → Earth
        double d = Math.sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2]);
        // Earth's bearing round from the Sun as seen from the planet (counter-clockwise), and the
        // pitch it is seen at: the same view the last key has, so the move is a straight pull back.
        double phi = Math.toDegrees(Math.atan2(v[1], v[0]) - Math.atan2(-p[1], -p[0]));
        double pitch = Math.toDegrees(Math.acos(v[2] / d));
        double R = SolarSystemSimulation.bodyRadiusM(i);
        double spanR = i == 5 ? 6 : 3.4;                                       // Saturn's rings in the frame
        double fov = 2 * Math.toDegrees(Math.atan(spanR * R / (2 * d * Astro.AU_M)));
        String name = EventFinder.PLANETS[i];
        b.append("start ").append(Cinematic.isoDate(t - 12 * 3600)).append("\nsky camera\n\n");
        b.append(String.format(Locale.ROOT, "at 0  target %s span %s R yaw sun%+.1f pitch %.1f exposure auto%n",
                name, Cinematic.num(spanR, 1), Math.IEEEremainder(phi, 360) + 25, pitch));
        b.append(String.format(Locale.ROOT, "at 5  yaw sun%+.1f%n", Math.IEEEremainder(phi, 360)));
        b.append(at(SHOT_S)).append("from Earth alt 1 R fov ").append(Cinematic.num(fov, 6)).append(" date +1d\n");
    }

    private static String at(double s) { return String.format(Locale.ROOT, "at %-3s ", Cinematic.num(s, 1)); }

    private static int planet(String name) {
        for (int i = 0; i < EventFinder.PLANETS.length; i++) if (EventFinder.PLANETS[i].equalsIgnoreCase(name)) return i;
        return -1;
    }

    /** "0.42° apart …" → 0.42. */
    private static double separationDeg(String detail) {
        int k = detail.indexOf('°');
        if (k < 0) return Double.NaN;
        try { return Double.parseDouble(detail.substring(0, k).trim()); }
        catch (NumberFormatException x) { return Double.NaN; }
    }

    /** "… 24° from the Sun." → 24. */
    private static double fromSunDeg(String detail) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("([0-9.]+)° from the Sun").matcher(detail);
        return m.find() ? Double.parseDouble(m.group(1)) : Double.NaN;
    }

    private static String slug(String s) {
        return s.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("(^-|-$)", "");
    }
}
