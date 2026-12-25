package com.game.trade.commerce;

import static com.game.trade.commerce.CommerceStore.OP_ABORTED;
import static com.game.trade.commerce.CommerceStore.OP_APPLIED;
import static com.game.trade.commerce.CommerceStore.OP_PENDING;
import static com.game.trade.commerce.CommerceStore.REASON_PARTIAL;

import com.game.api.asset.AssetOpSignatures;
import com.game.api.proto.AssetOpRequest;
import com.game.api.proto.AssetOutcome;
import com.game.common.GameNamespace;
import com.game.common.NamespaceDatabaseCheck;
import com.game.common.deadline.Deadline;
import com.game.common.sql.AuthorityDataSource;
import com.game.discovery.namespace.GameNamespaceBinder;
import com.game.player.store.asset.ManualOpEvidence;
import com.game.player.store.asset.ManualOpEvidence.Verdict;
import com.game.player.store.asset.PersistedAssetLedgerReader;
import com.game.player.store.asset.PersistedAssetLedgerReader.Owned;
import com.game.player.store.asset.PersistedAssetLedgerReader.Read;
import com.game.trade.store.pb.TradeAssetOpRow;
import com.google.protobuf.InvalidProtocolBufferException;
import java.io.IOException;
import java.io.PrintStream;
import java.sql.SQLException;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import org.slf4j.LoggerFactory;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.FileSystemResource;

/**
 * 人工终结卡死的交易资产指令（{@code trade_asset_op}），规则同 Go 版 {@code trade/cmd/assetopfix}。
 *
 * <p>scene 对一条指令反复答「不知道」时，投递循环永远不终结它：它以后不会再被应用，只剩「以前应用过没有」没人能答，
 * 合同和这名玩家同一条流上后面的指令都等着。这里按玩家已提交的账本下结论（{@link ManualOpEvidence}），操作员核对过才写；
 * 账本给不出结论的，谁也不能在这里终结，留着逐件核对。
 *
 * <p>在发布镜像里跑，单独起一个同镜像的临时 Pod，不要进服务 Pod（两个 JVM 共用一份内存上限）：
 * <pre>
 * java -cp /app/app.jar com.game.trade.commerce.TradeAssetOpFixMain list
 * java -cp /app/app.jar com.game.trade.commerce.TradeAssetOpFixMain resolve -op 7001 -as applied -operator zhang -reason ticket-12 -confirm 7001
 * </pre>
 * 配置与服务进程同一份；库账号用人工修复专用的那个，只从环境变量 {@code MMORPG_SQL_REPAIR_USER} / {@code _PASSWORD} / {@code _PRINCIPAL} 读。
 */
public final class TradeAssetOpFixMain {

    static final int EXIT_OK = 0;
    static final int EXIT_ERROR = 1;
    static final int EXIT_REJECTED = 2;
    static final int EXIT_NOT_PENDING = 3;

    /** 更新的行循环还在正常重试，人工插手只会和它抢。 */
    static final long MIN_AGE_MS = TimeUnit.MINUTES.toMillis(30);
    /** 只处理反复答「不知道」的行：离线、背包满、战斗中这些循环自己会收口。{@code -force} 只跳过这一条。 */
    static final int MIN_ATTEMPTS = 10;
    /**
     * 按「从未应用」终结之前先等这么久。行安不安静是拿本机的钟判的，别的机器的钟可能差得远；读证据时还在路上的投递，
     * 一个租约之内必有结果，等够两个租约再读一次行和账本就与任何一台机器的钟都无关了。
     */
    static final long OBSERVE_MS = Math.max(TimeUnit.MINUTES.toMillis(1), 2 * TradeAssetOpLoop.LEASE_MS);
    private static final long BUDGET_MS = 15_000;
    private static final Duration LEDGER_TIMEOUT = Duration.ofSeconds(2);

