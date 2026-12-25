package com.game.match.tournament;

import static com.game.match.tournament.TournamentSql.DB;
import static com.game.match.tournament.TournamentSql.DRAFT;
import static com.game.match.tournament.TournamentSql.FORFEIT;
import static com.game.match.tournament.TournamentSql.GATE_PAIRING;
import static com.game.match.tournament.TournamentSql.INTERMISSION;
import static com.game.match.tournament.TournamentSql.IN_BATTLE;
import static com.game.match.tournament.TournamentSql.KNOCKOUT;
import static com.game.match.tournament.TournamentSql.PHASE_KNOCKOUT;
import static com.game.match.tournament.TournamentSql.PHASE_QUALIFIER;
import static com.game.match.tournament.TournamentSql.PHASE_WARMUP;
import static com.game.match.tournament.TournamentSql.QUALIFIER;
import static com.game.match.tournament.TournamentSql.READY;
import static com.game.match.tournament.TournamentSql.REGISTERED;
import static com.game.match.tournament.TournamentSql.REGISTRATION;
import static com.game.match.tournament.TournamentSql.WAITING;
import static com.game.match.tournament.TournamentSql.exec;
import static com.game.match.tournament.TournamentSql.gameBattleIds;
import static com.game.match.tournament.TournamentSql.latestSeason;
import static com.game.match.tournament.TournamentSql.list;
import static com.game.match.tournament.TournamentSql.lockGate;
import static com.game.match.tournament.TournamentSql.lockMatch;
import static com.game.match.tournament.TournamentSql.lockSeason;
import static com.game.match.tournament.TournamentSql.lockSides;
import static com.game.match.tournament.TournamentSql.marks;
import static com.game.match.tournament.TournamentSql.members;
import static com.game.match.tournament.TournamentSql.nextStamp;
import static com.game.match.tournament.TournamentSql.number;
import static com.game.match.tournament.TournamentSql.one;
import static com.game.match.tournament.TournamentSql.season;

import com.game.match.feature.pb.MatchTournamentMatchRow;
import com.game.match.feature.pb.MatchTournamentMemberRow;
import com.game.match.feature.pb.MatchTournamentSeasonRow;
import com.game.match.feature.pb.MatchTournamentSquadRow;
import com.game.match.tournament.TournamentStore.DomainException;
import com.game.match.tournament.TournamentStore.LaunchSpec;
import com.game.proto.eBattleOutcome;
import com.game.table.MatchErrorTip;
import com.google.protobuf.ByteString;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.Stream;

/**
 * 锦标赛一局从就绪到开打、没打成怎么退回，以及海选与热身的配对。
 *
 * <p>对局行转「就绪」时写下就绪时刻（{@code updated_ms}），开局意图的键是（对局、局序、就绪时刻）：同一次就绪重试得到同一个成局，
 * 每次重新就绪都是新键，作废过的旧意图挡不住下一次。绑定（{@link #bind}）与成局同一笔事务；没打成的三种情形——这次就绪没开出局
 *（{@link #release}）、局开过但作废、发房前失败（{@link #releaseBattle}）——都退回可重开的状态。发起方半路没了，就绪超过
 * {@link #STALE_READY_MS} 由驱动释放。对局行一旦就绪，只有绑定与释放会再改它。
 *
 * <p>水平扩展：match 副本无状态，协调全靠行锁与复核。按下开始的请求落在哪个副本就由它当场配对、开局；驱动（同一时刻一个副本）只兜底。
 */
final class TournamentLaunches {

