package dev.mirror.debug;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Choreographer;
import android.view.View;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import dev.mirror.common.MiniHttp;
import dev.mirror.common.RingLog;
import dev.mirror.common.Secrets;

/**
 * Debug/benchmark Home screen: camera preview on top, microphone waveform below it, then what is
 * connected, what is attached and how the hardware is performing. Serves /screenshot, /stats and
 * /config on port 8687 (token required) so it can be checked and tuned over Wi-Fi.
 */
public class MainActivity extends Activity {
    static final int PORT = 8687;
    private static final int[] LEVEL_COLORS = {0xFFE8E8E8, 0xFF39E07A, 0xFFFFC145, 0xFFFF5252, 0xFF6F7A80};
    private static final int KEY_COLOR = 0xFF8A969C;
    private static final int TITLE_COLOR = 0xFF4FC3F7;

    private static MiniHttp http;
    private static volatile MainActivity current;
    private static SoundBoard sounds;
    private static Bench bench;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private HandlerThread statsThread;
    private Handler statsHandler;

    private JSONObject cfg;
    private CameraPanel camera;
    private MicPanel mic;
    private Presence presence;
    private Stats stats;
    private TextView header, left, right, footer;
    private volatile boolean agentOk;
    private volatile JSONObject lastStats = new JSONObject();
    private SimpleDateFormat clock;
    private static final long PROCESS_START = android.os.SystemClock.elapsedRealtime();

