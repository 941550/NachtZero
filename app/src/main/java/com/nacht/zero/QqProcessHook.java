package com.nacht.zero;

import android.app.Activity;
import android.app.AppComponentFactory;
import android.app.Application;
import android.app.Instrumentation;
import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.RemoteInput;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.service.notification.StatusBarNotification;
import android.text.TextUtils;
import android.widget.Toast;
import io.github.libxposed.api.XposedInterface;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Process hook inside com.tencent.mobileqq / com.tencent.tim built on official libxposed API 102.
 *
 * v1.3.1 Dual-Requirement Architecture (Unlimited Consecutive Inline Reply + Zero-Disappear Transition):
 *   1. Why v1.3.0's fixed stableId broke 2nd+ messages ("现在对方发超过两条信息又不能回复了"):
 *      Inside SystemUI, AstraFlow tracks StatusBarNotification updates by sbn.getKey(). When an
 *      already-active QQ sbn.getKey() receives an in-place update (onEntryUpdated), AstraFlow marks
 *      that entry as multi-message and replaces RemoteInput + 标为已读 with "浮窗回复" only.
 *      Rotating every incoming post to a fresh monotonic notification ID (710001..790000) guarantees
 *      every 1st, 2nd, 3rd, and Nth message arrives as onEntryAdded on a brand-new sbn.getKey()
 *      (proven in v1.2.9 to preserve full inline reply across unlimited consecutive messages).
 *   2. Why v1.2.9 caused capsule disappear/reappear ("消失了之后再出现") & how v1.3.1 eliminates it:
 *      v1.2.9 cancelled the old ID BEFORE posting the fresh ID (active count 1 -> 0 -> 1), triggering
 *      AstraIsland's 0-notification retract animation. v1.3.1 posts (null, freshId) FIRST via
 *      chain.proceed(newArgs), waits 95ms for SystemUI's async RowContentBindStage inflation to mount
 *      freshId onto the already-open island (active count 1 -> 2, NEVER 0!), and THEN cancels the
 *      superseded notification ID (2 -> 1), while generation-guarding QQ's own cancel() calls (240ms).
 */
public final class QqProcessHook {
    private QqProcessHook() {}

    private static final String TAG = "[NachtZero] ";
    private static final long MAX_GO_ASYNC_HOLD_MS = 8800L;
    private static final int MAX_ROTATED_LRU_ENTRIES = 256;
    private static final long PREWARM_DELAY_MS = 2200L;
    private static final long RAPID_SEND_DEDUP_WINDOW_MS = 2500L;
    private static final long POST_HANDOVER_CANCEL_DELAY_MS = 95L;
    private static final long MIRROR_CANCEL_DEBOUNCE_MS = 240L;
    private static final int FLAG_AUTOGROUP_SUMMARY_COMPAT = 0x00000400;
    private static final int ROTATING_ID_BASE = 710000;
    private static final int ROTATING_ID_SPAN = 80000;

    private static final class TagId {
        final String tag;
        final int id;

        TagId(String tag, int id) {
            this.tag = tag;
            this.id = id;
        }
    }

