package com.game.scene.travelpass;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.game.player.store.state.PlayerState;
import com.game.player.store.state.PlayerTravelPassState;
import com.game.player.store.state.TravelPassSeasonProgressState;
import com.game.proto.BattleSettlementData;
import com.game.proto.ClaimTravelPassRewardRequest;
import com.game.proto.ClaimTravelPassRewardResponse;
import com.game.proto.EquipTravelPassCosmeticRequest;
import com.game.proto.EquipTravelPassCosmeticResponse;
import com.game.proto.GetActivityListRequest;
import com.game.proto.GetActivityListResponse;
import com.game.proto.GetTravelPassStateRequest;
import com.game.proto.GetTravelPassStateResponse;
import com.game.proto.MessageContent;
import com.game.proto.PlayerActivityEntryKind;
import com.game.proto.PlayerActivityInfo;
import com.game.proto.SelectActiveTravelPassRequest;
import com.game.proto.SelectActiveTravelPassResponse;
import com.game.proto.UnlockTravelPassPremiumRequest;
import com.game.proto.UnlockTravelPassPremiumResponse;
import com.game.proto.eBattleOutcome;
import com.game.proto.match.MatchMode;
import com.game.scene.audit.AssetAudit.Reason;
import com.game.scene.battle.BattleFixture;
import com.game.scene.player.BagItem;
import com.game.scene.player.BagType;
import com.game.scene.player.PlayerTravelPass;
import com.game.scene.player.Wallet;
import com.game.scene.testing.Contracts;
import com.game.scene.world.ScenePlayer;
import com.game.table.TravelPassSeasonTable;
import com.game.table.TravelPassTierTable;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import com.google.protobuf.UnknownFieldSet;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * 青云游历手记与活动中心三卡 Java 服务端全链路验收（526–529、190 聚合、战后涨点、幂等、绑定隔离与永不过期）。
 */
class TravelPassFeatureAndServiceTest {

    private static final String SERVICE = TravelPassFeature.SERVICE;

