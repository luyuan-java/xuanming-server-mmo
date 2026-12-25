package com.game.gateway.queue;

import com.game.api.proto.GateNodeInfo;
import com.game.common.token.GateTokenIssuer;
import com.game.discovery.RedisKeys;
import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.function.LongSupplier;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.redisson.api.RScript;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.ByteArrayCodec;

/**
 * 登录排队的 Redis 存储（对照 Go {@code loginqueue.Queue}，键走注入的 {@link RedisKeys}，带部署命名空间前缀）：
 * <ul>
 *   <li>区队列 ZSET（排队号按入队毫秒排）；条目元数据 Hash（入队时刻、是否已放行、账号摘要，取走放行槽后加放行槽与重取截止）。
 *       两者的 TTL 是<b>空闲</b>有效期：排队中的轮询在剩余不足时续上，只要还在轮询，排多久都不会过期；</li>
 *   <li>已放行占位 ZSET：成员 = 排队号或 {@code reconnect:<player_id>}，<b>分数 = 占位到期毫秒</b>，只数没到期的；</li>
 *   <li>放行：从队头取人、写放行槽（选好的 gate，TTL = 放行有效期）、记占位、移出队列在同一段 Lua 里，空位也在脚本里算；
 *       客户端下次轮询时取走放行槽、才签 gate 令牌（令牌有效期从客户端拿到时算起）。</li>
 * </ul>
 * 每一步都是一段 Lua（原子）。Redisson 在响应超时后会把同一段 EVAL 重发一次，所以每段脚本重跑都不出错：入队与占位的成员号由账号 /
 * 角色推出（重跑是同一个成员）；放行重跑只会在空位以内再放一批；取走放行槽重跑落在重取窗口里，还给同一个槽。
 *
 * <p>一个区的键共用一个 hash tag，Cluster 下同槽；条目的键由脚本按前缀拼出（前缀由 {@link RedisKeys} 以空排队号生成、经 ARGV 传入，
 * 脚本正文不含命名空间）。线程安全；阻塞（Redis），只在允许阻塞的线程上调用。
 */
public final class LoginQueue {

    /**
     * 放行槽取走后占位再留多久：客户端拿到 gate 令牌到连上 gate、gate 把人数发布出来（每 5 s）之前，这个人不在任何 gate 的
     * 在线人数里，占位得替它占着；取走即撤的话，开区时每轮都按「在线 0」再放一满批，能放进几倍容量。快速通道与免排队重连当场拿票，占位同样留这么久。
     * 它也是重取窗口：取走那次的应答丢了，客户端在这段时间里再来还能拿到同一个放行槽，那时占位一定还在。
     */
    static final Duration TAKEN_GRACE = Duration.ofSeconds(15);

    /** 占位 ZSET 的整键 TTL 比最长的占位多留多久：占位有没有效只看分数，整键 TTL 只做回收，多留的部分盖住网关与 Redis 的时钟差。 */
    private static final Duration ADMITTED_KEY_SLACK = Duration.ofMinutes(1);

    /**
     * 一次入队的结果。{@code rank} 从 0 起（0 = 下一个）。
     * {@code full == true} 表示队列达到上限未入队（调用方回 100 ratelimit 30~40s）。
     */
    public record Enqueued(String queueId, long rank, long total, boolean full) {
        public Enqueued(String queueId, long rank, long total) {
            this(queueId, rank, total, false);
        }

        public static Enqueued full(long total) {
            return new Enqueued("", 0L, total, true);
        }
    }

    /** 一次放行的结果：移出队列的个数 = 放行 + 已过期（元数据不在，客户端早走了）。 */
    public record Dispatched(int admitted, int expired) {
        public int popped() {
            return admitted + expired;
        }
    }

    /** 轮询的结局。 */
    public sealed interface Lookup permits Admitted, Waiting, Expired {
    }

    /** 已放行：拿到了放行槽；携带入队时的账号摘要（供签票绑定持票账号）。 */
    public record Admitted(GateNodeInfo gate, long enqueuedAtMs, ByteString accountDigest) implements Lookup {
    }

