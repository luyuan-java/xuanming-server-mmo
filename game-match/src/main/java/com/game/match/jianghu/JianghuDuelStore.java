package com.game.match.jianghu;

import com.game.proto.JianghuDuelBattleContext;
import com.game.proto.contracts.kafka.BattleResultEvent;
import com.game.proto.eBattleOutcome;
import com.game.proto.match.JianghuDuelInviteState;
import com.game.proto.match.JianghuDuelInviteView;
import com.game.proto.match.JianghuDuelMemberView;
import com.game.proto.match.JianghuGrudgeBattleLogEntry;
import com.game.proto.match.JianghuGrudgeEntry;
import com.game.proto.match.JianghuWritTier;
import com.google.protobuf.CodedOutputStream;
import com.google.protobuf.InvalidProtocolBufferException;
import java.io.IOException;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 江湖恩怨与天墉生死状权威存储接口（对齐 Go {@code go/match/internal/authority/jianghu_{duel,grudge}.go}）：
 * 生产由 {@link JdbcJianghuDuelStore} 落 MySQL/TiDB，纯内存实现仅用于无库单测。
 */
public interface JianghuDuelStore {

    /** 可变战书行载体（只在事务内或复制后修改）。 */
    final class InviteRecord {
        public long duelInviteId;
        public JianghuWritTier writTier = JianghuWritTier.JIANGHU_WRIT_TIER_UNSPECIFIED;
        public int teamSize;
        public JianghuDuelInviteState state = JianghuDuelInviteState.JIANGHU_DUEL_INVITE_STATE_UNSPECIFIED;
        public long challengerCaptainId;
        public long targetCaptainId;
        public String challengerAccount = "";
        public long challengerRevision;
        public String targetAccount = "";
        public long targetRevision;
        public int zoneId;
        public long sideAGuildId;
        public String sideAGuildName = "";
        public long sideBGuildId;
        public String sideBGuildName = "";
        public final List<JianghuDuelMemberView.Builder> challengers = new ArrayList<>();
        public final List<JianghuDuelMemberView.Builder> targets = new ArrayList<>();
        public long createdAtMs;
        public long expiresAtMs;
        public long confirmDeadlineMs;
        public long battleId;

        public InviteRecord copy() {
            InviteRecord out = new InviteRecord();
            out.duelInviteId = this.duelInviteId;
            out.writTier = this.writTier;
            out.teamSize = this.teamSize;
            out.state = this.state;
            out.challengerCaptainId = this.challengerCaptainId;
            out.targetCaptainId = this.targetCaptainId;
            out.challengerAccount = this.challengerAccount;
            out.challengerRevision = this.challengerRevision;
            out.targetAccount = this.targetAccount;
            out.targetRevision = this.targetRevision;
            out.zoneId = this.zoneId;
            out.sideAGuildId = this.sideAGuildId;
            out.sideAGuildName = this.sideAGuildName;
            out.sideBGuildId = this.sideBGuildId;
            out.sideBGuildName = this.sideBGuildName;
            for (JianghuDuelMemberView.Builder m : this.challengers) {
                out.challengers.add(m.build().toBuilder());
            }
            for (JianghuDuelMemberView.Builder m : this.targets) {
                out.targets.add(m.build().toBuilder());
            }
            out.createdAtMs = this.createdAtMs;
            out.expiresAtMs = this.expiresAtMs;
            out.confirmDeadlineMs = this.confirmDeadlineMs;
            out.battleId = this.battleId;
            return out;
        }

