package com.game.trade;

import com.game.common.startup.ClockCheck;
import com.game.discovery.namespace.GameNamespaceBinder;
import com.game.discovery.startup.ServiceLauncher;
import com.game.pbmysql.SchemaMigration;
import com.game.trade.store.TradeTables;
import java.util.List;
import org.apache.dubbo.config.spring.context.annotation.EnableDubbo;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/**
 * game-trade 进程入口：对外提供 Dubbo 服务 {@code ClientMessageService}（group {@code trade}，Triple，缺省端口 20887），gate 把
 * {@code trade.ClientPlayerJubaozhai} 的全部方法（{@link com.game.trade.dispatch.TradeMethods}）转到这里；管理端口（缺省 18111，只绑本机）上
 * 另有 actuator、dev 播种接口 {@code POST /admin/trade/seed-listing} 与缺省关闭的转人工处置接口。全服一份、可多副本，权威数据在 {@code trade_*} 各表；
 * 合同与资产指令的后台推进按 64 片分给各副本。Redis 只用于发号租约、热关停规则、后台分工与玩家落地唤醒。
 *
 * <p>启动即接客前提（trade-spec §5.10，照基线 trade.go:127-291；任何一步失败进程都起不来）：校验 {@code game.trade.*}（scope 必填且合法、页长、预算）与
 * {@code GAME_DUBBO_SECRET} → 只读核对表结构（建表用同一个包带 {@code --migrate}）→ 数据库版本与会话参数检查 → 申领 listing_id 雪花租约（{@code NodeTypes.TRADE}，
 * 作用域 0；失败拒启，Q5 / T13）→ 启动横幅 → 暴露 Dubbo。关闭时 Dubbo 先注销并等在途调用，再排空工作线程池，最后释放租约、关 Redis 与连接池。
 */
@SpringBootApplication(exclude=com.game.player.store.PlayerStoreAutoConfiguration.class)
@ConfigurationPropertiesScan
@EnableDubbo(scanBasePackages = "com.game.trade")
public class TradeApplication {

    public static void main(String[] args) {
        SchemaMigration.exitIfRequested("game-trade", args, () -> GameNamespaceBinder.bind(System.getProperties(), System.getenv()).namespace(),
                () -> List.of(TradeTables.registry()));
        ClockCheck.mustPass("game-trade");
        ServiceLauncher.run(TradeApplication.class, args);
    }
}
