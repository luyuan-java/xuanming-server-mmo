package com.game.player.store.asset;

import com.game.player.store.asset.PersistedAssetLedgerReader.Owned;
import com.game.player.store.asset.PersistedAssetLedgerReader.Ownership;
import com.game.player.store.asset.PersistedAssetLedgerReader.Read;
import com.google.protobuf.ByteString;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * 一条卡死的资产指令能不能人工终结：帮会与交易的运维工具共用（规则同 Go 版 {@code shared/assetop/manual_evidence.go} 的 JudgeManual）。
 * 只认玩家已提交的账本，不认资产流水：流水会积压、也会丢个别记录，没有流水证明不了没应用过。
 *
 * @param detail   给操作员看的一句话，进工具输出
 * @param original 应用过的话收据里留着的原件（扣走具体一件装备、一只宝宝才有），其余为空
 */
public record ManualOpEvidence(Verdict verdict, String detail, ByteString original) {

    /** 判「从未应用」时，距最后一次可能的发送至少隔这么久（租约更长就按租约）：一次投递以秒计，隔这么久就没有还在路上的。 */
    private static final long QUIET_FLOOR_MS = TimeUnit.MINUTES.toMillis(30);

    public enum Verdict {
        /** 证明不了，两种终结都不许。 */
        NONE("none"),
        /** 应用过（全额），收据是这一条请求的。 */
        APPLIED("applied"),
        /** 只发放了一部分：要逐件核对，两种终结都不对。 */
        PARTIAL("none"),
        /** 被拒过（含中止占位），收据是这一条请求的。 */
        REJECTED("aborted"),
        /** 写权已释放、账本没见过、这一行也安静：没有谁还能应用它。 */
        NEVER_APPLIED("aborted");

        private final String allowedAs;

        Verdict(String allowedAs) {
            this.allowedAs = allowedAs;
        }

        /** 这份结论下唯一能选的结局；没有可选的是 none。 */
        public String allowedAs() {
            return allowedAs;
        }

        /** 工具输出与审计行里的写法。 */
        public String label() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /**
     * 判定要用的行上事实。
     *
     * @param requestDigest    按这一行还原出的请求的摘要，用来核收据
     * @param originalRequired 应用过的话收据里必须还留着原件：扣走的是具体一件装备、一只宝宝，没有原件就没法转交
     * @param partialAnswered  scene 答过部分发放；账本里的标记可能已被挤掉，所以行上记过的也算
     */
    public record Op(int stream, long epoch, long seq, long opId, ByteString requestDigest, boolean originalRequired,
                     boolean partialAnswered, long lastSendMs, long leaseUntilMs) {
    }

    /**
     * @param owned   写权与账本，必须出自同一次读。读失败不归这里判，调用方先报错停下
     * @param leaseMs 投递循环领一行的租约
     */
    public static ManualOpEvidence judge(Owned owned, Op op, long nowMs, long leaseMs) {
        if (owned.ownership() == Ownership.MISSING || !(owned.ledger() instanceof Read.Loaded loaded)) {
            return none("the player has no committed asset ledger");
        }
        PersistedAssetLedger ledger = loaded.ledger();
        AssetSeqState state = ledger.classify(op.stream(), op.epoch(), op.seq());
        return switch (state) {
            case APPLIED, REJECTED -> decided(ledger, op, state == AssetSeqState.APPLIED);
            case UNSEEN, AHEAD_OF_WINDOW -> unseen(owned.ownership(), op, nowMs, leaseMs);
            // 滑出窗口、纪元对不上、账本损坏都给不出结局。跳号过远按理没应用过，但账本恢复到更早的时间点也会这样，不替人下结论
            default -> none("the committed ledger cannot tell (" + state + ")");
        };
    }

    private static ManualOpEvidence decided(PersistedAssetLedger ledger, Op op, boolean applied) {
        if (!ledger.identityMatches(op.stream(), op.epoch(), op.seq(), op.opId(), op.requestDigest())) {
            return none("the committed ledger has an outcome for this seq, but its receipt is not this request");
        }
        if (!applied) {
            return new ManualOpEvidence(Verdict.REJECTED, "the committed ledger records this request as rejected", ByteString.EMPTY);
        }
        if (op.partialAnswered() || ledger.isPartial(op.stream(), op.seq())) {
            return new ManualOpEvidence(Verdict.PARTIAL, "only a part was granted, reconcile it item by item", ByteString.EMPTY);
        }
        ByteString original = ledger.receipt(op.stream(), op.epoch(), op.seq()).getSnapshotProto();
        if (op.originalRequired() && original.isEmpty()) {
            return none("the asset was taken, but the receipt does not hold the original item or pet");
        }
        return new ManualOpEvidence(Verdict.APPLIED, "the committed ledger records this request as applied", original);
    }

    private static ManualOpEvidence unseen(Ownership ownership, Op op, long nowMs, long leaseMs) {
        if (ownership != Ownership.RELEASED) {
            return none("the committed ledger has not seen this seq, but a scene still holds the player and may have applied it in memory");
        }
        // 每次发送都落在某个租约里，没正常收尾的租约留着到期时刻：最后一次可能的发送是两个时刻里晚的那个。没记过发送时刻就算不出间隔
        long lastPossibleSendMs = Math.max(op.lastSendMs(), op.leaseUntilMs());
        long quietMs = Math.max(QUIET_FLOOR_MS, leaseMs);
        if (op.lastSendMs() == 0 || nowMs - lastPossibleSendMs < quietMs) {
            return none("the committed ledger has not seen this seq, but a delivery was possible within the last "
                    + TimeUnit.MILLISECONDS.toMinutes(quietMs) + " minutes");
        }
        return new ManualOpEvidence(Verdict.NEVER_APPLIED,
                "no scene holds the player, the committed ledger has not seen this seq and no delivery is in flight", ByteString.EMPTY);
    }

    /** 证明不了；行上的载荷解不开、还原不出请求时调用方也用它。 */
    public static ManualOpEvidence none(String detail) {
        return new ManualOpEvidence(Verdict.NONE, detail, ByteString.EMPTY);
    }
}
