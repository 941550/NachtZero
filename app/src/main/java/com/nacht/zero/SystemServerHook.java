package com.nacht.zero;

import android.app.ActivityManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.net.Uri;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcelable;
import android.os.Process;
import android.os.UserHandle;
import android.os.UserManager;
import android.service.notification.StatusBarNotification;
import android.text.TextUtils;
import io.github.libxposed.api.XposedInterface;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * System-framework ("system" scope) NotificationManagerService & one-shot cold-reply wakeup hook
 * built on official libxposed API 102.
 *
 * v1.4.6 OriginOS & Multi-ROM Offline Push Fix (verified on vivo V2520A / Android 16 OriginOS 6 / LSPosed 2.2.3):
 *   1. Binder.clearCallingIdentity() around all system_server PendingIntent minting, user-context
 *      creation, PackageManager receiver queries, and PendingIntent target inspection.
 *      Fixes SecurityException ("getIntentSender() from pid=3823, uid=10183 is not allowed to send
 *      as package android") when com.vivo.pushservice invokes VivoNotificationManagerServiceImpl
 *      .enqueueOverrideNotification -> enqueueNotificationInternal before clearing Binder identity.
 *   2. Preserves sLastTrace across subsequent Aggregate_AlertingSection AUTOGROUP_SUMMARY posts so
 *      successful offline enhancements are never overwritten 200ms later by summary skip traces.
 *   3. Multi-stage LSPosed 2.2.3 / Vector v2.2 onModuleLoaded bootstrap + 4-layer idempotent NMS
 *      hooks + zero-autostart PendingIntentRecord.sendInner cold wakeup.
 */
public final class SystemServerHook {
    private SystemServerHook() {}

    private static final String TAG = "[NachtZero-Sys] ";
    public static final String HEARTBEAT_CHANNEL_ID = "__nachtzero_sys_ping__";

    private static final String NMS_CLASS_NAME =
            "com.android.server.notification.NotificationManagerService";
    private static final int PER_USER_RANGE = 100000;
    private static final int SYS_ROTATING_ID_BASE = 810000;
    private static final int SYS_ROTATING_ID_SPAN = 40000;
    private static final int REASON_NOTIFICATION_SERVICE = 310;
    private static final long WARM_ALLOWLIST_DURATION_MS = 10_000L;
    private static final long COLD_ALLOWLIST_DURATION_MS = 24_000L;
    private static final long MAX_COLD_BIND_HOLD_MS = 22_000L;
    private static final Object ASYNC_HANDLER_LOCK = new Object();
    private static volatile HandlerThread sAsyncThread;
    private static volatile Handler sAsyncHandler;
    private static volatile Object sCachedNmsLock;
    private static volatile Object sCachedPrefHelper;
    private static final ThreadLocal<Boolean> IN_SEND_INNER_GUARD = new ThreadLocal<>();
    private static final AtomicBoolean KEY_PROVIDER_REGISTERED = new AtomicBoolean(false);
    private static final Object IPC_SECRET_LOCK = new Object();
    private static volatile byte[] sIpcMasterSecret;
    private static final ConcurrentHashMap<String, byte[]> DERIVED_IPC_KEY_BYTES =
            new ConcurrentHashMap<>(8);
    private static final ConcurrentHashMap<String, String> DERIVED_IPC_KEY_HEX =
            new ConcurrentHashMap<>(8);
    private static final ConcurrentHashMap<Integer, String> VERIFIED_UID_PKG_CACHE =
            new ConcurrentHashMap<>(16);
    private static final ConcurrentHashMap<Integer, List<ColdServiceHold>> ACTIVE_COLD_HOLDS =
            new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, ComponentName> MAIN_SVC_CACHE =
            new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, ComponentName> MSF_SVC_CACHE =
            new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Integer, Context> USER_CTX_CACHE =
            new ConcurrentHashMap<>(8);
    private static final ConcurrentHashMap<String, Context> HOST_PKG_CTX_CACHE =
            new ConcurrentHashMap<>(8);
    private static final ConcurrentHashMap<Integer, String> HOST_PROTO_SUMMARY_CACHE =
            new ConcurrentHashMap<>(4);
    private static final ConcurrentHashMap<Integer, Long> HOST_PROTO_SUMMARY_AT_MS =
            new ConcurrentHashMap<>(4);
    private static volatile Object sCachedDeviceIdleInternal;
    private static volatile Object sCachedAmInternal;
    private static final long OFFLINE_HANDOVER_CANCEL_DELAY_MS = 95L;
    private static final Object OFFLINE_CONV_LOCK = new Object();
    private static final LinkedHashMap<String, List<Integer>> OFFLINE_ACTIVE_IDS_BY_CONV =
            new LinkedHashMap<String, List<Integer>>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, List<Integer>> eldest) {
                    return size() > 128;
                }
            };

    private static final class ColdServiceHold {
        final Context userCtx;
        final ServiceConnection conn;
        final AtomicBoolean released = new AtomicBoolean(false);

        ColdServiceHold(Context userCtx, ServiceConnection conn) {
            this.userCtx = userCtx;
            this.conn = conn;
        }

        void releaseNow() {
            if (released.compareAndSet(false, true)) {
                final long ident = Binder.clearCallingIdentity();
                try {
                    userCtx.unbindService(conn);
                } catch (Throwable ignored) {
                } finally {
                    Binder.restoreCallingIdentity(ident);
                }
            }
        }
    }

    private static boolean isRemoteInputSpinnerRebuild(Notification n, int id) {
        if (n == null || n.extras == null || id < 710000) return false;
        try {
            CharSequence[] hist = n.extras.getCharSequenceArray(Notification.EXTRA_REMOTE_INPUT_HISTORY);
            return hist != null && hist.length > 0;
        } catch (Throwable ignored) {
            return false;
        }
    }
    private static final int FLAG_AUTOGROUP_SUMMARY_COMPAT = 0x00000400;

    private static final boolean IS_VIVO_OR_IQOO = detectVivoOrIqoo();

    private static final AtomicBoolean INITIALIZED = new AtomicBoolean(false);
    private static final AtomicBoolean BOOTSTRAP_ARMED = new AtomicBoolean(false);
    private static final Set<Class<?>> HOOKED_BINDER_STUBS =
            Collections.synchronizedSet(new HashSet<Class<?>>());
    private static final AtomicInteger SYS_ROTATING_SEQ = new AtomicInteger(
            (int) ((System.currentTimeMillis() / 19L) & 0x7FFFFFFF)
    );
    private static final AtomicInteger OFFLINE_ENHANCED_COUNT = new AtomicInteger(0);
    private static final AtomicInteger COLD_WAKE_COUNT = new AtomicInteger(0);

    private static volatile String sBootSource = "none";
    private static volatile String sMountedHooksTag = "";
    private static volatile String sLastTrace = "待收离线消息";
    private static volatile Context sCachedSysContext;
    private static volatile Method sPendingIntentGetIntent;
    private static volatile boolean sGetIntentResolved;

    private static boolean detectVivoOrIqoo() {
        String m = Build.MANUFACTURER == null ? "" : Build.MANUFACTURER.toLowerCase();
        String b = Build.BRAND == null ? "" : Build.BRAND.toLowerCase();
        return m.contains("vivo") || b.contains("vivo") || b.contains("iqoo");
    }

    public static boolean isInitialized() {
        return INITIALIZED.get();
    }

    public static boolean canLoadNms(ClassLoader cl) {
        return cl != null && HookCompat.findClassIfExists(NMS_CLASS_NAME, cl) != null;
    }

    private static String buildHeartbeatSummary() {
        return "OK|READY";
    }

    /**
     * Lazy background HandlerThread Looper: avoids touching Looper.getMainLooper() during
     * SystemServerHook.<clinit> (early onModuleLoaded before SystemServer prepares main Looper)
     * and keeps deferred cleanup/unbind/bind tasks off the main system_server & Binder lock paths.
     */
    private static Handler obtainAsyncHandler() {
        Handler existing = sAsyncHandler;
        if (existing != null) {
            return existing;
        }
        synchronized (ASYNC_HANDLER_LOCK) {
            if (sAsyncHandler != null) {
                return sAsyncHandler;
            }
            try {
                HandlerThread ht = new HandlerThread("NachtZero-SysAsync", Process.THREAD_PRIORITY_BACKGROUND);
                ht.start();
                Looper looper = ht.getLooper();
                if (looper != null) {
                    sAsyncThread = ht;
                    sAsyncHandler = new Handler(looper);
                    return sAsyncHandler;
                }
            } catch (Throwable ignored) {
            }
            Looper mainLooper = Looper.getMainLooper();
            return mainLooper != null ? new Handler(mainLooper) : null;
        }
    }

    private static void postSysAsync(Runnable task) {
        if (task == null) return;
        Handler h = obtainAsyncHandler();
        if (h != null) {
            h.post(task);
        }
    }

    private static void postSysAsyncDelayed(Runnable task, long delayMs) {
        if (task == null) return;
        Handler h = obtainAsyncHandler();
        if (h != null) {
            h.postDelayed(task, delayMs);
        }
    }

    private static void captureNmsLocks(Object candidate) {
        if (candidate == null) return;
        if (sCachedNmsLock == null) {
            Object lock = HookCompat.getObjectField(candidate, "mNotificationLock");
            if (lock == null) {
                Object outer = HookCompat.getObjectField(candidate, "this$0");
                if (outer != null) {
                    lock = HookCompat.getObjectField(outer, "mNotificationLock");
                }
            }
            if (lock != null) {
                sCachedNmsLock = lock;
            }
        }
        if (sCachedPrefHelper == null) {
            Object ph = HookCompat.getObjectField(candidate, "mPreferencesHelper");
            if (ph == null) {
                Object outer = HookCompat.getObjectField(candidate, "this$0");
                if (outer != null) {
                    ph = HookCompat.getObjectField(outer, "mPreferencesHelper");
                }
            }
            if (ph != null) {
                sCachedPrefHelper = ph;
            }
        }
    }

    /**
     * Strict lock-order guard: returns true if the current thread holds NotificationManagerService's
     * mNotificationLock or PreferencesHelper monitor, ensuring we NEVER invoke cross-service Binder/AMS/PMS
     * calls while holding notification locks.
     */
    private static boolean isHoldingNotificationLock(Object candidate) {
        captureNmsLocks(candidate);
        Object nmsLock = sCachedNmsLock;
        if (nmsLock != null && Thread.holdsLock(nmsLock)) {
            return true;
        }
        Object ph = sCachedPrefHelper;
        if (ph != null && Thread.holdsLock(ph)) {
            return true;
        }
        return candidate != null && Thread.holdsLock(candidate);
    }

    private static boolean holdsPendingIntentLock(Object pir) {
        if (pir == null) return false;
        if (Thread.holdsLock(pir)) return true;
        Object ctrl = HookCompat.getObjectField(pir, "controller");
        if (ctrl != null) {
            if (Thread.holdsLock(ctrl)) return true;
            Object lock = HookCompat.getObjectField(ctrl, "mLock");
            if (lock != null && Thread.holdsLock(lock)) {
                return true;
            }
        }
        return false;
    }

    private static void ensureKeyProviderRegistered() {
        if (KEY_PROVIDER_REGISTERED.compareAndSet(false, true)) {
            IpcAuth.registerSystemKeyProvider(new IpcAuth.SystemKeyProvider() {
                @Override
                public byte[] deriveKey(int userId, String hostPkg) {
                    return getOrDeriveIpcSecretBytes(userId, hostPkg);
                }
            });
        }
    }

    private static byte[] obtainMasterSecret() {
        byte[] secret = sIpcMasterSecret;
        if (secret != null) return secret;
        synchronized (IPC_SECRET_LOCK) {
            if (sIpcMasterSecret == null) {
                byte[] generated = new byte[32];
                new SecureRandom().nextBytes(generated);
                sIpcMasterSecret = generated;
            }
            return sIpcMasterSecret;
        }
    }

    public static byte[] getOrDeriveIpcSecretBytes(int userId, String hostPkg) {
        String safePkg = ReplyProtocol.isTargetQqPackage(hostPkg) ? hostPkg : ReplyProtocol.PKG_QQ;
        int safeUser = (userId >= 0 && userId <= 9999) ? userId : 0;
        String cacheKey = safeUser + "#" + safePkg;
        byte[] cached = DERIVED_IPC_KEY_BYTES.get(cacheKey);
        if (cached != null) {
            return cached.clone();
        }
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(obtainMasterSecret(), "HmacSHA256"));
            byte[] derived = mac.doFinal(("NZ-IPC-KEY-v1|" + safeUser + "|" + safePkg).getBytes(StandardCharsets.UTF_8));
            if (DERIVED_IPC_KEY_BYTES.size() < 32) {
                DERIVED_IPC_KEY_BYTES.putIfAbsent(cacheKey, derived);
            }
            byte[] stored = DERIVED_IPC_KEY_BYTES.get(cacheKey);
            return (stored != null ? stored : derived).clone();
        } catch (Throwable t) {
            return obtainMasterSecret().clone();
        }
    }

    private static String getOrDeriveIpcSecretHex(int userId, String hostPkg) {
        String safePkg = ReplyProtocol.isTargetQqPackage(hostPkg) ? hostPkg : ReplyProtocol.PKG_QQ;
        int safeUser = (userId >= 0 && userId <= 9999) ? userId : 0;
        String cacheKey = safeUser + "#" + safePkg;
        String cached = DERIVED_IPC_KEY_HEX.get(cacheKey);
        if (cached != null) return cached;
        String hex = IpcAuth.bytesToHex(getOrDeriveIpcSecretBytes(safeUser, safePkg));
        if (DERIVED_IPC_KEY_HEX.size() < 32) {
            DERIVED_IPC_KEY_HEX.putIfAbsent(cacheKey, hex);
        }
        return hex;
    }

    private static void recordVerifiedTargetUid(int uid, String pkg) {
        if (uid > Process.SYSTEM_UID && isPlausibleLinuxAppOrSysUid(uid) && ReplyProtocol.isTargetQqPackage(pkg)) {
            if (VERIFIED_UID_PKG_CACHE.size() < 64) {
                VERIFIED_UID_PKG_CACHE.putIfAbsent(uid, pkg);
            }
        }
    }

    private static String resolveVerifiedTargetPkgForUid(int callerUid, boolean allowCrossServiceLookup) {
        if (callerUid <= Process.SYSTEM_UID || !isPlausibleLinuxAppOrSysUid(callerUid)) {
            return null;
        }
        String cached = VERIFIED_UID_PKG_CACHE.get(callerUid);
        if (cached != null) {
            return cached.isEmpty() ? null : cached;
        }
        if (!allowCrossServiceLookup) {
            return null;
        }
        final long ident = Binder.clearCallingIdentity();
        try {
            Context sysCtx = obtainSystemContext(null);
            if (sysCtx != null) {
                PackageManager pm = sysCtx.getPackageManager();
                if (pm != null) {
                    String[] pkgs = pm.getPackagesForUid(callerUid);
                    if (pkgs != null) {
                        for (String p : pkgs) {
                            if (ReplyProtocol.isTargetQqPackage(p)) {
                                if (VERIFIED_UID_PKG_CACHE.size() < 64) {
                                    VERIFIED_UID_PKG_CACHE.put(callerUid, p);
                                }
                                return p;
                            }
                        }
                        if (VERIFIED_UID_PKG_CACHE.size() < 64) {
                            VERIFIED_UID_PKG_CACHE.put(callerUid, "");
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        } finally {
            Binder.restoreCallingIdentity(ident);
        }
        return null;
    }

    private static NotificationChannel handleSpecialChannelQuery(Object receiverObj, List<Object> args) {
        if (args == null || args.isEmpty() || Build.VERSION.SDK_INT < 26) {
            return null;
        }
        for (Object a : args) {
            if (HEARTBEAT_CHANNEL_ID.equals(a)) {
                return new NotificationChannel(
                        HEARTBEAT_CHANNEL_ID,
                        buildHeartbeatSummary(),
                        NotificationManager.IMPORTANCE_NONE
                );
            }
            if (ReplyProtocol.RELEASE_HOLD_CHANNEL_ID.equals(a)) {
                final int callerUid = Binder.getCallingUid();
                boolean allowCrossSvc = !isHoldingNotificationLock(receiverObj);
                if (resolveVerifiedTargetPkgForUid(callerUid, allowCrossSvc) == null) {
                    return null;
                }
                final int callerUserId = callerUid / PER_USER_RANGE;
                postSysAsync(new Runnable() {
                    @Override
                    public void run() {
                        releaseColdProcessHoldsForUser(callerUserId);
                    }
                });
                return new NotificationChannel(
                        ReplyProtocol.RELEASE_HOLD_CHANNEL_ID,
                        "OK",
                        NotificationManager.IMPORTANCE_NONE
                );
            }
            if (ReplyProtocol.HOST_PROTO_CHANNEL_ID.equals(a)) {
                final int callerUid = Binder.getCallingUid();
                final int callerUserId = callerUid / PER_USER_RANGE;
                String protoSummary = queryAstraHostProtocolSummary(callerUserId, !isHoldingNotificationLock(receiverObj));
                return new NotificationChannel(
                        ReplyProtocol.HOST_PROTO_CHANNEL_ID,
                        protoSummary,
                        NotificationManager.IMPORTANCE_NONE
                );
            }
            if (ReplyProtocol.IPC_KEY_CHANNEL_ID.equals(a)) {
                final int callerUid = Binder.getCallingUid();
                boolean allowCrossSvc = !isHoldingNotificationLock(receiverObj);
                String verifiedPkg = resolveVerifiedTargetPkgForUid(callerUid, allowCrossSvc);
                if (verifiedPkg == null) {
                    return null;
                }
                int callerUserId = callerUid / PER_USER_RANGE;
                String keyHex = getOrDeriveIpcSecretHex(callerUserId, verifiedPkg);
                return new NotificationChannel(
                        ReplyProtocol.IPC_KEY_CHANNEL_ID,
                        "KEY|" + keyHex,
                        NotificationManager.IMPORTANCE_NONE
                );
            }
        }
        return null;
    }

    public static void bootstrapFromModuleLoaded() {
        if (INITIALIZED.get()) return;

        ClassLoader immediate = findExistingSystemServerClassLoader();
        if (immediate != null) {
            init(immediate, "onModLoaded-live");
            return;
        }

        if (!BOOTSTRAP_ARMED.compareAndSet(false, true)) {
            return;
        }
        ClassLoader bootCl = Binder.class.getClassLoader();
        if (bootCl == null) {
            bootCl = ClassLoader.getSystemClassLoader();
        }
        if (bootCl == null) return;

        try {
            Class<?> clFactory = HookCompat.findClassIfExists(
                    "com.android.internal.os.ClassLoaderFactory", bootCl
            );
            if (clFactory != null) {
                HookCompat.hookAllMethodsAfter(clFactory, "createClassLoader", new HookCompat.AfterObserver() {
                    @Override
                    public void onAfter(XposedInterface.Chain chain, Object result) {
                        if (!INITIALIZED.get() && result instanceof ClassLoader) {
                            ClassLoader cand = (ClassLoader) result;
                            if (canLoadNms(cand)) {
                                init(cand, "CLFactory");
                            }
                        }
                    }
                });
            }
        } catch (Throwable ignored) {
        }

        try {
            Class<?> runtimeInit = HookCompat.findClassIfExists(
                    "com.android.internal.os.RuntimeInit", bootCl
            );
            if (runtimeInit != null) {
                HookCompat.hookAllMethodsBefore(runtimeInit, "findStaticMain", new HookCompat.BeforeObserver() {
                    @Override
                    public void onBefore(XposedInterface.Chain chain) {
                        if (INITIALIZED.get()) return;
                        List<Object> args = chain.getArgs();
                        if (args != null) {
                            for (Object a : args) {
                                if (a instanceof ClassLoader && canLoadNms((ClassLoader) a)) {
                                    init((ClassLoader) a, "RuntimeInit");
                                    return;
                                }
                            }
                        }
                    }
                });
            }
        } catch (Throwable ignored) {
        }

        try {
            Class<?> svcMgr = HookCompat.findClassIfExists("android.os.ServiceManager", bootCl);
            if (svcMgr != null) {
                HookCompat.hookAllMethodsBefore(svcMgr, "addService", new HookCompat.BeforeObserver() {
                    @Override
                    public void onBefore(XposedInterface.Chain chain) {
                        if (INITIALIZED.get()) return;
                        List<Object> args = chain.getArgs();
                        if (args != null && args.size() >= 2 && args.get(1) != null) {
                            ClassLoader cand = args.get(1).getClass().getClassLoader();
                            if (canLoadNms(cand)) {
                                init(cand, "SvcMgrAdd");
                            }
                        }
                    }
                });
            }
        } catch (Throwable ignored) {
        }
    }

    private static ClassLoader findExistingSystemServerClassLoader() {
        try {
            ClassLoader curCl = Thread.currentThread().getContextClassLoader();
            if (canLoadNms(curCl)) return curCl;
        } catch (Throwable ignored) {
        }
        try {
            for (Thread t : Thread.getAllStackTraces().keySet()) {
                if (t == null) continue;
                ClassLoader tcl = t.getContextClassLoader();
                if (canLoadNms(tcl)) return tcl;
            }
        } catch (Throwable ignored) {
        }
        try {
            IBinder notifBinder = checkServiceNonBlocking("notification");
            if (notifBinder != null) {
                ClassLoader bcl = notifBinder.getClass().getClassLoader();
                if (canLoadNms(bcl)) return bcl;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static IBinder checkServiceNonBlocking(String serviceName) {
        try {
            Class<?> sm = Class.forName("android.os.ServiceManager");
            Method check = sm.getMethod("checkService", String.class);
            Object res = check.invoke(null, serviceName);
            if (res instanceof IBinder) {
                return (IBinder) res;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    public static void init(final ClassLoader sysClassLoader) {
        init(sysClassLoader, "default");
    }

    public static void init(final ClassLoader sysClassLoader, final String sourceTag) {
        if (sysClassLoader == null || !canLoadNms(sysClassLoader)) {
            return;
        }
        if (!INITIALIZED.compareAndSet(false, true)) {
            return;
        }
        sBootSource = sourceTag == null ? "init" : sourceTag;
        ensureKeyProviderRegistered();
        HookCompat.log(TAG + "Initializing system_server hooks via " + sBootSource);
        installAstraPublishPermissionHook(sysClassLoader);
        installNotificationHooks(sysClassLoader);
        installHeartbeatProbeHook(sysClassLoader);
        installOneShotColdReplyWakeupHook(sysClassLoader);
    }

    private static void installHeartbeatProbeHook(final ClassLoader sysClassLoader) {
        final XposedInterface.Hooker heartbeatHooker = new XposedInterface.Hooker() {
            @Override
            public Object intercept(XposedInterface.Chain chain) throws Throwable {
                NotificationChannel special = handleSpecialChannelQuery(chain.getThisObject(), chain.getArgs());
                if (special != null) {
                    return special;
                }
                return chain.proceed();
            }
        };

        try {
            Class<?> prefHelper = HookCompat.findClassIfExists(
                    "com.android.server.notification.PreferencesHelper",
                    sysClassLoader
            );
            if (prefHelper != null) {
                HookCompat.deoptimizeAllMethods(prefHelper, "getNotificationChannel");
                HookCompat.hookAllMethodsIntercept(prefHelper, "getNotificationChannel", heartbeatHooker);
            }
        } catch (Throwable ignored) {
        }

        try {
            Class<?> nmsCls = HookCompat.findClassIfExists(NMS_CLASS_NAME, sysClassLoader);
            if (nmsCls != null) {
                HookCompat.hookAllMethodsIntercept(nmsCls, "getNotificationChannel", heartbeatHooker);
            }
            IBinder liveNotifBinder = checkServiceNonBlocking("notification");
            if (liveNotifBinder != null && !(liveNotifBinder.getClass().getName().contains("BinderProxy"))) {
                HookCompat.hookAllMethodsIntercept(liveNotifBinder.getClass(), "getNotificationChannel", heartbeatHooker);
            }
        } catch (Throwable ignored) {
        }
    }

    private static void installNotificationHooks(final ClassLoader sysClassLoader) {
        StringBuilder mounted = new StringBuilder();
        try {
            final Class<?> nmsCls = HookCompat.findClassIfExists(NMS_CLASS_NAME, sysClassLoader);
            final Class<?> recordCls = HookCompat.findClassIfExists(
                    "com.android.server.notification.NotificationRecord",
                    sysClassLoader
            );
            final boolean hasDownstreamFallback = (recordCls != null);

            final XposedInterface.Hooker enqueueHooker = new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    List<Object> args = chain.getArgs();
                    if (args == null || args.size() < 4) {
                        return chain.proceed();
                    }
                    Object fastArg0 = args.get(0);
                    if (fastArg0 instanceof String) {
                        String fastPkg0 = (String) fastArg0;
                        if (!fastPkg0.isEmpty()
                                && !ReplyProtocol.isTargetQqPackage(fastPkg0)
                                && !isPotentialPushDelegatorPackage(fastPkg0)) {
                            return chain.proceed();
                        }
                    }

                    int notifIdx = -1;
                    Notification notification = null;
                    for (int i = 0; i < args.size(); i++) {
                        Object item = args.get(i);
                        if (item instanceof Notification) {
                            notifIdx = i;
                            notification = (Notification) item;
                            break;
                        }
                    }
                    if (notification == null) {
                        return chain.proceed();
                    }

                    boolean alreadySysUpgradedV6 = notification.extras != null
                            && notification.extras.getBoolean(ReplyProtocol.EXTRA_SYS_UPGRADED_V6, false);
                    if (alreadySysUpgradedV6) {
                        return chain.proceed();
                    }

                    Object arg0 = args.get(0);
                    String rawPkg0 = (arg0 instanceof String) ? (String) arg0 : "";
                    String pkg = null;
                    boolean arg0IsTarget = ReplyProtocol.isTargetQqPackage(rawPkg0);
                    if (arg0IsTarget) {
                        pkg = rawPkg0;
                    } else {
                        String candidatePkg = detectDelegatedQqPackage(args, notifIdx, notification);
                        if (ReplyProtocol.isTargetQqPackage(candidatePkg)) {
                            if (hasDownstreamFallback && isVivoPushPackage(rawPkg0)) {
                                // Let VivoNotificationManagerServiceImpl.enqueueOverrideNotification
                                // rewrite pkg/uid into com.tencent.mobileqq first!
                                if (OFFLINE_ENHANCED_COUNT.get() == 0) {
                                    sLastTrace = "vivo代发待后置增强";
                                }
                                return chain.proceed();
                            }
                            pkg = candidatePkg;
                        }
                    }

                    if (!ReplyProtocol.isTargetQqPackage(pkg) || isHoldingNotificationLock(chain.getThisObject())) {
                        return chain.proceed();
                    }

                    int tagIdx = -1;
                    int idIdx = -1;
                    String tag = null;
                    int id = 0;
                    if (notifIdx >= 2
                            && (args.get(notifIdx - 2) == null || args.get(notifIdx - 2) instanceof String)
                            && args.get(notifIdx - 1) instanceof Integer) {
                        tagIdx = notifIdx - 2;
                        idIdx = notifIdx - 1;
                        tag = (String) args.get(tagIdx);
                        id = (Integer) args.get(idIdx);
                    }

                    int callingUid = 0;
                    if (notifIdx >= 5 && args.get(2) instanceof Integer) {
                        int candUid = (Integer) args.get(2);
                        if (isPlausibleLinuxAppOrSysUid(candUid)) {
                            callingUid = candUid;
                        }
                    }

                    if (arg0IsTarget && callingUid > Process.SYSTEM_UID) {
                        recordVerifiedTargetUid(callingUid, pkg);
                    }
                    int targetUserId = resolveTargetUserFromArgs(args, notifIdx, callingUid);

                    Context baseSysCtx = obtainSystemContext(chain.getThisObject());
                    if (baseSysCtx == null) {
                        return chain.proceed();
                    }

                    boolean canRotateArgs = arg0IsTarget && idIdx >= 0 && !isOpaqueVendorOverrideTag(tag)
                            && !isRemoteInputSpinnerRebuild(notification, id);
                    int finalId;
                    // Clear Binder calling identity (e.g. com.vivo.pushservice uid=10183) BEFORE
                    // createContextAsUser, PackageManager queries, and PendingIntent.getBroadcast!
                    final long ident = Binder.clearCallingIdentity();
                    try {
                        Context userScopedSysCtx = resolveContextForUser(baseSysCtx, targetUserId, callingUid);
                        if (userScopedSysCtx == null) {
                            finalId = id;
                        } else {
                            finalId = enhanceQqNotificationInSystem(
                                    userScopedSysCtx, pkg, notification, tag, id, canRotateArgs, "NMS"
                            );
                        }
                    } finally {
                        Binder.restoreCallingIdentity(ident);
                    }

                    if (finalId != id && canRotateArgs) {
                        Object[] newArgs = args.toArray(new Object[0]);
                        if (tagIdx >= 0) {
                            newArgs[tagIdx] = null;
                        }
                        newArgs[idIdx] = finalId;
                        return chain.proceed(newArgs);
                    }
                    return chain.proceed();
                }
            };

            if (nmsCls != null) {
                HookCompat.deoptimizeAllMethods(nmsCls, "enqueueNotificationInternal");
                HookCompat.deoptimizeAllMethods(nmsCls, "enqueueNotificationWithTag");
                HookCompat.deoptimizeAllMethods(nmsCls, "postNotificationRunnable");

                HookCompat.hookAllMethodsIntercept(nmsCls, "enqueueNotificationInternal", enqueueHooker);
                HookCompat.hookAllMethodsIntercept(nmsCls, "enqueueNotificationWithTag", enqueueHooker);
                mounted.append("NMS");

                HookCompat.hookAllConstructorsAfter(nmsCls, new HookCompat.AfterObserver() {
                    @Override
                    public void onAfter(XposedInterface.Chain chain, Object result) {
                        Object nmsSelf = chain.getThisObject();
                        if (nmsSelf == null) return;
                        obtainSystemContext(nmsSelf);
                        hookNmsBinderStubIfNeeded(nmsSelf, sysClassLoader, enqueueHooker);
                    }
                });

                IBinder liveNotifBinder = checkServiceNonBlocking("notification");
                if (liveNotifBinder != null && !(liveNotifBinder.getClass().getName().contains("BinderProxy"))) {
                    attachBinderStubHook(liveNotifBinder.getClass(), enqueueHooker);
                    Object outerNms = HookCompat.getObjectField(liveNotifBinder, "this$0");
                    if (outerNms != null) {
                        obtainSystemContext(outerNms);
                    }
                    mounted.append("+LiveStub");
                }
            }

            if (IS_VIVO_OR_IQOO) {
                Class<?> vivoNmsImpl = HookCompat.findClassIfExists(
                        "com.android.server.notification.VivoNotificationManagerServiceImpl",
                        sysClassLoader
                );
                if (vivoNmsImpl != null) {
                    HookCompat.deoptimizeAllMethods(vivoNmsImpl, "enqueueNotificationInternal");
                    HookCompat.deoptimizeAllMethods(vivoNmsImpl, "enqueueNotificationWithTag");
                    mounted.append("+VivoNMS");
                }
            }

            if (recordCls != null) {
                HookCompat.hookAllConstructorsIntercept(recordCls, new XposedInterface.Hooker() {
                    @Override
                    public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        List<Object> args = chain.getArgs();
                        if (args == null || args.isEmpty()) {
                            return chain.proceed();
                        }
                        int sbnIdx = -1;
                        StatusBarNotification sbn = null;
                        Context argCtx = null;
                        for (int i = 0; i < args.size(); i++) {
                            Object item = args.get(i);
                            if (item instanceof StatusBarNotification && sbn == null) {
                                sbnIdx = i;
                                sbn = (StatusBarNotification) item;
                            } else if (item instanceof Context && argCtx == null) {
                                argCtx = (Context) item;
                            }
                        }
                        if (sbn == null) {
                            return chain.proceed();
                        }
                        String sbnPkg = sbn.getPackageName();
                        boolean sbnPkgIsTarget = ReplyProtocol.isTargetQqPackage(sbnPkg);
                        if (!sbnPkgIsTarget && !isVivoPushPackage(sbnPkg) && !isVivoPushPackage(sbn.getOpPkg())) {
                            return chain.proceed();
                        }
                        Notification notification = sbn.getNotification();
                        if (notification == null) {
                            return chain.proceed();
                        }
                        if (notification.extras != null
                                && notification.extras.getBoolean(ReplyProtocol.EXTRA_SYS_UPGRADED_V6, false)) {
                            return chain.proceed();
                        }
                        String targetPkg = sbnPkgIsTarget
                                ? sbnPkg
                                : detectDelegatedQqPackage(Collections.emptyList(), 0, notification);
                        if (!ReplyProtocol.isTargetQqPackage(targetPkg) || isHoldingNotificationLock(null)) {
                            return chain.proceed();
                        }

                        if (argCtx != null && sCachedSysContext == null) {
                            sCachedSysContext = argCtx;
                        }
                        Context baseSysCtx = argCtx != null ? argCtx : obtainSystemContext(null);
                        if (baseSysCtx == null) {
                            return chain.proceed();
                        }

                        int sbnUid = sbn.getUid();
                        if (sbnPkgIsTarget && sbnUid > Process.SYSTEM_UID) {
                            recordVerifiedTargetUid(sbnUid, targetPkg);
                        }
                        int targetUserId = extractUserIdFromSbn(sbn);
                        String origTag = sbn.getTag();
                        int origId = sbn.getId();
                        boolean allowRotate = sbnPkgIsTarget && sbnIdx >= 0
                                && !isRemoteInputSpinnerRebuild(notification, origId);

                        Context userScopedSysCtx;
                        int newId;
                        final long ident = Binder.clearCallingIdentity();
                        try {
                            userScopedSysCtx = resolveContextForUser(baseSysCtx, targetUserId, sbnUid);
                            if (userScopedSysCtx == null) {
                                return chain.proceed();
                            }
                            newId = enhanceQqNotificationInSystem(
                                    userScopedSysCtx, targetPkg, notification, origTag, origId, allowRotate, "Record"
                            );
                        } finally {
                            Binder.restoreCallingIdentity(ident);
                        }

                        if (newId != origId && allowRotate) {
                            try {
                                StatusBarNotification rotatedSbn = new StatusBarNotification(
                                        sbnPkg,
                                        sbn.getOpPkg(),
                                        newId,
                                        null,
                                        sbnUid,
                                        0,
                                        0,
                                        notification,
                                        sbn.getUser(),
                                        sbn.getPostTime()
                                );
                                if (!TextUtils.isEmpty(sbn.getOverrideGroupKey())) {
                                    rotatedSbn.setOverrideGroupKey(sbn.getOverrideGroupKey());
                                }
                                Object[] newArgs = args.toArray(new Object[0]);
                                newArgs[sbnIdx] = rotatedSbn;
                                return chain.proceed(newArgs);
                            } catch (Throwable t) {
                                final long identFallback = Binder.clearCallingIdentity();
                                try {
                                    if (notification.extras != null) {
                                        notification.extras.remove(ReplyProtocol.EXTRA_SYS_UPGRADED_V6);
                                    }
                                    enhanceQqNotificationInSystem(
                                            userScopedSysCtx, targetPkg, notification, origTag, origId, false, "RecordFallback"
                                    );
                                } finally {
                                    Binder.restoreCallingIdentity(identFallback);
                                }
                            }
                        }
                        return chain.proceed();
                    }
                });
                mounted.append("+Rec");
            }

            sMountedHooksTag = mounted.toString();
        } catch (Throwable t) {
            sMountedHooksTag = "ERR:" + t.getClass().getSimpleName();
            HookCompat.log(TAG + "NMS hook init failed: " + t.getMessage(), t);
        }
    }

    private static void hookNmsBinderStubIfNeeded(Object nmsInstance,
                                                  ClassLoader sysCl,
                                                  XposedInterface.Hooker enqueueHooker) {
        if (nmsInstance == null || enqueueHooker == null) return;
        try {
            Class<?> iNotifMgr = HookCompat.findClassIfExists("android.app.INotificationManager", sysCl);
            Object stub = HookCompat.getObjectField(nmsInstance, "mService");
            if (stub != null) {
                attachBinderStubHook(stub.getClass(), enqueueHooker);
            }
            if (iNotifMgr != null) {
                Class<?> cur = nmsInstance.getClass();
                while (cur != null && cur != Object.class) {
                    for (Field f : cur.getDeclaredFields()) {
                        if (iNotifMgr.isAssignableFrom(f.getType())) {
                            f.setAccessible(true);
                            Object val = f.get(nmsInstance);
                            if (val != null) {
                                attachBinderStubHook(val.getClass(), enqueueHooker);
                            }
                        }
                    }
                    cur = cur.getSuperclass();
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static void attachBinderStubHook(Class<?> stubCls, XposedInterface.Hooker enqueueHooker) {
        if (stubCls == null || !HOOKED_BINDER_STUBS.add(stubCls)) return;
        HookCompat.deoptimizeAllMethods(stubCls, "enqueueNotificationWithTag");
        HookCompat.hookAllMethodsIntercept(stubCls, "enqueueNotificationWithTag", enqueueHooker);
        installHeartbeatOnBinderStub(stubCls);
    }

    private static void installHeartbeatOnBinderStub(Class<?> stubCls) {
        try {
            HookCompat.hookAllMethodsIntercept(stubCls, "getNotificationChannel", new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    NotificationChannel special = handleSpecialChannelQuery(chain.getThisObject(), chain.getArgs());
                    if (special != null) {
                        return special;
                    }
                    return chain.proceed();
                }
            });
        } catch (Throwable ignored) {
        }
    }

    private static int enhanceQqNotificationInSystem(Context userScopedSysCtx,
                                                     String pkg,
                                                     Notification notification,
                                                     String tag,
                                                     int id,
                                                     boolean allowOfflineIdRotation,
                                                     String stageName) {
        if (userScopedSysCtx == null || notification == null || isHoldingNotificationLock(null)) return id;
        ensureKeyProviderRegistered();
        final long callingIdent = Binder.clearCallingIdentity();
        try {
            boolean alreadySysUpgradedV6 = notification.extras != null
                    && notification.extras.getBoolean(ReplyProtocol.EXTRA_SYS_UPGRADED_V6, false);
            if (alreadySysUpgradedV6) {
                return id;
            }
            boolean alreadyEnhancedByQq = notification.extras != null
                    && notification.extras.getBoolean(ReplyProtocol.EXTRA_ISLAND_ENHANCED, false);
            if (!alreadyEnhancedByQq && NotificationEnhancer.shouldSkipNotification(notification)) {
                boolean isAutoOrGroupSummary = (notification.flags
                        & (Notification.FLAG_GROUP_SUMMARY | FLAG_AUTOGROUP_SUMMARY_COMPAT)) != 0;
                if (!isAutoOrGroupSummary || OFFLINE_ENHANCED_COUNT.get() == 0) {
                    sLastTrace = "跳过非会话通知@" + stageName;
                }
                return id;
            }

            ComponentName staticReceiver = ReceiverResolver.pickPrimaryReceiver(userScopedSysCtx, pkg);
            if (staticReceiver == null) {
                sLastTrace = "未找到接收器@" + stageName;
                return id;
            }

            ReplyProtocol.RouteHint hint = new ReplyProtocol.RouteHint();
            hint.notifTag = tag;
            hint.notifId = id;
            hint.title = NotificationEnhancer.extractNotificationTitle(notification);

            if (alreadyEnhancedByQq && notification.extras != null) {
                hint.chatType = notification.extras.getInt(ReplyProtocol.EXTRA_CHAT_TYPE, ReplyProtocol.NT_CHAT_UNKNOWN);
                hint.peerUid = notification.extras.getString(ReplyProtocol.EXTRA_PEER_UID, "");
                hint.peerUin = notification.extras.getString(ReplyProtocol.EXTRA_PEER_UIN, "");
                hint.guildId = notification.extras.getString(ReplyProtocol.EXTRA_GUILD_ID, "");
                String savedTitle = notification.extras.getString(ReplyProtocol.EXTRA_TITLE, "");
                if (!TextUtils.isEmpty(savedTitle)) {
                    hint.title = savedTitle;
                }
            }

            PeerCache.populateHintFromNotificationMeta(notification, hint);

            Intent clickIntent = extractPendingIntentTarget(notification.contentIntent);
            if (clickIntent != null && (TextUtils.isEmpty(hint.peerUid) || hint.chatType == ReplyProtocol.NT_CHAT_UNKNOWN)) {
                PeerCache.populateHintFromClickIntent(clickIntent, hint);
            }

            boolean rotateOfflineId = !alreadyEnhancedByQq && allowOfflineIdRotation;
            int sysFreshId = id;
            if (rotateOfflineId) {
                int step = (SYS_ROTATING_SEQ.incrementAndGet() & 0x7FFFFFFF) % SYS_ROTATING_ID_SPAN;
                sysFreshId = SYS_ROTATING_ID_BASE + step + 1;
                hint.notifTag = null;
                hint.notifId = sysFreshId;
            }

            boolean enhanced = NotificationEnhancer.attachDirectReplyActions(
                    userScopedSysCtx, pkg, staticReceiver, notification, hint
            );
            if (enhanced) {
                if (!alreadyEnhancedByQq) {
                    OFFLINE_ENHANCED_COUNT.incrementAndGet();
                    sLastTrace = "离线注入成功@" + stageName;
                    if (rotateOfflineId) {
                        scheduleOfflineSupersededCleanup(userScopedSysCtx, pkg, hint, sysFreshId);
                    }
                } else if (OFFLINE_ENHANCED_COUNT.get() == 0) {
                    sLastTrace = "进程内通知复核@" + stageName;
                }
            } else if (OFFLINE_ENHANCED_COUNT.get() == 0) {
                sLastTrace = "隐私遮罩跳过@" + stageName;
            }
            return (enhanced && rotateOfflineId) ? sysFreshId : id;
        } catch (Throwable t) {
            sLastTrace = "异常:" + t.getClass().getSimpleName() + "@" + stageName;
            HookCompat.log(TAG + "enhanceQqNotificationInSystem error@" + stageName + ": " + t.getMessage(), t);
            return id;
        } finally {
            Binder.restoreCallingIdentity(callingIdent);
        }
    }

    private static String buildOfflineConvSlotKey(int userId, String pkg, ReplyProtocol.RouteHint hint) {
        if (hint == null || TextUtils.isEmpty(pkg)) return "";
        if (!TextUtils.isEmpty(hint.peerUid)) {
            return userId + "|" + pkg + "|uid:" + hint.peerUid.trim();
        }
        if (!TextUtils.isEmpty(hint.peerUin) && !"0".equals(hint.peerUin.trim())) {
            return userId + "|" + pkg + "|uin:" + hint.chatType + ":" + hint.peerUin.trim();
        }
        String normTitle = PeerCache.normalizeTitle(hint.title);
        if (TextUtils.isEmpty(normTitle) || NotificationEnhancer.isGenericAppTitle(normTitle)) {
            return "";
        }
        String groupBase = PeerCache.extractGroupBaseCandidate(normTitle);
        String keyTitle = !TextUtils.isEmpty(groupBase) ? groupBase : normTitle;
        return userId + "|" + pkg + "|title:" + keyTitle;
    }

    private static Context obtainHostPackageContext(Context userScopedSysCtx, String pkg, int userId) {
        if (userScopedSysCtx == null || TextUtils.isEmpty(pkg)) return null;
        String cacheKey = userId + "#" + pkg;
        Context cached = HOST_PKG_CTX_CACHE.get(cacheKey);
        if (cached != null) return cached;
        final long ident = Binder.clearCallingIdentity();
        try {
            Context created = userScopedSysCtx.createPackageContext(pkg, 0);
            if (created != null && HOST_PKG_CTX_CACHE.size() < 16) {
                HOST_PKG_CTX_CACHE.put(cacheKey, created);
            }
            return created;
        } catch (Throwable ignored) {
            return null;
        } finally {
            Binder.restoreCallingIdentity(ident);
        }
    }

    private static void cancelOfflineIdsAsHost(Context userScopedSysCtx, String pkg, int userId, List<Integer> ids, int keepId) {
        if (userScopedSysCtx == null || ids == null || ids.isEmpty()) return;
        final long ident = Binder.clearCallingIdentity();
        try {
            Context hostCtx = obtainHostPackageContext(userScopedSysCtx, pkg, userId);
            if (hostCtx == null) return;
            NotificationManager nm = (NotificationManager) hostCtx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            Set<Integer> spinningIds = null;
            try {
                StatusBarNotification[] active = nm.getActiveNotifications();
                if (active != null) {
                    for (StatusBarNotification sbn : active) {
                        if (sbn != null && sbn.getTag() == null
                                && isRemoteInputSpinnerRebuild(sbn.getNotification(), sbn.getId())) {
                            if (spinningIds == null) spinningIds = new HashSet<>();
                            spinningIds.add(sbn.getId());
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
            for (Integer oldId : ids) {
                if (oldId != null && oldId != keepId
                        && (spinningIds == null || !spinningIds.contains(oldId))) {
                    try {
                        nm.cancel(null, oldId);
                    } catch (Throwable ignored) {
                    }
                }
            }
        } catch (Throwable ignored) {
        } finally {
            Binder.restoreCallingIdentity(ident);
        }
    }

    private static void scheduleOfflineSupersededCleanup(final Context userScopedSysCtx,
                                                         final String pkg,
                                                         ReplyProtocol.RouteHint hint,
                                                         final int freshId) {
        final int userId = ReceiverResolver.getContextUserId(userScopedSysCtx);
        String slotKey = buildOfflineConvSlotKey(userId, pkg, hint);
        if (TextUtils.isEmpty(slotKey)) return;

        final List<Integer> toCancel;
        synchronized (OFFLINE_CONV_LOCK) {
            List<Integer> prev = OFFLINE_ACTIVE_IDS_BY_CONV.get(slotKey);
            if (prev != null && !prev.isEmpty()) {
                toCancel = new ArrayList<>(prev);
                prev.clear();
                prev.add(freshId);
            } else {
                toCancel = null;
                List<Integer> list = new ArrayList<>(2);
                list.add(freshId);
                OFFLINE_ACTIVE_IDS_BY_CONV.put(slotKey, list);
            }
        }
        if (toCancel != null && !toCancel.isEmpty()) {
            postSysAsyncDelayed(new Runnable() {
                @Override
                public void run() {
                    cancelOfflineIdsAsHost(userScopedSysCtx, pkg, userId, toCancel, freshId);
                }
            }, OFFLINE_HANDOVER_CANCEL_DELAY_MS);
        }
    }

    private static void scheduleClearTrackedOfflineSiblings(final String hostPkg,
                                                            final int targetUserId,
                                                            Intent reqIntent) {
        if (reqIntent == null || TextUtils.isEmpty(hostPkg)) return;
        final int tappedId = reqIntent.getIntExtra(ReplyProtocol.EXTRA_NOTIF_ID, 0);
        ReplyProtocol.RouteHint hint = new ReplyProtocol.RouteHint();
        hint.chatType = reqIntent.getIntExtra(ReplyProtocol.EXTRA_CHAT_TYPE, ReplyProtocol.NT_CHAT_UNKNOWN);
        hint.peerUid = reqIntent.getStringExtra(ReplyProtocol.EXTRA_PEER_UID);
        hint.peerUin = reqIntent.getStringExtra(ReplyProtocol.EXTRA_PEER_UIN);
        hint.title = reqIntent.getStringExtra(ReplyProtocol.EXTRA_TITLE);
        String slotKey = buildOfflineConvSlotKey(targetUserId, hostPkg, hint);
        if (TextUtils.isEmpty(slotKey)) return;

        final List<Integer> siblings;
        synchronized (OFFLINE_CONV_LOCK) {
            List<Integer> tracked = OFFLINE_ACTIVE_IDS_BY_CONV.remove(slotKey);
            siblings = (tracked != null && !tracked.isEmpty()) ? new ArrayList<>(tracked) : null;
        }
        if (siblings != null && !siblings.isEmpty()) {
            postSysAsync(new Runnable() {
                @Override
                public void run() {
                    Context baseCtx = obtainSystemContext(null);
                    Context userCtx = resolveContextForUser(baseCtx, targetUserId, 0);
                    cancelOfflineIdsAsHost(userCtx, hostPkg, targetUserId, siblings, tappedId);
                }
            });
        }
    }

    private static boolean isVivoPushPackage(String pkg) {
        return "com.vivo.pushservice".equals(pkg)
                || "com.vivo.vms".equals(pkg)
                || "com.vivo.abe".equals(pkg);
    }

    /**
     * Fast O(1) filter so 99.9% of notifications from unrelated apps (WeChat, SystemUI, browsers,
     * media players, downloads) exit enqueueHooker in nanoseconds without scanning Bundles or PendingIntents.
     */
    private static boolean isPotentialPushDelegatorPackage(String pkg) {
        if (pkg == null || pkg.isEmpty()) return true;
        if ("android".equals(pkg) || isVivoPushPackage(pkg)) return true;
        if ("com.heytap.mcs".equals(pkg)
                || "com.coloros.mcs".equals(pkg)
                || "com.oplus.mcs".equals(pkg)
                || "com.xiaomi.xmsf".equals(pkg)
                || "com.huawei.android.pushagent".equals(pkg)
                || "com.hihonor.push".equals(pkg)
                || "com.meizu.cloud".equals(pkg)
                || "com.google.android.gms".equals(pkg)) {
            return true;
        }
        return pkg.contains("push") || pkg.contains("Push") || pkg.contains("mcs") || pkg.contains("xmsf");
    }

    private static boolean isOpaqueVendorOverrideTag(String tag) {
        if (TextUtils.isEmpty(tag)) return false;
        return tag.startsWith("p#")
                || tag.startsWith("notification://")
                || tag.contains("com.tencent.mobileqq")
                || tag.contains("com.tencent.tim");
    }

    private static String detectDelegatedQqPackage(List<Object> args, int notifIdx, Notification notification) {
        for (int i = 1; i < Math.min(notifIdx, args.size()); i++) {
            if (i == notifIdx - 2) continue;
            Object item = args.get(i);
            if (item instanceof String && ReplyProtocol.isTargetQqPackage((String) item)) {
                return (String) item;
            }
        }
        if (notification != null) {
            String fromBundle = scanBundleForTargetQqPkg(notification.extras, 0);
            if (fromBundle != null) {
                return fromBundle;
            }
            if (notification.contentIntent != null) {
                final long ident = Binder.clearCallingIdentity();
                try {
                    try {
                        String creator = notification.contentIntent.getCreatorPackage();
                        if (ReplyProtocol.isTargetQqPackage(creator)) {
                            return creator;
                        }
                    } catch (Throwable ignored) {
                    }
                    Intent ci = extractPendingIntentTarget(notification.contentIntent);
                    String fromIntent = scanIntentForTargetQqPkg(ci, 0);
                    if (fromIntent != null) {
                        return fromIntent;
                    }
                } finally {
                    Binder.restoreCallingIdentity(ident);
                }
            }
        }
        return null;
    }

    private static String scanIntentForTargetQqPkg(Intent intent, int depth) {
        if (intent == null || depth > 2) return null;
        if (ReplyProtocol.isTargetQqPackage(intent.getPackage())) {
            return intent.getPackage();
        }
        if (intent.getComponent() != null
                && ReplyProtocol.isTargetQqPackage(intent.getComponent().getPackageName())) {
            return intent.getComponent().getPackageName();
        }
        Uri data = intent.getData();
        if (data != null) {
            String u = data.toString();
            if (u.contains(ReplyProtocol.PKG_QQ)) return ReplyProtocol.PKG_QQ;
            if (u.contains(ReplyProtocol.PKG_TIM)) return ReplyProtocol.PKG_TIM;
        }
        try {
            return scanBundleForTargetQqPkg(intent.getExtras(), depth + 1);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String scanBundleForTargetQqPkg(Bundle b, int depth) {
        if (b == null || depth > 2) return null;
        try {
            for (String k : b.keySet()) {
                if (k == null || k.startsWith("android.text") || k.startsWith("android.title")
                        || k.startsWith("android.bigText") || k.startsWith("android.messages")) {
                    continue;
                }
                Object v = b.get(k);
                if (v == null) continue;
                if (v instanceof String) {
                    String s = ((String) v).trim();
                    if (ReplyProtocol.isTargetQqPackage(s)) {
                        return s;
                    }
                    if (s.contains(ReplyProtocol.PKG_QQ)) {
                        return ReplyProtocol.PKG_QQ;
                    }
                    if (s.contains(ReplyProtocol.PKG_TIM)) {
                        return ReplyProtocol.PKG_TIM;
                    }
                } else if (v instanceof ApplicationInfo) {
                    String aiPkg = ((ApplicationInfo) v).packageName;
                    if (ReplyProtocol.isTargetQqPackage(aiPkg)) {
                        return aiPkg;
                    }
                } else if (v instanceof Intent) {
                    String hit = scanIntentForTargetQqPkg((Intent) v, depth + 1);
                    if (hit != null) return hit;
                } else if (v instanceof Bundle) {
                    String hit = scanBundleForTargetQqPkg((Bundle) v, depth + 1);
                    if (hit != null) return hit;
                } else if (v instanceof Parcelable[]) {
                    for (Parcelable p : (Parcelable[]) v) {
                        if (p instanceof Intent) {
                            String hit = scanIntentForTargetQqPkg((Intent) p, depth + 1);
                            if (hit != null) return hit;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static boolean isPlausibleLinuxAppOrSysUid(int uid) {
        if (uid == Process.SYSTEM_UID) return true;
        if (uid < 1000 || uid > 99_999_999) return false;
        int appId = uid % PER_USER_RANGE;
        return appId >= 1000 && appId <= 99999;
    }

    private static int resolveTargetUserFromArgs(List<Object> args, int notifIdx, int callingUid) {
        for (int k = notifIdx + 1; k < Math.min(args.size(), notifIdx + 4); k++) {
            Object item = args.get(k);
            if (item instanceof Integer) {
                int candUser = (Integer) item;
                if (candUser >= 0 && candUser <= 9999) {
                    return candUser;
                }
                if (candUser == -2 || candUser == -1) {
                    return queryCurrentForegroundUser();
                }
            }
        }
        if (isPlausibleLinuxAppOrSysUid(callingUid)) {
            return callingUid / PER_USER_RANGE;
        }
        return 0;
    }

    private static int extractUserIdFromSbn(StatusBarNotification sbn) {
        if (sbn == null) return 0;
        try {
            int uidFromMethod = sbn.getUserId();
            if (uidFromMethod >= 0 && uidFromMethod <= 9999) {
                return uidFromMethod;
            }
        } catch (Throwable ignored) {
        }
        try {
            UserHandle uh = sbn.getUser();
            if (uh != null) {
                Method getId = UserHandle.class.getMethod("getIdentifier");
                Object res = getId.invoke(uh);
                if (res instanceof Integer) {
                    int id = (Integer) res;
                    if (id >= 0 && id <= 9999) return id;
                }
            }
        } catch (Throwable ignored) {
        }
        int rawUid = sbn.getUid();
        if (isPlausibleLinuxAppOrSysUid(rawUid)) {
            return rawUid / PER_USER_RANGE;
        }
        return 0;
    }

    private static int queryCurrentForegroundUser() {
        final long ident = Binder.clearCallingIdentity();
        try {
            Class<?> amCls = Class.forName("android.app.ActivityManager");
            Method m = amCls.getMethod("getCurrentUser");
            Object res = m.invoke(null);
            if (res instanceof Integer) {
                int u = (Integer) res;
                if (u >= 0 && u <= 9999) return u;
            }
        } catch (Throwable ignored) {
        } finally {
            Binder.restoreCallingIdentity(ident);
        }
        return 0;
    }

    private static void installOneShotColdReplyWakeupHook(final ClassLoader sysClassLoader) {
        try {
            Class<?> pirCls = HookCompat.findClassIfExists(
                    "com.android.server.am.PendingIntentRecord",
                    sysClassLoader
            );
            if (pirCls == null) return;

            HookCompat.deoptimizeAllMethods(pirCls, "sendInner");
            HookCompat.hookAllMethodsBefore(pirCls, "sendInner", new HookCompat.BeforeObserver() {
                @Override
                public void onBefore(XposedInterface.Chain chain) {
                    if (Boolean.TRUE.equals(IN_SEND_INNER_GUARD.get())) return;
                    Object pir = chain.getThisObject();
                    if (pir == null) return;
                    Object keyObj = HookCompat.getObjectField(pir, "key");
                    if (keyObj == null) return;
                    Object reqObj = HookCompat.getObjectField(keyObj, "requestIntent");
                    if (!(reqObj instanceof Intent)) return;

                    Intent reqIntent = (Intent) reqObj;
                    String action = reqIntent.getAction();
                    if (action == null || !action.startsWith(ReplyProtocol.ACTION_DIRECT_DISPATCH)) {
                        return;
                    }

                    String hostPkg = reqIntent.getPackage();
                    if (TextUtils.isEmpty(hostPkg) && reqIntent.getComponent() != null) {
                        hostPkg = reqIntent.getComponent().getPackageName();
                    }
                    if (!ReplyProtocol.isTargetQqPackage(hostPkg)) {
                        return;
                    }

                    int targetUserId = reqIntent.getIntExtra(ReplyProtocol.EXTRA_TARGET_USER_ID, 0);
                    if (targetUserId < 0 || targetUserId > 9999) {
                        targetUserId = 0;
                    }

                    Object uidObj = HookCompat.getObjectField(pir, "uid");
                    int creatorUid = (uidObj instanceof Integer) ? (Integer) uidObj : -1;
                    Object creatorPkgObj = HookCompat.getObjectField(keyObj, "packageName");
                    String creatorPkg = (creatorPkgObj instanceof String) ? (String) creatorPkgObj : "";

                    boolean trustedSystemCreator = (creatorUid == Process.SYSTEM_UID)
                            || ReplyProtocol.PKG_ANDROID.equals(creatorPkg);
                    boolean trustedSelfHostCreator = creatorUid > 0
                            && (creatorUid / PER_USER_RANGE) == targetUserId
                            && hostPkg.equals(creatorPkg);
                    if (!trustedSystemCreator && !trustedSelfHostCreator) {
                        return;
                    }

                    final String finalHostPkg = hostPkg;
                    final int finalTargetUserId = targetUserId;
                    final ComponentName finalComponent = reqIntent.getComponent();
                    IN_SEND_INNER_GUARD.set(Boolean.TRUE);
                    try {
                        scheduleClearTrackedOfflineSiblings(finalHostPkg, finalTargetUserId, reqIntent);
                        if (holdsPendingIntentLock(pir) || isHoldingNotificationLock(null)) {
                            postSysAsync(new Runnable() {
                                @Override
                                public void run() {
                                    prepareColdTargetForUserReply(
                                            sysClassLoader,
                                            finalHostPkg,
                                            finalComponent,
                                            finalTargetUserId
                                    );
                                }
                            });
                        } else {
                            prepareColdTargetForUserReply(
                                    sysClassLoader,
                                    finalHostPkg,
                                    finalComponent,
                                    finalTargetUserId
                            );
                        }
                    } finally {
                        IN_SEND_INNER_GUARD.remove();
                    }
                }
            });
        } catch (Throwable t) {
            HookCompat.log(TAG + "Cold-reply wakeup hook init skipped: " + t.getMessage());
        }
    }

    private static void prepareColdTargetForUserReply(ClassLoader sysClassLoader,
                                                      String hostPkg,
                                                      ComponentName targetReceiver,
                                                      int targetUserId) {
        final long ident = Binder.clearCallingIdentity();
        try {
            Context baseCtx = obtainSystemContext(null);
            if (!isUserStorageUnlocked(baseCtx, targetUserId)) {
                // Before first lockscreen unlock after reboot (Direct Boot / FBE CE encrypted),
                // QQ credentials & SQLite cannot be decrypted; avoid pointless cold service launch.
                return;
            }
            Context userCtx = resolveContextForUser(baseCtx, targetUserId, 0);
            ApplicationInfo appInfo = resolveApplicationInfo(userCtx, sysClassLoader, hostPkg, targetUserId);
            if (appInfo != null && appInfo.uid > Process.SYSTEM_UID) {
                recordVerifiedTargetUid(appInfo.uid, hostPkg);
            }

            if (IS_VIVO_OR_IQOO && appInfo != null && appInfo.uid > 0) {
                unfreezeVivoTargetIfNeeded(sysClassLoader, hostPkg, appInfo.uid);
            }

            boolean[] alivePair = queryMainAndMsfRunningState(baseCtx, hostPkg, targetUserId);
            boolean mainAlive = alivePair[0];
            boolean msfAlive = alivePair[1];

            // Fast warm path: both main QQ and :MSF are already running -> 0 bindService / 0 startProcess overhead!
            if (mainAlive && msfAlive) {
                grantNotificationReplyTempAllowlist(sysClassLoader, hostPkg, targetUserId, WARM_ALLOWLIST_DURATION_MS);
                return;
            }

            COLD_WAKE_COUNT.incrementAndGet();
            clearPackageStoppedState(sysClassLoader, hostPkg, targetUserId);
            grantNotificationReplyTempAllowlist(sysClassLoader, hostPkg, targetUserId, COLD_ALLOWLIST_DURATION_MS);

            // Low-priority (BIND_WAIVE_PRIORITY) system-privileged temporary bind for missing processes:
            // bypasses zero-launch post-reboot autostart & Android 12-16 :MSF associated-start restrictions
            // without elevating QQ's OOM priority, and auto-unbinds the instant reply finishes!
            final Context holdUserCtx = userCtx;
            final String holdHostPkg = hostPkg;
            final int holdUserId = targetUserId;
            final boolean needMainHold = !mainAlive;
            final boolean needMsfHold = !msfAlive;
            postSysAsync(new Runnable() {
                @Override
                public void run() {
                    acquireLowPriorityColdHolds(holdUserCtx, holdHostPkg, holdUserId, needMainHold, needMsfHold);
                }
            });

            if (!mainAlive && appInfo != null) {
                ComponentName hostingCn = targetReceiver;
                if (hostingCn == null && userCtx != null) {
                    hostingCn = ReceiverResolver.pickPrimaryReceiver(userCtx, hostPkg);
                }
                if (hostingCn != null) {
                    prewarmProcessViaAmInternal(sysClassLoader, hostPkg, appInfo, hostingCn);
                }
            }
        } catch (Throwable ignored) {
        } finally {
            Binder.restoreCallingIdentity(ident);
        }
    }

    private static boolean isUserStorageUnlocked(Context baseCtx, int userId) {
        if (baseCtx == null || Build.VERSION.SDK_INT < 24) return true;
        try {
            UserManager um = (UserManager) baseCtx.getSystemService(Context.USER_SERVICE);
            if (um == null) return true;
            try {
                Method m = UserManager.class.getMethod("isUserUnlocked", int.class);
                Object res = m.invoke(um, userId);
                if (res instanceof Boolean) {
                    return (Boolean) res;
                }
            } catch (NoSuchMethodException ignored) {
            }
            if (userId == 0) {
                return um.isUserUnlocked();
            }
        } catch (Throwable ignored) {
        }
        return true;
    }

    private static boolean[] queryMainAndMsfRunningState(Context baseCtx, String hostPkg, int targetUserId) {
        boolean mainAlive = false;
        boolean msfAlive = false;
        if (baseCtx != null && !TextUtils.isEmpty(hostPkg)) {
            try {
                ActivityManager am = (ActivityManager) baseCtx.getSystemService(Context.ACTIVITY_SERVICE);
                if (am != null) {
                    List<ActivityManager.RunningAppProcessInfo> procs = am.getRunningAppProcesses();
                    if (procs != null) {
                        String msfProc = hostPkg + ":MSF";
                        for (ActivityManager.RunningAppProcessInfo p : procs) {
                            if (p == null || (p.uid / PER_USER_RANGE) != targetUserId || p.processName == null) {
                                continue;
                            }
                            if (hostPkg.equals(p.processName)) {
                                mainAlive = true;
                            } else if (msfProc.equalsIgnoreCase(p.processName)) {
                                msfAlive = true;
                            }
                            if (mainAlive && msfAlive) {
                                break;
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return new boolean[]{mainAlive, msfAlive};
    }

    private static void releaseColdProcessHoldsForUser(int userId) {
        List<ColdServiceHold> holds = ACTIVE_COLD_HOLDS.remove(userId);
        if (holds != null) {
            for (ColdServiceHold h : holds) {
                if (h != null) {
                    h.releaseNow();
                }
            }
        }
    }

    private static void acquireLowPriorityColdHolds(Context userCtx,
                                                    String hostPkg,
                                                    final int targetUserId,
                                                    boolean bindMain,
                                                    boolean bindMsf) {
        if (userCtx == null || (!bindMain && !bindMsf)) return;
        final long ident = Binder.clearCallingIdentity();
        try {
            releaseColdProcessHoldsForUser(targetUserId);

            final List<ColdServiceHold> created = new ArrayList<>(2);
            int bindFlags = Context.BIND_AUTO_CREATE | Context.BIND_WAIVE_PRIORITY;

            if (bindMsf) {
                ComponentName msfCn = pickMsfServiceComponent(userCtx, hostPkg);
                if (msfCn != null) {
                    ColdServiceHold msfHold = bindSingleColdService(userCtx, msfCn, bindFlags);
                    if (msfHold != null) {
                        created.add(msfHold);
                    }
                }
            }
            if (bindMain) {
                ComponentName mainSvcCn = pickLightweightMainServiceComponent(userCtx, hostPkg);
                if (mainSvcCn != null) {
                    ColdServiceHold mainHold = bindSingleColdService(userCtx, mainSvcCn, bindFlags);
                    if (mainHold != null) {
                        created.add(mainHold);
                    }
                }
            }

            if (!created.isEmpty()) {
                ACTIVE_COLD_HOLDS.put(targetUserId, created);
                postSysAsyncDelayed(new Runnable() {
                    @Override
                    public void run() {
                        List<ColdServiceHold> cur = ACTIVE_COLD_HOLDS.get(targetUserId);
                        if (cur == created) {
                            ACTIVE_COLD_HOLDS.remove(targetUserId, created);
                        }
                        for (ColdServiceHold h : created) {
                            if (h != null) {
                                h.releaseNow();
                            }
                        }
                    }
                }, MAX_COLD_BIND_HOLD_MS);
            }
        } finally {
            Binder.restoreCallingIdentity(ident);
        }
    }

    private static ColdServiceHold bindSingleColdService(Context userCtx, ComponentName cn, int flags) {
        try {
            Intent intent = new Intent();
            intent.setComponent(cn);
            intent.setPackage(cn.getPackageName());
            ServiceConnection conn = new ServiceConnection() {
                @Override public void onServiceConnected(ComponentName name, IBinder service) {}
                @Override public void onServiceDisconnected(ComponentName name) {}
                @Override public void onNullBinding(ComponentName name) {}
            };
            ColdServiceHold hold = new ColdServiceHold(userCtx, conn);
            boolean accepted = userCtx.bindService(intent, conn, flags);
            if (!accepted) {
                hold.releaseNow();
                return null;
            }
            return hold;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static ComponentName pickMsfServiceComponent(Context userCtx, String hostPkg) {
        String key = hostPkg + "#" + ReceiverResolver.getContextUserId(userCtx);
        ComponentName cached = MSF_SVC_CACHE.get(key);
        if (cached != null) return cached;
        try {
            PackageManager pm = userCtx.getPackageManager();
            int flags = PackageManager.GET_SERVICES
                    | PackageManager.MATCH_DIRECT_BOOT_AWARE
                    | PackageManager.MATCH_DIRECT_BOOT_UNAWARE;
            PackageInfo pi = pm.getPackageInfo(hostPkg, flags);
            if (pi != null && pi.services != null) {
                ComponentName fallbackMsf = null;
                for (ServiceInfo si : pi.services) {
                    if (si == null || !si.enabled || TextUtils.isEmpty(si.name)) continue;
                    if ("com.tencent.mobileqq.msf.service.MsfService".equals(si.name)) {
                        ComponentName exact = new ComponentName(hostPkg, si.name);
                        MSF_SVC_CACHE.put(key, exact);
                        return exact;
                    }
                    if (si.processName != null && si.processName.toLowerCase().endsWith(":msf") && fallbackMsf == null) {
                        fallbackMsf = new ComponentName(hostPkg, si.name);
                    }
                }
                if (fallbackMsf != null) {
                    MSF_SVC_CACHE.put(key, fallbackMsf);
                    return fallbackMsf;
                }
            }
        } catch (Throwable ignored) {
        }
        return new ComponentName(hostPkg, "com.tencent.mobileqq.msf.service.MsfService");
    }

    private static ComponentName pickLightweightMainServiceComponent(Context userCtx, String hostPkg) {
        String key = hostPkg + "#" + ReceiverResolver.getContextUserId(userCtx);
        ComponentName cached = MAIN_SVC_CACHE.get(key);
        if (cached != null) return cached;
        try {
            PackageManager pm = userCtx.getPackageManager();
            int flags = PackageManager.GET_SERVICES
                    | PackageManager.MATCH_DIRECT_BOOT_AWARE
                    | PackageManager.MATCH_DIRECT_BOOT_UNAWARE;
            PackageInfo pi = pm.getPackageInfo(hostPkg, flags);
            if (pi == null || pi.services == null) return null;

            ServiceInfo best = null;
            int bestScore = Integer.MIN_VALUE;
            for (ServiceInfo si : pi.services) {
                if (si == null || !si.enabled || TextUtils.isEmpty(si.name)) continue;
                String proc = TextUtils.isEmpty(si.processName) ? hostPkg : si.processName;
                if (!hostPkg.equals(proc)) continue;
                String ln = si.name.toLowerCase();
                if (ln.contains("av") || ln.contains("video") || ln.contains("camera")
                        || ln.contains("qzone") || ln.contains("download") || ln.contains("patch")
                        || ln.contains("job") || ln.contains("chooser") || ln.contains("accessibility")) {
                    continue;
                }
                try {
                    int st = pm.getComponentEnabledSetting(new ComponentName(hostPkg, si.name));
                    if (st == PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                            || st == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER) {
                        continue;
                    }
                } catch (Throwable ignored) {
                }
                int score = 0;
                if (TextUtils.isEmpty(si.permission)) score += 100;
                if (si.exported) score += 40;
                if (ln.contains("coreservice") || ln.contains("kernel") || ln.contains("mqq")
                        || ln.contains("notification") || ln.contains("common")) {
                    score += 30;
                }
                if (score > bestScore) {
                    bestScore = score;
                    best = si;
                }
            }
            if (best != null) {
                ComponentName cn = new ComponentName(hostPkg, best.name);
                MAIN_SVC_CACHE.put(key, cn);
                return cn;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static void clearPackageStoppedState(ClassLoader sysCl, String hostPkg, int userId) {
        try {
            Class<?> appGlobals = HookCompat.findClassIfExists("android.app.AppGlobals", sysCl);
            if (appGlobals == null) return;
            Object iPm = appGlobals.getMethod("getPackageManager").invoke(null);
            if (iPm == null) return;
            for (Method m : iPm.getClass().getMethods()) {
                if ("setPackageStoppedState".equals(m.getName()) && m.getParameterCount() == 3) {
                    Class<?>[] pts = m.getParameterTypes();
                    if (pts[0] == String.class && pts[1] == boolean.class && pts[2] == int.class) {
                        m.invoke(iPm, hostPkg, false, userId);
                        return;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static ApplicationInfo resolveApplicationInfo(Context userCtx,
                                                          ClassLoader sysCl,
                                                          String hostPkg,
                                                          int userId) {
        if (userCtx != null) {
            try {
                PackageManager pm = userCtx.getPackageManager();
                if (pm != null) {
                    int flags = PackageManager.MATCH_DIRECT_BOOT_AWARE | PackageManager.MATCH_DIRECT_BOOT_UNAWARE;
                    ApplicationInfo ai = pm.getApplicationInfo(hostPkg, flags);
                    if (ai != null && (ai.uid / PER_USER_RANGE) == userId) {
                        return ai;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        try {
            Class<?> appGlobals = HookCompat.findClassIfExists("android.app.AppGlobals", sysCl);
            if (appGlobals == null) return null;
            Object iPm = appGlobals.getMethod("getPackageManager").invoke(null);
            if (iPm == null) return null;
            for (Method m : iPm.getClass().getMethods()) {
                if ("getApplicationInfo".equals(m.getName()) && m.getParameterCount() == 3) {
                    Class<?>[] pts = m.getParameterTypes();
                    if (pts[0] == String.class && pts[2] == int.class) {
                        Object res = (pts[1] == long.class)
                                ? m.invoke(iPm, hostPkg, 0L, userId)
                                : m.invoke(iPm, hostPkg, 0, userId);
                        if (res instanceof ApplicationInfo) {
                            return (ApplicationInfo) res;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static void grantNotificationReplyTempAllowlist(ClassLoader sysCl,
                                                            String hostPkg,
                                                            int userId,
                                                            long durationMs) {
        try {
            Object idleSvc = sCachedDeviceIdleInternal;
            if (idleSvc == null) {
                Class<?> localServices = HookCompat.findClassIfExists("com.android.server.LocalServices", sysCl);
                Class<?> deviceIdleInternal = HookCompat.findClassIfExists("com.android.server.DeviceIdleInternal", sysCl);
                if (localServices == null || deviceIdleInternal == null) return;
                idleSvc = localServices.getMethod("getService", Class.class).invoke(null, deviceIdleInternal);
                if (idleSvc == null) return;
                sCachedDeviceIdleInternal = idleSvc;
            }

            for (Method m : idleSvc.getClass().getMethods()) {
                if (!"addPowerSaveTempWhitelistApp".equals(m.getName())) continue;
                Class<?>[] pts = m.getParameterTypes();
                if (pts.length == 7
                        && pts[0] == int.class
                        && pts[1] == String.class
                        && pts[2] == long.class
                        && pts[3] == int.class
                        && pts[4] == boolean.class
                        && pts[5] == int.class
                        && pts[6] == String.class) {
                    m.invoke(idleSvc, Process.SYSTEM_UID, hostPkg, durationMs,
                            userId, true, REASON_NOTIFICATION_SERVICE, "NachtZero-DirectReply");
                    return;
                }
                if (pts.length == 5
                        && pts[0] == int.class
                        && pts[1] == String.class
                        && pts[2] == long.class
                        && pts[3] == int.class
                        && pts[4] == String.class) {
                    m.invoke(idleSvc, Process.SYSTEM_UID, hostPkg, durationMs,
                            userId, "NachtZero-DirectReply");
                    return;
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static void unfreezeVivoTargetIfNeeded(ClassLoader sysCl, String hostPkg, int appUid) {
        for (String clsName : new String[]{
                "com.android.server.am.FrozenInjectorImpl",
                "com.vivo.services.freezer.FreezeResourceManager"
        }) {
            try {
                Class<?> frozenCls = HookCompat.findClassIfExists(clsName, sysCl);
                if (frozenCls == null) continue;
                Object inst = null;
                try {
                    inst = frozenCls.getMethod("getInstance").invoke(null);
                } catch (Throwable ignored) {
                }
                if (inst == null) continue;

                for (Method m : inst.getClass().getMethods()) {
                    String mn = m.getName().toLowerCase();
                    if (!mn.contains("unfreeze") && !mn.contains("thaw")) continue;
                    Class<?>[] pts = m.getParameterTypes();
                    if (pts.length == 1 && pts[0] == int.class) {
                        m.invoke(inst, appUid);
                        break;
                    }
                    if (pts.length == 2 && pts[0] == int.class && pts[1] == String.class) {
                        m.invoke(inst, appUid, "notification");
                        break;
                    }
                    if (pts.length == 2 && pts[0] == String.class && pts[1] == int.class) {
                        m.invoke(inst, hostPkg, appUid);
                        break;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private static void prewarmProcessViaAmInternal(ClassLoader sysCl,
                                                    String hostPkg,
                                                    ApplicationInfo appInfo,
                                                    ComponentName hostingCn) {
        try {
            Object amInternal = sCachedAmInternal;
            if (amInternal == null) {
                Class<?> localServices = HookCompat.findClassIfExists("com.android.server.LocalServices", sysCl);
                Class<?> amInternalCls = HookCompat.findClassIfExists("android.app.ActivityManagerInternal", sysCl);
                if (localServices == null || amInternalCls == null) return;
                amInternal = localServices.getMethod("getService", Class.class).invoke(null, amInternalCls);
                if (amInternal == null) return;
                sCachedAmInternal = amInternal;
            }

            for (Method m : amInternal.getClass().getMethods()) {
                if (!"startProcess".equals(m.getName())) continue;
                Class<?>[] pts = m.getParameterTypes();
                if (pts.length >= 6 && pts.length <= 9
                        && pts[0] == String.class && pts[1] == ApplicationInfo.class) {
                    Object[] callArgs = new Object[pts.length];
                    callArgs[0] = hostPkg;
                    callArgs[1] = appInfo;
                    boolean supported = true;
                    for (int i = 2; i < pts.length; i++) {
                        if (pts[i] == boolean.class) {
                            callArgs[i] = Boolean.FALSE;
                        } else if (pts[i] == String.class) {
                            callArgs[i] = "notification";
                        } else if (pts[i] == ComponentName.class) {
                            callArgs[i] = hostingCn;
                        } else if (pts[i] == int.class) {
                            callArgs[i] = 0;
                        } else {
                            supported = false;
                            break;
                        }
                    }
                    if (supported) {
                        m.invoke(amInternal, callArgs);
                        return;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static Context resolveContextForUser(Context baseSysCtx, int targetUserId, int callingUid) {
        if (baseSysCtx == null || targetUserId <= 0) {
            return baseSysCtx;
        }
        Context cachedUserCtx = USER_CTX_CACHE.get(targetUserId);
        if (cachedUserCtx != null) {
            return cachedUserCtx;
        }
        final long ident = Binder.clearCallingIdentity();
        try {
            UserHandle uh = null;
            try {
                Method ofMethod = UserHandle.class.getMethod("of", int.class);
                Object res = ofMethod.invoke(null, targetUserId);
                if (res instanceof UserHandle) {
                    uh = (UserHandle) res;
                }
            } catch (Throwable ignored) {
            }
            if (uh == null && isPlausibleLinuxAppOrSysUid(callingUid) && (callingUid / PER_USER_RANGE) == targetUserId) {
                uh = UserHandle.getUserHandleForUid(callingUid);
            }
            if (uh != null) {
                Method createAsUser = baseSysCtx.getClass().getMethod("createContextAsUser", UserHandle.class, int.class);
                Object scoped = createAsUser.invoke(baseSysCtx, uh, 0);
                if (scoped instanceof Context) {
                    Context scopedCtx = (Context) scoped;
                    if (ReceiverResolver.getContextUserId(scopedCtx) == targetUserId) {
                        if (USER_CTX_CACHE.size() < 16) {
                            USER_CTX_CACHE.put(targetUserId, scopedCtx);
                        }
                        return scopedCtx;
                    }
                }
            }
        } catch (Throwable ignored) {
        } finally {
            Binder.restoreCallingIdentity(ident);
        }
        return null;
    }

    private static Context obtainSystemContext(Object nmsOrStubOrListeners) {
        captureNmsLocks(nmsOrStubOrListeners);
        Context cached = sCachedSysContext;
        if (cached != null) return cached;

        Context resolved = extractContextFromObject(nmsOrStubOrListeners);
        if (resolved == null && nmsOrStubOrListeners != null) {
            Object outer = HookCompat.getObjectField(nmsOrStubOrListeners, "this$0");
            resolved = extractContextFromObject(outer);
        }
        if (resolved == null) {
            try {
                Class<?> atCls = Class.forName("android.app.ActivityThread");
                Object at = atCls.getMethod("currentActivityThread").invoke(null);
                if (at != null) {
                    Object sysCtx = atCls.getMethod("getSystemContext").invoke(at);
                    if (sysCtx instanceof Context) {
                        resolved = (Context) sysCtx;
                    }
                }
                if (resolved == null) {
                    Object app = atCls.getMethod("currentApplication").invoke(null);
                    if (app instanceof Context) {
                        resolved = (Context) app;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        if (resolved != null) {
            sCachedSysContext = resolved;
        }
        return resolved;
    }

    private static Context extractContextFromObject(Object obj) {
        if (obj == null) return null;
        try {
            Method getCtx = obj.getClass().getMethod("getContext");
            Object res = getCtx.invoke(obj);
            if (res instanceof Context) return (Context) res;
        } catch (Throwable ignored) {
        }
        try {
            Object f = HookCompat.getObjectField(obj, "mContext");
            if (f instanceof Context) return (Context) f;
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static Intent extractPendingIntentTarget(PendingIntent pi) {
        if (pi == null) return null;
        final long ident = Binder.clearCallingIdentity();
        try {
            try {
                Object target = HookCompat.getObjectField(pi, "mTarget");
                if (target != null) {
                    Object keyObj = HookCompat.getObjectField(target, "key");
                    if (keyObj != null) {
                        Object reqIntent = HookCompat.getObjectField(keyObj, "requestIntent");
                        if (reqIntent instanceof Intent) {
                            return (Intent) reqIntent;
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
            try {
                if (!sGetIntentResolved) {
                    sGetIntentResolved = true;
                    Method m = PendingIntent.class.getDeclaredMethod("getIntent");
                    m.setAccessible(true);
                    sPendingIntentGetIntent = m;
                }
                if (sPendingIntentGetIntent != null) {
                    Object res = sPendingIntentGetIntent.invoke(pi);
                    if (res instanceof Intent) {
                        return (Intent) res;
                    }
                }
            } catch (Throwable ignored) {
            }
        } finally {
            Binder.restoreCallingIdentity(ident);
        }
        return null;
    }

    private static boolean isAllowedAstraPublishUid(int uid) {
        if (uid <= Process.SYSTEM_UID || !isPlausibleLinuxAppOrSysUid(uid)) {
            return false;
        }
        String cached = VERIFIED_UID_PKG_CACHE.get(uid);
        if (cached != null) {
            return !cached.isEmpty();
        }
        if (isHoldingNotificationLock(null)) {
            return false;
        }
        return resolveVerifiedTargetPkgForUid(uid, true) != null;
    }

    /**
     * 仅为 QQ / TIM 放行星河岛 SDK 0.2.0 的 PUBLISH_ACTIVITY 投送权限校验，
     * 使 SystemUI 接受来自 QQ / TIM 进程的 IslandClient 会话注册，无需将 SystemUI 加入模块作用域。
     */
    private static void installAstraPublishPermissionHook(final ClassLoader sysClassLoader) {
        final XposedInterface.Hooker permHooker = new XposedInterface.Hooker() {
            @Override
            public Object intercept(XposedInterface.Chain chain) throws Throwable {
                List<Object> args = chain.getArgs();
                if (args == null || args.size() < 2) {
                    return chain.proceed();
                }
                Object a0 = args.get(0);
                Object a1 = args.get(1);
                if (ReplyProtocol.PERM_PUBLISH_ACTIVITY.equals(a0)) {
                    if (a1 instanceof String) {
                        if (ReplyProtocol.isTargetQqPackage((String) a1)) {
                            return PackageManager.PERMISSION_GRANTED;
                        }
                    } else if (a1 instanceof Integer) {
                        if (isAllowedAstraPublishUid((Integer) a1)) {
                            return PackageManager.PERMISSION_GRANTED;
                        }
                    }
                    return chain.proceed();
                }
                if (ReplyProtocol.PERM_PUBLISH_ACTIVITY.equals(a1) && (a0 instanceof Integer)) {
                    if (isAllowedAstraPublishUid((Integer) a0)) {
                        return PackageManager.PERMISSION_GRANTED;
                    }
                }
                return chain.proceed();
            }
        };

        String[] candidateClasses = {
                "com.android.server.pm.permission.PermissionManagerService",
                "com.android.server.pm.permission.PermissionManagerServiceImpl",
                "com.android.server.permission.access.AccessCheckingService",
                "com.android.server.pm.PackageManagerService",
                "com.android.server.pm.IPackageManagerBase"
        };
        for (String clsName : candidateClasses) {
            try {
                Class<?> cls = HookCompat.findClassIfExists(clsName, sysClassLoader);
                if (cls != null) {
                    HookCompat.hookAllMethodsIntercept(cls, "checkPermission", permHooker);
                    HookCompat.hookAllMethodsIntercept(cls, "checkUidPermission", permHooker);
                }
            } catch (Throwable ignored) {
            }
        }

        for (String svcName : new String[]{"permissionmgr", "package"}) {
            try {
                IBinder binder = checkServiceNonBlocking(svcName);
                if (binder != null && !binder.getClass().getName().contains("BinderProxy")) {
                    HookCompat.hookAllMethodsIntercept(binder.getClass(), "checkPermission", permHooker);
                    HookCompat.hookAllMethodsIntercept(binder.getClass(), "checkUidPermission", permHooker);
                }
            } catch (Throwable ignored) {
            }
        }

        invalidatePermissionCachesQuietly(sysClassLoader);
    }

    private static void invalidatePermissionCachesQuietly(ClassLoader sysClassLoader) {
        try {
            Method m = PackageManager.class.getDeclaredMethod("invalidatePackageInfoCache");
            m.setAccessible(true);
            m.invoke(null);
        } catch (Throwable ignored) {
        }
        try {
            Class<?> pmCls = HookCompat.findClassIfExists("android.permission.PermissionManager", sysClassLoader);
            if (pmCls != null) {
                for (String mName : new String[]{"invalidatePackageInfoCache", "disablePackageNamePermissionCache"}) {
                    try {
                        Method m = pmCls.getDeclaredMethod(mName);
                        m.setAccessible(true);
                        m.invoke(null);
                    } catch (Throwable ignored) {
                    }
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static String queryAstraHostProtocolSummary(int callerUserId, boolean allowPmLookup) {
        int safeUser = (callerUserId >= 0 && callerUserId <= 9999) ? callerUserId : 0;
        long now = android.os.SystemClock.elapsedRealtime();
        Long lastAt = HOST_PROTO_SUMMARY_AT_MS.get(safeUser);
        String cached = HOST_PROTO_SUMMARY_CACHE.get(safeUser);
        if (cached != null && lastAt != null && (now - lastAt) < 15_000L) {
            return cached;
        }
        if (!allowPmLookup) {
            return cached != null ? cached : "PROTO|0|";
        }
        final long ident = Binder.clearCallingIdentity();
        try {
            Context baseCtx = obtainSystemContext(null);
            if (baseCtx != null) {
                int[] usersToTry = (safeUser == 0) ? new int[]{0} : new int[]{safeUser, 0};
                for (int uidToTry : usersToTry) {
                    Context ctx = (uidToTry == 0) ? baseCtx : resolveContextForUser(baseCtx, uidToTry, 0);
                    if (ctx == null) continue;
                    try {
                        PackageManager pm = ctx.getPackageManager();
                        if (pm == null) continue;
                        int flags = PackageManager.GET_META_DATA
                                | PackageManager.MATCH_DIRECT_BOOT_AWARE
                                | PackageManager.MATCH_DIRECT_BOOT_UNAWARE;
                        PackageInfo pi = pm.getPackageInfo(ReplyProtocol.ASTRAFLOW_PKG, flags);
                        if (pi != null) {
                            int proto = 0;
                            if (pi.applicationInfo != null && pi.applicationInfo.metaData != null) {
                                proto = pi.applicationInfo.metaData.getInt(ReplyProtocol.META_HOST_PROTOCOL, 0);
                            }
                            String ver = pi.versionName == null ? "" : pi.versionName.trim();
                            String summary = "PROTO|" + Math.max(0, proto) + "|" + ver;
                            HOST_PROTO_SUMMARY_CACHE.put(safeUser, summary);
                            HOST_PROTO_SUMMARY_AT_MS.put(safeUser, now);
                            return summary;
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
        } finally {
            Binder.restoreCallingIdentity(ident);
        }
        String miss = "PROTO|0|";
        HOST_PROTO_SUMMARY_CACHE.put(safeUser, miss);
        HOST_PROTO_SUMMARY_AT_MS.put(safeUser, now);
        return miss;
    }
}
