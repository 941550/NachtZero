package com.nacht.zero;

import android.app.Notification;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Parcelable;
import android.text.TextUtils;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Zero-Misroute Hardened Session Cache & Notification Metadata Extractor (v1.3.3 Store Edition):
 *   1. Multi-peer collision-aware title registry (TITLE_TO_PEERS): never silently overwrites same-named
 *      contacts/groups, and prioritizes actual notification display name (remark > peerName/nick).
 *   2. Eliminates 3.5s sLatestIncoming blind recency guessing completely.
 *   3. Group-first lock + strict non-peer key blacklist (self/sender/from/login/current/member/at/owner)
 *      so group speaker "u_..." UIDs or selfUid can NEVER hijack a notification's target.
 */
public final class PeerCache {
    private PeerCache() {}

    private static final int MAX_MEM_ENTRIES = 200;
    private static final Pattern TRAILING_COUNT_PATTERN =
            Pattern.compile("\\s*[\\(（\\[](?:共)?\\d+\\+?\\s*(?:条新消息|条未读消息|条未读|条消息|新消息|未读|条)[\\)）\\]]\\s*$");
    private static final Pattern LEADING_STATUS_TAG_PATTERN =
            Pattern.compile("^(?:\\s*(?:\\[[^\\[\\]]{1,14}\\]|【[^【】]{1,14}】))+\\s*");
    private static final Pattern NT_C2C_UID_PATTERN =
            Pattern.compile("^u_[A-Za-z0-9_\\-]{10,64}$");
    private static final Pattern NUMERIC_UIN_PATTERN =
            Pattern.compile("^[1-9]\\d{4,12}$");

    private static final String[] NON_PEER_KEY_TOKENS = {
            "self", "sender", "from", "my_", "myuid", "myuin", "login", "current",
            "account", "owner", "author", "member", "at_uid", "atuid", "atntuid",
            "operator", "creator", "master", "admin", "sub_uin", "host_uin"
    };

    public static final class CachedPeer {
        public final int chatType;
        public final String peerUid;
        public final String peerUin;
        public final String guildId;
        public final String title;
        public final long timestampMs;

        public CachedPeer(int chatType, String peerUid, String peerUin, String guildId, String title) {
            this.chatType = chatType;
            this.peerUid = peerUid == null ? "" : peerUid;
            this.peerUin = peerUin == null ? "" : peerUin;
            this.guildId = guildId == null ? "" : guildId;
            this.title = title == null ? "" : title;
            this.timestampMs = System.currentTimeMillis();
        }
    }

    public static final class TitleLookupResult {
        public final CachedPeer peer;
        public final boolean ambiguous;

        public TitleLookupResult(CachedPeer peer, boolean ambiguous) {
            this.peer = peer;
            this.ambiguous = ambiguous;
        }
    }

