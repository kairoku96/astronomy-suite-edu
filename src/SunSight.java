import java.util.List;

/**
 * The Sun as the eye sees it past the bodies in front of it, by rays from the eye: how much of
 * its light gets through, where it is seen, and the glare that light makes (see
 * SolarSystemSimulation.drawSunGlare). Everything is worked in directions from the eye, in the
 * view frame (x right, y up, z toward the viewer), so a body is exactly the cone it fills,
 * however near, large or far off the view axis it is: the circle on screen that a body is drawn
 * round is only that cone's outline seen straight on, and a near body off the axis is drawn
 * stretched well beyond it.
 *
 * <p>The Sun's disc is sampled on a grid of rays. A body's air bends each ray that grazes it
 * (see {@link Atmosphere.Limb}). A point of the Sun's disc an angle θ from a body's centre is
 * seen along the eye ray of impact parameter b whose bent path ends there, asin(b/k) − δ(b) = θ
 * (k: the eye's distance in the body's radii): lifted away from the body to asin(b/k), dimmed and
 * reddened by the path, and squashed against the limb, its light shrunk by the squashing as its
 * brightness per solid angle is kept. A point no bent ray reaches is hidden by the solid body.
 */
final class SunSight {
    private SunSight() { }

    /**
     * A body in front of the Sun: the unit direction from the eye to its centre, the eye's
     * distance from it in its radii, and its air's rays (null: none, or none modelled).
     */
    record Occluder(double x, double y, double z, double k, Atmosphere.Limb limb) {
        /** The angular radius of its solid outline. */
        double radius() { return Math.asin(Math.min(1, 1 / k)); }
        /** The angular radius of its air's outline (its solid one with no air). */
        double reach() { return limb == null ? radius() : Math.asin(Math.min(1, limb.b1 / k)) + limb.t[3]; }
    }

    /** The angle between unit vectors a and b, exact for small angles. */
    static double angle(double ax, double ay, double az, double bx, double by, double bz) {
        double cx = ay * bz - az * by, cy = az * bx - ax * bz, cz = ax * by - ay * bx;
        return Math.atan2(Math.sqrt(cx * cx + cy * cy + cz * cz), ax * bx + ay * by + az * bz);
    }

    /**
     * The Sun's disc traced ray by ray on an n × n grid across it: for cell i (row-major), where
     * it is seen, {@code dir[3i..]} (the unit direction its light arrives from, bent by any air
     * it passed), its light {@code light[3i..]} per channel (0 where a body hides it or the cell
     * is off the disc), and the solid angle its image fills over its own, {@code share[i]}.
     * {@code full} is the light of the whole disc per channel, in the same units; {@code in}
     * the number of cells on the disc.
     */
    record Seen(int n, double[] dir, double[] light, double[] share, double[] full, int in) { }

