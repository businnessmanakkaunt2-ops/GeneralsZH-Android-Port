package com.generalsx.zerohour;

import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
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

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ThemeHelper.apply(this);

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, new String[]{ Manifest.permission.RECORD_AUDIO }, 2001);
        }

        Intent svc = new Intent(this, BridgeVoiceService.class);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(svc);
        else startService(svc);

        ScrollView scroll = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = Math.round(16 * getResources().getDisplayMetrics().density);
        root.setPadding(pad, pad, pad, pad);
        scroll.addView(root);

        TextView title = new TextView(this);
        title.setText("Supabase Rooms & Voice (PC + Android)");
        title.setTextSize(20);
        root.addView(title);

        statusText = new TextView(this);
        statusText.setText("Connecting to Supabase...");
        statusText.setPadding(0, pad / 2, 0, pad / 2);
        root.addView(statusText);

        nameInput = new EditText(this);
        nameInput.setHint("Callsign (e.g. General_RU)");
        nameInput.setText("Android_" + (int)(100 + Math.random() * 899));
        root.addView(nameInput);

        roomInput = new EditText(this);
        roomInput.setHint("New Room Name");
        root.addView(roomInput);

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        UiKit.button(btnRow, UiKit.BTN_PRIMARY, 0, "Create Room", () -> {
            if (BridgeVoiceService.instance != null && BridgeVoiceService.instance.supabase != null) {
                String nm = nameInput.getText().toString().trim();
                String rm = roomInput.getText().toString().trim();
                if (nm.isEmpty()) nm = "Android";
                if (rm.isEmpty()) rm = nm + "'s Room";
                BridgeVoiceService.instance.supabase.createRoom(rm, nm);
            }
        });
        micBtn = (TextView) UiKit.button(btnRow, UiKit.BTN_TONAL, 0, "Mic: ON", () -> {
            if (BridgeVoiceService.instance != null) {
                BridgeVoiceService.instance.setMuted(!BridgeVoiceService.muted);
            }
        });
        root.addView(btnRow);

        UiKit.button(root, UiKit.BTN_PRIMARY, 0, "Launch Zero Hour (Open Multiplayer -> Network)", () -> {
            startActivity(new Intent(this, GeneralsZHActivity.class));
        });

        TextView rHead = new TextView(this);
        rHead.setText("\nOpen Rooms Worldwide:");
        rHead.setTextSize(16);
        root.addView(rHead);
        roomsBox = new LinearLayout(this);
        roomsBox.setOrientation(LinearLayout.VERTICAL);
        root.addView(roomsBox);

        TextView pHead = new TextView(this);
        pHead.setText("\nCurrent Room Players:");
        pHead.setTextSize(16);
        root.addView(pHead);
        peersBox = new LinearLayout(this);
        peersBox.setOrientation(LinearLayout.VERTICAL);
        root.addView(peersBox);

        UiKit.button(root, UiKit.BTN_TONAL, 0, "Check App Update (Обновление)", () ->
            AppSelfUpdater.checkAndPrompt(this, false));

        UiKit.button(root, UiKit.BTN_TONAL, 0, "Engine & Graphics Settings", () -> {
            Intent i = new Intent(this, SetupActivity.class);
            i.putExtra("stay_in_setup", true);
            startActivity(i);
        });

        UiKit.button(root, UiKit.BTN_TONAL, 0, "Leave Room & Stop Voice", () -> {
            stopService(new Intent(this, BridgeVoiceService.class));
            finish();
        });

        setContentView(scroll);
    }

    @Override protected void onResume() {
        super.onResume();
        BridgeVoiceService.uiListener = this;
        onUpdate();
        AppSelfUpdater.checkAndPrompt(this, true);
    }

    @Override protected void onPause() {
        if (BridgeVoiceService.uiListener == this) BridgeVoiceService.uiListener = null;
        super.onPause();
    }

    @Override public void onUpdate() {
        runOnUiThread(() -> {
            String rid = BridgeVoiceService.instance != null && BridgeVoiceService.instance.supabase != null
                ? BridgeVoiceService.instance.supabase.getRoomId() : null;
            statusText.setText("Status: " + BridgeVoiceService.lastStatus.toUpperCase()
                + (rid != null ? " | Room: " + rid + " | Virtual IP: " + BridgeVoiceService.lastVirtualIp : ""));
            if (micBtn != null) micBtn.setText(BridgeVoiceService.muted ? "Mic: MUTED" : "Mic: ON");

            roomsBox.removeAllViews();
            List<SupabaseRoomClient.RoomInfo> rooms = BridgeVoiceService.lastRooms;
            if (rooms == null || rooms.isEmpty()) {
                TextView empty = new TextView(this);
                empty.setText("No open rooms yet.");
                roomsBox.addView(empty);
            } else {
                for (SupabaseRoomClient.RoomInfo r : rooms) {
                    UiKit.button(roomsBox, UiKit.BTN_TONAL, 0,
                        r.roomName + " (" + r.hostName + ") " + r.playerCount + "/" + r.maxPlayers + " — JOIN",
                        () -> {
                            if (BridgeVoiceService.instance != null && BridgeVoiceService.instance.supabase != null) {
                                String nm = nameInput.getText().toString().trim();
                                if (nm.isEmpty()) nm = "Android";
                                BridgeVoiceService.instance.supabase.joinRoom(r.roomId, nm);
                            }
                        });
                }
            }

            peersBox.removeAllViews();
            List<SupabaseRoomClient.PeerInfo> peers = BridgeVoiceService.lastPeers;
            if (peers != null) {
                for (SupabaseRoomClient.PeerInfo p : peers) {
                    TextView tv = new TextView(this);
                    tv.setText("• " + p.name + " [" + p.platform + "] — " + p.virtualIp + (p.isHost ? " (HOST)" : ""));
                    peersBox.addView(tv);
                }
            }
        });
    }
}
