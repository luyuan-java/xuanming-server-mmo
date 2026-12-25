package com.game.scene.craft;

import com.game.discovery.proto.TeamInfo;
import com.game.discovery.team.TeamMembership;
import com.game.proto.CraftProxyStallInfo;
import com.game.scene.craft.ProxyOrderReads.StallAnswer;
import com.game.scene.team.TravelTeamChecks.MembershipReads;
import com.game.scene.world.PlayerCall;
import com.game.scene.world.ReadFirst;
import com.google.protobuf.Message;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.function.ToLongFunction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 代工请求派发之前的现读（{@link ReadFirst}；mmorpg {@code scene_handler.cpp HoldForReadsBeforeDispatch}）：先读买家的队伍名单，
 * 再读点名那位宗师的摊位。摊位放在最后：它的应答一到就派发，成交用的条款只旧这一次应答在路上的时间，名单最多再旧一次摊位读的时限；
 * 反过来排，条款最多会旧一次名单读的时限。两个读口都不阻塞，读没读成都照常派发，由服务按「不知道」处理（不免费、摊位不可用）。
 */
public final class ProxyOrderReader {

    private static final Logger log = LoggerFactory.getLogger(ProxyOrderReader.class);

    /** 两段时限之和要小于 gate 场景 lane 的排队上限（{@code SceneRequestLane.MAX_WAIT_MS} = 2 s）：等读的这条会挡住同一会话后面的请求。 */
    private static final long TEAM_READ_TIMEOUT_MS = 1_500L;
    private static final long STALL_READ_TIMEOUT_MS = 300L;

    /** 带着现读结果处理一条请求。 */
    @FunctionalInterface
    public interface Handler<Q extends Message> {
        void handle(PlayerCall call, Q request, ProxyOrderReads reads);
    }

    private final MembershipReads memberships;
    private final CraftProxyStallDirectory directory;
    private final Executor logic;

    /** @param logic 投递回场景逻辑线程（已停止时抛拒绝异常，结果丢弃） */
    public ProxyOrderReader(MembershipReads memberships, CraftProxyStallDirectory directory, Executor logic) {
        this.memberships = Objects.requireNonNull(memberships, "memberships");
        this.directory = Objects.requireNonNull(directory, "directory");
        this.logic = Objects.requireNonNull(logic, "logic");
    }

    /** 点名了宗师的请求先读名单与摊位；{@code namedMaster} 给 0（亲自打造、制书）就不读，照常派发。 */
    public <Q extends Message> ReadFirst<Q> beforeOrder(ToLongFunction<Q> namedMaster, Handler<Q> handler) {
        return (player, request, ready) -> {
            long masterId = namedMaster.applyAsLong(request);
            if (masterId == 0L) {
                return false;
            }
            read(player.playerId(), masterId, reads -> ready.accept((call, q) -> handler.handle(call, q, reads)));
            return true;
        };
    }

    /** 摊位列表只读名单（给每个摊位标「你可以免费」）。 */
    public <Q extends Message> ReadFirst<Q> beforeList(Handler<Q> handler) {
        return (player, request, ready) -> {
            read(player.playerId(), 0L, reads -> ready.accept((call, q) -> handler.handle(call, q, reads)));
            return true;
        };
    }

    /**
     * @param masterId 0 = 不读摊位
     * @param onDone   在场景逻辑线程上调一次，不在本方法的调用栈内
     */
    private void read(long buyerId, long masterId, Consumer<ProxyOrderReads> onDone) {
        within(TEAM_READ_TIMEOUT_MS, () -> memberships.readAsync(buyerId))
                .handle((membership, failure) -> team(buyerId, membership, failure))
                .thenCompose(team -> masterId == 0L
                        ? CompletableFuture.completedFuture(new ProxyOrderReads(team, null))
                        : within(STALL_READ_TIMEOUT_MS, () -> directory.readStall(masterId)).handle(
                                (stall, failure) -> new ProxyOrderReads(team, stallAnswer(masterId, stall, failure))))
                .thenAccept(reads -> {
                    try {
                        logic.execute(() -> onDone.accept(reads));
                    } catch (RejectedExecutionException stopped) {
                        log.debug("场景逻辑线程已停止，丢弃代工请求的现读结果 player={}", Long.toUnsignedString(buyerId));
                    }
                });
    }

    /** 等的是读口 future 的副本，到时只把副本完成成超时；读口同步抛出、给空 future 也按读失败。 */
    private static <T> CompletableFuture<T> within(long timeoutMs, Supplier<CompletionStage<T>> read) {
        CompletableFuture<T> copy;
        try {
            copy = read.get().toCompletableFuture().copy();
        } catch (RuntimeException e) {
            copy = CompletableFuture.failedFuture(e);
        }
        return copy.orTimeout(timeoutMs, TimeUnit.MILLISECONDS);
    }

    /** 读结果 → 名单；读失败、投影缺失或自相矛盾都是「不知道」（null），不当成「不在队伍里」。 */
    private static List<Long> team(long buyerId, TeamMembership membership, Throwable failure) {
        if (failure == null && membership != null) {
            if (!membership.inTeam()) {
                return List.of();
            }
            TeamInfo info = membership.info();
            if (info != null && info.getTeamId() == membership.teamId() && info.getMembersList().contains(buyerId)) {
                return info.getMembersList();
            }
        }
        log.warn("metric=craft_proxy_team_read_unanswered reason={} player={}; the order is priced as not teammates",
                failure == null ? "projection" : reason(failure), Long.toUnsignedString(buyerId));
        return null;
    }

    private static StallAnswer stallAnswer(long masterId, CraftProxyStallInfo stall, Throwable failure) {
        if (failure == null) {
            return new StallAnswer(masterId, stall);
        }
        log.warn("metric=craft_proxy_stall_read_unanswered reason={} master_id={}; the order is refused as stall unavailable",
                reason(failure), Long.toUnsignedString(masterId));
        return null;
    }

    private static String reason(Throwable failure) {
        return failure instanceof TimeoutException ? "deadline" : "no_answer: " + failure;
    }
}
