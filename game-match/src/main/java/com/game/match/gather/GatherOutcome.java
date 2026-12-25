package com.game.match.gather;

import java.util.Locale;

/**
 * 一次开局的结局（{@code game_match_gathers_total{outcome}}）。标签取值就是枚举名的小写（{@link #label()}）。
 *
 * <p>调用方<b>不要按具体的失败原因分支</b>，客户端可见的失败处理只看 {@link GatherResult#ok()}（match-spec §8.5）。
 */
public enum GatherOutcome {

    /** 已建房。 */
    SUCCESS,
    /** 本进程自己没做成（正在停机、依赖故障、战斗参数备不出来）：成局留给恢复扫描推进。 */
    INTERNAL,
    /** 某名成员的位置读不到 / 不是在线 / 找不到持有他的 scene 节点：<b>该成员退出，其余回队列</b>。 */
    NO_LOCATION,
    /** 某名成员备战失败（scene 拒绝、实例不符、过载、传输失败、超时、快照为空）：<b>该成员退出，其余回队列</b>。 */
    PREPARE_FAILED,
    /** 指纹闸是 enforce 且成员之间的配表指纹不一致：<b>少数派里顺序最靠前者退出，其余回队列</b>。 */
    FINGERPRINT_MISMATCH,
    /** battle 节点级拒绝：保证那个节点上没有这间房，成局作废。 */
    NOT_ALLOCATABLE,
    /** battle 已受理但明确拒绝建房（应答带错误码，保证零副作用），或成局已作废。 */
    CREATE_REJECTED,
    /** 建房结局不明：房间可能活着，票据不动，由恢复扫描向原执行端取证后再定。 */
    CREATE_FAILED_ROOM_ALIVE;

    private final String label = name().toLowerCase(Locale.ROOT);

    /** 指标标签与日志里的取值（枚举名小写，如 {@code create_failed_room_alive}）；也是 {@code TeamGatherReply.outcome} 的取值。 */
    public String label() {
        return label;
    }
}
