package com.game.chat.store;

import com.game.api.proto.SessionContext;
import com.game.chat.ChatProperties;
import com.game.common.deadline.Deadline;
import com.game.common.text.GoSpaces;
import com.game.discovery.sql.AuthorityJdbc;
import com.game.player.store.state.PlayerState;
import com.game.proto.chat.ChatChannelType;
import com.game.proto.chat.ChatMessage;
import com.game.proto.chat.PublishSystemWorldNoticeRequest;
import com.game.proto.chat.ReportChatRequest;
import com.game.proto.chat.SendChatRequest;
import com.game.table.ChatErrorTip;
import com.game.table.CommonErrorTip;
import com.google.protobuf.InvalidProtocolBufferException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 聊天的 SQL 权威：提交即授权与历史真相。原件保留 {@value ChatProperties#ORIGINAL_RETENTION_DAYS} 天，到期由库自己删除
 * （{@code db/chat-authority.sql} 的 TTL 属性），不经过应用；保留期内同号收据不受 Redis 或角色换主影响。
 *
 * <p>一行原件里有两份正文：{@code request_payload} 是规范化后的原请求（去首尾空白、没有打码），收据摘要、反刷屏与平台补审都用它；
 * {@code message_payload} 是显示用的消息（打码后）。世界频道按发送者分成 {@value ChatProperties#WORLD_STREAM_SHARDS} 段流键。
 */
public final class JdbcChatStore {

    private static final Logger log = LoggerFactory.getLogger(JdbcChatStore.class);

    private static final ChatChannelType WORLD = ChatChannelType.CHAT_CHANNEL_TYPE_WORLD;
    private static final ChatChannelType PRIVATE = ChatChannelType.CHAT_CHANNEL_TYPE_PRIVATE;
    private static final int ACCEPTED = 1;
    private static final int RATE_TIP = CommonErrorTip.common_error.kRateLimitExceeded_VALUE;
    private static final int DUPLICATE_SPAM_TIP = ChatErrorTip.chat_error.kChatDuplicateSpam_VALUE;
    private static final int PRIVATE_TARGET_LIMIT_TIP = ChatErrorTip.chat_error.kChatPrivateTargetLimit_VALUE;
    private static final int MESSAGE_NOT_FOUND_TIP = ChatErrorTip.chat_error.kChatMessageNotFound_VALUE;

    private static final int MAX_REPEAT_SCAN_ROWS = 64;
    private static final int MIN_SPAM_LENGTH = 4;
    /** 「好几个号发同一段内容」从这个长度起算：短句一分钟里几个人说得一样是常态，群发的广告短不了。 */
    private static final int CROSS_SENDER_MIN_LENGTH = 10;
    private static final int MAX_RETRACT_REASON_BYTES = 128;
    private static final int MAX_REPORT_DETAIL_BYTES = 200;

    /** 副本刚起来时不知道补审做到哪了，从这么久以前找起。 */
    private static final long RECHECK_LOOKBACK_MS = TimeUnit.HOURS.toMillis(24);
    /** 待办的时刻取在发送事务里、提交晚一点：最近这么久的每一轮都重看。 */
    private static final long RECHECK_LATE_COMMIT_MS = 60_000;
    private static final int RECHECK_PAGE_ROWS = 256;
    private static final int RECHECK_MAX_PAGES = 40;
    /** 一次认领的租期：盖住一次平台调用（4 秒）加一次撤回（3 秒）；平台不可用时也是重试间隔。 */
    public static final long PLATFORM_RECHECK_LEASE_MS = 20_000L;
    /** 一条待补审最多送几次平台。 */
    public static final int PLATFORM_RECHECK_MAX_ATTEMPTS = 3;
    /** 补审的每一步、世界快照的每次重读各自的时限：不属于某一个玩家请求，不用请求的预算。 */
    private static final long INTERNAL_STEP_TIMEOUT_MS = 3_000;

    private static final int PROFILE_CACHE_MAX_ENTRIES = 1 << 16;
    private static final long PROFILE_CACHE_NANOS = TimeUnit.SECONDS.toNanos(30);
    /** 排面三件套的槽位号（game-scene AppearanceSystem 的同一组）：3 聊天气泡、4 分享卡底纹。 */
    private static final int SHOWCASE_SLOT_CHAT_BUBBLE = 3;
    private static final int SHOWCASE_SLOT_SHARE_CARD = 4;

    private static final byte[][] WORLD_STREAMS = new byte[ChatProperties.WORLD_STREAM_SHARDS][];

    static {
        for (int shard = 0; shard < WORLD_STREAMS.length; shard++) {
            WORLD_STREAMS[shard] = utf8("world-v3:" + shard);
        }
    }

    private static final String INTO_ORIGINALS = " INTO chat_send_authority(player_id,request_id,owner_account,owner_revision,request_digest,"
            + "request_payload,message_payload,stream_key,state,accepted_ms,result_tip,accepted_at) VALUES(?,?,?,?,?,?,?,?,1,?,0,?)";
    /** 等级、建号时刻与外观都在同一个库里；没有账号行或没有存档行时后两列为空。 */
    private static final String PROFILE_SQL = "SELECT p.level,a.created_at,s.data FROM player p LEFT JOIN account a ON a.account=p.account "
            + "LEFT JOIN player_state s ON s.player_id=p.player_id WHERE p.player_id=?";

    private final DataSource source;
    private final ChatRoleAuthority authority;
    private final ChatPolicy policy;
    private final int rate;
    /** 一次拉取与一份世界快照最多几条。 */
    private final int maxPullRows;
    private final long historyTtlMs;
    private final int worldChannelCooldownMs;
    private final int worldMinLevel;
    private final int duplicateSpamWindowMs;
    private final int duplicateSpamMaxSenders;
    private final int duplicateSpamMaxPerSender;
    private final int newAccountAgeHours;
    private final int newAccountDailyPrivateLimit;
    private final long worldHistoryCacheNanos;
    private final LongSupplier nanoClock;
    private final Map<Long, CachedProfile> profileCache = new HashMap<>();
    private final Object worldCacheLock = new Object();
    private WorldSnapshot worldSnapshot;
    private long worldCacheEpoch;
    private CompletableFuture<WorldSnapshot> worldRefreshInFlight;
    /** 补审从这个时刻找起，之前的都已有结局；只由补审线程读写，0 = 刚起来。 */
    private long recheckScanFromMs;

    /**
     * 发言人的档案：世界频道最低等级、新号私聊人数限制与聊天外观用。
     *
     * @param accountCreatedMs 建号时刻；0 = 没有账号行，按新号算
     * @param bubbleSkinId     佩戴中的聊天气泡，0 = 缺省
     * @param shareCardSkinId  佩戴中的分享卡底纹，0 = 缺省
     */
    public record PlayerProfile(int level, long accountCreatedMs, int bubbleSkinId, int shareCardSkinId) {
    }

    public record Sent(int tip, boolean duplicate) {
    }

    /** @param message 只在首次落库时给出显示原件，重放与被拒都为 null */
    public record SendOutcome(Sent sent, boolean cooldown, ChatMessage message) {
    }

    /** @param retracted true = 本次首次写入撤回记录，可以向在线玩家广播 */
    public record RetractResult(boolean retracted, int tip) {
    }

    /** 世界频道平台补审的结局，存在 {@code chat_platform_recheck_done.outcome}。 */
    public enum RecheckOutcome {
        PASSED(1),
        RETRACTED(2),
        GAVE_UP(3);

        private final int code;

        RecheckOutcome(int code) {
            this.code = code;
        }

        public int code() {
            return code;
        }
    }

    /**
     * 认领到的一条补审。
     *
     * @param exhausted 送满次数平台仍不可用；{@code missing} 原件不在或解不开：两种都该记放弃
     */
    public record PlatformRecheckTask(long senderPlayerId, long acceptedMs, int attempt, String content,
                                      boolean alreadyRetracted, boolean exhausted, boolean missing) {
    }

    /**
     * 一轮认领的结果。
     *
     * @param lagMs   最老一条还没有结局的待办等了多久，0 = 没有
     * @param failure 非 null = 中途出错：已经认领到的仍要做，这时 {@code lagMs} 没有意义
     */
    public record RecheckBatch(List<PlatformRecheckTask> tasks, long lagMs, Exception failure) {
    }

    private record MessageKey(long senderPlayerId, long acceptedMs) {
    }

    private record RecheckPage(List<MessageKey> keys, Set<MessageKey> finished, Set<MessageKey> leased) {
    }

    private record HistoryRow(long senderPlayerId, byte[] requestId, byte[] message, long acceptedMs) {
    }

    /** 撤回已经滤掉的最近一窗，新在前；{@code dbNowMs} 是读它时的数据库时刻。 */
    private record WorldSnapshot(List<HistoryRow> rows, long dbNowMs, long takenNanos) {
    }

    private record CachedProfile(PlayerProfile profile, long loadedNanos) {
    }

    private record Receipt(byte[] account, long revision, byte[] digest, byte[] request, byte[] message, byte[] stream,
                           int state, long acceptedMs, int tip) {
    }

    public JdbcChatStore(DataSource source, ChatRoleAuthority authority, ChatProperties rules) {
        this(source, authority, rules, System::nanoTime);
    }

    /** @param nanoClock 单调时钟（测试注入）：世界快照与档案缓存按它过期 */
    public JdbcChatStore(DataSource source, ChatRoleAuthority authority, ChatProperties rules, LongSupplier nanoClock) {
        this.source = source;
        this.authority = authority;
        this.nanoClock = nanoClock;
        policy = new ChatPolicy(rules);
        rate = rules.rateLimitPerSecond();
        maxPullRows = Math.min(rules.historyMaxLimit(), Math.min(rules.historyMaxEntries(), ChatProperties.MAX_PULL_MESSAGES));
        historyTtlMs = Math.multiplyExact(rules.historyTtl().toSeconds(), 1000);
        worldChannelCooldownMs = rules.worldChannelCooldownMs();
        worldMinLevel = rules.worldMinLevel();
        duplicateSpamWindowMs = rules.duplicateSpamWindowMs();
        duplicateSpamMaxSenders = rules.duplicateSpamMaxSenders();
        duplicateSpamMaxPerSender = rules.duplicateSpamMaxPerSender();
        newAccountAgeHours = rules.newAccountAgeHours();
        newAccountDailyPrivateLimit = rules.newAccountDailyPrivateLimit();
        worldHistoryCacheNanos = TimeUnit.MILLISECONDS.toNanos(rules.worldHistoryCacheMs());
    }

    public void initializePolicy() throws SQLException {
        policy.initialize(source);
    }

    // ================================================================ 发言

    /**
     * 读发言人的档案，按角色缓存 30 秒。没有要看档案的规则、或角色行不存在时给 null（后者由发送事务的会话核对拒绝）；读不到就失败，
     * 不当成「没有限制」。
     *
     * @param peer 私聊对象；0 = 世界频道
     */
    public CompletableFuture<PlayerProfile> loadProfile(long player, long peer, Deadline deadline) {
        boolean needed = peer == 0 ? worldMinLevel > 0 : newAccountAgeHours > 0 && newAccountDailyPrivateLimit > 0;
        if (!needed) {
            return CompletableFuture.completedFuture(null);
        }
        long started = nanoClock.getAsLong();
        synchronized (profileCache) {
            CachedProfile cached = profileCache.get(player);
            if (cached != null && started - cached.loadedNanos() < PROFILE_CACHE_NANOS) {
                return CompletableFuture.completedFuture(cached.profile());
            }
        }
        return authority.<PlayerProfile>executeInternal(deadline,
                        tx -> tx.one(PROFILE_SQL, row -> profile(player, row), AuthorityJdbc.u64(player)))
                .thenApply(loaded -> {
                    if (loaded != null) {
                        synchronized (profileCache) {
                            // shortcut: 满了整张清空、不逐条淘汰，要改就等单副本 30 秒内的不同发言人超过 65536
                            if (!profileCache.containsKey(player) && profileCache.size() >= PROFILE_CACHE_MAX_ENTRIES) {
                                profileCache.clear();
                            }
                            profileCache.put(player, new CachedProfile(loaded, started));
                        }
                    }
                    return loaded;
                });
    }

    private static PlayerProfile profile(long player, ResultSet row) throws SQLException {
        int level = row.getInt(1);
        long createdMs = row.getLong(2);
        byte[] data = row.getBytes(3);
        int bubble = 0;
        int shareCard = 0;
        if (data != null) {
            try {
                var appearance = PlayerState.parseFrom(data).getAppearance();
                if (!appearance.getShowcaseCosmeticOwnedBits().isEmpty()) {
                    bubble = appearance.getEquippedShowcaseCosmeticsOrDefault(SHOWCASE_SLOT_CHAT_BUBBLE, 0);
                    shareCard = appearance.getEquippedShowcaseCosmeticsOrDefault(SHOWCASE_SLOT_SHARE_CARD, 0);
                }
            } catch (InvalidProtocolBufferException corrupt) {
                // 只影响气泡与卡面，不因此禁言
                log.error("[chat] Player state cannot be parsed, sending without cosmetics, player={}", Long.toUnsignedString(player));
            }
        }
        return new PlayerProfile(level, createdMs, bubble, shareCard);
    }

    /**
     * 一个事务里依次：同号收据重放、每秒条数、世界冷却与反刷屏（世界）或新号私聊人数（私聊）、落库、登记平台补审。
     *
     * @param request         规范化后的原请求（正文去首尾空白、没有打码）；收据与摘要按它算
     * @param displayContent  打码后的显示正文
     * @param preRejectTip    事务之前就定下的拒绝；非 0 时同号的成功收据仍然先重放
     * @param pendingPlatform 世界消息还要平台补审：待办与消息同一个事务，进程随后崩溃也不丢
     */
    public CompletableFuture<SendOutcome> send(SessionContext original, SendChatRequest request, String displayContent,
                                               int preRejectTip, boolean pendingPlatform, PlayerProfile profile, Deadline deadline) {
        if (original == null) {
            return CompletableFuture.failedFuture(new SecurityException("chat send carries no session"));
        }
        long player = original.getPlayerId();
        ChatMessage said = request.getMessage();
        if (said.getSenderPlayerId() != player || said.getSendTimeMs() != 0 || utf8(request.getRequestId()).length > 64) {
            return CompletableFuture.failedFuture(new SecurityException("chat send request is not normalized"));
        }
        long peer = said.getTargetPlayerId();
        boolean world = said.getChannel() == WORLD;
        if (world ? peer != 0 : said.getChannel() != PRIVATE || peer == 0 || peer == player) {
            return CompletableFuture.failedFuture(new SecurityException("chat send channel or target is invalid"));
        }
        if (preRejectTip != 0 && request.getRequestId().isEmpty()) {
            return CompletableFuture.completedFuture(rejected(preRejectTip, false));
        }
        byte[] key = utf8(request.getRequestId().isEmpty() ? "auto_" + UUID.randomUUID() : request.getRequestId());
        byte[] payload = request.toByteArray();
        byte[] digest = digest(payload);
        byte[] stream = stream(player, peer);
        return authority.execute(original, deadline, tx -> {
            policy.require(tx);
            Receipt old = tx.one("SELECT owner_account,owner_revision,request_digest,request_payload,message_payload,stream_key,state,accepted_ms,"
                    + "result_tip FROM chat_send_authority WHERE player_id=? AND request_id=?", JdbcChatStore::receipt, AuthorityJdbc.u64(player), key);
            if (old != null) {
                requireReplay(old, original, said, digest, payload, stream);
                return new SendOutcome(new Sent(0, true), false, null);
            }
            if (preRejectTip != 0) {
                return rejected(preRejectTip, false);
            }
            long now = now(tx);
            long bucket = now - now % 1000;
            // 被拒的不留收据：下个窗口同号可以再发
            if (tx.count("SELECT COUNT(*) FROM chat_send_authority WHERE player_id=? AND state=1 AND accepted_ms>=? AND accepted_ms<?",
                    AuthorityJdbc.u64(player), bucket, bucket + 1000) >= rate) {
                return rejected(RATE_TIP, false);
            }
            if (world && worldChannelCooldownMs > 0 && tx.one(
                    "SELECT 1 FROM chat_send_authority WHERE player_id=? AND state=1 AND accepted_ms>? AND stream_key=? LIMIT 1",
                    row -> row.getInt(1), AuthorityJdbc.u64(player), Math.max(0, now - worldChannelCooldownMs), stream) != null) {
                return rejected(RATE_TIP, true);
            }
            int tip = world ? checkAndRecordRepeatSpam(tx, player, now, said.getContent())
                    : checkAndRecordPrivateTarget(tx, player, peer, now, profile);
            if (tip != 0) {
                return rejected(tip, false);
            }
            ChatMessage.Builder message = said.toBuilder().setContent(displayContent).setSendTimeMs(now);
            if (profile != null) {
                message.setBubbleSkinId(profile.bubbleSkinId()).setShareCardSkinId(profile.shareCardSkinId());
            }
            ChatMessage stored = message.build();
            tx.update("INSERT" + INTO_ORIGINALS, AuthorityJdbc.u64(player), key, utf8(original.getAccount()), original.getOwnerRevision(),
                    digest, payload, stored.toByteArray(), stream, now, acceptedAt(now));
            if (world && pendingPlatform) {
                tx.update("INSERT IGNORE INTO chat_platform_recheck(sender_player_id,accepted_ms,accepted_at) VALUES(?,?,?)",
                        AuthorityJdbc.u64(player), now, acceptedAt(now));
            }
            return new SendOutcome(new Sent(0, false), false, stored);
        }).whenComplete((outcome, error) -> {
            if (error == null && world && outcome.message() != null) {
                invalidateWorldSnapshot();
            }
        });
    }

    private static SendOutcome rejected(int tip, boolean cooldown) {
        return new SendOutcome(new Sent(tip, false), cooldown, null);
    }

    private static Receipt receipt(ResultSet row) throws SQLException {
        return new Receipt(row.getBytes(1), AuthorityJdbc.u64(row, 2), row.getBytes(3), row.getBytes(4), row.getBytes(5), row.getBytes(6),
                row.getInt(7), row.getLong(8), row.getInt(9));
    }

    /** 收据只返回原来的决定：不补发、不改正文，也不因为词库或限速后来变了而改判。 */
    private static void requireReplay(Receipt old, SessionContext original, ChatMessage said, byte[] digest, byte[] payload, byte[] stream)
            throws SQLException {
        if (!Arrays.equals(old.account(), utf8(original.getAccount())) || old.revision() != original.getOwnerRevision()) {
            throw new SecurityException("chat receipt belongs to another account or owner revision");
        }
        if (!Arrays.equals(old.digest(), digest) || !Arrays.equals(old.request(), payload)) {
            throw new IllegalArgumentException("chat request id was already used for a different request");
        }
        ChatMessage shown = message(old.message());
        if (old.state() != ACCEPTED || old.tip() != 0 || old.acceptedMs() <= 0 || !Arrays.equals(old.stream(), stream)
                || shown == null || shown.getContent().isEmpty() || shown.getSendTimeMs() != old.acceptedMs()
                || shown.getSenderPlayerId() != said.getSenderPlayerId() || shown.getTargetPlayerId() != said.getTargetPlayerId()
                || shown.getChannel() != said.getChannel()) {
            throw new SQLException("chat receipt does not match its original message");
        }
    }

    /** 新号每日私聊不同对象的上限；没有档案（规则关着）不限。 */
    private int checkAndRecordPrivateTarget(AuthorityJdbc.Session tx, long player, long peer, long now, PlayerProfile profile)
            throws SQLException {
        if (newAccountAgeHours <= 0 || newAccountDailyPrivateLimit <= 0 || profile == null) {
            return 0;
        }
        if (profile.accountCreatedMs() > 0 && now - profile.accountCreatedMs() >= TimeUnit.HOURS.toMillis(newAccountAgeHours)) {
            return 0;
        }
        int day = utcDayYmd(now);
        if (tx.one("SELECT 1 FROM chat_private_daily_target WHERE sender_player_id=? AND day_ymd=? AND target_player_id=? LIMIT 1",
                row -> row.getInt(1), AuthorityJdbc.u64(player), day, AuthorityJdbc.u64(peer)) != null) {
            return 0;
        }
        if (tx.count("SELECT COUNT(*) FROM chat_private_daily_target WHERE sender_player_id=? AND day_ymd=?",
                AuthorityJdbc.u64(player), day) >= newAccountDailyPrivateLimit) {
            return PRIVATE_TARGET_LIMIT_TIP;
        }
        tx.update("INSERT IGNORE INTO chat_private_daily_target(sender_player_id,day_ymd,target_player_id,accepted_at) VALUES(?,?,?,?)",
                AuthorityJdbc.u64(player), day, AuthorityJdbc.u64(peer), acceptedAt(now));
        return 0;
    }

    /** 世界频道同一段内容（归一化之后）在窗口里被同一个人或好几个人重复发。 */
    private int checkAndRecordRepeatSpam(AuthorityJdbc.Session tx, long player, long now, String content) throws SQLException {
        if (duplicateSpamWindowMs <= 0 || (duplicateSpamMaxSenders <= 0 && duplicateSpamMaxPerSender <= 0)) {
            return 0;
        }
        String text = normalizeForSpam(content);
        int length = text.codePointCount(0, text.length());
        if (length < MIN_SPAM_LENGTH) {
            return 0;
        }
        byte[] hash = digest(utf8(text));
        int self = 0;
        Set<Long> others = new HashSet<>();
        for (long sender : tx.list("SELECT sender_player_id FROM chat_repeat_event WHERE content_hash=? AND accepted_ms>=? LIMIT ?",
                row -> AuthorityJdbc.u64(row, 1), hash, Math.max(0, now - duplicateSpamWindowMs), MAX_REPEAT_SCAN_ROWS)) {
            if (sender == player) {
                self++;
            } else {
                others.add(sender);
            }
        }
        if ((duplicateSpamMaxSenders > 0 && length >= CROSS_SENDER_MIN_LENGTH && others.size() >= duplicateSpamMaxSenders)
                || (duplicateSpamMaxPerSender > 0 && self >= duplicateSpamMaxPerSender)) {
            return DUPLICATE_SPAM_TIP;
        }
        tx.update("INSERT IGNORE INTO chat_repeat_event(content_hash,accepted_ms,sender_player_id,accepted_at) VALUES(?,?,?,?)",
                hash, now, AuthorityJdbc.u64(player), acceptedAt(now));
        return 0;
    }

    /** 全角字母数字折成半角小写，去掉空白、标点、符号与控制字符：换个标点或大小写再发仍算同一段。 */
    static String normalizeForSpam(String content) {
        StringBuilder kept = new StringBuilder(content.length());
        content.codePoints().forEach(raw -> {
            int c = raw >= 'Ａ' && raw <= 'Ｚ' || raw >= 'ａ' && raw <= 'ｚ' || raw >= '０' && raw <= '９' ? raw - 'Ａ' + 'A' : raw;
            if (c >= 'A' && c <= 'Z') {
                c += 'a' - 'A';
            }
            if (!GoSpaces.isSpace(c) && !isPunctuationSymbolOrControl(c)) {
                kept.appendCodePoint(c);
            }
        });
        return kept.toString();
    }

    private static boolean isPunctuationSymbolOrControl(int c) {
        return switch (Character.getType(c)) {
            case Character.DASH_PUNCTUATION, Character.START_PUNCTUATION, Character.END_PUNCTUATION, Character.CONNECTOR_PUNCTUATION,
                 Character.OTHER_PUNCTUATION, Character.INITIAL_QUOTE_PUNCTUATION, Character.FINAL_QUOTE_PUNCTUATION,
                 Character.MATH_SYMBOL, Character.CURRENCY_SYMBOL, Character.MODIFIER_SYMBOL, Character.OTHER_SYMBOL,
                 Character.CONTROL -> true;
            default -> false;
        };
    }

    // ================================================================ 撤回、举报、系统播报

    /** 追加写入世界频道的撤回记录（原件不改）；调用方是服务端内部，没有玩家会话。 */
    public CompletableFuture<RetractResult> retractWorld(long senderPlayerId, long acceptedMs, String reason, Deadline deadline) {
        byte[] reasonBytes = utf8(GoSpaces.trim(reason));
        if (senderPlayerId == 0 || acceptedMs <= 0 || reasonBytes.length > MAX_RETRACT_REASON_BYTES) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("world chat retraction parameters are invalid"));
        }
        return authority.executeInternal(deadline, tx -> {
            policy.require(tx);
            if (!acceptedExists(tx, senderPlayerId, acceptedMs, stream(senderPlayerId, 0))) {
                return new RetractResult(false, MESSAGE_NOT_FOUND_TIP);
            }
            return new RetractResult(tx.update(
                    "INSERT IGNORE INTO chat_world_retraction(sender_player_id,accepted_ms,retracted_ms,reason,accepted_at) VALUES(?,?,?,?,?)",
                    AuthorityJdbc.u64(senderPlayerId), acceptedMs, now(tx), reasonBytes, acceptedAt(acceptedMs)) > 0, 0);
        }).whenComplete((result, error) -> {
            // 不是首次也作废：别的副本撤的，本副本的快照里可能还有
            if (error == null && result.tip() == 0) {
                invalidateWorldSnapshot();
            }
        });
    }

    /** 核对被举报的消息存在且举报人看得见，再追加写入举报记录；返回 0 或「消息不存在」的提示码。 */
    public CompletableFuture<Integer> reportMessage(SessionContext original, ReportChatRequest request, Deadline deadline) {
        if (original == null) {
            return CompletableFuture.failedFuture(new SecurityException("chat report carries no session"));
        }
        long reporter = original.getPlayerId();
        long target = request.getTargetSenderPlayerId();
        long sentMs = request.getSendTimeMs();
        boolean world = request.getChannel() == WORLD;
        if (target == 0 || sentMs <= 0 || request.getReason() < 1 || request.getReason() > 4
                || utf8(request.getDetail()).length > MAX_REPORT_DETAIL_BYTES
                || (!world && (request.getChannel() != PRIVATE || reporter == target))) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("chat report parameters are invalid"));
        }
        return authority.execute(original, deadline, tx -> {
            policy.require(tx);
            if (!acceptedExists(tx, target, sentMs, world ? stream(target, 0) : stream(reporter, target))) {
                return MESSAGE_NOT_FOUND_TIP;
            }
            long now = now(tx);
            tx.update("INSERT IGNORE INTO chat_report(reporter_player_id,channel,target_sender_player_id,send_time_ms,reason,detail,reported_ms,"
                            + "accepted_at) VALUES(?,?,?,?,?,?,?,?)", AuthorityJdbc.u64(reporter), request.getChannelValue(), AuthorityJdbc.u64(target),
                    sentMs, request.getReason(), utf8(GoSpaces.trim(request.getDetail())), now, acceptedAt(now));
            return 0;
        });
    }

    private static boolean acceptedExists(AuthorityJdbc.Session tx, long sender, long acceptedMs, byte[] stream) throws SQLException {
        return tx.one("SELECT 1 FROM chat_send_authority WHERE player_id=? AND state=1 AND accepted_ms=? AND stream_key=? LIMIT 1",
                row -> row.getInt(1), AuthorityJdbc.u64(sender), acceptedMs, stream) != null;
    }

    /**
     * 系统播报写进世界频道历史：发言人 0，请求号就是播报号，所以同一播报号只落一条，重启或换副本也一样。
     *
     * @return 首次落库的消息；已经播过为空
     */
    public CompletableFuture<Optional<ChatMessage>> publishSystemNotice(PublishSystemWorldNoticeRequest request, String content,
                                                                        Deadline deadline) {
        byte[] payload = request.toByteArray();
        byte[] key = utf8(GoSpaces.trim(request.getNoticeId()));
        return authority.<Optional<ChatMessage>>executeInternal(deadline, tx -> {
            policy.require(tx);
            long now = now(tx);
            ChatMessage message = ChatMessage.newBuilder().setChannel(WORLD).setContent(content).setSendTimeMs(now).build();
            int inserted = tx.update("INSERT IGNORE" + INTO_ORIGINALS, AuthorityJdbc.u64(0), key, utf8("system"), 0L, digest(payload), payload,
                    message.toByteArray(), stream(0, 0), now, acceptedAt(now));
            return inserted > 0 ? Optional.of(message) : Optional.empty();
        }).whenComplete((message, error) -> {
            if (error == null && message.isPresent()) {
                invalidateWorldSnapshot();
            }
        });
    }

    // ================================================================ 拉取

    /** @param peer 私聊对象；0 = 世界频道 */
    public CompletableFuture<List<ChatMessage>> pull(SessionContext original, long peer, int limit, Deadline deadline) {
        if (original == null) {
            return CompletableFuture.failedFuture(new SecurityException("chat pull carries no session"));
        }
        long player = original.getPlayerId();
        if (peer == player || limit <= 0) {
            return CompletableFuture.failedFuture(new SecurityException("chat pull stream or window is invalid"));
        }
        int rows = Math.min(limit, maxPullRows);
        if (peer == 0 && worldHistoryCacheNanos > 0) {
            return pullWorldCached(original, rows, deadline);
        }
        return authority.execute(original, deadline, tx -> {
            policy.require(tx);
            long now = now(tx);
            return visibleHistory(peer == 0 ? worldRows(tx, rows) : historyRows(tx, stream(player, peer), rows), now, player, peer);
        });
    }

    /**
     * 世界频道每副本一份近窗快照，过期后同时到来的拉取合并成一次重读；私聊不经过这里。重读有自己的时限，不随第一个等它的请求的预算失败。
     * 命中快照时不核对会话归属：内容人人可见，身份仍须来自网关绑定的会话。
     */
    private CompletableFuture<List<ChatMessage>> pullWorldCached(SessionContext original, int rows, Deadline deadline) {
        if (original.getPlayerId() == 0 || original.getAccount().isEmpty() || original.getOwnerRevision() <= 0) {
            return CompletableFuture.failedFuture(new SecurityException("chat pull carries no bound session"));
        }
        CompletableFuture<WorldSnapshot> load;
        long epoch = 0;
        boolean leader = false;
        synchronized (worldCacheLock) {
            if (worldSnapshot != null && nanoClock.getAsLong() - worldSnapshot.takenNanos() < worldHistoryCacheNanos) {
                load = CompletableFuture.completedFuture(worldSnapshot);
            } else if (worldRefreshInFlight != null) {
                load = worldRefreshInFlight;
            } else {
                load = new CompletableFuture<>();
                worldRefreshInFlight = load;
                epoch = worldCacheEpoch;
                leader = true;
            }
        }
        if (leader) {
            refreshWorldSnapshot(load, epoch);
        }
        return load.copy().orTimeout(Math.max(1, deadline.remainingMillis()), TimeUnit.MILLISECONDS).thenApply(snapshot -> {
            long now = snapshot.dbNowMs() + TimeUnit.NANOSECONDS.toMillis(Math.max(0, nanoClock.getAsLong() - snapshot.takenNanos()));
            return visibleHistory(snapshot.rows().subList(0, Math.min(rows, snapshot.rows().size())), now, original.getPlayerId(), 0);
        });
    }

    private void refreshWorldSnapshot(CompletableFuture<WorldSnapshot> load, long epoch) {
        long started = nanoClock.getAsLong();
        authority.executeInternal(Deadline.after(INTERNAL_STEP_TIMEOUT_MS), tx -> {
            policy.require(tx);
            long now = now(tx);
            return new WorldSnapshot(worldRows(tx, maxPullRows), now, started);
        }).whenComplete((snapshot, error) -> {
            synchronized (worldCacheLock) {
                if (worldRefreshInFlight == load) {
                    worldRefreshInFlight = null;
                }
                if (error == null && worldCacheEpoch == epoch) {
                    worldSnapshot = snapshot;
                }
            }
            if (error == null) {
                load.complete(snapshot);
            } else {
                load.completeExceptionally(error);
            }
        });
    }

    /** 本副本的世界写入或撤回提交之后作废快照；正在读的那次也不再给后来的拉取用，它可能读在提交之前。 */
    void invalidateWorldSnapshot() {
        synchronized (worldCacheLock) {
            worldCacheEpoch++;
            worldSnapshot = null;
            worldRefreshInFlight = null;
        }
    }

    /** 每段各取最近 {@code limit} 条，滤掉撤回的，再合并成新在前的 {@code limit} 条。 */
    private static List<HistoryRow> worldRows(AuthorityJdbc.Session tx, int limit) throws SQLException {
        List<HistoryRow> rows = new ArrayList<>();
        for (byte[] stream : WORLD_STREAMS) {
            rows.addAll(historyRows(tx, stream, limit));
        }
        if (rows.isEmpty()) {
            return rows;
        }
        long oldest = rows.stream().mapToLong(HistoryRow::acceptedMs).min().getAsLong();
        Set<MessageKey> retracted = new HashSet<>(tx.list("SELECT sender_player_id,accepted_ms FROM chat_world_retraction WHERE accepted_ms>=?",
                JdbcChatStore::messageKey, oldest));
        rows.removeIf(row -> retracted.contains(new MessageKey(row.senderPlayerId(), row.acceptedMs())));
        rows.sort(JdbcChatStore::newestFirst);
        return rows.size() <= limit ? rows : new ArrayList<>(rows.subList(0, limit));
    }

    private static List<HistoryRow> historyRows(AuthorityJdbc.Session tx, byte[] stream, int limit) throws SQLException {
        return tx.list("SELECT player_id,request_id,message_payload,accepted_ms FROM chat_send_authority WHERE stream_key=? AND state=1 "
                        + "ORDER BY accepted_ms DESC,player_id DESC,request_id DESC LIMIT ?",
                row -> new HistoryRow(AuthorityJdbc.u64(row, 1), row.getBytes(2), row.getBytes(3), row.getLong(4)), stream, limit);
    }

    /** 与库里 {@code ORDER BY accepted_ms DESC,player_id DESC,request_id DESC} 同一个次序。 */
    private static int newestFirst(HistoryRow a, HistoryRow b) {
        int order = Long.compare(b.acceptedMs(), a.acceptedMs());
        if (order == 0) {
            order = Long.compareUnsigned(b.senderPlayerId(), a.senderPlayerId());
        }
        return order != 0 ? order : Arrays.compareUnsigned(b.requestId(), a.requestId());
    }

    /** 新在前的行 → 看得见的消息：最新一条离现在、或相邻两条之间隔满可见时长，就到此为止。 */
    private List<ChatMessage> visibleHistory(List<HistoryRow> rows, long now, long player, long peer) {
        List<ChatMessage> messages = new ArrayList<>(rows.size());
        long newer = now;
        for (HistoryRow row : rows) {
            if (row.acceptedMs() <= 0 || row.requestId() == null || row.requestId().length == 0) {
                throw new IllegalStateException("chat history row has no time or request id");
            }
            if (newer - row.acceptedMs() >= historyTtlMs) {
                break;
            }
            newer = row.acceptedMs();
            ChatMessage message = message(row.message());
            long sender = row.senderPlayerId();
            if (message == null || message.getContent().isEmpty() || message.getSenderPlayerId() != sender
                    || message.getSendTimeMs() != row.acceptedMs()
                    || !(peer == 0 ? message.getChannel() == WORLD && message.getTargetPlayerId() == 0
                    : message.getChannel() == PRIVATE && (sender == player && message.getTargetPlayerId() == peer
                    || sender == peer && message.getTargetPlayerId() == player))) {
                throw new IllegalStateException("chat history row does not match its stream");
            }
            messages.add(message);
        }
        return List.copyOf(messages);
    }

    /** 解不开给 null，由调用方按各自的损坏口径处理。 */
    private static ChatMessage message(byte[] stored) {
        try {
            return stored == null ? null : ChatMessage.parseFrom(stored);
        } catch (InvalidProtocolBufferException corrupt) {
            return null;
        }
    }

    // ================================================================ 世界频道平台补审

    /**
     * 认领至多 {@code limit} 条该做的补审，先发的先做；还在租期里的跳过、不占名额，所以平台一时不可用时等重试的不会挡住新消息。
     * 只由补审线程调用，每一步在调用线程上各跑一个短事务。
     *
     * <p>从上一轮确认「之前都有结局」的时刻接着找，不用固定的时间窗：积压再久也不会漏掉。
     */
    public RecheckBatch claimPlatformRechecks(int limit) {
        List<PlatformRecheckTask> tasks = new ArrayList<>();
        try {
            long now = authority.<Long>transact(Deadline.after(INTERNAL_STEP_TIMEOUT_MS), JdbcChatStore::now);
            MessageKey after = new MessageKey(0, recheckScanFromMs == 0 ? Math.max(0, now - RECHECK_LOOKBACK_MS) : recheckScanFromMs);
            long oldestUnfinishedMs = 0;
            boolean readToEnd = false;
            for (int page = 0; page < RECHECK_MAX_PAGES && tasks.size() < limit && !readToEnd; page++) {
                RecheckPage found = recheckPage(after, now);
                for (MessageKey key : found.keys()) {
                    if (found.finished().contains(key)) {
                        continue;
                    }
                    if (oldestUnfinishedMs == 0) {
                        oldestUnfinishedMs = key.acceptedMs();
                    }
                    if (found.leased().contains(key)) {
                        continue;
                    }
                    PlatformRecheckTask task = claimPlatformRecheck(key);
                    if (task != null) {
                        tasks.add(task);
                    }
                    if (tasks.size() == limit) {
                        break;
                    }
                }
                readToEnd = found.keys().size() < RECHECK_PAGE_ROWS;
                if (!readToEnd) {
                    after = found.keys().getLast();
                }
            }
            long scanFromMs = oldestUnfinishedMs != 0 ? oldestUnfinishedMs : readToEnd ? now : after.acceptedMs();
            recheckScanFromMs = Math.min(scanFromMs, Math.max(0, now - RECHECK_LATE_COMMIT_MS));
            return new RecheckBatch(tasks, oldestUnfinishedMs == 0 ? 0 : Math.max(0, now - oldestUnfinishedMs), null);
        } catch (SQLException | RuntimeException failure) {
            return new RecheckBatch(tasks, 0, failure);
        }
    }

    /** {@code after} 之后（时刻相同再比发送者）的一页待办，连同其中已有结局的与还在租期里的。 */
    private RecheckPage recheckPage(MessageKey after, long now) throws SQLException {
        return authority.transact(Deadline.after(INTERNAL_STEP_TIMEOUT_MS), tx -> {
            List<MessageKey> keys = tx.list("SELECT sender_player_id,accepted_ms FROM chat_platform_recheck WHERE accepted_ms>=? "
                            + "AND (accepted_ms>? OR sender_player_id>?) ORDER BY accepted_ms,sender_player_id LIMIT ?", JdbcChatStore::messageKey,
                    after.acceptedMs(), after.acceptedMs(), AuthorityJdbc.u64(after.senderPlayerId()), RECHECK_PAGE_ROWS);
            if (keys.isEmpty()) {
                return new RecheckPage(keys, Set.of(), Set.of());
            }
            String in = " WHERE (sender_player_id,accepted_ms) IN (" + String.join(",", Collections.nCopies(keys.size(), "(?,?)")) + ")";
            List<Object> args = new ArrayList<>(keys.size() * 2 + 1);
            for (MessageKey key : keys) {
                args.add(AuthorityJdbc.u64(key.senderPlayerId()));
                args.add(key.acceptedMs());
            }
            Set<MessageKey> finished = new HashSet<>(tx.list("SELECT sender_player_id,accepted_ms FROM chat_platform_recheck_done" + in,
                    JdbcChatStore::messageKey, args.toArray()));
            args.add(Math.max(0, now - PLATFORM_RECHECK_LEASE_MS));
            Set<MessageKey> leased = new HashSet<>(tx.list("SELECT sender_player_id,accepted_ms FROM chat_platform_recheck_claim" + in
                    + " AND claimed_ms>?", JdbcChatStore::messageKey, args.toArray()));
            return new RecheckPage(keys, finished, leased);
        });
    }

    /** @return null = 还在别人的租期里，或被别的副本抢先认领 */
    private PlatformRecheckTask claimPlatformRecheck(MessageKey key) throws SQLException {
        long sender = key.senderPlayerId();
        long acceptedMs = key.acceptedMs();
        return authority.transact(Deadline.after(INTERNAL_STEP_TIMEOUT_MS), tx -> {
            long now = now(tx);
            long[] claims = tx.one("SELECT COUNT(*),COALESCE(MAX(claimed_ms),0) FROM chat_platform_recheck_claim WHERE sender_player_id=? "
                    + "AND accepted_ms=?", row -> new long[] {row.getLong(1), row.getLong(2)}, AuthorityJdbc.u64(sender), acceptedMs);
            int attempt = (int) claims[0];
            if (attempt > 0 && claims[1] + PLATFORM_RECHECK_LEASE_MS > now) {
                return null;
            }
            if (attempt >= PLATFORM_RECHECK_MAX_ATTEMPTS) {
                return new PlatformRecheckTask(sender, acceptedMs, attempt, "", false, true, false);
            }
            if (tx.update("INSERT IGNORE INTO chat_platform_recheck_claim(sender_player_id,accepted_ms,attempt,claimed_ms,accepted_at) "
                    + "VALUES(?,?,?,?,?)", AuthorityJdbc.u64(sender), acceptedMs, attempt, now, acceptedAt(acceptedMs)) == 0) {
                return null;
            }
            if (tx.one("SELECT 1 FROM chat_world_retraction WHERE sender_player_id=? AND accepted_ms=? LIMIT 1", row -> row.getInt(1),
                    AuthorityJdbc.u64(sender), acceptedMs) != null) {
                return new PlatformRecheckTask(sender, acceptedMs, attempt, "", true, false, false);
            }
            byte[] request = tx.one("SELECT request_payload FROM chat_send_authority WHERE player_id=? AND state=1 AND accepted_ms=? "
                    + "AND stream_key=? LIMIT 1", row -> row.getBytes(1), AuthorityJdbc.u64(sender), acceptedMs, stream(sender, 0));
            if (request != null) {
                try {
                    return new PlatformRecheckTask(sender, acceptedMs, attempt,
                            GoSpaces.trim(SendChatRequest.parseFrom(request).getMessage().getContent()), false, false, false);
                } catch (InvalidProtocolBufferException corrupt) {
                    log.error("[chat] Chat original cannot be parsed, sender={} send_time_ms={}", Long.toUnsignedString(sender), acceptedMs);
                }
            }
            return new PlatformRecheckTask(sender, acceptedMs, attempt, "", false, false, true);
        });
    }

    /** 追加写入一条补审的结局；重复写不改第一次的。在调用线程上跑。 */
    public void finishPlatformRecheck(long senderPlayerId, long acceptedMs, RecheckOutcome outcome) throws SQLException {
        authority.transact(Deadline.after(INTERNAL_STEP_TIMEOUT_MS), tx -> tx.update(
                "INSERT IGNORE INTO chat_platform_recheck_done(sender_player_id,accepted_ms,outcome,done_ms,accepted_at) VALUES(?,?,?,?,?)",
                AuthorityJdbc.u64(senderPlayerId), acceptedMs, outcome.code(), now(tx), acceptedAt(acceptedMs)));
    }

    // ================================================================ 工具

    private static MessageKey messageKey(ResultSet row) throws SQLException {
        return new MessageKey(AuthorityJdbc.u64(row, 1), row.getLong(2));
    }

    static int utcDayYmd(long epochMs) {
        ZonedDateTime utc = Instant.ofEpochMilli(epochMs).atZone(ZoneOffset.UTC);
        return utc.getYear() * 10000 + utc.getMonthValue() * 100 + utc.getDayOfMonth();
    }

    /** 到期删除列：与该行的毫秒时刻同一刻，UTC。 */
    private static LocalDateTime acceptedAt(long ms) {
        return LocalDateTime.ofInstant(Instant.ofEpochMilli(ms), ZoneOffset.UTC);
    }

    /** @param peer 0 = 世界频道，按发言人分段；否则是双方共用的私聊流 */
    private static byte[] stream(long player, long peer) {
        if (peer == 0) {
            return WORLD_STREAMS[(int) Long.remainderUnsigned(player, WORLD_STREAMS.length)];
        }
        boolean first = Long.compareUnsigned(player, peer) < 0;
        return utf8("private:v2:" + Long.toUnsignedString(first ? player : peer) + ':' + Long.toUnsignedString(first ? peer : player));
    }

    private static long now(AuthorityJdbc.Session transaction) throws SQLException {
        BigDecimal value = transaction.one("SELECT UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000.000", row -> row.getBigDecimal(1));
        try {
            long now = value == null ? 0 : value.longValueExact();
            if (now <= 0) {
                throw new ArithmeticException();
            }
            return now;
        } catch (ArithmeticException invalid) {
            throw new SQLException("chat database clock is unusable", invalid);
        }
    }

    private static byte[] utf8(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] digest(byte[] value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