    /** 局间开局没发出去（凑不齐、建房前失败）后，隔这么久再试。 */
    static final long RETRY_MS = 15_000;
    /** 过了下一局开局时刻这么久，仍只有一方凑不齐能开战的阵容，那一方这一局判负。 */
    static final long NO_SHOW_GRACE_MS = 30_000;
    /** 就绪这么久还没绑定开打，说明发起开局的副本没走完。正常从就绪到绑定是一两秒。 */
    static final long STALE_READY_MS = 30_000;
    /** 驱动的整池配对不碰这么久之内刚登记或刷新的等待单，留给按下开始的那次请求当场配、回包带 battle_id。 */
    static final long FRESH_ENTRY_MS = 2_000;
    /** 一次配对最多看这么多张等待单。 */
    static final int PAIR_POOL = 100;
    /** 一张单连续被这么多个对手的复核拒掉就留到下一轮，配对事务数有上界。 */
    private static final int PAIR_REJECTS = 4;

    /** 一局没打成的原因。 */
    enum LostGame {
        /** 局没开始：开局没发出去，或发房前失败。 */
        LAUNCH_FAILED,
        /** 局开过但作废。 */
        VOIDED
    }

    private final TournamentSql sql;
    private final TournamentTables tables;
    private final TournamentViews views;
    private final TournamentFighters.Source fighters;
    private final TournamentResults results;

    TournamentLaunches(TournamentSql sql, TournamentTables tables, TournamentViews views, TournamentFighters.Source fighters, TournamentResults results) {
        this.sql = sql;
        this.tables = tables;
        this.views = views;
        this.fighters = fighters;
        this.results = results;
    }

    static List<Long> lineupA(MatchTournamentMatchRow m) {
        return TournamentRules.decodeLineup(m.getLineupA().toByteArray());
    }

    static List<Long> lineupB(MatchTournamentMatchRow m) {
        return TournamentRules.decodeLineup(m.getLineupB().toByteArray());
    }

    static ByteString encode(List<Long> lineup) {
        return ByteString.copyFrom(TournamentRules.encodeLineup(lineup));
    }

    /** 一行刚转就绪的对局的开局规格。 */
    LaunchSpec spec(MatchTournamentMatchRow m, MatchTournamentSquadRow a, MatchTournamentSquadRow b, List<Long> gameBattleIds) {
        return new LaunchSpec(views.match(m, Map.of(a.getSquadId(), a, b.getSquadId(), b), gameBattleIds),
                m.getUpdatedMs(), tables.rule().getBattleConfigId(), lineupA(m), lineupB(m));
    }

    /** 出战阵容：没指定就按首发位，首发不够就取前几名队员；指定的要人数正好、都是队员、不重复。 */
    static List<Long> resolveLineup(List<MatchTournamentMemberRow> members, List<Long> requested, int size) {
        if (members.size() < size) {
            throw new DomainException(MatchErrorTip.match_error.kMatchTournamentMemberNotEnough_VALUE);
        }
        List<Long> ids = members.stream().map(MatchTournamentMemberRow::getPlayerId).toList();
        List<Long> out = requested;
        if (requested.isEmpty()) {
            List<Long> starters = members.stream().filter(m -> m.getStarterSlot() > 0).map(MatchTournamentMemberRow::getPlayerId).toList();
            out = starters.size() < size ? ids.subList(0, size) : starters;
        }
        if (out.size() != size || new HashSet<>(out).size() != size || !ids.containsAll(out)) {
            throw new DomainException(MatchErrorTip.match_error.kMatchTournamentLineupInvalid_VALUE);
        }
        return List.copyOf(out);
    }

    // ---- 没打成：退回可重开的状态 ----

