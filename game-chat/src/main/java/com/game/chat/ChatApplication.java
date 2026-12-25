package com.game.chat;

import com.game.common.startup.ClockCheck;
import com.game.discovery.namespace.GameNamespaceBinder;
import com.game.discovery.startup.ServiceLauncher;
import com.game.pbmysql.SchemaMigration;
import java.util.List;
import org.apache.dubbo.config.spring.context.annotation.EnableDubbo;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/**
 * game-chat 进程入口：对外提供 Dubbo 服务 {@code ClientMessageService}（group {@code chat}，Triple，默认端口 20884），
 * gate 把 {@code ClientPlayerChat} 的消息号转到这里。全服可多副本；聊天原件、同号幂等和强读历史在同归属SQL域。
 *
 * <p>game-player-store 只用它的存档 proto：两个自动装配（MyBatis 与玩家写库门禁）都排除，本服务的门禁在 {@link ChatSqlConfiguration}。
 * 按名字排除、不 import，因为那边注解引用的 MyBatis 类型不在本服务的类路径上。
 */
@SpringBootApplication(excludeName = {"com.game.player.store.PlayerStoreAutoConfiguration",
        "com.game.player.store.PlayerSqlAuthorityAutoConfiguration"})
@ConfigurationPropertiesScan
@EnableDubbo(scanBasePackages = "com.game.chat")
public class ChatApplication {

    public static void main(String[] args) {
        SchemaMigration.exitIfRequested("game-chat", args, () -> GameNamespaceBinder.bind(System.getProperties(), System.getenv()).namespace(),
                List::of, ChatSqlConfiguration.TABLES);
        ClockCheck.mustPass("game-chat");
        ServiceLauncher.run(ChatApplication.class, args);
    }
}
