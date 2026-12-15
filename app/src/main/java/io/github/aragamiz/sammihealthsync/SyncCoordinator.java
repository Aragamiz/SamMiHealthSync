package io.github.aragamiz.sammihealthsync;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

public final class SyncCoordinator {
    public interface Logger {
        void onLog(String line);
    }

    private SyncCoordinator() {}

    public static boolean runSync(Context ctx, SyncConfig cfg, Logger logger) {
        boolean allOk = true;
        log(logger, "===== 开始执行健康数据同步 =====");
        if (!RootShell.isRootGranted()) {
            log(logger, "[错误] 未获得 Root 权限，请在 KernelSU / Magisk 中授权本应用");
            return false;
        }

        if (!cfg.anyS2M() && !cfg.anyM2S()) {
            log(logger, "[提示] 当前所有数据类型均处于“关闭”状态，请先点击下方列表选择同步方向");
            return true;
        }

        int sUid = getAppUid(ctx, SyncContract.PKG_SHEALTH);
        int mUid = getAppUid(ctx, SyncContract.PKG_MIHEALTH);
        if (sUid < 0 || mUid < 0) {
            log(logger, "[错误] 未检测到三星健康(" + sUid + ")或小米运动健康(" + mUid + ")");
            return false;
        }

        if (cfg.virtualWatchEnabled && cfg.anyS2M()) {
            RootShell.Result vr = callProvider(
                    SyncContract.URI_MIHEALTH_PROVIDER,
                    SyncContract.METHOD_MIHEALTH_VIRTUAL_DEV,
                    cfg.toArgJson(true));
            log(logger, "[虚拟手表] " + summarizeBundle(vr));
        }

        if (cfg.anyS2M()) {
            String mask = cfg.buildCategoryMask(true);
            log(logger, "[三星 → 小米] 已启用: " + mask + " (最近 " + cfg.lookbackDays + " 天)");
            RootShell.Result exp = callProvider(
                    SyncContract.URI_SHEALTH_PROVIDER,
                    SyncContract.METHOD_SHEALTH_EXPORT,
                    cfg.toArgJson(true));
            log(logger, "  1) 三星导出: " + summarizeBundle(exp));
            if (!isBundleOk(exp)) {
                allOk = false;
            } else {
                String src = SyncContract.SHEALTH_WORK_DIR + "/" + SyncContract.FILE_S2M_QUEUE;
                String dstDir = SyncContract.MIHEALTH_WORK_DIR;
                String dst = dstDir + "/" + SyncContract.FILE_S2M_QUEUE;
                RootShell.Result cp = RootShell.exec(20,
                        "mkdir -p " + dstDir,
                        "cp " + src + " " + dst,
                        "chown -R " + mUid + ":" + mUid + " " + dstDir,
                        "chmod 600 " + dst);
                if (!cp.ok()) {
                    log(logger, "  2) 队列搬运失败: " + cp.output);
                    allOk = false;
                } else {
                    RootShell.Result imp = callProvider(
                            SyncContract.URI_MIHEALTH_PROVIDER,
                            SyncContract.METHOD_MIHEALTH_IMPORT,
                            cfg.toArgJson(true));
                    log(logger, "  2) 小米写入: " + summarizeBundle(imp));
                    if (!isBundleOk(imp)) allOk = false;
                }
            }
        } else {
            log(logger, "[三星 → 小米] 无启用项，跳过");
        }

        if (cfg.anyM2S()) {
            String mask = cfg.buildCategoryMask(false);
            log(logger, "[小米 → 三星] 已启用: " + mask + " (最近 " + cfg.lookbackDays + " 天)");
            RootShell.Result exp = callProvider(
                    SyncContract.URI_MIHEALTH_PROVIDER,
                    SyncContract.METHOD_MIHEALTH_EXPORT,
                    cfg.toArgJson(false));
            log(logger, "  1) 小米导出: " + summarizeBundle(exp));
            if (!isBundleOk(exp)) {
                allOk = false;
            } else {
                String src = SyncContract.MIHEALTH_WORK_DIR + "/" + SyncContract.FILE_M2S_QUEUE;
                String dstDir = SyncContract.SHEALTH_WORK_DIR;
                String dst = dstDir + "/" + SyncContract.FILE_M2S_QUEUE;
                RootShell.Result cp = RootShell.exec(20,
                        "mkdir -p " + dstDir,
                        "cp " + src + " " + dst,
                        "chown -R " + sUid + ":" + sUid + " " + dstDir,
                        "chmod 600 " + dst);
                if (!cp.ok()) {
                    log(logger, "  2) 队列搬运失败: " + cp.output);
                    allOk = false;
                } else {
                    RootShell.Result imp = callProvider(
                            SyncContract.URI_SHEALTH_PROVIDER,
                            SyncContract.METHOD_SHEALTH_IMPORT,
                            cfg.toArgJson(false));
                    log(logger, "  2) 三星写入: " + summarizeBundle(imp));
                    if (!isBundleOk(imp)) allOk = false;
                }
            }
        } else {
            log(logger, "[小米 → 三星] 无启用项，跳过");
        }

        log(logger, allOk ? "===== 同步全部完成 =====" : "===== 同步结束（存在部分错误） =====");
        return allOk;
    }

