package com.generalsx.zerohour;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.StatFs;
import android.text.InputType;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import java.io.File;
import java.util.Locale;

public class AssetDownloadActivity extends Activity implements AssetDownloadService.Listener {
    private TextView statusBadge;
    private TextView chunkText;
    private TextView statsText;
    private TextView storageText;
    private TextView urlPreview;
    private ProgressBar progressBar;
    private TextView primaryBtn;
    private boolean autoStarted = false;

    @Override protected void onCreate(Bundle savedInstanceState) {
        ThemeHelper.apply(this);
        super.onCreate(savedInstanceState);
        ThemeHelper.applyBars(this);
        setTitle("Generals Zero Hour Setup");

        if (Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, new String[]{ Manifest.permission.POST_NOTIFICATIONS }, 3001);
        }

        buildUi();
        refreshStorage();
        onStateChanged(AssetDownloadService.currentState);
    }

    @Override protected void onResume() {
        super.onResume();
        AssetDownloadService.listener = this;
        refreshStorage();
        if (AssetVerifier.isManagedInstallVerified(this)) {
            AssetVerifier.wireManagedPaths(this);
            startActivity(new Intent(this, SupabaseMultiplayerActivity.class));
            finish();
            return;
        }
        refreshUrlPreview();
        AssetDownloadService.State cur = AssetDownloadService.currentState;
        if (!autoStarted && !cur.running && !cur.completed
                && !"Paused".equals(cur.phase)
                && (cur.error == null || cur.error.isEmpty())) {
            autoStarted = true;
            String tok = getSharedPreferences(AssetDownloadService.PREFS_NAME, MODE_PRIVATE)
                .getString(AssetDownloadService.PREF_BEARER_TOKEN, "");
            AssetDownloadService.startDownload(this, AssetDownloadService.effectiveManifestUrl(this), tok);
        }
        onStateChanged(AssetDownloadService.currentState);
    }

    @Override protected void onPause() {
        if (AssetDownloadService.listener == this) {
            AssetDownloadService.listener = null;
        }
        super.onPause();
    }

    private void buildUi() {
        ScrollView scroll = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(20);
        root.setPadding(pad, pad, pad, pad);
        root.setBackgroundColor(UiKit.color(this, R.color.gzh_background));
        scroll.addView(root);
        setContentView(scroll);
        InsetUtil.applySafeInsets(scroll);

        TextView title = new TextView(this);
        title.setText("C&C: Generals Zero Hour");
        title.setTextSize(22);
        title.setTextColor(UiKit.color(this, R.color.gzh_on_surface));
        root.addView(title);

        TextView sub = new TextView(this);
        sub.setText("First-Launch Game Data Auto-Downloader\nReal 2003 engine + Russian voices (no manual zip/ZArchiver needed).");
        sub.setTextSize(14);
        sub.setPadding(0, dp(4), 0, dp(16));
        sub.setTextColor(UiKit.color(this, R.color.gzh_on_surface_variant));
        root.addView(sub);

        LinearLayout card = UiKit.card(root);
        statusBadge = new TextView(this);
        statusBadge.setText("Status: Ready to Download");
        statusBadge.setTextSize(16);
        statusBadge.setTextColor(UiKit.color(this, R.color.gzh_on_surface));
        card.addView(statusBadge);

        chunkText = new TextView(this);
        chunkText.setText("Preparing automatic download (1.46 GB)...");
        chunkText.setTextSize(13);
        chunkText.setPadding(0, dp(6), 0, dp(8));
        chunkText.setTextColor(UiKit.color(this, R.color.gzh_on_surface_variant));
        card.addView(chunkText);

        progressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(1000);
        progressBar.setProgress(0);
        LinearLayout.LayoutParams pblp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(16));
        card.addView(progressBar, pblp);

        statsText = new TextView(this);
        statsText.setText("0.0 MB / 0.0 MB");
        statsText.setTextSize(13);
        statsText.setPadding(0, dp(8), 0, dp(4));
        statsText.setTextColor(UiKit.color(this, R.color.gzh_on_surface));
        card.addView(statsText);

        storageText = new TextView(this);
        storageText.setTextSize(12);
        storageText.setPadding(0, dp(4), 0, dp(8));
        storageText.setTextColor(UiKit.color(this, R.color.gzh_on_surface_variant));
        card.addView(storageText);

        urlPreview = new TextView(this);
        urlPreview.setTextSize(12);
        urlPreview.setPadding(0, dp(2), 0, dp(12));
        urlPreview.setTextColor(UiKit.color(this, R.color.gzh_on_surface_variant));
        card.addView(urlPreview);
        refreshUrlPreview();

        primaryBtn = (TextView) UiKit.button(card, UiKit.BTN_PRIMARY, R.drawable.ic_gzh_download,
            "Download / Resume Game Data", () -> {
                if (AssetDownloadService.currentState.running) {
                    AssetDownloadService.pauseDownload(this);
                    return;
                }
                String tok = getSharedPreferences(AssetDownloadService.PREFS_NAME, MODE_PRIVATE)
                    .getString(AssetDownloadService.PREF_BEARER_TOKEN, "");
                AssetDownloadService.startDownload(this, AssetDownloadService.effectiveManifestUrl(this), tok);
            });

        UiKit.button(card, UiKit.BTN_TONAL, R.drawable.ic_gzh_folder,
            "Import Existing Folder", () -> {
                Intent i = new Intent(this, SetupActivity.class);
                i.putExtra("stay_in_setup", true);
                startActivity(i);
            });

        UiKit.button(root, UiKit.BTN_TONAL, R.drawable.ic_gzh_refresh,
            "Check App Update (Обновление)", () -> AppSelfUpdater.checkAndPrompt(this, false));

        UiKit.button(root, UiKit.BTN_TONAL, R.drawable.ic_gzh_sliders,
            "Engine & Graphics Settings", () -> {
                Intent i = new Intent(this, SetupActivity.class);
                i.putExtra("stay_in_setup", true);
                startActivity(i);
            });
    }

    private void refreshStorage() {
        File ext = getExternalFilesDir(null);
        if (ext == null) return;
        StatFs sf = new StatFs(ext.getAbsolutePath());
        double freeGB = sf.getAvailableBytes() / (1024.0 * 1024.0 * 1024.0);
        storageText.setText(String.format(Locale.US,
            "Free storage: %.2f GB  (app-private folder, zero permissions needed)", freeGB));
    }

    private void refreshUrlPreview() {
        String custom = getSharedPreferences(AssetDownloadService.PREFS_NAME, MODE_PRIVATE)
            .getString(AssetDownloadService.PREF_MANIFEST_URL, "");
        urlPreview.setText(custom == null || custom.trim().isEmpty()
            ? "Source: Cloud Server (Auto)"
            : "Source: " + custom.trim());
    }

    static void showServerSettingsDialog(Activity act) {
        SharedPreferences prefs = act.getSharedPreferences(AssetDownloadService.PREFS_NAME, MODE_PRIVATE);
        float d = act.getResources().getDisplayMetrics().density;
        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = Math.round(16 * d);
        box.setPadding(pad, Math.round(8 * d), pad, 0);

        EditText urlEdit = new EditText(act);
        urlEdit.setHint("Blank = Auto Google Drive, or http://192.168.1.10:8765/manifest.json");
        urlEdit.setInputType(InputType.TYPE_TEXT_VARIATION_URI);
        urlEdit.setText(prefs.getString(AssetDownloadService.PREF_MANIFEST_URL, ""));
        box.addView(urlEdit);

        EditText tokEdit = new EditText(act);
        tokEdit.setHint("Optional Bearer Token (for private R2 Worker)");
        tokEdit.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        tokEdit.setText(prefs.getString(AssetDownloadService.PREF_BEARER_TOKEN, ""));
        box.addView(tokEdit);

        new AlertDialog.Builder(act)
            .setTitle("Game Data Server (Wi-Fi / Custom)")
            .setView(box)
            .setPositiveButton("Save", (dlg, w) -> {
                String u = urlEdit.getText().toString().trim();
                String t = tokEdit.getText().toString().trim();
                prefs.edit()
                    .putString(AssetDownloadService.PREF_MANIFEST_URL, u)
                    .putString(AssetDownloadService.PREF_BEARER_TOKEN, t)
                    .apply();
                Toast.makeText(act, u.isEmpty() ? "Using default Cloud Server." : "Saved custom server URL.", Toast.LENGTH_SHORT).show();
            })
            .setNeutralButton("Reset to Default", (dlg, w) -> {
                prefs.edit()
                    .remove(AssetDownloadService.PREF_MANIFEST_URL)
                    .remove(AssetDownloadService.PREF_BEARER_TOKEN)
                    .apply();
                Toast.makeText(act, "Reset to default Cloud Server.", Toast.LENGTH_SHORT).show();
            })
            .setNegativeButton("Cancel", null)
            .show();
    }

    @Override public void onStateChanged(AssetDownloadService.State s) {
        runOnUiThread(() -> {
            if (s.completed) {
                AssetVerifier.wireManagedPaths(this);
                Toast.makeText(this, "Game data verified!", Toast.LENGTH_SHORT).show();
                startActivity(new Intent(this, SupabaseMultiplayerActivity.class));
                finish();
                return;
            }
            statusBadge.setText("Status: " + s.phase);
            if (s.error != null && !s.error.isEmpty()) {
                chunkText.setText("Error: " + s.error);
            } else if (s.chunkTotal > 0) {
                chunkText.setText(s.phase + " " + s.chunkIndex + "/" + s.chunkTotal
                    + (s.chunkName.isEmpty() ? "" : " (" + s.chunkName + ")"));
            }
            int permille = s.totalBytes > 0 ? (int) ((s.downloadedBytes * 1000L) / s.totalBytes) : 0;
            progressBar.setProgress(Math.max(0, Math.min(1000, permille)));
            double dlMB = s.downloadedBytes / 1048576.0;
            double totMB = s.totalBytes / 1048576.0;
            statsText.setText(String.format(Locale.US, "%.1f MB / %.1f MB  (%d%%)%s",
                dlMB, totMB, permille / 10,
                s.speedMBps > 0.05 ? String.format(Locale.US, "  •  %.1f MB/s", s.speedMBps) : ""));
            primaryBtn.setText(s.running ? "Pause Download" : "Download / Resume Game Data");
        });
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
