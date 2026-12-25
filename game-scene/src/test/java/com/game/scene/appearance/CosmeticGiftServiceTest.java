package com.game.scene.appearance;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.audit.PaidTo;
import com.game.localization.ServerTextIds;
import com.game.player.store.state.CosmeticGiftPendingDeliveryState;
import com.game.player.store.state.MailOutboxEntryState;
import com.game.proto.CosmeticGiftClientChannel;
import com.game.proto.CosmeticGiftSendResultNotify;
import com.game.proto.CosmeticGiftTargetKind;
import com.game.proto.SendCosmeticGiftRequest;
import com.game.proto.SendCosmeticGiftResponse;
import com.game.proto.player_inbox.CosmeticGiftCreditPayload;
import com.game.proto.player_inbox.CosmeticGiftRefundPayload;
import com.game.proto.player_inbox.CosmeticGiftRevokePayload;
import com.game.scene.appearance.CosmeticGiftRemote.Delivery;
import com.game.scene.appearance.CosmeticGiftRemote.SocialVerdict;
import com.game.scene.audit.AssetAudit.Reason;
import com.game.scene.battle.BattleFixture;
import com.game.scene.inbox.InboxConsumers.Applied;
import com.game.scene.inbox.InboxConsumers.Deferred;
import com.game.scene.inbox.InboxConsumers.Rejected;
import com.game.scene.mail.PlayerMailOutboxService;
import com.game.scene.player.PlayerMailOutbox;
import com.game.scene.player.Wallet;
import com.game.scene.testing.Contracts;
import com.game.scene.testing.FakeCosmeticGiftRemote;
import com.game.scene.testing.RecordingAssetAudit;
import com.game.scene.world.PlayerRepository.ProgressResult;
import com.game.scene.world.ScenePlayer;
import com.game.table.ConfigTables;
import com.game.table.PlayerInboxErrorTip;
import com.game.table.SpiritShopGoodsRows;
import com.game.table.SpiritShopGoodsTable;
import com.google.protobuf.InvalidProtocolBufferException;
import java.util.List;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;

/** 好友赠礼：两段送礼、落盘之后的投递与退款、收件箱的三种执行器。好友服务与收件箱是假的，其余（世界、钱包、存盘、待寄邮件）都是真的。 */
class CosmeticGiftServiceTest {

    private static final long SENDER = 88101L;
    private static final long FRIEND = 88102L;
    private static final long DIAMONDS = 500L;
    /** 木行阵纹：一张排面券，百宝阁单卖 80 灵石。 */
    private static final int SHOWCASE = 2;
    private static final long PRICE = 80L;
    private static final long WEEK_MS = 7 * 86_400_000L;
    private static final int SEND_RESULT = Contracts.REGISTRY.requireId(AppearanceFeature.SERVICE, "NotifyCosmeticGiftSendResult");
    private static final int APPEARANCE_CHANGED = Contracts.REGISTRY.requireId(AppearanceFeature.SERVICE, "NotifyActorAppearanceChanged");
    private static final int APPEARANCE_STATE = Contracts.REGISTRY.requireId(AppearanceFeature.SERVICE, "NotifyAppearanceState");
    private static final int PAYLOAD_INVALID = PlayerInboxErrorTip.player_inbox_error.kPlayerInboxPayloadInvalid_VALUE;
    private static final SocialVerdict GOOD_FRIENDS = new SocialVerdict(true, false, true);

    private final BattleFixture f = new BattleFixture();
    private final ScenePlayer sender = f.enter(21, SENDER);
    private final ScenePlayer friend = f.enter(22, FRIEND);

    @BeforeEach
    void giveSenderDiamonds() {
        assertThat(f.currency.add(sender, Wallet.DIAMOND, DIAMONDS, Reason.GM_GRANT).ok()).isTrue();
        f.audit.currencies.clear();
        f.sink.clear();
    }

    // ================================================================ 送礼