        public JianghuDuelInviteView toView(long nowMs) {
            JianghuDuelInviteView.Builder b = JianghuDuelInviteView.newBuilder()
                    .setDuelInviteId(duelInviteId)
                    .setWritTier(writTier)
                    .setTeamSize(teamSize)
                    .setState(state)
                    .setChallengerCaptainId(challengerCaptainId)
                    .setChallengerCaptainName(captainName(challengers, challengerCaptainId))
                    .setTargetCaptainId(targetCaptainId)
                    .setTargetCaptainName(captainName(targets, targetCaptainId))
                    .setSideAGuildId(sideAGuildId)
                    .setSideAGuildName(sideAGuildName == null ? "" : sideAGuildName)
                    .setSideBGuildId(sideBGuildId)
                    .setSideBGuildName(sideBGuildName == null ? "" : sideBGuildName)
                    .setCreatedAtMs(createdAtMs)
                    .setExpiresAtMs(expiresAtMs)
                    .setConfirmDeadlineMs(confirmDeadlineMs)
                    .setBattleId(battleId)
                    .setServerTimeMs(nowMs);
            for (JianghuDuelMemberView.Builder m : challengers) {
                b.addChallengerMembers(m.build());
            }
            for (JianghuDuelMemberView.Builder m : targets) {
                b.addTargetMembers(m.build());
            }
            return b.build();
        }

        public byte[] encodeMembersPayload() {
            JianghuDuelInviteView.Builder carrier = JianghuDuelInviteView.newBuilder();
            for (JianghuDuelMemberView.Builder m : challengers) {
                carrier.addChallengerMembers(m.build());
            }
            for (JianghuDuelMemberView.Builder m : targets) {
                carrier.addTargetMembers(m.build());
            }
            JianghuDuelInviteView msg = carrier.build();
            byte[] out = new byte[msg.getSerializedSize()];
            try {
                CodedOutputStream cos = CodedOutputStream.newInstance(out);
                cos.useDeterministicSerialization();
                msg.writeTo(cos);
                cos.checkNoSpaceLeft();
                return out;
            } catch (IOException impossible) {
                throw new IllegalStateException(impossible);
            }
        }

        public void decodeMembersPayload(byte[] raw) throws InvalidProtocolBufferException {
            challengers.clear();
            targets.clear();
            if (raw == null || raw.length == 0) {
                return;
            }
            JianghuDuelInviteView carrier = JianghuDuelInviteView.parseFrom(raw);
            for (JianghuDuelMemberView m : carrier.getChallengerMembersList()) {
                challengers.add(m.toBuilder());
            }
            for (JianghuDuelMemberView m : carrier.getTargetMembersList()) {
                targets.add(m.toBuilder());
            }
        }

        public boolean containsPlayer(long playerId) {
            if (challengerCaptainId == playerId || targetCaptainId == playerId) {
                return true;
            }
            for (JianghuDuelMemberView.Builder m : challengers) {
                if (m.getPlayerId() == playerId) {
                    return true;
                }
            }
            for (JianghuDuelMemberView.Builder m : targets) {
                if (m.getPlayerId() == playerId) {
                    return true;
                }
            }
            return false;
        }

        private static String captainName(List<JianghuDuelMemberView.Builder> list, long captainId) {
            for (JianghuDuelMemberView.Builder m : list) {
                if (m.getPlayerId() == captainId && !m.getName().isEmpty()) {
                    return m.getName();
                }
            }
            return "";
        }
    }

    enum CreateStatus {
        OK,
        SAME_TARGET_COOLDOWN,
        DAILY_LIMIT_REACHED,
        TARGET_BUSY
    }

    record CreateResult(CreateStatus status, InviteRecord invite) {
        public static CreateResult ok(InviteRecord rec) {
            return new CreateResult(CreateStatus.OK, rec);
        }

        public static CreateResult rejected(CreateStatus status) {
            return new CreateResult(status, null);
        }
    }

    /**
     * 一名玩家此刻的权威队伍。
     *
     * @param teamId  0 = 不在队里
     * @param members 全部成员，无符号升序；不在队里时只有他自己
     */
    record TeamRoster(long teamId, long leaderId, List<Long> members) {
        public static TeamRoster solo(long playerId) {
            return new TeamRoster(0L, playerId, List.of(playerId));
        }
    }

