package com.game.scene.craft;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.audit.PaidTo;
import com.game.discovery.proto.TeamInfo;
import com.game.discovery.team.TeamMembership;
import com.game.player.store.state.CraftedSkillBookEntryState;
import com.game.player.store.state.EquipmentFixedAffixState;
import com.game.player.store.state.EquipmentState;
import com.game.player.store.state.PlayerCraftState;
import com.game.proto.BagItemInfo;
import com.game.proto.CommitEquipmentCraftRequest;
import com.game.proto.CommitEquipmentCraftResponse;
import com.game.proto.CraftProxyStallInfo;
import com.game.proto.CraftSkillBookRequest;
import com.game.proto.CraftSkillBookResponse;
import com.game.proto.EquipmentCraftChoice;
import com.game.proto.EquipmentCraftPreview;
import com.game.proto.GetEquipmentCraftRulesRequest;
import com.game.proto.GetEquipmentCraftRulesResponse;
import com.game.proto.ListCraftProxyStallsRequest;
import com.game.proto.ListCraftProxyStallsResponse;
import com.game.proto.MessageContent;
import com.game.proto.PreviewEquipmentCraftRequest;
import com.game.proto.PreviewEquipmentCraftResponse;
import com.game.proto.SetCraftProxyStallRequest;
import com.game.proto.SetCraftProxyStallResponse;
import com.game.scene.audit.AssetAudit.Reason;
import com.game.scene.battle.BattleFixture;
import com.game.scene.equip.EquipCraftQualityRules;
import com.game.scene.player.BagType;
import com.game.scene.player.PlayerMailOutbox;
import com.game.scene.player.Wallet;
import com.game.scene.testing.Contracts;
import com.game.scene.testing.FakeProxyStallStore.Write;
import com.game.scene.testing.RecordingAssetAudit;
import com.game.scene.world.PlayerCall;
import com.game.scene.world.PlayerRequestHandler;
import com.game.scene.world.ScenePlayer;
import com.game.scene.world.WorldTestAccess;
import com.game.table.CommonErrorTip.common_error;
import com.game.table.EquipErrorTip.equip_error;
import com.game.table.SkillErrorTip.skill_error;
import com.game.table.SkillScrollCraftTable;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import com.google.protobuf.Parser;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * 找宗师代工：下单前现读名单与摊位、同队免费、愿付上限、目录发布的确认 / 重发 / 对账（mmorpg
 * {@code docs/design/craft-proxy-offline-and-support-enhance.md} §7、§8 与 {@code docs/design/team-system.md} §F.2 末）。
 */
class CraftProxyOrderTest {

    private static final String BAG = "SceneBagClientPlayer";
    private static final String SKILL = "SceneSkillClientPlayer";
    private static final long MASTER = 6101;
    private static final long BUYER = 6102;
    private static final int MASTER_SESSION = 11;
    private static final int BUYER_SESSION = 12;
    private static final int UNAVAILABLE = equip_error.kEquipProxyMasterUnavailable_VALUE;
    private static final int FEE_CHANGED = equip_error.kEquipProxyFeeChanged_VALUE;

    private final BattleFixture f = new BattleFixture();
    private final ScenePlayer master = f.enter(MASTER_SESSION, MASTER);
    private final ScenePlayer buyer = f.enter(BUYER_SESSION, BUYER);
    private final SkillScrollCraftTable scroll = f.skillCraftTables.enabledScrolls().stream()
            .filter(s -> s.getRarityTier() == 0).findFirst().orElseThrow();
    private final long baseGold = scroll.getTargetedGoldCost();
    private long clientRequestIds = 100;

    CraftProxyOrderTest() {
        assertThat(f.attributes.gmSetLevel(buyer, 60)).isZero();
        assertThat(f.currency.add(buyer, Wallet.GOLD, 10_000, Reason.GM_GRANT).ok()).isTrue();
        grant(scroll.getFragmentItemId(), 900, false);
        master.craft().replace(PlayerCraftState.newBuilder()
                .setForgeMasteryExp(EquipCraftQualityRules.MASTER_EXP_THRESHOLD)
                .setScrollMasteryExp(EquipCraftQualityRules.MASTER_EXP_THRESHOLD)
                .build());
    }

