package com.game.scene.world;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.proto.MessageContent;
import com.game.proto.SelfActorStateFlagsS2C;
import com.game.scene.skill.SkillService;
import com.game.scene.testing.Contracts;
import com.game.scene.world.PlayerRepository.HandOffOutcome;
import com.google.protobuf.InvalidProtocolBufferException;
import java.util.List;
import org.junit.jupiter.api.Test;

/** 主角状态位什么时候补推：原地解冻后、换场景落地后（主仓 scene-actor-state-sync-and-client-hfsm-boundary.md §2.2）。 */
class SelfActorStateTest {

    private final TransferFixture f = new TransferFixture();

    /** 主仓 TravelHandoffInitiatorEcs.UnfreezeInPlacePushesStatesChangedWhileFrozen。 */
    @Test
    void 冻结期间变了的状态不推_原地解冻后先补推最终状态再推失败提示_没变不发() {
        ScenePlayer player = f.enter(11, 1001, f.scene1, 5);
        player.skillState().addActionState(SkillService.STATE_TEAM_FOLLOW);
        f.world.syncSelfStateFlagsIfChanged(player);
        assertThat(pushedActionMasks()).containsExactly(1L << SkillService.STATE_TEAM_FOLLOW);

        var handOff = f.freeze(player);
        player.skillState().removeActionState(SkillService.STATE_TEAM_FOLLOW);
        f.world.syncSelfStateFlagsIfChanged(player);
        assertThat(pushedActionMasks()).as("冻结中不推").hasSize(1);
        f.sink.clear();
        handOff.complete(new HandOffOutcome.LeaseTooShort());
        assertThat(player.frozen()).isFalse();
        assertThat(pushedActionMasks()).containsExactly(0L);
        assertThat(f.sink.messageIdsTo(TransferFixture.LINK, 11))
                .containsExactly(Contracts.IDS.notifySelfActorStateFlags(), TransferFixture.TIP);

        f.sink.clear();
        f.freeze(player).complete(new HandOffOutcome.LeaseTooShort());
        assertThat(pushedActionMasks()).as("这次冻结期间没变").isEmpty();
    }

    /** 客户端收到 79 就把本地状态位清零，所以落地后要重推，序号接着涨；全 0 不用发。 */
    @Test
    void 换场景落地后重推非零状态_紧跟79_全0不发() {
        ScenePlayer player = f.enter(11, 1001, f.scene1, 5);
        player.skillState().addActionState(SkillService.STATE_MOUNTED);
        f.world.syncSelfStateFlagsIfChanged(player);
        assertThat(pushedFlags()).extracting(SelfActorStateFlagsS2C::getStateSeq).containsExactly(1L);
        f.sink.clear();

        f.world.switchScene(player, f.scene2);
        assertThat(pushedActionMasks()).containsExactly(1L << SkillService.STATE_MOUNTED);
        assertThat(pushedFlags()).extracting(SelfActorStateFlagsS2C::getStateSeq).containsExactly(2L);
        List<Integer> ids = f.sink.messageIdsTo(TransferFixture.LINK, 11);
        assertThat(ids.indexOf(Contracts.IDS.notifySelfActorStateFlags()))
                .isEqualTo(ids.indexOf(Contracts.IDS.notifyEnterScene()) + 1);

        player.skillState().removeActionState(SkillService.STATE_MOUNTED);
        f.world.syncSelfStateFlagsIfChanged(player);
        f.sink.clear();
        f.world.switchScene(player, f.scene1);
        assertThat(pushedActionMasks()).isEmpty();
    }

    private List<Long> pushedActionMasks() {
        return pushedFlags().stream().map(SelfActorStateFlagsS2C::getActionStateMask).toList();
    }

    private List<SelfActorStateFlagsS2C> pushedFlags() {
        return f.sink.to(TransferFixture.LINK, 11).stream()
                .filter(m -> m.getMessageId() == Contracts.IDS.notifySelfActorStateFlags())
                .map(SelfActorStateTest::flags).toList();
    }

    private static SelfActorStateFlagsS2C flags(MessageContent message) {
        try {
            return SelfActorStateFlagsS2C.parseFrom(message.getSerializedMessage());
        } catch (InvalidProtocolBufferException e) {
            throw new AssertionError(e);
        }
    }
}
