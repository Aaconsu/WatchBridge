package com.tom.watchbridge;

import android.app.Notification;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

import org.json.JSONObject;

/**
 * 监听安卓系统通知（微信、短信、QQ 等），把标题和正文转发给手表。
 * 只在用户授予「通知使用权」后工作，内容仅经蓝牙直传手表，不联网、不落盘。
 */
public class NotifListener extends NotificationListenerService {

    private static final int MAX_TITLE = 60;
    private static final int MAX_TEXT = 400;

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        if (sbn == null || sbn.getNotification() == null) return;
        try {
            SharedPreferences prefs = getSharedPreferences("wb", Context.MODE_PRIVATE);
            if (!prefs.getBoolean("notif_fwd", true)) return;

            String pkg = sbn.getPackageName();
            if (pkg.equals(getPackageName())) return;                        // 自己的通知不转发
            if (pkg.equals("android") || pkg.startsWith("com.android.systemui")) return;

            Notification n = sbn.getNotification();
            int flags = n.flags;
            if ((flags & Notification.FLAG_ONGOING_EVENT) != 0) return;     // 常驻通知（音乐播放器等）不转发
            if ((flags & Notification.FLAG_GROUP_SUMMARY) != 0) return;      // 群组汇总会重复，跳过

            Bundle ex = n.extras;
            if (ex == null) return;
            String title = str(ex.getCharSequence(Notification.EXTRA_TITLE));
            String text = str(ex.getCharSequence(Notification.EXTRA_BIG_TEXT));
            if (text.isEmpty()) text = str(ex.getCharSequence(Notification.EXTRA_TEXT));
            if (title.isEmpty() && text.isEmpty()) return;

            // 进度条类通知（下载、导航）不转发
            if (ex.containsKey(Notification.EXTRA_PROGRESS)) return;

            BleServer ble = BridgeService.get();
            if (ble == null || !ble.isReady()) return;   // 没连手表就不排队，避免重连后补发一堆过期通知

            JSONObject o = new JSONObject();
            o.put("cmd", "n");
            o.put("app", appLabel(pkg));
            o.put("title", cut(title, MAX_TITLE));
            o.put("text", cut(text, MAX_TEXT));
            ble.send(o.toString());
        } catch (Exception ignored) { }
    }

    private static String str(CharSequence cs) {
        return cs == null ? "" : cs.toString().trim();
    }

    private static String cut(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    private String appLabel(String pkg) {
        try {
            PackageManager pm = getPackageManager();
            return pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString();
        } catch (Exception e) {
            return pkg;
        }
    }
}
