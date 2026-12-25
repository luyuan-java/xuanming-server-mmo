package com.game.contentguard.platform;

import com.game.contentguard.platform.PlatformAdapter.Outcome;
import com.game.contentguard.platform.PlatformAdapter.ReviewResult;
import com.game.proto.content_guard.TextScene;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 外部平台审核路由器（对齐 Go {@code platform.Router}）：按场景与渠道分发到对应 {@link PlatformAdapter}。
 */
public final class PlatformReviewer {

    private static final Logger log = LoggerFactory.getLogger(PlatformReviewer.class);
    private static final Duration DEFAULT_IDENTITY_TTL = Duration.ofMinutes(5);
    private static final int IDENTITY_CACHE_MAX_SIZE = 65_536;

    public record Identity(String channel, String openId, String account) {
        public static final Identity EMPTY = new Identity("", "", "");

        boolean isPresent() {
            return (channel != null && !channel.isEmpty())
                    || (openId != null && !openId.isEmpty())
                    || (account != null && !account.isEmpty());
        }
    }

    @FunctionalInterface
    public interface IdentityLookup {
        Identity lookup(long playerId) throws Exception;

        /** 按角色号或建角阶段账号查询最近登录渠道身份（playerId=0 时按 account 查，对齐 Go IdentityLookup）。 */
        default Identity lookup(long playerId, String account) throws Exception {
            return playerId != 0L ? lookup(playerId) : Identity.EMPTY;
        }
    }

    /** 缓存键：有 playerId 时仅按 playerId，playerId=0（建角前）时按 account（对齐 Go reviewer.go:112-116）。 */
    private record IdentityKey(long playerId, String account) {
        static IdentityKey of(long playerId, String account) {
            return playerId != 0L ? new IdentityKey(playerId, "") : new IdentityKey(0L, account == null ? "" : account);
        }
    }

    private record CachedIdentity(Identity identity, Instant expiresAt) {
    }

    private record Resolved(PlatformAdapter adapter, String openId) {
    }

    private final Map<String, PlatformAdapter> adapters;
    private final IdentityLookup identityLookup;
    private final ConcurrentHashMap<IdentityKey, CachedIdentity> identityCache = new ConcurrentHashMap<>();
    private final Duration syncTimeout;
    private final Duration worldTimeout;
    private final Duration asyncTimeout;
    private final Clock clock;
    private final MeterRegistry meters;

    public PlatformReviewer(
            Collection<PlatformAdapter> adapters,
            IdentityLookup identityLookup,
            Duration syncTimeout,
            Duration worldTimeout,
            Duration asyncTimeout,
            Clock clock,
            MeterRegistry meters) {
        Map<String, PlatformAdapter> byProvider = new HashMap<>();
        if (adapters != null) {
            for (PlatformAdapter a : adapters) {
                if (a != null && a.provider() != null && !a.provider().isEmpty()) {
                    byProvider.put(a.provider(), a);
                }
            }
        }
        this.adapters = Map.copyOf(byProvider);
        this.identityLookup = identityLookup;
        this.syncTimeout = syncTimeout != null && !syncTimeout.isNegative() && !syncTimeout.isZero()
                ? syncTimeout : Duration.ofMillis(1500);
        this.worldTimeout = worldTimeout != null && !worldTimeout.isNegative() && !worldTimeout.isZero()
                ? worldTimeout : Duration.ofMillis(250);
        this.asyncTimeout = asyncTimeout != null && !asyncTimeout.isNegative() && !asyncTimeout.isZero()
                ? asyncTimeout : Duration.ofMillis(2500);
        this.clock = clock != null ? clock : Clock.systemUTC();
        this.meters = Objects.requireNonNull(meters, "meters");
    }

    public boolean hasAdapters() {
        return !adapters.isEmpty();
    }

    public ReviewResult review(TextScene scene, long playerId, String account, String text, boolean asyncWorld) {
        if (adapters.isEmpty() || text == null || text.isEmpty() || isSkippedScene(scene)) {
            return ReviewResult.skip();
        }
        Resolved resolved;
        try {
            resolved = resolveAdapter(playerId, account);
        } catch (Exception e) {
            if (scene == TextScene.TEXT_SCENE_CHAT_WORLD) {
                log.error("[content_guard/platform] lookup identity failed for world chat: err={}", e.getMessage());
                return asyncWorld ? ReviewResult.pending("") : ReviewResult.skip();
            }
            log.error("[content_guard/platform] lookup identity failed for name/notice review: err={}", e.getMessage());
            return ReviewResult.unavailable("");
        }
        if (resolved == null) {
            return ReviewResult.skip();
        }
        if (PlatformAdapter.PROVIDER_WECHAT.equals(resolved.adapter().provider())
                && (resolved.openId() == null || resolved.openId().isEmpty())) {
            return ReviewResult.skip(PlatformAdapter.PROVIDER_WECHAT);
        }
        if (scene == TextScene.TEXT_SCENE_CHAT_WORLD) {
            ReviewResult res = resolved.adapter().check(scene, resolved.openId(), text, worldTimeout);
            if (res.outcome() == Outcome.UNAVAILABLE && asyncWorld) {
                // 先行的短预算没等到不算平台故障：chat 用完整预算补审（reviewSync），那一次再记结局
                count(resolved.adapter(), "deferred");
                return ReviewResult.pending(res.provider());
            }
            counted(resolved.adapter(), res);
            return res.outcome() == Outcome.UNAVAILABLE ? ReviewResult.skip(res.provider()) : res;
        }
        return counted(resolved.adapter(), resolved.adapter().check(scene, resolved.openId(), text, syncTimeout));
    }

