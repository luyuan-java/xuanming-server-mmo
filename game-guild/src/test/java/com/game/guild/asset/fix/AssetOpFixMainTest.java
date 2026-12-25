package com.game.guild.asset.fix;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import com.game.api.asset.AssetOpSignatures;
import com.game.api.proto.AssetBundle;
import com.game.api.proto.AssetCurrency;
import com.game.common.deadline.Deadline;
import com.game.guild.asset.AssetOp;
import com.game.guild.asset.AssetOpDecisions;
import com.game.guild.asset.DeliveryOrigin;
import com.game.guild.asset.InMemoryAssetStore;
import com.game.guild.asset.ManualResolution;
import com.game.guild.asset.QuietWitness;
import com.game.guild.store.pb.GuildAssetOpRow;
import com.game.guild.store.pb.GuildAssetOpStatus;
import com.game.player.store.asset.AssetLedgerRules;
import com.game.player.store.asset.PersistedAssetLedger;
import com.game.player.store.asset.PersistedAssetLedgerReader.Owned;
import com.game.player.store.asset.PersistedAssetLedgerReader.Ownership;
import com.game.player.store.asset.PersistedAssetLedgerReader.Read;
import com.game.player.store.state.AssetOpLedgerState;
import com.game.player.store.state.AssetOpReceiptState;
import com.game.player.store.state.AssetOpStreamLedgerState;
import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.springframework.core.env.MapPropertySource;

/**
 * 人工终结 CLI（照基线 assetopfix 的行为：子命令、前置条件、账本证据、核对清单、观察窗口、审计行、退出码 0/1/2/3；guild-economy-spec §2.12、§7.10）。
 * Store 用内存替身，玩家存档由用例给定，观察窗口不真等。
 */
class AssetOpFixMainTest {

    private static final long NOW = 1_700_000_000_000L;
    private static final long OLD = NOW - TimeUnit.MINUTES.toMillis(31);
    private static final long LEASE_MS = 10_000;
    private static final long PLAYER = 0x8000_0000_0000_0001L;
    private static final Read NEVER_SEEN = new Read.Loaded(PersistedAssetLedger.empty());

    private InMemoryAssetStore store = new InMemoryAssetStore();
    private Owned saved = new Owned(Ownership.RELEASED, NEVER_SEEN);
    private Runnable onLedgerRead = () -> { };
    private Runnable whileWaiting = () -> { };
    private final List<Long> ledgerReads = new ArrayList<>();
    private final List<Long> waits = new ArrayList<>();
    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final ByteArrayOutputStream err = new ByteArrayOutputStream();
    private boolean opened;
    private boolean closed;

    @Test
    void 参数错误先于连库_退出码2() {
        assertThat(run()).isEqualTo(2);
        assertThat(run("bogus")).isEqualTo(2);
        assertThat(run("list", "-limit", "0")).isEqualTo(2);
        assertThat(run("list", "-limit", "501")).isEqualTo(2);
        assertThat(run("list", "-min-age-min", "-1")).isEqualTo(2);
        assertThat(run("list", "extra")).isEqualTo(2);
        assertThat(run("resolve", "-as", "applied")).isEqualTo(2);
        assertThat(err()).contains("Missing -op");
        assertThat(run("resolve", "-op", "5", "-as", "rejected", "-operator", "a", "-reason", "r", "-confirm", "5")).isEqualTo(2);
        assertThat(err()).contains("-as must be applied or aborted");
        assertThat(run("resolve", "-op", "5", "-as", "applied", "-operator", "a\nb", "-reason", "r", "-confirm", "5")).isEqualTo(2);
        assertThat(err()).contains("control characters");
        assertThat(run("resolve", "-op", "5", "-as", "applied", "-operator", "a", "-reason", " ", "-confirm", "5")).isEqualTo(2);
        assertThat(run("resolve", "-op", "5", "-as", "applied", "-operator", "a", "-reason", "r", "-confirm", "6")).isEqualTo(2);
        assertThat(err()).contains("Confirmation failed");
        assertThat(opened).isFalse();
        assertThat(run("-h")).isZero();
    }

    // ================================================================ list

