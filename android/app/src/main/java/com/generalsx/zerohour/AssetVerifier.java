package com.generalsx.zerohour;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileWriter;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;

final class AssetVerifier {
    private static final String TAG = "AssetVerifier";
    static final String VERIFIED_FILE = ".verified_manifest.json";
    private static final String[] CRITICAL_FILES = {
        "ZeroHour/00RussianZH.big",
        "ZeroHour/INIZH.big",
        "Generals/00Russian.big",
        "Generals/00SibSpeech.big",
        "Generals/INI.big",
    };

    interface ProgressCallback {
        void onFile(int index, int total, String path);
    }

    private AssetVerifier() {}

    static File managedRoot(Context ctx) {
        File ext = ctx.getExternalFilesDir(null);
        return ext != null ? new File(ext, "GeneralsZH") : new File(ctx.getFilesDir(), "GeneralsZH");
    }

    static File managedZeroHourDir(Context ctx) {
        return new File(managedRoot(ctx), "ZeroHour");
    }

    static File managedBaseDir(Context ctx) {
        return new File(managedRoot(ctx), "Generals");
    }

    static boolean isManagedInstallVerified(Context ctx) {
        File root = managedRoot(ctx);
        for (String rel : CRITICAL_FILES) {
            File f = new File(root, rel);
            if (!f.isFile() || f.length() == 0) {
                return false;
            }
        }
        File marker = new File(root, VERIFIED_FILE);
        if (!marker.isFile()) {
            return false;
        }
        try {
            JSONArray arr = new JSONArray(readAllText(marker));
            if (arr.length() == 0) {
                return false;
            }
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                String platform = o.optString("platform", "all");
                if (!"all".equalsIgnoreCase(platform)) {
                    continue;
                }
                String path = o.optString("path");
                long size = o.optLong("size", -1);
                File f = new File(root, path);
                if (!f.isFile() || (size > 0 && f.length() != size)) {
                    return false;
                }
            }
            return true;
        } catch (Exception e) {
            Log.w(TAG, "Failed reading verified marker", e);
            return false;
        }
    }

    static boolean hasValidManualInstall(Context ctx) {
        String saved = SetupActivity.getSavedGamePath(ctx, SetupActivity.GAME_ZERO_HOUR);
        if (saved == null || saved.isEmpty()) {
            return false;
        }
        File dir = new File(saved);
        return dir.isDirectory() && new File(dir, "INIZH.big").isFile();
    }

    static void verifyAgainstManifest(File root, JSONArray verifyFiles, ProgressCallback cb) throws Exception {
        JSONArray verified = new JSONArray();
        int count = 0;
        for (int i = 0; i < verifyFiles.length(); i++) {
            JSONObject vf = verifyFiles.getJSONObject(i);
            if ("all".equalsIgnoreCase(vf.optString("platform", "all"))) {
                count++;
            }
        }
        int idx = 0;
        for (int i = 0; i < verifyFiles.length(); i++) {
            JSONObject vf = verifyFiles.getJSONObject(i);
            String platform = vf.optString("platform", "all");
            if (!"all".equalsIgnoreCase(platform)) {
                continue;
            }
            idx++;
            String rel = vf.optString("path");
            long expectedSize = vf.optLong("size", -1);
            String expectedSha = vf.optString("sha256", "").trim().toLowerCase(Locale.US);
            if (cb != null) {
                cb.onFile(idx, count, rel);
            }
            File f = new File(root, rel);
            if (!f.isFile()) {
                throw new IOException("Missing extracted file: " + rel);
            }
            if (expectedSize > 0 && f.length() != expectedSize) {
                throw new IOException("Size mismatch on " + rel + " (" + f.length() + " != " + expectedSize + ")");
            }
            if (!expectedSha.isEmpty()) {
                String actual = sha256File(f);
                if (!actual.equalsIgnoreCase(expectedSha)) {
                    throw new IOException("SHA-256 mismatch on " + rel);
                }
            }
            JSONObject rec = new JSONObject();
            rec.put("path", rel);
            rec.put("size", f.length());
            rec.put("mtime", f.lastModified());
            rec.put("sha256", expectedSha);
            rec.put("platform", "all");
            verified.put(rec);
        }
        writeAllText(new File(root, VERIFIED_FILE), verified.toString(2));
    }

    static void wireManagedPaths(Context ctx) {
        File zhDir = managedZeroHourDir(ctx);
        File baseDir = managedBaseDir(ctx);
        SharedPreferences prefs = ctx.getSharedPreferences(SetupActivity.PREFS_NAME, Context.MODE_PRIVATE);
        prefs.edit()
            .putString(SetupActivity.PREF_GAME, SetupActivity.GAME_ZERO_HOUR)
            .putString(SetupActivity.PREF_GAME_PATH, zhDir.getAbsolutePath())
            .putString(SetupActivity.PREF_BASE_GENERALS_PATH, baseDir.getAbsolutePath())
            .apply();
        SetupActivity.writeNativeGameMarker(ctx, zhDir.getAbsolutePath());
        try {
            writeAllText(new File(ctx.getFilesDir(), "generals_base_path.txt"), baseDir.getAbsolutePath() + "\n");
        } catch (IOException e) {
            Log.w(TAG, "Failed writing generals_base_path.txt", e);
        }
        File extRoot = ctx.getExternalFilesDir(null);
        if (extRoot != null) {
            SetupActivity.copyBundledRuntimeIfMissing(extRoot, zhDir.getAbsolutePath());
        }
    }

    static String sha256File(File file) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] buf = new byte[64 * 1024];
        try (InputStream in = new BufferedInputStream(new FileInputStream(file))) {
            int n;
            while ((n = in.read(buf)) > 0) {
                md.update(buf, 0, n);
            }
        }
        byte[] digest = md.digest();
        StringBuilder sb = new StringBuilder(digest.length * 2);
        for (byte b : digest) {
            sb.append(String.format(Locale.US, "%02x", b));
        }
        return sb.toString();
    }

    static String readAllText(File file) throws IOException {
        byte[] data = new byte[(int) file.length()];
        try (FileInputStream in = new FileInputStream(file)) {
            int off = 0;
            while (off < data.length) {
                int r = in.read(data, off, data.length - off);
                if (r < 0) break;
                off += r;
            }
        }
        return new String(data, StandardCharsets.UTF_8);
    }

    static void writeAllText(File file, String text) throws IOException {
        File parent = file.getParentFile();
        if (parent != null && !parent.isDirectory()) {
            parent.mkdirs();
        }
        try (FileWriter w = new FileWriter(file, false)) {
            w.write(text);
        }
    }
}
