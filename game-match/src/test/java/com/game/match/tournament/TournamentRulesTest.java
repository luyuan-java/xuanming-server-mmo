package com.game.match.tournament;

import static com.game.proto.TournamentLeylineElement.TOURNAMENT_LEYLINE_FIRE;
import static com.game.proto.TournamentLeylineElement.TOURNAMENT_LEYLINE_METAL;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.game.match.feature.pb.MatchTournamentSquadRow;
import com.game.match.tournament.TournamentRules.KnockoutTieMetrics;
import com.game.proto.BattlePetSettlementData;
import com.game.proto.BattleSettlementData;
import com.game.proto.TournamentLeylineElement;
import com.game.proto.contracts.kafka.BattleResultEvent;
import com.game.proto.mail.MailAttachments;
import com.game.proto.match.TournamentRewardTierKind;
import com.game.table.TournamentRewardTable;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

/** 赛事的纯规则与配表校验，向量与 Go 版 {@code internal/tournament/rules_test.go} 相同。 */
class TournamentRulesTest {

    private static final long REGISTRATION_START_MS = 1_800_000_000_000L;
    private static final long DAY_MS = 86_400_000L;

    @Test
    void 队名去首尾空白_同名不分大小写与空格_太短太长与控制字符不收() {
        assertThat(TournamentRules.normalizeSquadName("  青云 剑派  ")).contains(new TournamentRules.NormalizedName("青云 剑派", "青云剑派"));
        assertThat(TournamentRules.normalizeSquadName("TeamOne").orElseThrow().norm())
                .isEqualTo(TournamentRules.normalizeSquadName("team one").orElseThrow().norm());
        for (String bad : List.of("A", "一二三四五六七八九十甲乙丙", "青云\n派", "  a  ")) {
            assertThat(TournamentRules.normalizeSquadName(bad)).as(bad).isEmpty();
        }
    }

    @Test
    void 对阵树规模_种子对位与落败名次() {
        int[][] sizes = {{0, 16, 0}, {1, 16, 0}, {2, 16, 2}, {3, 16, 4}, {4, 16, 4}, {5, 16, 8}, {8, 16, 8}, {9, 16, 16}, {32, 16, 16}, {16, 8, 8}};
        for (int[] c : sizes) {
            assertThat(TournamentRules.knockoutBracketSize(c[0], c[1])).as(Arrays.toString(c)).isEqualTo(c[2]);
        }
        assertThat(TournamentRules.seedPairs(8)).isDeepEqualTo(new int[][] {{1, 8}, {4, 5}, {2, 7}, {3, 6}});
        assertThat(TournamentRules.totalKnockoutRounds(8)).isEqualTo(3);
        assertThat(TournamentRules.totalKnockoutRounds(16)).isEqualTo(4);
        assertThat(TournamentRules.rankForEliminatedRound(16, 1)).isEqualTo(9);
        assertThat(TournamentRules.rankForEliminatedRound(16, 2)).isEqualTo(5);
        assertThat(TournamentRules.rankForEliminatedRound(16, 3)).isEqualTo(3);
        assertThat(TournamentRules.rankForEliminatedRound(16, 4)).isEqualTo(2);
        assertThat(TournamentRules.rankForEliminatedRound(2, 1)).isEqualTo(2);
        assertThat(TournamentRules.finalRankWithoutKnockout(0, 1)).isZero();
        assertThat(TournamentRules.finalRankWithoutKnockout(16, 17)).isEqualTo(17);
        assertThat(TournamentRules.finalRankWithoutKnockout(16, 0)).isZero();
    }

    @Test
    void 名次序键_积分胜场平局降序再按报名先后_越界都有界() {
        long day42 = REGISTRATION_START_MS + 42 * DAY_MS;
        Map<Long, Long> keys = Map.of(
                9L, key(9, 3, 0, REGISTRATION_START_MS + 5_000),
                3L, key(9, 3, 0, REGISTRATION_START_MS + 5_000),
                7L, key(9, 2, 3, REGISTRATION_START_MS + 1),
                1L, key(10, 3, 1, REGISTRATION_START_MS + 900_000),
                4L, key(9, 2, 3, REGISTRATION_START_MS),
                5L, key(0, 0, 0, day42),
                2L, key(0, 0, 0, REGISTRATION_START_MS - 1),
                8L, key(300, 0, 0, REGISTRATION_START_MS + 2),
                6L, key(9, 3, 0, REGISTRATION_START_MS + 4_999));
        assertThat(ordered(keys)).containsExactly(8L, 1L, 6L, 3L, 9L, 4L, 7L, 2L, 5L);
    }

    private static long key(int points, int wins, int draws, long registeredMs) {
        return TournamentRules.standingsKey(points, wins, draws, registeredMs, REGISTRATION_START_MS);
    }

