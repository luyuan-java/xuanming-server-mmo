package com.game.scene.rename;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.api.proto.ClientForward;
import com.game.api.proto.PlayerEnter;
import com.game.api.proto.PlayerLeave;
import com.game.common.RunMode;
import com.game.player.store.PlayerStore.RenameOutcome;
import com.game.player.store.PlayerStore.RenameStatus;
import com.game.player.store.state.PlayerRenameOpState;
import com.game.player.store.state.PlayerRenameState;
import com.game.player.store.state.PlayerState;
import com.game.proto.BagHeldItemInfo;
import com.game.proto.MessageContent;
import com.game.proto.PlayerRenamedNotify;
import com.game.proto.RenamePetRequest;
import com.game.proto.RenamePetResponse;
import com.game.proto.RenamePlayerRequest;
import com.game.proto.RenamePlayerResponse;
import com.game.proto.content_guard.CheckTextResponse;
import com.game.proto.content_guard.TextScene;
import com.game.proto.content_guard.TextVerdict;
import com.game.scene.audit.AssetAudit.Reason;
import com.game.scene.bag.BagService;
import com.game.scene.bag.BagTables;
import com.game.scene.currency.CurrencyService;
import com.game.scene.audit.GainAnomalyDetector;
import com.game.scene.metrics.SceneMetrics;
import com.game.scene.pet.PetFeature;
import com.game.scene.pet.PetService;
import com.game.scene.pet.PetTables;
import com.game.scene.player.BagType;
import com.game.scene.player.ItemGuids;
import com.game.scene.player.SceneTextGuard;
import com.game.scene.player.Wallet;
import com.game.scene.testing.Contracts;
import com.game.scene.testing.FakePlayerRepository;
import com.game.scene.testing.FakeSceneTables;
import com.game.scene.testing.ManualClock;
import com.game.scene.testing.RecordingAssetAudit;
import com.game.scene.testing.RecordingSink;
import com.game.scene.world.ClientRequestHandler;
import com.game.scene.world.PlayerData;
import com.game.scene.world.PlayerRepository.ProgressResult;
import com.game.scene.world.PlayerSnapshots;
import com.game.scene.world.Scene;
import com.game.scene.world.ScenePlayer;
import com.game.scene.world.SceneWorld;
import com.game.scene.world.Vec3;
import com.game.scene.world.WorldTestAccess;
import com.game.table.CommonErrorTip;
import com.game.table.ConfigTables;
import com.game.table.LoginErrorTip;
import com.game.table.PetErrorTip;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** 角色改名（428/429）与宝宝改名（189）接入内容安全回归。 */
class PlayerRenameAndPetGuardTest {

    private static final long LINK = 1;
    private static final int SESSION = 11;
    private static final long PLAYER = 1001;
    private static final long EPOCH = 5;

    private static ConfigTables config;

    private final RecordingSink sink = new RecordingSink();
    private final FakePlayerRepository repo = new FakePlayerRepository();
    private final ManualClock clock = new ManualClock();
    private final RecordingAssetAudit audit = new RecordingAssetAudit();
    private final AtomicLong guidSeq = new AtomicLong(1L << 60);
    private final AtomicReference<SceneTextGuard> guardRef = new AtomicReference<>();

    private BagService bags;
    private CurrencyService currency;
    private PetService petService;
    private PlayerRenameTables renameTables;
    private SceneTextGuard delegatingGuard;
    private PlayerRenameService renameService;
    private SceneWorld world;
    private Scene scene;
    private ClientRequestHandler handler;
    private ScenePlayer player;
    private long reqSeq;

    @BeforeAll
    static void loadConfig() {
        Path dir = Files.isDirectory(Path.of("../config-data/tables"))
                ? Path.of("../config-data/tables")
                : Path.of("config-data/tables");
        config = ConfigTables.load(dir);
    }

