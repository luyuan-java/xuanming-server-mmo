package com.game.trade.commerce;

import static com.game.trade.commerce.CommerceStore.OP_ABORTED;
import static com.game.trade.commerce.CommerceStore.OP_APPLIED;
import static com.game.trade.commerce.CommerceStore.OP_PENDING;
import static com.game.trade.commerce.CommerceStore.REASON_PARTIAL;
import static com.game.trade.commerce.TradeAssetOpFixMain.EXIT_ERROR;
import static com.game.trade.commerce.TradeAssetOpFixMain.EXIT_NOT_PENDING;
import static com.game.trade.commerce.TradeAssetOpFixMain.EXIT_OK;
import static com.game.trade.commerce.TradeAssetOpFixMain.EXIT_REJECTED;
import static com.game.trade.commerce.TradeAssetOpLoopTest.applied;
import static com.game.trade.commerce.TradeAssetOpLoopTest.rejected;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.game.api.proto.AssetBundle;
import com.game.api.proto.AssetCurrency;
import com.game.api.proto.AssetOutcome;
import com.game.player.store.asset.PersistedAssetLedger;
import com.game.player.store.asset.PersistedAssetLedgerReader;
import com.game.player.store.asset.PersistedAssetLedgerReader.Owned;
import com.game.player.store.asset.PersistedAssetLedgerReader.Ownership;
import com.game.player.store.asset.PersistedAssetLedgerReader.Read;
import com.game.trade.store.pb.TradeAssetOpRow;
import com.game.trade.store.pb.TradeCommerceRow;
import com.google.protobuf.ByteString;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** 人工终结卡死资产指令的命令行：SQL 是真的（H2），玩家存档由用例给定，观察期不真等。 */
class TradeAssetOpFixMainTest {

    private static final long PLAYER = 11, OTHER_PLAYER = 12, CONTRACT = 900, EPOCH = 1_700_000_000_000L;
    private static final ByteString GOLD = AssetBundle.newBuilder()
            .addCurrencies(AssetCurrency.newBuilder().setCurrencyType(1).setAmount(50)).build().toByteString();
    private static final ByteString ONE_ITEM = AssetBundle.newBuilder().addItemUuids(77).build().toByteString();
    private static final ByteString ORIGINAL = ByteString.copyFromUtf8("original");
    private static final Read NEVER_SEEN = new Read.Loaded(PersistedAssetLedger.empty());
    private static final Read UNREADABLE = new Read.Failed("down", new SQLException("down"));

    /** 观察期里发生的事。 */
    @FunctionalInterface
    private interface Event {
        void happen() throws Exception;
    }

    @FunctionalInterface
    private interface Saved {
        Read of(TradeAssetOpRow row) throws Exception;
    }

    private final TradeH2 db = new TradeH2();
    private final long now = db.clock.get();
    private final PersistedAssetLedgerReader ledger = mock(PersistedAssetLedgerReader.class);
    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final ByteArrayOutputStream err = new ByteArrayOutputStream();
    private final List<Long> waits = new ArrayList<>();
    private Event whileWaiting = () -> { };
    private Ownership ownership = Ownership.RELEASED;
    private Read saved = NEVER_SEEN;
    private int opened;

    @BeforeEach
    void wire() throws SQLException {
        when(ledger.readWithOwner(anyLong())).thenAnswer(call -> new Owned(ownership, saved));
        db.insert("trade_commerce", TradeCommerceRow.newBuilder().setCommerceId(CONTRACT).setRequestKey("contract").setKind(3)
                .setStatus(CommerceRules.ESCROWING).setSellerPlayerId(PLAYER).setUpdatedMs(now + 30_000).setVersion(1).build());
    }

    @AfterEach
    void close() throws SQLException {
        db.close();
    }

    // ================================================================ 证据决定能选哪种