    @Test
    void 第一段一分不扣_核对通过才扣款记账_结局另推_同一请求重发只回成交() {
        assertThat(f.gifts.send(sender, gift(1).build()).getPending()).isTrue();
        assertThat(diamonds()).isEqualTo(DIAMONDS);
        assertThat(undelivered()).isEmpty();
        // 核对途中：同一请求重发仍是处理中、不再问一遍；同号换内容、换一单都不收
        assertThat(f.gifts.send(sender, gift(1).build()).getPending()).isTrue();
        assertThat(tipOf(f.gifts.send(sender, gift(1).setTargetIdU32(3).build()))).isEqualTo(AppearanceService.INVALID_PARAMETER);
        assertThat(tipOf(f.gifts.send(sender, gift(2).build()))).isEqualTo(CosmeticGiftService.RATE_LIMITED);
        assertThat(f.giftRemote.checks).singleElement().satisfies(check -> {
            assertThat(check.senderPlayerId()).isEqualTo(SENDER);
            assertThat(check.targetPlayerId()).isEqualTo(FRIEND);
        });

        answerFriendCheck(GOOD_FRIENDS);

        assertThat(diamonds()).isEqualTo(DIAMONDS - PRICE);
        long giftId = undelivered().getFirst().getGiftOrderId();
        assertThat(undelivered()).containsExactly(CosmeticGiftPendingDeliveryState.newBuilder()
                .setGiftOrderId(giftId).setTargetPlayerId(FRIEND)
                .setTargetKind(CosmeticGiftTargetKind.COSMETIC_GIFT_TARGET_SHOWCASE_VALUE)
                .setTargetIdU32(SHOWCASE).setTargetIdStr("formation_skin_wood")
                .setPaidDiamond(PRICE).setSenderName(sender.name()).setIssuedAtMs(f.clock.epochMillis()).build());
        assertThat(sendResults()).containsExactly(CosmeticGiftSendResultNotify.newBuilder()
                .setClientRequestId(1).setGiftOrderId(giftId).setSpentDiamond(PRICE).setDiamondBalance(DIAMONDS - PRICE)
                .setSentThisWeek(1).setWeeklyLimit(5).build());
        assertThat(f.audit.currencies).singleElement().satisfies(paid -> {
            assertThat(paid.delta()).isEqualTo(-PRICE);
            assertThat(paid.reason()).isEqualTo(Reason.COSMETIC_GIFT_SEND);
            assertThat(paid.correlationId()).isEqualTo(giftId);
            assertThat(paid.extra()).isEqualTo(PaidTo.extra("cosmetic_gift", FRIEND, PRICE));
        });

        SendCosmeticGiftResponse again = f.gifts.send(sender, gift(1).build());
        assertThat(again.getReplayed()).isTrue();
        assertThat(again.getGiftOrderId()).isEqualTo(giftId);
        assertThat(again.getSpentDiamond()).isEqualTo(PRICE);
        assertThat(diamonds()).isEqualTo(DIAMONDS - PRICE);
        assertThat(f.giftRemote.checks).isEmpty();
    }

    @ParameterizedTest(name = "问到={0} 拉黑={1} 满七天好友={2}")
    @CsvSource({"false,false,false", "true,true,true", "true,false,false"})
    void 核对没问到或没过_只推原因_一分不扣(boolean available, boolean hasBlock, boolean friends) {
        f.gifts.send(sender, gift(1).build());
        answerFriendCheck(new SocialVerdict(available, hasBlock, friends));

        assertThat(sendResults()).singleElement().satisfies(result -> {
            assertThat(result.getClientRequestId()).isEqualTo(1);
            assertThat(result.getErrorMessage().getId()).isEqualTo(
                    available ? AppearanceService.GIFT_NOT_FRIEND_7_DAYS : AppearanceService.GIFT_SERVICE_UNAVAILABLE);
        });
        assertThat(diamonds()).isEqualTo(DIAMONDS);
        assertThat(undelivered()).isEmpty();
        // 没成交不占请求号：同一请求可以重来
        assertThat(f.gifts.send(sender, gift(1).build()).getPending()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2, 3, 4, 5, 99})
    void 只有官方商店与Steam渠道能送(int channel) {
        SendCosmeticGiftResponse response = f.gifts.send(sender, gift(1).setClientChannelValue(channel).build());

        boolean open = channel == CosmeticGiftClientChannel.COSMETIC_GIFT_CLIENT_CHANNEL_GLOBAL_IOS_VALUE
                || channel == CosmeticGiftClientChannel.COSMETIC_GIFT_CLIENT_CHANNEL_GLOBAL_ANDROID_VALUE
                || channel == CosmeticGiftClientChannel.COSMETIC_GIFT_CLIENT_CHANNEL_STEAM_PC_VALUE;
        assertThat(response.getPending()).isEqualTo(open);
        assertThat(tipOf(response)).isEqualTo(open ? 0 : CosmeticGiftService.FEATURE_UNAVAILABLE);
        assertThat(f.giftRemote.checks).hasSize(open ? 1 : 0);
        assertThat(diamonds()).isEqualTo(DIAMONDS);
    }

    @Test
    void 区服开关关掉以后_新单一律不收_已经扣过钱的礼照样有结局() {
        sendGift(1);
        f.appearance.withCosmeticGiftSendEnabled(false);

        assertThat(tipOf(f.gifts.send(sender, gift(2).build()))).isEqualTo(CosmeticGiftService.FEATURE_UNAVAILABLE);
        assertThat(f.gifts.send(sender, gift(1).build()).getReplayed()).isTrue();
        f.completeSaves(ProgressResult.SAVED);
        f.gifts.tick();
        answerDelivery(Delivery.REJECTED_TARGET_GONE);
        assertThat(diamonds()).isEqualTo(DIAMONDS);
        assertThat(undelivered()).isEmpty();
    }