    @Test
    void 问道榜序键_积分命中降序再按最后命中先后() {
        Map<Long, Long> keys = Map.of(
                5L, boardKey(6, 2, REGISTRATION_START_MS + 9_000),
                2L, boardKey(6, 2, REGISTRATION_START_MS + 9_000),
                9L, boardKey(6, 3, REGISTRATION_START_MS + 20_000),
                1L, boardKey(0, 0, 0),
                7L, boardKey(7, 1, REGISTRATION_START_MS + 50_000),
                3L, boardKey(6, 2, REGISTRATION_START_MS + 8_000),
                4L, boardKey(0, 0, 0));
        assertThat(ordered(keys)).containsExactly(7L, 9L, 3L, 2L, 5L, 1L, 4L);
    }

    private static long boardKey(int points, int hits, long lastHitMs) {
        return TournamentRules.predictionBoardKey(points, hits, lastHitMs, REGISTRATION_START_MS);
    }

    /** 与库里的索引同序：键按无符号升序，同键再按号升序。 */
    private static List<Long> ordered(Map<Long, Long> keys) {
        return keys.entrySet().stream().sorted(Map.Entry.<Long, Long>comparingByValue(Long::compareUnsigned)
                .thenComparing(Map.Entry.comparingByKey())).map(Map.Entry::getKey).toList();
    }

    @Test
    void 淘汰赛平局_依次比存活数剩余气血种子队号() {
        assertThat(TournamentRules.resolveKnockoutDrawWinner(tie(1, 1, 2, 15_000), tie(2, 8, 3, 12_000))).isEqualTo(1);
        assertThat(TournamentRules.resolveKnockoutDrawWinner(tie(1, 8, 2, 15_000), tie(2, 1, 2, 14_999))).isZero();
        assertThat(TournamentRules.resolveKnockoutDrawWinner(tie(1, 4, 2, 10_000), tie(2, 2, 2, 10_000))).isEqualTo(1);
        assertThat(TournamentRules.resolveKnockoutDrawWinner(tie(1, 0, 2, 10_000), tie(2, 0, 2, 10_000))).isZero();
    }

    private static KnockoutTieMetrics tie(long squadId, int seed, int units, long bps) {
        return new KnockoutTieMetrics(squadId, seed, units, bps);
    }

    @Test
    void 平局指标_宠物也算存活_气血比百分比不比数值() {
        MatchTournamentSquadRow squad = MatchTournamentSquadRow.newBuilder().setSquadId(1L).setSeedRank(2).build();
        BattleResultEvent units = BattleResultEvent.newBuilder()
                .addSettlements(side(0, 500, 1_000).addPets(BattlePetSettlementData.newBuilder().setIsDead(true).setMaxHealth(500)))
                .addSettlements(side(1, 300, 1_000).addPets(BattlePetSettlementData.newBuilder().setHealth(200).setMaxHealth(500)))
                .build();
        assertThat(TournamentResults.tieMetrics(units, 0, squad).survivingUnits()).isEqualTo(1);
        assertThat(TournamentResults.tieMetrics(units, 1, squad).survivingUnits()).isEqualTo(2);

        BattleResultEvent health = BattleResultEvent.newBuilder()
                .addSettlements(side(0, 2_500, 8_000).addPets(BattlePetSettlementData.newBuilder().setHealth(500).setMaxHealth(2_000)))
                .addSettlements(side(1, 700, 800).addPets(BattlePetSettlementData.newBuilder().setHealth(200).setMaxHealth(200)))
                .build();
        assertThat(TournamentResults.tieMetrics(health, 0, squad)).isEqualTo(new KnockoutTieMetrics(1L, 2, 2, 5_625));
        assertThat(TournamentResults.tieMetrics(health, 1, squad).remainingHpBpsSum()).isEqualTo(18_750);
    }

    private static BattleSettlementData.Builder side(int team, long health, long max) {
        return BattleSettlementData.newBuilder().setPlayerId(team + 1L).setPlayerTeamIndex(team).setHealth(health).setMaxHealth(max);
    }

