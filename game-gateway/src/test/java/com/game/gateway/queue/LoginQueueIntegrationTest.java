package com.game.gateway.queue;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.game.api.proto.GateNodeInfo;
import com.game.common.GameNamespace;
import com.game.common.token.GateTokenIssuer;
import com.game.discovery.RedisKeys;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.redisson.config.Config;

/**
 * 登录排队的 Lua 脚本在真 Redis 上：入队名次与去重、快速通道预算、按空位原子放行、死条目不占空位、出错不丢人、轮询的三种结局、
 * 取走之后的重取窗口、空闲续期。默认跳过；显式开启：{@code -Dgame.it.redis=redis://127.0.0.1:6379}。用 DB 13 与随机大号区隔离。
 */
@EnabledIfSystemProperty(named = "game.it.redis", matches = ".+")
class LoginQueueIntegrationTest {

    /** 缺省部署命名空间 game 的键名。 */
    private static final RedisKeys REDIS_KEYS = new RedisKeys(GameNamespace.of("game"));
    private static final Duration ENTRY_TTL = Duration.ofMinutes(10);
    private static final long START = 1_800_000_000_000L;
    private static final GateNodeInfo GATE = GateNodeInfo.newBuilder().setZoneId(1).setNodeId(7).setClientHost("10.0.0.7")
            .setClientPort(11007).build();

    private static RedissonClient redis;
    private final AtomicLong now = new AtomicLong(START);
    private int zone;
    private LoginQueue queue;

    @BeforeAll
    static void connect() {
        Config config = new Config();
        config.useSingleServer().setAddress(System.getProperty("game.it.redis")).setDatabase(13);
        redis = Redisson.create(config);
    }

    @AfterAll
    static void disconnect() {
        redis.shutdown();
    }

    @BeforeEach
    void setUp() {
        zone = 800_000 + ThreadLocalRandom.current().nextInt(100_000);
        queue = queue(0);
    }

    @AfterEach
    void cleanup() {
        redis.getKeys().deleteByPattern("game:login-queue:{lq:" + zone + "}:*");
    }

    private LoginQueue queue(int maxQueueLength) {
        return new LoginQueue(redis, REDIS_KEYS, now::get, ENTRY_TTL, Duration.ofMillis(300),
                "it-secret".getBytes(StandardCharsets.UTF_8), maxQueueLength);
    }

    /** 晚 1 ms 入队，名次按先后定。 */
    private String enqueue(String account) {
        now.incrementAndGet();
        return queue.enqueue(zone, account).queueId();
    }

    private int liveHolds() {
        return redis.getScoredSortedSet(REDIS_KEYS.loginQueueAdmitted(zone), StringCodec.INSTANCE)
                .count(now.get(), false, Double.POSITIVE_INFINITY, true);
    }

    private long ttl(String key) {
        return redis.getKeys().remainTimeToLive(key);
    }

    @Test
    void 入队名次从0起_同一账号沿用原位_队满不写() {
        String a = enqueue("a");
        String b = enqueue("b");
        assertThat(queue.lookup(zone, b)).isEqualTo(new LoginQueue.Waiting(1, 2));
        assertThat(queue.enqueue(zone, "a")).as("丢了令牌再来，不掉到队尾").isEqualTo(new LoginQueue.Enqueued(a, 0, 2));
        assertThat(queue.queueLength(zone)).isEqualTo(2);

        assertThat(queue(2).enqueue(zone, "c")).isEqualTo(LoginQueue.Enqueued.full(2));
        assertThat(queue(2).enqueue(zone, "b")).as("已在排的不受上限影响").isEqualTo(new LoginQueue.Enqueued(b, 1, 2));
        assertThat(queue.queueLength(zone)).isEqualTo(2);
    }

    @Test
    void 快速通道按预算占位_同一账号只占一个_到期后让出() {
        assertThat(queue.tryReserveFastPath(zone, 2, "a")).isTrue();
        assertThat(queue.tryReserveFastPath(zone, 2, "b")).isTrue();
        assertThat(queue.tryReserveFastPath(zone, 2, "c")).as("预算用完").isFalse();
        assertThat(queue.tryReserveFastPath(zone, 2, "a")).as("同一账号再来不多占").isTrue();
        assertThat(queue.tryReserveFastPath(zone, 0, "a")).isFalse();
        assertThat(liveHolds()).isEqualTo(2);
        now.addAndGet(LoginQueue.TAKEN_GRACE.toMillis());
        assertThat(liveHolds()).as("按到期分数算，不靠整键 TTL").isZero();
        assertThat(queue.tryReserveFastPath(zone, 1, "c")).isTrue();
    }

