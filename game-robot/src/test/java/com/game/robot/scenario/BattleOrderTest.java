package com.game.robot.scenario;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.proto.BattleStateS2C;
import com.game.proto.MessageContent;
import com.game.proto.SetAutoBattleResponse;
import com.game.proto.TurnResultS2C;
import com.game.robot.client.BattleFrame;
import com.game.robot.client.BattleInbox;
import java.util.List;
import org.junit.jupiter.api.Test;

/** 直连帧序列的判读（battle-node-spec §5.8）：挂机尾部的合法形状与各种违约、回合的三段计时、观众尾部、短序列。 */
class BattleOrderTest {

    private static final int TURN = 139;
    private static final int END = 150;
    private static final int AUTO = 162;
    private static final int SPECTATE_TURN = 158;
    private static final int SPECTATE_END = 166;
    private static final long MS = 1_000_000L;
    private static final long CLOCK_SKEW_MS = 1_800_000_000_000L;

    /**
     * 按「标签@毫秒」造一串记录：push:N / reply:N / fin / reset。139 与 162 的应答可以再写「@战斗毫秒」：状态里的回合结束 = 这一刻 + 战斗，
     * 再过 3 s 开始收集、收集 25 s（服务端与 robot 的时钟差 {@code CLOCK_SKEW_MS}）；不写就是全 0（分出胜负的那一条）。
     */
    private static List<BattleFrame> frames(String... specs) {
        return frames(BattleOrder.COLLECT_WINDOW_MS, specs);
    }

    private static List<BattleFrame> frames(long collectMs, String... specs) {
        BattleInbox inbox = new BattleInbox();
        for (String spec : specs) {
            String[] parts = spec.split("@");
            long atMs = Long.parseLong(parts[1]);
            long at = atMs * MS;
            String label = parts[0];
            BattleStateS2C state = BattleStateS2C.getDefaultInstance();
            if (parts.length > 2) {
                long roundEnd = CLOCK_SKEW_MS + atMs + Long.parseLong(parts[2]);
                state = BattleStateS2C.newBuilder().setServerTimeMs(CLOCK_SKEW_MS + atMs).setRoundEndStartMs(roundEnd)
                        .setActionWindowStartMs(roundEnd + 3000).setActionDeadlineMs(roundEnd + 3000 + collectMs).build();
            }
            if (label.equals("fin") || label.equals("reset")) {
                inbox.markClosed(label, at);
            } else if (label.startsWith("push:")) {
                inbox.addContent(MessageContent.newBuilder().setMessageId(Integer.parseInt(label.substring(5)))
                        .setSerializedMessage(TurnResultS2C.newBuilder().setState(state).build().toByteString()).build(), at);
            } else {
                SetAutoBattleResponse body = SetAutoBattleResponse.newBuilder().setActionWindowStartMs(state.getActionWindowStartMs())
                        .setActionDeadlineMs(state.getActionDeadlineMs()).build();
                inbox.addContent(MessageContent.newBuilder().setMessageId(Integer.parseInt(label.substring(6))).setId(1)
                        .setSerializedMessage(body.toByteString()).build(), at);
            }
        }
        return inbox.snapshot(0);
    }

    private static String auto(List<BattleFrame> tail) {
        return BattleOrder.autoTailProblem(tail, TURN, END, AUTO);
    }

    @Test
    void 挂机_先回应答_之后每回合演完再停3秒_150后紧跟FIN() {
        assertThat(auto(frames("reply:162@0@0", "push:139@1@4500", "push:139@7501@3000", "push:139@13501", "push:150@13501", "fin@13510"))).isNull();
        assertThat(auto(frames("reply:162@0@2500", "push:139@5500", "push:150@5500", "fin@5510"))).as("只有一回合就打完").isNull();
    }

