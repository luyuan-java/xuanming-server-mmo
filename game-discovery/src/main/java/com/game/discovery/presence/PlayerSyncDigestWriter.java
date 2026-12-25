package com.game.discovery.presence;

import com.game.discovery.RedisKeys;
import com.game.proto.SyncDomain;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.redisson.api.RScript;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 「落地同步版本摘要」的写侧（mmorpg {@code go/shared/playersync/digest.go} 的 Java 版）。读侧是 scene 的 {@code RedisPlayerSyncDigests}：
 * 客户端落地后逐域比对计数，只拉变了的域。键见 {@link RedisKeys#playerSyncDigest}。
 *
 * <p>摘要只是提示，不是数据：丢了、过期了都只让客户端多拉一次。所以这里异步发出、从不抛出，失败只记一行 WARN 与
 * {@code player_sync_bump_total{service, result="error"}}，不影响业务应答。
 *
 * <p>调用方要守的时序：
 * <ol>
 *   <li>只在自己提交成功之后调。先递增后提交，客户端会把旧数据记成新版本；</li>
 *   <li>有缓存的服务先失效缓存，再递增；</li>
 *   <li>玩家集合是「拉取结果会变的所有人」，含操作者本人（推送不发给操作者，这里不能漏）；对被动方只按事务里报告的实际效果递增，
 *       否则客户端循环拿任意编号操作，就能给任意编号造键。</li>
 * </ol>
 */
public final class PlayerSyncDigestWriter {

    private static final Logger log = LoggerFactory.getLogger(PlayerSyncDigestWriter.class);

    public static final String METRIC = "player.sync.bump";

    /** 每次递增续期；过期即「摘要丢失」，客户端全量拉一次。 */
    static final Duration TTL = Duration.ofDays(30);
    private static final long TIMEOUT_MILLIS = 2_000;

    /**
     * 与 Go 的 {@code playersync.BumpScript} 逐字相同。KEYS[1] = 摘要键；ARGV[1] = TTL 秒，ARGV[2..] = 域号十进制。
     * 代次 g 只在键不存在时以 Redis 服务器时间起种，键被删或过期后重建必然与旧值不同。
     */
    static final String BUMP = """
            if redis.call('HEXISTS', KEYS[1], 'g') == 0 then
              local t = redis.call('TIME')
              redis.call('HSET', KEYS[1], 'g', tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000))
            end
            for i = 2, #ARGV do
              redis.call('HINCRBY', KEYS[1], ARGV[i], 1)
            end
            redis.call('EXPIRE', KEYS[1], ARGV[1])
            return 1
            """;

    private final RedissonClient redis;
    private final RedisKeys keys;
    private final String service;
    private final Counter bumped;
    private final Counter failed;

    /**
     * @param redis   必须是 scene 读摘要的那一套 Redis（{@code game.redis.*}）
     * @param service 指标标签，写死的服务名（friend / team / guild）
     */
    public PlayerSyncDigestWriter(RedissonClient redis, RedisKeys keys, String service, MeterRegistry registry) {
        this.redis = redis;
        this.keys = keys;
        this.service = service;
        this.bumped = counter(registry, "ok");
        this.failed = counter(registry, "error");
    }

    private Counter counter(MeterRegistry registry, String result) {
        return Counter.builder(METRIC)
                .description("Landing sync digest bumps per player; a failure only delays recovery until the next panel pull")
                .tag("service", service).tag("result", result).register(registry);
    }

    /** 给每个玩家的这组域各加一（玩家去重、跳过 0；一名玩家一段原子脚本）。立即返回，全部在 2 秒内有结局。 */
    public void bump(Collection<Long> playerIds, List<SyncDomain> domains) {
        Object[] args = new Object[domains.size() + 1];
        args[0] = Long.toString(TTL.toSeconds());
        for (int i = 0; i < domains.size(); i++) {
            args[i + 1] = Integer.toString(domains.get(i).getNumber());
        }
        for (long playerId : new LinkedHashSet<>(playerIds)) {
            if (playerId == 0) continue;
            try {
                redis.getScript(StringCodec.INSTANCE).<Long>evalAsync(RScript.Mode.READ_WRITE, BUMP, RScript.ReturnType.INTEGER,
                                List.of(keys.playerSyncDigest(playerId)), args)
                        .toCompletableFuture().orTimeout(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
                        .whenComplete((ignored, error) -> {
                            if (error == null) bumped.increment();
                            else failed(playerId, domains, error);
                        });
            } catch (RuntimeException e) {
                failed(playerId, domains, e); // 客户端正在关闭等当场抛出的情形
            }
        }
    }

    private void failed(long playerId, List<SyncDomain> domains, Throwable error) {
        failed.increment();
        log.warn("Sync digest bump failed service={} player={} domains={}: {}",
                service, Long.toUnsignedString(playerId), domains, error.toString());
    }
}
