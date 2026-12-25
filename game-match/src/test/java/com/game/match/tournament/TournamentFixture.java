package com.game.match.tournament;

import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.game.api.proto.SessionContext;
import com.game.common.deadline.Deadline;
import com.game.common.player.PlayerProfiles;
import com.game.match.dispatch.MatchMethodHandler;
import com.game.match.dispatch.MatchMethods;
import com.game.match.feature.pb.MatchTournamentMatchRow;
import com.game.match.feature.pb.MatchTournamentSeasonRow;
import com.game.match.feature.pb.MatchTournamentSquadRow;
import com.game.match.rating.RatingTestDatabase;
import com.game.match.spectate.SpectateRooms;
import com.game.pbmysql.PbMysql;
import com.game.proto.BattleSettlementData;
import com.game.proto.contracts.kafka.BattleResultEvent;
import com.game.proto.eBattleOutcome;
import com.game.proto.match.MatchMode;
import com.game.proto.match.StartTournamentMatchRequest;
import com.game.proto.match.StartTournamentMatchResponse;
import com.game.proto.match.TournamentMatchView;
import com.game.table.ConfigTables;
import com.game.table.TournamentRuleTable;
import com.google.protobuf.MessageLite;
import com.google.protobuf.Parser;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * 赛事用例的底座：H2 库、真配表、可拨的时钟。参赛者缺省都能开战；放进 {@link #offline} 的没有区域探测，放进 {@link #busy} 的正在别处排队或对局。
 * {@link #launcher} 与成局事务一样把对局绑到新的战斗号：没绑定的战果不会被认。
 */
final class TournamentFixture implements AutoCloseable {

    private static final ConfigTables CONFIG = ConfigTables.load(
            Files.isDirectory(Path.of("../config-data/tables")) ? Path.of("../config-data/tables") : Path.of("config-data/tables"));
    static final TournamentTables TABLES = TournamentTables.from(CONFIG);
    static final int SIZE = TABLES.rule().getBattleTeamSize();
    /** 赛事副本的回合上限（Dungeon.round_limit）。 */
    static final int ROUND_LIMIT = 20;

    final RatingTestDatabase db = RatingTestDatabase.h2();
    final AtomicLong now = new AtomicLong(1_800_000_000_000L);
    final AtomicLong ids = new AtomicLong(900_000);
    final AtomicLong battleIds = new AtomicLong(700_000);
    final Set<Long> offline = ConcurrentHashMap.newKeySet();
    final Set<Long> busy = ConcurrentHashMap.newKeySet();
    final TournamentSql sql = new TournamentSql(db.dataSource, now::get);
    final TournamentStore store;
    final TournamentService.MatchLauncher launcher;

    /** 观战用例往这里放房间；缺席就是没有这一场。 */
    final Map<Long, SpectateRooms.Room> rooms = new ConcurrentHashMap<>();
    final InMemoryCheerStore cheerStore = new InMemoryCheerStore();
    final TournamentSpectateCheerHub cheers = new TournamentSpectateCheerHub(cheerStore, players -> Map.of(), now::get);

    TournamentFixture() {
        this(TABLES);
    }

    TournamentFixture(TournamentTables tables) {
        store = new TournamentStore(db.dataSource, tables, (c, players, nowMs) -> new TournamentFighters(
                players.stream().distinct().filter(id -> !offline.contains(id)).collect(Collectors.toMap(id -> id, id -> Set.of(1))),
                Set.copyOf(busy)), now::get);
        launcher = spec -> {
            long battleId = battleIds.incrementAndGet();
            if (!bind(spec, battleId)) {
                throw new IllegalStateException("the ready state is already gone");
            }
            return battleId;
        };
    }

    /** 成局事务里做的那两步：核对还是这次就绪，再绑到战斗号。 */
    boolean bind(TournamentStore.LaunchSpec spec, long battleId) throws SQLException {
        return sql.inTx(c -> {
            MatchTournamentMatchRow ready = store.lockLaunch(c, spec.matchId(), spec.readyMs(), spec.gameIndex());
            if (ready != null) {
                store.bindLaunch(c, ready, battleId);
            }
            return ready != null;
        });
    }

    /** 改了几格规则的配表，奖励档仍是真的。 */
    static TournamentTables tables(Consumer<TournamentRuleTable.Builder> change) {
        TournamentRuleTable.Builder rule = TABLES.rule().toBuilder();
        change.accept(rule);
        ConfigTables config = mock(ConfigTables.class, RETURNS_DEEP_STUBS);
        when(config.tournamentRule().find(TournamentTables.DEFAULT_RULE_ID)).thenReturn(Optional.of(rule.build()));
        when(config.tournamentReward().all()).thenReturn(CONFIG.tournamentReward().all());
        return TournamentTables.from(config);
    }

    @Override
    public void close() {
        db.close();
    }

    // ---- 服务与协议 ----

    TournamentService service() {
        return service(launcher, null, null, true);
    }

    TournamentService service(TournamentService.MatchLauncher launch, TournamentService.TextGuard guard,
                              TournamentService.RewardMailSender mail, boolean gmAllowed) {
        return new TournamentService(store, ids::incrementAndGet, launch, guard, mail, new PlayerProfiles(db.dataSource, 1),
                new SpectateRooms((battleId, deadline) -> Optional.ofNullable(rooms.get(battleId)), now::get), cheers, gmAllowed);
    }

    /** 走协议表发一次请求；应答一律是应答体，规则拒绝也写在应答体的 {@code error_message} 里。 */
    static <R> R call(TournamentService service, String method, long playerId, MessageLite request, Parser<R> response) throws Exception {
        MatchMethodHandler handler = service.clientHandlers().stream().filter(h -> h.method().equals(method)).findFirst().orElseThrow();
        SessionContext session = SessionContext.newBuilder().setPlayerId(playerId).setZoneId(1).build();
        MatchMethodHandler.Reply reply = handler.handle(session, request.toByteString(), Deadline.after(4_500));
        return response.parseFrom(((MatchMethodHandler.Reply.Body) reply).bytes());
    }

    @FunctionalInterface
    interface Write {
        void run() throws Exception;
    }

    /** 被规则拒绝时的提示码；没被拒是 0。 */
    static int tip(Write write) throws Exception {
        try {
            write.run();
            return 0;
        } catch (TournamentStore.DomainException refused) {
            return refused.tipId();
        }
    }

    // ---- 玩家与战队 ----

    static String name(long playerId) {
        return "修士" + Long.toUnsignedString(playerId);
    }

    void player(long playerId, int level) {
        db.update("INSERT INTO player (player_id, name, level) VALUES (?, ?, ?)", PbMysql.uint64(playerId), name(playerId), level);
    }

    void deletePlayer(long playerId) {
        db.update("DELETE FROM player WHERE player_id = ?", PbMysql.uint64(playerId));
    }

    void join(long captain, long playerId) throws SQLException {
        long squadId = store.inviteMember(captain, playerId, name(captain)).getSquadId();
        store.respondInvite(playerId, name(playerId), 1, squadId, true);
    }

    /** 建角色、建队、拉满首发，还没报名。队员是 captain 起连着的几个号。 */
    void draft(long squadId, long captain) throws SQLException {
        player(captain, 20);
        store.createSquad(captain, name(captain), 1, "战队" + squadId, 0, squadId);
        for (long id = captain + 1; id < captain + SIZE; id++) {
            player(id, 20);
            join(captain, id);
        }
    }

    void register(long squadId, long captain) throws SQLException {
        draft(squadId, captain);
        store.registerSquad(captain);
    }

    /** 直接写海选战绩，省得每支队真打满保底场次。 */
    void qualifierRecord(long squadId, int wins, int draws, int losses) throws SQLException {
        int points = wins * TABLES.rule().getQualifierWinPoints() + draws * TABLES.rule().getQualifierDrawPoints();
        sql.inTx(c -> {
            MatchTournamentSquadRow squad = TournamentSql.squad(c, squadId);
            long startMs = TournamentSql.season(c, squad.getSeasonId()).getRegistrationStartMs();
            TournamentSql.DB.updateByPk(c, squad.toBuilder().setQualifierPlayed(wins + draws + losses).setQualifierPoints(points)
                    .setQualifierWins(wins).setQualifierDraws(draws).setQualifierLosses(losses)
                    .setStandingsKey(TournamentRules.standingsKey(points, wins, draws, squad.getRegisteredMs(), startMs)).build());
            return null;
        });
    }

    /** 前 {@code n} 支队按 101、102… 的次序做种子进淘汰赛（队长是 1、11、21…），都打满了保底场次。返回对阵树。 */
    List<MatchTournamentMatchRow> bracketOf(int n) throws SQLException {
        for (int i = 0; i < n; i++) {
            register(101 + i, 1 + 10L * i);
        }
        toQualifier();
        for (int i = 0; i < n; i++) {
            qualifierRecord(101 + i, n - i, 0, i);
        }
        toKnockout();
        return bracket();
    }

    // ---- 看库 ----
    // 断言先落到有类型的助手或变量再比：sql.read 返回的是裸类型参数，直接塞进 assertThat 选不定重载

    long number(String query, Object... args) throws SQLException {
        return sql.read(c -> TournamentSql.number(c, query, args));
    }

    List<Long> numbers(String query, Object... args) throws SQLException {
        return sql.read(c -> TournamentSql.numbers(c, query, args));
    }

    MatchTournamentSeasonRow season() throws SQLException {
        return sql.read(TournamentSql::latestSeason);
    }

    MatchTournamentSquadRow squad(long squadId) throws SQLException {
        return sql.read(c -> TournamentSql.squad(c, squadId));
    }

    MatchTournamentMatchRow match(long matchId) throws SQLException {
        return sql.read(c -> TournamentSql.one(c, MatchTournamentMatchRow.class, "match_id=?", matchId));
    }

    /** 本季对阵树：普通对局按轮次、位次排，季军战在末轮的最后。 */
    List<MatchTournamentMatchRow> bracket() throws SQLException {
        int seasonId = season().getSeasonId();
        return sql.read(c -> TournamentSql.list(c, MatchTournamentMatchRow.class, "season_id=? AND phase=? ORDER BY round_index, slot_index",
                seasonId, TournamentSql.PHASE_KNOCKOUT));
    }

    // ---- 推进与战果 ----

    void advance(long atMs) throws SQLException {
        now.set(Math.max(now.get(), atMs));
        store.advanceSeason(0L, ids::incrementAndGet);
    }

    void toQualifier() throws SQLException {
        advance(season().getQualifierStartMs());
    }

    void toKnockout() throws SQLException {
        advance(season().getKnockoutStartMs());
    }

    /** 队长按下开始；凑成一对就当场开局。返回对局视图，等待中的 {@code battle_id} 是 0。 */
    TournamentMatchView start(long captain, long matchId) throws Exception {
        return call(service(), MatchMethods.START_TOURNAMENT_MATCH, captain,
                StartTournamentMatchRequest.newBuilder().setMatchId(matchId).build(), StartTournamentMatchResponse.parser()).getMatch();
    }

    static BattleResultEvent result(long battleId, eBattleOutcome outcome, int rounds, BattleSettlementData... settlements) {
        return BattleResultEvent.newBuilder().setBattleId(battleId).setMatchMode(MatchMode.MATCH_MODE_SEASON_TOURNAMENT_VALUE)
                .setBattleConfigId(TABLES.rule().getBattleConfigId()).setOutcome(outcome).setTotalRounds(rounds)
                .addAllSettlements(List.of(settlements)).build();
    }

    /** 一名参战者的结算：{@code health} 为 0 就是阵亡。 */
    static BattleSettlementData fighter(long playerId, int team, long health) {
        return BattleSettlementData.newBuilder().setPlayerId(playerId).setPlayerTeamIndex(team)
                .setHealth(health).setMaxHealth(1_000).setIsDead(health == 0).build();
    }

    boolean apply(BattleResultEvent event) throws SQLException {
        return store.applyBattleResult(event, ROUND_LIMIT);
    }

    /** 双方队长都按下开始，再让 A 方（或 B 方）赢下这一局。返回这一局的战斗号。 */
    long play(MatchTournamentMatchRow match, boolean sideAWins) throws Exception {
        start(squad(match.getSquadAId()).getCaptainPlayerId(), match.getMatchId());
        long battleId = start(squad(match.getSquadBId()).getCaptainPlayerId(), match.getMatchId()).getBattleId();
        finish(battleId, sideAWins);
        return battleId;
    }

    void finish(long battleId, boolean sideAWins) throws SQLException {
        if (!apply(result(battleId, sideAWins ? eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN : eBattleOutcome.BATTLE_OUTCOME_SIDE_B_WIN, 6))) {
            throw new IllegalStateException("the battle result was not accepted battle=" + battleId);
        }
    }

    /** 打到系列赛分出胜负：首局双方按开始，之后各局等局间到点由驱动开。 */
    void playSeries(long matchId, boolean sideAWins) throws Exception {
        play(match(matchId), sideAWins);
        while (match(matchId).getState() == TournamentSql.INTERMISSION) {
            nextGame(matchId);
            finish(match(matchId).getBattleId(), sideAWins);
        }
    }

    /** 局间到点，驱动开下一局。 */
    void nextGame(long matchId) throws Exception {
        now.set(Math.max(now.get(), match(matchId).getIntermissionDeadlineMs()));
        List<TournamentStore.LaunchSpec> due = new ArrayList<>();
        store.takeDueIntermissions(due);
        for (TournamentStore.LaunchSpec spec : due) {
            launcher.launch(spec);
        }
    }
}
