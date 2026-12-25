package com.game.player.store.asset;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.player.store.asset.ManualOpEvidence.Op;
import com.game.player.store.asset.ManualOpEvidence.Verdict;
import com.game.player.store.asset.PersistedAssetLedgerReader.Owned;
import com.game.player.store.asset.PersistedAssetLedgerReader.Ownership;
import com.game.player.store.asset.PersistedAssetLedgerReader.Read;
import com.game.player.store.state.AssetOpLedgerState;
import com.game.player.store.state.AssetOpReceiptState;
import com.game.player.store.state.AssetOpStreamLedgerState;
import com.google.protobuf.ByteString;
import java.util.List;
import org.junit.jupiter.api.Test;

class ManualOpEvidenceTest {

    private static final int STREAM = 3;
    private static final long EPOCH = 1_700_000_000_000L, NOW = EPOCH + 90_000_000L, LEASE_MS = 10_000, QUIET_MS = 30 * 60_000L;
    private static final ByteString DIGEST = ByteString.copyFrom(new byte[32]);
    private static final Read LEDGER = new Read.Loaded(ledger());

    /** seq 1 应用且留着原件、2 应用但没有原件、3 部分发放、4 拒绝；收据的指令号是 100 + seq。 */
    private static PersistedAssetLedger ledger() {
        var stream = AssetOpStreamLedgerState.newBuilder().setStream(STREAM).setStreamEpoch(EPOCH).setMaxSeq(4).addPartialSeqs(3);
        for (int word = 0; word < AssetLedgerRules.WINDOW_WORDS; word++) {
            stream.addSeenBits(word == 0 ? 0b1111 : 0).addAppliedBits(word == 0 ? 0b0111 : 0);
        }
        for (long seq = 1; seq <= 4; seq++) {
            stream.addReceipts(AssetOpReceiptState.newBuilder().setSeq(seq).setCorrelationId(100 + seq).setRequestDigest(DIGEST)
                    .setSnapshotProto(seq == 1 ? ByteString.copyFromUtf8("original") : ByteString.EMPTY));
        }
        var ledger = PersistedAssetLedger.restore(AssetOpLedgerState.newBuilder().addStreams(stream).build());
        assertThat(ledger.invalidReason()).isNull();
        return ledger;
    }

    private static Op op(long seq) {
        return new Op(STREAM, EPOCH, seq, 100 + seq, DIGEST, false, false, NOW - QUIET_MS, 0);
    }

    private static Verdict judge(Ownership ownership, Read ledger, Op op) {
        return ManualOpEvidence.judge(new Owned(ownership, ledger), op, NOW, LEASE_MS).verdict();
    }

    @Test
    void 账本里有结局_收据是这一条的才算数() {
        assertThat(judge(Ownership.HELD, LEDGER, op(1))).as("有收据作证，玩家在线也算").isEqualTo(Verdict.APPLIED);
        assertThat(judge(Ownership.HELD, LEDGER, op(4))).isEqualTo(Verdict.REJECTED);
        assertThat(judge(Ownership.HELD, LEDGER, op(3))).isEqualTo(Verdict.PARTIAL);
        assertThat(judge(Ownership.HELD, LEDGER, new Op(STREAM, EPOCH, 1, 101, DIGEST, false, true, 0, 0)))
                .as("行上记过部分发放").isEqualTo(Verdict.PARTIAL);
        assertThat(judge(Ownership.RELEASED, LEDGER, new Op(STREAM, EPOCH, 1, 999, DIGEST, false, false, NOW - QUIET_MS, 0)))
                .as("别的指令的收据").isEqualTo(Verdict.NONE);
        assertThat(judge(Ownership.RELEASED, LEDGER,
                new Op(STREAM, EPOCH, 4, 104, ByteString.copyFromUtf8("x".repeat(32)), false, false, NOW - QUIET_MS, 0)))
                .as("同一条指令、载荷不同：拒绝也要核收据").isEqualTo(Verdict.NONE);
    }

    @Test
    void 扣走具体一件装备_收据里没有原件不算应用() {
        assertThat(judge(Ownership.HELD, LEDGER, new Op(STREAM, EPOCH, 1, 101, DIGEST, true, false, 0, 0))).isEqualTo(Verdict.APPLIED);
        assertThat(judge(Ownership.HELD, LEDGER, new Op(STREAM, EPOCH, 2, 102, DIGEST, true, false, 0, 0))).isEqualTo(Verdict.NONE);
        assertThat(judge(Ownership.HELD, LEDGER, op(2))).as("扣的是货币、可堆叠物品，不需要原件").isEqualTo(Verdict.APPLIED);
    }

    @Test
    void 账本没见过_写权已释放又安静够久才算从未应用() {
        assertThat(judge(Ownership.RELEASED, LEDGER, op(5))).isEqualTo(Verdict.NEVER_APPLIED);
        assertThat(judge(Ownership.RELEASED, new Read.Loaded(PersistedAssetLedger.empty()), op(1))).isEqualTo(Verdict.NEVER_APPLIED);
        assertThat(judge(Ownership.HELD, LEDGER, op(5))).as("scene 内存里可能已经应用").isEqualTo(Verdict.NONE);
        record Times(String name, long lastSendMs, long leaseUntilMs) {
        }
        for (var times : List.of(new Times("没记过发送时刻", 0, 0), new Times("刚发过", NOW - QUIET_MS + 1, 0),
                new Times("正被领着", NOW - QUIET_MS, NOW + 1), new Times("租约刚到期", NOW - QUIET_MS, NOW - QUIET_MS + 1))) {
            assertThat(judge(Ownership.RELEASED, LEDGER,
                    new Op(STREAM, EPOCH, 5, 105, DIGEST, false, false, times.lastSendMs(), times.leaseUntilMs())))
                    .as(times.name()).isEqualTo(Verdict.NONE);
        }
        assertThat(ManualOpEvidence.judge(new Owned(Ownership.RELEASED, LEDGER), op(5), NOW, QUIET_MS + 1).verdict())
                .as("租约比三十分钟还长就按租约").isEqualTo(Verdict.NONE);
    }

    @Test
    void 账本判不了就不下结论() {
        assertThat(judge(Ownership.MISSING, new Read.Absent(), op(1))).isEqualTo(Verdict.NONE);
        assertThat(judge(Ownership.RELEASED, new Read.Absent(), op(1))).isEqualTo(Verdict.NONE);
        assertThat(judge(Ownership.RELEASED, LEDGER, new Op(STREAM, EPOCH - 1, 1, 101, DIGEST, false, false, NOW - QUIET_MS, 0)))
                .as("旧纪元").isEqualTo(Verdict.NONE);
        assertThat(judge(Ownership.RELEASED, LEDGER, op(4 + 257))).as("跳号过远").isEqualTo(Verdict.NONE);
    }

    @Test
    void 每种结论只放行一种终结() {
        assertThat(Verdict.APPLIED.allowedAs()).isEqualTo("applied");
        assertThat(Verdict.REJECTED.allowedAs()).isEqualTo("aborted");
        assertThat(Verdict.NEVER_APPLIED.allowedAs()).isEqualTo("aborted");
        assertThat(Verdict.PARTIAL.allowedAs()).isEqualTo("none");
        assertThat(Verdict.NONE.allowedAs()).isEqualTo("none");
    }
}
