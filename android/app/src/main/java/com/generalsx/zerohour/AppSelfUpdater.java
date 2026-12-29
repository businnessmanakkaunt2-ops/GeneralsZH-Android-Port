package com.generalsx.zerohour;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.widget.Toast;

import androidx.core.content.FileProvider;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

final class AppSelfUpdater {
    private static boolean sAutoChecked = false;
    private static final OkHttpClient HTTP = new OkHttpClient.Builder()
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build();

    private AppSelfUpdater() {}

    private static Request.Builder authReq(String url, String token) {
        Request.Builder rb = new Request.Builder().url(url);
        if (token != null && !token.trim().isEmpty()) {
            rb.header("Authorization", "Bearer " + token.trim());
        }
        return rb;
    }

    static int localVersionCode(Context ctx) {
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            if (Build.VERSION.SDK_INT >= 28) return (int) pi.getLongVersionCode();
            return pi.versionCode;
        } catch (Exception e) {
            return 0;
        }
    }

    static void checkAndPrompt(Activity act, boolean silent) {
        if (silent) {
            if (sAutoChecked) return;
            sAutoChecked = true;
        }
        SharedPreferences prefs = act.getSharedPreferences(AssetDownloadService.PREFS_NAME, Context.MODE_PRIVATE);
        String token = prefs.getString(AssetDownloadService.PREF_BEARER_TOKEN, "");
        String manifestUrl = AssetDownloadService.normalizeManifestUrl(AssetDownloadService.effectiveManifestUrl(act));

        new Thread(() -> {
            try (Response resp = HTTP.newCall(authReq(manifestUrl, token).build()).execute()) {
                if (!resp.isSuccessful() || resp.body() == null) {
                    if (!silent) {
                        act.runOnUiThread(() -> Toast.makeText(act, "Update check failed: HTTP " + resp.code(), Toast.LENGTH_SHORT).show());
                    }
                    return;
                }
                if (AssetDownloadService.isHtmlContentType(resp.header("Content-Type"))) {
                    if (!silent) {
                        act.runOnUiThread(() -> Toast.makeText(act, "Server returned HTML instead of manifest.json.", Toast.LENGTH_LONG).show());
                    }
                    return;
                }
                String mBody = resp.body().string();
                if (mBody.startsWith("\uFEFF")) mBody = mBody.substring(1);
                if (mBody.trim().startsWith("<")) {
                    if (!silent) {
                        act.runOnUiThread(() -> Toast.makeText(act, "Server returned HTML instead of manifest.json.", Toast.LENGTH_LONG).show());
                    }
                    return;
                }
                JSONObject m = new JSONObject(mBody);
                JSONObject app = m.optJSONObject("android_app");
                if (app == null) {
                    if (!silent) {
                        act.runOnUiThread(() -> Toast.makeText(act, "No android_app entry in manifest.json.", Toast.LENGTH_SHORT).show());
                    }
                    return;
                }
                int remoteCode = app.optInt("version_code", 0);
                String remoteVer = app.optString("version", "?");
                String filename = app.optString("filename", "GeneralsZH-Android.apk");
                String sha = app.optString("sha256", "").trim().toLowerCase(Locale.US);
                long size = app.optLong("size", 0);
                int localCode = localVersionCode(act);

                if (remoteCode <= localCode) {
                    if (!silent) {
                        act.runOnUiThread(() -> Toast.makeText(act, "App is up to date (v" + remoteVer + ").", Toast.LENGTH_SHORT).show());
                    }
                    return;
                }

                String directUrl = app.optString("url", "").trim();
                String apkUrl = directUrl.isEmpty() ? URI.create(manifestUrl).resolve(filename).toString() : directUrl;
                act.runOnUiThread(() -> new AlertDialog.Builder(act)
                    .setTitle("Update Available: v" + remoteVer)
                    .setMessage(String.format(Locale.US,
                        "A newer APK (v%s, %.1f MB) is ready. Your downloaded GeneralsZH/ game files stay untouched.",
                        remoteVer, size / 1048576.0))
                    .setPositiveButton("Download & Install", (d, w) -> downloadAndInstall(act, apkUrl, token, sha))
                    .setNegativeButton("Later", null)
                    .show());
            } catch (Exception e) {
                if (!silent) {
                    act.runOnUiThread(() -> Toast.makeText(act, "Update error: " + e.getMessage(), Toast.LENGTH_LONG).show());
                }
            }
        }, "GZH-AppUpdate").start();
    }

    private static void downloadAndInstall(Activity act, String apkUrl, String token, String expectedSha) {
        if (Build.VERSION.SDK_INT >= 26 && !act.getPackageManager().canRequestPackageInstalls()) {
            Toast.makeText(act, "Allow 'Install unknown apps' for GeneralsZH, then tap Update again.", Toast.LENGTH_LONG).show();
            try {
                act.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + act.getPackageName())));
            } catch (Exception ignored) {}
            return;
        }
        Toast.makeText(act, "Downloading app update...", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            File apkFile = new File(act.getCacheDir(), "update_app.apk");
            try (Response resp = HTTP.newCall(authReq(apkUrl, token).build()).execute()) {
                if (!resp.isSuccessful() || resp.body() == null) {
                    throw new Exception("HTTP " + resp.code());
                }
                if (AssetDownloadService.isHtmlContentType(resp.header("Content-Type"))) {
                    throw new Exception("Server returned HTML page instead of APK.");
                }
                ResponseBody body = resp.body();
                byte[] buf = new byte[128 * 1024];
                boolean checkedHeader = false;
                try (InputStream in = body.byteStream(); OutputStream out = new FileOutputStream(apkFile)) {
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        if (!checkedHeader) {
                            if (n < 2 || buf[0] != 0x50 || buf[1] != 0x4B) {
                                throw new Exception("Downloaded update is not a valid APK.");
                            }
                            checkedHeader = true;
                        }
                        out.write(buf, 0, n);
                    }
                }
                if (!expectedSha.isEmpty()) {
                    String got = AssetVerifier.sha256File(apkFile);
                    if (!got.equalsIgnoreCase(expectedSha)) {
                        apkFile.delete();
                        throw new Exception("APK SHA-256 mismatch!");
                    }
                }
                Uri uri = FileProvider.getUriForFile(act, act.getPackageName() + ".fileprovider", apkFile);
                Intent install = new Intent(Intent.ACTION_VIEW);
                install.setDataAndType(uri, "application/vnd.android.package-archive");
                install.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
                act.runOnUiThread(() -> act.startActivity(install));
            } catch (Exception e) {
                apkFile.delete();
                act.runOnUiThread(() -> Toast.makeText(act, "Update failed: " + e.getMessage(), Toast.LENGTH_LONG).show());
            }
        }, "GZH-AppUpdateDL").start();
    }
}
