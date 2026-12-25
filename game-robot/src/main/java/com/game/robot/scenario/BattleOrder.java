package com.game.robot.scenario;

import com.game.proto.BattleStateS2C;
import com.game.proto.SetAutoBattleResponse;
import com.game.proto.TurnResultS2C;
import com.game.robot.client.BattleFrame;
import java.util.ArrayList;
import java.util.List;

/**
 * 直连上帧序列的判读（battle-node-spec §5.8 O3–O8、R1–R3），纯函数：输入按到达顺序的记录（含关闭标记），返回问题描述，没问题返回 null。
 * 场景只负责收帧，判据集中在这里便于单测。
 */
final class BattleOrder {

    /** 「回合结束」阶段（§4.4.1，{@code BattleConstants.ROUND_END_MS}；{@code MatchUpstreamTest} 对着源码钉住）：全员自动时打完停这么久就续打。 */
    static final long ROUND_END_MS = 3000;
    /** 收集指令阶段的上限；开自动不缩短它，只是指令齐了不必等满。 */
    static final long COLLECT_WINDOW_MS = SpectateSteps.ROUND_TIMEOUT_MS;
    /** 一条 139 可以比上一条写明的开打时刻早到 / 晚到多少（网络与调度抖动）。 */
    static final long EARLY_SLACK_MS = 500;
    static final long LATE_SLACK_MS = 1500;
    /** 终局包之后 FIN 的上限（§13.8 第 9 步：1.5 s 内被服务端 FIN；服务端 1 s 强关兜底）。 */
    static final long FIN_AFTER_END_MAX_MS = 1500;

    static final String FIN = "closed:" + BattleFrame.FIN;

    private BattleOrder() {
    }

    /**
     * 参战者发 162 开挂机之后、直到连接关闭的尾部（{@code tail} 从 162 发出前的序号起）：
     * <ul>
     *   <li>依次是 162 的应答、至少一条 139、150、FIN（不是 RST）：回合一律由计时器开打，应答总先于它促成的 139（O3 / O4）；</li>
     *   <li>应答里收集阶段仍是 {@link #COLLECT_WINDOW_MS}（开自动不改本回合的时刻）；</li>
     *   <li>每条 139 在上一条写明的收集阶段开始时到（演完再停 {@link #ROUND_END_MS}），分出胜负的那一条不带任何时刻；</li>
     *   <li>150 到 FIN 不超过 {@value #FIN_AFTER_END_MAX_MS} ms。</li>
     * </ul>
     * 间隔只拿服务端自己给的时刻相减，不比较两边的时钟。
     */
    static String autoTailProblem(List<BattleFrame> tail, int turnResult, int battleEnd, int setAuto) {
        List<String> labels = BattleSupport.labels(tail);
        String turn = "push:" + turnResult;
        String end = "push:" + battleEnd;
        int endAt = labels.size() - 2;
        if (endAt < 2 || !labels.get(0).equals("reply:" + setAuto) || !labels.subList(1, endAt).stream().allMatch(turn::equals)
                || !labels.subList(endAt, labels.size()).equals(List.of(end, FIN))) {
            return "应依次是 162 的应答、至少一条 139、150、FIN（不是 RST / 超时），实际 " + labels;
        }
        long finGap = BattleSupport.millisBetween(tail.get(endAt), tail.get(endAt + 1));
        if (finGap > FIN_AFTER_END_MAX_MS) {
            return "150 之后 " + finGap + " ms 才 FIN（应 ≤ " + FIN_AFTER_END_MAX_MS + " ms）";
        }
        SetAutoBattleResponse promised = tail.get(0).parseOrNull(SetAutoBattleResponse.parser());
        if (promised == null || promised.getActionDeadlineMs() - promised.getActionWindowStartMs() != COLLECT_WINDOW_MS) {
            return "162 的应答应带本回合的收集窗口、长 " + COLLECT_WINDOW_MS + " ms，实际 " + promised;
        }
        long expectedGap = 0;
        for (int i = 1; i < endAt; i++) {
            TurnResultS2C result = tail.get(i).parseOrNull(TurnResultS2C.parser());
            if (result == null) {
                return "139 的消息体解析失败";
            }
            // 第一条 139 要等多久算不出来：应答里没有发出时刻
            long gap = BattleSupport.millisBetween(tail.get(i - 1), tail.get(i));
            if (i > 1 && (gap < expectedGap - EARLY_SLACK_MS || gap > expectedGap + LATE_SLACK_MS)) {
                return "全自动时下一条 139 应约 " + expectedGap + " ms 后到（演完再停 " + ROUND_END_MS + " ms），实际 " + gap + " ms";
            }
            BattleStateS2C state = result.getState();
            String times = i + 1 < endAt ? roundTimesProblem(state) : finalTimesProblem(state);
            if (times != null) {
                return times;
            }
            expectedGap = state.getActionWindowStartMs() - state.getServerTimeMs();
        }
        return null;
    }

    /** 没分胜负的 139 / 158 里的时刻（§4.4.1）：发出 → 演完（至少一次出手）→ 停 {@link #ROUND_END_MS} → 收集 {@link #COLLECT_WINDOW_MS}。 */
    static String roundTimesProblem(BattleStateS2C state) {
        long fight = state.getRoundEndStartMs() - state.getServerTimeMs();
        long roundEnd = state.getActionWindowStartMs() - state.getRoundEndStartMs();
        long collect = state.getActionDeadlineMs() - state.getActionWindowStartMs();
        return state.getServerTimeMs() > 0 && fight > 0 && roundEnd == ROUND_END_MS && collect == COLLECT_WINDOW_MS ? null
                : "回合的三段应是「战斗 > 0、回合结束 " + ROUND_END_MS + " ms、收集 " + COLLECT_WINDOW_MS + " ms」，实际 " + fight + " / " + roundEnd
                        + " / " + collect + " ms";
    }

    private static String finalTimesProblem(BattleStateS2C state) {
        return (state.getServerTimeMs() | state.getRoundEndStartMs() | state.getActionWindowStartMs() | state.getActionDeadlineMs()) == 0 ? null
                : "分出胜负的那条 139 不应带任何时刻，实际 server=" + state.getServerTimeMs() + " round_end=" + state.getRoundEndStartMs()
                        + " window=" + state.getActionWindowStartMs() + " deadline=" + state.getActionDeadlineMs();
    }

    /** 观众的尾部：每回合一条 158（与参战者的 139 同样多），然后 166，然后 FIN。 */
    static String spectatorTailProblem(List<BattleFrame> tail, long turns, int spectateTurn, int spectateEnd) {
        List<String> expected = new ArrayList<>();
        for (long i = 0; i < turns; i++) {
            expected.add("push:" + spectateTurn);
        }
        expected.add("push:" + spectateEnd);
        expected.add(FIN);
        List<String> labels = BattleSupport.labels(tail);
        return labels.equals(expected) ? null : "观众应依次收到 " + expected + "，实际 " + labels;
    }

    /** 尾部恰好是给定的标签序列（终局 / 清退 / 165 等短序列）。 */
    static String exactly(List<BattleFrame> tail, List<String> expected) {
        List<String> labels = BattleSupport.labels(tail);
        return labels.equals(expected) ? null : "应依次收到 " + expected + "，实际 " + labels;
    }

    /** 某号推送的条数。 */
    static long count(List<BattleFrame> frames, String label) {
        return frames.stream().filter(f -> f.label().equals(label)).count();
    }
}
