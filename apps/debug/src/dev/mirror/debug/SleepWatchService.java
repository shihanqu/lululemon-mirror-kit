package dev.mirror.debug;

import android.app.Notification;
import android.app.Service;
import android.content.Intent;
import android.graphics.SurfaceTexture;
import android.hardware.Camera;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;

import org.json.JSONObject;

import java.util.List;

import dev.mirror.common.RingLog;

/**
 * Runs only while the screen is off: watches the camera at a tiny size with an off-screen
 * SurfaceTexture and one reused preview buffer (176x144 NV21 = 38 KB), compares a 16x12 averaged
 * brightness grid twice a second, and wakes the screen on motion. Fails open: if the camera won't
 * open or stops sending frames, it wakes the screen rather than leaving the mirror dark and blind.
 */
@SuppressWarnings("deprecation")
public class SleepWatchService extends Service {
    private static final int GW = 16, GH = 12;
    private static final long LOOK_MS = 500, SETTLE_MS = 3000, STALL_MS = 15000, OPEN_GIVE_UP_MS = 20000;

    private HandlerThread thread;
    private Handler h;
    private Camera cam;
    private SurfaceTexture tex;
    private PowerManager.WakeLock cpu;
    private int w, hgt;
    private int[] prev = new int[GW * GH], cur = new int[GW * GH];
    private boolean havePrev;
    private volatile boolean woke;
    private long startedAt, cameraLiveAt, lastFrameAt, lastLookAt;
    private int streak, threshold = 10, confirm = 2, cameraFailures;
    private float minPct = 3f;
    private boolean pauseOnUsb = true;

    @Override
    public void onCreate() {
        super.onCreate();
        Notification n = new Notification.Builder(this)
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setContentTitle("Mirror asleep")
                .setContentText("Watching for presence")
                .setOngoing(true)
                .build();
        startForeground(2, n);
        cpu = ((PowerManager) getSystemService(POWER_SERVICE)).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "mirror-sleepwatch");
        cpu.acquire();
        JSONObject cfg = Config.load(this);
        threshold = cfg.optInt("presenceThr", 10);
        minPct = (float) cfg.optDouble("presenceMinPct", 3.0);
        confirm = Math.max(1, cfg.optInt("presenceConfirm", 2));
        pauseOnUsb = cfg.optBoolean("sleepPauseOnUsb", true);
        thread = new HandlerThread("sleepwatch");
        thread.start();
        h = new Handler(thread.getLooper());
        startedAt = SystemClock.elapsedRealtime();
        SleepState.watcherState = "opening camera";
        SleepState.watcherLooks = 0;
        h.post(open);
        h.postDelayed(watchdog, 1000);
        RingLog.add("sleepwatch: started");
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_NOT_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private final Runnable open = new Runnable() {
        @Override
        public void run() {
            if (woke) return;
            try {
                Camera c = Camera.open(0);
                Camera.Parameters p = c.getParameters();
                Camera.Size s = pick(p.getSupportedPreviewSizes());
                p.setPreviewSize(s.width, s.height);
                List<int[]> ranges = p.getSupportedPreviewFpsRange();
                if (ranges != null && !ranges.isEmpty()) {
                    int[] slow = ranges.get(0);
                    for (int[] r : ranges) if (r[1] < slow[1] || (r[1] == slow[1] && r[0] < slow[0])) slow = r;
                    p.setPreviewFpsRange(slow[0], slow[1]);
                }
                c.setParameters(p);
                w = s.width;
                hgt = s.height;
                tex = new SurfaceTexture(10);
                c.setPreviewTexture(tex);
                c.addCallbackBuffer(new byte[w * hgt * 3 / 2]);
                c.setPreviewCallbackWithBuffer(new Camera.PreviewCallback() {
                    @Override
                    public void onPreviewFrame(byte[] data, Camera camera) {
                        frame(data);
                        if (cam != null) camera.addCallbackBuffer(data);
                    }
                });
                c.setErrorCallback(new Camera.ErrorCallback() {
                    @Override
                    public void onError(int error, Camera camera) {
                        retryOrWake("camera error " + error);
                    }
                });
                c.startPreview();
                cam = c;
                cameraLiveAt = lastFrameAt = SystemClock.elapsedRealtime();
                SleepState.watcherState = "watching " + w + "x" + hgt;
                RingLog.add("sleepwatch: camera " + w + "x" + hgt);
            } catch (Throwable t) {
                // Usually "Fail to connect" while the screen's camera is still being released: retry.
                SleepState.watcherState = "retrying camera: " + t.getMessage();
                if (SystemClock.elapsedRealtime() - startedAt > OPEN_GIVE_UP_MS) {
                    wake("camera unavailable");
                } else {
                    h.postDelayed(this, 1500);
                }
            }
        }
    };

