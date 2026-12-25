package com.game.match.tournament;

import static com.game.match.tournament.TournamentSql.CAPTAIN;
import static com.game.match.tournament.TournamentSql.DB;
import static com.game.match.tournament.TournamentSql.DRAFT;
import static com.game.match.tournament.TournamentSql.REGISTERED;
import static com.game.match.tournament.TournamentSql.STARTER;
import static com.game.match.tournament.TournamentSql.SUBSTITUTE;
import static com.game.match.tournament.TournamentSql.exec;
import static com.game.match.tournament.TournamentSql.lockSeason;
import static com.game.match.tournament.TournamentSql.lockSquad;
import static com.game.match.tournament.TournamentSql.marks;
import static com.game.match.tournament.TournamentSql.members;
import static com.game.match.tournament.TournamentSql.numbers;
import static com.game.match.tournament.TournamentSql.squadIdOf;

import com.game.match.feature.pb.MatchTournamentChampionMembersBlob;
import com.game.match.feature.pb.MatchTournamentMemberRow;
import com.game.match.feature.pb.MatchTournamentSeasonRow;
import com.game.match.feature.pb.MatchTournamentSquadRow;
import com.game.match.support.PurgeBatch;
import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

/**
 * 删角（账号注销）清掉一个人的锦标赛数据，分两步，都由匹配的清理事务调：
 * <ul>
 *   <li>{@link #purgeSeasonsTx} 逐季处理他在的队：草稿队按退队处理；报名以后的名单、冠军名册与总决赛 MVP 是全队和全服共有的，只去掉他的名字，
 *       客户端对空名字按玩家编号显示占位；他是队长的话把队长交给队友。参加得越多季数越多，所以分批。</li>
 *   <li>{@link #purgeTx} 删只属于他的助威、预测、竞猜者、奖励、收到的邀请，去掉对局 MVP 上他的名字。分片计数只有数，不减。</li>
 * </ul>
 *
 * <p>角色行先删、再调这里：他名下的写入都先锁角色行（{@link TournamentSql#lockRole}），删完以后不会再有新的一行。锁序同其余事务：赛季 → 战队 → 其余。
 * 对局行上的 MVP 名字放在成员行之后清：战果落定先锁成员行读名字、再写进对局行，它要么已经写完、下面清得到，要么读到空名字。
 *
 * <p>这些表按赛季分前缀，一条语句带上全部赛季走主键，不另加按玩家的索引，也不逐季各发一条：赛季只增不删，语句数跟着开服时间涨，
 * 总有一天一批的期限里做不完，这个账号就永远注销不掉。
 */
public final class TournamentPurge {

    /** 一批清几季：一季至多六条语句，当前这一季交接队伍再多几条。 */
    static final int SEASONS_PER_BATCH = PurgeBatch.STATEMENTS / 6;

    private TournamentPurge() {
    }

    /**
     * 清一批他在队里的赛季，可重入。挑成员行上名字还在的，从旧到新；名字空了就是清过，不另记进度。入队时没查到名字的也是空的：
     * 往季的队都打完了，没有要做的；当前这一季由 {@link #purgeTx} 补做。调用方已核过角色行真的没了。
     *
     * @return 可能还有剩，提交以后再来一批
     */
    public static boolean purgeSeasonsTx(Connection c, long playerId) throws SQLException {
        List<Long> seasons = seasons(c);
        if (seasons.isEmpty()) {
            return false;
        }
        List<Long> named = numbers(c, "SELECT season_id FROM match_tournament_member WHERE " + ownRows(seasons)
                + " AND player_name<>'' ORDER BY season_id LIMIT ?", seasons, playerId, SEASONS_PER_BATCH);
        for (long seasonId : named) {
            leaveSeason(c, (int) seasonId, playerId);
        }
        return !named.isEmpty();
    }

    /**
     * 清其余的行，排在 {@link #purgeSeasonsTx} 清完之后。每条语句一次最多动 {@link PurgeBatch#ROWS} 行。
     *
     * @return 可能还有剩，提交以后再来一批
     */
    public static boolean purgeTx(Connection c, long playerId) throws SQLException {
        List<Long> seasons = seasons(c);
        if (seasons.isEmpty()) {
            return false;
        }
        // 总决赛 MVP 的名字抄自对局行：上一步清过这一季、对局行还没清，决赛正好这时落定，旧名字就又进了赛季行。先清赛季行，再清下面的对局行
        exec(c, "UPDATE match_tournament_season SET final_mvp_player_name='' WHERE final_mvp_player_id=? AND final_mvp_player_name<>''", playerId);
        // 当前这一季不看名字再做一遍：没查到名字的上一步选不中，队伍却还要交接
        leaveSeason(c, seasons.getLast().intValue(), playerId);
        List<Long> own = new ArrayList<>(seasons);
        own.add(playerId);
        List<Long> him = List.of(playerId);
        return full(c, "DELETE FROM match_tournament_cheer WHERE " + ownRows(seasons), own)
                || full(c, "DELETE FROM match_tournament_prediction WHERE " + ownRows(seasons), own)
                || full(c, "DELETE FROM match_tournament_predictor WHERE " + ownRows(seasons), own)
                || full(c, "UPDATE match_tournament_match SET mvp_player_name='' WHERE mvp_player_id=? AND mvp_player_name<>''", him)
                || full(c, "DELETE FROM match_tournament_reward WHERE player_id=?", him)
                || full(c, "DELETE FROM match_tournament_invite WHERE invitee_player_id=?", him);
    }