    private static final AtomicBoolean INITIALIZED = new AtomicBoolean(false);
    private static final AtomicInteger ROTATING_SEQ = new AtomicInteger(
            (int) (((System.currentTimeMillis() / 13L) ^ (Process.myPid() * 997L)) & 0x7FFFFFFF)
    );
    private static final ConcurrentHashMap<String, Set<Integer>> ORIG_TO_ROTATED_IDS = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, String> ORIG_SLOT_OWNER_CONV = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Set<Integer>> ACTIVE_ROTATED_BY_CONV = new ConcurrentHashMap<>();
    private static final Object ROTATED_LRU_LOCK = new Object();
    private static final LinkedHashMap<Integer, String> ROTATED_ID_TO_CONV_LRU =
            new LinkedHashMap<Integer, String>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<Integer, String> eldest) {
                    return size() > MAX_ROTATED_LRU_ENTRIES;
                }
            };
    private static final ConcurrentHashMap<String, AtomicInteger> CONV_POST_GEN = new ConcurrentHashMap<>();
    private static final AtomicBoolean STATIC_RECEIVERS_FALLBACK_DONE = new AtomicBoolean(false);
    private static final ThreadLocal<Boolean> INTERNAL_CANCEL_GUARD = new ThreadLocal<>();
    private static final ThreadLocal<Boolean> IN_NOTIFY_PIPELINE = new ThreadLocal<>();

    private static ThreadFactory namedDaemonFactory(final String threadName) {
        return new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, threadName);
                t.setDaemon(true);
                return t;
            }
        };
    }

    private static final Handler TIMER_HANDLER = new Handler(Looper.getMainLooper());
    private static final ThreadPoolExecutor REPLY_WORKER =
            createAutoTimeoutSingleWorker("NachtZero-ReplyWorker", 12L);
    private static final ThreadPoolExecutor ASYNC_WORKER =
            createAutoTimeoutSingleWorker("NachtZero-AsyncIo", 8L);
    private static final AtomicBoolean FOREGROUND_PREWARM_REGISTERED = new AtomicBoolean(false);
    private static volatile boolean sMayHaveStatusBarNotifs = true;

    private static ThreadPoolExecutor createAutoTimeoutSingleWorker(String name, long keepAliveSec) {
        ThreadPoolExecutor exec = new ThreadPoolExecutor(
                1, 1, keepAliveSec, TimeUnit.SECONDS,
                new LinkedBlockingQueue<Runnable>(),
                namedDaemonFactory(name)
        );
        exec.allowCoreThreadTimeOut(true);
        return exec;
    }

    private static void scheduleAsyncIoDelayed(final Runnable task, long delayMs) {
        if (task == null) return;
        TIMER_HANDLER.postDelayed(new Runnable() {
            @Override
            public void run() {
                ASYNC_WORKER.execute(task);
            }
        }, delayMs);
    }
    private static final Set<Method> HOOKED_ON_RECEIVE_METHODS = Collections.synchronizedSet(new HashSet<Method>());
    private static final Set<Class<?>> HOOKED_FACTORY_CLASSES = Collections.synchronizedSet(new HashSet<Class<?>>());

    private static final Object DEDUP_LOCK = new Object();
    private static String sLastSentKey = "";
    private static long sLastSentAtMs = 0L;
    private static final LinkedHashMap<String, Long> NOTIF_OP_GATES =
            new LinkedHashMap<String, Long>(48, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) {
                    return size() > 96;
                }
            };

    private static volatile Context sAppContext;
    private static volatile ClassLoader sMainClassLoader;
    private static volatile String sHostPkgName = ReplyProtocol.PKG_QQ;
    private static volatile ApplicationInfo sHostAppInfo;
    private static final AtomicBoolean REAL_QQ_CL_PROMOTED = new AtomicBoolean(false);

    private static boolean isRealQqClassLoader(ClassLoader cl) {
        if (cl == null) return false;
        return HookCompat.findClassIfExists("mqq.app.MobileQQ", cl) != null
                || HookCompat.findClassIfExists("com.tencent.mobileqq.qroute.QRoute", cl) != null;
    }

    private static ClassLoader resolveBestQqClassLoader(ClassLoader candidate, Context ctx) {
        if (isRealQqClassLoader(sMainClassLoader)) {
            return sMainClassLoader;
        }
        if (isRealQqClassLoader(candidate)) {
            promoteQqClassLoader(ctx, candidate, sHostAppInfo, null, "resolveBest-cand");
            return sMainClassLoader;
        }
        Application curApp = resolveActiveApplication();
        if (curApp != null && isRealQqClassLoader(curApp.getClassLoader())) {
            promoteQqClassLoader(curApp, curApp.getClassLoader(), curApp.getApplicationInfo(), null, "resolveBest-curApp");
            return sMainClassLoader;
        }
        if (ctx != null && isRealQqClassLoader(ctx.getClassLoader())) {
            promoteQqClassLoader(ctx, ctx.getClassLoader(), sHostAppInfo, null, "resolveBest-ctx");
            return sMainClassLoader;
        }
        return candidate != null ? candidate : (sMainClassLoader != null ? sMainClassLoader : (ctx != null ? ctx.getClassLoader() : null));
    }

    private static void promoteQqClassLoader(Context ctx,
                                             ClassLoader cand,
                                             ApplicationInfo appInfo,
                                             AppComponentFactory readyFactory,
                                             String source) {
        if (ctx != null) {
            Context appCtx = ctx.getApplicationContext();
            sAppContext = appCtx != null ? appCtx : ctx;
        }
        if (appInfo != null) {
            sHostAppInfo = appInfo;
        }
        if (cand == null) {
            return;
        }
        hookCustomFactoryIfNeeded(cand, sHostAppInfo, readyFactory);
        boolean candIsReal = isRealQqClassLoader(cand);
        if (sMainClassLoader == null) {
            sMainClassLoader = cand;
        }
        if (candIsReal) {
            boolean newlyPromoted = REAL_QQ_CL_PROMOTED.compareAndSet(false, true) || (sMainClassLoader != cand);
            sMainClassLoader = cand;
            NtKernelBridge.attachClassLoader(sAppContext, cand);
            if (sAppContext != null && !TextUtils.isEmpty(sHostPkgName)) {
                hookStaticReceiversFallback(sAppContext, cand, sHostPkgName);
            }
            if (newlyPromoted) {
                HookCompat.log(TAG + "Promoted real QQ ClassLoader via " + source + " (" + cand.getClass().getName() + ")");
            }
        }
    }

    private static StatusBarNotification[] snapshotActiveNotifications(Context ctx) {
        if (ctx == null) return null;
        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            return nm != null ? nm.getActiveNotifications() : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static int nextRotatedNotifId(StatusBarNotification[] activeSnapshot) {
        Set<Integer> liveIds = null;
        if (activeSnapshot != null && activeSnapshot.length > 0) {
            liveIds = new HashSet<>(activeSnapshot.length * 2);
            for (StatusBarNotification sbn : activeSnapshot) {
                if (sbn != null) {
                    liveIds.add(sbn.getId());
                }
            }
        }
        for (int attempt = 0; attempt < 16; attempt++) {
            int step = (ROTATING_SEQ.incrementAndGet() & 0x7FFFFFFF) % ROTATING_ID_SPAN;
            int cand = ROTATING_ID_BASE + step + 1;
            if (liveIds == null || !liveIds.contains(cand)) {
                return cand;
            }
        }
        int fallbackStep = (ROTATING_SEQ.incrementAndGet() & 0x7FFFFFFF) % ROTATING_ID_SPAN;
        return ROTATING_ID_BASE + fallbackStep + 1;
    }

    private static String origKey(String tag, int id) {
        return (tag == null ? "" : tag) + "#" + id;
    }

    private static String buildConvKey(String peerUid, String cleanDisplayTarget) {
        if (!TextUtils.isEmpty(peerUid)) {
            return "uid:" + peerUid.trim();
        }
        String normTitle = PeerCache.normalizeTitle(cleanDisplayTarget);
        if (!TextUtils.isEmpty(normTitle) && !NotificationEnhancer.isGenericAppTitle(normTitle)) {
            return "title:" + normTitle;
        }
        return "";
    }

    private static int bumpConvPostGen(String convKey) {
        if (TextUtils.isEmpty(convKey)) return 0;
        AtomicInteger counter = CONV_POST_GEN.get(convKey);
        if (counter == null) {
            AtomicInteger created = new AtomicInteger(0);
            AtomicInteger existing = CONV_POST_GEN.putIfAbsent(convKey, created);
            counter = existing != null ? existing : created;
        }
        return counter.incrementAndGet();
    }

    private static int currentConvPostGen(String convKey) {
        if (TextUtils.isEmpty(convKey)) return 0;
        AtomicInteger counter = CONV_POST_GEN.get(convKey);
        return counter != null ? counter.get() : 0;
    }

    private static void putRotatedConvMapping(int rotId, String convKey) {
        if (TextUtils.isEmpty(convKey)) return;
        synchronized (ROTATED_LRU_LOCK) {
            ROTATED_ID_TO_CONV_LRU.put(rotId, convKey);
        }
    }

    private static String getRotatedConvMapping(int rotId) {
        synchronized (ROTATED_LRU_LOCK) {
            return ROTATED_ID_TO_CONV_LRU.get(rotId);
        }
    }

    private static String removeRotatedConvMapping(int rotId) {
        synchronized (ROTATED_LRU_LOCK) {
            return ROTATED_ID_TO_CONV_LRU.remove(rotId);
        }
    }

    private static void clearRotatedConvMappings() {
        synchronized (ROTATED_LRU_LOCK) {
            ROTATED_ID_TO_CONV_LRU.clear();
        }
    }

    private static void addBoundedOrderedId(Set<Integer> syncSet, int freshId, int maxEntries) {
        synchronized (syncSet) {
            syncSet.remove(freshId);
            syncSet.add(freshId);
            while (syncSet.size() > maxEntries) {
                Iterator<Integer> it = syncSet.iterator();
                if (!it.hasNext()) break;
                it.next();
                it.remove();
            }
        }
    }

    private static void recordRotatedNotification(String origTag, int origId, String convKey, int freshId) {
        sMayHaveStatusBarNotifs = true;
        String oKey = origKey(origTag, origId);
        Set<Integer> origSet = ORIG_TO_ROTATED_IDS.get(oKey);
        if (origSet == null) {
            Set<Integer> created = Collections.synchronizedSet(new LinkedHashSet<Integer>());
            Set<Integer> existing = ORIG_TO_ROTATED_IDS.putIfAbsent(oKey, created);
            origSet = existing != null ? existing : created;
        }
        if (!TextUtils.isEmpty(convKey)) {
            String prevOwner = ORIG_SLOT_OWNER_CONV.put(oKey, convKey);
            if (prevOwner != null && !prevOwner.equals(convKey)) {
                // Raw QQ slot (e.g. #265) moved to a new conversation: detach older conversation's
                // rotated IDs from this raw slot so cancel(#265) only affects the new owner!
                synchronized (origSet) {
                    origSet.clear();
                }
            }
        }
        addBoundedOrderedId(origSet, freshId, 48);

        if (!TextUtils.isEmpty(convKey)) {
            putRotatedConvMapping(freshId, convKey);
            Set<Integer> convSet = ACTIVE_ROTATED_BY_CONV.get(convKey);
            if (convSet == null) {
                Set<Integer> created = Collections.synchronizedSet(new LinkedHashSet<Integer>());
                Set<Integer> existing = ACTIVE_ROTATED_BY_CONV.putIfAbsent(convKey, created);
                convSet = existing != null ? existing : created;
            }
            addBoundedOrderedId(convSet, freshId, 48);
        }
    }

    public static void init(final String hostPkg,
                            final String procNameRaw,
                            final ClassLoader pkgClassLoader,
                            final ApplicationInfo appInfo,
                            final AppComponentFactory readyFactory) {
        bootstrap(hostPkg, procNameRaw, pkgClassLoader, appInfo, readyFactory, "init");
    }

    public static void bootstrap(final String hostPkg,
                                 final String procNameRaw,
                                 final ClassLoader pkgClassLoader,
                                 final ApplicationInfo appInfo,
                                 final AppComponentFactory readyFactory,
                                 final String entrySource) {
        String resolvedProc = procNameRaw;
        if (TextUtils.isEmpty(resolvedProc)) {
            try {
                resolvedProc = Application.getProcessName();
            } catch (Throwable ignored) {
            }
        }
        final String procName = TextUtils.isEmpty(resolvedProc) ? hostPkg : resolvedProc;
        if (!ReplyProtocol.shouldHookQqProcess(hostPkg, procName)) {
            return;
        }
        if (!TextUtils.isEmpty(hostPkg)) {
            sHostPkgName = hostPkg;
        }
        if (appInfo != null) {
            sHostAppInfo = appInfo;
        }
        final boolean isMainProcess = hostPkg.equals(procName);

        if (INITIALIZED.compareAndSet(false, true)) {
            HookCompat.log(TAG + "Bootstrapping QQ process hooks in " + procName + " via " + entrySource);
            hookPendingIntentCapture();
            hookNotificationDeliveryPipeline(hostPkg, pkgClassLoader);
            hookNotificationCancelMirroring();

            if (isMainProcess) {
                hookReceiverInstantiation(pkgClassLoader, appInfo, readyFactory);
            }

            HookCompat.hookAllMethodsAfter(Application.class, "attach", new HookCompat.AfterObserver() {
                @Override
                public void onAfter(XposedInterface.Chain chain, Object result) {
                    Object self = chain.getThisObject();
                    if (self instanceof Application) {
                        Application app = (Application) self;
                        Context appCtx = app.getApplicationContext() != null ? app.getApplicationContext() : app;
                        sAppContext = appCtx;
                        if (isMainProcess) {
                            promoteQqClassLoader(appCtx, app.getClassLoader(), app.getApplicationInfo(), readyFactory, "Application.attach");
                            AstraIslandBridge.initIfNeeded(appCtx);
                        }
                    }
                }
            });

            HookCompat.hookAllMethodsAfter(Instrumentation.class, "callApplicationOnCreate", new HookCompat.AfterObserver() {
                @Override
                public void onAfter(XposedInterface.Chain chain, Object result) {
                    List<Object> args = chain.getArgs();
                    if (args != null && !args.isEmpty() && args.get(0) instanceof Application) {
                        Application app = (Application) args.get(0);
                        Context appCtx = app.getApplicationContext() != null ? app.getApplicationContext() : app;
                        sAppContext = appCtx;
                        if (isMainProcess) {
                            promoteQqClassLoader(appCtx, app.getClassLoader(), app.getApplicationInfo(), readyFactory, "callApplicationOnCreate");
                            hookStaticReceiversFallback(sAppContext, sMainClassLoader, hostPkg);
                            registerOneShotForegroundPrewarm(app);
                            AstraIslandBridge.initIfNeeded(appCtx);
                        }
                    }
                }
            });
        }

        if (isMainProcess) {
            if (readyFactory != null) {
                hookFactoryClass(readyFactory.getClass());
            }
            if (pkgClassLoader != null) {
                promoteQqClassLoader(sAppContext, pkgClassLoader, appInfo, readyFactory, entrySource);
            }
        }
    }

    /**
     * Runs session cache prewarm ONLY once when the user actually opens a QQ foreground Activity
     * (and immediately unregisters itself), saving 100% of RecentContact reflection/SQLite work
     * during short background cold-reply wakeups!
     */
    private static void registerOneShotForegroundPrewarm(final Application app) {
        if (app == null || !FOREGROUND_PREWARM_REGISTERED.compareAndSet(false, true)) {
            return;
        }
        try {
            app.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
                private final AtomicBoolean mDone = new AtomicBoolean(false);

                @Override
                public void onActivityResumed(Activity activity) {
                    if (mDone.compareAndSet(false, true)) {
                        try {
                            app.unregisterActivityLifecycleCallbacks(this);
                        } catch (Throwable ignored) {
                        }
                        scheduleAsyncIoDelayed(new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    NtKernelBridge.prewarmSessionCacheQuietly(sAppContext, sMainClassLoader);
                                } catch (Throwable ignored) {
                                }
                            }
                        }, PREWARM_DELAY_MS);
                    }
                }

                @Override public void onActivityCreated(Activity a, Bundle b) {}
                @Override public void onActivityStarted(Activity a) {}
                @Override public void onActivityPaused(Activity a) { sMayHaveStatusBarNotifs = true; }
                @Override public void onActivityStopped(Activity a) { sMayHaveStatusBarNotifs = true; }
                @Override public void onActivitySaveInstanceState(Activity a, Bundle b) {}
                @Override public void onActivityDestroyed(Activity a) {}
            });
        } catch (Throwable ignored) {
        }
    }

    private static Context extractContextFromManager(Object managerObj) {
        if (managerObj == null) return null;
        try {
            Object raw = HookCompat.getObjectField(managerObj, "mContext");
            if (raw instanceof Context) {
                Context c = (Context) raw;
                Context app = c.getApplicationContext();
                if (app != null) {
                    sAppContext = app;
                    return app;
                }
                return c;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /**
     * Triggered by NtKernelBridge when RecentContactInfo reports unreadCnt == 0 for one or more
     * conversations (user opened the chat inside QQ or read it on PC/Tablet QQ).
     * Automatically clears stale rotated notifications (> 850ms old) for those read peers.
     */
    public static void onZeroUnreadPeersBatch(final Set<String> zeroUnreadPeerUids) {
        onZeroUnreadPeersBatch(zeroUnreadPeerUids, Collections.<String, Integer>emptyMap());
    }

    public static void onZeroUnreadPeersBatch(final Set<String> zeroUnreadPeerUids,
                                              final Map<String, Integer> unambiguousZeroTitles) {
        final boolean hasUids = zeroUnreadPeerUids != null && !zeroUnreadPeerUids.isEmpty();
        final boolean hasTitles = unambiguousZeroTitles != null && !unambiguousZeroTitles.isEmpty();
        if (!hasUids && !hasTitles) return;
        AstraIslandBridge.endByZeroUnreadBatch(zeroUnreadPeerUids, unambiguousZeroTitles);
        if (!sMayHaveStatusBarNotifs && ACTIVE_ROTATED_BY_CONV.isEmpty() && ORIG_TO_ROTATED_IDS.isEmpty()) {
            return;
        }
        scheduleAsyncIoDelayed(new Runnable() {
            @Override
            public void run() {
                Context ctx = resolveActiveContext();
                if (ctx == null) return;
                try {
                    NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
                    if (nm == null) return;
                    StatusBarNotification[] active = nm.getActiveNotifications();
                    if (active == null || active.length == 0) {
                        if (ACTIVE_ROTATED_BY_CONV.isEmpty() && ORIG_TO_ROTATED_IDS.isEmpty()) {
                            sMayHaveStatusBarNotifs = false;
                        }
                        return;
                    }

                    long nowWall = System.currentTimeMillis();
                    Set<String> touchedGroups = new HashSet<>();
                    Set<String> cancelledKeys = new HashSet<>();

                    INTERNAL_CANCEL_GUARD.set(Boolean.TRUE);
                    try {
                        for (StatusBarNotification sbn : active) {
                            if (sbn == null) continue;
                            if ((nowWall - sbn.getPostTime()) < 850L) {
                                continue;
                            }
                            Notification n = sbn.getNotification();
                            if (n == null || n.extras == null) continue;
                            if ((n.flags & (Notification.FLAG_GROUP_SUMMARY | FLAG_AUTOGROUP_SUMMARY_COMPAT)) != 0) {
                                continue;
                            }
                            String sbnUid = n.extras.getString(ReplyProtocol.EXTRA_PEER_UID, "");
                            String sbnNormTitle = PeerCache.normalizeTitle(NotificationEnhancer.extractNotificationTitle(n));
                            boolean matchedZeroUnread = false;
                            if (!TextUtils.isEmpty(sbnUid)) {
                                // Authoritative UID match when notification carries peerUid
                                matchedZeroUnread = hasUids && zeroUnreadPeerUids.contains(sbnUid);
                            } else if (hasTitles && !TextUtils.isEmpty(sbnNormTitle)
                                    && !NotificationEnhancer.isGenericAppTitle(sbnNormTitle)) {
                                // Cold-start / :MSF notification with empty sbnUid: match strictly against verified 1:1 titles
                                int sbnType = n.extras.getInt(ReplyProtocol.EXTRA_CHAT_TYPE, ReplyProtocol.NT_CHAT_UNKNOWN);
                                Integer exactZeroType = unambiguousZeroTitles.get(sbnNormTitle);
                                if (exactZeroType != null && (sbnType == ReplyProtocol.NT_CHAT_UNKNOWN || sbnType == exactZeroType)) {
                                    matchedZeroUnread = true;
                                } else {
                                    for (Map.Entry<String, Integer> entry : unambiguousZeroTitles.entrySet()) {
                                        int zType = entry.getValue() != null ? entry.getValue() : ReplyProtocol.NT_CHAT_UNKNOWN;
                                        if ((zType == ReplyProtocol.NT_CHAT_GROUP || zType == ReplyProtocol.NT_CHAT_DISCUSS)
                                                && (sbnType == ReplyProtocol.NT_CHAT_UNKNOWN || sbnType == zType)
                                                && PeerCache.groupTitleMatches(sbnNormTitle, entry.getKey())) {
                                            matchedZeroUnread = true;
                                            break;
                                        }
                                    }
                                }
                            }
                            if (!matchedZeroUnread) {
                                continue;
                            }
                            if (!TextUtils.isEmpty(sbnNormTitle)) {
                                Set<Integer> titleTracked = ACTIVE_ROTATED_BY_CONV.remove("title:" + sbnNormTitle);
                                if (titleTracked != null) {
                                    synchronized (titleTracked) {
                                        for (Integer tid : titleTracked) {
                                            if (tid != null) removeRotatedConvMapping(tid);
                                        }
                                    }
                                }
                            }
                            String ck = !TextUtils.isEmpty(sbnUid) ? ("uid:" + sbnUid.trim()) : ("title:" + sbnNormTitle);
                            Set<Integer> tracked = ACTIVE_ROTATED_BY_CONV.remove(ck);
                            if (tracked != null) {
                                synchronized (tracked) {
                                    for (Integer tid : tracked) {
                                        if (tid != null) removeRotatedConvMapping(tid);
                                    }
                                }
                            }
                            removeRotatedConvMapping(sbn.getId());
                            if (!TextUtils.isEmpty(sbn.getGroupKey())) {
                                touchedGroups.add(sbn.getGroupKey());
                            }
                            if (sbn.getTag() != null) {
                                nm.cancel(sbn.getTag(), sbn.getId());
                            } else {
                                nm.cancel(sbn.getId());
                            }
                            cancelledKeys.add((sbn.getTag() == null ? "" : sbn.getTag()) + "#" + sbn.getId());
                        }

                        if (!touchedGroups.isEmpty() && !cancelledKeys.isEmpty()) {
                            int remaining = 0;
                            List<StatusBarNotification> summaries = new ArrayList<>();
                            for (StatusBarNotification sbn : active) {
                                if (sbn == null) continue;
                                String k = (sbn.getTag() == null ? "" : sbn.getTag()) + "#" + sbn.getId();
                                if (cancelledKeys.contains(k)) continue;
                                if (TextUtils.isEmpty(sbn.getGroupKey()) || !touchedGroups.contains(sbn.getGroupKey())) {
                                    continue;
                                }
                                Notification n = sbn.getNotification();
                                if (n != null && (n.flags & (Notification.FLAG_GROUP_SUMMARY | FLAG_AUTOGROUP_SUMMARY_COMPAT)) != 0) {
                                    summaries.add(sbn);
                                } else {
                                    remaining++;
                                }
                            }
                            if (remaining == 0) {
                                for (StatusBarNotification sum : summaries) {
                                    if (sum.getTag() != null) nm.cancel(sum.getTag(), sum.getId());
                                    else nm.cancel(sum.getId());
                                }
                            }
                        }
                    } finally {
                        INTERNAL_CANCEL_GUARD.remove();
                    }
                } catch (Throwable ignored) {
                }
            }
        }, 180L);
    }

    private static Application resolveActiveApplication() {
        try {
            Class<?> atCls = Class.forName("android.app.ActivityThread");
            Object app = atCls.getMethod("currentApplication").invoke(null);
            if (app instanceof Application) {
                return (Application) app;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static Context resolveActiveContext() {
        if (sAppContext != null) {
            return sAppContext;
        }
        Application app = resolveActiveApplication();
        if (app != null) {
            sAppContext = app.getApplicationContext() != null ? app.getApplicationContext() : app;
            return sAppContext;
        }
        return null;
    }

    public static final class SilentReplyReceiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null) return;
            String op = intent.getStringExtra(ReplyProtocol.EXTRA_OP);
            if (!ReplyProtocol.isSupportedOp(op)) return;

            Context appCtx = (context != null && context.getApplicationContext() != null)
                    ? context.getApplicationContext()
                    : (context != null ? context : resolveActiveContext());

            if (!isTargetUserMatched(intent)) {
                return;
            }
            if (!IpcAuth.verifyIncomingBroadcast(appCtx, intent)) {
                HookCompat.log(TAG + "Blocked unauthenticated/mismatched broadcast in SilentReplyReceiver op=" + op);
                if (IpcAuth.hasTrustedTokenOnly(intent) && ReplyProtocol.OP_REPLY.equals(op)) {
                    resetNotificationSpinnerOnFailure(
                            appCtx,
                            intent.getStringExtra(ReplyProtocol.EXTRA_NOTIF_TAG),
                            intent.getIntExtra(ReplyProtocol.EXTRA_NOTIF_ID, 0)
                    );
                    showFailureToast(appCtx, "旧通知凭据已失效，请点开 QQ 会话回复");
                }
                return;
            }
            ClassLoader cl = resolveBestQqClassLoader(sMainClassLoader, appCtx);
            HookCompat.log(TAG + "SilentReplyReceiver accepted op=" + op + " cl=" + (cl != null ? cl.getClass().getSimpleName() : "null"));
            dispatchSilentOperation(this, appCtx, cl, intent, op);
        }
    }

    private static void hookReceiverInstantiation(ClassLoader cl,
                                                  ApplicationInfo appInfo,
                                                  AppComponentFactory readyFactory) {
        HookCompat.hookAllMethodsIntercept(Instrumentation.class, "newReceiver", new XposedInterface.Hooker() {
            @Override
            public Object intercept(XposedInterface.Chain chain) throws Throwable {
                List<Object> args = chain.getArgs();
                if (args != null && args.size() >= 3 && args.get(2) instanceof Intent) {
                    Intent intent = (Intent) args.get(2);
                    if (isOurDispatchIntent(intent)) {
                        if (args.get(0) instanceof ClassLoader) {
                            promoteQqClassLoader(sAppContext, (ClassLoader) args.get(0), sHostAppInfo, null, "Instrumentation.newReceiver");
                        }
                        return new SilentReplyReceiver();
                    }
                }
                return chain.proceed();
            }
        });

        if (Build.VERSION.SDK_INT >= 28) {
            hookFactoryClass(AppComponentFactory.class);
            if (readyFactory != null) {
                hookFactoryClass(readyFactory.getClass());
            }
            hookCustomFactoryIfNeeded(cl, appInfo, readyFactory);
        }

        // Framework-level ActivityThread.handleReceiver safeguard: runs right after NPatch ApplicationCreate
        // and right before receiver instantiation & receiver.onReceive(), guaranteeing real clns-10 promotion,
        // early :MSF service boot, and dynamic target BroadcastReceiver.onReceive hook fallback.
        try {
            Class<?> atCls = Class.forName("android.app.ActivityThread");
            HookCompat.hookAllMethodsBefore(atCls, "handleReceiver", new HookCompat.BeforeObserver() {
                @Override
                public void onBefore(XposedInterface.Chain chain) {
                    List<Object> args = chain.getArgs();
                    if (args == null || args.isEmpty() || args.get(0) == null) return;
                    Object receiverData = args.get(0);
                    Intent intent = null;
                    ActivityInfo info = null;
                    try {
                        Object rawIntent = HookCompat.getObjectField(receiverData, "intent");
                        if (rawIntent instanceof Intent) intent = (Intent) rawIntent;
                        Object rawInfo = HookCompat.getObjectField(receiverData, "info");
                        if (rawInfo instanceof ActivityInfo) info = (ActivityInfo) rawInfo;
                    } catch (Throwable ignored) {
                    }
                    Application curApp = resolveActiveApplication();
                    if (curApp != null) {
                        promoteQqClassLoader(curApp, curApp.getClassLoader(), curApp.getApplicationInfo(), null, "ActivityThread.handleReceiver");
                    }
                    if (!isOurDispatchIntent(intent)) {
                        return;
                    }
                    Context activeCtx = resolveActiveContext();
                    NtKernelBridge.kickstartMsfServiceQuietly(activeCtx, sHostPkgName);
                    ClassLoader bestCl = resolveBestQqClassLoader(sMainClassLoader, activeCtx);
                    if (bestCl != null && info != null && !TextUtils.isEmpty(info.name)) {
                        hookSingleStaticReceiverClass(bestCl, info.name);
                    }
                }
            });
        } catch (Throwable t) {
            HookCompat.log(TAG + "hook handleReceiver skipped: " + t.getMessage());
        }
    }

    private static void hookCustomFactoryIfNeeded(ClassLoader cl,
                                                  ApplicationInfo appInfo,
                                                  AppComponentFactory readyFactory) {
        if (Build.VERSION.SDK_INT < 28 || cl == null) return;
        if (readyFactory != null) {
            hookFactoryClass(readyFactory.getClass());
        }
        try {
            if (appInfo != null && !TextUtils.isEmpty(appInfo.appComponentFactory)) {
                Class<?> customCls = HookCompat.findClassIfExists(appInfo.appComponentFactory, cl);
                hookFactoryClass(customCls);
            }
        } catch (Throwable ignored) {
        }
        try {
            Class<?> androidxFactory = HookCompat.findClassIfExists("androidx.core.app.CoreComponentFactory", cl);
            hookFactoryClass(androidxFactory);
        } catch (Throwable ignored) {
        }
    }

    private static void hookFactoryClass(Class<?> factoryCls) {
        if (factoryCls == null || !HOOKED_FACTORY_CLASSES.add(factoryCls)) {
            return;
        }
        try {
            Method m = factoryCls.getDeclaredMethod("instantiateReceiver", ClassLoader.class, String.class, Intent.class);
            m.setAccessible(true);
            HookCompat.hookIntercept(m, new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    List<Object> args = chain.getArgs();
                    if (args != null && args.size() >= 3 && args.get(2) instanceof Intent) {
                        Intent intent = (Intent) args.get(2);
                        if (isOurDispatchIntent(intent)) {
                            if (args.get(0) instanceof ClassLoader) {
                                promoteQqClassLoader(sAppContext, (ClassLoader) args.get(0), sHostAppInfo, null, "instantiateReceiver");
                            }
                            return new SilentReplyReceiver();
                        }
                    }
                    return chain.proceed();
                }
            });
        } catch (NoSuchMethodException ignored) {
        } catch (Throwable t) {
            HookCompat.log(TAG + "hookFactoryClass(" + factoryCls.getName() + ") skipped: " + t.getMessage());
        }
    }

    private static boolean isTargetUserMatched(Intent intent) {
        if (intent == null || !intent.hasExtra(ReplyProtocol.EXTRA_TARGET_USER_ID)) return false;
        int expectedUser = intent.getIntExtra(ReplyProtocol.EXTRA_TARGET_USER_ID, -1);
        if (expectedUser < 0) return false;
        int currentUser = Process.myUid() / 100000;
        return expectedUser == currentUser;
    }

    private static boolean isOurDispatchIntent(Intent intent) {
        if (intent == null) return false;
        try {
            String act = intent.getAction();
            if (act != null && act.startsWith(ReplyProtocol.ACTION_DIRECT_DISPATCH)) {
                return true;
            }
            String op = intent.getStringExtra(ReplyProtocol.EXTRA_OP);
            return ReplyProtocol.isSupportedOp(op);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void hookPendingIntentCapture() {
        HookCompat.AfterObserver piObserver = new HookCompat.AfterObserver() {
            @Override
            public void onAfter(XposedInterface.Chain chain, Object res) {
                List<Object> args = chain.getArgs();
                if (!(res instanceof PendingIntent) || args == null) {
                    return;
                }
                for (Object arg : args) {
                    if (arg instanceof Intent) {
                        PeerCache.recordPendingIntent((PendingIntent) res, (Intent) arg);
                        break;
                    } else if (arg instanceof Intent[]) {
                        Intent[] arr = (Intent[]) arg;
                        if (arr.length > 0 && arr[arr.length - 1] != null) {
                            PeerCache.recordPendingIntent((PendingIntent) res, arr[arr.length - 1]);
                            break;
                        }
                    }
                }
            }
        };

        // Only chat click contentIntents use Activity PendingIntents; skipping getBroadcast/getService
        // eliminates ~85% of internal alarm/push PendingIntent interceptions and Bundle deep-clones!
        for (String methodName : new String[]{
                "getActivity", "getActivityAsUser", "getActivities", "getActivitiesAsUser"
        }) {
            try {
                HookCompat.hookAllMethodsAfter(PendingIntent.class, methodName, piObserver);
            } catch (Throwable ignored) {
            }
        }
    }

    private static void hookNotificationCancelMirroring() {
        HookCompat.AfterObserver cancelObs = new HookCompat.AfterObserver() {
            @Override
            public void onAfter(XposedInterface.Chain chain, Object result) {
                if (Boolean.TRUE.equals(INTERNAL_CANCEL_GUARD.get())) {
                    return;
                }
                List<Object> args = chain.getArgs();
                if (args == null || args.isEmpty()) return;

                String tag = null;
                Integer id = null;
                if (args.size() == 1 && args.get(0) instanceof Integer) {
                    id = (Integer) args.get(0);
                } else if (args.size() >= 2 && (args.get(0) == null || args.get(0) instanceof String)
                        && args.get(1) instanceof Integer) {
                    tag = (String) args.get(0);
                    id = (Integer) args.get(1);
                }
                if (id == null) return;

                Set<Integer> mapped = ORIG_TO_ROTATED_IDS.remove(origKey(tag, id));
                if (mapped == null || mapped.isEmpty()) return;

                final Integer[] snapshot;
                synchronized (mapped) {
                    snapshot = mapped.toArray(new Integer[0]);
                }
                final String[] convKeys = new String[snapshot.length];
                final int[] genSnapshot = new int[snapshot.length];
                for (int i = 0; i < snapshot.length; i++) {
                    Integer rotId = snapshot[i];
                    String ck = rotId != null ? getRotatedConvMapping(rotId) : null;
                    convKeys[i] = ck;
                    genSnapshot[i] = !TextUtils.isEmpty(ck) ? currentConvPostGen(ck) : 0;
                }

                // Debounce mirrored cancels by 240ms and verify CONV_POST_GEN: if QQ internally called
                // cancel(origId) right before notify(origId) for a newly arriving message, the new post
                // bumps CONV_POST_GEN and aborts this premature cancel (preventing 1 -> 0 -> 1 collapse),
                // while genuine dismissals when opening QQ chat still clear all rotated IDs cleanly.
                scheduleAsyncIoDelayed(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            Context ctx = resolveActiveContext();
                            if (ctx == null) return;
                            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
                            if (nm == null) return;
                            INTERNAL_CANCEL_GUARD.set(Boolean.TRUE);
                            try {
                            for (int i = 0; i < snapshot.length; i++) {
                                Integer rotId = snapshot[i];
                                if (rotId == null) continue;
                                String ck = convKeys[i];
                                if (!TextUtils.isEmpty(ck) && currentConvPostGen(ck) != genSnapshot[i]) {
                                    continue;
                                }
                                if (!TextUtils.isEmpty(ck)) {
                                    Set<Integer> activeSet = ACTIVE_ROTATED_BY_CONV.get(ck);
                                    if (activeSet != null) {
                                        activeSet.remove(rotId);
                                    }
                                }
                                removeRotatedConvMapping(rotId);
                                AstraIslandBridge.endByNotificationId(rotId);
                                if (!TextUtils.isEmpty(ck)) {
                                    AstraIslandBridge.endByConversation(ck, null, null);
                                }
                                try {
                                    nm.cancel(null, rotId);
                                } catch (Throwable ignored) {
                                }
                            }
                            } finally {
                                INTERNAL_CANCEL_GUARD.remove();
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                }, MIRROR_CANCEL_DEBOUNCE_MS);
            }
        };

        for (String cancelName : new String[]{"cancel", "cancelAsUser"}) {
            try {
                HookCompat.hookAllMethodsAfter(NotificationManager.class, cancelName, cancelObs);
            } catch (Throwable ignored) {
            }
        }

        HookCompat.hookAllMethodsAfter(NotificationManager.class, "cancelAll", new HookCompat.AfterObserver() {
            @Override
            public void onAfter(XposedInterface.Chain chain, Object result) {
                ORIG_TO_ROTATED_IDS.clear();
                ORIG_SLOT_OWNER_CONV.clear();
                ACTIVE_ROTATED_BY_CONV.clear();
                clearRotatedConvMappings();
                AstraIslandBridge.endAllActive();
            }
        });
    }

    /**
     * Collects all currently active/tracked notifications belonging to the same conversation
     * (excluding the newly allocated freshId) WITHOUT cancelling them yet, so they can be removed
     * 95ms AFTER freshId has been enqueued and inflated onto AstraIsland.
     */
    private static List<TagId> collectSupersededConversationNotifications(StatusBarNotification[] activeSnapshot,
                                                                          String convKey,
                                                                          int chatType,
                                                                          String peerUid,
                                                                          String cleanDisplayTarget,
                                                                          int keepFreshId) {
        List<TagId> stale = new ArrayList<>();
        Set<String> seen = new HashSet<>();

        if (!TextUtils.isEmpty(convKey)) {
            Set<Integer> tracked = ACTIVE_ROTATED_BY_CONV.get(convKey);
            if (tracked != null) {
                Integer[] snap;
                synchronized (tracked) {
                    snap = tracked.toArray(new Integer[0]);
                }
                for (Integer prevId : snap) {
                    if (prevId == null || prevId == keepFreshId) continue;
                    String k = origKey(null, prevId);
                    if (seen.add(k)) {
                        stale.add(new TagId(null, prevId));
                    }
                }
            }
        }


        String normTarget = PeerCache.normalizeTitle(cleanDisplayTarget);
        if (NotificationEnhancer.isGenericAppTitle(normTarget)) {
            normTarget = "";
        }
        String canonTitle = PeerCache.lookupPrimaryTitleByUid(peerUid);
        // If earlier cold-boot notifications were tracked under "title:..." before peerUid resolved, drain & merge them!
        if (!TextUtils.isEmpty(peerUid)) {
            for (String legacyTitle : new String[]{normTarget, canonTitle, PeerCache.extractGroupBaseCandidate(normTarget)}) {
                if (!TextUtils.isEmpty(legacyTitle)) {
                    Set<Integer> legacySet = ACTIVE_ROTATED_BY_CONV.remove("title:" + legacyTitle);
                    if (legacySet != null) {
                        Integer[] lSnap;
                        synchronized (legacySet) {
                            lSnap = legacySet.toArray(new Integer[0]);
                        }
                        for (Integer prevId : lSnap) {
                            if (prevId == null || prevId == keepFreshId) continue;
                            removeRotatedConvMapping(prevId);
                            String k = origKey(null, prevId);
                            if (seen.add(k)) {
                                stale.add(new TagId(null, prevId));
                            }
                        }
                    }
                }
            }
        }
        if (TextUtils.isEmpty(peerUid) && TextUtils.isEmpty(normTarget)) {
            return stale;
        }

        try {
            StatusBarNotification[] active = activeSnapshot;
            if (active == null || active.length == 0) return stale;

            for (StatusBarNotification sbn : active) {
                if (sbn == null) continue;
                if (sbn.getId() == keepFreshId && sbn.getTag() == null) {
                    continue;
                }
                Notification n = sbn.getNotification();
                if (n == null) continue;

                if ((n.flags & (Notification.FLAG_GROUP_SUMMARY | FLAG_AUTOGROUP_SUMMARY_COMPAT)) != 0) {
                    continue;
                }
                boolean match = false;
                String sbnUid = n.extras != null ? n.extras.getString(ReplyProtocol.EXTRA_PEER_UID, "") : "";
                if (!TextUtils.isEmpty(peerUid) && !TextUtils.isEmpty(sbnUid)) {
                    // Authoritative UID comparison: never fall back to title if UIDs belong to two different peers!
                    match = peerUid.equals(sbnUid);
                } else if (!TextUtils.isEmpty(normTarget)) {
                    int sbnChatType = n.extras != null
                            ? n.extras.getInt(ReplyProtocol.EXTRA_CHAT_TYPE, ReplyProtocol.NT_CHAT_UNKNOWN)
                            : ReplyProtocol.NT_CHAT_UNKNOWN;
                    boolean typeCompatible = (chatType == ReplyProtocol.NT_CHAT_UNKNOWN
                            || sbnChatType == ReplyProtocol.NT_CHAT_UNKNOWN
                            || chatType == sbnChatType);
                    if (typeCompatible) {
                        String sbnNormTitle = PeerCache.normalizeTitle(NotificationEnhancer.extractNotificationTitle(n));
                        boolean isGroupContext = (chatType == ReplyProtocol.NT_CHAT_GROUP
                                || chatType == ReplyProtocol.NT_CHAT_DISCUSS
                                || sbnChatType == ReplyProtocol.NT_CHAT_GROUP
                                || sbnChatType == ReplyProtocol.NT_CHAT_DISCUSS);
                        if (normTarget.equals(sbnNormTitle)
                                || (!TextUtils.isEmpty(canonTitle) && canonTitle.equals(sbnNormTitle))
                                || (isGroupContext && PeerCache.sameGroupNotificationTitles(sbnNormTitle, normTarget, canonTitle))) {
                            match = true;
                        }
                    }
                }

                if (match) {
                    String k = origKey(sbn.getTag(), sbn.getId());
                    if (seen.add(k)) {
                        stale.add(new TagId(sbn.getTag(), sbn.getId()));
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return stale;
    }

    private static void scheduleSupersededCancelAfterHandover(final Context ctx,
                                                              final String convKey,
                                                              final List<TagId> supersededList,
                                                              final int keepFreshId) {
        if (ctx == null || supersededList == null || supersededList.isEmpty()) return;
        scheduleAsyncIoDelayed(new Runnable() {
            @Override
            public void run() {
                try {
                    NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
                    if (nm == null) return;
                    Set<String> inFlightKeys = null;
                    try {
                        StatusBarNotification[] liveNow = nm.getActiveNotifications();
                        if (liveNow != null) {
                            for (StatusBarNotification sbn : liveNow) {
                                if (AstraIslandBridge.hasInFlightRemoteInput(sbn)) {
                                    if (inFlightKeys == null) inFlightKeys = new HashSet<>();
                                    inFlightKeys.add(origKey(sbn.getTag(), sbn.getId()));
                                }
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                    Set<Integer> convSet = !TextUtils.isEmpty(convKey) ? ACTIVE_ROTATED_BY_CONV.get(convKey) : null;
                    INTERNAL_CANCEL_GUARD.set(Boolean.TRUE);
                    try {
                        for (TagId item : supersededList) {
                            if (item == null) continue;
                            if (item.id == keepFreshId && item.tag == null) {
                                continue;
                            }
                            if (inFlightKeys != null && inFlightKeys.contains(origKey(item.tag, item.id))) {
                                continue;
                            }
                            if (convSet != null && item.tag == null) {
                                convSet.remove(item.id);
                            }
                            if (item.tag == null) {
                                removeRotatedConvMapping(item.id);
                            }
                            try {
                                if (item.tag != null) {
                                    nm.cancel(item.tag, item.id);
                                } else {
                                    nm.cancel(item.id);
                                }
                            } catch (Throwable ignored) {
                            }
                        }
                    } finally {
                        INTERNAL_CANCEL_GUARD.remove();
                    }
                } catch (Throwable ignored) {
                }
            }
        }, POST_HANDOVER_CANCEL_DELAY_MS);
    }

    private static void hookNotificationDeliveryPipeline(final String hostPkg, final ClassLoader fallbackCl) {
        XposedInterface.Hooker notifyInterceptor = new XposedInterface.Hooker() {
            @Override
            public Object intercept(XposedInterface.Chain chain) throws Throwable {
                if (Boolean.TRUE.equals(IN_NOTIFY_PIPELINE.get())) {
                    return chain.proceed();
                }

                List<Object> args = chain.getArgs();
                if (args == null || args.size() < 2) {
                    return chain.proceed();
                }

                int idIdx = -1;
                int tagIdx = -1;
                String origTag = null;
                int origId = 0;
                Notification notification = null;

                for (int i = 0; i < args.size(); i++) {
                    if (args.get(i) instanceof Notification) {
                        notification = (Notification) args.get(i);
                        if (i >= 1 && args.get(i - 1) instanceof Integer) {
                            idIdx = i - 1;
                            origId = (Integer) args.get(i - 1);
                            if ((i == 2 || i == 4) && (args.get(i - 2) == null || args.get(i - 2) instanceof String)) {
                                tagIdx = i - 2;
                                origTag = (String) args.get(i - 2);
                            }
                        }
                        break;
                    }
                }

                if (notification == null || idIdx < 0) {
                    return chain.proceed();
                }

                boolean alreadyEnhancedByQq = notification.extras != null
                        && notification.extras.getBoolean(ReplyProtocol.EXTRA_ISLAND_ENHANCED, false);
                if (origId >= ROTATING_ID_BASE && notification.extras != null) {
                    CharSequence[] rHist = notification.extras.getCharSequenceArray(Notification.EXTRA_REMOTE_INPUT_HISTORY);
                    if (rHist != null && rHist.length > 0) {
                        return chain.proceed();
                    }
                }
                if (!alreadyEnhancedByQq && NotificationEnhancer.shouldSkipNotification(notification)) {
                    return chain.proceed();
                }

                Context ctx = resolveActiveContext();
                if (ctx == null) {
                    ctx = extractContextFromManager(chain.getThisObject());
                }
                if (ctx == null) {
                    return chain.proceed();
                }

                ClassLoader cl = ctx.getClassLoader() != null ? ctx.getClassLoader() : fallbackCl;
                if (sMainClassLoader != null) {
                    NtKernelBridge.attachClassLoader(ctx, sMainClassLoader);
                    hookStaticReceiversFallback(ctx, sMainClassLoader, hostPkg);
                }
                ComponentName staticReceiver = ReceiverResolver.pickPrimaryReceiver(ctx, hostPkg);
                if (staticReceiver == null) {
                    return chain.proceed();
                }

                ReplyProtocol.RouteHint hint = buildRouteHintForLocalNotification(ctx, cl, origTag, origId, notification);
                if (NotificationEnhancer.isPrivacyMaskedWithoutTarget(notification, hint)) {
                    return chain.proceed();
                }

                String displayTarget = PeerCache.normalizeTitle(
                        !TextUtils.isEmpty(hint.title) ? hint.title : NotificationEnhancer.extractNotificationTitle(notification)
                );

                StatusBarNotification[] activeSnapshot = snapshotActiveNotifications(ctx);
                String convKey = buildConvKey(hint.peerUid, displayTarget);
                bumpConvPostGen(convKey);

                boolean trySdk = !TextUtils.isEmpty(convKey) && AstraIslandBridge.canAttemptSdkPublish(ctx);
                Integer existingSdkNotifId = trySdk ? AstraIslandBridge.getActiveConversationNotifId(convKey) : null;
                boolean reusedActiveNotifId = false;
                int freshId;
                if (existingSdkNotifId != null && existingSdkNotifId > 0) {
                    freshId = existingSdkNotifId;
                    if (activeSnapshot != null) {
                        for (StatusBarNotification sbn : activeSnapshot) {
                            if (sbn != null && sbn.getTag() == null && sbn.getId() == freshId) {
                                reusedActiveNotifId = true;
                                break;
                            }
                        }
                    }
                } else {
                    freshId = nextRotatedNotifId(activeSnapshot);
                }

                hint.notifTag = null;
                hint.notifId = freshId;

                boolean enhanced = NotificationEnhancer.attachDirectReplyActions(
                        ctx, hostPkg, staticReceiver, notification, hint
                );
                if (!enhanced) {
                    return chain.proceed();
                }

                boolean sdkAccepted = false;
                if (trySdk) {
                    String cleanBody = NotificationEnhancer.extractNotificationText(notification);
                    sdkAccepted = AstraIslandBridge.tryPublishMessage(
                            ctx, convKey, freshId, displayTarget, cleanBody, notification, hint
                    );
                }

                if (!sdkAccepted && reusedActiveNotifId) {
                    // SDK 投送未接管（例如宿主未开启外部应用接入），回退到全新旋转通知 ID 链路
                    freshId = nextRotatedNotifId(activeSnapshot);
                    hint.notifTag = null;
                    hint.notifId = freshId;
                    NotificationEnhancer.stripStaleInjectedExtras(notification);
                    if (!NotificationEnhancer.attachDirectReplyActions(ctx, hostPkg, staticReceiver, notification, hint)) {
                        return chain.proceed();
                    }
                }

                List<TagId> supersededList = collectSupersededConversationNotifications(
                        activeSnapshot, convKey, hint.chatType, hint.peerUid, displayTarget, freshId
                );
                recordRotatedNotification(origTag, origId, convKey, freshId);

                Object[] newArgs = args.toArray(new Object[0]);
                if (tagIdx >= 0) {
                    newArgs[tagIdx] = null;
                }
                newArgs[idIdx] = freshId;

                // Post freshId FIRST (active count 1 -> 2, NEVER dropping to 0!), then cancel
                // superseded IDs 95ms later after SystemUI finishes RowContentBindStage inflation (2 -> 1).
                IN_NOTIFY_PIPELINE.set(Boolean.TRUE);
                Object res;
                try {
                    res = chain.proceed(newArgs);
                } finally {
                    IN_NOTIFY_PIPELINE.remove();
                }

                if (!supersededList.isEmpty()) {
                    scheduleSupersededCancelAfterHandover(ctx, convKey, supersededList, freshId);
                }
                return res;
            }
        };

        for (String mName : new String[]{"notify", "notifyAsUser"}) {
            try {
                HookCompat.hookAllMethodsIntercept(NotificationManager.class, mName, notifyInterceptor);
            } catch (Throwable ignored) {
            }
        }

        Class<?> inmProxyCls = HookCompat.findClassIfExists(
                "android.app.INotificationManager$Stub$Proxy",
                ClassLoader.getSystemClassLoader()
        );
        if (inmProxyCls == null) {
            try {
                Method getSvc = NotificationManager.class.getDeclaredMethod("getService");
                getSvc.setAccessible(true);
                Object svc = getSvc.invoke(null);
                if (svc != null) {
                    inmProxyCls = svc.getClass();
                }
            } catch (Throwable ignored) {
            }
        }
        if (inmProxyCls != null) {
            for (String binderMethod : new String[]{"enqueueNotificationWithTag", "enqueueNotification"}) {
                try {
                    HookCompat.hookAllMethodsIntercept(inmProxyCls, binderMethod, notifyInterceptor);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static ReplyProtocol.RouteHint buildRouteHintForLocalNotification(Context ctx,
                                                                              ClassLoader cl,
                                                                              String tag,
                                                                              int id,
                                                                              Notification n) {
        // Strip any pre-existing com.nacht.zero.* keys FIRST so reused NotificationCompat.Builders
        // can NEVER carry Person A's EXTRA_PEER_UID onto Person B's fresh notification!
        ReplyProtocol.RouteHint priorMeta = NotificationEnhancer.stripStaleInjectedExtras(n);

        ReplyProtocol.RouteHint hint = new ReplyProtocol.RouteHint();
        hint.notifTag = tag;
        hint.notifId = id;
        hint.title = NotificationEnhancer.extractNotificationTitle(n);

        Intent clickIntent = PeerCache.lookupPendingIntent(n.contentIntent);
        if (clickIntent != null) {
            ReplyProtocol.RouteHint clickOnly = new ReplyProtocol.RouteHint();
            PeerCache.populateHintFromClickIntent(clickIntent, clickOnly);
            if (clickOnly.hasDirectTarget()) {
                if (TextUtils.isEmpty(hint.peerUid) && !TextUtils.isEmpty(clickOnly.peerUid)) {
                    hint.peerUid = clickOnly.peerUid;
                    hint.directVerified = true;
                }
                if (TextUtils.isEmpty(hint.peerUin) && !TextUtils.isEmpty(clickOnly.peerUin)) {
                    hint.peerUin = clickOnly.peerUin;
                    hint.directVerified = true;
                }
                if (hint.chatType == ReplyProtocol.NT_CHAT_UNKNOWN && clickOnly.chatType != ReplyProtocol.NT_CHAT_UNKNOWN) {
                    hint.chatType = clickOnly.chatType;
                }
            }
        }

        PeerCache.populateHintFromNotificationMeta(n, hint);

        // Only allow same-title carry-over if fresh clickIntent & fresh metadata had no target AND title matches verbatim
        if (priorMeta != null && !hint.hasDirectTarget() && !TextUtils.isEmpty(priorMeta.title)
                && PeerCache.exactNormalizedTitleMatch(hint.title, priorMeta.title)) {
            if (TextUtils.isEmpty(hint.peerUid)) hint.peerUid = priorMeta.peerUid;
            if (TextUtils.isEmpty(hint.peerUin)) hint.peerUin = priorMeta.peerUin;
            if (hint.chatType == ReplyProtocol.NT_CHAT_UNKNOWN) hint.chatType = priorMeta.chatType;
            if (TextUtils.isEmpty(hint.guildId)) hint.guildId = priorMeta.guildId;
            hint.directVerified = priorMeta.directVerified;
        }

        if (TextUtils.isEmpty(hint.peerUid) && !TextUtils.isEmpty(hint.peerUin)) {
            if (hint.chatType == ReplyProtocol.NT_CHAT_GROUP || hint.chatType == ReplyProtocol.NT_CHAT_DISCUSS) {
                hint.peerUid = hint.peerUin;
                hint.directVerified = true;
            } else {
                String uid = PeerCache.lookupUidByUin(ctx, hint.peerUin);
                if (TextUtils.isEmpty(uid) && sMainClassLoader != null) {
                    uid = NtKernelBridge.convertUinToUidFast(cl, hint.peerUin);
                    if (!TextUtils.isEmpty(uid)) {
                        PeerCache.recordPeer(ctx, ReplyProtocol.NT_CHAT_C2C, uid, hint.peerUin, "", hint.title);
                    }
                }
                if (!TextUtils.isEmpty(uid)) {
                    hint.peerUid = uid;
                    hint.directVerified = true;
                    if (hint.chatType == ReplyProtocol.NT_CHAT_UNKNOWN) {
                        hint.chatType = uid.startsWith("u_") ? ReplyProtocol.NT_CHAT_C2C : ReplyProtocol.NT_CHAT_GROUP;
                    }
                }
            }
        }

        boolean isGenericSummary = NotificationEnhancer.isGenericAppOrMultiConvSummary(n);

        // Fail-closed title lookup: ONLY populate hint.peerUid when exactly 1 unambiguous peer owns this title!
        // Zero 3.5s recency blind-guessing; if >= 2 peers share the title, defer to live unread disambiguation.
        if (!isGenericSummary && TextUtils.isEmpty(hint.peerUid) && !TextUtils.isEmpty(hint.title)) {
            PeerCache.TitleLookupResult tRes = PeerCache.lookupUnambiguousByTitle(
                    hint.title, hint.chatType, 24 * 60 * 60 * 1000L
            );
            if (tRes != null && !tRes.ambiguous && tRes.peer != null && !TextUtils.isEmpty(tRes.peer.peerUid)) {
                hint.peerUid = tRes.peer.peerUid;
                if (TextUtils.isEmpty(hint.peerUin)) hint.peerUin = tRes.peer.peerUin;
                if (hint.chatType == ReplyProtocol.NT_CHAT_UNKNOWN) hint.chatType = tRes.peer.chatType;
                hint.guildId = tRes.peer.guildId;
            }
        }

        if (clickIntent != null) {
            ReplyProtocol.RouteHint verifyClick = new ReplyProtocol.RouteHint();
            PeerCache.populateHintFromClickIntent(clickIntent, verifyClick);
            if (verifyClick.hasDirectTarget()) {
                PeerCache.recordDirectChatIntent(hint.peerUid, hint.title, clickIntent);
            }
        }

        return hint;
    }

    private static boolean hookSingleStaticReceiverClass(final ClassLoader cl, final String clsName) {
        if (cl == null || TextUtils.isEmpty(clsName)) return false;
        try {
            Class<?> rcvCls = cl.loadClass(clsName);
            Method onReceive = findDeclaringOnReceive(rcvCls);
            if (onReceive != null && HOOKED_ON_RECEIVE_METHODS.add(onReceive)) {
                HookCompat.hookIntercept(onReceive, new XposedInterface.Hooker() {
                    @Override
                    public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        Object thisObj = chain.getThisObject();
                        if (thisObj instanceof SilentReplyReceiver) {
                            return chain.proceed();
                        }
                        List<Object> args = chain.getArgs();
                        if (args == null || args.size() < 2 || !(args.get(1) instanceof Intent)) {
                            return chain.proceed();
                        }
                        final Intent intent = (Intent) args.get(1);
                        final String op = intent.getStringExtra(ReplyProtocol.EXTRA_OP);
                        if (!ReplyProtocol.isSupportedOp(op)) {
                            return chain.proceed();
                        }

                        final Context rcvCtx = (args.get(0) instanceof Context)
                                ? ((Context) args.get(0)).getApplicationContext()
                                : resolveActiveContext();
                        if (isTargetUserMatched(intent)) {
                            if (IpcAuth.verifyIncomingBroadcast(rcvCtx, intent)) {
                                final BroadcastReceiver receiver = (thisObj instanceof BroadcastReceiver)
                                        ? (BroadcastReceiver) thisObj
                                        : null;
                                ClassLoader bestCl = resolveBestQqClassLoader(cl, rcvCtx);
                                HookCompat.log(TAG + "StaticReceiver hook intercepted op=" + op + " on " + clsName);
                                dispatchSilentOperation(receiver, rcvCtx, bestCl, intent, op);
                            } else if (IpcAuth.hasTrustedTokenOnly(intent) && ReplyProtocol.OP_REPLY.equals(op)) {
                                resetNotificationSpinnerOnFailure(
                                        rcvCtx,
                                        intent.getStringExtra(ReplyProtocol.EXTRA_NOTIF_TAG),
                                        intent.getIntExtra(ReplyProtocol.EXTRA_NOTIF_ID, 0)
                                );
                                showFailureToast(rcvCtx, "旧通知凭据已失效，请点开 QQ 会话回复");
                            }
                        }
                        return null;
                    }
                });
            }
            return onReceive != null;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void hookStaticReceiversFallback(Context ctx, final ClassLoader cl, final String hostPkg) {
        if (ctx == null || cl == null || !isRealQqClassLoader(cl) || STATIC_RECEIVERS_FALLBACK_DONE.get()) return;
        List<ActivityInfo> receivers = ReceiverResolver.findMainProcessStaticReceivers(ctx, hostPkg);
        if (receivers.isEmpty()) return;
        int limit = Math.min(12, receivers.size());
        boolean primaryConfirmed = false;
        for (int i = 0; i < limit; i++) {
            String clsName = receivers.get(i).name;
            if (hookSingleStaticReceiverClass(cl, clsName) && i == 0) {
                primaryConfirmed = true;
            }
        }
        if (primaryConfirmed) {
            STATIC_RECEIVERS_FALLBACK_DONE.set(true);
        }
    }

    private static Method findDeclaringOnReceive(Class<?> cls) {
        Class<?> cur = cls;
        while (cur != null && cur != Object.class && cur != BroadcastReceiver.class) {
            try {
                Method m = cur.getDeclaredMethod("onReceive", Context.class, Intent.class);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) {
                cur = cur.getSuperclass();
            }
        }
        return null;
    }

    private static String computeNotifOpGateKey(Intent intent, String op) {
        if (intent == null || TextUtils.isEmpty(op)) return "";
        int notifId = intent.getIntExtra(ReplyProtocol.EXTRA_NOTIF_ID, 0);
        int cardSeq = intent.getIntExtra(ReplyProtocol.EXTRA_CARD_SEQ, 0);
        if (notifId == 0 && cardSeq == 0) return "";
        String cardKey = cardSeq != 0 ? ("seq:" + cardSeq) : ("id:" + notifId);
        if (ReplyProtocol.OP_REPLY.equals(op)) {
            String text = extractReplyTextRobust(intent);
            if (text == null || text.trim().isEmpty()) return "";
            return "reply|" + cardKey + "|" + text.trim();
        }
        if (ReplyProtocol.OP_MARK_READ.equals(op)) {
            return "read|" + cardKey;
        }
        return "";
    }

    private static boolean isGateAlreadyCompleted(String gateKey) {
        if (TextUtils.isEmpty(gateKey)) return false;
        synchronized (DEDUP_LOCK) {
            Long existing = NOTIF_OP_GATES.get(gateKey);
            return existing != null && existing > 0L;
        }
    }

    private static boolean tryAcquireNotifOpGate(String gateKey) {
        if (TextUtils.isEmpty(gateKey)) return true;
        long now = SystemClock.elapsedRealtime();
        synchronized (DEDUP_LOCK) {
            Long existing = NOTIF_OP_GATES.get(gateKey);
            if (existing != null) {
                if (existing == -1L || (now - existing) < 30_000L) {
                    return false;
                }
            }
            NOTIF_OP_GATES.put(gateKey, -1L);
            return true;
        }
    }

    private static void completeOrReleaseNotifOpGate(String gateKey, boolean keepLockedAsCompleted) {
        if (TextUtils.isEmpty(gateKey)) return;
        synchronized (DEDUP_LOCK) {
            if (keepLockedAsCompleted) {
                NOTIF_OP_GATES.put(gateKey, SystemClock.elapsedRealtime());
            } else {
                NOTIF_OP_GATES.remove(gateKey);
            }
        }
    }

    private static void dispatchSilentOperation(BroadcastReceiver receiver,
                                                final Context ctx,
                                                final ClassLoader cl,
                                                final Intent intent,
                                                final String op) {
        final String opGateKey = computeNotifOpGateKey(intent, op);
        if (!tryAcquireNotifOpGate(opGateKey)) {
            HookCompat.log(TAG + "Blocked duplicate card dispatch at gate op=" + op);
            if (isGateAlreadyCompleted(opGateKey)) {
                // Card operation already succeeded earlier; ensure stale card spinner retracts cleanly
                cancelHostNotification(
                        ctx,
                        intent.getStringExtra(ReplyProtocol.EXTRA_NOTIF_TAG),
                        intent.getIntExtra(ReplyProtocol.EXTRA_NOTIF_ID, 0),
                        intent.getIntExtra(ReplyProtocol.EXTRA_CHAT_TYPE, ReplyProtocol.NT_CHAT_UNKNOWN),
                        intent.getStringExtra(ReplyProtocol.EXTRA_PEER_UID),
                        intent.getStringExtra(ReplyProtocol.EXTRA_TITLE)
                );
            }
            return;
        }

        BroadcastReceiver.PendingResult pending = null;
        try {
            if (receiver != null) {
                pending = receiver.goAsync();
            }
        } catch (Throwable ignored) {
        }

        final BroadcastReceiver.PendingResult asyncHandle = pending;
        final AtomicBoolean finished = new AtomicBoolean(false);
        final Runnable safeFinish = new Runnable() {
            @Override
            public void run() {
                if (asyncHandle != null && finished.compareAndSet(false, true)) {
                    try {
                        asyncHandle.finish();
                    } catch (Throwable ignored) {
                    }
                }
            }
        };

        if (asyncHandle != null) {
            TIMER_HANDLER.postDelayed(safeFinish, MAX_GO_ASYNC_HOLD_MS);
        }

        final Intent intentSnapshot = new Intent(intent);
        if (intent.getClipData() != null) {
            intentSnapshot.setClipData(intent.getClipData());
        }

        REPLY_WORKER.execute(new Runnable() {
            @Override
            public void run() {
                boolean completedOrEnqueued = false;
                try {
                    completedOrEnqueued = executeOperationSync(
                            ctx != null ? ctx : resolveActiveContext(), cl, intentSnapshot, op
                    );
                } catch (Throwable t) {
                    HookCompat.log(TAG + "executeOperationSync error: " + t, t);
                    showFailureToast(ctx, "回包异常：" + t.getClass().getSimpleName());
                } finally {
                    completeOrReleaseNotifOpGate(opGateKey, completedOrEnqueued);
                    safeFinish.run();
                    releaseSystemColdHoldQuietly(ctx != null ? ctx : resolveActiveContext());
                }
            }
        });
    }

    private static void releaseSystemColdHoldQuietly(Context ctx) {
        if (ctx == null || Build.VERSION.SDK_INT < 26) return;
        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.getNotificationChannel(ReplyProtocol.RELEASE_HOLD_CHANNEL_ID);
            }
        } catch (Throwable ignored) {
        }
    }

    private static String extractReplyTextRobust(Intent intent) {
        if (intent == null) return null;
        try {
            Bundle remoteResults = RemoteInput.getResultsFromIntent(intent);
            if (remoteResults != null) {
                CharSequence cs = remoteResults.getCharSequence(ReplyProtocol.REMOTE_INPUT_KEY);
                if (!TextUtils.isEmpty(cs)) {
                    return cs.toString();
                }
                for (String k : remoteResults.keySet()) {
                    CharSequence alt = remoteResults.getCharSequence(k);
                    if (!TextUtils.isEmpty(alt)) {
                        return alt.toString();
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            CharSequence direct = intent.getCharSequenceExtra(ReplyProtocol.REMOTE_INPUT_KEY);
            if (!TextUtils.isEmpty(direct)) {
                return direct.toString();
            }
            Bundle resultsBundle = intent.getBundleExtra("android.remoteinput.resultsData");
            if (resultsBundle != null) {
                CharSequence cs = resultsBundle.getCharSequence(ReplyProtocol.REMOTE_INPUT_KEY);
                if (!TextUtils.isEmpty(cs)) {
                    return cs.toString();
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            ClipData clip = intent.getClipData();
            if (clip != null && clip.getItemCount() > 0) {
                Intent clipIntent = clip.getItemAt(0).getIntent();
                if (clipIntent != null && clipIntent.getExtras() != null) {
                    Object nested = clipIntent.getExtras().get("android.remoteinput.resultsData");
                    if (nested instanceof Bundle) {
                        CharSequence cs = ((Bundle) nested).getCharSequence(ReplyProtocol.REMOTE_INPUT_KEY);
                        if (!TextUtils.isEmpty(cs)) {
                            return cs.toString();
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static boolean checkAndRecordRapidSendDedup(String sendKey) {
        if (TextUtils.isEmpty(sendKey)) return false;
        long now = SystemClock.elapsedRealtime();
        synchronized (DEDUP_LOCK) {
            if (sendKey.equals(sLastSentKey) && (now - sLastSentAtMs) < RAPID_SEND_DEDUP_WINDOW_MS) {
                return true;
            }
            sLastSentKey = sendKey;
            sLastSentAtMs = now;
            return false;
        }
    }

    private static void refreshRapidSendDedupOnComplete(String sendKey) {
        synchronized (DEDUP_LOCK) {
            sLastSentKey = sendKey;
            sLastSentAtMs = SystemClock.elapsedRealtime();
        }
    }

    private static void clearRapidSendDedup(String sendKey) {
        synchronized (DEDUP_LOCK) {
            if (Objects.equals(sendKey, sLastSentKey)) {
                sLastSentKey = "";
                sLastSentAtMs = 0L;
            }
        }
    }

    private static boolean executeOperationSync(Context ctx, ClassLoader cl, Intent intent, String op) {
        ClassLoader activeCl = resolveBestQqClassLoader(cl, ctx);
        NtKernelBridge.attachClassLoader(ctx, activeCl);

        String replyText = null;
        if (ReplyProtocol.OP_REPLY.equals(op)) {
            String rawReply = extractReplyTextRobust(intent);
            if (rawReply == null || rawReply.trim().isEmpty()) {
                int failNotifId = intent.getIntExtra(ReplyProtocol.EXTRA_NOTIF_ID, 0);
                String failNotifTag = intent.getStringExtra(ReplyProtocol.EXTRA_NOTIF_TAG);
                resetNotificationSpinnerOnFailure(ctx, failNotifTag, failNotifId);
                if (rawReply != null) {
                    showFailureToast(ctx, "回复内容不能为空");
                }
                return false;
            }
            replyText = rawReply;
        }

        ReplyProtocol.RouteHint hint = new ReplyProtocol.RouteHint();
        hint.chatType = intent.getIntExtra(ReplyProtocol.EXTRA_CHAT_TYPE, ReplyProtocol.NT_CHAT_UNKNOWN);
        hint.peerUid = intent.getStringExtra(ReplyProtocol.EXTRA_PEER_UID);
        hint.peerUin = intent.getStringExtra(ReplyProtocol.EXTRA_PEER_UIN);
        hint.guildId = intent.getStringExtra(ReplyProtocol.EXTRA_GUILD_ID);
        hint.title = intent.getStringExtra(ReplyProtocol.EXTRA_TITLE);
        hint.notifTag = intent.getStringExtra(ReplyProtocol.EXTRA_NOTIF_TAG);
        hint.notifId = intent.getIntExtra(ReplyProtocol.EXTRA_NOTIF_ID, 0);
        hint.directVerified = intent.getBooleanExtra(ReplyProtocol.EXTRA_DIRECT_VERIFIED, false);

        if (!NtKernelBridge.awaitKernelReady(activeCl, ReplyProtocol.COLD_WAKE_TIMEOUT_MS)) {
            if (ReplyProtocol.OP_REPLY.equals(op)) {
                resetNotificationSpinnerOnFailure(ctx, hint.notifTag, hint.notifId);
            }
            showFailureToast(ctx, "QQ 尚未完成登录或初始化，请点开一次 QQ 后重试");
            return false;
        }

        NtKernelBridge.ResolveResult resolved = NtKernelBridge.resolveNtContact(ctx, activeCl, hint);
        if (resolved.contact == null) {
            HookCompat.log(TAG + "Contact resolve blocked/failed: code=" + resolved.diag);
            if (ReplyProtocol.OP_REPLY.equals(op)) {
                resetNotificationSpinnerOnFailure(ctx, hint.notifTag, hint.notifId);
            }
            if (ReplyProtocol.ERR_AMBIGUOUS_TITLE.equals(resolved.diag)) {
                showFailureToast(ctx, "检测到重名会话，为防发错人已拦截，请点开会话回复");
            } else if (ReplyProtocol.ERR_TYPE_UID_MISMATCH.equals(resolved.diag)
                    || ReplyProtocol.ERR_SELF_UID_GUARD.equals(resolved.diag)) {
                showFailureToast(ctx, "会话身份校验未通过，为防发错已安全拦截");
            } else {
                showFailureToast(ctx, "未能唯一确认会话目标，为防发错请点开 QQ 回复");
            }
            return false;
        }

        String contactKey = NtKernelBridge.describeContactKey(resolved.contact);
        String resolvedPeerUid = extractPeerUidFromKey(contactKey, hint.peerUid);
        int resolvedChatType = extractChatTypeFromKey(contactKey, hint.chatType);

        if (ReplyProtocol.OP_REPLY.equals(op)) {
            String dedupKey = contactKey + "|" + replyText.trim();
            if (checkAndRecordRapidSendDedup(dedupKey)) {
                HookCompat.log(TAG + "Ignored duplicate rapid send within 2500ms window");
                return true;
            }
            NtKernelBridge.SendResult res = NtKernelBridge.sendTextReply(activeCl, resolved.contact, replyText);
            if (res.success) {
                refreshRapidSendDedupOnComplete(dedupKey);
                // Retract AstraIsland notification IMMEDIATELY upon send completion before awaiting mark-read IPC!
                cancelHostNotification(ctx, hint.notifTag, hint.notifId, resolvedChatType, resolvedPeerUid, hint.title);
                NtKernelBridge.markConversationRead(activeCl, resolved.contact);
                if (res.inFlightEnqueued) {
                    showFailureToast(ctx, "网络较慢，消息已入队交由 QQ 后台发送");
                }
                return true;
            } else {
                clearRapidSendDedup(dedupKey);
                resetNotificationSpinnerOnFailure(ctx, hint.notifTag, hint.notifId);
                HookCompat.log(TAG + "sendTextReply rejected: " + res.detail);
                showFailureToast(ctx, "发送未成功（" + res.detail + "），请点开 QQ 会话重发");
                return false;
            }
        } else if (ReplyProtocol.OP_MARK_READ.equals(op)) {
            cancelHostNotification(ctx, hint.notifTag, hint.notifId, resolvedChatType, resolvedPeerUid, hint.title);
            NtKernelBridge.markConversationRead(activeCl, resolved.contact);
            return true;
        }
        return false;
    }

    private static int extractChatTypeFromKey(String contactKey, int fallbackType) {
        if (!TextUtils.isEmpty(contactKey)) {
            int first = contactKey.indexOf(':');
            if (first > 0) {
                try {
                    int parsed = Integer.parseInt(contactKey.substring(0, first).trim());
                    if (parsed > 0) return parsed;
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return fallbackType;
    }

    private static String extractPeerUidFromKey(String contactKey, String fallbackUid) {
        if (!TextUtils.isEmpty(contactKey)) {
            int first = contactKey.indexOf(':');
            int second = first >= 0 ? contactKey.indexOf(':', first + 1) : -1;
            if (first >= 0 && second > first + 1) {
                return contactKey.substring(first + 1, second);
            }
        }
        return fallbackUid == null ? "" : fallbackUid;
    }

    private static void showFailureToast(final Context ctx, final String reason) {
        final Context targetCtx = ctx != null ? ctx : resolveActiveContext();
        if (targetCtx == null || TextUtils.isEmpty(reason)) return;
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override
            public void run() {
                try {
                    Toast.makeText(targetCtx, "Nacht·零：" + reason, Toast.LENGTH_LONG).show();
                } catch (Throwable ignored) {
                }
            }
        });
    }

    private static void resetNotificationSpinnerOnFailure(Context ctx, String tag, int id) {
        Context targetCtx = ctx != null ? ctx : resolveActiveContext();
        if (targetCtx == null) return;
        try {
            NotificationManager nm = (NotificationManager) targetCtx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            StatusBarNotification[] active = nm.getActiveNotifications();
            if (active == null) return;
            for (StatusBarNotification sbn : active) {
                if (sbn != null && sbn.getId() == id && Objects.equals(sbn.getTag(), tag)) {
                    Notification existing = sbn.getNotification();
                    if (existing != null) {
                        existing.flags |= Notification.FLAG_ONLY_ALERT_ONCE;
                        if (existing.extras != null) {
                            existing.extras.putBoolean(ReplyProtocol.EXTRA_ISLAND_ENHANCED, true);
                            existing.extras.putBoolean(ReplyProtocol.EXTRA_SYS_UPGRADED_V6, true);
                        }
                        IN_NOTIFY_PIPELINE.set(Boolean.TRUE);
                        try {
                            if (tag != null) {
                                nm.notify(tag, id, existing);
                            } else {
                                nm.notify(id, existing);
                            }
                        } finally {
                            IN_NOTIFY_PIPELINE.remove();
                        }
                    }
                    break;
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static void cancelHostNotification(Context ctx,
                                               String tag,
                                               int id,
                                               int resolvedChatType,
                                               String resolvedPeerUid,
                                               String hintTitle) {
        Context targetCtx = ctx != null ? ctx : resolveActiveContext();
        if (targetCtx == null) return;

        String mappedConv = removeRotatedConvMapping(id);
        String convKey = !TextUtils.isEmpty(mappedConv) ? mappedConv : buildConvKey(resolvedPeerUid, hintTitle);
        if (!TextUtils.isEmpty(convKey)) {
            bumpConvPostGen(convKey);
        }
        AstraIslandBridge.endByConversation(convKey, resolvedPeerUid, PeerCache.normalizeTitle(hintTitle));

        Set<Integer> extraTrackedIds = null;
        if (!TextUtils.isEmpty(convKey)) {
            extraTrackedIds = ACTIVE_ROTATED_BY_CONV.remove(convKey);
        }

        try {
            NotificationManager nm = (NotificationManager) targetCtx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;

            String normTargetTitle = PeerCache.normalizeTitle(hintTitle);
            if (NotificationEnhancer.isGenericAppTitle(normTargetTitle)) {
                normTargetTitle = "";
            }
            String canonGroupOrPeerTitle = PeerCache.lookupPrimaryTitleByUid(resolvedPeerUid);
            for (String legacyT : new String[]{normTargetTitle, canonGroupOrPeerTitle, PeerCache.extractGroupBaseCandidate(normTargetTitle)}) {
                if (!TextUtils.isEmpty(legacyT)) {
                    Set<Integer> tSet = ACTIVE_ROTATED_BY_CONV.remove("title:" + legacyT);
                    if (tSet != null) {
                        synchronized (tSet) {
                            for (Integer tid : tSet) {
                                if (tid != null) removeRotatedConvMapping(tid);
                            }
                        }
                    }
                }
            }

            StatusBarNotification[] activeBefore = null;
            try {
                activeBefore = nm.getActiveNotifications();
            } catch (Throwable ignored) {
            }

            INTERNAL_CANCEL_GUARD.set(Boolean.TRUE);
            try {
                if (tag != null) {
                    nm.cancel(tag, id);
                } else {
                    nm.cancel(id);
                }

                if (extraTrackedIds != null) {
                    Integer[] trackedSnap;
                    synchronized (extraTrackedIds) {
                        trackedSnap = extraTrackedIds.toArray(new Integer[0]);
                    }
                    for (Integer extraId : trackedSnap) {
                        if (extraId == null || extraId == id) continue;
                        removeRotatedConvMapping(extraId);
                        try {
                            nm.cancel(null, extraId);
                        } catch (Throwable ignored) {
                        }
                    }
                }

                if (activeBefore == null || activeBefore.length == 0) {
                    return;
                }

                Set<String> touchedGroupKeys = new HashSet<>();
                Set<String> touchedGroupNames = new HashSet<>();
                Set<String> cancelledKeys = new HashSet<>();
                cancelledKeys.add((tag == null ? "" : tag) + "#" + id);

                for (StatusBarNotification sbn : activeBefore) {
                    if (sbn == null) continue;
                    Notification n = sbn.getNotification();
                    if (n == null) continue;

                    boolean isPrimary = (sbn.getId() == id && Objects.equals(sbn.getTag(), tag));
                    boolean isSameConversation = false;
                    if (!isPrimary) {
                        String sbnUid = n.extras != null ? n.extras.getString(ReplyProtocol.EXTRA_PEER_UID, "") : "";
                        if (!TextUtils.isEmpty(resolvedPeerUid) && !TextUtils.isEmpty(sbnUid)) {
                            isSameConversation = resolvedPeerUid.equals(sbnUid);
                        } else if (!TextUtils.isEmpty(normTargetTitle)) {
                            int sbnType = n.extras != null
                                    ? n.extras.getInt(ReplyProtocol.EXTRA_CHAT_TYPE, ReplyProtocol.NT_CHAT_UNKNOWN)
                                    : ReplyProtocol.NT_CHAT_UNKNOWN;
                            boolean typeOk = (resolvedChatType == ReplyProtocol.NT_CHAT_UNKNOWN
                                    || sbnType == ReplyProtocol.NT_CHAT_UNKNOWN
                                    || resolvedChatType == sbnType);
                            if (typeOk) {
                                String sbnNormTitle = PeerCache.normalizeTitle(NotificationEnhancer.extractNotificationTitle(n));
                                boolean groupCtx = (resolvedChatType == ReplyProtocol.NT_CHAT_GROUP
                                        || resolvedChatType == ReplyProtocol.NT_CHAT_DISCUSS
                                        || sbnType == ReplyProtocol.NT_CHAT_GROUP
                                        || sbnType == ReplyProtocol.NT_CHAT_DISCUSS);
                                if (normTargetEquals(sbnNormTitle, normTargetTitle)
                                        || (!TextUtils.isEmpty(canonGroupOrPeerTitle) && normTargetEquals(sbnNormTitle, canonGroupOrPeerTitle))
                                        || (groupCtx && PeerCache.sameGroupNotificationTitles(sbnNormTitle, normTargetTitle, canonGroupOrPeerTitle))) {
                                    isSameConversation = true;
                                }
                            }
                        }
                    }

                    if (isPrimary || isSameConversation) {
                        if (!TextUtils.isEmpty(sbn.getGroupKey())) {
                            touchedGroupKeys.add(sbn.getGroupKey());
                        }
                        if (!TextUtils.isEmpty(n.getGroup())) {
                            touchedGroupNames.add(n.getGroup());
                        }
                        if (!isPrimary) {
                            removeRotatedConvMapping(sbn.getId());
                            if (sbn.getTag() != null) {
                                nm.cancel(sbn.getTag(), sbn.getId());
                            } else {
                                nm.cancel(sbn.getId());
                            }
                            cancelledKeys.add((sbn.getTag() == null ? "" : sbn.getTag()) + "#" + sbn.getId());
                        }
                    }
                }

                if (!touchedGroupKeys.isEmpty() || !touchedGroupNames.isEmpty()) {
                    int remainingChildren = 0;
                    List<StatusBarNotification> groupSummaries = new ArrayList<>();
                    for (StatusBarNotification sbn : activeBefore) {
                        if (sbn == null) continue;
                        String key = (sbn.getTag() == null ? "" : sbn.getTag()) + "#" + sbn.getId();
                        if (cancelledKeys.contains(key)) continue;

                        Notification n = sbn.getNotification();
                        if (n == null) continue;
                        boolean sameGroup = (!TextUtils.isEmpty(sbn.getGroupKey()) && touchedGroupKeys.contains(sbn.getGroupKey()))
                                || (!TextUtils.isEmpty(n.getGroup()) && touchedGroupNames.contains(n.getGroup()));
                        if (!sameGroup) continue;

                        if ((n.flags & (Notification.FLAG_GROUP_SUMMARY | FLAG_AUTOGROUP_SUMMARY_COMPAT)) != 0) {
                            groupSummaries.add(sbn);
                        } else {
                            remainingChildren++;
                        }
                    }
                    if (remainingChildren == 0 && !groupSummaries.isEmpty()) {
                        for (StatusBarNotification summary : groupSummaries) {
                            if (summary.getTag() != null) {
                                nm.cancel(summary.getTag(), summary.getId());
                            } else {
                                nm.cancel(summary.getId());
                            }
                        }
                    }
                }
            } finally {
                INTERNAL_CANCEL_GUARD.remove();
            }
        } catch (Throwable ignored) {
        }
    }

    private static boolean normTargetEquals(String a, String b) {
        return !TextUtils.isEmpty(a) && a.equals(b);
    }

    public static void handleSdkReplyFromIsland(final Context ctx,
                                                final AstraIslandBridge.SessionRecord rec,
                                                final String rawReply) {
        if (rec == null) return;
        REPLY_WORKER.execute(new Runnable() {
            @Override
            public void run() {
                Context activeCtx = ctx != null ? ctx : resolveActiveContext();
                ClassLoader activeCl = resolveBestQqClassLoader(sMainClassLoader, activeCtx);
                NtKernelBridge.attachClassLoader(activeCtx, activeCl);

                if (rawReply == null || rawReply.trim().isEmpty()) {
                    showFailureToast(activeCtx, "回复内容不能为空");
                    AstraIslandBridge.restoreCardAfterFailedReply(rec);
                    return;
                }
                ReplyProtocol.RouteHint hint = rec.hint != null ? rec.hint.copy() : new ReplyProtocol.RouteHint();
                if (TextUtils.isEmpty(hint.title)) {
                    hint.title = rec.sender;
                }

                if (!NtKernelBridge.awaitKernelReady(activeCl, ReplyProtocol.COLD_WAKE_TIMEOUT_MS)) {
                    showFailureToast(activeCtx, "QQ 尚未完成登录或初始化，请点开一次 QQ 后重试");
                    AstraIslandBridge.restoreCardAfterFailedReply(rec);
                    return;
                }

                NtKernelBridge.ResolveResult resolved = NtKernelBridge.resolveNtContact(activeCtx, activeCl, hint);
                if (resolved.contact == null) {
                    if (ReplyProtocol.ERR_AMBIGUOUS_TITLE.equals(resolved.diag)) {
                        showFailureToast(activeCtx, "检测到重名会话，为防发错人已拦截，请点开会话回复");
                    } else if (ReplyProtocol.ERR_TYPE_UID_MISMATCH.equals(resolved.diag)
                            || ReplyProtocol.ERR_SELF_UID_GUARD.equals(resolved.diag)) {
                        showFailureToast(activeCtx, "会话身份校验未通过，为防发错已拦截");
                    } else {
                        showFailureToast(activeCtx, "未能唯一确认会话目标，为防发错请点开 QQ 回复");
                    }
                    AstraIslandBridge.restoreCardAfterFailedReply(rec);
                    return;
                }

                String contactKey = NtKernelBridge.describeContactKey(resolved.contact);
                String resolvedPeerUid = extractPeerUidFromKey(contactKey, hint.peerUid);
                int resolvedChatType = extractChatTypeFromKey(contactKey, hint.chatType);
                String dedupKey = contactKey + "|" + rawReply.trim();
                if (checkAndRecordRapidSendDedup(dedupKey)) {
                    AstraIslandBridge.finishSessionWithOutro(rec.activityId, true, "已发送");
                    cancelHostNotification(activeCtx, null, rec.notifId, resolvedChatType, resolvedPeerUid, hint.title);
                    return;
                }

                NtKernelBridge.SendResult res = NtKernelBridge.sendTextReply(activeCl, resolved.contact, rawReply);
                if (res.success) {
                    refreshRapidSendDedupOnComplete(dedupKey);
                    AstraIslandBridge.finishSessionWithOutro(rec.activityId, true, "已发送");
                    cancelHostNotification(activeCtx, null, rec.notifId, resolvedChatType, resolvedPeerUid, hint.title);
                    NtKernelBridge.markConversationRead(activeCl, resolved.contact);
                    if (res.inFlightEnqueued) {
                        showFailureToast(activeCtx, "网络较慢，消息已入队交由 QQ 后台发送");
                    }
                } else {
                    clearRapidSendDedup(dedupKey);
                    showFailureToast(activeCtx, "发送未成功（" + res.detail + "），请重试或点开会话重发");
                    AstraIslandBridge.restoreCardAfterFailedReply(rec);
                }
            }
        });
    }

    public static void handleSdkMarkReadFromIsland(final Context ctx,
                                                   final AstraIslandBridge.SessionRecord rec) {
        if (rec == null) return;
        REPLY_WORKER.execute(new Runnable() {
            @Override
            public void run() {
                Context activeCtx = ctx != null ? ctx : resolveActiveContext();
                ClassLoader activeCl = resolveBestQqClassLoader(sMainClassLoader, activeCtx);
                NtKernelBridge.attachClassLoader(activeCtx, activeCl);

                ReplyProtocol.RouteHint hint = rec.hint != null ? rec.hint.copy() : new ReplyProtocol.RouteHint();
                if (TextUtils.isEmpty(hint.title)) {
                    hint.title = rec.sender;
                }

                AstraIslandBridge.finishSessionWithOutro(rec.activityId, true, "已标为已读");
                cancelHostNotification(activeCtx, null, rec.notifId, hint.chatType, hint.peerUid, hint.title);

                if (NtKernelBridge.awaitKernelReady(activeCl, ReplyProtocol.COLD_WAKE_TIMEOUT_MS)) {
                    NtKernelBridge.ResolveResult resolved = NtKernelBridge.resolveNtContact(activeCtx, activeCl, hint);
                    if (resolved.contact != null) {
                        String contactKey = NtKernelBridge.describeContactKey(resolved.contact);
                        String resolvedPeerUid = extractPeerUidFromKey(contactKey, hint.peerUid);
                        int resolvedChatType = extractChatTypeFromKey(contactKey, hint.chatType);
                        cancelHostNotification(activeCtx, null, rec.notifId, resolvedChatType, resolvedPeerUid, hint.title);
                        NtKernelBridge.markConversationRead(activeCl, resolved.contact);
                    }
                }
            }
        });
    }
}
