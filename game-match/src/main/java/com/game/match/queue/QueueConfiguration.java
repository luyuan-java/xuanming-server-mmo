package com.game.match.queue;

import com.game.match.dispatch.MatchMethodHandler;
import com.game.match.global.GlobalMatchService;
import com.game.match.global.GlobalMatchStore;
import com.game.match.global.ProbeHandlers;
import com.game.match.global.SqlTicketHealing;
import com.game.match.metrics.MatchMetrics;
import com.game.match.ticket.TicketHealing;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 排队入口的装配：测速两个号、排队三个号的处理器（声明成 {@link MatchMethodHandler} bean，派发器启动时收集），以及成员预检用的票据判定。 */
@Configuration(proxyBeanMethods = false)
public class QueueConfiguration {

    @Bean
    public MatchMethodHandler getNetworkProbePlanHandler(GlobalMatchService service) {
        return new ProbeHandlers.Plan(service);
    }

    @Bean
    public MatchMethodHandler commitNetworkProbeHandler(GlobalMatchService service) {
        return new ProbeHandlers.Commit(service);
    }

    @Bean
    public TicketHealing ticketHealing(GlobalMatchStore store) {
        return new SqlTicketHealing(store);
    }

    @Bean
    public MatchMethodHandler joinQueueHandler(GlobalMatchService service, MatchMetrics metrics) {
        return new QueueHandlers.Join(service, metrics);
    }

    @Bean
    public MatchMethodHandler cancelQueueHandler(GlobalMatchService service) {
        return new QueueHandlers.Cancel(service);
    }

    @Bean
    public MatchMethodHandler queueStatusHandler(GlobalMatchService service) {
        return new QueueHandlers.Status(service);
    }
}
