package local.blackwall.sixpaws;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.hardware.camera2.CameraCharacteristics;
import android.util.Size;
import android.util.SizeF;
import android.view.View;

import java.util.Locale;

/**
 * The double image of a rangefinder camera: a patch in the middle of the preview
 * where a wider lens's picture lies half see-through over the main one. It's
 * placed so that things at the focus distance line up and everything else is
 * doubled. Photos and videos get it too.
 *
 * Where it goes follows from the focus distance and where the phone says its
 * lenses are. Which way they point has to be found once for each pair, by lining
 * up something in sharp focus, like the adjusting screws of a real one.
 */
final class Rangefinder extends View {
    /** The patch's size, compared with the short side of the camera frame. */
    private static final float PATCH_WIDTH = 0.3f;
    private static final float PATCH_HEIGHT = 0.2f;
    // For measuring how well it lines up, in main frame pixels.
    private static final int SAMPLE_STEP = 4;
    private static final int REACH_ACROSS = 90;
    private static final int REACH_DOWN = 80;
    private static final float SURE_MATCH = 0.8f;
    private static final float SECOND_PEAK = 0.05f;
    /** A back camera's axes: the frame's right is the phone's bottom, and its
     * bottom is the phone's left. The Pixel 10 Pro XL also gives each lens's
     * exact rotation, but its pictures seem to be straightened already:
     * using that rotation on the telephoto added just the tilt it describes. */
    private static final double[] USUAL_ROTATION = {0, -1, 0, -1, 0, 0, 0, 0, -1};

    /** One lens and the frames that come from it. */
    private static final class Eye {
        final Size frame;
        final double focalMeters;
        /** Focal lengths and optical center in frame pixels, the center
         * counted from the middle of the frame. All without digital zoom. */
        final double focalX, focalY, centerX, centerY;
        /** Turns the phone's axes into the lens's. */
        final double[] rotation = USUAL_ROTATION;
        /** What the phone says it is, for the readout, or null. */
        final double[] reported;
        /** In meters along the phone's axes, or null if it isn't given. */
        final float[] position;

