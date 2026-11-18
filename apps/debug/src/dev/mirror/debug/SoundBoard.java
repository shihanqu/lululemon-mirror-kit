package dev.mirror.debug;

import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.SystemClock;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.Random;

import dev.mirror.common.RingLog;

/** Five synthesized demo sounds (no audio files), played on the speakers through AudioTrack. */
final class SoundBoard {
    static final String[] NAMES = {"Laser zap", "Chime arpeggio", "8-bit power-up", "Sonar ping", "UFO warble"};
    private static final int RATE = 44100;

    private final short[][] clips = new short[NAMES.length][];
    private final Random rnd = new Random();
    private volatile float volume = 0.7f;
    private int last = -1;
    private volatile boolean ready;

    volatile String lastName = "";
    volatile String lastTime = "";
    volatile int played;
    volatile long playingUntil;

    void setVolume(float v) {
        volume = Math.max(0f, Math.min(1f, v));
    }

    /** Synthesizes the clips in the background (about 1 MB of PCM in total). */
    void prepare() {
        new Thread(new Runnable() {
            @Override
            public void run() {
                clips[0] = laser();
                clips[1] = chime();
                clips[2] = powerUp();
                clips[3] = sonar();
                clips[4] = ufo();
                ready = true;
                RingLog.add("sound: 5 clips ready");
            }
        }, "synth").start();
    }

    /** Plays a random clip, never the same one twice in a row. Returns its length in ms, or 0. */
    synchronized long playRandom() {
        if (!ready) return 0;
        int i;
        do {
            i = rnd.nextInt(NAMES.length);
        } while (i == last && NAMES.length > 1);
        last = i;
        return play(i);
    }

    synchronized long play(int i) {
        if (!ready || i < 0 || i >= clips.length) return 0;
        final short[] pcm = clips[i];
        final long ms = pcm.length * 1000L / RATE;
        lastName = NAMES[i];
        lastTime = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
        played++;
        playingUntil = SystemClock.elapsedRealtime() + ms;
        final float vol = volume;
        new Thread(new Runnable() {
            @Override
            public void run() {
                AudioTrack t = null;
                try {
                    t = new AudioTrack(AudioManager.STREAM_MUSIC, RATE, AudioFormat.CHANNEL_OUT_MONO,
                            AudioFormat.ENCODING_PCM_16BIT, pcm.length * 2, AudioTrack.MODE_STATIC);
                    t.write(pcm, 0, pcm.length);
                    t.setStereoVolume(vol, vol);
                    t.play();
                    Thread.sleep(ms + 150);
                } catch (Throwable e) {
                    RingLog.add("sound: play failed " + e);
                } finally {
                    if (t != null) {
                        try {
                            t.stop();
                        } catch (Throwable ignored) {
                        }
                        t.release();
                    }
                }
            }
        }, "sound").start();
        RingLog.add("sound: playing " + NAMES[i] + " (" + ms + " ms)");
        return ms;
    }

    // ------------------------------------------------------------------ synthesis

    private static float[] buf(double seconds) {
        return new float[(int) (seconds * RATE)];
    }

    /** Normalizes to 0.85 peak, adds 5 ms fades, converts to 16-bit. */
    private static short[] finish(float[] x) {
        float peak = 1e-6f;
        for (float v : x) peak = Math.max(peak, Math.abs(v));
        int fade = RATE / 200;
        short[] out = new short[x.length];
        for (int i = 0; i < x.length; i++) {
            float g = 0.85f / peak;
            if (i < fade) g *= i / (float) fade;
            if (i > x.length - fade) g *= (x.length - i) / (float) fade;
            out[i] = (short) Math.max(-32767, Math.min(32767, x[i] * g * 32767));
        }
        return out;
    }

    /** Descending pitch sweep with a buzzy edge. */
    private static short[] laser() {
        float[] x = buf(0.55);
        double ph = 0;
        for (int i = 0; i < x.length; i++) {
            double t = (double) i / RATE;
            double f = 2200 * Math.exp(-t * 7) + 140;
            ph += 2 * Math.PI * f / RATE;
            double s = Math.sin(ph) + 0.35 * Math.sin(3 * ph) + 0.15 * Math.sin(5 * ph);
            x[i] = (float) (s * Math.exp(-t * 3.5));
        }
        return finish(x);
    }

    /** C-E-G-C bell tones, slightly inharmonic partials, overlapping decays. */
    private static short[] chime() {
        float[] x = buf(1.9);
        double[] notes = {1046.50, 1318.51, 1567.98, 2093.00};
        double[] partial = {1.0, 2.0, 2.76, 4.07};
        double[] amp = {1.0, 0.45, 0.25, 0.12};
        for (int n = 0; n < notes.length; n++) {
            int start = (int) (n * 0.13 * RATE);
            for (int i = start; i < x.length; i++) {
                double t = (double) (i - start) / RATE;
                double env = Math.exp(-t * 2.6) * Math.min(1, t * 400);
                double s = 0;
                for (int p = 0; p < partial.length; p++) {
                    s += amp[p] * Math.sin(2 * Math.PI * notes[n] * partial[p] * t) * Math.exp(-t * p * 1.5);
                }
                x[i] += (float) (s * env * 0.6);
            }
        }
        return finish(x);
    }

    /** Rising square-wave arpeggio, game style. */
    private static short[] powerUp() {
        double[] notes = {523.25, 659.25, 783.99, 1046.50, 1318.51, 1567.98, 2093.00};
        double step = 0.075;
        float[] x = buf(notes.length * step + 0.35);
        double ph = 0;
        for (int i = 0; i < x.length; i++) {
            double t = (double) i / RATE;
            int k = Math.min(notes.length - 1, (int) (t / step));
            double f = notes[k] * (1 + 0.02 * ((t % step) / step)); // tiny upward slide per note
            ph += f / RATE;
            double sq = (ph % 1.0) < 0.5 ? 1 : -1;
            double env = t < notes.length * step ? 1 : Math.exp(-(t - notes.length * step) * 9);
            x[i] = (float) (sq * env * 0.5);
        }
        return finish(x);
    }

    /** A ping with two fading echoes. */
    private static short[] sonar() {
        float[] x = buf(2.2);
        double f = 1250;
        double[] delays = {0, 0.38, 0.76};
        double[] gains = {1, 0.4, 0.16};
        for (int e = 0; e < delays.length; e++) {
            int start = (int) (delays[e] * RATE);
            for (int i = start; i < x.length; i++) {
                double t = (double) (i - start) / RATE;
                double env = Math.exp(-t * 3.2) * Math.min(1, t * 300);
                x[i] += (float) (gains[e] * env * (Math.sin(2 * Math.PI * f * t) + 0.2 * Math.sin(2 * Math.PI * f * 2.01 * t)));
            }
        }
        return finish(x);
    }

    /** Gliding tone with a fast vibrato, fading in and out. */
    private static short[] ufo() {
        float[] x = buf(1.8);
        double ph = 0;
        for (int i = 0; i < x.length; i++) {
            double t = (double) i / RATE;
            double base = 320 + 600 * (0.5 - 0.5 * Math.cos(Math.PI * t / 1.8));
            double f = base + 45 * Math.sin(2 * Math.PI * 7.5 * t);
            ph += 2 * Math.PI * f / RATE;
            double tri = 2 / Math.PI * Math.asin(Math.sin(ph));
            double env = Math.sin(Math.PI * t / 1.8);
            x[i] = (float) ((Math.sin(ph) + 0.25 * tri) * env);
        }
        return finish(x);
    }
}
