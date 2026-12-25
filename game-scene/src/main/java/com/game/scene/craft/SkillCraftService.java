package com.game.scene.craft;

import static com.game.scene.world.SceneMessageIds.tip;
import static com.game.table.CommonErrorTip.common_error.*;
import static com.game.table.EquipErrorTip.equip_error.*;
import static com.game.table.SkillErrorTip.skill_error.*;

import com.game.audit.PaidTo;
import com.game.player.store.state.ClientRequestRecordState;
import com.game.player.store.state.CraftedSkillBookEntryState;
import com.game.player.store.state.MailOutboxEntryState;
import com.game.player.store.state.PlayerCraftState;
import com.game.player.store.state.SealedSkillBookState;
import com.game.proto.AckCraftProxyDigestResponse;
import com.game.proto.BatchDismantleSkillBooksRequest;
import com.game.proto.BatchDismantleSkillBooksResponse;
import com.game.proto.ClaimScrollCollectionMilestoneRequest;
import com.game.proto.ClaimScrollCollectionMilestoneResponse;
import com.game.proto.CraftProxyDigestSummary;
import com.game.proto.CraftProxyStallInfo;
import com.game.proto.CraftSkillBookRequest;
import com.game.proto.CraftSkillBookResponse;
import com.game.proto.CraftedSkillBookEntry;
import com.game.proto.DismantleSkillBookRequest;
import com.game.proto.DismantleSkillBookResponse;
import com.game.proto.GetSkillCraftingStateResponse;
import com.game.proto.LearnSkillBookRequest;
import com.game.proto.LearnSkillBookResponse;
import com.game.proto.ListCraftProxyStallsResponse;
import com.game.proto.SealSkillBookRequest;
import com.game.proto.SealSkillBookResponse;
import com.game.proto.SetCraftProxyStallRequest;
import com.game.proto.SetCraftProxyStallResponse;
import com.game.proto.SkillCraftMasterySnapshot;
import com.game.proto.SkillCraftingStateSnapshot;
import com.game.proto.SkillScrollCatalogInfo;
import com.game.proto.TipInfoMessage;
import com.game.proto.UnsealSkillBookRequest;
import com.game.proto.UnsealSkillBookResponse;
import com.game.scene.attribute.AttributeService;
import com.game.scene.audit.AssetAudit;
import com.game.scene.bag.BagService;
import com.game.scene.currency.CurrencyService;
import com.game.scene.equip.EquipCraftQualityRules;
import com.game.scene.mail.PlayerMailOutboxService;
import com.game.scene.metrics.SceneMetrics;
import com.game.scene.pet.PetService;
import com.game.scene.player.Bag;
import com.game.scene.player.BagItem;
import com.game.scene.player.BagType;
import com.game.scene.player.PlayerBags;
import com.game.scene.player.PlayerClientRequestLedger;
import com.game.scene.player.PlayerClientRequestLedger.Verdict;
import com.game.scene.player.Wallet;
import com.game.scene.skill.ClassSkillCatalog;
import com.game.scene.world.SceneClock;
import com.game.scene.world.ScenePlayer;
import com.game.scene.world.SceneWorld;
import com.game.scene.world.SwitchPhase;
import com.game.table.ItemTable;
import com.game.table.SkillScrollCraftTable;
import com.game.table.SkillTable;
import com.google.protobuf.ByteString;
import com.google.protobuf.Message;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.IntUnaryOperator;

/**
 * 率土式分卷宗永久技能制书、研习、拆页返还与主城宗师原子代打摊位（459–464），以及封卷 / 开卷、收集里程碑与批量拆页
 * （543、544、558、559）；对齐 C++ {@code PlayerCraftSystem}。
 * 仅在场景逻辑线程调用。
 */
public final class SkillCraftService {

    /** 成功应答 {@code error_message} 里的 id（不带错误码）。判定函数的成功码是 {@code kSuccess}，两者不能混用。 */
    private static final int OK = 0;
    /** 技能书架上限（数据覆写审计 r2-craft#2，对齐主仓 100 本）。 */
    public static final int MAX_SKILL_BOOKSHELF_SIZE = 100;

    public record CraftOutcome(CraftSkillBookResponse response, boolean mutated, ScenePlayer creditedProxyMaster) {
    }

    public record LearnOutcome(LearnSkillBookResponse response, boolean mutated, boolean pushPanel, boolean pushPets) {
    }

    public record DismantleOutcome(DismantleSkillBookResponse response, boolean mutated) {
    }

    public record StallOutcome(SetCraftProxyStallResponse response, boolean mutated) {
    }

    public record GetStateOutcome(GetSkillCraftingStateResponse response, boolean mutated) {
    }

    public record AckOutcome(AckCraftProxyDigestResponse response, boolean mutated) {
    }

    /** 543 / 544 / 558 / 559 的结果。 */
    public record ShelfOutcome<R extends Message>(R response, boolean mutated) {
    }

    /** {@code replay} 非空 = 这个请求已经做过，照它回放。 */
    private record ShelfGate(int tip, ClientRequestRecordState replay) {
    }

    private final SkillCraftTables tables;
    private final BagService bags;
    private final CurrencyService currency;
    private final AttributeService attributes;
    private final PetService pets;
    private final SceneClock clock;
    private final SceneMetrics metrics;
    private CraftProxyStallDirectory proxyDirectory;
    private PlayerMailOutboxService mailOutbox;
    private boolean craftUnlockGateEnabled = true;
    private IntUnaryOperator craftRoll;

    public SkillCraftService(SkillCraftTables tables, BagService bags, CurrencyService currency,
                             AttributeService attributes, PetService pets, SceneClock clock, SceneMetrics metrics) {
        this.tables = Objects.requireNonNull(tables);
        this.bags = Objects.requireNonNull(bags);
        this.currency = Objects.requireNonNull(currency);
        this.attributes = Objects.requireNonNull(attributes);
        this.pets = pets;
        this.clock = Objects.requireNonNull(clock);
        this.metrics = Objects.requireNonNull(metrics);
    }

    public SkillCraftTables tables() {
        return tables;
    }

    /** 绑定跨节点/离线名匠代打共享摊位目录与待寄个人邮件出箱服务。 */
    public SkillCraftService withProxyInfrastructure(CraftProxyStallDirectory proxyDirectory,
                                                     PlayerMailOutboxService mailOutbox) {
        this.proxyDirectory = proxyDirectory;
        this.mailOutbox = mailOutbox;
        return this;
    }

    public boolean isCraftUnlockGateEnabled() {
        return craftUnlockGateEnabled;
    }

    /** 默认开启制书解锁门槛；未研习对应技能书的新学请求回 kSkillCraftBookRequired，仅供测试切换。 */
    public void setCraftUnlockGateForTest(boolean enabled) {
        this.craftUnlockGateEnabled = enabled;
    }

    public void setCraftRollForTest(IntUnaryOperator craftRoll) {
        this.craftRoll = craftRoll;
    }

    private int rollBelow(int bound) {
        if (bound <= 1) {
            return 0;
        }
        if (craftRoll != null) {
            return Integer.remainderUnsigned(craftRoll.applyAsInt(bound), bound);
        }
        return ThreadLocalRandom.current().nextInt(bound);
    }

    /** 可写回 {@code kSuccess}，否则回 {@code kSkillUpgradeBusy}。 */
    private int checkWritable(ScenePlayer player) {
        if (player.frozen() || player.switchPhase() != SwitchPhase.NONE) {
            return kSkillUpgradeBusy_VALUE;
        }
        if (player.inBattle() || player.battle().recovery() != com.game.scene.battle.PlayerBattle.Recovery.READY) {
            metrics.battleGateReject(SceneMetrics.BattleGate.SKILL);
            return kSkillUpgradeBusy_VALUE;
        }
        return kSuccess_VALUE;
    }

    private static CraftedSkillBookEntry toProtoBook(CraftedSkillBookEntryState s) {
        return CraftedSkillBookEntry.newBuilder()
                .setBookId(s.getBookId())
                .setSkillTableId(s.getSkillTableId())
                .setScrollId(s.getScrollId())
                .setRarityTier(s.getRarityTier())
                .setBound(s.getBound())
                .setCrafterName(s.getCrafterName())
                .setCrafterPlayerId(s.getCrafterPlayerId())
                .setCrafterTitleId(s.getCrafterTitleId())
                .build();
    }

