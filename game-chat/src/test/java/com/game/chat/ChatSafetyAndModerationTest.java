package com.game.chat;

import static org.junit.jupiter.api.Assertions.*;

import com.game.api.proto.ClientCall;
import com.game.api.proto.SessionContext;
import com.game.chat.metrics.ChatMetrics;
import com.game.chat.service.ChatService;
import com.game.chat.store.JdbcChatStore;
import com.game.contract.MessageIdRegistry;
import com.game.player.store.state.AppearanceState;
import com.game.player.store.state.PlayerState;
import com.game.proto.chat.ChatChannelType;
import com.game.proto.chat.ChatMessage;
import com.game.proto.chat.ChatRetractedNotify;
import com.game.proto.chat.PullChatHistoryRequest;
import com.game.proto.chat.PullChatHistoryResponse;
import com.game.proto.chat.ReportChatRequest;
import com.game.proto.chat.ReportChatResponse;
import com.game.proto.chat.RetractWorldChatRequest;
import com.game.proto.chat.RetractWorldChatResponse;
import com.game.proto.chat.SendChatRequest;
import com.game.proto.chat.SendChatResponse;
import com.game.proto.content_guard.CheckTextResponse;
import com.game.proto.content_guard.TextCategory;
import com.game.proto.content_guard.TextScene;
import com.game.proto.content_guard.TextVerdict;
import com.game.table.ChatErrorTip;
import com.game.table.CommonErrorTip;
import com.google.protobuf.ByteString;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

/** 聊天举报(433)、世界撤回(434/435)、内容安全接入、异步复检撤回与反刷屏门槛回归。 */
class ChatSafetyAndModerationTest {

    private static final MessageIdRegistry REGISTRY = MessageIdRegistry.loadFromClasspath();

    private static SessionContext session(long playerId, String account) {
        return SessionContext.newBuilder().setPlayerId(playerId).setAccount(account).setOwnerRevision(1).build();
    }

    private static SendChatRequest worldReq(String reqId, String content) {
        return SendChatRequest.newBuilder().setRequestId(reqId)
                .setMessage(ChatMessage.newBuilder()
                        .setChannel(ChatChannelType.CHAT_CHANNEL_TYPE_WORLD).setContent(content)).build();
    }

    private static SendChatRequest privateReq(String reqId, long target, String content) {
        return SendChatRequest.newBuilder().setRequestId(reqId)
                .setMessage(ChatMessage.newBuilder()
                        .setChannel(ChatChannelType.CHAT_CHANNEL_TYPE_PRIVATE)
                        .setTargetPlayerId(target).setContent(content)).build();
    }

    private static ChatProperties safetyProps(int worldCooldownMs, int worldMinLevel,
            int spamWindowMs, int spamMaxSenders, int spamMaxPerSender,
            int newAgeHours, int newDailyPrivateLimit) {
        return new ChatProperties(512, 20, 200, Duration.ofDays(7), 20, 50, Duration.ofMillis(3500), List.of(),
                worldCooldownMs, worldMinLevel, spamWindowMs, spamMaxSenders, spamMaxPerSender,
                newAgeHours, newDailyPrivateLimit, false);
    }

    private static int sendTip(ChatService service, SessionContext from, SendChatRequest request) throws Exception {
        return service.send(from, request, 3500).toCompletableFuture().get(5, TimeUnit.SECONDS).getErrorMessage().getId();
    }

    private static List<String> worldTexts(ChatService service, SessionContext reader, int limit) throws Exception {
        return service.pull(reader, PullChatHistoryRequest.newBuilder().setChannel(ChatChannelType.CHAT_CHANNEL_TYPE_WORLD).setLimit(limit).build(), 3500)
                .toCompletableFuture().get(5, TimeUnit.SECONDS).getMessagesList().stream().map(ChatMessage::getContent).toList();
    }

    /** 这张表最早一行的到期列与给定的毫秒时刻是同一刻（UTC）。 */
    private static void assertRetention(ChatSqlFixture f, String table, long acceptedMs) {
        assertEquals(LocalDateTime.ofInstant(Instant.ofEpochMilli(acceptedMs), ZoneOffset.UTC),
                f.sql.queryForObject("SELECT MIN(accepted_at) FROM " + table, LocalDateTime.class), table);
    }

