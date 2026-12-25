package com.game.robot.scenario;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.robot.scenario.AlertRuleMetricsTest.Expression;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * 告警直接读的 gauge 停更了，要有人知道（扫描仓库文件；同主仓 {@code tools/scripts/tests/alert_reading_freshness_test.py}）。
 *
 * <p>有些 gauge 由后台循环隔一阵查一次库算出来。循环停了、没有副本当选、或每次查库都失败时，它停在旧值或 0 上，读它的告警从此不响。
 * 红了先看那个 gauge 是谁写的：
 * <ul>
 *   <li>值本身是时刻、规则拿 {@code time()} 去减它的：停更之后自己会变老，不会走到这里；</li>
 *   <li>抓取时现算、状态一变就写、启动时写死的 → 加进 {@link #LIVE}；</li>
 *   <li>后台循环隔一阵算一次的 → 用 {@code GaugeFreshness} 登记并在算成功之后记一次，读数名写进 {@link #REFRESHED}；</li>
 *   <li>已经有规则专门看着那次读取的 → 规则名写进 {@link #WATCHED}。</li>
 * </ul>
 * shortcut: 只核「登记了没有」，不核归类对不对；把后台循环算的数写进 LIVE 看不出来，加之前照着写它的代码核一遍。
 */
class AlertReadingFreshnessTest {

    private static final Pattern LIVE = Pattern.compile("(battle|gate)_.+"
            // 场景进程的内存状态
            + "|game_scene_(channels|players|node_identity|gain_block_sync_age_seconds|final_save_.+|inbox_.+)"
            + "|game_battle_sql_outcome_stuck_rooms|game_sql_pool_(active|max)|game_workshard_owned_shards|game_killswitch_rules"
            + "|game_data_(kafka_consumer_up|kafka_consumer_held_partitions|ops_fence_held)|game_player_store_audit_outbox_paused"
            + "|game_match_(lease_lost|rating_consumer_paused)|game_(guild|trade)_assetop_wake_subscribed_shards"
            + "|game_gateway_(queue_dispatcher_leader|zone_health_snapshot_age_seconds)"
            // 起循环时写死的阈值
            + "|game_loop_stall_threshold_seconds|game_gauge_refresh_max_age_seconds|game_data_retention_keep_seconds");

    /** gauge → {@code GaugeFreshness} 的读数名，停更由 GameGaugeReadingStale 报。 */
    private static final Map<String, String> REFRESHED = Map.ofEntries(
            Map.entry("game_chat_world_platform_recheck_lag_seconds", "chat.platform_recheck_lag"),
            Map.entry("game_guild_asset_emblem_refund_owed_rows", "guild.asset_emblem_refund_owed_rows"),
            Map.entry("game_guild_assetop_pending_oldest_age_seconds", "guild.assetop_pending_age"),
            Map.entry("game_guild_assetop_pending_rows", "guild.assetop_pending_age"),
            Map.entry("game_guild_trial_owed_rows", "guild.trial_owed_rows"),
            Map.entry("game_guild_trial_result_overdue", "guild.trial_result_overdue"),
            Map.entry("game_guild_war_credit_owed_rows", "guild.war_credit_owed_rows"),
            Map.entry("game_inbox_delivered_unacked_oldest_seconds", "inbox.scan_gauges"),
            Map.entry("game_inbox_delivered_unacked_stale", "inbox.scan_gauges"),
            Map.entry("game_inbox_max_delivery_count", "inbox.scan_gauges"),
            Map.entry("game_inbox_notify_backlog", "inbox.scan_gauges"),
            Map.entry("game_inbox_oldest_open_age_seconds", "inbox.scan_gauges"),
            Map.entry("game_mail_assetop_pending_oldest_age_seconds", "mail.assetop_pending_age"),
            Map.entry("game_match_battle_nodes", "match.battle_nodes"),
            Map.entry("game_match_deadline_abort_overdue_formations", "match.expired_formations"),
            Map.entry("game_match_expired_stranded_formations", "match.expired_formations"),
            Map.entry("game_match_outcome_outbox_oldest_pending_age_seconds", "match.outcome_outbox_backlog"),
            Map.entry("game_player_store_audit_outbox_oldest_age_seconds", "data.audit_outbox_age"),
            Map.entry("game_trade_assetop_pending_oldest_age_seconds", "trade.assetop_pending_age"),
            Map.entry("payment_finalize_oldest_pending_seconds", "payment.finalize_oldest_pending"),
            Map.entry("payment_mall_oldest_pending_seconds", "payment.mall_oldest_pending"));

    /** gauge → 专门看着那次读取的规则。 */
    private static final Map<String, String> WATCHED = Map.ofEntries(
            Map.entry("game_content_guard_lexicon_version", "ContentGuardLexiconLoadFailing"),
            Map.entry("game_gateway_zone_gate_problems", "GameZoneHealthProbeStale"),
            Map.entry("game_gateway_zones_accepting_new_players", "GameZoneHealthProbeStale"),
            Map.entry("game_gateway_zones_open", "GameZoneHealthProbeStale"),
            Map.entry("game_kafka_group_commit_stall_seconds", "KafkaConsumerGroupProbeBlind"),
            Map.entry("game_kafka_group_lag", "KafkaConsumerGroupProbeBlind"),
            Map.entry("game_kafka_group_max_partition_lag", "KafkaConsumerGroupProbeBlind"),
            Map.entry("game_kafka_group_retention_gap_lowerbound", "KafkaConsumerGroupProbeBlind"),
            // 读失败的那一轮不算跑完
            Map.entry("game_login_account_deletion_oldest_removal_age_seconds", "GameLoopStalled"),
            Map.entry("game_login_account_deletion_overdue", "GameLoopStalled"),
            // 按内存里的副本名单算，不读库；不更新只有那一轮没跑这一种
            Map.entry("game_match_pool_segments_owned", "GameLoopStalled"),
            Map.entry("game_match_retention_overdue_age_seconds", "MatchRetentionPurgeFailing"),
            Map.entry("game_rank_reward_due_delay_seconds", "RankRewardScanFailing"),
            Map.entry("game_scene_manager_rebalance_pending", "SceneManagerWorldTickFailing"),
            Map.entry("game_scene_manager_world_channels", "SceneManagerWorldTickFailing"),
            Map.entry("game_scene_manager_world_leader_zones", "SceneManagerWorldTickFailing"),
            Map.entry("game_scene_manager_world_nodes", "SceneManagerWorldTickFailing"));

    private static final Pattern OURS = Pattern.compile("\\b(?:game|gate|battle|payment)_[a-z0-9_]+\\b");
    private static final Pattern COUNTED = Pattern.compile("\\b(?:rate|irate|increase|delta|deriv|changes|resets)\\(\\s*(\\w+)");
    private static final Pattern MOMENT = Pattern.compile("time\\(\\)\\s*-\\s*(?:(?:max|min)\\s*(?:by\\s*\\([^)]*\\)\\s*)?\\(\\s*)?(\\w+)");
    private static final Pattern REGISTERED = Pattern.compile("GaugeFreshness\\s*\\.\\s*expect\\(\\s*\\w+,\\s*\"([^\"]+)\"");

    @Test
    void 每条告警直接读的gauge_停更了都有人知道() throws IOException {
        Path root = Files.isDirectory(Path.of("../deploy/k8s")) ? Path.of("..") : Path.of(".");
        Assumptions.assumeTrue(Files.isDirectory(root.resolve("deploy/k8s")), "找不到仓库根（单独构建 game-robot）");
        List<Expression> rules = new ArrayList<>();
        try (Stream<Path> files = Files.list(root.resolve("deploy/k8s"))) {
            for (Path file : files.filter(f -> f.toString().endsWith("-alerts.yaml")).toList()) {
                rules.addAll(AlertRuleMetricsTest.expressions(file.getFileName().toString(), Files.readString(file, StandardCharsets.UTF_8)));
            }
        }
        Set<String> alerts = new HashSet<>();
        Set<String> read = new TreeSet<>();
        for (Expression rule : rules) {
            alerts.add(rule.alert());
            read.addAll(readDirectly(rule.text()));
        }
        assertThat(read).as("扫到了直接读的 gauge").hasSizeGreaterThan(40);

        assertThat(read.stream().filter(gauge -> !LIVE.matcher(gauge).matches() && !REFRESHED.containsKey(gauge) && !WATCHED.containsKey(gauge)))
                .as("这些 gauge 停更了没人知道，怎么归类见本类注释").isEmpty();
        assertThat(read).as("登记了却没有告警在读，删掉这一行").containsAll(REFRESHED.keySet()).containsAll(WATCHED.keySet());
        assertThat(alerts).contains("GameGaugeReadingStale").containsAll(WATCHED.values());

        Set<String> registered = new TreeSet<>();
        AlertRuleMetricsTest.mainSources(root).values().forEach(source -> {
            Matcher reading = REGISTERED.matcher(source);
            while (reading.find()) {
                registered.add(reading.group(1));
            }
        });
        assertThat(registered).as("登记停更期限的读数与上表一一对应").containsExactlyInAnyOrderElementsOf(new TreeSet<>(REFRESHED.values()));
    }

    @Test
    void 只算直接拿值来比的() {
        assertThat(readDirectly("""
                sum by (namespace) (increase(game_x_total{kind="battle_lock_unknown"}[5m])) > 0
                or sum by (namespace) (game_x_total unless game_x_total offset 5m) > 0
                or time() - max by (namespace) (game_x_last_success_seconds) > on (namespace) max by (namespace) (game_x_limit_seconds)
                """)).containsExactly("game_x_limit_seconds");
    }

    /** 式子里直接拿值来比的本项目指标；被 rate / increase 等包住的计数、被 time() 减的时刻不算。 */
    private static Set<String> readDirectly(String expr) {
        Set<String> skipped = new HashSet<>();
        for (Pattern pattern : List.of(COUNTED, MOMENT)) {
            Matcher matcher = pattern.matcher(expr);
            while (matcher.find()) {
                skipped.add(matcher.group(1));
            }
        }
        Set<String> names = new TreeSet<>();
        Matcher name = OURS.matcher(expr.replaceAll("\\{[^}]*}", " "));
        while (name.find()) {
            if (!skipped.contains(name.group())) {
                names.add(name.group());
            }
        }
        return names;
    }
}
