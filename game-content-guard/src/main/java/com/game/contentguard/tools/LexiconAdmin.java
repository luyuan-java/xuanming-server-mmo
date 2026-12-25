package com.game.contentguard.tools;

import com.game.contentguard.lexstore.LexiconStore;
import com.game.contentguard.lexstore.LexiconStore.Pointer;
import com.game.contentguard.lexstore.LexiconStore.Published;
import com.game.contentguard.textnorm.TextNorm;
import com.game.contentguard.wordlist.Lexicon;
import com.game.contentguard.wordlist.MatchMode;
import com.game.contentguard.wordlist.WordCategory;
import com.game.contentguard.wordlist.WordMatcher;
import com.game.contentguard.wordlist.WordMatcher.CompileReport;
import com.game.discovery.RedisKeys;
import com.game.discovery.RedisProperties;
import com.game.discovery.namespace.GameNamespaceBinder;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import org.redisson.Redisson;
import org.redisson.config.Config;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.StandardEnvironment;

/**
 * 内容安全词库的发布工具（同 mmorpg {@code go/content_guard/cmd/lexicon}）。词库放在 Redis，不进 git，原件由运营保管；
 * 本工具直接读写 Redis，权限就是 Redis 的权限，服务本身没有发布接口。发布后各副本几秒内自动换上，不用重启。
 *
 * <p>Redis 地址、口令、库号与部署命名空间取自与服务进程相同的环境变量（{@code GAME_REDIS_ADDRESS}、{@code GAME_REDIS_PASSWORD}、
 * {@code GAME_REDIS_DATABASE}、{@code GAME_NAMESPACE}），所以在 content-guard 的容器里可以直接跑：
 * <pre>
 * java -cp '/app/app.jar:/app/lib/*' com.game.contentguard.tools.LexiconAdmin show
 * # 本机（已打包）：
 * java -cp game-content-guard/target/game-content-guard-0.1.0-SNAPSHOT.jar -Dloader.main=com.game.contentguard.tools.LexiconAdmin \
 *      org.springframework.boot.loader.launch.PropertiesLauncher publish --by 张三 --deny politics=politics.txt --allow allow.txt
 * </pre>
 * 输出只有条数、版本与校验和，不打词。退出码 0 成功、1 失败、2 参数不对。
 */
public final class LexiconAdmin {

    static final String USAGE = """
            usage: LexiconAdmin <command> [options]
              publish  --by <publisher> --deny <category>=<file> [--deny ...] [--allow <file> ...] [--dry-run]
              add      --by <publisher> --word <word> --category <category> [--mode sub|token|prefix]
              add      --by <publisher> --word <word> --allow-list
              remove   --by <publisher> --word <word> [--allow-list]
              rollback --by <publisher> --to <version>
              show
            categories: politics, porn, abuse, ad, impersonation, other
            word files are UTF-8, one word per line; blank lines and lines starting with # are ignored;
            a deny word may be followed by a tab and a match mode
            """;

    /** 每个子命令认的参数：值为真的后面跟一个值，为假的是开关。 */
    private static final Map<String, Map<String, Boolean>> COMMANDS = Map.of(
            "publish", Map.of("--by", true, "--deny", true, "--allow", true, "--dry-run", false),
            "add", Map.of("--by", true, "--word", true, "--category", true, "--mode", true, "--allow-list", false),
            "remove", Map.of("--by", true, "--word", true, "--allow-list", false),
            "rollback", Map.of("--by", true, "--to", true),
            "show", Map.of());
    private static final Set<String> REPEATABLE = Set.of("--deny", "--allow");

    /** 参数不对（退出码 2），与执行失败（退出码 1）分开。 */
    private static final class UsageException extends RuntimeException {

        private static final long serialVersionUID = 1L;

        UsageException(String message) {
            super(message);
        }
    }

    private record Options(String command, Map<String, List<String>> values) {