    @Test
    void 账本给什么结论就只许选那一种() throws Exception {
        record Case(String name, String allowed, TradeAssetOpRow.Builder row, Ownership ownership, Saved saved) {
        }
        long id = 1;
        for (var it : List.of(
                new Case("应用过，玩家在线也算", "applied", stuck(id++), Ownership.HELD, row -> applied(row, false, ByteString.EMPTY)),
                new Case("扣走一件装备，收据里有原件", "applied", stuck(id++).setPayload(ONE_ITEM), Ownership.HELD, row -> applied(row, false, ORIGINAL)),
                new Case("扣走一件装备，收据里没有原件", "none", stuck(id++).setPayload(ONE_ITEM), Ownership.RELEASED,
                        row -> applied(row, false, ByteString.EMPTY)),
                new Case("账本记着部分发放", "none", stuck(id++).setStream(4), Ownership.RELEASED, row -> applied(row, true, ByteString.EMPTY)),
                new Case("行上记着部分发放", "none", stuck(id++).setStream(4).setLastReason(REASON_PARTIAL), Ownership.RELEASED,
                        row -> applied(row, false, ByteString.EMPTY)),
                new Case("被拒过", "aborted", stuck(id++), Ownership.HELD, row -> rejected(row, 0)),
                new Case("收据是另一份载荷的", "none", stuck(id++), Ownership.RELEASED,
                        row -> applied(row.toBuilder().setPayload(ONE_ITEM).build(), false, ORIGINAL)),
                new Case("没见过、已下线、安静够久", "aborted", stuck(id++), Ownership.RELEASED, row -> NEVER_SEEN),
                new Case("没见过，玩家还在线", "none", stuck(id++), Ownership.HELD, row -> NEVER_SEEN),
                new Case("没见过，十分钟前还发过", "none", stuck(id++).setLastSendMs(now - TimeUnit.MINUTES.toMillis(10)), Ownership.RELEASED,
                        row -> NEVER_SEEN),
                new Case("没有这名玩家", "none", stuck(id++), Ownership.MISSING, row -> new Read.Absent()),
                new Case("载荷解不开", "none", stuck(id++).setPayload(ByteString.copyFrom(new byte[] {(byte) 0xff, 1, 2})), Ownership.RELEASED,
                        row -> NEVER_SEEN))) {
            var row = insert(it.row());
            ownership = it.ownership();
            saved = it.saved().of(row);
            for (String as : List.of("applied", "aborted")) {
                if (!as.equals(it.allowed())) {
                    assertThat(resolve(row.getOpId(), as)).as("%s，选 %s", it.name(), as).isEqualTo(EXIT_REJECTED);
                    assertThat(row(row.getOpId())).as("%s，选 %s", it.name(), as).isEqualTo(row);
                }
            }
            if (!it.allowed().equals("none")) {
                assertThat(resolve(row.getOpId(), it.allowed())).as(it.name()).isEqualTo(EXIT_OK);
                assertThat(row(row.getOpId()).getStatus()).as(it.name()).isEqualTo(it.allowed().equals("applied") ? OP_APPLIED : OP_ABORTED);
            }
        }
    }

    @Test
    void 判应用连原件一起写下_不冒充账本自动证明的_合同立刻叫醒() throws Exception {
        saved = applied(insert(stuck(1).setPayload(ONE_ITEM)), false, ORIGINAL);
        assertThat(run("resolve", "--op=1", "-as", "applied", "-operator", "zhang", "-reason", "工单 \"12\"", "-confirm", "1", "-txlog-checked"))
                .isEqualTo(EXIT_OK);

        var done = row(1);
        assertThat(done.getStatus()).isEqualTo(OP_APPLIED);
        assertThat(done.getEscrowSnapshot()).as("没有原件，合同会因为没法转交又被隔离").isEqualTo(ORIGINAL);
        assertThat(done.getDurable()).isFalse();
        assertThat(done.getResolvedBy()).isEqualTo("zhang");
        assertThat(done.getResolveReason()).isEqualTo("工单 \"12\"");
        assertThat(done.getNextAttemptMs()).as("终结时刻，清理按它判龄").isEqualTo(now);
        assertThat(db.store.get(CONTRACT).getUpdatedMs()).isEqualTo(now);
        assertThat(waits).as("有收据作证，不用观察").isEmpty();
        assertThat(out.toString(UTF_8)).contains("[AssetOpManual] operator=\"zhang\" op_id=1 player_id=11 stream=3 seq=1 kind=0 ref_id=900 as=applied"
                + " reason=\"工单 \\\"12\\\"\" evidence=applied evidence_source=player_state finalized=true force=false");
    }

    // ================================================================ 从未应用：观察一阵再写

    @Test
    void 判从未应用_等过观察期_行和账本都再读一遍() throws Exception {
        insert(stuck(1));
        // 玩家不在线时循环只领不发，每次只加次数
        whileWaiting = () -> db.update("UPDATE trade_asset_op SET attempts=attempts+1 WHERE op_id=1");
        assertThat(resolve(1, "aborted")).isEqualTo(EXIT_OK);
        assertThat(waits).containsExactly(TradeAssetOpFixMain.OBSERVE_MS);
        verify(ledger, times(2)).readWithOwner(PLAYER);
        assertThat(row(1).getStatus()).isEqualTo(OP_ABORTED);
        assertThat(row(1).getEscrowSnapshot().isEmpty()).isTrue();
    }

