package com.tom.watchbridge;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** 本地数据库（不上传任何数据）：接收手表消息并落库，供报表查询。 */
public class Db extends SQLiteOpenHelper {
    private static final String NAME = "watchbridge.db";
    private static final int VERSION = 1;
    private static Db instance;

    public static synchronized Db get(Context c) {
        if (instance == null) instance = new Db(c.getApplicationContext());
        return instance;
    }

    private Db(Context c) {
        super(c, NAME, null, VERSION);
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS hist(day TEXT NOT NULL, k TEXT NOT NULL, h INTEGER NOT NULL, v INTEGER NOT NULL, PRIMARY KEY(day,k,h))");
        db.execSQL("CREATE TABLE IF NOT EXISTS hrh(day TEXT NOT NULL, h INTEGER NOT NULL, avg INTEGER, mn INTEGER, mx INTEGER, PRIMARY KEY(day,h))");
        db.execSQL("CREATE TABLE IF NOT EXISTS spo2(ts INTEGER PRIMARY KEY, v REAL)");
        db.execSQL("CREATE TABLE IF NOT EXISTS temp(ts INTEGER PRIMARY KEY, v REAL)");
        db.execSQL("CREATE TABLE IF NOT EXISTS resp(ts INTEGER PRIMARY KEY, v REAL)");
        db.execSQL("CREATE TABLE IF NOT EXISTS sleep(day TEXT NOT NULL, s INTEGER NOT NULL, e INTEGER NOT NULL, stage INTEGER NOT NULL, PRIMARY KEY(day,s,stage))");
        db.execSQL("CREATE TABLE IF NOT EXISTS ring(day TEXT PRIMARY KEY, ex INTEGER, stand INTEGER)");
        db.execSQL("CREATE TABLE IF NOT EXISTS hr(ts INTEGER PRIMARY KEY, v INTEGER)");
        db.execSQL("CREATE TABLE IF NOT EXISTS day(day TEXT PRIMARY KEY, steps INTEGER, kcal INTEGER, m INTEGER, hr INTEGER)");
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) { }

    private final SimpleDateFormat dayFmt = new SimpleDateFormat("yyyy-MM-dd", Locale.US);

    public synchronized String dayKey(long millis) {
        return dayFmt.format(new Date(millis));
    }

    public synchronized long dayStartSec(String day) {
        try {
            return dayFmt.parse(day).getTime() / 1000L;
        } catch (Exception e) {
            return System.currentTimeMillis() / 1000L / 86400L * 86400L;
        }
    }

    /** 今天往前 n 天的日期键（含今天），从旧到新。 */
    public synchronized List<String> recentDays(int n) {
        List<String> out = new ArrayList<>();
        long now = System.currentTimeMillis();
        for (int i = n - 1; i >= 0; i--) out.add(dayKey(now - i * 86400000L));
        return out;
    }

    // ------------------------------------------------------------------ 入库

