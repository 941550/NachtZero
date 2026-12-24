package com.nacht.zero;

import android.text.TextUtils;

/**
 * Shared constants and NTQQ / Legacy QQ session type conversion (v1.2.6).
 * Direct reply (C2C + Group), Mark-as-Read button, Auto-Read, and Auto-Dismiss Island
 * are permanently enabled out-of-the-box without cross-process XSharedPreferences fragility.
 */
public final class ReplyProtocol {
    private ReplyProtocol() {}

    public static final String MODULE_PKG = "com.nacht.zero";
    public static final String PKG_QQ = "com.tencent.mobileqq";
    public static final String PKG_TIM = "com.tencent.tim";
    public static final String PKG_ANDROID = "android";

    public static final String LOCAL_UI_PREF = "nacht_zero_local_ui";
    public static final String HOST_PEER_CACHE_PREF = "nacht_zero_peer_cache";
    public static final String KEY_DISCLAIMER_ACCEPTED = "disclaimer_accepted_v4";

    public static final long COLD_WAKE_TIMEOUT_MS = 5_200L;

    // Notification & Intent markers
    public static final String REMOTE_INPUT_KEY = "qq_island_remote_input_text";
    public static final String EXTRA_ISLAND_ENHANCED = "com.nacht.zero.ENHANCED";
    public static final String EXTRA_SYS_UPGRADED = "com.nacht.zero.SYS_UPGRADED";
    public static final String EXTRA_SYS_UPGRADED_V3 = "com.nacht.zero.SYS_UPGRADED_V3";
    public static final String EXTRA_SYS_UPGRADED_V4 = "com.nacht.zero.SYS_UPGRADED_V4";
    public static final String EXTRA_SYS_UPGRADED_V6 = "com.nacht.zero.SYS_UPGRADED_V6";

    public static final String ACTION_DIRECT_DISPATCH = "com.nacht.zero.ACTION_DIRECT_DISPATCH";
    public static final String EXTRA_OP = "com.nacht.zero.OP";
    public static final String OP_REPLY = "OP_DIRECT_REPLY";
    public static final String OP_MARK_READ = "OP_MARK_READ";

    public static final String EXTRA_AUTH_TOKEN = "com.nacht.zero.AUTH_PI";
    public static final String ACTION_AUTH_TOKEN = "com.nacht.zero.ACTION_AUTH_TOKEN";

    public static final String EXTRA_CHAT_TYPE = "com.nacht.zero.CHAT_TYPE";
    public static final String EXTRA_PEER_UID = "com.nacht.zero.PEER_UID";
    public static final String EXTRA_PEER_UIN = "com.nacht.zero.PEER_UIN";
    public static final String EXTRA_GUILD_ID = "com.nacht.zero.GUILD_ID";
    public static final String EXTRA_TITLE = "com.nacht.zero.TITLE";
    public static final String EXTRA_NOTIF_TAG = "com.nacht.zero.NOTIF_TAG";
    public static final String EXTRA_NOTIF_ID = "com.nacht.zero.NOTIF_ID";
    public static final String EXTRA_HOST_PKG = "com.nacht.zero.HOST_PKG";
    public static final String EXTRA_TARGET_USER_ID = "com.nacht.zero.TARGET_USER_ID";
    public static final String EXTRA_DIRECT_VERIFIED = "com.nacht.zero.DIRECT_VERIFIED";
    public static final String EXTRA_CARD_SEQ = "com.nacht.zero.CARD_SEQ";

    public static final String ERR_AMBIGUOUS_TITLE = "ambiguous_title";
    public static final String ERR_TYPE_UID_MISMATCH = "type_uid_mismatch";
    public static final String ERR_SELF_UID_GUARD = "self_uid_guard";

    // NTQQ Contact chatType constants
    public static final int NT_CHAT_UNKNOWN = 0;
    public static final int NT_CHAT_C2C = 1;
    public static final int NT_CHAT_GROUP = 2;
    public static final int NT_CHAT_DISCUSS = 3;

    public static boolean isTargetQqPackage(String pkg) {
        return PKG_QQ.equals(pkg) || PKG_TIM.equals(pkg);
    }

    /**
     * Skips heavy non-messaging QQ/TIM sub-processes (WebView :tool, album :peak, mini-programs :mini/:wxa,
     * Chromium sandboxes, video/zplan) so PendingIntent deep-cloning & notification hooks only mount
     * in the main process and push/notification sub-processes.
     */
    public static boolean shouldHookQqProcess(String hostPkg, String procName) {
        if (TextUtils.isEmpty(hostPkg)) return false;
        if (TextUtils.isEmpty(procName) || hostPkg.equals(procName)) {
            return true;
        }
        int colon = procName.indexOf(':');
        if (colon < 0 || colon + 1 >= procName.length()) {
            return true;
        }
        String suffix = procName.substring(colon + 1).toLowerCase();
        if (suffix.startsWith("tool")
                || suffix.startsWith("peak")
                || suffix.startsWith("mini")
                || suffix.startsWith("wxa")
                || suffix.startsWith("sandbox")
                || suffix.startsWith("privileged_process")
                || suffix.startsWith("isolated_process")
                || suffix.startsWith("webview")
                || suffix.startsWith("video")
                || suffix.startsWith("zplan")
                || suffix.startsWith("qqfav")
                || suffix.startsWith("troopbar")
                || suffix.startsWith("opensdk")) {
            return false;
        }
        return true;
    }

    public static boolean isSupportedOp(String op) {
        return OP_REPLY.equals(op) || OP_MARK_READ.equals(op);
    }

    /**
     * Hard firewall against cross-type misrouting (C2C friend vs Group/Discuss chat):
     *   - Group (2) and Discuss (3) peerUids are strictly numeric codes (NEVER personal "u_..." UIDs).
     *   - C2C friend (1) peerUids in NTQQ strictly start with "u_" (NEVER numeric group codes).
     *   - Temp sessions (e.g. 100) remain permitted as long as peerUid is non-empty.
     */
    public static boolean isCompatibleChatTypeAndUid(int chatType, String peerUid) {
        if (TextUtils.isEmpty(peerUid)) return false;
        String u = peerUid.trim();
        if (u.isEmpty() || "0".equals(u) || "null".equalsIgnoreCase(u)) return false;
        if (chatType == NT_CHAT_GROUP || chatType == NT_CHAT_DISCUSS) {
            return !u.startsWith("u_");
        }
        if (chatType == NT_CHAT_C2C) {
            return u.startsWith("u_");
        }
        return chatType > 0;
    }

    public static int mapLegacyUinTypeToNtChatType(int legacyUinType) {
        switch (legacyUinType) {
            case 0:
                return NT_CHAT_C2C;
            case 1:
                return NT_CHAT_GROUP;
            case 3000:
                return NT_CHAT_DISCUSS;
            case 1000:
            case 1004:
            case 1020:
                return 100;
            default:
                return NT_CHAT_UNKNOWN;
        }
    }

    public static final class RouteHint {
        public int chatType;
        public String peerUid;
        public String peerUin;
        public String guildId;
        public String title;
        public String notifTag;
        public int notifId;
        public boolean directVerified;

        public boolean hasDirectTarget() {
            if (!TextUtils.isEmpty(peerUid)) {
                return true;
            }
            return !TextUtils.isEmpty(peerUin) && !"0".equals(peerUin);
        }
    }
}
