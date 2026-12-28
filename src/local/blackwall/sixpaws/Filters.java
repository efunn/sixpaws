package local.blackwall.sixpaws;

/**
 * Pixel-buffer filters shared by the live preview path and the final-capture
 * save path, so what the viewfinder shows is exactly what gets saved.
 */
public final class Filters {
    public static final int NORMAL = 0;
    public static final int EDGES = 1;

    public static final String[] NAMES = {"Normal", "Edges"};

    private Filters() {
    }

    /** The user's curves go on first in every mode, so in Edges they also
     * change which edges get picked up. */
    public static int[] apply(int filterId, int[] src, int width, int height,
                               float intensity, float edgeFrequency,
                               int[] masterLut, int[] rLut, int[] gLut, int[] bLut) {
        curves(src, masterLut, rLut, gLut, bLut);
        if (filterId == EDGES) {
            return edges(src, width, height, intensity, edgeFrequency);
        }
        return src;
    }

    private static int clamp(int v) {
        return v < 0 ? 0 : (v > 255 ? 255 : v);
    }

    private static int luminance(int r, int g, int b) {
        return (77 * r + 150 * g + 29 * b) >> 8;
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
     * bright over a dimmed base image. Intensity scales how strongly edges
     * stand out; frequency scales how far apart the sampled neighbors are,
     * which shifts detection from fine/high-frequency edges (small step) to
     * broad/low-frequency transitions (large step). */
    private static int[] edges(int[] src, int width, int height, float intensity, float frequency) {
        int[] dst = new int[src.length];
        int[] sx = {-1, 0, 1, -2, 0, 2, -1, 0, 1};
        int[] sy = {-1, -2, -1, 0, 0, 0, 1, 2, 1};
        float scale = 0.4f + Math.max(0f, Math.min(1f, intensity)) * 2.6f;
        int step = 1 + Math.round(Math.max(0f, Math.min(1f, frequency)) * 3f);
        for (int y = 0; y < height; y++) {
            int row = y * width;
            for (int x = 0; x < width; x++) {
                int p = src[row + x];
                int a = p & 0xFF000000;
                int r = (p >>> 16) & 0xFF, g = (p >>> 8) & 0xFF, b = p & 0xFF;
                int mag;
                if (x - step < 0 || y - step < 0 || x + step >= width || y + step >= height) {
                    mag = 0;
                } else {
                    int gx = 0, gy = 0, i = 0;
                    for (int ky = -1; ky <= 1; ky++) {
                        int nrow = (y + ky * step) * width;
                        for (int kx = -1; kx <= 1; kx++) {
                            int np = src[nrow + x + kx * step];
                            int lum = luminance((np >>> 16) & 0xFF, (np >>> 8) & 0xFF, np & 0xFF);
                            gx += lum * sx[i];
                            gy += lum * sy[i];
                            i++;
                        }
                    }
                    mag = clamp(Math.round(((Math.abs(gx) + Math.abs(gy)) >> 1) * scale));
                }
                int nr = clamp(((r * 77) >> 8) + mag);
                int ng = clamp(((g * 77) >> 8) + mag);
                int nb = clamp(((b * 77) >> 8) + mag);
                dst[row + x] = a | (nr << 16) | (ng << 8) | nb;
            }
        }
        return dst;
    }
}
