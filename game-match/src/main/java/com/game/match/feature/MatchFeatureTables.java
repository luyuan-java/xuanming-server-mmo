package com.game.match.feature;

import com.game.match.feature.pb.MatchBattleReportRow;
import com.game.match.feature.pb.MatchBattleScriptLoadoutRow;
import com.game.match.feature.pb.MatchBattleScriptReviewRow;
import com.game.match.feature.pb.MatchBattleScriptRow;
import com.game.match.feature.pb.MatchGrudgeAppliedRow;
import com.game.match.feature.pb.MatchGrudgeLogRow;
import com.game.match.feature.pb.MatchGrudgeRelationRow;
import com.game.match.feature.pb.MatchJianghuDuelCooldownRow;
import com.game.match.feature.pb.MatchJianghuDuelInvitationRow;
import com.game.match.feature.pb.MatchPlayerBattleReportRow;
import com.game.match.feature.pb.MatchRankedAdmissionGateRow;
import com.game.match.feature.pb.MatchRankedBattleRow;
import com.game.match.feature.pb.MatchRankedFeaturedBuildRow;
import com.game.match.feature.pb.MatchRankedPlayerPrefsRow;
import com.game.match.feature.pb.MatchRankedPlayerSeasonRow;
import com.game.match.feature.pb.MatchRankedRewardRow;
import com.game.match.feature.pb.MatchRankedRivalryRow;
import com.game.match.feature.pb.MatchRankedSeasonRow;
import com.game.match.feature.pb.MatchRankedUnsettledRow;
import com.game.match.feature.pb.MatchTournamentCheerRow;
import com.game.match.feature.pb.MatchTournamentGateRow;
import com.game.match.feature.pb.MatchTournamentInviteRow;
import com.game.match.feature.pb.MatchTournamentMatchGameRow;
import com.game.match.feature.pb.MatchTournamentMatchRow;
import com.game.match.feature.pb.MatchTournamentMemberRow;
import com.game.match.feature.pb.MatchTournamentPredictionRow;
import com.game.match.feature.pb.MatchTournamentPredictorRow;
import com.game.match.feature.pb.MatchTournamentRewardRow;
import com.game.match.feature.pb.MatchTournamentSeasonRow;
import com.game.match.feature.pb.MatchTournamentSquadRow;
import com.game.match.feature.pb.MatchTournamentTallyRow;
import com.game.match.feature.pb.MatchTacticalPuzzleClearRow;
import com.game.match.feature.pb.MatchTacticalPuzzleRow;
import com.game.match.feature.pb.MatchTrialChallengeCardRow;
import com.game.pbmysql.PbMysql;
import com.game.pbmysql.TableOption;
import com.game.pbmysql.TidbLayout;
import com.google.protobuf.Message;
import java.util.List;
import java.util.Map;

/** 战报回放、战斗剧本、论剑排位、锦标赛、生死状与江湖恩怨各表的登记；并进 {@link com.game.match.MatchTables} 统一迁移与核对。 */
public final class MatchFeatureTables {

    public static final String BATTLE_REPORT = "match_battle_report";
    public static final String PLAYER_BATTLE_REPORT = "match_player_battle_report";
    public static final String TRIAL_CHALLENGE_CARD = "match_trial_challenge_card";
    public static final String TACTICAL_PUZZLE = "match_tactical_puzzle";
    public static final String TACTICAL_PUZZLE_CLEAR = "match_tactical_puzzle_clear";
    public static final String BATTLE_SCRIPT = "match_battle_script";
    public static final String BATTLE_SCRIPT_REVIEW = "match_battle_script_review";
    public static final String BATTLE_SCRIPT_LOADOUT = "match_battle_script_loadout";
    public static final String RANKED_SEASON = "match_ranked_season";
    public static final String RANKED_PLAYER_PREFS = "match_ranked_player_prefs";
    public static final String RANKED_PLAYER_SEASON = "match_ranked_player_season";
    public static final String RANKED_REWARD = "match_ranked_reward";
    public static final String RANKED_BATTLE = "match_ranked_battle";
    public static final String RANKED_RIVALRY = "match_ranked_rivalry";
    public static final String RANKED_FEATURED_BUILD = "match_ranked_featured_build";
    public static final String RANKED_UNSETTLED = "match_ranked_unsettled";
    public static final String RANKED_ADMISSION_GATE = "match_ranked_admission_gate";
    public static final String TOURNAMENT_SEASON = "match_tournament_season";
    public static final String TOURNAMENT_SQUAD = "match_tournament_squad";
    public static final String TOURNAMENT_MEMBER = "match_tournament_member";
    public static final String TOURNAMENT_INVITE = "match_tournament_invite";
    public static final String TOURNAMENT_MATCH = "match_tournament_match";
    public static final String TOURNAMENT_MATCH_GAME = "match_tournament_match_game";
    public static final String TOURNAMENT_CHEER = "match_tournament_cheer";
    public static final String TOURNAMENT_REWARD = "match_tournament_reward";
    public static final String TOURNAMENT_PREDICTION = "match_tournament_prediction";
    public static final String TOURNAMENT_TALLY = "match_tournament_tally";
    public static final String TOURNAMENT_GATE = "match_tournament_gate";
    public static final String TOURNAMENT_PREDICTOR = "match_tournament_predictor";
    public static final String JIANGHU_DUEL_INVITATION = "match_jianghu_duel_invitation";
    public static final String JIANGHU_DUEL_COOLDOWN = "match_jianghu_duel_cooldown";
    public static final String GRUDGE_RELATION = "match_grudge_relation";
    public static final String GRUDGE_LOG = "match_grudge_log";
    public static final String GRUDGE_APPLIED = "match_grudge_applied";

