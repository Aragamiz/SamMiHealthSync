package io.github.aragamiz.sammihealthsync;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodReplacement;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public final class HookEntry implements IXposedHookLoadPackage {

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (lpparam == null || lpparam.packageName == null) return;
        String pkg = lpparam.packageName;
        String proc = lpparam.processName != null ? lpparam.processName : pkg;

        if (SyncContract.PKG_SELF.equals(pkg)) {
            try {
                XposedHelpers.findAndHookMethod(
                        MainActivity.class.getName(),
                        lpparam.classLoader,
                        "isModuleActive",
                        XC_MethodReplacement.returnConstant(true));
            } catch (Throwable t) {
                XposedBridge.log(SyncContract.TAG + ": self-hook failed: " + t);
            }
            return;
        }

        if (SyncContract.PKG_SHEALTH.equals(pkg)) {
            if (SyncContract.PROC_SHEALTH_REMOTE.equals(proc)) {
                SHealthHook.install(lpparam);
            }
            return;
        }

        if (SyncContract.PKG_MIHEALTH.equals(pkg)) {
            if (SyncContract.PROC_MIHEALTH_DEVICE.equals(proc) || SyncContract.PKG_MIHEALTH.equals(proc)) {
                MiHealthHook.install(lpparam);
            }
        }
    }
}
