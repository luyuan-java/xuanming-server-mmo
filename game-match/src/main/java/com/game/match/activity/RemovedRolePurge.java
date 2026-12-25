package com.game.match.activity;

import com.game.common.deadline.Deadline;
import com.game.discovery.sql.AuthorityJdbc;
import com.game.match.global.RatingRankOutbox;
import com.game.match.jianghu.JdbcJianghuDuelStore;
import com.game.match.puzzle.TacticalPuzzleStore;
import com.game.match.ranked.RankedStore;
import com.game.match.report.BattleReportStore;
import com.game.match.report.TrialChallengeCardStore;
import com.game.match.script.BattleScriptStore;
import com.game.match.support.PurgeBatch;
import com.game.match.tournament.TournamentPurge;
import com.game.pbmysql.PbMysql;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import javax.sql.DataSource;

/**
 * 账号注销删角后的收尾清理：匹配、论剑、残局、恩怨与赛事里他一个人的数据（对齐 Go {@code role_fence_purge.go}，约定见
 * {@code docs/design/real-name-deletion-and-role-fence.md}「注销清单」）。
 *
 * <p>打得越久行越多（论剑每名对手一行、每局一行，问道赛每参加一季都要逐季清，热门残局的闯关记录上万行），一个事务清不完，所以每次只清一批、自己是一个完整的事务：
 * 战报列表行和正文引用数、宿敌行和对手那一行上他的名字、问道赛一季里的队伍交接与各处名字、待摘榜和评分行，各在同一批里。越积越多的几种先清，都清完了才做其余的收尾。
 *
 * <p>成局、个人结算、切磋与点名意图是几名玩家共有的原件，保留；{@code match_rating_applied}、{@code match_grudge_applied} 按对局号记「这一局只入账一次」，
 * 删了，重放会给同局其他人再算一次，也保留。
 */
public final class RemovedRolePurge {

    /** 一批的期限，短于调用方 3 秒的超时；到期整批回滚。 */
    private static final long BATCH_BUDGET_MS = 2_500;

    /** 都是他一个人的行，别的玩家没有指向它们的引用；每条一次最多删一批。评分行排第一：待摘榜刚按它记完，要在同一个事务里删掉。 */
    private static final List<String> OWN_ROWS = List.of(
            "DELETE FROM match_rating WHERE player_id=?",
            "DELETE FROM match_global_profile WHERE player_id=?",
            // 观战占用与入队意图只删走完的；没走完的还有后台在收，收的时候读不到原件会报错
            "DELETE FROM match_global_watching WHERE player_id=? AND state=5",
            "DELETE FROM match_global_join_intent WHERE player_id=? AND (admission_completed=1 OR cancelled=1)",
            "DELETE FROM match_ranked_player_prefs WHERE player_id=?",
            "DELETE FROM match_ranked_player_season WHERE player_id=?",
            "DELETE FROM match_ranked_reward WHERE player_id=?",
            "DELETE FROM match_ranked_battle WHERE player_id=?",
            // 他发起生死状的同目标冷却与每日计数；别人对他的冷却行只有双方编号与时刻，是对方的数据，不动
            "DELETE FROM match_jianghu_duel_cooldown WHERE challenger_player_id=?");

    private RemovedRolePurge() {
    }

    /**
     * 清一批。
     *
     * @return 没有剩；false = 这一批已提交、还有剩
     * @throws SQLException 这一批没清成（整批回滚），下一轮再来；角色还在也算
     */
    public static boolean batch(DataSource source, long playerId, long nowMs) throws SQLException {
        if (playerId == 0L) {
            throw new IllegalArgumentException("the removed role purge needs a player id");
        }
        return new AuthorityJdbc(source).tx(Deadline.after(BATCH_BUDGET_MS), session -> {
            if (session.one("SELECT player_id FROM player WHERE player_id=? FOR UPDATE", row -> true, AuthorityJdbc.u64(playerId)) != null) {
                throw new IllegalStateException("refusing to purge a role that still exists, player=" + Long.toUnsignedString(playerId));
            }
            return !purge(session.connection(), playerId, nowMs);
        });
    }

    /** @return 可能还有剩 */
    private static boolean purge(Connection c, long playerId, long nowMs) throws SQLException {
        // 已完赛、只等他本人结算的票（删角只放行这一种）放掉：这一局他本人的结算随角色作废，没有别人会来放。同局别人的票与整局原件不动
        execute(c, "UPDATE match_global_ticket SET state=4 WHERE player_id=? AND state=3", playerId);
        if (BattleReportStore.purgePlayerReports(c, playerId)
                || RankedStore.purgeRivalry(c, playerId)
                || JdbcJianghuDuelStore.purgeGrudges(c, playerId)
                || TournamentPurge.purgeSeasonsTx(c, playerId)
                // 会锁住他的残局行，排在几种大头的最后：清别的数据时不挡别人闯关
                || TacticalPuzzleStore.purgeClears(c, playerId)) {
            return true;
        }
        Map<Long, Integer> released = new TreeMap<>(Long::compareUnsigned);
        TrialChallengeCardStore.purgePlayerCards(c, playerId, released);
        TacticalPuzzleStore.purgePlayerPuzzles(c, playerId, released);
        BattleReportStore.releaseBodies(c, released);
        // 与后台合并流派排队：它从增量里带出他的名字，要么赶在这次清除之前，要么看得见他已经注销
        RankedStore.lockLatestSeason(c);
        execute(c, "UPDATE match_ranked_featured_build SET featured_player_name='' WHERE featured_player_id=?", playerId);
        // 评分行在，榜上就可能有他：先记待摘榜，再删评分行与赛季行
        RatingRankOutbox.queueRankRemovalsInTx(c, playerId, nowMs);
        for (String delete : OWN_ROWS) {
            if (PurgeBatch.full(c, delete, playerId)) {
                return true;
            }
        }
        // 排在删他的赛季行之后：换季定榜首要先锁那一行，走到这里要么名字已经写上、这里清得掉，要么那一行没了、不会再写他
        execute(c, "UPDATE match_ranked_season SET champion_name='' WHERE champion_player_id=?", playerId);
        BattleScriptStore.purgePlayerScripts(c, playerId);
        if (TournamentPurge.purgeTx(c, playerId)) {
            return true;
        }
        // 还有没关掉的观战就留着请求头：后台收它要读
        execute(c, "DELETE FROM match_global_watch_head WHERE player_id=? "
                + "AND NOT EXISTS(SELECT 1 FROM match_global_watching w WHERE w.player_id=match_global_watch_head.player_id)", playerId);
        return false;
    }

    private static void execute(Connection c, String sql, long playerId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setObject(1, PbMysql.uint64(playerId));
            ps.executeUpdate();
        }
    }
}
