package com.generalsx.zerohour;

import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;

public class SupabaseRoomClient {
    private static final String TAG = "SupabaseRoomClient";
    public static final String SUPABASE_WS =
        "wss://hlgahtgylupdxocvfrez.supabase.co/realtime/v1/websocket" +
        "?apikey=eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJpc3MiOiJzdXBhYmFzZSIsInJlZiI6ImhsZ2FodGd5bHVwZHhvY3ZmcmV6Iiwicm9sZSI6ImFub24iLCJpYXQiOjE3OTg0NTk3MjYsImV4cCI6MjExNDAzNTcyNn0.CImg4372fbhSZWoslmhYjbS9IJfBZApA174r0B0EVrs&vsn=1.0.0";

    public static class RoomInfo {
        public String roomId, roomName, hostName;
        public int playerCount, maxPlayers;
        public long createdAt;
    }

    public static class PeerInfo {
        public String id, name, platform, virtualIp;
        public int slot;
        public boolean isHost;
        public long joinedAt;
    }

    public interface Listener {
        void onStatus(String status);
        void onRooms(List<RoomInfo> rooms);
        void onRoomPeers(List<PeerInfo> peers, PeerInfo self);
        void onRtcSignal(String fromId, JSONObject payload);
        void onUdpRelay(String fromId, String srcIp, int srcPort, int destPort, String b64);
    }

    private final OkHttpClient http = new OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final AtomicInteger refSeq = new AtomicInteger(1);

    public final String clientId = "a_" + UUID.randomUUID().toString().substring(0, 8);
    private WebSocket ws;
    private Listener listener;
    private boolean lobbyJoined = false;
    private volatile boolean closedByUser = false;
    private String lobbyJoinRef = null;
    private String roomJoinRef = null;
    private int lastTrackedCount = 0;
    private String roomId = null;
    private boolean isHost = false;
    private String myName = "Android";
    private long myJoinedAt = 0;
    private JSONObject myLobbyMeta = null;
    private final List<PeerInfo> lastPeers = new ArrayList<>();
    private final Runnable heartbeat = new Runnable() {
        @Override public void run() {
            if (ws != null) {
                sendRaw("phoenix", "heartbeat", new JSONObject());
                mainHandler.postDelayed(this, 25000);
            }
        }
    };

    public void setListener(Listener l) { this.listener = l; }
    public String getRoomId() { return roomId; }
    public boolean isHost() { return isHost; }

    public synchronized void connect() {
        if (ws != null) return;
        closedByUser = false;
        notifyStatus("connecting");
        Request req = new Request.Builder().url(SUPABASE_WS).build();
        ws = http.newWebSocket(req, new WebSocketListener() {
            @Override public void onOpen(WebSocket webSocket, Response response) {
                Log.i(TAG, "WebSocket connected");
                notifyStatus("online");
                mainHandler.removeCallbacks(heartbeat);
                mainHandler.postDelayed(heartbeat, 25000);
                joinLobby();
                if (roomId != null) joinRoomChannel(roomId);
            }

            @Override public void onMessage(WebSocket webSocket, String text) {
                handleMessage(text);
            }

            @Override public void onFailure(WebSocket webSocket, Throwable t, Response response) {
                Log.w(TAG, "WebSocket failure", t);
                ws = null;
                mainHandler.removeCallbacks(heartbeat);
                if (!closedByUser) {
                    notifyStatus("reconnecting");
                    mainHandler.postDelayed(() -> connect(), 3000);
                } else {
                    notifyStatus("error");
                }
            }

            @Override public void onClosed(WebSocket webSocket, int code, String reason) {
                ws = null;
                mainHandler.removeCallbacks(heartbeat);
                if (!closedByUser) {
                    notifyStatus("reconnecting");
                    mainHandler.postDelayed(() -> connect(), 3000);
                } else {
                    notifyStatus("offline");
                }
            }
        });
    }