    // ------------------------------------------------------------------ 同队免费与愿付上限

    @Test
    void 同队免费只看买家现读的名单_宗师不必在线_读不到就按不同队报价() {
        openStall(100, 80, true);
        masterLeaves();
        long gold = gold();
        long fragments = fragments();

        f.proxyTeams = id -> CompletableFuture.failedFuture(new IllegalStateException("队伍权威不可用"));
        assertThat(listedStall().getViewerGetsFreeProxy()).isFalse();
        assertThat(tip(craftBook(0))).as("读不到名单不免费，买家只同意付 0").isEqualTo(FEE_CHANGED);
        f.proxyTeams = id -> CompletableFuture.completedFuture(new TeamMembership(9, 3, false, null));
        assertThat(tip(craftBook(0))).as("在队但名单缺失，同样是读不到").isEqualTo(FEE_CHANGED);

        inTeam(BUYER, 777L);
        assertThat(listedStall().getViewerGetsFreeProxy()).as("宗师不在这支队伍里").isFalse();
        assertThat(tip(craftBook(0))).isEqualTo(FEE_CHANGED);

        f.proxyTeams = id -> CompletableFuture.completedFuture(TeamMembership.KEY_MISSING);
        assertThat(tip(craftBook(79))).as("比同意付的贵一两也不成交").isEqualTo(FEE_CHANGED);
        assertThat(gold()).as("拒绝时什么都不扣").isEqualTo(gold);
        assertThat(fragments()).isEqualTo(fragments);
        assertThat(buyer.craft().state().getSkillBooksCount()).isZero();
        assertThat(buyer.craft().state().getScrollCraftRevision()).isZero();
        assertThat(tip(craftBook(80))).isZero();
        assertThat(gold()).isEqualTo(gold - baseGold - 80);
        assertThat(buyer.mailOutbox().size()).isEqualTo(1);
        assertThat(goldExtras(Reason.SKILL_SCROLL_CRAFT)).as("流水记下钱进了谁的口袋")
                .containsOnly(PaidTo.extra("skill_scroll_craft", MASTER, EquipCraftQualityRules.proxyNetGold(80)));
        f.audit.currencies.clear();

        inTeam(BUYER, MASTER);
        assertThat(listedStall().getViewerGetsFreeProxy()).isTrue();
        long beforeFree = gold();
        CraftSkillBookResponse free = craftBook(0);
        assertThat(tip(free)).isZero();
        assertThat(free.getCraftedBook().getCrafterPlayerId()).as("免的只是手工费，照样按宗师档成书署名").isEqualTo(MASTER);
        assertThat(tip(craftBook(80))).as("愿付 80 也照实际收 0").isZero();
        assertThat(gold()).isEqualTo(beforeFree - 2 * baseGold);
        assertThat(buyer.mailOutbox().size()).as("免费单没有分成可寄").isEqualTo(1);
        assertThat(goldExtras(Reason.SKILL_SCROLL_CRAFT)).as("没付给别人的不带收款人").isNotEmpty()
                .noneMatch(extra -> extra.contains(PaidTo.MARKER));
    }