    @Test
    void 参数不对_标的不能送_报价变了_都在问好友之前就拒() {
        assertThat(tipOf(f.gifts.send(sender, gift(0).build()))).isEqualTo(AppearanceService.INVALID_PARAMETER);
        assertThat(tipOf(f.gifts.send(sender, gift(1).setTargetPlayerId(0).build()))).isEqualTo(AppearanceService.INVALID_PARAMETER);
        assertThat(tipOf(f.gifts.send(sender, gift(1).setTargetPlayerId(SENDER).build()))).isEqualTo(AppearanceService.INVALID_PARAMETER);
        assertThat(tipOf(f.gifts.send(sender, gift(1).clearTargetKind().build()))).isEqualTo(AppearanceService.GIFT_INVALID_TARGET);
        // 13 号阵纹只能靠玩法拿，没有解锁券，也就没有价
        assertThat(tipOf(f.gifts.send(sender, gift(1).setTargetIdU32(13).build()))).isEqualTo(AppearanceService.GIFT_INVALID_TARGET);
        assertThat(tipOf(f.gifts.send(sender, gift(1).setExpectedPriceDiamond(PRICE - 1).build())))
                .isEqualTo(AppearanceService.GIFT_PRICE_CHANGED);
        f.freezeForHandOff(sender);
        assertThat(tipOf(f.gifts.send(sender, gift(1).build()))).isEqualTo(AppearanceService.APPEARANCE_FROZEN);

        assertThat(f.giftRemote.checks).isEmpty();
        assertThat(diamonds()).isEqualTo(DIAMONDS);
    }

    @Test
    void 核对期间灵石花掉了_或取不到礼单号_不成交() {
        f.gifts.send(sender, gift(1).build());
        f.giftOrderIdSeq.set(-1);
        answerFriendCheck(GOOD_FRIENDS);
        assertThat(lastRefusal()).isEqualTo(AppearanceService.GIFT_SERVICE_UNAVAILABLE);
        assertThat(diamonds()).isEqualTo(DIAMONDS);

        f.gifts.send(sender, gift(1).build());
        assertThat(f.currency.deduct(sender, Wallet.DIAMOND, DIAMONDS - 1, Reason.GM_DEDUCT).ok()).isTrue();
        answerFriendCheck(GOOD_FRIENDS);
        assertThat(lastRefusal()).isEqualTo(AppearanceService.GIFT_CURRENCY_NOT_ENOUGH);
        assertThat(diamonds()).isEqualTo(1);
        assertThat(undelivered()).isEmpty();
    }

    @Test
    void 核对超过三十秒作废_同一请求可以重来_迟到的答复不作数() {
        f.gifts.send(sender, gift(1).build());
        f.advance(CosmeticGiftService.SOCIAL_CHECK_STALE_SECONDS * 1000L);
        assertThat(f.gifts.send(sender, gift(1).build()).getPending()).isTrue();
        assertThat(f.giftRemote.checks).hasSize(2);

        answerFriendCheck(GOOD_FRIENDS);
        assertThat(sendResults()).as("头一次的答复来晚了").isEmpty();
        assertThat(diamonds()).isEqualTo(DIAMONDS);
        answerFriendCheck(GOOD_FRIENDS);
        assertThat(diamonds()).isEqualTo(DIAMONDS - PRICE);
        assertThat(undelivered()).hasSize(1);
    }

    @Test
    void 每周最多五单_攒着五笔没送到也先别再送() {
        for (int i = 1; i <= AppearanceService.COSMETIC_GIFT_WEEKLY_LIMIT; i++) {
            sendGift(i);
        }
        assertThat(tipOf(f.gifts.send(sender, gift(6).build()))).isEqualTo(AppearanceService.GIFT_WEEKLY_LIMIT_REACHED);

        f.advance(WEEK_MS);
        assertThat(undelivered()).hasSize(CosmeticGiftService.MAX_PENDING_DELIVERIES);
        assertThat(tipOf(f.gifts.send(sender, gift(6).build()))).isEqualTo(AppearanceService.GIFT_SERVICE_UNAVAILABLE);

        f.completeSaves(ProgressResult.SAVED);
        f.gifts.tick();
        answerDelivery(Delivery.ACCEPTED);
        assertThat(f.gifts.send(sender, gift(6).build()).getPending()).as("送到一笔就空出一格，新的一周重新计数").isTrue();
    }

