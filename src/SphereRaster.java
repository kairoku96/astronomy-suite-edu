import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;

/**
 * Building blocks for drawing the bodies straight onto the screen's pixel grid: the window of
 * device pixels a body covers, equirectangular maps with a mip pyramid and bilinear sampling,
 * a shared output raster, and fast inverse trigonometry for the per-pixel latitude/longitude.
 *
 * <p>Shading every visible device pixel once, and blitting the result unscaled, keeps a body as
 * sharp as the screen allows at any size (and on HiDPI displays), and costs only the pixels that
 * are actually on screen — a planet filling the view is shaded at full resolution rather than
 * from a capped raster stretched over it.</p>
 */
final class SphereRaster {
    private SphereRaster() { }

    // ------------------------------------------------------------------ fast inverse trig

    /**
     * arctan on [0, 1]: Abramowitz &amp; Stegun 4.4.49 (their 10-digit coefficients), measured
     * |error| ≤ 3.8×10⁻⁸ rad — about 1/40 000 of a texel of a 4096-wide map, so the texture
     * lookup is the same as with {@link Math#atan}.
     */
    private static double atanUnit(double x) {
        double x2 = x * x;
        return x * (0.9999993329 + x2 * (-0.3332985605 + x2 * (0.1994653599 + x2 * (-0.1390853351
                + x2 * (0.0964200441 + x2 * (-0.0559098861 + x2 * (0.0218612288 + x2 * -0.0040540580)))))));
    }

    /** {@link Math#atan2} to within 4×10⁻⁸ rad (returns 0 for the origin). */
    static double atan2(double y, double x) {
        double ax = Math.abs(x), ay = Math.abs(y);
        if (ax == 0 && ay == 0) return 0;
        double r = ay <= ax ? atanUnit(ay / ax) : Math.PI / 2 - atanUnit(ax / ay);
        if (x < 0) r = Math.PI - r;
        return y < 0 ? -r : r;
    }

    /** {@link Math#asin} to within 4×10⁻⁸ rad for |s| ≤ 1 (clamped outside). */
    static double asin(double s) {
        if (s >= 1) return Math.PI / 2;
        if (s <= -1) return -Math.PI / 2;
        return atan2(s, Math.sqrt(1 - s * s));
    }

    // ------------------------------------------------------------------ textures

    /**
     * An equirectangular map (longitude wraps, latitude clamps) with its mip pyramid: level 0
     * is the map, each further level halves both sides with a 2×2 box filter in linear light
     * (texels are sRGB codes: averaging the codes would darken fine bright detail, such as city
     * lights or a white crater, as it shrinks — and differ from the GPU's mips). Drawing picks the
     * level whose texels are about one screen pixel across, so a small disc samples a
     * pre-filtered map instead of skipping over texels (which shimmers as a planet spins).
     */
    static final class Tex {
        final int[][] lv;
        final int[] w, h;

        Tex(int[] px, int w0, int h0) {
            int n = 1;
            for (int ww = w0, hh = h0; ww > 8 && hh > 4; ww = (ww + 1) / 2, hh = (hh + 1) / 2) n++;
            lv = new int[n][]; w = new int[n]; h = new int[n];
            lv[0] = px; w[0] = w0; h[0] = h0;
            for (int k = 1; k < n; k++) {
                int pw = w[k - 1], ph = h[k - 1], nw = (pw + 1) / 2, nh = (ph + 1) / 2;
                int[] src = lv[k - 1], dst = new int[nw * nh];
                for (int y = 0; y < nh; y++) {
                    int y0 = 2 * y, y1 = Math.min(ph - 1, y0 + 1);
                    for (int x = 0; x < nw; x++) {
                        int x0 = 2 * x, x1 = (x0 + 1) % pw;
                        int a = src[y0 * pw + x0], b = src[y0 * pw + x1], c = src[y1 * pw + x0], d = src[y1 * pw + x1];
                        if (a == b && a == c && a == d) { dst[y * nw + x] = a | 0xFF000000; continue; }
                        float[] L = LinearLight.DECODE;
                        int r = LinearLight.toCode(0.25 * (L[(a >> 16) & 0xFF] + L[(b >> 16) & 0xFF] + L[(c >> 16) & 0xFF] + L[(d >> 16) & 0xFF]));
                        int g = LinearLight.toCode(0.25 * (L[(a >> 8) & 0xFF] + L[(b >> 8) & 0xFF] + L[(c >> 8) & 0xFF] + L[(d >> 8) & 0xFF]));
                        int bl = LinearLight.toCode(0.25 * (L[a & 0xFF] + L[b & 0xFF] + L[c & 0xFF] + L[d & 0xFF]));
                        dst[y * nw + x] = 0xFF000000 | (r << 16) | (g << 8) | bl;
                    }
                }
                lv[k] = dst; w[k] = nw; h[k] = nh;
            }
        }