    @Test
    void 装备预览与提交_报价带同队免费标记与宗师署名三项_更贵就整单不成交() {
        master.craft().replace(master.craft().state().toBuilder().setSupremeForgedCount(5).build());
        assertThat(setStall(SetCraftProxyStallRequest.newBuilder().setOpen(true).setProxyForgeFeeGold(100).setProxyScrollFeeGold(80)
                .setEquippedCraftTitleId(2).setTeamFreeProxy(true)).getState().getTeamFreeProxy()).isTrue();
        masterLeaves();
        GetEquipmentCraftRulesResponse rules = call(buyer, BAG, "GetEquipmentCraftRules",
                GetEquipmentCraftRulesRequest.getDefaultInstance(), GetEquipmentCraftRulesResponse.parser());
        var recipe = rules.getRecipesList().stream().filter(r -> r.getProduct().getEquipProfile() == 1).findFirst().orElseThrow();
        var affix = rules.getAffixesList().stream().filter(a -> a.getPool() == 1 && !a.getPolishExempt()).findFirst().orElseThrow();
        grant(recipe.getMaterialConfigId(), 50, false);
        grant(affix.getMaterialConfigId(), 50, false);
        long itemId = commit(rules, 0, EquipmentCraftChoice.newBuilder().setOperation(EquipmentCraftChoice.Operation.CREATE_ITEM)
                .setConfigId(recipe.getProduct().getConfigId())).getItemId();
        EquipmentCraftChoice.Builder install = EquipmentCraftChoice.newBuilder()
                .setOperation(EquipmentCraftChoice.Operation.INSTALL_AFFIX).setItemId(itemId).setAffixSlot(1)
                .setAffixId(affix.getAffixId()).setProxyMasterPlayerId(MASTER);

        EquipmentCraftPreview quoted = preview(install);
        assertThat(quoted.getProxyFeeGold()).isEqualTo(100);
        assertThat(quoted.getTeamFreeProxyApplied()).isFalse();
        assertThat(quoted.getProxyMasterPlayerId()).isEqualTo(MASTER);
        assertThat(quoted.getProxyMasterTitleId()).isEqualTo(2);
        assertThat(quoted.getProxyMasterName()).isEqualTo("玩家" + MASTER);

        long gold = gold();
        CommitEquipmentCraftResponse dearer = commit(rules, 99, install);
        assertThat(dearer.getErrorMessage().getId()).isEqualTo(FEE_CHANGED);
        assertThat(dearer.getOutcome()).isEqualTo(CommitEquipmentCraftResponse.Outcome.REJECTED);
        assertThat(gold()).isEqualTo(gold);
        assertThat(buyer.clientRequestLedger().forgeRevision()).isEqualTo(1);

        inTeam(BUYER, MASTER);
        EquipmentCraftPreview free = preview(install);
        assertThat(free.getProxyFeeGold()).isZero();
        assertThat(free.getTeamFreeProxyApplied()).isTrue();
        f.craft.setQualityRollForTest(bound -> 9999);
        CommitEquipmentCraftResponse done = commit(rules, 0, install);
        assertThat(done.getErrorMessage().getId()).isZero();
        assertThat(gold()).isEqualTo(gold);
        BagItemInfo shown = done.getBag().getItemsList().stream().filter(i -> i.getItemId() == itemId).findFirst().orElseThrow();
        assertThat(shown.getCrafterPlayerId()).isEqualTo(MASTER);
        assertThat(shown.getCrafterTitleId()).isEqualTo(2);
        assertThat(shown.getCrafterName()).isEqualTo("玩家" + MASTER);
    }

