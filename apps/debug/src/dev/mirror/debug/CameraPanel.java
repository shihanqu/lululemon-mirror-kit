package dev.mirror.debug;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.PixelFormat;
import android.graphics.SurfaceTexture;
import android.hardware.Camera;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.GLSurfaceView;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.TextureView;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.TextView;

import org.json.JSONObject;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;

import dev.mirror.common.RingLog;

/**
 * Camera preview (Camera1 API) with an info label.
 *
 * Default ("camLayer":"gl"): the preview is its own display layer. Camera frames arrive on an OpenGL texture
 * and one small GPU pass, the size of the preview box, draws them into a GLSurfaceView. The app's window is
 * never redrawn for a camera frame; on this GPU any window update costs about 6.5 ms.
 *
 * Why not hand camera buffers straight to the display hardware (a plain SurfaceView)? Measured on this board:
 * the camera driver then waits for each frame to reach the glass (about 47 ms) before it queues the next, so
 * the preview drops to 21-23 fps. With a GL texture in between it gets its buffers back at once and runs at
 * the sensor's 30 fps.
 *
 * Fallback ("camLayer":"texture"): a TextureView drawn inside the app's window.
 */
@SuppressWarnings("deprecation")
final class CameraPanel extends FrameLayout implements TextureView.SurfaceTextureListener {
    interface PixelListener {
        /** GL thread: a 48x64 RGBA copy of the whole frame (4 bytes per pixel, row order irrelevant). */
        void onPixels(ByteBuffer rgba, int w, int h);
    }

    TextureView texture;        // texture mode only
    private GlPreview gl;       // gl mode only
    final TextView overlay;
    boolean glMode;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private JSONObject cfg;
    private int displayRotationDeg;
    private Camera camera;
    private SurfaceTexture surfaceTex;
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

    // Presence looks (gl mode): a tiny GPU downscale read back every lookPeriodMs.
    volatile PixelListener pixelListener;
    private volatile long lookPeriodMs = 500;
    private volatile boolean cropMode = true, mirror;

    CameraPanel(Context c) {
        super(c);
        overlay = new TextView(c);
        overlay.setTextColor(0xFFFFFFFF);
        overlay.setTypeface(android.graphics.Typeface.MONOSPACE);
        overlay.setPadding(14, 8, 14, 8);
        overlay.setBackgroundColor(0x99000000);
    }

    private float boxAspect; // width/height of the camera box; 0 = fill the panel