    @BeforeEach
    void setUp() {
        clock.advanceMillis(1_700_000_000_000L);
        repo.setRenameClock(clock::epochMillis);
        SceneMetrics metrics = new SceneMetrics(new SimpleMeterRegistry());
        ItemGuids guids = count -> {
            long[] out = new long[count];
            for (int i = 0; i < count; i++) out[i] = guidSeq.incrementAndGet();
            return out;
        };
        currency = new CurrencyService(audit, GainAnomalyDetector.off(), metrics, clock);
        bags = new BagService(BagTables.from(config), guids, audit, GainAnomalyDetector.off(), metrics);
        petService = new PetService(PetTables.from(config), currency, guids, clock, new SplittableRandom(7));
        renameTables = PlayerRenameTables.from(config);

        delegatingGuard = (textScene, pid, text) -> guardRef.get().check(textScene, pid, text);
        PetFeature petFeature = new PetFeature(petService, Contracts.REGISTRY, delegatingGuard, Runnable::run, Runnable::run);
        renameService = new PlayerRenameService(renameTables, bags, clock, Contracts.REGISTRY,
                delegatingGuard, Runnable::run, Runnable::run);

        world = new SceneWorld(new FakeSceneTables(), Contracts.IDS, sink, repo, new AtomicLong(5000)::incrementAndGet,
                clock, metrics, p -> {
            bags.initializeOnLoad(p);
            petService.initializeOnLoad(p);
        }, PlayerSnapshots.NONE);
        handler = new ClientRequestHandler(world, Contracts.REGISTRY, Contracts.IDS, RunMode.DEV, List.of(
                petFeature, new PlayerRenameFeature(renameService)));
        scene = world.createScene(1);
        enter(EPOCH, null, "旧名剑侠", 0L);
    }

    @Test
    void 角色改名_缺卡同名非法直接拒绝_内容安全拒绝与不可用不扣卡_通过后扣卡并推429进入冷却() throws Exception {
        int renameId = Contracts.REGISTRY.requireId(PlayerRenameFeature.SERVICE, "RenamePlayer");
        int notifyId = Contracts.REGISTRY.requireId(PlayerRenameFeature.SERVICE, "NotifyPlayerRenamed");
        PlayerRenameTables.Rule rule = renameTables.rule();

        // 1. 非法名字 -> 2032，同名 -> 2055，缺改名卡 -> 2052
        assertThat(sendRename(renameId, "x").getErrorMessage().getId())
                .isEqualTo(LoginErrorTip.login_error.kRoleNameInvalid_VALUE);
        assertThat(sendRename(renameId, "旧名剑侠").getErrorMessage().getId())
                .isEqualTo(LoginErrorTip.login_error.kRoleRenameSameName_VALUE);
        assertThat(sendRename(renameId, "青莲剑仙").getErrorMessage().getId())
                .isEqualTo(LoginErrorTip.login_error.kRoleRenameNoCard_VALUE);

        // 发放改名卡
        assertThat(bags.addItems(player, BagType.INVENTORY,
                Map.of(rule.renameItemId(), rule.renameItemCount()), Reason.GM_GRANT, 0, "").tip()).isZero();

        // 2. 内容安全 REJECT / MASKED -> 428 受理，429 推 2034；送检期间什么都没动
        guardRef.set((textScene, pid, text) -> {
            assertThat(textScene).isEqualTo(TextScene.TEXT_SCENE_ROLE_NAME);
            assertThat(cards()).as("送检期间不动改名卡").isEqualTo(rule.renameItemCount());
            assertThat(player.rename().hasOp()).isFalse();
            return CheckTextResponse.newBuilder().setVerdict(TextVerdict.TEXT_VERDICT_REJECT).build();
        });
        assertThat(sendRename(renameId, "违规名").getErrorMessage().getId()).isZero();
        PlayerRenamedNotify sensNotify = lastNotify(notifyId);
        assertThat(sensNotify.getErrorMessage().getId()).isEqualTo(LoginErrorTip.login_error.kRoleNameSensitive_VALUE);
        assertThat(player.bags().bag(BagType.INVENTORY).total(rule.renameItemId())).isEqualTo(rule.renameItemCount());

        // 3. 内容安全不可用（null）-> 429 推 2050，不扣卡
        guardRef.set((scene, pid, text) -> null);
        assertThat(sendRename(renameId, "青莲剑仙").getErrorMessage().getId()).isZero();
        assertThat(lastNotify(notifyId).getErrorMessage().getId())
                .isEqualTo(LoginErrorTip.login_error.kRoleNameCheckUnavailable_VALUE);
        assertThat(player.bags().bag(BagType.INVENTORY).total(rule.renameItemId())).isEqualTo(rule.renameItemCount());

        // 4. 内容安全通过但存储报重名 -> 429 推 2033，不扣卡
        guardRef.set((scene, pid, text) -> CheckTextResponse.newBuilder().setVerdict(TextVerdict.TEXT_VERDICT_PASS).build());
        repo.setNextRenameOutcome(new RenameOutcome(RenameStatus.NAME_TAKEN, "", 0, 0));
        assertThat(sendRename(renameId, "青莲剑仙").getErrorMessage().getId()).isZero();
        saveAndTick();
        assertThat(lastNotify(notifyId).getErrorMessage().getId()).isEqualTo(LoginErrorTip.login_error.kRoleNameTaken_VALUE);
        assertThat(cards()).isEqualTo(rule.renameItemCount());
        assertThat(player.rename().hasOp()).isFalse();
        assertThat(player.battleReservations().totalReserved(rule.renameItemId())).as("占用放开").isZero();

        // 5. 内容安全通过且存储成功 -> 扣卡、更新 player.name()、推 429 带新名与下次可改时间
        audit.items.clear();
        long t = clock.epochMillis();
        assertThat(sendRename(renameId, "青莲剑仙").getErrorMessage().getId()).isZero();
        saveAndTick();
        PlayerRenamedNotify okNotify = lastNotify(notifyId);
        assertThat(okNotify.getErrorMessage().getId()).isZero();
        assertThat(okNotify.getName()).isEqualTo("青莲剑仙");
        assertThat(okNotify.getNextRenameTime()).isEqualTo((t + rule.cooldownMs()) / 1_000L);
        assertThat(player.name()).isEqualTo("青莲剑仙");
        assertThat(cards()).isZero();
        assertThat(audit.items).as("扣卡流水：原因是改名，关联号是改名流水号").singleElement().satisfies(item -> {
            assertThat(item.reason()).isEqualTo(Reason.ROLE_RENAME);
            assertThat(item.correlationId()).isEqualTo(player.rename().getSeq()).isEqualTo(2L);
        });

        // 6. 再补卡，冷却期内再次改名立即被拒 2051
        assertThat(bags.addItems(player, BagType.INVENTORY,
                Map.of(rule.renameItemId(), rule.renameItemCount()), Reason.GM_GRANT, 0, "").tip()).isZero();
        assertThat(sendRename(renameId, "第三名字").getErrorMessage().getId())
                .isEqualTo(LoginErrorTip.login_error.kRoleRenameCooldown_VALUE);
    }