    @Test
    void 代打连磨按实际手数收费和分成_口碑只算一单_买家不涨熟练度() {
        openStall(100, 80, false);
        GetEquipmentCraftRulesResponse rules = call(buyer, BAG, "GetEquipmentCraftRules",
                GetEquipmentCraftRulesRequest.getDefaultInstance(), GetEquipmentCraftRulesResponse.parser());
        long weapon = f.bags.addItems(buyer, BagType.INVENTORY, Map.of(3101, 1L), true, Reason.GM_GRANT, 0, "")
                .written().getFirst().guids().getFirst();
        buyer.bags().bag(BagType.INVENTORY).item(weapon).equipment(EquipmentState.newBuilder()
                .addFixedAffixes(EquipmentFixedAffixState.newBuilder().setSlot(1).setAffixId(101).setQualityTier(1)).build());
        grant(EquipCraftQualityRules.POLISH_SAND_CONFIG_ID, 8, true);
        assertThat(f.currency.add(buyer, Wallet.BOUND_GOLD, 1_000, Reason.GM_GRANT).ok()).isTrue();
        EquipmentCraftChoice.Builder batch = EquipmentCraftChoice.newBuilder()
                .setOperation(EquipmentCraftChoice.Operation.POLISH_AFFIX).setItemId(weapon).setAffixSlot(1)
                .setTargetQualityTier(5).setProxyMasterPlayerId(MASTER);
        assertThat(preview(batch).getMaxPolishGoldCost()).as("8 手 x（基础 20 + 代打 100）").isEqualTo(960);

        long gold = gold();
        var rolls = List.of(0, 0, 9999).iterator();
        f.craft.setQualityRollForTest(bound -> rolls.next());
        CommitEquipmentCraftResponse done = commit(rules, 100, batch);
        assertThat(done.getErrorMessage().getId()).as("愿付上限按每手比").isZero();
        assertThat(done.getPolishAttemptsUsed()).isEqualTo(3);
        assertThat(done.getActualGoldSpent()).isEqualTo(360);
        assertThat(gold()).as("代打费只收流通银两").isEqualTo(gold - 300);
        assertThat(buyer.wallet().balance(Wallet.BOUND_GOLD)).as("绑定装备的基础费扣绑银").isEqualTo(940);
        assertThat(buyer.mailOutbox().entries()).singleElement().satisfies(mail -> {
            assertThat(mail.getRecipientPlayerId()).isEqualTo(MASTER);
            assertThat(mail.getCurrencies(0).getAmount()).isEqualTo(EquipCraftQualityRules.proxyNetGold(300));
        });
        assertThat(goldExtras(Reason.EQUIP_POLISH_REFORGE)).as("流水记下钱进了谁的口袋")
                .containsOnly(PaidTo.extra("equipment_craft", MASTER, EquipCraftQualityRules.proxyNetGold(300)));
        assertThat(master.craft().state().getProxyOrdersCompleted()).isEqualTo(1);
        assertThat(master.craft().state().getSupremeForgedCount()).isEqualTo(1);
        assertThat(buyer.craft().forgeMasteryExp()).isZero();
    }

    @Test
    void 分成邮件备不出来就不成交_回服务暂不可用且什么都不扣() {
        openStall(100, 80, false);
        for (int i = 0; i < PlayerMailOutbox.MAX_ENTRIES; i++) {
            buyer.mailOutbox().append(f.mailOutbox.prepareProxyFee(buyer, MASTER, 1, i));
        }
        long gold = gold();
        long fragments = fragments();
        assertThat(tip(craftBook(80))).isEqualTo(common_error.kServiceUnavailable_VALUE);
        assertThat(gold()).isEqualTo(gold);
        assertThat(fragments()).isEqualTo(fragments);
        assertThat(buyer.mailOutbox().size()).isEqualTo(PlayerMailOutbox.MAX_ENTRIES);
    }

    // ------------------------------------------------------------------ 成交只认现读

    @Test
    void 宗师不在本节点只认这条请求现读的条目_结果写回镜像() {
        openStall(100, 100, false);
        masterLeaves();

        f.stallStore.reads = id -> CompletableFuture.failedFuture(new IllegalStateException("Redis 断开"));
        assertThat(tip(craftBook(100))).as("镜像里有也不拿它成交").isEqualTo(UNAVAILABLE);
        assertThat(listedStall().getProxyScrollFeeGold()).as("没读到结论，镜像不动").isEqualTo(100);

        f.stallStore.reads = id -> CompletableFuture.completedFuture(f.stallStore.entries.get(id));
        f.stallStore.put(f.stallStore.stall(MASTER).toBuilder().setProxyScrollFeeGold(60).build());
        long gold = gold();
        assertThat(tip(craftBook(60))).as("宗师在别的节点改成了 60").isZero();
        assertThat(gold()).isEqualTo(gold - baseGold - 60);
        assertThat(listedStall().getProxyScrollFeeGold()).as("认定的条款写回镜像，列表不必等整表刷新").isEqualTo(60);

        f.stallStore.put(f.stallStore.stall(MASTER).toBuilder().setMasterPlayerId(777).build());
        f.stallStore.entries.put(MASTER, f.stallStore.entries.remove(777L));
        assertThat(tip(craftBook(100))).as("条目挂在别人名下，按没有摊位算").isEqualTo(UNAVAILABLE);
        assertThat(listed()).as("目录说没有，镜像摘掉").isEmpty();
    }