    private static final String USAGE = """
            usage: TradeAssetOpFixMain [-f <application.yaml>] [-expect-database <database>] <command> [options]
              list    [-min-age-min 60] [-limit 50]
              resolve -op <op_id> -as applied|aborted -operator <name> -reason <basis> -confirm <op_id> [-txlog-checked] [-force]

            Finalizes trade asset ops (trade_asset_op) that the redelivery loop can never settle by itself. The only evidence is
            the player's committed asset ledger. The transaction log is just a lead: a missing record does not prove that an op
            was never applied.
              -as applied: the ledger records the op as applied in full, and its receipt is this request
              -as aborted: the ledger records it as rejected, and its receipt is this request; or no scene holds the player, the
                           ledger has never seen the op and no delivery was possible within the last 30 minutes. On the latter
                           ground the tool waits a minute and reads the row and the ledger again before it writes
            Rows the ledger cannot settle stay PENDING and have to be reconciled item by item.

            resolve changes nothing unless the row is PENDING and older than 30 minutes, scene kept answering UNKNOWN
            (last_outcome=0 and at least 10 attempts; -force skips only this one), the evidence supports -as, -confirm repeats -op,
            and -txlog-checked is given (without it the checklist is printed).
            Do not finalize a debit that is still PENDING after its contract was quarantined: it is already being aborted.
            Do not run it during a maintenance drain.

            exit codes: 0 done; 1 failed, including an unreadable ledger; 2 bad arguments, unmet conditions or no evidence;
            3 the row was settled or claimed meanwhile, nothing was changed
            """;

    private static final Map<String, Boolean> GLOBAL = Map.of("f", true, "expect-database", true);
    /** 每个子命令认的参数：值为真的后面跟一个值，为假的是开关。 */
    private static final Map<String, Map<String, Boolean>> COMMANDS = Map.of(
            "list", Map.of("min-age-min", true, "limit", true),
            "resolve", Map.of("op", true, "as", true, "operator", true, "reason", true, "confirm", true, "txlog-checked", false,
                    "force", false));

    /** 参数、前置或证据不满足：什么都没改，退出码 2。 */
    private static final class Refused extends RuntimeException {

        private static final long serialVersionUID = 1L;

        Refused(String message) {
            super(message);
        }
    }

    record Access(CommerceStore store, PersistedAssetLedgerReader ledger) {
    }

    /** 按配置连库；两个参数没给都是 null。 */
    @FunctionalInterface
    interface Opener {
        Access open(String configFile, String expectDatabase) throws Exception;
    }

    /** 在本机单调时钟上等。 */
    @FunctionalInterface
    interface Pause {
        void millis(long ms) throws InterruptedException;
    }

    @FunctionalInterface
    private interface Command {
        int run(TradeAssetOpFixMain tool) throws Exception;
    }

    private record Resolution(long opId, String as, String operator, String reason, boolean checked, boolean force) {
    }

    private final CommerceStore store;
    private final PersistedAssetLedgerReader ledger;
    private final LongSupplier clock;
    private final Pause pause;
    private final PrintStream out;
    private final PrintStream err;

    private TradeAssetOpFixMain(Access access, LongSupplier clock, Pause pause, PrintStream out, PrintStream err) {
        this.store = access.store();
        this.ledger = access.ledger();
        this.clock = clock;
        this.pause = pause;
        this.out = out;
        this.err = err;
    }

    public static void main(String[] args) {
        // 不起 Spring 就没有人配日志级别，logback 缺省的 DEBUG 会把清单和审计行淹掉
        ((ch.qos.logback.classic.Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME))
                .setLevel(ch.qos.logback.classic.Level.WARN);
        System.exit(run(List.of(args), TradeAssetOpFixMain::connect, System::currentTimeMillis, Thread::sleep, System.out, System.err));
    }

    static int run(List<String> args, Opener opener, LongSupplier clock, Pause pause, PrintStream out, PrintStream err) {
        Map<String, String> global = new HashMap<>();
        Command command;
        try {
            // 参数先看完再连库
            command = parse(args, global);
        } catch (Refused usage) {
            err.println(usage.getMessage());
            err.print(USAGE);
            return EXIT_REJECTED;
        }
        try {
            return command.run(new TradeAssetOpFixMain(opener.open(global.get("f"), global.get("expect-database")), clock, pause, out, err));
        } catch (Refused refused) {
            err.println(refused.getMessage());
            return EXIT_REJECTED;
        } catch (Exception failure) {
            err.println("failed, nothing was changed: " + failure);
            return EXIT_ERROR;
        }
    }

