package com.game.scene.appearance;

import static com.game.scene.appearance.AppearanceService.APPEARANCE_FROZEN;
import static com.game.scene.appearance.AppearanceService.APPEARANCE_INVALID;
import static com.game.scene.appearance.AppearanceService.COSMETIC_GIFT_WEEKLY_LIMIT;
import static com.game.scene.appearance.AppearanceService.GIFT_CURRENCY_NOT_ENOUGH;
import static com.game.scene.appearance.AppearanceService.GIFT_INVALID_TARGET;
import static com.game.scene.appearance.AppearanceService.GIFT_NOT_FRIEND_7_DAYS;
import static com.game.scene.appearance.AppearanceService.GIFT_PRICE_CHANGED;
import static com.game.scene.appearance.AppearanceService.GIFT_SERVICE_UNAVAILABLE;
import static com.game.scene.appearance.AppearanceService.GIFT_TARGET_ALREADY_OWNED;
import static com.game.scene.appearance.AppearanceService.GIFT_WEEKLY_LIMIT_REACHED;
import static com.game.scene.appearance.AppearanceService.INVALID_PARAMETER;
import static com.game.scene.world.SceneMessageIds.push;
import static com.game.scene.world.SceneMessageIds.tip;

import com.game.audit.PaidTo;
import com.game.contract.MessageIdRegistry;
import com.game.localization.ServerTextIds;
import com.game.player.store.state.ClientRequestRecordState;
import com.game.player.store.state.CosmeticGiftPendingDeliveryState;
import com.game.player.store.state.PlayerState;
import com.game.proto.CosmeticGiftClientChannel;
import com.game.proto.CosmeticGiftSendResultNotify;
import com.game.proto.CosmeticGiftTargetKind;
import com.game.proto.SendCosmeticGiftRequest;
import com.game.proto.SendCosmeticGiftResponse;
import com.game.proto.player_inbox.CosmeticGiftCreditPayload;
import com.game.proto.player_inbox.CosmeticGiftRefundPayload;
import com.game.proto.player_inbox.CosmeticGiftRevokePayload;
import com.game.scene.afkpass.AfkPassRules;
import com.game.scene.audit.AssetAudit;
import com.game.scene.currency.CurrencyService;
import com.game.scene.inbox.InboxConsumers.Applied;
import com.game.scene.inbox.InboxConsumers.Deferred;
import com.game.scene.inbox.InboxConsumers.ExecResult;
import com.game.scene.inbox.InboxConsumers.Rejected;
import com.game.scene.mail.PlayerMailOutboxService;
import com.game.scene.mail.PlayerMailOutboxService.PreparedNotice;
import com.game.scene.player.PlayerAppearance;
import com.game.scene.player.PlayerClientRequestLedger;
import com.game.scene.player.PlayerMailOutbox;
import com.game.scene.player.Wallet;
import com.game.scene.travelpass.TravelPassService;
import com.game.scene.world.SceneClock;
import com.game.scene.world.ScenePlayer;
import com.game.scene.world.SceneWorld;
import com.game.table.AssetErrorTip;
import com.game.table.CommonErrorTip;
import com.game.table.PlayerInboxErrorTip;
import com.google.protobuf.ByteString;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 好友赠礼：用真实灵石把一件纯外观或一期手记典藏送给满 7 天的好友（同 C++ {@code PlayerAppearanceSystem} 的赠礼部分，
 * 设计见 {@code docs/design/friend-gift.md}）。只在场景逻辑线程上用。
 *
 * <p>送礼分两段：先做本地校验并异步问好友服务，这时一分没扣；答复回来再核一遍，扣灵石、记礼单、写待投递记录在同一个逻辑任务里做完，
 * 随同一次存盘提交，结局用 {@code NotifyCosmeticGiftSendResult} 推给送礼方。
 *
 * <p>待投递记录<b>落盘之后</b>才投给受赠方的收件箱，内容每次都从记录重建，对方按礼单号判重。只有对方证明这张礼单从没收过、也不会再收，
 * 才原数退灵石并删记录；结局未知一律保留记录、退避重投，永远不退款。
 *
 * <p>三个 {@code apply*} 是收件箱执行器：它们只改内存、<b>不存盘</b>——收件箱推进游标之后一起存，先存会把「已发放」和「已处理」拆成两次提交。
 */
public final class CosmeticGiftService {

    private static final Logger log = LoggerFactory.getLogger(CosmeticGiftService.class);

    static final int SERVICE_UNAVAILABLE = CommonErrorTip.common_error.kServiceUnavailable_VALUE;
    static final int FEATURE_UNAVAILABLE = CommonErrorTip.common_error.kFeatureUnavailable_VALUE;
    static final int RATE_LIMITED = CommonErrorTip.common_error.kRateLimitExceeded_VALUE;
    private static final int CURRENCY_INSUFFICIENT = AssetErrorTip.asset_error.kAssetCurrencyInsufficient_VALUE;
    private static final int PAYLOAD_INVALID = PlayerInboxErrorTip.player_inbox_error.kPlayerInboxPayloadInvalid_VALUE;

    /** 一个人最多攒多少笔还没送到的礼。 */
    static final int MAX_PENDING_DELIVERIES = 5;
    /** 好友核对这么久没有答复就作废，同一请求可以重新发起。 */
    static final long SOCIAL_CHECK_STALE_SECONDS = 30L;
    /** 一次投递这么久没有结局就当未知；调用本身有更短的超时，这是兜底。 */
    static final long DISPATCH_TIMEOUT_MS = 30_000L;
    /** 收件箱受理签发 7 天内的礼单，再加 1 小时钟差余量：本节点的钟还没走过它，就不采信「签发已过期」。 */
    static final long MIN_PLAUSIBLE_EXPIRY_MS = (7 * 24 + 1) * 3_600_000L;
    /** 收件箱退款载荷里「对方已经拥有」的原因（与 game-inbox 写入的一致）。 */
    static final String REFUND_REASON_ALREADY_OWNED = "recipient_already_owned";