    @Test
    void 战后涨点规则_防挂机与演武隔离_先玩后买与严禁绑石抵扣() throws Exception {
        BattleFixture f = new BattleFixture();
        ScenePlayer player = f.enter(11, 1001);
        long nowMs = f.clock.epochMillis();

        // 1. 常规 PVE 胜 +20；高难 PVE 胜 +30；PVP 胜 +30；合格 PVP 负 +15 -> 合计 95 点（达成第 1..3 档）
        assertThat(f.travelPass.creditBattlePoints(player, battle(1L, player.playerId(),
                MatchMode.MATCH_MODE_PVE_SOLO_VALUE, 1, eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN, true, false, 3, 2, true, 0), nowMs)).isTrue();
        assertThat(f.travelPass.creditBattlePoints(player, battle(2L, player.playerId(),
                MatchMode.MATCH_MODE_PVE_TEAM_VALUE, 2, eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN, true, false, 4, 3, true, 0), nowMs)).isTrue();
        assertThat(f.travelPass.creditBattlePoints(player, battle(3L, player.playerId(),
                MatchMode.MATCH_MODE_1V1_VALUE, 1, eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN, true, false, 5, 4, true, 0), nowMs)).isTrue();
        assertThat(f.travelPass.creditBattlePoints(player, battle(4L, player.playerId(),
                MatchMode.MATCH_MODE_5V5_VALUE, 1, eBattleOutcome.BATTLE_OUTCOME_SIDE_B_WIN, true, false, 3, 2, true, 0), nowMs)).isTrue();

        // 逃跑、挂机 PVP 负局、归元城演武木桩隔离局（boss_trial_kind=9）一律 0 点
        assertThat(f.travelPass.creditBattlePoints(player, battle(5L, player.playerId(),
                MatchMode.MATCH_MODE_PVE_SOLO_VALUE, 1, eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN, true, true, 3, 2, true, 0), nowMs)).isFalse();
        assertThat(f.travelPass.creditBattlePoints(player, battle(6L, player.playerId(),
                MatchMode.MATCH_MODE_1V1_VALUE, 1, eBattleOutcome.BATTLE_OUTCOME_SIDE_B_WIN, true, false, 2, 1, true, 0), nowMs)).isFalse();
        assertThat(f.travelPass.creditBattlePoints(player, battle(7L, player.playerId(),
                MatchMode.MATCH_MODE_PVE_SOLO_VALUE, 1, eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN, true, false, 3, 2, true, 9), nowMs)).isFalse();

        GetTravelPassStateResponse stateResp = call(f, player, "GetTravelPassState",
                GetTravelPassStateRequest.getDefaultInstance(), GetTravelPassStateResponse.parser());
        assertThat(stateResp.getErrorMessage().getId()).isZero();
        var snap = stateResp.getSnapshot();
        assertThat(snap.getAvailable()).isTrue();
        assertThat(snap.getPassId()).isEqualTo(1);
        assertThat(snap.getProgressPoints()).isEqualTo(95);
        assertThat(snap.getClaimableFreeCount()).isEqualTo(3);
        assertThat(snap.getClaimablePremiumCount()).isZero();
        assertThat(snap.getRetroactivePremiumCount()).isEqualTo(3);

        // 2. 只有绑定灵石 500、真实灵石 0 -> 解锁典藏必须被拒（绝不拿绑定灵石抵扣）
        assertThat(f.currency.add(player, Wallet.BOUND_DIAMOND, 500L, Reason.GM_GRANT).ok()).isTrue();
        UnlockTravelPassPremiumRequest unlockReq = UnlockTravelPassPremiumRequest.newBuilder()
                .setClientRequestId(8001L)
                .setPassId(snap.getPassId())
                .setExpectedCurrencyType(snap.getPremiumCurrencyType())
                .setExpectedPrice(snap.getPremiumPrice())
                .setExpectedConfigRevision(snap.getConfigRevision())
                .build();
        UnlockTravelPassPremiumResponse bindReject = call(f, player, "UnlockTravelPassPremium",
                unlockReq, UnlockTravelPassPremiumResponse.parser());
        assertThat(bindReject.getErrorMessage().getId()).isEqualTo(TravelPassService.CURRENCY_NOT_ENOUGH);
        assertThat(player.wallet().balance(Wallet.BOUND_DIAMOND)).isEqualTo(500L);

        // 3. 充值 200 真实灵石 -> 先玩后买解锁典藏，同键重放幂等，换参拒回
        assertThat(f.currency.add(player, Wallet.DIAMOND, 200L, Reason.GM_GRANT).ok()).isTrue();
        UnlockTravelPassPremiumResponse unlocked = call(f, player, "UnlockTravelPassPremium",
                unlockReq, UnlockTravelPassPremiumResponse.parser());
        assertThat(unlocked.getErrorMessage().getId()).isZero();
        assertThat(unlocked.getReplayed()).isFalse();
        assertThat(unlocked.getSnapshot().getPremiumUnlocked()).isTrue();
        assertThat(unlocked.getSnapshot().getClaimablePremiumCount()).isEqualTo(3);
        assertThat(player.wallet().balance(Wallet.DIAMOND)).isEqualTo(200L - snap.getPremiumPrice());
        assertThat(player.wallet().balance(Wallet.BOUND_DIAMOND)).isEqualTo(500L);

        UnlockTravelPassPremiumResponse replayedUnlock = call(f, player, "UnlockTravelPassPremium",
                unlockReq, UnlockTravelPassPremiumResponse.parser());
        assertThat(replayedUnlock.getErrorMessage().getId()).isZero();
        assertThat(replayedUnlock.getReplayed()).isTrue();
        assertThat(player.wallet().balance(Wallet.DIAMOND)).isEqualTo(200L - snap.getPremiumPrice());

        UnlockTravelPassPremiumResponse mismatchUnlock = call(f, player, "UnlockTravelPassPremium",
                unlockReq.toBuilder().setExpectedPrice(snap.getPremiumPrice() + 1).build(),
                UnlockTravelPassPremiumResponse.parser());
        assertThat(mismatchUnlock.getErrorMessage().getId()).isEqualTo(TravelPassService.INVALID_PARAMETER);

        // 4. 一键领取全部已达成双轨奖励（6 档）：所有物品强制 bound=true，同键重放幂等
        ClaimTravelPassRewardRequest claimAll = ClaimTravelPassRewardRequest.newBuilder()
                .setClientRequestId(8002L)
                .setPassId(snap.getPassId())
                .setTierIndex(0)
                .build();
        ClaimTravelPassRewardResponse claimed = call(f, player, "ClaimTravelPassReward",
                claimAll, ClaimTravelPassRewardResponse.parser());
        assertThat(claimed.getErrorMessage().getId()).isZero();
        assertThat(claimed.getReplayed()).isFalse();
        assertThat(claimed.getClaimedCount()).isEqualTo(6);
        assertThat(claimed.getSnapshot().getClaimableFreeCount()).isZero();
        assertThat(claimed.getSnapshot().getClaimablePremiumCount()).isZero();
        assertThat(claimed.getSnapshot().getUnlockedCosmeticKeysList()).contains("frame_travel_qingyun_s1");
        assertThat(player.bags().bag(BagType.INVENTORY).items()).isNotEmpty().allMatch(BagItem::bound);

        ClaimTravelPassRewardResponse replayedClaim = call(f, player, "ClaimTravelPassReward",
                claimAll, ClaimTravelPassRewardResponse.parser());
        assertThat(replayedClaim.getErrorMessage().getId()).isZero();
        assertThat(replayedClaim.getReplayed()).isTrue();
        assertThat(replayedClaim.getClaimedCount()).isEqualTo(6);

        // 5. 佩戴已拥有的纪念头像框成功；佩戴未拥有的称谓被拒；卸下成功
        EquipTravelPassCosmeticResponse equipOk = call(f, player, "EquipTravelPassCosmetic",
                EquipTravelPassCosmeticRequest.newBuilder()
                        .setCosmeticSlot(PlayerTravelPass.COSMETIC_SLOT_FRAME)
                        .setCosmeticKey("frame_travel_qingyun_s1")
                        .build(),
                EquipTravelPassCosmeticResponse.parser());
        assertThat(equipOk.getErrorMessage().getId()).isZero();
        assertThat(equipOk.getSnapshot().getEquippedFrameKey()).isEqualTo("frame_travel_qingyun_s1");

        EquipTravelPassCosmeticResponse unowned = call(f, player, "EquipTravelPassCosmetic",
                EquipTravelPassCosmeticRequest.newBuilder()
                        .setCosmeticSlot(PlayerTravelPass.COSMETIC_SLOT_TITLE)
                        .setCosmeticKey("title_travel_qingyun_s1")
                        .build(),
                EquipTravelPassCosmeticResponse.parser());
        assertThat(unowned.getErrorMessage().getId()).isEqualTo(TravelPassService.COSMETIC_NOT_OWNED);

        EquipTravelPassCosmeticResponse unequipOk = call(f, player, "EquipTravelPassCosmetic",
                EquipTravelPassCosmeticRequest.newBuilder()
                        .setCosmeticSlot(PlayerTravelPass.COSMETIC_SLOT_FRAME)
                        .setCosmeticKey("")
                        .build(),
                EquipTravelPassCosmeticResponse.parser());
        assertThat(unequipOk.getErrorMessage().getId()).isZero();
        assertThat(unequipOk.getSnapshot().getEquippedFrameKey()).isEmpty();
    }