    public SkillCraftingStateSnapshot buildStateSnapshot(ScenePlayer player) {
        PlayerCraftState craft = player.craft().state();
        Bag inventory = player.bags().bag(BagType.INVENTORY);

        int forgeExp = craft.getForgeMasteryExp();
        int forgeTier = EquipCraftQualityRules.masteryTierForExp(forgeExp);
        SkillCraftMasterySnapshot forgeSnap = SkillCraftMasterySnapshot.newBuilder()
                .setTier(forgeTier)
                .setTierName(EquipCraftQualityRules.masteryTierName(forgeTier))
                .setExp(forgeExp)
                .setNextTierExp(EquipCraftQualityRules.masteryNextExp(forgeExp))
                .setBonusRateBps(EquipCraftQualityRules.forgeTopQualityRateBps(forgeTier))
                .build();

        int scrollExp = craft.getScrollMasteryExp();
        int scrollTier = EquipCraftQualityRules.masteryTierForExp(scrollExp);
        SkillCraftMasterySnapshot scrollSnap = SkillCraftMasterySnapshot.newBuilder()
                .setTier(scrollTier)
                .setTierName(EquipCraftQualityRules.masteryTierName(scrollTier))
                .setExp(scrollExp)
                .setNextTierExp(EquipCraftQualityRules.masteryNextExp(scrollExp))
                .setBonusRateBps(EquipCraftQualityRules.scrollBonusFragmentRateBps(scrollTier))
                .build();

        SkillCraftingStateSnapshot.Builder out = SkillCraftingStateSnapshot.newBuilder()
                .setScrollCraftRevision(craft.getScrollCraftRevision())
                .setForgeMastery(forgeSnap)
                .setScrollMastery(scrollSnap);

        for (SkillScrollCraftTable row : tables.enabledScrolls()) {
            SkillScrollCatalogInfo.Builder entry = SkillScrollCatalogInfo.newBuilder()
                    .setScrollId(row.getId())
                    .setRarityTier(row.getRarityTier())
                    .setFragmentItemId(row.getFragmentItemId())
                    .setRandomFragmentCount(row.getRandomFragmentCount())
                    .setRandomGoldCost(row.getRandomGoldCost())
                    .setTargetedFragmentCount(row.getTargetedFragmentCount())
                    .setTargetedGoldCost(row.getTargetedGoldCost())
                    .setDismantleFragmentCount(row.getDismantleFragmentCount())
                    .setRareScrollItemId(row.getRareScrollItemId())
                    .setRareScrollCount(row.getRareScrollCount())
                    .setRareInkItemId(row.getRareInkItemId())
                    .setRareInkCount(row.getRareInkCount())
                    .setRareGoldCost(row.getRareGoldCost())
                    .addAllSkillTableIds(tables.scrollSkillIds(row.getId()));
            out.addScrolls(entry);
        }

        List<CraftedSkillBookEntryState> books = new ArrayList<>(craft.getSkillBooksList());
        books.sort(Comparator.comparing(CraftedSkillBookEntryState::getBookId, Long::compareUnsigned));
        for (CraftedSkillBookEntryState b : books) {
            out.addSkillBooks(toProtoBook(b));
        }

        TreeSet<Integer> unlocked = new TreeSet<>(Integer::compareUnsigned);
        unlocked.addAll(craft.getBookUnlockedSkillIdsList());
        out.addAllBookUnlockedSkillIds(unlocked);

        out.setGoldBalance(player.wallet().balance(Wallet.GOLD))
                .setFragmentOwned(inventory.total(EquipCraftQualityRules.SCROLL_FRAGMENT_CONFIG_ID))
                .setRareScrollOwned(inventory.total(EquipCraftQualityRules.RARE_SCROLL_PAGE_CONFIG_ID))
                .setRareInkOwned(inventory.total(EquipCraftQualityRules.RARE_SCROLL_INK_CONFIG_ID))
                .setProxyStallOpen(craft.getProxyStallOpen())
                .setProxyForgeFeeGold(craft.getProxyForgeFeeGold())
                .setProxyScrollFeeGold(craft.getProxyScrollFeeGold())
                .setCraftUnlockGateEnabled(craftUnlockGateEnabled)
                .setProxyOrdersCompleted(craft.getProxyOrdersCompleted())
                .setSupremeForgedCount(craft.getSupremeForgedCount())
                .setRareBooksCraftedCount(craft.getRareBooksCraftedCount())
                .setMasterShowcaseTag(craft.getMasterShowcaseTag())
                .setEquippedCraftTitleId(EquipCraftQualityRules.activeCraftTitleId(craft))
                .setTeamFreeProxy(craft.getTeamFreeProxy())
                .setClaimedScrollMilestoneBits(craft.getClaimedScrollMilestoneBits())
                .addAllUnlockedCraftTitleIds(EquipCraftQualityRules.unlockedCraftTitleIds(
                        forgeExp, scrollExp, craft.getSupremeForgedCount(),
                        craft.getRareBooksCraftedCount(), craft.getProxyOrdersCompleted()));
        if (craft.getUnreadProxyDigestOrders() != 0
                || craft.getUnreadProxyDigestNetGold() != 0L
                || craft.getUnreadProxyDigestNewTitlesMask() != 0) {
            out.setUnreadProxyDigest(CraftProxyDigestSummary.newBuilder()
                    .setOrdersCompleted(craft.getUnreadProxyDigestOrders())
                    .setSupremeForgedCount(craft.getUnreadProxyDigestSupreme())
                    .setRareBooksCraftedCount(craft.getUnreadProxyDigestRare())
                    .setNetGoldEarned(craft.getUnreadProxyDigestNetGold())
                    .setLastBuyerName(craft.getUnreadProxyDigestLastBuyer())
                    .setNewlyUnlockedTitleMask(craft.getUnreadProxyDigestNewTitlesMask())
                    .build());
        }
        return out.build();
    }

    /** 459 查询分卷宗制书快照、未学技能书架、手艺熟练度与代打摊位配置（同时回账离线/跨线待结算口碑）。 */
    public GetStateOutcome getStateWithDrain(ScenePlayer player) {
        if (!player.clientRequestLedger().isValid()) {
            return new GetStateOutcome(GetSkillCraftingStateResponse.newBuilder()
                    .setErrorMessage(tip(kServiceUnavailable_VALUE)).build(), false);
        }
        boolean drained = proxyDirectory != null && proxyDirectory.drainPendingReputation(player);
        return new GetStateOutcome(GetSkillCraftingStateResponse.newBuilder()
                .setErrorMessage(tip(OK))
                .setState(buildStateSnapshot(player))
                .build(), drained);
    }

    public GetSkillCraftingStateResponse getState(ScenePlayer player) {
        return getStateWithDrain(player).response();
    }

    /** 573 宗师确认查阅离线/跨线代打营业战报（幂等清空 unread_proxy_digest_*，不重复扣费）。 */
    public AckOutcome ackProxyDigest(ScenePlayer player) {
        if (!player.clientRequestLedger().isValid()) {
            return new AckOutcome(AckCraftProxyDigestResponse.newBuilder()
                    .setErrorMessage(tip(kServiceUnavailable_VALUE)).build(), false);
        }
        int busy = checkWritable(player);
        if (busy != kSuccess_VALUE) {
            return new AckOutcome(AckCraftProxyDigestResponse.newBuilder()
                    .setErrorMessage(tip(busy))
                    .setState(buildStateSnapshot(player))
                    .build(), false);
        }
        boolean drained = proxyDirectory != null && proxyDirectory.drainPendingReputation(player);
        PlayerCraftState craft = player.craft().state();
        boolean hasUnread = craft.getUnreadProxyDigestOrders() != 0
                || craft.getUnreadProxyDigestSupreme() != 0
                || craft.getUnreadProxyDigestRare() != 0
                || craft.getUnreadProxyDigestNetGold() != 0L
                || !craft.getUnreadProxyDigestLastBuyer().isEmpty()
                || craft.getUnreadProxyDigestNewTitlesMask() != 0;
        if (hasUnread) {
            player.craft().replace(craft.toBuilder()
                    .setUnreadProxyDigestOrders(0)
                    .setUnreadProxyDigestSupreme(0)
                    .setUnreadProxyDigestRare(0)
                    .setUnreadProxyDigestNetGold(0L)
                    .clearUnreadProxyDigestLastBuyer()
                    .setUnreadProxyDigestNewTitlesMask(0)
                    .build());
        }
        return new AckOutcome(AckCraftProxyDigestResponse.newBuilder()
                .setErrorMessage(tip(OK))
                .setState(buildStateSnapshot(player))
                .build(), drained || hasUnread);
    }

