package com.game.payment.channel;

import com.game.common.deadline.Deadline;
import com.game.payment.channel.ChannelTypes.ChannelException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 合并同一时刻的抓取（访问令牌、公钥集）：只发一次，在自己的虚拟线程上跑到底，等的人各按自己的截止放弃。线程安全。
 *
 * <p>不让第一个请求自己去抓：它的截止可能只剩一两秒，抓到一半被掐断，后面每个请求都要从头再来一次。
 */
final class SharedFetch<T> {

    /** 一次抓取的总时限，与等的人还剩多久无关。 */
    private static final long FETCH_BUDGET_MILLIS = 10_000L;

    @FunctionalInterface
    interface Fetch<T> {
        /** 抓到之后自己写好缓存再返回。开头应当再看一次缓存：发起时没命中，轮到它跑时上一次抓取可能刚写完。 */
        T run(Deadline deadline) throws ChannelException;
    }

    private final AtomicReference<CompletableFuture<T>> inflight = new AtomicReference<>();

    T get(Fetch<T> fetch, Deadline deadline) throws ChannelException {
        CompletableFuture<T> mine = new CompletableFuture<>();
        CompletableFuture<T> running = inflight.compareAndExchange(null, mine);
        if (running == null) {
            running = mine;
            Thread.ofVirtual().name("payment-shared-fetch").start(() -> run(fetch, mine));
        }
        try {
            return running.get(deadline.remainingNanos(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            throw new ChannelException(ChannelException.Kind.OTHER, "shared fetch did not finish within the call budget", e);
        } catch (ExecutionException e) {
            throw e.getCause() instanceof ChannelException channel ? channel
                    : new ChannelException(ChannelException.Kind.OTHER, "shared fetch failed", e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ChannelException(ChannelException.Kind.OTHER, "shared fetch wait interrupted", e);
        }
    }

    private void run(Fetch<T> fetch, CompletableFuture<T> result) {
        T value = null;
        Throwable failure = null;
        try {
            value = fetch.run(Deadline.after(FETCH_BUDGET_MILLIS));
        } catch (Throwable t) { // 任何失败都要交给等的人，也都要让出位置给下一次抓取
            failure = t;
        }
        inflight.set(null);
        if (failure == null) {
            result.complete(value);
        } else {
            result.completeExceptionally(failure);
        }
    }
}