    @Test
    void 送人价跟着百宝阁单卖价走_下架限购限等级不在售卖期的行都不算() {
        long now = f.clock.epochMillis();
        assertThat(showcaseGiftPrice(row -> row, now)).isEqualTo(PRICE);
        assertThat(showcaseGiftPrice(row -> row.setPrice(95), now)).isEqualTo(95);
        assertThat(showcaseGiftPrice(row -> row.setEnabled(0), now)).isZero();
        assertThat(showcaseGiftPrice(row -> row.setCurrencyType(Wallet.BOUND_DIAMOND), now)).as("绑定灵石买得到的不能送").isZero();
        assertThat(showcaseGiftPrice(row -> row.setLimitCount(1), now)).isZero();
        assertThat(showcaseGiftPrice(row -> row.setMinLevel(10), now)).isZero();
        assertThat(showcaseGiftPrice(row -> row.setItemCount1(2), now)).as("只认单卖一张券的行").isZero();
        assertThat(showcaseGiftPrice(row -> row.setStartTimeMs(now + 1), now)).isZero();
        assertThat(showcaseGiftPrice(row -> row.setEndTimeMs(now), now)).isZero();
        assertThat(showcaseGiftPrice(row -> row.setStartTimeMs(now).setEndTimeMs(now + 1), now)).isEqualTo(PRICE);
    }

    // ================================================================ 投递与退款

    @Test
    void 扣款落盘之后才投递_在途不重投_对方收下就算完() {
        long giftId = sendGift(1);
        f.gifts.tick();
        assertThat(f.giftRemote.credits).as("扣款还没提交，这时投出去、节点再一崩就是白送").isEmpty();
        f.completeSaves(ProgressResult.FAILED);
        f.gifts.tick();
        assertThat(f.giftRemote.credits).isEmpty();
        f.completeSaves(ProgressResult.SAVED);

        f.gifts.tick();
        f.gifts.tick();
        assertThat(f.giftRemote.credits).singleElement().satisfies(credit -> {
            assertThat(credit.targetPlayerId()).isEqualTo(FRIEND);
            assertThat(credit.issuedAtMs()).isEqualTo(f.clock.epochMillis());
            assertThat(credit.payload()).isEqualTo(CosmeticGiftCreditPayload.newBuilder()
                    .setGiftId(giftId).setSenderPlayerId(SENDER).setSenderName(sender.name())
                    .setTargetKind(CosmeticGiftTargetKind.COSMETIC_GIFT_TARGET_SHOWCASE_VALUE)
                    .setTargetIdU32(SHOWCASE).setTargetIdStr("formation_skin_wood").setPaidDiamond(PRICE).build());
        });

        answerDelivery(Delivery.ACCEPTED);
        assertThat(undelivered()).isEmpty();
        assertThat(diamonds()).isEqualTo(DIAMONDS - PRICE);
        assertThat(f.repo.pendingProgress()).as("删掉的记录也要落盘").isPositive();
        f.completeSaves(ProgressResult.SAVED);
        f.gifts.tick();
        assertThat(f.giftRemote.credits).isEmpty();
    }

    @Test
    void 结局未知_原样退避重投_永远不退款() {
        sendGift(1);
        f.completeSaves(ProgressResult.SAVED);
        f.gifts.tick();
        FakeCosmeticGiftRemote.Credit first = f.giftRemote.credits.peek();
        answerDelivery(Delivery.UNKNOWN);

        f.gifts.tick();
        assertThat(f.giftRemote.credits).as("退避期内不投").isEmpty();
        f.advance(CosmeticGiftService.retryDelayMs(1));
        f.gifts.tick();
        FakeCosmeticGiftRemote.Credit second = f.giftRemote.credits.peek();
        assertThat(second.payload()).isEqualTo(first.payload());
        assertThat(second.issuedAtMs()).isEqualTo(first.issuedAtMs());
        assertThat(diamonds()).isEqualTo(DIAMONDS - PRICE);
        assertThat(undelivered()).hasSize(1);
        assertThat(List.of(1, 2, 3, 4, 5, 6, 1000)).extracting(CosmeticGiftService::retryDelayMs)
                .containsExactly(2_000L, 4_000L, 8_000L, 16_000L, 32_000L, 60_000L, 60_000L);
    }

    @Test
    void 投递三十秒没有结局就重投_迟到的拒收不退款() {
        sendGift(1);
        f.completeSaves(ProgressResult.SAVED);
        f.gifts.tick();
        FakeCosmeticGiftRemote.Credit lost = f.giftRemote.credits.remove();
        f.advance(CosmeticGiftService.DISPATCH_TIMEOUT_MS);
        f.gifts.tick();

        lost.reply().complete(Delivery.REJECTED_TARGET_GONE);
        f.drain();
        assertThat(diamonds()).isEqualTo(DIAMONDS - PRICE);
        assertThat(undelivered()).hasSize(1);

        f.advance(CosmeticGiftService.retryDelayMs(1));
        f.gifts.tick();
        answerDelivery(Delivery.REJECTED_TARGET_GONE);
        assertThat(diamonds()).isEqualTo(DIAMONDS);
        assertThat(undelivered()).isEmpty();
    }

