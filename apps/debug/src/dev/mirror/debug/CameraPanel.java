package dev.mirror.debug;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.SurfaceTexture;
import android.hardware.Camera;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.TextureView;
import android.widget.FrameLayout;
import android.widget.TextView;

import org.json.JSONObject;

import java.util.List;
import java.util.Locale;

import dev.mirror.common.RingLog;

/** Camera preview (Camera1 API on a TextureView, so screenshots can include it) with an info overlay. */
@SuppressWarnings("deprecation")
final class CameraPanel extends FrameLayout implements TextureView.SurfaceTextureListener {
    final TextureView texture;
    final TextView overlay;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private JSONObject cfg;
    private int displayRotationDeg;
    private Camera camera;
    private SurfaceTexture surface;
    private boolean wanted;

    // Stats read by Stats/MainActivity.
    volatile String status = "starting";
    volatile int previewW, previewH, rotation, cameraCount;
    volatile String facing = "?";
    volatile int sensorOrientation;
    volatile float fps;
    volatile String fpsRange = "";
    volatile String scaleMode = "";
    volatile long frames;
    private long fpsWindowStart = SystemClock.elapsedRealtime();
    private int fpsWindowFrames;

    CameraPanel(Context c) {
        super(c);
        setBackgroundColor(Color.BLACK);
        texture = new TextureView(c);
        texture.setSurfaceTextureListener(this);
        addView(texture, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        overlay = new TextView(c);
        overlay.setTextColor(0xFFFFFFFF);
        overlay.setShadowLayer(4, 0, 0, 0xFF000000);
        overlay.setTypeface(android.graphics.Typeface.MONOSPACE);
        overlay.setPadding(14, 8, 14, 8);
        overlay.setBackgroundColor(0x99000000);
        addView(overlay, new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.START));
    }

    private float boxAspect; // width/height of the camera box; 0 = fill the panel