    /** 在途的好友核对；{@code sender} 是发起时的那个实例，玩家离开再进来就不作数。 */
    private record SocialCheck(long token, ScenePlayer sender, SendCosmeticGiftRequest request, ByteString fingerprint,
                               long requestedAtSec) {
    }

    /** 一单此刻能不能送：{@code tip} 非 0 = 不能，其余字段无意义。 */
    private record Quote(int tip, int targetIdU32, String targetIdStr, long price) {
        static Quote refused(int tip) {
            return new Quote(tip, 0, "", 0L);
        }
    }

    /** 一条待投递记录的运行期状态；记录本身在送礼方的存档里。 */
    private static final class Dispatch {
        final ScenePlayer sender;
        /** 在途那一次的编号；0 = 没有在途。 */
        long inFlightToken;
        long inFlightSinceMs;
        long nextAttemptAtMs;
        int attempts;

        Dispatch(ScenePlayer sender) {
            this.sender = sender;
        }

        /** 这一次没有结局：清在途，按退避排下一次。 */
        void retryLater(long nowMs) {
            inFlightToken = 0L;
            attempts++;
            nextAttemptAtMs = nowMs + retryDelayMs(attempts);
        }
    }

    private final AppearanceService appearances;
    private final AppearanceTables tables;
    private final TravelPassService travelPass;
    private final CurrencyService currency;
    private final PlayerMailOutboxService mailOutbox;
    private final CosmeticGiftRemote remote;
    private final LongSupplier giftOrderIds;
    private final SceneClock clock;
    private final Executor logic;
    private final int notifySendResultId;

    /** 送礼方 player_id → 在途的好友核对（一人同时只有一单）。 */
    private final Map<Long, SocialCheck> socialChecks = new HashMap<>();
    /** 礼单号 → 投递状态。 */
    private final Map<Long, Dispatch> dispatches = new HashMap<>();
    private long lastToken;
    private SceneWorld world;

    /** @param giftOrderIds 全服永久号；取不到回 0，这一单就不成交 */
    public CosmeticGiftService(AppearanceService appearances, AppearanceTables tables, TravelPassService travelPass,
                               CurrencyService currency, PlayerMailOutboxService mailOutbox, CosmeticGiftRemote remote,
                               LongSupplier giftOrderIds, SceneClock clock, Executor logic, MessageIdRegistry registry) {
        this.appearances = Objects.requireNonNull(appearances, "appearances");
        this.tables = Objects.requireNonNull(tables, "tables");
        this.travelPass = Objects.requireNonNull(travelPass, "travelPass");
        this.currency = Objects.requireNonNull(currency, "currency");
        this.mailOutbox = Objects.requireNonNull(mailOutbox, "mailOutbox");
        this.remote = Objects.requireNonNull(remote, "remote");
        this.giftOrderIds = Objects.requireNonNull(giftOrderIds, "giftOrderIds");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.logic = Objects.requireNonNull(logic, "logic");
        this.notifySendResultId = registry.requireId(AppearanceFeature.SERVICE, "NotifyCosmeticGiftSendResult");
    }

    public void attach(SceneWorld world) {
        this.world = world;
    }

    // ================================================================ 送礼：第一段

    /** 597 SendCosmeticGift。回 {@code pending = true} 时一分没扣，结局随后推送。 */
    public SendCosmeticGiftResponse send(ScenePlayer player, SendCosmeticGiftRequest request) {
        long requestId = request.getClientRequestId();
        long targetPlayerId = request.getTargetPlayerId();
        if (requestId == 0L || targetPlayerId == 0L || targetPlayerId == player.playerId()) {
            return refused(INVALID_PARAMETER);
        }
        if (!player.clientRequestLedger().isValid()) {
            return refused(SERVICE_UNAVAILABLE);
        }
        ByteString fingerprint = PlayerClientRequestLedger.fingerprint(request.toBuilder().clearClientRequestId().build());
        PlayerClientRequestLedger.CheckResult recorded = settled(player, requestId, fingerprint);
        if (recorded.verdict() == PlayerClientRequestLedger.Verdict.MISMATCH) {
            return refused(INVALID_PARAMETER);
        }
        if (recorded.verdict() == PlayerClientRequestLedger.Verdict.REPLAY) {
            return SendCosmeticGiftResponse.newBuilder()
                    .setGiftOrderId(recorded.record().getCosmeticGiftOrderId())
                    .setSpentDiamond(recorded.record().getCosmeticGiftSpentDiamond())
                    .setDiamondBalance(player.wallet().balance(Wallet.DIAMOND))
                    .setSentThisWeek(player.appearance().cosmeticGiftSentForWeek(weekStartMs(clock.epochMillis())))
                    .setWeeklyLimit(COSMETIC_GIFT_WEEKLY_LIMIT)
                    .setReplayed(true)
                    .build();
        }
        // 开关与渠道门排在查账之后：已经成交的单重发要照账本回成交，不能因为后来关了开关就说没送
        if (!appearances.cosmeticGiftSendEnabled() || !channelOpen(request.getClientChannel())) {
            log.warn("[CosmeticGift] metric=cosmetic_gift_channel_refused sender_id={} client_channel={} zone_send_enabled={}",
                    Long.toUnsignedString(player.playerId()), request.getClientChannelValue(), appearances.cosmeticGiftSendEnabled());
            return refused(FEATURE_UNAVAILABLE);
        }
        long nowSec = Math.floorDiv(clock.epochMillis(), 1000L);
        SocialCheck inFlight = socialChecks.get(player.playerId());
        if (inFlight != null && (inFlight.sender() != player || nowSec - inFlight.requestedAtSec() >= SOCIAL_CHECK_STALE_SECONDS)) {
            log.warn("[CosmeticGift] metric=cosmetic_gift_social_check_stale sender_id={} target_id={} (dropped, nothing was charged)",
                    Long.toUnsignedString(player.playerId()), Long.toUnsignedString(inFlight.request().getTargetPlayerId()));
            socialChecks.remove(player.playerId());
            inFlight = null;
        }
        if (inFlight != null) {
            if (inFlight.request().getClientRequestId() != requestId) {
                return refused(RATE_LIMITED);
            }
            return inFlight.fingerprint().equals(fingerprint) ? pending() : refused(INVALID_PARAMETER);
        }
        Quote quote = quote(player, request, nowSec * 1000L);
        if (quote.tip() != 0) {
            return refused(quote.tip());
        }
        long playerId = player.playerId();
        long token = ++lastToken;
        socialChecks.put(playerId, new SocialCheck(token, player, request, fingerprint, nowSec));
        onLogic(remote.checkSocial(playerId, targetPlayerId), verdict -> onSocialVerdict(playerId, token, verdict));
        return pending();
    }

