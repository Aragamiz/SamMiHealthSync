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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.TreeMap;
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
    private static final String T_FLOORS_DAY = "com_samsung_shealth_tracker_floors__day__summary";
    private static final String T_FLOORS = "com_samsung_health_floors__climbed";
    private static final String T_BREATH = "com_samsung_health_respiratory__rate";
    private static final String T_HRV = "com_samsung_health_hrv";
    private static final String T_EXERCISE = "com_samsung_health_exercise";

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
                                param.setResult(handleProbe(arg));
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

    private static Bundle handleProbe(String arg) {
        Object db = null;
        try {
            db = openSecureDb();
            String devUuid = ensureXiaomiDeviceUuid();
            if ("inspect".equals(arg)) {
                JSONObject report = inspectSecureDb(db);
                if (sApp != null) {
                    File dir = new File(sApp.getFilesDir(), SyncContract.WORK_SUBDIR);
                    if (!dir.exists()) dir.mkdirs();
                    writeText(new File(dir, "db_inspect.json"), report.toString(2));
                }
                return makeBundle(true, "inspect ok bytes=" + report.toString().length());
            }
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

    private static JSONObject inspectSecureDb(Object db) throws Exception {
        JSONObject root = new JSONObject();
        JSONArray tables = new JSONArray();
        try (Cursor c = rawQuery(db, "SELECT name FROM sqlite_master WHERE type='table' ORDER BY name")) {
            while (c.moveToNext()) tables.put(c.getString(0));
        }
        root.put("allTablesCount", tables.length());
        String[] interesting = {
            "com_samsung_health_sleep",
            "com_samsung_shealth_sleep",
            "com_samsung_shealth_sleep_combined",
            "com_samsung_health_sleep__stage",
            "com_samsung_shealth_stress",
            "com_samsung_health_floors__climbed",
            "com_samsung_shealth_tracker_floors__day__summary",
            "com_samsung_shealth_activity_day__summary",
            "com_samsung_health_respiratory__rate",
            "com_samsung_health_hrv",
            "com_samsung_health_weight",
            "com_samsung_health_exercise"
        };
        JSONObject details = new JSONObject();
        for (String t : interesting) {
            JSONObject td = new JSONObject();
            Set<String> cols = getTableColumns(db, t);
            td.put("exists", !cols.isEmpty());
            if (!cols.isEmpty()) {
                td.put("cols", new JSONArray(cols));
                JSONArray rows = new JSONArray();
                try (Cursor c = rawQuery(db, "SELECT * FROM " + t + " ORDER BY rowid DESC LIMIT 3")) {
                    int n = c.getColumnCount();
                    while (c.moveToNext()) {
                        JSONObject r = new JSONObject();
                        for (int i = 0; i < n; i++) {
                            String cn = c.getColumnName(i);
                            int tp = c.getType(i);
                            if (tp == Cursor.FIELD_TYPE_NULL) continue;
                            if (tp == Cursor.FIELD_TYPE_INTEGER) r.put(cn, c.getLong(i));
                            else if (tp == Cursor.FIELD_TYPE_FLOAT) r.put(cn, c.getDouble(i));
                            else if (tp == Cursor.FIELD_TYPE_STRING) {
                                String sv = c.getString(i);
                                if (cn.contains("binning") && sv != null && sv.length() > 80) {
                                    String dec = decodeGzipOrBase64(null, sv);
                                    r.put(cn + "_decoded", dec != null ? dec.substring(0, Math.min(dec.length(), 400)) : sv.substring(0, 120));
                                } else {
                                    r.put(cn, sv != null && sv.length() > 240 ? sv.substring(0, 240) : sv);
                                }
                            } else if (tp == Cursor.FIELD_TYPE_BLOB) {
                                byte[] b = c.getBlob(i);
                                String dec = decodeGzipOrBase64(b, null);
                                r.put(cn + "_blob_len", b != null ? b.length : 0);
                                if (dec != null) r.put(cn + "_decoded", dec.substring(0, Math.min(dec.length(), 400)));
                            }
                        }
                        rows.put(r);
                    }
                } catch (Throwable e) {
                    td.put("queryErr", e.toString());
                }
                td.put("rows", rows);
            }
            details.put(t, td);
        }
        // Also find any table matching sleep|stress|floor|hrv|respir|exercise|weight|heart
        JSONArray matched = new JSONArray();
        for (int i = 0; i < tables.length(); i++) {
            String tn = tables.getString(i);
            if (tn.contains("sleep") || tn.contains("stress") || tn.contains("floor") || tn.contains("hrv")
                    || tn.contains("respir") || tn.contains("exercise") || tn.contains("weight")) {
                matched.put(tn);
            }
        }
        root.put("matchedTables", matched);
        root.put("details", details);
        return root;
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

            JSONArray hr = (cats.contains("hr") || cats.contains("sleep"))
                    ? readScalarSamples(db, T_HR, "heart_rate", T_HR + "_heart__rate", T_HR + "_binning__data", 25, 240, cutoffMs, excludeDev)
                    : null;
            JSONArray spo2 = (cats.contains("spo2") || cats.contains("sleep"))
                    ? readScalarSamples(db, T_SPO2, "spo2", T_SPO2 + "_spo2", T_SPO2 + "_binning", 50, 100, cutoffMs, excludeDev)
                    : null;

            if (cats.contains("hr") && hr != null) {
                out.put("hr", hr); total += hr.length(); summary.append("心率=").append(hr.length()).append(" ");
            }
            if (cats.contains("spo2") && spo2 != null) {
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
                JSONArray activeStages = new JSONArray();
                JSONArray intensity = new JSONArray();
                readStepBins(db, cutoffMs, tzOffsetSec, excludeDev, steps, cals, stands, activeStages, intensity);
                if (cats.contains("steps")) {
                    out.put("steps", steps); out.put("calories", cals);
                    total += steps.length(); summary.append("步数=").append(steps.length()).append(" ");
                }
                if (cats.contains("activity")) {
                    out.put("validStand", stands);
                    JSONArray floors = readFloors(db, cutoffMs, tzOffsetSec);
                    out.put("floors", floors);
                    out.put("activeStages", activeStages);
                    out.put("intensity", intensity);
                    total += stands.length() + floors.length() + activeStages.length();
                    summary.append("站立=").append(stands.length())
                            .append(" 楼层=").append(floors.length())
                            .append(" 活动段=").append(activeStages.length()).append(" ");
                }
            }
            if (cats.contains("sleep")) {
                JSONArray sleep = readSleep(db, cutoffMs, tzOffsetSec, excludeDev, hr, spo2);
                out.put("sleep", sleep); total += sleep.length(); summary.append("睡眠=").append(sleep.length()).append(" ");
            }
            if (cats.contains("weight")) {
                JSONArray weight = readWeights(db, cutoffMs, tzOffsetSec, excludeDev);
                out.put("weight", weight); total += weight.length(); summary.append("体重=").append(weight.length()).append(" ");
            }
            if (cats.contains("exercise")) {
                JSONArray ex = readExercises(db, cutoffMs, tzOffsetSec, excludeDev);
                out.put("exercise", ex); total += ex.length(); summary.append("运动=").append(ex.length()).append(" ");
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
        StringBuilder sb = new StringBuilder();
        sb.append("SELECT ").append(T_WEIGHT).append("_start__time, ")
          .append(T_WEIGHT).append("_weight, ")
          .append(T_WEIGHT).append("_time__offset, ")
          .append(T_WEIGHT).append("_deviceuuid");
        String[] optCols = {
            T_WEIGHT + "_bmi",
            T_WEIGHT + "_body__fat",
            T_WEIGHT + "_body__fat__mass",
            T_WEIGHT + "_skeletal__muscle__mass",
            T_WEIGHT + "_skeletal__muscle",
            T_WEIGHT + "_muscle__mass",
            T_WEIGHT + "_total__body__water",
            T_WEIGHT + "_basal__metabolic__rate",
            T_WEIGHT + "_vfa__level",
            T_WEIGHT + "_fat__free__mass"
        };
        for (String col : optCols) {
            sb.append(cols.contains(col) ? ", " + col : ", NULL");
        }
        sb.append(" FROM ").append(T_WEIGHT)
          .append(" WHERE ").append(T_WEIGHT).append("_start__time >= ").append(cutoffMs)
          .append(" ORDER BY ").append(T_WEIGHT).append("_start__time ASC");
        try (Cursor c = rawQuery(db, sb.toString())) {
            while (c.moveToNext()) {
                String dev = c.isNull(3) ? "" : c.getString(3);
                if (excludeDev != null && excludeDev.equals(dev)) continue;
                double w = c.getDouble(1);
                if (w <= 10.0 || w > 350.0) continue;
                JSONObject o = new JSONObject();
                o.put("timeSec", c.getLong(0) / 1000L);
                o.put("weight", w);
                o.put("tzOffsetSec", c.isNull(2) ? defaultTz : (int) (c.getLong(2) / 1000L));
                double bmi = c.isNull(4) ? 0.0 : c.getDouble(4);
                double bodyFat = c.isNull(5) ? 0.0 : c.getDouble(5);
                double fatMass = c.isNull(6) ? 0.0 : c.getDouble(6);
                double skelMassKg = c.isNull(7) ? 0.0 : c.getDouble(7);
                double skelPct = c.isNull(8) ? 0.0 : c.getDouble(8);
                double musclePctOrKg = c.isNull(9) ? 0.0 : c.getDouble(9);
                double waterKgOrPct = c.isNull(10) ? 0.0 : c.getDouble(10);
                double bmr = c.isNull(11) ? 0.0 : c.getDouble(11);
                double vfa = c.isNull(12) ? 0.0 : c.getDouble(12);
                double fatFreeKg = c.isNull(13) ? 0.0 : c.getDouble(13);

                if (bodyFat <= 0 && fatMass > 0) bodyFat = (fatMass / w) * 100.0;
                if (fatMass <= 0 && bodyFat > 0) fatMass = w * bodyFat / 100.0;
                if (fatFreeKg <= 0 && fatMass > 0) fatFreeKg = w - fatMass;

                double waterKg = waterKgOrPct;
                double waterPct = 0.0;
                if (waterKgOrPct > 0) {
                    // Samsung Health TOTAL_BODY_WATER is kg (typically 25..65 kg); fallback if percentage-like
                    waterPct = (waterKg * 100.0) / w;
                }
                double muscleRate = 0.0;
                if (musclePctOrKg > 0 && musclePctOrKg <= 99.0) {
                    muscleRate = musclePctOrKg;
                } else if (skelMassKg > 0) {
                    muscleRate = Math.min(90.0, (skelMassKg / 0.56) * 100.0 / w);
                }
                if (skelMassKg <= 0 && skelPct > 0) skelMassKg = w * skelPct / 100.0;

                if (bmi > 0) o.put("bmi", bmi);
                if (bodyFat > 0) o.put("bodyFat", bodyFat);
                if (fatMass > 0) o.put("fatMass", fatMass);
                if (fatFreeKg > 0) o.put("fatFreeBody", fatFreeKg);
                if (skelMassKg > 0) o.put("skeletalMuscleMass", skelMassKg);
                if (muscleRate > 0) {
                    o.put("muscleRate", muscleRate);
                    o.put("muscleMassKg", w * muscleRate / 100.0);
                    o.put("muscleMass", skelMassKg > 0 ? skelMassKg : (w * muscleRate / 100.0));
                } else if (skelMassKg > 0) {
                    o.put("muscleMass", skelMassKg);
                }
                if (waterKg > 0) o.put("bodyMoistureMass", waterKg);
                if (waterPct > 0) {
                    o.put("water", waterPct);
                    o.put("waterRate", waterPct);
                }
                if (bmr > 0) o.put("bmr", bmr);
                if (vfa > 0) o.put("visceralFat", vfa);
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
        Map<Long, Integer> dedup = new LinkedHashMap<>();
        Set<String> cols = getTableColumns(db, T_STRESS);
        boolean hasBin = cols.contains(T_STRESS + "_binning__data");
        String sql = "SELECT " + T_STRESS + "_start__time, " + T_STRESS + "_score, " +
                (hasBin ? T_STRESS + "_binning__data" : "NULL") + ", " + T_STRESS + "_deviceuuid " +
                "FROM " + T_STRESS + " WHERE " + T_STRESS + "_start__time >= " + cutoffMs +
                " ORDER BY " + T_STRESS + "_start__time ASC";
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
                            if (item.has("flag") && item.optInt("flag", 1) == 0) continue;
                            double s = item.optDouble("score", -1);
                            long ts = item.optLong("start_time", stMs);
                            if (s >= 0 && s <= 100) {
                                // Clamp 0 to 1 so Xiaomi Stress chart displays calm readings instead of gaps
                                dedup.put(ts / 1000L, Math.max(1, (int) Math.round(s)));
                                fromBin = true;
                            }
                        }
                    }
                }
                if (!fromBin && !c.isNull(1)) {
                    int score = (int) Math.round(c.getDouble(1));
                    if (score >= 0 && score <= 100) {
                        dedup.put(stMs / 1000L, Math.max(1, score));
                    }
                }
            }
        } catch (Throwable t) { log("readStress error: " + t); }
        JSONArray arr = new JSONArray();
        for (Map.Entry<Long, Integer> e : dedup.entrySet()) {
            try {
                JSONObject o = new JSONObject();
                o.put("timeSec", e.getKey());
                o.put("score", e.getValue());
                arr.put(o);
            } catch (Throwable ignored) {}
        }
        return arr;
    }

    private static final class StepBucket {
        int count;
        double distance;
        double calories;
    }

    private static void readStepBins(Object db, long cutoffMs, int tzOffsetSec, String excludeDev,
                                     JSONArray stepsOut, JSONArray calsOut, JSONArray standsOut,
                                     JSONArray stagesOut, JSONArray intensityOut) {
        Map<Long, StepBucket> merged = new TreeMap<>();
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
                StepBucket b = merged.get(tSec);
                if (b == null) {
                    b = new StepBucket();
                    merged.put(tSec, b);
                }
                b.count += Math.max(0, cnt);
                b.distance += Math.max(0.0, dist);
                b.calories += Math.max(0.0, cal);
            }
        } catch (Throwable t) { log("readStepBins error: " + t); }

        Map<Long, Integer> hourSteps = new LinkedHashMap<>();
        Set<Long> standHours = new HashSet<>();
        long actStart = -1L, actLast = -1L;
        int actSteps = 0;
        double actDist = 0.0, actCal = 0.0;

        for (Map.Entry<Long, StepBucket> e : merged.entrySet()) {
            long tSec = e.getKey();
            StepBucket b = e.getValue();
            try {
                if (b.count > 0) {
                    JSONObject s = new JSONObject();
                    s.put("timeSec", tSec); s.put("count", b.count);
                    s.put("distance", b.distance); s.put("calories", b.calories);
                    stepsOut.put(s);
                }
                if (b.calories > 0.0) {
                    JSONObject k = new JSONObject();
                    k.put("timeSec", tSec); k.put("calories", b.calories);
                    calsOut.put(k);
                }
                long localHour = Math.floorDiv(tSec + tzOffsetSec, 3600L) * 3600L - tzOffsetSec;
                hourSteps.put(localHour, hourSteps.getOrDefault(localHour, 0) + b.count);

                if (b.count >= 80) {
                    intensityOut.put(tSec);
                }
                if (b.count >= 20) {
                    if (actStart < 0) {
                        actStart = tSec; actLast = tSec; actSteps = b.count; actDist = b.distance; actCal = b.calories;
                    } else if (tSec - actLast <= 180L) {
                        actLast = tSec; actSteps += b.count; actDist += b.distance; actCal += b.calories;
                    } else {
                        flushActiveStage(stagesOut, actStart, actLast + 60L, actSteps, actDist, actCal);
                        actStart = tSec; actLast = tSec; actSteps = b.count; actDist = b.distance; actCal = b.calories;
                    }
                }
            } catch (Throwable ignored) {}
        }
        if (actStart >= 0) {
            flushActiveStage(stagesOut, actStart, actLast + 60L, actSteps, actDist, actCal);
        }

        // Also pull moveHourly from activity_day__summary extra__data
        Set<String> dayCols = getTableColumns(db, T_DAY);
        if (dayCols.contains(T_DAY + "_extra__data")) {
            String daySql = "SELECT " + T_DAY + "_extra__data FROM " + T_DAY +
                    " WHERE " + T_DAY + "_day__time >= " + (cutoffMs - 86400_000L);
            try (Cursor dc = rawQuery(db, daySql)) {
                while (dc.moveToNext()) {
                    if (dc.isNull(0)) continue;
                    byte[] raw = dc.getType(0) == Cursor.FIELD_TYPE_BLOB ? dc.getBlob(0) : null;
                    String str = dc.getType(0) == Cursor.FIELD_TYPE_STRING ? dc.getString(0) : null;
                    String json = decodeGzipOrBase64(raw, str);
                    if (json == null || !json.startsWith("{")) continue;
                    JSONObject extra = new JSONObject(json);
                    JSONArray hList = extra.optJSONArray("hourlyDataList");
                    if (hList != null) {
                        for (int i = 0; i < hList.length(); i++) {
                            JSONObject h = hList.getJSONObject(i);
                            if (h.optBoolean("moveHourly", false)) {
                                long hs = h.optLong("startTime", 0) / 1000L;
                                if (hs > 0) hourSteps.putIfAbsent(hs, 100);
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {}
        }

        for (Map.Entry<Long, Integer> he : hourSteps.entrySet()) {
            if (he.getValue() >= 100 && standHours.add(he.getKey())) {
                try {
                    JSONObject st = new JSONObject();
                    st.put("startSec", he.getKey());
                    st.put("endSec", he.getKey() + 3600L);
                    standsOut.put(st);
                } catch (Throwable ignored) {}
            }
        }
    }

    private static void flushActiveStage(JSONArray out, long startSec, long endSec, int steps, double dist, double cal) {
        if (endSec - startSec < 180L || steps < 100) return;
        try {
            double spm = steps / ((endSec - startSec) / 60.0);
            int type = spm >= 135.0 ? 2 : 3; // ActiveStageType: 2=RUN, 3=WALK
            JSONObject o = new JSONObject();
            o.put("startSec", startSec);
            o.put("endSec", endSec);
            o.put("type", type);
            o.put("steps", steps);
            o.put("distance", (int) Math.round(dist));
            o.put("calories", (int) Math.round(cal));
            out.put(o);
        } catch (Throwable ignored) {}
    }

    private static JSONArray readFloors(Object db, long cutoffMs, int tzOffsetSec) {
        Map<Long, Integer> byDay = new LinkedHashMap<>();
        Set<String> fdCols = getTableColumns(db, T_FLOORS_DAY);
        if (fdCols.contains(T_FLOORS_DAY + "_day__time") && fdCols.contains(T_FLOORS_DAY + "_floor__count")) {
            String sql = "SELECT " + T_FLOORS_DAY + "_day__time, " + T_FLOORS_DAY + "_floor__count FROM " + T_FLOORS_DAY +
                    " WHERE " + T_FLOORS_DAY + "_day__time >= " + cutoffMs + " AND " + T_FLOORS_DAY + "_floor__count > 0" +
                    " ORDER BY " + T_FLOORS_DAY + "_day__time ASC";
            try (Cursor c = rawQuery(db, sql)) {
                while (c.moveToNext()) {
                    long localDayStart = (c.getLong(0) / 1000L) - tzOffsetSec;
                    int fl = c.getInt(1);
                    if (fl > 0) byDay.put(localDayStart, Math.max(fl, byDay.getOrDefault(localDayStart, 0)));
                }
            } catch (Throwable t) { log("readFloors(tracker) error: " + t); }
        }
        Set<String> fcCols = getTableColumns(db, T_FLOORS);
        if (fcCols.contains(T_FLOORS + "_start__time") && fcCols.contains(T_FLOORS + "_floor")) {
            Map<Long, Integer> climbedByDay = new LinkedHashMap<>();
            String sql = "SELECT " + T_FLOORS + "_start__time, " + T_FLOORS + "_floor FROM " + T_FLOORS +
                    " WHERE " + T_FLOORS + "_start__time >= " + cutoffMs + " AND " + T_FLOORS + "_floor > 0";
            try (Cursor c = rawQuery(db, sql)) {
                while (c.moveToNext()) {
                    long stSec = c.getLong(0) / 1000L;
                    long localDayStart = Math.floorDiv(stSec + tzOffsetSec, 86400L) * 86400L - tzOffsetSec;
                    int fl = (int) Math.round(c.getDouble(1));
                    climbedByDay.put(localDayStart, climbedByDay.getOrDefault(localDayStart, 0) + fl);
                }
            } catch (Throwable ignored) {}
            for (Map.Entry<Long, Integer> e : climbedByDay.entrySet()) {
                byDay.putIfAbsent(e.getKey(), e.getValue());
            }
        }
        String daySql = "SELECT " + T_DAY + "_day__time, " + T_DAY + "_floor__count FROM " + T_DAY +
                " WHERE " + T_DAY + "_day__time >= " + cutoffMs + " AND " + T_DAY + "_floor__count > 0";
        try (Cursor c = rawQuery(db, daySql)) {
            while (c.moveToNext()) {
                long localDayStart = (c.getLong(0) / 1000L) - tzOffsetSec;
                byDay.putIfAbsent(localDayStart, c.getInt(1));
            }
        } catch (Throwable ignored) {}
        JSONArray arr = new JSONArray();
        for (Map.Entry<Long, Integer> e : byDay.entrySet()) {
            try {
                JSONObject o = new JSONObject();
                o.put("startSec", e.getKey());
                o.put("floors", e.getValue());
                arr.put(o);
            } catch (Throwable ignored) {}
        }
        return arr;
    }

    private static final class StageSeg {
        long startSec;
        long endSec;
        int miStage;
        StageSeg(long s, long e, int m) { startSec = s; endSec = e; miStage = m; }
    }

    private static final class SleepAcc {
        long bedSec;
        long wakeSec;
        int tzOffsetSec;
        int efficiency;
        final List<StageSeg> raw = new ArrayList<>();
    }

    private static final class TimeVal {
        final long timeSec;
        final double val;
        final long endSec;
        TimeVal(long t, long e, double v) { timeSec = t; endSec = e; val = v; }
    }

    private static JSONArray readSleep(Object db, long cutoffMs, int defaultTz, String excludeDev,
                                       JSONArray hrArr, JSONArray spo2Arr) {
        Map<String, SleepAcc> sessions = new LinkedHashMap<>();
        Set<String> sCols = getTableColumns(db, T_SLEEP);
        String effCol = sCols.contains("com_samsung_shealth_sleep_efficiency")
                ? "s.com_samsung_shealth_sleep_efficiency" : "NULL";
        String sql = "SELECT s." + T_SLEEP + "_datauuid, s." + T_SLEEP + "_start__time, s." + T_SLEEP + "_end__time, " +
                "s." + T_SLEEP + "_time__offset, s." + T_SLEEP + "_deviceuuid, " + effCol + ", " +
                "g." + T_STAGE + "_start__time, g." + T_STAGE + "_end__time, g." + T_STAGE + "_stage " +
                "FROM " + T_SLEEP + " s LEFT JOIN " + T_STAGE + " g ON g." + T_STAGE + "_sleep__id = s." + T_SLEEP + "_datauuid " +
                "WHERE s." + T_SLEEP + "_start__time >= " + cutoffMs +
                " ORDER BY s." + T_SLEEP + "_start__time, g." + T_STAGE + "_start__time";
        try (Cursor c = rawQuery(db, sql)) {
            while (c.moveToNext()) {
                String dev = c.isNull(4) ? "" : c.getString(4);
                if (excludeDev != null && excludeDev.equals(dev)) continue;
                String id = c.getString(0);
                if (id == null) continue;
                SleepAcc acc = sessions.get(id);
                if (acc == null) {
                    long bed = c.getLong(1) / 1000L;
                    long wake = c.getLong(2) / 1000L;
                    if (wake <= bed) continue;
                    acc = new SleepAcc();
                    acc.bedSec = bed;
                    acc.wakeSec = wake;
                    acc.tzOffsetSec = c.isNull(3) ? defaultTz : (int) (c.getLong(3) / 1000L);
                    acc.efficiency = c.isNull(5) ? 0 : (int) Math.round(c.getDouble(5));
                    sessions.put(id, acc);
                }
                if (!c.isNull(6) && !c.isNull(7) && !c.isNull(8)) {
                    long sst = Math.max(acc.bedSec, c.getLong(6) / 1000L);
                    long sen = Math.min(acc.wakeSec, c.getLong(7) / 1000L);
                    int miStage = mapSamsungStageToMi(c.getInt(8));
                    if (sen > sst && miStage > 0) {
                        acc.raw.add(new StageSeg(sst, sen, miStage));
                    }
                }
            }
        } catch (Throwable t) { log("readSleep error: " + t); }

        List<TimeVal> hrPts = extractTimeVals(hrArr, "value");
        List<TimeVal> spo2Pts = extractTimeVals(spo2Arr, "value");
        List<TimeVal> breathSessions = readBreathData(db, cutoffMs - 86400_000L, excludeDev);
        List<TimeVal> hrvPts = readHrvData(db, cutoffMs - 86400_000L, excludeDev);

        JSONArray arr = new JSONArray();
        for (SleepAcc acc : sessions.values()) {
            try {
                // 1. Sort & merge overlapping/adjacent same-stage segments
                acc.raw.sort(Comparator.comparingLong(a -> a.startSec));
                List<StageSeg> merged = new ArrayList<>();
                for (StageSeg cur : acc.raw) {
                    if (merged.isEmpty()) {
                        merged.add(new StageSeg(cur.startSec, cur.endSec, cur.miStage));
                    } else {
                        StageSeg prev = merged.get(merged.size() - 1);
                        if (cur.startSec < prev.endSec) {
                            cur.startSec = prev.endSec;
                        }
                        if (cur.endSec <= cur.startSec) continue;
                        if (prev.miStage == cur.miStage && cur.startSec <= prev.endSec + 1L) {
                            prev.endSec = cur.endSec;
                        } else {
                            merged.add(new StageSeg(cur.startSec, cur.endSec, cur.miStage));
                        }
                    }
                }

                // 2. Fill gaps > 60s inside [bedSec, wakeSec] with SLEEP_TRACE (6)
                List<StageSeg> normalized = new ArrayList<>();
                if (!merged.isEmpty()) {
                    long cursor = acc.bedSec;
                    for (StageSeg seg : merged) {
                        if (seg.startSec - cursor > 60L) {
                            normalized.add(new StageSeg(cursor, seg.startSec, 6));
                        }
                        normalized.add(seg);
                        cursor = seg.endSec;
                    }
                    if (acc.wakeSec - cursor > 60L) {
                        normalized.add(new StageSeg(cursor, acc.wakeSec, 6));
                    }
                }

                // 3. Accumulate exact seconds -> accurate minutes & interior sustained wakeCount
                long deepSec = 0, lightSec = 0, remSec = 0, wakeSecDur = 0, traceSec = 0;
                int wakeCount = 0;
                JSONArray stagesArr = new JSONArray();
                for (StageSeg seg : normalized) {
                    long dur = seg.endSec - seg.startSec;
                    if (dur <= 0) continue;
                    JSONObject item = new JSONObject();
                    item.put("startSec", seg.startSec);
                    item.put("endSec", seg.endSec);
                    item.put("miStage", seg.miStage);
                    stagesArr.put(item);
                    switch (seg.miStage) {
                        case 2: deepSec += dur; break;
                        case 3: lightSec += dur; break;
                        case 4: remSec += dur; break;
                        case 5:
                            wakeSecDur += dur;
                            if (seg.startSec > acc.bedSec && seg.endSec < acc.wakeSec && dur >= 120L) {
                                wakeCount++;
                            }
                            break;
                        case 6: traceSec += dur; break;
                    }
                }

                int deepMin = (int) Math.round(deepSec / 60.0);
                int lightMin = (int) Math.round(lightSec / 60.0);
                int remMin = (int) Math.round(remSec / 60.0);
                int wakeMin = (int) Math.round(wakeSecDur / 60.0);
                int traceMin = (int) Math.round(traceSec / 60.0);
                int sleepMin = deepMin + lightMin + remMin;
                if (sleepMin <= 0) {
                    sleepMin = (int) Math.max(1, Math.round((acc.wakeSec - acc.bedSec) / 60.0));
                }

                JSONObject s = new JSONObject();
                s.put("bedSec", acc.bedSec);
                s.put("wakeSec", acc.wakeSec);
                s.put("tzOffsetSec", acc.tzOffsetSec);
                s.put("version", 4);
                s.put("deepMin", deepMin);
                s.put("lightMin", lightMin);
                s.put("remMin", remMin);
                s.put("sleepMin", sleepMin);
                s.put("wakeMin", wakeMin);
                s.put("wakeCount", wakeCount);
                if (traceMin > 0) s.put("traceMin", traceMin);
                int eff = acc.efficiency > 0 ? acc.efficiency
                        : (int) Math.min(100, Math.max(1, Math.round(100.0 * sleepMin / Math.max(1.0, (acc.wakeSec - acc.bedSec) / 60.0))));
                s.put("sleepEfficiency", eff);
                s.put("stages", stagesArr);

                // 4. Sleep-window vitals: HR, SpO2, Respiratory Rate, HRV
                double[] hrStats = windowStats(hrPts, acc.bedSec, acc.wakeSec);
                if (hrStats != null) {
                    s.put("avgHr", (int) Math.round(hrStats[0]));
                    s.put("minHr", (int) Math.round(hrStats[1]));
                    s.put("maxHr", (int) Math.round(hrStats[2]));
                }
                double[] spo2Stats = windowStats(spo2Pts, acc.bedSec, acc.wakeSec);
                if (spo2Stats != null) {
                    s.put("avgSpo2", (int) Math.round(spo2Stats[0]));
                    s.put("minSpo2", (int) Math.round(spo2Stats[1]));
                    s.put("maxSpo2", (int) Math.round(spo2Stats[2]));
                }
                int breath = matchBreath(breathSessions, acc.bedSec, acc.wakeSec);
                if (breath > 0) s.put("avgBreath", breath);

                double[] hrvStats = windowStats(hrvPts, acc.bedSec, acc.wakeSec);
                if (hrvStats != null) {
                    s.put("hrvAvg", (int) Math.round(hrvStats[0]));
                    s.put("hrvMin", (int) Math.round(hrvStats[1]));
                    s.put("hrvMax", (int) Math.round(hrvStats[2]));
                    s.put("hrvStd", (int) Math.round(hrvStats[3]));
                    s.put("hrvTime", (long) hrvStats[4]);
                }
                arr.put(s);
            } catch (Throwable ignored) {}
        }
        return arr;
    }

    private static List<TimeVal> extractTimeVals(JSONArray arr, String valKey) {
        List<TimeVal> list = new ArrayList<>();
        if (arr == null) return list;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null && o.has("timeSec") && o.has(valKey)) {
                list.add(new TimeVal(o.optLong("timeSec"), o.optLong("timeSec"), o.optDouble(valKey)));
            }
        }
        return list;
    }

    private static List<TimeVal> readBreathData(Object db, long cutoffMs, String excludeDev) {
        List<TimeVal> out = new ArrayList<>();
        Set<String> cols = getTableColumns(db, T_BREATH);
        if (!cols.contains(T_BREATH + "_start__time")) return out;
        String avgCol = cols.contains(T_BREATH + "_average") ? T_BREATH + "_average" : "NULL";
        String binCol = cols.contains(T_BREATH + "_binning__data") ? T_BREATH + "_binning__data" : "NULL";
        String sql = "SELECT " + T_BREATH + "_start__time, " + T_BREATH + "_end__time, " + avgCol + ", " +
                binCol + ", " + T_BREATH + "_deviceuuid FROM " + T_BREATH +
                " WHERE " + T_BREATH + "_start__time >= " + cutoffMs;
        try (Cursor c = rawQuery(db, sql)) {
            while (c.moveToNext()) {
                String dev = c.isNull(4) ? "" : c.getString(4);
                if (excludeDev != null && excludeDev.equals(dev)) continue;
                long st = c.getLong(0) / 1000L;
                long en = c.isNull(1) ? st : c.getLong(1) / 1000L;
                double avg = c.isNull(2) ? 0.0 : c.getDouble(2);
                if (avg > 4.0 && avg < 60.0) {
                    out.add(new TimeVal(st, en, avg));
                } else if (!c.isNull(3)) {
                    byte[] raw = c.getType(3) == Cursor.FIELD_TYPE_BLOB ? c.getBlob(3) : null;
                    String str = c.getType(3) == Cursor.FIELD_TYPE_STRING ? c.getString(3) : null;
                    String json = decodeGzipOrBase64(raw, str);
                    if (json != null && json.startsWith("[")) {
                        JSONArray ba = new JSONArray(json);
                        double sum = 0; int cnt = 0;
                        for (int i = 0; i < ba.length(); i++) {
                            double rr = ba.getJSONObject(i).optDouble("respiratory_rate", 0.0);
                            if (rr > 4.0 && rr < 60.0) { sum += rr; cnt++; }
                        }
                        if (cnt > 0) out.add(new TimeVal(st, en, sum / cnt));
                    }
                }
            }
        } catch (Throwable t) { log("readBreathData error: " + t); }
        return out;
    }

    private static List<TimeVal> readHrvData(Object db, long cutoffMs, String excludeDev) {
        List<TimeVal> out = new ArrayList<>();
        Set<String> cols = getTableColumns(db, T_HRV);
        if (!cols.contains(T_HRV + "_start__time") || !cols.contains(T_HRV + "_binning__data")) return out;
        String sql = "SELECT " + T_HRV + "_start__time, " + T_HRV + "_binning__data, " + T_HRV + "_deviceuuid " +
                "FROM " + T_HRV + " WHERE " + T_HRV + "_start__time >= " + cutoffMs;
        try (Cursor c = rawQuery(db, sql)) {
            while (c.moveToNext()) {
                String dev = c.isNull(2) ? "" : c.getString(2);
                if (excludeDev != null && excludeDev.equals(dev)) continue;
                long stMs = c.getLong(0);
                if (c.isNull(1)) continue;
                byte[] raw = c.getType(1) == Cursor.FIELD_TYPE_BLOB ? c.getBlob(1) : null;
                String str = c.getType(1) == Cursor.FIELD_TYPE_STRING ? c.getString(1) : null;
                String json = decodeGzipOrBase64(raw, str);
                if (json != null && json.startsWith("[")) {
                    JSONArray ba = new JSONArray(json);
                    for (int i = 0; i < ba.length(); i++) {
                        JSONObject item = ba.getJSONObject(i);
                        double sdnn = item.optDouble("sdnn", 0.0);
                        long ts = item.optLong("start_time", stMs) / 1000L;
                        if (sdnn > 1.0 && sdnn < 500.0) out.add(new TimeVal(ts, ts, sdnn));
                    }
                }
            }
        } catch (Throwable t) { log("readHrvData error: " + t); }
        return out;
    }

    private static int matchBreath(List<TimeVal> list, long bedSec, long wakeSec) {
        double bestOverlap = -1;
        double bestVal = 0;
        for (TimeVal tv : list) {
            long ov = Math.min(wakeSec + 900L, tv.endSec + 900L) - Math.max(bedSec - 900L, tv.timeSec - 900L);
            if (ov > 0 && ov > bestOverlap) {
                bestOverlap = ov;
                bestVal = tv.val;
            }
        }
        return bestVal > 0 ? (int) Math.round(bestVal) : 0;
    }

    private static double[] windowStats(List<TimeVal> pts, long startSec, long endSec) {
        double sum = 0, min = Double.MAX_VALUE, max = -Double.MAX_VALUE;
        int n = 0;
        long lastTs = endSec;
        List<Double> vals = new ArrayList<>();
        for (TimeVal p : pts) {
            if (p.timeSec >= startSec && p.timeSec <= endSec) {
                sum += p.val;
                if (p.val < min) min = p.val;
                if (p.val > max) max = p.val;
                if (p.timeSec > lastTs || n == 0) lastTs = p.timeSec;
                vals.add(p.val);
                n++;
            }
        }
        if (n == 0) return null;
        double mean = sum / n;
        double sq = 0;
        for (double v : vals) sq += (v - mean) * (v - mean);
        double std = Math.sqrt(sq / n);
        return new double[]{mean, min, max, std, lastTs};
    }

    private static int mapSamsungStageToMi(int s) {
        // Verified against Xiaomi SleepState.java: 2=DEEP_SLEEP, 3=LIGHT_SLEEP, 4=REM, 5=AWAKE, 6=SLEEP_TRACE
        switch (s) {
            case 40001: return 5;
            case 40002: return 3;
            case 40003: return 2;
            case 40004: return 4;
            default: return 3;
        }
    }

    private static int mapMiStageToSamsung(int m) {
        switch (m) {
            case 5: return 40001;
            case 3: return 40002;
            case 2: return 40003;
            case 4: return 40004;
            case 6: return 40002;
            default: return 40002;
        }
    }

    // ---------- Exercise Mapping & Export ----------
    // Pairs of {samsungExerciseType, miSportType, miProtoType}
    private static final int[][] SPORT_MAP = {
        {1002, 1, 22},     // RUNNING -> outdoor_running
        {1007, 1, 22},     // TRACK_RUN -> outdoor_running
        {15005, 3, 3},     // TREADMILL -> indoor_running
        {1001, 2, 22},     // WALKING -> outdoor_walking
        {11007, 6, 23},    // CYCLING -> outdoor_riding
        {13004, 6, 23},    // MOUNTAIN_BIKING -> outdoor_riding
        {15003, 7, 7},     // EXERCISE_BIKE -> indoor_riding
        {13001, 15, 15},   // HIKING -> outdoor_hiking
        {1008, 5, 5},      // TRAIL_RUN -> cross_hiking
        {14001, 9, 9},     // SWIMMING -> pool_swimming
        {9014001, 10, 10}, // SWIMMING_OUTDOOR -> open_swimming
        {15006, 11, 11},   // CROSS_TRAINER (Elliptical) -> elliptical_trainer
        {9002, 12, 12},    // YOGA -> yoga
        {15004, 13, 13},   // ROWING_MACHINE -> rowing_machine
        {10002, 14, 14},   // SKIPPING -> rope_skipping
        {13002, 4, 4},     // ROCK_CLIMBING -> climbing
        {4003, 19, 19},    // BASKETBALL -> basketball
        {3001, 20, 20},    // GOLF -> golf
        {12001, 8, 8},     // AEROBIC -> free_training
        {10007, 8, 8},     // CIRCUIT_TRAINING -> free_training
        {0, 8, 8},         // MISC -> free_training
        {99999, 8, 8}      // OTHERS -> free_training
    };

    private static int[] samsungToMiSport(int samsungType) {
        for (int[] row : SPORT_MAP) {
            if (row[0] == samsungType) return new int[]{row[1], row[2]};
        }
        return new int[]{8, 8}; // free_training
    }

    private static int miToSamsungSport(int miType) {
        for (int[] row : SPORT_MAP) {
            if (row[1] == miType) return row[0];
        }
        return 99999; // OTHERS
    }

    private static JSONArray readExercises(Object db, long cutoffMs, int defaultTz, String excludeDev) {
        JSONArray arr = new JSONArray();
        Set<String> cols = getTableColumns(db, T_EXERCISE);
        if (!cols.contains(T_EXERCISE + "_start__time") || !cols.contains(T_EXERCISE + "_exercise__type")) return arr;
        StringBuilder sb = new StringBuilder();
        sb.append("SELECT ").append(T_EXERCISE).append("_start__time, ")
          .append(T_EXERCISE).append("_end__time, ")
          .append(T_EXERCISE).append("_duration, ")
          .append(T_EXERCISE).append("_exercise__type, ")
          .append(T_EXERCISE).append("_calorie, ")
          .append(T_EXERCISE).append("_distance, ")
          .append(T_EXERCISE).append("_mean__heart__rate, ")
          .append(T_EXERCISE).append("_max__heart__rate, ")
          .append(T_EXERCISE).append("_min__heart__rate, ")
          .append(T_EXERCISE).append("_mean__speed, ")
          .append(T_EXERCISE).append("_max__speed, ")
          .append(T_EXERCISE).append("_mean__cadence, ")
          .append(T_EXERCISE).append("_max__cadence, ")
          .append(T_EXERCISE).append("_count, ")
          .append(T_EXERCISE).append("_count__type, ")
          .append(T_EXERCISE).append("_altitude__gain, ")
          .append(T_EXERCISE).append("_altitude__loss, ")
          .append(cols.contains("com_samsung_shealth_exercise_total__calorie") ? "com_samsung_shealth_exercise_total__calorie" : "NULL")
          .append(", ").append(T_EXERCISE).append("_time__offset, ")
          .append(T_EXERCISE).append("_deviceuuid FROM ").append(T_EXERCISE)
          .append(" WHERE ").append(T_EXERCISE).append("_start__time >= ").append(cutoffMs)
          .append(" ORDER BY ").append(T_EXERCISE).append("_start__time ASC");
        try (Cursor c = rawQuery(db, sb.toString())) {
            while (c.moveToNext()) {
                String dev = c.isNull(19) ? "" : c.getString(19);
                if (excludeDev != null && excludeDev.equals(dev)) continue;
                long stMs = c.getLong(0);
                long enMs = c.isNull(1) ? stMs : c.getLong(1);
                long durMs = c.isNull(2) ? (enMs - stMs) : c.getLong(2);
                int durSec = (int) Math.round(durMs / 1000.0);
                if (durSec < 10) continue;
                int sType = c.getInt(3);
                int[] miPair = samsungToMiSport(sType);
                JSONObject o = new JSONObject();
                o.put("startSec", stMs / 1000L);
                o.put("endSec", Math.max(stMs / 1000L + durSec, enMs / 1000L));
                o.put("duration", durSec);
                o.put("miSportType", miPair[0]);
                o.put("miProtoType", miPair[1]);
                o.put("calories", c.isNull(4) ? 0 : (int) Math.round(c.getDouble(4)));
                o.put("distance", c.isNull(5) ? 0 : (int) Math.round(c.getDouble(5)));
                if (!c.isNull(6) && c.getInt(6) > 0) o.put("avgHr", c.getInt(6));
                if (!c.isNull(7) && c.getInt(7) > 0) o.put("maxHr", c.getInt(7));
                if (!c.isNull(8) && c.getInt(8) > 0) o.put("minHr", c.getInt(8));
                // Samsung mean__speed/max__speed are m/s; Xiaomi SportBasicReport uses km/h
                if (!c.isNull(9) && c.getDouble(9) > 0) o.put("avgSpeedKmh", c.getDouble(9) * 3.6);
                if (!c.isNull(10) && c.getDouble(10) > 0) o.put("maxSpeedKmh", c.getDouble(10) * 3.6);
                if (!c.isNull(11) && c.getDouble(11) > 0) o.put("avgCadence", (int) Math.round(c.getDouble(11)));
                if (!c.isNull(12) && c.getDouble(12) > 0) o.put("maxCadence", (int) Math.round(c.getDouble(12)));
                int cnt = c.isNull(13) ? 0 : c.getInt(13);
                int cntType = c.isNull(14) ? 0 : c.getInt(14);
                if (cnt > 0) {
                    if (cntType == 30002 || sType == 14001 || sType == 9014001) o.put("strokes", cnt);
                    else o.put("steps", cnt);
                }
                if (!c.isNull(15) && c.getDouble(15) > 0) o.put("riseHeight", c.getDouble(15));
                if (!c.isNull(16) && c.getDouble(16) > 0) o.put("fallHeight", c.getDouble(16));
                if (!c.isNull(17) && c.getDouble(17) > 0) o.put("totalCal", (int) Math.round(c.getDouble(17)));
                o.put("tzOffsetSec", c.isNull(18) ? defaultTz : (int) (c.getLong(18) / 1000L));
                arr.put(o);
            }
        } catch (Throwable t) { log("readExercises error: " + t); }
        return arr;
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
            JSONArray floorArr = q.optJSONArray("floors");
            if (floorArr != null && floorArr.length() > 0) {
                int n = insertFloors(db, floorArr, devUuid, nowMs);
                total += n; summary.append("楼层=").append(n).append(" ");
                notifyDataInserted("com.samsung.health.floors_climbed", n);
            }
            JSONArray exArr = q.optJSONArray("exercise");
            if (exArr != null && exArr.length() > 0) {
                int n = insertExercises(db, exArr, devUuid, nowMs);
                total += n; summary.append("运动=").append(n).append(" ");
                notifyDataInserted("com.samsung.health.exercise", n);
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
                double w = r.getDouble("weight");
                putIfExists(cv, cols, T_WEIGHT + "_weight", (float) w);
                double bmi = r.optDouble("bmi", 0.0);
                if (bmi > 0) putIfExists(cv, cols, T_WEIGHT + "_bmi", (float) bmi);

                double fat = r.optDouble("bodyFat", 0.0);
                double fatMass = r.optDouble("fatMass", 0.0);
                if (fatMass <= 0 && fat > 0) fatMass = w * fat / 100.0;
                if (fat > 0) putIfExists(cv, cols, T_WEIGHT + "_body__fat", (float) fat);
                if (fatMass > 0) putIfExists(cv, cols, T_WEIGHT + "_body__fat__mass", (float) fatMass);
                double fatFree = r.optDouble("fatFreeBody", 0.0);
                if (fatFree <= 0 && fatMass > 0) fatFree = w - fatMass;
                if (fatFree > 0) {
                    putIfExists(cv, cols, T_WEIGHT + "_fat__free__mass", (float) fatFree);
                    putIfExists(cv, cols, T_WEIGHT + "_fat__free", (float) (fatFree * 100.0 / w));
                }

                // Samsung Health: skeletal__muscle__mass is kg (~30.6), muscle__mass is % (~75.7) or kg, total__body__water is kg (~42.0)
                double skelMassKg = r.optDouble("skeletalMuscleMass", 0.0);
                double muscleRate = r.optDouble("muscleRate", 0.0);
                double muscleMassKg = r.optDouble("muscleMassKg", 0.0);
                if (muscleRate <= 0 && r.optDouble("muscleMass", 0.0) > 0 && r.optDouble("muscleMass", 0.0) < 100.0) {
                    double legacy = r.optDouble("muscleMass", 0.0);
                    if (skelMassKg > 0 && Math.abs(legacy - skelMassKg) > 5.0) muscleRate = legacy;
                }
                if (skelMassKg <= 0 && muscleMassKg > 0) skelMassKg = muscleMassKg * 0.56;
                if (skelMassKg > 0) {
                    putIfExists(cv, cols, T_WEIGHT + "_skeletal__muscle__mass", (float) skelMassKg);
                    putIfExists(cv, cols, T_WEIGHT + "_skeletal__muscle", (float) (skelMassKg * 100.0 / w));
                }
                if (muscleRate > 0) {
                    putIfExists(cv, cols, T_WEIGHT + "_muscle__mass", (float) muscleRate);
                }

                double waterKg = r.optDouble("bodyMoistureMass", 0.0);
                double waterRate = r.optDouble("waterRate", r.optDouble("water", 0.0));
                if (waterKg <= 0 && waterRate > 0) {
                    waterKg = waterRate > 1.0 && waterRate <= 90.0 && (w * waterRate / 100.0) > 10.0
                            ? (w * waterRate / 100.0) : waterRate;
                }
                if (waterKg > 0) putIfExists(cv, cols, T_WEIGHT + "_total__body__water", (float) waterKg);

                double bmr = r.optDouble("bmr", 0.0);
                if (bmr > 0) putIfExists(cv, cols, T_WEIGHT + "_basal__metabolic__rate", (int) Math.round(bmr));
                double vfa = r.optDouble("visceralFat", 0.0);
                if (vfa > 0) putIfExists(cv, cols, T_WEIGHT + "_vfa__level", (float) vfa);
                putIfExists(cv, cols, T_WEIGHT + "_comment", "Synced from Xiaomi Mi Health");
                // Replace virtual Xiaomi row so previous mis-scaled percentage values get fixed in place
                if (insertWithConflictReplace(db, T_WEIGHT, cv) > 0) inserted++;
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
                if (r.optInt("lightMin", 0) > 0) putIfExists(cv, sCols, "com_samsung_shealth_sleep_total__light__duration", r.optInt("lightMin"));
                if (r.optInt("remMin", 0) > 0) putIfExists(cv, sCols, "com_samsung_shealth_sleep_total__rem__duration", r.optInt("remMin"));
                if (r.optInt("sleepMin", 0) > 0) putIfExists(cv, sCols, "com_samsung_shealth_sleep_sleep__duration", r.optInt("sleepMin"));
                if (insertWithConflictIgnore(db, T_SLEEP, cv) > 0) {
                    inserted++;
                    JSONArray items = r.optJSONArray("items");
                    if (items != null && !gCols.isEmpty()) {
                        for (int j = 0; j < items.length(); j++) {
                            JSONObject it = items.getJSONObject(j);
                            long sst = it.optLong("start_time", it.optLong("startSec", 0)) * 1000L;
                            long sen = it.optLong("end_time", it.optLong("endSec", 0)) * 1000L;
                            int st = it.optInt("state", it.optInt("miStage", 3));
                            if (sen <= sst || st == 6) continue;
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
                            putIfExists(gcv, gCols, T_STAGE + "_stage", mapMiStageToSamsung(st));
                            insertWithConflictIgnore(db, T_STAGE, gcv);
                        }
                    }
                }
            }
            XposedHelpers.callMethod(db, "setTransactionSuccessful");
        } finally { XposedHelpers.callMethod(db, "endTransaction"); }
        return inserted;
    }

    private static int insertFloors(Object db, JSONArray arr, String devUuid, long nowMs) throws Exception {
        Set<String> cols = getTableColumns(db, T_FLOORS);
        if (cols.isEmpty()) return 0;
        int inserted = 0;
        XposedHelpers.callMethod(db, "beginTransaction");
        try {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject r = arr.getJSONObject(i);
                long stMs = r.getLong("startSec") * 1000L;
                int floors = r.getInt("floors");
                if (floors <= 0) continue;
                long tzMs = r.optInt("tzOffsetSec", 28800) * 1000L;
                ContentValues cv = new ContentValues();
                putIfExists(cv, cols, T_FLOORS + "_datauuid", deterministicUuid("floors", stMs));
                putIfExists(cv, cols, T_FLOORS + "_deviceuuid", devUuid);
                putIfExists(cv, cols, T_FLOORS + "_pkg__name", SyncContract.PKG_SHEALTH);
                putIfExists(cv, cols, T_FLOORS + "_create__time", nowMs);
                putIfExists(cv, cols, T_FLOORS + "_update__time", nowMs);
                putIfExists(cv, cols, T_FLOORS + "_start__time", stMs);
                putIfExists(cv, cols, T_FLOORS + "_end__time", stMs + 60_000L);
                putIfExists(cv, cols, T_FLOORS + "_time__offset", tzMs);
                putIfExists(cv, cols, T_FLOORS + "_floor", (float) floors);
                if (insertWithConflictIgnore(db, T_FLOORS, cv) > 0) inserted++;
            }
            XposedHelpers.callMethod(db, "setTransactionSuccessful");
        } finally { XposedHelpers.callMethod(db, "endTransaction"); }
        return inserted;
    }

    private static int insertExercises(Object db, JSONArray arr, String devUuid, long nowMs) throws Exception {
        Set<String> cols = getTableColumns(db, T_EXERCISE);
        if (cols.isEmpty()) return 0;
        int inserted = 0;
        XposedHelpers.callMethod(db, "beginTransaction");
        try {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject r = arr.getJSONObject(i);
                long startMs = r.getLong("startSec") * 1000L;
                long endMs = r.optLong("endSec", r.getLong("startSec") + r.optInt("duration", 60)) * 1000L;
                long durMs = Math.max(10_000L, r.optInt("duration", 0) * 1000L);
                if (endMs <= startMs) endMs = startMs + durMs;
                long tzMs = r.optInt("tzOffsetSec", 28800) * 1000L;
                int sType = miToSamsungSport(r.optInt("miSportType", 8));
                ContentValues cv = new ContentValues();
                putIfExists(cv, cols, T_EXERCISE + "_datauuid", deterministicUuid("exercise", startMs));
                putIfExists(cv, cols, T_EXERCISE + "_deviceuuid", devUuid);
                putIfExists(cv, cols, T_EXERCISE + "_pkg__name", SyncContract.PKG_SHEALTH);
                putIfExists(cv, cols, T_EXERCISE + "_create__time", nowMs);
                putIfExists(cv, cols, T_EXERCISE + "_update__time", nowMs);
                putIfExists(cv, cols, T_EXERCISE + "_start__time", startMs);
                putIfExists(cv, cols, T_EXERCISE + "_end__time", endMs);
                putIfExists(cv, cols, T_EXERCISE + "_duration", durMs);
                putIfExists(cv, cols, T_EXERCISE + "_time__offset", tzMs);
                putIfExists(cv, cols, T_EXERCISE + "_exercise__type", sType);
                putIfExists(cv, cols, T_EXERCISE + "_calorie", (float) r.optDouble("calories", 0.0));
                if (r.optDouble("totalCal", 0.0) > 0) {
                    putIfExists(cv, cols, "com_samsung_shealth_exercise_total__calorie", (float) r.optDouble("totalCal"));
                }
                if (r.optDouble("distance", 0.0) > 0) putIfExists(cv, cols, T_EXERCISE + "_distance", (float) r.optDouble("distance"));
                if (r.optInt("avgHr", 0) > 0) putIfExists(cv, cols, T_EXERCISE + "_mean__heart__rate", (float) r.optInt("avgHr"));
                if (r.optInt("maxHr", 0) > 0) putIfExists(cv, cols, T_EXERCISE + "_max__heart__rate", (float) r.optInt("maxHr"));
                if (r.optInt("minHr", 0) > 0) putIfExists(cv, cols, T_EXERCISE + "_min__heart__rate", (float) r.optInt("minHr"));
                if (r.optDouble("avgSpeedKmh", 0.0) > 0) putIfExists(cv, cols, T_EXERCISE + "_mean__speed", (float) (r.optDouble("avgSpeedKmh") / 3.6));
                if (r.optDouble("maxSpeedKmh", 0.0) > 0) putIfExists(cv, cols, T_EXERCISE + "_max__speed", (float) (r.optDouble("maxSpeedKmh") / 3.6));
                if (r.optDouble("avgCadence", 0.0) > 0) putIfExists(cv, cols, T_EXERCISE + "_mean__cadence", (float) r.optDouble("avgCadence"));
                if (r.optDouble("maxCadence", 0.0) > 0) putIfExists(cv, cols, T_EXERCISE + "_max__cadence", (float) r.optDouble("maxCadence"));
                if (r.optInt("steps", 0) > 0) {
                    putIfExists(cv, cols, T_EXERCISE + "_count", r.optInt("steps"));
                    putIfExists(cv, cols, T_EXERCISE + "_count__type", 30001);
                } else if (r.optInt("strokes", 0) > 0) {
                    putIfExists(cv, cols, T_EXERCISE + "_count", r.optInt("strokes"));
                    putIfExists(cv, cols, T_EXERCISE + "_count__type", 30002);
                }
                if (r.optDouble("riseHeight", 0.0) > 0) putIfExists(cv, cols, T_EXERCISE + "_altitude__gain", (float) r.optDouble("riseHeight"));
                if (r.optDouble("fallHeight", 0.0) > 0) putIfExists(cv, cols, T_EXERCISE + "_altitude__loss", (float) r.optDouble("fallHeight"));
                if (insertWithConflictIgnore(db, T_EXERCISE, cv) > 0) inserted++;
            }
            XposedHelpers.callMethod(db, "setTransactionSuccessful");
        } finally { XposedHelpers.callMethod(db, "endTransaction"); }
        return inserted;
    }

    private static long insertWithConflictReplace(Object db, String table, ContentValues cv) {
        try {
            Object res = XposedHelpers.callMethod(db, "insertWithOnConflict", table, null, cv, 5);
            return res instanceof Long ? (Long) res : -1L;
        } catch (Throwable t) { return -1L; }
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
