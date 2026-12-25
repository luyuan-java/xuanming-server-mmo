package com.game.discovery.presence;

import com.game.discovery.RedisKeys;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import org.redisson.api.RScript;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 离线托管角色的在场心跳、归位信息与待查索引（主仓 {@code docs/design/player-connection-lost-hold.md} §4.5）。
 *
 * <p>写者是此刻对这名角色负责的 scene 节点（托管着他、正在把他搬去别的节点、看护还没建成的落点），每 20 秒续一次心跳；
 * 归位信息只由托管着他的节点随心跳重写。读者是 login 的归位对账：心跳没了、归位信息还在，就是没有任何节点管他了，替他放回世界。
 *
 * <p>索引的分数是下一次该查的时刻：写归位信息时只在不存在时加入，取走即推后一个周期，所以每名角色每个周期只被一个 login 副本查一次。
 * 归位信息没了（月卡到期、托管结束）的由对账清出索引，写者不用管。
 *
 * <p>写方法异步、不阻塞，可在场景逻辑线程上调；读方法阻塞。
 */
public final class HostedRoles {

    private static final Logger log = LoggerFactory.getLogger(HostedRoles.class);

    /** 心跳的存活：三个续期周期，漏两次也不会被当成没人负责。 */
    public static final Duration PRESENCE_TTL = Duration.ofSeconds(60);
    /** 每名托管角色多久查一次（同主仓断线租约的续租节拍）。 */
    public static final Duration CHECK_INTERVAL = Duration.ofSeconds(300);

    private static final String TAKE_DUE = """
            local ids = redis.call('zrangebyscore', KEYS[1], '-inf', ARGV[1], 'limit', 0, ARGV[2])
            for _, id in ipairs(ids) do
              redis.call('zadd', KEYS[1], ARGV[3], id)
            end
            return ids
            """;

    /**
     * 归位信息：把角色放回世界要用的全部身份。
     *
     * @param zoneId              托管着他的节点所在的区
     * @param ownerEpoch          写这条时的归属代；库里已经不是它，说明之后又有人登录过，这条作废
     * @param ownerRevision       账号归属修订（交易过户、换账号后对不上，这条作废）
     * @param sessionId           断开的那次登录的会话号
     * @param loginGeneration     断开的那次登录的代次
     * @param passExpiresAtSec    挂机月卡到期时刻（Unix 秒），也是这条记录的到期时刻
     * @param minorPlayDeadlineMs 未成年人可玩截止时刻（Unix 毫秒，0 = 不限）；过了它不归位
     */
    public record Homing(int zoneId, long ownerEpoch, long ownerRevision, int sessionId, long loginGeneration,
                         long passExpiresAtSec, long minorPlayDeadlineMs) {

        private static final String VERSION = "v1";

        /** 归属交到了下一代手里（搬迁、归位），其余身份不变。 */
        public Homing withOwnerEpoch(long epoch) {
            return new Homing(zoneId, epoch, ownerRevision, sessionId, loginGeneration, passExpiresAtSec, minorPlayDeadlineMs);
        }

        String encode() {
            return String.join(":", VERSION, Integer.toUnsignedString(zoneId), Long.toUnsignedString(ownerEpoch),
                    Long.toUnsignedString(ownerRevision), Integer.toUnsignedString(sessionId),
                    Long.toUnsignedString(loginGeneration), Long.toString(passExpiresAtSec), Long.toString(minorPlayDeadlineMs));
        }

        /** 版本不认识、字段缺失或身份为 0 时为空：组不出合法的落点请求。 */
        static Optional<Homing> decode(String raw) {
            String[] parts = raw.split(":", -1);
            if (parts.length != 8 || !VERSION.equals(parts[0])) {
                return Optional.empty();
            }
            try {
                Homing homing = new Homing(Integer.parseUnsignedInt(parts[1]), Long.parseUnsignedLong(parts[2]),
                        Long.parseUnsignedLong(parts[3]), Integer.parseUnsignedInt(parts[4]),
                        Long.parseUnsignedLong(parts[5]), Long.parseLong(parts[6]), Long.parseLong(parts[7]));
                boolean complete = homing.zoneId != 0 && homing.ownerEpoch != 0 && homing.ownerRevision != 0
                        && homing.sessionId != 0 && homing.loginGeneration != 0;
                return complete ? Optional.of(homing) : Optional.empty();
            } catch (NumberFormatException e) {
                return Optional.empty();
            }
        }
    }

    /** 没有节点负责的托管角色。 */
    public record Lost(long playerId, Homing homing) {
    }

    /**
     * 取走的一批。
     *
     * @param checked 这一批取走了几名；等于要的数量时可能还有，接着取
     */
    public record Batch(int checked, List<Lost> lost) {
    }

    private final RedissonClient redis;
    private final RedisKeys keys;

    public HostedRoles(RedissonClient redis, RedisKeys keys) {
        this.redis = Objects.requireNonNull(redis, "redis");
        this.keys = Objects.requireNonNull(keys, "keys");
    }

    // ------------------------------------------------------------------ 写（scene，异步）

