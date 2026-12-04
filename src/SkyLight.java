import java.awt.image.BufferedImage;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.BufferedInputStream;
import java.util.stream.IntStream;
import java.util.zip.GZIPInputStream;
import javax.imageio.ImageIO;

/**
 * The 3-D view's sky in linear light: every star to V = 10 as a point, and the light of the
 * fainter ones (the Milky Way) as a surface-brightness map, on one photometric scale with the
 * sunlit bodies.
 *
 * <p><b>Data</b> ({@code assets/sky/}, built by {@code scripts/build_sky_assets.py}):
 * <ul>
 *   <li>The Yale Bright Star Catalogue ({@link StarCatalog}), to V ≈ 6.5.</li>
 *   <li>{@code stars.bin.gz}: the other Tycho-2 stars to V = 10 (Høg et al. 2000), about 350 000.</li>
 *   <li>{@code milkyway_gaia.jpg}: the light of the 1.7 billion Gaia DR2 stars missing from
 *       Tycho-2 (NASA SVS, "Deep Star Maps 2020") plus Tycho-2's stars fainter than V = 10, in
 *       S10 (V = 10 stars per square degree), log-encoded (see {@link #decode}). The map's scale
 *       comes from star counts; with it the Sagittarius star cloud has the measured
 *       ≈ 20.5 mag/arcsec², and the whole sky's starlight adds up to V ≈ −6.6.</li>
 * </ul>
 *
 * <p><b>Units.</b> The renderer's linear unit is the radiance of a white diffuse surface in full
 * sunlight at 1 AU (I/F = 1): V = 1.07 mag/arcsec². One S10 is 27.78 mag/arcsec², so it is
 * {@link #S10} = 2.1·10⁻¹¹ of that. A camera exposed for sunlit planets records none of the
 * sky; one exposed 2^26 times longer (26 stops) shows the Milky Way's brightest clouds at white.
 *
 * <p><b>Two ways to see it.</b> A camera records each star's flux on the pixels its image
 * falls on, so zooming in on a star (smaller pixels) makes it brighter against the sky, and
 * fainter stars come into view. A dark-adapted eye has a fixed resolution, about 10′ for faint
 * light, and sees stars to V ≈ 6.5 and the Milky Way at about the same contrast. {@link #EYE_EV}
 * and {@link #EYE_CELL_DEG2} put the sky at that look (the app's interactive view) while
 * keeping every star's and every cloud's brightness in proportion.
 *
 * <p><b>Stars</b> are drawn with an energy-conserving point spread function: a Gaussian core
 * (σ = 0.55 px) and a faint wide halo ({@link #HALO} of the light, a Moffat profile with
 * β = 1.5). A bright star's core saturates and its halo spreads, as lens flare or the eye's
 * own scattering does, so bright stars look bigger without being drawn bigger.
 */
final class SkyLight {

    /** V surface brightness of a white diffuse surface in full sunlight at 1 AU (mag/arcsec²). */
    static final double WHITE_MAG = -26.74 - 2.5 * Math.log10(Math.pow(Math.PI / (180 * 3600), 2) / Math.PI);
    /** V surface brightness of 1 S10, one 10th-magnitude star per square degree (mag/arcsec²). */
    static final double S10_MAG = 10 + 5 * Math.log10(3600);
    /** One S10 in the renderer's linear unit (see the class notes). */
    static final double S10 = Math.pow(10, -0.4 * (S10_MAG - WHITE_MAG));
    /**
     * Exposure (stops) of the dark-adapted eye view. The sky between the Milky Way's clouds
     * (median 26 S10, 23.4 mag/arcsec²) is at about 0.001, close to black, the brightest clouds
     * at about 0.025, and a V = 6.5 star, at the eye's limit, peaks at about 0.02.
     */
    static final double EYE_EV = 20.8;
    /** Area (deg²) the eye pools a star's light over at night: about 8′ across. */
    static final double EYE_CELL_DEG2 = 0.019;
    /**
     * Colour left in the eye view's faint diffuse light. It is seen by the rods, which don't
     * tell colours apart (stars bright enough for the cones keep theirs).
     */
    static final double EYE_SATURATION = 0.15;
    /** Share of a star's light in the wide halo of the point spread function. */
    static final double HALO = 0.03;
    private static final double CORE_SIGMA = 0.55;
    /** The halo's core radius (px). */
    static final double HALO_R0 = 1.5;
    /** Below this a star's pixel-summed light can't change a display code: skip it. */
    private static final double MIN_ENERGY = 2e-5;

