package com.game.match.tournament;

import static com.game.match.tournament.TournamentLaunches.encode;
import static com.game.match.tournament.TournamentLaunches.entryStageOpen;
import static com.game.match.tournament.TournamentLaunches.lineupA;
import static com.game.match.tournament.TournamentLaunches.lineupB;
import static com.game.match.tournament.TournamentLaunches.mayWarmUp;
import static com.game.match.tournament.TournamentLaunches.resolveLineup;
import static com.game.match.tournament.TournamentSql.CAPTAIN;
import static com.game.match.tournament.TournamentSql.DB;
import static com.game.match.tournament.TournamentSql.DISBANDED;
import static com.game.match.tournament.TournamentSql.DRAFT;
import static com.game.match.tournament.TournamentSql.FORFEIT;
import static com.game.match.tournament.TournamentSql.GATE_PAIRING;
import static com.game.match.tournament.TournamentSql.GATE_SPECTATOR;
import static com.game.match.tournament.TournamentSql.INTERMISSION;
import static com.game.match.tournament.TournamentSql.INVITE_ACCEPTED;
import static com.game.match.tournament.TournamentSql.INVITE_DECLINED;
import static com.game.match.tournament.TournamentSql.INVITE_EXPIRED;
import static com.game.match.tournament.TournamentSql.INVITE_PENDING;
import static com.game.match.tournament.TournamentSql.IN_BATTLE;
import static com.game.match.tournament.TournamentSql.KNOCKOUT;
import static com.game.match.tournament.TournamentSql.PHASE_KNOCKOUT;
import static com.game.match.tournament.TournamentSql.PHASE_QUALIFIER;
import static com.game.match.tournament.TournamentSql.PHASE_WARMUP;
import static com.game.match.tournament.TournamentSql.QUALIFIER;
import static com.game.match.tournament.TournamentSql.READY;
import static com.game.match.tournament.TournamentSql.REGISTERED;
import static com.game.match.tournament.TournamentSql.REGISTRATION;
import static com.game.match.tournament.TournamentSql.SETTLED;
import static com.game.match.tournament.TournamentSql.STARTER;
import static com.game.match.tournament.TournamentSql.SUBSTITUTE;
import static com.game.match.tournament.TournamentSql.TALLY_CHEER;
import static com.game.match.tournament.TournamentSql.TALLY_PREDICT_A;
import static com.game.match.tournament.TournamentSql.TALLY_PREDICT_B;
import static com.game.match.tournament.TournamentSql.TALLY_REGISTERED;
import static com.game.match.tournament.TournamentSql.WAITING;
import static com.game.match.tournament.TournamentSql.addTally;
import static com.game.match.tournament.TournamentSql.exec;
import static com.game.match.tournament.TournamentSql.expireInvites;
import static com.game.match.tournament.TournamentSql.gameBattleIds;
import static com.game.match.tournament.TournamentSql.list;
import static com.game.match.tournament.TournamentSql.lockGate;
import static com.game.match.tournament.TournamentSql.lockMatch;
import static com.game.match.tournament.TournamentSql.lockSquad;
import static com.game.match.tournament.TournamentSql.members;
import static com.game.match.tournament.TournamentSql.nextStamp;
import static com.game.match.tournament.TournamentSql.number;
import static com.game.match.tournament.TournamentSql.numbers;
import static com.game.match.tournament.TournamentSql.one;
import static com.game.match.tournament.TournamentSql.roleLocked;
import static com.game.match.tournament.TournamentSql.season;
import static com.game.match.tournament.TournamentSql.squad;
import static com.game.match.tournament.TournamentSql.squadIdOf;
import static com.game.match.tournament.TournamentSql.squadsById;
import static com.game.match.tournament.TournamentSql.tallySums;
import static com.game.table.MatchErrorTip.match_error.kMatchInternal_VALUE;
import static com.game.table.MatchErrorTip.match_error.kMatchTournamentAlreadyCheered_VALUE;
import static com.game.table.MatchErrorTip.match_error.kMatchTournamentAlreadyInSquad_VALUE;
import static com.game.table.MatchErrorTip.match_error.kMatchTournamentEmblemInvalid_VALUE;
import static com.game.table.MatchErrorTip.match_error.kMatchTournamentInviteNotFound_VALUE;
import static com.game.table.MatchErrorTip.match_error.kMatchTournamentLineupInvalid_VALUE;
import static com.game.table.MatchErrorTip.match_error.kMatchTournamentMatchNotReady_VALUE;
import static com.game.table.MatchErrorTip.match_error.kMatchTournamentMemberNotEnough_VALUE;
import static com.game.table.MatchErrorTip.match_error.kMatchTournamentNotCaptain_VALUE;
import static com.game.table.MatchErrorTip.match_error.kMatchTournamentNotOpen_VALUE;
import static com.game.table.MatchErrorTip.match_error.kMatchTournamentPredictionClosed_VALUE;
import static com.game.table.MatchErrorTip.match_error.kMatchTournamentPredictionTargetInvalid_VALUE;
import static com.game.table.MatchErrorTip.match_error.kMatchTournamentQualifierLimit_VALUE;
import static com.game.table.MatchErrorTip.match_error.kMatchTournamentRewardUnavailable_VALUE;
import static com.game.table.MatchErrorTip.match_error.kMatchTournamentSquadFull_VALUE;
import static com.game.table.MatchErrorTip.match_error.kMatchTournamentSquadLocked_VALUE;
import static com.game.table.MatchErrorTip.match_error.kMatchTournamentSquadNameInvalid_VALUE;
import static com.game.table.MatchErrorTip.match_error.kMatchTournamentSquadNotFound_VALUE;
import static com.game.table.MatchErrorTip.match_error.kMatchTournamentStageClosed_VALUE;
import static com.game.table.MatchErrorTip.match_error.kMatchTournamentWarmupUnavailable_VALUE;
import static com.game.table.TeamErrorTip.team_error.kTeamInviteLimit_VALUE;
import static com.game.table.TeamErrorTip.team_error.kTeamMemberNotReady_VALUE;
import static com.game.table.TeamErrorTip.team_error.kTeamPlayerNotFound_VALUE;

import com.game.match.feature.pb.MatchTournamentCheerRow;
import com.game.match.feature.pb.MatchTournamentInviteRow;
import com.game.match.feature.pb.MatchTournamentMatchRow;
import com.game.match.feature.pb.MatchTournamentMemberRow;
import com.game.match.feature.pb.MatchTournamentPredictionRow;
import com.game.match.feature.pb.MatchTournamentRewardRow;
import com.game.match.feature.pb.MatchTournamentSeasonRow;
import com.game.match.feature.pb.MatchTournamentSquadRow;
import com.game.match.rating.RatingSqlErrors;
import com.game.proto.BattlePlayerSnapshot;
import com.game.proto.TournamentBattleContext;
import com.game.proto.TournamentLeylineElement;
import com.game.proto.contracts.kafka.BattleResultEvent;
import com.game.proto.match.GetTournamentHighlightsResponse;
import com.game.proto.match.GetTournamentOverviewResponse;
import com.game.proto.match.GetTournamentPredictionBoardResponse;
import com.game.proto.match.ListTournamentStandingsResponse;
import com.game.proto.match.TournamentInviteView;
import com.game.proto.match.TournamentMatchPhase;
import com.game.proto.match.TournamentMatchState;
import com.game.proto.match.TournamentMatchView;
import com.game.proto.match.TournamentPlayerRewardView;
import com.game.proto.match.TournamentRewardDeliveryState;
import com.game.proto.match.TournamentSeasonView;
import com.game.proto.match.TournamentSquadView;
import com.google.protobuf.Message;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import javax.sql.DataSource;

