/**
 * The Sun's photosphere as it looks in white light, for both renderers.
 *
 * <p><b>Brightness.</b> The renderer's linear unit is the radiance of a white diffuse surface in
 * full sunlight at 1 AU, E/π. The Sun's disc has radiance E/Ω with Ω = π (R☉/AU)², so its mean
 * radiance is {@link #RADIANCE} = (AU/R☉)² ≈ 46 000 units, the same from anywhere. Any exposure
 * that shows a sunlit planet turns the disc white; only an exposure some 15 stops lower shows
 * its surface (see the Sun metering in SolarSystemSimulation).
 *
 * <p><b>Limb darkening and colour.</b> Toward the limb the line of sight reaches unit optical
 * depth higher up, in cooler gas. In a grey atmosphere (Eddington approximation)
 * T⁴(τ) = ¾ T_eff⁴ (τ + ⅔), and the intensity leaving at μ = cos θ is about the Planck
 * radiance at τ = μ (Eddington–Barbier). Through the CIE colour-matching functions this gives
 * each sRGB channel its own darkening: at 550 nm I(0.1)/I(1) = 0.40 and I(0.5)/I(1) = 0.67
 * (measured: 0.37 and 0.66, Neckel &amp; Labs 1994), stronger in blue, weaker in red, so the
 * limb is dimmer and redder. The colours are balanced to D65, as the stars' are (see
 * {@link SkyLight#blackbody}), so the disc is the faintly warm white of a 5772 K star, as it
 * looks from space.
 *
 * <p><b>Granulation.</b> Convection cells of about 1.3 Mm (≈ 1.8″ from Earth): bright rising
 * granules, each its own brightness, between dark sinking lanes about a quarter of a cell wide,
 * with an rms contrast of about 12 % at disc centre, falling toward the limb. Drawn as cellular
 * noise of that size in the Sun's own frame (it turns with it) and faded out where a cell is
 * smaller than a pixel, where it averages to the mean.
 */
final class SolarDisc {

    static final double T_EFF = 5772;
    /** Mean radiance of the disc in the renderer's linear unit: (AU / R☉)². */
    static final double RADIANCE = Math.pow(1.495978707e11 / 6.957e8, 2);
    /** Granulation cells per solar radius (R☉ / 1.3 Mm). */
    static final double GRANULE_FREQ = 6.957e8 / 1.3e6;
    /** RMS intensity contrast of the granulation at disc centre. */
    static final double GRANULE_CONTRAST = 0.12;
    // Mean and standard deviation of the cell profile (see granulation) over the noise
    // (measured at 3·10⁵ points), to give it zero mean and the contrast above.
    private static final double S_MEAN = 0.4859, S_STD = 0.3861;

    /** Limb darkening table: N + 1 samples of μ from 0 to 1, linear RGB, disc mean luminance 1. */
    static final int N = 16;
    static final float[] LIMB = new float[3 * (N + 1)];
    static {
        double[] raw = new double[3 * (N + 1)], rgb = new double[3];
        for (int i = 0; i <= N; i++) {
            double mu = i / (double) N;
            double t = T_EFF * Math.pow(0.75 * (mu + 2.0 / 3), 0.25);
            double lum = SkyLight.blackbody(t, rgb);
            for (int c = 0; c < 3; c++) raw[3 * i + c] = rgb[c] * lum;
        }
        // The disc's mean luminance, 2 ∫ Y(μ) μ dμ (trapezoid; the table is smooth), to 1.
        double m = 0;
        for (int i = 0; i < N; i++) {
            double m0 = i / (double) N, m1 = (i + 1) / (double) N;
            double y0 = 0.2126 * raw[3 * i] + 0.7152 * raw[3 * i + 1] + 0.0722 * raw[3 * i + 2];
            double y1 = 0.2126 * raw[3 * i + 3] + 0.7152 * raw[3 * i + 4] + 0.0722 * raw[3 * i + 5];
            m += (y0 * m0 + y1 * m1) / N;                               // 2 · ½ · (f0 + f1) · Δμ
        }
        for (int i = 0; i < 3 * (N + 1); i++) LIMB[i] = (float) (raw[i] / m);
    }

    private SolarDisc() {}

    /** Radiance (linear RGB, disc mean luminance 1) leaving the photosphere at μ = cos θ. */
    static void limb(double mu, double[] out) {
        double x = Math.max(0, Math.min(1, mu)) * N;
        int i = Math.min(N - 1, (int) x);
        double f = x - i;
        for (int c = 0; c < 3; c++) out[c] = LIMB[3 * i + c] * (1 - f) + LIMB[3 * i + 3 + c] * f;
    }