    /** 论剑成局闸有几条。条号是主键；新旧进程条数不同，停招就关不全，滚动更新期间改不得。 */
    public static final int RANKED_ADMISSION_STRIPES = 256;
    /** 赛事热点计数（助威、预测）拆成几片。片号是主键首列，撤回要落回原来那一片，所以上线后改不了。 */
    public static final int TOURNAMENT_TALLY_SHARDS = 64;
    /** 赛事每种闸有几条。条号是主键首列；新旧进程条数不同就锁不到同一条，滚动更新期间改不得。 */
    public static final int TOURNAMENT_GATE_STRIPES = 256;

    public static final List<Message> PROTOTYPES = List.of(
            MatchBattleReportRow.getDefaultInstance(),
            MatchPlayerBattleReportRow.getDefaultInstance(),
            MatchTrialChallengeCardRow.getDefaultInstance(),
            MatchTacticalPuzzleRow.getDefaultInstance(),
            MatchTacticalPuzzleClearRow.getDefaultInstance(),
            MatchBattleScriptRow.getDefaultInstance(),
            MatchBattleScriptReviewRow.getDefaultInstance(),
            MatchBattleScriptLoadoutRow.getDefaultInstance(),
            MatchRankedSeasonRow.getDefaultInstance(),
            MatchRankedPlayerPrefsRow.getDefaultInstance(),
            MatchRankedPlayerSeasonRow.getDefaultInstance(),
            MatchRankedRewardRow.getDefaultInstance(),
            MatchRankedBattleRow.getDefaultInstance(),
            MatchRankedRivalryRow.getDefaultInstance(),
            MatchRankedFeaturedBuildRow.getDefaultInstance(),
            MatchRankedUnsettledRow.getDefaultInstance(),
            MatchRankedAdmissionGateRow.getDefaultInstance(),
            MatchTournamentSeasonRow.getDefaultInstance(),
            MatchTournamentSquadRow.getDefaultInstance(),
            MatchTournamentMemberRow.getDefaultInstance(),
            MatchTournamentInviteRow.getDefaultInstance(),
            MatchTournamentMatchRow.getDefaultInstance(),
            MatchTournamentMatchGameRow.getDefaultInstance(),
            MatchTournamentCheerRow.getDefaultInstance(),
            MatchTournamentRewardRow.getDefaultInstance(),
            MatchTournamentPredictionRow.getDefaultInstance(),
            MatchTournamentTallyRow.getDefaultInstance(),
            MatchTournamentGateRow.getDefaultInstance(),
            MatchTournamentPredictorRow.getDefaultInstance(),
            MatchJianghuDuelInvitationRow.getDefaultInstance(),
            MatchJianghuDuelCooldownRow.getDefaultInstance(),
            MatchGrudgeRelationRow.getDefaultInstance(),
            MatchGrudgeLogRow.getDefaultInstance(),
            MatchGrudgeAppliedRow.getDefaultInstance());

    /** TiDB 上预切、不许合并的表，为什么是这几张见 {@link com.game.match.MatchTables}。 */
    private static final Map<Class<? extends Message>, TableOption> PRESPLIT = Map.of(
            MatchBattleReportRow.class, TableOption.withTiDBPresplit(TidbLayout.scatteredIdCuts()),
            MatchPlayerBattleReportRow.class, TableOption.withTiDBPresplit(TidbLayout.scatteredIdCuts()),
            MatchRankedUnsettledRow.class, TableOption.withTiDBPresplit(TidbLayout.scatteredIdCuts()),
            MatchRankedAdmissionGateRow.class, TableOption.withTiDBPresplit(TidbLayout.shardCuts(RANKED_ADMISSION_STRIPES)),
            MatchTournamentTallyRow.class, TableOption.withTiDBPresplit(TidbLayout.shardCuts(TOURNAMENT_TALLY_SHARDS)),
            MatchTournamentGateRow.class, TableOption.withTiDBPresplit(TidbLayout.shardCuts(TOURNAMENT_GATE_STRIPES)));

    private MatchFeatureTables() {
    }

    public static PbMysql registry() {
        PbMysql db = new PbMysql();
        for (Message prototype : PROTOTYPES) {
            TableOption presplit = PRESPLIT.get(prototype.getClass());
            if (presplit == null) {
                db.register(prototype);
            } else {
                db.register(prototype, presplit);
            }
        }
        return db;
    }
}
