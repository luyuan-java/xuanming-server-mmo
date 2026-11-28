package com.game.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.game.chat.metrics.ChatMetrics;
import com.game.chat.service.ChatService;
import com.game.chat.store.JdbcChatStore;
import com.game.common.GameNamespace;
import com.game.discovery.RedisKeys;
import com.game.proto.chat.ChatMessage;
import com.game.proto.chat.ChatRetractedNotify;
import com.game.proto.chat.PublishSystemWorldNoticeRequest;
import com.game.proto.chat.PublishSystemWorldNoticeResponse;
import com.game.proto.chat.SystemWorldNoticeTemplate;
import com.game.table.CommonErrorTip;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** ChatInternalServiceProvider 内部全服系统播报 RPC 单测：正常广播、按 notice_id 幂等去重与非法入参拒收。 */
class ChatInternalServiceProviderTest {

    @Test
    void publishSystemWorldNotice_publishesOnceDeduplicatesAndRejectsInvalid() {
        List<ChatMessage> published = new ArrayList<>();
        ChatService.WorldPublisher publisher = new ChatService.WorldPublisher() {
            @Override
            public void publishMessage(ChatMessage message) {
                published.add(message);
            }

            @Override
            public void publishRetracted(ChatRetractedNotify notify) {
            }
        };
        ChatProperties props = new ChatProperties(null, null, null, null, null, null, null, null, List.of());
        ChatService service = new ChatService(
                mock(JdbcChatStore.class),
                new ChatMetrics(new SimpleMeterRegistry()),
                props,
                new RedisKeys(GameNamespace.of("game")),
                null,
                publisher);
        try {
            ChatInternalServiceProvider provider = new ChatInternalServiceProvider(service);

            PublishSystemWorldNoticeRequest req = PublishSystemWorldNoticeRequest.newBuilder()
                    .setNoticeId("jh_duel:88001:streak")
                    .setTemplateId(SystemWorldNoticeTemplate.SYSTEM_WORLD_NOTICE_JIANGHU_DUEL_STREAK_MILESTONE)
                    .setBattleId(88001L)
                    .setActorAName("清风")
                    .setActorBName("明月")
                    .setStreakCount(3)
                    .setTeamSize(1)
                    .build();

            PublishSystemWorldNoticeResponse first = provider.publishSystemWorldNotice(req).join();
            assertThat(first.getErrorMessage().getId()).isZero();
            assertThat(first.getDeduplicated()).isFalse();
            assertThat(published).hasSize(1);
            assertThat(published.get(0).getContent()).contains("清风").contains("明月");

            PublishSystemWorldNoticeResponse second = provider.publishSystemWorldNotice(req).join();
            assertThat(second.getErrorMessage().getId()).isZero();
            assertThat(second.getDeduplicated()).isTrue();
            assertThat(published).hasSize(1);

            PublishSystemWorldNoticeResponse bad = provider.publishSystemWorldNotice(
                    PublishSystemWorldNoticeRequest.getDefaultInstance()).join();
            assertThat(bad.getErrorMessage().getId()).isEqualTo(CommonErrorTip.common_error.kInvalidParameter_VALUE);
        } finally {
            service.close();
        }
    }
}
