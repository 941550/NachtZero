package com.nacht.zero;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.net.Uri;
import android.os.Parcelable;
import android.os.Process;
import android.text.TextUtils;

import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Multi-user & ColorOS App-Cloner safe kernel PendingIntent token verification.
 * Accepts broadcasts carrying a kernel-issued PendingIntent token created by:
 *   1. The host QQ/TIM UID itself (creatorUid == Process.myUid() or same appId), OR
 *   2. Android system_server (appId == Process.SYSTEM_UID == 1000).
 */
public final class IpcAuth {
    private IpcAuth() {}

    private static final int PER_USER_RANGE = 100000;
    private static final ConcurrentHashMap<String, PendingIntent> TOKEN_CACHE = new ConcurrentHashMap<>();

    public static String computeTargetFingerprintHex(String peerUid, String peerUin, String title) {
        return computeTargetFingerprintHex(peerUid, peerUin, title, 0);
    }

    public static String computeTargetFingerprintHex(String peerUid, String peerUin, String title, int cardSeq) {
        String u = peerUid == null ? "" : peerUid.trim();
        String n = peerUin == null ? "" : peerUin.trim();
        String t = title == null ? "" : title.trim();
        String payload = cardSeq != 0
                ? (u + "|" + n + "|" + t + "|s" + cardSeq)
                : (u + "|" + n + "|" + t);
        long h = 0xcbf29ce484222325L;
        for (int i = 0; i < payload.length(); i++) {
            h ^= payload.charAt(i);
            h *= 0x100000001b3L;
        }
        return Long.toHexString(h);
    }

    public static PendingIntent createAuthToken(Context creatorContext, String targetPkg) {
        if (creatorContext == null) return null;
        int userId = ReceiverResolver.getContextUserId(creatorContext);
        String rawCreatorPkg = creatorContext.getPackageName();
        String safeCreatorPkg = TextUtils.isEmpty(rawCreatorPkg) ? ReplyProtocol.PKG_ANDROID : rawCreatorPkg;
        String cacheKey = Process.myUid() + "#" + userId + "#" + safeCreatorPkg;
        PendingIntent cached = TOKEN_CACHE.get(cacheKey);
        if (cached != null) {
            try {
                if (cached.getCreatorUid() > 0) {
                    return cached;
                }
            } catch (Throwable ignored) {
            }
            TOKEN_CACHE.remove(cacheKey, cached);
        }
        Intent tokenIntent = new Intent(ReplyProtocol.ACTION_AUTH_TOKEN);
        // Bind to creatorContext's own package so force-stopping QQ never cancels system_server's token!
        tokenIntent.setPackage(safeCreatorPkg);
        int reqCode = 0x515100 ^ (userId & 0xFFFF);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        PendingIntent minted;
        if (Process.myUid() == Process.SYSTEM_UID) {
            final long ident = Binder.clearCallingIdentity();
            try {
                minted = PendingIntent.getBroadcast(creatorContext, reqCode, tokenIntent, flags);
            } finally {
                Binder.restoreCallingIdentity(ident);
            }
        } else {
            minted = PendingIntent.getBroadcast(creatorContext, reqCode, tokenIntent, flags);
        }
        if (minted != null && TOKEN_CACHE.size() < 32) {
            TOKEN_CACHE.put(cacheKey, minted);
        }
        return minted;
    }