    @Test
    void 绑定改名卡改名失败_卡没离开过背包_仍是绑定卡_且可交易宠物禁扣绑定银两() throws Exception {
        PlayerRenameTables.Rule rule = renameTables.rule();
        int renameId = Contracts.REGISTRY.requireId("SceneClientPlayerCommon", "RenamePlayer");
        int notifyId = Contracts.REGISTRY.requireId("SceneClientPlayerCommon", "NotifyPlayerRenamed");
        // 发一张绑定改名卡（bound=true），送检被拒与库里报重名各一次，都不许把它变成可交易卡（totalTradable == 0）
        assertThat(bags.addItems(player, BagType.INVENTORY,
                Map.of(rule.renameItemId(), rule.renameItemCount()), true, Reason.GM_GRANT, 0, "").tip()).isZero();
        assertThat(player.bags().bag(BagType.INVENTORY).totalTradable(rule.renameItemId())).isZero();
        guardRef.set((scene, pid, text) -> CheckTextResponse.newBuilder().setVerdict(TextVerdict.TEXT_VERDICT_REJECT).build());
        assertThat(sendRename(renameId, "敏感绑定名").getErrorMessage().getId()).isZero();
        assertThat(lastNotify(notifyId).getErrorMessage().getId())
                .isEqualTo(LoginErrorTip.login_error.kRoleNameSensitive_VALUE);
        assertThat(player.bags().bag(BagType.INVENTORY).total(rule.renameItemId())).isEqualTo(rule.renameItemCount());
        assertThat(player.bags().bag(BagType.INVENTORY).totalTradable(rule.renameItemId()))
                .as("送检被拒后仍是绑定卡").isZero();
        passContentCheck();
        repo.setNextRenameOutcome(new RenameOutcome(RenameStatus.NAME_TAKEN, "", 0, 0));
        assertThat(sendRename(renameId, "重名绑定名").getErrorMessage().getId()).isZero();
        saveAndTick();
        assertThat(lastNotify(notifyId).getErrorMessage().getId())
                .isEqualTo(LoginErrorTip.login_error.kRoleNameTaken_VALUE);
        assertThat(cards()).isEqualTo(rule.renameItemCount());
        assertThat(player.bags().bag(BagType.INVENTORY).totalTradable(rule.renameItemId()))
                .as("库里报重名后仍是绑定卡").isZero();

        // 仅有绑定银两、无流通银两时，不可购买可交易商店宠物（防激励视频绑定银两洗白）
        assertThat(currency.add(player, Wallet.BOUND_GOLD, 10_000_000L, Reason.GM_GRANT).ok()).isTrue();
        var shop = petService.shop(player);
        assertThat(shop.getOffersList()).isNotEmpty();
        var offer = shop.getOffers(0);
        var buyWithBindOnly = petService.buy(player, offer.getPetTableId(), shop.getNextPurchaseSequence(), offer.getPriceGold());
        assertThat(buyWithBindOnly.tip()).as("可交易宠物直购不得扣绑定银两").isNotZero();
        assertThat(buyWithBindOnly.petId()).isZero();
        assertThat(player.wallet().balance(Wallet.BOUND_GOLD)).isEqualTo(10_000_000L);
    }

