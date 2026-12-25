package com.game.scene.craft;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.player.store.state.CraftedSkillBookEntryState;
import com.game.player.store.state.PlayerCraftState;
import com.game.player.store.state.SealedSkillBookState;
import com.game.proto.BagItemInfo;
import com.game.proto.BatchDismantleSkillBooksRequest;
import com.game.proto.BatchDismantleSkillBooksResponse;
import com.game.proto.ClaimScrollCollectionMilestoneRequest;
import com.game.proto.ClaimScrollCollectionMilestoneResponse;
import com.game.proto.CraftedSkillBookEntry;
import com.game.proto.DismantleSkillBookRequest;
import com.game.proto.DismantleSkillBookResponse;
import com.game.proto.GetBagRequest;
import com.game.proto.GetBagResponse;
import com.game.proto.SealSkillBookRequest;
import com.game.proto.SealSkillBookResponse;
import com.game.proto.UnsealSkillBookRequest;
import com.game.proto.UnsealSkillBookResponse;
import com.game.scene.audit.AssetAudit.Reason;
import com.game.scene.battle.BattleFixture;
import com.game.scene.equip.EquipCraftQualityRules;
import com.game.scene.player.Bag;
import com.game.scene.player.BagItem;
import com.game.scene.player.BagType;
import com.game.scene.player.PlayerBags;
import com.game.scene.testing.Contracts;
import com.game.scene.world.ScenePlayer;
import com.game.table.CommonErrorTip.common_error;
import com.game.table.SkillErrorTip.skill_error;
import com.game.table.SkillScrollCraftTable;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import com.google.protobuf.Parser;
import java.util.BitSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.LongStream;
import org.junit.jupiter.api.Test;

/** 书架四个接口：封卷 / 开卷（543 / 544）、收集里程碑（558）、批量拆页（559）；对照 mmorpg {@code player_craft.cpp} 的同名处理。 */
class SkillBookShelfTest {

    private static final String BAG = "SceneBagClientPlayer";
    private static final String SKILL = "SceneSkillClientPlayer";
    private static final int SEALED = EquipCraftQualityRules.SEALED_SKILL_BOOK_CONFIG_ID;
    private static final int INVALID = common_error.kInvalidParameter_VALUE;

    private final BattleFixture f = new BattleFixture();
    private final ScenePlayer player = f.enter(11, 6201);
    private final SkillScrollCraftTable scroll = f.skillCraftTables.enabledScrolls().stream()
            .filter(s -> s.getRarityTier() == 0).findFirst().orElseThrow();
    private final List<Integer> skillIds = f.skillCraftTables.scrollSkillIds(scroll.getId());
    private long clientRequestIds = 100;

