package com.generalsx.zerohour;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.StatFs;
import android.util.Log;

import androidx.core.app.NotificationCompat;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

public class AssetDownloadService extends Service {
    private static final String TAG = "AssetDownloadService";
    private static final String CH_ID = "gzh_asset_dl";
    private static final int NOTIF_ID = 4202;
    static final String PREFS_NAME = "gzh_downloader";
    static final String PREF_MANIFEST_URL = "manifest_url";
    static final String PREF_BEARER_TOKEN = "bearer_token";
    static final String DEFAULT_MANIFEST_URL =
        "https://drive.usercontent.google.com/download?id=1h6g8cUNJLzaman_1bAXkemxAEXyVCswf&export=download&confirm=t";

    static final String ACTION_START = "com.generalsx.zerohour.DL_START";
    static final String ACTION_PAUSE = "com.generalsx.zerohour.DL_PAUSE";

    static class State {
        boolean running = false;
        boolean completed = false;
        String phase = "Idle";
        int chunkIndex = 0;
        int chunkTotal = 0;
        String chunkName = "";
        long downloadedBytes = 0;
        long totalBytes = 0;
        double speedMBps = 0.0;
        String error = null;
    }

    interface Listener {
        void onStateChanged(State s);
    }

    static volatile State currentState = new State();
    static volatile Listener listener;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final OkHttpClient http = new OkHttpClient.Builder()
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build();

    private Thread worker;
    private volatile boolean pauseRequested = false;

    static String effectiveManifestUrl(Context ctx) {
        String custom = ctx.getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .getString(PREF_MANIFEST_URL, "");
        if (custom != null && !custom.trim().isEmpty()) {
            return custom.trim();
        }
        return DEFAULT_MANIFEST_URL;
    }

