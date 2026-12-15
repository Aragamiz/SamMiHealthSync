package io.github.aragamiz.sammihealthsync;

import android.app.Application;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.os.Bundle;
import android.util.Base64;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.UUID;
import java.util.zip.GZIPInputStream;

public final class SHealthHook {
    private static final String SAMSUNG_SQLITE_CLASS = "com.samsung.android.database.sqlite.SQLiteDatabase";
    private static final String KEY_MANAGER_CLASS = "com.samsung.android.service.health.security.KeyManager";
    private static final String SLEEP_PROVIDER_CLASS = "com.samsung.android.app.shealth.tracker.sleep.provider.SleepDataProvider";
    private static final String GENERIC_DB_MGR_CLASS = "com.samsung.android.service.health.data.GenericDatabaseManager";
    private static final String DEVICE_MGR_CLASS = "com.samsung.android.service.health.data.DeviceManager";
    private static final String HEALTH_DEVICE_BUILDER_CLASS = "com.samsung.android.sdk.healthdata.HealthDevice$Builder";

    private static final String T_SLEEP = "com_samsung_health_sleep";
    private static final String T_STAGE = "com_samsung_health_sleep__stage";
    private static final String T_HR = "com_samsung_health_heart__rate";
    private static final String T_SPO2 = "com_samsung_health_oxygen__saturation";
    private static final String T_STEPS = "com_samsung_health_step__count";
    private static final String T_STRESS = "com_samsung_shealth_stress";
    private static final String T_WEIGHT = "com_samsung_health_weight";
    private static final String T_DAY = "com_samsung_shealth_activity_day__summary";

    private static volatile Application sApp;
    private static volatile ClassLoader sLoader;
    private static volatile byte[] sCachedKey;
    private static volatile String sCachedPath;
    private static volatile String sXiaomiDeviceUuid;

    private SHealthHook() {}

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

