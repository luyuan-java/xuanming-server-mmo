package com.game.match.activity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.game.match.MatchProperties;
import com.game.match.dispatch.MatchWorkers;
import com.game.match.global.GlobalMatchStore;
import com.game.match.global.StrandedFormationOps;
import com.game.match.script.BattleScriptService;
import com.game.proto.match.ListStrandedFormationsRequest;
import com.game.proto.match.ListStrandedFormationsResponse;
import com.game.proto.match.ResolveStrandedFormationRequest;
import com.game.proto.match.ResolveStrandedFormationResponse;
import com.game.proto.match.StrandedFormationVerdict;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.RejectedExecutionException;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mock.env.MockEnvironment;

/**
 * 人工处置接到内部接口上：结论原样带回，异常原样往外抛；工作队列满时一定没执行，要带内说清楚，
 * 不能让后台把一次没发生的作废记成「结果未知」。
 */
class StrandedFormationRpcTest {

    private final StrandedFormationOps ops = mock(StrandedFormationOps.class);
    private final ListStrandedFormationsRequest list = ListStrandedFormationsRequest.newBuilder().setLimit(10).build();
    private final ResolveStrandedFormationRequest resolve = ResolveStrandedFormationRequest.newBuilder().setBattleId(901).build();

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(Class<T> type, T value) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(value);
        return provider;
    }

    private static MatchInternalServiceImpl service(MatchWorkers workers, StrandedFormationOps wired) {
        return new MatchInternalServiceImpl(mock(ActivityBattleService.class), workers, new MatchProperties(),
                provider(GlobalMatchStore.class, null), provider(BattleScriptService.class, null), provider(DataSource.class, null),
                provider(StrandedFormationOps.class, wired), new MockEnvironment());
    }

    @Test
    void 结论原样带回_准入与提交未知的异常原样往外抛() {
        when(ops.list(eq(list), any())).thenReturn(ListStrandedFormationsResponse.newBuilder().setNextBattleId(7).build());
        when(ops.resolve(eq(resolve), any())).thenReturn(ResolveStrandedFormationResponse.newBuilder().setAuditLine("line").build())
                .thenThrow(new SecurityException("closed")).thenThrow(new IllegalStateException("the commit outcome is unknown"));
        MatchInternalServiceImpl service = service(Runnable::run, ops);
        assertThat(service.listStrandedFormations(list).join().getNextBattleId()).isEqualTo(7);
        assertThat(service.resolveStrandedFormation(resolve).join().getAuditLine()).isEqualTo("line");
        assertThatThrownBy(() -> service.resolveStrandedFormation(resolve).join()).isInstanceOf(CompletionException.class)
                .hasCauseInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> service.resolveStrandedFormation(resolve).join()).isInstanceOf(CompletionException.class)
                .hasCauseInstanceOf(IllegalStateException.class);
    }

    @Test
    void 工作队列满了带内回稍后重试_一定没执行() {
        MatchInternalServiceImpl full = service(task -> { throw new RejectedExecutionException("fixture: queue is full"); }, ops);
        assertThat(full.listStrandedFormations(list).join().getRetry()).isTrue();
        assertThat(full.resolveStrandedFormation(resolve).join().getVerdict()).isEqualTo(StrandedFormationVerdict.STRANDED_FORMATION_VERDICT_RETRY);
        verifyNoInteractions(ops);
    }

    @Test
    void 没有装配就拒绝_不说成没有滞留的局() {
        MatchInternalServiceImpl unwired = service(Runnable::run, null);
        for (CompletableFuture<?> refused : List.of(unwired.listStrandedFormations(list), unwired.resolveStrandedFormation(resolve))) {
            assertThatThrownBy(refused::join).isInstanceOf(CompletionException.class).hasCauseInstanceOf(SecurityException.class);
        }
    }
}
