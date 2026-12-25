package com.game.mall;

import com.game.common.startup.ClockCheck;
import com.game.discovery.namespace.GameNamespaceBinder;
import com.game.discovery.startup.ServiceLauncher;
import com.game.pbmysql.SchemaMigration;
import com.game.pbmysql.SchemaScript;
import java.util.List;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.scheduling.annotation.EnableScheduling;

/** 本版本独立商城进程；玩家资产由既有权威通道负责，本批只推进到待交付。 */
@SpringBootApplication
@EnableScheduling
@EnableConfigurationProperties({MallProperties.class, RmbConsignmentProperties.class})
public class MallApplication {
    public static void main(String[] args) {
        SchemaMigration.exitIfRequested("game-mall", args, () -> GameNamespaceBinder.bind(System.getProperties(), System.getenv()).namespace(),
                List::of, new SchemaScript("/db/migration/V1__official_sku.sql"));
        ClockCheck.mustPass("game-mall");
        ServiceLauncher.run(MallApplication.class, args);
    }
}
