package dev.mirror.debug;

import android.content.Context;
import android.os.Process;
import android.os.SystemClock;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;

import dev.mirror.common.RingLog;

/** Small, repeatable benchmarks: CPU (SHA-256), memory copy, storage write/read. */
final class Bench {
    private final Context ctx;
    private volatile String state = "waiting";
    private volatile String cpu1 = "–", cpuN = "–", mem = "–", diskW = "–", diskR = "–", when = "";
    private volatile Thread running;

    Bench(Context ctx) {
        this.ctx = ctx.getApplicationContext();
    }

    synchronized void run(long delayMs) {
        if (running != null) return;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
                try {
                    if (delayMs > 0) Thread.sleep(delayMs);
                    state = "running CPU…";
                    cpu1 = String.format(Locale.US, "%.1f MB/s", sha256MBps(1, 48));
                    int n = Runtime.getRuntime().availableProcessors();
                    cpuN = String.format(Locale.US, "%.1f MB/s (%d threads)", sha256MBps(n, 48), n);
                    state = "running memory…";
                    mem = String.format(Locale.US, "%.2f GB/s copy", memcpyGBps());
                    state = "running storage…";
                    disk();
                    when = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
                    state = "done";
                    RingLog.add("bench: cpu1=" + cpu1 + " cpuN=" + cpuN + " mem=" + mem + " w=" + diskW + " r=" + diskR);
                } catch (InterruptedException e) {
                    state = "interrupted";
                } catch (Throwable e) {
                    state = "error: " + e.getMessage();
                    RingLog.add("bench: " + e);
                } finally {
                    synchronized (Bench.this) {
                        running = null;
                    }
                }
            }
        }, "bench");
        running = t;
        t.start();
    }

    private static double sha256MBps(int threads, final int mbPerThread) throws Exception {
        final byte[] block = new byte[1 << 20];
        new java.util.Random(1).nextBytes(block);
        final AtomicLong bytes = new AtomicLong();
        Thread[] ts = new Thread[threads];
        long t0 = SystemClock.elapsedRealtimeNanos();
        for (int i = 0; i < threads; i++) {
            ts[i] = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        MessageDigest md = MessageDigest.getInstance("SHA-256");
                        for (int j = 0; j < mbPerThread; j++) {
                            md.update(block);
                            bytes.addAndGet(block.length);
                        }
                        md.digest();
                    } catch (Exception ignored) {
                    }
                }
            });
            ts[i].start();
        }
        for (Thread t : ts) t.join();
        double sec = (SystemClock.elapsedRealtimeNanos() - t0) / 1e9;
        return bytes.get() / 1048576.0 / sec;
    }

    private static double memcpyGBps() {
        byte[] a = new byte[16 << 20], b = new byte[16 << 20];
        long t0 = SystemClock.elapsedRealtimeNanos();
        int reps = 16;
        for (int i = 0; i < reps; i++) System.arraycopy(a, 0, b, 0, a.length);
        double sec = (SystemClock.elapsedRealtimeNanos() - t0) / 1e9;
        return (double) a.length * reps / 1073741824.0 / sec;
    }

    private void disk() throws Exception {
        File dir = ctx.getCacheDir();
        if (dir == null || (!dir.isDirectory() && !dir.mkdirs())) dir = ctx.getFilesDir();
        File f = new File(dir, "bench.bin");
        byte[] buf = new byte[1 << 20];
        int mb = 32;
        long t0 = SystemClock.elapsedRealtimeNanos();
        try (FileOutputStream out = new FileOutputStream(f)) {
            for (int i = 0; i < mb; i++) out.write(buf);
            out.getFD().sync();
        }
        double w = mb / ((SystemClock.elapsedRealtimeNanos() - t0) / 1e9);
        t0 = SystemClock.elapsedRealtimeNanos();
        try (FileInputStream in = new FileInputStream(f)) {
            while (in.read(buf) > 0) { /* read through */ }
        }
        double r = mb / ((SystemClock.elapsedRealtimeNanos() - t0) / 1e9);
        //noinspection ResultOfMethodCallIgnored
        f.delete();
        diskW = String.format(Locale.US, "%.0f MB/s (32 MB, fsync)", w);
        diskR = String.format(Locale.US, "%.0f MB/s (page cache)", r);
    }

    Stats.Section section() {
        Stats.Section s = new Stats.Section("BENCHMARK" + (when.isEmpty() ? "" : " @ " + when));
        s.add("status", state, "done".equals(state) ? Stats.GOOD : state.startsWith("error") ? Stats.BAD : Stats.DIM);
        s.add("SHA 1 core", cpu1);
        s.add("SHA all", cpuN);
        s.add("memory", mem);
        s.add("disk write", diskW);
        s.add("disk read", diskR);
        return s;
    }
}
