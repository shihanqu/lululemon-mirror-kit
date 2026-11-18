package dev.mirror.debug;

import android.app.ActivityManager;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.Sensor;
import android.hardware.SensorManager;
import android.hardware.input.InputManager;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.net.ConnectivityManager;
import android.net.DhcpInfo;
import android.net.Network;
import android.net.NetworkInfo;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.BatteryManager;
import android.os.Debug;
import android.os.Environment;
import android.os.StatFs;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.InputDevice;
import android.view.WindowManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Collects the "what's connected / attached / how fast" picture once a second. */
final class Stats {
    static final int NORMAL = 0, GOOD = 1, WARN = 2, BAD = 3, DIM = 4;

    static final class Line {
        final String k, v;
        final int level;

        Line(String k, String v, int level) {
            this.k = k;
            this.v = v;
            this.level = level;
        }
    }

    static final class Section {
        final String title;
        final List<Line> lines = new ArrayList<>();

        Section(String title) {
            this.title = title;
        }

        Section add(String k, String v) {
            return add(k, v, NORMAL);
        }

        Section add(String k, String v, int level) {
            lines.add(new Line(k, v, level));
            return this;
        }
    }

    private final Context ctx;
    private final boolean hideNet; // config hideNetwork: keep network names and addresses off the screen
    private final CameraPanel cam;
    private final MicPanel mic;
    private final Bench bench;
    private final SoundBoard sounds;
    private final Presence presence;
    private final long appStart = SystemClock.elapsedRealtime();

    // Fed by MainActivity's frame callback.
    volatile float uiFps;
    volatile int uiJank;

    // Network probe results.
    private volatile String probeInet = "…", probeGw = "…", probeDns = "…";
    private volatile int probeInetLevel = DIM, probeGwLevel = DIM, probeDnsLevel = DIM;
    private Thread prober;

    private long lastCpuTotal, lastCpuIdle;
    private float cpuUsage;

    Stats(Context ctx, CameraPanel cam, MicPanel mic, Bench bench, SoundBoard sounds, Presence presence) {
        this.hideNet = dev.mirror.debug.Config.load(ctx).optBoolean("hideNetwork", false);
        this.sounds = sounds;
        this.presence = presence;
        this.ctx = ctx.getApplicationContext();
        this.cam = cam;
        this.mic = mic;
        this.bench = bench;
    }

    void startProbe() {
        if (prober != null) return;
        prober = new Thread(new Runnable() {
            @Override
            public void run() {
                while (!Thread.currentThread().isInterrupted()) {
                    probeOnce();
                    try {
                        Thread.sleep(10000);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            }
        }, "net-probe");
        prober.setDaemon(true);
        prober.start();
    }

    void stopProbe() {
        if (prober != null) prober.interrupt();
        prober = null;
    }

    private void probeOnce() {
        long t = SystemClock.elapsedRealtime();
        try {
            InetAddress.getByName("connectivitycheck.gstatic.com");
            long ms = SystemClock.elapsedRealtime() - t;
            probeDns = ms + " ms";
            probeDnsLevel = ms < 200 ? GOOD : WARN;
        } catch (Exception e) {
            probeDns = "FAIL";
            probeDnsLevel = BAD;
        }
        long ms = tcp("1.1.1.1", 443);
        probeInet = ms < 0 ? "FAIL" : ms + " ms";
        probeInetLevel = ms < 0 ? BAD : ms < 80 ? GOOD : WARN;
        String gw = gateway();
        if (gw != null) {
            long g = tcp(gw, 53);
            if (g < 0) g = tcp(gw, 80);
            probeGw = g < 0 ? gw + " no TCP" : gw + " " + g + " ms";
            probeGwLevel = g < 0 ? WARN : g < 30 ? GOOD : WARN;
        }
    }

    private static long tcp(String host, int port) {
        long t = SystemClock.elapsedRealtime();
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(host, port), 3000);
            return SystemClock.elapsedRealtime() - t;
        } catch (Exception e) {
            return -1;
        }
    }

