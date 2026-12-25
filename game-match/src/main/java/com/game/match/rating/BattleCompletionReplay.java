package com.game.match.rating;

import com.game.api.PlayerInboxService;
import com.game.discovery.serviceauth.ServiceCallSignatures;
import com.game.match.completion.pb.BattleCompletionRow;
import com.game.match.global.DeadlineAbort;
import com.game.match.global.GlobalMatchStore;
import com.game.match.metrics.MatchMetrics;
import com.game.match.metrics.MatchMetrics.TerminalDeliveryKind;
import com.game.match.metrics.MatchMetrics.TerminalDeliveryOutcome;
import com.game.match.completion.pb.BattlePlayerCompletionRow;
import com.game.proto.contracts.kafka.BattleResultEvent;
import com.game.proto.player_inbox.BattleSettlementInboxRequest;
import com.game.proto.player_inbox.BattleSettlementInboxResponse;
import com.game.proto.player_inbox.PlayerInboxItemState;
import com.game.proto.player_inbox.PlayerInboxMessageType;
import com.game.table.PlayerInboxErrorTip;
import com.google.protobuf.ByteString;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 终局的两条后台线，各占一条线程：到期恢复（过了截止还没有终局的局，取证后裁决）与两类待投（整局结果发 Kafka、个人结算入收件箱）。
 * 分开是因为各自会等：取证要等满连不上的原节点，投递要等 Kafka 与收件箱，谁慢都不能拖住另一条。都只重放原字节。
 */
