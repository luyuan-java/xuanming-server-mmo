package com.game.scene.world;

import com.game.api.proto.PlayerEnter;
import com.game.discovery.presence.HostedRoles;
import java.util.function.Consumer;

/**
 * 离线托管角色要靠别的服务办的事：记下「谁在托管他」供归位对账用，以及搬去别的节点
 * （主仓 {@code docs/design/player-connection-lost-hold.md} §4.2、§4.5；Java 的分工见 {@code docs/design/afk-follow-ws-and-clockcheck.md} §7）。
 *
 * <p>逻辑线程上调用，都不阻塞。写记录失败由实现记日志，下一次心跳会重写。
 */
public interface HostedPlacements {

    /** 请目标节点收下一名角色的结局。 */
    enum PlaceResult {
        /** 收下了，去留归它管。 */
        ACCEPTED,
        /** 确定没收下（目录里没有它，或它拒收）：这一代归属还在本节点手里。 */
        NOT_TAKEN,
        /** 发出去了没等到回话：它可能已经在用这一代归属。 */
        UNKNOWN
    }

    /** 续在场心跳：此刻本节点对他负责。 */
    void renewPresence(long playerId);

    /** 重写归位信息：没有节点对他负责时，login 凭它把他放回世界。 */
    void writeHoming(long playerId, HostedRoles.Homing homing);

    /** 托管结束，心跳与归位信息一起删。 */
    void end(long playerId);

    /** 搬迁没成，请归位对账早点来看他。 */
    void recheckSoon(long playerId);

    /** 请目标节点收下他；{@code onResult} 在逻辑线程上恰好回一次（逻辑线程已停时丢弃）。 */
    void place(int targetNodeId, PlayerEnter enter, Consumer<PlaceResult> onResult);

    /** 不接 Redis 与别的节点：什么都不记，谁都不收。 */
    HostedPlacements NONE = new HostedPlacements() {
        @Override
        public void renewPresence(long playerId) {
        }

        @Override
        public void writeHoming(long playerId, HostedRoles.Homing homing) {
        }

        @Override
        public void end(long playerId) {
        }

        @Override
        public void recheckSoon(long playerId) {
        }

        @Override
        public void place(int targetNodeId, PlayerEnter enter, Consumer<PlaceResult> onResult) {
            onResult.accept(PlaceResult.NOT_TAKEN);
        }
    };
}
