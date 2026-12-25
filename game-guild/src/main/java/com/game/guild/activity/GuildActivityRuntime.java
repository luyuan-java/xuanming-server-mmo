package com.game.guild.activity;

import com.game.api.MatchInternalService;
import com.game.api.match.MatchRpcAttachments;
import com.game.audit.*;
import com.game.common.KafkaNames;
import com.game.common.deadline.Deadline;
import com.game.common.release.ReleaseTrack;
import com.game.guild.rules.GuildLimits;
import com.game.guild.store.GuildActivityStore;
import com.game.proto.contracts.kafka.BattleResultEvent;
import com.game.proto.match.StartActivityBattleResponse;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.SQLException;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import org.apache.dubbo.config.annotation.DubboReference;
import org.apache.kafka.clients.consumer.*;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.WakeupException;
import org.apache.kafka.common.serialization.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

/** 有界后台：到期邀请收尾、原开战意图重投、奖励入队、战报消费与按 match 归档原件补结。每进程一消费线程。 */
public final class GuildActivityRuntime implements SmartLifecycle {
    private static final Logger LOG = LoggerFactory.getLogger(GuildActivityRuntime.class);
    private static final int REPLAY_BATCH = 50;
    @DubboReference(
            group = "match", url = "${game.guild.activity.match-url:tri://127.0.0.1:20888}", check = false, retries = 0, timeout = 3000,
            parameters = {org.apache.dubbo.remoting.Constants.HEARTBEAT_KEY, com.game.api.rpc.DubboReconnectParameters.HEARTBEAT_MS,
                    org.apache.dubbo.remoting.Constants.LEAST_RECONNECT_DURATION_KEY, com.game.api.rpc.DubboReconnectParameters.LEAST_RECONNECT_MS})
    private MatchInternalService match;
    private final GuildActivityStore store;
    private final KafkaNames names;
    private final String brokers;
    private final int generation;
    private final boolean enabled;
    private final boolean globalMatch;
    private final MeterRegistry metrics;
    private final ActivityEffects effects;
    private final GuildTrialCancellation cancellation;
    private volatile boolean running;
    private volatile ResultSettler guildWarSettler;
    private volatile ResultSettler jianghuGrudgeSettler;
    private volatile Consumer<String, byte[]> consumer;

    /** 一类战报的结算入口；抛异常 = 没结成，位点不确认、稍后重投。实现必须幂等。 */
    @FunctionalInterface
    public interface ResultSettler {
        void settle(BattleResultEvent event) throws Exception;
    }

    public void setGuildWarSettler(ResultSettler settler) {
        this.guildWarSettler = settler;
    }

    public void setJianghuGrudgeSettler(ResultSettler settler) {
        this.jianghuGrudgeSettler = settler;
    }