    /** 460 拓印/定向制书（含巧匠/宗师额外返 2 张绑定残页、主城宗师原子代制与 client_request_id 幂等）。 */
    public CraftOutcome craftSkillBook(ScenePlayer player, CraftSkillBookRequest request, SceneWorld world, ProxyOrderReads reads) {
        long reqId = request.getClientRequestId();
        PlayerClientRequestLedger ledger = player.clientRequestLedger();
        if (!ledger.isValid()) {
            return new CraftOutcome(CraftSkillBookResponse.newBuilder()
                    .setErrorMessage(tip(kServiceUnavailable_VALUE)).setClientRequestId(reqId).build(), false, null);
        }
        if (reqId == 0L) {
            return failCraft(player, reqId, kInvalidParameter_VALUE);
        }
        ByteString fingerprint = PlayerClientRequestLedger.fingerprint(request.toBuilder().clearClientRequestId().build());
        var check = ledger.check(reqId, PlayerClientRequestLedger.KIND_SKILL_SCROLL_CRAFT, fingerprint);
        if (check.verdict() == Verdict.REPLAY) {
            ClientRequestRecordState first = check.record();
            return new CraftOutcome(CraftSkillBookResponse.newBuilder()
                    .setErrorMessage(tip(OK))
                    .setClientRequestId(reqId)
                    .setReplayed(true)
                    .setBonusFragmentsGranted(first.getScrollBonusFragments())
                    .setCraftedBook(receiptBook(player, first))
                    .setState(buildStateSnapshot(player))
                    .build(), false, null);
        }
        if (check.verdict() == Verdict.MISMATCH) {
            return failCraft(player, reqId, kInvalidParameter_VALUE);
        }

        int busy = checkWritable(player);
        if (busy != kSuccess_VALUE) {
            return failCraft(player, reqId, busy);
        }
        PlayerCraftState craft = player.craft().state();
        long revBefore = craft.getScrollCraftRevision();
        if (revBefore == -1L || ledger.nextSeq() == -1L) {
            return failCraft(player, reqId, kServiceUnavailable_VALUE);
        }
        if (request.getExpectedRevision() != revBefore) {
            return failCraft(player, reqId, kSkillCraftRevisionChanged_VALUE);
        }
        if (craft.getSkillBooksCount() >= MAX_SKILL_BOOKSHELF_SIZE) {
            return failCraft(player, reqId, kSkillBookshelfFull_VALUE);
        }
        SkillScrollCraftTable scroll = tables.scroll(request.getScrollId());
        if (scroll == null || scroll.getEnabled() == 0) {
            return failCraft(player, reqId, kSkillScrollInvalid_VALUE);
        }
        List<Integer> pool = tables.scrollSkillIds(scroll.getId());
        if (pool.isEmpty()) {
            return failCraft(player, reqId, kSkillScrollInvalid_VALUE);
        }

        CraftSkillBookRequest.CraftMode mode = request.getMode();
        int chosenSkillId;
        Map<Integer, Long> consumed = new LinkedHashMap<>();
        long baseGoldCost;
        if (mode == CraftSkillBookRequest.CraftMode.RANDOM_REGULAR) {
            if (scroll.getRarityTier() != 0 || request.getTargetSkillTableId() != 0) {
                return failCraft(player, reqId, kSkillScrollInvalid_VALUE);
            }
            chosenSkillId = pool.get(rollBelow(pool.size()));
            consumed.merge(scroll.getFragmentItemId(), Integer.toUnsignedLong(scroll.getRandomFragmentCount()), Long::sum);
            baseGoldCost = scroll.getRandomGoldCost();
        } else if (mode == CraftSkillBookRequest.CraftMode.TARGETED_REGULAR) {
            if (scroll.getRarityTier() != 0 || !pool.contains(request.getTargetSkillTableId())) {
                return failCraft(player, reqId, kSkillScrollInvalid_VALUE);
            }
            chosenSkillId = request.getTargetSkillTableId();
            consumed.merge(scroll.getFragmentItemId(), Integer.toUnsignedLong(scroll.getTargetedFragmentCount()), Long::sum);
            baseGoldCost = scroll.getTargetedGoldCost();
        } else if (mode == CraftSkillBookRequest.CraftMode.TARGETED_RARE) {
            if (scroll.getRarityTier() != 1 || !pool.contains(request.getTargetSkillTableId())) {
                return failCraft(player, reqId, kSkillScrollInvalid_VALUE);
            }
            chosenSkillId = request.getTargetSkillTableId();
            consumed.merge(scroll.getRareScrollItemId(), Integer.toUnsignedLong(scroll.getRareScrollCount()), Long::sum);
            consumed.merge(scroll.getRareInkItemId(), Integer.toUnsignedLong(scroll.getRareInkCount()), Long::sum);
            baseGoldCost = scroll.getRareGoldCost();
        } else {
            return failCraft(player, reqId, kInvalidParameter_VALUE);
        }

        // 主城宗师原子代制（宗师可以在别的节点、可以不在线；署名与档位取自摊位，95% 净银两走邮件出箱异步入账）。
        long proxyMasterId = request.getProxyMasterPlayerId();
        CraftProxyStallInfo stall = null;
        long proxyFeeGold = 0L;
        long proxyNetGold = 0L;
        int effectiveScrollTier = EquipCraftQualityRules.masteryTierForExp(craft.getScrollMasteryExp());
        if (proxyMasterId != 0L) {
            stall = proxyDirectory == null ? null
                    : proxyDirectory.resolve(player.playerId(), proxyMasterId, world.playerById(proxyMasterId), reads);
            if (stall == null || stall.getScrollMasteryTier() < EquipCraftQualityRules.MASTERY_MASTER
                    || !EquipCraftQualityRules.validProxyFee(stall.getProxyScrollFeeGold())) {
                return failCraft(player, reqId, kEquipProxyMasterUnavailable_VALUE);
            }
            proxyFeeGold = stall.getTeamFreeProxy() && reads.isTeammate(proxyMasterId) ? 0L : stall.getProxyScrollFeeGold();
            // 买家只同意付到下单时看到的报价：此刻更贵（宗师调了价、已经不同队）就不成交，更便宜照实际收。
            if (Long.compareUnsigned(proxyFeeGold, request.getMaxProxyFeeGold()) > 0) {
                return failCraft(player, reqId, kEquipProxyFeeChanged_VALUE);
            }
            proxyNetGold = EquipCraftQualityRules.proxyNetGold(proxyFeeGold);
            if (proxyNetGold > 0L && currency.isGloballyBlocked(Wallet.GOLD)) {
                return failCraft(player, reqId, kEquipProxyMasterUnavailable_VALUE);
            }
            effectiveScrollTier = EquipCraftQualityRules.MASTERY_MASTER;
        }

        // 防洗白硬隔离：代工费严格只扣流通银两，仅 TARGETED_RARE（产物必绑定）系统费允许优先扣绑定银两。
        boolean allowBindForBaseFee = mode == CraftSkillBookRequest.CraftMode.TARGETED_RARE;
        long strictGold = proxyFeeGold + (allowBindForBaseFee ? 0L : baseGoldCost);
        long preferBindGold = allowBindForBaseFee ? baseGoldCost : 0L;
        if ((strictGold > 0L || preferBindGold > 0L)
                && (strictGold < 0L || preferBindGold < 0L
                || !player.wallet().canAffordSplitGold(strictGold, preferBindGold))) {
            return failCraft(player, reqId, kSkillGoldNotEnough_VALUE);
        }

        Bag inventory = player.bags().bag(BagType.INVENTORY);
        for (Map.Entry<Integer, Long> entry : consumed.entrySet()) {
            int configId = entry.getKey();
            long needed = entry.getValue();
            if (needed <= 0L) {
                continue;
            }
            if (bags.tables().hasUnknownItemSchema(configId)) {
                return failCraft(player, reqId, kFeatureUnavailable_VALUE);
            }
            if (inventory.plainQuantity(configId) < needed) {
                return failCraft(player, reqId, inventory.total(configId) >= needed
                        ? kFeatureUnavailable_VALUE : kSkillCraftMaterialNotEnough_VALUE);
            }
        }

        MailOutboxEntryState proxyPayout = null;
        if (proxyNetGold > 0L) {
            proxyPayout = mailOutbox == null ? null : mailOutbox.prepareProxyFee(player, proxyMasterId, proxyNetGold, reqId);
            if (proxyPayout == null) {
                return failCraft(player, reqId, kServiceUnavailable_VALUE);
            }
        }

        CurrencyService.PreparedDeduction payment = null;
        if (strictGold > 0L || preferBindGold > 0L) {
            payment = currency.prepareSplitGoldDeduction(player, strictGold, preferBindGold);
            if (payment.tipId() != 0) {
                return failCraft(player, reqId, kSkillGoldNotEnough_VALUE);
            }
        }

        PlayerBags candidate = PlayerBags.restore(player.bags().toState());
        candidate.normalize(bags.tables());
        Bag candInv = candidate.bag(BagType.INVENTORY);
        List<Bag.Drawn> removed = new ArrayList<>();
        boolean consumedBound = false;
        // 常规卷宗可交易残页够就只耗可交易的：不让返还的少量绑定残页把一本可交易技能书染成绑定。
        boolean tradableOnly = mode != CraftSkillBookRequest.CraftMode.TARGETED_RARE
                && inventory.plainTradableQuantity(scroll.getFragmentItemId()) >= consumed.get(scroll.getFragmentItemId());
        for (Map.Entry<Integer, Long> entry : consumed.entrySet()) {
            if (entry.getValue() <= 0L) {
                continue;
            }
            Bag.DrainOutcome outcome = candInv.drainPlainExact(entry.getKey(), entry.getValue(), tradableOnly);
            removed.addAll(outcome.drawn());
            consumedBound |= outcome.consumedBound();
        }

        // 巧匠/宗师拓印常规书时按 5%/10% 概率返还 2 张绑定悟道残页（不提高稀世产出；包满静默跳过返页）。
        int bonusFragments = 0;
        List<Bag.Written> gained = List.of();
        if (scroll.getRarityTier() == 0) {
            int bonusRate = EquipCraftQualityRules.scrollBonusFragmentRateBps(effectiveScrollTier);
            if (bonusRate > 0 && rollBelow(10_000) < bonusRate) {
                Bag.AddResult bonusAdded = bags.prepareEquipmentGrant(player, candidate,
                        Map.of(scroll.getFragmentItemId(), (long) EquipCraftQualityRules.SCROLL_BONUS_FRAGMENTS_COUNT),
                        true);
                if (bonusAdded.ok()) {
                    bonusFragments = EquipCraftQualityRules.SCROLL_BONUS_FRAGMENTS_COUNT;
                    gained = bonusAdded.written();
                }
            }
        }

        long bookId = craft.getNextBookSeq() == 0L ? 1L : craft.getNextBookSeq();
        CraftedSkillBookEntryState.Builder newBook = CraftedSkillBookEntryState.newBuilder()
                .setBookId(bookId)
                .setSkillTableId(chosenSkillId)
                .setScrollId(scroll.getId())
                .setRarityTier(scroll.getRarityTier())
                // 防洗白硬隔离：稀世绝学产物强制仅自用绑定；常规书按实扣材料绑定性决定。
                .setBound(mode == CraftSkillBookRequest.CraftMode.TARGETED_RARE || consumedBound);
        if (effectiveScrollTier == EquipCraftQualityRules.MASTERY_MASTER) {
            newBook.setCrafterPlayerId(stall != null ? proxyMasterId : player.playerId())
                    .setCrafterTitleId(stall != null ? stall.getEquippedCraftTitleId() : EquipCraftQualityRules.activeCraftTitleId(craft))
                    .setCrafterName(stall != null ? stall.getMasterName() : player.name());
        }
        CraftedSkillBookEntryState builtBook = newBook.build();

        if (payment != null) {
            payment.commit(candidate, AssetAudit.Reason.SKILL_SCROLL_CRAFT, reqId,
                    proxyPayout == null ? "{\"operation\":\"skill_scroll_craft\"}"
                            : PaidTo.extra("skill_scroll_craft", proxyMasterId, proxyNetGold));
        } else {
            player.bags().commitPrepared(candidate);
        }
        if (proxyPayout != null) {
            // 95% 净银两写入买家同事务 PlayerState.mail_outbox，落盘确认后经 game-mail -> asset_op 异步入账。
            player.mailOutbox().append(proxyPayout);
        }
        ScenePlayer creditedProxyMaster = null;
        if (stall != null) {
            creditedProxyMaster = proxyDirectory.recordOrderReputation(
                    proxyMasterId,
                    0,
                    mode == CraftSkillBookRequest.CraftMode.TARGETED_RARE ? 1 : 0,
                    proxyNetGold,
                    player.name(),
                    world.playerById(proxyMasterId));
        }

        PlayerCraftState.Builder nextCraft = craft.toBuilder()
                .addSkillBooks(builtBook)
                .setNextBookSeq(bookId + 1L)
                .setScrollCraftRevision(revBefore + 1L);
        if (proxyMasterId == 0L) {
            if (craft.getScrollMasteryExp() != -1) {
                nextCraft.setScrollMasteryExp(craft.getScrollMasteryExp() + 1);
            }
            if (mode == CraftSkillBookRequest.CraftMode.TARGETED_RARE
                    && craft.getRareBooksCraftedCount() != -1) {
                nextCraft.setRareBooksCraftedCount(craft.getRareBooksCraftedCount() + 1);
            }
        }
        player.craft().replace(nextCraft.build());

        ledger.remember(ClientRequestRecordState.newBuilder()
                .setKey(reqId)
                .setKind(PlayerClientRequestLedger.KIND_SKILL_SCROLL_CRAFT)
                .setFingerprint(fingerprint)
                .setCraftedSkillBookId(bookId)
                .setCraftedSkillTableId(chosenSkillId)
                .setScrollCraftRevision(revBefore + 1L)
                .setScrollBonusFragments(bonusFragments));
        bags.auditEquipment(player, removed, gained, AssetAudit.Reason.SKILL_SCROLL_CRAFT, reqId,
                "{\"operation\":\"skill_scroll_craft\"}");

        return new CraftOutcome(CraftSkillBookResponse.newBuilder()
                .setErrorMessage(tip(OK))
                .setClientRequestId(reqId)
                .setCraftedBook(toProtoBook(builtBook))
                .setBonusFragmentsGranted(bonusFragments)
                .setState(buildStateSnapshot(player))
                .build(), true, creditedProxyMaster);
    }