    public synchronized void disconnect() {
        closedByUser = true;
        mainHandler.removeCallbacksAndMessages(null);
        roomId = null;
        lobbyJoined = false;
        if (ws != null) {
            try { ws.close(1000, "bye"); } catch (Exception ignored) {}
            ws = null;
        }
    }

    public void joinLobby() {
        if (ws == null) return;
        try {
            JSONObject cfg = new JSONObject()
                .put("presence", new JSONObject().put("key", clientId).put("enabled", true))
                .put("broadcast", new JSONObject().put("self", false).put("ack", false));
            lobbyJoinRef = sendRaw("realtime:generals:lobby", "phx_join", new JSONObject().put("config", cfg));
            lobbyJoined = true;
        } catch (Exception e) { Log.e(TAG, "joinLobby", e); }
    }

    public void createRoom(String roomName, String hostName) {
        if (roomId != null) leaveRoom();
        this.myName = hostName;
        this.roomId = "rm_" + UUID.randomUUID().toString().substring(0, 8);
        this.isHost = true;
        this.myJoinedAt = System.currentTimeMillis();
        this.lastTrackedCount = 1;
        try {
            myLobbyMeta = new JSONObject()
                .put("kind", "room")
                .put("roomId", roomId)
                .put("roomName", roomName)
                .put("hostName", hostName)
                .put("playerCount", 1)
                .put("maxPlayers", 8)
                .put("createdAt", myJoinedAt);
            joinRoomChannel(roomId);
            trackLobbyMeta();
        } catch (Exception e) { Log.e(TAG, "createRoom", e); }
    }

    public void joinRoom(String targetRoomId, String playerName) {
        if (targetRoomId == null || targetRoomId.isEmpty() || targetRoomId.equals(roomId)) return;
        if (roomId != null) leaveRoom();
        this.myName = playerName;
        this.roomId = targetRoomId;
        this.isHost = false;
        this.myJoinedAt = System.currentTimeMillis();
        this.lastTrackedCount = 0;
        joinRoomChannel(targetRoomId);
    }

    public void leaveRoom() {
        if (roomId != null && ws != null) {
            sendRaw("realtime:generals:room:" + roomId, "phx_leave", new JSONObject());
            if (isHost && lobbyJoined) {
                try {
                    sendRaw("realtime:generals:lobby", "presence",
                        new JSONObject().put("type", "presence").put("event", "untrack"));
                } catch (Exception ignored) {}
            }
        }
        roomId = null;
        isHost = false;
        myLobbyMeta = null;
        roomJoinRef = null;
        lastTrackedCount = 0;
        try {
            Iterator<String> it = roomState.keys();
            List<String> keys = new ArrayList<>();
            while (it.hasNext()) keys.add(it.next());
            for (String k : keys) roomState.remove(k);
        } catch (Exception ignored) {}
        synchronized (lastPeers) { lastPeers.clear(); }
        if (listener != null) mainHandler.post(() -> listener.onRoomPeers(new ArrayList<>(), null));
    }

    private void joinRoomChannel(String rid) {
        if (ws == null) return;
        try {
            JSONObject cfg = new JSONObject()
                .put("presence", new JSONObject().put("key", clientId).put("enabled", true))
                .put("broadcast", new JSONObject().put("self", false).put("ack", false));
            roomJoinRef = sendRaw("realtime:generals:room:" + rid, "phx_join", new JSONObject().put("config", cfg));
        } catch (Exception e) { Log.e(TAG, "joinRoomChannel", e); }
    }

    private void trackRoomSelf(String rid) {
        if (ws == null || !rid.equals(roomId)) return;
        try {
            JSONObject me = new JSONObject()
                .put("id", clientId)
                .put("name", myName)
                .put("platform", "Android")
                .put("isHost", isHost)
                .put("joinedAt", myJoinedAt);
            sendRaw("realtime:generals:room:" + rid, "presence",
                new JSONObject().put("type", "presence").put("event", "track").put("payload", me));
        } catch (Exception e) { Log.e(TAG, "trackRoomSelf", e); }
    }

