package com.game.match.ranked;

import com.game.common.deadline.Deadline;
import com.game.common.player.PlayerRouteAuthority;
import com.game.common.token.NetworkProbes;
import com.game.discovery.sql.AuthorityJdbc;
import com.game.match.feature.MatchFeatureTables;
import com.game.match.feature.pb.MatchRankedAdmissionGateRow;
import com.game.match.feature.pb.MatchRankedBattleRow;
import com.game.match.feature.pb.MatchRankedFeaturedBuildList;
import com.game.match.feature.pb.MatchRankedFeaturedBuildRow;
import com.game.match.feature.pb.MatchRankedPlayerPrefsRow;
import com.game.match.feature.pb.MatchRankedPlayerSeasonRow;
import com.game.match.feature.pb.MatchRankedRewardRow;
import com.game.match.feature.pb.MatchRankedRivalryRow;
import com.game.match.feature.pb.MatchRankedSeasonRow;
import com.game.match.feature.pb.MatchRankedUnsettledRow;
import com.game.match.support.MatchTx;
import com.game.match.support.PurgeBatch;
import com.game.pbmysql.PbMysql;
import com.game.proto.BattleParticipationFact;
import com.game.proto.BattleSettlementData;
import com.game.proto.RankedMatchContext;
import com.game.proto.RankedMemberLoadout;
import com.game.proto.RankedPresetSelection;
import com.game.proto.RankedRivalryEncounter;
import com.game.proto.SkillCloneRuleKind;
import com.game.proto.contracts.kafka.BattleResultEvent;
import com.game.proto.contracts.kafka.BattleResultTeam;
import com.game.proto.eBattleOutcome;
import com.game.proto.match.RankedBattleSettlementView;
import com.game.proto.match.RankedCosmeticLoadout;
import com.game.proto.match.RankedFeaturedBuildView;
import com.game.proto.match.RankedMatchRatingStatus;
import com.game.proto.match.RankedPlayerSeasonSummary;
import com.game.proto.match.RankedRewardEntitlement;
import com.game.proto.match.RankedRewardKind;
import com.game.proto.match.RankedRivalrySummary;
import com.game.proto.match.RankedSeasonInfo;
import com.game.proto.match.RankedSeasonState;
import com.game.proto.match.RankedTier;
import com.game.table.RankedRuleTable;
import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.LongSupplier;
import javax.sql.DataSource;

/** 论剑排位五张权威表的存取（赛季、单排预设与饰品偏好、个人赛季进度、权益、排位战果明细）。 */
public final class RankedStore {

    private static final long MILLIS_PER_DAY = 86_400_000L;
    private static final long FEATURED_CACHE_TTL_MS = 5_000L;
    /** 本人战果留多久。 */
    private static final long BATTLE_RETENTION_MS = 30 * MILLIS_PER_DAY;

    private record FeaturedCacheKey(int seasonId, int limit) {
    }

    private record FeaturedCacheEntry(long loadedAtMs, List<RankedFeaturedBuildView> builds) {
    }

    private final java.util.concurrent.ConcurrentHashMap<FeaturedCacheKey, FeaturedCacheEntry> featuredCache =
            new java.util.concurrent.ConcurrentHashMap<>();

    public enum WriteStatus {
        OK, SEASON_SETTLING, PRESET_INVALID, RULE_VERSION_MISMATCH
    }

    public record PrefsWriteResult(WriteStatus status, MatchRankedPlayerPrefsRow row, int ruleVersion) {
    }

    public record ProfileData(MatchRankedSeasonRow currentSeason,
                              MatchRankedPlayerSeasonRow currentProgress,
                              MatchRankedPlayerPrefsRow prefs,
                              List<MatchRankedRewardRow> entitlements,
                              List<MatchRankedPlayerSeasonRow> history,
                              List<MatchRankedSeasonRow> pastSeasons,
                              List<RankedFeaturedBuildView> featuredBuilds,
                              List<RankedRivalrySummary> topRivals) {
    }

    /**
     * 一名玩家在一局之后的成绩，进榜用。
     *
     * @param achievedMs 这个分数是什么时候达到的：分数没变就还是原来那一刻，同分先到的在前
     * @param games      本模式已入账的局数，榜按它认新旧
     */
    public record Score(long ratingCenti, long achievedMs, long games) {
    }

    /** 与评分同事务提交的论剑落账：只把本季已亮段的人交给赛季榜。 */
    public record SeasonCommitResult(int seasonId, long rankGeneration, Map<Long, Score> qualified) {
    }

    private final PbMysql db = MatchFeatureTables.registry();
    private final DataSource dataSource;
    private final RankedTables tables;
    private final LongSupplier clockMs;

