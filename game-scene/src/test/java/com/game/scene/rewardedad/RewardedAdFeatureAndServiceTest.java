package com.game.scene.rewardedad;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.player.store.state.PlayerState;
import com.game.proto.AdClientPlatform;
import com.game.proto.BeginRewardedAdSessionRequest;
import com.game.proto.BeginRewardedAdSessionResponse;
import com.game.proto.ClaimRewardedAdRequest;
import com.game.proto.ClaimRewardedAdResponse;
import com.game.proto.GetRewardedAdInfoRequest;
import com.game.proto.GetRewardedAdInfoResponse;
import com.game.proto.MessageContent;
import com.game.scene.battle.BattleFixture;
import com.game.scene.player.PlayerClientRequestLedger;
import com.game.scene.player.Wallet;
import com.game.scene.testing.Contracts;
import com.game.scene.world.ScenePlayer;
import com.game.scene.world.WorldTestAccess;
import com.game.table.RewardedAdSlotTable;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * 零拒审激励视频广告系统全链路验收（对齐 C++ {@code player_rewarded_ad_test.cpp} 与 {@code docs/design/rewarded-ad-system.md}）。
 */
class RewardedAdFeatureAndServiceTest {

    private static final String SERVICE = RewardedAdFeature.SERVICE;
    private static final long BASE_DAY_MS = 1_760_000_000_000L; // 2025-10-09 UTC

    private static RewardedAdSlotTable enabledSlot(int slotId, boolean requireSsv) {
        return RewardedAdSlotTable.newBuilder()
                .setId(slotId)
                .setEnabled(1)
                .setMinLevel(10)
                .setDailyLimit(2)
                .setCooldownSec(60)
                .setMinWatchSec(15)
                .setSessionTtlSec(300)
                .setCurrencyType(Wallet.BOUND_GOLD)
                .setRewardAmount(300L)
                .setRequireSsv(requireSsv ? 1 : 0)
                .setPlatformMask(3) // 微信 + 抖音小游戏
                .build();
    }

    @Test
    void 真实配表默认关闭且非法币种被failClosed拒载() throws Exception {
        BattleFixture f = new BattleFixture();
        assertThat(f.rewardedAdTables.allRowsValid()).isTrue();
        ScenePlayer player = f.enter(11, 1001);
        player.setLevel(15);

        GetRewardedAdInfoResponse info = call(f, player, "GetRewardedAdInfo",
                GetRewardedAdInfoRequest.newBuilder()
                        .setClientPlatform(AdClientPlatform.AD_CLIENT_PLATFORM_WECHAT_MINIGAME_VALUE)
                        .build(),
                GetRewardedAdInfoResponse.parser());
        assertThat(info.getErrorMessage().getId()).isZero();
        assertThat(info.getSlotsList()).hasSize(4);
        assertThat(info.getSlotsList()).allSatisfy(s -> assertThat(s.getEnabled()).isFalse());
        assertThat(info.getSlots(0)).satisfies(s -> {
            assertThat(s.getSlotId()).isEqualTo(1);
            assertThat(s.getEnabled()).isFalse();
            assertThat(s.getDailyLimit()).isEqualTo(14);
            assertThat(s.getCurrencyType()).isEqualTo(Wallet.BOUND_GOLD);
            assertThat(s.getRewardAmount()).isEqualTo(300L);
            assertThat(s.getRewardKind()).isEqualTo(RewardedAdRules.REWARD_KIND_BIND_GOLD);
        });
        assertThat(info.getSlotsList().subList(1, 4)).allSatisfy(s -> {
            assertThat(s.getRewardAmount()).isZero();
            assertThat(s.getRewardKind()).isBetween(2, 4);
        });

        BeginRewardedAdSessionResponse begin = call(f, player, "BeginRewardedAdSession",
                BeginRewardedAdSessionRequest.newBuilder()
                        .setSlotId(1)
                        .setClientPlatform(AdClientPlatform.AD_CLIENT_PLATFORM_WECHAT_MINIGAME_VALUE)
                        .build(),
                BeginRewardedAdSessionResponse.parser());
        assertThat(begin.getErrorMessage().getId()).isEqualTo(RewardedAdService.DISABLED);

        // 误配流通银两 (0) 必须 fail-closed 拦截
        RewardedAdSlotTable badGoldSlot = enabledSlot(99, false).toBuilder()
                .setCurrencyType(Wallet.GOLD).build();
        RewardedAdTables badTables = new RewardedAdTables(List.of(badGoldSlot));
        assertThat(badTables.allRowsValid()).isFalse();
        assertThat(badTables.slot(99)).isNull();
    }

