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
import com.game.match.feature.pb.MatchRankedBattleRow;
import com.game.match.feature.pb.MatchRankedFeaturedBuildRow;
import com.game.match.feature.pb.MatchRankedPlayerPrefsRow;
import com.game.match.feature.pb.MatchRankedPlayerSeasonRow;
import com.game.match.feature.pb.MatchRankedRewardRow;
import com.game.match.feature.pb.MatchRankedRivalryRow;
import com.game.match.feature.pb.MatchRankedSeasonRow;
import com.game.match.feature.pb.MatchTournamentCheerRow;
import com.game.match.feature.pb.MatchTournamentInviteRow;
import com.game.match.feature.pb.MatchTournamentMatchGameRow;
import com.game.match.feature.pb.MatchTournamentMatchRow;
import com.game.match.feature.pb.MatchTournamentMemberRow;
import com.game.match.feature.pb.MatchTournamentPredictionRow;
import com.game.match.feature.pb.MatchTournamentRewardRow;
import com.game.match.feature.pb.MatchTournamentSeasonRow;
import com.game.match.feature.pb.MatchTournamentSquadRow;
import com.game.match.feature.pb.MatchTacticalPuzzleClearRow;
import com.game.match.feature.pb.MatchTacticalPuzzleRow;
import com.game.match.feature.pb.MatchTrialChallengeCardRow;
import com.game.pbmysql.PbMysql;
import com.google.protobuf.Message;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import javax.sql.DataSource;

/** 战报回放、战斗剧本与论剑排位 10 张权威表的 pbmysql 登记与同步。 */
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
    public static final String TOURNAMENT_SEASON = "match_tournament_season";
    public static final String TOURNAMENT_SQUAD = "match_tournament_squad";
    public static final String TOURNAMENT_MEMBER = "match_tournament_member";
    public static final String TOURNAMENT_INVITE = "match_tournament_invite";
    public static final String TOURNAMENT_MATCH = "match_tournament_match";
    public static final String TOURNAMENT_MATCH_GAME = "match_tournament_match_game";
    public static final String TOURNAMENT_CHEER = "match_tournament_cheer";
    public static final String TOURNAMENT_REWARD = "match_tournament_reward";
    public static final String TOURNAMENT_PREDICTION = "match_tournament_prediction";
    public static final String JIANGHU_DUEL_INVITATION = "match_jianghu_duel_invitation";
    public static final String JIANGHU_DUEL_COOLDOWN = "match_jianghu_duel_cooldown";
    public static final String GRUDGE_RELATION = "match_grudge_relation";
    public static final String GRUDGE_LOG = "match_grudge_log";
    public static final String GRUDGE_APPLIED = "match_grudge_applied";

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
            MatchTournamentSeasonRow.getDefaultInstance(),
            MatchTournamentSquadRow.getDefaultInstance(),
            MatchTournamentMemberRow.getDefaultInstance(),
            MatchTournamentInviteRow.getDefaultInstance(),
            MatchTournamentMatchRow.getDefaultInstance(),
            MatchTournamentMatchGameRow.getDefaultInstance(),
            MatchTournamentCheerRow.getDefaultInstance(),
            MatchTournamentRewardRow.getDefaultInstance(),
            MatchTournamentPredictionRow.getDefaultInstance(),
            MatchJianghuDuelInvitationRow.getDefaultInstance(),
            MatchJianghuDuelCooldownRow.getDefaultInstance(),
            MatchGrudgeRelationRow.getDefaultInstance(),
            MatchGrudgeLogRow.getDefaultInstance(),
            MatchGrudgeAppliedRow.getDefaultInstance());

    @FunctionalInterface
    public interface SchemaSync {
        void sync(DataSource dataSource) throws SQLException;
    }

    static final Duration SCHEMA_SYNC_TIMEOUT = Duration.ofMinutes(2);
    public static final SchemaSync PBMYSQL = ds -> sync(ds, SCHEMA_SYNC_TIMEOUT);

    private MatchFeatureTables() {
    }

    public static PbMysql registry() {
        PbMysql db = new PbMysql();
        for (Message prototype : PROTOTYPES) {
            db.register(prototype);
        }
        return db;
    }

    public static PbMysql sync(DataSource dataSource, Duration networkTimeout) throws SQLException {
        PbMysql db = registry();
        try (Connection c = dataSource.getConnection()) {
            c.setAutoCommit(true);
            int old = c.getNetworkTimeout();
            c.setNetworkTimeout(Runnable::run, (int) networkTimeout.toMillis());
            try {
                db.syncAll(c);
            } finally {
                if (!c.isClosed()) {
                    c.setNetworkTimeout(Runnable::run, old);
                }
            }
        }
        return db;
    }
}