    @Test
    void 宝宝改名接入内容安全_敏感回26017不可用回1003均不扣金币_通过后扣金币改名() throws Exception {
        assertThat(currency.add(player, Wallet.GOLD, 1_000_000L, Reason.GM_GRANT).ok()).isTrue();
        long petId = petService.grant(player, 6).petId();
        assertThat(petId).isNotZero();
        long goldBefore = player.wallet().balance(Wallet.GOLD);
        int renamePetId = Contracts.REGISTRY.requireId("ScenePetClientPlayer", "RenamePet");

        // 1. REJECT -> 26017，不扣金币
        guardRef.set((scene, pid, text) -> {
            assertThat(scene).isEqualTo(TextScene.TEXT_SCENE_PET_NAME);
            return CheckTextResponse.newBuilder().setVerdict(TextVerdict.TEXT_VERDICT_REJECT).build();
        });
        RenamePetResponse sens = sendRenamePet(renamePetId, petId, "敏感宠名");
        assertThat(sens.getErrorMessage().getId()).isEqualTo(PetErrorTip.pet_error.kPetNameSensitive_VALUE);
        assertThat(player.wallet().balance(Wallet.GOLD)).isEqualTo(goldBefore);

        // 2. 不可用（抛异常）-> 1003，不扣金币
        guardRef.set((scene, pid, text) -> { throw new RuntimeException("down"); });
        RenamePetResponse down = sendRenamePet(renamePetId, petId, "小黑");
        assertThat(down.getErrorMessage().getId()).isEqualTo(CommonErrorTip.common_error.kServiceUnavailable_VALUE);
        assertThat(player.wallet().balance(Wallet.GOLD)).isEqualTo(goldBefore);

        // 3. PASS -> 成功并更新宠物名
        guardRef.set((scene, pid, text) -> CheckTextResponse.newBuilder().setVerdict(TextVerdict.TEXT_VERDICT_PASS).build());
        RenamePetResponse ok = sendRenamePet(renamePetId, petId, "小青龙");
        assertThat(ok.getErrorMessage().getId()).isZero();
        assertThat(player.pets().find(petId).name()).isEqualTo("小青龙");

        // 4. 在途去重：同玩家并发重发宝宝改名立刻回 1003，不把第二笔塞进审核池
        java.util.ArrayDeque<Runnable> queued = new java.util.ArrayDeque<>();
        PetFeature asyncPetFeature = new PetFeature(petService, Contracts.REGISTRY,
                (scene, pid, text) -> CheckTextResponse.newBuilder().setVerdict(TextVerdict.TEXT_VERDICT_PASS).build(),
                queued::add, Runnable::run);
        ClientRequestHandler asyncHandler = new ClientRequestHandler(world, Contracts.REGISTRY, Contracts.IDS,
                RunMode.DEV, List.of(asyncPetFeature));
        sink.clear();
        asyncHandler.onClientForward(LINK, ClientForward.newBuilder()
                .setSessionId(SESSION).setPlayerId(PLAYER).setMessageId(renamePetId).setRequestId(++reqSeq)
                .setBody(RenamePetRequest.newBuilder().setPetId(petId).setName("白泽一号").build().toByteString()).build());
        long secondReq = ++reqSeq;
        asyncHandler.onClientForward(LINK, ClientForward.newBuilder()
                .setSessionId(SESSION).setPlayerId(PLAYER).setMessageId(renamePetId).setRequestId(secondReq)
                .setBody(RenamePetRequest.newBuilder().setPetId(petId).setName("白泽二号").build().toByteString()).build());
        assertThat(queued).hasSize(1);
        MessageContent secondReply = sink.to(LINK, SESSION).stream()
                .filter(m -> m.getMessageId() == renamePetId && m.getId() == secondReq).findFirst().orElseThrow();
        assertThat(RenamePetResponse.parseFrom(secondReply.getSerializedMessage()).getErrorMessage().getId())
                .isEqualTo(CommonErrorTip.common_error.kServiceUnavailable_VALUE);
        queued.removeFirst().run();
        assertThat(player.pets().find(petId).name()).isEqualTo("白泽一号");
    }