    @Test
    void 举报与世界撤回走正式Dispatcher并保持追加只读与幂等() throws Exception {
        var props = safetyProps(0, 0, 0, 0, 0, 0, 0);
        try (var f = new ChatSqlFixture(props)) {
            f.player(10, "A", 1);
            f.player(20, "B", 1);
            f.player(30, "C", 1);
            var s10 = session(10, "A");
            var s20 = session(20, "B");
            var s30 = session(30, "C");

            List<ChatMessage> published = new ArrayList<>();
            List<ChatRetractedNotify> retracted = new ArrayList<>();
            ChatService.WorldPublisher publisher = new ChatService.WorldPublisher() {
                @Override public void publishMessage(ChatMessage m) { published.add(m); }
                @Override public void publishRetracted(ChatRetractedNotify n) { retracted.add(n); }
            };
            var metrics = new ChatMetrics(new SimpleMeterRegistry());
            try (var service = new ChatService(f.store, metrics, props, null, publisher)) {
                var dispatcher = new ChatDispatcher(REGISTRY, service, metrics, 3500);
                assertEquals(3, dispatcher.routedMessageIds().size());

                // 发送一条世界消息与一条 10->20 私聊消息
                long worldTs = f.clock.get();
                var sendWorld = SendChatResponse.parseFrom(dispatcher.dispatch(ClientCall.newBuilder()
                        .setSession(s10).setMessageId(REGISTRY.requireId("ClientPlayerChat", "SendChat"))
                        .setBody(worldReq("w1", "world hello").toByteString()).build()).get(5, TimeUnit.SECONDS).getBody());
                assertEquals(0, sendWorld.getErrorMessage().getId());
                assertEquals(1, published.size());
                assertEquals(worldTs, published.getFirst().getSendTimeMs());

                f.clock.addAndGet(500);
                long privTs = f.clock.get();
                var sendPriv = SendChatResponse.parseFrom(dispatcher.dispatch(ClientCall.newBuilder()
                        .setSession(s10).setMessageId(REGISTRY.requireId("ClientPlayerChat", "SendChat"))
                        .setBody(privateReq("p1", 20, "secret msg").toByteString()).build()).get(5, TimeUnit.SECONDS).getBody());
                assertEquals(0, sendPriv.getErrorMessage().getId());

                // 20 举报世界消息：成功且重复举报幂等
                int reportId = REGISTRY.requireId("ClientPlayerChat", "ReportChat");
                var repWorld = ReportChatRequest.newBuilder()
                        .setChannel(ChatChannelType.CHAT_CHANNEL_TYPE_WORLD)
                        .setTargetSenderPlayerId(10).setSendTimeMs(worldTs).setReason(1).setDetail("  ad  ").build();
                assertEquals(0, ReportChatResponse.parseFrom(dispatcher.dispatch(ClientCall.newBuilder()
                        .setSession(s20).setMessageId(reportId).setBody(repWorld.toByteString()).build())
                        .get(5, TimeUnit.SECONDS).getBody()).getErrorMessage().getId());
                assertEquals(0, ReportChatResponse.parseFrom(dispatcher.dispatch(ClientCall.newBuilder()
                        .setSession(s20).setMessageId(reportId).setBody(repWorld.toByteString()).build())
                        .get(5, TimeUnit.SECONDS).getBody()).getErrorMessage().getId());
                assertEquals(1, f.sql.queryForObject("SELECT COUNT(*) FROM chat_report", Integer.class));
                assertRetention(f, "chat_report", f.clock.get());
                assertRetention(f, "chat_send_authority", worldTs);

                // 20 举报 10->20 私聊成功；30（第三者）举报 10->20 私聊回消息不存在(18006)
                var repPriv = ReportChatRequest.newBuilder()
                        .setChannel(ChatChannelType.CHAT_CHANNEL_TYPE_PRIVATE)
                        .setTargetSenderPlayerId(10).setSendTimeMs(privTs).setReason(2).build();
                assertEquals(0, ReportChatResponse.parseFrom(dispatcher.dispatch(ClientCall.newBuilder()
                        .setSession(s20).setMessageId(reportId).setBody(repPriv.toByteString()).build())
                        .get(5, TimeUnit.SECONDS).getBody()).getErrorMessage().getId());
                assertEquals(ChatErrorTip.chat_error.kChatMessageNotFound_VALUE,
                        ReportChatResponse.parseFrom(dispatcher.dispatch(ClientCall.newBuilder()
                                .setSession(s30).setMessageId(reportId).setBody(repPriv.toByteString()).build())
                                .get(5, TimeUnit.SECONDS).getBody()).getErrorMessage().getId());

                // 非法举报原因(0/5)或说明超长(>200字节)回 1005
                assertEquals(CommonErrorTip.common_error.kInvalidParameter_VALUE,
                        ReportChatResponse.parseFrom(dispatcher.dispatch(ClientCall.newBuilder()
                                .setSession(s20).setMessageId(reportId)
                                .setBody(repWorld.toBuilder().setReason(5).build().toByteString()).build())
                                .get(5, TimeUnit.SECONDS).getBody()).getErrorMessage().getId());
                assertEquals(CommonErrorTip.common_error.kInvalidParameter_VALUE,
                        ReportChatResponse.parseFrom(dispatcher.dispatch(ClientCall.newBuilder()
                                .setSession(s20).setMessageId(reportId)
                                .setBody(repWorld.toBuilder().setDetail("x".repeat(201)).build().toByteString()).build())
                                .get(5, TimeUnit.SECONDS).getBody()).getErrorMessage().getId());

                // 客户端上行 434 RetractWorldChat（CLIENT_RPC_SERVER_ONLY）必须被 ChatDispatcher 拦截回信封 1003，不得执行撤回
                int retractId = REGISTRY.requireId("ClientPlayerChat", "RetractWorldChat");
                var retractReq = RetractWorldChatRequest.newBuilder()
                        .setSenderPlayerId(10).setSendTimeMs(worldTs).setReason("ops_remove").build();
                var clientBlocked = dispatcher.dispatch(ClientCall.newBuilder()
                        .setSession(s20).setMessageId(retractId).setBody(retractReq.toByteString()).build())
                        .get(5, TimeUnit.SECONDS);
                assertEquals(CommonErrorTip.common_error.kServiceUnavailable_VALUE, clientBlocked.getTipId());
                assertTrue(clientBlocked.getBody().isEmpty());
                assertEquals(0, retracted.size());

                // 内部调用 service.retractWorld：首次 retracted=true 并广播；二次幂等 retracted=false 不重复广播；不存在回 18006
                var r1 = service.retractWorld(retractReq, 3500).toCompletableFuture().get(5, TimeUnit.SECONDS);
                assertEquals(0, r1.getErrorMessage().getId());
                assertTrue(r1.getRetracted());
                assertEquals(1, retracted.size());
                assertEquals("ops_remove", retracted.getFirst().getReason());

                var r2 = service.retractWorld(retractReq, 3500).toCompletableFuture().get(5, TimeUnit.SECONDS);
                assertEquals(0, r2.getErrorMessage().getId());
                assertFalse(r2.getRetracted());
                assertEquals(1, retracted.size());

                var rMissing = service.retractWorld(retractReq.toBuilder().setSendTimeMs(999999).build(), 3500)
                        .toCompletableFuture().get(5, TimeUnit.SECONDS);
                assertEquals(ChatErrorTip.chat_error.kChatMessageNotFound_VALUE, rMissing.getErrorMessage().getId());

                // 拉取世界历史不再返回已撤回条目，但原件表行仍在（追加只读）
                var history = PullChatHistoryResponse.parseFrom(dispatcher.dispatch(ClientCall.newBuilder()
                        .setSession(s20).setMessageId(REGISTRY.requireId("ClientPlayerChat", "PullChatHistory"))
                        .setBody(PullChatHistoryRequest.newBuilder()
                                .setChannel(ChatChannelType.CHAT_CHANNEL_TYPE_WORLD).build().toByteString()).build())
                        .get(5, TimeUnit.SECONDS).getBody());
                assertEquals(0, history.getMessagesCount());
                assertEquals(2, f.sql.queryForObject("SELECT COUNT(*) FROM chat_send_authority", Integer.class));
            }
        }
    }

