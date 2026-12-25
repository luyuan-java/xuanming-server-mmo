package com.game.guild.war;

import static com.game.guild.war.GuildWarH2.DAY;
import static com.game.guild.war.GuildWarH2.GUILD_A;
import static com.game.guild.war.GuildWarH2.GUILD_B;
import static com.game.guild.war.GuildWarH2.NOW;
import static org.assertj.core.api.Assertions.assertThat;

import com.game.api.proto.AssetStream;
import com.game.guild.asset.AssetOp;
import com.game.guild.rules.GuildLimits;
import com.game.guild.war.GuildWarH2.Fight;
import com.game.guild.war.GuildWarStore.BountyHeld;
import com.game.guild.war.GuildWarStore.BountyRow;
import com.game.guild.war.GuildWarStore.CreditFenceState;
import com.game.guild.war.GuildWarStore.ExpireBountyResult;
import com.game.guild.war.GuildWarStore.RoleFence;
import com.game.guild.war.GuildWarStore.SettleInput;
import com.game.guild.war.GuildWarStore.SettleResult;
import com.game.proto.TransactionType;
import com.game.proto.eBattleOutcome;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * 待入账与清理的真 SQL（H2）：谁的那一份此刻入不了账，只记他那一笔、挡不住同局其他人，之后由后台按原指令号补上；
 * 终态追杀令与对局去重行按保留期清。
 */
final class GuildWarCreditOwedAndPurgeTest {

    private static final int CREDIT = AssetStream.ASSET_STREAM_GUILD_CREDIT_VALUE;
    private static final long EXPIRES = NOW + 86_400_000L;

    private final GuildWarH2 war = new GuildWarH2();
    private final GuildWarStore store = war.store;

    @AfterEach
    void close() throws SQLException {
        war.close();
    }

    private BountyRow bounty(long bountyId) throws SQLException {
        return store.getBounty(bountyId).orElseThrow();
    }

    private long owedOpId(long playerId) {
        return war.db.number("SELECT op_id FROM guild_war_credit_owed WHERE player_id = ?", playerId);
    }

    private List<AssetOp> convert(long nowMs) throws SQLException {
        return store.convertCreditOwed(10, nowMs, nowMs + 10_000, () -> 5L);
    }

    @Test
    void 护栏_在世的可入账_过户挂牌中的先记着_已注销的不写() throws SQLException {
        war.freeze(102);
        war.deleteRole(202);
        try (Connection c = war.db.source.getConnection()) {
            assertThat(RoleFence.PLAYER_TABLE.classifyInTx(c, 101)).isEqualTo(CreditFenceState.NORMAL);
            assertThat(RoleFence.PLAYER_TABLE.classifyInTx(c, 102)).isEqualTo(CreditFenceState.FROZEN);
            assertThat(RoleFence.PLAYER_TABLE.classifyInTx(c, 202)).isEqualTo(CreditFenceState.DELETED);
        }
    }

    @Test
    void 一局里有人入不了账_只把他那一笔记成待入账_已注销的什么都不写() throws SQLException {
        war.fillWindow(102, CREDIT);
        war.freeze(201);
        war.deleteRole(202);
        Fight fight = war.fight(7001);
        fight.attackers = List.of(101L, 102L);
        fight.defenders = List.of(201L, 202L);
        SettleInput input = fight.input();

        SettleResult result = store.settleBattle(input);

        assertThat(result.createdOps()).extracting(AssetOp::playerId).containsExactly(101L);
        assertThat(result.owedCredits()).isEqualTo(2);
        assertThat(result.frozenPlayers()).containsExactly(201L);
        assertThat(result.removedPlayers()).containsExactly(202L);
        for (long playerId : new long[] {102, 201}) {
            long mintedOpId = input.credits().stream().filter(credit -> credit.playerId() == playerId).findFirst().orElseThrow().opId();
            assertThat(owedOpId(playerId)).as("用的是事先发好的指令号").isEqualTo(mintedOpId);
        }
        assertThat(war.contribution(GUILD_A, 102)).as("帮贡就在本库，当场给").isEqualTo(80);
        assertThat(war.contribution(GUILD_B, 202)).isZero();
        assertThat(store.countOwedCredits(202)).isZero();
        assertThat(war.db.number("SELECT COUNT(*) FROM guild_war_player_state WHERE player_id = 202")).isZero();
    }

