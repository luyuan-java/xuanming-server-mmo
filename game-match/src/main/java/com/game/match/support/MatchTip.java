package com.game.match.support;

import com.game.proto.TipInfoMessage;

/**
 * game-match 回给客户端的每一种 in-band tip，按发生点列（match-spec §2.2、§4.1、§6.1、§8.2，观战见 spectate-spec §3.2）。
 *
 * <p>只发码、不带 {@code parameters}（与基线 {@code tipErr(code)} 一致）：给玩家看的文字由客户端按码查本地化表，服务端不写中文。
 * 同一个码会用在不同发生点，常量各列一条，日志与测试说得清是哪一处。</p>
 *
 * <p>码一律取自 {@link MatchTips}（其值来自导表生成的枚举），不手写数字。永不发出的码（16005 / 16006）不在这里。</p>
 */
public enum MatchTip {

    // ---- 16004 kMatchInternal：身份缺失、依赖故障、过载、邀请发送失败 ----

    /** 会话没有绑定玩家（{@code SessionContext.player_id = 0}）：157 / 152 / 151 / 179 / 163 的第 1 行。 */
    NO_IDENTITY(MatchTips.INTERNAL),
    /** 依赖故障（读战斗锁 / 票据 / 位置 / 在线目录 / 落点 / 观战标记与索引出错、发号失败、建票出错）、过载（工作池满、163 的在途已满）与 163 的预算不足：157 / 152 / 151 / 179 / 163 共用。 */
    BUSY(MatchTips.INTERNAL),
    /** 152 第 10 行：156 没推到（目标刚好下线、gate 不可达、推送异常）；记录与占坑已清理。 */
    CHALLENGE_INVITE_PUSH_FAILED(MatchTips.INTERNAL),

    // ---- 157 JoinQueue ----

    /** 第 4 行：战斗锁存在。 */
    JOIN_IN_BATTLE(MatchTips.IN_BATTLE),
    /** 第 6、10 行：已有在途票据（应答另带现有的 queue_ticket）。 */
    JOIN_ALREADY_QUEUED(MatchTips.ALREADY_QUEUED),
    /** 第 2b 行：3V3 / PVP_CHALLENGE / UNSPECIFIED / 契约里没有的值。 */
    JOIN_MODE_NOT_OPEN(MatchTips.MODE_NOT_OPEN),
    /** 第 2a 行：PVE_TEAM 且该副本没配组队人数。 */
    JOIN_TEAM_SIZE_NOT_CONFIGURED(MatchTips.TEAM_SIZE_NOT_CONFIGURED),
    /** PVE 人数档超过该副本上限（uint32 口径）。 */
    JOIN_TEAM_SIZE_OVER_LIMIT(MatchTips.MODE_NOT_OPEN),
    /** 仅 dev/test 的旧 Redis 兼容路径没有独立人数档，不得静默按上限排错队。 */
    JOIN_TEAM_SIZE_REQUIRES_GLOBAL(MatchTips.MODE_NOT_OPEN),
    /** 第 8 行：没有在线的位置记录。 */
    JOIN_NOT_IN_SCENE(MatchTips.NOT_IN_SCENE),

    // ---- 152 ChallengePlayer ----

    /** 第 2 行：目标为 0 或是自己。 */
    CHALLENGE_SELF(MatchTips.CHALLENGE_SELF),
    /** 第 3 行：发起者有战斗锁（读失败也算有）。 */
    CHALLENGE_SELF_BUSY(MatchTips.CHALLENGE_SELF_BUSY),
    /** 第 4 行：目标有战斗锁（读失败也算有）。 */
    CHALLENGE_TARGET_BUSY(MatchTips.CHALLENGE_TARGET_BUSY),
    /** 第 6 行：目标不在线。 */
    CHALLENGE_TARGET_OFFLINE(MatchTips.CHALLENGE_TARGET_OFFLINE),
    /** 第 8 行：目标已有待应答的挑战。 */
    CHALLENGE_PENDING(MatchTips.CHALLENGE_PENDING),

    /** 自定义规则越界或互斥（回合上限、禁招席位、公平模板、技能克隆）。 */
    CHALLENGE_INVALID_RULES(MatchTips.INVALID_PARAMETER),

    // ---- 151 RespondChallenge ----

