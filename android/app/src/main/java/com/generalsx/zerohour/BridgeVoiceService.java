package com.generalsx.zerohour;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.util.Base64;
import android.util.Log;

import androidx.core.app.NotificationCompat;

import org.json.JSONObject;
import org.webrtc.AudioSource;
import org.webrtc.AudioTrack;
import org.webrtc.DataChannel;
import org.webrtc.IceCandidate;
import org.webrtc.MediaConstraints;
import org.webrtc.MediaStream;
import org.webrtc.PeerConnection;
import org.webrtc.PeerConnectionFactory;
import org.webrtc.RtpReceiver;
import org.webrtc.SdpObserver;
import org.webrtc.SessionDescription;
import org.webrtc.audio.JavaAudioDeviceModule;

import java.io.File;
import java.io.FileWriter;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public class BridgeVoiceService extends Service {
    private static final String TAG = "BridgeVoiceService";
    private static final String CH_ID = "gzh_bridge_voice";
    public static final int BRIDGE_PORT = 18086;

    public static BridgeVoiceService instance;
    public static volatile boolean muted = false;
    public static volatile String lastVirtualIp = "10.99.0.1";
    public static volatile String lastStatus = "idle";
    public static volatile List<SupabaseRoomClient.RoomInfo> lastRooms = new ArrayList<>();
    public static volatile List<SupabaseRoomClient.PeerInfo> lastPeers = new ArrayList<>();

    public interface UiListener {
        void onUpdate();
    }
    public static UiListener uiListener;

    public static boolean isRunning() { return instance != null; }

    public SupabaseRoomClient supabase;
    private PeerConnectionFactory pcFactory;
    private AudioSource audioSource;
    private AudioTrack localAudioTrack;
    private final Map<String, PeerConnection> peers = new ConcurrentHashMap<>();
    private final Map<String, DataChannel> dataChannels = new ConcurrentHashMap<>();
    private final Map<String, String> peerVirtIps = new ConcurrentHashMap<>();
    private final Map<String, List<IceCandidate>> pendingIce = new ConcurrentHashMap<>();
    private final java.util.Set<String> remoteDescSet = java.util.Collections.newSetFromMap(new ConcurrentHashMap<>());
    private final Map<Integer, InetSocketAddress> localPortMap = new ConcurrentHashMap<>();

    private DatagramSocket muxSock;
    private Thread muxThread;
    private volatile boolean running = false;
    private String myVirtualIp = "10.99.0.1";

    @Override public void onCreate() {
        super.onCreate();
        instance = this;
        startAsForeground();
        initWebRtc();
        initSupabase();
        startMuxSocket();
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override public void onDestroy() {
        running = false;
        deleteBridgeConfig();
        if (muxSock != null) muxSock.close();
        if (supabase != null) {
            supabase.leaveRoom();
            supabase.disconnect();
        }
        for (PeerConnection pc : peers.values()) {
            try { pc.close(); } catch (Exception ignored) {}
        }
        peers.clear();
        dataChannels.clear();
        if (localAudioTrack != null) localAudioTrack.dispose();
        if (audioSource != null) audioSource.dispose();
        if (pcFactory != null) pcFactory.dispose();
        instance = null;
        notifyUi();
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    private void startAsForeground() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(CH_ID, "Generals Online Bridge & Voice", NotificationManager.IMPORTANCE_LOW);
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.createNotificationChannel(ch);
        }
        Notification notif = new NotificationCompat.Builder(this, CH_ID)
            .setContentTitle("Generals Online Bridge")
            .setContentText("Virtual LAN & Voice Chat active")
            .setSmallIcon(android.R.drawable.stat_sys_headset)
            .setOngoing(true)
            .build();
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(4201, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
        } else {
            startForeground(4201, notif);
        }
    }

    private void initWebRtc() {
        PeerConnectionFactory.InitializationOptions initOpts =
            PeerConnectionFactory.InitializationOptions.builder(getApplicationContext())
                .createInitializationOptions();
        PeerConnectionFactory.initialize(initOpts);
        JavaAudioDeviceModule adm = JavaAudioDeviceModule.builder(getApplicationContext())
            .setUseHardwareAcousticEchoCanceler(true)
            .setUseHardwareNoiseSuppressor(true)
            .createAudioDeviceModule();
        pcFactory = PeerConnectionFactory.builder()
            .setAudioDeviceModule(adm)
            .createPeerConnectionFactory();
        adm.release();

        MediaConstraints ac = new MediaConstraints();
        ac.mandatory.add(new MediaConstraints.KeyValuePair("googEchoCancellation", "true"));
        ac.mandatory.add(new MediaConstraints.KeyValuePair("googNoiseSuppression", "true"));
        ac.mandatory.add(new MediaConstraints.KeyValuePair("googAutoGainControl", "true"));
        audioSource = pcFactory.createAudioSource(ac);
        localAudioTrack = pcFactory.createAudioTrack("gzh_mic", audioSource);
        localAudioTrack.setEnabled(!muted);
    }

    private void initSupabase() {
        supabase = new SupabaseRoomClient();
        supabase.setListener(new SupabaseRoomClient.Listener() {
            @Override public void onStatus(String status) {
                lastStatus = status;
                notifyUi();
            }

            @Override public void onRooms(List<SupabaseRoomClient.RoomInfo> rooms) {
                lastRooms = rooms;
                notifyUi();
            }

            @Override public void onRoomPeers(List<SupabaseRoomClient.PeerInfo> list, SupabaseRoomClient.PeerInfo self) {
                lastPeers = list;
                if (self != null && self.virtualIp != null) {
                    myVirtualIp = self.virtualIp;
                    lastVirtualIp = self.virtualIp;
                    writeBridgeConfig(self.virtualIp);
                }
                syncPeers(list);
                notifyUi();
            }

            @Override public void onRtcSignal(String fromId, JSONObject payload) {
                handleRtcSignal(fromId, payload);
            }

            @Override public void onUdpRelay(String fromId, String srcIp, int srcPort, int destPort, String b64) {
                try {
                    byte[] raw = Base64.decode(b64, Base64.NO_WRAP);
                    deliverToEngine(ipToInt(srcIp), srcPort, destPort, raw);
                } catch (Exception ignored) {}
            }
        });
        supabase.connect();
    }

    public void setMuted(boolean m) {
        muted = m;
        if (localAudioTrack != null) localAudioTrack.setEnabled(!m);
        notifyUi();
    }

    public void writeBridgeConfig(String virtualIp) {
        try {
            File f = new File(getFilesDir(), "generals_bridge.cfg");
            try (FileWriter w = new FileWriter(f, false)) {
                w.write("virtual_ip=" + virtualIp + "\n");
                w.write("bridge_port=" + BRIDGE_PORT + "\n");
            }
            Log.i(TAG, "Wrote generals_bridge.cfg -> " + virtualIp);
        } catch (Exception e) { Log.e(TAG, "writeBridgeConfig", e); }
    }

    public synchronized void resetPeers() {
        for (PeerConnection pc : peers.values()) {
            try { pc.close(); } catch (Exception ignored) {}
        }
        peers.clear();
        dataChannels.clear();
        peerVirtIps.clear();
        pendingIce.clear();
        remoteDescSet.clear();
        lastPeers = new ArrayList<>();
        notifyUi();
    }

    public boolean isPeerP2P(String peerId) {
        if (peerId == null) return false;
        DataChannel dc = dataChannels.get(peerId);
        return dc != null && dc.state() == DataChannel.State.OPEN;
    }

    public void deleteBridgeConfig() {
        try {
            File f = new File(getFilesDir(), "generals_bridge.cfg");
            if (f.exists()) f.delete();
        } catch (Exception ignored) {}
    }

    private void syncPeers(List<SupabaseRoomClient.PeerInfo> list) {
        java.util.Set<String> present = new java.util.HashSet<>();
        for (SupabaseRoomClient.PeerInfo p : list) {
            if (p.id == null || p.id.equals(supabase.clientId)) continue;
            present.add(p.id);
            peerVirtIps.put(p.id, p.virtualIp);
            if (!peers.containsKey(p.id)) {
                boolean initiator = supabase.clientId.compareTo(p.id) > 0;
                createPeerConnection(p.id, initiator);
            }
        }
        for (String id : new ArrayList<>(peers.keySet())) {
            if (!present.contains(id)) {
                PeerConnection pc = peers.remove(id);
                if (pc != null) try { pc.close(); } catch (Exception ignored) {}
                dataChannels.remove(id);
                peerVirtIps.remove(id);
                pendingIce.remove(id);
                remoteDescSet.remove(id);
            }
        }
    }

    private PeerConnection createPeerConnection(String peerId, boolean initiator) {
        PeerConnection existing = peers.get(peerId);
        if (existing != null) return existing;

        List<PeerConnection.IceServer> ice = new ArrayList<>();
        ice.add(PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer());
        ice.add(PeerConnection.IceServer.builder("stun:stun1.l.google.com:19302").createIceServer());
        PeerConnection.RTCConfiguration cfg = new PeerConnection.RTCConfiguration(ice);

        PeerConnection pc = pcFactory.createPeerConnection(cfg, new PeerConnection.Observer() {
            @Override public void onSignalingChange(PeerConnection.SignalingState s) {}
            @Override public void onIceConnectionChange(PeerConnection.IceConnectionState s) {}
            @Override public void onIceConnectionReceivingChange(boolean b) {}
            @Override public void onIceGatheringChange(PeerConnection.IceGatheringState s) {}
            @Override public void onIceCandidate(IceCandidate c) {
                try {
                    supabase.sendRtc(peerId, new JSONObject()
                        .put("kind", "ice")
                        .put("candidate", new JSONObject()
                            .put("candidate", c.sdp)
                            .put("sdpMid", c.sdpMid)
                            .put("sdpMLineIndex", c.sdpMLineIndex)));
                } catch (Exception ignored) {}
            }
            @Override public void onIceCandidatesRemoved(IceCandidate[] cs) {}
            @Override public void onAddStream(MediaStream ms) {}
            @Override public void onRemoveStream(MediaStream ms) {}
            @Override public void onDataChannel(DataChannel dc) { attachDataChannel(peerId, dc); }
            @Override public void onRenegotiationNeeded() {}
            @Override public void onAddTrack(RtpReceiver r, MediaStream[] ms) {}
        });
        if (pc == null) return null;
        peers.put(peerId, pc);

        if (localAudioTrack != null) {
            pc.addTrack(localAudioTrack, Collections.singletonList("gzh_voice"));
        }

        if (initiator) {
            DataChannel.Init dcInit = new DataChannel.Init();
            dcInit.ordered = false;
            dcInit.maxRetransmits = 0;
            DataChannel dc = pc.createDataChannel("zh-lan", dcInit);
            attachDataChannel(peerId, dc);

            pc.createOffer(new SimpleSdpObserver() {
                @Override public void onCreateSuccess(SessionDescription sdp) {
                    pc.setLocalDescription(new SimpleSdpObserver(), sdp);
                    try {
                        supabase.sendRtc(peerId, new JSONObject().put("kind", "offer").put("sdp", sdp.description));
                    } catch (Exception ignored) {}
                }
            }, new MediaConstraints());
        }
        return pc;
    }

    private void attachDataChannel(String peerId, DataChannel dc) {
        dataChannels.put(peerId, dc);
        dc.registerObserver(new DataChannel.Observer() {
            @Override public void onBufferedAmountChange(long l) {}
            @Override public void onStateChange() {}
            @Override public void onMessage(DataChannel.Buffer buf) {
                try {
                    ByteBuffer bb = buf.data;
                    byte[] arr = new byte[bb.remaining()];
                    bb.get(arr);
                    if (arr.length >= 12 && arr[0]=='G' && arr[1]=='Z' && arr[2]=='P' && arr[3]=='K') {
                        int srcIp = ((arr[4]&0xFF)<<24)|((arr[5]&0xFF)<<16)|((arr[6]&0xFF)<<8)|(arr[7]&0xFF);
                        int srcPort = ((arr[8]&0xFF)<<8)|(arr[9]&0xFF);
                        int destPort = ((arr[10]&0xFF)<<8)|(arr[11]&0xFF);
                        byte[] pay = new byte[arr.length - 12];
                        System.arraycopy(arr, 12, pay, 0, pay.length);
                        deliverToEngine(srcIp, srcPort, destPort, pay);
                    }
                } catch (Exception ignored) {}
            }
        });
    }

    private void flushPendingIce(String peerId, PeerConnection pc) {
        remoteDescSet.add(peerId);
        List<IceCandidate> queued = pendingIce.remove(peerId);
        if (queued != null) {
            for (IceCandidate c : queued) {
                try { pc.addIceCandidate(c); } catch (Exception ignored) {}
            }
        }
    }

    private void handleRtcSignal(String fromId, JSONObject p) {
        String kind = p.optString("kind");
        PeerConnection pc = createPeerConnection(fromId, false);
        if (pc == null) return;
        if ("offer".equals(kind)) {
            SessionDescription sd = new SessionDescription(SessionDescription.Type.OFFER, p.optString("sdp"));
            pc.setRemoteDescription(new SimpleSdpObserver() {
                @Override public void onSetSuccess() {
                    flushPendingIce(fromId, pc);
                    pc.createAnswer(new SimpleSdpObserver() {
                        @Override public void onCreateSuccess(SessionDescription ans) {
                            pc.setLocalDescription(new SimpleSdpObserver(), ans);
                            try {
                                supabase.sendRtc(fromId, new JSONObject().put("kind", "answer").put("sdp", ans.description));
                            } catch (Exception ignored) {}
                        }
                    }, new MediaConstraints());
                }
            }, sd);
        } else if ("answer".equals(kind)) {
            SessionDescription sd = new SessionDescription(SessionDescription.Type.ANSWER, p.optString("sdp"));
            pc.setRemoteDescription(new SimpleSdpObserver() {
                @Override public void onSetSuccess() {
                    flushPendingIce(fromId, pc);
                }
            }, sd);
        } else if ("ice".equals(kind)) {
            JSONObject c = p.optJSONObject("candidate");
            if (c != null) {
                IceCandidate cand = new IceCandidate(c.optString("sdpMid"), c.optInt("sdpMLineIndex"), c.optString("candidate"));
                if (remoteDescSet.contains(fromId)) {
                    pc.addIceCandidate(cand);
                } else {
                    pendingIce.computeIfAbsent(fromId, k -> java.util.Collections.synchronizedList(new ArrayList<>())).add(cand);
                }
            }
        }
    }

    private void startMuxSocket() {
        running = true;
        muxThread = new Thread(() -> {
            try {
                muxSock = new DatagramSocket(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), BRIDGE_PORT));
                byte[] buf = new byte[2048];
                while (running) {
                    DatagramPacket dp = new DatagramPacket(buf, buf.length);
                    muxSock.receive(dp);
                    int len = dp.getLength();
                    if (len >= 10 && buf[0]=='G' && buf[1]=='Z' && buf[2]=='R' && buf[3]=='G') {
                        int port = ((buf[8]&0xFF)<<8)|(buf[9]&0xFF);
                        localPortMap.put(port, new InetSocketAddress(dp.getAddress(), dp.getPort()));
                        Log.i(TAG, "Registered engine socket port=" + port + " -> " + dp.getPort());
                    } else if (len >= 12 && buf[0]=='G' && buf[1]=='Z' && buf[2]=='P' && buf[3]=='K') {
                        int srcPort = ((buf[4]&0xFF)<<8)|(buf[5]&0xFF);
                        int destIp = ((buf[6]&0xFF)<<24)|((buf[7]&0xFF)<<16)|((buf[8]&0xFF)<<8)|(buf[9]&0xFF);
                        int destPort = ((buf[10]&0xFF)<<8)|(buf[11]&0xFF);
                        byte[] pay = new byte[len - 12];
                        System.arraycopy(buf, 12, pay, 0, pay.length);
                        localPortMap.put(srcPort, new InetSocketAddress(dp.getAddress(), dp.getPort()));
                        forwardToPeers(srcPort, destIp, destPort, pay);
                    }
                }
            } catch (Exception e) {
                if (running) Log.e(TAG, "mux loop err", e);
            }
        }, "GZH-UDP-Mux");
        muxThread.start();
    }

    private void forwardToPeers(int srcPort, int destIp, int destPort, byte[] pay) {
        String destStr = intToIp(destIp);
        boolean isBroadcast = (destIp == -1) || destStr.endsWith(".255");
        int myIpInt = ipToInt(myVirtualIp);
        if (!isBroadcast && destIp == myIpInt) {
            deliverToEngine(myIpInt, srcPort, destPort, pay);
            return;
        }

        byte[] wire = new byte[12 + pay.length];
        wire[0]='G'; wire[1]='Z'; wire[2]='P'; wire[3]='K';
        wire[4]=(byte)((myIpInt>>24)&0xFF); wire[5]=(byte)((myIpInt>>16)&0xFF);
        wire[6]=(byte)((myIpInt>>8)&0xFF);  wire[7]=(byte)(myIpInt&0xFF);
        wire[8]=(byte)((srcPort>>8)&0xFF);  wire[9]=(byte)(srcPort&0xFF);
        wire[10]=(byte)((destPort>>8)&0xFF); wire[11]=(byte)(destPort&0xFF);
        System.arraycopy(pay, 0, wire, 12, pay.length);

        String b64 = null;
        boolean bcastRelayed = false;
        for (Map.Entry<String, String> entry : peerVirtIps.entrySet()) {
            String pid = entry.getKey();
            String pip = entry.getValue();
            if (!isBroadcast && !destStr.equals(pip)) continue;
            DataChannel dc = dataChannels.get(pid);
            if (dc != null && dc.state() == DataChannel.State.OPEN) {
                dc.send(new DataChannel.Buffer(ByteBuffer.wrap(wire), true));
            } else if (supabase != null) {
                if (isBroadcast) {
                    if (bcastRelayed) continue;
                    bcastRelayed = true;
                }
                if (b64 == null) b64 = Base64.encodeToString(pay, Base64.NO_WRAP);
                supabase.sendUdpRelay(isBroadcast ? "" : pid, myVirtualIp, srcPort, destPort, b64);
            }
        }
    }

    private void deliverToEngine(int srcIp, int srcPort, int destPort, byte[] pay) {
        InetSocketAddress dst = localPortMap.get(destPort);
        if (dst == null || muxSock == null || pay.length > 1900) return;
        try {
            byte[] out = new byte[12 + pay.length];
            out[0]='G'; out[1]='Z'; out[2]='P'; out[3]='K';
            out[4]=(byte)((srcIp>>24)&0xFF); out[5]=(byte)((srcIp>>16)&0xFF);
            out[6]=(byte)((srcIp>>8)&0xFF);  out[7]=(byte)(srcIp&0xFF);
            out[8]=(byte)((srcPort>>8)&0xFF); out[9]=(byte)(srcPort&0xFF);
            out[10]=(byte)((destPort>>8)&0xFF); out[11]=(byte)(destPort&0xFF);
            System.arraycopy(pay, 0, out, 12, pay.length);
            muxSock.send(new DatagramPacket(out, out.length, dst));
        } catch (Exception ignored) {}
    }

    private static int ipToInt(String ip) {
        if (ip == null) return 0;
        String[] p = ip.split("\\.");
        if (p.length != 4) return 0;
        return ((Integer.parseInt(p[0])&0xFF)<<24)|((Integer.parseInt(p[1])&0xFF)<<16)|((Integer.parseInt(p[2])&0xFF)<<8)|(Integer.parseInt(p[3])&0xFF);
    }

    private static String intToIp(int ip) {
        return ((ip>>24)&0xFF)+"."+((ip>>16)&0xFF)+"."+((ip>>8)&0xFF)+"."+(ip&0xFF);
    }

    private static void notifyUi() {
        UiListener l = uiListener;
        if (l != null) l.onUpdate();
    }

    private static class SimpleSdpObserver implements SdpObserver {
        @Override public void onCreateSuccess(SessionDescription sd) {}
        @Override public void onSetSuccess() {}
        @Override public void onCreateFailure(String s) {}
        @Override public void onSetFailure(String s) {}
    }
}