    /**
     * Trace the Sun's disc (unit direction {@code sun} to its centre, angular radius
     * {@code alpha}) past {@code occ} on an n × n grid, each point with the photosphere's limb
     * darkening (SolarDisc).
     */
    static Seen trace(double[] sun, double alpha, List<Occluder> occ, int n) {
        // Axes across the line of sight to the Sun.
        double sx = sun[0], sy = sun[1], sz = sun[2];
        double ax, ay, az;
        if (Math.abs(sz) < 0.9) { ax = -sy; ay = sx; az = 0; } else { ax = 0; ay = -sz; az = sy; }
        double an = Math.sqrt(ax * ax + ay * ay + az * az);
        ax /= an; ay /= an; az /= an;
        double bx = sy * az - sz * ay, by = sz * ax - sx * az, bz = sx * ay - sy * ax;
        double ta = Math.tan(alpha);
        double[] lt = new double[4], sl = new double[3], w = new double[3];
        double[] dir = new double[3 * n * n], light = new double[3 * n * n], shares = new double[n * n];
        double[] full = new double[3];
        int in = 0;
        for (int j = 0; j < n; j++)
            for (int i = 0; i < n; i++) {
                int cell = j * n + i;
                double u = n == 1 ? 0 : (i + 0.5) / n * 2 - 1, v = n == 1 ? 0 : 1 - (j + 0.5) / n * 2;
                double rr = u * u + v * v;
                double dx = sx + ta * (u * ax + v * bx), dy = sy + ta * (u * ay + v * by), dz = sz + ta * (u * az + v * bz);
                double dn = Math.sqrt(dx * dx + dy * dy + dz * dz);
                dx /= dn; dy /= dn; dz /= dn;
                dir[3 * cell] = dx; dir[3 * cell + 1] = dy; dir[3 * cell + 2] = dz;
                if (rr > 1) continue;
                in++;
                SolarDisc.limb(Math.sqrt(1 - rr), sl);
                full[0] += sl[0]; full[1] += sl[1]; full[2] += sl[2];
                w[0] = w[1] = w[2] = 1;
                double share = 1;
                boolean hidden = false;
                for (Occluder o : occ) {
                    double th = angle(dx, dy, dz, o.x(), o.y(), o.z());
                    if (o.limb() == null) {
                        if (th < o.radius()) { hidden = true; break; }
                        continue;
                    }
                    Atmosphere.Limb L = o.limb();
                    double k = o.k();
                    if (th >= Math.asin(Math.min(1, L.b1 / k))) continue;        // above the air
                    double lo = L.b0, hi = L.b1;
                    if (end(L, k, lo, lt) > th) { hidden = true; break; }       // no ray reaches it
                    for (int it = 0; it < 40; it++) {
                        double mid = 0.5 * (lo + hi);
                        if (end(L, k, mid, lt) <= th) lo = mid; else hi = mid;
                    }
                    double b = 0.5 * (lo + hi), h = 1e-5 * (L.b1 - L.b0);
                    double ti = Math.asin(b / k);
                    // Solid angle of the image over that of the source: sin ti dti / (sin θ dθ).
                    double b2 = Math.min(L.b1, b + h), b1 = Math.max(L.b0, b - h);
                    double dth = end(L, k, b2, lt) - end(L, k, b1, lt), dti = Math.asin(b2 / k) - Math.asin(b1 / k);
                    double sq = dth > 0 && th > 0 ? Math.min(1, Math.sin(ti) * dti / (Math.sin(th) * dth)) : 0;
                    L.at(b, lt);
                    for (int c = 0; c < 3; c++) w[c] *= lt[c] * sq;
                    share *= sq;
                    // Seen lifted to ti from the body's centre, in the plane of the centre and the point.
                    double ex = dx - Math.cos(th) * o.x(), ey = dy - Math.cos(th) * o.y(), ez = dz - Math.cos(th) * o.z();
                    double en = Math.sqrt(ex * ex + ey * ey + ez * ez);
                    if (en > 0) {
                        double c = Math.cos(ti), s = Math.sin(ti) / en;
                        dx = c * o.x() + s * ex; dy = c * o.y() + s * ey; dz = c * o.z() + s * ez;
                    }
                }
                dir[3 * cell] = dx; dir[3 * cell + 1] = dy; dir[3 * cell + 2] = dz;
                if (hidden || !(share > 0)) continue;
                for (int c = 0; c < 3; c++) light[3 * cell + c] = w[c] * sl[c];
                shares[cell] = share;
            }
        return new Seen(n, dir, light, shares, full, in);
    }

    /**
     * The Sun's light that gets past {@code occ}: {x, y, z, er, eg, eb, tr, tg, tb}, the unit
     * direction of the light's centroid, the share of the whole disc's light seen per channel,
     * and the brightness per solid angle of what is seen relative to the disc's mean, per
     * channel (below 1 where it is seen through air). See {@link #trace}.
     */
    static double[] visible(double[] sun, double alpha, List<Occluder> occ, int n) {
        Seen s = trace(sun, alpha, occ, n);
        double[] seen = new double[3];
        double cx = 0, cy = 0, cz = 0, area = 0;
        for (int i = 0; i < n * n; i++) {
            if (!(s.share()[i] > 0)) continue;
            double lr = s.light()[3 * i], lg = s.light()[3 * i + 1], lb = s.light()[3 * i + 2];
            seen[0] += lr; seen[1] += lg; seen[2] += lb;
            double y = 0.2126 * lr + 0.7152 * lg + 0.0722 * lb;
            cx += s.dir()[3 * i] * y; cy += s.dir()[3 * i + 1] * y; cz += s.dir()[3 * i + 2] * y;
            area += s.share()[i];
        }
        double cn = Math.sqrt(cx * cx + cy * cy + cz * cz);
        if (!(area > 0) || !(cn > 0)) return new double[]{sun[0], sun[1], sun[2], 0, 0, 0, 0, 0, 0};
        double[] o = {cx / cn, cy / cn, cz / cn, 0, 0, 0, 0, 0, 0};
        for (int c = 0; c < 3; c++) {
            o[3 + c] = seen[c] / s.full()[c];
            o[6 + c] = (seen[c] / area) / (s.full()[c] / s.in());
        }
        return o;
    }