    /** 还在排：{@code rank} 从 0 起。 */
    public record Waiting(long rank, long total) implements Lookup {
    }

    /** 条目不在了（空闲过期、放行后超时没来取、取走后过了重取窗口）：客户端从 assign-gate 重来。 */
    public record Expired() implements Lookup {
    }

    /**
     * 入队（对照 Go enqueueScript），一个账号在一个区只有一个条目。
     * KEYS: queue, meta, admit；ARGV: queue_id, now_ms, entry_ttl_ms, max_queue_length（0 = 不限）, acct_digest_hex。
     * 返回 {code, rank, total}：1 = 已在排，位置不动；2 = 已放行、还没来取；3 = 排到队尾；4 = 队满，什么都没写。
     * TTL 只增不减（轮询可能已经续得更长）。第一条写是 ZADD：Redis 写满（noeviction）时在这里就报错，什么都没写。
     */
    private static final String ENQUEUE = """
            if redis.call('exists', KEYS[3]) == 1 then
              return {2, 0, redis.call('zcard', KEYS[1])}
            end
            local queued = redis.call('zscore', KEYS[1], ARGV[1])
            local kept = queued and redis.call('hget', KEYS[2], 'admitted') == '0'
            if not kept then
              local total = redis.call('zcard', KEYS[1])
              local limit = tonumber(ARGV[4])
              if not queued and limit > 0 and total >= limit then
                return {4, 0, total}
              end
              redis.call('zadd', KEYS[1], ARGV[2], ARGV[1])
              redis.call('del', KEYS[2])
              redis.call('hset', KEYS[2], 'created', ARGV[2], 'admitted', '0', 'acct_digest', ARGV[5])
            end
            for i = 1, 2 do
              if redis.call('pttl', KEYS[i]) < tonumber(ARGV[3]) then
                redis.call('pexpire', KEYS[i], ARGV[3])
              end
            end
            return {kept and 1 or 3, redis.call('zrank', KEYS[1], ARGV[1]), redis.call('zcard', KEYS[1])}
            """;

    /**
     * 快速通道原子占位（对照 Go reserveFastPathSlotScript）：
     * 同一账号的成员已在集合里时不重复占名额、仅续期；否则未到期占位 < budget 才占（1），满则 0。
     * KEYS: admitted；ARGV: now_ms, budget, member, expiry_ms, key_ttl_ms。
     */
    private static final String RESERVE_FAST = """
            redis.call('zremrangebyscore', KEYS[1], '-inf', ARGV[1])
            if not redis.call('zscore', KEYS[1], ARGV[3]) and redis.call('zcard', KEYS[1]) >= tonumber(ARGV[2]) then
              return 0
            end
            redis.call('zadd', KEYS[1], ARGV[4], ARGV[3])
            if redis.call('pttl', KEYS[1]) < tonumber(ARGV[5]) then
              redis.call('pexpire', KEYS[1], ARGV[5])
            end
            return 1
            """;

    /** 重连 / 顶号免排队在途占位（不看预算，按 player_id 幂等续期）。KEYS: admitted；ARGV: now_ms, member, expiry_ms, key_ttl_ms。 */
    private static final String HOLD_RECONNECT = """
            redis.call('zremrangebyscore', KEYS[1], '-inf', ARGV[1])
            redis.call('zadd', KEYS[1], ARGV[3], ARGV[2])
            if redis.call('pttl', KEYS[1]) < tonumber(ARGV[4]) then
              redis.call('pexpire', KEYS[1], ARGV[4])
            end
            return 1
            """;

