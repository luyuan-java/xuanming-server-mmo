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
import com.google.protobuf.ByteString;
import java.io.IOException;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.apache.dubbo.config.ProtocolConfig;
import org.apache.dubbo.config.ReferenceConfig;
import org.apache.dubbo.config.RegistryConfig;
import org.apache.dubbo.config.ServiceConfig;
import org.junit.jupiter.api.Test;

/**
 * {@link GoAwayBeforeUnexport}：调用方列着两个副本的地址，其中一个停机，期间打来的请求一个都不能失败（真 Triple，每一方各在自己的 Dubbo
 * 框架模型里，等价于三个进程）。没有这个监听器时，停机的副本先撤第一个服务、再等第二个服务空闲，这段时间打给第一个服务的请求全部失败。
 */
class GoAwayBeforeUnexportTest {

    private static final int FAST = 1;
    /** 半秒后才答：停机开始时还在途。 */
    private static final int SLOW = 2;
    private static final int SLOW_CALLS = 32;

    /** 假后端：应答体是自己的名字。 */
    private record Replica(String name, CountDownLatch slowReceived) implements ClientMessageService {

        @Override
        public CompletableFuture<ClientReply> handle(ClientCall call) {
            ClientReply reply = ClientReply.newBuilder().setBody(ByteString.copyFromUtf8(name)).build();
            if (call.getMessageId() != SLOW) {
                return CompletableFuture.completedFuture(reply);
            }
            slowReceived.countDown();
            return CompletableFuture.supplyAsync(() -> reply, CompletableFuture.delayedExecutor(500, TimeUnit.MILLISECONDS));
        }

        @Override
        public CompletableFuture<Ack> sessionClosed(SessionClosed event) {
            return CompletableFuture.completedFuture(Ack.getDefaultInstance());
        }

        @Override
        public CompletableFuture<Ack> abandonEnter(AbandonedEnter event) {
            return CompletableFuture.completedFuture(Ack.getDefaultInstance());
        }
    }

    @Test
    void 停一个副本_两个服务上持续打来的请求一个不失败_已经发出的照样拿到应答() throws Exception {
        try (IsolatedDubboModule leaving = IsolatedDubboModule.create("game-api-test-leaving", Duration.ofMillis(600));
                IsolatedDubboModule staying = IsolatedDubboModule.create("game-api-test-staying");
                IsolatedDubboModule caller = IsolatedDubboModule.create("game-api-test-caller")) {
            // Dubbo 销毁 Triple 协议时会关掉整个 JVM 的端口（登记处是静态的）。多留一个应用，停 leaving 就走不到那一步，staying 的端口不受牵连
            leaving.module().getApplicationModel().getFrameworkModel().newApplication();
            CountDownLatch slowReceived = new CountDownLatch(SLOW_CALLS);
            String replicas = "tri://127.0.0.1:" + export(leaving, new Replica("leaving", slowReceived))
                    + ";tri://127.0.0.1:" + export(staying, new Replica("staying", slowReceived));
            ClientMessageService friend = reference(caller, DubboGroups.FRIEND, replicas);
            ClientMessageService guild = reference(caller, DubboGroups.GUILD, replicas);
            Set<String> answered = new HashSet<>();
            for (int i = 0; i < 1000 && answered.size() < 2; i++) {
                answered.add(answer(friend.handle(call(FAST))));
            }
            assertThat(answered).as("停机之前两个副本都在接活").containsExactlyInAnyOrder("leaving", "staying");
            List<CompletableFuture<ClientReply>> inFlight =
                    IntStream.range(0, SLOW_CALLS).mapToObj(i -> friend.handle(call(SLOW))).toList();
            assertThat(slowReceived.await(10, TimeUnit.SECONDS)).isTrue();

            // Spring 关上下文时 Dubbo 就是这样停的。0.15 秒后开始打：避开 GOAWAY 正在路上的那一瞬间；断开 1 秒后调用方会试着重连，在那之前收手
            long started = System.nanoTime();
            Thread stopping = Thread.ofPlatform().start(leaving.module()::destroy);
            Thread.sleep(150);
            while (System.nanoTime() - started < TimeUnit.MILLISECONDS.toNanos(900)) {
                assertThat(answer(friend.handle(call(FAST)))).isEqualTo("staying");
                assertThat(answer(guild.handle(call(FAST)))).isEqualTo("staying");
            }

            Set<String> finished = new HashSet<>();
            for (CompletableFuture<ClientReply> reply : inFlight) {
                finished.add(answer(reply));
            }
            assertThat(finished).as("停机的副本把手上的做完了").contains("leaving");
            stopping.join(TimeUnit.SECONDS.toMillis(20));
            assertThat(stopping.isAlive()).isFalse();
        }
    }

    private static ClientCall call(int messageId) {
        return ClientCall.newBuilder().setMessageId(messageId).build();
    }

    private static String answer(CompletableFuture<ClientReply> reply) throws Exception {
        return reply.get(10, TimeUnit.SECONDS).getBody().toStringUtf8();
    }

    /** 同一个端口上导出两个服务（同一接口、两个 group），返回端口。 */
    private static int export(IsolatedDubboModule dubbo, ClientMessageService ref) throws IOException {
        int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        for (String group : List.of(DubboGroups.FRIEND, DubboGroups.GUILD)) {
            ProtocolConfig protocol = new ProtocolConfig("tri", port);
            protocol.setHost("127.0.0.1");
            ServiceConfig<ClientMessageService> service = new ServiceConfig<>(dubbo.module());
            service.setInterface(ClientMessageService.class);
            service.setRef(ref);
            service.setGroup(group);
            service.setRegister(false);
            service.setRegistry(new RegistryConfig(RegistryConfig.NO_AVAILABLE));
            service.setProtocol(protocol);
            service.export();
        }
        return port;
    }

    private static ClientMessageService reference(IsolatedDubboModule dubbo, String group, String url) {
        ReferenceConfig<ClientMessageService> reference = new ReferenceConfig<>(dubbo.module());
        reference.setInterface(ClientMessageService.class);
        reference.setGroup(group);
        reference.setUrl(url);
        reference.setCheck(false);
        reference.setRetries(0);
        reference.setTimeout(5_000);
        return reference.get();
    }
}
