package com.game.chat.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import com.game.api.proto.SessionContext;
import com.game.chat.ChatProperties;
import com.game.chat.metrics.ChatMetrics;
import com.game.chat.store.JdbcChatStore;
import com.game.common.release.ReleaseTrack;
import com.game.proto.chat.ChatChannelType;
import com.game.proto.chat.ChatMessage;
import com.game.proto.chat.PullChatHistoryRequest;
import com.game.proto.chat.SendChatRequest;
import com.game.proto.content_guard.CheckTextResponse;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import org.junit.jupiter.api.Test;

/** 碰存储之前的纯校验；落库之后的行为在 {@code JdbcChatAuthorityTest} 与 {@code ChatSafetyAndModerationTest}。 */
class ChatServiceTest {

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final JdbcChatStore store = mock(JdbcChatStore.class);
    private final ChatService service = new ChatService(store, new ChatMetrics(registry),
            new ChatProperties(512, 5, 200, null, 20, 50, null, List.of("坏词")), null, ChatService.WorldPublisher.NOOP);

    private static SessionContext session(long player) {
        return SessionContext.newBuilder().setPlayerId(player).setAccount("A").setOwnerRevision(1).build();
    }

    private static SendChatRequest world(String content, String requestId) {
        return SendChatRequest.newBuilder().setRequestId(requestId).setMessage(ChatMessage.newBuilder()
                .setChannel(ChatChannelType.CHAT_CHANNEL_TYPE_WORLD).setContent(content)).build();
    }

    private static SendChatRequest privateTo(long target) {
        return SendChatRequest.newBuilder().setMessage(ChatMessage.newBuilder()
                .setChannel(ChatChannelType.CHAT_CHANNEL_TYPE_PRIVATE).setTargetPlayerId(target).setContent("hi")).build();
    }

    private int send(long sender, SendChatRequest request) {
        return service.send(session(sender), request, 1000).toCompletableFuture().join().getErrorMessage().getId();
    }

    private int pull(long self, int channel, long peer) {
        return service.pull(session(self), PullChatHistoryRequest.newBuilder().setChannelValue(channel).setPeerPlayerId(peer).build(), 1000)
                .toCompletableFuture().join().getErrorMessage().getId();
    }

    private double count(String meter, String channel, String outcome) {
        return registry.get(meter).tag("channel", channel).tag("outcome", outcome).counter().count();
    }

    @Test
    void 平台补审是全服的后台工作_金丝雀副本不认领也不登记读数() {
        for (ReleaseTrack track : ReleaseTrack.values()) {
            SimpleMeterRegistry meters = new SimpleMeterRegistry();
            new ChatService(store, new ChatMetrics(meters), new ChatProperties(512, 5, 200, null, 20, 50, null, List.of()),
                    (scene, player, text, async) -> CheckTextResponse.getDefaultInstance(), ChatService.WorldPublisher.NOOP, null, track).close();
            assertThat(meters.find("game.gauge.refresh.max.age.seconds").gauge() != null).as(track.value()).isEqualTo(track.isStable());
        }
    }

    @Test
    void 发言的校验次序与拒绝码_全部不碰存储() {
        assertThat(send(0, world("hi", ""))).isEqualTo(1005);                         // 没有会话
        assertThat(send(1, SendChatRequest.getDefaultInstance())).isEqualTo(1005);   // 缺 message
        assertThat(send(1, privateTo(0))).isEqualTo(1005);
        assertThat(send(1, privateTo(1))).isEqualTo(1005);                           // 私聊自己
        for (ChatChannelType channel : List.of(ChatChannelType.CHAT_CHANNEL_TYPE_TEAM, ChatChannelType.CHAT_CHANNEL_TYPE_SYSTEM,
                ChatChannelType.CHAT_CHANNEL_TYPE_UNSPECIFIED)) {
            assertThat(send(1, SendChatRequest.newBuilder().setMessage(ChatMessage.newBuilder().setChannel(channel)
                    .setContent("x")).build())).as(channel.name()).isEqualTo(1006);
        }
        assertThat(send(1, SendChatRequest.newBuilder().setMessage(ChatMessage.newBuilder().setChannelValue(9)
                .setContent("x")).build())).isEqualTo(1005);                         // 本版本不认识的枚举数值
        assertThat(send(1, world("x".repeat(513), ""))).isEqualTo(1010);
        assertThat(send(1, world("汉".repeat(171), ""))).isEqualTo(1010);            // 按字节数：513
        assertThat(send(1, world("坏词".repeat(86), ""))).isEqualTo(1010);           // 516 字节；打码会变短，不能拿打码后的长度过关
        assertThat(send(1, world(" 　\t ", ""))).isEqualTo(1010);                    // 去空白后为空
        assertThat(send(1, world("hi", "r".repeat(65)))).isEqualTo(1005);
        assertThat(send(1, SendChatRequest.newBuilder().setMessage(world("hi", "").getMessage().toBuilder()
                .setUnknownFields(com.google.protobuf.UnknownFieldSet.newBuilder().addField(500, com.google.protobuf.UnknownFieldSet.Field.newBuilder()
                        .addLengthDelimited(com.google.protobuf.ByteString.copyFrom(new byte[9000])).build()).build())).build()))
                .as("整条请求超长").isEqualTo(1005);
        verifyNoInteractions(store);
        assertThat(count("game.chat.sends", "unknown", "bad_request")).isEqualTo(1);
        assertThat(count("game.chat.sends", "world", "no_session")).isEqualTo(1);
        assertThat(count("game.chat.sends", "world", "too_long")).isEqualTo(4);
    }

    @Test
    void 拉取的校验与拒绝码_全部不碰存储() {
        assertThat(pull(0, ChatChannelType.CHAT_CHANNEL_TYPE_WORLD_VALUE, 0)).isEqualTo(1005);
        assertThat(pull(1, ChatChannelType.CHAT_CHANNEL_TYPE_PRIVATE_VALUE, 0)).isEqualTo(1005);
        assertThat(pull(1, ChatChannelType.CHAT_CHANNEL_TYPE_PRIVATE_VALUE, 1)).isEqualTo(1005);
        assertThat(pull(1, ChatChannelType.CHAT_CHANNEL_TYPE_TEAM_VALUE, 0)).isEqualTo(1006);
        assertThat(pull(1, 9, 0)).isEqualTo(1005);
        verifyNoInteractions(store);
        assertThat(count("game.chat.pulls", "private", "bad_request")).isEqualTo(2);
    }

    @Test
    void 拉取条数_0取缺省_超上限与无符号大数都压到上限() {
        assertThat(service.clampLimit(0)).isEqualTo(20);
        assertThat(service.clampLimit(7)).isEqualTo(7);
        assertThat(service.clampLimit(51)).isEqualTo(50);
        assertThat(service.clampLimit(-1)).isEqualTo(50);
    }
}
