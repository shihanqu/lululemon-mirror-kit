package dev.mirror.agent;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.IntentSender;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.pm.Signature;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import dev.mirror.common.RingLog;

/** Silent install/uninstall through PackageInstaller. Silent only while this app is device owner. */
final class Installer {
    private static final String ACTION = "dev.mirror.agent.INSTALL_RESULT";
    private static final AtomicInteger SEQ = new AtomicInteger(1);

    private Installer() {
    }

    static boolean sameSigner(Context c, PackageInfo archive) throws Exception {
        PackageInfo self = c.getPackageManager().getPackageInfo(c.getPackageName(), PackageManager.GET_SIGNATURES);
        return archive.signatures != null && sigSet(self.signatures).equals(sigSet(archive.signatures));
    }

    private static Set<String> sigSet(Signature[] sigs) {
        Set<String> s = new HashSet<>();
        if (sigs != null) for (Signature g : sigs) s.add(g.toCharsString());
        return s;
    }

    static JSONObject install(Context c, File apk, boolean allowForeign) throws Exception {
        JSONObject r = new JSONObject();
        PackageManager pm = c.getPackageManager();
        PackageInfo pi = pm.getPackageArchiveInfo(apk.getPath(), PackageManager.GET_SIGNATURES);
        if (pi == null) {
            r.put("ok", false).put("error", "not a valid APK");
            return r;
        }
        boolean same = sameSigner(c, pi);
        r.put("package", pi.packageName).put("versionCode", pi.versionCode).put("versionName", pi.versionName)
                .put("sameSigner", same).put("bytes", apk.length());
        if (!same && !allowForeign) {
            r.put("ok", false).put("error", "APK is signed by a different key; add allowForeign=1 to install it anyway");
            return r;
        }
        boolean self = pi.packageName.equals(c.getPackageName());

        PackageInstaller inst = pm.getPackageInstaller();
        PackageInstaller.SessionParams params =
                new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(pi.packageName);
        int id = inst.createSession(params);
        PackageInstaller.Session session = inst.openSession(id);
        try (InputStream in = new FileInputStream(apk);
             OutputStream out = session.openWrite("base.apk", 0, apk.length())) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            session.fsync(out);
        }
        Result res = new Result();
        String action = ACTION + "." + SEQ.getAndIncrement();
        BroadcastReceiver rcv = res.receiver();
        c.registerReceiver(rcv, new IntentFilter(action));
        try {
            Intent i = new Intent(action).setPackage(c.getPackageName());
            IntentSender sender = PendingIntent.getBroadcast(c, id, i, PendingIntent.FLAG_UPDATE_CURRENT).getIntentSender();
            RingLog.add("install: committing " + pi.packageName + " v" + pi.versionCode + " (session " + id + ")");
            session.commit(sender);
            session.close();
            if (self) {
                // Installing ourselves kills this process; MY_PACKAGE_REPLACED restarts us.
                r.put("ok", true).put("status", "committed-self").put("note", "agent restarts after update; poll /ping");
                return r;
            }
            boolean done = res.latch.await(180, TimeUnit.SECONDS);
            r.put("ok", done && res.status == PackageInstaller.STATUS_SUCCESS);
            r.put("status", done ? statusName(res.status) : "timeout");
            if (res.message != null) r.put("message", res.message);
            RingLog.add("install: " + pi.packageName + " -> " + r.optString("status") + " " + r.optString("message"));
            return r;
        } finally {
            if (!self) c.unregisterReceiver(rcv);
        }
    }

    static JSONObject uninstall(Context c, String pkg) throws Exception {
        JSONObject r = new JSONObject().put("package", pkg);
        Result res = new Result();
        String action = ACTION + ".u" + SEQ.getAndIncrement();
        BroadcastReceiver rcv = res.receiver();
        c.registerReceiver(rcv, new IntentFilter(action));
        try {
            Intent i = new Intent(action).setPackage(c.getPackageName());
            IntentSender sender = PendingIntent.getBroadcast(c, 0, i, PendingIntent.FLAG_UPDATE_CURRENT).getIntentSender();
            c.getPackageManager().getPackageInstaller().uninstall(pkg, sender);
            boolean done = res.latch.await(60, TimeUnit.SECONDS);
            r.put("ok", done && res.status == PackageInstaller.STATUS_SUCCESS);
            r.put("status", done ? statusName(res.status) : "timeout");
            if (res.message != null) r.put("message", res.message);
            RingLog.add("uninstall: " + pkg + " -> " + r.optString("status"));
            return r;
        } finally {
            c.unregisterReceiver(rcv);
        }
    }

    static String statusName(int s) {
        switch (s) {
            case PackageInstaller.STATUS_SUCCESS: return "success";
            case PackageInstaller.STATUS_PENDING_USER_ACTION: return "pending-user-action (not silent: is the agent device owner?)";
            case PackageInstaller.STATUS_FAILURE: return "failure";
            case PackageInstaller.STATUS_FAILURE_ABORTED: return "aborted";
            case PackageInstaller.STATUS_FAILURE_BLOCKED: return "blocked";
            case PackageInstaller.STATUS_FAILURE_CONFLICT: return "conflict (signature mismatch or downgrade?)";
            case PackageInstaller.STATUS_FAILURE_INCOMPATIBLE: return "incompatible";
            case PackageInstaller.STATUS_FAILURE_INVALID: return "invalid";
            case PackageInstaller.STATUS_FAILURE_STORAGE: return "storage";
            default: return "status " + s;
        }
    }

    private static final class Result {
        final CountDownLatch latch = new CountDownLatch(1);
        volatile int status = -999;
        volatile String message;

        BroadcastReceiver receiver() {
            return new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -999);
                    message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
                    if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                        message = "Android asked for confirmation; nothing was installed";
                    }
                    latch.countDown();
                }
            };
        }
    }

}
