package com.game.guild;

import com.game.common.deadline.Deadline;
import com.game.common.workshard.WorkShard;
import com.game.discovery.workshard.GaugeFreshness;
import com.game.guild.store.BackgroundTx;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 四个「欠着没做完」的行数，由周期收尾刷新（告警依据，基线 deploy/k8s/asset-channel-alerts.yaml）：前三个长期不归零说明有玩家一直没拿到东西。
 *
 * <p>每个副本报的都是同一个全表数字，告警规则取 {@code max}，不能相加。最多数到 {@value #CAP} 行，够判断「积压了」；某一项读失败时保留上次的值，
 * 不能报成 0 把正在响的告警压掉；一直读不出来由 {@link GaugeFreshness} 报。
 */
final class GuildBacklogGauges {

    private static final Logger log = LoggerFactory.getLogger(GuildBacklogGauges.class);

    static final int CAP = 10_000;
    /** 试炼开打后多久还没有战报就算逾期：战斗上限 5 分钟，加上战报投递与补查的余量（基线同值）。 */
    static final long TRIAL_RESULT_OVERDUE_MS = 420_000L;

    private static final WorkShard.SqlFilter EVERY_SHARD = WorkShard.allShardsColumnFilter("work_shard");
    static final String TRIAL_RESULT_OVERDUE = "SELECT COUNT(*) FROM (SELECT 1 FROM guild_trial_battle WHERE " + EVERY_SHARD.sql()
            + " AND state = 1 AND created_ms < ? LIMIT " + CAP + ") AS capped";
    static final String TRIAL_OWED = "SELECT COUNT(*) FROM (SELECT 1 FROM guild_activity_reward_owed WHERE " + EVERY_SHARD.sql()
            + " AND status = 0 LIMIT " + CAP + ") AS capped";
    static final String WAR_CREDIT_OWED = "SELECT COUNT(*) FROM (SELECT 1 FROM guild_war_credit_owed LIMIT " + CAP + ") AS capped";
    static final String EMBLEM_REFUND_OWED = "SELECT COUNT(*) FROM (SELECT 1 FROM guild_emblem_refund_owed LIMIT " + CAP + ") AS capped";

    private static final Duration STALE_AFTER = Duration.ofMinutes(10);

    private final BackgroundTx tx;
    private final GaugeFreshness trialResultOverdueFreshness;
    private final GaugeFreshness trialOwedFreshness;
    private final GaugeFreshness warCreditOwedFreshness;
    private final GaugeFreshness emblemRefundOwedFreshness;
    private final AtomicLong trialResultOverdue = new AtomicLong();
    private final AtomicLong trialOwed = new AtomicLong();
    private final AtomicLong warCreditOwed = new AtomicLong();
    private final AtomicLong emblemRefundOwed = new AtomicLong();

    GuildBacklogGauges(BackgroundTx tx, MeterRegistry registry) {
        this.tx = tx;
        trialResultOverdueFreshness = GaugeFreshness.expect(registry, "guild.trial_result_overdue", STALE_AFTER);
        trialOwedFreshness = GaugeFreshness.expect(registry, "guild.trial_owed_rows", STALE_AFTER);
        warCreditOwedFreshness = GaugeFreshness.expect(registry, "guild.war_credit_owed_rows", STALE_AFTER);
        emblemRefundOwedFreshness = GaugeFreshness.expect(registry, "guild.asset_emblem_refund_owed_rows", STALE_AFTER);
        Gauge.builder("game.guild.trial.result.overdue", trialResultOverdue, AtomicLong::get)
                .description("Guild trials started more than 7 minutes ago that still have no settled result, capped at 10000; "
                        + "every replica reports the same total, so aggregate with max")
                .register(registry);
        Gauge.builder("game.guild.trial.owed.rows", trialOwed, AtomicLong::get)
                .description("Guild trial rewards not yet turned into asset operations, capped at 10000; aggregate with max")
                .register(registry);
        Gauge.builder("game.guild.war.credit.owed.rows", warCreditOwed, AtomicLong::get)
                .description("Guild war credits not yet turned into asset operations, capped at 10000; aggregate with max")
                .register(registry);
        Gauge.builder("game.guild.asset.emblem.refund.owed.rows", emblemRefundOwed, AtomicLong::get)
                .description("Emblem purchases charged but not unlocked whose refund is not yet queued, capped at 10000; aggregate with max")
                .register(registry);
    }

    /** 重数四项（阻塞），一项失败不影响其余。 */
    void refresh(long nowMs, Deadline deadline) {
        refresh(trialResultOverdue, trialResultOverdueFreshness, deadline, TRIAL_RESULT_OVERDUE,
                EVERY_SHARD.argsThen(nowMs - TRIAL_RESULT_OVERDUE_MS));
        refresh(trialOwed, trialOwedFreshness, deadline, TRIAL_OWED, EVERY_SHARD.argsThen());
        refresh(warCreditOwed, warCreditOwedFreshness, deadline, WAR_CREDIT_OWED);
        refresh(emblemRefundOwed, emblemRefundOwedFreshness, deadline, EMBLEM_REFUND_OWED);
    }

    private void refresh(AtomicLong gauge, GaugeFreshness freshness, Deadline deadline, String sql, Object... args) {
        try {
            gauge.set(tx.autocommit(deadline, db -> db.count(sql, args)));
            freshness.refreshed();
        } catch (RuntimeException e) {
            log.warn("[guild-sweep] backlog count failed, keeping the previous value: {}: {}", sql, e.toString());
        }
    }
}
