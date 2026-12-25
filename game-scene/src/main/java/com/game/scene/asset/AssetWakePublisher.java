package com.game.scene.asset;

import com.game.common.workshard.WorkShard;
import com.game.discovery.RedisKeys;
import com.game.discovery.asset.AssetOpWakeSubscriber;
import com.game.scene.world.ScenePlayer;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.LongSupplier;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 资产待办唤醒的发布端（C++ {@code PlayerLandingSystem::PublishAssetWake}）：玩家进场完成、战斗冻结解除之后，让帮会与交易立刻重投他的
 * 未决资产指令，不等退避。订阅端是 {@link AssetOpWakeSubscriber}。
 *
 * <p>唤醒只是提示：发不出去只记一行，那些指令照常按退避重投。只在场景逻辑线程上调用，不阻塞、不抛。
 */
public final class AssetWakePublisher {

    private static final Logger log = LoggerFactory.getLogger(AssetWakePublisher.class);
    private static final long MERGE_NANOS = AssetOpWakeSubscriber.MERGE_WINDOW.toNanos();

    private final RedissonClient redis;
    private final RedisKeys keys;
    private final LongSupplier nanos;
    /** 玩家 → 上次进场唤醒的时刻，按时间先后排着；过了窗口的顺手清掉，所以里面只有最近一个窗口内进场的人。 */
    private final Map<Long, Long> entryWakes = new LinkedHashMap<>();

    public AssetWakePublisher(RedissonClient redis, RedisKeys keys) {
        this(redis, keys, System::nanoTime);
    }

    AssetWakePublisher(RedissonClient redis, RedisKeys keys, LongSupplier nanos) {
        this.redis = Objects.requireNonNull(redis, "redis");
        this.keys = Objects.requireNonNull(keys, "keys");
        this.nanos = Objects.requireNonNull(nanos, "nanos");
    }

    /** 进场完成：同一玩家一个合并窗口内只发一次；没发出去的不占窗口，下一次进场照发。 */
    public void onEntered(ScenePlayer player) {
        long now = nanos.getAsLong();
        Iterator<Long> oldest = entryWakes.values().iterator();
        while (oldest.hasNext() && now - oldest.next() >= MERGE_NANOS) {
            oldest.remove();
        }
        if (!entryWakes.containsKey(player.playerId()) && publish(player)) {
            entryWakes.put(player.playerId(), now);
        }
    }

    /**
     * 战斗冻结解除：直接发，不看也不刷新窗口。重连时玩家多半还在战斗里，进场那次唤醒会撞上「战斗中」被要求重试，靠的就是解冻这一次；
     * 被同一个窗口吞掉就白设了。
     */
    public void onBattleFreezeCleared(ScenePlayer player) {
        publish(player);
    }

    private boolean publish(ScenePlayer player) {
        if (player.frozen()) {
            // 归属交接在途：资产写此时本来就会被拒，新节点进场时会再唤醒
            return false;
        }
        String id = Long.toUnsignedString(player.playerId());
        try {
            redis.getShardedTopic(keys.assetOpWakeChannel(WorkShard.shardOf(player.playerId())), StringCodec.INSTANCE)
                    .publishAsync(id)
                    .whenComplete((receivers, error) -> {
                        if (error != null) {
                            log.warn("[PlayerLanding] asset wake rejected; falls back to retry backoff player_id={} err={}", id,
                                    error.toString());
                        }
                    });
            return true;
        } catch (RuntimeException e) {
            log.warn("[PlayerLanding] asset wake not sent; falls back to retry backoff player_id={} err={}", id, e.toString());
            return false;
        }
    }
}
