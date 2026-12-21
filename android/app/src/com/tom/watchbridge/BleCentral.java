package com.tom.watchbridge;

import android.Manifest;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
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
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * 手机作为 BLE 中心：扫描手表广播 → 连接 → 协商 MTU → 订阅通知 → 收发 JSON 小消息。
 * 每条消息都是完整 JSON，长度控制在 MTU 内，不需要拆包。
 */
public class BleCentral {
    private static final String TAG = "WBBle";

    static final UUID SVC = UUID.fromString("7A21C000-3B6F-4C9D-9B4E-5A1E2F3A4B5C");
    static final UUID RX  = UUID.fromString("7A21C001-3B6F-4C9D-9B4E-5A1E2F3A4B5C");
    static final UUID TX  = UUID.fromString("7A21C002-3B6F-4C9D-9B4E-5A1E2F3A4B5C");
    static final UUID CCC = UUID.fromString("00002902-0000-1000-8000-00805F9B34FB");

    public interface Listener {
        void onLog(String line);
        void onState(String state);
        void onData(JSONObject obj);
    }

    private final Context ctx;
    private final Handler h = new Handler(Looper.getMainLooper());
    private final BluetoothAdapter adapter;
    private final ArrayDeque<byte[]> writeQueue = new ArrayDeque<>();
    private final SimpleDateFormat clock = new SimpleDateFormat("HH:mm:ss", Locale.getDefault());

    private Listener listener;
    private volatile boolean wantConnected = false;

    private BluetoothGatt gatt;
    private BluetoothGattCharacteristic txCh, rxCh;
    private boolean writing = false;
    private String state = "空闲";
    private String deviceLabel = "";
    private int mtu = 23;
    private long lastRx = 0;
    private int attempt = 0;
    private int pingCount = 0;

    public BleCentral(Context context) {
        ctx = context.getApplicationContext();
        BluetoothManager bm = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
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
        attempt = 0;
        restartScan();
    }

    public void stop() {
        wantConnected = false;
        h.removeCallbacksAndMessages(null);
        stopScan();
        BluetoothGatt g = gatt;
        gatt = null;
        txCh = null;
        rxCh = null;
        writeQueue.clear();
        rxParts.clear();
        rxCount.clear();
        writing = false;
        ready = false;
        if (g != null) {
            try { g.disconnect(); } catch (Exception ignored) { }
            try { g.close(); } catch (Exception ignored) { }
        }
        setState("已断开");
    }

