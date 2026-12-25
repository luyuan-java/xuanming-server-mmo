package com.game.guild.jianghu;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.Mockito.mock;

import com.game.api.proto.ClientCall;
import com.game.api.proto.ClientReply;
import com.game.api.proto.SessionContext;
import com.game.common.deadline.Deadline;
import com.game.common.workshard.WorkShard;
import com.game.contract.MessageIdRegistry;
import com.game.guild.activity.GuildActivityService;
import com.game.guild.dispatch.GuildDispatcher;
import com.game.guild.dispatch.GuildMethods;
import com.game.guild.jianghu.GuildJianghuGrudgeService.GuildSide;
import com.game.guild.metrics.GuildMetrics;
import com.game.guild.rules.GuildTips;
import com.game.guild.service.GuildEconomyService;
import com.game.guild.service.GuildManageService;
import com.game.guild.service.GuildRankService;
import com.game.guild.service.GuildService;
import com.game.guild.store.GuildH2;
import com.game.guild.war.GuildWarService;
import com.game.proto.JianghuDuelBattleContext;
import com.game.proto.contracts.kafka.BattleResultEvent;
import com.game.proto.eBattleOutcome;
import com.game.proto.guild.GetGuildJianghuGrudgeWallResponse;
import com.game.proto.guild.GuildJianghuGrudgeRecordView;
import com.game.proto.guild.GuildJianghuRivalSummaryView;
import com.game.proto.match.MatchMode;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** 帮派生死状恩怨墙：生产那段 SQL 跑在 {@link GuildH2} 上。 */
final class GuildJianghuGrudgeServiceTest {

    private static final long GUILD_A = 100L;
    private static final long GUILD_B = 200L;
    private static final long MEMBER_OF_A = 1001L;
    private static final long OUTSIDER = 9999L;

    private final GuildH2 db = new GuildH2();
    private final GuildJianghuGrudgeService service = new GuildJianghuGrudgeService(db.tx(), db.backgroundTx(),
            (playerId, deadline) -> playerId == MEMBER_OF_A ? GUILD_A : 0L);

    @AfterEach
    void close() throws Exception {
        db.close();
    }

    private static BattleResultEvent.Builder duel(long battleId, long guildA, long guildB, eBattleOutcome outcome, long finishedMs) {
        return BattleResultEvent.newBuilder()
                .setBattleId(battleId)
                .setMatchMode(MatchMode.MATCH_MODE_JIANGHU_DUEL_VALUE)
                .setOutcome(outcome)
                .setTotalRounds(6)
                .setFinishedAtMs(finishedMs)
                .setJianghuDuelContext(JianghuDuelBattleContext.newBuilder()
                        .setSideAGuildId(guildA).setSideAGuildName("guild-" + guildA)
                        .setSideBGuildId(guildB).setSideBGuildName("guild-" + guildB)
                        .setWritTier(2).setTeamSize(3)
                        .setChallengerCaptainName("challenger").setTargetCaptainName("target"));
    }

    private boolean settle(BattleResultEvent.Builder event) {
        return service.recordDuelResult(event.build());
    }

    private GetGuildJianghuGrudgeWallResponse wall(long playerId) {
        return service.getWallForPlayer(playerId, Deadline.after(5_000));
    }

    @Test
    void 散人混编_同帮切磋_没打完_作废_别的模式都不上墙() {
        assertThat(settle(duel(1, 0, GUILD_B, eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN, 1_000))).isFalse();
        assertThat(settle(duel(2, GUILD_A, 0, eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN, 1_000))).isFalse();
        assertThat(settle(duel(3, GUILD_A, GUILD_A, eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN, 1_000))).isFalse();
        assertThat(settle(duel(4, GUILD_A, GUILD_B, eBattleOutcome.BATTLE_OUTCOME_VOID, 1_000))).isFalse();
        assertThat(settle(duel(5, GUILD_A, GUILD_B, eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN, 1_000).setTotalRounds(0))).isFalse();
        assertThat(settle(duel(6, GUILD_A, GUILD_B, eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN, 1_000).setMatchMode(0))).isFalse();
        assertThat(settle(duel(0, GUILD_A, GUILD_B, eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN, 1_000))).isFalse();

        assertThat(db.count("guild_jianghu_grudge_applied")).isZero();
        assertThat(db.count("guild_jianghu_rival_summary")).isZero();
    }

