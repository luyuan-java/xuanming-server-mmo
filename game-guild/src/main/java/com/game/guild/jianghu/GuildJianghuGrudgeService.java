package com.game.guild.jianghu;

import com.game.common.deadline.Deadline;
import com.game.common.workshard.WorkShard;
import com.game.guild.rules.GuildLimits;
import com.game.guild.rules.GuildTip;
import com.game.guild.store.BackgroundTx;
import com.game.guild.store.GuildJdbc;
import com.game.guild.store.GuildSqlErrors;
import com.game.guild.store.GuildTx;
import com.game.proto.JianghuDuelBattleContext;
import com.game.proto.contracts.kafka.BattleResultEvent;
import com.game.proto.guild.GetGuildJianghuGrudgeWallResponse;
import com.game.proto.guild.GuildJianghuGrudgeRecordView;
import com.game.proto.guild.GuildJianghuRivalSummaryView;
import com.game.proto.match.MatchMode;
import java.sql.SQLException;
import java.util.List;

/**
 * 帮派生死状恩怨墙（基线 Go {@code go/guild/internal/data/jianghu_grudge_repo.go} 与 {@code go/guild/internal/logic/jianghu_grudge_logic.go}）。
 *
 * <p>只记两支不同帮会的纯同帮小队正常打完的天墉生死状对局。一局在一个事务里写三张表，表锁序 20 {@code guild_jianghu_rival_summary} →
 * 21 {@code guild_jianghu_grudge_record} → 23 {@code guild_jianghu_grudge_applied}，每张表内按无符号 {@code guild_id} 升序，两帮并发结算不会互等。
 * 去重只认 {@code guild_jianghu_grudge_applied}：战绩行每帮只留最近 {@value #MAX_WALL_RECORDS} 场，被裁掉之后重投的旧结果查不到它；
 * 闸门行比战果重放窗多留一天，由 {@code GuildWarStore.purgeSettledRows} 清。
 */
public final class GuildJianghuGrudgeService {

    public static final int MAX_WALL_RECORDS = 20;
    /** 一次裁剪至多删这么多行；每局只多出一行，正常只会删一行。 */
    private static final int TRIM_BATCH = 100;
    private static final long SETTLE_BUDGET_MS = 3_500L;

    // guild_jianghu_grudge_record.outcome_for_guild 与客户端应答里的取值
    private static final int WIN = 1;
    private static final int LOSS = 2;
    private static final int DRAW = 3;

    /** 玩家当前所在的帮会，0 = 不在任何帮会。 */
    @FunctionalInterface
    public interface MemberGuildLookup {
        long playerGuildId(long playerId, Deadline deadline);
    }

    /** 一局在其中一个帮眼里的样子。 */
    record GuildSide(long guildId, long rivalId, String rivalName, int outcome, String ourCaptain, String rivalCaptain) {
    }

    /** 这一局已经入过账，整笔回滚。 */
    private static final class AlreadyApplied extends RuntimeException {
        AlreadyApplied() {
            super("jianghu duel already applied", null, false, false);
        }
    }

    private final GuildTx reads;
    private final BackgroundTx writes;
    private final MemberGuildLookup members;

    public GuildJianghuGrudgeService(GuildTx reads, BackgroundTx writes, MemberGuildLookup members) {
        this.reads = reads;
        this.writes = writes;
        this.members = members;
    }