    @Test
    void 挂机_违约都能指出() {
        String shape = "应依次是";
        assertThat(auto(frames("push:139@0", "reply:162@1@0", "push:150@1", "fin@5"))).as("139 抢在应答前面").contains(shape);
        assertThat(auto(frames("reply:162@0@0", "push:139@1", "push:150@1", "reset@5"))).as("RST").contains(shape);
        assertThat(auto(frames("push:139@0", "push:150@1", "fin@5"))).as("没有应答").contains(shape);
        assertThat(auto(frames("reply:162@0@0", "push:139@1", "fin@5"))).as("没有 150").contains(shape);
        assertThat(auto(frames("reply:162@0@0", "push:150@1", "fin@2"))).as("一回合都没打").contains(shape);
        assertThat(auto(frames("reply:162@0@0", "push:139@1", "push:150@1", "push:139@2", "fin@3"))).as("150 之后还有 139").contains(shape);
        assertThat(auto(frames())).contains(shape);
        assertThat(auto(frames("reply:162@0@0", "push:139@1", "push:150@1", "fin@1602"))).contains("1601 ms 才 FIN");
        assertThat(auto(frames(3000, "reply:162@0@0", "push:139@1", "push:150@1", "fin@2"))).as("开自动把收集时间缩短了").contains("长 25000 ms");
        assertThat(auto(frames("reply:162@0", "push:139@1", "push:150@1", "fin@2"))).as("应答没带时刻").contains("长 25000 ms");
        assertThat(auto(frames("reply:162@0@0", "push:139@1@3000", "push:139@3001", "push:150@3001", "fin@3002")))
                .as("动画没播完就打下一回合").contains("约 6000 ms 后到").contains("实际 3000 ms");
        assertThat(auto(frames("reply:162@0@0", "push:139@1@3000", "push:139@9001", "push:150@9001", "fin@9002")))
                .as("比写明的时刻晚").contains("实际 9000 ms");
        assertThat(auto(frames("reply:162@0@0", "push:139@1", "push:139@6001", "push:150@6001", "fin@6002")))
                .as("没分胜负却不给时刻").contains("三段");
        assertThat(auto(frames("reply:162@0@0", "push:139@1@3000", "push:150@1", "fin@2"))).as("分出胜负还给时刻").contains("不应带任何时刻");
    }

    @Test
    void 三段计时_少一段或长短不对都算违约() {
        BattleStateS2C good = BattleStateS2C.newBuilder().setServerTimeMs(1_000).setRoundEndStartMs(4_000).setActionWindowStartMs(7_000)
                .setActionDeadlineMs(32_000).build();
        assertThat(BattleOrder.roundTimesProblem(good)).isNull();
        assertThat(BattleOrder.roundTimesProblem(good.toBuilder().setRoundEndStartMs(1_000).setActionWindowStartMs(4_000)
                .setActionDeadlineMs(29_000).build())).as("一次出手都没有").contains("0 / 3000 / 25000");
        assertThat(BattleOrder.roundTimesProblem(good.toBuilder().setActionWindowStartMs(4_000).build())).contains("3000 / 0 / 28000");
        assertThat(BattleOrder.roundTimesProblem(good.toBuilder().setActionDeadlineMs(10_000).build())).contains("3000 / 3000 / 3000");
        assertThat(BattleOrder.roundTimesProblem(good.toBuilder().clearServerTimeMs().build())).as("没带服务器时钟").isNotNull();
    }

    @Test
    void 观众尾部_每回合一条158然后166然后FIN() {
        assertThat(BattleOrder.spectatorTailProblem(frames("push:158@0", "push:158@2000", "push:166@2000", "fin@2001"), 2,
                SPECTATE_TURN, SPECTATE_END)).isNull();
        assertThat(BattleOrder.spectatorTailProblem(frames("push:158@0", "push:166@2000", "fin@2001"), 2, SPECTATE_TURN, SPECTATE_END))
                .contains("观众应依次收到");
    }

    @Test
    void 短序列与计数() {
        List<BattleFrame> tail = frames("push:150@0", "fin@1");
        assertThat(BattleOrder.exactly(tail, List.of("push:150", BattleOrder.FIN))).isNull();
        assertThat(BattleOrder.exactly(tail, List.of(BattleOrder.FIN))).contains("实际 [push:150, closed:fin]");
        assertThat(BattleOrder.count(frames("push:139@0", "push:139@1", "push:150@2"), "push:139")).isEqualTo(2);
        assertThat(BattleSupport.onlyClosed(frames("fin@0"))).isTrue();
        assertThat(BattleSupport.onlyClosed(tail)).isFalse();
    }
}