    @Test
    void 完整观看发绑定银两_冷却_日限_幂等重放_抗回拨与重连存盘() {
        BattleFixture f = new BattleFixture();
        ScenePlayer player = f.enter(11, 2001);
        RewardedAdTables tables = new RewardedAdTables(List.of(enabledSlot(1, false)));
        RewardedAdService svc = new RewardedAdService(tables, f.currency, f.clock, f.sceneMetrics);

        // 1. 等级 < 10 与未开放平台被拒
        player.setLevel(9);
        assertThat(svc.beginSession(f.world, player,
                BeginRewardedAdSessionRequest.newBuilder().setSlotId(1)
                        .setClientPlatform(AdClientPlatform.AD_CLIENT_PLATFORM_WECHAT_MINIGAME_VALUE).build(),
                BASE_DAY_MS).getErrorMessage().getId())
                .isEqualTo(RewardedAdService.LEVEL_NOT_ENOUGH);

        player.setLevel(10);
        assertThat(svc.beginSession(f.world, player,
                BeginRewardedAdSessionRequest.newBuilder().setSlotId(1)
                        .setClientPlatform(AdClientPlatform.AD_CLIENT_PLATFORM_IOS_APP_VALUE).build(),
                BASE_DAY_MS).getErrorMessage().getId())
                .isEqualTo(RewardedAdService.PLATFORM_UNSUPPORTED);

        // 2. 签发会话 + 观看不足 15 秒拒绝 + 伪造 session 拒绝
        BeginRewardedAdSessionResponse s1 = svc.beginSession(f.world, player,
                BeginRewardedAdSessionRequest.newBuilder().setSlotId(1)
                        .setClientPlatform(AdClientPlatform.AD_CLIENT_PLATFORM_WECHAT_MINIGAME_VALUE).build(),
                BASE_DAY_MS);
        assertThat(s1.getErrorMessage().getId()).isZero();
        assertThat(s1.getAdSessionId()).isPositive();

        // 验证会话已落到 PlayerState（断线重连后仍可补领）
        PlayerState persistedMidWatch = WorldTestAccess.persistentState(player);
        assertThat(persistedMidWatch.getClientRequestLedger().getRewardedAd().getActiveSessionId())
                .isEqualTo(s1.getAdSessionId());

        assertThat(svc.claim(f.world, player, ClaimRewardedAdRequest.newBuilder()
                .setClientRequestId(5001L).setSlotId(1).setAdSessionId(s1.getAdSessionId()).build(),
                BASE_DAY_MS + 14_000L).getErrorMessage().getId())
                .isEqualTo(RewardedAdService.WATCH_TOO_SHORT);

        assertThat(svc.claim(f.world, player, ClaimRewardedAdRequest.newBuilder()
                .setClientRequestId(5002L).setSlotId(1).setAdSessionId(s1.getAdSessionId() + 1L).build(),
                BASE_DAY_MS + 20_000L).getErrorMessage().getId())
                .isEqualTo(RewardedAdService.SESSION_INVALID);

        // 3. 满 15 秒成功领奖：仅增加绑定银两，流通银两恒为 0
        ClaimRewardedAdRequest claim1 = ClaimRewardedAdRequest.newBuilder()
                .setClientRequestId(5003L).setSlotId(1).setAdSessionId(s1.getAdSessionId()).build();
        ClaimRewardedAdResponse c1 = svc.claim(f.world, player, claim1, BASE_DAY_MS + 20_000L);
        assertThat(c1.getErrorMessage().getId()).isZero();
        assertThat(c1.getReplayed()).isFalse();
        assertThat(c1.getCurrencyType()).isEqualTo(Wallet.BOUND_GOLD);
        assertThat(c1.getRewardAmount()).isEqualTo(300L);
        assertThat(c1.getCurrencyBalance()).isEqualTo(300L);
        assertThat(c1.getGoldBalance()).isZero();
        assertThat(c1.getSlot().getClaimedToday()).isEqualTo(1);
        assertThat(player.wallet().balance(Wallet.BOUND_GOLD)).isEqualTo(300L);
        assertThat(player.wallet().balance(Wallet.GOLD)).isZero();

        // 4. 幂等重放（即使在冷却中且会话已清零）返回成功 replayed=true；改参数回 1005
        ClaimRewardedAdResponse replay = svc.claim(f.world, player, claim1, BASE_DAY_MS + 21_000L);
        assertThat(replay.getErrorMessage().getId()).isZero();
        assertThat(replay.getReplayed()).isTrue();
        assertThat(replay.getCurrencyBalance()).isEqualTo(300L);
        assertThat(player.wallet().balance(Wallet.BOUND_GOLD)).isEqualTo(300L);

        assertThat(svc.claim(f.world, player, claim1.toBuilder().setAdSessionId(999L).build(),
                BASE_DAY_MS + 22_000L).getErrorMessage().getId())
                .isEqualTo(RewardedAdService.INVALID_PARAMETER);

        // 5. 60 秒冷却内开新会话拒 39005；满 60 秒可第 2 次领奖至 600 绑银
        assertThat(svc.beginSession(f.world, player,
                BeginRewardedAdSessionRequest.newBuilder().setSlotId(1)
                        .setClientPlatform(AdClientPlatform.AD_CLIENT_PLATFORM_DOUYIN_MINIGAME_VALUE).build(),
                BASE_DAY_MS + 79_000L).getErrorMessage().getId())
                .isEqualTo(RewardedAdService.COOLDOWN);

        long t2 = BASE_DAY_MS + 80_000L;
        BeginRewardedAdSessionResponse s2 = svc.beginSession(f.world, player,
                BeginRewardedAdSessionRequest.newBuilder().setSlotId(1)
                        .setClientPlatform(AdClientPlatform.AD_CLIENT_PLATFORM_DOUYIN_MINIGAME_VALUE).build(),
                t2);
        assertThat(s2.getErrorMessage().getId()).isZero();

        // 超过 300s TTL 过期拒 39007
        assertThat(svc.claim(f.world, player, ClaimRewardedAdRequest.newBuilder()
                .setClientRequestId(5004L).setSlotId(1).setAdSessionId(s2.getAdSessionId()).build(),
                t2 + 301_000L).getErrorMessage().getId())
                .isEqualTo(RewardedAdService.SESSION_EXPIRED);

        ClaimRewardedAdResponse c2 = svc.claim(f.world, player, ClaimRewardedAdRequest.newBuilder()
                .setClientRequestId(5005L).setSlotId(1).setAdSessionId(s2.getAdSessionId()).build(),
                t2 + 20_000L);
        assertThat(c2.getErrorMessage().getId()).isZero();
        assertThat(player.wallet().balance(Wallet.BOUND_GOLD)).isEqualTo(600L);
        assertThat(c2.getSlot().getClaimedToday()).isEqualTo(2);

        // 6. 本周已满 2/2 拒 39004；同周次日不重置；时钟回拨 1 周绝不清零；下周一 05:00 后清零恢复
        assertThat(svc.beginSession(f.world, player,
                BeginRewardedAdSessionRequest.newBuilder().setSlotId(1)
                        .setClientPlatform(AdClientPlatform.AD_CLIENT_PLATFORM_WECHAT_MINIGAME_VALUE).build(),
                t2 + 90_000L).getErrorMessage().getId())
                .isEqualTo(RewardedAdService.DAILY_LIMIT_REACHED);

        assertThat(svc.beginSession(f.world, player,
                BeginRewardedAdSessionRequest.newBuilder().setSlotId(1)
                        .setClientPlatform(AdClientPlatform.AD_CLIENT_PLATFORM_WECHAT_MINIGAME_VALUE).build(),
                BASE_DAY_MS + RewardedAdRules.DAY_MS).getErrorMessage().getId())
                .isEqualTo(RewardedAdService.DAILY_LIMIT_REACHED);

        assertThat(svc.beginSession(f.world, player,
                BeginRewardedAdSessionRequest.newBuilder().setSlotId(1)
                        .setClientPlatform(AdClientPlatform.AD_CLIENT_PLATFORM_WECHAT_MINIGAME_VALUE).build(),
                BASE_DAY_MS - RewardedAdRules.WEEK_MS).getErrorMessage().getId())
                .isEqualTo(RewardedAdService.DAILY_LIMIT_REACHED);

        long nextWeekMs = c2.getSlot().getNextResetMs();
        BeginRewardedAdSessionResponse s3 = svc.beginSession(f.world, player,
                BeginRewardedAdSessionRequest.newBuilder().setSlotId(1)
                        .setClientPlatform(AdClientPlatform.AD_CLIENT_PLATFORM_WECHAT_MINIGAME_VALUE).build(),
                nextWeekMs);
        assertThat(s3.getErrorMessage().getId()).isZero();

        // 7. 持久化往返验证
        PlayerState saved = WorldTestAccess.persistentState(player);
        PlayerClientRequestLedger restored = PlayerClientRequestLedger.restore(saved.getClientRequestLedger());
        assertThat(restored.isValid()).isTrue();
        assertThat(restored.rewardedAd().getTotalClaimedLifetime()).isEqualTo(2L);
        assertThat(restored.rewardedAd().getActiveSessionId()).isEqualTo(s3.getAdSessionId());

        // 8. 货币封禁与冻结保护
        assertThat(f.currency.block(player, Wallet.BOUND_GOLD)).isZero();
        assertThat(svc.claim(f.world, player, ClaimRewardedAdRequest.newBuilder()
                .setClientRequestId(5006L).setSlotId(1).setAdSessionId(s3.getAdSessionId()).build(),
                nextWeekMs + 20_000L).getErrorMessage().getId())
                .isEqualTo(RewardedAdService.CURRENCY_BLOCKED);
        assertThat(f.currency.unblock(player, Wallet.BOUND_GOLD)).isZero();

        WorldTestAccess.startFreezing(player);
        assertThat(svc.claim(f.world, player, ClaimRewardedAdRequest.newBuilder()
                .setClientRequestId(5007L).setSlotId(1).setAdSessionId(s3.getAdSessionId()).build(),
                nextWeekMs + 20_000L).getErrorMessage().getId())
                .isEqualTo(RewardedAdService.FROZEN);
    }