    /** 读服务进程同一份配置里的连接串，账号走人工修复工具共用的入口，再核库名属于这个部署。 */
    private static Access connect(String configFile, String expectDatabase) throws IOException {
        var env = new StandardEnvironment();
        new YamlPropertySourceLoader()
                .load("trade", configFile == null ? new ClassPathResource("application.yaml") : new FileSystemResource(configFile))
                .forEach(env.getPropertySources()::addLast);
        GameNamespace namespace;
        try {
            namespace = GameNamespaceBinder.bind(env).namespace();
        } catch (IllegalArgumentException invalid) {
            throw new Refused(invalid.getMessage());
        }
        String url = env.getRequiredProperty("spring.datasource.url");
        try {
            var source = AuthorityDataSource.fromEnvironment(url, System.getenv());
            String mismatch;
            try (var connection = source.getConnection()) {
                mismatch = NamespaceDatabaseCheck.verify(connection, expectDatabase, namespace, "-expect-database <database>");
            }
            if (mismatch != null) {
                throw new Refused(mismatch);
            }
            return new Access(new CommerceStore(source), new PersistedAssetLedgerReader(source, LEDGER_TIMEOUT));
        } catch (SQLException failure) {
            // 驱动的报错里可能带着连接串，只报类别与编号
            throw new IllegalStateException("cannot connect to the trade database (" + failure.getClass().getSimpleName() + ", SQLState "
                    + failure.getSQLState() + ", code " + failure.getErrorCode()
                    + "); check the jdbc url, MMORPG_SQL_REPAIR_USER, MMORPG_SQL_REPAIR_PASSWORD and MMORPG_SQL_REPAIR_PRINCIPAL");
        }
    }

    // ================================================================ 参数

    private static Command parse(List<String> args, Map<String, String> global) {
        int at = options(args, 0, GLOBAL, global);
        String name = at < args.size() ? args.get(at) : "";
        Map<String, Boolean> known = COMMANDS.get(name);
        if (known == null) {
            throw new Refused(name.isEmpty() ? "a command is required" : "unknown command: " + name);
        }
        Map<String, String> options = new HashMap<>();
        int end = options(args, at + 1, known, options);
        if (end < args.size()) {
            throw new Refused(name + " takes no positional argument: " + args.get(end));
        }
        if (name.equals("list")) {
            long minAgeMin = number(options, "min-age-min", 60, 0, TimeUnit.DAYS.toMinutes(365));
            int limit = (int) number(options, "limit", 50, 1, 500);
            return tool -> tool.list(minAgeMin, limit);
        }
        var resolution = resolution(options);
        return tool -> tool.resolve(resolution);
    }

    /** 从 from 起读选项，回第一个不是选项的位置。{@code -name value}、{@code --name value}、{@code -name=value} 都认，和 Go 版一样。 */
    private static int options(List<String> args, int from, Map<String, Boolean> known, Map<String, String> into) {
        int at = from;
        while (at < args.size() && args.get(at).startsWith("-")) {
            String[] parts = args.get(at++).replaceFirst("^--?", "").split("=", 2);
            String name = parts[0];
            Boolean takesValue = known.get(name);
            if (takesValue == null) {
                throw new Refused("unknown option: -" + name);
            }
            String value = parts.length == 2 ? parts[1] : null;
            if (!takesValue && value != null) {
                throw new Refused("-" + name + " takes no value");
            }
            if (takesValue && value == null) {
                if (at == args.size()) {
                    throw new Refused("-" + name + " needs a value");
                }
                value = args.get(at++);
            }
            if (into.put(name, value == null ? "" : value) != null) {
                throw new Refused("-" + name + " is given twice");
            }
        }
        return at;
    }