        static Options parse(List<String> args) {
            Map<String, Boolean> known = args.isEmpty() ? null : COMMANDS.get(args.getFirst());
            if (known == null) {
                throw new UsageException("a command is required");
            }
            Map<String, List<String>> values = new HashMap<>();
            for (int i = 1; i < args.size(); i++) {
                String name = args.get(i);
                Boolean takesValue = known.get(name);
                if (takesValue == null) {
                    throw new UsageException("unknown option for " + args.getFirst() + ": " + name);
                }
                if (takesValue && i + 1 == args.size()) {
                    throw new UsageException(name + " needs a value");
                }
                List<String> seen = values.computeIfAbsent(name, ignored -> new ArrayList<>());
                seen.add(takesValue ? args.get(++i) : "");
                if (seen.size() > 1 && !REPEATABLE.contains(name)) {
                    throw new UsageException(name + " is given twice");
                }
            }
            return new Options(args.getFirst(), values);
        }

        boolean has(String name) {
            return values.containsKey(name);
        }

        List<String> all(String name) {
            return values.getOrDefault(name, List.of());
        }

        String required(String name) {
            List<String> found = all(name);
            if (found.isEmpty() || found.getFirst().isBlank()) {
                throw new UsageException(name + " is required");
            }
            return found.getFirst();
        }
    }

    private final LexiconStore store;
    private final PrintStream out;

    private LexiconAdmin(LexiconStore store, PrintStream out) {
        this.store = store;
        this.out = out;
    }

    public static void main(String[] args) {
        // 不起 Spring 就没有人配日志级别，logback 缺省的 DEBUG 会把 Redis 命令的参数打出来
        ((ch.qos.logback.classic.Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME))
                .setLevel(ch.qos.logback.classic.Level.WARN);
        System.exit(run(Arrays.asList(args), LexiconAdmin::connect, System.out, System.err));
    }

    static int run(List<String> args, Supplier<LexiconStore> connect, PrintStream out, PrintStream err) {
        try {
            Options options = Options.parse(args);
            // 参数与词文件先看完再连 Redis：写错了不碰线上
            switch (options.command()) {
                case "publish" -> {
                    Lexicon lexicon = readFiles(options);
                    if (options.has("--dry-run")) {
                        encode(normalized(lexicon), out);
                        return 0;
                    }
                    String by = options.required("--by");
                    LexiconAdmin admin = new LexiconAdmin(connect.get(), out);
                    admin.publish(admin.store.published(), lexicon, by);
                }
                case "add" -> {
                    String by = options.required("--by");
                    String word = word(options);
                    Lexicon.Entry entry = options.has("--allow-list") ? null
                            : new Lexicon.Entry(word, category(options.required("--category")), mode(options, word));
                    new LexiconAdmin(connect.get(), out).add(by, word, entry);
                }
                case "remove" -> {
                    String by = options.required("--by");
                    new LexiconAdmin(connect.get(), out).remove(by, word(options), options.has("--allow-list"));
                }
                case "rollback" -> {
                    String by = options.required("--by");
                    long version = version(options.required("--to"));
                    new LexiconAdmin(connect.get(), out).rollback(by, version);
                }
                default -> new LexiconAdmin(connect.get(), out).show();
            }
            return 0;
        } catch (UsageException e) {
            err.println(e.getMessage());
            err.print(USAGE);
            return 2;
        } catch (IOException | RuntimeException e) {
            err.println("failed: " + e);
            return 1;
        }
    }

    /** @param entry 拒绝词；null = 加进白名单 */
    private void add(String by, String word, Lexicon.Entry entry) {
        Published base = store.published();
        Lexicon current = read(base);
        List<Lexicon.Entry> deny = new ArrayList<>(current.deny());
        List<String> allow = new ArrayList<>(current.allow());
        if (entry == null) {
            allow.add(word);
        } else {
            deny.add(entry);
        }
        publish(base, new Lexicon(deny, allow), by);
    }

