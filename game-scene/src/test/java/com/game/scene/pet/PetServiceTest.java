package com.game.scene.pet;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.player.store.state.PetEntry;
import com.game.player.store.state.PetState;
import com.game.player.store.state.PlayerState;
import com.game.proto.PetDimensionInfo;
import com.game.proto.PetInfo;
import com.game.proto.PetListInfo;
import com.game.proto.SavePetSquadPresetRequest;
import com.game.scene.audit.AssetAudit.Reason;
import com.game.scene.currency.CurrencyService;
import com.game.scene.player.PlayerPets;
import com.game.scene.player.PlayerPets.Pet;
import com.game.scene.player.Wallet;
import com.game.scene.testing.ManualClock;
import com.game.scene.testing.RecordingAssetAudit;
import com.game.scene.world.ScenePlayer;
import com.game.scene.world.WorldTestAccess;
import com.game.table.ConfigTables;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.random.RandomGenerator;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * 宝宝服务（基线 PetSystem），配表用正式表（宝宝池 4：维度 401 体质 / 402 灵力 / 403 力量 / 404 敏捷，每级 5 点，
 * 30 级起洗点 300 金币；改名 200 金币；可携带 22 只）。资质随机数固定取区间下限：绛铃（种类 6）= 8000 / 10000 / 7000 / 11000。
 */
class PetServiceTest {

    private static final long PLAYER = 1001;
    private static PetTables tables;

    private final RecordingAssetAudit audit = new RecordingAssetAudit();
    private final ManualClock clock = new ManualClock();
    private final AtomicLong guidSeq = new AtomicLong(1L << 60);
    /** 还能发的号数（铸不出返回 null）。 */
    private long guidBudget = Long.MAX_VALUE;
    private PetService service;
    private ScenePlayer player;

    /** 闭区间随机恒取下限。 */
    private static final RandomGenerator LOWEST = new RandomGenerator() {
        @Override
        public long nextLong() {
            return 0;
        }

        @Override
        public long nextLong(long origin, long bound) {
            return origin;
        }
    };

    @BeforeAll
    static void loadTables() {
        Path dir = Files.isDirectory(Path.of("../config-data/tables"))
                ? Path.of("../config-data/tables")
                : Path.of("config-data/tables");
        tables = PetTables.from(ConfigTables.load(dir));
    }

    @BeforeEach
    void setUp() {
        service = new PetService(tables, new CurrencyService(audit), count -> {
            if (count > guidBudget) {
                return null;
            }
            guidBudget -= count;
            long[] out = new long[count];
            for (int i = 0; i < count; i++) {
                out[i] = guidSeq.incrementAndGet();
            }
            return out;
        }, clock, LOWEST);
        player = WorldTestAccess.player(PLAYER);
        service.initializeOnLoad(player);
    }

    private long grant(int petTableId) {
        PetService.Grant grant = service.grant(player, petTableId);
        assertThat(grant.tip()).isZero();
        return grant.petId();
    }

    private PetInfo info(long petId) {
        return service.buildList(player).getPetsList().stream().filter(p -> p.getPetId() == petId).findFirst()
                .orElseThrow();
    }

    private void setLevel(int level) {
        player.setLevel(level);
        service.onOwnerLevelChanged(player);
    }

    // ------------------------------------------------------------------ 发放与列表

    /**
     * 跨节点换图冻结中（交出事务在途，scene-handoff-spec §0.5）：写操作都回 1005（基线 CheckWritable），零写入、不扣金币；
     * 自动加点只算不落、不过写前置（同基线），照常回建议；选目标中不冻结。
     */
    @Test
    void 冻结中写操作都回1005_零写入零流水_自动加点照常_选目标中不冻结() {
        long petId = grant(PetService.STARTER_PET_TABLE_ID);
        player.wallet().add(Wallet.GOLD, 10_000);
        assertThat(service.allocate(player, petId, Map.of(403, 2L))).isZero();
        audit.currencies.clear();
        PlayerState before = WorldTestAccess.persistentState(player);
        WorldTestAccess.startFreezing(player);

        assertThat(service.summon(player, petId)).isEqualTo(1005);
        assertThat(service.recall(player)).isEqualTo(1005);
        assertThat(service.allocate(player, petId, Map.of(403, 3L))).isEqualTo(1005);
        assertThat(service.reset(player, petId)).isEqualTo(1005);
        assertThat(service.rename(player, petId, "小白")).isEqualTo(1005);
        assertThat(service.grant(player, PetService.STARTER_PET_TABLE_ID).tip()).isEqualTo(1005);
        assertThat(service.autoAllocate(player, petId).tip()).as("只算不落，不过写前置").isZero();
        assertThat(WorldTestAccess.persistentState(player)).isEqualTo(before);
        assertThat(audit.currencies).isEmpty();

        WorldTestAccess.clearSwitch(player);
        WorldTestAccess.startResolving(player);
        assertThat(service.summon(player, petId)).isZero();
        assertThat(service.rename(player, petId, "小白")).isZero();
        assertThat(audit.currencies).as("改名扣 200 金币").hasSize(1);
    }

    @Test
    void 新号列表为空_带可携带上限与改名金币() {
        PetListInfo list = service.buildList(player);
        assertThat(list.getPetsList()).isEmpty();
        assertThat(list.getActivePetId()).isZero();
        assertThat(list.getMaxPets()).isEqualTo(22);
        assertThat(list.getRenameCostGold()).isEqualTo(200);
    }

