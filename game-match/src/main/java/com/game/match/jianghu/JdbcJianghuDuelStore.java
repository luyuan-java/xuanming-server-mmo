package com.game.match.jianghu;

import com.game.match.support.MatchTx;
import com.game.match.support.PurgeBatch;
import com.game.pbmysql.PbMysql;
import com.game.proto.JianghuDuelBattleContext;
import com.game.proto.contracts.kafka.BattleResultEvent;
import com.game.proto.eBattleOutcome;
import com.game.proto.match.JianghuDuelInviteState;
import com.game.proto.match.JianghuGrudgeBattleLogEntry;
import com.game.proto.match.JianghuGrudgeEntry;
import com.game.proto.match.JianghuWritTier;
import com.game.proto.team.TeamMemberRecord;
import com.game.proto.team.TeamRecord;
import com.google.protobuf.InvalidProtocolBufferException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLIntegrityConstraintViolationException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import javax.sql.DataSource;

/**
 * 江湖恩怨与天墉生死状 SQL 权威存储（MySQL/TiDB 与 H2 MySQL 模式兼容，对齐 Go
 * {@code go/match/internal/authority/jianghu_{duel,grudge}.go}）：
 * <ul>
 *   <li>战书与冷却/每日未成局计数落在 {@code match_jianghu_duel_invitation} / {@code match_jianghu_duel_cooldown}，
 *       支持多副本 {@code game-match} 水平扩展与重启恢复；</li>
 *   <li>个人恩怨录落在 {@code match_grudge_relation} / {@code match_grudge_log} / {@code match_grudge_applied}，
 *       事务第 0 步先插永不裁剪的 {@code match_grudge_applied} 幂等闸门（r2-jh#3），双端按无符号 {@code player_id} 升序加锁防死锁，
 *       每人裁至 50 宿敌 × 20 战报摘要。</li>
 * </ul>
 */
public final class JdbcJianghuDuelStore implements JianghuDuelStore {

    private static final String INVITE_COLS =
            "duel_invite_id,writ_tier,team_size,state,challenger_captain_id,target_captain_id,"
                    + "challenger_account,challenger_revision,target_account,target_revision,zone_id,"
                    + "side_a_guild_id,side_a_guild_name,side_b_guild_id,side_b_guild_name,members_payload,"
                    + "created_ms,expires_ms,confirm_deadline_ms,battle_id";

    /** 在给定连接上读一名玩家的权威队伍。 */
    @FunctionalInterface
    interface TeamReader {
        TeamRoster read(Connection c, long playerId) throws SQLException;
    }

    private final DataSource dataSource;
    private final TeamReader teams;

    public JdbcJianghuDuelStore(DataSource dataSource) {
        this(dataSource, JdbcJianghuDuelStore::readTeam);
    }