    @Test
    void 宗师在本节点只认实体_不看现读到的目录_不可写时不可用() {
        openStall(100, 80, false);
        f.stallStore.put(f.stallStore.stall(MASTER).toBuilder().setProxyScrollFeeGold(90).build());
        long gold = gold();
        assertThat(tip(craftBook(80))).isZero();
        assertThat(gold()).isEqualTo(gold - baseGold - 80);

        WorldTestAccess.startFreezing(master);
        assertThat(tip(craftBook(100))).isEqualTo(UNAVAILABLE);
        assertThat(listed()).as("交出途中的宗师归属可能已到别处，不列").isEmpty();
    }

    @Test
    void 等读期间重发同一请求号只成交一次_被冻结就不成交() {
        openStall(100, 80, false);
        masterLeaves();
        List<CompletableFuture<byte[]>> held = new ArrayList<>();
        f.stallStore.reads = id -> {
            CompletableFuture<byte[]> read = new CompletableFuture<>();
            held.add(read);
            return read;
        };
        Runnable answerAll = () -> {
            held.forEach(read -> read.complete(f.stallStore.entries.get(MASTER)));
            held.clear();
            f.drain();
        };
        long gold = gold();

        CraftSkillBookRequest order = bookOrder(80);
        f.request(buyer, SKILL, "CraftSkillBook", order);
        f.request(buyer, SKILL, "CraftSkillBook", order);
        assertThat(held).hasSize(2);
        answerAll.run();
        assertThat(replies("CraftSkillBook")).extracting(r -> tip(r)).containsExactly(0, 0);
        assertThat(buyer.craft().state().getSkillBooksCount()).isEqualTo(1);
        assertThat(gold()).isEqualTo(gold - baseGold - 80);

        f.sink.clear();
        f.request(buyer, SKILL, "CraftSkillBook", bookOrder(80));
        WorldTestAccess.startFreezing(buyer);
        answerAll.run();
        assertThat(replies("CraftSkillBook")).as("读完从头重过全部闸").extracting(r -> tip(r))
                .containsExactly(skill_error.kSkillUpgradeBusy_VALUE);
        assertThat(buyer.craft().state().getSkillBooksCount()).isEqualTo(1);
        assertThat(gold()).isEqualTo(gold - baseGold - 80);
    }

    @Test
    void 等读期间买家离开了本节点_读完不成交() {
        openStall(100, 80, false);
        masterLeaves();
        CompletableFuture<byte[]> held = new CompletableFuture<>();
        f.stallStore.reads = id -> held;
        long gold = gold();
        f.request(buyer, SKILL, "CraftSkillBook", bookOrder(80));
        leave(BUYER_SESSION, BUYER);
        held.complete(f.stallStore.entries.get(MASTER));
        f.drain();
        assertThat(buyer.craft().state().getSkillBooksCount()).isZero();
        assertThat(gold()).isEqualTo(gold);
    }

    @Test
    void 现读有时限_到时按没读到作答且只作答一次() throws Exception {
        BlockingQueue<Runnable> logic = new LinkedBlockingQueue<>();
        CompletableFuture<byte[]> never = new CompletableFuture<>();
        f.stallStore.reads = id -> never;
        ProxyOrderReader reader = new ProxyOrderReader(id -> CompletableFuture.completedFuture(TeamMembership.KEY_MISSING),
                f.proxyDirectory, logic::add);
        List<ProxyOrderReads> got = new ArrayList<>();
        boolean started = reader.<CraftSkillBookRequest>beforeOrder(CraftSkillBookRequest::getProxyMasterPlayerId,
                (call, request, reads) -> got.add(reads)).start(buyer, bookOrder(80), CraftProxyOrderTest::runHandler);
        assertThat(started).isTrue();
        assertThat(logic).as("不在调用栈内作答").isEmpty();

        Runnable answer = logic.poll(10, TimeUnit.SECONDS);
        assertThat(answer).isNotNull();
        answer.run();
        assertThat(got).singleElement().satisfies(reads -> {
            assertThat(reads.team()).as("名单读到了：不在队伍里").isEmpty();
            assertThat(reads.stallAnswer()).as("摊位没读到").isNull();
        });
        never.complete(new byte[0]);
        assertThat(logic.poll(50, TimeUnit.MILLISECONDS)).as("迟到的应答不再作答").isNull();

        assertThat(reader.<CraftSkillBookRequest>beforeOrder(CraftSkillBookRequest::getProxyMasterPlayerId, (call, request, reads) -> { })
                .start(buyer, CraftSkillBookRequest.getDefaultInstance(), CraftProxyOrderTest::runHandler))
                .as("亲自制书不读").isFalse();
    }

