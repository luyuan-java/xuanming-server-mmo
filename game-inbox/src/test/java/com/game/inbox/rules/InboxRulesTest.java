package com.game.inbox.rules;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.game.inbox.notify.NotifyResult;
import com.game.inbox.rules.InboxRules.VoidAction;
import com.game.proto.player_inbox.PlayerInboxAckResult;
import com.game.proto.player_inbox.PlayerInboxDecisionReport;
import com.game.proto.player_inbox.PlayerInboxDirective;
import com.game.proto.player_inbox.PlayerInboxFenceVerdict;
import com.game.proto.player_inbox.PlayerInboxItemState;
import com.game.proto.player_inbox.PlayerInboxOutcome;
import com.game.proto.player_inbox.player_inbox_item_row;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

/** 收件箱纯判定的设计表（围栏、seq、确认、作废、提醒退避）；取值与 mmorpg decide_test / fence_test / seq_test / notify_test 相同。 */
class InboxRulesTest {

    private static final long NOW = 1_800_000_000_000L;
    private static final int NONE = PlayerInboxDirective.PLAYER_INBOX_DIRECTIVE_NONE_VALUE;
    private static final int VOID = PlayerInboxDirective.PLAYER_INBOX_DIRECTIVE_VOID_VALUE;

    // ================================================================ 围栏

    @Test
    void 围栏判定表() {
        fence(0, 0, PlayerInboxFenceVerdict.PLAYER_INBOX_FENCE_EPOCH_REQUIRED);
        fence(0, 3, PlayerInboxFenceVerdict.PLAYER_INBOX_FENCE_EPOCH_REQUIRED);
        fence(4, 0, PlayerInboxFenceVerdict.PLAYER_INBOX_FENCE_FIRST);
        fence(7, 7, PlayerInboxFenceVerdict.PLAYER_INBOX_FENCE_MATCH);
        fence(9, 7, PlayerInboxFenceVerdict.PLAYER_INBOX_FENCE_ADVANCE);
        fence(-1, 7, PlayerInboxFenceVerdict.PLAYER_INBOX_FENCE_ADVANCE);
        fence(6, 7, PlayerInboxFenceVerdict.PLAYER_INBOX_FENCE_STALE);
        assertThat(FenceRules.classifyStale(5, 9)).isEqualTo(FenceRules.StaleKind.ZOMBIE);
        assertThat(FenceRules.classifyStale(5, 5)).as("归属纪元倒退").isEqualTo(FenceRules.StaleKind.FENCE_REGRESSED);
    }

    private static void fence(long req, long fence, PlayerInboxFenceVerdict want) {
        PlayerInboxFenceVerdict got = FenceRules.decide(req, fence);
        assertThat(got).as("req=%d fence=%d", req, fence).isEqualTo(want);
        boolean writes = want == PlayerInboxFenceVerdict.PLAYER_INBOX_FENCE_FIRST || want == PlayerInboxFenceVerdict.PLAYER_INBOX_FENCE_ADVANCE;
        assertThat(FenceRules.writes(got)).isEqualTo(writes);
        assertThat(FenceRules.allows(got)).isEqualTo(writes || want == PlayerInboxFenceVerdict.PLAYER_INBOX_FENCE_MATCH);
    }

    // ================================================================ seq

