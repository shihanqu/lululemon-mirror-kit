package dev.mirror.debug;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.SystemClock;
import android.view.View;

import org.json.JSONObject;

import java.util.Locale;

import dev.mirror.common.RingLog;

/** Live microphone: scrolling min/max waveform of the last few seconds plus RMS/peak level. */
final class MicPanel extends View {
    private final Paint wave = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint axis = new Paint();
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint meter = new Paint();

    private float[] mins = new float[1], maxs = new float[1];
    private int head;               // next column to write
    private int samplesPerColumn = 48;
    private int sampleRate = 16000;
    private float seconds = 3f;

    private volatile Thread worker;
    volatile String status = "starting";
    volatile float rmsDb = -120, peakDb = -120, holdPeakDb = -120;
    volatile long samplesRead, readErrors;
    volatile int bufferBytes;
    volatile float callbacksPerSec;
    private long holdUntil;
    private long lastInvalidate;

    interface LoudListener {
        /** Returns how long the triggered sound plays, in ms (0 if nothing played). */
        long onLoud(float rmsDb);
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
        setBackgroundColor(0xFF050A08);
        wave.setColor(0xFF39E07A);
        wave.setStrokeWidth(1.5f);
        axis.setColor(0xFF1E3A2A);
        axis.setStrokeWidth(1);
        text.setColor(Color.WHITE);
        text.setTypeface(Typeface.MONOSPACE);
        meter.setColor(0xFF39E07A);
    }

    void configure(JSONObject cfg, int textPx) {
        sampleRate = cfg.optInt("sampleRate", 16000);
        seconds = (float) cfg.optDouble("waveSeconds", 3.0);
        text.setTextSize(textPx);
        triggerOn = cfg.optBoolean("soundTrigger", true);
        triggerDb = (float) cfg.optDouble("triggerDb", -20);
        cooldownMs = (long) (cfg.optDouble("soundCooldownSec", 10) * 1000);
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        synchronized (this) {
            int cols = Math.max(1, w);
            mins = new float[cols];
            maxs = new float[cols];
            head = 0;
            samplesPerColumn = Math.max(1, Math.round(sampleRate * seconds / cols));
        }
    }

    /** Ignore the microphone while our own sound plays. */
    void muteFor(long ms) {
        mutedUntil = SystemClock.elapsedRealtime() + ms + 400;
    }

    void start() {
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
                                mins[head] = colMin;
                                maxs[head] = colMax;
                                head = (head + 1) % mins.length;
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
                    if (triggerOn && ll != null && rmsDb > triggerDb && now - lastTrigger >= cooldownMs && now >= mutedUntil) {
                        lastTrigger = now;
                        long ms = ll.onLoud(rmsDb);
                        mutedUntil = now + ms + 400; // don't let the speaker re-trigger the mic
                    }
                    if (now - lastInvalidate >= 50) {
                        lastInvalidate = now;
                        postInvalidateOnAnimation();
                    }
                }
            } catch (InterruptedException e) {
                break;
            } catch (Throwable t) {
                status = "error: " + t.getMessage();
                RingLog.add("mic: " + t);
                postInvalidate();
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

    @Override
    protected void onDraw(Canvas c) {
        int w = getWidth(), h = getHeight();
        float mid = h / 2f;
        float amp = h * 0.45f;
        c.drawLine(0, mid, w, mid, axis);
        c.drawLine(0, mid - amp / 2, w, mid - amp / 2, axis);
        c.drawLine(0, mid + amp / 2, w, mid + amp / 2, axis);
        synchronized (this) {
            int cols = mins.length;
            for (int x = 0; x < cols && x < w; x++) {
                int i = (head + x) % cols; // oldest on the left
                float y1 = mid - maxs[i] * amp, y2 = mid - mins[i] * amp;
                if (y2 - y1 < 1) y2 = y1 + 1;
                c.drawLine(x, y1, x, y2, wave);
            }
        }
        // Level meter on the right edge: -60..0 dBFS.
        float frac = Math.max(0, Math.min(1, (rmsDb + 60) / 60f));
        meter.setColor(rmsDb > -6 ? 0xFFFF5252 : rmsDb > triggerDb ? 0xFFFFC145 : 0xFF39E07A);
        c.drawRect(w - 18, h - frac * h, w - 4, h, meter);
        float hold = Math.max(0, Math.min(1, (holdPeakDb + 60) / 60f));
        c.drawRect(w - 22, h - hold * h - 2, w, h - hold * h + 2, text);
        String line = String.format(Locale.US, "MIC %d Hz  RMS %6.1f dBFS  peak %6.1f  %s", sampleRate, rmsDb, holdPeakDb, status);
        c.drawText(line, 14, text.getTextSize() + 6, text);
        if (SystemClock.elapsedRealtime() < bannerUntil) {
            c.drawText("\u266A " + banner, 14, h - 14, text);
        }
    }
}