    // ------------------------------------------------------------------ 目录的发布、重发与对账

    @Test
    void 发布没确认就重发_旧发布迟到的确认不摘掉新的_宗师离开后照发() {
        f.stallStore.holdWrites = true;
        openStall(100, 80, false);
        openStall(60, 60, false);
        List<Write> writes = f.stallStore.writes;
        assertThat(writes).hasSize(2);

        f.stallStore.land(writes.get(0));
        f.proxyDirectory.resendUnconfirmedPublishes();
        assertThat(writes).as("第一次的确认晚到，不算第二次的").hasSize(3);
        assertThat(writes.get(2).payload()).isEqualTo(writes.get(1).payload());

        writes.get(1).done().completeExceptionally(new IllegalStateException("写入失败"));
        masterLeaves();
        f.proxyDirectory.resendUnconfirmedPublishes();
        assertThat(writes).as("失败不算确认，宗师已离开本节点也照发").hasSize(4);

        f.stallStore.land(writes.get(3));
        f.proxyDirectory.resendUnconfirmedPublishes();
        assertThat(writes).as("确认之后不再发").hasSize(4);
        assertThat(f.stallStore.stall(MASTER).getProxyForgeFeeGold()).isEqualTo(60);
    }

    @Test
    void 整表读回时还没确认的发布盖在读到的旧内容上() {
        openStall(100, 80, false);
        Map<String, byte[]> before = f.stallStore.snapshot();
        f.stallStore.holdWrites = true;
        openStall(60, 60, false);
        masterLeaves();
        f.proxyDirectory.applyRemoteSnapshot(before, f.world.playersSnapshot());
        assertThat(listedStall().getProxyForgeFeeGold()).isEqualTo(60);
    }

    @Test
    void 整表读回后按在线宗师的实体对账_不可写的与不在本节点的不动() {
        openStall(100, 80, false);
        long offline = 6109;
        f.stallStore.put(f.stallStore.stall(MASTER).toBuilder().setMasterPlayerId(offline).build());

        f.stallStore.put(f.stallStore.stall(MASTER).toBuilder().setProxyForgeFeeGold(60).build());
        refresh();
        assertThat(f.stallStore.stall(MASTER).getProxyForgeFeeGold()).as("目录里是旧价：照实体再发布").isEqualTo(100);

        f.stallStore.entries.remove(MASTER);
        refresh();
        assertThat(f.stallStore.stall(MASTER)).as("目录丢了这一条：补上").isNotNull();

        f.stallStore.put(f.stallStore.stall(MASTER).toBuilder().setProxyForgeFeeGold(60).build());
        WorldTestAccess.startFreezing(master);
        int writes = f.stallStore.writes.size();
        refresh();
        assertThat(f.stallStore.writes).as("冻结中的实体不对账").hasSize(writes);
        assertThat(f.stallStore.stall(offline)).as("不在本节点的宗师不动").isNotNull();
        assertThat(listed()).extracting(CraftProxyStallInfo::getMasterPlayerId).containsExactly(offline);
    }

    @Test
    void 收摊后目录里残留的条目被删掉() {
        openStall(100, 80, false);
        byte[] stale = f.stallStore.entries.get(MASTER);
        assertThat(setStall(SetCraftProxyStallRequest.newBuilder().setOpen(false)).getErrorMessage().getId()).isZero();
        assertThat(f.stallStore.entries).isEmpty();
        f.stallStore.entries.put(MASTER, stale);
        refresh();
        assertThat(f.stallStore.entries).isEmpty();
        assertThat(listed()).isEmpty();
    }

    // ------------------------------------------------------------------ 摊位条款与成书材料