    @Test
    void 封卷再开卷_署名跟着书走_绑定性随道籍_腾位只在开卷时通知() {
        AtomicInteger wakeups = new AtomicInteger();
        f.bags.withOnInventorySpaceFreed(p -> wakeups.incrementAndGet());
        shelve(book(7).setCrafterName("匠人甲").setCrafterPlayerId(88).setCrafterTitleId(2));

        f.audit.items.clear();
        SealSkillBookRequest seal = sealRequest(7);
        SealSkillBookResponse sealed = call(SKILL, "SealSkillBook", seal, SealSkillBookResponse.parser());
        assertThat(sealed.getErrorMessage().getId()).isZero();
        assertThat(sealed.getSkillTableId()).isEqualTo(skillIds.getFirst());
        assertThat(sealed.getState().getSkillBooksCount()).isZero();
        assertThat(sealed.getState().getScrollCraftRevision()).isEqualTo(1);
        BagItem item = inventory().item(sealed.getItemId());
        assertThat(item.configId()).isEqualTo(SEALED);
        assertThat(item.bound()).as("道籍可以交易").isFalse();
        assertThat(item.sealedSkillBook()).isEqualTo(SealedSkillBookState.newBuilder().setSkillTableId(skillIds.getFirst())
                .setScrollId(scroll.getId()).setCrafterName("匠人甲").setCrafterPlayerId(88).setCrafterTitleId(2).build());
        assertThat(inventory().plainQuantity(SEALED)).as("封着书的不是普通堆，扣料扣不到它").isZero();
        assertThat(PlayerBags.restore(player.bags().toState()).bag(BagType.INVENTORY).item(item.guid()).sealedSkillBook())
                .as("存盘再加载").isEqualTo(item.sealedSkillBook());
        assertThat(f.audit.items).singleElement().satisfies(row -> {
            assertThat(row.gained()).isTrue();
            assertThat(row.itemUuid()).isEqualTo(item.guid());
            assertThat(row.reason()).isEqualTo(Reason.SKILL_SCROLL_CRAFT);
        });
        BagItemInfo shown = call(BAG, "GetBag", GetBagRequest.newBuilder().setBagType(BagType.INVENTORY.code()).build(),
                GetBagResponse.parser()).getBag().getItemsList().stream()
                .filter(i -> i.getItemId() == item.guid()).findFirst().orElseThrow();
        assertThat(shown.getSealedSkillBook().getSkillTableId()).isEqualTo(skillIds.getFirst());
        assertThat(shown.getCrafterPlayerId()).isEqualTo(88);

        SealSkillBookResponse replay = call(SKILL, "SealSkillBook", seal, SealSkillBookResponse.parser());
        assertThat(replay.getReplayed()).isTrue();
        assertThat(replay.getItemId()).isEqualTo(item.guid());
        assertThat(replay.getSkillTableId()).isEqualTo(skillIds.getFirst());
        assertThat(inventory().total(SEALED)).as("重发不再封一件").isEqualTo(1);
        assertThat(wakeups).hasValue(0);

        item.setBound(true);
        UnsealSkillBookRequest unseal = unsealRequest(item.guid());
        UnsealSkillBookResponse opened = call(SKILL, "UnsealSkillBook", unseal, UnsealSkillBookResponse.parser());
        assertThat(opened.getErrorMessage().getId()).isZero();
        CraftedSkillBookEntry book = opened.getUnsealedBook();
        assertThat(book.getBookId()).as("开出来的是新书号").isEqualTo(8);
        assertThat(book.getSkillTableId()).isEqualTo(skillIds.getFirst());
        assertThat(book.getScrollId()).isEqualTo(scroll.getId());
        assertThat(book.getBound()).isTrue();
        assertThat(book.getCrafterName()).isEqualTo("匠人甲");
        assertThat(book.getCrafterPlayerId()).isEqualTo(88);
        assertThat(book.getCrafterTitleId()).isEqualTo(2);
        assertThat(opened.getState().getSkillBooksList()).containsExactly(book);
        assertThat(inventory().total(SEALED)).isZero();
        assertThat(wakeups).hasValue(1);
        assertThat(call(SKILL, "UnsealSkillBook", unseal, UnsealSkillBookResponse.parser()).getUnsealedBook())
                .as("重发照回执回同一本").isEqualTo(book);
        assertThat(player.craft().state().getScrollCraftRevision()).isEqualTo(2);
    }

    @Test
    void 绑定书_稀世书_不在架上的书与版本不符都不能封卷() {
        shelve(book(1).setBound(true), book(2).setRarityTier(1), book(3));
        PlayerCraftState before = player.craft().state();
        assertThat(tip(seal(0))).isEqualTo(INVALID);
        assertThat(tip(seal(1))).isEqualTo(INVALID);
        assertThat(tip(seal(2))).isEqualTo(INVALID);
        assertThat(tip(seal(9))).isEqualTo(skill_error.kSkillBookNotFound_VALUE);
        assertThat(tip(call(SKILL, "SealSkillBook", sealRequest(3).toBuilder().setExpectedRevision(5).build(),
                SealSkillBookResponse.parser()).getErrorMessage())).isEqualTo(skill_error.kSkillCraftRevisionChanged_VALUE);
        assertThat(player.craft().state()).isEqualTo(before);
        assertThat(inventory().total(SEALED)).isZero();
    }

    @Test
    void 开卷_没封书的_被战斗预留的_书架满的都拒绝_道籍留在包里() {
        shelve(book(1));
        long itemId = seal(1).getItemId();
        grant(SEALED, 1);
        long empty = inventory().items().stream().filter(i -> i.configId() == SEALED && i.sealedSkillBook() == null)
                .findFirst().orElseThrow().guid();

        assertThat(tip(unseal(empty).getErrorMessage())).isEqualTo(INVALID);
        assertThat(tip(unseal(999_999L).getErrorMessage())).isEqualTo(skill_error.kSkillBookNotFound_VALUE);
        assertThat(player.battleReservations().reserve(1L, f.clock.epochMillis() + 60_000L, Map.of(SEALED, 2L), inventory())).isTrue();
        assertThat(tip(unseal(itemId).getErrorMessage())).isEqualTo(common_error.kFeatureUnavailable_VALUE);
        player.battleReservations().release(1L);

        PlayerCraftState.Builder full = player.craft().state().toBuilder();
        for (int id = 10; full.getSkillBooksCount() < SkillCraftService.MAX_SKILL_BOOKSHELF_SIZE; id++) {
            full.addSkillBooks(book(id));
        }
        player.craft().replace(full.build());
        assertThat(tip(unseal(itemId).getErrorMessage())).isEqualTo(skill_error.kSkillBookshelfFull_VALUE);
        assertThat(inventory().item(itemId)).isNotNull();
        assertThat(player.craft().state()).isEqualTo(full.build());
    }

