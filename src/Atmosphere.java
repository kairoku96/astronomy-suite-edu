import java.util.stream.IntStream;

/**
 * A planet's atmosphere: sunlight scattered once by its gas (Rayleigh) and its aerosols or haze
 * (Henyey–Greenstein), and absorbed along the way, in a spherical shell over the body's mapped
 * surface. Shared by the GPU and CPU sphere renderers.
 *
 * <p>Everything is in the units of {@link LinearLight}: lengths in body radii (the mapped
 * surface is r = 1), light as radiance factor I/F, where a white Lambert surface lit and seen
 * from straight overhead is 1. The single-scattering radiance factor along a view ray is
 * {@code I/F = ¼ Σ_s ∫ ω_s σ_s(r) P_s(Θ) T_sun T_view ds} (phase functions normalised to a mean
 * of 1 over the sphere), integrated numerically. Seen from far away the view rays are parallel,
 * so a frame's scattering angle Θ is the same for every pixel and a pixel's sky depends only on
 * its distance b from the disc centre and its angle φ from the Sun's direction on screen:
 * {@link #slice} tabulates that 2-D function for one frame. From near the planet each ray has its
 * own Θ, and {@link #fan} gives tables over the range of Θ in view to read each ray at its own.</p>
 *
 * <p>The three colour channels are three wavelengths, the effective wavelengths of the linear
 * sRGB channels for sunlight: 645, 548 and 442 nm. They are where a λ⁻⁴·⁰⁸ Rayleigh optical depth,
 * weighted by a 5778 K Sun and the CIE 1931 observer and converted to sRGB, matches the band
 * average. Each species' channel optical depths below are band averages computed the same way.</p>
 *
 * <p>Not modelled: multiple scattering in the sky (good to a few per cent for Earth's gas, an
 * underestimate for thick hazes), light reflected by the ground back into the sky, refraction,
 * and the planet's oblateness.</p>
 */
final class Atmosphere {

    /** Effective wavelengths (nm) of the R, G, B channels; see the class comment. */
    static final double[] LAMBDA_NM = {645, 548, 442};

    /** Rayleigh optical depth per channel relative to 550 nm, for a λ⁻⁴·⁰⁸ cross-section. */
    private static final double[] RAYLEIGH_550 = {0.5233, 1.0147, 2.4404};

    /** Optical depth per channel relative to 550 nm for an Ångström exponent of 1.3 and 2. */
    private static final double[] ANGSTROM_1_3 = {0.8208, 1.0110, 1.3343};
    private static final double[] ANGSTROM_2 = {0.7351, 1.0151, 1.5551};

    /** Where the surface tables start, in cos(solar zenith): a little past the terminator. */
    static final double MU0_MIN = -0.02;

    /** One constituent: how it is spread with height, how much it scatters and absorbs, and how. */
    static final class Species {
        final double H, centre, halfWidth;   // radii: exponential scale height, or a tent profile
        final double[] tau;                  // vertical optical depth from r = 1 to space, per channel
        final double[] omega;                // single-scattering albedo per channel (0: an absorber)
        final double[] g;                    // Henyey–Greenstein asymmetry per channel; null = Rayleigh

        private Species(double H, double centre, double halfWidth, double[] tau, double[] omega, double[] g) {
            this.H = H; this.centre = centre; this.halfWidth = halfWidth;
            this.tau = tau; this.omega = omega; this.g = g;
        }

        /** Relative density at altitude {@code h} (radii). */
        double profile(double h) {
            if (halfWidth > 0) return Math.max(0, 1 - Math.abs(h - centre) / halfWidth);
            return Math.exp(-h / H);
        }

        boolean rayleigh() { return g == null; }
    }

    private static double[] scale(double[] rel, double tau550) {
        return new double[]{rel[0] * tau550, rel[1] * tau550, rel[2] * tau550};
    }
    private static double[] all(double v) { return new double[]{v, v, v}; }

    /** Gas: Rayleigh scattering with vertical optical depth {@code tau550} at 550 nm. */
    static Species gas(double radiusKm, double scaleKm, double tau550) {
        return new Species(scaleKm / radiusKm, 0, 0, scale(RAYLEIGH_550, tau550), all(1), null);
    }

    /** Aerosol or haze: exponential profile, per-channel optical depth, albedo and asymmetry. */
    static Species haze(double radiusKm, double scaleKm, double[] tau, double[] omega, double[] g) {
        return new Species(scaleKm / radiusKm, 0, 0, tau, omega, g);
    }

    // --- the atmospheres ------------------------------------------------------------------------

    private static final Atmosphere[] BY_PLANET = new Atmosphere[12];

    /**
     * The atmosphere of planet {@code i} (the simulation's planet index), or null if it has none
     * worth drawing.
     */
    static synchronized Atmosphere forPlanet(int i) {
        if (i < 0 || i >= BY_PLANET.length) return null;
        if (BY_PLANET[i] == null) BY_PLANET[i] = build(i);
        return BY_PLANET[i];
    }

    private static Atmosphere titan;

    /**
     * The atmosphere of moon {@code m} of planet {@code i}, or null: only Titan (Saturn's moon 0)
     * has one worth drawing.
     */
    static synchronized Atmosphere forMoon(int i, int m) {
        if (i != 5 || m != 0) return null;
        if (titan == null) {
            // Titan: N₂ (1.5 bar at the surface) carrying a thick photochemical (tholin) haze, which
            // is what is seen of the disc: its colour stands for the haze at optical depth ~1. Above
            // that, the upper haze to ~500 km (the detached layer): scale height ~65 km and, per
            // channel, Ångström ~2 extinction, single-scattering albedo falling into the blue and
            // strong forward scattering (Huygens DISR, Tomasko et al. 2008), so a back-lit Titan
            // wears a bright ring. Its optical depth above the seen level is taken as 0.5.
            double R = 2575;
            titan = new Atmosphere("Titan", 600 / R, true,
                    gas(R, 45, 0.02),
                    haze(R, 65, scale(ANGSTROM_2, 0.5), new double[]{0.95, 0.88, 0.65}, new double[]{0.65, 0.62, 0.58}));
        }
        return titan;
    }