    @Test
    void 收摊只有宗师才能改招牌雅号与同队免费() {
        ScenePlayer apprentice = f.enter(13, 6103);
        SetCraftProxyStallResponse closed = call(apprentice, SKILL, "SetCraftProxyStall", SetCraftProxyStallRequest.newBuilder()
                .setMasterShowcaseTag(1).setTeamFreeProxy(true).build(), SetCraftProxyStallResponse.parser());
        assertThat(closed.getErrorMessage().getId()).isZero();
        assertThat(closed.getState().getMasterShowcaseTag()).isZero();
        assertThat(closed.getState().getTeamFreeProxy()).isFalse();

        SetCraftProxyStallResponse byMaster = setStall(SetCraftProxyStallRequest.newBuilder().setMasterShowcaseTag(1).setTeamFreeProxy(true));
        assertThat(byMaster.getState().getMasterShowcaseTag()).isEqualTo(1);
        assertThat(byMaster.getState().getTeamFreeProxy()).isTrue();
    }

    @Test
    void 常规制书可交易残页够就不动绑定残页_书架里没动过的书原样留下() throws Exception {
        CraftedSkillBookEntryState future = CraftedSkillBookEntryState.parseFrom(CraftedSkillBookEntryState.newBuilder()
                .setBookId(1).setScrollId(scroll.getId()).setSkillTableId(skillId())
                .setUnknownFields(com.google.protobuf.UnknownFieldSet.newBuilder().addField(99,
                        com.google.protobuf.UnknownFieldSet.Field.newBuilder().addVarint(7).build()).build())
                .build().toByteString());
        buyer.craft().replace(PlayerCraftState.newBuilder().setNextBookSeq(1).addSkillBooks(future).build());
        grant(scroll.getFragmentItemId(), 5, true);
        CraftSkillBookResponse book = craftBookMyself();
        assertThat(tip(book)).isZero();
        assertThat(book.getCraftedBook().getBound()).as("包里的 5 张绑定残页没被用掉").isFalse();
        var inventory = buyer.bags().bag(BagType.INVENTORY);
        assertThat(inventory.total(scroll.getFragmentItemId()) - inventory.totalTradable(scroll.getFragmentItemId())).isEqualTo(5);
        assertThat(buyer.craft().toState().getSkillBooks(0)).as("另一本成书之后存盘，认不出的字段还在").isEqualTo(future);
    }

    // ------------------------------------------------------------------ 辅助

    private List<String> goldExtras(Reason reason) {
        return f.audit.currencies.stream().filter(row -> row.playerId() == BUYER && row.reason() == reason)
                .map(RecordingAssetAudit.Currency::extra).toList();
    }

    private void openStall(long forgeFee, long scrollFee, boolean teamFree) {
        assertThat(setStall(SetCraftProxyStallRequest.newBuilder().setOpen(true).setProxyForgeFeeGold(forgeFee)
                .setProxyScrollFeeGold(scrollFee).setTeamFreeProxy(teamFree)).getErrorMessage().getId()).isZero();
    }

    private SetCraftProxyStallResponse setStall(SetCraftProxyStallRequest.Builder request) {
        return call(master, SKILL, "SetCraftProxyStall", request.build(), SetCraftProxyStallResponse.parser());
    }

    private void masterLeaves() {
        leave(MASTER_SESSION, MASTER);
    }

    private void leave(int sessionId, long playerId) {
        f.world.onPlayerLeave(BattleFixture.LINK, com.game.api.proto.PlayerLeave.newBuilder()
                .setSessionId(sessionId).setPlayerId(playerId).build());
        f.repo.completeAll();
        assertThat(f.world.playerById(playerId)).isNull();
    }

    private void refresh() {
        f.proxyDirectory.applyRemoteSnapshot(f.stallStore.snapshot(), f.world.playersSnapshot());
    }

    /** 买家所在队伍的名单换成这几个人。 */
    private void inTeam(Long... members) {
        TeamInfo info = TeamInfo.newBuilder().setTeamId(9).setLeaderId(BUYER).addAllMembers(List.of(members)).build();
        f.proxyTeams = id -> CompletableFuture.completedFuture(new TeamMembership(9, 3, false, info));
    }