    private static Resolution resolution(Map<String, String> options) {
        long opId = opId(options, "op");
        String as = options.getOrDefault("as", "");
        if (!as.equals("applied") && !as.equals("aborted")) {
            // 拒绝是 scene 的判定、部分发放要逐件核对，都不是「账本里有没有」能给出的结论
            throw new Refused("-as must be applied or aborted: " + as);
        }
        String operator = text(options, "operator", 64);
        String reason = text(options, "reason", 191);
        if (opId(options, "confirm") != opId) {
            throw new Refused("-confirm must repeat -op");
        }
        return new Resolution(opId, as, operator, reason, options.containsKey("txlog-checked"), options.containsKey("force"));
    }

    /** 必填的一行字。带换行或控制字符就能伪造出第二条审计行，直接拒绝。 */
    private static String text(Map<String, String> options, String name, int maxChars) {
        String value = options.getOrDefault(name, "").strip();
        if (value.isEmpty() || value.codePointCount(0, value.length()) > maxChars || value.codePoints().anyMatch(Character::isISOControl)) {
            throw new Refused("-" + name + " is required, at most " + maxChars + " characters on one line");
        }
        return value;
    }

    private static long opId(Map<String, String> options, String name) {
        try {
            long id = Long.parseUnsignedLong(options.getOrDefault(name, "0"));
            if (id != 0) {
                return id;
            }
        } catch (NumberFormatException notANumber) {
            // 与没给一样
        }
        throw new Refused("-" + name + " must be an op_id");
    }

    private static long number(Map<String, String> options, String name, long fallback, long min, long max) {
        try {
            long value = options.containsKey(name) ? Long.parseLong(options.get(name)) : fallback;
            if (value >= min && value <= max) {
                return value;
            }
        } catch (NumberFormatException notANumber) {
            // 与越界一样
        }
        throw new Refused("-" + name + " must be within [" + min + ", " + max + "]");
    }

    // ================================================================ list

    private int list(long minAgeMin, int limit) throws SQLException {
        long now = clock.getAsLong();
        var rows = store.stuckOps(now - TimeUnit.MINUTES.toMillis(minAgeMin), limit);
        Map<Long, Owned> ledgers = new HashMap<>();
        var budget = Deadline.after(BUDGET_MS);
        boolean incomplete = false;
        for (var op : rows) {
            // 一名玩家只读一次；库慢的时候不逐个等到超时
            Owned owned = budget.expired() ? null : ledgers.computeIfAbsent(op.getPlayerId(), ledger::readWithOwner);
            boolean unreadable = owned == null || owned.ledger() instanceof Read.Failed;
            incomplete |= unreadable;
            Verdict verdict = unreadable ? null : judge(owned, op, now).verdict();
            String allowed = unreadable ? "none" : verdict.allowedAs();
            String resolvable = allowed.equals("none") ? "no"
                    : unmet(op, now, false) == null ? "yes" : unmet(op, now, true) == null ? "force" : "no";
            out.println(describe(op) + " age_min=" + ageMinutes(op, now) + " evidence=" + (unreadable ? "error" : verdict.label())
                    + " allowed=" + allowed + " resolvable=" + resolvable);
        }
        out.println(rows.size() + " PENDING rows older than " + minAgeMin + " minutes. allowed = the only -as the committed ledger supports;"
                + " resolvable = yes, force (needs -force because scene did not keep answering UNKNOWN) or no");
        if (incomplete) {
            err.println("some committed ledgers could not be read, their rows are marked evidence=error");
            return EXIT_ERROR;
        }
        return EXIT_OK;
    }

    // ================================================================ resolve

