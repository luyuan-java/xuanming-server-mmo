package com.game.match.tournament;

import static com.game.match.tournament.TournamentFixture.call;
import static com.game.match.tournament.TournamentFixture.name;
import static com.game.proto.match.TournamentRewardTierKind.TOURNAMENT_REWARD_TIER_CHAMPION;
import static com.game.proto.match.TournamentRewardTierKind.TOURNAMENT_REWARD_TIER_CHEER;
import static com.game.proto.match.TournamentRewardTierKind.TOURNAMENT_REWARD_TIER_PARTICIPANT;
import static com.game.proto.match.TournamentRewardTierKind.TOURNAMENT_REWARD_TIER_PREDICTION;
import static com.game.proto.match.TournamentStage.TOURNAMENT_STAGE_KNOCKOUT;
import static com.game.proto.match.TournamentStage.TOURNAMENT_STAGE_QUALIFIER;
import static com.game.proto.match.TournamentStage.TOURNAMENT_STAGE_REGISTRATION;
import static com.game.proto.match.TournamentStage.TOURNAMENT_STAGE_SETTLED;
import static com.game.proto.match.TournamentStage.TOURNAMENT_STAGE_UNSPECIFIED;
import static com.game.table.CommonErrorTip.common_error.kFeatureUnavailable_VALUE;
import static com.game.table.MailErrorTip.mail_error.kMailRecipientBoxFull_VALUE;
import static com.game.table.MatchErrorTip.match_error.kMatchInternal_VALUE;
import static com.game.table.MatchErrorTip.match_error.kMatchTournamentLevelTooLow_VALUE;
import static com.game.table.MatchErrorTip.match_error.kMatchTournamentMatchNotReady_VALUE;
import static com.game.table.MatchErrorTip.match_error.kMatchTournamentRewardUnavailable_VALUE;
import static com.game.table.MatchErrorTip.match_error.kMatchTournamentSpectateCheerCooldown_VALUE;
import static com.game.table.MatchErrorTip.match_error.kMatchTournamentSpectateCheerInvalid_VALUE;
import static com.game.table.MatchErrorTip.match_error.kMatchTournamentSquadNameInvalid_VALUE;
import static com.game.table.MatchErrorTip.match_error.kMatchTournamentStageClosed_VALUE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

import com.game.match.dispatch.MatchMethods;
import com.game.match.feature.pb.MatchTournamentRewardRow;
import com.game.match.spectate.SpectateRooms;
import com.game.match.tournament.TournamentService.MailRejectedException;
import com.game.match.tournament.TournamentService.RewardMailSender;
import com.game.match.tournament.TournamentService.TextGuard;
import com.game.match.tournament.TournamentStore.ClaimableReward;
import com.game.proto.content_guard.CheckTextResponse;
import com.game.proto.content_guard.TextVerdict;
import com.game.proto.match.ClaimTournamentRewardRequest;
import com.game.proto.match.ClaimTournamentRewardResponse;
import com.game.proto.match.CreateTournamentSquadRequest;
import com.game.proto.match.CreateTournamentSquadResponse;
import com.game.proto.match.GetTournamentSpectateCheerRequest;
import com.game.proto.match.GetTournamentSpectateCheerResponse;
import com.game.proto.match.GmAdvanceTournamentStageRequest;
import com.game.proto.match.GmAdvanceTournamentStageResponse;
import com.game.proto.match.RespondTournamentInviteRequest;
import com.game.proto.match.RespondTournamentInviteResponse;
import com.game.proto.match.SendTournamentSpectateCheerRequest;
import com.game.proto.match.SendTournamentSpectateCheerResponse;
import com.game.proto.match.TournamentPlayerRewardView;
import com.game.proto.match.TournamentRewardDeliveryState;
import com.game.proto.match.TournamentRewardTierKind;
import com.game.proto.match.TournamentStage;
import com.google.protobuf.ByteString;
import java.io.IOException;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** 群仙问道赛的协议入口：等级门槛、队名审核、开发期 GM、领奖与观战喝彩；场景与 Go 版 {@code logic/tournament*_test.go} 相同。 */
class TournamentServiceTest {

