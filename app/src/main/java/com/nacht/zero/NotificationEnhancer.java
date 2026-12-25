package com.nacht.zero;

import android.app.Notification;
import android.app.PendingIntent;
import android.app.RemoteInput;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.graphics.drawable.Icon;
import android.net.Uri;
import android.os.Binder;
import android.os.Build;
import android.os.Process;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import android.os.Bundle;
import android.text.TextUtils;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Enhances QQ / TIM chat notifications with standard Android RemoteInput direct-reply
 * and "标为已读" actions so AstraFlow / AstraIsland ("通知上岛") natively renders the
 * inline reply input bar, draft lock, and Mark-as-Read button without switching apps.
 *
 * v1.2.9 fix (verified from live screen recording 1000086934.mp4):
 *   1. Mints a dedicated private-requestCode single-chat contentIntent from deep-cloned Intent
 *      snapshots so QQ's FLAG_UPDATE_CURRENT main-list PendingIntent mutation on 2nd+ messages
 *      never overwrites the notification's single-chat target in ActivityManagerService.
 *   2. Paired with QqProcessHook's pre-cancel + rotating fresh notification IDs so every 2nd+
 *      message arrives in SystemUI / AstraFlow as a genuine first-time ("首条新通知") sbn.getKey().
 */
public final class NotificationEnhancer {
    private NotificationEnhancer() {}

    private static final int FLAG_AUTOGROUP_SUMMARY_COMPAT = 0x00000400;

    private static final String[] MASKED_PLACEHOLDERS = {
            "你收到一条新消息",
            "您收到一条新消息",
            "收到一条新消息",
            "You have a new message"
    };

    private static final Pattern MULTI_CONV_SUMMARY_TEXT_PATTERN =
            Pattern.compile("^\\d+\\s*个(?:联系人|好友|群|群聊|会话).*发来\\s*\\d+\\+?\\s*条.*");

    private static final Pattern TRAILING_UNREAD_BADGE_PATTERN =
            Pattern.compile("\\s*[\\(（\\[](?:共)?(\\d+\\+?)\\s*(?:条新消息|条未读消息|条未读|条消息|新消息|未读|条)[\\)）\\]]\\s*$");

    private static final Pattern LEADING_UNREAD_BADGE_IN_TEXT_PATTERN =
            Pattern.compile("^(?:\\s*[\\(（\\[](?:共)?(\\d+\\+?)\\s*(?:条新消息|条未读消息|条未读|条消息|新消息|未读|条)[\\)）\\]])+\\s*");

    // Matches [N条] / (N条新消息) even when preceded by leading status tags like "[有人@我][3条] ..." or "[特别关心] [2条] ..."
    private static final Pattern PREFIX_CHAIN_COUNT_BADGE_PATTERN =
            Pattern.compile("^(\\s*(?:(?:\\[[^\\[\\]]{1,14}\\]|【[^【】]{1,14}】)\\s*)*?)[\\(（\\[](?:共)?(\\d+\\+?)\\s*(?:条新消息|条未读消息|条未读|条消息|新消息|未读|条)[\\)）\\]]\\s*");

    private static final Pattern ANY_INLINE_COUNT_BADGE_PATTERN =
            Pattern.compile("\\s*[\\(（\\[](?:共)?\\d+\\+?\\s*(?:条新消息|条未读消息|条未读|条消息|新消息|未读|条)[\\)）\\]]");

    private static final int PROCESS_BIRTH_SEED =
            (int) (((System.currentTimeMillis() / 17L) ^ (android.os.Process.myPid() * 313L)) & 0x007FFFF0);
    private static final AtomicInteger ACTION_PI_SEQ = new AtomicInteger(0x1000 + PROCESS_BIRTH_SEED);
    private static final AtomicInteger CHAT_PI_SEQ = new AtomicInteger(1 + (PROCESS_BIRTH_SEED & 0x000FFFFF));
    private static final ConcurrentHashMap<String, Integer> CHAT_PI_CODES = new ConcurrentHashMap<>();
    private static volatile boolean sNotifFieldsResolved;
    private static volatile Field sGroupAlertBehaviorField;
    private static volatile Field sGroupKeyField;
    private static volatile Field sSortKeyField;

