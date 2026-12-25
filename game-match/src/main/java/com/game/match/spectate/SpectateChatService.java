package com.game.match.spectate;

import com.game.api.proto.SessionContext;
import com.game.common.deadline.Deadline;
import com.game.match.dispatch.MatchMethodHandler;
import com.game.match.dispatch.MatchMethods;
import com.game.proto.TipInfoMessage;
import com.game.proto.content_guard.CheckTextResponse;
import com.game.proto.content_guard.TextScene;
import com.game.proto.match.BattleSpectateChatRole;
import com.game.proto.match.PullBattleSpectateChatRequest;
import com.game.proto.match.PullBattleSpectateChatResponse;
import com.game.proto.match.SendBattleSpectateChatRequest;
import com.game.proto.match.SendBattleSpectateChatResponse;
import com.game.table.CommonErrorTip;
import com.game.table.MatchErrorTip;
import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.function.BiFunction;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 局外人观战公开交流室（587 SendBattleSpectateChat / 588 PullBattleSpectateChat，与 Go {@code spectate_chat_logic.go} 逐条对齐）：
 * <ul>
 *   <li>开不开放、谁在场上、打完没有，都按开局时冻结的房间事实判（{@link SpectateRooms}），不信客户端；关掉交流不影响观战；</li>
 *   <li>参战双方与观众共用同一条消息流，服务端按参战名单标身份；</li>
 *   <li>自由文本必经 {@link TextGuard}（{@code TEXT_SCENE_CHAT_WORLD}），审核不可用就拒收。</li>
 * </ul>
 */
public final class SpectateChatService {

    /** 内容安全审核端口；null 仅限非 PROD 没启用审核的场景。 */
    @FunctionalInterface
    public interface TextGuard {
        CheckTextResponse check(TextScene scene, long playerId, String text);
    }

    private static final Logger log = LoggerFactory.getLogger(SpectateChatService.class);
    private static final int ERR_INTERNAL = MatchErrorTip.match_error.kMatchInternal_VALUE;
    private static final int MAX_SENDER_NAME_CODEPOINTS = 16;
    /** 存储键至多留多久（秒）：一场最长一小时，加备战两分钟与一分钟余量。 */
    private static final int MAX_TTL_SECONDS = 3_780;
    /** 存储键留到本场截止之后多久（秒）。 */
    private static final int TTL_AFTER_DEADLINE_SECONDS = 300;

    private final SpectateRooms rooms;
    private final SpectateChatHub hub;
    private final TextGuard textGuard;
    private final BiFunction<Long, Deadline, String> publicNames;
    private final LongSupplier clockMs;
    private final ShortCache<Long, SpectateChatHub.Room> feeds;

    public SpectateChatService(SpectateRooms rooms, SpectateChatHub hub, TextGuard textGuard,
                               BiFunction<Long, Deadline, String> publicNames, LongSupplier clockMs) {
        this.rooms = Objects.requireNonNull(rooms, "rooms");
        this.hub = Objects.requireNonNull(hub, "hub");
        this.textGuard = textGuard;
        this.publicNames = Objects.requireNonNull(publicNames, "publicNames");
        this.clockMs = Objects.requireNonNull(clockMs, "clockMs");
        this.feeds = new ShortCache<>(SpectateRooms.FEED_TTL_MS, SpectateRooms.CACHED_BATTLES, clockMs);
    }