    /** 461 研习未学技能书：永久解锁技能并给人物或宝宝直接获得 1 重，绝不顶掉任何已有技能。 */
    public LearnOutcome learnSkillBook(ScenePlayer player, LearnSkillBookRequest request) {
        long reqId = request.getClientRequestId();
        PlayerClientRequestLedger ledger = player.clientRequestLedger();
        if (!ledger.isValid()) {
            return new LearnOutcome(LearnSkillBookResponse.newBuilder()
                    .setErrorMessage(tip(kServiceUnavailable_VALUE)).setClientRequestId(reqId).build(), false, false, false);
        }
        if (reqId == 0L || request.getBookId() == 0L) {
            return failLearn(player, reqId, kInvalidParameter_VALUE);
        }
        ByteString fingerprint = PlayerClientRequestLedger.fingerprint(request.toBuilder().clearClientRequestId().build());
        var check = ledger.check(reqId, PlayerClientRequestLedger.KIND_LEARN_SKILL_BOOK, fingerprint);
        if (check.verdict() == Verdict.REPLAY) {
            return new LearnOutcome(LearnSkillBookResponse.newBuilder()
                    .setErrorMessage(tip(OK))
                    .setClientRequestId(reqId)
                    .setReplayed(true)
                    .setLearnedSkillTableId(check.record().getCraftedSkillTableId())
                    .setState(buildStateSnapshot(player))
                    .build(), false, false, false);
        }
        if (check.verdict() == Verdict.MISMATCH) {
            return failLearn(player, reqId, kInvalidParameter_VALUE);
        }

        int busy = checkWritable(player);
        if (busy != kSuccess_VALUE) {
            return failLearn(player, reqId, busy);
        }
        PlayerCraftState craft = player.craft().state();
        long revBefore = craft.getScrollCraftRevision();
        if (revBefore == -1L || ledger.nextSeq() == -1L) {
            return failLearn(player, reqId, kServiceUnavailable_VALUE);
        }
        if (request.getExpectedRevision() != revBefore) {
            return failLearn(player, reqId, kSkillCraftRevisionChanged_VALUE);
        }

        int bookIdx = findBookIndex(craft, request.getBookId());
        if (bookIdx < 0) {
            return failLearn(player, reqId, kSkillBookNotFound_VALUE);
        }
        int skillId = craft.getSkillBooks(bookIdx).getSkillTableId();
        SkillTable row = tables.skill(skillId);
        if (row == null || row.getSeasonId() != 0 || row.getBattleModel() != 1) {
            return failLearn(player, reqId, kInvalidTableId_VALUE);
        }

        int requiredMask = request.getPetId() == 0L ? 1 : 2;
        if ((row.getCasterMask() & requiredMask) == 0) {
            return failLearn(player, reqId, kSkillNotInClass_VALUE);
        }
        if (player.craft().isSkillBookUnlocked(skillId)) {
            return failLearn(player, reqId, kSkillAlreadyBookUnlocked_VALUE);
        }

        if (request.getPetId() != 0L) {
            if (pets == null) {
                return failLearn(player, reqId, kServiceUnavailable_VALUE);
            }
            int petErr = pets.checkCanUnlockSkillFromBook(player, request.getPetId());
            if (petErr != OK) {
                return failLearn(player, reqId, petErr);
            }
        }

        PlayerCraftState.Builder nextCraft = removeBookAt(craft, bookIdx)
                .addBookUnlockedSkillIds(skillId)
                .setScrollCraftRevision(revBefore + 1L);
        player.craft().replace(nextCraft.build());

        boolean pushPanel = false;
        boolean pushPets = false;
        if (request.getPetId() == 0L) {
            if (player.learnedSkills().rank(skillId) == 0) {
                player.learnedSkills().setRank(skillId, 1);
                com.game.scene.skill.SkillLoadoutRules.tryAutoSlotNewlyLearned(
                        player.skillCatalog(), player.learnedSkills(), row);
            }
            if (ClassSkillCatalog.passive(row)) {
                attributes.skillsChanged(player);
                pushPanel = true;
            }
        } else {
            pets.unlockSkillFromBook(player, request.getPetId(), skillId);
            pushPets = true;
        }

        ledger.remember(ClientRequestRecordState.newBuilder()
                .setKey(reqId)
                .setKind(PlayerClientRequestLedger.KIND_LEARN_SKILL_BOOK)
                .setFingerprint(fingerprint)
                .setCraftedSkillBookId(request.getBookId())
                .setCraftedSkillTableId(skillId)
                .setScrollCraftRevision(revBefore + 1L));

        return new LearnOutcome(LearnSkillBookResponse.newBuilder()
                .setErrorMessage(tip(OK))
                .setClientRequestId(reqId)
                .setLearnedSkillTableId(skillId)
                .setState(buildStateSnapshot(player))
                .build(), true, pushPanel, pushPets);
    }

