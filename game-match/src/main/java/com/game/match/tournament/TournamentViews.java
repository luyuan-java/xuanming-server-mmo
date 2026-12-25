package com.game.match.tournament;

import static com.game.match.tournament.TournamentSql.FINISHED;
import static com.game.match.tournament.TournamentSql.KNOCKOUT;
import static com.game.match.tournament.TournamentSql.PHASE_KNOCKOUT;
import static com.game.match.tournament.TournamentSql.REGISTERED;

import com.game.match.feature.pb.MatchTournamentChampionMembersBlob;
import com.game.match.feature.pb.MatchTournamentMatchRow;
import com.game.match.feature.pb.MatchTournamentMemberRow;
import com.game.match.feature.pb.MatchTournamentRewardRow;
import com.game.match.feature.pb.MatchTournamentSeasonRow;
import com.game.match.feature.pb.MatchTournamentSquadRow;
import com.game.proto.mail.MailAttachments;
import com.game.proto.mail.MailItem;
import com.game.proto.match.TournamentMatchView;
import com.game.proto.match.TournamentMemberView;
import com.game.proto.match.TournamentPlayerRewardView;
import com.game.proto.match.TournamentRewardItem;
import com.game.proto.match.TournamentSeasonView;
import com.game.proto.match.TournamentSquadState;
import com.game.proto.match.TournamentSquadView;
import com.game.table.TournamentRuleTable;
import com.google.protobuf.InvalidProtocolBufferException;
import java.util.List;
import java.util.Map;

/** 群仙问道赛的库行 → 客户端视图。 */
final class TournamentViews {

    private final TournamentRuleTable rule;

    TournamentViews(TournamentRuleTable rule) {
        this.rule = rule;
    }

    static int emblemOrDefault(int id) {
        return TournamentRules.isValidEmblemId(id) ? id : TournamentRules.DEFAULT_EMBLEM_ID;
    }

    /** 当前阶段在什么时刻结束（毫秒）；不认识的阶段是 0。 */
    static long stageEndMs(TournamentSeasonView season) {
        return switch (season.getStage()) {
            case TOURNAMENT_STAGE_REGISTRATION -> season.getQualifierStartMs();
            case TOURNAMENT_STAGE_QUALIFIER -> season.getKnockoutStartMs();
            case TOURNAMENT_STAGE_KNOCKOUT -> season.getSettleStartMs();
            case TOURNAMENT_STAGE_SETTLED -> season.getEndMs();
            default -> 0L;
        };
    }

    /** 免费助威收不收不在行上，由调用方另填 {@code cheer_window_open}。 */
    TournamentSeasonView.Builder season(MatchTournamentSeasonRow r, int registeredCount) {
        TournamentSeasonView.Builder b = TournamentSeasonView.newBuilder()
                .setSeasonId(r.getSeasonId())
                .setSeasonKey(r.getSeasonKey())
                .setRuleVersion(r.getRuleVersion())
                .setStageValue(r.getStage())
                .setEnabled(rule.getEnabled())
                .setBattleTeamSize(r.getBattleTeamSize())
                .setRosterMaxSize(r.getRosterMaxSize())
                .setMinLevel(rule.getMinLevel())
                .setQualifierMaxMatches(rule.getQualifierMaxMatches())
                .setParticipationMinMatches(rule.getParticipationMinMatches())
                .setKnockoutMaxTeams(rule.getKnockoutMaxTeams())
                .setKnockoutTeamCount(r.getKnockoutTeamCount())
                .setRegisteredSquadCount(registeredCount)
                .setRegistrationStartMs(r.getRegistrationStartMs())
                .setQualifierStartMs(r.getQualifierStartMs())
                .setKnockoutStartMs(r.getKnockoutStartMs())
                .setSettleStartMs(r.getSettleStartMs())
                .setEndMs(r.getEndMs())
                .setChampionSquadId(r.getChampionSquadId())
                .setChampionSquadName(r.getChampionSquadName())
                .setChampionMemberSummary(r.getChampionMemberSummary())
                .setChampionEmblemId(r.getChampionEmblemId())
                .setThirdPlaceSquadId(r.getThirdPlaceSquadId())
                .setThirdPlaceSquadName(r.getThirdPlaceSquadName())
                .setThirdPlaceEmblemId(r.getThirdPlaceEmblemId())
                .setFinalMvpPlayerId(r.getFinalMvpPlayerId())
                .setFinalMvpPlayerName(r.getFinalMvpPlayerName())
                .setFinalMvpScore(r.getFinalMvpScore())
                .setChampionHonorBits(r.getChampionHonorBits())
                .setWarmupSparEnabled(rule.getWarmupSparEnabled())
                .setPredictionEnabled(rule.getPredictionEnabled())
                .setLeylineBanEnabled(rule.getLeylineBanEnabled());
        try {
            for (MatchTournamentMemberRow m : MatchTournamentChampionMembersBlob.parseFrom(r.getChampionMembersBlob()).getMembersList()) {
                b.addChampionMembers(member(m));
            }
        } catch (InvalidProtocolBufferException undecodable) {
            // 名册坏了只少一份展示名单，冠军队名与名单摘要还在行上
            b.clearChampionMembers();
        }
        return b;
    }