    /**
     * 一局没打成之后对局行该是什么样：
     * <ul>
     *   <li>海选：局没开始的，缺席的一方退出、另一方留在原等待单上继续等（认不出谁缺席就是 B 退出），两方都缺席就关单；作废的关单（作废多在
     *       开打十几分钟之后，自动再配会把可能已经走开的人拉进新局）。关单清掉 B，不计这一对的交手。</li>
     *   <li>热身：关单。</li>
     *   <li>淘汰赛首局前：回等待；局没开始的只撤缺席一方的就绪（认不出谁缺席就两方都撤），作废的两方都撤。</li>
     *   <li>淘汰赛局间：回局间换阵；局没开始的 {@link #RETRY_MS} 后再试，开局时刻不变；作废的给满一段换阵时间，开局时刻顺延到换阵结束。</li>
     * </ul>
     */
    static MatchTournamentMatchRow reopen(MatchTournamentMatchRow m, LostGame cause, boolean absentA, boolean absentB, long now, long intermissionMs) {
        MatchTournamentMatchRow.Builder r = m.toBuilder().setBattleId(0L).setUpdatedMs(nextStamp(now, m.getUpdatedMs()));
        boolean voided = cause == LostGame.VOIDED;
        if (m.getPhase() == PHASE_KNOCKOUT) {
            r.setReadyA(false).setReadyB(false);
            if (m.getWinsA() == 0 && m.getWinsB() == 0) {
                r.setState(WAITING);
                if (!voided && absentA != absentB) {
                    r.setReadyA(!absentA).setReadyB(!absentB);
                }
            } else if (voided) {
                r.setState(INTERMISSION).setIntermissionDeadlineMs(now + intermissionMs).setScheduledStartMs(now + intermissionMs);
            } else {
                r.setState(INTERMISSION).setIntermissionDeadlineMs(now + RETRY_MS);
            }
            return r.build();
        }
        if (m.getPhase() == PHASE_QUALIFIER && !voided && !(absentA && absentB)) {
            if (absentA) {
                r.setSquadAId(m.getSquadBId()).setLineupA(m.getLineupB());
            }
            r.setReadyA(true).setState(WAITING);
        } else {
            r.setState(FORFEIT).setFinishedMs(now);
        }
        return r.setSquadBId(0L).setLineupB(ByteString.EMPTY).setReadyB(false).build();
    }

    private void reopen(Connection c, MatchTournamentMatchRow m, LostGame cause, boolean absentA, boolean absentB) throws SQLException {
        DB.updateByPk(c, reopen(m, cause, absentA, absentB, sql.now(), tables.intermissionMs()));
    }

    /** 这次就绪没开出局（凑不齐人、发不出号、发起方放弃）：退回可重开的状态。只认这次就绪；已绑定开打、已被释放或又就绪过的都不动。 */
    void release(long matchId, long readyMs) throws SQLException {
        sql.inTx(c -> {
            MatchTournamentMatchRow m = lockMatch(c, matchId);
            if (m != null && m.getState() == READY && m.getUpdatedMs() == readyMs) {
                reopen(c, m, LostGame.LAUNCH_FAILED, false, false);
            }
            return null;
        });
    }

    /** 驱动兜底：就绪超时仍没绑定开打的，按那次就绪释放。之后那次开局若才走到成局事务，对不上就绪时刻，不会开出一局没人认的战斗。 */
    void releaseStale() throws SQLException {
        for (MatchTournamentMatchRow m : staleReady()) {
            release(m.getMatchId(), m.getUpdatedMs());
        }
    }

    /** 本季就绪超过 {@link #STALE_READY_MS} 的对局，一拍至多 64 场。 */
    private List<MatchTournamentMatchRow> staleReady() throws SQLException {
        return sql.read(c -> {
            MatchTournamentSeasonRow season = latestSeason(c);
            return season == null ? List.of() : list(c, MatchTournamentMatchRow.class,
                    "season_id=? AND phase IN(1,2,3) AND state=? AND updated_ms<=? LIMIT 64", season.getSeasonId(), READY, sql.now() - STALE_READY_MS);
        });
    }

    /**
     * 这一局没打成：在成局侧写作废或失败的同一笔事务里调用。对局按 battle_id 找，只认仍在打这一局的行，
     * 并删掉这一局没打完的小局行（回放列表不留空局）。{@code culprits} 是确定缺席的人。
     */
    void releaseBattle(Connection c, long battleId, LostGame cause, Collection<Long> culprits) throws SQLException {
        MatchTournamentMatchRow m = one(c, MatchTournamentMatchRow.class, "battle_id=? AND state=? FOR UPDATE", battleId, IN_BATTLE);
        if (m != null) {
            exec(c, "DELETE FROM match_tournament_match_game WHERE battle_id=? AND finished_ms=0", battleId);
            reopen(c, m, cause, lineupA(m).stream().anyMatch(culprits::contains), lineupB(m).stream().anyMatch(culprits::contains));
        }
    }