    /** 462 拆解多余未学常规技能书：固定返还 80%（16 张）悟道残页，严格保持原书绑定性防洗白。 */
    public DismantleOutcome dismantleSkillBook(ScenePlayer player, DismantleSkillBookRequest request) {
        long reqId = request.getClientRequestId();
        PlayerClientRequestLedger ledger = player.clientRequestLedger();
        if (!ledger.isValid()) {
            return new DismantleOutcome(DismantleSkillBookResponse.newBuilder()
                    .setErrorMessage(tip(kServiceUnavailable_VALUE)).setClientRequestId(reqId).build(), false);
        }
        if (reqId == 0L || request.getBookId() == 0L) {
            return failDismantle(player, reqId, kInvalidParameter_VALUE);
        }
        ByteString fingerprint = PlayerClientRequestLedger.fingerprint(request.toBuilder().clearClientRequestId().build());
        var check = ledger.check(reqId, PlayerClientRequestLedger.KIND_DISMANTLE_SKILL_BOOK, fingerprint);
        if (check.verdict() == Verdict.REPLAY) {
            return new DismantleOutcome(DismantleSkillBookResponse.newBuilder()
                    .setErrorMessage(tip(OK))
                    .setClientRequestId(reqId)
                    .setReplayed(true)
                    .setRefundedFragments(check.record().getScrollBonusFragments())
                    .setState(buildStateSnapshot(player))
                    .build(), false);
        }
        if (check.verdict() == Verdict.MISMATCH) {
            return failDismantle(player, reqId, kInvalidParameter_VALUE);
        }

        int busy = checkWritable(player);
        if (busy != kSuccess_VALUE) {
            return failDismantle(player, reqId, busy);
        }
        PlayerCraftState craft = player.craft().state();
        long revBefore = craft.getScrollCraftRevision();
        if (revBefore == -1L || ledger.nextSeq() == -1L) {
            return failDismantle(player, reqId, kServiceUnavailable_VALUE);
        }
        if (request.getExpectedRevision() != revBefore) {
            return failDismantle(player, reqId, kSkillCraftRevisionChanged_VALUE);
        }

        int bookIdx = findBookIndex(craft, request.getBookId());
        if (bookIdx < 0) {
            return failDismantle(player, reqId, kSkillBookNotFound_VALUE);
        }
        CraftedSkillBookEntryState book = craft.getSkillBooks(bookIdx);
        if (book.getRarityTier() != 0) {
            return failDismantle(player, reqId, kSkillBookNotDismantlable_VALUE);
        }
        SkillScrollCraftTable scroll = tables.scroll(book.getScrollId());
        if (scroll == null || scroll.getDismantleFragmentCount() == 0
                || !tables.validStackableMaterial(scroll.getFragmentItemId(), scroll.getDismantleFragmentCount())) {
            return failDismantle(player, reqId, kSkillBookNotDismantlable_VALUE);
        }

        PlayerBags candidate = PlayerBags.restore(player.bags().toState());
        candidate.normalize(bags.tables());
        Bag.AddResult added = bags.prepareEquipmentGrant(player, candidate,
                Map.of(scroll.getFragmentItemId(), Integer.toUnsignedLong(scroll.getDismantleFragmentCount())),
                book.getBound());
        if (!added.ok()) {
            return failDismantle(player, reqId, added.tip());
        }

        player.bags().commitPrepared(candidate);
        player.craft().replace(removeBookAt(craft, bookIdx)
                .setScrollCraftRevision(revBefore + 1L)
                .build());
        ledger.remember(ClientRequestRecordState.newBuilder()
                .setKey(reqId)
                .setKind(PlayerClientRequestLedger.KIND_DISMANTLE_SKILL_BOOK)
                .setFingerprint(fingerprint)
                .setCraftedSkillBookId(book.getBookId())
                .setCraftedSkillTableId(book.getSkillTableId())
                .setScrollCraftRevision(revBefore + 1L)
                .setScrollBonusFragments(scroll.getDismantleFragmentCount()));
        bags.auditEquipment(player, List.of(), added.written(), AssetAudit.Reason.SKILL_SCROLL_CRAFT, reqId,
                "{\"operation\":\"skill_book_dismantle\"}");

        return new DismantleOutcome(DismantleSkillBookResponse.newBuilder()
                .setErrorMessage(tip(OK))
                .setClientRequestId(reqId)
                .setRefundedFragments(scroll.getDismantleFragmentCount())
                .setState(buildStateSnapshot(player))
                .build(), true);
    }

    /** 543 封卷：书架上没绑定的常规技能书装进一件可交易的封卷道籍。 */
    public ShelfOutcome<SealSkillBookResponse> sealSkillBook(ScenePlayer player, SealSkillBookRequest request) {
        SealSkillBookResponse.Builder out = SealSkillBookResponse.newBuilder().setClientRequestId(request.getClientRequestId());
        if (!player.clientRequestLedger().isValid()) {
            return new ShelfOutcome<>(out.setErrorMessage(tip(kServiceUnavailable_VALUE)).build(), false);
        }
        int result = seal(player, request, out);
        return new ShelfOutcome<>(out.setErrorMessage(answerTip(result)).setState(buildStateSnapshot(player)).build(),
                result == kSuccess_VALUE && !out.getReplayed());
    }

