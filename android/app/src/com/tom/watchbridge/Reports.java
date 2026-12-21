package com.tom.watchbridge;

import android.content.Context;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** 从本地数据库生成一份自包含的 HTML 健康报表（内联 CSS + SVG，不依赖网络）。 */
public class Reports {

    private static final String[] STAGE_COLORS = {"#cfd8dc", "#90a4ae", "#ffb74d", "#5c6bc0", "#1a237e", "#26a69a"};
    private static final String[] STAGE_NAMES = {"卧床", "未分类", "清醒", "核心", "深睡", "REM"};

    public static String buildHtml(Context ctx, int days) {
        Db db = Db.get(ctx);
        List<String> dates = db.recentDays(days);
        int n = dates.size();

        int[][] steps = new int[n][], kcal = new int[n][], dist = new int[n][];
        int[][][] hrh = new int[n][][];
        double[][] sleep = new double[n][];
        int[][] ring = new int[n][];
        double[][] spo2 = new double[n][], temp = new double[n][], resp = new double[n][];
        int[] fallbackSteps = new int[n];

        for (int i = 0; i < n; i++) {
            String d = dates.get(i);
            steps[i] = db.hist(d, "steps");
            kcal[i] = db.hist(d, "kcal");
            dist[i] = db.hist(d, "dist");
            hrh[i] = db.hrh(d);
            sleep[i] = db.sleepMinutes(d);
            ring[i] = db.ring(d);
            spo2[i] = db.stats("spo2", d);
            temp[i] = db.stats("temp", d);
            resp[i] = db.stats("resp", d);
            fallbackSteps[i] = db.dayRow(d)[0];
        }

        // ---------------- 汇总
        double sumSteps = 0, sumKcal = 0, sumSleep = 0, sumSpo2 = 0, sumTemp = 0, sumResp = 0;
        int cSteps = 0, cKcal = 0, cSleep = 0, cSpo2 = 0, cTemp = 0, cResp = 0;
        long hrSum = 0; int hrCnt = 0;
        for (int i = 0; i < n; i++) {
            int s = sum(steps[i]); if (s == 0) s = fallbackSteps[i];
            if (s > 0) { sumSteps += s; cSteps++; }
            int k = sum(kcal[i]); if (k > 0) { sumKcal += k; cKcal++; }
            double sl = sleepTotal(sleep[i]); if (sl > 0) { sumSleep += sl; cSleep++; }
            if (spo2[i][0] > 0) { sumSpo2 += spo2[i][1]; cSpo2++; }
            if (temp[i][0] > 0) { sumTemp += temp[i][1]; cTemp++; }
            if (resp[i][0] > 0) { sumResp += resp[i][1]; cResp++; }
            for (int h = 0; h < 24; h++) {
                if (hrh[i][0][h] > 0) { hrSum += hrh[i][0][h]; hrCnt++; }
            }
        }

        StringBuilder sb = new StringBuilder(16384);
        sb.append("<!DOCTYPE html><html><head><meta charset='utf-8'>")
          .append("<meta name='viewport' content='width=device-width,initial-scale=1'>")
          .append("<title>WatchBridge 健康报告</title><style>")
          .append("body{font-family:-apple-system,'PingFang SC','Microsoft YaHei',sans-serif;background:#f4f6f8;color:#222;margin:0;padding:14px}")
          .append("h1{font-size:20px;margin:0 0 4px}.sub{color:#777;font-size:12px}")
          .append(".cards{display:flex;flex-wrap:wrap;gap:8px;margin:12px 0}")
          .append(".card{background:#fff;border-radius:12px;padding:10px 12px;flex:1 1 100px;min-width:100px;box-shadow:0 1px 2px rgba(0,0,0,.06)}")
          .append(".card b{display:block;font-size:20px;margin-top:2px}.card span{font-size:11px;color:#777}")
          .append(".sec{background:#fff;border-radius:12px;padding:12px 14px;margin-bottom:12px;box-shadow:0 1px 2px rgba(0,0,0,.06)}")
          .append(".sec h2{font-size:14px;margin:0 0 8px}")
          .append("table{width:100%;border-collapse:collapse;font-size:11px}")
          .append("th,td{padding:6px 3px;text-align:right;border-bottom:1px solid #f0f0f0;white-space:nowrap}")
          .append("th:first-child,td:first-child{text-align:left}th{color:#888;font-weight:500}")
          .append(".srow{display:flex;align-items:center;margin:5px 0;font-size:11px}")
          .append(".srow .lab{width:42px;color:#666}.srow .track{flex:1;height:14px;background:#f0f0f0;border-radius:4px;display:flex;overflow:hidden}")
          .append(".srow .track i{display:block;height:100%}.srow .val{width:58px;text-align:right;color:#444}")
          .append(".legend{font-size:11px;color:#777;margin-top:6px}.dot{display:inline-block;width:8px;height:8px;border-radius:2px;margin:0 3px 0 10px}")
          .append(".scroll{overflow-x:auto}</style></head><body>");

        String now = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(new Date());
        sb.append("<h1>WatchBridge 健康报告</h1><div class='sub'>生成时间 ").append(now)
          .append(" · 数据范围 ").append(dates.get(0)).append(" ~ ").append(dates.get(n - 1))
          .append(" · 数据仅保存在本机</div>");

        // ---------------- 概览卡片
        sb.append("<div class='cards'>");
        card(sb, "日均步数", cSteps > 0 ? fmt0(sumSteps / cSteps) : "—", "步");
        card(sb, "日均活动能量", cKcal > 0 ? fmt0(sumKcal / cKcal) : "—", "千卡");
        card(sb, "日均睡眠", cSleep > 0 ? hm(sumSleep / cSleep) : "—", "");
        card(sb, "平均心率", hrCnt > 0 ? String.valueOf(Math.round((double) hrSum / hrCnt)) : "—", "bpm");
        card(sb, "平均血氧", cSpo2 > 0 ? fmt1(sumSpo2 / cSpo2) + "%" : "—", "");
        card(sb, "平均腕温", cTemp > 0 ? fmt2(sumTemp / cTemp) + "°C" : "—", "");
        card(sb, "平均呼吸", cResp > 0 ? fmt1(sumResp / cResp) : "—", "次/分");
        sb.append("</div>");

        // ---------------- 步数柱状图
        double[] sv = new double[n];
        String[] labels = new String[n];
        for (int i = 0; i < n; i++) {
            int s = sum(steps[i]); if (s == 0) s = fallbackSteps[i];
            sv[i] = s;
            labels[i] = dates.get(i).substring(5);
        }
        sb.append("<div class='sec'><h2>每日步数</h2>").append(bars(labels, sv, "#1e88e5")).append("</div>");

        // ---------------- 睡眠
        sb.append("<div class='sec'><h2>睡眠结构（每行一天，满格 10 小时）</h2>");
        boolean anySleep = false;
        for (int i = 0; i < n; i++) {
            double tot = sleepTotal(sleep[i]);
            if (tot <= 0) continue;
            anySleep = true;
            sb.append("<div class='srow'><span class='lab'>").append(dates.get(i).substring(5)).append("</span><div class='track'>");
            // 画顺序：核心、深睡、REM、未分类、清醒、卧床
            int[] order = {3, 4, 5, 1, 2, 0};
            for (int st : order) {
                double pct = sleep[i][st] / 600.0 * 100.0;
                if (pct <= 0) continue;
                sb.append(String.format(Locale.US, "<i style='width:%.1f%%;background:%s' title='%s'></i>",
                        Math.min(pct, 100), STAGE_COLORS[st], STAGE_NAMES[st]));
            }
            sb.append("</div><span class='val'>").append(hm(tot)).append("</span></div>");
        }
        if (!anySleep) sb.append("<div class='sub'>暂无睡眠数据（需要佩戴手表入睡并开启睡眠跟踪）</div>");
        sb.append("<div class='legend'>");
        int[] legend = {4, 3, 5, 2, 0};
        for (int st : legend) {
            sb.append("<span class='dot' style='background:").append(STAGE_COLORS[st]).append("'></span>").append(STAGE_NAMES[st]);
        }
        sb.append("</div></div>");

        // ---------------- 心率（最近有数据的一天，24 小时）
        int hrDay = -1;
        for (int i = n - 1; i >= 0; i--) {
            for (int h = 0; h < 24; h++) if (hrh[i][0][h] > 0) { hrDay = i; break; }
            if (hrDay >= 0) break;
        }
        sb.append("<div class='sec'><h2>小时平均心率").append(hrDay >= 0 ? "（" + dates.get(hrDay) + "）" : "").append("</h2>");
        if (hrDay < 0) {
            sb.append("<div class='sub'>暂无心率数据</div>");
        } else {
            List<double[]> pts = new ArrayList<>();
            for (int h = 0; h < 24; h++) if (hrh[hrDay][0][h] > 0) pts.add(new double[]{h, hrh[hrDay][0][h]});
            sb.append(lineChart(pts, 40, 150, 24, "#e53935",
                    new double[]{0, 6, 12, 18, 24}, new String[]{"0时", "6时", "12时", "18时", "24时"}));
        }
        sb.append("</div>");

        // ---------------- 血氧 / 腕温 / 呼吸
        sb.append("<div class='sec'><h2>血氧 SpO₂ (%)</h2>").append(rangeChart(db, "spo2", dates, 86, 100, "#00897b", 1, 0)).append("</div>");
        sb.append("<div class='sec'><h2>腕温 (°C)</h2>").append(rangeChart(db, "temp", dates, 35.2, 37.8, "#ef6c00", 2, 1)).append("</div>");
        sb.append("<div class='sec'><h2>呼吸频率 (次/分)</h2>").append(rangeChart(db, "resp", dates, 8, 26, "#6a1b9a", 1, 0)).append("</div>");

        // ---------------- 明细表
        sb.append("<div class='sec'><h2>每日明细</h2><div class='scroll'><table><tr><th>日期</th><th>步数</th><th>千卡</th>")
          .append("<th>距离km</th><th>心率</th><th>睡眠</th><th>血氧</th><th>腕温</th><th>呼吸</th><th>锻炼分</th><th>站立时</th></tr>");
        for (int i = n - 1; i >= 0; i--) {
            int s = sum(steps[i]); if (s == 0) s = fallbackSteps[i];
            double sl = sleepTotal(sleep[i]);
            int hrAvg = 0, hrC = 0;
            for (int h = 0; h < 24; h++) if (hrh[i][0][h] > 0) { hrAvg += hrh[i][0][h]; hrC++; }
            sb.append("<tr><td>").append(dates.get(i).substring(5)).append("</td>")
              .append("<td>").append(s > 0 ? String.valueOf(s) : "—").append("</td>")
              .append("<td>").append(sum(kcal[i]) > 0 ? String.valueOf(sum(kcal[i])) : "—").append("</td>")
              .append("<td>").append(sum(dist[i]) > 0 ? fmt1(sum(dist[i]) / 1000.0) : "—").append("</td>")
              .append("<td>").append(hrC > 0 ? String.valueOf(hrAvg / hrC) : "—").append("</td>")
              .append("<td>").append(sl > 0 ? hm(sl) : "—").append("</td>")
              .append("<td>").append(spo2[i][0] > 0 ? fmt1(spo2[i][1]) : "—").append("</td>")
              .append("<td>").append(temp[i][0] > 0 ? fmt2(temp[i][1]) : "—").append("</td>")
              .append("<td>").append(resp[i][0] > 0 ? fmt1(resp[i][1]) : "—").append("</td>")
              .append("<td>").append(ring[i][0] > 0 ? String.valueOf(ring[i][0]) : "—").append("</td>")
              .append("<td>").append(ring[i][1] > 0 ? String.valueOf(ring[i][1]) : "—").append("</td></tr>");
        }
        sb.append("</table></div></div>");

        sb.append("<div class='sub' style='text-align:center;margin:16px 0'>WatchBridge · 本地生成</div></body></html>");
        return sb.toString();
    }

