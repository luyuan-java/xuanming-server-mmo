package com.game.scene.appearance;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.proto.TipInfoMessage;
import com.game.proto.friend.BatchCheckSocialRelationsRequest;
import com.game.proto.friend.BatchCheckSocialRelationsResponse;
import com.game.proto.player_inbox.CosmeticGiftCreditInboxRequest;
import com.game.proto.player_inbox.CosmeticGiftCreditInboxResponse;
import com.game.proto.player_inbox.CosmeticGiftCreditPayload;
import com.game.scene.appearance.CosmeticGiftRemote.Delivery;
import com.game.scene.appearance.CosmeticGiftRemote.SocialVerdict;
import com.game.scene.testing.CapturedLogs;
import com.game.table.PlayerInboxErrorTip.player_inbox_error;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** 两个远端的回包怎么翻成赠礼的结局：退真实灵石只认核过签名的两种拒收。 */
class DubboCosmeticGiftRemoteTest {

    private static final long SENDER = 1001L;
    private static final long TARGET = 1002L;
    private static final CosmeticGiftCreditPayload CREDIT = CosmeticGiftCreditPayload.newBuilder()
            .setGiftId(7001L).setSenderPlayerId(SENDER).setPaidDiamond(80L).build();

    @Test
    void 好友核对按七天问_没问到与不是好友分得开() {
        AtomicReference<BatchCheckSocialRelationsRequest> asked = new AtomicReference<>();
        BatchCheckSocialRelationsResponse friends = BatchCheckSocialRelationsResponse.newBuilder().setAllAreFriends(true).build();
        assertThat(remote(CompletableFuture.completedFuture(friends), asked).checkSocial(SENDER, TARGET))
                .isCompletedWithValue(new SocialVerdict(true, false, true));
        assertThat(asked.get()).isEqualTo(BatchCheckSocialRelationsRequest.newBuilder()
                .addSideAPlayerIds(SENDER).addSideBPlayerIds(TARGET).setMinFriendDurationMs(7L * 86_400_000L).build());

        assertThat(remote(CompletableFuture.completedFuture(friends.toBuilder().setHasAnyBlock(true).build()), asked).checkSocial(SENDER, TARGET))
                .isCompletedWithValue(new SocialVerdict(true, true, true));
        BatchCheckSocialRelationsResponse refused = friends.toBuilder().setErrorMessage(TipInfoMessage.newBuilder().setId(1003)).build();
        assertThat(remote(CompletableFuture.completedFuture(refused), asked).checkSocial(SENDER, TARGET))
                .isCompletedWithValue(SocialVerdict.UNAVAILABLE);
        assertThat(remote(CompletableFuture.failedFuture(new TimeoutException()), asked).checkSocial(SENDER, TARGET))
                .isCompletedWithValue(SocialVerdict.UNAVAILABLE);
        assertThat(new DubboCosmeticGiftRemote(null, request -> null).checkSocial(SENDER, TARGET))
                .as("没配好友服务地址：送不出去，也不会当成好友").isCompletedWithValue(SocialVerdict.UNAVAILABLE);
    }

    @Test
    void 投递原样带上签发时刻与载荷() {
        AtomicReference<CosmeticGiftCreditInboxRequest> sent = new AtomicReference<>();
        DubboCosmeticGiftRemote remote = new DubboCosmeticGiftRemote(null, request -> {
            sent.set(request);
            return CompletableFuture.completedFuture(CosmeticGiftCreditInboxResponse.getDefaultInstance());
        });
        assertThat(remote.deliverCredit(TARGET, CREDIT, 1_800_000_000_000L)).isCompletedWithValue(Delivery.ACCEPTED);
        assertThat(sent.get()).isEqualTo(CosmeticGiftCreditInboxRequest.newBuilder().setRecipientPlayerId(TARGET)
                .setIssuedAtMs(1_800_000_000_000L).setCreditPayload(CREDIT.toByteString()).build());
    }

    @ParameterizedTest
    @EnumSource(value = player_inbox_error.class, mode = EnumSource.Mode.EXCLUDE, names = "UNRECOGNIZED")
    void 收件箱的每个提示码_只有角色已注销与签发过期算拒收(player_inbox_error tip) {
        CosmeticGiftCreditInboxResponse reply = CosmeticGiftCreditInboxResponse.newBuilder()
                .setErrorMessage(TipInfoMessage.newBuilder().setId(tip.getNumber())).build();
        Delivery expected = switch (tip.getNumber()) {
            case 0 -> Delivery.ACCEPTED;
            case player_inbox_error.kPlayerInboxRoleRemoved_VALUE -> Delivery.REJECTED_TARGET_GONE;
            case player_inbox_error.kPlayerInboxIssuedOutOfWindow_VALUE -> Delivery.REJECTED_ISSUE_EXPIRED;
            default -> Delivery.UNKNOWN;
        };
        assertThat(DubboCosmeticGiftRemote.outcomeOf(TARGET, CREDIT.getGiftId(), reply, null)).isEqualTo(expected);
    }

    @Test
    void 没有回包按结局未知_回执核不过还要报警() {
        assertThat(DubboCosmeticGiftRemote.outcomeOf(TARGET, 7001L, null, null)).isEqualTo(Delivery.UNKNOWN);
        assertThat(DubboCosmeticGiftRemote.outcomeOf(TARGET, 7001L, null, new TimeoutException())).isEqualTo(Delivery.UNKNOWN);
        try (CapturedLogs logs = new CapturedLogs(DubboCosmeticGiftRemote.class)) {
            assertThat(DubboCosmeticGiftRemote.outcomeOf(TARGET, 7001L, null,
                    new CompletionException(new SecurityException("receipt_not_verified")))).isEqualTo(Delivery.UNKNOWN);
            assertThat(logs.count("metric=cosmetic_gift_credit_reply_alarm reason=receipt_not_verified")).isOne();
        }
    }

    private static DubboCosmeticGiftRemote remote(CompletableFuture<BatchCheckSocialRelationsResponse> reply,
                                                  AtomicReference<BatchCheckSocialRelationsRequest> asked) {
        return new DubboCosmeticGiftRemote(request -> {
            asked.set(request);
            return reply;
        }, request -> CompletableFuture.failedFuture(new AssertionError("inbox must not be called")));
    }
}
