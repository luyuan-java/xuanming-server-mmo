package com.game.match.challenge;

import com.game.common.player.PlayerProfiles;
import com.game.contract.MessageIdRegistry;
import com.game.match.MatchProperties;
import com.game.match.dispatch.MatchMethodHandler;
import com.game.match.dispatch.MatchMethods;
import com.game.match.global.GlobalMatchService;
import com.game.match.id.MatchIds;
import com.game.match.metrics.MatchMetrics;
import com.game.match.port.PlayerPusher;
import com.game.match.port.PlayerStatusReader;
import com.game.match.ranked.PlayModeCatalog;
import com.game.match.ranked.RankedStore;
import com.game.match.ranked.RankedTables;
import com.alibaba.druid.pool.DruidDataSource;
import java.util.List;
import javax.sql.DataSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 切磋的装配（match-spec §6）：{@code match-push} 执行器、服务，以及 152 / 151 两个处理器 bean（派发器按 {@link MatchMethodHandler} 收集）。 */
@Configuration(proxyBeanMethods = false)
public class ChallengeConfiguration {

    /** 切磋推送回调的执行器；销毁在 {@link ChallengeService} 之后（Spring 按依赖逆序）。 */
    @Bean(destroyMethod = "close")
    public MatchPushExecutor matchPushExecutor() {
        return new MatchPushExecutor();
    }

    @Bean
    public ChallengeService challengeService(PlayModeCatalog playModes, PlayerStatusReader players, GlobalMatchService global, MatchIds ids,
                                             PlayerPusher pusher, MatchMetrics metrics, MatchPushExecutor executor, MatchProperties props,
                                             MessageIdRegistry registry, ObjectProvider<RankedStore> rankedStore,
                                             ObjectProvider<RankedTables> rankedTables, DataSource dataSource) {
        PlayerProfiles.ConnectionSource connections = dataSource instanceof DruidDataSource pool
                ? pool::getConnection : wait -> dataSource.getConnection();
        PlayerProfiles profiles = new PlayerProfiles(connections, 1);
        return new ChallengeService(playModes, players, global, ids, pusher, metrics, executor, props.challengeTtl().toMillis(),
                registry.requireId(MatchMethods.SERVICE, MatchMethods.NOTIFY_CHALLENGE_INVITE),
                registry.requireId(MatchMethods.SERVICE, MatchMethods.NOTIFY_CHALLENGE_RESULT))
                .withRanked(rankedStore.getIfAvailable(), rankedTables.getIfAvailable())
                .withPublicNames((player, deadline) -> {
                    var profile = profiles.load(List.of(player), deadline).get(player);
                    return profile == null ? "" : profile.name();
                });
    }

    /** 152 ChallengePlayer。 */
    @Bean
    public MatchMethodHandler challengePlayerHandler(ChallengeService challengeService, MatchMetrics metrics) {
        return ChallengeHandlers.challengePlayer(challengeService, metrics);
    }

    /** 151 RespondChallenge。 */
    @Bean
    public MatchMethodHandler respondChallengeHandler(ChallengeService challengeService, MatchMetrics metrics) {
        return ChallengeHandlers.respondChallenge(challengeService, metrics);
    }
}
