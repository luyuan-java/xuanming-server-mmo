package com.game.friend;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.game.common.GameNamespace;
import com.game.common.deadline.Deadline;
import com.game.discovery.RedisKeys;
import com.game.discovery.presence.PlayerPushes;
import com.game.friend.metrics.FriendMetrics;
import com.game.friend.quota.FriendRequestQuota;
import com.game.friend.service.FriendService;
import com.game.friend.store.FriendStore;
import com.game.friend.store.FriendStoreException;
import com.game.proto.friend.BatchCheckSocialRelationsRequest;
import com.game.proto.friend.BatchCheckSocialRelationsResponse;
import com.game.table.CommonErrorTip;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/** {@link FriendInternalServiceProvider} 的卸载、过载保护与失败口径。 */
final class FriendInternalServiceProviderTest {

    private static final Executor FULL = task -> {
        throw new RejectedExecutionException("full");
    };

    private final FriendStore store = mock(FriendStore.class);

    private FriendInternalServiceProvider provider(Executor executor) {
        FriendMetrics metrics = new FriendMetrics(new SimpleMeterRegistry());
        RedisKeys keys = new RedisKeys(GameNamespace.of("game"));
        FriendRequestQuota quota = new FriendRequestQuota(
                (key, timeout) -> CompletableFuture.completedFuture(1L), keys, 100, metrics);
        FriendService service = new FriendService(
                store, quota,
                (ids, d) -> Map.of(),
                ids -> CompletableFuture.completedFuture(
                        new com.game.discovery.presence.PlayerPresenceDirectory.StrictLookup(Map.of(), ids.size(), 0)),
                (ids, domains) -> { },
                (to, msg) -> CompletableFuture.completedFuture(PlayerPushes.Outcome.SENT),
                metrics, 200, Duration.ofSeconds(1), () -> 123_456L, 235);
        return new FriendInternalServiceProvider(service, executor, 3500L);
    }

    @Test
    void 卸载到工作池执行批量关系校验并在池满时返回1003不抛未捕异常() {
        when(store.batchCheckSocialRelations(eq(List.of(101L, 102L)), eq(List.of(201L, 202L)), eq(5L), any()))
                .thenReturn(new FriendStore.SocialRelationSummary(true, false));
        AtomicInteger executed = new AtomicInteger();
        BatchCheckSocialRelationsRequest req = BatchCheckSocialRelationsRequest.newBuilder()
                .addSideAPlayerIds(101L).addSideAPlayerIds(102L)
                .addSideBPlayerIds(201L).addSideBPlayerIds(202L)
                .setMinFriendDurationMs(5)
                .build();
        BatchCheckSocialRelationsResponse resp = provider(task -> {
            executed.incrementAndGet();
            task.run();
        }).batchCheckSocialRelations(req).join();
        assertThat(executed.get()).isEqualTo(1);
        assertThat(resp.getErrorMessage().getId()).isZero();
        assertThat(resp.getHasAnyBlock()).isTrue();
        assertThat(resp.getAllAreFriends()).isFalse();

        // 队列打满时应回 in-band 1003（SERVICE_UNAVAILABLE）
        BatchCheckSocialRelationsResponse overloaded = provider(FULL).batchCheckSocialRelations(req).join();
        assertThat(overloaded.getErrorMessage().getId())
                .isEqualTo(CommonErrorTip.common_error.kServiceUnavailable_VALUE);
    }

    /** 回 false 的意思是「有进展、接着调」，所以清不下去只能以异常完成。 */
    @Test
    void 删角清理_还有剩回false_清完回true_失败与池满以异常完成_一批不超过调用方的等待() {
        when(store.purgeRemovedRole(eq(7L), any())).thenReturn(false, true).thenThrow(new FriendStoreException("mysql down"));
        FriendInternalServiceProvider provider = provider(Runnable::run);
        assertThat(provider.purgeRemovedRole(7).join()).isFalse();
        assertThat(provider.purgeRemovedRole(7).join()).isTrue();
        assertThat(provider.purgeRemovedRole(7)).isCompletedExceptionally();
        assertThat(provider(FULL).purgeRemovedRole(7)).isCompletedExceptionally();

        when(store.purgeRemovedRole(eq(8L), any())).thenReturn(true);
        provider.purgeRemovedRole(8).join();
        ArgumentCaptor<Deadline> deadline = ArgumentCaptor.forClass(Deadline.class);
        verify(store).purgeRemovedRole(eq(8L), deadline.capture());
        assertThat(deadline.getValue().remainingMillis()).isLessThanOrEqualTo(2_500);
    }
}