    @Test
    void 内容安全打码拒绝不可用重放幂等与世界异步复检撤回() throws Exception {
        var props = safetyProps(0, 0, 0, 0, 0, 0, 0);
        try (var f = new ChatSqlFixture(props)) {
            f.player(10, "A", 1);
            var s10 = session(10, "A");
            var meterRegistry = new SimpleMeterRegistry();
            var metrics = new ChatMetrics(meterRegistry);

            AtomicReference<CheckTextResponse> nextCheck = new AtomicReference<>();
            AtomicReference<CheckTextResponse> nextPlatform = new AtomicReference<>();
            List<ChatRetractedNotify> retracted = new ArrayList<>();

            ChatService.TextGuard guard = new ChatService.TextGuard() {
                @Override
                public CheckTextResponse check(TextScene scene, long playerId, String text, boolean allowAsyncPlatform) {
                    return nextCheck.get();
                }

                @Override
                public CheckTextResponse checkPlatform(TextScene scene, long playerId, String text) {
                    return nextPlatform.get();
                }
            };
            ChatService.WorldPublisher publisher = new ChatService.WorldPublisher() {
                @Override public void publishRetracted(ChatRetractedNotify n) { retracted.add(n); }
            };

            try (var service = new ChatService(f.store, metrics, props, guard, publisher, Runnable::run)) {
                // 1. 广告/联系方式拒绝 -> 18005
                nextCheck.set(CheckTextResponse.newBuilder()
                        .setVerdict(TextVerdict.TEXT_VERDICT_REJECT).setCategory(TextCategory.TEXT_CATEGORY_AD).build());
                assertEquals(ChatErrorTip.chat_error.kChatContactRejected_VALUE,
                        service.send(s10, worldReq("r-ad", "加微123"), 3500).toCompletableFuture().get().getErrorMessage().getId());

                // 2. 涉政拒绝 -> 18000
                nextCheck.set(CheckTextResponse.newBuilder()
                        .setVerdict(TextVerdict.TEXT_VERDICT_REJECT).setCategory(TextCategory.TEXT_CATEGORY_POLITICS).build());
                assertEquals(ChatErrorTip.chat_error.kChatContentRejected_VALUE,
                        service.send(s10, worldReq("r-pol", "bad"), 3500).toCompletableFuture().get().getErrorMessage().getId());

                // 3. 不可用 fail-closed -> 18001（并被 Dispatcher 计为 INTERNAL_ERROR）
                nextCheck.set(null);
                var unavailResp = service.send(s10, worldReq("r-down", "hello"), 3500).toCompletableFuture().get();
                assertEquals(ChatErrorTip.chat_error.kChatContentCheckUnavailable_VALUE, unavailResp.getErrorMessage().getId());
                assertEquals(ChatMetrics.RequestResult.INTERNAL_ERROR, ChatDispatcher.resultOf(unavailResp));

                // 4. 打码通过 -> 落库打码正文，重放同 request_id 即使后续词库变拒也幂等成功
                nextCheck.set(CheckTextResponse.newBuilder()
                        .setVerdict(TextVerdict.TEXT_VERDICT_PASS).build());
                assertEquals(0, service.send(s10, worldReq("r-replay", "original"), 3500).toCompletableFuture().get().getErrorMessage().getId());
                nextCheck.set(CheckTextResponse.newBuilder()
                        .setVerdict(TextVerdict.TEXT_VERDICT_REJECT).setCategory(TextCategory.TEXT_CATEGORY_POLITICS).build());
                assertEquals(0, service.send(s10, worldReq("r-replay", "original"), 3500).toCompletableFuture().get().getErrorMessage().getId());
                assertEquals(1.0, meterRegistry.get("game.chat.sends").tag("channel", "world").tag("outcome", "duplicate").counter().count());

                f.clock.addAndGet(1000);
                nextCheck.set(CheckTextResponse.newBuilder()
                        .setVerdict(TextVerdict.TEXT_VERDICT_MASKED).setMaskedText("hi ***").build());
                assertEquals(0, service.send(s10, worldReq("r-mask", "hi bad"), 3500).toCompletableFuture().get().getErrorMessage().getId());
                var hist = service.pull(s10, PullChatHistoryRequest.newBuilder()
                        .setChannel(ChatChannelType.CHAT_CHANNEL_TYPE_WORLD).build(), 3500).toCompletableFuture().get();
                assertEquals("hi ***", hist.getMessages(0).getContent());

                // 5. 世界频道短超时放行 + 异步外部平台复检判拒 -> 自动写撤回表并广播撤回通知、拉取不可见
                f.clock.addAndGet(1000);
                long pendingTs = f.clock.get();
                nextCheck.set(CheckTextResponse.newBuilder()
                        .setVerdict(TextVerdict.TEXT_VERDICT_PASS).setPendingPlatformReview(true).build());
                nextPlatform.set(CheckTextResponse.newBuilder()
                        .setVerdict(TextVerdict.TEXT_VERDICT_REJECT).setCategory(TextCategory.TEXT_CATEGORY_PORN).build());
                assertEquals(0, service.send(s10, worldReq("r-async", "sneaky text"), 3500).toCompletableFuture().get().getErrorMessage().getId());
                assertEquals(0, retracted.size());
                assertEquals(1, service.runPlatformRecheckOnce());
                assertEquals(1, retracted.size());
                assertEquals(pendingTs, retracted.getFirst().getSendTimeMs());
                assertEquals("platform_async_reject", retracted.getFirst().getReason());
                var histAfter = service.pull(s10, PullChatHistoryRequest.newBuilder()
                        .setChannel(ChatChannelType.CHAT_CHANNEL_TYPE_WORLD).build(), 3500).toCompletableFuture().get();
                assertTrue(histAfter.getMessagesList().stream().noneMatch(m -> m.getSendTimeMs() == pendingTs));
            }
        }
    }

