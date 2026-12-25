package com.game.match.tournament;

import static com.game.match.tournament.TournamentFixture.name;
import static com.game.match.tournament.TournamentFixture.tip;
import static com.game.table.MatchErrorTip.match_error.kMatchInternal_VALUE;
import static com.game.table.MatchErrorTip.match_error.kMatchTournamentAlreadyInSquad_VALUE;
import static com.game.table.MatchErrorTip.match_error.kMatchTournamentEmblemInvalid_VALUE;
import static com.game.table.MatchErrorTip.match_error.kMatchTournamentInviteNotFound_VALUE;
import static com.game.table.MatchErrorTip.match_error.kMatchTournamentLineupInvalid_VALUE;
import static com.game.table.MatchErrorTip.match_error.kMatchTournamentMemberNotEnough_VALUE;
import static com.game.table.MatchErrorTip.match_error.kMatchTournamentNotCaptain_VALUE;
import static com.game.table.MatchErrorTip.match_error.kMatchTournamentNotOpen_VALUE;
import static com.game.table.MatchErrorTip.match_error.kMatchTournamentSquadFull_VALUE;
import static com.game.table.MatchErrorTip.match_error.kMatchTournamentSquadLocked_VALUE;
import static com.game.table.MatchErrorTip.match_error.kMatchTournamentSquadNameInvalid_VALUE;
import static com.game.table.MatchErrorTip.match_error.kMatchTournamentStageClosed_VALUE;
import static com.game.table.TeamErrorTip.team_error.kTeamInviteLimit_VALUE;
import static com.game.table.TeamErrorTip.team_error.kTeamPlayerNotFound_VALUE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.game.match.feature.pb.MatchTournamentCheerRow;
import com.game.match.feature.pb.MatchTournamentInviteRow;
import com.game.match.feature.pb.MatchTournamentMatchRow;
import com.game.match.feature.pb.MatchTournamentMemberRow;
import com.game.match.feature.pb.MatchTournamentPredictionRow;
import com.game.match.feature.pb.MatchTournamentPredictorRow;
import com.game.match.feature.pb.MatchTournamentRewardRow;
import com.game.match.feature.pb.MatchTournamentSeasonRow;
import com.game.match.feature.pb.MatchTournamentSquadRow;
import com.game.match.support.PurgeBatch;
import com.game.match.tournament.TournamentFixture.Write;
import com.game.proto.match.TournamentMemberRole;
import com.game.proto.match.TournamentSquadState;
import com.game.proto.match.TournamentSquadView;
import com.google.protobuf.ByteString;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** 建队、邀请、进出、名单、报名与删角清理。 */
class TournamentSquadTest {

    private final TournamentFixture f = new TournamentFixture();

    @AfterEach
    void close() {
        f.close();
    }

    @Test
    void 建队_同名不分大小写与空格_队徽缺省与越界_一人一队() throws Exception {
        f.player(1, 20);
        f.player(2, 20);
        TournamentSquadView squad = f.store.createSquad(1, name(1), 7, " 太玄 剑阁 ", 0, 101);
        assertThat(squad.getName()).isEqualTo("太玄 剑阁");
        assertThat(squad.getEmblemId()).isEqualTo(TournamentRules.DEFAULT_EMBLEM_ID);
        assertThat(squad.getState()).isEqualTo(TournamentSquadState.TOURNAMENT_SQUAD_STATE_DRAFT);
        assertThat(squad.getMembers(0).getZoneId()).isEqualTo(7);
        assertThat(squad.getMembers(0).getRole()).isEqualTo(TournamentMemberRole.TOURNAMENT_MEMBER_ROLE_CAPTAIN);

        assertThat(tip(() -> f.store.createSquad(2, name(2), 1, "太玄剑阁", 0, 102))).isEqualTo(kMatchTournamentSquadNameInvalid_VALUE);
        assertThat(tip(() -> f.store.createSquad(2, name(2), 1, "剑", 0, 102))).isEqualTo(kMatchTournamentSquadNameInvalid_VALUE);
        assertThat(tip(() -> f.store.createSquad(2, name(2), 1, "昆仑道盟", 9, 102))).isEqualTo(kMatchTournamentEmblemInvalid_VALUE);
        assertThat(tip(() -> f.store.createSquad(1, name(1), 1, "昆仑道盟", 0, 102))).isEqualTo(kMatchTournamentAlreadyInSquad_VALUE);
        assertThat(f.db.count("match_tournament_squad")).isEqualTo(1);
        assertThat(f.db.count("match_tournament_member")).isEqualTo(1);
    }