    /**
     * 放行一批（对照 Go admitEntryScript，这里一段处理一批）：从队头看至多 max 个条目，空位 = 预算 − 未到期占位。元数据还在、还没放行的
     * 写「已放行」、放行槽与占位，空位放满就停；元数据不在的（空闲过期，客户端早走了）只清掉，不占空位——队头堆着死条目时，后面的活人
     * 在同一段里照样放。先判完再写，最后才移出队列：第一条写是 HSET，Redis 写满（noeviction）时在那里就报错、什么都没写，条目原样留在
     * 队列（先弹出再写的话，写失败就把人丢了）；HSET 前面不能放 ZREM、PEXPIRE 这类写满时也照样执行的写命令，否则后面的写会一路写穿上限。
     * KEYS: queue, admitted；ARGV: now_ms, budget, max, admit_ttl_ms, slot, admit_prefix, meta_prefix, key_ttl_ms。返回 {放行数, 清掉数}。
     */
    private static final String DISPATCH = """
            local free = tonumber(ARGV[2]) - redis.call('zcount', KEYS[2], '(' .. ARGV[1], '+inf')
            if free <= 0 then
              return {0, 0}
            end
            local admitted, done = {}, {}
            for _, id in ipairs(redis.call('zrange', KEYS[1], 0, tonumber(ARGV[3]) - 1)) do
              local meta = ARGV[7] .. id
              if redis.call('type', meta).ok == 'hash' and redis.call('hget', meta, 'admitted') == '0' then
                if #admitted == free then
                  break
                end
                admitted[#admitted + 1] = id
              end
              done[#done + 1] = id
            end
            local expiry = tonumber(ARGV[1]) + tonumber(ARGV[4])
            for _, id in ipairs(admitted) do
              redis.call('hset', ARGV[7] .. id, 'admitted', '1')
              redis.call('set', ARGV[6] .. id, ARGV[5], 'PX', ARGV[4])
              redis.call('zadd', KEYS[2], expiry, id)
            end
            if #admitted > 0 and redis.call('pttl', KEYS[2]) < tonumber(ARGV[8]) then
              redis.call('pexpire', KEYS[2], ARGV[8])
            end
            if #done > 0 then
              redis.call('zrem', KEYS[1], unpack(done))
            end
            redis.call('zremrangebyscore', KEYS[2], '-inf', ARGV[1])
            return {#admitted, #done - #admitted}
            """;

    /**
     * 轮询（对照 Go lookupScript）：有放行槽就取走，槽与重取截止（取走时刻 + {@link #TAKEN_GRACE}）记进元数据；截止之前同一令牌再来
     * （应答丢了客户端重试、Redisson 重发同一段 EVAL）还给同一个槽，截止不顺延 → {1, slot, created, acct_digest}，两种情况占位都从现在起
     * 再留 {@link #TAKEN_GRACE}；还在队里 → {2, rank, total}，队列与元数据剩余的 TTL 不足 entry_ttl 就续到 renew_ttl（续得多一截，
     * 不用每次轮询都写）；其余（空闲过期、放行后没来取、过了重取截止、元数据不在因而签不出绑定账号的票）→ {3}。
     * KEYS: admit, admitted, queue, meta；ARGV: queue_id, now_ms, grace_expiry_ms, key_ttl_ms, entry_ttl_ms, renew_ttl_ms。
     */
    private static final String LOOKUP = """
            local meta = redis.call('hmget', KEYS[4], 'created', 'acct_digest', 'slot', 'retake_until')
            local slot = redis.call('get', KEYS[1])
            if slot then
              redis.call('del', KEYS[1])
              if not meta[1] then
                return {3}
              end
              redis.call('hset', KEYS[4], 'slot', slot, 'retake_until', ARGV[3])
            elseif meta[3] and tonumber(ARGV[2]) < tonumber(meta[4]) then
              slot = meta[3]
            end
            if slot then
              redis.call('zadd', KEYS[2], ARGV[3], ARGV[1])
              if redis.call('pttl', KEYS[2]) < tonumber(ARGV[4]) then
                redis.call('pexpire', KEYS[2], ARGV[4])
              end
              return {1, slot, meta[1], meta[2]}
            end
            local rank = meta[1] and redis.call('zrank', KEYS[3], ARGV[1])
            if not rank then
              return {3}
            end
            for i = 3, 4 do
              if redis.call('pttl', KEYS[i]) < tonumber(ARGV[5]) then
                redis.call('pexpire', KEYS[i], ARGV[6])
              end
            end
            return {2, rank, redis.call('zcard', KEYS[3])}
            """;

