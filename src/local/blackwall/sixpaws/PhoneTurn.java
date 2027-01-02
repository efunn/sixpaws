package local.blackwall.sixpaws;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Handler;

/**
 * Remembers how fast the phone was turning in the last second or so, to work out
 * how far the view moved between two lenses' frames. Everything but start and
 * stop is for the camera thread.
 */
final class PhoneTurn implements SensorEventListener {
    private static final int KEPT = 512;

    private final SensorManager sensors;
    private final long[] times = new long[KEPT];
    private final float[] aroundX = new float[KEPT], aroundY = new float[KEPT];
    private int count;

    PhoneTurn(Context context) {
        sensors = context.getSystemService(SensorManager.class);
    }

    void start(Handler cameraThread) {
        stop();
        Sensor gyroscope = sensors.getDefaultSensor(Sensor.TYPE_GYROSCOPE);
        if (gyroscope != null) {
            sensors.registerListener(this, gyroscope, 5_000, cameraThread);
        }
    }

    void stop() {
        sensors.unregisterListener(this);
    }

    @Override
    public void onSensorChanged(SensorEvent event) {
        int i = count++ % KEPT;
        times[i] = event.timestamp;
        aroundX[i] = event.values[0];
        aroundY[i] = event.values[1];
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {
    }

    /** What the phone's turning between two moments does to the aim: how far
     * something still moves in the frame, as the tangent of an angle. Null if
     * there's nothing from around then. */
    double[] between(long from, long to) {
        if (from > to) {
            double[] back = between(to, from);
            return back == null ? null : new double[]{-back[0], -back[1]};
        }
        double x = 0, y = 0;
        long done = from;
        for (int i = Math.max(0, count - KEPT); i < count; i++) {
            int at = i % KEPT;
            if (times[at] <= from) {
                continue;
            }
            if (i == Math.max(0, count - KEPT)) {
                return null; // Doesn't go back far enough.
            }
            // Each reading stands for the time since the one before.
            long until = Math.min(to, times[at]);
            x += aroundX[at] * (until - done) / 1e9;
            y += aroundY[at] * (until - done) / 1e9;
            done = until;
            if (done == to) {
                break;
            }
        }
        if (count == 0 || to - done > 20_000_000) {
            return null;
        }
        if (done < to) { // The last bit hasn't arrived yet.
            int last = (count - 1) % KEPT;
            x += aroundX[last] * (to - done) / 1e9;
            y += aroundY[last] * (to - done) / 1e9;
        }
        // The frame's right is the phone's bottom, and its bottom the phone's left.
        return new double[]{x, -y};
    }
}
