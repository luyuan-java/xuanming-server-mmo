package com.game.guild.asset.fix;

import com.game.api.asset.AssetOpSignatures;
import com.game.api.proto.AssetOutcome;
import com.game.common.deadline.Deadline;
import com.game.guild.asset.AssetOp;
import com.game.guild.asset.AssetOpDecisions;
import com.game.guild.asset.AssetOpStatus;
import com.game.guild.asset.GuildAssetStore;
import com.game.guild.asset.ManualResolution;
import com.game.guild.asset.QuietWitness;
import com.game.guild.store.pb.GuildAssetOpRow;
import com.game.guild.store.pb.GuildAssetOpStatus;
import com.game.player.store.asset.ManualOpEvidence;
import com.game.player.store.asset.ManualOpEvidence.Verdict;
import com.game.player.store.asset.PersistedAssetLedgerReader.Owned;
import com.game.player.store.asset.PersistedAssetLedgerReader.Read;
import com.google.protobuf.InvalidProtocolBufferException;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongFunction;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 帮会资产指令（{@code game.guild_asset_op}）卡死行的人工终结工具 assetopfix（基线 {@code go/guild/cmd/assetopfix/main.go}；
 * guild-economy-spec §2.12、§7.10；裁决 D4：v1 只做 CLI、进程里不挂人工终结入口；Q11：game-guild 内的第二个主类）。
 *
 * <p>为什么需要它：scene 对某个 seq 回 UNKNOWN（窗口已过 / 信封非法）时，重投循环走 ALERT、按 max-backoff 反复重排、永不终结；同一玩家同一条流累计
 * 16 行未决后，新的捐献 / 兑换全被 14026 挡住。UNKNOWN 的 seq，scene 以后也不会再应用，唯一的疑问是「以前有没有应用过」。
 *
 * <p>凭什么判：只认这名玩家已提交的资产账本（{@link ManualOpEvidence}，与交易的同名工具共用一份规则），不认资产流水——流水会积压、也会丢个别
 * 记录，没有流水证明不了没应用过。账本支持哪种结局才能选哪种；支持不了任何一种的行留着逐件核对，本工具终结不了，{@code -force} 也不行。
 *
 * <p>边界：只连 MySQL 与缓存 Redis（终结会改帮会资金 / 成员帮贡，必须失效缓存；Redis 连不上拒绝执行）；不起 Spring / Dubbo、不连 scene / Kafka，
 * <b>不推送</b>。人工终结<b>不置 durable</b>，只开放 applied / aborted 两种结局（裁决 E：REJECTED 是 scene 的判定、PARTIAL 需逐件核对）；
 * 对侧账与自动终结共用 {@link GuildAssetStore#resolveManuallyIfQuiet} 里的同一个 terminate（同一把 {@code status = PENDING} 的 CAS，只有一个赢家）。
 *
 * <p>用法（同一个 jar，换主类）：
 * <pre>
 * # 发布镜像里：jar 已解开，直接指定主类。单独起一个同镜像的临时 Pod，不要进服务 Pod 里跑（两个 JVM 共用一份内存上限）
 * java -cp /app/app.jar com.game.guild.asset.fix.AssetOpFixMain \
 *     [-f application.yaml] [-expect-database &lt;库名&gt;] list [-min-age-min 60] [-limit 50]
 * ... resolve -op &lt;op_id&gt; -as applied|aborted -operator &lt;名字&gt; -reason &lt;依据&gt; -confirm &lt;op_id&gt; -txlog-checked [-force]
 * # 本机打出来的可执行 jar：依赖还在包里，要经 PropertiesLauncher
 * java -cp game-guild.jar -Dloader.main=com.game.guild.asset.fix.AssetOpFixMain org.springframework.boot.loader.launch.PropertiesLauncher ...
 * </pre>
 * 库账号是人工修复专用的，不是服务进程的写者账号：只从环境变量 {@code MMORPG_SQL_REPAIR_USER} / {@code _PASSWORD} / {@code _PRINCIPAL} 读，
 * 要哪些凭据由 {@code AuthorityDataSource.fromEnvironment} 定（所有人工修复工具共用）。其余配置与服务进程同一份（缺省读 jar 里的 {@code application.yaml}，环境变量 / {@code -D} 覆盖规则同 Spring Boot）。部署命名空间（{@code game.namespace} /
 * {@code GAME_NAMESPACE}，缓存键前缀与库名）与服务进程同口径绑定（{@code GameNamespaceBinder}：{@code -D} 系统属性、环境变量，最后是 {@code -f} 的 yaml）
 * 并校验，非法退出 2；用它构造缓存键（{@code RedisKeys}）。
 * 连上库后核对 {@code DATABASE()} 等于期望库名（规格：库名 = 命名空间；{@code -expect-database} 只是给库名偏离规格的存量部署的应急开关），
 * 不一致退出 2、不连 Redis。
 *
 * <p>退出码：0 成功；1 执行出错（含读不到账本）；2 参数不合法、前置或证据不满足（含缺 {@code -txlog-checked}）；3 行已不在 PENDING，或读证据之后
 * 有人动过它，本次未做任何改动。
 */
public final class AssetOpFixMain {

    private static final Logger log = LoggerFactory.getLogger(AssetOpFixMain.class);

    static final int EXIT_OK = 0;
    static final int EXIT_ERROR = 1;
    static final int EXIT_REJECTED = 2;
    static final int EXIT_NOT_PENDING = 3;

    /** 只终结创建早于 30 分钟前的行：更新的行循环还在正常重试，人工插手只会和它抢同一行。 */
    static final long RESOLVE_MIN_AGE_MS = 30L * 60_000L;
    /**
     * 只处理「反复 UNKNOWN」的行（{@code -force} 只跳过这一条）：离线、背包满、战斗中这些循环自己会收口，不该由人判结局。
     * 没拿到答复的投递记 RETRY，所以投过这么多次、last_outcome 仍是 0 的，只剩 scene 答不知道与坏流号。
     */
    static final int RESOLVE_MIN_ATTEMPTS = 10;
    static final int LIST_DEFAULT_MIN_AGE_MIN = 60;
    static final int LIST_DEFAULT_LIMIT = 50;
    static final int LIST_MAX_LIMIT = 500;
    /** 一次 list / resolve 的总预算（Store 内部每条 SQL 另有子预算：读 1000 ms、人工终结事务 2000 ms）。 */
    static final long OP_TIMEOUT_MS = 15_000L;

    static final String USAGE = """
            usage: assetopfix [-f <config yaml>] [-expect-database <database>] list [-min-age-min 60] [-limit 50]
                   assetopfix [-f <config yaml>] [-expect-database <database>] resolve -op <op_id> -as applied|aborted \\
                       -operator <name> -reason <basis> -confirm <op_id> -txlog-checked [-force]

            assetopfix finalizes stuck guild asset op (guild_asset_op) rows by hand (docs/porting/guild-economy-spec.md 2.12).

            The database account is the one reserved for manual repairs, read only from MMORPG_SQL_REPAIR_USER, MMORPG_SQL_REPAIR_PASSWORD
            and MMORPG_SQL_REPAIR_PRINCIPAL (user@host).
            The namespace is bound like in the service process and must be the same: -Dgame.namespace, then the environment variable
            GAME_NAMESPACE, then the -f yaml (default game). The database name must equal the namespace; for a deployment whose
            database name deviates, pass it with -expect-database.

            The only evidence is the player's committed asset ledger (player_state), not the transaction log: a missing log record
            does not prove that the op was never applied.
              -as applied: the ledger records this seq as applied in full and the receipt matches this row's request;
              -as aborted: the ledger records it as rejected and the receipt matches; or no scene holds the player, the ledger has
                           never seen this seq, nobody holds the lease and the last possible send was more than 30 minutes ago.
                           Before finalizing on the latter ground, the tool waits twice the lease (at least 1 minute) and reads the
                           row and the ledger again.
              Rows the ledger cannot settle (slid out of the window, epoch mismatch, player still on a scene, partial grant) are never
              finalized.

            resolve preconditions (any one unmet refuses and changes nothing):
              the row exists and is PENDING; it was created more than 30 minutes ago;
              last_outcome = UNKNOWN(0) and attempts >= 10 (-force skips only this one; evidence is still checked);
              the committed ledger supports the chosen outcome;
              -confirm equals -op (second confirmation);
              -txlog-checked is given (without it the tool prints the checklist and exits).

            yes in list only means the preconditions and evidence are met; before acting, still confirm per step 0 of the checklist
            that scene is reachable and the loop still raises the UNKNOWN alert.

            exit codes: 0 success; 1 execution error (including an unreadable ledger); 2 arguments, preconditions or evidence not met;
            3 the row is no longer PENDING or someone claimed it after the evidence was read, nothing changed.
            """;

    /**
     * 按配置连上 MySQL 与缓存 Redis，给出 Store；失败抛异常（消息不含口令与连接串原文）。
     * expectDatabase 是 {@code -expect-database}，null = 取部署命名空间。
     */
    @FunctionalInterface
    interface StoreOpener {
        OpenedStore open(String configPath, String expectDatabase) throws Exception;
    }

    /** 打开 Store 前的前置条件不满足（部署命名空间非法、库名核对不过）：退出 2，不连 Redis、不改数据。 */
    static final class PreconditionException extends IllegalStateException {
        PreconditionException(String message) {
            super(message);
        }
    }

    /** 判「从未应用」之前在本机单调时钟上等。 */
    @FunctionalInterface
    interface ObserveWaiter {
        void awaitMillis(long millis) throws InterruptedException;
    }

    /**
     * @param ledger    读一名玩家的写权与已提交账本，不抛异常
     * @param resources 退出前要关掉的连接
     * @param leaseMs   投递循环领一行的租约：观察窗口与安静间隔按它算
     */
    record OpenedStore(GuildAssetStore store, LongFunction<Owned> ledger, AutoCloseable resources, long leaseMs) {
    }

    private AssetOpFixMain() {
    }

    public static void main(String[] args) {
        logToStderr();
        System.exit(run(args, System.out, System.err, AssetOpFixEnvironment::open, System::currentTimeMillis, Thread::sleep));
    }

    /**
     * 没有 Spring 上下文：日志改走 stderr（stdout 只留表格、审计行与结论，便于直接贴进工单），连接池 / Redis 客户端的启动噪音压到 WARN。
     * 审计行另以 ERROR 级进日志，部署侧采集 stderr 即可检索。
     */
    private static void logToStderr() {
        if (!(LoggerFactory.getILoggerFactory() instanceof ch.qos.logback.classic.LoggerContext context)) {
            return;
        }
        context.reset();
        ch.qos.logback.classic.encoder.PatternLayoutEncoder encoder = new ch.qos.logback.classic.encoder.PatternLayoutEncoder();
        encoder.setContext(context);
        encoder.setPattern("%d{yyyy-MM-dd'T'HH:mm:ss.SSSXXX} %-5level [guild-assetopfix] %logger{36} - %msg%n");
        encoder.start();
        ch.qos.logback.core.ConsoleAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
                new ch.qos.logback.core.ConsoleAppender<>();
        appender.setContext(context);
        appender.setTarget("System.err");
        appender.setEncoder(encoder);
        appender.start();
        ch.qos.logback.classic.Logger root = context.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        root.setLevel(ch.qos.logback.classic.Level.INFO);
        root.addAppender(appender);
        context.getLogger("org.redisson").setLevel(ch.qos.logback.classic.Level.WARN);
        context.getLogger("com.alibaba.druid").setLevel(ch.qos.logback.classic.Level.WARN);
        context.getLogger("io.netty").setLevel(ch.qos.logback.classic.Level.WARN);
    }

    /** 可测的入口：不调 {@code System.exit}，返回退出码。 */
    static int run(String[] args, PrintStream out, PrintStream err, StoreOpener opener, LongSupplier clockMs,
                   ObserveWaiter waiter) {
        Flags global = new Flags(Map.of("f", false, "expect-database", false, "h", true, "help", true));
        String error = global.parse(args, 0);
        if (error != null) {
            err.println(error);
            err.print(USAGE);
            return EXIT_REJECTED;
        }
        if (global.bool("h") || global.bool("help")) {
            out.print(USAGE);
            return EXIT_OK;
        }
        List<String> rest = global.positional();
        if (rest.isEmpty()) {
            err.print(USAGE);
            return EXIT_REJECTED;
        }
        String configPath = global.string("f");
        String expectDatabase = global.string("expect-database");
        if (expectDatabase != null && expectDatabase.isBlank()) {
            err.println("-expect-database must not be empty");
            return EXIT_REJECTED;
        }
        String[] sub = rest.subList(1, rest.size()).toArray(String[]::new);
        // 子命令参数先于连库解析：参数写错不该先去碰数据库
        return switch (rest.getFirst()) {
            case "list" -> {
                ListOptions o = parseList(sub, err);
                yield o == null ? EXIT_REJECTED
                        : withStore(opener, configPath, expectDatabase, err, opened -> runList(opened, o, out, err, clockMs));
            }
            case "resolve" -> {
                ResolveOptions o = parseResolve(sub, err);
                yield o == null ? EXIT_REJECTED
                        : withStore(opener, configPath, expectDatabase, err, opened -> runResolve(opened, o, out, err, clockMs, waiter));
            }
            default -> {
                err.println("Unknown subcommand \"" + rest.getFirst() + "\"");
                err.println();
                err.print(USAGE);
                yield EXIT_REJECTED;
            }
        };
    }

    private interface StoreCommand {
        int run(OpenedStore opened);
    }

    private static int withStore(StoreOpener opener, String configPath, String expectDatabase, PrintStream err, StoreCommand command) {
        OpenedStore opened;
        try {
            opened = opener.open(configPath, expectDatabase);
        } catch (PreconditionException e) {
            err.println(e.getMessage());
            return EXIT_REJECTED;
        } catch (Exception e) {
            err.println(e.getMessage() == null ? e.toString() : e.getMessage());
            return EXIT_ERROR;
        }
        try {
            return command.run(opened);
        } finally {
            try {
                opened.resources().close();
            } catch (Exception e) {
                err.println("Closing the connections failed (ignored): " + e);
            }
        }
    }

    // ================================================================ list

    record ListOptions(int minAgeMin, int limit) {
    }

    static ListOptions parseList(String[] args, PrintStream err) {
        Flags flags = new Flags(Map.of("min-age-min", false, "limit", false));
        String error = flags.parse(args, 0);
        if (error != null) {
            err.println(error);
            return null;
        }
        if (!flags.positional().isEmpty()) {
            err.println("list does not accept positional arguments: " + flags.positional());
            return null;
        }
        Integer minAge = flags.integer("min-age-min", LIST_DEFAULT_MIN_AGE_MIN, err);
        Integer limit = flags.integer("limit", LIST_DEFAULT_LIMIT, err);
        if (minAge == null || limit == null) {
            return null;
        }
        if (minAge < 0) {
            err.println("-min-age-min must not be negative (got " + minAge + ")");
            return null;
        }
        if (limit < 1 || limit > LIST_MAX_LIMIT) {
            err.println("-limit must be within [1, " + LIST_MAX_LIMIT + "] (got " + limit + ")");
            return null;
        }
        return new ListOptions(minAge, limit);
    }

    static int runList(OpenedStore opened, ListOptions o, PrintStream out, PrintStream err, LongSupplier clockMs) {
        long nowMs = clockMs.getAsLong();
        long createdBeforeMs = nowMs - o.minAgeMin() * 60_000L;
        Deadline budget = Deadline.after(OP_TIMEOUT_MS);
        List<GuildAssetOpRow> rows;
        try {
            rows = opened.store().listStuck(createdBeforeMs, o.limit(), budget);
        } catch (RuntimeException e) {
            err.println("Failed to list unresolved rows: " + e);
            return EXIT_ERROR;
        }
        if (rows.isEmpty()) {
            out.println("No PENDING rows created more than " + o.minAgeMin() + " minutes ago");
            return EXIT_OK;
        }
        // 一名玩家只读一次账本；库慢时预算用完就不再逐个等到超时。读不到的行记 error、命令以 1 退出，别把残缺的表当完整结论
        Map<Long, Owned> ledgers = new HashMap<>();
        boolean incomplete = false;
        // 表头与取值只用 ASCII：按字符数对齐，中文双宽字符会把列挤歪
        List<String[]> table = new ArrayList<>();
        table.add(new String[] {"op_id", "player_id", "guild_id", "stream", "epoch", "seq", "kind", "attempts", "last_outcome",
                "last_reason", "age_min", "evidence", "allowed", "resolvable"});
        for (GuildAssetOpRow r : rows) {
            Owned owned = budget.expired() ? ledgers.get(r.getPlayerId())
                    : ledgers.computeIfAbsent(r.getPlayerId(), opened.ledger()::apply);
            boolean unreadable = owned == null || owned.ledger() instanceof Read.Failed;
            incomplete |= unreadable;
            Verdict verdict = unreadable ? Verdict.NONE : judge(owned, r, nowMs, opened.leaseMs()).verdict();
            table.add(new String[] {u(r.getOpId()), u(r.getPlayerId()), u(r.getGuildId()), Integer.toUnsignedString(r.getStream()),
                    u(r.getStreamEpoch()), u(r.getSeq()), r.getKind().name(), Integer.toUnsignedString(r.getAttempts()),
                    Integer.toUnsignedString(r.getLastOutcome()), Integer.toUnsignedString(r.getLastReason()),
                    Long.toString(ageMinutes(r.getCreatedMs(), nowMs)), unreadable ? "error" : verdict.label(), verdict.allowedAs(),
                    resolvableLabel(r, verdict, nowMs)});
        }
        printTable(out, table);
        out.println();
        out.println(rows.size() + " rows total. evidence comes from the player's committed asset ledger (player_state), the transaction log is"
                + " only a lead. allowed = the only -as the evidence supports. resolvable: yes = row preconditions and evidence both met;"
                + " force = only missing the repeated UNKNOWN condition, add -force when manual intervention is required (evidence is still"
                + " required); no = cannot be finalized with this tool.");
        out.println("yes does not mean manual finalization is appropriate: first confirm the scene node is reachable and the guild log still"
                + " reports \"Scene returned UNKNOWN; not finalizing op_id=<id>\".");
        if (incomplete) {
            err.println("Some committed ledgers could not be read; their rows are marked evidence=error and are not resolvable.");
            return EXIT_ERROR;
        }
        return EXIT_OK;
    }

    /** 行上的前置与证据合起来看：证据不支持任何结局时一律 no。 */
    static String resolvableLabel(GuildAssetOpRow r, Verdict verdict, long nowMs) {
        if (verdict.allowedAs().equals("none") || checkResolvable(r, nowMs, true) != null) {
            return "no";
        }
        return checkResolvable(r, nowMs, false) == null ? "yes" : "force";
    }

    // ================================================================ 证据

    private static ManualOpEvidence readEvidence(OpenedStore opened, GuildAssetOpRow row, long nowMs) {
        Owned owned = opened.ledger().apply(row.getPlayerId());
        if (owned.ledger() instanceof Read.Failed failed) {
            throw new IllegalStateException("the committed asset ledger of player_id=" + u(row.getPlayerId()) + " is unreadable: "
                    + failed.reason(), failed.cause());
        }
        return judge(owned, row, nowMs, opened.leaseMs());
    }

    private static ManualOpEvidence judge(Owned owned, GuildAssetOpRow r, long nowMs, long leaseMs) {
        AssetOp op;
        try {
            op = AssetOp.of(r);
        } catch (InvalidProtocolBufferException e) {
            return ManualOpEvidence.none("the payload of the row cannot be decoded, its receipt cannot be checked");
        }
        return ManualOpEvidence.judge(owned, new ManualOpEvidence.Op(op.stream(), op.streamEpoch(), op.seq(), op.opId(),
                AssetOpSignatures.requestDigest(op.request()), false, op.lastReason() == AssetOpDecisions.REASON_PARTIAL_APPLIED,
                op.lastSendMs(), r.getLeaseUntilMs()), nowMs, leaseMs);
    }

    private static String describe(ManualOpEvidence evidence) {
        return evidence.verdict().label() + " (allows -as " + evidence.verdict().allowedAs() + "): " + evidence.detail();
    }

    // ================================================================ resolve

    record ResolveOptions(long opId, String as, AssetOpStatus status, String operator, String reason, boolean txlogChecked,
                          boolean force) {
    }

    static ResolveOptions parseResolve(String[] args, PrintStream err) {
        Map<String, Boolean> spec = new LinkedHashMap<>();
        spec.put("op", false);
        spec.put("as", false);
        spec.put("operator", false);
        spec.put("reason", false);
        spec.put("confirm", false);
        spec.put("txlog-checked", true);
        spec.put("force", true);
        Flags flags = new Flags(spec);
        String error = flags.parse(args, 0);
        if (error != null) {
            err.println(error);
            return null;
        }
        if (!flags.positional().isEmpty()) {
            err.println("resolve does not accept positional arguments: " + flags.positional());
            return null;
        }
        Long opId = flags.unsignedLong("op", 0, err);
        Long confirm = flags.unsignedLong("confirm", 0, err);
        if (opId == null || confirm == null) {
            return null;
        }
        if (opId == 0) {
            err.println("Missing -op");
            return null;
        }
        String as = flags.string("as");
        AssetOpStatus status = finalStatusOf(as);
        if (status == null) {
            err.println("-as must be applied or aborted (got \"" + (as == null ? "" : as) + "\")");
            return null;
        }
        String operator = flags.string("operator");
        if (operator == null || operator.isBlank()) {
            err.println("Missing -operator: manual finalization must record the operator");
            return null;
        }
        // 操作人按原样进审计行：带换行 / 控制字符就能伪造出第二条 [AssetOpManual]，所以直接拒绝（长度上限由 ManualResolution 统一校验）
        if (hasControl(operator)) {
            err.println("-operator must not contain newlines or control characters");
            return null;
        }
        String reason = flags.string("reason");
        if (reason == null || reason.isBlank()) {
            err.println("Missing -reason: manual finalization must state its evidence");
            return null;
        }
        if (!confirm.equals(opId)) {
            err.println("Confirmation failed: -confirm (" + u(confirm) + ") must equal -op (" + u(opId) + ")");
            return null;
        }
        return new ResolveOptions(opId, as, status, operator, reason, flags.bool("txlog-checked"), flags.bool("force"));
    }

    /** 只开放两种人工结局（裁决 E）。null = 非法。 */
    static AssetOpStatus finalStatusOf(String as) {
        if ("applied".equals(as)) {
            return AssetOpStatus.APPLIED;
        }
        if ("aborted".equals(as)) {
            return AssetOpStatus.ABORTED;
        }
        return null;
    }

    static int runResolve(OpenedStore opened, ResolveOptions o, PrintStream out, PrintStream err, LongSupplier clockMs,
                          ObserveWaiter waiter) {
        GuildAssetOpRow row;
        ManualOpEvidence evidence;
        try {
            row = opened.store().getOp(o.opId(), Deadline.after(OP_TIMEOUT_MS)).orElse(null);
            if (row == null) {
                err.println("op_id=" + u(o.opId()) + " does not exist");
                return EXIT_REJECTED;
            }
            long nowMs = clockMs.getAsLong();
            String refused = checkResolvable(row, nowMs, o.force());
            if (refused != null) {
                err.println("Refusing to finalize op_id=" + u(o.opId()) + ": " + refused);
                return EXIT_REJECTED;
            }
            evidence = readEvidence(opened, row, nowMs);
        } catch (RuntimeException e) {
            err.println("Failed to read op_id=" + u(o.opId()) + " or its evidence, no changes made: " + e);
            return EXIT_ERROR;
        }
        if (!evidence.verdict().allowedAs().equals(o.as())) {
            err.println("Refusing to finalize op_id=" + u(o.opId()) + " as " + o.as() + ": " + describe(evidence));
            return EXIT_REJECTED;
        }
        if (!o.txlogChecked()) {
            printChecklist(err, row, evidence);
            return EXIT_REJECTED;
        }

        ManualResolution resolution = new ManualResolution(o.opId(), o.status(), o.operator(), o.reason());
        String finalized = "false";
        String refusal = null;
        String failure = resolution.validate();
        if (failure == null) {
            try {
                Observed observed = observe(opened, row, evidence, err, clockMs, waiter);
                refusal = observed.refusal();
                if (refusal == null) {
                    // 从这里起抛异常就说不清写没写成（提交的答复可能丢在路上）
                    finalized = "unknown";
                    boolean done = opened.store().resolveManuallyIfQuiet(resolution, observed.witness(), clockMs.getAsLong(),
                            Deadline.after(OP_TIMEOUT_MS)).finalized();
                    finalized = String.valueOf(done);
                    refusal = done ? null : "it is no longer PENDING, or it was claimed after the evidence was read";
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                failure = "the observation window was interrupted";
            } catch (RuntimeException e) {
                failure = e.toString();
            }
        }

        // 审计行无论成败都打（ERROR 级确保进日志检索），并原样打到 stdout 供贴进运维工单；凭什么判的、跳过了哪条前置，事后追责必须看得到
        String audit = "[AssetOpManual] operator=" + o.operator() + " op_id=" + u(row.getOpId()) + " player_id=" + u(row.getPlayerId())
                + " stream=" + Integer.toUnsignedString(row.getStream()) + " seq=" + u(row.getSeq()) + " kind=" + row.getKindValue()
                + " as=" + o.as() + " reason=" + quote(o.reason()) + " evidence=" + evidence.verdict().label()
                + " evidence_source=player_state finalized=" + finalized + " force=" + o.force();
        log.error(audit);
        out.println(audit);

        if (failure != null) {
            String known = finalized.equals("unknown") ? "it may or may not be finalized, rerun to see where it stands" : "no changes made";
            log.error("[AssetOpManual] op_id={} manual finalization failed, {}: {}", u(o.opId()), known, failure);
            err.println("Manual finalization failed op_id=" + u(o.opId()) + ", " + known + ": " + failure);
            return EXIT_ERROR;
        }
        if (refusal != null) {
            log.error("[AssetOpManual] op_id={} not finalized: {}", u(o.opId()), refusal);
            out.println("op_id=" + u(o.opId()) + " not finalized: " + refusal
                    + "; no changes made (rerun to re-check the evidence; do not adjust the ledger manually)");
            return EXIT_NOT_PENDING;
        }
        out.println("op_id=" + u(o.opId()) + " manually finalized as " + o.as()
                + ". Attach the [AssetOpManual] audit line above to the operations ticket.");
        return EXIT_OK;
    }

    /** @param witness 条件写要带的见证；refusal 非 null = 不能终结的原因 */
    private record Observed(QuietWitness witness, String refusal) {
    }

    /**
     * 「从未应用」的安静是拿本机的钟判的，别的机器的钟可能差得远：在本机单调时钟上等满观察窗口（读证据时还在路上的投递，一个租约之内必有结果），
     * 再读一次行和账本。应用过、被拒过有收据作证，不用等。
     */
    private static Observed observe(OpenedStore opened, GuildAssetOpRow row, ManualOpEvidence evidence, PrintStream err,
                                    LongSupplier clockMs, ObserveWaiter waiter) throws InterruptedException {
        QuietWitness witness = QuietWitness.of(row);
        if (evidence.verdict() != Verdict.NEVER_APPLIED) {
            return new Observed(witness, null);
        }
        long windowMs = QuietWitness.observeWindowMs(opened.leaseMs());
        err.println("Evidence is never_applied, judged against this machine's clock; waiting " + windowMs + " ms on the local monotonic clock,"
                + " then re-reading the row and the committed ledger");
        waiter.awaitMillis(windowMs);
        // 先读行、后读账本：读账本时还在路上的投递，它的领取在读行时就已改了租约。
        // 窗口里允许 attempts 变（玩家不在线时只领不发的重排），条件写认第二次读到的见证
        GuildAssetOpRow again = opened.store().getOp(row.getOpId(), Deadline.after(OP_TIMEOUT_MS)).orElse(null);
        if (again == null || again.getStatus() != GuildAssetOpStatus.GUILD_ASSET_OP_STATUS_PENDING || !witness.leaseAndSendUnchanged(again)) {
            return new Observed(witness, "it was claimed, sent or finalized during the observation window");
        }
        ManualOpEvidence recheck = readEvidence(opened, again, clockMs.getAsLong());
        if (recheck.verdict() != Verdict.NEVER_APPLIED) {
            return new Observed(witness, "the evidence is no longer never_applied after the observation window: " + describe(recheck));
        }
        return new Observed(QuietWitness.of(again), null);
    }

    /** resolve 的行级前置（checkResolvable，main.go:428-447）；{@code force} 只跳过「反复 UNKNOWN」这一条，证据另外判。null = 满足。 */
    static String checkResolvable(GuildAssetOpRow r, long nowMs, boolean force) {
        if (r.getStatus() != GuildAssetOpStatus.GUILD_ASSET_OP_STATUS_PENDING) {
            return "status=" + r.getStatus() + ", not PENDING: a finalized row can no longer be resolved manually";
        }
        if (Long.compareUnsigned(r.getCreatedMs() + RESOLVE_MIN_AGE_MS, nowMs) > 0) {
            return "created " + ageMinutes(r.getCreatedMs(), nowMs) + " minutes ago, younger than 30 minutes: the loop is still retrying this"
                    + " new row normally and manual intervention would only race with it";
        }
        if (force) {
            return null;
        }
        int unknown = AssetOutcome.ASSET_OUTCOME_UNKNOWN_VALUE;
        if (r.getLastOutcome() != unknown || Integer.compareUnsigned(r.getAttempts(), RESOLVE_MIN_ATTEMPTS) < 0) {
            return "last_outcome=" + Integer.toUnsignedString(r.getLastOutcome()) + " attempts=" + Integer.toUnsignedString(r.getAttempts())
                    + ": only rows that keep ending UNKNOWN (last_outcome=" + unknown + " and attempts >= " + RESOLVE_MIN_ATTEMPTS
                    + ") are handled; the loop settles other causes (player offline, bag full, in combat) on its own, add -force when manual"
                    + " intervention is really needed (evidence is still checked)";
        }
        return null;
    }

    /** 核对清单（printChecklist，main.go:449-472）。证据已由工具读出，这里给人的是确认步骤，不是让人凭流水下结论。 */
    static void printChecklist(PrintStream w, GuildAssetOpRow r, ManualOpEvidence evidence) {
        w.println("-txlog-checked missing; no changes made. Complete these checks first:");
        w.println("  Row: op_id=" + u(r.getOpId()) + " player_id=" + u(r.getPlayerId()) + " guild_id=" + u(r.getGuildId()) + " stream="
                + Integer.toUnsignedString(r.getStream()) + " epoch=" + u(r.getStreamEpoch()) + " seq=" + u(r.getSeq()) + " kind="
                + r.getKind().name() + " attempts=" + Integer.toUnsignedString(r.getAttempts()) + " last_outcome="
                + Integer.toUnsignedString(r.getLastOutcome()) + " last_reason=" + Integer.toUnsignedString(r.getLastReason()));
        w.println("  Evidence: " + describe(evidence));
        w.println("  0. Confirm scene actually returned UNKNOWN: the player's scene node is reachable and the guild log still reports"
                + " \"[AssetOp] Scene returned UNKNOWN; not finalizing op_id=" + u(r.getOpId()) + "\"");
        w.println("  1. Transaction log records with correlation_id=" + u(r.getOpId()) + " agree with the evidence; they are only leads, a"
                + " missing one does not prove that the op was not applied");
        w.println("  2. Conclusion supported by the evidence: -as " + evidence.verdict().allowedAs());
        w.println("  " + effects(r));
        w.println("After checking, rerun the same command with -txlog-checked. If the row is claimed again before the finalization commits,"
                + " it is not finalized (exit code 3); rerun to re-read the evidence.");
    }

    /** 两种结局各自会动什么：照 {@code JdbcGuildAssetStore} 的对侧账写，那边改了这里要一起改。 */
    private static String effects(GuildAssetOpRow r) {
        return "This row is " + switch (r.getKind()) {
            case GUILD_ASSET_OP_KIND_DONATE -> "a donation: applied = guild funds +" + u(r.getFundsDelta()) + ", donor contribution +"
                    + u(r.getContributionDelta()) + " (only counted as orphan if the guild is gone); aborted = refund that day's donation count";
            case GUILD_ASSET_OP_KIND_SHOP -> "a shop exchange: applied = contribution unchanged (deducted on order); aborted = refund contribution "
                    + u(r.getContributionDelta()) + " and the purchase-limit count";
            case GUILD_ASSET_OP_KIND_BOUNTY_ESCROW -> "a bounty escrow: applied = the bounty becomes active; aborted = the bounty is closed as"
                    + " escrow failed";
            case GUILD_ASSET_OP_KIND_EMBLEM_UNLOCK -> "an emblem purchase: applied = the guild gets the emblem, or a refund is queued if it is"
                    + " gone; aborted = the player was not charged and the guild gets nothing";
            case GUILD_ASSET_OP_KIND_EMBLEM_REFUND -> "an emblem refund: applied = the player has it; aborted = it was not delivered and has to be"
                    + " compensated by hand";
            default -> r.getKind().name() + ": only the row status changes, an aborted one is not sent again";
        };
    }

    // ================================================================ 工具

    static long ageMinutes(long createdMs, long nowMs) {
        if (Long.compareUnsigned(nowMs, createdMs) <= 0) {
            return 0;
        }
        return (nowMs - createdMs) / 60_000L;
    }

    static boolean hasControl(String s) {
        return s.codePoints().anyMatch(Character::isISOControl);
    }

    /** 审计行里的字符串按 Go {@code %q} 的样子加引号转义（换行、引号、反斜杠与控制字符都转义，伪造不出第二行）。 */
    static String quote(String s) {
        StringBuilder b = new StringBuilder(s.length() + 2).append('"');
        s.codePoints().forEach(cp -> {
            switch (cp) {
                case '"' -> b.append("\\\"");
                case '\\' -> b.append("\\\\");
                case '\n' -> b.append("\\n");
                case '\r' -> b.append("\\r");
                case '\t' -> b.append("\\t");
                default -> {
                    if (Character.isISOControl(cp)) {
                        b.append(String.format("\\x%02x", cp));
                    } else {
                        b.appendCodePoint(cp);
                    }
                }
            }
        });
        return b.append('"').toString();
    }

    private static void printTable(PrintStream out, List<String[]> table) {
        int[] widths = new int[table.getFirst().length];
        for (String[] row : table) {
            for (int i = 0; i < row.length; i++) {
                widths[i] = Math.max(widths[i], row[i].length());
            }
        }
        for (String[] row : table) {
            StringBuilder line = new StringBuilder();
            for (int i = 0; i < row.length; i++) {
                line.append(row[i]);
                if (i < row.length - 1) {
                    line.append(" ".repeat(widths[i] - row[i].length() + 2));
                }
            }
            out.println(line);
        }
    }

    private static String u(long v) {
        return Long.toUnsignedString(v);
    }

    /** Go flag 包风格的最小解析器：{@code -name value}、{@code --name value}、{@code -name=value}；布尔旗标不带值；遇到第一个非旗标即停。 */
    static final class Flags {
        private final Map<String, Boolean> spec;
        private final Map<String, String> values = new LinkedHashMap<>();
        private final List<String> positional = new ArrayList<>();

        /** @param spec 旗标名 → 是否布尔 */
        Flags(Map<String, Boolean> spec) {
            this.spec = spec;
        }

        /** @return null = 成功；否则是错误文案 */
        String parse(String[] args, int from) {
            int i = from;
            while (i < args.length) {
                String a = args[i];
                if (a.equals("--")) {
                    i++;
                    break;
                }
                if (!a.startsWith("-") || a.equals("-")) {
                    break;
                }
                String body = a.startsWith("--") ? a.substring(2) : a.substring(1);
                String name = body;
                String value = null;
                int eq = body.indexOf('=');
                if (eq >= 0) {
                    name = body.substring(0, eq);
                    value = body.substring(eq + 1);
                }
                Boolean isBool = spec.get(name);
                if (isBool == null) {
                    return "Unknown option -" + name;
                }
                if (isBool) {
                    if (value != null && !value.equals("true") && !value.equals("false")) {
                        return "-" + name + " accepts only true or false (got \"" + value + "\")";
                    }
                    values.put(name, value == null ? "true" : value);
                    i++;
                    continue;
                }
                if (value == null) {
                    if (i + 1 >= args.length) {
                        return "-" + name + " needs a value";
                    }
                    value = args[++i];
                }
                values.put(name, value);
                i++;
            }
            for (; i < args.length; i++) {
                positional.add(args[i]);
            }
            return null;
        }

        List<String> positional() {
            return positional;
        }

        boolean bool(String name) {
            return "true".equals(values.get(name));
        }

        String string(String name) {
            return values.get(name);
        }

        Integer integer(String name, int fallback, PrintStream err) {
            String v = values.get(name);
            if (v == null) {
                return fallback;
            }
            try {
                return Integer.parseInt(v.trim());
            } catch (NumberFormatException e) {
                err.println("-" + name + " is not an integer: \"" + v + "\"");
                return null;
            }
        }

        Long unsignedLong(String name, long fallback, PrintStream err) {
            String v = values.get(name);
            if (v == null) {
                return fallback;
            }
            try {
                return Long.parseUnsignedLong(v.trim());
            } catch (NumberFormatException e) {
                err.println("-" + name + " is not an unsigned integer: \"" + v + "\"");
                return null;
            }
        }
    }
}