    private void trackLobbyMeta() {
        if (!isHost || myLobbyMeta == null || ws == null) return;
        try {
            sendRaw("realtime:generals:lobby", "presence",
                new JSONObject().put("type", "presence").put("event", "track").put("payload", myLobbyMeta));
        } catch (Exception ignored) {}
    }

    public void sendRtc(String toId, JSONObject data) {
        if (roomId == null || ws == null) return;
        try {
            data.put("from", clientId).put("to", toId);
            sendRaw("realtime:generals:room:" + roomId, "broadcast",
                new JSONObject().put("type", "broadcast").put("event", "rtc").put("payload", data));
        } catch (Exception ignored) {}
    }

    public void sendUdpRelay(String toId, String srcIp, int srcPort, int destPort, String b64) {
        if (roomId == null || ws == null) return;
        try {
            JSONObject p = new JSONObject()
                .put("from", clientId)
                .put("to", toId == null ? "" : toId)
                .put("srcIp", srcIp)
                .put("srcPort", srcPort)
                .put("destPort", destPort)
                .put("b64", b64);
            sendRaw("realtime:generals:room:" + roomId, "broadcast",
                new JSONObject().put("type", "broadcast").put("event", "udp_relay").put("payload", p));
        } catch (Exception ignored) {}
    }

    private String sendRaw(String topic, String event, JSONObject payload) {
        WebSocket w = this.ws;
        if (w == null) return null;
        try {
            String ref = String.valueOf(refSeq.getAndIncrement());
            JSONObject msg = new JSONObject()
                .put("topic", topic)
                .put("event", event)
                .put("payload", payload)
                .put("ref", ref);
            w.send(msg.toString());
            return ref;
        } catch (Exception e) {
            Log.w(TAG, "sendRaw err", e);
            return null;
        }
    }

    private final JSONObject lobbyState = new JSONObject();
    private final JSONObject roomState = new JSONObject();

    private void handleMessage(String raw) {
        try {
            JSONObject msg = new JSONObject(raw);
            String topic = msg.optString("topic");
            String event = msg.optString("event");
            String ref = msg.optString("ref");
            JSONObject payload = msg.optJSONObject("payload");
            if (payload == null) return;

            if ("realtime:generals:lobby".equals(topic)) {
                if ("phx_reply".equals(event)) {
                    if ("ok".equals(payload.optString("status"))
                            && !ref.isEmpty() && ref.equals(lobbyJoinRef)
                            && isHost && myLobbyMeta != null) {
                        trackLobbyMeta();
                    }
                } else if ("presence_state".equals(event)) {
                    replaceKeys(lobbyState, payload);
                    emitLobby();
                } else if ("presence_diff".equals(event)) {
                    applyDiff(lobbyState, payload);
                    emitLobby();
                }
            } else if (roomId != null && ("realtime:generals:room:" + roomId).equals(topic)) {
                if ("phx_reply".equals(event)) {
                    if ("ok".equals(payload.optString("status"))
                            && !ref.isEmpty() && ref.equals(roomJoinRef)) {
                        trackRoomSelf(roomId);
                    }
                } else if ("presence_state".equals(event)) {
                    replaceKeys(roomState, payload);
                    emitRoomPeers();
                } else if ("presence_diff".equals(event)) {
                    applyDiff(roomState, payload);
                    emitRoomPeers();
                } else if ("broadcast".equals(event)) {
                    String be = payload.optString("event");
                    JSONObject bp = payload.optJSONObject("payload");
                    if (bp == null) return;
                    String from = bp.optString("from");
                    String to = bp.optString("to");
                    if (clientId.equals(from)) return;
                    if (!to.isEmpty() && !clientId.equals(to)) return;
                    if ("rtc".equals(be)) {
                        if (listener != null) listener.onRtcSignal(from, bp);
                    } else if ("udp_relay".equals(be)) {
                        if (listener != null) listener.onUdpRelay(
                            from, bp.optString("srcIp"), bp.optInt("srcPort"),
                            bp.optInt("destPort"), bp.optString("b64"));
                    }
                }
            }
        } catch (Exception e) { Log.w(TAG, "handleMessage err", e); }
    }