    /**
     * 协议 v2：短消息直接写；超过 170 字节按 160 字节分片，
     * 帧格式 `~<id>:<序号>/<总数>:<数据>`，由手表端重组。
     */
    public void send(String json) {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= 170) {
            writeQueue.add(bytes);
        } else {
            final int chunk = 160;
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

    private int frameId = 0;
    private final Map<Integer, byte[][]> rxParts = new HashMap<>();
    private final Map<Integer, Integer> rxCount = new HashMap<>();

    // ------------------------------------------------------------------ 扫描

    private final Runnable scanRetry = this::restartScan;

    private final Runnable connectWatchdog = new Runnable() {
        @Override public void run() {
            if (wantConnected && gatt != null && rxCh == null) {
                log("连接超时，重新扫描");
                dropGatt();
                h.postDelayed(scanRetry, 800);
            }
        }
    };

    /** 订阅完成：开始心跳，并拉一次数据。 */
    private void onReady() {
        if (ready || gatt == null || rxCh == null) return;
        ready = true;
        h.removeCallbacks(readyFallback);
        h.removeCallbacks(connectWatchdog);
        setState("已就绪 (MTU " + mtu + ")");
        lastRx = System.currentTimeMillis();
        pingCount = 0;
        sendSync();
        h.removeCallbacks(pingTask);
        h.postDelayed(pingTask, 10000);
    }

    private boolean ready = false;

    private final Runnable readyFallback = new Runnable() {
        @Override public void run() {
            if (wantConnected && gatt != null && rxCh != null && !ready) {
                log("订阅回调超时，按已订阅处理");
                onReady();
            }
        }
    };

    private final Runnable pingTask = new Runnable() {
        @Override public void run() {
            if (!wantConnected || gatt == null || rxCh == null) return;
            if (System.currentTimeMillis() - lastRx > 35000) {
                log("超过 35 秒没收到手表数据，重连");
                dropGatt();
                h.postDelayed(scanRetry, 800);
                return;
            }
            pingCount++;
            send(pingCount % 6 == 0 ? "{\"cmd\":\"sync\"}" : "{\"cmd\":\"ping\"}");
            h.postDelayed(this, 10000);
        }
    };

    private void restartScan() {
        if (!wantConnected) return;
        h.removeCallbacks(scanRetry);
        if (adapter == null || !adapter.isEnabled()) {
            setState("请先打开蓝牙");
            h.postDelayed(scanRetry, 3000);
            return;
        }
        if (ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            setState("缺少位置权限，无法扫描");
            h.postDelayed(scanRetry, 3000);
            return;
        }
        stopScan();
        setState(attempt == 0 ? "正在扫描手表" : "重新扫描手表 (第 " + attempt + " 次)");
        attempt++;
        try {
            BluetoothLeScanner scanner = adapter.getBluetoothLeScanner();
            if (scanner == null) {
                log("扫描器暂不可用");
                h.postDelayed(scanRetry, 2000);
                return;
            }
            List<ScanFilter> filters = Collections.singletonList(
                    new ScanFilter.Builder().setServiceUuid(new ParcelUuid(SVC)).build());
            ScanSettings settings = new ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build();
            scanner.startScan(filters, settings, scanCb);
        } catch (Exception e) {
            log("扫描异常: " + e);
            h.postDelayed(scanRetry, 2000);
            return;
        }
        h.postDelayed(scanRetry, 15000);
    }

    private void stopScan() {
        try {
            BluetoothLeScanner scanner = adapter != null ? adapter.getBluetoothLeScanner() : null;
            if (scanner != null) scanner.stopScan(scanCb);
        } catch (Exception ignored) { }
    }

    private final ScanCallback scanCb = new ScanCallback() {
        @Override public void onScanResult(int callbackType, ScanResult result) { handleScan(result); }
        @Override public void onBatchScanResults(List<ScanResult> results) {
            for (ScanResult r : results) handleScan(r);
        }
        @Override public void onScanFailed(int errorCode) {
            log("扫描失败码 " + errorCode + (errorCode == SCAN_FAILED_APPLICATION_REGISTRATION_FAILED ? "（蓝牙栈忙，稍后重试）" : ""));
            h.postDelayed(scanRetry, 3000);
        }
    };

    private void handleScan(ScanResult r) {
        if (!wantConnected || gatt != null) return;
        BluetoothDevice d = r.getDevice();
        String name = null;
        try { name = d.getName(); } catch (Exception ignored) { }
        if (name == null && r.getScanRecord() != null) name = r.getScanRecord().getDeviceName();
        deviceLabel = (name != null ? name : "Apple Watch") + "  [" + d.getAddress() + "]  RSSI " + r.getRssi();
        log("发现手表: " + deviceLabel);
        h.removeCallbacks(scanRetry);
        stopScan();
        setState("正在连接");
        try {
            gatt = d.connectGatt(ctx, false, gattCb, BluetoothDevice.TRANSPORT_LE);
            h.postDelayed(connectWatchdog, 20000);
        } catch (Exception e) {
            log("连接异常: " + e);
            gatt = null;
            h.postDelayed(scanRetry, 1000);
        }
    }

    // ------------------------------------------------------------------ GATT

    private final BluetoothGattCallback gattCb = new BluetoothGattCallback() {
        @Override public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
            if (g != gatt) return;
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                log("已连接，协商 MTU");
                setState("已连接，发现服务");
                // 等连接稳定后再请求 MTU，回调到来后才做服务发现（避免分片成 20 字节）
                h.postDelayed(() -> {
                    if (g != gatt) return;
                    try { g.requestMtu(185); } catch (Exception e) { log("MTU 请求异常 " + e); }
                }, 400);
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                log("连接断开 status=" + status);
                linkLost();
            }
        }

        @Override public void onMtuChanged(BluetoothGatt g, int mtu, int status) {
            if (g != gatt) return;
            BleCentral.this.mtu = mtu;
            log("MTU = " + mtu);
            try { g.discoverServices(); } catch (Exception e) { log("服务发现异常 " + e); }
        }