    /** 按折叠后的写法比：全半角、大小写、繁简不同的写法算同一个词。 */
    private void remove(String by, String word, boolean fromAllowList) {
        int[] folded = TextNorm.foldWord(word);
        if (folded.length == 0) {
            throw new IllegalArgumentException("the word is empty after folding");
        }
        Published base = store.published();
        Lexicon current = read(base);
        Lexicon kept = fromAllowList
                ? new Lexicon(current.deny(), current.allow().stream().filter(w -> !Arrays.equals(TextNorm.foldWord(w), folded)).toList())
                : new Lexicon(current.deny().stream().filter(e -> !Arrays.equals(TextNorm.foldWord(e.word()), folded)).toList(), current.allow());
        int removed = size(current) - size(kept);
        if (removed == 0) {
            throw new IllegalArgumentException("the word is not in the published lexicon (built-in words cannot be removed)");
        }
        out.println("removing entries: " + removed);
        publish(base, kept, by);
    }

    private void rollback(String by, long version) {
        Published base = store.published();
        publish(base, Lexicon.parse(store.retainedText(version)), by);
    }

    private void show() {
        Published published = store.published();
        out.println("versions with text: " + published.versions());
        Optional<Pointer> current = published.pointer();
        if (current.isEmpty()) {
            out.println("current: none, nothing has been published");
            return;
        }
        Pointer pointer = current.get();
        Lexicon lexicon = Lexicon.parse(store.text(pointer));
        out.printf("current: version=%d deny=%d allow=%d bytes=%d sha256=%s%n", pointer.version(), lexicon.deny().size(),
                lexicon.allow().size(), pointer.bytes(), pointer.sha256());
        out.printf("published_by=%s published_at=%s%n", pointer.updatedBy(), Instant.ofEpochMilli(pointer.updatedMs()));
    }

    /** 还没发布过时从空词库改起：第一次加词就等于第一次发布。 */
    private Lexicon read(Published base) {
        return base.pointer().map(pointer -> Lexicon.parse(store.text(pointer))).orElseGet(Lexicon::empty);
    }

    private void publish(Published base, Lexicon lexicon, String by) {
        Lexicon normalized = normalized(lexicon);
        Pointer pointer = store.publish(base, encode(normalized, out), size(normalized), by, System.currentTimeMillis());
        out.printf("published version=%d bytes=%d sha256=%s%n", pointer.version(), pointer.bytes(), pointer.sha256());
    }

    /** 排好序、去掉完全相同的条目：同一份词不管按什么次序给，正文都一样。 */
    private static Lexicon normalized(Lexicon lexicon) {
        return new Lexicon(
                lexicon.deny().stream().sorted(Comparator.comparing(Lexicon.Entry::category).thenComparing(Lexicon.Entry::word)).distinct().toList(),
                lexicon.allow().stream().sorted().distinct().toList());
    }

    /** 写成正文并编译一遍打印统计：在发布之前发现问题，服务加载时会自己再编译。 */
    private static byte[] encode(Lexicon lexicon, PrintStream out) {
        byte[] text = lexicon.marshal();
        CompileReport report = WordMatcher.compile(lexicon).report();
        out.printf("lexicon: deny=%d allow=%d bytes=%d (compiled deny_words=%d including built-in, allow_words=%d, dropped=%d, duplicates=%d)%n",
                lexicon.deny().size(), lexicon.allow().size(), text.length, report.denyWords(), report.allowWords(),
                report.dropped(), report.duplicates());
        return text;
    }

    private static int size(Lexicon lexicon) {
        return lexicon.deny().size() + lexicon.allow().size();
    }