    @Test
    void 四强起三局两胜_灵脉不重复且避开禁选_编解码往返() {
        assertThat(TournamentRules.bestOfForKnockout(16, 1, true)).isEqualTo(1);
        assertThat(TournamentRules.bestOfForKnockout(16, 2, true)).isEqualTo(1);
        assertThat(TournamentRules.bestOfForKnockout(16, 3, true)).isEqualTo(3);
        assertThat(TournamentRules.bestOfForKnockout(16, 4, true)).isEqualTo(3);
        assertThat(TournamentRules.bestOfForKnockout(16, 4, false)).isEqualTo(1);
        assertThat(TournamentRules.bestOfForKnockout(2, 1, true)).isEqualTo(3);

        List<TournamentLeylineElement> drawn = TournamentRules.drawLeylines(1, 900_123L, 3);
        assertThat(drawn).hasSize(3).doesNotHaveDuplicates().isEqualTo(TournamentRules.drawLeylines(1, 900_123L, 3));
        assertThat(TournamentRules.decodeLeylineSequence(TournamentRules.encodeLeylineSequence(drawn))).isEqualTo(drawn);
        assertThat(TournamentRules.drawLeylines(1, 900_123L, 1)).isEmpty();
        List<TournamentLeylineElement> banned =
                TournamentRules.drawLeylinesWithBans(1, 900_123L, 3, TOURNAMENT_LEYLINE_METAL, TOURNAMENT_LEYLINE_FIRE);
        assertThat(banned).hasSize(3).doesNotHaveDuplicates().doesNotContain(TOURNAMENT_LEYLINE_METAL, TOURNAMENT_LEYLINE_FIRE);

        List<Long> lineup = List.of(101L, 202L, -3L);
        assertThat(TournamentRules.decodeLineup(TournamentRules.encodeLineup(lineup))).isEqualTo(lineup);
        assertThat(TournamentRules.decodeLineup(new byte[] {1, 2, 3})).isEmpty();
    }

    @Test
    void 有最价值道友_荣誉位_名局标签与预测权重() {
        TournamentRules.MatchMvpResult mvp = TournamentRules.computeMatchMvp(List.of(
                BattleSettlementData.newBuilder().setPlayerId(1_001L).setTotalDamageDealt(10_000).setTotalControlsLanded(1).build(),
                BattleSettlementData.newBuilder().setPlayerId(1_002L).setTotalDamageDealt(4_000).setTotalHealingDone(8_000).setTotalControlsLanded(2).build(),
                BattleSettlementData.newBuilder().setPlayerId(2_001L).setPlayerTeamIndex(1).setTotalDamageDealt(20_000).setIsDead(true).build()), 0)
                .orElseThrow();
        assertThat(mvp.playerId()).isEqualTo(1_002L);
        assertThat(mvp.score()).isEqualTo(560);
        assertThat(TournamentRules.computeMatchMvp(List.of(), 0)).isEmpty();

        int qualifier = TournamentRules.computeQualifierHonorBits(0, 3, 3, 0, 2);
        assertThat(qualifier).isEqualTo(TournamentRules.HONOR_BIT_DEBUT | TournamentRules.HONOR_BIT_STREAK | TournamentRules.HONOR_BIT_UNBEATEN);
        assertThat(TournamentRules.computeQualifierHonorBits(qualifier, 4, 3, 1, 2)).isEqualTo(qualifier);
        int comeback = TournamentRules.computeKnockoutSeriesHonorBits(0, 3, 2, 1, false);
        assertThat(comeback).isEqualTo(TournamentRules.HONOR_BIT_COMEBACK);
        assertThat(TournamentRules.computeKnockoutSeriesHonorBits(comeback, 3, 2, 0, true))
                .isEqualTo(TournamentRules.HONOR_BIT_COMEBACK | TournamentRules.HONOR_BIT_SWEEP | TournamentRules.HONOR_BIT_CHAMPION);

        assertThat(TournamentRules.classifyHighlightTag(false, 2, 2, 3, 2, 0)).isEqualTo(new TournamentRules.HighlightClass(1, 0));
        assertThat(TournamentRules.classifyHighlightTag(false, 1, 2, 3, 2, 1)).isEqualTo(new TournamentRules.HighlightClass(2, 1));
        assertThat(TournamentRules.classifyHighlightTag(true, 2, 2, 3, 2, 0)).isEqualTo(new TournamentRules.HighlightClass(3, 2));
        assertThat(TournamentRules.classifyHighlightTag(false, 1, 2, 1, 1, 0)).isEqualTo(new TournamentRules.HighlightClass(4, 3));

        assertThat(IntStream.rangeClosed(1, 4).map(round -> TournamentRules.predictionWeightForRound(16, round, false)).toArray())
                .containsExactly(1, 2, 3, 5);
        assertThat(TournamentRules.predictionWeightForRound(16, 4, true)).isEqualTo(3);
        assertThat(TournamentRules.normalizeEmblemId(0)).contains(TournamentRules.DEFAULT_EMBLEM_ID);
        assertThat(TournamentRules.normalizeEmblemId(8)).contains(8);
        assertThat(TournamentRules.normalizeEmblemId(9)).isEmpty();
        assertThat(TournamentRules.isValidSpectateCheerPhrase(0) || TournamentRules.isValidSpectateCheerPhrase(7)
                || TournamentRules.isValidSpectateCheerSide(2)).isFalse();
    }

