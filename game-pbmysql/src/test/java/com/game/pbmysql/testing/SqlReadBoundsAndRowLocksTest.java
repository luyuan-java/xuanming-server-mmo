package com.game.pbmysql.testing;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.pbmysql.testing.SourceSql.Call;
import com.game.pbmysql.testing.SourceSql.Member;
import com.game.pbmysql.testing.SourceSql.Statement;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Predicate;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * SQL 的四条规则，扫仓库里全部主代码（C++ 版 {@code tools/scripts/check_sql_read_bounds_and_row_locks.py}）。违反它们的代码在单测和本机上都是
 * 好的，人一多才出事，所以每写一条 SQL 都在这里核一次。每条的来由与好写法见 {@code docs/design/db-migrations.md}「读多少行、锁哪些行」。
 *
 * <ol>
 *   <li><b>聚合要有上界</b>：{@code COUNT / SUM / MIN / MAX / SELECT DISTINCT} 要把条件选中的行全部读完，行数随人数或时间涨的就越跑越慢。</li>
 *   <li><b>先查再插要排得上队</b>：锁一行不存在的行等于没锁，两个请求都查不到，就都往下插。</li>
 *   <li><b>别人也会锁的行，一条语句只锁一行</b>：TiDB 一条语句锁多行时不保证先后，会和按升序逐行锁的事务互等。</li>
 *   <li><b>「A 列或 B 列」拆成两条查</b>：一条索引接不住，库会读很多行再逐行丢，更新时还会把它们一起锁住。</li>
 * </ol>
 *
 * <p>红了怎么办：先照文档里的好写法改。确实没有问题的才登记，理由写明上界从哪来、靠哪一行真实存在的行（或哪个唯一键）排队，或者为什么没有
 * 别人逐行锁这批行、撞上了由谁整笔重做；「量小」「不会同时」不算理由。登记了却扫不到的，登记跟着删。
 *
 * <p>查不到、仍要靠评审的：{@link SourceSql} 认不出的两种写法；行数没有上界的普通读；没有索引给出次序的排序；没写 {@code LIMIT} 也没有一串键、
 * 却按二级索引改多行的；{@code OR} 里有一支不是等值的。
 */
class SqlReadBoundsAndRowLocksTest {

    /** 要读多少行有上界 → 「文件 方法（或字段）」。 */
    private static final Map<String, List<String>> JUDGED_AGGREGATES = Map.ofEntries(
            Map.entry("通用件自己拼的半条，条件由调用处给，在调用处判", List.of(
                    "PbMysql count",
                    "SourceSql rowStatement")),
            Map.entry("拼上去的尾巴固定带 LIMIT", List.of(
                    "ConsistencySqlPlans select",
                    "ListingSql COUNT_LISTINGS")),
            Map.entry("离线导出工具，只数一名玩家的", List.of(
                    "BundleMysqlReader countByDirection")),
            Map.entry("有效的全服邮件有条数上限，满了就拒发", List.of(
                    "MailStore send")),
            Map.entry("一张订单的收据", List.of(
                    "MockPaymentStore paymentFact")),
            Map.entry("运维手工触发的整区回档与快照先数人数，作业本身就要逐个处理这些人", List.of(
                    "PersistedPlayerMapper countInZones")),
            Map.entry("每 10 秒只问设了人数上限、还开着创角的区，行数就是这道上限管着的角色数；走 idx_player_zone 只读索引", List.of(
                    "PlayerMapper countByZones")),
            Map.entry("一个赛季的来源固定 64 片", List.of(
                    "RatingRankOutbox rankedSeasonDrained",
                    "RatingRankOutbox stopRankedSeasonSource")),
            Map.entry("只读主键或唯一键的端点，一端一行", List.of(
                    "RecommendStore ID_RANGE",
                    "SqlWriterSlotCatalog maxBootSeq")));