    // ---- 成局事务里的核对与绑定 ----

    /** 锁住这次开局的对局行；它已不是意图键记的那次就绪（释放过、又就绪过、已开打、换了局次）返回 null，调用方按过期关掉这次意图。 */
    static MatchTournamentMatchRow lockReady(Connection c, long matchId, long readyMs, long gameIndex) throws SQLException {
        MatchTournamentMatchRow m = lockMatch(c, matchId);
        return m != null && m.getState() == READY && m.getUpdatedMs() == readyMs && Math.max(1, m.getCurrentGameIndex()) == gameIndex ? m : null;
    }

    /** 把这次就绪绑定到刚建的成局：对局转「在打」，小局行记下 battle_id（回放与结果幂等都认它）。 */
    void bind(Connection c, MatchTournamentMatchRow ready, long battleId) throws SQLException {
        DB.updateByPk(c, ready.toBuilder().setBattleId(battleId).setState(IN_BATTLE).setIntermissionDeadlineMs(0L)
                .setUpdatedMs(nextStamp(sql.now(), ready.getUpdatedMs())).build());
        exec(c, "INSERT INTO match_tournament_match_game(match_id,game_index,season_id,phase,battle_id,leyline_element,winner_squad_id,outcome,finished_ms)"
                        + " VALUES(?,?,?,?,?,?,0,0,0) ON DUPLICATE KEY UPDATE battle_id=VALUES(battle_id),leyline_element=VALUES(leyline_element)",
                ready.getMatchId(), Math.max(1, ready.getCurrentGameIndex()), ready.getSeasonId(), ready.getPhase(), battleId, ready.getCurrentLeylineElement());
    }

    // ---- 海选与热身配对 ----

    /** 海选与热身等待单在这个赛季阶段能不能登记、配对：海选只在海选期，热身在报名期与海选期。 */
    static boolean entryStageOpen(int stage, int phase) {
        return stage == QUALIFIER || phase == PHASE_WARMUP && stage == REGISTRATION;
    }

    /**
     * 这一季某一阶段的一段等待单，至多 {@link #PAIR_POOL} 张。对局号出号时就打散了（{@link com.game.common.id.Snowflake}），与挂单先后无关：
     * 给一支队配，从它那张单的号往后读、到头绕回来，同时按开始的队长各看各的一段；整池兜底（{@code focusSquad} 为 0）从随机的号读起，
     * 总从最小的号读的话，池子一超过这么多张，后面的单就再也轮不到。热身的定向约战另外按队补读：点名约它的，以及读到的单点名约的对手。
     */
    private static Collection<MatchTournamentMatchRow> waiting(Connection c, int seasonId, int phase, long focusSquad) throws SQLException {
        Map<Long, MatchTournamentMatchRow> found = new LinkedHashMap<>();
        boolean warmup = phase == PHASE_WARMUP;
        long from = ThreadLocalRandom.current().nextLong(Long.MAX_VALUE);
        if (focusSquad != 0L) {
            read(c, found, seasonId, phase, "squad_a_id=? LIMIT 1", focusSquad);
            if (found.isEmpty()) {
                return List.of();
            }
            from = found.keySet().iterator().next();
            if (warmup) {
                read(c, found, seasonId, phase, "squad_b_id=? LIMIT ?", focusSquad, PAIR_POOL);
            }
        }
        int named = found.size();
        read(c, found, seasonId, phase, "match_id>? ORDER BY match_id LIMIT ?", from, PAIR_POOL);
        int left = PAIR_POOL - (found.size() - named);
        if (left > 0) {
            read(c, found, seasonId, phase, "match_id<=? ORDER BY match_id LIMIT ?", from, left);
        }
        List<Long> targets = found.values().stream().map(MatchTournamentMatchRow::getSquadBId).filter(id -> warmup && id != 0L).distinct().toList();
        if (!targets.isEmpty()) {
            read(c, found, seasonId, phase, "squad_a_id IN(" + marks(targets.size()) + ")", targets);
        }
        return found.values();
    }