    @Test
    void 世界冷却_最低等级_跨副本重复刷屏与新号每日私聊上限() throws Exception {
        var props = safetyProps(
                5_000,   // 世界冷却 5s
                10,      // 世界最低等级 10
                60_000,  // 重复刷屏窗 60s
                2,       // 同窗最多 2 名其他发送者
                2,       // 同窗单人最多 2 次
                24,      // 24h 内算新号
                2        // 新号每日最多私聊 2 个不同目标
        );
        try (var f = new ChatSqlFixture(props)) {
            f.clock.set(1_700_000_000_000L);
            long baseMs = f.clock.get();
            f.player(1, "A", 1, 5, baseMs - 1_000);             // 低等级新号
            f.player(2, "B", 1, 20, baseMs - 1_000);            // 达标新号
            f.player(3, "C", 1, 20, baseMs - 48 * 3_600_000L);  // 老号
            f.player(4, "D", 1, 20, baseMs - 48 * 3_600_000L);
            var meterRegistry = new SimpleMeterRegistry();
            var metrics = new ChatMetrics(meterRegistry);
            try (var service = new ChatService(f.store, metrics, props, null, ChatService.WorldPublisher.NOOP)) {
                // 1. 等级不足 -> 18002
                assertEquals(ChatErrorTip.chat_error.kChatLevelTooLow_VALUE,
                        service.send(session(1, "A"), worldReq("lvl1", "hi world"), 3500)
                                .toCompletableFuture().get().getErrorMessage().getId());

                // 2. 世界冷却：达标账号 2 首条成功，1s 后再发世界被拒(1008 world_cooldown)，但发私聊不受世界冷却影响
                assertEquals(0, service.send(session(2, "B"), worldReq("cd1", "unique msg one"), 3500)
                        .toCompletableFuture().get().getErrorMessage().getId());
                f.clock.addAndGet(1_000);
                assertEquals(CommonErrorTip.common_error.kRateLimitExceeded_VALUE,
                        service.send(session(2, "B"), worldReq("cd2", "unique msg two"), 3500)
                                .toCompletableFuture().get().getErrorMessage().getId());
                assertEquals(1.0, meterRegistry.get("game.chat.sends")
                        .tag("channel", "world").tag("outcome", "world_cooldown").counter().count());

                // 3. 新号每日私聊不同目标上限（2 人）：发给 1、3 及再次发给 1 都允许，第 3 个不同目标 4 被拒(18004)
                assertEquals(0, service.send(session(2, "B"), privateReq("p1", 1, "hello one"), 3500)
                        .toCompletableFuture().get().getErrorMessage().getId());
                assertEquals(0, service.send(session(2, "B"), privateReq("p2", 3, "hello three"), 3500)
                        .toCompletableFuture().get().getErrorMessage().getId());
                assertEquals(0, service.send(session(2, "B"), privateReq("p3", 1, "again one"), 3500)
                        .toCompletableFuture().get().getErrorMessage().getId());
                assertEquals(ChatErrorTip.chat_error.kChatPrivateTargetLimit_VALUE,
                        service.send(session(2, "B"), privateReq("p4", 4, "hello four"), 3500)
                                .toCompletableFuture().get().getErrorMessage().getId());
                // 老号(3)不受新号私聊上限约束
                assertEquals(0, service.send(session(3, "C"), privateReq("old1", 1, "old to 1"), 3500)
                        .toCompletableFuture().get().getErrorMessage().getId());
                assertEquals(0, service.send(session(3, "C"), privateReq("old2", 2, "old to 2"), 3500)
                        .toCompletableFuture().get().getErrorMessage().getId());
                assertEquals(0, service.send(session(3, "C"), privateReq("old3", 4, "old to 4"), 3500)
                        .toCompletableFuture().get().getErrorMessage().getId());

                // 4. 跨副本重复刷屏：忽略全角/大小写/标点差异；同人超 2 次拒(18003)，不同发送者满 2 人后第 3 人拒(18003)
                assertEquals(0, service.send(session(3, "C"), worldReq("sp1", "ＡＢＣ-1234567!"), 3500)
                        .toCompletableFuture().get().getErrorMessage().getId());
                f.clock.addAndGet(6_000);
                assertEquals(0, service.send(session(3, "C"), worldReq("sp2", "abc 1234567?"), 3500)
                        .toCompletableFuture().get().getErrorMessage().getId());
                f.clock.addAndGet(6_000);
                assertEquals(ChatErrorTip.chat_error.kChatDuplicateSpam_VALUE,
                        service.send(session(3, "C"), worldReq("sp3", "AbC，1234567"), 3500)
                                .toCompletableFuture().get().getErrorMessage().getId());
                // 另一账号 4 发一次成功（others=1 < 2），再由账号 2 发被拒（others={3,4} size=2 >= 2）
                assertEquals(0, service.send(session(4, "D"), worldReq("sp4", "abc1234567"), 3500)
                        .toCompletableFuture().get().getErrorMessage().getId());
                assertEquals(ChatErrorTip.chat_error.kChatDuplicateSpam_VALUE,
                        service.send(session(2, "B"), worldReq("sp5", "ABC 1234567"), 3500)
                                .toCompletableFuture().get().getErrorMessage().getId());
                assertRetention(f, "chat_repeat_event", baseMs);
                assertRetention(f, "chat_private_daily_target", baseMs + 1_000);

                // 短句几个人说得一样是常态，不算刷屏
                f.clock.addAndGet(6_000);
                assertEquals(0, service.send(session(3, "C"), worldReq("hi3", "大家晚上好"), 3500)
                        .toCompletableFuture().get().getErrorMessage().getId());
                assertEquals(0, service.send(session(4, "D"), worldReq("hi4", "大家晚上好！"), 3500)
                        .toCompletableFuture().get().getErrorMessage().getId());
                assertEquals(0, service.send(session(2, "B"), worldReq("hi2", "大家晚上好~"), 3500)
                        .toCompletableFuture().get().getErrorMessage().getId());
            }
        }
    }