    /**
     * A camera's diffraction rays: the star round a bright light in a photograph, made by the
     * blades of the lens's iris (no eye sees them). In the Fraunhofer pattern of an aperture the
     * light far from the core comes from its edges (by the divergence theorem the aperture's
     * transform is a sum over its boundary), each point of an edge sending its light along the
     * edge's normal there. For an iris of N blades at f/N_f (circumradius ρ = f / (2 N_f), blade
     * edge L = 2ρ sin(π/N), area A = ½ N ρ² sin(2π/N)) one edge's share of the light per radian
     * out from the centre, θ out, is L λ / (4π² A θ²); per pixel of pitch p (sensor length),
     * r pixels out, that is m N_f λ / (π² N cos(π/N) p r²), with m the edges facing that way
     * (1 for odd N, whose N edges make 2N rays; 2 for even N, whose opposite edges pair up into
     * N rays).
     *
     * <p>A straight blade sends all of that along one line: a thin spike. Real blades are
     * curved, so an edge's normal turns through an angle Δφ along it, and by stationary phase
     * each direction in that fan takes the light of the point of the edge facing it, evenly:
     * the ray is a wedge Δφ wide that opens with distance, its light per pixel falling as
     * 1 / (Δφ r³), softer and fading as it spreads. Δφ is {@code curve} of the 2π/N a fully round
     * (circular) iris would give, where the wedges close up into the round aperture's even halo.
     * The wedge is drawn as a Gaussian across of the fan's own spread (Δφ/√12 in angle), on top
     * of the edge's diffraction width λ / L (λ N_f / (p sin(π/N)) px); below about λ N_f / p
     * from the source the 1/r² law gives way to the core and is softened there. Longer waves
     * spread further: the rays are redder at their tips.</p>
     *
     * <p>Every traced ray of the Sun's disc that gets past the bodies in front ({@link #trace})
     * casts its rays from where it is seen, so a sliver of the Sun over a limb makes a star from
     * that sliver alone, and a whole disc spreads each ray's root as wide as itself.</p>
     */
    static final class Spikes {
        /** Below this (linear light) a pixel isn't touched. */
        private static final double FLOOR = 2e-4;
        /** Ratio between the tabulated spreads across a ray. */
        private static final double STEP = 1.12;
        /** Bin width (px) of the source's light projected across a ray. */
        private static final double BIN = 0.5;
        /**
         * The source's light (pixel-summed, display units) above which its rays are drawn softer
         * than optics alone would give (see {@link #knee}): a Sun no more than about this bright
         * makes the rays of the photographs.
         */
        static final double KNEE = 5e5;
        final int blades;
        final double fNumber, pitch, curve;
        /**
         * Light above this (pixel-summed, display units, the brightest channel) counts only
         * logarithmically toward the rays: light L draws them as k (1 + ln(L / k)). An iris's
         * diffraction is linear, so a Sun overexposed a millionfold (a frame exposed for the
         * night side's cities) would throw rays right across it; photographs of the Sun are
         * exposed for daylight, so this keeps such frames' rays as strong as theirs. Infinite
         * (the default): plain optics.
         */
        double knee = Double.POSITIVE_INFINITY;

        /**
         * An iris of {@code blades} blades at f/{@code fNumber}, curved {@code curve} of the way
         * to a circle (0: straight, spikes); {@code pitch}: sensor metres per pixel.
         */
        Spikes(int blades, double fNumber, double pitch, double curve) {
            this.blades = blades; this.fNumber = fNumber; this.pitch = pitch;
            this.curve = Math.max(0, Math.min(1, curve));
        }

