package com.game.match.activity;

import com.game.match.MatchProperties;
import com.game.match.global.GlobalMatchService;
import com.game.match.id.MatchIds;
import com.game.match.metrics.MatchMetrics;
import com.game.match.precheck.MemberPrecheck;
import com.game.match.ranked.RankedTables;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 点名开战的装配：{@link ActivityBattleService} 一个 bean，Dubbo 提供方（{@link MatchInternalServiceImpl}）与 dev 管理口
 * （{@code admin.DevActivityBattleController}）共用它。
 */
@Configuration(proxyBeanMethods = false)
public class ActivityConfiguration {

    @Bean
    public ActivityBattleService activityBattleService(MemberPrecheck precheck, GlobalMatchService global, MatchIds ids, MatchMetrics metrics,
                                                       MatchProperties props, ObjectProvider<RankedTables> rankedTables) {
        return new ActivityBattleService(precheck, global, ids, metrics)
                .withRankedTables(rankedTables.getIfAvailable())
                .withOfflineHostedPvp(props.offlineHostedPvp());
    }
}