    @Test
    void seq取计数器与时间下界的较大者_时钟回拨仍递增_时钟坏了拒绝() {
        long floor = NOW << 12;
        assertThat(InboxRules.nextSeq(1, NOW)).isEqualTo(floor);
        assertThat(InboxRules.nextSeq(floor + 10, NOW)).isEqualTo(floor + 10);
        long next = 1;
        for (long clock : new long[] {NOW, NOW, NOW - 60_000, NOW + 1, NOW - 3_600_000}) {
            long seq = InboxRules.nextSeq(next, clock);
            assertThat(seq).isGreaterThanOrEqualTo(next);
            next = seq + 1;
        }
        for (long broken : new long[] {0, -1, InboxRules.MAX_SEQ_CLOCK_MS}) {
            assertThatThrownBy(() -> InboxRules.nextSeq(1, broken)).isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void 消费方水位领先时只抬不降_抬完的新号在水位之上() {
        assertThat(InboxRules.raiseNextSeq(100, 99)).isEqualTo(100);
        assertThat(InboxRules.raiseNextSeq(100, 100)).isEqualTo(101);
        long watermark = (NOW + 86_400_000) << 12;
        assertThat(InboxRules.nextSeq(InboxRules.raiseNextSeq(1, watermark), NOW)).isEqualTo(watermark + 1);
    }

    @Test
    void 只在新归属头一次拉取且存档水位之上分配过号时才核对存档有没有回退() {
        checksBehind(PlayerInboxFenceVerdict.PLAYER_INBOX_FENCE_MATCH, 100, 50, false);
        checksBehind(PlayerInboxFenceVerdict.PLAYER_INBOX_FENCE_FIRST, 100, 99, false);
        checksBehind(PlayerInboxFenceVerdict.PLAYER_INBOX_FENCE_FIRST, 100, 98, true);
        checksBehind(PlayerInboxFenceVerdict.PLAYER_INBOX_FENCE_ADVANCE, 100, 0, true);
        checksBehind(PlayerInboxFenceVerdict.PLAYER_INBOX_FENCE_ADVANCE, 1, 0, false);
    }

    private static void checksBehind(PlayerInboxFenceVerdict verdict, long nextSeq, long decidedThrough, boolean want) {
        assertThat(InboxRules.checksCursorBehind(verdict, nextSeq, decidedThrough)).as("%s next_seq=%d through=%d", verdict, nextSeq, decidedThrough)
                .isEqualTo(want);
    }

    // ================================================================ 确认与作废

    private static player_inbox_item_row row(PlayerInboxItemState state, int delivered, int directive) {
        return player_inbox_item_row.newBuilder().setSeq(10).setRequestId(777).setState(state.getNumber()).setDeliveryCount(delivered)
                .setDirective(directive).build();
    }

    private static PlayerInboxDecisionReport report(PlayerInboxOutcome outcome, int reason, long requestId) {
        return PlayerInboxDecisionReport.newBuilder().setSeq(10).setOutcome(outcome).setReason(reason).setRequestId(requestId).build();
    }

    @Test
    void 确认判定表() {
        var pending = PlayerInboxItemState.PLAYER_INBOX_ITEM_PENDING;
        var applied = PlayerInboxItemState.PLAYER_INBOX_ITEM_APPLIED;
        var voided = PlayerInboxItemState.PLAYER_INBOX_ITEM_VOIDED;
        var unknown = PlayerInboxItemState.PLAYER_INBOX_ITEM_SETTLED_UNKNOWN;
        var reportApplied = report(PlayerInboxOutcome.PLAYER_INBOX_OUTCOME_APPLIED, 0, 777);
        var skipped = report(PlayerInboxOutcome.PLAYER_INBOX_OUTCOME_SKIPPED, 1, 777);
        var reportUnknown = report(PlayerInboxOutcome.PLAYER_INBOX_OUTCOME_UNKNOWN, 0, 777);

        ack(null, reportApplied, PlayerInboxAckResult.PLAYER_INBOX_ACK_UNKNOWN_SEQ, false, PlayerInboxItemState.PLAYER_INBOX_ITEM_UNSPECIFIED);
        ack(row(pending, 1, NONE), report(PlayerInboxOutcome.PLAYER_INBOX_OUTCOME_APPLIED, 0, 778), PlayerInboxAckResult.PLAYER_INBOX_ACK_MISMATCH, false, pending);
        ack(row(pending, 0, NONE), reportApplied, PlayerInboxAckResult.PLAYER_INBOX_ACK_NOT_DELIVERED, false, pending);
        ack(row(pending, 1, NONE), skipped, PlayerInboxAckResult.PLAYER_INBOX_ACK_SKIP_NOT_REQUESTED, false, pending);
        ack(row(pending, 1, NONE), reportApplied, PlayerInboxAckResult.PLAYER_INBOX_ACK_FINALIZED, true, applied);
        ack(row(pending, 2, NONE), report(PlayerInboxOutcome.PLAYER_INBOX_OUTCOME_REJECTED, 29003, 777), PlayerInboxAckResult.PLAYER_INBOX_ACK_FINALIZED, true,
                PlayerInboxItemState.PLAYER_INBOX_ITEM_REJECTED);
        ack(row(pending, 1, VOID), skipped, PlayerInboxAckResult.PLAYER_INBOX_ACK_FINALIZED, true, voided);
        ack(row(pending, 1, VOID), reportApplied, PlayerInboxAckResult.PLAYER_INBOX_ACK_FINALIZED, true, applied);
        ack(row(pending, 3, NONE), reportUnknown, PlayerInboxAckResult.PLAYER_INBOX_ACK_FINALIZED, true, unknown);
        ack(row(applied, 1, NONE), reportApplied, PlayerInboxAckResult.PLAYER_INBOX_ACK_ALREADY_SAME, false, applied);
        ack(row(applied, 1, NONE), report(PlayerInboxOutcome.PLAYER_INBOX_OUTCOME_REJECTED, 5, 777), PlayerInboxAckResult.PLAYER_INBOX_ACK_CONFLICT, false, applied);
        ack(row(voided, 1, VOID), reportApplied, PlayerInboxAckResult.PLAYER_INBOX_ACK_CONFLICT, false, voided);
        ack(row(unknown, 1, NONE), reportUnknown, PlayerInboxAckResult.PLAYER_INBOX_ACK_ALREADY_SAME, false, unknown);
    }

    private static void ack(player_inbox_item_row row, PlayerInboxDecisionReport report, PlayerInboxAckResult result, boolean finalizes,
                            PlayerInboxItemState state) {
        assertThat(InboxRules.decideAck(row, report)).isEqualTo(new InboxRules.AckDecision(result, finalizes, state));
    }

    @Test
    void 终态拒收再报时原因码不同是冲突() {
        var rejected = row(PlayerInboxItemState.PLAYER_INBOX_ITEM_REJECTED, 1, NONE).toBuilder().setOutcomeReason(29003).build();
        assertThat(InboxRules.decideAck(rejected, report(PlayerInboxOutcome.PLAYER_INBOX_OUTCOME_REJECTED, 29003, 777)).result())
                .isEqualTo(PlayerInboxAckResult.PLAYER_INBOX_ACK_ALREADY_SAME);
        assertThat(InboxRules.decideAck(rejected, report(PlayerInboxOutcome.PLAYER_INBOX_OUTCOME_REJECTED, 29004, 777)).result())
                .isEqualTo(PlayerInboxAckResult.PLAYER_INBOX_ACK_CONFLICT);
    }

    @Test
    void 确认列表必须一到三十二条_严格升序_结局已知() {
        assertThat(InboxRules.validAckReports(reports(1, 2, 10))).isTrue();
        assertThat(InboxRules.validAckReports(List.of())).isFalse();
        assertThat(InboxRules.validAckReports(reports(0))).isFalse();
        assertThat(InboxRules.validAckReports(reports(3, 3))).isFalse();
        assertThat(InboxRules.validAckReports(reports(IntStream.rangeClosed(1, 32).toArray()))).isTrue();
        assertThat(InboxRules.validAckReports(reports(IntStream.rangeClosed(1, 33).toArray()))).isFalse();
        assertThat(InboxRules.validAckReports(List.of(PlayerInboxDecisionReport.newBuilder().setSeq(1).build()))).isFalse();
    }

    private static List<PlayerInboxDecisionReport> reports(int... seqs) {
        return IntStream.of(seqs).mapToObj(seq -> PlayerInboxDecisionReport.newBuilder().setSeq(seq)
                .setOutcome(PlayerInboxOutcome.PLAYER_INBOX_OUTCOME_APPLIED).build()).toList();
    }

    @Test
    void 没投递过的直接作废_投递过的只挂指令() {
        assertThat(InboxRules.decideVoid(null)).isEqualTo(VoidAction.NOT_FOUND);
        assertThat(InboxRules.decideVoid(row(PlayerInboxItemState.PLAYER_INBOX_ITEM_APPLIED, 1, NONE))).isEqualTo(VoidAction.TERMINAL);
        assertThat(InboxRules.decideVoid(row(PlayerInboxItemState.PLAYER_INBOX_ITEM_PENDING, 0, NONE))).isEqualTo(VoidAction.DIRECT);
        assertThat(InboxRules.decideVoid(row(PlayerInboxItemState.PLAYER_INBOX_ITEM_PENDING, 2, NONE))).isEqualTo(VoidAction.DIRECTIVE);
        assertThat(InboxRules.decideVoid(row(PlayerInboxItemState.PLAYER_INBOX_ITEM_PENDING, 2, VOID))).isEqualTo(VoidAction.ALREADY_REQUESTED);
    }

    // ================================================================ 签发窗口与提醒退避

    @Test
    void 签发窗口是过去七天到未来五分钟() {
        long week = InboxRules.ISSUED_AT_MAX_PAST.toMillis();
        long ahead = InboxRules.ISSUED_AT_MAX_FUTURE.toMillis();
        assertThat(InboxRules.issuedWithinWindow(NOW - week, NOW)).isTrue();
        assertThat(InboxRules.issuedWithinWindow(NOW - week - 1, NOW)).isFalse();
        assertThat(InboxRules.issuedWithinWindow(NOW + ahead, NOW)).isTrue();
        assertThat(InboxRules.issuedWithinWindow(NOW + ahead + 1, NOW)).isFalse();
    }

    @Test
    void 提醒退避从三十秒起按已悬时长翻倍_封顶三十分钟_找不到节点满一小时才放弃() {
        assertThat(NotifyResult.retryDueMs(NOW, 0)).isEqualTo(NOW + 30_000);
        assertThat(NotifyResult.retryDueMs(NOW, NOW - 90_000)).isEqualTo(NOW + 90_000);
        assertThat(NotifyResult.retryDueMs(NOW, NOW - 86_400_000)).isEqualTo(NOW + 1_800_000);
        assertThat(NotifyResult.givesUp(NotifyResult.NODE_MISSING, NOW, NOW - 3_599_999)).isFalse();
        assertThat(NotifyResult.givesUp(NotifyResult.NODE_MISSING, NOW, NOW - 3_600_000)).isTrue();
        assertThat(NotifyResult.givesUp(NotifyResult.ERROR, NOW, NOW - 86_400_000)).isFalse();
    }
}