    private static Camera.Size pick(List<Camera.Size> sizes) {
        Camera.Size best = sizes.get(0);
        for (Camera.Size s : sizes) {
            if (s.width == 176 && s.height == 144) return s; // smallest size that streams on this HAL
            long a = (long) s.width * s.height, b = (long) best.width * best.height;
            if (a >= 176 * 144 && (b < 176 * 144 || a < b)) best = s;
        }
        return best;
    }

    private void frame(byte[] y) {
        long now = SystemClock.elapsedRealtime();
        lastFrameAt = now;
        if (woke || now - lastLookAt < LOOK_MS) return;
        lastLookAt = now;
        int cw = w / GW, ch = hgt / GH;
        for (int gy = 0; gy < GH; gy++) {
            for (int gx = 0; gx < GW; gx++) {
                int sum = 0;
                for (int yy = gy * ch; yy < (gy + 1) * ch; yy++) {
                    int row = yy * w;
                    for (int xx = gx * cw; xx < (gx + 1) * cw; xx++) sum += y[row + xx] & 0xff;
                }
                cur[gy * GW + gx] = sum / (cw * ch);
            }
        }
        SleepState.watcherLooks++;
        if (havePrev && now - cameraLiveAt >= SETTLE_MS) {
            int shift = 0;
            for (int i = 0; i < cur.length; i++) shift += cur[i] - prev[i];
            shift /= cur.length;
            int changed = 0;
            for (int i = 0; i < cur.length; i++) if (Math.abs(cur[i] - prev[i] - shift) > threshold) changed++;
            float pct = changed * 100f / cur.length;
            SleepState.watcherMotion = pct;
            streak = pct >= minPct ? streak + 1 : 0;
            if (streak >= confirm) {
                wake(String.format(java.util.Locale.US, "motion %.0f%%", pct));
                return;
            }
        }
        int[] t = prev;
        prev = cur;
        cur = t;
        havePrev = true;
    }

    private final Runnable watchdog = new Runnable() {
        @Override
        public void run() {
            if (woke) return;
            if (pauseOnUsb && SleepState.usbHostConnected()) {
                wake("USB connected");
                return;
            }
            if (cam != null && SystemClock.elapsedRealtime() - lastFrameAt > STALL_MS) {
                retryOrWake("camera stalled");
            }
            h.postDelayed(this, 1000);
        }
    };

    /** The camera service on this image sometimes dies (error 100): reopen up to 3 times, then fail open. */
    private void retryOrWake(String why) {
        if (woke) return;
        RingLog.add("sleepwatch: " + why);
        releaseCamera();
        if (++cameraFailures > 3) {
            wake(why + " (gave up)");
            return;
        }
        SleepState.watcherState = "reopening after " + why;
        havePrev = false;
        startedAt = SystemClock.elapsedRealtime();
        h.removeCallbacks(open);
        h.postDelayed(open, 2000);
    }

    /** Releases the camera first (so the screen can take it), then turns the screen on. */
    private void wake(String reason) {
        if (woke) return;
        woke = true;
        releaseCamera();
        SleepState.markWake(reason);
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        PowerManager.WakeLock on = pm.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK
                | PowerManager.ACQUIRE_CAUSES_WAKEUP | PowerManager.ON_AFTER_RELEASE, "mirror-wakeup");
        on.acquire(3000);
        RingLog.add("sleepwatch: wake (" + reason + ")");
        stopSelf();
    }

    private void releaseCamera() {
        Camera c = cam;
        cam = null;
        if (c != null) {
            try {
                c.setPreviewCallbackWithBuffer(null);
                c.stopPreview();
            } catch (Throwable ignored) {
            }
            c.release();
        }
        if (tex != null) {
            tex.release();
            tex = null;
        }
    }

    @Override
    public void onDestroy() {
        woke = true;
        if (h != null) {
            h.removeCallbacksAndMessages(null);
            h.post(new Runnable() {
                @Override
                public void run() {
                    releaseCamera(); // on the camera's own thread, before it quits
                }
            });
        }
        if (thread != null) thread.quitSafely();
        if (cpu != null && cpu.isHeld()) cpu.release();
        SleepState.watcherState = "idle";
        RingLog.add("sleepwatch: stopped");
        super.onDestroy();
    }
}