    @Test
    void list_每行标出证据_能选哪种_现在能不能终结() throws Exception {
        long older = OLD - TimeUnit.HOURS.toMillis(1);
        GuildAssetOpRow applied = store.insert(stuck(1).setCreatedMs(older).build());
        store.insert(stuck(2).setCreatedMs(older).setAttempts(3).build());
        store.insert(stuck(3).setCreatedMs(older).setLastOutcome(3).build());
        store.insert(stuck(4).setCreatedMs(older).setPayload(ByteString.EMPTY).build());
        store.insert(stuck(5).setCreatedMs(NOW - TimeUnit.MINUTES.toMillis(5)).build());
        saved = new Owned(Ownership.RELEASED, decided(applied, true, false));

        assertThat(run("list")).isZero();
        assertThat(columns(1)).endsWith("applied", "applied", "yes");
        assertThat(columns(2)).as("投得还不够多").endsWith("never_applied", "aborted", "force");
        assertThat(columns(3)).as("最近一次不是 UNKNOWN").endsWith("never_applied", "aborted", "force");
        assertThat(columns(4)).as("载荷解不开，-force 也不行").endsWith("none", "none", "no");
        assertThat(out()).doesNotContain("\n5 ").contains("4 rows total");
        assertThat(ledgerReads).as("一名玩家只读一次账本").containsExactly(PLAYER);
        assertThat(closed).isTrue();

        store.rows.clear();
        assertThat(run("list", "-min-age-min", "10")).isZero();
        assertThat(out()).contains("No PENDING rows created more than 10 minutes ago");
    }

    @Test
    void list_账本读不到的行标error_退出码1() {
        store.insert(stuck(1).setCreatedMs(OLD - TimeUnit.HOURS.toMillis(1)).build());
        saved = new Owned(Ownership.UNKNOWN, new Read.Failed("db down", null));
        assertThat(run("list")).isEqualTo(1);
        assertThat(columns(1)).endsWith("error", "none", "no");
        assertThat(err()).contains("could not be read");
    }

    // ================================================================ resolve

    @Test
    void 行上的前置不满足_退出码2_账本都不用读() {
        store.insert(stuck(1).setCreatedMs(NOW - TimeUnit.MINUTES.toMillis(5)).build());
        store.insert(stuck(2).setAttempts(3).build());
        store.insert(stuck(3).setStatus(GuildAssetOpStatus.GUILD_ASSET_OP_STATUS_APPLIED).build());
        assertThat(resolve(1, "aborted")).isEqualTo(2);
        assertThat(err()).contains("younger than 30 minutes");
        assertThat(resolve(2, "aborted")).isEqualTo(2);
        assertThat(err()).contains("only rows that keep ending UNKNOWN");
        assertThat(resolve(3, "aborted", "-force")).isEqualTo(2);
        assertThat(err()).contains("not PENDING");
        assertThat(resolve(99, "aborted")).isEqualTo(2);
        assertThat(err()).contains("does not exist");
        assertThat(ledgerReads).isEmpty();
        assertThat(store.finalized).isEmpty();
    }

    @FunctionalInterface
    private interface Saved {
        Read of(GuildAssetOpRow row) throws Exception;
    }