    /** 改写战书的事务里还要读的两样东西；读不到一律抛 {@link SQLException}，不折成「没有」。 */
    interface InviteTx {
        /** 这名队长是否已有另一张待应答 / 待全队确认的战书。 */
        boolean targetBusy(long targetCaptainId, long nowMs) throws SQLException;

        TeamRoster team(long playerId) throws SQLException;
    }

    @FunctionalInterface
    interface InviteMutator {
        /** 返回 {@code true} 表示提交本次修改，{@code false} 表示只读回滚。 */
        boolean mutate(InviteRecord current, InviteTx tx) throws SQLException;
    }

    /** 恩怨录终局入账摘要，供服务层决定高光全服播报。 */
    record GrudgeApplyResult(
            boolean applied,
            boolean isDraw,
            String winnerName,
            String loserName,
            int winnerNewWinStreak,
            int loserPrevWinStreak) {
        public static final GrudgeApplyResult SKIPPED = new GrudgeApplyResult(false, false, "", "", 0, 0);
    }

    CreateResult createInvite(InviteRecord rec, long sameTargetCooldownMs, int dailyUnmatchedLimit, long nowMs)
            throws SQLException;

    /** 在行锁内原子读改写战书；不存在返回 {@code null}。 */
    InviteRecord mutateInvite(long duelInviteId, InviteMutator mutator, long nowMs) throws SQLException;

    void setInviteBattleId(long duelInviteId, long battleId, long nowMs) throws SQLException;

    void abortMatchedInvite(long duelInviteId, long nowMs) throws SQLException;

    void decrementDailyUnmatchedOnMatch(long challengerCaptainId, long nowMs) throws SQLException;

    List<InviteRecord> listActiveInvitesForCaptains(List<Long> captainIds, long nowMs) throws SQLException;

    /** 按结果事件入账一次；双方队长的归属修订号与完赛时刻都取自事件（成局时冻结），不另查。 */
    GrudgeApplyResult applyBattleResult(BattleResultEvent event) throws SQLException;

    /** 玩家此刻的权威队伍；读不到抛 {@link SQLException}。 */
    TeamRoster loadTeam(long playerId) throws SQLException;

    List<JianghuGrudgeEntry> listGrudges(long playerId, long ownerRevision) throws SQLException;

    boolean dismissGrudge(long playerId, long ownerRevision, long peerPlayerId) throws SQLException;

    /** 纯内存实现（仅用于无数据库单测，行为与 {@link JdbcJianghuDuelStore} 严格一致）。 */
    static JianghuDuelStore inMemory() {
        return inMemory(Map.of());
    }

    /** @param teams 玩家 → 他那支队伍的成员（队长排第一），每次现读；没有的人就是没有队伍 */
    static JianghuDuelStore inMemory(Map<Long, List<Long>> teams) {
        return new InMemoryJianghuDuelStore(teams);
    }

    final class InMemoryJianghuDuelStore implements JianghuDuelStore {
        private record CooldownKey(long challengerId, long targetId) {}
        private record GrudgeKey(long playerId, long ownerRevision, long peerPlayerId) {}

        private static final class DailyCounter {
            int dayKey;
            int unmatchedCount;
        }

        private static final class GrudgeState {
            final long peerPlayerId;
            String peerName;
            int wins;
            int losses;
            int draws;
            int winStreak;
            int loseStreak;
            long lastBattleMs;
            boolean dismissed;
            final List<JianghuGrudgeBattleLogEntry> logs = new ArrayList<>();

            GrudgeState(long peerPlayerId, String peerName) {
                this.peerPlayerId = peerPlayerId;
                this.peerName = peerName;
            }
        }

        private final Object lock = new Object();
        private final Map<Long, List<Long>> teams;
        private final Map<Long, InviteRecord> invites = new HashMap<>();
        private final Map<CooldownKey, Long> sameTargetCooldownUntil = new HashMap<>();
        private final Map<Long, DailyCounter> dailyCounters = new HashMap<>();
        private final Map<GrudgeKey, GrudgeState> grudges = new HashMap<>();
        private final Set<Long> appliedBattleIds = ConcurrentHashMap.newKeySet();