/**
 * 群仙问道赛的权威存储（规则与 Go 版 {@code go/match/internal/authority/tournament*.go} 一致）。玩家的每一笔写入都在这里，一律经
 * {@link #asPlayer} 先锁本人的角色行；赛季推进、战果、开局与配对、只读页面各在自己的类里，这里只转一手。锁序见 {@link TournamentSql}。
 */
public final class TournamentStore {

    /** 一人同时最多有多少张未过期、没应答的邀请：再多总览也列不完，攒着只是给别人刷屏用。 */
    static final int PENDING_INVITE_CAP = 20;
    private static final long DEFAULT_INVITE_TTL_SEC = 259_200;
    /** 解散的队要让出队名：归一化名换成带队号的，截到列宽以内。 */
    private static final int MAX_NAME_NORM = 190;

    /** 规则不允许，提示码直接回给客户端。 */
    public static final class DomainException extends RuntimeException {
        private final int tipId;

        public DomainException(int tipId) {
            super("tournament tip=" + tipId, null, false, false);
            this.tipId = tipId;
        }

        public int tipId() {
            return tipId;
        }
    }

    /** @param squad 踢人时是踢完以后的队，自己退队为 null */
    public record LeaveOutcome(boolean disbanded, TournamentSquadView squad) {
    }

    /**
     * 一局的开局规格。
     *
     * @param view    转就绪时的对局视图；局序、比分、灵脉与两队的队名队徽都取自它
     * @param readyMs 这次就绪的时刻，与对局号、局序一起是开局意图的键
     */
    public record LaunchSpec(TournamentMatchView view, long readyMs, int battleConfigId, List<Long> teamA, List<Long> teamB) {

        public long matchId() {
            return view.getMatchId();
        }

        public int gameIndex() {
            return view.getCurrentGameIndex();
        }

        public TournamentBattleContext toBattleContext(int skillBanSlotsPerTeam) {
            return TournamentBattleContext.newBuilder()
                    .setSeasonId(view.getSeasonId())
                    .setMatchId(view.getMatchId())
                    .setBestOf(view.getBestOf())
                    .setGameIndex(view.getCurrentGameIndex())
                    .setWinsA(view.getWinsA())
                    .setWinsB(view.getWinsB())
                    .setLeylineElement(view.getCurrentLeylineElement())
                    .setSquadAId(view.getSquadAId())
                    .setSquadAName(view.getSquadAName())
                    .setSquadBId(view.getSquadBId())
                    .setSquadBName(view.getSquadBName())
                    .setSquadAEmblemId(view.getSquadAEmblemId())
                    .setSquadBEmblemId(view.getSquadBEmblemId())
                    .setIsWarmup(view.getPhase() == TournamentMatchPhase.TOURNAMENT_MATCH_PHASE_WARMUP)
                    .setIsThirdPlace(view.getIsThirdPlace())
                    .setSkillBanSlotsPerTeam(skillBanSlotsPerTeam)
                    .build();
        }

        /** 开打以后回给队长的对局视图。 */
        TournamentMatchView launched(long battleId) {
            return view.toBuilder().setBattleId(battleId).setState(TournamentMatchState.TOURNAMENT_MATCH_STATE_IN_BATTLE)
                    .setIntermissionDeadlineMs(0L).build();
        }
    }

    /** @param launch 这次就绪转成的开局规格；还没就绪为 null */
    public record PrepareMatchOutcome(TournamentMatchView match, LaunchSpec launch) {
    }

    public record ClaimableReward(long rewardId, int seasonId, int tierKind, int tierId, byte[] attachments, String mailTitle, String mailBody) {
    }

    public record PredictOutcome(int countA, int countB) {
    }

    /** 去掉一人以后的草稿队与剩下的名单；名单空了就是解散。 */
    record DraftSquad(MatchTournamentSquadRow squad, List<MatchTournamentMemberRow> members) {
    }

    private final TournamentSql sql;
    private final TournamentTables tables;
    private final TournamentViews views;
    private final TournamentFighters.Source fighters;
    private final TournamentResults results;
    private final TournamentSeasons seasons;
    private final TournamentLaunches launches;
    private final TournamentReads reads;

    public TournamentStore(DataSource dataSource, TournamentTables tables, TournamentFighters.Source fighters, LongSupplier clockMs) {
        this.sql = new TournamentSql(dataSource, clockMs);
        this.tables = tables;
        this.views = new TournamentViews(tables.rule());
        this.fighters = fighters;
        this.results = new TournamentResults(sql, tables);
        this.seasons = new TournamentSeasons(sql, tables, results);
        this.launches = new TournamentLaunches(sql, tables, views, fighters, results);
        this.reads = new TournamentReads(sql, tables, views, seasons);
    }

    public TournamentTables tables() {
        return tables;
    }

    public long nowMs() {
        return sql.now();
    }

    static DomainException reject(int tipId) {
        return new DomainException(tipId);
    }

    // ---- 写入的共同开头 ----

    @FunctionalInterface
    private interface PlayerWork<T> {
        T run(Connection c, MatchTournamentSeasonRow season, long now) throws SQLException;
    }

    /** 一笔玩家写入：锁住本人的角色行、读到当前赛季再做。 */
    private <T> T asPlayer(long playerId, PlayerWork<T> work) throws SQLException {
        requireOpen();
        return sql.inTx(c -> {
            TournamentSql.lockRole(c, playerId);
            long now = sql.now();
            return work.run(c, seasons.ensure(c, now), now);
        });
    }

    private void requireOpen() {
        if (!tables.rule().getEnabled()) {
            throw reject(kMatchTournamentNotOpen_VALUE);
        }
    }

    private static void requireStage(MatchTournamentSeasonRow season, int stage) {
        if (season.getStage() != stage) {
            throw reject(kMatchTournamentStageClosed_VALUE);
        }
    }

    private static long requireSquadId(Connection c, MatchTournamentSeasonRow season, long playerId) throws SQLException {
        long squadId = squadIdOf(c, season.getSeasonId(), playerId);
        if (squadId == 0L) {
            throw reject(kMatchTournamentSquadNotFound_VALUE);
        }
        return squadId;
    }

    /** 锁住本人当队长的那支队。 */
    private static MatchTournamentSquadRow lockAsCaptain(Connection c, long squadId, long captainId) throws SQLException {
        MatchTournamentSquadRow squad = lockSquad(c, squadId);
        if (squad == null || squad.getCaptainPlayerId() != captainId) {
            throw reject(kMatchTournamentNotCaptain_VALUE);
        }
        return squad;
    }

    private static void requireDraft(MatchTournamentSquadRow squad) {
        if (squad.getState() != DRAFT) {
            throw reject(kMatchTournamentSquadLocked_VALUE);
        }
    }

