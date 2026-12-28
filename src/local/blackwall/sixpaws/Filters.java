package local.blackwall.sixpaws;

/**
 * Pixel-buffer filters shared by the live preview path and the final-capture
 * save path, so what the viewfinder shows is exactly what gets saved.
 */
public final class Filters {
    public static final int NORMAL = 0;
    public static final int EDGES = 1;
    public static final int CURVES = 2;

    public static final String[] NAMES = {"Normal", "Edges", "Curves"};

    private Filters() {
    }

    public static int[] apply(int filterId, int[] src, int width, int height,
                               float intensity, float edgeFrequency,
                               int[] masterLut, int[] rLut, int[] gLut, int[] bLut) {
        switch (filterId) {
            case EDGES:
                return edges(src, width, height, intensity, edgeFrequency);
            case CURVES:
                return curves(src, width, height, intensity, masterLut, rLut, gLut, bLut);
            case NORMAL:
            default:
                return src;
        }
    }

    private static int clamp(int v) {
        return v < 0 ? 0 : (v > 255 ? 255 : v);
    }

    private static int luminance(int r, int g, int b) {
        return (77 * r + 150 * g + 29 * b) >> 8;
    }

    /** Fast per-pixel RGB + brightness curve: the intensity slider drives a
     * baseline S-curve + warm/cool tint, then the user-drawn R/G/B curves are
     * applied, then the user-drawn master (RGB) curve on top. */
    private static int[] curves(int[] src, int width, int height, float intensity,
                                 int[] masterLut, int[] rLut, int[] gLut, int[] bLut) {
        int[] baseLut = new int[256];
        float blend = Math.max(0f, Math.min(1f, intensity));
        int tint = Math.round(blend * 10f);
        for (int i = 0; i < 256; i++) {
            float t = i / 255f;
            float s = t * t * (3f - 2f * t);
            float eased = t + (s - t) * blend;
            baseLut[i] = clamp(Math.round(eased * 255f));
        }
        int[] dst = new int[src.length];
        for (int i = 0; i < src.length; i++) {
            int p = src[i];
            int a = p & 0xFF000000;
            int r = clamp(baseLut[(p >>> 16) & 0xFF] + tint);
            int g = baseLut[(p >>> 8) & 0xFF];
            int b = clamp(baseLut[p & 0xFF] - tint * 2 / 3);
            r = masterLut[rLut[r]];
            g = masterLut[gLut[g]];
            b = masterLut[bLut[b]];
            dst[i] = a | (r << 16) | (g << 8) | b;
        }
        return dst;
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
