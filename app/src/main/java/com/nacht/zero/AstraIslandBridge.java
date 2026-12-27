package com.nacht.zero;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.os.Bundle;
import android.os.Looper;
import android.os.SystemClock;
import android.service.notification.StatusBarNotification;
import android.text.TextUtils;
import com.astraisland.sdk.Capsule;
import com.astraisland.sdk.CapsuleTrailing;
import com.astraisland.sdk.EndReason;
import com.astraisland.sdk.IslandActivity;
import com.astraisland.sdk.IslandCallback;
import com.astraisland.sdk.IslandClient;
import com.astraisland.sdk.IslandImage;
import com.astraisland.sdk.IslandResult;
import com.astraisland.sdk.LockScreenVisibility;
import com.astraisland.sdk.MessageCard;
import com.astraisland.sdk.Outro;
import com.astraisland.sdk.TextButton;
import io.github.libxposed.api.XposedInterface;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 星河岛官方 SDK 0.2.0（协议 v8）消息卡片投送与交互桥接。
 *
 * 运行在 QQ / TIM 主进程内：
 * 1. 使用 MessageCard + Capsule + 单按钮「标为已读」渲染单行快捷回复卡片；
 * 2. 维护最多 3 个并发会话槽位的 LRU 淘汰，避免第 4 个会话触发 QUOTA_EXCEEDED；
 * 3. 通过 setOwnNotification 关联通知 ID，抑制同源重复通知上岛与系统弹出横幅；
 * 4. 当本机星流宿主未升级协议 v8、外部接入开关关闭或处于离线杀后台态时，自动回退原生 RemoteInput 通知链路。
 */
public final class AstraIslandBridge {
    private AstraIslandBridge() {}

    private static final String TAG = "[NachtZero-SDK] ";
    public static final String ACTION_MARK_READ = "mark_read";

    private static final int MAX_CONCURRENT_SLOTS = 3;
    private static final int MAX_AVATAR_EDGE_PX = 192;
    private static final long RECONNECT_COOLDOWN_MS = 15_000L;
    private static final long SOURCE_REJECT_BACKOFF_MS = 10_000L;
    private static final long HOST_PROTO_CACHE_MS = 20_000L;
    private static final long MAIN_THREAD_WAIT_MS = 65L;
    private static final long BG_THREAD_WAIT_MS = 320L;

    public static final class SessionRecord {
        public final String activityId;
        public final String convKey;
        public volatile int notifId;
        public volatile ReplyProtocol.RouteHint hint;
        public volatile String sender;
        public volatile String text;
        public volatile Bitmap avatar;
        public volatile PendingIntent openIntent;
        public volatile LockScreenVisibility visibility;
        public volatile long postedAt;

        SessionRecord(String activityId, String convKey, int notifId) {
            this.activityId = activityId;
            this.convKey = convKey;
            this.notifId = notifId;
        }
    }

    private static final AtomicBoolean PM_VISIBILITY_HOOKED = new AtomicBoolean(false);
    private static final AtomicBoolean CLIENT_INIT_STARTED = new AtomicBoolean(false);

    private static final Object CLIENT_LOCK = new Object();
    private static volatile Context sAppCtx;
    private static volatile IslandClient sClient;
    private static volatile long sLastConnectAttemptElapsed = 0L;
    private static volatile long sSourceRejectedUntilElapsed = 0L;

    private static volatile int sVerifiedHostProto = -1;
    private static volatile long sHostProtoCheckedElapsed = 0L;

    private static final Object SESSION_LOCK = new Object();
    private static final LinkedHashMap<String, SessionRecord> ACTIVE_SESSIONS =
            new LinkedHashMap<>(8, 0.75f, true);
    private static final ConcurrentHashMap<String, Integer> CONV_NOTIF_IDS =
            new ConcurrentHashMap<>(16);

    private static final ThreadPoolExecutor SDK_WORKER = createSdkWorker();

    private static ThreadPoolExecutor createSdkWorker() {
        ThreadPoolExecutor exec = new ThreadPoolExecutor(
                1, 1, 15L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<Runnable>(),
                new ThreadFactory() {
                    @Override
                    public Thread newThread(Runnable r) {
                        Thread t = new Thread(r, "NachtZero-IslandSdk");
                        t.setDaemon(true);
                        return t;
                    }
                }
        );
        exec.allowCoreThreadTimeOut(true);
        return exec;
    }