    public static void applyVirtualWatchOnly(SyncConfig cfg, Logger logger) {
        RootShell.Result vr = callProvider(
                SyncContract.URI_MIHEALTH_PROVIDER,
                SyncContract.METHOD_MIHEALTH_VIRTUAL_DEV,
                cfg.toArgJson(true));
        log(logger, "[虚拟手表] " + summarizeBundle(vr));
    }

    public static void probeChannels(SyncConfig cfg, Logger logger) {
        log(logger, "===== 探测双端通道 =====");
        RootShell.Result sr = callProvider(SyncContract.URI_SHEALTH_PROVIDER, SyncContract.METHOD_SHEALTH_PROBE, "{}");
        log(logger, "[三星健康] " + summarizeBundle(sr));
        RootShell.Result mr = callProvider(SyncContract.URI_MIHEALTH_PROVIDER, SyncContract.METHOD_MIHEALTH_VIRTUAL_DEV, cfg.toArgJson(true));
        log(logger, "[小米健康] " + summarizeBundle(mr));
    }

    private static RootShell.Result callProvider(String uri, String method, String argJson) {
        String cmd = "content call --uri " + uri +
                " --method " + method +
                " --arg " + RootShell.shellQuote(argJson);
        return RootShell.exec(60, cmd);
    }

    private static boolean isBundleOk(RootShell.Result r) {
        return r != null && r.ok() && r.output != null && r.output.contains("ok=true");
    }

    private static String summarizeBundle(RootShell.Result r) {
        if (r == null) return "无响应";
        if (!r.ok()) return "命令失败(code=" + r.code + "): " + r.output;
        String out = r.output == null ? "" : r.output.trim();
        if (out.contains("message=")) {
            int idx = out.indexOf("message=");
            String rest = out.substring(idx + 8);
            int end = rest.indexOf(", record_count=");
            if (end < 0) end = rest.indexOf(", ok=");
            if (end < 0) end = rest.indexOf("}]");
            if (end > 0) rest = rest.substring(0, end);
            return (out.contains("ok=true") ? "[OK] " : "[FAIL] ") + rest.trim();
        }
        if (out.contains("Result: null") || out.isEmpty()) {
            return "[未拦截] Hook 未生效（请检查 LSPosed 作用域并重启目标 App）";
        }
        return out;
    }

    private static int getAppUid(Context ctx, String pkg) {
        try {
            ApplicationInfo ai = ctx.getPackageManager().getApplicationInfo(pkg, 0);
            return ai.uid;
        } catch (Throwable t) {
            return -1;
        }
    }

    private static void log(Logger logger, String msg) {
        if (logger == null) return;
        String ts = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
        logger.onLog("[" + ts + "] " + msg);
    }
}
