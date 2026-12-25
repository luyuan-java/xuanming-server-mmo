package com.game.robot.scenario;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * 「上线后改不了的参数」的静态守卫（扫描仓库文件，与 {@link HotTailIndexGuardTest} 同类；C++ 版 {@code tools/scripts/check_launch_irreversible_parameters.py}）。
 *
 * <p>总表是 {@code docs/design/launch-irreversible-parameters.md}：每一行为什么定死、真要改得做什么，都写在那里。
 * 这里把每一行的值、算法和字面金样照原文登记一份（{@link #PINS}），代码、总表、金样、登记四处只改其中一处就红。
 *
 * <p>红了怎么办：
 * <ul>
 *   <li><b>上线前真的要改</b>：四处一起改。</li>
 *   <li><b>上线后</b>：先看总表那一行的「真要改得做什么」；写「永不」的，把改动撤回。</li>
 *   <li><b>只换了写法、值没变</b>：照新写法改登记，值要留在片段里。</li>
 *   <li><b>新加了一处分区声明或写片号的地方</b>：总表 1.12 / 1.13 补上，再在这里登记。</li>
 * </ul>
 */
class LaunchIrreversibleParametersTest {

    private static final String LEDGER = "docs/design/launch-irreversible-parameters.md";

    /** 总表一行、一个文件、应当出现几次（0 = 不许出现）、哪些原文。比对时两边都去掉空白，不管缩进和换行；值写死在原文里，不引用被测常量。 */
    private record Pin(String row, String file, int times, List<String> snippets) {

        /** 总表里怎么写这个文件：源码写完整路径，用例只写类名。 */
        String nameInLedger() {
            return file.contains("/src/test/") ? file.substring(file.lastIndexOf('/') + 1, file.length() - ".java".length()) : file;
        }
    }

    private static Pin once(String row, String file, String... snippets) {
        return new Pin(row, file, 1, List.of(snippets));
    }

    private static Pin writesShard(int times, String file) {
        return new Pin("1.13", file, times, List.of("WorkShard.shardOf("));
    }

    private static final List<Pin> PINS = List.of(
            once("1.5", "game-common/src/main/java/com/game/common/inbox/InboxShards.java",
                    "int SHARD_COUNT = 64;",
                    "Long.remainderUnsigned(mix64(playerId), SHARD_COUNT)",
                    "value ^= value >>> 30; value *= 0xbf58476d1ce4e5b9L; value ^= value >>> 27; value *= 0x94d049bb133111ebL; return value ^ (value >>> 31);"),
            once("1.5", "game-common/src/test/java/com/game/common/inbox/InboxShardsTest.java",
                    "0L, 0, 1L, 37, 2L, 10, 63L, 21, 64L, 19, 65L, 43, 12345L, 17, Long.MIN_VALUE + 5, 26, -1L, 59"),
            once("1.6", "game-player-store/src/main/java/com/game/player/store/audit/AuditOutboxEntry.java",
                    "return InboxShards.rowShard(playerId);"),
            once("1.6", "game-player-store/src/test/java/com/game/player/store/audit/AuditOutboxForwarderTest.java",
                    "assertThat(AuditOutboxEntry.shardOf(1001)).isEqualTo(3);"),
            once("1.7", "game-data/src/main/java/com/game/data/consume/AuditTopicScalingPolicy.java",
                    "int SHARD_COUNT = 16;", "Long.remainderUnsigned(unsignedId, SHARD_COUNT)"),
            once("1.7", "game-data/src/test/java/com/game/data/consume/AuditPipelineHorizontalScaleTest.java",
                    "shardOf(17L)).isEqualTo(1);", "shardOf(-1L)).isEqualTo(15);"),
            once("1.8", "game-data/src/main/java/com/game/data/tools/SqlWriterSlotCatalog.java", "int FENCE_SHARDS = 64;"),
            once("1.8", "game-common/src/main/resources/db/game-route-authority-schema.sql",
                    "CHECK(slot < 64)", "PARTITION BY HASH(slot) PARTITIONS 64"),
            once("1.8", "game-common/src/main/java/com/game/common/sql/WriterAuthority.java",
                    "if (!bySlot || partitions != 64)", "if (slot != 64)"),
            once("1.8", "game-common/src/main/java/com/game/common/player/PlayerRouteAuthority.java",
                    "int FENCE_SHARDS = 64;", "shards != FENCE_SHARDS"),
            once("1.9", "game-rank/src/main/java/com/game/rank/RankStore.java", "int MAX_SOURCE_SHARDS = 1024;"),
            once("1.9", "game-match/src/main/java/com/game/match/global/RatingRankOutbox.java",
                    "int SOURCE_SHARDS=64;", "Long.remainderUnsigned(battleId, SOURCE_SHARDS)", ".setSourceShard("),
            once("1.9", "game-match/src/test/java/com/game/match/global/MatchOutboxShardingAndLivenessTest.java",
                    "0L, 5004L, 2_558_316_640_067_307_269L, Long.MIN_VALUE, -1L", "containsExactly(0, 12, 5, 0, 63)"),
            once("1.10", "game-chat/src/main/java/com/game/chat/ChatProperties.java", "int WORLD_STREAM_SHARDS = 8;"),
            once("1.10", "game-chat/src/main/java/com/game/chat/store/JdbcChatStore.java",
                    "utf8(\"world-v3:\" + shard)",
                    "WORLD_STREAMS[(int) Long.remainderUnsigned(player, WORLD_STREAMS.length)]",
                    "boolean first = Long.compareUnsigned(player, peer) < 0;",
                    "utf8(\"private:v2:\" + Long.toUnsignedString(first ? player : peer) + ':' + Long.toUnsignedString(first ? peer : player))"),
            once("1.10", "game-chat/src/main/java/com/game/chat/store/ChatPolicy.java",
                    "new StringBuilder(\"chat-sql-v3\\n\")", ".append(ChatProperties.WORLD_STREAM_SHARDS)"),
            once("1.10", "game-chat/src/test/java/com/game/chat/ChatSafetyAndModerationTest.java",
                    "3, \"world-v3:3\", 8, \"world-v3:0\", 9, \"world-v3:1\""),
            once("1.11", "game-pbmysql/src/main/java/com/game/pbmysql/TidbLayout.java",
                    "CLUSTERED_SESSION_SQL = \"SET SESSION tidb_enable_clustered_index=ON\";"),
            once("1.11", "game-pbmysql/src/main/java/com/game/pbmysql/SchemaSync.java", "exec(conn, TidbLayout.CLUSTERED_SESSION_SQL);"),
            once("1.11", "game-data/src/main/java/com/game/data/tools/InitializeRouteAuthority.java",
                    "sql.execute(TidbLayout.CLUSTERED_SESSION_SQL);"),
            once("1.12", "game-common/src/main/java/com/game/common/workshard/WorkShard.java",
                    "int SHARDS = 64;", "Long.remainderUnsigned(entityId, SHARDS)"),
            once("1.12", "game-common/src/test/java/com/game/common/workshard/WorkShardTest.java",
                    "1001L, 41, 2_558_316_640_067_307_269L, 5, Long.MIN_VALUE, 0, -1L, 63"),
            once("1.12", "game-match/src/main/java/com/game/match/global/GlobalMatchStore.java",
                    "GlobalTicketRow.getDefaultInstance(), TableOption.withTiDBHashPartitions(\"player_id\", WorkShard.SHARDS)",
                    "GlobalQueueUnitRow.getDefaultInstance(), TableOption.withTiDBKeyPartitions(\"unit_id\", WorkShard.SHARDS)",
                    "GlobalJoinIntentRow.getDefaultInstance(), TableOption.withTiDBHashPartitions(\"player_id\", WorkShard.SHARDS)",
                    "GlobalDirectIntentRow.getDefaultInstance(), TableOption.withTiDBHashPartitions(\"owner_id\", WorkShard.SHARDS)",
                    "GlobalFormationRow.getDefaultInstance(), TableOption.withTiDBHashPartitions(\"battle_id\", WorkShard.SHARDS)"),
            once("1.12", "game-match/src/main/java/com/game/match/rating/BattleCompletionStore.java",
                    "BattleCompletionRow.getDefaultInstance(), TableOption.withTiDBHashPartitions(\"battle_id\", WorkShard.SHARDS)",
                    "BattlePlayerCompletionRow.getDefaultInstance(), TableOption.withTiDBHashPartitions(\"player_id\", WorkShard.SHARDS)"),
            once("1.12", "game-match/src/main/java/com/game/match/rating/MatchRatingTables.java",
                    "MatchRatingAppliedRow.getDefaultInstance(), TableOption.withTiDBHashPartitions(\"battle_id\", WorkShard.SHARDS)"),
            once("1.12", "game-team/src/main/java/com/game/team/store/TeamTables.java",
                    "withTiDBHashPartitions(\"team_id\", WorkShard.SHARDS)",
                    "withTiDBHashPartitions(\"player_id\", WorkShard.SHARDS)",
                    "withTiDBKeyPartitions(\"request_id\", WorkShard.SHARDS)"),
            once("1.13", "game-mail/src/main/java/com/game/mail/MailTables.java",
                    "PARTITION_COLUMN = \"player_id\";",
                    "List.<Message>of(MailStateRow.getDefaultInstance(), MailAssetOpRow.getDefaultInstance()))"
                            + " db.register(value, TableOption.withTiDBHashPartitions(PARTITION_COLUMN, WorkShard.SHARDS));"),
            once("1.13", "game-guild/src/main/java/com/game/guild/store/GuildTables.java",
                    "PARTITION_COLUMN = \"player_id\";",
                    "PARTITIONED_BY_PLAYER = Set.of(ASSET_OP, DAILY_COUNTER, CLIENT_REQUEST);",
                    "withTiDBHashPartitions(PARTITION_COLUMN, WorkShard.SHARDS)"),
            once("1.13", "game-trade/src/main/java/com/game/trade/store/TradeTables.java",
                    "PARTITION_COLUMN = \"player_id\";",
                    "PARTITIONED_BY_PLAYER = Set.of(ASSET_OP);",
                    "withTiDBHashPartitions(PARTITION_COLUMN, WorkShard.SHARDS)"),
            writesShard(1, "game-friend/src/main/java/com/game/friend/store/JdbcFriendStore.java"),
            writesShard(1, "game-guild/src/main/java/com/game/guild/jianghu/GuildJianghuGrudgeService.java"),
            writesShard(5, "game-guild/src/main/java/com/game/guild/store/GuildActivityStore.java"),
            writesShard(1, "game-guild/src/main/java/com/game/guild/store/TrialLaunchAuthority.java"),
            writesShard(2, "game-guild/src/main/java/com/game/guild/war/GuildWarStore.java"),
            writesShard(1, "game-mail/src/main/java/com/game/mail/MailStore.java"),
            writesShard(1, "game-trade/src/main/java/com/game/trade/commerce/CommerceStore.java"),
            writesShard(2, "game-payment/src/main/java/com/game/payment/store/JdbcPaymentStore.java"),
            writesShard(1, "game-mall/src/main/java/com/game/mall/MallOrderStore.java"),
            writesShard(1, "game-mall/src/main/java/com/game/mall/MallNonceStore.java"),
            writesShard(3, "game-player-store/src/main/java/com/game/player/store/PlayerStore.java"),
            once("2.1", "game-common/src/main/java/com/game/common/id/Snowflake.java",
                    "int WORKER_BITS = 10;", "int SEQUENCE_BITS = 12;",
                    "return mix((elapsed << (WORKER_BITS + SEQUENCE_BITS)) | (workerId << SEQUENCE_BITS) | sequence);"),
            once("2.1", "game-common/src/test/java/com/game/common/id/SnowflakeTest.java",
                    "unmix(a)).isEqualTo(1000L << 22 | 5L << 12);"),
            once("2.2", "game-common/src/main/java/com/game/common/id/Snowflake.java", "long DEFAULT_EPOCH_MS = 1767225600000L;"),
            once("2.2", "game-common/src/test/java/com/game/common/id/SnowflakeTest.java", "isEqualTo(1_767_225_600_000L);"),
            once("2.3", "game-common/src/main/java/com/game/common/id/Snowflake.java",
                    "MIX_MASK = Long.MAX_VALUE;", "MIX_C1 = 0xbf58476d1ce4e5b9L;", "MIX_C2 = 0x94d049bb133111ebL;",
                    "long x = raw & MIX_MASK; x ^= x >>> 30; x = (x * MIX_C1) & MIX_MASK; x ^= x >>> 27; x = (x * MIX_C2) & MIX_MASK; return x ^ (x >>> 31);"),
            once("2.3", "game-common/src/test/java/com/game/common/id/SnowflakeTest.java",
                    "{1, 2558316640067307269L}", "{Long.MAX_VALUE, 6514504133438201533L}"),
            once("2.5", "game-discovery/src/main/java/com/game/discovery/sql/AuthorityIds.java",
                    "WHERE sequence_key=1 FOR UPDATE", "SET next_value=? WHERE sequence_key=1", "return Snowflake.mix(next++);"),
            once("2.5", "game-mail/src/test/java/com/game/mail/MailIdSourceTest.java", ".contains(2558316640067307269L, 1056418047363918750L);"),
            once("3.1", "game-login/src/main/java/com/game/login/auth/IdTokenProvider.java",
                    "new IdTokenProvider(APPLE_AUTH_TYPE, \"apple_\",", "new IdTokenProvider(GOOGLE_AUTH_TYPE, \"google_\","),
            once("3.1", "game-login/src/main/java/com/game/login/auth/PassportProvider.java",
                    "ACCOUNT_PREFIX = \"passport_\";", "return ACCOUNT_PREFIX + sub;"),
            once("3.1", "game-login/src/main/java/com/game/login/auth/QqProvider.java", "\"qq_\" + unionid", "\"qq_\" + openid"),
            once("3.1", "game-login/src/main/java/com/game/login/auth/WeChatProvider.java", "\"wx_\" + unionid", "\"wx_\" + openid"),
            once("3.1", "game-login/src/main/java/com/game/login/auth/WeChatMinigameProvider.java", "\"wx_\" + unionid", "\"wx_\" + openid"),
            once("3.1", "game-login/src/main/java/com/game/login/auth/DouyinMinigameProvider.java", "\"dy_\" + unionid", "\"dy_\" + openid"),
            once("3.1", "game-player-store/src/main/java/com/game/player/store/PlayerStore.java",
                    "MessageDigest.getInstance(\"SHA-256\").digest(account.getBytes(java.nio.charset.StandardCharsets.UTF_8))"),
            once("3.1", "game-login/src/test/java/com/game/login/auth/ExternalAuthProvidersTest.java",
                    "wechat.authenticate(\"code&1\")).contains(\"wx_u1\");", "qq.authenticate(\"tok\")).contains(\"qq_u1\");"),
            once("3.1", "game-login/src/test/java/com/game/login/auth/MinigameAndOidcAuthTest.java",
                    "contains(\"apple_apple-sub-1\")", "contains(\"google_g-user-1\")", "isEqualTo(\"passport_uuid-1234\")",
                    "isEqualTo(\"wx_u_same\")", "isEqualTo(\"dy_dy_u1\")"),
            new Pin("3.2", "game-login/src/main/java/com/game/login/LoginAuthProperties.java", 4,
                    List.of("requireUnionId = requireUnionId == null || requireUnionId;")),
            once("3.3", "game-login/src/main/java/com/game/login/auth/IdTokenProvider.java",
                    "APPLE_AUTH_TYPE = \"apple\";", "GOOGLE_AUTH_TYPE = \"google\";"),
            once("3.3", "game-login/src/main/java/com/game/login/auth/PassportProvider.java", "AUTH_TYPE = \"passport\";"),
            once("3.3", "game-login/src/main/java/com/game/login/auth/WeChatMinigameProvider.java", "AUTH_TYPE = \"wechat_minigame\";"),
            once("3.3", "game-login/src/main/java/com/game/login/auth/DouyinMinigameProvider.java", "AUTH_TYPE = \"douyin_minigame\";"),
            once("3.3", "game-login/src/main/java/com/game/login/LoginConfiguration.java",
                    "providers.add(\"wechat\",", "providers.add(\"qq\",", "providers.add(\"netease\","),
            once("3.3", "game-login/src/main/java/com/game/login/auth/ExternalAuthProviders.java", "providers.put(\"satoken\","),
            once("3.3", "game-login/src/main/java/com/game/login/auth/LoginAuthenticator.java",
                    "AUTH_TYPE_PASSWORD = \"password\";", "AUTH_TYPE_ACCESS_TOKEN = \"access_token\";"),
            once("3.3", "game-login/src/test/java/com/game/login/auth/ExternalAuthProvidersTest.java",
                    "\"apple\", \"google\", \"passport\", \"wechat_minigame\", \"douyin_minigame\", \"password\", \"access_token\""),
            once("3.4", "game-player-store/src/main/java/com/game/player/store/PlayerStore.java",
                    "return Normalizer.normalize(name, Normalizer.Form.NFKC).strip().toLowerCase(Locale.ROOT);"),
            once("3.4", "game-player-store/src/test/java/com/game/player/store/PlayerStoreTest.java",
                    "nameKey(\" ＡＬＩＣＥ \")).isEqualTo(\"alice\");"),
            once("3.4", "game-guild/src/main/java/com/game/guild/rules/GuildNames.java",
                    "GoSpaces.trim(Normalizer.normalize(display, Normalizer.Form.NFKC))", "lower.appendCodePoint(Character.toLowerCase(cp));"),
            once("3.4", "game-guild/src/test/java/com/game/guild/rules/GuildNamesTest.java", "nameNorm(\"ＡＢＣ\")).isEqualTo(\"abc\");"),
            once("3.4", "game-match/src/main/java/com/game/match/tournament/TournamentRules.java",
                    "if (Character.isWhitespace(cp)) { continue; } norm.appendCodePoint(Character.toLowerCase(cp));"),
            once("3.4", "game-match/src/test/java/com/game/match/tournament/TournamentRulesTest.java", "NormalizedName(\"青云 剑派\", \"青云剑派\")"),
            once("3.5", "game-payment/src/main/java/com/game/payment/store/PaymentKeys.java",
                    "return sha256Key128(transactionId);", "return sha256Key128(\"spender|\" + pi);", "ByteBuffer.wrap(sum, 0, 16)",
                    "sha256(\"refund|\" + channelName + \"|\" + transactionId)", "return \"rf\" + HEX.formatHex(sum, 0, 15);",
                    "return orderKey(orderId) == null ? null : orderId.replace(\"-\", \"\");"),
            once("3.5", "game-payment/src/main/java/com/game/payment/channel/ChannelTypes.java",
                    "NAME_DEVPAY = \"devpay\";", "NAME_WECHAT_PAY = \"wechat_pay\";", "NAME_ALIPAY = \"alipay\";",
                    "NAME_WECHAT_MINIGAME = \"wechat_minigame\";", "NAME_DOUYIN_MINIGAME = \"douyin_minigame\";",
                    "NAME_APPLE = \"apple\";", "NAME_GOOGLE = \"google\";"),
            once("3.5", "game-payment/src/main/java/com/game/payment/channel/GoogleChannel.java",
                    "ChannelCrypto.sha256Hex(\"account:\" + Long.toUnsignedString(playerId))"),
            once("3.5", "game-payment/src/test/java/com/game/payment/PaymentServiceAndStoreTest.java",
                    "Key128(314959043592269601L, 3807249578561971725L)", "Key128(5602068709997987773L, -8727609922561015355L)",
                    "\"rf3e799fbd4e673d5aa81322f02f26e6\""),
            once("3.5", "game-payment/src/test/java/com/game/payment/PaymentChannelsAndMallHttpTest.java",
                    "\"64c1f80f38b8ecabaa88da1f81fd427c5983567c8f2f9c80629df8a6d2d49ff7\""),
            once("4.6", "game-common/src/main/java/com/game/common/GameNamespace.java",
                    "DEFAULT_VALUE = \"game\";", "int MAX_LENGTH = 28;", "REGEX = \"(?!(?:mysql|sys|public)$)[a-z][a-z0-9]{0,27}\";"),
            once("4.6", "game-common/src/test/java/com/game/common/GameNamespaceTest.java",
                    "assertThat(GameNamespace.DEFAULT_VALUE).isEqualTo(\"game\");", "isEqualTo(GameNamespace.MAX_LENGTH).isEqualTo(28);"),
            once("4.7", "deploy/compose/tidb/init.sh", "SET GLOBAL tidb_enable_check_constraint = ON;"),
            once("4.7", "deploy/compose/tidb/it-init.sh", "SET GLOBAL tidb_enable_check_constraint = ON;"),
            once("4.7", "deploy/helm/game-infra/templates/tidb.yaml", "SET GLOBAL tidb_enable_check_constraint = ON;"),
            once("4.7", "docs/ops/kubernetes.md", "SET GLOBAL tidb_enable_check_constraint = ON;"),
            once("4.7", "game-pbmysql/src/main/java/com/game/pbmysql/TidbLayout.java", "SELECT @@GLOBAL.tidb_enable_check_constraint,"),
            once("4.7", "game-pbmysql/src/main/java/com/game/pbmysql/SchemaSync.java", "TidbLayout.requireClusterSettings(conn);"),
            once("4.7", "game-data/src/main/java/com/game/data/tools/InitializeRouteAuthority.java", "TidbLayout.requireClusterSettings(connection);"),
            once("4.8", "game-pbmysql/src/main/java/com/game/pbmysql/TidbLayout.java", "_utf8mb4'a' COLLATE utf8mb4_unicode_ci = _utf8mb4'A'"),
            once("4.9", "game-pbmysql/src/main/java/com/game/pbmysql/TableSchema.java", "KEY_STRING_COLLATION = \"utf8mb4_0900_bin\";"),
            once("4.9", "game-pbmysql/src/test/java/com/game/pbmysql/CreateTableSqlTest.java",
                    "`provider` VARCHAR(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin"));

    /** 用到片号却不落库的两处：Redis 唤醒频道号；从片号反查该读哪一片。 */
    private static final Set<String> SHARD_NOT_STORED = Set.of(
            "game-scene/src/main/java/com/game/scene/asset/AssetWakePublisher.java",
            "game-scene/src/main/java/com/game/scene/storage/FinalSaveRecovery.java");

    /** 非聚簇主键和它的打散选项，在三种文件里怎么声明。 */
    private static final Map<String, Pattern> NONCLUSTERED = Map.of(
            ".java", Pattern.compile("withTiDB(?:NonclusteredPK|ShardRowIDBits|PreSplitRegions)\\("),
            ".proto", Pattern.compile("(?i)\\boption\\s*\\([\\w.]*(?:nonclustered|shard_?row_?id|pre_?split_?region)"),
            ".sql", Pattern.compile("(?i)\\b(?:NONCLUSTERED|SHARD_ROW_ID_BITS)\\b"));

    private static Path root;
    /** 各模块 src 目录下的全部文件，相对仓库根、用斜杠分隔。 */
    private static List<String> moduleFiles;

    @BeforeAll
    static void listModuleFiles() throws IOException {
        root = Files.isDirectory(Path.of("../game-discovery")) ? Path.of("..") : Path.of(".");
        Assumptions.assumeTrue(Files.isDirectory(root.resolve("game-discovery/src/main/java")), "找不到仓库根（单独构建 game-robot）");
        moduleFiles = new ArrayList<>();
        try (Stream<Path> modules = Files.list(root)) {
            for (Path src : modules.map(module -> module.resolve("src")).filter(Files::isDirectory).toList()) {
                try (Stream<Path> files = Files.walk(src)) {
                    files.filter(Files::isRegularFile).forEach(file -> moduleFiles.add(root.relativize(file).toString().replace('\\', '/')));
                }
            }
        }
        assertThat(moduleFiles).as("扫到的文件；少很多说明目录变了，这项检查已经不起作用").hasSizeGreaterThan(2_000);
    }

    @Test
    void 每一行的值_算法_金样都和登记的原文一样() throws IOException {
        List<String> problems = new ArrayList<>();
        for (Pin pin : PINS) {
            String text = read(pin.file());
            for (String snippet : pin.snippets()) {
                int found = count(text, snippet);
                if (found != pin.times()) {
                    problems.add("%s %s: found %d, expected %d: %s".formatted(pin.row(), pin.file(), found, pin.times(), snippet));
                }
            }
        }
        assertThat(problems).as("总表 %s 的哪一行、哪个文件、哪段原文对不上；怎么处理见类注释", LEDGER).isEmpty();
    }

    @Test
    void 总表每一行都有登记_登记的文件写在那一行里_点名的文件和用例都还在() throws IOException {
        String ledger = read(LEDGER);
        Map<String, String> rows = new TreeMap<>();
        Pattern.compile("(?m)^\\| \\*\\*(\\d\\.\\d+) .*$").matcher(ledger).results().forEach(row -> rows.put(row.group(1), row.group()));
        assertThat(PINS.stream().map(Pin::row).collect(Collectors.toSet())).as("登记过的行号（expected 是总表里的）").isEqualTo(rows.keySet());
        for (Pin pin : PINS) {
            assertThat(rows.get(pin.row())).as("%s 行要写明守在哪", pin.row()).contains("`" + pin.nameInLedger() + "`");
        }
        assertThat(named(ledger, "`((?:game-[a-z-]+|docs|deploy|tools|contract|\\.github)/[^`]+)`"))
                .as("总表点名的文件都要在").isNotEmpty().allSatisfy(path -> assertThat(root.resolve(path)).exists());
        assertThat(named(ledger, "`(\\w+Test)`")).as("总表点名的用例都要在").isNotEmpty().allSatisfy(test ->
                assertThat(moduleFiles).anyMatch(file -> file.contains("/src/test/java/") && file.endsWith("/" + test + ".java")));
    }

    /** 新加一处分区声明或写片号的地方最容易忘了登记，所以这两样按全仓扫，不只看登记过的文件。 */
    @Test
    void 分区声明和写片号的地方_全仓扫出来的都登记过_没有一张表声明非聚簇主键() throws IOException {
        Map<String, Integer> found = new TreeMap<>();
        List<String> nonclustered = new ArrayList<>();
        List<String> shardCalls = List.of("withTiDBHashPartitions(", "withTiDBKeyPartitions(", "WorkShard.shardOf(");
        for (String file : moduleFiles) {
            Pattern declaration = NONCLUSTERED.get(file.substring(Math.max(0, file.lastIndexOf('.'))));
            if (declaration == null || !file.contains("/src/main/") || file.startsWith("game-pbmysql/")) {
                continue; // game-pbmysql 是这几个选项自己的定义处
            }
            String text = read(file);
            if (declaration.matcher(text).find()) {
                nonclustered.add(file);
            }
            for (String call : shardCalls) {
                int times = SHARD_NOT_STORED.contains(file) ? 0 : count(text, call);
                if (times > 0) {
                    found.put(call + " " + file, times);
                }
            }
        }
        Map<String, Integer> registered = new TreeMap<>();
        for (Pin pin : PINS) {
            for (String snippet : pin.snippets()) {
                shardCalls.stream().filter(snippet::contains).forEach(call -> registered.merge(call + " " + pin.file(), pin.times(), Integer::sum));
            }
        }
        assertThat(found).as("全仓的分区声明和写片号的地方（expected 是登记过的）").isEqualTo(registered);
        // 迁移末尾的整库核对放过「自己声明了非聚簇」的表，所以不许声明只能在这里挡
        assertThat(nonclustered).as("声明了非聚簇主键或打散选项的文件").isEmpty();
    }

    private static String read(String file) throws IOException {
        return Files.readString(root.resolve(file));
    }

    private static List<String> named(String text, String regex) {
        return Pattern.compile(regex).matcher(text).results().map(match -> match.group(1)).distinct().toList();
    }

    private static int count(String text, String snippet) {
        return withoutBlanks(text).split(Pattern.quote(withoutBlanks(snippet)), -1).length - 1;
    }

    private static String withoutBlanks(String text) {
        return text.replaceAll("\\s+", "");
    }
}
