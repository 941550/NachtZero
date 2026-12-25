package com.nacht.zero;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;
import io.github.libxposed.service.XposedService;
import io.github.libxposed.service.XposedServiceHelper;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * UI-side bridge to io.github.libxposed:service:102.0.0.
 * Caches the bound XposedService instance across Activity recreations, inspects live LSPosed
 * framework name/version/API level (>= 102 check), and queries/requests module scope.
 *
 * IMPORTANT: Never imports io.github.libxposed.api.* so MainActivity runs cleanly in app process.
 */
public final class ModuleStatus {
    public static final int REQUIRED_MIN_LSP_API = 102;

    public interface StatusListener {
        void onStatusUpdated(Snapshot snapshot);
    }

    public static final class Snapshot {
        public final boolean serviceConnected;
        public final String frameworkName;
        public final String frameworkVersion;
        public final long frameworkVersionCode;
        public final int apiVersion;
        public final List<String> scope;

        public Snapshot(boolean serviceConnected,
                        String frameworkName,
                        String frameworkVersion,
                        long frameworkVersionCode,
                        int apiVersion,
                        List<String> scope) {
            this.serviceConnected = serviceConnected;
            this.frameworkName = frameworkName == null ? "" : frameworkName;
            this.frameworkVersion = frameworkVersion == null ? "" : frameworkVersion;
            this.frameworkVersionCode = frameworkVersionCode;
            this.apiVersion = apiVersion;
            this.scope = scope == null
                    ? Collections.<String>emptyList()
                    : Collections.unmodifiableList(new ArrayList<>(scope));
        }

        public static Snapshot disconnected() {
            return new Snapshot(false, "", "", 0L, 0, Collections.<String>emptyList());
        }

        public boolean isApiVersionSupported() {
            return serviceConnected && apiVersion >= REQUIRED_MIN_LSP_API;
        }

        public boolean hasQqOrTimScope() {
            return scope.contains(ReplyProtocol.PKG_QQ) || scope.contains(ReplyProtocol.PKG_TIM);
        }

        public boolean hasOnlyAndroidWithoutSystem() {
            boolean hasTrueSys = scope.contains("system") || scope.contains("system_server");
            return !hasTrueSys && scope.contains("android");
        }

        public boolean hasSystemFrameworkScope() {
            if (scope.contains("system") || scope.contains("system_server")) {
                return true;
            }
            if (frameworkName != null && frameworkName.toLowerCase().contains("vector")) {
                return false;
            }
            return scope.contains("android");
        }
    }

