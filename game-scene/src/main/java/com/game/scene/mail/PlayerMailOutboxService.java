package com.game.scene.mail;

import com.game.api.rpc.NodeRpcClients;
import com.game.localization.ServerTextIds;
import com.game.player.store.state.MailOutboxCurrencyState;
import com.game.player.store.state.MailOutboxEntryState;
import com.game.player.store.state.MailOutboxItemState;
import com.game.player.store.state.PlayerState;
import com.game.proto.common.base.CurrencyType;
import com.game.proto.mail.MailAttachments;
import com.game.proto.mail.MailCurrency;
import com.game.proto.mail.MailItem;
import com.game.proto.mail.SendMailRequest;
import com.game.proto.mail.SendMailResponse;
import com.game.scene.metrics.SceneMetrics;
import com.game.scene.metrics.SceneMetrics.MailOutboxStuck;
import com.game.scene.player.PlayerMailOutbox;
import com.game.scene.world.SceneClock;
import com.game.scene.world.ScenePlayer;
import com.game.scene.world.SceneWorld;
import com.game.scene.world.SwitchPhase;
import com.game.table.CommonErrorTip;
import com.game.table.MailErrorTip;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 玩家待寄个人邮件出箱投递服务（场景逻辑线程单线程状态机，对齐 C++ {@code PlayerMailOutboxSystem}）：
 * 仅投递已确认落盘（出现在 {@code player.persistedState()} 中）的出箱条目，调用 {@code game-mail}
 * {@code MailAdminService.sendPersonalMail} 幂等入箱，收件人领奖后经 {@code mail_asset_op} 走
 * {@code ASSET_OP_STREAM_SYSTEM_CREDIT} 安全入账。
 *
 * <p>寄不出去没有放弃这一说，条目一直留在存档里按 {@link #retryDelayMs} 重试。「等等就好」（邮件服务不可达、邮箱满）与「重试不会自己好」
 * （没接上邮件服务、密钥不对、邮件被判无效）分开：后一类每次失败都计 {@code game.scene.mail.outbox.stuck}，告警读它。
 */
public final class PlayerMailOutboxService {

    private static final Logger log = LoggerFactory.getLogger(PlayerMailOutboxService.class);

    /** sender_kind = 5（"battle"，见 MailStore.sender）。 */
    public static final int SENDER_KIND_BATTLE = 5;
    /** 单封战斗溢出邮件最多附件种数。 */
    public static final int BATTLE_OVERFLOW_MAX_TYPES = 16;
    /** 单封战斗溢出邮件合计最多附件件数。 */
    public static final int BATTLE_OVERFLOW_MAX_TOTAL_COUNT = 4096;
    /** 通知信的待寄上限：攒到这么多就不再追加，给带附件的信留位置。 */
    public static final int NOTICE_MAX_PENDING = PlayerMailOutbox.MAX_ENTRIES / 2;
    /** 没拿到明确答复（含没发出去）：多是邮件短暂不可达，恢复要快。 */
    private static final long UNKNOWN_RETRY_BASE_MS = 1_000L;
    private static final long UNKNOWN_RETRY_MAX_MS = 60_000L;
    /** 明确拒收：邮箱满要等玩家删信，删完最多再等 5 分钟。 */
    private static final long REJECTED_RETRY_BASE_MS = 30_000L;
    private static final long REJECTED_RETRY_MAX_MS = 5 * 60_000L;
    /** 条目还没落盘时隔多久请求一次存盘：存盘路径故障时不变成每秒一次的重试。 */
    private static final long RESAVE_INTERVAL_MS = 5_000L;
    /** 一直寄不出去时，第 1 次与之后每 8 次打一行：退避封顶 60 秒，约 8 分钟一行。 */
    private static final int FAILURE_LOG_EVERY = 8;

    @FunctionalInterface
    public interface MailSender {
        /** 签名并发出一封。网络上的失败都在 future 里，同步抛出的只有本地签名。 */
        CompletableFuture<SendMailResponse> sendPersonalMail(SendMailRequest request);
    }

    /**
     * 备好的通知信。
     *
     * @param deferred 请求号暂取不到：信里说的那笔改动整笔暂缓，什么都别改
     * @param entry    null = 改动照做，这次不寄信（发件没接上，或待寄已满）
     */
    public record PreparedNotice(boolean deferred, MailOutboxEntryState entry) {

        /** 与信里说的那笔改动在同一个逻辑任务里调用，随同一次存盘提交。 */
        public void commit(ScenePlayer owner) {
            if (entry != null) {
                owner.mailOutbox().append(entry);
            }
        }
    }

    /** 一次寄送的结局。 */
    enum Verdict {
        /** 邮件回了 mail_id（含判重回原邮件）：删条目。 */
        DELIVERED(null),
        /** 收件人角色已删除，永远寄不到：删条目，免得堵住后面的。 */
        RECIPIENT_DELETED(null),
        /** 对方邮箱满，删了信就好。 */
        BOX_FULL(null),
        /** 邮件服务不认这个发件方，没有写邮件。 */
        SIGNATURE_REJECTED(MailOutboxStuck.SIGNATURE_REJECTED),
        /** 附件无效、请求冲突或参数错。 */
        MAIL_REJECTED(MailOutboxStuck.MAIL_REJECTED),
        /** 没拿到回包、邮件回故障码或本版本不认识的码、成功却没有 mail_id：邮件可能已经写了，按同一请求号重寄。 */
        UNKNOWN(null);

        /** 重试不会自己好的才有值。 */
        private final MailOutboxStuck stuck;

        Verdict(MailOutboxStuck stuck) {
            this.stuck = stuck;
        }
    }

    /** 一名玩家的寄送状态（只在内存）：至多一封在途，失败退避。两个时刻是单调毫秒，初值表示随时可以。 */
    private static final class DispatchState {
        boolean inFlight;
        int failStreak;
        long nextAttemptMs = Long.MIN_VALUE;
        long nextSaveRequestMs = Long.MIN_VALUE;
    }

    private final MailSender sender;
    private final LongSupplier requestIds;
    private final SceneClock clock;
    private final Executor logic;
    private final SceneMetrics metrics;
    private final Map<Long, DispatchState> runtime = new HashMap<>();

    /** @param sender null = 没接上邮件服务：不再收新的待寄，存档里已经欠着的每次尝试都计「寄不出去」 */
    public PlayerMailOutboxService(MailSender sender, LongSupplier requestIds, SceneClock clock, Executor logic, SceneMetrics metrics) {
        this.sender = sender;
        this.requestIds = Objects.requireNonNull(requestIds, "requestIds");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.logic = Objects.requireNonNull(logic, "logic");
        this.metrics = Objects.requireNonNull(metrics, "metrics");
    }

    /**
     * 备好名匠代打 95% 净银两的待寄邮件（C++ {@code PrepareProxyFeePayout}）：扣买家的钱之前先备，备不出来这一单就不成交；
     * 返回的条目由调用方在同一次提交里 {@code buyer.mailOutbox().append(...)}，与扣款同事务落盘。
     *
     * @return null = 此刻寄不了（发件没接上、待寄已满、没取到请求号）
     */
    public MailOutboxEntryState prepareProxyFee(ScenePlayer buyer, long masterPlayerId, long netGold, long sourceId) {
        if (sender == null || buyer.mailOutbox().size() >= PlayerMailOutbox.MAX_ENTRIES || masterPlayerId == 0L || netGold <= 0L) {
            return null;
        }
        long reqId = requestIds.getAsLong();
        if (reqId == 0L) {
            return null;
        }
        String buyerName = buyer.name().isEmpty() ? Long.toUnsignedString(buyer.playerId()) : buyer.name();
        return MailOutboxEntryState.newBuilder()
                .setRequestId(reqId)
                .setSource(PlayerMailOutbox.SOURCE_CRAFT_PROXY_FEE)
                .setSourceId(sourceId)
                .setCreatedMs(clock.epochMillis())
                .setRecipientPlayerId(masterPlayerId)
                .setTitle(ServerTextIds.encode(ServerTextIds.SERVER_MAIL_CRAFT_PROXY_FEE_TITLE))
                .setBody(ServerTextIds.encode(ServerTextIds.SERVER_MAIL_CRAFT_PROXY_FEE_BODY_FMT, buyerName))
                .addCurrencies(MailOutboxCurrencyState.newBuilder()
                        .setCurrencyType(CurrencyType.CURRENCY_TYPE_GOLD_VALUE)
                        .setAmount(netGold))
                .build();
    }

    /**
     * 备一封寄给本人、不带附件的通知信（C++ {@code PrepareNotice}）：在改动之前调用，只核余量、取请求号，什么都不改；
     * 改动生效后再 {@link PreparedNotice#commit}。信寄不了不拦改动，只有请求号暂取不到才整笔暂缓。
     */
    public PreparedNotice prepareNotice(ScenePlayer owner, int source, long sourceId, String title, String body) {
        if (sender == null) {
            log.warn("[MailOutbox] Notice skipped: mail sender is not configured, source={} player_id={} source_id={}",
                    source, Long.toUnsignedString(owner.playerId()), Long.toUnsignedString(sourceId));
            return new PreparedNotice(false, null);
        }
        if (owner.mailOutbox().size() >= NOTICE_MAX_PENDING) {
            log.warn("[MailOutbox] metric=mail_outbox_full source={} player_id={} source_id={} queued={} limit={} "
                            + "(the change goes ahead without the notice)", source, Long.toUnsignedString(owner.playerId()),
                    Long.toUnsignedString(sourceId), owner.mailOutbox().size(), NOTICE_MAX_PENDING);
            return new PreparedNotice(false, null);
        }
        long requestId = requestIds.getAsLong();
        if (requestId == 0L) {
            log.warn("[MailOutbox] metric=mail_outbox_request_id_shortage source={} player_id={} source_id={}",
                    source, Long.toUnsignedString(owner.playerId()), Long.toUnsignedString(sourceId));
            return new PreparedNotice(true, null);
        }
        return new PreparedNotice(false, MailOutboxEntryState.newBuilder()
                .setRequestId(requestId)
                .setSource(source)
                .setSourceId(sourceId)
                .setCreatedMs(clock.epochMillis())
                .setTitle(title)
                .setBody(body)
                .build());
    }

    /**
     * 备好战斗掉落的待寄邮件（C++ {@code PrepareBattleOverflow}）：人物背包和临时格都放不下时，整批掉落改投邮件。只核余量、取请求号，
     * 什么都不改；结算其余部分确定能成之后，由调用方把返回的条目逐条 {@code player.mailOutbox().append(...)}，随同一次存盘提交。
     *
     * @return null = 收不下（发件没接上、待寄放不下、没取到请求号、没有可寄的），整笔结算延后，掉落不丢
     */
    public List<MailOutboxEntryState> prepareBattleOverflow(ScenePlayer player, long battleId, Map<Integer, Long> gained) {
        List<List<MailOutboxItemState>> mails = splitBattleOverflowItems(gained);
        if (sender == null || mails.isEmpty()) {
            return null;
        }
        if (player.mailOutbox().size() + mails.size() > PlayerMailOutbox.MAX_ENTRIES) {
            log.warn("[MailOutbox] metric=mail_outbox_full source={} player_id={} source_id={} queued={} needed={} limit={} "
                            + "(the battle settlement is deferred until mail catches up)", PlayerMailOutbox.SOURCE_BATTLE_OVERFLOW,
                    Long.toUnsignedString(player.playerId()), Long.toUnsignedString(battleId), player.mailOutbox().size(), mails.size(),
                    PlayerMailOutbox.MAX_ENTRIES);
            return null;
        }
        long createdMs = clock.epochMillis();
        List<MailOutboxEntryState> entries = new ArrayList<>(mails.size());
        for (List<MailOutboxItemState> items : mails) {
            long requestId = requestIds.getAsLong();
            if (requestId == 0L) {
                log.warn("[MailOutbox] metric=mail_outbox_request_id_shortage source={} player_id={} source_id={} "
                                + "(the battle settlement is deferred and retried)", PlayerMailOutbox.SOURCE_BATTLE_OVERFLOW,
                        Long.toUnsignedString(player.playerId()), Long.toUnsignedString(battleId));
                return null;
            }
            entries.add(MailOutboxEntryState.newBuilder()
                    .setRequestId(requestId)
                    .setSource(PlayerMailOutbox.SOURCE_BATTLE_OVERFLOW)
                    .setSourceId(battleId)
                    .setCreatedMs(createdMs)
                    .setRecipientPlayerId(player.playerId())
                    .setTitle(ServerTextIds.encode(ServerTextIds.SERVER_MAIL_BATTLE_OVERFLOW_TITLE))
                    .setBody(ServerTextIds.encode(ServerTextIds.SERVER_MAIL_BATTLE_OVERFLOW_BODY))
                    .addAllItems(items)
                    .build());
        }
        return entries;
    }

    /** 将战斗掉落按配置号无符号升序拆分为满足「每封 ≤ 16 种且合计 ≤ 4096 件」的邮件附件分块。 */
    public static List<List<MailOutboxItemState>> splitBattleOverflowItems(Map<Integer, Long> gained) {
        TreeMap<Integer, Long> ordered = new TreeMap<>(Integer::compareUnsigned);
        gained.forEach((cfg, cnt) -> {
            if (cfg != null && cfg != 0 && cnt != null && cnt > 0L) {
                ordered.merge(cfg, cnt, Long::sum);
            }
        });
        List<List<MailOutboxItemState>> chunks = new ArrayList<>();
        List<MailOutboxItemState> current = new ArrayList<>();
        long currentTotal = 0L;
        for (Map.Entry<Integer, Long> e : ordered.entrySet()) {
            int cfg = e.getKey();
            long remaining = e.getValue();
            while (remaining > 0L) {
                if (current.size() >= BATTLE_OVERFLOW_MAX_TYPES || currentTotal >= BATTLE_OVERFLOW_MAX_TOTAL_COUNT) {
                    chunks.add(List.copyOf(current));
                    current = new ArrayList<>();
                    currentTotal = 0L;
                }
                long take = Math.min(remaining, BATTLE_OVERFLOW_MAX_TOTAL_COUNT - currentTotal);
                current.add(MailOutboxItemState.newBuilder().setConfigId(cfg).setCount(take).build());
                currentTotal += take;
                remaining -= take;
            }
        }
        if (!current.isEmpty()) {
            chunks.add(List.copyOf(current));
        }
        return chunks;
    }

    /**
     * 构造确定性个人邮件请求（同一 request_id 重投字节级一致，满足 MailStore 幂等校验）。不带过期时刻，有效期由邮件服务从首次落库那一刻算：
     * 按写进待寄的时刻算的话，攒过了有效期才寄到的第一封会被判参数错、永远寄不出去。
     */
    static SendMailRequest buildSendRequest(long ownerPlayerId, MailOutboxEntryState entry) {
        MailAttachments.Builder attachments = MailAttachments.newBuilder();
        for (MailOutboxCurrencyState c : entry.getCurrenciesList()) {
            attachments.addCurrencies(MailCurrency.newBuilder()
                    .setCurrencyType(c.getCurrencyType())
                    .setAmount(c.getAmount()));
        }
        for (MailOutboxItemState item : entry.getItemsList()) {
            attachments.addItems(MailItem.newBuilder()
                    .setConfigId(item.getConfigId())
                    .setCount((int) Math.min(item.getCount(), 0xFFFF_FFFFL)));
        }
        return SendMailRequest.newBuilder()
                .setSenderKind(SENDER_KIND_BATTLE)
                .setRequestId(entry.getRequestId())
                .setRecipientPlayerId(recipientOf(ownerPlayerId, entry))
                .setTitle(entry.getTitle())
                .setBody(entry.getBody())
                .setAttachments(attachments)
                .build();
    }

    private static long recipientOf(long ownerPlayerId, MailOutboxEntryState entry) {
        return entry.getRecipientPlayerId() != 0L ? entry.getRecipientPlayerId() : ownerPlayerId;
    }

    /** 每秒驱动：给每名在本节点、此刻可写的玩家寄队首那一封（至多一封在途）；队首还没随存档落盘时先请求存盘。 */
    public void tick(SceneWorld world) {
        runtime.keySet().removeIf(id -> world.playerById(id) == null);
        long now = nowMs();
        for (ScenePlayer player : world.playersSnapshot()) {
            MailOutboxEntryState head = player.mailOutbox().head();
            if (head == null || !writable(player)) {
                continue;
            }
            DispatchState state = runtime.computeIfAbsent(player.playerId(), id -> new DispatchState());
            if (state.inFlight || now < state.nextAttemptMs) {
                continue;
            }
            if (isEntryDurable(player, head.getRequestId())) {
                send(world, player.playerId(), head, state);
            } else if (now >= state.nextSaveRequestMs) {
                state.nextSaveRequestMs = now + RESAVE_INTERVAL_MS;
                world.requestKeyProgressSave(player);
            }
        }
    }

    private static boolean writable(ScenePlayer player) {
        return !player.frozen() && player.switchPhase() == SwitchPhase.NONE;
    }

    private static boolean isEntryDurable(ScenePlayer player, long requestId) {
        PlayerState persisted = player.persistedState();
        if (persisted == null || !persisted.hasMailOutbox()) {
            return false;
        }
        for (MailOutboxEntryState entry : persisted.getMailOutbox().getEntriesList()) {
            if (entry.getRequestId() == requestId) {
                return true;
            }
        }
        return false;
    }

    private void send(SceneWorld world, long ownerId, MailOutboxEntryState entry, DispatchState state) {
        if (sender == null) {
            notSent(ownerId, entry, state, MailOutboxStuck.NO_SENDER, null);
            return;
        }
        CompletableFuture<SendMailResponse> reply;
        try {
            reply = sender.sendPersonalMail(buildSendRequest(ownerId, entry));
        } catch (RuntimeException failure) {
            notSent(ownerId, entry, state, MailOutboxStuck.SIGN_FAILED, failure);
            return;
        }
        state.inFlight = true;
        reply.whenComplete((response, failure) -> {
            try {
                logic.execute(() -> onSendDone(world, ownerId, entry, state, response, failure));
            } catch (RejectedExecutionException stopped) {
                // 节点在停：条目还在存档里，下一个持有者再寄
            }
        });
    }

    /** 根本没发出去，而且重试不会自己好。 */
    private void notSent(long ownerId, MailOutboxEntryState entry, DispatchState state, MailOutboxStuck reason, RuntimeException failure) {
        backOff(state, false);
        metrics.mailOutboxStuck(reason);
        if (failureLogDue(state)) {
            log.error("[MailOutbox] metric=mail_outbox_stuck player_id={} request_id={} reason={} fail_streak={} err={}; the mail was not sent, "
                            + "check game.dubbo.mail-url and MAIL_PRODUCER_SECRET_BATTLE; the items stay owed in the outbox",
                    Long.toUnsignedString(ownerId), Long.toUnsignedString(entry.getRequestId()), label(reason), state.failStreak,
                    failure == null ? "" : failure.toString());
        }
    }

    private void onSendDone(SceneWorld world, long ownerId, MailOutboxEntryState entry, DispatchState state, SendMailResponse response,
                            Throwable failure) {
        state.inFlight = false;
        Verdict verdict = verdictOf(response, failure);
        if (verdict != Verdict.DELIVERED && verdict != Verdict.RECIPIENT_DELETED) {
            // 他离开过本节点，这份状态已经作废：条目在他的存档里，由现在的持有者重寄
            if (runtime.get(ownerId) == state) {
                sendFailed(ownerId, entry, state, verdict, response, failure);
            }
            return;
        }
        ScenePlayer player = world.playerById(ownerId);
        if (player == null || !writable(player)) {
            return; // 删条目是存档改动，此刻不能写就留着；重寄时邮件按请求号判重，不会多一封
        }
        state.failStreak = 0;
        state.nextAttemptMs = Long.MIN_VALUE;
        if (!player.mailOutbox().remove(entry.getRequestId())) {
            return;
        }
        world.requestSave(player);
        String owner = Long.toUnsignedString(ownerId);
        String recipient = Long.toUnsignedString(recipientOf(ownerId, entry));
        String requestId = Long.toUnsignedString(entry.getRequestId());
        String sourceId = Long.toUnsignedString(entry.getSourceId());
        if (verdict == Verdict.RECIPIENT_DELETED) {
            log.warn("[MailOutbox] metric=mail_outbox_recipient_deleted player_id={} recipient_player_id={} request_id={} source={} source_id={}; "
                            + "the recipient role is deleted, the entry is dropped so it does not block the ones behind it",
                    owner, recipient, requestId, entry.getSource(), sourceId);
        } else {
            log.info("[MailOutbox] metric=mail_outbox_delivered player_id={} recipient_player_id={} request_id={} mail_id={} source={} source_id={}",
                    owner, recipient, requestId, Long.toUnsignedString(response.getMailId()), entry.getSource(), sourceId);
        }
    }

    private void sendFailed(long ownerId, MailOutboxEntryState entry, DispatchState state, Verdict verdict, SendMailResponse response,
                            Throwable failure) {
        backOff(state, verdict != Verdict.UNKNOWN);
        int tip = response == null ? 0 : response.getErrorMessage().getId();
        if (verdict.stuck != null) {
            metrics.mailOutboxStuck(verdict.stuck);
            // 每次都打：这一类按 30 秒起、封顶 5 分钟重试，跟着「每 8 次一行」走的话排查时多半搜不到
            log.error("[MailOutbox] metric=mail_outbox_stuck player_id={} request_id={} reason={} tip={} fail_streak={}; "
                            + "retrying will not change this, the items stay owed in the outbox", Long.toUnsignedString(ownerId),
                    Long.toUnsignedString(entry.getRequestId()), label(verdict.stuck), tip, state.failStreak);
        } else if (failureLogDue(state)) {
            log.warn("[MailOutbox] metric=mail_outbox_send_failed player_id={} request_id={} verdict={} tip={} fail_streak={} err={}; "
                            + "the entry stays queued and is retried", Long.toUnsignedString(ownerId), Long.toUnsignedString(entry.getRequestId()),
                    label(verdict), tip, state.failStreak, failure == null ? "" : failure.toString());
        }
    }

    /** 回包 → 结局：只有拒收码表里列出的才算明确拒收，故障码与不认识的码一律按结果未知。 */
    static Verdict verdictOf(SendMailResponse response, Throwable failure) {
        if (failure != null || response == null) {
            return NodeRpcClients.isUnauthenticated(failure) ? Verdict.SIGNATURE_REJECTED : Verdict.UNKNOWN;
        }
        return switch (response.getErrorMessage().getId()) {
            case 0, CommonErrorTip.common_error.kSuccess_VALUE -> response.getMailId() != 0L ? Verdict.DELIVERED : Verdict.UNKNOWN;
            case MailErrorTip.mail_error.kMailRecipientDeleted_VALUE -> Verdict.RECIPIENT_DELETED;
            case MailErrorTip.mail_error.kMailRecipientBoxFull_VALUE -> Verdict.BOX_FULL;
            case MailErrorTip.mail_error.kMailAttachmentInvalid_VALUE, MailErrorTip.mail_error.kMailRequestConflict_VALUE,
                    CommonErrorTip.common_error.kInvalidParameter_VALUE -> Verdict.MAIL_REJECTED;
            default -> Verdict.UNKNOWN;
        };
    }

    private void backOff(DispatchState state, boolean rejected) {
        state.failStreak++;
        state.nextAttemptMs = nowMs() + retryDelayMs(rejected, state.failStreak);
    }

    /** 连续第 {@code failStreak} 次（从 1 起）失败之后多久再试：每次翻倍，直到封顶。 */
    static long retryDelayMs(boolean rejected, int failStreak) {
        long base = rejected ? REJECTED_RETRY_BASE_MS : UNKNOWN_RETRY_BASE_MS;
        return Math.min(base << Math.min(failStreak - 1, 8), rejected ? REJECTED_RETRY_MAX_MS : UNKNOWN_RETRY_MAX_MS);
    }

    private static boolean failureLogDue(DispatchState state) {
        return state.failStreak == 1 || state.failStreak % FAILURE_LOG_EVERY == 0;
    }

    private static String label(Enum<?> value) {
        return value.name().toLowerCase(Locale.ROOT);
    }

    private long nowMs() {
        return TimeUnit.NANOSECONDS.toMillis(clock.nanoTime());
    }
}