    @Test
    void GM发放_铸号掷资质按主人等级定级_满血满蓝出生_列表全量() {
        long petId = grant(PetService.STARTER_PET_TABLE_ID);

        PetInfo pet = info(petId);
        assertThat(pet.getPetTableId()).isEqualTo(PetService.STARTER_PET_TABLE_ID);
        assertThat(pet.getName()).as("没起过名：客户端按种类号显示本地化的种类名").isEmpty();
        assertThat(pet.getLevel()).isEqualTo(1);
        assertThat(pet.getIsActive()).isFalse();
        assertThat(pet.getPoolId()).isEqualTo(4);
        assertThat(pet.getTotalPoints()).isEqualTo(5);
        assertThat(pet.getRemainingPoints()).isEqualTo(5);
        assertThat(pet.getResetCostGold()).as("30 级以下免费").isZero();
        assertThat(pet.getGrowth()).isEqualTo(9000);
        assertThat(pet.getDimensionsList()).extracting(PetDimensionInfo::getDimensionId).containsExactly(401, 402, 403, 404);
        assertThat(pet.getDimensionsList()).extracting(PetDimensionInfo::getAptitude).containsExactly(8000, 10000, 7000, 11000);
        assertThat(pet.getDimensionsList()).extracting(PetDimensionInfo::getValue).containsOnly(1L);
        assertThat(pet.getDerived().getMaxHealth()).as("400 + 42 × 0.8").isEqualTo(433);
        assertThat(pet.getDerived().getMaxMana()).as("800 + 30 × 1.0").isEqualTo(830);
        assertThat(pet.getDerived().getPhysicalAttack()).as("40 × 0.7").isEqualTo(28);
        assertThat(pet.getDerived().getMagicAttack()).isEqualTo(33);
        assertThat(pet.getDerived().getSpeed()).as("144 + 30 × 1.1").isEqualTo(177);
        assertThat(pet.getDerived().getDefense()).as("45 × 0.8").isEqualTo(36);
        assertThat(pet.getDerived().getHealth()).isEqualTo(433);
        assertThat(pet.getDerived().getMana()).isEqualTo(830);
        assertThat(player.pets().find(petId).createdAt()).isEqualTo(ManualClock.EPOCH_MILLIS_START / 1000);
    }

    @Test
    void 发放拒绝码_种类缺失26001_槽位满26002_号源不可用26016且不留半只() {
        assertThat(service.grant(player, 99).tip()).isEqualTo(26001);
        for (int i = 0; i < 22; i++) {
            grant(PetService.STARTER_PET_TABLE_ID);
        }
        assertThat(service.grant(player, PetService.STARTER_PET_TABLE_ID).tip()).isEqualTo(26002);

        player = WorldTestAccess.player(PLAYER + 1);
        guidBudget = 0;
        assertThat(service.grant(player, PetService.STARTER_PET_TABLE_ID).tip()).isEqualTo(26016);
        assertThat(player.pets().size()).isZero();
    }

    // ------------------------------------------------------------------ 出战

    static IntStream publishedPetKinds() {
        return IntStream.of(6, 8, 10, 12, 16, 17, 18, 20);
    }

    @ParameterizedTest(name = "正式宠物种类 {0} 发放、出战、战斗快照与重登")
    @MethodSource("publishedPetKinds")
    void 全部正式种类身份技能贯穿发放出战快照和存档(int petTableId) {
        setLevel(30);
        long petId = grant(petTableId);
        assertThat(service.summon(player, petId)).isZero();
        PetInfo pet = info(petId);
        assertThat(pet.getPetTableId()).isEqualTo(petTableId);
        assertThat(pet.getModelId()).isEqualTo(1000 + petTableId);
        assertThat(pet.getIsActive()).isTrue();
        assertThat(pet.getName()).isEmpty();
        assertThat(service.buildBattleSnapshot(player)).singleElement().satisfies(snapshot -> {
            assertThat(snapshot.getPetId()).isEqualTo(petId);
            assertThat(snapshot.getOwnerPlayerId()).isEqualTo(PLAYER);
            assertThat(snapshot.getPetTableId()).isEqualTo(petTableId);
            assertThat(snapshot.getPetName()).isEqualTo(pet.getName());
            assertThat(snapshot.getSkillTableIdsList())
                    .isEqualTo(tables.pet(petTableId).getSkillList().stream()
                            .filter(id -> tables.skills.row(id).getAbilityKind() == 1).toList());
            assertThat(snapshot.getSkillRanksMap().keySet()).containsExactlyInAnyOrderElementsOf(tables.pet(petTableId).getSkillList());
            assertThat(snapshot.getBaseAttributes().getHealth()).isEqualTo(pet.getDerived().getMaxHealth());
            assertThat(snapshot.getBaseAttributes().getMana()).isEqualTo(pet.getDerived().getMaxMana());
        });
        ScenePlayer reloaded = WorldTestAccess.player(PLAYER, player.level(), WorldTestAccess.persistentState(player));
        service.initializeOnLoad(reloaded);
        assertThat(service.buildList(reloaded)).isEqualTo(service.buildList(player));
        assertThat(service.buildBattleSnapshot(reloaded)).isEqualTo(service.buildBattleSnapshot(player));
    }

    @Test
    void 出战与收回_同时只能一只_重复召唤26004_主人等级不够26003_没有出战再收回26005() {
        long fox = grant(PetService.STARTER_PET_TABLE_ID);
        long highLevelPet = grant(16);
        assertThat(service.summon(player, 12345)).isEqualTo(26000);
        assertThat(service.summon(player, highLevelPet)).as("月弦师要主人 10 级").isEqualTo(26003);
        assertThat(service.summon(player, fox)).isZero();
        assertThat(service.summon(player, fox)).isEqualTo(26004);
        setLevel(10);
        assertThat(service.summon(player, highLevelPet)).as("换一只出战").isZero();
        assertThat(service.buildList(player).getActivePetId()).isEqualTo(highLevelPet);
        assertThat(service.recall(player)).isZero();
        assertThat(service.recall(player)).isEqualTo(26005);
    }