    private int seal(ScenePlayer player, SealSkillBookRequest request, SealSkillBookResponse.Builder out) {
        ClientRequestRecordState.Builder receipt = receipt(request.getClientRequestId(),
                PlayerClientRequestLedger.KIND_SEAL_SKILL_BOOK, request.toBuilder().clearClientRequestId().build());
        ShelfGate gate = shelfGate(player, receipt, request.getBookId() != 0L, request.getExpectedRevision());
        if (gate.replay() != null) {
            out.setReplayed(true).setItemId(gate.replay().getSealedBookItemId())
                    .setSkillTableId(gate.replay().getCraftedSkillTableId());
        }
        if (gate.tip() != kSuccess_VALUE || gate.replay() != null) {
            return gate.tip();
        }
        PlayerCraftState craft = player.craft().state();
        int bookIdx = findBookIndex(craft, request.getBookId());
        if (bookIdx < 0) {
            return kSkillBookNotFound_VALUE;
        }
        CraftedSkillBookEntryState book = craft.getSkillBooks(bookIdx);
        // 防洗白硬隔离：绑定书与稀世绝学不许封卷流通。
        if (book.getBound() || book.getRarityTier() != 0 || tables.skill(book.getSkillTableId()) == null) {
            return kInvalidParameter_VALUE;
        }
        int sealedConfigId = EquipCraftQualityRules.SEALED_SKILL_BOOK_CONFIG_ID;
        ItemTable sealedRow = tables.item(sealedConfigId);
        if (sealedRow == null || sealedRow.getMaxStackSize() != 1 || sealedRow.getEquipKind() != 0) {
            return kInvalidTableData_VALUE;
        }

        PlayerBags candidate = candidateBags(player);
        Bag.AddResult added = bags.prepareEquipmentGrant(player, candidate, Map.of(sealedConfigId, 1L));
        if (!added.ok()) {
            return added.tip();
        }
        long itemId = added.written().getFirst().guids().getFirst();
        candidate.bag(BagType.INVENTORY).item(itemId).sealedSkillBook(SealedSkillBookState.newBuilder()
                .setSkillTableId(book.getSkillTableId())
                .setScrollId(book.getScrollId())
                .setCrafterName(book.getCrafterName())
                .setCrafterPlayerId(book.getCrafterPlayerId())
                .setCrafterTitleId(book.getCrafterTitleId())
                .build());
        receipt.setCraftedSkillBookId(book.getBookId())
                .setCraftedSkillTableId(book.getSkillTableId())
                .setSealedBookItemId(itemId);
        commitShelf(player, candidate, removeBookAt(craft, bookIdx), receipt, List.of(), added.written(), "skill_book_seal");
        out.setItemId(itemId).setSkillTableId(book.getSkillTableId());
        return kSuccess_VALUE;
    }

    /** 544 开卷：封卷道籍拆回书架，成为一本未学技能书；署名与绑定性随书。 */
    public ShelfOutcome<UnsealSkillBookResponse> unsealSkillBook(ScenePlayer player, UnsealSkillBookRequest request) {
        UnsealSkillBookResponse.Builder out = UnsealSkillBookResponse.newBuilder().setClientRequestId(request.getClientRequestId());
        if (!player.clientRequestLedger().isValid()) {
            return new ShelfOutcome<>(out.setErrorMessage(tip(kServiceUnavailable_VALUE)).build(), false);
        }
        int result = unseal(player, request, out);
        return new ShelfOutcome<>(out.setErrorMessage(answerTip(result)).setState(buildStateSnapshot(player)).build(),
                result == kSuccess_VALUE && !out.getReplayed());
    }

    private int unseal(ScenePlayer player, UnsealSkillBookRequest request, UnsealSkillBookResponse.Builder out) {
        ClientRequestRecordState.Builder receipt = receipt(request.getClientRequestId(),
                PlayerClientRequestLedger.KIND_UNSEAL_SKILL_BOOK, request.toBuilder().clearClientRequestId().build());
        ShelfGate gate = shelfGate(player, receipt, request.getItemId() != 0L, request.getExpectedRevision());
        if (gate.replay() != null) {
            out.setReplayed(true).setUnsealedBook(receiptBook(player, gate.replay()));
        }
        if (gate.tip() != kSuccess_VALUE || gate.replay() != null) {
            return gate.tip();
        }
        PlayerCraftState craft = player.craft().state();
        Bag inventory = player.bags().bag(BagType.INVENTORY);
        BagItem item = inventory.item(request.getItemId());
        if (item == null) {
            return kSkillBookNotFound_VALUE;
        }
        SealedSkillBookState sealed = item.sealedSkillBook();
        if (item.configId() != EquipCraftQualityRules.SEALED_SKILL_BOOK_CONFIG_ID || item.size() != 1 || sealed == null
                || sealed.getRarityTier() != 0 || tables.skill(sealed.getSkillTableId()) == null) {
            return kInvalidParameter_VALUE;
        }
        if (inventory.total(item.configId()) <= player.battleReservations().totalReserved(item.configId())) {
            return kFeatureUnavailable_VALUE;
        }
        // 书架满了不开卷，道籍留在背包里。
        if (craft.getSkillBooksCount() >= MAX_SKILL_BOOKSHELF_SIZE) {
            return kSkillBookshelfFull_VALUE;
        }

        long bookId = craft.getNextBookSeq() == 0L ? 1L : craft.getNextBookSeq();
        CraftedSkillBookEntryState book = CraftedSkillBookEntryState.newBuilder()
                .setBookId(bookId)
                .setSkillTableId(sealed.getSkillTableId())
                .setScrollId(sealed.getScrollId())
                .setBound(item.bound())
                .setCrafterName(sealed.getCrafterName())
                .setCrafterPlayerId(sealed.getCrafterPlayerId())
                .setCrafterTitleId(sealed.getCrafterTitleId())
                .build();
        PlayerBags candidate = candidateBags(player);
        candidate.bag(BagType.INVENTORY).takeInstance(item.guid());
        receipt.setCraftedSkillBookId(bookId)
                .setCraftedSkillTableId(sealed.getSkillTableId())
                .setSealedBookItemId(item.guid());
        commitShelf(player, candidate, craft.toBuilder().addSkillBooks(book).setNextBookSeq(bookId + 1L), receipt,
                List.of(new Bag.Drawn(item.guid(), item.configId(), 1L)), List.of(), "skill_book_unseal");
        out.setUnsealedBook(toProtoBook(book));
        return kSuccess_VALUE;
    }

    /** 558 领取卷宗收集里程碑：小成 20 张、圆满 40 张绑定残页，每卷每档终身一次。 */
    public ShelfOutcome<ClaimScrollCollectionMilestoneResponse> claimScrollMilestone(
            ScenePlayer player, ClaimScrollCollectionMilestoneRequest request) {
        ClaimScrollCollectionMilestoneResponse.Builder out = ClaimScrollCollectionMilestoneResponse.newBuilder()
                .setClientRequestId(request.getClientRequestId());
        if (!player.clientRequestLedger().isValid()) {
            return new ShelfOutcome<>(out.setErrorMessage(tip(kServiceUnavailable_VALUE)).build(), false);
        }
        int result = claimMilestone(player, request, out);
        return new ShelfOutcome<>(out.setErrorMessage(answerTip(result)).setState(buildStateSnapshot(player)).build(),
                result == kSuccess_VALUE && !out.getReplayed());
    }

