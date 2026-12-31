package local.blackwall.sixpaws;

import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;

import java.util.List;

/** Remembers why the app crashed, to show it the next time it's opened. */
final class CrashNote {
    private static final String ERROR = "error";
    private static final String SEEN = "seen";
    private static final int LINES = 6;

    private CrashNote() {
    }

    private static SharedPreferences store(Context context) {
        return context.getSharedPreferences("crash", Context.MODE_PRIVATE);
    }

    static void watch(Context context) {
        Context app = context.getApplicationContext();
        Thread.UncaughtExceptionHandler before = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
            try {
                // Written at once, since the app is about to be gone.
                store(app).edit().putString(ERROR, describe(error)).commit();
            } finally {
                if (before != null) {
                    before.uncaughtException(thread, error);
                }
            }
        });
    }

    /** The error and where in this app it happened. */
    private static String describe(Throwable error) {
        StringBuilder text = new StringBuilder(error.toString());
        int lines = 0;
        for (StackTraceElement at : error.getStackTrace()) {
            if (lines < 2 || at.getClassName().startsWith("local.blackwall")) {
                text.append('\n').append(at.getFileName()).append(':').append(at.getLineNumber())
                        .append(' ').append(at.getMethodName());
                if (++lines == LINES) {
                    break;
                }
            }
        }
        if (error.getCause() != null) {
            text.append("\nbecause ").append(error.getCause());
        }
        return text.toString();
    }

    /** What went wrong last time, once, or null. */
    static String take(Context context) {
        SharedPreferences store = store(context);
        String error = store.getString(ERROR, null);
        SharedPreferences.Editor edit = store.edit().remove(ERROR);
        // Crashes outside of Java only show up in Android's own records.
        if (Build.VERSION.SDK_INT >= 30) {
            List<ApplicationExitInfo> exits = context.getSystemService(ActivityManager.class)
                    .getHistoricalProcessExitReasons(null, 0, 1);
            if (!exits.isEmpty()) {
                ApplicationExitInfo last = exits.get(0);
                int reason = last.getReason();
                boolean crashed = reason == ApplicationExitInfo.REASON_CRASH_NATIVE
                        || reason == ApplicationExitInfo.REASON_ANR
                        || reason == ApplicationExitInfo.REASON_LOW_MEMORY;
                if (error == null && crashed && last.getTimestamp() > store.getLong(SEEN, 0)) {
                    error = (reason == ApplicationExitInfo.REASON_CRASH_NATIVE ? "Native crash"
                            : reason == ApplicationExitInfo.REASON_ANR ? "Stopped responding" : "Out of memory")
                            + ": " + last.getDescription();
                }
                edit.putLong(SEEN, last.getTimestamp());
            }
        }
        edit.apply();
        return error;
    }
}
