package com.game.inbox.rules;

import com.game.proto.player_inbox.PlayerInboxFenceVerdict;

/**
 * owner_epoch 围栏的纯判定（mmorpg {@code go/player_inbox/internal/inbox/fence.go}，设计 §7.8、IB-8）。
 *
 * <pre>
 * | 条件                       | 结局           | 动作                               |
 * | req == 0                   | EPOCH_REQUIRED | 拒绝，不改任何状态                  |
 * | req &lt; fence                | STALE          | 拒绝，不投递、不终结（另按 R 分类）  |
 * | req == fence               | MATCH          | 放行                               |
 * | req &gt; fence 且 fence == 0  | FIRST          | fence = req                        |
 * | req &gt; fence 且 fence != 0  | ADVANCE        | fence = req                        |
 * </pre>
 *
 * <p>这里不判「epoch 超前」：请求的 epoch 已在同一个事务里和锁住的玩家行核过（{@code SceneAdmissionAuthority}），不可能比它新。
 * 契约里的 {@code PLAYER_INBOX_FENCE_EPOCH_AHEAD} 与它的提示码编号留着，本服务不再回。
 *
 * <p>R = 玩家表 {@code player.owner_epoch} 列的当前值（login 夺权时 +1、跨节点交出时 +1，只增不减，见 game-player-store 的
 * {@code PlayerMapper}），判出 STALE 之后才读一次，只用来分类。owner_epoch、fence 都是 uint64，放在 long 里按无符号比较。线程安全（纯函数）。
 */
public final class FenceRules {

    /** STALE 的分类（只进日志与指标，不改变 STALE 本身的处置）。 */
    public enum StaleKind {
        /** 分类用的那次 R 读失败。 */
        UNCLASSIFIED("unclassified"),
        /** R &gt; req：请求来自已失去归属的旧 owner（僵尸 scene），正常收尾路径上的迟到请求。 */
        ZOMBIE("zombie"),
        /** R ≤ req &lt; fence：玩家表里的 owner_epoch 倒退了（库回档 / 人工改库），critical，不归零。 */
        FENCE_REGRESSED("fence_regressed");

        private final String label;

        StaleKind(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }

    private FenceRules() {
    }

    /** 围栏判定（见类注释的表）。 */
    public static PlayerInboxFenceVerdict decide(long req, long fence) {
        if (req == 0) {
            return PlayerInboxFenceVerdict.PLAYER_INBOX_FENCE_EPOCH_REQUIRED;
        }
        int vsFence = Long.compareUnsigned(req, fence);
        if (vsFence < 0) {
            return PlayerInboxFenceVerdict.PLAYER_INBOX_FENCE_STALE;
        }
        if (vsFence == 0) {
            return PlayerInboxFenceVerdict.PLAYER_INBOX_FENCE_MATCH;
        }
        return fence == 0 ? PlayerInboxFenceVerdict.PLAYER_INBOX_FENCE_FIRST : PlayerInboxFenceVerdict.PLAYER_INBOX_FENCE_ADVANCE;
    }

    /** 是否放行（MATCH / FIRST / ADVANCE）。 */
    public static boolean allows(PlayerInboxFenceVerdict verdict) {
        return verdict == PlayerInboxFenceVerdict.PLAYER_INBOX_FENCE_MATCH
                || verdict == PlayerInboxFenceVerdict.PLAYER_INBOX_FENCE_FIRST
                || verdict == PlayerInboxFenceVerdict.PLAYER_INBOX_FENCE_ADVANCE;
    }

    /** 放行结局是否要把 fence_epoch 写成 req（FIRST / ADVANCE）。 */
    public static boolean writes(PlayerInboxFenceVerdict verdict) {
        return verdict == PlayerInboxFenceVerdict.PLAYER_INBOX_FENCE_FIRST
                || verdict == PlayerInboxFenceVerdict.PLAYER_INBOX_FENCE_ADVANCE;
    }

    /** 围栏拒绝对应的 tip（STALE / EPOCH_REQUIRED；其余为 0）。 */
    public static int rejectTip(PlayerInboxFenceVerdict verdict) {
        return switch (verdict) {
            case PLAYER_INBOX_FENCE_STALE -> InboxTips.STALE_OWNER;
            case PLAYER_INBOX_FENCE_EPOCH_REQUIRED -> InboxTips.EPOCH_REQUIRED;
            default -> 0;
        };
    }

    /**
     * 按返回前再读一次的 R 给 STALE 分类：R ≤ req 记 fence_regressed（同 mmorpg {@code ClassifyStale}：R &lt; req 同样只可能是计数器倒退，
     * 归进 zombie 会把 critical 信号藏进正常收尾的计数里），否则 zombie。
     */
    public static StaleKind classifyStale(long req, long r) {
        return Long.compareUnsigned(r, req) <= 0 ? StaleKind.FENCE_REGRESSED : StaleKind.ZOMBIE;
    }

    /** 指标标签（no_stream / first / match / advance / stale / epoch_required）。 */
    public static String label(PlayerInboxFenceVerdict verdict) {
        if (verdict == null || verdict == PlayerInboxFenceVerdict.UNRECOGNIZED) {
            return "unknown";
        }
        return InboxLabels.suffix(verdict.name(), "PLAYER_INBOX_FENCE_");
    }
}