    @Test
    void 活动目录聚合三张卡片_种草卡恒无红点_未购典藏不造假红点() throws Exception {
        BattleFixture f = new BattleFixture();
        ScenePlayer player = f.enter(11, 1002);

        // 0 游历点：游历手记无红点，两张体验卡恒无红点
        GetActivityListResponse list0 = call(f, player, "GetActivityList",
                GetActivityListRequest.getDefaultInstance(), GetActivityListResponse.parser());
        assertThat(list0.getErrorMessage().getId()).isZero();
        PlayerActivityInfo tp0 = findActivity(list0.getActivitiesList(), TravelPassService.ACTIVITY_ID_TRAVEL_PASS);
        PlayerActivityInfo appCard = findActivity(list0.getActivitiesList(), TravelPassService.ACTIVITY_ID_APPEARANCE_SHOWCASE);
        PlayerActivityInfo shopCard = findActivity(list0.getActivitiesList(), TravelPassService.ACTIVITY_ID_SPIRIT_SHOP_SHOWCASE);
        assertThat(tp0.getEntryKind()).isEqualTo(PlayerActivityEntryKind.PLAYER_ACTIVITY_ENTRY_TRAVEL_PASS);
        assertThat(tp0.getHasClaimableReward()).isFalse();
        assertThat(appCard.getEntryKind()).isEqualTo(PlayerActivityEntryKind.PLAYER_ACTIVITY_ENTRY_APPEARANCE_SHOWCASE);
        assertThat(appCard.getIconKey()).isEqualTo("UI/Ugui/TravelPassV1/showcase_appearance_icon");
        assertThat(appCard.getHasClaimableReward()).isFalse();
        assertThat(shopCard.getEntryKind()).isEqualTo(PlayerActivityEntryKind.PLAYER_ACTIVITY_ENTRY_SPIRIT_SHOP_SHOWCASE);
        assertThat(shopCard.getIconKey()).isEqualTo("UI/Ugui/TravelPassV1/showcase_spirit_shop_icon");
        assertThat(shopCard.getHasClaimableReward()).isFalse();

        // 达成第 1 档（30 点）：免费轨可领 -> 游历手记亮红点；领完免费轨后即便典藏未买也必须灭红点
        player.travelPass().findOrAddSeason(1).setProgressPoints(30);
        GetActivityListResponse list1 = call(f, player, "GetActivityList",
                GetActivityListRequest.getDefaultInstance(), GetActivityListResponse.parser());
        assertThat(findActivity(list1.getActivitiesList(), TravelPassService.ACTIVITY_ID_TRAVEL_PASS)
                .getHasClaimableReward()).isTrue();

        ClaimTravelPassRewardResponse claimFree1 = call(f, player, "ClaimTravelPassReward",
                ClaimTravelPassRewardRequest.newBuilder()
                        .setClientRequestId(8011L).setPassId(1).setTierIndex(1).setPremiumTrack(false).build(),
                ClaimTravelPassRewardResponse.parser());
        assertThat(claimFree1.getErrorMessage().getId()).isZero();

        GetActivityListResponse list2 = call(f, player, "GetActivityList",
                GetActivityListRequest.getDefaultInstance(), GetActivityListResponse.parser());
        assertThat(findActivity(list2.getActivitiesList(), TravelPassService.ACTIVITY_ID_TRAVEL_PASS)
                .getHasClaimableReward()).isFalse();
    }

