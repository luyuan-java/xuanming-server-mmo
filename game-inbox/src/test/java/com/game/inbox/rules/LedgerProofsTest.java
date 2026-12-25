package com.game.inbox.rules;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.inbox.rules.LedgerProofs.LedgerGap;
import com.game.player.store.state.InboxDecisionState;
import com.game.player.store.state.InboxDomainCursorState;
import com.game.player.store.state.InboxLedgerState;
import com.game.proto.player_inbox.PlayerInboxFinalizer;
import com.game.proto.player_inbox.PlayerInboxForceVoidVerdict;
import com.game.proto.player_inbox.PlayerInboxItemState;
import com.game.proto.player_inbox.PlayerInboxOutcome;
import com.game.proto.player_inbox.player_inbox_item_row;
import org.junit.jupiter.api.Test;

/** 强制作废的「从未执行」证明与对账空洞谓词；取值与 mmorpg force_void_test / reconcile_test 相同。 */
class LedgerProofsTest {

    private static final long SEQ = 20;
    private static final long REQUEST = 2;
    private static final int APPLIED = PlayerInboxOutcome.PLAYER_INBOX_OUTCOME_APPLIED_VALUE;

    private static final player_inbox_item_row ROW = player_inbox_item_row.newBuilder().setPlayerId(1).setDomain(1).setSeq(SEQ).setRequestId(REQUEST)
            .setMsgType(1).setState(PlayerInboxItemState.PLAYER_INBOX_ITEM_PENDING_VALUE).setDeliveryCount(1).build();

    private static InboxDecisionState decision(long seq, long requestId) {
        return InboxDecisionState.newBuilder().setSeq(seq).setRequestId(requestId).setOutcome(APPLIED).setMsgType(1).build();
    }

    private static InboxDomainCursorState cursor(int domain, long through, InboxDecisionState... recent) {
        return InboxDomainCursorState.newBuilder().setDomain(domain).setDecidedThroughSeq(through).addAllRecent(java.util.List.of(recent)).build();
    }

    private static PlayerInboxForceVoidVerdict verdict(player_inbox_item_row row, InboxDomainCursorState... cursors) {
        return LedgerProofs.proveNeverExecuted(row, InboxLedgerState.newBuilder().addAllCursors(java.util.List.of(cursors)).build()).verdict();
    }

    @Test
    void 只有环里同号记着另一个请求才证明从未执行() {
        assertThat(verdict(ROW, cursor(1, 30, decision(10, 1), decision(SEQ, 999)))).isEqualTo(PlayerInboxForceVoidVerdict.PLAYER_INBOX_FORCE_VOID_PROVEN);
        assertThat(verdict(ROW, cursor(2, 30, decision(SEQ, REQUEST)), cursor(1, 30, decision(SEQ, 999)))).as("别的域不参与")
                .isEqualTo(PlayerInboxForceVoidVerdict.PLAYER_INBOX_FORCE_VOID_PROVEN);

        assertThat(verdict(ROW.toBuilder().setDeliveryCount(0).build(), cursor(1, 30, decision(SEQ, 999))))
                .isEqualTo(PlayerInboxForceVoidVerdict.PLAYER_INBOX_FORCE_VOID_NOT_DELIVERED);
        assertThat(LedgerProofs.proveNeverExecuted(ROW, null).verdict()).isEqualTo(PlayerInboxForceVoidVerdict.PLAYER_INBOX_FORCE_VOID_LEDGER_ABSENT);
        assertThat(verdict(ROW, cursor(1, 30, decision(SEQ, 999)), cursor(1, 30))).isEqualTo(PlayerInboxForceVoidVerdict.PLAYER_INBOX_FORCE_VOID_LEDGER_INVALID);
        assertThat(verdict(ROW, cursor(1, 30, decision(SEQ, 0)))).as("请求号 0 不能当成另一个请求")
                .isEqualTo(PlayerInboxForceVoidVerdict.PLAYER_INBOX_FORCE_VOID_LEDGER_INVALID);
        assertThat(verdict(ROW, cursor(2, 30))).isEqualTo(PlayerInboxForceVoidVerdict.PLAYER_INBOX_FORCE_VOID_NOT_DECIDED);
        assertThat(verdict(ROW, cursor(1, SEQ - 1, decision(10, 1)))).isEqualTo(PlayerInboxForceVoidVerdict.PLAYER_INBOX_FORCE_VOID_NOT_DECIDED);
        assertThat(verdict(ROW, cursor(1, 30, decision(SEQ, REQUEST)))).isEqualTo(PlayerInboxForceVoidVerdict.PLAYER_INBOX_FORCE_VOID_REQUEST_IN_LEDGER);
        assertThat(verdict(ROW, cursor(1, 30, decision(10, REQUEST), decision(SEQ, 999)))).as("同一处置以别的号执行过")
                .isEqualTo(PlayerInboxForceVoidVerdict.PLAYER_INBOX_FORCE_VOID_REQUEST_IN_LEDGER);
        assertThat(verdict(ROW, cursor(1, 30, decision(25, 5)))).isEqualTo(PlayerInboxForceVoidVerdict.PLAYER_INBOX_FORCE_VOID_SEQ_NOT_IN_RING);
    }

    private static final player_inbox_item_row APPLIED_ROW = ROW.toBuilder().setState(PlayerInboxItemState.PLAYER_INBOX_ITEM_APPLIED_VALUE)
            .setFinalizedBy(PlayerInboxFinalizer.PLAYER_INBOX_FINALIZER_CONSUMER_VALUE).build();

    @Test
    void 对账空洞谓词() {
        assertThat(LedgerProofs.finalizedGap(APPLIED_ROW, cursor(1, 30, decision(SEQ, REQUEST)))).isEqualTo(LedgerGap.NONE);
        assertThat(LedgerProofs.finalizedGap(APPLIED_ROW, null)).isEqualTo(LedgerGap.BEYOND_WATERMARK);
        assertThat(LedgerProofs.finalizedGap(APPLIED_ROW, cursor(1, 30, decision(25, 5)))).isEqualTo(LedgerGap.MISSING_IN_RING);
        assertThat(LedgerProofs.finalizedGap(APPLIED_ROW, cursor(1, 30, decision(SEQ, 999)))).isEqualTo(LedgerGap.RING_MISMATCH);

        InboxDomainCursorState.Builder full = InboxDomainCursorState.newBuilder().setDomain(1).setDecidedThroughSeq(100);
        for (long seq = 60; seq < 92; seq++) {
            full.addRecent(decision(seq, seq + 1000));
        }
        assertThat(LedgerProofs.finalizedGap(APPLIED_ROW, full.build())).as("已挤出满环，无从核对").isEqualTo(LedgerGap.NONE);
        var byAdmin = ROW.toBuilder().setState(PlayerInboxItemState.PLAYER_INBOX_ITEM_VOIDED_VALUE)
                .setFinalizedBy(PlayerInboxFinalizer.PLAYER_INBOX_FINALIZER_ADMIN_VALUE).build();
        assertThat(LedgerProofs.finalizedGap(byAdmin, null)).as("管理员终结的不比").isEqualTo(LedgerGap.NONE);
    }
}
