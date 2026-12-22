package com.tom.watchbridge;

import android.Manifest;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattServer;
import android.bluetooth.BluetoothGattServerCallback;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.AdvertiseCallback;
import android.bluetooth.le.AdvertiseData;
import android.bluetooth.le.AdvertiseSettings;
import android.bluetooth.le.BluetoothLeAdvertiser;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;
import android.util.Log;

import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * 手机作为 BLE 外设（GATT Server）：广播 WatchBridge 服务 → 等 Apple Watch（central）来连接 →
 * 手表订阅 TX 通知后，手机通过通知下发数据，手表通过写入 RX 上报数据。
 *
 * watchOS 不支持 CBPeripheralManager 广播服务（外设角色不可用），所以方向必须是「手表连手机」。
 * 与 vivo 方案一致：手表 central，手机 GATT server。
 */
public class BleServer {
    private static final String TAG = "WBBle";

    static final UUID SVC = UUID.fromString("7A21C000-3B6F-4C9D-9B4E-5A1E2F3A4B5C");
    /** 手表 → 手机（write / write without response） */
    static final UUID RX  = UUID.fromString("7A21C001-3B6F-4C9D-9B4E-5A1E2F3A4B5C");
    /** 手机 → 手表（notify） */
    static final UUID TX  = UUID.fromString("7A21C002-3B6F-4C9D-9B4E-5A1E2F3A4B5C");
    static final UUID CCC = UUID.fromString("00002902-0000-1000-8000-00805F9B34FB");

    public interface Listener {
        void onLog(String line);
        void onState(String state);
        void onData(JSONObject obj);
    }

    private final Context ctx;
    private final Handler h = new Handler(Looper.getMainLooper());
    private final BluetoothManager bm;
    private final BluetoothAdapter adapter;
    private final ArrayDeque<byte[]> writeQueue = new ArrayDeque<>();
    private final SimpleDateFormat clock = new SimpleDateFormat("HH:mm:ss", Locale.getDefault());

    private volatile Listener listener;
    private volatile boolean wantConnected = false;

    private BluetoothGattServer server;
    private BluetoothGattCharacteristic rxCh, txCh;
    /** 被回调线程写、主线程读，必须 volatile */
    private volatile BluetoothDevice device;
    private boolean advertising = false;
    /** 已调用 startAdvertising、还没收到回调（onServiceAdded 与 300ms 兜底可能同时触发，避免重复启动） */
    private boolean advPending = false;
    private boolean ready = false;
    private boolean notifyInFlight = false;
    private String state = "空闲";
    private String deviceLabel = "";
    /** 发给手表时每片数据的 payload 上限（通知与写入共用 ATT MTU）。等手表上报写入上限后放大。 */
    private int peerChunk = 8;
    private int mtu = 23;
    private long lastRx = 0;
    private int pingCount = 0;
    private int frameId = 0;
    private final Map<Integer, byte[][]> rxParts = new HashMap<>();
    private final Map<Integer, Integer> rxCount = new HashMap<>();

    public BleServer(Context context) {
        ctx = context.getApplicationContext();
        bm = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
        adapter = bm != null ? bm.getAdapter() : BluetoothAdapter.getDefaultAdapter();
    }

    public void setListener(Listener l) {
        listener = l;
        if (l != null) {
            l.onState(state);
            l.onLog(stamp() + " 当前状态: " + state + (deviceLabel.isEmpty() ? "" : "  |  " + deviceLabel));
        }
    }

    public String getState() { return state; }
    public String getDeviceLabel() { return deviceLabel; }

    // ------------------------------------------------------------------ 对外控制

    public void start() {
        wantConnected = true;
        h.removeCallbacks(retryTask);
        openServer();
        // 等 onServiceAdded 后再广播（避免手表连上时服务还没注册完）；300ms 兜底，防止个别机型不回调
        h.postDelayed(this::startAdvertising, 300);
    }