    private static final long BATTLE = Long.MIN_VALUE + 77;

    private final TournamentFixture f = new TournamentFixture();

    @AfterEach
    void close() {
        f.close();
    }

    // ---- 建队与入队 ----

    private static CreateTournamentSquadResponse create(TournamentService service, long playerId, String squadName) throws Exception {
        return call(service, MatchMethods.CREATE_TOURNAMENT_SQUAD, playerId,
                CreateTournamentSquadRequest.newBuilder().setSquadName(squadName).build(), CreateTournamentSquadResponse.parser());
    }

    private int respond(long playerId, long squadId, boolean accept) throws Exception {
        return call(f.service(), MatchMethods.RESPOND_TOURNAMENT_INVITE, playerId,
                RespondTournamentInviteRequest.newBuilder().setSquadId(squadId).setAccept(accept).build(),
                RespondTournamentInviteResponse.parser()).getErrorMessage().getId();
    }

    @Test
    void 建队与接受邀请按落盘的等级判_不够级或读不到都不写() throws Exception {
        f.player(1, 15);
        f.player(2, 14);
        f.player(3, 0);
        CreateTournamentSquadResponse created = create(f.service(), 1, "太玄剑阁");
        assertThat(created.getErrorMessage().getId()).isZero();
        assertThat(created.getSquad().getCaptainPlayerId()).isEqualTo(1);
        assertThat(created.getSquad().getMembers(0).getPlayerName()).isEqualTo(name(1));
        assertThat(create(f.service(), 2, "青云仙宗").getErrorMessage().getId()).isEqualTo(kMatchTournamentLevelTooLow_VALUE);
        assertThat(create(f.service(), 3, "昆仑道盟").getErrorMessage().getId()).isEqualTo(kMatchTournamentLevelTooLow_VALUE);
        assertThat(create(f.service(), 4, "天衍古派").getErrorMessage().getId()).as("没有这名角色").isEqualTo(kMatchInternal_VALUE);
        assertThat(create(f.service(), 0, "天衍古派").getErrorMessage().getId()).as("会话还没进游戏").isEqualTo(kMatchInternal_VALUE);
        assertThat(f.db.count("match_tournament_squad")).isEqualTo(1);

        long squadId = created.getSquad().getSquadId();
        f.store.inviteMember(1, 2, name(1));
        f.store.inviteMember(1, 3, name(1));
        assertThat(respond(2, squadId, true)).isEqualTo(kMatchTournamentLevelTooLow_VALUE);
        assertThat(f.db.count("match_tournament_member")).isEqualTo(1);
        assertThat(respond(3, squadId, false)).as("拒绝不入队，不看等级").isZero();
    }

    @Test
    void 配表不设等级门槛就不拦() throws Exception {
        try (TournamentFixture open = new TournamentFixture(TournamentFixture.tables(rule -> rule.setMinLevel(1)))) {
            open.player(1, 0);
            assertThat(create(open.service(), 1, "太玄剑阁").getErrorMessage().getId()).isZero();
        }
    }

    private int createGuarded(TextGuard guard) throws Exception {
        return create(f.service(f.launcher, guard, null, true), 1, "太玄剑阁").getErrorMessage().getId();
    }

    private static TextGuard answering(TextVerdict verdict) {
        return (scene, playerId, text) -> CheckTextResponse.newBuilder().setVerdict(verdict).build();
    }

