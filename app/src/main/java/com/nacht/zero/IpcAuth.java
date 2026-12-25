package com.nacht.zero;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.Parcelable;
import android.os.Process;
import android.os.SystemClock;
import android.text.TextUtils;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Multi-user & App-Cloner safe kernel PendingIntent token + 256-bit SecureRandom HMAC-SHA256 verification.
 *
 * Security model:
 *   1. Kernel PendingIntent token check: broadcast must carry a live PendingIntent whose kernel-verified
 *      getCreatorUid() belongs to either system_server (UID 1000) or the same-user QQ/TIM UID.
 *   2. Cryptographic secret-key MAC check: system_server mints a 256-bit SecureRandom boot master key in RAM
 *      and derives per-(userId, hostPkg) 256-bit subkeys via HMAC-SHA256, exposed exclusively to verified
 *      QQ/TIM UIDs via Binder.getCallingUid()-gated getNotificationChannel(IPC_KEY_CHANNEL_ID).
 *   3. Immutable Data Uri MAC binding ("nachtzero://dispatch/<op>/u<userId>/c<chatType>/n<notifId>/m<32-hex-hmac>"):
 *      verified in constant time via MessageDigest.isEqual so FLAG_MUTABLE RemoteInput fillIn Intents
 *      cannot forge or tamper with op, userId, chatType, notifId, cardSeq, or peer target.
 */
public final class IpcAuth {
    private IpcAuth() {}

    public interface SystemKeyProvider {
        byte[] deriveKey(int userId, String hostPkg);
    }

    private static final int PER_USER_RANGE = 100000;
    private static final int HMAC_TAG_BYTES = 16; // 128-bit truncated HMAC-SHA256 tag (32 hex chars)
    private static final long KEY_SYNC_RETRY_COOLDOWN_MS = 2500L;
    private static final char[] HEX_ARRAY = "0123456789abcdef".toCharArray();

    private static final ConcurrentHashMap<String, PendingIntent> TOKEN_CACHE = new ConcurrentHashMap<>(8);
    private static final ConcurrentHashMap<String, KeyEntry> LOCAL_KEY_CACHE = new ConcurrentHashMap<>(4);
    private static final Object RANDOM_LOCK = new Object();

    private static volatile SystemKeyProvider sSystemKeyProvider;
    private static volatile String sBootAuthNonceHex;
    private static volatile byte[] sProcessFallbackKey;
    private static volatile long sLastKeyProbeUptimeMs;

    private static final class KeyEntry {
        final byte[] keyBytes;
        final boolean fromSystem;

        KeyEntry(byte[] keyBytes, boolean fromSystem) {
            this.keyBytes = keyBytes;
            this.fromSystem = fromSystem;
        }
    }

    public static void registerSystemKeyProvider(SystemKeyProvider provider) {
        if (provider != null) {
            sSystemKeyProvider = provider;
        }
    }

    private static String obtainBootAuthNonceHex() {
        String nonce = sBootAuthNonceHex;
        if (nonce != null) return nonce;
        synchronized (RANDOM_LOCK) {
            if (sBootAuthNonceHex == null) {
                byte[] buf = new byte[16];
                new SecureRandom().nextBytes(buf);
                sBootAuthNonceHex = bytesToHex(buf);
            }
            return sBootAuthNonceHex;
        }
    }

    private static byte[] obtainProcessFallbackKey() {
        byte[] key = sProcessFallbackKey;
        if (key != null) return key;
        synchronized (RANDOM_LOCK) {
            if (sProcessFallbackKey == null) {
                byte[] generated = new byte[32];
                new SecureRandom().nextBytes(generated);
                sProcessFallbackKey = generated;
            }
            return sProcessFallbackKey;
        }
    }