    @SuppressWarnings("deprecation")
    public static boolean hasTrustedTokenOnly(Intent intent) {
        if (intent == null) {
            return false;
        }
        try {
            PendingIntent token = null;
            if (Build.VERSION.SDK_INT >= 33) {
                try {
                    token = intent.getParcelableExtra(ReplyProtocol.EXTRA_AUTH_TOKEN, PendingIntent.class);
                } catch (Throwable ignored) {
                }
            }
            if (token == null) {
                Parcelable p = intent.getParcelableExtra(ReplyProtocol.EXTRA_AUTH_TOKEN);
                if (p instanceof PendingIntent) {
                    token = (PendingIntent) p;
                }
            }
            if (token == null) {
                Bundle extras = intent.getExtras();
                if (extras != null) {
                    Object raw = extras.get(ReplyProtocol.EXTRA_AUTH_TOKEN);
                    if (raw instanceof PendingIntent) {
                        token = (PendingIntent) raw;
                    }
                }
            }
            if (token == null) {
                return false;
            }
            int creatorUid = token.getCreatorUid();
            if (creatorUid <= 0) {
                return false;
            }
            int myUid = Process.myUid();
            int creatorUserId = creatorUid / PER_USER_RANGE;
            int myUserId = myUid / PER_USER_RANGE;
            int creatorAppId = creatorUid % PER_USER_RANGE;

            // Strict same-user UID isolation: never allow User 0 token inside User 999 Dual-App (or vice versa)!
            if (creatorUid == myUid || creatorAppId == Process.SYSTEM_UID) {
                return true;
            }
            String creatorPkg = token.getCreatorPackage();
            if (ReplyProtocol.PKG_ANDROID.equals(creatorPkg)) {
                return true;
            }
            return creatorUserId == myUserId && ReplyProtocol.isTargetQqPackage(creatorPkg);
        } catch (Throwable t) {
            return false;
        }
    }

    public static boolean verifyIncomingBroadcast(Intent intent) {
        if (!hasTrustedTokenOnly(intent)) {
            return false;
        }
        try {
            int myUserId = Process.myUid() / PER_USER_RANGE;
            return verifyImmutableUriBinding(intent, myUserId);
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Cross-verifies critical dispatch extras against the kernel-locked immutable Data Uri
     * ("nachtzero://dispatch/<op>/u<userId>/c<chatType>/n<notifId>/<target>") so FLAG_MUTABLE
     * RemoteInput fill-in Intents can NEVER tamper with op, userId, chatType, notifId, or peer target.
     */
    private static boolean verifyImmutableUriBinding(Intent intent, int myUserId) {
        Uri data = intent.getData();
        if (data == null || !"nachtzero".equals(data.getScheme()) || !"dispatch".equals(data.getHost())) {
            return false;
        }
        List<String> segs = data.getPathSegments();
        if (segs == null || segs.size() < 4) {
            return false;
        }
        String op = intent.getStringExtra(ReplyProtocol.EXTRA_OP);
        int extraUser = intent.getIntExtra(ReplyProtocol.EXTRA_TARGET_USER_ID, -1);
        int extraChatType = intent.getIntExtra(ReplyProtocol.EXTRA_CHAT_TYPE, ReplyProtocol.NT_CHAT_UNKNOWN);
        int extraNotifId = intent.getIntExtra(ReplyProtocol.EXTRA_NOTIF_ID, 0);

        if (TextUtils.isEmpty(op) || !op.equals(segs.get(0))) return false;
        if (extraUser != myUserId || !("u" + extraUser).equals(segs.get(1))) return false;
        if (!("c" + extraChatType).equals(segs.get(2))) return false;
        if (!("n" + extraNotifId).equals(segs.get(3))) return false;

        String peerUid = intent.getStringExtra(ReplyProtocol.EXTRA_PEER_UID);
        String peerUin = intent.getStringExtra(ReplyProtocol.EXTRA_PEER_UIN);
        String title = intent.getStringExtra(ReplyProtocol.EXTRA_TITLE);
        int cardSeq = intent.getIntExtra(ReplyProtocol.EXTRA_CARD_SEQ, 0);

        if (segs.size() >= 5) {
            String seg4 = segs.get(4);
            String expectedHashSeg = "h" + computeTargetFingerprintHex(peerUid, peerUin, title, cardSeq);
            if (expectedHashSeg.equals(seg4)) {
                return true;
            }
            // Seamless hot-upgrade compatibility for pre-existing status-bar cards minted before QQ restart
            if (cardSeq == 0) {
                String legacyHashNoSeq = "h" + computeTargetFingerprintHex(peerUid, peerUin, title, 0);
                if (legacyHashNoSeq.equals(seg4)) {
                    return true;
                }
                String legacyPlainTarget = !TextUtils.isEmpty(peerUid)
                        ? peerUid
                        : (!TextUtils.isEmpty(peerUin) ? peerUin : (title == null ? "" : title));
                return TextUtils.equals(legacyPlainTarget, seg4);
            }
            return false;
        }
        return cardSeq == 0 && TextUtils.isEmpty(peerUid) && TextUtils.isEmpty(peerUin) && TextUtils.isEmpty(title);
    }
}
