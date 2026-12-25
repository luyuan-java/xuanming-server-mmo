package com.game.match.reissue;

import com.game.match.global.GlobalMatchService;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 补签 179 的装配：只有入口处理器（声明成 bean 即被派发器收集），判定在 {@link GlobalMatchService#reissue}。 */
@Configuration(proxyBeanMethods = false)
public class ReissueConfiguration {

    @Bean
    public ReissueHandler reissueHandler(GlobalMatchService service) {
        return new ReissueHandler(service);
    }
}