    private static SendCosmeticGiftResponse refused(int tipId) {
        return SendCosmeticGiftResponse.newBuilder().setErrorMessage(tip(tipId)).build();
    }

    private static SendCosmeticGiftResponse pending() {
        return SendCosmeticGiftResponse.newBuilder().setPending(true).build();
    }

    private static PlayerClientRequestLedger.CheckResult settled(ScenePlayer player, long requestId, ByteString fingerprint) {
        return player.clientRequestLedger().check(requestId, PlayerClientRequestLedger.KIND_SEND_COSMETIC_GIFT, fingerprint);
    }

    /** 只有官方商店（iOS / Android）与 Steam PC 包开放赠礼；国内小游戏包、没声明渠道、不认识的取值一律不开放。 */
    private static boolean channelOpen(CosmeticGiftClientChannel channel) {
        return switch (channel) {
            case COSMETIC_GIFT_CLIENT_CHANNEL_GLOBAL_IOS, COSMETIC_GIFT_CLIENT_CHANNEL_GLOBAL_ANDROID,
                 COSMETIC_GIFT_CLIENT_CHANNEL_STEAM_PC -> true;
            default -> false;
        };
    }

    private static long weekStartMs(long nowMs) {
        return AfkPassRules.utc8Monday05WeekStartMs(nowMs);
    }

    /** 本地校验与标价；发起时和好友核对回来后各做一遍，什么都不改。 */
    private Quote quote(ScenePlayer player, SendCosmeticGiftRequest request, long nowMs) {
        if (player.frozen()) {
            return Quote.refused(APPEARANCE_FROZEN);
        }
        int idU32 = request.getTargetIdU32();
        String idStr = "";
        long price = 0L;
        switch (request.getTargetKind()) {
            case COSMETIC_GIFT_TARGET_CHARACTER -> {
                AppearanceTables.Entry entry = tables.findEnabled(request.getTargetIdStr());
                if (entry != null && entry.cardUnlockable()) {
                    idU32 = entry.configId();
                    idStr = entry.appearanceId();
                    price = tables.giftPriceDiamond(tables.rule().cardItemId(), tables.rule().cardItemCount(), nowMs);
                }
            }
            case COSMETIC_GIFT_TARGET_PET_COSMETIC -> {
                AppearanceTables.PetCosmetic pet = tables.findEnabledPetCosmetic(idU32);
                if (pet != null) {
                    idStr = pet.cosmeticKey();
                    price = tables.giftPriceDiamond(pet.cardItemId(), pet.cardItemCount(), nowMs);
                }
            }
            case COSMETIC_GIFT_TARGET_SKILL_VFX -> {
                AppearanceTables.SkillVfxCosmetic vfx = tables.findEnabledSkillVfxCosmetic(idU32);
                if (vfx != null) {
                    idStr = vfx.vfxKey();
                    price = tables.giftPriceDiamond(vfx.cardItemId(), vfx.cardItemCount(), nowMs);
                }
            }
            case COSMETIC_GIFT_TARGET_TRAVEL_PASS -> price = travelPass.premiumGiftPriceDiamond(idU32, nowMs);
            case COSMETIC_GIFT_TARGET_SHOWCASE -> {
                AppearanceTables.ShowcaseCosmetic showcase = tables.findEnabledShowcaseCosmetic(idU32);
                if (showcase != null) {
                    idStr = showcase.cosmeticKey();
                    price = tables.giftPriceDiamond(showcase.cardItemId(), showcase.cardItemCount(), nowMs);
                }
            }
            default -> {
            }
        }
        if (price == 0L) {
            return Quote.refused(GIFT_INVALID_TARGET);
        }
        if (request.getExpectedPriceDiamond() != price) {
            return Quote.refused(GIFT_PRICE_CHANGED);
        }
        if (player.appearance().cosmeticGiftSentForWeek(weekStartMs(nowMs)) >= COSMETIC_GIFT_WEEKLY_LIMIT) {
            return Quote.refused(GIFT_WEEKLY_LIMIT_REACHED);
        }
        int undelivered = player.appearance().pendingGiftDeliveriesView().size();
        if (undelivered >= MAX_PENDING_DELIVERIES) {
            log.warn("[CosmeticGift] metric=cosmetic_gift_outbox_full sender_id={} pending={} limit={}",
                    Long.toUnsignedString(player.playerId()), undelivered, MAX_PENDING_DELIVERIES);
            return Quote.refused(GIFT_SERVICE_UNAVAILABLE);
        }
        if (Long.compareUnsigned(player.wallet().balance(Wallet.DIAMOND), price) < 0) {
            return Quote.refused(GIFT_CURRENCY_NOT_ENOUGH);
        }
        return new Quote(0, idU32, idStr, price);
    }

