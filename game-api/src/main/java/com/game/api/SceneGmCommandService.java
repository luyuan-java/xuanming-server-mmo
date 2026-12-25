package com.game.api;

import com.game.proto.scene_node.GmExecutePlayerCommandRequest;
import com.game.proto.scene_node.GmExecutePlayerCommandResponse;
import java.util.concurrent.CompletableFuture;

/**
 * 后台对在线玩家的七项操作（基线 {@code SceneNodeGrpc/GmExecutePlayerCommand}；group {@link DubboGroups#SCENE_GM}）：按节点目录直连、零重试。
 * 命令按 {@code GmPlayerCommandAuth} 签名，场景只在 dev / test 运行模式下执行，别的一律回 1006。
 *
 * <p>{@code executed} 只说明内存里做完了，不等于已落盘。传输失败 = 结局未知，不得重发；签名没过按鉴权错误码结束，没有执行。
 */
public interface SceneGmCommandService {
    CompletableFuture<GmExecutePlayerCommandResponse> execute(GmExecutePlayerCommandRequest command);
}