    JdbcJianghuDuelStore(DataSource dataSource, TeamReader teams) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.teams = Objects.requireNonNull(teams, "teams");
    }

    @Override
    public TeamRoster loadTeam(long playerId) throws SQLException {
        try (Connection c = dataSource.getConnection()) {
            return teams.read(c, playerId);
        }
    }

    /**
     * 队伍以组队服的权威行为准（与 match 同库），不读 Redis 里可以随时丢的投影：投影没了会把一整队人当成单人。
     * 成员行说他在队里、队伍行却没有，是数据坏了，报错而不当成没有队伍。
     */
    static TeamRoster readTeam(Connection c, long playerId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT m.team_id,t.tombstone,t.record_proto FROM team_member_authority m "
                        + "LEFT JOIN team_authority t ON t.team_id=m.team_id WHERE m.player_id=?")) {
            ps.setObject(1, PbMysql.uint64(playerId));
            try (ResultSet rs = ps.executeQuery()) {
                long teamId = rs.next() ? readUnsignedLong(rs, 1) : 0L;
                if (teamId == 0L) {
                    return TeamRoster.solo(playerId);
                }
                byte[] record = rs.getBytes(3);
                if (record == null || rs.getBoolean(2)) {
                    throw new SQLException("team authority row is missing or closed team=" + Long.toUnsignedString(teamId));
                }
                TeamRecord team = TeamRecord.parseFrom(record);
                return new TeamRoster(teamId, team.getLeaderId(),
                        team.getMembersList().stream().map(TeamMemberRecord::getPlayerId).sorted(Long::compareUnsigned).toList());
            } catch (InvalidProtocolBufferException e) {
                throw new SQLException("team authority record is unreadable player=" + Long.toUnsignedString(playerId), e);
            }
        }
    }

    @Override
    public CreateResult createInvite(InviteRecord rec, long sameTargetCooldownMs, int dailyUnmatchedLimit, long nowMs)
            throws SQLException {
        if (rec == null || rec.duelInviteId == 0L) {
            throw new IllegalArgumentException("duelInviteId must be non-zero");
        }
        return MatchTx.run(dataSource, c -> {
            // 双方队长各锁一行：冷却、每日次数和「目标同时只挂一张」都是先查后写，靠这两把锁排队。按无符号升序，两人互下也不会死锁
            boolean challengerFirst = Long.compareUnsigned(rec.challengerCaptainId, rec.targetCaptainId) < 0;
            lockCaptain(c, challengerFirst ? rec.challengerCaptainId : rec.targetCaptainId, nowMs);
            lockCaptain(c, challengerFirst ? rec.targetCaptainId : rec.challengerCaptainId, nowMs);

            // 1. 核验同一目标冷却行
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT cooldown_until_ms FROM match_jianghu_duel_cooldown "
                            + "WHERE challenger_player_id=? AND target_player_id=?")) {
                ps.setObject(1, PbMysql.uint64(rec.challengerCaptainId));
                ps.setObject(2, PbMysql.uint64(rec.targetCaptainId));
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next() && Long.compareUnsigned(readUnsignedLong(rs, 1), nowMs) > 0) {
                        return CreateResult.rejected(CreateStatus.SAME_TARGET_COOLDOWN);
                    }
                }
            }

            // 2. 核验每日未成局总次数上限（target_player_id = 0 行）
            int dayKey = JianghuDuelService.gameDayKey(nowMs);
            int nextDailyCount = 1;
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT day_key, daily_unmatched_count FROM match_jianghu_duel_cooldown "
                            + "WHERE challenger_player_id=? AND target_player_id=0")) {
                ps.setObject(1, PbMysql.uint64(rec.challengerCaptainId));
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        int storedDay = rs.getInt(1);
                        int dailyCount = rs.getInt(2);
                        if (storedDay == dayKey && dailyUnmatchedLimit > 0 && dailyCount >= dailyUnmatchedLimit) {
                            return CreateResult.rejected(CreateStatus.DAILY_LIMIT_REACHED);
                        }
                        if (storedDay == dayKey) {
                            nextDailyCount = dailyCount + 1;
                        }
                    }
                }
            }

            // 3. 同一目标队长同时仅挂一张待应答/待确认的生死状
            if (isTargetBusyTx(c, rec.targetCaptainId, 0L, nowMs)) {
                return CreateResult.rejected(CreateStatus.TARGET_BUSY);
            }

            // 4. 写入战书与冷却/每日计数行
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO match_jianghu_duel_invitation(" + INVITE_COLS + ",updated_ms) "
                            + "VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
                ps.setObject(1, PbMysql.uint64(rec.duelInviteId));
                ps.setInt(2, rec.writTier.getNumber());
                ps.setInt(3, rec.teamSize);
                ps.setInt(4, rec.state.getNumber());
                ps.setObject(5, PbMysql.uint64(rec.challengerCaptainId));
                ps.setObject(6, PbMysql.uint64(rec.targetCaptainId));
                ps.setString(7, nonNull(rec.challengerAccount));
                ps.setObject(8, PbMysql.uint64(rec.challengerRevision));
                ps.setString(9, nonNull(rec.targetAccount));
                ps.setObject(10, PbMysql.uint64(rec.targetRevision));
                ps.setInt(11, rec.zoneId);
                ps.setObject(12, PbMysql.uint64(rec.sideAGuildId));
                ps.setString(13, nonNull(rec.sideAGuildName));
                ps.setObject(14, PbMysql.uint64(rec.sideBGuildId));
                ps.setString(15, nonNull(rec.sideBGuildName));
                ps.setBytes(16, rec.encodeMembersPayload());
                ps.setObject(17, PbMysql.uint64(rec.createdAtMs));
                ps.setObject(18, PbMysql.uint64(rec.expiresAtMs));
                ps.setObject(19, PbMysql.uint64(rec.confirmDeadlineMs));
                ps.setObject(20, PbMysql.uint64(rec.battleId));
                ps.setObject(21, PbMysql.uint64(nowMs));
                ps.executeUpdate();
            }

            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO match_jianghu_duel_cooldown"
                            + "(challenger_player_id,target_player_id,cooldown_until_ms,day_key,daily_unmatched_count,updated_ms) "
                            + "VALUES(?,?,?,?,0,?) "
                            + "ON DUPLICATE KEY UPDATE cooldown_until_ms=VALUES(cooldown_until_ms),"
                            + "day_key=VALUES(day_key),updated_ms=VALUES(updated_ms)")) {
                ps.setObject(1, PbMysql.uint64(rec.challengerCaptainId));
                ps.setObject(2, PbMysql.uint64(rec.targetCaptainId));
                ps.setObject(3, PbMysql.uint64(nowMs + sameTargetCooldownMs));
                ps.setInt(4, dayKey);
                ps.setObject(5, PbMysql.uint64(nowMs));
                ps.executeUpdate();
            }

            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO match_jianghu_duel_cooldown"
                            + "(challenger_player_id,target_player_id,cooldown_until_ms,day_key,daily_unmatched_count,updated_ms) "
                            + "VALUES(?,0,0,?,?,?) "
                            + "ON DUPLICATE KEY UPDATE day_key=VALUES(day_key),"
                            + "daily_unmatched_count=VALUES(daily_unmatched_count),updated_ms=VALUES(updated_ms)")) {
                ps.setObject(1, PbMysql.uint64(rec.challengerCaptainId));
                ps.setInt(2, dayKey);
                ps.setInt(3, nextDailyCount);
                ps.setObject(4, PbMysql.uint64(nowMs));
                ps.executeUpdate();
            }

            return CreateResult.ok(rec.copy());
        });
    }

    @Override
    public InviteRecord mutateInvite(long duelInviteId, InviteMutator mutator, long nowMs) throws SQLException {
        if (duelInviteId == 0L || mutator == null) {
            return null;
        }
        return MatchTx.run(dataSource, c -> {
            InviteRecord rec;
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT " + INVITE_COLS + " FROM match_jianghu_duel_invitation WHERE duel_invite_id=? FOR UPDATE")) {
                ps.setObject(1, PbMysql.uint64(duelInviteId));
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return null;
                    }
                    rec = readInvite(rs);
                }
            }
            boolean commit = mutator.mutate(rec, new InviteTx() {
                @Override
                public boolean targetBusy(long targetCaptainId, long ts) throws SQLException {
                    lockCaptain(c, targetCaptainId, ts);
                    return isTargetBusyTx(c, targetCaptainId, duelInviteId, ts);
                }

                @Override
                public TeamRoster team(long playerId) throws SQLException {
                    return teams.read(c, playerId);
                }
            });
            if (!commit) {
                return rec;
            }
            try (PreparedStatement ps = c.prepareStatement(
                    "UPDATE match_jianghu_duel_invitation "
                            + "SET state=?, members_payload=?, expires_ms=?, confirm_deadline_ms=?, battle_id=?, updated_ms=?, "
                            + "target_account=?, target_revision=? "
                            + "WHERE duel_invite_id=?")) {
                ps.setInt(1, rec.state.getNumber());
                ps.setBytes(2, rec.encodeMembersPayload());
                ps.setObject(3, PbMysql.uint64(rec.expiresAtMs));
                ps.setObject(4, PbMysql.uint64(rec.confirmDeadlineMs));
                ps.setObject(5, PbMysql.uint64(rec.battleId));
                ps.setObject(6, PbMysql.uint64(nowMs));
                ps.setString(7, nonNull(rec.targetAccount));
                ps.setObject(8, PbMysql.uint64(rec.targetRevision));
                ps.setObject(9, PbMysql.uint64(rec.duelInviteId));
                ps.executeUpdate();
            }
            return rec;
        });
    }

    @Override
    public void setInviteBattleId(long duelInviteId, long battleId, long nowMs) throws SQLException {
        if (duelInviteId == 0L || battleId == 0L) {
            return;
        }
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "UPDATE match_jianghu_duel_invitation SET battle_id=?, updated_ms=? "
                             + "WHERE duel_invite_id=? AND state=?")) {
            ps.setObject(1, PbMysql.uint64(battleId));
            ps.setObject(2, PbMysql.uint64(nowMs));
            ps.setObject(3, PbMysql.uint64(duelInviteId));
            ps.setInt(4, JianghuDuelInviteState.JIANGHU_DUEL_INVITE_STATE_MATCHED_VALUE);
            ps.executeUpdate();
        }
    }

    @Override
    public void abortMatchedInvite(long duelInviteId, long nowMs) throws SQLException {
        if (duelInviteId == 0L) {
            return;
        }
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "UPDATE match_jianghu_duel_invitation SET state=?, updated_ms=? "
                             + "WHERE duel_invite_id=? AND state=? AND battle_id=0")) {
            ps.setInt(1, JianghuDuelInviteState.JIANGHU_DUEL_INVITE_STATE_ABORTED_VALUE);
            ps.setObject(2, PbMysql.uint64(nowMs));
            ps.setObject(3, PbMysql.uint64(duelInviteId));
            ps.setInt(4, JianghuDuelInviteState.JIANGHU_DUEL_INVITE_STATE_MATCHED_VALUE);
            ps.executeUpdate();
        }
    }

    @Override
    public void decrementDailyUnmatchedOnMatch(long challengerCaptainId, long nowMs) throws SQLException {
        if (challengerCaptainId == 0L) {
            return;
        }
        int dayKey = JianghuDuelService.gameDayKey(nowMs);
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "UPDATE match_jianghu_duel_cooldown "
                             + "SET daily_unmatched_count = CASE WHEN daily_unmatched_count > 0 THEN daily_unmatched_count - 1 ELSE 0 END, "
                             + "updated_ms = ? "
                             + "WHERE challenger_player_id=? AND target_player_id=0 AND day_key=?")) {
            ps.setObject(1, PbMysql.uint64(nowMs));
            ps.setObject(2, PbMysql.uint64(challengerCaptainId));
            ps.setInt(3, dayKey);
            ps.executeUpdate();
        }
    }

    @Override
    public List<InviteRecord> listActiveInvitesForCaptains(List<Long> captainIds, long nowMs) throws SQLException {
        if (captainIds == null || captainIds.isEmpty()) {
            return List.of();
        }
        Map<Long, InviteRecord> dedup = new LinkedHashMap<>();
        try (Connection c = dataSource.getConnection()) {
            // 发起方与目标方各走各的索引；写成一条 OR 会退化成扫表
            for (String side : List.of("challenger_captain_id", "target_captain_id")) {
                try (PreparedStatement ps = c.prepareStatement(
                        "SELECT " + INVITE_COLS + " FROM match_jianghu_duel_invitation "
                                + "WHERE " + side + "=? AND state IN (1, 2, 3) AND expires_ms>? ORDER BY created_ms DESC LIMIT 20")) {
                    for (long captainId : captainIds) {
                        ps.setObject(1, PbMysql.uint64(captainId));
                        ps.setObject(2, PbMysql.uint64(nowMs));
                        try (ResultSet rs = ps.executeQuery()) {
                            while (rs.next()) {
                                InviteRecord rec = readInvite(rs);
                                dedup.putIfAbsent(rec.duelInviteId, rec);
                            }
                        }
                    }
                }
            }
        }
        List<InviteRecord> out = new ArrayList<>(dedup.values());
        out.sort(Comparator.comparingLong((InviteRecord r) -> r.createdAtMs).reversed());
        return out;
    }

    private record SideUpdate(long playerId, long ownerRev, long peerId, String peerName, int outcomeSelf) {}

    @Override
    public GrudgeApplyResult applyBattleResult(BattleResultEvent event) throws SQLException {
        if (event == null || event.getBattleId() == 0L || !event.hasJianghuDuelContext()) {
            return GrudgeApplyResult.SKIPPED;
        }
        if (event.getTotalRounds() == 0 || event.getOutcome() == eBattleOutcome.BATTLE_OUTCOME_VOID) {
            return GrudgeApplyResult.SKIPPED;
        }
        JianghuDuelBattleContext ctx = event.getJianghuDuelContext();
        long capA = ctx.getChallengerCaptainId();
        long capB = ctx.getTargetCaptainId();
        if (capA == 0L || capB == 0L) {
            return GrudgeApplyResult.SKIPPED;
        }
        int outA;
        int outB;
        boolean draw = false;
        long winnerId = 0L;
        long loserId = 0L;
        String winnerName = ctx.getChallengerCaptainName();
        String loserName = ctx.getTargetCaptainName();
        switch (event.getOutcome()) {
            case BATTLE_OUTCOME_SIDE_A_WIN -> {
                outA = 1;
                outB = 2;
                winnerId = capA;
                loserId = capB;
            }
            case BATTLE_OUTCOME_SIDE_B_WIN -> {
                outA = 2;
                outB = 1;
                winnerId = capB;
                loserId = capA;
                winnerName = ctx.getTargetCaptainName();
                loserName = ctx.getChallengerCaptainName();
            }
            case BATTLE_OUTCOME_DRAW -> {
                outA = 3;
                outB = 3;
                draw = true;
            }
            default -> {
                return GrudgeApplyResult.SKIPPED;
            }
        }

        long finishedMs = event.getFinishedAtMs();
        List<SideUpdate> sides = new ArrayList<>(2);
        sides.add(new SideUpdate(capA, ctx.getChallengerCaptainOwnerRevision(), capB, ctx.getTargetCaptainName(), outA));
        sides.add(new SideUpdate(capB, ctx.getTargetCaptainOwnerRevision(), capA, ctx.getChallengerCaptainName(), outB));
        // 按无符号 player_id 升序加锁，杜绝双方同时完赛时的交叉死锁
        sides.sort((a, b) -> Long.compareUnsigned(a.playerId(), b.playerId()));

        final boolean finalDraw = draw;
        final long finalWinnerId = winnerId;
        final long finalLoserId = loserId;
        final String finalWinnerName = winnerName;
        final String finalLoserName = loserName;

        return MatchTx.run(dataSource, c -> {
            // 0. 入账闸门（本事务第一把锁，永不裁剪，r2-jh#3）
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO match_grudge_applied(battle_id, applied_ms) VALUES(?, ?)")) {
                ps.setObject(1, PbMysql.uint64(event.getBattleId()));
                ps.setObject(2, PbMysql.uint64(System.currentTimeMillis()));
                ps.executeUpdate();
            } catch (SQLException e) {
                if (isDuplicateKey(e)) {
                    return GrudgeApplyResult.SKIPPED;
                }
                throw e;
            }

            int winnerNewWinStreak = 0;
            int loserPrevWinStreak = 0;
            for (SideUpdate side : sides) {
                // 1. 插本局战报摘要行（展示用，会被裁剪，闸门之后撞主键按旧行已入账回滚）
                try (PreparedStatement ps = c.prepareStatement(
                        "INSERT INTO match_grudge_log"
                                + "(player_id,owner_revision,peer_player_id,battle_id,outcome_for_self,total_rounds,writ_tier,team_size,finished_ms) "
                                + "VALUES(?,?,?,?,?,?,?,?,?)")) {
                    ps.setObject(1, PbMysql.uint64(side.playerId()));
                    ps.setObject(2, PbMysql.uint64(side.ownerRev()));
                    ps.setObject(3, PbMysql.uint64(side.peerId()));
                    ps.setObject(4, PbMysql.uint64(event.getBattleId()));
                    ps.setInt(5, side.outcomeSelf());
                    ps.setInt(6, event.getTotalRounds());
                    ps.setInt(7, ctx.getWritTier());
                    ps.setInt(8, ctx.getTeamSize());
                    ps.setObject(9, PbMysql.uint64(finishedMs));
                    ps.executeUpdate();
                } catch (SQLException e) {
                    if (isDuplicateKey(e)) {
                        c.rollback();
                        return GrudgeApplyResult.SKIPPED;
                    }
                    throw e;
                }

                // 2. 锁定并更新恩怨聚合行（单向一笔勾销后再次交手自动重新显现 dismissed=FALSE）
                String peerName;
                int wins;
                int losses;
                int draws;
                int winStreak;
                int loseStreak;
                // 先保证有这一行再锁：对不存在的行 FOR UPDATE 锁不住任何东西，两局同时结算会都从零起算
                try (PreparedStatement ps = c.prepareStatement(
                        "INSERT INTO match_grudge_relation"
                                + "(player_id,owner_revision,peer_player_id,peer_name,wins,losses,draws,win_streak,lose_streak,last_battle_ms,dismissed) "
                                + "VALUES(?,?,?,'',0,0,0,0,0,0,FALSE) ON DUPLICATE KEY UPDATE dismissed=FALSE")) {
                    ps.setObject(1, PbMysql.uint64(side.playerId()));
                    ps.setObject(2, PbMysql.uint64(side.ownerRev()));
                    ps.setObject(3, PbMysql.uint64(side.peerId()));
                    ps.executeUpdate();
                }
                try (PreparedStatement ps = c.prepareStatement(
                        "SELECT peer_name,wins,losses,draws,win_streak,lose_streak FROM match_grudge_relation "
                                + "WHERE player_id=? AND owner_revision=? AND peer_player_id=? FOR UPDATE")) {
                    ps.setObject(1, PbMysql.uint64(side.playerId()));
                    ps.setObject(2, PbMysql.uint64(side.ownerRev()));
                    ps.setObject(3, PbMysql.uint64(side.peerId()));
                    try (ResultSet rs = ps.executeQuery()) {
                        if (!rs.next()) {
                            throw new SQLException("grudge relation row vanished under its own lock");
                        }
                        // 名字没取到时留住上一次知道的那个
                        peerName = side.peerName().isEmpty() ? nonNull(rs.getString(1)) : side.peerName();
                        wins = rs.getInt(2);
                        losses = rs.getInt(3);
                        draws = rs.getInt(4);
                        winStreak = rs.getInt(5);
                        loseStreak = rs.getInt(6);
                    }
                }
                int prevWinStreak = winStreak;
                switch (side.outcomeSelf()) {
                    case 1 -> {
                        wins++;
                        winStreak++;
                        loseStreak = 0;
                        if (side.playerId() == finalWinnerId) {
                            winnerNewWinStreak = winStreak;
                        }
                    }
                    case 2 -> {
                        losses++;
                        winStreak = 0;
                        loseStreak++;
                        if (side.playerId() == finalLoserId) {
                            loserPrevWinStreak = prevWinStreak;
                        }
                    }
                    case 3 -> draws++;
                    default -> {}
                }
                try (PreparedStatement ps = c.prepareStatement(
                        "UPDATE match_grudge_relation SET peer_name=?,wins=?,losses=?,draws=?,win_streak=?,lose_streak=?,last_battle_ms=? "
                                + "WHERE player_id=? AND owner_revision=? AND peer_player_id=?")) {
                    ps.setString(1, peerName);
                    ps.setInt(2, wins);
                    ps.setInt(3, losses);
                    ps.setInt(4, draws);
                    ps.setInt(5, winStreak);
                    ps.setInt(6, loseStreak);
                    ps.setObject(7, PbMysql.uint64(finishedMs));
                    ps.setObject(8, PbMysql.uint64(side.playerId()));
                    ps.setObject(9, PbMysql.uint64(side.ownerRev()));
                    ps.setObject(10, PbMysql.uint64(side.peerId()));
                    ps.executeUpdate();
                }

                // 3. 裁剪单宿敌战报至最新 20 条，裁剪个人宿敌列表至最新 50 位
                trimGrudgeLogs(c, side.playerId(), side.ownerRev(), side.peerId());
                trimGrudgeRivals(c, side.playerId(), side.ownerRev());
            }

            return new GrudgeApplyResult(
                    true, finalDraw, finalWinnerName, finalLoserName, winnerNewWinStreak, loserPrevWinStreak);
        });
    }

    @Override
    public List<JianghuGrudgeEntry> listGrudges(long playerId, long ownerRevision) throws SQLException {
        if (playerId == 0L) {
            return List.of();
        }
        try (Connection c = dataSource.getConnection()) {
            List<JianghuGrudgeEntry.Builder> builders = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT peer_player_id,peer_name,wins,losses,draws,win_streak,lose_streak,last_battle_ms "
                            + "FROM match_grudge_relation "
                            + "WHERE player_id=? AND owner_revision=? AND dismissed=FALSE "
                            + "ORDER BY last_battle_ms DESC, peer_player_id DESC LIMIT ?")) {
                ps.setObject(1, PbMysql.uint64(playerId));
                ps.setObject(2, PbMysql.uint64(ownerRevision));
                ps.setInt(3, JianghuDuelService.MAX_RIVALS);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        builders.add(JianghuGrudgeEntry.newBuilder()
                                .setPeerPlayerId(readUnsignedLong(rs, 1))
                                .setPeerName(nonNull(rs.getString(2)))
                                .setWins(rs.getInt(3))
                                .setLosses(rs.getInt(4))
                                .setDraws(rs.getInt(5))
                                .setWinStreak(rs.getInt(6))
                                .setLoseStreak(rs.getInt(7))
                                .setLastBattleMs(readUnsignedLong(rs, 8)));
                    }
                }
            }
            List<JianghuGrudgeEntry> out = new ArrayList<>(builders.size());
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT battle_id,outcome_for_self,total_rounds,writ_tier,team_size,finished_ms "
                            + "FROM match_grudge_log "
                            + "WHERE player_id=? AND owner_revision=? AND peer_player_id=? "
                            + "ORDER BY finished_ms DESC, battle_id DESC LIMIT ?")) {
                for (JianghuGrudgeEntry.Builder b : builders) {
                    ps.setObject(1, PbMysql.uint64(playerId));
                    ps.setObject(2, PbMysql.uint64(ownerRevision));
                    ps.setObject(3, PbMysql.uint64(b.getPeerPlayerId()));
                    ps.setInt(4, JianghuDuelService.MAX_LOGS_PER_RIVAL);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            JianghuWritTier tier = JianghuWritTier.forNumber(rs.getInt(4));
                            b.addRecentLogs(JianghuGrudgeBattleLogEntry.newBuilder()
                                    .setBattleId(readUnsignedLong(rs, 1))
                                    .setOutcomeForSelf(rs.getInt(2))
                                    .setTotalRounds(rs.getInt(3))
                                    .setWritTier(tier != null ? tier : JianghuWritTier.JIANGHU_WRIT_TIER_UNSPECIFIED)
                                    .setTeamSize(rs.getInt(5))
                                    .setFinishedAtMs(readUnsignedLong(rs, 6))
                                    .build());
                        }
                    }
                    out.add(b.build());
                }
            }
            return out;
        }
    }

    @Override
    public boolean dismissGrudge(long playerId, long ownerRevision, long peerPlayerId) throws SQLException {
        if (playerId == 0L || peerPlayerId == 0L) {
            return false;
        }
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "UPDATE match_grudge_relation SET dismissed=TRUE "
                             + "WHERE player_id=? AND owner_revision=? AND peer_player_id=? AND dismissed=FALSE")) {
            ps.setObject(1, PbMysql.uint64(playerId));
            ps.setObject(2, PbMysql.uint64(ownerRevision));
            ps.setObject(3, PbMysql.uint64(peerPlayerId));
            return ps.executeUpdate() > 0;
        }
    }

    /**
     * 删角收尾：清一批他的恩怨录，回可能还有没有剩。别人恩怨录里指向他的行只清名字，对方的胜负是对方自己的历史；这些都清完了才删他自己的宿敌行与交手摘要。
     *
     * <p>指向他的行按 {@code peer_player_id} 索引找，不从他自己的宿敌行回查：两边各自只留最近 50 位宿敌，被他裁掉的对手可能还留着他。
     * 按主键升序逐行更新，与入账按玩家号升序加锁同向。入账闸门 {@code match_grudge_applied} 只有对局号，保留；删了，重放会给对手再算一次胜负。
     */
    public static boolean purgeGrudges(Connection c, long playerId) throws SQLException {
        List<long[]> mirrors = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT player_id,owner_revision FROM match_grudge_relation "
                + "WHERE peer_player_id=? AND peer_name<>'' ORDER BY player_id,owner_revision LIMIT ?")) {
            ps.setObject(1, PbMysql.uint64(playerId));
            ps.setInt(2, PurgeBatch.STATEMENTS);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    mirrors.add(new long[]{readUnsignedLong(rs, 1), readUnsignedLong(rs, 2)});
                }
            }
        }
        try (PreparedStatement ps = c.prepareStatement(
                "UPDATE match_grudge_relation SET peer_name='' WHERE player_id=? AND owner_revision=? AND peer_player_id=?")) {
            for (long[] mirror : mirrors) {
                ps.setObject(1, PbMysql.uint64(mirror[0]));
                ps.setObject(2, PbMysql.uint64(mirror[1]));
                ps.setObject(3, PbMysql.uint64(playerId));
                ps.executeUpdate();
            }
        }
        return !mirrors.isEmpty()
                || PurgeBatch.full(c, "DELETE FROM match_grudge_log WHERE player_id=?", playerId)
                || PurgeBatch.full(c, "DELETE FROM match_grudge_relation WHERE player_id=?", playerId);
    }

    /** 锁住一名队长的计数行；一条语句，行在不在都锁得住。 */
    private static void lockCaptain(Connection c, long captainId, long nowMs) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO match_jianghu_duel_cooldown"
                        + "(challenger_player_id,target_player_id,cooldown_until_ms,day_key,daily_unmatched_count,updated_ms) "
                        + "VALUES(?,0,0,0,0,?) ON DUPLICATE KEY UPDATE updated_ms=VALUES(updated_ms)")) {
            ps.setObject(1, PbMysql.uint64(captainId));
            ps.setObject(2, PbMysql.uint64(nowMs));
            ps.executeUpdate();
        }
    }

    /** 调用方已锁住目标队长的计数行（{@link #lockCaptain}）。 */
    private static boolean isTargetBusyTx(Connection c, long targetCaptainId, long excludeInviteId, long nowMs)
            throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT duel_invite_id FROM match_jianghu_duel_invitation "
                        + "WHERE target_captain_id=? AND duel_invite_id<>? AND state IN (2, 3) AND expires_ms>? LIMIT 1")) {
            ps.setObject(1, PbMysql.uint64(targetCaptainId));
            ps.setObject(2, PbMysql.uint64(excludeInviteId));
            ps.setObject(3, PbMysql.uint64(nowMs));
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static void trimGrudgeLogs(Connection c, long playerId, long ownerRev, long peerId) throws SQLException {
        List<Long> stale = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT battle_id FROM match_grudge_log "
                        + "WHERE player_id=? AND owner_revision=? AND peer_player_id=? "
                        + "ORDER BY finished_ms DESC, battle_id DESC LIMIT 100 OFFSET ?")) {
            ps.setObject(1, PbMysql.uint64(playerId));
            ps.setObject(2, PbMysql.uint64(ownerRev));
            ps.setObject(3, PbMysql.uint64(peerId));
            ps.setInt(4, JianghuDuelService.MAX_LOGS_PER_RIVAL);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    stale.add(readUnsignedLong(rs, 1));
                }
            }
        }
        if (stale.isEmpty()) {
            return;
        }
        try (PreparedStatement del = c.prepareStatement(
                "DELETE FROM match_grudge_log WHERE player_id=? AND owner_revision=? AND peer_player_id=? AND battle_id=?")) {
            for (long bid : stale) {
                del.setObject(1, PbMysql.uint64(playerId));
                del.setObject(2, PbMysql.uint64(ownerRev));
                del.setObject(3, PbMysql.uint64(peerId));
                del.setObject(4, PbMysql.uint64(bid));
                del.executeUpdate();
            }
        }
    }

    private static void trimGrudgeRivals(Connection c, long playerId, long ownerRev) throws SQLException {
        List<Long> stalePeers = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT peer_player_id FROM match_grudge_relation "
                        + "WHERE player_id=? AND owner_revision=? "
                        + "ORDER BY last_battle_ms DESC, peer_player_id DESC LIMIT 100 OFFSET ?")) {
            ps.setObject(1, PbMysql.uint64(playerId));
            ps.setObject(2, PbMysql.uint64(ownerRev));
            ps.setInt(3, JianghuDuelService.MAX_RIVALS);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    stalePeers.add(readUnsignedLong(rs, 1));
                }
            }
        }
        if (stalePeers.isEmpty()) {
            return;
        }
        try (PreparedStatement delLogs = c.prepareStatement(
                "DELETE FROM match_grudge_log WHERE player_id=? AND owner_revision=? AND peer_player_id=?");
             PreparedStatement delRel = c.prepareStatement(
                     "DELETE FROM match_grudge_relation WHERE player_id=? AND owner_revision=? AND peer_player_id=?")) {
            for (long pid : stalePeers) {
                delLogs.setObject(1, PbMysql.uint64(playerId));
                delLogs.setObject(2, PbMysql.uint64(ownerRev));
                delLogs.setObject(3, PbMysql.uint64(pid));
                delLogs.executeUpdate();
                delRel.setObject(1, PbMysql.uint64(playerId));
                delRel.setObject(2, PbMysql.uint64(ownerRev));
                delRel.setObject(3, PbMysql.uint64(pid));
                delRel.executeUpdate();
            }
        }
    }

    private static InviteRecord readInvite(ResultSet rs) throws SQLException {
        InviteRecord rec = new InviteRecord();
        rec.duelInviteId = readUnsignedLong(rs, 1);
        JianghuWritTier tier = JianghuWritTier.forNumber(rs.getInt(2));
        rec.writTier = tier != null ? tier : JianghuWritTier.JIANGHU_WRIT_TIER_UNSPECIFIED;
        rec.teamSize = rs.getInt(3);
        JianghuDuelInviteState st = JianghuDuelInviteState.forNumber(rs.getInt(4));
        rec.state = st != null ? st : JianghuDuelInviteState.JIANGHU_DUEL_INVITE_STATE_UNSPECIFIED;
        rec.challengerCaptainId = readUnsignedLong(rs, 5);
        rec.targetCaptainId = readUnsignedLong(rs, 6);
        rec.challengerAccount = nonNull(rs.getString(7));
        rec.challengerRevision = readUnsignedLong(rs, 8);
        rec.targetAccount = nonNull(rs.getString(9));
        rec.targetRevision = readUnsignedLong(rs, 10);
        rec.zoneId = rs.getInt(11);
        rec.sideAGuildId = readUnsignedLong(rs, 12);
        rec.sideAGuildName = nonNull(rs.getString(13));
        rec.sideBGuildId = readUnsignedLong(rs, 14);
        rec.sideBGuildName = nonNull(rs.getString(15));
        byte[] payload = rs.getBytes(16);
        try {
            rec.decodeMembersPayload(payload);
        } catch (InvalidProtocolBufferException e) {
            throw new SQLException("corrupt jianghu duel members_payload invite=" + Long.toUnsignedString(rec.duelInviteId), e);
        }
        rec.createdAtMs = readUnsignedLong(rs, 17);
        rec.expiresAtMs = readUnsignedLong(rs, 18);
        rec.confirmDeadlineMs = readUnsignedLong(rs, 19);
        rec.battleId = readUnsignedLong(rs, 20);
        return rec;
    }

    private static long readUnsignedLong(ResultSet rs, int col) throws SQLException {
        String raw = rs.getString(col);
        return raw == null || raw.isEmpty() ? 0L : Long.parseUnsignedLong(raw);
    }

    private static String nonNull(String s) {
        return s == null ? "" : s;
    }

    private static boolean isDuplicateKey(SQLException e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof SQLIntegrityConstraintViolationException) {
                return true;
            }
            if (t instanceof SQLException sql) {
                if (sql.getErrorCode() == 1062 || "23505".equals(sql.getSQLState())) {
                    return true;
                }
            }
        }
        return false;
    }
}
