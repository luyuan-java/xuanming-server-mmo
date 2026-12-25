package com.game.payment;

import com.game.common.startup.ClockCheck;
import com.game.discovery.namespace.GameNamespaceBinder;
import com.game.discovery.startup.ServiceLauncher;
import com.game.pbmysql.SchemaMigration;
import java.util.List;
import org.apache.dubbo.config.spring.context.annotation.EnableDubbo;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/** 充值支付微服务启动入口（Dubbo group {@code payment} + HTTP 回调 {@code /notify/{channel}}）。 */
@SpringBootApplication
@EnableDubbo(scanBasePackages = "com.game.payment.rpc")
public class PaymentApplication {
    public static void main(String[] args) {
        SchemaMigration.exitIfRequested("game-payment", args, () -> GameNamespaceBinder.bind(System.getProperties(), System.getenv()).namespace(),
                List::of, PaymentConfiguration.TABLES);
        ClockCheck.mustPass("game-payment");
        ServiceLauncher.run(PaymentApplication.class, args);
    }
}