    private static Atmosphere build(int i) {
        switch (i) {
            case 1: {   // Venus: the map is the cloud deck (~70 km); above it, CO₂ and the upper haze
                double R = 6052;
                return new Atmosphere("Venus", 40 / R, true,
                        // CO₂ at the cloud tops: ~37 mbar (VIRA, 70 km), cross-section ~2.5× air's.
                        gas(R, 4.5, 0.0063),
                        // Upper haze, 70–90 km: sulphuric-acid droplets of radius ~0.2–0.3 µm, scale
                        // height ~4 km (Venus Express occultations), optical depth 0.2–1 (Pioneer Venus).
                        haze(R, 4.0, scale(ANGSTROM_1_3, 0.2), all(1.0), all(0.7)));
            }
            case 2: {   // Earth: the map is the surface (Blue Marble, atmospherically corrected)
                double R = 6371;
                Atmosphere earth = new Atmosphere("Earth", 100 / R, false,
                        gas(R, 8.0, 0.0973),                                     // Bucholtz 1995: τ(550) = 0.0973
                        // Background aerosol: global-mean optical depth ~0.12 at 550 nm, Ångström 1.3,
                        // scale height ~1.2 km, single-scattering albedo ~0.94, asymmetry ~0.7.
                        haze(R, 1.2, scale(ANGSTROM_1_3, 0.12), all(0.94), all(0.7)),
                        // Stratospheric (Junge) aerosol: sulphuric-acid droplets, radius ~0.1–0.2 µm,
                        // in a layer about 10–30 km up. Background optical depth ~0.002–0.005 at
                        // 525 nm (SAGE II / GloSSAC, outside volcanic years), Ångström ~2, not
                        // absorbing, asymmetry ~0.65. Seen straight down it is nothing beside the
                        // gas, but along the limb its tangent path is ~50× longer, and it sits where
                        // that path's optical depth is near 1, so it is what lights the white band
                        // over the orange troposphere in photographs of sunrise from orbit, and it
                        // scatters forward: the limb is brightest beside the Sun.
                        new Species(0, 20 / R, 10 / R, scale(ANGSTROM_2, 0.003), all(1.0), all(0.65)),
                        // Ozone, 300 DU in a layer around 25 km: Chappuis-band absorption, which tints
                        // the twilight band blue.
                        new Species(0, 25 / R, 15 / R, new double[]{0.0396, 0.0262, 0.0005}, all(0), all(0)));
                // Light through the limb is bent and clouded as in the umbra's light (UmbraLight).
                earth.refractivity = UmbraLight.REFRACTIVITY;
                earth.refractH = UmbraLight.H_DENSITY_KM / R;
                earth.limbCloud = h -> UmbraLight.cloud(h * R);
                return earth;
            }
            case 3: {   // Mars: CO₂ (610 Pa) and suspended dust
                double R = 3390;
                return new Atmosphere("Mars", 80 / R, true,
                        gas(R, 11.1, 0.0025),
                        // Dust mixed through ~11 km scale height, optical depth ~0.4 in a clear season,
                        // radius ~1.5 µm (grey extinction); it absorbs blue (single-scattering albedo
                        // after Wolff et al. 2009) and scatters forward, more so in blue (MSL: g ≈ 0.67).
                        haze(R, 11.0, all(0.4), new double[]{0.97, 0.94, 0.81}, new double[]{0.63, 0.67, 0.70}));
            }
            case 4:     // Jupiter, Uranus, Neptune: H₂–He above the mapped cloud deck
                return new Atmosphere("Jupiter", 200 / 69911.0, true, gas(69911, 25, 0.05));
            case 5:
                // Saturn: H₂–He above the haze deck the map shows (~0.2 bar). Per bar, Rayleigh
                // optical depth scales with the column (1/(μ g): 12× Earth's, at μ = 2.3 and
                // g = 10.4 m/s²) and the cross-section (H₂–He ≈ 0.19 of air's): τ ≈ 0.22 per bar,
                // 0.045 above the deck. Scale height RT/(μg) ≈ 40 km at ~100 K. It is shaded by the
                // ray tracer that draws Saturn with its rings (drawSaturn).
                return new Atmosphere("Saturn", 320 / 58232.0, true, gas(58232, 40, 0.045));
            case 6:
                return new Atmosphere("Uranus", 200 / 25362.0, true, gas(25362, 25, 0.05));
            case 7:
                return new Atmosphere("Neptune", 160 / 24622.0, true, gas(24622, 21, 0.05));
            case 8: {   // Pluto: N₂ with a tenuous, blue, forward-scattering haze (New Horizons)
                double R = 1188;
                return new Atmosphere("Pluto", 300 / R, true,
                        haze(R, 50, scale(ANGSTROM_2, 0.006), all(0.95), all(0.65)));
            }
            default:
                return null;
        }
    }

    // --- one atmosphere -------------------------------------------------------------------------

    final String name;
    /** Top of the atmosphere above the mapped surface, radii. */
    final double top;
    /**
     * True when the body's map is a photograph of the planet seen through its atmosphere (cloud
     * decks, Mars' dusty surface) rather than of a bare surface: the map is then divided by the
     * atmosphere's own dimming straight overhead, so the disc centre at full phase shows the map.
     */
    final boolean mapIncludesAtmosphere;
    final Species[] sp;
    /** Extinction per unit of profile column, [species][channel]: σ = k · profile(h). */
    final double[][] k;

    /**
     * Refractivity n − 1 of the gas at the surface and its scale height (radii), for light that
     * passes through the limb ({@link #limb}); 0 where no refraction is modelled (it is only for
     * Earth, whose bent light is also what lights the Moon in eclipse).
     */
    double refractivity, refractH = 1;
    /** Share of the limb that cloud blocks at a height (radii) above the surface, or null for none. */
    java.util.function.DoubleUnaryOperator limbCloud;
    private Limb limb;

    private static final int NR = 48, NMU = 96;
    /** Profile column (radii) from (r, μ) to space, [ir][imu][species]; see {@link #column}. */
    private final float[] col;
    /** Transmittance from (r, μ) to space per channel, [ir][imu][channel]; see {@link #transmittance}. */
    private final float[] trans;

    /** An atmosphere of the given species, {@code top} radii deep (for tests and new bodies). */
    static Atmosphere of(String name, double top, boolean mapIncludesAtmosphere, Species... sp) {
        return new Atmosphere(name, top, mapIncludesAtmosphere, sp);
    }

    private Atmosphere(String name, double top, boolean mapIncludesAtmosphere, Species... sp) {
        this.name = name; this.top = top; this.mapIncludesAtmosphere = mapIncludesAtmosphere; this.sp = sp;
        int S = sp.length;
        k = new double[S][3];
        for (int s = 0; s < S; s++) {
            double norm = columnUp(s, 0, top);                // ∫ profile dh over the shell
            for (int c = 0; c < 3; c++) k[s][c] = sp[s].tau[c] / norm;
        }
        col = new float[NR * NMU * S];
        trans = new float[NR * NMU * 3];
        IntStream.range(0, NR).parallel().forEach(ir -> {
            double r = radiusNode(ir), mh = horizonMu(r);
            double[] out = new double[S];
            for (int im = 0; im < NMU; im++) {
                double x = im / (double) (NMU - 1);
                double mu = mh + (1 - mh) * x * x;
                rayColumn(r, mu, out);
                for (int s = 0; s < S; s++) col[(ir * NMU + im) * S + s] = (float) out[s];
                for (int c = 0; c < 3; c++) {
                    double od = 0;
                    for (int s = 0; s < S; s++) od += k[s][c] * out[s];
                    trans[(ir * NMU + im) * 3 + c] = (float) Math.exp(-od);
                }
            }
        });
    }

    /** ∫ profile dh from altitude a to b, straight up (for the vertical normalisation). */
    private double columnUp(int s, double a, double b) {
        int n = 4000;
        double sum = 0, dh = (b - a) / n;
        for (int i = 0; i <= n; i++) sum += sp[s].profile(a + i * dh) * (i == 0 || i == n ? 0.5 : 1);
        return sum * dh;
    }