        /** The light per pixel along one ray at 1 px out, per unit of light, at wavelength {@code lambdaM}: K, so the ray carries K / r² per pixel of its length. */
        double strength(double lambdaM) {
            int m = blades % 2 == 0 ? 2 : 1;
            return m * fNumber * lambdaM / (Math.PI * Math.PI * blades * Math.cos(Math.PI / blades) * pitch);
        }

        /** A straight edge's spike width scale (px) at wavelength {@code lambdaM}. */
        double width(double lambdaM) { return lambdaM * fNumber / (pitch * Math.sin(Math.PI / blades)); }

        /** The angle (radians) a blade's normal turns through: the wedge's width. */
        double fan() { return curve * 2 * Math.PI / blades; }

        /**
         * Add the rays of sources at (sx[i], sy[i]) px, each of light {@code light[3i..]} (pixel-summed,
         * RGB) spread over a square cell {@code cell} px wide, to {@code buf} (w × h, RGB).
         */
        void draw(float[] buf, int w, int h, double[] sx, double[] sy, double[] light, double cell) {
            int ns = sx.length;
            // Only sources with light, at finite places, cast rays.
            boolean[] lit = new boolean[ns];
            double cx = 0, cy = 0, et = 0, emaxAll = 0;
            for (int i = 0; i < ns; i++) {
                double e = light[3 * i] + light[3 * i + 1] + light[3 * i + 2];
                if (!(e > 0) || !Double.isFinite(e) || !Double.isFinite(sx[i]) || !Double.isFinite(sy[i])) continue;
                lit[i] = true;
                cx += sx[i] * e; cy += sy[i] * e; et += e;
                emaxAll += Math.max(light[3 * i], Math.max(light[3 * i + 1], light[3 * i + 2]));
            }
            if (!(et > 0)) return;
            cx /= et; cy /= et;
            double gain = emaxAll > knee ? knee * (1 + Math.log(emaxAll / knee)) / emaxAll : 1;
            // How far across a ray the sources may spread: the frame's size and a cell's, beyond
            // which a source (a projection gone wild) is left out rather than sizing the bins.
            double span = Math.hypot(w, h) + 2 * cell;
            double[] lam = Atmosphere.LAMBDA_NM;
            double[] K = new double[3], r0 = new double[3], sig = new double[3];
            for (int c = 0; c < 3; c++) {
                double l = lam[c] * 1e-9;
                K[c] = strength(l) * gain;
                r0[c] = l * fNumber / pitch;
                double wd = 0.44 * width(l);
                sig[c] = Math.sqrt(wd * wd + 1 / 12.0);                   // and the pixel's own width
            }
            double fanSd = fan() / Math.sqrt(12);                         // the wedge's spread, radians
            // How far a ray stays above the floor: K E / r² along a line, K E / (√(2π) σ r²) at the
            // middle of a wedge, σ = r fanSd.
            double reach = fanSd > 0 ? Math.cbrt(K[0] * emaxAll / (Math.sqrt(2 * Math.PI) * fanSd * FLOOR))
                                     : Math.sqrt(K[0] * emaxAll / FLOOR);
            reach = Math.min(reach, Math.hypot(w, h) + 2 * cell);
            double sigMin = Math.min(sig[0], Math.min(sig[1], sig[2]));
            double sigTop = Math.sqrt(sig[0] * sig[0] + reach * reach * fanSd * fanSd) * STEP;
            int levels = (int) Math.ceil(Math.log(sigTop / sigMin) / Math.log(STEP)) + 1;
            int lines = blades % 2 == 0 ? blades / 2 : blades;
            for (int k = 0; k < lines; k++) {
                double phi = Math.PI / 2 + Math.PI * k / lines;          // one ray straight up
                double dx = Math.cos(phi), dy = Math.sin(phi), nx = -dy, ny = dx;
                // The sources' light projected across the ray, in bins, a cell's light spread over
                // its width across (its square's projection, near enough).
                double tmin = Double.MAX_VALUE, tmax = -Double.MAX_VALUE;
                for (int i = 0; i < ns; i++) {
                    if (!lit[i]) continue;
                    double t = (sx[i] - cx) * nx + (sy[i] - cy) * ny;
                    if (Math.abs(t) > span) continue;
                    tmin = Math.min(tmin, t); tmax = Math.max(tmax, t);
                }
                if (tmin > tmax) continue;
                double half = 0.5 * cell * (Math.abs(nx) + Math.abs(ny));
                tmin -= half; tmax += half;
                int nb = (int) Math.ceil((tmax - tmin) / BIN) + 1;
                double[] bl = new double[3 * nb];
                for (int i = 0; i < ns; i++) {
                    if (!lit[i]) continue;
                    double t = (sx[i] - cx) * nx + (sy[i] - cy) * ny;
                    if (Math.abs(t) > span) continue;
                    double a = t - half, b = t + half;
                    int j0 = Math.max(0, (int) Math.floor((a - tmin) / BIN)), j1 = Math.min(nb - 1, (int) Math.floor((b - tmin) / BIN));
                    for (int j = j0; j <= j1; j++) {
                        double lo = Math.max(a, tmin + j * BIN), hi = Math.min(b, tmin + (j + 1) * BIN);
                        double f = half > 0 ? Math.max(0, hi - lo) / (b - a) : 1;
                        if (f > 0) for (int c = 0; c < 3; c++) bl[3 * j + c] += light[3 * i + c] * f;
                    }
                }
                // That profile blurred across by each spread σ_l = sigMin·STEP^l, out to 4σ either side.
                // The levels are independent, so they run in parallel; each level's Gaussian taps are
                // worked out once for its three colours (the widest are a thousand taps across).
                final double[][] prof = new double[levels * 3][];
                final int[] off = new int[levels];
                final int fnb = nb;
                java.util.stream.IntStream.range(0, levels).parallel().forEach(l -> {
                    double s = sigMin * Math.pow(STEP, l);
                    int pad = (int) Math.ceil(4 * s / BIN);
                    off[l] = pad;
                    double[] tap = new double[2 * pad + 1];
                    for (int q = -pad; q <= pad; q++) tap[q + pad] = gauss(q * BIN, s);
                    for (int c = 0; c < 3; c++) {
                        double[] p = new double[fnb + 2 * pad];
                        for (int j = 0; j < fnb; j++) {
                            double e = bl[3 * j + c];
                            if (!(e > 0)) continue;
                            for (int q = 0; q < tap.length; q++) p[j + q] += e * tap[q] * BIN;
                        }
                        prof[3 * l + c] = p;
                    }
                });
                final double ftmin = tmin, fcx = cx, fcy = cy, fReach = reach;
                final double tExt = Math.max(-tmin, tmax);
                boolean alongX = Math.abs(dx) >= Math.abs(dy);
                double major = alongX ? Math.abs(dx) : Math.abs(dy);
                int a0 = Math.max(0, (int) Math.floor((alongX ? cx : cy) - reach * major));
                int a1 = Math.min((alongX ? w : h) - 1, (int) Math.ceil((alongX ? cx : cy) + reach * major));
                java.util.stream.IntStream.rangeClosed(a0, a1).parallel().forEach(u -> {
                    double uc = u + 0.5;
                    // The ray's axis crosses this column (row) at vc, sAx along the ray from the centre.
                    double vc = alongX ? fcy + (uc - fcx) * dy / dx : fcx + (uc - fcy) * dx / dy;
                    double sAx = Math.abs((uc - (alongX ? fcx : fcy)) / (alongX ? dx : dy));
                    double sFar = Math.min(fReach, sAx + tExt + 1);
                    double sg = Math.sqrt(sig[0] * sig[0] + sFar * sFar * fanSd * fanSd);
                    // Across a wedge the band widens with the distance; the column meets it slantwise.
                    double hv = (tExt + 4 * sg) / major;
                    int v0 = Math.max(0, (int) Math.floor(vc - hv)), v1 = Math.min((alongX ? h : w) - 1, (int) Math.ceil(vc + hv));
                    double[] g = new double[3];
                    for (int v = v0; v <= v1; v++) {
                        double px = (alongX ? uc : v + 0.5) - fcx, py = (alongX ? v + 0.5 : uc) - fcy;
                        double s = px * dx + py * dy, t = px * nx + py * ny, s2 = s * s;
                        if (s2 > fReach * fReach) continue;
                        double x = (t - ftmin) / BIN - 0.5;
                        for (int c = 0; c < 3; c++) {
                            double sc = Math.sqrt(sig[c] * sig[c] + s2 * fanSd * fanSd);
                            double lf = Math.log(sc / sigMin) / Math.log(STEP);
                            int l = Math.max(0, Math.min(levels - 2, (int) lf));
                            double fl = Math.max(0, Math.min(1, lf - l));
                            double val = (1 - fl) * sample(prof[3 * l + c], x + off[l]) + fl * sample(prof[3 * l + 3 + c], x + off[l + 1]);
                            g[c] = val / BIN * K[c] / (s2 + r0[c] * r0[c]);
                        }
                        if (g[0] + g[1] + g[2] < FLOOR) continue;
                        int xx = alongX ? u : v, yy = alongX ? v : u;
                        int o = (yy * w + xx) * 3;
                        buf[o] += (float) g[0]; buf[o + 1] += (float) g[1]; buf[o + 2] += (float) g[2];
                    }
                });
            }
        }

