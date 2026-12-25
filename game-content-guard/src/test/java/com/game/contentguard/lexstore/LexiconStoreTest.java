package com.game.contentguard.lexstore;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.game.contentguard.lexstore.LexiconStore.CorruptLexiconException;
import com.game.contentguard.lexstore.LexiconStore.Pointer;
import com.game.contentguard.lexstore.LexiconStore.Published;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

/** 词库的版本号、校验与并发发布。脚本本身（一次写完、重发、清旧版本）见 {@link LexiconStoreIntegrationTest}。 */
class LexiconStoreTest {

    private static final byte[] TEXT = "#content_guard_lexicon 1\nD\tad\tsub\t加微信\n".getBytes(StandardCharsets.UTF_8);

    private final FakeLexiconRedis redis = new FakeLexiconRedis();
    private final LexiconStore store = redis.store();

    private Pointer publish(byte[] text) {
        return store.publish(store.published(), text, 1, "张三", 1_700_000_000_000L);
    }

    @Test
    void 没发布过是空的_第一次发布是版本一_读回来逐字节相同() {
        assertThat(store.current()).isEmpty();

        Pointer published = publish(TEXT);

        assertThat(published.version()).isEqualTo(1);
        assertThat(store.current()).contains(published);
        assertThat(store.text(published)).isEqualTo(TEXT);
    }

    @Test
    void 只留最近三版_更早的正文清掉_留着的能取回来() {
        for (int i = 1; i <= 5; i++) {
            publish(("#content_guard_lexicon 1\nD\tad\tsub\t词" + i + "\n").getBytes(StandardCharsets.UTF_8));
        }

        assertThat(store.published().versions()).containsExactly(3L, 4L, 5L);
        assertThat(new String(store.retainedText(3), StandardCharsets.UTF_8)).contains("词3");
        assertThatThrownBy(() -> store.retainedText(2)).isInstanceOf(CorruptLexiconException.class).hasMessageContaining("version 2");
    }

    @Test
    void 读到现状之后别人先发布了_这次什么都不写() {
        Published stale = store.published();
        Pointer other = publish(TEXT);

        assertThatThrownBy(() -> store.publish(stale, TEXT, 1, "李四", 1L))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("another publisher");

        assertThat(store.current()).contains(other);
        assertThat(store.published().versions()).containsExactly(1L);
    }

    @Test
    void 正文与登记的校验和不符就报坏_不当成没有词库() {
        Pointer published = publish(TEXT);
        redis.fields.put("text:1", FakeLexiconRedis.gzip("#content_guard_lexicon 1\n".getBytes(StandardCharsets.UTF_8)));
        assertThatThrownBy(() -> store.text(published)).isInstanceOf(CorruptLexiconException.class).hasMessageContaining("checksum");

        redis.fields.put("text:1", new byte[] {1, 2, 3});
        assertThatThrownBy(() -> store.text(published)).isInstanceOf(CorruptLexiconException.class);

        redis.fields.remove("text:1");
        assertThatThrownBy(() -> store.text(published)).isInstanceOf(CorruptLexiconException.class);
    }

    @Test
    void 登记信息坏了读的一方报错_重新发布就能修好_版本号不倒退() {
        publish(TEXT);
        publish(TEXT);
        redis.fields.put("current", "{not json".getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(store::current).isInstanceOf(CorruptLexiconException.class);

        Pointer repaired = publish(TEXT);

        assertThat(repaired.version()).isEqualTo(3);
        assertThat(store.current()).contains(repaired);
    }

    @Test
    void 登记信息的版本或大小越界也算坏() {
        for (String json : List.of("{\"version\":0,\"sha256\":\"ab\",\"bytes\":1}", "{\"version\":1,\"sha256\":\"ab\",\"bytes\":0}",
                "{\"version\":1,\"bytes\":1}", "null")) {
            redis.fields.put("current", json.getBytes(StandardCharsets.UTF_8));
            assertThatThrownBy(store::current).as(json).isInstanceOf(CorruptLexiconException.class);
        }
    }

    @Test
    void 空正文不发布() {
        assertThatThrownBy(() -> publish(new byte[0])).isInstanceOf(IllegalArgumentException.class);
        assertThat(store.current()).isEmpty();
    }
}