    public static void initIfNeeded(Context ctx) {
        if (ctx == null) return;
        Context appCtx = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
        sAppCtx = appCtx;
        installHostVisibilityFallback(appCtx);

        if (CLIENT_INIT_STARTED.compareAndSet(false, true)) {
            synchronized (CLIENT_LOCK) {
                try {
                    sLastConnectAttemptElapsed = SystemClock.elapsedRealtime();
                    IslandClient client = new IslandClient(appCtx);
                    client.setCallback(new SdkCallback());
                    sClient = client;
                    client.connect();
                    HookCompat.log(TAG + "IslandClient initialized sdk=" + IslandClient.SDK_VERSION
                            + " proto=" + IslandClient.PROTOCOL_VERSION);
                } catch (Throwable t) {
                    HookCompat.log(TAG + "IslandClient init error: " + t.getMessage(), t);
                }
            }
            return;
        }

        IslandClient existing = sClient;
        if (existing != null && !existing.isReady()) {
            IslandClient.State st = existing.getState();
            if (st == IslandClient.State.NOT_INSTALLED || st == IslandClient.State.REJECTED) {
                long now = SystemClock.elapsedRealtime();
                if ((now - sLastConnectAttemptElapsed) >= RECONNECT_COOLDOWN_MS) {
                    sLastConnectAttemptElapsed = now;
                    sHostProtoCheckedElapsed = 0L;
                    try {
                        existing.connect();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
    }

    public static boolean canAttemptSdkPublish(Context ctx) {
        initIfNeeded(ctx);
        IslandClient client = sClient;
        if (client == null || !client.isReady()) {
            return false;
        }
        return SystemClock.elapsedRealtime() >= sSourceRejectedUntilElapsed;
    }

    public static Integer getActiveConversationNotifId(String convKey) {
        if (TextUtils.isEmpty(convKey)) return null;
        synchronized (SESSION_LOCK) {
            for (SessionRecord rec : ACTIVE_SESSIONS.values()) {
                if (rec != null && convKey.equals(rec.convKey) && rec.notifId > 0) {
                    return rec.notifId;
                }
            }
        }
        return CONV_NOTIF_IDS.get(convKey);
    }

    public static void rememberConversationNotifId(String convKey, int notifId) {
        if (TextUtils.isEmpty(convKey) || notifId <= 0) return;
        if (CONV_NOTIF_IDS.size() > 128) {
            CONV_NOTIF_IDS.clear();
        }
        CONV_NOTIF_IDS.put(convKey, notifId);
    }

    public static boolean tryPublishMessage(final Context ctx,
                                            final String convKey,
                                            final int ownNotifId,
                                            final String displayTarget,
                                            final String cleanBodyText,
                                            final Notification notification,
                                            final ReplyProtocol.RouteHint hint) {
        if (ctx == null || TextUtils.isEmpty(convKey) || notification == null || hint == null) {
            return false;
        }
        if (!canAttemptSdkPublish(ctx)) {
            return false;
        }

        final String activityId = buildActivityId(convKey);
        final String safeSender = safeNonBlank(displayTarget, "QQ 消息", 96);
        final String safeText = safeNonBlank(cleanBodyText, "[新消息]", 1200);
        final Bitmap safeAvatar = extractSafeAvatarBitmap(ctx, notification);
        final PendingIntent openIntent = notification.contentIntent;
        final LockScreenVisibility lockVis = mapLockScreenVisibility(notification.visibility);
        final ReplyProtocol.RouteHint hintSnapshot = hint.copy();
        hintSnapshot.notifTag = null;
        hintSnapshot.notifId = ownNotifId;

        Callable<Boolean> task = new Callable<Boolean>() {
            @Override
            public Boolean call() {
                return publishOnSdkWorker(
                        activityId,
                        convKey,
                        ownNotifId,
                        safeSender,
                        safeText,
                        safeAvatar,
                        openIntent,
                        lockVis,
                        hintSnapshot
                );
            }
        };

        long waitMs = (Looper.myLooper() == Looper.getMainLooper())
                ? MAIN_THREAD_WAIT_MS
                : BG_THREAD_WAIT_MS;
        try {
            Future<Boolean> future = SDK_WORKER.submit(task);
            Boolean ok = future.get(waitMs, TimeUnit.MILLISECONDS);
            return Boolean.TRUE.equals(ok);
        } catch (Throwable t) {
            HookCompat.log(TAG + "tryPublishMessage fallback to notification path: " + t.getClass().getSimpleName());
            return false;
        }
    }

    private static boolean publishOnSdkWorker(String activityId,
                                              String convKey,
                                              int ownNotifId,
                                              String sender,
                                              String text,
                                              Bitmap avatar,
                                              PendingIntent openIntent,
                                              LockScreenVisibility lockVis,
                                              ReplyProtocol.RouteHint hintSnapshot) {
        IslandClient client = sClient;
        if (client == null || !client.isReady()) {
            return false;
        }

        SessionRecord record;
        boolean existed;
        String evictActivityId = null;
        long monotonicPostedAt = System.currentTimeMillis();

        synchronized (SESSION_LOCK) {
            record = ACTIVE_SESSIONS.get(activityId);
            existed = (record != null);
            if (!existed) {
                if (ACTIVE_SESSIONS.size() >= MAX_CONCURRENT_SLOTS) {
                    Iterator<Map.Entry<String, SessionRecord>> it = ACTIVE_SESSIONS.entrySet().iterator();
                    if (it.hasNext()) {
                        Map.Entry<String, SessionRecord> oldest = it.next();
                        evictActivityId = oldest.getKey();
                        it.remove();
                    }
                }
                record = new SessionRecord(activityId, convKey, ownNotifId);
            } else if (monotonicPostedAt <= record.postedAt) {
                monotonicPostedAt = record.postedAt + 1L;
            }
            record.notifId = ownNotifId;
            record.hint = hintSnapshot;
            record.sender = sender;
            record.text = text;
            if (avatar != null || record.avatar == null) {
                record.avatar = avatar;
            }
            record.openIntent = openIntent;
            record.visibility = lockVis;
            record.postedAt = monotonicPostedAt;
        }

        if (!TextUtils.isEmpty(evictActivityId) && !evictActivityId.equals(activityId)) {
            try {
                client.end(evictActivityId);
            } catch (Throwable ignored) {
            }
        }

        IslandActivity activity = buildIslandActivity(record, true, true);
        if (activity == null) {
            return false;
        }

        IslandResult res = existed ? client.update(activity) : client.start(activity);
        if (res == IslandResult.IMAGE_REJECTED && record.avatar != null) {
            record.avatar = null;
            IslandActivity noAvatarAct = buildIslandActivity(record, true, true);
            if (noAvatarAct != null) {
                res = existed ? client.update(noAvatarAct) : client.start(noAvatarAct);
            }
        }
        if (res == IslandResult.QUOTA_EXCEEDED) {
            evictOneHostSessionOnOverflow(client, activityId);
            res = client.start(activity);
        }

        if (res != null && res.getAccepted()) {
            synchronized (SESSION_LOCK) {
                ACTIVE_SESSIONS.put(activityId, record);
            }
            rememberConversationNotifId(convKey, ownNotifId);
            return true;
        }

        synchronized (SESSION_LOCK) {
            ACTIVE_SESSIONS.remove(activityId);
        }
        if (res == IslandResult.SOURCE_DISABLED
                || res == IslandResult.KIND_DISABLED
                || res == IslandResult.NO_PERMISSION) {
            sSourceRejectedUntilElapsed = SystemClock.elapsedRealtime() + SOURCE_REJECT_BACKOFF_MS;
        }
        HookCompat.log(TAG + "SDK publish not accepted: result=" + res + " id=" + activityId);
        return false;
    }

    private static void evictOneHostSessionOnOverflow(IslandClient client, String keepActivityId) {
        try {
            List<String> mine = client.listMine();
            if (mine == null || mine.isEmpty()) return;
            String victim = null;
            synchronized (SESSION_LOCK) {
                for (String trackedId : ACTIVE_SESSIONS.keySet()) {
                    if (!keepActivityId.equals(trackedId) && mine.contains(trackedId)) {
                        victim = trackedId;
                        break;
                    }
                }
            }
            if (victim == null) {
                for (String liveId : mine) {
                    if (liveId != null && !liveId.equals(keepActivityId)) {
                        victim = liveId;
                        break;
                    }
                }
            }
            if (!TextUtils.isEmpty(victim)) {
                synchronized (SESSION_LOCK) {
                    ACTIVE_SESSIONS.remove(victim);
                }
                client.end(victim);
            }
        } catch (Throwable ignored) {
        }
    }

    private static IslandActivity buildIslandActivity(SessionRecord rec,
                                                      boolean alertOnStart,
                                                      boolean alertOnUpdate) {
        if (rec == null) return null;
        try {
            IslandImage avatarImg = null;
            Bitmap bmp = rec.avatar;
            if (bmp != null && !bmp.isRecycled()) {
                try {
                    avatarImg = IslandImage.picture(bmp);
                } catch (Throwable ignored) {
                    avatarImg = null;
                }
            }

            String capsuleLabel = safeNonBlank(rec.sender, "QQ", 24);
            String singleLinePreview = collapseSingleLine(rec.text);
            String capsulePreview = safeNonBlank(singleLinePreview, "[新消息]", 64);

            Capsule capsule = new Capsule.Builder(avatarImg != null ? avatarImg : IslandImage.appIcon())
                    .setLabel(capsuleLabel)
                    .setTrailing(CapsuleTrailing.text(capsulePreview))
                    .build();

            MessageCard.Builder cardBuilder = new MessageCard.Builder(rec.sender, rec.text)
                    .setReplyEnabled(true)
                    .addButton(new TextButton(ACTION_MARK_READ, "标为已读"));
            if (avatarImg != null) {
                cardBuilder.setAvatar(avatarImg);
            }
            MessageCard card = cardBuilder.build();

            IslandActivity.Builder actBuilder = new IslandActivity.Builder(rec.activityId, capsule, card)
                    .setPostedAt(rec.postedAt > 0L ? rec.postedAt : System.currentTimeMillis())
                    .setAlertOnStart(alertOnStart)
                    .setAlertOnUpdate(alertOnUpdate)
                    .setLockScreenVisibility(rec.visibility != null ? rec.visibility : LockScreenVisibility.PUBLIC);

            if (rec.notifId > 0) {
                actBuilder.setOwnNotification(rec.notifId, null);
            }
            if (rec.openIntent != null) {
                actBuilder.setOpenIntent(rec.openIntent);
            }
            return actBuilder.build();
        } catch (Throwable t) {
            HookCompat.log(TAG + "buildIslandActivity error: " + t.getMessage(), t);
            return null;
        }
    }

    public static void finishSessionWithOutro(final String activityId,
                                              final boolean success,
                                              final String outroText) {
        if (TextUtils.isEmpty(activityId)) return;
        SessionRecord removed;
        synchronized (SESSION_LOCK) {
            removed = ACTIVE_SESSIONS.remove(activityId);
        }
        if (removed != null && !TextUtils.isEmpty(removed.convKey)) {
            CONV_NOTIF_IDS.remove(removed.convKey);
        }
        SDK_WORKER.execute(new Runnable() {
            @Override
            public void run() {
                IslandClient client = sClient;
                if (client == null || !client.isReady()) return;
                try {
                    if (!TextUtils.isEmpty(outroText)) {
                        client.end(activityId, new Outro(success, safeNonBlank(outroText, "已完成", 24)));
                    } else {
                        client.end(activityId);
                    }
                } catch (Throwable ignored) {
                }
            }
        });
    }

    public static void restoreCardAfterFailedReply(final SessionRecord rec) {
        if (rec == null || TextUtils.isEmpty(rec.activityId)) return;
        SDK_WORKER.execute(new Runnable() {
            @Override
            public void run() {
                IslandClient client = sClient;
                if (client == null || !client.isReady()) return;
                try {
                    IslandActivity restored = buildIslandActivity(rec, false, false);
                    if (restored != null) {
                        IslandResult r = client.update(restored);
                        if (r != null && r.getAccepted()) {
                            synchronized (SESSION_LOCK) {
                                if (ACTIVE_SESSIONS.size() < MAX_CONCURRENT_SLOTS
                                        || ACTIVE_SESSIONS.containsKey(rec.activityId)) {
                                    ACTIVE_SESSIONS.put(rec.activityId, rec);
                                }
                            }
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
        });
    }

    public static void endByConversation(final String convKey,
                                         final String peerUid,
                                         final String normTitle) {
        final List<String> toEnd = new ArrayList<>(2);
        synchronized (SESSION_LOCK) {
            Iterator<Map.Entry<String, SessionRecord>> it = ACTIVE_SESSIONS.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<String, SessionRecord> entry = it.next();
                SessionRecord rec = entry.getValue();
                if (rec == null) continue;
                boolean match = false;
                if (!TextUtils.isEmpty(convKey) && convKey.equals(rec.convKey)) {
                    match = true;
                } else if (rec.hint != null) {
                    if (!TextUtils.isEmpty(peerUid) && peerUid.equals(rec.hint.peerUid)) {
                        match = true;
                    } else if (TextUtils.isEmpty(peerUid) && TextUtils.isEmpty(rec.hint.peerUid)
                            && !TextUtils.isEmpty(normTitle)
                            && normTitle.equals(PeerCache.normalizeTitle(rec.sender))) {
                        match = true;
                    }
                }
                if (match) {
                    toEnd.add(rec.activityId);
                    if (!TextUtils.isEmpty(rec.convKey)) {
                        CONV_NOTIF_IDS.remove(rec.convKey);
                    }
                    it.remove();
                }
            }
        }
        if (!TextUtils.isEmpty(convKey)) {
            CONV_NOTIF_IDS.remove(convKey);
        }
        if (toEnd.isEmpty()) return;
        SDK_WORKER.execute(new Runnable() {
            @Override
            public void run() {
                IslandClient client = sClient;
                if (client == null || !client.isReady()) return;
                for (String actId : toEnd) {
                    try {
                        client.end(actId);
                    } catch (Throwable ignored) {
                    }
                }
            }
        });
    }

    public static void endByZeroUnreadBatch(final Set<String> zeroUids,
                                            final Map<String, Integer> unambiguousZeroTitles) {
        final boolean hasUids = zeroUids != null && !zeroUids.isEmpty();
        final boolean hasTitles = unambiguousZeroTitles != null && !unambiguousZeroTitles.isEmpty();
        if (!hasUids && !hasTitles) return;

        final List<String> toEnd = new ArrayList<>();
        synchronized (SESSION_LOCK) {
            if (ACTIVE_SESSIONS.isEmpty()) return;
            long nowWall = System.currentTimeMillis();
            Iterator<Map.Entry<String, SessionRecord>> it = ACTIVE_SESSIONS.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<String, SessionRecord> entry = it.next();
                SessionRecord rec = entry.getValue();
                if (rec == null || (nowWall - rec.postedAt) < 850L) continue;
                String recUid = rec.hint != null ? rec.hint.peerUid : "";
                boolean matched = false;
                if (!TextUtils.isEmpty(recUid)) {
                    matched = hasUids && zeroUids.contains(recUid);
                } else if (hasTitles) {
                    String normSender = PeerCache.normalizeTitle(rec.sender);
                    if (!TextUtils.isEmpty(normSender)) {
                        int recType = rec.hint != null ? rec.hint.chatType : ReplyProtocol.NT_CHAT_UNKNOWN;
                        Integer exactType = unambiguousZeroTitles.get(normSender);
                        if (exactType != null && (recType == ReplyProtocol.NT_CHAT_UNKNOWN || recType == exactType)) {
                            matched = true;
                        }
                    }
                }
                if (matched) {
                    toEnd.add(rec.activityId);
                    if (!TextUtils.isEmpty(rec.convKey)) {
                        CONV_NOTIF_IDS.remove(rec.convKey);
                    }
                    it.remove();
                }
            }
        }
        if (toEnd.isEmpty()) return;
        SDK_WORKER.execute(new Runnable() {
            @Override
            public void run() {
                IslandClient client = sClient;
                if (client == null || !client.isReady()) return;
                for (String actId : toEnd) {
                    try {
                        client.end(actId);
                    } catch (Throwable ignored) {
                    }
                }
            }
        });
    }

    public static void endByNotificationId(int notifId) {
        if (notifId <= 0) return;
        String matchedActId = null;
        synchronized (SESSION_LOCK) {
            Iterator<Map.Entry<String, SessionRecord>> it = ACTIVE_SESSIONS.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<String, SessionRecord> entry = it.next();
                SessionRecord rec = entry.getValue();
                if (rec != null && rec.notifId == notifId) {
                    matchedActId = rec.activityId;
                    if (!TextUtils.isEmpty(rec.convKey)) {
                        CONV_NOTIF_IDS.remove(rec.convKey);
                    }
                    it.remove();
                    break;
                }
            }
        }
        if (matchedActId == null) return;
        final String actIdToEnd = matchedActId;
        SDK_WORKER.execute(new Runnable() {
            @Override
            public void run() {
                IslandClient client = sClient;
                if (client != null && client.isReady()) {
                    try {
                        client.end(actIdToEnd);
                    } catch (Throwable ignored) {
                    }
                }
            }
        });
    }

    public static void endAllActive() {
        synchronized (SESSION_LOCK) {
            ACTIVE_SESSIONS.clear();
        }
        CONV_NOTIF_IDS.clear();
        SDK_WORKER.execute(new Runnable() {
            @Override
            public void run() {
                IslandClient client = sClient;
                if (client != null && client.isReady()) {
                    try {
                        client.endAll();
                    } catch (Throwable ignored) {
                    }
                }
            }
        });
    }

    private static void reconcileSessionsOnReady() {
        SDK_WORKER.execute(new Runnable() {
            @Override
            public void run() {
                IslandClient client = sClient;
                if (client == null || !client.isReady()) return;
                try {
                    List<String> liveOnHost = client.listMine();
                    Set<String> hostSet = new java.util.HashSet<>();
                    if (liveOnHost != null) {
                        for (String id : liveOnHost) {
                            if (!TextUtils.isEmpty(id)) hostSet.add(id);
                        }
                    }
                    List<String> orphanOnHost = new ArrayList<>();
                    synchronized (SESSION_LOCK) {
                        Iterator<Map.Entry<String, SessionRecord>> it = ACTIVE_SESSIONS.entrySet().iterator();
                        while (it.hasNext()) {
                            Map.Entry<String, SessionRecord> entry = it.next();
                            if (!hostSet.contains(entry.getKey())) {
                                SessionRecord rec = entry.getValue();
                                if (rec != null && !TextUtils.isEmpty(rec.convKey)) {
                                    CONV_NOTIF_IDS.remove(rec.convKey);
                                }
                                it.remove();
                            }
                        }
                        for (String hostId : hostSet) {
                            if (!ACTIVE_SESSIONS.containsKey(hostId)) {
                                orphanOnHost.add(hostId);
                            }
                        }
                    }
                    for (String orphanId : orphanOnHost) {
                        try {
                            client.end(orphanId);
                        } catch (Throwable ignored) {
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
        });
    }

    private static final class SdkCallback extends IslandCallback {
        @Override
        public void onStateChanged(IslandClient.State state) {
            HookCompat.log(TAG + "IslandClient state -> " + state);
            if (state == IslandClient.State.READY) {
                sSourceRejectedUntilElapsed = 0L;
                reconcileSessionsOnReady();
            } else if (state == IslandClient.State.NOT_INSTALLED || state == IslandClient.State.REJECTED) {
                synchronized (SESSION_LOCK) {
                    ACTIVE_SESSIONS.clear();
                }
            }
        }

        @Override
        public void onReply(String activityId, String text) {
            SessionRecord rec;
            synchronized (SESSION_LOCK) {
                rec = ACTIVE_SESSIONS.get(activityId);
            }
            if (rec == null) {
                finishSessionWithOutro(activityId, false, "会话已过期");
                return;
            }
            QqProcessHook.handleSdkReplyFromIsland(sAppCtx, rec, text);
        }

        @Override
        public void onAction(String activityId, String actionId) {
            if (!ACTION_MARK_READ.equals(actionId)) {
                return;
            }
            SessionRecord rec;
            synchronized (SESSION_LOCK) {
                rec = ACTIVE_SESSIONS.get(activityId);
            }
            if (rec == null) {
                finishSessionWithOutro(activityId, true, "已标为已读");
                return;
            }
            QqProcessHook.handleSdkMarkReadFromIsland(sAppCtx, rec);
        }

        @Override
        public void onDismissed(String activityId) {
            SessionRecord removed;
            synchronized (SESSION_LOCK) {
                removed = ACTIVE_SESSIONS.remove(activityId);
            }
            if (removed != null && !TextUtils.isEmpty(removed.convKey)) {
                CONV_NOTIF_IDS.remove(removed.convKey);
            }
            final String idToEnd = activityId;
            SDK_WORKER.execute(new Runnable() {
                @Override
                public void run() {
                    IslandClient client = sClient;
                    if (client != null && client.isReady() && !TextUtils.isEmpty(idToEnd)) {
                        try {
                            client.end(idToEnd);
                        } catch (Throwable ignored) {
                        }
                    }
                }
            });
        }

        @Override
        public void onEnded(String activityId, EndReason reason) {
            SessionRecord removed;
            synchronized (SESSION_LOCK) {
                removed = ACTIVE_SESSIONS.remove(activityId);
            }
            if (removed != null && !TextUtils.isEmpty(removed.convKey)) {
                CONV_NOTIF_IDS.remove(removed.convKey);
            }
        }
    }

    /**
     * 仅针对 QQ / TIM 进程内查询 com.astraflow.tool 提供宿主协议元数据兜底：
     * 解决 QQ 清单未声明 queries 包可见性（Android 11+）或启用隐藏应用列表（HMA）时
     * IslandClient.isHostInstalled() 误判 NOT_INSTALLED 的问题，无需授予 QQ 读取应用列表权限。
     */
    private static void installHostVisibilityFallback(final Context ctx) {
        if (ctx == null || !PM_VISIBILITY_HOOKED.compareAndSet(false, true)) {
            return;
        }
        try {
            PackageManager pm = ctx.getPackageManager();
            if (pm == null) return;
            HookCompat.hookAllMethodsIntercept(pm.getClass(), "getPackageInfo", new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    List<Object> args = chain.getArgs();
                    if (args == null || args.isEmpty() || !ReplyProtocol.ASTRAFLOW_PKG.equals(args.get(0))) {
                        return chain.proceed();
                    }
                    try {
                        Object real = chain.proceed();
                        if (real instanceof PackageInfo) {
                            PackageInfo pi = (PackageInfo) real;
                            if (pi.applicationInfo != null && pi.applicationInfo.metaData != null) {
                                int proto = pi.applicationInfo.metaData.getInt(ReplyProtocol.META_HOST_PROTOCOL, 0);
                                if (proto > 0) {
                                    sVerifiedHostProto = proto;
                                    sHostProtoCheckedElapsed = SystemClock.elapsedRealtime();
                                    return pi;
                                }
                            }
                        }
                        PackageInfo fallback = buildVerifiedHostPackageInfo(ctx);
                        return fallback != null ? fallback : real;
                    } catch (Throwable t) {
                        PackageInfo fallback = buildVerifiedHostPackageInfo(ctx);
                        if (fallback != null) {
                            return fallback;
                        }
                        throw t;
                    }
                }
            });
        } catch (Throwable t) {
            HookCompat.log(TAG + "host visibility fallback skipped: " + t.getMessage());
        }
    }

    private static PackageInfo buildVerifiedHostPackageInfo(Context ctx) {
        int proto = resolveVerifiedHostProtocol(ctx);
        if (proto <= 0) {
            return null;
        }
        PackageInfo pi = new PackageInfo();
        pi.packageName = ReplyProtocol.ASTRAFLOW_PKG;
        ApplicationInfo ai = new ApplicationInfo();
        ai.packageName = ReplyProtocol.ASTRAFLOW_PKG;
        Bundle meta = new Bundle();
        meta.putInt(ReplyProtocol.META_HOST_PROTOCOL, proto);
        ai.metaData = meta;
        pi.applicationInfo = ai;
        return pi;
    }

    private static int resolveVerifiedHostProtocol(Context ctx) {
        long now = SystemClock.elapsedRealtime();
        if (sVerifiedHostProto >= 0 && (now - sHostProtoCheckedElapsed) < HOST_PROTO_CACHE_MS) {
            return sVerifiedHostProto;
        }
        sHostProtoCheckedElapsed = now;
        if (ctx == null || Build.VERSION.SDK_INT < 26) {
            return Math.max(0, sVerifiedHostProto);
        }
        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                NotificationChannel ch = nm.getNotificationChannel(ReplyProtocol.HOST_PROTO_CHANNEL_ID);
                if (ch != null && ch.getName() != null) {
                    String raw = ch.getName().toString();
                    if (raw.startsWith("PROTO|")) {
                        String[] parts = raw.split("\\|");
                        if (parts.length >= 2) {
                            int parsed = Integer.parseInt(parts[1].trim());
                            sVerifiedHostProto = Math.max(0, parsed);
                            return sVerifiedHostProto;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return Math.max(0, sVerifiedHostProto);
    }

    private static LockScreenVisibility mapLockScreenVisibility(int notifVisibility) {
        if (notifVisibility == Notification.VISIBILITY_SECRET) {
            return LockScreenVisibility.HIDDEN;
        }
        if (notifVisibility == Notification.VISIBILITY_PRIVATE) {
            return LockScreenVisibility.TITLE_ONLY;
        }
        return LockScreenVisibility.PUBLIC;
    }

    private static String buildActivityId(String convKey) {
        if (TextUtils.isEmpty(convKey)) {
            return "nz_default";
        }
        boolean cleanAscii = convKey.length() <= 52;
        if (cleanAscii) {
            for (int i = 0; i < convKey.length(); i++) {
                char c = convKey.charAt(i);
                boolean ok = (c >= 'a' && c <= 'z')
                        || (c >= 'A' && c <= 'Z')
                        || (c >= '0' && c <= '9')
                        || c == '_' || c == '-' || c == ':';
                if (!ok) {
                    cleanAscii = false;
                    break;
                }
            }
        }
        if (cleanAscii) {
            return "nz_" + convKey.replace(':', '_');
        }
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(convKey.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(38);
            sb.append("nz_h_");
            for (int i = 0; i < 16; i++) {
                int b = digest[i] & 0xFF;
                sb.append(Character.forDigit((b >>> 4) & 0x0F, 16));
                sb.append(Character.forDigit(b & 0x0F, 16));
            }
            return sb.toString();
        } catch (Throwable ignored) {
            return "nz_hc_" + Integer.toHexString(convKey.hashCode());
        }
    }

    private static String collapseSingleLine(String text) {
        if (TextUtils.isEmpty(text)) return "";
        StringBuilder sb = new StringBuilder(Math.min(text.length(), 96));
        boolean prevSpace = false;
        for (int i = 0; i < text.length() && sb.length() < 96; i++) {
            char c = text.charAt(i);
            if (c == '\n' || c == '\r' || c == '\t' || Character.isWhitespace(c)) {
                if (!prevSpace && sb.length() > 0) {
                    sb.append(' ');
                    prevSpace = true;
                }
            } else {
                sb.append(c);
                prevSpace = false;
            }
        }
        return sb.toString().trim();
    }

    private static String safeNonBlank(String raw, String fallback, int maxChars) {
        String s = raw == null ? "" : raw.trim();
        if (s.isEmpty() || isAllWhitespace(s)) {
            s = fallback;
        }
        if (s.length() <= maxChars) {
            return s;
        }
        int cut = maxChars;
        if (cut > 1 && Character.isHighSurrogate(s.charAt(cut - 1))) {
            cut--;
        }
        String sub = s.substring(0, cut).trim();
        return sub.isEmpty() ? fallback : sub;
    }

    private static boolean isAllWhitespace(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (!Character.isWhitespace(s.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    @SuppressWarnings("deprecation")
    private static Bitmap extractSafeAvatarBitmap(Context ctx, Notification n) {
        if (n == null) return null;
        try {
            Icon largeIcon = n.getLargeIcon();
            if (largeIcon != null && ctx != null) {
                Drawable d = largeIcon.loadDrawable(ctx);
                Bitmap fromIcon = drawableToSafeBitmap(d);
                if (fromIcon != null) {
                    return fromIcon;
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            if (n.extras != null) {
                Object rawExtra = n.extras.get(Notification.EXTRA_LARGE_ICON);
                if (rawExtra instanceof Bitmap) {
                    Bitmap copy = copyToSafeSoftwareBitmap((Bitmap) rawExtra);
                    if (copy != null) return copy;
                } else if (rawExtra instanceof Icon && ctx != null) {
                    Drawable d = ((Icon) rawExtra).loadDrawable(ctx);
                    Bitmap fromExtraIcon = drawableToSafeBitmap(d);
                    if (fromExtraIcon != null) return fromExtraIcon;
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            if (n.largeIcon != null) {
                return copyToSafeSoftwareBitmap(n.largeIcon);
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static Bitmap drawableToSafeBitmap(Drawable d) {
        if (d == null) return null;
        if (d instanceof BitmapDrawable) {
            Bitmap bmp = ((BitmapDrawable) d).getBitmap();
            if (bmp != null) {
                return copyToSafeSoftwareBitmap(bmp);
            }
        }
        int srcW = d.getIntrinsicWidth() > 0 ? d.getIntrinsicWidth() : MAX_AVATAR_EDGE_PX;
        int srcH = d.getIntrinsicHeight() > 0 ? d.getIntrinsicHeight() : MAX_AVATAR_EDGE_PX;
        float scale = Math.min(1f, (float) MAX_AVATAR_EDGE_PX / Math.max(srcW, srcH));
        int dstW = Math.max(1, Math.round(srcW * scale));
        int dstH = Math.max(1, Math.round(srcH * scale));
        try {
            Bitmap out = Bitmap.createBitmap(dstW, dstH, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(out);
            d.setBounds(0, 0, dstW, dstH);
            d.draw(canvas);
            return out;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Bitmap copyToSafeSoftwareBitmap(Bitmap src) {
        if (src == null || src.isRecycled()) return null;
        int w = src.getWidth();
        int h = src.getHeight();
        if (w <= 0 || h <= 0) return null;
        try {
            Bitmap softwareSrc = src;
            if (Build.VERSION.SDK_INT >= 26 && src.getConfig() == Bitmap.Config.HARDWARE) {
                softwareSrc = src.copy(Bitmap.Config.ARGB_8888, false);
                if (softwareSrc == null) return null;
            }
            float scale = Math.min(1f, (float) MAX_AVATAR_EDGE_PX / Math.max(w, h));
            int dstW = Math.max(1, Math.round(w * scale));
            int dstH = Math.max(1, Math.round(h * scale));
            if (softwareSrc != src && dstW == w && dstH == h) {
                return softwareSrc;
            }
            Bitmap out = Bitmap.createBitmap(dstW, dstH, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(out);
            android.graphics.Rect dstRect = new android.graphics.Rect(0, 0, dstW, dstH);
            android.graphics.Paint paint = new android.graphics.Paint(
                    android.graphics.Paint.ANTI_ALIAS_FLAG | android.graphics.Paint.FILTER_BITMAP_FLAG
            );
            canvas.drawBitmap(softwareSrc, null, dstRect, paint);
            if (softwareSrc != src && !softwareSrc.isRecycled()) {
                softwareSrc.recycle();
            }
            return out;
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static boolean hasInFlightRemoteInput(StatusBarNotification sbn) {
        if (sbn == null) return false;
        Notification n = sbn.getNotification();
        if (n == null || n.extras == null) return false;
        try {
            CharSequence[] hist = n.extras.getCharSequenceArray(Notification.EXTRA_REMOTE_INPUT_HISTORY);
            return hist != null && hist.length > 0;
        } catch (Throwable ignored) {
            return false;
        }
    }
}
