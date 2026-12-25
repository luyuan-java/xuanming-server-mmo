package com.game.api.rpc;

import java.time.Duration;
import org.apache.dubbo.common.deploy.DeployListenerAdapter;
import org.apache.dubbo.common.deploy.ModuleDeployListener;
import org.apache.dubbo.remoting.Channel;
import org.apache.dubbo.remoting.RemotingServer;
import org.apache.dubbo.remoting.exchange.PortUnificationExchanger;
import org.apache.dubbo.rpc.model.ModuleModel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 停机时先让调用方别再来，再撤服务：直连下的「先注销、后停止接客」（C++/Go 版 {@code infra-reconnect-overview.md} R23）。
 *
 * <p>Dubbo 自己的次序是：从注册中心摘掉 → 逐个服务等空闲、撤掉 → 销毁引用 → 关端口，关端口时才在连接上发 GOAWAY。本项目没有注册中心，
 * 第一步是空的，调用方一直当这台还能用；一个进程有几个服务时，前面的撤掉之后还要等后面的空闲（每个至多
 * {@code dubbo.service.shutdown.wait} 的 1/3），这几秒里打给前面那些服务的请求全部当场失败，每次滚动更新都来一遍。
 * 所以把 GOAWAY 提前到第一步的位置：调用方收到就不再用这条连接、改选别的副本，已经发出的照样等到应答。
 *
 * <p>由 Dubbo 扩展点装上（{@code META-INF/dubbo}），凡是用 {@code @DubboService} 导出的进程都有；只动本模块自己开的端口。
 */
public final class GoAwayBeforeUnexport extends DeployListenerAdapter<ModuleModel> implements ModuleDeployListener {

    private static final Logger log = LoggerFactory.getLogger(GoAwayBeforeUnexport.class);

    /** 发出 GOAWAY 之后留给调用方看到它的时间，与 C++/Go 版注销之后等的 1 秒相同。 */
    static final Duration SETTLE = Duration.ofSeconds(1);

    @Override
    public void onStopping(ModuleModel module) {
        int told = 0;
        for (RemotingServer server : PortUnificationExchanger.getServers().values()) {
            if (server.getUrl().getOrDefaultModuleModel() != module) {
                continue;
            }
            server.startClose(); // 之后连上来的当场关掉
            for (Channel channel : server.getChannels()) {
                channel.close(); // Triple 连接上是优雅关闭：发 GOAWAY，流都做完才真正断开
                told++;
            }
        }
        if (told == 0) {
            return;
        }
        log.info("dubbo provider is stopping, callers told to go away connections={}", told);
        try {
            Thread.sleep(SETTLE.toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