        /** Linear sample of p at fractional index x (0 outside). */
        private static double sample(double[] p, double x) {
            int i = (int) Math.floor(x);
            double f = x - i;
            double a = i >= 0 && i < p.length ? p[i] : 0, b = i + 1 >= 0 && i + 1 < p.length ? p[i + 1] : 0;
            return a + (b - a) * f;
        }

        private static double gauss(double x, double s) {
            return Math.exp(-0.5 * x * x / (s * s)) / (Math.sqrt(2 * Math.PI) * s);
        }
    }

    private static double end(Atmosphere.Limb L, double k, double b, double[] lt) {
        L.at(b, lt);
        return Math.asin(Math.min(1, b / k)) - lt[3];
    }

    /**
     * The glare of the Sun's light that is seen: the halo of the point spread function
     * ({@link SkyLight#splat}'s: {@link SkyLight#HALO} of the light in a Moffat profile, β = 3/2,
     * core radius {@link SkyLight#HALO_R0} px) of every traced ray of the disc that gets through,
     * from the point on the screen where it is seen. That is the halo convolved with the image of
     * the Sun as the eye gets it: the glare lies round the light that gets through, over a body
     * in front as much as beside it (it is scattered in the eye or the lens, after the scene), and
     * none comes from light a body stops. The rays are summed as a tree of the grid's 2 × 2
     * blocks: a block small beside its distance from the pixel acts as one point of its light at
     * its centroid, corrected for the spread of its light about it (σ², the light-weighted mean
     * square distance) by the second-order term of the halo's Taylor series, (σ² / 4) ∇²P, so
     * the sum is close to the full one.
     */
    static final class Glare {
        /** A block counts as a point once its radius is under this share of its distance. */
        private static final double OPEN = 0.3;
        private final int levels;
        /** Per level: centroid (x, y) px, radius px, light (r, g, b) and σ² px², 7 per block. */
        private final double[][] node;
        private final int[] side;

