package com.game.inbox.rpc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.game.api.inbox.InboxCallContract;
import com.game.common.deadline.Deadline;
import com.game.discovery.serviceauth.ServiceCallSignatures;
import com.game.inbox.InboxProperties;
import com.game.inbox.store.InboxRolePurge;
import com.game.inbox.store.InboxStore;
import com.game.proto.player_inbox.BattleSettlementInboxRequest;
import com.game.proto.player_inbox.CosmeticGiftCreditInboxRequest;
import com.game.proto.player_inbox.CosmeticGiftCreditInboxResponse;
import com.game.proto.rolefence.PurgeRemovedRoleRequest;
import com.game.proto.rolefence.RoleFenceState;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** 收件箱提供方：签名入箱的回执可核、没签名的不碰库；删角清理做不下去一律异常完成，不能冒充「还有剩」。 */
class PlayerInboxProviderTest {

    private static final String SECRET = "scene-inbox-test-only-at-least-32-characters";
    private static final Duration WAIT = Duration.ofSeconds(5);

    private final InboxStore store = mock(InboxStore.class);
    private final InboxRolePurge purge = mock(InboxRolePurge.class);
    private final PlayerInboxProvider provider = new PlayerInboxProvider(store, purge, new InboxProperties(List.of(), Duration.ofSeconds(3), 1, 1,
            Duration.ofSeconds(30), Duration.ofSeconds(60), Duration.ofDays(14), Duration.ofSeconds(30)),
            null, SECRET);

    @AfterEach
    void close() {
        provider.close();
    }

    private CompletableFuture<Boolean> purge(long player) {
        return provider.purgeRemovedRole(PurgeRemovedRoleRequest.newBuilder().setState(RoleFenceState.newBuilder().setPlayerId(player)).build())
                .thenApply(response -> response.getRetry());
    }

    @Test
    void 清理提交了还有剩才回retry_清不下去异常完成_预算短于调用方超时() throws Exception {
        when(purge.purge(any(), eq(5L))).thenReturn(true, false).thenThrow(new SQLException("down"));
        assertThat(purge(5)).succeedsWithin(WAIT).isEqualTo(true);
        assertThat(purge(5)).succeedsWithin(WAIT).isEqualTo(false);
        assertThat(purge(5)).failsWithin(WAIT).withThrowableOfType(ExecutionException.class).withCauseInstanceOf(SQLException.class);
        assertThat(purge(0)).failsWithin(WAIT).withThrowableOfType(ExecutionException.class).withCauseInstanceOf(IllegalArgumentException.class);
        verify(purge, times(3)).purge(argThat((Deadline budget) -> budget.remainingMillis() <= 2_500), eq(5L));
    }

    @Test
    void 工作池满时清理异常完成() throws Exception {
        var release = new CountDownLatch(1);
        var started = new CountDownLatch(1);
        when(purge.purge(any(), eq(5L))).thenAnswer(call -> {
            started.countDown();
            release.await(5, TimeUnit.SECONDS);
            return false;
        });
        var running = purge(5);
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        var queued = purge(5);
        assertThat(purge(5)).failsWithin(WAIT).withThrowableOfType(ExecutionException.class).withCauseInstanceOf(RejectedExecutionException.class);
        release.countDown();
        assertThat(running).succeedsWithin(WAIT).isEqualTo(false);
        assertThat(queued).succeedsWithin(WAIT).isEqualTo(false);
    }

    @Test
    void 赠礼入箱的回执带请求摘要与签名_没签名或密钥没配置不碰库() throws Exception {
        String method = InboxCallContract.ENQUEUE_COSMETIC_GIFT_CREDIT;
        var request = ServiceCallSignatures.sign(method, CosmeticGiftCreditInboxRequest.newBuilder().setRecipientPlayerId(1).setIssuedAtMs(2).build(),
                InboxCallContract.CALLER, SECRET, System.currentTimeMillis());
        assertThat(provider.enqueueCosmeticGiftCredit(request.toBuilder().clearAuth().build())).failsWithin(WAIT)
                .withThrowableOfType(ExecutionException.class).withCauseInstanceOf(SecurityException.class);
        assertThat(provider.enqueueCosmeticGiftCredit(request.toBuilder().setRecipientPlayerId(3).build())).as("签名后改了收件人").failsWithin(WAIT)
                .withThrowableOfType(ExecutionException.class).withCauseInstanceOf(SecurityException.class);
        assertThat(provider.enqueueBattleSettlement(BattleSettlementInboxRequest.getDefaultInstance())).as("Match 密钥没配置").failsWithin(WAIT)
                .withThrowableOfType(ExecutionException.class).withCauseInstanceOf(SecurityException.class);
        verifyNoInteractions(store);

        when(store.enqueueCosmeticGiftCredit(any(), eq(request))).thenReturn(CosmeticGiftCreditInboxResponse.newBuilder().setGiftId(701).build());
        var reply = provider.enqueueCosmeticGiftCredit(request).get(5, TimeUnit.SECONDS);
        assertThat(reply.getGiftId()).isEqualTo(701);
        assertThat(reply.getRequestDigest()).isEqualTo(ServiceCallSignatures.digest(request));
        assertThat(new ServiceCallSignatures(Map.of(InboxCallContract.REPLIER, SECRET), System::currentTimeMillis).verify(method + "/reply", reply))
                .isEqualTo(InboxCallContract.REPLIER);
    }
}