    public SendBattleSpectateChatResponse send(long playerId, SendBattleSpectateChatRequest req, Deadline deadline) {
        long nowMs = clockMs.getAsLong();
        long battleId = req.getBattleId();
        SendBattleSpectateChatResponse.Builder reply = SendBattleSpectateChatResponse.newBuilder().setServerTimeMs(nowMs);
        if (playerId == 0L) {
            return reply.setErrorMessage(tip(ERR_INTERNAL)).build();
        }
        reply.setBattleId(battleId);
        String content = sanitizeContent(req.getContent());
        if (battleId == 0L || content.isEmpty() || tooLong(content)) {
            return reply.setErrorMessage(tip(CommonErrorTip.common_error.kInvalidParameter_VALUE)).build();
        }
        SpectateRooms.Room room;
        try {
            room = rooms.load(battleId);
        } catch (RuntimeException e) {
            log.error("[spectate-chat] send could not load battle={}", Long.toUnsignedString(battleId), e);
            return reply.setErrorMessage(tip(ERR_INTERNAL)).build();
        }
        if (room == null) {
            return reply.setErrorMessage(tip(MatchErrorTip.match_error.kMatchBattleNotWatchable_VALUE)).setBattleEnded(true).build();
        }
        if (!room.publicVisible() || !room.chatEnabled()) {
            return reply.setErrorMessage(tip(MatchErrorTip.match_error.kMatchSpectateChatDisabled_VALUE)).setBattleEnded(room.ended()).build();
        }
        reply.setEnabled(true);
        if (room.ended()) {
            return reply.setErrorMessage(tip(MatchErrorTip.match_error.kMatchSpectateChatEnded_VALUE)).setBattleEnded(true).build();
        }

        if (textGuard != null) {
            CheckTextResponse checked;
            try {
                checked = Objects.requireNonNull(textGuard.check(TextScene.TEXT_SCENE_CHAT_WORLD, playerId, content), "content guard reply");
            } catch (RuntimeException e) {
                log.warn("[spectate-chat] content guard unavailable battle={}: {}", Long.toUnsignedString(battleId), e.getMessage());
                checked = CheckTextResponse.getDefaultInstance();
            }
            switch (checked.getVerdict()) {
                case TEXT_VERDICT_PASS -> { }
                case TEXT_VERDICT_MASKED -> {
                    content = sanitizeContent(checked.getMaskedText());
                    if (content.isEmpty() || tooLong(content)) {
                        return reply.setErrorMessage(tip(MatchErrorTip.match_error.kMatchSpectateChatContentRejected_VALUE)).build();
                    }
                }
                case TEXT_VERDICT_REJECT -> {
                    return reply.setErrorMessage(tip(MatchErrorTip.match_error.kMatchSpectateChatContentRejected_VALUE)).build();
                }
                default -> {
                    return reply.setErrorMessage(tip(MatchErrorTip.match_error.kMatchSpectateChatCheckUnavailable_VALUE)).build();
                }
            }
        }

        BattleSpectateChatRole role = room.participants().contains(playerId)
                ? BattleSpectateChatRole.BATTLE_SPECTATE_CHAT_ROLE_PARTICIPANT
                : BattleSpectateChatRole.BATTLE_SPECTATE_CHAT_ROLE_SPECTATOR;
        int ttlSeconds = room.deadlineMs() <= nowMs ? MAX_TTL_SECONDS
                : (int) Math.min(MAX_TTL_SECONDS, (room.deadlineMs() - nowMs) / 1000 + TTL_AFTER_DEADLINE_SECONDS);
        SpectateChatHub.SendResult sent;
        try {
            sent = hub.send(battleId, playerId, sanitizeSenderName(publicNames.apply(playerId, deadline)), role, content, ttlSeconds, nowMs);
        } catch (RuntimeException e) {
            log.error("[spectate-chat] send failed battle={} player={}", Long.toUnsignedString(battleId), Long.toUnsignedString(playerId), e);
            return reply.setErrorMessage(tip(ERR_INTERNAL)).build();
        }
        return switch (sent.status()) {
            case ENDED -> reply.setErrorMessage(tip(MatchErrorTip.match_error.kMatchSpectateChatEnded_VALUE)).setBattleEnded(true).build();
            case COOLDOWN -> reply.setErrorMessage(tip(MatchErrorTip.match_error.kMatchSpectateChatCooldown_VALUE))
                    .setCooldownUntilMs(sent.cooldownUntilMs()).build();
            case ROOM_BUSY -> reply.setErrorMessage(tip(MatchErrorTip.match_error.kMatchSpectateChatRoomBusy_VALUE)).build();
            case OK -> reply.setMessage(sent.message()).setCooldownUntilMs(sent.cooldownUntilMs()).build();
        };
    }

