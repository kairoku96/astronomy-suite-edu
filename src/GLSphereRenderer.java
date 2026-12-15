import com.jogamp.common.nio.Buffers;
import com.jogamp.opengl.GL;
import com.jogamp.opengl.GL2;
import com.jogamp.opengl.GLAutoDrawable;
import com.jogamp.opengl.GLCapabilities;
import com.jogamp.opengl.GLDrawableFactory;
import com.jogamp.opengl.GLEventListener;
import com.jogamp.opengl.GLOffscreenAutoDrawable;
import com.jogamp.opengl.GLProfile;

import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * GPU renderer for the bodies of the 3-D solar-system view.
 *
 * <p>A frame is recorded, then drawn in one GPU pass. While the view paints, every body is
 * queued here in paint order instead of being drawn: a lit, textured sphere (a screen-space
 * quad whose fragment shader ray-casts the unit sphere, derives the surface normal and
 * latitude/longitude, samples the equirectangular maps and applies the lighting, Earth's
 * cloud/night/ocean-glint layers, true 3-D eclipse shadows and, for a planet with air, its
 * atmosphere). {@link #end} then draws them all,
 * in order, into a floating-point (high-range) framebuffer, maps that to display values in one
 * pass, and reads back only the rectangles the bodies cover. The caller lays that under the
 * rest of the frame; see {@code SolarSystemSimulation.beginGpuFrame}.</p>
 *
 * <p>Lighting is done in linear light (see {@link LinearLight}, which the CPU path shares):
 * the maps are sRGB textures, so texels decode to reflectance before filtering, each surface
 * has its own photometric function (lunar-Lambert for regolith, Lambert otherwise), a moon's
 * night side is lit by its planet, and Earth's oceans mirror the Sun with Cox–Munk sunglint.
 * Values above white are kept in the high-range buffer, and the display pass rolls them off
 * with a highlight shoulder and encodes sRGB.</p>
 *
 * <p>A planet's atmosphere is a table from {@link Atmosphere} (single Rayleigh and aerosol
 * scattering, computed for this frame's lighting): the shader looks up the sky's light along
 * each pixel's view ray, the dimming of the surface seen through it, and the sunlight and
 * skylight reaching the ground, so the disc gets its haze, the terminator its reddening and the
 * limb its glow from one consistent model.</p>
 *
 * <p>Maps are mipmapped and, where the driver has {@code GL_ARB_shader_texture_lod}, sampled with
 * their true per-pixel footprint (the longitude seam's jump taken out of the derivatives) and
 * anisotropic filtering, so the surface stays sharp and unaliased where it is seen at a grazing
 * angle near the limb. Otherwise each map is sampled at one level of detail per body, chosen
 * from the disc's size. If {@code assets/textures/<key>_normal.jpg} / {@code _specular.jpg}
 * exist they are used for surface relief and specular highlights.</p>
 *
 * <p>All GL work happens inside {@link #display}, on the thread that calls {@link #end} (the
 * Swing EDT). If an off-screen GL context cannot be created (no driver, headless without GL,
 * etc.) {@link #isAvailable()} stays false and the caller keeps the CPU path.</p>
 */
final class GLSphereRenderer implements GLEventListener {

    private GLOffscreenAutoDrawable drawable;
    private boolean available = false;
    private boolean initFailed = false;
    private String lastError = null;

    private Prog sphereProg, displayProg;
    /** True when the sphere shader samples maps with explicit gradients (no fixed level of detail). */
    private boolean gradSampling;
    /** Anisotropic filtering level for the maps (1 = off). */
    private float anisotropy = 1;
    /** GL texture and the table last uploaded to it, per atmosphere. */
    private final Map<String, Integer> atmoIds = new HashMap<>();
    private final Map<String, Atmosphere.Slice> atmoUploaded = new HashMap<>();

    /** GL texture handles by cache key (diffuse keyed by body name; layers by their own key). */
    private final Map<String, Integer> texIds = new HashMap<>();
    /** GL ids and widths of the optional (_normal/_specular) maps that loaded. */
    private final Map<String, Integer> optionalIds = new HashMap<>();
    private final Map<String, Integer> optionalW = new HashMap<>(), optionalH = new HashMap<>();
    /** Keys we tried to load an optional (_normal/_specular) map for and failed — don't retry. */
    private final Map<String, Boolean> optionalTried = new HashMap<>();
    /** Optional maps decoded off the GL thread, waiting to be uploaded on the next frame. */
    private final Map<String, Decoded> optionalDecoded = new java.util.concurrent.ConcurrentHashMap<>();
    private record Decoded(int[] argb, int w, int h) { }
    /** Decode optional maps on the GL thread when they are first needed (see {@link #setMapLoading}). */
    private boolean syncMapLoads = true;
    private volatile Runnable onMapLoaded;
    private static final java.util.concurrent.ExecutorService MAP_LOADER =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "gl-map-loader");
                t.setDaemon(true);
                t.setPriority(Thread.NORM_PRIORITY - 1);
                return t;
            });

    // --- render targets: the high-range scene and its display-mapped copy (read back) -------
    private int hdrFbo, hdrTex, ldrFbo, ldrTex, targetW, targetH;
    private boolean hdrFloat;        // false if the driver refused a float colour buffer (then 8-bit)

    // --- the frame being recorded -----------------------------------------------------------
    private int frameW, frameH;
    private final List<Object> items = new ArrayList<>();
    private final List<Rectangle> readRects = new ArrayList<>();
    private int[] outPx;             // the background the frame is laid over (see end), while drawing
    private int outStride;
    private boolean frameOk;
    private int pbo;                 // pixel-pack buffer the frame is read back through

    // Exposure and metering (see setExposure, setMetering).
    private float exposure = 1f;
    private boolean metering;
    private Prog meterProg;
    private int meterFbo, meterTex;
    private final double[] meterSums = new double[3];
    private static final int METER_W = 128, METER_H = 64;
    private long pboSize;

    /** One lit, textured sphere (see {@link #sphere}). Frame coordinates are device pixels, y down. */
    static final class Sphere {
        int x0, y0, w, h;                    // the rectangle to shade
        double cx, cy, radX, radY;           // disc centre and radii
        // Perspective (SolarSystemSimulation.Lens): tan of the outline's angular radius (0 for an
        // orthographic globe) and the eye's distance in body radii.
        double tanA, k;
        // A body off the view axis is drawn along each pixel's own ray (Lens.local), or lens null.
        SolarSystemSimulation.Lens lens;
        String key; int[] rgb; int texW, texH; float lod;
        double[] pole, a, b, light;          // view-space body frame and unit Sun direction
        double spin, cloudSpin;
        double lunarL;                       // lunar-Lambert weight at this phase (0 = Lambert)
        double phaseA = 1, shineA = 1;       // regolith's fall with phase, sunlight and planetshine (LinearLight.regolithPhase)
        boolean emissive, earth, oceanGlint, sunLimb;
        // Planetshine: light from the parent planet (unit view-space direction, linear
        // irradiance per channel relative to the Sun's) and its lunar-Lambert weight; or null.
        double[] shineDir, shineRGB; double shineL;
        int[] nightRGB; int nightW, nightH; float nightLod;
        int[] cloudRGB; int cloudW, cloudH; float cloudLod;
        double[] occ; int occN; double sunAlpha;
        // The atmosphere's table for this frame (or null), and the Sun's direction on screen
        // (unit, x right and y up, the disc's own axes).
        Atmosphere.Slice atmo; String atmoKey; double lsx, lsy;
        // Per-ray tables for an eye near the planet (atmo is then its first), or null.
        Atmosphere.Fan fan;
        // Sunlight here relative to 1 AU (SolarSystemSimulation.nextIrr) times the map's
        // calibration (nextGain): scales all of the body's light but its city lights.
        double irr = 1;
        // Light refracted into the shadow of occluder 0 (Earth's air; see UmbraLight), or null,
        // and this body's radius in that occluder's radii.
        UmbraLight.Table umbra; double umbraScale;
        // The Sun's disc behind the air (SolarSystemSimulation.SunBehind), or null.
        SolarSystemSimulation.SunBehind sun;
        // Saturn's rings (see SolarSystemSimulation.drawSaturn), or ringLut null: the radial profile
        // (ARGB, inner to outer edge, alpha the face-on opacity), the edges in body radii, μ0 and
        // the orthographic view's μ, which face the Sun lights, pole·L, the photometry's
        // normalisation and the fill inside the planet's shadow. ringPlane is false when the
        // rings are exactly edge-on (orthographic), ringShadow when the Sun is in their plane.
        int[] ringLut; double ringIn, ringOut, ringMu0, ringMu, ringLDotPole, ringRefShade, ringFill;
        boolean ringLit, ringPlane, ringShadow;
    }

    GLSphereRenderer() {
        try {
            GLProfile glp = GLProfile.get(GLProfile.GL2);
            GLCapabilities caps = new GLCapabilities(glp);
            caps.setOnscreen(false);
            caps.setFBO(true);
            caps.setDoubleBuffered(false);
            caps.setDepthBits(0);
            GLDrawableFactory factory = GLDrawableFactory.getFactory(glp);
            // All drawing goes to our own framebuffers, so the drawable's own surface stays tiny.
            drawable = factory.createOffscreenAutoDrawable(null, caps, null, 16, 16);
            drawable.addGLEventListener(this);
            drawable.display();            // realizes the context + runs init()
        } catch (Throwable t) {
            initFailed = true;
            lastError = t.toString();
            available = false;
        }
    }

    boolean isAvailable() { return available && !initFailed; }
    String lastError() { return lastError; }

    /** Release the GL context and all cached textures. */
    void dispose() {
        if (drawable != null) {
            try { drawable.destroy(); } catch (Throwable ignored) { }
            drawable = null;
        }
        available = false;
    }

    // --- recording a frame ------------------------------------------------------------------

    /**
     * Scale the scene's linear light by {@code k} before the display curve: the exposure of a
     * camera, 1 by default. Applies from the next frame.
     */
    void setExposure(double k) { exposure = (float) k; }

    /**
     * The share of the exposure the bodies are drawn with into the high-range buffer: all of it
     * when it is below 1, none above. The buffer holds half floats (largest 65 504), and the
     * Sun's disc is some 46 000 times a sunlit white surface; an exposure low enough to show its
     * surface brings it into range, and what the buffer holds is then what is displayed, so it
     * keeps half floats' precision. Above 1 (faint scenes) the buffer holds the light itself.
     */
    private float pre() { return Math.min(1f, exposure); }

    /**
     * While on, each frame also measures its bodies' light before exposure (see {@link #meter}).
     * Off by default: it costs one pass over the frame.
     */
    void setMetering(boolean on) { metering = on; }

    /**
     * The last frame's Σ L, Σ L² and Σ L³ over its pixels, L the luminance of the premultiplied
     * linear light before exposure; zeros when metering is off or the frame had no bodies.
     */
    double[] meter() { return meterSums.clone(); }

    /** Start recording a frame of {@code w × h} device pixels. */
    void begin(int w, int h) {
        frameW = w; frameH = h;
        items.clear();
    }

    /** Queue a lit, textured sphere. The caller must not change {@code s} afterwards. */
    void sphere(Sphere s) {
        if (s.w > 0 && s.h > 0 && s.rgb != null) items.add(s);
    }

    /**
     * Draw the recorded frame and lay it (premultiplied "over") onto {@code dst}, the opaque
     * frame-sized background ({@code dstStride} ints a row), with {@code rects} set to the
     * disjoint rectangles the bodies cover — only those pixels of {@code dst} change. Returns
     * false, leaving {@code dst} untouched, if the GPU failed (the caller then draws with the CPU).
     */
    boolean end(List<Rectangle> rects, int[] dst, int dstStride) {
        rects.clear();
        meterSums[0] = meterSums[1] = meterSums[2] = 0;
        if (!isAvailable()) { items.clear(); return false; }
        if (items.isEmpty()) return true;
        // The rectangles to read back: the union of what each item covers, merged until disjoint
        // (an overlap read twice would be laid over the background twice).
        List<Rectangle> rs = new ArrayList<>();
        Rectangle bounds = new Rectangle(0, 0, frameW, frameH);
        for (Object it : items) {
            Rectangle r = it instanceof Sphere s ? new Rectangle(s.x0, s.y0, s.w, s.h) : null;
            if (r != null) { r = r.intersection(bounds); if (!r.isEmpty()) rs.add(r); }
        }
        for (boolean merged = true; merged; ) {
            merged = false;
            outer:
            for (int i = 0; i < rs.size(); i++) {
                for (int j = i + 1; j < rs.size(); j++) {
                    if (rs.get(i).intersects(rs.get(j))) {
                        rs.set(i, rs.get(i).union(rs.get(j)));
                        rs.remove(j);
                        merged = true;
                        break outer;
                    }
                }
            }
        }
        outPx = dst;
        outStride = dstStride;
        readRects.clear();
        readRects.addAll(rs);
        frameOk = false;
        try {
            drawable.display();
        } catch (Throwable t) {
            lastError = t.toString();
            available = false;
        }
        items.clear();
        outPx = null;
        if (!frameOk) return false;
        rects.addAll(rs);
        return true;
    }

    // --- GLEventListener --------------------------------------------------------------------

    @Override public void init(GLAutoDrawable d) {
        GL2 gl = d.getGL().getGL2();
        try {
            // Gradient sampling needs GL_ARB_shader_texture_lod; without it, the fixed-level shader.
            if (gl.isExtensionAvailable("GL_ARB_shader_texture_lod")) {
                try { sphereProg = new Prog(gl, VERT_SRC, sphereFrag(true)); gradSampling = true; }
                catch (RuntimeException e) { sphereProg = null; }
            }
            if (sphereProg == null) sphereProg = new Prog(gl, VERT_SRC, sphereFrag(false));
            if (gradSampling && gl.isExtensionAvailable("GL_EXT_texture_filter_anisotropic")) {
                float[] mx = new float[1];
                gl.glGetFloatv(GL_MAX_TEXTURE_MAX_ANISOTROPY, mx, 0);
                anisotropy = Math.max(1, Math.min(16, mx[0]));
            }
            displayProg = new Prog(gl, VERT_SRC, DISPLAY_FRAG);
            try { meterProg = new Prog(gl, VERT_SRC, METER_FRAG); }
            catch (RuntimeException e) { meterProg = null; }   // metering is optional
            gl.glUseProgram(sphereProg.id);
            gl.glUniform1i(sphereProg.u("uDiffuse"), 0);
            gl.glUniform1i(sphereProg.u("uNight"), 1);
            gl.glUniform1i(sphereProg.u("uClouds"), 2);
            gl.glUniform1i(sphereProg.u("uNormal"), 3);
            gl.glUniform1i(sphereProg.u("uSpec"), 4);
            gl.glUniform1i(sphereProg.u("uAtmo"), 5);
            gl.glUniform1i(sphereProg.u("uUmbra"), 6);
            gl.glUniform1i(sphereProg.u("uWater"), 7);
            gl.glUniform1i(sphereProg.u("uRingTex"), 8);
            gl.glUniform1i(sphereProg.u("uPatchN"), 9);
            gl.glUniform1i(sphereProg.u("uPatchD"), 10);
            gl.glUseProgram(displayProg.id);
            gl.glUniform1i(displayProg.u("uHdr"), 0);
            if (meterProg != null) { gl.glUseProgram(meterProg.id); gl.glUniform1i(meterProg.u("uHdr"), 0); }
            gl.glUseProgram(0);
            gl.glDisable(GL.GL_DEPTH_TEST);
            gl.glDisable(GL.GL_CULL_FACE);
            available = true;
        } catch (Throwable t) {
            initFailed = true;
            lastError = t.toString();
            available = false;
        }
    }

    @Override public void dispose(GLAutoDrawable d) {
        GL2 gl = d.getGL().getGL2();
        for (Prog p : new Prog[]{sphereProg, displayProg, meterProg})
            if (p != null) try { gl.glDeleteProgram(p.id); } catch (Throwable ignored) { }
        for (int id : texIds.values()) {
            try { gl.glDeleteTextures(1, new int[]{id}, 0); } catch (Throwable ignored) { }
        }
        texIds.clear();
        for (int id : atmoIds.values()) {
            try { gl.glDeleteTextures(1, new int[]{id}, 0); } catch (Throwable ignored) { }
        }
        atmoIds.clear();
        atmoUploaded.clear();
        fanUploaded.clear();
        if (ringTex != 0) try { gl.glDeleteTextures(1, new int[]{ringTex}, 0); } catch (Throwable ignored) { }
        ringTex = 0; ringUploaded = null;
    }

    @Override public void reshape(GLAutoDrawable d, int x, int y, int w, int h) { }

    /** Draw the recorded frame (see {@link #end}). */
    @Override public void display(GLAutoDrawable d) {
        if (readRects.isEmpty() || sphereProg == null) return;   // realization pass, no frame recorded
        GL2 gl = d.getGL().getGL2();
        int W = frameW, H = frameH;
        ensureTargets(gl, W, H);

        // 1. Every body, in paint order, composited (premultiplied "over") into the high-range buffer.
        gl.glBindFramebuffer(GL.GL_FRAMEBUFFER, hdrFbo);
        gl.glViewport(0, 0, W, H);
        gl.glDisable(GL.GL_SCISSOR_TEST);
        gl.glClearColor(0f, 0f, 0f, 0f);
        gl.glClear(GL.GL_COLOR_BUFFER_BIT);
        gl.glEnable(GL.GL_BLEND);
        gl.glBlendFunc(GL.GL_ONE, GL.GL_ONE_MINUS_SRC_ALPHA);
        for (Object it : items) if (it instanceof Sphere s) drawSphere(gl, s, H);
        gl.glDisable(GL.GL_BLEND);
        if (metering && meterProg != null) meterFrame(gl, W, H);

        // 2. Display transform into the 8-bit target, over just the rectangles to read back.
        gl.glBindFramebuffer(GL.GL_FRAMEBUFFER, ldrFbo);
        gl.glViewport(0, 0, W, H);
        gl.glUseProgram(displayProg.id);
        gl.glActiveTexture(GL.GL_TEXTURE0);
        gl.glBindTexture(GL.GL_TEXTURE_2D, hdrTex);
        gl.glUniform2f(displayProg.u("uInvSize"), 1f / targetW, 1f / targetH);
        gl.glUniform1f(displayProg.u("uExposure"), exposure / pre());
        for (Rectangle r : readRects) quad(gl, r.x, r.y, r.x + r.width, r.y + r.height, W, H);

        // 3. Read the rectangles back as packed ARGB: BGRA + UNSIGNED_INT_8_8_8_8_REV is
        // 0xAARRGGBB on little-endian, Java's int layout. GL rows count up, so flip them.
        // All the rectangles go into one pixel-pack buffer, which the driver fills by DMA, and
        // are then laid over the background straight out of the mapped buffer, a row at a time in
        // parallel — much faster than glReadPixels into client memory (on an integrated GPU,
        // about 3× for a full frame), and with no frame-sized copy in between.
        int[] out = outPx;
        int stride = outStride;
        long total = 0;
        for (Rectangle r : readRects) total += (long) r.width * r.height * 4;
        gl.glPixelStorei(GL.GL_PACK_ALIGNMENT, 4);
        if (pbo == 0) { int[] b = new int[1]; gl.glGenBuffers(1, b, 0); pbo = b[0]; }
        gl.glBindBuffer(GL2.GL_PIXEL_PACK_BUFFER, pbo);
        if (total > pboSize) {
            pboSize = Math.max(total, pboSize * 3 / 2);
            gl.glBufferData(GL2.GL_PIXEL_PACK_BUFFER, pboSize, null, GL2.GL_STREAM_READ);
        }
        long off = 0;
        for (Rectangle r : readRects) {
            gl.glReadPixels(r.x, H - r.y - r.height, r.width, r.height, GL2.GL_BGRA, GL2.GL_UNSIGNED_INT_8_8_8_8_REV, off);
            off += (long) r.width * r.height * 4;
        }
        ByteBuffer mapped = gl.glMapBuffer(GL2.GL_PIXEL_PACK_BUFFER, GL2.GL_READ_ONLY);
        if (mapped != null) {
            IntBuffer px = mapped.order(java.nio.ByteOrder.nativeOrder()).asIntBuffer();
            int base = 0;
            for (Rectangle r : readRects) {
                int b0 = base;
                SolarSystemSimulation.parallelRows(0, r.height, r.width, (y0, y1) -> {
                    int[] row = new int[r.width];
                    for (int iy = y0; iy < y1; iy++) {       // GL rows count up: flip
                        px.get(b0 + (r.height - 1 - iy) * r.width, row, 0, r.width);
                        SolarSystemSimulation.blendRowOver(row, 0, out, (r.y + iy) * stride + r.x, r.width, false);
                    }
                });
                base += r.width * r.height;
            }
            gl.glUnmapBuffer(GL2.GL_PIXEL_PACK_BUFFER);
        }
        gl.glBindBuffer(GL2.GL_PIXEL_PACK_BUFFER, 0);
        gl.glUseProgram(0);
        gl.glBindFramebuffer(GL.GL_FRAMEBUFFER, gl.getDefaultDrawFramebuffer());
        if (mapped == null) { lastError = "could not map the read-back buffer"; return; }
        frameOk = true;
    }

    /** A quad over frame pixels [x0, x1) × [y0, y1) (y down), with texture coords 0..1 from its top-left. */
    /**
     * Sum L, L² and L³ over the frame's W × H pixels of the high-range buffer: each pixel of a small
     * float target adds up one block of the frame, and the blocks are summed here.
     */
    private void meterFrame(GL2 gl, int W, int H) {
        if (meterFbo == 0) {
            int[] f = new int[1], t = new int[1];
            gl.glGenFramebuffers(1, f, 0);
            gl.glGenTextures(1, t, 0);
            meterFbo = f[0]; meterTex = t[0];
            if (!attach(gl, meterFbo, meterTex, GL_RGBA32F, GL.GL_FLOAT, METER_W, METER_H)) {
                meterProg = null;                       // no float target: metering unavailable
                return;
            }
        }
        int bw = (W + METER_W - 1) / METER_W, bh = (H + METER_H - 1) / METER_H;
        if (bw > 64 || bh > 64) return;                 // beyond 8192 × 4096: not metered
        gl.glBindFramebuffer(GL.GL_FRAMEBUFFER, meterFbo);
        gl.glViewport(0, 0, METER_W, METER_H);
        gl.glUseProgram(meterProg.id);
        gl.glActiveTexture(GL.GL_TEXTURE0);
        gl.glBindTexture(GL.GL_TEXTURE_2D, hdrTex);
        gl.glUniform2f(meterProg.u("uInvSize"), 1f / targetW, 1f / targetH);
        gl.glUniform2f(meterProg.u("uBlock"), bw, bh);
        gl.glUniform2f(meterProg.u("uFrame"), W, H);
        quad(gl, 0, 0, METER_W, METER_H, METER_W, METER_H);
        java.nio.FloatBuffer px = java.nio.FloatBuffer.allocate(METER_W * METER_H * 4);
        gl.glPixelStorei(GL.GL_PACK_ALIGNMENT, 4);
        gl.glReadPixels(0, 0, METER_W, METER_H, GL.GL_RGBA, GL.GL_FLOAT, px);
        double sl = 0, sl2 = 0, sl3 = 0;
        for (int i = 0; i < METER_W * METER_H; i++) { sl += px.get(4 * i); sl2 += px.get(4 * i + 1); sl3 += px.get(4 * i + 2); }
        double pr = pre();                               // back to the light before exposure
        meterSums[0] = sl / pr; meterSums[1] = sl2 / (pr * pr); meterSums[2] = sl3 / (pr * pr * pr);
    }

    private static void quad(GL2 gl, double x0, double y0, double x1, double y1, int W, int H) {
        float l = (float) (x0 / W * 2 - 1), r = (float) (x1 / W * 2 - 1);
        float t = (float) (1 - y0 / H * 2), b = (float) (1 - y1 / H * 2);
        gl.glBegin(GL2.GL_QUADS);
        gl.glTexCoord2f(0f, 1f); gl.glVertex2f(l, b);
        gl.glTexCoord2f(1f, 1f); gl.glVertex2f(r, b);
        gl.glTexCoord2f(1f, 0f); gl.glVertex2f(r, t);
        gl.glTexCoord2f(0f, 0f); gl.glVertex2f(l, t);
        gl.glEnd();
    }

    private void drawSphere(GL2 gl, Sphere s, int H) {
        Prog p = sphereProg;
        gl.glUseProgram(p.id);
        bindTexture(gl, GL.GL_TEXTURE0, s.key, s.rgb, s.texW, s.texH, s.lod, true);
        int nrm = s.emissive ? 0 : optionalTexture(gl, GL.GL_TEXTURE3, s.key + "_normal", s.key + "_normal.jpg", s);
        int spc = s.emissive ? 0 : optionalTexture(gl, GL.GL_TEXTURE4, s.key + "_specular", s.key + "_specular.jpg", s);
        int hasNight = 0, hasClouds = 0;
        int water = s.oceanGlint ? optionalTexture(gl, GL.GL_TEXTURE7, "earth_water", "earth_water.png", s) : 0;
        if (s.earth && s.nightRGB != null) { bindTexture(gl, GL.GL_TEXTURE1, "earth_night", s.nightRGB, s.nightW, s.nightH, s.nightLod, true); hasNight = 1; }
        if (s.earth && s.cloudRGB != null) { bindTexture(gl, GL.GL_TEXTURE2, "earth_clouds", s.cloudRGB, s.cloudW, s.cloudH, s.cloudLod, true); hasClouds = 1; }
        // A detail patch, where a close-up would magnify the body's own maps.
        Patch patch = s.emissive ? null : choosePatch(s, H);
        int patchN = 0, patchD = 0;
        if (patch != null) {
            String pk = "patch:" + patch.name();
            patchN = optionalTexture(gl, GL_TEXTURE9, pk + ":normal", "patches/" + patch.normal(), s, false, false);
            if (patch.diffuse() != null)
                patchD = optionalTexture(gl, GL_TEXTURE10, pk + ":diffuse", "patches/" + patch.diffuse(), s, false, true);
            gl.glUniform4f(p.u("uPatchR"), (float) patch.u0(), (float) patch.v0(), (float) (1 / patch.du()), (float) (1 / patch.dv()));
            gl.glUniform1f(p.u("uPatchF"), (float) (1 / PATCH_FEATHER));
            if (patchD == 1) gl.glUniform2f(p.u("uPatchDSize"), optionalW.get(pk + ":diffuse"), optionalH.get(pk + ":diffuse"));
        }
        gl.glUniform1i(p.u("uPatchOn"), patchN | patchD);
        gl.glUniform1i(p.u("uPatchHasN"), patchN);
        gl.glUniform1i(p.u("uPatchHasD"), patchD);
        gl.glActiveTexture(GL.GL_TEXTURE0);

        gl.glUniform3f(p.u("uPole"), (float) s.pole[0], (float) s.pole[1], (float) s.pole[2]);
        gl.glUniform3f(p.u("uA"), (float) s.a[0], (float) s.a[1], (float) s.a[2]);
        gl.glUniform3f(p.u("uB"), (float) s.b[0], (float) s.b[1], (float) s.b[2]);
        gl.glUniform3f(p.u("uL"), (float) s.light[0], (float) s.light[1], (float) s.light[2]);
        // Spin angles grow without bound with the date; a float keeps them exact only near 0.
        gl.glUniform1f(p.u("uSpin"), (float) Math.IEEEremainder(s.spin, 2 * Math.PI));
        gl.glUniform1f(p.u("uCloudSpin"), (float) Math.IEEEremainder(s.cloudSpin, 2 * Math.PI));
        gl.glUniform1f(p.u("uLunarL"), (float) s.lunarL);
        gl.glUniform2f(p.u("uPhaseA"), (float) s.phaseA, (float) s.shineA);
        gl.glUniform1i(p.u("uEmissive"), s.emissive ? 1 : 0);
        gl.glUniform1i(p.u("uSunLimb"), s.sunLimb ? 1 : 0);
        boolean shine = s.shineDir != null && s.shineRGB != null;
        gl.glUniform1i(p.u("uHasShine"), shine ? 1 : 0);
        if (shine) {
            gl.glUniform3f(p.u("uShineDir"), (float) s.shineDir[0], (float) s.shineDir[1], (float) s.shineDir[2]);
            gl.glUniform3f(p.u("uShineRGB"), (float) s.shineRGB[0], (float) s.shineRGB[1], (float) s.shineRGB[2]);
            gl.glUniform1f(p.u("uShineL"), (float) s.shineL);
        }
        gl.glUniform1i(p.u("uEarth"), s.earth ? 1 : 0);
        gl.glUniform1i(p.u("uHasNight"), hasNight);
        gl.glUniform2f(p.u("uDiffSize"), s.texW, s.texH);
        if (hasNight == 1) gl.glUniform2f(p.u("uNightSize"), s.nightW, s.nightH);
        if (hasClouds == 1) gl.glUniform2f(p.u("uCloudSize"), s.cloudW, s.cloudH);
        gl.glUniform1i(p.u("uHasClouds"), hasClouds);
        gl.glUniform1i(p.u("uOceanGlint"), s.oceanGlint ? 1 : 0);
        gl.glUniform1i(p.u("uHasWater"), water);
        gl.glUniform1i(p.u("uHasNormal"), nrm);
        gl.glUniform1i(p.u("uHasSpec"), spc);
        int occN = s.occ == null ? 0 : Math.min(s.occN, 8);
        gl.glUniform1i(p.u("uOccN"), occN);
        gl.glUniform1f(p.u("uSunAlpha"), (float) s.sunAlpha);
        if (occN > 0) {
            float[] o = new float[occN * 4];
            for (int k = 0; k < o.length; k++) o[k] = (float) s.occ[k];
            gl.glUniform4fv(p.u("uOcc"), occN, o, 0);
        }
        boolean umbra = s.umbra != null && occN > 0 && !s.emissive;
        gl.glUniform1i(p.u("uUmbraOn"), umbra ? 1 : 0);
        if (umbra) {
            gl.glUniform1f(p.u("uUmbraScale"), (float) s.umbraScale);
            bindUmbra(gl, s.umbra);
        }
        boolean atmo = s.atmo != null && !s.emissive;
        gl.glUniform1i(p.u("uHasAtmo"), atmo ? 1 : 0);
        if (atmo) {
            Atmosphere.Slice a = s.atmo;
            int nFan = s.fan != null ? s.fan.s.length : 0;
            if (nFan > 0) bindAtmosphereFan(gl, s.atmoKey, s.fan);
            else bindAtmosphere(gl, s.atmoKey, s.atmo);
            gl.glUniform4f(p.u("uAtmoDim"), a.ng, a.ns, a.nphi, a.nb);
            gl.glUniform1f(p.u("uAtmoRows"), a.rows() * Math.max(1, nFan));
            gl.glUniform3f(p.u("uFan"), nFan, nFan > 0 ? s.fan.k0 : 0, nFan > 0 ? (float) s.fan.step : 1);
            gl.glUniform1f(p.u("uAtmoTop"), (float) a.topF);
            gl.glUniform2f(p.u("uLs"), (float) s.lsx, (float) s.lsy);
        }
        boolean ring = s.ringLut != null;
        gl.glUniform1i(p.u("uRing"), ring ? 1 : 0);
        if (ring) {
            bindRing(gl, s.ringLut);
            gl.glUniform1f(p.u("uRingN"), s.ringLut.length);
            gl.glUniform1f(p.u("uRingIn"), (float) s.ringIn);
            gl.glUniform1f(p.u("uRingOut"), (float) s.ringOut);
            gl.glUniform1f(p.u("uRingScale"), (float) ((s.ringLut.length - 1) / (s.ringOut - s.ringIn)));
            gl.glUniform1f(p.u("uMu0"), (float) s.ringMu0);
            gl.glUniform1f(p.u("uMuV"), (float) s.ringMu);
            gl.glUniform1f(p.u("uLDotPole"), (float) s.ringLDotPole);
            gl.glUniform1f(p.u("uRefShade"), (float) s.ringRefShade);
            gl.glUniform1f(p.u("uRingFill"), (float) s.ringFill);
            gl.glUniform1i(p.u("uRingLit"), s.ringLit ? 1 : 0);
            gl.glUniform1i(p.u("uRingPlane"), s.ringPlane ? 1 : 0);
            gl.glUniform1i(p.u("uRingShadow"), s.ringShadow ? 1 : 0);
        }
        gl.glActiveTexture(GL.GL_TEXTURE0);
        discMapping(gl, p, s.cx, s.cy, s.radX, s.radY, H);
        gl.glUniform1f(p.u("uRad"), (float) (0.5 * (s.radX + s.radY)));
        gl.glUniform1f(p.u("uTanA"), (float) s.tanA);
        gl.glUniform1f(p.u("uK"), (float) (s.tanA > 0 ? s.k : 0));
        SolarSystemSimulation.Lens L = s.tanA > 0 ? s.lens : null;
        gl.glUniform1f(p.u("uExact"), L != null ? 1f : 0f);
        if (L != null) {
            float[] cm = new float[9];                       // column-major
            for (int r = 0; r < 3; r++) for (int c = 0; c < 3; c++) cm[c * 3 + r] = (float) L.m[r * 3 + c];
            gl.glUniformMatrix3fv(p.u("uM"), 1, false, cm, 0);
            gl.glUniform3f(p.u("uO"), (float) L.ox, (float) L.oy, (float) L.pf);
        }
        gl.glUniform1f(p.u("uPre"), pre());
        gl.glUniform1f(p.u("uIrr"), (float) s.irr);
        SolarSystemSimulation.SunBehind sb = s.emissive || s.atmo == null ? null : s.sun;
        if (s.sunLimb || sb != null) {
            gl.glUniform1f(p.u("uSunL"), (float) SolarDisc.RADIANCE);
            gl.glUniform3fv(p.u("uLimb"), SolarDisc.N + 1, SolarDisc.LIMB, 0);
        }
        gl.glUniform1i(p.u("uSunOn"), sb != null ? 1 : 0);
        if (sb != null) {
            gl.glUniform3f(p.u("uSunDir"), (float) sb.dx, (float) sb.dy, (float) sb.dz);
            gl.glUniform4f(p.u("uSunC"), (float) sb.chordA2, (float) sb.sin2A, (float) sb.chordStraight2, (float) sb.chordZone2);
            gl.glUniform4f(p.u("uSunB"), (float) sb.limb.b0, (float) sb.limb.b1, (float) sb.cellB, (float) sb.tanA);
            gl.glUniform1f(p.u("uSunK"), (float) sb.k);
            gl.glUniform1f(p.u("uSunPix"), (float) (1 / (0.5 * (s.radX + s.radY))));
            gl.glUniform1i(p.u("uSunN"), sb.across);
            gl.glUniform4fv(p.u("uSunAir"), Atmosphere.Limb.N, sb.limb.t, 0);
        }
        quad(gl, s.x0, s.y0, s.x0 + s.w, s.y0 + s.h, frameW, H);
    }

    private int ringTex;
    private int[] ringUploaded;

    /**
     * Saturn's ring profile as an N × 1 texture on unit 8: sRGB colour (decoded to linear before
     * filtering, as the maps are) and linear opacity, filtered linearly along the radius.
     */
    private void bindRing(GL2 gl, int[] lut) {
        gl.glActiveTexture(GL_TEXTURE8);
        if (ringTex == 0) { int[] ids = new int[1]; gl.glGenTextures(1, ids, 0); ringTex = ids[0]; }
        gl.glBindTexture(GL.GL_TEXTURE_2D, ringTex);
        if (ringUploaded != lut) {
            ByteBuffer buf = Buffers.newDirectByteBuffer(lut.length * 4);
            for (int p : lut) {
                buf.put((byte) ((p >> 16) & 0xFF)).put((byte) ((p >> 8) & 0xFF)).put((byte) (p & 0xFF)).put((byte) (p >>> 24));
            }
            buf.flip();
            gl.glPixelStorei(GL.GL_UNPACK_ALIGNMENT, 1);
            gl.glTexImage2D(GL.GL_TEXTURE_2D, 0, GL_SRGB8_ALPHA8, lut.length, 1, 0, GL.GL_RGBA, GL.GL_UNSIGNED_BYTE, buf);
            gl.glTexParameteri(GL.GL_TEXTURE_2D, GL.GL_TEXTURE_MIN_FILTER, GL.GL_LINEAR);
            gl.glTexParameteri(GL.GL_TEXTURE_2D, GL.GL_TEXTURE_MAG_FILTER, GL.GL_LINEAR);
            gl.glTexParameteri(GL.GL_TEXTURE_2D, GL.GL_TEXTURE_WRAP_S, GL.GL_CLAMP_TO_EDGE);
            gl.glTexParameteri(GL.GL_TEXTURE_2D, GL.GL_TEXTURE_WRAP_T, GL.GL_CLAMP_TO_EDGE);
            ringUploaded = lut;
        }
        gl.glActiveTexture(GL.GL_TEXTURE0);
    }

    private static final int GL_TEXTURE8 = GL.GL_TEXTURE0 + 8;

    /** Bind (uploading when it changed) an atmosphere's table to texture unit 5, as a float texture. */
    private int umbraTex;
    private UmbraLight.Table umbraUploaded;

    /** The umbra-light table as an N × 1 float texture on unit 6. */
    private void bindUmbra(GL2 gl, UmbraLight.Table t) {
        gl.glActiveTexture(GL.GL_TEXTURE6);
        if (umbraTex == 0) { int[] ids = new int[1]; gl.glGenTextures(1, ids, 0); umbraTex = ids[0]; }
        gl.glBindTexture(GL.GL_TEXTURE_2D, umbraTex);
        if (umbraUploaded != t) {
            float[] rgba = new float[UmbraLight.N * 4];
            for (int i = 0; i < UmbraLight.N; i++)
                for (int c = 0; c < 3; c++) rgba[4 * i + c] = t.rgb[3 * i + c];
            gl.glPixelStorei(GL.GL_UNPACK_ALIGNMENT, 4);
            gl.glTexImage2D(GL.GL_TEXTURE_2D, 0, GL_RGBA32F, UmbraLight.N, 1, 0, GL.GL_RGBA, GL.GL_FLOAT,
                    java.nio.FloatBuffer.wrap(rgba));
            gl.glTexParameteri(GL.GL_TEXTURE_2D, GL.GL_TEXTURE_MIN_FILTER, GL.GL_LINEAR);
            gl.glTexParameteri(GL.GL_TEXTURE_2D, GL.GL_TEXTURE_MAG_FILTER, GL.GL_LINEAR);
            gl.glTexParameteri(GL.GL_TEXTURE_2D, GL.GL_TEXTURE_WRAP_S, GL.GL_CLAMP_TO_EDGE);
            gl.glTexParameteri(GL.GL_TEXTURE_2D, GL.GL_TEXTURE_WRAP_T, GL.GL_CLAMP_TO_EDGE);
            umbraUploaded = t;
        }
        gl.glActiveTexture(GL.GL_TEXTURE0);
    }

    /** The per-ray tables last uploaded, per atmosphere. */
    private final Map<String, Atmosphere.Fan> fanUploaded = new HashMap<>();

    /** Bind (uploading when it changed) a fan of tables, stacked, to texture unit 5. */
    private void bindAtmosphereFan(GL2 gl, String key, Atmosphere.Fan f) {
        String k = key + "#fan";
        gl.glActiveTexture(GL.GL_TEXTURE5);
        Integer id = atmoIds.get(k);
        if (id == null) {
            int[] ids = new int[1];
            gl.glGenTextures(1, ids, 0);
            id = ids[0];
            atmoIds.put(k, id);
        }
        gl.glBindTexture(GL.GL_TEXTURE_2D, id);
        if (fanUploaded.get(k) != f) {
            Atmosphere.Slice a = f.first();
            gl.glPixelStorei(GL.GL_UNPACK_ALIGNMENT, 4);
            gl.glTexImage2D(GL.GL_TEXTURE_2D, 0, GL_RGBA32F, a.nb, a.rows() * f.s.length, 0, GL.GL_RGBA, GL.GL_FLOAT,
                    java.nio.FloatBuffer.wrap(f.stacked()));
            gl.glTexParameteri(GL.GL_TEXTURE_2D, GL.GL_TEXTURE_MIN_FILTER, GL.GL_LINEAR);
            gl.glTexParameteri(GL.GL_TEXTURE_2D, GL.GL_TEXTURE_MAG_FILTER, GL.GL_LINEAR);
            gl.glTexParameteri(GL.GL_TEXTURE_2D, GL.GL_TEXTURE_WRAP_S, GL.GL_CLAMP_TO_EDGE);
            gl.glTexParameteri(GL.GL_TEXTURE_2D, GL.GL_TEXTURE_WRAP_T, GL.GL_CLAMP_TO_EDGE);
            fanUploaded.put(k, f);
        }
    }

    private void bindAtmosphere(GL2 gl, String key, Atmosphere.Slice a) {
        gl.glActiveTexture(GL.GL_TEXTURE5);
        Integer id = atmoIds.get(key);
        if (id == null) {
            int[] ids = new int[1];
            gl.glGenTextures(1, ids, 0);
            id = ids[0];
            atmoIds.put(key, id);
        }
        gl.glBindTexture(GL.GL_TEXTURE_2D, id);
        Atmosphere.Slice up = atmoUploaded.get(key);
        if (up != a) {
            gl.glPixelStorei(GL.GL_UNPACK_ALIGNMENT, 4);
            java.nio.FloatBuffer data = java.nio.FloatBuffer.wrap(a.tex);
            if (up != null && up.nb == a.nb && up.rows() == a.rows())   // a drifting angle: same size, new values
                gl.glTexSubImage2D(GL.GL_TEXTURE_2D, 0, 0, 0, a.nb, a.rows(), GL.GL_RGBA, GL.GL_FLOAT, data);
            else
                gl.glTexImage2D(GL.GL_TEXTURE_2D, 0, GL_RGBA32F, a.nb, a.rows(), 0, GL.GL_RGBA, GL.GL_FLOAT, data);
            gl.glTexParameteri(GL.GL_TEXTURE_2D, GL.GL_TEXTURE_MIN_FILTER, GL.GL_LINEAR);
            gl.glTexParameteri(GL.GL_TEXTURE_2D, GL.GL_TEXTURE_MAG_FILTER, GL.GL_LINEAR);
            gl.glTexParameteri(GL.GL_TEXTURE_2D, GL.GL_TEXTURE_WRAP_S, GL.GL_CLAMP_TO_EDGE);
            gl.glTexParameteri(GL.GL_TEXTURE_2D, GL.GL_TEXTURE_WRAP_T, GL.GL_CLAMP_TO_EDGE);
            atmoUploaded.put(key, a);
        }
    }

    /**
     * Fragment → unit disc: {@code P = gl_FragCoord.xy · uScale + uOff}, x right and y up from
     * the disc centre, in radii. GL rows count up from the bottom of the frame.
     */
    private static void discMapping(GL2 gl, Prog p, double cx, double cy, double radX, double radY, int H) {
        double ix = 1.0 / radX, iy = 1.0 / radY;
        gl.glUniform2f(p.u("uScale"), (float) ix, (float) iy);
        gl.glUniform2f(p.u("uOff"), (float) (-cx * ix), (float) (-(H - cy) * iy));
    }

    /** The high-range scene buffer and the 8-bit display buffer, at least {@code w × h}. */
    private void ensureTargets(GL2 gl, int w, int h) {
        if (hdrFbo != 0 && targetW >= w && targetH >= h) return;
        int nw = Math.max(w, targetW), nh = Math.max(h, targetH);
        if (hdrFbo != 0) {
            gl.glDeleteFramebuffers(2, new int[]{hdrFbo, ldrFbo}, 0);
            gl.glDeleteTextures(2, new int[]{hdrTex, ldrTex}, 0);
        }
        int[] f = new int[2], t = new int[2];
        gl.glGenFramebuffers(2, f, 0);
        gl.glGenTextures(2, t, 0);
        hdrFbo = f[0]; ldrFbo = f[1]; hdrTex = t[0]; ldrTex = t[1];
        // RGBA16F where the driver has it (any GL 3 class GPU); 8-bit otherwise, which still works
        // but clips at white before the display transform.
        hdrFloat = attach(gl, hdrFbo, hdrTex, GL_RGBA16F, GL.GL_FLOAT, nw, nh);
        if (!hdrFloat && !attach(gl, hdrFbo, hdrTex, GL.GL_RGBA8, GL.GL_UNSIGNED_BYTE, nw, nh))
            throw new IllegalStateException("framebuffer incomplete");
        if (!attach(gl, ldrFbo, ldrTex, GL.GL_RGBA8, GL.GL_UNSIGNED_BYTE, nw, nh))
            throw new IllegalStateException("framebuffer incomplete");
        targetW = nw; targetH = nh;
    }

    private static final int GL_RGBA16F = 0x881A;
    private static final int GL_SRGB8_ALPHA8 = 0x8C43;
    private static final int GL_RGBA32F = 0x8814;
    private static final int GL_TEXTURE_MAX_ANISOTROPY = 0x84FE, GL_MAX_TEXTURE_MAX_ANISOTROPY = 0x84FF;

    private static boolean attach(GL2 gl, int fbo, int tex, int internal, int type, int w, int h) {
        gl.glBindTexture(GL.GL_TEXTURE_2D, tex);
        gl.glTexImage2D(GL.GL_TEXTURE_2D, 0, internal, w, h, 0, GL.GL_RGBA, type, null);
        gl.glTexParameteri(GL.GL_TEXTURE_2D, GL.GL_TEXTURE_MIN_FILTER, GL.GL_NEAREST);
        gl.glTexParameteri(GL.GL_TEXTURE_2D, GL.GL_TEXTURE_MAG_FILTER, GL.GL_NEAREST);
        gl.glBindFramebuffer(GL.GL_FRAMEBUFFER, fbo);
        gl.glFramebufferTexture2D(GL.GL_FRAMEBUFFER, GL.GL_COLOR_ATTACHMENT0, GL.GL_TEXTURE_2D, tex, 0);
        return gl.glCheckFramebufferStatus(GL.GL_FRAMEBUFFER) == GL.GL_FRAMEBUFFER_COMPLETE;
    }

    // --- textures ---------------------------------------------------------------------------

    /**
     * Bind (uploading + caching on first use) an ARGB texture to {@code texUnit}, with its mip
     * levels, sampled at the fixed level of detail {@code lod} (GL clamps λ to [lod, lod]).
     * A map is cached per key and size, so the full-resolution copy of a close-up replaces the
     * working copy when it arrives.
     */
    private void bindTexture(GL2 gl, int texUnit, String cacheKey, int[] argb, int w, int h, float lod, boolean srgb) {
        gl.glActiveTexture(texUnit);
        String k = cacheKey + "@" + w + "x" + h + (srgb ? "s" : "");
        Integer id = texIds.get(k);
        if (id == null) {
            int[] ids = new int[1];
            gl.glGenTextures(1, ids, 0);
            id = ids[0];
            gl.glBindTexture(GL.GL_TEXTURE_2D, id);
            gl.glPixelStorei(GL.GL_UNPACK_ALIGNMENT, 1);
            // Photographic maps are sRGB-encoded: an sRGB texture makes the GPU decode texels to
            // linear before filtering, so mip levels and bilinear blends average light, not codes.
            int fmt = srgb ? GL_SRGB8_ALPHA8 : GL.GL_RGBA;
            if (opaque(argb, w * h)) {
                // Packed ARGB ints are BGRA + UNSIGNED_INT_8_8_8_8_REV as they stand: the same
                // texels as the RGBA bytes below, without a copy of the whole map.
                gl.glTexImage2D(GL.GL_TEXTURE_2D, 0, fmt, w, h, 0, GL2.GL_BGRA, GL2.GL_UNSIGNED_INT_8_8_8_8_REV,
                        java.nio.IntBuffer.wrap(argb, 0, w * h));
            } else {
                gl.glTexImage2D(GL.GL_TEXTURE_2D, 0, fmt, w, h, 0, GL.GL_RGBA, GL.GL_UNSIGNED_BYTE, argbToRGBA(argb, w, h));
            }
            boolean mips = false;
            try { gl.glGenerateMipmap(GL.GL_TEXTURE_2D); mips = true; } catch (Throwable ignored) { }
            gl.glTexParameteri(GL.GL_TEXTURE_2D, GL.GL_TEXTURE_MIN_FILTER, mips ? GL.GL_LINEAR_MIPMAP_LINEAR : GL.GL_LINEAR);
            gl.glTexParameteri(GL.GL_TEXTURE_2D, GL.GL_TEXTURE_MAG_FILTER, GL.GL_LINEAR);
            gl.glTexParameteri(GL.GL_TEXTURE_2D, GL.GL_TEXTURE_WRAP_S, GL.GL_REPEAT);          // longitude wraps
            gl.glTexParameteri(GL.GL_TEXTURE_2D, GL.GL_TEXTURE_WRAP_T, GL.GL_CLAMP_TO_EDGE);   // poles clamp
            if (anisotropy > 1) gl.glTexParameterf(GL.GL_TEXTURE_2D, GL_TEXTURE_MAX_ANISOTROPY, anisotropy);
            texIds.put(k, id);
        } else {
            gl.glBindTexture(GL.GL_TEXTURE_2D, id);
        }
        if (gradSampling) return;           // the shader gives the footprint: no fixed level
        if (lod >= 0) {
            gl.glTexParameterf(GL.GL_TEXTURE_2D, GL2.GL_TEXTURE_MIN_LOD, lod);
            gl.glTexParameterf(GL.GL_TEXTURE_2D, GL2.GL_TEXTURE_MAX_LOD, lod);
        }
    }

    /**
     * Sample an optional map at the same level of detail as its body's diffuse map (shifted by
     * their width ratio), so it too is free of the longitude-seam mip jump.
     */
    private void fixedLod(GL2 gl, int w, Sphere s) {
        if (gradSampling) return;
        float lod = (float) Math.max(0, s.lod + Math.log((double) w / Math.max(1, s.texW)) / Math.log(2));
        gl.glTexParameterf(GL.GL_TEXTURE_2D, GL2.GL_TEXTURE_MIN_LOD, lod);
        gl.glTexParameterf(GL.GL_TEXTURE_2D, GL2.GL_TEXTURE_MAX_LOD, lod);
    }

    /**
     * Bind an optional {@code assets/textures/<file>} map (normal/specular) to {@code texUnit}
     * if it exists on disk, returning 1 when bound (so the shader enables the feature) else 0.
     * Failures are remembered so the file is probed only once. Unless loads are synchronous (see
     * {@link #setMapLoading}), the file is decoded off the GL thread: the body is drawn without
     * the map until it arrives and the view is asked to repaint, so a first close-up never
     * stalls a frame on decoding an 8K JPEG.
     */
    private int optionalTexture(GL2 gl, int texUnit, String cacheKey, String fileName, Sphere s) {
        return optionalTexture(gl, texUnit, cacheKey, fileName, s, true, false);
    }

    /**
     * {@link #optionalTexture(GL2, int, String, String, Sphere)}, sampled at its body's fixed level
     * of detail when {@code bodyLod}, or else over its full mip range (a detail patch covers only
     * part of the body, so the body's level would not fit it); {@code srgb} for a photographic map.
     */
    private int optionalTexture(GL2 gl, int texUnit, String cacheKey, String fileName, Sphere s,
                                boolean bodyLod, boolean srgb) {
        Integer have = optionalIds.get(cacheKey);
        if (have != null) {
            gl.glActiveTexture(texUnit);
            gl.glBindTexture(GL.GL_TEXTURE_2D, have);
            if (bodyLod) fixedLod(gl, optionalW.get(cacheKey), s);
            return 1;
        }
        Decoded d;
        if (Boolean.TRUE.equals(optionalTried.get(cacheKey))) {
            d = optionalDecoded.remove(cacheKey);           // null: still decoding, or failed
            if (d == null) return 0;
        } else {
            optionalTried.put(cacheKey, Boolean.TRUE);
            if (!syncMapLoads) {
                Runnable ready = onMapLoaded;
                MAP_LOADER.execute(() -> {
                    Decoded dec = decodeMap(fileName);
                    if (dec == null) return;
                    optionalDecoded.put(cacheKey, dec);
                    if (ready != null) ready.run();
                });
                return 0;
            }
            d = decodeMap(fileName);
            if (d == null) return 0;
        }
        bindTexture(gl, texUnit, cacheKey, d.argb(), d.w(), d.h(), -1, srgb);
        optionalIds.put(cacheKey, texIds.get(cacheKey + "@" + d.w() + "x" + d.h() + (srgb ? "s" : "")));
        optionalW.put(cacheKey, d.w());
        optionalH.put(cacheKey, d.h());
        if (bodyLod) fixedLod(gl, d.w(), s);
        return 1;
    }

    /** {@code assets/textures/<fileName>} as packed ARGB, or null if it is missing or unreadable. */
    private static Decoded decodeMap(String fileName) {
        java.io.File f = Assets.file("textures/" + fileName);
        if (!f.isFile()) return null;
        try {
            BufferedImage img = javax.imageio.ImageIO.read(f);
            if (img == null) return null;
            return new Decoded(Pixels.argb(img), img.getWidth(), img.getHeight());
        } catch (Exception | OutOfMemoryError e) {
            return null;
        }
    }

    // --- detail patches ---------------------------------------------------------------------

    /**
     * A detail patch: a crop of a body's maps finer than its global maps, drawn where a close-up
     * would magnify those (see {@code assets/textures/patches/README.md}). Its edges are map
     * longitude (degrees east, as the global map's columns run, −180 at the left edge) and
     * latitude; its files are the crop's normal map and, if it has one, its albedo.
     */
    record Patch(String name, double lon0, double lon1, double lat0, double lat1, String normal, String diffuse) {
        double u0() { return 0.5 + lon0 / 360; }        // may lie outside [0, 1): the shader wraps it
        double du() { return (lon1 - lon0) / 360; }
        double v0() { return 0.5 - lat1 / 180; }        // the map's rows run from the north
        double dv() { return (lat1 - lat0) / 180; }
        boolean covers(double u, double v) {
            double x = u - u0(); x -= Math.floor(x);
            return x < du() && v >= v0() && v < v0() + dv();
        }
    }

    /** A patch's blend toward the global maps begins this share of its width and height in from its edges. */
    private static final double PATCH_FEATHER = 0.04;
    private final Map<String, List<Patch>> patches = new HashMap<>();

    private List<Patch> patchesFor(String key) {
        return patches.computeIfAbsent(key, GLSphereRenderer::readPatches);
    }

    /**
     * Body {@code key}'s patches: each {@code assets/textures/patches/<key>_<name>.patch}, lines
     * {@code lon <west> <east>}, {@code lat <south> <north>}, {@code normal <file>} and optionally
     * {@code diffuse <file>} (files beside it). A patch that doesn't parse is left out.
     */
    static List<Patch> readPatches(String key) {
        List<Patch> out = new ArrayList<>();
        java.io.File[] fs = Assets.file("textures/patches").listFiles(
                (d, n) -> n.startsWith(key + "_") && n.endsWith(".patch"));
        if (fs == null) return out;
        java.util.Arrays.sort(fs);
        for (java.io.File f : fs) {
            try {
                double[] lon = null, lat = null;
                String normal = null, diffuse = null;
                for (String line : java.nio.file.Files.readAllLines(f.toPath())) {
                    String[] w = line.replaceFirst("#.*", "").trim().split("\\s+");
                    switch (w[0]) {
                        case "lon" -> lon = new double[]{Double.parseDouble(w[1]), Double.parseDouble(w[2])};
                        case "lat" -> lat = new double[]{Double.parseDouble(w[1]), Double.parseDouble(w[2])};
                        case "normal" -> normal = w[1];
                        case "diffuse" -> diffuse = w[1];
                        default -> { }
                    }
                }
                if (lon == null || lat == null || normal == null || !(lon[1] > lon[0]) || lon[1] - lon[0] >= 360
                        || !(lat[1] > lat[0]) || lat[0] < -90 || lat[1] > 90) continue;
                String name = f.getName().substring(0, f.getName().length() - ".patch".length());
                out.add(new Patch(name, lon[0], lon[1], lat[0], lat[1], normal, diffuse));
            } catch (Exception | Error ignored) { }
        }
        return out;
    }

    /**
     * The map coordinates (u, v) of the surface point that GL fragment ({@code fx}, {@code fy})
     * of {@code s} shows (y up, from the bottom of a frame {@code H} high), or null where its ray
     * misses the body: the sphere shader's own mapping, step for step.
     */
    static double[] mapCoord(Sphere s, double fx, double fy, int H) {
        double px = (fx - s.cx) / s.radX, py = (fy - (H - s.cy)) / s.radY;
        SolarSystemSimulation.Lens L = s.tanA > 0 ? s.lens : null;
        if (L != null) {
            double ax = L.ox + px * L.pf, ay = L.oy + py * L.pf;
            double[] m = L.m;
            double dx = m[0] * ax + m[1] * ay - m[2], dy = m[3] * ax + m[4] * ay - m[5], dz = m[6] * ax + m[7] * ay - m[8];
            if (dz >= 0) return null;
            px = dx / (-dz * s.tanA); py = dy / (-dz * s.tanA);
        }
        double nx, ny, nz;
        if (s.tanA > 0) {
            double tx = px * s.tanA, ty = py * s.tanA, s2 = tx * tx + ty * ty, inv = 1 / Math.sqrt(1 + s2);
            double b = s.k * Math.sqrt(s2) * inv;
            if (b >= 1) return null;
            double t = s.k * inv - Math.sqrt(1 - b * b);
            nx = t * tx * inv; ny = t * ty * inv; nz = s.k - t * inv;
        } else {
            double r2 = px * px + py * py;
            if (r2 >= 1) return null;
            nx = px; ny = py; nz = Math.sqrt(1 - r2);
        }
        double[] p = s.pole, a = s.a, b = s.b;
        double lat = Math.asin(Math.max(-1, Math.min(1, nx * p[0] + ny * p[1] + nz * p[2])));
        double lon = Math.atan2(nx * b[0] + ny * b[1] + nz * b[2], nx * a[0] + ny * a[1] + nz * a[2]);
        double u = 0.5 + (lon - Math.IEEEremainder(s.spin, 2 * Math.PI)) / (2 * Math.PI);
        return new double[]{u - Math.floor(u), 0.5 - lat / Math.PI};
    }

    /**
     * The patch to draw {@code s} with: of its body's patches, the one under the most of a grid of
     * points across the body where its own map is magnified (a texel wider than the pixel), or
     * null. So a patch is loaded only for a close-up of its own ground.
     */
    private Patch choosePatch(Sphere s, int H) {
        List<Patch> ps = patchesFor(s.key);
        boolean probe = PATCH_PROBE && "moon".equals(s.key);
        if (ps.isEmpty() && !probe) return null;
        final int NX = 32, NY = 18;
        int[] votes = new int[ps.size()];
        double lonMin = 1e9, lonMax = -1e9, latMin = 1e9, latMax = -1e9;
        for (int j = 0; j < NY; j++) {
            for (int i = 0; i < NX; i++) {
                double fx = s.x0 + (i + 0.5) * s.w / NX, fy = H - (s.y0 + (j + 0.5) * s.h / NY);
                double[] c = mapCoord(s, fx, fy, H), cx = mapCoord(s, fx + 1, fy, H), cy = mapCoord(s, fx, fy + 1, H);
                if (c == null || cx == null || cy == null) continue;
                double ux = cx[0] - c[0], uy = cy[0] - c[0];
                ux -= Math.rint(ux); uy -= Math.rint(uy);              // across the longitude seam
                double texels = Math.max(Math.hypot(ux * s.texW, (cx[1] - c[1]) * s.texH),
                                         Math.hypot(uy * s.texW, (cy[1] - c[1]) * s.texH));
                if (texels >= 1) continue;
                for (int k = 0; k < votes.length; k++) if (ps.get(k).covers(c[0], c[1])) votes[k]++;
                if (probe) {
                    double lon = (c[0] - 0.5) * 360, lat = (0.5 - c[1]) * 180;
                    lonMin = Math.min(lonMin, lon); lonMax = Math.max(lonMax, lon);
                    latMin = Math.min(latMin, lat); latMax = Math.max(latMax, lat);
                }
            }
        }
        if (probe && lonMin <= lonMax) {
            System.out.printf(java.util.Locale.ROOT, "patch probe %s: magnified ground lon %.2f..%.2f lat %.2f..%.2f%n",
                    s.key, lonMin, lonMax, latMin, latMax);
        }
        int best = -1;
        for (int k = 0; k < votes.length; k++) if (votes[k] > 0 && (best < 0 || votes[k] > votes[best])) best = k;
        return best < 0 ? null : ps.get(best);
    }

    /** {@code -Dsss.patchprobe}: print the Moon's magnified ground (map longitude and latitude) each frame. */
    private static final boolean PATCH_PROBE = System.getProperty("sss.patchprobe") != null;
    private static final int GL_TEXTURE9 = GL.GL_TEXTURE0 + 9, GL_TEXTURE10 = GL.GL_TEXTURE0 + 10;

    /**
     * How optional maps load: synchronously on first use ({@code sync}, the default, so head-less
     * frames don't depend on timing), or in the background, calling {@code onLoaded} (from that
     * thread) when one is ready to upload.
     */
    void setMapLoading(boolean sync, Runnable onLoaded) {
        syncMapLoads = sync;
        onMapLoaded = onLoaded;
    }

    /** ARGB int[] (row 0 = image top) -> tightly packed RGBA bytes for glTexImage2D. */
    private static ByteBuffer argbToRGBA(int[] argb, int w, int h) {
        ByteBuffer buf = Buffers.newDirectByteBuffer(w * h * 4);
        for (int i = 0; i < w * h; i++) {
            int p = argb[i];
            buf.put((byte) ((p >> 16) & 0xFF));
            buf.put((byte) ((p >> 8) & 0xFF));
            buf.put((byte) (p & 0xFF));
            buf.put((byte) 0xFF);           // diffuse/night/cloud maps are opaque
        }
        buf.flip();
        return buf;
    }

    /** True if the first {@code n} ARGB pixels all have alpha 255. */
    private static boolean opaque(int[] argb, int n) {
        int and = 0xFF000000;
        for (int i = 0; i < n; i++) and &= argb[i];
        return and == 0xFF000000;
    }

    // --- shader programs --------------------------------------------------------------------

    /** A linked program and its uniform locations, looked up once each. */
    private static final class Prog {
        final int id;
        private final Map<String, Integer> locs = new HashMap<>();
        private final GL2 gl;

        Prog(GL2 gl, String vs, String fs) { this.gl = gl; this.id = buildProgram(gl, vs, fs); }

        int u(String name) { return locs.computeIfAbsent(name, n -> gl.glGetUniformLocation(id, n)); }
    }

    private static int buildProgram(GL2 gl, String vs, String fs) {
        int v = compile(gl, GL2.GL_VERTEX_SHADER, vs);
        int f = compile(gl, GL2.GL_FRAGMENT_SHADER, fs);
        int p = gl.glCreateProgram();
        gl.glAttachShader(p, v);
        gl.glAttachShader(p, f);
        gl.glLinkProgram(p);
        int[] ok = new int[1];
        gl.glGetProgramiv(p, GL2.GL_LINK_STATUS, ok, 0);
        if (ok[0] == GL.GL_FALSE) {
            int[] len = new int[1];
            gl.glGetProgramiv(p, GL2.GL_INFO_LOG_LENGTH, len, 0);
            byte[] log = new byte[Math.max(1, len[0])];
            gl.glGetProgramInfoLog(p, log.length, len, 0, log, 0);
            throw new RuntimeException("Shader link failed: " + new String(log, 0, Math.max(0, len[0])));
        }
        gl.glDeleteShader(v);
        gl.glDeleteShader(f);
        return p;
    }

    private static int compile(GL2 gl, int type, String src) {
        int s = gl.glCreateShader(type);
        gl.glShaderSource(s, 1, new String[]{src}, null);
        gl.glCompileShader(s);
        int[] ok = new int[1];
        gl.glGetShaderiv(s, GL2.GL_COMPILE_STATUS, ok, 0);
        if (ok[0] == GL.GL_FALSE) {
            int[] len = new int[1];
            gl.glGetShaderiv(s, GL2.GL_INFO_LOG_LENGTH, len, 0);
            byte[] log = new byte[Math.max(1, len[0])];
            gl.glGetShaderInfoLog(s, log.length, len, 0, log, 0);
            throw new RuntimeException("Shader compile failed: " + new String(log, 0, Math.max(0, len[0])));
        }
        return s;
    }

    // --- shaders (GLSL 1.20, matches the project's GL2 profile) -----------------------------
    // Every program writes premultiplied colour: the frame is composited with "over" as
    // (ONE, ONE_MINUS_SRC_ALPHA).

    private static final String VERT_SRC =
        "#version 120\n" +
        "varying vec2 vT;\n" +
        "void main(){ vT = gl_MultiTexCoord0.xy; gl_Position = vec4(gl_Vertex.xy, 0.0, 1.0); }\n";

    /**
     * The sphere shader. With {@code grad}, maps are sampled with explicit gradients
     * ({@code GL_ARB_shader_texture_lod}): the pixel's true footprint, seam-corrected.
     */
    private static String sphereFrag(boolean grad) {
        return "#version 120\n" +
        (grad ? "#extension GL_ARB_shader_texture_lod : require\n#define GRAD 1\n" : "") +
        "const float PI = 3.14159265358979;\n" +
        "const float OCEAN_SLOPE2 = " + LinearLight.OCEAN_SLOPE2 + ";\n" +
        "const float MU0_MIN = " + Atmosphere.MU0_MIN + ";\n" +
        "uniform sampler2D uDiffuse, uNight, uClouds, uNormal, uSpec, uAtmo, uWater;\n" +
        "uniform int uHasWater;\n" +
        "uniform sampler2D uPatchN, uPatchD;\n" +
        "uniform int uPatchOn, uPatchHasN, uPatchHasD;\n" +
        "uniform vec4 uPatchR;\n" +             // u0, v0, 1/du, 1/dv
        "uniform float uPatchF;\n" +
        "uniform vec2 uPatchDSize;\n" +
        "uniform vec3 uPole, uA, uB, uL;\n" +
        "uniform float uSpin, uCloudSpin, uLunarL, uShineL;\n" +
        // Regolith's fall with phase (LinearLight.regolithPhase): for sunlight, for planetshine.
        "uniform vec2 uPhaseA;\n" +
        "uniform int uEmissive, uSunLimb, uEarth, uHasNight, uHasClouds, uOceanGlint, uHasNormal, uHasSpec, uOccN, uHasShine, uHasAtmo;\n" +
        "uniform vec3 uShineDir, uShineRGB;\n" +
        "uniform vec4 uOcc[8];\n" +
        "uniform int uUmbraOn;\n" +
        "uniform float uUmbraScale;\n" +
        "uniform sampler2D uUmbra;\n" +
        "uniform float uSunAlpha;\n" +
        "uniform vec2 uScale, uOff;\n" +
        "uniform float uRad;\n" +
        "uniform float uTanA, uK;\n" +
        // Exact rays off the view axis (SolarSystemSimulation.Lens.local): the turn into the line
        // of sight, and the centre's ray (xy) and the outline radius over the focal length (z).
        "uniform float uExact;\n" +
        "uniform mat3 uM;\n" +
        "uniform vec3 uO;\n" +
        // The part of the exposure below 1, applied here (see pre()).
        "uniform float uPre;\n" +
        // Sunlight at the body relative to 1 AU (Sphere.irr).
        "uniform float uIrr;\n" +
        "uniform float uSunL;\n" +
        SolarDisc.GLSL +
        // The Sun's disc behind the air (mirror of SolarSystemSimulation.SunBehind): its
        // direction from the eye, squared chords {α, -, α + a pixel, the zone} with sin² α in y,
        // {b0, b1, a pixel in b, tan of the angle per outline radius}, the eye's distance, a
        // pixel (outline radii), sub-samples across the limb, the limb's rays (Atmosphere.Limb).
        "uniform int uSunOn, uSunN;\n" +
        "uniform vec3 uSunDir;\n" +
        "uniform vec4 uSunC, uSunB;\n" +
        "uniform float uSunK, uSunPix;\n" +
        "uniform vec4 uSunAir[" + Atmosphere.Limb.N + "];\n" +
        "vec4 sunAir(float b){\n" +
        "  if (b >= uSunB.y) return vec4(1.0, 1.0, 1.0, 0.0);\n" +
        "  float x = max(0.0, (b - uSunB.x)/(uSunB.y - uSunB.x))*" + (Atmosphere.Limb.N - 1) + ".0;\n" +
        "  int i = int(min(x, " + (Atmosphere.Limb.N - 2) + ".0));\n" +
        "  return mix(uSunAir[i], uSunAir[i + 1], x - float(i));\n" +
        "}\n" +
        "vec4 sunThrough(vec2 P){\n" +
        "  float ta = uSunB.w;\n" +
        "  vec2 T0 = P*ta; vec3 e = vec3(T0, -1.0)*inversesqrt(1.0 + dot(T0, T0)) - uSunDir;\n" +
        "  if (dot(e, e) > uSunC.w) return vec4(0.0);\n" +
        "  float rho = length(P);\n" +
        "  vec2 ur = rho > 0.0 ? P/rho : vec2(1.0, 0.0), ut = vec2(-ur.y, ur.x);\n" +
        "  float n = float(uSunN), straight = 0.0; vec3 acc = vec3(0.0);\n" +
        "  for (int i = 0; i < 32; i++){\n" +
        "    if (i >= uSunN) break;\n" +
        "    float du = ((float(i) + 0.5)/n - 0.5)*uSunPix;\n" +
        "    for (int j = 0; j < " + SolarSystemSimulation.SunBehind.ALONG + "; j++){\n" +
        "      float dv = ((float(j) + 0.5)/" + SolarSystemSimulation.SunBehind.ALONG + ".0 - 0.5)*uSunPix;\n" +
        "      vec2 s = (P + ur*du + ut*dv)*ta; float s2 = dot(s, s), inv = inversesqrt(1.0 + s2);\n" +
        "      vec3 v = vec3(s, -1.0)*inv;\n" +
        "      e = v - uSunDir;\n" +
        "      if (dot(e, e) < uSunC.z) straight = 1.0;\n" +
        "      float bb = uSunK*sqrt(s2)*inv;\n" +
        "      if (bb < uSunB.x) continue;\n" +
        "      vec4 lt = sunAir(bb);\n" +
        "      if (lt.w > 0.0) e = cos(lt.w)*v - sin(lt.w)*inversesqrt(max(s2*(1.0 + s2), 1e-30))*vec3(s, s2) - uSunDir;\n" +
        "      float c2 = dot(e, e);\n" +
        "      if (c2 >= uSunC.x) continue;\n" +
        "      acc += sunLimb(sqrt(max(0.0, 1.0 - c2*(1.0 - 0.25*c2)/uSunC.y)))*lt.rgb;\n" +
        "    }\n" +
        "  }\n" +
        "  return vec4(acc*(uSunL/(n*" + SolarSystemSimulation.SunBehind.ALONG + ".0)), straight);\n" +
        "}\n" +
        "uniform vec4 uAtmoDim;\n" +
        "uniform float uAtmoRows, uAtmoTop;\n" +
        "uniform vec2 uLs;\n" +
        // Per-ray tables (Atmosphere.Fan): their number (0: one table), first grid index, step.
        "uniform vec3 uFan;\n" +
        "uniform vec2 uDiffSize, uNightSize, uCloudSize;\n" +
        // Saturn's rings (uRing = 1; see Sphere.ringLut and SolarSystemSimulation.drawSaturn).
        "uniform int uRing, uRingLit, uRingPlane, uRingShadow;\n" +
        "uniform sampler2D uRingTex;\n" +
        "uniform float uRingN, uRingIn, uRingOut, uRingScale, uMu0, uMuV, uLDotPole, uRefShade, uRingFill;\n" +
        // Normal optical depth of the ring from its face-on opacity (mirror of ringTau).
        "float ringTau(float a){ return -log(1.0 - min(0.995, a)); }\n" +
        // Lommel-Seeliger slab, lit face or diffusely transmitted (mirror of ringReflect); the unlit
        // face's difference of exponentials is taken as e^-x (e^d - 1) so it stays exact in floats
        // as mu0 -> mu.
        "float ringReflect(float tau, float mu0, float mu, bool lit){\n" +
        "  if (lit) return mu0/(mu0 + mu)*(1.0 - exp(-tau*(1.0/mu0 + 1.0/mu)));\n" +
        "  float x = tau/mu, d = x - tau/mu0;\n" +
        "  if (abs(d) < 1e-3) return exp(-x)*x*(1.0 + 0.5*d);\n" +
        "  return mu0/(mu0 - mu)*exp(-x)*(exp(d) - 1.0);\n" +
        "}\n" +
        // Sunlight the rings let through to the point N (mirror of ringShadow): e^(-tau/mu0) where the
        // ray toward the Sun crosses the ring slab, the profile's texel taken unfiltered.
        "float ringShadow(vec3 N){\n" +
        "  float tt = -dot(N, uPole)/uLDotPole;\n" +
        "  if (tt <= 0.0) return 1.0;\n" +
        "  float hr = length(N + tt*uL);\n" +
        "  if (hr < uRingIn || hr > uRingOut) return 1.0;\n" +
        "  float a = texture2D(uRingTex, vec2((floor((hr - uRingIn)*uRingScale) + 0.5)/uRingN, 0.5)).a;\n" +
        "  return exp(-ringTau(a)/uMu0);\n" +
        "}\n" +
        // Mirror of SolarSystemSimulation.eclipseFactor: the Sun is an extended disc, so the
        // shadow is 1 - (fraction of the Sun's disc the occluder covers).
        "float eclipse(vec3 N){\n" +
        "  float f = 1.0;\n" +
        "  float rs = max(uSunAlpha, 1e-9);\n" +
        "  float rs2 = rs*rs;\n" +
        "  for (int k=0;k<8;k++){\n" +
        "    if (k >= uOccN) break;\n" +
        "    vec3 o = uOcc[k].xyz; float orad = uOcc[k].w;\n" +
        "    vec3 w = o - N;\n" +
        "    float along = dot(w, uL);\n" +
        "    if (along <= 0.0) continue;\n" +
        "    float perp = sqrt(max(dot(w,w) - along*along, 0.0));\n" +
        "    float ro = orad / along;\n" +
        "    float d  = perp / along;\n" +
        "    float blocked;\n" +
        "    if (d >= rs + ro) { continue; }\n" +
        "    else if (d <= abs(rs - ro)) {\n" +
        "      float rmin = min(rs, ro); blocked = (rmin*rmin)/rs2;\n" +
        "    } else {\n" +
        "      float ro2 = ro*ro, d2 = d*d;\n" +
        "      float a1 = acos(clamp((d2 + rs2 - ro2)/(2.0*d*rs), -1.0, 1.0));\n" +
        "      float a2 = acos(clamp((d2 + ro2 - rs2)/(2.0*d*ro), -1.0, 1.0));\n" +
        "      float tri = 0.5*sqrt(max(0.0, (-d+rs+ro)*(d+rs-ro)*(d-rs+ro)*(d+rs+ro)));\n" +
        "      blocked = (rs2*a1 + ro2*a2 - tri)/(PI*rs2);\n" +
        "    }\n" +
        "    f *= 1.0 - clamp(blocked, 0.0, 1.0);\n" +
        "  }\n" +
        "  return f;\n" +
        "}\n" +
        // Mirror of the CPU path: sunlight refracted into occluder 0's shadow by its air (UmbraLight),
        // by the distance from the shadow's axis in the occluder's radii.
        "vec3 umbraLight(vec3 N){\n" +
        "  vec3 w = uOcc[0].xyz - N;\n" +
        "  float along = dot(w, uL);\n" +
        "  if (along <= 0.0) return vec3(0.0);\n" +
        "  float x = sqrt(max(dot(w,w) - along*along, 0.0)) * uUmbraScale / " + UmbraLight.RHO_MAX + ";\n" +
        "  if (x >= 1.0) return vec3(0.0);\n" +
        "  return texture2D(uUmbra, vec2((x*" + (UmbraLight.N - 1) + ".0 + 0.5)/" + UmbraLight.N + ".0, 0.5)).rgb;\n" +
        "}\n" +
        // Mirror of LinearLight.photometric: lunar-Lambert, Lambert when L = 0.
        "float photometric(float mu0, float mu, float L){\n" +
        "  if (mu0 <= 0.0) return 0.0;\n" +
        "  return 2.0*L*mu0/(mu0 + max(mu, 0.0)) + (1.0 - L)*mu0;\n" +
        "}\n" +
        "vec3 toSrgb(vec3 x){\n" +
        "  vec3 hi = 1.055*pow(max(x, vec3(1e-10)), vec3(1.0/2.4)) - 0.055;\n" +
        "  return mix(12.92*x, hi, step(vec3(0.0031308), x));\n" +
        "}\n" +
        "float smoothstep2(float e0, float e1, float x){\n" +
        "  float t = clamp((x-e0)/(e1-e0), 0.0, 1.0); return t*t*(3.0-2.0*t);\n" +
        "}\n" +
        // The atmosphere table (Atmosphere.Slice): columns in b, rows in angle from the Sun, then the
        // ground row and the two surface rows.
        "float atmoColumn(float b){\n" +
        "  if (b <= 1.0){ float mu = sqrt(max(0.0, 1.0 - b*b)); return 0.5*(b + 1.0 - sqrt(mu))*(uAtmoDim.x - 1.0); }\n" +
        "  return min((uAtmoDim.x - 1.0) + sqrt((b - 1.0)/uAtmoTop)*uAtmoDim.y, uAtmoDim.w - 1.0);\n" +
        "}\n" +
        "float muColumn(float mu0){\n" +
        "  return sqrt(clamp((mu0 - MU0_MIN)/(1.0 - MU0_MIN), 0.0, 1.0))*(uAtmoDim.w - 1.0);\n" +
        "}\n" +
        "vec4 atmo(float col, float row){\n" +
        "  return texture2D(uAtmo, vec2((col + 0.5)/uAtmoDim.w, (row + 0.5)/uAtmoRows));\n" +
        "}\n" +
        (grad ?
        // Close up, a map is magnified: Catmull-Rom (bicubic) reconstruction from its full-
        // resolution level in nine bilinear taps, sharper than bilinear and inventing nothing;
        // blended into the hardware's filtering as the texels shrink toward a pixel.
        "vec3 catmullRom(sampler2D t, vec2 uv, vec2 size){\n" +
        "  vec2 sp = uv*size; vec2 p1 = floor(sp - 0.5) + 0.5; vec2 f = sp - p1;\n" +
        "  vec2 w0 = f*(-0.5 + f*(1.0 - 0.5*f)), w1 = 1.0 + f*f*(-2.5 + 1.5*f);\n" +
        "  vec2 w2 = f*(0.5 + f*(2.0 - 1.5*f)), w3 = f*f*(-0.5 + 0.5*f);\n" +
        "  vec2 w12 = w1 + w2; vec2 p12 = (p1 + w2/w12)/size, p0 = (p1 - 1.0)/size, p3 = (p1 + 2.0)/size;\n" +
        "  vec3 c = (texture2DLod(t, vec2(p0.x, p0.y), 0.0).rgb*w0.x + texture2DLod(t, vec2(p12.x, p0.y), 0.0).rgb*w12.x\n" +
        "         + texture2DLod(t, vec2(p3.x, p0.y), 0.0).rgb*w3.x)*w0.y\n" +
        "         + (texture2DLod(t, vec2(p0.x, p12.y), 0.0).rgb*w0.x + texture2DLod(t, vec2(p12.x, p12.y), 0.0).rgb*w12.x\n" +
        "         + texture2DLod(t, vec2(p3.x, p12.y), 0.0).rgb*w3.x)*w12.y\n" +
        "         + (texture2DLod(t, vec2(p0.x, p3.y), 0.0).rgb*w0.x + texture2DLod(t, vec2(p12.x, p3.y), 0.0).rgb*w12.x\n" +
        "         + texture2DLod(t, vec2(p3.x, p3.y), 0.0).rgb*w3.x)*w3.y;\n" +
        "  return max(c, vec3(0.0));\n" +
        "}\n" +
        "vec3 magnified(sampler2D t, vec2 uv, vec2 gx, vec2 gy, vec2 size){\n" +
        "  vec3 hw = texture2DGradARB(t, uv, gx, gy).rgb;\n" +
        "  vec2 fx = gx*size, fy = gy*size;\n" +
        "  float rho2 = max(dot(fx, fx), dot(fy, fy));\n" +   // (texels per pixel)²
        "  if (rho2 >= 1.0) return hw;\n" +
        "  return mix(catmullRom(t, uv, size), hw, smoothstep(0.25, 1.0, rho2));\n" +
        "}\n" : "") +
        "void main(){\n" +
        "  vec2 P = gl_FragCoord.xy * uScale + uOff;\n" +
        "  vec2 P0 = P;\n" +
        "  if (uExact > 0.5){\n" +
        "    vec3 dl = uM * vec3(uO.xy + P*uO.z, -1.0);\n" +
        "    if (dl.z < 0.0){ P = dl.xy / (-dl.z*uTanA); float rl = length(P); if (rl > 1e4) P *= 1e4/rl; }\n" +
        "    else P = length(dl.xy) > 0.0 ? normalize(dl.xy)*1e4 : vec2(1e4, 0.0);\n" +
        "  }\n" +
        "  float r = length(P);\n" +
          // Off the disc and its air a body draws nothing, unless its rings may be there.
        "  bool inS = true;\n" +
          // The pixel's ray: its impact parameter b (radii), the surface point N it meets (at the
          // horizon if it misses), the direction V back to the eye and the cosine of the view angle
          // there. Orthographic: b = r and V = +z. Perspective (uTanA > 0): see Lens.ray.
        "  float b = r; vec3 V = vec3(0.0, 0.0, 1.0); vec3 N; float muV;\n" +
        "  if (uTanA > 0.0){\n" +
        "    vec2 T = P*uTanA; float s2 = dot(T, T); float inv = inversesqrt(1.0 + s2);\n" +
        "    V = vec3(-T*inv, inv);\n" +
        "    b = uK*sqrt(s2)*inv;\n" +
        "    if (b < 1.0){ muV = sqrt(max(0.0, 1.0 - b*b)); float t = uK*inv - muV; N = vec3(t*T*inv, uK - t*inv); }\n" +
        "    else { float sn = sqrt(max(s2*(1.0 + s2), 1e-30)); N = vec3(T/sn, s2/sn); muV = 0.0; }\n" +
        "  }\n" +
          // How much of the pixel the surface fills and how the air over it dims it (FT), the pixel's
          // opacity (A), and the light the sky adds along the view ray.
        "  vec3 FT; float A; vec3 sky = vec3(0.0);\n" +
        "  if (uHasAtmo == 1){\n" +
        "    if (b > 1.0 + uAtmoTop){ if (uRing == 0) discard; inS = false; }\n" +
        "    float c = atmoColumn(b);\n" +
        "    vec4 g = atmo(c, uAtmoDim.z);\n" +
        "    FT = g.rgb; A = g.a;\n" +
        "    if (uFan.x > 0.5 && uTanA > 0.0){\n" +
          // Each ray at its own scattering angle (SolarSystemSimulation.airAlongRay): Θ from the
          // Sun and the ray, φ about the ray from the Sun to its closest point to the centre.
        "      float lv = dot(uL, V);\n" +
        "      float th = acos(clamp(-lv, -1.0, 1.0));\n" +
        "      vec3 Pc = vec3(-V.xy*(uK*V.z), uK*(1.0 - V.z*V.z));\n" +
        "      vec3 Lp = uL - lv*V;\n" +
        "      float cp = dot(Pc, Lp), sp = length(cross(Pc, Lp));\n" +
        "      float row = (sp > 0.0 || cp != 0.0 ? atan(sp, cp) : 0.0) / PI * (uAtmoDim.z - 1.0);\n" +
        "      float u = clamp(th/uFan.z - uFan.y, 0.0, uFan.x - 1.0);\n" +
        "      float i0 = floor(u), i1 = min(i0 + 1.0, uFan.x - 1.0);\n" +
        "      float R = uAtmoDim.z + 3.0;\n" +
        "      sky = mix(atmo(c, i0*R + row).rgb, atmo(c, i1*R + row).rgb, u - i0);\n" +
        "    } else {\n" +
        "    float cphi = r > 1e-6 ? dot(P, uLs) / r : 1.0;\n" +
        "    sky = atmo(c, acos(clamp(cphi, -1.0, 1.0)) / PI * (uAtmoDim.z - 1.0)).rgb;\n" +
        "    }\n" +
        "  } else {\n" +
        "    float cov = clamp((1.0 - r) * uRad + 0.5, 0.0, 1.0);\n" +
        "    if (cov <= 0.0){ if (uRing == 0) discard; inS = false; }\n" +
        "    FT = vec3(cov); A = cov;\n" +
        "  }\n" +
        "  vec4 sunT = vec4(0.0);\n" +
        "  if (uSunOn == 1 && uHasAtmo == 1 && b > uSunB.x - uSunB.z && b < uSunB.y + uSunB.z) sunT = sunThrough(P);\n" +
        "  if (uTanA <= 0.0){\n" +
        "    if (r > 1.0) P /= r;\n" +
        "    float nz = sqrt(max(0.0, 1.0 - dot(P, P)));\n" +
        "    N = vec3(P.x, P.y, nz); muV = nz;\n" +
        "  }\n" +
        "  float lat = asin(clamp(dot(N, uPole), -1.0, 1.0));\n" +
        "  float lon = atan(dot(N, uB), dot(N, uA));\n" +
        "  float u = fract(0.5 + (lon - uSpin) / (2.0*PI));\n" +
        "  float v = 0.5 - lat/PI;\n" +
        "#ifdef GRAD\n" +
          // The pixel's true footprint on the map, with the longitude seam's wrap taken out.
        "  vec2 du = vec2(dFdx(u), dFdy(u)); du -= floor(du + 0.5);\n" +
        "  vec2 gx = vec2(du.x, dFdx(v)), gy = vec2(du.y, dFdy(v));\n" +
        "#define TEX(s, t) texture2DGradARB(s, t, gx, gy)\n" +
        "#define MAG(s, t, size) magnified(s, t, gx, gy, size)\n" +
        "#else\n" +
        "#define TEX(s, t) texture2D(s, t)\n" +
        "#define MAG(s, t, size) texture2D(s, t).rgb\n" +
        "#endif\n" +
          // A detail patch: its own coordinates here, and its weight, 1 inside and easing to 0 at
          // its edges (and outside it), so it joins the global maps without a seam.
        "  vec2 pt = vec2(0.0); float pw = 0.0;\n" +
        "  if (uPatchOn == 1){\n" +
        "    pt = vec2(fract(u - uPatchR.x)*uPatchR.z, (v - uPatchR.y)*uPatchR.w);\n" +
        "    vec2 e = clamp(min(pt, 1.0 - pt)*uPatchF, 0.0, 1.0);\n" +
        "    pw = smoothstep(0.0, 1.0, min(e.x, e.y));\n" +
        "  }\n" +
        "#ifdef GRAD\n" +
        "#define PTEX(s) texture2DGradARB(s, pt, gx*uPatchR.zw, gy*uPatchR.zw)\n" +
        "#define PMAG(s, size) magnified(s, pt, gx*uPatchR.zw, gy*uPatchR.zw, size)\n" +
        "#else\n" +
        "#define PTEX(s) texture2D(s, pt)\n" +
        "#define PMAG(s, size) texture2D(s, pt).rgb\n" +
        "#endif\n" +
        "  vec3 base = MAG(uDiffuse, vec2(u, v), uDiffSize);\n" +
        "  if (uPatchHasD == 1) base = mix(base, PMAG(uPatchD, uPatchDSize), pw);\n" +
        "  vec3 col;\n" +
        "  float ecl = 1.0;\n" +
        "  if (uEmissive == 1 && uSunLimb == 1){\n" +
          // The photosphere (SolarDisc): true radiance, limb darkening per channel, granulation.
        "    float cl = cos(lat), lo = lon - uSpin;\n" +
        "    col = sunLimb(muV) * (uSunL * sunGranulation(vec3(cl*cos(lo), cl*sin(lo), sin(lat)), muV, uRad));\n" +
        "  } else if (uEmissive == 1){\n" +
        "    col = base;\n" +
        "  } else {\n" +
        "    vec3 Nsh = N;\n" +
        "    if (uHasNormal == 1 || uPatchHasN == 1){\n" +
        "      vec3 east = normalize(cross(uPole, N));\n" +
        "      vec3 north = cross(N, east);\n" +
        "      vec3 nm = uHasNormal == 1 ? TEX(uNormal, vec2(u, v)).rgb * 2.0 - 1.0 : vec3(0.0, 0.0, 1.0);\n" +
        "      if (uPatchHasN == 1) nm = mix(nm, PTEX(uPatchN).rgb * 2.0 - 1.0, pw);\n" +
        "      Nsh = normalize(east*nm.x + north*nm.y + N*nm.z);\n" +
        "    }\n" +
        "    float mu = dot(Nsh, V);\n" +
        "    float d = max(0.0, dot(Nsh, uL));\n" +
        "    float sun = photometric(d, mu, uLunarL) * uPhaseA.x;\n" +
        "    float phot = sun;\n" +
            // The cast shadow takes the share of the Sun's disc the occluder hides; it dims sunlight only.
        "    ecl = uOccN > 0 ? eclipse(N) : 1.0;\n" +
        "    if (uRing == 1 && uRingShadow == 1) ecl *= ringShadow(N);\n" +
        "    sun *= ecl;\n" +
            // Through air, the direct sunlight is dimmed and reddened along its slant path, and the sky
            // adds diffuse light (Atmosphere: surface rows, by the cos of the Sun's zenith angle).
        "    vec3 tsun = vec3(1.0);\n" +
        "    vec3 light = vec3(sun);\n" +
        "    if (uHasAtmo == 1){\n" +
        "      float mc = muColumn(dot(N, uL));\n" +
        "      tsun = atmo(mc, uAtmoDim.z + 1.0).rgb;\n" +
        "      light = sun*tsun + atmo(mc, uAtmoDim.z + 2.0).rgb * ecl;\n" +
        "    }\n" +
        "    if (uUmbraOn == 1 && phot > 0.0) light += phot * umbraLight(N);\n" +
        "    if (uHasShine == 1) light += uShineRGB * photometric(max(0.0, dot(Nsh, uShineDir)), mu, uShineL) * uPhaseA.y;\n" +
        "    if (uEarth == 0){\n" +
        "      col = base*light;\n" +
        "      if (uHasSpec == 1 && d > 0.0){\n" +
        "        vec3 H = normalize(uL + V);\n" +
        "        float sp = pow(max(0.0, dot(Nsh, H)), 40.0) * TEX(uSpec, vec2(u, v)).r;\n" +
        "        col += vec3(sp) * tsun;\n" +
        "      }\n" +
        "    } else {\n" +
              // Earth: clouds over the surface, then light, then ocean glint and night lights.
        "      vec3 enc = toSrgb(base);\n" +
        "      vec3 s = base;\n" +
        "      float cloud = 0.0;\n" +
        "      if (uHasClouds == 1){\n" +
        "        float cu = fract(0.5 + (lon - uCloudSpin) / (2.0*PI));\n" +
        "        vec3 cp = MAG(uClouds, vec2(cu, v), uCloudSize);\n" +
                // The cloud map is a photo of white cloud over black: its linear value is the cover.
        "        cloud = clamp(((cp.r + cp.g + cp.b) / 3.0 - 0.0134) / 0.9866, 0.0, 1.0);\n" +
        "        s = mix(s, vec3(1.0), cloud);\n" +
        "      }\n" +
        "      col = s*light;\n" +
              // Sunglint (mirror of LinearLight.oceanGlint): Cox-Munk wave slopes, Fresnel of water.
              // Open water: the GEBCO mask, or (without it) blue map pixels.
        "      float water = uHasWater == 1 ? TEX(uWater, vec2(u, v)).r\n" +
        "                  : (enc.b > enc.r + 0.03137 && enc.b > enc.g + 0.01568 ? 1.0 : 0.0);\n" +
        "      if (uOceanGlint == 1 && sun > 0.0 && water > 0.0){\n" +
        "        vec3 H = normalize(uL + V);\n" +
        "        float ndoth = dot(N, H), ldoth = dot(uL, H);\n" +
        "        if (ndoth > 0.0 && ldoth > 0.0){\n" +
        "          float c2 = ndoth*ndoth, t = (1.0 - c2) / (c2*OCEAN_SLOPE2);\n" +
        "          float m = 1.0 - ldoth, m2 = m*m;\n" +
        "          float rho = 0.02 + 0.98*m2*m2*m;\n" +
        "          float g = rho*exp(-t)/OCEAN_SLOPE2 / (4.0*max(muV, 0.05)*c2*c2);\n" +
        "          col += g * water * (1.0 - cloud) * ecl * tsun;\n" +
        "        }\n" +
        "      }\n" +
        "      if (uHasNight == 1){\n" +
        "        float nightW = 1.0 - smoothstep2(0.02, 0.22, d);\n" +
        "        if (nightW > 0.001){\n" +
        "          nightW *= (1.0 - cloud*0.7);\n" +
        "          vec3 np = MAG(uNight, vec2(u, v), uNightSize);\n" +
        "          col += np * (" + (float) SolarSystemSimulation.NIGHT_GAIN + " * nightW / uIrr);\n" +
        "        }\n" +
        "      }\n" +
        "    }\n" +
        "  }\n" +
          // Values above white are kept: the display pass rolls them off.
        "  vec4 S = vec4((col*FT + sky*(r < 1.0 || uRing == 1 ? ecl : 1.0)) * (uPre*uIrr), A);\n" +
          // The Sun through the air, in place of the straight-line disc it hides (not sunlight
          // on the body: no uIrr).
        "  S.rgb += sunT.rgb*uPre; if (sunT.a > 0.0) S.a = 1.0;\n" +
        "  if (uRing == 1){\n" +
            // The rings: where this pixel's ray meets their plane, the slab's light and opacity there,
            // then the nearer of planet and rings over the other (mirror of drawSaturn).
        "    if (!inS) S = vec4(0.0);\n" +
        "    float zS = uTanA > 0.0 ? -length(N - vec3(0.0, 0.0, uK)) : N.z;\n" +
        "    vec3 q = vec3(P0, 0.0); float zR = 0.0, rmu = uMuV; bool rLit = uRingLit == 1;\n" +
        "    bool hit = uRingPlane == 1;\n" +
        "    if (hit && uTanA > 0.0){\n" +
        "      float dn = -dot(uPole, V);\n" +
        "      float tr = abs(dn) > 1e-12 ? -uPole.z*uK/dn : -1.0;\n" +
        "      hit = tr > 0.0;\n" +
        "      q = vec3(0.0, 0.0, uK) - tr*V; zR = -tr;\n" +
        "      rmu = max(1e-3, abs(dn)); rLit = uLDotPole*(-dn) > 0.0;\n" +
        "    } else if (hit){\n" +
        "      zR = -(P0.x*uPole.x + P0.y*uPole.y)/uPole.z; q.z = zR;\n" +
        "    }\n" +
        "    vec4 Rg = vec4(0.0);\n" +
        "    float rr = length(q);\n" +
        "    if (hit && rr >= uRingIn && rr <= uRingOut){\n" +
        "      vec4 lc = texture2D(uRingTex, vec2(((rr - uRingIn)*uRingScale + 0.5)/uRingN, 0.5));\n" +
        "      if (lc.a > 0.0){\n" +
        "        float tau = ringTau(lc.a);\n" +
        "        float ra = 1.0 - exp(-tau/rmu);\n" +   // opacity along the line of sight
        "        float rshade = 1.0;\n" +
        "        if (uEmissive == 0){\n" +
        "          rshade = uRefShade*ringReflect(tau, uMu0, rmu, rLit);\n" +
        "          float bb = dot(q, uL), disc = bb*bb - (dot(q, q) - 1.0);\n" +
        "          if (disc > 0.0 && bb < 0.0) rshade *= uRingFill;\n" +   // in the planet's shadow
        "        }\n" +
        "        Rg = vec4(lc.rgb*(rshade*ra*uPre*uIrr), ra);\n" +
        "      }\n" +
        "    }\n" +
        "    S = zS >= zR ? S + Rg*(1.0 - S.a) : Rg + S*(1.0 - Rg.a);\n" +
        "  }\n" +
        "  gl_FragColor = S;\n" +
        "}\n" +
        "";
    }

    /** The display curve (LinearLight.tone, then sRGB encoding), in GLSL. */
    private static final String DISPLAY_FUNCS =
        "const float KNEE = " + LinearLight.KNEE + ";\n" +
        "vec3 toDisplay(vec3 x){\n" +
        "  float w = 1.0 - KNEE;\n" +
        "  x = max(x, vec3(0.0));\n" +
        "  x = mix(x, KNEE + w*(1.0 - exp(-(x - KNEE)/w)), step(vec3(KNEE), x));\n" +
        "  vec3 hi = 1.055*pow(max(x, vec3(1e-10)), vec3(1.0/2.4)) - 0.055;\n" +
        "  return mix(12.92*x, hi, step(vec3(0.0031308), x));\n" +
        "}\n";

    /**
     * Display transform: the linear, high-range scene → 8-bit sRGB display values, premultiplied,
     * for laying over the rest of the frame. A pixel's light (premultiplied: partly covered limbs,
     * the glow of an atmosphere) is encoded as it is, which is exact over black space, and its
     * opacity raised to at least the encoded value so the result stays a valid premultiplied
     * colour (an atmosphere glows more than it hides). Mirror of the CPU path's
     * {@code SolarSystemSimulation.SphereShader.pixel}.
     */
    private static final String DISPLAY_FRAG =
        "#version 120\n" +
        "uniform sampler2D uHdr;\n" +
        "uniform vec2 uInvSize;\n" +
        "uniform float uExposure;\n" +
        DISPLAY_FUNCS +
        "void main(){\n" +
        "  vec4 c = texture2D(uHdr, gl_FragCoord.xy * uInvSize);\n" +
        "  vec3 d = toDisplay(c.rgb * uExposure);\n" +
        "  gl_FragColor = vec4(d, max(c.a, max(d.r, max(d.g, d.b))));\n" +
        "}\n";

    /**
     * Light meter: output pixel (i, j) sums L, L² and L³ (L = Rec. 709 luminance of the linear light)
     * over its uBlock-sized block of the frame. Mirror of the CPU path's sums in SphereShader.
     */
    private static final String METER_FRAG =
        "#version 120\n" +
        "uniform sampler2D uHdr;\n" +
        "uniform vec2 uInvSize, uBlock, uFrame;\n" +
        "void main(){\n" +
        "  vec2 o = floor(gl_FragCoord.xy) * uBlock;\n" +
        "  vec3 s = vec3(0.0);\n" +
        "  for (int j = 0; j < 64; j++) {\n" +
        "    if (float(j) >= uBlock.y) break;\n" +
        "    for (int i = 0; i < 64; i++) {\n" +
        "      if (float(i) >= uBlock.x) break;\n" +
        "      vec2 p = o + vec2(float(i), float(j)) + 0.5;\n" +
        "      if (p.x < uFrame.x && p.y < uFrame.y) {\n" +
        "        float L = dot(texture2D(uHdr, p * uInvSize).rgb, vec3(0.2126, 0.7152, 0.0722));\n" +
        "        s += vec3(L, L * L, L * L * L);\n" +
        "      }\n" +
        "    }\n" +
        "  }\n" +
        "  gl_FragColor = vec4(s, 1.0);\n" +
        "}\n";
}