    /** 公平模板搭配无效，或选了要三人成队才开放的支援预设。 */
    CHALLENGE_PRESET_INVALID(MatchTips.RANKED_PRESET_INVALID),

    /** 第 3、6 行：记录不存在 / 已过期；并发的两条接受里后到的那条也回它。 */
    CHALLENGE_EXPIRED(MatchTips.CHALLENGE_EXPIRED),
    /** 第 4 行：应答者不是目标（不消费记录）。 */
    CHALLENGE_NOT_TARGET(MatchTips.CHALLENGE_NOT_TARGET),
    /** 第 8 行：接受时发起者有战斗锁（或读失败）。码与「已过期」相同。 */
    CHALLENGE_CHALLENGER_BUSY(MatchTips.CHALLENGE_EXPIRED),
    /** 第 9 行：接受时应答者有战斗锁（或读失败）。码与发起时的相同。 */
    CHALLENGE_RESPONDER_BUSY(MatchTips.CHALLENGE_SELF_BUSY),

    // ---- 179 RequestBattleTicket ----

    /** 落点记录不存在；或请求确定没送达、目录里同号节点已换实例、且对原地址的 TCP 建连探测明确连不上（三条都成立）。<b>1005 只用于「这局确实没了」</b>：客户端据此永久放弃本局。 */
    REISSUE_BATTLE_GONE(MatchTips.INVALID_PARAMETER),
    /** 其余传输失败（超时、连上后断开、同实例、目录缺席或读失败）：客户端退避后再补签。 */
    REISSUE_BATTLE_UNAVAILABLE(MatchTips.SERVICE_UNAVAILABLE),

    // ---- 163 WatchBattle（批次 6.5；spectate-spec §3.1 的判定顺序。身份缺失 / 依赖故障 / 过载两条 16004 复用上面的
    //      NO_IDENTITY 与 BUSY） ----

    /** 第 3、14 行与抢标记回「有票」：持票（任意状态，含开局后 60 s 的 ready 残留，BW1）；登记成功后的复查命中票据或战斗锁（含读锁出错，BW2）也回它。 */
    WATCH_QUEUED(MatchTips.SPECTATE_WHILE_QUEUED),
    /** 第 5 行：入口检查时战斗锁存在。 */
    WATCH_IN_BATTLE(MatchTips.SPECTATE_WHILE_IN_BATTLE),
    /** 第 13 行：抢观战标记时标记已被同一玩家的另一条并发 163 占着。<b>只有这一个出口</b>——已有标记本身不拒绝（换场 / 重看，第 7 行）。 */
    WATCH_ALREADY(MatchTips.ALREADY_WATCHING),
    /** 第 18 行：随机观战两轮都没成（索引为空、或挑到的都已收尾）。 */
    WATCH_NO_BATTLE(MatchTips.NO_WATCHABLE_BATTLE),
    /** 第 12、16 行：落点记录不存在；battle 回「房间不存在」（1004）或节点已判死。码与 {@link #WATCH_NOT_WATCHABLE} 相同（16018）。 */
    WATCH_NOT_FOUND(MatchTips.BATTLE_NOT_WATCHABLE),
    /** 第 17 行：battle 的其它拒绝（是参战者、签不出票）与传输失败；随机模式也不换场（BW6）。 */
    WATCH_NOT_WATCHABLE(MatchTips.BATTLE_NOT_WATCHABLE),
    /** 第 17a 行：battle 回观众席已满（专用码，battle 与 163 共用）；回滚标记，随机模式也不换场。 */
    WATCH_FULL(MatchTips.SPECTATE_FULL),
    /** 第 9 行：在线目录里没有这名玩家的条目（没进游戏、断线、离场）。 */
    WATCH_OFFLINE(MatchTips.SPECTATE_OFFLINE);

    private final int code;
    private final TipInfoMessage proto;

    MatchTip(int code) {
        this.code = code;
        this.proto = TipInfoMessage.newBuilder().setId(code).build();
    }

    /** tip 码（{@code TipInfoMessage.id}；157 的 {@code error_code} 与它同值）。 */
    public int code() {
        return code;
    }

    /** 写进应答 {@code error_message} 的消息（不可变，可共享）。 */
    public TipInfoMessage proto() {
        return proto;
    }
}