    @Test
    void 持久态未知字段往返保留与畸形存档failClosed() {
        UnknownFieldSet unknownSeason = UnknownFieldSet.newBuilder()
                .addField(99, UnknownFieldSet.Field.newBuilder().addVarint(12345L).build())
                .build();
        UnknownFieldSet unknownRoot = UnknownFieldSet.newBuilder()
                .addField(98, UnknownFieldSet.Field.newBuilder().addVarint(67890L).build())
                .build();
        PlayerTravelPassState raw = PlayerTravelPassState.newBuilder()
                .addSeasons(TravelPassSeasonProgressState.newBuilder()
                        .setPassId(1)
                        .setProgressPoints(60)
                        .setPremiumUnlocked(true)
                        .addUnlockedCosmeticKeys("frame_travel_qingyun_s1")
                        .setUnknownFields(unknownSeason))
                .setEquippedFrameKey("frame_travel_qingyun_s1")
                .setPassRevision(3L)
                .setUnknownFields(unknownRoot)
                .build();
        PlayerTravelPass restored = PlayerTravelPass.restore(raw);
        assertThat(restored.isValid()).isTrue();
        restored.setEquippedFrameKey("");
        PlayerTravelPassState saved = restored.toState();
        assertThat(saved.getUnknownFields().hasField(98)).isTrue();
        assertThat(saved.getSeasons(0).getUnknownFields().hasField(99)).isTrue();

        // 畸形存档（重复 pass_id）fail-closed 保留原态
        PlayerTravelPassState bad = PlayerTravelPassState.newBuilder()
                .addSeasons(TravelPassSeasonProgressState.newBuilder().setPassId(1))
                .addSeasons(TravelPassSeasonProgressState.newBuilder().setPassId(1))
                .build();
        PlayerTravelPass invalid = PlayerTravelPass.restore(bad);
        assertThat(invalid.isValid()).isFalse();
        assertThat(invalid.toState()).isEqualTo(bad);
    }