    /** 插一行；主键或唯一键撞上按 {@code tip} 拒绝，整笔回滚。 */
    private static void insertOrReject(Connection c, Message row, int tip) throws SQLException {
        try {
            DB.insert(c, row);
        } catch (SQLException e) {
            if (RatingSqlErrors.isDuplicateKey(e)) {
                throw reject(tip);
            }
            throw e;
        }
    }

    /** 写完以后回给本人的战队；助威数在事务里读最新值。 */
    private static TournamentSquadView squadView(Connection c, int stage, MatchTournamentSquadRow squad) throws SQLException {
        return TournamentViews.squadInStage(stage, squad, members(c, squad.getSquadId())).toBuilder()
                .setCheerCount(tallySums(c, squad.getSeasonId(), TALLY_CHEER, List.of(squad.getSquadId())).getOrDefault(squad.getSquadId(), 0))
                .build();
    }

    // ---- 建队、邀请、进出、名单 ----

    /** @param squadName 已过内容审核；{@code squadId} 是事务外取好的永久号 */
    public TournamentSquadView createSquad(long playerId, String playerName, int zoneId, String squadName, int emblemId, long squadId) throws SQLException {
        requireOpen();
        TournamentRules.NormalizedName name = TournamentRules.normalizeSquadName(squadName).orElseThrow(() -> reject(kMatchTournamentSquadNameInvalid_VALUE));
        int emblem = TournamentRules.normalizeEmblemId(emblemId).orElseThrow(() -> reject(kMatchTournamentEmblemInvalid_VALUE));
        if (playerId == 0L || squadId == 0L) {
            throw reject(kMatchInternal_VALUE);
        }
        return asPlayer(playerId, (c, season, now) -> {
            requireStage(season, REGISTRATION);
            // 已在队里的先挡掉，不白插一支队；防一人双队靠的是成员表主键，下面插成员行撞上就整笔回滚
            if (squadIdOf(c, season.getSeasonId(), playerId) != 0L) {
                throw reject(kMatchTournamentAlreadyInSquad_VALUE);
            }
            MatchTournamentSquadRow squad = MatchTournamentSquadRow.newBuilder().setSquadId(squadId).setSeasonId(season.getSeasonId())
                    .setName(name.display()).setNameNorm(name.norm()).setCaptainPlayerId(playerId).setState(DRAFT).setMemberCount(1)
                    .setUpdatedMs(now).setEmblemId(emblem).build();
            insertOrReject(c, squad, kMatchTournamentSquadNameInvalid_VALUE);
            MatchTournamentMemberRow captain = newMember(squad, playerId, playerName, zoneId, CAPTAIN, 1, now);
            insertOrReject(c, captain, kMatchTournamentAlreadyInSquad_VALUE);
            return TournamentViews.squad(squad, List.of(captain));
        });
    }

    private static MatchTournamentMemberRow newMember(MatchTournamentSquadRow squad, long playerId, String name, int zoneId, int role, int slot, long now) {
        return MatchTournamentMemberRow.newBuilder().setSeasonId(squad.getSeasonId()).setPlayerId(playerId).setSquadId(squad.getSquadId())
                .setRole(role).setStarterSlot(slot).setPlayerName(name).setZoneId(zoneId).setJoinedMs(now).build();
    }

    public TournamentInviteView inviteMember(long captainId, long targetId, String inviterName) throws SQLException {
        requireOpen();
        if (captainId == 0L || targetId == 0L || captainId == targetId) {
            throw reject(kMatchTournamentLineupInvalid_VALUE);
        }
        return sql.inTx(c -> {
            // 邀请要在对方名下写一行，两人的角色行按号升序一起锁：对方不存在、已删角就拒；几个队长同时邀他时下面的上限也数得准
            for (long id : Stream.of(captainId, targetId).sorted(Long::compareUnsigned).toList()) {
                if (!roleLocked(c, id)) {
                    throw reject(id == targetId ? kTeamPlayerNotFound_VALUE : kMatchInternal_VALUE);
                }
            }
            long now = sql.now();
            MatchTournamentSeasonRow season = seasons.ensure(c, now);
            requireStage(season, REGISTRATION);
            MatchTournamentSquadRow squad = lockAsCaptain(c, requireSquadId(c, season, captainId), captainId);
            requireDraft(squad);
            if (squad.getMemberCount() >= season.getRosterMaxSize()) {
                throw reject(kMatchTournamentSquadFull_VALUE);
            }
            if (squadIdOf(c, season.getSeasonId(), targetId) != 0L) {
                throw reject(kMatchTournamentAlreadyInSquad_VALUE);
            }
            if (number(c, "SELECT COUNT(*) FROM match_tournament_invite WHERE invitee_player_id=? AND state=? AND expires_ms>? AND squad_id<>?",
                    targetId, INVITE_PENDING, now, squad.getSquadId()) >= PENDING_INVITE_CAP) {
                throw reject(kTeamInviteLimit_VALUE);
            }
            long ttlSec = Integer.toUnsignedLong(tables.rule().getInviteTtlSeconds());
            long expiresMs = now + (ttlSec == 0L ? DEFAULT_INVITE_TTL_SEC : ttlSec) * 1000L;
            exec(c, "INSERT INTO match_tournament_invite(squad_id,invitee_player_id,season_id,inviter_player_id,state,created_ms,expires_ms) VALUES(?,?,?,?,?,?,?)"
                            + " ON DUPLICATE KEY UPDATE inviter_player_id=VALUES(inviter_player_id),state=VALUES(state),created_ms=VALUES(created_ms),expires_ms=VALUES(expires_ms)",
                    squad.getSquadId(), targetId, season.getSeasonId(), captainId, INVITE_PENDING, now, expiresMs);
            return TournamentInviteView.newBuilder().setSquadId(squad.getSquadId()).setSeasonId(season.getSeasonId()).setSquadName(squad.getName())
                    .setInviterPlayerId(captainId).setInviterName(inviterName).setCurrentMemberCount(squad.getMemberCount())
                    .setRosterMaxSize(season.getRosterMaxSize()).setCreatedMs(now).setExpiresMs(expiresMs).build();
        });
    }