    public void stop() {
        wantConnected = false;
        h.removeCallbacksAndMessages(null);
        stopAdvertising();
        ready = false;
        notifyInFlight = false;
        writeQueue.clear();
        rxParts.clear();
        rxCount.clear();
        BluetoothGattServer s = server;
        server = null;
        device = null;
        rxCh = null;
        txCh = null;
        if (s != null) {
            try { s.clearServices(); } catch (Exception ignored) { }
            try { s.close(); } catch (Exception ignored) { }
        }
        setState("已断开");
    }

    public boolean isReady() { return ready; }

    /**
     * 协议 v2：短消息直接发；超过单帧上限按 peerChunk 分片，帧格式 `~<id>:<序号>/<总数>:<数据>`。
     * 可能在任意线程被调用（通知监听服务在 binder 线程），统一切到主线程操作队列。
     */
    public void send(String json) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            h.post(() -> send(json));
            return;
        }
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        int chunk = Math.max(8, peerChunk);
        if (bytes.length <= chunk) {
            writeQueue.add(bytes);
        } else {
            int total = (bytes.length + chunk - 1) / chunk;
            frameId = frameId % 200 + 1;
            for (int i = 0; i < total; i++) {
                int from = i * chunk;
                int to = Math.min(bytes.length, from + chunk);
                byte[] head = ("~" + frameId + ":" + i + "/" + total + ":").getBytes(StandardCharsets.US_ASCII);
                byte[] frame = new byte[head.length + (to - from)];
                System.arraycopy(head, 0, frame, 0, head.length);
                System.arraycopy(bytes, from, frame, head.length, to - from);
                writeQueue.add(frame);
            }
        }
        pump();
    }

    public void sendSync() { send("{\"cmd\":\"sync\"}"); }
    public void sendHistory(int days) { send("{\"cmd\":\"hist\",\"days\":" + days + "}"); }

    // ------------------------------------------------------------------ GATT Server

    private void openServer() {
        if (server != null) return;
        if (bm == null) {
            setState("系统不支持蓝牙");
            return;
        }
        if (ctx.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
                && Build.VERSION.SDK_INT >= 31) {
            setState("缺少蓝牙权限");
            return;
        }
        try {
            server = bm.openGattServer(ctx, serverCb);
        } catch (Exception e) {
            log("打开 GATT 服务端异常: " + e);
            server = null;
        }
        if (server == null) {
            setState("打开 GATT 服务端失败");
            return;
        }
        BluetoothGattService svc = new BluetoothGattService(SVC, BluetoothGattService.SERVICE_TYPE_PRIMARY);

        rxCh = new BluetoothGattCharacteristic(RX,
                BluetoothGattCharacteristic.PROPERTY_WRITE | BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                BluetoothGattCharacteristic.PERMISSION_WRITE);
        txCh = new BluetoothGattCharacteristic(TX,
                BluetoothGattCharacteristic.PROPERTY_NOTIFY,
                BluetoothGattCharacteristic.PERMISSION_READ);
        txCh.addDescriptor(new BluetoothGattDescriptor(CCC,
                BluetoothGattDescriptor.PERMISSION_READ | BluetoothGattDescriptor.PERMISSION_WRITE));

        svc.addCharacteristic(rxCh);
        svc.addCharacteristic(txCh);
        boolean added = server.addService(svc);
        log("GATT 服务已注册 added=" + added);
    }

    private final Runnable retryTask = new Runnable() {
        @Override public void run() {
            if (wantConnected && device == null) startAdvertising();
        }
    };

    /** 个别机型 startAdvertising 可能不回调（onStartSuccess/Failure 都不来），3 秒后自行重试 */
    private final Runnable advWatchdog = new Runnable() {
        @Override public void run() {
            if (advPending) {
                advPending = false;
                log("广播启动无回调，重试");
                startAdvertising();
            }
        }
    };

    private void startAdvertising() {
        if (!wantConnected || advertising || advPending || device != null) return;
        // 服务还没注册好就广播，手表连上来会看不到服务；onServiceAdded 里会再次触发
        if (server == null) {
            openServer();
            if (server == null) return;
        }
        if (adapter == null) {
            setState("系统不支持蓝牙");
            return;
        }
        boolean enabled = false;
        try { enabled = adapter.isEnabled(); } catch (Exception ignored) { }
        if (!enabled) {
            setState("请先打开蓝牙");
            h.postDelayed(retryTask, 3000);
            return;
        }
        if (ctx.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
                && Build.VERSION.SDK_INT >= 31) {
            setState("缺少蓝牙权限");
            h.postDelayed(retryTask, 3000);
            return;
        }
        if (Build.VERSION.SDK_INT >= 31
                && ctx.checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE) != PackageManager.PERMISSION_GRANTED) {
            setState("缺少蓝牙广播权限");
            log("未授予 BLUETOOTH_ADVERTISE：Android 12+ 广播 BLE 需要该权限");
            h.postDelayed(retryTask, 3000);
            return;
        }
        BluetoothLeAdvertiser adv = null;
        try { adv = adapter.getBluetoothLeAdvertiser(); } catch (Exception e) { log("获取广播器异常: " + e); }
        if (adv == null) {
            setState("此手机不支持 BLE 外设广播");
            log("getBluetoothLeAdvertiser() 返回 null：该机型不支持作为 BLE 外设广播");
            return;
        }
        try {
            AdvertiseSettings settings = new AdvertiseSettings.Builder()
                    .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                    .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
                    .setConnectable(true)
                    .setTimeout(0)
                    .build();
            // 128 位服务 UUID 已占 18 字节，不再带设备名，避免超过 31 字节广播包上限
            AdvertiseData data = new AdvertiseData.Builder()
                    .setIncludeDeviceName(false)
                    .addServiceUuid(new ParcelUuid(SVC))
                    .build();
            advPending = true;
            adv.startAdvertising(settings, data, advCb);
            h.postDelayed(advWatchdog, 3000);
        } catch (Exception e) {
            advPending = false;
            log("开始广播异常: " + e);
            h.postDelayed(retryTask, 2000);
        }
    }

    private void stopAdvertising() {
        advertising = false;
        advPending = false;
        try {
            BluetoothLeAdvertiser adv = adapter != null ? adapter.getBluetoothLeAdvertiser() : null;
            if (adv != null) adv.stopAdvertising(advCb);
        } catch (Exception ignored) { }
    }

    private final AdvertiseCallback advCb = new AdvertiseCallback() {
        @Override public void onStartSuccess(AdvertiseSettings settings) {
            advPending = false;
            advertising = true;
            setState("等待手表连接");
            log("广播成功，等待 Apple Watch 连接");
        }

        @Override public void onStartFailure(int errorCode) {
            advPending = false;
            advertising = false;
            String why = "code=" + errorCode;
            if (errorCode == ADVERTISE_FAILED_DATA_TOO_LARGE) why += "（广播包过大）";
            else if (errorCode == ADVERTISE_FAILED_FEATURE_UNSUPPORTED) why += "（机型不支持 BLE 广播）";
            else if (errorCode == ADVERTISE_FAILED_ALREADY_STARTED) why += "（已在广播）";
            log("广播失败 " + why);
            setState("广播失败 " + why);
            if (errorCode == ADVERTISE_FAILED_FEATURE_UNSUPPORTED) return;
            h.postDelayed(retryTask, 2000);
        }
    };

    private final BluetoothGattServerCallback serverCb = new BluetoothGattServerCallback() {
        @Override public void onServiceAdded(int status, BluetoothGattService service) {
            log("服务添加完成 status=" + status);
            if (status == BluetoothGatt.GATT_SUCCESS) h.post(() -> startAdvertising());
        }

        @Override public void onConnectionStateChange(BluetoothDevice d, int status, int newState) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                device = d;
                String name = "Apple Watch";
                try { if (d.getName() != null) name = d.getName(); } catch (Exception ignored) { }
                String addr = "";
                try { addr = d.getAddress(); } catch (Exception ignored) { }
                deviceLabel = name + (addr.isEmpty() ? "" : "  [" + addr + "]");
                log("手表已连接: " + deviceLabel);
                setState("手表已连接，等待订阅");
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                log("手表断开 status=" + status);
                if (d.equals(device)) linkLost();
            }
        }

        @Override public void onDescriptorWriteRequest(BluetoothDevice d, int requestId, BluetoothGattDescriptor descriptor,
                                                       boolean preparedWrite, boolean responseNeeded, int offset, byte[] value) {
            if (responseNeeded) {
                try { server.sendResponse(d, requestId, BluetoothGatt.GATT_SUCCESS, offset, null); } catch (Exception ignored) { }
            }
            if (!descriptor.getUuid().equals(CCC)) return;
            boolean enable = value != null && value.length > 0 && (value[0] & 0x01) != 0;
            h.post(() -> {
                if (enable) onSubscribed();
                else onUnsubscribed();
            });
        }

        @Override public void onCharacteristicWriteRequest(BluetoothDevice d, int requestId, BluetoothGattCharacteristic c,
                                                           boolean preparedWrite, boolean responseNeeded, int offset, byte[] value) {
            if (responseNeeded) {
                try { server.sendResponse(d, requestId, BluetoothGatt.GATT_SUCCESS, offset, null); } catch (Exception ignored) { }
            }
            if (!c.getUuid().equals(RX) || value == null) return;
            final byte[] copy = value;
            h.post(() -> handleIncoming(copy));
        }

        @Override public void onCharacteristicReadRequest(BluetoothDevice d, int requestId, int offset, BluetoothGattCharacteristic c) {
            byte[] val = new byte[0];
            try {
                if (txCh != null && txCh.getValue() != null) val = txCh.getValue();
                server.sendResponse(d, requestId, BluetoothGatt.GATT_SUCCESS, offset, val);
            } catch (Exception ignored) { }
        }

        @Override public void onDescriptorReadRequest(BluetoothDevice d, int requestId, int offset, BluetoothGattDescriptor descriptor) {
            byte[] val = new byte[] { 0x01, 0x00 };
            try { server.sendResponse(d, requestId, BluetoothGatt.GATT_SUCCESS, offset, val); } catch (Exception ignored) { }
        }

        @Override public void onNotificationSent(BluetoothDevice d, int status) {
            h.post(() -> {
                h.removeCallbacks(notifyFallback);
                notifyInFlight = false;
                pump();
            });
        }

        @Override public void onMtuChanged(BluetoothDevice d, int newMtu) {
            mtu = newMtu;
            log("MTU = " + newMtu);
        }
    };

    private void onSubscribed() {
        if (ready) return;
        ready = true;
        setState("已就绪 (MTU " + mtu + ")");
        lastRx = System.currentTimeMillis();
        pingCount = 0;
        log("手表已订阅通知");
        sendSync();
        h.removeCallbacks(pingTask);
        h.postDelayed(pingTask, 10000);
    }

    private void onUnsubscribed() {
        ready = false;
        h.removeCallbacks(pingTask);
        log("手表取消了订阅");
    }

    // ------------------------------------------------------------------ 心跳 / 保活

    private final Runnable pingTask = new Runnable() {
        @Override public void run() {
            if (!wantConnected || device == null || !ready) return;
            if (System.currentTimeMillis() - lastRx > 35000) {
                log("超过 35 秒没收到手表数据，断开等待重连");
                linkLost();
                return;
            }
            pingCount++;
            send(pingCount % 6 == 0 ? "{\"cmd\":\"sync\"}" : "{\"cmd\":\"ping\"}");
            h.postDelayed(this, 10000);
        }
    };

    private final Runnable notifyFallback = new Runnable() {
        @Override public void run() {
            notifyInFlight = false;
            pump();
        }
    };

    // ------------------------------------------------------------------ 下发通知（pump）

    private void pump() {
        if (notifyInFlight || server == null || txCh == null || device == null || !ready) return;
        byte[] data = writeQueue.poll();
        if (data == null) return;
        notifyInFlight = true;
        boolean ok;
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                int r = server.notifyCharacteristicChanged(device, txCh, false, data);
                ok = (r == 0);   // BluetoothStatusCodes.SUCCESS
                if (!ok) log("通知返回错误码 " + r);
            } else {
                txCh.setValue(data);
                ok = server.notifyCharacteristicChanged(device, txCh, false);
                if (!ok) log("通知返回 false");
            }
        } catch (Exception e) {
            ok = false;
            log("通知异常 " + e);
        }
        if (!ok) {
            notifyInFlight = false;
            writeQueue.addFirst(data);
            h.postDelayed(this::pump, 150);
            return;
        }
        h.removeCallbacks(notifyFallback);
        h.postDelayed(notifyFallback, 120);
    }

    // ------------------------------------------------------------------ 上报解析（分片重组）

    private void handleIncoming(byte[] value) {
        lastRx = System.currentTimeMillis();
        if (value == null || value.length == 0) return;
        if (value[0] == '~') {
            handleChunk(value);
            return;
        }
        dispatch(new String(value, StandardCharsets.UTF_8));
    }

    private void handleChunk(byte[] frame) {
        int c1 = -1, c2 = -1;
        for (int i = 1; i < frame.length; i++) {
            if (frame[i] == ':') {
                if (c1 < 0) c1 = i; else { c2 = i; break; }
            }
        }
        if (c1 < 0 || c2 < 0 || c2 + 1 >= frame.length) return;
        try {
            String head = new String(frame, 1, c1 - 1, StandardCharsets.US_ASCII);
            String[] meta = new String(frame, c1 + 1, c2 - c1 - 1, StandardCharsets.US_ASCII).split("/");
            int id = Integer.parseInt(head);
            int index = Integer.parseInt(meta[0]);
            int total = Integer.parseInt(meta[1]);
            if (total <= 0 || total > 400 || index < 0 || index >= total) return;
            byte[][] parts = rxParts.get(id);
            Integer cnt = rxCount.get(id);
            if (parts == null || parts.length != total || cnt == null) {
                parts = new byte[total][];
                rxParts.put(id, parts);
                rxCount.put(id, 0);
            }
            if (parts[index] != null) return;   // 重复片，忽略
            int payloadLen = frame.length - c2 - 1;
            byte[] payload = new byte[payloadLen];
            System.arraycopy(frame, c2 + 1, payload, 0, payloadLen);
            parts[index] = payload;
            int got = rxCount.get(id) + 1;
            rxCount.put(id, got);
            if (got == total) {
                int size = 0;
                for (byte[] p : parts) size += p.length;
                byte[] whole = new byte[size];
                int off = 0;
                for (byte[] p : parts) { System.arraycopy(p, 0, whole, off, p.length); off += p.length; }
                rxParts.remove(id);
                rxCount.remove(id);
                dispatch(new String(whole, StandardCharsets.UTF_8));
            }
        } catch (Exception e) {
            log("分片重组失败: " + e);
        }
    }

    private void dispatch(String s) {
        s = s.trim();
        if (s.isEmpty()) return;
        try {
            JSONObject obj = new JSONObject(s);
            String t = obj.optString("t");
            if ("pong".equals(t)) return;   // 心跳不刷日志
            if ("mtu".equals(obj.optString("cmd"))) {
                int m = obj.optInt("m", 20);
                peerChunk = Math.max(8, Math.min(160, m - 14));
                log("手表上报单次写入上限 " + m + " 字节，通知每片 " + peerChunk + " 字节");
                return;
            }
            Listener l = listener;
            if (l != null) l.onData(obj);
        } catch (Exception e) {
            log("← 非 JSON: " + s);
        }
    }

    private void linkLost() {
        h.removeCallbacks(pingTask);
        h.removeCallbacks(notifyFallback);
        ready = false;
        notifyInFlight = false;
        BluetoothDevice d = device;
        device = null;
        peerChunk = 8;
        writeQueue.clear();
        rxParts.clear();
        rxCount.clear();
        if (d != null && server != null) {
            try { server.cancelConnection(d); } catch (Exception ignored) { }
        }
        stopAdvertising();
        if (wantConnected) {
            setState("连接丢失，等待手表重连");
            h.postDelayed(retryTask, 600);
        }
    }

    // ------------------------------------------------------------------ 工具

    private void setState(String s) {
        state = s;
        log("状态 → " + s);
        Listener l = listener;
        if (l != null) l.onState(s);
    }

    private void log(String s) {
        Log.i(TAG, s);
        Listener l = listener;
        if (l != null) l.onLog(stamp() + " " + s);
    }

    private String stamp() { return clock.format(new Date()); }
}