    private static final Object PENDING_INTENT_LOCK = new Object();
    private static final LinkedHashMap<PendingIntent, Intent> PENDING_INTENTS =
            new LinkedHashMap<PendingIntent, Intent>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<PendingIntent, Intent> eldest) {
                    return size() > 96;
                }
            };

    private static final LinkedHashMap<String, Intent> DIRECT_CHAT_INTENTS_BY_UID =
            new LinkedHashMap<String, Intent>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Intent> eldest) {
                    return size() > 96;
                }
            };

    private static final LinkedHashMap<String, Intent> DIRECT_CHAT_INTENTS_BY_TITLE =
            new LinkedHashMap<String, Intent>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Intent> eldest) {
                    return size() > 96;
                }
            };
    private static final Map<String, String> DIRECT_CHAT_TITLE_OWNER = new HashMap<>();
    private static final Set<String> AMBIGUOUS_CHAT_TITLES = new HashSet<>();
    private static final Set<String> PERSISTED_UINS = new HashSet<>();
    private static int sPersistedWriteOps = 0;

    private static final LinkedHashMap<String, String> UIN_TO_UID =
            new LinkedHashMap<String, String>(96, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
                    return size() > MAX_MEM_ENTRIES;
                }
            };

    private static final LinkedHashMap<String, String> UID_TO_PRIMARY_TITLE =
            new LinkedHashMap<String, String>(96, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
                    return size() > MAX_MEM_ENTRIES;
                }
            };

    private static final LinkedHashMap<String, LinkedHashMap<String, CachedPeer>> TITLE_TO_PEERS =
            new LinkedHashMap<String, LinkedHashMap<String, CachedPeer>>(96, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, LinkedHashMap<String, CachedPeer>> eldest) {
                    return size() > MAX_MEM_ENTRIES;
                }
            };

    public static boolean isLikelyNtC2cUid(String s) {
        return !TextUtils.isEmpty(s) && NT_C2C_UID_PATTERN.matcher(s.trim()).matches();
    }

    public static boolean isLikelyNumericUin(String s) {
        return !TextUtils.isEmpty(s) && NUMERIC_UIN_PATTERN.matcher(s.trim()).matches();
    }

    public static boolean isNonPeerKeyName(String rawKey) {
        if (TextUtils.isEmpty(rawKey)) return false;
        String lower = rawKey.toLowerCase();
        for (String tok : NON_PEER_KEY_TOKENS) {
            if (lower.contains(tok)) {
                return true;
            }
        }
        return false;
    }

    public static String normalizeTitle(String rawTitle) {
        if (TextUtils.isEmpty(rawTitle)) return "";
        String t = rawTitle.trim();
        String noTrail = TRAILING_COUNT_PATTERN.matcher(t).replaceFirst("").trim();
        if (!TextUtils.isEmpty(noTrail)) {
            t = noTrail;
        }
        String noLead = LEADING_STATUS_TAG_PATTERN.matcher(t).replaceFirst("").trim();
        if (!TextUtils.isEmpty(noLead)) {
            t = noLead;
        }
        String noTrail2 = TRAILING_COUNT_PATTERN.matcher(t).replaceFirst("").trim();
        return TextUtils.isEmpty(noTrail2) ? t : noTrail2;
    }

    /**
     * Exact normalized display-title equality for 1-on-1 C2C friends (never fuzzy-prefixes).
     */
    public static boolean exactNormalizedTitleMatch(String notifTitle, String candidateName) {
        if (TextUtils.isEmpty(notifTitle) || TextUtils.isEmpty(candidateName)) {
            return false;
        }
        String a = normalizeTitle(notifTitle);
        String b = normalizeTitle(candidateName);
        return !TextUtils.isEmpty(a) && a.equals(b);
    }

    /**
     * Group-chat notification title matching: supports exact group name OR explicit speaker-prefixed
     * group formats ("群名: 成员", "群名：成员", "成员 (群名)", "成员（群名）") without matching
     * distinct suffixed groups like "原神-二群" or "原神(2群)".
     */
    public static boolean groupTitleMatches(String notifTitle, String candidateGroupName) {
        if (TextUtils.isEmpty(notifTitle) || TextUtils.isEmpty(candidateGroupName)) {
            return false;
        }
        String a = normalizeTitle(notifTitle);
        String b = normalizeTitle(candidateGroupName);
        if (TextUtils.isEmpty(a) || TextUtils.isEmpty(b)) {
            return false;
        }
        if (a.equals(b)) {
            return true;
        }
        return a.startsWith(b + ": ")
                || a.startsWith(b + ":")
                || a.startsWith(b + "：")
                || a.endsWith(" (" + b + ")")
                || a.endsWith("（" + b + "）");
    }

    public static boolean titlesMatch(String notifTitle, String candidateName) {
        return groupTitleMatches(notifTitle, candidateName);
    }

    /**
     * Extracts bare group name when a cold-boot notification title includes a speaker prefix/suffix
     * ("摸鱼群: 张三", "摸鱼群：张三", "张三 (摸鱼群)", "张三（摸鱼群）"), returning "" if no speaker wrapper exists.
     */
    public static String extractGroupBaseCandidate(String rawOrNormTitle) {
        String norm = normalizeTitle(rawOrNormTitle);
        if (TextUtils.isEmpty(norm)) return "";
        int asciiColon = norm.indexOf(':');
        int fullColon = norm.indexOf('：');
        int colonIdx = -1;
        if (asciiColon > 0 && fullColon > 0) colonIdx = Math.min(asciiColon, fullColon);
        else if (asciiColon > 0) colonIdx = asciiColon;
        else if (fullColon > 0) colonIdx = fullColon;
        if (colonIdx >= 2) {
            return norm.substring(0, colonIdx).trim();
        }
        if (norm.endsWith(")")) {
            int open = norm.lastIndexOf(" (");
            if (open > 0 && open + 2 < norm.length() - 1) {
                return norm.substring(open + 2, norm.length() - 1).trim();
            }
        }
        if (norm.endsWith("）")) {
            int open = norm.lastIndexOf("（");
            if (open > 0 && open + 1 < norm.length() - 1) {
                return norm.substring(open + 1, norm.length() - 1).trim();
            }
        }
        return "";
    }

    /**
     * Matches two group notification titles even when different members spoke across consecutive
     * cold-start notifications ("某群: 张三" vs "某群: 李四"), without conflating "原神-1群" and "原神-2群".
     */
    public static boolean sameGroupNotificationTitles(String sbnTitle,
                                                      String targetTitle,
                                                      String canonicalGroupTitle) {
        String a = normalizeTitle(sbnTitle);
        String b = normalizeTitle(targetTitle);
        String canon = normalizeTitle(canonicalGroupTitle);
        if (!TextUtils.isEmpty(a) && !TextUtils.isEmpty(canon) && groupTitleMatches(a, canon)) {
            return true;
        }
        if (TextUtils.isEmpty(a) || TextUtils.isEmpty(b)) {
            return false;
        }
        if (a.equals(b) || groupTitleMatches(a, b) || groupTitleMatches(b, a)) {
            return true;
        }
        String baseA = extractGroupBaseCandidate(a);
        String baseB = extractGroupBaseCandidate(b);
        if (!TextUtils.isEmpty(baseA) && !TextUtils.isEmpty(baseB) && baseA.equals(baseB)) {
            return true;
        }
        if (!TextUtils.isEmpty(baseA) && baseA.equals(b)) return true;
        if (!TextUtils.isEmpty(baseB) && baseB.equals(a)) return true;
        return false;
    }

    public static synchronized String lookupPrimaryTitleByUid(String peerUid) {
        if (TextUtils.isEmpty(peerUid)) return "";
        String found = UID_TO_PRIMARY_TITLE.get(peerUid.trim());
        return found == null ? "" : found;
    }

    private static Intent deepCloneIntent(Intent src) {
        if (src == null) return null;
        Intent copy = new Intent(src);
        try {
            Bundle ex = src.getExtras();
            if (ex != null) {
                copy.replaceExtras(new Bundle(ex));
            }
        } catch (Throwable ignored) {
        }
        return copy;
    }

    public static void recordPendingIntent(PendingIntent pi, Intent intent) {
        if (pi == null || intent == null) return;
        String act = intent.getAction();
        if (ReplyProtocol.ACTION_AUTH_TOKEN.equals(act)
                || (act != null && act.startsWith(ReplyProtocol.ACTION_DIRECT_DISPATCH))) {
            return;
        }
        // Filter empty heartbeat/alarm/push intents (no Data URI and no Extras) so background chatter
        // never contends with PeerCache.class or evicts real chat contentIntents from the 240-slot LRU.
        Uri data = intent.getData();
        Bundle rawExtras = null;
        try {
            rawExtras = intent.getExtras();
        } catch (Throwable ignored) {
        }
        if (data == null && (rawExtras == null || rawExtras.isEmpty())) {
            return;
        }
        Intent cloned = deepCloneIntent(intent);
        synchronized (PENDING_INTENT_LOCK) {
            PENDING_INTENTS.put(pi, cloned);
        }
    }

    public static Intent lookupPendingIntent(PendingIntent pi) {
        if (pi == null) return null;
        synchronized (PENDING_INTENT_LOCK) {
            Intent found = PENDING_INTENTS.get(pi);
            return found != null ? deepCloneIntent(found) : null;
        }
    }

    public static synchronized void recordDirectChatIntent(String peerUid, String title, Intent chatIntent) {
        if (chatIntent == null) return;
        String act = chatIntent.getAction();
        if (act != null && act.startsWith(ReplyProtocol.ACTION_DIRECT_DISPATCH)) {
            return;
        }
        Intent snap = deepCloneIntent(chatIntent);
        String cleanUid = peerUid == null ? "" : peerUid.trim();
        if (!TextUtils.isEmpty(cleanUid)) {
            DIRECT_CHAT_INTENTS_BY_UID.put(cleanUid, snap);
        }
        String normTitle = normalizeTitle(title);
        if (!TextUtils.isEmpty(normTitle)
                && !"QQ".equalsIgnoreCase(normTitle)
                && !"TIM".equalsIgnoreCase(normTitle)) {
            if (!TextUtils.isEmpty(cleanUid)) {
                String prevOwner = DIRECT_CHAT_TITLE_OWNER.get(normTitle);
                if (prevOwner != null && !prevOwner.equals(cleanUid)) {
                    AMBIGUOUS_CHAT_TITLES.add(normTitle);
                    DIRECT_CHAT_INTENTS_BY_TITLE.remove(normTitle);
                    return;
                }
                if (!AMBIGUOUS_CHAT_TITLES.contains(normTitle)) {
                    DIRECT_CHAT_TITLE_OWNER.put(normTitle, cleanUid);
                    DIRECT_CHAT_INTENTS_BY_TITLE.put(normTitle, snap);
                }
            } else if (!AMBIGUOUS_CHAT_TITLES.contains(normTitle)
                    && !DIRECT_CHAT_TITLE_OWNER.containsKey(normTitle)) {
                DIRECT_CHAT_INTENTS_BY_TITLE.put(normTitle, snap);
            }
        }
    }

    public static synchronized Intent lookupDirectChatIntent(String peerUid, String title) {
        if (!TextUtils.isEmpty(peerUid)) {
            Intent byUid = DIRECT_CHAT_INTENTS_BY_UID.get(peerUid.trim());
            if (byUid != null) return deepCloneIntent(byUid);
        }
        String normTitle = normalizeTitle(title);
        if (!TextUtils.isEmpty(normTitle) && !AMBIGUOUS_CHAT_TITLES.contains(normTitle)) {
            Intent byTitle = DIRECT_CHAT_INTENTS_BY_TITLE.get(normTitle);
            if (byTitle != null) return deepCloneIntent(byTitle);
        }
        return null;
    }

    public static synchronized void recordPeer(Context hostCtx, int chatType, String peerUid,
                                               String peerUin, String guildId, String title) {
        recordPeerPrimaryDisplay(hostCtx, chatType, peerUid, peerUin, guildId, title, true);
    }

    public static synchronized void recordPeerAliases(Context hostCtx, int chatType, String peerUid,
                                                      String peerUin, String guildId, String... titles) {
        recordPeerMultipleAliases(hostCtx, chatType, peerUid, peerUin, guildId, true, titles);
    }

    public static synchronized void recordPeerAliasesBulk(Context hostCtx, int chatType, String peerUid,
                                                          String peerUin, String guildId, String... titles) {
        recordPeerMultipleAliases(hostCtx, chatType, peerUid, peerUin, guildId, false, titles);
    }

    private static synchronized void recordPeerMultipleAliases(Context hostCtx,
                                                               int chatType,
                                                               String peerUid,
                                                               String peerUin,
                                                               String guildId,
                                                               boolean persistToDisk,
                                                               String... titles) {
        String primary = firstNonEmptyDisplayTitle(titles);
        recordPeerPrimaryDisplay(hostCtx, chatType, peerUid, peerUin, guildId, primary, persistToDisk);
        if (titles == null || titles.length <= 1 || !ReplyProtocol.isCompatibleChatTypeAndUid(chatType, peerUid)) {
            return;
        }
        String cleanUid = peerUid.trim();
        for (String alias : titles) {
            if (TextUtils.isEmpty(alias)) continue;
            String trimmed = alias.trim();
            if (trimmed.isEmpty() || trimmed.equals(primary)) continue;
            String norm = normalizeTitle(trimmed);
            if (TextUtils.isEmpty(norm) || "QQ".equalsIgnoreCase(norm) || "TIM".equalsIgnoreCase(norm)) {
                continue;
            }
            CachedPeer cp = new CachedPeer(chatType, cleanUid, peerUin, guildId, trimmed);
            putTitlePeerBucket(trimmed, cleanUid, cp);
            if (!norm.equals(trimmed)) {
                putTitlePeerBucket(norm, cleanUid, cp);
            }
        }
    }

    private static String firstNonEmptyDisplayTitle(String... titles) {
        if (titles == null) return "";
        for (String t : titles) {
            if (!TextUtils.isEmpty(t) && !TextUtils.isEmpty(t.trim())) {
                return t.trim();
            }
        }
        return "";
    }

    /**
     * Indexes ONLY the actual primary display name (remark when set, otherwise nickname/groupName)
     * in a multi-peer bucket keyed by peerUid so two peers sharing a display title are detected as
     * ambiguous rather than silently overwriting one another.
     */
    private static synchronized void recordPeerPrimaryDisplay(Context hostCtx,
                                                              int chatType,
                                                              String peerUid,
                                                              String peerUin,
                                                              String guildId,
                                                              String primaryDisplayTitle,
                                                              boolean persistToDisk) {
        if (!ReplyProtocol.isCompatibleChatTypeAndUid(chatType, peerUid)) return;
        String cleanUid = peerUid.trim();
        if (!TextUtils.isEmpty(peerUin) && !"0".equals(peerUin)) {
            String cleanUin = peerUin.trim();
            String prevUid = UIN_TO_UID.put(cleanUin, cleanUid);
            // Group/Discuss peerUin == peerUid (numeric group code): never waste disk IO persisting identity mappings!
            if (persistToDisk && !cleanUin.equals(cleanUid)
                    && (!cleanUid.equals(prevUid) || !PERSISTED_UINS.contains(cleanUin))) {
                PERSISTED_UINS.add(cleanUin);
                persistUinMapping(hostCtx, cleanUin, cleanUid, chatType);
            }
        }
        if (TextUtils.isEmpty(primaryDisplayTitle)) return;
        String trimmed = primaryDisplayTitle.trim();
        String norm = normalizeTitle(trimmed);
        if (TextUtils.isEmpty(norm) || "QQ".equalsIgnoreCase(norm) || "TIM".equalsIgnoreCase(norm)) {
            return;
        }
        UID_TO_PRIMARY_TITLE.put(cleanUid, norm);
        CachedPeer cp = new CachedPeer(chatType, cleanUid, peerUin, guildId, trimmed);
        putTitlePeerBucket(trimmed, cleanUid, cp);
        if (!norm.equals(trimmed)) {
            putTitlePeerBucket(norm, cleanUid, cp);
        }
    }

    private static void putTitlePeerBucket(String key, String peerUid, CachedPeer cp) {
        LinkedHashMap<String, CachedPeer> bucket = TITLE_TO_PEERS.get(key);
        if (bucket == null) {
            bucket = new LinkedHashMap<>();
            TITLE_TO_PEERS.put(key, bucket);
        }
        bucket.put(peerUid, cp);
        while (bucket.size() > 8) {
            String oldestKey = bucket.keySet().iterator().next();
            bucket.remove(oldestKey);
        }
    }

    public static synchronized TitleLookupResult lookupUnambiguousByTitle(String title,
                                                                          int expectedChatType,
                                                                          long maxAgeMs) {
        if (TextUtils.isEmpty(title)) {
            return new TitleLookupResult(null, false);
        }
        long now = System.currentTimeMillis();
        Map<String, CachedPeer> candidates = new LinkedHashMap<>();
        String trimmed = title.trim();
        String norm = normalizeTitle(trimmed);

        collectBucketCandidates(TITLE_TO_PEERS.get(trimmed), expectedChatType, now, maxAgeMs, candidates);
        if (!TextUtils.isEmpty(norm) && !norm.equals(trimmed)) {
            collectBucketCandidates(TITLE_TO_PEERS.get(norm), expectedChatType, now, maxAgeMs, candidates);
        }

        if (candidates.isEmpty()) {
            return new TitleLookupResult(null, false);
        }
        if (candidates.size() > 1) {
            return new TitleLookupResult(null, true);
        }
        return new TitleLookupResult(candidates.values().iterator().next(), false);
    }

    private static void collectBucketCandidates(Map<String, CachedPeer> bucket,
                                                int expectedChatType,
                                                long now,
                                                long maxAgeMs,
                                                Map<String, CachedPeer> out) {
        if (bucket == null || bucket.isEmpty()) return;
        for (CachedPeer cp : bucket.values()) {
            if (cp == null || TextUtils.isEmpty(cp.peerUid)) continue;
            if ((now - cp.timestampMs) > maxAgeMs) continue;
            if (!ReplyProtocol.isCompatibleChatTypeAndUid(cp.chatType, cp.peerUid)) continue;
            if (expectedChatType > 0 && cp.chatType != expectedChatType) continue;
            out.put(cp.peerUid, cp);
        }
    }

    public static synchronized String lookupUidByUin(Context hostCtx, String peerUin) {
        if (TextUtils.isEmpty(peerUin) || "0".equals(peerUin)) {
            return null;
        }
        String cleanUin = peerUin.trim();
        String mem = UIN_TO_UID.get(cleanUin);
        if (!TextUtils.isEmpty(mem)) {
            return mem;
        }
        if (hostCtx != null) {
            try {
                SharedPreferences sp = hostCtx.getSharedPreferences(ReplyProtocol.HOST_PEER_CACHE_PREF, Context.MODE_PRIVATE);
                String saved = sp.getString("uin_" + cleanUin, null);
                if (!TextUtils.isEmpty(saved)) {
                    int sep = saved.indexOf('|');
                    String uid = sep >= 0 ? saved.substring(sep + 1) : saved;
                    if (!TextUtils.isEmpty(uid)) {
                        UIN_TO_UID.put(cleanUin, uid);
                        return uid;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    public static synchronized void clearSessionBoundCaches() {
        TITLE_TO_PEERS.clear();
        UID_TO_PRIMARY_TITLE.clear();
        DIRECT_CHAT_INTENTS_BY_UID.clear();
        DIRECT_CHAT_INTENTS_BY_TITLE.clear();
        DIRECT_CHAT_TITLE_OWNER.clear();
        AMBIGUOUS_CHAT_TITLES.clear();
    }

    private static void persistUinMapping(Context hostCtx, String peerUin, String peerUid, int chatType) {
        if (hostCtx == null || TextUtils.isEmpty(peerUin) || peerUin.equals(peerUid)) return;
        try {
            SharedPreferences sp = hostCtx.getSharedPreferences(ReplyProtocol.HOST_PEER_CACHE_PREF, Context.MODE_PRIVATE);
            String desired = chatType + "|" + peerUid;
            if (desired.equals(sp.getString("uin_" + peerUin, null))) {
                return;
            }
            sPersistedWriteOps++;
            if (sPersistedWriteOps > 600) {
                sPersistedWriteOps = 0;
                if (sp.getAll().size() > 600) {
                    sp.edit().clear().apply();
                    PERSISTED_UINS.clear();
                    PERSISTED_UINS.add(peerUin);
                }
            }
            sp.edit().putString("uin_" + peerUin, desired).apply();
        } catch (Throwable ignored) {
        }
    }

    public static void populateHintFromNotificationMeta(Notification n, ReplyProtocol.RouteHint hint) {
        if (n == null || hint == null) return;
        try {
            if (n.extras != null) {
                IdentityHashMap<Object, Boolean> visited = new IdentityHashMap<>();
                populateHintFromBundleRecursive(n.extras, hint, 0, visited);
            }
            if (Build.VERSION.SDK_INT >= 26) {
                String shortcutId = n.getShortcutId();
                if (!TextUtils.isEmpty(shortcutId)) {
                    applyTokenGuess(shortcutId, hint);
                }
            }
            if (!TextUtils.isEmpty(hint.notifTag)) {
                applyTokenGuess(hint.notifTag, hint);
            }
        } catch (Throwable ignored) {
        }
    }

    private static boolean isGroupOrDiscussLocked(ReplyProtocol.RouteHint hint) {
        return hint != null && (hint.chatType == ReplyProtocol.NT_CHAT_GROUP
                || hint.chatType == ReplyProtocol.NT_CHAT_DISCUSS);
    }

    private static void applyTokenGuess(String token, ReplyProtocol.RouteHint hint) {
        if (TextUtils.isEmpty(token) || hint == null) return;
        String t = token.trim();
        if (!isGroupOrDiscussLocked(hint) && TextUtils.isEmpty(hint.peerUid) && isLikelyNtC2cUid(t)) {
            hint.peerUid = t;
            hint.directVerified = true;
            if (hint.chatType == ReplyProtocol.NT_CHAT_UNKNOWN) {
                hint.chatType = ReplyProtocol.NT_CHAT_C2C;
            }
            return;
        }
        if (TextUtils.isEmpty(hint.peerUin) && isLikelyNumericUin(t)) {
            hint.peerUin = t;
            hint.directVerified = true;
            if (isGroupOrDiscussLocked(hint) && TextUtils.isEmpty(hint.peerUid)) {
                hint.peerUid = t;
            }
        }
        if (!isGroupOrDiscussLocked(hint)) {
            int uIdx = t.indexOf("u_");
            if (TextUtils.isEmpty(hint.peerUid) && uIdx >= 0) {
                String sub = t.substring(uIdx);
                int end = sub.length();
                for (int i = 2; i < sub.length(); i++) {
                    char ch = sub.charAt(i);
                    if (!((ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z')
                            || (ch >= '0' && ch <= '9') || ch == '_' || ch == '-')) {
                        end = i;
                        break;
                    }
                }
                String cand = sub.substring(0, end);
                if (isLikelyNtC2cUid(cand)) {
                    hint.peerUid = cand;
                    hint.directVerified = true;
                    if (hint.chatType == ReplyProtocol.NT_CHAT_UNKNOWN) {
                        hint.chatType = ReplyProtocol.NT_CHAT_C2C;
                    }
                }
            }
        }
    }

    public static void populateHintFromClickIntent(Intent clickIntent, ReplyProtocol.RouteHint hint) {
        if (clickIntent == null || hint == null) return;
        IdentityHashMap<Object, Boolean> visited = new IdentityHashMap<>();
        populateHintFromIntentRecursive(clickIntent, hint, 0, visited);
    }

    private static void populateHintFromIntentRecursive(Intent intent,
                                                        ReplyProtocol.RouteHint hint,
                                                        int depth,
                                                        IdentityHashMap<Object, Boolean> visited) {
        if (intent == null || depth > 4 || visited.put(intent, Boolean.TRUE) != null) return;
        try {
            Uri data = intent.getData();
            if (data != null) {
                String chatTypeStr = firstNonEmptyQuery(data, "chat_type", "chatType", "key_chat_type", "uintype");
                if (hint.chatType == ReplyProtocol.NT_CHAT_UNKNOWN && !TextUtils.isEmpty(chatTypeStr)) {
                    if ("group".equalsIgnoreCase(chatTypeStr) || "troop".equalsIgnoreCase(chatTypeStr) || "2".equals(chatTypeStr)) {
                        hint.chatType = ReplyProtocol.NT_CHAT_GROUP;
                    } else if ("c2c".equalsIgnoreCase(chatTypeStr) || "1".equals(chatTypeStr)) {
                        hint.chatType = ReplyProtocol.NT_CHAT_C2C;
                    }
                }
                String groupUin = firstNonEmptyQuery(data, "group_uin", "troop_uin", "groupCode");
                if (isLikelyNumericUin(groupUin)) {
                    hint.chatType = ReplyProtocol.NT_CHAT_GROUP;
                    hint.peerUin = groupUin;
                    hint.peerUid = groupUin;
                    hint.directVerified = true;
                }
                if (!isGroupOrDiscussLocked(hint)) {
                    String uriUid = firstNonEmptyQuery(data, "peerUid", "key_peerId", "uid", "uin");
                    if (isLikelyNtC2cUid(uriUid) && TextUtils.isEmpty(hint.peerUid)) {
                        hint.peerUid = uriUid;
                        hint.directVerified = true;
                        if (hint.chatType == ReplyProtocol.NT_CHAT_UNKNOWN) {
                            hint.chatType = ReplyProtocol.NT_CHAT_C2C;
                        }
                    }
                }
                String uriUin = firstNonEmptyQuery(data, "uin", "peerUin", "key_peerUin");
                if (isLikelyNumericUin(uriUin) && TextUtils.isEmpty(hint.peerUin)) {
                    hint.peerUin = uriUin;
                    hint.directVerified = true;
                }
                if (isGroupOrDiscussLocked(hint) && TextUtils.isEmpty(hint.peerUid) && isLikelyNumericUin(hint.peerUin)) {
                    hint.peerUid = hint.peerUin;
                    hint.directVerified = true;
                }
            }
        } catch (Throwable ignored) {
        }

        try {
            Bundle extras = intent.getExtras();
            if (extras != null) {
                populateHintFromBundleRecursive(extras, hint, depth, visited);
            }
        } catch (Throwable ignored) {
        }
    }

    private static String firstNonEmptyQuery(Uri uri, String... keys) {
        for (String k : keys) {
            try {
                String v = uri.getQueryParameter(k);
                if (!TextUtils.isEmpty(v)) return v.trim();
            } catch (Throwable ignored) {
            }
        }
        return "";
    }

    private static void populateHintFromBundleRecursive(Bundle extras,
                                                        ReplyProtocol.RouteHint hint,
                                                        int depth,
                                                        IdentityHashMap<Object, Boolean> visited) {
        if (extras == null || depth > 4 || visited.put(extras, Boolean.TRUE) != null) return;

        // STEP 1: Resolve chatType & explicit troop/group markers FIRST so group notifications
        // are immediately locked against speaker "u_..." C2C UID hijacking!
        if (hint.chatType == ReplyProtocol.NT_CHAT_UNKNOWN) {
            for (String k : new String[]{"key_chat_type", "chatType", "chat_type", "nt_chat_type"}) {
                if (extras.containsKey(k)) {
                    int v = readIntExtra(extras, k, 0);
                    if (v > 0) {
                        hint.chatType = v;
                        break;
                    }
                }
            }
        }
        if (hint.chatType == ReplyProtocol.NT_CHAT_UNKNOWN) {
            for (String k : new String[]{"uintype", "uin_type", "istroop", "curType"}) {
                if (extras.containsKey(k)) {
                    int legacyType = readIntExtra(extras, k, -1);
                    int mapped = ReplyProtocol.mapLegacyUinTypeToNtChatType(legacyType);
                    if (mapped != ReplyProtocol.NT_CHAT_UNKNOWN) {
                        hint.chatType = mapped;
                        break;
                    }
                }
            }
        }
        for (String gk : new String[]{"troop_uin", "groupUin", "group_uin", "groupCode"}) {
            Object gVal = safeBundleGet(extras, gk);
            if (gVal != null) {
                String gs = String.valueOf(gVal).trim();
                if (isLikelyNumericUin(gs)) {
                    if (hint.chatType == ReplyProtocol.NT_CHAT_UNKNOWN) {
                        hint.chatType = ReplyProtocol.NT_CHAT_GROUP;
                    }
                    if (hint.chatType == ReplyProtocol.NT_CHAT_GROUP) {
                        if (TextUtils.isEmpty(hint.peerUin)) hint.peerUin = gs;
                        if (TextUtils.isEmpty(hint.peerUid)) hint.peerUid = gs;
                        hint.directVerified = true;
                    }
                    break;
                }
            }
        }

        // STEP 2: Explicit peerUid keys (strictly whitelisted; skipped if group-locked and "u_...")
        if (TextUtils.isEmpty(hint.peerUid)) {
            String[] uidKeys = {
                    "key_peerId", "key_peer_id", "peerUid", "peer_uid",
                    "nt_peer_uid", "aio_peer_uid", "target_uid", "uid", "uin"
            };
            for (String k : uidKeys) {
                Object val = safeBundleGet(extras, k);
                if (val instanceof String) {
                    String s = ((String) val).trim();
                    if (isLikelyNtC2cUid(s)) {
                        if (!isGroupOrDiscussLocked(hint)) {
                            hint.peerUid = s;
                            hint.directVerified = true;
                            if (hint.chatType == ReplyProtocol.NT_CHAT_UNKNOWN) {
                                hint.chatType = ReplyProtocol.NT_CHAT_C2C;
                            }
                            break;
                        }
                    } else if (!"uin".equals(k) && !"uid".equals(k)
                            && isLikelyNumericUin(s) && isGroupOrDiscussLocked(hint)) {
                        hint.peerUid = s;
                        hint.directVerified = true;
                        break;
                    }
                }
            }
        }

        // STEP 3: Explicit peerUin keys
        if (TextUtils.isEmpty(hint.peerUin)) {
            String[] uinKeys = {
                    "key_peerUin", "peerUin", "peer_uin",
                    "friend_uin", "session_uin", "uin"
            };
            for (String k : uinKeys) {
                Object val = safeBundleGet(extras, k);
                if (val != null) {
                    String s = String.valueOf(val).trim();
                    if (isLikelyNumericUin(s)) {
                        hint.peerUin = s;
                        hint.directVerified = true;
                        break;
                    }
                }
            }
        }

        if (isGroupOrDiscussLocked(hint) && TextUtils.isEmpty(hint.peerUid) && isLikelyNumericUin(hint.peerUin)) {
            hint.peerUid = hint.peerUin;
            hint.directVerified = true;
        }

        if (TextUtils.isEmpty(hint.title)) {
            for (String nameKey : new String[]{"key_chat_name", "uinname"}) {
                Object nameObj = safeBundleGet(extras, nameKey);
                if (nameObj instanceof String && !TextUtils.isEmpty((String) nameObj)) {
                    hint.title = ((String) nameObj).trim();
                    break;
                }
            }
        }

        // STEP 4: Controlled scan of nested Bundles, Intents, and QQ session objects (AIOParam / AIOContact / SessionInfo),
        // skipping non-peer keys (self/sender/from/login/current/member/at/owner)!
        if (depth <= 3) {
            try {
                for (String key : extras.keySet()) {
                    if (key == null || key.startsWith("com.nacht.zero.") || isNonPeerKeyName(key)) {
                        continue;
                    }
                    Object child = safeBundleGet(extras, key);
                    if (child == null) continue;

                    if (child instanceof String) {
                        if (key.startsWith("android.text") || key.startsWith("android.title")
                                || key.startsWith("android.bigText") || key.startsWith("android.subText")
                                || key.startsWith("android.messages")) {
                            continue;
                        }
                        String str = ((String) child).trim();
                        String lowerKey = key.toLowerCase();
                        boolean peerNamedKey = lowerKey.contains("peer") || lowerKey.contains("target") || lowerKey.contains("friend");
                        if (peerNamedKey && !isGroupOrDiscussLocked(hint)
                                && TextUtils.isEmpty(hint.peerUid) && isLikelyNtC2cUid(str)) {
                            hint.peerUid = str;
                            hint.directVerified = true;
                            if (hint.chatType == ReplyProtocol.NT_CHAT_UNKNOWN) {
                                hint.chatType = ReplyProtocol.NT_CHAT_C2C;
                            }
                        } else if (str.length() < 4096 && (str.startsWith("intent:")
                                || str.startsWith("mqqapi://")
                                || str.contains("#Intent;"))) {
                            try {
                                int parseFlag = (str.startsWith("intent:") || str.contains("#Intent;"))
                                        ? Intent.URI_INTENT_SCHEME : 0;
                                Intent parsedUriIntent = Intent.parseUri(str, parseFlag);
                                if (parsedUriIntent != null) {
                                    populateHintFromIntentRecursive(parsedUriIntent, hint, depth + 1, visited);
                                }
                            } catch (Throwable ignored) {
                            }
                        }
                    } else if (child instanceof Bundle) {
                        populateHintFromBundleRecursive((Bundle) child, hint, depth + 1, visited);
                    } else if (child instanceof Intent) {
                        populateHintFromIntentRecursive((Intent) child, hint, depth + 1, visited);
                    } else if (child instanceof Parcelable[]) {
                        for (Parcelable p : (Parcelable[]) child) {
                            if (p instanceof Intent) {
                                populateHintFromIntentRecursive((Intent) p, hint, depth + 1, visited);
                            } else if (p instanceof Bundle) {
                                populateHintFromBundleRecursive((Bundle) p, hint, depth + 1, visited);
                            } else if (p != null) {
                                inspectQqSessionObjectRecursive(p, hint, depth + 1, visited);
                            }
                        }
                    } else {
                        String clsName = child.getClass().getName();
                        if (clsName.startsWith("com.tencent.") || clsName.startsWith("mqq.")) {
                            inspectQqSessionObjectRecursive(child, hint, depth + 1, visited);
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private static void inspectQqSessionObjectRecursive(Object obj,
                                                        ReplyProtocol.RouteHint hint,
                                                        int depth,
                                                        IdentityHashMap<Object, Boolean> visited) {
        if (obj == null || depth > 4 || visited.put(obj, Boolean.TRUE) != null) return;
        Class<?> cls = obj.getClass();
        String clsName = cls.getName();
        boolean isContactLike = clsName.contains("AIOContact") || clsName.endsWith(".Contact");
        boolean isLegacySession = clsName.contains("SessionInfo");
        boolean isAioContainer = isContactLike || isLegacySession
                || clsName.contains("AIOParam") || clsName.contains("AIOSession");
        if (!isAioContainer) {
            return;
        }

        // First pass on this object: extract chatType / curType so group lock is active before reading UIDs!
        Class<?> typeCur = cls;
        while (typeCur != null && typeCur != Object.class) {
            try {
                for (Field f : typeCur.getDeclaredFields()) {
                    if (Modifier.isStatic(f.getModifiers())) continue;
                    String fn = f.getName();
                    if (isNonPeerKeyName(fn)) continue;
                    if (!fn.toLowerCase().contains("type")) continue;
                    f.setAccessible(true);
                    Object val = f.get(obj);
                    if (val instanceof Integer || val instanceof Long) {
                        int num = ((Number) val).intValue();
                        if (isContactLike && (num == 1 || num == 2 || num == 3 || num == 100)
                                && hint.chatType == ReplyProtocol.NT_CHAT_UNKNOWN) {
                            hint.chatType = num;
                        } else if (isLegacySession && hint.chatType == ReplyProtocol.NT_CHAT_UNKNOWN) {
                            int mapped = ReplyProtocol.mapLegacyUinTypeToNtChatType(num);
                            if (mapped != ReplyProtocol.NT_CHAT_UNKNOWN) {
                                hint.chatType = mapped;
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
            typeCur = typeCur.getSuperclass();
        }

        // Second pass: extract peerUid / peerUin from verified contact/session fields
        Class<?> cur = cls;
        while (cur != null && cur != Object.class) {
            Field[] fields;
            try {
                fields = cur.getDeclaredFields();
            } catch (Throwable t) {
                break;
            }
            for (Field f : fields) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                String fName = f.getName();
                if (isNonPeerKeyName(fName)) continue;
                try {
                    f.setAccessible(true);
                    Object val = f.get(obj);
                    if (val == null) continue;

                    if (val instanceof String) {
                        String s = ((String) val).trim();
                        if (s.isEmpty() || "0".equals(s) || "null".equalsIgnoreCase(s)) continue;
                        if (isContactLike) {
                            if (!isGroupOrDiscussLocked(hint) && isLikelyNtC2cUid(s) && TextUtils.isEmpty(hint.peerUid)) {
                                hint.peerUid = s;
                                hint.directVerified = true;
                                if (hint.chatType == ReplyProtocol.NT_CHAT_UNKNOWN) {
                                    hint.chatType = ReplyProtocol.NT_CHAT_C2C;
                                }
                            } else if (isLikelyNumericUin(s)) {
                                if (TextUtils.isEmpty(hint.peerUin)) hint.peerUin = s;
                                if (isGroupOrDiscussLocked(hint) && TextUtils.isEmpty(hint.peerUid)) {
                                    hint.peerUid = s;
                                }
                                hint.directVerified = true;
                            }
                        } else if (isLegacySession && isLikelyNumericUin(s)) {
                            String lowerFn = fName.toLowerCase();
                            if (lowerFn.contains("troop") && isGroupOrDiscussLocked(hint)) {
                                hint.peerUin = s;
                                hint.peerUid = s;
                                hint.directVerified = true;
                            } else if (TextUtils.isEmpty(hint.peerUin)) {
                                hint.peerUin = s;
                                hint.directVerified = true;
                            }
                        }
                    } else if (val instanceof Bundle) {
                        populateHintFromBundleRecursive((Bundle) val, hint, depth + 1, visited);
                    } else if (val instanceof Intent) {
                        populateHintFromIntentRecursive((Intent) val, hint, depth + 1, visited);
                    } else {
                        String childCls = val.getClass().getName();
                        if (childCls.startsWith("com.tencent.") || childCls.startsWith("mqq.")) {
                            inspectQqSessionObjectRecursive(val, hint, depth + 1, visited);
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
            cur = cur.getSuperclass();
        }

        if (isGroupOrDiscussLocked(hint) && TextUtils.isEmpty(hint.peerUid) && isLikelyNumericUin(hint.peerUin)) {
            hint.peerUid = hint.peerUin;
            hint.directVerified = true;
        }
    }

    private static Object safeBundleGet(Bundle b, String key) {
        try {
            return b.get(key);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static int readIntExtra(Bundle b, String key, int defVal) {
        Object v = safeBundleGet(b, key);
        if (v instanceof Integer) return (Integer) v;
        if (v instanceof Number) return ((Number) v).intValue();
        if (v instanceof String) {
            try {
                return Integer.parseInt(((String) v).trim());
            } catch (NumberFormatException ignored) {
            }
        }
        return defVal;
    }
}