    private double radiusNode(int ir) {
        double y = ir / (double) (NR - 1);
        return 1 + top * y * y;
    }

    /** Cosine of the zenith angle of the horizon seen from radius r (the planet's limb). */
    static double horizonMu(double r) {
        return r <= 1 ? 0 : -Math.sqrt(1 - 1 / (r * r));
    }

    /**
     * Profile column of each species along the ray from radius {@code r} with zenith cosine
     * {@code mu} out to the top of the atmosphere (the ray must clear the planet). Integrated in
     * two pieces split at the ray's lowest point, with nodes crowded toward it.
     */
    void rayColumn(double r, double mu, double[] out) {
        double rt = 1 + top;
        double d = -r * mu + Math.sqrt(Math.max(0, r * r * (mu * mu - 1) + rt * rt));
        double tLow = Math.max(0, Math.min(d, -r * mu));
        java.util.Arrays.fill(out, 0);
        segment(r, mu, tLow, 0, out);
        segment(r, mu, tLow, d, out);
    }

    /** Add ∫ profile dt from the ray's lowest point {@code t0} to {@code t1}, nodes crowded at t0. */
    private void segment(double r, double mu, double t0, double t1, double[] out) {
        if (t1 == t0) return;
        int n = 96;
        double span = Math.abs(t1 - t0);
        for (int i = 0; i <= n; i++) {
            double u = i / (double) n;
            double t = t0 + (t1 - t0) * u * u, w = 2 * span * u / n * (i == 0 || i == n ? 0.5 : 1);
            if (w == 0) continue;
            double h = Math.sqrt(Math.max(0, r * r + t * t + 2 * r * mu * t)) - 1;
            for (int s = 0; s < out.length; s++) out[s] += w * sp[s].profile(h);
        }
    }

    /** Profile columns from (r, mu) to space, interpolated from the table; mu below the horizon is clamped to it. */
    void column(double r, double mu, double[] out) {
        Radial q = radial(r);
        column(q, mu, out);
    }

    /** Where radius r falls in the table: its two rows, the weight between them, and their horizons. */
    private record Radial(int i0, double fy, double mh0, double mh1) { }

    private Radial radial(double r) {
        double y = Math.sqrt(Math.max(0, Math.min(1, (r - 1) / top))) * (NR - 1);
        int i0 = Math.min((int) y, NR - 2);
        return new Radial(i0, y - i0, horizonMu(radiusNode(i0)), horizonMu(radiusNode(i0 + 1)));
    }

    private void column(Radial q, double mu, double[] out) {
        int S = sp.length;
        double xa = Math.sqrt(Math.max(0, Math.min(1, (mu - q.mh0) / (1 - q.mh0)))) * (NMU - 1);
        double xb = Math.sqrt(Math.max(0, Math.min(1, (mu - q.mh1) / (1 - q.mh1)))) * (NMU - 1);
        int ja = Math.min((int) xa, NMU - 2), jb = Math.min((int) xb, NMU - 2);
        double fa = xa - ja, fb = xb - jb, fy = q.fy;
        int a0 = (q.i0 * NMU + ja) * S, b0 = ((q.i0 + 1) * NMU + jb) * S;
        for (int s = 0; s < S; s++) {
            double a = col[a0 + s] + (col[a0 + S + s] - col[a0 + s]) * fa;
            double b = col[b0 + s] + (col[b0 + S + s] - col[b0 + s]) * fb;
            out[s] = a + (b - a) * fy;
        }
    }

    /** Transmittance to space from where {@code q} is, along zenith cosine {@code mu} (clamped to the horizon), per channel. */
    private void transmittance(Radial q, double mu, double[] out) {
        double xa = Math.sqrt(Math.max(0, Math.min(1, (mu - q.mh0) / (1 - q.mh0)))) * (NMU - 1);
        double xb = Math.sqrt(Math.max(0, Math.min(1, (mu - q.mh1) / (1 - q.mh1)))) * (NMU - 1);
        int ja = Math.min((int) xa, NMU - 2), jb = Math.min((int) xb, NMU - 2);
        double fa = xa - ja, fb = xb - jb, fy = q.fy;
        int a0 = (q.i0 * NMU + ja) * 3, b0 = ((q.i0 + 1) * NMU + jb) * 3;
        for (int c = 0; c < 3; c++) {
            double a = trans[a0 + c] + (trans[a0 + 3 + c] - trans[a0 + c]) * fa;
            double b = trans[b0 + c] + (trans[b0 + 3 + c] - trans[b0 + c]) * fb;
            out[c] = a + (b - a) * fy;
        }
    }

    /**
     * Fraction of the Sun's disc (angular radius {@code alpha}) above the planet's horizon seen
     * from radius {@code r}, for a Sun at zenith cosine {@code mu}: what softens the shadow edge.
     */
    static double sunVisible(double r, double mu, double alpha) {
        return sunVisibleAbove(Math.asin(horizonMu(r)), mu, alpha);
    }

    /** {@link #sunVisible} with the horizon's elevation {@code eh} = asin(horizonMu(r)) given. */
    static double sunVisibleAbove(double eh, double mu, double alpha) {
        double e = Math.asin(Math.max(-1, Math.min(1, mu))) - eh;
        double x = e / Math.max(alpha, 1e-6);
        if (x >= 1) return 1;
        if (x <= -1) return 0;
        return 0.5 + (x * Math.sqrt(1 - x * x) + Math.asin(x)) / Math.PI;
    }

    /** Henyey–Greenstein phase function, mean 1 over the sphere. */
    static double henyeyGreenstein(double g, double cosTheta) {
        double d = 1 + g * g - 2 * g * cosTheta;
        return (1 - g * g) / (d * Math.sqrt(d));
    }

    /** Rayleigh phase function, mean 1 over the sphere. */
    static double rayleighPhase(double cosTheta) {
        return 0.75 * (1 + cosTheta * cosTheta);
    }

    // --- the frame's table ----------------------------------------------------------------------

    /**
     * The atmosphere of one body for one frame, as a table the renderers sample per pixel.
     *
     * <p>{@code tex} is an RGBA float image {@link #nb} wide and {@code nphi + 3} high:
     * <ul>
     *   <li>rows 0 … nphi−1: the light the sky adds (I/F, RGB) along the view ray at distance b
     *       from the disc centre (columns, see {@link #column}) and angle φ = row/(nphi−1)·π from
     *       the Sun's direction on screen;</li>
     *   <li>row nphi: the transmittance of the view ray down to the surface (RGB) and the pixel's
     *       opacity (A: the surface it covers, plus the sky's extinction);</li>
     *   <li>rows nphi+1 and nphi+2: at the surface, the direct sunlight's transmittance and the
     *       diffuse skylight (RGB), against cos(solar zenith) μ₀ (columns, see {@link #muColumn}).</li>
     * </ul>
     * The first two are averaged over the pixel's width in b (a box filter, exact for the table's
     * piecewise-linear profile), so an atmosphere thinner than a pixel still shows with the right
     * amount of light instead of flickering in and out; the surface's coverage of a limb pixel is
     * folded into the transmittance.</p>
     */
    static final class Slice {
        final int ng, ns, nphi, nb;
        /** Top of the table's sky columns, radii above the surface (the atmosphere plus the pixel). */
        final double topF;
        final float[] tex;
        final double lz, sunAlpha, pixel;
        final int quality;