    @Test
    void 生产模式未配内容安全门禁必须failClosed_未指定裁决按服务不可用处理() throws Exception {
        assertThat(com.game.scene.SceneNodeConfiguration.resolveTextGuard(null, RunMode.DEV)).isNull();
        SceneTextGuard prodGuard = com.game.scene.SceneNodeConfiguration.resolveTextGuard(null, RunMode.PROD);
        assertThat(prodGuard).isNotNull();

        int renameId = Contracts.REGISTRY.requireId("SceneClientPlayerCommon", "RenamePlayer");
        int notifyId = Contracts.REGISTRY.requireId("SceneClientPlayerCommon", "NotifyPlayerRenamed");
        int renamePetId = Contracts.REGISTRY.requireId("ScenePetClientPlayer", "RenamePet");
        PlayerRenameTables.Rule rule = renameTables.rule();
        assertThat(bags.addItems(player, BagType.INVENTORY,
                Map.of(rule.renameItemId(), rule.renameItemCount()), Reason.GM_GRANT, 0, "").tip()).isZero();
        assertThat(currency.add(player, Wallet.GOLD, 1_000_000L, Reason.GM_GRANT).ok()).isTrue();
        long petId = petService.grant(player, 6).petId();
        assertThat(petId).isNotZero();

        // 1. PROD 未配置 content-guard：角色改名与宝宝改名均 fail-closed 回不可用，不动卡
        guardRef.set(prodGuard);
        RenamePlayerResponse ack = sendRename(renameId, "生产改名");
        assertThat(ack.getErrorMessage().getId()).isZero();
        assertThat(lastNotify(notifyId).getErrorMessage().getId())
                .isEqualTo(LoginErrorTip.login_error.kRoleNameCheckUnavailable_VALUE);
        assertThat(player.bags().bag(BagType.INVENTORY).total(rule.renameItemId())).isEqualTo(rule.renameItemCount());

        RenamePetResponse petFail = sendRenamePet(renamePetId, petId, "生产宠名");
        assertThat(petFail.getErrorMessage().getId())
                .isEqualTo(CommonErrorTip.common_error.kServiceUnavailable_VALUE);

        // 2. TEXT_VERDICT_UNSPECIFIED 按审核服务不可用处理（不误报敏感词）
        guardRef.set((scene, pid, text) -> CheckTextResponse.newBuilder()
                .setVerdict(TextVerdict.TEXT_VERDICT_UNSPECIFIED).build());
        sendRename(renameId, "未知裁决名");
        assertThat(lastNotify(notifyId).getErrorMessage().getId())
                .isEqualTo(LoginErrorTip.login_error.kRoleNameCheckUnavailable_VALUE);
        assertThat(player.bags().bag(BagType.INVENTORY).total(rule.renameItemId())).isEqualTo(rule.renameItemCount());

        RenamePetResponse petUnspecified = sendRenamePet(renamePetId, petId, "未知裁决宠");
        assertThat(petUnspecified.getErrorMessage().getId())
                .isEqualTo(CommonErrorTip.common_error.kServiceUnavailable_VALUE);
    }