    void configure(JSONObject cfg, int displayRotationDeg, int textPx) {
        this.cfg = cfg;
        boxAspect = 0;
        String[] a = cfg.optString("camAspect", "").split(":");
        if (a.length == 2) {
            try {
                boxAspect = Float.parseFloat(a[0]) / Float.parseFloat(a[1]);
            } catch (NumberFormatException ignored) {
            }
        }
        this.displayRotationDeg = displayRotationDeg;
        overlay.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, textPx);
    }

    void start() {
        wanted = true;
        if (surface != null) open();
    }

    void stop() {
        wanted = false;
        release();
    }

    private final Runnable retry = new Runnable() {
        @Override
        public void run() {
            if (wanted && camera == null && surface != null) open();
        }
    };

    private void open() {
        release();
        int id = cfg.optInt("camId", 0);
        try {
            cameraCount = Camera.getNumberOfCameras();
            if (cameraCount == 0) {
                status = "no camera found";
                updateOverlay();
                return;
            }
            Camera.CameraInfo info = new Camera.CameraInfo();
            Camera.getCameraInfo(id, info);
            facing = info.facing == Camera.CameraInfo.CAMERA_FACING_FRONT ? "front" : "back";
            sensorOrientation = info.orientation;
            camera = Camera.open(id);
            Camera.Parameters p = camera.getParameters();
            Camera.Size best = pickSize(p.getSupportedPreviewSizes(), cfg.optInt("previewW", 1280), cfg.optInt("previewH", 720));
            p.setPreviewSize(best.width, best.height);
            List<String> fm = p.getSupportedFocusModes();
            if (fm != null && fm.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO)) {
                p.setFocusMode(Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO);
            }
            int ev = Math.max(p.getMinExposureCompensation(), Math.min(p.getMaxExposureCompensation(), cfg.optInt("camExposureComp", 0)));
            p.setExposureCompensation(ev);
            String iso = cfg.optString("camIso", "auto");
            String isoValues = p.get("iso-values");
            if (isoValues != null && java.util.Arrays.asList(isoValues.split(",")).contains(iso)) p.set("iso", iso);
            int[] range = pickFps(p.getSupportedPreviewFpsRange(), "variable".equals(cfg.optString("camFps", "fixed30")));
            if (range != null) {
                p.setPreviewFpsRange(range[0], range[1]);
                fpsRange = (range[0] / 1000) + "-" + (range[1] / 1000);
            }
            camera.setParameters(p);
            previewW = best.width;
            previewH = best.height;
            int rot = cfg.optInt("camRotation", -1);
            if (rot < 0) {
                rot = info.facing == Camera.CameraInfo.CAMERA_FACING_FRONT
                        ? (360 - (info.orientation + displayRotationDeg) % 360) % 360
                        : (info.orientation - displayRotationDeg + 360) % 360;
            }
            rotation = rot;
            camera.setDisplayOrientation(rot);
            camera.setErrorCallback(new Camera.ErrorCallback() {
                @Override
                public void onError(int error, Camera c) {
                    status = "camera error " + error + "; reopening";
                    RingLog.add("camera: error " + error);
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            release();
                            ui.postDelayed(retry, 3000);
                        }
                    });
                }
            });
            camera.setPreviewTexture(surface);
            camera.startPreview();
            status = "live";
            applyTransform();
            RingLog.add("camera: open id=" + id + " " + previewW + "x" + previewH + " rot=" + rot);
        } catch (Throwable t) {
            status = "error: " + t.getMessage();
            RingLog.add("camera: open failed " + t);
            release();
            ui.postDelayed(retry, 5000);
        }
        updateOverlay();
    }

    private void release() {
        ui.removeCallbacks(retry);
        if (camera != null) {
            try {
                camera.stopPreview();
            } catch (Throwable ignored) {
            }
            camera.release();
            camera = null;
        }
    }

    private static Camera.Size pickSize(List<Camera.Size> sizes, int w, int h) {
        Camera.Size best = sizes.get(0);
        long bestScore = Long.MAX_VALUE;
        for (Camera.Size s : sizes) {
            long score = Math.abs((long) s.width * s.height - (long) w * h) + (s.width == w && s.height == h ? -1_000_000_000L : 0);
            if (score < bestScore) {
                bestScore = score;
                best = s;
            }
        }
        return best;
    }

    private static int[] pickFps(List<int[]> ranges, boolean variable) {
        if (ranges == null) return null;
        int[] best = null;
        for (int[] r : ranges) {
            // fixed30: highest max, then highest min. variable: highest max, then lowest min.
            if (best == null || r[1] > best[1] || (r[1] == best[1] && (variable ? r[0] < best[0] : r[0] > best[0]))) best = r;
        }
        return best;
    }

    /** Sizes the preview box: the largest centred rectangle of the configured aspect that fits the panel. */
    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        super.onSizeChanged(w, h, ow, oh);
        int bw = w, bh = h;
        if (boxAspect > 0 && w > 0 && h > 0) {
            if ((float) w / h > boxAspect) bw = Math.round(h * boxAspect); else bh = Math.round(w / boxAspect);
        }
        final LayoutParams lp = new LayoutParams(bw, bh, Gravity.CENTER);
        post(new Runnable() {
            @Override
            public void run() {
                texture.setLayoutParams(lp);
            }
        });
    }

    /** Scales the stretched preview back to its true aspect ratio: crop fills the box, fit letterboxes. */
    void applyTransform() {
        int vw = texture.getWidth(), vh = texture.getHeight();
        if (vw == 0 || vh == 0 || previewW == 0) return;
        boolean swap = rotation == 90 || rotation == 270;
        float ca = swap ? (float) previewH / previewW : (float) previewW / previewH;
        float va = (float) vw / vh;
        boolean crop = !"fit".equals(cfg.optString("camScale", "crop"));
        scaleMode = crop ? "crop" : "fit";
        float sx = 1, sy = 1;
        if (crop) {
            if (ca > va) sx = ca / va; else sy = va / ca;
        } else {
            if (ca > va) sy = va / ca; else sx = ca / va;
        }
        if (cfg.optBoolean("camMirror", false)) sx = -sx;
        Matrix m = new Matrix();
        m.setScale(sx, sy, vw / 2f, vh / 2f);
        texture.setTransform(m);
    }

    void updateOverlay() {
        ui.post(new Runnable() {
            @Override
            public void run() {
                overlay.setText(String.format(Locale.US, "CAM %d/%d %s  %dx%d  %.1f fps  rot %d%s  %s  %s",
                        cfg == null ? 0 : cfg.optInt("camId", 0), cameraCount, facing, previewW, previewH, fps, rotation,
                        cfg != null && cfg.optBoolean("camMirror", false) ? " flip" : "", fpsRange, status));
            }
        });
    }

    /** Every parameter the camera HAL reports for the open camera (key=value, sorted). */
    String parameters() {
        if (camera == null) return "camera not open (" + status + ")";
        String[] kv = camera.getParameters().flatten().split(";");
        java.util.Arrays.sort(kv);
        return android.text.TextUtils.join("\n", kv);
    }

    Bitmap snapshot() {
        return texture.isAvailable() ? texture.getBitmap() : null;
    }

    // ------------------------------------------------------------ SurfaceTextureListener

    @Override
    public void onSurfaceTextureAvailable(SurfaceTexture st, int w, int h) {
        surface = st;
        if (wanted) open();
    }

    @Override
    public void onSurfaceTextureSizeChanged(SurfaceTexture st, int w, int h) {
        applyTransform();
    }

    @Override
    public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
        release();
        surface = null;
        return true;
    }

    @Override
    public void onSurfaceTextureUpdated(SurfaceTexture st) {
        frames++;
        fpsWindowFrames++;
        long now = SystemClock.elapsedRealtime();
        if (now - fpsWindowStart >= 1000) {
            fps = fpsWindowFrames * 1000f / (now - fpsWindowStart);
            fpsWindowStart = now;
            fpsWindowFrames = 0;
            updateOverlay();
        }
    }
}