    // ================================================================ 送礼：第二段

    private void onSocialVerdict(long playerId, long token, CosmeticGiftRemote.SocialVerdict verdict) {
        SocialCheck check = socialChecks.get(playerId);
        if (check == null || check.token() != token) {
            return;
        }
        socialChecks.remove(playerId);
        ScenePlayer player = check.sender();
        if (world.playerById(playerId) != player) {
            return;
        }
        CosmeticGiftSendResultNotify.Builder result = CosmeticGiftSendResultNotify.newBuilder()
                .setClientRequestId(check.request().getClientRequestId())
                .setWeeklyLimit(COSMETIC_GIFT_WEEKLY_LIMIT);
        int refusal = settle(player, check, verdict, result);
        if (refusal != 0) {
            result.setErrorMessage(tip(refusal));
        }
        world.sendTo(player, push(notifySendResultId, result.build()));
    }

    /** 好友核对回来之后成交。回 0 = 已扣灵石（或同一请求早已成交），结果填进 {@code result}；非 0 = 什么都没扣。 */
    private int settle(ScenePlayer player, SocialCheck check, CosmeticGiftRemote.SocialVerdict verdict,
                       CosmeticGiftSendResultNotify.Builder result) {
        if (!verdict.available()) {
            return GIFT_SERVICE_UNAVAILABLE;
        }
        if (verdict.hasBlock() || !verdict.friendsFor7Days()) {
            return GIFT_NOT_FRIEND_7_DAYS;
        }
        if (!player.clientRequestLedger().isValid()) {
            return SERVICE_UNAVAILABLE;
        }
        SendCosmeticGiftRequest request = check.request();
        PlayerClientRequestLedger.CheckResult recorded = settled(player, request.getClientRequestId(), check.fingerprint());
        if (recorded.verdict() == PlayerClientRequestLedger.Verdict.MISMATCH) {
            return INVALID_PARAMETER;
        }
        // 价、周次、签发时刻都按发起那一刻算，与玩家点下去时看到的一致
        long issuedAtMs = check.requestedAtSec() * 1000L;
        long week = weekStartMs(issuedAtMs);
        PlayerAppearance appearance = player.appearance();
        if (recorded.verdict() == PlayerClientRequestLedger.Verdict.REPLAY) {
            result.setGiftOrderId(recorded.record().getCosmeticGiftOrderId())
                    .setSpentDiamond(recorded.record().getCosmeticGiftSpentDiamond())
                    .setDiamondBalance(player.wallet().balance(Wallet.DIAMOND))
                    .setSentThisWeek(appearance.cosmeticGiftSentForWeek(week));
            return 0;
        }
        Quote quote = quote(player, request, issuedAtMs);
        if (quote.tip() != 0) {
            return quote.tip();
        }
        long giftOrderId = giftOrderIds.getAsLong();
        if (giftOrderId == 0L) {
            log.warn("[CosmeticGift] metric=cosmetic_gift_order_id_shortage sender_id={} (refused before any change)",
                    Long.toUnsignedString(player.playerId()));
            return GIFT_SERVICE_UNAVAILABLE;
        }
        Wallet.Change paid = currency.deduct(player, Wallet.DIAMOND, quote.price(), AssetAudit.Reason.COSMETIC_GIFT_SEND, giftOrderId,
                PaidTo.extra("cosmetic_gift", request.getTargetPlayerId(), quote.price()));
        if (!paid.ok()) {
            return paid.tipId() == CURRENCY_INSUFFICIENT ? GIFT_CURRENCY_NOT_ENOUGH : GIFT_SERVICE_UNAVAILABLE;
        }
        appearance.addPendingGiftDelivery(CosmeticGiftPendingDeliveryState.newBuilder()
                .setGiftOrderId(giftOrderId)
                .setTargetPlayerId(request.getTargetPlayerId())
                .setTargetKind(request.getTargetKindValue())
                .setTargetIdU32(quote.targetIdU32())
                .setTargetIdStr(quote.targetIdStr())
                .setPaidDiamond(quote.price())
                .setSenderName(player.name())
                .setIssuedAtMs(issuedAtMs)
                .build());
        int sentThisWeek = appearance.incrementCosmeticGiftSent(week);
        player.clientRequestLedger().remember(ClientRequestRecordState.newBuilder()
                .setKey(request.getClientRequestId())
                .setKind(PlayerClientRequestLedger.KIND_SEND_COSMETIC_GIFT)
                .setFingerprint(check.fingerprint())
                .setCosmeticGiftOrderId(giftOrderId)
                .setCosmeticGiftSpentDiamond(quote.price()));
        world.requestKeyProgressSave(player);
        log.info("[CosmeticGift] metric=cosmetic_gift_sent sender_id={} target_id={} gift_id={} target_kind={} spent_diamond={}",
                Long.toUnsignedString(player.playerId()), Long.toUnsignedString(request.getTargetPlayerId()),
                Long.toUnsignedString(giftOrderId), request.getTargetKindValue(), quote.price());
        result.setGiftOrderId(giftOrderId)
                .setSpentDiamond(quote.price())
                .setDiamondBalance(player.wallet().balance(Wallet.DIAMOND))
                .setSentThisWeek(sentThisWeek);
        return 0;
    }