    public static boolean shouldSkipNotification(Notification n) {
        if (n == null) return true;
        if ((n.flags & Notification.FLAG_ONGOING_EVENT) != 0) return true;
        if ((n.flags & Notification.FLAG_FOREGROUND_SERVICE) != 0) return true;
        if ((n.flags & FLAG_AUTOGROUP_SUMMARY_COMPAT) != 0) return true;
        if (Notification.CATEGORY_CALL.equals(n.category)
                || Notification.CATEGORY_PROGRESS.equals(n.category)) {
            return true;
        }
        Bundle extras = n.extras;
        if (extras != null) {
            if (extras.getBoolean(ReplyProtocol.EXTRA_ISLAND_ENHANCED, false)) {
                return true;
            }
            if (extras.containsKey(Notification.EXTRA_PROGRESS_MAX)
                    && extras.getInt(Notification.EXTRA_PROGRESS_MAX, 0) > 0) {
                return true;
            }
            if (extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE, false)) {
                return true;
            }
        }
        return hasExistingRemoteInput(n);
    }

    /**
     * Strips any previously injected com.nacht.zero.* extras from a host Notification before
     * fresh metadata extraction so QQ reusing a NotificationCompat.Builder across different
     * contacts can NEVER carry a previous contact's EXTRA_PEER_UID onto a new contact!
     * Returns a same-title fallback RouteHint ONLY if the notification had prior enhanced extras.
     */
    public static ReplyProtocol.RouteHint stripStaleInjectedExtras(Notification n) {
        if (n == null || n.extras == null) return null;
        Bundle ex = n.extras;
        ReplyProtocol.RouteHint prior = null;
        if (ex.getBoolean(ReplyProtocol.EXTRA_ISLAND_ENHANCED, false)) {
            prior = new ReplyProtocol.RouteHint();
            prior.chatType = ex.getInt(ReplyProtocol.EXTRA_CHAT_TYPE, ReplyProtocol.NT_CHAT_UNKNOWN);
            prior.peerUid = ex.getString(ReplyProtocol.EXTRA_PEER_UID, "");
            prior.peerUin = ex.getString(ReplyProtocol.EXTRA_PEER_UIN, "");
            prior.guildId = ex.getString(ReplyProtocol.EXTRA_GUILD_ID, "");
            prior.title = ex.getString(ReplyProtocol.EXTRA_TITLE, "");
            prior.directVerified = ex.getBoolean(ReplyProtocol.EXTRA_DIRECT_VERIFIED, false);
        }
        ex.remove(ReplyProtocol.EXTRA_ISLAND_ENHANCED);
        ex.remove(ReplyProtocol.EXTRA_SYS_UPGRADED);
        ex.remove(ReplyProtocol.EXTRA_SYS_UPGRADED_V3);
        ex.remove(ReplyProtocol.EXTRA_SYS_UPGRADED_V4);
        ex.remove(ReplyProtocol.EXTRA_SYS_UPGRADED_V6);
        ex.remove(ReplyProtocol.EXTRA_CHAT_TYPE);
        ex.remove(ReplyProtocol.EXTRA_PEER_UID);
        ex.remove(ReplyProtocol.EXTRA_PEER_UIN);
        ex.remove(ReplyProtocol.EXTRA_GUILD_ID);
        ex.remove(ReplyProtocol.EXTRA_TITLE);
        ex.remove(ReplyProtocol.EXTRA_DIRECT_VERIFIED);
        ex.remove(ReplyProtocol.EXTRA_CARD_SEQ);
        return prior;
    }

    public static boolean hasExistingRemoteInput(Notification n) {
        if (n != null && n.actions != null) {
            for (Notification.Action act : n.actions) {
                if (act != null && act.getRemoteInputs() != null && act.getRemoteInputs().length > 0) {
                    return true;
                }
            }
        }
        return false;
    }

    public static String extractNotificationTitle(Notification n) {
        if (n == null || n.extras == null) return "";
        CharSequence convTitle = n.extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE);
        if (!TextUtils.isEmpty(convTitle) && !isGenericAppTitle(convTitle.toString())) {
            return convTitle.toString().trim();
        }
        CharSequence title = n.extras.getCharSequence(Notification.EXTRA_TITLE);
        if (!TextUtils.isEmpty(title)) {
            return title.toString().trim();
        }
        CharSequence bigTitle = n.extras.getCharSequence(Notification.EXTRA_TITLE_BIG);
        if (!TextUtils.isEmpty(bigTitle)) {
            return bigTitle.toString().trim();
        }
        CharSequence subText = n.extras.getCharSequence(Notification.EXTRA_SUB_TEXT);
        if (!TextUtils.isEmpty(subText)) {
            return subText.toString().trim();
        }
        return "";
    }

    public static String extractNotificationText(Notification n) {
        if (n == null || n.extras == null) return "";
        CharSequence text = n.extras.getCharSequence(Notification.EXTRA_TEXT);
        if (!TextUtils.isEmpty(text)) {
            return text.toString().trim();
        }
        CharSequence bigText = n.extras.getCharSequence(Notification.EXTRA_BIG_TEXT);
        if (!TextUtils.isEmpty(bigText)) {
            return bigText.toString().trim();
        }
        CharSequence[] lines = n.extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES);
        if (lines != null && lines.length > 0) {
            for (int i = lines.length - 1; i >= 0; i--) {
                if (!TextUtils.isEmpty(lines[i])) {
                    return lines[i].toString().trim();
                }
            }
        }
        return "";
    }

    public static boolean isGenericAppTitle(String rawOrNormTitle) {
        if (TextUtils.isEmpty(rawOrNormTitle)) return true;
        String norm = PeerCache.normalizeTitle(rawOrNormTitle);
        return TextUtils.isEmpty(norm)
                || "QQ".equalsIgnoreCase(norm)
                || "TIM".equalsIgnoreCase(norm)
                || "腾讯QQ".equalsIgnoreCase(norm)
                || "手机QQ".equalsIgnoreCase(norm);
    }

    public static boolean isGenericAppOrMultiConvSummary(Notification n) {
        String title = extractNotificationTitle(n);
        if (isGenericAppTitle(title)) {
            return true;
        }
        String text = extractNotificationText(n);
        return !TextUtils.isEmpty(text) && MULTI_CONV_SUMMARY_TEXT_PATTERN.matcher(text).matches();
    }

    public static boolean isPrivacyMaskedWithoutTarget(Notification n, ReplyProtocol.RouteHint hint) {
        String text = extractNotificationText(n);
        if (!TextUtils.isEmpty(text) && MULTI_CONV_SUMMARY_TEXT_PATTERN.matcher(text).matches()) {
            return true;
        }
        if (hint != null && hint.hasDirectTarget()) {
            return false;
        }
        String title = extractNotificationTitle(n);
        if (isGenericAppTitle(title)) {
            return true;
        }
        for (String masked : MASKED_PLACEHOLDERS) {
            if (masked.equals(text)) {
                return true;
            }
        }
        return false;
    }

    private static void ensureNotificationFieldsResolved() {
        if (sNotifFieldsResolved) return;
        sNotifFieldsResolved = true;
        try {
            Field fAlert = Notification.class.getDeclaredField("mGroupAlertBehavior");
            fAlert.setAccessible(true);
            sGroupAlertBehaviorField = fAlert;
        } catch (Throwable ignored) {
        }
        try {
            Field fGroup = Notification.class.getDeclaredField("mGroupKey");
            fGroup.setAccessible(true);
            sGroupKeyField = fGroup;
        } catch (Throwable ignored) {
        }
        try {
            Field fSort = Notification.class.getDeclaredField("mSortKey");
            fSort.setAccessible(true);
            sSortKeyField = fSort;
        } catch (Throwable ignored) {
        }
    }

    public static void demoteSingleChatSummaryAndGrouping(Notification notification) {
        if (notification == null) return;
        ensureNotificationFieldsResolved();
        notification.flags &= ~Notification.FLAG_GROUP_SUMMARY;
        notification.flags &= ~Notification.FLAG_ONLY_ALERT_ONCE;
        notification.number = 0;
        if (Build.VERSION.SDK_INT >= 26 && sGroupAlertBehaviorField != null) {
            try {
                sGroupAlertBehaviorField.setInt(notification, Notification.GROUP_ALERT_ALL);
            } catch (Throwable ignored) {
            }
        }
        if (sGroupKeyField != null) {
            try {
                sGroupKeyField.set(notification, null);
            } catch (Throwable ignored) {
            }
        }
        if (sSortKeyField != null) {
            try {
                sSortKeyField.set(notification, null);
            } catch (Throwable ignored) {
            }
        }
    }

    private static String sanitizeMultiCountMarkers(Notification notification,
                                                    String rawTitle,
                                                    String cleanDisplayTarget) {
        if (notification == null || notification.extras == null) return null;
        Bundle extras = notification.extras;

        String countNum = null;
        if (notification.number > 1) {
            countNum = String.valueOf(notification.number);
        }
        if (!TextUtils.isEmpty(rawTitle)) {
            Matcher mTrail = TRAILING_UNREAD_BADGE_PATTERN.matcher(rawTitle.trim());
            if (mTrail.find()) {
                countNum = mTrail.group(1);
            } else {
                Matcher mLead = PREFIX_CHAIN_COUNT_BADGE_PATTERN.matcher(rawTitle.trim());
                if (mLead.find()) {
                    countNum = mLead.group(2);
                }
            }
        }

        if (!TextUtils.isEmpty(cleanDisplayTarget)) {
            extras.putCharSequence(Notification.EXTRA_TITLE, cleanDisplayTarget);
            if (extras.containsKey(Notification.EXTRA_TITLE_BIG)) {
                extras.putCharSequence(Notification.EXTRA_TITLE_BIG, cleanDisplayTarget);
            }
            if (extras.containsKey(Notification.EXTRA_CONVERSATION_TITLE)) {
                extras.putCharSequence(Notification.EXTRA_CONVERSATION_TITLE, cleanDisplayTarget);
            }
        }

        String curText = extractNotificationText(notification);
        if (!TextUtils.isEmpty(curText)) {
            String working = curText;
            for (int pass = 0; pass < 4; pass++) {
                Matcher prefixCountMatcher = PREFIX_CHAIN_COUNT_BADGE_PATTERN.matcher(working);
                if (!prefixCountMatcher.find()) {
                    break;
                }
                if (TextUtils.isEmpty(countNum)) {
                    countNum = prefixCountMatcher.group(2);
                }
                String preservedPrefix = prefixCountMatcher.group(1);
                String tail = working.substring(prefixCountMatcher.end()).trim();
                String rebuilt = (TextUtils.isEmpty(preservedPrefix) || TextUtils.isEmpty(preservedPrefix.trim()))
                        ? tail
                        : (preservedPrefix.trim() + (TextUtils.isEmpty(tail) ? "" : (" " + tail)));
                if (TextUtils.isEmpty(rebuilt)) {
                    break;
                }
                working = rebuilt;
            }
            curText = working;
            extras.putCharSequence(Notification.EXTRA_TEXT, curText);
            if (extras.containsKey(Notification.EXTRA_BIG_TEXT)) {
                extras.putCharSequence(Notification.EXTRA_BIG_TEXT, curText);
            }
        }

        if (notification.tickerText != null) {
            String cleanTicker = ANY_INLINE_COUNT_BADGE_PATTERN
                    .matcher(notification.tickerText.toString())
                    .replaceAll("");
            notification.tickerText = cleanTicker;
        }

        notification.number = 0;
        extras.remove("android.number");
        extras.remove(Notification.EXTRA_INFO_TEXT);
        extras.remove(Notification.EXTRA_SUMMARY_TEXT);
        extras.remove(Notification.EXTRA_SUB_TEXT);
        String template = extras.getString(Notification.EXTRA_TEMPLATE);
        if ("android.app.Notification$InboxStyle".equals(template)) {
            extras.remove(Notification.EXTRA_TEMPLATE);
            extras.remove(Notification.EXTRA_TEXT_LINES);
        }

        return countNum;
    }

    public static boolean attachDirectReplyActions(Context creatorContext,
                                                   String hostPkg,
                                                   ComponentName staticReceiver,
                                                   Notification notification,
                                                   ReplyProtocol.RouteHint hint) {
        if (creatorContext == null || staticReceiver == null || notification == null || hint == null) {
            return false;
        }
        if (isPrivacyMaskedWithoutTarget(notification, hint)) {
            return false;
        }

        if (notification.extras == null) {
            notification.extras = new Bundle();
        }

        String currentNotifTitle = extractNotificationTitle(notification);
        String rawTitle = !TextUtils.isEmpty(currentNotifTitle) ? currentNotifTitle : hint.title;
        String displayTarget = PeerCache.normalizeTitle(rawTitle);
        if (TextUtils.isEmpty(displayTarget)) {
            displayTarget = PeerCache.normalizeTitle(hint.title);
        }
        if (TextUtils.isEmpty(displayTarget)) {
            displayTarget = rawTitle;
        }

        String countNum = sanitizeMultiCountMarkers(notification, rawTitle, displayTarget);
        demoteSingleChatSummaryAndGrouping(notification);

        // Always pin contentIntent to an un-mutated private-requestCode single-chat PendingIntent
        // whenever we have a verified single-chat Intent snapshot for this peer, preventing QQ's
        // FLAG_UPDATE_CURRENT main-tab PendingIntent mutation on 2nd+ messages!
        if (!ReplyProtocol.PKG_ANDROID.equals(creatorContext.getPackageName())) {
            Intent directChatIntent = PeerCache.lookupDirectChatIntent(hint.peerUid, displayTarget);
            if (directChatIntent != null) {
                try {
                    String peerKey = hostPkg + "|chat|" + (TextUtils.isEmpty(hint.peerUid) ? ("t:" + displayTarget) : ("u:" + hint.peerUid));
                    Integer assigned = CHAT_PI_CODES.get(peerKey);
                    if (assigned == null) {
                        if (CHAT_PI_CODES.size() > 512) {
                            CHAT_PI_CODES.clear();
                        }
                        int nextCode = 0x2A000000 | (CHAT_PI_SEQ.incrementAndGet() & 0x00FFFFFF);
                        Integer prev = CHAT_PI_CODES.putIfAbsent(peerKey, nextCode);
                        assigned = prev != null ? prev : nextCode;
                    }
                    int chatPiSeed = assigned;
                    PendingIntent dedicatedChatPi = PendingIntent.getActivity(
                            creatorContext,
                            chatPiSeed,
                            directChatIntent,
                            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
                    );
                    if (dedicatedChatPi != null) {
                        notification.contentIntent = dedicatedChatPi;
                    }
                } catch (Throwable ignored) {
                }
            }
        }

        String baseReplyLabel = TextUtils.isEmpty(displayTarget) ? "回复消息" : ("回复 " + displayTarget);
        String replyHintLabel = (!TextUtils.isEmpty(countNum) && !"1".equals(countNum))
                ? (baseReplyLabel + " (×" + countNum + ")")
                : baseReplyLabel;

        int targetUserId = ReceiverResolver.getContextUserId(creatorContext);
        int stableSeed = 0x30000000 | (ACTION_PI_SEQ.addAndGet(4) & 0x0FFFFFFF);

        PendingIntent authToken = IpcAuth.createAuthToken(creatorContext, hostPkg);

        // 1. Direct-Reply Action
        Intent replyIntent = buildBaseActionIntent(creatorContext, staticReceiver, hostPkg, targetUserId, ReplyProtocol.OP_REPLY, hint, displayTarget, authToken, stableSeed);
        int replyPiFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 31) {
            replyPiFlags |= PendingIntent.FLAG_MUTABLE;
        }
        PendingIntent replyPi = getBroadcastSafe(creatorContext, stableSeed + 1, replyIntent, replyPiFlags);

        RemoteInput remoteInput = new RemoteInput.Builder(ReplyProtocol.REMOTE_INPUT_KEY)
                .setLabel(replyHintLabel)
                .setAllowFreeFormInput(true)
                .build();

        Icon replyIcon = Icon.createWithResource("android", android.R.drawable.ic_menu_send);
        Notification.Action.Builder replyActionBuilder = new Notification.Action.Builder(replyIcon, "回复", replyPi)
                .addRemoteInput(remoteInput)
                .setAllowGeneratedReplies(false);
        if (Build.VERSION.SDK_INT >= 28) {
            replyActionBuilder.setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY);
        }
        if (Build.VERSION.SDK_INT >= 29) {
            replyActionBuilder.setContextual(false);
        }
        Bundle replyExtras = new Bundle();
        replyExtras.putBoolean("android.support.action.showsUserInterface", false);
        replyActionBuilder.addExtras(replyExtras);
        Notification.Action replyAction = replyActionBuilder.build();

        // 2. "标为已读" Action
        Intent readIntent = buildBaseActionIntent(creatorContext, staticReceiver, hostPkg, targetUserId, ReplyProtocol.OP_MARK_READ, hint, displayTarget, authToken, stableSeed);
        int readPiFlags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        PendingIntent readPi = getBroadcastSafe(creatorContext, stableSeed + 2, readIntent, readPiFlags);

        Icon readIcon = Icon.createWithResource("android", android.R.drawable.ic_menu_view);
        Notification.Action.Builder readBuilder = new Notification.Action.Builder(readIcon, "标为已读", readPi);
        if (Build.VERSION.SDK_INT >= 28) {
            readBuilder.setSemanticAction(Notification.Action.SEMANTIC_ACTION_MARK_AS_READ);
        }
        if (Build.VERSION.SDK_INT >= 29) {
            readBuilder.setContextual(false);
        }
        Bundle readExtras = new Bundle();
        readExtras.putBoolean("android.support.action.showsUserInterface", false);
        readBuilder.addExtras(readExtras);
        Notification.Action markReadAction = readBuilder.build();

        List<Notification.Action> mergedActions = new ArrayList<>();
        mergedActions.add(replyAction);
        mergedActions.add(markReadAction);
        if (notification.actions != null) {
            for (Notification.Action existing : notification.actions) {
                if (existing == null) continue;
                boolean isOurReply = existing.getRemoteInputs() != null && existing.getRemoteInputs().length > 0;
                boolean isOurRead = "标为已读".contentEquals(existing.title != null ? existing.title : "");
                if (!isOurReply && !isOurRead) {
                    mergedActions.add(existing);
                }
            }
        }
        notification.actions = mergedActions.toArray(new Notification.Action[0]);

        try {
            ArrayList<Notification.Action> wearableActions = new ArrayList<>();
            wearableActions.add(replyAction);
            wearableActions.add(markReadAction);
            Bundle wearableBundle = notification.extras.getBundle("android.wearable.EXTENSIONS");
            if (wearableBundle == null) {
                wearableBundle = new Bundle();
            }
            wearableBundle.putParcelableArrayList("actions", wearableActions);
            notification.extras.putBundle("android.wearable.EXTENSIONS", wearableBundle);
        } catch (Throwable ignored) {
        }

        notification.category = Notification.CATEGORY_MESSAGE;
        notification.extras.putInt(ReplyProtocol.EXTRA_CHAT_TYPE, hint.chatType);
        notification.extras.putString(ReplyProtocol.EXTRA_PEER_UID, hint.peerUid == null ? "" : hint.peerUid);
        notification.extras.putString(ReplyProtocol.EXTRA_PEER_UIN, hint.peerUin == null ? "" : hint.peerUin);
        notification.extras.putString(ReplyProtocol.EXTRA_GUILD_ID, hint.guildId == null ? "" : hint.guildId);
        notification.extras.putString(ReplyProtocol.EXTRA_TITLE, displayTarget == null ? "" : displayTarget);
        notification.extras.putBoolean(ReplyProtocol.EXTRA_DIRECT_VERIFIED, hint.directVerified);
        notification.extras.putBoolean(ReplyProtocol.EXTRA_ISLAND_ENHANCED, true);
        notification.extras.putBoolean(ReplyProtocol.EXTRA_SYS_UPGRADED, true);
        notification.extras.putBoolean(ReplyProtocol.EXTRA_SYS_UPGRADED_V3, true);
        notification.extras.putBoolean(ReplyProtocol.EXTRA_SYS_UPGRADED_V4, true);
        notification.extras.putBoolean(ReplyProtocol.EXTRA_SYS_UPGRADED_V6, true);
        return true;
    }

    private static PendingIntent getBroadcastSafe(Context ctx, int reqCode, Intent intent, int flags) {
        if (Process.myUid() == Process.SYSTEM_UID) {
            final long ident = Binder.clearCallingIdentity();
            try {
                return PendingIntent.getBroadcast(ctx, reqCode, intent, flags);
            } finally {
                Binder.restoreCallingIdentity(ident);
            }
        }
        return PendingIntent.getBroadcast(ctx, reqCode, intent, flags);
    }

    private static Intent buildBaseActionIntent(Context creatorContext,
                                                ComponentName staticReceiver,
                                                String hostPkg,
                                                int targetUserId,
                                                String op,
                                                ReplyProtocol.RouteHint hint,
                                                String displayTarget,
                                                PendingIntent authToken,
                                                int cardSeq) {
        Intent intent = new Intent(ReplyProtocol.ACTION_DIRECT_DISPATCH + "." + op);
        String macHex = IpcAuth.computeDispatchMacHex(
                creatorContext,
                hostPkg,
                targetUserId,
                op,
                hint.chatType,
                hint.notifId,
                hint.peerUid,
                hint.peerUin,
                displayTarget,
                cardSeq
        );
        intent.setData(Uri.parse("nachtzero://dispatch/" + op
                + "/u" + targetUserId
                + "/c" + hint.chatType
                + "/n" + hint.notifId
                + "/m" + macHex));
        intent.setComponent(staticReceiver);
        intent.setPackage(hostPkg);
        intent.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES | Intent.FLAG_RECEIVER_FOREGROUND);
        intent.putExtra(ReplyProtocol.EXTRA_OP, op);
        intent.putExtra(ReplyProtocol.EXTRA_HOST_PKG, hostPkg);
        intent.putExtra(ReplyProtocol.EXTRA_TARGET_USER_ID, targetUserId);
        intent.putExtra(ReplyProtocol.EXTRA_DIRECT_VERIFIED, hint.directVerified);
        intent.putExtra(ReplyProtocol.EXTRA_CARD_SEQ, cardSeq);
        intent.putExtra(ReplyProtocol.EXTRA_IPC_MAC, macHex);
        intent.putExtra(ReplyProtocol.EXTRA_AUTH_TOKEN, authToken);
        intent.putExtra(ReplyProtocol.EXTRA_CHAT_TYPE, hint.chatType);
        intent.putExtra(ReplyProtocol.EXTRA_PEER_UID, hint.peerUid == null ? "" : hint.peerUid);
        intent.putExtra(ReplyProtocol.EXTRA_PEER_UIN, hint.peerUin == null ? "" : hint.peerUin);
        intent.putExtra(ReplyProtocol.EXTRA_GUILD_ID, hint.guildId == null ? "" : hint.guildId);
        intent.putExtra(ReplyProtocol.EXTRA_TITLE, displayTarget == null ? "" : displayTarget);
        intent.putExtra(ReplyProtocol.EXTRA_NOTIF_TAG, hint.notifTag);
        intent.putExtra(ReplyProtocol.EXTRA_NOTIF_ID, hint.notifId);
        return intent;
    }
}