    // ------------------------------------------------------------------ 加点 / 洗点 / 自动加点

    @Test
    void 自动加点只算不落_按方案权重分_余数按优先序补() {
        long petId = grant(PetService.STARTER_PET_TABLE_ID);

        PetService.Suggestion suggestion = service.autoAllocate(player, petId);

        assertThat(suggestion.tip()).isZero();
        assertThat(suggestion.suggested()).as("绛铃的方案是 5 号宝宝法系：灵力为主").containsExactly(Map.entry(401, 2L),
                Map.entry(402, 3L), Map.entry(403, 0L), Map.entry(404, 0L));
        assertThat(info(petId).getRemainingPoints()).as("只算不落").isEqualTo(5);
        assertThat(service.autoAllocate(player, 777).tip()).isEqualTo(26000);

        setLevel(30);
        assertThat(service.autoAllocate(player, petId).suggested()).containsExactly(Map.entry(401, 50L),
                Map.entry(402, 75L), Map.entry(403, 0L), Map.entry(404, 25L));
    }

    /** 种类没指定方案、或指定的不是宝宝池的行（1 号是人物方案）：都用 4 号通用方案（力量为主）。 */
    @Test
    void 种类没指定加点方案或指错池_用通用方案() {
        long petId = grant(PetService.STARTER_PET_TABLE_ID);
        for (int planId : List.of(0, 1)) {
            var species = tables.pet(PetService.STARTER_PET_TABLE_ID).toBuilder().setAutoPlanId(planId).build();
            var generic = new PetService(new PetTables(Map.of(PetService.STARTER_PET_TABLE_ID, species), null, tables.pool(),
                    tables.dimensions(), tables.autoPlan()), new CurrencyService(audit), count -> null, clock, LOWEST);
            assertThat(generic.autoAllocate(player, petId).suggested()).containsExactly(Map.entry(401, 2L),
                    Map.entry(402, 0L), Map.entry(403, 3L), Map.entry(404, 0L));
        }
    }

    @Test
    void 加点按建议提交_剩余归零二级属性变大_幂等26015_减点26010_超剩余26009_维度不在池26012() {
        long petId = grant(PetService.STARTER_PET_TABLE_ID);
        long healthBefore = info(petId).getDerived().getMaxHealth();

        assertThat(service.allocate(player, petId, Map.of(401, 2L, 403, 3L))).isZero();

        PetInfo pet = info(petId);
        assertThat(pet.getRemainingPoints()).isZero();
        assertThat(pet.getDerived().getMaxHealth()).isGreaterThan(healthBefore);
        assertThat(pet.getDerived().getHealth()).as("满血按比例保持满").isEqualTo(pet.getDerived().getMaxHealth());
        assertThat(service.allocate(player, petId, Map.of(401, 2L, 403, 3L))).isEqualTo(26015);
        assertThat(service.allocate(player, petId, Map.of(401, 1L))).isEqualTo(26010);
        setLevel(2);
        assertThat(service.allocate(player, petId, Map.of(404, 6L))).isEqualTo(26009);
        assertThat(service.allocate(player, petId, Map.of(999, 1L))).isEqualTo(26012);
        assertThat(service.allocate(player, 777, Map.of(401, 3L))).isEqualTo(26000);
    }

    @Test
    void 洗点_没分配过26015_30级以下免费_30级起扣300金币_余额不足26013不动() {
        long petId = grant(PetService.STARTER_PET_TABLE_ID);
        assertThat(service.reset(player, petId)).isEqualTo(26015);
        assertThat(service.allocate(player, petId, Map.of(403, 5L))).isZero();
        assertThat(service.reset(player, petId)).isZero();
        assertThat(info(petId).getRemainingPoints()).isEqualTo(5);
        assertThat(audit.currencies).isEmpty();

        setLevel(30);
        assertThat(service.allocate(player, petId, Map.of(403, 150L))).isZero();
        assertThat(service.reset(player, petId)).isEqualTo(26013);
        assertThat(info(petId).getRemainingPoints()).isZero();

        player.wallet().add(Wallet.GOLD, 1000);
        assertThat(service.reset(player, petId)).isZero();
        assertThat(info(petId).getRemainingPoints()).isEqualTo(150);
        assertThat(player.wallet().balance(Wallet.GOLD)).isEqualTo(700);
        assertThat(audit.currencies).extracting(RecordingAssetAudit.Currency::reason).containsExactly(Reason.PET_RESET);
    }

    @Test
    void 加点洗点按比例保持当前气血_往返不能回血() {
        long petId = grant(PetService.STARTER_PET_TABLE_ID);
        setLevel(30);
        assertThat(service.allocate(player, petId, Map.of(401, 150L))).isZero();
        Pet pet = player.pets().find(petId);
        long max = info(petId).getDerived().getMaxHealth();
        pet.setHealth(max / 2);
        player.wallet().add(Wallet.GOLD, 1000);

        assertThat(service.reset(player, petId)).isZero();
        long afterReset = pet.health();
        assertThat(afterReset).isLessThan(max / 2);
        assertThat(service.allocate(player, petId, Map.of(401, 150L))).isZero();
        assertThat(pet.health()).isLessThanOrEqualTo(max / 2);
    }

    // ------------------------------------------------------------------ 改名