        try {
            Class<?> sqlCls = XposedHelpers.findClassIfExists(SAMSUNG_SQLITE_CLASS, lpparam.classLoader);
            if (sqlCls != null) {
                for (Method m : sqlCls.getDeclaredMethods()) {
                    if ("openSecureDatabase".equals(m.getName())) {
                        XposedBridge.hookMethod(m, new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) {
                                String path = null;
                                byte[] key = null;
                                for (Object a : param.args) {
                                    if (a instanceof String && ((String) a).contains("SecureHealthData.db")) {
                                        path = (String) a;
                                    } else if (a instanceof byte[] && ((byte[]) a).length > 0) {
                                        key = (byte[]) a;
                                    }
                                }
                                if (path != null && key != null) {
                                    sCachedPath = path;
                                    sCachedKey = key.clone();
                                }
                            }
                        });
                    }
                }
            }
        } catch (Throwable t) {
            log("hook openSecureDatabase failed: " + t);
        }

        try {
            Class<?> providerCls = XposedHelpers.findClassIfExists(SLEEP_PROVIDER_CLASS, lpparam.classLoader);
            if (providerCls == null) {
                log("SleepDataProvider not found");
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
                            if (SyncContract.METHOD_SHEALTH_EXPORT.equals(method)) {
                                param.setResult(handleExport(arg));
                            } else if (SyncContract.METHOD_SHEALTH_IMPORT.equals(method)) {
                                param.setResult(handleImport(arg));
                            } else if (SyncContract.METHOD_SHEALTH_PROBE.equals(method)) {
                                param.setResult(handleProbe());
                            }
                        }
                    });
            log("SHealthHook armed in " + lpparam.processName);
        } catch (Throwable t) {
            log("hook SleepDataProvider.call failed: " + t);
        }
    }

    private static byte[] resolveKey() {
        if (sCachedKey != null && sCachedKey.length > 0) return sCachedKey.clone();
        try {
            Class<?> kmCls = XposedHelpers.findClassIfExists(KEY_MANAGER_CLASS, sLoader);
            if (kmCls == null) return null;
            Object km = null;
            try { km = XposedHelpers.callStaticMethod(kmCls, "getInstance"); } catch (Throwable ignored) {}
            if (km == null && sApp != null) {
                try { km = kmCls.getConstructor(Context.class).newInstance(sApp); } catch (Throwable ignored) {}
            }
            if (km == null) return null;
            Boolean avail = (Boolean) XposedHelpers.callMethod(km, "isKeyAvailable");
            if (avail == null || !avail) {
                for (int i = 0; i < 3; i++) {
                    try { XposedHelpers.callMethod(km, "initialize"); } catch (Throwable ignored) {}
                    avail = (Boolean) XposedHelpers.callMethod(km, "isKeyAvailable");
                    if (Boolean.TRUE.equals(avail)) break;
                    Thread.sleep(200);
                }
            }
            if (!Boolean.TRUE.equals(avail)) return null;
            byte[] key = (byte[]) XposedHelpers.callMethod(km, "getDbKey");
            if (key != null && key.length > 0) {
                sCachedKey = key.clone();
                if (sApp != null) sCachedPath = sApp.getDatabasePath("SecureHealthData.db").getAbsolutePath();
                return key;
            }
        } catch (Throwable t) {
            log("resolveKey error: " + t);
        }
        return null;
    }

    private static Object openSecureDb() throws Exception {
        byte[] key = resolveKey();
        if (key == null || key.length == 0) {
            throw new IllegalStateException("无法获取 SecureHealthData.db 密钥（请确认三星健康未锁定）");
        }
        String path = sCachedPath != null
                ? sCachedPath
                : (sApp != null
                    ? sApp.getDatabasePath("SecureHealthData.db").getAbsolutePath()
                    : "/data/data/" + SyncContract.PKG_SHEALTH + "/databases/SecureHealthData.db");
        Class<?> sqlCls = XposedHelpers.findClass(SAMSUNG_SQLITE_CLASS, sLoader);
        return XposedHelpers.callStaticMethod(sqlCls, "openSecureDatabase", path, null, 16, null, key);
    }

    private static void closeDb(Object db) {
        if (db != null) try { XposedHelpers.callMethod(db, "close"); } catch (Throwable ignored) {}
    }

    private static Cursor rawQuery(Object db, String sql) {
        return (Cursor) XposedHelpers.callMethod(db, "rawQuery", sql, new String[0]);
    }

    private static String ensureXiaomiDeviceUuid() {
        if (sXiaomiDeviceUuid != null && !sXiaomiDeviceUuid.isEmpty()) return sXiaomiDeviceUuid;
        try {
            Class<?> dmCls = XposedHelpers.findClassIfExists(DEVICE_MGR_CLASS, sLoader);
            Class<?> builderCls = XposedHelpers.findClassIfExists(HEALTH_DEVICE_BUILDER_CLASS, sLoader);
            if (dmCls != null && builderCls != null) {
                Object dm = XposedHelpers.callStaticMethod(dmCls, "getInstance");
                if (dm != null) {
                    Object b = builderCls.getConstructor().newInstance();
                    XposedHelpers.callMethod(b, "setDeviceSeed", SyncContract.SHEALTH_VIRTUAL_SEED);
                    XposedHelpers.callMethod(b, "setGroup", 360001); // GROUP_MOBILE (compatible without accessory type)
                    XposedHelpers.callMethod(b, "setManufacturer", SyncContract.SHEALTH_VIRTUAL_MANUFACTURER);
                    XposedHelpers.callMethod(b, "setModel", SyncContract.SHEALTH_VIRTUAL_MODEL);
                    XposedHelpers.callMethod(b, "setCustomName", SyncContract.SHEALTH_VIRTUAL_NAME);
                    Object dev = XposedHelpers.callMethod(b, "build");
                    String uuid = (String) XposedHelpers.callMethod(dm, "registerDevice", dev);
                    if (uuid != null && !uuid.isEmpty()) {
                        sXiaomiDeviceUuid = uuid;
                        return uuid;
                    }
                }
            }
        } catch (Throwable ignored) {}
        sXiaomiDeviceUuid = UUID.nameUUIDFromBytes(SyncContract.SHEALTH_VIRTUAL_SEED.getBytes(StandardCharsets.UTF_8)).toString();
        return sXiaomiDeviceUuid;
    }

    private static Bundle handleProbe() {
        Object db = null;
        try {
            db = openSecureDb();
            String devUuid = ensureXiaomiDeviceUuid();
            Set<String> wCols = getTableColumns(db, T_WEIGHT);
            Set<String> hrCols = getTableColumns(db, T_HR);
            Set<String> stCols = getTableColumns(db, T_STEPS);
            return makeBundle(true, "SHealth DB OK | devUuid=" + devUuid +
                    " | weightCols=" + wCols.size() + " | hrCols=" + hrCols.size() + " | stepCols=" + stCols.size());
        } catch (Throwable t) {
            return makeBundle(false, "SHealth 探测失败: " + t.getMessage());
        } finally {
            closeDb(db);
        }
    }

    // ---------- Export: Samsung Health -> Mi Health (S2M) ----------

    private static Bundle handleExport(String argJson) {
        Object db = null;
        try {
            JSONObject arg = argJson != null && !argJson.isEmpty() ? new JSONObject(argJson) : new JSONObject();
            Set<String> cats = parseCategories(arg.optString("categories", ""));
            int lookbackDays = Math.max(1, arg.optInt("lookbackDays", 30));
            long nowMs = System.currentTimeMillis();
            long cutoffMs = nowMs - (lookbackDays * 86400L * 1000L);
            int tzOffsetSec = TimeZone.getDefault().getOffset(nowMs) / 1000;

            db = openSecureDb();
            String excludeDev = ensureXiaomiDeviceUuid();

            JSONObject out = new JSONObject();
            out.put("generatedAtSec", nowMs / 1000L);
            out.put("tzOffsetSec", tzOffsetSec);

            int total = 0;
            StringBuilder summary = new StringBuilder();

            if (cats.contains("hr")) {
                JSONArray hr = readScalarSamples(db, T_HR, "heart_rate", T_HR + "_heart__rate", T_HR + "_binning__data", 25, 240, cutoffMs, excludeDev);
                out.put("hr", hr); total += hr.length(); summary.append("心率=").append(hr.length()).append(" ");
            }
            if (cats.contains("spo2")) {
                JSONArray spo2 = readScalarSamples(db, T_SPO2, "spo2", T_SPO2 + "_spo2", T_SPO2 + "_binning", 50, 100, cutoffMs, excludeDev);
                out.put("spo2", spo2); total += spo2.length(); summary.append("血氧=").append(spo2.length()).append(" ");
            }
            if (cats.contains("stress")) {
                JSONArray stress = readStress(db, cutoffMs, excludeDev);
                out.put("stress", stress); total += stress.length(); summary.append("压力=").append(stress.length()).append(" ");
            }
            if (cats.contains("steps") || cats.contains("activity")) {
                JSONArray steps = new JSONArray();
                JSONArray cals = new JSONArray();
                JSONArray stands = new JSONArray();
                readStepBins(db, cutoffMs, excludeDev, steps, cals, stands);
                if (cats.contains("steps")) {
                    out.put("steps", steps); out.put("calories", cals);
                    total += steps.length(); summary.append("步数=").append(steps.length()).append(" ");
                }
                if (cats.contains("activity")) {
                    out.put("validStand", stands);
                    JSONArray floors = readFloors(db, cutoffMs);
                    out.put("floors", floors);
                    total += stands.length() + floors.length();
                    summary.append("站立=").append(stands.length()).append(" 楼层=").append(floors.length()).append(" ");
                }
            }
            if (cats.contains("sleep")) {
                JSONArray sleep = readSleep(db, cutoffMs, tzOffsetSec, excludeDev);
                out.put("sleep", sleep); total += sleep.length(); summary.append("睡眠=").append(sleep.length()).append(" ");
            }
            if (cats.contains("weight")) {
                JSONArray weight = readWeights(db, cutoffMs, tzOffsetSec, excludeDev);
                out.put("weight", weight); total += weight.length(); summary.append("体重=").append(weight.length()).append(" ");
            }

            File workDir = new File(SyncContract.SHEALTH_WORK_DIR);
            if (!workDir.exists()) workDir.mkdirs();
            writeText(new File(workDir, SyncContract.FILE_S2M_QUEUE), out.toString());

            Bundle b = makeBundle(true, "三星导出完成 (共 " + total + " 条): " + summary.toString().trim());
            b.putInt("record_count", total);
            return b;
        } catch (Throwable t) {
            log("handleExport error: " + t);
            return makeBundle(false, "三星导出失败: " + t.getMessage());
        } finally {
            closeDb(db);
        }
    }

    private static JSONArray readWeights(Object db, long cutoffMs, int defaultTz, String excludeDev) {
        JSONArray arr = new JSONArray();
        Set<String> cols = getTableColumns(db, T_WEIGHT);
        if (!cols.contains(T_WEIGHT + "_weight")) return arr;
        String sql = "SELECT " + T_WEIGHT + "_start__time, " + T_WEIGHT + "_weight, " + T_WEIGHT + "_time__offset, " +
                T_WEIGHT + "_deviceuuid FROM " + T_WEIGHT +
                " WHERE " + T_WEIGHT + "_start__time >= " + cutoffMs + " ORDER BY " + T_WEIGHT + "_start__time ASC";
        try (Cursor c = rawQuery(db, sql)) {
            while (c.moveToNext()) {
                String dev = c.isNull(3) ? "" : c.getString(3);
                if (excludeDev != null && excludeDev.equals(dev)) continue;
                double w = c.getDouble(1);
                if (w <= 10.0 || w > 350.0) continue;
                JSONObject o = new JSONObject();
                o.put("timeSec", c.getLong(0) / 1000L);
                o.put("weight", w);
                o.put("tzOffsetSec", c.isNull(2) ? defaultTz : (int) (c.getLong(2) / 1000L));
                arr.put(o);
            }
        } catch (Throwable t) { log("readWeights error: " + t); }
        return arr;
    }

    private static JSONArray readScalarSamples(Object db, String table, String binKey, String valCol,
                                               String binCol, double minV, double maxV, long cutoffMs, String excludeDev) {
        Map<Long, Double> dedup = new LinkedHashMap<>();
        String sql = "SELECT " + table + "_start__time, " + valCol + ", " + binCol + ", " + table + "_deviceuuid " +
                "FROM " + table + " WHERE " + table + "_start__time >= " + cutoffMs + " ORDER BY " + table + "_start__time ASC";
        try (Cursor c = rawQuery(db, sql)) {
            while (c.moveToNext()) {
                String dev = c.isNull(3) ? "" : c.getString(3);
                if (excludeDev != null && excludeDev.equals(dev)) continue;
                long stMs = c.getLong(0);
                boolean fromBin = false;
                if (!c.isNull(2)) {
                    byte[] raw = c.getType(2) == Cursor.FIELD_TYPE_BLOB ? c.getBlob(2) : null;
                    String str = c.getType(2) == Cursor.FIELD_TYPE_STRING ? c.getString(2) : null;
                    String json = decodeGzipOrBase64(raw, str);
                    if (json != null && json.startsWith("[")) {
                        JSONArray ba = new JSONArray(json);
                        for (int i = 0; i < ba.length(); i++) {
                            JSONObject item = ba.getJSONObject(i);
                            double v = item.optDouble(binKey, Double.NaN);
                            long ts = item.optLong("start_time", stMs);
                            if (!Double.isNaN(v) && v >= minV && v <= maxV) {
                                dedup.put(ts / 1000L, v);
                                fromBin = true;
                            }
                        }
                    }
                }
                if (!fromBin && !c.isNull(1)) {
                    double v = c.getDouble(1);
                    if (v >= minV && v <= maxV) dedup.put(stMs / 1000L, v);
                }
            }
        } catch (Throwable t) { log("readScalarSamples(" + table + ") error: " + t); }
        JSONArray arr = new JSONArray();
        for (Map.Entry<Long, Double> e : dedup.entrySet()) {
            try {
                JSONObject o = new JSONObject();
                o.put("timeSec", e.getKey());
                o.put("value", e.getValue());
                arr.put(o);
            } catch (Throwable ignored) {}
        }
        return arr;
    }

    private static JSONArray readStress(Object db, long cutoffMs, String excludeDev) {
        JSONArray arr = new JSONArray();
        String sql = "SELECT " + T_STRESS + "_start__time, " + T_STRESS + "_score, " + T_STRESS + "_deviceuuid " +
                "FROM " + T_STRESS + " WHERE " + T_STRESS + "_start__time >= " + cutoffMs + " ORDER BY " + T_STRESS + "_start__time ASC";
        try (Cursor c = rawQuery(db, sql)) {
            while (c.moveToNext()) {
                String dev = c.isNull(2) ? "" : c.getString(2);
                if (excludeDev != null && excludeDev.equals(dev)) continue;
                int score = (int) Math.round(c.getDouble(1));
                if (score < 0 || score > 100) continue;
                JSONObject o = new JSONObject();
                o.put("timeSec", c.getLong(0) / 1000L);
                o.put("score", score);
                arr.put(o);
            }
        } catch (Throwable t) { log("readStress error: " + t); }
        return arr;
    }

    private static void readStepBins(Object db, long cutoffMs, String excludeDev,
                                     JSONArray stepsOut, JSONArray calsOut, JSONArray standsOut) {
        Set<Long> standHours = new HashSet<>();
        String sql = "SELECT " + T_STEPS + "_start__time, " + T_STEPS + "_count, " + T_STEPS + "_distance, " +
                T_STEPS + "_calorie, " + T_STEPS + "_deviceuuid FROM " + T_STEPS +
                " WHERE " + T_STEPS + "_start__time >= " + cutoffMs + " ORDER BY " + T_STEPS + "_start__time ASC";
        try (Cursor c = rawQuery(db, sql)) {
            while (c.moveToNext()) {
                String dev = c.isNull(4) ? "" : c.getString(4);
                if (excludeDev != null && excludeDev.equals(dev)) continue;
                long tSec = c.getLong(0) / 1000L;
                int cnt = c.getInt(1);
                double dist = c.isNull(2) ? 0.0 : c.getDouble(2);
                double cal = c.isNull(3) ? 0.0 : c.getDouble(3);
                if (cnt <= 0 && cal <= 0.0) continue;
                if (cnt > 0) {
                    JSONObject s = new JSONObject();
                    s.put("timeSec", tSec); s.put("count", cnt); s.put("distance", dist); s.put("calories", cal);
                    stepsOut.put(s);
                }
                if (cal > 0.0) {
                    JSONObject k = new JSONObject();
                    k.put("timeSec", tSec); k.put("calories", cal);
                    calsOut.put(k);
                }
                if (cnt >= 100) {
                    long hourStart = (tSec / 3600L) * 3600L;
                    if (standHours.add(hourStart)) {
                        JSONObject st = new JSONObject();
                        st.put("startSec", hourStart); st.put("endSec", hourStart + 3600L);
                        standsOut.put(st);
                    }
                }
            }
        } catch (Throwable t) { log("readStepBins error: " + t); }
    }

    private static JSONArray readFloors(Object db, long cutoffMs) {
        JSONArray arr = new JSONArray();
        String sql = "SELECT " + T_DAY + "_day__time, " + T_DAY + "_floor__count FROM " + T_DAY +
                " WHERE " + T_DAY + "_day__time >= " + cutoffMs + " AND " + T_DAY + "_floor__count > 0";
        try (Cursor c = rawQuery(db, sql)) {
            while (c.moveToNext()) {
                JSONObject o = new JSONObject();
                o.put("startSec", c.getLong(0) / 1000L);
                o.put("floors", c.getInt(1));
                arr.put(o);
            }
        } catch (Throwable t) { log("readFloors error: " + t); }
        return arr;
    }

    private static JSONArray readSleep(Object db, long cutoffMs, int defaultTz, String excludeDev) {
        Map<String, JSONObject> sessions = new LinkedHashMap<>();
        String sql = "SELECT s." + T_SLEEP + "_datauuid, s." + T_SLEEP + "_start__time, s." + T_SLEEP + "_end__time, " +
                "s." + T_SLEEP + "_time__offset, s." + T_SLEEP + "_deviceuuid, " +
                "g." + T_STAGE + "_start__time, g." + T_STAGE + "_end__time, g." + T_STAGE + "_stage " +
                "FROM " + T_SLEEP + " s LEFT JOIN " + T_STAGE + " g ON g." + T_STAGE + "_sleep__id = s." + T_SLEEP + "_datauuid " +
                "WHERE s." + T_SLEEP + "_start__time >= " + cutoffMs + " ORDER BY s." + T_SLEEP + "_start__time, g." + T_STAGE + "_start__time";
        try (Cursor c = rawQuery(db, sql)) {
            while (c.moveToNext()) {
                String dev = c.isNull(4) ? "" : c.getString(4);
                if (excludeDev != null && excludeDev.equals(dev)) continue;
                String id = c.getString(0);
                if (id == null) continue;
                JSONObject s = sessions.get(id);
                if (s == null) {
                    long bed = c.getLong(1) / 1000L;
                    long wake = c.getLong(2) / 1000L;
                    if (wake <= bed) continue;
                    s = new JSONObject();
                    s.put("bedSec", bed); s.put("wakeSec", wake);
                    s.put("tzOffsetSec", c.isNull(3) ? defaultTz : (int) (c.getLong(3) / 1000L));
                    s.put("stages", new JSONArray());
                    s.put("deepMin", 0); s.put("lightMin", 0); s.put("remMin", 0); s.put("wakeMin", 0); s.put("wakeCount", 0);
                    sessions.put(id, s);
                }
                if (!c.isNull(5) && !c.isNull(6) && !c.isNull(7)) {
                    long sst = c.getLong(5) / 1000L;
                    long sen = c.getLong(6) / 1000L;
                    int sStage = c.getInt(7);
                    int miStage = mapSamsungStageToMi(sStage);
                    if (sen > sst && miStage > 0) {
                        JSONObject item = new JSONObject();
                        item.put("startSec", sst); item.put("endSec", sen); item.put("miStage", miStage);
                        s.getJSONArray("stages").put(item);
                        int mins = (int) Math.max(1, (sen - sst) / 60);
                        if (sStage == 40003) s.put("deepMin", s.getInt("deepMin") + mins);
                        else if (sStage == 40002) s.put("lightMin", s.getInt("lightMin") + mins);
                        else if (sStage == 40004) s.put("remMin", s.getInt("remMin") + mins);
                        else if (sStage == 40001) {
                            s.put("wakeMin", s.getInt("wakeMin") + mins);
                            s.put("wakeCount", s.getInt("wakeCount") + 1);
                        }
                    }
                }
            }
        } catch (Throwable t) { log("readSleep error: " + t); }
        JSONArray arr = new JSONArray();
        for (JSONObject s : sessions.values()) {
            try {
                int sleepMin = s.getInt("deepMin") + s.getInt("lightMin") + s.getInt("remMin");
                if (sleepMin <= 0) {
                    sleepMin = (int) Math.max(1, (s.getLong("wakeSec") - s.getLong("bedSec")) / 60);
                    s.put("lightMin", sleepMin);
                }
                s.put("sleepMin", sleepMin);
                arr.put(s);
            } catch (Throwable ignored) {}
        }
        return arr;
    }

    private static int mapSamsungStageToMi(int s) {
        switch (s) { case 40001: return 5; case 40002: return 2; case 40003: return 3; case 40004: return 4; default: return 2; }
    }

    private static int mapMiStageToSamsung(int m) {
        switch (m) { case 5: return 40001; case 2: return 40002; case 3: return 40003; case 4: return 40004; default: return 40002; }
    }

    // ---------- Import: Mi Health -> Samsung Health (M2S) ----------

    private static Bundle handleImport(String argJson) {
        Object db = null;
        try {
            File qFile = new File(SyncContract.SHEALTH_WORK_DIR, SyncContract.FILE_M2S_QUEUE);
            if (!qFile.exists()) return makeBundle(false, "未找到小米导出队列文件 m2s_queue.json");
            JSONObject q = new JSONObject(readText(qFile));
            db = openSecureDb();
            String devUuid = ensureXiaomiDeviceUuid();
            long nowMs = System.currentTimeMillis();

            StringBuilder summary = new StringBuilder();
            int total = 0;

            JSONArray weightArr = q.optJSONArray("weight");
            if (weightArr != null && weightArr.length() > 0) {
                int n = insertWeights(db, weightArr, devUuid, nowMs);
                total += n; summary.append("体重=").append(n).append(" ");
                notifyDataInserted("com.samsung.health.weight", n);
            }
            JSONArray hrArr = q.optJSONArray("hr");
            if (hrArr != null && hrArr.length() > 0) {
                int n = insertHr(db, hrArr, devUuid, nowMs);
                total += n; summary.append("心率=").append(n).append(" ");
                notifyDataInserted("com.samsung.health.heart_rate", n);
            }
            JSONArray spo2Arr = q.optJSONArray("spo2");
            if (spo2Arr != null && spo2Arr.length() > 0) {
                int n = insertSpo2(db, spo2Arr, devUuid, nowMs);
                total += n; summary.append("血氧=").append(n).append(" ");
                notifyDataInserted("com.samsung.health.oxygen_saturation", n);
            }
            JSONArray stressArr = q.optJSONArray("stress");
            if (stressArr != null && stressArr.length() > 0) {
                int n = insertStress(db, stressArr, devUuid, nowMs);
                total += n; summary.append("压力=").append(n).append(" ");
                notifyDataInserted("com.samsung.shealth.stress", n);
            }
            JSONArray stepArr = q.optJSONArray("steps");
            if (stepArr != null && stepArr.length() > 0) {
                int n = insertSteps(db, stepArr, devUuid, nowMs);
                total += n; summary.append("步数=").append(n).append(" ");
                notifyDataInserted("com.samsung.health.step_count", n);
            }
            JSONArray sleepArr = q.optJSONArray("sleep");
            if (sleepArr != null && sleepArr.length() > 0) {
                int n = insertSleep(db, sleepArr, devUuid, nowMs);
                total += n; summary.append("睡眠=").append(n).append(" ");
                notifyDataInserted("com.samsung.health.sleep", n);
            }

            Bundle b = makeBundle(true, "三星写入完成 (共 " + total + " 条): " + summary.toString().trim());
            b.putInt("record_count", total);
            return b;
        } catch (Throwable t) {
            log("handleImport error: " + t);
            return makeBundle(false, "三星写入失败: " + t.getMessage());
        } finally {
            closeDb(db);
        }
    }

    private static int insertWeights(Object db, JSONArray arr, String devUuid, long nowMs) throws Exception {
        Set<String> cols = getTableColumns(db, T_WEIGHT);
        if (cols.isEmpty()) return 0;
        int inserted = 0;
        XposedHelpers.callMethod(db, "beginTransaction");
        try {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject r = arr.getJSONObject(i);
                long startMs = r.getLong("timeSec") * 1000L;
                long tzMs = r.optInt("tzOffsetSec", 28800) * 1000L;
                ContentValues cv = new ContentValues();
                putIfExists(cv, cols, T_WEIGHT + "_datauuid", deterministicUuid("weight", startMs));
                putIfExists(cv, cols, T_WEIGHT + "_deviceuuid", devUuid);
                putIfExists(cv, cols, T_WEIGHT + "_pkg__name", SyncContract.PKG_SHEALTH);
                putIfExists(cv, cols, T_WEIGHT + "_create__time", nowMs);
                putIfExists(cv, cols, T_WEIGHT + "_update__time", nowMs);
                putIfExists(cv, cols, T_WEIGHT + "_start__time", startMs);
                putIfExists(cv, cols, T_WEIGHT + "_time__offset", tzMs);
                putIfExists(cv, cols, T_WEIGHT + "_weight", (float) r.getDouble("weight"));

                double fat = r.optDouble("bodyFat", 0.0);
                if (fat > 0) {
                    putIfExists(cv, cols, T_WEIGHT + "_body__fat", (float) fat);
                    putIfExists(cv, cols, T_WEIGHT + "_body__fat__mass", (float) (r.getDouble("weight") * fat / 100.0));
                }
                double muscle = r.optDouble("muscleMass", 0.0);
                if (muscle > 0) {
                    putIfExists(cv, cols, T_WEIGHT + "_muscle__mass", (float) muscle);
                    putIfExists(cv, cols, T_WEIGHT + "_skeletal__muscle__mass", (float) muscle);
                }
                double water = r.optDouble("water", 0.0);
                if (water > 0) putIfExists(cv, cols, T_WEIGHT + "_total__body__water", (float) water);
                double bmr = r.optDouble("bmr", 0.0);
                if (bmr > 0) putIfExists(cv, cols, T_WEIGHT + "_basal__metabolic__rate", (int) Math.round(bmr));
                putIfExists(cv, cols, T_WEIGHT + "_comment", "Synced from Xiaomi Mi Health");
                if (insertWithConflictIgnore(db, T_WEIGHT, cv) > 0) inserted++;
            }
            XposedHelpers.callMethod(db, "setTransactionSuccessful");
        } finally { XposedHelpers.callMethod(db, "endTransaction"); }
        return inserted;
    }

    private static int insertHr(Object db, JSONArray arr, String devUuid, long nowMs) throws Exception {
        Set<String> cols = getTableColumns(db, T_HR);
        if (cols.isEmpty()) return 0;
        int inserted = 0;
        XposedHelpers.callMethod(db, "beginTransaction");
        try {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject r = arr.getJSONObject(i);
                long startMs = r.getLong("timeSec") * 1000L;
                long tzMs = r.optInt("tzOffsetSec", 28800) * 1000L;
                float bpm = (float) r.getDouble("bpm");
                ContentValues cv = new ContentValues();
                putIfExists(cv, cols, T_HR + "_datauuid", deterministicUuid("hr", startMs));
                putIfExists(cv, cols, T_HR + "_deviceuuid", devUuid);
                putIfExists(cv, cols, T_HR + "_pkg__name", SyncContract.PKG_SHEALTH);
                putIfExists(cv, cols, T_HR + "_create__time", nowMs);
                putIfExists(cv, cols, T_HR + "_update__time", nowMs);
                putIfExists(cv, cols, T_HR + "_start__time", startMs);
                putIfExists(cv, cols, T_HR + "_end__time", startMs + 60_000L);
                putIfExists(cv, cols, T_HR + "_time__offset", tzMs);
                putIfExists(cv, cols, T_HR + "_heart__rate", bpm);
                putIfExists(cv, cols, T_HR + "_min", bpm);
                putIfExists(cv, cols, T_HR + "_max", bpm);
                putIfExists(cv, cols, T_HR + "_heart__beat__count", 1);
                if (insertWithConflictIgnore(db, T_HR, cv) > 0) inserted++;
            }
            XposedHelpers.callMethod(db, "setTransactionSuccessful");
        } finally { XposedHelpers.callMethod(db, "endTransaction"); }
        return inserted;
    }

    private static int insertSpo2(Object db, JSONArray arr, String devUuid, long nowMs) throws Exception {
        Set<String> cols = getTableColumns(db, T_SPO2);
        if (cols.isEmpty()) return 0;
        int inserted = 0;
        XposedHelpers.callMethod(db, "beginTransaction");
        try {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject r = arr.getJSONObject(i);
                long startMs = r.getLong("timeSec") * 1000L;
                long tzMs = r.optInt("tzOffsetSec", 28800) * 1000L;
                float spo2 = (float) r.getDouble("spo2");
                ContentValues cv = new ContentValues();
                putIfExists(cv, cols, T_SPO2 + "_datauuid", deterministicUuid("spo2", startMs));
                putIfExists(cv, cols, T_SPO2 + "_deviceuuid", devUuid);
                putIfExists(cv, cols, T_SPO2 + "_pkg__name", SyncContract.PKG_SHEALTH);
                putIfExists(cv, cols, T_SPO2 + "_create__time", nowMs);
                putIfExists(cv, cols, T_SPO2 + "_update__time", nowMs);
                putIfExists(cv, cols, T_SPO2 + "_start__time", startMs);
                putIfExists(cv, cols, T_SPO2 + "_end__time", startMs + 60_000L);
                putIfExists(cv, cols, T_SPO2 + "_time__offset", tzMs);
                putIfExists(cv, cols, T_SPO2 + "_spo2", spo2);
                putIfExists(cv, cols, T_SPO2 + "_min", spo2);
                putIfExists(cv, cols, T_SPO2 + "_max", spo2);
                if (insertWithConflictIgnore(db, T_SPO2, cv) > 0) inserted++;
            }
            XposedHelpers.callMethod(db, "setTransactionSuccessful");
        } finally { XposedHelpers.callMethod(db, "endTransaction"); }
        return inserted;
    }

    private static int insertStress(Object db, JSONArray arr, String devUuid, long nowMs) throws Exception {
        Set<String> cols = getTableColumns(db, T_STRESS);
        if (cols.isEmpty()) return 0;
        int inserted = 0;
        XposedHelpers.callMethod(db, "beginTransaction");
        try {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject r = arr.getJSONObject(i);
                long startMs = r.getLong("timeSec") * 1000L;
                long tzMs = r.optInt("tzOffsetSec", 28800) * 1000L;
                float score = (float) r.getDouble("score");
                ContentValues cv = new ContentValues();
                putIfExists(cv, cols, T_STRESS + "_datauuid", deterministicUuid("stress", startMs));
                putIfExists(cv, cols, T_STRESS + "_deviceuuid", devUuid);
                putIfExists(cv, cols, T_STRESS + "_pkg__name", SyncContract.PKG_SHEALTH);
                putIfExists(cv, cols, T_STRESS + "_create__time", nowMs);
                putIfExists(cv, cols, T_STRESS + "_update__time", nowMs);
                putIfExists(cv, cols, T_STRESS + "_start__time", startMs);
                putIfExists(cv, cols, T_STRESS + "_end__time", startMs + 60_000L);
                putIfExists(cv, cols, T_STRESS + "_time__offset", tzMs);
                putIfExists(cv, cols, T_STRESS + "_score", score);
                putIfExists(cv, cols, T_STRESS + "_min", score);
                putIfExists(cv, cols, T_STRESS + "_max", score);
                if (insertWithConflictIgnore(db, T_STRESS, cv) > 0) inserted++;
            }
            XposedHelpers.callMethod(db, "setTransactionSuccessful");
        } finally { XposedHelpers.callMethod(db, "endTransaction"); }
        return inserted;
    }

    private static int insertSteps(Object db, JSONArray arr, String devUuid, long nowMs) throws Exception {
        Set<String> cols = getTableColumns(db, T_STEPS);
        if (cols.isEmpty()) return 0;
        int inserted = 0;
        XposedHelpers.callMethod(db, "beginTransaction");
        try {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject r = arr.getJSONObject(i);
                long startMs = r.getLong("startSec") * 1000L;
                long endMs = r.getLong("endSec") * 1000L;
                long tzMs = r.optInt("tzOffsetSec", 28800) * 1000L;
                ContentValues cv = new ContentValues();
                putIfExists(cv, cols, T_STEPS + "_datauuid", deterministicUuid("steps", startMs));
                putIfExists(cv, cols, T_STEPS + "_deviceuuid", devUuid);
                putIfExists(cv, cols, T_STEPS + "_pkg__name", SyncContract.PKG_SHEALTH);
                putIfExists(cv, cols, T_STEPS + "_create__time", nowMs);
                putIfExists(cv, cols, T_STEPS + "_update__time", nowMs);
                putIfExists(cv, cols, T_STEPS + "_start__time", startMs);
                putIfExists(cv, cols, T_STEPS + "_end__time", endMs);
                putIfExists(cv, cols, T_STEPS + "_time__offset", tzMs);
                putIfExists(cv, cols, T_STEPS + "_count", r.getInt("count"));
                putIfExists(cv, cols, T_STEPS + "_distance", (float) r.optDouble("distance", 0.0));
                putIfExists(cv, cols, T_STEPS + "_calorie", (float) r.optDouble("calories", 0.0));
                if (insertWithConflictIgnore(db, T_STEPS, cv) > 0) inserted++;
            }
            XposedHelpers.callMethod(db, "setTransactionSuccessful");
        } finally { XposedHelpers.callMethod(db, "endTransaction"); }
        return inserted;
    }

    private static int insertSleep(Object db, JSONArray arr, String devUuid, long nowMs) throws Exception {
        Set<String> sCols = getTableColumns(db, T_SLEEP);
        Set<String> gCols = getTableColumns(db, T_STAGE);
        if (sCols.isEmpty()) return 0;
        int inserted = 0;
        XposedHelpers.callMethod(db, "beginTransaction");
        try {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject r = arr.getJSONObject(i);
                long bedMs = r.getLong("bedSec") * 1000L;
                long wakeMs = r.getLong("wakeSec") * 1000L;
                long tzMs = r.optInt("tzOffsetSec", 28800) * 1000L;
                String sleepUuid = deterministicUuid("sleep", bedMs);
                ContentValues cv = new ContentValues();
                putIfExists(cv, sCols, T_SLEEP + "_datauuid", sleepUuid);
                putIfExists(cv, sCols, T_SLEEP + "_deviceuuid", devUuid);
                putIfExists(cv, sCols, T_SLEEP + "_pkg__name", SyncContract.PKG_SHEALTH);
                putIfExists(cv, sCols, T_SLEEP + "_create__time", nowMs);
                putIfExists(cv, sCols, T_SLEEP + "_update__time", nowMs);
                putIfExists(cv, sCols, T_SLEEP + "_start__time", bedMs);
                putIfExists(cv, sCols, T_SLEEP + "_end__time", wakeMs);
                putIfExists(cv, sCols, T_SLEEP + "_time__offset", tzMs);
                if (insertWithConflictIgnore(db, T_SLEEP, cv) > 0) {
                    inserted++;
                    JSONArray items = r.optJSONArray("items");
                    if (items != null && !gCols.isEmpty()) {
                        for (int j = 0; j < items.length(); j++) {
                            JSONObject it = items.getJSONObject(j);
                            long sst = it.optLong("start_time", 0) * 1000L;
                            long sen = it.optLong("end_time", 0) * 1000L;
                            if (sen <= sst) continue;
                            ContentValues gcv = new ContentValues();
                            putIfExists(gcv, gCols, T_STAGE + "_datauuid", deterministicUuid("stage:" + sleepUuid, sst));
                            putIfExists(gcv, gCols, T_STAGE + "_deviceuuid", devUuid);
                            putIfExists(gcv, gCols, T_STAGE + "_pkg__name", SyncContract.PKG_SHEALTH);
                            putIfExists(gcv, gCols, T_STAGE + "_create__time", nowMs);
                            putIfExists(gcv, gCols, T_STAGE + "_update__time", nowMs);
                            putIfExists(gcv, gCols, T_STAGE + "_start__time", sst);
                            putIfExists(gcv, gCols, T_STAGE + "_end__time", sen);
                            putIfExists(gcv, gCols, T_STAGE + "_time__offset", tzMs);
                            putIfExists(gcv, gCols, T_STAGE + "_sleep__id", sleepUuid);
                            putIfExists(gcv, gCols, T_STAGE + "_stage", mapMiStageToSamsung(it.optInt("state", 2)));
                            insertWithConflictIgnore(db, T_STAGE, gcv);
                        }
                    }
                }
            }
            XposedHelpers.callMethod(db, "setTransactionSuccessful");
        } finally { XposedHelpers.callMethod(db, "endTransaction"); }
        return inserted;
    }

    private static long insertWithConflictIgnore(Object db, String table, ContentValues cv) {
        try {
            Object res = XposedHelpers.callMethod(db, "insertWithOnConflict", table, null, cv, 4);
            return res instanceof Long ? (Long) res : -1L;
        } catch (Throwable t) { return -1L; }
    }

    private static Set<String> getTableColumns(Object db, String table) {
        Set<String> cols = new HashSet<>();
        try (Cursor c = rawQuery(db, "PRAGMA table_info(" + table + ")")) {
            while (c.moveToNext()) cols.add(c.getString(1));
        } catch (Throwable ignored) {}
        return cols;
    }

    private static void putIfExists(ContentValues cv, Set<String> cols, String col, Object val) {
        if (!cols.contains(col) || val == null) return;
        if (val instanceof String) cv.put(col, (String) val);
        else if (val instanceof Long) cv.put(col, (Long) val);
        else if (val instanceof Integer) cv.put(col, (Integer) val);
        else if (val instanceof Float) cv.put(col, (Float) val);
        else if (val instanceof Double) cv.put(col, (Double) val);
    }

    private static void notifyDataInserted(String dataType, int count) {
        if (count <= 0) return;
        try {
            Class<?> mgrCls = XposedHelpers.findClassIfExists(GENERIC_DB_MGR_CLASS, sLoader);
            if (mgrCls != null) {
                Object mgr = XposedHelpers.callStaticMethod(mgrCls, "getInstance");
                if (mgr != null) XposedHelpers.callMethod(mgr, "notifyDataInserted", dataType, Collections.emptyList());
            }
        } catch (Throwable ignored) {}
    }

    private static String deterministicUuid(String tag, long tsMs) {
        return UUID.nameUUIDFromBytes(("smhs:" + tag + ":" + tsMs).getBytes(StandardCharsets.UTF_8)).toString();
    }

    private static String decodeGzipOrBase64(byte[] blob, String b64) {
        try {
            byte[] data = blob;
            if (data == null && b64 != null && !b64.isEmpty()) data = Base64.decode(b64, Base64.DEFAULT);
            if (data == null || data.length < 2) return null;
            if ((data[0] & 0xff) == 0x1f && (data[1] & 0xff) == 0x8b) {
                try (GZIPInputStream gis = new GZIPInputStream(new ByteArrayInputStream(data));
                     ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
                    byte[] buf = new byte[4096];
                    int n;
                    while ((n = gis.read(buf)) > 0) bos.write(buf, 0, n);
                    return bos.toString("UTF-8");
                }
            }
            return new String(data, StandardCharsets.UTF_8);
        } catch (Throwable ignored) { return null; }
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
        XposedBridge.log(SyncContract.TAG + "/SHealth: " + msg);
    }
}
