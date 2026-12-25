package com.game.gateway.ratelimit;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import org.redisson.api.RScript;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.ByteArrayCodec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 限流的 Redis 存储：令牌桶（同 Bucket4j 的贪心补充：容量 = burst、每秒补 rps）与冷却（SET NX PX）。
 *
 * <p>一个桶一段脚本：IP 桶与区桶不同槽，上 Redis Cluster 时不能放进同一段 Lua（不给 IP 桶按区打 tag——那样每个 IP 在每个区各有一个桶，
 * 语义就变了）。先扣 IP 桶，再扣区桶；区桶空时把 IP 令牌还回去、只留排队重试的那一小份。三步不是一个原子操作：中间别的请求看到的 IP 桶
 * 少一个令牌，还的那一步失败就多扣一个，都偏严。
 *
 * <p>时间取 Redis 的 TIME——桶由全部 gateway 共享，各副本的时钟偏差会让「上次补充时刻」被时钟快的副本推到将来、别的副本补不上。
 * Redisson 在响应超时后会把同一段 EVAL 重发一次：第一次其实执行了时多扣（偏严）或多还不到一个令牌，可接受，不像登录排队那样做成可重跑；
 * 冷却走 {@code SET NX}，Redisson 不重发。线程安全；阻塞（Redis），只在 Servlet 请求线程上调用。
 */
public final class RedisRateLimitStore implements RateLimitStore {

    private static final Logger log = LoggerFactory.getLogger(RedisRateLimitStore.class);

    /** 一个令牌，以千分之一令牌计。 */
    private static final long TOKEN_MILLI = 1000;

    /**
     * 从一个桶取令牌（cost 为负是还回去，至多还满）。KEYS: 桶；ARGV: now_ms（空串 = Redis 服务器时间）, rps, burst, cost（千分之一令牌）。
     * 桶是 Hash（t = 余量 ×1000 定点数，免得浮点漂移；ms = 这份余量对应的毫秒），<b>键不存在 = 满桶</b>，所以 TTL 给到补满那一刻
     * （随客户端 IP 增长的桶几秒内就回收），补满了就当场过期。不够取时什么都不写，洪峰里被拒的请求不产生写。
     * 返回 {1, 取后余量, 0} / {0, 余量, 补到够还要多少毫秒（向下取整，同 Bucket4j 的纳秒 / 10^6）}。
     */
    private static final String TAKE = """
            local now
            if ARGV[1] == '' then
              local tm = redis.call('time')
              now = tonumber(tm[1]) * 1000 + math.floor(tonumber(tm[2]) / 1000)
            else
              now = tonumber(ARGV[1])
            end
            local rps, burst, cost = tonumber(ARGV[2]), tonumber(ARGV[3]) * 1000, tonumber(ARGV[4])
            local t = tonumber(redis.call('hget', KEYS[1], 't'))
            local last = tonumber(redis.call('hget', KEYS[1], 'ms'))
            local level = burst
            if t and last then
              level = math.min(burst, t + math.max(0, now - last) * rps)
            end
            if level < cost then
              return {0, math.floor(level / 1000), math.floor((cost - level) / rps)}
            end
            level = math.min(burst, level - cost)
            redis.call('hset', KEYS[1], 't', level, 'ms', now)
            redis.call('pexpire', KEYS[1], math.ceil((burst - level) / rps))
            return {1, math.floor(level / 1000), 0}
            """;

    private final RedissonClient redis;

    public RedisRateLimitStore(RedissonClient redis) {
        this.redis = redis;
    }

    @Override
    public Admission admit(Bucket ip, Bucket zone) {
        return admit(ip, zone, 0);
    }

    @Override
    public Admission admit(Bucket ip, Bucket zone, int zoneEmptyIpCostMilli) {
        return admit(new byte[0], ip, zone, zoneEmptyIpCostMilli);
    }

    /** 测试用：指定当前毫秒（代替 Redis 服务器时间）。 */
    Admission admitAt(long nowMs, Bucket ip, Bucket zone, int zoneEmptyIpCostMilli) {
        return admit(number(nowMs), ip, zone, zoneEmptyIpCostMilli);
    }

    private Admission admit(byte[] now, Bucket ip, Bucket zone, int zoneEmptyIpCostMilli) {
        List<Object> ipTake = take(now, ip, TOKEN_MILLI);
        if ((Long) ipTake.get(0) == 0) {
            return new Admission(Admission.Kind.IP_EMPTY, 0, 0);
        }
        if (zone == null) {
            return new Admission(Admission.Kind.OK, 0, (Long) ipTake.get(1));
        }
        List<Object> zoneTake = take(now, zone, TOKEN_MILLI);
        if ((Long) zoneTake.get(0) == 1) {
            return new Admission(Admission.Kind.OK, 0, (Long) zoneTake.get(1));
        }
        long refund = TOKEN_MILLI - Math.clamp(zoneEmptyIpCostMilli, 0, TOKEN_MILLI);
        if (refund > 0) {
            try {
                take(now, ip, -refund);
            } catch (RuntimeException e) {
                // 区桶确实空了，照样回排队；抛出去会被当成存储故障、放行这个请求并停几秒限流
                log.warn("rate limit refund to the ip bucket failed, it stays {} milli-tokens lower until it refills: {}", refund, e.toString());
            }
        }
        return new Admission(Admission.Kind.ZONE_EMPTY, (Long) zoneTake.get(2), (Long) zoneTake.get(1));
    }

    private List<Object> take(byte[] now, Bucket bucket, long costMilli) {
        return redis.getScript(ByteArrayCodec.INSTANCE).eval(RScript.Mode.READ_WRITE, TAKE, RScript.ReturnType.MULTI,
                List.of(bucket.key()), now, number(bucket.rps()), number(bucket.burst()), number(costMilli));
    }

    @Override
    public boolean tryCooldown(String key, Duration cooldown) {
        if (cooldown.isZero()) {
            return true;
        }
        Boolean set = redis.getBucket(key, ByteArrayCodec.INSTANCE).setIfAbsent(new byte[] {1}, cooldown);
        return Boolean.TRUE.equals(set);
    }

    private static byte[] number(long value) {
        return Long.toString(value).getBytes(StandardCharsets.US_ASCII);
    }
}
