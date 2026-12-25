package com.game.chat;

import com.game.api.ContentGuardService;
import com.game.api.DubboGroups;
import com.game.chat.metrics.ChatMetrics;
import com.game.chat.service.ChatService;
import com.game.chat.store.JdbcChatStore;
import com.game.common.token.DubboCallAuth;
import com.game.contract.MessageIdRegistry;
import com.game.discovery.RedisKeys;
import com.game.proto.MessageContent;
import com.game.proto.chat.ChatMessage;
import com.game.proto.chat.ChatRetractedNotify;
import com.game.proto.content_guard.CheckTextRequest;
import com.game.proto.content_guard.CheckTextResponse;
import com.game.proto.content_guard.TextScene;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.dubbo.config.annotation.DubboReference;
import org.apache.dubbo.config.annotation.Method;
import org.redisson.api.RTopic;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.ByteArrayCodec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** game-chat 的装配：这里是唯一读配置、碰外部系统的地方。 */
@Configuration(proxyBeanMethods = false)
public class ChatConfiguration {

    private static final Logger log = LoggerFactory.getLogger(ChatConfiguration.class);

    @Bean
    public MessageIdRegistry messageIdRegistry() {
        return MessageIdRegistry.loadFromClasspath();
    }

    @Bean
    public ChatMetrics chatMetrics(MeterRegistry meterRegistry) {
        return new ChatMetrics(meterRegistry);
    }

    /** 生产世界频道实时消息与撤回广播发布器（经 Redis pub/sub 投递各 game-gate；至多一次，失败不阻塞 SQL 主链路）。 */
    @Bean
    @ConditionalOnMissingBean(ChatService.WorldPublisher.class)
    public ChatService.WorldPublisher redisWorldPublisher(ObjectProvider<RedissonClient> redissonProvider,
                                                          RedisKeys keys, MessageIdRegistry registry) {
        RedissonClient redisson = redissonProvider.getIfAvailable();
        if (redisson == null) {
            return ChatService.WorldPublisher.NOOP;
        }
        int notifyWorldChatId = registry.requireId("ClientPlayerChat", "NotifyWorldChat");
        int notifyWorldChatRetractedId = registry.requireId("ClientPlayerChat", "NotifyWorldChatRetracted");
        RTopic topic = redisson.getTopic(keys.chatWorldTopic(), ByteArrayCodec.INSTANCE);
        return redisWorldPublisher(topic, notifyWorldChatId, notifyWorldChatRetractedId);
    }

    static ChatService.WorldPublisher redisWorldPublisher(RTopic topic, int notifyWorldChatId, int notifyWorldChatRetractedId) {
        return new ChatService.WorldPublisher() {
            @Override
            public void publishMessage(ChatMessage message) {
                if (message == null) {
                    return;
                }
                publishEnvelope(topic, notifyWorldChatId, message.toByteString());
            }

            @Override
            public void publishRetracted(ChatRetractedNotify notify) {
                if (notify == null) {
                    return;
                }
                publishEnvelope(topic, notifyWorldChatRetractedId, notify.toByteString());
            }
        };
    }

    private static void publishEnvelope(RTopic topic, int messageId, com.google.protobuf.ByteString payload) {
        byte[] encoded = MessageContent.newBuilder()
                .setMessageId(messageId)
                .setSerializedMessage(payload)
                .build()
                .toByteArray();
        try {
            topic.publishAsync(encoded).whenComplete((receivers, err) -> {
                if (err != null) {
                    log.warn("world chat pub/sub publish failed message_id={}: {}", messageId, err.toString());
                }
            });
        } catch (RuntimeException e) {
            log.warn("world chat pub/sub publish failed message_id={}: {}", messageId, e.toString());
        }
    }

    @Bean(destroyMethod = "close")
    @org.springframework.context.annotation.DependsOn("chatSqlReady")
    public ChatService chatService(JdbcChatStore store, ChatMetrics metrics, ChatProperties props,
                                   ObjectProvider<ChatService.TextGuard> textGuard,
                                   ObjectProvider<ChatService.WorldPublisher> worldPublisher,
                                   @org.springframework.beans.factory.annotation.Value("${game.run-mode:prod}") String runMode) {
        return new ChatService(store, metrics, props,
                resolveTextGuard(textGuard.getIfAvailable(), com.game.common.RunMode.parse(runMode)),
                worldPublisher.getIfAvailable(() -> ChatService.WorldPublisher.NOOP));
    }

    static ChatService.TextGuard resolveTextGuard(ChatService.TextGuard configured, com.game.common.RunMode runMode) {
        if (configured != null || runMode != com.game.common.RunMode.PROD) {
            return configured;
        }
        log.warn("[chat] game.chat.content-guard-enabled is off in prod mode, every chat message will be rejected");
        return (scene, playerId, text, allowAsyncPlatform) -> {
            throw new IllegalStateException("content guard disabled in prod");
        };
    }

    /** 显式开启 game.chat.content-guard-enabled=true 时接入内容安全 Dubbo 服务。 */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty(name = "game.chat.content-guard-enabled", havingValue = "true")
    static class ContentGuardClientConfiguration {

        // 补审单独给 4 秒：审核服务自己给外部平台留 2.5 秒，这边要等得比它久
        @DubboReference(group = DubboGroups.CONTENT_GUARD, url = "${game.dubbo.content-guard-url:}", check = false, timeout = 1500, retries = 0,
                methods = @Method(name = "checkPlatformText", timeout = 4000, retries = 0),
                parameters = {org.apache.dubbo.remoting.Constants.HEARTBEAT_KEY, com.game.api.rpc.DubboReconnectParameters.HEARTBEAT_MS,
                        org.apache.dubbo.remoting.Constants.LEAST_RECONNECT_DURATION_KEY, com.game.api.rpc.DubboReconnectParameters.LEAST_RECONNECT_MS})
        private ContentGuardService contentGuardService;

        @Bean
        ChatService.TextGuard chatTextGuard() {
            return new ChatService.TextGuard() {
                @Override
                public CheckTextResponse check(TextScene scene, long playerId, String text, boolean allowAsyncPlatform) {
                    return contentGuardService.checkText(CheckTextRequest.newBuilder()
                            .setScene(scene)
                            .setPlayerId(playerId)
                            .setText(text)
                            .setAsyncPlatform(allowAsyncPlatform)
                            .build());
                }

                @Override
                public CheckTextResponse checkPlatform(TextScene scene, long playerId, String text) {
                    return contentGuardService.checkPlatformText(CheckTextRequest.newBuilder()
                            .setScene(scene)
                            .setPlayerId(playerId)
                            .setText(text)
                            .build());
                }
            };
        }
    }

    @Bean
    public ChatDispatcher chatDispatcher(MessageIdRegistry registry, ChatService service, ChatMetrics metrics,
                                         ChatProperties props) {
        ChatDispatcher dispatcher = new ChatDispatcher(registry, service, metrics, props.requestBudget().toMillis());
        log.info("[chat] Client messages routed={} max_content_bytes={} rate_per_second={} history={} rows / {}", dispatcher.routedMessageIds(),
                props.maxContentBytes(), props.rateLimitPerSecond(), props.historyMaxEntries(), props.historyTtl());
        return dispatcher;
    }

    /** Dubbo 调用鉴权密钥的启动检查（fail-fast）；签名 / 校验在 game-api 的 Dubbo 过滤器里。 */
    @Bean
    public DubboCallAuth dubboCallAuth() {
        return DubboCallAuth.requireFromEnvValue(System.getenv(DubboCallAuth.SECRET_ENV));
    }
}
