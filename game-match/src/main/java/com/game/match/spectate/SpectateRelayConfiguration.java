package com.game.match.spectate;

import com.game.common.token.SpectateTickets;
import com.game.discovery.RedisKeys;
import com.game.match.MatchProperties;
import com.game.match.gather.BattleNodes;
import com.game.match.placement.PlacementDialer;
import java.time.Duration;
import org.redisson.api.RedissonClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 观战大厅档的装配（mmorpg battle-spectate-tiered-fanout.md §15.6、§15.7）：档位存储、打开 battle 中继开关的直拨、准入判定、赛事局运营入口。
 * 163 的两条路径与 164 经 {@code ObjectProvider} 取它们（没装配时等于关闭：只走直连席）。构造这些 bean 不碰 Redis、不发调用。
 *
 * <p>中继缺省打开（{@code GAME_MATCH_SPECTATE_RELAY_ENABLED}），打开就要密钥：没配时告警并按关闭处理（只走直连席）；生产下缺失、太短、与别的信任域相同由
 * main 里的 {@link com.game.common.startup.ProductionGate} 拒启。不要大厅档的部署显式关掉开关，就不要密钥。
 */
@Configuration(proxyBeanMethods = false)
public class SpectateRelayConfiguration {

    private static final Logger log = LoggerFactory.getLogger(SpectateRelayConfiguration.class);

    static final String SECRET_ENV = "GAME_SPECTATE_TOKEN_SECRET";

    @Bean
    public SpectateTierStore spectateTierStore(RedissonClient redis, RedisKeys redisKeys) {
        return new RedissonSpectateTierStore(redis, redisKeys);
    }

    @Bean
    public SpectateRelay spectateRelay(MatchProperties props, SpectateTierStore tiers, PlacementDialer dialer, BattleNodes battleNodes) {
        return relayOf(props.spectate(), tiers, new SpectateRelayDialer(dialer), new BattleInstanceCheck(battleNodes));
    }

    static SpectateRelay relayOf(MatchProperties.Spectate config, SpectateTierStore tiers, SpectateRelayDialer dialer, BattleInstanceCheck instances) {
        if (!config.relayEnabled()) {
            log.info("观战中继关闭：直连席满了回 16021");
            return SpectateRelay.disabled();
        }
        if (config.ticketSecret().isBlank()) {
            log.warn("spectate relay stays off because {} is not set", SECRET_ENV);
            return SpectateRelay.disabled();
        }
        log.info("观战中继打开：直连席满了转大厅档，凭证有效期 {} s", config.ticketTtlSeconds());
        return new SpectateRelay(tiers, dialer, SpectateTickets.ofUtf8(config.ticketSecret()), Duration.ofSeconds(config.ticketTtlSeconds()), instances);
    }

    @Bean
    public SpectateFeaturedService spectateFeaturedService(SpectateStore spectateStore, SpectateTierStore tiers, SpectateRelay spectateRelay) {
        return new SpectateFeaturedService(spectateStore, tiers, spectateRelay);
    }
}