    public RankedStore(DataSource dataSource, RankedTables tables, LongSupplier clockMs) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.tables = Objects.requireNonNull(tables, "tables");
        this.clockMs = clockMs == null ? System::currentTimeMillis : clockMs;
    }

    /** 确保至少存在一个当前赛季（空表时按 RankedRule 惰性创建 S1）。 */
    public MatchRankedSeasonRow ensureActiveSeason() throws SQLException {
        try (Connection c = dataSource.getConnection()) {
            return ensureSeason(c);
        }
    }

    public ProfileData loadProfile(long playerId, boolean includeHistory) throws SQLException {
        try (Connection c = dataSource.getConnection()) {
            MatchRankedSeasonRow current = ensureSeason(c);
            long carryRating = readCarryOverRating(c, playerId);
            MatchRankedPlayerSeasonRow progress = readPlayerSeason(c, current.getSeasonId(), playerId)
                    .orElseGet(() -> defaultProgress(current.getSeasonId(), playerId, carryRating));
            MatchRankedPlayerPrefsRow prefs = readPrefs(c, playerId).orElseGet(() -> defaultPrefs(playerId));
            List<MatchRankedRewardRow> rewards = readRewards(c, playerId);
            List<MatchRankedPlayerSeasonRow> history = List.of();
            List<MatchRankedSeasonRow> pastSeasons = List.of();
            if (includeHistory) {
                history = readPlayerHistory(c, playerId, current.getSeasonId());
                pastSeasons = readPastSeasons(c, current.getSeasonId());
            }
            List<RankedFeaturedBuildView> featuredBuilds = readTopFeaturedBuildsCached(c, current.getSeasonId(), 5);
            List<RankedRivalrySummary> topRivals = readTopRivals(c, current.getSeasonId(), playerId, 8);
            return new ProfileData(current, progress, prefs, rewards, history, pastSeasons, featuredBuilds, topRivals);
        }
    }

    public RankedTables tables() {
        return tables;
    }

    /** 本机撮合用：没有成局事务，赛季与评分都现读。 */
    public Optional<RankedMatchContext> buildRankedContext(List<Long> roster, int[] teams) throws SQLException {
        try (Connection c = dataSource.getConnection()) {
            return buildRankedContext(c, roster, teams, Map.of(), clockMs.getAsLong());
        }
    }

    /**
     * 论剑一局的上下文，用本人真实养成。由成局事务调，和成局一起提交。
     *
     * <p>禁招位、公开观摩与最高分都按撮合用的那份评分快照算，本季战绩行只用来读连胜：新赛季头一局谁都还没有战绩行，照它算人人都是 1500，
     * 高分段的头一局就没有禁招、也不能观摩。
     *
     * @param teams   与 {@code roster} 一一对应的队伍号（0 / 1）
     * @param ratings 各人入队时的评分快照；没有带的读当前评分
     * @return 空 = 本季不再开新局（结算中，或已经到了截止时刻）
     */
    public Optional<RankedMatchContext> buildRankedContext(Connection c, List<Long> roster, int[] teams, Map<Long, Long> ratings,
                                                           long nowMs) throws SQLException {
        MatchRankedSeasonRow current = ensureSeason(c);
        if (!open(current, nowMs)) {
            return Optional.empty();
        }
        RankedMatchContext.Builder ctx = RankedMatchContext.newBuilder()
                .setSeasonId(current.getSeasonId())
                .setSeasonKey(current.getSeasonKey())
                .setRankGeneration(current.getRankGeneration() != 0L
                        ? current.getRankGeneration()
                        : Integer.toUnsignedLong(current.getSeasonId()))
                .setRuleVersion(tables.ruleVersion())
                .setConfigFingerprint(tables.configFingerprint())
                .setTeamSize(roster.size() / 2)
                .setUseFreePreset(false);
        long minRatingCenti = Long.MAX_VALUE;
        long maxRatingCenti = 0L;
        List<Long> sideA = new ArrayList<>();
        List<Long> sideB = new ArrayList<>();
        for (int i = 0; i < roster.size(); i++) {
            long playerId = roster.get(i);
            (teams[i] == 0 ? sideA : sideB).add(playerId);
            Long snapshot = ratings.get(playerId);
            long ratingCenti = snapshot != null ? snapshot : readCarryOverRating(c, playerId);
            minRatingCenti = Math.min(minRatingCenti, ratingCenti);
            maxRatingCenti = Math.max(maxRatingCenti, ratingCenti);
            int streak = readPlayerSeason(c, current.getSeasonId(), playerId).map(MatchRankedPlayerSeasonRow::getCurrentWinStreak).orElse(0);
            if (streak >= 3) {
                ctx.putMemberWinStreaks(playerId, streak);
            }
        }
        RankedRuleTable rule = tables.rule();
        if (minRatingCenti >= Integer.toUnsignedLong(rule.getSkillBanMinRatingCenti())) {
            ctx.setSkillBanSlotsPerTeam(rule.getSkillBanSlotsPerTeam());
        }
        long spectateMinCenti = Integer.toUnsignedLong(rule.getTierQingfengCenti());
        return Optional.of(ctx.setPeakRatingCenti(maxRatingCenti)
                .setAllowPublicSpectate(maxRatingCenti >= (spectateMinCenti == 0L ? 152_000L : spectateMinCenti))
                .addAllRivalryEncounters(loadRivalryEncountersForRoster(c, current.getSeasonId(), sideA, sideB))
                .build());
    }

    /** 本季还开新局。截止时刻一到就不开，不等换季把状态改成结算中。 */
    static boolean open(MatchRankedSeasonRow season, long nowMs) {
        return season.getState() == RankedSeasonState.RANKED_SEASON_STATE_ACTIVE_VALUE
                && (season.getEndMs() == 0L || Long.compareUnsigned(nowMs, season.getEndMs()) < 0);
    }

    /**
     * 娱乐场的公平模板（不计正式排位）：各人用自己存的预设，没存过用缺省。技能克隆全员同一套缺省角色、不带宠物，只比技能与走位；
     * 模板没配克隆规则的技能克隆局开不了。
     */
    public RankedMatchContext buildFreePresetContext(int mode, int battleConfigId, int teamSize, List<Long> roster) throws SQLException {
        boolean clone = mode == com.game.match.support.MatchModes.SKILL_CLONE;
        SkillCloneRuleKind cloneRule = clone ? tables.skillCloneRule(battleConfigId) : SkillCloneRuleKind.SKILL_CLONE_NONE;
        if (clone && cloneRule == SkillCloneRuleKind.SKILL_CLONE_NONE) {
            throw new IllegalStateException("skill clone template has no clone rule: " + Integer.toUnsignedString(battleConfigId));
        }
        RankedMatchContext.Builder ctx = RankedMatchContext.newBuilder()
                .setSeasonId(0)
                .setRuleVersion(tables.ruleVersion())
                .setConfigFingerprint(tables.configFingerprint())
                .setTeamSize(teamSize)
                .setUseFreePreset(true)
                .setSkillCloneRule(cloneRule);
        List<Long> sortedRoster = new ArrayList<>(roster);
        sortedRoster.sort(Long::compareUnsigned);
        if (clone) {
            var shared = RankedPresetSelection.newBuilder().setCharacterPresetId(tables.rule().getDefaultCharacterPresetId()).build();
            sortedRoster.forEach(playerId -> ctx.addMembers(RankedMemberLoadout.newBuilder().setPlayerId(playerId).setPresets(shared)));
            return ctx.build();
        }
        try (Connection c = dataSource.getConnection()) {
            for (long playerId : sortedRoster) {
                // 存的那一对如今不再开放，也用缺省，不能让一个人的旧存档拖得全场开不了局
                ctx.addMembers(RankedMemberLoadout.newBuilder().setPlayerId(playerId)
                        .setPresets(toPresetSelection(readPrefs(c, playerId)
                                .filter(saved -> tables.isValidPair(saved.getCharacterPresetId(), saved.getPetPresetId()))
                                .orElseGet(() -> defaultPrefs(playerId)))));
            }
        }
        return ctx.build();
    }

    public PrefsWriteResult savePreset(long playerId, int characterPresetId, int petPresetId, int ruleVersion) throws SQLException {
        int currentRuleVer = tables.ruleVersion();
        if (ruleVersion != 0 && ruleVersion != currentRuleVer) {
            return new PrefsWriteResult(WriteStatus.RULE_VERSION_MISMATCH, null, currentRuleVer);
        }
        if (!tables.isValidPair(characterPresetId, petPresetId)) {
            return new PrefsWriteResult(WriteStatus.PRESET_INVALID, null, currentRuleVer);
        }
        return MatchTx.run(dataSource, c -> {
            // 预设与饰品同在一行，读整行再写回：先锁本人角色行排队，不然两笔都赶在第一次时，后写的会盖掉先写的
            PlayerRouteAuthority.lock(c, List.of(playerId), 3);
            MatchRankedSeasonRow season = ensureSeason(c);
            if (season.getState() == RankedSeasonState.RANKED_SEASON_STATE_SETTLING_VALUE) {
                return new PrefsWriteResult(WriteStatus.SEASON_SETTLING, null, currentRuleVer);
            }
            MatchRankedPlayerPrefsRow existing = readPrefs(c, playerId).orElseGet(() -> defaultPrefs(playerId));
            long now = clockMs.getAsLong();
            MatchRankedPlayerPrefsRow updated = existing.toBuilder()
                    .setPlayerId(playerId)
                    .setCharacterPresetId(characterPresetId)
                    .setPetPresetId(petPresetId)
                    .setRuleVersion(currentRuleVer)
                    .setUpdatedMs(now)
                    .build();
            upsertPrefs(c, updated);
            return new PrefsWriteResult(WriteStatus.OK, updated, currentRuleVer);
        });
    }

    public PrefsWriteResult updateCosmetic(long playerId, RankedCosmeticLoadout loadout) throws SQLException {
        if (loadout == null) {
            return new PrefsWriteResult(WriteStatus.PRESET_INVALID, null, tables.ruleVersion());
        }
        return MatchTx.run(dataSource, c -> {
            PlayerRouteAuthority.lock(c, List.of(playerId), 3); // 同 savePreset：两处写同一行
            List<MatchRankedRewardRow> owned = readRewards(c, playerId);
            if (!ownsCode(owned, RankedRewardKind.RANKED_REWARD_TALISMAN, loadout.getEquippedTalismanCode())
                    || !ownsCode(owned, RankedRewardKind.RANKED_REWARD_AVATAR_PATTERN, loadout.getEquippedAvatarPatternCode())
                    || !ownsCode(owned, RankedRewardKind.RANKED_REWARD_CARD_BACKGROUND, loadout.getEquippedCardBgCode())
                    || !ownsTitleCode(owned, loadout.getEquippedTitleCode())) {
                return new PrefsWriteResult(WriteStatus.PRESET_INVALID, null, tables.ruleVersion());
            }
            MatchRankedPlayerPrefsRow existing = readPrefs(c, playerId).orElseGet(() -> defaultPrefs(playerId));
            long now = clockMs.getAsLong();
            MatchRankedPlayerPrefsRow updated = existing.toBuilder()
                    .setPlayerId(playerId)
                    .setEquippedTalismanCode(loadout.getEquippedTalismanCode())
                    .setEquippedAvatarPatternCode(loadout.getEquippedAvatarPatternCode())
                    .setEquippedCardBgCode(loadout.getEquippedCardBgCode())
                    .setEquippedTitleCode(loadout.getEquippedTitleCode())
                    .setHideTalisman(loadout.getHideTalisman())
                    .setUpdatedMs(now)
                    .build();
            upsertPrefs(c, updated);
            return new PrefsWriteResult(WriteStatus.OK, updated, tables.ruleVersion());
        });
    }

    /**
     * 成局事务的最后登记这一局：换季要等它了结。本季已经停招就不收，回 false，调用方整笔撤销。
     *
     * <p>先锁自己那一条闸再读：停招要改全部闸条，等得到所有还没提交的成局，所以停招提交以后不会再有旧季的局冒出来。
     */
    public boolean track(Connection c, long battleId, int seasonId) throws SQLException {
        MatchRankedAdmissionGateRow stripe = MatchRankedAdmissionGateRow.newBuilder()
                .setStripeId((int) Long.remainderUnsigned(battleId, MatchFeatureTables.RANKED_ADMISSION_STRIPES))
                .build();
        Optional<MatchRankedAdmissionGateRow> gate = db.findOneByPkForUpdate(c, stripe);
        if (gate.isEmpty()) {
            // 锁不住不存在的行：先补上再锁
            db.insertIgnore(c, stripe);
            gate = db.findOneByPkForUpdate(c, stripe);
        }
        if (seasonId <= gate.orElseThrow(() -> new SQLException("ranked admission gate row is missing")).getClosedSeasonId()) {
            return false;
        }
        db.insert(c, MatchRankedUnsettledRow.newBuilder().setBattleId(battleId).setSeasonId(seasonId).build());
        return true;
    }

    /** 这一局不会有流派增量要并了：没开成、作废、不计分，或者没人带得出流派。 */
    public void forget(Connection c, long battleId) throws SQLException {
        db.deleteByPk(c, MatchRankedUnsettledRow.newBuilder().setBattleId(battleId).build());
    }

    /** 同 {@link #forget(Connection, long)}，自己一笔事务。 */
    public void forget(long battleId) throws SQLException {
        new AuthorityJdbc(dataSource).tx(Deadline.after(3_000), s -> {
            forget(s.connection(), battleId);
            return null;
        });
    }

    /** 作废的一局（节点丢失、到期强制中止）：不改分、不记场次，给每个人留一行「已作废」的战果，客户端查得到这一局的下文。 */
    public void recordVoid(Connection c, long battleId, RankedMatchContext ctx, Map<Long, Integer> teamByPlayer, long nowMs) throws SQLException {
        for (Map.Entry<Long, Integer> member : teamByPlayer.entrySet()) {
            long playerId = member.getKey();
            MatchRankedPlayerSeasonRow progress = readPlayerSeason(c, ctx.getSeasonId(), playerId)
                    .orElse(MatchRankedPlayerSeasonRow.getDefaultInstance());
            long rating = readCarryOverRating(c, playerId);
            int tier = tables.tierFor(rating, progress.getQualified()).getNumber();
            insertBattleRow(c, MatchRankedBattleRow.newBuilder()
                    .setPlayerId(playerId)
                    .setBattleId(battleId)
                    .setSeasonId(ctx.getSeasonId())
                    .setTeamSize(ctx.getTeamSize())
                    .setStatus(RankedMatchRatingStatus.RANKED_MATCH_RATING_VOID_VALUE)
                    .setOutcome(eBattleOutcome.BATTLE_OUTCOME_ONGOING_VALUE)
                    .setPlayerTeamIndex(member.getValue())
                    .setRatingBeforeCenti(rating)
                    .setRatingAfterCenti(rating)
                    .setTierBefore(tier)
                    .setTierAfter(tier)
                    .setSeasonValidMatchesAfter(progress.getValidMatches())
                    .setSettledAtMs(nowMs)
                    .build());
        }
    }

    /**
     * 与评分同事务落账一局论剑：本季进度、首次亮段、里程碑权益、宿敌账本、各人战果，流派增量留在这一局的待了结行上。
     *
     * @param preCenti 全部参战者入账前的评分，角色已经注销删掉的也在里面（按默认分给对手算分）
     * @param after    还在的人入账后的成绩。只给他们写行：删掉的人不再留下新的一行，别人的账本上也不再写他的名字
     * @return 本季已亮段的人交给赛季榜的成绩
     */
    public SeasonCommitResult recordBattleResultInTx(Connection c, BattleResultEvent event, Map<Long, Long> preCenti,
                                                     Map<Long, Score> after, boolean roundCapDraw, long nowMs) throws SQLException {
        RankedMatchContext ctx = event.getRankedContext();
        int requestedSeasonId = ctx.getSeasonId();
        MatchRankedSeasonRow season = requestedSeasonId != 0
                ? readSeasonById(c, requestedSeasonId).orElseThrow(() -> new SQLException("排位赛季不存在 season=" + requestedSeasonId))
                : ensureSeason(c);
        int seasonId = season.getSeasonId();
        int teamSize = ctx.getTeamSize();
        if (teamSize == 0 && event.getTeamsCount() > 0) {
            teamSize = event.getTeams(0).getPlayerIdsCount();
        }
        Map<Long, BattleParticipationFact> factsByPlayer = new HashMap<>();
        for (BattleParticipationFact fact : event.getParticipationFactsList()) {
            factsByPlayer.put(fact.getPlayerId(), fact);
        }
        Map<Long, BattleSettlementData> settlementsByPlayer = new HashMap<>();
        for (BattleSettlementData st : event.getSettlementsList()) {
            settlementsByPlayer.put(st.getPlayerId(), st);
        }
        java.util.Set<Long> fledSet = new java.util.HashSet<>(event.getFledPlayerIdsList());
        Map<Long, RankedPresetSelection> loadoutByPlayer = new HashMap<>();
        for (RankedMemberLoadout loadout : ctx.getMembersList()) {
            loadoutByPlayer.put(loadout.getPlayerId(), loadout.getPresets());
        }
        Map<Long, Integer> teamByPlayer = new HashMap<>();
        for (BattleResultTeam team : event.getTeamsList()) {
            for (long pid : team.getPlayerIdsList()) {
                teamByPlayer.putIfAbsent(pid, team.getTeamIndex());
            }
        }
        Map<Long, Score> qualified = new java.util.LinkedHashMap<>();
        List<Long> sortedPlayers = new ArrayList<>(preCenti.keySet());
        sortedPlayers.sort(Long::compareUnsigned);
        RankedRuleTable rule = tables.rule();
        Map<Long, MatchRankedPlayerSeasonRow> preSeasonRows = new HashMap<>();
        for (long pid : sortedPlayers) {
            preSeasonRows.put(pid, readPlayerSeasonForUpdate(c, seasonId, pid)
                    .orElseGet(() -> defaultProgress(seasonId, pid, preCenti.get(pid))));
        }
        boolean zeroRound = event.getTotalRounds() == 0;
        eBattleOutcome effectiveOutcome = roundCapDraw ? eBattleOutcome.BATTLE_OUTCOME_DRAW : event.getOutcome();
        // 论剑 V6：预读双方历史宿敌行（FOR UPDATE），供本局雪耻复仇判定与同事务更新。
        record RivalryPair(long playerId, long opponentId) {}
        Map<RivalryPair, MatchRankedRivalryRow> priorRivalries = new HashMap<>();
        if (!zeroRound) {
            List<RivalryPair> pairs = new ArrayList<>();
            for (long pid : sortedPlayers) {
                int myTeam = teamByPlayer.getOrDefault(pid, 0);
                for (long oppId : sortedPlayers) {
                    if (teamByPlayer.getOrDefault(oppId, 0) != myTeam) {
                        pairs.add(new RivalryPair(pid, oppId));
                    }
                }
            }
            pairs.sort((a, b) -> {
                int cmp = Long.compareUnsigned(a.playerId(), b.playerId());
                return cmp != 0 ? cmp : Long.compareUnsigned(a.opponentId(), b.opponentId());
            });
            for (RivalryPair pair : pairs) {
                readRivalryRowForUpdate(c, seasonId, pair.playerId(), pair.opponentId())
                        .ifPresent(row -> priorRivalries.put(pair, row));
            }
        }
        long highTierMin = rule.getTierQingfengCenti() == 0 ? 152_000L : Integer.toUnsignedLong(rule.getTierQingfengCenti());
        Map<String, MatchRankedFeaturedBuildRow.Builder> builds = new java.util.TreeMap<>();
        for (long playerId : sortedPlayers) {
            Score score = after.get(playerId);
            if (score == null) {
                continue;
            }
            long beforeRating = preCenti.get(playerId);
            long afterRating = score.ratingCenti();
            boolean fled = fledSet.contains(playerId);
            int teamIndex = teamByPlayer.getOrDefault(playerId, 0);
            boolean playerWon = !zeroRound && (
                    (teamIndex == 0 && effectiveOutcome == eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN)
                            || (teamIndex == 1 && effectiveOutcome == eBattleOutcome.BATTLE_OUTCOME_SIDE_B_WIN));
            boolean participated = RankedTables.evaluateParticipation(factsByPlayer.get(playerId),
                    settlementsByPlayer.get(playerId), event.getTotalRounds(), playerWon, fled);
            // 用本人真实养成的局没有预设，留 0
            RankedPresetSelection presets = loadoutByPlayer.getOrDefault(playerId, RankedPresetSelection.getDefaultInstance());
            MatchRankedPlayerSeasonRow prev = preSeasonRows.get(playerId);
            RankedTier tierBefore = tables.tierFor(beforeRating, prev.getQualified());
            MatchRankedBattleRow.Builder battle = MatchRankedBattleRow.newBuilder()
                    .setPlayerId(playerId)
                    .setBattleId(event.getBattleId())
                    .setSeasonId(seasonId)
                    .setTeamSize(teamSize)
                    .setOutcome(effectiveOutcome.getNumber())
                    .setPlayerTeamIndex(teamIndex)
                    .setTotalRounds(event.getTotalRounds())
                    .setParticipated(participated)
                    .setFled(fled)
                    .setRatingBeforeCenti(beforeRating)
                    .setRatingAfterCenti(afterRating)
                    .setRatingDeltaCenti(afterRating - beforeRating)
                    .setTierBefore(tierBefore.getNumber())
                    .setSettledAtMs(nowMs)
                    .setCharacterPresetId(presets.getCharacterPresetId())
                    .setPetPresetId(presets.getPetPresetId());
            if (zeroRound) {
                // 0 回合不计分，胜负、连胜、宿敌与里程碑都不动，只留一行战果
                insertBattleRow(c, battle
                        .setStatus(RankedMatchRatingStatus.RANKED_MATCH_RATING_ZERO_ROUND_VALUE)
                        .setTierAfter(tierBefore.getNumber())
                        .setSeasonValidMatchesAfter(prev.getValidMatches())
                        .setWinStreakAfter(prev.getCurrentWinStreak())
                        .build());
                continue;
            }
            boolean qualifiedAfter = prev.getQualified() || participated;
            boolean newlyQualified = !prev.getQualified() && qualifiedAfter;
            long qualifiedAt = prev.getQualified() ? prev.getQualifiedAtMs() : (newlyQualified ? nowMs : 0L);
            int validAfter = prev.getValidMatches() + (participated ? 1 : 0);
            int wins = prev.getWins();
            int losses = prev.getLosses();
            int draws = prev.getDraws();
            int curStreak = prev.getCurrentWinStreak();
            int bestStreak = prev.getBestWinStreak();
            int endedOpponentStreak = 0;
            if (effectiveOutcome == eBattleOutcome.BATTLE_OUTCOME_DRAW) {
                draws++;
            } else if (playerWon) {
                wins++;
                curStreak++;
                if (curStreak > bestStreak) {
                    bestStreak = curStreak;
                }
                BattleSettlementData st = settlementsByPlayer.get(playerId);
                if (st != null && st.getEndedOpponentStreak() >= 3) {
                    endedOpponentStreak = st.getEndedOpponentStreak();
                } else {
                    for (Map.Entry<Long, Integer> opp : teamByPlayer.entrySet()) {
                        if (opp.getValue() == teamIndex) {
                            continue;
                        }
                        int oppStreak = ctx.getMemberWinStreaksOrDefault(opp.getKey(), 0);
                        if (oppStreak < 3) {
                            MatchRankedPlayerSeasonRow oppRow = preSeasonRows.get(opp.getKey());
                            if (oppRow != null) {
                                oppStreak = oppRow.getCurrentWinStreak();
                            }
                        }
                        if (oppStreak >= 3 && oppStreak > endedOpponentStreak) {
                            endedOpponentStreak = oppStreak;
                        }
                    }
                }
            } else {
                losses++;
                curStreak = 0;
            }
            long peak = qualifiedAfter ? Math.max(prev.getPeakRatingCenti(), afterRating) : prev.getPeakRatingCenti();
            int bits = prev.getMilestoneBits();
            List<RankedRewardEntitlement> unlocked = new ArrayList<>();
            if (participated) {
                if ((bits & 1) == 0 && validAfter >= rule.getMilestoneAvatarMatches()) {
                    bits |= 1;
                    unlocked.add(grantReward(c, playerId, seasonId, RankedRewardKind.RANKED_REWARD_AVATAR_PATTERN,
                            rule.getMilestoneAvatarMatches(), season.getSeasonKey() + "_avatar_pattern", nowMs));
                }
                if ((bits & 2) == 0 && validAfter >= rule.getMilestoneCardMatches()) {
                    bits |= 2;
                    unlocked.add(grantReward(c, playerId, seasonId, RankedRewardKind.RANKED_REWARD_CARD_BACKGROUND,
                            rule.getMilestoneCardMatches(), season.getSeasonKey() + "_card_bg", nowMs));
                }
                if ((bits & 4) == 0 && validAfter >= rule.getMilestoneTalismanMatches()) {
                    bits |= 4;
                    unlocked.add(grantReward(c, playerId, seasonId, RankedRewardKind.RANKED_REWARD_TALISMAN,
                            rule.getMilestoneTalismanMatches(), season.getSeasonKey() + "_qingyun_talisman", nowMs));
                }
                int winTarget = tables.winMilestoneMatches();
                if ((bits & 8) == 0 && winTarget > 0 && wins >= winTarget) {
                    bits |= 8;
                    unlocked.add(grantReward(c, playerId, seasonId, RankedRewardKind.RANKED_REWARD_WIN_MILESTONE,
                            winTarget, season.getSeasonKey() + "_win_milestone_" + winTarget, nowMs));
                }
            }
            MatchRankedPlayerSeasonRow nextProgress = prev.toBuilder()
                    .setSeasonId(seasonId)
                    .setPlayerId(playerId)
                    .setQualified(qualifiedAfter)
                    .setRatingCenti(afterRating)
                    .setPeakRatingCenti(peak)
                    .setValidMatches(validAfter)
                    .setWins(wins)
                    .setLosses(losses)
                    .setDraws(draws)
                    .setQualifiedAtMs(qualifiedAt)
                    .setMilestoneBits(bits)
                    .setUpdatedMs(nowMs)
                    .setCurrentWinStreak(curStreak)
                    .setBestWinStreak(bestStreak)
                    // 刚亮段的人从这一刻起才在榜上
                    .setRankAchievedMs(newlyQualified ? nowMs : score.achievedMs())
                    .build();
            db.save(c, nextProgress);
            if (qualifiedAfter) {
                qualified.put(playerId, new Score(afterRating, nextProgress.getRankAchievedMs(), score.games()));
            }
            boolean revengedRival = false;
            String revengedOpponentName = "";
            int revengedWinsAfter = 0;
            int revengedLossesAfter = 0;
            boolean isDraw = effectiveOutcome == eBattleOutcome.BATTLE_OUTCOME_DRAW;
            boolean opponentRemoved = false;
            long bestRevengeOpp = 0L;
            MatchRankedRivalryRow bestRevengePrior = null;
            for (long oppId : sortedPlayers) {
                if (teamByPlayer.getOrDefault(oppId, 0) == teamIndex) {
                    continue;
                }
                MatchRankedRivalryRow prior = priorRivalries.get(new RivalryPair(playerId, oppId));
                BattleSettlementData oppSt = settlementsByPlayer.get(oppId);
                String oppName;
                if (!after.containsKey(oppId)) {
                    opponentRemoved = true;
                    oppName = "";
                } else if (oppSt != null && !oppSt.getPlayerDisplayName().isEmpty()) {
                    oppName = oppSt.getPlayerDisplayName();
                } else {
                    oppName = prior != null ? prior.getOpponentName() : "";
                }
                if (playerWon && isRivalryRevengeTarget(prior)) {
                    boolean better = bestRevengePrior == null
                            || Integer.compareUnsigned(prior.getLosses(), bestRevengePrior.getLosses()) > 0
                            || (prior.getLosses() == bestRevengePrior.getLosses()
                                    && Integer.compareUnsigned(prior.getWins(), bestRevengePrior.getWins()) > 0)
                            || (prior.getLosses() == bestRevengePrior.getLosses()
                                    && prior.getWins() == bestRevengePrior.getWins()
                                    && Long.compareUnsigned(oppId, bestRevengeOpp) < 0);
                    if (better) {
                        bestRevengeOpp = oppId;
                        bestRevengePrior = prior;
                        revengedOpponentName = oppName;
                    }
                }
                MatchRankedRivalryRow rivalry = nextRivalryRow(seasonId, playerId, oppId, oppName, prior, isDraw, playerWon,
                        event.getBattleId(), nowMs);
                if (prior == null) {
                    db.insert(c, rivalry);
                } else {
                    db.updateByPk(c, rivalry);
                }
            }
            BattleSettlementData selfSt = settlementsByPlayer.get(playerId);
            if (bestRevengePrior != null) {
                revengedRival = true;
                revengedWinsAfter = bestRevengePrior.getWins() + 1;
                revengedLossesAfter = bestRevengePrior.getLosses();
            } else if (playerWon && selfSt != null && selfSt.getRevengedRival()) {
                revengedRival = true;
                // 战斗服只给名字、不说是哪一个对手：有对手已经删角就不写，免得把他的名字又留下来
                revengedOpponentName = opponentRemoved ? "" : selfSt.getRevengedOpponentName();
                revengedWinsAfter = selfSt.getRevengedWinsAfter();
                revengedLossesAfter = selfSt.getRevengedLossesAfter();
            }
            if (!ctx.getUseFreePreset() && participated && selfSt != null) {
                collectFeaturedBuild(builds, highTierMin, playerId, selfSt, afterRating, playerWon);
            }
            insertBattleRow(c, battle
                    .setStatus(RankedMatchRatingStatus.RANKED_MATCH_RATING_CONFIRMED_VALUE)
                    .setTierAfter(tables.tierFor(afterRating, qualifiedAfter).getNumber())
                    .setNewlyQualified(newlyQualified)
                    .setSeasonValidMatchesAfter(validAfter)
                    .setNewlyUnlockedRewardsProto(ByteString.copyFrom(NetworkProbes.bytes(
                            RankedBattleSettlementView.newBuilder().addAllNewlyUnlockedRewards(unlocked).build())))
                    .setWinStreakAfter(curStreak)
                    .setEndedOpponentStreak(endedOpponentStreak)
                    .setRevengedRival(revengedRival)
                    .setRevengedOpponentName(revengedOpponentName)
                    .setRevengedWinsAfter(revengedWinsAfter)
                    .setRevengedLossesAfter(revengedLossesAfter)
                    .build());
        }
        if (builds.isEmpty()) {
            forget(c, event.getBattleId());
        } else {
            MatchRankedFeaturedBuildList.Builder list = MatchRankedFeaturedBuildList.newBuilder();
            for (MatchRankedFeaturedBuildRow.Builder build : builds.values()) {
                list.addBuilds(build.setSeasonId(seasonId)
                        .setFeaturedBattleId(event.getBattleId())
                        .setFeaturedTeamSize(teamSize)
                        .setFeaturedTotalRounds(event.getTotalRounds())
                        .setUpdatedMs(nowMs));
            }
            db.save(c, MatchRankedUnsettledRow.newBuilder()
                    .setBattleId(event.getBattleId())
                    .setSeasonId(seasonId)
                    .setFeaturedBuilds(ByteString.copyFrom(NetworkProbes.bytes(list.build())))
                    .build());
        }
        long rankGen = season.getRankGeneration() != 0L ? season.getRankGeneration() : Integer.toUnsignedLong(seasonId);
        return new SeasonCommitResult(seasonId, rankGen, qualified);
    }

    public Optional<RankedBattleSettlementView> getBattleResult(long playerId, long battleId) throws SQLException {
        try (Connection c = dataSource.getConnection()) {
            Optional<MatchRankedBattleRow> row = battleId == 0L
                    ? readLatestBattleRow(c, playerId)
                    : readBattleRow(c, playerId, battleId);
            if (row.isEmpty()) {
                return Optional.empty();
            }
            return Optional.of(toBattleView(row.get()));
        }
    }

    public RankedSeasonInfo toSeasonInfo(MatchRankedSeasonRow row) {
        RankedRuleTable rule = tables.rule();
        RankedSeasonState state = RankedSeasonState.forNumber(row.getState());
        List<Integer> allowedSizes = tables.playModes().allowedTeamSizes(
                com.game.match.support.MatchModes.PVP_TEAM, rule.getBattleConfigId());
        if (allowedSizes.isEmpty()) {
            allowedSizes = List.of(1, 3);
        }
        return RankedSeasonInfo.newBuilder()
                .setSeasonId(row.getSeasonId())
                .setSeasonKey(row.getSeasonKey())
                .setRankGeneration(row.getRankGeneration())
                .setRuleVersion(row.getRuleVersion())
                .setState(state == null ? RankedSeasonState.RANKED_SEASON_STATE_UNSPECIFIED : state)
                .setStartMs(row.getStartMs())
                .setEndMs(row.getEndMs())
                .setBattleConfigId(rule.getBattleConfigId())
                .setWaitPromptSeconds(rule.getWaitPromptSeconds())
                .setSpreadTier1Seconds(rule.getSpreadTier1Seconds())
                .setSpreadTier1Points(rule.getSpreadTier1Points())
                .setSpreadTier2Seconds(rule.getSpreadTier2Seconds())
                .setSpreadTier2Points(rule.getSpreadTier2Points())
                .setSpreadTier3Points(rule.getSpreadTier3Points())
                .setChampionPlayerId(row.getChampionPlayerId())
                .setChampionName(row.getChampionName())
                .setChampionRatingCenti(row.getChampionRatingCenti())
                .setRankBoardSealed(row.getRolloverStage() >= RankedRollover.BOARD_SEALED)
                .addAllAllowedTeamSizes(allowedSizes)
                .setUsesOwnProgression(true)
                .addAllPrimaryTeamSizes(RankedTables.PRIMARY_TEAM_SIZES)
                .addAllSpecialTeamSizes(RankedTables.SPECIAL_TEAM_SIZES)
                .setTierQingfengCenti(rule.getTierQingfengCenti())
                .setTierYunzhangCenti(rule.getTierYunzhangCenti())
                .setTierTianshuCenti(rule.getTierTianshuCenti())
                .setTierWushuangCenti(rule.getTierWushuangCenti())
                .setMilestoneWinMatches(tables.winMilestoneMatches())
                .build();
    }

    public RankedPlayerSeasonSummary toProgressSummary(MatchRankedPlayerSeasonRow row, String seasonKey) {
        return RankedPlayerSeasonSummary.newBuilder()
                .setSeasonId(row.getSeasonId())
                .setSeasonKey(seasonKey)
                .setQualified(row.getQualified())
                .setRatingCenti(row.getRatingCenti())
                .setCurrentTier(tables.tierFor(row.getRatingCenti(), row.getQualified()))
                .setPeakRatingCenti(row.getPeakRatingCenti())
                .setPeakTier(tables.tierFor(row.getPeakRatingCenti(), row.getQualified()))
                .setValidMatches(row.getValidMatches())
                .setWins(row.getWins())
                .setLosses(row.getLosses())
                .setDraws(row.getDraws())
                .setQualifiedAtMs(row.getQualifiedAtMs())
                .setMilestoneBits(row.getMilestoneBits())
                .setFinalRank(row.getFinalRank())
                .setChampionAwarded(row.getChampionAwarded())
                .setCurrentWinStreak(row.getCurrentWinStreak())
                .setBestWinStreak(row.getBestWinStreak())
                .build();
    }

    public RankedPresetSelection toPresetSelection(MatchRankedPlayerPrefsRow prefs) {
        int ch = prefs.getCharacterPresetId() == 0 ? tables.rule().getDefaultCharacterPresetId() : prefs.getCharacterPresetId();
        int pet = prefs.getPetPresetId() == 0 ? tables.rule().getDefaultPetPresetId() : prefs.getPetPresetId();
        return RankedPresetSelection.newBuilder()
                .setCharacterPresetId(ch)
                .setPetPresetId(pet)
                .build();
    }

    public RankedCosmeticLoadout toCosmeticLoadout(MatchRankedPlayerPrefsRow prefs, List<MatchRankedRewardRow> owned) {
        String talisman = prefs.getEquippedTalismanCode();
        if (talisman.isEmpty() && !prefs.getHideTalisman()) {
            // 默认佩戴最新已解锁玉符
            for (MatchRankedRewardRow r : owned) {
                if (r.getKind() == RankedRewardKind.RANKED_REWARD_TALISMAN_VALUE) {
                    talisman = r.getItemCode();
                }
            }
        }
        return RankedCosmeticLoadout.newBuilder()
                .setEquippedTalismanCode(prefs.getHideTalisman() ? "" : talisman)
                .setEquippedAvatarPatternCode(prefs.getEquippedAvatarPatternCode())
                .setEquippedCardBgCode(prefs.getEquippedCardBgCode())
                .setEquippedTitleCode(prefs.getEquippedTitleCode())
                .setHideTalisman(prefs.getHideTalisman())
                .build();
    }

    public static RankedRewardEntitlement toEntitlement(MatchRankedRewardRow row) {
        RankedRewardKind kind = RankedRewardKind.forNumber(row.getKind());
        return RankedRewardEntitlement.newBuilder()
                .setSeasonId(row.getSeasonId())
                .setKind(kind == null ? RankedRewardKind.RANKED_REWARD_KIND_UNSPECIFIED : kind)
                .setTierValue(row.getTierValue())
                .setItemCode(row.getItemCode())
                .setGrantedAtMs(row.getGrantedAtMs())
                .build();
    }

    private MatchRankedSeasonRow ensureSeason(Connection c) throws SQLException {
        Optional<MatchRankedSeasonRow> latest = latestSeason(c);
        if (latest.isPresent()) {
            return latest.get();
        }
        MatchRankedSeasonRow first = newSeason(1, clockMs.getAsLong());
        try {
            db.insert(c, first);
        } catch (SQLException dup) {
            return readSeasonById(c, 1).orElseThrow(() -> dup);
        }
        return first;
    }

    private Optional<MatchRankedSeasonRow> latestSeason(Connection c) throws SQLException {
        return db.findOne(c, MatchRankedSeasonRow.class, "1=1 ORDER BY season_id DESC LIMIT 1");
    }

    /** 新开的一季。榜的代次跟着赛季号走：每季一张新榜。 */
    MatchRankedSeasonRow newSeason(int seasonId, long startMs) {
        RankedRuleTable rule = tables.rule();
        return MatchRankedSeasonRow.newBuilder()
                .setSeasonId(seasonId)
                .setSeasonKey("s" + seasonId)
                .setRankGeneration(seasonId)
                .setRuleVersion(rule.getRuleVersion())
                .setState(RankedSeasonState.RANKED_SEASON_STATE_ACTIVE_VALUE)
                .setStartMs(startMs)
                .setEndMs(startMs + Integer.toUnsignedLong(rule.getSeasonDurationDays()) * MILLIS_PER_DAY)
                .build();
    }

    /**
     * 锁住最新的赛季行，还没开过赛季回 false。写问道名局汇总表靠它排队：后台合并每一批先锁它，删角收尾清名字之前也先锁它。
     * 成局、入账和玩家的查询只普通读这一行，不会被挡住。
     */
    public static boolean lockLatestSeason(Connection c) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT season_id FROM match_ranked_season ORDER BY season_id DESC LIMIT 1 FOR UPDATE");
             ResultSet rs = ps.executeQuery()) {
            return rs.next();
        }
    }

    /** 跨季沿用 match_rating(PVP_TEAM) 的权威评分；还没有行的是 1500 分。 */
    private static long readCarryOverRating(Connection c, long playerId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT rating_centi FROM match_rating WHERE player_id=? AND match_mode=?")) {
            ps.setObject(1, PbMysql.uint64(playerId));
            ps.setInt(2, com.game.match.support.MatchModes.PVP_TEAM);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : RankedTables.INITIAL_RATING_CENTI;
            }
        }
    }

    /** 按 season_id 查询排位赛季元数据（供排位榜 outbox 后台投递解析 seasonKey 与代次）。 */
    public Optional<MatchRankedSeasonRow> findSeason(int seasonId) throws SQLException {
        if (seasonId <= 0) {
            return Optional.empty();
        }
        try (Connection c = dataSource.getConnection()) {
            return readSeasonById(c, seasonId);
        }
    }

    private Optional<MatchRankedSeasonRow> readSeasonById(Connection c, int seasonId) throws SQLException {
        return db.findOneByPk(c, MatchRankedSeasonRow.newBuilder().setSeasonId(seasonId).build());
    }

    private List<MatchRankedSeasonRow> readPastSeasons(Connection c, int currentSeasonId) throws SQLException {
        return db.findAll(c, MatchRankedSeasonRow.class, "season_id<? ORDER BY season_id DESC", currentSeasonId);
    }

    private Optional<MatchRankedPlayerPrefsRow> readPrefs(Connection c, long playerId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT player_id,character_preset_id,pet_preset_id,rule_version,equipped_talisman_code,equipped_avatar_pattern_code,equipped_card_bg_code,equipped_title_code,hide_talisman,updated_ms "
                        + "FROM match_ranked_player_prefs WHERE player_id=?")) {
            ps.setObject(1, PbMysql.uint64(playerId));
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.of(MatchRankedPlayerPrefsRow.newBuilder()
                        .setPlayerId(Long.parseUnsignedLong(rs.getString(1)))
                        .setCharacterPresetId(rs.getInt(2))
                        .setPetPresetId(rs.getInt(3))
                        .setRuleVersion(rs.getInt(4))
                        .setEquippedTalismanCode(rs.getString(5))
                        .setEquippedAvatarPatternCode(rs.getString(6))
                        .setEquippedCardBgCode(rs.getString(7))
                        .setEquippedTitleCode(rs.getString(8))
                        .setHideTalisman(rs.getBoolean(9))
                        .setUpdatedMs(Long.parseUnsignedLong(rs.getString(10)))
                        .build());
            }
        }
    }

    private void upsertPrefs(Connection c, MatchRankedPlayerPrefsRow row) throws SQLException {
        try (PreparedStatement ins = c.prepareStatement(
                "INSERT INTO match_ranked_player_prefs(player_id,character_preset_id,pet_preset_id,rule_version,equipped_talisman_code,equipped_avatar_pattern_code,equipped_card_bg_code,equipped_title_code,hide_talisman,updated_ms) "
                        + "VALUES(?,?,?,?,?,?,?,?,?,?) "
                        + "ON DUPLICATE KEY UPDATE character_preset_id=VALUES(character_preset_id),pet_preset_id=VALUES(pet_preset_id),"
                        + "rule_version=VALUES(rule_version),equipped_talisman_code=VALUES(equipped_talisman_code),"
                        + "equipped_avatar_pattern_code=VALUES(equipped_avatar_pattern_code),equipped_card_bg_code=VALUES(equipped_card_bg_code),"
                        + "equipped_title_code=VALUES(equipped_title_code),hide_talisman=VALUES(hide_talisman),updated_ms=VALUES(updated_ms)")) {
            ins.setObject(1, PbMysql.uint64(row.getPlayerId()));
            ins.setInt(2, row.getCharacterPresetId());
            ins.setInt(3, row.getPetPresetId());
            ins.setInt(4, row.getRuleVersion());
            ins.setString(5, row.getEquippedTalismanCode());
            ins.setString(6, row.getEquippedAvatarPatternCode());
            ins.setString(7, row.getEquippedCardBgCode());
            ins.setString(8, row.getEquippedTitleCode());
            ins.setBoolean(9, row.getHideTalisman());
            ins.setObject(10, PbMysql.uint64(row.getUpdatedMs()));
            ins.executeUpdate();
        }
    }

    private Optional<MatchRankedPlayerSeasonRow> readPlayerSeasonForUpdate(Connection c, int seasonId, long playerId) throws SQLException {
        return db.findOneByPkForUpdate(c, MatchRankedPlayerSeasonRow.newBuilder().setSeasonId(seasonId).setPlayerId(playerId).build());
    }

    private Optional<MatchRankedPlayerSeasonRow> readPlayerSeason(Connection c, int seasonId, long playerId) throws SQLException {
        return db.findOneByPk(c, MatchRankedPlayerSeasonRow.newBuilder().setSeasonId(seasonId).setPlayerId(playerId).build());
    }

    private List<MatchRankedPlayerSeasonRow> readPlayerHistory(Connection c, long playerId, int currentSeasonId) throws SQLException {
        return db.findAll(c, MatchRankedPlayerSeasonRow.class, "player_id=? AND season_id<? ORDER BY season_id DESC",
                PbMysql.uint64(playerId), currentSeasonId);
    }

    private List<MatchRankedRewardRow> readRewards(Connection c, long playerId) throws SQLException {
        List<MatchRankedRewardRow> out = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT player_id,season_id,kind,tier_value,item_code,granted_at_ms FROM match_ranked_reward WHERE player_id=? ORDER BY season_id,kind,tier_value")) {
            ps.setObject(1, PbMysql.uint64(playerId));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(MatchRankedRewardRow.newBuilder()
                            .setPlayerId(Long.parseUnsignedLong(rs.getString(1)))
                            .setSeasonId(rs.getInt(2))
                            .setKind(rs.getInt(3))
                            .setTierValue(rs.getInt(4))
                            .setItemCode(rs.getString(5))
                            .setGrantedAtMs(Long.parseUnsignedLong(rs.getString(6)))
                            .build());
                }
            }
        }
        return out;
    }

    private RankedRewardEntitlement grantReward(Connection c, long playerId, int seasonId, RankedRewardKind kind,
                                                int tierValue, String itemCode, long nowMs) throws SQLException {
        try (PreparedStatement check = c.prepareStatement(
                "SELECT item_code,granted_at_ms FROM match_ranked_reward WHERE player_id=? AND season_id=? AND kind=? AND tier_value=?")) {
            check.setObject(1, PbMysql.uint64(playerId));
            check.setInt(2, seasonId);
            check.setInt(3, kind.getNumber());
            check.setInt(4, tierValue);
            try (ResultSet rs = check.executeQuery()) {
                if (rs.next()) {
                    return RankedRewardEntitlement.newBuilder()
                            .setSeasonId(seasonId)
                            .setKind(kind)
                            .setTierValue(tierValue)
                            .setItemCode(rs.getString(1))
                            .setGrantedAtMs(Long.parseUnsignedLong(rs.getString(2)))
                            .build();
                }
            }
        }
        try (PreparedStatement ins = c.prepareStatement(
                "INSERT INTO match_ranked_reward(player_id,season_id,kind,tier_value,item_code,granted_at_ms) VALUES(?,?,?,?,?,?)")) {
            ins.setObject(1, PbMysql.uint64(playerId));
            ins.setInt(2, seasonId);
            ins.setInt(3, kind.getNumber());
            ins.setInt(4, tierValue);
            ins.setString(5, itemCode);
            ins.setObject(6, PbMysql.uint64(nowMs));
            ins.executeUpdate();
        }
        return RankedRewardEntitlement.newBuilder()
                .setSeasonId(seasonId)
                .setKind(kind)
                .setTierValue(tierValue)
                .setItemCode(itemCode)
                .setGrantedAtMs(nowMs)
                .build();
    }

    private Optional<MatchRankedBattleRow> readBattleRow(Connection c, long playerId, long battleId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT player_id,battle_id,season_id,team_size,status,outcome,player_team_index,total_rounds,participated,fled,"
                        + "rating_before_centi,rating_after_centi,rating_delta_centi,tier_before,tier_after,newly_qualified,"
                        + "season_valid_matches_after,newly_unlocked_rewards_proto,settled_at_ms,character_preset_id,pet_preset_id,"
                        + "win_streak_after,ended_opponent_streak,revenged_rival,revenged_opponent_name,revenged_wins_after,revenged_losses_after "
                        + "FROM match_ranked_battle WHERE player_id=? AND battle_id=?")) {
            ps.setObject(1, PbMysql.uint64(playerId));
            ps.setObject(2, PbMysql.uint64(battleId));
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(scanBattleRow(rs)) : Optional.empty();
            }
        }
    }

    private Optional<MatchRankedBattleRow> readLatestBattleRow(Connection c, long playerId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT player_id,battle_id,season_id,team_size,status,outcome,player_team_index,total_rounds,participated,fled,"
                        + "rating_before_centi,rating_after_centi,rating_delta_centi,tier_before,tier_after,newly_qualified,"
                        + "season_valid_matches_after,newly_unlocked_rewards_proto,settled_at_ms,character_preset_id,pet_preset_id,"
                        + "win_streak_after,ended_opponent_streak,revenged_rival,revenged_opponent_name,revenged_wins_after,revenged_losses_after "
                        + "FROM match_ranked_battle WHERE player_id=? ORDER BY settled_at_ms DESC,battle_id DESC LIMIT 1")) {
            ps.setObject(1, PbMysql.uint64(playerId));
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(scanBattleRow(rs)) : Optional.empty();
            }
        }
    }

    /** 写一行本人战果，顺手删掉他自己留够 30 天的；刚写的这一行总在，所以最近一局一直查得到。 */
    private void insertBattleRow(Connection c, MatchRankedBattleRow row) throws SQLException {
        db.insert(c, row);
        try (PreparedStatement ps = c.prepareStatement("DELETE FROM match_ranked_battle WHERE player_id=? AND settled_at_ms<? LIMIT 20")) {
            ps.setObject(1, PbMysql.uint64(row.getPlayerId()));
            ps.setLong(2, Math.max(0L, row.getSettledAtMs() - BATTLE_RETENTION_MS));
            ps.executeUpdate();
        }
    }

    private static MatchRankedBattleRow scanBattleRow(ResultSet rs) throws SQLException {
        byte[] blob = rs.getBytes(18);
        String revName = rs.getString(25);
        return MatchRankedBattleRow.newBuilder()
                .setPlayerId(Long.parseUnsignedLong(rs.getString(1)))
                .setBattleId(Long.parseUnsignedLong(rs.getString(2)))
                .setSeasonId(rs.getInt(3))
                .setTeamSize(rs.getInt(4))
                .setStatus(rs.getInt(5))
                .setOutcome(rs.getInt(6))
                .setPlayerTeamIndex(rs.getInt(7))
                .setTotalRounds(rs.getInt(8))
                .setParticipated(rs.getBoolean(9))
                .setFled(rs.getBoolean(10))
                .setRatingBeforeCenti(rs.getLong(11))
                .setRatingAfterCenti(rs.getLong(12))
                .setRatingDeltaCenti(rs.getLong(13))
                .setTierBefore(rs.getInt(14))
                .setTierAfter(rs.getInt(15))
                .setNewlyQualified(rs.getBoolean(16))
                .setSeasonValidMatchesAfter(rs.getInt(17))
                .setNewlyUnlockedRewardsProto(blob == null ? ByteString.EMPTY : ByteString.copyFrom(blob))
                .setSettledAtMs(Long.parseUnsignedLong(rs.getString(19)))
                .setCharacterPresetId(rs.getInt(20))
                .setPetPresetId(rs.getInt(21))
                .setWinStreakAfter(rs.getInt(22))
                .setEndedOpponentStreak(rs.getInt(23))
                .setRevengedRival(rs.getBoolean(24))
                .setRevengedOpponentName(revName == null ? "" : revName)
                .setRevengedWinsAfter(rs.getInt(26))
                .setRevengedLossesAfter(rs.getInt(27))
                .build();
    }

    private static RankedBattleSettlementView toBattleView(MatchRankedBattleRow row) throws SQLException {
        RankedMatchRatingStatus st = RankedMatchRatingStatus.forNumber(row.getStatus());
        eBattleOutcome outcome = eBattleOutcome.forNumber(row.getOutcome());
        RankedTier tb = RankedTier.forNumber(row.getTierBefore());
        RankedTier ta = RankedTier.forNumber(row.getTierAfter());
        RankedBattleSettlementView.Builder b = RankedBattleSettlementView.newBuilder()
                .setBattleId(row.getBattleId())
                .setSeasonId(row.getSeasonId())
                .setTeamSize(row.getTeamSize())
                .setStatus(st == null ? RankedMatchRatingStatus.RANKED_MATCH_RATING_UNSPECIFIED : st)
                .setOutcome(outcome == null ? eBattleOutcome.BATTLE_OUTCOME_ONGOING : outcome)
                .setPlayerTeamIndex(row.getPlayerTeamIndex())
                .setTotalRounds(row.getTotalRounds())
                .setParticipated(row.getParticipated())
                .setFled(row.getFled())
                .setRatingBeforeCenti(row.getRatingBeforeCenti())
                .setRatingAfterCenti(row.getRatingAfterCenti())
                .setRatingDeltaCenti(row.getRatingDeltaCenti())
                .setTierBefore(tb == null ? RankedTier.RANKED_TIER_UNSPECIFIED : tb)
                .setTierAfter(ta == null ? RankedTier.RANKED_TIER_UNSPECIFIED : ta)
                .setNewlyQualified(row.getNewlyQualified())
                .setSeasonValidMatchesAfter(row.getSeasonValidMatchesAfter())
                .setSettledAtMs(row.getSettledAtMs())
                .setCharacterPresetId(row.getCharacterPresetId())
                .setPetPresetId(row.getPetPresetId())
                .setWinStreakAfter(row.getWinStreakAfter())
                .setEndedOpponentStreak(row.getEndedOpponentStreak())
                .setRevengedRival(row.getRevengedRival())
                .setRevengedOpponentName(row.getRevengedOpponentName())
                .setRevengedWinsAfter(row.getRevengedWinsAfter())
                .setRevengedLossesAfter(row.getRevengedLossesAfter());
        if (!row.getNewlyUnlockedRewardsProto().isEmpty()) {
            try {
                RankedBattleSettlementView holder = RankedBattleSettlementView.parseFrom(row.getNewlyUnlockedRewardsProto());
                b.addAllNewlyUnlockedRewards(holder.getNewlyUnlockedRewardsList());
            } catch (InvalidProtocolBufferException e) {
                throw new SQLException("corrupt ranked battle rewards blob", e);
            }
        }
        return b.build();
    }

    private MatchRankedPlayerPrefsRow defaultPrefs(long playerId) {
        return MatchRankedPlayerPrefsRow.newBuilder()
                .setPlayerId(playerId)
                .setCharacterPresetId(tables.rule().getDefaultCharacterPresetId())
                .setPetPresetId(tables.rule().getDefaultPetPresetId())
                .setRuleVersion(tables.ruleVersion())
                .build();
    }

    private static MatchRankedPlayerSeasonRow defaultProgress(int seasonId, long playerId, long ratingCenti) {
        return MatchRankedPlayerSeasonRow.newBuilder()
                .setSeasonId(seasonId)
                .setPlayerId(playerId)
                .setRatingCenti(ratingCenti)
                .setPeakRatingCenti(0L)
                .build();
    }

    private static boolean ownsTitleCode(List<MatchRankedRewardRow> owned, String code) {
        return ownsCode(owned, RankedRewardKind.RANKED_REWARD_TIER_TITLE, code)
                || ownsCode(owned, RankedRewardKind.RANKED_REWARD_WIN_MILESTONE, code);
    }

    private static boolean ownsCode(List<MatchRankedRewardRow> owned, RankedRewardKind kind, String code) {
        if (code == null || code.isEmpty()) {
            return true;
        }
        for (MatchRankedRewardRow r : owned) {
            if (r.getKind() == kind.getNumber() && code.equals(r.getItemCode())) {
                return true;
            }
        }
        return false;
    }

    // ---- 论剑 V6：宿敌恩怨账本与问道名局热门流派（对齐 Go ranked.go） ----

    /** 允许全服玩家观摩「问道名局」高段热门流派代表战报（查 featured_battle_id 索引）。 */
    public boolean isFeaturedRankedReplayAllowed(long battleId) throws SQLException {
        if (battleId == 0L) {
            return false;
        }
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT 1 FROM match_ranked_featured_build WHERE featured_battle_id=? LIMIT 1")) {
            ps.setObject(1, PbMysql.uint64(battleId));
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static boolean isRivalryRevengeTarget(MatchRankedRivalryRow row) {
        if (row == null || (row.getWins() + row.getLosses()) == 0) {
            return false;
        }
        return row.getLastOutcome() == 2 || Integer.compareUnsigned(row.getLosses(), row.getWins()) > 0;
    }

    /** 他与一名对手的账本在这一局之后的样子；{@code opponentName} 为空就是不留名字。 */
    private static MatchRankedRivalryRow nextRivalryRow(int seasonId, long playerId, long opponentId,
                                                        String opponentName, MatchRankedRivalryRow prior,
                                                        boolean isDraw, boolean playerWon,
                                                        long battleId, long nowMs) {
        int wins = prior != null ? prior.getWins() : 0;
        int losses = prior != null ? prior.getLosses() : 0;
        int draws = prior != null ? prior.getDraws() : 0;
        int lastOutcome;
        if (isDraw) {
            draws++;
            lastOutcome = 3;
        } else if (playerWon) {
            wins++;
            lastOutcome = 1;
        } else {
            losses++;
            lastOutcome = 2;
        }
        return MatchRankedRivalryRow.newBuilder()
                .setSeasonId(seasonId)
                .setPlayerId(playerId)
                .setOpponentId(opponentId)
                .setOpponentName(opponentName)
                .setWins(wins)
                .setLosses(losses)
                .setDraws(draws)
                .setLastOutcome(lastOutcome)
                .setLastBattleId(battleId)
                .setUpdatedMs(nowMs)
                .setDecidedBattles(wins + losses)
                .build();
    }

    private Optional<MatchRankedRivalryRow> readRivalryRowForUpdate(Connection c, int seasonId, long playerId, long opponentId) throws SQLException {
        return db.findOneByPkForUpdate(c, rivalryKey(seasonId, playerId, opponentId));
    }

    private Optional<MatchRankedRivalryRow> readRivalryRow(Connection c, int seasonId, long playerId, long opponentId) throws SQLException {
        return db.findOneByPk(c, rivalryKey(seasonId, playerId, opponentId));
    }

    private static MatchRankedRivalryRow rivalryKey(int seasonId, long playerId, long opponentId) {
        return MatchRankedRivalryRow.newBuilder().setSeasonId(seasonId).setPlayerId(playerId).setOpponentId(opponentId).build();
    }

    private List<RankedRivalryEncounter> loadRivalryEncountersForRoster(Connection c, int seasonId,
                                                                        List<Long> sideA, List<Long> sideB) throws SQLException {
        List<RankedRivalryEncounter> out = new ArrayList<>();
        for (long a : sideA) {
            for (long b : sideB) {
                appendRivalryEncounter(c, seasonId, a, b, out);
                appendRivalryEncounter(c, seasonId, b, a, out);
            }
        }
        out.sort((a, b) -> {
            int cmp = Long.compareUnsigned(a.getPlayerId(), b.getPlayerId());
            return cmp != 0 ? cmp : Long.compareUnsigned(a.getOpponentId(), b.getOpponentId());
        });
        return out;
    }

    private void appendRivalryEncounter(Connection c, int seasonId, long playerId, long opponentId,
                                        List<RankedRivalryEncounter> out) throws SQLException {
        Optional<MatchRankedRivalryRow> row = readRivalryRow(c, seasonId, playerId, opponentId);
        if (row.isEmpty()) {
            return;
        }
        MatchRankedRivalryRow r = row.get();
        if (r.getWins() + r.getLosses() == 0) {
            return;
        }
        out.add(RankedRivalryEncounter.newBuilder()
                .setPlayerId(r.getPlayerId())
                .setOpponentId(r.getOpponentId())
                .setOpponentName(r.getOpponentName())
                .setWins(r.getWins())
                .setLosses(r.getLosses())
                .setRevengeTarget(isRivalryRevengeTarget(r))
                .build());
    }

    private List<RankedRivalrySummary> readTopRivals(Connection c, int seasonId, long playerId, int limit) throws SQLException {
        List<RankedRivalrySummary> out = new ArrayList<>();
        for (MatchRankedRivalryRow r : db.findAll(c, MatchRankedRivalryRow.class,
                "season_id=? AND player_id=? ORDER BY decided_battles DESC,updated_ms DESC LIMIT ?", seasonId, PbMysql.uint64(playerId), limit)) {
            out.add(RankedRivalrySummary.newBuilder()
                    .setOpponentId(r.getOpponentId())
                    .setOpponentName(r.getOpponentName())
                    .setWins(r.getWins())
                    .setLosses(r.getLosses())
                    .setDraws(r.getDraws())
                    .setLastOutcome(r.getLastOutcome())
                    .setLastBattleId(r.getLastBattleId())
                    .setUpdatedMs(r.getUpdatedMs())
                    .build());
        }
        return out;
    }

    private record CanonicalBuild(String buildKey, String skillCsv, List<Integer> skills) {}

    private static CanonicalBuild canonicalBuild(int sealId, int petTableId, List<Integer> rawSkills) {
        java.util.TreeSet<Integer> sorted = new java.util.TreeSet<>();
        if (rawSkills != null) {
            for (int sid : rawSkills) {
                if (sid > 0) {
                    sorted.add(sid);
                }
            }
        }
        List<Integer> norm = new ArrayList<>(4);
        for (int sid : sorted) {
            norm.add(sid);
            if (norm.size() >= 4) {
                break;
            }
        }
        if (sealId == 0 && petTableId == 0 && norm.isEmpty()) {
            return new CanonicalBuild("", "", List.of());
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < norm.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(Integer.toUnsignedString(norm.get(i)));
        }
        String csv = sb.toString();
        String key = Integer.toUnsignedString(sealId) + ":" + Integer.toUnsignedString(petTableId) + ":" + csv;
        return new CanonicalBuild(key, csv, norm);
    }

    private static List<Integer> parseSkillCsv(String csv) {
        if (csv == null || csv.isBlank()) {
            return List.of();
        }
        List<Integer> out = new ArrayList<>(4);
        for (String token : csv.split(",")) {
            String trimmed = token.trim();
            if (trimmed.isEmpty()) continue;
            try {
                int v = Integer.parseUnsignedInt(trimmed);
                if (v > 0) out.add(v);
            } catch (NumberFormatException ignored) {
            }
        }
        return out;
    }

    /** 把一名玩家这一局用的流派记进本局的增量：每个流派一条，代表玩家取本局最高分的赢家，同分取玩家号小的。 */
    private static void collectFeaturedBuild(Map<String, MatchRankedFeaturedBuildRow.Builder> builds, long highTierMin,
                                             long playerId, BattleSettlementData st, long afterRating, boolean playerWon) {
        CanonicalBuild cb = canonicalBuild(st.getFinalSeasonSealId(), st.getStarterPetTableId(), st.getCoreSkillIdsList());
        if (cb.buildKey().isEmpty()) {
            return;
        }
        MatchRankedFeaturedBuildRow.Builder build = builds.computeIfAbsent(cb.buildKey(), key -> MatchRankedFeaturedBuildRow.newBuilder()
                .setBuildKey(key)
                .setSeasonSealId(st.getFinalSeasonSealId())
                .setStarterPetTableId(st.getStarterPetTableId())
                .setCoreSkillIds(cb.skillCsv()));
        build.setAppearances(build.getAppearances() + 1);
        if (!playerWon) {
            return;
        }
        build.setWins(build.getWins() + 1);
        if (afterRating >= highTierMin) {
            build.setHighTierWins(build.getHighTierWins() + 1);
        }
        if (build.getFeaturedPlayerId() == 0L || afterRating > build.getFeaturedRatingCenti()
                || (afterRating == build.getFeaturedRatingCenti() && Long.compareUnsigned(playerId, build.getFeaturedPlayerId()) < 0)) {
            build.setFeaturedPlayerId(playerId)
                    .setFeaturedPlayerName(st.getPlayerDisplayName())
                    .setFeaturedRatingCenti(afterRating);
        }
    }

    private List<RankedFeaturedBuildView> readTopFeaturedBuildsCached(Connection c, int seasonId, int limit) throws SQLException {
        long now = clockMs.getAsLong();
        FeaturedCacheKey key = new FeaturedCacheKey(seasonId, limit);
        FeaturedCacheEntry cached = featuredCache.get(key);
        if (cached != null && now >= cached.loadedAtMs() && (now - cached.loadedAtMs()) < FEATURED_CACHE_TTL_MS) {
            return cached.builds();
        }
        List<RankedFeaturedBuildView> fresh = List.copyOf(readTopFeaturedBuilds(c, seasonId, limit));
        featuredCache.put(key, new FeaturedCacheEntry(now, fresh));
        return fresh;
    }

    /**
     * 论剑 V7「不服再战」权威防伪校验（对齐 Go {@code ValidateRankedRematchSource}）：
     * 1. {@code sourceBattleId} 必须是双方刚刚结算的正式自养 1V1 论剑排位对局（{@code season_id > 0}、{@code team_size == 1}、
     *    非作废、两人分属敌对阵营）；
     * 2. 距终局落账时间不超过 {@code maxAgeMs}（默认 10 分钟），防止伪造任意 battle_id 骚扰陌生人或重放陈年旧局。
     */
    public boolean validateRankedRematchSource(long sourceBattleId, long challengerId, long targetId, long maxAgeMs)
            throws SQLException {
        if (sourceBattleId == 0L || challengerId == 0L || targetId == 0L || challengerId == targetId) {
            return false;
        }
        try (Connection c = dataSource.getConnection()) {
            Optional<MatchRankedBattleRow> rowA = readBattleRow(c, challengerId, sourceBattleId);
            Optional<MatchRankedBattleRow> rowB = readBattleRow(c, targetId, sourceBattleId);
            if (rowA.isEmpty() || rowB.isEmpty()) {
                return false;
            }
            MatchRankedBattleRow a = rowA.get();
            MatchRankedBattleRow b = rowB.get();
            if (a.getSeasonId() == 0 || a.getSeasonId() != b.getSeasonId()
                    || a.getTeamSize() != 1 || b.getTeamSize() != 1
                    || a.getStatus() != RankedMatchRatingStatus.RANKED_MATCH_RATING_CONFIRMED_VALUE
                    || b.getStatus() != RankedMatchRatingStatus.RANKED_MATCH_RATING_CONFIRMED_VALUE
                    || a.getPlayerTeamIndex() == b.getPlayerTeamIndex()) {
                return false;
            }
            if (maxAgeMs > 0L) {
                long now = clockMs.getAsLong();
                long settled = a.getSettledAtMs();
                if (Long.compareUnsigned(now, settled) > 0
                        && Long.compareUnsigned(now - settled, maxAgeMs) > 0) {
                    return false;
                }
            }
            return true;
        }
    }

    /**
     * 删角收尾：清一批他的宿敌账本，清过就回 true。宿敌关系是对称的，有（赛季, 他, 对手）就有（赛季, 对手, 他）：先读出他的一批，
     * 清掉对手那一行上他的名字（对手自己的胜负不动），再删他自己的这一批。两步同一个事务，「他自己的行还在」就等于「对手那一行还没清」。
     * 按他的赛季行找打过哪几季，要排在删赛季行之前；赛季只增不删，全部赛季放进一条语句，不逐季各发一条。
     */
    public static boolean purgeRivalry(Connection c, long playerId) throws SQLException {
        List<Integer> seasons = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT season_id FROM match_ranked_player_season WHERE player_id=? UNION SELECT season_id FROM match_ranked_season")) {
            ps.setObject(1, PbMysql.uint64(playerId));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    seasons.add(rs.getInt(1));
                }
            }
        }
        if (seasons.isEmpty()) {
            return false;
        }
        List<long[]> rivals = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT season_id,opponent_id FROM match_ranked_rivalry WHERE player_id=? AND season_id IN("
                        + String.join(",", Collections.nCopies(seasons.size(), "?")) + ") ORDER BY season_id,opponent_id LIMIT ?")) {
            int i = 1;
            ps.setObject(i++, PbMysql.uint64(playerId));
            for (int seasonId : seasons) {
                ps.setInt(i++, seasonId);
            }
            ps.setInt(i, PurgeBatch.ROWS);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    rivals.add(new long[]{rs.getInt(1), Long.parseUnsignedLong(rs.getString(2))});
                }
            }
        }
        if (rivals.isEmpty()) {
            return false;
        }
        String keys = "(season_id,player_id,opponent_id) IN(" + String.join(",", Collections.nCopies(rivals.size(), "(?,?,?)")) + ")";
        try (PreparedStatement mirrors = c.prepareStatement("UPDATE match_ranked_rivalry SET opponent_name='' WHERE " + keys);
             PreparedStatement own = c.prepareStatement("DELETE FROM match_ranked_rivalry WHERE " + keys)) {
            int i = 1;
            for (long[] rival : rivals) {
                mirrors.setInt(i, (int) rival[0]);
                mirrors.setObject(i + 1, PbMysql.uint64(rival[1]));
                mirrors.setObject(i + 2, PbMysql.uint64(playerId));
                own.setInt(i, (int) rival[0]);
                own.setObject(i + 1, PbMysql.uint64(playerId));
                own.setObject(i + 2, PbMysql.uint64(rival[1]));
                i += 3;
            }
            mirrors.executeUpdate();
            own.executeUpdate();
        }
        return true;
    }

    private List<RankedFeaturedBuildView> readTopFeaturedBuilds(Connection c, int seasonId, int limit) throws SQLException {
        List<RankedFeaturedBuildView> out = new ArrayList<>();
        for (MatchRankedFeaturedBuildRow r : db.findAll(c, MatchRankedFeaturedBuildRow.class,
                "season_id=? AND wins>0 ORDER BY high_tier_wins DESC,wins DESC,featured_rating_centi DESC,updated_ms DESC LIMIT ?", seasonId, limit)) {
            out.add(RankedFeaturedBuildView.newBuilder()
                    .setBuildKey(r.getBuildKey())
                    .setSeasonSealId(r.getSeasonSealId())
                    .setStarterPetTableId(r.getStarterPetTableId())
                    .addAllCoreSkillIds(parseSkillCsv(r.getCoreSkillIds()))
                    .setAppearances(r.getAppearances())
                    .setWins(r.getWins())
                    .setHighTierWins(r.getHighTierWins())
                    .setFeaturedBattleId(r.getFeaturedBattleId())
                    .setFeaturedPlayerId(r.getFeaturedPlayerId())
                    .setFeaturedPlayerName(r.getFeaturedPlayerName())
                    .setFeaturedRatingCenti(r.getFeaturedRatingCenti())
                    .setFeaturedTeamSize(r.getFeaturedTeamSize())
                    .setFeaturedTotalRounds(r.getFeaturedTotalRounds())
                    .setUpdatedMs(r.getUpdatedMs())
                    .build());
        }
        return out;
    }
}