    @Test
    void 队名先过审核_违规与打码都算名字不合规_审核不可用是服务器的问题() throws Exception {
        f.player(1, 20);
        assertThat(createGuarded(answering(TextVerdict.TEXT_VERDICT_REJECT))).isEqualTo(kMatchTournamentSquadNameInvalid_VALUE);
        assertThat(createGuarded(answering(TextVerdict.TEXT_VERDICT_MASKED))).isEqualTo(kMatchTournamentSquadNameInvalid_VALUE);
        assertThat(createGuarded(answering(TextVerdict.TEXT_VERDICT_UNSPECIFIED))).isEqualTo(kMatchInternal_VALUE);
        assertThat(createGuarded((scene, playerId, text) -> {
            throw new IllegalStateException("content guard is down");
        })).isEqualTo(kMatchInternal_VALUE);
        assertThat(f.db.count("match_tournament_squad")).isZero();
        assertThat(createGuarded(answering(TextVerdict.TEXT_VERDICT_PASS))).isZero();
    }

    // ---- 开发期 GM ----

    private static GmAdvanceTournamentStageResponse gm(TournamentService service, int seasonId, TournamentStage expected) throws Exception {
        return call(service, MatchMethods.GM_ADVANCE_TOURNAMENT_STAGE, 1,
                GmAdvanceTournamentStageRequest.newBuilder().setSeasonId(seasonId).setExpectedStage(expected).build(),
                GmAdvanceTournamentStageResponse.parser());
    }

    private static void assertGm(GmAdvanceTournamentStageResponse reply, int tipId, int seasonId, TournamentStage stage) {
        assertThat(reply.getErrorMessage().getId()).isEqualTo(tipId);
        assertThat(reply.getSeason().getSeasonId()).isEqualTo(seasonId);
        assertThat(reply.getSeason().getStage()).isEqualTo(stage);
    }

    @Test
    void GM推进_一次一个阶段_与现状对不上的只回现状_重发不会连推两步() throws Exception {
        TournamentService service = f.service();
        assertGm(gm(service, 1, TOURNAMENT_STAGE_QUALIFIER), kMatchTournamentStageClosed_VALUE, 1, TOURNAMENT_STAGE_REGISTRATION);
        assertGm(gm(service, 2, TOURNAMENT_STAGE_REGISTRATION), kMatchTournamentStageClosed_VALUE, 1, TOURNAMENT_STAGE_REGISTRATION);
        assertGm(gm(service, 1, TOURNAMENT_STAGE_UNSPECIFIED), kMatchTournamentStageClosed_VALUE, 1, TOURNAMENT_STAGE_REGISTRATION);

        assertGm(gm(service, 1, TOURNAMENT_STAGE_REGISTRATION), 0, 1, TOURNAMENT_STAGE_QUALIFIER);
        assertGm(gm(service, 1, TOURNAMENT_STAGE_REGISTRATION), kMatchTournamentStageClosed_VALUE, 1, TOURNAMENT_STAGE_QUALIFIER);
        assertGm(gm(service, 1, TOURNAMENT_STAGE_QUALIFIER), 0, 1, TOURNAMENT_STAGE_KNOCKOUT);
        assertGm(gm(service, 1, TOURNAMENT_STAGE_KNOCKOUT), 0, 1, TOURNAMENT_STAGE_SETTLED);
        assertGm(gm(service, 1, TOURNAMENT_STAGE_SETTLED), 0, 2, TOURNAMENT_STAGE_REGISTRATION);
    }

    @Test
    void GM推进_现网运行模式一律拒_不带赛季() throws Exception {
        GmAdvanceTournamentStageResponse refused = gm(f.service(f.launcher, null, null, false), 1, TOURNAMENT_STAGE_REGISTRATION);
        assertThat(refused.getErrorMessage().getId()).isEqualTo(kFeatureUnavailable_VALUE);
        assertThat(refused.hasSeason()).isFalse();
    }