    private void grant(int configId, long count, boolean bound) {
        assertThat(f.bags.addItems(buyer, BagType.INVENTORY, Map.of(configId, count), bound, Reason.GM_GRANT, 0, "").tip()).isZero();
    }

    private int skillId() {
        return f.skillCraftTables.scrollSkillIds(scroll.getId()).getFirst();
    }

    private CraftSkillBookRequest bookOrder(long maxProxyFeeGold) {
        return CraftSkillBookRequest.newBuilder().setMode(CraftSkillBookRequest.CraftMode.TARGETED_REGULAR).setScrollId(scroll.getId())
                .setTargetSkillTableId(skillId()).setExpectedRevision(buyer.craft().state().getScrollCraftRevision())
                .setClientRequestId(++clientRequestIds).setProxyMasterPlayerId(MASTER).setMaxProxyFeeGold(maxProxyFeeGold).build();
    }

    private CraftSkillBookResponse craftBook(long maxProxyFeeGold) {
        return call(buyer, SKILL, "CraftSkillBook", bookOrder(maxProxyFeeGold), CraftSkillBookResponse.parser());
    }

    private CraftSkillBookResponse craftBookMyself() {
        return call(buyer, SKILL, "CraftSkillBook", bookOrder(0).toBuilder().clearProxyMasterPlayerId().build(),
                CraftSkillBookResponse.parser());
    }

    private EquipmentCraftPreview preview(EquipmentCraftChoice.Builder choice) {
        PreviewEquipmentCraftResponse response = call(buyer, BAG, "PreviewEquipmentCraft",
                PreviewEquipmentCraftRequest.newBuilder().setChoice(choice).build(), PreviewEquipmentCraftResponse.parser());
        assertThat(response.getErrorMessage().getId()).isZero();
        return response.getPreview();
    }

    private CommitEquipmentCraftResponse commit(GetEquipmentCraftRulesResponse rules, long maxProxyFeeGold,
                                                EquipmentCraftChoice.Builder choice) {
        return call(buyer, BAG, "CommitEquipmentCraft", CommitEquipmentCraftRequest.newBuilder()
                .setClientRequestId(++clientRequestIds).setRulesFingerprint(rules.getRulesFingerprint())
                .setExpectedForgeRevision(buyer.clientRequestLedger().forgeRevision()).setMaxProxyFeeGold(maxProxyFeeGold)
                .setChoice(choice).build(), CommitEquipmentCraftResponse.parser());
    }

    private List<CraftProxyStallInfo> listed() {
        return call(buyer, SKILL, "ListCraftProxyStalls", ListCraftProxyStallsRequest.getDefaultInstance(),
                ListCraftProxyStallsResponse.parser()).getStallsList();
    }

    private CraftProxyStallInfo listedStall() {
        return listed().stream().filter(s -> s.getMasterPlayerId() == MASTER).findFirst().orElseThrow();
    }

    private long gold() {
        return buyer.wallet().balance(Wallet.GOLD);
    }

    private long fragments() {
        return buyer.bags().bag(BagType.INVENTORY).total(scroll.getFragmentItemId());
    }

    private static int tip(CraftSkillBookResponse response) {
        return response.getErrorMessage().getId();
    }

    private static void runHandler(PlayerRequestHandler<CraftSkillBookRequest> handler) {
        handler.handle((PlayerCall) null, null);
    }

    private List<CraftSkillBookResponse> replies(String method) {
        return f.pushes(buyer, Contracts.REGISTRY.requireId(SKILL, method)).stream().map(m -> parse(m, CraftSkillBookResponse.parser())).toList();
    }

    private <T extends Message> T call(ScenePlayer player, String service, String method, Message request, Parser<T> parser) {
        int messageId = Contracts.REGISTRY.requireId(service, method);
        long requestId = f.request(player, messageId, request);
        f.drain();
        return parse(f.pushes(player, messageId).stream().filter(m -> m.getId() == requestId).findFirst().orElseThrow(), parser);
    }

    private static <T extends Message> T parse(MessageContent reply, Parser<T> parser) {
        try {
            return parser.parseFrom(reply.getSerializedMessage());
        } catch (InvalidProtocolBufferException e) {
            throw new IllegalStateException(e);
        }
    }
}