    // ================================================================ 投递：已落盘的礼单 → 受赠方的收件箱

    /** 每秒一次：清掉已离开的玩家，投递到点的礼单，在途太久的按结局未知处理。发行开关关掉以后照样投，已经扣过钱的礼必须有结局。 */
    public void tick() {
        socialChecks.values().removeIf(check -> gone(check.sender()));
        dispatches.entrySet().removeIf(entry -> gone(entry.getValue().sender)
                || entry.getValue().sender.appearance().pendingGiftDelivery(entry.getKey()) == null);
        long nowMs = clock.epochMillis();
        for (ScenePlayer player : world.playersSnapshot()) {
            boolean unsaved = false;
            for (CosmeticGiftPendingDeliveryState record : player.appearance().pendingGiftDeliveriesView()) {
                if (isSaved(player, record)) {
                    dispatchIfDue(player, record, nowMs);
                } else {
                    unsaved = true;
                }
            }
            if (unsaved) {
                world.requestSave(player);
            }
        }
    }

    private boolean gone(ScenePlayer player) {
        return world.playerById(player.playerId()) != player;
    }

    /** 这条记录是否已经在库里：扣款还没提交就往外投，节点一崩就是白送。 */
    private static boolean isSaved(ScenePlayer player, CosmeticGiftPendingDeliveryState record) {
        PlayerState saved = player.persistedState();
        return saved != null && saved.getAppearance().getCosmeticGiftPendingDeliveriesList().contains(record);
    }

    private void dispatchIfDue(ScenePlayer player, CosmeticGiftPendingDeliveryState record, long nowMs) {
        long giftOrderId = record.getGiftOrderId();
        Dispatch dispatch = dispatches.computeIfAbsent(giftOrderId, id -> new Dispatch(player));
        if (dispatch.inFlightToken != 0L) {
            long inFlightMs = nowMs - dispatch.inFlightSinceMs;
            if (inFlightMs >= DISPATCH_TIMEOUT_MS) {
                log.warn("[CosmeticGift] metric=cosmetic_gift_dispatch_timeout kind=delivery player_id={} gift_id={} in_flight_ms={}",
                        Long.toUnsignedString(player.playerId()), Long.toUnsignedString(giftOrderId), inFlightMs);
                dispatch.retryLater(nowMs);
            }
            return;
        }
        // 冻结中落不了结局（要改存档），等解冻或由下一个持有者接着投
        if (nowMs < dispatch.nextAttemptAtMs || player.frozen()) {
            return;
        }
        long token = ++lastToken;
        dispatch.inFlightToken = token;
        dispatch.inFlightSinceMs = nowMs;
        onLogic(remote.deliverCredit(record.getTargetPlayerId(), CosmeticGiftCreditPayload.newBuilder()
                .setGiftId(giftOrderId)
                .setSenderPlayerId(player.playerId())
                .setSenderName(record.getSenderName())
                .setTargetKind(record.getTargetKind())
                .setTargetIdU32(record.getTargetIdU32())
                .setTargetIdStr(record.getTargetIdStr())
                .setPaidDiamond(record.getPaidDiamond())
                .build(), record.getIssuedAtMs()), outcome -> onDelivered(giftOrderId, token, outcome));
    }

    private void onDelivered(long giftOrderId, long token, CosmeticGiftRemote.Delivery outcome) {
        Dispatch dispatch = dispatches.get(giftOrderId);
        if (dispatch == null || dispatch.inFlightToken != token) {
            // 超时之后已经重投过，或玩家已经离开：这次答复不作数，下一次会问到同一个结局
            return;
        }
        ScenePlayer player = dispatch.sender;
        CosmeticGiftPendingDeliveryState record = player.appearance().pendingGiftDelivery(giftOrderId);
        if (record == null || gone(player)) {
            dispatches.remove(giftOrderId);
            return;
        }
        long nowMs = clock.epochMillis();
        String senderId = Long.toUnsignedString(player.playerId());
        String targetId = Long.toUnsignedString(record.getTargetPlayerId());
        String giftId = Long.toUnsignedString(giftOrderId);
        if (outcome == CosmeticGiftRemote.Delivery.UNKNOWN) {
            dispatch.retryLater(nowMs);
            log.warn("[CosmeticGift] metric=cosmetic_gift_delivery_retry sender_id={} target_id={} gift_id={} "
                    + "(outcome unknown; the gift stays pending and nothing is refunded)", senderId, targetId, giftId);
            return;
        }
        if (outcome == CosmeticGiftRemote.Delivery.REJECTED_ISSUE_EXPIRED
                && nowMs - record.getIssuedAtMs() < MIN_PLAUSIBLE_EXPIRY_MS) {
            dispatch.retryLater(nowMs);
            log.error("[CosmeticGift] metric=cosmetic_gift_expiry_not_plausible kind=delivery sender_id={} target_id={} gift_id={} "
                            + "issued_at_ms={} now_ms={} (treated as outcome unknown; nothing is refunded)",
                    senderId, targetId, giftId, record.getIssuedAtMs(), nowMs);
            return;
        }
        if (player.frozen()) {
            dispatch.retryLater(nowMs);
            return;
        }
        if (outcome == CosmeticGiftRemote.Delivery.ACCEPTED) {
            log.info("[CosmeticGift] metric=cosmetic_gift_delivered sender_id={} target_id={} gift_id={}", senderId, targetId, giftId);
        } else {
            if (!refundUndelivered(player, record)) {
                dispatch.retryLater(nowMs);
                return;
            }
            log.warn("[CosmeticGift] metric=cosmetic_gift_undeliverable_refunded sender_id={} target_id={} gift_id={} refund_diamond={} outcome={}",
                    senderId, targetId, giftId, record.getPaidDiamond(), outcome);
        }
        // 退款与删记录在同一个任务里、随同一次存盘提交：存盘前崩了两样都没发生，重投会问到同一个结局
        player.appearance().removePendingGiftDelivery(giftOrderId);
        dispatches.remove(giftOrderId);
        world.requestKeyProgressSave(player);
    }

