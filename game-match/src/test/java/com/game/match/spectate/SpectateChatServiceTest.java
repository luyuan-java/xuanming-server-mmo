package com.game.match.spectate;

import static com.game.proto.match.BattleSpectateChatRole.BATTLE_SPECTATE_CHAT_ROLE_PARTICIPANT;
import static com.game.proto.match.BattleSpectateChatRole.BATTLE_SPECTATE_CHAT_ROLE_SPECTATOR;
import static com.game.table.MatchErrorTip.match_error.kMatchBattleNotWatchable_VALUE;
import static com.game.table.MatchErrorTip.match_error.kMatchInternal_VALUE;
import static com.game.table.MatchErrorTip.match_error.kMatchSpectateChatCheckUnavailable_VALUE;
import static com.game.table.MatchErrorTip.match_error.kMatchSpectateChatContentRejected_VALUE;
import static com.game.table.MatchErrorTip.match_error.kMatchSpectateChatCooldown_VALUE;
import static com.game.table.MatchErrorTip.match_error.kMatchSpectateChatDisabled_VALUE;
import static com.game.table.MatchErrorTip.match_error.kMatchSpectateChatEnded_VALUE;
import static com.game.table.MatchErrorTip.match_error.kMatchSpectateChatRoomBusy_VALUE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.game.common.deadline.Deadline;
import com.game.match.proto.BattlePlacement;
import com.game.match.testing.InMemoryPlacementStore;
import com.game.proto.content_guard.CheckTextResponse;
import com.game.proto.content_guard.TextVerdict;
import com.game.proto.eSpectateVisibility;
import com.game.proto.match.BattleSpectateChatMessage;
import com.game.proto.match.PullBattleSpectateChatRequest;
import com.game.proto.match.PullBattleSpectateChatResponse;
import com.game.proto.match.SendBattleSpectateChatRequest;
import com.game.proto.match.SendBattleSpectateChatResponse;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/** 观战交流的执法与下发；场景与 Go 版 {@code spectate_chat_logic_test.go} 相同。 */
class SpectateChatServiceTest {

    private static final long BATTLE = 8_002;
    /** 场上两人是 101、102，别的都是观众。 */
    private static final long PARTICIPANT = 101;
    private static final long VIEWER = 901;

    private final AtomicLong now = new AtomicLong(100_000);
    private final InMemoryPlacementStore placements = new InMemoryPlacementStore();
    /** 一秒至多三条。 */
    private final SpectateChatHub hub = spy(new SpectateChatHub(new SpectateChatHub.Config(180, 2_000, 4_000, 3)));
    private final SpectateChatService service = new SpectateChatService(new SpectateRooms(SpectateRooms.local(placements), now::get), hub,
            SpectateChatServiceTest::moderate, (playerId, deadline) -> playerId == PARTICIPANT ? " 青冥剑客 " : "", now::get);

    private static CheckTextResponse moderate(Object scene, long playerId, String text) {
        if (text.contains("故障")) {
            throw new IllegalStateException("content guard is down");
        }
        TextVerdict verdict = text.contains("违禁") ? TextVerdict.TEXT_VERDICT_REJECT
                : text.contains("坏词") ? TextVerdict.TEXT_VERDICT_MASKED : TextVerdict.TEXT_VERDICT_PASS;
        return CheckTextResponse.newBuilder().setVerdict(verdict).setMaskedText(text.replace("坏词", "**")).build();
    }

    private void battle(eSpectateVisibility visibility, boolean chatEnabled) {
        placements.put(BattlePlacement.newBuilder().setBattleId(BATTLE).setSpectateVisibility(visibility.getNumber())
                .setSpectateChatEnabled(chatEnabled).addPlayerIds(PARTICIPANT).addPlayerIds(102).build());
    }

    private SendBattleSpectateChatResponse send(long playerId, String content) {
        return service.send(playerId, SendBattleSpectateChatRequest.newBuilder().setBattleId(BATTLE).setContent(content).build(), Deadline.after(2_000));
    }

    private PullBattleSpectateChatResponse pull(long playerId, long afterSeq) {
        return service.pull(playerId, PullBattleSpectateChatRequest.newBuilder().setBattleId(BATTLE).setAfterSeq(afterSeq).build());
    }

    @Test
    void 关掉交流或不公开的局_发言被拒_拉取只说没开() {
        for (eSpectateVisibility visibility : new eSpectateVisibility[] {
                eSpectateVisibility.SPECTATE_VISIBILITY_PUBLIC, eSpectateVisibility.SPECTATE_VISIBILITY_PRIVATE}) {
            battle(visibility, visibility == eSpectateVisibility.SPECTATE_VISIBILITY_PRIVATE);
            now.addAndGet(2_000); // 上一种房间的缓存过期
            assertThat(send(VIEWER, "加油").getErrorMessage().getId()).isEqualTo(kMatchSpectateChatDisabled_VALUE);
            assertThat(send(VIEWER, "加油").getEnabled()).isFalse();
            assertThat(pull(VIEWER, 0).getErrorMessage().getId()).isZero();
            assertThat(pull(VIEWER, 0).getEnabled()).isFalse();
        }
    }