    /** 查不到的时候靠什么排队 → 「文件 方法 表」。 */
    private static final Map<String, List<String>> JUDGED_INSERTS = Map.ofEntries(
            Map.entry("先锁本人的角色行", List.of(
                    "BattleScriptStore setLoadout match_battle_script_loadout",
                    "BattleScriptStore submitScript match_battle_script",
                    "GlobalMatchStore cancel match_global_join_intent",
                    "GlobalMatchStore join match_global_join_intent",
                    "GlobalMatchStore prepareJoin match_global_join_intent",
                    "GlobalWatchAuthority begin match_global_watch_head",
                    "GlobalWatchAuthority begin match_global_watch_request",
                    "GlobalWatchAuthority reserve match_global_watching",
                    "LocalPlayerImporter stage player",
                    "PlayerStore loadForScene player_final_save",
                    "PlayerStore registerFinalSave player_final_save",
                    "PlayerStore renameInTransaction player_name_hold",
                    "PlayerTradeStore applyOpenRecovery player_trade_admission_recovery",
                    "PlayerTradeStore applyOpenRecovery player_trade_drain",
                    "RankedStore savePreset match_ranked_player_prefs",
                    "RankedStore updateCosmetic match_ranked_player_prefs",
                    "TacticalPuzzleStore saveDraft match_tactical_puzzle",
                    "TournamentStore predictMatch match_tournament_prediction")),
            Map.entry("按玩家号升序锁住全体参与者的角色行", List.of(
                    "GlobalMatchStore closeObsoleteTeam match_global_direct_intent",
                    "GlobalMatchStore decideChallenge match_global_direct_intent",
                    "GlobalMatchStore prepareDirect match_global_direct_intent",
                    "GlobalMatchStore prepareTeam match_global_direct_intent",
                    "GlobalMatchStore reserveTeam match_global_direct_intent",
                    "GlobalMatchStore completeDirect match_global_formation",
                    "GlobalMatchStore reserveDirect match_global_formation",
                    "GlobalMatchStore enqueueTeam match_global_join_intent",
                    "GlobalMatchStore invite match_global_challenge",
                    "SqlTeamAuthority commit team_member_authority",
                    "SqlTeamAuthority completeResponse team_action",
                    "SqlTeamAuthority expireIdle team_authority",
                    "SqlTeamAuthority expireIdle team_member_authority",
                    "SqlTeamAuthority release team_authority",
                    "SqlTeamAuthority release team_member_authority",
                    "SqlTeamAuthority lockMatch team_authority",
                    "SqlTeamAuthority lockMatch team_invite_authority",
                    "SqlTeamAuthority lockMatch team_launch",
                    "SqlTeamAuthority lockMatch team_member_authority",
                    "SqlTeamAuthority mutate team_action",
                    "SqlTeamAuthority mutate team_authority",
                    "SqlTeamAuthority mutate team_invite_authority",
                    "SqlTeamAuthority mutate team_member_authority",
                    "TournamentStore inviteMember match_tournament_invite",
                    "TrialLaunchAuthority prepare guild_trial_launch",
                    "TrialLaunchAuthority prepare guild_trial_launch_role")),
            Map.entry("没有就先补一行，再锁它", List.of(
                    "ChatPolicy initialize chat_policy",
                    "GlobalMatchStore cancel match_global_ticket",
                    "GlobalMatchStore completeDirect match_global_ticket",
                    "GlobalMatchStore finish match_global_ticket",
                    "GlobalMatchStore lockForAbort match_global_ticket",
                    "GlobalMatchStore locked match_global_ticket",
                    "GlobalMatchStore releaseReady match_global_ticket",
                    "GuildWarStore claimDividend guild_war_player_state",
                    "GuildWarStore lockStateTx guild_war_player_state",
                    "GuildWarStore lockProgressTx guild_war_weekly_progress",
                    "GuildWarStore lockSeqTx guild_player_op_seq",
                    "RankedStore track match_ranked_admission_gate",
                    "TournamentSql lockGate match_tournament_gate")),
            Map.entry("只插不改，由主键或唯一键裁决：后到的撞上，当成已经做过，或者整笔回滚", List.of(
                    "CommerceStore ensureSeqs trade_player_op_seq",
                    "FallbackReplayer replayLine audit_replay_line",
                    "FallbackReplayer replayLine transaction_log",
                    "GmCommandJournal prepareInternal gm_command",
                    "GuildJianghuGrudgeService recordDuelResult guild_jianghu_grudge_applied",
                    "GuildWarStore ensureZoneLeylines guild_war_leyline",
                    "GuildWarStore markRivalryTx guild_war_rivalry",
                    "GuildWarStore settleTx guild_war_battle",
                    "JdbcChatStore claimPlatformRecheck chat_platform_recheck_claim",
                    "JdbcChatStore claimPlatformRechecks chat_platform_recheck_claim",
                    "JdbcChatStore send chat_send_authority",
                    "JdbcFriendStore ensureCapacityRow friend_capacity",
                    "JdbcGuildStore ensurePlayerStateRows guild_player_state",
                    "MallNonceStore claimInTransaction commerce_request_nonce",
                    "MockPaymentStore reconcile commerce_mock_transaction",
                    "MockPayoutStore pay commerce_mock_payout",
                    "PasswordAdmin writeHash account",
                    "PlayerStore readAccountLifecycle account",
                    "RankedStore ensureSeason match_ranked_season",
                    "RankedStore recordBattleResultInTx match_ranked_season")),
            Map.entry("近似计数，不排队是定下来的取舍：至多多放过同时在途的几条", List.of(
                    "JdbcChatStore checkAndRecordPrivateTarget chat_private_daily_target",
                    "JdbcChatStore checkAndRecordRepeatSpam chat_repeat_event")),
            Map.entry("先锁帮会行，两个帮的按帮会号升序锁", List.of(
                    "GuildActivityStore participate guild_activity_progress",
                    "GuildActivityStore settle guild_activity_progress",
                    "GuildWarStore issueFeud guild_war_feud",
                    "GuildWarStore registerGarrison guild_war_garrison",
                    "JdbcGuildStore applyToGuild guild_application",
                    "JdbcGuildStore reviewApplication guild_member")),
            Map.entry("旧名唯一；放得出这个名字的只有正占着它的帮，那个帮的帮会行已经锁着", List.of(
                    "JdbcGuildStore holdGuildName guild_name_hold",
                    "JdbcGuildStore renameGuild guild_name_hold")),
            Map.entry("公费发单先锁帮会行，领赏先锁他的发号行", List.of(
                    "GuildWarStore settleTx guild_daily_counter",
                    "GuildWarStore takeDailyCountTx guild_daily_counter")),
            Map.entry("先锁被追杀的人的帮战状态行，没有就先补上", List.of(
                    "GuildWarStore postBounty guild_war_bounty")),
            Map.entry("先锁他的发号行，一个号只插一行", List.of(
                    "GuildWarStore insertOpTx guild_asset_op")),
            Map.entry("先锁本人的成员行", List.of(
                    "JdbcEconomyStore ensureSeqRowTx guild_player_op_seq",
                    "JdbcEconomyStore reserveDonation guild_asset_op",
                    "JdbcEconomyStore reserveDonation guild_client_request",
                    "JdbcEconomyStore reserveEmblemUnlock guild_asset_op",
                    "JdbcEconomyStore reserveEmblemUnlock guild_client_request",
                    "JdbcEconomyStore reserveShopOrder guild_asset_op",
                    "JdbcEconomyStore reserveShopOrder guild_client_request")),
            Map.entry("先锁历练的开战原件行", List.of(
                    "GuildActivityStore settle guild_trial_battle")),
            Map.entry("全员的占位行先补齐，再按玩家号升序锁", List.of(
                    "GuildActivityStore start guild_trial_lobby")),
            Map.entry("个人邮件先锁收件人的角色行与邮箱行，全服与帮会邮件先锁各自的守卫行", List.of(
                    "MailStore send mail_campaign",
                    "MailStore send mail_message",
                    "MailStore send mail_request_receipt",
                    "MailStore send mail_state")),
            Map.entry("先锁本人的邮箱行", List.of(
                    "MailStore claim mail_asset_op",
                    "MailStore delete mail_state",
                    "MailStore materialize mail_state")),
            Map.entry("先锁活动行", List.of(
                    "MailStore importRecipients mail_campaign_shard")),
            Map.entry("先锁订单行", List.of(
                    "DeliveryStore receipt commerce_delivery_receipt",
                    "DeliveryStore reversalReceipt commerce_reversal_receipt",
                    "DeliveryStore settleRefund commerce_refund_receipt",
                    "MallOrderStore recordTrustedPaymentOutcome commerce_abnormal_payment",
                    "MallOrderStore recordTrustedPaymentOutcome commerce_payment_receipt",
                    "MallOrderStore recordTrustedPaymentOutcome commerce_refund_intent",
                    "ManualAdminStore resolveRefund commerce_refund_receipt",
                    "PaymentRevisionStore reversalEffect commerce_reversal_intent")),
            Map.entry("先锁买家或卖家的守卫行，没有就先补上", List.of(
                    "MallOrderStore create commerce_official_owner",
                    "MallOrderStore create oms_order",
                    "MallOrderStore createConsignment oms_order",
                    "RmbConsignmentStore completeWithdrawal commerce_withdrawal_receipt",
                    "RmbConsignmentStore withdraw commerce_withdrawal")),
            Map.entry("先锁寄售单行", List.of(
                    "RmbConsignmentStore returned commerce_consignment_return")),
            Map.entry("先锁付款人行，没有就先补上", List.of(
                    "JdbcPaymentStore recordMinorPaymentTxn payment_txn",
                    "JdbcPaymentStore reserveIntent payment_intent")),
            Map.entry("先锁成局行", List.of(
                    "GlobalMatchStore commitOutcome match_battle_player_completion",
                    "GlobalMatchStore writeVoidPersonalCompletionsInTx match_battle_player_completion")),
            Map.entry("先锁整队开赛的原件行", List.of(
                    "TeamQueueAuthority cancel match_global_queue_unit")),
            Map.entry("全员的评分行先补齐，再按玩家号升序锁", List.of(
                    "RankedStore grantReward match_ranked_reward",
                    "RankedStore recordBattleResultInTx match_ranked_player_season",
                    "RankedStore recordBattleResultInTx match_ranked_rivalry",
                    "TrialChallengeCardStore createCardInTx match_trial_challenge_card")),
            Map.entry("双方队长的计数行先补齐，再按玩家号升序锁", List.of(
                    "JdbcJianghuDuelStore createInvite match_jianghu_duel_cooldown",
                    "JdbcJianghuDuelStore createInvite match_jianghu_duel_invitation")),
            Map.entry("先锁残局行", List.of(
                    "TacticalPuzzleStore recordBattleCompletionInTx match_tactical_puzzle_clear")),
            Map.entry("先锁赛季行", List.of(
                    "RankedRollover mergeFeaturedPage match_ranked_featured_build",
                    "TournamentSeasons toKnockout match_tournament_match")),
            Map.entry("不是补行：用多行 INSERT 成批改前面刚锁住的那些行", List.of(
                    "RankedRollover grantHonors match_ranked_player_season",
                    "RankedRollover keyStandings match_ranked_player_season",
                    "TournamentSeasons advance match_tournament_predictor",
                    "TournamentSeasons settlePredictionBatch match_tournament_predictor")),
            Map.entry("先锁本队那一行", List.of(
                    "TournamentStore enterQualifier match_tournament_match",
                    "TournamentStore prepareMatch match_tournament_match",
                    "TournamentStore prepareWarmup match_tournament_match")),
            Map.entry("先锁榜行或自己那一片；新实体、新片撞上主键时整笔重来", List.of(
                    "RankStore freeze rank_settlement",
                    "RankStore remove rank_mutation",
                    "RankStore submitOnce rank_board_shard",
                    "RankStore submitOnce rank_input_receipt")),
            Map.entry("先锁账号行", List.of(
                    "PlayerStore insertWithinCap player",
                    "PlayerStore syncAccountStage1Tradable account_role_tradable_quota",
                    "PlayerStore upsertAccountChannelIdentity account_channel_identity")),
            Map.entry("按玩家号升序锁双方的好友容量行，缺行就先补上再重来", List.of(
                    "JdbcFriendStore accept friend",
                    "JdbcFriendStore addRequest friend_request",
                    "JdbcFriendStore block friend_block")),
            Map.entry("先锁 route_meta 那一行，同一时刻只有一笔合并", List.of(
                    "ZoneMergeStore merge zone_merged_into")));

