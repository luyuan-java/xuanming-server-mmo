package com.game.chat;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.chat.metrics.ChatMetrics;
import com.game.chat.service.ChatService;
import com.game.chat.store.JdbcChatStore;
import com.game.proto.chat.ChatChannelType;
import com.game.proto.chat.ChatMessage;
import com.game.proto.chat.ChatRetractedNotify;
import com.game.proto.chat.PublishSystemWorldNoticeRequest;
import com.game.proto.chat.PublishSystemWorldNoticeResponse;
import com.game.proto.chat.PullChatHistoryRequest;
import com.game.proto.chat.RetractWorldChatRequest;
import com.game.proto.chat.RetractWorldChatResponse;
import com.game.proto.chat.SystemWorldNoticeTemplate;
import com.game.table.ChatErrorTip;
import com.game.table.CommonErrorTip;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** 服务间的两个入口（系统公告、撤回世界消息）经提供方走到真实 SQL。 */
class ChatInternalServiceProviderTest {

    private final List<ChatMessage> published = new ArrayList<>();
    private final List<ChatRetractedNotify> retracted = new ArrayList<>();

    /** 每次新建存储与服务，等同于换一个副本。 */
    private ChatService replica(ChatSqlFixture f) {
        ChatProperties rules = JdbcChatAuthorityTest.rules();
        return new ChatService(new JdbcChatStore(f.source, f.authority, rules), new ChatMetrics(new SimpleMeterRegistry()), rules, null,
                new ChatService.WorldPublisher() {
                    @Override
                    public void publishMessage(ChatMessage message) {
                        published.add(message);
                    }

                    @Override
                    public void publishRetracted(ChatRetractedNotify notify) {
                        retracted.add(notify);
                    }
                });
    }

    @Test
    void 系统公告进世界历史_同一播报号换副本重发也只播一次_入参不合格拒收() throws Exception {
        PublishSystemWorldNoticeRequest notice = PublishSystemWorldNoticeRequest.newBuilder()
                .setNoticeId("jh_duel:88001:streak")
                .setTemplateId(SystemWorldNoticeTemplate.SYSTEM_WORLD_NOTICE_JIANGHU_DUEL_STREAK_MILESTONE)
                .setBattleId(88001L).setActorAName("清风").setActorBName("明月").setStreakCount(3).setTeamSize(1).build();
        try (var f = new ChatSqlFixture(JdbcChatAuthorityTest.rules())) {
            f.player(7, "A", 7);
            try (ChatService service = replica(f)) {
                PublishSystemWorldNoticeResponse first = new ChatInternalServiceProvider(service).publishSystemWorldNotice(notice).join();
                assertThat(first.getErrorMessage().getId()).isZero();
                assertThat(first.getDeduplicated()).isFalse();
            }
            try (ChatService service = replica(f)) {
                ChatInternalServiceProvider provider = new ChatInternalServiceProvider(service);
                PublishSystemWorldNoticeResponse again = provider.publishSystemWorldNotice(notice).join();
                assertThat(again.getErrorMessage().getId()).isZero();
                assertThat(again.getDeduplicated()).isTrue();
                assertThat(published).hasSize(1);
                assertThat(published.get(0).getContent()).contains("清风").contains("明月");
                assertThat(published.get(0).getSenderPlayerId()).isZero();

                assertThat(service.pull(JdbcChatAuthorityTest.actor("A", 7), PullChatHistoryRequest.newBuilder()
                                .setChannel(ChatChannelType.CHAT_CHANNEL_TYPE_WORLD).build(), 3500).toCompletableFuture().join().getMessagesList())
                        .isEqualTo(published);

                assertThat(provider.publishSystemWorldNotice(PublishSystemWorldNoticeRequest.getDefaultInstance()).join().getErrorMessage().getId())
                        .isEqualTo(CommonErrorTip.common_error.kInvalidParameter_VALUE);
            }
        }
    }

    @Test
    void 撤回世界消息_首次撤回并广播_重复撤回照样成功但不再广播_没有这条回消息不存在() throws Exception {
        try (var f = new ChatSqlFixture(JdbcChatAuthorityTest.rules()); ChatService service = replica(f)) {
            f.player(7, "A", 7);
            long sentMs = f.clock.get();
            JdbcChatAuthorityTest.send(f, JdbcChatAuthorityTest.actor("A", 7), JdbcChatAuthorityTest.request("w", "bad words", 0));
            ChatInternalServiceProvider provider = new ChatInternalServiceProvider(service);
            RetractWorldChatRequest request = RetractWorldChatRequest.newBuilder().setSenderPlayerId(7).setSendTimeMs(sentMs).setReason(" ops ").build();

            RetractWorldChatResponse first = provider.retractWorldChat(request).join();
            assertThat(first.getErrorMessage().getId()).isZero();
            assertThat(first.getRetracted()).isTrue();
            RetractWorldChatResponse again = provider.retractWorldChat(request).join();
            assertThat(again.getErrorMessage().getId()).isZero();
            assertThat(again.getRetracted()).isFalse();
            assertThat(retracted).containsExactly(ChatRetractedNotify.newBuilder().setChannel(ChatChannelType.CHAT_CHANNEL_TYPE_WORLD)
                    .setSenderPlayerId(7).setSendTimeMs(sentMs).setReason("ops").build());

            assertThat(provider.retractWorldChat(request.toBuilder().setSendTimeMs(sentMs + 1).build()).join().getErrorMessage().getId())
                    .isEqualTo(ChatErrorTip.chat_error.kChatMessageNotFound_VALUE);
            assertThat(provider.retractWorldChat(RetractWorldChatRequest.getDefaultInstance()).join().getErrorMessage().getId())
                    .isEqualTo(CommonErrorTip.common_error.kInvalidParameter_VALUE);
        }
    }
}