    /** 从旧到新：所有清理都按这个方向锁赛季行，不会互等；当前这一季排在最后，锁上不久就提交。 */
    private static List<Long> seasons(Connection c) throws SQLException {
        return numbers(c, "SELECT season_id FROM match_tournament_season ORDER BY season_id");
    }

    /** 他在这些赛季里的行；参数依次是全部赛季、玩家号。 */
    private static String ownRows(List<Long> seasons) {
        return "season_id IN(" + marks(seasons.size()) + ") AND player_id=?";
    }

    /** 跑一条清多行的语句（删行或清名字），回是不是满了一批。 */
    private static boolean full(Connection c, String sql, List<Long> args) throws SQLException {
        return exec(c, sql + " LIMIT ?", args, PurgeBatch.ROWS) == PurgeBatch.ROWS;
    }

    /** 他这一季在队里的话：先处理他那支队，再去掉成员行、冠军名册与总决赛 MVP 上他的名字。清过的再来一遍什么都不变。 */
    private static void leaveSeason(Connection c, int seasonId, long playerId) throws SQLException {
        long squadId = squadIdOf(c, seasonId, playerId);
        if (squadId == 0L) {
            return;
        }
        // 先锁赛季：决赛落定也先锁它再写名册，谁先谁后名册里都不会留下他
        MatchTournamentSeasonRow season = lockSeason(c, seasonId);
        handOver(c, lockSquad(c, squadId), playerId, System.currentTimeMillis());
        exec(c, "UPDATE match_tournament_member SET player_name='' WHERE season_id=? AND player_id=?", seasonId, playerId);
        forgetInHall(c, season, playerId);
    }

    /**
     * 他所在的队：草稿队按退队处理，名单还没锁，留着白占名额；已报名的队名单不动，他是队长就把队长交给名单里排最前、名字还在的一位
     *（注销过的人名字是空的），都没有名字就给第一位，否则没人能按开始、换阵、禁灵脉。已出局、夺冠、解散的队没有还要队长做的事，不动。
     */
    private static void handOver(Connection c, MatchTournamentSquadRow squad, long playerId, long now) throws SQLException {
        if (squad == null) {
            return;
        }
        if (squad.getState() == DRAFT) {
            TournamentStore.removeDraftMember(c, squad, playerId, now);
            return;
        }
        if (squad.getState() != REGISTERED || squad.getCaptainPlayerId() != playerId) {
            return;
        }
        List<MatchTournamentMemberRow> others = members(c, squad.getSquadId()).stream().filter(m -> m.getPlayerId() != playerId).toList();
        if (others.isEmpty()) {
            return;
        }
        long next = others.stream().filter(m -> !m.getPlayerName().isEmpty()).findFirst().orElse(others.getFirst()).getPlayerId();
        exec(c, "UPDATE match_tournament_member SET role=CASE WHEN player_id=? THEN " + CAPTAIN + " WHEN starter_slot>0 THEN " + STARTER
                + " ELSE " + SUBSTITUTE + " END WHERE season_id=? AND player_id IN(?,?)", next, squad.getSeasonId(), next, playerId);
        DB.updateFieldsByPk(c, squad.toBuilder().setCaptainPlayerId(next).setUpdatedMs(now).build(), "captain_player_id", "updated_ms");
    }

    /** 冠军名册与总决赛 MVP 上去掉他的名字。 */
    private static void forgetInHall(Connection c, MatchTournamentSeasonRow season, long playerId) throws SQLException {
        MatchTournamentSeasonRow.Builder next = season.toBuilder();
        if (season.getFinalMvpPlayerId() == playerId) {
            next.setFinalMvpPlayerName("");
        }
        List<MatchTournamentMemberRow> roster;
        try {
            roster = new ArrayList<>(MatchTournamentChampionMembersBlob.parseFrom(season.getChampionMembersBlob()).getMembersList());
        } catch (InvalidProtocolBufferException e) {
            throw new SQLException("tournament champion roster cannot be decoded season=" + season.getSeasonId(), e);
        }
        if (roster.stream().anyMatch(m -> m.getPlayerId() == playerId)) {
            roster.replaceAll(m -> m.getPlayerId() == playerId ? m.toBuilder().setPlayerName("").build() : m);
            next.setChampionMemberSummary(TournamentResults.rosterSummary(roster))
                    .setChampionMembersBlob(ByteString.copyFrom(TournamentResults.rosterBlob(roster)));
        }
        MatchTournamentSeasonRow cleared = next.build();
        if (!cleared.equals(season)) {
            DB.updateFieldsByPk(c, cleared, "final_mvp_player_name", "champion_member_summary", "champion_members_blob");
        }
    }
}