    /** 对方确定收不到：原数退回真实灵石并备通知信。false = 这次没退成、什么都没改，保留记录下次再退。 */
    private boolean refundUndelivered(ScenePlayer player, CosmeticGiftPendingDeliveryState record) {
        PreparedNotice notice = refundedNotice(player, record.getGiftOrderId(), record.getPaidDiamond(), false);
        if (notice.deferred()) {
            return false;
        }
        Wallet.Change refunded = currency.add(player, Wallet.DIAMOND, record.getPaidDiamond(),
                AssetAudit.Reason.COSMETIC_GIFT_REFUND, record.getGiftOrderId());
        if (!refunded.ok()) {
            log.error("[CosmeticGift] metric=cosmetic_gift_refund_not_credited sender_id={} gift_id={} refund_diamond={} err={} "
                            + "(the pending record is kept and the refund is retried)", Long.toUnsignedString(player.playerId()),
                    Long.toUnsignedString(record.getGiftOrderId()), record.getPaidDiamond(), refunded.tipId());
            return false;
        }
        notice.commit(player);
        return true;
    }

    /** 第几次没成之后等多久再投：2、4、8、16、32 秒，之后每 60 秒一次，不设次数上限。 */
    static long retryDelayMs(int attempts) {
        return attempts >= 6 ? 60_000L : 2_000L << (attempts - 1);
    }

    /** 远端结局切回逻辑线程。节点停服后逻辑线程拒收，结局随之丢弃：礼单还在存档里，下一个持有者接着投。 */
    private <T> void onLogic(CompletableFuture<T> call, Consumer<T> action) {
        call.thenAccept(outcome -> logic.execute(() -> action.accept(outcome)));
    }

    // ================================================================ 收件箱执行器（只改内存，不存盘）

    /** 受赠方到账：记上收藏并备通知信。已经拥有、标的已停用都回 REJECTED，由收件箱记下欠送礼方的退款。 */
    public ExecResult applyCredit(ScenePlayer recipient, CosmeticGiftCreditPayload credit) {
        CosmeticGiftTargetKind kind = CosmeticGiftTargetKind.forNumber(credit.getTargetKind());
        if (credit.getGiftId() == 0L || credit.getSenderPlayerId() == 0L || credit.getPaidDiamond() < 0L || !giftable(kind)) {
            return new Rejected(PAYLOAD_INVALID);
        }
        String giftId = Long.toUnsignedString(credit.getGiftId());
        String senderName = credit.getSenderName().isEmpty()
                ? Long.toUnsignedString(credit.getSenderPlayerId()) : credit.getSenderName();
        PreparedNotice notice = mailOutbox.prepareNotice(recipient, PlayerMailOutbox.SOURCE_COSMETIC_GIFT_RECEIVED, credit.getGiftId(),
                ServerTextIds.encode(ServerTextIds.SERVER_MAIL_COSMETIC_GIFT_RECEIVED_TITLE),
                ServerTextIds.encode(ServerTextIds.SERVER_MAIL_COSMETIC_GIFT_RECEIVED_BODY_FMT, senderName,
                        nameToken(kind, credit.getTargetIdU32()), giftId));
        if (notice.deferred()) {
            return new Deferred(0, "notice_request_id");
        }
        int refusal = grant(recipient, kind, credit.getTargetIdU32(), credit.getTargetIdStr());
        if (refusal != 0) {
            log.info("[CosmeticGift] metric=cosmetic_gift_credit_rejected recipient_id={} sender_id={} gift_id={} paid_diamond={} reason_tip={} "
                            + "(the inbox records the refund owed to the sender)", Long.toUnsignedString(recipient.playerId()),
                    Long.toUnsignedString(credit.getSenderPlayerId()), giftId, credit.getPaidDiamond(), refusal);
            return new Rejected(refusal);
        }
        notice.commit(recipient);
        if (kind != CosmeticGiftTargetKind.COSMETIC_GIFT_TARGET_TRAVEL_PASS) {
            appearances.pushState(world, recipient);
        }
        return new Applied();
    }

    /** 送礼方退款：礼物没送成，原数退回真实灵石并备通知信。退的是本人付出去的钱，不受获取封禁限制。 */
    public ExecResult applyRefund(ScenePlayer sender, CosmeticGiftRefundPayload refund) {
        long amount = refund.getRefundDiamond();
        if (refund.getGiftId() == 0L || amount <= 0L) {
            return new Rejected(PAYLOAD_INVALID);
        }
        PreparedNotice notice = refundedNotice(sender, refund.getGiftId(), amount, REFUND_REASON_ALREADY_OWNED.equals(refund.getReason()));
        if (notice.deferred()) {
            return new Deferred(0, "notice_request_id");
        }
        String playerId = Long.toUnsignedString(sender.playerId());
        String giftId = Long.toUnsignedString(refund.getGiftId());
        Wallet.Change refunded = currency.add(sender, Wallet.DIAMOND, amount, AssetAudit.Reason.COSMETIC_GIFT_REFUND, refund.getGiftId());
        if (refunded.tipId() == Wallet.FROZEN) {
            // 冻结会自己消失；记成终局拒绝的话，这笔灵石就再也回不来了
            return new Deferred(refunded.tipId(), "asset_frozen");
        }
        if (!refunded.ok()) {
            log.error("[CosmeticGift] metric=cosmetic_gift_refund_rejected player_id={} gift_id={} refund_diamond={} err={}",
                    playerId, giftId, amount, refunded.tipId());
            return new Rejected(refunded.tipId());
        }
        notice.commit(sender);
        log.info("[CosmeticGift] metric=cosmetic_gift_refund_applied player_id={} gift_id={} refund_diamond={}", playerId, giftId, amount);
        return new Applied();
    }