    static TournamentMemberView member(MatchTournamentMemberRow m) {
        return TournamentMemberView.newBuilder()
                .setPlayerId(m.getPlayerId())
                .setPlayerName(m.getPlayerName())
                .setZoneId(m.getZoneId())
                .setRoleValue(m.getRole())
                .setStarterSlot(m.getStarterSlot())
                .setJoinedMs(m.getJoinedMs())
                .setClassId(m.getClassId())
                .setGender(m.getGender())
                .setAppearanceId(m.getAppearanceId())
                .build();
    }

    /** 助威数不在行上，由调用方按计数另填。 */
    static TournamentSquadView squad(MatchTournamentSquadRow r, List<MatchTournamentMemberRow> members) {
        return TournamentSquadView.newBuilder()
                .setSquadId(r.getSquadId())
                .setSeasonId(r.getSeasonId())
                .setName(r.getName())
                .setCaptainPlayerId(r.getCaptainPlayerId())
                .setStateValue(r.getState())
                .setMemberCount(r.getMemberCount())
                .setQualifierPoints(r.getQualifierPoints())
                .setQualifierPlayed(r.getQualifierPlayed())
                .setQualifierWins(r.getQualifierWins())
                .setQualifierLosses(r.getQualifierLosses())
                .setQualifierDraws(r.getQualifierDraws())
                .setSeedRank(r.getSeedRank())
                .setFinalRank(r.getFinalRank())
                .setRegisteredMs(r.getRegisteredMs())
                .setEmblemId(emblemOrDefault(r.getEmblemId()))
                .setHonorBits(r.getHonorBits())
                .addAllMembers(members.stream().map(TournamentViews::member).toList())
                .build();
    }

    /**
     * 淘汰赛期仍是已报名、却没有种子的队：对阵树在切淘汰赛时已经定了，它已经出局，只是分批扫尾还没排到它、没定名次。
     * 对外一律按出局处理，与一次切完时看到的一样。
     */
    static boolean awaitingRank(int stage, MatchTournamentSquadRow squad) {
        return stage == KNOCKOUT && squad.getState() == REGISTERED && squad.getSeedRank() == 0;
    }

    static TournamentSquadView squadInStage(int stage, MatchTournamentSquadRow squad, List<MatchTournamentMemberRow> members) {
        TournamentSquadView view = squad(squad, members);
        return awaitingRank(stage, squad)
                ? view.toBuilder().setState(TournamentSquadState.TOURNAMENT_SQUAD_STATE_ELIMINATED).build() : view;
    }