    @Test
    void 账本给什么结论就只许选那一种_force也不跳过证据() throws Exception {
        record Case(String name, String allowed, GuildAssetOpRow.Builder row, Ownership ownership, Saved saved) {
        }
        for (Case it : List.of(
                new Case("应用过，玩家在线也算", "applied", stuck(1), Ownership.HELD, row -> decided(row, true, false)),
                new Case("账本记着部分发放", "none", stuck(2), Ownership.RELEASED, row -> decided(row, true, true)),
                new Case("行上记着部分发放", "none", stuck(3).setLastReason(AssetOpDecisions.REASON_PARTIAL_APPLIED), Ownership.RELEASED,
                        row -> decided(row, true, false)),
                new Case("被拒过", "aborted", stuck(4), Ownership.HELD, row -> decided(row, false, false)),
                new Case("收据是另一份载荷的", "none", stuck(5), Ownership.RELEASED,
                        row -> decided(row.toBuilder().setPayload(gold(999)).build(), true, false)),
                new Case("没见过、已下线、安静够久", "aborted", stuck(6), Ownership.RELEASED, row -> NEVER_SEEN),
                new Case("没见过，玩家还在线", "none", stuck(7), Ownership.HELD, row -> NEVER_SEEN),
                new Case("没见过，十分钟前还发过", "none", stuck(8).setLastSendMs(NOW - TimeUnit.MINUTES.toMillis(10)), Ownership.RELEASED,
                        row -> NEVER_SEEN),
                new Case("没见过，租约还没到期", "none", stuck(9).setLeaseUntilMs(NOW + 5_000), Ownership.RELEASED, row -> NEVER_SEEN),
                new Case("没有这名玩家", "none", stuck(10), Ownership.MISSING, row -> new Read.Absent()),
                new Case("载荷解不开", "none", stuck(11).setPayload(ByteString.copyFrom(new byte[] {(byte) 0xff, 1, 2})), Ownership.RELEASED,
                        row -> NEVER_SEEN))) {
            GuildAssetOpRow row = store.insert(it.row().build());
            saved = new Owned(it.ownership(), it.saved().of(row));
            for (String as : List.of("applied", "aborted")) {
                if (!as.equals(it.allowed())) {
                    assertThat(resolve(row.getOpId(), as, "-force")).as("%s，选 %s", it.name(), as).isEqualTo(2);
                    assertThat(store.row(row.getOpId())).as("%s，选 %s", it.name(), as).isEqualTo(row);
                }
            }
            if (!it.allowed().equals("none")) {
                assertThat(resolve(row.getOpId(), it.allowed())).as(it.name()).isZero();
                assertThat(store.row(row.getOpId()).getStatus()).as(it.name()).isEqualTo(it.allowed().equals("applied")
                        ? GuildAssetOpStatus.GUILD_ASSET_OP_STATUS_APPLIED : GuildAssetOpStatus.GUILD_ASSET_OP_STATUS_ABORTED);
            }
        }
        assertThat(waits).as("只有「从未应用」要等").hasSize(1);
    }

    @Test
    void 账本读不到_退出码1_什么都没改() {
        store.insert(stuck(1).build());
        saved = new Owned(Ownership.UNKNOWN, new Read.Failed("db down", null));
        assertThat(resolve(1, "aborted")).isEqualTo(1);
        assertThat(err()).contains("no changes made").contains("db down");
        assertThat(store.finalized).isEmpty();
    }

    @Test
    void 不带txlog_checked只打印核对清单_带着证据() {
        store.insert(stuck(1).build());
        assertThat(run(resolveArgs(1, "aborted"))).isEqualTo(2);
        assertThat(err()).contains("-txlog-checked missing").contains("Evidence: never_applied (allows -as aborted)")
                .contains("0. Confirm scene actually returned UNKNOWN")
                .contains("This row is a donation: applied = guild funds +12000, donor contribution +120");
        assertThat(waits).isEmpty();
        assertThat(store.finalized).isEmpty();
    }

    @Test
    void 终结写审计列不置durable_审计行带证据() throws Exception {
        saved = new Owned(Ownership.HELD, decided(store.insert(stuck(3).build()), true, false));
        assertThat(resolve(3, "applied")).isZero();
        assertThat(out()).contains("[AssetOpManual] operator=ops-li op_id=3 player_id=9223372036854775809 stream=1 seq=3 kind=1"
                + " as=applied reason=\"工单 OPS-1 \\\"已核对\\\"\" evidence=applied evidence_source=player_state finalized=true force=false");
        GuildAssetOpRow row = store.row(3);
        assertThat(row.getResolvedBy()).isEqualTo("ops-li");
        assertThat(row.getDurable()).isZero();
        assertThat(row.getNextAttemptMs()).as("终态行 next_attempt_ms = 终结时刻").isEqualTo(NOW);
        assertThat(store.finalized).extracting(f -> f.origin()).containsExactly(DeliveryOrigin.MANUAL);
    }

    // ================================================================ 从未应用：观察窗口