    /** 渠道撤销了送礼方的付款：从受赠方收回这份礼物并备通知信。本来就没有也算收回成功；标的认不出来回 REJECTED，不谎报已收回。 */
    public ExecResult applyRevoke(ScenePlayer recipient, CosmeticGiftRevokePayload revoke) {
        CosmeticGiftTargetKind kind = CosmeticGiftTargetKind.forNumber(revoke.getTargetKind());
        if (revoke.getGiftId() == 0L || !giftable(kind)) {
            return new Rejected(PAYLOAD_INVALID);
        }
        int targetId = revoke.getTargetIdU32();
        String playerId = Long.toUnsignedString(recipient.playerId());
        String giftId = Long.toUnsignedString(revoke.getGiftId());
        PreparedNotice notice = mailOutbox.prepareNotice(recipient, PlayerMailOutbox.SOURCE_COSMETIC_GIFT_REVOKED, revoke.getGiftId(),
                ServerTextIds.encode(ServerTextIds.SERVER_MAIL_COSMETIC_GIFT_REVOKED_TITLE),
                ServerTextIds.encode(ServerTextIds.SERVER_MAIL_COSMETIC_GIFT_REVOKED_BODY_FMT, nameToken(kind, targetId), giftId));
        if (notice.deferred()) {
            return new Deferred(0, "notice_request_id");
        }
        PlayerAppearance appearance = recipient.appearance();
        String wornBefore = recipient.appearanceId();
        boolean resolved;
        if (kind == CosmeticGiftTargetKind.COSMETIC_GIFT_TARGET_TRAVEL_PASS) {
            resolved = targetId != 0;
            if (resolved && !travelPass.revokePremiumFromChargeback(recipient, targetId)) {
                log.error("[CosmeticGift] metric=cosmetic_gift_revoke_deferred player_id={} gift_id={} pass_id={} "
                        + "(travel pass archive is not usable; nothing was changed)", playerId, giftId, Integer.toUnsignedString(targetId));
                return new Deferred(0, "travel_pass_archive");
            }
        } else {
            if (kind == CosmeticGiftTargetKind.COSMETIC_GIFT_TARGET_CHARACTER && targetId == 0) {
                AppearanceTables.Entry named = tables.findAny(revoke.getTargetIdStr());
                targetId = named == null ? 0 : named.configId();
            }
            int bit = tables.ownedBitIndex(kind, targetId);
            resolved = bit >= 0;
            if (resolved) {
                clearOwned(recipient, kind, targetId, bit, revoke.getTargetIdStr(), giftId);
            }
        }
        if (!resolved) {
            log.error("[CosmeticGift] metric=cosmetic_gift_revoke_target_unknown player_id={} gift_id={} target_kind={} target_id_u32={} "
                            + "target_id_str={} (no such row in this node's tables; nothing was revoked)", playerId, giftId, revoke.getTargetKind(),
                    Integer.toUnsignedString(revoke.getTargetIdU32()), revoke.getTargetIdStr());
            return new Rejected(GIFT_INVALID_TARGET);
        }
        notice.commit(recipient);
        log.warn("[CosmeticGift] metric=cosmetic_gift_revoked player_id={} gift_id={} target_kind={} target_id_u32={} permanent_appearance={}",
                playerId, giftId, revoke.getTargetKind(), Integer.toUnsignedString(targetId), recipient.appearanceId());
        // 试用中别人看到的是试用形象，到期还原时再广播
        if (!recipient.appearanceId().equals(wornBefore) && !appearance.isTrialActive(Math.floorDiv(clock.epochMillis(), 1000L))) {
            appearances.broadcastChanged(world, recipient, recipient.appearanceId(), false, 0L);
        }
        appearances.pushState(world, recipient);
        return new Applied();
    }

    private static boolean giftable(CosmeticGiftTargetKind kind) {
        return kind != null && kind != CosmeticGiftTargetKind.COSMETIC_GIFT_TARGET_UNSPECIFIED;
    }

