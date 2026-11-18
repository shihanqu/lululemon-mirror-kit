package dev.mirror.debug;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.opengl.GLES20;
import android.opengl.GLSurfaceView;
import android.os.SystemClock;
import android.util.TypedValue;
import android.view.Gravity;
import android.widget.FrameLayout;
import android.widget.TextView;

import org.json.JSONObject;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.Locale;

import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;

import dev.mirror.common.RingLog;

/**
 * Live microphone: scrolling min/max waveform of the last few seconds plus RMS/peak level.
 *
 * The waveform is its own display layer: a small OpenGL surface with its own render thread, redrawn on every
 * display refresh (60 a second). The app's window isn't redrawn for it, which matters on this GPU: any
 * window update costs about 6.5 ms of GPU time, while this strip is a few thousand vertices in a small buffer.
 * The text sits in the window above the layer and only changes a few times a second.
 */
final class MicPanel extends FrameLayout {
    private static final int BG = 0xFF050A08, WAVE = 0xFF39E07A, AXIS = 0xFF1E3A2A;

    // Ring of min/max columns. It holds a little more than one screen width so the drawn window can trail
    // the newest column slightly and scroll at an even pace between audio buffers.
    private float[] mins = new float[1], maxs = new float[1];
    private long written;           // total columns written so far (guarded by this)
    private int samplesPerColumn = 48;
    private float colsPerSec = 333f;
    private int sampleRate = 16000;
    private float seconds = 3f;
    private boolean everyFrame = true; // false = every other display frame (waveFps 30)

    private final GLSurfaceView wave;
    private final TextView label, bannerView;
    private boolean running;
    private int frameNo;
    private String lastLabel = "", lastBanner = "";

    private volatile Thread worker;
    volatile String status = "starting";
    volatile float rmsDb = -120, peakDb = -120, holdPeakDb = -120;
    volatile long samplesRead, readErrors;
    volatile int bufferBytes;
    volatile float callbacksPerSec;
    volatile float drawFps;         // waveform frames actually rendered per second
    private long holdUntil;

    interface LoudListener {
        /** Called with the peak level that crossed the trigger. Returns how long the sound plays, in ms (0 if none). */
        long onLoud(float peakDb);
    }

    volatile LoudListener loudListener;
    private volatile boolean triggerOn = true;
    private volatile float triggerDb = -20f;
    private volatile long cooldownMs = 10000;
    private long lastTrigger = -1_000_000L;
    private volatile long mutedUntil;
    volatile String banner = "";
    volatile long bannerUntil;

