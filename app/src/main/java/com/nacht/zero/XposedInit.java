package com.nacht.zero;

import android.os.Process;
import io.github.libxposed.api.XposedModule;

/**
 * Pure Modern libxposed API 102 entry point (registered in META-INF/xposed/java_init.list).
 *
 * v1.4.6 Multi-Stage Bootstrap Compatibility:
 *   1. system_server: Bootstraps from onModuleLoaded / onSystemServerStarting / onPackageLoaded / onPackageReady
 *      to work around LSPosed 2.2.3 & Vector v2.2 missing onSystemServerStarting callbacks.
 *   2. QQ / TIM (including NPatch / LSPatch repackaged builds using LSPAppComponentFactoryStub):
 *      On LSPosed 2.2.3 + NPatch, LoadedApk factory swapping causes LSPosed to skip onPackageReady()
 *      completely while initial base.apk ClassLoader (clns-9) only holds the NPatch stub until clns-10
 *      mounts in Application.attach(). Bootstrapping idempotently across onModuleLoaded, onPackageLoaded,
 *      AND onPackageReady ensures 100% hook activation and dynamic ClassLoader promotion.
 */
public final class XposedInit extends XposedModule {

    private volatile String mProcessName = "";

    public XposedInit() {
        super();
    }

    private static String resolveTargetQqPackageFromProcess(String procName) {
        if (procName == null || procName.isEmpty()) {
            return null;
        }
        if (procName.equals(ReplyProtocol.PKG_QQ) || procName.startsWith(ReplyProtocol.PKG_QQ + ":")) {
            return ReplyProtocol.PKG_QQ;
        }
        if (procName.equals(ReplyProtocol.PKG_TIM) || procName.startsWith(ReplyProtocol.PKG_TIM + ":")) {
            return ReplyProtocol.PKG_TIM;
        }
        return null;
    }

    @Override
    public void onModuleLoaded(ModuleLoadedParam param) {
        HookCompat.attach(this);
        boolean isSys = false;
        if (param != null) {
            if (param.getProcessName() != null) {
                mProcessName = param.getProcessName();
            }
            try {
                isSys = param.isSystemServer();
            } catch (Throwable ignored) {
            }
            if (!isSys) {
                String pn = param.getProcessName();
                isSys = "system".equals(pn) || "system_server".equals(pn);
            }
        }
        if (isSys) {
            SystemServerHook.bootstrapFromModuleLoaded();
            return;
        }
        String hostPkg = resolveTargetQqPackageFromProcess(mProcessName);
        if (ReplyProtocol.isTargetQqPackage(hostPkg) && ReplyProtocol.shouldHookQqProcess(hostPkg, mProcessName)) {
            QqProcessHook.bootstrap(hostPkg, mProcessName, null, null, null, "onModuleLoaded");
        }
    }

    @Override
    public void onSystemServerStarting(SystemServerStartingParam param) {
        HookCompat.attach(this);
        if (param != null && param.getClassLoader() != null) {
            SystemServerHook.init(param.getClassLoader(), "onSysStarting");
        } else {
            SystemServerHook.bootstrapFromModuleLoaded();
        }
    }

    @Override
    public void onPackageLoaded(PackageLoadedParam param) {
        HookCompat.attach(this);
        if (param == null) return;
        String pkg = param.getPackageName();
        if (("android".equals(pkg) || "system".equals(pkg)) && Process.myUid() == Process.SYSTEM_UID) {
            if (param.getDefaultClassLoader() != null
                    && SystemServerHook.canLoadNms(param.getDefaultClassLoader())) {
                SystemServerHook.init(param.getDefaultClassLoader(), "onPkgLoaded");
            } else {
                SystemServerHook.bootstrapFromModuleLoaded();
            }
            return;
        }
        if (!ReplyProtocol.isTargetQqPackage(pkg)) {
            return;
        }
        String proc = (mProcessName != null && !mProcessName.isEmpty()) ? mProcessName : pkg;
        if (!ReplyProtocol.shouldHookQqProcess(pkg, proc)) {
            return;
        }
        QqProcessHook.bootstrap(
                pkg,
                proc,
                param.getDefaultClassLoader(),
                param.getApplicationInfo(),
                null,
                "onPackageLoaded"
        );
    }

    @Override
    public void onPackageReady(PackageReadyParam param) {
        HookCompat.attach(this);
        if (param == null) {
            return;
        }
        String pkg = param.getPackageName();
        if (("android".equals(pkg) || "system".equals(pkg)) && Process.myUid() == Process.SYSTEM_UID) {
            if (param.getClassLoader() != null && SystemServerHook.canLoadNms(param.getClassLoader())) {
                SystemServerHook.init(param.getClassLoader(), "onPkgReady");
            } else {
                SystemServerHook.bootstrapFromModuleLoaded();
            }
            return;
        }
        if (!ReplyProtocol.isTargetQqPackage(pkg)) {
            return;
        }
        String proc = (mProcessName != null && !mProcessName.isEmpty()) ? mProcessName : pkg;
        if (!ReplyProtocol.shouldHookQqProcess(pkg, proc)) {
            return;
        }
        QqProcessHook.bootstrap(
                pkg,
                proc,
                param.getClassLoader(),
                param.getApplicationInfo(),
                param.getAppComponentFactory(),
                "onPackageReady"
        );
    }
}
