package com.nacht.zero;

import android.content.ComponentName;
import android.content.Context;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Process;
import android.text.TextUtils;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Discovers enabled, UNPERMISSIONED static <receiver> components declared in QQ/TIM's
 * AndroidManifest.xml that run inside the main QQ process (where NTQQ IKernelMsgService lives).
 *
 * v1.2.4 enhancement:
 *   - Multi-user / ColorOS App Cloner (User 999) aware caching keyed by package + userId.
 */
public final class ReceiverResolver {
    private ReceiverResolver() {}

    private static final int PER_USER_RANGE = 100000;
    private static final ConcurrentHashMap<String, ComponentName> PRIMARY_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, List<ActivityInfo>> LIST_CACHE = new ConcurrentHashMap<>();

    public static int getContextUserId(Context context) {
        return resolveUserId(context);
    }

    private static int resolveUserId(Context context) {
        if (context == null) {
            return Process.myUid() / PER_USER_RANGE;
        }
        try {
            Method getUserId = Context.class.getMethod("getUserId");
            Object res = getUserId.invoke(context);
            if (res instanceof Integer) {
                return (Integer) res;
            }
        } catch (Throwable ignored) {
        }
        try {
            if (context.getApplicationInfo() != null && context.getApplicationInfo().uid > 0) {
                return context.getApplicationInfo().uid / PER_USER_RANGE;
            }
        } catch (Throwable ignored) {
        }
        return Process.myUid() / PER_USER_RANGE;
    }

    public static List<ActivityInfo> findMainProcessStaticReceivers(Context context, String targetPkg) {
        if (context == null || TextUtils.isEmpty(targetPkg)) {
            return Collections.emptyList();
        }
        String cacheKey = targetPkg + "#" + resolveUserId(context);
        List<ActivityInfo> cachedList = LIST_CACHE.get(cacheKey);
        if (cachedList != null) {
            return cachedList;
        }
        List<ActivityInfo> matches = new ArrayList<>();
        try {
            PackageManager pm = context.getPackageManager();
            int rxFlags = PackageManager.GET_RECEIVERS
                    | PackageManager.MATCH_DIRECT_BOOT_AWARE
                    | PackageManager.MATCH_DIRECT_BOOT_UNAWARE;
            PackageInfo pkgInfo = null;
            try {
                if (Build.VERSION.SDK_INT >= 33) {
                    pkgInfo = pm.getPackageInfo(
                            targetPkg,
                            PackageManager.PackageInfoFlags.of(rxFlags)
                    );
                } else {
                    @SuppressWarnings("deprecation")
                    PackageInfo legacy = pm.getPackageInfo(targetPkg, rxFlags);
                    pkgInfo = legacy;
                }
            } catch (Throwable ignored) {
            }
            if (pkgInfo == null || pkgInfo.receivers == null) {
                if (Build.VERSION.SDK_INT >= 33) {
                    pkgInfo = pm.getPackageInfo(
                            targetPkg,
                            PackageManager.PackageInfoFlags.of(PackageManager.GET_RECEIVERS)
                    );
                } else {
                    @SuppressWarnings("deprecation")
                    PackageInfo legacy = pm.getPackageInfo(targetPkg, PackageManager.GET_RECEIVERS);
                    pkgInfo = legacy;
                }
            }
            if (pkgInfo == null || pkgInfo.receivers == null) {
                return matches;
            }

            List<ActivityInfo> fallbackWithHostPerm = new ArrayList<>();

            for (ActivityInfo info : pkgInfo.receivers) {
                if (info == null || !info.enabled || TextUtils.isEmpty(info.name)) {
                    continue;
                }
                String proc = TextUtils.isEmpty(info.processName) ? targetPkg : info.processName;
                if (!targetPkg.equals(proc)) {
                    // Skip :MSF, :xg_vip_service, :tool, :peak sub-processes
                    continue;
                }
                // Check runtime component enabled setting so we never target a runtime-disabled receiver
                try {
                    ComponentName cn = new ComponentName(targetPkg, info.name);
                    int state = pm.getComponentEnabledSetting(cn);
                    if (state == PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                            || state == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER
                            || state == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED) {
                        continue;
                    }
                } catch (Throwable ignored) {
                }

                // STRICT REQUIREMENT: zero permission required!
                if (TextUtils.isEmpty(info.permission)) {
                    matches.add(info);
                } else if (pm.checkPermission(info.permission, targetPkg) == PackageManager.PERMISSION_GRANTED) {
                    fallbackWithHostPerm.add(info);
                }
            }

            if (matches.isEmpty() && !fallbackWithHostPerm.isEmpty()) {
                matches.addAll(fallbackWithHostPerm);
            }

            Collections.sort(matches, new Comparator<ActivityInfo>() {
                @Override
                public int compare(ActivityInfo a, ActivityInfo b) {
                    int scoreA = score(a);
                    int scoreB = score(b);
                    if (scoreA != scoreB) {
                        return Integer.compare(scoreB, scoreA);
                    }
                    return a.name.compareTo(b.name);
                }

                private int score(ActivityInfo info) {
                    int s = 0;
                    if (info.exported && TextUtils.isEmpty(info.permission)) s += 200;
                    else if (info.exported) s += 120;
                    if (TextUtils.isEmpty(info.permission)) s += 30;
                    if (info.name.startsWith("com.tencent.mobileqq.app.")
                            || info.name.startsWith("com.tencent.mobileqq.notification.")
                            || info.name.startsWith("com.tencent.qqnt.")
                            || info.name.startsWith("com.tencent.mobileqq.activity.")
                            || info.name.startsWith("mqq.app.")) {
                        s += 4;
                    } else if (info.name.contains("push") || info.name.contains("Push")
                            || info.name.startsWith("cooperation.")
                            || info.name.startsWith("com.qzone.")) {
                        s -= 6;
                    }
                    return s;
                }
            });
            if (!matches.isEmpty()) {
                List<ActivityInfo> immutable = Collections.unmodifiableList(new ArrayList<>(matches));
                LIST_CACHE.put(cacheKey, immutable);
                return immutable;
            }
        } catch (Throwable ignored) {
        }
        return matches;
    }

    public static ComponentName pickPrimaryReceiver(Context context, String targetPkg) {
        if (TextUtils.isEmpty(targetPkg)) {
            return null;
        }
        String cacheKey = targetPkg + "#" + resolveUserId(context);
        ComponentName cached = PRIMARY_CACHE.get(cacheKey);
        if (cached != null) {
            return cached;
        }
        List<ActivityInfo> list = findMainProcessStaticReceivers(context, targetPkg);
        if (list.isEmpty()) {
            return null;
        }
        ComponentName chosen = new ComponentName(targetPkg, list.get(0).name);
        PRIMARY_CACHE.put(cacheKey, chosen);
        return chosen;
    }
}