    @Test
    void 从未应用先等满窗口再复核_期间只领没发的重排不作废() {
        assertThat(QuietWitness.observeWindowMs(45_000)).as("租约长就按两个租约").isEqualTo(90_000);
        store.insert(stuck(1).build());
        // 玩家不在线时循环只领不发，每次只加 attempts；条件写要认第二次读到的见证，认第一次的会落空
        whileWaiting = () -> change(1, row -> row.setAttempts(row.getAttempts() + 1));
        assertThat(resolve(1, "aborted")).isZero();
        assertThat(waits).containsExactly(60_000L);
        assertThat(ledgerReads).as("行和账本都重读一遍").hasSize(2);
        assertThat(store.row(1).getStatus()).isEqualTo(GuildAssetOpStatus.GUILD_ASSET_OP_STATUS_ABORTED);
    }

    @Test
    void 等的时候行或账本变了就放手_退出码3() {
        long id = 0;
        for (Runnable event : List.<Runnable>of(
                () -> change(1, row -> row.setLeaseUntilMs(NOW + 5_000)),
                () -> change(2, row -> row.setLastSendMs(NOW - 1_000)),
                () -> store.rows.remove(3L),
                () -> saved = new Owned(Ownership.HELD, NEVER_SEEN))) {
            store.insert(stuck(++id).build());
            whileWaiting = event;
            assertThat(resolve(id, "aborted")).as("第 %d 种", id).isEqualTo(3);
            assertThat(out()).as("第 %d 种", id).contains("finalized=false").contains("no changes made");
        }
        assertThat(store.finalized).isEmpty();
    }

    @Test
    void 读证据之后被领走_条件写落空_退出码3() throws Exception {
        saved = new Owned(Ownership.HELD, decided(store.insert(stuck(1).build()), true, false));
        onLedgerRead = () -> change(1, row -> row.setLeaseUntilMs(NOW + 5_000));
        assertThat(resolve(1, "applied")).isEqualTo(3);
        assertThat(out()).contains("finalized=false").contains("do not adjust the ledger manually");
        assertThat(store.finalized).isEmpty();
    }

    @Test
    void 写库抛异常说不清写没写成_不冒充没改() throws Exception {
        store = new InMemoryAssetStore() {
            @Override
            public FinalizeResult resolveManuallyIfQuiet(ManualResolution resolution, QuietWitness witness, long nowMs, Deadline deadline) {
                throw new Deadline.DependencyException("commit reply lost");
            }
        };
        saved = new Owned(Ownership.HELD, decided(store.insert(stuck(1).build()), true, false));
        assertThat(resolve(1, "applied")).isEqualTo(1);
        assertThat(out()).contains("finalized=unknown");
        assertThat(err()).contains("may or may not be finalized").doesNotContain("no changes made");
    }

    @Test
    void 操作人超长_等之前就报错_退出码1() {
        store.insert(stuck(1).build());
        assertThat(run("resolve", "-op", "1", "-as", "aborted", "-operator", "x".repeat(65), "-reason", "r", "-confirm", "1",
                "-txlog-checked")).isEqualTo(1);
        assertThat(out()).contains("[AssetOpManual]").contains("finalized=false");
        assertThat(waits).isEmpty();
        assertThat(store.finalized).isEmpty();
    }

    // ================================================================ 杂项

    @Test
    void 连库失败退出码1() {
        assertThat(run((path, database) -> {
            throw new IllegalStateException("Cache Redis is unavailable");
        }, "list")).isEqualTo(1);
        assertThat(err()).contains("Cache Redis is unavailable");
    }

    @Test
    void 审计行里的理由按Go的引号规则转义_伪造不出第二行() {
        assertThat(AssetOpFixMain.quote("a\"b\\c\nd\u0001")).isEqualTo("\"a\\\"b\\\\c\\nd\\x01\"");
        assertThat(AssetOpFixMain.hasControl("ok 名字")).isFalse();
        assertThat(AssetOpFixMain.hasControl("a\tb")).isTrue();
    }