        Slice(int ng, int ns, int nphi, double topF, double lz, double sunAlpha, double pixel, int quality) {
            this.ng = ng; this.ns = ns; this.nphi = nphi; this.nb = ng + ns; this.topF = topF;
            this.lz = lz; this.sunAlpha = sunAlpha; this.pixel = pixel; this.quality = quality;
            tex = new float[nb * (nphi + 3) * 4];
        }

        int rows() { return nphi + 3; }

        /** Column coordinate (0 … nb−1) of distance b from the disc centre, in radii. */
        double column(double b) {
            if (b <= 1) {
                double mu = Math.sqrt(Math.max(0, 1 - b * b));
                return groundX(b, mu) * (ng - 1);
            }
            double s = (ng - 1) + Math.sqrt((b - 1) / topF) * ns;
            return Math.min(s, nb - 1);
        }

        /** Column coordinate of surface cos(solar zenith) mu0. */
        double muColumn(double mu0) {
            double x = Math.sqrt(Math.max(0, Math.min(1, (mu0 - MU0_MIN) / (1 - MU0_MIN))));
            return x * (nb - 1);
        }

        /** Bilinear sample of RGBA at (column x, row y) into out[0..3]. */
        void sample(double x, double y, double[] out) {
            int x0 = (int) x; if (x0 > nb - 2) x0 = nb - 2; if (x0 < 0) x0 = 0;
            int y0 = (int) y; if (y0 > rows() - 2) y0 = rows() - 2; if (y0 < 0) y0 = 0;
            double fx = Math.max(0, Math.min(1, x - x0)), fy = Math.max(0, Math.min(1, y - y0));
            int i00 = (y0 * nb + x0) * 4, i10 = i00 + 4, i01 = i00 + nb * 4, i11 = i01 + 4;
            for (int c = 0; c < 4; c++) {
                double a = tex[i00 + c] + (tex[i10 + c] - tex[i00 + c]) * fx;
                double b = tex[i01 + c] + (tex[i11 + c] - tex[i01 + c]) * fx;
                out[c] = a + (b - a) * fy;
            }
        }

        /** The sky's light at distance b, angle φ (as its cosine) from the Sun's screen direction. */
        void inscatter(double b, double cosPhi, double[] out) {
            double phi = Math.acos(Math.max(-1, Math.min(1, cosPhi)));
            sample(column(b), phi / Math.PI * (nphi - 1), out);
        }

        /** View transmittance to the surface (RGB, times coverage) and opacity (A) at distance b. */
        void ground(double b, double[] out) { sample(column(b), nphi, out); }

        /**
         * {@link #ground} and {@link #inscatter} at once, for the per-pixel loop: {@code mu} is
         * √(1 − b²) on the disc, and φ is given by any positive multiple of its cosine and sine.
         * The ground row is read along x only and the sky's light without its unused alpha.
         */
        void air(double b, double mu, double cosPhi, double sinPhi, double[] ground, double[] sky) {
            double x = b <= 1 ? groundX(b, mu) * (ng - 1)
                              : Math.min((ng - 1) + Math.sqrt((b - 1) / topF) * ns, nb - 1);
            if (!(x > 0)) x = 0;
            int x0 = Math.min((int) x, nb - 2);
            float fx = (float) (x - x0), gx = 1 - fx;
            int i = (nphi * nb + x0) * 4;
            ground[0] = gx * tex[i] + fx * tex[i + 4];
            ground[1] = gx * tex[i + 1] + fx * tex[i + 5];
            ground[2] = gx * tex[i + 2] + fx * tex[i + 6];
            ground[3] = gx * tex[i + 3] + fx * tex[i + 7];
            double y = SphereRaster.atan2(sinPhi, cosPhi) * ((nphi - 1) / Math.PI);
            int y0 = Math.min((int) y, nphi - 2);
            float fy = (float) Math.min(1, y - y0), gy = 1 - fy;
            i = (y0 * nb + x0) * 4;
            int j = i + nb * 4;
            float w00 = gx * gy, w10 = fx * gy, w01 = gx * fy, w11 = fx * fy;
            sky[0] = w00 * tex[i] + w10 * tex[i + 4] + w01 * tex[j] + w11 * tex[j + 4];
            sky[1] = w00 * tex[i + 1] + w10 * tex[i + 5] + w01 * tex[j + 1] + w11 * tex[j + 5];
            sky[2] = w00 * tex[i + 2] + w10 * tex[i + 6] + w01 * tex[j + 2] + w11 * tex[j + 6];
        }

        /** {@link #sunAtSurface} and {@link #skyAtSurface} at once, each read along x only. */
        void surface(double mu0, double[] sun, double[] sky) {
            double x = muColumn(mu0);
            int x0 = Math.min((int) x, nb - 2);
            float fx = (float) (x - x0), gx = 1 - fx;
            int i = ((nphi + 1) * nb + x0) * 4, j = i + nb * 4;
            sun[0] = gx * tex[i] + fx * tex[i + 4];
            sun[1] = gx * tex[i + 1] + fx * tex[i + 5];
            sun[2] = gx * tex[i + 2] + fx * tex[i + 6];
            sky[0] = gx * tex[j] + fx * tex[j + 4];
            sky[1] = gx * tex[j + 1] + fx * tex[j + 5];
            sky[2] = gx * tex[j + 2] + fx * tex[j + 6];
        }

        /** Direct-sunlight transmittance at the surface (RGB) for cos(solar zenith) mu0. */
        void sunAtSurface(double mu0, double[] out) { sample(muColumn(mu0), nphi + 1, out); }

        /** Diffuse skylight at the surface (RGB) for cos(solar zenith) mu0. */
        void skyAtSurface(double mu0, double[] out) { sample(muColumn(mu0), nphi + 2, out); }
    }

    /** Ground column coordinate in [0, 1]: even in b near the centre, crowded toward the limb. */
    static double groundX(double b, double mu) {
        return 0.5 * (b + 1 - Math.sqrt(mu));
    }

    /** Tables built at grid angles, most recently used first; the last table handed out. */
    private final java.util.ArrayDeque<Slice> nodes = new java.util.ArrayDeque<>();
    private Slice last;
    private double lastTheta = Double.NaN;

