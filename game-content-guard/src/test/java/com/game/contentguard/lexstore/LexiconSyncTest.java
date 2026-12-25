package com.game.contentguard.lexstore;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.contentguard.engine.ContentGuardEngine;
import com.game.contentguard.engine.ContentGuardEngine.SceneClass;
import com.game.contentguard.engine.ContentGuardEngine.Verdict;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/** 词库热更新：版本一变就换上；任何一种失败都继续用现有词库、记一次对应原因。 */
class LexiconSyncTest {

    private final FakeLexiconRedis redis = new FakeLexiconRedis();
    private final LexiconStore store = redis.store();
    private final ContentGuardEngine engine = new ContentGuardEngine();
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final AtomicLong nanos = new AtomicLong(1);
    private final LexiconSync sync = new LexiconSync(store, engine, meters, nanos::get);

    private void publish(String word) {
        store.publish(store.published(), ("#content_guard_lexicon 1\nD\tad\tsub\t" + word + "\nA\t甲乙\n").getBytes(StandardCharsets.UTF_8),
                2, "张三", 1L);
    }

    private Verdict check(String text) {
        return engine.check(SceneClass.CHAT, text).verdict();
    }

    private double failures(String reason) {
        return meters.get("game.content.guard.lexicon.load.failures").tag("reason", reason).counter().count();
    }

    @Test
    void 发布之后下一次同步就生效_版本与词数看得见() {
        sync.syncOnce();
        assertThat(engine.current().version()).as("没发布过只有内置词").isZero();
        assertThat(check("苹果香蕉")).isEqualTo(Verdict.PASS);

        publish("苹果香蕉");
        sync.syncOnce();
        assertThat(check("苹果香蕉")).isEqualTo(Verdict.REJECT);

        publish("明天下雨");
        sync.syncOnce();
        assertThat(check("明天下雨")).isEqualTo(Verdict.REJECT);
        assertThat(check("苹果香蕉")).as("旧版本整份换掉").isEqualTo(Verdict.PASS);
        assertThat(meters.get("game.content.guard.lexicon.version").gauge().value()).isEqualTo(2);
        assertThat(meters.get("game.content.guard.lexicon.words").tag("kind", "allow").gauge().value()).isEqualTo(1);
        assertThat(meters.get("game.content.guard.lexicon.words").tag("kind", "deny").gauge().value()).isGreaterThan(1);
        assertThat(meters.get("game.content.guard.lexicon.loaded.timestamp").gauge().value()).isPositive();
    }

    @Test
    void 版本没变不重新编译() {
        publish("苹果香蕉");
        sync.syncOnce();
        var loaded = engine.current();
        sync.syncOnce();
        assertThat(engine.current()).isSameAs(loaded);
    }

    @Test
    void Redis读不到时继续用现有词库_恢复后跟上() {
        publish("苹果香蕉");
        sync.syncOnce();

        redis.readFailure = new IllegalStateException("redis is down");
        sync.syncOnce();
        sync.syncOnce();
        assertThat(check("苹果香蕉")).isEqualTo(Verdict.REJECT);
        assertThat(failures(LexiconSync.REDIS)).isEqualTo(2);

        redis.readFailure = null;
        publish("明天下雨");
        sync.syncOnce();
        assertThat(check("明天下雨")).isEqualTo(Verdict.REJECT);
    }

    @Test
    void 登记信息被删掉不退回只有内置词() {
        publish("苹果香蕉");
        sync.syncOnce();
        redis.fields.clear();
        sync.syncOnce();
        assertThat(check("苹果香蕉")).isEqualTo(Verdict.REJECT);
    }

    @Test
    void 正文对不上校验和_保持旧词库并记坏数据() {
        publish("苹果香蕉");
        sync.syncOnce();
        publish("明天下雨");
        redis.fields.put("text:2", redis.fields.get("text:1"));

        sync.syncOnce();

        assertThat(engine.current().version()).isEqualTo(1);
        assertThat(failures(LexiconSync.CORRUPT)).isEqualTo(1);
    }

    @Test
    void 解析不过的那一版五分钟内不反复试_发布了新的一版马上跟上() {
        store.publish(store.published(), "not a lexicon".getBytes(StandardCharsets.UTF_8), 0, "张三", 1L);

        sync.syncOnce();
        nanos.addAndGet(LexiconSync.REAPPLY_INTERVAL.toNanos() - 1);
        sync.syncOnce();
        assertThat(failures(LexiconSync.APPLY)).isEqualTo(1);
        nanos.addAndGet(1);
        sync.syncOnce();
        assertThat(failures(LexiconSync.APPLY)).isEqualTo(2);

        publish("苹果香蕉");
        sync.syncOnce();
        assertThat(check("苹果香蕉")).isEqualTo(Verdict.REJECT);
    }

    @Test
    void 启动时先同步读一次_读不到也能起来() {
        publish("苹果香蕉");
        try (LexiconSync started = new LexiconSync(store, engine, new SimpleMeterRegistry())) {
            started.start();
            assertThat(check("苹果香蕉")).as("返回之前已经换上").isEqualTo(Verdict.REJECT);
        }

        redis.readFailure = new IllegalStateException("redis is down");
        try (LexiconSync started = new LexiconSync(store, new ContentGuardEngine(), new SimpleMeterRegistry())) {
            started.start();
        }
    }
}
