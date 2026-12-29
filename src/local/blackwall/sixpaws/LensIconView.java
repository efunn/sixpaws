package local.blackwall.sixpaws;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.view.View;

/**
 * A lens button drawn as the wedge that lens sees: narrow for the telephoto, a
 * wide fan for the wide angle. Filled in when selected.
 */
public final class LensIconView extends View {
    /** Narrower lenses are drawn this wide so they stay easy to see. */
    private static final float MIN_ANGLE = 34f;

    private final float angle;
    private final float density;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

    public LensIconView(Context context, float angleDegrees) {
        super(context);
        angle = Math.max(MIN_ANGLE, angleDegrees);
        density = context.getResources().getDisplayMetrics().density;
        paint.setColor(Color.WHITE);
        paint.setStrokeWidth(1.75f * density);
        paint.setStrokeJoin(Paint.Join.ROUND);
        paint.setShadowLayer(2 * density, 0f, 0f, Color.BLACK);
        // Keeps the drawn icon, so it isn't redrawn for every camera frame.
        setLayerType(LAYER_TYPE_HARDWARE, null);
    }

    @Override
    public void setSelected(boolean selected) {
        super.setSelected(selected);
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        paint.setStyle(isSelected() ? Paint.Style.FILL_AND_STROKE : Paint.Style.STROKE);
        float radius = 18 * density;
        float cx = getWidth() / 2f;
        float tip = getHeight() / 2f + radius / 2f;
        // Angles run clockwise from the right, so -90 is straight up.
        canvas.drawArc(cx - radius, tip - radius, cx + radius, tip + radius,
                -90f - angle / 2f, angle, true, paint);
    }
}
