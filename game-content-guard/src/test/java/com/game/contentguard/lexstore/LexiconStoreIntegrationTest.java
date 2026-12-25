package com.game.contentguard.lexstore;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.game.common.GameNamespace;
import com.game.contentguard.lexstore.LexiconStore.Pointer;
import com.game.contentguard.lexstore.LexiconStore.Published;
import com.game.discovery.RedisKeys;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.redisson.Redisson;
import org.redisson.api.RScript;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.ByteArrayCodec;
import org.redisson.config.Config;

/** 连真 Redis（{@code -Dgame.it.redis=...}，缺省跳过）：发布脚本与字段编码，工具写的服务读得出来。 */
@EnabledIfSystemProperty(named = "game.it.redis", matches = ".+")
class LexiconStoreIntegrationTest {

    private final RedisKeys keys = new RedisKeys(GameNamespace.of("lex" + UUID.randomUUID().toString().replace("-", "").substring(0, 20)));
    private RedissonClient redis;
    private LexiconStore store;

    @BeforeEach
    void setUp() {
        Config config = new Config();
        config.useSingleServer().setAddress(System.getProperty("game.it.redis")).setDatabase(13);
        redis = Redisson.create(config);
        store = new LexiconStore(redis, keys);
    }

    @AfterEach
    void tearDown() {
        redis.getKeys().delete(keys.contentGuardLexicon());
        redis.shutdown();
    }

    private static byte[] text(String word) {
        return ("#content_guard_lexicon 1\nD\tad\tsub\t" + word + "\n").getBytes(StandardCharsets.UTF_8);
    }

    private Pointer publish(String word) {
        return store.publish(store.published(), text(word), 1, "张三", System.currentTimeMillis());
    }

    @Test
    void 发布_读回_只留三版_回滚用的正文还在() {
        assertThat(store.current()).isEmpty();
        assertThat(publish("词一").version()).isEqualTo(1);
        publish("词二");
        publish("词三");
        Pointer latest = publish("词四");

        assertThat(store.current()).contains(latest);
        assertThat(store.text(latest)).isEqualTo(text("词四"));
        assertThat(store.published().versions()).containsExactly(2L, 3L, 4L);
        assertThat(store.retainedText(2)).isEqualTo(text("词二"));
    }

    @Test
    void 两个人同时发布_后到的那个什么都不写() {
        publish("词一");
        Published seen = store.published();
        Pointer first = store.publish(seen, text("词二"), 1, "张三", 1L);

        assertThatThrownBy(() -> store.publish(seen, text("词三"), 1, "李四", 2L)).isInstanceOf(IllegalStateException.class);

        assertThat(store.current()).contains(first);
        assertThat(store.text(first)).isEqualTo(text("词二"));
    }

    @Test
    void 同一条发布命令被重发一次_算成功且不多出版本() {
        Object[] argv = {new byte[0], "{\"version\":1}".getBytes(StandardCharsets.UTF_8),
                "text:1".getBytes(StandardCharsets.UTF_8), new byte[] {1}};
        for (int i = 0; i < 2; i++) {
            Long written = redis.getScript(ByteArrayCodec.INSTANCE).<Long>eval(RScript.Mode.READ_WRITE, LexiconStore.PUBLISH,
                    RScript.ReturnType.INTEGER, List.of(keys.contentGuardLexicon()), argv);
            assertThat(written).isEqualTo(1L);
        }
        assertThat(store.published().versions()).containsExactly(1L);
    }
}
