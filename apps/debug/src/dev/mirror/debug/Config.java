package dev.mirror.debug;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONObject;

import java.util.Iterator;

/** Screen settings, changeable over Wi-Fi with POST /config. Stored as one JSON blob. */
final class Config {
    private static final String PREFS = "config";
    private static final String KEY = "json";

    static JSONObject defaults() {
        JSONObject d = new JSONObject();
        try {
            d.put("name", "Mirror");         // set per mirror: config '{"name":"Mirror #2"}'
            d.put("timezone", "");          // e.g. "Europe/Berlin"; empty = device default (UTC on this image)
            d.put("camId", 0);
            d.put("previewW", 1280);
            d.put("previewH", 720);         // 16:9 sizes (1280x720, 1920x1080) show the full fisheye view; 4:3 sizes crop.
                                            // All working sizes run ~11-14 fps; 800x480, 480x360, 160x120 stall.
            d.put("camRotation", -1);       // -1 = computed from display rotation; else 0/90/180/270
            d.put("camMirror", false);      // extra horizontal flip on top of the HAL's front-camera mirroring
            d.put("camScale", "crop");      // crop = fill the camera box | fit = whole frame inside it
            d.put("camAspect", "3:4");      // camera box shape (width:height); "" = the whole panel. 3:4 = 4:3 portrait
            d.put("camFps", "variable");    // fixed30 | variable (widest range the HAL offers); the sensor runs ~30 fps either way
            d.put("camExposureComp", 0);    // -12..12 steps of 1/6 EV; negative = shorter exposure
            d.put("camParams", "");         // extra camera driver settings for experiments: "key=value;key=value"
            d.put("camIso", "auto");        // auto | ISO100 .. ISO3200 (if the sensor honours it)
            d.put("camFraction", 0.50);     // share of screen height for the camera
            d.put("waveFraction", 0.12);    // share of screen height for the waveform
            d.put("waveSeconds", 3.0);
            d.put("sampleRate", 16000);
            d.put("textPx", 21);
            d.put("shotApplyMatrix", true);
            d.put("hideNetwork", false);    // true: Wi-Fi name, addresses and paired-device names are not shown (for screenshots you share)
            d.put("benchOnStart", true);    // run the benchmark once per app start (not on every config change)
            d.put("waveFps", 60);           // waveform layer redraws per second: 60 (every display refresh) or 30
            d.put("camLayer", "gl");        // gl = camera on its own display layer (small GPU pass) | texture = drawn inside the app window
            d.put("presenceEnabled", true); // camera motion -> presence (48x64 capture -> 12x16 grid, ~27 KB)
            d.put("presenceHz", 2.0);       // looks per second
            d.put("presenceThr", 10);       // brightness change per cell that counts
            d.put("presenceMinPct", 3.0);   // % of cells that must change for motion
            d.put("presenceHoldSec", 30.0); // present = motion within this many seconds
            d.put("presenceConfirm", 2);    // consecutive motion looks needed
            d.put("sleepAfterSec", 0.0);    // screen off after this long without motion; 0 = never
            d.put("sleepBootGraceSec", 300.0); // no auto-sleep this soon after the app starts
            d.put("sleepPauseOnUsb", true);    // never auto-sleep while a computer is on the USB port
            d.put("soundTrigger", true);    // play a demo sound when the mic hears something loud
            d.put("triggerDb", -6.0);       // peak dBFS (the "peak" number on screen); the level meter turns yellow above it
            d.put("soundCooldownSec", 10.0);
            d.put("soundVolume", 0.7);
        } catch (Exception ignored) {
        }
        return d;
    }

    static JSONObject load(Context c) {
        JSONObject d = defaults();
        try {
            String s = prefs(c).getString(KEY, null);
            if (s != null) merge(d, new JSONObject(s));
        } catch (Exception ignored) {
        }
        return d;
    }

    /** Merges the given keys into the stored config; unknown keys are rejected. */
    static JSONObject update(Context c, JSONObject patch) throws Exception {
        JSONObject cur = load(c);
        JSONObject def = defaults();
        Iterator<String> it = patch.keys();
        while (it.hasNext()) {
            String k = it.next();
            if (!def.has(k)) throw new IllegalArgumentException("unknown config key: " + k);
        }
        merge(cur, patch);
        prefs(c).edit().putString(KEY, cur.toString()).apply();
        return cur;
    }

    static void reset(Context c) {
        prefs(c).edit().remove(KEY).apply();
    }

    private static void merge(JSONObject into, JSONObject from) throws Exception {
        Iterator<String> it = from.keys();
        while (it.hasNext()) {
            String k = it.next();
            into.put(k, from.get(k));
        }
    }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