    @Test
    void 书架模式支持多期并存且典藏价货币仅限真实灵石() {
        var real = BattleFixture.CONFIG;
        var baseSeason = real.travelPassSeason().all().getFirst();
        var s1 = baseSeason.toBuilder().setId(101).setEnabled(1).setStartsAtMs(1_000L).setEndsAtMs(10_000L)
                .setPremiumCurrencyType(Wallet.DIAMOND).build();
        var s2 = baseSeason.toBuilder().setId(102).setEnabled(1).setStartsAtMs(5_000L).setEndsAtMs(20_000L)
                .setPremiumCurrencyType(Wallet.DIAMOND).build();
        var sBadCur = baseSeason.toBuilder().setId(103).setEnabled(1).setStartsAtMs(30_000L).setEndsAtMs(40_000L)
                .setPremiumCurrencyType(Wallet.BOUND_GOLD).build();
        var baseTier = real.travelPassTier().all().getFirst();
        var tiers = List.of(
                baseTier.toBuilder().setId(10101).setPassId(101).setTierIndex(1).build(),
                baseTier.toBuilder().setId(10201).setPassId(102).setTierIndex(1).build(),
                baseTier.toBuilder().setId(10301).setPassId(103).setTierIndex(1).build());
        TravelPassTables parsed = new TravelPassTables(List.of(s1, s2, sBadCur), tiers, real.item().all());
        assertThat(parsed.season(101)).as("永不绝版书架制允许多个合法启用期次并存 A").isNotNull();
        assertThat(parsed.season(102)).as("永不绝版书架制允许多个合法启用期次并存 B").isNotNull();
        assertThat(parsed.season(103)).as("绑定银两定价的典藏手记必须拒绝加载").isNull();
        assertThat(parsed.enabledSeasons()).hasSize(2);
    }

    /** 期次行数、档位序号与档位 id 都按「单个玩家能记多少」校验：正好上限可以，多一行 / 多一位不行（C++ PlayerTravelPassTest 的三条）。 */
    @Test
    void 期次行数到上限可以_多一行拒启动_档位序号越界或同id换序号的期次不开放() {
        assertThat(copiesOfFirstSeason(PlayerTravelPass.MAX_SEASONS).seasons()).hasSize(PlayerTravelPass.MAX_SEASONS);
        assertThatThrownBy(() -> copiesOfFirstSeason(PlayerTravelPass.MAX_SEASONS + 1))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("PlayerTravelPass.MAX_SEASONS");

        assertThat(firstSeasonWithLastTier(132, 32)).as("序号正好到上限").isNotNull();
        assertThat(firstSeasonWithLastTier(133, 33)).as("序号越过上限").isNull();
        assertThat(firstSeasonWithLastTier(110, 11)).as("id 没换、只挪序号：旧领取位会对到另一档上").isNull();
    }

    @Test
    void 开卡附赠框每个套餐只记一次_键比置位多就是坏存档() {
        PlayerTravelPass pass = PlayerTravelPass.empty();
        assertThat(pass.grantBonusFrame(2, "frame_lightcard_season_s1")).isTrue();
        assertThat(pass.grantBonusFrame(2, "frame_lightcard_season_s2")).isTrue();
        assertThat(pass.passRevision()).as("同一套餐换了框也不再送").isEqualTo(1L);
        assertThat(pass.grantBonusFrame(1, "frame_lightcard_season_s1")).isTrue();
        assertThat(pass.passRevision()).as("别的套餐送的是已有的键：只置位，不多记").isEqualTo(2L);
        assertThat(pass.grantBonusFrame(64, "frame_lightcard_s1")).isTrue();
        assertThat(pass.grantBonusFrame(0, "frame_lightcard_s9")).isFalse();
        assertThat(pass.grantBonusFrame(65, "frame_lightcard_s9")).isFalse();

        PlayerTravelPassState saved = pass.toState();
        assertThat(saved.getBonusCosmeticKeysList()).containsExactly("frame_lightcard_season_s1", "frame_lightcard_s1");
        assertThat(saved.getBonusFrameGrantedPlanMask()).isEqualTo(0b11L | Long.MIN_VALUE);
        assertThat(PlayerTravelPass.restore(saved).isValid()).isTrue();
        assertThat(PlayerTravelPass.restore(saved).toState()).isEqualTo(saved);
        assertThat(PlayerTravelPass.restore(saved.toBuilder().setBonusFrameGrantedPlanMask(1L).build()).isValid())
                .as("键比置位的套餐多，只可能是坏存档").isFalse();
    }

