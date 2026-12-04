/**
 * Lighting in linear light, shared by the CPU sphere shaders and mirrored in
 * {@link GLSphereRenderer}'s GLSL.
 *
 * <p>Surface maps are sRGB-encoded photographs, so a map value is decoded to linear
 * reflectance before light multiplies it, and the lit result is encoded back for display.
 * Shading the encoded values directly (as the renderer used to) darkens the half-lit side
 * of a terminator far too fast: half the sunlight looked like a quarter.</p>
 *
 * <p>Radiance is expressed relative to the map: a texel lit by the full Sun overhead and seen
 * from overhead shows its map value. Brighter values (a limb under oblique Sun on a regolith
 * surface, an ocean glint, city lights) go through a shoulder that rolls them off smoothly to
 * white instead of clipping.</p>
 */
final class LinearLight {
    private LinearLight() { }

    /** Linear value of each 8-bit sRGB code. */
    static final float[] DECODE = new float[256];
    private static final int ENC_N = 16384;
    /** 8-bit sRGB code of linear value {@code i / (ENC_N − 1)}. */
    private static final byte[] ENCODE = new byte[ENC_N];
    static {
        for (int i = 0; i < 256; i++) DECODE[i] = (float) toLinear(i / 255.0);
        for (int i = 0; i < ENC_N; i++) ENCODE[i] = (byte) Math.round(255 * toSrgb(i / (double) (ENC_N - 1)));
    }

    /** sRGB transfer function, encoded → linear (IEC 61966-2-1). */
    static double toLinear(double c) {
        return c <= 0.04045 ? c / 12.92 : Math.pow((c + 0.055) / 1.055, 2.4);
    }

    /** sRGB transfer function, linear → encoded. */
    static double toSrgb(double x) {
        return x <= 0.0031308 ? 12.92 * x : 1.055 * Math.pow(x, 1 / 2.4) - 0.055;
    }

    /** Where the highlight shoulder starts: below it linear values pass unchanged. */
    static final double KNEE = 0.9;

    /**
     * The display curve on linear values: identity up to {@link #KNEE}, then an exponential
     * shoulder with matching slope that approaches 1 (white) without ever clipping.
     */
    static double tone(double x) {
        if (x <= KNEE) return x;
        double w = 1 - KNEE;
        return KNEE + w * (1 - Math.exp(-(x - KNEE) / w));
    }

    /** 8-bit display code of linear value {@code x}: shoulder, then sRGB encoding. */
    static int encode(double x) {
        if (x <= 0) return 0;
        if (x > KNEE) x = tone(x);
        return ENCODE[(int) (x * (ENC_N - 1) + 0.5)] & 0xFF;
    }

    /** 8-bit sRGB code of linear value {@code x} ∈ [0, 1], with no shoulder (for map texels). */
    static int toCode(double x) {
        if (x <= 0) return 0;
        if (x >= 1) return 255;
        return ENCODE[(int) (x * (ENC_N - 1) + 0.5)] & 0xFF;
    }

    /** Packed RGB display colour of linear (r, g, b). */
    static int encodeRGB(double r, double g, double b) {
        return (encode(r) << 16) | (encode(g) << 8) | encode(b);
    }

    /** Packed RGB colour {@code rgb} with its linear values scaled by {@code k}. */
    static int scaleRGB(int rgb, double k) {
        return encodeRGB(DECODE[(rgb >> 16) & 0xFF] * k, DECODE[(rgb >> 8) & 0xFF] * k, DECODE[rgb & 0xFF] * k);
    }

    // --- photometry ---------------------------------------------------------------------------

    /**
     * The weight {@code L} of the lunar-Lambert photometric function at phase angle {@code g}
     * (radians), from McEwen's fit to the Moon: L(g) = 1 − 0.019 g + 2.42e−4 g² − 1.46e−6 g³
     * with g in degrees (the constants of USGS ISIS's LunarLambertMcEwen). L = 1 is pure
     * Lommel–Seeliger (no limb darkening at full phase), L = 0 is Lambert.
     */
    static double lunarL(double gRad) {
        double g = Math.toDegrees(gRad);
        double l = 1 + g * (-0.019 + g * (2.42e-4 - g * 1.46e-6));
        return l < 0 ? 0 : l > 1 ? 1 : l;
    }