    /** 增量拉取。观众每两秒左右轮询一次，消息流按场缓存一秒；没进游戏的会话也能看。 */
    public PullBattleSpectateChatResponse pull(long playerId, PullBattleSpectateChatRequest req) {
        long nowMs = clockMs.getAsLong();
        long battleId = req.getBattleId();
        PullBattleSpectateChatResponse.Builder reply = PullBattleSpectateChatResponse.newBuilder().setBattleId(battleId).setServerTimeMs(nowMs);
        if (battleId == 0L) {
            return reply.setErrorMessage(tip(CommonErrorTip.common_error.kInvalidParameter_VALUE)).build();
        }
        SpectateRooms.Room room;
        try {
            room = rooms.load(battleId);
        } catch (RuntimeException e) {
            log.error("[spectate-chat] pull could not load battle={}", Long.toUnsignedString(battleId), e);
            return reply.setErrorMessage(tip(ERR_INTERNAL)).build();
        }
        if (room == null) {
            return reply.setErrorMessage(tip(MatchErrorTip.match_error.kMatchBattleNotWatchable_VALUE)).setBattleEnded(true).build();
        }
        reply.setBattleEnded(room.ended());
        if (!room.publicVisible() || !room.chatEnabled()) {
            return reply.build();
        }
        reply.setEnabled(true);
        try {
            SpectateChatHub.Room feed = feeds.get(battleId, () -> hub.room(battleId));
            if (playerId != 0L && req.getAfterSeq() == 0L && !feed.messages().isEmpty()) {
                // 本人的冷却只在刚进场时读：之后每次发言的应答都带着它，客户端自己倒数；还没人说过话就没有人在冷却
                reply.setCooldownUntilMs(hub.cooldown(battleId, playerId, nowMs));
            }
            return reply.setBattleEnded(room.ended() || feed.closed()).setLatestSeq(feed.latestSeq())
                    .addAllMessages(feed.after(req.getAfterSeq(), req.getLimit())).build();
        } catch (ExecutionException | RuntimeException e) {
            log.error("[spectate-chat] pull failed battle={}", Long.toUnsignedString(battleId), e);
            return reply.setErrorMessage(tip(ERR_INTERNAL)).build();
        }
    }

    public List<MatchMethodHandler> clientHandlers() {
        return List.of(
                new MatchMethodHandler() {
                    @Override
                    public String method() {
                        return MatchMethods.SEND_BATTLE_SPECTATE_CHAT;
                    }

                    @Override
                    public Reply handle(SessionContext session, ByteString body, Deadline deadline)
                            throws InvalidProtocolBufferException {
                        SendBattleSpectateChatRequest req = SendBattleSpectateChatRequest.parseFrom(body);
                        return Reply.body(send(session.getPlayerId(), req, deadline));
                    }

                    @Override
                    public Reply onOverload() {
                        return Reply.body(SendBattleSpectateChatResponse.newBuilder()
                                .setErrorMessage(tip(ERR_INTERNAL))
                                .build());
                    }
                },
                new MatchMethodHandler() {
                    @Override
                    public String method() {
                        return MatchMethods.PULL_BATTLE_SPECTATE_CHAT;
                    }

                    @Override
                    public Reply handle(SessionContext session, ByteString body, Deadline deadline)
                            throws InvalidProtocolBufferException {
                        PullBattleSpectateChatRequest req = PullBattleSpectateChatRequest.parseFrom(body);
                        return Reply.body(pull(session.getPlayerId(), req));
                    }

                    @Override
                    public Reply onOverload() {
                        return Reply.body(PullBattleSpectateChatResponse.newBuilder()
                                .setErrorMessage(tip(ERR_INTERNAL))
                                .build());
                    }
                });
    }

    private boolean tooLong(String content) {
        return content.getBytes(StandardCharsets.UTF_8).length > hub.config().maxContentBytes();
    }

    private static TipInfoMessage tip(int id) {
        return TipInfoMessage.newBuilder().setId(id).build();
    }

    private static String sanitizeContent(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); ) {
            int cp = raw.codePointAt(i);
            i += Character.charCount(cp);
            if (cp < 0x20 || cp == 0x7F) {
                sb.append(' ');
            } else {
                sb.appendCodePoint(cp);
            }
        }
        return sb.toString().strip();
    }

    /** 发言者的公开展示名：去掉首尾空白，至多 16 个字。查不到名字就是空串，由客户端按身份显示本地化占位。 */
    public static String sanitizeSenderName(String raw) {
        String cleaned = sanitizeContent(raw);
        if (cleaned.isEmpty()) {
            return "";
        }
        int cp = cleaned.codePointCount(0, cleaned.length());
        if (cp <= MAX_SENDER_NAME_CODEPOINTS) {
            return cleaned;
        }
        return cleaned.substring(0, cleaned.offsetByCodePoints(0, MAX_SENDER_NAME_CODEPOINTS));
    }
}