    private static Lexicon readFiles(Options options) throws IOException {
        List<Lexicon.Entry> deny = new ArrayList<>();
        for (String spec : options.all("--deny")) {
            int separator = spec.indexOf('=');
            if (separator < 0) {
                throw new UsageException("--deny needs <category>=<file>");
            }
            WordCategory category = category(spec.substring(0, separator));
            deny.addAll(readWords(Path.of(spec.substring(separator + 1)), line -> {
                int tab = line.indexOf('\t');
                String word = (tab < 0 ? line : line.substring(0, tab)).strip();
                Lexicon.validateWord(word);
                MatchMode mode = tab < 0 ? MatchMode.defaultFor(word) : MatchMode.parse(line.substring(tab + 1).strip());
                if (mode == null) {
                    throw new IllegalArgumentException("unknown match mode");
                }
                return new Lexicon.Entry(word, category, mode);
            }));
        }
        if (deny.isEmpty()) {
            throw new UsageException("nothing to publish: give at least one --deny <category>=<file> with words in it");
        }
        List<String> allow = new ArrayList<>();
        for (String file : options.all("--allow")) {
            allow.addAll(readWords(Path.of(file), line -> {
                String word = line.strip();
                Lexicon.validateWord(word);
                return word;
            }));
        }
        return new Lexicon(deny, allow);
    }

    /** 空行与 # 开头的行忽略。报错只带文件名与行号，不带那一行的内容。 */
    private static <T> List<T> readWords(Path file, java.util.function.Function<String, T> parse) throws IOException {
        String content = Files.readString(file, StandardCharsets.UTF_8);
        String[] lines = (content.startsWith("\uFEFF") ? content.substring(1) : content).split("\n", -1);
        List<T> words = new ArrayList<>();
        for (int i = 0; i < lines.length; i++) {
            if (lines[i].isBlank() || lines[i].stripLeading().startsWith("#")) {
                continue;
            }
            try {
                words.add(parse.apply(lines[i].stripTrailing()));
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException(file + ":" + (i + 1) + ": " + e.getMessage());
            }
        }
        return words;
    }

    private static String word(Options options) {
        String word = options.required("--word");
        Lexicon.validateWord(word);
        return word;
    }

    private static WordCategory category(String name) {
        WordCategory category = WordCategory.parse(name);
        if (category == null) {
            throw new UsageException("unknown category: " + name);
        }
        return category;
    }

    private static MatchMode mode(Options options, String word) {
        if (!options.has("--mode")) {
            return MatchMode.defaultFor(word);
        }
        MatchMode mode = MatchMode.parse(options.required("--mode"));
        if (mode == null) {
            throw new UsageException("--mode must be sub, token or prefix");
        }
        return mode;
    }

    private static long version(String value) {
        try {
            long version = Long.parseLong(value);
            if (version > 0) {
                return version;
            }
        } catch (NumberFormatException e) {
            // 与非正数同样回参数不对
        }
        throw new UsageException("--to must be a positive version number");
    }

    /** 地址、口令、库号与命名空间都按服务进程同口径绑定，并先打印出来：连错环境在写之前就看得见。 */
    private static LexiconStore connect() {
        GameNamespaceBinder.Bound bound = GameNamespaceBinder.bind(System.getProperties(), System.getenv());
        RedisProperties redis = Binder.get(new StandardEnvironment()).bindOrCreate("game.redis", Bindable.of(RedisProperties.class));
        RedisKeys keys = new RedisKeys(bound.namespace());
        System.err.printf("redis=%s database=%d key=%s%n", redis.address(), redis.database(), keys.contentGuardLexicon());
        Config config = new Config();
        config.useSingleServer().setAddress(redis.address()).setDatabase(redis.database()).setPassword(redis.password())
                .setConnectionMinimumIdleSize(1).setConnectionPoolSize(2)
                .setSubscriptionConnectionMinimumIdleSize(1).setSubscriptionConnectionPoolSize(1)
                .setConnectTimeout(5_000).setTimeout(60_000).setRetryAttempts(0);
        return new LexiconStore(Redisson.create(config), keys);
    }
}