    /** 处理一条手表消息；返回给界面显示的简短说明，非数据消息返回 null。 */
    public String ingest(JSONObject o) {
        String t = o.optString("t");
        try {
            SQLiteDatabase db = getWritableDatabase();
            switch (t) {
                case "hr": {
                    int v = o.optInt("v");
                    if (v <= 0) return null;
                    ContentValues cv = new ContentValues();
                    cv.put("ts", o.optLong("ts", System.currentTimeMillis() / 1000L));
                    cv.put("v", v);
                    db.insertWithOnConflict("hr", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
                    return null;
                }
                case "sum": {
                    long ts = o.optLong("ts", System.currentTimeMillis() / 1000L);
                    ContentValues cv = new ContentValues();
                    cv.put("day", dayKey(ts * 1000L));
                    cv.put("steps", o.optInt("steps"));
                    cv.put("kcal", o.optInt("kcal"));
                    cv.put("m", o.optInt("m"));
                    cv.put("hr", o.optInt("hr"));
                    db.insertWithOnConflict("day", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
                    return "今日汇总";
                }
                case "hist": {
                    String day = o.optString("day");
                    String k = o.optString("k");
                    JSONArray h = o.optJSONArray("h");
                    if (h == null || day.isEmpty()) return null;
                    db.beginTransaction();
                    try {
                        for (int i = 0; i < h.length() && i < 24; i++) {
                            ContentValues cv = new ContentValues();
                            cv.put("day", day);
                            cv.put("k", k);
                            cv.put("h", i);
                            cv.put("v", h.optInt(i));
                            db.insertWithOnConflict("hist", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
                        }
                        db.setTransactionSuccessful();
                    } finally {
                        db.endTransaction();
                    }
                    return "小时 " + k + " " + day;
                }
                case "hrh": {
                    String day = o.optString("day");
                    JSONArray avg = o.optJSONArray("avg"), mn = o.optJSONArray("min"), mx = o.optJSONArray("max");
                    if (avg == null || mn == null || mx == null || day.isEmpty()) return null;
                    db.beginTransaction();
                    try {
                        for (int i = 0; i < avg.length() && i < 24; i++) {
                            ContentValues cv = new ContentValues();
                            cv.put("day", day);
                            cv.put("h", i);
                            cv.put("avg", avg.optInt(i));
                            cv.put("mn", mn.optInt(i));
                            cv.put("mx", mx.optInt(i));
                            db.insertWithOnConflict("hrh", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
                        }
                        db.setTransactionSuccessful();
                    } finally {
                        db.endTransaction();
                    }
                    return "小时心率 " + day;
                }
                case "spo2":
                case "temp":
                case "resp": {
                    String day = o.optString("day");
                    JSONArray arr = o.optJSONArray("v");
                    if (arr == null || day.isEmpty()) return null;
                    long base = dayStartSec(day);
                    db.beginTransaction();
                    try {
                        for (int i = 0; i < arr.length(); i++) {
                            JSONArray p = arr.optJSONArray(i);
                            if (p == null || p.length() < 2) continue;
                            ContentValues cv = new ContentValues();
                            cv.put("ts", base + p.optLong(0) * 60L);
                            cv.put("v", p.optDouble(1));
                            db.insertWithOnConflict(t, null, cv, SQLiteDatabase.CONFLICT_REPLACE);
                        }
                        db.setTransactionSuccessful();
                    } finally {
                        db.endTransaction();
                    }
                    return t + " " + day + " " + arr.length() + " 条";
                }
                case "sleep": {
                    String day = o.optString("day");
                    JSONArray arr = o.optJSONArray("s");
                    if (arr == null || day.isEmpty()) return null;
                    long base = dayStartSec(day);
                    db.beginTransaction();
                    try {
                        for (int i = 0; i < arr.length(); i++) {
                            JSONArray p = arr.optJSONArray(i);
                            if (p == null || p.length() < 3) continue;
                            ContentValues cv = new ContentValues();
                            cv.put("day", day);
                            cv.put("s", base + p.optLong(0) * 60L);
                            cv.put("e", base + p.optLong(1) * 60L);
                            cv.put("stage", p.optInt(2));
                            db.insertWithOnConflict("sleep", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
                        }
                        db.setTransactionSuccessful();
                    } finally {
                        db.endTransaction();
                    }
                    return "睡眠 " + day + " " + arr.length() + " 段";
                }
                case "ring": {
                    String day = o.optString("day");
                    if (day.isEmpty()) return null;
                    ContentValues cv = new ContentValues();
                    cv.put("day", day);
                    cv.put("ex", o.optInt("ex"));
                    cv.put("stand", o.optInt("stand"));
                    db.insertWithOnConflict("ring", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
                    return "活动环 " + day;
                }
                case "hist_done":
                    return "历史回填完成 (" + o.optInt("days") + " 天)";
                default:
                    return null;
            }
        } catch (Exception e) {
            return "入库失败: " + e;
        }
    }

    // ------------------------------------------------------------------ 查询（报表用）

    /** 某天某指标 24 小时的值。 */
    public int[] hist(String day, String k) {
        int[] out = new int[24];
        Cursor c = getReadableDatabase().rawQuery("SELECT h, v FROM hist WHERE day=? AND k=?", new String[]{day, k});
        try {
            while (c.moveToNext()) {
                int h = c.getInt(0);
                if (h >= 0 && h < 24) out[h] = c.getInt(1);
            }
        } finally { c.close(); }
        return out;
    }

    /** 某天 24 小时心率：返回 [3][24] = avg / min / max。 */
    public int[][] hrh(String day) {
        int[][] out = new int[3][24];
        Cursor c = getReadableDatabase().rawQuery("SELECT h, avg, mn, mx FROM hrh WHERE day=?", new String[]{day});
        try {
            while (c.moveToNext()) {
                int h = c.getInt(0);
                if (h < 0 || h >= 24) continue;
                out[0][h] = c.getInt(1);
                out[1][h] = c.getInt(2);
                out[2][h] = c.getInt(3);
            }
        } finally { c.close(); }
        return out;
    }

    /** 某张稀疏表（spo2/temp/resp）某天的统计：{count, avg, min, max}。 */
    public double[] stats(String table, String day) {
        long a = dayStartSec(day), b = a + 86400L;
        Cursor c = getReadableDatabase().rawQuery(
                "SELECT COUNT(*), AVG(v), MIN(v), MAX(v) FROM " + table + " WHERE ts>=? AND ts<?",
                new String[]{String.valueOf(a), String.valueOf(b)});
        try {
            if (c.moveToFirst() && c.getInt(0) > 0) {
                return new double[]{c.getInt(0), c.getDouble(1), c.getDouble(2), c.getDouble(3)};
            }
        } finally { c.close(); }
        return new double[]{0, 0, 0, 0};
    }

    /** 某张稀疏表某天的点列：{minuteOfDay, value}。 */
    public List<double[]> points(String table, String day) {
        long a = dayStartSec(day);
        List<double[]> out = new ArrayList<>();
        Cursor c = getReadableDatabase().rawQuery(
                "SELECT ts, v FROM " + table + " WHERE ts>=? AND ts<? ORDER BY ts",
                new String[]{String.valueOf(a), String.valueOf(a + 86400L)});
        try {
            while (c.moveToNext()) out.add(new double[]{(c.getLong(0) - a) / 60.0, c.getDouble(1)});
        } finally { c.close(); }
        return out;
    }

    /** 某天睡眠各阶段分钟数：下标即阶段 0 卧床 1 未分类 2 清醒 3 核心 4 深睡 5 REM。 */
    public double[] sleepMinutes(String day) {
        double[] out = new double[6];
        Cursor c = getReadableDatabase().rawQuery(
                "SELECT stage, SUM(e - s) FROM sleep WHERE day=? GROUP BY stage", new String[]{day});
        try {
            while (c.moveToNext()) {
                int st = c.getInt(0);
                if (st >= 0 && st < 6) out[st] = c.getDouble(1) / 60.0;
            }
        } finally { c.close(); }
        return out;
    }

    /** 活动环：{锻炼分钟, 站立小时}。 */
    public int[] ring(String day) {
        Cursor c = getReadableDatabase().rawQuery("SELECT ex, stand FROM ring WHERE day=?", new String[]{day});
        try {
            if (c.moveToFirst()) return new int[]{c.getInt(0), c.getInt(1)};
        } finally { c.close(); }
        return new int[]{0, 0};
    }

    /** 当日汇总行：{steps, kcal, m, hr}。 */
    public int[] dayRow(String day) {
        Cursor c = getReadableDatabase().rawQuery("SELECT steps, kcal, m, hr FROM day WHERE day=?", new String[]{day});
        try {
            if (c.moveToFirst()) return new int[]{c.getInt(0), c.getInt(1), c.getInt(2), c.getInt(3)};
        } finally { c.close(); }
        return new int[]{0, 0, 0, 0};
    }

    public int count(String table) {
        Cursor c = getReadableDatabase().rawQuery("SELECT COUNT(*) FROM " + table, null);
        try {
            if (c.moveToFirst()) return c.getInt(0);
        } finally { c.close(); }
        return 0;
    }
}
