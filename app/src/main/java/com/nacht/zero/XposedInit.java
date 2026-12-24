package com.nacht.zero;

import io.github.libxposed.api.XposedModule;

/**
 * Pure Modern libxposed API 102 entry point (registered in META-INF/xposed/java_init.list).
 * Eliminates legacy de.robv.android.xposed & assets/xposed_init completely.
 */
public final class XposedInit extends XposedModule {

    private volatile String mProcessName = "";

    public XposedInit() {
        super();
    }

    @Override
    public void onModuleLoaded(ModuleLoadedParam param) {
        HookCompat.attach(this);
        if (param != null && param.getProcessName() != null) {
            mProcessName = param.getProcessName();
        }
    }

    @Override
    public void onSystemServerStarting(SystemServerStartingParam param) {
        HookCompat.attach(this);
        if (param != null && param.getClassLoader() != null) {
            SystemServerHook.init(param.getClassLoader());
        }
    }

    @Override
    public void onPackageReady(PackageReadyParam param) {
        HookCompat.attach(this);
        if (param == null) {
            return;
        }
        String pkg = param.getPackageName();
        if (!ReplyProtocol.isTargetQqPackage(pkg)) {
            return;
        }
        String proc = (mProcessName != null && !mProcessName.isEmpty()) ? mProcessName : pkg;
        if (!ReplyProtocol.shouldHookQqProcess(pkg, proc)) {
            return;
        }
        QqProcessHook.init(
                pkg,
                proc,
                param.getClassLoader(),
                param.getApplicationInfo(),
                param.getAppComponentFactory()
        );
    }
}