    // ---- 配表 ----

    @Test
    void 名次奖按最终名次与完赛场次取档() {
        assertThat(kindFor(1, 6)).isEqualTo(TournamentRewardTierKind.TOURNAMENT_REWARD_TIER_CHAMPION);
        assertThat(kindFor(3, 6)).isEqualTo(TournamentRewardTierKind.TOURNAMENT_REWARD_TIER_THIRD_PLACE);
        assertThat(kindFor(4, 6)).isEqualTo(TournamentRewardTierKind.TOURNAMENT_REWARD_TIER_TOP4);
        assertThat(kindFor(25, 2)).isEqualTo(TournamentRewardTierKind.TOURNAMENT_REWARD_TIER_PARTICIPANT);
        assertThat(kindFor(25, 1)).isNull();
    }

    private static TournamentRewardTierKind kindFor(int finalRank, int played) {
        return TournamentFixture.TABLES.rewardForPlacement(finalRank, played)
                .map(tier -> TournamentRewardTierKind.forNumber(tier.getTierKind())).orElse(null);
    }

    @Test
    void 奖励邮件只下发文本令牌_银两一律绑定_档位视图不带中文() throws Exception {
        TournamentRewardTable champion = TournamentFixture.TABLES.rewardForPlacement(1, 6).orElseThrow();
        assertThat(TournamentTables.mailTitleToken(champion)).isEqualTo("@@i18n:tbl:TournamentReward:" + champion.getId() + ":mail_title");
        assertThat(TournamentTables.mailBodyToken(champion)).isEqualTo("@@i18n:tbl:TournamentReward:" + champion.getId() + ":mail_body");
        MailAttachments attachments = TournamentTables.buildMailAttachments(champion);
        assertThat(attachments.getCurrenciesList()).isNotEmpty()
                .allMatch(currency -> currency.getCurrencyType() == TournamentTables.GOLD_CURRENCY_TYPE);
        assertThat(TournamentFixture.TABLES.rewardTierViews()).hasSize(9)
                .allMatch(view -> (view.getTitleCode() + view.getBadgeCode()).codePoints().noneMatch(Character::isIdeographic));
    }

    @Test
    void 海选打满的积分放不进名次序键就拒绝启动() {
        assertThat(TournamentFixture.tables(rule -> rule.setQualifierMaxMatches(85)).rule().getQualifierMaxMatches()).isEqualTo(85);
        assertThatThrownBy(() -> TournamentFixture.tables(rule -> rule.setQualifierMaxMatches(86))).isInstanceOf(IllegalStateException.class);
    }

    // ---- 对阵树里的次序 ----

    @Test
    void 榜首几支先排已定冠亚军_再排还在打的_再排已出局的() {
        assertThat(bracketOrder(
                squad(11, TournamentSql.ELIMINATED, 5, 5), squad(12, TournamentSql.REGISTERED, 4, 0), squad(13, TournamentSql.REGISTERED, 1, 0),
                squad(14, TournamentSql.ELIMINATED, 9, 9), squad(15, TournamentSql.ELIMINATED, 0, 0), squad(16, TournamentSql.REGISTERED, 2, 0)))
                .containsExactly(13L, 16L, 12L, 11L, 14L, 15L);
        // 决赛先于季军战打完：季军战双方排在冠亚军之后
        assertThat(bracketOrder(
                squad(21, TournamentSql.REGISTERED, 3, 0), squad(22, TournamentSql.ELIMINATED, 2, 2), squad(23, TournamentSql.CHAMPION, 1, 1),
                squad(24, TournamentSql.REGISTERED, 4, 0), squad(25, TournamentSql.ELIMINATED, 5, 5)))
                .containsExactly(23L, 22L, 21L, 24L, 25L);
        // 季军战先于决赛打完：决赛双方仍在榜首
        assertThat(bracketOrder(
                squad(31, TournamentSql.ELIMINATED, 3, 3), squad(32, TournamentSql.REGISTERED, 2, 0), squad(33, TournamentSql.ELIMINATED, 4, 4),
                squad(34, TournamentSql.REGISTERED, 1, 0)))
                .containsExactly(34L, 32L, 31L, 33L);
    }

    private static MatchTournamentSquadRow squad(long id, int state, int seed, int finalRank) {
        return MatchTournamentSquadRow.newBuilder().setSquadId(id).setState(state).setSeedRank(seed).setFinalRank(finalRank).build();
    }

    private static List<Long> bracketOrder(MatchTournamentSquadRow... squads) {
        return Arrays.stream(squads).sorted(TournamentReads.BRACKET_ORDER).map(MatchTournamentSquadRow::getSquadId).toList();
    }
}