    /** 记一局。重复投递与不上墙的局都不写，返回 false；读写失败抛异常，由消费侧重投。 */
    public boolean recordDuelResult(BattleResultEvent ev) {
        List<GuildSide> sides = sidesOf(ev);
        if (sides.isEmpty()) {
            return false;
        }
        long battleId = ev.getBattleId();
        try {
            return writes.run(BackgroundTx.Op.JIANGHU_GRUDGE, Deadline.after(SETTLE_BUDGET_MS), GuildLimits.BACKGROUND_TX_ATTEMPTS, tx -> {
                // 不加锁的预检：重复投递不必先把两帮的汇总行锁一遍。权威判定是末尾那次插闸门
                if (tx.exists("SELECT battle_id FROM guild_jianghu_grudge_applied WHERE battle_id = ?", battleId)) {
                    return false;
                }
                for (GuildSide side : sides) {
                    addToSummary(tx, side, ev.getFinishedAtMs());
                }
                for (GuildSide side : sides) {
                    insertRecord(tx, side, ev);
                    trimRecords(tx, side.guildId());
                }
                insertOnce(tx, "INSERT INTO guild_jianghu_grudge_applied (battle_id, applied_ms, work_shard) VALUES (?, ?, ?)",
                        battleId, System.currentTimeMillis(), WorkShard.shardOf(battleId));
                return true;
            });
        } catch (AlreadyApplied duplicate) {
            return false;
        }
    }

    /** 两帮各自的一面，按无符号 guild_id 升序；不上墙的局（散人混编、同帮切磋、没打完、作废）回空。 */
    static List<GuildSide> sidesOf(BattleResultEvent ev) {
        JianghuDuelBattleContext duel = ev.getJianghuDuelContext();
        long guildA = duel.getSideAGuildId();
        long guildB = duel.getSideBGuildId();
        int outcomeA = switch (ev.getOutcome()) {
            case BATTLE_OUTCOME_SIDE_A_WIN -> WIN;
            case BATTLE_OUTCOME_SIDE_B_WIN -> LOSS;
            case BATTLE_OUTCOME_DRAW -> DRAW;
            default -> 0;
        };
        if (ev.getBattleId() == 0 || ev.getMatchMode() != MatchMode.MATCH_MODE_JIANGHU_DUEL_VALUE || ev.getTotalRounds() == 0
                || outcomeA == 0 || guildA == 0 || guildB == 0 || guildA == guildB) {
            return List.of();
        }
        int outcomeB = outcomeA == WIN ? LOSS : outcomeA == LOSS ? WIN : DRAW;
        GuildSide a = new GuildSide(guildA, guildB, duel.getSideBGuildName(), outcomeA,
                duel.getChallengerCaptainName(), duel.getTargetCaptainName());
        GuildSide b = new GuildSide(guildB, guildA, duel.getSideAGuildName(), outcomeB,
                duel.getTargetCaptainName(), duel.getChallengerCaptainName());
        return Long.compareUnsigned(guildA, guildB) < 0 ? List.of(a, b) : List.of(b, a);
    }

    private static void addToSummary(GuildJdbc tx, GuildSide side, long finishedMs) throws SQLException {
        tx.update("INSERT INTO guild_jianghu_rival_summary (guild_id, rival_guild_id, rival_guild_name, wins, losses, draws, last_battle_ms)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?) ON DUPLICATE KEY UPDATE rival_guild_name = VALUES(rival_guild_name),"
                        + " wins = wins + VALUES(wins), losses = losses + VALUES(losses), draws = draws + VALUES(draws),"
                        + " last_battle_ms = GREATEST(last_battle_ms, VALUES(last_battle_ms))",
                side.guildId(), side.rivalId(), side.rivalName(), side.outcome() == WIN ? 1 : 0, side.outcome() == LOSS ? 1 : 0,
                side.outcome() == DRAW ? 1 : 0, finishedMs);
    }

    private static void insertRecord(GuildJdbc tx, GuildSide side, BattleResultEvent ev) throws SQLException {
        JianghuDuelBattleContext duel = ev.getJianghuDuelContext();
        insertOnce(tx, "INSERT INTO guild_jianghu_grudge_record (guild_id, battle_id, rival_guild_id, rival_guild_name, outcome_for_guild,"
                        + " writ_tier, team_size, total_rounds, our_captain_name, rival_captain_name, finished_ms)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                side.guildId(), ev.getBattleId(), side.rivalId(), side.rivalName(), side.outcome(), duel.getWritTier(), duel.getTeamSize(),
                ev.getTotalRounds(), side.ourCaptain(), side.rivalCaptain(), ev.getFinishedAtMs());
    }

