package com.nacht.zero;

import android.app.Notification;
import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.UserHandle;
import android.text.TextUtils;
import io.github.libxposed.api.XposedInterface;

import java.lang.reflect.Method;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * System-framework ("system" scope -> onSystemServerStarting) NotificationManagerService hook
 * built on official libxposed API 102, with multi-user / ColorOS Dual-App (User 999) UserHandle routing.
 */
public final class SystemServerHook {
    private SystemServerHook() {}

    private static final String TAG = "[NachtZero-Sys] ";
    private static final int PER_USER_RANGE = 100000;
    private static final int SYS_ROTATING_ID_BASE = 810000;
    private static final int SYS_ROTATING_ID_SPAN = 40000;
    private static final AtomicBoolean INITIALIZED = new AtomicBoolean(false);
    private static final AtomicInteger SYS_ROTATING_SEQ = new AtomicInteger(
            (int) ((System.currentTimeMillis() / 19L) & 0x7FFFFFFF)
    );
    private static volatile Method sPendingIntentGetIntent;
    private static volatile boolean sGetIntentResolved;

    public static void init(final ClassLoader sysClassLoader) {
        if (sysClassLoader == null || !INITIALIZED.compareAndSet(false, true)) {
            return;
        }
        try {
            Class<?> nmsCls = HookCompat.findClassIfExists(
                    "com.android.server.notification.NotificationManagerService",
                    sysClassLoader
            );
            if (nmsCls == null) return;

            HookCompat.hookAllMethodsIntercept(nmsCls, "enqueueNotificationInternal", new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    List<Object> args = chain.getArgs();
                    if (args == null || args.size() < 7) return chain.proceed();
                    Object arg0 = args.get(0);
                    if (!(arg0 instanceof String)) return chain.proceed();
                    String pkg = (String) arg0;
                    if (!ReplyProtocol.isTargetQqPackage(pkg)) {
                        return chain.proceed();
                    }

                    int callingUid = (args.size() > 2 && args.get(2) instanceof Integer)
                            ? (Integer) args.get(2)
                            : 0;
                    Notification notification = null;
                    int tagIdx = -1;
                    int idIdx = -1;
                    String tag = null;
                    int id = 0;
                    int targetUserId = callingUid > 0 ? (callingUid / PER_USER_RANGE) : 0;

                    for (int i = 0; i < args.size(); i++) {
                        Object item = args.get(i);
                        if (item instanceof Notification) {
                            notification = (Notification) item;
                            if (i >= 2 && (args.get(i - 2) == null || args.get(i - 2) instanceof String)
                                    && args.get(i - 1) instanceof Integer) {
                                tagIdx = i - 2;
                                idIdx = i - 1;
                                tag = (String) args.get(i - 2);
                                id = (Integer) args.get(i - 1);
                            }
                            // Scan trailing userId slot (handles OEM ROMs inserting boolean flags after Notification)
                            for (int k = i + 1; k < Math.min(args.size(), i + 4); k++) {
                                if (args.get(k) instanceof Integer) {
                                    int candUser = (Integer) args.get(k);
                                    if (candUser >= 0 && candUser <= 9999) {
                                        targetUserId = candUser;
                                        break;
                                    }
                                }
                            }
                            break;
                        }
                    }

                    if (notification == null) return chain.proceed();
                    boolean alreadySysUpgradedV6 = notification.extras != null
                            && notification.extras.getBoolean(ReplyProtocol.EXTRA_SYS_UPGRADED_V6, false);
                    if (alreadySysUpgradedV6) {
                        return chain.proceed();
                    }
                    boolean alreadyEnhancedByQq = notification.extras != null
                            && notification.extras.getBoolean(ReplyProtocol.EXTRA_ISLAND_ENHANCED, false);
                    if (!alreadyEnhancedByQq && NotificationEnhancer.shouldSkipNotification(notification)) {
                        return chain.proceed();
                    }

                    Context baseSysCtx = obtainNmsContext(chain.getThisObject());
                    if (baseSysCtx == null) return chain.proceed();
                    Context userScopedSysCtx = resolveContextForUser(baseSysCtx, targetUserId, callingUid);
                    if (userScopedSysCtx == null) {
                        return chain.proceed();
                    }

                    ComponentName staticReceiver = ReceiverResolver.pickPrimaryReceiver(userScopedSysCtx, pkg);
                    if (staticReceiver == null) return chain.proceed();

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

                    // Pure offline push (QQ process dead/frozen -> not enhanced in-process):
                    // Rotate to a dedicated 810001..850000 ID so 2nd+ offline push messages arrive as
                    // fresh onEntryAdded keys and preserve inline RemoteInput on AstraIsland!
                    boolean rotateOfflineId = !alreadyEnhancedByQq && idIdx >= 0;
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
                    if (enhanced && rotateOfflineId) {
                        Object[] newArgs = args.toArray(new Object[0]);
                        if (tagIdx >= 0) {
                            newArgs[tagIdx] = null;
                        }
                        newArgs[idIdx] = sysFreshId;
                        return chain.proceed(newArgs);
                    }
                    return chain.proceed();
                }
            });
        } catch (Throwable t) {
            HookCompat.log(TAG + "NMS hook init failed: " + t.getMessage(), t);
        }
    }

    private static Context resolveContextForUser(Context baseSysCtx, int targetUserId, int callingUid) {
        if (baseSysCtx == null || targetUserId <= 0) {
            return baseSysCtx;
        }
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
            if (uh == null && callingUid > 0) {
                uh = UserHandle.getUserHandleForUid(callingUid);
            }
            if (uh != null) {
                Method createAsUser = baseSysCtx.getClass().getMethod("createContextAsUser", UserHandle.class, int.class);
                Object scoped = createAsUser.invoke(baseSysCtx, uh, 0);
                if (scoped instanceof Context) {
                    Context scopedCtx = (Context) scoped;
                    if (ReceiverResolver.getContextUserId(scopedCtx) == targetUserId) {
                        return scopedCtx;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        // Fail-closed for non-zero users (e.g. ColorOS/HyperOS Dual-App User 999 or Work Profile):
        // NEVER return User 0's baseSysCtx, preventing cross-account broadcast leakage!
        return null;
    }

    private static Context obtainNmsContext(Object nmsInstance) {
        if (nmsInstance == null) return null;
        try {
            Method getCtx = nmsInstance.getClass().getMethod("getContext");
            Object res = getCtx.invoke(nmsInstance);
            if (res instanceof Context) return (Context) res;
        } catch (Throwable ignored) {
        }
        try {
            Object f = HookCompat.getObjectField(nmsInstance, "mContext");
            if (f instanceof Context) return (Context) f;
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static Intent extractPendingIntentTarget(PendingIntent pi) {
        if (pi == null) return null;
        // 1. Direct in-process memory read of PendingIntentRecord.key.requestIntent inside system_server (0 IPC, Android 10-16 safe)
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
        // 2. Fallback reflection on PendingIntent.getIntent()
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
        return null;
    }
}