    @Test
    void 对方已注销_原数退灵石并寄通知信_取不到请求号就整笔晚点再退() {
        long giftId = sendGift(1);
        f.completeSaves(ProgressResult.SAVED);
        f.gifts.tick();
        f.outboxReqIdSeq.set(-1);
        answerDelivery(Delivery.REJECTED_TARGET_GONE);
        assertThat(diamonds()).isEqualTo(DIAMONDS - PRICE);
        assertThat(undelivered()).hasSize(1);
        assertThat(mails(sender)).isEmpty();

        f.advance(CosmeticGiftService.retryDelayMs(1));
        f.gifts.tick();
        answerDelivery(Delivery.REJECTED_TARGET_GONE);
        assertThat(diamonds()).isEqualTo(DIAMONDS);
        assertThat(undelivered()).isEmpty();
        RecordingAssetAudit.Currency refunded = f.audit.currencies.getLast();
        assertThat(refunded.delta()).isEqualTo(PRICE);
        assertThat(refunded.reason()).isEqualTo(Reason.COSMETIC_GIFT_REFUND);
        assertThat(refunded.correlationId()).isEqualTo(giftId);
        assertThat(mails(sender)).singleElement().satisfies(mail -> {
            assertThat(mail.getSource()).isEqualTo(PlayerMailOutbox.SOURCE_COSMETIC_GIFT_REFUNDED);
            assertThat(mail.getSourceId()).isEqualTo(giftId);
            assertThat(mail.getTitle()).isEqualTo(ServerTextIds.encode(ServerTextIds.SERVER_MAIL_COSMETIC_GIFT_REFUNDED_TITLE));
            assertThat(mail.getBody()).isEqualTo(ServerTextIds.encode(
                    ServerTextIds.SERVER_MAIL_COSMETIC_GIFT_REFUNDED_UNDELIVERED_BODY_FMT, "80", Long.toUnsignedString(giftId)));
        });
    }

    @Test
    void 对方说签发已过期_本节点的钟也走过窗口才信才退() {
        sendGift(1);
        f.completeSaves(ProgressResult.SAVED);
        f.gifts.tick();
        answerDelivery(Delivery.REJECTED_ISSUE_EXPIRED);
        assertThat(diamonds()).as("刚签发就说过期，是两边的钟不对").isEqualTo(DIAMONDS - PRICE);

        f.advance(CosmeticGiftService.MIN_PLAUSIBLE_EXPIRY_MS);
        f.gifts.tick();
        answerDelivery(Delivery.REJECTED_ISSUE_EXPIRED);
        assertThat(diamonds()).isEqualTo(DIAMONDS);
        assertThat(undelivered()).isEmpty();
    }

    @Test
    void 节点崩掉以后_下一个持有者按存档接着投同一份() {
        sendGift(1);
        f.completeSaves(ProgressResult.SAVED);
        f.gifts.tick();

        BattleFixture next = new BattleFixture();
        next.enter(21, SENDER, sender.persistedState());
        next.gifts.tick();
        assertThat(next.giftRemote.credits).singleElement()
                .satisfies(credit -> assertThat(credit.payload()).isEqualTo(f.giftRemote.credits.element().payload()));
    }

    // ================================================================ 收件箱执行器