        @Override public void onServicesDiscovered(BluetoothGatt g, int status) {
            if (g != gatt) return;
            if (status != BluetoothGatt.GATT_SUCCESS) {
                log("服务发现失败 " + status);
                dropGatt();
                h.postDelayed(scanRetry, 1000);
                return;
            }
            BluetoothGattService svc = g.getService(SVC);
            if (svc == null) {
                log("手表没有广播 WatchBridge 服务");
                dropGatt();
                h.postDelayed(scanRetry, 1000);
                return;
            }
            rxCh = svc.getCharacteristic(RX);
            txCh = svc.getCharacteristic(TX);
            if (rxCh == null || txCh == null) {
                log("特征值缺失");
                dropGatt();
                h.postDelayed(scanRetry, 1000);
                return;
            }
            setState("订阅数据");
            try {
                boolean ok = g.setCharacteristicNotification(txCh, true);
                BluetoothGattDescriptor ccc = txCh.getDescriptor(CCC);
                if (!ok || ccc == null) {
                    log("无法订阅通知 (ok=" + ok + ", ccc=" + ccc + ")");
                    dropGatt();
                    h.postDelayed(scanRetry, 1000);
                    return;
                }
                ccc.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                ready = false;
                if (Build.VERSION.SDK_INT >= 33) {
                    int r = g.writeDescriptor(ccc, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                    if (r != BluetoothGatt.GATT_SUCCESS) log("写 CCC 返回 " + r);
                } else {
                    if (!g.writeDescriptor(ccc)) log("写 CCC 失败");
                }
                h.postDelayed(readyFallback, 8000);
            } catch (Exception e) {
                log("订阅异常 " + e);
                dropGatt();
                h.postDelayed(scanRetry, 1000);
            }
        }

        @Override public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor d, int status) {
            if (g != gatt || !d.getUuid().equals(CCC)) return;
            if (status != BluetoothGatt.GATT_SUCCESS) {
                log("订阅失败 " + status);
                dropGatt();
                h.postDelayed(scanRetry, 1000);
                return;
            }
            onReady();
        }

        @Override public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic c, int status) {
            if (g != gatt) return;
            writing = false;
            if (status != BluetoothGatt.GATT_SUCCESS) log("写入失败 " + status);
            pump();
        }

        @Override public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c) {
            if (g != gatt) return;
            handleNotify(c.getValue());
        }

        @Override public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] value) {
            if (g != gatt) return;
            handleNotify(value);
        }
    };

    private void handleNotify(byte[] value) {
        lastRx = System.currentTimeMillis();
        if (value == null || value.length == 0) return;
        if (value[0] == '~') {
            handleChunk(value);
            return;
        }
        dispatch(new String(value, StandardCharsets.UTF_8));
    }

    /** 重组手表端发来的分片帧。 */
    private void handleChunk(byte[] frame) {
        int c1 = -1, c2 = -1;
        for (int i = 1; i < frame.length; i++) {
            if (frame[i] == ':') {
                if (c1 < 0) c1 = i; else { c2 = i; break; }
            }
        }
        if (c1 < 0 || c2 < 0) return;
        try {
            String head = new String(frame, 1, c1 - 1, StandardCharsets.US_ASCII);
            String[] meta = new String(frame, c1 + 1, c2 - c1 - 1, StandardCharsets.US_ASCII).split("/");
            int id = Integer.parseInt(head);
            int index = Integer.parseInt(meta[0]);
            int total = Integer.parseInt(meta[1]);
            if (total <= 0 || total > 200 || index < 0 || index >= total) return;
            byte[][] parts = rxParts.get(id);
            if (parts == null || parts.length != total) {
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
            if (obj.optString("t").equals("pong")) return;   // 心跳不刷日志
            Listener l = listener;
            if (l != null) l.onData(obj);
        } catch (Exception e) {
            log("← 非 JSON: " + s);
        }
    }

    private void pump() {
        if (writing || gatt == null || rxCh == null) return;
        byte[] data = writeQueue.poll();
        if (data == null) return;
        if (data.length > mtu - 3) {
            log("消息超过 MTU，已丢弃 (" + data.length + " 字节)");
            pump();
            return;
        }
        writing = true;
        try {
            rxCh.setValue(data);
            rxCh.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
            if (!gatt.writeCharacteristic(rxCh)) {
                writing = false;
                writeQueue.addFirst(data);
                h.postDelayed(this::pump, 200);
            }
        } catch (Exception e) {
            writing = false;
            log("写入异常 " + e);
        }
    }

    private void linkLost() {
        h.removeCallbacks(connectWatchdog);
        h.removeCallbacks(pingTask);
        h.removeCallbacks(readyFallback);
        ready = false;
        BluetoothGatt g = gatt;
        gatt = null;
        txCh = null;
        rxCh = null;
        writeQueue.clear();
        writing = false;
        if (g != null) {
            try { g.close(); } catch (Exception ignored) { }
        }
        if (wantConnected) {
            setState("连接丢失，准备重连");
            h.postDelayed(scanRetry, 1000);
        }
    }

    private void dropGatt() {
        h.removeCallbacks(connectWatchdog);
        h.removeCallbacks(pingTask);
        h.removeCallbacks(readyFallback);
        ready = false;
        BluetoothGatt g = gatt;
        gatt = null;
        txCh = null;
        rxCh = null;
        writeQueue.clear();
        writing = false;
        if (g != null) {
            try { g.disconnect(); } catch (Exception ignored) { }
            try { g.close(); } catch (Exception ignored) { }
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