    @Test
    void 改名_名字非法26007先于找宝宝_同名不收钱26015_扣200金币() {
        long petId = grant(PetService.STARTER_PET_TABLE_ID);
        assertThat(service.rename(player, 777, "   ")).isEqualTo(26007);
        assertThat(service.rename(player, petId, "一二三四五六七八九")).as("超 8 个码点").isEqualTo(26007);
        assertThat(service.rename(player, 777, "小白")).isEqualTo(26000);
        assertThat(service.rename(player, petId, "小白")).isEqualTo(26013);
        assertThat(service.rename(player, petId, "绛铃")).as("没起过名时起成种类名也是改名，照样要金币").isEqualTo(26013);
        player.wallet().add(Wallet.GOLD, 200);
        assertThat(service.rename(player, petId, "小白")).isZero();
        assertThat(info(petId).getName()).isEqualTo("小白");
        assertThat(player.wallet().balance(Wallet.GOLD)).isZero();
        assertThat(audit.currencies).extracting(RecordingAssetAudit.Currency::reason).containsExactly(Reason.PET_RENAME);
        assertThat(service.rename(player, petId, "小白")).isEqualTo(26015);
    }

    // ------------------------------------------------------------------ 主人等级 / 加载

    @Test
    void 交易高等级宝宝换低级主人后加载保留成长且禁止越级召唤() {
        var pet=PetEntry.newBuilder().setPetId(991).setPetTableId(PetService.STARTER_PET_TABLE_ID).setLevel(30).setHealth(100).setMana(30)
                .putAllocated(403,150).build();
        player=WorldTestAccess.player(PLAYER,10,PlayerState.newBuilder().setPets(PetState.newBuilder().addPets(pet)).build());
        service.initializeOnLoad(player);
        assertThat(player.pets().find(991).level()).isEqualTo(30);
        assertThat(player.pets().find(991).allocated(403)).isEqualTo(150);
        assertThat(service.summon(player,991)).isEqualTo(PetService.OWNER_LEVEL_NOT_ENOUGH);
        setLevel(30);
        assertThat(service.summon(player,991)).isZero();
        setLevel(10);
        assertThat(player.pets().find(991).level()).isEqualTo(30);
        assertThat(player.pets().activePetId()).isZero();
    }

    @Test
    void 主人升级宝宝跟着升_主人降级不削减宝宝等级和当前值() {
        long petId = grant(PetService.STARTER_PET_TABLE_ID);
        Pet pet = player.pets().find(petId);
        long max1 = info(petId).getDerived().getMaxHealth();
        pet.setHealth(max1 - 100);

        setLevel(30);

        PetInfo at30 = info(petId);
        assertThat(at30.getLevel()).isEqualTo(30);
        assertThat(at30.getTotalPoints()).isEqualTo(150);
        assertThat(at30.getDerived().getHealth()).as("补上限增量").isEqualTo(at30.getDerived().getMaxHealth() - 100);

        setLevel(1);
        assertThat(info(petId).getLevel()).isEqualTo(30);
        assertThat(info(petId).getDerived().getHealth()).isEqualTo(at30.getDerived().getHealth());
    }

    @Test
    void 主人降级后宝宝已分配点仍属于原等级实例() {
        long petId = grant(PetService.STARTER_PET_TABLE_ID);
        setLevel(30);
        assertThat(service.allocate(player, petId, Map.of(403, 150L))).isZero();
        setLevel(10);
        assertThat(info(petId).getLevel()).isEqualTo(30);
        assertThat(info(petId).getRemainingPoints()).isZero();
        assertThat(player.pets().find(petId).allocated(403)).isEqualTo(150);
    }

    /** 进场一只指定存档的绛铃（号 5，出战中），返回服务加载后的实例。 */
    private Pet load(int ownerLevel, int petLevel, Map<Integer, Integer> allocated) {
        player = WorldTestAccess.player(PLAYER, ownerLevel, PlayerState.newBuilder().setPets(PetState.newBuilder()
                .addPets(PetEntry.newBuilder().setPetId(5).setPetTableId(PetService.STARTER_PET_TABLE_ID).setLevel(petLevel)
                        .setHealth(300).setMana(200).putAllAllocated(allocated)
                        .putAptitude(401, 8000).putAptitude(402, 10000).putAptitude(403, 7000).putAptitude(404, 11000))
                .setActivePetId(5)).build());
        service.initializeOnLoad(player);
        return player.pets().find(5);
    }

    private PetDimensionInfo strength() {
        return info(5).getDimensionsList().stream().filter(d -> d.getDimensionId() == 403).findFirst().orElseThrow();
    }

    @Test
    void 超额的加点留着但不生效_点数够了原样恢复() {
        load(30, 30, Map.of());
        PetInfo clean = info(5);
        long naturalStrength = strength().getValue();

        Pet pet = load(30, 30, Map.of(403, 151));

        PetInfo over = info(5);
        assertThat(over.getRemainingPoints()).isZero();
        assertThat(over.getResetCostGold()).isZero();
        assertThat(over.getDerived()).as("150 点的池装不下 151：整池按 0 算").isEqualTo(clean.getDerived());
        assertThat(strength().getAllocated()).as("列表照发存储的加点").isEqualTo(151);
        assertThat(strength().getValue()).isEqualTo(naturalStrength);
        assertThat(service.allocate(player, 5, Map.of(401, 1L))).isEqualTo(26009);

        setLevel(31);
        assertThat(pet.allocatedView()).isEqualTo(Map.of(403, 151L));
        assertThat(info(5).getRemainingPoints()).isEqualTo(4);
        assertThat(info(5).getDerived().getPhysicalAttack()).isGreaterThan(clean.getDerived().getPhysicalAttack());
    }