    @Test
    void 收集里程碑_小成过半圆满全收_每档只发一次绑定残页() {
        int half = (skillIds.size() + 1) / 2;
        unlock(skillIds.subList(0, half - 1));
        assertThat(tip(claim(1).getErrorMessage())).as("差一项才过半").isEqualTo(INVALID);
        assertThat(tip(claim(3).getErrorMessage())).isEqualTo(INVALID);

        unlock(skillIds.subList(0, half));
        ClaimScrollCollectionMilestoneResponse first = claim(1);
        assertThat(tip(first.getErrorMessage())).isZero();
        assertThat(first.getRewardedFragments()).isEqualTo(20);
        assertThat(boundFragments()).isEqualTo(20);
        assertThat(tip(claim(1).getErrorMessage())).as("同一档不再发").isEqualTo(INVALID);
        assertThat(tip(claim(2).getErrorMessage())).as("还没收齐").isEqualTo(INVALID);

        unlock(skillIds);
        ClaimScrollCollectionMilestoneResponse second = claim(2);
        assertThat(second.getRewardedFragments()).isEqualTo(40);
        assertThat(boundFragments()).isEqualTo(60);
        BitSet expected = new BitSet();
        expected.set((scroll.getId() - 1) * 2, scroll.getId() * 2);
        assertThat(BitSet.valueOf(second.getState().getClaimedScrollMilestoneBits().toByteArray())).isEqualTo(expected);
    }

    @Test
    void 批量拆页_全成或全不成_返还一律绑定_重发不再拆() {
        shelve(book(1), book(2).setBound(true), book(3).setRarityTier(1), book(4));
        PlayerCraftState before = player.craft().state();
        assertThat(tip(batch(List.of()).getErrorMessage())).isEqualTo(INVALID);
        assertThat(tip(batch(LongStream.rangeClosed(1, 21).boxed().toList()).getErrorMessage())).isEqualTo(INVALID);
        assertThat(tip(batch(List.of(1L, 1L)).getErrorMessage())).isEqualTo(INVALID);
        assertThat(tip(batch(List.of(1L, 9L)).getErrorMessage())).isEqualTo(skill_error.kSkillBookNotFound_VALUE);
        assertThat(tip(batch(List.of(1L, 3L)).getErrorMessage())).isEqualTo(skill_error.kSkillBookNotDismantlable_VALUE);
        assertThat(player.craft().state()).as("有一本不行就一本都不拆").isEqualTo(before);

        BatchDismantleSkillBooksRequest request = batchRequest(List.of(1L, 2L));
        BatchDismantleSkillBooksResponse done = call(SKILL, "BatchDismantleSkillBooks", request, BatchDismantleSkillBooksResponse.parser());
        int refund = 2 * scroll.getDismantleFragmentCount();
        assertThat(tip(done.getErrorMessage())).isZero();
        assertThat(done.getDismantledCount()).isEqualTo(2);
        assertThat(done.getRefundedFragments()).isEqualTo(refund);
        assertThat(done.getState().getSkillBooksList()).extracting(CraftedSkillBookEntry::getBookId).containsExactly(3L, 4L);
        assertThat(boundFragments()).as("没绑定的那本返还的也是绑定残页").isEqualTo(refund);
        BatchDismantleSkillBooksResponse replay = call(SKILL, "BatchDismantleSkillBooks", request, BatchDismantleSkillBooksResponse.parser());
        assertThat(replay.getReplayed()).isTrue();
        assertThat(replay.getDismantledCount()).isEqualTo(2);
        assertThat(replay.getRefundedFragments()).isEqualTo(refund);
        assertThat(inventory().total(scroll.getFragmentItemId())).isEqualTo(refund);
    }