    // ------------------------------------------------------------------ 图表

    private static String rangeChart(Db db, String table, List<String> dates, double minY, double maxY,
                                     String color, int decimals, int axisDays) {
        int n = dates.size();
        List<double[]> all = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            for (double[] p : db.points(table, dates.get(i))) {
                all.add(new double[]{i * 1440.0 + p[0], p[1]});
            }
        }
        if (all.isEmpty()) return "<div class='sub'>暂无数据</div>";
        double[] xs = new double[all.size()], ys = new double[all.size()];
        for (int i = 0; i < all.size(); i++) { xs[i] = all.get(i)[0]; ys[i] = all.get(i)[1]; }
        List<Double> tx = new ArrayList<>();
        List<String> tl = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            tx.add(i * 1440.0);
            tl.add(dates.get(i).substring(5));
        }
        tx.add(n * 1440.0);
        tl.add("");
        double[] ta = new double[tx.size()];
        for (int i = 0; i < ta.length; i++) ta[i] = tx.get(i);
        String svg = lineChart(xs, ys, minY, maxY, n * 1440.0, color, ta, tl.toArray(new String[0]));
        return svg + "<div class='sub'>共 " + all.size() + " 个样本</div>";
    }

    private static String bars(String[] labels, double[] values, String color) {
        double max = 1;
        for (double v : values) max = Math.max(max, v);
        int w = 640, h = 190;
        double gap = 10, baseY = h - 22;
        int n = values.length;
        double bw = (w - gap * (n + 1)) / n;
        StringBuilder sb = new StringBuilder();
        sb.append("<svg viewBox='0 0 ").append(w).append(" ").append(h).append("' width='100%' style='max-height:200px'>");
        sb.append(String.format(Locale.US, "<line x1='0' y1='%.1f' x2='%d' y2='%.1f' stroke='#e0e0e0'/>", baseY, w, baseY));
        for (int i = 0; i < n; i++) {
            double bh = values[i] / max * (baseY - 20);
            double x = gap + i * (bw + gap);
            double y = baseY - bh;
            sb.append(String.format(Locale.US, "<rect x='%.1f' y='%.1f' width='%.1f' height='%.1f' rx='5' fill='%s'/>",
                    x, y, bw, Math.max(bh, 1.5), color));
            sb.append(String.format(Locale.US, "<text x='%.1f' y='%.1f' font-size='11' text-anchor='middle' fill='#444'>%s</text>",
                    x + bw / 2, y - 4, fmt0(values[i])));
            sb.append(String.format(Locale.US, "<text x='%.1f' y='%.1f' font-size='11' text-anchor='middle' fill='#888'>%s</text>",
                    x + bw / 2, h - 6, labels[i]));
        }
        sb.append("</svg>");
        return sb.toString();
    }

    /** 折线图：xs/ys 为数据点，maxX 为横轴最大值。 */
    private static String lineChart(List<double[]> pts, double minY, double maxY, double maxX,
                                    String color, double[] tickX, String[] tickL) {
        double[] xs = new double[pts.size()], ys = new double[pts.size()];
        for (int i = 0; i < pts.size(); i++) { xs[i] = pts.get(i)[0]; ys[i] = pts.get(i)[1]; }
        return lineChart(xs, ys, minY, maxY, maxX, color, tickX, tickL);
    }

    private static String lineChart(double[] xs, double[] ys, double minY, double maxY, double maxX,
                                    String color, double[] tickX, String[] tickL) {
        if (xs.length == 0) return "<div class='sub'>暂无数据</div>";
        int w = 640, h = 190;
        double left = 36, right = 10, top = 10, bottom = 22;
        double pw = w - left - right, ph = h - top - bottom;
        StringBuilder sb = new StringBuilder();
        sb.append("<svg viewBox='0 0 ").append(w).append(" ").append(h).append("' width='100%' style='max-height:200px'>");
        for (int g = 0; g <= 2; g++) {
            double y = top + ph * g / 2.0;
            double val = maxY - (maxY - minY) * g / 2.0;
            sb.append(String.format(Locale.US, "<line x1='%.1f' y1='%.1f' x2='%.1f' y2='%.1f' stroke='#eee'/>", left, y, w - right, y));
            sb.append(String.format(Locale.US, "<text x='%.1f' y='%.1f' font-size='10' fill='#999' text-anchor='end'>%s</text>",
                    left - 5, y + 3, fmtAuto(val)));
        }
        // 折线（点间隔超过总量 20% 则断开）
        StringBuilder seg = new StringBuilder();
        double lastX = -1;
        for (int i = 0; i < xs.length; i++) {
            double x = left + (xs[i] / maxX) * pw;
            double y = top + (1 - (ys[i] - minY) / (maxY - minY)) * ph;
            y = Math.max(top, Math.min(top + ph, y));
            if (lastX >= 0 && xs[i] - lastX > maxX * 0.2) {
                if (seg.length() > 0) sb.append("<polyline fill='none' stroke='").append(color)
                        .append("' stroke-width='2' points='").append(seg.toString().trim()).append("'/>");
                seg.setLength(0);
            }
            seg.append(String.format(Locale.US, "%.1f,%.1f ", x, y));
            lastX = xs[i];
            if (xs.length <= 120) {
                sb.append(String.format(Locale.US, "<circle cx='%.1f' cy='%.1f' r='2' fill='%s'/>", x, y, color));
            }
        }
        if (seg.length() > 0) sb.append("<polyline fill='none' stroke='").append(color)
                .append("' stroke-width='2' points='").append(seg.toString().trim()).append("'/>");
        if (tickX != null) {
            for (int i = 0; i < tickX.length; i++) {
                double x = left + (tickX[i] / maxX) * pw;
                sb.append(String.format(Locale.US, "<text x='%.1f' y='%.1f' font-size='10' fill='#888' text-anchor='middle'>%s</text>",
                        x, h - 6, tickL[i]));
            }
        }
        sb.append("</svg>");
        return sb.toString();
    }

    // ------------------------------------------------------------------ 小工具

    private static void card(StringBuilder sb, String label, String value, String unit) {
        sb.append("<div class='card'><span>").append(label).append("</span><b>").append(value).append("</b>");
        if (!unit.isEmpty()) sb.append("<span>").append(unit).append("</span>");
        sb.append("</div>");
    }

    private static int sum(int[] a) {
        int s = 0;
        for (int v : a) s += v;
        return s;
    }

    private static double sleepTotal(double[] m) {
        double asleep = m[1] + m[3] + m[4] + m[5];
        return asleep > 0 ? asleep : m[0];
    }

    private static String hm(double minutes) {
        int total = (int) Math.round(minutes);
        return (total / 60) + "小时" + String.format(Locale.US, "%02d", total % 60) + "分";
    }

    private static String fmt0(double v) { return String.valueOf(Math.round(v)); }
    private static String fmt1(double v) { return String.format(Locale.US, "%.1f", v); }
    private static String fmt2(double v) { return String.format(Locale.US, "%.2f", v); }

    private static String fmtAuto(double v) {
        return Math.abs(v - Math.rint(v)) < 0.05 ? String.valueOf(Math.round(v)) : String.format(Locale.US, "%.1f", v);
    }
}
