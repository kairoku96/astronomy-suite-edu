import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Sunlight bent into Earth's shadow by Earth's atmosphere: why a totally eclipsed Moon is not
 * black but dim and red.
 *
 * <p>A ray from the Sun that skims Earth's limb, its lowest point h above the ground, is refracted
 * twice (in and out) by the air and turned toward the shadow's axis through an angle
 * δ(h) = (n₀ − 1) √(2π R / H) e^(−h/H), about 70′ at the ground (twice the 35′ refraction at the
 * horizon), with H the air's density scale height. At distance D behind Earth it lands
 * s(h) = R + h − D δ(h) from the axis: at the Moon's distance the rays through the lowest few
 * kilometres cross the axis, and those above about 12 km don't reach the umbra at all. On the
 * way it is dimmed along the whole tangent path by the same gas, aerosol and ozone as the
 * atmosphere drawn over Earth's disc ({@link Atmosphere}): reddened by Rayleigh scattering,
 * with a bluer fringe at the umbra's edge where the ray crosses the ozone layer (Chappuis
 * absorption) above most of the air. Clouds block the lowest rays: the model puts tops anywhere
 * up to 12 km over a share of the limb.</p>
 *
 * <p>The light of a ring of limb [h, h + dh] spreads over the ring of radius |s(h)|, so the
 * irradiance for a point Sun is the ratio of their areas times the transmittance; tallied in
 * radial bins it stays finite at the axis, where light from the whole limb converges. The Sun's
 * disc, limb-darkened, then blurs that profile: each point of the disc casts it about its own
 * axis, offset by D times its angle from the Sun's centre.</p>
 *
 * <p>Light passing higher than {@link #H_TOP_KM} is neither bent nor dimmed noticeably, so it is
 * left to the plain geometric shadow, cast by a sphere that much larger than Earth; the two
 * together give the full light in the shadow.</p>
 */
final class UmbraLight {
    private UmbraLight() { }

    /** Earth's mean radius, km. */
    static final double R_KM = 6371.0;
    /** Above this height rays pass straight: the geometric shadow is cast by R + H_TOP. */
    static final double H_TOP_KM = 60.0;
    /** Refractivity of air at the surface (n₀ − 1, 15 °C, 1013 hPa) and its density scale height (km). */
    static final double REFRACTIVITY = 2.78e-4, H_DENSITY_KM = 8.0;
    /** Share of the limb with cloud, and the highest cloud tops (km): tops spread evenly below it. */
    static final double CLOUD_COVER = 0.6, CLOUD_TOP_KM = 12.0;
    /** The table runs from the axis out to this many Earth radii. */
    static final double RHO_MAX = 1.3;
    static final int N = 128;

    /** Irradiance in the shadow (RGB, relative to full sunlight) against distance from its axis. */
    static final class Table {
        final float[] rgb = new float[N * 3];

        /** At {@code rho} Earth radii from the axis, into out[0..2]. */
        void at(double rho, double[] out) {
            double x = rho / RHO_MAX * (N - 1);
            if (!(x < N - 1)) { out[0] = out[1] = out[2] = 0; return; }
            if (x < 0) x = 0;
            int i = (int) x;
            double f = x - i;
            for (int c = 0; c < 3; c++) out[c] = rgb[3 * i + c] + (rgb[3 * i + 3 + c] - rgb[3 * i + c]) * f;
        }
    }

    private static final Map<Long, Table> CACHE = new LinkedHashMap<>(16, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<Long, Table> e) { return size() > 8; }
    };

    /**
     * The table for a body {@code dKm} behind Earth's centre (along the shadow axis) and a Sun of
     * angular radius {@code sunAlpha} (rad). Rounded to 0.2% in distance and 1% in the Sun's size,
     * well inside how much either changes across the Moon.
     */
    static synchronized Table earth(double dKm, double sunAlpha) {
        long kd = Math.round(Math.log(dKm) / 0.002), ka = Math.round(Math.log(sunAlpha) / 0.01);
        long key = kd * 100_000 + ka;
        Table t = CACHE.get(key);
        if (t == null) {
            t = build(Math.exp(kd * 0.002), Math.exp(ka * 0.01));
            CACHE.put(key, t);
        }
        return t;
    }

    /** Total grazing refraction (rad) of a ray whose lowest point is h km up. */
    static double deflection(double hKm) {
        return REFRACTIVITY * Math.sqrt(2 * Math.PI * (R_KM + hKm) / H_DENSITY_KM) * Math.exp(-hKm / H_DENSITY_KM);
    }

    /** Share of the limb at height h (km) that cloud blocks. */
    static double cloud(double hKm) {
        return hKm >= CLOUD_TOP_KM ? 0 : CLOUD_COVER * (1 - hKm / CLOUD_TOP_KM);
    }

    /** Transmittance (RGB) of the whole tangent path with lowest point h km up, clouds included. */
    static void grazing(Atmosphere air, double hKm, double[] out) {
        double[] cs = new double[air.sp.length];
        air.rayColumn(1 + hKm / R_KM, 0, cs);      // tangent point to space: half the path
        double clear = 1 - cloud(hKm);
        for (int c = 0; c < 3; c++) {
            double od = 0;
            for (int s = 0; s < cs.length; s++) od += air.k[s][c] * 2 * cs[s];
            out[c] = clear * Math.exp(-od);
        }
    }

    /** Grazing transmittance at heights (i + 0.5)·H_TOP/NH_T, i < NH_T (RGB); see {@link #grazing}. */
    private static final int NH_T = 1200;
    private static float[] grazingTable;

    private static float[] grazingTable() {
        if (grazingTable == null) {
            Atmosphere air = Atmosphere.forPlanet(2);
            float[] g = new float[NH_T * 3];
            double[] tr = new double[3];
            for (int i = 0; i < NH_T; i++) {
                grazing(air, (i + 0.5) * H_TOP_KM / NH_T, tr);
                for (int c = 0; c < 3; c++) g[3 * i + c] = (float) tr[c];
            }
            grazingTable = g;
        }
        return grazingTable;
    }

    private static Table build(double dKm, double sunAlpha) {
        float[] gt = grazingTable();
        // 1. Point Sun: tally each limb ring's light into radial bins where it lands.
        int bins = 1024;
        double binKm = RHO_MAX * R_KM / bins;
        double[][] e = new double[3][bins];
        int nh = 12000;
        double dh = H_TOP_KM / nh;
        double[] tr = new double[3];
        for (int i = 0; i < nh; i++) {
            double h = (i + 0.5) * dh;
            double x = h / H_TOP_KM * NH_T - 0.5;               // transmittance, interpolated in log
            int j = Math.max(0, Math.min(NH_T - 2, (int) Math.floor(x)));
            double f = Math.max(0, Math.min(1, x - j));
            for (int c = 0; c < 3; c++) {
                double a = Math.max(gt[3 * j + c], 1e-30f), b = Math.max(gt[3 * j + 3 + c], 1e-30f);
                tr[c] = a * Math.pow(b / a, f);
            }
            double s = Math.abs(R_KM + h - dKm * deflection(h));
            int b = (int) (s / binKm);
            if (b >= bins) continue;
            double flux = 2 * Math.PI * (R_KM + h) * dh;
            for (int c = 0; c < 3; c++) e[c][b] += flux * tr[c];
        }
        double[][] ip = new double[3][bins];
        for (int b = 0; b < bins; b++) {
            double area = Math.PI * binKm * binKm * ((b + 1.0) * (b + 1.0) - (double) b * b);
            for (int c = 0; c < 3; c++) ip[c][b] = e[c][b] / area;
        }
        // 2. The Sun's disc: average the profile cast about each point of it (limb-darkened).
        Table t = new Table();
        int nr = 16, na = 48;
        double wsum = 0;
        double[] wr = new double[nr], rr = new double[nr];
        for (int j = 0; j < nr; j++) {
            double u = (j + 0.5) / nr;                         // radius on the disc, 0 … 1
            rr[j] = u * sunAlpha * dKm;                        // offset of that ring's axis, km
            wr[j] = u * LinearLight.sunLimb(Math.sqrt(1 - u * u));
            wsum += wr[j] * na;
        }
        for (int i = 0; i < N; i++) {
            double rho = i * RHO_MAX / (N - 1) * R_KM;
            double r = 0, g = 0, b = 0;
            for (int j = 0; j < nr; j++)
                for (int a = 0; a < na; a++) {
                    double ang = 2 * Math.PI * (a + 0.5) / na;
                    double dx = rho - rr[j] * Math.cos(ang), dy = rr[j] * Math.sin(ang);
                    double x = Math.sqrt(dx * dx + dy * dy) / binKm - 0.5;
                    int k0 = Math.max(0, Math.min(bins - 2, (int) Math.floor(x)));
                    double f = Math.max(0, Math.min(1, x - k0));
                    r += wr[j] * (ip[0][k0] + (ip[0][k0 + 1] - ip[0][k0]) * f);
                    g += wr[j] * (ip[1][k0] + (ip[1][k0 + 1] - ip[1][k0]) * f);
                    b += wr[j] * (ip[2][k0] + (ip[2][k0 + 1] - ip[2][k0]) * f);
                }
            t.rgb[3 * i] = (float) (r / wsum);
            t.rgb[3 * i + 1] = (float) (g / wsum);
            t.rgb[3 * i + 2] = (float) (b / wsum);
        }
        return t;
    }
}