    /** @return 接受时是入队以后的队，拒绝为 null */
    public TournamentSquadView respondInvite(long playerId, String playerName, int zoneId, long squadId, boolean accept) throws SQLException {
        return asPlayer(playerId, (c, season, now) -> {
            int seasonId = season.getSeasonId();
            // 其后的锁序同发邀、报名、解散与切海选：本队 → 邀请，反过来会和队长同时重邀或报名互等。拒绝只改自己那张邀请，不锁队
            MatchTournamentSquadRow squad = accept ? lockSquad(c, squadId) : null;
            if (accept && squadIdOf(c, seasonId, playerId) != 0L) {
                throw reject(kMatchTournamentAlreadyInSquad_VALUE); // 先于邀请判：入队时其余邀请已清掉，再往下会回成「邀请不存在」
            }
            MatchTournamentInviteRow invite = one(c, MatchTournamentInviteRow.class, "squad_id=? AND invitee_player_id=? FOR UPDATE", squadId, playerId);
            if (invite == null || invite.getSeasonId() != seasonId || invite.getState() != INVITE_PENDING || invite.getExpiresMs() <= now) {
                throw reject(kMatchTournamentInviteNotFound_VALUE);
            }
            if (!accept) {
                DB.updateFieldsByPk(c, invite.toBuilder().setState(INVITE_DECLINED).build(), "state");
                return null;
            }
            requireStage(season, REGISTRATION);
            if (squad == null) {
                throw reject(kMatchTournamentSquadNotFound_VALUE);
            }
            requireDraft(squad);
            if (squad.getMemberCount() >= season.getRosterMaxSize()) {
                throw reject(kMatchTournamentSquadFull_VALUE);
            }
            // 首发位没满就占下一个空位，满了当替补
            Set<Integer> taken = members(c, squadId).stream().map(MatchTournamentMemberRow::getStarterSlot).collect(Collectors.toSet());
            int slot = IntStream.rangeClosed(1, season.getBattleTeamSize()).filter(s -> !taken.contains(s)).findFirst().orElse(0);
            insertOrReject(c, newMember(squad, playerId, playerName, zoneId, slot > 0 ? STARTER : SUBSTITUTE, slot, now), kMatchTournamentAlreadyInSquad_VALUE);
            MatchTournamentSquadRow joined = squad.toBuilder().setMemberCount(squad.getMemberCount() + 1).setUpdatedMs(now).build();
            DB.updateFieldsByPk(c, joined, "member_count", "updated_ms");
            DB.updateFieldsByPk(c, invite.toBuilder().setState(INVITE_ACCEPTED).build(), "state");
            exec(c, "UPDATE match_tournament_invite SET state=? WHERE invitee_player_id=? AND season_id=? AND state=? AND squad_id<>?",
                    INVITE_EXPIRED, playerId, seasonId, INVITE_PENDING, squadId);
            return TournamentViews.squad(joined, members(c, squadId));
        });
    }

    /** 退队、队长踢人；走的是最后一人就解散。{@code targetPlayerId} 为 0 是自己退。 */
    public LeaveOutcome leaveSquad(long actorId, long targetPlayerId) throws SQLException {
        long target = targetPlayerId == 0L ? actorId : targetPlayerId;
        return asPlayer(actorId, (c, season, now) -> {
            requireStage(season, REGISTRATION);
            MatchTournamentSquadRow squad = lockSquad(c, requireSquadId(c, season, actorId));
            requireDraft(squad);
            if (target != actorId && squad.getCaptainPlayerId() != actorId) {
                throw reject(kMatchTournamentNotCaptain_VALUE);
            }
            if (squadIdOf(c, season.getSeasonId(), target) != squad.getSquadId()) {
                throw reject(kMatchTournamentSquadNotFound_VALUE);
            }
            DraftSquad left = removeDraftMember(c, squad, target, now);
            return new LeaveOutcome(left.members().isEmpty(), target == actorId ? null : TournamentViews.squad(left.squad(), left.members()));
        });
    }

    /** 从草稿队里去掉一人（退队、踢人、删角共用；调用方已锁住这支队）。走的是最后一人就解散，走的是队长就交给名单里的下一位。 */
    static DraftSquad removeDraftMember(Connection c, MatchTournamentSquadRow squad, long playerId, long now) throws SQLException {
        exec(c, "DELETE FROM match_tournament_member WHERE season_id=? AND player_id=?", squad.getSeasonId(), playerId);
        // 本队的热身等待单记着旧阵容，走的人可能在里面（配对只复核队的状态与人数，不逐人复核）：关单，队长按新名单重新按开始。锁序：本队 → 对局
        exec(c, "UPDATE match_tournament_match SET state=?,finished_ms=?,updated_ms=GREATEST(?,updated_ms+1) WHERE season_id=? AND phase=? AND squad_a_id=? AND state=?",
                FORFEIT, now, now, squad.getSeasonId(), PHASE_WARMUP, squad.getSquadId(), WAITING);
        List<MatchTournamentMemberRow> remaining = members(c, squad.getSquadId());
        MatchTournamentSquadRow.Builder left = squad.toBuilder().setMemberCount(remaining.size()).setUpdatedMs(now);
        if (remaining.isEmpty()) {
            String released = "__disbanded_" + Long.toUnsignedString(squad.getSquadId()) + "_" + squad.getNameNorm();
            left.setState(DISBANDED).setNameNorm(released.length() > MAX_NAME_NORM ? released.substring(0, MAX_NAME_NORM) : released);
            expireInvites(c, List.of(squad.getSquadId()));
        } else if (playerId == squad.getCaptainPlayerId()) {
            // 名单按角色、首发位、入队时间排，第一位就是首发位最靠前的首发，没有首发就是最早入队的替补
            MatchTournamentMemberRow next = remaining.getFirst();
            next = next.toBuilder().setRole(CAPTAIN).setStarterSlot(Math.max(next.getStarterSlot(), 1)).build();
            remaining.set(0, next);
            left.setCaptainPlayerId(next.getPlayerId());
            DB.updateFieldsByPk(c, next, "role", "starter_slot");
        }
        MatchTournamentSquadRow updated = left.build();
        DB.updateFieldsByPk(c, updated, "state", "name_norm", "captain_player_id", "member_count", "updated_ms");
        return new DraftSquad(updated, remaining);
    }

    /** 队长定首发；其余当替补。报名锁定以后名单不变，首发仍可换。 */
    public TournamentSquadView updateLineup(long captainId, List<Long> starterIds) throws SQLException {
        return asPlayer(captainId, (c, season, now) -> {
            if (season.getStage() == SETTLED) {
                throw reject(kMatchTournamentStageClosed_VALUE);
            }
            MatchTournamentSquadRow squad = lockAsCaptain(c, requireSquadId(c, season, captainId), captainId);
            List<MatchTournamentMemberRow> members = members(c, squad.getSquadId());
            if (starterIds.size() != season.getBattleTeamSize() || new HashSet<>(starterIds).size() != starterIds.size()
                    || !members.stream().map(MatchTournamentMemberRow::getPlayerId).toList().containsAll(starterIds)) {
                throw reject(kMatchTournamentLineupInvalid_VALUE);
            }
            for (MatchTournamentMemberRow m : members) {
                int slot = starterIds.indexOf(m.getPlayerId()) + 1;
                int role = m.getPlayerId() == captainId ? CAPTAIN : slot > 0 ? STARTER : SUBSTITUTE;
                DB.updateFieldsByPk(c, m.toBuilder().setRole(role).setStarterSlot(slot).build(), "role", "starter_slot");
            }
            DB.updateFieldsByPk(c, squad.toBuilder().setUpdatedMs(now).build(), "updated_ms");
            return squadView(c, season.getStage(), squad);
        });
    }

    /** 队长锁定报名，之后不再增删队员。已报名的再按一次原样返回。 */
    public TournamentSquadView registerSquad(long captainId) throws SQLException {
        return asPlayer(captainId, (c, season, now) -> {
            requireStage(season, REGISTRATION);
            MatchTournamentSquadRow squad = lockAsCaptain(c, requireSquadId(c, season, captainId), captainId);
            if (squad.getState() == REGISTERED) {
                return squadView(c, season.getStage(), squad);
            }
            requireDraft(squad);
            if (squad.getMemberCount() < season.getBattleTeamSize()) {
                throw reject(kMatchTournamentMemberNotEnough_VALUE);
            }
            MatchTournamentSquadRow registered = squad.toBuilder().setState(REGISTERED).setRegisteredMs(now).setUpdatedMs(now)
                    .setStandingsKey(TournamentRules.standingsKey(0, 0, 0, now, season.getRegistrationStartMs())).build();
            DB.updateFieldsByPk(c, registered, "state", "registered_ms", "standings_key", "updated_ms");
            addTally(c, season.getSeasonId(), TALLY_REGISTERED, season.getSeasonId(), captainId, 1, now);
            expireInvites(c, List.of(squad.getSquadId()));
            return squadView(c, season.getStage(), registered);
        });
    }