        /**
         * The level for a disc of {@code radiusPx} device pixels: the coarsest one that still
         * has at least one texel per pixel at the disc centre (where longitude spans
         * w / 2π texels per radian and the surface 1 / radius radians per pixel).
         */
        int levelFor(double radiusPx) {
            double texelsPerPx = w[0] / (2 * Math.PI * Math.max(1e-9, radiusPx));
            int k = 0;
            while (k + 1 < lv.length && texelsPerPx >= 2.0) { texelsPerPx *= 0.5; k++; }
            return k;
        }

        /** True when even level 0 has fewer texels than pixels at the disc centre (it is magnified). */
        boolean magnified(double radiusPx) { return w[0] / (2 * Math.PI * Math.max(1e-9, radiusPx)) < 1.0; }
    }

    /**
     * Bilinear sample of an equirectangular level at (u, v), u ∈ [0, 1) wrapping (longitude),
     * v clamped (latitude). Returns packed RGB. Weights are 8-bit fixed point; red and blue are
     * blended together in one int (each in its own 16-bit lane: 255 × 256 &lt; 2¹⁶, so no carries).
     */
    static int bilinear(int[] t, int tw, int th, double u, double v) {
        double fx = u * tw - 0.5, fy = v * th - 0.5;
        // fx ≥ −0.5 and fy ≥ −0.5 − ε here, so truncating fx + 1 floors it without Math.floor.
        int x0 = (int) (fx + 1.0) - 1, y0 = (int) (fy + 1.0) - 1;
        int wx = (int) ((fx - x0) * 256), wy = (int) ((fy - y0) * 256);
        if (x0 < 0) x0 += tw;
        int x1 = x0 + 1; if (x1 >= tw) x1 -= tw;
        if (x0 >= tw) x0 -= tw;
        int y1 = y0 + 1;
        if (y0 < 0) y0 = 0; else if (y0 >= th) y0 = th - 1;
        if (y1 >= th) y1 = th - 1; else if (y1 < 0) y1 = 0;
        int r0 = y0 * tw, r1 = y1 * tw;
        int a = t[r0 + x0], b = t[r0 + x1], c = t[r1 + x0], d = t[r1 + x1];
        int ix = 256 - wx, iy = 256 - wy;
        int top = lerpRB(a, b, ix, wx), bot = lerpRB(c, d, ix, wx);
        int topG = lerpG(a, b, ix, wx), botG = lerpG(c, d, ix, wx);
        int rb = (((top * iy + bot * wy) >>> 8) & 0x00FF00FF);
        int g = (((topG * iy + botG * wy) >>> 8) & 0x0000FF00);
        return rb | g;
    }

