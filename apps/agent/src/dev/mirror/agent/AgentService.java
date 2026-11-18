package dev.mirror.agent;

import android.Manifest;
import android.app.Notification;
import android.app.Service;
import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.BatteryManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.Locale;

import dev.mirror.common.MiniHttp;
import dev.mirror.common.RingLog;

/**
 * Long-running agent: a token-protected HTTP endpoint on port 8686 for installing updates, applying
 * device-owner policies and reporting status. Runs in the foreground and holds wake/Wi-Fi locks.
 */
public class AgentService extends Service {
    static final int PORT = 8686;
    static final String DEBUG_PKG = "dev.mirror.debug";
    static final String DEBUG_ACTIVITY = "dev.mirror.debug.MainActivity";

    private static MiniHttp http;
    private PowerManager.WakeLock wake;
    private WifiManager.WifiLock wifiLock;
    private final long startedAt = SystemClock.elapsedRealtime();

    @Override
    public void onCreate() {
        super.onCreate();
        RingLog.tag = "MirrorAgent";
        Notification n = new Notification.Builder(this)
                .setSmallIcon(android.R.drawable.stat_notify_sync_noanim)
                .setContentTitle("Mirror agent")
                .setContentText("Listening on port " + PORT)
                .setOngoing(true)
                .build();
        startForeground(1, n);
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "mirror-agent");
        wake.acquire();
        WifiManager wm = (WifiManager) getSystemService(WIFI_SERVICE);
        wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "mirror-agent");
        wifiLock.acquire();
        if (http == null) {
            http = new MiniHttp(PORT, new MiniHttp.Handler() {
                @Override
                public MiniHttp.Response handle(MiniHttp.Request r) throws Exception {
                    return route(r);
                }
            });
            http.start();
        }
        RingLog.add("agent: started v" + versionName(getPackageName()) + ", device owner=" + isOwner());
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String reason = intent == null ? "restart" : intent.getStringExtra("reason");
        RingLog.add("agent: start command (" + reason + ")");
        if ("android.intent.action.BOOT_COMPLETED".equals(reason) || "android.intent.action.MY_PACKAGE_REPLACED".equals(reason)) {
            if (isOwner()) {
                try {
                    applyPolicies(new JSONObject());
                } catch (Exception e) {
                    RingLog.add("agent: policies on boot failed: " + e);
                }
            }
        }
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        RingLog.add("agent: destroyed");
        if (wake != null && wake.isHeld()) wake.release();
        if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        super.onDestroy();
    }

    // ---------------------------------------------------------------- routing

    private MiniHttp.Response route(MiniHttp.Request r) throws Exception {
        if (r.path.equals("/ping")) {
            return MiniHttp.Response.json(new JSONObject().put("ok", true).put("agent", versionCode(getPackageName())));
        }
        if (!r.authed()) return MiniHttp.Response.text(401, "missing or wrong token");
        switch (r.path) {
            case "/status":
                return MiniHttp.Response.json(status());
            case "/log":
                return MiniHttp.Response.text(200, RingLog.dump());
            case "/install":
                if (!r.method.equals("POST")) return MiniHttp.Response.text(400, "POST the APK as the body");
                return MiniHttp.Response.json(install(r));
            case "/uninstall":
                if (!r.method.equals("POST")) return MiniHttp.Response.text(400, "POST");
                return MiniHttp.Response.json(Installer.uninstall(this, r.param("pkg", "")));
            case "/setup":
                if (!r.method.equals("POST")) return MiniHttp.Response.text(400, "POST");
                return MiniHttp.Response.json(applyPolicies(new JSONObject()
                        .put("statusBar", r.param("statusBar", "off"))));
            case "/sleep":
                if (!r.method.equals("POST")) return MiniHttp.Response.text(400, "POST");
                return MiniHttp.Response.json(sleepNow(r.param("reason", "remote")));
            case "/wake":
                if (!r.method.equals("POST")) return MiniHttp.Response.text(400, "POST");
                return MiniHttp.Response.json(wakeNow(r.param("reason", "remote")));
            case "/wifi":
                return MiniHttp.Response.json(wifi(r.method.equals("POST") ? r.param("on", "") : ""));
            case "/bluetooth":
                return MiniHttp.Response.json(bluetooth(r.method.equals("POST") ? r.param("on", "") : ""));
            case "/adb":
                return MiniHttp.Response.json(adb(r.method.equals("POST") ? r.param("action", "") : ""));
            case "/launch":
                if (!r.method.equals("POST")) return MiniHttp.Response.text(400, "POST");
                return MiniHttp.Response.json(launchDebug());
            case "/clear-owner":
                if (!r.method.equals("POST") || !"yes".equals(r.param("confirm", ""))) {
                    return MiniHttp.Response.text(400, "POST with confirm=yes; removes device owner (silent installs stop working)");
                }
                dpm().clearDeviceOwnerApp(getPackageName());
                RingLog.add("agent: device owner cleared on request");
                return MiniHttp.Response.json(new JSONObject().put("ok", true).put("deviceOwner", isOwner()));
            default:
                return MiniHttp.Response.text(404, "unknown path " + r.path);
        }
    }

    private JSONObject install(MiniHttp.Request r) throws Exception {
        File f = new File(getCacheDir(), "upload.apk");
        long total = 0;
        try (InputStream in = r.body; FileOutputStream out = new FileOutputStream(f)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                total += n;
                if (total > 200L * 1024 * 1024) throw new Exception("APK larger than 200 MB");
            }
        }
        if (total != r.contentLength) throw new Exception("short upload: " + total + " of " + r.contentLength);
        return Installer.install(this, f, "1".equals(r.param("allowForeign", "0")));
    }

    // ---------------------------------------------------------------- device owner

    private DevicePolicyManager dpm() {
        return (DevicePolicyManager) getSystemService(DEVICE_POLICY_SERVICE);
    }

    boolean isOwner() {
        return dpm().isDeviceOwnerApp(getPackageName());
    }

    /** Idempotent: keyguard off, debug app as persistent Home, camera/mic granted, stay awake. */
    private JSONObject applyPolicies(JSONObject opts) throws Exception {
        JSONObject r = new JSONObject();
        if (!isOwner()) return r.put("ok", false).put("error", "agent is not device owner");
        DevicePolicyManager d = dpm();
        ComponentName admin = AdminReceiver.component(this);
        JSONObject steps = new JSONObject();
        steps.put("keyguardDisabled", tryStep(() -> d.setKeyguardDisabled(admin, true)));
        if (opts.has("statusBar")) {
            boolean off = "off".equals(opts.optString("statusBar"));
            steps.put("statusBarDisabled", tryStep(() -> d.setStatusBarDisabled(admin, off)));
        }
        steps.put("stayOn", tryStep(() -> {
            d.setGlobalSetting(admin, Settings.Global.STAY_ON_WHILE_PLUGGED_IN, "7");
            return true;
        }));
        steps.put("wifiSleepNever", tryStep(() -> {
            d.setGlobalSetting(admin, Settings.Global.WIFI_SLEEP_POLICY, String.valueOf(Settings.Global.WIFI_SLEEP_POLICY_NEVER));
            return true;
        }));
        if (installed(DEBUG_PKG)) {
            steps.put("camera", tryStep(() -> d.setPermissionGrantState(admin, DEBUG_PKG, Manifest.permission.CAMERA,
                    DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED)));
            steps.put("microphone", tryStep(() -> d.setPermissionGrantState(admin, DEBUG_PKG, Manifest.permission.RECORD_AUDIO,
                    DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED)));
            steps.put("home", tryStep(() -> {
                IntentFilter f = new IntentFilter(Intent.ACTION_MAIN);
                f.addCategory(Intent.CATEGORY_HOME);
                f.addCategory(Intent.CATEGORY_DEFAULT);
                d.clearPackagePersistentPreferredActivities(admin, DEBUG_PKG);
                d.addPersistentPreferredActivity(admin, f, new ComponentName(DEBUG_PKG, DEBUG_ACTIVITY));
                return true;
            }));
        } else {
            steps.put("home", "skipped: " + DEBUG_PKG + " not installed");
        }
        r.put("ok", true).put("steps", steps);
        RingLog.add("agent: policies " + steps);
        return r;
    }

    private interface Step {
        Object run() throws Exception;
    }

    private static Object tryStep(Step s) {
        try {
            Object v = s.run();
            return v == null ? "ok" : v;
        } catch (Throwable t) {
            return "error: " + t;
        }
    }

    /** Screen off through device-owner lockNow(). Android stays up: network, agent and services keep running. */
    private JSONObject sleepNow(String reason) throws Exception {
        if (!isOwner()) return new JSONObject().put("ok", false).put("error", "agent is not device owner");
        dpm().lockNow();
        RingLog.add("agent: sleep (" + reason + ")");
        Thread.sleep(800);
        return new JSONObject().put("ok", true).put("screenOn", ((PowerManager) getSystemService(POWER_SERVICE)).isInteractive());
    }

    /** Screen on: a short full wake lock that forces the display on. */
    @SuppressWarnings("deprecation")
    private JSONObject wakeNow(String reason) throws Exception {
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        PowerManager.WakeLock wl = pm.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK
                | PowerManager.ACQUIRE_CAUSES_WAKEUP | PowerManager.ON_AFTER_RELEASE, "mirror-wake");
        wl.acquire(3000);
        RingLog.add("agent: wake (" + reason + ")");
        Thread.sleep(800);
        return new JSONObject().put("ok", true).put("screenOn", pm.isInteractive());
    }

    /** GET: Wi-Fi radio state. POST ?on=1|0: switch the radio (joining a network still needs its password). */
    private JSONObject wifi(String on) throws Exception {
        WifiManager wm = (WifiManager) getSystemService(WIFI_SERVICE);
        JSONObject r = new JSONObject();
        if (!on.isEmpty()) {
            boolean want = "1".equals(on) || "true".equals(on);
            r.put("requested", want ? "on" : "off").put("accepted", wm.setWifiEnabled(want));
            int target = want ? WifiManager.WIFI_STATE_ENABLED : WifiManager.WIFI_STATE_DISABLED;
            for (int i = 0; i < 240 && wm.getWifiState() != target; i++) Thread.sleep(250);
            RingLog.add("agent: wifi " + (want ? "on" : "off") + " -> state " + wm.getWifiState());
        }
        int st = wm.getWifiState();
        r.put("ok", true).put("state", st == WifiManager.WIFI_STATE_ENABLED ? "on" : st == WifiManager.WIFI_STATE_DISABLED ? "off"
                : st == WifiManager.WIFI_STATE_ENABLING ? "enabling" : st == WifiManager.WIFI_STATE_DISABLING ? "disabling" : "unknown");
        r.put("connected", wm.getConnectionInfo() != null && wm.getConnectionInfo().getNetworkId() != -1);
        return r;
    }

    /**
     * GET: whether debugging (adb) is enabled. POST ?action=restart: switch it off and on again, which restarts
     * the device's adb service. That clears a dead network adb connection (the service serves one at a time, so
     * a connection whose computer went to sleep blocks every new one).
     */
    private JSONObject adb(String action) throws Exception {
        JSONObject r = new JSONObject();
        if ("restart".equals(action)) {
            if (!isOwner()) return r.put("ok", false).put("error", "agent is not device owner");
            DevicePolicyManager d = dpm();
            ComponentName admin = AdminReceiver.component(this);
            try {
                d.setGlobalSetting(admin, Settings.Global.ADB_ENABLED, "0");
                Thread.sleep(1500);
            } finally {
                d.setGlobalSetting(admin, Settings.Global.ADB_ENABLED, "1"); // never leave it off
            }
            RingLog.add("agent: adb restarted on request");
            r.put("restarted", true);
        }
        return r.put("ok", true).put("adbEnabled",
                Settings.Global.getInt(getContentResolver(), Settings.Global.ADB_ENABLED, 0) == 1);
    }

    /** GET: Bluetooth state. POST ?on=1|0: switch it (the state persists across reboots). */
    private JSONObject bluetooth(String on) throws Exception {
        android.bluetooth.BluetoothAdapter bt = android.bluetooth.BluetoothAdapter.getDefaultAdapter();
        JSONObject r = new JSONObject();
        if (bt == null) return r.put("ok", false).put("error", "no Bluetooth adapter");
        if (!on.isEmpty()) {
            boolean want = "1".equals(on) || "true".equals(on);
            boolean accepted = want ? bt.enable() : bt.disable();
            r.put("requested", want ? "on" : "off").put("accepted", accepted);
            int target = want ? android.bluetooth.BluetoothAdapter.STATE_ON : android.bluetooth.BluetoothAdapter.STATE_OFF;
            for (int i = 0; i < 60 && bt.getState() != target; i++) Thread.sleep(250);
            RingLog.add("agent: bluetooth " + (want ? "on" : "off") + " -> state " + bt.getState());
        }
        int st = bt.getState();
        r.put("ok", true).put("state", st == android.bluetooth.BluetoothAdapter.STATE_ON ? "on"
                : st == android.bluetooth.BluetoothAdapter.STATE_OFF ? "off" : "transition " + st);
        r.put("name", bt.getName()).put("address", bt.getAddress());
        JSONArray bonded = new JSONArray();
        if (bt.getBondedDevices() != null) for (android.bluetooth.BluetoothDevice d : bt.getBondedDevices()) bonded.put(d.getName() + " " + d.getAddress());
        r.put("paired", bonded);
        return r;
    }

    private JSONObject launchDebug() throws Exception {
        Intent i = new Intent(Intent.ACTION_MAIN).setComponent(new ComponentName(DEBUG_PKG, DEBUG_ACTIVITY))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
        startActivity(i);
        return new JSONObject().put("ok", true);
    }

    // ---------------------------------------------------------------- status

    private JSONObject status() throws Exception {
        JSONObject o = new JSONObject();
        o.put("agentVersion", versionName(getPackageName()) + " (" + versionCode(getPackageName()) + ")");
        o.put("deviceOwner", isOwner());
        o.put("uptimeSec", SystemClock.elapsedRealtime() / 1000);
        o.put("agentUptimeSec", (SystemClock.elapsedRealtime() - startedAt) / 1000);
        o.put("time", new java.util.Date().toString());
        o.put("build", Build.DISPLAY);
        o.put("kernel", System.getProperty("os.version"));

        Intent bat = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        int plug = bat == null ? -1 : bat.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1);
        o.put("power", plug == BatteryManager.BATTERY_PLUGGED_AC ? "AC" : plug == BatteryManager.BATTERY_PLUGGED_USB ? "USB" : "plug=" + plug);
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        o.put("screenOn", pm.isInteractive());
        o.put("deviceIdle", pm.isDeviceIdleMode());
        o.put("ignoringBatteryOptimizations", pm.isIgnoringBatteryOptimizations(getPackageName()));
        o.put("stayOnSetting", Settings.Global.getInt(getContentResolver(), Settings.Global.STAY_ON_WHILE_PLUGGED_IN, -1));

        WifiManager wm = (WifiManager) getSystemService(WIFI_SERVICE);
        WifiInfo wi = wm.getConnectionInfo();
        JSONObject w = new JSONObject();
        int ip = wi.getIpAddress();
        w.put("ip", String.format(Locale.US, "%d.%d.%d.%d", ip & 255, (ip >> 8) & 255, (ip >> 16) & 255, (ip >> 24) & 255));
        w.put("rssi", wi.getRssi()).put("linkMbps", wi.getLinkSpeed()).put("freqMHz", wi.getFrequency());
        o.put("wifi", w);

        JSONObject pk = new JSONObject();
        for (String p : new String[]{DEBUG_PKG, getPackageName(), "com.android.launcher3"}) {
            pk.put(p, installed(p) ? versionName(p) + " (" + versionCode(p) + ")" : "not installed");
        }
        o.put("packages", pk);
        ResolveInfo home = getPackageManager().resolveActivity(
                new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), PackageManager.MATCH_DEFAULT_ONLY);
        o.put("home", home == null || home.activityInfo == null ? "none (chooser)" : home.activityInfo.packageName + "/" + home.activityInfo.name);
        JSONArray perms = new JSONArray();
        if (installed(DEBUG_PKG)) {
            PackageManager p = getPackageManager();
            perms.put("CAMERA=" + (p.checkPermission(Manifest.permission.CAMERA, DEBUG_PKG) == PackageManager.PERMISSION_GRANTED));
            perms.put("RECORD_AUDIO=" + (p.checkPermission(Manifest.permission.RECORD_AUDIO, DEBUG_PKG) == PackageManager.PERMISSION_GRANTED));
        }
        o.put("debugPermissions", perms);
        return o;
    }

    private boolean installed(String pkg) {
        try {
            getPackageManager().getPackageInfo(pkg, 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    private String versionName(String pkg) {
        try {
            return getPackageManager().getPackageInfo(pkg, 0).versionName;
        } catch (Exception e) {
            return "?";
        }
    }

    private int versionCode(String pkg) {
        try {
            PackageInfo pi = getPackageManager().getPackageInfo(pkg, 0);
            return pi.versionCode;
        } catch (Exception e) {
            return -1;
        }
    }

}
