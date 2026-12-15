package io.github.aragamiz.sammihealthsync;

import android.content.Context;
import android.content.SharedPreferences;
import org.json.JSONObject;
import java.util.EnumMap;
import java.util.Map;

public final class SyncConfig {
    private static final String PREFS_NAME = "sammihealthsync_prefs";
    private static final String KEY_LOOKBACK_DAYS = "lookback_days";
    private static final String KEY_VIRTUAL_WATCH_ENABLED = "virtual_watch_enabled";
    private static final String KEY_VIRTUAL_WATCH_NAME = "virtual_watch_name";
    private static final String KEY_AUTO_SYNC_INTERVAL_MIN = "auto_sync_interval_min";

    public final Map<SyncContract.SyncCategory, SyncContract.SyncDirection> directions =
            new EnumMap<>(SyncContract.SyncCategory.class);
    public int lookbackDays = 30;
    public boolean virtualWatchEnabled = true;
    public String virtualWatchName = "Galaxy Watch";
    public int autoSyncIntervalMin = 0;

    public SyncConfig() {
        for (SyncContract.SyncCategory c : SyncContract.SyncCategory.values()) {
            // Default all categories to OFF on fresh install
            directions.put(c, SyncContract.SyncDirection.OFF);
        }
    }

    public SyncContract.SyncDirection getDirection(SyncContract.SyncCategory cat) {
        if (cat.comingSoon) return SyncContract.SyncDirection.OFF;
        SyncContract.SyncDirection d = directions.get(cat);
        return d != null ? d : SyncContract.SyncDirection.OFF;
    }

    public boolean anyS2M() {
        for (SyncContract.SyncCategory c : SyncContract.SyncCategory.values()) {
            if (!c.comingSoon && getDirection(c).allowsS2M()) return true;
        }
        return false;
    }

    public boolean anyM2S() {
        for (SyncContract.SyncCategory c : SyncContract.SyncCategory.values()) {
            if (!c.comingSoon && getDirection(c).allowsM2S()) return true;
        }
        return false;
    }

    public String buildCategoryMask(boolean forS2M) {
        StringBuilder sb = new StringBuilder();
        for (SyncContract.SyncCategory c : SyncContract.SyncCategory.values()) {
            if (c.comingSoon) continue;
            SyncContract.SyncDirection d = getDirection(c);
            boolean enabled = forS2M ? d.allowsS2M() : d.allowsM2S();
            if (enabled) {
                if (sb.length() > 0) sb.append(',');
                sb.append(c.key);
            }
        }
        return sb.toString();
    }

    public static SyncConfig load(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        SyncConfig cfg = new SyncConfig();
        for (SyncContract.SyncCategory c : SyncContract.SyncCategory.values()) {
            if (c.comingSoon) {
                cfg.directions.put(c, SyncContract.SyncDirection.OFF);
            } else {
                String raw = sp.getString("dir_" + c.key, SyncContract.SyncDirection.OFF.name());
                cfg.directions.put(c, SyncContract.SyncDirection.fromName(raw, SyncContract.SyncDirection.OFF));
            }
        }
        cfg.lookbackDays = sp.getInt(KEY_LOOKBACK_DAYS, 30);
        cfg.virtualWatchEnabled = sp.getBoolean(KEY_VIRTUAL_WATCH_ENABLED, true);
        cfg.virtualWatchName = sp.getString(KEY_VIRTUAL_WATCH_NAME, "Galaxy Watch");
        cfg.autoSyncIntervalMin = sp.getInt(KEY_AUTO_SYNC_INTERVAL_MIN, 0);
        return cfg;
    }

    public void save(Context ctx) {
        SharedPreferences.Editor ed = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit();
        for (SyncContract.SyncCategory c : SyncContract.SyncCategory.values()) {
            ed.putString("dir_" + c.key, getDirection(c).name());
        }
        ed.putInt(KEY_LOOKBACK_DAYS, lookbackDays);
        ed.putBoolean(KEY_VIRTUAL_WATCH_ENABLED, virtualWatchEnabled);
        ed.putString(KEY_VIRTUAL_WATCH_NAME, virtualWatchName != null && !virtualWatchName.trim().isEmpty()
                ? virtualWatchName.trim() : "Galaxy Watch");
        ed.putInt(KEY_AUTO_SYNC_INTERVAL_MIN, autoSyncIntervalMin);
        ed.apply();
    }

    public String toArgJson(boolean forS2M) {
        try {
            JSONObject obj = new JSONObject();
            obj.put("categories", buildCategoryMask(forS2M));
            obj.put("lookbackDays", lookbackDays);
            obj.put("virtualWatchEnabled", virtualWatchEnabled);
            obj.put("virtualWatchName", virtualWatchName);
            return obj.toString();
        } catch (Exception e) {
            return "{}";
        }
    }
}
