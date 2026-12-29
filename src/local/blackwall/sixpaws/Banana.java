package local.blackwall.sixpaws;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;

/**
 * A life-size banana for scale in the top right of the picture, bending around
 * the corner. It's the size a real one would be at the focus distance. A candy
 * banana takes over when the real one wouldn't fit across the picture. It goes
 * into the camera frame before the filters, so they change it too. Only the
 * camera thread uses this.
 */
final class Banana {
    private static final float BANANA_METERS = 0.18f;
    private static final float CANDY_METERS = 0.02f;
    // Tip to tip length over the side of the drawing's square box. More than 1
    // because they lie diagonally.
    private static final float BANANA_LENGTH_PER_BOX = 1.3228f;
    private static final float CANDY_LENGTH_PER_BOX = 1.1383f;
    /** The empty corner outside the bend, as a share of the box. */
    private static final float CORNER_GAP = 0.23f;
    /** Once it's candy, the real banana has to fit this well to come back, so
     * they don't flicker back and forth at the changeover. */
    private static final float SWAP_BACK = 0.92f;

    /** Where the banana is, measured in picture widths from the top right. */
    static final class Placement {
        final boolean candy;
        final float inset;
        final float side;

        Placement(boolean candy, float inset, float side) {
            this.candy = candy;
            this.inset = inset;
            this.side = side;
        }

        boolean same(Placement other) {
            return other != null && candy == other.candy && inset == other.inset && side == other.side;
        }
    }

    private final Drawable banana;
    private final Drawable candyBanana;
    private boolean candy = false;

    // The drawn banana, kept until it changes.
    private int[] sprite = new int[0];
    private final Rect spriteBounds = new Rect();
    private Placement spritePlacement;
    private int spriteFrameWidth, spriteFrameHeight, spriteRotation;
    private float spriteAspect;

    Banana(Context context) {
        banana = context.getDrawable(R.drawable.banana).mutate();
        candyBanana = context.getDrawable(R.drawable.candy_banana).mutate();
    }

    /**
     * All in picture widths.
     * @param meter how much a meter covers at the focus distance, above 0
     * @param margin least space to leave at the edges
     * @param button how far the banana button reaches into the picture's corner
     */
    Placement place(float meter, float margin, float button) {
        float side = BANANA_METERS / BANANA_LENGTH_PER_BOX * meter;
        candy = side + inset(side, margin, button) > (candy ? SWAP_BACK : 1f);
        if (candy) {
            side = CANDY_METERS / CANDY_LENGTH_PER_BOX * meter;
        }
        return new Placement(candy, inset(side, margin, button), side);
    }

    /** Small ones sit just inside the button; bigger ones bend around it. */
    private static float inset(float side, float margin, float button) {
        return Math.max(margin, button - CORNER_GAP * side);
    }

    /** The part of an upright frame that's kept: its middle, cropped to aspect
     * (width / height), or all of it if that's 0. */
    static RectF picture(float width, float height, float aspect) {
        float w = aspect > 0f ? Math.min(width, height * aspect) : width;
        float h = aspect > 0f ? Math.min(height, width / aspect) : height;
        return new RectF((width - w) / 2f, (height - h) / 2f, (width + w) / 2f, (height + h) / 2f);
    }

    /** Draws it into a frame that will be turned clockwise by rotation and
     * cropped to aspect later. */
    void drawInto(int[] pixels, int width, int height, int rotation, float aspect, Placement p) {
        if (!p.same(spritePlacement) || width != spriteFrameWidth || height != spriteFrameHeight
                || rotation != spriteRotation || aspect != spriteAspect) {
            drawSprite(width, height, rotation, aspect, p);
            spritePlacement = p;
            spriteFrameWidth = width;
            spriteFrameHeight = height;
            spriteRotation = rotation;
            spriteAspect = aspect;
        }
        Filters.overlay(pixels, width, sprite, spriteBounds.left, spriteBounds.top,
                spriteBounds.width(), spriteBounds.height());
    }

    private void drawSprite(int width, int height, int rotation, float aspect, Placement p) {
        boolean sideways = rotation % 180 != 0;
        float uprightWidth = sideways ? height : width;
        float uprightHeight = sideways ? width : height;
        RectF picture = picture(uprightWidth, uprightHeight, aspect);
        int right = Math.round(picture.right - p.inset * picture.width());
        int top = Math.round(picture.top + p.inset * picture.width());
        int side = Math.max(1, Math.round(p.side * picture.width()));

        Matrix fromUpright = new Matrix();
        fromUpright.setTranslate(-uprightWidth / 2f, -uprightHeight / 2f);
        fromUpright.postRotate(-rotation);
        fromUpright.postTranslate(width / 2f, height / 2f);

        RectF visible = new RectF(right - side, top, right, top + side);
        if (!visible.intersect(picture)) {
            spriteBounds.setEmpty();
            return;
        }
        fromUpright.mapRect(visible);
        visible.roundOut(spriteBounds);
        if (!spriteBounds.intersect(0, 0, width, height)) {
            spriteBounds.setEmpty();
            return;
        }
        int w = spriteBounds.width(), h = spriteBounds.height();
        Bitmap bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        canvas.translate(-spriteBounds.left, -spriteBounds.top);
        canvas.concat(fromUpright);
        Drawable drawable = p.candy ? candyBanana : banana;
        drawable.setBounds(right - side, top, right, top + side);
        drawable.draw(canvas);
        if (sprite.length < w * h) {
            sprite = new int[w * h];
        }
        bitmap.getPixels(sprite, 0, w, 0, 0, w, h);
        bitmap.recycle();
    }
}