    @Test
    void GM推进_还有对局在打就不切_打完再推() throws Exception {
        f.register(101, 1);
        f.register(102, 11);
        f.toQualifier();
        f.start(1, 0);
        long battleId = f.start(11, 0).getBattleId();
        assertGm(gm(f.service(), 1, TOURNAMENT_STAGE_QUALIFIER), kMatchTournamentMatchNotReady_VALUE, 1, TOURNAMENT_STAGE_QUALIFIER);
        f.finish(battleId, true);
        assertGm(gm(f.service(), 1, TOURNAMENT_STAGE_QUALIFIER), 0, 1, TOURNAMENT_STAGE_KNOCKOUT);
    }

    @Test
    void GM推进_出错或者没走动_回服务器繁忙并带现状() throws Exception {
        f.register(101, 1);
        f.register(102, 11);
        f.toQualifier();
        f.qualifierRecord(101, 2, 0, 0);
        f.qualifierRecord(102, 0, 0, 2);
        TournamentService withoutIds = new TournamentService(f.store, () -> 0L, f.launcher, null, null, null, null, f.cheers, true);
        assertGm(gm(withoutIds, 1, TOURNAMENT_STAGE_QUALIFIER), kMatchInternal_VALUE, 1, TOURNAMENT_STAGE_QUALIFIER);

        TournamentStore stuck = mock(TournamentStore.class);
        when(stuck.currentSeason()).thenReturn(f.store.currentSeason());
        TournamentService notMoving = new TournamentService(stuck, () -> 1L, f.launcher, null, null, null, null, f.cheers, true);
        assertGm(gm(notMoving, 1, TOURNAMENT_STAGE_QUALIFIER), kMatchInternal_VALUE, 1, TOURNAMENT_STAGE_QUALIFIER);
    }

    // ---- 领奖 ----

    private void reward(long rewardId, TournamentRewardTierKind kind, boolean withMail) throws SQLException {
        ByteString attachments = withMail
                ? TournamentTables.buildMailAttachments(TournamentFixture.TABLES.rewardForPlacement(1, 0).orElseThrow()).toByteString() : ByteString.EMPTY;
        f.sql.inTx(c -> {
            TournamentSql.DB.insert(c, MatchTournamentRewardRow.newBuilder().setSeasonId(1).setPlayerId(1).setTierKind(kind.getNumber()).setTierId(1)
                    .setRewardId(rewardId).setAttachments(attachments).setMailTitle("title " + rewardId).setMailBody("body " + rewardId)
                    .setDeliveryState(TournamentRewardDeliveryState.TOURNAMENT_REWARD_DELIVERY_CLAIMABLE_VALUE).build());
            return null;
        });
    }

    private ClaimTournamentRewardResponse claim(TournamentStore store, RewardMailSender mail) throws Exception {
        TournamentService service = new TournamentService(store, f.ids::incrementAndGet, f.launcher, null, mail, null, null, f.cheers, true);
        return call(service, MatchMethods.CLAIM_TOURNAMENT_REWARD, 1, ClaimTournamentRewardRequest.getDefaultInstance(),
                ClaimTournamentRewardResponse.parser());
    }

    private static void assertClaimed(ClaimTournamentRewardResponse reply, int tipId, Long... rewardIds) {
        assertThat(reply.getErrorMessage().getId()).isEqualTo(tipId);
        assertThat(reply.getClaimedRewardsList()).extracting(TournamentPlayerRewardView::getRewardId).containsExactly(rewardIds);
    }

    @Test
    void 领奖_没接邮件时_带附件的留着可领_只有称号的照领() throws Exception {
        f.player(1, 20);
        reward(11, TOURNAMENT_REWARD_TIER_CHAMPION, true);
        reward(12, TOURNAMENT_REWARD_TIER_PARTICIPANT, false);
        ClaimTournamentRewardResponse reply = claim(f.store, null);
        assertClaimed(reply, kMatchInternal_VALUE, 12L);
        assertThat(reply.getClaimedRewards(0).getMailId()).isZero();
        assertThat(f.store.claimableRewards(1, 0)).extracting(ClaimableReward::rewardId).containsExactly(11L);
    }

