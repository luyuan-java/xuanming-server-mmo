package com.game.gm;

import com.game.common.startup.ClockCheck;
import com.game.discovery.namespace.GameNamespaceBinder;
import com.game.discovery.startup.ServiceLauncher;
import com.game.pbmysql.SchemaMigration;
import java.util.List;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

@SpringBootApplication
@EnableConfigurationProperties(GmAdminProperties.class)
public class GmAdminApplication {

    public static void main(String[] args) {
        SchemaMigration.exitIfRequested("game-gm-admin", args, () -> GameNamespaceBinder.bind(System.getProperties(), System.getenv()).namespace(),
                List::of, GmAdminConfiguration.TABLES);
        ClockCheck.mustPass("game-gm-admin");
        ServiceLauncher.run(GmAdminApplication.class, args);
    }
}
