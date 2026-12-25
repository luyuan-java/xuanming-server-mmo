package com.game.match.tournament;

import com.game.localization.ServerTextIds;
import com.game.proto.common.base.CurrencyType;
import com.game.proto.mail.MailAttachments;
import com.game.proto.mail.MailCurrency;
import com.game.proto.mail.MailItem;
import com.game.proto.match.TournamentRewardItem;
import com.game.proto.match.TournamentRewardTierKind;
import com.game.proto.match.TournamentRewardTierView;
import com.game.table.ConfigTables;
import com.game.table.TournamentRewardTable;
import com.game.table.TournamentRuleTable;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/** 全服赛季战队锦标赛《群仙问道赛》V1 配表只读视图（{@code TournamentRule} id=1 + {@code TournamentReward} 全部档位）。 */
public final class TournamentTables {

    // 锦标赛名次/助威/竞猜银两奖励一律发放不可交易绑定银两（3），严禁误发付费灵石（1）。
    public static final int GOLD_CURRENCY_TYPE = CurrencyType.CURRENCY_TYPE_BIND_GOLD_VALUE;
    public static final int DEFAULT_RULE_ID = 1;
    public static final int MAX_MAIL_TITLE_CHARS = 128;
    public static final int MAX_MAIL_BODY_CHARS = 4096;
    private static final String REWARD_TABLE = "TournamentReward";

    private final TournamentRuleTable rule;
    private final List<TournamentRewardTable> orderedRewards;
    private final List<TournamentRewardTierView> rewardTierViews;

    private TournamentTables(TournamentRuleTable rule,
                             List<TournamentRewardTable> orderedRewards,
                             List<TournamentRewardTierView> rewardTierViews) {
        this.rule = rule;
        this.orderedRewards = orderedRewards;
        this.rewardTierViews = rewardTierViews;
    }

    public static TournamentTables from(ConfigTables config) {
        Objects.requireNonNull(config, "config");
        TournamentRuleTable rule = config.tournamentRule().find(DEFAULT_RULE_ID)
                .orElseThrow(() -> new IllegalStateException("TournamentRule row id=1 is missing"));
        validateRule(rule);
        List<TournamentRewardTable> sorted = config.tournamentReward().all().stream()
                .sorted(Comparator.comparingInt(TournamentRewardTable::getId))
                .toList();
        Set<Integer> ids = new HashSet<>();
        List<TournamentRewardTierView> views = new ArrayList<>(sorted.size());
        for (TournamentRewardTable row : sorted) {
            validateRewardRow(row);
            if (!ids.add(row.getId())) {
                throw new IllegalStateException("duplicate TournamentReward id=" + row.getId());
            }
            views.add(toTierView(row));
        }
        return new TournamentTables(rule, sorted, List.copyOf(views));
    }

    private static void validateRewardRow(TournamentRewardTable row) {
        // 领奖邮件只下发指向这两格的令牌：配表空着，玩家就会收到一封没字的信
        if (row.getMailTitle().isEmpty() || row.getMailBody().isEmpty()) {
            throw new IllegalStateException("TournamentReward.mail_title and mail_body must not be empty: id=" + row.getId());
        }
        if (row.getMailTitle().length() > MAX_MAIL_TITLE_CHARS) {
            throw new IllegalStateException("TournamentReward.mail_title is longer than " + MAX_MAIL_TITLE_CHARS + ": id=" + row.getId());
        }
        if (row.getMailBody().length() > MAX_MAIL_BODY_CHARS) {
            throw new IllegalStateException("TournamentReward.mail_body is longer than " + MAX_MAIL_BODY_CHARS + ": id=" + row.getId());
        }
    }

    /** 结算时冻结进奖励行的领奖邮件标题：指向配表单元格的令牌，客户端按当前语种渲染；领奖重发读行里冻结的值。 */
    public static String mailTitleToken(TournamentRewardTable row) {
        return ServerTextIds.encodeTable(REWARD_TABLE, row.getId(), "mail_title");
    }

