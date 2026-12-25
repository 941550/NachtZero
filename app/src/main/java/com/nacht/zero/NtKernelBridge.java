package com.nacht.zero;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Looper;
import android.text.TextUtils;
import io.github.libxposed.api.XposedInterface;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Field-First Obfuscation-Proof NTQQ Kernel & QRoute Bridge (v1.1.4).
 */
public final class NtKernelBridge {
    private NtKernelBridge() {}

    private static final String TAG = "[NachtZero] ";
    private static final Object NOT_OBJECT_METHOD = new Object();

    private static Object handleProxyObjectMethod(Object proxy, Method method, Object[] args, String label) {
        if (method == null) return null;
        String mn = method.getName();
        int pc = method.getParameterCount();
        if ("hashCode".equals(mn) && pc == 0) return System.identityHashCode(proxy);
        if ("equals".equals(mn) && pc == 1) return args != null && args.length == 1 && proxy == args[0];
        if ("toString".equals(mn) && pc == 0) return label;
        return NOT_OBJECT_METHOD;
    }

    private static Object defaultProxyReturn(Method method) {
        if (method == null) return null;
        Class<?> rt = method.getReturnType();
        if (rt == boolean.class) return false;
        if (rt == int.class || rt == short.class || rt == byte.class) return 0;
        if (rt == long.class) return 0L;
        if (rt == float.class) return 0f;
        if (rt == double.class) return 0d;
        return null;
    }

    public static final class ResolveResult {
        public final Object contact;
        public final String diag;

        public ResolveResult(Object contact, String diag) {
            this.contact = contact;
            this.diag = diag;
        }
    }

    public static final class SendResult {
        public final boolean success;
        public final boolean inFlightEnqueued;
        public final String channel;
        public final String detail;

        public SendResult(boolean success, String channel, String detail) {
            this(success, false, channel, detail);
        }

        public SendResult(boolean success, boolean inFlightEnqueued, String channel, String detail) {
            this.success = success;
            this.inFlightEnqueued = inFlightEnqueued;
            this.channel = channel;
            this.detail = detail;
        }
    }

    private static volatile Context sHostContext;
    private static volatile ClassLoader sHostClassLoader;
    private static volatile Object sCachedWrapperSession;
    private static volatile Object sCachedNativeMsgService;
    private static volatile Object sCachedWrapperMsgService;
    private static volatile Object sCachedRecentService;
    private static volatile Object sCachedBuddyService;
    private static volatile Object sCachedGroupService;
    private static volatile Class<?> sCachedContactClass;
    private static volatile Method sCachedIsMsfConnectMethod;
    private static volatile boolean sIsMsfConnectResolved;
    private static volatile Method sCachedCreateTextElemMethod;
    private static final ConcurrentHashMap<String, Object> ZERO_ARG_METHOD_CACHE = new ConcurrentHashMap<>(128);
    private static final Object MISSING_METHOD_SENTINEL = new Object();

    private static final AtomicBoolean HOOKED_WRAPPER_CPP = new AtomicBoolean(false);
    private static final AtomicBoolean HOOKED_MSG_CPP = new AtomicBoolean(false);
    private static final AtomicBoolean HOOKED_RECENT_CPP = new AtomicBoolean(false);
    private static final AtomicBoolean ACTIVE_LISTENER_REGISTERED = new AtomicBoolean(false);
    private static final AtomicBoolean PREWARMED_ONCE = new AtomicBoolean(false);
    private static final AtomicBoolean COLD_KICKSTART_TRIGGERED = new AtomicBoolean(false);
    private static final Object ACCOUNT_SWITCH_LOCK = new Object();
    private static volatile String sBoundAccountKey = "";