    @Test
    void 在途改名_落库之前绝不发改名_期间重发回进行中_改名卡被占住别的入口拿不走() throws Exception {
        PlayerRenameTables.Rule rule = renameTables.rule();
        giveCard();
        passContentCheck();
        assertThat(sendRename(renameId(), "青莲剑仙").getErrorMessage().getId()).isZero();

        // 记录没落库（没存过、存盘失败）就不发：先改名后落库的话，中间崩一次就是名字改了、卡没扣
        renameService.tick(world);
        assertThat(repo.row(PLAYER).name()).isEqualTo("旧名剑侠");
        repo.takeProgress().complete(ProgressResult.FAILED);
        renameService.tick(world);
        assertThat(repo.row(PLAYER).name()).isEqualTo("旧名剑侠");

        // 卡还在包里，但看得见被占住，也拿不走；重发同一个或另一个名字都回进行中，不占第二张
        assertThat(cards()).isEqualTo(rule.renameItemCount());
        assertThat(player.battleReservations().heldItemsClamped(player.bags().bag(BagType.INVENTORY)))
                .containsExactly(BagHeldItemInfo.newBuilder().setConfigId(rule.renameItemId()).setCount(rule.renameItemCount()).build());
        assertThat(bags.prepareSelfConsume(player, Map.of(rule.renameItemId(), rule.renameItemCount())).tip()).isNotZero();
        assertThat(bags.prepareDebit(player, Map.of(rule.renameItemId(), rule.renameItemCount()), List.of()).tip())
                .isEqualTo(BagService.HELD_FOR_BATTLE);
        for (String again : List.of("青莲剑仙", "第三名字")) {
            assertThat(sendRename(renameId(), again).getErrorMessage().getId())
                    .isEqualTo(LoginErrorTip.login_error.kRoleRenameInProgress_VALUE);
        }
        assertThat(player.rename().getSeq()).isEqualTo(1L);

        saveAndTick();
        assertThat(repo.row(PLAYER).name()).isEqualTo("青莲剑仙");
        assertThat(player.name()).isEqualTo("青莲剑仙");
        assertThat(cards()).isZero();
        assertThat(player.battleReservations().heldItemsClamped(player.bags().bag(BagType.INVENTORY))).isEmpty();
    }

    @Test
    void 送检途中下线_结论回来不再处理_再上线改名卡还在也没有在途改名() throws Exception {
        ArrayDeque<Runnable> checks = new ArrayDeque<>();
        renameService = new PlayerRenameService(renameTables, bags, clock, Contracts.REGISTRY, delegatingGuard,
                checks::add, Runnable::run);
        handler = new ClientRequestHandler(world, Contracts.REGISTRY, Contracts.IDS, RunMode.DEV,
                List.of(new PlayerRenameFeature(renameService)));
        giveCard();
        passContentCheck();
        assertThat(sendRename(renameId(), "青莲剑仙").getErrorMessage().getId()).isZero();
        assertThat(sendRename(renameId(), "第三名字").getErrorMessage().getId())
                .as("上一次还在送检").isEqualTo(LoginErrorTip.login_error.kRoleRenameInProgress_VALUE);
        assertThat(checks).hasSize(1);

        relogin();
        checks.removeFirst().run();
        saveAndTick();
        assertThat(player.name()).isEqualTo("旧名剑侠");
        assertThat(player.rename().hasOp()).as("人走了就当没提过").isFalse();
        assertThat(cards()).isEqualTo(renameTables.rule().renameItemCount());
        assertThat(sink.to(LINK, SESSION)).noneMatch(m -> m.getMessageId() == notifyId());
    }

    @Test
    void 在途改名已落库后下线_再上线接着改成_卡只扣一次() throws Exception {
        giveCard();
        passContentCheck();
        assertThat(sendRename(renameId(), "青莲剑仙").getErrorMessage().getId()).isZero();
        relogin();
        assertThat(player.name()).isEqualTo("旧名剑侠");
        assertThat(cards()).isEqualTo(renameTables.rule().renameItemCount());

        renameService.tick(world);
        assertThat(player.name()).isEqualTo("青莲剑仙");
        assertThat(cards()).isZero();
        assertThat(lastNotify(notifyId()).getName()).isEqualTo("青莲剑仙");

        // 收尾也落了库：再上线不会改第二次
        giveCard();
        relogin();
        renameService.tick(world);
        assertThat(cards()).isEqualTo(renameTables.rule().renameItemCount());
        assertThat(sink.to(LINK, SESSION)).noneMatch(m -> m.getMessageId() == notifyId());
    }