    static void startDownload(Context ctx, String url, String token) {
        String trimmedUrl = url == null ? "" : url.trim();
        String trimmedTok = token == null ? "" : token.trim();
        if (!trimmedUrl.isEmpty() && !DEFAULT_MANIFEST_URL.equals(trimmedUrl)) {
            ctx.getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                .putString(PREF_MANIFEST_URL, trimmedUrl)
                .putString(PREF_BEARER_TOKEN, trimmedTok)
                .apply();
        }
        Intent i = new Intent(ctx, AssetDownloadService.class);
        i.setAction(ACTION_START);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            ctx.startForegroundService(i);
        } else {
            ctx.startService(i);
        }
    }

    static void pauseDownload(Context ctx) {
        Intent i = new Intent(ctx, AssetDownloadService.class);
        i.setAction(ACTION_PAUSE);
        ctx.startService(i);
    }

    @Override public void onCreate() {
        super.onCreate();
        ensureChannel();
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : ACTION_START;
        if (ACTION_PAUSE.equals(action)) {
            pauseRequested = true;
            State s = copyState();
            s.running = false;
            s.phase = "Paused";
            publish(s);
            stopForeground(STOP_FOREGROUND_DETACH);
            stopSelf();
            return START_NOT_STICKY;
        }
        startForegroundSafe("Preparing game data download...");
        if (worker == null || !worker.isAlive()) {
            pauseRequested = false;
            worker = new Thread(this::runDownload, "GZH-AssetDL");
            worker.start();
        }
        return START_NOT_STICKY;
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    private void ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(CH_ID, "Game Data Download", NotificationManager.IMPORTANCE_LOW);
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.createNotificationChannel(ch);
        }
    }

    private void startForegroundSafe(String text) {
        Notification n = buildNotification(text, 0, true);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            startForeground(NOTIF_ID, n);
        }
    }

    private Notification buildNotification(String text, int percent, boolean indeterminate) {
        return new NotificationCompat.Builder(this, CH_ID)
            .setContentTitle("Generals Zero Hour — Data Download")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setProgress(100, percent, indeterminate)
            .setOngoing(true)
            .build();
    }

    private void updateNotification(String text, int percent, boolean indeterminate) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) {
            nm.notify(NOTIF_ID, buildNotification(text, percent, indeterminate));
        }
    }

    private State copyState() {
        State src = currentState;
        State dst = new State();
        dst.running = src.running;
        dst.completed = src.completed;
        dst.phase = src.phase;
        dst.chunkIndex = src.chunkIndex;
        dst.chunkTotal = src.chunkTotal;
        dst.chunkName = src.chunkName;
        dst.downloadedBytes = src.downloadedBytes;
        dst.totalBytes = src.totalBytes;
        dst.speedMBps = src.speedMBps;
        dst.error = src.error;
        return dst;
    }

    private void publish(State s) {
        currentState = s;
        Listener l = listener;
        if (l != null) {
            mainHandler.post(() -> l.onStateChanged(s));
        }
    }

    static String normalizeManifestUrl(String raw) {
        String s = raw == null ? "" : raw.trim();
        if (s.isEmpty()) return DEFAULT_MANIFEST_URL;
        if (!s.toLowerCase(Locale.US).startsWith("http://") && !s.toLowerCase(Locale.US).startsWith("https://")) {
            s = "http://" + s;
        }
        String lower = s.toLowerCase(Locale.US);
        if (!s.contains("?") && !lower.contains("google.com") && !lower.endsWith(".json")) {
            if (s.endsWith("/")) s += "manifest.json";
            else s += "/manifest.json";
        }
        return s;
    }

    static boolean isHtmlContentType(String contentType) {
        return contentType != null && contentType.toLowerCase(Locale.US).contains("text/html");
    }

    private Request.Builder authReq(String url, String token) {
        Request.Builder rb = new Request.Builder().url(url);
        if (token != null && !token.trim().isEmpty()) {
            rb.header("Authorization", "Bearer " + token.trim());
        }
        return rb;
    }

    private Set<String> loadCompleted(File f) {
        Set<String> set = new HashSet<>();
        if (!f.isFile()) return set;
        try {
            JSONArray arr = new JSONArray(AssetVerifier.readAllText(f));
            for (int i = 0; i < arr.length(); i++) set.add(arr.getString(i));
        } catch (Exception ignored) {}
        return set;
    }

    private void saveCompleted(File f, Set<String> set) {
        try {
            JSONArray arr = new JSONArray();
            for (String s : set) arr.put(s);
            AssetVerifier.writeAllText(f, arr.toString(2));
        } catch (Exception ignored) {}
    }

    private void runDownload() {
        State st = new State();
        st.running = true;
        st.phase = "Connecting";
        publish(st);

        try {
            String rawUrl = effectiveManifestUrl(this);
            String token = getSharedPreferences(PREFS_NAME, MODE_PRIVATE).getString(PREF_BEARER_TOKEN, "");
            String manifestUrl = normalizeManifestUrl(rawUrl);

            // 1. Fetch manifest.json
            String manifestJson;
            try (Response resp = http.newCall(authReq(manifestUrl, token).build()).execute()) {
                if (!resp.isSuccessful()) {
                    throw new IOException("Manifest HTTP " + resp.code() + " from " + manifestUrl);
                }
                if (isHtmlContentType(resp.header("Content-Type"))) {
                    throw new IOException("Server returned HTML page instead of manifest.json (check link sharing or quota).");
                }
                ResponseBody body = resp.body();
                if (body == null) throw new IOException("Empty manifest response");
                manifestJson = body.string();
                if (manifestJson.startsWith("\uFEFF")) {
                    manifestJson = manifestJson.substring(1);
                }
                if (manifestJson.trim().startsWith("<")) {
                    throw new IOException("Server returned HTML page instead of manifest.json (check link sharing or quota).");
                }
            }

            JSONObject manifest = new JSONObject(manifestJson);
            JSONArray chunksArr = manifest.getJSONArray("chunks");
            JSONArray verifyArr = manifest.getJSONArray("verify_files");

            List<JSONObject> wanted = new ArrayList<>();
            long totalBytes = 0;
            for (int i = 0; i < chunksArr.length(); i++) {
                JSONObject c = chunksArr.getJSONObject(i);
                String platform = c.optString("platform", "all");
                if ("all".equalsIgnoreCase(platform)) {
                    wanted.add(c);
                    totalBytes += c.optLong("size", 0);
                }
            }
            if (wanted.isEmpty()) {
                throw new IOException("Manifest contains no Android-compatible chunks.");
            }

            File root = AssetVerifier.managedRoot(this);
            File dlDir = new File(root, ".downloads");
            File doneFile = new File(root, ".completed_chunks.json");
            if (!dlDir.isDirectory() && !dlDir.mkdirs()) {
                throw new IOException("Cannot create download directory: " + dlDir.getAbsolutePath());
            }

            Set<String> completed = loadCompleted(doneFile);
            long alreadyDone = 0;
            long remainingUnpacked = 0;
            for (JSONObject c : wanted) {
                String id = c.getString("id");
                if (completed.contains(id)) {
                    alreadyDone += c.optLong("size", 0);
                } else {
                    long u = c.optLong("unpacked_size", 0);
                    remainingUnpacked += (u > 0 ? u : c.optLong("size", 0));
                }
            }

            // 2. Check free disk space: (remaining unpacked + 500 MB safety buffer)
            StatFs stat = new StatFs(root.getAbsolutePath());
            long freeBytes = stat.getAvailableBytes();
            long needBytes = remainingUnpacked + 500L * 1024L * 1024L;
            if (remainingUnpacked > 0 && freeBytes < needBytes) {
                throw new IOException(String.format(Locale.US,
                    "Not enough free storage: need %.2f GB free, only %.2f GB available.",
                    needBytes / (1024.0 * 1024.0 * 1024.0), freeBytes / (1024.0 * 1024.0 * 1024.0)));
            }

            st.chunkTotal = wanted.size();
            st.totalBytes = totalBytes;
            st.downloadedBytes = alreadyDone;
            publish(st);

            URI baseUri = URI.create(manifestUrl);
            long doneBytes = alreadyDone;

            for (int i = 0; i < wanted.size(); i++) {
                if (pauseRequested) {
                    st.running = false;
                    st.phase = "Paused";
                    publish(st);
                    return;
                }
                JSONObject c = wanted.get(i);
                String cid = c.getString("id");
                String filename = c.getString("filename");
                long expectedSize = c.optLong("size", 0);
                String expectedSha = c.optString("sha256", "").trim().toLowerCase(Locale.US);

                if (completed.contains(cid)) {
                    continue;
                }

                File partFile = new File(dlDir, filename + ".part");
                long offset = partFile.isFile() ? partFile.length() : 0;
                if (offset > expectedSize && expectedSize > 0) {
                    partFile.delete();
                    offset = 0;
                }

                if (expectedSize == 0 || offset < expectedSize) {
                    String directUrl = c.optString("url", "").trim();
                    String chunkUrl = directUrl.isEmpty() ? baseUri.resolve(filename).toString() : directUrl;
                    Request.Builder rb = authReq(chunkUrl, token);
                    if (offset > 0) {
                        rb.header("Range", "bytes=" + offset + "-");
                    }
                    try (Response resp = http.newCall(rb.build()).execute()) {
                        int code = resp.code();
                        boolean append = (code == 206 && offset > 0);
                        if (isHtmlContentType(resp.header("Content-Type"))) {
                            throw new IOException("Chunk " + filename + " returned HTML error page instead of zip.");
                        }
                        if (code == 416 && expectedSize > 0 && offset == expectedSize) {
                            // Already complete on disk
                        } else if (code != 206 && code != 200) {
                            throw new IOException("Chunk " + filename + " HTTP " + code);
                        } else {
                            if (!append) offset = 0;
                            ResponseBody body = resp.body();
                            if (body == null) throw new IOException("Empty chunk body: " + filename);
                            byte[] buf = new byte[128 * 1024];
                            long startNs = System.nanoTime();
                            long sessionRead = 0;
                            long lastEmitMs = 0;
                            boolean checkedHeader = append;

                            try (InputStream in = body.byteStream();
                                 OutputStream out = new FileOutputStream(partFile, append)) {
                                int n;
                                while ((n = in.read(buf)) > 0) {
                                    if (!checkedHeader) {
                                        if (n < 2 || buf[0] != 0x50 || buf[1] != 0x4B) {
                                            out.close();
                                            partFile.delete();
                                            throw new IOException("Chunk " + filename + " is not a valid zip file (unexpected header).");
                                        }
                                        checkedHeader = true;
                                    }
                                    if (pauseRequested) {
                                        st.running = false;
                                        st.phase = "Paused";
                                        st.chunkIndex = i + 1;
                                        st.chunkName = filename;
                                        st.downloadedBytes = doneBytes + offset;
                                        publish(st);
                                        return;
                                    }
                                    out.write(buf, 0, n);
                                    offset += n;
                                    sessionRead += n;
                                    long now = System.currentTimeMillis();
                                    if (now - lastEmitMs >= 200) {
                                        double sec = (System.nanoTime() - startNs) / 1_000_000_000.0;
                                        double speed = sec > 0.05 ? (sessionRead / 1048576.0) / sec : 0.0;
                                        st.phase = "Downloading";
                                        st.chunkIndex = i + 1;
                                        st.chunkName = filename;
                                        st.downloadedBytes = doneBytes + offset;
                                        st.speedMBps = speed;
                                        publish(st);
                                        int pct = totalBytes > 0 ? (int) ((st.downloadedBytes * 100L) / totalBytes) : 0;
                                        updateNotification(String.format(Locale.US, "Downloading %d/%d (%d%%) — %.1f MB/s",
                                            i + 1, wanted.size(), pct, speed), pct, false);
                                        lastEmitMs = now;
                                    }
                                }
                            }
                        }
                    }
                }

                // Verify chunk SHA-256
                st.phase = "Verifying";
                st.chunkIndex = i + 1;
                st.chunkName = filename;
                st.downloadedBytes = doneBytes + expectedSize;
                st.speedMBps = 0;
                publish(st);
                updateNotification("Verifying " + (i + 1) + "/" + wanted.size() + " (" + filename + ")",
                    totalBytes > 0 ? (int) ((st.downloadedBytes * 100L) / totalBytes) : 0, true);

                String actualSha = AssetVerifier.sha256File(partFile);
                if (!expectedSha.isEmpty() && !actualSha.equalsIgnoreCase(expectedSha)) {
                    partFile.delete();
                    throw new IOException("Checksum mismatch on " + filename + " — deleted corrupted chunk, tap Resume.");
                }

                // Extract directly into managedRoot
                st.phase = "Extracting";
                publish(st);
                updateNotification("Extracting " + (i + 1) + "/" + wanted.size() + " (" + filename + ")",
                    totalBytes > 0 ? (int) ((st.downloadedBytes * 100L) / totalBytes) : 0, true);
                extractZipSafe(partFile, root);

                // Delete chunk immediately so device never needs 2x storage
                partFile.delete();
                completed.add(cid);
                doneBytes += expectedSize;
                saveCompleted(doneFile, completed);
            }

            // Final SHA-256 verification of all critical files
            st.phase = "Verifying";
            st.downloadedBytes = totalBytes;
            publish(st);
            AssetVerifier.verifyAgainstManifest(root, verifyArr, (idx, cnt, path) -> {
                st.chunkIndex = idx;
                st.chunkTotal = cnt;
                st.chunkName = new File(path).getName();
                publish(st);
            });

            // Wire engine paths + copy bundled Cyrillic fonts/dxvk.conf
            AssetVerifier.wireManagedPaths(this);
            deleteRecursive(dlDir);

            st.running = false;
            st.completed = true;
            st.phase = "Ready";
            st.error = null;
            publish(st);
        } catch (Exception e) {
            Log.e(TAG, "Asset download failed", e);
            st.running = false;
            st.phase = "Error";
            st.error = e.getMessage() != null ? e.getMessage() : e.toString();
            publish(st);
        } finally {
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
        }
    }

    private static void extractZipSafe(File zipFile, File targetRoot) throws IOException {
        String rootPrefix = targetRoot.getCanonicalPath() + File.separator;
        byte[] buf = new byte[128 * 1024];
        try (ZipInputStream zis = new ZipInputStream(new BufferedInputStream(new FileInputStream(zipFile)))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                String name = entry.getName().replace('\\', '/');
                File out = new File(targetRoot, name);
                String canon = out.getCanonicalPath();
                if (!canon.startsWith(rootPrefix)) {
                    throw new IOException("Zip entry escapes target folder: " + name);
                }
                if (entry.isDirectory()) {
                    out.mkdirs();
                    continue;
                }
                File parent = out.getParentFile();
                if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                    throw new IOException("Cannot create dir: " + parent.getAbsolutePath());
                }
                try (OutputStream fos = new FileOutputStream(out)) {
                    int n;
                    while ((n = zis.read(buf)) > 0) {
                        fos.write(buf, 0, n);
                    }
                }
            }
        }
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) deleteRecursive(c);
        }
        f.delete();
    }
}