    /** 经与同道历练共用的 MatchInternalService 发起帮战 V2 零匹配池直打。 */
    public com.game.proto.match.StartGuildWarBattleResponse startGuildWarBattle(
            com.game.proto.match.StartGuildWarBattleRequest request, Deadline d) {
        if (match == null) {
            return null;
        }
        long budgetMs = Math.max(500L, Math.min(3000L, d == null ? 3000L : d.remainingMillis()));
        try {
            return MatchRpcAttachments.callWithBudget(budgetMs, budgetMs, () -> match.startGuildWarBattle(request))
                    .get(budgetMs + 200L, TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            LOG.warn("[guild-war] starting the battle through match failed: failure={}", e.getClass().getSimpleName());
            return null;
        }
    }
    private volatile GuildActivityResults resultLoop;
    private ScheduledExecutorService timer;
    private Thread resultThread;
    public GuildActivityRuntime(GuildActivityStore store, KafkaNames names, String brokers,
            int generation, boolean enabled, boolean globalMatch, MeterRegistry metrics, ActivityEffects effects) {
        this(store,names,brokers,generation,enabled,globalMatch,metrics,effects,
                enabled ? GuildTrialCancellation.fromEnvironment() : null);
    }
    public GuildActivityRuntime(GuildActivityStore store, KafkaNames names, String brokers,
            int generation, boolean enabled, boolean globalMatch, MeterRegistry metrics, ActivityEffects effects,
            GuildTrialCancellation cancellation) {
        this.store = store;
        this.names = names;
        this.brokers = brokers;
        this.generation = generation;
        this.enabled = enabled;
        this.globalMatch = globalMatch;
        this.metrics = metrics;
        this.effects = effects;
        if (enabled && cancellation == null) throw new IllegalArgumentException("历练取消签名依赖未装配");
        this.cancellation = cancellation;
        for (String stage : List.of("launch", "reward", "expire", "result", "recover", "quarantine"))
            for (String outcome : List.of("ok", "error"))
                metrics.counter("game_guild_activity_background_total", "stage", stage, "outcome", outcome);
    }
    @Override
    public synchronized void start() {
        // 历练推进、发奖与战报消费组都是全服一份，金丝雀副本不参加；金丝雀会话开的局同样由稳定副本推进
        if (running || !enabled || !ReleaseTrack.fromEnv().runsGlobalBackgroundWork())
            return;
        running = true;
        timer = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().name("guild-activity-worker").daemon(true).factory());
        timer.scheduleWithFixedDelay(this::tick, 100, 500, TimeUnit.MILLISECONDS);
        resultThread = Thread.ofPlatform().name("guild-activity-results").daemon(true).start(this::consumeForever);
    }
    @Override
    public synchronized void stop() {
        running = false;
        if (resultLoop != null)
            resultLoop.stop();
        else if (consumer != null)
            consumer.wakeup();
        if (timer != null) {
            timer.shutdownNow();
            try {
                timer.awaitTermination(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (resultThread != null)
            try {
                resultThread.join(10000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
    }
    @Override
    public boolean isRunning() {
        return running;
    }
    @Override
    public int getPhase() {
        return 100;
    }
    private void count(String stage, boolean ok) {
        metrics.counter("game_guild_activity_background_total", "stage", stage, "outcome", ok ? "ok" : "error").increment();
    }
    public void tick() {
        if (!running)
            return;
        try {
            store.enqueueRewards(System.currentTimeMillis(), Deadline.after(2500));
            count("reward", true);
        } catch (Exception e) {
            failed("reward", e);
        }
        try {
            store.expireDueLobbies(System.currentTimeMillis(), Deadline.after(2500),
                    lobby -> effects.trialRosterChanged(lobby.guild(), 0, lobby.roster()));
            count("expire", true);
        } catch (Exception e) {
            failed("expire", e);
        }
        try {
            for (long id : store.launches(Deadline.after(1000), System.currentTimeMillis())) {
                if (!running)
                    return;
                try { launch(id); }
                catch (Exception failure) {
                    try { store.deferLaunch(id,System.currentTimeMillis(),Deadline.after(1000)); }
                    catch (Exception deferFailure) { failure.addSuppressed(deferFailure); }
                    failed("launch",failure);
                }
            }
            count("launch", true);
        } catch (Exception e) {
            failed("launch", e);
        }
        try {
            for (var battle : store.unsettled(Deadline.after(1500), System.currentTimeMillis())) {
                if (!running)
                    return;
                try {
                    // 先把本条移到轮转队尾：原件核验或Match失败均不挡住同批及后续候选。
                    store.deferBattleInspection(battle.id(), System.currentTimeMillis(), Deadline.after(1000));
                    // Kafka 那份丢了（被保留期删掉、消费组错过）也能补结：match 的终局原件在同一个库里
                    var finished = store.completedResult(battle.id(), Deadline.after(1000));
                    if (finished != null) {
                        settle(finished);
                    } else {
                        store.expireBattle(battle.id(), System.currentTimeMillis(), Deadline.after(1000));
                        cancel(store.battleLaunch(battle.id(),Deadline.after(1000)));
                    }
                    count("recover", true);
                } catch (Exception failure) {
                    failed("recover", failure);
                }
            }
        } catch (Exception e) {
            failed("recover", e);
        }
    }
    private void launch(long id) throws Exception {
        long now = System.currentTimeMillis();
        var launch = store.leaseLaunch(id, now, Deadline.after(1000));
        if (launch == null)
            return;
        StartActivityBattleResponse response = null;
        try {
            response = MatchRpcAttachments.callWithBudget(3000, 3000, () -> match.startActivityBattle(launch.request()))
                               .get(3200, TimeUnit.MILLISECONDS);
        } catch (Exception unknown) {
            LOG.warn("[guild-activity] outcome of the trial start is unknown, the launch stays and is sent again: failure={}", unknown.getClass().getSimpleName());
        }
        store.completeLaunch(launch, response, System.currentTimeMillis(), Deadline.after(1500));
        if (response == null || response.getRejectValue() != 0 || response.getBattleId() == 0)
            cancel(launch);
        else
            effects.trialRosterChanged(launch.guild(), 0, launch.request().getMemberPlayerIdsList());
    }
    private void cancel(GuildActivityStore.Launch launch) {
        var request = cancellation.request(launch.request());
        try {
            var reply = MatchRpcAttachments.callWithBudget(3000,3000,() -> match.cancelActivityBattle(request))
                    .get(3200,TimeUnit.MILLISECONDS);
            if (store.completeCancellation(launch,cancellation.verify(request,reply),System.currentTimeMillis(),Deadline.after(1500)))
                effects.trialRosterChanged(launch.guild(), 0, launch.request().getMemberPlayerIdsList());
        } catch (Exception unknown) {
            LOG.warn("[guild-activity] outcome of the trial cancellation is unproven, the launch stays active for the next round: failure={}",unknown.getClass().getSimpleName());
        }
    }
    /** @return false = 判定为坏战报：没有发奖，原件进了隔离表 */
    public boolean settle(BattleResultEvent event) throws Exception {
        if (event.getActivityContext().getKindValue() == com.game.proto.eBattleActivityKind.BATTLE_ACTIVITY_KIND_GUILD_WAR_VALUE) {
            settleWith(guildWarSettler, "guild war", event);
            return true;
        }
        if (event.getMatchMode() == com.game.proto.match.MatchMode.MATCH_MODE_JIANGHU_DUEL_VALUE) {
            settleWith(jianghuGrudgeSettler, "jianghu duel", event);
            return true;
        }
        if (event.getActivityContext().getKindValue() != 1)
            return true;
        try {
            store.settle(event, System.currentTimeMillis(), Deadline.after(3500)).ifPresent(settled -> effects.trialSettled(
                    event.getActivityContext().getGuildId(), event.getActivityContext().getInitiatorPlayerId(),
                    settled.participants(), settled.rewarded(), settled.fundsGranted()));
            count("result", true);
            return true;
        } catch (GuildActivityStore.InvalidResult invalid) {
            store.poisonBattle(event.getBattleId(),"activity-result", 0, event.getBattleId(), event.toByteArray(), System.currentTimeMillis(), Deadline.after(1500));
            count("result", false);
            count("quarantine", true);
            LOG.error("[guild-activity] trial result quarantined, no reward was granted battle={} reason={}",
                    Long.toUnsignedString(event.getBattleId()), invalid.getMessage());
            return false;
        }
    }
    /** 没装配结算器就报错：静默跳过会把位点确认掉，这一局再也结不了。 */
    private void settleWith(ResultSettler settler, String kind, BattleResultEvent event) throws Exception {
        if (settler == null) {
            throw new IllegalStateException("no settler wired for " + kind + " results, battle="
                    + Long.toUnsignedString(event.getBattleId()));
        }
        settler.settle(event);
        count("result", true);
    }
    private void failed(String stage, Exception failure) {
        count(stage, false);
        LOG.warn("[guild-activity] background step failed, its work stays for the next round: stage={} failure={}", stage, failure.getClass().getSimpleName());
    }
    private void consumeForever() {
        String client = names.guildTrialClientId(UUID.randomUUID().toString());
        var topics = new BattleResultTopics(names);
        while (running) {
            try (var admin = new KafkaTopicAdmin(brokers, client + "-admin")) {
                // 结果 topic 的主人是 Match；帮会不能抢先创建低副本 topic，未满足持久契约前不消费。
                if (globalMatch)
                    topics.ensureDurable(admin, generation, AuditTopicInitializer.Mode.VERIFY_ONLY, (short) 3, Duration.ofSeconds(3));
                else
                    topics.ensure(admin, generation, AuditTopicInitializer.Mode.VERIFY_ONLY, (short) 1, Duration.ofSeconds(3));
                var config = new Properties();
                config.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, brokers);
                config.put(ConsumerConfig.GROUP_ID_CONFIG, names.guildTrialGroup());
                config.put(ConsumerConfig.CLIENT_ID_CONFIG, client);
                config.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "false");
                config.put(ConsumerConfig.ALLOW_AUTO_CREATE_TOPICS_CONFIG, "false");
                config.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "none"); // 位点越界由消费循环停下来等人，不让客户端自己跳
                config.put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, "32");
                config.put(ConsumerConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, "10000");
                config.put(ConsumerConfig.REQUEST_TIMEOUT_MS_CONFIG, "10000");
                try (var current = new KafkaConsumer<String, byte[]>(config, new StringDeserializer(), new ByteArrayDeserializer())) {
                    consumer = current;
                    var loop = new GuildActivityResults(
                            current, topics.name(generation), this::processResult,
                            record -> quarantine(record, "attempts used up"), failure -> count("result", false));
                    resultLoop = loop;
                    if (!running)
                        loop.stop();
                    loop.run();
                }
            } catch (WakeupException stop) {
                if (running)
                    failed("result", stop);
            } catch (Exception failure) {
                if (running)
                    failed("result", failure);
            } finally {
                resultLoop = null;
                consumer = null;
            }
            if (running)
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException stop) {
                    Thread.currentThread().interrupt();
                    return;
                }
        }
    }
    /** 处理不了的一条：原件连同位点落库留证，等人处理；落库成功消费循环才越过它。 */
    void quarantine(ConsumerRecord<String, byte[]> record, String reason) throws Exception {
        byte[] payload = record.value() == null ? new byte[0] : record.value();
        store.poison(record.topic(), record.partition(), record.offset(), payload, System.currentTimeMillis(), Deadline.after(1500));
        count("quarantine", true);
        LOG.error("[guild-activity] battle result quarantined and skipped, manual handling needed reason={} topic={} partition={} offset={}",
                reason, record.topic(), record.partition(), record.offset());
    }
    /** 运维点名的隔离原件各重新处理一遍；一条不成不挡下一条。结算幂等，几个副本同时做也无害。 */
    public void replayQuarantined(Deadline d) throws SQLException {
        for (var original : store.replayRequested(REPLAY_BATCH, d)) {
            if (d.expired())
                return; // 点名还在，下一轮接着来
            boolean settled = false;
            try {
                settled = processResult(new ConsumerRecord<>(original.topic(), original.partition(), original.offset(), null, original.payload()));
            } catch (Exception failure) {
                LOG.error("[guild-activity] quarantined battle result still cannot be settled topic={} partition={} offset={}",
                        original.topic(), original.partition(), original.offset(), failure);
            }
            store.finishReplay(original, settled, Deadline.after(1000));
        }
    }
    /** @return false = 没有结算：原件进了隔离表，或它结束得太早、去重行可能已经清掉 */
    boolean processResult(ConsumerRecord<String, byte[]> record) throws Exception {
        if (record.value() == null) {
            quarantine(record, "empty record");
            return false;
        }
        BattleResultEvent event;
        try {
            event = BattleResultEvent.parseFrom(record.value());
        } catch (com.google.protobuf.InvalidProtocolBufferException malformed) {
            quarantine(record, "malformed");
            return false;
        }
        long finishedAtMs = event.getFinishedAtMs();
        if (finishedAtMs != 0 && finishedAtMs < System.currentTimeMillis() - GuildLimits.RESULT_REPLAY_WINDOW_MS) {
            // 它的去重行可能已经按保留期清掉，分不清是不是重复的一份，再结一遍会重复发奖
            LOG.error("[guild-activity] battle result dropped, it finished before the replay window and its settlement record may already be purged battle={} finished_at_ms={}",
                    Long.toUnsignedString(event.getBattleId()), finishedAtMs);
            return false;
        }
        return settle(event);
    }
}
