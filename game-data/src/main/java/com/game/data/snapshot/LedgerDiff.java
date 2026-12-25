package com.game.data.snapshot;

import com.game.player.store.asset.AssetLedgerRules;
import com.game.player.store.asset.AssetSeqState;
import com.game.player.store.asset.PersistedAssetLedger;
import com.game.player.store.inbox.InboxLedgerRules;
import com.game.player.store.state.AssetOpLedgerState;
import com.game.player.store.state.AssetOpStreamLedgerState;
import com.game.player.store.state.InboxDomainCursorState;
import com.game.player.store.state.InboxLedgerState;
import com.game.player.store.state.PlayerState;
import com.game.proto.player_inbox.PlayerInboxDomain;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 账本差集（data-ops-spec §4.6.2，D8）：比较快照里的资产通道账本 S 与当前已落盘的账本 C，列出「快照之后在玩家身上已应用」的
 * (流, 纪元, seq)，或判该流「不可证明」。立即可得、不用等沉降；对交易流同样有效。规则全部来自 game-player-store 的
 * {@link AssetLedgerRules}（与 scene 在线账本、帮会离线读结局同一份判定代码）。
 *
 * <p>判定（逐条流）：
 * <ul>
 *   <li>任一侧账本损坏（{@link AssetLedgerRules#validate} 不通过）→ 整个玩家不可证明，不列行；</li>
 *   <li>S 没有这条流：C 的水位 &gt; 0 → 不可证明（已滑出窗口的 seq 无从得知）；否则 C 窗口里已应用的 seq 全是分歧行；</li>
 *   <li>纪元不同 → 不可证明；</li>
 *   <li>同纪元：C 水位低于 S → 不可证明（当前比快照还旧）；C 水位越过 S 的窗口上沿、或 (S 水位, C 水位] 里有 S 未见的 seq → 不可证明；
 *       C 窗口里已应用、而 S 判为未应用的 seq → 分歧行（S 那里已滑出窗口的同样不可证明）。</li>
 * </ul>
 * C 有、S 也有而 C 没有的流不产生分歧（当前什么都没应用）。分歧行至多 {@link #MAX_ROWS} 条。
 *
 * <p>它是帮会检查的<b>保守超集</b>：快照之后已应用、但调用方还没终结的指令其实可安全回退（会被重投、相对快照恰好一次），也会被列出。
 * 7.2a 只在快照差异里展示（§3.6 第 7 项）；7.2b 起同时是回档的账本差集闸（{@code RollbackJob} 与回档 dry-run 都调它）。
 * 本类一直在 game-data（规格初稿曾打算 7.2b 挪进 game-player-store 的 asset 包，没有挪，§4.6.2 / §13.1 第 2 条）；判定规则本身复用
 * game-player-store 的 {@link PersistedAssetLedger} / {@link AssetLedgerRules}，与 scene 在线账本是同一份代码。
 *
 * <p>收件箱账本（{@code inbox_ledger}）一并比：逐域列出快照之后又终结到哪（{@link InboxRow}）。收件箱已确认的条目不会再投，
 * 效果随资产退掉就是真的没了；别人付了钱的（赠礼）要运维接受，自己打出来的（战斗结算）与快照之后的其它收益同样处理，只列不拦。
 */
public final class LedgerDiff {

    public static final int MAX_ROWS = 1000;

    /** 一条分歧：快照之后已应用的 (流, 纪元, seq)。 */
    public record Row(int stream, long epoch, long seq) {
    }

    /** 一条流不可证明的原因。{@code stream} 为 0 表示整本账本（损坏）。 */
    public record Unprovable(int stream, String reason) {
    }

    /**
     * 收件箱一个域在快照之后又终结的一段 {@code (after, through]}：效果会随资产退掉。
     *
     * @param divergence 算不算分歧（要 {@code acceptDivergence}）；false = 只列出
     */
    public record InboxRow(int domain, long after, long through, boolean divergence) {

        /** 快照差异、回档 dry-run 与作业事件共用的写法。 */
        public Map<String, Object> view() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("domain", Integer.toUnsignedLong(domain));
            m.put("after", Long.toUnsignedString(after));
            m.put("through", Long.toUnsignedString(through));
            m.put("divergence", divergence);
            return m;
        }
    }

    /**
     * @param rows          资产通道的分歧行
     * @param rowsTruncated 分歧行超过上限被截断
     * @param inbox         收件箱在快照之后又终结过条目的域（不含处置域，见 {@link #inboxEffectsKept}）
     * @param unprovable    不可证明的流
     */
    public record Result(List<Row> rows, boolean rowsTruncated, List<InboxRow> inbox, List<Unprovable> unprovable) {

        /** 没有分歧、没有不可证明。 */
        public boolean clean() {
            return divergenceRows() == 0 && unprovable.isEmpty();
        }

        /** 分歧行数：资产通道逐 seq 一行，收件箱算分歧的域一域一行。 */
        public int divergenceRows() {
            return rows.size() + (int) inbox.stream().filter(InboxRow::divergence).count();
        }
    }

    private LedgerDiff() {
    }

    /**
     * 处置域：执行出来的封币种、封物品获取回档不解除（data-ops-spec D6），水位跟着效果留现档。
     * 欠款类处置还没开放；欠款在货币段、会随资产退掉，开放时要重定这个域的口径。
     */
    public static boolean inboxEffectsKept(int domain) {
        return domain == PlayerInboxDomain.PLAYER_INBOX_DOMAIN_SCENE_GM_SANCTION_VALUE;
    }

    public static Result compare(PlayerState snapshot, PlayerState current) {
        AssetOpLedgerState s = snapshot.getAssetLedger();
        AssetOpLedgerState c = current.getAssetLedger();
        List<Unprovable> unprovable = new ArrayList<>();
        List<InboxRow> inbox = inboxRows(snapshot.getInboxLedger(), current.getInboxLedger(), unprovable);
        String sInvalid = AssetLedgerRules.validate(s);
        String cInvalid = AssetLedgerRules.validate(c);
        if (sInvalid != null || cInvalid != null) {
            if (sInvalid != null) {
                unprovable.add(new Unprovable(0, "快照账本损坏：" + sInvalid));
            }
            if (cInvalid != null) {
                unprovable.add(new Unprovable(0, "当前账本损坏：" + cInvalid));
            }
            return new Result(List.of(), false, inbox, unprovable);
        }
        PersistedAssetLedger sLedger = PersistedAssetLedger.restore(s);
        Map<Integer, AssetOpStreamLedgerState> sStreams = byStream(s);
        List<Row> rows = new ArrayList<>();
        boolean[] truncated = {false};
        for (AssetOpStreamLedgerState cs : byStream(c).values()) {
            int stream = cs.getStream();
            AssetOpStreamLedgerState ss = sStreams.get(stream);
            long epoch = cs.getStreamEpoch();
            if (ss == null) {
                if (cs.getWatermark() != 0) {
                    unprovable.add(new Unprovable(stream, "快照里没有这条流，而当前水位 "
                            + Long.toUnsignedString(cs.getWatermark()) + " > 0（已滑出窗口的 seq 无从得知）"));
                    continue;
                }
                forEachApplied(cs, seq -> addRow(rows, truncated, new Row(stream, epoch, seq)));
                continue;
            }
            if (ss.getStreamEpoch() != epoch) {
                unprovable.add(new Unprovable(stream, "纪元不同：快照 " + Long.toUnsignedString(ss.getStreamEpoch())
                        + "，当前 " + Long.toUnsignedString(epoch)));
                continue;
            }
            long sWatermark = ss.getWatermark();
            long cWatermark = cs.getWatermark();
            if (Long.compareUnsigned(cWatermark, sWatermark) < 0) {
                unprovable.add(new Unprovable(stream, "当前水位 " + Long.toUnsignedString(cWatermark) + " 低于快照水位 "
                        + Long.toUnsignedString(sWatermark)));
                continue;
            }
            String gap = gapReason(ss, sWatermark, cWatermark);
            if (gap != null) {
                unprovable.add(new Unprovable(stream, gap));
            }
            boolean[] behind = {false};
            forEachApplied(cs, seq -> {
                AssetSeqState state = sLedger.classify(stream, epoch, seq);
                if (state == AssetSeqState.APPLIED) {
                    return;
                }
                if (state == AssetSeqState.BEHIND_WINDOW) {
                    behind[0] = true;
                    return;
                }
                addRow(rows, truncated, new Row(stream, epoch, seq));
            });
            if (behind[0] && gap == null) {
                unprovable.add(new Unprovable(stream, "当前已应用的 seq 在快照里已滑出窗口"));
            }
        }
        return new Result(rows, truncated[0], inbox, unprovable);
    }

    private static List<InboxRow> inboxRows(InboxLedgerState s, InboxLedgerState c, List<Unprovable> unprovable) {
        String sInvalid = InboxLedgerRules.validate(s, false);
        String cInvalid = InboxLedgerRules.validate(c, false);
        if (sInvalid != null) {
            unprovable.add(new Unprovable(0, "快照收件箱账本损坏：" + sInvalid));
        }
        if (cInvalid != null) {
            unprovable.add(new Unprovable(0, "当前收件箱账本损坏：" + cInvalid));
        }
        List<InboxRow> rows = new ArrayList<>();
        if (sInvalid != null || cInvalid != null) {
            return rows;
        }
        for (InboxDomainCursorState cursor : c.getCursorsList()) {
            int domain = cursor.getDomain();
            long after = InboxLedgerRules.decidedThrough(s, domain);
            if (!inboxEffectsKept(domain) && Long.compareUnsigned(cursor.getDecidedThroughSeq(), after) > 0) {
                // 不认识的新域按分歧算：宁可多让运维接受一次，也不静默退掉别人付过钱的东西
                rows.add(new InboxRow(domain, after, cursor.getDecidedThroughSeq(),
                        domain != PlayerInboxDomain.PLAYER_INBOX_DOMAIN_SCENE_BATTLE_SETTLEMENT_VALUE));
            }
        }
        return rows;
    }

    /** (S 水位, C 水位] 里有没有 S 未见的 seq（它们已滑出 C 的窗口，C 的结局无从得知）；有就给出原因。 */
    private static String gapReason(AssetOpStreamLedgerState ss, long sWatermark, long cWatermark) {
        if (cWatermark == sWatermark) {
            return null;
        }
        long gap = cWatermark - sWatermark; // 无符号差，cWatermark > sWatermark 已保证
        if (Long.compareUnsigned(gap, AssetLedgerRules.WINDOW_BITS) > 0) {
            return "当前水位越过快照窗口上沿（差 " + Long.toUnsignedString(gap) + "）";
        }
        for (int i = 0; i < (int) gap; i++) {
            if (!bit(ss.getSeenBits(i >>> 6), i)) {
                return "快照未见的 seq " + Long.toUnsignedString(sWatermark + 1 + i) + " 已滑出当前窗口";
            }
        }
        return null;
    }

    @FunctionalInterface
    private interface SeqConsumer {
        void accept(long seq);
    }

    /** C 窗口里已应用的每个 seq（升序）。位图字数已由 validate 保证。 */
    private static void forEachApplied(AssetOpStreamLedgerState stream, SeqConsumer consumer) {
        long watermark = stream.getWatermark();
        for (int i = 0; i < AssetLedgerRules.WINDOW_BITS; i++) {
            if (bit(stream.getAppliedBits(i >>> 6), i)) {
                consumer.accept(watermark + 1 + i);
            }
        }
    }

    private static boolean bit(long word, int index) {
        return (word >>> (index & 63) & 1L) != 0;
    }

    private static void addRow(List<Row> rows, boolean[] truncated, Row row) {
        if (rows.size() >= MAX_ROWS) {
            truncated[0] = true;
            return;
        }
        rows.add(row);
    }

    private static Map<Integer, AssetOpStreamLedgerState> byStream(AssetOpLedgerState ledger) {
        Map<Integer, AssetOpStreamLedgerState> out = new TreeMap<>();
        for (AssetOpStreamLedgerState stream : ledger.getStreamsList()) {
            out.put(stream.getStream(), stream);
        }
        return out;
    }
}
