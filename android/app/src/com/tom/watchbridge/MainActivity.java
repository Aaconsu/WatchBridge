package com.tom.watchbridge;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

public class MainActivity extends Activity implements BleServer.Listener {
    private static final int REQ_PERMS = 11;
    private static final int RED = 0xFFE53935;
    private static final int GREEN = 0xFF2E7D32;
    private static final int GREY = 0xFF616161;
    private static final int ACCENT = 0xFF1565C0;
    private static final int BG = 0xFFF5F5F5;
    private static final int CARD = 0xFFFFFFFF;

    /** 用户主动点过「断开」后，回到页面不再自动重连。 */
    private static boolean userStopped = false;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final SimpleDateFormat clock = new SimpleDateFormat("HH:mm:ss", Locale.getDefault());
    private final List<String> logLines = new ArrayList<>();

    private TextView tvState, tvDevice, tvHr, tvSteps, tvKcal, tvDist, tvUpdate, tvLog;
    private EditText etMsg;
    private Button btnNotif;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        buildUi();
    }

    @Override
    protected void onResume() {
        super.onResume();
        BridgeService.setListener(this);
        updateNotifButton();
        if (!userStopped) {
            if (hasPerms()) ensureService();
            else requestPerms();
        }
    }

    @Override
    protected void onPause() {
        BridgeService.setListener(null);
        super.onPause();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode == REQ_PERMS && hasPerms()) {
            ensureService();
        } else if (requestCode == REQ_PERMS) {
            toast("需要蓝牙权限才能广播等待手表连接");
        }
    }

    // ------------------------------------------------------------------ 界面

    private int dp(float v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private TextView text(String s, float sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        t.setPadding(0, dp(2), 0, dp(2));
        return t;
    }

    private LinearLayout card() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setPadding(dp(14), dp(12), dp(14), dp(12));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(CARD);
        bg.setCornerRadius(dp(12));
        l.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(dp(12), dp(8), dp(12), dp(8));
        l.setLayoutParams(lp);
        return l;
    }

    private Button button(String s, Runnable action) {
        Button b = new Button(this);
        b.setText(s);
        b.setAllCaps(false);
        b.setTextSize(14);
        b.setOnClickListener(v -> action.run());
        return b;
    }

    private void buildUi() {
        ScrollView root = new ScrollView(this);
        root.setBackgroundColor(BG);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(0, dp(12), 0, dp(24));
        root.addView(col);

        LinearLayout status = card();
        tvState = text("准备中", 18, ACCENT, true);
        tvDevice = text("手表：尚未发现（手表端请点「开始」）", 13, GREY, false);
        tvUpdate = text("最近更新：—", 13, GREY, false);
        status.addView(tvState);
        status.addView(tvDevice);
        status.addView(tvUpdate);
        col.addView(status);

        LinearLayout hrCard = card();
        hrCard.setGravity(Gravity.CENTER);
        tvHr = text("--", 64, RED, true);
        tvHr.setGravity(Gravity.CENTER);
        hrCard.addView(tvHr);
        hrCard.addView(text("当前心率 (bpm)", 13, GREY, false));
        col.addView(hrCard);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        tvSteps = metric(row, "步数", "--");
        tvKcal = metric(row, "千卡", "--");
        tvDist = metric(row, "距离", "--");
        col.addView(row);

        LinearLayout actions = card();
        LinearLayout r1 = new LinearLayout(this);
        r1.setOrientation(LinearLayout.HORIZONTAL);
        Button bStart = button("连接 / 重连", () -> { userStopped = false; if (hasPerms()) ensureService(); else requestPerms(); });
        Button bStop = button("断开", () -> { userStopped = true; stopService(new Intent(this, BridgeService.class)); toast("已断开"); });
        r1.addView(bStart, weight());
        r1.addView(bStop, weight());
        actions.addView(r1);
        Button bSync = button("立即同步（步数 / 能量 / 距离）", () -> sendToWatch("{\"cmd\":\"sync\"}"));
        actions.addView(bSync);
        LinearLayout r2 = new LinearLayout(this);
        r2.setOrientation(LinearLayout.HORIZONTAL);
        etMsg = new EditText(this);
        etMsg.setHint("输入文字发送到手表");
        etMsg.setSingleLine();
        etMsg.setInputType(InputType.TYPE_CLASS_TEXT);
        r2.addView(etMsg, weight());
        Button bSend = button("发送", () -> {
            try {
                String t = etMsg.getText().toString().trim();
                if (t.isEmpty()) { toast("请输入内容"); return; }
                sendToWatch("{\"cmd\":\"msg\",\"text\":" + JSONObject.quote(t) + "}");
            } catch (Exception e) { toast("发送失败"); }
        });
        r2.addView(bSend, weight());
        actions.addView(r2);
        LinearLayout r3 = new LinearLayout(this);
        r3.setOrientation(LinearLayout.HORIZONTAL);
        r3.addView(button("回填历史 7 天", () -> sendToWatch("{\"cmd\":\"hist\",\"days\":7}")), weight());
        r3.addView(button("查看报表", () -> startActivity(new Intent(this, ReportActivity.class))), weight());
        actions.addView(r3);
        btnNotif = button("", this::toggleNotif);
        actions.addView(btnNotif);
        col.addView(actions);

        LinearLayout logCard = card();
        logCard.addView(text("日志", 15, GREY, true));
        ScrollView logScroll = new ScrollView(this);
        logScroll.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(220)));
        tvLog = text("", 11, Color.BLACK, false);
        tvLog.setTypeface(Typeface.MONOSPACE);
        logScroll.addView(tvLog);
        logCard.addView(logScroll);
        Button bClear = button("清空日志", () -> { logLines.clear(); renderLog(); });
        logCard.addView(bClear);
        col.addView(logCard);

        setContentView(root);
    }

    private TextView metric(LinearLayout row, String label, String value) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER);
        box.setPadding(dp(4), dp(12), dp(4), dp(12));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(CARD);
        bg.setCornerRadius(dp(12));
        box.setBackground(bg);
        box.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f) {{
            setMargins(dp(6), dp(4), dp(6), dp(4));
        }});
        TextView tv = text(value, 24, ACCENT, true);
        tv.setGravity(Gravity.CENTER);
        box.addView(tv);
        TextView l = text(label, 12, GREY, false);
        l.setGravity(Gravity.CENTER);
        box.addView(l);
        row.addView(box);
        return tv;
    }

    private LinearLayout.LayoutParams weight() {
        return new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f) {{
            setMargins(dp(4), dp(4), dp(4), dp(4));
        }};
    }

    // ------------------------------------------------------------------ 权限 / 服务

    /**
     * 本 App 只做 BLE 外设广播（不扫描），Android 12+ 只需要 CONNECT + ADVERTISE；
     * 旧系统版本部分 ROM 的蓝牙栈仍会校验定位权限，保留申请。位置权限在 12+ 不再索要。
     */
    private List<String> neededPerms() {
        List<String> p = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 31) {
            p.add(Manifest.permission.BLUETOOTH_CONNECT);
            p.add(Manifest.permission.BLUETOOTH_ADVERTISE);
        } else {
            p.add(Manifest.permission.ACCESS_FINE_LOCATION);
        }
        if (Build.VERSION.SDK_INT >= 33) p.add(Manifest.permission.POST_NOTIFICATIONS);
        return p;
    }

    /** 通知权限不阻塞服务启动：没有它只是不显示前台通知，蓝牙照常工作。 */
    private boolean hasPerms() {
        if (Build.VERSION.SDK_INT < 23) return true;
        for (String p : neededPerms()) {
            if (p.equals(Manifest.permission.POST_NOTIFICATIONS)) continue;
            if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) return false;
        }
        return true;
    }

    private void requestPerms() {
        requestPermissions(neededPerms().toArray(new String[0]), REQ_PERMS);
    }

    private void ensureService() {
        Intent i = new Intent(this, BridgeService.class);
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(i);
        else startService(i);
    }

    private void sendToWatch(String json) {
        BleServer b = BridgeService.get();
        if (b == null) { toast("尚未开始连接"); return; }
        b.send(json);
    }

    // ------------------------------------------------------------------ 通知转发

    private SharedPreferences prefs() { return getSharedPreferences("wb", MODE_PRIVATE); }

    private boolean notifAccess() {
        String s = Settings.Secure.getString(getContentResolver(), "enabled_notification_listeners");
        return s != null && s.contains(getPackageName());
    }

    private void updateNotifButton() {
        if (btnNotif == null) return;
        boolean on = prefs().getBoolean("notif_fwd", true);
        boolean access = notifAccess();
        btnNotif.setText("通知转发到手表：" + (on ? "开" : "关") + (on && !access ? "（未授予通知使用权，点此去设置）" : ""));
    }

    private void toggleNotif() {
        boolean next = !prefs().getBoolean("notif_fwd", true);
        prefs().edit().putBoolean("notif_fwd", next).apply();
        updateNotifButton();
        if (next && !notifAccess()) {
            toast("请找到 WatchBridge 并开启「通知使用权」");
            try {
                startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS));
            } catch (Exception e) {
                toast("请到系统设置 → 通知使用权 里开启");
            }
        }
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }

    // ------------------------------------------------------------------ BleServer.Listener

    @Override
    public void onState(String state) {
        ui.post(() -> {
            tvState.setText(state);
            tvState.setTextColor(state.startsWith("已就绪") ? GREEN : ACCENT);
        });
    }

    @Override
    public void onLog(String line) {
        ui.post(() -> addLog(line));
    }

    private void addLog(String line) {
        logLines.add(line);
        while (logLines.size() > 300) logLines.remove(0);
        renderLog();
    }

    private void renderLog() {
        StringBuilder sb = new StringBuilder();
        int from = Math.max(0, logLines.size() - 60);
        for (int i = from; i < logLines.size(); i++) sb.append(logLines.get(i)).append('\n');
        tvLog.setText(sb.toString());
    }

    @Override
    public void onData(JSONObject o) {
        ui.post(() -> {
            String t = o.optString("t");
            String now = clock.format(new Date());
            // 所有数据消息先落本地库，再刷新界面
            if (t.equals("hist") || t.equals("hrh") || t.equals("sleep") || t.equals("spo2")
                    || t.equals("temp") || t.equals("resp") || t.equals("ring") || t.equals("hist_done")
                    || t.equals("sum") || t.equals("hr")) {
                String tag = Db.get(this).ingest(o);
                if (tag != null) addLog(now + " 入库: " + tag);
            }
            try {
                switch (t) {
                    case "hello":
                        tvDevice.setText("手表：" + o.optString("name") + "  " + o.optString("os"));
                        tvUpdate.setText("最近更新：" + now);
                        break;
                    case "hr":
                        int hr = o.optInt("v");
                        if (hr > 0) tvHr.setText(String.valueOf(hr));
                        tvUpdate.setText("最近更新：" + now);
                        break;
                    case "sum":
                        tvSteps.setText(String.valueOf(o.optInt("steps")));
                        tvKcal.setText(String.valueOf(o.optInt("kcal")));
                        tvDist.setText(o.optInt("m") + " m");
                        int h = o.optInt("hr");
                        if (h > 0) tvHr.setText(String.valueOf(h));
                        tvUpdate.setText("最近更新：" + now);
                        break;
                    case "info":
                        tvDevice.setText("手表：" + o.optString("name") + "  " + o.optString("os"));
                        break;
                    case "ack":
                        toast("手表已收到消息");
                        break;
                    case "hist_done":
                        toast("历史回填完成，可查看报表");
                        break;
                    default:
                        break;
                }
            } catch (Exception ignored) { }
        });
    }
}