    /** 给受赠方记上收藏。回 0 = 记上了；非 0 = 什么都没改（{@link AppearanceService#GIFT_TARGET_ALREADY_OWNED} = 早就有）。 */
    private int grant(ScenePlayer recipient, CosmeticGiftTargetKind kind, int targetIdU32, String targetIdStr) {
        PlayerAppearance appearance = recipient.appearance();
        switch (kind) {
            case COSMETIC_GIFT_TARGET_CHARACTER -> {
                AppearanceTables.Entry entry = tables.findEnabled(targetIdStr);
                if (entry == null) {
                    return APPEARANCE_INVALID;
                }
                if (appearances.isOwned(recipient, entry)) {
                    return GIFT_TARGET_ALREADY_OWNED;
                }
                appearance.markOwned(entry.bitIndex());
            }
            case COSMETIC_GIFT_TARGET_PET_COSMETIC -> {
                AppearanceTables.PetCosmetic pet = tables.findEnabledPetCosmetic(targetIdU32);
                if (pet == null) {
                    return APPEARANCE_INVALID;
                }
                if (appearance.isPetCosmeticOwned(pet.bitIndex())) {
                    return GIFT_TARGET_ALREADY_OWNED;
                }
                appearance.markPetCosmeticOwned(pet.bitIndex());
            }
            case COSMETIC_GIFT_TARGET_SKILL_VFX -> {
                AppearanceTables.SkillVfxCosmetic vfx = tables.findEnabledSkillVfxCosmetic(targetIdU32);
                if (vfx == null) {
                    return APPEARANCE_INVALID;
                }
                if (appearance.isSkillVfxOwned(vfx.bitIndex())) {
                    return GIFT_TARGET_ALREADY_OWNED;
                }
                appearance.markSkillVfxOwned(vfx.bitIndex());
            }
            case COSMETIC_GIFT_TARGET_SHOWCASE -> {
                AppearanceTables.ShowcaseCosmetic showcase = tables.findEnabledShowcaseCosmetic(targetIdU32);
                if (showcase == null) {
                    return APPEARANCE_INVALID;
                }
                if (appearance.isShowcaseCosmeticOwned(showcase.bitIndex())) {
                    return GIFT_TARGET_ALREADY_OWNED;
                }
                appearance.markShowcaseCosmeticOwned(showcase.bitIndex());
            }
            case COSMETIC_GIFT_TARGET_TRAVEL_PASS -> {
                int refusal = travelPass.grantPremiumFromGift(recipient, targetIdU32, clock.epochMillis());
                return refusal == TravelPassService.ALREADY_UNLOCKED ? GIFT_TARGET_ALREADY_OWNED : refusal;
            }
            default -> {
                return GIFT_INVALID_TARGET;
            }
        }
        return 0;
    }

    /** 清收藏位，并把正穿着的这一件脱下来。灵宠身上记的幻化编号不用清：读的时候按收藏位判，没有就按原形显示。 */
    private void clearOwned(ScenePlayer recipient, CosmeticGiftTargetKind kind, int configId, int bit, String appearanceId, String giftId) {
        PlayerAppearance appearance = recipient.appearance();
        switch (kind) {
            case COSMETIC_GIFT_TARGET_CHARACTER -> {
                appearance.clearOwned(bit);
                if (!appearanceId.isEmpty() && recipient.appearanceId().equals(appearanceId)) {
                    takeOffRevoked(recipient, appearanceId, giftId);
                }
            }
            case COSMETIC_GIFT_TARGET_PET_COSMETIC -> appearance.clearPetCosmeticOwned(bit);
            case COSMETIC_GIFT_TARGET_SKILL_VFX -> {
                appearance.clearSkillVfxOwned(bit);
                appearance.unequipSkillVfxId(configId);
            }
            default -> {
                appearance.clearShowcaseCosmeticOwned(bit);
                appearance.unequipShowcaseCosmeticId(configId);
            }
        }
    }

    /** 当前永久形象一律视为已拥有，不换掉就等于没收回：先换成别的已收藏形象，一件都没有就换回开局形象。 */
    private void takeOffRevoked(ScenePlayer recipient, String revokedAppearanceId, String giftId) {
        List<AppearanceTables.Entry> others = tables.enabledEntries().stream()
                .filter(entry -> !entry.appearanceId().equals(revokedAppearanceId))
                .sorted(Comparator.comparingInt(AppearanceTables.Entry::configId))
                .toList();
        others.stream().filter(entry -> recipient.appearance().isOwned(entry.bitIndex())).findFirst()
                .or(() -> others.stream().filter(AppearanceTables.Entry::starterCreatable).findFirst())
                .ifPresentOrElse(fallback -> {
                    recipient.setPermanentAppearanceId(fallback.appearanceId());
                    recipient.appearance().incrementSwitchSeq();
                }, () -> log.error("[CosmeticGift] metric=cosmetic_gift_revoke_no_fallback_appearance player_id={} gift_id={} appearance_id={} "
                                + "(owned bit cleared, but the player still wears it)", Long.toUnsignedString(recipient.playerId()), giftId,
                        revokedAppearanceId));
    }

    private PreparedNotice refundedNotice(ScenePlayer sender, long giftOrderId, long refundDiamond, boolean recipientAlreadyOwned) {
        int body = recipientAlreadyOwned ? ServerTextIds.SERVER_MAIL_COSMETIC_GIFT_REFUNDED_OWNED_BODY_FMT
                : ServerTextIds.SERVER_MAIL_COSMETIC_GIFT_REFUNDED_UNDELIVERED_BODY_FMT;
        return mailOutbox.prepareNotice(sender, PlayerMailOutbox.SOURCE_COSMETIC_GIFT_REFUNDED, giftOrderId,
                ServerTextIds.encode(ServerTextIds.SERVER_MAIL_COSMETIC_GIFT_REFUNDED_TITLE),
                ServerTextIds.encode(body, Long.toUnsignedString(refundDiamond), Long.toUnsignedString(giftOrderId)));
    }

    /** 礼物的名字：引用配置表那一行，由客户端按自己的语种显示。 */
    private static String nameToken(CosmeticGiftTargetKind kind, int targetIdU32) {
        String table = switch (kind) {
            case COSMETIC_GIFT_TARGET_CHARACTER -> "CharacterAppearance";
            case COSMETIC_GIFT_TARGET_PET_COSMETIC -> "PetCosmetic";
            case COSMETIC_GIFT_TARGET_SKILL_VFX -> "SkillVfxCosmetic";
            case COSMETIC_GIFT_TARGET_TRAVEL_PASS -> "TravelPassSeason";
            case COSMETIC_GIFT_TARGET_SHOWCASE -> "CosmeticShowcase";
            default -> throw new IllegalArgumentException("not a gift target kind: " + kind);
        };
        return ServerTextIds.encodeTable(table, targetIdU32, "name");
    }
}
