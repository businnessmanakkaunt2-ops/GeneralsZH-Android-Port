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
        File langMarker = new File(ctx.getFilesDir(), "game_language.cfg");
        if (!langMarker.isFile() || !LocaleHelper.hasGameTextToken(ctx)) {
            try {
                writeAllText(langMarker, "english\n");
            } catch (IOException e) {
                Log.w(TAG, "Failed writing game_language.cfg", e);
            }
        }
        File extRoot = ctx.getExternalFilesDir(null);
        if (extRoot != null) {
            SetupActivity.copyBundledRuntimeIfMissing(extRoot, zhDir.getAbsolutePath());
        }
        ensureOptionsIni(ctx, BridgeVoiceService.isRunning() ? BridgeVoiceService.lastVirtualIp : null);
    }

    static void ensureOptionsIni(Context ctx, String virtualIp) {
        try {
            File userDir = SetupActivity.userDataDir(ctx);
            if (!userDir.isDirectory()) {
                userDir.mkdirs();
            }
            File opt = new File(userDir, "Options.ini");
            String ip = (virtualIp != null && !virtualIp.trim().isEmpty()) ? virtualIp.trim() : "";
            if (!opt.isFile()) {
                String content = null;
                File defZh = new File(managedZeroHourDir(ctx), "DefaultOptions.ini");
                File ext = ctx.getExternalFilesDir(null);
                File defExt = ext != null ? new File(ext, "DefaultOptions.ini") : null;
                if (defZh.isFile()) {
                    content = readAllText(defZh);
                } else if (defExt != null && defExt.isFile()) {
                    content = readAllText(defExt);
                } else {
                    content = "AntiAliasing = 1\n"
                        + "BuildingOcclusion = yes\n"
                        + "DynamicLOD = no\n"
                        + "ExtraAnimations = yes\n"
                        + "HeatEffects = yes\n"
                        + "IdealStaticGameLOD = High\n"
                        + "StaticGameLOD = High\n"
                        + "TextureReduction = 0\n"
                        + "UseCloudMap = yes\n"
                        + "UseLightMap = yes\n"
                        + "UseShadowDecals = yes\n"
                        + "UseShadowVolumes = yes\n";
                }
                writeAllText(opt, patchOptionsText(content, ip));
                return;
            }
            String existing = readAllText(opt);
            String patched = patchOptionsText(existing, ip);
            if (!patched.equals(existing)) {
                writeAllText(opt, patched);
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed ensuring Options.ini", e);
        }
    }

    private static String patchOptionsText(String raw, String virtualIp) {
        String[] lines = raw.replace("\r\n", "\n").split("\n", -1);
        StringBuilder sb = new StringBuilder(raw.length() + 128);
        boolean hasSendDelay = false;
        boolean hasIp = false;
        boolean hasGsIp = false;
        boolean hasFontAdj = false;
        for (int i = 0; i < lines.length; i++) {
            String ln = lines[i];
            String trimmed = ln.trim();
            String low = trimmed.toLowerCase(Locale.US);
            if (low.startsWith("senddelay") && trimmed.contains("=")) {
                sb.append("SendDelay = yes");
                hasSendDelay = true;
            } else if (!virtualIp.isEmpty() && low.startsWith("ipaddress") && trimmed.contains("=")) {
                sb.append("IPAddress = ").append(virtualIp);
                hasIp = true;
            } else if (!virtualIp.isEmpty() && low.startsWith("gamespyipaddress") && trimmed.contains("=")) {
                sb.append("GameSpyIPAddress = ").append(virtualIp);
                hasGsIp = true;
            } else if (low.startsWith("resolutionfontadjustment") && trimmed.contains("=")) {
                sb.append(ln);
                hasFontAdj = true;
            } else {
                sb.append(ln);
            }
            if (i < lines.length - 1) sb.append('\n');
        }
        if (sb.length() > 0 && sb.charAt(sb.length() - 1) != '\n') sb.append('\n');
        if (!hasSendDelay) sb.append("SendDelay = yes\n");
        if (!hasFontAdj) sb.append("ResolutionFontAdjustment = 100\n");
        if (!virtualIp.isEmpty()) {
            if (!hasIp) sb.append("IPAddress = ").append(virtualIp).append('\n');
            if (!hasGsIp) sb.append("GameSpyIPAddress = ").append(virtualIp).append('\n');
        }
        return sb.toString();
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