    @ParameterizedTest
    @CsvSource({
        "COSMETIC_GIFT_TARGET_CHARACTER, 4, 02_fire_talisman_boy, CharacterAppearance",
        "COSMETIC_GIFT_TARGET_PET_COSMETIC, 1, pet_morph_cangzhanglin, PetCosmetic",
        "COSMETIC_GIFT_TARGET_SKILL_VFX, 1, vfx_xuanfu_gilded, SkillVfxCosmetic",
        "COSMETIC_GIFT_TARGET_TRAVEL_PASS, 1, '', TravelPassSeason",
        "COSMETIC_GIFT_TARGET_SHOWCASE, 2, formation_skin_wood, CosmeticShowcase"})
    void 五类礼物都送得出收得到_重复到账回已拥有_执行器自己不存盘(CosmeticGiftTargetKind kind, int configId, String key, String table) {
        SendCosmeticGiftRequest.Builder request = gift(1).setTargetKind(kind).clearTargetIdU32().setExpectedPriceDiamond(priceOf(kind, configId));
        if (kind == CosmeticGiftTargetKind.COSMETIC_GIFT_TARGET_CHARACTER) {
            request.setTargetIdStr(key);
        } else {
            request.setTargetIdU32(configId);
        }
        assertThat(tipOf(f.gifts.send(sender, request.build()))).isZero();
        answerFriendCheck(GOOD_FRIENDS);
        f.completeSaves(ProgressResult.SAVED);
        f.gifts.tick();
        CosmeticGiftCreditPayload credit = f.giftRemote.credits.remove().payload();
        assertThat(credit.getTargetIdU32()).isEqualTo(configId);
        assertThat(credit.getTargetIdStr()).isEqualTo(key);

        assertThat(owns(friend, kind, configId)).isFalse();
        assertThat(f.gifts.applyCredit(friend, credit)).isEqualTo(new Applied());
        assertThat(owns(friend, kind, configId)).isTrue();
        assertThat(f.gifts.applyCredit(friend, credit.toBuilder().setGiftId(99).build()))
                .isEqualTo(new Rejected(AppearanceService.GIFT_TARGET_ALREADY_OWNED));

        String giftId = Long.toUnsignedString(credit.getGiftId());
        assertThat(mails(friend)).as("只有真的收到才寄信；已经有了由收件箱退给送礼方").singleElement().satisfies(mail -> {
            assertThat(mail.getSource()).isEqualTo(PlayerMailOutbox.SOURCE_COSMETIC_GIFT_RECEIVED);
            assertThat(mail.getTitle()).isEqualTo(ServerTextIds.encode(ServerTextIds.SERVER_MAIL_COSMETIC_GIFT_RECEIVED_TITLE));
            assertThat(mail.getBody()).isEqualTo(ServerTextIds.encode(ServerTextIds.SERVER_MAIL_COSMETIC_GIFT_RECEIVED_BODY_FMT,
                    sender.name(), ServerTextIds.encodeTable(table, configId, "name"), giftId));
        });
        assertThat(f.pushes(friend, APPEARANCE_STATE)).hasSize(kind == CosmeticGiftTargetKind.COSMETIC_GIFT_TARGET_TRAVEL_PASS ? 0 : 1);
        assertThat(f.repo.pendingProgress()).as("存盘归收件箱：到账与游标一次提交").isZero();

        assertThat(f.gifts.applyRevoke(friend, revoke(credit))).isEqualTo(new Applied());
        assertThat(owns(friend, kind, configId)).isFalse();
        assertThat(f.gifts.applyRevoke(friend, revoke(credit))).as("已经没有了也算收回成功").isEqualTo(new Applied());
        assertThat(f.repo.pendingProgress()).isZero();
    }

    @Test
    void 到账载荷不合法或标的已停用_拒收而不是停在那里() {
        CosmeticGiftCreditPayload credit = CosmeticGiftCreditPayload.newBuilder().setGiftId(7001).setSenderPlayerId(SENDER)
                .setTargetKind(CosmeticGiftTargetKind.COSMETIC_GIFT_TARGET_SHOWCASE_VALUE).setTargetIdU32(SHOWCASE).setPaidDiamond(PRICE).build();
        assertThat(f.gifts.applyCredit(friend, credit.toBuilder().clearGiftId().build())).isEqualTo(new Rejected(PAYLOAD_INVALID));
        assertThat(f.gifts.applyCredit(friend, credit.toBuilder().clearSenderPlayerId().build())).isEqualTo(new Rejected(PAYLOAD_INVALID));
        assertThat(f.gifts.applyCredit(friend, credit.toBuilder().setTargetKind(77).build())).isEqualTo(new Rejected(PAYLOAD_INVALID));
        assertThat(f.gifts.applyCredit(friend, credit.toBuilder().setTargetIdU32(9999).build()))
                .isEqualTo(new Rejected(AppearanceService.APPEARANCE_INVALID));
        assertThat(mails(friend)).isEmpty();
    }

    @Test
    void 退款到账_不受获取封禁_对方已拥有与没送成写两种信_冻结中暂缓() {
        assertThat(f.currency.block(sender, Wallet.DIAMOND)).isZero();
        assertThat(f.gifts.applyRefund(sender, refund(7001, "recipient_already_owned"))).isEqualTo(new Applied());
        assertThat(f.gifts.applyRefund(sender, refund(7002, "recipient_removed"))).isEqualTo(new Applied());
        assertThat(diamonds()).isEqualTo(DIAMONDS + 2 * PRICE);
        assertThat(mails(sender)).extracting(MailOutboxEntryState::getBody).containsExactly(
                ServerTextIds.encode(ServerTextIds.SERVER_MAIL_COSMETIC_GIFT_REFUNDED_OWNED_BODY_FMT, "80", "7001"),
                ServerTextIds.encode(ServerTextIds.SERVER_MAIL_COSMETIC_GIFT_REFUNDED_UNDELIVERED_BODY_FMT, "80", "7002"));

        assertThat(f.gifts.applyRefund(sender, refund(0, ""))).isEqualTo(new Rejected(PAYLOAD_INVALID));
        assertThat(f.gifts.applyRefund(sender, refund(7003, "").toBuilder().clearRefundDiamond().build()))
                .isEqualTo(new Rejected(PAYLOAD_INVALID));
        f.freezeForHandOff(sender);
        assertThat(f.gifts.applyRefund(sender, refund(7003, ""))).as("冻结会过去，记成终局这笔钱就没了")
                .isEqualTo(new Deferred(Wallet.FROZEN, "asset_frozen"));
        assertThat(diamonds()).isEqualTo(DIAMONDS + 2 * PRICE);
        assertThat(mails(sender)).hasSize(2);
    }

