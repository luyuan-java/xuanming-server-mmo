package com.game.trade.commerce;

import com.game.api.asset.SceneAssetOpClients;
import com.game.api.proto.SceneNodeInfo;
import com.game.discovery.*;
import com.game.discovery.asset.ReliableAssetDelivery;
import com.game.discovery.location.*;
import com.game.discovery.sql.StrongTiDbConnectionPolicy;
import com.game.player.store.asset.PersistedAssetLedgerReader;
import com.game.trade.TradeConfiguration.SchemaReady;
import com.game.trade.TradeProperties;
import com.game.trade.id.ListingIds;
import java.util.concurrent.*;
import javax.sql.DataSource;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.*;

/** 一个全服SQL市场；独立客户端、计时器及恢复线程都由容器按依赖顺序排空。 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "game.trade.commerce.enabled", havingValue = "true")
public class CommerceConfiguration {
    @org.apache.dubbo.config.annotation.DubboReference(group = com.game.api.PlayerTradeService.GROUP,
        check = false, url = "${game.dubbo.player-trade-url:}", timeout = 3000, retries = 0)
    private com.game.api.PlayerTradeService playerTrades;
    @Bean
    public static StrongTiDbConnectionPolicy tradeStrongSqlPolicy() {
        return new StrongTiDbConnectionPolicy("trade", true);
    }
    @Bean
    public CommerceStore commerceStore(DataSource source, SchemaReady ready, TradeProperties p)
        throws java.sql.SQLException {
        if (!"global".equals(p.market().scope()))
            throw new IllegalStateException("交易写面只支持全服市场");
        try (var c = source.getConnection()) {
            StrongTiDbConnectionPolicy.verify(c, true);
        }
        return new CommerceStore(source);
    }
    @Bean
    public SellerCreditService.RoleOwnershipLookup tradeRoleOwnershipLookup(DataSource source) {
        return new SellerCreditService.SqlRoleOwnershipLookup(source);
    }
    @Bean
    public ReferencePrice.Reader tradeReferencePriceReader(DataSource source) {
        return new ReferencePrice.SqlReader(source);
    }
    @Bean
    public PlayerTradeGuard.FriendRelationReader tradeFriendRelationReader(DataSource source) {
        return new PlayerTradeGuard.SqlFriendRelationReader(source);
    }
    @Bean
    public SellerCreditService sellerCreditService(
            DataSource source, ListingIds ids, SellerCreditService.RoleOwnershipLookup ownership,
            CommerceProperties p, com.fasterxml.jackson.databind.ObjectMapper json, SchemaReady ready) {
        return new SellerCreditService(
                new SellerCreditService.SqlStore(source, ids::nextId, System::currentTimeMillis, json),
                ownership,
                p.sellerCreditPolicy());
    }
    @Bean
    public CommerceEngine commerceEngine(
            CommerceStore store, ListingIds ids, CommerceProperties p, DataSource source,
            ReferencePrice.Reader referencePrices,
            org.springframework.beans.factory.ObjectProvider<PlayerTradeGuard.FriendRelationReader> friends,
            org.springframework.beans.factory.ObjectProvider<SellerCreditService> sellerCredits,
            org.springframework.beans.factory.ObjectProvider<RedissonClient> redisProvider,
            org.springframework.beans.factory.ObjectProvider<RedisKeys> redisKeysProvider) {
        CommerceEngine engine = new CommerceEngine(store, ids::nextId, p.policy(), System::currentTimeMillis)
                .withReferencePrices(referencePrices)
                .withAfkPassActive(afkPassActiveProbe(
                        redisProvider.getIfAvailable(),
                        redisKeysProvider.getIfAvailable(),
                        () -> System.currentTimeMillis() / 1000L));
        PlayerTradeGuard.Policy tradePolicy = p.playerTradePolicy();
        if (!tradePolicy.mode().isEmpty()) {
            engine = engine.withPlayerTradeGuard(new PlayerTradeGuard(
                    tradePolicy,
                    friends.getIfAvailable(),
                    referencePrices,
                    new PlayerTradeGuard.SqlDailyTracker(source)));
        }
        SellerCreditService credits = sellerCredits.getIfAvailable();
        if (credits != null) {
            engine = engine.withSellerCreditService(credits);
        }
        if (p.wantedSkillBook() != null && p.wantedSkillBook().isEnabled()) {
            var tables = com.game.table.ConfigTables.load(java.nio.file.Path.of(p.wantedSkillBook().resolvedTablesDir()));
            engine = engine.withWantedSkills(WantedSkillBook.SkillCatalog.fromTables(tables));
        }
        return engine;
    }

    /** 读玩家域 Redis 投影 {@code player:afk_pass:{id}} 判断仙途轻享卡是否生效；异常或缺失时 fail-safe 返回 false（按 10 单）。 */
    static java.util.function.LongPredicate afkPassActiveProbe(
            RedissonClient redis, RedisKeys keys, java.util.function.LongSupplier nowSec) {
        if (redis == null || keys == null) {
            return playerId -> false;
        }
        return playerId -> {
            if (playerId == 0L) {
                return false;
            }
            try {
                org.redisson.api.RBucket<String> bucket =
                        redis.getBucket(keys.playerAfkPass(playerId), org.redisson.client.codec.StringCodec.INSTANCE);
                String raw = bucket.get();
                if (raw == null || raw.isBlank()) {
                    return false;
                }
                long expirySec = Long.parseUnsignedLong(raw.trim());
                return Long.compareUnsigned(nowSec.getAsLong(), expirySec) < 0;
            } catch (RuntimeException ignored) {
                return false;
            }
        };
    }
    @Bean(destroyMethod = "close")
    public SceneAssetOpClients tradeAssetClients() {
        return new SceneAssetOpClients("game-trade-assets");
    }
    @Bean(destroyMethod = "shutdownNow")
    public ScheduledExecutorService tradeAssetTimer() {
        return Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon(true).name("trade-asset-timer").factory());
    }
    @Bean
    public ReliableAssetDelivery tradeAssetDelivery(RedissonClient redis, RedisKeys keys, SceneAssetOpClients clients,
        @Qualifier("tradeAssetTimer") ScheduledExecutorService timer) {
        var scenes = new NodeDirectory<>(redis, keys, NodeTypes.SCENE, SceneNodeInfo.parser());
        var locator = new SceneAssetLocator(new PlayerLocationDirectory(redis, keys), scenes, (failure) -> {});
        String secret = System.getenv("GAME_ASSET_OP_SECRET_TRADE");
        if (secret == null || secret.isBlank())
            throw new IllegalStateException("GAME_ASSET_OP_SECRET_TRADE 未配置");
        return new ReliableAssetDelivery(locator, clients, "trade", secret, timer, System::currentTimeMillis);
    }
    @Bean
    public PersistedAssetLedgerReader tradeAssetLedger(DataSource source) {
        return new PersistedAssetLedgerReader(source);
    }
    @Bean
    @ConditionalOnProperty(name = "game.trade.mall.enabled", havingValue = "true")
    public OfficialMallClient officialMallClient(
        OfficialMallProperties p, CommerceEngine e, com.fasterxml.jackson.databind.ObjectMapper json) {
        return new OfficialMallClient(p, e, json);
    }
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty(name = "game.trade.content-guard-enabled", havingValue = "true")
    static class ContentGuardClientConfiguration {
        @org.apache.dubbo.config.annotation.DubboReference(group = com.game.api.DubboGroups.CONTENT_GUARD,
            check = false, url = "${game.dubbo.content-guard-url:}", timeout = 1500, retries = 0)
        private com.game.api.ContentGuardService contentGuard;

        @Bean
        public RmbConsignmentService.TextGuard rmbTradeTitleGuard() {
            return (playerId, account, title, deadline) -> {
                try {
                    var resp = contentGuard.checkText(com.game.proto.content_guard.CheckTextRequest.newBuilder()
                            .setScene(com.game.proto.content_guard.TextScene.TEXT_SCENE_TRADE_TITLE)
                            .setPlayerId(playerId)
                            .setAccount(account == null ? "" : account)
                            .setText(title)
                            .build());
                    if (resp == null || resp.getVerdict() == com.game.proto.content_guard.TextVerdict.TEXT_VERDICT_UNSPECIFIED) {
                        return CommerceRules.TEXT_CHECK_UNAVAILABLE;
                    }
                    return resp.getVerdict() == com.game.proto.content_guard.TextVerdict.TEXT_VERDICT_PASS
                            ? 0 : CommerceRules.TITLE_SENSITIVE;
                } catch (RuntimeException unavailable) {
                    return CommerceRules.TEXT_CHECK_UNAVAILABLE;
                }
            };
        }
    }
    /** 生产模式下未开启 content-guard 时必须 fail-closed（返回 TEXT_CHECK_UNAVAILABLE），禁止静默放行 UGC。 */
    public static RmbConsignmentService.TextGuard resolveTextGuard(
            RmbConsignmentService.TextGuard configured, com.game.common.RunMode runMode) {
        if (configured != null) {
            return configured;
        }
        if (runMode == com.game.common.RunMode.PROD) {
            org.slf4j.LoggerFactory.getLogger(CommerceConfiguration.class)
                    .warn("[trade] prod 模式下未启用 game.trade.content-guard-enabled，寄售标题/卖家评价内容审核将 fail-closed 拒收");
            return (playerId, account, title, deadline) -> CommerceRules.TEXT_CHECK_UNAVAILABLE;
        }
        return RmbConsignmentService.TextGuard.ALLOW;
    }
    @Bean
    @ConditionalOnProperty(name = "game.trade.rmb.enabled", havingValue = "true")
    public RmbConsignmentService rmbConsignmentService(CommerceEngine engine, OfficialMallClient mall,
            RmbConsignmentProperties properties,
            org.springframework.beans.factory.ObjectProvider<RmbConsignmentService.TextGuard> textGuard,
            org.springframework.beans.factory.ObjectProvider<SellerCreditService.RoleOwnershipLookup> ownership,
            @org.springframework.beans.factory.annotation.Value("${game.run-mode:prod}") String runMode) {
        return new RmbConsignmentService(engine, new RmbConsignmentClient(mall),
            new PlayerTradeClient(playerTrades, System.getenv("GAME_PLAYER_TRADE_SECRET")),
            properties.currencies(), resolveTextGuard(textGuard.getIfAvailable(), com.game.common.RunMode.parse(runMode)),
            ownership.getIfAvailable());
    }
    @Bean
    public ManualContractService manualContractService(
            CommerceStore store, DataSource source,
            @org.springframework.beans.factory.annotation.Value("${game.trade.manual-resolution.environment:}") String env) {
        return new ManualContractService(store, new ManualContractService.SqlRoleFactReader(source),
                System::currentTimeMillis, env);
    }
    @Bean(initMethod = "start", destroyMethod = "close")
    public com.game.discovery.workshard.RedisWorkShardMembership tradeWorkShardMembership(
            RedissonClient redis, RedisKeys keys,
            @org.springframework.beans.factory.annotation.Value("${game.instance-id:}") String configuredInstanceId,
            @org.springframework.beans.factory.annotation.Value("${game.track:stable}") String track,
            org.springframework.beans.factory.ObjectProvider<io.micrometer.core.instrument.MeterRegistry> meters) {
        String instanceId = configuredInstanceId == null || configuredInstanceId.isBlank()
                ? java.util.UUID.randomUUID().toString()
                : configuredInstanceId.strip();
        var membership = new com.game.discovery.workshard.RedisWorkShardMembership(
                redis, keys, NodeTypes.TRADE, 0, instanceId, track);
        var registry = meters.getIfAvailable();
        if (registry != null) {
            com.game.discovery.workshard.LoopLivenessMeters.bindOwnedShards(registry, "trade", "trade_op", membership.membership());
            com.game.discovery.workshard.LoopLivenessMeters.bindOwnedShards(registry, "trade", "trade_commerce", membership.membership());
            com.game.discovery.workshard.LoopLivenessMeters.bindOwnedShards(registry, "trade", "trade_ack", membership.membership());
        }
        return membership;
    }
    @Bean(initMethod = "start", destroyMethod = "close")
    public CommerceRuntime commerceRuntime(CommerceEngine e, ReliableAssetDelivery delivery,
        PersistedAssetLedgerReader ledger, org.springframework.beans.factory.ObjectProvider<OfficialMallClient> mall,
        org.springframework.beans.factory.ObjectProvider<RmbConsignmentService> rmb,
        org.springframework.beans.factory.ObjectProvider<com.game.discovery.workshard.RedisWorkShardMembership> shards,
        org.springframework.beans.factory.ObjectProvider<io.micrometer.core.instrument.MeterRegistry> meters) {
        CommerceRuntime runtime = new CommerceRuntime(e, delivery, ledger, mall.getIfAvailable(), rmb.getIfAvailable());
        var membership = shards.getIfAvailable();
        if (membership != null) {
            runtime.withShardMembership(membership.membership());
        }
        var live = new com.game.common.workshard.LoopLiveness("trade", "commerce_recovery", 120L, System::currentTimeMillis);
        var registry = meters.getIfAvailable();
        if (registry != null) {
            com.game.discovery.workshard.LoopLivenessMeters.bind(registry, live);
        }
        runtime.withLiveness(live);
        return runtime;
    }
}