        private InMemoryJianghuDuelStore(Map<Long, List<Long>> teams) {
            this.teams = teams;
        }

        @Override
        public TeamRoster loadTeam(long playerId) {
            List<Long> team = teams.get(playerId);
            return team == null ? TeamRoster.solo(playerId)
                    : new TeamRoster(team.get(0), team.get(0), team.stream().sorted(Long::compareUnsigned).toList());
        }

        @Override
        public CreateResult createInvite(InviteRecord rec, long sameTargetCooldownMs, int dailyUnmatchedLimit, long nowMs) {
            synchronized (lock) {
                CooldownKey cdKey = new CooldownKey(rec.challengerCaptainId, rec.targetCaptainId);
                if (sameTargetCooldownUntil.getOrDefault(cdKey, 0L) > nowMs) {
                    return CreateResult.rejected(CreateStatus.SAME_TARGET_COOLDOWN);
                }
                int today = JianghuDuelService.gameDayKey(nowMs);
                DailyCounter dc = dailyCounters.computeIfAbsent(rec.challengerCaptainId, k -> new DailyCounter());
                if (dc.dayKey == today && dailyUnmatchedLimit > 0 && dc.unmatchedCount >= dailyUnmatchedLimit) {
                    return CreateResult.rejected(CreateStatus.DAILY_LIMIT_REACHED);
                }
                for (InviteRecord existing : invites.values()) {
                    if (existing.targetCaptainId == rec.targetCaptainId
                            && isTargetBusyState(existing.state)
                            && existing.expiresAtMs > nowMs) {
                        return CreateResult.rejected(CreateStatus.TARGET_BUSY);
                    }
                }
                InviteRecord stored = rec.copy();
                invites.put(stored.duelInviteId, stored);
                sameTargetCooldownUntil.put(cdKey, nowMs + sameTargetCooldownMs);
                if (dc.dayKey == today) {
                    dc.unmatchedCount++;
                } else {
                    dc.dayKey = today;
                    dc.unmatchedCount = 1;
                }
                return CreateResult.ok(stored.copy());
            }
        }

        @Override
        public InviteRecord mutateInvite(long duelInviteId, InviteMutator mutator, long nowMs) throws SQLException {
            synchronized (lock) {
                InviteRecord stored = invites.get(duelInviteId);
                if (stored == null) {
                    return null;
                }
                InviteRecord working = stored.copy();
                boolean commit = mutator.mutate(working, new InviteTx() {
                    @Override
                    public boolean targetBusy(long targetCaptainId, long ts) {
                        return invites.values().stream().anyMatch(existing -> existing.duelInviteId != duelInviteId
                                && existing.targetCaptainId == targetCaptainId
                                && isTargetBusyState(existing.state) && existing.expiresAtMs > ts);
                    }

                    @Override
                    public TeamRoster team(long playerId) {
                        return loadTeam(playerId);
                    }
                });
                if (commit) {
                    invites.put(duelInviteId, working.copy());
                }
                return working;
            }
        }

        @Override
        public void setInviteBattleId(long duelInviteId, long battleId, long nowMs) {
            synchronized (lock) {
                InviteRecord rec = invites.get(duelInviteId);
                if (rec != null && rec.state == JianghuDuelInviteState.JIANGHU_DUEL_INVITE_STATE_MATCHED) {
                    rec.battleId = battleId;
                }
            }
        }

        @Override
        public void abortMatchedInvite(long duelInviteId, long nowMs) {
            synchronized (lock) {
                InviteRecord rec = invites.get(duelInviteId);
                if (rec != null && rec.state == JianghuDuelInviteState.JIANGHU_DUEL_INVITE_STATE_MATCHED && rec.battleId == 0L) {
                    rec.state = JianghuDuelInviteState.JIANGHU_DUEL_INVITE_STATE_ABORTED;
                }
            }
        }

