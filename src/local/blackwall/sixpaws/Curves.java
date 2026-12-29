package local.blackwall.sixpaws;

import java.util.ArrayList;
import java.util.List;

/**
 * One set of curves: the control points for each channel (master/R/G/B) and
 * the 256-entry lookup table each one works out to. Can be turned into text and
 * back, for saving.
 */
public final class Curves {
    public static final int CHANNELS = 4;
    public static final int MAX_POINTS = 6;
    /** Straight lines, which change nothing. */
    public static final String STRAIGHT = new Curves().encode();

    /** Points are {x, y}, ordered by x. */
    final List<float[]>[] points;
    final int[][] lut = new int[CHANNELS][256];
    /** The same before rounding, for drawing: whole levels are several pixels
     * apart on screen, which shows as steps where a curve is nearly flat. */
    final float[][] smooth = new float[CHANNELS][256];

    @SuppressWarnings("unchecked")
    public Curves() {
        points = new List[CHANNELS];
        for (int c = 0; c < CHANNELS; c++) {
            reset(c);
        }
    }

    void reset(int c) {
        points[c] = new ArrayList<>();
        points[c].add(new float[]{0f, 0f});
        points[c].add(new float[]{255f, 255f});
        rebuildLut(c);
    }

    /** Whether a channel is the plain line it started as. */
    boolean isStraight(int c) {
        float[] first = points[c].get(0);
        float[] last = points[c].get(1);
        return points[c].size() == 2 && first[0] == 0f && first[1] == 0f && last[0] == 255f && last[1] == 255f;
    }

    /** "x,y;x,y|x,y;x,y|..." with one group per channel. */
    public String encode() {
        StringBuilder out = new StringBuilder();
        for (int c = 0; c < CHANNELS; c++) {
            if (c > 0) {
                out.append('|');
            }
            for (int i = 0; i < points[c].size(); i++) {
                float[] p = points[c].get(i);
                out.append(i > 0 ? ";" : "").append(p[0]).append(',').append(p[1]);
            }
        }
        return out.toString();
    }

    /** Returns null if the text isn't a usable set of curves. */
    public static Curves decode(String text) {
        if (text == null) {
            return null;
        }
        String[] channels = text.split("\\|");
        if (channels.length != CHANNELS) {
            return null;
        }
        Curves curves = new Curves();
        try {
            for (int c = 0; c < CHANNELS; c++) {
                List<float[]> decoded = new ArrayList<>();
                float lastX = 0f;
                for (String pair : channels[c].split(";")) {
                    String[] xy = pair.split(",");
                    float x = Float.parseFloat(xy[0]);
                    float y = Float.parseFloat(xy[1]);
                    if (!(x >= lastX && x <= 255f && y >= 0f && y <= 255f)) {
                        return null;
                    }
                    lastX = x;
                    decoded.add(new float[]{x, y});
                }
                if (decoded.size() < 2 || decoded.size() > MAX_POINTS) {
                    return null;
                }
                curves.points[c] = decoded;
                curves.rebuildLut(c);
            }
        } catch (NumberFormatException | ArrayIndexOutOfBoundsException e) {
            return null;
        }
        return curves;
    }

    private static float clamp(float v, float lo, float hi) {
        return Math.max(lo, Math.min(v, hi));
    }

    /** Piecewise cubic Hermite spline using secant-based tangents: with just
     * the two default endpoints this degenerates to an exact straight line
     * (unlike a naive Catmull-Rom with duplicated phantom points, which bows
     * the "straight" line slightly). Inputs outside the first/last point's x
     * hold flat at that point's y — that's the black/white clipping. */
    void rebuildLut(int c) {
        List<float[]> points = this.points[c];
        int n = points.size();
        int[] table = lut[c];

        float[] slopes = new float[n - 1];
        for (int i = 0; i < n - 1; i++) {
            float dx = points.get(i + 1)[0] - points.get(i)[0];
            slopes[i] = dx > 0.0001f ? (points.get(i + 1)[1] - points.get(i)[1]) / dx : 0f;
        }
        float[] tangents = new float[n];
        for (int i = 0; i < n; i++) {
            if (i == 0) {
                tangents[i] = slopes[0];
            } else if (i == n - 1) {
                tangents[i] = slopes[n - 2];
            } else {
                tangents[i] = (slopes[i - 1] + slopes[i]) / 2f;
            }
        }

        float minX = points.get(0)[0];
        float maxX = points.get(n - 1)[0];
        for (int x = 0; x <= 255; x++) {
            float y;
            if (x <= minX) {
                y = points.get(0)[1];
            } else if (x >= maxX) {
                y = points.get(n - 1)[1];
            } else {
                int seg = 0;
                while (seg < n - 2 && points.get(seg + 1)[0] < x) {
                    seg++;
                }
                float[] p1 = points.get(seg);
                float[] p2 = points.get(seg + 1);
                float dx = p2[0] - p1[0];
                float t = dx > 0.0001f ? (x - p1[0]) / dx : 0f;
                y = hermite(p1[1], p2[1], tangents[seg] * dx, tangents[seg + 1] * dx, t);
            }
            smooth[c][x] = clamp(y, 0f, 255f);
            table[x] = Math.round(smooth[c][x]);
        }
    }

    private static float hermite(float y1, float y2, float m1, float m2, float t) {
        float t2 = t * t;
        float t3 = t2 * t;
        float h00 = 2 * t3 - 3 * t2 + 1;
        float h10 = t3 - 2 * t2 + t;
        float h01 = -2 * t3 + 3 * t2;
        float h11 = t3 - t2;
        return h00 * y1 + h10 * m1 + h01 * y2 + h11 * m2;
    }
}