    /** 续心跳：此刻有节点对这名托管角色负责。{@code holder} 只供排障。 */
    public CompletionStage<Void> renewPresenceAsync(long playerId, String holder) {
        return redis.<String>getBucket(keys.playerHostedPresence(playerId), StringCodec.INSTANCE)
                .setAsync(holder, PRESENCE_TTL);
    }

    /** 写归位信息（活到月卡到期）并排进待查索引；已在索引里的不动它的时刻。月卡已到期时什么都不做。 */
    public CompletionStage<Void> writeHomingAsync(long playerId, Homing homing, long nowMs) {
        long ttlMs = homing.passExpiresAtSec() * 1000 - nowMs;
        if (ttlMs <= 0) {
            return CompletableFuture.completedFuture(null);
        }
        return redis.<String>getBucket(keys.playerHostedHoming(playerId), StringCodec.INSTANCE)
                .setAsync(homing.encode(), Duration.ofMillis(ttlMs))
                .thenCompose(written -> redis.<String>getScoredSortedSet(keys.playerHostedHomingDue(), StringCodec.INSTANCE)
                        .addIfAbsentAsync(nowMs + CHECK_INTERVAL.toMillis(), Long.toUnsignedString(playerId)))
                .thenAccept(added -> { });
    }

    /**
     * 搬去别的节点没成，请归位对账早点来看他，不等满一个 {@link #CHECK_INTERVAL}。心跳不删：没回话的目标可能正托管着他。
     * 所以排在心跳过期之后一点，那时还没有节点续上，才算没人管。
     */
    public CompletionStage<Void> recheckSoonAsync(long playerId, long nowMs) {
        return redis.<String>getScoredSortedSet(keys.playerHostedHomingDue(), StringCodec.INSTANCE)
                .addAsync(nowMs + PRESENCE_TTL.toMillis() + 5_000, Long.toUnsignedString(playerId))
                .thenAccept(added -> { });
    }

    /** 托管结束（玩家接回、月卡或可玩时段到点、被请走）：心跳与归位信息一起删，之后不会再有人替他归位。 */
    public CompletionStage<Long> endAsync(long playerId) {
        return redis.getKeys().deleteAsync(keys.playerHostedPresence(playerId), keys.playerHostedHoming(playerId));
    }

    // ------------------------------------------------------------------ 归位对账（login，阻塞）

    /**
     * 取走到点该查的一批（同时推后一个周期），挑出没有节点负责的。某一名读不出来就当这个周期没查；归位信息已经没了的清出索引。
     *
     * @throws RuntimeException 取不出索引（Redis 不可用）
     */
    public Batch takeLost(long nowMs, int limit) {
        List<String> ids = redis.getScript(StringCodec.INSTANCE).eval(RScript.Mode.READ_WRITE, TAKE_DUE,
                RScript.ReturnType.MULTI, List.of(keys.playerHostedHomingDue()),
                Long.toString(nowMs), Integer.toString(limit), Long.toString(nowMs + CHECK_INTERVAL.toMillis()));
        // 心跳与归位信息带同一个 hash tag，一次读齐；各玩家之间并行
        List<CompletableFuture<Map<String, String>>> reads = new ArrayList<>(ids.size());
        for (String id : ids) {
            long playerId = Long.parseUnsignedLong(id);
            reads.add(redis.getBuckets(StringCodec.INSTANCE)
                    .<String>getAsync(keys.playerHostedPresence(playerId), keys.playerHostedHoming(playerId))
                    .toCompletableFuture());
        }
        List<Lost> lost = new ArrayList<>();
        List<String> ended = new ArrayList<>();
        int unread = 0;
        for (int i = 0; i < reads.size(); i++) {
            long playerId = Long.parseUnsignedLong(ids.get(i));
            Map<String, String> found;
            try {
                found = reads.get(i).join();
            } catch (CompletionException e) {
                if (unread++ == 0) {
                    log.warn("hosted homing check skipped, state unreadable player_id={}: {}", ids.get(i), e.toString());
                }
                continue;
            }
            String raw = found.get(keys.playerHostedHoming(playerId));
            if (raw == null) {
                ended.add(ids.get(i));
            } else if (!found.containsKey(keys.playerHostedPresence(playerId))) {
                Optional<Homing> homing = Homing.decode(raw);
                if (homing.isPresent()) {
                    lost.add(new Lost(playerId, homing.get()));
                } else {
                    log.error("hosted homing record malformed, role stays out of the world player_id={} record={}", ids.get(i), raw);
                    ended.add(ids.get(i));
                }
            }
        }
        if (!ended.isEmpty()) {
            redis.<String>getScoredSortedSet(keys.playerHostedHomingDue(), StringCodec.INSTANCE).removeAll(ended);
        }
        return new Batch(ids.size(), lost);
    }

    /** 这条归位信息作废：删掉并清出索引。仍有节点托管着他时，下一次心跳会重新写上。 */
    public void forget(long playerId) {
        redis.getBucket(keys.playerHostedHoming(playerId), StringCodec.INSTANCE).delete();
        redis.<String>getScoredSortedSet(keys.playerHostedHomingDue(), StringCodec.INSTANCE).remove(Long.toUnsignedString(playerId));
    }
}