    @Test
    void 配置读取_缺省读jar里的application_yaml_环境变量占位符照常解析() throws Exception {
        var env = AssetOpFixEnvironment.load(null);
        // 仅给默认yaml的占位符解析提供局部测试输入，不读取真实部署主体或口令。
        env.getPropertySources().addFirst(new MapPropertySource("assetopfix-test-sql-credentials", Map.of(
                "MMORPG_SQL_USERNAME", "assetopfix_test_user", "MMORPG_SQL_PASSWORD", "not-a-real-password")));
        assertThat(env.getProperty("spring.datasource.url")).contains("useAffectedRows=true")
                .contains("innodb_lock_wait_timeout=1");
        assertThat(env.getProperty("game.redis.database", Integer.class)).isEqualTo(12);
        assertThat(env.getProperty("spring.datasource.username")).isEqualTo("assetopfix_test_user");
        assertThat(env.getProperty("spring.datasource.password")).isEqualTo("not-a-real-password");
    }

    // ================================================================ 工具

    private int run(String... args) {
        return run((path, database) -> {
            opened = true;
            return new AssetOpFixMain.OpenedStore(store, player -> {
                ledgerReads.add(player);
                onLedgerRead.run();
                return saved;
            }, () -> closed = true, LEASE_MS);
        }, args);
    }

    private int run(AssetOpFixMain.StoreOpener opener, String... args) {
        out.reset();
        err.reset();
        return AssetOpFixMain.run(args, new PrintStream(out, true, UTF_8), new PrintStream(err, true, UTF_8), opener, () -> NOW, ms -> {
            waits.add(ms);
            whileWaiting.run();
        });
    }

    /** 核对清单已经看过的 resolve。 */
    private int resolve(long opId, String as, String... extra) {
        return run(Stream.concat(Stream.of(resolveArgs(opId, as)), Stream.concat(Stream.of("-txlog-checked"), Stream.of(extra)))
                .toArray(String[]::new));
    }

    private static String[] resolveArgs(long opId, String as) {
        String id = Long.toUnsignedString(opId);
        return new String[] {"resolve", "-op", id, "-as", as, "-operator", "ops-li", "-reason", "工单 OPS-1 \"已核对\"", "-confirm", id};
    }

    private String out() {
        return out.toString(UTF_8);
    }

    private String err() {
        return err.toString(UTF_8);
    }

    /** 表里这一行的各列。 */
    private List<String> columns(long opId) {
        return out().lines().map(line -> List.of(line.split(" +"))).filter(line -> line.getFirst().equals(Long.toString(opId)))
                .findFirst().orElseThrow();
    }

    /** 卡住的一行：满足行上的全部前置，也够安静；seq 与 op_id 取同一个数。 */
    private static GuildAssetOpRow.Builder stuck(long opId) {
        return InMemoryAssetStore.pending(opId, PLAYER, opId, AssetBundle.getDefaultInstance()).setPayload(gold(100)).setAttempts(12)
                .setCreatedMs(OLD).setLastSendMs(OLD).setFundsDelta(12_000).setContributionDelta(120);
    }

    private static ByteString gold(long amount) {
        return AssetBundle.newBuilder().addCurrencies(AssetCurrency.newBuilder().setCurrencyType(0).setAmount(amount)).build().toByteString();
    }

    private void change(long opId, UnaryOperator<GuildAssetOpRow.Builder> change) {
        store.insert(change.apply(store.row(opId).toBuilder()).build());
    }

    /** 存档里这一行的 seq 已有结局，收据是按 row 还原的那条请求。 */
    private static Read decided(GuildAssetOpRow row, boolean applied, boolean partial) throws InvalidProtocolBufferException {
        long bit = 1L << (row.getSeq() - 1);
        AssetOpStreamLedgerState.Builder stream = AssetOpStreamLedgerState.newBuilder().setStream(row.getStream())
                .setStreamEpoch(row.getStreamEpoch()).setMaxSeq(row.getSeq());
        for (int word = 0; word < AssetLedgerRules.WINDOW_WORDS; word++) {
            stream.addSeenBits(word == 0 ? bit : 0);
            stream.addAppliedBits(word == 0 && applied ? bit : 0);
        }
        if (partial) {
            stream.addPartialSeqs(row.getSeq());
        }
        stream.addReceipts(AssetOpReceiptState.newBuilder().setSeq(row.getSeq()).setCorrelationId(row.getOpId())
                .setRequestDigest(AssetOpSignatures.requestDigest(AssetOp.of(row).request())));
        return new Read.Loaded(PersistedAssetLedger.restore(AssetOpLedgerState.newBuilder().addStreams(stream).build()));
    }
}