    private static final AtomicBoolean REGISTERED = new AtomicBoolean(false);
    private static final CopyOnWriteArrayList<StatusListener> LISTENERS = new CopyOnWriteArrayList<>();
    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());

    private static volatile XposedService sBoundService;
    private static volatile Snapshot sLatestSnapshot = Snapshot.disconnected();

    private ModuleStatus() {}

    public static void ensureInitialized() {
        if (!REGISTERED.compareAndSet(false, true)) {
            return;
        }
        try {
            XposedServiceHelper.registerListener(new XposedServiceHelper.OnServiceListener() {
                @Override
                public void onServiceBind(XposedService service) {
                    sBoundService = service;
                    rebuildAndBroadcastSnapshot();
                }

                @Override
                public void onServiceDied(XposedService service) {
                    if (sBoundService == service) {
                        sBoundService = null;
                    }
                    sLatestSnapshot = Snapshot.disconnected();
                    notifyListenersOnMain(sLatestSnapshot);
                }
            });
        } catch (Throwable ignored) {
        }
    }

    public static String queryLiveSystemServerHeartbeat(Context ctx) {
        if (ctx == null || Build.VERSION.SDK_INT < 26) return null;
        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return null;
            NotificationChannel ch = nm.getNotificationChannel("__nachtzero_sys_ping__");
            if (ch != null && ch.getName() != null) {
                String val = ch.getName().toString();
                if (val.startsWith("OK|")) {
                    return val.substring(3);
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    public static Snapshot getLatestSnapshot() {
        ensureInitialized();
        return sLatestSnapshot;
    }

    public static void refreshSnapshot() {
        ensureInitialized();
        rebuildAndBroadcastSnapshot();
    }

    public static void addListener(final StatusListener listener) {
        ensureInitialized();
        if (listener == null) return;
        LISTENERS.addIfAbsent(listener);
        final Snapshot snap = sLatestSnapshot;
        MAIN_HANDLER.post(new Runnable() {
            @Override
            public void run() {
                listener.onStatusUpdated(snap);
            }
        });
    }

    public static void removeListener(StatusListener listener) {
        if (listener != null) {
            LISTENERS.remove(listener);
        }
    }

    public static void requestRecommendedScope() {
        requestRecommendedScope(null);
    }

    public static void requestRecommendedScope(final Context uiCtx) {
        final XposedService svc = sBoundService;
        if (svc == null) {
            postUiToast(uiCtx, "尚未连接 LSPosed 服务，请打开 LSPosed 管理器手动勾选作用域");
            return;
        }
        try {
            List<String> current = svc.getScope();
            List<String> toRequest = new ArrayList<>();
            if (current == null || !current.contains("system")) {
                toRequest.add("system");
            }
            if (current == null || (!current.contains(ReplyProtocol.PKG_QQ) && !current.contains(ReplyProtocol.PKG_TIM))) {
                toRequest.add(ReplyProtocol.PKG_QQ);
            }
            if (toRequest.isEmpty()) {
                rebuildAndBroadcastSnapshot();
                postUiToast(uiCtx, "当前 QQ 与系统框架作用域已全部就绪");
                return;
            }
            final boolean requestedSys = toRequest.contains("system");
            final boolean sysAlreadyLive = queryLiveSystemServerHeartbeat(uiCtx) != null;
            postUiToast(uiCtx, "已向 LSPosed 发起作用域申请，请在弹窗中确认");
            svc.requestScope(toRequest, new XposedService.OnScopeEventListener() {
                @Override
                public void onScopeRequestApproved(List<String> approved) {
                    rebuildAndBroadcastSnapshot();
                    if (requestedSys && !sysAlreadyLive) {
                        postUiToast(uiCtx, "✓ 作用域授权已生效，首次勾选系统框架请重启手机或软重启用户空间");
                    } else {
                        postUiToast(uiCtx, "✓ 作用域授权已生效，建议点击「快捷重启」重载宿主");
                    }
                }

                @Override
                public void onScopeRequestFailed(String message) {
                    rebuildAndBroadcastSnapshot();
                    postUiToast(uiCtx, "自动授权未完成，请前往 LSPosed 管理器手动勾选 QQ 与系统框架");
                }
            });
        } catch (Throwable ignored) {
            postUiToast(uiCtx, "请前往 LSPosed 管理器手动勾选 QQ 与系统框架作用域");
        }
    }

    private static void postUiToast(final Context ctx, final String msg) {
        if (ctx == null || msg == null) return;
        final Context appCtx = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
        MAIN_HANDLER.post(new Runnable() {
            @Override
            public void run() {
                try {
                    Toast.makeText(appCtx, msg, Toast.LENGTH_SHORT).show();
                } catch (Throwable ignored) {
                }
            }
        });
    }

    private static void rebuildAndBroadcastSnapshot() {
        XposedService svc = sBoundService;
        if (svc == null) {
            sLatestSnapshot = Snapshot.disconnected();
            notifyListenersOnMain(sLatestSnapshot);
            return;
        }
        try {
            String name = svc.getFrameworkName();
            String ver = svc.getFrameworkVersion();
            long verCode = svc.getFrameworkVersionCode();
            int api = svc.getApiVersion();
            List<String> scope = svc.getScope();
            sLatestSnapshot = new Snapshot(true, name, ver, verCode, api, scope);
        } catch (Throwable ignored) {
            sLatestSnapshot = new Snapshot(true, "LSPosed", "", 0L, 0, Collections.<String>emptyList());
        }
        notifyListenersOnMain(sLatestSnapshot);
    }

    private static void notifyListenersOnMain(final Snapshot snap) {
        MAIN_HANDLER.post(new Runnable() {
            @Override
            public void run() {
                for (StatusListener l : LISTENERS) {
                    try {
                        l.onStatusUpdated(snap);
                    } catch (Throwable ignored) {
                    }
                }
            }
        });
    }
}