    @Test
    void 配置绑定新阈值并校验边界() {
        ChatProperties bound = new Binder(new MapConfigurationPropertySource(Map.of(
                "game.chat.world-channel-cooldown-ms", "5000",
                "game.chat.world-min-level", "15",
                "game.chat.duplicate-spam-window-ms", "30000",
                "game.chat.duplicate-spam-max-senders", "3",
                "game.chat.duplicate-spam-max-per-sender", "2",
                "game.chat.new-account-age-hours", "24",
                "game.chat.new-account-daily-private-limit", "5",
                "game.chat.content-guard-enabled", "true")))
                .bind("game.chat", Bindable.of(ChatProperties.class)).get();
        assertEquals(5000, bound.worldChannelCooldownMs());
        assertEquals(15, bound.worldMinLevel());
        assertEquals(30000, bound.duplicateSpamWindowMs());
        assertEquals(3, bound.duplicateSpamMaxSenders());
        assertEquals(2, bound.duplicateSpamMaxPerSender());
        assertEquals(24, bound.newAccountAgeHours());
        assertEquals(5, bound.newAccountDailyPrivateLimit());
        assertTrue(bound.contentGuardEnabled());

        assertThrows(Exception.class, () -> new Binder(new MapConfigurationPropertySource(Map.of(
                "game.chat.world-min-level", "1001")))
                .bind("game.chat", Bindable.of(ChatProperties.class)));
    }