    public static String mailBodyToken(TournamentRewardTable row) {
        return ServerTextIds.encodeTable(REWARD_TABLE, row.getId(), "mail_body");
    }

    private static void validateRule(TournamentRuleTable rule) {
        if (rule.getBattleConfigId() <= 0) {
            throw new IllegalStateException("TournamentRule.battle_config_id must be positive");
        }
        int teamSize = rule.getBattleTeamSize();
        int rosterMax = rule.getRosterMaxSize();
        if (teamSize < 1 || teamSize > 5) {
            throw new IllegalStateException("TournamentRule.battle_team_size is out of range: " + teamSize);
        }
        if (rosterMax < teamSize || rosterMax > 7) {
            throw new IllegalStateException("TournamentRule.roster_max_size is out of range: " + rosterMax);
        }
        if (rule.getRegistrationDays() <= 0 || rule.getQualifierDays() <= 0
                || rule.getKnockoutDays() <= 0 || rule.getSettleDisplayDays() <= 0) {
            throw new IllegalStateException("all four TournamentRule stage lengths must be positive");
        }
        // 海选名次序键里积分、胜场、平局各占 8 位：打满场次也得放得下，否则不同战绩编成同一个键、排错名次
        long maxMatches = Integer.toUnsignedLong(rule.getQualifierMaxMatches());
        long perMatch = Math.max(Integer.toUnsignedLong(rule.getQualifierWinPoints()),
                Math.max(Integer.toUnsignedLong(rule.getQualifierDrawPoints()), Integer.toUnsignedLong(rule.getQualifierLossPoints())));
        if (maxMatches == 0 || maxMatches > 255 || maxMatches * perMatch > 255) {
            throw new IllegalStateException("TournamentRule.qualifier_max_matches=" + maxMatches + " with up to " + perMatch
                    + " points per match does not fit the 8 bits of the standings key");
        }
        if (rule.getKnockoutRoundTimeoutSeconds() <= 0) {
            throw new IllegalStateException("TournamentRule.knockout_round_timeout_seconds must be positive");
        }
        int maxTeams = rule.getKnockoutMaxTeams();
        if (maxTeams != 2 && maxTeams != 4 && maxTeams != 8 && maxTeams != 16) {
            throw new IllegalStateException("TournamentRule.knockout_max_teams must be 2, 4, 8 or 16: " + maxTeams);
        }
        if (Integer.compareUnsigned(rule.getSkillBanSlotsPerTeam(), 3) > 0) {
            throw new IllegalStateException("TournamentRule.skill_ban_slots_per_team is out of range: "
                    + Integer.toUnsignedString(rule.getSkillBanSlotsPerTeam()));
        }
    }

    public TournamentRuleTable rule() {
        return rule;
    }

    /** 命中几场才发神机竞猜礼；没配按 2 场。 */
    public int predictionMinHits() {
        return rule.getPredictionRewardMinHits() == 0 ? 2 : rule.getPredictionRewardMinHits();
    }

    /** 三局两胜局间换阵的时长；没配按 {@value TournamentRules#DEFAULT_INTERMISSION_SEC} 秒。 */
    public long intermissionMs() {
        return (rule.getIntermissionSeconds() > 0 ? rule.getIntermissionSeconds() : TournamentRules.DEFAULT_INTERMISSION_SEC) * 1000L;
    }

    public List<TournamentRewardTierView> rewardTierViews() {
        return rewardTierViews;
    }

