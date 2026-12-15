import java.awt.image.BufferedImage;
import java.awt.image.DataBufferByte;
import java.awt.image.DataBufferInt;
import java.awt.image.Raster;

/**
 * Whole-image pixel reads. {@link BufferedImage#getRGB(int, int, int, int, int[], int, int)}
 * converts every pixel through the image's colour model one call at a time, which on the
 * byte-interleaved rasters ImageIO decodes JPEGs into takes seconds for an 8K map. For the
 * plain sRGB layouts the decoders produce, {@link #argb} reads the raster's bytes directly,
 * in parallel rows, and gives exactly what {@code getRGB} would; any other image goes through
 * {@code getRGB}.
 */
final class Pixels {
    private Pixels() { }

    /** The image's pixels as packed ARGB, row-major from the top: the same values as {@code getRGB}. */
    static int[] argb(BufferedImage img) {
        int w = img.getWidth(), h = img.getHeight();
        Raster r = img.getRaster();
        int type = img.getType();
        int px = switch (type) {
            case BufferedImage.TYPE_3BYTE_BGR -> 3;
            case BufferedImage.TYPE_4BYTE_ABGR -> 4;
            case BufferedImage.TYPE_INT_RGB, BufferedImage.TYPE_INT_ARGB -> 1;
            default -> 0;
        };
        // Only a raster that is the whole of a tightly packed buffer is read directly.
        if (!(px > 0 && plain(r, w, px))) type = BufferedImage.TYPE_CUSTOM;
        int[] out = new int[w * h];
        switch (type) {
            case BufferedImage.TYPE_3BYTE_BGR -> {
                byte[] b = ((DataBufferByte) r.getDataBuffer()).getData();
                SolarSystemSimulation.parallelRows(0, h, w, (y0, y1) -> {
                    for (int y = y0; y < y1; y++)
                        for (int x = 0, i = y * w, s = i * 3; x < w; x++, i++, s += 3)
                            out[i] = 0xFF000000 | (b[s + 2] & 0xFF) << 16 | (b[s + 1] & 0xFF) << 8 | (b[s] & 0xFF);
                });
            }
            case BufferedImage.TYPE_4BYTE_ABGR -> {
                byte[] b = ((DataBufferByte) r.getDataBuffer()).getData();
                SolarSystemSimulation.parallelRows(0, h, w, (y0, y1) -> {
                    for (int y = y0; y < y1; y++)
                        for (int x = 0, i = y * w, s = i * 4; x < w; x++, i++, s += 4)
                            out[i] = (b[s] & 0xFF) << 24 | (b[s + 3] & 0xFF) << 16 | (b[s + 2] & 0xFF) << 8 | (b[s + 1] & 0xFF);
                });
            }
            case BufferedImage.TYPE_INT_RGB -> {
                int[] p = ((DataBufferInt) r.getDataBuffer()).getData();
                SolarSystemSimulation.parallelRows(0, h, w, (y0, y1) -> {
                    for (int i = y0 * w, e = y1 * w; i < e; i++) out[i] = 0xFF000000 | p[i];
                });
            }
            case BufferedImage.TYPE_INT_ARGB -> {
                int[] p = ((DataBufferInt) r.getDataBuffer()).getData();
                System.arraycopy(p, 0, out, 0, w * h);
            }
            default -> img.getRGB(0, 0, w, h, out, 0, w);
        }
        return out;
    }

    /** True if {@code r} is the whole of a one-bank buffer, {@code px} elements a pixel, rows packed tight. */
    private static boolean plain(Raster r, int w, int px) {
        if (r.getMinX() != 0 || r.getMinY() != 0 || r.getParent() != null
                || r.getSampleModelTranslateX() != 0 || r.getSampleModelTranslateY() != 0
                || r.getDataBuffer().getNumBanks() != 1 || r.getDataBuffer().getOffset() != 0) return false;
        if (r.getSampleModel() instanceof java.awt.image.ComponentSampleModel c)
            return px > 1 && c.getPixelStride() == px && c.getScanlineStride() == w * px;
        if (r.getSampleModel() instanceof java.awt.image.SinglePixelPackedSampleModel s)
            return px == 1 && s.getScanlineStride() == w;
        return false;
    }
}
