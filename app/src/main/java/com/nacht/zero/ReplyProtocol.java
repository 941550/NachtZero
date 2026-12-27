package com.nacht.zero;

import android.text.TextUtils;

/**
 * 跨进程常量、星河岛宿主协议标识及 NTQQ 会话类型映射。
 */
public final class ReplyProtocol {
    private ReplyProtocol() {}

    public static final String MODULE_PKG = "com.nacht.zero";
    public static final String PKG_QQ = "com.tencent.mobileqq";
    public static final String PKG_TIM = "com.tencent.tim";
    public static final String PKG_ANDROID = "android";

    public static final String ASTRAFLOW_PKG = "com.astraflow.tool";
    public static final String META_HOST_PROTOCOL = "com.astraisland.HOST_PROTOCOL";
    public static final String PERM_PUBLISH_ACTIVITY = "com.astraflow.tool.island.permission.PUBLISH_ACTIVITY";

    public static final String LOCAL_UI_PREF = "nacht_zero_local_ui";
    public static final String HOST_PEER_CACHE_PREF = "nacht_zero_peer_cache";
    public static final String KEY_DISCLAIMER_ACCEPTED = "disclaimer_accepted_v5";

    public static final long COLD_WAKE_TIMEOUT_MS = 15_500L;
    public static final String RELEASE_HOLD_CHANNEL_ID = "__nachtzero_release_hold__";
    public static final String IPC_KEY_CHANNEL_ID = "__nachtzero_ipc_key__";
    public static final String HOST_PROTO_CHANNEL_ID = "__nachtzero_host_proto__";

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
    public static final String EXTRA_IPC_MAC = "com.nacht.zero.IPC_MAC";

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
     * 仅在 QQ / TIM 主进程内挂载进程钩子，子进程与离线推送统一交由 system_server 处理。
     */
    public static boolean shouldHookQqProcess(String hostPkg, String procName) {
        if (TextUtils.isEmpty(hostPkg)) return false;
        return TextUtils.isEmpty(procName) || hostPkg.equals(procName);
    }

    public static boolean isSupportedOp(String op) {
        return OP_REPLY.equals(op) || OP_MARK_READ.equals(op);
    }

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

        public RouteHint copy() {
            RouteHint c = new RouteHint();
            c.chatType = this.chatType;
            c.peerUid = this.peerUid;
            c.peerUin = this.peerUin;
            c.guildId = this.guildId;
            c.title = this.title;
            c.notifTag = this.notifTag;
            c.notifId = this.notifId;
            c.directVerified = this.directVerified;
            return c;
        }
    }
}