        @Override
        public void decrementDailyUnmatchedOnMatch(long challengerCaptainId, long nowMs) {
            synchronized (lock) {
                DailyCounter dc = dailyCounters.get(challengerCaptainId);
                if (dc != null && dc.dayKey == JianghuDuelService.gameDayKey(nowMs) && dc.unmatchedCount > 0) {
                    dc.unmatchedCount--;
                }
            }
        }

        @Override
        public List<InviteRecord> listActiveInvitesForCaptains(List<Long> captainIds, long nowMs) {
            synchronized (lock) {
                Map<Long, InviteRecord> out = new LinkedHashMap<>();
                for (InviteRecord r : invites.values()) {
                    if (isActiveInviteState(r.state) && r.expiresAtMs > nowMs) {
                        for (long cid : captainIds) {
                            if (r.challengerCaptainId == cid || r.targetCaptainId == cid) {
                                out.putIfAbsent(r.duelInviteId, r.copy());
                                break;
                            }
                        }
                    }
                }
                List<InviteRecord> list = new ArrayList<>(out.values());
                list.sort(Comparator.comparingLong((InviteRecord r) -> r.createdAtMs).reversed());
                return list;
            }
        }

        @Override
        public GrudgeApplyResult applyBattleResult(BattleResultEvent event) {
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
            String winnerName = ctx.getChallengerCaptainName();
            String loserName = ctx.getTargetCaptainName();
            switch (event.getOutcome()) {
                case BATTLE_OUTCOME_SIDE_A_WIN -> { outA = 1; outB = 2; }
                case BATTLE_OUTCOME_SIDE_B_WIN -> {
                    outA = 2;
                    outB = 1;
                    winnerName = ctx.getTargetCaptainName();
                    loserName = ctx.getChallengerCaptainName();
                }
                case BATTLE_OUTCOME_DRAW -> { outA = 3; outB = 3; draw = true; }
                default -> { return GrudgeApplyResult.SKIPPED; }
            }
            if (!appliedBattleIds.add(event.getBattleId())) {
                return GrudgeApplyResult.SKIPPED;
            }
            long revA = ctx.getChallengerCaptainOwnerRevision();
            long revB = ctx.getTargetCaptainOwnerRevision();
            long finishedMs = event.getFinishedAtMs();
            synchronized (lock) {
                int[] resA = updateSideLocked(capA, revA, capB, ctx.getTargetCaptainName(), outA, event, ctx, finishedMs);
                int[] resB = updateSideLocked(capB, revB, capA, ctx.getChallengerCaptainName(), outB, event, ctx, finishedMs);
                int winnerNewStreak = draw ? 0 : (outA == 1 ? resA[0] : resB[0]);
                int loserPrevStreak = draw ? 0 : (outA == 2 ? resA[1] : resB[1]);
                return new GrudgeApplyResult(true, draw, winnerName, loserName, winnerNewStreak, loserPrevStreak);
            }
        }