    public TournamentSquadView updateSquadEmblem(long captainId, int emblemId) throws SQLException {
        requireOpen();
        if (!TournamentRules.isValidEmblemId(emblemId)) {
            throw reject(kMatchTournamentEmblemInvalid_VALUE);
        }
        return asPlayer(captainId, (c, season, now) -> {
            if (season.getStage() == SETTLED) {
                throw reject(kMatchTournamentStageClosed_VALUE);
            }
            MatchTournamentSquadRow squad = lockAsCaptain(c, requireSquadId(c, season, captainId), captainId);
            if (squad.getState() == DISBANDED) {
                throw reject(kMatchTournamentSquadNotFound_VALUE);
            }
            squad = squad.toBuilder().setEmblemId(emblemId).setUpdatedMs(now).build();
            DB.updateFieldsByPk(c, squad, "emblem_id", "updated_ms");
            return squadView(c, season.getStage(), squad);
        });
    }

    // ---- 开始比赛、热身、禁灵脉 ----

    /**
     * 队长按下开始。淘汰赛：本方就绪；双方都就绪、都能开战、有共同机房就转就绪并带回开局规格，由上层立即开局。
     * 海选：只登记或刷新本队的等待单，配对由 {@link #pair} 锁住两队后复核着做。已就绪或在打的原样返回：开局用的是就绪那一刻的阵容。
     *
     * @param newMatchId 事务外取好的对局号，只在新挂等待单时用
     */
    public PrepareMatchOutcome prepareMatch(long captainId, long matchId, List<Long> lineupIds, long newMatchId) throws SQLException {
        return asPlayer(captainId, (c, season, now) -> {
            int stage = season.getStage();
            if (stage != QUALIFIER && stage != KNOCKOUT) {
                throw reject(kMatchTournamentStageClosed_VALUE);
            }
            long squadId = requireSquadId(c, season, captainId);
            if (stage == QUALIFIER) {
                lockGate(c, season.getSeasonId(), GATE_PAIRING, squadId);
            }
            MatchTournamentSquadRow squad = lockAsCaptain(c, squadId, captainId);
            // 等锁的工夫里切阶段的事务可能刚提交：锁到以后重读阶段，变了让队长按新阶段重来
            if (squad.getState() != REGISTERED || TournamentViews.awaitingRank(stage, squad) || season(c, season.getSeasonId()).getStage() != stage) {
                throw reject(kMatchTournamentStageClosed_VALUE);
            }
            List<Long> lineup = resolveLineup(members(c, squadId), lineupIds, season.getBattleTeamSize());
            return stage == KNOCKOUT ? prepareKnockout(c, season, squadId, matchId, lineup, now)
                    : new PrepareMatchOutcome(enterQualifier(c, season, squad, lineup, newMatchId, now), null);
        });
    }

    private PrepareMatchOutcome prepareKnockout(Connection c, MatchTournamentSeasonRow season, long squadId, long matchId, List<Long> lineup, long now)
            throws SQLException {
        MatchTournamentMatchRow m = matchId != 0L ? lockMatch(c, matchId) : lockSquadMatch(c, season.getSeasonId(), PHASE_KNOCKOUT, squadId, "1,2,3,7");
        if (m == null || m.getSeasonId() != season.getSeasonId() || m.getPhase() != PHASE_KNOCKOUT || m.getSquadAId() == 0L || m.getSquadBId() == 0L
                || m.getSquadAId() != squadId && m.getSquadBId() != squadId) {
            throw reject(kMatchTournamentMatchNotReady_VALUE);
        }
        Map<Long, MatchTournamentSquadRow> squads = squadsById(c, List.of(m.getSquadAId(), m.getSquadBId()));
        List<Long> gameIds = gameBattleIds(c, m.getMatchId());
        if (m.getState() == READY || m.getState() == IN_BATTLE) {
            return new PrepareMatchOutcome(views.match(m, squads, gameIds), null);
        }
        // 过了本场截止的由驱动裁决，不再开
        if (m.getState() != WAITING && m.getState() != INTERMISSION || m.getDeadlineMs() > 0L && now >= m.getDeadlineMs()) {
            throw reject(kMatchTournamentMatchNotReady_VALUE);
        }
        MatchTournamentMatchRow mine = (m.getSquadAId() == squadId ? m.toBuilder().setLineupA(encode(lineup)).setReadyA(true)
                : m.toBuilder().setLineupB(encode(lineup)).setReadyB(true)).build();
        List<Long> a = lineupA(mine);
        List<Long> b = lineupB(mine);
        TournamentFighters able = fighters.load(c, Stream.concat(a.stream(), b.stream()).toList(), now);
        if (!able.canFight(lineup)) {
            throw reject(kTeamMemberNotReady_VALUE);
        }
        // 对方先按过就绪、此刻却凑不齐能开战的阵容（掉线、在别处排队或对局）：撤掉它的就绪，等它回来重新按开始
        boolean readyA = mine.getReadyA() && able.canFight(a);
        boolean readyB = mine.getReadyB() && able.canFight(b);
        MatchTournamentMatchRow.Builder next = mine.toBuilder().setReadyA(readyA).setReadyB(readyB).setUpdatedMs(nextStamp(now, m.getUpdatedMs()));
        boolean launch = readyA && readyB && able.canFight(a, b);
        if (launch) {
            next.setState(READY).setIntermissionDeadlineMs(0L);
        }
        MatchTournamentMatchRow saved = next.build();
        DB.updateByPk(c, saved);
        return new PrepareMatchOutcome(views.match(saved, squads, gameIds),
                launch ? launches.spec(saved, squads.get(m.getSquadAId()), squads.get(m.getSquadBId()), gameIds) : null);
    }

    private TournamentMatchView enterQualifier(Connection c, MatchTournamentSeasonRow season, MatchTournamentSquadRow squad, List<Long> lineup,
                                               long newMatchId, long now) throws SQLException {
        // 已进对阵树或已到淘汰赛开始时刻的队不再登记
        if (now >= season.getKnockoutStartMs() || squad.getSeedRank() != 0) {
            throw reject(kMatchTournamentStageClosed_VALUE);
        }
        if (squad.getQualifierPlayed() >= tables.rule().getQualifierMaxMatches()) {
            throw reject(kMatchTournamentQualifierLimit_VALUE);
        }
        MatchTournamentMatchRow existing = lockSquadMatch(c, season.getSeasonId(), PHASE_QUALIFIER, squad.getSquadId(), "1,2,3");
        if (existing != null && existing.getState() != WAITING) {
            return matchView(c, existing);
        }
        requireAble(c, lineup, now);
        MatchTournamentMatchRow.Builder entry = existing != null ? existing.toBuilder()
                : newEntry(season, PHASE_QUALIFIER, squad.getQualifierPlayed() + 1, squad.getSquadId(), newMatchId, now);
        return matchView(c, saveEntry(c, existing == null, entry.setLineupA(encode(lineup)), now));
    }

