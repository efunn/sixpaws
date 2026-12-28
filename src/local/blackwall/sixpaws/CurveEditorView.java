package local.blackwall.sixpaws;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.view.MotionEvent;
import android.view.View;

import java.util.ArrayList;
import java.util.List;

/**
 * A small Photoshop-style curve editor: tap to add a control point, drag to
 * move one. Four independent channels (master/R/G/B) are tracked at once so
 * switching tabs doesn't lose work on the others; each channel's 256-entry
 * lookup table is kept up to date as points move and handed to the listener.
 * The two end points can be dragged horizontally as well as vertically, which
 * is how you clip blacks/whites: pulling the black point right (or the white
 * point left) flattens everything beyond it to pure black (or white).
 */
public final class CurveEditorView extends View {
    public static final int MASTER = 0;
    public static final int RED = 1;
    public static final int GREEN = 2;
    public static final int BLUE = 3;

    private static final int MAX_POINTS = 6;
    private static final float TOUCH_SLOP_PX = 48f;

    private final List<float[]>[] channelPoints;
    private final int[][] lut = new int[4][256];
    private int channel = MASTER;
    private int draggingIndex = -1;

    private final Paint gridPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint diagonalPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint curvePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pointPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path curvePath = new Path();
    private final float padding;

    @SuppressWarnings("unchecked")
    public CurveEditorView(Context context) {
        super(context);
        padding = 10 * context.getResources().getDisplayMetrics().density;

        channelPoints = new List[4];
        for (int c = 0; c < 4; c++) {
            channelPoints[c] = defaultPoints();
            rebuildLut(c);
        }

        gridPaint.setColor(Color.argb(60, 255, 255, 255));
        gridPaint.setStrokeWidth(1f);
        diagonalPaint.setColor(Color.argb(90, 255, 255, 255));
        diagonalPaint.setStrokeWidth(1.5f);
        curvePaint.setStyle(Paint.Style.STROKE);
        curvePaint.setStrokeWidth(4f);
        pointPaint.setStyle(Paint.Style.FILL);
        pointPaint.setColor(Color.WHITE);
    }

    private static List<float[]> defaultPoints() {
        List<float[]> points = new ArrayList<>();
        points.add(new float[]{0f, 0f});
        points.add(new float[]{255f, 255f});
        return points;
    }

    public void setChannel(int channel) {
        this.channel = channel;
        invalidate();
    }

    public int[] getLut(int channel) {
        return lut[channel];
    }

    public void resetChannel(int channel) {
        channelPoints[channel] = defaultPoints();
        rebuildLut(channel);
        invalidate();
    }