    @Test
    void 不生效时洗点免费_二级属性与当前气血不变() {
        load(30, 30, Map.of(403, 151));
        PetInfo before = info(5);

        assertThat(service.reset(player, 5)).isZero();

        assertThat(info(5).getDerived()).isEqualTo(before.getDerived());
        assertThat(info(5).getRemainingPoints()).isEqualTo(150);
        assertThat(info(5).getResetCostGold()).isEqualTo(300);
        assertThat(audit.currencies).isEmpty();
    }

    @Test
    void 不认识的维度计入已用_不能挪到别处_洗点只清认识的_只剩它时回26015不扣费() {
        Pet pet = load(30, 30, Map.of(403, 50, 999, 30));
        player.wallet().add(Wallet.GOLD, 1000);

        assertThat(info(5).getRemainingPoints()).isEqualTo(70);
        assertThat(service.allocate(player, 5, Map.of(401, 71L))).isEqualTo(26009);
        assertThat(service.autoAllocate(player, 5).suggested().values().stream().mapToLong(Long::longValue).sum())
                .as("50 + 剩下的 70").isEqualTo(120);
        assertThat(service.allocate(player, 5, Map.of(401, 70L))).isZero();

        assertThat(service.reset(player, 5)).isZero();
        assertThat(pet.allocatedView()).isEqualTo(Map.of(999, 30L));
        assertThat(info(5).getRemainingPoints()).isEqualTo(120);
        assertThat(service.reset(player, 5)).isEqualTo(26015);
        assertThat(player.wallet().balance(Wallet.GOLD)).as("只收了第一次的 300").isEqualTo(700);
    }

    /** 调高种类上限后回滚：存储等级原样留着，玩法按本版本上限算。 */
    @Test
    void 存储等级超过种类上限_按上限生效_存储值不动() {
        var species = tables.pet(PetService.STARTER_PET_TABLE_ID).toBuilder().setLevelCap(20).build();
        service = new PetService(new PetTables(Map.of(PetService.STARTER_PET_TABLE_ID, species), null, tables.pool(),
                tables.dimensions(), tables.autoPlan()), new CurrencyService(audit), count -> null, clock, LOWEST);

        Pet pet = load(20, 30, Map.of(403, 100));

        assertThat(pet.level()).isEqualTo(30);
        PetInfo info = info(5);
        assertThat(info.getLevel()).isEqualTo(20);
        assertThat(info.getTotalPoints()).isEqualTo(100);
        assertThat(info.getRemainingPoints()).isZero();
        assertThat(info.getResetCostGold()).as("20 级低于 30 级的收费门槛").isZero();
        assertThat(service.buildBattleSnapshot(player)).singleElement().satisfies(s -> assertThat(s.getLevel()).isEqualTo(20));
        assertThat(service.recall(player)).isZero();
        assertThat(service.summon(player, 5)).as("主人 20 级带得动按 20 级生效的宝宝").isZero();
    }

    @Test
    void 主人等级低于出战宝宝_加载不改出战号但带不进战斗_等级变化时才取消() {
        load(10, 30, Map.of());
        assertThat(player.pets().activePetId()).isEqualTo(5);
        assertThat(service.buildBattleSnapshot(player)).isEmpty();

        setLevel(11);
        assertThat(player.pets().activePetId()).isZero();
    }

    @Test
    void 编队预设_越界槽位标签与重复宝宝拒绝_首位召唤被拒时预设照样留着() {
        long fox = grant(PetService.STARTER_PET_TABLE_ID);
        long highLevelPet = grant(16);

        assertThat(saveSquad(-1, 0, false, fox)).as("0xFFFFFFFF 读成负数，不能绕过上限").isEqualTo(1005);
        assertThat(saveSquad(6, 0, false, fox)).isEqualTo(1005);
        assertThat(saveSquad(1, -1, false, fox)).isEqualTo(1005);
        assertThat(saveSquad(1, 4, false, fox)).isEqualTo(1005);
        assertThat(saveSquad(1, 0, false, fox, fox)).isEqualTo(1005);
        assertThat(saveSquad(1, 0, false, fox, highLevelPet, 777, 778)).as("超过 3 只先于找宝宝").isEqualTo(1005);
        assertThat(saveSquad(1, 0, false, 0)).isEqualTo(26000);
        assertThat(player.pets().squadPresets()).isEmpty();

        assertThat(saveSquad(1, 2, true, fox)).isZero();
        assertThat(player.pets().activePetId()).isEqualTo(fox);
        assertThat(saveSquad(1, 2, true, fox)).as("首位已经出战，不再召唤").isZero();
        assertThat(saveSquad(2, 1, true, highLevelPet)).as("月弦师要主人 10 级").isEqualTo(26003);
        assertThat(player.pets().squadPresets().get(2).getPetIdsList()).containsExactly(highLevelPet);
        assertThat(player.pets().activePetId()).isEqualTo(fox);
    }

    private int saveSquad(int slotId, int tag, boolean summonFirst, long... petIds) {
        return service.saveSquadPreset(player, SavePetSquadPresetRequest.newBuilder().setSlotId(slotId).setTag(tag)
                .setSummonFirst(summonFirst).addAllPetIds(Arrays.stream(petIds).boxed().toList()).build())
                .getErrorMessage().getId();
    }

