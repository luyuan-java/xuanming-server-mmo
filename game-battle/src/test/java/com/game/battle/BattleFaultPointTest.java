package com.game.battle;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.common.RunMode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/** 故障点的开关判定与演练脚本认的原文（基线 {@code cpp/nodes/battle/tests/battle_fault_point_test.cpp}）。 */
@ExtendWith(OutputCaptureExtension.class)
class BattleFaultPointTest {

    @Test
    void 没设或全是空白_哪种模式都不开也不告警(CapturedOutput output) {
        for (RunMode mode : RunMode.values()) {
            for (String raw : new String[] {null, "", "   ", "\t\n"}) {
                assertThat(BattleFaultPoint.resolve(raw, mode)).isEqualTo(BattleFaultPoint.NONE);
            }
        }
        assertThat(output.getAll()).doesNotContain("[FaultPoint]");
    }

    @Test
    void 只在开发与测试模式按名字开启() {
        for (RunMode mode : new RunMode[] {RunMode.DEV, RunMode.TEST}) {
            assertThat(BattleFaultPoint.resolve("  crash_before_create_battle_reply \n", mode))
                    .isEqualTo(BattleFaultPoint.CRASH_BEFORE_CREATE_BATTLE_REPLY);
        }
    }

    @Test
    void 生产模式点了什么都不开(CapturedOutput output) {
        for (String raw : new String[] {"crash_before_create_battle_reply", "no_such_point"}) {
            assertThat(BattleFaultPoint.resolve(raw, RunMode.PROD)).isEqualTo(BattleFaultPoint.NONE);
        }
        assertThat(output.getOut()).contains("game.battle.fault-point is set but game.run-mode is not dev or test")
                .doesNotContain("unknown fault point name");
    }

    @Test
    void 名字要逐字对上_不猜(CapturedOutput output) {
        for (String raw : new String[] {"crash_before_create_battle", "CRASH_BEFORE_CREATE_BATTLE_REPLY",
                "crash_before_create_battle_reply,other", "none"}) {
            assertThat(BattleFaultPoint.resolve(raw, RunMode.DEV)).as(raw).isEqualTo(BattleFaultPoint.NONE);
        }
        assertThat(output.getOut()).contains("unknown fault point name in game.battle.fault-point");
    }

    @Test
    void 演练脚本认的原文与退出码(CapturedOutput output) {
        BattleFaultPoint.CRASH_BEFORE_CREATE_BATTLE_REPLY.announceArmed();

        assertThat(output.getErr()).contains("[FaultPoint] armed: crash_before_create_battle_reply ");
        assertThat(BattleFaultPoint.CRASH_BEFORE_CREATE_BATTLE_REPLY.firedLine(-1L)).isEqualTo("[FaultPoint] crash_before_create_battle_reply "
                + "fired: battle_id=18446744073709551615; exiting the process now to simulate a crash");
        assertThat(BattleFaultPoint.EXIT_CODE).isEqualTo(86);
    }
}
