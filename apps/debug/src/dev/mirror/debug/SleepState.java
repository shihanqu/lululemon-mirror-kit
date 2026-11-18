package dev.mirror.debug;

import android.os.SystemClock;

import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Process-wide auto-sleep state (survives activity recreation), shown in /presence and the stats. */
final class SleepState {
    static volatile boolean sleeping;
    static volatile int sleeps, wakes;
    static volatile String lastSleep = "", lastWake = "";
    static volatile long sleptAt, wokeAt;
    static volatile String watcherState = "idle";
    static volatile float watcherMotion;
    static volatile long watcherLooks;

    private SleepState() {
    }

    /** True while a computer is connected to the mirror's USB port (adb sessions reset on every wake). */
    static boolean usbHostConnected() {
        return "CONFIGURED".equals(Stats.read("/sys/class/android_usb/android0/state"));
    }

    private static String now() {
        return new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
    }

    static void markSleep(String reason) {
        sleeping = true;
        sleeps++;
        sleptAt = SystemClock.elapsedRealtime();
        lastSleep = now() + " " + reason;
    }

    static void markWake(String reason) {
        if (!sleeping && wokeAt != 0 && SystemClock.elapsedRealtime() - wokeAt < 2000) return;
        sleeping = false;
        wakes++;
        wokeAt = SystemClock.elapsedRealtime();
        lastWake = now() + " " + reason;
    }

    static JSONObject toJson() throws Exception {
        return new JSONObject().put("sleeping", sleeping).put("sleeps", sleeps).put("wakes", wakes)
                .put("lastSleep", lastSleep).put("lastWake", lastWake).put("watcher", watcherState)
                .put("watcherMotionPercent", Math.round(watcherMotion * 10) / 10.0).put("watcherLooks", watcherLooks);
    }
}