    /**
     * 零积分热身约战：只登记或刷新本队的热身等待单，配对由 {@link #pair} 做；已有就绪或在打的热身原样返回。
     *
     * @param targetSquadId 点名约战的对手，0 是随机池
     */
    public TournamentMatchView prepareWarmup(long captainId, long targetSquadId, int leylineChoice, List<Long> lineupIds, long newMatchId) throws SQLException {
        requireOpen();
        if (!tables.rule().getWarmupSparEnabled()) {
            throw reject(kMatchTournamentWarmupUnavailable_VALUE);
        }
        int leyline = TournamentRules.isValidLeylineElement(TournamentLeylineElement.forNumber(leylineChoice)) ? leylineChoice : 0;
        return asPlayer(captainId, (c, season, now) -> {
            int seasonId = season.getSeasonId();
            if (!entryStageOpen(season.getStage(), PHASE_WARMUP) || now >= season.getKnockoutStartMs()) {
                throw reject(kMatchTournamentStageClosed_VALUE);
            }
            long squadId = requireSquadId(c, season, captainId);
            lockGate(c, seasonId, GATE_PAIRING, squadId);
            MatchTournamentSquadRow squad = lockAsCaptain(c, squadId, captainId);
            if (squad.getState() != DRAFT && squad.getState() != REGISTERED) {
                throw reject(kMatchTournamentWarmupUnavailable_VALUE);
            }
            if (!entryStageOpen(season(c, seasonId).getStage(), PHASE_WARMUP)) {
                throw reject(kMatchTournamentStageClosed_VALUE); // 锁本队时切到淘汰赛的事务刚提交
            }
            if (squad.getMemberCount() < season.getBattleTeamSize()) {
                throw reject(kMatchTournamentMemberNotEnough_VALUE);
            }
            if (targetSquadId != 0L && (targetSquadId == squadId || !mayWarmUp(season, squad(c, targetSquadId)))) {
                throw reject(kMatchTournamentWarmupUnavailable_VALUE);
            }
            List<Long> lineup = resolveLineup(members(c, squadId), lineupIds, season.getBattleTeamSize());
            MatchTournamentMatchRow active = lockSquadMatch(c, seasonId, PHASE_WARMUP, squadId, "2,3");
            if (active != null) {
                return matchView(c, active);
            }
            requireAble(c, lineup, now);
            MatchTournamentMatchRow waiting = one(c, MatchTournamentMatchRow.class, "season_id=? AND phase=? AND squad_a_id=? AND state=? LIMIT 1 FOR UPDATE",
                    seasonId, PHASE_WARMUP, squadId, WAITING);
            MatchTournamentMatchRow.Builder entry = waiting != null ? waiting.toBuilder() : newEntry(season, PHASE_WARMUP, 1, squadId, newMatchId, now);
            return matchView(c, saveEntry(c, waiting == null,
                    entry.setSquadBId(targetSquadId).setCurrentLeylineElement(leyline).setLineupA(encode(lineup)), now));
        });
    }

    private void requireAble(Connection c, List<Long> lineup, long now) throws SQLException {
        if (!fighters.load(c, lineup, now).canFight(lineup)) {
            throw reject(kTeamMemberNotReady_VALUE);
        }
    }

    private TournamentMatchView matchView(Connection c, MatchTournamentMatchRow m) throws SQLException {
        return views.match(m, squadsById(c, List.of(m.getSquadAId(), m.getSquadBId())), List.of());
    }

    private static MatchTournamentMatchRow.Builder newEntry(MatchTournamentSeasonRow season, int phase, int round, long squadId, long matchId, long now) {
        if (matchId == 0L) {
            throw reject(kMatchInternal_VALUE);
        }
        return MatchTournamentMatchRow.newBuilder().setMatchId(matchId).setSeasonId(season.getSeasonId()).setPhase(phase).setRoundIndex(round)
                .setSquadAId(squadId).setReadyA(true).setState(WAITING).setScheduledStartMs(now).setDeadlineMs(season.getKnockoutStartMs())
                .setBestOf(1).setCurrentGameIndex(1);
    }

    /** 写等待单。刷新旧单时版本号变大，正按旧单配对的事务复核时会放弃。 */
    private static MatchTournamentMatchRow saveEntry(Connection c, boolean fresh, MatchTournamentMatchRow.Builder entry, long now) throws SQLException {
        MatchTournamentMatchRow saved = entry.setUpdatedMs(nextStamp(now, entry.getUpdatedMs())).build();
        if (fresh) {
            DB.insert(c, saved);
        } else {
            DB.updateByPk(c, saved);
        }
        return saved;
    }

    /** 锁住这支队在某一阶段、处于 {@code states} 的那场对局，有几场取轮次最早的；没有为 null。A、B 两边各有一条索引，所以逐边查。 */
    private static MatchTournamentMatchRow lockSquadMatch(Connection c, int seasonId, int phase, long squadId, String states) throws SQLException {
        MatchTournamentMatchRow found = null;
        for (String side : List.of("squad_a_id", "squad_b_id")) {
            MatchTournamentMatchRow m = one(c, MatchTournamentMatchRow.class,
                    "season_id=? AND " + side + "=? AND phase=? AND state IN(" + states + ") ORDER BY round_index LIMIT 1 FOR UPDATE", seasonId, squadId, phase);
            if (m != null && (found == null || m.getRoundIndex() < found.getRoundIndex())) {
                found = m;
            }
        }
        return found;
    }

    /** 三局两胜的首局双方就绪之前，两队队长各禁一条灵脉，当场按禁选结果重排三局的灵脉。 */
    public TournamentMatchView banLeyline(long captainId, long matchId, int leyline) throws SQLException {
        requireOpen();
        if (!tables.rule().getLeylineBanEnabled()) {
            throw reject(kMatchTournamentStageClosed_VALUE);
        }
        if (captainId == 0L || matchId == 0L || !TournamentRules.isValidLeylineElement(TournamentLeylineElement.forNumber(leyline))) {
            throw reject(kMatchTournamentMatchNotReady_VALUE);
        }
        return asPlayer(captainId, (c, season, now) -> {
            requireStage(season, KNOCKOUT);
            MatchTournamentMatchRow m = lockMatch(c, matchId);
            // 双方就绪那一刻的灵脉已写进开局规格，之后再改对不上正在开的那一局
            if (m == null || m.getSeasonId() != season.getSeasonId() || m.getPhase() != PHASE_KNOCKOUT || m.getState() != WAITING || m.getBestOf() < 3
                    || m.getWinsA() > 0 || m.getWinsB() > 0 || m.getSquadAId() == 0L || m.getSquadBId() == 0L) {
                throw reject(kMatchTournamentMatchNotReady_VALUE);
            }
            Map<Long, MatchTournamentSquadRow> squads = squadsById(c, List.of(m.getSquadAId(), m.getSquadBId()));
            MatchTournamentMatchRow.Builder next = m.toBuilder().setUpdatedMs(nextStamp(now, m.getUpdatedMs()));
            if (squads.get(m.getSquadAId()).getCaptainPlayerId() == captainId) {
                next.setBannedLeylineA(leyline);
            } else if (squads.get(m.getSquadBId()).getCaptainPlayerId() == captainId) {
                next.setBannedLeylineB(leyline);
            } else {
                throw reject(kMatchTournamentNotCaptain_VALUE);
            }
            List<TournamentLeylineElement> sequence = TournamentRules.drawLeylinesWithBans(m.getSeasonId(), matchId, m.getBestOf(),
                    TournamentLeylineElement.forNumber(next.getBannedLeylineA()), TournamentLeylineElement.forNumber(next.getBannedLeylineB()));
            MatchTournamentMatchRow saved = next.setLeylineSequence(TournamentRules.encodeLeylineSequence(sequence))
                    .setCurrentLeylineElement(TournamentRules.leylineForGame(sequence, 1).getNumber()).build();
            DB.updateByPk(c, saved);
            return views.match(saved, squads, gameBattleIds(c, matchId));
        });
    }