    @Test
    void 按参战名单标身份_先审核再占冷却_没名字的下发空串_一秒一场至多三条() {
        battle(eSpectateVisibility.SPECTATE_VISIBILITY_PUBLIC, true);
        SendBattleSpectateChatResponse first = send(PARTICIPANT, "这回合拼一手");
        assertThat(first.getErrorMessage().getId()).isZero();
        assertThat(first.getMessage()).isEqualTo(BattleSpectateChatMessage.newBuilder().setSeq(1).setSenderPlayerId(PARTICIPANT).setSenderName("青冥剑客")
                .setRole(BATTLE_SPECTATE_CHAT_ROLE_PARTICIPANT).setContent("这回合拼一手").setCreatedMs(100_000).build());
        assertThat(first.getCooldownUntilMs()).isEqualTo(102_000);
        SendBattleSpectateChatResponse again = send(PARTICIPANT, "连发");
        assertThat(again.getErrorMessage().getId()).isEqualTo(kMatchSpectateChatCooldown_VALUE);
        assertThat(again.getCooldownUntilMs()).isEqualTo(102_000);

        assertThat(send(VIEWER, "违禁词").getErrorMessage().getId()).isEqualTo(kMatchSpectateChatContentRejected_VALUE);
        assertThat(send(VIEWER, "触发故障").getErrorMessage().getId()).isEqualTo(kMatchSpectateChatCheckUnavailable_VALUE);
        SendBattleSpectateChatResponse masked = send(VIEWER, "有个坏词提醒");
        assertThat(masked.getErrorMessage().getId()).as("没发出去的两条不占冷却").isZero();
        assertThat(masked.getMessage().getContent()).isEqualTo("有个**提醒");
        assertThat(masked.getMessage().getRole()).isEqualTo(BATTLE_SPECTATE_CHAT_ROLE_SPECTATOR);
        assertThat(masked.getMessage().getSenderName()).isEmpty();
        assertThat(masked.getCooldownUntilMs()).isEqualTo(104_000);

        assertThat(send(902, "第三条").getErrorMessage().getId()).isZero();
        assertThat(send(903, "第四条").getErrorMessage().getId()).isEqualTo(kMatchSpectateChatRoomBusy_VALUE);
        assertThat(pull(102, 1).getMessagesList()).extracting(BattleSpectateChatMessage::getSeq).containsExactly(2L, 3L);
        assertThat(pull(102, 1).getLatestSeq()).isEqualTo(3);
    }

    @Test
    void 打完以后不收发言_历史还能看_落点没了就是没有这一场() {
        battle(eSpectateVisibility.SPECTATE_VISIBILITY_PUBLIC, true);
        send(PARTICIPANT, "最后一回合");
        hub.markEnded(BATTLE);
        now.addAndGet(5_000);
        SendBattleSpectateChatResponse late = send(PARTICIPANT, "打完了");
        assertThat(late.getErrorMessage().getId()).isEqualTo(kMatchSpectateChatEnded_VALUE);
        assertThat(late.getBattleEnded()).isTrue();
        PullBattleSpectateChatResponse history = pull(VIEWER, 0);
        assertThat(history.getErrorMessage().getId()).isZero();
        assertThat(history.getBattleEnded()).isTrue();
        assertThat(history.getMessagesList()).hasSize(1);

        placements.delete(BATTLE);
        now.addAndGet(2_000);
        assertThat(send(PARTICIPANT, "还在吗").getErrorMessage().getId()).isEqualTo(kMatchBattleNotWatchable_VALUE);
        assertThat(pull(VIEWER, 0).getErrorMessage().getId()).isEqualTo(kMatchBattleNotWatchable_VALUE);
        assertThat(pull(VIEWER, 0).getBattleEnded()).isTrue();
    }

    @Test
    void 一秒内多少人看都只读一次存储_刚进场才读自己的冷却() {
        battle(eSpectateVisibility.SPECTATE_VISIBILITY_PUBLIC, true);
        send(VIEWER, "来了");
        for (long viewer = 1; viewer <= 50; viewer++) {
            assertThat(pull(viewer, 1).getMessagesList()).isEmpty();
        }
        verify(hub, times(1)).room(BATTLE);
        verify(hub, never()).cooldown(anyLong(), anyLong(), anyLong());
        assertThat(pull(VIEWER, 0).getCooldownUntilMs()).isEqualTo(104_000);
        verify(hub, times(1)).room(BATTLE);
        now.addAndGet(SpectateRooms.FEED_TTL_MS);
        pull(VIEWER, 1);
        verify(hub, times(2)).room(BATTLE);
    }

    @Test
    void 房间或消息读不到_回服务器繁忙_不回一份空的() {
        battle(eSpectateVisibility.SPECTATE_VISIBILITY_PUBLIC, true);
        placements.readFailed = true;
        assertThat(send(VIEWER, "来了").getErrorMessage().getId()).isEqualTo(kMatchInternal_VALUE);
        assertThat(pull(VIEWER, 0).getErrorMessage().getId()).isEqualTo(kMatchInternal_VALUE);
        placements.readFailed = false;
        doThrow(new IllegalStateException("redis is down")).when(hub).room(BATTLE);
        assertThat(pull(VIEWER, 0).getErrorMessage().getId()).isEqualTo(kMatchInternal_VALUE);
    }
}
