package com.game.match.tournament;

import com.game.common.deadline.Deadline;
import com.game.match.spectate.ShortCache;
import com.game.match.spectate.SpectateChatService;
import com.game.match.spectate.SpectateRooms;
import com.game.proto.match.TournamentSpectateCheerItem;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Function;
import java.util.function.LongSupplier;

/**
 * 赛事观战喝彩：双边人气、每人 5 秒一次、最近 32 条（与 Go {@code tournament.SpectateCheerHub} 一致）。状态全在 {@link Store} 里，
 * 发送与拉取落到哪个副本，看到的都是同一份。
 *
 * <p>一场的人气与近期队列在同一个键槽上，逐条写的话热门决赛的写入量跟着观众数涨，加副本也分不开。所以每个副本把同一场的喝彩攒
 * {@link #FLUSH_MS} 毫秒一起写：每场每秒的写入次数至多是副本数的 10 倍，与观众数无关。发送者等到自己那一批写完才得到应答，
 * 没写成就是没写成，不会先答成功再丢。
 */
public final class TournamentSpectateCheerHub {

    public static final long COOLDOWN_MS = 5_000;
    /** 一场保留的近期喝彩条数。 */
    static final int RING_LIMIT = 32;
    /** 刚进场第一次拉取至多给最近多少条。 */
    static final int INITIAL_RETURN = 12;
    /** 每个副本把同一场的喝彩攒这么久再一起写。 */
    static final long FLUSH_MS = 100;

    /** 一场此刻的双边人气与近期喝彩（序号升序）。多个请求共用同一份，只读。 */
    public record Room(long countA, long countB, List<TournamentSpectateCheerItem> recent) {

        /** 序号比 {@code afterSeq} 新的喝彩。 */
        public List<TournamentSpectateCheerItem> after(long afterSeq) {
            List<TournamentSpectateCheerItem> newer = recent.stream().filter(i -> Long.compareUnsigned(i.getSeq(), afterSeq) > 0).toList();
            return afterSeq == 0L ? newer.subList(Math.max(0, newer.size() - INITIAL_RETURN), newer.size()) : newer;
        }
    }

    /**
     * @param room            null 表示还在冷却、这一条没有记；否则是写完这一批之后的整份近况。客户端下次只拉序号更大的，
     *                        只回自己这一条的话，上次拉取之后别人发的就永远漏掉了
     * @param cooldownUntilMs 本人的冷却结束时刻
     */
    public record SendOutcome(Room room, long cooldownUntilMs) {
    }

    /** 喝彩的权威存储。读写出错抛异常。 */
    public interface Store {

        /** 占住本人在这一场的冷却。@return 0 = 占到了；否则还在冷却，返回冷却到几时 */
        long takeCooldown(long battleId, long playerId, long untilMs);

        /** 本人在这一场冷却到几时；没在冷却是 0。 */
        long cooldown(long battleId, long playerId);

        /** 两边各加上这一批的条数，给 {@code items} 各取一个递增序号、追加进近期队列。@return 写完之后的近况 */
        Room record(long battleId, long countA, long countB, List<TournamentSpectateCheerItem> items);

        Room room(long battleId);
    }

    private record Cheer(long senderId, TournamentSpectateCheerItem item) {
    }

    /** 本副本正在攒的一批。 */
    private static final class Batch {
        long countA;
        long countB;
        /** 只留最后 {@link #RING_LIMIT} 条：更早的写进去也马上被挤掉。 */
        final ArrayDeque<Cheer> last = new ArrayDeque<>();
        final CompletableFuture<Room> written = new CompletableFuture<>();
    }

    private final Store store;
    private final Function<List<Long>, Map<Long, String>> names;
    private final ShortCache<Long, Room> feeds;
    private final Map<Long, Batch> batches = new HashMap<>();

    /** @param names 批量查角色名，每批写入前只查一次；查不到的不在返回里 */
    public TournamentSpectateCheerHub(Store store, Function<List<Long>, Map<Long, String>> names, LongSupplier clockMs) {
        this.store = store;
        this.names = names;
        this.feeds = new ShortCache<>(SpectateRooms.FEED_TTL_MS, SpectateRooms.CACHED_BATTLES, clockMs);
    }

    /**
     * 记一条喝彩；短语与阵营由调用方先校验。会等到这一批写完，不要在公用的工作线程上调用。
     *
     * @throws Deadline.DependencyException 没写成，或到了期限还没写完
     */
    public SendOutcome send(long battleId, long playerId, int phraseId, int side, long nowMs, Deadline deadline) {
        long untilMs = nowMs + COOLDOWN_MS;
        long coolingUntilMs = store.takeCooldown(battleId, playerId, untilMs);
        if (coolingUntilMs != 0L) {
            return new SendOutcome(null, coolingUntilMs);
        }
        Batch batch = join(battleId, new Cheer(playerId,
                TournamentSpectateCheerItem.newBuilder().setPhraseId(phraseId).setSide(side).setCreatedMs(nowMs).build()));
        return new SendOutcome(deadline.await(batch.written, "spectate cheer batch"), untilMs);
    }

    /** 放进本副本这一场正在攒的那批；没有就新开一批，{@link #FLUSH_MS} 之后写出。 */
    private Batch join(long battleId, Cheer cheer) {
        synchronized (batches) {
            Batch batch = batches.get(battleId);
            if (batch == null) {
                batch = new Batch();
                batches.put(battleId, batch);
                Batch opened = batch;
                Thread.ofVirtual().name("spectate-cheer-flush").start(() -> flush(battleId, opened));
            }
            if (cheer.item().getSide() == 0) {
                batch.countA++;
            } else {
                batch.countB++;
            }
            batch.last.add(cheer);
            if (batch.last.size() > RING_LIMIT) {
                batch.last.remove();
            }
            return batch;
        }
    }

    private void flush(long battleId, Batch batch) {
        LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(FLUSH_MS));
        synchronized (batches) {
            batches.remove(battleId); // 之后来的进下一批，这一批从这里起只有本线程在碰
        }
        try {
            Map<Long, String> senders = names.apply(batch.last.stream().map(Cheer::senderId).distinct().toList());
            batch.written.complete(store.record(battleId, batch.countA, batch.countB, batch.last.stream()
                    .map(c -> c.item().toBuilder().setSenderName(SpectateChatService.sanitizeSenderName(senders.get(c.senderId()))).build()).toList()));
        } catch (RuntimeException e) {
            batch.written.completeExceptionally(e);
        }
    }

    /** 一场的人气与近期喝彩，每个副本每场缓存一秒。@throws Deadline.DependencyException 读不到 */
    public Room feed(long battleId) {
        try {
            return feeds.get(battleId, () -> store.room(battleId));
        } catch (ExecutionException e) {
            throw new Deadline.DependencyException("read spectate cheers failed", e.getCause());
        }
    }

    public long cooldown(long battleId, long playerId) {
        return store.cooldown(battleId, playerId);
    }
}