    /**
     * {@link #bilinear}, blended in linear light: writes the linear red, green and blue at (u, v)
     * into {@code out}. For maps of sparse bright points (city lights), where blending the codes
     * would lose most of a point's light between texels.
     */
    static void bilinearLinear(int[] t, int tw, int th, double u, double v, double[] out) {
        double fx = u * tw - 0.5, fy = v * th - 0.5;
        int x0 = (int) (fx + 1.0) - 1, y0 = (int) (fy + 1.0) - 1;
        double wx = fx - x0, wy = fy - y0;
        if (x0 < 0) x0 += tw;
        int x1 = x0 + 1; if (x1 >= tw) x1 -= tw;
        if (x0 >= tw) x0 -= tw;
        int y1 = y0 + 1;
        if (y0 < 0) y0 = 0; else if (y0 >= th) y0 = th - 1;
        if (y1 >= th) y1 = th - 1; else if (y1 < 0) y1 = 0;
        int a = t[y0 * tw + x0], b = t[y0 * tw + x1], c = t[y1 * tw + x0], d = t[y1 * tw + x1];
        double wa = (1 - wx) * (1 - wy), wb = wx * (1 - wy), wc = (1 - wx) * wy, wd = wx * wy;
        float[] L = LinearLight.DECODE;
        out[0] = wa * L[(a >> 16) & 0xFF] + wb * L[(b >> 16) & 0xFF] + wc * L[(c >> 16) & 0xFF] + wd * L[(d >> 16) & 0xFF];
        out[1] = wa * L[(a >> 8) & 0xFF] + wb * L[(b >> 8) & 0xFF] + wc * L[(c >> 8) & 0xFF] + wd * L[(d >> 8) & 0xFF];
        out[2] = wa * L[a & 0xFF] + wb * L[b & 0xFF] + wc * L[c & 0xFF] + wd * L[d & 0xFF];
    }

    /** Red and blue of {@code a·ia + b·wb} (weights summing to 256), back in 8-bit lanes. */
    private static int lerpRB(int a, int b, int ia, int wb) {
        return (((a & 0x00FF00FF) * ia + (b & 0x00FF00FF) * wb) >>> 8) & 0x00FF00FF;
    }

    /** Green of {@code a·ia + b·wb}, in its 8-bit lane. */
    private static int lerpG(int a, int b, int ia, int wb) {
        return (((a & 0x0000FF00) * ia + (b & 0x0000FF00) * wb) >>> 8) & 0x0000FF00;
    }

    // ------------------------------------------------------------------ screen window

    /**
     * The device-pixel rectangle a body is shaded into, and how its centre and radius map onto
     * device pixels. Device pixels are the screen's own (user space × the graphics transform's
     * scale), so a HiDPI display gets its full resolution; under a rotating or shearing
     * transform (never used by the app) user space is used instead.
     */
    static final class Window {
        int x0, y0, w, h;            // device pixels
        double cx, cy;               // body centre, device pixels
        double sx = 1, sy = 1;       // device pixels per user pixel
        boolean device;              // true: blit with the identity transform
        /** Raster size and device pixels per raster pixel (1 unless the window is over the pixel budget). */
        int rw, rh; double step = 1;

        /** Device x of the centre of raster column {@code ix}. */
        double px(int ix) { return x0 + (ix + 0.5) * step; }
        /** Device y of the centre of raster row {@code iy}. */
        double py(int iy) { return y0 + (iy + 0.5) * step; }
    }

    /**
     * Most raster pixels shaded for one body in one frame: about 350 000 per core (so a planet
     * filling a 1080p screen is shaded at full resolution even on four cores), never below
     * 1.2 M. A bigger window (a 4K screen filled by a planet) is shaded on a slightly coarser grid
     * and smoothed up, which keeps the frame rate without dropping below the detail of a 1080p view.
     */
    static final long PIXEL_BUDGET = Math.max(1_200_000L, 350_000L * Runtime.getRuntime().availableProcessors());

    /**
     * The window of the box (cx ± halfX, cy ± halfY) (user pixels) that is on screen, or null if none is.
     * {@code viewW × viewH} is the component's size; the graphics clip narrows it further.
     */
    static Window window(Graphics2D g2, double cx, double cy, double halfX, double halfY, int viewW, int viewH) {
        return window(g2, cx, cy, cx - halfX, cy - halfY, cx + halfX, cy + halfY, viewW, viewH);
    }