    /** 为什么没有别人逐行锁这批行，或者撞上了由谁整笔重做 → 「文件 方法（或字段）」。 */
    private static final Map<String, List<String>> JUDGED_BATCHES = Map.ofEntries(
            Map.entry("先锁本人的角色行；推进、撮合、寄售动合同之前也都先锁当事人的角色行", List.of(
                    "CommerceEngine countOpen",
                    "CommerceEngine createWantedSkillBookOrder")),
            Map.entry("先锁本人的邮箱行，没有别的事务绕过它动他的邮件", List.of(
                    "MailStore clearRead")),
            Map.entry("先锁这封邮件的行；玩家事务在一封邮件里只锁自己那一行", List.of(
                    "MailStore deleteExpired")),
            Map.entry("先锁卖家的守卫行", List.of(
                    "RmbConsignmentStore withdraw")),
            Map.entry("先锁本人的评分行，这些都是他自己的战报", List.of(
                    "RankedStore insertBattleRow")),
            Map.entry("同一笔事务前面已经按升序逐行锁住了这批玩家行", List.of(
                    "PlayerMapper renewOwnerLeases")),
            Map.entry("存档事务先锁本人的玩家行，只有同一笔存盘重试才会再写到同一行", List.of(
                    "PlayerMapper insertAuditOutbox")),
            Map.entry("先锁赛季行；那一季的局都已入账，成局一笔只锁自己那一条闸", List.of(
                    "RankedRollover grantHonors",
                    "RankedRollover keyStandings",
                    "RankedRollover lockTotals",
                    "RankedRollover mergeFeaturedPage",
                    "RankedRollover releaseReplays",
                    "RankedRollover stopAdmission")),
            Map.entry("一季只做一次；入账一局只锁自己那一片", List.of(
                    "RatingRankOutbox stopRankedSeasonSource")),
            Map.entry("先锁赛季行，赛季推进同一时刻只有一个副本在做；玩家一笔只碰自己那支队或自己那条预测，撞上死锁由 AuthorityJdbc 整笔重做", List.of(
                    "TournamentPurge handOver",
                    "TournamentResults resolveOverdue",
                    "TournamentSeasons cheerAwards",
                    "TournamentSeasons markPredictions",
                    "TournamentSeasons rank",
                    "TournamentSeasons settlePredictionBatch",
                    "TournamentSeasons sweepDraftSquads",
                    "TournamentSeasons sweepKnockoutRanks",
                    "TournamentSeasons toKnockout",
                    "TournamentSql expireInvites",
                    "TournamentSql lockAllGates")),
            Map.entry("按实体号升序锁，撞上时输的一方整笔重做", List.of(
                    "RankStore submitOnce")),
            Map.entry("他的角色行已经删掉，玩家事务进不来；和过期清扫撞上时，输的一方下一轮重做", List.of(
                    "InboxRolePurge purge",
                    "JdbcGuildStore PURGE_PERSONAL_ROWS",
                    "MailStore purgeRemovedRole",
                    "RankedStore purgeRivalry",
                    "RatingRankOutbox queueRankRemovalsInTx",
                    "SellerCreditService forgetBuyerTx",
                    "TeamRolePurge DELETES")),
            Map.entry("行已经了结，前台不再动它；一片只归一个副本清，换手时撞上，输的一方下一轮重做", List.of(
                    "GlobalWatchAuthority deleteRequests",
                    "GuildActivityStore purgeQuarantined",
                    "InboxMaintenanceStore clearTerminalPayloads",
                    "MallNonceStore pruneExpired",
                    "MatchRetentionPurge clearPayloads",
                    "MatchRetentionPurge purgeReceipts",
                    "PlayerMapper deleteAuditOutbox",
                    "PlayerSnapshotMapper deleteOlderThanInShard",
                    "RatingStore SQL_DELETE_APPLIED",
                    "TeamReceiptPurge purgeActions",
                    "TeamReceiptPurge purgeLaunches",
                    "TransactionLogMapper deleteOlderThanInShard")),
            Map.entry("只插不改，一个 Kafka 分区只归一个消费者；写不进去就不提交位点，整批重来", List.of(
                    "PlayerSnapshotMapper insertAll",
                    "TransactionLogMapper insertAll")));