    @Test
    void 背包放不下_封卷_单拆_批拆与里程碑都回背包空间不足_什么都不动() {
        shelve(book(1));
        unlock(skillIds);
        grant(SEALED, inventory().freeCells());
        PlayerCraftState before = player.craft().state();
        assertThat(tip(seal(1))).isEqualTo(Bag.NO_SPACE);
        assertThat(tip(call(SKILL, "DismantleSkillBook", DismantleSkillBookRequest.newBuilder().setBookId(1)
                .setExpectedRevision(revision()).setClientRequestId(++clientRequestIds).build(),
                DismantleSkillBookResponse.parser()).getErrorMessage())).isEqualTo(Bag.NO_SPACE);
        assertThat(tip(batch(List.of(1L)).getErrorMessage())).isEqualTo(Bag.NO_SPACE);
        assertThat(tip(claim(2).getErrorMessage())).isEqualTo(Bag.NO_SPACE);
        assertThat(player.craft().state()).isEqualTo(before);
    }

    // ------------------------------------------------------------------ 辅助

    private CraftedSkillBookEntryState.Builder book(long bookId) {
        return CraftedSkillBookEntryState.newBuilder().setBookId(bookId).setSkillTableId(skillIds.getFirst()).setScrollId(scroll.getId());
    }

    private void shelve(CraftedSkillBookEntryState.Builder... books) {
        PlayerCraftState.Builder craft = PlayerCraftState.newBuilder();
        for (CraftedSkillBookEntryState.Builder book : books) {
            craft.addSkillBooks(book).setNextBookSeq(book.getBookId() + 1);
        }
        player.craft().replace(craft.build());
    }

    private void unlock(List<Integer> ids) {
        player.craft().replace(player.craft().state().toBuilder().clearBookUnlockedSkillIds().addAllBookUnlockedSkillIds(ids).build());
    }

    private void grant(int configId, long count) {
        assertThat(f.bags.addItems(player, BagType.INVENTORY, Map.of(configId, count), false, Reason.GM_GRANT, 0, "").tip()).isZero();
    }

    private Bag inventory() {
        return player.bags().bag(BagType.INVENTORY);
    }

    private long boundFragments() {
        return inventory().total(scroll.getFragmentItemId()) - inventory().totalTradable(scroll.getFragmentItemId());
    }

    private long revision() {
        return player.craft().state().getScrollCraftRevision();
    }

    private SealSkillBookRequest sealRequest(long bookId) {
        return SealSkillBookRequest.newBuilder().setBookId(bookId).setExpectedRevision(revision())
                .setClientRequestId(++clientRequestIds).build();
    }

    private SealSkillBookResponse seal(long bookId) {
        return call(SKILL, "SealSkillBook", sealRequest(bookId), SealSkillBookResponse.parser());
    }

    private UnsealSkillBookRequest unsealRequest(long itemId) {
        return UnsealSkillBookRequest.newBuilder().setItemId(itemId).setExpectedRevision(revision())
                .setClientRequestId(++clientRequestIds).build();
    }

    private UnsealSkillBookResponse unseal(long itemId) {
        return call(SKILL, "UnsealSkillBook", unsealRequest(itemId), UnsealSkillBookResponse.parser());
    }

    private ClaimScrollCollectionMilestoneResponse claim(int tier) {
        return call(SKILL, "ClaimScrollCollectionMilestone", ClaimScrollCollectionMilestoneRequest.newBuilder()
                .setScrollId(scroll.getId()).setMilestoneTier(tier).setExpectedRevision(revision())
                .setClientRequestId(++clientRequestIds).build(), ClaimScrollCollectionMilestoneResponse.parser());
    }

    private BatchDismantleSkillBooksRequest batchRequest(List<Long> bookIds) {
        return BatchDismantleSkillBooksRequest.newBuilder().addAllBookIds(bookIds).setExpectedRevision(revision())
                .setClientRequestId(++clientRequestIds).build();
    }

    private BatchDismantleSkillBooksResponse batch(List<Long> bookIds) {
        return call(SKILL, "BatchDismantleSkillBooks", batchRequest(bookIds), BatchDismantleSkillBooksResponse.parser());
    }

    private static int tip(SealSkillBookResponse response) {
        return tip(response.getErrorMessage());
    }

    private static int tip(com.game.proto.TipInfoMessage tip) {
        return tip.getId();
    }

    private <T extends Message> T call(String service, String method, Message request, Parser<T> parser) {
        int messageId = Contracts.REGISTRY.requireId(service, method);
        long requestId = f.request(player, messageId, request);
        f.drain();
        try {
            return parser.parseFrom(f.pushes(player, messageId).stream().filter(m -> m.getId() == requestId)
                    .findFirst().orElseThrow().getSerializedMessage());
        } catch (InvalidProtocolBufferException e) {
            throw new IllegalStateException(e);
        }
    }
}