    /** 完整预算的同步复检（{@code CheckPlatformText} RPC 使用）。 */
    public ReviewResult reviewSync(TextScene scene, long playerId, String account, String text) {
        if (adapters.isEmpty() || text == null || text.isEmpty() || isSkippedScene(scene)) {
            return ReviewResult.skip();
        }
        Resolved resolved;
        try {
            resolved = resolveAdapter(playerId, account);
        } catch (Exception e) {
            log.error("[content_guard/platform] lookup identity failed during sync review: err={}", e.getMessage());
            return ReviewResult.unavailable("");
        }
        if (resolved == null) {
            return ReviewResult.skip();
        }
        if (PlatformAdapter.PROVIDER_WECHAT.equals(resolved.adapter().provider())
                && (resolved.openId() == null || resolved.openId().isEmpty())) {
            return ReviewResult.skip(PlatformAdapter.PROVIDER_WECHAT);
        }
        Duration budget = scene == TextScene.TEXT_SCENE_CHAT_WORLD ? asyncTimeout : syncTimeout;
        return counted(resolved.adapter(), resolved.adapter().check(scene, resolved.openId(), text, budget));
    }

    /** 记一次平台调用的结局：世界频道的平台不可用会被改成先放行、后台补审，不在这里记的话平台挂了没有任何指标看得见。 */
    private ReviewResult counted(PlatformAdapter adapter, ReviewResult result) {
        count(adapter, result.outcome().name().toLowerCase(Locale.ROOT));
        return result;
    }

    private void count(PlatformAdapter adapter, String outcome) {
        Counter.builder("game.content.guard.platform.reviews")
                .description("Calls to an external platform reviewer, by provider and outcome; deferred = the short world-chat budget ran out"
                        + " and a full review follows")
                .tag("provider", adapter.provider()).tag("outcome", outcome).register(meters).increment();
    }

    private Resolved resolveAdapter(long playerId, String account) throws Exception {
        String normalizedAccount = account == null ? "" : account;
        if (playerId == 0L && normalizedAccount.isEmpty()) {
            PlatformAdapter dy = adapters.get(PlatformAdapter.PROVIDER_DOUYIN);
            if (dy != null) {
                return new Resolved(dy, "");
            }
            return null;
        }
        // 对齐 Go reviewer.go:333-353：严禁按 wx_/dy_ 账号前缀猜测 openid（wx_ 后缀为 unionid），必须走权威目录回查。
        if (identityLookup == null) {
            return null;
        }
        Identity id = getCachedIdentity(playerId, normalizedAccount);
        String[] parsed = providerFromIdentity(id);
        if (!parsed[0].isEmpty()) {
            PlatformAdapter a = adapters.get(parsed[0]);
            return a != null ? new Resolved(a, parsed[1]) : null;
        }
        return null;
    }

    private Identity getCachedIdentity(long playerId, String account) throws Exception {
        Instant now = clock.instant();
        IdentityKey key = IdentityKey.of(playerId, account);
        CachedIdentity cached = identityCache.get(key);
        if (cached != null && now.isBefore(cached.expiresAt())) {
            return cached.identity();
        }
        Identity loaded = identityLookup.lookup(playerId, account);
        if (loaded == null) {
            return Identity.EMPTY;
        }
        if (loaded.isPresent()) {
            if (identityCache.size() >= IDENTITY_CACHE_MAX_SIZE) {
                identityCache.clear();
            }
            identityCache.put(key, new CachedIdentity(loaded, now.plus(DEFAULT_IDENTITY_TTL)));
        }
        return loaded;
    }

    /**
     * 对齐 Go reviewer.go:96-110：只认 wechat_minigame / douyin_minigame 两个小游戏渠道与目录中对应的 openid；
     * App 侧渠道（wechat/douyin）的 openid 属于 App AppID，不能拿去调小游戏接口，更不得从 wx_ 账号后缀（unionid）回退。
     */
    private static String[] providerFromIdentity(Identity id) {
        if (id == null) {
            return new String[] {"", ""};
        }
        String ch = id.channel() == null ? "" : id.channel().trim().toLowerCase(Locale.ROOT);
        if ("wechat_minigame".equals(ch)) {
            return new String[] {PlatformAdapter.PROVIDER_WECHAT, id.openId() == null ? "" : id.openId()};
        }
        if ("douyin_minigame".equals(ch)) {
            return new String[] {PlatformAdapter.PROVIDER_DOUYIN, id.openId() == null ? "" : id.openId()};
        }
        return new String[] {"", ""};
    }

    private static boolean isSkippedScene(TextScene scene) {
        return scene == TextScene.TEXT_SCENE_PRIVATE_LABEL
                || scene == TextScene.TEXT_SCENE_CHAT_TEAM
                || scene == TextScene.TEXT_SCENE_CHAT_PRIVATE;
    }
}
