package com.game.rank;
import com.game.common.startup.ClockCheck;
import com.game.discovery.namespace.GameNamespaceBinder;
import com.game.discovery.startup.ServiceLauncher;
import com.game.pbmysql.SchemaMigration;
import java.util.List;
import org.apache.dubbo.config.spring.context.annotation.EnableDubbo;
import org.springframework.boot.autoconfigure.SpringBootApplication;
/** 全服无状态提供方，权威写在同一TiDB事务；后台投递按SQL意图恢复。 */
@SpringBootApplication
@EnableDubbo(scanBasePackages = "com.game.rank")
public class RankApplication {
    public static void main(String[] args) {
        System.setProperty("dubbo.shutdownHook.listenIgnore", "true");
        SchemaMigration.exitIfRequested("game-rank", args, () -> GameNamespaceBinder.bind(System.getProperties(), System.getenv()).namespace(),
                () -> List.of(RankTables.registry()));
        ClockCheck.mustPass("game-rank");
        ServiceLauncher.run(RankApplication.class, args);
    }
}
