package local.blackwall.sixpaws;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.view.View;

/** Draws the latest filtered camera frame: center-cropped to fill the view, or
 * the whole frame with bars around it. */
public final class PreviewView extends View {
    private Bitmap frame;
    private int rotation;
    private boolean showWholeFrame = false;
    /** The camera thread reads it too, so it only ever changes to a finished value. */
    private volatile float frameScale = 0f;
    private final Matrix drawMatrix = new Matrix();

    public PreviewView(Context context) {
        super(context);
        setFocusable(false);
    }

    /** The frame is turned clockwise by this many degrees as it's drawn, which
     * the graphics chip does, instead of making a turned copy. */
    public void setFrame(Bitmap bitmap, int rotation) {
        this.frame = bitmap;
        this.rotation = rotation;
        updateMatrix();
        invalidate();
    }

    public void setShowWholeFrame(boolean showWholeFrame) {
        this.showWholeFrame = showWholeFrame;
        updateMatrix();
        invalidate();
    }

    /** Screen pixels per camera frame pixel, or 0 before the first frame. */
    public float frameScale() {
        return frameScale;
    }

    /** From camera frame pixels to screen pixels. Not to be changed. */
    Matrix frameMatrix() {
        return drawMatrix;
    }

    private void updateMatrix() {
        drawMatrix.reset();
        if (frame == null || getWidth() == 0 || getHeight() == 0) {
            frameScale = 0f;
            return;
        }
        boolean sideways = rotation % 180 != 0;
        float scaleX = getWidth() / (float) (sideways ? frame.getHeight() : frame.getWidth());
        float scaleY = getHeight() / (float) (sideways ? frame.getWidth() : frame.getHeight());
        float scale = showWholeFrame ? Math.min(scaleX, scaleY) : Math.max(scaleX, scaleY);
        frameScale = scale;
        drawMatrix.setTranslate(-frame.getWidth() / 2f, -frame.getHeight() / 2f);
        drawMatrix.postRotate(rotation);
        drawMatrix.postScale(scale, scale);
        drawMatrix.postTranslate(getWidth() / 2f, getHeight() / 2f);
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldW, int oldH) {
        super.onSizeChanged(w, h, oldW, oldH);
        updateMatrix();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (frame != null) {
            canvas.drawBitmap(frame, drawMatrix, null);
        }
    }
}