    @Test
    void 世界异步平台补审持久化防崩溃丢单_租期互斥与三次不可用后放弃() throws Exception {
        var props = safetyProps(0, 0, 0, 0, 0, 0, 0);
        try (var f = new ChatSqlFixture(props)) {
            f.clock.set(1_700_000_000_000L);
            f.player(10, "A", 1);
            var s10 = session(10, "A");
            var meterRegistry = new SimpleMeterRegistry();
            var metrics = new ChatMetrics(meterRegistry);

            AtomicReference<CheckTextResponse> nextPlatform = new AtomicReference<>();
            List<String> platformSeenTexts = new ArrayList<>();
            List<ChatRetractedNotify> retracted = new ArrayList<>();
            ChatService.TextGuard guard = new ChatService.TextGuard() {
                @Override
                public CheckTextResponse check(TextScene scene, long playerId, String text, boolean allowAsyncPlatform) {
                    // 打码放行但标记 pending_platform_review=true，验证持久化补审送给平台的是未打码原文
                    return CheckTextResponse.newBuilder()
                            .setVerdict(TextVerdict.TEXT_VERDICT_MASKED)
                            .setMaskedText("hi ***")
                            .setPendingPlatformReview(true)
                            .build();
                }

                @Override
                public CheckTextResponse checkPlatform(TextScene scene, long playerId, String text) {
                    platformSeenTexts.add(text);
                    return nextPlatform.get();
                }
            };
            ChatService.WorldPublisher publisher = new ChatService.WorldPublisher() {
                @Override public void publishRetracted(ChatRetractedNotify n) { retracted.add(n); }
            };

            // 1. 副本 A 发完消息、还没轮到补审就崩溃
            long msg1Ts = f.clock.get();
            try (var replicaA = new ChatService(f.store, metrics, props, guard, publisher, Runnable::run)) {
                assertEquals(0, replicaA.send(s10, worldReq("crash-1", "raw secret bad"), 3500)
                        .toCompletableFuture().get(5, TimeUnit.SECONDS).getErrorMessage().getId());
            }
            assertEquals(1, f.sql.queryForObject("SELECT COUNT(*) FROM chat_platform_recheck", Integer.class));
            assertEquals(0, f.sql.queryForObject("SELECT COUNT(*) FROM chat_platform_recheck_done", Integer.class));
            assertRetention(f, "chat_platform_recheck", msg1Ts);

            // 2. 副本 B 接手补审：拿到的是原始未打码正文，判拒后撤回并记结局 RETRACTED(2)
            nextPlatform.set(CheckTextResponse.newBuilder()
                    .setVerdict(TextVerdict.TEXT_VERDICT_REJECT).setCategory(TextCategory.TEXT_CATEGORY_PORN).build());
            f.clock.addAndGet(5_000L);
            try (var replicaB = new ChatService(new JdbcChatStore(f.source, f.authority, props), metrics, props, guard, publisher, Runnable::run)) {
                assertEquals(1, replicaB.runPlatformRecheckOnce());
                assertEquals(List.of("raw secret bad"), platformSeenTexts);
                assertEquals(1, retracted.size());
                assertEquals(msg1Ts, retracted.getFirst().getSendTimeMs());
                assertEquals(2, f.sql.queryForObject(
                        "SELECT outcome FROM chat_platform_recheck_done WHERE sender_player_id=10 AND accepted_ms=?",
                        Integer.class, msg1Ts));
                // 到期时刻跟着消息走，不是跟着补审走
                for (String table : List.of("chat_platform_recheck_claim", "chat_platform_recheck_done", "chat_world_retraction")) {
                    assertRetention(f, table, msg1Ts);
                }
                // 再次扫描不再重复认领
                assertEquals(0, replicaB.runPlatformRecheckOnce());
            }

            // 3. 租期互斥与最多 3 次不可用后记 GAVE_UP(3)
            f.clock.addAndGet(1_000L);
            long msg2Ts = f.clock.get();
            nextPlatform.set(null); // 模拟平台持续不可用
            try (var replicaC = new ChatService(f.store, metrics, props, guard, publisher, Runnable::run)) {
                assertEquals(0, replicaC.send(s10, worldReq("retry-1", "flaky platform"), 3500)
                        .toCompletableFuture().get(5, TimeUnit.SECONDS).getErrorMessage().getId());
                // 第 1 次认领（attempt=0）不可用
                assertEquals(1, replicaC.runPlatformRecheckOnce());
                // 20s 租期内其他副本不得重复认领
                f.clock.addAndGet(10_000L);
                assertEquals(0, replicaC.runPlatformRecheckOnce());
                // 过 20s 租期认领 attempt=1，仍不可用
                f.clock.addAndGet(15_000L);
                assertEquals(1, replicaC.runPlatformRecheckOnce());
                // 再过 20s 认领 attempt=2，仍不可用
                f.clock.addAndGet(25_000L);
                assertEquals(1, replicaC.runPlatformRecheckOnce());
                // 再过 20s 尝试次数耗尽（3/3），记 GAVE_UP(3) 并终止重试
                f.clock.addAndGet(25_000L);
                assertEquals(1, replicaC.runPlatformRecheckOnce());
                assertEquals(3, f.sql.queryForObject(
                        "SELECT outcome FROM chat_platform_recheck_done WHERE sender_player_id=10 AND accepted_ms=?",
                        Integer.class, msg2Ts));
                assertEquals(3, f.sql.queryForObject(
                        "SELECT COUNT(*) FROM chat_platform_recheck_claim WHERE sender_player_id=10 AND accepted_ms=?",
                        Integer.class, msg2Ts));
                assertEquals(1.0, meterRegistry.get("game.chat.world.platform.rechecks")
                        .tag("outcome", "gave_up").counter().count());
                assertEquals(0, replicaC.runPlatformRecheckOnce());
            }
        }
    }