    /** 为什么不用拆 → 「文件 方法（或字段）」。 */
    private static final Map<String, List<String>> JUDGED_EITHERS = Map.ofEntries(
            Map.entry("里层按卖家只取最近若干条，外层在这几条里筛", List.of(
                    "SellerCreditService countPairScoredReviews")));

    private static final String MANY_KEYS = "IN ?(?:\\( ?[?)]|<foreach)";
    /** 一条读；分段拼起来的可能从 FROM 开始。 */
    private static final Pattern READ = Pattern.compile("\\W*(?:<script> )?(?:(?:SELECT|WITH)\\b.*\\bFROM\\b|FROM\\b)");
    private static final Pattern AGGREGATE = Pattern.compile("\\b(?:COUNT|SUM|MIN|MAX) ?\\(|\\bSELECT DISTINCT\\b");
    private static final Pattern BOUNDED = Pattern.compile("(?i)\\bLIMIT\\b|\\bINFORMATION_SCHEMA\\b|\\bid ?= ?1\\b");
    private static final Pattern KEY_EQUALS = Pattern.compile(
            "(?<![\\w.])(?:\\w+\\.)?(\\w*_id|id|\\w+_key|account|name|digest) ?(?:= ?(?:\\?|#\\{)|" + MANY_KEYS + ")");
    /** 名字像主体、其实全服共用一个值的列：定住它也没定住行数。 */
    private static final Pattern SHARED_KEY = Pattern.compile(
            "\\w*season_id|zone_id|market_id|shard_id|activity_id|dungeon_id|\\w*config_id|day_key|week_key|period_key");
    /** 一条语句锁多行：带 LIMIT 或一串键的改、删、锁读，和一次写多行的「有就改」。 */
    private static final Pattern MANY_ROWS = Pattern.compile("\\W*(?:<script> )?(?:"
            + "(?:UPDATE|DELETE)\\b.*(?:\\bLIMIT\\b|(?:\\bid|_id|\\)) " + MANY_KEYS + ")"
            + "|INSERT\\b.*\\bVALUES ?(?:<foreach.*)?ON DUPLICATE KEY\\b"
            + "|SELECT\\b(?!.*\\bLIMIT 1\\b).*(?:\\bLIMIT\\b|\\b" + MANY_KEYS + ").*\\bFOR UPDATE\\b)");
    /** 第 1 组是带等值条件的列；没有第 1 组的是括号、OR 和换了一段的子句。 */
    private static final Pattern CONDITION = Pattern.compile("[()]|\\b(?:OR|WHERE|ON|HAVING|ORDER|GROUP|LIMIT|UNION)\\b"
            + "|(\\w+) ?(?:= ?(?:\\?|#\\{)|IN ?(?=\\( ?[?)]|<foreach))");
    private static final Pattern READ_TABLE = Pattern.compile("\\b(?:FROM|JOIN) ([a-z]\\w*)");
    private static final Pattern INSERTED_TABLE = Pattern.compile("\\bINSERT (?:IGNORE )?INTO ([a-z]\\w*)");
    private static final Pattern ROW_IN_PROTO = Pattern.compile("message\\s+(\\w+)\\s*\\{\\s*(?://[^\\n]*\\s*)*"
            + "option \\((?:proto2mysql\\.)?(?:table_name|OptionTableName)\\)\\s*=\\s*\"(\\w+)\"");
    private static final Pattern ROW_IN_CODE =
            Pattern.compile("(\\w+Row)\\.getDefaultInstance\\(\\),\\s*TableOption\\.withTableName\\(\"(\\w+)\"\\)");
    /** 同一个文件里方法调方法，往里看几层。 */
    private static final int CALL_DEPTH = 3;

