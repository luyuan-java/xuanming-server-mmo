package com.game.rank;

import com.game.api.DubboGroups;
import com.game.api.MailAdminService;
import com.game.common.deadline.Deadline;
import com.game.common.release.ReleaseTrack;
import com.game.common.workshard.LoopLiveness;
import com.game.discovery.serviceauth.ServiceCallSignatures;
import com.game.discovery.workshard.LoopLivenessMeters;
import com.game.localization.ServerTextIds;
import com.game.proto.mail.MailAttachments;
import com.game.proto.mail.SendMailRequest;
import com.game.proto.mail.SendMailResponse;
import com.google.protobuf.InvalidProtocolBufferException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.*;
import java.util.function.LongSupplier;
import org.apache.dubbo.config.annotation.DubboReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

/** rank奖先可靠变成个人邮件，再由mail独占SYSTEM_CREDIT，不争用资产流号源。什么时候发、发完怎么走见 {@link RankRewardPolicy}。 */
public final class RankRewardWorker implements SmartLifecycle, AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(RankRewardWorker.class);
    private static final long INTERVAL_MS = 2_000;
    private static final long SCAN_BUDGET_MS = 1_000;
    /** 一条榜奖从领租约到落结果的期限。短于租约：租约过期之后的迟到写会被拒。 */
    private static final long PROCESS_BUDGET_MS = 2_500;
    private static final int SEND_TIMEOUT_MS = 1_500;
    @DubboReference(
            group = DubboGroups.MAIL, url = "${game.rank.mail-url:tri://127.0.0.1:20916}", check = false, retries = 0, timeout = SEND_TIMEOUT_MS,
            parameters = {org.apache.dubbo.remoting.Constants.HEARTBEAT_KEY, com.game.api.rpc.DubboReconnectParameters.HEARTBEAT_MS,
                    org.apache.dubbo.remoting.Constants.LEAST_RECONNECT_DURATION_KEY, com.game.api.rpc.DubboReconnectParameters.LEAST_RECONNECT_MS})
    private MailAdminService mail;
    /** 一条榜奖本轮处理的结局（对齐 Go {@code rank_reward_dispatch_total{outcome}}；deploy/k8s/rank-alerts.yaml 引用）。 */
    enum Dispatch {
        /** 拿到邮件号且终态已提交。 */
        DELIVERED,
        /** 邮件明确拒收但还会再投，或剩余可领时长不足、推迟到过期后核对。 */
        REJECTED,
        /** 邮件结果未知（超时、断连、故障码），按原奖励号重投。 */
        UNKNOWN,
        /** 封榜原件损坏：附件解不开，或没有写定的过期时刻。没有发件。 */
        INVALID,
        /** 租约被别的副本占着或已是终态。 */
        BUSY,
        /** 本服 SQL 或签名失败。 */
        ERROR,
        /** 转为放弃终态，不会再投。 */
        ABANDONED
    }
    private final RankStore store;
    private final String secret;
    private final MeterRegistry meters;
    private final LongSupplier clock;
    private final Map<Dispatch, Counter> dispatches = new EnumMap<>(Dispatch.class);
    private final Counter scansOk;
    private final Counter scansFailed;
    /** 最早到期的一条迟了多久；第一次扫描成功之前没有读数，扫描失败保留上一次的值。 */
    private volatile double dueDelaySeconds = Double.NaN;
    private volatile boolean stopping;
    private LoopLiveness liveness;
    private ScheduledExecutorService loop;

    public RankRewardWorker(RankStore store, String secret, MeterRegistry meters) {
        this(store, secret, meters, null, System::currentTimeMillis);
    }
    /** 单测直接给邮件替身与时钟；生产的 {@link #mail} 由Dubbo按配置装配。 */
    RankRewardWorker(RankStore store, String secret, MeterRegistry meters, MailAdminService mail, LongSupplier clock) {
        if (secret == null || secret.strip().getBytes(StandardCharsets.UTF_8).length < 32)
            throw new IllegalArgumentException("MAIL_PRODUCER_SECRET_RANK is missing or shorter than 32 bytes");
        this.store = store;
        this.secret = secret;
        this.meters = meters;
        this.mail = mail;
        this.clock = clock;
        // 启动即建出全部序列（值 0）：第一次出现就是 1 的计数，告警的 increase 看不到
        for (Dispatch outcome : Dispatch.values()) {
            dispatches.put(outcome, Counter.builder("game.rank.reward.dispatch").description("Outcomes of turning a rank reward into a mail")
                    .tag("outcome", outcome.name().toLowerCase(Locale.ROOT)).register(meters));
        }
        scansOk = scanCounter(meters, "ok");
        scansFailed = scanCounter(meters, "error");
        Gauge.builder("game.rank.reward.due.delay", this, worker -> worker.dueDelaySeconds).baseUnit("seconds")
                .description("How long the oldest due rank reward has been waiting, as of the last successful scan").register(meters);
    }
    private static Counter scanCounter(MeterRegistry meters, String outcome) {
        return Counter.builder("game.rank.reward.scan").description("Outcomes of scanning for rank rewards that are due")
                .tag("outcome", outcome).register(meters);
    }
    @Override
    public synchronized void start() {
        if (loop != null || !ReleaseTrack.fromEnv().runsGlobalBackgroundWork()) // 金丝雀副本不做全服的后台工作
            return;
        stopping = false;
        var live = LoopLivenessMeters.bind(meters, new LoopLiveness("rank", "reward"));
        liveness = live;
        loop = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().name("rank-mail").daemon(true).factory());
        loop.scheduleWithFixedDelay(() -> live.runGuarded(this::tick), INTERVAL_MS, INTERVAL_MS, TimeUnit.MILLISECONDS);
    }
    /** 一轮：按到期先后逐条投。一条落不下结果就结束本轮（多半是库不可用），它的租约没过期之前不会再排在最前。 */
    void tick() {
        long now = clock.getAsLong();
        List<RankStore.Due> due;
        try {
            due = store.due(Deadline.after(SCAN_BUDGET_MS), now);
        } catch (SQLException | RuntimeException failure) {
            scansFailed.increment();
            LOG.warn("[rank] scan of due mail rewards failed, retried next round: {}", failure.toString());
            return;
        }
        scansOk.increment();
        dueDelaySeconds = due.isEmpty() ? 0 : (now - due.getFirst().nextAttemptMs()) / 1000.0;
        for (var reward : due) {
            if (stopping)
                return;
            try {
                dispatches.get(process(reward.id())).increment();
            } catch (Exception failure) {
                dispatches.get(Dispatch.ERROR).increment();
                LOG.warn("[rank] mail reward delivery failed, retried with the same request id: reward_id={}", reward.id(), failure);
                return;
            }
        }
    }
    Dispatch process(long id) throws Exception {
        Deadline budget = Deadline.after(PROCESS_BUDGET_MS);
        long now = clock.getAsLong();
        var reward = store.lease(budget, id, now, ThreadLocalRandom.current().nextLong(1, Long.MAX_VALUE));
        if (reward == null)
            return Dispatch.BUSY;
        MailAttachments attachments = null;
        try {
            attachments = MailAttachments.parseFrom(reward.attachments());
        } catch (InvalidProtocolBufferException corrupt) {
            LOG.error("[rank] mail reward attachments cannot be decoded: reward_id={} settlement_id={}", id, reward.settlement());
        }
        // 封榜原件损坏：不发件，按明确拒收处理——截止点之前按拒收退避等修复，之后等到过期后再判，仍坏就放弃
        if (attachments == null || reward.expireMs() == 0)
            return conclude(budget, reward, RankRewardPolicy.Result.REJECTED, 0, now, Dispatch.INVALID);
        if (RankRewardPolicy.sendDeferred(now, reward.expireMs())) {
            long checkAt = RankRewardPolicy.probeMs(reward.expireMs());
            store.settle(budget, reward, new RankRewardPolicy.Step(RankStore.REWARD_PENDING, checkAt), 0, now, 0);
            LOG.error("[rank] mail reward has less than the minimum claim window left, not sending; duplicate check after expiry: "
                            + "reward_id={} settlement_id={} attempts={} expire_ms={} check_at_ms={}",
                    id, reward.settlement(), reward.attempts(), reward.expireMs(), checkAt);
            return Dispatch.REJECTED;
        }
        // 载荷每次重投完全相同：请求号是奖励号，过期时刻是封榜时写定的，标题正文是常量
        var request = ServiceCallSignatures.sign(MailAdminService.PERSONAL_METHOD,
                SendMailRequest.newBuilder()
                        .setSenderKind(3)
                        .setRequestId(reward.id())
                        .setExpireMs(reward.expireMs())
                        .setRecipientPlayerId(reward.player())
                        .setTitle(ServerTextIds.encode(ServerTextIds.SERVER_MAIL_RANK_REWARD_TITLE))
                        .setBody(ServerTextIds.encode(ServerTextIds.SERVER_MAIL_RANK_REWARD_BODY))
                        .setAttachments(attachments)
                        .build(),
                "rank", secret, now);
        SendMailResponse response = null;
        try {
            response = budget.earlierOf(Deadline.after(SEND_TIMEOUT_MS)).await(mail.sendPersonalMail(request), "mail");
        } catch (RuntimeException unknown) {
            LOG.warn("[rank] mail reward got no answer, retried with the same request id: reward_id={}", id, unknown);
        }
        var result = RankRewardPolicy.classify(response);
        return switch (result) {
            case DELIVERED -> conclude(budget, reward, result, response.getMailId(), clock.getAsLong(), Dispatch.DELIVERED);
            case REJECTED, RECIPIENT_GONE -> conclude(budget, reward, result, 0, clock.getAsLong(), Dispatch.REJECTED);
            case UNKNOWN -> conclude(budget, reward, result, 0, clock.getAsLong(), Dispatch.UNKNOWN);
        };
    }
    /** 按本次结果落新状态。转放弃的打日志：不会再自动投，除收件人已删之外都要人工核对。 */
    private Dispatch conclude(Deadline budget, RankStore.Reward reward, RankRewardPolicy.Result result, long mailId, long now, Dispatch outcome)
            throws SQLException {
        var step = RankRewardPolicy.nextStep(result, reward.attempts(), now, reward.expireMs());
        store.settle(budget, reward, step, mailId, now, 1);
        if (step.status() != RankStore.REWARD_ABANDONED)
            return outcome;
        if (result == RankRewardPolicy.Result.RECIPIENT_GONE)
            LOG.info("[rank] mail reward dropped, the recipient role has been deleted: reward_id={} settlement_id={}", reward.id(),
                    reward.settlement());
        else
            LOG.error("[rank] mail reward abandoned, needs manual follow-up: reward_id={} settlement_id={} attempts={} expire_ms={} last_outcome={}",
                    reward.id(), reward.settlement(), reward.attempts() + 1, reward.expireMs(), outcome);
        return Dispatch.ABANDONED;
    }
    @Override
    public synchronized void stop() {
        if (loop == null)
            return;
        stopping = true;
        liveness.close();
        loop.shutdown();
        try {
            if (!loop.awaitTermination(10, TimeUnit.SECONDS))
                loop.shutdownNow();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            loop.shutdownNow();
        }
        loop = null;
    }
    @Override
    public synchronized boolean isRunning() {
        return loop != null;
    }
    @Override
    public void close() {
        stop();
    }
}