        private int[] updateSideLocked(long playerId, long ownerRev, long peerId, String peerName, int outcomeSelf,
                                       BattleResultEvent event, JianghuDuelBattleContext ctx, long finishedMs) {
            GrudgeKey key = new GrudgeKey(playerId, ownerRev, peerId);
            GrudgeState state = grudges.computeIfAbsent(key, k -> new GrudgeState(peerId, peerName));
            if (!peerName.isEmpty()) {
                state.peerName = peerName;
            }
            state.lastBattleMs = finishedMs;
            state.dismissed = false;
            int prevWin = state.winStreak;
            switch (outcomeSelf) {
                case 1 -> { state.wins++; state.winStreak++; state.loseStreak = 0; }
                case 2 -> { state.losses++; state.winStreak = 0; state.loseStreak++; }
                case 3 -> state.draws++;
                default -> {}
            }
            JianghuWritTier tierEnum = JianghuWritTier.forNumber(ctx.getWritTier());
            state.logs.add(0, JianghuGrudgeBattleLogEntry.newBuilder()
                    .setBattleId(event.getBattleId())
                    .setOutcomeForSelf(outcomeSelf)
                    .setTotalRounds(event.getTotalRounds())
                    .setWritTier(tierEnum != null ? tierEnum : JianghuWritTier.JIANGHU_WRIT_TIER_UNSPECIFIED)
                    .setTeamSize(ctx.getTeamSize())
                    .setFinishedAtMs(finishedMs)
                    .build());
            if (state.logs.size() > JianghuDuelService.MAX_LOGS_PER_RIVAL) {
                state.logs.subList(JianghuDuelService.MAX_LOGS_PER_RIVAL, state.logs.size()).clear();
            }
            List<Map.Entry<GrudgeKey, GrudgeState>> mine = new ArrayList<>();
            for (Map.Entry<GrudgeKey, GrudgeState> e : grudges.entrySet()) {
                if (e.getKey().playerId() == playerId && e.getKey().ownerRevision() == ownerRev) {
                    mine.add(e);
                }
            }
            if (mine.size() > JianghuDuelService.MAX_RIVALS) {
                mine.sort(Comparator.comparingLong((Map.Entry<GrudgeKey, GrudgeState> e) -> e.getValue().lastBattleMs).reversed());
                for (int i = JianghuDuelService.MAX_RIVALS; i < mine.size(); i++) {
                    grudges.remove(mine.get(i).getKey());
                }
            }
            return new int[] {state.winStreak, prevWin};
        }

        @Override
        public List<JianghuGrudgeEntry> listGrudges(long playerId, long ownerRevision) {
            synchronized (lock) {
                List<GrudgeState> mine = new ArrayList<>();
                for (Map.Entry<GrudgeKey, GrudgeState> e : grudges.entrySet()) {
                    if (e.getKey().playerId() == playerId && e.getKey().ownerRevision() == ownerRevision && !e.getValue().dismissed) {
                        mine.add(e.getValue());
                    }
                }
                mine.sort(Comparator.comparingLong((GrudgeState g) -> g.lastBattleMs).reversed());
                List<JianghuGrudgeEntry> out = new ArrayList<>(mine.size());
                for (GrudgeState g : mine) {
                    out.add(JianghuGrudgeEntry.newBuilder()
                            .setPeerPlayerId(g.peerPlayerId)
                            .setPeerName(g.peerName)
                            .setWins(g.wins)
                            .setLosses(g.losses)
                            .setDraws(g.draws)
                            .setWinStreak(g.winStreak)
                            .setLoseStreak(g.loseStreak)
                            .setLastBattleMs(g.lastBattleMs)
                            .addAllRecentLogs(g.logs)
                            .build());
                }
                return out;
            }
        }

        @Override
        public boolean dismissGrudge(long playerId, long ownerRevision, long peerPlayerId) {
            synchronized (lock) {
                GrudgeState state = grudges.get(new GrudgeKey(playerId, ownerRevision, peerPlayerId));
                if (state == null || state.dismissed) {
                    return false;
                }
                state.dismissed = true;
                return true;
            }
        }

        private static boolean isTargetBusyState(JianghuDuelInviteState st) {
            return st == JianghuDuelInviteState.JIANGHU_DUEL_INVITE_STATE_PENDING_TARGET
                    || st == JianghuDuelInviteState.JIANGHU_DUEL_INVITE_STATE_AWAITING_TARGET_TEAM;
        }

        private static boolean isActiveInviteState(JianghuDuelInviteState st) {
            return st == JianghuDuelInviteState.JIANGHU_DUEL_INVITE_STATE_AWAITING_CHALLENGER_TEAM
                    || st == JianghuDuelInviteState.JIANGHU_DUEL_INVITE_STATE_PENDING_TARGET
                    || st == JianghuDuelInviteState.JIANGHU_DUEL_INVITE_STATE_AWAITING_TARGET_TEAM;
        }
    }
}