        /**
         * The glare of {@code s} seen through a pinhole of focal length {@code f} px with the
         * view axis at (ox, oy); the whole disc's light, pixel-summed, is (er, eg, eb). s.n()
         * must be a power of two.
         */
        Glare(Seen s, double ox, double oy, double f, double er, double eg, double eb) {
            int n = s.n();
            int lv = 1;
            while ((1 << (lv - 1)) < n) lv++;
            levels = lv;
            node = new double[lv][];
            side = new int[lv];
            double[] leaf = new double[7 * n * n];
            double kr = er / s.full()[0], kg = eg / s.full()[1], kb = eb / s.full()[2];
            for (int i = 0; i < n * n; i++) {
                double dx = s.dir()[3 * i], dy = s.dir()[3 * i + 1], dz = Math.min(-1e-9, s.dir()[3 * i + 2]);
                int o = 7 * i;
                leaf[o] = ox + f * dx / -dz;
                leaf[o + 1] = oy - f * dy / -dz;
                leaf[o + 3] = s.light()[3 * i] * kr;
                leaf[o + 4] = s.light()[3 * i + 1] * kg;
                leaf[o + 5] = s.light()[3 * i + 2] * kb;
            }
            node[0] = leaf;
            side[0] = n;
            for (int l = 1; l < lv; l++) {
                int m = side[l - 1] / 2;
                double[] up = node[l - 1], cur = new double[7 * m * m];
                for (int j = 0; j < m; j++)
                    for (int i = 0; i < m; i++) {
                        int o = 7 * (j * m + i);
                        double wx = 0, wy = 0, ws = 0;
                        for (int c = 0; c < 4; c++) {
                            int u = 7 * ((2 * j + (c >> 1)) * 2 * m + 2 * i + (c & 1));
                            double e = up[u + 3] + up[u + 4] + up[u + 5];
                            wx += up[u] * e; wy += up[u + 1] * e; ws += e;
                            cur[o + 3] += up[u + 3]; cur[o + 4] += up[u + 4]; cur[o + 5] += up[u + 5];
                        }
                        if (!(ws > 0)) continue;
                        cur[o] = wx / ws; cur[o + 1] = wy / ws;
                        double rad = 0, var = 0;
                        for (int c = 0; c < 4; c++) {
                            int u = 7 * ((2 * j + (c >> 1)) * 2 * m + 2 * i + (c & 1));
                            double e = up[u + 3] + up[u + 4] + up[u + 5];
                            if (!(e > 0)) continue;
                            double ddx = up[u] - cur[o], ddy = up[u + 1] - cur[o + 1];
                            rad = Math.max(rad, Math.sqrt(ddx * ddx + ddy * ddy) + up[u + 2]);
                            var += e * (up[u + 6] + ddx * ddx + ddy * ddy);
                        }
                        cur[o + 2] = rad;
                        cur[o + 6] = var / ws;
                    }
                node[l] = cur;
                side[l] = m;
            }
        }

