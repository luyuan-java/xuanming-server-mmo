package com.game.contentguard.tools;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.contentguard.lexstore.FakeLexiconRedis;
import com.game.contentguard.lexstore.LexiconStore;
import com.game.contentguard.wordlist.Lexicon;
import com.game.contentguard.wordlist.Lexicon.Entry;
import com.game.contentguard.wordlist.MatchMode;
import com.game.contentguard.wordlist.WordCategory;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 发布工具从参数到写进存储：发布、加词、删词、回滚、查看；写错参数不碰存储，输出里没有词。 */
class LexiconAdminTest {

    @TempDir
    Path dir;

    private final LexiconStore store = new FakeLexiconRedis().store();
    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final ByteArrayOutputStream err = new ByteArrayOutputStream();

    private int run(String... args) {
        return LexiconAdmin.run(List.of(args), () -> store, new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));
    }

    private String file(String name, String content) throws IOException {
        return Files.writeString(dir.resolve(name), content).toString();
    }

    private Lexicon published() {
        return Lexicon.parse(store.text(store.current().orElseThrow()));
    }

    private String printed() {
        return out.toString(StandardCharsets.UTF_8) + err.toString(StandardCharsets.UTF_8);
    }

    @Test
    void 发布词文件_忽略空行与注释_默认模式与指定模式_排好序() throws IOException {
        String ads = file("ad.txt", "\uFEFF# 注释\n\n低价代练  \r\nabc\n九五折\ttoken\n低价代练\n");
        String other = file("other.txt", "不许说\n");
        String allow = file("allow.txt", "# 白名单\n代练师傅\n");

        assertThat(run("publish", "--by", "张三", "--deny", "other=" + other, "--deny", "ad=" + ads, "--allow", allow)).isZero();

        assertThat(published()).isEqualTo(new Lexicon(List.of(
                new Entry("abc", WordCategory.AD, MatchMode.TOKEN),
                new Entry("九五折", WordCategory.AD, MatchMode.TOKEN),
                new Entry("低价代练", WordCategory.AD, MatchMode.SUB),
                new Entry("不许说", WordCategory.OTHER, MatchMode.SUB)), List.of("代练师傅")));
        assertThat(store.current().orElseThrow().updatedBy()).isEqualTo("张三");
        assertThat(store.current().orElseThrow().entries()).isEqualTo(5);
        assertThat(printed()).contains("published version=1").doesNotContain("代练", "九五折", "不许说");
    }

    @Test
    void 加词删词都在现有版本上改_删词按折叠后的写法认() {
        assertThat(run("add", "--by", "张三", "--word", "發財", "--category", "ad")).isZero();
        assertThat(run("add", "--by", "张三", "--word", "臭豆腐", "--allow-list")).isZero();
        assertThat(published()).isEqualTo(new Lexicon(List.of(new Entry("發財", WordCategory.AD, MatchMode.SUB)), List.of("臭豆腐")));

        assertThat(run("remove", "--by", "张三", "--word", "发财")).isZero();
        assertThat(published()).isEqualTo(new Lexicon(List.of(), List.of("臭豆腐")));
        assertThat(store.current().orElseThrow().version()).isEqualTo(3);

        assertThat(run("remove", "--by", "张三", "--word", "臭豆腐")).as("白名单里的词要带 --allow-list 才删").isEqualTo(1);
        assertThat(run("remove", "--by", "张三", "--word", "臭豆腐", "--allow-list")).isZero();
        assertThat(published()).isEqualTo(Lexicon.empty());
        assertThat(printed()).doesNotContain("發財", "发财", "臭豆腐");
    }

    @Test
    void 回滚把旧版本重新发布成新版本() {
        run("add", "--by", "张三", "--word", "第一版的词", "--category", "other");
        run("add", "--by", "张三", "--word", "第二版的词", "--category", "other");

        assertThat(run("rollback", "--by", "李四", "--to", "1")).isZero();

        assertThat(store.current().orElseThrow().version()).isEqualTo(3);
        assertThat(store.current().orElseThrow().updatedBy()).isEqualTo("李四");
        assertThat(published().deny()).extracting(Entry::word).containsExactly("第一版的词");
        assertThat(run("rollback", "--by", "李四", "--to", "9")).as("没有正文的版本回滚不了").isEqualTo(1);
    }

    @Test
    void 查看现状_没发布过也能看() {
        assertThat(run("show")).isZero();
        assertThat(printed()).contains("nothing has been published");

        run("add", "--by", "张三", "--word", "不许说", "--category", "other");
        out.reset();
        assertThat(run("show")).isZero();
        assertThat(printed()).contains("versions with text: [1]", "version=1 deny=1 allow=0", "published_by=张三").doesNotContain("不许说");
    }

    @Test
    void 参数不对回二_不连存储() throws IOException {
        String words = file("ad.txt", "低价代练\n");
        String empty = file("empty.txt", "# 只有注释\n");
        for (String[] args : new String[][] {
                {}, {"deploy"}, {"publish", "--deny", "ad=" + words}, {"publish", "--by", " ", "--deny", "ad=" + words},
                {"publish", "--by", "张三"}, {"publish", "--by", "张三", "--deny", "ad=" + empty},
                {"publish", "--by", "张三", "--deny", "nope=" + words}, {"publish", "--by", "张三", "--deny", words},
                {"add", "--by", "张三", "--word", "词"}, {"add", "--by", "张三", "--word", "词", "--category", "ad", "--mode", "x"},
                {"rollback", "--by", "张三", "--to", "0"}, {"rollback", "--by", "张三", "--to", "abc"}, {"rollback", "--by", "张三", "--to"},
                {"show", "--by", "张三"}, {"remove", "--by", "张三", "--by", "李四", "--word", "词"}}) {
            assertThat(LexiconAdmin.run(List.of(args), () -> {
                throw new AssertionError("must not connect");
            }, new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8)))
                    .as(String.join(" ", args)).isEqualTo(2);
        }
        assertThat(err.toString(StandardCharsets.UTF_8)).contains("usage: LexiconAdmin");
    }

    @Test
    void 词文件有错只报文件与行号_不打那个词() throws IOException {
        String bad = file("ad.txt", "低价代练\n九五折\tnope\n");

        assertThat(run("publish", "--by", "张三", "--deny", "ad=" + bad)).isEqualTo(1);

        assertThat(printed()).contains("ad.txt:2").doesNotContain("九五折", "低价代练");
        assertThat(store.current()).isEmpty();
    }

    @Test
    void 演练只编译打印_不写存储() throws IOException {
        assertThat(run("publish", "--deny", "ad=" + file("ad.txt", "低价代练\n"), "--dry-run")).isZero();
        assertThat(printed()).contains("deny=1 allow=0");
        assertThat(store.current()).isEmpty();
    }
}