    @Test
    void 书架保留参加过的停用与过窗期次_售卖与送礼只看窗口_赠礼入账与撤单() {
        BattleFixture f = new BattleFixture();
        ScenePlayer player = f.enter(11, 1010);
        long nowMs = f.clock.epochMillis();
        var config = BattleFixture.CONFIG;
        var season = config.travelPassSeason().all().getFirst().toBuilder().setSortOrder(0);
        var tier = config.travelPassTier().all().getFirst().toBuilder();
        TravelPassTables tables = new TravelPassTables(
                List.of(season.setId(103).setEnabled(0).build(),
                        season.setId(102).setEnabled(1).setIsArchived(1).setEndsAtMs(nowMs).build(),
                        season.setId(101).setIsArchived(0).setEndsAtMs(0L).build()),
                List.of(tier.setId(10101).setPassId(101).build(), tier.setId(10201).setPassId(102).build(),
                        tier.setId(10301).setPassId(103).build()),
                config.item().all());
        TravelPassService service = new TravelPassService(tables, f.bags, f.currency, f.clock, f.sceneMetrics);
        player.travelPass().findOrAddSeason(103).setProgressPoints(tier.getRequiredPoints());

        // 102 过了窗口又没参加过：不上架；103 停用了但有奖没领：留在架上，只能补领
        var snap = service.buildSnapshot(player, nowMs, 0);
        assertThat(snap.getActivePassId()).isEqualTo(101);
        assertThat(snap.getPremiumGiftPriceDiamond()).isEqualTo(snap.getPremiumPrice()).isPositive();
        assertThat(snap.getBookshelfList()).extracting(b -> b.getPassId()).containsExactly(101, 103);
        assertThat(snap.getBookshelfList()).extracting(b -> b.getOpenForProgress()).containsExactly(true, false);
        assertThat(snap.getBookshelfList()).extracting(b -> b.getOpenForUnlock()).containsExactly(true, false);
        assertThat(snap.getBookshelf(1).getClaimableCount()).isEqualTo(1);

        // 归档标记不放宽窗口：过了窗口不能买、不能送
        assertThat(service.premiumGiftPriceDiamond(102, nowMs - 1)).isEqualTo(snap.getPremiumPrice());
        assertThat(service.premiumGiftPriceDiamond(102, nowMs)).isZero();
        assertThat(service.unlockPremium(null, player, UnlockTravelPassPremiumRequest.newBuilder()
                .setClientRequestId(1L).setPassId(102).build(), nowMs).getErrorMessage().getId())
                .isEqualTo(TravelPassService.NOT_OPEN);

        // 送出时在售、到账时已过窗口：照样入账，之后这一期还能涨点；停用的期次不收
        assertThat(service.grantPremiumFromGift(player, 102, nowMs)).isEqualTo(TravelPassService.OK);
        assertThat(service.grantPremiumFromGift(player, 102, nowMs)).isEqualTo(TravelPassService.ALREADY_UNLOCKED);
        assertThat(service.grantPremiumFromGift(player, 103, nowMs)).isEqualTo(TravelPassService.NOT_OPEN);
        assertThat(service.grantPremiumFromGift(player, 0, nowMs)).isEqualTo(TravelPassService.INVALID_PARAMETER);
        assertThat(service.buildSnapshot(player, nowMs, 0).getBookshelf(1))
                .matches(b -> b.getPassId() == 102 && b.getOpenForProgress() && !b.getOpenForUnlock());

        assertThat(service.revokePremiumFromChargeback(player, 102)).isTrue();
        assertThat(player.travelPass().season(102).premiumUnlocked()).isFalse();
        assertThat(player.travelPass().season(102).premiumUnlockedAtMs()).isZero();
        assertThat(service.revokePremiumFromChargeback(player, 999)).as("本来就没有也算收回").isTrue();
    }

