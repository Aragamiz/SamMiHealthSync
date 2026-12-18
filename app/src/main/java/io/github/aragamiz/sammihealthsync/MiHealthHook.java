package io.github.aragamiz.sammihealthsync;

import android.app.Application;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.os.Bundle;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.lang.reflect.Array;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

public final class MiHealthHook {
    private static final String PROVIDER_CLASS = "com.xiaomi.fitness.dataprovider.DataContentProvider";
    private static final String RECORDER_CLASS = "com.xiaomi.fit.fitness.impl.FitnessDataRecorderImpl";
    private static final String DB_UPDATER_CLASS = "com.xiaomi.fit.fitness.remote.FitnessDBDataUpdater";
    private static final String SUMMARY_SYNC_CLASS = "com.xiaomi.fitness.aggregation.summary.SummarySyncManager";
    private static final String HEALTHKIT_CTRL_CLASS = "com.xiaomi.fit.fitness.persist.db.utils.HealthKitDataController";
    private static final String SPORT_REPORT_CLASS = "com.xiaomi.fit.data.common.data.sport.SportBasicReport";
    private static final String FITNESS_DATA_ID_BUILDER_CLASS = "com.xiaomi.fit.data.common.data.mi.FitnessDataId$Builder";
    private static final String ITEM_PKG = "com.xiaomi.fit.fitness.export.data.item";
    private static final String SLEEP_STATE_ITEM_CLASS = "com.xiaomi.fit.data.common.data.daily.SleepStateItem";