    void configure(JSONObject cfg, int displayRotationDeg, int textPx, long lookPeriodMs) {
        this.cfg = cfg;
        this.lookPeriodMs = Math.max(100, lookPeriodMs);
        boxAspect = 0;
        String[] a = cfg.optString("camAspect", "").split(":");
        if (a.length == 2) {
            try {
                boxAspect = Float.parseFloat(a[0]) / Float.parseFloat(a[1]);
            } catch (NumberFormatException ignored) {
            }
        }
        this.displayRotationDeg = displayRotationDeg;
        cropMode = !"fit".equals(cfg.optString("camScale", "crop"));
        mirror = cfg.optBoolean("camMirror", false);
        scaleMode = cropMode ? "crop" : "fit";
        glMode = !"texture".equals(cfg.optString("camLayer", "gl"));
        removeAllViews();
        if (glMode) {
            gl = new GlPreview(getContext());
            addView(gl, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT, Gravity.CENTER));
        } else {
            texture = new TextureView(getContext());
            texture.setSurfaceTextureListener(this);
            addView(texture, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        }
        addView(overlay, new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.START));
        overlay.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, textPx);
        // A fixed width lets the once-a-second text update skip a full-window layout pass.
        overlay.setWidth((int) Math.ceil(overlay.getPaint().measureText(
                "CAM 0/1 front  1920x1080  30.0 fps  rot 270 flip  30-30  live  ")) + overlay.getPaddingLeft() + overlay.getPaddingRight());
    }

    void start() {
        wanted = true;
        if (gl != null) gl.onResume();
        if (surfaceTex != null) open();
        ui.removeCallbacks(watchdog);
        ui.postDelayed(watchdog, WATCH_MS);
    }

    void stop() {
        wanted = false;
        ui.removeCallbacks(watchdog);
        release();
        if (gl != null) gl.onPause();
    }

    // The camera sometimes starts but delivers no frames (seen after the screen restarts). If an open camera
    // shows no new frame for two checks in a row, reopen it.
    private static final long WATCH_MS = 2500;
    private long watchFrames = -1;
    private int watchStalls;
    volatile int stallReopens;
    private final Runnable watchdog = new Runnable() {
        @Override
        public void run() {
            if (!wanted) return;
            if (camera != null && isShown() && surfaceTex != null) {
                if (frames == watchFrames) {
                    if (++watchStalls >= 2) {
                        watchStalls = 0;
                        stallReopens++;
                        status = "no frames; reopening";
                        RingLog.add("camera: no frames for " + (2 * WATCH_MS) + " ms; reopening (" + stallReopens + ")");
                        open();
                    }
                } else {
                    watchStalls = 0;
                }
                watchFrames = frames;
            } else {
                watchStalls = 0;
            }
            ui.postDelayed(this, WATCH_MS);
        }
    };

    private final Runnable retry = new Runnable() {
        @Override
        public void run() {
            if (wanted && camera == null && surfaceTex != null) open();
        }
    };

    private void open() {
        release();
        watchStalls = 0;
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
            // Extra driver settings for experiments: "key=value;key=value".
            for (String kv : cfg.optString("camParams", "").split(";")) {
                int eq = kv.indexOf('=');
                if (eq > 0) p.set(kv.substring(0, eq).trim(), kv.substring(eq + 1).trim());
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
            camera.setPreviewTexture(surfaceTex);
            camera.startPreview();
            status = "live";
            applyTransform();
            RingLog.add("camera: open id=" + id + " " + previewW + "x" + previewH + " rot=" + rot + (glMode ? " own layer" : " texture"));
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

    /** The view the preview shows in. */
    View frameView() {
        return glMode ? gl : texture;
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
                View fv = frameView();
                if (fv == null) return;
                fv.setLayoutParams(lp);
                applyTransform();
            }
        });
    }

    /** Texture mode: scales the stretched preview back to its true aspect. (GL mode crops with texture coordinates.) */
    void applyTransform() {
        if (glMode || texture == null || cfg == null) return;
        int vw = texture.getWidth(), vh = texture.getHeight();
        if (vw == 0 || vh == 0 || previewW == 0) return;
        float ca = imageAspect();
        float va = (float) vw / vh;
        float sx = 1, sy = 1;
        if (cropMode) {
            if (ca > va) sx = ca / va; else sy = va / ca;
        } else {
            if (ca > va) sy = va / ca; else sx = ca / va;
        }
        if (mirror) sx = -sx;
        Matrix m = new Matrix();
        m.setScale(sx, sy, vw / 2f, vh / 2f);
        texture.setTransform(m);
    }

    /** Width/height of the camera image as displayed (after rotation). */
    private float imageAspect() {
        boolean swap = rotation == 90 || rotation == 270;
        return swap ? (float) previewH / previewW : (float) previewW / previewH;
    }

    private String lastLabel = "";

    void updateOverlay() {
        ui.post(new Runnable() {
            @Override
            public void run() {
                refreshLabel();
            }
        });
    }

    /**
     * UI thread. Called once a second together with every other text on screen, so they all land in one
     * window update (each window update is a long GPU job that can delay the waveform and camera layers).
     */
    void refreshLabel() {
        String s = String.format(Locale.US, "CAM %d/%d %s  %dx%d  %.1f fps  rot %d%s  %s  %s",
                cfg == null ? 0 : cfg.optInt("camId", 0), cameraCount, facing, previewW, previewH, fps, rotation,
                mirror ? " flip" : "", fpsRange, status);
        if (s.equals(lastLabel)) return;
        lastLabel = s;
        overlay.setText(s);
    }

    /** Counts one displayed camera frame (GL thread in gl mode, UI thread in texture mode). */
    private void countFrame() {
        frames++;
        fpsWindowFrames++;
        long now = SystemClock.elapsedRealtime();
        if (now - fpsWindowStart >= 1000) {
            fps = fpsWindowFrames * 1000f / (now - fpsWindowStart);
            fpsWindowStart = now;
            fpsWindowFrames = 0;
        }
    }

    /** Every parameter the camera HAL reports for the open camera (key=value, sorted). */
    String parameters() {
        if (camera == null) return "camera not open (" + status + ")";
        String[] kv = camera.getParameters().flatten().split(";");
        java.util.Arrays.sort(kv);
        return android.text.TextUtils.join("\n", kv);
    }

    /** Draws what the glass shows in the preview area into a screenshot canvas (window coordinates). */
    void drawSnapshot(Canvas c, boolean applyMatrix) {
        View fv = frameView();
        if (fv == null || fv.getWidth() == 0) return;
        int[] loc = new int[2];
        fv.getLocationInWindow(loc);
        c.save();
        c.clipRect(loc[0], loc[1], loc[0] + fv.getWidth(), loc[1] + fv.getHeight());
        c.translate(loc[0], loc[1]);
        c.drawColor(Color.BLACK); // the glass shows black where the preview doesn't reach
        try {
            Bitmap cam = glMode ? gl.capture() : (texture.isAvailable() ? texture.getBitmap() : null);
            if (cam != null) {
                if (!glMode && applyMatrix) c.concat(texture.getTransform(null));
                c.drawBitmap(cam, 0, 0, null);
                cam.recycle();
            }
        } catch (Throwable t) {
            RingLog.add("camera: snapshot failed " + t);
        }
        c.restore();
        int[] ol = new int[2];
        overlay.getLocationInWindow(ol);
        c.save();
        c.translate(ol[0], ol[1]);
        overlay.draw(c);
        c.restore();
    }

    // ------------------------------------------------------------ gl mode: the camera's own display layer

    private final class GlPreview extends GLSurfaceView implements GLSurfaceView.Renderer, SurfaceTexture.OnFrameAvailableListener {
        private static final int LOOK_W = 48, LOOK_H = 64;
        private int tex, program, aPos, aTex, uTexM;
        private SurfaceTexture st;
        private final float[] stm = new float[16];
        private int vw = 1, vh = 1;
        private final FloatBuffer quad = ByteBuffer.allocateDirect(16 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        private final AtomicInteger pending = new AtomicInteger();
        private int fbo, fboTex;
        private final ByteBuffer look = ByteBuffer.allocateDirect(LOOK_W * LOOK_H * 4).order(ByteOrder.nativeOrder());
        private long lastLookAt;

        GlPreview(Context c) {
            super(c);
            setEGLContextClientVersion(2);
            setEGLConfigChooser(8, 8, 8, 0, 0, 0); // full colour, no depth buffer
            getHolder().setFormat(PixelFormat.RGBX_8888);
            setPreserveEGLContextOnPause(true);
            setRenderer(this);
            setRenderMode(RENDERMODE_WHEN_DIRTY);  // one draw per camera frame
        }

        @Override
        public void onSurfaceCreated(GL10 unused, EGLConfig config) {
            int vs = shader(GLES20.GL_VERTEX_SHADER,
                    "attribute vec2 aPos; attribute vec2 aTex; uniform mat4 uTexM; varying vec2 vTex;"
                            + " void main() { gl_Position = vec4(aPos, 0.0, 1.0); vTex = (uTexM * vec4(aTex, 0.0, 1.0)).xy; }");
            int fs = shader(GLES20.GL_FRAGMENT_SHADER,
                    "#extension GL_OES_EGL_image_external : require\n"
                            + "precision mediump float; varying vec2 vTex; uniform samplerExternalOES sTex;"
                            + " void main() { gl_FragColor = texture2D(sTex, vTex); }");
            program = GLES20.glCreateProgram();
            GLES20.glAttachShader(program, vs);
            GLES20.glAttachShader(program, fs);
            GLES20.glLinkProgram(program);
            aPos = GLES20.glGetAttribLocation(program, "aPos");
            aTex = GLES20.glGetAttribLocation(program, "aTex");
            uTexM = GLES20.glGetUniformLocation(program, "uTexM");
            GLES20.glDisable(GLES20.GL_DEPTH_TEST);
            GLES20.glDisable(GLES20.GL_BLEND);

            int[] id = new int[1];
            GLES20.glGenTextures(1, id, 0);
            tex = id[0];
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tex);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);

            // Small off-screen target for presence looks.
            GLES20.glGenTextures(1, id, 0);
            fboTex = id[0];
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, fboTex);
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, LOOK_W, LOOK_H, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST);
            GLES20.glGenFramebuffers(1, id, 0);
            fbo = id[0];
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo);
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, fboTex, 0);
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);

            if (st != null) st.release();
            st = new SurfaceTexture(tex);
            st.setOnFrameAvailableListener(this);
            final SurfaceTexture ready = st;
            ui.post(new Runnable() {
                @Override
                public void run() {
                    surfaceTex = ready; // a new GL context means a new texture: (re)open the camera onto it
                    if (wanted) open();
                }
            });
        }

        private int shader(int type, String src) {
            int s = GLES20.glCreateShader(type);
            GLES20.glShaderSource(s, src);
            GLES20.glCompileShader(s);
            return s;
        }

        @Override
        public void onSurfaceChanged(GL10 unused, int width, int height) {
            vw = Math.max(1, width);
            vh = Math.max(1, height);
        }

        @Override
        public void onFrameAvailable(SurfaceTexture s) {
            pending.incrementAndGet();
            requestRender();
        }

        @Override
        public void onDrawFrame(GL10 unused) {
            boolean fresh = pending.getAndSet(0) > 0;
            drawScene();
            // Hand the frame over only once the GPU has finished it. Otherwise the display hardware waits for
            // it and the whole screen update, the waveform layer included, slips a refresh.
            GLES20.glFinish();
            if (!fresh) return;
            countFrame();
            PixelListener l = pixelListener;
            long now = SystemClock.elapsedRealtime();
            if (l != null && now - lastLookAt >= lookPeriodMs) {
                lastLookAt = now;
                // Presence look: the whole frame, shrunk by the GPU to 48x64 and read back (12 KB).
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo);
                GLES20.glViewport(0, 0, LOOK_W, LOOK_H);
                drawQuad(-1, -1, 1, 1, 0, 0, 1, 1);
                look.clear();
                GLES20.glReadPixels(0, 0, LOOK_W, LOOK_H, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, look);
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
                l.onPixels(look, LOOK_W, LOOK_H);
            }
        }

        /** Latches the newest camera frame and draws it into the back buffer, cropped or letterboxed. */
        private void drawScene() {
            st.updateTexImage();
            st.getTransformMatrix(stm);
            GLES20.glViewport(0, 0, vw, vh);
            GLES20.glClearColor(0f, 0f, 0f, 1f);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
            if (previewW == 0) return;
            float ca = imageAspect(), va = (float) vw / vh;
            float x = 1, y = 1, u0 = 0, u1 = 1, v0 = 0, v1 = 1;
            if (cropMode) {
                if (ca > va) {
                    float half = va / ca / 2;
                    u0 = 0.5f - half;
                    u1 = 0.5f + half;
                } else {
                    float half = ca / va / 2;
                    v0 = 0.5f - half;
                    v1 = 0.5f + half;
                }
            } else if (ca > va) {
                y = va / ca;
            } else {
                x = ca / va;
            }
            if (mirror) {
                float t = u0;
                u0 = u1;
                u1 = t;
            }
            drawQuad(-x, -y, x, y, u0, v0, u1, v1);
        }

        private void drawQuad(float x0, float y0, float x1, float y1, float u0, float v0, float u1, float v1) {
            quad.clear();
            quad.put(x0).put(y0).put(u0).put(v0);
            quad.put(x1).put(y0).put(u1).put(v0);
            quad.put(x0).put(y1).put(u0).put(v1);
            quad.put(x1).put(y1).put(u1).put(v1);
            GLES20.glUseProgram(program);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tex);
            GLES20.glUniformMatrix4fv(uTexM, 1, false, stm, 0);
            quad.position(0);
            GLES20.glEnableVertexAttribArray(aPos);
            GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 16, quad);
            quad.position(2);
            GLES20.glEnableVertexAttribArray(aTex);
            GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 16, quad);
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        }

        /** UI thread, for screenshots: redraws the current frame on the GL thread and reads it back. */
        Bitmap capture() throws InterruptedException {
            final Bitmap[] out = new Bitmap[1];
            final CountDownLatch done = new CountDownLatch(1);
            queueEvent(new Runnable() {
                @Override
                public void run() {
                    try {
                        if (st == null) return;
                        drawScene();
                        ByteBuffer bb = ByteBuffer.allocateDirect(vw * vh * 4).order(ByteOrder.nativeOrder());
                        GLES20.glReadPixels(0, 0, vw, vh, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, bb);
                        Bitmap raw = Bitmap.createBitmap(vw, vh, Bitmap.Config.ARGB_8888);
                        raw.copyPixelsFromBuffer(bb);
                        Matrix flip = new Matrix(); // GL rows run bottom-up
                        flip.setScale(1, -1, vw / 2f, vh / 2f);
                        out[0] = Bitmap.createBitmap(raw, 0, 0, vw, vh, flip, false);
                        raw.recycle();
                    } catch (Throwable t) {
                        RingLog.add("camera: capture failed " + t);
                    } finally {
                        done.countDown();
                    }
                }
            });
            done.await(1500, TimeUnit.MILLISECONDS);
            requestRender();
            return out[0];
        }
    }

    // ------------------------------------------------------------ SurfaceTextureListener (texture mode)

    @Override
    public void onSurfaceTextureAvailable(SurfaceTexture st, int w, int h) {
        surfaceTex = st;
        if (wanted) open();
    }

    @Override
    public void onSurfaceTextureSizeChanged(SurfaceTexture st, int w, int h) {
        applyTransform();
    }

    @Override
    public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
        release();
        surfaceTex = null;
        return true;
    }

    @Override
    public void onSurfaceTextureUpdated(SurfaceTexture st) {
        countFrame();
    }
}