    @Test
    void 通知信寄满了不拦改动_取不到请求号就整笔暂缓() {
        for (int i = 0; i < PlayerMailOutboxService.NOTICE_MAX_PENDING; i++) {
            f.mailOutbox.prepareNotice(sender, PlayerMailOutbox.SOURCE_COSMETIC_GIFT_REFUNDED, i + 1L, "t", "b").commit(sender);
        }
        assertThat(f.gifts.applyRefund(sender, refund(7001, ""))).isEqualTo(new Applied());
        assertThat(diamonds()).isEqualTo(DIAMONDS + PRICE);
        assertThat(mails(sender)).hasSize(PlayerMailOutboxService.NOTICE_MAX_PENDING);

        CosmeticGiftCreditPayload credit = CosmeticGiftCreditPayload.newBuilder().setGiftId(7002).setSenderPlayerId(SENDER)
                .setTargetKind(CosmeticGiftTargetKind.COSMETIC_GIFT_TARGET_SHOWCASE_VALUE).setTargetIdU32(SHOWCASE).setPaidDiamond(PRICE).build();
        f.outboxReqIdSeq.set(-1);
        assertThat(f.gifts.applyCredit(friend, credit)).isEqualTo(new Deferred(0, "notice_request_id"));
        assertThat(friend.appearance().isShowcaseCosmeticOwned(SHOWCASE - 1)).isFalse();
        assertThat(f.gifts.applyCredit(friend, credit)).isEqualTo(new Applied());
    }

    @Test
    void 撤回正穿着的形象_先换别的已收藏形象再换开局形象_看得见的人都收到() {
        String gifted = "02_fire_talisman_boy";
        String alsoOwned = "01_sun_wukong";
        friend.appearance().markOwned(4 - 1);
        friend.appearance().markOwned(12 - 1);
        friend.setPermanentAppearanceId(gifted);
        f.sink.clear();

        assertThat(f.gifts.applyRevoke(friend, revokeCharacter(7001, gifted))).isEqualTo(new Applied());
        assertThat(friend.appearanceId()).isEqualTo(alsoOwned);
        assertThat(friend.appearance().isOwned(4 - 1)).isFalse();
        assertThat(f.pushes(friend, APPEARANCE_CHANGED)).hasSize(1);
        assertThat(mails(friend)).singleElement()
                .satisfies(mail -> assertThat(mail.getSource()).isEqualTo(PlayerMailOutbox.SOURCE_COSMETIC_GIFT_REVOKED));

        assertThat(f.gifts.applyRevoke(friend, revokeCharacter(7002, alsoOwned))).isEqualTo(new Applied());
        assertThat(friend.appearanceId()).as("一件都不剩就换回开局形象").isEqualTo("00_reference_topright_boy");
    }

    @Test
    void 撤回的标的本节点的表里没有_回拒绝_不谎报已收回() {
        assertThat(f.gifts.applyRevoke(friend, revokeCharacter(7001, "no_such_appearance")))
                .isEqualTo(new Rejected(AppearanceService.GIFT_INVALID_TARGET));
        assertThat(mails(friend)).isEmpty();
    }

    // ================================================================ 造数与读数

    private static SendCosmeticGiftRequest.Builder gift(long clientRequestId) {
        return SendCosmeticGiftRequest.newBuilder()
                .setClientRequestId(clientRequestId)
                .setTargetPlayerId(FRIEND)
                .setTargetKind(CosmeticGiftTargetKind.COSMETIC_GIFT_TARGET_SHOWCASE)
                .setTargetIdU32(SHOWCASE)
                .setExpectedPriceDiamond(PRICE)
                .setClientChannel(CosmeticGiftClientChannel.COSMETIC_GIFT_CLIENT_CHANNEL_STEAM_PC);
    }

    /** 送成一单（已扣款，还没落盘），回礼单号。 */
    private long sendGift(long clientRequestId) {
        assertThat(f.gifts.send(sender, gift(clientRequestId).build()).getPending()).isTrue();
        answerFriendCheck(GOOD_FRIENDS);
        CosmeticGiftSendResultNotify result = sendResults().getLast();
        assertThat(result.getErrorMessage().getId()).isZero();
        return result.getGiftOrderId();
    }

    /** 最早那次好友核对答复，并跑完切回逻辑线程的结局。 */
    private void answerFriendCheck(SocialVerdict verdict) {
        f.giftRemote.checks.remove().reply().complete(verdict);
        f.drain();
    }

    private void answerDelivery(Delivery outcome) {
        f.giftRemote.credits.remove().reply().complete(outcome);
        f.drain();
    }

    private long diamonds() {
        return sender.wallet().balance(Wallet.DIAMOND);
    }

    private List<CosmeticGiftPendingDeliveryState> undelivered() {
        return sender.appearance().pendingGiftDeliveriesView();
    }