    /** Points: equatorial (ICRS) unit vectors and linear RGB flux in V = 10 stars. */
    private final float[] tx, ty, tz, tr, tg, tb;
    private final int nTycho;
    private float[] bx, by, bz, br, bg, bb;
    private double bscYears = Double.NaN;

    /** Mip levels of the diffuse map: RGB codes, level 0 at 4096 × 2048. */
    private final byte[][] mip;
    private final int[] mipW, mipH;

    /** Decoding of the map's codes: S10 = S0 · (exp(code/255 · ln(1 + SMAX/S0)) − 1). */
    static final double S0 = 4.0, SMAX = 8000.0;
    private static final float[] DECODE = new float[256];
    static {
        for (int i = 0; i < 256; i++) DECODE[i] = (float) decode(i);
    }

    static double decode(double code) { return S0 * Math.expm1(code / 255.0 * Math.log1p(SMAX / S0)); }

    private static int encodeCode(double s) {
        double c = 255 * Math.log1p(Math.max(0, s) / S0) / Math.log1p(SMAX / S0);
        return c <= 0 ? 0 : c >= 255 ? 255 : (int) Math.round(c);
    }

    private static SkyLight shared;
    private static boolean loadFailed;

    /** The sky, loaded on first use; null if its files are missing. */
    static synchronized SkyLight get() {
        if (shared == null && !loadFailed) {
            try {
                shared = new SkyLight(Assets.path("sky").toFile());
            } catch (Exception e) {
                loadFailed = true;
                System.err.println("Sky maps unavailable: " + e);
            }
        }
        return shared;
    }

