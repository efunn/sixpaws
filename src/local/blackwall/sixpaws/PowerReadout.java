package local.blackwall.sixpaws;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Color;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.FrameMetrics;
import android.view.Gravity;
import android.view.Window;
import android.widget.TextView;

import java.util.Locale;

/**
 * Shows how hard the app is working. First line: preview frames per second,
 * processor time per frame, and what the whole phone draws from the battery
 * (screen and everything else included). Second line: how often the window is
 * redrawn, the processor and graphics chip time each redraw takes, and the
 * screen's refresh rate. Last, what the lens says about its focus. Does nothing while hidden.
 */
public final class PowerReadout extends TextView {
    private static final int INTERVAL_MS = 1000;
    private static final int SAMPLES = 10;

    private final Runnable update = this::update;
    private final float[] watts = new float[SAMPLES];
    private int wattCount = 0;
    private int frames = 0;
    private long frameNanos = 0;
    private long since = 0;
    private volatile String focus = "";
    private volatile String instead;

    private final Window window;
    private final Window.OnFrameMetricsAvailableListener redrawListener = this::countRedraw;
    private boolean listening = false;
    private int redraws = 0;
    private long redrawNanos = 0;
    private long graphicsNanos = 0;

    public PowerReadout(Activity activity) {
        super(activity);
        window = activity.getWindow();
        Context context = activity;
        float density = context.getResources().getDisplayMetrics().density;
        setTextColor(Color.WHITE);
        setTextSize(12);
        setGravity(Gravity.CENTER);
        setBackgroundColor(Color.argb(160, 10, 12, 15));
        int pad = (int) (6 * density);
        setPadding(pad, pad, pad, pad);
        setVisibility(GONE);
    }

    public void toggle() {
        if (getVisibility() == VISIBLE) {
            setVisibility(GONE);
            pause();
        } else {
            setText("Measuring\u2026");
            setVisibility(VISIBLE);
            resume();
        }
    }

    public void resume() {
        removeCallbacks(update);
        if (getVisibility() == VISIBLE) {
            wattCount = 0;
            takeFrames();
            takeRedraws(1f);
            if (!listening) {
                listening = true;
                window.addOnFrameMetricsAvailableListener(redrawListener, new Handler(Looper.getMainLooper()));
            }
            postDelayed(update, INTERVAL_MS);
        }
    }

    public void pause() {
        removeCallbacks(update);
        if (listening) {
            listening = false;
            window.removeOnFrameMetricsAvailableListener(redrawListener);
        }
    }

    private void countRedraw(Window w, FrameMetrics metrics, int dropped) {
        redraws += 1 + dropped;
        redrawNanos += metrics.getMetric(FrameMetrics.LAYOUT_MEASURE_DURATION)
                + metrics.getMetric(FrameMetrics.DRAW_DURATION)
                + metrics.getMetric(FrameMetrics.SYNC_DURATION)
                + metrics.getMetric(FrameMetrics.COMMAND_ISSUE_DURATION);
        if (Build.VERSION.SDK_INT >= 31) {
            graphicsNanos += metrics.getMetric(FrameMetrics.GPU_DURATION);
        }
    }

    private String takeRedraws(float seconds) {
        int count = Math.max(1, redraws);
        String result = String.format(Locale.US, "%.0f redraws/s, %.1f ms + %.1f ms graphics, screen %.0f Hz",
                redraws / seconds, redrawNanos / 1e6f / count, graphicsNanos / 1e6f / count,
                getDisplay() != null ? getDisplay().getRefreshRate() : 0f);
        redraws = 0;
        redrawNanos = 0;
        graphicsNanos = 0;
        return result;
    }

    /** Called from the camera thread. */
    public void setFocus(String text) {
        focus = text;
    }

    /** Shows only this, and leaves everything else to the log. Null for the
     * usual. Called from the camera thread. */
    public void showInstead(String text) {
        instead = text;
    }

    /** Called from the camera thread. */
    public synchronized void countFrame(long nanos) {
        frames++;
        frameNanos += nanos;
    }

    /** Frames per second, milliseconds per frame and seconds since the last call. */
    private synchronized float[] takeFrames() {
        long now = System.nanoTime();
        float[] result = {frames * 1e9f / Math.max(1, now - since), frames > 0 ? frameNanos / 1e6f / frames : 0f,
                (now - since) / 1e9f};
        frames = 0;
        frameNanos = 0;
        since = now;
        return result;
    }

    private void update() {
        float[] speed = takeFrames();
        String text = String.format(Locale.US, "%.0f fps, %.1f ms per frame, %s", speed[0], speed[1], power())
                + "\n" + takeRedraws(speed[2]) + "\n" + focus;
        String only = instead;
        setText(only != null ? only : text);
        Log.i("SixPaws", text);
        postDelayed(update, INTERVAL_MS);
    }

    /** Average of the last few readings, which jump around a lot. */
    private String power() {
        Intent battery = getContext().registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (battery == null) {
            return "no battery reading";
        }
        if (battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0) {
            wattCount = 0;
            return "unplug to see watts";
        }
        int microamps = getContext().getSystemService(BatteryManager.class)
                .getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW);
        int millivolts = battery.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0);
        if (microamps == Integer.MIN_VALUE || microamps == 0 || millivolts == 0) {
            return "no battery reading";
        }
        watts[wattCount++ % SAMPLES] = Math.abs((float) microamps) * millivolts / 1e9f;
        int have = Math.min(wattCount, SAMPLES);
        float sum = 0f;
        for (int i = 0; i < have; i++) {
            sum += watts[i];
        }
        return String.format(Locale.US, "%.1f W", sum / have)
                + (have < SAMPLES ? " (settling)" : "");
    }
}
