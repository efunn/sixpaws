package local.blackwall.sixpaws;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.view.MotionEvent;
import android.view.View;

/**
 * A vertical slider docked to a screen edge. Its touchable bounds are always
 * generous (set by the caller's layout width), but it only draws a small,
 * unobtrusive nub when idle; touching it anywhere in those bounds expands it
 * into a full draggable track for the duration of the touch, then it
 * collapses back to the nub on release.
 */
public final class EdgeSliderView extends View {
    public interface OnValueChangeListener {
        void onValueChanged(int progress);
    }

    private int progress = 0;
    private boolean expanded = false;
    private OnValueChangeListener listener;

    private final Paint nubPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint thumbPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float density;

    public EdgeSliderView(Context context) {
        super(context);
        density = context.getResources().getDisplayMetrics().density;
        int red = Color.rgb(220, 38, 38);
        nubPaint.setColor(Color.argb(150, 220, 38, 38));
        trackPaint.setColor(Color.argb(90, 255, 255, 255));
        fillPaint.setColor(red);
        thumbPaint.setColor(Color.WHITE);
    }

    public void setListener(OnValueChangeListener listener) {
        this.listener = listener;
    }

    public void setProgress(int progress) {
        this.progress = clampInt(progress, 0, 100);
        invalidate();
    }

    public int getProgress() {
        return progress;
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
    // would otherwise get silently clipped at progress 0 or 100).
    private void updateFromY(float y) {
        int h = getHeight();
        float radius = thumbRadius();
        float usable = h - 2 * radius;
        if (usable <= 0) {
            return;
        }
        float t = 1f - clampFloat((y - radius) / usable, 0f, 1f);
        progress = Math.round(t * 100f);
        invalidate();
        if (listener != null) {
            listener.onValueChanged(progress);
        }
    }

    private float thumbY(int h) {
        float radius = thumbRadius();
        float usable = h - 2 * radius;
        return radius + usable * (1f - progress / 100f);
    }

    private static int clampInt(int v, int lo, int hi) {
        return Math.max(lo, Math.min(v, hi));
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

        if (!expanded) {
            float nubWidth = 6 * density;
            float nubHeight = 36 * density;
            float top = Math.max(0, Math.min(h - nubHeight, thumbY - nubHeight / 2f));
            canvas.drawRoundRect(cx - nubWidth / 2f, top, cx + nubWidth / 2f, top + nubHeight,
                    nubWidth / 2f, nubWidth / 2f, nubPaint);
            return;
        }

        float trackHalfWidth = 3 * density;
        canvas.drawRoundRect(cx - trackHalfWidth, radius, cx + trackHalfWidth, h - radius,
                trackHalfWidth, trackHalfWidth, trackPaint);
        canvas.drawRoundRect(cx - trackHalfWidth, thumbY, cx + trackHalfWidth, h - radius,
                trackHalfWidth, trackHalfWidth, fillPaint);
        canvas.drawCircle(cx, thumbY, radius, thumbPaint);
        canvas.drawCircle(cx, thumbY, radius - 3 * density, fillPaint);
    }
}