    @Test
    void 库里已改名但没来得及扣卡就断了_再上线认出上一次已提交_扣一次卡并保留原改名时刻() throws Exception {
        PlayerRenameTables.Rule rule = renameTables.rule();
        giveCard();
        passContentCheck();
        assertThat(sendRename(renameId(), "青莲剑仙").getErrorMessage().getId()).isZero();
        PlayerState withPendingRename = WorldTestAccess.persistentState(player);
        assertThat(withPendingRename.getRename().getOp().getName()).isEqualTo("青莲剑仙");
        leave();

        // 名字已经在库里提交，存档还停在「在途、卡没扣」
        long renamedMs = clock.epochMillis() - 60_000L;
        enter(EPOCH + 1, withPendingRename, "青莲剑仙", renamedMs);
        assertThat(cards()).isEqualTo(rule.renameItemCount());
        renameService.tick(world);
        PlayerRenamedNotify notify = lastNotify(notifyId());
        assertThat(notify.getErrorMessage().getId()).isZero();
        assertThat(notify.getNextRenameTime()).isEqualTo((renamedMs + rule.cooldownMs()) / 1_000L);
        assertThat(player.renamedMs()).isEqualTo(renamedMs);
        assertThat(cards()).isZero();
        assertThat(player.rename().hasOp()).isFalse();
    }

    @Test
    void 改名没有结局_记录与占用留着_到点用同一条重发() throws Exception {
        PlayerRenameTables.Rule rule = renameTables.rule();
        giveCard();
        passContentCheck();
        assertThat(sendRename(renameId(), "青莲剑仙").getErrorMessage().getId()).isZero();
        repo.setNextRenameOutcome(new RenameOutcome(RenameStatus.TIMED_OUT, "", 0, 0));
        saveAndTick();
        assertThat(player.rename().getOp().getName()).isEqualTo("青莲剑仙");
        assertThat(player.battleReservations().totalReserved(rule.renameItemId())).isEqualTo(rule.renameItemCount());

        renameService.tick(world);
        assertThat(repo.row(PLAYER).name()).as("没到重发时刻").isEqualTo("旧名剑侠");
        clock.advanceMillis(1_000L);
        renameService.tick(world);
        assertThat(player.name()).isEqualTo("青莲剑仙");
        assertThat(cards()).isZero();
        assertThat(player.rename().getSeq()).as("同一条，不是新的一次").isEqualTo(1L);
    }

    @Test
    void 名字已改而卡扣不掉_这次改名不了结_卡回来后补扣() throws Exception {
        PlayerRenameTables.Rule rule = renameTables.rule();
        giveCard();
        passContentCheck();
        assertThat(sendRename(renameId(), "青莲剑仙").getErrorMessage().getId()).isZero();
        player.bags().bag(BagType.INVENTORY).drainPlainExact(rule.renameItemId(), rule.renameItemCount());
        saveAndTick();
        assertThat(player.rename().hasOp()).as("占用挡着正常入口，走到这里就留着等人看，不当作白改一次").isTrue();
        assertThat(sink.to(LINK, SESSION)).noneMatch(m -> m.getMessageId() == notifyId());

        giveCard();
        clock.advanceMillis(1_000L);
        renameService.tick(world);
        assertThat(player.rename().hasOp()).isFalse();
        assertThat(player.name()).isEqualTo("青莲剑仙");
        assertThat(cards()).isZero();
    }

    @Test
    void 角色带着在途改名过户_新号主进场即作废_名字与改名卡都不动() throws Exception {
        PlayerRenameTables.Rule rule = renameTables.rule();
        giveCard();
        PlayerState state = WorldTestAccess.persistentState(player).toBuilder().setRename(PlayerRenameState.newBuilder().setSeq(3)
                .setOp(PlayerRenameOpState.newBuilder().setName("原主定的名").setCardItemId(rule.renameItemId())
                        .setCardCount(rule.renameItemCount()).setOwnerRevision(7))).build();
        leave();
        enter(EPOCH + 1, state, "旧名剑侠", 0L);
        WorldTestAccess.bindOwnerRevision(player, 8);

        renameService.tick(world);
        assertThat(player.name()).isEqualTo("旧名剑侠");
        assertThat(repo.row(PLAYER).name()).isEqualTo("旧名剑侠");
        assertThat(player.rename()).isEqualTo(PlayerRenameState.newBuilder().setSeq(3).build());
        assertThat(cards()).isEqualTo(rule.renameItemCount());
        assertThat(player.battleReservations().totalReserved(rule.renameItemId())).isZero();
    }

