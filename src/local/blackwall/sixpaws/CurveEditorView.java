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
 * switching tabs doesn't lose work on the others.
 * The two end points can be dragged horizontally as well as vertically, which
 * is how you clip blacks/whites: pulling the black point right (or the white
 * point left) flattens everything beyond it to pure black (or white).
 */
public final class CurveEditorView extends View {
    public interface OnEditListener {
        /** The curves changed: at a drag's first movement and again when it
         * ends, or after a reset or a deleted point. */
        void onEdited();
    }

    public static final int MASTER = 0;
    public static final int RED = 1;
    public static final int GREEN = 2;
    public static final int BLUE = 3;

    private static final float TOUCH_SLOP_PX = 48f;

    /** Replaced whole when a preset is picked; the camera thread reads it. */
    private volatile Curves curves = new Curves();
    /** Every point touched since these curves were loaded, latest last. */
    private final List<float[]> touched = new ArrayList<>();
    private OnEditListener listener;
    private int channel = MASTER;
    private int draggingIndex = -1;
    /** Whether the drag in progress has changed anything yet. */
    private boolean dragChanged = false;

    private final Paint gridPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint diagonalPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint curvePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pointPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path curvePath = new Path();
    private final float padding;
    private final float pointRadius;

    public CurveEditorView(Context context) {
        super(context);
        float density = context.getResources().getDisplayMetrics().density;
        padding = 10 * density;

        // The camera shows through, so everything gets a dark shadow.
        gridPaint.setColor(Color.argb(130, 255, 255, 255));
        gridPaint.setStrokeWidth(density);
        gridPaint.setShadowLayer(2 * density, 0f, 0f, Color.BLACK);
        diagonalPaint.set(gridPaint);
        curvePaint.setStyle(Paint.Style.STROKE);
        curvePaint.setStrokeWidth(1.75f * density);
        curvePaint.setShadowLayer(2.5f * density, 0f, 0f, Color.BLACK);
        pointPaint.setColor(Color.WHITE);
        pointPaint.setStrokeWidth(1.5f * density);
        pointPaint.setShadowLayer(2 * density, 0f, 0f, Color.BLACK);
        pointRadius = 3.5f * density;
        // Keeps the drawn result, so the shadows aren't blurred again for
        // every camera frame behind them.
        setLayerType(LAYER_TYPE_HARDWARE, null);
    }

    public void setListener(OnEditListener listener) {
        this.listener = listener;
    }

    public void setCurves(Curves curves) {
        this.curves = curves;
        touched.clear();
        draggingIndex = -1;
        invalidate();
    }

    public Curves getCurves() {
        return curves;
    }

    public void setChannel(int channel) {
        this.channel = channel;
        draggingIndex = -1;
        invalidate();
    }

    public void resetChannel(int channel) {
        draggingIndex = -1;
        curves.reset(channel);
        invalidate();
        edited();
    }

    /** The point the delete button removes: the last one touched on this
     * channel, or if that's an end, which has to stay, the one next to it.
     * -1 if there are only the two ends. */
    private int deletableIndex() {
        List<float[]> points = curves.points[channel];
        int last = points.size() - 1;
        if (last < 2) {
            return -1;
        }
        for (int i = touched.size() - 1; i >= 0; i--) {
            int index = points.indexOf(touched.get(i)); // Arrays compare by identity.
            if (index >= 0) {
                return Math.max(1, Math.min(index, last - 1));
            }
        }
        return last - 1;
    }

    public boolean canDeletePoint() {
        return deletableIndex() >= 0;
    }

    public void deletePoint() {
        int index = deletableIndex();
        if (index < 0) {
            return;
        }
        draggingIndex = -1;
        touched.remove(curves.points[channel].remove(index));
        curves.rebuildLut(channel);
        invalidate();
        edited();
    }

    private void edited() {
        if (listener != null) {
            listener.onEdited();
        }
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
        List<float[]> points = curves.points[channel];

        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                dragChanged = false;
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
                } else if (points.size() < Curves.MAX_POINTS) {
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
                if (draggingIndex >= 0) {
                    float[] point = points.get(draggingIndex);
                    touched.remove(point);
                    touched.add(point);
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
                edited();
                return true;
            default:
                return true;
        }
    }

    private void applyDrag(float dataX, float dataY) {
        if (draggingIndex < 0) {
            return;
        }
        List<float[]> points = curves.points[channel];
        float[] point = points.get(draggingIndex);
        float oldX = point[0];
        float oldY = point[1];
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
            // Squeezed between close neighbors: stay in the middle, in order.
            point[0] = lo <= hi ? clamp(dataX, lo, hi) : (lo + hi) / 2f;
            point[1] = dataY;
        }
        curves.rebuildLut(channel);
        invalidate();
        if (!dragChanged && (point[0] != oldX || point[1] != oldY)) {
            dragChanged = true;
            edited();
        }
    }

    private static float clamp(float v, float lo, float hi) {
        return Math.max(lo, Math.min(v, hi));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float plotSize = Math.min(getWidth(), getHeight()) - 2 * padding;
        if (plotSize <= 0) {
            return;
        }
        for (int i = 0; i <= 4; i++) {
            float f = padding + plotSize * i / 4f;
            canvas.drawLine(f, padding, f, padding + plotSize, gridPaint);
            canvas.drawLine(padding, f, padding + plotSize, f, gridPaint);
        }
        canvas.drawLine(padding, padding + plotSize, padding + plotSize, padding, diagonalPaint);

        // Draw every channel so you can see how they relate while editing
        // one; the inactive ones are faded out rather than hidden. The active
        // one goes last, on top of the others.
        for (int i = 1; i <= Curves.CHANNELS; i++) {
            int c = (channel + i) % Curves.CHANNELS;
            int color = channelColor(c);
            curvePaint.setColor(color);
            curvePaint.setAlpha(c == channel ? 255 : 110);
            curvePath.reset();
            float[] table = curves.smooth[c];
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

        int deletable = deletableIndex();
        List<float[]> points = curves.points[channel];
        for (int i = 0; i < points.size(); i++) {
            float[] p = points.get(i);
            float sx = padding + p[0] / 255f * plotSize;
            float sy = padding + (255f - p[1]) / 255f * plotSize;
            pointPaint.setStyle(Paint.Style.FILL);
            canvas.drawCircle(sx, sy, pointRadius, pointPaint);
            if (i == deletable) {
                // Ringed, to show what the delete button would remove.
                pointPaint.setStyle(Paint.Style.STROKE);
                canvas.drawCircle(sx, sy, 2f * pointRadius, pointPaint);
            }
        }
    }
}