    @Test
    void 赛事总开关关着_一律未开放() throws Exception {
        try (TournamentFixture off = new TournamentFixture(TournamentFixture.tables(rule -> rule.setEnabled(false)))) {
            off.player(1, 20);
            assertThat(tip(() -> off.store.createSquad(1, name(1), 1, "太玄剑阁", 0, 101))).isEqualTo(kMatchTournamentNotOpen_VALUE);
            assertThat(tip(() -> off.store.cheerSquad(1, 101))).isEqualTo(kMatchTournamentNotOpen_VALUE);
        }
    }

    @Test
    void 邀请与应答_补首发空位_满员与重复都拒_入队后其余邀请作废() throws Exception {
        f.draft(101, 1);
        f.player(21, 20);
        f.store.createSquad(21, name(21), 1, "青云仙宗", 0, 102);
        f.player(4, 20);
        f.player(5, 20);
        f.store.inviteMember(21, 4, name(21));
        f.join(1, 4);

        List<MatchTournamentMemberRow> members = f.sql.read(c -> TournamentSql.members(c, 101));
        assertThat(members).extracting(MatchTournamentMemberRow::getPlayerId).containsExactly(1L, 2L, 3L, 4L);
        assertThat(members).extracting(MatchTournamentMemberRow::getStarterSlot).containsExactly(1, 2, 3, 0);
        assertThat(members.getLast().getRole()).isEqualTo(TournamentSql.SUBSTITUTE);
        assertThat(invite(102, 4).getState()).isEqualTo(TournamentSql.INVITE_EXPIRED);

        assertThat(tip(() -> f.store.inviteMember(1, 5, name(1)))).isEqualTo(kMatchTournamentSquadFull_VALUE);
        assertThat(tip(() -> f.store.inviteMember(2, 5, name(2)))).isEqualTo(kMatchTournamentNotCaptain_VALUE);
        assertThat(tip(() -> f.store.inviteMember(21, 4, name(21)))).isEqualTo(kMatchTournamentAlreadyInSquad_VALUE);
        assertThat(tip(() -> f.store.inviteMember(21, 21, name(21)))).isEqualTo(kMatchTournamentLineupInvalid_VALUE);
        // 先说「已在队里」：入队时其余邀请都清掉了，不这样说会回成「邀请不存在」
        assertThat(tip(() -> f.store.respondInvite(4, name(4), 1, 102, true))).isEqualTo(kMatchTournamentAlreadyInSquad_VALUE);

        f.store.inviteMember(21, 5, name(21));
        assertThat(f.store.respondInvite(5, name(5), 1, 102, false)).isNull();
        assertThat(tip(() -> f.store.respondInvite(5, name(5), 1, 102, true))).isEqualTo(kMatchTournamentInviteNotFound_VALUE);
        long expiresMs = f.store.inviteMember(21, 5, name(21)).getExpiresMs();
        f.now.set(expiresMs);
        assertThat(tip(() -> f.store.respondInvite(5, name(5), 1, 102, true))).isEqualTo(kMatchTournamentInviteNotFound_VALUE);
    }

    private MatchTournamentInviteRow invite(long squadId, long playerId) throws Exception {
        return f.sql.read(c -> TournamentSql.one(c, MatchTournamentInviteRow.class, "squad_id=? AND invitee_player_id=?", squadId, playerId));
    }

    @Test
    void 邀请不存在或已删角的人_拒绝且不留下邀请() throws Exception {
        f.draft(101, 1);
        assertThat(tip(() -> f.store.inviteMember(1, 404, name(1)))).isEqualTo(kTeamPlayerNotFound_VALUE);
        f.player(404, 20);
        f.deletePlayer(404);
        assertThat(tip(() -> f.store.inviteMember(1, 404, name(1)))).isEqualTo(kTeamPlayerNotFound_VALUE);
        assertThat(rows("match_tournament_invite WHERE invitee_player_id=?", 404L)).isZero();
    }

