package io.github.bownz.dk64recomp;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.util.Log;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Checks GitHub for a newer release of the Android port, at most once a day when the app
 * starts, and offers it: Download opens the release page (the player installs the APK from
 * there), Later asks again next time, Skip This Version stays quiet until the one after.
 * It only reads the public "latest release" page of the repository (no account, nothing sent
 * but the request itself). Settings > Gameplay > Check for Updates turns it off.
 */
final class UpdateCheck {
    private static final String TAG = "DK64Update";
    private static final String LATEST =
        "https://api.github.com/repos/Bownz/Donkey-Kong-64-Recompiled-Android-DS/releases/latest";
    private static final String PREFS = "dk64";
    static final String PREF_ENABLED = "update_check";
    private static final String PREF_LAST = "update_check_last";
    private static final String PREF_SKIPPED = "update_check_skipped";
    private static final long DAY_MS = 24L * 60 * 60 * 1000;

    private UpdateCheck() {}

    /** Turns the check on or off (the Check for Updates option). */
    static void setEnabled(Context c, boolean on) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(PREF_ENABLED, on).apply();
    }

    /** At start: checks in the background if it's on and a day has passed since the last check. */
    static void maybeCheck(final Activity activity) {
        final SharedPreferences prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        if (!prefs.getBoolean(PREF_ENABLED, true)) {
            return;
        }
        final long now = System.currentTimeMillis();
        if (now - prefs.getLong(PREF_LAST, 0) < DAY_MS) {
            return;
        }
        new Thread(() -> {
            try {
                JSONObject release = fetch();
                prefs.edit().putLong(PREF_LAST, now).apply();
                if (release == null || release.optBoolean("draft") || release.optBoolean("prerelease")) {
                    return;
                }
                final String tag = release.optString("tag_name", "");
                final String url = release.optString("html_url", "");
                final String name = release.optString("name", tag);
                String current = currentVersion(activity);
                if (tag.isEmpty() || url.isEmpty() || current == null || !isNewer(tag, current)) {
                    return;
                }
                if (tag.equals(prefs.getString(PREF_SKIPPED, ""))) {
                    return;
                }
                Log.i(TAG, "Update available: " + tag + " (running " + current + ")");
                activity.runOnUiThread(() -> offer(activity, prefs, tag, name, url, current));
            } catch (Exception e) {
                Log.i(TAG, "Update check failed: " + e);   // offline etc.: try again next start
            }
        }, "dk64-update-check").start();
    }

    private static void offer(Activity activity, SharedPreferences prefs, String tag, String name,
                              String url, String current) {
        if (activity.isFinishing() || activity.isDestroyed()) {
            return;
        }
        new AlertDialog.Builder(activity)
            .setTitle("Update available")
            .setMessage(name + " is out on GitHub (you have " + current + ").\n\n"
                + "Download the APK from the release page and install it over this one; "
                + "your saves and settings are kept.")
            .setPositiveButton("Download", (d, w) -> {
                try {
                    activity.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
                } catch (Exception e) {
                    Log.w(TAG, "Couldn't open " + url, e);
                }
            })
            .setNeutralButton("Skip This Version", (d, w) -> prefs.edit().putString(PREF_SKIPPED, tag).apply())
            .setNegativeButton("Later", (d, w) -> prefs.edit().putLong(PREF_LAST, 0).apply())
            .show();
    }

    private static JSONObject fetch() throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(LATEST).openConnection();
        conn.setConnectTimeout(8000);
        conn.setReadTimeout(8000);
        conn.setRequestProperty("Accept", "application/vnd.github+json");
        conn.setRequestProperty("User-Agent", "DK64Recompiled-Android");
        try {
            if (conn.getResponseCode() != 200) {
                return null;
            }
            try (InputStream in = conn.getInputStream()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0 && out.size() < 1 << 20) {
                    out.write(buf, 0, n);
                }
                return new JSONObject(out.toString("UTF-8"));
            }
        } finally {
            conn.disconnect();
        }
    }

    /** "0.3.1-beta" from versionName "0.3.1-beta (abc1234)". */
    private static String currentVersion(Context c) {
        try {
            PackageInfo info = c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
            return info.versionName == null ? null : info.versionName.split(" ")[0];
        } catch (Exception e) {
            return null;
        }
    }

    /** The numbers in a version ("v0.3.1-beta", "v.0.2.4-beta" -> 0, 3, 1 / 0, 2, 4). */
    private static List<Integer> numbers(String v) {
        List<Integer> out = new ArrayList<>();
        Matcher m = Pattern.compile("\\d+").matcher(v.split("-")[0]);
        while (m.find()) {
            try {
                out.add(Integer.parseInt(m.group()));
            } catch (NumberFormatException e) {
                out.add(0);
            }
        }
        return out;
    }

    static boolean isNewer(String latest, String current) {
        List<Integer> a = numbers(latest), b = numbers(current);
        for (int i = 0; i < Math.max(a.size(), b.size()); i++) {
            int x = i < a.size() ? a.get(i) : 0, y = i < b.size() ? b.get(i) : 0;
            if (x != y) {
                return x > y;
            }
        }
        return false;
    }
}