    @Test
    void 加载_纠正悬空的出战号_不属于宝宝池的维度原样留着只计入已用_按旧等级换算当前值() {
        PetState saved = PetState.newBuilder()
                .addPets(PetEntry.newBuilder().setPetId(5).setPetTableId(PetService.STARTER_PET_TABLE_ID).setLevel(1).setHealth(500).setMana(830)
                        .putAllocated(401, 2).putAllocated(103, 7)
                        .putAptitude(401, 8000).putAptitude(402, 10000).putAptitude(403, 7000).putAptitude(404, 11000))
                .setActivePetId(99)
                .build();
        player = WorldTestAccess.player(PLAYER, 30, PlayerState.newBuilder().setPets(saved).build());

        service.initializeOnLoad(player);

        PlayerPets pets = player.pets();
        assertThat(pets.activePetId()).isZero();
        Pet pet = pets.find(5);
        assertThat(pet.allocatedView()).isEqualTo(Map.of(103, 7L, 401, 2L));
        assertThat(pet.level()).isEqualTo(30);
        PetInfo info = info(5);
        assertThat(info.getRemainingPoints()).as("150 − 2 − 7").isEqualTo(141);
        assertThat(info.getDerived().getHealth()).as("满血按比例换算到新上限仍是满").isEqualTo(info.getDerived().getMaxHealth());
    }

    @Test
    void 宝宝存档往返无损_没有宝宝时整段省略() {
        assertThat(player.pets().isPristine()).isTrue();
        long petId = grant(PetService.STARTER_PET_TABLE_ID);
        assertThat(service.summon(player, petId)).isZero();
        player.wallet().add(Wallet.GOLD, 200);
        assertThat(service.rename(player, petId, "小白")).isZero();
        assertThat(service.allocate(player, petId, Map.of(403, 3L))).isZero();
        PetState state = player.pets().toState();

        PlayerPets restored = PlayerPets.restore(state);

        assertThat(restored.toState()).isEqualTo(state);
        assertThat(restored.toState().toByteArray()).isEqualTo(state.toByteArray());
        assertThat(restored.activePetId()).isEqualTo(petId);
        assertThat(restored.find(petId).name()).isEqualTo("小白");
    }

    @Test
    void 宠物领域加载改名与存盘保留未知字段及购买回执() {
        var future = com.google.protobuf.UnknownFieldSet.newBuilder().addField(999,
                com.google.protobuf.UnknownFieldSet.Field.newBuilder().addVarint(73).build()).build();
        var saved = PetState.newBuilder().setUnknownFields(future)
                .setLastPurchaseSequence(41).setLastPurchasePetTableId(PetService.STARTER_PET_TABLE_ID).setLastPurchasePetId(991)
                .setLastPurchasePriceGold(1000)
                .addPets(PetEntry.newBuilder().setPetId(991).setPetTableId(PetService.STARTER_PET_TABLE_ID).setLevel(1)
                        .setHealth(100).setMana(30).setUnknownFields(future)).build();
        player = WorldTestAccess.player(PLAYER, 1, PlayerState.newBuilder().setPets(saved).build());
        service.initializeOnLoad(player);
        player.wallet().add(Wallet.GOLD, 200);
        assertThat(service.rename(player, 991, "小白")).isZero();
        var stored = WorldTestAccess.persistentState(player).getPets();
        assertThat(stored.getUnknownFields()).isEqualTo(future);
        assertThat(stored.getPets(0).getUnknownFields()).isEqualTo(future);
        assertThat(stored.getPets(0).getName()).isEqualTo("小白");
        assertThat(stored.getLastPurchaseSequence()).isEqualTo(41);
        assertThat(stored.getLastPurchasePetTableId()).isEqualTo(PetService.STARTER_PET_TABLE_ID);
        assertThat(stored.getLastPurchasePetId()).isEqualTo(991);
        assertThat(stored.getLastPurchasePriceGold()).isEqualTo(1000);
        var candidate = PlayerPets.restore(stored);
        candidate.recordPurchase(42, PetService.STARTER_PET_TABLE_ID, 992, 1000);
        player.pets().commitPrepared(candidate);
        assertThat(WorldTestAccess.persistentState(player).getPets().getUnknownFields()).isEqualTo(future);
        assertThat(WorldTestAccess.persistentState(player).getPets().getLastPurchaseSequence()).isEqualTo(42);
    }

    @Test
    void 普通购买扣款与宠物和回执一起落存档_同请求重登重试不重复消费() {
        player.wallet().add(Wallet.GOLD, 100_000);
        var shop = service.shop(player);
        var offer = shop.getOffersList().stream().filter(row -> row.getPetTableId() == PetService.STARTER_PET_TABLE_ID).findFirst().orElseThrow();
        var result = service.buy(player, PetService.STARTER_PET_TABLE_ID, shop.getNextPurchaseSequence(), offer.getPriceGold());
        assertThat(result.tip()).isZero();
        assertThat(result.petId()).isNotZero();
        long gold = player.wallet().balance(Wallet.GOLD);
        assertThat(gold).isEqualTo(100_000 - offer.getPriceGold());
        assertThat(player.pets().size()).isEqualTo(1);
        var saved = WorldTestAccess.persistentState(player);
        var reloaded = WorldTestAccess.player(PLAYER, player.level(), saved);
        var replay = service.buy(reloaded, PetService.STARTER_PET_TABLE_ID, 1, offer.getPriceGold());
        assertThat(replay).isEqualTo(result);
        assertThat(reloaded.pets().size()).isEqualTo(1);
        assertThat(reloaded.wallet().balance(Wallet.GOLD)).isEqualTo(gold);
        assertThat(audit.currencies).hasSize(1);
        assertThat(service.nextPurchaseSequence(reloaded)).isEqualTo(2);
        assertThat(service.buy(reloaded, PetService.STARTER_PET_TABLE_ID, 1, offer.getPriceGold() + 1).tip()).isNotZero();
    }