    private int claimMilestone(ScenePlayer player, ClaimScrollCollectionMilestoneRequest request,
                               ClaimScrollCollectionMilestoneResponse.Builder out) {
        boolean half = request.getMilestoneTier() == EquipCraftQualityRules.SCROLL_MILESTONE_HALF_TIER;
        ClientRequestRecordState.Builder receipt = receipt(request.getClientRequestId(),
                PlayerClientRequestLedger.KIND_CLAIM_SCROLL_MILESTONE, request.toBuilder().clearClientRequestId().build());
        ShelfGate gate = shelfGate(player, receipt, request.getScrollId() != 0
                        && (half || request.getMilestoneTier() == EquipCraftQualityRules.SCROLL_MILESTONE_FULL_TIER),
                request.getExpectedRevision());
        if (gate.replay() != null) {
            out.setReplayed(true).setRewardedFragments(gate.replay().getScrollBonusFragments());
        }
        if (gate.tip() != kSuccess_VALUE || gate.replay() != null) {
            return gate.tip();
        }
        SkillScrollCraftTable scroll = tables.scroll(request.getScrollId());
        List<Integer> skillIds = tables.scrollSkillIds(request.getScrollId());
        if (scroll == null || scroll.getEnabled() == 0 || skillIds.isEmpty()) {
            return kSkillScrollInvalid_VALUE;
        }
        long unlocked = skillIds.stream().filter(player.craft()::isSkillBookUnlocked).count();
        PlayerCraftState craft = player.craft().state();
        BitSet claimed = BitSet.valueOf(craft.getClaimedScrollMilestoneBits().toByteArray());
        int bit = EquipCraftQualityRules.scrollMilestoneBitIndex(scroll.getId(), request.getMilestoneTier());
        if (unlocked < (half ? (skillIds.size() + 1) / 2 : skillIds.size()) || claimed.get(bit)) {
            return kInvalidParameter_VALUE;
        }
        int reward = half ? EquipCraftQualityRules.SCROLL_MILESTONE_HALF_REWARD_FRAGMENTS
                : EquipCraftQualityRules.SCROLL_MILESTONE_FULL_REWARD_FRAGMENTS;
        // 稀世卷宗的配方不用残页，表里没填时发通用残页。
        int fragmentId = scroll.getFragmentItemId() != 0 ? scroll.getFragmentItemId()
                : EquipCraftQualityRules.SCROLL_FRAGMENT_CONFIG_ID;
        if (!tables.validStackableMaterial(fragmentId, reward)) {
            return kInvalidTableData_VALUE;
        }
        PlayerBags candidate = candidateBags(player);
        Bag.AddResult added = bags.prepareEquipmentGrant(player, candidate, Map.of(fragmentId, (long) reward), true);
        if (!added.ok()) {
            return added.tip();
        }
        claimed.set(bit);
        commitShelf(player, candidate, craft.toBuilder().setClaimedScrollMilestoneBits(ByteString.copyFrom(claimed.toByteArray())),
                receipt.setScrollBonusFragments(reward), List.of(), added.written(), "claim_scroll_milestone");
        out.setRewardedFragments(reward);
        return kSuccess_VALUE;
    }

    /** 559 批量拆页：1–20 本常规技能书一次拆完，全成或全不成；与单本拆页（462）不同，返还一律绑定。 */
    public ShelfOutcome<BatchDismantleSkillBooksResponse> batchDismantleSkillBooks(
            ScenePlayer player, BatchDismantleSkillBooksRequest request) {
        BatchDismantleSkillBooksResponse.Builder out = BatchDismantleSkillBooksResponse.newBuilder()
                .setClientRequestId(request.getClientRequestId());
        if (!player.clientRequestLedger().isValid()) {
            return new ShelfOutcome<>(out.setErrorMessage(tip(kServiceUnavailable_VALUE)).build(), false);
        }
        int result = batchDismantle(player, request, out);
        return new ShelfOutcome<>(out.setErrorMessage(answerTip(result)).setState(buildStateSnapshot(player)).build(),
                result == kSuccess_VALUE && !out.getReplayed());
    }

    private int batchDismantle(ScenePlayer player, BatchDismantleSkillBooksRequest request,
                               BatchDismantleSkillBooksResponse.Builder out) {
        ClientRequestRecordState.Builder receipt = receipt(request.getClientRequestId(),
                PlayerClientRequestLedger.KIND_BATCH_DISMANTLE_SKILL_BOOKS, request.toBuilder().clearClientRequestId().build());
        ShelfGate gate = shelfGate(player, receipt, request.getBookIdsCount() > 0
                && request.getBookIdsCount() <= EquipCraftQualityRules.MAX_BATCH_DISMANTLE_COUNT, request.getExpectedRevision());
        if (gate.replay() != null) {
            // 回执没有单独的本数字段，本数记在 crafted_skill_table_id 里（同基线）。
            out.setReplayed(true).setDismantledCount(gate.replay().getCraftedSkillTableId())
                    .setRefundedFragments(gate.replay().getScrollBonusFragments());
        }
        if (gate.tip() != kSuccess_VALUE || gate.replay() != null) {
            return gate.tip();
        }
        PlayerCraftState craft = player.craft().state();
        Set<Long> bookIds = new HashSet<>();
        Map<Integer, Long> refunds = new HashMap<>();
        int totalRefund = 0;
        for (long bookId : request.getBookIdsList()) {
            if (bookId == 0L || !bookIds.add(bookId)) {
                return kInvalidParameter_VALUE;
            }
            CraftedSkillBookEntryState book = findBook(craft, bookId);
            if (book == null) {
                return kSkillBookNotFound_VALUE;
            }
            SkillScrollCraftTable scroll = tables.scroll(book.getScrollId());
            if (book.getRarityTier() != 0 || scroll == null
                    || !tables.validStackableMaterial(scroll.getFragmentItemId(), scroll.getDismantleFragmentCount())) {
                return kSkillBookNotDismantlable_VALUE;
            }
            refunds.merge(scroll.getFragmentItemId(), Integer.toUnsignedLong(scroll.getDismantleFragmentCount()), Long::sum);
            totalRefund += scroll.getDismantleFragmentCount();
        }
        PlayerBags candidate = candidateBags(player);
        Bag.AddResult added = bags.prepareEquipmentGrant(player, candidate, refunds, true);
        if (!added.ok()) {
            return added.tip();
        }
        PlayerCraftState.Builder nextCraft = craft.toBuilder().clearSkillBooks();
        craft.getSkillBooksList().stream().filter(book -> !bookIds.contains(book.getBookId())).forEach(nextCraft::addSkillBooks);
        commitShelf(player, candidate, nextCraft,
                receipt.setCraftedSkillTableId(bookIds.size()).setScrollBonusFragments(totalRefund),
                List.of(), added.written(), "batch_dismantle_skill_books");
        out.setDismantledCount(bookIds.size()).setRefundedFragments(totalRefund);
        return kSuccess_VALUE;
    }

    /** 463 宗师开启/关闭主城原子代打摊位（铸器/制卷至少一项满宗师 >=60 熟练度，手工费 50..100 银两；支持招牌与已解锁雅号）。 */
    public StallOutcome setProxyStall(ScenePlayer player, SetCraftProxyStallRequest request) {
        if (!player.clientRequestLedger().isValid()) {
            return new StallOutcome(SetCraftProxyStallResponse.newBuilder()
                    .setErrorMessage(tip(kServiceUnavailable_VALUE)).build(), false);
        }
        int busy = checkWritable(player);
        if (busy != kSuccess_VALUE) {
            return failStall(player, busy);
        }
        boolean drained = proxyDirectory != null && proxyDirectory.drainPendingReputation(player);
        PlayerCraftState craft = player.craft().state();
        int showcaseTag = request.getMasterShowcaseTag();
        if (Integer.compareUnsigned(showcaseTag, EquipCraftQualityRules.MAX_MASTER_SHOWCASE_TAG) > 0) {
            return failStall(player, kInvalidParameter_VALUE, drained);
        }
        int craftTitleId = request.getEquippedCraftTitleId();
        if (craftTitleId != 0 && !EquipCraftQualityRules.isCraftTitleUnlocked(
                craftTitleId, craft.getForgeMasteryExp(), craft.getScrollMasteryExp(),
                craft.getSupremeForgedCount(), craft.getRareBooksCraftedCount(),
                craft.getProxyOrdersCompleted())) {
            return failStall(player, kInvalidParameter_VALUE, drained);
        }
        boolean forgeMaster = EquipCraftQualityRules.masteryTierForExp(craft.getForgeMasteryExp())
                >= EquipCraftQualityRules.MASTERY_MASTER;
        boolean scrollMaster = EquipCraftQualityRules.masteryTierForExp(craft.getScrollMasteryExp())
                >= EquipCraftQualityRules.MASTERY_MASTER;
        if (!request.getOpen()) {
            PlayerCraftState.Builder closed = craft.toBuilder().setProxyStallOpen(false);
            if (forgeMaster || scrollMaster) {
                closed.setMasterShowcaseTag(showcaseTag)
                        .setEquippedCraftTitleId(craftTitleId)
                        .setTeamFreeProxy(request.getTeamFreeProxy());
            }
            player.craft().replace(closed.build());
            if (proxyDirectory != null) {
                proxyDirectory.syncPlayer(player);
            }
            return new StallOutcome(SetCraftProxyStallResponse.newBuilder()
                    .setErrorMessage(tip(OK)).setState(buildStateSnapshot(player)).build(), true);
        }

        if (!forgeMaster && !scrollMaster) {
            return failStall(player, kSkillProxyStallRequiresMaster_VALUE, drained);
        }
        if (forgeMaster && !EquipCraftQualityRules.validProxyFee(request.getProxyForgeFeeGold())) {
            return failStall(player, kSkillProxyFeeInvalid_VALUE, drained);
        }
        if (!forgeMaster && request.getProxyForgeFeeGold() != 0L
                && !EquipCraftQualityRules.validProxyFee(request.getProxyForgeFeeGold())) {
            return failStall(player, kSkillProxyFeeInvalid_VALUE, drained);
        }
        if (scrollMaster && !EquipCraftQualityRules.validProxyFee(request.getProxyScrollFeeGold())) {
            return failStall(player, kSkillProxyFeeInvalid_VALUE, drained);
        }
        if (!scrollMaster && request.getProxyScrollFeeGold() != 0L
                && !EquipCraftQualityRules.validProxyFee(request.getProxyScrollFeeGold())) {
            return failStall(player, kSkillProxyFeeInvalid_VALUE, drained);
        }

        player.craft().replace(craft.toBuilder()
                .setProxyStallOpen(true)
                .setProxyForgeFeeGold(forgeMaster ? request.getProxyForgeFeeGold() : 0L)
                .setProxyScrollFeeGold(scrollMaster ? request.getProxyScrollFeeGold() : 0L)
                .setMasterShowcaseTag(showcaseTag)
                .setEquippedCraftTitleId(craftTitleId)
                .setTeamFreeProxy(request.getTeamFreeProxy())
                .build());
        if (proxyDirectory != null) {
            // 不等目录确认就回包：没写成由刷新周期重发，别的节点的买家下单时现读目录（mmorpg craft-proxy 设计 §8.4）。
            proxyDirectory.syncPlayer(player);
        }
        return new StallOutcome(SetCraftProxyStallResponse.newBuilder()
                .setErrorMessage(tip(OK)).setState(buildStateSnapshot(player)).build(), true);
    }