    private void replaceKeys(JSONObject target, JSONObject src) throws Exception {
        Iterator<String> it = target.keys();
        List<String> keys = new ArrayList<>();
        while (it.hasNext()) keys.add(it.next());
        for (String k : keys) target.remove(k);
        Iterator<String> it2 = src.keys();
        while (it2.hasNext()) {
            String k = it2.next();
            target.put(k, src.get(k));
        }
    }

    private void applyDiff(JSONObject target, JSONObject diff) throws Exception {
        JSONObject leaves = diff.optJSONObject("leaves");
        if (leaves != null) {
            Iterator<String> it = leaves.keys();
            while (it.hasNext()) target.remove(it.next());
        }
        JSONObject joins = diff.optJSONObject("joins");
        if (joins != null) {
            Iterator<String> it = joins.keys();
            while (it.hasNext()) {
                String k = it.next();
                target.put(k, joins.get(k));
            }
        }
    }

    private void emitLobby() {
        List<RoomInfo> list = new ArrayList<>();
        Iterator<String> it = lobbyState.keys();
        while (it.hasNext()) {
            JSONObject entry = lobbyState.optJSONObject(it.next());
            JSONArray metas = entry != null ? entry.optJSONArray("metas") : null;
            if (metas == null || metas.length() == 0) continue;
            JSONObject m = metas.optJSONObject(0);
            if (m != null && "room".equals(m.optString("kind"))) {
                RoomInfo ri = new RoomInfo();
                ri.roomId = m.optString("roomId");
                ri.roomName = m.optString("roomName", "Room");
                ri.hostName = m.optString("hostName", "Host");
                ri.playerCount = m.optInt("playerCount", 1);
                ri.maxPlayers = m.optInt("maxPlayers", 8);
                ri.createdAt = m.optLong("createdAt", 0);
                list.add(ri);
            }
        }
        Collections.sort(list, (a, b) -> Long.compare(b.createdAt, a.createdAt));
        if (listener != null) mainHandler.post(() -> listener.onRooms(list));
    }

    private void emitRoomPeers() {
        List<PeerInfo> peers = new ArrayList<>();
        Iterator<String> it = roomState.keys();
        while (it.hasNext()) {
            JSONObject entry = roomState.optJSONObject(it.next());
            JSONArray metas = entry != null ? entry.optJSONArray("metas") : null;
            if (metas == null || metas.length() == 0) continue;
            JSONObject m = metas.optJSONObject(0);
            if (m == null) continue;
            PeerInfo pi = new PeerInfo();
            pi.id = m.optString("id");
            pi.name = m.optString("name", "Player");
            pi.platform = m.optString("platform", "PC");
            pi.isHost = m.optBoolean("isHost", false);
            pi.joinedAt = m.optLong("joinedAt", 0);
            peers.add(pi);
        }
        Collections.sort(peers, Comparator
            .comparing((PeerInfo p) -> !p.isHost)
            .thenComparingLong(p -> p.joinedAt)
            .thenComparing(p -> p.id));
        PeerInfo self = null;
        for (int i = 0; i < peers.size(); i++) {
            PeerInfo p = peers.get(i);
            p.slot = Math.min(254, i + 1);
            p.virtualIp = "10.99.0." + p.slot;
            if (clientId.equals(p.id)) self = p;
        }
        synchronized (lastPeers) { lastPeers.clear(); lastPeers.addAll(peers); }
        if (isHost && myLobbyMeta != null && peers.size() >= 1 && peers.size() != lastTrackedCount) {
            try {
                lastTrackedCount = peers.size();
                myLobbyMeta.put("playerCount", peers.size());
                trackLobbyMeta();
            } catch (Exception ignored) {}
        }
        PeerInfo fSelf = self;
        if (listener != null) mainHandler.post(() -> listener.onRoomPeers(new ArrayList<>(peers), fSelf));
    }

    private void notifyStatus(String st) {
        if (listener != null) mainHandler.post(() -> listener.onStatus(st));
    }
}
