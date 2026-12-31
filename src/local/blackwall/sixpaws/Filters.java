package local.blackwall.sixpaws;

import java.nio.ByteBuffer;

/**
 * Pixel-buffer filters shared by the live preview path and the final-capture
 * save path, so what the viewfinder shows is exactly what gets saved.
 */
public final class Filters {
    public static final int NORMAL = 0;
    public static final int EDGES = 1;
    /** Leaves the pixels as in Normal. The double image goes on top on screen. */
    public static final int RANGEFINDER = 2;

    public static final String[] NAMES = {"Normal", "Edges", "Rangefinder"};

    // Reused between frames. Only the camera thread runs filters.
    private static int[] luminance = new int[0];
    private static int[] unzoomed = new int[0];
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

    /** Converts a YUV_420_888 camera frame to ARGB pixels, into out: the part of
     * the given size that starts at left, top. Those must be even. */
    public static void yuvToArgb(ByteBuffer y, int yRowStride, int yPixelStride,
                                 ByteBuffer u, ByteBuffer v, int uvRowStride, int uvPixelStride,
                                 int left, int top, int width, int height, int[] out) {
        // Copying each plane out in one go is much quicker than reading the
        // buffers a byte at a time.
        byte[] ys = yBytes = copy(y, yBytes);
        byte[] us = uBytes = copy(u, uBytes);
        byte[] vs = vBytes = copy(v, vBytes);
        for (int row = 0; row < height; row++) {
            int yAt = (top + row) * yRowStride + left * yPixelStride;
            int uvAt = ((top + row) / 2) * uvRowStride + left / 2 * uvPixelStride;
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

    /** Digital zoom: enlarges the middle to fill the picture, in place. */
    static void enlarge(int[] pixels, int width, int height, float zoom) {
        if (unzoomed.length < pixels.length) {
            unzoomed = new int[pixels.length];
        }
        int[] from = unzoomed;
        System.arraycopy(pixels, 0, from, 0, pixels.length);
        // Positions are in 1/256 of a pixel, measured between pixel centers.
        int[] columns = new int[width];
        for (int x = 0; x < width; x++) {
            columns[x] = source(x, width, zoom);
        }
        for (int y = 0; y < height; y++) {
            int fromY = source(y, height, zoom);
            int row = (fromY >> 8) * width;
            int down = fromY & 0xFF;
            for (int x = 0; x < width; x++) {
                int at = row + (columns[x] >> 8);
                int right = columns[x] & 0xFF;
                int a = (256 - right) * (256 - down), b = right * (256 - down);
                int c = (256 - right) * down, d = right * down;
                int p1 = from[at], p2 = from[at + 1], p3 = from[at + width], p4 = from[at + width + 1];
                int r = ((p1 >>> 16) & 0xFF) * a + ((p2 >>> 16) & 0xFF) * b
                        + ((p3 >>> 16) & 0xFF) * c + ((p4 >>> 16) & 0xFF) * d;
                int g = ((p1 >>> 8) & 0xFF) * a + ((p2 >>> 8) & 0xFF) * b
                        + ((p3 >>> 8) & 0xFF) * c + ((p4 >>> 8) & 0xFF) * d;
                int bl = (p1 & 0xFF) * a + (p2 & 0xFF) * b + (p3 & 0xFF) * c + (p4 & 0xFF) * d;
                pixels[y * width + x] = 0xFF000000 | (r >> 16) << 16 | (g >> 16) << 8 | bl >> 16;
            }
        }
    }

    private static int source(int at, int size, float zoom) {
        float position = (at + 0.5f - size / 2f) / zoom + size / 2f - 0.5f;
        return Math.max(0, Math.min((size - 1) * 256 - 1, Math.round(position * 256)));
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

    /** Lays a partly see-through picture over the pixels at left, top. */
    static void overlay(int[] pixels, int width, int[] over, int left, int top, int overWidth, int overHeight) {
        for (int row = 0; row < overHeight; row++) {
            int at = (top + row) * width + left;
            int from = row * overWidth;
            for (int end = from + overWidth; from < end; from++, at++) {
                int o = over[from];
                int alpha = o >>> 24;
                if (alpha == 255) {
                    pixels[at] = o;
                } else if (alpha != 0) {
                    int p = pixels[at];
                    int rest = 255 - alpha;
                    pixels[at] = 0xFF000000
                            | ((((o >>> 16) & 0xFF) * alpha + ((p >>> 16) & 0xFF) * rest) / 255 << 16)
                            | ((((o >>> 8) & 0xFF) * alpha + ((p >>> 8) & 0xFF) * rest) / 255 << 8)
                            | (((o & 0xFF) * alpha + (p & 0xFF) * rest) / 255);
                }
            }
        }
    }

    /** Converts to video color (BT.709, limited range) with one U and V for
     * every 2x2 pixels. Width and height must be even. */
    static void argbToYuv(int[] pixels, int width, int height, byte[] y, byte[] u, byte[] v) {
        // The weights are out of 65536.
        for (int i = 0; i < width * height; i++) {
            int p = pixels[i];
            int r = (p >>> 16) & 0xFF, g = (p >>> 8) & 0xFF, b = p & 0xFF;
            y[i] = (byte) ((11966 * r + 40254 * g + 4064 * b + (16 << 16) + 32768) >> 16);
        }
        int to = 0;
        for (int row = 0; row < height; row += 2) {
            int at = row * width;
            for (int end = at + width; at < end; at += 2) {
                int p1 = pixels[at], p2 = pixels[at + 1], p3 = pixels[at + width], p4 = pixels[at + width + 1];
                int r = ((p1 >>> 16) & 0xFF) + ((p2 >>> 16) & 0xFF) + ((p3 >>> 16) & 0xFF) + ((p4 >>> 16) & 0xFF);
                int g = ((p1 >>> 8) & 0xFF) + ((p2 >>> 8) & 0xFF) + ((p3 >>> 8) & 0xFF) + ((p4 >>> 8) & 0xFF);
                int b = (p1 & 0xFF) + (p2 & 0xFF) + (p3 & 0xFF) + (p4 & 0xFF);
                u[to] = (byte) ((-6596 * r - 22189 * g + 28785 * b + (128 << 18) + 131072) >> 18);
                v[to++] = (byte) ((28784 * r - 26145 * g - 2639 * b + (128 << 18) + 131072) >> 18);
            }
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