    /** 返回名次对应的最高一档奖励；不在前 16 且完赛达标则返回参赛保底档。 */
    public Optional<TournamentRewardTable> rewardForPlacement(int finalRank, int qualifierPlayed) {
        if (finalRank == 3 && rule.getThirdPlaceMatchEnabled()) {
            for (TournamentRewardTable row : orderedRewards) {
                if (row.getTierKind() == TournamentRewardTierKind.TOURNAMENT_REWARD_TIER_THIRD_PLACE_VALUE) {
                    return Optional.of(row);
                }
            }
        }
        if (finalRank > 0) {
            for (TournamentRewardTable row : orderedRewards) {
                if (row.getTierKind() == TournamentRewardTierKind.TOURNAMENT_REWARD_TIER_THIRD_PLACE_VALUE
                        && !rule.getThirdPlaceMatchEnabled()) {
                    continue;
                }
                if (row.getMinRank() > 0 && finalRank >= row.getMinRank() && finalRank <= row.getMaxRank()) {
                    return Optional.of(row);
                }
            }
        }
        if (qualifierPlayed >= rule.getParticipationMinMatches()) {
            for (TournamentRewardTable row : orderedRewards) {
                if (row.getTierKind() == TournamentRewardTierKind.TOURNAMENT_REWARD_TIER_PARTICIPANT_VALUE) {
                    return Optional.of(row);
                }
            }
        }
        return Optional.empty();
    }

    /** 返回免费助威命中的纪念奖励档。 */
    public Optional<TournamentRewardTable> cheerReward() {
        for (TournamentRewardTable row : orderedRewards) {
            if (row.getTierKind() == TournamentRewardTierKind.TOURNAMENT_REWARD_TIER_CHEER_VALUE) {
                return Optional.of(row);
            }
        }
        return Optional.empty();
    }

    /** 返回神机竞猜命中达标的纪念奖励档（V3）。 */
    public Optional<TournamentRewardTable> predictionReward() {
        for (TournamentRewardTable row : orderedRewards) {
            if (row.getTierKind() == TournamentRewardTierKind.TOURNAMENT_REWARD_TIER_PREDICTION_VALUE) {
                return Optional.of(row);
            }
        }
        return Optional.empty();
    }

    /** 构造绑定银两与绑定物品邮件附件字节（与 Go 侧 BuildMailAttachments 同口径）。 */
    public static MailAttachments buildMailAttachments(TournamentRewardTable row) {
        MailAttachments.Builder att = MailAttachments.newBuilder();
        if (row.getGoldAmount() > 0L) {
            att.addCurrencies(MailCurrency.newBuilder()
                    .setCurrencyType(GOLD_CURRENCY_TYPE)
                    .setAmount(row.getGoldAmount())
                    .build());
        }
        int n = Math.min(row.getItemIdsCount(), row.getItemCountsCount());
        for (int i = 0; i < n; i++) {
            int itemId = row.getItemIds(i);
            int count = row.getItemCounts(i);
            if (itemId != 0 && count != 0) {
                att.addItems(MailItem.newBuilder().setConfigId(itemId).setCount(count).build());
            }
        }
        return att.build();
    }

    private static TournamentRewardTierView toTierView(TournamentRewardTable row) {
        TournamentRewardTierKind kind = TournamentRewardTierKind.forNumber(row.getTierKind());
        TournamentRewardTierView.Builder b = TournamentRewardTierView.newBuilder()
                .setTierId(row.getId())
                .setTierKind(kind == null ? TournamentRewardTierKind.TOURNAMENT_REWARD_TIER_UNSPECIFIED : kind)
                .setMinRank(row.getMinRank())
                .setMaxRank(row.getMaxRank())
                .setGoldAmount(row.getGoldAmount())
                .setTitleCode(row.getTitleCode())
                .setBadgeCode(row.getBadgeCode());
        int n = Math.min(row.getItemIdsCount(), row.getItemCountsCount());
        for (int i = 0; i < n; i++) {
            int itemId = row.getItemIds(i);
            int count = row.getItemCounts(i);
            if (itemId != 0 && count != 0) {
                b.addItems(TournamentRewardItem.newBuilder().setItemId(itemId).setCount(count).build());
            }
        }
        return b.build();
    }
}