        Eye(CameraCharacteristics c, Size frame) {
            this.frame = frame;
            focalMeters = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)[0] / 1000.0;
            SizeF sensor = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
            Size allPixels = c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE);
            Rect used = c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
            Rect uncorrected = c.get(CameraCharacteristics.SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE);
            // The frame is the biggest part of the sensor with its shape.
            double perFramePixel = Math.min(used.width() / (double) frame.getWidth(),
                    used.height() / (double) frame.getHeight());
            double nominal = focalMeters * 1000 / sensor.getWidth() * allPixels.getWidth();
            float[] k = c.get(CameraCharacteristics.LENS_INTRINSIC_CALIBRATION);
            // Not if it's plainly counted in some other kind of pixel.
            if (k != null && k.length >= 4 && Math.abs(k[0] / nominal - 1) < 0.2) {
                Rect origin = uncorrected != null ? uncorrected : used;
                focalX = k[0] / perFramePixel;
                focalY = k[1] / perFramePixel;
                centerX = (k[2] + origin.left - used.exactCenterX()) / perFramePixel;
                centerY = (k[3] + origin.top - used.exactCenterY()) / perFramePixel;
            } else {
                focalX = nominal / perFramePixel;
                focalY = focalX;
                centerX = 0;
                centerY = 0;
            }
            reported = rotation(c.get(CameraCharacteristics.LENS_POSE_ROTATION));
            float[] where = c.get(CameraCharacteristics.LENS_POSE_TRANSLATION);
            position = where != null && where.length == 3 ? where : null;
        }

        /** The matrix Android's documentation gives for a (x, y, z, w) quaternion. */
        private static double[] rotation(float[] q) {
            if (q == null || q.length != 4) {
                return null;
            }
            double x = q[0], y = q[1], z = q[2], w = q[3];
            return new double[]{
                    1 - 2 * y * y - 2 * z * z, 2 * x * y - 2 * z * w, 2 * x * z + 2 * y * w,
                    2 * x * y + 2 * z * w, 1 - 2 * x * x - 2 * z * z, 2 * y * z - 2 * x * w,
                    2 * x * z - 2 * y * w, 2 * y * z + 2 * x * w, 1 - 2 * x * x - 2 * y * y};
        }

        /** From directions seen by the lens to pixels in its frame. */
        double[] toFrame(double diopters, double zoom) {
            // Focusing closer moves the lens away from the sensor, which narrows the view.
            double scale = zoom / (1 - focalMeters * diopters);
            return new double[]{
                    focalX * scale, 0, frame.getWidth() / 2.0 + centerX * zoom,
                    0, focalY * scale, frame.getHeight() / 2.0 + centerY * zoom,
                    0, 0, 1};
        }
    }

    /** The two lenses in use. Never changes, so any thread can use it. */
    private static final class Pair {
        final Eye main, wide;
        /** From the wide lens to the main one, along the phone's axes, in meters. */
        final double[] toMain = new double[3];
        final boolean known;
        /** How far apart the lenses point, along the main frame's sides, as the
         * tangent of the angle. */
        final double aimX, aimY;

        Pair(Eye main, Eye wide, double aimX, double aimY) {
            this.aimX = aimX;
            this.aimY = aimY;
            this.main = main;
            this.wide = wide;
            double distance = 0;
            for (int i = 0; i < 3 && main.position != null && wide.position != null; i++) {
                toMain[i] = main.position[i] - wide.position[i];
                distance += toMain[i] * toMain[i];
            }
            known = distance > 0;
        }

        /** From main frame pixels to the wide frame pixels that show the same
         * thing, if it's at the given distance. */
        double[] mainToWide(double diopters, double mainZoom, double wideDiopters, double wideZoom,
                            double swayX, double swayY) {
            double[] toWide = multiply(wide.toFrame(wideDiopters, wideZoom), wide.rotation);
            double[] result = multiply(multiply(toWide, transpose(main.rotation)),
                    multiply(new double[]{1, 0, aimX + swayX, 0, 1, aimY + swayY, 0, 0, 1},
                            invert(main.toFrame(diopters, mainZoom))));
            // The nearer it is, the more it matters that the lenses are apart.
            for (int row = 0; row < 3; row++) {
                for (int i = 0; i < 3; i++) {
                    result[row * 3 + 2] += diopters * toWide[row * 3 + i] * toMain[i];
                }
            }
            return result;
        }
    }

    /** The patch for one frame, the same for the screen, photos and videos.
     * Never changes, so any thread can draw it. */
    static final class Patch {
        private final Bitmap wideFrame;
        private final Matrix wideToMain;
        private final RectF edge;
        private final Paint half = new Paint(Paint.FILTER_BITMAP_FLAG);
        private final Paint outline = new Paint(Paint.ANTI_ALIAS_FLAG);

        private Patch(Bitmap wideFrame, Matrix wideToMain, RectF edge, float lineWidth) {
            this.wideFrame = wideFrame;
            this.wideToMain = wideToMain;
            this.edge = edge;
            half.setAlpha(128);
            outline.setStyle(Paint.Style.STROKE);
            outline.setColor(Color.argb(110, 255, 255, 255));
            outline.setStrokeWidth(lineWidth);
        }

        /** Onto a canvas that's measured in main frame pixels. */
        void draw(Canvas canvas) {
            canvas.save();
            canvas.clipRect(edge);
            canvas.drawBitmap(wideFrame, wideToMain, half);
            canvas.restore();
            canvas.drawRect(edge, outline);
        }
    }

    private final PreviewView preview;
    private volatile Pair pair;
    private Patch shown;
    /** What stabilization adds to the aim in this frame. Camera thread. */
    private double swayX, swayY;

    Rangefinder(Context context, PreviewView preview) {
        super(context);
        this.preview = preview;
    }

    void setLenses(CameraCharacteristics main, Size mainFrame, CameraCharacteristics wide, Size wideFrame,
                   double aimX, double aimY) {
        pair = new Pair(new Eye(main, mainFrame), new Eye(wide, wideFrame), aimX, aimY);
    }

    void setAim(double x, double y) {
        Pair p = pair;
        if (p != null) {
            pair = new Pair(p.main, p.wide, x, y);
        }
    }

    /** How stabilization has turned the lenses' views apart in the next frame,
     * in the same terms as the aim. Camera thread. */
    void setSway(double x, double y) {
        swayX = x;
        swayY = y;
    }

    /** The aim, sway included, that would take away this offset, or null if there was no clear match. */
    double[] aimFor(Offset offset, float diopters, float mainZoom) {
        Pair p = pair;
        if (p == null || offset.match < SURE_MATCH || offset.doubtful) {
            return null;
        }
        double[] k = p.main.toFrame(diopters, mainZoom);
        return new double[]{p.aimX + swayX - offset.x / k[0], p.aimY + swayY - offset.y / k[4]};
    }

    /** How far the patch would have to move to match what's under it, in main
     * frame pixels, and how alike they are then, up to 1. */
    static final class Offset {
        final float x, y;
        final float match;
        /** Somewhere else matches about as well, or it may lie farther away
         * than was searched, so this may well be the wrong place. */
        final boolean doubtful;

        Offset(float x, float y, float match) {
            this(x, y, match, false);
        }

        Offset(float x, float y, float match, boolean doubtful) {
            this.doubtful = doubtful;
            this.x = x;
            this.y = y;
            this.match = match;
        }
    }

    /** Whether the phone says how far apart the lenses are. Without that the
     * patch can't follow the focus. */
    boolean knowsPositions() {
        Pair p = pair;
        return p != null && p.known;
    }

    /** The patch in main frame pixels. The frame's short side runs across the
     * screen when the phone is upright. */
    private static RectF patch(Size frame) {
        float shortSide = Math.min(frame.getWidth(), frame.getHeight());
        boolean sideways = frame.getWidth() > frame.getHeight();
        float halfX = shortSide * (sideways ? PATCH_HEIGHT : PATCH_WIDTH) / 2;
        float halfY = shortSide * (sideways ? PATCH_WIDTH : PATCH_HEIGHT) / 2;
        float x = frame.getWidth() / 2f, y = frame.getHeight() / 2f;
        return new RectF(x - halfX, y - halfY, x + halfX, y + halfY);
    }

    /** The part of the wide lens's frame that the patch shows, a little bigger
     * and starting at an even place, or null if it isn't all in view. */
    Rect wideArea(float diopters, float mainZoom, float wideDiopters, float wideZoom) {
        Pair p = pair;
        if (p == null) {
            return null;
        }
        double[] m = p.mainToWide(diopters, mainZoom, wideDiopters, wideZoom, swayX, swayY);
        RectF area = patch(p.main.frame);
        double left = Double.MAX_VALUE, top = Double.MAX_VALUE, right = 0, bottom = 0;
        for (float x : new float[]{area.left, area.right}) {
            for (float y : new float[]{area.top, area.bottom}) {
                double depth = m[6] * x + m[7] * y + m[8];
                double wideX = (m[0] * x + m[1] * y + m[2]) / depth;
                double wideY = (m[3] * x + m[4] * y + m[5]) / depth;
                left = Math.min(left, wideX);
                right = Math.max(right, wideX);
                top = Math.min(top, wideY);
                bottom = Math.max(bottom, wideY);
            }
        }
        // Rounding the size up keeps it from changing with every bit of focus.
        int width = ((int) (right - left) / 32 + 2) * 32, height = ((int) (bottom - top) / 32 + 2) * 32;
        int x = (int) ((left + right - width) / 4) * 2, y = (int) ((top + bottom - height) / 4) * 2;
        return x < 0 || y < 0 || x + width > p.wide.frame.getWidth() || y + height > p.wide.frame.getHeight()
                ? null : new Rect(x, y, x + width, y + height);
    }

    /** Lines up this part of the wide lens's frame for the focus distance. Null
     * without lenses. */
    Patch place(Bitmap frame, Rect area, float diopters, float mainZoom, float wideDiopters, float wideZoom) {
        Pair p = pair;
        if (p == null) {
            return null;
        }
        double[] m = invert(p.mainToWide(diopters, mainZoom, wideDiopters, wideZoom, swayX, swayY));
        float[] values = new float[9];
        for (int i = 0; i < 9; i++) {
            values[i] = (float) (m[i] / m[8]);
        }
        Matrix wideToMain = new Matrix();
        wideToMain.setValues(values);
        wideToMain.preTranslate(area.left, area.top);
        float scale = preview.frameScale();
        float lineWidth = scale > 0f ? getResources().getDisplayMetrics().density / scale : 1f;
        return new Patch(frame, wideToMain, patch(p.main.frame), lineWidth);
    }

    void show(Patch patch) {
        shown = patch;
        invalidate();
    }

    void clear() {
        show(null);
    }

    /**
     * Compares the pictures themselves, to check the calculated position. Across
     * the screen that depends on the distance, but down the screen it should be 0.
     */
    Offset compare(int[] main, int mainWidth, int mainHeight, int[] wide, Rect wideArea,
                   int rotation, float diopters, float mainZoom, float wideDiopters, float wideZoom) {
        Pair p = pair;
        if (p == null || p.main.frame.getWidth() != mainWidth) {
            return new Offset(0, 0, 0f);
        }
        double[] m = p.mainToWide(diopters, mainZoom, wideDiopters, wideZoom, swayX, swayY);
        RectF area = patch(p.main.frame);
        int left = (int) area.left, top = (int) area.top;
        int columns = (int) area.width() / SAMPLE_STEP, rows = (int) area.height() / SAMPLE_STEP;
        int count = columns * rows;
        int[] at = new int[count];
        float[] seen = new float[count];
        float sum = 0, squares = 0;
        for (int i = 0; i < count; i++) {
            int x = left + i % columns * SAMPLE_STEP, y = top + i / columns * SAMPLE_STEP;
            double middleX = x + 0.5, middleY = y + 0.5;
            double depth = m[6] * middleX + m[7] * middleY + m[8];
            int wideX = (int) Math.floor((m[0] * middleX + m[1] * middleY + m[2]) / depth) - wideArea.left;
            int wideY = (int) Math.floor((m[3] * middleX + m[4] * middleY + m[5]) / depth) - wideArea.top;
            if (wideX < 0 || wideY < 0 || wideX >= wideArea.width() || wideY >= wideArea.height()) {
                return new Offset(0, 0, 0f); // It reaches past the wider lens's view.
            }
            at[i] = y * mainWidth + x;
            seen[i] = (wide[wideY * wideArea.width() + wideX] >> 8) & 0xFF;
            sum += seen[i];
            squares += seen[i] * seen[i];
        }
        float mean = sum / count;
        float spread = squares - sum * mean;
        boolean sideways = rotation % 180 != 0;
        int reachX = Math.min(sideways ? REACH_DOWN : REACH_ACROSS, Math.min(left, mainWidth - left - (int) area.width()) - 1);
        int reachY = Math.min(sideways ? REACH_ACROSS : REACH_DOWN, Math.min(top, mainHeight - top - (int) area.height()) - 1);
        float best = 0;
        int bestX = 0, bestY = 0;
        int across = reachX + 1, down = reachY + 1;
        float[] matches = new float[across * down];
        for (int dy = -reachY; dy <= reachY; dy += 2) {
            for (int dx = -reachX; dx <= reachX; dx += 2) {
                float match = match(main, at, dy * mainWidth + dx, seen, mean, spread);
                matches[(dy + reachY) / 2 * across + (dx + reachX) / 2] = match;
                if (match > best) {
                    best = match;
                    bestX = dx;
                    bestY = dy;
                }
            }
        }
        // Only every other pixel was tried, so look between them.
        float acrossBefore = match(main, at, bestY * mainWidth + bestX - 1, seen, mean, spread);
        float acrossAfter = match(main, at, bestY * mainWidth + bestX + 1, seen, mean, spread);
        float downBefore = match(main, at, (bestY - 1) * mainWidth + bestX, seen, mean, spread);
        float downAfter = match(main, at, (bestY + 1) * mainWidth + bestX, seen, mean, spread);
        return new Offset(bestX + peak(acrossBefore, best, acrossAfter),
                bestY + peak(downBefore, best, downAfter), best,
                doubtful(matches, across, down));
    }

    /** Whether there's a second peak nearly as high as the best, as in a
     * repeating pattern, or the best is at the edge of what was searched. */
    static boolean doubtful(float[] matches, int across, int down) {
        int best = 0;
        for (int i = 1; i < matches.length; i++) {
            best = matches[i] > matches[best] ? i : best;
        }
        int bestX = best % across, bestY = best / across;
        if (bestX == 0 || bestY == 0 || bestX == across - 1 || bestY == down - 1) {
            return true;
        }
        for (int y = 1; y < down - 1; y++) {
            for (int x = 1; x < across - 1; x++) {
                int i = y * across + x;
                float match = matches[i];
                if (match > matches[best] - SECOND_PEAK && Math.hypot(x - bestX, y - bestY) > 3
                        && match >= matches[i - 1] && match >= matches[i + 1]
                        && match >= matches[i - across] && match >= matches[i + across]) {
                    return true;
                }
            }
        }
        return false;
    }

    /** How alike the pictures are with the patch moved by this much: 1 if
     * they're the same but for brightness and contrast. */
    private static float match(int[] main, int[] at, int shift, float[] seen, float mean, float spread) {
        float mainSum = 0, mainSquares = 0, both = 0;
        for (int i = 0; i < at.length; i++) {
            int value = (main[at[i] + shift] >> 8) & 0xFF;
            mainSum += value;
            mainSquares += value * value;
            both += value * (seen[i] - mean);
        }
        float mainSpread = mainSquares - mainSum * mainSum / at.length;
        return (float) (both / Math.sqrt(Math.max(1f, mainSpread * spread)));
    }

    /** Where the top of a parabola through three neighbors is, from the middle one. */
    private static float peak(float before, float middle, float after) {
        float bend = before - 2 * middle + after;
        return bend >= 0f ? 0f : Math.max(-1f, Math.min(1f, (before - after) / (2 * bend)));
    }

    /** For the readout. */
    String measure(int[] main, int mainWidth, int mainHeight, int[] wide, Rect wideArea,
                   int rotation, float diopters, float mainZoom, float wideDiopters, float wideZoom) {
        Pair p = pair;
        Offset offset = compare(main, mainWidth, mainHeight, wide, wideArea, rotation,
                diopters, mainZoom, wideDiopters, wideZoom);
        if (p == null || offset.match < 0.6f) {
            return String.format(Locale.US, "? (match only %.2f)", offset.match);
        }
        Matrix turn = new Matrix();
        turn.setRotate(rotation);
        float[] move = {offset.x, offset.y};
        turn.mapVectors(move);
        double degrees = Math.toDegrees(1 / (p.main.focalX * mainZoom));
        float scale = preview.frameScale();
        return String.format(Locale.US, "%.0f px right, %.0f px down (%.2f\u00b0, %.2f\u00b0), match %.2f",
                move[0] * scale, move[1] * scale, move[0] * degrees, move[1] * degrees, offset.match);
    }

    /** For the readout. Left and right as seen from the screen side. */
    String describe(float diopters, float mainZoom) {
        Pair p = pair;
        if (p == null || !p.known) {
            return "lens positions not given";
        }
        double right = -p.toMain[0] * 1000, up = -p.toMain[1] * 1000;
        double apart = Math.hypot(right, up) / 1000;
        double pixels = p.main.focalX * mainZoom / (1 - p.main.focalMeters * diopters)
                * apart * diopters * preview.frameScale();
        return String.format(Locale.US, "patch lens %.1f mm %s, %.1f mm %s, moved %.0f px\n"
                        + "said to point %s, centers off %.1f,%.1f and %.1f,%.1f px",
                Math.abs(right), right < 0 ? "left" : "right", Math.abs(up), up < 0 ? "down" : "up", pixels,
                p.wide.reported == null || p.main.reported == null ? "?" : String.format(Locale.US,
                        "%.2f\u00b0 right, %.2f\u00b0 up, rolled %.2f\u00b0",
                        Math.toDegrees(p.wide.reported[6] - p.main.reported[6]),
                        Math.toDegrees(p.wide.reported[7] - p.main.reported[7]),
                        Math.toDegrees(p.wide.reported[0] - p.main.reported[0])),
                p.main.centerX, p.main.centerY, p.wide.centerX, p.wide.centerY);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (shown == null || preview.frameScale() <= 0f) {
            return;
        }
        canvas.save();
        canvas.concat(preview.frameMatrix());
        shown.draw(canvas);
        canvas.restore();
    }

    // Three by three matrices, row by row.

    private static double[] multiply(double[] a, double[] b) {
        double[] result = new double[9];
        for (int row = 0; row < 3; row++) {
            for (int column = 0; column < 3; column++) {
                for (int i = 0; i < 3; i++) {
                    result[row * 3 + column] += a[row * 3 + i] * b[i * 3 + column];
                }
            }
        }
        return result;
    }

    private static double[] transpose(double[] m) {
        return new double[]{m[0], m[3], m[6], m[1], m[4], m[7], m[2], m[5], m[8]};
    }

    private static double[] invert(double[] m) {
        double a = m[4] * m[8] - m[5] * m[7];
        double b = m[5] * m[6] - m[3] * m[8];
        double c = m[3] * m[7] - m[4] * m[6];
        double size = m[0] * a + m[1] * b + m[2] * c;
        return new double[]{
                a / size, (m[2] * m[7] - m[1] * m[8]) / size, (m[1] * m[5] - m[2] * m[4]) / size,
                b / size, (m[0] * m[8] - m[2] * m[6]) / size, (m[2] * m[3] - m[0] * m[5]) / size,
                c / size, (m[1] * m[6] - m[0] * m[7]) / size, (m[0] * m[4] - m[1] * m[3]) / size};
    }
}
