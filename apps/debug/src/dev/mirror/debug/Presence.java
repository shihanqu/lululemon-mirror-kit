package dev.mirror.debug;

import android.graphics.Bitmap;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.TextureView;

import org.json.JSONObject;

/**
 * Presence from the camera with almost no memory (about 30 KB): a few times a second the current frame is
 * scaled down by the GPU to 48x64, averaged in 4x4 blocks into a 12x16 brightness grid, and compared with the
 * previous grid. (Scaling straight to 12x16 point-samples the frame and is too noisy in a dark room.)
 * Same idea as Glass Panes' detector: a whole-room brightness shift is removed first, then a look counts as
 * motion if enough cells changed; "present" means motion within the hold time. No extra camera stream, no
 * preview-callback buffers, no per-look allocation, nothing stored or sent. Reads the full frame, not the
 * on-screen crop.
 *
 * The 48x64 copy comes from the camera layer's own GPU pass (onPixels), or in texture mode from
 * TextureView.getBitmap on a timer.
 */
final class Presence {
    private static final int GW = 12, GH = 16; // portrait grid: 192 cells
    private static final int AVG = 4;          // each cell averages AVG x AVG captured pixels
    private static final int CW = GW * AVG, CH = GH * AVG; // 48x64 capture

    private TextureView source; // texture mode; null = frame mode
    private String gridDesc = "";
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final int[] pixels = new int[CW * CH];
    private int[] prev = new int[GW * GH], cur = new int[GW * GH];
    private boolean havePrev;
    private Bitmap small;

    private boolean enabled = true;
    private long periodMs = 500;
    private int threshold = 10;      // brightness levels (0..255) a cell must change by, after the global shift
    private float minPercent = 3f;   // share of cells that must change for a look to count as motion
    private int confirm = 2;         // consecutive motion looks needed (filters single noisy frames)
    private int streak;
    private long holdMs = 30000;     // "present" lasts this long after the last motion

    volatile boolean present;
    volatile float motionPercent;
    volatile long lastMotionAt;      // elapsedRealtime, 0 = never
    volatile long looks;
    volatile String state = "off";

    /** Texture mode: poll this TextureView on a timer. Without it, looks arrive through onPixels. */
    void setTexture(TextureView source) {
        this.source = source;
    }

    void configure(JSONObject cfg) {
        enabled = cfg.optBoolean("presenceEnabled", true);
        periodMs = Math.max(100, Math.round(1000 / Math.max(0.1, cfg.optDouble("presenceHz", 2.0))));
        threshold = cfg.optInt("presenceThr", 10);
        minPercent = (float) cfg.optDouble("presenceMinPct", 3.0);
        holdMs = Math.round(cfg.optDouble("presenceHoldSec", 30) * 1000);
        confirm = Math.max(1, cfg.optInt("presenceConfirm", 2));
    }

    void start() {
        ui.removeCallbacks(look);
        havePrev = false;
        streak = 0;
        lastMotionAt = SystemClock.elapsedRealtime(); // seed: just seen
        state = enabled ? "starting" : "off";
        if (enabled && source != null) ui.postDelayed(look, periodMs);
    }

    void stop() {
        ui.removeCallbacks(look);
        state = "off";
        present = false;
    }

    private final Runnable look = new Runnable() {
        @Override
        public void run() {
            try {
                lookOnce();
            } catch (Throwable t) {
                state = "error: " + t.getMessage();
            }
            ui.postDelayed(this, periodMs);
        }
    };

    /**
     * GL mode: one look from a 48x64 RGBA copy of the frame that the camera layer's GPU pass produced.
     * Runs on that layer's render thread.
     */
    void onPixels(java.nio.ByteBuffer rgba, int w, int h) {
        if (!enabled || "off".equals(state) || source != null || w != CW || h != CH) return;
        try {
            for (int gy = 0; gy < GH; gy++) {
                for (int gx = 0; gx < GW; gx++) {
                    int sum = 0;
                    for (int y = gy * AVG; y < (gy + 1) * AVG; y++) {
                        for (int x = gx * AVG; x < (gx + 1) * AVG; x++) {
                            int i = (y * CW + x) * 4;
                            sum += (77 * (rgba.get(i) & 255) + 150 * (rgba.get(i + 1) & 255) + 29 * (rgba.get(i + 2) & 255)) >> 8; // luma
                        }
                    }
                    cur[gy * GW + gx] = sum / (AVG * AVG);
                }
            }
            gridDesc = GW + "x" + GH + " from " + CW + "x" + CH + " (GPU readback)";
            analyze(SystemClock.elapsedRealtime());
        } catch (Throwable t) {
            state = "error: " + t.getMessage();
        }
    }

    private void lookOnce() {
        long now = SystemClock.elapsedRealtime();
        if (!source.isAvailable()) {
            state = "no preview";
            return;
        }
        if (small == null) small = Bitmap.createBitmap(CW, CH, Bitmap.Config.ARGB_8888);
        source.getBitmap(small); // GPU scales the current frame into the reused bitmap
        small.getPixels(pixels, 0, CW, 0, 0, CW, CH);
        for (int gy = 0; gy < GH; gy++) {
            for (int gx = 0; gx < GW; gx++) {
                int sum = 0;
                for (int y = gy * AVG; y < (gy + 1) * AVG; y++) {
                    for (int x = gx * AVG; x < (gx + 1) * AVG; x++) {
                        int p = pixels[y * CW + x];
                        sum += (77 * ((p >> 16) & 255) + 150 * ((p >> 8) & 255) + 29 * (p & 255)) >> 8; // luma
                    }
                }
                cur[gy * GW + gx] = sum / (AVG * AVG);
            }
        }
        gridDesc = GW + "x" + GH + " from " + CW + "x" + CH;
        analyze(now);
    }

    /** Compares the grid in cur with the previous one and updates the presence state. */
    private void analyze(long now) {
        looks++;
        if (havePrev) {
            int shift = 0;
            for (int i = 0; i < cur.length; i++) shift += cur[i] - prev[i];
            shift /= cur.length;
            int changed = 0;
            for (int i = 0; i < cur.length; i++) {
                if (Math.abs(cur[i] - prev[i] - shift) > threshold) changed++;
            }
            motionPercent = changed * 100f / cur.length;
            streak = motionPercent >= minPercent ? streak + 1 : 0;
            if (streak >= confirm) lastMotionAt = now;
        }
        int[] t = prev;
        prev = cur;
        cur = t;
        havePrev = true;
        present = lastMotionAt != 0 && now - lastMotionAt < holdMs;
        state = "running";
    }

    long secondsSinceMotion() {
        return lastMotionAt == 0 ? -1 : (SystemClock.elapsedRealtime() - lastMotionAt) / 1000;
    }

    JSONObject toJson() throws Exception {
        return new JSONObject()
                .put("present", present)
                .put("motionPercent", Math.round(motionPercent * 10) / 10.0)
                .put("secondsSinceMotion", secondsSinceMotion())
                .put("state", state)
                .put("looks", looks)
                .put("grid", gridDesc)
                .put("confirm", confirm)
                .put("periodMs", periodMs)
                .put("threshold", threshold)
                .put("minPercent", minPercent)
                .put("holdSec", holdMs / 1000);
    }
}
