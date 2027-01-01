package com.generalsx.zerohour;

import android.Manifest;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import java.util.List;

public class SupabaseMultiplayerActivity extends AppCompatActivity implements BridgeVoiceService.UiListener {
    private EditText nameInput;
    private EditText roomInput;
    private TextView statusText;
    private TextView micBtn;
    private LinearLayout roomsBox;
    private LinearLayout peersBox;
    private boolean pendingLaunchAfterRotation = false;
    private final Handler launchHandler = new Handler(Looper.getMainLooper());
    private final Runnable launchFallback = this::startGameActivityNow;

    @Override protected void onCreate(Bundle savedInstanceState) {
        ThemeHelper.apply(this);
        super.onCreate(savedInstanceState);
        ThemeHelper.applyBars(this);

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, new String[]{ Manifest.permission.RECORD_AUDIO }, 2001);
        }

        Intent svc = new Intent(this, BridgeVoiceService.class);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(svc);
        else startService(svc);

        int onSurface = UiKit.color(this, R.color.gzh_on_surface);
        int onVariant = UiKit.color(this, R.color.gzh_on_surface_variant);
        int bgColor = UiKit.color(this, R.color.gzh_background);

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(bgColor);
        scroll.setFillViewport(true);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(bgColor);
        int pad = UiKit.dp(this, 16);
        root.setPadding(pad, pad, pad, pad);
        scroll.addView(root, new ScrollView.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        TextView title = new TextView(this);
        title.setText("C&C: Generals Zero Hour Online");
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(onSurface);
        root.addView(title);

        statusText = new TextView(this);
        statusText.setText("Connecting to Supabase...");
        statusText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        statusText.setTextColor(onVariant);
        statusText.setPadding(0, UiKit.dp(this, 4), 0, UiKit.dp(this, 8));
        root.addView(statusText);

        UiKit.button(root, UiKit.BTN_PRIMARY, R.drawable.ic_gzh_play,
            "PLAY ZERO HOUR (Campaign / Skirmish / Network)", this::launchZeroHour);

        LinearLayout roomCard = UiKit.card(root);
        UiKit.sectionHeader(roomCard, R.drawable.ic_gzh_globe, "Multiplayer Room & Voice", false);

        nameInput = styledInput("Callsign (e.g. General_RU)", "Android_" + (int) (100 + Math.random() * 899), onSurface, onVariant);
        roomCard.addView(nameInput);

        roomInput = styledInput("New Room Name (e.g. Generals RU Battle)", "", onSurface, onVariant);
        roomCard.addView(roomInput);

        UiKit.button(roomCard, UiKit.BTN_PRIMARY, 0, "Create Room", () -> {
            if (BridgeVoiceService.instance != null && BridgeVoiceService.instance.supabase != null) {
                String nm = nameInput.getText().toString().trim();
                String rm = roomInput.getText().toString().trim();
                if (nm.isEmpty()) nm = "Android";
                if (rm.isEmpty()) rm = nm + "'s Room";
                BridgeVoiceService.instance.resetPeers();
                BridgeVoiceService.instance.supabase.createRoom(rm, nm);
            }
        });

        micBtn = (TextView) UiKit.button(roomCard, UiKit.BTN_TONAL, 0, "Mic: ON", () -> {
            if (BridgeVoiceService.instance != null) {
                BridgeVoiceService.instance.setMuted(!BridgeVoiceService.muted);
            }
        });

        UiKit.button(roomCard, UiKit.BTN_TONAL, 0, "Leave Current Room", () -> {
            if (BridgeVoiceService.instance != null) {
                if (BridgeVoiceService.instance.supabase != null) {
                    BridgeVoiceService.instance.supabase.leaveRoom();
                }
                BridgeVoiceService.instance.resetPeers();
                BridgeVoiceService.instance.deleteBridgeConfig();
            }
            onUpdate();
        });

        LinearLayout openCard = UiKit.card(root);
        UiKit.sectionHeader(openCard, R.drawable.ic_gzh_globe, "Open Rooms Worldwide", false);
        roomsBox = new LinearLayout(this);
        roomsBox.setOrientation(LinearLayout.VERTICAL);
        openCard.addView(roomsBox);

        LinearLayout peersCard = UiKit.card(root);
        UiKit.sectionHeader(peersCard, R.drawable.ic_gzh_chip, "Players in Room (Virtual LAN)", false);
        peersBox = new LinearLayout(this);
        peersBox.setOrientation(LinearLayout.VERTICAL);
        peersCard.addView(peersBox);

        LinearLayout toolsCard = UiKit.card(root);
        UiKit.button(toolsCard, UiKit.BTN_TONAL, R.drawable.ic_gzh_refresh,
            "Check App Update (Обновление)", () -> AppSelfUpdater.checkAndPrompt(this, false));

        UiKit.button(toolsCard, UiKit.BTN_TONAL, R.drawable.ic_gzh_sliders,
            "Engine & Graphics Settings", () -> {
                Intent i = new Intent(this, SetupActivity.class);
                i.putExtra("stay_in_setup", true);
                startActivity(i);
            });

        UiKit.button(toolsCard, UiKit.BTN_DANGER, 0, "Stop Voice & Exit", () -> {
            stopService(new Intent(this, BridgeVoiceService.class));
            finish();
        });

        setContentView(scroll);
        InsetUtil.applySafeInsets(scroll);
    }

    private EditText styledInput(String hint, String value, int textColor, int hintColor) {
        EditText et = new EditText(this);
        et.setHint(hint);
        et.setText(value);
        et.setTextColor(textColor);
        et.setHintTextColor(hintColor);
        et.setBackgroundTintList(ColorStateList.valueOf(hintColor));
        et.setSingleLine(true);
        et.setPadding(UiKit.dp(this, 8), UiKit.dp(this, 10), UiKit.dp(this, 8), UiKit.dp(this, 10));
        return et;
    }

    private void launchZeroHour() {
        if (AssetVerifier.isManagedInstallVerified(this)) {
            AssetVerifier.wireManagedPaths(this);
        }
        AssetVerifier.ensureOptionsIni(this, BridgeVoiceService.isRunning() ? BridgeVoiceService.lastVirtualIp : null);
        if (getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE) {
            startGameActivityNow();
            return;
        }
        pendingLaunchAfterRotation = true;
        setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE);
        launchHandler.removeCallbacks(launchFallback);
        launchHandler.postDelayed(launchFallback, 600);
    }

    private void startGameActivityNow() {
        if (!pendingLaunchAfterRotation && getResources().getConfiguration().orientation != Configuration.ORIENTATION_LANDSCAPE) {
            return;
        }
        pendingLaunchAfterRotation = false;
        launchHandler.removeCallbacks(launchFallback);
        startActivity(new Intent(this, GeneralsZHActivity.class));
    }

    @Override public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (pendingLaunchAfterRotation && newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE) {
            startGameActivityNow();
        }
    }

    @Override protected void onResume() {
        super.onResume();
        if (!pendingLaunchAfterRotation) {
            setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
        }
        BridgeVoiceService.uiListener = this;
        onUpdate();
        AppSelfUpdater.checkAndPrompt(this, true);
    }

    @Override protected void onPause() {
        launchHandler.removeCallbacks(launchFallback);
        if (BridgeVoiceService.uiListener == this) BridgeVoiceService.uiListener = null;
        super.onPause();
    }

    @Override public void onUpdate() {
        runOnUiThread(() -> {
            int onSurface = UiKit.color(this, R.color.gzh_on_surface);
            int onVariant = UiKit.color(this, R.color.gzh_on_surface_variant);
            String rid = BridgeVoiceService.instance != null && BridgeVoiceService.instance.supabase != null
                ? BridgeVoiceService.instance.supabase.getRoomId() : null;
            statusText.setText("Supabase: " + BridgeVoiceService.lastStatus.toUpperCase()
                + (rid != null ? "  |  Room: " + rid + "  |  IP: " + BridgeVoiceService.lastVirtualIp : ""));
            if (micBtn != null) micBtn.setText(BridgeVoiceService.muted ? "Mic: MUTED" : "Mic: ON");

            roomsBox.removeAllViews();
            List<SupabaseRoomClient.RoomInfo> rooms = BridgeVoiceService.lastRooms;
            if (rooms == null || rooms.isEmpty()) {
                TextView empty = new TextView(this);
                empty.setText("No open rooms yet. Tap Create Room above.");
                empty.setTextColor(onVariant);
                empty.setPadding(0, UiKit.dp(this, 6), 0, UiKit.dp(this, 4));
                roomsBox.addView(empty);
            } else {
                for (SupabaseRoomClient.RoomInfo r : rooms) {
                    UiKit.button(roomsBox, UiKit.BTN_TONAL, 0,
                        r.roomName + " (" + r.hostName + ") " + r.playerCount + "/" + r.maxPlayers + " — JOIN",
                        () -> {
                            if (BridgeVoiceService.instance != null && BridgeVoiceService.instance.supabase != null) {
                                String nm = nameInput.getText().toString().trim();
                                if (nm.isEmpty()) nm = "Android";
                                String cur = BridgeVoiceService.instance.supabase.getRoomId();
                                if (cur != null && !cur.equals(r.roomId)) {
                                    BridgeVoiceService.instance.supabase.leaveRoom();
                                    BridgeVoiceService.instance.resetPeers();
                                } else if (cur == null) {
                                    BridgeVoiceService.instance.resetPeers();
                                }
                                BridgeVoiceService.instance.supabase.joinRoom(r.roomId, nm);
                            }
                        });
                }
            }

            peersBox.removeAllViews();
            List<SupabaseRoomClient.PeerInfo> peers = BridgeVoiceService.lastPeers;
            if (peers == null || peers.isEmpty()) {
                TextView empty = new TextView(this);
                empty.setText("Not in a room yet.");
                empty.setTextColor(onVariant);
                empty.setPadding(0, UiKit.dp(this, 6), 0, UiKit.dp(this, 4));
                peersBox.addView(empty);
            } else {
                for (SupabaseRoomClient.PeerInfo p : peers) {
                    boolean isP2P = BridgeVoiceService.instance != null
                        && BridgeVoiceService.instance.supabase != null
                        && !p.id.equals(BridgeVoiceService.instance.supabase.clientId)
                        && BridgeVoiceService.instance.isPeerP2P(p.id);
                    TextView tv = new TextView(this);
                    tv.setText("• " + p.name + " [" + p.platform + "] — " + p.virtualIp
                        + (p.isHost ? " [HOST]" : "")
                        + (isP2P ? " [P2P]" : ""));
                    tv.setTextColor(onSurface);
                    tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
                    tv.setPadding(0, UiKit.dp(this, 4), 0, UiKit.dp(this, 4));
                    peersBox.addView(tv);
                }
            }
        });
    }
}