    @Test
    void 平台一时不可用_等重试的不占名额_新消息照样补审_积压再久也不丢() throws Exception {
        var props = safetyProps(0, 0, 0, 0, 0, 0, 0);
        try (var f = new ChatSqlFixture(props)) {
            f.clock.set(1_700_000_000_000L);
            f.player(10, "A", 1);
            var s10 = session(10, "A");
            var meterRegistry = new SimpleMeterRegistry();
            AtomicReference<CheckTextResponse> platform = new AtomicReference<>();
            List<String> asked = new ArrayList<>();
            ChatService.TextGuard guard = new ChatService.TextGuard() {
                @Override
                public CheckTextResponse check(TextScene scene, long playerId, String text, boolean allowAsyncPlatform) {
                    return CheckTextResponse.newBuilder().setVerdict(TextVerdict.TEXT_VERDICT_PASS).setPendingPlatformReview(true).build();
                }

                @Override
                public CheckTextResponse checkPlatform(TextScene scene, long playerId, String text) {
                    asked.add(text);
                    return platform.get();
                }
            };
            try (var service = new ChatService(f.store, new ChatMetrics(meterRegistry), props, guard, ChatService.WorldPublisher.NOOP, Runnable::run)) {
                long firstMs = f.clock.get();
                for (int i = 0; i < 16; i++) {
                    assertEquals(0, sendTip(service, s10, worldReq("m" + i, "text " + i)));
                    f.clock.addAndGet(100);
                }
                assertEquals(16, service.runPlatformRecheckOnce()); // 一整批都没有结论，进入租期

                assertEquals(0, sendTip(service, s10, worldReq("late", "late text")));
                f.clock.addAndGet(100);
                asked.clear();
                assertEquals(1, service.runPlatformRecheckOnce());
                assertEquals(List.of("late text"), asked);
                var lag = meterRegistry.get("game.chat.world.platform.recheck.lag.seconds").gauge();
                assertEquals((f.clock.get() - firstMs) / 1000.0, lag.value(), 1e-6);

                f.clock.addAndGet(20 * 60_000L);
                platform.set(CheckTextResponse.newBuilder().setVerdict(TextVerdict.TEXT_VERDICT_PASS).build());
                assertEquals(16, service.runPlatformRecheckOnce());
                assertEquals(1, service.runPlatformRecheckOnce());
                assertEquals(0, service.runPlatformRecheckOnce());
                assertEquals(17, f.sql.queryForObject("SELECT COUNT(*) FROM chat_platform_recheck_done WHERE outcome=1", Integer.class));
                assertEquals(0.0, lag.value());
            }
        }
    }