    @Test
    void 购买报价序号资金和号源错误都不扣钱不发宠物() {
        long price = tables.pet(PetService.STARTER_PET_TABLE_ID).getShopPriceGold();
        var before = WorldTestAccess.persistentState(player);
        assertThat(service.buy(player, PetService.STARTER_PET_TABLE_ID, 1, price).tip()).isNotZero();
        assertThat(WorldTestAccess.persistentState(player)).isEqualTo(before);
        player.wallet().add(Wallet.GOLD, 100_000);
        before = WorldTestAccess.persistentState(player);
        assertThat(service.buy(player, PetService.STARTER_PET_TABLE_ID, 2, price).tip()).isEqualTo(PetService.INVALID_PARAMETER);
        assertThat(service.buy(player, PetService.STARTER_PET_TABLE_ID, 1, price + 1).tip()).isEqualTo(PetService.INVALID_PARAMETER);
        guidBudget = 0;
        assertThat(service.buy(player, PetService.STARTER_PET_TABLE_ID, 1, price).tip()).isEqualTo(PetService.ID_GENERATE_FAILED);
        assertThat(WorldTestAccess.persistentState(player)).isEqualTo(before);
        assertThat(audit.currencies).isEmpty();
    }

    @Test
    void 变异神兽即使误配售价也不能购买或捕捉() {
        player.wallet().add(Wallet.GOLD, 100_000);
        for (int tier : List.of(1, 2)) {
            var restricted = tables.pet(PetService.STARTER_PET_TABLE_ID).toBuilder().setAcquisitionTier(tier).setShopPriceGold(1000).build();
            var restrictedTables = new PetTables(Map.of(PetService.STARTER_PET_TABLE_ID, restricted),
                    com.game.table.PetRuleTable.newBuilder().setMaxPets(22).build(), tables.pool(), tables.dimensions(), tables.autoPlan());
            var restrictedService = new PetService(restrictedTables, new CurrencyService(audit),
                    count -> new long[] { 12345 }, clock, LOWEST);
            assertThat(restrictedService.shop(player).getOffersList()).isEmpty();
            assertThat(restrictedService.buy(player, PetService.STARTER_PET_TABLE_ID, 1, 1000).tip()).isNotZero();
            assertThat(restrictedService.prepareCapturedPets(player, List.of(PetService.STARTER_PET_TABLE_ID)).tip()).isNotZero();
            assertThat(player.pets().size()).isZero();
            assertThat(player.wallet().balance(Wallet.GOLD)).isEqualTo(100_000);
        }
    }

    @Test
    void 捕捉候选先检查全组容量与种类_提交前不改玩家() {
        var before = player.pets().toState();
        var prepared = service.prepareCapturedPets(player, List.of(PetService.STARTER_PET_TABLE_ID, PetService.STARTER_PET_TABLE_ID));
        assertThat(prepared.tip()).isZero();
        assertThat(player.pets().toState()).isEqualTo(before);
        assertThat(service.prepareCapturedPets(player, List.of(PetService.STARTER_PET_TABLE_ID, Integer.MAX_VALUE)).tip()).isNotZero();
        assertThat(player.pets().toState()).isEqualTo(before);
        service.commitCapturedPets(player, prepared);
        assertThat(player.pets().size()).isEqualTo(2);
        assertThat(service.availableCaptureSlots(player)).isEqualTo(20);
    }

    @Test
    void 宠物或属性池含新版本未知规则时不售卖不捕捉且不消耗号源() {
        player.wallet().add(Wallet.GOLD, 100_000);
        var future = com.google.protobuf.UnknownFieldSet.newBuilder().addField(999,
                com.google.protobuf.UnknownFieldSet.Field.newBuilder().addVarint(1).build()).build();
        var before = WorldTestAccess.persistentState(player);
        for (boolean unknownPool : List.of(false, true)) {
            var row = unknownPool ? tables.pet(PetService.STARTER_PET_TABLE_ID) : tables.pet(PetService.STARTER_PET_TABLE_ID).toBuilder().setUnknownFields(future).build();
            var pool = unknownPool ? tables.pool().toBuilder().setUnknownFields(future).build() : tables.pool();
            var futureTables = new PetTables(Map.of(PetService.STARTER_PET_TABLE_ID, row),
                    com.game.table.PetRuleTable.newBuilder().setMaxPets(22).build(), pool, tables.dimensions(), tables.autoPlan());
            var futureService = new PetService(futureTables, new CurrencyService(audit),
                    count -> { throw new AssertionError("unknown acquisition rules must not consume IDs"); }, clock, LOWEST);
            assertThat(futureService.shop(player).getOffersList()).isEmpty();
            assertThat(futureService.buy(player, PetService.STARTER_PET_TABLE_ID, 1, row.getShopPriceGold()).tip()).isEqualTo(PetService.INVALID_TABLE_DATA);
            assertThat(futureService.prepareCapturedPets(player, List.of(PetService.STARTER_PET_TABLE_ID)).tip()).isEqualTo(PetService.INVALID_TABLE_DATA);
            assertThat(WorldTestAccess.persistentState(player)).isEqualTo(before);
        }
    }


