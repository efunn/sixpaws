package local.blackwall.sixpaws;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import android.view.View;

import java.util.Locale;

/**
 * Writes what the Pixel's laser rangefinder measures over the preview, one
 * number for each of its 8 by 8 zones: centimeters, or meters from 1 m up. Only
 * on screen, never in photos or videos.
 *
 * The camera fields it uses are Google's own and undocumented. The rangefinder
 * sits beside the lenses, which isn't corrected for, so up close the numbers
 * are somewhat off to one side.
 */
final class LaserGrid extends View {
    private static final int ZONES = 8;
    /** How wide it looks, across and down. From the datasheet of ST's VL53L8CX,
     * which might not be the part in the phone. */
    private static final double VIEW_DEGREES = 45;
    private static final String ENABLED = "com.google.pixel.experimental2023.rangingDistanceEnabled";
    private static final String DISTANCES = "com.google.pixel.experimental2023.rangingDistance";

    private final PreviewView preview;
    private final Paint lines = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float density;
    private float[] millimeters;
    private float framePixelsPerZone;

    LaserGrid(Context context, PreviewView preview) {
        super(context);
        this.preview = preview;
        density = getResources().getDisplayMetrics().density;
        lines.setColor(Color.argb(90, 255, 255, 255));
        lines.setStrokeWidth(density);
        text.setTextAlign(Paint.Align.CENTER);
        text.setShadowLayer(3 * density, 0, 0, Color.BLACK);
    }

    /** Asks for the distances of all zones. False if this phone can't. */
    static boolean enable(CaptureRequest.Builder builder) {
        // The kind of number it takes isn't given anywhere.
        return set(builder, new CaptureRequest.Key<>(ENABLED, byte[].class), new byte[]{1})
                || set(builder, new CaptureRequest.Key<>(ENABLED, int[].class), new int[]{1});
    }

    private static <T> boolean set(CaptureRequest.Builder builder, CaptureRequest.Key<T> key, T value) {
        try {
            builder.set(key, value);
            return builder.get(key) != null;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Distances in millimeters, zone by zone, or null if this frame has none. */
    static float[] read(TotalCaptureResult total) {
        float[] found = read((CaptureResult) total);
        if (found == null) {
            for (CaptureResult lens : total.getPhysicalCameraResults().values()) {
                found = found != null ? found : read(lens);
            }
        }
        return found;
    }

    private static float[] read(CaptureResult result) {
        try {
            float[] all = result.get(new CaptureResult.Key<>(DISTANCES, float[].class));
            return all != null && all.length == ZONES * ZONES ? all : null;
        } catch (RuntimeException e) {
            return null; // Not a phone that has this.
        }
    }

    /**
     * @param focalPixels distance from lens to sensor, in preview frame pixels
     */
    void show(float[] millimeters, float focalPixels) {
        this.millimeters = millimeters;
        framePixelsPerZone = (float) (2 * Math.tan(Math.toRadians(VIEW_DEGREES / 2)) / ZONES * focalPixels);
        invalidate();
    }

    void clear() {
        millimeters = null;
        invalidate();
    }

    /** Which measurement belongs at this place on screen. With the phone
     * upright, they start at the top right and go down, then on to the next
     * column to the left. Found by trying it on a Pixel 10 Pro XL. */
    private static int index(int row, int column) {
        return (ZONES - 1 - column) * ZONES + row;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float zone = framePixelsPerZone * preview.frameScale();
        if (millimeters == null || zone <= 0f) {
            return;
        }
        float left = getWidth() / 2f - zone * ZONES / 2f;
        float top = getHeight() / 2f - zone * ZONES / 2f;
        for (int i = 0; i <= ZONES; i++) {
            canvas.drawLine(left + i * zone, top, left + i * zone, top + ZONES * zone, lines);
            canvas.drawLine(left, top + i * zone, left + ZONES * zone, top + i * zone, lines);
        }
        text.setTextSize(Math.min(zone * 0.36f, 16 * density));
        float baseline = -(text.ascent() + text.descent()) / 2f;
        for (int row = 0; row < ZONES; row++) {
            for (int column = 0; column < ZONES; column++) {
                float distance = millimeters[index(row, column)];
                text.setColor(color(distance));
                canvas.drawText(label(distance), left + (column + 0.5f) * zone,
                        top + (row + 0.5f) * zone + baseline, text);
            }
        }
    }

    private static String label(float millimeters) {
        if (!(millimeters > 0f)) {
            return "\u2013";
        }
        return millimeters < 995f ? String.valueOf(Math.round(millimeters / 10f))
                : String.format(Locale.US, "%.1fm", millimeters / 1000f);
    }

    /** Orange at 20 cm or nearer, through white, to blue at 4 m. */
    private static int color(float millimeters) {
        if (!(millimeters > 0f)) {
            return Color.LTGRAY;
        }
        double far = Math.log(millimeters / 200.0) / Math.log(20);
        float side = (float) Math.max(-1, Math.min(1, 2 * far - 1));
        return Color.HSVToColor(new float[]{side < 0 ? 30f : 205f, Math.abs(side) * 0.75f, 1f});
    }
}
