package io.github.aragamiz.sammihealthsync;

import android.app.Application;
import android.content.ContentValues;
import android.content.Context;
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

public final class MiHealthHook {
    private static final String PROVIDER_CLASS = "com.xiaomi.fitness.dataprovider.DataContentProvider";
    private static final String RECORDER_CLASS = "com.xiaomi.fit.fitness.impl.FitnessDataRecorderImpl";
    private static final String ITEM_PKG = "com.xiaomi.fit.fitness.export.data.item";
    private static final String SLEEP_STATE_ITEM_CLASS = "com.xiaomi.fit.data.common.data.daily.SleepStateItem";

    private static volatile Application sApp;
    private static volatile ClassLoader sLoader;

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
                    total += arr.length();
                    summary.append("站立=").append(arr.length()).append(" ");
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
        String sql = "SELECT time, weight, bmi, bodyFatRate, moistureRate, boneMass, basalMetabolism, muscleMass, proteinRate, visceralFat, zoneOffsetInSec " +
                "FROM weight_item_record WHERE sid != ? AND isDeleted = 0 AND time >= ? ORDER BY time ASC";
        try (Cursor c = db.rawQuery(sql, new String[]{SyncContract.MI_VIRTUAL_SID, String.valueOf(cutoffSec)})) {
            while (c.moveToNext()) {
                double w = c.getDouble(1);
                if (w <= 10.0 || w > 350.0) continue;
                JSONObject o = new JSONObject();
                o.put("timeSec", c.getLong(0));
                o.put("weight", w);
                o.put("bmi", c.isNull(2) ? 0.0 : c.getDouble(2));
                o.put("bodyFat", c.isNull(3) ? 0.0 : c.getDouble(3));
                o.put("water", c.isNull(4) ? 0.0 : c.getDouble(4));
                o.put("boneMass", c.isNull(5) ? 0.0 : c.getDouble(5));
                o.put("bmr", c.isNull(6) ? 0.0 : c.getDouble(6));
                o.put("muscleMass", c.isNull(7) ? 0.0 : c.getDouble(7));
                o.put("protein", c.isNull(8) ? 0.0 : c.getDouble(8));
                o.put("visceralFat", c.isNull(9) ? 0.0 : c.getDouble(9));
                o.put("tzOffsetSec", c.isNull(10) ? 28800 : c.getInt(10));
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
        String sql = "SELECT time, zoneOffsetInSec, value FROM sleep_segment " +
                "WHERE sid != ? AND isDeleted = 0 AND time >= ? ORDER BY time ASC";
        try (Cursor c = db.rawQuery(sql, new String[]{SyncContract.MI_VIRTUAL_SID, String.valueOf(cutoffSec)})) {
            while (c.moveToNext()) {
                int tz = c.isNull(1) ? 28800 : c.getInt(1);
                String val = c.getString(2);
                if (val == null) continue;
                JSONObject v = new JSONObject(val);
                long bed = v.optLong("bedtime", v.optLong("device_bedtime", 0));
                long wake = v.optLong("wake_up_time", v.optLong("device_wake_up_time", c.getLong(0)));
                if (bed <= 0 || wake <= bed) continue;
                JSONObject o = new JSONObject();
                o.put("bedSec", bed);
                o.put("wakeSec", wake);
                o.put("tzOffsetSec", tz);
                if (v.has("items")) o.put("items", v.optJSONArray("items"));
                arr.put(o);
            }
        } catch (Throwable t) { log("querySleep error: " + t); }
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
            JSONArray weightArr = q.optJSONArray("weight");
            if (weightArr != null && weightArr.length() > 0) {
                int n = importWeightsDirect(weightArr, tzOffsetSec);
                total += n; summary.append("体重=").append(n).append(" ");
            }

            Bundle b = makeBundle(true, "小米写入完成 (共 " + total + " 条): " + summary.toString().trim());
            b.putInt("record_count", total);
            return b;
        } catch (Throwable t) {
            log("handleImport error: " + t);
            return makeBundle(false, "小米写入失败: " + t.getMessage());
        }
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
                JSONObject v = new JSONObject();
                v.put("weight", w);
                v.put("time", t);
                if (r.optDouble("bodyFat", 0) > 0) v.put("body_fat_rate", r.optDouble("bodyFat"));
                if (r.optDouble("muscleMass", 0) > 0) v.put("muscle_mass", r.optDouble("muscleMass"));
                if (r.optDouble("water", 0) > 0) v.put("moisture_rate", r.optDouble("water"));
                if (r.optDouble("bmr", 0) > 0) v.put("basal_metabolism", Math.round(r.optDouble("bmr")));

                ContentValues cv = new ContentValues();
                cv.put("key", "weight");
                cv.put("sid", SyncContract.MI_VIRTUAL_SID);
                cv.put("time", t);
                cv.put("zeroTimeIn0Tz", zero0);
                cv.put("weight", (float) w);
                cv.put("bmi", (float) r.optDouble("bmi", 0.0));
                cv.put("bodyFatRate", (float) r.optDouble("bodyFat", 0.0));
                cv.put("moistureRate", (float) r.optDouble("water", 0.0));
                cv.put("boneMass", 0f);
                cv.put("basalMetabolism", (int) Math.round(r.optDouble("bmr", 0.0)));
                cv.put("muscleMass", (float) r.optDouble("muscleMass", 0.0));
                cv.put("proteinRate", 0f);
                cv.put("visceralFat", 0f);
                cv.put("value", v.toString());
                cv.put("endTime", t);
                cv.put("zoneOffsetInSec", tz);
                cv.put("zoneName", tzName);
                cv.put("timeIn0Tz", t + tz);
                cv.put("endTimeIn0Tz", t + tz);
                cv.put("isUpload", 0);
                cv.put("isDeleted", 0);
                long row = db.insertWithOnConflict("weight_item_record", null, cv, SQLiteDatabase.CONFLICT_IGNORE);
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

        List<Object> reports = new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject r = arr.getJSONObject(i);
            Object b = builderCtor.newInstance();
            int tz = r.optInt("tzOffsetSec", defaultTz);
            XposedHelpers.callMethod(b, "setTzIn15Min", Integer.valueOf(tz / 900));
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
            if (built != null) reports.add(built);
        }
        if (reports.isEmpty()) return 0;
        Object array = Array.newInstance(reportCls, reports.size());
        for (int i = 0; i < reports.size(); i++) Array.set(array, i, reports.get(i));
        Method m = recorder.getClass().getMethod("recordSleepSegment", String.class, int.class, array.getClass());
        m.invoke(recorder, SyncContract.MI_VIRTUAL_SID, defaultTz, array);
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
