package local.blackwall.sixpaws;

import android.hardware.camera2.CaptureResult;
import android.os.Build;

/**
 * Where optical stabilization held a lens while a frame was taken, and how much
 * that turns its view.
 *
 * The Pixel gives the position about 200 times a second, in steps of the lens's
 * motor. The field is Google's own and undocumented. What a step does was
 * measured on one Pixel 10 Pro XL, by comparing its lenses' pictures while the
 * phone was held by hand. Two recordings agreed to about 4%.
 */
final class LensSway {
    private static final String FIELD = "com.google.pixel.experimental2021.statsOis";
    /** Where within the exposure to look, to average over it. */
    private static final int MOMENTS = 8;

    /** Each lens's position, or null if it doesn't say, like a lens without
     * stabilization, and when the middle of its picture was halfway exposed, or 0. */
    static final class Moment {
        final double[] main, wide;
        final long mainAt, wideAt;

        Moment(CaptureResult mainResult, CaptureResult wideResult) {
            main = read(mainResult);
            wide = read(wideResult);
            mainAt = middle(mainResult);
            wideAt = middle(wideResult);
        }
    }

    private LensSway() {
    }

    private static long middle(CaptureResult result) {
        Long start = result == null ? null : result.get(CaptureResult.SENSOR_TIMESTAMP);
        Long exposure = result == null ? null : result.get(CaptureResult.SENSOR_EXPOSURE_TIME);
        Long skew = result == null ? null : result.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW);
        // The lenses read their rows at different speeds, so their middles were
        // 6 to 11 ms apart even when they started together.
        return start == null || exposure == null || skew == null ? 0 : start + skew / 2 + exposure / 2;
    }

    /** What a lens's position does to the aim when it takes the main picture,
     * or null if that isn't known. Behind the patch it does the opposite. */
    static double[] effect(String lens, double[] position) {
        if (!Build.MODEL.equals("Pixel 10 Pro XL")) {
            return null;
        }
        // Where it has no effect was chosen to go with the built-in aims.
        switch (lens == null ? "" : lens) {
            case "2": // Main.
                return effect(position, 400, 587, 0.029e-6, 3.432e-6, -3.515e-6, -0.103e-6);
            case "4": // Telephoto.
                return effect(position, 16807, 14351, 3.016e-6, -0.017e-6, -0.038e-6, 3.235e-6);
            default:
                return null;
        }
    }

    private static double[] effect(double[] position, double restX, double restY,
                                   double acrossX, double acrossY, double downX, double downY) {
        double x = position[0] - restX, y = position[1] - restY;
        return new double[]{acrossX * x + acrossY * y, downX * x + downY * y};
    }

    /** The lens's average position while the middle of the picture was exposed,
     * in motor steps, or null if it doesn't say, like a lens without stabilization. */
    static double[] read(CaptureResult result) {
        if (result == null) {
            return null;
        }
        try {
            long[] times = result.get(new CaptureResult.Key<>(FIELD + "Timestamps", long[].class));
            int[] x = result.get(new CaptureResult.Key<>(FIELD + "ShiftDacX", int[].class));
            int[] y = result.get(new CaptureResult.Key<>(FIELD + "ShiftDacY", int[].class));
            Long start = result.get(CaptureResult.SENSOR_TIMESTAMP);
            Long exposure = result.get(CaptureResult.SENSOR_EXPOSURE_TIME);
            Long skew = result.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW);
            if (times == null || x == null || y == null || start == null || times.length == 0
                    || x.length != times.length || y.length != times.length) {
                return null;
            }
            // The rows are exposed one after another. The patch is in the middle ones.
            long from = start + (skew != null ? skew / 2 : 0);
            double[] sum = new double[2];
            for (int i = 0; i < MOMENTS; i++) {
                long at = from + (exposure != null ? (long) (exposure * (i + 0.5) / MOMENTS) : 0);
                sum[0] += at(times, x, at) / MOMENTS;
                sum[1] += at(times, y, at) / MOMENTS;
            }
            return sum;
        } catch (RuntimeException e) {
            return null; // Not a phone that has this.
        }
    }

    /** Everything a lens says about it, for the test's file. */
    static String raw(CaptureResult result) {
        if (result == null) {
            return "nothing";
        }
        StringBuilder text = new StringBuilder();
        text.append("start ").append(result.get(CaptureResult.SENSOR_TIMESTAMP))
                .append(" exposure ").append(result.get(CaptureResult.SENSOR_EXPOSURE_TIME))
                .append(" skew ").append(result.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW))
                .append(" stabilization ").append(result.get(CaptureResult.LENS_OPTICAL_STABILIZATION_MODE))
                .append(" focus ").append(result.get(CaptureResult.LENS_FOCUS_DISTANCE));
        try {
            text.append(" times ").append(java.util.Arrays.toString(
                            result.get(new CaptureResult.Key<>(FIELD + "Timestamps", long[].class))))
                    .append(" x ").append(java.util.Arrays.toString(
                            result.get(new CaptureResult.Key<>(FIELD + "ShiftDacX", int[].class))))
                    .append(" y ").append(java.util.Arrays.toString(
                            result.get(new CaptureResult.Key<>(FIELD + "ShiftDacY", int[].class))));
        } catch (RuntimeException e) {
            text.append(" positions not given");
        }
        return text.toString();
    }

    private static double at(long[] times, int[] values, long time) {
        int last = times.length - 1;
        if (time <= times[0]) {
            return values[0];
        }
        for (int i = 1; i <= last; i++) {
            if (time <= times[i]) {
                double part = (time - times[i - 1]) / (double) Math.max(1, times[i] - times[i - 1]);
                return values[i - 1] + part * (values[i] - values[i - 1]);
            }
        }
        return values[last];
    }
}