    private static SourceSql repository;

    @BeforeAll
    static void readEverySource() throws IOException {
        Path root = Path.of("..");
        Map<String, String> tables = tableByRowClass(root);
        repository = SourceSql.read(root, tables);
        assertThat(tables).as("认出的行类；少很多说明表定义的写法变了，下面几条就查不全").hasSizeGreaterThan(180);
        assertThat(repository.statements.stream().filter(s -> SourceSql.STATEMENT_HEAD.matcher(s.text()).lookingAt()))
                .as("认出的语句；少很多说明写 SQL 的方式变了，下面几条就查不全").hasSizeGreaterThan(1500);
    }

    /** 行类 → 表名：proto 里的表选项，和表名写在登记代码里的。 */
    private static Map<String, String> tableByRowClass(Path root) throws IOException {
        Map<String, String> tables = new HashMap<>();
        for (Path proto : SourceSql.files(root, "src/main/proto", ".proto")) {
            ROW_IN_PROTO.matcher(Files.readString(proto)).results().forEach(m -> tables.put(m.group(1), m.group(2)));
        }
        for (Path java : SourceSql.files(root, "src/main/java", ".java")) {
            ROW_IN_CODE.matcher(Files.readString(java)).results().forEach(m -> tables.put(m.group(1), m.group(2)));
        }
        return tables;
    }

