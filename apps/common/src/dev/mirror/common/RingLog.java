package dev.mirror.common;

import android.util.Log;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;

/** In-memory log of the last few hundred lines, also mirrored to logcat. */
public final class RingLog {
    private static final int MAX = 400;
    private static final ArrayDeque<String> LINES = new ArrayDeque<>();
    private static final SimpleDateFormat FMT = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);
    public static String tag = "Mirror";

    private RingLog() {
    }

    public static synchronized void add(String msg) {
        Log.i(tag, msg);
        LINES.addLast(FMT.format(new Date()) + " " + msg);
        while (LINES.size() > MAX) LINES.removeFirst();
    }

    public static synchronized String dump() {
        StringBuilder sb = new StringBuilder();
        for (String l : LINES) sb.append(l).append('\n');
        return sb.toString();
    }
}
