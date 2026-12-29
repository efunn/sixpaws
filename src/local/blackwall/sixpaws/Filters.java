package local.blackwall.sixpaws;

import java.nio.ByteBuffer;

/**
 * Pixel-buffer filters shared by the live preview path and the final-capture
 * save path, so what the viewfinder shows is exactly what gets saved.
 */
public final class Filters {
    public static final int NORMAL = 0;
    public static final int EDGES = 1;

    public static final String[] NAMES = {"Normal", "Edges"};

    // Reused between frames. Only the camera thread runs filters.
    private static int[] luminance = new int[0];
    private static byte[] yBytes = new byte[0];
    private static byte[] uBytes = new byte[0];
    private static byte[] vBytes = new byte[0];

    /** What each 0-255 V or U value adds to red or blue. */
    private static final int[] V_TO_RED = new int[256];
    private static final int[] U_TO_BLUE = new int[256];

    static {
        for (int i = 0; i < 256; i++) {
            V_TO_RED[i] = (int) Math.floor(1.370705f * (i - 128));
            U_TO_BLUE[i] = (int) Math.floor(1.732446f * (i - 128));
        }
    }

    private Filters() {
    }

    /** Converts a YUV_420_888 camera frame to ARGB pixels, into out. */
    public static void yuvToArgb(ByteBuffer y, int yRowStride, int yPixelStride,
                                 ByteBuffer u, ByteBuffer v, int uvRowStride, int uvPixelStride,
                                 int width, int height, int[] out) {
        // Copying each plane out in one go is much quicker than reading the
        // buffers a byte at a time.
        byte[] ys = yBytes = copy(y, yBytes);
        byte[] us = uBytes = copy(u, uBytes);
        byte[] vs = vBytes = copy(v, vBytes);
        for (int row = 0; row < height; row++) {
            int yAt = row * yRowStride;
            int uvAt = (row / 2) * uvRowStride;
            int at = row * width;
            int end = at + width;
            while (at < end) {
                // Each pair of pixels shares one color sample.
                int uVal = us[uvAt] & 0xFF;
                int vVal = vs[uvAt] & 0xFF;
                uvAt += uvPixelStride;
                int addRed = V_TO_RED[vVal];
                int addBlue = U_TO_BLUE[uVal];
                // Rounds down; the 1024 keeps the number being cut off positive.
                int addGreen = (int) (1024f - 0.337633f * (uVal - 128) - 0.698001f * (vVal - 128)) - 1024;
                for (int i = 0; i < 2 && at < end; i++) {
                    int yVal = ys[yAt] & 0xFF;
                    yAt += yPixelStride;
                    out[at++] = 0xFF000000 | (clamp(yVal + addRed) << 16)
                            | (clamp(yVal + addGreen) << 8) | clamp(yVal + addBlue);
                }
            }
        }
    }

    private static byte[] copy(ByteBuffer from, byte[] reuse) {
        int size = from.remaining();
        byte[] to = reuse.length >= size ? reuse : new byte[size];
        from.get(to, 0, size);
        return to;
    }

    /** Changes the pixels in place. The user's curves go on first in every
     * mode, so in Edges they also change which edges get picked up. */
    public static void apply(int filterId, int[] pixels, int width, int height,
                               float intensity, float edgeFrequency,
                               int[] masterLut, int[] rLut, int[] gLut, int[] bLut) {
        curves(pixels, masterLut, rLut, gLut, bLut);
        if (filterId == EDGES) {
            edges(pixels, width, height, intensity, edgeFrequency);
        }
    }

    private static int clamp(int v) {
        return v < 0 ? 0 : (v > 255 ? 255 : v);
    }

    /** Applies the R/G/B curves, then the master curve on top, in place.
     * Untouched curves are straight lines and change nothing. */
    private static void curves(int[] pixels, int[] masterLut, int[] rLut, int[] gLut, int[] bLut) {
        int[] r = new int[256], g = new int[256], b = new int[256];
        boolean unchanged = true;
        for (int i = 0; i < 256; i++) {
            r[i] = masterLut[rLut[i]];
            g[i] = masterLut[gLut[i]];
            b[i] = masterLut[bLut[i]];
            unchanged &= r[i] == i && g[i] == i && b[i] == i;
        }
        if (unchanged) {
            return;
        }
        for (int i = 0; i < pixels.length; i++) {
            int p = pixels[i];
            pixels[i] = (p & 0xFF000000) | (r[(p >>> 16) & 0xFF] << 16)
                    | (g[(p >>> 8) & 0xFF] << 8) | b[p & 0xFF];
        }
    }

    /** Edge magnitude (Manhattan-distance Sobel approximation, no sqrt) drawn
     * bright over a dimmed base image, in place. Intensity scales how strongly
     * edges stand out; frequency scales how far apart the sampled neighbors are,
     * which shifts detection from fine/high-frequency edges (small step) to
     * broad/low-frequency transitions (large step). */
    private static void edges(int[] pixels, int width, int height, float intensity, float frequency) {
        // Brightness once per pixel up front, instead of again for each neighbor.
        if (luminance.length < pixels.length) {
            luminance = new int[pixels.length];
        }
        int[] lum = luminance;
        for (int i = 0; i < pixels.length; i++) {
            int p = pixels[i];
            lum[i] = (77 * ((p >>> 16) & 0xFF) + 150 * ((p >>> 8) & 0xFF) + 29 * (p & 0xFF)) >> 8;
        }
        float scale = 0.4f + Math.max(0f, Math.min(1f, intensity)) * 2.6f;
        int step = 1 + Math.round(Math.max(0f, Math.min(1f, frequency)) * 3f);
        for (int y = 0; y < height; y++) {
            boolean rowInside = y >= step && y + step < height;
            int row = y * width;
            for (int x = 0; x < width; x++) {
                int at = row + x;
                int mag = 0;
                if (rowInside && x >= step && x + step < width) {
                    int above = at - step * width;
                    int below = at + step * width;
                    int topLeft = lum[above - step], topRight = lum[above + step];
                    int bottomLeft = lum[below - step], bottomRight = lum[below + step];
                    int gx = topRight - topLeft + 2 * (lum[at + step] - lum[at - step]) + bottomRight - bottomLeft;
                    int gy = bottomLeft - topLeft + 2 * (lum[below] - lum[above]) + bottomRight - topRight;
                    mag = Math.min(255, (int) (((Math.abs(gx) + Math.abs(gy)) >> 1) * scale + 0.5f));
                }
                int p = pixels[at];
                int r = Math.min(255, ((((p >>> 16) & 0xFF) * 77) >> 8) + mag);
                int g = Math.min(255, ((((p >>> 8) & 0xFF) * 77) >> 8) + mag);
                int b = Math.min(255, (((p & 0xFF) * 77) >> 8) + mag);
                pixels[at] = (p & 0xFF000000) | (r << 16) | (g << 8) | b;
            }
        }
    }
}
