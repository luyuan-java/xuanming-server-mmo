package com.game.api.rpc;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.api.ClientMessageService;
import com.game.api.DubboGroups;
import com.game.api.asset.IsolatedDubboModule;
import com.game.api.proto.AbandonedEnter;
import com.game.api.proto.Ack;
import com.game.api.proto.ClientCall;
import com.game.api.proto.ClientReply;
import com.game.api.proto.SessionClosed;
import com.game.api.proto.SessionContext;
import com.google.protobuf.ByteString;
import java.io.IOException;
import java.net.ServerSocket;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.dubbo.config.ProtocolConfig;
import org.apache.dubbo.config.ReferenceConfig;
import org.apache.dubbo.config.RegistryConfig;
import org.apache.dubbo.config.ServiceConfig;
import org.apache.dubbo.remoting.Constants;
import org.apache.dubbo.remoting.RemotingServer;
import org.apache.dubbo.remoting.exchange.PortUnificationExchanger;
import org.junit.jupiter.api.Test;

/**
 * 金丝雀大区的 gate 拿到的地址表是「稳定版副本;金丝雀副本」（K8s 清单渲染出来就是这样）。这里用真 Triple 走完一个金丝雀副本的一生：
 * 还没起来 → 起来 → 撤掉，每一方各在自己的 Dubbo 框架模型里，等价于三个进程。
 *
 * <p>只测选路器自己的方法测不出两件事，都真的错过：直连地址时 Dubbo 不给地址表建选路链，选路器根本不会被调到；选路结果会和原列表按下标
 * 求交，另建一个列表返回就会选到别的副本上（所以金丝雀副本故意排在地址表的第二个）。
 */
class DirectAddressRoutingClusterTest {

    private static final int CALLS = 40;

    /** 假后端：应答体是自己的名字，另数收到几条会话通知。 */
    private record Replica(String name, AtomicInteger notices) implements ClientMessageService {

        @Override
        public CompletableFuture<ClientReply> handle(ClientCall call) {
            return CompletableFuture.completedFuture(ClientReply.newBuilder().setBody(ByteString.copyFromUtf8(name)).build());
        }

        @Override
        public CompletableFuture<Ack> sessionClosed(SessionClosed event) {
            notices.incrementAndGet();
            return CompletableFuture.completedFuture(Ack.getDefaultInstance());
        }

        @Override
        public CompletableFuture<Ack> abandonEnter(AbandonedEnter event) {
            notices.incrementAndGet();
            return CompletableFuture.completedFuture(Ack.getDefaultInstance());
        }
    }

    @Test
    void 金丝雀会话有金丝雀副本就只去那里_没有就去稳定版_稳定会话始终不去() throws Exception {
        int stablePort = freePort();
        int canaryPort = freePort();
        Replica stable = new Replica("stable", new AtomicInteger());
        Replica canary = new Replica("canary", new AtomicInteger());
        try (IsolatedDubboModule stableProcess = IsolatedDubboModule.create("game-api-test-stable");
                IsolatedDubboModule canaryProcess = IsolatedDubboModule.create("game-api-test-canary");
                IsolatedDubboModule gate = IsolatedDubboModule.create("game-api-test-canary-gate")) {
            export(stableProcess, stablePort, stable);
            ClientMessageService backend = reference(gate,
                    "tri://127.0.0.1:" + stablePort + ";tri://127.0.0.1:" + canaryPort + "?release.track=canary");

            for (int i = 0; i < CALLS; i++) {
                assertThat(answer(backend, "canary")).as("金丝雀副本还没起来").isEqualTo("stable");
                assertThat(answer(backend, "stable")).isEqualTo("stable");
            }

            export(canaryProcess, canaryPort, canary);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (!answer(backend, "canary").equals("canary")) { // 引用自己连上，不用重启 gate
                assertThat(System.nanoTime()).as("金丝雀副本起来 30 秒了还没人去").isLessThan(deadline);
                Thread.sleep(100);
            }
            for (int i = 0; i < CALLS; i++) {
                assertThat(answer(backend, "canary")).isEqualTo("canary");
                assertThat(answer(backend, "stable")).isEqualTo("stable");
            }
            SessionContext canarySession = session("canary");
            backend.sessionClosed(SessionClosed.newBuilder().setSession(canarySession).build()).get(10, TimeUnit.SECONDS);
            backend.abandonEnter(AbandonedEnter.newBuilder().setSession(canarySession).build()).get(10, TimeUnit.SECONDS);
            assertThat(canary.notices().get()).as("同一条会话的结束与未送达通知也去金丝雀").isEqualTo(2);
            assertThat(stable.notices().get()).isZero();

            for (RemotingServer server : PortUnificationExchanger.getServers().values()) {
                if (server.getUrl().getPort() == canaryPort) {
                    server.close(); // 进程没了：端口和连接一起没有。销毁它的 Dubbo 模型会把整个 JVM 的端口都关掉，稳定版也没了
                }
            }
            for (int i = 0; i < CALLS; i++) {
                assertThat(answer(backend, "canary")).as("金丝雀副本撤掉了，一次都不失败").isEqualTo("stable");
                assertThat(answer(backend, "stable")).isEqualTo("stable");
            }
        }
    }

    private static String answer(ClientMessageService backend, String track) throws Exception {
        ClientCall call = ClientCall.newBuilder().setSession(session(track)).setMessageId(1).build();
        return backend.handle(call).get(10, TimeUnit.SECONDS).getBody().toStringUtf8();
    }

    private static SessionContext session(String track) {
        return SessionContext.newBuilder().setGateNodeId(3).setSessionId(7).setZoneId(1).setPlayerId(42).setReleaseTrack(track).build();
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static void export(IsolatedDubboModule dubbo, int port, ClientMessageService ref) {
        ProtocolConfig protocol = new ProtocolConfig("tri", port);
        protocol.setHost("127.0.0.1");
        ServiceConfig<ClientMessageService> service = new ServiceConfig<>(dubbo.module());
        service.setInterface(ClientMessageService.class);
        service.setRef(ref);
        service.setGroup(DubboGroups.LOGIN);
        service.setRegister(false);
        service.setRegistry(new RegistryConfig(RegistryConfig.NO_AVAILABLE));
        service.setProtocol(protocol);
        service.export();
    }

    /** 与 gate 的引用一样：不检查、不重试；重连间隔调到 1 秒，免得等生产的 5 秒。 */
    private static ClientMessageService reference(IsolatedDubboModule dubbo, String url) {
        ReferenceConfig<ClientMessageService> reference = new ReferenceConfig<>(dubbo.module());
        reference.setInterface(ClientMessageService.class);
        reference.setGroup(DubboGroups.LOGIN);
        reference.setUrl(url);
        reference.setCheck(false);
        reference.setRetries(0);
        reference.setTimeout(5_000);
        reference.setParameters(new HashMap<>(Map.of(Constants.HEARTBEAT_KEY, "1000", Constants.LEAST_RECONNECT_DURATION_KEY, "1000")));
        return reference.get();
    }
}