    /**
     * The brightness of airless regolith at phase angle {@code g} (radians) relative to what the
     * lunar-Lambert function alone gives, 1 at full phase. Disc-integrated, a lunar-Lambert Moon
     * returns 0.24 of its full-phase light at quarter phase, the real Moon 0.09: its rough,
     * porous surface hides more and more of itself in its own shadows as the phase opens (and
     * brightens sharply toward full, the opposition surge its geometric albedo includes). So the
     * function sets the shading across the disc and this factor its overall level, the ratio of
     * the Moon's measured phase curve, 0.026 g + 4·10⁻⁹ g⁴ magnitudes (g in degrees; Allen's
     * Astrophysical Quantities), to the function's own disc integral. Mercury's measured curve
     * (Mallama et al. 2002) runs about a quarter below the Moon's from 15° to 135° (its surge at
     * full is sharper); the Moon's stands for it and for the airless moons.
     */
    static double regolithPhase(double gRad) {
        double x = Math.max(0, Math.min(Math.PI, gRad)) / Math.PI * (PHASE_N - 1);
        int i = Math.min(PHASE_N - 2, (int) x);
        double f = x - i;
        return REGOLITH_PHASE[i] * (1 - f) + REGOLITH_PHASE[i + 1] * f;
    }

    private static final int PHASE_N = 181;
    private static final double[] REGOLITH_PHASE = new double[PHASE_N];
    static {
        final int N = 96;
        for (int k = 0; k < PHASE_N; k++) {
            double g = Math.PI * k / (PHASE_N - 1), deg = Math.toDegrees(g);
            double lx = Math.sin(g), lz = Math.cos(g), L = lunarL(g), sum = 0;
            for (int j = 0; j < N; j++)                          // ∫ over the unit disc, / π
                for (int i = 0; i < N; i++) {
                    double u = (i + 0.5) * 2.0 / N - 1, v = (j + 0.5) * 2.0 / N - 1, rr = u * u + v * v;
                    if (rr >= 1) continue;
                    double nz = Math.sqrt(1 - rr);
                    sum += photometric(u * lx + nz * lz, nz, L);
                }
            double model = sum * 4.0 / (N * N) / Math.PI;
            double moon = Math.pow(10, -0.4 * (0.026 * deg + 4e-9 * deg * deg * deg * deg));
            REGOLITH_PHASE[k] = model > 1e-9 ? Math.min(1, moon / model) : 0;
        }
        REGOLITH_PHASE[0] = 1;
    }

    /**
     * Radiance factor of a surface lit at incidence cosine {@code mu0} and seen at emission
     * cosine {@code mu}, relative to normal light and view: the lunar-Lambert function
     * {@code 2L·μ0/(μ0+μ) + (1−L)·μ0}. With {@code L = 0} this is Lambert's {@code μ0}; regolith
     * (the Moon, Mercury, airless moons) is near Lommel–Seeliger, so its full disc looks flat,
     * not shaded like a ball.
     */
    static double photometric(double mu0, double mu, double L) {
        if (mu0 <= 0) return 0;
        if (L <= 0) return mu0;
        if (mu < 0) mu = 0;
        return 2 * L * mu0 / (mu0 + mu) + (1 - L) * mu0;
    }

    /**
     * Mean-square wave slope of the open ocean for a 7 m/s wind, from Cox &amp; Munk's
     * isotropic fit σ² = 0.003 + 0.00512·W.
     */
    static final double OCEAN_SLOPE2 = 0.003 + 0.00512 * 7.0;

    /**
     * Sunglint off the ocean as a radiance factor (I/F, as {@link #photometric}): the Sun mirrored
     * by the wave facets whose normal is the half vector between Sun and viewer. With facet tilt β
     * (cos β = {@code ndoth}) the facets' slope density is p = exp(−tan²β/σ²)/(πσ²) (Cox &amp; Munk),
     * each reflects the Fresnel share ρ of water (Schlick, F₀ = 0.02, at the facet's incidence
     * cos = {@code ldoth}), and I/F = π·ρ·p / (4·μ·cos⁴β). Straight down at the glint centre that is
     * about 0.13: a broad, soft patch some tens of degrees across, not a white pin-point.
     */
    static double oceanGlint(double ndoth, double ldoth, double mu) {
        if (ndoth <= 0 || ldoth <= 0) return 0;
        double c2 = ndoth * ndoth, t = (1 - c2) / (c2 * OCEAN_SLOPE2);
        if (t > 30) return 0;
        double p = Math.exp(-t) / (Math.PI * OCEAN_SLOPE2);
        double m = 1 - ldoth, m2 = m * m;
        double rho = 0.02 + 0.98 * m2 * m2 * m;
        return Math.PI * rho * p / (4 * Math.max(mu, 0.05) * c2 * c2);
    }

    /**
     * Solar limb darkening, I(μ)/I(centre) = (2 + 3μ)/5 — the Eddington approximation for a grey
     * atmosphere in radiative equilibrium, close to the Sun's measured visible profile (the
     * limb is about 40% of the centre's brightness).
     */
    static double sunLimb(double mu) {
        return (2 + 3 * Math.max(0, mu)) / 5;
    }

    /**
     * Phase function of a Lambert sphere, normalised to 1 at full phase:
     * Φ(α) = (sin α + (π − α) cos α) / π.
     */
    static double lambertPhase(double alpha) {
        return (Math.sin(alpha) + (Math.PI - alpha) * Math.cos(alpha)) / Math.PI;
    }
}