    private final RedissonClient redis;
    private final RedisKeys redisKeys;
    private final LongSupplier nowMs;
    private final Duration entryTtl;
    private final Duration admitTtl;
    private final SecretKeySpec queueIdKey;
    private final int maxQueueLength;

    /**
     * @param redisKeys      本进程部署命名空间的键名
     * @param entryTtl       排队条目空闲多久算过期（基线 QueueEntryTTL 1 h）
     * @param admitTtl       放行有效期：放行后多久内来取，也是没取走时占位的存活时长（基线 AdmitTTL 60 s）
     * @param hmacSecret     由账号推排队号用的密钥（gate 令牌密钥；排队号会进键名与日志，不带出账号）
     * @param maxQueueLength 一个区最多排多少人，0 = 不设上限
     */
    public LoginQueue(RedissonClient redis, RedisKeys redisKeys, LongSupplier nowMs, Duration entryTtl, Duration admitTtl,
                      byte[] hmacSecret, int maxQueueLength) {
        this.redis = redis;
        this.redisKeys = redisKeys;
        this.nowMs = nowMs;
        this.entryTtl = entryTtl;
        this.admitTtl = admitTtl;
        this.queueIdKey = new SecretKeySpec(hmacSecret, "HmacSHA256");
        this.maxQueueLength = maxQueueLength;
    }

    public Duration admitTtl() {
        return admitTtl;
    }

