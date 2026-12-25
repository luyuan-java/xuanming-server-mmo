package com.game.api;

/**
 * Dubbo group 取值。{@link ClientMessageService} 的 group 等于消息号所在 proto 的一级目录（{@code MessageMethod#domain()}）；
 * 服务对服务的类型化接口另有自己的 group（见各常量）。
 */
public final class DubboGroups {

    public static final String LOGIN = "login";

    /** 好友（{@code proto/friend/...}），由 game-friend 提供。 */
    public static final String FRIEND = "friend";

    /** 聊天（{@code proto/chat/...}），由 game-chat 提供。 */
    public static final String CHAT = "chat";

    /** 组队（{@code proto/team/...}），由 game-team 提供。 */
    public static final String TEAM = "team";

    /**
     * 帮会（{@code proto/guild/...}，服务 {@code guildpb.GuildService}），由 game-guild 提供；
     * 内部查询 {@link GuildInternalService} 也在这个 group。
     */
    public static final String GUILD = "guild";

    /** 聚宝斋 / 交易（{@code proto/trade/...}），由 game-trade 提供。 */
    public static final String TRADE = "trade";
    /** 邮件玩家入口及签名内部发件接口，由game-mail提供。 */
    public static final String MAIL = "mail";
    /** 通用排行榜玩家入口及签名内部控制接口，由game-rank提供。 */
    public static final String RANK = "rank";

    /**
     * 玩家持久收件箱的消费方接口（{@link PlayerInboxService}：scene 拉取 / 确认），由 game-inbox 提供。服务对服务的类型化接口，不占消息号、gate 够不到；
     * 不叫 {@code player_inbox}：那是契约 proto 一级目录的名字，留给（不存在的）客户端入口。
     */
    public static final String INBOX = "inbox";

    /**
     * scene 节点的收件箱在线提醒入口（{@link SceneInboxService}），每个 scene 节点与 {@link #SCENE_ASSET} 同一个端口各自导出、{@code register = false}，
     * game-inbox 按玩家位置记录与节点目录直连。
     */
    public static final String SCENE_INBOX = "scene-inbox";

    /** 队伍变化与归队提醒，与资产端口一起按节点导出。 */
    public static final String SCENE_TEAM = "scene-team";

    /** 离线托管角色的落点入口（{@link SceneHostedPlacementService}），与资产端口一起按节点导出；调用方是别的 scene 节点与 login。 */
    public static final String SCENE_HOSTED = "scene-hosted";

    /** 后台对在线玩家的操作（{@link SceneGmCommandService}），与资产端口一起按节点导出；调用方是 game-gm-admin。 */
    public static final String SCENE_GM = "scene-gm";

    /**
     * 匹配（{@code proto/match/...}，服务 {@code match.MatchService}），由 game-match 提供（批次 6.4，match-spec §9.1）。同一个 group 下有三个接口：
     * gate 调的 {@link ClientMessageService}、game-team 调的 {@link MatchTeamService}（整队开战）、game-guild 调的 {@link MatchInternalService}
     * （帮会活动开战）；后两个是服务对服务的类型化接口，不占消息号、gate 够不到（先例 {@link #GUILD} 下的 {@link GuildInternalService}）。
     */
    public static final String MATCH = "match";

    /**
     * 通用资产通道（{@link SceneAssetOpService}），每个 scene 节点各自导出、{@code register = false}，调用方按节点目录里的地址直连。
     * 同一端口上还导出 {@link SceneBattleService}（group {@link #SCENE_BATTLE}），两者靠 group 区分。
     */
    public static final String SCENE_ASSET = "scene-asset";

    /**
     * scene 节点的回合制战斗入口（{@link SceneBattleService}，scene-battle-spec §7.3）：与 {@link #SCENE_ASSET} 同一个端口、各自一个 group，
     * {@code register = false}，调用方（battle、dev gather，6.4 起还有 match）按节点目录直连。
     */
    public static final String SCENE_BATTLE = "scene-battle";

    /**
     * battle 节点控制面（{@link BattleNodeService}，基线 gRPC {@code BattleNode}），每个 battle 节点各自导出、{@code register = false}，
     * 调用方（6.4 的 match）按 Redis 节点目录里的 {@code BattleNodeInfo.rpc_host / rpc_port} 直连。{@code battle} 留给将来
     * {@code proto/battle/...} 的 {@link ClientMessageService}（battle-node-spec §10.5），所以服务对服务的接口另起名（先例 {@link #SCENE_ASSET}）。
     */
    public static final String BATTLE_NODE = "battle-node";

    /** 内容安全（{@code proto/content_guard/content_guard.proto}），由 game-content-guard 提供。 */
    public static final String CONTENT_GUARD = "content-guard";

    /** 充值支付（{@code proto/payment/payment.proto}），由 game-payment 提供。 */
    public static final String PAYMENT = "payment";

    private DubboGroups() {
    }
}