    /**
     * The table for a frame in which the Sun's view-frame direction has z component {@code lz}
     * (the viewer looks down −z), the Sun's angular radius is {@code sunAlpha} and a pixel is
     * {@code pixel} radii wide.
     *
     * <p>Only the sky rows depend on {@code lz}, and they vary smoothly with the scattering
     * angle Θ: the sharpest feature, the planet's shadow in its own air, is softened over the
     * Sun's disc and over a pixel. So while Θ drifts (the planet moving along its orbit), tables
     * are built on a grid in Θ a quarter of that width apart and blended linearly, which is
     * within about 2% of the edge's contrast, rather than rebuilt every frame; the next grid
     * table along the drift is built ahead on a background thread. A jump of more
     * than a grid step (a new view, a fast clock) gets a table built at Θ itself. The pixel
     * width is rounded to steps of 2^⅛ and the Sun's radius to 1%: both only set how far edges
     * are softened, so the rounding moves light by a small fraction of a pixel, and the table
     * stays the same while the camera zooms slowly.
     */
    synchronized Slice slice(double lz, double sunAlpha, double pixel) {
        double pq = Math.pow(2, Math.rint(8 * Math.log(pixel) / Math.log(2)) / 8);
        double aq = Math.exp(Math.rint(Math.log(sunAlpha) / 0.01) * 0.01);
        int quality = pq > 1 / 64.0 ? 0 : pq > 1 / 400.0 ? 1 : 2;
        if (last != null && last.lz == lz && last.sunAlpha == aq && last.pixel == pq) return last;

        double theta = Math.acos(Math.max(-1, Math.min(1, -lz)));
        double step = 0.25 * Math.max(aq, pq);
        double dTheta = theta - lastTheta;
        boolean drifting = Math.abs(dTheta) <= step;              // false on the first call (NaN)
        lastTheta = theta;
        Slice s;
        if (!drifting) {
            s = build(lz, aq, pq, quality);
        } else {
            double u = theta / step;
            long k0 = (long) Math.floor(u);
            double f = u - k0;
            Slice a = node(k0, step, aq, pq, quality), b = node(k0 + 1, step, aq, pq, quality);
            s = new Slice(a.ng, a.ns, a.nphi, a.topF, lz, aq, pq, quality);
            float fa = (float) (1 - f), fb = (float) f;
            for (int i = 0; i < s.tex.length; i++) s.tex[i] = fa * a.tex[i] + fb * b.tex[i];
            if (dTheta != 0) prefetch(dTheta > 0 ? k0 + 2 : k0 - 1, step, aq, pq, quality);
        }
        last = s;
        return s;
    }

    /** Spacing (radians) of the scattering angles a {@link Fan} is tabulated at. */
    static final double FAN_STEP = Math.toRadians(2);
    /** A frame whose view rays spread over less than this in Θ (radians) uses one {@link #slice}. */
    static final double FAN_MIN_SPREAD = Math.toRadians(0.25);

    /**
     * Tables for a view whose rays are not parallel: an eye near the planet, where one pixel's
     * ray meets the Sun at a very different angle from another's. Any straight ray from an eye
     * outside the air sees exactly what a parallel bundle at its own scattering angle Θ would at
     * the same impact parameter and angle from the Sun about the ray, so the sky is read from the
     * tables at the grid angles either side of the ray's Θ and blended. The ground and surface
     * rows don't depend on Θ and come from the first table.
     */
    static final class Fan {
        final Slice[] s;
        final int k0;
        final double step;

        Fan(Slice[] s, int k0, double step) { this.s = s; this.k0 = k0; this.step = step; }

        Slice first() { return s[0]; }

        /** Fractional table index of scattering angle {@code theta} (radians), clamped to the fan. */
        double index(double theta) {
            double u = theta / step - k0;
            return Math.max(0, Math.min(s.length - 1, u));
        }

        /**
         * As {@link Slice#air}, at the ray's own scattering angle {@code theta}: {@code cosPhi},
         * {@code sinPhi} give the angle about the ray from the Sun to the ray's closest point to
         * the centre (any positive multiple of its cosine and sine).
         */
        void air(double b, double mu, double cosPhi, double sinPhi, double theta, double[] ground, double[] sky, double[] tmp) {
            double u = index(theta);
            int i = Math.min((int) u, s.length - 1);
            double f = u - i;
            s[i].air(b, mu, cosPhi, sinPhi, ground, sky);
            if (f > 0 && i + 1 < s.length) {
                s[i + 1].air(b, mu, cosPhi, sinPhi, tmp, tmp);
                // (tmp holds the second table's sky; its ground row is the same)
                double g = 1 - f;
                sky[0] = g * sky[0] + f * tmp[0]; sky[1] = g * sky[1] + f * tmp[1]; sky[2] = g * sky[2] + f * tmp[2];
            }
        }

        /** All the tables stacked, first to last, as one texture (rows of each, then the next). */
        float[] stacked() {
            int n = s[0].tex.length;
            float[] t = new float[n * s.length];
            for (int i = 0; i < s.length; i++) System.arraycopy(s[i].tex, 0, t, i * n, n);
            return t;
        }
    }

    /** Fan tables built, keyed by grid index, Sun size, pixel and quality (least recently used last). */
    private final java.util.LinkedHashMap<Key, Slice> fanTables = new java.util.LinkedHashMap<>(64, 0.75f, true);
    private Fan lastFan;