    @Test
    void 一人攒到二十张待应答邀请就不再收_过期的与本队自己那张不算() throws Exception {
        f.draft(101, 1);
        f.draft(102, 11);
        f.player(9_000, 20);
        long now = f.now.get();
        f.sql.inTx(c -> {
            for (int i = 0; i < TournamentStore.PENDING_INVITE_CAP; i++) {
                TournamentSql.DB.insert(c, MatchTournamentInviteRow.newBuilder().setSquadId(5_000 + i).setInviteePlayerId(9_000).setSeasonId(1)
                        .setInviterPlayerId(1).setState(TournamentSql.INVITE_PENDING).setCreatedMs(now).setExpiresMs(i == 0 ? now : now + 60_000).build());
            }
            return null;
        });
        // 别队 19 张有效：本队发第一张成功，再发是刷新同一张
        assertThat(tip(() -> f.store.inviteMember(1, 9_000, name(1)))).isZero();
        assertThat(tip(() -> f.store.inviteMember(1, 9_000, name(1)))).isZero();
        assertThat(tip(() -> f.store.inviteMember(11, 9_000, name(11)))).isEqualTo(kTeamInviteLimit_VALUE);
    }

    @Test
    void 退队与踢人_队长走了交给下一位_最后一人走就解散并让出队名() throws Exception {
        f.draft(101, 1);
        assertThat(tip(() -> f.store.leaveSquad(2, 3))).isEqualTo(kMatchTournamentNotCaptain_VALUE);
        TournamentStore.LeaveOutcome kicked = f.store.leaveSquad(1, 2);
        assertThat(kicked.disbanded()).isFalse();
        assertThat(kicked.squad().getMembersList()).extracting(m -> m.getPlayerId()).containsExactly(1L, 3L);

        assertThat(f.store.leaveSquad(1, 0).squad()).isNull();
        assertThat(f.squad(101).getCaptainPlayerId()).isEqualTo(3);
        assertThat(f.squad(101).getMemberCount()).isEqualTo(1);
        assertThat(f.sql.read(c -> TournamentSql.members(c, 101)).getFirst().getRole()).isEqualTo(TournamentSql.CAPTAIN);

        assertThat(f.store.leaveSquad(3, 0).disbanded()).isTrue();
        assertThat(f.squad(101).getState()).isEqualTo(TournamentSql.DISBANDED);
        assertThat(tip(() -> f.store.createSquad(3, name(3), 1, "战队101", 0, 103))).isZero();
    }

    @Test
    void 队里有人走_这支队的热身等待单作废() throws Exception {
        f.draft(101, 1);
        long entry = f.store.prepareWarmup(1, 0, 0, List.of(), 5_001).getMatchId();
        f.store.leaveSquad(2, 0);
        assertThat(f.match(entry).getState()).isEqualTo(TournamentSql.FORFEIT);
    }

    @Test
    void 首发要正好满员且都是队员_换下的当替补_队长身份不变() throws Exception {
        f.draft(101, 1);
        f.player(4, 20);
        f.join(1, 4);
        assertThat(f.store.updateLineup(1, List.of(4L, 2L, 3L)).getMembersList())
                .filteredOn(m -> m.getPlayerId() == 1L).singleElement()
                .satisfies(m -> {
                    assertThat(m.getRole()).isEqualTo(TournamentMemberRole.TOURNAMENT_MEMBER_ROLE_CAPTAIN);
                    assertThat(m.getStarterSlot()).isZero();
                });
        for (List<Long> bad : List.of(List.of(1L, 2L), List.of(1L, 2L, 2L), List.of(1L, 2L, 999L), List.of(1L, 2L, 3L, 4L))) {
            assertThat(tip(() -> f.store.updateLineup(1, bad))).as(bad.toString()).isEqualTo(kMatchTournamentLineupInvalid_VALUE);
        }
        assertThat(tip(() -> f.store.updateLineup(2, List.of(1L, 2L, 3L)))).isEqualTo(kMatchTournamentNotCaptain_VALUE);
    }