    public static int channelColor(int c) {
        switch (c) {
            case RED:
                return Color.rgb(233, 68, 58);
            case GREEN:
                return Color.rgb(72, 180, 97);
            case BLUE:
                return Color.rgb(74, 150, 230);
            case MASTER:
            default:
                return Color.WHITE;
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        float plotSize = Math.min(getWidth(), getHeight()) - 2 * padding;
        if (plotSize <= 0) {
            return true;
        }
        float dataX = clamp((event.getX() - padding) / plotSize * 255f, 0f, 255f);
        float dataY = clamp(255f - (event.getY() - padding) / plotSize * 255f, 0f, 255f);
        List<float[]> points = channelPoints[channel];

        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                int nearest = -1;
                float nearestDist = Float.MAX_VALUE;
                for (int i = 0; i < points.size(); i++) {
                    float[] p = points.get(i);
                    float sx = padding + p[0] / 255f * plotSize;
                    float sy = padding + (255f - p[1]) / 255f * plotSize;
                    float dist = (float) Math.hypot(sx - event.getX(), sy - event.getY());
                    if (dist < nearestDist) {
                        nearestDist = dist;
                        nearest = i;
                    }
                }
                if (nearest >= 0 && nearestDist <= TOUCH_SLOP_PX) {
                    draggingIndex = nearest;
                } else if (points.size() < MAX_POINTS) {
                    float[] newPoint = {dataX, dataY};
                    int insertAt = points.size();
                    for (int i = 0; i < points.size(); i++) {
                        if (points.get(i)[0] > dataX) {
                            insertAt = i;
                            break;
                        }
                    }
                    points.add(insertAt, newPoint);
                    draggingIndex = insertAt;
                } else {
                    draggingIndex = -1;
                }
                applyDrag(dataX, dataY);
                return true;
            }
            case MotionEvent.ACTION_MOVE:
                applyDrag(dataX, dataY);
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                draggingIndex = -1;
                return true;
            default:
                return true;
        }
    }

    private void applyDrag(float dataX, float dataY) {
        if (draggingIndex < 0) {
            return;
        }
        List<float[]> points = channelPoints[channel];
        float[] point = points.get(draggingIndex);
        if (draggingIndex == 0) {
            // Black point: can slide right to clip shadows, but not past the
            // next point.
            float hi = points.size() > 1 ? points.get(1)[0] - 1f : 254f;
            point[0] = clamp(dataX, 0f, Math.max(0f, hi));
            point[1] = dataY;
        } else if (draggingIndex == points.size() - 1) {
            // White point: can slide left to clip highlights, but not past
            // the previous point.
            float lo = points.size() > 1 ? points.get(points.size() - 2)[0] + 1f : 1f;
            point[0] = clamp(dataX, Math.min(255f, lo), 255f);
            point[1] = dataY;
        } else {
            float lo = points.get(draggingIndex - 1)[0] + 1f;
            float hi = points.get(draggingIndex + 1)[0] - 1f;
            point[0] = clamp(dataX, lo, Math.max(lo, hi));
            point[1] = dataY;
        }
        rebuildLut(channel);
        invalidate();
    }

    private static float clamp(float v, float lo, float hi) {
        return Math.max(lo, Math.min(v, hi));
    }

    /** Piecewise cubic Hermite spline using secant-based tangents: with just
     * the two default endpoints this degenerates to an exact straight line
     * (unlike a naive Catmull-Rom with duplicated phantom points, which bows
     * the "straight" line slightly). Inputs outside the first/last point's x
     * hold flat at that point's y — that's the black/white clipping. */
    private void rebuildLut(int c) {
        List<float[]> points = channelPoints[c];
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
            table[x] = Math.round(clamp(y, 0f, 255f));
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

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float plotSize = Math.min(getWidth(), getHeight()) - 2 * padding;
        if (plotSize <= 0) {
            return;
        }
        for (int i = 1; i < 4; i++) {
            float f = padding + plotSize * i / 4f;
            canvas.drawLine(f, padding, f, padding + plotSize, gridPaint);
            canvas.drawLine(padding, f, padding + plotSize, f, gridPaint);
        }
        canvas.drawLine(padding, padding + plotSize, padding + plotSize, padding, diagonalPaint);

        // Draw every channel so you can see how they relate while editing
        // one; the inactive ones are faded out rather than hidden.
        for (int c = 0; c < 4; c++) {
            int color = channelColor(c);
            curvePaint.setColor(color);
            curvePaint.setAlpha(c == channel ? 255 : 70);
            curvePath.reset();
            int[] table = lut[c];
            for (int x = 0; x <= 255; x++) {
                float sx = padding + x / 255f * plotSize;
                float sy = padding + (255f - table[x]) / 255f * plotSize;
                if (x == 0) {
                    curvePath.moveTo(sx, sy);
                } else {
                    curvePath.lineTo(sx, sy);
                }
            }
            canvas.drawPath(curvePath, curvePaint);
        }

        for (float[] p : channelPoints[channel]) {
            float sx = padding + p[0] / 255f * plotSize;
            float sy = padding + (255f - p[1]) / 255f * plotSize;
            canvas.drawCircle(sx, sy, 7f, pointPaint);
        }
    }
}