    private static int renameId() {
        return Contracts.REGISTRY.requireId(PlayerRenameFeature.SERVICE, "RenamePlayer");
    }

    private static int notifyId() {
        return Contracts.REGISTRY.requireId(PlayerRenameFeature.SERVICE, "NotifyPlayerRenamed");
    }

    private void passContentCheck() {
        guardRef.set((textScene, pid, text) -> CheckTextResponse.newBuilder().setVerdict(TextVerdict.TEXT_VERDICT_PASS).build());
    }

    private void giveCard() {
        PlayerRenameTables.Rule rule = renameTables.rule();
        assertThat(bags.addItems(player, BagType.INVENTORY,
                Map.of(rule.renameItemId(), rule.renameItemCount()), Reason.GM_GRANT, 0, "").tip()).isZero();
    }

    private long cards() {
        return player.bags().bag(BagType.INVENTORY).total(renameTables.rule().renameItemId());
    }

    /** 让挂起的存盘落库，再走一次每秒驱动（线上由 {@code SceneNode} 的场景维护任务调）。 */
    private void saveAndTick() {
        while (repo.pendingProgress() > 0) {
            repo.takeProgress().complete(ProgressResult.SAVED);
        }
        renameService.tick(world);
    }

    private void enter(long ownerEpoch, PlayerState state, String name, long renamedMs) {
        repo.put(new PlayerData(PLAYER, ownerEpoch, 1, 1, "", 30, 0, Vec3.ORIGIN, state, name, renamedMs));
        world.onPlayerEnter(LINK, PlayerEnter.newBuilder()
                .setSessionId(SESSION).setPlayerId(PLAYER).setSceneId(scene.sceneId()).setOwnerEpoch(ownerEpoch).build());
        repo.completeAll();
        player = world.playerById(PLAYER);
        assertThat(player).isNotNull();
        sink.clear();
    }

    private void leave() {
        world.onPlayerLeave(LINK, PlayerLeave.newBuilder()
                .setSessionId(SESSION).setPlayerId(PLAYER).setVoluntary(true).build());
        assertThat(world.playerById(PLAYER)).isNull();
    }

    /** 主动离开再进场：存档用离场时的最终快照，名字与改名时刻用库里那一行的。 */
    private void relogin() {
        long nextEpoch = player.ownerEpoch() + 1;
        leave();
        PlayerData row = repo.row(PLAYER);
        enter(nextEpoch, repo.saves().getLast().state(), row.name(), row.renamedMs());
    }

    private RenamePlayerResponse sendRename(int msgId, String name) throws Exception {
        sink.clear();
        handler.onClientForward(LINK, ClientForward.newBuilder()
                .setSessionId(SESSION).setPlayerId(PLAYER).setMessageId(msgId).setRequestId(++reqSeq)
                .setBody(RenamePlayerRequest.newBuilder().setName(name).build().toByteString()).build());
        MessageContent reply = sink.to(LINK, SESSION).stream()
                .filter(m -> m.getMessageId() == msgId).findFirst().orElseThrow();
        return RenamePlayerResponse.parseFrom(reply.getSerializedMessage());
    }

    private PlayerRenamedNotify lastNotify(int notifyId) throws Exception {
        MessageContent push = sink.to(LINK, SESSION).stream()
                .filter(m -> m.getMessageId() == notifyId).reduce((a, b) -> b).orElseThrow();
        return PlayerRenamedNotify.parseFrom(push.getSerializedMessage());
    }

    private RenamePetResponse sendRenamePet(int msgId, long petId, String name) throws Exception {
        sink.clear();
        handler.onClientForward(LINK, ClientForward.newBuilder()
                .setSessionId(SESSION).setPlayerId(PLAYER).setMessageId(msgId).setRequestId(++reqSeq)
                .setBody(RenamePetRequest.newBuilder().setPetId(petId).setName(name).build().toByteString()).build());
        MessageContent reply = sink.to(LINK, SESSION).stream()
                .filter(m -> m.getMessageId() == msgId).findFirst().orElseThrow();
        return RenamePetResponse.parseFrom(reply.getSerializedMessage());
    }
}