    @Test
    void 两帮按无符号帮会号升序写_三张表按锁序走() {
        long high = 0x8000_0000_0000_0001L;
        assertThat(GuildJianghuGrudgeService.sidesOf(duel(1, high, GUILD_A, eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN, 1_000).build()))
                .extracting(GuildSide::guildId, GuildSide::rivalId, GuildSide::outcome, GuildSide::ourCaptain)
                .containsExactly(tuple(GUILD_A, high, 2, "target"), tuple(high, GUILD_A, 1, "challenger"));

        db.statements.clear();
        assertThat(settle(duel(1, high, GUILD_A, eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN, 1_000))).isTrue();
        assertThat(db.statements.stream().filter(sql -> sql.startsWith("INSERT INTO ")).map(sql -> sql.split(" ")[2]))
                .containsExactly("guild_jianghu_rival_summary", "guild_jianghu_rival_summary",
                        "guild_jianghu_grudge_record", "guild_jianghu_grudge_record", "guild_jianghu_grudge_applied");
        assertThat(db.number("SELECT work_shard FROM guild_jianghu_grudge_applied WHERE battle_id = 1")).isEqualTo(WorkShard.shardOf(1L));
    }

    @Test
    void 胜负平各记各的_墙上新的在前_两帮的面相反() {
        assertThat(settle(duel(11, GUILD_A, GUILD_B, eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN, 3_000))).isTrue();
        assertThat(settle(duel(12, GUILD_B, GUILD_A, eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN, 1_000))).isTrue();
        assertThat(settle(duel(13, GUILD_A, GUILD_B, eBattleOutcome.BATTLE_OUTCOME_DRAW, 2_000))).isTrue();
        assertThat(settle(duel(14, 300, GUILD_A, eBattleOutcome.BATTLE_OUTCOME_SIDE_B_WIN, 4_000))).isTrue();

        GetGuildJianghuGrudgeWallResponse wall = wall(MEMBER_OF_A);
        assertThat(wall.getGuildId()).isEqualTo(GUILD_A);
        assertThat(wall.getRivalsList())
                .extracting(GuildJianghuRivalSummaryView::getRivalGuildId, GuildJianghuRivalSummaryView::getRivalGuildName,
                        GuildJianghuRivalSummaryView::getWins, GuildJianghuRivalSummaryView::getLosses,
                        GuildJianghuRivalSummaryView::getDraws, GuildJianghuRivalSummaryView::getLastBattleMs)
                .containsExactly(tuple(300L, "guild-300", 1, 0, 0, 4_000L), tuple(GUILD_B, "guild-200", 1, 1, 1, 3_000L));
        assertThat(wall.getRecentRecordsList())
                .extracting(GuildJianghuGrudgeRecordView::getBattleId, GuildJianghuGrudgeRecordView::getOutcomeForGuild,
                        GuildJianghuGrudgeRecordView::getOurCaptainName, GuildJianghuGrudgeRecordView::getRivalCaptainName)
                .containsExactly(tuple(14L, 1, "target", "challenger"), tuple(11L, 1, "challenger", "target"),
                        tuple(13L, 3, "challenger", "target"), tuple(12L, 2, "target", "challenger"));
        assertThat(wall.getRecentRecords(1).getWritTier()).isEqualTo(2);
        assertThat(wall.getRecentRecords(1).getTeamSize()).isEqualTo(3);
        assertThat(wall.getRecentRecords(1).getTotalRounds()).isEqualTo(6);
        assertThat(db.number("SELECT losses FROM guild_jianghu_rival_summary WHERE guild_id = 200 AND rival_guild_id = 100")).isEqualTo(1);
    }

