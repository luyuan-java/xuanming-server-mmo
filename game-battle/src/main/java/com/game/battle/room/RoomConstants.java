package com.game.battle.room;

import com.game.battle.engine.BattleConstants;

/**
 * 房间的代码常量（不开放配置；battle-node-spec §8.3，注释写清与谁联动）。一回合三段的时长直接用引擎的
 * {@link BattleConstants#FIGHT_MS_PER_ACT} / {@link BattleConstants#ROUND_END_MS} / {@link BattleConstants#ACTION_TIMEOUT_MS} /
 * {@link BattleConstants#BOSS_TRIAL_ACTION_TIMEOUT_MS}。
 */
final class RoomConstants {

    /**
     * match 没填（或填了已过去的）整场期限时的兜底：(回合上限 300 + 2 回合余量) × 6000 = 1812000 ms（基线 {@code room.cpp:559-567}）。
     * 房间是纯内存对象，没有期限的房间在玩家全部掉线后会靠回合超时空转到打满，兜底保证任何房间的生存期有界。
     */
    static final long DEFAULT_DEADLINE_MS = (BattleConstants.DEFAULT_MAX_ROUNDS + 2L) * BattleConstants.ROUND_DURATION_MS;

    /** 确认事件补发周期（基线 {@code kConfirmResendIntervalSec = 10}）。 */
    static final long CONFIRM_RESEND_INTERVAL_MS = 10_000;

    /**
     * 建房首发之后的补发次数（§11 N19：用计次代替基线的墙钟比较 {@code now ≥ until}，标称行为相同）：+10 … +170 s 各一次，
     * +180 s 那次触发时停表、不发；每名参战者最多 18 条。
     */
    static final int CONFIRM_RESENDS = 17;

    /**
     * 补发窗口（基线 {@code kConfirmResendWindowMs = 180000}）= 周期 × (补发次数 + 1)。<b>联动</b>：必须 ≥ match 最长 matched TTL（96 s，
     * {@code queue.go:367-380}）+ scene 备战期锁余量（60 s，{@code kLockExtraTtlSec}），单测钉住；6.3 / 6.4 改公式或常量时回看这里。
     * 窗口是<b>停表</b>的时刻；最后一条真正发出去的确认在 周期 × 补发次数 = 170 s，它同样要 ≥ 156 s（实际余量 14 s，不是标称的 24 s），
     * {@code ConfirmWindowConstraintTest} 一并钉住。
     */
    static final long CONFIRM_RESEND_WINDOW_MS = CONFIRM_RESEND_INTERVAL_MS * (CONFIRM_RESENDS + 1);

    /** 每房观众上限（基线 {@code kMaxObserversPerRoom}，{@code room.cpp:64}）：约束单房间出站扇出，防观战成为放大器。 */
    static final int MAX_OBSERVERS_PER_ROOM = 20;

    /**
     * 观众登记后建直连的宽限：到期仍没有直连就回收座位，掉线观众不能长期占满 {@link #MAX_OBSERVERS_PER_ROOM}。
     * <b>联动</b>：与 C++ 版同值；AddObserver 幂等重试与补签票都不延长它。
     */
    static final long OBSERVER_ATTACH_GRACE_MS = 30_000;

    /** 观众直连断开后的重连宽限：宽限内重连照常观战，到期仍未重连就回收座位（与 C++ 版同值）。 */
    static final long OBSERVER_RECONNECT_GRACE_MS = 30_000;

    /**
     * 观战中继通道心跳间隔（mmorpg battle-spectate-tiered-fanout.md §15.4 / §15.10）：
     * 距上一帧满 10 s 补一帧冻结 STATE（161），使 gate 30 s 空闲超时（{@code SpectateHub.SOURCE_IDLE}）与手动行动窗口及 SQL 提交等待解耦。
     */
    static final long SPECTATE_CHANNEL_KEEPALIVE_MS = 10_000;

    /** 观战心跳在整场期限之后的宽限（与 gate {@code SpectateHub.DEADLINE_GRACE} 同值：过期限 + 60 s 停发心跳）。 */
    static final long SPECTATE_KEEPALIVE_DEADLINE_GRACE_MS = 60_000;

    /**
     * 终局提交的重投节奏（同 C++ {@code result_commit.h} 的三段）：冻结起 {@link #OUTCOME_FAST_REPLAY_SPAN_MS} 内，失败后每
     * {@link #OUTCOME_RETRY_MS} 重投同一原件；跨度用尽算滞留，改每 {@link #OUTCOME_SLOW_RETRY_MS} 一次；再过
     * {@link #OUTCOME_SLOW_REPLAY_SPAN_MS} 仍没有决定就本地删房、不发布任何终局，由 match 凭持久原件裁决。
     * 停机排空期间按 {@link #OUTCOME_SHUTDOWN_RETRY_MS}，不等上面的节奏。
     */
    static final long OUTCOME_FAST_REPLAY_SPAN_MS = 6 * 3_600_000L;
    static final long OUTCOME_RETRY_MS = 5_000;
    static final long OUTCOME_SLOW_REPLAY_SPAN_MS = 24 * 3_600_000L;
    static final long OUTCOME_SLOW_RETRY_MS = 60_000;
    static final long OUTCOME_SHUTDOWN_RETRY_MS = 1_000;

    /** 有滞留房间时每隔这么久列一次局号（C++ {@code kStuckRoomReportIntervalSec}），一行最多 {@link #STUCK_OUTCOME_REPORT_MAX_IDS} 个。 */
    static final long STUCK_OUTCOME_REPORT_INTERVAL_MS = 60_000;
    static final int STUCK_OUTCOME_REPORT_MAX_IDS = 50;

    private RoomConstants() {
    }
}