    @Test
    void 重复冲突广告位failClosed整槽移除且拒绝下发与领奖() {
        RewardedAdTables dupTables = new RewardedAdTables(List.of(
                enabledSlot(1, false),
                enabledSlot(1, true)));
        assertThat(dupTables.allRowsValid()).isFalse();
        assertThat(dupTables.slot(1)).as("冲突重复广告位必须整槽剔除").isNull();
        BattleFixture f = new BattleFixture();
        ScenePlayer player = f.enter(11, 2002L);
        player.setLevel(15);
        RewardedAdService svc = new RewardedAdService(dupTables, f.currency, f.clock, f.sceneMetrics);
        assertThat(svc.beginSession(f.world, player,
                BeginRewardedAdSessionRequest.newBuilder().setSlotId(1)
                        .setClientPlatform(AdClientPlatform.AD_CLIENT_PLATFORM_WECHAT_MINIGAME_VALUE).build(),
                BASE_DAY_MS).getErrorMessage().getId()).isEqualTo(RewardedAdService.UNAVAILABLE);
    }

    @Test
    void 混有非法行时GetInfo必须failClosed拒下发避免死按钮() {
        RewardedAdSlotTable validRow = enabledSlot(1, false);
        RewardedAdSlotTable badRow = enabledSlot(2, false).toBuilder().setCurrencyType(Wallet.GOLD).build();
        RewardedAdTables mixedTables = new RewardedAdTables(List.of(validRow, badRow));
        assertThat(mixedTables.allRowsValid()).isFalse();
        assertThat(mixedTables.slots()).hasSize(1);

        BattleFixture f = new BattleFixture();
        ScenePlayer player = f.enter(11, 2003L);
        player.setLevel(15);
        RewardedAdService svc = new RewardedAdService(mixedTables, f.currency, f.clock, f.sceneMetrics);

        GetRewardedAdInfoResponse info = svc.getInfo(player,
                GetRewardedAdInfoRequest.newBuilder()
                        .setClientPlatform(AdClientPlatform.AD_CLIENT_PLATFORM_WECHAT_MINIGAME_VALUE).build(),
                BASE_DAY_MS);
        assertThat(info.getErrorMessage().getId()).isEqualTo(RewardedAdService.UNAVAILABLE);
        assertThat(info.getSlotsList()).isEmpty();
    }