    private static void read(Connection c, Map<Long, MatchTournamentMatchRow> into, int seasonId, int phase, String where, Object... args) throws SQLException {
        for (MatchTournamentMatchRow m : list(c, MatchTournamentMatchRow.class, "season_id=? AND phase=? AND state=" + WAITING + " AND " + where,
                Stream.concat(Stream.of(seasonId, phase), Stream.of(args)).toArray())) {
            into.putIfAbsent(m.getMatchId(), m);
        }
    }

    private static List<Long> players(Collection<MatchTournamentMatchRow> entries) {
        return entries.stream().flatMap(m -> lineupA(m).stream()).distinct().toList();
    }

    /** 两张等待单在规则上能不能配：不同队；热身的定向约战只配它点名的那一队。 */
    static boolean mayPair(int phase, MatchTournamentMatchRow a, MatchTournamentMatchRow b) {
        return a.getSquadAId() != b.getSquadAId() && (phase != PHASE_WARMUP
                || (a.getSquadBId() == 0L || a.getSquadBId() == b.getSquadAId()) && (b.getSquadBId() == 0L || b.getSquadBId() == a.getSquadAId()));
    }

    /**
     * 把等待单两两配成双方都能开战、有共同机房的对局，转就绪。{@code focusSquad} 非零只给这一队配（队长按下开始时当场配），
     * 0 是驱动的整池兜底。在内存里挑对，每一对各开一笔事务按锁序复核再写。
     *
     * @param out 配成的陆续放进来；中途出错，已放进来的照样要开局，不让它们干等超时释放
     */
    void pair(int phase, long focusSquad, List<LaunchSpec> out) throws SQLException {
        long now = sql.now();
        List<MatchTournamentMatchRow> pool = new ArrayList<>();
        TournamentFighters able = sql.read(c -> {
            MatchTournamentSeasonRow season = latestSeason(c);
            if (season == null || !entryStageOpen(season.getStage(), phase) || now >= season.getKnockoutStartMs()) {
                return null;
            }
            Collection<MatchTournamentMatchRow> entries = waiting(c, season.getSeasonId(), phase, focusSquad);
            TournamentFighters loaded = fighters.load(c, players(entries), now);
            for (MatchTournamentMatchRow m : entries) {
                List<Long> lineup = lineupA(m);
                if (lineup.size() == season.getBattleTeamSize() && loaded.canFight(lineup)
                        && (focusSquad != 0L || m.getUpdatedMs() + FRESH_ENTRY_MS <= now)) {
                    pool.add(m);
                }
            }
            return loaded;
        });
        Set<Long> paired = new HashSet<>();
        for (MatchTournamentMatchRow a : pool) {
            if (paired.contains(a.getMatchId()) || focusSquad != 0L && a.getSquadAId() != focusSquad) {
                continue;
            }
            int rejected = 0;
            // 点名约 a 的单在前
            for (MatchTournamentMatchRow b : Stream.concat(pool.stream().filter(m -> m.getSquadBId() == a.getSquadAId()),
                    pool.stream().filter(m -> m.getSquadBId() != a.getSquadAId())).toList()) {
                if (paired.contains(b.getMatchId()) || !mayPair(phase, a, b) || !able.canFight(lineupA(a), lineupA(b))) {
                    continue;
                }
                // 先挂的做主：这一场用它那张单，灵脉也先听它的
                boolean aHosts = a.getScheduledStartMs() != b.getScheduledStartMs()
                        ? a.getScheduledStartMs() < b.getScheduledStartMs() : a.getMatchId() < b.getMatchId();
                LaunchSpec spec = pair(phase, aHosts ? a : b, aHosts ? b : a);
                if (spec != null) {
                    paired.add(a.getMatchId());
                    paired.add(b.getMatchId());
                    out.add(spec);
                    break;
                }
                if (++rejected >= PAIR_REJECTS) {
                    break;
                }
            }
        }
    }

