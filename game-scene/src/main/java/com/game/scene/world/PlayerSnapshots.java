package com.game.scene.world;

/**
 * 玩家快照出口（回档素材）：进场时与离场写回时各请求一份（场景逻辑线程上调用，不得阻塞）。
 * 快照随存档提交，内容就是带走这个请求的那份 {@link PlayerSave}（player 行的可变字段 + 玩法数据），日后回档可以原样写回：
 * 离场的是最终存档，所以要在提交它之前请求；进场的是请求之后的第一笔在线存盘。失去归属时的移除不拍（那份状态已不权威）。
 */
@FunctionalInterface
public interface PlayerSnapshots {

    /** 触发原因。 */
    enum Cause {
        /** 进入场景（每次进场一份，含接管旧实例）。 */
        LOGIN,
        /** 离开场景（主动离开、断线、停服）。 */
        LOGOUT
    }

    /** 不拍快照（测试 / 关闭审计管线时）。 */
    PlayerSnapshots NONE = (save, cause) -> { };

    void capture(PlayerSave save, Cause cause);
}
