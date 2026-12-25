package com.game.contentguard.lexstore;

import com.game.contentguard.engine.ContentGuardEngine;
import com.game.contentguard.lexstore.LexiconStore.CorruptLexiconException;
import com.game.contentguard.lexstore.LexiconStore.Pointer;
import com.game.contentguard.wordlist.Lexicon;
import com.game.contentguard.wordlist.WordMatcher.CompileReport;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 让本进程的词库跟着 Redis 里发布的版本走（同 Go {@code lexstore.Watcher}，监听换成每几秒看一次登记信息）：
 * 启动时先同步读一次，之后版本一变就重读，编译成功才换上。读不到、对不上、编译不过都保持现有词库只计数打日志，
 * 登记信息被删掉也不退回只有内置词。日志与异常里不带任何词。
 */
public final class LexiconSync implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(LexiconSync.class);

    /** 失败原因（指标标签，基数固定）：读 Redis 失败、内容与登记信息不符、正文解析或编译不过。 */
    static final String REDIS = "redis";
    static final String CORRUPT = "corrupt";
    static final String APPLY = "apply";

    private static final Duration POLL_INTERVAL = Duration.ofSeconds(3);
    /** 编译不过的那一版隔多久再试：同一份内容立刻再试结果一样（同 Go 的 5 分钟全量重读）。 */
    static final Duration REAPPLY_INTERVAL = Duration.ofMinutes(5);
    private static final Duration LOG_INTERVAL = Duration.ofSeconds(30);

    private final LexiconStore store;
    private final ContentGuardEngine engine;
    private final LongSupplier nanoTime;
    private final Map<String, Counter> failures;

    /** 以下四个只在启动线程与随后的同步线程里读写，不会同时。 */
    private Pointer applied;
    private Pointer rejected;
    private long rejectedAtNanos;
    private String loggedReason = "";
    private long loggedAtNanos;

    private ScheduledExecutorService scheduler;

    public LexiconSync(LexiconStore store, ContentGuardEngine engine, MeterRegistry meters) {
        this(store, engine, meters, System::nanoTime);
    }

    LexiconSync(LexiconStore store, ContentGuardEngine engine, MeterRegistry meters, LongSupplier nanoTime) {
        this.store = store;
        this.engine = engine;
        this.nanoTime = nanoTime;
        this.failures = Stream.of(REDIS, CORRUPT, APPLY).collect(Collectors.toMap(reason -> reason, reason ->
                Counter.builder("game.content.guard.lexicon.load.failures")
                        .description("Failed attempts to load the published lexicon, by reason; the previous lexicon stays in use")
                        .tag("reason", reason).register(meters)));
        Gauge.builder("game.content.guard.lexicon.version", engine, e -> e.current().version())
                .description("Version of the lexicon in use; 0 means only the built-in words are loaded").register(meters);
        Gauge.builder("game.content.guard.lexicon.words", engine, e -> e.current().report().denyWords())
                .description("Words compiled into the matcher").tag("kind", "deny").register(meters);
        Gauge.builder("game.content.guard.lexicon.words", engine, e -> e.current().report().allowWords())
                .description("Words compiled into the matcher").tag("kind", "allow").register(meters);
        Gauge.builder("game.content.guard.lexicon.loaded.timestamp", engine, e -> e.current().loadedAt().getEpochSecond())
                .description("Unix time when the lexicon in use was loaded").baseUnit("seconds").register(meters);
    }

    /** 第一次在调用线程里读：Dubbo 端口打开之前，已经发布过的词库就生效了。 */
    public void start() {
        syncOnce();
        if (engine.current().version() == 0L) {
            log.warn("[lexicon] no published lexicon is loaded yet, only the built-in words apply; publish one with LexiconAdmin");
        }
        scheduler = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().name("lexicon-sync").daemon(true).factory());
        scheduler.scheduleWithFixedDelay(this::syncOnce, POLL_INTERVAL.toMillis(), POLL_INTERVAL.toMillis(), TimeUnit.MILLISECONDS);
    }

    /** 看一次登记信息，变了就换。任何失败都不往外抛：抛出去定时任务就停了。 */
    void syncOnce() {
        String reason = REDIS;
        Pointer pointer = null;
        try {
            Optional<Pointer> published = store.current();
            if (published.isEmpty() || published.get().equals(applied) || recentlyRejected(published.get())) {
                return;
            }
            pointer = published.get();
            byte[] text = store.text(pointer);
            reason = APPLY;
            CompileReport report = engine.swap(pointer.version(), Lexicon.parse(text));
            applied = pointer;
            log.info("[lexicon] loaded version={} deny_words={} allow_words={} dropped={} duplicates={} published_by={} published_ms={}",
                    pointer.version(), report.denyWords(), report.allowWords(), report.dropped(), report.duplicates(),
                    pointer.updatedBy(), pointer.updatedMs());
        } catch (CorruptLexiconException e) {
            failed(CORRUPT, e);
        } catch (Throwable e) {
            if (reason.equals(APPLY)) {
                rejected = pointer;
                rejectedAtNanos = nanoTime.getAsLong();
            }
            failed(reason, e);
        }
    }

    private boolean recentlyRejected(Pointer pointer) {
        return pointer.equals(rejected) && nanoTime.getAsLong() - rejectedAtNanos < REAPPLY_INTERVAL.toNanos();
    }

    private void failed(String reason, Throwable cause) {
        failures.get(reason).increment();
        long now = nanoTime.getAsLong();
        if (reason.equals(loggedReason) && now - loggedAtNanos < LOG_INTERVAL.toNanos()) {
            return;
        }
        loggedReason = reason;
        loggedAtNanos = now;
        log.error("[lexicon] load failed reason={} keeping_version={} error={}", reason, engine.current().version(), cause.toString());
    }

    @Override
    public void close() {
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
    }
}