    @Test
    void B4多类型槽位_幻境重随每局限1次_衣柜续时试穿不污染拥有位图_神秘商人个人换货() {
        RewardedAdSlotTable s2 = RewardedAdSlotTable.newBuilder()
                .setId(2).setEnabled(1).setMinLevel(10).setDailyLimit(7).setCooldownSec(0)
                .setMinWatchSec(15).setSessionTtlSec(300)
                .setCurrencyType(Wallet.BOUND_GOLD).setRewardAmount(0L).setRequireSsv(0)
                .setPlatformMask(15).setRewardKind(RewardedAdRules.REWARD_KIND_TOWER_BOON_REROLL).build();
        RewardedAdSlotTable s3 = RewardedAdSlotTable.newBuilder()
                .setId(3).setEnabled(1).setMinLevel(10).setDailyLimit(7).setCooldownSec(0)
                .setMinWatchSec(15).setSessionTtlSec(300)
                .setCurrencyType(Wallet.BOUND_GOLD).setRewardAmount(0L).setRequireSsv(0)
                .setPlatformMask(15).setRewardKind(RewardedAdRules.REWARD_KIND_WARDROBE_1H_TRIAL).build();
        RewardedAdSlotTable s4 = RewardedAdSlotTable.newBuilder()
                .setId(4).setEnabled(1).setMinLevel(10).setDailyLimit(5).setCooldownSec(0)
                .setMinWatchSec(15).setSessionTtlSec(300)
                .setCurrencyType(Wallet.BOUND_GOLD).setRewardAmount(0L).setRequireSsv(0)
                .setPlatformMask(15).setRewardKind(RewardedAdRules.REWARD_KIND_MERCHANT_PERSONAL_REFRESH).build();
        // 非货币槽位误配 reward_amount > 0 必须 fail-closed 拦截。
        assertThat(new RewardedAdTables(List.of(s2.toBuilder().setRewardAmount(50L).build())).allRowsValid()).isFalse();

        BattleFixture f = new BattleFixture();
        ScenePlayer player = f.enter(11, 2004L);
        player.setLevel(15);
        RewardedAdTables b4Tables = new RewardedAdTables(List.of(enabledSlot(1, false), s2, s3, s4));
        assertThat(b4Tables.allRowsValid()).isTrue();
        RewardedAdService svc = new RewardedAdService(b4Tables, f.currency, f.clock, f.sceneMetrics)
                .withServices(f.season, f.appearance, f.merchant);

        // 1) Slot 2：五行幻境奇策重随（零绑银产出 + M-7 每局限 1 次硬闸）
        player.season().setWuxingTower(com.game.player.store.state.WuxingTowerState.newBuilder()
                .setWeekKey(3000)
                .setRunActive(true)
                .setRunId(77L)
                .setCurrentFloor(2)
                .addAllPendingOfferSigilIds(List.of(101, 102, 103))
                .build());
        BeginRewardedAdSessionResponse b2 = svc.beginSession(f.world, player,
                BeginRewardedAdSessionRequest.newBuilder().setSlotId(2)
                        .setClientPlatform(AdClientPlatform.AD_CLIENT_PLATFORM_WECHAT_MINIGAME_VALUE).build(),
                BASE_DAY_MS);
        assertThat(b2.getErrorMessage().getId()).isZero();
        ClaimRewardedAdResponse c2 = svc.claim(f.world, player, ClaimRewardedAdRequest.newBuilder()
                .setClientRequestId(20001L).setSlotId(2).setAdSessionId(b2.getAdSessionId())
                .setTargetParamU32(77).build(), BASE_DAY_MS + 20_000L);
        assertThat(c2.getErrorMessage().getId()).isZero();
        assertThat(c2.getRewardKind()).isEqualTo(RewardedAdRules.REWARD_KIND_TOWER_BOON_REROLL);
        assertThat(c2.getRewardAmount()).isZero();
        assertThat(c2.getRerolledSigilIdsList()).hasSize(3);
        assertThat(player.wallet().balance(Wallet.BOUND_GOLD)).isZero();
        assertThat(player.season().wuxingTower().getAdRerollUsedRunId()).isEqualTo(77L);

        // 同一局 run_id=77 二次重随必须被 M-7 硬闸拒绝。
        BeginRewardedAdSessionResponse b2Dup = svc.beginSession(f.world, player,
                BeginRewardedAdSessionRequest.newBuilder().setSlotId(2)
                        .setClientPlatform(AdClientPlatform.AD_CLIENT_PLATFORM_WECHAT_MINIGAME_VALUE).build(),
                BASE_DAY_MS + 30_000L);
        assertThat(b2Dup.getErrorMessage().getId()).isZero();
        ClaimRewardedAdResponse c2Dup = svc.claim(f.world, player, ClaimRewardedAdRequest.newBuilder()
                .setClientRequestId(20002L).setSlotId(2).setAdSessionId(b2Dup.getAdSessionId())
                .setTargetParamU32(77).build(), BASE_DAY_MS + 50_000L);
        assertThat(c2Dup.getErrorMessage().getId()).isEqualTo(RewardedAdService.DAILY_LIMIT_REACHED);

        // 2) Slot 3：衣柜额外 1 小时试穿（绝不置位永久拥有位图 ownedBits）
        String targetAppearanceId = f.appearanceTables.enabledEntries().stream()
                .map(com.game.scene.appearance.AppearanceTables.Entry::appearanceId)
                .filter(id -> !id.equals(player.appearanceId()))
                .findFirst().orElseThrow();
        byte[] ownedBefore = player.appearance().ownedBitsCopy();
        BeginRewardedAdSessionResponse b3 = svc.beginSession(f.world, player,
                BeginRewardedAdSessionRequest.newBuilder().setSlotId(3)
                        .setClientPlatform(AdClientPlatform.AD_CLIENT_PLATFORM_WECHAT_MINIGAME_VALUE).build(),
                BASE_DAY_MS + 60_000L);
        assertThat(b3.getErrorMessage().getId()).isZero();
        ClaimRewardedAdResponse c3 = svc.claim(f.world, player, ClaimRewardedAdRequest.newBuilder()
                .setClientRequestId(30001L).setSlotId(3).setAdSessionId(b3.getAdSessionId())
                .setTargetParamStr(targetAppearanceId).build(), BASE_DAY_MS + 80_000L);
        assertThat(c3.getErrorMessage().getId()).isZero();
        assertThat(c3.getRewardKind()).isEqualTo(RewardedAdRules.REWARD_KIND_WARDROBE_1H_TRIAL);
        assertThat(c3.getRewardAmount()).isZero();
        assertThat(player.appearance().trialAppearanceId()).isEqualTo(targetAppearanceId);
        assertThat(player.appearance().trialExpiresAt()).isGreaterThan((BASE_DAY_MS + 80_000L) / 1000L);
        assertThat(player.appearance().ownedBitsCopy()).isEqualTo(ownedBefore);

        // 3) Slot 4：神秘商人个人换货（每轮限 1 次 + 确定性个人货架生效）
        int firstGoodsId = f.merchantTables.allGoods().stream()
                .filter(g -> g.getWeight() > 0)
                .map(com.game.table.MysteryMerchantGoodsTable::getId)
                .findFirst().orElseThrow();
        com.game.proto.MysteryMerchantState mState = com.game.proto.MysteryMerchantState.newBuilder()
                .setRoundId(501L)
                .setSceneId(player.scene().sceneId())
                .setPosition(com.game.proto.Vector3.newBuilder()
                        .setX(player.position().x())
                        .setY(player.position().y())
                        .build())
                .setAppearAtMs(BASE_DAY_MS)
                .setExpireAtMs(BASE_DAY_MS + 3_600_000L)
                .addShelf(com.game.proto.MysteryMerchantShelfEntry.newBuilder()
                        .setGoodsId(firstGoodsId).setDiscountPercent(60).build())
                .build();
        f.merchant.applyState(mState, BASE_DAY_MS + 90_000L);
        BeginRewardedAdSessionResponse b4 = svc.beginSession(f.world, player,
                BeginRewardedAdSessionRequest.newBuilder().setSlotId(4)
                        .setClientPlatform(AdClientPlatform.AD_CLIENT_PLATFORM_WECHAT_MINIGAME_VALUE).build(),
                BASE_DAY_MS + 90_000L);
        assertThat(b4.getErrorMessage().getId()).isZero();
        ClaimRewardedAdResponse c4 = svc.claim(f.world, player, ClaimRewardedAdRequest.newBuilder()
                .setClientRequestId(40001L).setSlotId(4).setAdSessionId(b4.getAdSessionId())
                .setTargetParamU32(501).build(), BASE_DAY_MS + 110_000L);
        assertThat(c4.getErrorMessage().getId()).isZero();
        assertThat(c4.getRewardKind()).isEqualTo(RewardedAdRules.REWARD_KIND_MERCHANT_PERSONAL_REFRESH);
        assertThat(player.clientRequestLedger().rewardedAd().getMerchantRerollRoundId()).isEqualTo(501L);
        assertThat(player.clientRequestLedger().rewardedAd().getMerchantRerollSeq()).isEqualTo(1);
        assertThat(f.merchant.buildInfo(player, BASE_DAY_MS + 115_000L).getGoodsList()).isNotEmpty();

        // 同轮二次换货必须被拒绝（kMysteryMerchantLimitReached）。
        BeginRewardedAdSessionResponse b4Dup = svc.beginSession(f.world, player,
                BeginRewardedAdSessionRequest.newBuilder().setSlotId(4)
                        .setClientPlatform(AdClientPlatform.AD_CLIENT_PLATFORM_WECHAT_MINIGAME_VALUE).build(),
                BASE_DAY_MS + 120_000L);
        assertThat(b4Dup.getErrorMessage().getId()).isZero();
        ClaimRewardedAdResponse c4Dup = svc.claim(f.world, player, ClaimRewardedAdRequest.newBuilder()
                .setClientRequestId(40002L).setSlotId(4).setAdSessionId(b4Dup.getAdSessionId())
                .setTargetParamU32(501).build(), BASE_DAY_MS + 140_000L);
        assertThat(c4Dup.getErrorMessage().getId())
                .isEqualTo(com.game.table.MysteryMerchantErrorTip.mystery_merchant_error.kMysteryMerchantLimitReached_VALUE);

        // 4) 未知字段往返证据（支撑 0033.schema ALLOW_ADDITIONS 对 RewardedAdLedgerState 与 WuxingTowerState）
        var uf = com.google.protobuf.UnknownFieldSet.newBuilder()
                .addField(999, com.google.protobuf.UnknownFieldSet.Field.newBuilder().addVarint(42L).build())
                .build();
        player.clientRequestLedger().setRewardedAd(
                player.clientRequestLedger().rewardedAd().toBuilder().setUnknownFields(uf).build());
        player.season().setWuxingTower(
                player.season().wuxingTower().toBuilder().setUnknownFields(uf).build());
        PlayerState saved = WorldTestAccess.persistentState(player);
        assertThat(saved.getClientRequestLedger().getRewardedAd().getUnknownFields().hasField(999)).isTrue();
        assertThat(saved.getSeason().getWuxingTower().getUnknownFields().hasField(999)).isTrue();
    }