    @Test
    void independentEntriesRedistributeAndDurableReceiptSurvivesRelog() {
        long id = grant(PetService.STARTER_PET_TABLE_ID);
        var read = service.entries(player,id).getEntries();
        assertThat(read.getTotalPoints()).isEqualTo(20); assertThat(read.getEntriesCount()).isEqualTo(21);
        var request = com.game.proto.SavePetEntriesRequest.newBuilder().setPetId(id).setStateVersion(read.getStateVersion())
                .setConfigVersion(read.getConfigVersion()).setRequestId("entry-request-0001").putTarget(501,4).build();
        var saved = service.saveEntries(player,request);
        assertThat(saved.getErrorMessage().getId()).isZero(); assertThat(saved.getEntries().getEffects().getPhysicalDamageBps()).isEqualTo(200);
        var state = player.pets().toState();
        player = WorldTestAccess.player(PLAYER,1,PlayerState.newBuilder().setPets(state).build());
        service.initializeOnLoad(player);
        var replay = service.saveEntries(player,request);
        assertThat(replay.getReplayed()).isTrue(); assertThat(replay.getEntries().getStateVersion()).isEqualTo(2);
        assertThat(service.saveEntries(player,request.toBuilder().putTarget(501,5).build()).getErrorMessage().getId()).isNotZero();
        var decrease = request.toBuilder().setStateVersion(2).setRequestId("entry-request-0002").putTarget(501,1).putTarget(502,2).build();
        var changed = service.saveEntries(player,decrease);
        assertThat(changed.getErrorMessage().getId()).isZero(); assertThat(changed.getEntries().getRemainingPoints()).isEqualTo(17);
        assertThat(player.pets().find(id).allocatedView()).isEmpty();
    }
    @Test
    void entryPreviewRangeOwnershipAndVersionAreAuthoritative() {
        long id = grant(PetService.STARTER_PET_TABLE_ID);var current=service.entries(player,id).getEntries();
        var preview = com.game.proto.PreviewPetEntriesRequest.newBuilder().setPetId(id).setStateVersion(current.getStateVersion())
                .setConfigVersion(current.getConfigVersion()).putTarget(501,2).build();
        assertThat(service.previewEntries(player,preview).getEntries().getEffects().getPhysicalDamageBps()).isEqualTo(100);
        assertThat(player.pets().find(id).entryAllocated()).isEmpty();
        assertThat(service.previewEntries(player,preview.toBuilder().putTarget(501,-1).build()).getErrorMessage().getId()).isEqualTo(PetService.DIMENSION_CAP_EXCEEDED);
        assertThat(service.previewEntries(player,preview.toBuilder().setStateVersion(99).build()).getErrorMessage().getId()).isEqualTo(PetService.INVALID_PARAMETER);
        assertThat(service.entries(player,id+1).getErrorMessage().getId()).isEqualTo(PetService.NOT_FOUND);
    }
    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"1,普通", "2,变异", "3,灵兽", "4,神兽", "5,圣兽"})
    void 五阶身份随存档和交易实例保存且独立于品质(int tier, String name) {
        long id=grant(PetService.STARTER_PET_TABLE_ID);assertThat(info(id).getCultivationTier()).isEqualTo(1);
        player.pets().find(id).setCultivationTier(tier);service.initializeOnLoad(player);
        var restored=PlayerPets.restore(player.pets().toState());assertThat(restored.find(id).cultivationTier()).isEqualTo(tier);
        var target = PlayerPets.empty(); target.putTransferred(restored.toState().getPets(0));
        assertThat(target.find(id).cultivationTier()).isEqualTo(tier);
        assertThat(info(id).getQuality()).isEqualTo(tables.pet(PetService.STARTER_PET_TABLE_ID).getQuality());
    }

    @Test
    void 正式二十一方向各自保存预览并以同一数值进入宝宝快照() {
        long id = grant(PetService.STARTER_PET_TABLE_ID);
        assertThat(service.summon(player, id)).isZero();
        var current = service.entries(player,id).getEntries();
        assertThat(current.getEntriesCount()).isEqualTo(21);
        for (var row : current.getEntriesList()) {
            var request = com.game.proto.SavePetEntriesRequest.newBuilder().setPetId(id).setStateVersion(current.getStateVersion())
                    .setConfigVersion(current.getConfigVersion()).setRequestId("entry-direction-" + row.getId()).putTarget(row.getId(),1).build();
            var preview = service.previewEntries(player, com.game.proto.PreviewPetEntriesRequest.newBuilder().setPetId(id)
                    .setStateVersion(current.getStateVersion()).setConfigVersion(current.getConfigVersion()).putTarget(row.getId(),1).build());
            assertThat(preview.getErrorMessage().getId()).isZero();
            var saved = service.saveEntries(player,request);
            assertThat(saved.getErrorMessage().getId()).as("direction %s",row.getId()).isZero();
            current = saved.getEntries();
            assertThat(current.getRemainingPoints()).isEqualTo(19);
            var effects = service.buildBattleSnapshot(player).getFirst().getPetCultivation();
            assertThat(effects).isEqualTo(preview.getEntries().getEffects());
            int bps = switch (row.getChannel()) {
                case 1 -> effects.getPhysicalDamageBps(); case 2 -> effects.getMagicDamageBps();
                case 3 -> effects.getOutgoingHealBps(); case 4 -> effects.getShieldCapacityBps();
                case 5 -> effects.getAilmentHitBpsOrThrow(row.getStateKind()); case 6 -> effects.getAilmentResistBpsOrThrow(row.getStateKind());
                case 7 -> effects.getPoisonDamageBps(); case 8 -> effects.getRetreatHitBps(); case 9 -> effects.getRetreatResistBps();
                default -> throw new AssertionError(row.getChannel());
            };
            assertThat(bps).isEqualTo(row.getPerPointBps()).isPositive();
        }
    }
}