    @Test
    void 每帮只留最近20场_被裁掉的那一局重投也不再算一遍() {
        assertThat(settle(duel(1, GUILD_A, GUILD_B, eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN, 1_000))).isTrue();
        assertThat(settle(duel(1, GUILD_A, GUILD_B, eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN, 1_000))).isFalse();
        for (int i = 1; i <= GuildJianghuGrudgeService.MAX_WALL_RECORDS + 1; i++) {
            assertThat(settle(duel(1 + i, GUILD_A, GUILD_B, eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN, 1_000 + i * 1_000L))).isTrue();
        }
        assertThat(wall(MEMBER_OF_A).getRecentRecordsList()).hasSize(GuildJianghuGrudgeService.MAX_WALL_RECORDS)
                .noneMatch(row -> row.getBattleId() == 1);

        assertThat(settle(duel(1, GUILD_A, GUILD_B, eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN, 1_000))).isFalse();

        assertThat(wall(MEMBER_OF_A).getRivals(0).getWins()).isEqualTo(GuildJianghuGrudgeService.MAX_WALL_RECORDS + 2);
        assertThat(db.count("guild_jianghu_grudge_record")).isEqualTo(2L * GuildJianghuGrudgeService.MAX_WALL_RECORDS);
    }

    @Test
    void 同一局的另一笔先写进去了_整笔回滚_汇总不多算() {
        // 预检读不到闸门行、插战绩行才撞上：另一笔是在预检之后提交的
        db.update("INSERT INTO guild_jianghu_grudge_record (guild_id, battle_id, finished_ms) VALUES (?, ?, ?)", GUILD_B, 7L, 1_000L);

        assertThat(settle(duel(7, GUILD_A, GUILD_B, eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN, 1_000))).isFalse();

        assertThat(db.count("guild_jianghu_rival_summary")).isZero();
        assertThat(db.count("guild_jianghu_grudge_record")).isEqualTo(1);
        assertThat(db.count("guild_jianghu_grudge_applied")).isZero();
    }

    @Test
    void 消息547进到恩怨墙_不在帮的人什么都看不到() throws Exception {
        assertThat(settle(duel(1, GUILD_A, GUILD_B, eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN, 1_000))).isTrue();
        MessageIdRegistry registry = MessageIdRegistry.loadFromClasspath();
        GuildDispatcher dispatcher = new GuildDispatcher(registry, mock(GuildService.class), mock(GuildManageService.class),
                mock(GuildRankService.class), mock(GuildEconomyService.class), mock(GuildActivityService.class), mock(GuildWarService.class),
                service, Runnable::run, new GuildMetrics(new SimpleMeterRegistry()), 3_500);
        ClientCall.Builder call = ClientCall.newBuilder()
                .setMessageId(registry.requireId(GuildMethods.SERVICE, GuildMethods.GET_GUILD_JIANGHU_GRUDGE_WALL));

        ClientReply member = dispatcher.dispatch(call.setSession(SessionContext.newBuilder().setPlayerId(MEMBER_OF_A)).build()).join();
        assertThat(GetGuildJianghuGrudgeWallResponse.parseFrom(member.getBody()).getRecentRecordsList()).hasSize(1);

        ClientReply outsider = dispatcher.dispatch(call.setSession(SessionContext.newBuilder().setPlayerId(OUTSIDER)).build()).join();
        GetGuildJianghuGrudgeWallResponse refused = GetGuildJianghuGrudgeWallResponse.parseFrom(outsider.getBody());
        assertThat(refused.getErrorMessage().getId()).isEqualTo(GuildTips.NOT_IN_GUILD);
        assertThat(refused.getRecentRecordsList()).isEmpty();
    }
}
