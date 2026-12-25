package com.game.match.matcher;

import com.game.match.MatchProperties;
import com.game.match.global.GlobalMatchService;
import com.game.match.lifecycle.MatcherControl;
import com.game.match.metrics.MatchMetrics;
import com.game.match.metrics.MatchMetrics.MatcherRound;
import java.time.Duration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 凑单的装配：把 {@link GlobalMatchService#round()} 接到 {@code match-matcher} 调度线程上（{@link MatcherRunner}），并以进程的凑单启停口
 * {@link MatcherControl} 的身份交给 {@code MatchLifecycle}——<b>这个 bean 自己不启停</b>（没有 init / destroy 方法、不是 {@code Lifecycle}）：
 * 启动第 8 步（Dubbo 导出之后）与停机第 1 步（撤导出之前）都由 {@code MatchLifecycle} 调。
 */
@Configuration(proxyBeanMethods = false)
public class MatcherConfiguration {

    /** 停机时等当前这一轮的上限：撮合的总预算 3 s，加上恢复扫描与终局巡检各自一次 3 s 封顶的读库。等不到就中断，没提交的成局什么都不留下。 */
    static final Duration STOP_TIMEOUT = Duration.ofSeconds(10);

    @Bean
    public MatcherRunner matcherRunner(MatchProperties props, GlobalMatchService service, MatchMetrics metrics) {
        return new MatcherRunner(stopping -> stopping.getAsBoolean() ? MatcherRound.OK : service.round(), props.matcher().interval(), STOP_TIMEOUT, metrics);
    }
}