    /** 插入本局的行。撞主键说明同一局的另一笔先提交了：整笔回滚，前面加过的汇总一并退掉。 */
    private static void insertOnce(GuildJdbc tx, String sql, Object... args) throws SQLException {
        try {
            tx.update(sql, args);
        } catch (SQLException e) {
            if (GuildSqlErrors.isDuplicateKey(e)) {
                throw new AlreadyApplied();
            }
            throw e;
        }
    }

    private static void trimRecords(GuildJdbc tx, long guildId) throws SQLException {
        for (long battleId : tx.ids("SELECT battle_id FROM guild_jianghu_grudge_record WHERE guild_id = ?"
                + " ORDER BY finished_ms DESC, battle_id DESC LIMIT ? OFFSET ?", guildId, TRIM_BATCH, MAX_WALL_RECORDS)) {
            tx.update("DELETE FROM guild_jianghu_grudge_record WHERE guild_id = ? AND battle_id = ?", guildId, battleId);
        }
    }

    /** C2S 547 {@code GetGuildJianghuGrudgeWall}：只给本帮在册成员看，不在帮回 in-band 14002。 */
    public GetGuildJianghuGrudgeWallResponse getWallForPlayer(long playerId, Deadline deadline) {
        long guildId = members.playerGuildId(playerId, deadline);
        if (guildId == 0) {
            return GetGuildJianghuGrudgeWallResponse.newBuilder().setErrorMessage(GuildTip.NOT_IN_ANY_GUILD.proto()).build();
        }
        return reads.read(deadline, db -> GetGuildJianghuGrudgeWallResponse.newBuilder()
                .setGuildId(guildId)
                .addAllRivals(db.list("SELECT rival_guild_id, rival_guild_name, wins, losses, draws, last_battle_ms"
                                + " FROM guild_jianghu_rival_summary WHERE guild_id = ? ORDER BY last_battle_ms DESC, rival_guild_id DESC LIMIT ?",
                        rs -> GuildJianghuRivalSummaryView.newBuilder()
                                .setRivalGuildId(GuildJdbc.u64(rs, 1))
                                .setRivalGuildName(rs.getString(2))
                                .setWins(GuildJdbc.u32(rs, 3))
                                .setLosses(GuildJdbc.u32(rs, 4))
                                .setDraws(GuildJdbc.u32(rs, 5))
                                .setLastBattleMs(GuildJdbc.u64(rs, 6))
                                .build(),
                        guildId, MAX_WALL_RECORDS))
                .addAllRecentRecords(db.list("SELECT battle_id, rival_guild_id, rival_guild_name, outcome_for_guild, writ_tier, team_size,"
                                + " total_rounds, our_captain_name, rival_captain_name, finished_ms"
                                + " FROM guild_jianghu_grudge_record WHERE guild_id = ? ORDER BY finished_ms DESC, battle_id DESC LIMIT ?",
                        rs -> GuildJianghuGrudgeRecordView.newBuilder()
                                .setBattleId(GuildJdbc.u64(rs, 1))
                                .setRivalGuildId(GuildJdbc.u64(rs, 2))
                                .setRivalGuildName(rs.getString(3))
                                .setOutcomeForGuild(GuildJdbc.u32(rs, 4))
                                .setWritTier(GuildJdbc.u32(rs, 5))
                                .setTeamSize(GuildJdbc.u32(rs, 6))
                                .setTotalRounds(GuildJdbc.u32(rs, 7))
                                .setOurCaptainName(rs.getString(8))
                                .setRivalCaptainName(rs.getString(9))
                                .setFinishedMs(GuildJdbc.u64(rs, 10))
                                .build(),
                        guildId, MAX_WALL_RECORDS))
                .build());
    }
}