    public static void attachClassLoader(final Context hostCtx, final ClassLoader cl) {
        if (hostCtx != null) {
            sHostContext = hostCtx;
        }
        if (cl == null) return;
        sHostClassLoader = cl;

        // 1. Hook IQQNTWrapperSession$CppProxy
        if (!HOOKED_WRAPPER_CPP.get()) {
            try {
                Class<?> wsCpp = HookCompat.findClassIfExists(
                        "com.tencent.qqnt.kernel.nativeinterface.IQQNTWrapperSession$CppProxy", cl);
                if (wsCpp != null && HOOKED_WRAPPER_CPP.compareAndSet(false, true)) {
                    HookCompat.hookAllConstructorsAfter(wsCpp, new HookCompat.AfterObserver() {
                        @Override
                        public void onAfter(XposedInterface.Chain chain, Object result) {
                            Object self = chain.getThisObject();
                            if (self != null && self != sCachedWrapperSession) {
                                resetKernelServicePointersForNewSession(self);
                            }
                        }
                    });
                    for (final String mName : new String[]{"getMsgService", "getRecentContactService", "getBuddyService", "getGroupService"}) {
                        HookCompat.hookAllMethodsAfter(wsCpp, mName, new HookCompat.AfterObserver() {
                            @Override
                            public void onAfter(XposedInterface.Chain chain, Object res) {
                                Object self = chain.getThisObject();
                                if (self != null) {
                                    sCachedWrapperSession = self;
                                }
                                if (res != null) {
                                    if ("getMsgService".equals(mName)) sCachedNativeMsgService = res;
                                    else if ("getRecentContactService".equals(mName)) sCachedRecentService = res;
                                    else if ("getBuddyService".equals(mName)) sCachedBuddyService = res;
                                    else if ("getGroupService".equals(mName)) sCachedGroupService = res;
                                }
                            }
                        });
                    }
                }
            } catch (Throwable ignored) {
            }
        }

        // 2. Hook IKernelMsgService$CppProxy
        if (!HOOKED_MSG_CPP.get()) {
            try {
                Class<?> cppProxyCls = HookCompat.findClassIfExists(
                        "com.tencent.qqnt.kernel.nativeinterface.IKernelMsgService$CppProxy", cl);
                if (cppProxyCls != null && HOOKED_MSG_CPP.compareAndSet(false, true)) {
                    HookCompat.hookAllConstructorsAfter(cppProxyCls, new HookCompat.AfterObserver() {
                        @Override
                        public void onAfter(XposedInterface.Chain chain, Object result) {
                            Object self = chain.getThisObject();
                            if (self != null) {
                                sCachedNativeMsgService = self;
                            }
                        }
                    });
                    for (String mName : new String[]{"addKernelMsgListener", "addMsgListener"}) {
                        HookCompat.hookAllMethodsBefore(cppProxyCls, mName, new HookCompat.BeforeObserver() {
                            @Override
                            public void onBefore(XposedInterface.Chain chain) {
                                Object self = chain.getThisObject();
                                if (self != null) {
                                    sCachedNativeMsgService = self;
                                }
                                List<Object> args = chain.getArgs();
                                if (args != null && !args.isEmpty() && args.get(0) != null) {
                                    hookMsgListenerClass(args.get(0).getClass());
                                }
                            }
                        });
                    }
                }
            } catch (Throwable ignored) {
            }
        }

        // 3. Hook IKernelRecentContactService$CppProxy
        if (!HOOKED_RECENT_CPP.get()) {
            try {
                Class<?> recentCpp = HookCompat.findClassIfExists(
                        "com.tencent.qqnt.kernel.nativeinterface.IKernelRecentContactService$CppProxy", cl);
                if (recentCpp != null && HOOKED_RECENT_CPP.compareAndSet(false, true)) {
                    HookCompat.hookAllConstructorsAfter(recentCpp, new HookCompat.AfterObserver() {
                        @Override
                        public void onAfter(XposedInterface.Chain chain, Object result) {
                            Object self = chain.getThisObject();
                            if (self != null) {
                                sCachedRecentService = self;
                            }
                        }
                    });
                    for (String mName : new String[]{"addKernelRecentContactListener", "addRecentContactListener"}) {
                        HookCompat.hookAllMethodsBefore(recentCpp, mName, new HookCompat.BeforeObserver() {
                            @Override
                            public void onBefore(XposedInterface.Chain chain) {
                                Object self = chain.getThisObject();
                                if (self != null) {
                                    sCachedRecentService = self;
                                }
                                List<Object> args = chain.getArgs();
                                if (args != null && !args.isEmpty() && args.get(0) != null) {
                                    hookRecentListenerClass(args.get(0).getClass());
                                }
                            }
                        });
                    }
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private static void registerPassiveMsgListenerIfPossible(ClassLoader cl, Object nativeMsgSvc) {
        if (cl == null || nativeMsgSvc == null || !ACTIVE_LISTENER_REGISTERED.compareAndSet(false, true)) {
            return;
        }
        try {
            Class<?> listenerIf = cl.loadClass("com.tencent.qqnt.kernel.nativeinterface.IKernelMsgListener");
            Object proxy = Proxy.newProxyInstance(cl, new Class<?>[]{listenerIf}, new InvocationHandler() {
                @Override
                public Object invoke(Object p, Method method, Object[] args) {
                    String mn = method.getName();
                    if ("hashCode".equals(mn)) return System.identityHashCode(p);
                    if ("equals".equals(mn)) return args != null && args.length == 1 && p == args[0];
                    if ("toString".equals(mn)) return "NachtZeroPassiveMsgListener";
                    if (("onRecvMsg".equals(mn) || "onMsgInfoListUpdate".equals(mn)) && args != null) {
                        for (Object arg : args) {
                            if (arg instanceof Collection) {
                                for (Object rec : (Collection<?>) arg) {
                                    cacheFromMsgRecord(sHostContext, rec);
                                }
                            }
                        }
                    }
                    Class<?> rt = method.getReturnType();
                    if (rt == boolean.class) return false;
                    if (rt == int.class || rt == short.class || rt == byte.class) return 0;
                    if (rt == long.class) return 0L;
                    return null;
                }
            });
            for (Method m : nativeMsgSvc.getClass().getMethods()) {
                if (("addKernelMsgListener".equals(m.getName()) || "addMsgListener".equals(m.getName()))
                        && m.getParameterCount() == 1 && m.getParameterTypes()[0].isAssignableFrom(listenerIf)) {
                    m.invoke(nativeMsgSvc, proxy);
                    break;
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static final Map<Class<?>, Boolean> HOOKED_LISTENER_CLASSES = new HashMap<>();
    private static final Map<Class<?>, Boolean> HOOKED_RECENT_LISTENER_CLASSES = new HashMap<>();

    private static synchronized void hookMsgListenerClass(Class<?> listenerCls) {
        if (listenerCls == null || HOOKED_LISTENER_CLASSES.containsKey(listenerCls)) {
            return;
        }
        HOOKED_LISTENER_CLASSES.put(listenerCls, Boolean.TRUE);
        HookCompat.AfterObserver recObs = new HookCompat.AfterObserver() {
            @Override
            public void onAfter(XposedInterface.Chain chain, Object result) {
                List<Object> args = chain.getArgs();
                if (args == null) return;
                for (Object arg : args) {
                    if (arg instanceof Collection) {
                        for (Object rec : (Collection<?>) arg) {
                            cacheFromMsgRecord(sHostContext, rec);
                        }
                    }
                }
            }
        };
        for (String mName : new String[]{"onRecvMsg", "onMsgInfoListUpdate"}) {
            HookCompat.hookAllMethodsAfter(listenerCls, mName, recObs);
        }
    }

    private static synchronized void hookRecentListenerClass(Class<?> listenerCls) {
        if (listenerCls == null || HOOKED_RECENT_LISTENER_CLASSES.containsKey(listenerCls)) {
            return;
        }
        HOOKED_RECENT_LISTENER_CLASSES.put(listenerCls, Boolean.TRUE);
        HookCompat.hookAllMethodsAfter(listenerCls, "onRecentContactListChanged", new HookCompat.AfterObserver() {
            @Override
            public void onAfter(XposedInterface.Chain chain, Object result) {
                List<Object> args = chain.getArgs();
                if (args == null) return;
                HashSet<String> readClearedUids = null;
                HashMap<String, Integer> unambiguousZeroTitles = null;
                for (Object arg : args) {
                    if (arg instanceof Collection) {
                        for (Object item : (Collection<?>) arg) {
                            ZeroUnreadItem zeroItem = cacheFromRecentContactInfo(sHostContext, item);
                            if (zeroItem != null && !TextUtils.isEmpty(zeroItem.peerUid)) {
                                if (readClearedUids == null) readClearedUids = new HashSet<>();
                                readClearedUids.add(zeroItem.peerUid);
                                if (!TextUtils.isEmpty(zeroItem.primaryDisplay)) {
                                    PeerCache.TitleLookupResult tlr = PeerCache.lookupUnambiguousByTitle(
                                            zeroItem.primaryDisplay, zeroItem.chatType, 24 * 60 * 60 * 1000L
                                    );
                                    if (tlr != null && !tlr.ambiguous && tlr.peer != null
                                            && zeroItem.peerUid.equals(tlr.peer.peerUid)) {
                                        String normT = PeerCache.normalizeTitle(zeroItem.primaryDisplay);
                                        if (!TextUtils.isEmpty(normT)) {
                                            if (unambiguousZeroTitles == null) unambiguousZeroTitles = new HashMap<>();
                                            unambiguousZeroTitles.put(normT, zeroItem.chatType);
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                if (readClearedUids != null && !readClearedUids.isEmpty()) {
                    QqProcessHook.onZeroUnreadPeersBatch(
                            readClearedUids,
                            unambiguousZeroTitles != null ? unambiguousZeroTitles : Collections.<String, Integer>emptyMap()
                    );
                }
            }
        });
    }

    private static void cacheFromMsgRecord(Context hostCtx, Object record) {
        if (record == null) return;
        try {
            if (!record.getClass().getName().endsWith("MsgRecord")) return;
            int chatType = readInt(record, "chatType", "getChatType", 0);
            String peerUid = readString(record, "peerUid", "getPeerUid");
            if (!ReplyProtocol.isCompatibleChatTypeAndUid(chatType, peerUid)) return;

            int sendType = readInt(record, "sendType", "getSendType", 0);
            String senderUid = readString(record, "senderUid", "getSenderUid");
            long peerUinLong = readLong(record, "peerUin", "getPeerUin", 0L);
            String peerUin = peerUinLong > 0L ? String.valueOf(peerUinLong) : "";
            String guildId = readString(record, "guildId", "getGuildId");
            String peerName = readString(record, "peerName", "getPeerName");

            if (chatType == ReplyProtocol.NT_CHAT_C2C) {
                // Only use sendRemarkName / sendNickName when the incoming message was actually sent by the peer!
                boolean sentByPeer = (sendType == 0) && (TextUtils.isEmpty(senderUid) || senderUid.equals(peerUid));
                String sendRemark = sentByPeer ? readString(record, "sendRemarkName", "getSendRemarkName") : "";
                String sendNick = sentByPeer ? readString(record, "sendNickName", "getSendNickName") : "";
                String primaryDisplay = !TextUtils.isEmpty(sendRemark)
                        ? sendRemark
                        : (!TextUtils.isEmpty(peerName) ? peerName : sendNick);
                PeerCache.recordPeer(hostCtx, chatType, peerUid, peerUin, guildId, primaryDisplay);
            } else {
                PeerCache.recordPeer(hostCtx, chatType, peerUid, peerUin, guildId, peerName);
            }
        } catch (Throwable ignored) {
        }
    }

    private static final class ZeroUnreadItem {
        final int chatType;
        final String peerUid;
        final String primaryDisplay;

        ZeroUnreadItem(int chatType, String peerUid, String primaryDisplay) {
            this.chatType = chatType;
            this.peerUid = peerUid;
            this.primaryDisplay = primaryDisplay;
        }
    }

    private static ZeroUnreadItem cacheFromRecentContactInfo(Context hostCtx, Object info) {
        if (info == null) return null;
        try {
            if (!info.getClass().getName().endsWith("RecentContactInfo")) return null;
            int cType = readInt(info, "chatType", "getChatType", 0);
            String pUid = readString(info, "peerUid", "getPeerUid");
            long pUinLong = readLong(info, "peerUin", "getPeerUin", 0L);
            String pUin = pUinLong > 0L ? String.valueOf(pUinLong) : "";
            String gId = readString(info, "guildId", "getGuildId");
            String remark = readString(info, "remark", "getRemark");
            String peerName = readString(info, "peerName", "getPeerName");
            long unreadCnt = readLong(info, "unreadCnt", "getUnreadCnt", -1L);
            if (cType == 0 && !TextUtils.isEmpty(pUid)) {
                cType = pUid.startsWith("u_") ? ReplyProtocol.NT_CHAT_C2C : ReplyProtocol.NT_CHAT_GROUP;
            }
            if (cType > 0 && !TextUtils.isEmpty(pUid)) {
                String primaryDisplay = !TextUtils.isEmpty(remark) ? remark : peerName;
                PeerCache.recordPeerAliasesBulk(hostCtx, cType, pUid, pUin, gId, remark, peerName);
                if (unreadCnt == 0L) {
                    return new ZeroUnreadItem(cType, pUid.trim(), primaryDisplay);
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static void resetKernelServicePointersForNewSession(Object newWrapperSession) {
        synchronized (ACCOUNT_SWITCH_LOCK) {
            sCachedWrapperSession = newWrapperSession;
            sCachedNativeMsgService = null;
            sCachedWrapperMsgService = null;
            sCachedRecentService = null;
            sCachedBuddyService = null;
            sCachedGroupService = null;
            ACTIVE_LISTENER_REGISTERED.set(false);
            PREWARMED_ONCE.set(false);
        }
    }

    private static void syncAccountSwitchIfNeeded(Context hostCtx, Object appRuntime) {
        if (appRuntime == null) return;
        String uid = readString(appRuntime, "mCurrentUid", "getCurrentUid");
        String uin = callStringGetter(appRuntime, "getCurrentAccountUin");
        if (TextUtils.isEmpty(uin)) {
            uin = callStringGetter(appRuntime, "getCurrentUin");
        }
        String normUid = uid == null ? "" : uid.trim();
        String normUin = (uin == null || "0".equals(uin.trim())) ? "" : uin.trim();
        if (TextUtils.isEmpty(normUid) && TextUtils.isEmpty(normUin)) {
            return;
        }
        String acctKey = normUid + "|" + normUin;
        synchronized (ACCOUNT_SWITCH_LOCK) {
            if (!TextUtils.isEmpty(sBoundAccountKey) && !sBoundAccountKey.equals(acctKey)) {
                sCachedWrapperSession = null;
                sCachedNativeMsgService = null;
                sCachedWrapperMsgService = null;
                sCachedRecentService = null;
                sCachedBuddyService = null;
                sCachedGroupService = null;
                ACTIVE_LISTENER_REGISTERED.set(false);
                PREWARMED_ONCE.set(false);
                PeerCache.clearSessionBoundCaches();
                HookCompat.log(TAG + "Detected QQ account switch -> reset NTQQ session & peer caches");
            }
            sBoundAccountKey = acctKey;
        }
    }

    public static void kickstartMsfServiceQuietly(Context ctx, String fallbackPkg) {
        Context targetCtx = ctx != null ? ctx : sHostContext;
        if (targetCtx == null) return;
        try {
            String pkg = !TextUtils.isEmpty(targetCtx.getPackageName())
                    ? targetCtx.getPackageName()
                    : (TextUtils.isEmpty(fallbackPkg) ? ReplyProtocol.PKG_QQ : fallbackPkg);
            Intent msfIntent = new Intent();
            msfIntent.setClassName(pkg, "com.tencent.mobileqq.msf.service.MsfService");
            targetCtx.startService(msfIntent);
        } catch (Throwable ignored) {
        }
    }

    private static Object getMobileQqSingleton(ClassLoader cl) {
        if (cl == null) return null;
        try {
            Class<?> mqqCls = cl.loadClass("mqq.app.MobileQQ");
            Field f = mqqCls.getDeclaredField("sMobileQQ");
            f.setAccessible(true);
            return f.get(null);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean runNtStartupTaskIfPresent(ClassLoader loader, String taskClassName, Context ctx) {
        try {
            Class<?> taskCls = HookCompat.findClassIfExists(taskClassName, loader);
            if (taskCls == null) return false;
            Object task = instantiateWithDefaults(taskCls);
            if (task == null) return false;
            Class<?> cur = taskCls;
            while (cur != null && cur != Object.class) {
                for (Method m : cur.getDeclaredMethods()) {
                    if ("run".equals(m.getName()) && m.getParameterCount() == 1
                            && m.getParameterTypes()[0].isAssignableFrom(Context.class)) {
                        m.setAccessible(true);
                        m.invoke(task, ctx);
                        return true;
                    }
                }
                cur = cur.getSuperclass();
            }
        } catch (Throwable t) {
            HookCompat.log(TAG + "runNtStartupTask(" + taskClassName + ") note: " + t.getClass().getSimpleName());
        }
        return false;
    }

    private static void invokeMobileQqDoInitDirect(Object mqq) {
        if (mqq == null) return;
        Class<?> cur = mqq.getClass();
        while (cur != null && cur != Object.class) {
            try {
                Method m = cur.getDeclaredMethod("doInit", boolean.class);
                m.setAccessible(true);
                m.invoke(mqq, Boolean.FALSE);
                return;
            } catch (NoSuchMethodException ignored) {
                cur = cur.getSuperclass();
            } catch (Throwable t) {
                HookCompat.log(TAG + "MobileQQ.doInit(false) note: " + t.getClass().getSimpleName());
                return;
            }
        }
    }

    private static void triggerColdRuntimeKickstartAsync(final ClassLoader loader) {
        kickstartMsfServiceQuietly(sHostContext, ReplyProtocol.PKG_QQ);
        if (!COLD_KICKSTART_TRIGGERED.compareAndSet(false, true)) {
            return;
        }
        Thread kickThread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    if (Looper.myLooper() == null) {
                        Looper.prepare();
                    }
                } catch (Throwable ignored) {
                }
                try {
                    Object mqq = getMobileQqSingleton(loader);
                    if (mqq instanceof Context && sHostContext == null) {
                        sHostContext = (Context) mqq;
                    }
                    Context ctx = sHostContext != null ? sHostContext : (mqq instanceof Context ? (Context) mqq : null);
                    kickstartMsfServiceQuietly(ctx, ReplyProtocol.PKG_QQ);

                    if (mqq != null && invokeZeroArg(mqq, "peekAppRuntime") != null) {
                        return;
                    }
                    HookCompat.log(TAG + "Cold background broadcast wakeup -> starting KernelInitTask + NewRuntimeTask");

                    // Step 1: Initialize NT SDK C++ EngineDelegate & register UidServiceImpl account callback BEFORE doInit!
                    boolean kernelTaskRan = runNtStartupTaskIfPresent(
                            loader, "com.tencent.mobileqq.startup.task.KernelInitTask", ctx
                    );
                    if (!kernelTaskRan) {
                        runNtStartupTaskIfPresent(loader, "com.tencent.qqnt.startup.task.KernelInitTask", ctx);
                    }
                    obtainQRouteApi(loader, "com.tencent.qqnt.kernel.api.IKernelSetter");
                    Object uidSvc = obtainQRouteApi(loader, "com.tencent.mobileqq.login.api.IUidService");
                    if (uidSvc != null && !kernelTaskRan) {
                        invokeZeroArg(uidSvc, "initUid");
                    }

                    // Step 2: Run NewRuntimeTask / MobileQQ.doInit(false) so AppRuntime + MsfService + NTStartupSessionWrapper boot
                    if (mqq == null) {
                        mqq = getMobileQqSingleton(loader);
                    }
                    if (mqq != null && invokeZeroArg(mqq, "peekAppRuntime") == null) {
                        boolean runtimeTaskRan = runNtStartupTaskIfPresent(
                                loader, "com.tencent.mobileqq.startup.task.NewRuntimeTask", ctx
                        );
                        if (!runtimeTaskRan || invokeZeroArg(mqq, "peekAppRuntime") == null) {
                            invokeMobileQqDoInitDirect(mqq);
                        }
                    }

                    // Step 3: Non-blocking fallback waitAppRuntime on this helper thread if peekAppRuntime is still null
                    if (mqq != null && invokeZeroArg(mqq, "peekAppRuntime") == null) {
                        for (Method m : mqq.getClass().getMethods()) {
                            if ("waitAppRuntime".equals(m.getName())) {
                                if (m.getParameterCount() == 0) {
                                    m.invoke(mqq);
                                    break;
                                } else if (m.getParameterCount() == 1) {
                                    m.invoke(mqq, new Object[]{null});
                                    break;
                                }
                            }
                        }
                    }
                } catch (Throwable t) {
                    HookCompat.log(TAG + "ColdKickstart finished with note: " + t.getClass().getSimpleName());
                } finally {
                    Object mqqCheck = getMobileQqSingleton(loader);
                    if (mqqCheck == null || invokeZeroArg(mqqCheck, "peekAppRuntime") == null) {
                        COLD_KICKSTART_TRIGGERED.set(false);
                    }
                }
            }
        }, "NachtZero-ColdKickstart");
        kickThread.setDaemon(true);
        kickThread.start();
    }

    public static boolean awaitKernelReady(ClassLoader cl, long timeoutMs) {
        ClassLoader loader = cl != null ? cl : sHostClassLoader;
        if (loader == null) return false;

        long deadline = System.currentTimeMillis() + Math.max(2500L, timeoutMs);
        boolean triggeredStartup = false;

        while (System.currentTimeMillis() < deadline) {
            long now = System.currentTimeMillis();
            try {
                Object appRuntime = obtainAppRuntime(loader, !triggeredStartup);
                triggeredStartup = true;
                if (appRuntime != null && isRuntimeLoggedIn(appRuntime)) {
                    syncAccountSwitchIfNeeded(sHostContext, appRuntime);
                    Object msgSvc = obtainMsgService(loader, appRuntime);
                    Object recentSvc = obtainRecentContactService(loader, appRuntime);
                    if (sCachedNativeMsgService != null) {
                        registerPassiveMsgListenerIfPossible(loader, sCachedNativeMsgService);
                    }
                    if (msgSvc != null) {
                        triggerMsgSyncQuietly(msgSvc);
                        if (recentSvc != null || (deadline - now) < 950L) {
                            return true;
                        }
                    } else if ((deadline - now) < 350L) {
                        Object qrouteMsgSvc = obtainQRouteApi(loader, "com.tencent.qqnt.msg.api.IMsgService");
                        if (qrouteMsgSvc != null) {
                            return true;
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
            try {
                Thread.sleep(100L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return sCachedNativeMsgService != null || sCachedWrapperMsgService != null;
    }

    private static Object obtainQRouteApi(ClassLoader cl, String apiInterfaceName) {
        if (cl == null) return null;
        try {
            Class<?> qRouteCls = cl.loadClass("com.tencent.mobileqq.qroute.QRoute");
            Class<?> apiCls = cl.loadClass(apiInterfaceName);
            Method apiMethod = qRouteCls.getMethod("api", Class.class);
            return apiMethod.invoke(null, apiCls);
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static String convertUinToUidFast(ClassLoader cl, String uin) {
        ClassLoader loader = cl != null ? cl : sHostClassLoader;
        if (loader == null || TextUtils.isEmpty(uin) || "0".equals(uin)) return null;

        // 1. Official QRoute IRelationNTUinAndUidApi
        try {
            Object relApi = obtainQRouteApi(loader, "com.tencent.relation.common.api.IRelationNTUinAndUidApi");
            if (relApi != null) {
                for (String mName : new String[]{"getUidFromUin", "getFriendUidFromUin"}) {
                    try {
                        Method m = relApi.getClass().getMethod(mName, String.class);
                        Object res = m.invoke(relApi, uin);
                        if (res instanceof String && !TextUtils.isEmpty((String) res)) {
                            return ((String) res).trim();
                        }
                    } catch (NoSuchMethodException ignored) {
                    }
                }
            }
        } catch (Throwable ignored) {
        }

        // 2. JNI IQQNTWrapperSession.getUixConvertService().getUid
        try {
            long uinLong = Long.parseLong(uin.trim());
            Object appRuntime = obtainAppRuntime(loader, false);
            Object ws = obtainWrapperSession(loader, obtainKernelService(loader, appRuntime));
            if (ws != null) {
                Object uixSvc = invokeZeroArg(ws, "getUixConvertService");
                if (uixSvc != null) {
                    Class<?> cbCls = loader.loadClass("com.tencent.qqnt.kernel.nativeinterface.IKernelGetUidInfoCallback");
                    final CountDownLatch latch = new CountDownLatch(1);
                    final AtomicReference<String> uidRef = new AtomicReference<>(null);
                    Object cb = Proxy.newProxyInstance(loader, new Class<?>[]{cbCls}, new InvocationHandler() {
                        @Override
                        public Object invoke(Object proxy, Method method, Object[] args) {
                            Object objRes = handleProxyObjectMethod(proxy, method, args, "NachtZeroUidCb");
                            if (objRes != NOT_OBJECT_METHOD) return objRes;
                            if (args != null) {
                                for (Object arg : args) {
                                    if (arg instanceof Map) {
                                        Map<?, ?> map = (Map<?, ?>) arg;
                                        Object val = map.get(uinLong);
                                        if (val == null) val = map.get(uin);
                                        if (val instanceof String && !TextUtils.isEmpty((String) val)) {
                                            uidRef.set((String) val);
                                        }
                                    }
                                }
                            }
                            latch.countDown();
                            return defaultProxyReturn(method);
                        }
                    });
                    HashSet<Long> set = new HashSet<>();
                    set.add(uinLong);
                    for (Method m : uixSvc.getClass().getMethods()) {
                        if ("getUid".equals(m.getName()) && m.getParameterCount() == 2) {
                            m.invoke(uixSvc, set, cb);
                            latch.await(1100L, TimeUnit.MILLISECONDS);
                            if (!TextUtils.isEmpty(uidRef.get())) {
                                return uidRef.get();
                            }
                            break;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static Object obtainAppRuntime(ClassLoader cl, boolean allowColdInit) {
        try {
            Object mqq = getMobileQqSingleton(cl);
            if (mqq == null) return null;
            if (mqq instanceof Context && sHostContext == null) {
                sHostContext = (Context) mqq;
            }
            Object runtime = invokeZeroArg(mqq, "peekAppRuntime");
            if (runtime == null && allowColdInit) {
                // Never block REPLY_WORKER in waitAppRuntime() when hasNotify==false; kickstart asynchronously!
                triggerColdRuntimeKickstartAsync(cl);
            }
            return runtime;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean isRuntimeLoggedIn(Object appRuntime) {
        try {
            Object loggedIn = invokeZeroArg(appRuntime, "isLogin");
            if (loggedIn instanceof Boolean && (Boolean) loggedIn) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        String uid = readString(appRuntime, "mCurrentUid", "getCurrentUid");
        String uin = callStringGetter(appRuntime, "getCurrentAccountUin");
        if (TextUtils.isEmpty(uin)) {
            uin = callStringGetter(appRuntime, "getCurrentUin");
        }
        return (!TextUtils.isEmpty(uid)) || (!TextUtils.isEmpty(uin) && !"0".equals(uin));
    }

    private static Object obtainKernelService(ClassLoader cl, Object appRuntime) {
        if (appRuntime == null) return null;
        try {
            Class<?> iKernelSvcCls = cl.loadClass("com.tencent.qqnt.kernel.api.IKernelService");
            Method getRuntimeSvc = appRuntime.getClass().getMethod("getRuntimeService", Class.class, String.class);
            for (String proc : new String[]{"", "all", "main"}) {
                try {
                    Object svc = getRuntimeSvc.invoke(appRuntime, iKernelSvcCls, proc);
                    if (svc != null) {
                        return svc;
                    }
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /**
     * Deep static + instance + 2-level field & declared-method discovery of IQQNTWrapperSession.
     */
    private static Object obtainWrapperSession(ClassLoader cl, Object kernelSvc) {
        if (sCachedWrapperSession != null) {
            return sCachedWrapperSession;
        }
        if (cl == null || kernelSvc == null) {
            return null;
        }
        Object ws = invokeZeroArg(kernelSvc, "getWrapperSession");
        if (ws != null) {
            sCachedWrapperSession = ws;
            return ws;
        }
        try {
            Class<?> wsInterface = cl.loadClass("com.tencent.qqnt.kernel.nativeinterface.IQQNTWrapperSession");
            Object found = findServiceInGraph(kernelSvc, wsInterface);
            if (found != null) {
                sCachedWrapperSession = found;
                return found;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /**
     * Searches static & instance fields (up to 2 levels inside com.tencent.qqnt.* holders)
     * plus 0-arg declared methods for a target JNI interface implementation.
     */
    private static Object findServiceInGraph(Object root, Class<?> targetInterface) {
        if (root == null || targetInterface == null) return null;
        if (targetInterface.isInstance(root)) return root;

        IdentityHashMap<Object, Boolean> visited = new IdentityHashMap<>();
        visited.put(root, Boolean.TRUE);

        List<Object> childHolders = new ArrayList<>();
        Object direct = scanSingleObjectFieldsAndMethods(root, targetInterface, childHolders, visited);
        if (direct != null) return direct;

        for (Object child : childHolders) {
            Object nested = scanSingleObjectFieldsAndMethods(child, targetInterface, null, visited);
            if (nested != null) return nested;
        }
        return null;
    }

    private static Object scanSingleObjectFieldsAndMethods(Object holder,
                                                           Class<?> targetInterface,
                                                           List<Object> childCollector,
                                                           IdentityHashMap<Object, Boolean> visited) {
        Class<?> cur = holder.getClass();
        while (cur != null && cur != Object.class) {
            // 1. Scan BOTH instance and static fields
            try {
                for (Field f : cur.getDeclaredFields()) {
                    try {
                        f.setAccessible(true);
                        Object val = Modifier.isStatic(f.getModifiers()) ? f.get(null) : f.get(holder);
                        if (val == null) continue;
                        if (targetInterface.isInstance(val)) {
                            return val;
                        }
                        if (childCollector != null && visited.put(val, Boolean.TRUE) == null) {
                            String cn = val.getClass().getName();
                            if (cn.startsWith("com.tencent.qqnt.kernel.")) {
                                childCollector.add(val);
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }
            } catch (Throwable ignored) {
            }

            // 2. Scan declared 0-arg methods whose return type matches targetInterface
            try {
                for (Method m : cur.getDeclaredMethods()) {
                    if (m.getParameterCount() == 0 && targetInterface.isAssignableFrom(m.getReturnType())) {
                        try {
                            m.setAccessible(true);
                            Object val = Modifier.isStatic(m.getModifiers()) ? m.invoke(null) : m.invoke(holder);
                            if (val != null && targetInterface.isInstance(val)) {
                                return val;
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
            cur = cur.getSuperclass();
        }
        return null;
    }

    private static Object obtainMsgService(ClassLoader cl, Object appRuntime) {
        Object kernelSvc = obtainKernelService(cl, appRuntime);
        Object ws = obtainWrapperSession(cl, kernelSvc);
        if (ws != null) {
            Object nativeMsgSvc = invokeZeroArg(ws, "getMsgService");
            if (nativeMsgSvc != null) {
                sCachedNativeMsgService = nativeMsgSvc;
            }
        }
        if (kernelSvc != null) {
            Object wrapperMsgSvc = invokeZeroArg(kernelSvc, "getMsgService");
            if (wrapperMsgSvc != null) {
                sCachedWrapperMsgService = wrapperMsgSvc;
            }
            if (sCachedNativeMsgService == null) {
                try {
                    Class<?> nativeIf = cl.loadClass("com.tencent.qqnt.kernel.nativeinterface.IKernelMsgService");
                    Object inner = findServiceInGraph(kernelSvc, nativeIf);
                    if (inner != null) {
                        sCachedNativeMsgService = inner;
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return sCachedNativeMsgService != null ? sCachedNativeMsgService : sCachedWrapperMsgService;
    }

    private static Object obtainRecentContactService(ClassLoader cl, Object appRuntime) {
        if (sCachedRecentService != null) {
            return sCachedRecentService;
        }
        Object kernelSvc = obtainKernelService(cl, appRuntime);
        Object ws = obtainWrapperSession(cl, kernelSvc);
        if (ws != null) {
            Object svc = invokeZeroArg(ws, "getRecentContactService");
            if (svc != null) {
                sCachedRecentService = svc;
                return svc;
            }
        }
        if (kernelSvc != null) {
            try {
                Class<?> nativeIf = cl.loadClass("com.tencent.qqnt.kernel.nativeinterface.IKernelRecentContactService");
                Object inner = findServiceInGraph(kernelSvc, nativeIf);
                if (inner != null) {
                    sCachedRecentService = inner;
                    return inner;
                }
            } catch (Throwable ignored) {
            }
            Object svc = invokeZeroArg(kernelSvc, "getRecentContactService");
            if (svc != null) {
                return svc;
            }
        }
        return null;
    }

    private static Object obtainBuddyService(ClassLoader cl, Object appRuntime) {
        if (sCachedBuddyService != null) return sCachedBuddyService;
        Object kernelSvc = obtainKernelService(cl, appRuntime);
        Object ws = obtainWrapperSession(cl, kernelSvc);
        if (ws != null) {
            Object svc = invokeZeroArg(ws, "getBuddyService");
            if (svc != null) {
                sCachedBuddyService = svc;
                return svc;
            }
        }
        if (kernelSvc != null) {
            try {
                Class<?> nativeIf = cl.loadClass("com.tencent.qqnt.kernel.nativeinterface.IKernelBuddyService");
                Object inner = findServiceInGraph(kernelSvc, nativeIf);
                if (inner != null) {
                    sCachedBuddyService = inner;
                    return inner;
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static Object obtainGroupService(ClassLoader cl, Object appRuntime) {
        if (sCachedGroupService != null) return sCachedGroupService;
        Object kernelSvc = obtainKernelService(cl, appRuntime);
        Object ws = obtainWrapperSession(cl, kernelSvc);
        if (ws != null) {
            Object svc = invokeZeroArg(ws, "getGroupService");
            if (svc != null) {
                sCachedGroupService = svc;
                return svc;
            }
        }
        if (kernelSvc != null) {
            try {
                Class<?> nativeIf = cl.loadClass("com.tencent.qqnt.kernel.nativeinterface.IKernelGroupService");
                Object inner = findServiceInGraph(kernelSvc, nativeIf);
                if (inner != null) {
                    sCachedGroupService = inner;
                    return inner;
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static void triggerMsgSyncQuietly(Object msgSvc) {
        try {
            invokeZeroArg(msgSvc, "startMsgSync");
        } catch (Throwable ignored) {
        }
    }

    public static String describeContactKey(Object contact) {
        if (contact == null) return "null";
        int cType = readInt(contact, "chatType", "getChatType", 0);
        String pUid = readString(contact, "peerUid", "getPeerUid");
        String gId = readString(contact, "guildId", "getGuildId");
        return cType + ":" + pUid + ":" + gId;
    }

    public static void prewarmSessionCacheQuietly(Context hostCtx, ClassLoader cl) {
        ClassLoader loader = cl != null ? cl : sHostClassLoader;
        if (loader == null) {
            return;
        }
        try {
            Object appRuntime = obtainAppRuntime(loader, false);
            if (!isRuntimeLoggedIn(appRuntime)) {
                return;
            }
            syncAccountSwitchIfNeeded(hostCtx != null ? hostCtx : sHostContext, appRuntime);
            if (PREWARMED_ONCE.get()) {
                return;
            }
            obtainMsgService(loader, appRuntime);
            registerPassiveMsgListenerIfPossible(loader, sCachedNativeMsgService);

            Object recentSvc = obtainRecentContactService(loader, appRuntime);
            if (recentSvc == null) {
                return;
            }
            List<Object> infos = fetchRecentContactList(loader, recentSvc);
            if (infos == null || infos.isEmpty()) {
                return;
            }
            PREWARMED_ONCE.set(true);
            for (Object info : infos) {
                if (info == null) continue;
                int cType = readInt(info, "chatType", "getChatType", 0);
                String pUid = readString(info, "peerUid", "getPeerUid");
                long pUinLong = readLong(info, "peerUin", "getPeerUin", 0L);
                String pUin = pUinLong > 0L ? String.valueOf(pUinLong) : "";
                String gId = readString(info, "guildId", "getGuildId");
                String remark = readString(info, "remark", "getRemark");
                String peerName = readString(info, "peerName", "getPeerName");
                if (cType == 0 && !TextUtils.isEmpty(pUid)) {
                    cType = pUid.startsWith("u_") ? ReplyProtocol.NT_CHAT_C2C : ReplyProtocol.NT_CHAT_GROUP;
                }
                if (cType > 0 && !TextUtils.isEmpty(pUid)) {
                    PeerCache.recordPeerAliasesBulk(hostCtx, cType, pUid, pUin, gId, remark, peerName);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static boolean isSelfChatIntentionalTitle(String rawTitle, Object appRuntime) {
        if (TextUtils.isEmpty(rawTitle)) return false;
        String norm = PeerCache.normalizeTitle(rawTitle);
        if ("我的手机".equals(norm) || "我的设备".equals(norm) || "我的电脑".equals(norm) || "我".equals(norm)) {
            return true;
        }
        if (appRuntime != null) {
            String selfNick = callStringGetter(appRuntime, "getCurrentNickname");
            if (!TextUtils.isEmpty(selfNick) && PeerCache.exactNormalizedTitleMatch(norm, selfNick)) {
                return true;
            }
        }
        return false;
    }

    public static ResolveResult resolveNtContact(Context hostCtx, ClassLoader cl, ReplyProtocol.RouteHint hint) {
        ClassLoader loader = cl != null ? cl : sHostClassLoader;
        if (loader == null || hint == null) {
            return new ResolveResult(null, "cl=0");
        }
        Object appRuntime = obtainAppRuntime(loader, false);
        syncAccountSwitchIfNeeded(hostCtx != null ? hostCtx : sHostContext, appRuntime);

        int chatType = hint.chatType;
        String peerUid = hint.peerUid;
        String peerUin = hint.peerUin;
        String guildId = hint.guildId == null ? "" : hint.guildId;
        boolean sawAmbiguousTitle = false;

        if (!TextUtils.isEmpty(peerUid) && chatType == ReplyProtocol.NT_CHAT_UNKNOWN) {
            chatType = peerUid.startsWith("u_") ? ReplyProtocol.NT_CHAT_C2C : ReplyProtocol.NT_CHAT_GROUP;
        }

        if ((chatType == ReplyProtocol.NT_CHAT_GROUP || chatType == ReplyProtocol.NT_CHAT_DISCUSS)
                && TextUtils.isEmpty(peerUid) && !TextUtils.isEmpty(peerUin)) {
            peerUid = peerUin;
        }

        // 1. Convert verified numeric friend UIN -> "u_..." peerUid
        if (TextUtils.isEmpty(peerUid) && !TextUtils.isEmpty(peerUin)) {
            String cachedUid = PeerCache.lookupUidByUin(hostCtx, peerUin);
            if (TextUtils.isEmpty(cachedUid)) {
                cachedUid = convertUinToUidFast(loader, peerUin);
                if (!TextUtils.isEmpty(cachedUid)) {
                    PeerCache.recordPeer(hostCtx, ReplyProtocol.NT_CHAT_C2C, cachedUid, peerUin, guildId, hint.title);
                }
            }
            if (!TextUtils.isEmpty(cachedUid)) {
                peerUid = cachedUid;
                if (chatType == ReplyProtocol.NT_CHAT_UNKNOWN) {
                    chatType = cachedUid.startsWith("u_") ? ReplyProtocol.NT_CHAT_C2C : ReplyProtocol.NT_CHAT_GROUP;
                }
            }
        }

        // 2. Live NTQQ RecentContactService query FIRST when peerUid is absent (gives authoritative unreadCnt > 0 disambiguation!)
        AtomicInteger rcCount = new AtomicInteger(-1);
        AtomicBoolean rcAmbiguous = new AtomicBoolean(false);
        if (TextUtils.isEmpty(peerUid) || chatType == ReplyProtocol.NT_CHAT_UNKNOWN) {
            PeerCache.CachedPeer queried = null;
            int nonEmptyMisses = 0;
            for (int attempt = 0; attempt < 14; attempt++) {
                rcAmbiguous.set(false);
                queried = queryRecentContactsForMatch(
                        hostCtx, loader, peerUin, hint.title, chatType, rcCount, rcAmbiguous
                );
                if (queried != null || rcAmbiguous.get()) {
                    break;
                }
                if (rcCount.get() > 0) {
                    nonEmptyMisses++;
                    if (nonEmptyMisses >= 2) {
                        break;
                    }
                }
                try {
                    Thread.sleep(230L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            if (rcAmbiguous.get()) {
                sawAmbiguousTitle = true;
            } else if (queried != null && !TextUtils.isEmpty(queried.peerUid)) {
                peerUid = queried.peerUid;
                if (chatType == ReplyProtocol.NT_CHAT_UNKNOWN) chatType = queried.chatType;
                if (TextUtils.isEmpty(guildId)) guildId = queried.guildId;
            }
        }

        // 3. Unambiguous in-memory PeerCache title lookup (only if RecentContactService had 0 ambiguity)
        if (!sawAmbiguousTitle && TextUtils.isEmpty(peerUid) && !TextUtils.isEmpty(hint.title)) {
            PeerCache.TitleLookupResult byTitle = PeerCache.lookupUnambiguousByTitle(
                    hint.title, chatType, 2 * 60 * 60 * 1000L
            );
            if (byTitle.ambiguous) {
                sawAmbiguousTitle = true;
            } else if (byTitle.peer != null && !TextUtils.isEmpty(byTitle.peer.peerUid)) {
                peerUid = byTitle.peer.peerUid;
                if (chatType == ReplyProtocol.NT_CHAT_UNKNOWN) chatType = byTitle.peer.chatType;
                if (TextUtils.isEmpty(guildId)) guildId = byTitle.peer.guildId;
            }
        }

        // 4. Roster fallback (Friends & Troop list) supporting both 1:1 numeric peerUin AND strict 1:1 title match
        AtomicInteger fbCount = new AtomicInteger(0);
        AtomicBoolean fbAmbiguous = new AtomicBoolean(false);
        if (!sawAmbiguousTitle && (TextUtils.isEmpty(peerUid) || chatType == ReplyProtocol.NT_CHAT_UNKNOWN)
                && (!TextUtils.isEmpty(hint.title) || !TextUtils.isEmpty(peerUin))) {
            PeerCache.CachedPeer fromRoster = queryFriendsAndGroupsByTitle(
                    hostCtx, loader, peerUin, hint.title, chatType, fbCount, fbAmbiguous
            );
            if (fbAmbiguous.get()) {
                sawAmbiguousTitle = true;
            } else if (fromRoster != null && !TextUtils.isEmpty(fromRoster.peerUid)) {
                peerUid = fromRoster.peerUid;
                if (chatType == ReplyProtocol.NT_CHAT_UNKNOWN) chatType = fromRoster.chatType;
            }
        }

        if (sawAmbiguousTitle && TextUtils.isEmpty(peerUid)) {
            return new ResolveResult(null, ReplyProtocol.ERR_AMBIGUOUS_TITLE);
        }

        if (chatType <= 0 || TextUtils.isEmpty(peerUid)) {
            String diag = "ws=" + (sCachedWrapperSession != null ? 1 : 0)
                    + ",rc=" + rcCount.get()
                    + ",fb=" + fbCount.get()
                    + ",uin=" + (TextUtils.isEmpty(peerUin) ? 0 : 1);
            return new ResolveResult(null, diag);
        }

        // 5. FINAL ZERO-MISROUTE FIREWALL:
        //    (a) Strict chatType <-> peerUid format mutual exclusion
        if (!ReplyProtocol.isCompatibleChatTypeAndUid(chatType, peerUid)) {
            return new ResolveResult(null, ReplyProtocol.ERR_TYPE_UID_MISMATCH);
        }
        //    (b) Self-UID hijack guard: block accidental selfUid extraction when notification belongs to another person
        if (appRuntime != null && !hint.directVerified) {
            String selfUid = readString(appRuntime, "mCurrentUid", "getCurrentUid");
            if (!TextUtils.isEmpty(selfUid) && selfUid.trim().equals(peerUid.trim())
                    && !isSelfChatIntentionalTitle(hint.title, appRuntime)) {
                return new ResolveResult(null, ReplyProtocol.ERR_SELF_UID_GUARD);
            }
        }

        Object contact = constructContact(loader, chatType, peerUid, guildId);
        return new ResolveResult(contact, contact != null ? "ok" : "ctor_fail");
    }

    private static PeerCache.CachedPeer queryRecentContactsForMatch(Context hostCtx,
                                                                    ClassLoader cl,
                                                                    final String targetUin,
                                                                    final String targetTitle,
                                                                    final int expectedChatType,
                                                                    AtomicInteger outCount,
                                                                    AtomicBoolean outAmbiguous) {
        try {
            Object appRuntime = obtainAppRuntime(cl, false);
            Object recentSvc = obtainRecentContactService(cl, appRuntime);
            if (recentSvc == null) {
                outCount.set(-2);
                return null;
            }

            List<Object> infos = fetchRecentContactList(cl, recentSvc);
            if (infos == null) {
                outCount.set(-3);
                return null;
            }
            outCount.set(infos.size());
            if (infos.isEmpty()) return null;

            Map<String, PeerCache.CachedPeer> unreadMatches = new HashMap<>();
            Map<String, PeerCache.CachedPeer> allMatches = new HashMap<>();

            for (Object info : infos) {
                if (info == null) continue;
                int cType = readInt(info, "chatType", "getChatType", 0);
                String pUid = readString(info, "peerUid", "getPeerUid");
                long pUinLong = readLong(info, "peerUin", "getPeerUin", 0L);
                String pUin = pUinLong > 0L ? String.valueOf(pUinLong) : "";
                String gId = readString(info, "guildId", "getGuildId");
                String remark = readString(info, "remark", "getRemark");
                String peerName = readString(info, "peerName", "getPeerName");
                long unreadCnt = readLong(info, "unreadCnt", "getUnreadCnt", 0L);

                if (cType == 0 && !TextUtils.isEmpty(pUid)) {
                    cType = pUid.startsWith("u_") ? ReplyProtocol.NT_CHAT_C2C : ReplyProtocol.NT_CHAT_GROUP;
                }
                if (!ReplyProtocol.isCompatibleChatTypeAndUid(cType, pUid)) {
                    continue;
                }

                String primaryDisplay = !TextUtils.isEmpty(remark) ? remark : peerName;
                PeerCache.recordPeerAliasesBulk(hostCtx, cType, pUid, pUin, gId, primaryDisplay);

                if (expectedChatType > 0 && expectedChatType != cType) {
                    continue;
                }

                // Exact numeric UIN / peerUid match is always 1-to-1 authoritative
                if (!TextUtils.isEmpty(targetUin) && (targetUin.equals(pUin) || targetUin.equals(pUid))) {
                    return new PeerCache.CachedPeer(cType, pUid, pUin, gId, primaryDisplay);
                }

                if (!TextUtils.isEmpty(targetTitle)) {
                    boolean matched;
                    if (cType == ReplyProtocol.NT_CHAT_GROUP || cType == ReplyProtocol.NT_CHAT_DISCUSS) {
                        // STRICT GROUP RULE: match ONLY group remark or group name — NEVER sendNickName / sendMemberName!
                        matched = PeerCache.groupTitleMatches(targetTitle, remark)
                                || PeerCache.groupTitleMatches(targetTitle, peerName);
                    } else {
                        // STRICT C2C RULE: exact normalized match against primary display name (remark if set, else nickname)
                        matched = PeerCache.exactNormalizedTitleMatch(targetTitle, primaryDisplay);
                    }
                    if (matched) {
                        PeerCache.CachedPeer candidate = new PeerCache.CachedPeer(cType, pUid, pUin, gId, primaryDisplay);
                        allMatches.put(pUid, candidate);
                        if (unreadCnt > 0) {
                            unreadMatches.put(pUid, candidate);
                        }
                    }
                }
            }

            // Disambiguate by unreadCnt > 0 first:
            if (unreadMatches.size() == 1) {
                return unreadMatches.values().iterator().next();
            }
            if (unreadMatches.size() > 1) {
                // 2+ same-named conversations BOTH have unread messages -> FAIL CLOSED!
                outAmbiguous.set(true);
                return null;
            }
            if (allMatches.size() == 1) {
                return allMatches.values().iterator().next();
            }
            if (allMatches.size() > 1) {
                outAmbiguous.set(true);
                return null;
            }
        } catch (Throwable t) {
            HookCompat.log(TAG + "queryRecentContacts error: " + t.getClass().getSimpleName());
        }
        return null;
    }

    private static PeerCache.CachedPeer queryFriendsAndGroupsByTitle(Context hostCtx,
                                                                     ClassLoader cl,
                                                                     String targetUin,
                                                                     String targetTitle,
                                                                     int expectedChatType,
                                                                     AtomicInteger outScanned,
                                                                     AtomicBoolean outAmbiguous) {
        Map<String, PeerCache.CachedPeer> unique = new HashMap<>();
        Object appRuntime = obtainAppRuntime(cl, false);

        // A. QRoute IFriendsInfoService (getAllFriend)
        if (expectedChatType == ReplyProtocol.NT_CHAT_UNKNOWN || expectedChatType == ReplyProtocol.NT_CHAT_C2C) {
            try {
                Object friendsApi = obtainQRouteApi(cl, "com.tencent.qqnt.ntrelation.friendsinfo.api.IFriendsInfoService");
                if (friendsApi != null) {
                    for (Method m : friendsApi.getClass().getMethods()) {
                        if (m.getParameterCount() <= 1 && List.class.isAssignableFrom(m.getReturnType())
                                && (m.getName().contains("AllFriend") || m.getName().contains("FriendList"))) {
                            Object res = m.getParameterCount() == 0
                                    ? m.invoke(friendsApi)
                                    : (m.getParameterTypes()[0] == String.class ? m.invoke(friendsApi, "NachtZero") : null);
                            if (res instanceof Collection) {
                                for (Object item : (Collection<?>) res) {
                                    if (item == null) continue;
                                    outScanned.incrementAndGet();
                                    String uid = readString(item, "uid", "getUid");
                                    String uin = readString(item, "uin", "getUin");
                                    String remark = readString(item, "remark", "getRemark");
                                    String nick = readString(item, "nick", "getNick");
                                    if (ReplyProtocol.isCompatibleChatTypeAndUid(ReplyProtocol.NT_CHAT_C2C, uid)) {
                                        String primaryDisplay = !TextUtils.isEmpty(remark) ? remark : nick;
                                        PeerCache.recordPeerAliasesBulk(hostCtx, ReplyProtocol.NT_CHAT_C2C, uid, uin, "", primaryDisplay);
                                        if (!TextUtils.isEmpty(targetUin) && targetUin.equals(uin)) {
                                            return new PeerCache.CachedPeer(ReplyProtocol.NT_CHAT_C2C, uid, uin, "", primaryDisplay);
                                        }
                                        if (!TextUtils.isEmpty(targetTitle) && PeerCache.exactNormalizedTitleMatch(targetTitle, primaryDisplay)) {
                                            unique.put(uid, new PeerCache.CachedPeer(
                                                    ReplyProtocol.NT_CHAT_C2C, uid, uin, "", primaryDisplay));
                                        }
                                    }
                                }
                                break;
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }

        // B. JNI IKernelBuddyService
        if (unique.isEmpty() && (expectedChatType == ReplyProtocol.NT_CHAT_UNKNOWN || expectedChatType == ReplyProtocol.NT_CHAT_C2C)) {
            try {
                Object buddySvc = obtainBuddyService(cl, appRuntime);
                if (buddySvc != null) {
                    Class<?> buddyCb = HookCompat.findClassIfExists(
                            "com.tencent.qqnt.kernel.nativeinterface.IBuddyListCallback", cl);
                    if (buddyCb != null) {
                        final CountDownLatch latch = new CountDownLatch(1);
                        final AtomicReference<Collection<?>> catsRef = new AtomicReference<>();
                        Object cb = Proxy.newProxyInstance(cl, new Class<?>[]{buddyCb}, new InvocationHandler() {
                            @Override
                            public Object invoke(Object proxy, Method method, Object[] args) {
                                Object objRes = handleProxyObjectMethod(proxy, method, args, "NachtZeroBuddyCb");
                                if (objRes != NOT_OBJECT_METHOD) return objRes;
                                if (args != null) {
                                    for (Object a : args) {
                                        if (a instanceof Collection) {
                                            catsRef.set((Collection<?>) a);
                                            break;
                                        }
                                    }
                                }
                                latch.countDown();
                                return defaultProxyReturn(method);
                            }
                        });
                        for (Method m : buddySvc.getClass().getMethods()) {
                            if (m.getParameterCount() == 2 && m.getParameterTypes()[0] == boolean.class
                                    && m.getParameterTypes()[1] == buddyCb) {
                                m.invoke(buddySvc, false, cb);
                                latch.await(1400L, TimeUnit.MILLISECONDS);
                                break;
                            }
                        }
                        Collection<?> cats = catsRef.get();
                        if (cats != null) {
                            for (Object cat : cats) {
                                Object buddyInfos = readObject(cat, "buddyInfos", "getBuddyInfos");
                                if (buddyInfos instanceof Collection) {
                                    for (Object bi : (Collection<?>) buddyInfos) {
                                        if (bi == null) continue;
                                        outScanned.incrementAndGet();
                                        String uid = readString(bi, "uid", "getUid");
                                        long uinL = readLong(bi, "uin", "getUin", 0L);
                                        String uin = uinL > 0 ? String.valueOf(uinL) : "";
                                        String remark = readString(bi, "remark", "getRemark");
                                        String nick = readString(bi, "nick", "getNick");
                                        if (ReplyProtocol.isCompatibleChatTypeAndUid(ReplyProtocol.NT_CHAT_C2C, uid)) {
                                            String primaryDisplay = !TextUtils.isEmpty(remark) ? remark : nick;
                                            PeerCache.recordPeerAliasesBulk(hostCtx, ReplyProtocol.NT_CHAT_C2C, uid, uin, "", primaryDisplay);
                                            if (!TextUtils.isEmpty(targetUin) && targetUin.equals(uin)) {
                                                return new PeerCache.CachedPeer(ReplyProtocol.NT_CHAT_C2C, uid, uin, "", primaryDisplay);
                                            }
                                            if (!TextUtils.isEmpty(targetTitle) && PeerCache.exactNormalizedTitleMatch(targetTitle, primaryDisplay)) {
                                                unique.put(uid, new PeerCache.CachedPeer(
                                                        ReplyProtocol.NT_CHAT_C2C, uid, uin, "", primaryDisplay));
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }

        // C. QRoute ITroopListRepoApi for Group Chats (also run when expectedChatType == UNKNOWN to detect Friend-vs-Group same-name collision!)
        if (expectedChatType == ReplyProtocol.NT_CHAT_UNKNOWN || expectedChatType == ReplyProtocol.NT_CHAT_GROUP) {
            try {
                Object troopApi = obtainQRouteApi(cl, "com.tencent.qqnt.troop.ITroopListRepoApi");
                if (troopApi != null) {
                    for (Method m : troopApi.getClass().getMethods()) {
                        if (m.getParameterCount() == 0 && List.class.isAssignableFrom(m.getReturnType())
                                && m.getName().toLowerCase().contains("trooplist")) {
                            Object listObj = m.invoke(troopApi);
                            if (listObj instanceof Collection) {
                                for (Object tr : (Collection<?>) listObj) {
                                    if (tr == null) continue;
                                    outScanned.incrementAndGet();
                                    String gUin = readString(tr, "troopuin", "getTroopUin");
                                    if (TextUtils.isEmpty(gUin)) gUin = readString(tr, "groupCode", "getGroupCode");
                                    String gRemark = readString(tr, "troopRemark", "getTroopRemark");
                                    String gName = readString(tr, "troopname", "getTroopName");
                                    String primaryGroupDisplay = !TextUtils.isEmpty(gRemark) ? gRemark : gName;
                                    if (ReplyProtocol.isCompatibleChatTypeAndUid(ReplyProtocol.NT_CHAT_GROUP, gUin)) {
                                        if (!TextUtils.isEmpty(targetUin) && targetUin.equals(gUin)) {
                                            return new PeerCache.CachedPeer(ReplyProtocol.NT_CHAT_GROUP, gUin, gUin, "", primaryGroupDisplay);
                                        }
                                        if (!TextUtils.isEmpty(targetTitle)
                                                && (PeerCache.groupTitleMatches(targetTitle, gRemark)
                                                || PeerCache.groupTitleMatches(targetTitle, gName))) {
                                            unique.put("group:" + gUin, new PeerCache.CachedPeer(
                                                    ReplyProtocol.NT_CHAT_GROUP, gUin, gUin, "", primaryGroupDisplay));
                                        }
                                    }
                                }
                                break;
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }

        if (unique.size() == 1) {
            return unique.values().iterator().next();
        }
        if (unique.size() > 1) {
            outAmbiguous.set(true);
        }
        return null;
    }

    private static long normalizeEpochSec(long rawTime) {
        if (rawTime <= 0L) return 0L;
        return rawTime > 10_000_000_000L ? (rawTime / 1000L) : rawTime;
    }

    @SuppressWarnings("unchecked")
    private static List<Object> fetchRecentContactList(ClassLoader cl, Object recentSvc) {
        // Method A: getRecentContactInfos / getRecentContactList (1-arg IKernelRecentGetContactCallback)
        try {
            Class<?> cbInterface = cl.loadClass("com.tencent.qqnt.kernel.nativeinterface.IKernelRecentGetContactCallback");
            List<Method> candidateMethods = new ArrayList<>();
            for (Method m : recentSvc.getClass().getMethods()) {
                if (m.getParameterCount() == 1 && m.getParameterTypes()[0] == cbInterface) {
                    if ("getRecentContactInfos".equals(m.getName())) {
                        candidateMethods.add(0, m);
                    } else {
                        candidateMethods.add(m);
                    }
                }
            }
            for (Method m : candidateMethods) {
                final CountDownLatch latch = new CountDownLatch(1);
                final AtomicReference<List<Object>> contactsRef = new AtomicReference<>();
                Object cbProxy = Proxy.newProxyInstance(cl, new Class<?>[]{cbInterface}, new InvocationHandler() {
                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        Object objRes = handleProxyObjectMethod(proxy, method, args, "NachtZeroRecentCb");
                        if (objRes != NOT_OBJECT_METHOD) return objRes;
                        if (args != null) {
                            for (Object arg : args) {
                                if (arg instanceof List) {
                                    contactsRef.set((List<Object>) arg);
                                    break;
                                }
                            }
                        }
                        latch.countDown();
                        return defaultProxyReturn(method);
                    }
                });
                m.invoke(recentSvc, cbProxy);
                latch.await(1600L, TimeUnit.MILLISECONDS);
                List<Object> res = contactsRef.get();
                if (res != null && !res.isEmpty()) {
                    return res;
                }
            }
        } catch (Throwable ignored) {
        }

        // Method B: getRecentContactListSnapShot(int count, IKernelRecentSnapShotCallback)
        try {
            Class<?> snapCbIf = cl.loadClass("com.tencent.qqnt.kernel.nativeinterface.IKernelRecentSnapShotCallback");
            for (Method m : recentSvc.getClass().getMethods()) {
                if (m.getParameterCount() == 2
                        && (m.getParameterTypes()[0] == int.class || m.getParameterTypes()[0] == Integer.class)
                        && m.getParameterTypes()[1] == snapCbIf) {
                    final CountDownLatch latch = new CountDownLatch(1);
                    final AtomicReference<List<Object>> contactsRef = new AtomicReference<>();
                    Object cbProxy = Proxy.newProxyInstance(cl, new Class<?>[]{snapCbIf}, new InvocationHandler() {
                        @Override
                        public Object invoke(Object proxy, Method method, Object[] args) {
                            Object objRes = handleProxyObjectMethod(proxy, method, args, "NachtZeroSnapCb");
                            if (objRes != NOT_OBJECT_METHOD) return objRes;
                            if (args != null) {
                                for (Object arg : args) {
                                    if (arg != null && arg.getClass().getName().endsWith("CompleteRecentContactInfo")) {
                                        Object listObj = readObject(arg, "contactList", "getContactList");
                                        if (listObj instanceof List) {
                                            contactsRef.set((List<Object>) listObj);
                                        }
                                    }
                                }
                            }
                            latch.countDown();
                            return defaultProxyReturn(method);
                        }
                    });
                    m.invoke(recentSvc, 100, cbProxy);
                    latch.await(1400L, TimeUnit.MILLISECONDS);
                    List<Object> res = contactsRef.get();
                    if (res != null && !res.isEmpty()) {
                        return res;
                    }
                    break;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static Class<?> loadNtClass(ClassLoader cl, String simpleName) {
        if (cl == null || TextUtils.isEmpty(simpleName)) return null;
        String[] pkgs = {
                "com.tencent.qqnt.kernelpublic.nativeinterface.",
                "com.tencent.qqnt.kernel.nativeinterface."
        };
        for (String p : pkgs) {
            try {
                return cl.loadClass(p + simpleName);
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static Class<?> discoverContactClassFromServices(ClassLoader cl) {
        List<Object> svcs = new ArrayList<>();
        Object qMsg = obtainQRouteApi(cl, "com.tencent.qqnt.msg.api.IMsgService");
        if (qMsg != null) svcs.add(qMsg);
        if (sCachedNativeMsgService != null) svcs.add(sCachedNativeMsgService);
        if (sCachedWrapperMsgService != null) svcs.add(sCachedWrapperMsgService);
        for (Object svc : svcs) {
            for (Method m : svc.getClass().getMethods()) {
                if (!"sendMsg".equals(m.getName()) && !"setMsgRead".equals(m.getName())) continue;
                for (Class<?> pt : m.getParameterTypes()) {
                    if (!pt.isPrimitive() && !pt.isInterface()
                            && pt != Long.class && pt != Integer.class && pt != String.class
                            && !Collection.class.isAssignableFrom(pt)
                            && !Map.class.isAssignableFrom(pt)) {
                        return pt;
                    }
                }
            }
        }
        return null;
    }

    private static Object buildContactForClass(Class<?> contactCls, int chatType, String peerUid, String guildId) {
        if (contactCls == null) return null;
        String safeGuild = guildId == null ? "" : guildId;
        try {
            for (Constructor<?> ctor : contactCls.getDeclaredConstructors()) {
                Class<?>[] p = ctor.getParameterTypes();
                if (p.length == 3 && (p[0] == int.class || p[0] == Integer.class)
                        && p[1] == String.class && p[2] == String.class) {
                    ctor.setAccessible(true);
                    return ctor.newInstance(chatType, peerUid, safeGuild);
                }
            }
            for (Constructor<?> ctor : contactCls.getDeclaredConstructors()) {
                Class<?>[] p = ctor.getParameterTypes();
                if (p.length == 2 && (p[0] == int.class || p[0] == Integer.class)
                        && p[1] == String.class) {
                    ctor.setAccessible(true);
                    Object c = ctor.newInstance(chatType, peerUid);
                    setFieldOrSetter(c, "guildId", "setGuildId", safeGuild);
                    return c;
                }
            }
            Object c = instantiateWithDefaults(contactCls);
            setFieldOrSetter(c, "chatType", "setChatType", chatType);
            setFieldOrSetter(c, "peerUid", "setPeerUid", peerUid);
            setFieldOrSetter(c, "guildId", "setGuildId", safeGuild);
            return c;
        } catch (Throwable t) {
            HookCompat.log(TAG + "buildContactForClass(" + contactCls.getName() + ") failed: " + t);
            return null;
        }
    }

    private static Object constructContact(ClassLoader cl, int chatType, String peerUid, String guildId) {
        Class<?> contactCls = sCachedContactClass;
        if (contactCls == null || (cl != null && contactCls.getClassLoader() != cl)) {
            contactCls = loadNtClass(cl, "Contact");
            if (contactCls == null) {
                contactCls = discoverContactClassFromServices(cl);
            }
            if (contactCls != null) {
                sCachedContactClass = contactCls;
            }
        }
        return buildContactForClass(contactCls, chatType, peerUid, guildId);
    }

    private static Boolean queryIsMsfConnected(Object appRuntime) {
        if (appRuntime == null) return null;
        try {
            Method m = sCachedIsMsfConnectMethod;
            if (m == null && !sIsMsfConnectResolved) {
                sIsMsfConnectResolved = true;
                try {
                    m = appRuntime.getClass().getMethod("isMSFConnect");
                    sCachedIsMsfConnectMethod = m;
                } catch (NoSuchMethodException ignored) {
                }
            } else if (m != null && !m.getDeclaringClass().isInstance(appRuntime)) {
                m = appRuntime.getClass().getMethod("isMSFConnect");
                sCachedIsMsfConnectMethod = m;
            }
            if (m != null) {
                Object res = m.invoke(appRuntime);
                if (res instanceof Boolean) {
                    return (Boolean) res;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static void awaitMsfTransportReady(ClassLoader cl, long maxWaitMs) {
        Object appRuntime = obtainAppRuntime(cl, false);
        if (appRuntime == null) return;
        Boolean initial = queryIsMsfConnected(appRuntime);
        if (initial == null || initial.booleanValue()) {
            return;
        }
        kickstartMsfServiceQuietly(sHostContext, ReplyProtocol.PKG_QQ);
        HookCompat.log(TAG + "Waiting for cold :MSF transport connection before sendTextReply...");
        long deadline = System.currentTimeMillis() + maxWaitMs;
        while (System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(110L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return;
            }
            Object rt = obtainAppRuntime(cl, false);
            Boolean connected = queryIsMsfConnected(rt != null ? rt : appRuntime);
            if (connected != null && connected.booleanValue()) {
                HookCompat.log(TAG + ":MSF connected -> settling 150ms for RegisterProxy sync");
                try {
                    Thread.sleep(150L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
                return;
            }
        }
        HookCompat.log(TAG + ":MSF wait reached " + maxWaitMs + "ms budget, proceeding to NTQQ outbox send");
    }

    public static SendResult sendTextReply(ClassLoader cl, Object contact, String replyText) {
        ClassLoader loader = cl != null ? cl : sHostClassLoader;
        if (loader == null || contact == null || TextUtils.isEmpty(replyText)) {
            return new SendResult(false, "none", "参数为空");
        }

        ArrayList<Object> elements;
        try {
            elements = buildTextElements(loader, replyText);
        } catch (Throwable t) {
            return new SendResult(false, "buildTextElements", t.getClass().getSimpleName());
        }
        if (elements == null || elements.isEmpty()) {
            return new SendResult(false, "buildTextElements", "MsgElement为空");
        }

        int chatType = readInt(contact, "chatType", "getChatType", ReplyProtocol.NT_CHAT_C2C);
        String verifyUid = readString(contact, "peerUid", "getPeerUid");
        if (!ReplyProtocol.isCompatibleChatTypeAndUid(chatType, verifyUid)) {
            return new SendResult(false, "firewall", ReplyProtocol.ERR_TYPE_UID_MISMATCH);
        }

        // Ensure :MSF transport is bound & online on cold NPatch boot (~3.4s when :MSF was dead, 0ms when warm)
        awaitMsfTransportReady(loader, 5_600L);

        SendResult firstTry = sendTextReplyOnce(loader, contact, elements, chatType);
        if (firstTry.success || firstTry.inFlightEnqueued) {
            return firstTry;
        }

        // Only if synchronously rejected with explicit error code (NOT enqueued in-flight), settle 650ms and retry once
        HookCompat.log(TAG + "First cold sendMsg attempt synchronously rejected (" + firstTry.detail + "), retrying once after 650ms");
        try {
            Thread.sleep(650L);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return firstTry;
        }
        return sendTextReplyOnce(loader, contact, elements, chatType);
    }

    private static SendResult sendTextReplyOnce(ClassLoader loader,
                                                Object contact,
                                                ArrayList<Object> elements,
                                                int chatType) {
        String lastDetail = "未找到可用MsgService";

        // Path 1: Official QRoute IMsgService (handles msgId allocation + DB + outbox atomically).
        // CRITICAL ZERO-DUPLICATE RULE: If r1.success OR r1.inFlightEnqueued (weak-network TCP ACK
        // still pending after clean enqueue), RETURN IMMEDIATELY and NEVER fall through to Path 2!
        Object qrouteMsgSvc = obtainQRouteApi(loader, "com.tencent.qqnt.msg.api.IMsgService");
        if (qrouteMsgSvc != null) {
            SendResult r1 = invokeSendMsgOnService(loader, qrouteMsgSvc, 0L, contact, elements, "QRoute.IMsgService", true);
            if (r1.success || r1.inFlightEnqueued) {
                return r1;
            }
            lastDetail = r1.detail;
        }

        // Path 2: Unobfuscated JNI IKernelMsgService$CppProxy (and wrapper fallback), ONLY reached if
        // QRoute.IMsgService was unavailable or synchronously rejected the call without enqueueing!
        Object appRuntime = obtainAppRuntime(loader, false);
        syncAccountSwitchIfNeeded(sHostContext, appRuntime);
        obtainMsgService(loader, appRuntime);

        List<Object> candidates = new ArrayList<>();
        if (sCachedNativeMsgService != null) candidates.add(sCachedNativeMsgService);
        if (sCachedWrapperMsgService != null && sCachedWrapperMsgService != sCachedNativeMsgService
                && sCachedWrapperMsgService != qrouteMsgSvc) {
            candidates.add(sCachedWrapperMsgService);
        }

        for (Object svc : candidates) {
            String svcLabel = svc.getClass().getSimpleName();
            long allocatedId = allocateMsgIdIfSupported(svc, chatType);
            long primaryId = allocatedId != 0L ? allocatedId : 0L;
            SendResult rPrimary = invokeSendMsgOnService(
                    loader, svc, primaryId, contact, elements,
                    svcLabel + (primaryId != 0L ? "(id)" : "(0)"), false
            );
            if (rPrimary.success || rPrimary.inFlightEnqueued) {
                return rPrimary;
            }
            lastDetail = rPrimary.detail;

            if (primaryId != 0L) {
                SendResult rZero = invokeSendMsgOnService(loader, svc, 0L, contact, elements, svcLabel + "(0)", false);
                if (rZero.success || rZero.inFlightEnqueued) {
                    return rZero;
                }
                lastDetail = rZero.detail;
            }
        }

        return new SendResult(false, "all", lastDetail);
    }

    private static ArrayList<Object> buildTextElements(ClassLoader cl, String text) throws Exception {
        // 1. Official QRoute IMsgUtilApi.createTextElement (plus obfuscation-proof 1-arg signature fallback!)
        try {
            Object utilApi = obtainQRouteApi(cl, "com.tencent.qqnt.msg.api.IMsgUtilApi");
            if (utilApi != null) {
                Method cachedElemM = sCachedCreateTextElemMethod;
                if (cachedElemM != null && cachedElemM.getDeclaringClass().isInstance(utilApi)) {
                    Object elem = cachedElemM.invoke(utilApi, text);
                    if (elem != null) {
                        ArrayList<Object> list = new ArrayList<>(1);
                        list.add(elem);
                        return list;
                    }
                }
                Method namedMatch = null;
                Method sigFallback = null;
                for (Method m : utilApi.getClass().getMethods()) {
                    if (m.getParameterCount() == 1
                            && (m.getParameterTypes()[0] == String.class || m.getParameterTypes()[0] == CharSequence.class)
                            && !m.getReturnType().isPrimitive()
                            && m.getReturnType() != void.class
                            && m.getReturnType() != String.class
                            && m.getReturnType() != Object.class) {
                        if ("createTextElement".equals(m.getName())) {
                            namedMatch = m;
                            break;
                        }
                        if (m.getReturnType().getSimpleName().endsWith("MsgElement")) {
                            sigFallback = m;
                        }
                    }
                }
                Method chosen = namedMatch != null ? namedMatch : sigFallback;
                if (chosen != null) {
                    sCachedCreateTextElemMethod = chosen;
                    Object elem = chosen.invoke(utilApi, text);
                    if (elem != null) {
                        ArrayList<Object> list = new ArrayList<>(1);
                        list.add(elem);
                        return list;
                    }
                }
            }
        } catch (Throwable ignored) {
        }

        // 2. Manual Djinni TextElement + MsgElement across kernelpublic & kernel packages
        //    with non-null empty Djinni collections/strings so JNI C++ marshaling NEVER throws NPE!
        Class<?> textElemCls = loadNtClass(cl, "TextElement");
        Class<?> msgElemCls = loadNtClass(cl, "MsgElement");
        if (textElemCls == null || msgElemCls == null) {
            throw new ClassNotFoundException("TextElement/MsgElement not found");
        }
        Object textElem = instantiateWithDefaults(textElemCls);
        populateNonNullDjinniContainers(textElem);
        setFieldOrSetter(textElem, "content", "setContent", text);
        if (readObject(textElem, "atUid", "getAtUid") == null) {
            setFieldOrSetter(textElem, "atUid", "setAtUid", "");
        }
        if (readObject(textElem, "atNtUid", "getAtNtUid") == null) {
            setFieldOrSetter(textElem, "atNtUid", "setAtNtUid", "");
        }

        Object msgElem = instantiateWithDefaults(msgElemCls);
        populateNonNullDjinniContainers(msgElem);
        setFieldOrSetter(msgElem, "elementType", "setElementType", 1);
        setFieldOrSetter(msgElem, "textElement", "setTextElement", textElem);

        ArrayList<Object> list = new ArrayList<>(1);
        list.add(msgElem);
        return list;
    }

    private static void populateNonNullDjinniContainers(Object djinniObj) {
        if (djinniObj == null) return;
        Class<?> cur = djinniObj.getClass();
        while (cur != null && cur != Object.class) {
            try {
                for (Field f : cur.getDeclaredFields()) {
                    if (Modifier.isStatic(f.getModifiers())) continue;
                    f.setAccessible(true);
                    if (f.get(djinniObj) != null) continue;
                    Class<?> ft = f.getType();
                    if (ft == ArrayList.class || ft == List.class) {
                        f.set(djinniObj, new ArrayList<>());
                    } else if (ft == HashMap.class || ft == Map.class) {
                        f.set(djinniObj, new HashMap<>());
                    } else if (ft == byte[].class) {
                        f.set(djinniObj, new byte[0]);
                    }
                }
            } catch (Throwable ignored) {
            }
            cur = cur.getSuperclass();
        }
    }

    private static long allocateMsgIdIfSupported(Object msgSvc, int chatType) {
        if (msgSvc == null) return 0L;
        for (Method m : msgSvc.getClass().getMethods()) {
            String n = m.getName();
            if (("generateMsgUniqueId".equals(n) || "getMsgUniqueId".equals(n))
                    && (m.getReturnType() == long.class || m.getReturnType() == Long.class)) {
                try {
                    Class<?>[] pts = m.getParameterTypes();
                    Object res = null;
                    if (pts.length == 0) {
                        res = m.invoke(msgSvc);
                    } else if (pts.length == 1 && (pts[0] == int.class || pts[0] == Integer.class)) {
                        res = m.invoke(msgSvc, chatType);
                    } else if (pts.length == 1 && (pts[0] == long.class || pts[0] == Long.class)) {
                        res = m.invoke(msgSvc, System.currentTimeMillis());
                    } else if (pts.length == 2 && pts[0] == int.class && pts[1] == long.class) {
                        res = m.invoke(msgSvc, chatType, System.currentTimeMillis());
                    }
                    if (res instanceof Number && ((Number) res).longValue() != 0L) {
                        return ((Number) res).longValue();
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return 0L;
    }

    private static boolean isCallbackInterface(Class<?> pt, Class<?> knownCbCls) {
        if (pt == null || !pt.isInterface()) return false;
        if (pt == knownCbCls) return true;
        String sn = pt.getSimpleName();
        return sn.contains("OperateCallback") || sn.contains("Callback");
    }

    private static boolean isContactParam(Class<?> pt, Class<?> contactCls) {
        if (pt == null || pt.isPrimitive() || pt.isInterface()) return false;
        if (pt == contactCls || pt.isAssignableFrom(contactCls)) {
            return pt != Object.class;
        }
        return "Contact".equals(pt.getSimpleName());
    }

    private static SendResult invokeSendMsgOnService(ClassLoader cl,
                                                     Object msgSvc,
                                                     long msgId,
                                                     Object contact,
                                                     ArrayList<Object> elements,
                                                     String label,
                                                     final boolean preferCompactOverload) {
        String lastErr = label + ":无匹配签名";
        try {
            Class<?> cbCls = loadNtClass(cl, "IOperateCallback");
            Class<?> contactCls = contact.getClass();
            int cType = readInt(contact, "chatType", "getChatType", ReplyProtocol.NT_CHAT_C2C);
            String pUid = readString(contact, "peerUid", "getPeerUid");
            String gId = readString(contact, "guildId", "getGuildId");

            List<Method> targetMethods = new ArrayList<>();
            for (Method m : msgSvc.getClass().getMethods()) {
                if ("sendMsg".equals(m.getName()) && m.getParameterCount() >= 3 && m.getParameterCount() <= 7) {
                    targetMethods.add(m);
                }
            }
            if (targetMethods.isEmpty() && preferCompactOverload) {
                for (Method m : msgSvc.getClass().getMethods()) {
                    Class<?>[] pts = m.getParameterTypes();
                    if (m.getReturnType() == void.class && pts.length >= 3 && pts.length <= 5
                            && isContactParam(pts[0], contactCls)
                            && (pts[1] == ArrayList.class || pts[1] == List.class)
                            && isCallbackInterface(pts[pts.length - 1], cbCls)) {
                        targetMethods.add(m);
                    }
                }
            }

            Collections.sort(targetMethods, new Comparator<Method>() {
                @Override
                public int compare(Method a, Method b) {
                    int pa = a.getParameterCount();
                    int pb = b.getParameterCount();
                    return preferCompactOverload ? Integer.compare(pa, pb) : Integer.compare(Math.abs(pa - 5), Math.abs(pb - 5));
                }
            });

            for (Method m : targetMethods) {
                Class<?>[] pts = m.getParameterTypes();
                final CountDownLatch latch = new CountDownLatch(1);
                final AtomicInteger resultCode = new AtomicInteger(-999);
                final AtomicReference<String> errText = new AtomicReference<>("");

                Object[] callArgs = new Object[pts.length];
                boolean signatureMatched = true;
                boolean hasContact = false;
                boolean hasElements = false;
                boolean hasCallback = false;

                for (int i = 0; i < pts.length; i++) {
                    Class<?> pt = pts[i];
                    if (pt == long.class || pt == Long.class) {
                        callArgs[i] = msgId;
                    } else if (isContactParam(pt, contactCls)) {
                        Object adapted = pt.isInstance(contact)
                                ? contact
                                : buildContactForClass(pt, cType, pUid, gId);
                        if (adapted == null) {
                            signatureMatched = false;
                            break;
                        }
                        callArgs[i] = adapted;
                        hasContact = true;
                    } else if (pt == ArrayList.class || pt == List.class || pt == Collection.class) {
                        callArgs[i] = elements;
                        hasElements = true;
                    } else if (pt == HashMap.class || pt == Map.class) {
                        callArgs[i] = new HashMap<>();
                    } else if (pt == Bundle.class) {
                        callArgs[i] = new Bundle();
                    } else if (pt == boolean.class || pt == Boolean.class) {
                        callArgs[i] = Boolean.FALSE;
                    } else if (pt == int.class || pt == Integer.class) {
                        callArgs[i] = 0;
                    } else if (!hasCallback && isCallbackInterface(pt, cbCls)) {
                        Object cbProxy = Proxy.newProxyInstance(cl, new Class<?>[]{pt}, new InvocationHandler() {
                            @Override
                            public Object invoke(Object proxy, Method method, Object[] args) {
                                String mn = method.getName();
                                if ("hashCode".equals(mn)) return System.identityHashCode(proxy);
                                if ("equals".equals(mn)) return args != null && args.length == 1 && proxy == args[0];
                                if ("toString".equals(mn)) return "NachtZeroSendCb";
                                if (args != null && args.length >= 1 && args[0] instanceof Number) {
                                    resultCode.set(((Number) args[0]).intValue());
                                    if (args.length >= 2 && args[1] != null) {
                                        errText.set(String.valueOf(args[1]));
                                    }
                                    latch.countDown();
                                }
                                return null;
                            }
                        });
                        callArgs[i] = cbProxy;
                        hasCallback = true;
                    } else {
                        signatureMatched = false;
                        break;
                    }
                }
                if (!signatureMatched || !hasContact || !hasElements || !hasCallback) {
                    continue;
                }

                try {
                    m.invoke(msgSvc, callArgs);
                } catch (Throwable invokeErr) {
                    lastErr = label + ":" + invokeErr.getClass().getSimpleName();
                    continue;
                }

                boolean awaited = latch.await(3600L, TimeUnit.MILLISECONDS);
                int code = resultCode.get();
                if (awaited && code == 0) {
                    return new SendResult(true, false, label, "ok");
                }
                if (!awaited && code == -999) {
                    // CRITICAL ANTI-DUPLICATE LOCK:
                    // m.invoke() completed cleanly without throwing -> NTQQ C++ outbox has ALREADY
                    // enqueued the packet and is awaiting weak-network TCP ACK! NEVER re-invoke!
                    HookCompat.log(TAG + "sendMsg enqueued in-flight (awaiting weak-net ACK) via " + label);
                    return new SendResult(true, true, label, "enqueued_in_flight");
                }
                lastErr = label + ":code=" + code + (TextUtils.isEmpty(errText.get()) ? "" : ("/" + errText.get()));
                HookCompat.log(TAG + "sendMsg candidate rejected -> " + lastErr);
            }
        } catch (Throwable t) {
            lastErr = label + ":" + t.getClass().getSimpleName();
        }
        return new SendResult(false, false, label, lastErr);
    }

    public static boolean markConversationRead(ClassLoader cl, Object contact) {
        ClassLoader loader = cl != null ? cl : sHostClassLoader;
        if (loader == null || contact == null) return false;

        Object appRuntime = obtainAppRuntime(loader, false);
        syncAccountSwitchIfNeeded(sHostContext, appRuntime);
        obtainMsgService(loader, appRuntime);

        List<Object> candidates = new ArrayList<>();
        Object qrouteMsgSvc = obtainQRouteApi(loader, "com.tencent.qqnt.msg.api.IMsgService");
        if (qrouteMsgSvc != null) candidates.add(qrouteMsgSvc);
        if (sCachedNativeMsgService != null) candidates.add(sCachedNativeMsgService);
        if (sCachedWrapperMsgService != null && sCachedWrapperMsgService != sCachedNativeMsgService) {
            candidates.add(sCachedWrapperMsgService);
        }

        try {
            Class<?> cbCls = loadNtClass(loader, "IOperateCallback");
            Class<?> contactCls = contact.getClass();
            int cType = readInt(contact, "chatType", "getChatType", ReplyProtocol.NT_CHAT_C2C);
            String pUid = readString(contact, "peerUid", "getPeerUid");
            String gId = readString(contact, "guildId", "getGuildId");

            String[] readMethods = {"setMsgRead", "setMsgReadAndReport", "clearMsgUnreadCnt"};
            for (Object svc : candidates) {
                for (String methodName : readMethods) {
                    for (Method m : svc.getClass().getMethods()) {
                        if (!methodName.equals(m.getName())) continue;
                        Class<?>[] pts = m.getParameterTypes();
                        if (pts.length == 2 && isContactParam(pts[0], contactCls) && isCallbackInterface(pts[1], cbCls)) {
                            Object adapted = pts[0].isInstance(contact)
                                    ? contact
                                    : buildContactForClass(pts[0], cType, pUid, gId);
                            if (adapted == null) continue;
                            final CountDownLatch latch = new CountDownLatch(1);
                            final AtomicInteger code = new AtomicInteger(-999);
                            Object cb = Proxy.newProxyInstance(loader, new Class<?>[]{pts[1]}, new InvocationHandler() {
                                @Override
                                public Object invoke(Object proxy, Method method, Object[] args) {
                                    Object objRes = handleProxyObjectMethod(proxy, method, args, "NachtZeroReadCb");
                                    if (objRes != NOT_OBJECT_METHOD) return objRes;
                                    if (args != null && args.length >= 1 && args[0] instanceof Number) {
                                        code.set(((Number) args[0]).intValue());
                                        latch.countDown();
                                    }
                                    return defaultProxyReturn(method);
                                }
                            });
                            try {
                                m.invoke(svc, adapted, cb);
                            } catch (Throwable invokeErr) {
                                continue;
                            }
                            boolean awaited = latch.await(600L, TimeUnit.MILLISECONDS);
                            if ((awaited && code.get() == 0) || (!awaited && code.get() == -999)) {
                                return true;
                            }
                        }
                    }
                }
                // Fallback: 1-arg (Contact) unread clear overload if no 2-arg callback variant succeeded
                for (String methodName : readMethods) {
                    for (Method m : svc.getClass().getMethods()) {
                        if (!methodName.equals(m.getName())) continue;
                        Class<?>[] pts = m.getParameterTypes();
                        if (pts.length == 1 && isContactParam(pts[0], contactCls)) {
                            Object adapted = pts[0].isInstance(contact)
                                    ? contact
                                    : buildContactForClass(pts[0], cType, pUid, gId);
                            if (adapted != null) {
                                m.invoke(svc, adapted);
                                return true;
                            }
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static Object instantiateWithDefaults(Class<?> cls) throws Exception {
        try {
            Constructor<?> noArg = cls.getDeclaredConstructor();
            noArg.setAccessible(true);
            return noArg.newInstance();
        } catch (NoSuchMethodException ignored) {
            Constructor<?>[] ctors = cls.getDeclaredConstructors();
            Constructor<?> best = ctors[0];
            for (Constructor<?> c : ctors) {
                if (c.getParameterCount() < best.getParameterCount()) {
                    best = c;
                }
            }
            best.setAccessible(true);
            Class<?>[] pts = best.getParameterTypes();
            Object[] args = new Object[pts.length];
            for (int i = 0; i < pts.length; i++) {
                Class<?> p = pts[i];
                if (p == boolean.class) args[i] = false;
                else if (p == byte.class) args[i] = (byte) 0;
                else if (p == short.class) args[i] = (short) 0;
                else if (p == int.class || p == Integer.class) args[i] = 0;
                else if (p == long.class || p == Long.class) args[i] = 0L;
                else if (p == float.class) args[i] = 0f;
                else if (p == double.class) args[i] = 0d;
                else if (p == String.class) args[i] = "";
                else if (p == ArrayList.class || p == List.class || p == Collection.class) args[i] = new ArrayList<>();
                else if (p == HashMap.class || p == Map.class) args[i] = new HashMap<>();
                else if (p == byte[].class) args[i] = new byte[0];
                else args[i] = null;
            }
            return best.newInstance(args);
        }
    }

    /**
     * Writes field directly first (guaranteed preserved on JNI Djinni classes), with setter fallback.
     */
    private static void setFieldOrSetter(Object target, String fieldName, String setterName, Object value) {
        if (target == null) return;
        Class<?> cur = target.getClass();
        while (cur != null && cur != Object.class) {
            try {
                Field f = cur.getDeclaredField(fieldName);
                f.setAccessible(true);
                f.set(target, value);
                return;
            } catch (NoSuchFieldException ignored) {
                cur = cur.getSuperclass();
            } catch (Throwable ignored) {
                break;
            }
        }
        for (Method m : target.getClass().getMethods()) {
            if (setterName.equals(m.getName()) && m.getParameterCount() == 1) {
                try {
                    m.invoke(target, value);
                    return;
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /**
     * Reads field directly first (immune to R8 getter stripping on RecentContactInfo / MsgRecord!),
     * falling back to getter method if field is absent.
     */
    private static Object readObject(Object target, String fieldName, String getterName) {
        if (target == null) return null;
        if (!TextUtils.isEmpty(fieldName)) {
            Object fieldVal = HookCompat.getObjectField(target, fieldName);
            if (fieldVal != null) {
                return fieldVal;
            }
        }
        if (!TextUtils.isEmpty(getterName)) {
            return invokeZeroArg(target, getterName);
        }
        return null;
    }

    private static String readString(Object target, String fieldName, String getterName) {
        Object v = readObject(target, fieldName, getterName);
        return v instanceof String ? (String) v : "";
    }

    private static int readInt(Object target, String fieldName, String getterName, int defVal) {
        Object v = readObject(target, fieldName, getterName);
        return v instanceof Number ? ((Number) v).intValue() : defVal;
    }

    private static long readLong(Object target, String fieldName, String getterName, long defVal) {
        Object v = readObject(target, fieldName, getterName);
        return v instanceof Number ? ((Number) v).longValue() : defVal;
    }

    private static Object invokeZeroArg(Object target, String methodName) {
        if (target == null || TextUtils.isEmpty(methodName)) return null;
        Class<?> cls = target.getClass();
        String key = cls.getName() + "#" + methodName;
        Object cached = ZERO_ARG_METHOD_CACHE.get(key);
        if (cached == MISSING_METHOD_SENTINEL) {
            return null;
        }
        if (cached instanceof Method) {
            try {
                return ((Method) cached).invoke(target);
            } catch (Throwable ignored) {
                return null;
            }
        }
        try {
            Method m = cls.getMethod(methodName);
            if (ZERO_ARG_METHOD_CACHE.size() < 256) {
                ZERO_ARG_METHOD_CACHE.put(key, m);
            }
            return m.invoke(target);
        } catch (NoSuchMethodException ignored) {
            if (ZERO_ARG_METHOD_CACHE.size() < 256) {
                ZERO_ARG_METHOD_CACHE.put(key, MISSING_METHOD_SENTINEL);
            }
            return null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String callStringGetter(Object target, String getter) {
        Object v = invokeZeroArg(target, getter);
        return v instanceof String ? (String) v : "";
    }
}