    /** 两边的预测人数与本人所选只有对阵树要，由调用方另填。 */
    TournamentMatchView match(MatchTournamentMatchRow m, Map<Long, MatchTournamentSquadRow> squads, List<Long> gameBattleIds) {
        boolean publicReplay = rule.getPublicKnockoutReplay() && m.getPhase() == PHASE_KNOCKOUT
                && (m.getBattleId() != 0L || !gameBattleIds.isEmpty())
                && (m.getState() == FINISHED || m.getWinsA() > 0 || m.getWinsB() > 0);
        TournamentMatchView.Builder v = TournamentMatchView.newBuilder()
                .setMatchId(m.getMatchId())
                .setSeasonId(m.getSeasonId())
                .setPhaseValue(m.getPhase())
                .setRoundIndex(m.getRoundIndex())
                .setSlotIndex(m.getSlotIndex())
                .setSquadAId(m.getSquadAId())
                .setSquadBId(m.getSquadBId())
                .setReadyA(m.getReadyA())
                .setReadyB(m.getReadyB())
                .setStateValue(m.getState())
                .setBattleId(m.getBattleId())
                .setWinnerSquadId(m.getWinnerSquadId())
                .setOutcomeValue(m.getOutcome())
                .setFeaturedSpectate(m.getFeaturedSpectate())
                .setScheduledStartMs(m.getScheduledStartMs())
                .setDeadlineMs(m.getDeadlineMs())
                .setFinishedMs(m.getFinishedMs())
                .setBestOf(Math.max(1, m.getBestOf()))
                .setCurrentGameIndex(Math.max(1, m.getCurrentGameIndex()))
                .setWinsA(m.getWinsA())
                .setWinsB(m.getWinsB())
                .setCurrentLeylineElementValue(m.getCurrentLeylineElement())
                .addAllLeylineSequence(TournamentRules.decodeLeylineSequence(m.getLeylineSequence()))
                .setIntermissionDeadlineMs(m.getIntermissionDeadlineMs())
                .setPublicReplayAvailable(publicReplay)
                .addAllGameBattleIds(gameBattleIds)
                .setIsThirdPlace(m.getIsThirdPlace())
                .setMvpPlayerId(m.getMvpPlayerId())
                .setMvpPlayerName(m.getMvpPlayerName())
                .setMvpSquadId(m.getMvpSquadId())
                .setMvpScore(m.getMvpScore())
                .setMvpDamage(m.getMvpDamage())
                .setMvpHealing(m.getMvpHealing())
                .setMvpControls(m.getMvpControls())
                .setBannedLeylineAValue(m.getBannedLeylineA())
                .setBannedLeylineBValue(m.getBannedLeylineB());
        MatchTournamentSquadRow a = squads.get(m.getSquadAId());
        if (a != null) {
            v.setSquadAName(a.getName()).setSquadASeed(a.getSeedRank()).setSquadAEmblemId(emblemOrDefault(a.getEmblemId()));
        }
        MatchTournamentSquadRow b = squads.get(m.getSquadBId());
        if (b != null) {
            v.setSquadBName(b.getName()).setSquadBSeed(b.getSeedRank()).setSquadBEmblemId(emblemOrDefault(b.getEmblemId()));
        }
        return v.build();
    }

    static TournamentPlayerRewardView reward(MatchTournamentRewardRow r) {
        TournamentPlayerRewardView.Builder b = TournamentPlayerRewardView.newBuilder()
                .setRewardId(r.getRewardId())
                .setSeasonId(r.getSeasonId())
                .setTierKindValue(r.getTierKind())
                .setTierId(r.getTierId())
                .setFinalRank(r.getFinalRank())
                .setGoldAmount(r.getGoldAmount())
                .setTitleCode(r.getTitleCode())
                .setBadgeCode(r.getBadgeCode())
                .setDeliveryStateValue(r.getDeliveryState())
                .setMailId(r.getMailId())
                .setClaimedMs(r.getClaimedMs());
        try {
            for (MailItem item : MailAttachments.parseFrom(r.getAttachments()).getItemsList()) {
                if (item.getConfigId() != 0 && item.getCount() != 0) {
                    b.addItems(TournamentRewardItem.newBuilder().setItemId(item.getConfigId()).setCount(item.getCount()));
                }
            }
        } catch (InvalidProtocolBufferException undecodable) {
            // 附件坏了只少一份明细，领取时发信那一步会报错
            b.clearItems();
        }
        return b.build();
    }
}