    // ---- 助威与预测 ----

    /**
     * 锁住本人那条观赛闸再重读赛季：阶段已变、或结算已经开工就不收。开工以后不再落助威与预测，开工以前落的都在发奖的全集里。
     */
    private static void enterAsSpectator(Connection c, MatchTournamentSeasonRow season, long playerId) throws SQLException {
        lockGate(c, season.getSeasonId(), GATE_SPECTATOR, playerId);
        MatchTournamentSeasonRow now = season(c, season.getSeasonId());
        if (now.getStage() != season.getStage() || now.getSettleStep() > 0) {
            throw reject(kMatchTournamentStageClosed_VALUE);
        }
    }

    /** 免费助威，每人每季一票。返回这支队最新的助威数。 */
    public int cheerSquad(long playerId, long squadId) throws SQLException {
        return asPlayer(playerId, (c, season, now) -> {
            int seasonId = season.getSeasonId();
            enterAsSpectator(c, season, playerId);
            if (!seasons.cheerWindowOpen(c, season)) {
                throw reject(kMatchTournamentStageClosed_VALUE);
            }
            // 战队行只读不锁：热门队可能几十万人同时助威，锁它会让他们排成一队，还挡住队长备战与战果落定
            MatchTournamentSquadRow squad = squad(c, squadId);
            if (squad == null || squad.getSeasonId() != seasonId || squad.getState() != REGISTERED || TournamentViews.awaitingRank(season.getStage(), squad)) {
                throw reject(kMatchTournamentSquadNotFound_VALUE);
            }
            insertOrReject(c, MatchTournamentCheerRow.newBuilder().setSeasonId(seasonId).setPlayerId(playerId).setSquadId(squadId).setCreatedMs(now).build(),
                    kMatchTournamentAlreadyCheered_VALUE);
            addTally(c, seasonId, TALLY_CHEER, squadId, playerId, 1, now);
            return tallySums(c, seasonId, TALLY_CHEER, List.of(squadId)).getOrDefault(squadId, 0);
        });
    }

    /** 免费预测一场还没开打的淘汰赛，开打前可以改选。 */
    public PredictOutcome predictMatch(long playerId, String playerName, long matchId, long predictedSquadId) throws SQLException {
        requireOpen();
        if (!tables.rule().getPredictionEnabled()) {
            throw reject(kMatchTournamentStageClosed_VALUE);
        }
        if (playerId == 0L || matchId == 0L || predictedSquadId == 0L) {
            throw reject(kMatchTournamentPredictionTargetInvalid_VALUE);
        }
        String name = TournamentResults.nameOr(playerName, playerId);
        return asPlayer(playerId, (c, season, now) -> {
            int seasonId = season.getSeasonId();
            requireStage(season, KNOCKOUT);
            enterAsSpectator(c, season, playerId);
            // 对局行只读不锁：决赛前几分钟可能几百万人在预测。读到未开战与转就绪之间至多差这个事务的工夫，那时一局还没打，猜不到结果；
            // 晚到的这一条由驱动下一拍照样结算
            MatchTournamentMatchRow m = one(c, MatchTournamentMatchRow.class, "match_id=?", matchId);
            // 锁的是整个系列赛：打过一局再就绪时也是「就绪」，那时前面几局的结果已经知道了
            if (m == null || m.getSeasonId() != seasonId || m.getPhase() != PHASE_KNOCKOUT || m.getState() != WAITING && m.getState() != READY
                    || m.getWinsA() > 0 || m.getWinsB() > 0 || m.getSquadAId() == 0L || m.getSquadBId() == 0L) {
                throw reject(kMatchTournamentPredictionClosed_VALUE);
            }
            if (predictedSquadId != m.getSquadAId() && predictedSquadId != m.getSquadBId()) {
                throw reject(kMatchTournamentPredictionTargetInvalid_VALUE);
            }
            MatchTournamentPredictionRow previous = one(c, MatchTournamentPredictionRow.class,
                    "season_id=? AND player_id=? AND match_id=? FOR UPDATE", seasonId, playerId, matchId);
            if (previous != null && previous.getResultState() != 0) {
                throw reject(kMatchTournamentPredictionClosed_VALUE); // 读对局之后它刚被裁决、这一条已结算，再改选命中与否就对不上了
            }
            MatchTournamentPredictionRow.Builder pick = previous != null ? previous.toBuilder() : MatchTournamentPredictionRow.newBuilder()
                    .setSeasonId(seasonId).setPlayerId(playerId).setMatchId(matchId).setRoundIndex(m.getRoundIndex())
                    .setIsThirdPlace(m.getIsThirdPlace()).setCreatedMs(now);
            pick.setPredictedSquadId(predictedSquadId).setPlayerName(name).setUpdatedMs(now);
            if (previous == null) {
                DB.insert(c, pick.build());
            } else {
                DB.updateFieldsByPk(c, pick.build(), "predicted_squad_id", "player_name", "updated_ms");
            }
            exec(c, "INSERT INTO match_tournament_predictor(season_id,player_id,player_name,total_predictions,hit_count,total_points,last_hit_ms,board_key,updated_ms)"
                            + " VALUES(?,?,?,?,0,0,0,?,?) ON DUPLICATE KEY UPDATE player_name=VALUES(player_name),"
                            + "total_predictions=total_predictions+VALUES(total_predictions),updated_ms=VALUES(updated_ms)",
                    seasonId, playerId, name, previous == null ? 1 : 0, TournamentRules.predictionBoardKey(0, 0, 0L, season.getRegistrationStartMs()), now);
            long before = previous == null ? 0L : previous.getPredictedSquadId();
            if (before != predictedSquadId) {
                boolean toA = predictedSquadId == m.getSquadAId();
                if (toA || before != 0L) {
                    addTally(c, seasonId, TALLY_PREDICT_A, matchId, playerId, toA ? 1 : -1, now);
                }
                if (!toA || before != 0L) {
                    addTally(c, seasonId, TALLY_PREDICT_B, matchId, playerId, toA ? -1 : 1, now);
                }
            }
            return new PredictOutcome(tallySums(c, seasonId, TALLY_PREDICT_A, List.of(matchId)).getOrDefault(matchId, 0),
                    tallySums(c, seasonId, TALLY_PREDICT_B, List.of(matchId)).getOrDefault(matchId, 0));
        });
    }