        /** Add the glare within {@code reach} px of (cx, cy) to {@code buf}, rows [y0, y1). */
        void draw(float[] buf, int w, int y0, int y1, double cx, double cy, double reach) {
            double k = SkyLight.HALO * 0.5 / (Math.PI * SkyLight.HALO_R0 * SkyLight.HALO_R0);
            double inv = 1 / (SkyLight.HALO_R0 * SkyLight.HALO_R0), open2 = 1 / (OPEN * OPEN);
            int x0 = Math.max(0, (int) Math.floor(cx - reach)), x1 = Math.min(w - 1, (int) Math.ceil(cx + reach));
            double reach2 = reach * reach;
            int top = levels - 1;
            int[] stack = new int[2 * (3 * levels + 2)];
            for (int py = y0; py < y1; py++) {
                double y = py + 0.5, dyp = y - cy;
                if (dyp * dyp > reach2) continue;
                for (int px = x0; px <= x1; px++) {
                    double x = px + 0.5, dxp = x - cx;
                    if (dxp * dxp + dyp * dyp > reach2) continue;
                    double gr = 0, gg = 0, gb = 0;
                    int sp = 0;
                    stack[sp++] = top; stack[sp++] = 0;
                    while (sp > 0) {
                        int idx = stack[--sp], l = stack[--sp];
                        double[] nd = node[l];
                        int o = 7 * idx;
                        if (nd[o + 3] + nd[o + 4] + nd[o + 5] <= 0) continue;
                        double ddx = x - nd[o], ddy = y - nd[o + 1], d2 = ddx * ddx + ddy * ddy;
                        double rad = nd[o + 2];
                        if (l > 0 && rad * rad * open2 > d2) {
                            int m = side[l], j = idx / m, i = idx % m;
                            for (int c = 0; c < 4; c++) {
                                stack[sp++] = l - 1;
                                stack[sp++] = (2 * j + (c >> 1)) * 2 * m + 2 * i + (c & 1);
                            }
                            continue;
                        }
                        double q = 1 + d2 * inv, wgt = k / (q * Math.sqrt(q));
                        // ∇²P = P (9u − 6) / (r0² (1 + u)²), u = d² / r0².
                        double uu = d2 * inv;
                        wgt *= 1 + 0.25 * nd[o + 6] * inv * (9 * uu - 6) / (q * q);
                        gr += nd[o + 3] * wgt; gg += nd[o + 4] * wgt; gb += nd[o + 5] * wgt;
                    }
                    int o = (py * w + px) * 3;
                    buf[o] += (float) gr; buf[o + 1] += (float) gg; buf[o + 2] += (float) gb;
                }
            }
        }
    }
}