    @Test
    void 聚合读的行数都有上界() {
        requireJudged(JUDGED_AGGREGATES, find(repository, SqlReadBoundsAndRowLocksTest::unboundedAggregate));
    }

    @Test
    void 先查再插的都排得上队() {
        requireJudged(JUDGED_INSERTS, readsThenInserts(repository));
    }

    @Test
    void 别人也会锁的行一条语句只锁一行() {
        requireJudged(JUDGED_BATCHES, find(repository, text -> MANY_ROWS.matcher(text).lookingAt()));
    }

    @Test
    void 两列任一相等的条件都拆成两条查() {
        requireJudged(JUDGED_EITHERS, find(repository, SqlReadBoundsAndRowLocksTest::eitherColumn));
    }

    private static void requireJudged(Map<String, List<String>> judged, Map<String, List<String>> found) {
        Set<String> registered = judged.values().stream().flatMap(List::stream).collect(Collectors.toSet());
        List<String> problems = new ArrayList<>();
        found.forEach((key, places) -> {
            if (!registered.contains(key)) {
                problems.add("新出现的：" + key + "\n    " + String.join("\n    ", places));
            }
        });
        registered.stream().filter(key -> !found.containsKey(key)).sorted().forEach(key -> problems.add("登记了却扫不到：" + key));
        assertThat(problems).as("怎么处理见类注释「红了怎么办」").isEmpty();
    }

    /** 命中的语句，按「文件 方法」归在一起。引用别处写好的一条，在写它的地方判。 */
    private static Map<String, List<String>> find(SourceSql sql, Predicate<String> broken) {
        Map<String, List<String>> found = new TreeMap<>();
        for (Statement s : sql.statements) {
            if (!s.via().equals(SourceSql.CONSTANT) && broken.test(s.text())) {
                found.computeIfAbsent(key(s.in()), k -> new ArrayList<>()).add(s.position() + ": " + s.text());
            }
        }
        return found;
    }

    private static String key(Member member) {
        return unitName(member) + " " + member.name();
    }

    private static String unitName(Member member) {
        return Path.of(member.file()).getFileName().toString().replace(".java", "");
    }

    /** 没写 LIMIT，也没有用主体的键（玩家、订单、对局……）定住行数。 */
    private static boolean unboundedAggregate(String text) {
        return AGGREGATE.matcher(text).find() && READ.matcher(text).lookingAt() && !BOUNDED.matcher(text).find()
                && KEY_EQUALS.matcher(text).results().allMatch(m -> SHARED_KEY.matcher(m.group(1)).matches());
    }

    /** 同一层里 OR 的每一支都有等值条件，却没有一列是各支都有的。 */
    private static boolean eitherColumn(String text) {
        Deque<List<Set<String>>> levels = new ArrayDeque<>(); // 一层括号（或一段子句）一项：OR 分出的每一支各有哪些列
        levels.push(newLevel());
        boolean either = false;
        for (MatchResult token : CONDITION.matcher(text).results().toList()) {
            if (token.group(1) != null) {
                levels.peek().getLast().add(token.group(1));
            } else if (token.group().equals("(")) {
                levels.push(newLevel());
            } else if (token.group().equals("OR")) {
                levels.peek().add(new HashSet<>());
            } else if (!token.group().equals(")")) { // WHERE、ON、ORDER……：上一段条件到此为止
                either |= noSharedColumn(levels.pop());
                levels.push(newLevel());
            } else if (levels.size() > 1) {
                List<Set<String>> closed = levels.pop();
                either |= noSharedColumn(closed);
                levels.peek().getLast().addAll(sharedColumns(closed));
            }
        }
        return either || levels.stream().anyMatch(SqlReadBoundsAndRowLocksTest::noSharedColumn);
    }