    @Test
    void 等级与聊天外观从库里读_低等级不送检_存档解不开照样能发() throws Exception {
        var props = safetyProps(0, 10, 0, 0, 0, 0, 0);
        try (var f = new ChatSqlFixture(props)) {
            f.player(1, "A", 1, 9, 1);
            f.player(2, "B", 1, 10, 1);
            f.player(3, "C", 1, 10, 1);
            f.sql.update("INSERT INTO player_state(player_id,data) VALUES(?,?)", 2, PlayerState.newBuilder().setAppearance(AppearanceState.newBuilder()
                    .setShowcaseCosmeticOwnedBits(ByteString.copyFrom(new byte[] {1}))
                    .putEquippedShowcaseCosmetics(3, 31).putEquippedShowcaseCosmetics(4, 41)).build().toByteArray());
            f.sql.update("INSERT INTO player_state(player_id,data) VALUES(?,?)", 3, new byte[] {-1});
            List<Long> reviewed = new ArrayList<>();
            List<ChatMessage> published = new ArrayList<>();
            ChatService.WorldPublisher publisher = new ChatService.WorldPublisher() {
                @Override public void publishMessage(ChatMessage m) { published.add(m); }
            };
            try (var service = new ChatService(f.store, new ChatMetrics(new SimpleMeterRegistry()), props, (scene, player, text, async) -> {
                reviewed.add(player);
                return CheckTextResponse.newBuilder().setVerdict(TextVerdict.TEXT_VERDICT_PASS).build();
            }, publisher, Runnable::run)) {
                assertEquals(ChatErrorTip.chat_error.kChatLevelTooLow_VALUE, sendTip(service, session(1, "A"), worldReq("a", "hello from a")));
                assertEquals(0, sendTip(service, session(2, "B"), worldReq("b", "hello from b")));
                assertEquals(0, sendTip(service, session(3, "C"), worldReq("c", "hello from c")));

                assertEquals(List.of(2L, 3L), reviewed);
                assertEquals(List.of(31, 0), published.stream().map(ChatMessage::getBubbleSkinId).toList());
                assertEquals(List.of(41, 0), published.stream().map(ChatMessage::getShareCardSkinId).toList());
            }
        }
    }

    @Test
    void 世界历史按发送者分段存_合并按时刻_撤回的先滤掉再截断() throws Exception {
        var props = safetyProps(0, 0, 0, 0, 0, 0, 0);
        try (var f = new ChatSqlFixture(props);
             var service = new ChatService(f.store, new ChatMetrics(new SimpleMeterRegistry()), props, null, ChatService.WorldPublisher.NOOP)) {
            long firstMs = f.clock.get();
            for (long id = 1; id <= 9; id++) {
                f.player(id, "P" + id, 1);
                assertEquals(0, sendTip(service, session(id, "P" + id), worldReq("r", "m" + id)));
                f.clock.addAndGet(10);
            }
            assertEquals(8, f.sql.queryForObject("SELECT COUNT(DISTINCT stream_key) FROM chat_send_authority", Integer.class));
            // 流键写在每条消息行里，换了键旧历史就读不到（docs/design/launch-irreversible-parameters.md 1.10）
            for (var golden : Map.of(3, "world-v3:3", 8, "world-v3:0", 9, "world-v3:1").entrySet()) {
                assertEquals(golden.getValue(), new String(f.sql.queryForObject("SELECT stream_key FROM chat_send_authority WHERE player_id=?",
                        byte[].class, golden.getKey()), StandardCharsets.UTF_8));
            }
            assertEquals(List.of("m9", "m8", "m7"), worldTexts(service, session(1, "P1"), 3));
            for (long id : List.of(9L, 7L)) {
                assertTrue(service.retractWorld(RetractWorldChatRequest.newBuilder().setSenderPlayerId(id).setSendTimeMs(firstMs + (id - 1) * 10).build(), 3500)
                        .toCompletableFuture().get(5, TimeUnit.SECONDS).getRetracted());
            }
            assertEquals(List.of("m8", "m6", "m5"), worldTexts(service, session(1, "P1"), 3));
        }
    }
}