    /** 464 查询同区跨节点/离线营业中的宗师原子代打摊位列表（按玩家 ID 无符号升序）。 */
    public ListCraftProxyStallsResponse listProxyStalls(SceneWorld world, ProxyOrderReads reads) {
        ListCraftProxyStallsResponse.Builder out = ListCraftProxyStallsResponse.newBuilder().setErrorMessage(tip(OK));
        if (proxyDirectory != null) {
            out.addAllStalls(proxyDirectory.listStalls(world.playersSnapshot(), reads));
        }
        return out.build();
    }

    // ------------------------------------------------------------------ 内部辅助

    private static int findBookIndex(PlayerCraftState craft, long bookId) {
        for (int i = 0; i < craft.getSkillBooksCount(); i++) {
            if (craft.getSkillBooks(i).getBookId() == bookId) {
                return i;
            }
        }
        return -1;
    }

    private static CraftedSkillBookEntryState findBook(PlayerCraftState craft, long bookId) {
        int idx = findBookIndex(craft, bookId);
        return idx < 0 ? null : craft.getSkillBooks(idx);
    }

    private static PlayerCraftState.Builder removeBookAt(PlayerCraftState craft, int idx) {
        return craft.toBuilder().removeSkillBooks(idx);
    }

    /** 回放时给客户端看的书：还在书架上就给整本，已经学掉或拆掉就只给编号与技能号。 */
    private static CraftedSkillBookEntry receiptBook(ScenePlayer player, ClientRequestRecordState receipt) {
        CraftedSkillBookEntryState book = findBook(player.craft().state(), receipt.getCraftedSkillBookId());
        return book != null ? toProtoBook(book) : CraftedSkillBookEntry.newBuilder()
                .setBookId(receipt.getCraftedSkillBookId())
                .setSkillTableId(receipt.getCraftedSkillTableId())
                .build();
    }

    private static TipInfoMessage answerTip(int result) {
        return tip(result == kSuccess_VALUE ? OK : result);
    }

    private static ClientRequestRecordState.Builder receipt(long reqId, int kind, Message requestWithoutId) {
        return ClientRequestRecordState.newBuilder().setKey(reqId).setKind(kind)
                .setFingerprint(PlayerClientRequestLedger.fingerprint(requestWithoutId));
    }

    /** 543 / 544 / 558 / 559 共用的闸，次序同 460–462：参数 → 重发 → 可写 → 版本用尽 → 版本不符。 */
    private ShelfGate shelfGate(ScenePlayer player, ClientRequestRecordState.Builder receipt, boolean wellFormed,
                                long expectedRevision) {
        if (receipt.getKey() == 0L || !wellFormed) {
            return new ShelfGate(kInvalidParameter_VALUE, null);
        }
        PlayerClientRequestLedger ledger = player.clientRequestLedger();
        var check = ledger.check(receipt.getKey(), receipt.getKind(), receipt.getFingerprint());
        if (check.verdict() == Verdict.REPLAY) {
            return new ShelfGate(kSuccess_VALUE, check.record());
        }
        if (check.verdict() == Verdict.MISMATCH) {
            return new ShelfGate(kInvalidParameter_VALUE, null);
        }
        int busy = checkWritable(player);
        if (busy != kSuccess_VALUE) {
            return new ShelfGate(busy, null);
        }
        PlayerCraftState craft = player.craft().state();
        if (craft.getScrollCraftRevision() == -1L || craft.getNextBookSeq() == -1L || ledger.nextSeq() == -1L) {
            return new ShelfGate(kServiceUnavailable_VALUE, null);
        }
        return new ShelfGate(expectedRevision == craft.getScrollCraftRevision()
                ? kSuccess_VALUE : kSkillCraftRevisionChanged_VALUE, null);
    }

    private PlayerBags candidateBags(ScenePlayer player) {
        PlayerBags candidate = PlayerBags.restore(player.bags().toState());
        candidate.normalize(bags.tables());
        return candidate;
    }

    /** 背包候选、书架（版本 +1）与回执一起提交，再记流水。 */
    private void commitShelf(ScenePlayer player, PlayerBags candidate, PlayerCraftState.Builder nextCraft,
                             ClientRequestRecordState.Builder receipt, List<Bag.Drawn> removed, List<Bag.Written> gained,
                             String operation) {
        long revision = nextCraft.getScrollCraftRevision() + 1L;
        player.bags().commitPrepared(candidate);
        player.craft().replace(nextCraft.setScrollCraftRevision(revision).build());
        player.clientRequestLedger().remember(receipt.setScrollCraftRevision(revision));
        bags.auditEquipment(player, removed, gained, AssetAudit.Reason.SKILL_SCROLL_CRAFT, receipt.getKey(),
                "{\"operation\":\"" + operation + "\"}");
    }

    private CraftOutcome failCraft(ScenePlayer player, long reqId, int tipId) {
        return new CraftOutcome(CraftSkillBookResponse.newBuilder()
                .setErrorMessage(tip(tipId))
                .setClientRequestId(reqId)
                .setState(buildStateSnapshot(player))
                .build(), false, null);
    }

    private LearnOutcome failLearn(ScenePlayer player, long reqId, int tipId) {
        return new LearnOutcome(LearnSkillBookResponse.newBuilder()
                .setErrorMessage(tip(tipId))
                .setClientRequestId(reqId)
                .setState(buildStateSnapshot(player))
                .build(), false, false, false);
    }

    private DismantleOutcome failDismantle(ScenePlayer player, long reqId, int tipId) {
        return new DismantleOutcome(DismantleSkillBookResponse.newBuilder()
                .setErrorMessage(tip(tipId))
                .setClientRequestId(reqId)
                .setState(buildStateSnapshot(player))
                .build(), false);
    }

    private StallOutcome failStall(ScenePlayer player, int tipId) {
        return failStall(player, tipId, false);
    }

    private StallOutcome failStall(ScenePlayer player, int tipId, boolean mutated) {
        return new StallOutcome(SetCraftProxyStallResponse.newBuilder()
                .setErrorMessage(tip(tipId))
                .setState(buildStateSnapshot(player))
                .build(), mutated);
    }
}
