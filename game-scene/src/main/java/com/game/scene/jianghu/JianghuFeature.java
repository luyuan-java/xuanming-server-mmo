package com.game.scene.jianghu;

import static com.game.scene.world.SceneMessageIds.tip;

import com.game.proto.ClearJianghuDefeatMarkRequest;
import com.game.proto.GetJianghuProfileRequest;
import com.game.proto.GetJianghuProfileResponse;
import com.game.proto.SetJianghuRefuseStrangersRequest;
import com.game.scene.bag.BagFeature;
import com.game.scene.world.BattlePolicy;
import com.game.scene.world.FreezePolicy;
import com.game.scene.world.SceneFeature;

/** 江湖恩怨的客户端入口（{@code SceneJianghuClientPlayer} 555 / 556 / 557，基线 {@code player_jianghu_handler.cpp}）。 */
public final class JianghuFeature implements SceneFeature {

    private static final String SERVICE = "SceneJianghuClientPlayer";

    private final JianghuService jianghu;
    private final BagFeature bags;

    public JianghuFeature(JianghuService jianghu, BagFeature bags) {
        this.jianghu = jianghu;
        this.bags = bags;
    }

    /** 冻结中 / 战斗中由服务自己回 1006；557 要先按请求号回放、再判这两条，所以也必须放进处理器。 */
    @Override
    public void register(Registrar r) {
        r.on(SERVICE, "GetJianghuProfile", GetJianghuProfileRequest.class, FreezePolicy.READ_ONLY, BattlePolicy.ALLOW,
                (call, request) -> call.reply(GetJianghuProfileResponse.newBuilder()
                        .setErrorMessage(tip(0))
                        .setProfile(jianghu.profile(call.player()))
                        .build()));
        r.on(SERVICE, "SetJianghuRefuseStrangers", SetJianghuRefuseStrangersRequest.class,
                FreezePolicy.GATED, BattlePolicy.GATED,
                (call, request) -> call.reply(
                        jianghu.setRefuseStrangers(call.world(), call.player(), request.getRefuseStrangers())));
        r.on(SERVICE, "ClearJianghuDefeatMark", ClearJianghuDefeatMarkRequest.class,
                FreezePolicy.GATED, BattlePolicy.GATED,
                (call, request) -> call.reply(jianghu.clearDefeatMark(call.world(), call.player(), request, bags)));
    }
}