    private int resolve(Resolution resolution) throws SQLException {
        var op = read(resolution.opId());
        if (op == null) {
            throw new Refused("op_id=" + u(resolution.opId()) + " does not exist");
        }
        long now = clock.getAsLong();
        String unmet = unmet(op, now, resolution.force());
        if (unmet != null) {
            throw new Refused("op_id=" + u(op.getOpId()) + " cannot be finalized by hand: " + unmet);
        }
        var evidence = judge(committedLedger(op), op, now);
        if (!evidence.verdict().allowedAs().equals(resolution.as())) {
            throw new Refused("op_id=" + u(op.getOpId()) + " cannot be finalized as " + resolution.as() + ": " + describe(evidence));
        }
        if (!resolution.checked()) {
            throw new Refused(checklist(op, evidence));
        }

        int exit;
        String finalized;
        String problem;
        try {
            problem = settle(resolution, op, evidence);
            finalized = String.valueOf(problem == null);
            exit = problem == null ? EXIT_OK : EXIT_NOT_PENDING;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            problem = "interrupted while waiting";
            finalized = "false";
            exit = EXIT_ERROR;
        } catch (SQLException | RuntimeException failure) {
            problem = failure.toString();
            finalized = failure instanceof CommerceStore.CommitOutcomeUnknownException ? "unknown" : "false";
            exit = EXIT_ERROR;
        }
        // 审计行无论成败都打：谁、凭什么、跳过了哪条前置，事后追责要看得到。标准输出由容器日志采集。
        // 操作人填的两栏加引号转义，免得写成 zhang finalized=true 在行里伪造出字段
        out.println("[AssetOpManual] operator=" + quoted(resolution.operator()) + " op_id=" + u(op.getOpId()) + " player_id=" + u(op.getPlayerId())
                + " stream=" + op.getStream() + " seq=" + u(op.getSeq()) + " kind=" + op.getKind() + " ref_id=" + u(op.getRefId())
                + " as=" + resolution.as() + " reason=" + quoted(resolution.reason())
                + " evidence=" + evidence.verdict().label() + " evidence_source=player_state finalized=" + finalized
                + " force=" + resolution.force());
        if (problem != null) {
            err.println("op_id=" + u(op.getOpId()) + (finalized.equals("unknown") ? " may or may not be finalized: " : " was not finalized: ")
                    + problem + "; run the command again to see where it stands, do not adjust the row by hand");
            return exit;
        }
        out.println("op_id=" + u(op.getOpId()) + " is finalized as " + resolution.as() + ", attach the [AssetOpManual] line to the ticket");
        wakeContract(op);
        return exit;
    }

    /** 回没写的原因，null = 写成了。 */
    private String settle(Resolution resolution, TradeAssetOpRow op, ManualOpEvidence evidence) throws SQLException, InterruptedException {
        var seen = op;
        if (evidence.verdict() == Verdict.NEVER_APPLIED) {
            err.println("never_applied was judged by this machine's clock; waiting " + TimeUnit.MILLISECONDS.toSeconds(OBSERVE_MS)
                    + " s, then reading the row and the ledger again");
            pause.millis(OBSERVE_MS);
            // 先读行、后读账本：读账本时还在路上的投递，它的领取在读行时就已经改了租约。
            // 玩家不在线时循环只领不发，每次只加次数，这不算动过；写的时候认第二次读到的次数。
            seen = read(op.getOpId());
            if (seen == null || seen.getStatus() != OP_PENDING || seen.getLeaseUntilMs() != op.getLeaseUntilMs()
                    || seen.getLastSendMs() != op.getLastSendMs()) {
                return "the row was claimed, sent or settled while waiting";
            }
            var again = judge(committedLedger(seen), seen, clock.getAsLong());
            if (again.verdict() != Verdict.NEVER_APPLIED) {
                return "the evidence changed while waiting: " + describe(again);
            }
        }
        int status = evidence.verdict() == Verdict.APPLIED ? OP_APPLIED : OP_ABORTED;
        return store.resolveOp(seen, status, evidence.original(), resolution.operator(), resolution.reason(), clock.getAsLong(),
                Deadline.after(BUDGET_MS)) ? null : "the row was claimed or settled after the evidence was read";
    }

    /** 唤不醒也只是晚半分钟：合同自己会复查在途的指令。 */
    private void wakeContract(TradeAssetOpRow op) {
        if (op.getRefKind() != 2) {
            return;
        }
        try {
            store.wake(op.getRefId(), clock.getAsLong(), Deadline.after(BUDGET_MS));
        } catch (SQLException | RuntimeException failure) {
            err.println("the contract " + u(op.getRefId()) + " could not be woken, it rechecks by itself within half a minute: " + failure);
        }
    }