    /**
     * 把两张等待单配成一场：先挂的一张转就绪、后挂的一张关单。复核不过（单已变、队已出局或场次满、同一对交手到上限、阶段已过）返回 null。
     * 与切淘汰赛靠配对闸互斥：锁住闸以后重读阶段，已经切过去就不配。
     */
    private LaunchSpec pair(int phase, MatchTournamentMatchRow host, MatchTournamentMatchRow guest) throws SQLException {
        return sql.inTx(c -> {
            long now = sql.now();
            int seasonId = host.getSeasonId();
            long lowSquad = Long.compareUnsigned(host.getSquadAId(), guest.getSquadAId()) < 0 ? host.getSquadAId() : guest.getSquadAId();
            lockGate(c, seasonId, GATE_PAIRING, lowSquad);
            MatchTournamentSeasonRow season = season(c, seasonId);
            if (!entryStageOpen(season.getStage(), phase) || now >= season.getKnockoutStartMs()) {
                return null;
            }
            MatchTournamentSquadRow[] squads = lockSides(c, phase, host.getSquadAId(), guest.getSquadAId());
            boolean hostFirst = Long.compareUnsigned(host.getMatchId(), guest.getMatchId()) < 0;
            MatchTournamentMatchRow first = lockMatch(c, (hostFirst ? host : guest).getMatchId());
            MatchTournamentMatchRow second = lockMatch(c, (hostFirst ? guest : host).getMatchId());
            MatchTournamentMatchRow h = hostFirst ? first : second;
            MatchTournamentMatchRow g = hostFirst ? second : first;
            if (!unchanged(h, host) || !unchanged(g, guest) || !squadsMayPair(c, season, phase, squads[0], squads[1])) {
                return null;
            }
            MatchTournamentMatchRow ready = h.toBuilder().setSquadBId(g.getSquadAId()).setLineupB(g.getLineupA()).setReadyB(true).setState(READY)
                    .setCurrentLeylineElement(h.getCurrentLeylineElement() == 0 ? g.getCurrentLeylineElement() : h.getCurrentLeylineElement())
                    .setUpdatedMs(nextStamp(now, h.getUpdatedMs())).build();
            DB.updateByPk(c, ready);
            DB.updateByPk(c, g.toBuilder().setState(FORFEIT).setFinishedMs(now).setUpdatedMs(nextStamp(now, g.getUpdatedMs())).build());
            return spec(ready, squads[0], squads[1], List.of());
        });
    }

    private static boolean unchanged(MatchTournamentMatchRow now, MatchTournamentMatchRow listed) {
        return now != null && now.getState() == WAITING && now.getUpdatedMs() == listed.getUpdatedMs()
                && now.getSquadAId() == listed.getSquadAId() && now.getSquadBId() == listed.getSquadBId();
    }

    /** 这支队能不能热身：本季的、草稿或已报名、人数够出战。 */
    static boolean mayWarmUp(MatchTournamentSeasonRow season, MatchTournamentSquadRow squad) {
        return squad != null && squad.getSeasonId() == season.getSeasonId() && (squad.getState() == DRAFT || squad.getState() == REGISTERED)
                && squad.getMemberCount() >= season.getBattleTeamSize();
    }