    // ---- 领奖 ----

    /** 可以领的奖励；{@code seasonId} 为 0 是所有赛季。 */
    public List<ClaimableReward> claimableRewards(long playerId, int seasonId) throws SQLException {
        int claimable = TournamentRewardDeliveryState.TOURNAMENT_REWARD_DELIVERY_CLAIMABLE_VALUE;
        return sql.read(c -> seasonId == 0
                        ? list(c, MatchTournamentRewardRow.class, "player_id=? AND delivery_state=? ORDER BY season_id DESC, tier_kind", playerId, claimable)
                        : list(c, MatchTournamentRewardRow.class, "player_id=? AND season_id=? AND delivery_state=? ORDER BY tier_kind", playerId, seasonId, claimable))
                .stream().map(r -> new ClaimableReward(r.getRewardId(), r.getSeasonId(), r.getTierKind(), r.getTierId(), r.getAttachments().toByteArray(),
                        r.getMailTitle(), r.getMailBody())).toList();
    }

    /** 奖励邮件已发出（或本来就没有附件），记成已领；已领过的原样返回。 */
    public TournamentPlayerRewardView markRewardClaimed(int seasonId, long playerId, int tierKind, long mailId) throws SQLException {
        return sql.inTx(c -> {
            TournamentSql.lockRole(c, playerId);
            MatchTournamentRewardRow reward = DB.findOneByPkForUpdate(c, MatchTournamentRewardRow.newBuilder()
                    .setSeasonId(seasonId).setPlayerId(playerId).setTierKind(tierKind).build()).orElseThrow(() -> reject(kMatchTournamentRewardUnavailable_VALUE));
            if (reward.getDeliveryState() == TournamentRewardDeliveryState.TOURNAMENT_REWARD_DELIVERY_CLAIMABLE_VALUE) {
                long now = sql.now();
                reward = reward.toBuilder().setDeliveryState(TournamentRewardDeliveryState.TOURNAMENT_REWARD_DELIVERY_CLAIMED_VALUE)
                        .setMailId(mailId).setClaimedMs(now).setUpdatedMs(now).build();
                DB.updateByPk(c, reward);
            }
            return TournamentViews.reward(reward);
        });
    }

    // ---- 只读页面 ----

    public GetTournamentOverviewResponse loadOverview(long playerId, boolean includeHistory) throws SQLException {
        return reads.overview(playerId, includeHistory);
    }

    TournamentSeasonView currentSeason() throws SQLException {
        return reads.currentSeason();
    }

    public ListTournamentStandingsResponse listStandings(int seasonId, long playerId, int page, int pageSize) throws SQLException {
        return reads.standings(seasonId, playerId, page, pageSize);
    }

    public GetTournamentPredictionBoardResponse loadPredictionBoard(int seasonId, long playerId) throws SQLException {
        return reads.predictionBoard(seasonId, playerId);
    }

    public GetTournamentHighlightsResponse loadHighlights(int seasonId) throws SQLException {
        return reads.highlights(seasonId);
    }

    /** 这一局能不能给全服公开回放：开关开着的淘汰赛才行，海选与热身不行。 */
    public boolean isPublicKnockoutReplayAllowed(long battleId) throws SQLException {
        return battleId != 0L && tables.rule().getPublicKnockoutReplay()
                // 小局表记着每一局，绑定开打时就写
                && sql.read(c -> number(c, "SELECT phase FROM match_tournament_match_game WHERE battle_id=?", battleId)) == PHASE_KNOCKOUT;
    }

    // ---- 给组局用 ----

    /** 建房时用场景给的角色名与外观回填名单，冠军名册与殿堂立绘取自它。 */
    public void syncMemberProfiles(int seasonId, List<BattlePlayerSnapshot> players) throws SQLException {
        sql.read(c -> {
            for (BattlePlayerSnapshot p : players) {
                exec(c, "UPDATE match_tournament_member SET player_name=CASE WHEN ?<>'' THEN ? ELSE player_name END,class_id=CASE WHEN ?>0 THEN ? ELSE class_id END,"
                                + "gender=CASE WHEN ?>0 THEN ? ELSE gender END,appearance_id=CASE WHEN ?<>'' THEN ? ELSE appearance_id END WHERE season_id=? AND player_id=?",
                        p.getPlayerName(), p.getPlayerName(), p.getClassId(), p.getClassId(), p.getGender(), p.getGender(),
                        p.getAppearanceId(), p.getAppearanceId(), seasonId, p.getPlayerId());
            }
            return null;
        });
    }

    /** 两队的队长：战前禁选同票时队长说了算。 */
    public Set<Long> loadSquadCaptains(long squadAId, long squadBId) throws SQLException {
        return Set.copyOf(sql.read(c -> numbers(c, "SELECT captain_player_id FROM match_tournament_squad WHERE squad_id IN(?,?)", squadAId, squadBId)));
    }

    // ---- 战果、推进、开局 ----

    /** @return 这一局是不是锦标赛的、并且这次记上了 */
    public boolean applyBattleResult(BattleResultEvent event, int roundLimit) throws SQLException {
        return results.apply(event, roundLimit);
    }

    /** 往前推进一步，见 {@link TournamentSeasons#advance}。还有对局没落定时抛 {@link TournamentSeasons.GamesInFlightException}。 */
    public void advanceSeason(long nowOverrideMs, LongSupplier ids) throws SQLException {
        seasons.advance(nowOverrideMs, ids);
    }

    void pair(int phase, long focusSquad, List<LaunchSpec> out) throws SQLException {
        launches.pair(phase, focusSquad, out);
    }

    void takeDueIntermissions(List<LaunchSpec> out) throws SQLException {
        launches.takeDueIntermissions(out);
    }

    void withdrawOffline() throws SQLException {
        launches.withdrawOffline();
    }

    void releaseStale() throws SQLException {
        launches.releaseStale();
    }

    void release(LaunchSpec spec) throws SQLException {
        launches.release(spec.matchId(), spec.readyMs());
    }

    /**
     * 成局事务里用：锁住并核对这次开局的对局行。它已不是意图键记的那次就绪（释放过、又就绪过、已开打、换了局次）返回 null，
     * 调用方把这次意图按过期关掉；否则成局建好以后把行交给 {@link #bindLaunch}。
     */
    public MatchTournamentMatchRow lockLaunch(Connection c, long matchId, long readyMs, long gameIndex) throws SQLException {
        return TournamentLaunches.lockReady(c, matchId, readyMs, gameIndex);
    }

    public void bindLaunch(Connection c, MatchTournamentMatchRow ready, long battleId) throws SQLException {
        launches.bind(c, ready, battleId);
    }

    /**
     * 这一局没打成，在成局侧写作废或失败的同一笔事务里调用；不是锦标赛的局什么都不做。
     *
     * @param voided   局开过但作废；否则是没开起来
     * @param culprits 没开起来时确定缺席的人，认不出就空着
     */
    public void releaseBattle(Connection c, long battleId, boolean voided, Collection<Long> culprits) throws SQLException {
        launches.releaseBattle(c, battleId, voided ? TournamentLaunches.LostGame.VOIDED : TournamentLaunches.LostGame.LAUNCH_FAILED, culprits);
    }
}