    private String gateway() {
        WifiManager wm = (WifiManager) ctx.getSystemService(Context.WIFI_SERVICE);
        DhcpInfo d = wm.getDhcpInfo();
        return d == null || d.gateway == 0 ? null : ip(d.gateway);
    }

    static String ip(int v) {
        return String.format(Locale.US, "%d.%d.%d.%d", v & 255, (v >> 8) & 255, (v >> 16) & 255, (v >> 24) & 255);
    }

    // ---------------------------------------------------------------- collection

    List<Section> collect() {
        List<Section> out = new ArrayList<>();
        out.add(connected());
        out.add(attached());
        out.add(performance());
        out.add(bench.section());
        return out;
    }

    private Section connected() {
        Section s = new Section("CONNECTED");
        WifiManager wm = (WifiManager) ctx.getSystemService(Context.WIFI_SERVICE);
        WifiInfo wi = wm.getConnectionInfo();
        if (!wm.isWifiEnabled()) {
            s.add("Wi-Fi", "off", BAD);
        } else if (wi == null || wi.getNetworkId() == -1) {
            s.add("Wi-Fi", "on, not connected", WARN);
        } else {
            String ssid = wi.getSSID() == null ? "?" : wi.getSSID().replace("\"", "");
            s.add("Wi-Fi", hideNet ? "connected (name hidden)" : ssid, GOOD);
            s.add("  IP", hideNet ? "(hidden)" : ip(wi.getIpAddress()), hideNet ? DIM : NORMAL);
            int rssi = wi.getRssi();
            s.add("  signal", rssi + " dBm  " + wi.getLinkSpeed() + " Mbps  " + (wi.getFrequency() > 4000 ? "5" : "2.4") + " GHz",
                    rssi > -60 ? GOOD : rssi > -75 ? NORMAL : WARN);
        }
        s.add("  gateway", hideNet && probeGw.indexOf(' ') > 0 ? probeGw.substring(probeGw.indexOf(' ') + 1) : probeGw, probeGwLevel);
        s.add("  internet", probeInet, probeInetLevel);
        s.add("  DNS", probeDns, probeDnsLevel);

        ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
        StringBuilder nets = new StringBuilder();
        for (Network n : cm.getAllNetworks()) {
            NetworkInfo ni = cm.getNetworkInfo(n);
            if (ni == null || ni.getType() == ConnectivityManager.TYPE_WIFI) continue;
            if (nets.length() > 0) nets.append(", ");
            nets.append(ni.getTypeName()).append(ni.isConnected() ? " up" : " down");
        }
        if (nets.length() > 0) s.add("other net", nets.toString());

        String usbState = read("/sys/class/android_usb/android0/state");
        String usbFn = read("/sys/class/android_usb/android0/functions");
        boolean adbFn = usbFn != null && (usbFn.contains("adb") || usbFn.contains("ffs"));
        s.add("USB port", (usbState == null ? "?" : usbState) + (adbFn ? " (adb)" : ""),
                "CONFIGURED".equals(usbState) ? GOOD : DIM);
        UsbManager um = (UsbManager) ctx.getSystemService(Context.USB_SERVICE);
        StringBuilder usb = new StringBuilder();
        for (UsbDevice d : um.getDeviceList().values()) {
            if (usb.length() > 0) usb.append(", ");
            usb.append(d.getProductName() != null ? d.getProductName() : String.format(Locale.US, "%04x:%04x", d.getVendorId(), d.getProductId()));
        }
        s.add("USB host", usb.length() == 0 ? "none" : usb.toString(), usb.length() == 0 ? DIM : GOOD);

        BluetoothAdapter bt = BluetoothAdapter.getDefaultAdapter();
        if (bt == null) {
            s.add("Bluetooth", "no adapter", DIM);
        } else if (!bt.isEnabled()) {
            s.add("Bluetooth", "off", DIM);
        } else {
            Set<BluetoothDevice> bonded = bt.getBondedDevices();
            StringBuilder b = new StringBuilder("on");
            if (bonded != null && !bonded.isEmpty()) {
                b.append(", paired: ");
                int i = 0;
                for (BluetoothDevice d : bonded) {
                    if (i++ > 0) b.append(", ");
                    b.append(hideNet ? "device " + i : d.getName());
                }
            }
            s.add("Bluetooth", b.toString(), GOOD);
        }

        InputManager im = (InputManager) ctx.getSystemService(Context.INPUT_SERVICE);
        List<String> inputs = new ArrayList<>();
        for (int id : im.getInputDeviceIds()) {
            InputDevice d = im.getInputDevice(id);
            if (d == null || d.isVirtual()) continue;
            inputs.add(d.getName());
        }
        List<String> shown = new ArrayList<>();
        for (String n : inputs) if (!n.startsWith("msm8x16-snd-card")) shown.add(n);
        s.add("inputs", inputs.size() + ": " + (shown.isEmpty() ? "jacks only" : android.text.TextUtils.join(", ", shown)));

        Intent bat = ctx.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        int plug = bat == null ? -1 : bat.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1);
        s.add("power", plug == BatteryManager.BATTERY_PLUGGED_AC ? "AC" : plug == BatteryManager.BATTERY_PLUGGED_USB ? "USB" : "battery?",
                plug > 0 ? GOOD : WARN);
        return s;
    }

    private Section attached() {
        Section s = new Section("ATTACHED");
        s.add("camera", cam.cameraCount + " " + cam.facing + ", sensor " + cam.sensorOrientation + "°  " + cam.status,
                "live".equals(cam.status) ? GOOD : BAD);
        s.add("  preview", cam.previewW + "x" + cam.previewH + " " + cam.scaleMode + (cam.glMode ? ", own layer" : ", in window"));
        long ago = presence.secondsSinceMotion();
        s.add("presence", !"running".equals(presence.state) ? presence.state
                        : (presence.present ? "YES" : "no one") + String.format(Locale.US, "  motion %.0f%%", presence.motionPercent)
                        + (ago < 0 ? "  never" : "  " + ago + "s ago"),
                "running".equals(presence.state) ? (presence.present ? GOOD : DIM) : WARN);
        s.add("auto-sleep", autoSleepLine(), SleepState.sleeps > 0 ? NORMAL : DIM);
        s.add("mic", mic.status + "  buf " + mic.bufferBytes + " B  err " + mic.readErrors,
                "live".equals(mic.status) ? GOOD : BAD);

        s.add("demo snd", sounds.played == 0 ? "waiting for a loud sound" : sounds.lastName + " @ " + sounds.lastTime + " (#" + sounds.played + ")",
                sounds.played == 0 ? DIM : GOOD);
        AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
        s.add("audio in", devices(am.getDevices(AudioManager.GET_DEVICES_INPUTS)));
        s.add("audio out", devices(am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)));
        s.add("volume", am.getStreamVolume(AudioManager.STREAM_MUSIC) + "/" + am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                + (am.isMicrophoneMute() ? "  MIC MUTED" : ""), am.isMicrophoneMute() ? WARN : NORMAL);

        Display disp = ((WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE)).getDefaultDisplay();
        DisplayMetrics m = new DisplayMetrics();
        disp.getRealMetrics(m);
        s.add("display", m.widthPixels + "x" + m.heightPixels + " "
                + String.format(Locale.US, "%.0fHz", disp.getRefreshRate()) + " rot" + disp.getRotation() * 90 + "°");

        SensorManager sm = (SensorManager) ctx.getSystemService(Context.SENSOR_SERVICE);
        List<Sensor> sensors = sm.getSensorList(Sensor.TYPE_ALL);
        s.add("sensors", sensors.isEmpty() ? "none" : sensors.size() + ": " + sensors.get(0).getName() + (sensors.size() > 1 ? ", …" : ""),
                sensors.isEmpty() ? DIM : NORMAL);

        StatFs fs = new StatFs(Environment.getDataDirectory().getPath());
        s.add("storage", gb(fs.getAvailableBytes()) + " free of " + gb(fs.getTotalBytes()),
                fs.getAvailableBytes() < 500L * 1024 * 1024 ? WARN : NORMAL);

        ActivityManager acm = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
        ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
        acm.getMemoryInfo(mi);
        s.add("RAM", mb(mi.availMem) + " free of " + mb(mi.totalMem) + (mi.lowMemory ? "  LOW" : ""),
                mi.lowMemory ? BAD : mi.availMem < 150L * 1024 * 1024 ? WARN : NORMAL);
        return s;
    }

    private String autoSleepLine() {
        org.json.JSONObject conf = dev.mirror.debug.Config.load(ctx);
        double after = conf.optDouble("sleepAfterSec", 0);
        if (after <= 0) return "off";
        if (conf.optBoolean("sleepPauseOnUsb", true) && SleepState.usbHostConnected()) {
            return "paused: USB connected  (" + SleepState.sleeps + "/" + SleepState.wakes + ")";
        }
        long left = Math.max(0, Math.round(after) - Math.max(0, presence.secondsSinceMotion()));
        return String.format(Locale.US, "%.0fs no motion; in %ds  (%d/%d)", after, left, SleepState.sleeps, SleepState.wakes);
    }

    private Section performance() {
        Section s = new Section("PERFORMANCE");
        readCpu();
        String load = read("/proc/loadavg");
        s.add("CPU", String.format(Locale.US, "%.0f%%", cpuUsage) + (load == null ? "" : "  load " + load.split(" ")[0] + " " + load.split(" ")[1] + " " + load.split(" ")[2]),
                cpuUsage > 85 ? WARN : NORMAL);
        StringBuilder f = new StringBuilder();
        for (int i = 0; i < 8; i++) {
            if (!new File("/sys/devices/system/cpu/cpu" + i).exists()) break;
            String v = read("/sys/devices/system/cpu/cpu" + i + "/cpufreq/scaling_cur_freq");
            if (f.length() > 0) f.append(' ');
            f.append(v == null ? "off" : (Integer.parseInt(v.trim()) / 1000));
        }
        s.add("  MHz", f.toString());
        s.add("temps", temps());
        String gpu = read("/sys/class/kgsl/kgsl-3d0/gpuclk");
        String busy = read("/sys/class/kgsl/kgsl-3d0/gpubusy");
        String gpuBusy = "";
        if (busy != null) {
            String[] p = busy.trim().split("\\s+");
            if (p.length == 2 && !p[1].equals("0")) {
                gpuBusy = String.format(Locale.US, "  busy %.0f%%", 100.0 * Long.parseLong(p[0]) / Long.parseLong(p[1]));
            }
        }
        s.add("GPU", (gpu == null ? "?" : (Long.parseLong(gpu.trim()) / 1_000_000) + " MHz") + gpuBusy);
        s.add("UI", String.format(Locale.US, "%.0f fps  jank %d/s", uiFps, uiJank), uiFps >= 50 ? GOOD : uiFps >= 25 ? WARN : BAD);
        s.add("camera", String.format(Locale.US, "%.1f fps  %d frames", cam.fps, cam.frames), cam.fps >= 24 ? GOOD : cam.fps > 0 ? WARN : BAD);
        s.add("mic", String.format(Locale.US, "%.0f reads/s  wave %.0f fps", mic.callbacksPerSec, mic.drawFps),
                mic.callbacksPerSec <= 0 ? BAD : mic.drawFps >= 55 ? GOOD : WARN);
        Runtime rt = Runtime.getRuntime();
        s.add("app mem", "java " + mb(rt.totalMemory() - rt.freeMemory()) + "  native " + mb(Debug.getNativeHeapAllocatedSize()));
        s.add("uptime", dur(SystemClock.elapsedRealtime() / 1000) + "  app " + dur((SystemClock.elapsedRealtime() - appStart) / 1000));
        return s;
    }

    private String temps() {
        StringBuilder sb = new StringBuilder();
        File[] zones = new File("/sys/class/thermal").listFiles();
        if (zones == null) return "?";
        java.util.Arrays.sort(zones);
        for (File z : zones) {
            if (!z.getName().startsWith("thermal_zone")) continue;
            String type = read(z.getPath() + "/type");
            String t = read(z.getPath() + "/temp");
            if (type == null || t == null) continue;
            if (type.contains("battery")) continue; // simulated battery on this board
            long v;
            try {
                v = Long.parseLong(t.trim());
            } catch (NumberFormatException e) {
                continue;
            }
            float c = v > 1000 ? v / 1000f : v;
            if (sb.length() > 0) sb.append(' ');
            sb.append(String.format(Locale.US, "%.0f", c));
        }
        return sb.length() == 0 ? "?" : sb + " °C";
    }

    private void readCpu() {
        String l = read("/proc/stat");
        if (l == null) return;
        String[] p = l.trim().split("\\s+");
        long total = 0;
        for (int i = 1; i < p.length; i++) total += Long.parseLong(p[i]);
        long idle = Long.parseLong(p[4]) + (p.length > 5 ? Long.parseLong(p[5]) : 0);
        if (lastCpuTotal > 0 && total > lastCpuTotal) {
            cpuUsage = 100f * (1 - (float) (idle - lastCpuIdle) / (total - lastCpuTotal));
        }
        lastCpuTotal = total;
        lastCpuIdle = idle;
    }

    private static String devices(AudioDeviceInfo[] ds) {
        List<String> names = new ArrayList<>();
        for (AudioDeviceInfo d : ds) {
            String n = typeName(d.getType());
            if (!names.contains(n)) names.add(n);
        }
        return names.isEmpty() ? "none" : android.text.TextUtils.join(", ", names);
    }

    private static String typeName(int t) {
        switch (t) {
            case AudioDeviceInfo.TYPE_BUILTIN_MIC: return "built-in mic";
            case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER: return "speaker";
            case AudioDeviceInfo.TYPE_BUILTIN_EARPIECE: return "earpiece";
            case AudioDeviceInfo.TYPE_WIRED_HEADSET: return "headset";
            case AudioDeviceInfo.TYPE_WIRED_HEADPHONES: return "headphones";
            case AudioDeviceInfo.TYPE_USB_DEVICE: return "USB audio";
            case AudioDeviceInfo.TYPE_USB_ACCESSORY: return "USB accessory";
            case AudioDeviceInfo.TYPE_BLUETOOTH_A2DP: return "BT A2DP";
            case AudioDeviceInfo.TYPE_BLUETOOTH_SCO: return "BT SCO";
            case AudioDeviceInfo.TYPE_HDMI: return "HDMI";
            case AudioDeviceInfo.TYPE_TELEPHONY: return "telephony";
            case AudioDeviceInfo.TYPE_FM_TUNER: return "FM";
            case AudioDeviceInfo.TYPE_IP: return "IP";
            case AudioDeviceInfo.TYPE_LINE_ANALOG: return "line";
            default: return "type " + t;
        }
    }

    static String read(String path) {
        try (BufferedReader r = new BufferedReader(new FileReader(path), 256)) { // one short line; skip the 8 KB default
            String l = r.readLine();
            return l == null ? null : l.trim();
        } catch (Exception e) {
            return null;
        }
    }

    static String mb(long b) {
        return (b / (1024 * 1024)) + " MB";
    }

    static String gb(long b) {
        return String.format(Locale.US, "%.1f GB", b / 1073741824.0);
    }

    static String dur(long sec) {
        long d = sec / 86400, h = (sec % 86400) / 3600, m = (sec % 3600) / 60;
        return d > 0 ? d + "d " + h + "h" : h > 0 ? h + "h " + m + "m" : m + "m " + (sec % 60) + "s";
    }

    static JSONObject toJson(List<Section> sections) throws Exception {
        JSONObject o = new JSONObject();
        for (Section s : sections) {
            JSONArray a = new JSONArray();
            for (Line l : s.lines) {
                a.put(new JSONObject().put("k", l.k.trim()).put("v", l.v).put("level",
                        new String[]{"normal", "good", "warn", "bad", "dim"}[l.level]));
            }
            o.put(s.title.toLowerCase(Locale.US), a);
        }
        return o;
    }
}