    MicPanel(Context c) {
        super(c);
        wave = new GLSurfaceView(c);
        wave.setEGLContextClientVersion(2);
        wave.setEGLConfigChooser(5, 6, 5, 0, 0, 0);       // 16-bit colour, no depth buffer: half the memory traffic
        wave.getHolder().setFormat(PixelFormat.RGB_565);
        wave.setZOrderMediaOverlay(true);                 // above the camera layer where the cropped preview overflows
        wave.setPreserveEGLContextOnPause(true);
        wave.setEGLContextFactory(new HighPriorityContext());
        wave.setRenderer(new WaveRenderer());
        addView(wave, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        label = text(c);
        label.setPadding(14, 6, 14, 0);
        addView(label, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.TOP));
        bannerView = text(c);
        bannerView.setPadding(14, 0, 14, 8);
        addView(bannerView, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));
    }

    /**
     * Asks the GPU driver to schedule this layer's small jobs ahead of others (EGL_IMG_context_priority).
     * Falls back to a normal context where the driver doesn't know the attribute.
     */
    private static final class HighPriorityContext implements GLSurfaceView.EGLContextFactory {
        private static final int EGL_CONTEXT_CLIENT_VERSION = 0x3098;
        private static final int EGL_CONTEXT_PRIORITY_LEVEL_IMG = 0x3100, EGL_CONTEXT_PRIORITY_HIGH_IMG = 0x3101;

        @Override
        public javax.microedition.khronos.egl.EGLContext createContext(javax.microedition.khronos.egl.EGL10 egl,
                javax.microedition.khronos.egl.EGLDisplay display, EGLConfig config) {
            int[] high = {EGL_CONTEXT_CLIENT_VERSION, 2, EGL_CONTEXT_PRIORITY_LEVEL_IMG, EGL_CONTEXT_PRIORITY_HIGH_IMG,
                    javax.microedition.khronos.egl.EGL10.EGL_NONE};
            javax.microedition.khronos.egl.EGLContext c = egl.eglCreateContext(display, config,
                    javax.microedition.khronos.egl.EGL10.EGL_NO_CONTEXT, high);
            if (c != null && c != javax.microedition.khronos.egl.EGL10.EGL_NO_CONTEXT) {
                RingLog.add("mic: waveform GL context at high priority");
                return c;
            }
            egl.eglGetError(); // clear the failed attempt
            int[] plain = {EGL_CONTEXT_CLIENT_VERSION, 2, javax.microedition.khronos.egl.EGL10.EGL_NONE};
            return egl.eglCreateContext(display, config, javax.microedition.khronos.egl.EGL10.EGL_NO_CONTEXT, plain);
        }

        @Override
        public void destroyContext(javax.microedition.khronos.egl.EGL10 egl, javax.microedition.khronos.egl.EGLDisplay display,
                javax.microedition.khronos.egl.EGLContext context) {
            egl.eglDestroyContext(display, context);
        }
    }

    private static TextView text(Context c) {
        TextView t = new TextView(c);
        t.setTextColor(Color.WHITE);
        t.setTypeface(Typeface.MONOSPACE);
        t.setSingleLine(true);
        t.setIncludeFontPadding(false);
        return t;
    }

    void configure(JSONObject cfg, int textPx) {
        sampleRate = cfg.optInt("sampleRate", 16000);
        seconds = (float) cfg.optDouble("waveSeconds", 3.0);
        everyFrame = cfg.optInt("waveFps", 60) > 30;
        wave.setRenderMode(everyFrame ? GLSurfaceView.RENDERMODE_CONTINUOUSLY : GLSurfaceView.RENDERMODE_WHEN_DIRTY);
        label.setTextSize(TypedValue.COMPLEX_UNIT_PX, textPx);
        bannerView.setTextSize(TypedValue.COMPLEX_UNIT_PX, textPx);
        triggerOn = cfg.optBoolean("soundTrigger", true);
        triggerDb = (float) cfg.optDouble("triggerDb", -20);
        cooldownMs = (long) (cfg.optDouble("soundCooldownSec", 10) * 1000);
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        super.onSizeChanged(w, h, ow, oh);
        synchronized (this) {
            int cols = Math.max(1, w);
            samplesPerColumn = Math.max(1, Math.round(sampleRate * seconds / cols));
            colsPerSec = (float) sampleRate / samplesPerColumn;
            int cap = cols + (int) Math.ceil(colsPerSec * 0.5f) + 1;
            mins = new float[cap];
            maxs = new float[cap];
            written = 0;
        }
    }

    /** Ignore the microphone while our own sound plays. */
    void muteFor(long ms) {
        mutedUntil = SystemClock.elapsedRealtime() + ms + 400;
    }

    /** UI-thread timer, only used when the waveform runs at half rate (waveFps 30): a render request every other refresh. */
    private final Runnable frame = new Runnable() {
        @Override
        public void run() {
            if (!running || everyFrame) return;
            if (++frameNo % 2 == 0) wave.requestRender();
            postOnAnimation(this);
        }
    };

    /**
     * UI thread. Called once a second together with every other text on screen (one window update for all of
     * it); the live level is the meter bar, which is part of the waveform layer.
     */
    void refreshText() {
        String s = String.format(Locale.US, "MIC %d Hz  RMS %6.1f dBFS  peak %6.1f  (trigger %s)  %s", sampleRate, rmsDb, holdPeakDb,
                triggerOn ? String.format(Locale.US, "%.0f", triggerDb) : "off", status);
        if (!s.equals(lastLabel)) {
            lastLabel = s;
            label.setText(s);
        }
        String b = SystemClock.elapsedRealtime() < bannerUntil ? "♪ " + banner : "";
        if (!b.equals(lastBanner)) {
            lastBanner = b;
            bannerView.setText(b);
        }
    }

    void start() {
        if (!running) {
            running = true;
            wave.onResume();
            if (!everyFrame) postOnAnimation(frame);
        }
        if (worker != null) return;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                loop();
            }
        }, "mic");
        t.setPriority(Thread.MAX_PRIORITY);
        worker = t;
        t.start();
    }

    /** Stops capture and waits briefly so the recorder is released before a new one starts. */
    void stop() {
        if (running) {
            running = false;
            removeCallbacks(frame);
            wave.onPause();
        }
        Thread t = worker;
        worker = null;
        if (t != null) {
            t.interrupt();
            try {
                t.join(800);
            } catch (InterruptedException ignored) {
            }
        }
    }

    private void loop() {
        while (worker == Thread.currentThread()) {
            AudioRecord rec = null;
            try {
                int min = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
                if (min <= 0) throw new IllegalStateException("unsupported rate " + sampleRate + " (" + min + ")");
                bufferBytes = Math.max(min * 2, 8192);
                rec = new AudioRecord(MediaRecorder.AudioSource.MIC, sampleRate, AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT, bufferBytes);
                if (rec.getState() != AudioRecord.STATE_INITIALIZED) throw new IllegalStateException("AudioRecord not initialized (permission?)");
                rec.startRecording();
                status = "live";
                RingLog.add("mic: recording " + sampleRate + " Hz, buffer " + bufferBytes);
                short[] buf = new short[Math.max(256, sampleRate / 50)]; // 20 ms reads
                int colCount = 0;
                int zeroReads = 0;
                float colMin = 0, colMax = 0;
                long winStart = SystemClock.elapsedRealtime();
                int winCalls = 0;
                while (worker == Thread.currentThread()) {
                    int n = rec.read(buf, 0, buf.length);
                    if (n <= 0) {
                        readErrors++;
                        status = "read error " + n;
                        if (++zeroReads > 25) throw new IllegalStateException("no audio data; reopening");
                        Thread.sleep(50);
                        continue;
                    }
                    zeroReads = 0;
                    winCalls++;
                    long now = SystemClock.elapsedRealtime();
                    if (now - winStart >= 1000) {
                        callbacksPerSec = winCalls * 1000f / (now - winStart);
                        winStart = now;
                        winCalls = 0;
                    }
                    double sum = 0;
                    int peak = 0;
                    synchronized (this) {
                        for (int i = 0; i < n; i++) {
                            int s = buf[i];
                            sum += (double) s * s;
                            int a = Math.abs(s);
                            if (a > peak) peak = a;
                            float f = s / 32768f;
                            if (colCount == 0) {
                                colMin = f;
                                colMax = f;
                            } else {
                                if (f < colMin) colMin = f;
                                if (f > colMax) colMax = f;
                            }
                            if (++colCount >= samplesPerColumn) {
                                int slot = (int) (written % mins.length);
                                mins[slot] = colMin;
                                maxs[slot] = colMax;
                                written++;
                                colCount = 0;
                            }
                        }
                    }
                    samplesRead += n;
                    rmsDb = toDb(Math.sqrt(sum / n) / 32768.0);
                    peakDb = toDb(peak / 32768.0);
                    if (peakDb >= holdPeakDb || now > holdUntil) {
                        holdPeakDb = peakDb;
                        holdUntil = now + 1500;
                    }
                    LoudListener ll = loudListener;
                    // The trigger compares the PEAK, the same number shown on screen. (It used to compare the 20 ms
                    // average, which for a clap sits about 9 dB under its peak, so a clap peaking at -0.5 dBFS
                    // never reached a -6 threshold.)
                    if (triggerOn && ll != null && peakDb > triggerDb && now - lastTrigger >= cooldownMs && now >= mutedUntil) {
                        lastTrigger = now;
                        long ms = ll.onLoud(peakDb);
                        mutedUntil = now + ms + 400; // don't let the speaker re-trigger the mic
                    }
                }
            } catch (InterruptedException e) {
                break;
            } catch (Throwable t) {
                status = "error: " + t.getMessage();
                RingLog.add("mic: " + t);
                try {
                    Thread.sleep(1500);
                } catch (InterruptedException e) {
                    break;
                }
            } finally {
                if (rec != null) {
                    try {
                        rec.stop();
                    } catch (Throwable ignored) {
                    }
                    rec.release();
                }
            }
        }
        status = "stopped";
    }

    private static float toDb(double v) {
        return v <= 1e-6 ? -120f : (float) (20 * Math.log10(v));
    }

    private int meterColor() {
        // Follows the held peak: yellow once it is above the trigger level, red when it is about to clip.
        return holdPeakDb > -1 ? 0xFFFF5252 : holdPeakDb > triggerDb ? 0xFFFFC145 : WAVE;
    }

    /**
     * Fills out[] with x0,y0,x1,y1 per waveform column (pixel coordinates, oldest on the left) for the window
     * that ends at column endCol. Returns the number of floats written. Caller holds the lock.
     */
    private int fillColumns(float[] out, int at, int cols, long endCol, float mid, float amp) {
        int cap = mins.length;
        long oldest = Math.max(0, written - cap);
        for (int x = 0; x < cols; x++) {
            long col = endCol - cols + x;
            if (col < oldest || col < 0) continue;
            int i = (int) (col % cap);
            float y1 = mid - maxs[i] * amp, y2 = mid - mins[i] * amp;
            if (y2 - y1 < 1) y2 = y1 + 1;
            float fx = x + 0.5f;
            out[at++] = fx;
            out[at++] = y1;
            out[at++] = fx;
            out[at++] = y2;
        }
        return at;
    }

    // ------------------------------------------------------------ the waveform layer (GL thread)

    private final class WaveRenderer implements GLSurfaceView.Renderer {
        private int program, aPos, uColor;
        private int w = 1, h = 1;
        private float[] v = new float[16];
        private FloatBuffer vb;
        private double shownCols;   // column at the right edge
        private long lastNs, fpsStartNs;
        private int fpsFrames;

        @Override
        public void onSurfaceCreated(GL10 unused, EGLConfig config) {
            int vs = shader(GLES20.GL_VERTEX_SHADER, "attribute vec2 aPos; void main() { gl_Position = vec4(aPos, 0.0, 1.0); }");
            int fs = shader(GLES20.GL_FRAGMENT_SHADER, "precision mediump float; uniform vec4 uColor; void main() { gl_FragColor = uColor; }");
            program = GLES20.glCreateProgram();
            GLES20.glAttachShader(program, vs);
            GLES20.glAttachShader(program, fs);
            GLES20.glLinkProgram(program);
            aPos = GLES20.glGetAttribLocation(program, "aPos");
            uColor = GLES20.glGetUniformLocation(program, "uColor");
            GLES20.glDisable(GLES20.GL_DEPTH_TEST);
            GLES20.glDisable(GLES20.GL_BLEND);
            GLES20.glDisable(GLES20.GL_DITHER);
            GLES20.glLineWidth(1f);
        }

        private int shader(int type, String src) {
            int s = GLES20.glCreateShader(type);
            GLES20.glShaderSource(s, src);
            GLES20.glCompileShader(s);
            return s;
        }

        @Override
        public void onSurfaceChanged(GL10 unused, int width, int height) {
            w = Math.max(1, width);
            h = Math.max(1, height);
            GLES20.glViewport(0, 0, w, h);
            v = new float[(3 + w) * 4 + 2 * 12]; // axis lines + one line per column, then two rectangles
            vb = ByteBuffer.allocateDirect(v.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
            shownCols = 0;
            lastNs = 0;
        }

        @Override
        public void onDrawFrame(GL10 unused) {
            long nowNs = System.nanoTime();
            float mid = h / 2f, amp = h * 0.45f;
            int n = 0;
            n = line(n, 0, mid, w, mid);
            n = line(n, 0, mid - amp / 2, w, mid - amp / 2);
            n = line(n, 0, mid + amp / 2, w, mid + amp / 2);
            final int axisEnd = n;
            synchronized (MicPanel.this) {
                // Scroll by time, not by audio buffer arrival: trail the newest column by ~60 ms and nudge the
                // speed to hold that gap, so motion stays even while 20 ms buffers arrive in bursts.
                float lagTarget = colsPerSec * 0.06f;
                double dt = lastNs == 0 ? 0 : Math.min(0.1, (nowNs - lastNs) / 1e9);
                double lag = written - shownCols;
                double speed = colsPerSec * Math.max(0.25, Math.min(2.0, 1 + 0.5 * (lag - lagTarget) / lagTarget));
                shownCols += dt * speed;
                if (shownCols > written) shownCols = written;
                if (shownCols < written - lagTarget * 4) shownCols = written - lagTarget * 4;
                n = fillColumns(v, n, Math.min(w, (v.length - 36) / 4), (long) shownCols, mid, amp);
            }
            lastNs = nowNs;
            final int waveEnd = n;
            // Level meter on the right edge (-60..0 dBFS) and the peak-hold tick.
            float frac = Math.max(0, Math.min(1, (rmsDb + 60) / 60f));
            n = rect(n, w - 18, h - frac * h, w - 4, h);
            float hold = Math.max(0, Math.min(1, (holdPeakDb + 60) / 60f));
            n = rect(n, w - 22, h - hold * h - 2, w, h - hold * h + 2);
            // Pixels (origin top-left) -> clip space.
            for (int i = 0; i < n; i += 2) {
                v[i] = v[i] * 2f / w - 1f;
                v[i + 1] = 1f - v[i + 1] * 2f / h;
            }
            vb.clear();
            vb.put(v, 0, n);
            vb.position(0);

            GLES20.glClearColor(((BG >> 16) & 255) / 255f, ((BG >> 8) & 255) / 255f, (BG & 255) / 255f, 1f);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
            GLES20.glUseProgram(program);
            GLES20.glEnableVertexAttribArray(aPos);
            GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, vb);
            color(AXIS);
            GLES20.glDrawArrays(GLES20.GL_LINES, 0, axisEnd / 2);
            color(WAVE);
            if (waveEnd > axisEnd) GLES20.glDrawArrays(GLES20.GL_LINES, axisEnd / 2, (waveEnd - axisEnd) / 2);
            color(meterColor());
            GLES20.glDrawArrays(GLES20.GL_TRIANGLES, waveEnd / 2, 6);
            color(Color.WHITE);
            GLES20.glDrawArrays(GLES20.GL_TRIANGLES, waveEnd / 2 + 6, 6);

            fpsFrames++;
            if (fpsStartNs == 0) fpsStartNs = nowNs;
            if (nowNs - fpsStartNs >= 1_000_000_000L) {
                drawFps = fpsFrames * 1e9f / (nowNs - fpsStartNs);
                fpsFrames = 0;
                fpsStartNs = nowNs;
            }
        }

        private void color(int argb) {
            GLES20.glUniform4f(uColor, ((argb >> 16) & 255) / 255f, ((argb >> 8) & 255) / 255f, (argb & 255) / 255f, 1f);
        }

        private int line(int n, float x0, float y0, float x1, float y1) {
            v[n++] = x0;
            v[n++] = y0 + 0.5f;
            v[n++] = x1;
            v[n++] = y1 + 0.5f;
            return n;
        }

        private int rect(int n, float l, float t, float r, float b) {
            v[n++] = l; v[n++] = t; v[n++] = r; v[n++] = t; v[n++] = l; v[n++] = b;
            v[n++] = r; v[n++] = t; v[n++] = r; v[n++] = b; v[n++] = l; v[n++] = b;
            return n;
        }
    }

    // ------------------------------------------------------------ screenshots

    /** Redraws the waveform layer with a normal canvas (window coordinates); a display layer can't be read back. */
    void drawSnapshot(Canvas c) {
        int w = getWidth(), h = getHeight();
        if (w == 0 || h == 0) return;
        int[] loc = new int[2];
        getLocationInWindow(loc);
        c.save();
        c.clipRect(loc[0], loc[1], loc[0] + w, loc[1] + h);
        c.translate(loc[0], loc[1]);
        c.drawColor(BG);
        Paint p = new Paint();
        p.setStrokeWidth(1f);
        float mid = h / 2f, amp = h * 0.45f;
        p.setColor(AXIS);
        c.drawLine(0, mid, w, mid, p);
        c.drawLine(0, mid - amp / 2, w, mid - amp / 2, p);
        c.drawLine(0, mid + amp / 2, w, mid + amp / 2, p);
        float[] pts = new float[w * 4];
        int n;
        synchronized (this) {
            n = fillColumns(pts, 0, w, written, mid, amp);
        }
        p.setColor(WAVE);
        if (n > 0) c.drawLines(pts, 0, n, p);
        float frac = Math.max(0, Math.min(1, (rmsDb + 60) / 60f));
        p.setColor(meterColor());
        c.drawRect(w - 18, h - frac * h, w - 4, h, p);
        float hold = Math.max(0, Math.min(1, (holdPeakDb + 60) / 60f));
        p.setColor(Color.WHITE);
        c.drawRect(w - 22, h - hold * h - 2, w, h - hold * h + 2, p);
        c.translate(label.getLeft(), label.getTop());
        label.draw(c);
        c.translate(bannerView.getLeft() - label.getLeft(), bannerView.getTop() - label.getTop());
        bannerView.draw(c);
        c.restore();
    }
}