    private static List<Set<String>> newLevel() {
        List<Set<String>> branches = new ArrayList<>();
        branches.add(new HashSet<>());
        return branches;
    }

    private static boolean noSharedColumn(List<Set<String>> branches) {
        return branches.size() > 1 && branches.stream().noneMatch(Set::isEmpty) && sharedColumns(branches).isEmpty();
    }

    private static Set<String> sharedColumns(List<Set<String>> branches) {
        Set<String> shared = new HashSet<>(branches.getFirst());
        branches.forEach(shared::retainAll);
        return shared;
    }

    private enum Kind { READ, INSERT, CALL }

    /** 方法里的一步。{@code name}：读、插的是表名，调用的是同一个文件里的方法名。 */
    private record Step(long line, Kind kind, String name) {
    }

    /** 往里看之后碰到的一张表。{@code via}：经哪个被调方法碰到的；直接写在这个方法里的是空串。 */
    private record Touch(long line, Kind kind, String table, String via) {
    }

    /** 同一个方法里（连同它在本文件里调的）先读一张表、后往这张表插行的，按「文件 方法 表」归在一起。 */
    private static Map<String, List<String>> readsThenInserts(SourceSql sql) {
        Map<String, List<String>> mapperSql = new HashMap<>();
        Map<Member, List<Step>> steps = new HashMap<>();
        for (Statement s : sql.statements) {
            if (sql.bodiless.contains(s.in())) {
                mapperSql.computeIfAbsent(s.in().name(), k -> new ArrayList<>()).add(s.text());
            } else {
                addSteps(steps, s.in(), s.line(), s.text());
            }
        }
        for (Call call : sql.calls) {
            if (call.receiver().contains("apper") && mapperSql.containsKey(call.name())) {
                mapperSql.get(call.name()).forEach(text -> addSteps(steps, call.in(), call.line(), text));
            } else if (Set.of("", "this", unitName(call.in())).contains(call.receiver())) {
                steps.computeIfAbsent(call.in(), k -> new ArrayList<>()).add(new Step(call.line(), Kind.CALL, call.name()));
            }
        }
        steps.values().forEach(own -> own.sort(Comparator.comparingLong(Step::line)));

        Map<String, List<String>> found = new TreeMap<>();
        steps.keySet().forEach(member -> {
            Map<String, List<Touch>> reads = new HashMap<>();
            for (Touch touch : touches(steps, member, CALL_DEPTH, Set.of(member))) {
                List<Touch> before = reads.computeIfAbsent(touch.table(), k -> new ArrayList<>());
                if (touch.kind() == Kind.READ) {
                    before.add(touch);
                    continue;
                }
                // 读和插都在同一个被调方法里的，算在那个方法名下
                before.stream().filter(read -> touch.via().isEmpty() || !read.via().equals(touch.via())).findFirst()
                        .ifPresent(read -> found.computeIfAbsent(key(member) + " " + touch.table(), k -> new ArrayList<>())
                                .add(member.file() + ": read at line " + read.line() + ", inserted at line " + touch.line()));
            }
        });
        return found;
    }

    private static void addSteps(Map<Member, List<Step>> steps, Member in, long line, String text) {
        List<Step> own = steps.computeIfAbsent(in, k -> new ArrayList<>());
        if (READ.matcher(text).lookingAt()) {
            READ_TABLE.matcher(text).results().map(m -> m.group(1)).distinct().forEach(table -> own.add(new Step(line, Kind.READ, table)));
        }
        INSERTED_TABLE.matcher(text).results().forEach(m -> own.add(new Step(line, Kind.INSERT, m.group(1))));
    }

    private static List<Touch> touches(Map<Member, List<Step>> steps, Member at, int depth, Set<Member> path) {
        List<Touch> touches = new ArrayList<>();
        for (Step step : steps.get(at)) {
            Member called = new Member(at.file(), step.name());
            if (step.kind() != Kind.CALL) {
                touches.add(new Touch(step.line(), step.kind(), step.name(), ""));
            } else if (depth > 0 && steps.containsKey(called) && !path.contains(called)) {
                Set<Member> deeper = Stream.concat(path.stream(), Stream.of(called)).collect(Collectors.toSet());
                touches(steps, called, depth - 1, deeper)
                        .forEach(inner -> touches.add(new Touch(step.line(), inner.kind(), inner.table(), called.name())));
            }
        }
        return touches;
    }

