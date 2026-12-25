package com.game.api;

import com.game.api.proto.HostedPlacementReply;
import com.game.api.proto.HostedPlacementRequest;
import java.util.concurrent.CompletableFuture;

/**
 * scene 节点接收离线托管角色的入口（group {@link DubboGroups#SCENE_HOSTED}）：按节点目录直连、实例围栏、零重试。
 * 传输失败 = 结局未知，调用方不得释放这一代归属（目标可能已经在用），等租约到期或下一轮再判。
 */
public interface SceneHostedPlacementService {
    CompletableFuture<HostedPlacementReply> place(HostedPlacementRequest request);
}