    // UI frame-rate measurement.
    private long frameWindowStart, lastFrameNs;
    private int frameCount, jankCount;
    private final Choreographer.FrameCallback frameCb = new Choreographer.FrameCallback() {
        @Override
        public void doFrame(long ns) {
            if (lastFrameNs != 0 && ns - lastFrameNs > 34_000_000L) jankCount++;
            lastFrameNs = ns;
            frameCount++;
            if (frameWindowStart == 0) frameWindowStart = ns;
            if (ns - frameWindowStart >= 1_000_000_000L) {
                stats.uiFps = frameCount * 1e9f / (ns - frameWindowStart);
                stats.uiJank = jankCount;
                frameCount = 0;
                jankCount = 0;
                frameWindowStart = ns;
            }
            Choreographer.getInstance().postFrameCallback(this);
        }
    };

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        RingLog.tag = "MirrorDebug";
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD
                | WindowManager.LayoutParams.FLAG_FULLSCREEN);
        // The root layout paints the whole window black; a window background would be a second full-screen fill.
        getWindow().setBackgroundDrawable(null);
        cfg = Config.load(this);
        boolean firstStart = bench == null;
        if (firstStart) bench = new Bench(this);
        if (sounds == null) {
            sounds = new SoundBoard();
            sounds.prepare();
        }
        buildUi();
        startHttp();
        if (firstStart && cfg.optBoolean("benchOnStart", true)) bench.run(8000);
        RingLog.add("debug: created v" + Secrets.VERSION_CODE);
    }

    private void buildUi() {
        DisplayMetrics dm = new DisplayMetrics();
        getWindowManager().getDefaultDisplay().getRealMetrics(dm);
        int H = dm.heightPixels;
        int textPx = cfg.optInt("textPx", 22);
        String tz = cfg.optString("timezone", "");
        clock = new SimpleDateFormat("EEE d MMM  HH:mm:ss z", Locale.US);
        if (!tz.isEmpty()) clock.setTimeZone(TimeZone.getTimeZone(tz));

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.BLACK);

        header = mono(textPx + 2);
        header.setPadding(16, 10, 16, 10);
        header.setTextColor(Color.WHITE);
        root.addView(header, new LinearLayout.LayoutParams(-1, -2));

        camera = new CameraPanel(this);
        int rotDeg = getWindowManager().getDefaultDisplay().getRotation() * 90;
        long lookMs = Math.round(1000 / Math.max(0.1, cfg.optDouble("presenceHz", 2.0)));
        camera.configure(cfg, rotDeg, textPx, lookMs);
        root.addView(camera, new LinearLayout.LayoutParams(-1, (int) (H * cfg.optDouble("camFraction", 0.40))));

        mic = new MicPanel(this);
        mic.configure(cfg, textPx);
        sounds.setVolume((float) cfg.optDouble("soundVolume", 0.7));
        mic.loudListener = rms -> {
            long ms = sounds.playRandom();
            RingLog.add(String.format(Locale.US, "sound: triggered at peak %.1f dBFS (threshold %s)", rms, cfg.optString("triggerDb")));
            if (ms > 0) {
                mic.banner = sounds.lastName + String.format(Locale.US, "  (heard %.0f dBFS)", rms);
                mic.bannerUntil = android.os.SystemClock.elapsedRealtime() + Math.max(ms, 3000);
                showBanner();
            }
            return ms;
        };
        root.addView(mic, new LinearLayout.LayoutParams(-1, (int) (H * cfg.optDouble("waveFraction", 0.12))));

        LinearLayout cols = new LinearLayout(this);
        cols.setOrientation(LinearLayout.HORIZONTAL);
        cols.setPadding(12, 10, 12, 0);
        left = mono(textPx);
        right = mono(textPx);
        cols.addView(left, new LinearLayout.LayoutParams(0, -1, 1));
        cols.addView(right, new LinearLayout.LayoutParams(0, -1, 1));
        root.addView(cols, new LinearLayout.LayoutParams(-1, 0, 1));

        footer = mono(textPx - 4);
        footer.setTextColor(0xFF6F7A80);
        footer.setPadding(16, 4, 16, 8);
        root.addView(footer, new LinearLayout.LayoutParams(-1, -2));

        setContentView(root);
        presence = new Presence();
        presence.configure(cfg);
        if (camera.glMode) {
            final Presence pr = presence;
            if (cfg.optBoolean("presenceEnabled", true)) {
                camera.pixelListener = new CameraPanel.PixelListener() {
                    @Override
                    public void onPixels(java.nio.ByteBuffer rgba, int w, int h) {
                        pr.onPixels(rgba, w, h);
                    }
                };
            }
        } else {
            presence.setTexture(camera.texture);
        }
        stats = new Stats(this, camera, mic, bench, sounds, presence);
    }

    /** The sound banner shouldn't wait for the next once-a-second text update. */
    private void showBanner() {
        ui.post(new Runnable() {
            @Override
            public void run() {
                if (mic != null) mic.refreshText();
            }
        });
    }

    private TextView mono(int px) {
        TextView t = new TextView(this);
        t.setTypeface(Typeface.MONOSPACE);
        t.setTextSize(TypedValue.COMPLEX_UNIT_PX, px);
        t.setTextColor(0xFFE8E8E8);
        t.setIncludeFontPadding(false);
        t.setLineSpacing(0, 1.05f);
        return t;
    }

    @Override
    protected void onResume() {
        super.onResume();
        current = this;
        immersive();
        if (SleepState.sleeping) SleepState.markWake("screen on");
        stopService(new android.content.Intent(this, SleepWatchService.class));
        camera.start();
        mic.start();
        presence.start();
        stats.startProbe();
        statsThread = new HandlerThread("stats");
        statsThread.start();
        statsHandler = new Handler(statsThread.getLooper());
        statsHandler.post(tick);
        Choreographer.getInstance().postFrameCallback(frameCb);
    }

    @Override
    protected void onPause() {
        Choreographer.getInstance().removeFrameCallback(frameCb);
        if (statsThread != null) statsThread.quitSafely();
        statsThread = null;
        stats.stopProbe();
        presence.stop();
        mic.stop();
        camera.stop();
        if (SleepState.sleeping) startService(new android.content.Intent(this, SleepWatchService.class));
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        // Endpoints must talk to the instance on screen, never a destroyed or never-resumed one.
        if (current == this) current = null;
        super.onDestroy();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            immersive();
            // Two instances can overlap briefly at launch; whichever ends up on screen gets focus, so
            // re-claim the endpoints here in case the other one cleared them in its onDestroy.
            if (!isFinishing() && !isDestroyed()) current = this;
        }
    }

    @Override
    public void onBackPressed() {
        // Home screen: ignore Back.
    }

    private void immersive() {
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
    }

    // ---------------------------------------------------------------- periodic refresh

    private int tickCount;
    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            Handler h = statsHandler;
            if (h == null) return;
            try {
                if (tickCount++ % 10 == 0) agentOk = pingAgent();
                maybeSleep();
                final List<Stats.Section> sections = stats.collect();
                lastStats = Stats.toJson(sections);
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        render(sections);
                    }
                });
            } catch (Throwable t) {
                RingLog.add("stats: " + t);
            }
            h.postDelayed(this, 1000);
        }
    };

    /** Screen off after sleepAfterSec without motion (never during the boot grace period). */
    private void maybeSleep() {
        double after = cfg.optDouble("sleepAfterSec", 0);
        if (after <= 0 || SleepState.sleeping || !"running".equals(presence.state)) return;
        if (cfg.optBoolean("sleepPauseOnUsb", true) && SleepState.usbHostConnected()) return;
        long age = (android.os.SystemClock.elapsedRealtime() - PROCESS_START) / 1000;
        if (age < cfg.optDouble("sleepBootGraceSec", 300)) return;
        long idle = presence.secondsSinceMotion();
        if (idle < after) return;
        SleepState.markSleep("no motion " + idle + " s");
        RingLog.add("sleep: " + SleepState.lastSleep);
        if (!agentCall("/sleep?reason=no-presence")) {
            SleepState.markWake("agent sleep failed"); // fail open: stay awake
            RingLog.add("sleep: agent call failed, staying awake");
        }
    }

    private static boolean agentCall(String path) {
        try {
            HttpURLConnection c = (HttpURLConnection) new URL("http://127.0.0.1:8686" + path).openConnection();
            c.setRequestMethod("POST");
            c.setRequestProperty("X-Token", Secrets.TOKEN);
            c.setConnectTimeout(2000);
            c.setReadTimeout(5000);
            boolean ok = c.getResponseCode() == 200;
            c.disconnect();
            return ok;
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean pingAgent() {
        try {
            HttpURLConnection c = (HttpURLConnection) new URL("http://127.0.0.1:8686/ping").openConnection();
            c.setConnectTimeout(1000);
            c.setReadTimeout(1500);
            boolean ok = c.getResponseCode() == 200;
            c.disconnect();
            return ok;
        } catch (Exception e) {
            return false;
        }
    }

    private void render(List<Stats.Section> sections) {
        // Every text on screen changes here, once a second, so the window is redrawn once rather than 4-5 times.
        camera.refreshLabel();
        mic.refreshText();
        SpannableStringBuilder h = new SpannableStringBuilder();
        append(h, cfg.optString("name", "Mirror") + "  DEBUG", TITLE_COLOR, true);
        append(h, "   " + clock.format(new Date()), Color.WHITE, false);
        if ("running".equals(presence.state)) {
            append(h, presence.present ? "   \u25CF PRESENT" : "   \u25CB nobody",
                    presence.present ? LEVEL_COLORS[Stats.GOOD] : LEVEL_COLORS[Stats.DIM], presence.present);
        }
        setIfChanged(header, h);

        SpannableStringBuilder l = new SpannableStringBuilder(), r = new SpannableStringBuilder();
        for (int i = 0; i < sections.size(); i++) {
            SpannableStringBuilder col = i % 2 == 0 ? l : r;
            Stats.Section s = sections.get(i);
            if (col.length() > 0) col.append("\n");
            append(col, s.title + "\n", TITLE_COLOR, true);
            for (Stats.Line line : s.lines) {
                append(col, String.format(Locale.US, "%-10s ", line.k), KEY_COLOR, false);
                append(col, line.v + "\n", LEVEL_COLORS[line.level], false);
            }
        }
        setIfChanged(left, l);
        setIfChanged(right, r);

        SpannableStringBuilder f = new SpannableStringBuilder();
        append(f, "debug v" + Secrets.VERSION_CODE + "  :" + PORT + "   agent :8686 ", 0xFF6F7A80, false);
        append(f, agentOk ? "OK" : "DOWN", agentOk ? LEVEL_COLORS[Stats.GOOD] : LEVEL_COLORS[Stats.BAD], true);
        setIfChanged(footer, f);
    }

    /** setText builds a new text layout on the UI thread; skip it when nothing visible changed. */
    private static void setIfChanged(TextView v, SpannableStringBuilder sb) {
        ForegroundColorSpan[] spans = sb.getSpans(0, sb.length(), ForegroundColorSpan.class);
        int sig = sb.toString().hashCode();
        for (ForegroundColorSpan sp : spans) sig = sig * 31 + sp.getForegroundColor() + sb.getSpanStart(sp);
        Object last = v.getTag();
        if (last instanceof Integer && (Integer) last == sig && v.length() == sb.length()) return;
        v.setTag(sig);
        v.setText(sb);
    }

    private static void append(SpannableStringBuilder sb, String s, int color, boolean bold) {
        int start = sb.length();
        sb.append(s);
        sb.setSpan(new ForegroundColorSpan(color), start, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        if (bold) sb.setSpan(new StyleSpan(Typeface.BOLD), start, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    }

    // ---------------------------------------------------------------- HTTP (port 8687)

    private void startHttp() {
        if (http != null) return;
        http = new MiniHttp(PORT, new MiniHttp.Handler() {
            @Override
            public MiniHttp.Response handle(MiniHttp.Request r) throws Exception {
                return route(r);
            }
        });
        http.start();
    }

    private static MiniHttp.Response route(MiniHttp.Request r) throws Exception {
        if (r.path.equals("/ping")) {
            return MiniHttp.Response.json(new JSONObject().put("ok", true).put("debug", Secrets.VERSION_CODE));
        }
        if (!r.authed()) return MiniHttp.Response.text(401, "missing or wrong token");
        final MainActivity a = current;
        if (a == null) return MiniHttp.Response.text(503, "activity not running");
        switch (r.path) {
            case "/stats":
                return MiniHttp.Response.json(new JSONObject().put("version", Secrets.VERSION_CODE).put("stats", a.lastStats));
            case "/log":
                return MiniHttp.Response.text(200, RingLog.dump());
            case "/config":
                if (r.method.equals("POST")) {
                    String body = new String(r.readBody(65536), "UTF-8").trim();
                    final JSONObject cfg = "reset".equals(r.param("action", ""))
                            ? resetConfig(a) : Config.update(a, new JSONObject(body.isEmpty() ? "{}" : body));
                    a.ui.post(new Runnable() {
                        @Override
                        public void run() {
                            MainActivity live = current != null ? current : a;
                            if (!live.isFinishing() && !live.isDestroyed()) live.recreate();
                        }
                    });
                    return MiniHttp.Response.json(new JSONObject().put("ok", true).put("config", cfg).put("note", "screen restarting"));
                }
                return MiniHttp.Response.json(Config.load(a));
            case "/sound":
                if (!r.method.equals("POST")) return MiniHttp.Response.text(400, "POST ?i=0..4 or no i for random");
                String si = r.param("i", "");
                long ms = si.isEmpty() ? sounds.playRandom() : sounds.play(Integer.parseInt(si));
                if (ms > 0) {
                    a.mic.muteFor(ms);
                    a.mic.banner = sounds.lastName + "  (remote test)";
                    a.mic.bannerUntil = android.os.SystemClock.elapsedRealtime() + Math.max(ms, 3000);
                    a.showBanner();
                }
                return MiniHttp.Response.json(new JSONObject().put("ok", ms > 0).put("sound", sounds.lastName).put("ms", ms)
                        .put("names", new org.json.JSONArray(java.util.Arrays.asList(SoundBoard.NAMES))));
            case "/presence":
                return MiniHttp.Response.json(a.presence.toJson().put("sleepAfterSec", a.cfg.optDouble("sleepAfterSec", 0))
                        .put("autoSleep", SleepState.toJson()));
            case "/camera":
                FutureTask<String> pt = new FutureTask<>(new Callable<String>() {
                    @Override
                    public String call() {
                        return a.camera.parameters();
                    }
                });
                a.ui.post(pt);
                return MiniHttp.Response.text(200, pt.get(5, TimeUnit.SECONDS));
            case "/bench":
                bench.run(0);
                return MiniHttp.Response.json(new JSONObject().put("ok", true).put("note", "benchmark started; see /stats in ~30 s"));
            case "/screenshot":
                byte[] img = a.screenshot("jpg".equals(r.param("format", "png")));
                return MiniHttp.Response.bytes("jpg".equals(r.param("format", "png")) ? "image/jpeg" : "image/png", img);
            default:
                return MiniHttp.Response.text(404, "unknown path " + r.path);
        }
    }

    private static JSONObject resetConfig(MainActivity a) {
        Config.reset(a);
        return Config.load(a);
    }

    /** Renders the screen, including the camera and waveform layers, to an image. */
    private byte[] screenshot(final boolean jpeg) throws Exception {
        FutureTask<Bitmap> task = new FutureTask<>(new Callable<Bitmap>() {
            @Override
            public Bitmap call() {
                View root = getWindow().getDecorView();
                Bitmap bmp = Bitmap.createBitmap(root.getWidth(), root.getHeight(), Bitmap.Config.ARGB_8888);
                Canvas c = new Canvas(bmp);
                c.drawColor(Color.BLACK);
                root.draw(c);
                // Display layers (camera, waveform) can't be read back, so each panel redraws its own content.
                camera.drawSnapshot(c, cfg.optBoolean("shotApplyMatrix", false));
                mic.drawSnapshot(c);
                return bmp;
            }
        });
        ui.post(task);
        Bitmap bmp = task.get(5, TimeUnit.SECONDS);
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        bmp.compress(jpeg ? Bitmap.CompressFormat.JPEG : Bitmap.CompressFormat.PNG, 85, bo);
        bmp.recycle();
        return bo.toByteArray();
    }
}
