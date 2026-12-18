package io.github.aragamiz.sammihealthsync;

public final class SyncContract {
    private SyncContract() {}

    public static final String TAG = "SamMiHealthSync";
    public static final String PKG_SELF = "io.github.aragamiz.sammihealthsync";
    public static final String PKG_SHEALTH = "com.sec.android.app.shealth";
    public static final String PKG_MIHEALTH = "com.mi.health";

    public static final String PROC_SHEALTH_REMOTE = PKG_SHEALTH + ":remote";
    public static final String PROC_MIHEALTH_DEVICE = PKG_MIHEALTH + ":device";

    public static final String URI_SHEALTH_PROVIDER = "content://com.sec.android.app.shealth.sleepprovider";
    public static final String URI_MIHEALTH_PROVIDER = "content://com.mi.health.provider.main";

    public static final String METHOD_SHEALTH_EXPORT = "__smhs_shealth_export__";
    public static final String METHOD_SHEALTH_IMPORT = "__smhs_shealth_import__";
    public static final String METHOD_SHEALTH_PROBE  = "__smhs_shealth_probe__";

    public static final String METHOD_MIHEALTH_IMPORT = "__smhs_mihealth_import__";
    public static final String METHOD_MIHEALTH_EXPORT = "__smhs_mihealth_export__";
    public static final String METHOD_MIHEALTH_VIRTUAL_DEV = "__smhs_mihealth_vdev__";

    public static final String WORK_SUBDIR = "smhs";
    public static final String FILE_S2M_QUEUE = "s2m_queue.json";
    public static final String FILE_M2S_QUEUE = "m2s_queue.json";

    public static final String SHEALTH_WORK_DIR = "/data/data/" + PKG_SHEALTH + "/files/" + WORK_SUBDIR;
    public static final String MIHEALTH_WORK_DIR = "/data/data/" + PKG_MIHEALTH + "/files/" + WORK_SUBDIR;

    public static final String MI_VIRTUAL_SID = "samsung_watch";
    public static final String MI_VIRTUAL_MODEL = "miwear.watch.o65m";

    public static final String SHEALTH_VIRTUAL_SEED = "xiaomi_mi_health_bridge_v1";
    public static final String SHEALTH_VIRTUAL_NAME = "Xiaomi Mi Health";
    public static final String SHEALTH_VIRTUAL_MANUFACTURER = "Xiaomi";
    public static final String SHEALTH_VIRTUAL_MODEL = "Mi Health Bridge";

    public enum SyncDirection {
        OFF("关闭", 0),
        S2M("三星 → 小米", 1),
        M2S("小米 → 三星", 2),
        BOTH("双向同步", 3);

        public final String label;
        public final int code;

        SyncDirection(String label, int code) {
            this.label = label;
            this.code = code;
        }

        public boolean allowsS2M() {
            return this == S2M || this == BOTH;
        }

        public boolean allowsM2S() {
            return this == M2S || this == BOTH;
        }

        public SyncDirection next() {
            SyncDirection[] v = values();
            return v[(ordinal() + 1) % v.length];
        }

        public static SyncDirection fromName(String name, SyncDirection def) {
            if (name == null) return def;
            try {
                return valueOf(name);
            } catch (Exception e) {
                return def;
            }
        }
    }

    public enum SyncCategory {
        STEPS("steps", "步数与热量", "步数、步行距离、消耗卡路里", false),
        HR("hr", "心率", "连续心率与单次心率采样", false),
        SPO2("spo2", "血氧", "血氧饱和度 (SpO2) 采样", false),
        STRESS("stress", "压力", "压力评分记录", false),
        SLEEP("sleep", "睡眠与分期", "深睡/浅睡/REM/清醒分期与呼吸/心率/血氧/HRV", false),
        ACTIVITY("activity", "活动/站立/楼层", "活动分段、有效站立与楼层统计", false),
        WEIGHT("weight", "体重与体成分", "体脂秤体重、BMI、体脂率、骨骼肌/肌肉/水分/基础代谢", false),
        EXERCISE("exercise", "运动记录", "跑步、步行、骑行、游泳、徒步与自由训练等", false);

        public final String key;
        public final String title;
        public final String desc;
        public final boolean comingSoon;

        SyncCategory(String key, String title, String desc, boolean comingSoon) {
            this.key = key;
            this.title = title;
            this.desc = desc;
            this.comingSoon = comingSoon;
        }

        public SyncDirection nextDirection(SyncDirection cur) {
            if (comingSoon) return SyncDirection.OFF;
            return cur.next();
        }
    }
}