    /** 行上的前置哪一条不满足；null = 都满足。证据另外判。 */
    private static String unmet(TradeAssetOpRow op, long now, boolean force) {
        if (op.getStatus() != OP_PENDING) {
            return "status=" + op.getStatus() + ", it is already settled";
        }
        if (op.getCreatedMs() > now - MIN_AGE_MS) {
            return "it was created " + ageMinutes(op, now) + " minutes ago, the loop is still retrying it normally";
        }
        if (!force && (op.getLastOutcome() != AssetOutcome.ASSET_OUTCOME_UNKNOWN_VALUE || op.getAttempts() < MIN_ATTEMPTS)) {
            return "last_outcome=" + op.getLastOutcome() + " attempts=" + op.getAttempts() + ", only rows that keep ending UNKNOWN need a hand;"
                    + " add -force if this one really does";
        }
        return null;
    }

    private TradeAssetOpRow read(long opId) throws SQLException {
        return store.read(c -> {
            var key = store.opKey(c, opId);
            return key == null ? null : store.op(c, key);
        });
    }

    private Owned committedLedger(TradeAssetOpRow op) throws SQLException {
        var owned = ledger.readWithOwner(op.getPlayerId());
        if (owned.ledger() instanceof Read.Failed failed) {
            throw new SQLException("cannot read the committed asset ledger of player_id=" + u(op.getPlayerId()) + ": " + failed.cause());
        }
        return owned;
    }

    private static ManualOpEvidence judge(Owned owned, TradeAssetOpRow op, long now) {
        AssetOpRequest request;
        try {
            request = TradeAssetOpLoop.request(op);
        } catch (InvalidProtocolBufferException broken) {
            return ManualOpEvidence.none("the payload of the row cannot be decoded");
        }
        return ManualOpEvidence.judge(owned, new ManualOpEvidence.Op(op.getStream(), op.getStreamEpoch(), op.getSeq(), op.getOpId(),
                AssetOpSignatures.requestDigest(request), TradeAssetOpLoop.needsOriginal(request), op.getLastReason() == REASON_PARTIAL,
                op.getLastSendMs(), op.getLeaseUntilMs()), now, TradeAssetOpLoop.LEASE_MS);
    }

    private static String checklist(TradeAssetOpRow op, ManualOpEvidence evidence) {
        return "-txlog-checked is missing, nothing was changed. Check first:\n"
                + "  row: " + describe(op) + " deadline_ms=" + op.getDeadlineMs() + "\n"
                + "  evidence: " + describe(evidence) + "\n"
                + "  1. the player's scene is reachable and the trade log still reports \"scene returned an unknown outcome\" for this op_id\n"
                + "  2. transaction log records with correlation_id=" + u(op.getOpId()) + " agree with the evidence; a missing one proves nothing\n"
                + "  3. " + (op.getStream() == 3
                        ? "this row takes an asset into escrow: applied = the contract holds it; aborted = nothing was taken"
                        : "this row hands an asset out: applied = the player has it; aborted = it stays in escrow as a failed delivery") + "\n"
                + "Then run the same command again with -txlog-checked";
    }

    private static String describe(TradeAssetOpRow op) {
        return "op_id=" + u(op.getOpId()) + " player_id=" + u(op.getPlayerId()) + " ref_id=" + u(op.getRefId()) + " stream=" + op.getStream()
                + " epoch=" + u(op.getStreamEpoch()) + " seq=" + u(op.getSeq()) + " kind=" + op.getKind() + " attempts=" + op.getAttempts()
                + " last_outcome=" + op.getLastOutcome() + " last_reason=" + op.getLastReason();
    }

    private static String describe(ManualOpEvidence evidence) {
        return evidence.verdict().label() + " (allows -as " + evidence.verdict().allowedAs() + "): " + evidence.detail();
    }

    private static long ageMinutes(TradeAssetOpRow op, long now) {
        return TimeUnit.MILLISECONDS.toMinutes(now - op.getCreatedMs());
    }

    private static String quoted(String text) {
        return '"' + text.replace("\\", "\\\\").replace("\"", "\\\"") + '"';
    }

    private static String u(long value) {
        return Long.toUnsignedString(value);
    }
}