    @Test
    void 永不绝版书架制_切换在研期次单册涨点与满档自动推进() throws Exception {
        BattleFixture f = new BattleFixture();
        ScenePlayer player = f.enter(11, 1009);
        long nowMs = f.clock.epochMillis();

        GetTravelPassStateResponse init = call(f, player, "GetTravelPassState",
                GetTravelPassStateRequest.getDefaultInstance(), GetTravelPassStateResponse.parser());
        assertThat(init.getErrorMessage().getId()).isZero();
        assertThat(init.getSnapshot().getBookshelfCount()).isEqualTo(6);
        assertThat(init.getSnapshot().getActivePassId()).isEqualTo(1);

        // 切换到第 2 期在研
        SelectActiveTravelPassResponse switched = call(f, player, "SelectActiveTravelPass",
                SelectActiveTravelPassRequest.newBuilder().setPassId(2).build(),
                SelectActiveTravelPassResponse.parser());
        assertThat(switched.getErrorMessage().getId()).isZero();
        assertThat(switched.getSnapshot().getActivePassId()).isEqualTo(2);

        // 战后仅给当前在研第 2 期涨点（M-1 单期加点，不给第 1 期多刷）
        assertThat(f.travelPass.creditBattlePoints(player, battle(901L, player.playerId(),
                MatchMode.MATCH_MODE_PVE_SOLO_VALUE, 1, eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN,
                true, false, 3, 2, true, 0), nowMs)).isTrue();
        GetTravelPassStateResponse afterHit = call(f, player, "GetTravelPassState",
                GetTravelPassStateRequest.getDefaultInstance(), GetTravelPassStateResponse.parser());
        var s1 = afterHit.getSnapshot().getBookshelfList().stream().filter(s -> s.getPassId() == 1).findFirst().orElseThrow();
        var s2 = afterHit.getSnapshot().getBookshelfList().stream().filter(s -> s.getPassId() == 2).findFirst().orElseThrow();
        assertThat(s1.getProgressPoints()).isZero();
        assertThat(s2.getProgressPoints()).isEqualTo(20);

        // 第 2 期打满后继续战斗：自动推进到下一个未满档期次（第 1 期）
        player.travelPass().findOrAddSeason(2).setProgressPoints(300);
        assertThat(f.travelPass.creditBattlePoints(player, battle(902L, player.playerId(),
                MatchMode.MATCH_MODE_PVE_SOLO_VALUE, 1, eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN,
                true, false, 3, 2, true, 0), nowMs + 1000L)).isTrue();
        GetTravelPassStateResponse afterAuto = call(f, player, "GetTravelPassState",
                GetTravelPassStateRequest.getDefaultInstance(), GetTravelPassStateResponse.parser());
        assertThat(afterAuto.getSnapshot().getActivePassId()).isEqualTo(1);
        assertThat(afterAuto.getSnapshot().getBookshelfList().stream().filter(s -> s.getPassId() == 1).findFirst().orElseThrow()
                .getProgressPoints()).isEqualTo(20);
    }

    /** 对应 C++ UnrankedPvpAndGuildWarCreditWithoutTheRankedParticipationFlag。 */
    @Test
    void 有效参与只拦正式排位_娱乐与帮战局照给_帮战胜局按普通PVE那档() {
        BattleFixture f = new BattleFixture();
        ScenePlayer player = f.enter(11, 1001);
        eBattleOutcome win = eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN;
        eBattleOutcome loss = eBattleOutcome.BATTLE_OUTCOME_SIDE_B_WIN;

        for (int mode : new int[] {MatchMode.MATCH_MODE_POLARITY_5V5_VALUE, MatchMode.MATCH_MODE_SKILL_CLONE_VALUE,
                MatchMode.MATCH_MODE_5V5_VALUE}) {
            assertThat(gained(f, player, mode, win, false, false)).as("胜 %s", mode).isEqualTo(30);
            assertThat(gained(f, player, mode, loss, false, false)).as("负 %s", mode).isEqualTo(15);
        }
        for (int mode : new int[] {MatchMode.MATCH_MODE_GUILD_WAR_PVP_VALUE, MatchMode.MATCH_MODE_GUILD_WAR_SIEGE_VALUE}) {
            assertThat(gained(f, player, mode, win, false, false)).as("帮战胜 %s", mode).isEqualTo(20);
            assertThat(gained(f, player, mode, loss, false, false)).as("帮战负 %s", mode).isEqualTo(15);
        }
        assertThat(gained(f, player, MatchMode.MATCH_MODE_PVP_TEAM_VALUE, win, true, true)).isEqualTo(30);
        assertThat(gained(f, player, MatchMode.MATCH_MODE_PVP_TEAM_VALUE, win, true, false)).as("排位没有有效参与，赢了也不给").isZero();
    }