    @Test
    void 观察期里行被动过或证据变了就放手() throws Exception {
        record Case(String name, Event event) {
        }
        long id = 1;
        for (var it : List.of(
                new Case("又被领走", () -> db.update("UPDATE trade_asset_op SET lease_until_ms=? WHERE status=1", now + 10_000)),
                new Case("又发过一次", () -> db.update("UPDATE trade_asset_op SET last_send_ms=? WHERE status=1", now)),
                new Case("循环自己终结了", () -> db.update("UPDATE trade_asset_op SET status=3 WHERE status=1")),
                new Case("行没了", () -> db.update("DELETE FROM trade_asset_op WHERE status=1")),
                new Case("账本里有了", () -> saved = applied(ops().getFirst(), false, ByteString.EMPTY)),
                new Case("玩家上线了", () -> ownership = Ownership.HELD))) {
            db.update("DELETE FROM trade_asset_op");
            insert(stuck(id));
            ownership = Ownership.RELEASED;
            saved = NEVER_SEEN;
            whileWaiting = it.event();
            assertThat(resolve(id++, "aborted")).as(it.name()).isEqualTo(EXIT_NOT_PENDING);
            assertThat(out.toString(UTF_8)).as(it.name()).contains(" evidence=never_applied ").contains(" finalized=false ");
            assertThat(ops()).as(it.name()).noneMatch(op -> op.getStatus() == OP_ABORTED);
        }
    }

    @Test
    void 观察期里被打断或账本读不到_报错且什么都不改() throws Exception {
        insert(stuck(1));
        whileWaiting = () -> {
            throw new InterruptedException();
        };
        assertThat(resolve(1, "aborted")).isEqualTo(EXIT_ERROR);
        assertThat(Thread.interrupted()).as("打断标记还给调用方").isTrue();

        whileWaiting = () -> saved = UNREADABLE;
        assertThat(resolve(1, "aborted")).isEqualTo(EXIT_ERROR);
        assertThat(resolve(1, "aborted")).as("一开始就读不到").isEqualTo(EXIT_ERROR);
        assertThat(ops()).extracting(TradeAssetOpRow::getStatus).containsExactly(OP_PENDING);
    }

    @Test
    void 读完证据之后又被领过的行不写() throws Exception {
        var op = insert(stuck(1));
        when(ledger.readWithOwner(anyLong())).thenAnswer(call -> {
            db.update("UPDATE trade_asset_op SET attempts=attempts+1 WHERE op_id=1");
            return new Owned(ownership, applied(op, false, ByteString.EMPTY));
        });
        assertThat(resolve(1, "applied")).isEqualTo(EXIT_NOT_PENDING);
        assertThat(row(1).getStatus()).isEqualTo(OP_PENDING);
        assertThat(db.store.get(CONTRACT).getUpdatedMs()).as("没写成就不叫醒合同").isEqualTo(now + 30_000);
    }

    // ================================================================ 前置与参数

    @Test
    void 没说核对过流水就只打印清单() throws Exception {
        var op = insert(stuck(1));
        saved = applied(op, false, ByteString.EMPTY);
        assertThat(run("resolve", "-op", "1", "-as", "applied", "-operator", "zhang", "-reason", "ticket-12", "-confirm", "1", "-force"))
                .isEqualTo(EXIT_REJECTED);
        assertThat(err.toString(UTF_8)).contains("-txlog-checked is missing").contains("applied (allows -as applied)");
        assertThat(row(1)).isEqualTo(op);
    }

    @Test
    void 行上的前置不满足就不终结_force只放过次数与结局() throws Exception {
        assertThat(resolve(404, "applied")).as("没有这一行").isEqualTo(EXIT_REJECTED);
        record Case(String name, TradeAssetOpRow.Builder row, int withForce) {
        }
        for (var it : List.of(new Case("已经终结", stuck(1).setStatus(OP_APPLIED), EXIT_REJECTED),
                new Case("才建二十九分钟", stuck(2).setCreatedMs(now - TimeUnit.MINUTES.toMillis(29)), EXIT_REJECTED),
                new Case("只试过九次", stuck(3).setAttempts(9), EXIT_OK),
                new Case("scene 没答不知道", stuck(4).setLastOutcome(AssetOutcome.ASSET_OUTCOME_RETRY_VALUE), EXIT_OK))) {
            var row = insert(it.row());
            saved = applied(row, false, ByteString.EMPTY);
            assertThat(resolve(row.getOpId(), "applied")).as(it.name()).isEqualTo(EXIT_REJECTED);
            assertThat(row(row.getOpId())).as(it.name()).isEqualTo(row);
            assertThat(resolve(row.getOpId(), "applied", "-force")).as("%s，加 -force", it.name()).isEqualTo(it.withForce());
        }
    }