    /** 海选：都已报名、没进对阵树、场次没满，这一对的交手次数没到上限（全服已报名不超过四队时两场，否则一场，防刷分）。 */
    private boolean squadsMayPair(Connection c, MatchTournamentSeasonRow season, int phase, MatchTournamentSquadRow a, MatchTournamentSquadRow b)
            throws SQLException {
        if (phase == PHASE_WARMUP) {
            return mayWarmUp(season, a) && mayWarmUp(season, b);
        }
        for (MatchTournamentSquadRow s : new MatchTournamentSquadRow[] {a, b}) {
            if (s == null || s.getSeasonId() != season.getSeasonId() || s.getState() != REGISTERED || s.getSeedRank() != 0
                    || s.getQualifierPlayed() >= tables.rule().getQualifierMaxMatches()) {
                return false;
            }
        }
        String met = "SELECT COUNT(*) FROM match_tournament_match WHERE season_id=? AND squad_a_id=? AND squad_b_id=? AND phase=? AND state IN(2,3,4,6)";
        long meetings = number(c, met, season.getSeasonId(), a.getSquadId(), b.getSquadId(), phase)
                + number(c, met, season.getSeasonId(), b.getSquadId(), a.getSquadId(), phase);
        // 只数到 5：要的只是「全服已报名是否不超过四队」，不为它数整季上百万支队
        long registered = number(c, "SELECT COUNT(*) FROM (SELECT squad_id FROM match_tournament_squad WHERE season_id=? AND state=? LIMIT 5) t",
                season.getSeasonId(), REGISTERED);
        return meetings < (registered <= 4 ? 2 : 1);
    }

    /**
     * 驱动兜底：撤掉阵容里有人区域探测已过期（离线超过探测有效期）的等待单。不撤的话它们占着每次配对看的那一段却永远配不上。
     * 条件写，队长刚刷新过的单不动；队长回来重新按开始即可再挂。
     */
    void withdrawOffline() throws SQLException {
        for (int phase : new int[] {PHASE_QUALIFIER, PHASE_WARMUP}) {
            sql.read(c -> {
                MatchTournamentSeasonRow season = latestSeason(c);
                if (season == null || season.getStage() != REGISTRATION && season.getStage() != QUALIFIER) {
                    return null;
                }
                long now = sql.now();
                Collection<MatchTournamentMatchRow> entries = waiting(c, season.getSeasonId(), phase, 0L);
                TournamentFighters able = fighters.load(c, players(entries), now);
                for (MatchTournamentMatchRow m : entries) {
                    if (!able.probed(lineupA(m))) {
                        exec(c, "UPDATE match_tournament_match SET state=?,finished_ms=?,updated_ms=? WHERE match_id=? AND state=? AND updated_ms=?",
                                FORFEIT, now, nextStamp(now, m.getUpdatedMs()), m.getMatchId(), WAITING, m.getUpdatedMs());
                    }
                }
                return null;
            });
        }
    }

    // ---- 局间开局 ----

    /** 局间换阵到点以后这一场该怎么办。 */
    enum IntermissionAction { RETRY, LAUNCH, NO_SHOW_A, NO_SHOW_B }

    /**
     * 双方都能开战而且有共同机房就开局；过了下一局开局时刻 {@link #NO_SHOW_GRACE_MS} 仍只有一方凑不齐，那一方这一局判负；
     * 双方都凑不齐、或都能开战却没有共同机房，不判任何一方，一直重试到本场截止，由超时裁决按已打的胜场判。
     */
    static IntermissionAction intermissionAction(boolean canA, boolean canB, boolean together, long now, long scheduledStartMs) {
        if (canA && canB && together) {
            return IntermissionAction.LAUNCH;
        }
        if (canA != canB && now >= scheduledStartMs + NO_SHOW_GRACE_MS) {
            return canA ? IntermissionAction.NO_SHOW_B : IntermissionAction.NO_SHOW_A;
        }
        return IntermissionAction.RETRY;
    }

