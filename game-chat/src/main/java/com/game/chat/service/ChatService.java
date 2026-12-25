package com.game.chat.service;

import com.game.api.proto.SessionContext;
import com.game.chat.ChatProperties;
import com.game.chat.metrics.ChatMetrics;
import com.game.chat.metrics.ChatMetrics.Channel;
import com.game.chat.metrics.ChatMetrics.Outcome;
import com.game.chat.metrics.ChatMetrics.PlatformRecheckOutcome;
import com.game.chat.store.JdbcChatStore;
import com.game.common.release.ReleaseTrack;
import com.game.common.deadline.Deadline;
import com.game.common.text.GoSpaces;
import com.game.proto.TipInfoMessage;
import com.game.proto.chat.ChatChannelType;
import com.game.proto.chat.ChatMessage;
import com.game.proto.chat.ChatRetractedNotify;
import com.game.proto.chat.PublishSystemWorldNoticeRequest;
import com.game.proto.chat.PublishSystemWorldNoticeResponse;
import com.game.proto.chat.PullChatHistoryRequest;
import com.game.proto.chat.PullChatHistoryResponse;
import com.game.proto.chat.ReportChatRequest;
import com.game.proto.chat.ReportChatResponse;
import com.game.proto.chat.RetractWorldChatRequest;
import com.game.proto.chat.RetractWorldChatResponse;
import com.game.proto.chat.SendChatRequest;
import com.game.proto.chat.SendChatResponse;
import com.game.proto.content_guard.CheckTextResponse;
import com.game.proto.content_guard.TextCategory;
import com.game.proto.content_guard.TextScene;
import com.game.proto.content_guard.TextVerdict;
import com.game.table.ChatErrorTip;
import com.game.table.CommonErrorTip;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 世界频道与私聊。
 *
 * <p>发言：纯校验 → 读发言人的档案（等级、建号时刻、聊天外观）→ 内容审核 → 一个 SQL 事务里判重、限速、反刷屏、落库
 * （{@link JdbcChatStore}）；提交之后世界消息才向在线玩家广播。发言人只认会话（请求体里的 sender 被覆盖），时刻由数据库盖；
 * 被拒的请求不占幂等键、不消耗限速额度。业务结果一律在应答里带提示码（不带参数），聊天正文不进日志。
 *
 * <p>全部入口异步，不阻塞调用线程：SQL 在存储的有界池里跑，内容审核在本类的有界池里跑，池满按「审核不可用」拒绝。
 *
 * <p>接了内容审核时，外部平台没及时答复而先放行的世界消息由一个线程每秒补审一轮，判违规就撤回（{@link #runPlatformRecheckOnce}）。
 */
public final class ChatService implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(ChatService.class);

    static final int MAX_REQUEST_ID_BYTES = 64;
    /** 正文上限之外，整条请求还能多出的字节数。 */
    static final int MAX_REQUEST_OVERHEAD_BYTES = 8192;
    static final int PLATFORM_RECHECK_BATCH = 16;
    static final long PLATFORM_RECHECK_POLL_MS = 1_000L;
    static final long PLATFORM_RETRACT_TIMEOUT_MS = 3_000L;
    static final long RECHECK_DRAIN_SECONDS = 10;
    static final String PLATFORM_REJECT_REASON = "platform_async_reject";

    static final int INVALID_PARAMETER = CommonErrorTip.common_error.kInvalidParameter_VALUE;
    static final int MESSAGE_TOO_LONG = CommonErrorTip.common_error.kMessageSizeExceeded_VALUE;
    static final int CHANNEL_UNAVAILABLE = CommonErrorTip.common_error.kFeatureUnavailable_VALUE;
    static final int STORAGE = CommonErrorTip.common_error.kServiceUnavailable_VALUE;
    static final int CONTENT_REJECTED = ChatErrorTip.chat_error.kChatContentRejected_VALUE;
    static final int CONTENT_CHECK_UNAVAILABLE = ChatErrorTip.chat_error.kChatContentCheckUnavailable_VALUE;
    static final int LEVEL_TOO_LOW = ChatErrorTip.chat_error.kChatLevelTooLow_VALUE;
    static final int DUPLICATE_SPAM = ChatErrorTip.chat_error.kChatDuplicateSpam_VALUE;
    static final int PRIVATE_TARGET_LIMIT = ChatErrorTip.chat_error.kChatPrivateTargetLimit_VALUE;
    static final int CONTACT_REJECTED = ChatErrorTip.chat_error.kChatContactRejected_VALUE;

    /** 内容审核；同步调用，在有界池里跑。 */
    @FunctionalInterface
    public interface TextGuard {
        /** @param allowAsyncPlatform 世界频道为 true：平台没及时答复就先放行，应答里标明还要补审 */
        CheckTextResponse check(TextScene scene, long playerId, String text, boolean allowAsyncPlatform);

        /** 补审：只问外部平台。 */
        default CheckTextResponse checkPlatform(TextScene scene, long playerId, String text) {
            return CheckTextResponse.newBuilder().setVerdict(TextVerdict.TEXT_VERDICT_PASS).build();
        }
    }

    /** 世界频道消息与撤回通知发给在线玩家的出口。 */
    public interface WorldPublisher {
        WorldPublisher NOOP = new WorldPublisher() { };

        default void publishMessage(ChatMessage message) { }

        default void publishRetracted(ChatRetractedNotify notify) { }
    }

    private record Refusal(int tip, Outcome outcome) {
    }

    private record PreparedSend(SendChatRequest request, Refusal refusal) {
        static PreparedSend refused(int tip, Outcome outcome) {
            return new PreparedSend(null, new Refusal(tip, outcome));
        }
    }

    private record Review(String displayContent, int rejectTip, boolean pendingPlatform) {
        static Review rejected(int tip) {
            return new Review("", tip, false);
        }
    }

    private final JdbcChatStore store;
    private final ChatMetrics metrics;
    private final int maxContentBytes;
    private final int historyDefaultLimit;
    private final int historyMaxLimit;
    private final int worldMinLevel;
    private final SensitiveWordFilter contentFilter;
    private final TextGuard textGuard;
    private final WorldPublisher worldPublisher;
    private final Executor reviewExecutor;
    private final Executor recheckExecutor;
    private final List<ExecutorService> ownedPools;
    private final ScheduledExecutorService recheckPoller;

    /** @param textGuard null = 没接内容审核：只按配置的词表打码，也没有平台补审 */
    public ChatService(JdbcChatStore store, ChatMetrics metrics, ChatProperties rules, TextGuard textGuard, WorldPublisher worldPublisher) {
        this(store, metrics, rules, textGuard, worldPublisher, null);
    }

    /** @param executor 单测注入：送检与补审都在它上面跑，补审由测试自己调；null = 自建线程池并开始轮询 */
    public ChatService(JdbcChatStore store, ChatMetrics metrics, ChatProperties rules, TextGuard textGuard, WorldPublisher worldPublisher,
                       Executor executor) {
        this(store, metrics, rules, textGuard, worldPublisher, executor, ReleaseTrack.fromEnv());
    }

    ChatService(JdbcChatStore store, ChatMetrics metrics, ChatProperties rules, TextGuard textGuard, WorldPublisher worldPublisher,
                Executor executor, ReleaseTrack track) {
        this.store = store;
        this.metrics = metrics;
        this.maxContentBytes = rules.maxContentBytes();
        this.historyDefaultLimit = rules.historyDefaultLimit();
        this.historyMaxLimit = rules.historyMaxLimit();
        this.worldMinLevel = rules.worldMinLevel();
        this.contentFilter = new SensitiveWordFilter(rules.sensitiveWords());
        this.textGuard = textGuard;
        this.worldPublisher = worldPublisher;
        if (textGuard == null || executor != null) {
            this.reviewExecutor = executor;
            this.recheckExecutor = executor;
            this.ownedPools = List.of();
            this.recheckPoller = null;
            return;
        }
        // 两个池分开：一批补审最多占满自己的线程，挤不到正在发言的玩家
        ExecutorService review = pool("chat-content-review-", 256);
        ExecutorService recheck = pool("chat-platform-recheck-", PLATFORM_RECHECK_BATCH);
        this.reviewExecutor = review;
        this.recheckExecutor = recheck;
        this.ownedPools = List.of(review, recheck);
        if (!track.runsGlobalBackgroundWork()) { // 补审是全服的后台工作，金丝雀副本放行的消息也由稳定副本认领
            this.recheckPoller = null;
            return;
        }
        this.recheckPoller = Executors.newSingleThreadScheduledExecutor(daemonThreads("chat-platform-recheck-poller-"));
        metrics.expectPlatformRecheckLag();
        recheckPoller.scheduleWithFixedDelay(this::pollPlatformRechecks, PLATFORM_RECHECK_POLL_MS, PLATFORM_RECHECK_POLL_MS,
                TimeUnit.MILLISECONDS);
    }

    private static ExecutorService pool(String name, int queued) {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(16, 16, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(queued), daemonThreads(name));
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    private static ThreadFactory daemonThreads(String name) {
        AtomicInteger sequence = new AtomicInteger();
        return task -> {
            Thread thread = new Thread(task, name + sequence.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
    }

    /** 等正在做的一轮补审收尾，别让撤回停在半路；存储由容器在本类之后关。 */
    @Override
    public void close() {
        if (recheckPoller != null) {
            recheckPoller.shutdown();
            try {
                if (!recheckPoller.awaitTermination(RECHECK_DRAIN_SECONDS, TimeUnit.SECONDS)) {
                    recheckPoller.shutdownNow();
                }
            } catch (InterruptedException interrupted) {
                recheckPoller.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
        ownedPools.forEach(ExecutorService::shutdownNow);
    }

    // ================================================================ 发言

    /** @param budgetMs 整请求预算（毫秒） */
    public CompletionStage<SendChatResponse> send(SessionContext original, SendChatRequest request, long budgetMs) {
        Deadline deadline = Deadline.after(budgetMs);
        Channel label = channelLabel(request.getMessage().getChannelValue());
        long sender = original == null ? 0 : original.getPlayerId();
        PreparedSend prepared = prepare(sender, request);
        if (prepared.refusal() != null) {
            return CompletableFuture.completedFuture(refuseSend(label, prepared.refusal()));
        }
        SendChatRequest normalized = prepared.request();
        ChatMessage message = normalized.getMessage();
        return store.loadProfile(sender, message.getTargetPlayerId(), deadline)
                .thenCompose(profile -> {
                    boolean tooLow = label == Channel.WORLD && profile != null && profile.level() < worldMinLevel;
                    // 等级不够的不送检：审核按条计费，结果也用不上
                    CompletableFuture<Review> reviewed = tooLow ? CompletableFuture.completedFuture(Review.rejected(LEVEL_TOO_LOW)) : review(message);
                    return reviewed.thenCompose(review -> store.send(original, normalized, review.displayContent(), review.rejectTip(),
                            review.pendingPlatform(), profile, deadline));
                })
                .handle((outcome, error) -> sendReply(label, outcome, error));
    }

    /** 纯校验与规范化：调用方声明的发言人、时刻与外观一律不进原件。 */
    private PreparedSend prepare(long sender, SendChatRequest request) {
        if (sender == 0) {
            return PreparedSend.refused(INVALID_PARAMETER, Outcome.NO_SESSION);
        }
        if (!request.hasMessage()) {
            return PreparedSend.refused(INVALID_PARAMETER, Outcome.BAD_REQUEST);
        }
        ChatMessage said = request.getMessage();
        Refusal channel = checkChannel(said.getChannelValue(), sender, said.getTargetPlayerId());
        if (channel != null) {
            return new PreparedSend(null, channel);
        }
        // 按原始字节数限长（存储与带宽按字节算）：中文打码成 * 会变短，所以在打码之前量
        String content = GoSpaces.trim(said.getContent());
        if (said.getContentBytes().size() > maxContentBytes || content.isEmpty()) {
            return PreparedSend.refused(MESSAGE_TOO_LONG, Outcome.TOO_LONG);
        }
        if (request.getRequestIdBytes().size() > MAX_REQUEST_ID_BYTES
                || request.getSerializedSize() > maxContentBytes + MAX_REQUEST_OVERHEAD_BYTES) {
            return PreparedSend.refused(INVALID_PARAMETER, Outcome.BAD_REQUEST);
        }
        long target = said.getChannel() == ChatChannelType.CHAT_CHANNEL_TYPE_PRIVATE ? said.getTargetPlayerId() : 0;
        return new PreparedSend(SendChatRequest.newBuilder().setRequestId(request.getRequestId())
                .setMessage(ChatMessage.newBuilder().setSenderPlayerId(sender).setTargetPlayerId(target).setChannel(said.getChannel())
                        .setContent(content)).build(), null);
    }

    private CompletableFuture<Review> review(ChatMessage message) {
        if (textGuard == null) {
            return CompletableFuture.completedFuture(new Review(contentFilter.mask(message.getContent()), 0, false));
        }
        try {
            return CompletableFuture.supplyAsync(() -> reviewContent(message), reviewExecutor);
        } catch (RejectedExecutionException full) {
            log.warn("[chat] Content review pool is full, sender={}", Long.toUnsignedString(message.getSenderPlayerId()));
            return CompletableFuture.completedFuture(Review.rejected(CONTENT_CHECK_UNAVAILABLE));
        }
    }

    private Review reviewContent(ChatMessage message) {
        boolean world = message.getChannel() == ChatChannelType.CHAT_CHANNEL_TYPE_WORLD;
        TextScene scene = world ? TextScene.TEXT_SCENE_CHAT_WORLD : TextScene.TEXT_SCENE_CHAT_PRIVATE;
        CheckTextResponse checked;
        try {
            checked = textGuard.check(scene, message.getSenderPlayerId(), message.getContent(), world);
        } catch (RuntimeException failure) {
            log.warn("[chat] Content review failed, sender={} scene={}: {}", Long.toUnsignedString(message.getSenderPlayerId()), scene,
                    failure.toString());
            return Review.rejected(CONTENT_CHECK_UNAVAILABLE);
        }
        if (checked == null) {
            return Review.rejected(CONTENT_CHECK_UNAVAILABLE);
        }
        String masked = checked.getMaskedText();
        return switch (checked.getVerdict()) {
            case TEXT_VERDICT_PASS -> new Review(message.getContent(), 0, checked.getPendingPlatformReview());
            case TEXT_VERDICT_MASKED -> GoSpaces.trim(masked).isEmpty() || masked.getBytes(StandardCharsets.UTF_8).length > maxContentBytes
                    ? Review.rejected(CONTENT_REJECTED) : new Review(masked, 0, checked.getPendingPlatformReview());
            default -> Review.rejected(checked.getCategory() == TextCategory.TEXT_CATEGORY_AD ? CONTACT_REJECTED : CONTENT_REJECTED);
        };
    }

    private SendChatResponse sendReply(Channel label, JdbcChatStore.SendOutcome outcome, Throwable error) {
        if (error != null) {
            return refuseSend(label, refusalOf("SendChat", error));
        }
        JdbcChatStore.Sent sent = outcome.sent();
        if (sent.tip() != 0) {
            return refuseSend(label, new Refusal(sent.tip(), outcomeOf(sent.tip(), outcome.cooldown())));
        }
        metrics.send(label, sent.duplicate() ? Outcome.DUPLICATE : Outcome.OK);
        if (label == Channel.WORLD && outcome.message() != null) {
            worldPublisher.publishMessage(outcome.message());
        }
        return SendChatResponse.getDefaultInstance();
    }

    private static Outcome outcomeOf(int tip, boolean cooldown) {
        if (cooldown) return Outcome.WORLD_COOLDOWN;
        if (tip == CONTENT_REJECTED) return Outcome.CONTENT_REJECTED;
        if (tip == CONTENT_CHECK_UNAVAILABLE) return Outcome.CONTENT_UNAVAILABLE;
        if (tip == CONTACT_REJECTED) return Outcome.CONTACT_REJECTED;
        if (tip == LEVEL_TOO_LOW) return Outcome.LEVEL_TOO_LOW;
        if (tip == DUPLICATE_SPAM) return Outcome.DUPLICATE_SPAM;
        if (tip == PRIVATE_TARGET_LIMIT) return Outcome.PRIVATE_TARGET_LIMIT;
        return Outcome.RATE_LIMITED;
    }

    private SendChatResponse refuseSend(Channel label, Refusal refusal) {
        metrics.send(label, refusal.outcome());
        return SendChatResponse.newBuilder().setErrorMessage(tip(refusal.tip())).build();
    }

    // ================================================================ 拉取与举报

    /** 拉某频道最近 N 条（快照式，新在前；无游标）。私聊由（会话里的自己, peer）决定：看不到第三者之间的记录。 */
    public CompletionStage<PullChatHistoryResponse> pull(SessionContext original, PullChatHistoryRequest request, long budgetMs) {
        Channel label = channelLabel(request.getChannelValue());
        long self = original == null ? 0 : original.getPlayerId();
        Refusal refusal = self == 0 ? new Refusal(INVALID_PARAMETER, Outcome.NO_SESSION)
                : checkChannel(request.getChannelValue(), self, request.getPeerPlayerId());
        if (refusal != null) {
            return CompletableFuture.completedFuture(refusePull(label, refusal));
        }
        long peer = request.getChannel() == ChatChannelType.CHAT_CHANNEL_TYPE_PRIVATE ? request.getPeerPlayerId() : 0;
        return store.pull(original, peer, clampLimit(request.getLimit()), Deadline.after(budgetMs)).handle((messages, error) -> {
            if (error != null) {
                return refusePull(label, refusalOf("PullChatHistory", error));
            }
            metrics.pull(label, Outcome.OK);
            return PullChatHistoryResponse.newBuilder().addAllMessages(messages).build();
        });
    }

    private PullChatHistoryResponse refusePull(Channel label, Refusal refusal) {
        metrics.pull(label, refusal.outcome());
        return PullChatHistoryResponse.newBuilder().setErrorMessage(tip(refusal.tip())).build();
    }

    int clampLimit(int requested) {
        if (requested == 0) {
            return historyDefaultLimit;
        }
        return Integer.compareUnsigned(requested, historyMaxLimit) > 0 ? historyMaxLimit : requested;
    }

    /** 举报世界频道或私聊消息（433）。 */
    public CompletionStage<ReportChatResponse> report(SessionContext original, ReportChatRequest request, long budgetMs) {
        return store.reportMessage(original, request, Deadline.after(budgetMs)).handle((tip, error) -> {
            int code = error == null ? tip : refusalOf("ReportChat", error).tip();
            return code == 0 ? ReportChatResponse.getDefaultInstance() : ReportChatResponse.newBuilder().setErrorMessage(tip(code)).build();
        });
    }

    // ================================================================ 只给服务端用的两个入口

    /** 撤回一条世界频道消息；首次撤回才向在线玩家广播。 */
    public CompletionStage<RetractWorldChatResponse> retractWorld(RetractWorldChatRequest request, long budgetMs) {
        return store.retractWorld(request.getSenderPlayerId(), request.getSendTimeMs(), request.getReason(), Deadline.after(budgetMs))
                .handle((result, error) -> {
                    int code = error == null ? result.tip() : refusalOf("RetractWorldChat", error).tip();
                    if (code != 0) {
                        return RetractWorldChatResponse.newBuilder().setErrorMessage(tip(code)).build();
                    }
                    if (result.retracted()) {
                        publishRetracted(request.getSenderPlayerId(), request.getSendTimeMs(), GoSpaces.trim(request.getReason()));
                    }
                    return RetractWorldChatResponse.newBuilder().setRetracted(result.retracted()).build();
                });
    }

    /** 按白名单模板播一条系统公告，进世界频道历史；同一播报号只播一次，重启或换副本也一样。 */
    public CompletionStage<PublishSystemWorldNoticeResponse> publishSystemWorldNotice(PublishSystemWorldNoticeRequest request, long budgetMs) {
        String content = SystemWorldNoticeTemplates.render(request);
        if (content == null) {
            return CompletableFuture.completedFuture(PublishSystemWorldNoticeResponse.newBuilder().setErrorMessage(tip(INVALID_PARAMETER)).build());
        }
        return store.publishSystemNotice(request, content, Deadline.after(budgetMs)).handle((message, error) -> {
            if (error != null) {
                return PublishSystemWorldNoticeResponse.newBuilder()
                        .setErrorMessage(tip(refusalOf("PublishSystemWorldNotice", error).tip())).build();
            }
            message.ifPresent(worldPublisher::publishMessage);
            return PublishSystemWorldNoticeResponse.newBuilder().setDeduplicated(message.isEmpty()).build();
        });
    }

    private void publishRetracted(long senderPlayerId, long sendTimeMs, String reason) {
        worldPublisher.publishRetracted(ChatRetractedNotify.newBuilder().setChannel(ChatChannelType.CHAT_CHANNEL_TYPE_WORLD)
                .setSenderPlayerId(senderPlayerId).setSendTimeMs(sendTimeMs).setReason(reason).build());
    }

    // ================================================================ 世界频道平台补审

    private void pollPlatformRechecks() {
        try {
            runPlatformRecheckOnce();
        } catch (RuntimeException | Error failure) {
            // 抛出去定时任务就永久停了
            log.error("[chat] World platform recheck round failed", failure);
        }
    }

    /**
     * 补审一轮：认领、一批同时送平台、判违规的撤回，全部做完才返回。平台没给出结论的等租期过后再认领，送满次数记放弃。
     *
     * @return 本轮做了几条
     */
    public int runPlatformRecheckOnce() {
        JdbcChatStore.RecheckBatch batch = store.claimPlatformRechecks(PLATFORM_RECHECK_BATCH);
        if (batch.failure() == null) {
            metrics.worldPlatformRecheckLag(batch.lagMs());
        } else {
            metrics.worldPlatformRecheck(PlatformRecheckOutcome.ERROR);
            log.error("[chat] World platform recheck claim failed: {}", batch.failure().toString());
        }
        CompletableFuture.allOf(batch.tasks().stream().map(task -> CompletableFuture.runAsync(() -> recheck(task), recheckExecutor))
                .toArray(CompletableFuture[]::new)).join();
        return batch.tasks().size();
    }

    private void recheck(JdbcChatStore.PlatformRecheckTask task) {
        JdbcChatStore.RecheckOutcome outcome = decidePlatformRecheck(task);
        if (outcome == null) {
            return;
        }
        try {
            store.finishPlatformRecheck(task.senderPlayerId(), task.acceptedMs(), outcome);
        } catch (SQLException | RuntimeException failure) {
            log.error("[chat] World platform recheck outcome not recorded, sender={} send_time_ms={}: {}",
                    Long.toUnsignedString(task.senderPlayerId()), task.acceptedMs(), failure.toString());
        }
    }

    /** @return null = 这次没有结论，等租期过后再来 */
    private JdbcChatStore.RecheckOutcome decidePlatformRecheck(JdbcChatStore.PlatformRecheckTask task) {
        String sender = Long.toUnsignedString(task.senderPlayerId());
        if (task.exhausted() || task.missing()) {
            log.error("[chat] World platform recheck gave up, sender={} send_time_ms={} attempts={}: {}", sender, task.acceptedMs(),
                    task.attempt(), task.missing() ? "the original message is missing or unreadable" : "the platform stayed unavailable");
            metrics.worldPlatformRecheck(PlatformRecheckOutcome.GAVE_UP);
            return JdbcChatStore.RecheckOutcome.GAVE_UP;
        }
        if (task.alreadyRetracted()) {
            metrics.worldPlatformRecheck(PlatformRecheckOutcome.RETRACTED);
            return JdbcChatStore.RecheckOutcome.RETRACTED;
        }
        CheckTextResponse checked = null;
        String problem = "no verdict";
        try {
            checked = textGuard.checkPlatform(TextScene.TEXT_SCENE_CHAT_WORLD, task.senderPlayerId(), task.content());
        } catch (RuntimeException failure) {
            problem = failure.toString();
        }
        if (checked == null || checked.getVerdict() == TextVerdict.TEXT_VERDICT_UNSPECIFIED) {
            log.warn("[chat] World platform recheck unavailable, sender={} send_time_ms={} attempt={}: {}", sender, task.acceptedMs(),
                    task.attempt() + 1, problem);
            metrics.worldPlatformRecheck(PlatformRecheckOutcome.UNAVAILABLE);
            return null;
        }
        if (checked.getVerdict() != TextVerdict.TEXT_VERDICT_REJECT) {
            metrics.worldPlatformRecheck(PlatformRecheckOutcome.PASSED);
            return JdbcChatStore.RecheckOutcome.PASSED;
        }
        try {
            JdbcChatStore.RetractResult result = store.retractWorld(task.senderPlayerId(), task.acceptedMs(), PLATFORM_REJECT_REASON,
                    Deadline.after(PLATFORM_RETRACT_TIMEOUT_MS)).get(PLATFORM_RETRACT_TIMEOUT_MS + 500, TimeUnit.MILLISECONDS);
            if (result.tip() != 0) {
                log.error("[chat] World platform reject could not be retracted, sender={} send_time_ms={} tip={}", sender, task.acceptedMs(),
                        result.tip());
                metrics.worldPlatformRecheck(PlatformRecheckOutcome.GAVE_UP);
                return JdbcChatStore.RecheckOutcome.GAVE_UP;
            }
            if (result.retracted()) {
                publishRetracted(task.senderPlayerId(), task.acceptedMs(), PLATFORM_REJECT_REASON);
            }
            metrics.worldPlatformRecheck(PlatformRecheckOutcome.RETRACTED);
            return JdbcChatStore.RecheckOutcome.RETRACTED;
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            log.error("[chat] World platform reject not retracted yet, sender={} send_time_ms={}: {}", sender, task.acceptedMs(),
                    failure.toString());
            metrics.worldPlatformRecheck(PlatformRecheckOutcome.ERROR);
            return null;
        }
    }

    // ================================================================ 工具

    /** 频道与对象能不能用，发言与拉取共用；null = 可以。 */
    private static Refusal checkChannel(int channel, long self, long peer) {
        return switch (channel) {
            case ChatChannelType.CHAT_CHANNEL_TYPE_WORLD_VALUE -> null;
            case ChatChannelType.CHAT_CHANNEL_TYPE_PRIVATE_VALUE ->
                    peer == 0 || peer == self ? new Refusal(INVALID_PARAMETER, Outcome.BAD_REQUEST) : null;
            // 队伍要队伍服务给成员关系，系统消息只能由服务端发
            case ChatChannelType.CHAT_CHANNEL_TYPE_TEAM_VALUE, ChatChannelType.CHAT_CHANNEL_TYPE_SYSTEM_VALUE,
                 ChatChannelType.CHAT_CHANNEL_TYPE_UNSPECIFIED_VALUE -> new Refusal(CHANNEL_UNAVAILABLE, Outcome.CHANNEL_UNAVAILABLE);
            default -> new Refusal(INVALID_PARAMETER, Outcome.BAD_REQUEST); // 本版本不认识的枚举数值
        };
    }

    static Channel channelLabel(int channel) {
        return switch (channel) {
            case ChatChannelType.CHAT_CHANNEL_TYPE_WORLD_VALUE -> Channel.WORLD;
            case ChatChannelType.CHAT_CHANNEL_TYPE_PRIVATE_VALUE -> Channel.PRIVATE;
            case ChatChannelType.CHAT_CHANNEL_TYPE_TEAM_VALUE -> Channel.TEAM;
            case ChatChannelType.CHAT_CHANNEL_TYPE_SYSTEM_VALUE -> Channel.SYSTEM;
            case ChatChannelType.CHAT_CHANNEL_TYPE_UNSPECIFIED_VALUE -> Channel.UNSPECIFIED;
            default -> Channel.UNKNOWN;
        };
    }

    /** 只看存储直接抛出的那一个异常：沿 cause 链找，会把存储故障里裹着的数字解析错误当成「参数不对」。 */
    private static Refusal refusalOf(String method, Throwable error) {
        Throwable failure = error;
        while (failure instanceof CompletionException && failure.getCause() != null) {
            failure = failure.getCause();
        }
        if (failure instanceof SecurityException) {
            return new Refusal(INVALID_PARAMETER, Outcome.NO_SESSION);
        }
        if (failure instanceof IllegalArgumentException) {
            return new Refusal(INVALID_PARAMETER, Outcome.BAD_REQUEST);
        }
        log.error("[chat] {} failed: {}", method, failure.toString());
        return new Refusal(STORAGE, Outcome.STORAGE_ERROR);
    }

    private static TipInfoMessage tip(int id) {
        return TipInfoMessage.newBuilder().setId(id).build();
    }
}