    @Test
    void 参数写错不连库() {
        String good = "resolve -op 1 -as applied -operator zhang -reason t -confirm 1";
        for (String line : List.of("", "fix", "-x list", "list extra", "list -op 1", "list -limit", "list -limit 0", "list -limit 501",
                "list -limit 5 -limit 6", "list -min-age-min -1", "resolve", good.replace("applied", "rejected"), good.replace("-op 1", "-op 0"),
                good.replace("-op 1", "-op x"), good.replace("-confirm 1", "-confirm 2"), good.replace(" -confirm 1", ""),
                good.replace("-operator zhang ", ""), good.replace("zhang", "z".repeat(65)), good.replace("-reason t ", ""), good + " -force=true",
                good + " extra")) {
            assertThat(run(line.isEmpty() ? new String[0] : line.split(" "))).as(line).isEqualTo(EXIT_REJECTED);
            assertThat(err.toString(UTF_8)).as(line).contains("usage: TradeAssetOpFixMain");
        }
        assertThat(run("resolve", "-op", "1", "-as", "applied", "-operator", "zhang", "-reason", "a\n[AssetOpManual] forged", "-confirm", "1"))
                .as("说明里带换行，能伪造出第二条审计行").isEqualTo(EXIT_REJECTED);
        assertThat(opened).isZero();
    }

    // ================================================================ 列表

    @Test
    void 列表写明每条能选的终结_账本读不到的标出来并以失败退出() throws Exception {
        var first = insert(stuck(1));
        insert(stuck(2).setAttempts(3));
        insert(stuck(3).setPlayerId(OTHER_PLAYER));
        insert(stuck(4).setCreatedMs(now - TimeUnit.MINUTES.toMillis(59)));
        saved = applied(first, false, ByteString.EMPTY);
        when(ledger.readWithOwner(OTHER_PLAYER)).thenReturn(new Owned(Ownership.UNKNOWN, UNREADABLE));

        assertThat(run("list")).isEqualTo(EXIT_ERROR);
        var lines = out.toString(UTF_8).lines().toList();
        assertThat(lines).as("不满六十分钟的不列，末尾一行说明").hasSize(4);
        assertThat(lines.get(0)).startsWith("op_id=1 player_id=11 ").endsWith(" age_min=120 evidence=applied allowed=applied resolvable=yes");
        assertThat(lines.get(1)).startsWith("op_id=2 ").endsWith(" evidence=never_applied allowed=aborted resolvable=force");
        assertThat(lines.get(2)).startsWith("op_id=3 ").endsWith(" evidence=error allowed=none resolvable=no");
        verify(ledger, times(1)).readWithOwner(PLAYER);

        assertThat(run("list", "--limit=1", "-min-age-min", "30")).as("读得到的都读到了").isEqualTo(EXIT_OK);
        assertThat(out.toString(UTF_8).lines()).hasSize(2);
    }

    // ================================================================ 夹具

    /** 两小时前建的扣款：scene 答了十次「不知道」，最后一次发送在四十分钟前。 */
    private TradeAssetOpRow.Builder stuck(long opId) {
        return TradeAssetOpRow.newBuilder().setOpId(opId).setPlayerId(PLAYER).setStream(3).setStreamEpoch(EPOCH).setSeq(opId)
                .setStatus(OP_PENDING).setTxType(3).setRefKind(2).setRefId(CONTRACT).setPayload(GOLD).setAttempts(10)
                .setCreatedMs(now - TimeUnit.HOURS.toMillis(2)).setLastSendMs(now - TimeUnit.MINUTES.toMillis(40)).setNextAttemptMs(now);
    }

    private TradeAssetOpRow insert(TradeAssetOpRow.Builder op) throws SQLException {
        db.insert("trade_asset_op", op.build());
        return row(op.getOpId());
    }

    private List<TradeAssetOpRow> ops() throws SQLException {
        return TradeH2.ops(db.store, "op_id>0");
    }

    private TradeAssetOpRow row(long opId) throws SQLException {
        return TradeH2.ops(db.store, "op_id=?", opId).getFirst();
    }

    private int resolve(long opId, String as, String... more) {
        var args = new ArrayList<>(List.of("resolve", "-op", Long.toString(opId), "-as", as, "-operator", "zhang", "-reason", "ticket-12",
                "-confirm", Long.toString(opId), "-txlog-checked"));
        args.addAll(List.of(more));
        return run(args.toArray(String[]::new));
    }

    private int run(String... args) {
        out.reset();
        err.reset();
        return TradeAssetOpFixMain.run(List.of(args), (configFile, expectDatabase) -> {
            opened++;
            return new TradeAssetOpFixMain.Access(db.store, ledger);
        }, db.clock::get, this::pause, new PrintStream(out, true, UTF_8), new PrintStream(err, true, UTF_8));
    }

    private void pause(long ms) throws InterruptedException {
        waits.add(ms);
        try {
            whileWaiting.happen();
        } catch (InterruptedException interrupted) {
            throw interrupted;
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }
}