    /** 账号在本区的排队号（{@code a-<hmac-sha256 前 32 位 hex>}）：同一账号同区恒得同一个号，复用同一位置与同一在途名额。 */
    private String queueIdOf(int zoneId, String account) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(queueIdKey);
            byte[] sum = mac.doFinal(("queue-entry|" + Integer.toUnsignedString(zoneId) + "|" + account)
                    .getBytes(StandardCharsets.UTF_8));
            return "a-" + HexFormat.of().formatHex(sum, 0, 16);
        } catch (NoSuchAlgorithmException | InvalidKeyException e) {
            throw new IllegalStateException("HMAC-SHA256 unavailable", e);
        }
    }

    /**
     * 入队：同一账号已在排沿用原位、已放行还没来取名次 0；队列到上限时不写 Redis，返回 {@link Enqueued#full(long)}。
     */
    public Enqueued enqueue(int zoneId, String account) {
        String queueId = queueIdOf(zoneId, account);
        List<Object> result = eval(ENQUEUE, RScript.ReturnType.MULTI, List.of(redisKeys.loginQueue(zoneId),
                redisKeys.loginQueueMeta(zoneId, queueId), redisKeys.loginQueueAdmit(zoneId, queueId)),
                ascii(queueId), number(nowMs.getAsLong()), number(entryTtl.toMillis()), number(maxQueueLength),
                ascii(HexFormat.of().formatHex(GateTokenIssuer.ticketAccountDigest(account).toByteArray())));
        long total = asLong(result.get(2));
        return asLong(result.get(0)) == 4 ? Enqueued.full(total) : new Enqueued(queueId, asLong(result.get(1)), total);
    }

    public long queueLength(int zoneId) {
        Long n = eval("return redis.call('zcard', KEYS[1])", RScript.ReturnType.INTEGER,
                List.of(redisKeys.loginQueue(zoneId)));
        return n == null ? 0 : n;
    }

    /** 快速通道占位：成员按账号定名（同账号反复请求只占 1 个名额），未到 {@code budget} 才占。 */
    public boolean tryReserveFastPath(int zoneId, long budget, String account) {
        if (budget <= 0) {
            return false;
        }
        long now = nowMs.getAsLong();
        Long reserved = eval(RESERVE_FAST, RScript.ReturnType.INTEGER, List.of(redisKeys.loginQueueAdmitted(zoneId)),
                number(now), number(budget), ascii(queueIdOf(zoneId, account)), number(now + TAKEN_GRACE.toMillis()),
                admittedKeyTtl());
        return reserved != null && reserved == 1;
    }

    /** 免排队重连 / 顶号在连上 gate 之前占一个在途名额（按 player_id 幂等续期，不看预算）。 */
    public void holdReconnectSlot(int zoneId, long playerId) {
        long now = nowMs.getAsLong();
        eval(HOLD_RECONNECT, RScript.ReturnType.INTEGER, List.of(redisKeys.loginQueueAdmitted(zoneId)), number(now),
                ascii("reconnect:" + Long.toUnsignedString(playerId)), number(now + TAKEN_GRACE.toMillis()), admittedKeyTtl());
    }

    /**
     * 放行一批：从队头看至多 {@code max} 个，放行数不超过 {@code budget}（容量 − 在线）减未到期占位。
     *
     * @return 放行数与清掉的过期条目数；两者之和小于 {@code max} 说明队列空了或空位用完了
     */
    public Dispatched dispatch(int zoneId, long budget, int max, GateNodeInfo gate) {
        if (budget <= 0 || max <= 0) {
            return new Dispatched(0, 0);
        }
        List<Object> result = eval(DISPATCH, RScript.ReturnType.MULTI,
                List.of(redisKeys.loginQueue(zoneId), redisKeys.loginQueueAdmitted(zoneId)),
                number(nowMs.getAsLong()), number(budget), number(max), number(admitTtl.toMillis()), gate.toByteArray(),
                ascii(redisKeys.loginQueueAdmit(zoneId, "")), ascii(redisKeys.loginQueueMeta(zoneId, "")), admittedKeyTtl());
        return new Dispatched((int) asLong(result.get(0)), (int) asLong(result.get(1)));
    }

    public Lookup lookup(int zoneId, String queueId) {
        long now = nowMs.getAsLong();
        long entryTtlMs = entryTtl.toMillis();
        List<Object> result = eval(LOOKUP, RScript.ReturnType.MULTI, List.of(redisKeys.loginQueueAdmit(zoneId, queueId),
                redisKeys.loginQueueAdmitted(zoneId), redisKeys.loginQueue(zoneId), redisKeys.loginQueueMeta(zoneId, queueId)),
                ascii(queueId), number(now), number(now + TAKEN_GRACE.toMillis()), admittedKeyTtl(),
                number(entryTtlMs), number(entryTtlMs + entryTtlMs / 4));
        long kind = asLong(result.get(0));
        if (kind == 1) {
            try {
                return new Admitted(GateNodeInfo.parseFrom((byte[]) result.get(1)), asLong(result.get(2)),
                        ByteString.copyFrom(HexFormat.of().parseHex(text(result.get(3)))));
            } catch (InvalidProtocolBufferException | IllegalArgumentException e) {
                throw new IllegalStateException("corrupt admit slot queue_id=" + queueId, e);
            }
        }
        if (kind == 2) {
            return new Waiting(asLong(result.get(1)), asLong(result.get(2)));
        }
        return new Expired();
    }

    private byte[] admittedKeyTtl() {
        return number(Math.max(admitTtl.toMillis(), TAKEN_GRACE.toMillis()) + ADMITTED_KEY_SLACK.toMillis());
    }

    private <T> T eval(String script, RScript.ReturnType type, List<Object> keys, Object... args) {
        return redis.getScript(ByteArrayCodec.INSTANCE).eval(RScript.Mode.READ_WRITE, script, type, keys, args);
    }

    private static long asLong(Object value) {
        if (value instanceof Long l) {
            return l;
        }
        return Long.parseLong(text(value));
    }

    private static String text(Object value) {
        return value instanceof byte[] bytes ? new String(bytes, StandardCharsets.US_ASCII) : String.valueOf(value);
    }

    private static byte[] number(long value) {
        return ascii(Long.toString(value));
    }

    private static byte[] ascii(String s) {
        return s.getBytes(StandardCharsets.US_ASCII);
    }
}