public final class BattleCompletionReplay implements AutoCloseable {
    @FunctionalInterface public interface Results {
        CompletableFuture<Void> publish(BattleResultEvent event,ByteString original);
    }
    private static final Logger log=LoggerFactory.getLogger(BattleCompletionReplay.class);
    private final BattleCompletionStore store;
    private final GlobalMatchStore formations;
    private final PlayerInboxService inbox;
    private final Results results;
    private final String secret;
    private final ServiceCallSignatures replies;
    private final LongSupplier clock;
    private final MatchMetrics metrics;
    private final ScheduledExecutorService worker=Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().name("battle-terminal-replay").daemon(true).factory());
    private final ScheduledExecutorService deadlineWorker=Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().name("battle-deadline-recovery").daemon(true).factory());
    private final java.util.concurrent.locks.ReentrantLock turn=new java.util.concurrent.locks.ReentrantLock(),
            deadlineTurn=new java.util.concurrent.locks.ReentrantLock();
    private volatile boolean quiesced;
    /** 到期恢复的节拍，与一拍里翻页的预算：3 秒的库读写，加两次等满取证时限。 */
    private static final long DEADLINE_INTERVAL_MS=1_000L,DEADLINE_ROUND_BUDGET_MS=3_000L+2*DeadlineAbort.PROBE_TIMEOUT_MS;
    private static final long AUDIT_INTERVAL_SECONDS=60L;
    private static final long BACKLOG_SAMPLE_INTERVAL_SECONDS = 10L;
    private volatile com.game.common.workshard.WorkShard.Membership workShard;
    private volatile com.game.common.workshard.LoopLiveness liveness,deadlineLiveness;
    private volatile java.util.function.LongConsumer battleEnded=battleId->{};
    /**
     * 个人发件箱首投与等待各自每轮取的行数，与投递节拍（{@code game.match.outcome-outbox}）。
     * shortcut: 逐行串行投递，单副本每秒几十行；首投积压告警响了先加批量与副本，仍不够再并发投递。
     */
    private volatile int personalOutboxBatchSize = 8;
    private volatile long pollIntervalMs = 500L;
    private long deadlineCursor,deadlineUpper,resultCursor;
    public BattleCompletionReplay(BattleCompletionStore store,GlobalMatchStore formations,PlayerInboxService inbox,Results results,
                                  String secret,LongSupplier clock,MatchMetrics metrics) {
        this.store=Objects.requireNonNull(store);this.formations=Objects.requireNonNull(formations);
        this.inbox=Objects.requireNonNull(inbox);this.results=Objects.requireNonNull(results);
        this.secret=Objects.requireNonNull(secret,"缺少 MMORPG_PLAYER_INBOX_SECRET_MATCH");
        this.clock=Objects.requireNonNull(clock);
        this.metrics=Objects.requireNonNull(metrics);
        this.replies=new ServiceCallSignatures(Map.of("inbox",secret),clock);
    }
    /** 个人发件箱扫描批量（1..128）与投递节拍（50ms..30s）。 */
    public BattleCompletionReplay withOutboxTuning(int batchSize, long pollIntervalMs) {
        if (batchSize < 1 || batchSize > 128) throw new IllegalArgumentException("batchSize 越界 [1,128]: " + batchSize);
        if (pollIntervalMs < 50L || pollIntervalMs > 30_000L) throw new IllegalArgumentException("pollIntervalMs 越界: " + pollIntervalMs);
        this.personalOutboxBatchSize = batchSize;
        this.pollIntervalMs = pollIntervalMs;
        return this;
    }
    /** 挂载 64 片 HRW 后台分工（整局按 battle_id % 64，个人按 player_id % 64；截止自动放弃不看归属）。 */
    public BattleCompletionReplay withWorkShard(com.game.common.workshard.WorkShard.Membership membership) {
        this.workShard = membership;
        return this;
    }
    /** 挂载投递循环的活性探针与每轮 Throwable 兜底。 */
    public BattleCompletionReplay withLiveness(com.game.common.workshard.LoopLiveness liveness) {
        this.liveness = liveness;
        return this;
    }
    /** 同上，挂到期恢复循环。 */
    public BattleCompletionReplay withDeadlineLiveness(com.game.common.workshard.LoopLiveness liveness) {
        this.deadlineLiveness = liveness;
        return this;
    }
    /** 结果发出之后告诉观战这一场散场了。它要读写 Redis，另起虚拟线程跑：Redis 抖动不能拖慢终局重投。 */
    public BattleCompletionReplay withBattleEnded(java.util.function.LongConsumer battleEnded) {
        this.battleEnded = Objects.requireNonNull(battleEnded);
        return this;
    }
    public void start(){
        if(!com.game.match.support.FleetLoops.runHere(liveness,deadlineLiveness))return;
        metrics.expectTerminalReadings();
        worker.scheduleWithFixedDelay(this::roundSafely,0,pollIntervalMs,TimeUnit.MILLISECONDS);
        worker.scheduleWithFixedDelay(this::sampleBacklog,BACKLOG_SAMPLE_INTERVAL_SECONDS,BACKLOG_SAMPLE_INTERVAL_SECONDS,TimeUnit.SECONDS);
        deadlineWorker.scheduleWithFixedDelay(this::recoverDeadlinesSafely,0,DEADLINE_INTERVAL_MS,TimeUnit.MILLISECONDS);
        deadlineWorker.scheduleWithFixedDelay(this::auditExpired,AUDIT_INTERVAL_SECONDS,AUDIT_INTERVAL_SECONDS,TimeUnit.SECONDS);
    }
    void roundSafely() { guarded(liveness,this::round); }
    void recoverDeadlinesSafely() { guarded(deadlineLiveness,this::recoverDeadlines); }
    private static void guarded(com.game.common.workshard.LoopLiveness live,Runnable round) {
        Runnable step = () -> {
            try{round.run();}catch(RuntimeException failure){log.warn("战斗永久来源扫描暂不可读，保留游标，类别={}",failure.getClass().getSimpleName());}
        };
        if (live != null) {
            live.runGuarded(step);
        } else {
            try {
                step.run();
            } catch (Throwable failure) {
                log.error("battle terminal loop failed; keeping the cursor for the next tick", failure);
            }
        }
    }
    /**
     * 过了截止加宽限还没有终局的局：一页一页在锁外向原节点并行取证，再逐局裁决。一拍尽量扫空，预算用完留给下一拍；
     * 裁决不了的局由存储层推后排期，一局出错只跳过它自己。不看分工：每个副本都跑，互斥靠那一局的行锁。
     */
    public void recoverDeadlines() {
        if(quiesced||!deadlineTurn.tryLock())return;
        try {
            long until=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(DEADLINE_ROUND_BUDGET_MS);
            do {
                var page=formations.terminalDeadlineCandidates(deadlineCursor,deadlineUpper);
                deadlineUpper=page.upperBattle();
                if(page.battles().isEmpty()){deadlineCursor=0;deadlineUpper=0;return;}
                var evidence=formations.deadlineEvidence(page.battles());
                for(long battle:page.battles()) {
                    try{formations.recoverTerminalAfterDeadline(battle,evidence.getOrDefault(battle,DeadlineAbort.Evidence.UNDETERMINED));}
                    catch(RuntimeException failure){log.warn("[match] battle past its deadline is still undecided; keeping its formation and tickets, battle={}: {}",
                            Long.toUnsignedString(battle),failure.toString());}
                    finally{deadlineCursor=battle;}
                    if(Thread.currentThread().isInterrupted())return;
                }
            } while(System.nanoTime()-until<0);
        } finally{deadlineTurn.unlock();}
    }
    /** 每分钟盘点过了截止却没有终局的局，写 gauge（0 也写，处置之后读数要能回落）；读失败保留上一次读数。 */
    void auditExpired() {
        try {
            var audit=formations.auditExpired();
            metrics.expiredFormations(audit.stranded(),audit.overdue(),audit.oldestOverdueMs());
            if(audit.stranded()>0)log.error("[match] {} formations past their deadline can never reach the deadline recovery; their tickets stay occupied until they are handled manually",
                    audit.stranded());
            if(audit.overdue()>0)log.error("[match] {} formations are overdue for their deadline abort, the oldest by {} ms; the recovery is not keeping up, or they cannot be adjudicated automatically",
                    audit.overdue(),audit.oldestOverdueMs());
        } catch(RuntimeException failure){log.error("[match] expired formation audit failed; keeping the previous gauge readings",failure);}
    }
    /** 一轮投递：整局结果至多 16 行，个人首投与等待 APPLIED 各一批；一行失败只跳过它自己。 */
    public void round(){if(quiesced||!turn.tryLock())return;try{roundOwned();}finally{turn.unlock();}}
    private void roundOwned() {
        var membership = this.workShard;
        var resultFilter = membership == null ? com.game.common.workshard.WorkShard.SqlFilter.ALL
                : membership.sqlFilter("match_terminal_result", "battle_id");
        var globals=resultFilter.isAll() ? store.pendingResults(resultCursor) : store.pendingResults(resultCursor, resultFilter);
        if(globals.isEmpty())resultCursor=0;
        for(var source:globals) {
            try{publish(source);}catch(InterruptedException stopped){Thread.currentThread().interrupt();return;}
            catch(Exception failure){log.warn("全局终局重投未确认，保留原件，类别={}",failure.getClass().getSimpleName());}
            finally{resultCursor=source.getBattleId();}
            if(Thread.currentThread().isInterrupted())return;
        }
        var playerFilter = membership == null ? com.game.common.workshard.WorkShard.SqlFilter.ALL
                : membership.sqlFilter("match_terminal_player", "player_id");
        deliverPending(true,playerFilter);
        if(Thread.currentThread().isInterrupted())return;
        deliverPending(false,playerFilter);
    }

    /** 采样三类待投行的积压并写 gauge；无积压写 0，读失败保留上一次读数并打 ERROR。 */
    public void sampleBacklog() {
        try {
            store.backlog().forEach((kind, backlog) -> metrics.outcomeOutboxBacklog(kind, backlog.rows(), backlog.oldestAgeSeconds()));
        } catch (RuntimeException failure) {
            log.error("[match] failed to sample the terminal outbox backlog; keeping previous gauge readings", failure);
        }
    }
    /** 不用游标：认领就把那一行推后，下一轮取到的自然是后面的。 */
    private void deliverPending(boolean first,com.game.common.workshard.WorkShard.SqlFilter playerFilter) {
        for(var source:store.pendingInbox(first,playerFilter,personalOutboxBatchSize)) {
            try{deliver(source);}
            catch(InterruptedException stopped){Thread.currentThread().interrupt();return;}
            catch(Exception failure){log.warn("个人终局未取得Inbox永久APPLIED，保留来源和ready票，类别={}",failure.getClass().getSimpleName());}
            if(Thread.currentThread().isInterrupted())return;
        }
    }
    private void publish(BattleCompletionRow source)throws Exception {
        var outcome = TerminalDeliveryOutcome.CORRUPT;
        try {
            if(source.getTerminalDecision()!=1||source.getOutcomeProtocolVersion()!=1||source.getSourceKind()!=2
                    ||!source.getOriginalDigest().equals(BattleCompletionStore.digest(source.getOriginal())))
                throw new SecurityException("全局终局持久原件无效");
            var event=BattleResultEvent.parseFrom(source.getOriginal());BattleCompletionStore.validateTerminal(source.getOriginal());
            if(event.getBattleId()!=source.getBattleId())throw new SecurityException("全局终局身份不同");
            outcome = TerminalDeliveryOutcome.FAILED;
            var acknowledgement=results.publish(event,source.getOriginal());
            if(acknowledgement==null)throw new IllegalStateException("全局结果发布没有确认句柄");
            acknowledgement.get(3250,TimeUnit.MILLISECONDS);
            outcome = TerminalDeliveryOutcome.STORE_ERROR;
            store.resultPublished(source);
            outcome = TerminalDeliveryOutcome.PUBLISHED;
            var ended = this.battleEnded;
            Thread.startVirtualThread(() -> ended.accept(source.getBattleId()));
        } finally {
            observeDelivery(TerminalDeliveryKind.RESULT, outcome);
        }
    }
    private void deliver(BattlePlayerCompletionRow source)throws Exception {
        boolean first=source.getInboxSeq()==0;
        var kind = first ? TerminalDeliveryKind.FIRST : TerminalDeliveryKind.WAITING;
        var outcome = TerminalDeliveryOutcome.STORE_ERROR;
        try {
            // 先领取再校验：坏原件也按租约推后，不会每轮都撞上它。
            if (!store.claimInboxAttempt(source)) {
                outcome = TerminalDeliveryOutcome.CLAIM_LOST;
                return;
            }
            outcome = TerminalDeliveryOutcome.CORRUPT;
            if(source.getOwnerAccount().isBlank()||source.getOwnerRevision()==0||source.getIssuedAtMs()<=0
                    ||!source.getOriginalDigest().equals(BattleCompletionStore.digest(source.getOriginal())))
                throw new SecurityException("个人终局原身份或正文损坏");
            outcome = TerminalDeliveryOutcome.FAILED;
            String method=first?PlayerInboxService.BATTLE_ENQUEUE_METHOD:PlayerInboxService.BATTLE_LOOKUP_METHOD;
            var request=BattleSettlementInboxRequest.newBuilder().setPlayerId(source.getPlayerId()).setBattleId(source.getBattleId())
                    .setExpectedOwnerAccount(source.getOwnerAccount()).setExpectedOwnerRevision(source.getOwnerRevision())
                    .setIssuedAtMs(source.getIssuedAtMs()).setSettlementPayload(source.getOriginal()).build();
            var signed=ServiceCallSignatures.sign(method,request,"match",secret,clock.getAsLong());
            var pending=first?inbox.enqueueBattleSettlement(signed):inbox.lookupBattleSettlement(signed);
            if(pending==null)throw new IllegalStateException("Inbox未返回确认句柄");
            var response=pending.get(3250,TimeUnit.MILLISECONDS);
            var receipt = verifyReceipt(method,request,response,source.getInboxSeq());
            outcome = TerminalDeliveryOutcome.STORE_ERROR;
            store.inboxReceipt(source,response.getSeq(),receipt);
            outcome = switch (receipt) {
                case PENDING -> TerminalDeliveryOutcome.PENDING;
                case APPLIED -> TerminalDeliveryOutcome.APPLIED;
                case ROLE_REMOVED -> TerminalDeliveryOutcome.ROLE_REMOVED;
            };
        } finally {
            observeDelivery(kind, outcome);
        }
    }

    /** 指标注册或记录故障不能覆盖原投递结局、改变中断处理，或阻断后续来源。 */
    private void observeDelivery(TerminalDeliveryKind kind, TerminalDeliveryOutcome outcome) {
        try {
            metrics.terminalDelivery(kind, outcome);
        } catch (RuntimeException failure) {
            log.warn("终局投递指标记录失败，类别={}", failure.getClass().getSimpleName());
        }
    }
    /**
     * 答复必须绑定本次方法、原全文摘要、永久 seq 和内容摘要，单独 passed 或 seq 非零不授予到账；对不上的一律抛出、留待重投。
     * 角色已删除有两种答复：收据被删角收尾作废（VOIDED，战斗结算不许运维作废），或收件箱从没收过这一局（只可能出现在从未入箱的行上）。
     */
    public BattleCompletionStore.InboxReceipt verifyReceipt(String method,BattleSettlementInboxRequest request,BattleSettlementInboxResponse response,long knownSeq) {
        if(response!=null&&"inbox".equals(replies.verify(method+"/reply",response))
                &&response.getRequestDigest().equals(ServiceCallSignatures.digest(request))
                &&response.getPlayerId()==request.getPlayerId()&&response.getBattleId()==request.getBattleId()
                &&MessageDigest.isEqual(contentDigest(request),response.getContentSha256().toByteArray())) {
            int tip=response.getErrorMessage().getId();var state=response.getState();
            if(tip==PlayerInboxErrorTip.player_inbox_error.kPlayerInboxRoleRemoved_VALUE&&knownSeq==0&&response.getSeq()==0
                    &&state==PlayerInboxItemState.PLAYER_INBOX_ITEM_UNSPECIFIED)return BattleCompletionStore.InboxReceipt.ROLE_REMOVED;
            if(tip==0&&response.getSeq()!=0&&(knownSeq==0||knownSeq==response.getSeq())) {
                if(state==PlayerInboxItemState.PLAYER_INBOX_ITEM_PENDING)return BattleCompletionStore.InboxReceipt.PENDING;
                if(state==PlayerInboxItemState.PLAYER_INBOX_ITEM_APPLIED)return BattleCompletionStore.InboxReceipt.APPLIED;
                if(state==PlayerInboxItemState.PLAYER_INBOX_ITEM_VOIDED)return BattleCompletionStore.InboxReceipt.ROLE_REMOVED;
            }
        }
        throw new SecurityException("Inbox原件收据未知、终态非法或身份不符");
    }
    private static byte[] contentDigest(BattleSettlementInboxRequest request) {
        try {
            var digest=MessageDigest.getInstance("SHA-256");
            digest.update(ByteBuffer.allocate(12).putInt(PlayerInboxMessageType.PLAYER_INBOX_MSG_BATTLE_SETTLEMENT_VALUE)
                    .putLong(request.getIssuedAtMs()).array());
            return digest.digest(request.getSettlementPayload().toByteArray());
        } catch(java.security.NoSuchAlgorithmException impossible){throw new IllegalStateException(impossible);}
    }
    /** 停机排空：等手上这一轮收尾就停。没投完的来源都在库里，留给下次启动接着投；等它们清零的话，一个掉线没回来的玩家就能让停机永远报不出来。 */
    public boolean stopAndReport(long timeoutNanos)throws InterruptedException {
        long until=System.nanoTime()+Math.max(0,timeoutNanos);
        if(!turn.tryLock(left(until),TimeUnit.NANOSECONDS))return false;
        try {
            if(!deadlineTurn.tryLock(left(until),TimeUnit.NANOSECONDS))return false;
            try {
                quiesced=true;worker.shutdown();deadlineWorker.shutdown();
            } finally{deadlineTurn.unlock();}
        } finally{turn.unlock();}
        return worker.awaitTermination(left(until),TimeUnit.NANOSECONDS)&&deadlineWorker.awaitTermination(left(until),TimeUnit.NANOSECONDS);
    }
    private static long left(long until) { return Math.max(0,until-System.nanoTime()); }
    @Override public void close() {
        for (var live : new com.game.common.workshard.LoopLiveness[]{liveness, deadlineLiveness}) if (live != null) live.close();
        worker.shutdownNow();deadlineWorker.shutdownNow();
        long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
        try {
            if(!worker.awaitTermination(left(until),TimeUnit.NANOSECONDS)||!deadlineWorker.awaitTermination(left(until),TimeUnit.NANOSECONDS))
                log.error("battle terminal threads are still running after close; deliveries in flight are not known to have ended");
        }
        catch(InterruptedException interrupted){Thread.currentThread().interrupt();}
    }
}