    @Test
    void 待入账按原指令号补上且只补一次_还冻结着的五秒后再看_已注销的清掉() throws Exception {
        war.fillWindow(102, CREDIT);
        war.freeze(201);
        war.freeze(202);
        Fight fight = war.fight(7001);
        fight.attackers = List.of(101L, 102L);
        fight.defenders = List.of(201L, 202L);
        fight.settle();
        long opId = owedOpId(102);
        assertThat(convert(NOW)).as("一个都还入不了账").isEmpty();

        war.clearWindow(102);
        war.deleteRole(202);
        war.db.update("UPDATE player SET trade_listing_id = 0 WHERE player_id = 201");
        assertThat(convert(NOW + 4_999)).as("没到下一次尝试的时刻").isEmpty();
        assertThat(convert(NOW + 5_000)).extracting(AssetOp::playerId).containsExactlyInAnyOrder(102L, 201L);
        assertThat(war.silverOfOp(opId)).isEqualTo(3_000);
        assertThat(war.db.op(opId).getTxType()).isEqualTo(TransactionType.TX_GUILD_WAR_REWARD_VALUE);
        assertThat(war.db.count("guild_war_credit_owed")).as("注销的那笔没处给，一起清掉").isZero();
        assertThat(convert(NOW + 60_000)).isEmpty();
    }

    @Test
    void 领赏人已注销_追杀令原样留给下一名猎手_这一局照常结() throws SQLException {
        war.activeBounty(601, 102, 201);
        war.deleteRole(101);
        SettleResult result = war.hunt(7001, 601, 101, 201, eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN).settle();
        assertThat(result.settled()).isTrue();
        assertThat(result.held()).isEqualTo(BountyHeld.RECIPIENT_REMOVED);
        assertThat(result.heldPlayerId()).isEqualTo(101);
        assertThat(bounty(601).status()).isEqualTo(2);
        assertThat(store.bountyPayoutsToday(101, DAY)).isZero();
    }

    @Test
    void 到期退款_发布者满窗就先记着_已注销的退无可退_单子都照样收掉() throws SQLException {
        war.activeBounty(601, 102, 201);
        war.activeBounty(602, 101, 202);
        war.fillWindow(102, CREDIT);
        war.deleteRole(101);

        ExpireBountyResult owed = store.expireBounty(bounty(601), 880_001, GuildWarH2::silver, GuildWarH2.lease(EXPIRES), EXPIRES);
        assertThat(owed.expired()).isTrue();
        assertThat(owed.refundOp()).isNull();
        assertThat(owedOpId(102)).isEqualTo(880_001);
        assertThat(war.db.number("SELECT tx_type FROM guild_war_credit_owed WHERE player_id = 102"))
                .isEqualTo(TransactionType.TX_GUILD_BOUNTY_REFUND_VALUE);

        ExpireBountyResult abandoned = store.expireBounty(bounty(602), 880_002, GuildWarH2::silver, GuildWarH2.lease(EXPIRES), EXPIRES);
        assertThat(abandoned.refundAbandoned()).isTrue();
        assertThat(store.countOwedCredits(101)).isZero();
        assertThat(List.of(bounty(601).status(), bounty(602).status())).containsExactly(5, 5);
    }

    @Test
    void 清理追杀令_终态过期满三十天才删_没了结的不碰() throws SQLException {
        war.activeBounty(601, 102, 201);
        war.activeBounty(602, 101, 202);
        war.db.update("UPDATE guild_war_bounty SET status = 5 WHERE bounty_id = 602");
        long keptUntil = EXPIRES + GuildWarStore.TERMINAL_BOUNTY_RETENTION_MS;
        assertThat(store.purgeTerminalBounties(keptUntil, 100)).isZero();
        assertThat(store.purgeTerminalBounties(keptUntil + 1, 100)).isEqualTo(1);
        assertThat(store.getBounty(602)).isEmpty();
        assertThat(store.getBounty(601)).isPresent();
    }

    @Test
    void 清理对局去重行_留得比结算入口的重放窗长() throws SQLException {
        assertThat(GuildLimits.SETTLED_ROW_RETENTION_MS).isGreaterThan(GuildLimits.RESULT_REPLAY_WINDOW_MS);
        war.fight(7001).settle();
        Fight later = war.fight(7002);
        later.endedMs = NOW + 1;
        later.settle();
        war.db.update("INSERT INTO guild_jianghu_grudge_applied(battle_id, applied_ms) VALUES (9001, ?)", NOW);
        long keptUntil = NOW + GuildLimits.SETTLED_ROW_RETENTION_MS;
        assertThat(store.purgeSettledRows(keptUntil, 10)).isZero();
        assertThat(store.purgeSettledRows(keptUntil + 1, 10)).isEqualTo(2);
        assertThat(store.getBattle(7001)).isEmpty();
        assertThat(store.getBattle(7002)).isPresent();
    }
}