    @Test
    void 报名锁定名单_重复报名原样返回_人数不够不收_截止后不能再报() throws Exception {
        f.player(1, 20);
        f.store.createSquad(1, name(1), 1, "太玄剑阁", 0, 101);
        assertThat(tip(() -> f.store.registerSquad(1))).isEqualTo(kMatchTournamentMemberNotEnough_VALUE);
        f.register(102, 11);
        long registeredMs = f.squad(102).getRegisteredMs();
        f.now.addAndGet(1_000);
        assertThat(f.store.registerSquad(11).getRegisteredMs()).isEqualTo(registeredMs);
        assertThat(f.store.currentSeason().getRegisteredSquadCount()).isEqualTo(1);
        assertThat(tip(() -> f.store.leaveSquad(11, 12))).isEqualTo(kMatchTournamentSquadLocked_VALUE);
        assertThat(tip(() -> f.store.inviteMember(11, 1, name(11)))).isEqualTo(kMatchTournamentSquadLocked_VALUE);
        assertThat(f.store.updateSquadEmblem(11, 6).getEmblemId()).isEqualTo(6);
        assertThat(tip(() -> f.store.updateSquadEmblem(11, 0))).isEqualTo(kMatchTournamentEmblemInvalid_VALUE);

        f.toQualifier();
        assertThat(f.squad(101).getState()).isEqualTo(TournamentSql.DISBANDED);
        assertThat(tip(() -> f.store.registerSquad(11))).isEqualTo(kMatchTournamentStageClosed_VALUE);
        assertThat(tip(() -> f.store.createSquad(1, name(1), 1, "昆仑道盟", 0, 103))).isEqualTo(kMatchTournamentStageClosed_VALUE);
    }

    @Test
    void 玩家的每一种写入都先认本人的角色行_没有就拒绝() throws Exception {
        f.player(1, 20);
        long gone = 404;
        Map<String, Write> writes = new LinkedHashMap<>();
        writes.put("建队", () -> f.store.createSquad(gone, name(gone), 1, "太玄剑阁", 0, 101));
        writes.put("邀请", () -> f.store.inviteMember(gone, 1, name(gone)));
        writes.put("应答邀请", () -> f.store.respondInvite(gone, name(gone), 1, 101, true));
        writes.put("退队", () -> f.store.leaveSquad(gone, 0));
        writes.put("换阵", () -> f.store.updateLineup(gone, List.of(gone)));
        writes.put("报名", () -> f.store.registerSquad(gone));
        writes.put("换队徽", () -> f.store.updateSquadEmblem(gone, 2));
        writes.put("开始比赛", () -> f.store.prepareMatch(gone, 0, List.of(), 5_001));
        writes.put("热身", () -> f.store.prepareWarmup(gone, 0, 0, List.of(), 5_001));
        writes.put("禁灵脉", () -> f.store.banLeyline(gone, 5_001, 1));
        writes.put("助威", () -> f.store.cheerSquad(gone, 101));
        writes.put("预测", () -> f.store.predictMatch(gone, name(gone), 5_001, 101));
        writes.put("记奖励已领", () -> f.store.markRewardClaimed(1, gone, 1, 0));
        for (Map.Entry<String, Write> write : writes.entrySet()) {
            assertThat(tip(write.getValue())).as(write.getKey()).isEqualTo(kMatchInternal_VALUE);
        }
        assertThat(f.season()).as("没有角色的人连赛季都不该建出来").isNull();
    }

    /** 上一条只认得它列出来的；新加的写入口漏了先锁本人的角色行，在这里点名：注销清完以后还能再写回一行。确实只读的登记到 readOnly。 */
    @Test
    void 新加的玩家写入口也躲不过_开了事务先锁角色行() throws Exception {
        Set<String> readOnly = Set.of("claimableRewards", "loadOverview", "listStandings", "loadPredictionBoard");
        String source = Files.readString(Path.of("src/main/java/com/game/match/tournament/TournamentStore.java"));
        Matcher method = Pattern.compile("\n    public [^\n(]+ (\\w+)\\([^\n)]*\\blong (?:playerId|captainId|actorId)\\b[^\n]*\\{\n(.*?)\n    \\}\n",
                Pattern.DOTALL).matcher(source);
        int writes = 0;
        while (method.find()) {
            String name = method.group(1);
            String body = method.group(2);
            if (readOnly.contains(name)) {
                assertThat(body).as(name).doesNotContain("asPlayer(", "inTx(");
                continue;
            }
            writes++;
            if (!body.contains("asPlayer(")) {
                Matcher first = Pattern.compile("(\\w+)\\(c, ").matcher(body);
                assertThat(first.find()).as(name).isTrue();
                assertThat(first.group(1)).as(name + " 头一个用到连接的调用").isIn("lockRole", "roleLocked");
            }
        }
        assertThat(writes).as("参数改了名，写入口就逃过了这条检查").isGreaterThanOrEqualTo(13);
    }