    @Test
    void 领奖_信已发出却没记成已领_重领原样再发_记同一封信() throws Exception {
        f.player(1, 20);
        reward(11, TOURNAMENT_REWARD_TIER_CHAMPION, true);
        List<ClaimableReward> sent = new ArrayList<>();
        RewardMailSender mail = (playerId, reward, attachments) -> {
            sent.add(reward);
            return 5_000 + reward.rewardId();
        };
        TournamentStore flaky = spy(f.store);
        doThrow(new SQLException("connection lost")).doCallRealMethod().when(flaky).markRewardClaimed(anyInt(), anyLong(), anyInt(), anyLong());
        assertClaimed(claim(flaky, mail), kMatchInternal_VALUE);
        ClaimTournamentRewardResponse again = claim(flaky, mail);
        assertClaimed(again, 0, 11L);
        assertThat(again.getClaimedRewards(0).getMailId()).isEqualTo(5_011);
        assertThat(sent).hasSize(2);
        assertThat(sent.get(1)).as("邮件服按奖励号判重，正文一个字都不能变").usingRecursiveComparison().isEqualTo(sent.get(0));
    }

    @Test
    void 领奖_一份发不出去不挡其余_重领只补那一份_领完再领没有可领的() throws Exception {
        f.player(1, 20);
        reward(31, TOURNAMENT_REWARD_TIER_CHAMPION, true);
        reward(32, TOURNAMENT_REWARD_TIER_CHEER, true);
        reward(33, TOURNAMENT_REWARD_TIER_PREDICTION, true);
        Set<Long> unreachable = new HashSet<>(Set.of(31L));
        RewardMailSender mail = (playerId, reward, attachments) -> {
            if (unreachable.contains(reward.rewardId())) {
                throw new IOException("mail service is unreachable");
            }
            return reward.rewardId();
        };
        assertClaimed(claim(f.store, mail), kMatchInternal_VALUE, 32L, 33L);
        unreachable.clear();
        assertClaimed(claim(f.store, mail), 0, 31L);
        assertClaimed(claim(f.store, mail), kMatchTournamentRewardUnavailable_VALUE);
    }

    @Test
    void 领奖_收件箱满回邮件自己的提示_别的拒收是服务器的问题_奖励都留着() throws Exception {
        f.player(1, 20);
        reward(11, TOURNAMENT_REWARD_TIER_CHAMPION, true);
        AtomicInteger rejection = new AtomicInteger(kMailRecipientBoxFull_VALUE);
        RewardMailSender mail = (playerId, reward, attachments) -> {
            if (rejection.get() != 0) {
                throw new MailRejectedException(rejection.get());
            }
            return 5_011;
        };
        assertClaimed(claim(f.store, mail), kMailRecipientBoxFull_VALUE);
        rejection.set(kFeatureUnavailable_VALUE);
        assertClaimed(claim(f.store, mail), kMatchInternal_VALUE);
        rejection.set(0);
        assertClaimed(claim(f.store, mail), 0, 11L);
    }

    // ---- 观战喝彩 ----

    private static SpectateRooms.Room room(boolean tournament) {
        return new SpectateRooms.Room(tournament, true, false, false, 0L, Set.of(1L, 2L));
    }

    private SendTournamentSpectateCheerResponse cheer(long playerId, long battleId, int phraseId, int side) throws Exception {
        return call(f.service(), MatchMethods.SEND_TOURNAMENT_SPECTATE_CHEER, playerId,
                SendTournamentSpectateCheerRequest.newBuilder().setBattleId(battleId).setPhraseId(phraseId).setSide(side).build(),
                SendTournamentSpectateCheerResponse.parser());
    }

    private GetTournamentSpectateCheerResponse feed(long playerId, long battleId, long afterSeq) throws Exception {
        return call(f.service(), MatchMethods.GET_TOURNAMENT_SPECTATE_CHEER, playerId,
                GetTournamentSpectateCheerRequest.newBuilder().setBattleId(battleId).setAfterSeq(afterSeq).build(),
                GetTournamentSpectateCheerResponse.parser());
    }