    /**
     * The window of the box [ux0, ux1] × [uy0, uy1] (user pixels) that is on screen, for a body
     * centred at (cx, cy) (which need not be in the box), or null if none of it is.
     */
    static Window window(Graphics2D g2, double cx, double cy, double ux0, double uy0, double ux1, double uy1,
                         int viewW, int viewH) {
        Window win = new Window();
        AffineTransform at = g2.getTransform();
        double tx = 0, ty = 0;
        if (at.getShearX() == 0 && at.getShearY() == 0 && at.getScaleX() > 0 && at.getScaleY() > 0) {
            win.sx = at.getScaleX(); win.sy = at.getScaleY();
            tx = at.getTranslateX(); ty = at.getTranslateY();
            win.device = true;
        }
        win.cx = cx * win.sx + tx; win.cy = cy * win.sy + ty;
        double bx0 = tx, by0 = ty, bx1 = tx + viewW * win.sx, by1 = ty + viewH * win.sy;
        Rectangle clip = g2.getClipBounds();          // user space
        if (clip != null) {
            bx0 = Math.max(bx0, clip.x * win.sx + tx); by0 = Math.max(by0, clip.y * win.sy + ty);
            bx1 = Math.min(bx1, (clip.x + clip.width) * win.sx + tx); by1 = Math.min(by1, (clip.y + clip.height) * win.sy + ty);
        }
        int x0 = (int) Math.floor(Math.max(bx0, ux0 * win.sx + tx - 1));
        int y0 = (int) Math.floor(Math.max(by0, uy0 * win.sy + ty - 1));
        int x1 = (int) Math.ceil(Math.min(bx1, ux1 * win.sx + tx + 1));
        int y1 = (int) Math.ceil(Math.min(by1, uy1 * win.sy + ty + 1));
        if (x1 <= x0 || y1 <= y0) return null;
        win.x0 = x0; win.y0 = y0; win.w = x1 - x0; win.h = y1 - y0;
        long px = (long) win.w * win.h;
        if (px > PIXEL_BUDGET) win.step = Math.sqrt((double) px / PIXEL_BUDGET);
        win.rw = Math.max(1, (int) Math.ceil(win.w / win.step));
        win.rh = Math.max(1, (int) Math.ceil(win.h / win.step));
        return win;
    }

    // ------------------------------------------------------------------ output raster

    private static BufferedImage buf;

    /** A shared ARGB raster at least {@code w × h} (rows {@link #stride()} apart). Only the EDT draws, one body at a time. */
    static int[] raster(int w, int h) {
        if (buf == null || buf.getWidth() < w || buf.getHeight() < h) {
            int bw = Math.max(w, buf == null ? 0 : buf.getWidth()), bh = Math.max(h, buf == null ? 0 : buf.getHeight());
            buf = new BufferedImage(bw, bh, BufferedImage.TYPE_INT_ARGB);
        }
        return ((DataBufferInt) buf.getRaster().getDataBuffer()).getData();
    }

    static int stride() { return buf.getWidth(); }

    /**
     * Blit the window's raster from the shared buffer onto its device pixels: unscaled when it
     * was shaded one-to-one, otherwise smoothed up over the window.
     */
    static void blit(Graphics2D g2, Window win) {
        AffineTransform at = win.device ? g2.getTransform() : null;
        if (at != null) g2.setTransform(new AffineTransform());
        Object interp = null;
        int dw = win.w, dh = win.h;
        if (win.step != 1) {
            interp = g2.getRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION);
            g2.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            dw = (int) Math.round(win.rw * win.step); dh = (int) Math.round(win.rh * win.step);
        }
        g2.drawImage(buf, win.x0, win.y0, win.x0 + dw, win.y0 + dh, 0, 0, win.rw, win.rh, null);
        if (win.step != 1 && interp != null) g2.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, interp);
        if (at != null) g2.setTransform(at);
    }
}