    /** 从 0 点打一局，返回第一期涨了多少点。 */
    private static int gained(BattleFixture f, ScenePlayer player, int mode, eBattleOutcome outcome, boolean ranked,
                              boolean participated) {
        player.travelPass().findOrAddSeason(1).setProgressPoints(0);
        f.travelPass.creditBattlePoints(player, battle(1L, player.playerId(), mode, 1, outcome, participated, false, 4, 2, true, 0)
                .toBuilder().setCompetitiveRanked(ranked).build(), f.clock.epochMillis());
        return player.travelPass().findOrAddSeason(1).progressPoints();
    }

    private static BattleSettlementData battle(long battleId, long playerId, int matchMode, int difficulty,
                                               eBattleOutcome outcome, boolean participated, boolean fled,
                                               int totalRounds, int manualRounds, boolean effectiveContrib,
                                               int bossTrialKind) {
        return BattleSettlementData.newBuilder()
                .setBattleId(battleId)
                .setPlayerId(playerId)
                .setMatchMode(matchMode)
                .setBattleDifficulty(difficulty)
                .setOutcome(outcome)
                .setPlayerTeamIndex(0)
                .setParticipated(participated)
                .setFled(fled)
                .setTotalRounds(totalRounds)
                .setManualActionRounds(manualRounds)
                .setEffectiveCombatContribution(effectiveContrib)
                .setBossTrialKind(bossTrialKind)
                .build();
    }

    /** 拿第一期和它的全部档位复制出 count 期。 */
    private static TravelPassTables copiesOfFirstSeason(int count) {
        var config = BattleFixture.CONFIG;
        var season = config.travelPassSeason().all().getFirst();
        List<TravelPassSeasonTable> seasons = new ArrayList<>();
        List<TravelPassTierTable> tiers = new ArrayList<>();
        for (int id = 90_000; id < 90_000 + count; id++) {
            seasons.add(season.toBuilder().setId(id).build());
            for (TravelPassTierTable tier : config.travelPassTier().all()) {
                if (tier.getPassId() == season.getId()) {
                    tiers.add(tier.toBuilder().setId(id * 100 + tier.getTierIndex()).setPassId(id).build());
                }
            }
        }
        return new TravelPassTables(seasons, tiers, config.item().all());
    }

    /** 真实第一期，只把末档（id 110、序号 10）换成给定的 id 与序号；校验不过返回 null。 */
    private static TravelPassTables.ResolvedSeason firstSeasonWithLastTier(int tierId, int tierIndex) {
        var config = BattleFixture.CONFIG;
        var tiers = config.travelPassTier().all().stream().filter(tier -> tier.getPassId() == 1)
                .map(tier -> tier.getId() == 110 ? tier.toBuilder().setId(tierId).setTierIndex(tierIndex).build() : tier)
                .toList();
        return new TravelPassTables(config.travelPassSeason().all(), tiers, config.item().all()).season(1);
    }

    private static PlayerActivityInfo findActivity(List<PlayerActivityInfo> list, int id) {
        return list.stream().filter(a -> a.getActivityId() == id).findFirst().orElseThrow();
    }

    private static <R extends Message> R call(BattleFixture f, ScenePlayer player, String method, Message req,
                                              com.google.protobuf.Parser<R> parser) throws InvalidProtocolBufferException {
        int msgId = Contracts.REGISTRY.requireId(SERVICE, method);
        long reqId = f.request(player, msgId, req);
        MessageContent reply = f.pushes(player, msgId).stream()
                .filter(m -> m.getId() == reqId).findFirst().orElseThrow();
        return parser.parseFrom(reply.getSerializedMessage());
    }
}