    /** Builds fan tables off the frame (see {@link #fan(double, double, double, double, Runnable)}). */
    private static final java.util.concurrent.ExecutorService FAN_BUILD =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "atmosphere-fan");
                t.setDaemon(true);
                return t;
            });
    private java.util.concurrent.Future<?> fanJob;

    /**
     * The tables for view rays whose scattering angles span {@code thetaLo … thetaHi} (radians),
     * on the grid of {@link #FAN_STEP}, the Sun's angular radius {@code sunAlpha}, and a pixel
     * {@code pixel} radii wide at the limb (rounded as {@link #slice} does), all built now.
     */
    Fan fan(double thetaLo, double thetaHi, double sunAlpha, double pixel) {
        return fan(thetaLo, thetaHi, sunAlpha, pixel, null);
    }

    /**
     * As {@link #fan(double, double, double, double)}, for a live view when {@code ready} is not
     * null. A view that has just come near a planet, or zoomed by a step, can need thirty tables
     * at once (a few hundred milliseconds), so when more than two are missing they are built in
     * the background and {@code ready} runs once they are in. Until then this returns the tables
     * the last view used (null if none: the caller then uses one table), as a map sharpens a
     * moment after a close-up arrives. Head-less renders pass null and wait, so their frames
     * don't depend on timing.
     */
    synchronized Fan fan(double thetaLo, double thetaHi, double sunAlpha, double pixel, Runnable ready) {
        double pq = Math.pow(2, Math.rint(8 * Math.log(pixel) / Math.log(2)) / 8);
        double aq = Math.exp(Math.rint(Math.log(sunAlpha) / 0.01) * 0.01);
        int quality = pq > 1 / 64.0 ? 0 : pq > 1 / 400.0 ? 1 : 2;
        int k0 = (int) Math.floor(Math.max(0, thetaLo) / FAN_STEP);
        int k1 = (int) Math.ceil(Math.min(Math.PI, thetaHi) / FAN_STEP);
        if (k1 <= k0) k1 = k0 + 1;
        Fan f = lastFan;
        if (f != null && f.k0 == k0 && f.s.length == k1 - k0 + 1 && f.s[0].sunAlpha == aq && f.s[0].pixel == pq
                && f.s[0].quality == quality) return f;
        Slice[] s = new Slice[k1 - k0 + 1];
        java.util.List<Key> missing = new java.util.ArrayList<>();
        for (int k = k0; k <= k1; k++) {
            Key key = new Key(-Math.cos(k * FAN_STEP), aq, pq, quality);
            s[k - k0] = fanTables.get(key);
            if (s[k - k0] == null) missing.add(key);
        }
        if (ready != null && missing.size() > 2) {
            if (fanJob == null || fanJob.isDone())
                fanJob = FAN_BUILD.submit(() -> {
                    for (Key key : missing) {
                        Slice t = build(key.lz(), key.sunAlpha(), key.pixel(), key.quality());
                        synchronized (this) { keepFanTable(key, t); }
                    }
                    ready.run();
                });
            return lastFan;
        }
        for (int k = k0; k <= k1; k++)
            if (s[k - k0] == null) {
                Key key = new Key(-Math.cos(k * FAN_STEP), aq, pq, quality);
                s[k - k0] = build(key.lz(), aq, pq, quality);
                keepFanTable(key, s[k - k0]);
            }
        lastFan = new Fan(s, k0, FAN_STEP);
        return lastFan;
    }

    /** Keep a built fan table, dropping the least recently used beyond 160. */
    private void keepFanTable(Key key, Slice t) {
        fanTables.put(key, t);
        while (fanTables.size() > 160) fanTables.remove(fanTables.keySet().iterator().next());
    }

    /** The grid table at Θ = k·step, built if it is not among the last few. */
    private Slice node(long k, double step, double aq, double pq, int quality) {
        double lz = -Math.cos(k * step);
        for (Slice s : nodes)
            if (s.lz == lz && s.sunAlpha == aq && s.pixel == pq && s.quality == quality) {
                nodes.remove(s); nodes.addFirst(s);
                return s;
            }
        Slice s;
        if (ahead != null && aheadKey.equals(new Key(lz, aq, pq, quality))) {
            s = ahead.join();                    // usually done by now
            ahead = null;
        } else {
            s = build(lz, aq, pq, quality);
        }
        nodes.addFirst(s);
        while (nodes.size() > 4) nodes.removeLast();
        return s;
    }

    /** Builds the grid tables a drifting angle is heading for, off the drawing thread. */
    private static final java.util.concurrent.ExecutorService AHEAD =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "atmosphere-ahead");
                t.setDaemon(true);
                return t;
            });
    private java.util.concurrent.CompletableFuture<Slice> ahead;
    private Key aheadKey;                        // what the table being built ahead is for

    private record Key(double lz, double sunAlpha, double pixel, int quality) { }

    /**
     * Start building grid table k in the background, unless it is cached or one is already being
     * built. The result is the same table {@link #node} would build, so frames do not depend on
     * whether it arrived in time.
     */
    private void prefetch(long k, double step, double aq, double pq, int quality) {
        double lz = -Math.cos(k * step);
        for (Slice s : nodes)
            if (s.lz == lz && s.sunAlpha == aq && s.pixel == pq && s.quality == quality) return;
        Key key = new Key(lz, aq, pq, quality);
        if (ahead != null && (!ahead.isDone() || aheadKey.equals(key))) return;
        aheadKey = key;
        ahead = java.util.concurrent.CompletableFuture.supplyAsync(() -> build(lz, aq, pq, quality), AHEAD);
    }

    private Slice build(double lz, double sunAlpha, double pixel, int quality) {
        int ng = quality == 0 ? 32 : quality == 1 ? 80 : 144;
        int ns = quality == 0 ? 32 : quality == 1 ? 80 : 112;
        int nphi = quality == 0 ? 12 : quality == 1 ? 40 : 72;
        int march = quality == 0 ? 20 : quality == 1 ? 32 : 40;
        Slice sl = new Slice(ng, ns, nphi, top + pixel, lz, sunAlpha, pixel, quality);
        int nb = sl.nb, S = sp.length;

        // Column positions in b.
        double[] bs = new double[nb];
        for (int i = 0; i < ng; i++) bs[i] = groundB(i / (double) (ng - 1));
        for (int j = 1; j <= ns; j++) { double y = j / (double) ns; bs[ng - 1 + j] = 1 + sl.topF * y * y; }

        // Per-frame constants: the scattering angle Θ between the sunlight's direction of travel
        // (−L) and the way to the viewer (+z), so cos Θ = −L.z; each species' phase weight.
        double cosT = -lz, sinG = Math.sqrt(Math.max(0, 1 - lz * lz));
        double[][] coef = new double[S][3];
        for (int s = 0; s < S; s++)
            for (int c = 0; c < 3; c++) {
                double P = sp[s].rayleigh() ? rayleighPhase(cosT) : henyeyGreenstein(sp[s].g[c], cosT);
                coef[s][c] = 0.25 * sp[s].omega[c] * k[s][c] * P;
            }
        double[] cosPhi = new double[nphi];
        for (int p = 0; p < nphi; p++) cosPhi[p] = Math.cos(Math.PI * p / (nphi - 1));

        // Unfiltered values at each column: sky light per row, ground transmittance, opacity.
        float[] skyRaw = new float[nphi * nb * 3];
        double[] tRaw = new double[nb * 3], aRaw = new double[nb];
        double rt = 1 + top;
        IntStream cols = IntStream.range(0, nb);
        if (quality > 0) cols = cols.parallel();                 // a small table is quicker on one thread
        cols.forEach(ib -> {
            double b = bs[ib];
            boolean groundRay = ib < ng;
            if (b >= rt) {                                      // misses the atmosphere
                if (!groundRay) aRaw[ib] = 0;
                return;
            }
            double z1 = Math.sqrt(rt * rt - b * b);
            double z0 = groundRay ? Math.sqrt(Math.max(0, 1 - b * b)) : -z1;
            // Nodes from the far end (ground, or the far side of the shell) to the viewer's end,
            // crowded toward the ray's lowest point.
            int n = groundRay ? march : 2 * march;
            double[] z = new double[n + 1];
            for (int m = 0; m <= n; m++) {
                if (groundRay) { double u = m / (double) n; z[m] = z0 + (z1 - z0) * u * u; }
                else if (m <= march) { double u = 1 - m / (double) march; z[m] = -z1 * u * u; }
                else { double u = (m - march) / (double) march; z[m] = z1 * u * u; }
            }
            double[] r = new double[n + 1], w = new double[n + 1], muHi = new double[n + 1], muLo = new double[n + 1], eh = new double[n + 1];
            Radial[] rad = new Radial[n + 1];
            double[][] prof = new double[n + 1][S];
            double[][] tv = new double[n + 1][3];               // view transmittance, node → viewer
            for (int m = 0; m <= n; m++) {
                r[m] = Math.sqrt(b * b + z[m] * z[m]);
                double h = r[m] - 1;
                for (int s = 0; s < S; s++) prof[m][s] = sp[s].profile(h);
                rad[m] = radial(r[m]);
                eh[m] = Math.asin(horizonMu(r[m]));                 // the Sun is wholly up above muHi, down below muLo
                muHi[m] = Math.sin(Math.min(Math.PI / 2, eh[m] + sunAlpha));
                muLo[m] = Math.sin(eh[m] - sunAlpha);
                w[m] = 0.5 * ((m < n ? z[m + 1] : z[m]) - (m > 0 ? z[m - 1] : z[m]));
            }
            double[] od = new double[3];
            for (int m = n; m >= 0; m--) {
                if (m < n) {
                    double dz = z[m + 1] - z[m];
                    for (int c = 0; c < 3; c++) {
                        double e = 0;
                        for (int s = 0; s < S; s++) e += k[s][c] * (prof[m][s] + prof[m + 1][s]);
                        od[c] += 0.5 * e * dz;
                    }
                }
                for (int c = 0; c < 3; c++) tv[m][c] = Math.exp(-od[c]);
            }
            if (groundRay) { for (int c = 0; c < 3; c++) tRaw[ib * 3 + c] = tv[0][c]; aRaw[ib] = 1; }
            else aRaw[ib] = 1 - (tv[0][0] + tv[0][1] + tv[0][2]) / 3;

            // What each node sends toward the viewer per unit of sunlight reaching it (φ-independent).
            double[][] jn = new double[n + 1][3];
            for (int m = 0; m <= n; m++)
                for (int c = 0; c < 3; c++) {
                    double j = 0;
                    for (int s = 0; s < S; s++) j += coef[s][c] * prof[m][s];
                    jn[m][c] = j * w[m] * tv[m][c];
                }
            double[] ts = new double[3];
            for (int p = 0; p < nphi; p++) {
                double lx = sinG * cosPhi[p];                     // Sun along the pixel's radial direction
                double sr = 0, sg = 0, sb = 0;
                for (int m = 0; m <= n; m++) {
                    double mus = (b * lx + z[m] * lz) / r[m];
                    if (mus <= muLo[m]) continue;
                    double vis = mus >= muHi[m] ? 1 : sunVisibleAbove(eh[m], mus, sunAlpha);
                    transmittance(rad[m], mus, ts);
                    double[] jm = jn[m];
                    sr += vis * jm[0] * ts[0];
                    sg += vis * jm[1] * ts[1];
                    sb += vis * jm[2] * ts[2];
                }
                int o = (p * nb + ib) * 3;
                skyRaw[o] = (float) sr; skyRaw[o + 1] = (float) sg; skyRaw[o + 2] = (float) sb;
            }
        });

        // Average each over the pixel's width: (C(b + Δ/2) − C(b − Δ/2)) / Δ, C the exact integral of
        // the piecewise-linear profile (so Δ → 0 gives back the node values).
        float[] tex = sl.tex;
        double[] f = new double[nb];
        BoxFilter box = new BoxFilter(bs, pixel);
        for (int p = 0; p < nphi; p++)
            for (int c = 0; c < 3; c++) {
                for (int ib = 0; ib < nb; ib++) f[ib] = skyRaw[(p * nb + ib) * 3 + c];
                double[] F = box.apply(f);
                for (int ib = 0; ib < nb; ib++) tex[(p * nb + ib) * 4 + c] = (float) F[ib];
            }
        for (int c = 0; c < 3; c++) {
            for (int ib = 0; ib < nb; ib++) f[ib] = tRaw[ib * 3 + c];
            double[] F = box.apply(f);
            for (int ib = 0; ib < nb; ib++) tex[(nphi * nb + ib) * 4 + c] = (float) F[ib];
        }
        double[] A = box.apply(aRaw);
        for (int ib = 0; ib < nb; ib++) tex[(nphi * nb + ib) * 4 + 3] = (float) Math.min(1, A[ib]);

        // The surface rows: direct sunlight's transmittance and the diffuse skylight against μ₀.
        double[][] surf = surface(sunAlpha, nb);
        for (int ib = 0; ib < nb; ib++)
            for (int c = 0; c < 3; c++) {
                tex[((nphi + 1) * nb + ib) * 4 + c] = (float) surf[ib][c];
                tex[((nphi + 2) * nb + ib) * 4 + c] = (float) surf[ib][3 + c];
            }
        return sl;
    }

    /** b of the ground column at coordinate x ∈ [0, 1] (inverse of {@link #groundX}). */
    private static double groundB(double x) {
        if (x <= 0) return 0;
        if (x >= 1) return 1;
        double lo = 0, hi = 1;
        for (int it = 0; it < 60; it++) {
            double mid = 0.5 * (lo + hi);
            if (groundX(mid, Math.sqrt(Math.max(0, 1 - mid * mid))) < x) lo = mid; else hi = mid;
        }
        return 0.5 * (lo + hi);
    }

    /**
     * Box average of a piecewise-linear profile over [b − Δ/2, b + Δ/2] at each node of {@code bs}:
     * (C(b + Δ/2) − C(b − Δ/2)) / Δ, C the profile's exact integral. Below b = 0 the profile is
     * mirrored (the other side of the disc centre); past the last node it continues at the last
     * value. The positions are found once and reused for every profile on the same nodes.
     */
    static final class BoxFilter {
        private final double[] bs;
        private final double width;
        private final int[] loP, loM;
        private final double[] tP, tM, sgnM;

        BoxFilter(double[] bs, double width) {
            this.bs = bs; this.width = width;
            int n = bs.length;
            loP = new int[n]; loM = new int[n]; tP = new double[n]; tM = new double[n]; sgnM = new double[n];
            for (int i = 0; i < n; i++) {
                double xp = bs[i] + 0.5 * width, xm = bs[i] - 0.5 * width;
                loP[i] = locate(xp); tP[i] = xp - bs[Math.min(loP[i], n - 1)];
                sgnM[i] = xm < 0 ? -1 : 1;
                xm = Math.abs(xm);
                loM[i] = locate(xm); tM[i] = xm - bs[Math.min(loM[i], n - 1)];
            }
        }

        /** Index of the node at or below x (n − 1 past the end). */
        private int locate(double x) {
            int n = bs.length;
            if (x >= bs[n - 1]) return n - 1;
            int lo = 0, hi = n - 1;
            while (hi - lo > 1) { int mid = (lo + hi) >>> 1; if (bs[mid] <= x) lo = mid; else hi = mid; }
            return lo;
        }

        double[] apply(double[] f) {
            int n = bs.length;
            double[] C = new double[n];
            for (int i = 1; i < n; i++) C[i] = C[i - 1] + 0.5 * (f[i] + f[i - 1]) * (bs[i] - bs[i - 1]);
            double[] F = new double[n];
            for (int i = 0; i < n; i++)
                F[i] = (integral(f, C, loP[i], tP[i]) - sgnM[i] * integral(f, C, loM[i], tM[i])) / width;
            return F;
        }

        private double integral(double[] f, double[] C, int lo, double t) {
            int n = bs.length;
            if (lo >= n - 1) return C[n - 1] + f[n - 1] * t;
            double db = bs[lo + 1] - bs[lo];
            double slope = db > 0 ? (f[lo + 1] - f[lo]) / db : 0;
            return C[lo] + f[lo] * t + 0.5 * slope * t * t;
        }
    }

    /** One-off box average (see {@link BoxFilter}). */
    static double[] boxFilter(double[] bs, double[] f, double width) {
        return new BoxFilter(bs, width).apply(f);
    }

    private double[][] surfCache; private double surfAlpha; private int surfN;
    private final Object surfLock = new Object();   // not the table lock: a prefetch builds while slice() waits

    /**
     * At the surface, against μ₀ (cos solar zenith) at each column: the direct sunlight's
     * transmittance (RGB, times the share of the Sun's disc above the horizon) and the diffuse
     * skylight (RGB, irradiance relative to the Sun's): the light each species scatters out of
     * the slant beam, the forward share of it ((1 + g)/2, half for Rayleigh) reaching the ground.
     * For a map that already shows the planet through its air, both are divided by their sum at
     * the zenith times the view transmittance straight down (see {@link #mapIncludesAtmosphere}).
     */
    private double[][] surface(double sunAlpha, int n) {
        synchronized (surfLock) { return surface0(sunAlpha, n); }
    }

    private double[][] surface0(double sunAlpha, int n) {
        if (surfCache != null && surfN == n && Math.abs(surfAlpha - sunAlpha) <= 1e-3 * sunAlpha) return surfCache;
        int S = sp.length;
        double[][] out = new double[n][6];
        double[] cs = new double[S];
        for (int i = 0; i < n; i++) {
            double x = i / (double) (n - 1);
            double mu0 = MU0_MIN + (1 - MU0_MIN) * x * x;
            surfaceLight(mu0, sunAlpha, cs, out[i]);
        }
        if (mapIncludesAtmosphere) {
            double[] z = new double[6];
            surfaceLight(1, sunAlpha, cs, z);
            column(1, 1, cs);
            for (int c = 0; c < 3; c++) {
                double od = 0;
                for (int s = 0; s < S; s++) od += k[s][c] * cs[s];
                double gain = 1 / ((z[c] + z[3 + c]) * Math.exp(-od));
                for (int i = 0; i < n; i++) { out[i][c] *= gain; out[i][3 + c] *= gain; }
            }
        }
        surfCache = out; surfAlpha = sunAlpha; surfN = n;
        return out;
    }

    private void surfaceLight(double mu0, double sunAlpha, double[] cs, double[] out) {
        int S = sp.length;
        double vis = sunVisible(1, mu0, sunAlpha);
        column(1, Math.max(mu0, 0), cs);
        for (int c = 0; c < 3; c++) {
            double od = 0, diffuse = 0;
            for (int s = 0; s < S; s++) od += k[s][c] * cs[s];
            double scattered = od > 1e-12 ? (1 - Math.exp(-od)) / od : 1;
            for (int s = 0; s < S; s++) {
                double fwd = sp[s].rayleigh() ? 0.5 : 0.5 * (1 + sp[s].g[c]);
                diffuse += sp[s].omega[c] * fwd * k[s][c] * cs[s] * scattered;
            }
            out[c] = vis * Math.exp(-od);
            out[3 + c] = vis * Math.max(0, mu0) * diffuse;
        }
    }

    // --- light through the limb -----------------------------------------------------------------

    /** {@link Limb} for this atmosphere (built once). */
    synchronized Limb limb() {
        if (limb == null) limb = new Limb(this);
        return limb;
    }

    /**
     * What happens to a ray from far away that passes the planet through its air, by its impact
     * parameter b (radii): the transmittance of its whole path through the air (RGB, clouds
     * included) and the angle it is bent by (radians, toward the planet). This is how the Sun
     * looks behind the limb: each eye ray of impact b sees the Sun's disc where its bent
     * continuation points, dimmed and reddened by its path.
     *
     * <p>Bending follows the gas's refractivity: a ray whose lowest point is h above the surface
     * is turned by (n−1)·√(2π r / H)·e^(−h/H) (for Earth, 1.1° at the surface: more than the Sun's
     * diameter, so the Sun's image behind the limb is squashed into the lowest few tens of km of
     * air, the flattened Sun seen setting from orbit). Its impact parameter is r·n(r) at the
     * lowest point (Bouguer's invariant), so a ray with b under n(0) meets the ground. Its
     * transmittance is that of the whole tangent path at that height, times the share of the
     * limb free of cloud there.
     */
    static final class Limb {
        /** Table size: b from the grazing ray to the top of the air. */
        static final int N = 128;
        /** The lowest impact parameter that clears the ground, and the top of the air (radii). */
        final double b0, b1;
        /** N rows of {T red, T green, T blue, bend (radians)} at b0 + (b1 − b0)·i/(N − 1). */
        final float[] t = new float[N * 4];

        Limb(Atmosphere a) {
            double top = a.top, H = a.refractH, n0 = a.refractivity;
            // Heights of the lowest point, fine at the bottom, and the impact parameter of each.
            final int M = 2048;
            double[] h = new double[M], b = new double[M];
            for (int i = 0; i < M; i++) {
                double u = i / (double) (M - 1);
                h[i] = top * u * u;
                b[i] = (1 + h[i]) * (1 + n0 * Math.exp(-h[i] / H));
            }
            b0 = b[0]; b1 = 1 + top;
            double[] cs = new double[a.sp.length];
            for (int i = 0; i < N; i++) {
                double bi = b0 + (b1 - b0) * i / (N - 1);
                // The lowest point of that ray: b(h) rises with h (checked: n's fall is slow
                // beside r's rise for any real air), so bisect the table.
                int lo = 0, hi = M - 1;
                while (hi - lo > 1) { int mid = (lo + hi) >>> 1; if (b[mid] <= bi) lo = mid; else hi = mid; }
                double f = b[hi] > b[lo] ? Math.max(0, Math.min(1, (bi - b[lo]) / (b[hi] - b[lo]))) : 0;
                double hh = h[lo] + f * (h[hi] - h[lo]);
                double clear = a.limbCloud != null ? 1 - a.limbCloud.applyAsDouble(hh) : 1;
                a.rayColumn(1 + hh, 0, cs);                 // the lowest point to space: half the path
                for (int c = 0; c < 3; c++) {
                    double od = 0;
                    for (int s = 0; s < cs.length; s++) od += a.k[s][c] * 2 * cs[s];
                    t[4 * i + c] = (float) (clear * Math.exp(-od));
                }
                t[4 * i + 3] = (float) (n0 * Math.sqrt(2 * Math.PI * (1 + hh) / H) * Math.exp(-hh / H));
            }
        }

        /** {T rgb, bend} for impact parameter {@code b} (b0 ≤ b; beyond b1, {1, 1, 1, 0}). */
        void at(double b, double[] o) {
            if (b >= b1) { o[0] = o[1] = o[2] = 1; o[3] = 0; return; }
            double x = Math.max(0, (b - b0) / (b1 - b0)) * (N - 1);
            int i = Math.min(N - 2, (int) x);
            double f = x - i, g = 1 - f;
            int j = 4 * i;
            o[0] = g * t[j] + f * t[j + 4]; o[1] = g * t[j + 1] + f * t[j + 5];
            o[2] = g * t[j + 2] + f * t[j + 6]; o[3] = g * t[j + 3] + f * t[j + 7];
        }
    }
}