    private static List<MailOutboxEntryState> mails(ScenePlayer player) {
        return player.mailOutbox().entries();
    }

    private List<CosmeticGiftSendResultNotify> sendResults() {
        return f.pushes(sender, SEND_RESULT).stream().map(message -> {
            try {
                return CosmeticGiftSendResultNotify.parseFrom(message.getSerializedMessage());
            } catch (InvalidProtocolBufferException e) {
                throw new AssertionError(e);
            }
        }).toList();
    }

    private int lastRefusal() {
        return sendResults().getLast().getErrorMessage().getId();
    }

    private static int tipOf(SendCosmeticGiftResponse response) {
        return response.getErrorMessage().getId();
    }

    private long priceOf(CosmeticGiftTargetKind kind, int configId) {
        long now = f.clock.epochMillis();
        AppearanceTables tables = f.appearanceTables;
        long price = switch (kind) {
            case COSMETIC_GIFT_TARGET_CHARACTER -> tables.giftPriceDiamond(tables.rule().cardItemId(), tables.rule().cardItemCount(), now);
            case COSMETIC_GIFT_TARGET_PET_COSMETIC -> tables.giftPriceDiamond(tables.findEnabledPetCosmetic(configId).cardItemId(), 1, now);
            case COSMETIC_GIFT_TARGET_SKILL_VFX -> tables.giftPriceDiamond(tables.findEnabledSkillVfxCosmetic(configId).cardItemId(), 1, now);
            case COSMETIC_GIFT_TARGET_TRAVEL_PASS -> f.travelPass.premiumGiftPriceDiamond(configId, now);
            default -> PRICE;
        };
        assertThat(price).isBetween(1L, DIAMONDS);
        return price;
    }

    private static boolean owns(ScenePlayer player, CosmeticGiftTargetKind kind, int configId) {
        return switch (kind) {
            case COSMETIC_GIFT_TARGET_CHARACTER -> player.appearance().isOwned(configId - 1);
            case COSMETIC_GIFT_TARGET_PET_COSMETIC -> player.appearance().isPetCosmeticOwned(configId - 1);
            case COSMETIC_GIFT_TARGET_SKILL_VFX -> player.appearance().isSkillVfxOwned(configId - 1);
            case COSMETIC_GIFT_TARGET_TRAVEL_PASS ->
                    player.travelPass().season(configId) != null && player.travelPass().season(configId).premiumUnlocked();
            default -> player.appearance().isShowcaseCosmeticOwned(configId - 1);
        };
    }

    /** 收件箱从到账那一条原样重建的撤回载荷。 */
    private static CosmeticGiftRevokePayload revoke(CosmeticGiftCreditPayload credit) {
        return CosmeticGiftRevokePayload.newBuilder().setGiftId(credit.getGiftId()).setSenderPlayerId(credit.getSenderPlayerId())
                .setTargetKind(credit.getTargetKind()).setTargetIdU32(credit.getTargetIdU32()).setTargetIdStr(credit.getTargetIdStr())
                .setReason("payment_reversal").build();
    }

    private static CosmeticGiftRevokePayload revokeCharacter(long giftId, String appearanceId) {
        return CosmeticGiftRevokePayload.newBuilder().setGiftId(giftId).setSenderPlayerId(SENDER)
                .setTargetKind(CosmeticGiftTargetKind.COSMETIC_GIFT_TARGET_CHARACTER_VALUE).setTargetIdStr(appearanceId)
                .setReason("payment_reversal").build();
    }

    private static CosmeticGiftRefundPayload refund(long giftId, String reason) {
        return CosmeticGiftRefundPayload.newBuilder().setGiftId(giftId).setRecipientPlayerId(FRIEND).setRefundDiamond(PRICE)
                .setReason(reason).build();
    }

    /** 把正式表里单卖排面券那一行改掉，再问木行阵纹的送人价。 */
    private static long showcaseGiftPrice(UnaryOperator<SpiritShopGoodsTable.Builder> change, long nowMs) {
        AppearanceTables.ShowcaseCosmetic showcase = AppearanceTables.from(BattleFixture.CONFIG).findEnabledShowcaseCosmetic(SHOWCASE);
        List<SpiritShopGoodsTable> goods = BattleFixture.CONFIG.spiritShopGoods().all().stream()
                .map(row -> row.getItemId1() == showcase.cardItemId() ? change.apply(row.toBuilder()).build() : row).toList();
        SpiritShopGoodsRows rows = Mockito.mock(SpiritShopGoodsRows.class);
        Mockito.when(rows.all()).thenReturn(goods);
        ConfigTables config = Mockito.spy(BattleFixture.CONFIG);
        Mockito.doReturn(rows).when(config).spiritShopGoods();
        return AppearanceTables.from(config).giftPriceDiamond(showcase.cardItemId(), showcase.cardItemCount(), nowMs);
    }
}