    @Test
    void 放行按预算减占位_取走后占位再留一会_放行槽超时没取就过期() throws Exception {
        String a = enqueue("a");
        String b = enqueue("b");
        String c = enqueue("c");
        queue.holdReconnectSlot(zone, 42);

        assertThat(queue.dispatch(zone, 2, 50, GATE)).as("预算 2 − 占位 1 = 空位 1").isEqualTo(new LoginQueue.Dispatched(1, 0));
        assertThat(liveHolds()).isEqualTo(2);
        assertThat(queue.lookup(zone, b)).isEqualTo(new LoginQueue.Waiting(0, 2));
        assertThat(queue.dispatch(zone, 2, 50, GATE)).as("空位用完").isEqualTo(new LoginQueue.Dispatched(0, 0));

        assertThat(queue.lookup(zone, a)).isEqualTo(
                new LoginQueue.Admitted(GATE, START + 1, GateTokenIssuer.ticketAccountDigest("a")));
        assertThat(redis.getScoredSortedSet(REDIS_KEYS.loginQueueAdmitted(zone), StringCodec.INSTANCE).getScore(a))
                .as("取走后占位还在（等 gate 发布人数）")
                .isEqualTo((double) (now.get() + LoginQueue.TAKEN_GRACE.toMillis()));

        assertThat(queue.dispatch(zone, 10, 1, GATE)).as("每次至多 max 个").isEqualTo(new LoginQueue.Dispatched(1, 0));
        Thread.sleep(400);
        assertThat(queue.lookup(zone, b)).as("放行槽过期没取").isInstanceOf(LoginQueue.Expired.class);
        assertThat(queue.lookup(zone, "a-unknown")).as("不认识的排队号").isInstanceOf(LoginQueue.Expired.class);
        assertThat(queue.lookup(zone, c)).isEqualTo(new LoginQueue.Waiting(0, 1));
    }

    @Test
    void 取走的应答丢了_窗口内再来还给同一个放行槽_截止不顺延() {
        String a = enqueue("a");
        assertThat(queue.dispatch(zone, 10, 50, GATE).admitted()).isEqualTo(1);
        assertThat(queue.enqueue(zone, "a").rank()).as("已放行还没来取：不重新排，名次 0").isZero();
        assertThat(queue.queueLength(zone)).isZero();
        LoginQueue.Lookup taken = queue.lookup(zone, a);
        assertThat(taken).isInstanceOf(LoginQueue.Admitted.class);

        now.addAndGet(LoginQueue.TAKEN_GRACE.toMillis() - 1);
        assertThat(queue.lookup(zone, a)).isEqualTo(taken);
        assertThat(liveHolds()).as("重取时占位也从现在起再留一会").isEqualTo(1);
        now.incrementAndGet();
        assertThat(queue.lookup(zone, a)).as("截止从第一次取走算起").isInstanceOf(LoginQueue.Expired.class);

        assertThat(queue.enqueue(zone, "a")).as("上一轮结束了，从队尾重新排").isEqualTo(new LoginQueue.Enqueued(a, 0, 1));
        assertThat(queue.lookup(zone, a)).isEqualTo(new LoginQueue.Waiting(0, 1));
    }

    @Test
    void 元数据已过期的清掉不占空位_后面的活人同一段里照样放() {
        String dead = enqueue("dead");
        String a = enqueue("a");
        String b = enqueue("b");
        redis.getKeys().delete(REDIS_KEYS.loginQueueMeta(zone, dead));
        assertThat(queue.lookup(zone, dead)).isInstanceOf(LoginQueue.Expired.class);

        assertThat(queue.dispatch(zone, 1, 50, GATE)).isEqualTo(new LoginQueue.Dispatched(1, 1));
        assertThat(liveHolds()).isEqualTo(1);
        assertThat(redis.getBucket(REDIS_KEYS.loginQueueAdmit(zone, dead)).isExists()).isFalse();
        assertThat(queue.lookup(zone, a)).isInstanceOf(LoginQueue.Admitted.class);
        assertThat(queue.lookup(zone, b)).isEqualTo(new LoginQueue.Waiting(0, 1));
    }

    @Test
    void 放行出错时条目原样留在队列() {
        enqueue("a");
        enqueue("b");
        redis.getBucket(REDIS_KEYS.loginQueueAdmitted(zone), StringCodec.INSTANCE).set("not a zset");
        assertThatThrownBy(() -> queue.dispatch(zone, 10, 50, GATE)).isInstanceOf(RuntimeException.class);
        assertThat(queue.queueLength(zone)).isEqualTo(2);
        redis.getKeys().delete(REDIS_KEYS.loginQueueAdmitted(zone));
        assertThat(queue.dispatch(zone, 10, 50, GATE)).isEqualTo(new LoginQueue.Dispatched(2, 0));
    }

    @Test
    void 排队中的轮询续上空闲有效期_入队不把续过的压短() {
        String a = enqueue("a");
        String[] keys = {REDIS_KEYS.loginQueue(zone), REDIS_KEYS.loginQueueMeta(zone, a)};
        for (String key : keys) {
            assertThat(redis.getBucket(key, StringCodec.INSTANCE).expire(Duration.ofMinutes(1))).isTrue();
        }
        assertThat(queue.lookup(zone, a)).isEqualTo(new LoginQueue.Waiting(0, 1));
        for (String key : keys) {
            assertThat(ttl(key)).as(key).isGreaterThan(ENTRY_TTL.toMillis());
        }
        queue.enqueue(zone, "a");
        for (String key : keys) {
            assertThat(ttl(key)).as(key).isGreaterThan(ENTRY_TTL.toMillis());
        }
    }
}