    /** 驱动每拍扫一遍局间换阵到点的对局，每场各开一笔事务处理；转就绪的放进 {@code out}（中途出错也照样要开局）。 */
    void takeDueIntermissions(List<LaunchSpec> out) throws SQLException {
        long now = sql.now();
        // 过了本场截止的不在这里开，交给超时裁决
        for (MatchTournamentMatchRow due : sql.read(c -> {
            MatchTournamentSeasonRow season = latestSeason(c);
            return season == null || season.getStage() != KNOCKOUT ? List.<MatchTournamentMatchRow>of() : list(c, MatchTournamentMatchRow.class,
                    "season_id=? AND phase=? AND state=? AND intermission_deadline_ms>0 AND intermission_deadline_ms<=? AND deadline_ms>? ORDER BY match_id LIMIT 16",
                    season.getSeasonId(), PHASE_KNOCKOUT, INTERMISSION, now, now);
        })) {
            LaunchSpec spec = takeDueIntermission(due);
            if (spec != null) {
                out.add(spec);
            }
        }
    }

    private LaunchSpec takeDueIntermission(MatchTournamentMatchRow due) throws SQLException {
        return sql.inTx(c -> {
            long now = sql.now();
            // 判负的那一局与赛后结算同样推进对阵树，所以要锁赛季
            MatchTournamentSeasonRow season = lockSeason(c, due.getSeasonId());
            MatchTournamentSquadRow[] sides = lockSides(c, due.getPhase(), due.getSquadAId(), due.getSquadBId());
            MatchTournamentMatchRow m = lockMatch(c, due.getMatchId());
            if (m == null || sides[0] == null || sides[1] == null || m.getState() != INTERMISSION
                    || m.getSquadAId() != due.getSquadAId() || m.getSquadBId() != due.getSquadBId()
                    || m.getIntermissionDeadlineMs() == 0L || m.getIntermissionDeadlineMs() > now || now >= m.getDeadlineMs()) {
                return null;
            }
            List<Long> a = sideLineup(c, m.getSquadAId(), lineupA(m), season.getBattleTeamSize());
            List<Long> b = sideLineup(c, m.getSquadBId(), lineupB(m), season.getBattleTeamSize());
            TournamentFighters able = fighters.load(c, Stream.concat(a.stream(), b.stream()).toList(), now);
            switch (intermissionAction(able.canFight(a), able.canFight(b), able.canFight(a, b), now, m.getScheduledStartMs())) {
                case LAUNCH -> {
                    MatchTournamentMatchRow ready = m.toBuilder().setLineupA(encode(a)).setLineupB(encode(b)).setReadyA(true).setReadyB(true)
                            .setState(READY).setIntermissionDeadlineMs(0L).setUpdatedMs(nextStamp(now, m.getUpdatedMs())).build();
                    DB.updateByPk(c, ready);
                    return spec(ready, sides[0], sides[1], gameBattleIds(c, m.getMatchId()));
                }
                case NO_SHOW_A -> results.finishKnockoutGame(c, season, m.toBuilder(), sides[0], sides[1], m.getSquadBId(),
                        eBattleOutcome.BATTLE_OUTCOME_SIDE_B_WIN_VALUE, true, now);
                case NO_SHOW_B -> results.finishKnockoutGame(c, season, m.toBuilder(), sides[0], sides[1], m.getSquadAId(),
                        eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN_VALUE, true, now);
                case RETRY -> exec(c, "UPDATE match_tournament_match SET intermission_deadline_ms=?,updated_ms=? WHERE match_id=?",
                        now + RETRY_MS, nextStamp(now, m.getUpdatedMs()), m.getMatchId());
            }
            return null;
        });
    }

    /** 局间到点开局用的阵容：沿用这一方上次按开始时的；其中有人已不在队里就按首发位重排，人数不够返回空（这一方此刻不能开战）。 */
    private static List<Long> sideLineup(Connection c, long squadId, List<Long> stored, int size) throws SQLException {
        List<MatchTournamentMemberRow> members = members(c, squadId);
        for (List<Long> wanted : List.of(stored, List.<Long>of())) {
            try {
                return resolveLineup(members, wanted, size);
            } catch (DomainException changed) {
                // 换下一种取法
            }
        }
        return List.of();
    }
}
