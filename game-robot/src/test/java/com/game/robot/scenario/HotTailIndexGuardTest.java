package com.game.robot.scenario;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Predicate;
import java.util.regex.MatchResult;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * 末尾热点索引的守卫（扫描仓库文件，与 {@link SchemaMigrationOrderTest} 同类；C++ 版 {@code tools/scripts/check_hot_tail_indexes.py}）。
 *
 * <p>形状是「取值少的列（或者干脆没有）+ 时间」的键，全服的写入永远落在每个取值那一段的末尾，TiDB 上就是一个 Region 扛着，加节点分不开；
 * 自增主键也一样。量小的时候测不出来，只有全服同时写才超，所以每加一条键都在这里核一次。规则与逐表的结论见
 * {@code docs/design/db-migrations.md}「TiDB 上怎么铺开」。
 *
 * <p>红了怎么办：
 * <ul>
 *   <li><b>新加的键</b>：先问有没有读者，没有就别加。有，写入又随玩家操作涨：能分区就分区（{@code TableOption.withTiDBHashPartitions}），
 *       分不了就在最前面加片号列（{@code WorkShard.shardOf} 写，{@code shardColumnFilter} / {@code allShardsColumnFilter} / {@code shardColumnRing} 读）。</li>
 *   <li><b>说得出上界</b>（例外路径才写、运营操作才写、一个玩家一生只写一两次、服务自己控制节奏）：登记进 {@link #JUDGED}，理由写清上界从哪来。
 *       「量小」「低频」「以后再看」不算理由。</li>
 *   <li><b>登记了却扫不到</b>：键已经改了或删了，登记跟着删。</li>
 *   <li><b>列名误判</b>：改 {@link #TIME_COLUMN} 或 {@link #SCATTERING_COLUMN}，并在最后一条用例里加一例。</li>
 * </ul>
 */
class HotTailIndexGuardTest {

    /** 时间类的列：时刻、期限、按天按周的周期键。 */
    private static final Pattern TIME_COLUMN =
            Pattern.compile("(?:_ms|_at|_time|_until|_deadline|_ts|_day|_date|_ymd|period_key|week_key)$|^(?:created|updated|expires?)$");
    /** 能把写入打散的列：打散过的号、自然键的哈希、账号、片号、榜单分数。zone_id 也算：每个区的人数有上界，末尾数就是区数。 */
    private static final Pattern SCATTERING_COLUMN = Pattern.compile(
            "(?:_id|_id_low|_id_high|_hi|_lo|_high|_low|shard|account|_hash|_token|stream_key|name_norm|pod_name|order_key)$|^(?:id|account)$");
    /** 名字像 ID、取值却只有几个到几百个的列：同一时刻全服写同一个值，打不散。 */
    private static final Pattern FEW_VALUED_ID = Pattern.compile("^(?:season_id|activity_id|dungeon_id|sku_id|market_id|board_id|\\w*config_id)$");
    private static final String AUTO_INCREMENT = " AUTO_INCREMENT";

    /** 为什么可以留着 → 哪些键。分区声明本身由 {@code LaunchIrreversibleParametersTest} 钉住。 */
    private static final Map<String, List<String>> JUDGED = Map.ofEntries(
            Map.entry("TiDB 上按哈希分 64 区，每条本地索引有 64 个末尾", List.of(
                    "guild_asset_op(status,next_attempt_ms,op_id,player_id)",
                    "guild_client_request(created_ms)",
                    "guild_daily_counter(period_key)",
                    "mail_asset_op(status,next_attempt_ms,op_id,player_id)",
                    "trade_asset_op(status,next_attempt_ms,op_id,player_id)",
                    "match_battle_completion(terminal_decision,result_published,retry_ms,battle_id)",
                    "match_battle_player_completion(applied,retry_ms,battle_id,player_id)",
                    "match_battle_player_completion(applied,inbox_seq,retry_ms,battle_id,player_id)",
                    "match_global_ticket(state,mode,config_id,team_size,enqueued_ms)",
                    "match_global_ticket(state,enqueued_ms,player_id)",
                    "match_global_queue_unit(state,enqueued_ms,unit_id)",
                    "match_global_ticket(state,mode,config_id,team_size,preferred_region,enqueued_ms,player_id)",
                    "match_global_queue_unit(state,mode,config_id,target_size,enqueued_ms,unit_id)",
                    "match_global_queue_unit(state,mode,config_id,target_size,preferred_region,enqueued_ms,unit_id)",
                    "match_global_join_intent(created_ms,player_id,request_high,request_low)",
                    "match_global_direct_intent(kind,created_ms,owner_id,request_high,request_low)",
                    "match_global_formation(state,retry_ms)",
                    "match_global_formation(state,spectate_public,created_ms,battle_id)",
                    "match_rating_applied(applied_at_ms)",
                    "team_action(created_ms,player_id,request_id)",
                    "team_authority(tombstone,idle_expires_ms,team_id)",
                    "team_launch(state,updated_ms,request_id)",
                    "team_launch(active,updated_ms,request_id)")),
            Map.entry("运营或审核操作才写，不随在线人数涨", List.of(
                    "announcement(created_at)",
                    "announcement(id AUTO_INCREMENT)",
                    "chat_world_retraction(accepted_ms,sender_player_id)",
                    "gm_command(command_type,created_ms,id)",
                    "gm_command(command_type,status,created_ms,id)",
                    "gm_command_audit(id AUTO_INCREMENT)",
                    "ops_job(kind,created_ms)",
                    "ops_job(status,created_ms)")),
            Map.entry("只在例外路径写，平时近空：正常入账、退款、平台先行时限内答复都不写这一行", List.of(
                    "chat_platform_recheck(accepted_ms,sender_player_id)",
                    "guild_emblem_refund_owed(created_ms)",
                    "guild_war_credit_owed(next_attempt_ms,created_ms,op_id)")),
            Map.entry("一个角色一生只在被删掉时写一次，清完即删", List.of(
                    "account_role_removal(started_ms,player_id)")),
            Map.entry("玩家主动发起的功能或发奖时才写，不是每场战斗必经", List.of(
                    "match_battle_script(review_state,submitted_ms,script_id)",
                    "match_battle_script_review(reviewed_ms,script_id,revision)",
                    "match_global_watch_request(created_ms,player_id,request_id)",
                    "match_global_watching(state,retry_ms,player_id)",
                    "match_tactical_puzzle(state,published_ms,puzzle_id)",
                    "match_tournament_reward(delivery_state,updated_ms,reward_id)",
                    "match_trial_challenge_card(expires_ms)")),
            Map.entry("没有申请注销的行三列恒为 0，按索引尾部自带的账号主键散开；申请与到期才写时间", List.of(
                    "account(deletion_state,deletion_execute_after_ms,deletion_lease_until_ms)")),
            Map.entry("一个玩家一生只建一两次行；改好友数的条目按建号时间散在段内", List.of(
                    "friend_capacity(friend_count,created_ms)")),
            Map.entry("封榜时成批插入，一次至多 1 万行；发奖由服务自己的循环按批领取", List.of(
                    "rank_mail_reward(status,next_attempt_ms)")),
            Map.entry("一种物品一个末尾，有几百上千个；没有成交结案的行 fill_settled_ms 恒为 0，按打散的合同号散开", List.of(
                    "trade_commerce(item_config_id,currency_type,fill_settled_ms,commerce_id)")));

    record Key(String table, List<String> columns) {

        /** 这条键的写入是不是都落在末尾：第一个时间列之前没有能打散的列。没有时间列的不算。 */
        boolean hotTail() {
            for (String column : columns) {
                if (column.endsWith(AUTO_INCREMENT) || TIME_COLUMN.matcher(column).find()) {
                    return true;
                }
                if (SCATTERING_COLUMN.matcher(column).find() && !FEW_VALUED_ID.matcher(column).find()) {
                    return false;
                }
            }
            return false;
        }

        @Override
        public String toString() {
            return table + "(" + String.join(",", columns) + ")";
        }
    }

    @Test
    void 末尾热点的键_要么改掉要么登记说得出上界的理由() throws IOException {
        Path root = Files.isDirectory(Path.of("../game-discovery")) ? Path.of("..") : Path.of(".");
        Assumptions.assumeTrue(Files.isDirectory(root.resolve("game-discovery/src/main/java")), "找不到仓库根（单独构建 game-robot）");
        List<Key> keys = keysOfEveryTable(root);
        assertThat(keys.stream().map(Key::table).distinct()).as("认出的表；少很多说明表定义的写法变了，这项检查已经不起作用").hasSizeGreaterThan(180);
        assertThat(keys).as("认出的键").hasSizeGreaterThan(400);
        Set<String> hot = keys.stream().filter(Key::hotTail).map(Key::toString).collect(Collectors.toCollection(TreeSet::new));
        Set<String> judged = JUDGED.values().stream().flatMap(List::stream).collect(Collectors.toCollection(TreeSet::new));
        assertThat(hot).as("现在扫到的末尾热点键（expected 是登记过的）；怎么处理见类注释").containsExactlyInAnyOrderElementsOf(judged);
    }

    /** 三种来源：代码里登记过的 proto 行类型、表名与键写在登记代码里的（组队）、手写 SQL 脚本。 */
    private static List<Key> keysOfEveryTable(Path root) throws IOException {
        String mainSources = String.join("\n", AlertRuleMetricsTest.mainSources(root).values());
        // game-proto 里还有 C++ 版自己的表定义，只有 Java 代码用到的才是 Java 的表
        Set<String> used = Pattern.compile("\\b(\\w+)\\.(?:getDefaultInstance\\(\\)|class\\b)").matcher(mainSources).results()
                .map(m -> m.group(1)).collect(Collectors.toSet());
        List<Key> keys = new ArrayList<>(codeKeys(mainSources));
        try (Stream<Path> modules = Files.list(root)) {
            for (Path module : modules.filter(m -> m.getFileName().toString().startsWith("game-")).sorted().toList()) {
                for (String proto : read(module.resolve("src/main/proto"), ".proto")) {
                    keys.addAll(protoKeys(proto, used::contains));
                }
                for (String script : read(module.resolve("src/main/resources/db"), ".sql")) {
                    keys.addAll(ddlKeys(script));
                }
            }
        }
        return keys;
    }

    private static List<String> read(Path directory, String suffix) throws IOException {
        if (!Files.isDirectory(directory)) {
            return List.of();
        }
        List<String> contents = new ArrayList<>();
        try (Stream<Path> files = Files.walk(directory)) {
            for (Path file : files.filter(f -> f.toString().endsWith(suffix)).sorted().toList()) {
                contents.add(Files.readString(file, StandardCharsets.UTF_8));
            }
        }
        return contents;
    }

    /** 第 2 组是消息体；写在一行里的消息没有第 2 组（不会是表，单列出来免得把下一条消息吞进去）。 */
    private static final Pattern MESSAGE = Pattern.compile("(?ms)^message\\s+(\\w+)\\s*\\{(?:[^\\n]*}\\s*?$|(.*?)^})");
    private static final Pattern LITERAL = Pattern.compile("\"([^\"]*)\"");

    static List<Key> protoKeys(String proto, Predicate<String> registered) {
        List<Key> keys = new ArrayList<>();
        MESSAGE.matcher(proto).results().filter(m -> m.group(2) != null && registered.test(m.group(1))).forEach(m -> {
            String table = option(m.group(2), "table_name", "TableName");
            if (!table.isEmpty()) {
                keys.add(new Key(table, columns(option(m.group(2), "primary_key", "PrimaryKey"))));
                for (String several : List.of(option(m.group(2), "unique_key", "UniqueKey"), option(m.group(2), "index", "Index"))) {
                    Stream.of(several.split(";")).filter(key -> !key.isBlank()).forEach(key -> keys.add(new Key(table, columns(key))));
                }
            }
        });
        return keys;
    }

    /** 两套选项名：Java 自己的表用 {@code proto2mysql.*}，同步自 C++ 仓的用 {@code Option*}。没写返回空串；写成几段的字面量接起来。 */
    private static String option(String body, String name, String upstreamName) {
        Matcher m = Pattern.compile("(?m)^\\s*option\\s*\\(\\s*(?:proto2mysql\\." + name + "|Option" + upstreamName
                + ")\\s*\\)\\s*=\\s*((?:\"[^\"]*\"\\s*)+);").matcher(body);
        return m.find() ? literals(m.group(1)).collect(Collectors.joining()) : "";
    }

    private static Stream<String> literals(String text) {
        return LITERAL.matcher(text).results().map(m -> m.group(1));
    }

    private static List<String> columns(String key) {
        return Stream.of(key.split(",")).map(c -> c.replaceAll("\\(\\d+\\)|[`\\s]", "")).toList();
    }

    private static final Pattern TABLE_IN_CODE =
            Pattern.compile("(?s)register\\(\\w+\\.getDefaultInstance\\(\\)\\s*,\\s*TableOption\\.withTableName\\(\"(\\w+)\"\\)(.*?)\\);");
    private static final Pattern KEY_IN_CODE = Pattern.compile("\\.with(PrimaryKey|UniqueKey|Indexes)\\(([^)]*)\\)");

    static List<Key> codeKeys(String sources) {
        List<Key> keys = new ArrayList<>();
        TABLE_IN_CODE.matcher(sources).results().forEach(table -> KEY_IN_CODE.matcher(table.group(2)).results().forEach(key -> {
            if (key.group(1).equals("PrimaryKey")) { // 主键一列一个参数，别的一条键一个参数
                keys.add(new Key(table.group(1), literals(key.group(2)).toList()));
            } else {
                literals(key.group(2)).forEach(one -> keys.add(new Key(table.group(1), columns(one))));
            }
        }));
        return keys;
    }

    private static final Pattern CREATE_TABLE = Pattern.compile("CREATE TABLE(?: IF NOT EXISTS)?\\s+`?(\\w+)`?\\s*\\(");
    private static final Pattern DDL_KEY = Pattern.compile(
            "\\b(?:PRIMARY KEY|UNIQUE KEY|UNIQUE INDEX|UNIQUE|KEY|INDEX)\\s*`?\\w*`?\\s*\\(((?:[^()]|\\(\\d+\\))*)\\)");
    private static final Pattern COLUMN_PRIMARY_KEY = Pattern.compile("(?:^|,)\\s*`?(\\w+)`?\\s+[A-Z]+[^,]*?\\bPRIMARY KEY\\b");
    private static final Pattern COLUMN_AUTO_INCREMENT = Pattern.compile("(?:^|,)\\s*`?(\\w+)`?\\s+[^,]*?\\bAUTO_INCREMENT\\b");

    static List<Key> ddlKeys(String script) {
        String sql = script.replaceAll("--[^\\n]*", "");
        List<Key> keys = new ArrayList<>();
        for (MatchResult create : CREATE_TABLE.matcher(sql).results().toList()) {
            int end = create.end();
            for (int depth = 1; end < sql.length() && depth > 0; end++) {
                depth += sql.charAt(end) == '(' ? 1 : sql.charAt(end) == ')' ? -1 : 0;
            }
            String body = sql.substring(create.end(), end - 1);
            String table = create.group(1);
            DDL_KEY.matcher(body).results().forEach(m -> keys.add(new Key(table, columns(m.group(1)))));
            COLUMN_PRIMARY_KEY.matcher(body).results().forEach(m -> keys.add(new Key(table, List.of(m.group(1)))));
            COLUMN_AUTO_INCREMENT.matcher(body).results().forEach(m -> keys.add(new Key(table, List.of(m.group(1) + AUTO_INCREMENT))));
        }
        return keys;
    }

    @Test
    void 三种来源都读得出键_形状判得对() {
        assertThat(protoKeys("""
                message ARow {
                  option (proto2mysql.table_name) = "a";
                  option (proto2mysql.primary_key) = "player_id";
                  option (proto2mysql.index) = "status,created_ms;"
                                               "work_shard,status,due_ms";
                  // option (proto2mysql.unique_key) = "commented_out";
                  uint64 player_id = 1;
                }
                message OneLine { uint64 id = 1; }
                message BRow {
                  option (OptionTableName) = "b";
                  option (OptionPrimaryKey) = "id";
                }
                message Unused {
                  option (OptionTableName) = "unused";
                  option (OptionPrimaryKey) = "id";
                }
                """, Set.of("ARow", "OneLine", "BRow")::contains)).hasToString("[a(player_id), a(status,created_ms), a(work_shard,status,due_ms), b(id)]");
        assertThat(codeKeys("""
                db.register(CRow.getDefaultInstance(),TableOption.withTableName("c"),TableOption.withPrimaryKey("player_id","team_id"),
                        TableOption.withIndexes("created_ms","team_id,created_ms"),TableOption.withTiDBPresplit(TidbLayout.scatteredIdCuts()));
                """)).hasToString("[c(player_id,team_id), c(created_ms), c(team_id,created_ms)]");
        assertThat(ddlKeys("""
                CREATE TABLE IF NOT EXISTS d (
                  id BIGINT NOT NULL AUTO_INCREMENT, -- KEY commented(created_at)
                  name VARCHAR(64) NOT NULL,
                  PRIMARY KEY (id), UNIQUE KEY uk_name (name(8)), KEY idx_time (created_at),
                  CHECK (id > 0)
                ) ENGINE = InnoDB;
                CREATE TABLE e (order_sn VARCHAR(36) PRIMARY KEY);
                """)).hasToString("[d(id), d(name), d(created_at), d(id AUTO_INCREMENT), e(order_sn)]");

        assertThat(Stream.of("status,created_ms", "period_key", "season_id,updated_ms", "item_config_id,created_at", "id AUTO_INCREMENT")
                .allMatch(key -> new Key("t", Arrays.asList(key.split(","))).hotTail())).as("写入都落在末尾").isTrue();
        assertThat(Stream.of("player_id,created_ms", "work_shard,status,due_ms", "zone_id,status,expires_at_ms", "status,op_id", "status")
                .noneMatch(key -> new Key("t", Arrays.asList(key.split(","))).hotTail())).as("打得散，或者没有时间列").isTrue();
    }
}