    /**
     * Granulation's brightness factor (mean 1) at the point (x, y, z) of the unit sphere in the
     * Sun's frame, where μ = cos θ and the disc's radius is {@code radPx} pixels.
     */
    static double granulation(double x, double y, double z, double mu, double radPx) {
        // A cell is 1/GRANULE_FREQ of the radius; foreshortened by μ toward the limb.
        double cellPx = radPx * Math.max(mu, 0.05) / GRANULE_FREQ;
        double vis = smoothstep(1.0, 4.0, cellPx);
        if (vis <= 0) return 1;
        double px = x * GRANULE_FREQ, py = y * GRANULE_FREQ, pz = z * GRANULE_FREQ;
        double bx = Math.floor(px), by = Math.floor(py), bz = Math.floor(pz);
        double f1 = 9, f2 = 9, own = 0;
        double[] h = new double[3];
        for (int dz = -1; dz <= 1; dz++)
            for (int dy = -1; dy <= 1; dy++)
                for (int dx = -1; dx <= 1; dx++) {
                    double cx = bx + dx, cy = by + dy, cz = bz + dz;
                    hash(cx, cy, cz, h);
                    double ex = cx + h[0] - px, ey = cy + h[1] - py, ez = cz + h[2] - pz;
                    double d = Math.sqrt(ex * ex + ey * ey + ez * ez);
                    if (d < f1) { f2 = f1; f1 = d; own = h[2]; } else if (d < f2) f2 = d;
                }
        // A dome over each granule (brightest at its centre, F1/F2 = 0), dark lanes where two
        // cells meet (F1/F2 = 1), and each granule its own brightness.
        double s = smoothstep(0, 0.5, 1 - f1 / f2) * (0.75 + 0.5 * own);
        return 1 + vis * GRANULE_CONTRAST * mu * (s - S_MEAN) / S_STD;
    }

    /** A cell's feature point in [0, 1)³ (Hoskins' "hash without sine", as in the shader). */
    static void hash(double x, double y, double z, double[] out) {
        double a = fract(x * 0.1031), b = fract(y * 0.1030), c = fract(z * 0.0973);
        double d = a * (b + 33.33) + b * (a + 33.33) + c * (c + 33.33);
        a += d; b += d; c += d;
        out[0] = fract((a + b) * c);
        out[1] = fract((a + a) * b);
        out[2] = fract((b + a) * a);
    }

    private static double fract(double v) { return v - Math.floor(v); }

    private static double smoothstep(double e0, double e1, double x) {
        double t = Math.max(0, Math.min(1, (x - e0) / (e1 - e0)));
        return t * t * (3 - 2 * t);
    }

    /** The shader's version of {@link #limb} and {@link #granulation} (GLSL 1.20). */
    static final String GLSL =
        "uniform vec3 uLimb[" + (N + 1) + "];\n" +
        "vec3 sunLimb(float mu){\n" +
        "  float x = clamp(mu, 0.0, 1.0) * " + N + ".0;\n" +
        "  int i = int(min(x, " + (N - 1) + ".0));\n" +
        "  return mix(uLimb[i], uLimb[i + 1], x - float(i));\n" +
        "}\n" +
        "vec3 sunHash(vec3 p){\n" +
        "  vec3 p3 = fract(p * vec3(0.1031, 0.1030, 0.0973));\n" +
        "  p3 += dot(p3, p3.yxz + 33.33);\n" +
        "  return fract((p3.xxy + p3.yxx) * p3.zyx);\n" +
        "}\n" +
        "float sunGranulation(vec3 q, float mu, float radPx){\n" +
        "  float cellPx = radPx * max(mu, 0.05) / " + (float) GRANULE_FREQ + ";\n" +
        "  float vis = smoothstep(1.0, 4.0, cellPx);\n" +
        "  if (vis <= 0.0) return 1.0;\n" +
        "  vec3 p = q * " + (float) GRANULE_FREQ + ";\n" +
        "  vec3 b = floor(p);\n" +
        "  float f1 = 9.0, f2 = 9.0, own = 0.0;\n" +
        "  for (int dz = -1; dz <= 1; dz++) for (int dy = -1; dy <= 1; dy++) for (int dx = -1; dx <= 1; dx++){\n" +
        "    vec3 c = b + vec3(float(dx), float(dy), float(dz));\n" +
        "    vec3 h = sunHash(c);\n" +
        "    float d = length(c + h - p);\n" +
        "    if (d < f1){ f2 = f1; f1 = d; own = h.z; } else if (d < f2) f2 = d;\n" +
        "  }\n" +
        "  float s = smoothstep(0.0, 0.5, 1.0 - f1 / f2) * (0.75 + 0.5 * own);\n" +
        "  return 1.0 + vis * " + (float) GRANULE_CONTRAST + " * mu * (s - " + (float) S_MEAN + ") / " + (float) S_STD + ";\n" +
        "}\n";
}