    // ---- 自检：在临时目录里摆源码，看四条各抓什么、放什么 ----

    @TempDir
    Path sample;

    private SourceSql read(String source) throws IOException {
        Files.writeString(Files.createDirectories(sample.resolve("game-x/src/main/java")).resolve("Store.java"), source);
        return SourceSql.read(sample, Map.of("AccountRow", "account"));
    }

    @Test
    void 自检_聚合读() throws IOException {
        assertThat(find(read("""
                class Store {
                    static final String WHOLE = "SELECT COUNT(*) FROM t WHERE state = ?";
                    static final String SEASON = "SELECT MAX(score) FROM t WHERE season_id = ? AND state = ?";
                    static final String CAPPED = "SELECT COUNT(*) FROM (SELECT 1 FROM t WHERE state = ? LIMIT 10001) few";
                    static final String ONE_PLAYER = "SELECT COUNT(*) FROM t WHERE player_id = ? AND state = ?";
                    static final String NOT_A_READ = "COUNT(*) is slow";
                    long rows(Object c) { return db.count(c, AccountRow.class, "state = ?", 1); }
                }
                """), SqlReadBoundsAndRowLocksTest::unboundedAggregate)).containsOnlyKeys("Store WHOLE", "Store SEASON", "Store rows");
    }

    @Test
    void 自检_先查再插() throws IOException {
        assertThat(readsThenInserts(read("""
                class Store {
                    static final String ADD = "INSERT INTO t (id) VALUES (?)";
                    void apart() { one("SELECT n FROM t WHERE id = ?"); run(ADD); }
                    void seedFirst() { run("INSERT IGNORE INTO t (id) VALUES (?)"); one("SELECT n FROM t WHERE id = ? FOR UPDATE"); }
                    void otherTable() { one("SELECT n FROM u WHERE id = ?"); run(ADD); }
                    void twoMethods(Object c) { if (find(c) == null) { add(c); } }
                    Object find(Object c) { return db.findOneByPkForUpdate(c, row()); }
                    void add(Object c) { db.insert(c, row().toBuilder().setN(1).build()); }
                    AccountRow row() { return null; }
                    void callsOne() { apart(); }
                    void mapped(long id) { if (accountMapper.load(id) == null) { accountMapper.create(id); } }
                }
                interface AccountMapper {
                    @Select({"SELECT n FROM m", "WHERE id = #{id}"})
                    Integer load(long id);
                    @Insert("INSERT INTO m (id) VALUES (#{id})")
                    int create(long id);
                }
                """))).containsOnlyKeys("Store apart t", "Store twoMethods account", "Store mapped m");
    }

    @Test
    void 自检_一条语句锁多行() throws IOException {
        assertThat(find(read("""
                class Store {
                    static final String PAGE = "UPDATE t SET n = 1 WHERE state = ? LIMIT ?";
                    static final String BY_IDS = "DELETE FROM t WHERE player_id IN (?, ?)";
                    static final String LOCK_PAGE = "SELECT id FROM t WHERE state = ? ORDER BY id LIMIT ? FOR UPDATE";
                    static final String UPSERTS = "INSERT INTO t (id, n) VALUES " + rows() + " ON DUPLICATE KEY UPDATE n = n + 1";
                    static final String ONE = "UPDATE t SET n = 1 WHERE id = ?";
                    static final String FIRST = "SELECT id FROM t WHERE state = ? LIMIT 1 FOR UPDATE";
                    static final String UPSERT = "INSERT INTO t (id, n) VALUES (?, ?) ON DUPLICATE KEY UPDATE n = VALUES(n)";
                    static final String READ_PAGE = "SELECT id FROM t WHERE state = ? LIMIT ?";
                    String some(boolean lock) { return "SELECT n FROM t WHERE id IN (" + marks + ")" + (lock ? " FOR UPDATE" : ""); }
                }
                """), text -> MANY_ROWS.matcher(text).lookingAt()))
                .containsOnlyKeys("Store PAGE", "Store BY_IDS", "Store LOCK_PAGE", "Store UPSERTS", "Store some");
    }

    @Test
    void 自检_两列任一相等() {
        assertThat(Stream.of("SELECT n FROM t WHERE a_id = ? OR b_id = ?",
                "SELECT n FROM t WHERE shard = ? AND (a_id = ? OR b_id IN (?, ?))")).allMatch(SqlReadBoundsAndRowLocksTest::eitherColumn);
        assertThat(Stream.of("(SELECT n FROM t WHERE a_id = ?) UNION ALL (SELECT n FROM t WHERE b_id = ?)",
                "SELECT n FROM t WHERE (a_id = ? AND n = ?) OR (a_id = ? AND n > ?)",
                "SELECT n FROM t WHERE a_id = ? AND (state = ? OR lease_ms <= ?)")).noneMatch(SqlReadBoundsAndRowLocksTest::eitherColumn);
    }
}