    @Test
    void B5渠道分发门控矩阵_无版号小游戏禁付费_Steam禁激励视频_全渠道零外链() {
        for (String ch : List.of("wechat_minigame_unlicensed", "douyin_minigame_unlicensed")) {
            DistributionPolicy p = DistributionPolicy.resolve(ch);
            assertThat(p.allowIap()).isFalse();
            assertThat(p.allowGifting()).isFalse();
            assertThat(p.allowSteamDlc()).isFalse();
            assertThat(p.allowRewardedAds()).isTrue();
            assertThat(p.allowExternalPayment()).isFalse();
        }
        DistributionPolicy steam = DistributionPolicy.resolve("steam_pc");
        assertThat(steam.allowIap()).isTrue();
        assertThat(steam.allowGifting()).isTrue();
        assertThat(steam.allowSteamDlc()).isTrue();
        assertThat(steam.allowRewardedAds()).isFalse();
        assertThat(steam.allowExternalPayment()).isFalse();

        for (String ch : List.of("ios_app_store", "google_play", "cn_android", "wechat_minigame_licensed")) {
            DistributionPolicy p = DistributionPolicy.resolve(ch);
            assertThat(p.allowIap()).isTrue();
            assertThat(p.allowGifting()).isTrue();
            assertThat(p.allowRewardedAds()).isTrue();
            assertThat(p.allowSteamDlc()).isFalse();
            assertThat(p.allowExternalPayment()).isFalse();
        }
        DistributionPolicy unknown = DistributionPolicy.resolve("unknown");
        assertThat(unknown.allowIap()).isFalse();
        assertThat(unknown.allowGifting()).isFalse();
        assertThat(unknown.allowRewardedAds()).isFalse();
        assertThat(unknown.allowSteamDlc()).isFalse();
        assertThat(unknown.allowExternalPayment()).isFalse();
    }

    private static <T extends Message> T call(BattleFixture f, ScenePlayer player, String method,
                                              Message req, com.google.protobuf.Parser<T> parser)
            throws InvalidProtocolBufferException {
        int msgId = Contracts.REGISTRY.requireId(SERVICE, method);
        long reqId = f.request(player, msgId, req);
        MessageContent reply = f.pushes(player, msgId).stream()
                .filter(m -> m.getId() == reqId).findFirst().orElseThrow();
        return parser.parseFrom(reply.getSerializedMessage());
    }
}