    @Test
    void 撞死锁整笔重做_业务只生效一次() throws Exception {
        AtomicInteger runs = new AtomicInteger();
        f.sql.inTx(c -> {
            // 第一次写的要是没回滚，重做时就撞主键
            TournamentSql.exec(c, "INSERT INTO player (player_id, name, level) VALUES (?, ?, ?)", 77L, name(77), 20);
            if (runs.incrementAndGet() == 1) {
                throw new SQLException("Deadlock found when trying to get lock", "40001", 1213);
            }
            return null;
        });
        assertThat(runs).hasValue(2);
        assertThat(f.db.count("player")).isEqualTo(1);
    }

    @Test
    void 同时接受两支队的邀请_只进得了一支() throws Exception {
        f.player(1, 20);
        f.player(11, 20);
        f.player(9, 20);
        f.store.createSquad(1, name(1), 1, "太玄剑阁", 0, 101);
        f.store.createSquad(11, name(11), 1, "青云仙宗", 0, 102);
        f.store.inviteMember(1, 9, name(1));
        f.store.inviteMember(11, 9, name(11));
        List<Callable<Integer>> accepts = List.of(
                () -> tip(() -> f.store.respondInvite(9, name(9), 1, 101, true)),
                () -> tip(() -> f.store.respondInvite(9, name(9), 1, 102, true)));
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            int[] tips = new int[2];
            List<Future<Integer>> done = threads.invokeAll(accepts);
            for (int i = 0; i < tips.length; i++) {
                tips[i] = done.get(i).get();
            }
            assertThat(tips).containsExactlyInAnyOrder(0, kMatchTournamentAlreadyInSquad_VALUE);
        }
        assertThat(f.squad(101).getMemberCount() + f.squad(102).getMemberCount()).isEqualTo(3);
    }

    @Test
    void 切阶段锁住全部闸_要等手里还握着一条闸的事务提交() throws Exception {
        for (int kind : new int[] {TournamentSql.GATE_PAIRING, TournamentSql.GATE_SPECTATOR}) {
            f.sql.inTx(c -> {
                TournamentSql.lockAllGates(c, 1, kind); // 先把闸行补齐
                return null;
            });
            CompletableFuture<Void> all = new CompletableFuture<>();
            f.sql.inTx(c -> {
                TournamentSql.lockGate(c, 1, kind, 77);
                Thread.startVirtualThread(() -> {
                    try {
                        f.sql.inTx(other -> {
                            TournamentSql.lockAllGates(other, 1, kind);
                            return null;
                        });
                        all.complete(null);
                    } catch (Exception e) {
                        all.completeExceptionally(e);
                    }
                });
                assertThatThrownBy(() -> all.get(300, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
                return null;
            });
            all.get(10, TimeUnit.SECONDS);
        }
    }

    // ---- 删角清理 ----

    /** 照生产的次序清一批（{@code RemovedRolePurge}），回还有没有剩。 */
    private boolean purgeBatch(long playerId) throws Exception {
        f.deletePlayer(playerId);
        return f.sql.inTx(c -> TournamentPurge.purgeSeasonsTx(c, playerId) || TournamentPurge.purgeTx(c, playerId));
    }

    /** 一批一批清到没有剩，回一共几批。 */
    private int purge(long playerId) throws Exception {
        int batches = 1;
        while (purgeBatch(playerId)) {
            assertThat(++batches).as("总也清不完").isLessThan(10);
        }
        return batches;
    }

    private long rows(String tableAndWhere, Object... args) throws SQLException {
        return f.number("SELECT COUNT(*) FROM " + tableAndWhere, args);
    }

    @Test
    void 删角_草稿队按退队处理_最后一人走了解散让出队名() throws Exception {
        f.player(1, 20);
        f.player(2, 20);
        f.store.createSquad(1, name(1), 1, "云海阁", 0, 101);
        f.join(1, 2);
        purge(1);
        assertThat(f.squad(101).getCaptainPlayerId()).isEqualTo(2);
        assertThat(f.squad(101).getMemberCount()).isEqualTo(1);
        assertThat(rows("match_tournament_member WHERE player_id=?", 1L)).isZero();

        purge(2);
        assertThat(f.squad(101).getState()).isEqualTo(TournamentSql.DISBANDED);
        f.player(3, 20);
        assertThat(tip(() -> f.store.createSquad(3, name(3), 1, "云海阁", 0, 102))).isZero();
    }

    @Test
    void 删角_已报名的队名单不动只去名字_队长交给还在的人() throws Exception {
        f.register(101, 1);
        purge(2);
        purge(1);
        assertThat(f.squad(101).getCaptainPlayerId()).as("二号也注销了，跳过他").isEqualTo(3);
        assertThat(f.squad(101).getMemberCount()).isEqualTo(TournamentFixture.SIZE);
        List<MatchTournamentMemberRow> roster = f.sql.read(c -> TournamentSql.members(c, 101));
        assertThat(roster).filteredOn(m -> m.getPlayerId() == 1L).singleElement()
                .satisfies(m -> {
                    assertThat(m.getPlayerName()).isEmpty();
                    assertThat(m.getRole()).isEqualTo(TournamentSql.STARTER);
                });
        assertThat(tip(() -> f.store.updateSquadEmblem(3, 4))).isZero();
    }

    @Test
    void 删角_只属于他的行都删掉_冠军名册与最有价值道友去名_计数不减_可重入() throws Exception {
        f.register(101, 1);
        f.player(9, 20);
        f.store.cheerSquad(9, 101);
        f.sql.inTx(c -> {
            MatchTournamentSeasonRow season = TournamentSql.latestSeason(c);
            List<MatchTournamentMemberRow> roster = TournamentSql.members(c, 101);
            TournamentSql.DB.updateByPk(c, season.toBuilder().setFinalMvpPlayerId(1).setFinalMvpPlayerName(name(1))
                    .setChampionMemberSummary(TournamentResults.rosterSummary(roster))
                    .setChampionMembersBlob(ByteString.copyFrom(TournamentResults.rosterBlob(roster))).build());
            return null;
        });
        purge(1);
        assertThat(f.season().getFinalMvpPlayerName()).isEmpty();
        assertThat(f.season().getChampionMemberSummary()).doesNotContain(name(1)).contains(name(2));
        assertThat(f.store.currentSeason().getChampionMembersList()).filteredOn(m -> m.getPlayerId() == 1L)
                .singleElement().satisfies(m -> assertThat(m.getPlayerName()).isEmpty());

        assertThat(purge(9)).as("没进过队，一批就清完").isEqualTo(1);
        assertThat(f.db.count("match_tournament_cheer")).isZero();
        Map<Long, Integer> cheers = f.sql.read(c -> TournamentSql.tallySums(c, 1, TournamentSql.TALLY_CHEER, List.of(101L)));
        assertThat(cheers).containsEntry(101L, 1);
        assertThat(purge(9)).as("再清一次什么也不剩").isEqualTo(1);
    }

    @Test
    void 删角_一条语句到了行数上限就还要再来一批() throws Exception {
        f.player(9, 20);
        f.store.currentSeason();
        f.sql.inTx(c -> {
            for (int kind = 1; kind <= PurgeBatch.ROWS; kind++) {
                TournamentSql.DB.insert(c, MatchTournamentRewardRow.newBuilder().setSeasonId(1).setPlayerId(9).setTierKind(kind).setRewardId(kind).build());
            }
            return null;
        });
        assertThat(purgeBatch(9)).isTrue();
        assertThat(purgeBatch(9)).isFalse();
        assertThat(f.db.count("match_tournament_reward")).isZero();
    }

    @Test
    void 删角_在队的赛季超过一批_从旧到新分批清完_别人的行不动() throws Exception {
        long gone = 1;
        long other = 2;
        int champion = TournamentPurge.SEASONS_PER_BATCH + 1;
        int current = champion + 2;
        int many = PurgeBatch.ROWS + 1;
        f.sql.inTx(c -> {
            List<MatchTournamentMemberRow> roster = List.of(member(champion, gone, name(gone)), member(champion, other, name(other)));
            for (int season = 1; season <= current; season++) {
                MatchTournamentSeasonRow.Builder row = MatchTournamentSeasonRow.newBuilder().setSeasonId(season);
                if (season == champion) {
                    row.setFinalMvpPlayerId(gone).setFinalMvpPlayerName(name(gone)).setChampionMemberSummary(TournamentResults.rosterSummary(roster))
                            .setChampionMembersBlob(ByteString.copyFrom(TournamentResults.rosterBlob(roster)));
                }
                TournamentSql.DB.insert(c, row.build());
            }
            for (long player : List.of(gone, other)) {
                for (int season = 1; season <= current; season++) {
                    // 当前这一季入队时没查到他的名字；往季的队都打完了，收尾不用它们的战队行，不造
                    TournamentSql.DB.insert(c, member(season, player, season == current && player == gone ? "" : name(player)));
                    TournamentSql.DB.insert(c, MatchTournamentCheerRow.newBuilder().setSeasonId(season).setPlayerId(player).setSquadId(season).build());
                    TournamentSql.DB.insert(c, MatchTournamentPredictorRow.newBuilder().setSeasonId(season).setPlayerId(player).setPlayerName(name(player)).build());
                }
                for (int i = 0; i < many; i++) {
                    TournamentSql.DB.insert(c, MatchTournamentPredictionRow.newBuilder().setSeasonId(1 + i % current).setPlayerId(player).setMatchId(1 + i)
                            .setPlayerName(name(player)).build());
                    TournamentSql.DB.insert(c, MatchTournamentMatchRow.newBuilder().setMatchId(player * 10_000 + i).setSeasonId(1 + i % current)
                            .setMvpPlayerId(player).setMvpPlayerName(name(player)).build());
                }
            }
            TournamentSql.DB.insert(c, MatchTournamentSquadRow.newBuilder().setSquadId(current).setSeasonId(current).setNameNorm("当季队")
                    .setCaptainPlayerId(gone).setMemberCount(2).setState(TournamentSql.REGISTERED).build());
            return null;
        });

        assertThat(purgeBatch(gone)).as("在队的赛季超过一批，还有剩").isTrue();
        assertThat(f.numbers("SELECT season_id FROM match_tournament_member WHERE player_id=? AND player_name<>'' ORDER BY season_id", gone))
                .as("从旧到新清").containsExactly((long) champion, champion + 1L);
        assertThat(rows("match_tournament_prediction WHERE player_id=?", gone)).as("这一批只清赛季").isEqualTo(many);
        // 清过的那一季，决赛这时才落定：MVP 的名字抄自对局行，对局行还没清到，旧名字又写进了赛季行
        f.sql.inTx(c -> TournamentSql.exec(c, "UPDATE match_tournament_season SET final_mvp_player_id=?,final_mvp_player_name=? WHERE season_id=1", gone, name(gone)));

        purge(gone);
        Map<String, Integer> kept = Map.of(
                "match_tournament_member WHERE player_name<>'' AND player_id=?", current,
                "match_tournament_cheer WHERE player_id=?", current,
                "match_tournament_predictor WHERE player_id=?", current,
                "match_tournament_prediction WHERE player_id=?", many,
                "match_tournament_match WHERE mvp_player_name<>'' AND mvp_player_id=?", many);
        for (Map.Entry<String, Integer> table : kept.entrySet()) {
            assertThat(rows(table.getKey(), gone)).as(table.getKey()).isZero();
            assertThat(rows(table.getKey(), other)).as("别人的行不动：" + table.getKey()).isEqualTo(table.getValue().longValue());
        }
        assertThat(rows("match_tournament_member WHERE player_id=?", gone)).as("名单是全队共有的，行留着").isEqualTo(current);
        assertThat(rows("match_tournament_season WHERE final_mvp_player_id=? AND final_mvp_player_name=''", gone)).as("他当过总决赛 MVP 的两季").isEqualTo(2);
        assertThat(f.sql.read(c -> TournamentSql.season(c, champion)).getChampionMemberSummary()).isEqualTo("#1 / " + name(other));
        assertThat(f.squad(current).getCaptainPlayerId()).as("没有名字的当前季照样交出队长").isEqualTo(other);
    }

    /** 往季的一行名单；队号就用赛季号。 */
    private static MatchTournamentMemberRow member(int season, long playerId, String name) {
        return MatchTournamentMemberRow.newBuilder().setSeasonId(season).setPlayerId(playerId).setSquadId(season).setStarterSlot((int) playerId)
                .setPlayerName(name).build();
    }
}