    private static volatile Application sApp;
    private static volatile ClassLoader sLoader;
    private static final ScheduledExecutorService sPokeScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "SMHS-SummaryPoke");
        t.setDaemon(true);
        return t;
    });

    private MiHealthHook() {}

    public static void install(XC_LoadPackage.LoadPackageParam lpparam) {
        sLoader = lpparam.classLoader;
        try {
            XposedHelpers.findAndHookMethod(
                    Application.class,
                    "onCreate",
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            if (sApp == null && param.thisObject instanceof Application) {
                                sApp = (Application) param.thisObject;
                            }
                        }
                    });
        } catch (Throwable t) {
            log("hook Application.onCreate failed: " + t);
        }

        if (!SyncContract.PROC_MIHEALTH_DEVICE.equals(lpparam.processName)) {
            return;
        }

        try {
            Class<?> providerCls = XposedHelpers.findClassIfExists(PROVIDER_CLASS, lpparam.classLoader);
            if (providerCls == null) {
                log("DataContentProvider not found in " + lpparam.processName);
                return;
            }
            XposedHelpers.findAndHookMethod(
                    providerCls,
                    "call",
                    String.class,
                    String.class,
                    Bundle.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            String method = (String) param.args[0];
                            String arg = (String) param.args[1];
                            if (SyncContract.METHOD_MIHEALTH_IMPORT.equals(method)) {
                                param.setResult(handleImport(arg));
                            } else if (SyncContract.METHOD_MIHEALTH_EXPORT.equals(method)) {
                                param.setResult(handleExport(arg));
                            } else if (SyncContract.METHOD_MIHEALTH_VIRTUAL_DEV.equals(method)) {
                                param.setResult(handleVirtualDevice(arg));
                            }
                        }
                    });
            log("MiHealthHook armed in " + lpparam.processName);
        } catch (Throwable t) {
            log("hook DataContentProvider.call failed: " + t);
        }
    }

    private static Bundle handleVirtualDevice(String argJson) {
        try {
            JSONObject arg = argJson != null && !argJson.isEmpty() ? new JSONObject(argJson) : new JSONObject();
            boolean enable = arg.optBoolean("virtualWatchEnabled", true);
            String watchName = arg.optString("virtualWatchName", "Galaxy Watch").trim();
            if (watchName.isEmpty()) watchName = "Galaxy Watch";
            String msg = ensureVirtualWatchDevice(enable, watchName);
            return makeBundle(true, msg);
        } catch (Throwable t) {
            log("handleVirtualDevice error: " + t);
            return makeBundle(false, "虚拟设备操作失败: " + t.getMessage());
        }
    }

    private static String ensureVirtualWatchDevice(boolean enable, String watchName) {
        Context ctx = sApp;
        File dbFile = ctx != null
                ? ctx.getDatabasePath("device_db")
                : new File("/data/data/" + SyncContract.PKG_MIHEALTH + "/databases/device_db");
        if (!dbFile.exists()) return "device_db 不存在";
        SQLiteDatabase db = null;
        try {
            db = SQLiteDatabase.openDatabase(dbFile.getAbsolutePath(), null, SQLiteDatabase.OPEN_READWRITE);
            if (!enable) {
                int del = db.delete("device", "did = ?", new String[]{SyncContract.MI_VIRTUAL_SID});
                return "已移除虚拟手表设备 (deleted=" + del + ")";
            }
            ContentValues cv = new ContentValues();
            cv.put("did", SyncContract.MI_VIRTUAL_SID);
            cv.put("productId", 0);
            cv.put("model", SyncContract.MI_VIRTUAL_MODEL);
            cv.put("name", watchName);
            cv.put("extraValues", "");
            cv.put("identifier", SyncContract.MI_VIRTUAL_SID);
            cv.put("alias", watchName);
            cv.put("status", 2);
            cv.put("detail", "");
            cv.put("uploaded", 1);
            cv.put("createTime", System.currentTimeMillis() * 1_000_000L);
            long rowId = db.insertWithOnConflict("device", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
            return "虚拟手表已注册: " + watchName + " (sid=" + SyncContract.MI_VIRTUAL_SID + ", row=" + rowId + ")";
        } finally {
            if (db != null) try { db.close(); } catch (Throwable ignored) {}
        }
    }

    // ---------- Export: Mi Health -> Samsung Health (M2S) ----------

    private static Bundle handleExport(String argJson) {
        try {
            JSONObject arg = argJson != null && !argJson.isEmpty() ? new JSONObject(argJson) : new JSONObject();
            Set<String> cats = parseCategories(arg.optString("categories", ""));
            int lookbackDays = Math.max(1, arg.optInt("lookbackDays", 30));
            long nowMs = System.currentTimeMillis();
            long cutoffSec = (nowMs / 1000L) - (lookbackDays * 86400L);

            File dbFile = findFitnessDataDb();
            if (dbFile == null || !dbFile.exists()) {
                return makeBundle(false, "未找到小米运动健康 fitness_data 数据库");
            }

            JSONObject out = new JSONObject();
            out.put("generatedAtSec", nowMs / 1000L);
            out.put("tzOffsetSec", TimeZone.getDefault().getOffset(nowMs) / 1000);

            int total = 0;
            StringBuilder summary = new StringBuilder();
            SQLiteDatabase db = SQLiteDatabase.openDatabase(dbFile.getAbsolutePath(), null, SQLiteDatabase.OPEN_READONLY);
            try {
                if (cats.contains("weight")) {
                    JSONArray arr = queryWeight(db, cutoffSec);
                    out.put("weight", arr);
                    total += arr.length();
                    summary.append("体重=").append(arr.length()).append(" ");
                }
                if (cats.contains("steps")) {
                    JSONArray arr = querySteps(db, cutoffSec);
                    out.put("steps", arr);
                    total += arr.length();
                    summary.append("步数=").append(arr.length()).append(" ");
                }
                if (cats.contains("hr")) {
                    JSONArray arr = queryHr(db, cutoffSec);
                    out.put("hr", arr);
                    total += arr.length();
                    summary.append("心率=").append(arr.length()).append(" ");
                }
                if (cats.contains("spo2")) {
                    JSONArray arr = querySpo2(db, cutoffSec);
                    out.put("spo2", arr);
                    total += arr.length();
                    summary.append("血氧=").append(arr.length()).append(" ");
                }
                if (cats.contains("stress")) {
                    JSONArray arr = queryStress(db, cutoffSec);
                    out.put("stress", arr);
                    total += arr.length();
                    summary.append("压力=").append(arr.length()).append(" ");
                }
                if (cats.contains("sleep")) {
                    JSONArray arr = querySleep(db, cutoffSec);
                    out.put("sleep", arr);
                    total += arr.length();
                    summary.append("睡眠=").append(arr.length()).append(" ");
                }
                if (cats.contains("activity")) {
                    JSONArray arr = queryValidStand(db, cutoffSec);
                    out.put("validStand", arr);
                    JSONArray fl = queryFloors(db, cutoffSec);
                    out.put("floors", fl);
                    total += arr.length() + fl.length();
                    summary.append("站立=").append(arr.length()).append(" 楼层=").append(fl.length()).append(" ");
                }
                if (cats.contains("exercise")) {
                    JSONArray arr = queryExercises(db, cutoffSec);
                    out.put("exercise", arr);
                    total += arr.length();
                    summary.append("运动=").append(arr.length()).append(" ");
                }
            } finally {
                db.close();
            }

            File workDir = new File(SyncContract.MIHEALTH_WORK_DIR);
            if (!workDir.exists()) workDir.mkdirs();
            writeText(new File(workDir, SyncContract.FILE_M2S_QUEUE), out.toString());

            Bundle b = makeBundle(true, "小米导出完成 (共 " + total + " 条): " + summary.toString().trim());
            b.putInt("record_count", total);
            return b;
        } catch (Throwable t) {
            log("handleExport error: " + t);
            return makeBundle(false, "小米导出失败: " + t.getMessage());
        }
    }

    private static File findFitnessDataDb() {
        File root = new File("/data/data/" + SyncContract.PKG_MIHEALTH + "/databases");
        File[] children = root.listFiles();
        if (children == null) return null;
        File best = null;
        long bestMtime = -1L;
        for (File uidDir : children) {
            if (!uidDir.isDirectory()) continue;
            File[] regionDirs = uidDir.listFiles();
            if (regionDirs == null) continue;
            for (File rDir : regionDirs) {
                File f = new File(rDir, "fitness_data");
                if (f.isFile() && f.lastModified() > bestMtime) {
                    best = f;
                    bestMtime = f.lastModified();
                }
            }
        }
        return best;
    }

    private static JSONArray queryWeight(SQLiteDatabase db, long cutoffSec) {
        JSONArray arr = new JSONArray();
        String sql = "SELECT time, weight, bmi, bodyFatRate, moistureRate, boneMass, basalMetabolism, muscleMass, proteinRate, visceralFat, zoneOffsetInSec, value " +
                "FROM weight_item_record WHERE sid != ? AND isDeleted = 0 AND time >= ? ORDER BY time ASC";
        try (Cursor c = db.rawQuery(sql, new String[]{SyncContract.MI_VIRTUAL_SID, String.valueOf(cutoffSec)})) {
            while (c.moveToNext()) {
                double w = c.getDouble(1);
                if (w <= 10.0 || w > 350.0) continue;
                JSONObject o = new JSONObject();
                o.put("timeSec", c.getLong(0));
                o.put("weight", w);
                double bmi = c.isNull(2) ? 0.0 : c.getDouble(2);
                double bodyFat = c.isNull(3) ? 0.0 : c.getDouble(3);
                double waterRate = c.isNull(4) ? 0.0 : c.getDouble(4);
                double boneMass = c.isNull(5) ? 0.0 : c.getDouble(5);
                double bmr = c.isNull(6) ? 0.0 : c.getDouble(6);
                double colMuscle = c.isNull(7) ? 0.0 : c.getDouble(7);
                double protein = c.isNull(8) ? 0.0 : c.getDouble(8);
                double visceralFat = c.isNull(9) ? 0.0 : c.getDouble(9);
                int tz = c.isNull(10) ? 28800 : c.getInt(10);

                String rawVal = c.isNull(11) ? null : c.getString(11);
                JSONObject vj = (rawVal != null && rawVal.startsWith("{")) ? new JSONObject(rawVal) : new JSONObject();
                double skelKg = vj.optDouble("skeletal_muscle_mass", 0.0);
                double muscleKg = vj.optDouble("muscle_mass", 0.0);
                double muscleRate = vj.optDouble("muscle_rate", colMuscle);
                double moistureKg = vj.optDouble("body_moisture_mass", 0.0);
                double fatMass = vj.optDouble("fat_mass", 0.0);
                double fatFree = vj.optDouble("fat_free_body", 0.0);
                if (bodyFat <= 0) bodyFat = vj.optDouble("body_fat_rate", 0.0);
                if (waterRate <= 0) waterRate = vj.optDouble("moisture_rate", 0.0);
                if (moistureKg <= 0 && waterRate > 0) moistureKg = w * waterRate / 100.0;
                if (fatMass <= 0 && bodyFat > 0) fatMass = w * bodyFat / 100.0;
                if (fatFree <= 0 && fatMass > 0) fatFree = w - fatMass;

                o.put("bmi", bmi);
                o.put("bodyFat", bodyFat);
                o.put("fatMass", fatMass);
                o.put("fatFreeBody", fatFree);
                o.put("water", waterRate);
                o.put("waterRate", waterRate);
                o.put("bodyMoistureMass", moistureKg);
                o.put("boneMass", boneMass);
                o.put("bmr", bmr);
                o.put("skeletalMuscleMass", skelKg);
                o.put("muscleMassKg", muscleKg);
                o.put("muscleRate", muscleRate);
                o.put("muscleMass", skelKg > 0 ? skelKg : muscleKg);
                o.put("protein", protein);
                o.put("visceralFat", visceralFat);
                o.put("tzOffsetSec", tz);
                arr.put(o);
            }
        } catch (Throwable t) { log("queryWeight error: " + t); }
        return arr;
    }

    private static JSONArray querySteps(SQLiteDatabase db, long cutoffSec) {
        JSONArray arr = new JSONArray();
        String sql = "SELECT time, endTime, zoneOffsetInSec, value FROM step_record " +
                "WHERE sid != ? AND isDeleted = 0 AND time >= ? ORDER BY time ASC";
        try (Cursor c = db.rawQuery(sql, new String[]{SyncContract.MI_VIRTUAL_SID, String.valueOf(cutoffSec)})) {
            while (c.moveToNext()) {
                long t = c.getLong(0);
                long end = c.getLong(1);
                int tz = c.isNull(2) ? 28800 : c.getInt(2);
                String val = c.getString(3);
                if (val == null || val.isEmpty()) continue;
                JSONObject v = new JSONObject(val);
                int steps = v.optInt("steps", 0);
                if (steps <= 0) continue;
                JSONObject o = new JSONObject();
                o.put("startSec", t);
                o.put("endSec", end > t ? end : t + 60);
                o.put("count", steps);
                o.put("distance", v.optDouble("distance", 0.0));
                o.put("calories", v.optDouble("calories", 0.0));
                o.put("tzOffsetSec", tz);
                arr.put(o);
            }
        } catch (Throwable t) { log("querySteps error: " + t); }
        return arr;
    }

    private static JSONArray queryHr(SQLiteDatabase db, long cutoffSec) {
        JSONArray arr = new JSONArray();
        String sql = "SELECT time, zoneOffsetInSec, value FROM hr_record " +
                "WHERE sid != ? AND isDeleted = 0 AND key IN ('heart_rate','single_heart_rate') AND time >= ? ORDER BY time ASC";
        try (Cursor c = db.rawQuery(sql, new String[]{SyncContract.MI_VIRTUAL_SID, String.valueOf(cutoffSec)})) {
            while (c.moveToNext()) {
                long t = c.getLong(0);
                int tz = c.isNull(1) ? 28800 : c.getInt(1);
                String val = c.getString(2);
                if (val == null) continue;
                JSONObject v = new JSONObject(val);
                int bpm = v.optInt("bpm", 0);
                if (bpm < 25 || bpm > 240) continue;
                JSONObject o = new JSONObject();
                o.put("timeSec", t);
                o.put("bpm", bpm);
                o.put("tzOffsetSec", tz);
                arr.put(o);
            }
        } catch (Throwable t) { log("queryHr error: " + t); }
        return arr;
    }

    private static JSONArray querySpo2(SQLiteDatabase db, long cutoffSec) {
        JSONArray arr = new JSONArray();
        String sql = "SELECT time, zoneOffsetInSec, value FROM spo2_record " +
                "WHERE sid != ? AND isDeleted = 0 AND time >= ? ORDER BY time ASC";
        try (Cursor c = db.rawQuery(sql, new String[]{SyncContract.MI_VIRTUAL_SID, String.valueOf(cutoffSec)})) {
            while (c.moveToNext()) {
                long t = c.getLong(0);
                int tz = c.isNull(1) ? 28800 : c.getInt(1);
                String val = c.getString(2);
                if (val == null) continue;
                JSONObject v = new JSONObject(val);
                int spo2 = v.optInt("spo2", 0);
                if (spo2 < 50 || spo2 > 100) continue;
                JSONObject o = new JSONObject();
                o.put("timeSec", t);
                o.put("spo2", spo2);
                o.put("tzOffsetSec", tz);
                arr.put(o);
            }
        } catch (Throwable t) { log("querySpo2 error: " + t); }
        return arr;
    }

    private static JSONArray queryStress(SQLiteDatabase db, long cutoffSec) {
        JSONArray arr = new JSONArray();
        String sql = "SELECT time, zoneOffsetInSec, value FROM stress_record " +
                "WHERE sid != ? AND isDeleted = 0 AND time >= ? ORDER BY time ASC";
        try (Cursor c = db.rawQuery(sql, new String[]{SyncContract.MI_VIRTUAL_SID, String.valueOf(cutoffSec)})) {
            while (c.moveToNext()) {
                long t = c.getLong(0);
                int tz = c.isNull(1) ? 28800 : c.getInt(1);
                String val = c.getString(2);
                if (val == null) continue;
                JSONObject v = new JSONObject(val);
                int score = v.optInt("stress", -1);
                if (score < 0 || score > 100) continue;
                JSONObject o = new JSONObject();
                o.put("timeSec", t);
                o.put("score", score);
                o.put("tzOffsetSec", tz);
                arr.put(o);
            }
        } catch (Throwable t) { log("queryStress error: " + t); }
        return arr;
    }

    private static JSONArray querySleep(SQLiteDatabase db, long cutoffSec) {
        JSONArray arr = new JSONArray();
        String sql = "SELECT sid, time, zoneOffsetInSec, value FROM sleep_segment " +
                "WHERE sid != ? AND isDeleted = 0 AND time >= ? ORDER BY time ASC";
        try (Cursor c = db.rawQuery(sql, new String[]{SyncContract.MI_VIRTUAL_SID, String.valueOf(cutoffSec)})) {
            while (c.moveToNext()) {
                String sid = c.isNull(0) ? "" : c.getString(0);
                // Skip phone screen-usage fallback tracker (hlth.gen_* trace-only)
                if (sid.startsWith("hlth.gen_")) continue;
                int tz = c.isNull(2) ? 28800 : c.getInt(2);
                String val = c.getString(3);
                if (val == null) continue;
                JSONObject v = new JSONObject(val);
                int deep = v.optInt("sleep_deep_duration", 0);
                int light = v.optInt("sleep_light_duration", 0);
                int rem = v.optInt("sleep_rem_duration", 0);
                int trace = v.optInt("sleep_trace_duration", 0);
                if (deep == 0 && light == 0 && rem == 0 && trace > 0) continue;
                long bed = v.optLong("bedtime", v.optLong("device_bedtime", 0));
                long wake = v.optLong("wake_up_time", v.optLong("device_wake_up_time", c.getLong(1)));
                if (bed <= 0 || wake <= bed) continue;
                JSONObject o = new JSONObject();
                o.put("bedSec", bed);
                o.put("wakeSec", wake);
                o.put("tzOffsetSec", tz);
                o.put("deepMin", deep);
                o.put("lightMin", light);
                o.put("remMin", rem);
                o.put("sleepMin", v.optInt("duration", deep + light + rem));
                if (v.has("items")) o.put("items", v.optJSONArray("items"));
                arr.put(o);
            }
        } catch (Throwable t) { log("querySleep error: " + t); }
        return arr;
    }

    private static JSONArray queryFloors(SQLiteDatabase db, long cutoffSec) {
        JSONArray arr = new JSONArray();
        String sql = "SELECT time, zoneOffsetInSec, value FROM step_record " +
                "WHERE sid != ? AND key = 'floors' AND isDeleted = 0 AND time >= ? ORDER BY time ASC";
        try (Cursor c = db.rawQuery(sql, new String[]{SyncContract.MI_VIRTUAL_SID, String.valueOf(cutoffSec)})) {
            while (c.moveToNext()) {
                long t = c.getLong(0);
                int tz = c.isNull(1) ? 28800 : c.getInt(1);
                String val = c.getString(2);
                if (val == null || val.isEmpty()) continue;
                JSONObject v = new JSONObject(val);
                int floors = v.optInt("floors", 0);
                if (floors <= 0) continue;
                JSONObject o = new JSONObject();
                o.put("startSec", t);
                o.put("floors", floors);
                o.put("tzOffsetSec", tz);
                arr.put(o);
            }
        } catch (Throwable t) { log("queryFloors error: " + t); }
        return arr;
    }

    private static JSONArray queryExercises(SQLiteDatabase db, long cutoffSec) {
        JSONArray arr = new JSONArray();
        String sql = "SELECT time, zoneOffsetInSec, value FROM sport_report " +
                "WHERE sid != ? AND isDeleted = 0 AND time >= ? ORDER BY time ASC";
        try (Cursor c = db.rawQuery(sql, new String[]{SyncContract.MI_VIRTUAL_SID, String.valueOf(cutoffSec)})) {
            while (c.moveToNext()) {
                long t = c.getLong(0);
                int tz = c.isNull(1) ? 28800 : c.getInt(1);
                String val = c.getString(2);
                if (val == null || val.isEmpty()) continue;
                JSONObject v = new JSONObject(val);
                int dur = v.optInt("duration", 0);
                if (dur < 10) continue;
                long st = v.optLong("start_time", t);
                long en = v.optLong("end_time", st + dur);
                JSONObject o = new JSONObject();
                o.put("startSec", st);
                o.put("endSec", Math.max(en, st + dur));
                o.put("duration", dur);
                o.put("miSportType", v.optInt("sport_type", 8));
                o.put("calories", v.optInt("calories", 0));
                o.put("totalCal", v.optInt("total_cal", v.optInt("calories", 0)));
                o.put("distance", v.optInt("distance", 0));
                o.put("avgHr", v.optInt("avg_hrm", 0));
                o.put("maxHr", v.optInt("max_hrm", 0));
                o.put("minHr", v.optInt("min_hrm", 0));
                o.put("avgSpeedKmh", v.optDouble("avg_speed", 0.0));
                o.put("maxSpeedKmh", v.optDouble("max_speed", 0.0));
                o.put("avgCadence", v.optInt("avg_cadence", 0));
                o.put("maxCadence", v.optInt("max_cadence", 0));
                o.put("steps", v.optInt("steps", 0));
                o.put("strokes", v.optInt("stroke_count", 0));
                o.put("riseHeight", v.optDouble("rise_height", 0.0));
                o.put("fallHeight", v.optDouble("fall_height", 0.0));
                o.put("tzOffsetSec", tz);
                arr.put(o);
            }
        } catch (Throwable t) { log("queryExercises error: " + t); }
        return arr;
    }

    private static JSONArray queryValidStand(SQLiteDatabase db, long cutoffSec) {
        JSONArray arr = new JSONArray();
        String sql = "SELECT time, endTime, zoneOffsetInSec FROM stand_record " +
                "WHERE sid != ? AND isDeleted = 0 AND time >= ? ORDER BY time ASC";
        try (Cursor c = db.rawQuery(sql, new String[]{SyncContract.MI_VIRTUAL_SID, String.valueOf(cutoffSec)})) {
            while (c.moveToNext()) {
                JSONObject o = new JSONObject();
                o.put("startSec", c.getLong(0));
                o.put("endSec", c.getLong(1));
                o.put("tzOffsetSec", c.isNull(2) ? 28800 : c.getInt(2));
                arr.put(o);
            }
        } catch (Throwable t) { log("queryValidStand error: " + t); }
        return arr;
    }

    // ---------- Import: Samsung Health -> Mi Health (S2M) ----------

    private static Bundle handleImport(String argJson) {
        try {
            JSONObject arg = argJson != null && !argJson.isEmpty() ? new JSONObject(argJson) : new JSONObject();
            boolean virtualWatchEnabled = arg.optBoolean("virtualWatchEnabled", true);
            String watchName = arg.optString("virtualWatchName", "Galaxy Watch");
            if (virtualWatchEnabled) {
                try { ensureVirtualWatchDevice(true, watchName); } catch (Throwable ignored) {}
            }

            File qFile = new File(SyncContract.MIHEALTH_WORK_DIR, SyncContract.FILE_S2M_QUEUE);
            if (!qFile.exists()) return makeBundle(false, "未找到三星导出队列文件 s2m_queue.json");
            JSONObject q = new JSONObject(readText(qFile));
            int tzOffsetSec = q.optInt("tzOffsetSec", TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 1000);
            Object recorder = getRecorderInstance();
            if (recorder == null) return makeBundle(false, "无法获取 FitnessDataRecorderImpl 实例");

            StringBuilder summary = new StringBuilder();
            int total = 0;

            JSONArray sleepArr = q.optJSONArray("sleep");
            if (sleepArr != null && sleepArr.length() > 0) {
                int n = importSleep(recorder, sleepArr, tzOffsetSec);
                total += n; summary.append("睡眠=").append(n).append(" ");
            }
            JSONArray hrArr = q.optJSONArray("hr");
            if (hrArr != null && hrArr.length() > 0) {
                int n = importSimpleIntItem(recorder, "recordDailyHr", "HrItem", hrArr, "timeSec", "value", tzOffsetSec);
                total += n; summary.append("心率=").append(n).append(" ");
            }
            JSONArray spo2Arr = q.optJSONArray("spo2");
            if (spo2Arr != null && spo2Arr.length() > 0) {
                int n = importSimpleIntItem(recorder, "recordDailySpo2", "Spo2Item", spo2Arr, "timeSec", "value", tzOffsetSec);
                total += n; summary.append("血氧=").append(n).append(" ");
            }
            JSONArray stepArr = q.optJSONArray("steps");
            if (stepArr != null && stepArr.length() > 0) {
                int n = importSteps(recorder, stepArr, tzOffsetSec);
                total += n; summary.append("步数=").append(n).append(" ");
            }
            JSONArray calArr = q.optJSONArray("calories");
            if (calArr != null && calArr.length() > 0) {
                int n = importCalories(recorder, calArr, tzOffsetSec);
                total += n; summary.append("热量=").append(n).append(" ");
            }
            JSONArray stressArr = q.optJSONArray("stress");
            if (stressArr != null && stressArr.length() > 0) {
                int n = importSimpleIntItem(recorder, "recordDailyStress", "StressItem", stressArr, "timeSec", "score", tzOffsetSec);
                total += n; summary.append("压力=").append(n).append(" ");
            }
            JSONArray standArr = q.optJSONArray("validStand");
            if (standArr != null && standArr.length() > 0) {
                int n = importValidStand(recorder, standArr, tzOffsetSec);
                total += n; summary.append("站立=").append(n).append(" ");
            }
            JSONArray floorArr = q.optJSONArray("floors");
            if (floorArr != null && floorArr.length() > 0) {
                int n = importFloors(recorder, floorArr, tzOffsetSec);
                total += n; summary.append("楼层=").append(n).append(" ");
            }
            JSONArray stageArr = q.optJSONArray("activeStages");
            if (stageArr != null && stageArr.length() > 0) {
                int n = importActiveStages(recorder, stageArr, tzOffsetSec);
                total += n; summary.append("活动段=").append(n).append(" ");
            }
            JSONArray intArr = q.optJSONArray("intensity");
            if (intArr != null && intArr.length() > 0) {
                int n = importIntensity(recorder, intArr, tzOffsetSec);
                total += n; summary.append("强度=").append(n).append(" ");
            }
            JSONArray weightArr = q.optJSONArray("weight");
            if (weightArr != null && weightArr.length() > 0) {
                int n = importWeights(recorder, weightArr, tzOffsetSec);
                total += n; summary.append("体重=").append(n).append(" ");
            }
            JSONArray exArr = q.optJSONArray("exercise");
            if (exArr != null && exArr.length() > 0) {
                int n = importExercises(recorder, exArr, tzOffsetSec);
                total += n; summary.append("运动=").append(n).append(" ");
            }

            if (total > 0) {
                triggerSummaryRefresh();
            }

            Bundle b = makeBundle(true, "小米写入完成 (共 " + total + " 条): " + summary.toString().trim());
            b.putInt("record_count", total);
            return b;
        } catch (Throwable t) {
            log("handleImport error: " + t);
            return makeBundle(false, "小米写入失败: " + t.getMessage());
        }
    }

    private static int importWeights(Object recorder, JSONArray arr, int defaultTz) {
        try {
            Class<?> itemCls = XposedHelpers.findClass(ITEM_PKG + ".WeightItem", sLoader);
            Constructor<?> ctor = itemCls.getConstructor(
                    long.class, float.class, Float.class, Float.class, Float.class,
                    Float.class, Integer.class, Float.class, Float.class, Float.class);
            List<Object> items = new ArrayList<>(arr.length());
            int lastTz = defaultTz;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject r = arr.getJSONObject(i);
                long t = r.getLong("timeSec");
                float w = (float) r.getDouble("weight");
                if (w <= 10f) continue;
                lastTz = r.optInt("tzOffsetSec", defaultTz);
                double bmi = r.optDouble("bmi", 0.0);
                double fatPct = r.optDouble("bodyFat", 0.0);
                double waterPct = r.optDouble("waterRate", r.optDouble("water", 0.0));
                double bone = r.optDouble("boneMass", 0.0);
                double bmr = r.optDouble("bmr", 0.0);
                double muscleRate = r.optDouble("muscleRate", 0.0);
                double protein = r.optDouble("protein", 0.0);
                double visceral = r.optDouble("visceralFat", 0.0);
                Object item = ctor.newInstance(
                        t,
                        w,
                        bmi > 0 ? (float) bmi : null,
                        fatPct > 0 ? (float) fatPct : null,
                        waterPct > 0 ? (float) waterPct : null,
                        bone > 0 ? (float) bone : null,
                        bmr > 0 ? (int) Math.round(bmr) : null,
                        muscleRate > 0 ? (float) muscleRate : null,
                        protein > 0 ? (float) protein : null,
                        visceral > 0 ? (float) visceral : null);
                double skelKg = r.optDouble("skeletalMuscleMass", 0.0);
                double muscleKg = r.optDouble("muscleMassKg", 0.0);
                double fatMass = r.optDouble("fatMass", 0.0);
                double waterKg = r.optDouble("bodyMoistureMass", 0.0);
                double fatFree = r.optDouble("fatFreeBody", 0.0);
                if (skelKg > 0) XposedHelpers.callMethod(item, "setSkeletalMuscleMass", Float.valueOf((float) skelKg));
                if (muscleKg > 0) XposedHelpers.callMethod(item, "setMuscleMass", Float.valueOf((float) muscleKg));
                if (fatMass > 0) XposedHelpers.callMethod(item, "setFatMass", Float.valueOf((float) fatMass));
                if (waterKg > 0) XposedHelpers.callMethod(item, "setBodyMoistureMass", Float.valueOf((float) waterKg));
                if (fatFree > 0) XposedHelpers.callMethod(item, "setFatFreeBody", Float.valueOf((float) fatFree));
                items.add(item);
            }
            if (!items.isEmpty()) {
                return invokeChunked(recorder, "recordWeight", itemCls, items, lastTz);
            }
        } catch (Throwable t) {
            log("recordWeight failed, fallback direct: " + t);
        }
        return importWeightsDirect(arr, defaultTz);
    }

    private static int importWeightsDirect(JSONArray arr, int defaultTz) {
        File dbFile = findFitnessDataDb();
        if (dbFile == null || !dbFile.exists()) return 0;
        int inserted = 0;
        SQLiteDatabase db = null;
        try {
            db = SQLiteDatabase.openDatabase(dbFile.getAbsolutePath(), null, SQLiteDatabase.OPEN_READWRITE);
            db.beginTransaction();
            String tzName = TimeZone.getDefault().getID();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject r = arr.getJSONObject(i);
                long t = r.getLong("timeSec");
                int tz = r.optInt("tzOffsetSec", defaultTz);
                double w = r.getDouble("weight");
                long zero0 = ((t + tz) / 86400L) * 86400L;
                double fatPct = r.optDouble("bodyFat", 0);
                double waterPct = r.optDouble("waterRate", r.optDouble("water", 0));
                double waterKg = r.optDouble("bodyMoistureMass", 0);
                double muscleRate = r.optDouble("muscleRate", 0);
                double muscleKg = r.optDouble("muscleMassKg", 0);
                double skelKg = r.optDouble("skeletalMuscleMass", 0);
                double fatMass = r.optDouble("fatMass", 0);
                JSONObject v = new JSONObject();
                v.put("weight", w);
                v.put("time", t);
                if (r.optDouble("bmi", 0) > 0) v.put("bmi", r.optDouble("bmi"));
                if (fatPct > 0) v.put("body_fat_rate", fatPct);
                if (fatMass > 0) v.put("fat_mass", fatMass);
                if (waterPct > 0) v.put("moisture_rate", waterPct);
                if (waterKg > 0) v.put("body_moisture_mass", waterKg);
                if (muscleRate > 0) v.put("muscle_rate", muscleRate);
                if (muscleKg > 0) v.put("muscle_mass", muscleKg);
                if (skelKg > 0) v.put("skeletal_muscle_mass", skelKg);
                if (r.optDouble("bmr", 0) > 0) v.put("basal_metabolism", Math.round(r.optDouble("bmr")));
                if (r.optDouble("visceralFat", 0) > 0) v.put("visceral_fat", r.optDouble("visceralFat"));

                ContentValues cv = new ContentValues();
                cv.put("key", "weight");
                cv.put("sid", SyncContract.MI_VIRTUAL_SID);
                cv.put("time", t);
                cv.put("zeroTimeIn0Tz", zero0);
                cv.put("weight", (float) w);
                cv.put("bmi", (float) r.optDouble("bmi", 0.0));
                cv.put("bodyFatRate", (float) fatPct);
                cv.put("moistureRate", (float) waterPct);
                cv.put("boneMass", (float) r.optDouble("boneMass", 0.0));
                cv.put("basalMetabolism", (int) Math.round(r.optDouble("bmr", 0.0)));
                cv.put("muscleMass", (float) muscleRate);
                cv.put("proteinRate", (float) r.optDouble("protein", 0.0));
                cv.put("visceralFat", (float) r.optDouble("visceralFat", 0.0));
                cv.put("value", v.toString());
                cv.put("endTime", t);
                cv.put("zoneOffsetInSec", tz);
                cv.put("zoneName", tzName);
                cv.put("timeIn0Tz", t + tz);
                cv.put("endTimeIn0Tz", t + tz);
                cv.put("isUpload", 0);
                cv.put("isDeleted", 0);
                long row = db.insertWithOnConflict("weight_item_record", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
                if (row > 0) inserted++;
            }
            db.setTransactionSuccessful();
        } catch (Throwable t) {
            log("importWeightsDirect error: " + t);
        } finally {
            if (db != null) {
                try { if (db.inTransaction()) db.endTransaction(); } catch (Throwable ignored) {}
                try { db.close(); } catch (Throwable ignored) {}
            }
        }
        return inserted;
    }

    private static Object getRecorderInstance() throws Exception {
        Class<?> cls = XposedHelpers.findClass(RECORDER_CLASS, sLoader);
        try {
            Object companion = XposedHelpers.getStaticObjectField(cls, "Companion");
            if (companion != null) {
                Object inst = XposedHelpers.callMethod(companion, "getInstance");
                if (inst != null) return inst;
            }
        } catch (Throwable ignored) {}
        try {
            Method m = cls.getMethod("getInstance");
            Object inst = m.invoke(null);
            if (inst != null) return inst;
        } catch (Throwable ignored) {}
        return cls.getDeclaredConstructor().newInstance();
    }

    private static int importSleep(Object recorder, JSONArray arr, int defaultTz) throws Exception {
        Class<?> builderCls = XposedHelpers.findClass(ITEM_PKG + ".SleepSegmentReport$Builder", sLoader);
        Class<?> reportCls = XposedHelpers.findClass(ITEM_PKG + ".SleepSegmentReport", sLoader);
        Class<?> stateCls = XposedHelpers.findClass(SLEEP_STATE_ITEM_CLASS, sLoader);
        Constructor<?> stateCtor = stateCls.getConstructor(long.class, long.class, int.class);
        Constructor<?> builderCtor = builderCls.getConstructor();
        Method hrvMethod = null;
        for (Method m : builderCls.getMethods()) {
            if ("hrv".equals(m.getName()) && m.getParameterCount() == 11) {
                hrvMethod = m;
                break;
            }
        }

        List<Object> reports = new ArrayList<>();
        List<Integer> reportTzs = new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject r = arr.getJSONObject(i);
            Object b = builderCtor.newInstance();
            int tz = r.optInt("tzOffsetSec", defaultTz);
            XposedHelpers.callMethod(b, "setTzIn15Min", Integer.valueOf(tz / 900));
            XposedHelpers.callMethod(b, "version", Integer.valueOf(r.optInt("version", 4)));
            long bed = r.getLong("bedSec");
            long wake = r.getLong("wakeSec");
            XposedHelpers.callMethod(b, "bedTime", bed);
            XposedHelpers.callMethod(b, "wakeupTime", wake);
            XposedHelpers.callMethod(b, "deviceBedTime", Long.valueOf(bed));
            XposedHelpers.callMethod(b, "deviceWakeupTime", Long.valueOf(wake));
            XposedHelpers.callMethod(b, "deepSleepDuration", r.optInt("deepMin", 0));
            XposedHelpers.callMethod(b, "lightSleepDuration", r.optInt("lightMin", 0));
            XposedHelpers.callMethod(b, "remDuration", r.optInt("remMin", 0));
            XposedHelpers.callMethod(b, "sleepDuration", r.optInt("sleepMin", (int) ((wake - bed) / 60)));
            XposedHelpers.callMethod(b, "setWakeCount", Integer.valueOf(r.optInt("wakeCount", 0)));
            XposedHelpers.callMethod(b, "setWakeDuration", Integer.valueOf(r.optInt("wakeMin", 0)));
            if (r.optInt("traceMin", 0) > 0) {
                XposedHelpers.callMethod(b, "sleepTraceDuration", r.optInt("traceMin"));
            }
            if (r.optInt("sleepEfficiency", 0) > 0) {
                XposedHelpers.callMethod(b, "sleepEfficiency", Integer.valueOf(r.optInt("sleepEfficiency")));
            }
            if (r.optInt("avgHr", 0) > 0) {
                XposedHelpers.callMethod(b, "hr",
                        r.optInt("avgHr"),
                        r.optInt("maxHr", r.optInt("avgHr")),
                        r.optInt("minHr", r.optInt("avgHr")));
            }
            if (r.optInt("avgSpo2", 0) > 0) {
                XposedHelpers.callMethod(b, "spo2",
                        r.optInt("avgSpo2"),
                        r.optInt("maxSpo2", r.optInt("avgSpo2")),
                        r.optInt("minSpo2", r.optInt("avgSpo2")));
            }
            if (r.optInt("avgBreath", 0) > 0) {
                XposedHelpers.callMethod(b, "avgBreathRate", r.optInt("avgBreath"));
            }
            if (hrvMethod != null && r.optInt("hrvAvg", 0) > 0) {
                try {
                    hrvMethod.invoke(b,
                            Long.valueOf(r.optLong("hrvTime", wake)),
                            Integer.valueOf(r.optInt("hrvAvg")),
                            Integer.valueOf(r.optInt("hrvMin", r.optInt("hrvAvg"))),
                            Integer.valueOf(r.optInt("hrvMax", r.optInt("hrvAvg"))),
                            null, null,
                            Integer.valueOf(r.optInt("hrvStd", 0)),
                            null, null, null, null);
                } catch (Throwable ignored) {}
            }
            List<Object> stages = new ArrayList<>();
            JSONArray st = r.optJSONArray("stages");
            if (st != null) {
                for (int j = 0; j < st.length(); j++) {
                    JSONObject s = st.getJSONObject(j);
                    stages.add(stateCtor.newInstance(s.getLong("startSec"), s.getLong("endSec"), s.getInt("miStage")));
                }
            }
            XposedHelpers.callMethod(b, "setSleepState", stages);
            Object built = XposedHelpers.callMethod(b, "build");
            if (built != null) {
                reports.add(built);
                reportTzs.add(tz);
            }
        }
        if (reports.isEmpty()) return 0;

        // Prefer FitnessDBDataUpdater.recordDailyRecord(..., allowUpdate=true) so previously inverted/empty sleep rows are updated
        boolean updatedViaDbUpdater = false;
        try {
            Class<?> updaterCls = XposedHelpers.findClass(DB_UPDATER_CLASS, sLoader);
            Class<?> modelCls = XposedHelpers.findClass(ITEM_PKG + ".DailyRecordItemModel", sLoader);
            Class<?> itemBaseCls = XposedHelpers.findClass(ITEM_PKG + ".DailyRecordItem", sLoader);
            Constructor<?> modelCtor = modelCls.getConstructor(long.class, int.class, itemBaseCls);
            Object comp = XposedHelpers.getStaticObjectField(updaterCls, "INSTANCE");
            Object updater = XposedHelpers.callMethod(comp, "getInstance");
            List<Object> models = new ArrayList<>(reports.size());
            for (int i = 0; i < reports.size(); i++) {
                Object rpt = reports.get(i);
                long wake = (Long) XposedHelpers.callMethod(rpt, "getWakeupTime");
                Object model = modelCtor.newInstance(wake, reportTzs.get(i), rpt);
                XposedHelpers.callMethod(model, "setCompleteSleep", Boolean.TRUE);
                models.add(model);
            }
            Boolean ok = (Boolean) XposedHelpers.callMethod(updater, "recordDailyRecord",
                    "sleep", SyncContract.MI_VIRTUAL_SID, models, false, true);
            updatedViaDbUpdater = Boolean.TRUE.equals(ok);
        } catch (Throwable t) {
            log("recordDailyRecord allowUpdate fallback: " + t);
        }
        if (!updatedViaDbUpdater) {
            Object array = Array.newInstance(reportCls, reports.size());
            for (int i = 0; i < reports.size(); i++) Array.set(array, i, reports.get(i));
            Method m = recorder.getClass().getMethod("recordSleepSegment", String.class, int.class, array.getClass());
            m.invoke(recorder, SyncContract.MI_VIRTUAL_SID, defaultTz, array);
        }
        return reports.size();
    }

    private static int importSimpleIntItem(Object recorder, String methodName, String itemName,
                                           JSONArray arr, String timeKey, String valKey, int tzOffsetSec) throws Exception {
        Class<?> itemCls = XposedHelpers.findClass(ITEM_PKG + "." + itemName, sLoader);
        Constructor<?> ctor = itemCls.getConstructor(long.class, int.class);
        List<Object> items = new ArrayList<>(arr.length());
        for (int i = 0; i < arr.length(); i++) {
            JSONObject r = arr.getJSONObject(i);
            items.add(ctor.newInstance(r.getLong(timeKey), (int) Math.round(r.getDouble(valKey))));
        }
        return invokeChunked(recorder, methodName, itemCls, items, tzOffsetSec);
    }

    private static int importSteps(Object recorder, JSONArray arr, int tzOffsetSec) throws Exception {
        Class<?> itemCls = XposedHelpers.findClass(ITEM_PKG + ".StepItem", sLoader);
        Constructor<?> ctor = itemCls.getConstructor(long.class, int.class, int.class, float.class);
        List<Object> items = new ArrayList<>(arr.length());
        for (int i = 0; i < arr.length(); i++) {
            JSONObject r = arr.getJSONObject(i);
            items.add(ctor.newInstance(
                    r.getLong("timeSec"),
                    r.getInt("count"),
                    (int) Math.round(r.optDouble("distance", 0.0)),
                    (float) r.optDouble("calories", 0.0)));
        }
        return invokeChunked(recorder, "recordStep", itemCls, items, tzOffsetSec);
    }

    private static int importCalories(Object recorder, JSONArray arr, int tzOffsetSec) throws Exception {
        Class<?> itemCls = XposedHelpers.findClass(ITEM_PKG + ".CaloriesItem", sLoader);
        Constructor<?> ctor = itemCls.getConstructor(long.class, float.class);
        List<Object> items = new ArrayList<>(arr.length());
        for (int i = 0; i < arr.length(); i++) {
            JSONObject r = arr.getJSONObject(i);
            items.add(ctor.newInstance(r.getLong("timeSec"), (float) r.getDouble("calories")));
        }
        return invokeChunked(recorder, "recordCalorie", itemCls, items, tzOffsetSec);
    }

    private static int importValidStand(Object recorder, JSONArray arr, int tzOffsetSec) throws Exception {
        Class<?> itemCls = XposedHelpers.findClass(ITEM_PKG + ".ValidStandItem", sLoader);
        Constructor<?> ctor = itemCls.getConstructor(long.class, long.class);
        List<Object> items = new ArrayList<>(arr.length());
        for (int i = 0; i < arr.length(); i++) {
            JSONObject r = arr.getJSONObject(i);
            items.add(ctor.newInstance(r.getLong("startSec"), r.getLong("endSec")));
        }
        return invokeChunked(recorder, "recordValidStand", itemCls, items, tzOffsetSec);
    }

    private static int importFloors(Object recorder, JSONArray arr, int tzOffsetSec) throws Exception {
        Class<?> itemCls = XposedHelpers.findClass(ITEM_PKG + ".FloorsItem", sLoader);
        Constructor<?> ctor = itemCls.getConstructor(long.class, int.class);
        List<Object> items = new ArrayList<>(arr.length());
        for (int i = 0; i < arr.length(); i++) {
            JSONObject r = arr.getJSONObject(i);
            items.add(ctor.newInstance(r.getLong("startSec"), r.getInt("floors")));
        }
        return invokeChunked(recorder, "recordFloors", itemCls, items, tzOffsetSec);
    }

    private static int importActiveStages(Object recorder, JSONArray arr, int tzOffsetSec) throws Exception {
        Class<?> itemCls = XposedHelpers.findClass(ITEM_PKG + ".ActiveStageItem", sLoader);
        Constructor<?> ctor = itemCls.getConstructor(long.class, long.class, int.class, Integer.class, int.class, int.class);
        List<Object> items = new ArrayList<>(arr.length());
        for (int i = 0; i < arr.length(); i++) {
            JSONObject r = arr.getJSONObject(i);
            items.add(ctor.newInstance(
                    r.getLong("startSec"),
                    r.getLong("endSec"),
                    r.optInt("type", 3),
                    Integer.valueOf(r.optInt("steps", 0)),
                    r.optInt("distance", 0),
                    r.optInt("calories", 0)));
        }
        return invokeChunked(recorder, "recordActiveStage", itemCls, items, tzOffsetSec);
    }

    private static int importIntensity(Object recorder, JSONArray arr, int tzOffsetSec) throws Exception {
        Class<?> itemCls = XposedHelpers.findClass(ITEM_PKG + ".MHStrengthItem", sLoader);
        Constructor<?> ctor = itemCls.getConstructor(long.class);
        List<Object> items = new ArrayList<>(arr.length());
        for (int i = 0; i < arr.length(); i++) {
            long ts = arr.optLong(i, 0);
            if (ts > 0) items.add(ctor.newInstance(ts));
        }
        return invokeChunked(recorder, "recordMHStrength", itemCls, items, tzOffsetSec);
    }

    private static int importExercises(Object recorder, JSONArray arr, int defaultTz) {
        int written = 0;
        try {
            Class<?> idBuilderCls = XposedHelpers.findClass(FITNESS_DATA_ID_BUILDER_CLASS, sLoader);
            Class<?> reportCls = XposedHelpers.findClass(SPORT_REPORT_CLASS, sLoader);
            Class<?> idCls = idBuilderCls.getEnclosingClass();
            Constructor<?> reportCtor = reportCls.getConstructor(idCls);

            for (int i = 0; i < arr.length(); i++) {
                JSONObject r = arr.getJSONObject(i);
                long startSec = r.getLong("startSec");
                int dur = r.optInt("duration", 0);
                if (dur < 10) continue;
                int tz = r.optInt("tzOffsetSec", defaultTz);
                int miType = r.optInt("miSportType", 8);
                int miProto = r.optInt("miProtoType", miType);

                Object idBuilder = idBuilderCls.getConstructor().newInstance();
                XposedHelpers.callMethod(idBuilder, "fileType", 2);
                XposedHelpers.callMethod(idBuilder, "sportType", miType);
                XposedHelpers.callMethod(idBuilder, "timeStampInSec", startSec);
                XposedHelpers.callMethod(idBuilder, "timeZoneIn15Min", tz / 900);
                XposedHelpers.callMethod(idBuilder, "version", 9);
                Object dataId = XposedHelpers.callMethod(idBuilder, "build");

                Object report = reportCtor.newInstance(dataId);
                XposedHelpers.callMethod(report, "setProtoType", miProto);
                XposedHelpers.callMethod(report, "setSportType", miType);
                XposedHelpers.callMethod(report, "setStartTime", startSec);
                XposedHelpers.callMethod(report, "setEndTime", r.optLong("endSec", startSec + dur));
                XposedHelpers.callMethod(report, "setDuration", dur);
                if (r.optInt("calories", 0) > 0) XposedHelpers.callMethod(report, "setCalories", Integer.valueOf(r.optInt("calories")));
                if (r.optInt("totalCal", 0) > 0) XposedHelpers.callMethod(report, "setTotalCal", Integer.valueOf(r.optInt("totalCal")));
                if (r.optInt("distance", 0) > 0) XposedHelpers.callMethod(report, "setDistance", Integer.valueOf(r.optInt("distance")));
                if (r.optInt("avgHr", 0) > 0) XposedHelpers.callMethod(report, "setAvgHr", Integer.valueOf(r.optInt("avgHr")));
                if (r.optInt("maxHr", 0) > 0) XposedHelpers.callMethod(report, "setMaxHr", Integer.valueOf(r.optInt("maxHr")));
                if (r.optInt("minHr", 0) > 0) XposedHelpers.callMethod(report, "setMinHr", Integer.valueOf(r.optInt("minHr")));
                if (r.optInt("steps", 0) > 0) XposedHelpers.callMethod(report, "setSteps", Integer.valueOf(r.optInt("steps")));
                if (r.optDouble("avgSpeedKmh", 0) > 0) XposedHelpers.callMethod(report, "setAvgSpeed", Float.valueOf((float) r.optDouble("avgSpeedKmh")));
                if (r.optDouble("maxSpeedKmh", 0) > 0) XposedHelpers.callMethod(report, "setMaxSpeed", Float.valueOf((float) r.optDouble("maxSpeedKmh")));
                if (r.optInt("avgCadence", 0) > 0) XposedHelpers.callMethod(report, "setAvgCadence", Integer.valueOf(r.optInt("avgCadence")));
                if (r.optInt("maxCadence", 0) > 0) XposedHelpers.callMethod(report, "setMaxCadence", Integer.valueOf(r.optInt("maxCadence")));
                if (r.optDouble("riseHeight", 0) > 0) XposedHelpers.callMethod(report, "setRiseHeight", Float.valueOf((float) r.optDouble("riseHeight")));
                if (r.optDouble("fallHeight", 0) > 0) XposedHelpers.callMethod(report, "setFallHeight", Float.valueOf((float) r.optDouble("fallHeight")));

                Boolean ok = (Boolean) XposedHelpers.callMethod(recorder, "recordSportReport",
                        SyncContract.MI_VIRTUAL_SID, tz, report);
                if (Boolean.TRUE.equals(ok)) written++;
            }
        } catch (Throwable t) {
            log("importExercises error: " + t);
        }
        return written;
    }

    private static void triggerSummaryRefresh() {
        pokeSummaryNow();
        sPokeScheduler.schedule(MiHealthHook::pokeSummaryNow, 3, TimeUnit.SECONDS);
    }

    private static void pokeSummaryNow() {
        ClassLoader loader = sLoader;
        if (loader == null) return;
        try {
            Class<?> cls = XposedHelpers.findClassIfExists(SUMMARY_SYNC_CLASS, loader);
            if (cls != null) {
                Object inst = null;
                try { inst = XposedHelpers.getStaticObjectField(cls, "instance"); } catch (Throwable ignored) {}
                if (inst == null) {
                    try {
                        Object comp = XposedHelpers.getStaticObjectField(cls, "INSTANCE");
                        if (comp != null) inst = XposedHelpers.callMethod(comp, "getInstance");
                    } catch (Throwable ignored) {}
                }
                if (inst != null) {
                    XposedHelpers.callMethod(inst, "doSummarySync", "recent_data_changed_broadcast", "watch_import");
                }
            }
        } catch (Throwable ignored) {}
        try {
            Class<?> hkCls = XposedHelpers.findClassIfExists(HEALTHKIT_CTRL_CLASS, loader);
            if (hkCls != null) {
                Object inst = XposedHelpers.getStaticObjectField(hkCls, "INSTANCE");
                if (inst != null) {
                    XposedHelpers.callMethod(inst, "triggerAggregation", "recent_data_changed_broadcast", "watch_import");
                }
            }
        } catch (Throwable ignored) {}
        try {
            if (sApp != null) {
                sApp.sendBroadcast(new Intent("recent_data_changed_broadcast")
                        .setPackage(SyncContract.PKG_MIHEALTH)
                        .putExtra("reason_data_changed", "watch_import"));
            }
        } catch (Throwable ignored) {}
    }

    private static int invokeChunked(Object recorder, String methodName, Class<?> itemCls,
                                     List<Object> items, int tzOffsetSec) throws Exception {
        if (items.isEmpty()) return 0;
        Class<?> arrCls = Array.newInstance(itemCls, 0).getClass();
        Method m = recorder.getClass().getMethod(methodName, String.class, int.class, arrCls);
        int chunk = 200;
        int written = 0;
        for (int start = 0; start < items.size(); start += chunk) {
            int end = Math.min(items.size(), start + chunk);
            Object arr = Array.newInstance(itemCls, end - start);
            for (int i = start; i < end; i++) Array.set(arr, i - start, items.get(i));
            m.invoke(recorder, SyncContract.MI_VIRTUAL_SID, tzOffsetSec, arr);
            written += (end - start);
        }
        return written;
    }

    private static Set<String> parseCategories(String mask) {
        Set<String> set = new HashSet<>();
        if (mask == null || mask.trim().isEmpty()) return set;
        set.addAll(Arrays.asList(mask.split(",")));
        return set;
    }

    private static Bundle makeBundle(boolean ok, String msg) {
        Bundle b = new Bundle();
        b.putBoolean("ok", ok);
        b.putString("message", msg);
        return b;
    }

    private static void writeText(File file, String text) throws Exception {
        try (FileOutputStream fos = new FileOutputStream(file)) {
            fos.write(text.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static String readText(File file) throws Exception {
        byte[] buf = new byte[(int) file.length()];
        try (FileInputStream fis = new FileInputStream(file)) {
            int off = 0;
            while (off < buf.length) {
                int r = fis.read(buf, off, buf.length - off);
                if (r < 0) break;
                off += r;
            }
        }
        return new String(buf, StandardCharsets.UTF_8);
    }

    private static void log(String msg) {
        XposedBridge.log(SyncContract.TAG + "/MiHealth: " + msg);
    }
}