    private SkyLight(File dir) throws Exception {
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(
                new GZIPInputStream(new FileInputStream(new File(dir, "stars.bin.gz"))), 1 << 16))) {
            int n = in.readInt();
            nTycho = n;
            tx = new float[n]; ty = new float[n]; tz = new float[n];
            tr = new float[n]; tg = new float[n]; tb = new float[n];
            float[] rgb = new float[3];
            for (int i = 0; i < n; i++) {
                double ra = in.readFloat(), de = in.readFloat();
                double v = in.readShort() / 1000.0, bv = in.readShort() / 1000.0;
                double cd = Math.cos(de);
                tx[i] = (float) (cd * Math.cos(ra)); ty[i] = (float) (cd * Math.sin(ra)); tz[i] = (float) Math.sin(de);
                double f = Math.pow(10, -0.4 * (v - 10));
                starColour(bv, rgb);
                tr[i] = (float) (f * rgb[0]); tg[i] = (float) (f * rgb[1]); tb[i] = (float) (f * rgb[2]);
            }
        }
        BufferedImage img = ImageIO.read(new File(dir, "milkyway_gaia.jpg"));
        int w = img.getWidth(), h = img.getHeight();
        int levels = 1;
        for (int s = Math.max(w, h); s > 8; s >>= 1) levels++;
        mip = new byte[levels][]; mipW = new int[levels]; mipH = new int[levels];
        byte[] base = new byte[w * h * 3];
        int[] row = new int[w];
        for (int y = 0; y < h; y++) {
            img.getRGB(0, y, w, 1, row, 0, w);
            for (int x = 0; x < w; x++) {
                int p = row[x], o = (y * w + x) * 3;
                base[o] = (byte) (p >> 16); base[o + 1] = (byte) (p >> 8); base[o + 2] = (byte) p;
            }
        }
        mip[0] = base; mipW[0] = w; mipH[0] = h;
        for (int l = 1; l < levels; l++) {
            int pw = mipW[l - 1], ph = mipH[l - 1], nw = Math.max(1, pw / 2), nh = Math.max(1, ph / 2);
            byte[] src = mip[l - 1], dst = new byte[nw * nh * 3];
            for (int y = 0; y < nh; y++)
                for (int x = 0; x < nw; x++)
                    for (int c = 0; c < 3; c++) {
                        int y0 = Math.min(2 * y, ph - 1), y1 = Math.min(2 * y + 1, ph - 1);
                        int x0 = Math.min(2 * x, pw - 1), x1 = Math.min(2 * x + 1, pw - 1);
                        double s = DECODE[src[(y0 * pw + x0) * 3 + c] & 0xFF] + DECODE[src[(y0 * pw + x1) * 3 + c] & 0xFF]
                                 + DECODE[src[(y1 * pw + x0) * 3 + c] & 0xFF] + DECODE[src[(y1 * pw + x1) * 3 + c] & 0xFF];
                        dst[(y * nw + x) * 3 + c] = (byte) encodeCode(s / 4);    // surface brightness averages
                    }
            mip[l] = dst; mipW[l] = nw; mipH[l] = nh;
        }
    }

    // --- colour ------------------------------------------------------------------------------

    private static final int COL_N = 256;
    private static final double BV_MIN = -0.4, BV_MAX = 2.0;
    private static final float[] COL = new float[COL_N * 3];
    static {
        double[] rgb = new double[3];
        for (int i = 0; i < COL_N; i++) {
            blackbody(bvTemperature(BV_MIN + (BV_MAX - BV_MIN) * i / (COL_N - 1)), rgb);
            COL[3 * i] = (float) rgb[0]; COL[3 * i + 1] = (float) rgb[1]; COL[3 * i + 2] = (float) rgb[2];
        }
    }

    /** Effective temperature (K) of a star of colour index B−V (Ballesteros 2012). */
    static double bvTemperature(double bv) {
        bv = Math.max(BV_MIN, Math.min(BV_MAX, bv));
        return 4600 * (1 / (0.92 * bv + 1.7) + 1 / (0.92 * bv + 0.62));
    }

    /**
     * Linear sRGB of a blackbody at {@code t} kelvin, scaled to luminance 1: Planck's law
     * through the CIE 1931 colour-matching functions (Wyman, Sloan &amp; Shirley's 2013 fit),
     * to the sRGB primaries with their D65 white. A 6500 K star is white, the Sun (5772 K)
     * faintly warm, Betelgeuse orange, Rigel blue-white. Returns the luminance before that
     * scaling (in arbitrary but fixed units), to compare blackbodies' brightness.
     */
    static double blackbody(double t, double[] out) {
        double X = 0, Y = 0, Z = 0;
        for (double l = 380; l <= 780; l += 5) {
            double lm = l * 1e-9;
            double b = 1 / (Math.pow(lm, 5) * Math.expm1(1.4388e-2 / (lm * t)));
            X += b * (1.056 * g(l, 599.8, 37.9, 31.0) + 0.362 * g(l, 442.0, 16.0, 26.7) - 0.065 * g(l, 501.1, 20.4, 26.2));
            Y += b * (0.821 * g(l, 568.8, 46.9, 40.5) + 0.286 * g(l, 530.9, 16.3, 31.1));
            Z += b * (1.217 * g(l, 437.0, 11.8, 36.0) + 0.681 * g(l, 459.0, 26.0, 13.8));
        }
        double r = Math.max(0, 3.2406 * X - 1.5372 * Y - 0.4986 * Z);
        double gg = Math.max(0, -0.9689 * X + 1.8758 * Y + 0.0415 * Z);
        double bb = Math.max(0, 0.0557 * X - 0.2040 * Y + 1.0570 * Z);
        double lum = 0.2126 * r + 0.7152 * gg + 0.0722 * bb;
        out[0] = r / lum; out[1] = gg / lum; out[2] = bb / lum;
        return lum;
    }

    private static double g(double l, double mu, double s1, double s2) {
        double s = l < mu ? s1 : s2, d = (l - mu) / s;
        return Math.exp(-0.5 * d * d);
    }

    /** Linear RGB of unit luminance for colour index {@code bv} (tabulated {@link #blackbody}). */
    static void starColour(double bv, float[] out) {
        double u = (Math.max(BV_MIN, Math.min(BV_MAX, bv)) - BV_MIN) / (BV_MAX - BV_MIN) * (COL_N - 1);
        int i = Math.min(COL_N - 2, (int) u);
        double f = u - i;
        for (int c = 0; c < 3; c++) out[c] = (float) (COL[3 * i + c] * (1 - f) + COL[3 * i + 3 + c] * f);
    }

    // --- the bright stars, at the date -------------------------------------------------------

    /** Refresh the Bright Star Catalogue's directions (proper motion) when the date moves a year. */
    private synchronized void ensureBright(StarCatalog cat, double years) {
        if (bx != null && Math.abs(years - bscYears) < 1) return;
        int n = cat.n;
        float[] x = new float[n], y = new float[n], z = new float[n], r = new float[n], g = new float[n], b = new float[n];
        float[] rgb = new float[3];
        for (int i = 0; i < n; i++) {
            double[] e = cat.directionAt(i, years);
            double[] q = Astro.eclToEq(e[0], e[1], e[2]);
            x[i] = (float) q[0]; y[i] = (float) q[1]; z[i] = (float) q[2];
            double f = Math.pow(10, -0.4 * (cat.vmag[i] - 10));
            starColour(cat.bv[i], rgb);
            r[i] = (float) (f * rgb[0]); g[i] = (float) (f * rgb[1]); b[i] = (float) (f * rgb[2]);
        }
        bx = x; by = y; bz = z; br = r; bg = g; bb = b;
        bscYears = years;
    }

    // --- rendering ----------------------------------------------------------------------------

    /**
     * A pinhole camera: {@code rot} (row-major 3 × 3) turns an equatorial unit vector into
     * camera axes (x right, y down, z toward the viewer, so visible directions have z &lt; 0); a
     * direction lands at pixel ({@code cx + f·x/−z}, {@code cy + f·y/−z}).
     */
    record View(double[] rot, double f, double cx, double cy) {}

    /**
     * Add the sky's linear light to {@code buf} (w × h, RGB interleaved).
     *
     * @param scale   linear value of 1 S10: {@link #S10} · 2^EV
     * @param eye     as the dark-adapted eye sees it: each star's light pooled over
     *                {@link #EYE_CELL_DEG2}, the diffuse light smoothed to that size and nearly
     *                colourless. Otherwise as a camera: a star's light falls on its own pixels
     *                (whose solid angle shrinks as the view zooms in).
     * @param pxScale device pixels per screen pixel, each way (HiDPI, supersampling): the eye's
     *                cell covers that many more of them
     */
    void render(float[] buf, int w, int h, View v, double scale, boolean eye, double pxScale,
                StarCatalog cat, double years) {
        double cellDeg2 = eye ? EYE_CELL_DEG2 / (pxScale * pxScale) : 0;
        renderDiffuse(buf, w, h, v, scale, eye ? Math.toRadians(Math.sqrt(EYE_CELL_DEG2)) : 0,
                eye ? EYE_SATURATION : 1);
        if (cat != null) {
            ensureBright(cat, years);
            splatAll(buf, w, h, v, scale, cellDeg2, bx, by, bz, br, bg, bb, bx.length);
        }
        splatAll(buf, w, h, v, scale, cellDeg2, tx, ty, tz, tr, tg, tb, nTycho);
    }

    private static final int STEP = 4;

    /** The diffuse light, evaluated every {@link #STEP} pixels and interpolated between. */
    private void renderDiffuse(float[] buf, int w, int h, View v, double scale, double minFoot, double sat) {
        int gw = (w + STEP - 1) / STEP + 1, gh = (h + STEP - 1) / STEP + 1;
        float[] grid = new float[gw * gh * 3];
        double[] m = v.rot();
        // Each grid node stands for STEP pixels: prefilter the map to that footprint.
        double foot = STEP / v.f();
        float cs = (float) sat;
        IntStream.range(0, gh).parallel().forEach(gy -> {
            double[] s = new double[3];
            for (int gx = 0; gx < gw; gx++) {
                double cxv = (gx * STEP - v.cx()) / v.f(), cyv = (gy * STEP - v.cy()) / v.f(), czv = -1;
                double n = Math.sqrt(cxv * cxv + cyv * cyv + 1);
                // camera → equatorial: the transpose of rot
                double ex = (m[0] * cxv + m[3] * cyv + m[6] * czv) / n;
                double ey = (m[1] * cxv + m[4] * cyv + m[7] * czv) / n;
                double ez = (m[2] * cxv + m[5] * cyv + m[8] * czv) / n;
                // Off-axis a pixel spans less angle (by cos² across the view): fold that in.
                sample(ex, ey, ez, Math.max(minFoot, foot / (n * n)), s);
                double lum = 0.2126 * s[0] + 0.7152 * s[1] + 0.0722 * s[2];
                int o = (gy * gw + gx) * 3;
                for (int c = 0; c < 3; c++) grid[o + c] = (float) ((lum + (s[c] - lum) * cs) * scale);
            }
        });
        IntStream.range(0, h).parallel().forEach(y -> {
            int gy = y / STEP;
            float fy = (y - gy * STEP) / (float) STEP;
            for (int x = 0; x < w; x++) {
                int gx = x / STEP;
                float fx = (x - gx * STEP) / (float) STEP;
                int a = (gy * gw + gx) * 3, b = a + 3, c = a + gw * 3, d = c + 3, o = (y * w + x) * 3;
                for (int k = 0; k < 3; k++) {
                    float top = grid[a + k] + (grid[b + k] - grid[a + k]) * fx;
                    float bot = grid[c + k] + (grid[d + k] - grid[c + k]) * fx;
                    buf[o + k] += top + (bot - top) * fy;
                }
            }
        });
    }

    /**
     * Surface brightness (S10 per channel) toward equatorial unit vector (x, y, z), averaged
     * over a footprint {@code foot} radians across: trilinear between the two mip levels whose
     * texels bracket it.
     */
    void sample(double x, double y, double z, double foot, double[] out) {
        double ra = SphereRaster.atan2(y, x), dec = SphereRaster.atan2(z, Math.sqrt(x * x + y * y));
        // Map: RA 0 at the centre, increasing to the left; Dec +90 at the top.
        double u = 0.5 - ra / (2 * Math.PI), vv = 0.5 - dec / Math.PI;
        double level = Math.log(foot / (Math.PI / mipH[0])) / Math.log(2);
        if (!(level > 0)) level = 0;
        int l0 = Math.min(mip.length - 1, (int) level);
        double t = Math.min(1, level - l0);
        bilinear(l0, u, vv, out);
        if (t > 0.01 && l0 + 1 < mip.length) {
            double r0 = out[0], g0 = out[1], b0 = out[2];
            bilinear(l0 + 1, u, vv, out);
            out[0] = r0 + (out[0] - r0) * t; out[1] = g0 + (out[1] - g0) * t; out[2] = b0 + (out[2] - b0) * t;
        }
    }

    private void bilinear(int l, double u, double v, double[] out) {
        int w = mipW[l], h = mipH[l];
        byte[] p = mip[l];
        double fu = u * w - 0.5, fv = v * h - 0.5;
        int x0 = (int) Math.floor(fu), y0 = (int) Math.floor(fv);
        double ax = fu - x0, ay = fv - y0;
        int xa = Math.floorMod(x0, w), xb = Math.floorMod(x0 + 1, w);
        int ya = Math.max(0, Math.min(h - 1, y0)), yb = Math.max(0, Math.min(h - 1, y0 + 1));
        int i00 = (ya * w + xa) * 3, i10 = (ya * w + xb) * 3, i01 = (yb * w + xa) * 3, i11 = (yb * w + xb) * 3;
        for (int c = 0; c < 3; c++) {
            double top = DECODE[p[i00 + c] & 0xFF] * (1 - ax) + DECODE[p[i10 + c] & 0xFF] * ax;
            double bot = DECODE[p[i01 + c] & 0xFF] * (1 - ax) + DECODE[p[i11 + c] & 0xFF] * ax;
            out[c] = top + (bot - top) * ay;
        }
    }

    private static final double DEG2_PER_SR = Math.pow(180 / Math.PI, 2);

    private void splatAll(float[] buf, int w, int h, View v, double scale, double cellDeg2,
                          float[] x, float[] y, float[] z, float[] r, float[] g, float[] b, int n) {
        double[] m = v.rot();
        double f = v.f(), f2 = f * f;
        double margin = 2 + HALO_R0 * 40;
        double tanX = (Math.max(v.cx(), w - v.cx()) + margin) / f, tanY = (Math.max(v.cy(), h - v.cy()) + margin) / f;
        for (int i = 0; i < n; i++) {
            double cz = m[6] * x[i] + m[7] * y[i] + m[8] * z[i];
            if (cz > -1e-3) continue;
            double cx = m[0] * x[i] + m[1] * y[i] + m[2] * z[i];
            if (Math.abs(cx) > -cz * tanX) continue;
            double cy = m[3] * x[i] + m[4] * y[i] + m[5] * z[i];
            if (Math.abs(cy) > -cz * tanY) continue;
            // Pooling area: the eye's cell, or this pixel's solid angle (cos³ of the off-axis angle / f²).
            double area = cellDeg2 > 0 ? cellDeg2 : -cz * cz * cz / f2 * DEG2_PER_SR;
            double k = scale / area;
            double er = r[i] * k, eg = g[i] * k, eb = b[i] * k;
            if (Math.max(er, Math.max(eg, eb)) < MIN_ENERGY) continue;
            splat(buf, w, h, v.cx() + f * cx / -cz, v.cy() + f * cy / -cz, er, eg, eb);
        }
    }

    /**
     * Spread one star's light (pixel-summed linear RGB {@code er, eg, eb}) at (sx, sy): the
     * Gaussian core integrated over each pixel, plus the halo out to where it stops showing.
     */
    static void splat(float[] buf, int w, int h, double sx, double sy, double er, double eg, double eb) {
        double core = 1 - HALO;
        int ix = (int) Math.floor(sx), iy = (int) Math.floor(sy);
        double[] wx = new double[7], wy = new double[7];
        for (int k = 0; k < 7; k++) {
            int px = ix - 3 + k, py = iy - 3 + k;
            wx[k] = phi((px + 1 - sx) / CORE_SIGMA) - phi((px - sx) / CORE_SIGMA);
            wy[k] = phi((py + 1 - sy) / CORE_SIGMA) - phi((py - sy) / CORE_SIGMA);
        }
        for (int j = 0; j < 7; j++) {
            int py = iy - 3 + j;
            if (py < 0 || py >= h || wy[j] < 1e-7) continue;
            for (int i = 0; i < 7; i++) {
                int px = ix - 3 + i;
                if (px < 0 || px >= w) continue;
                double wgt = core * wx[i] * wy[j];
                if (wgt < 1e-7) continue;
                int o = (py * w + px) * 3;
                buf[o] += (float) (er * wgt); buf[o + 1] += (float) (eg * wgt); buf[o + 2] += (float) (eb * wgt);
            }
        }
        // Halo: Moffat β = 1.5, I(r) = (β−1)/(π r0²)·(1 + r²/r0²)^−β; out to where it falls
        // below a display code's worth near black.
        double e = Math.max(er, Math.max(eg, eb)) * HALO;
        double peak = e * 0.5 / (Math.PI * HALO_R0 * HALO_R0);
        double floor = HALO_FLOOR;
        if (peak < floor) return;
        int rad = (int) Math.min(256, Math.ceil(HALO_R0 * Math.sqrt(Math.pow(peak / floor, 2 / 3.0) - 1)));
        double hr = er * HALO * 0.5 / (Math.PI * HALO_R0 * HALO_R0), hg = eg * HALO * 0.5 / (Math.PI * HALO_R0 * HALO_R0),
               hb = eb * HALO * 0.5 / (Math.PI * HALO_R0 * HALO_R0);
        double inv = 1 / (HALO_R0 * HALO_R0);
        int y0 = Math.max(0, iy - rad), y1 = Math.min(h - 1, iy + rad), x0 = Math.max(0, ix - rad), x1 = Math.min(w - 1, ix + rad);
        for (int py = y0; py <= y1; py++) {
            double dy = py + 0.5 - sy;
            for (int px = x0; px <= x1; px++) {
                double dx = px + 0.5 - sx, q = 1 + (dx * dx + dy * dy) * inv;
                double wgt = 1 / (q * Math.sqrt(q));
                if (wgt * peak < floor * 0.5) continue;
                int o = (py * w + px) * 3;
                buf[o] += (float) (hr * wgt); buf[o + 1] += (float) (hg * wgt); buf[o + 2] += (float) (hb * wgt);
            }
        }
    }

    /** Halo light below which it can't change a display code near black. */
    private static final double HALO_FLOOR = 1.5e-4;

    /**
     * How far (pixels from the centre) {@link #splat} or {@link #discHalo} draws for a source of
     * radius {@code r} pixels (0 for a point) whose brightest channel's pixel-summed light is
     * {@code e}.
     */
    static double haloReach(double e, double r) {
        double peak = e * HALO * 0.5 / (Math.PI * HALO_R0 * HALO_R0);
        if (peak < HALO_FLOOR) return r + 4;
        return Math.sqrt(r * r + HALO_R0 * HALO_R0 * (Math.pow(peak / HALO_FLOOR, 2 / 3.0) - 1)) + 4;
    }

    /**
     * The halo of the point spread function round a bright disc of radius {@code r} pixels at
     * (sx, sy), whose pixel-summed light is (er, eg, eb), and over the disc itself (glare veils
     * the disc too, which shows where a body in front hides part of it). It is the lesser of two
     * limits of the halo convolved with a uniform disc, each an upper bound. Far from the disc,
     * or for a disc small beside the halo's core, it is a star's halo ({@link #splat}) measured
     * from the disc's edge. Near a large disc's limb, it is the halo of a half-plane of the
     * disc's surface brightness L: for this halo, HALO L (1/2 - atan(x / r0) / pi) at x pixels
     * outside the limb (negative inside). So it is HALO L / 2 at the limb and HALO L deep inside.
     * Nothing is added beyond {@code reach} pixels or outside rows [y0, y1).
     */
    static void discHalo(float[] buf, int w, int y0, int y1, double sx, double sy, double r, double reach,
                         double er, double eg, double eb) {
        double k = HALO * 0.5 / (Math.PI * HALO_R0 * HALO_R0), inv = 1 / (HALO_R0 * HALO_R0);
        double plane = r > 0 ? HALO / (Math.PI * r * r) : Double.POSITIVE_INFINITY;   // per unit of pixel-summed light
        int x0 = Math.max(0, (int) Math.floor(sx - reach)), x1 = Math.min(w - 1, (int) Math.ceil(sx + reach));
        double r2 = r * r, reach2 = reach * reach;
        for (int py = y0; py < y1; py++) {
            double dy = py + 0.5 - sy, dy2 = dy * dy;
            if (dy2 > reach2) continue;
            for (int px = x0; px <= x1; px++) {
                double dx = px + 0.5 - sx, d2 = dx * dx + dy2;
                if (d2 > reach2) continue;
                double q = d2 <= r2 ? 1 : 1 + (d2 - r2) * inv;
                double wgt = k / (q * Math.sqrt(q));
                if (r > 0) wgt = Math.min(wgt, plane * (0.5 - Math.atan((Math.sqrt(d2) - r) / HALO_R0) / Math.PI));
                int o = (py * w + px) * 3;
                buf[o] += (float) (er * wgt); buf[o + 1] += (float) (eg * wgt); buf[o + 2] += (float) (eb * wgt);
            }
        }
    }

    /** Standard normal CDF (Abramowitz &amp; Stegun 7.1.26, |error| &lt; 1.5e−7). */
    static double phi(double x) {
        double z = Math.abs(x) / Math.sqrt(2), t = 1 / (1 + 0.3275911 * z);
        double erf = 1 - (((((1.061405429 * t - 1.453152027) * t) + 1.421413741) * t - 0.284496736) * t + 0.254829592) * t * Math.exp(-z * z);
        return x >= 0 ? 0.5 * (1 + erf) : 0.5 * (1 - erf);
    }

    // --- to the screen ------------------------------------------------------------------------

    /**
     * Encode linear {@code buf} for display into {@code out} (packed RGB): the renderer's tone
     * curve and sRGB encoding, with half a code of noise so the darkest gradients of the sky
     * don't band.
     */
    static void encode(float[] buf, int[] out, int w, int h) {
        IntStream.range(0, h).parallel().forEach(y -> {
            for (int x = 0; x < w; x++) {
                int o = (y * w + x) * 3;
                int hsh = (x * 0x27d4eb2d) ^ (y * 0x165667b1);          // per-pixel hash for the noise
                hsh = (hsh ^ (hsh >>> 15)) * 0x2c1b3c6d;
                hsh ^= hsh >>> 12;
                out[y * w + x] = code(buf[o], hsh) << 16 | code(buf[o + 1], hsh >>> 10) << 8 | code(buf[o + 2], hsh >>> 20);
            }
        });
    }

    private static final int ENC_N = 1 << 16;
    /** Display code (fractional) of linear value i / (ENC_N − 1), from 0 to 1: fine enough at
     *  the dark end that one step is under a twentieth of a code. */
    private static final float[] ENC = new float[ENC_N + 1];
    static {
        for (int i = 0; i <= ENC_N; i++) ENC[i] = (float) (255 * LinearLight.toSrgb(LinearLight.tone(i / (double) (ENC_N - 1))));
    }

    /** Display code of linear {@code x}, with noise from the low 10 bits of {@code bits}. */
    private static int code(float x, int bits) {
        if (x <= 0) return 0;
        double c = x < 1 ? ENC[(int) (x * (ENC_N - 1) + 0.5f)] : 255 * LinearLight.toSrgb(LinearLight.tone(x));
        int k = (int) (c + (bits & 1023) / 1024.0);                      // round with noise
        return k > 255 ? 255 : k;
    }
}
