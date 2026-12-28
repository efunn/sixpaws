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
    private boolean showWholeFrame = false;
    private final Matrix drawMatrix = new Matrix();

    public PreviewView(Context context) {
        super(context);
        setFocusable(false);
    }

    public void setFrame(Bitmap bitmap) {
        this.frame = bitmap;
        updateMatrix();
        invalidate();
    }

    public void setShowWholeFrame(boolean showWholeFrame) {
        this.showWholeFrame = showWholeFrame;
        updateMatrix();
        invalidate();
    }

    private void updateMatrix() {
        drawMatrix.reset();
        if (frame == null || getWidth() == 0 || getHeight() == 0) {
            return;
        }
        float scaleX = getWidth() / (float) frame.getWidth();
        float scaleY = getHeight() / (float) frame.getHeight();
        float scale = showWholeFrame ? Math.min(scaleX, scaleY) : Math.max(scaleX, scaleY);
        float dx = (getWidth() - frame.getWidth() * scale) / 2f;
        float dy = (getHeight() - frame.getHeight() * scale) / 2f;
        drawMatrix.setScale(scale, scale);
        drawMatrix.postTranslate(dx, dy);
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
