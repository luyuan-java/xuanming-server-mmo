package com.game.scene.appearance;

import static com.game.scene.world.SceneMessageIds.tip;

import com.game.proto.BuyAppearanceSeriesBundleRequest;
import com.game.proto.CancelAppearanceTrialRequest;
import com.game.proto.CastCityCelebrationRequest;
import com.game.proto.ClaimCityCelebrationGiftRequest;
import com.game.proto.EquipPetCosmeticRequest;
import com.game.proto.EquipShowcaseCosmeticRequest;
import com.game.proto.EquipSkillVfxRequest;
import com.game.proto.GetAppearanceInfoRequest;
import com.game.proto.GetAppearanceInfoResponse;
import com.game.proto.SendCosmeticGiftRequest;
import com.game.proto.StartAppearanceTrialRequest;
import com.game.proto.SwitchAppearanceRequest;
import com.game.scene.world.BattlePolicy;
import com.game.scene.world.FreezePolicy;
import com.game.scene.world.SceneFeature;

/**
 * 角色形象切换、灵宠幻化、技能特效、1 小时免费试用与好友赠礼的客户端入口（{@code SceneAppearanceClientPlayer}）。
 *
 * <p>查询只读；写入口采用 {@link FreezePolicy#GATED} 由 {@link AppearanceService}、{@link CosmeticGiftService} 自行先做幂等查账再判冻结
 * （与 C++ {@code PlayerAppearanceSystem} 一致），不拦战斗中查看与切肤。
 */
public final class AppearanceFeature implements SceneFeature {

    public static final String SERVICE = "SceneAppearanceClientPlayer";

    private final AppearanceService service;
    /** null = 没有装配赠礼，不挂送礼入口。 */
    private final CosmeticGiftService gifts;

    public AppearanceFeature(AppearanceService service, CosmeticGiftService gifts) {
        this.service = service;
        this.gifts = gifts;
    }

    @Override
    public void register(Registrar r) {
        r.on(SERVICE, "GetAppearanceInfo", GetAppearanceInfoRequest.class, FreezePolicy.READ_ONLY, BattlePolicy.ALLOW,
                (call, req) -> call.reply(GetAppearanceInfoResponse.newBuilder()
                        .setErrorMessage(tip(0))
                        .setInfo(service.buildInfo(call.player()))
                        .build()));
        r.on(SERVICE, "SwitchAppearance", SwitchAppearanceRequest.class, FreezePolicy.GATED, BattlePolicy.ALLOW,
                (call, req) -> call.reply(service.switchAppearance(call.world(), call.player(), req)));
        r.on(SERVICE, "StartAppearanceTrial", StartAppearanceTrialRequest.class, FreezePolicy.GATED, BattlePolicy.ALLOW,
                (call, req) -> call.reply(service.startTrial(call.world(), call.player(), req)));
        r.on(SERVICE, "CancelAppearanceTrial", CancelAppearanceTrialRequest.class, FreezePolicy.GATED, BattlePolicy.ALLOW,
                (call, req) -> call.reply(service.cancelTrial(call.world(), call.player())));
        r.on(SERVICE, "EquipPetCosmetic", EquipPetCosmeticRequest.class, FreezePolicy.GATED, BattlePolicy.ALLOW,
                (call, req) -> call.reply(service.equipPetCosmetic(call.world(), call.player(), req)));
        r.on(SERVICE, "EquipSkillVfx", EquipSkillVfxRequest.class, FreezePolicy.GATED, BattlePolicy.ALLOW,
                (call, req) -> call.reply(service.equipSkillVfx(call.world(), call.player(), req)));
        r.on(SERVICE, "BuyAppearanceSeriesBundle", BuyAppearanceSeriesBundleRequest.class, FreezePolicy.GATED, BattlePolicy.ALLOW,
                (call, req) -> call.reply(service.buySeriesBundle(call.world(), call.player(), req)));
        r.on(SERVICE, "EquipShowcaseCosmetic", EquipShowcaseCosmeticRequest.class, FreezePolicy.GATED, BattlePolicy.ALLOW,
                (call, req) -> call.reply(service.equipShowcaseCosmetic(call.world(), call.player(), req)));
        r.on(SERVICE, "CastCityCelebration", CastCityCelebrationRequest.class, FreezePolicy.GATED, BattlePolicy.REJECT,
                (call, req) -> call.reply(service.castCityCelebration(call.world(), call.player(), req)));
        r.on(SERVICE, "ClaimCityCelebrationGift", ClaimCityCelebrationGiftRequest.class, FreezePolicy.GATED, BattlePolicy.ALLOW,
                (call, req) -> call.reply(service.claimCityCelebrationGift(call.world(), call.player(), req)));
        if (gifts != null) {
            r.on(SERVICE, "SendCosmeticGift", SendCosmeticGiftRequest.class, FreezePolicy.GATED, BattlePolicy.ALLOW,
                    (call, req) -> call.reply(gifts.send(call.player(), req)));
        }
    }
}
