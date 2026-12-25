package com.game.scene.world;

import com.google.protobuf.Message;
import java.util.function.Consumer;

/**
 * 派发之前的那次现读（mmorpg {@code docs/design/team-system.md} §F.2 末「先读权威再派发」）：结果取决于放行或定价用的权威数据
 * （队伍名单、摊位条款）的方法，不拿本节点的缓存判，由分发处先现读再处理。
 *
 * <p>等读的这一会儿玩家可能已经换了会话、被冻结或进了战斗，所以读完不是接着往下走，而是由 {@link ClientRequestHandler} 从查会话起
 * 把全部闸重过一遍，再交给读完给出的处理器。处理器始终同步执行，请求号台账因此不需要「处理中」状态。
 */
@FunctionalInterface
public interface ReadFirst<Q extends Message> {

    /**
     * 在场景逻辑线程上调，不得阻塞。
     *
     * @param ready 读有了结果（成不成都算）时在场景逻辑线程上调一次，给它带着读到的内容去处理的处理器
     * @return false = 这条请求不用读，由分发处直接派发注册的处理器（{@code ready} 不会再调）
     */
    boolean start(ScenePlayer player, Q request, Consumer<PlayerRequestHandler<Q>> ready);
}