    private static byte[] obtainHmacKey(Context ctx, String hostPkg, int userId, boolean forceRefresh) {
        String safePkg = ReplyProtocol.isTargetQqPackage(hostPkg)
                ? hostPkg
                : (ctx != null && ReplyProtocol.isTargetQqPackage(ctx.getPackageName())
                        ? ctx.getPackageName()
                        : ReplyProtocol.PKG_QQ);
        int safeUser = (userId >= 0 && userId <= 9999) ? userId : (Process.myUid() / PER_USER_RANGE);

        if (Process.myUid() == Process.SYSTEM_UID) {
            SystemKeyProvider provider = sSystemKeyProvider;
            if (provider != null) {
                byte[] sysKey = provider.deriveKey(safeUser, safePkg);
                if (sysKey != null && sysKey.length == 32) {
                    return sysKey;
                }
            }
        }

        String cacheKey = safeUser + "#" + safePkg;
        KeyEntry cached = LOCAL_KEY_CACHE.get(cacheKey);
        long nowUptime = SystemClock.uptimeMillis();
        if (!forceRefresh && cached != null) {
            if (cached.fromSystem || (nowUptime - sLastKeyProbeUptimeMs) < KEY_SYNC_RETRY_COOLDOWN_MS) {
                return cached.keyBytes;
            }
        }
        if (forceRefresh && cached != null && (nowUptime - sLastKeyProbeUptimeMs) < 1200L) {
            return cached.keyBytes;
        }

        if (ctx != null && Build.VERSION.SDK_INT >= 26) {
            sLastKeyProbeUptimeMs = nowUptime;
            try {
                NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm != null) {
                    NotificationChannel ch = nm.getNotificationChannel(ReplyProtocol.IPC_KEY_CHANNEL_ID);
                    if (ch != null && ch.getName() != null) {
                        String raw = ch.getName().toString();
                        if (raw.startsWith("KEY|") && raw.length() == 68) {
                            byte[] decoded = hexToBytes(raw.substring(4));
                            if (decoded != null && decoded.length == 32) {
                                KeyEntry synced = new KeyEntry(decoded, true);
                                LOCAL_KEY_CACHE.put(cacheKey, synced);
                                return decoded;
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }

        if (cached != null) {
            return cached.keyBytes;
        }
        byte[] fallback = obtainProcessFallbackKey();
        LOCAL_KEY_CACHE.putIfAbsent(cacheKey, new KeyEntry(fallback, false));
        KeyEntry stored = LOCAL_KEY_CACHE.get(cacheKey);
        return stored != null ? stored.keyBytes : fallback;
    }

    private static byte[] computeMacTagBytes(byte[] keyBytes,
                                             String hostPkg,
                                             int userId,
                                             String op,
                                             int chatType,
                                             int notifId,
                                             String peerUid,
                                             String peerUin,
                                             String title,
                                             int cardSeq) {
        if (keyBytes == null || keyBytes.length == 0) return null;
        String safePkg = hostPkg == null ? "" : hostPkg.trim();
        String safeOp = op == null ? "" : op.trim();
        String u = peerUid == null ? "" : peerUid.trim();
        String n = peerUin == null ? "" : peerUin.trim();
        String t = title == null ? "" : title.trim();
        String canonical = "NZ-MAC-v1|" + safePkg
                + "|u=" + userId
                + "|op=" + safeOp
                + "|ct=" + chatType
                + "|id=" + notifId
                + "|seq=" + cardSeq
                + "|uid=" + u
                + "|uin=" + n
                + "|t=" + t;
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(keyBytes, "HmacSHA256"));
            byte[] full = mac.doFinal(canonical.getBytes(StandardCharsets.UTF_8));
            byte[] tag = new byte[HMAC_TAG_BYTES];
            System.arraycopy(full, 0, tag, 0, HMAC_TAG_BYTES);
            return tag;
        } catch (Throwable err) {
            return null;
        }
    }

    public static String computeDispatchMacHex(Context ctx,
                                               String hostPkg,
                                               int userId,
                                               String op,
                                               int chatType,
                                               int notifId,
                                               String peerUid,
                                               String peerUin,
                                               String title,
                                               int cardSeq) {
        byte[] key = obtainHmacKey(ctx, hostPkg, userId, false);
        byte[] tag = computeMacTagBytes(key, hostPkg, userId, op, chatType, notifId, peerUid, peerUin, title, cardSeq);
        return tag != null ? bytesToHex(tag) : "00000000000000000000000000000000";
    }

    public static PendingIntent createAuthToken(Context creatorContext, String targetPkg) {
        if (creatorContext == null) return null;
        int userId = ReceiverResolver.getContextUserId(creatorContext);
        String rawCreatorPkg = creatorContext.getPackageName();
        String safeCreatorPkg = TextUtils.isEmpty(rawCreatorPkg) ? ReplyProtocol.PKG_ANDROID : rawCreatorPkg;
        String nonceHex = obtainBootAuthNonceHex();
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
        // Bind to creatorContext's own package + boot SecureRandom nonce so force-stopping QQ never cancels system_server's token!
        tokenIntent.setPackage(safeCreatorPkg);
        tokenIntent.setData(Uri.parse("nachtzero://auth/u" + userId + "/" + nonceHex));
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
        if (minted != null && TOKEN_CACHE.size() < 16) {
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
        return verifyIncomingBroadcast(null, intent);
    }

    public static boolean verifyIncomingBroadcast(Context ctx, Intent intent) {
        if (!hasTrustedTokenOnly(intent)) {
            return false;
        }
        try {
            int myUserId = Process.myUid() / PER_USER_RANGE;
            return verifyImmutableUriAndMac(ctx, intent, myUserId);
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Cross-verifies critical dispatch extras against the kernel-locked immutable Data Uri
     * ("nachtzero://dispatch/<op>/u<userId>/c<chatType>/n<notifId>/m<32-hex-hmac>") using constant-time
     * MessageDigest.isEqual over the 256-bit SecureRandom HMAC-SHA256 secret key.
     */
    private static boolean verifyImmutableUriAndMac(Context ctx, Intent intent, int myUserId) {
        Uri data = intent.getData();
        if (data == null || !"nachtzero".equals(data.getScheme()) || !"dispatch".equals(data.getHost())) {
            return false;
        }
        List<String> segs = data.getPathSegments();
        if (segs == null || segs.size() < 5) {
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

        String seg4 = segs.get(4);
        if (seg4 == null || seg4.length() != (1 + HMAC_TAG_BYTES * 2) || seg4.charAt(0) != 'm') {
            return false;
        }
        String uriMacHex = seg4.substring(1);
        String extraMacHex = intent.getStringExtra(ReplyProtocol.EXTRA_IPC_MAC);
        if (!TextUtils.isEmpty(extraMacHex) && !uriMacHex.equalsIgnoreCase(extraMacHex)) {
            return false;
        }
        byte[] providedMac = hexToBytes(uriMacHex);
        if (providedMac == null || providedMac.length != HMAC_TAG_BYTES) {
            return false;
        }

        String hostPkg = intent.getStringExtra(ReplyProtocol.EXTRA_HOST_PKG);
        if (ctx != null && !TextUtils.isEmpty(ctx.getPackageName())) {
            if (TextUtils.isEmpty(hostPkg)) {
                hostPkg = ctx.getPackageName();
            } else if (!ctx.getPackageName().equals(hostPkg)) {
                return false;
            }
        }
        if (!ReplyProtocol.isTargetQqPackage(hostPkg)) {
            return false;
        }

        String peerUid = intent.getStringExtra(ReplyProtocol.EXTRA_PEER_UID);
        String peerUin = intent.getStringExtra(ReplyProtocol.EXTRA_PEER_UIN);
        String title = intent.getStringExtra(ReplyProtocol.EXTRA_TITLE);
        int cardSeq = intent.getIntExtra(ReplyProtocol.EXTRA_CARD_SEQ, 0);

        byte[] activeKey = obtainHmacKey(ctx, hostPkg, myUserId, false);
        byte[] expectedMac = computeMacTagBytes(
                activeKey, hostPkg, myUserId, op, extraChatType, extraNotifId, peerUid, peerUin, title, cardSeq
        );
        if (expectedMac != null && MessageDigest.isEqual(expectedMac, providedMac)) {
            return true;
        }

        if (ctx != null) {
            byte[] refreshedKey = obtainHmacKey(ctx, hostPkg, myUserId, true);
            if (refreshedKey != activeKey) {
                byte[] refreshedMac = computeMacTagBytes(
                        refreshedKey, hostPkg, myUserId, op, extraChatType, extraNotifId, peerUid, peerUin, title, cardSeq
                );
                if (refreshedMac != null && MessageDigest.isEqual(refreshedMac, providedMac)) {
                    return true;
                }
            }
        }

        byte[] localFallback = sProcessFallbackKey;
        if (localFallback != null && localFallback != activeKey) {
            byte[] fallbackMac = computeMacTagBytes(
                    localFallback, hostPkg, myUserId, op, extraChatType, extraNotifId, peerUid, peerUin, title, cardSeq
            );
            return fallbackMac != null && MessageDigest.isEqual(fallbackMac, providedMac);
        }
        return false;
    }

    public static String bytesToHex(byte[] bytes) {
        if (bytes == null) return "";
        char[] out = new char[bytes.length * 2];
        for (int j = 0; j < bytes.length; j++) {
            int v = bytes[j] & 0xFF;
            out[j * 2] = HEX_ARRAY[v >>> 4];
            out[j * 2 + 1] = HEX_ARRAY[v & 0x0F];
        }
        return new String(out);
    }

    public static byte[] hexToBytes(String hex) {
        if (hex == null || (hex.length() & 1) != 0) return null;
        int len = hex.length();
        byte[] data = new byte[len / 2];
        for (int i = 0; i < len; i += 2) {
            int hi = Character.digit(hex.charAt(i), 16);
            int lo = Character.digit(hex.charAt(i + 1), 16);
            if (hi < 0 || lo < 0) return null;
            data[i / 2] = (byte) ((hi << 4) + lo);
        }
        return data;
    }
}
