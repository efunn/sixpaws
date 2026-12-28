package local.blackwall.sixpaws;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.view.MotionEvent;
import android.view.View;

/**
 * A vertical slider docked to a screen edge. Its touchable bounds are always
 * generous (set by the caller's layout width), but when idle it only shows a
 * small bump on the screen edge at the current setting, over a line along
 * the edge showing the range. Touching anywhere in
 * the bounds pops the bump out over the full track until release.
 */
public final class EdgeSliderView extends View {
    public interface OnValueChangeListener {
        /** 0 is the bottom of the track, 1 is the top. */
        void onValueChanged(float value);
    }

    private final boolean onLeftEdge;
    /** Whether the track fills up to the thumb, for amounts, or stays plain,
     * for a position along a range. */
    private final boolean fills;
    private float value = 0f;
    private OnValueChangeListener listener;

    private boolean expanded = false;

    private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float density;

    public EdgeSliderView(Context context, boolean onLeftEdge, boolean fills) {
        super(context);
        this.onLeftEdge = onLeftEdge;
        this.fills = fills;
        density = context.getResources().getDisplayMetrics().density;
        trackPaint.setColor(Color.argb(90, 255, 255, 255));
        fillPaint.setColor(Color.WHITE);
        borderPaint.setColor(Color.BLACK);
        borderPaint.setStyle(Paint.Style.STROKE);
        borderPaint.setStrokeWidth(1.5f * density);
    }

    public void setListener(OnValueChangeListener listener) {
        this.listener = listener;
    }

    public void setValue(float value) {
        this.value = clampFloat(value, 0f, 1f);
        invalidate();
    }

    private float thumbRadius() {
        return 13 * density;
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                expanded = true;
                updateFromY(event.getY());
                return true;
            case MotionEvent.ACTION_MOVE:
                updateFromY(event.getY());
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                expanded = false;
                invalidate();
                return true;
            default:
                return super.onTouchEvent(event);
        }
    }

    // The usable track is inset by the thumb's own radius at both ends so the
    // thumb circle never tries to draw past the view's own bounds (which
    // would otherwise get silently clipped at either end).
    private void updateFromY(float y) {
        int h = getHeight();
        float radius = thumbRadius();
        float usable = h - 2 * radius;
        if (usable <= 0) {
            return;
        }
        value = 1f - clampFloat((y - radius) / usable, 0f, 1f);
        invalidate();
        if (listener != null) {
            listener.onValueChanged(value);
        }
    }

    private float thumbY(int h) {
        float radius = thumbRadius();
        float usable = h - 2 * radius;
        return radius + usable * (1f - value);
    }

    private static float clampFloat(float v, float lo, float hi) {
        return Math.max(lo, Math.min(v, hi));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) {
            return;
        }
        float cx = w / 2f;
        float radius = thumbRadius();
        float thumbY = thumbY(h);

        if (expanded) {
            drawTrack(canvas, cx, 3 * density, thumbY);
        } else {
            // Docked: the same track moved to the screen edge, half of it past it.
            drawTrack(canvas, onLeftEdge ? 0f : w, 4 * density, thumbY);
        }

        // The end past the screen edge is never seen, leaving a bump, or a tab
        // reaching just past the track when popped out.
        float restDepth = 7 * density;
        float depth = expanded ? cx + radius : restDepth;
        float halfHeight = 18 * density;
        // Same corners at any length, so the tab is the bump pulled longer.
        float corner = restDepth;
        float left = onLeftEdge ? -halfHeight : w - depth;
        float right = onLeftEdge ? depth : w + halfHeight;
        drawBordered(canvas, left, thumbY - halfHeight, right, thumbY + halfHeight, corner, fillPaint);
    }

    private void drawTrack(Canvas canvas, float centerX, float halfWidth, float thumbY) {
        float left = centerX - halfWidth;
        float right = centerX + halfWidth;
        float top = thumbRadius();
        float bottom = getHeight() - thumbRadius();
        canvas.drawRoundRect(left, top, right, bottom, halfWidth, halfWidth, trackPaint);
        if (fills) {
            canvas.drawRoundRect(left, thumbY, right, bottom, halfWidth, halfWidth, fillPaint);
        }
        canvas.drawRoundRect(left, top, right, bottom, halfWidth, halfWidth, borderPaint);
    }

    private void drawBordered(Canvas canvas, float left, float top, float right, float bottom,
                              float corner, Paint fill) {
        canvas.drawRoundRect(left, top, right, bottom, corner, corner, fill);
        canvas.drawRoundRect(left, top, right, bottom, corner, corner, borderPaint);
    }
}