    @Test
    void 喝彩_场上的人与非赛事局不收_观众记一条后进冷却_再发只回近况() throws Exception {
        f.rooms.put(BATTLE, room(true));
        f.rooms.put(BATTLE + 1, room(false));
        int invalid = kMatchTournamentSpectateCheerInvalid_VALUE;
        assertThat(cheer(1, BATTLE, 1, 0).getErrorMessage().getId()).as("场上的人").isEqualTo(invalid);
        assertThat(cheer(9, BATTLE + 1, 1, 0).getErrorMessage().getId()).as("不是赛事局").isEqualTo(invalid);
        assertThat(cheer(9, BATTLE + 2, 1, 0).getErrorMessage().getId()).as("没有这一场").isEqualTo(invalid);
        assertThat(cheer(9, BATTLE, 7, 0).getErrorMessage().getId()).as("没有这句短语").isEqualTo(invalid);
        assertThat(cheer(9, BATTLE, 1, 2).getErrorMessage().getId()).as("没有这一边").isEqualTo(invalid);
        assertThat(f.cheerStore.batches).isZero();

        SendTournamentSpectateCheerResponse sent = cheer(9, BATTLE, 3, 0);
        assertThat(sent.getErrorMessage().getId()).isZero();
        assertThat(List.of(sent.getCountA(), sent.getCountB())).containsExactly(1L, 0L);
        assertThat(sent.getCooldownUntilMs()).isEqualTo(f.now.get() + TournamentSpectateCheerHub.COOLDOWN_MS);
        assertThat(sent.getRecentCheers(0).getPhraseId()).isEqualTo(3);

        SendTournamentSpectateCheerResponse again = cheer(9, BATTLE, 3, 1);
        assertThat(again.getErrorMessage().getId()).isEqualTo(kMatchTournamentSpectateCheerCooldown_VALUE);
        assertThat(again.getCooldownUntilMs()).isEqualTo(sent.getCooldownUntilMs());
        assertThat(List.of(again.getCountA(), again.getCountB())).containsExactly(1L, 0L);
    }

    @Test
    void 喝彩近况_一秒内多少人看都只读一次存储_刚进场才读自己的冷却() throws Exception {
        f.rooms.put(BATTLE, room(true));
        long until = cheer(9, BATTLE, 1, 0).getCooldownUntilMs();
        for (long viewer = 1; viewer <= 50; viewer++) {
            assertThat(feed(viewer, BATTLE, 1).getRecentCheersList()).isEmpty();
        }
        assertThat(f.cheerStore.roomReads).isEqualTo(1);
        assertThat(f.cheerStore.cooldownReads).isZero();
        assertThat(feed(9, BATTLE, 0).getCooldownUntilMs()).isEqualTo(until);
        assertThat(feed(9, BATTLE, 0).getRecentCheersCount()).isEqualTo(1);
        f.now.addAndGet(SpectateRooms.FEED_TTL_MS);
        assertThat(feed(9, BATTLE, 1).getCountA()).isEqualTo(1);
        assertThat(f.cheerStore.roomReads).isEqualTo(2);
        assertThat(feed(9, 0, 0).getErrorMessage().getId()).isEqualTo(kMatchTournamentSpectateCheerInvalid_VALUE);
    }

    @Test
    void 喝彩存储坏了_发和看都回服务器繁忙_不回一份归零的人气() throws Exception {
        f.rooms.put(BATTLE, room(true));
        f.cheerStore.failing = true;
        assertThat(cheer(9, BATTLE, 1, 0).getErrorMessage().getId()).isEqualTo(kMatchInternal_VALUE);
        assertThat(feed(9, BATTLE, 0).getErrorMessage().getId()).isEqualTo(kMatchInternal_VALUE);
    }
}
