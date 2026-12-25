package com.game.trade.commerce;

import static com.game.trade.commerce.CommerceRules.CONFLICT;
import static com.game.trade.commerce.CommerceRules.ENDED;
import static com.game.trade.commerce.CommerceRules.INVALID;
import static com.game.trade.commerce.CommerceRules.REQUEST_CONFLICT;
import static com.game.trade.commerce.CommerceRules.SELF;
import static com.game.trade.commerce.CommerceRules.SETTLED;
import static com.game.trade.rules.TradeTips.COUNTERPARTY_UNKNOWN;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.game.api.proto.SessionContext;
import com.game.common.deadline.Deadline;
import com.game.proto.trade.SellerCreditView;
import com.game.proto.trade.TradeCommerceWorkflow;
import com.game.trade.commerce.CommerceRules.Refusal;
import com.game.trade.commerce.ManualContractPlanner.NotAllowedException;
import com.game.trade.commerce.ManualContractPlanner.VersionChangedException;
import com.game.trade.store.pb.TradeCommerceRow;
import com.game.trade.store.pb.TradeSellerCreditRow;
import com.game.trade.store.pb.TradeSellerReviewRow;
import com.game.trade.store.pb.TradeSellerViolationRow;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 类店铺卖家信用（规则同 Go {@code seller_credit.go}，docs/design/jubaozhai-market.md §15.11～§15.14）：
 * <ul>
 *   <li>每名角色一行档案，存现任主人的；官方过户时整行换成新主人的初始档案，买高分老号行骗没有用；</li>
 *   <li>来源（公网网段、设备摘要）只取 gate 签名的会话；没见过的设备出现在没见过的网段才清 0，差评与违约不洗；</li>
 *   <li>成交随合同结案同一笔事务记；评价绑定卖出时的 {@code owner_revision}，自买自卖、同网络同设备、短期重复的只留痕不计分；</li>
 *   <li>违约登记、撤销与误清补回只走人工处置（{@link ManualContractService}），一张合同最多一条。</li>
 * </ul>
 * 改档案的事务都先锁卖家的 {@code player} 行（锁序同合同：先角色，后业务行），所以「读档案、算、写整行」不会互相覆盖。
 * 只看不改的读不建行。
 */
public final class SellerCreditService {
    private static final Logger log = LoggerFactory.getLogger(SellerCreditService.class);
    public static final int INITIAL_SCORE = 60;
    public static final int INITIAL_STAR_TENTHS = 30; // 3.0 星
    public static final long DEFAULT_REVIEW_WINDOW_MS = 7L * 24 * 3600 * 1000;
    public static final long DEFAULT_PAIR_SCORE_WINDOW_MS = 7L * 24 * 3600 * 1000;
    public static final int DEFAULT_MAX_SCORED_PAIR_REVIEWS = 1;
    private static final int POSITIVE_DELTA = 2;
    private static final int NEGATIVE_PENALTY = 6;
    private static final int VIOLATION_PENALTY = 25;
    /** 常用设备最多记几台，最久没用过的先挤掉。 */
    static final int MAX_KNOWN_DEVICES = 8;
    /** 常用网段最多记几个。家用宽带隔几天换一次地址、手机流量几乎每次都换，记少了会把正常卖家当成异地。 */
    static final int MAX_KNOWN_NETWORKS = 32;
    /**
     * 判「同一买家近期评过没有」时最多往回看的评价条数：大卖家一周的评价没有上界，不能每来一条就全读一遍。
     * 只看这么多不影响结果：净 20 条好评信用分就到顶，同一买家两次评价之间隔了这么多条，多计一条改变不了什么。
     */
    private static final int PAIR_REVIEW_SCAN_ROWS = 200;
    /** 一条语句最多抹几行评价（同 Go rolefence.PurgeBatchRows）。 */
    static final int FORGET_BATCH_ROWS = 500;

    private static final long MAX_POLICY_WINDOW_MS = 90L * 24 * 3600 * 1000;
    private static final long MAX_POLICY_COOLDOWN_MS = 30L * 24 * 3600 * 1000;
    private static final String PROFILE_TABLE = "trade_seller_credit";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern IP_LITERAL = Pattern.compile(
            "(?:(?:25[0-5]|2[0-4]\\d|1?\\d?\\d)(?:\\.(?!$)|$)){4}|[0-9a-f:][0-9a-f:.]*:[0-9a-f:.]*");

    /** 买家对已完成托管订单给出的评价档位。 */
    public enum Rating {
        UNSPECIFIED(0),
        POSITIVE(1),
        NEUTRAL(2),
        NEGATIVE(3);

        private final int code;

        Rating(int code) {
            this.code = code;
        }

        public int code() {
            return code;
        }

        public static Rating fromCode(int code) {
            return switch (code) {
                case 1 -> POSITIVE;
                case 2 -> NEUTRAL;
                case 3 -> NEGATIVE;
                default -> UNSPECIFIED;
            };
        }
    }

    /** 卖家信用派生的风控与额度档位。 */
    public enum RiskTier {
        RESTRICTED("restricted"),
        NEW_OR_TRANSFERRED("new_or_transferred"),
        STANDARD("standard"),
        TRUSTED("trusted");

        private final String wireName;

        RiskTier(String wireName) {
            this.wireName = wireName;
        }

        public String wireName() {
            return wireName;
        }

        public static RiskTier fromWire(String wire) {
            if (wire == null) {
                return NEW_OR_TRANSFERRED;
            }
            return switch (wire) {
                case "restricted" -> RESTRICTED;
                case "standard" -> STANDARD;
                case "trusted" -> TRUSTED;
                default -> NEW_OR_TRANSFERRED;
            };
        }
    }

    /** 权威角色归属快照。 */
    public record RoleOwnership(String account, long ownerRevision) {}

    /** 查询角色当前权威持有账号与单调递增过户修订号 {@code owner_revision}。 */
    @FunctionalInterface
    public interface RoleOwnershipLookup {
        RoleOwnership lookup(long playerId) throws SQLException;
    }

    /** 一张合同的卖家：角色，以及卖出时持有它的账号与归属修订号。 */
    public record Seller(long playerId, String account, long ownerRevision) {
        boolean complete() {
            return playerId != 0 && ownerRevision != 0 && account != null && !account.isEmpty();
        }
    }

    /**
     * 卖家一次进游戏或挂货时的来源，取自 gate 签名的会话，不收客户端在请求里自报的。
     *
     * @param ip           公网来源地址，看不到时为空
     * @param deviceDigest 设备标识的摘要，没报时为空
     * @param existingOnly 没有档案就不登记。进游戏时用：从没卖过东西的人不为此建行，也不留下他的地址和设备
     */
    public record EnvironmentEvent(Seller seller, String ip, String deviceDigest, long observedAtMs, boolean existingOnly) {}

    /** 一笔经官方托管真实完成的成交。 */
    public record CompletedTradeFact(String orderId, Seller seller, long buyerPlayerId, String buyerAccount,
                                     long amountMinor, long settledAtMs) {
        /** 核一笔成交事实是否齐全，并拒绝自己买自己的。 */
        private void check() {
            if (orderId == null || orderId.isEmpty() || !seller.complete() || buyerPlayerId == 0) {
                throw new Refusal(INVALID);
            }
            if (seller.playerId() == buyerPlayerId || seller.account().equals(buyerAccount)) {
                throw new Refusal(SELF);
            }
        }
    }

    /** 买家在评价窗口内提交的一次店铺评价；{@code buyerIp}、{@code buyerDeviceDigest} 是评价那一刻买家会话的来源。 */
    public record ReviewRequest(CompletedTradeFact trade, String buyerIp, String buyerDeviceDigest, Rating rating,
                                String comment) {}

    /** 评价提交结果。 */
    public record ReviewSubmission(TradeSellerReviewRow review, TradeSellerCreditRow profile, boolean replayed) {}

    /**
     * 一次人工改信用的依据：谁、为什么、什么时候，谁批准的。{@code approver} 与 {@code approvalId} 同空同有（本机开发没经双人复核时都为空）。
     * JSON 键名就是 {@code cleared_credit_json.last_restore} 里的键名，改名等于改存储格式。
     */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public record Ruling(
            @JsonProperty("at_ms") long atMs,
            @JsonProperty("operator") String operator,
            @JsonProperty("reason") String reason,
            @JsonProperty("approver") String approver,
            @JsonProperty("approval_id") String approvalId) {
        public Ruling {
            operator = Objects.requireNonNullElse(operator, "");
            reason = Objects.requireNonNullElse(reason, "");
            approver = Objects.requireNonNullElse(approver, "");
            approvalId = Objects.requireNonNullElse(approvalId, "");
        }

        /** 与早先那一次是同一个批准号：是同一次处置的重放，不再改动。没有批准号的认不出重放。 */
        boolean replays(Ruling earlier) {
            return !approvalId.isEmpty() && approvalId.equals(earlier.approvalId);
        }

        @Override
        public String toString() {
            return "at_ms=" + atMs + " operator=" + ManualContractService.quoted(operator)
                    + " approval_id=" + ManualContractService.quoted(approvalId);
        }
    }

    /**
     * 这一任里异地换机清 0 时清掉的东西，误清时凭它补回。数目是累加的：误清之后主人换回旧设备会再清一次，只留最近一次的话，
     * 真正攒下的那份就被冲掉了。JSON 键名就是 {@code cleared_credit_json} 里的键名。
     */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    record ClearedCredit(
            @JsonProperty("completed_orders") long completedOrders,
            @JsonProperty("positive_reviews") long positiveReviews,
            @JsonProperty("neutral_reviews") long neutralReviews,
            @JsonProperty("known_devices") List<String> knownDevices,
            @JsonProperty("known_networks") List<String> knownNetworks,
            @JsonProperty("last_restore") Ruling lastRestore) {
        static final ClearedCredit NONE = new ClearedCredit(0, 0, 0, null, null, null);

        ClearedCredit {
            knownDevices = knownDevices == null ? List.of() : List.copyOf(knownDevices);
            knownNetworks = knownNetworks == null ? List.of() : List.copyOf(knownNetworks);
            lastRestore = lastRestore == null ? new Ruling(0, "", "", "", "") : lastRestore;
        }
    }

    /**
     * 一次人工改信用的结果。{@code before} / {@code after} 是这名角色现任的档案，不影响现任时两份相同；
     * {@code replayed} 非空：同一个批准号早就执行过，这次什么都没改，它是当时记下的依据。
     */
    public record Outcome(TradeSellerCreditRow before, TradeSellerCreditRow after, Ruling replayed) {}

    /** 卖家信用防刷分窗口与冷静期策略。 */
    public record Policy(
            long reviewWindowMs,
            long pairScoreWindowMs,
            int maxScoredReviewsPerPairInWindow,
            long minScoreAmountMinor,
            long postEnvChangeScoreCooldownMs) {

        public static Policy defaults() {
            return new Policy(
                    DEFAULT_REVIEW_WINDOW_MS,
                    DEFAULT_PAIR_SCORE_WINDOW_MS,
                    DEFAULT_MAX_SCORED_PAIR_REVIEWS,
                    0L,
                    0L);
        }

        public Policy normalized() {
            return new Policy(
                    reviewWindowMs == 0 ? DEFAULT_REVIEW_WINDOW_MS : reviewWindowMs,
                    pairScoreWindowMs == 0 ? DEFAULT_PAIR_SCORE_WINDOW_MS : pairScoreWindowMs,
                    maxScoredReviewsPerPairInWindow <= 0
                            ? DEFAULT_MAX_SCORED_PAIR_REVIEWS
                            : maxScoredReviewsPerPairInWindow,
                    minScoreAmountMinor,
                    postEnvChangeScoreCooldownMs);
        }

        /** 配置启动期范围校验，与 Go {@code SellerCreditConf.validate} 同口径。 */
        public void validate() {
            if (maxScoredReviewsPerPairInWindow < 0 || maxScoredReviewsPerPairInWindow > 10) {
                throw new IllegalArgumentException(
                        "game.trade.commerce.seller-credit.max-scored-reviews-per-pair-in-window ("
                                + maxScoredReviewsPerPairInWindow + ") must be within [0, 10]");
            }
            if (Long.compareUnsigned(reviewWindowMs, MAX_POLICY_WINDOW_MS) > 0) {
                throw new IllegalArgumentException("game.trade.commerce.seller-credit.review-window-ms must not exceed 90 days");
            }
            if (Long.compareUnsigned(pairScoreWindowMs, MAX_POLICY_WINDOW_MS) > 0) {
                throw new IllegalArgumentException("game.trade.commerce.seller-credit.pair-score-window-ms must not exceed 90 days");
            }
            if (Long.compareUnsigned(postEnvChangeScoreCooldownMs, MAX_POLICY_COOLDOWN_MS) > 0) {
                throw new IllegalArgumentException(
                        "game.trade.commerce.seller-credit.post-env-change-score-cooldown-ms must not exceed 30 days");
            }
        }
    }

    private final CommerceStore store;
    private final RoleOwnershipLookup ownership;
    private final Policy policy;
    private final LongSupplier clock;
    private final Runnable onCleared;

    /** @param onCleared 每清 0 一份信用回调一次（指标用） */
    public SellerCreditService(CommerceStore store, RoleOwnershipLookup ownership, Policy policy, LongSupplier clock,
                               Runnable onCleared) {
        this.store = Objects.requireNonNull(store, "store");
        this.ownership = Objects.requireNonNull(ownership, "ownership");
        this.policy = Objects.requireNonNull(policy, "policy").normalized();
        this.clock = Objects.requireNonNull(clock, "clock");
        this.onCleared = Objects.requireNonNull(onCleared, "onCleared");
    }

    /**
     * 把这次会话的来源网络与设备登记到 {@code seller} 的店铺信用上。来源只取 gate 签名的会话；看不到来源的会话（本机联调）不登记。
     */
    void recordSession(SessionContext session, Seller seller, boolean existingOnly, Deadline d) throws SQLException {
        if (session.getClientIp().isEmpty() && session.getClientDeviceDigest().isEmpty()) {
            return;
        }
        if (recordEnvironment(new EnvironmentEvent(seller, session.getClientIp(), session.getClientDeviceDigest(),
                clock.getAsLong(), existingOnly), d)) {
            log.info("[trade] seller credit cleared, unfamiliar device on an unfamiliar network: seller_id={} owner_revision={}",
                    Long.toUnsignedString(seller.playerId()), Long.toUnsignedString(seller.ownerRevision()));
        }
    }

    /**
     * 登记卖家一次来源，在陌生网段上出现陌生设备时把信用清 0：
     * <ul>
     *   <li>第一次只记基线；</li>
     *   <li>用过的设备换到任何网络：不影响，新网段记成常用（坐高铁回家、出差、切 5G / Wi-Fi）；</li>
     *   <li>没见过的设备出现在常用网段：不影响，设备记成常用（家里手机换电脑、在家换新手机）；</li>
     *   <li>没见过的设备出现在没见过的网段（私下卖号、外地借号、盗号换机）：成交、好评、中评与信用分清 0，常用设备与网段只留这一次的；
     *       差评与违约保留。清掉的留底，误清了由 {@link #restoreClearedCredit} 补回。</li>
     * </ul>
     * 来源没变时只有一次按主键的读，不开事务。
     *
     * @return 这次触发了清 0
     */
    public boolean recordEnvironment(EnvironmentEvent ev, Deadline d) throws SQLException {
        String ip = normalize(ev.ip());
        String device = normalize(ev.deviceDigest());
        if (!ev.seller().complete() || ip.isEmpty() && device.isEmpty()) {
            throw new Refusal(INVALID);
        }
        long seller = ev.seller().playerId();
        var stored = store.read(c -> profile(c, seller));
        // 这里是不加锁算的，只用来跳过没变的那些；要写就锁住之后重新读、重新算。
        if (stored == null && ev.existingOnly() || !observe(stored, ev, ip, device).updated()) {
            return false;
        }
        boolean cleared = store.transaction(d, c -> {
            lockLiveRoles(c, seller);
            var next = observe(profile(c, seller), ev, ip, device);
            if (next.updated()) {
                save(c, next.profile());
            }
            return next.cleared();
        });
        if (cleared) {
            onCleared.run();
        }
        return cleared;
    }

    /** {@code updated}：档案变了要存；{@code cleared}：这次触发了清 0。 */
    private record Observation(TradeSellerCreditRow.Builder profile, boolean updated, boolean cleared) {}

    private static Observation observe(TradeSellerCreditRow stored, EnvironmentEvent ev, String ip, String device) {
        var epoch = epochProfile(stored, ev.seller(), ev.observedAtMs());
        var p = epoch.profile().toBuilder();
        if (!epoch.current()) {
            return new Observation(p, false, false); // 前任的会话迟到了，与现任的信用无关
        }
        boolean updated = !ip.isEmpty() && !ip.equals(p.getLastIp());
        if (updated) {
            p.setLastIp(ip);
        }
        if (device.isEmpty()) {
            // 没报设备就不判，也不把这个网段记成常用：只有常用设备才能带进新网段，不然先不报设备登一次、再正常登录就绕过去了。
            return new Observation(p, updated, false);
        }
        String network = networkOf(ip);
        List<String> devices = strings(p.getKnownDevicesJson());
        List<String> networks = strings(p.getKnownNetworksJson());
        boolean strangeDevice = !devices.isEmpty() && !devices.contains(device);
        boolean strangeNetwork = !network.isEmpty() && !networks.isEmpty() && !networks.contains(network);
        boolean cleared = strangeDevice && strangeNetwork;
        if (cleared) {
            var kept = cleared(p);
            p.setClearedCreditJson(json(new ClearedCredit(
                    kept.completedOrders() + p.getCompletedOrders(),
                    kept.positiveReviews() + p.getPositiveReviews(),
                    kept.neutralReviews() + p.getNeutralReviews(),
                    mergeRecent(kept.knownDevices(), devices, MAX_KNOWN_DEVICES),
                    mergeRecent(kept.knownNetworks(), networks, MAX_KNOWN_NETWORKS),
                    kept.lastRestore())));
            // 刻意不清差评与违约，防止劣迹账号借异地换机洗白。
            p.setCompletedOrders(0).setPositiveReviews(0).setNeutralReviews(0).setEnvCreditCleared(true)
                    .setEnvResetCount(p.getEnvResetCount() + 1).setLastEnvChangedAtMs(ev.observedAtMs());
            devices = List.of();
            networks = List.of();
            recompute(p);
        }
        var nextDevices = mergeRecent(devices, List.of(device), MAX_KNOWN_DEVICES);
        var nextNetworks = network.isEmpty() ? networks : mergeRecent(networks, List.of(network), MAX_KNOWN_NETWORKS);
        if (!nextDevices.equals(devices) || !nextNetworks.equals(networks)) {
            p.setKnownDevicesJson(json(nextDevices)).setKnownNetworksJson(json(nextNetworks));
            updated = true;
        }
        return new Observation(p, updated, cleared);
    }

    /**
     * 卖家现任的店铺信用。只读：没有档案的按初始信用算一份回去，不写库。这时不知道当任从哪天开始，时刻给 0，客户端显示成未知。
     */
    public TradeSellerCreditRow getProfile(long sellerPlayerId) throws SQLException {
        if (sellerPlayerId == 0) {
            throw new Refusal(INVALID);
        }
        var owned = ownership.lookup(sellerPlayerId);
        if (owned == null || owned.ownerRevision() == 0 || owned.account().isEmpty()) {
            throw new Refusal(CONFLICT);
        }
        var stored = store.read(c -> profile(c, sellerPlayerId));
        return epochProfile(stored, new Seller(sellerPlayerId, owned.account(), owned.ownerRevision()), 0).profile();
    }

    /** 建单事务里读这名角色现任的信用。调用方已锁住他的角色行。 */
    TradeSellerCreditRow profileTx(Connection c, Seller seller) throws SQLException {
        return epochProfile(profile(c, seller.playerId()), seller, clock.getAsLong()).profile();
    }

    /**
     * 在合同结案的同一笔事务里给卖家加一笔真实成交；调用方已锁住卖家的角色行。一张合同从没结案变成结案只发生一次，成交数随它一起提交：
     * 不需要按订单去重的行，也不会合同结了、这一笔却没记上。合同属于前任时（角色已过户）不记到现任头上。
     */
    void recordCompletedTradeTx(Connection c, CompletedTradeFact fact) throws SQLException {
        fact.check();
        var epoch = epochProfile(profile(c, fact.seller().playerId()), fact.seller(), fact.settledAtMs());
        if (epoch.current()) {
            var p = epoch.profile().toBuilder();
            recompute(p.setCompletedOrders(p.getCompletedOrders() + 1));
            save(c, p);
        }
    }

    /**
     * 角色过户提交之后，把这名角色的信用整行换成新主人的初始档案，前任的账号、地址、设备与常用网段随之覆盖掉。
     * 调用方已锁住这名角色，且先抹过前任写的评价（{@link #forgetFormerBuyer}）。档案已经是新主人的就不动。
     */
    void onCharacterTransferredTx(Connection c, Seller newOwner, long nowMs) throws SQLException {
        if (!newOwner.complete()) {
            throw new Refusal(INVALID);
        }
        var stored = profile(c, newOwner.playerId());
        if (stored == null || Long.compareUnsigned(stored.getOwnerRevision(), newOwner.ownerRevision()) < 0) {
            save(c, initialProfile(newOwner, true, nowMs).toBuilder());
        }
    }

    /**
     * 过户提交之后、结案之前抹掉前任用这名角色写过的评价里的个人信息，新主人写的不动。条数跟着他买过多少东西走，没有上界，
     * 所以一批一笔事务，抹完才回；中途失败的话已抹的不重来。角色冻结之后前任写不进新的评价，所以抹得完。
     */
    void forgetFormerBuyer(long playerId, String newAccount, Deadline d) throws SQLException {
        if (playerId == 0 || newAccount.isEmpty()) {
            throw new Refusal(INVALID);
        }
        boolean more = true;
        while (more) {
            more = store.transaction(d, c -> {
                lockLiveRoles(c, playerId);
                return forgetBuyerTx(c, playerId, newAccount);
            });
        }
    }

    /**
     * 抹掉这名角色作为买家写过的评价里的账号、IP、设备与评语，订单号与评分留着；{@code keepAccount} 写的不动（换主传新主人的账号，删角传空）。
     * 按账号认「还没抹过」：写评价时账号必填，空的就是抹过的。一次只抹一批，回还有没有剩。
     */
    static boolean forgetBuyerTx(Connection c, long buyerPlayerId, String keepAccount) throws SQLException {
        return CommerceStore.execute(c,
                "UPDATE trade_seller_review SET buyer_account='',buyer_ip='',buyer_device_id='',comment='' "
                        + "WHERE buyer_player_id=? AND buyer_account NOT IN ('',?) LIMIT ?",
                buyerPlayerId, keepAccount, FORGET_BATCH_ROWS) == FORGET_BATCH_ROWS;
    }

    /** 买家对一笔已结案的官方托管订单评价。绑定卖出时的归属修订号：角色过户后的迟到评价只留痕，不影响新主人。 */
    public ReviewSubmission submitReview(ReviewRequest in, long nowMs, Deadline d) throws SQLException {
        var trade = in.trade();
        if (in.rating() == Rating.UNSPECIFIED) {
            throw new Refusal(INVALID);
        }
        trade.check();
        if (nowMs < trade.settledAtMs() || nowMs - trade.settledAtMs() > policy.reviewWindowMs()) {
            throw new Refusal(ENDED);
        }
        // 买家的角色行一起锁：评价行存着他的账号，删角清理跑过之后不能再写进去。
        return store.transaction(d, c -> {
            lockLiveRoles(c, trade.seller().playerId(), trade.buyerPlayerId());
            return submitReviewTx(c, in, nowMs);
        });
    }

    private ReviewSubmission submitReviewTx(Connection c, ReviewRequest in, long nowMs) throws SQLException {
        var trade = in.trade();
        var seller = trade.seller();
        var epoch = epochProfile(profile(c, seller.playerId()), seller, nowMs);
        var p = epoch.profile().toBuilder();
        var prior = CommerceStore.one(c, TradeSellerReviewRow.getDefaultInstance(), "trade_seller_review", "order_id=?",
                trade.orderId());
        if (prior != null) {
            if (prior.getRating() != in.rating().code() || prior.getBuyerPlayerId() != trade.buyerPlayerId()
                    || prior.getSellerPlayerId() != seller.playerId()) {
                throw new Refusal(REQUEST_CONFLICT);
            }
            return new ReviewSubmission(prior, p.build(), true);
        }
        String buyerKey = trade.buyerAccount().isEmpty()
                ? "player:" + Long.toUnsignedString(trade.buyerPlayerId()) : trade.buyerAccount();
        String buyerIp = normalize(in.buyerIp());
        String buyerDevice = normalize(in.buyerDeviceDigest());
        boolean positive = in.rating() == Rating.POSITIVE;
        // 卖出这一单的主人已经不是现任：只留痕。
        boolean counted = epoch.current()
                // 买卖双方同网络或同设备：自开小号。设备和卖家全部常用设备比；地址只和他最近一次的比，
                // 手机流量的出口地址许多人共用，和他用过的地址都比一遍会误伤真买家。
                && !(!buyerIp.isEmpty() && buyerIp.equals(p.getLastIp()))
                && !(!buyerDevice.isEmpty() && strings(p.getKnownDevicesJson()).contains(buyerDevice))
                // 低于最低计分金额的好评不涨分（防 1 银两刷五星）。
                && !(positive && Long.compareUnsigned(trade.amountMinor(), policy.minScoreAmountMinor()) < 0)
                // 同一买家账号、网络或设备在窗口内已经计过分。
                && countPairScoredReviews(c, seller, buyerKey, buyerIp, buyerDevice, nowMs)
                        < policy.maxScoredReviewsPerPairInWindow()
                // 清 0 之后的冷静期里，突击好评不涨分。
                && !(positive && policy.postEnvChangeScoreCooldownMs() > 0 && p.getLastEnvChangedAtMs() > 0
                        && nowMs >= p.getLastEnvChangedAtMs()
                        && nowMs - p.getLastEnvChangedAtMs() < policy.postEnvChangeScoreCooldownMs());
        var review = TradeSellerReviewRow.newBuilder()
                .setOrderId(trade.orderId())
                .setSellerPlayerId(seller.playerId())
                .setSellerOwnerRevision(seller.ownerRevision())
                .setBuyerPlayerId(trade.buyerPlayerId())
                .setBuyerAccount(buyerKey)
                .setBuyerIp(buyerIp)
                .setBuyerDeviceId(buyerDevice)
                .setRating(in.rating().code())
                .setCountedForScore(counted)
                .setComment(in.comment() == null ? "" : in.comment().strip())
                .setCreatedMs(nowMs)
                .build();
        CommerceStore.insert(c, "trade_seller_review", review);
        if (counted) {
            switch (in.rating()) {
                case POSITIVE -> p.setPositiveReviews(p.getPositiveReviews() + 1);
                case NEUTRAL -> p.setNeutralReviews(p.getNeutralReviews() + 1);
                default -> p.setNegativeReviews(p.getNegativeReviews() + 1);
            }
            recompute(p);
            save(c, p);
        }
        return new ReviewSubmission(review, p.build(), false);
    }

    private int countPairScoredReviews(Connection c, Seller seller, String buyerKey, String buyerIp, String buyerDevice,
                                       long nowMs) throws SQLException {
        return CommerceStore.queryInt(c,
                "SELECT COUNT(*) FROM (SELECT buyer_account,buyer_ip,buyer_device_id,counted_for_score FROM trade_seller_review "
                        + "WHERE seller_player_id=? AND seller_owner_revision=? AND created_ms>=? AND created_ms<=? "
                        + "ORDER BY created_ms DESC LIMIT ?) recent "
                        + "WHERE counted_for_score=1 AND (buyer_account=? OR (?<>'' AND buyer_ip=?) OR (?<>'' AND buyer_device_id=?))",
                seller.playerId(), seller.ownerRevision(), Math.max(0, nowMs - policy.pairScoreWindowMs()), nowMs,
                PAIR_REVIEW_SCAN_ROWS, buyerKey, buyerIp, buyerIp, buyerDevice, buyerDevice);
    }

    /**
     * 给合同的卖家记一次经人工核实的违约、欺诈或恶意拒付：扣信用分、降到受限档，凭证留底。违约的是前任时（角色已过户）只留凭证，不扣现任的分。
     * 一张合同最多一条：登记过的拒绝，撤销过的也不能再登记。{@code execute=false} 时只试算（同样加锁）。
     */
    Outcome recordViolation(long commerceId, Seller seller, Ruling ruling, boolean execute, Deadline d) throws SQLException {
        return applyRuling(seller, ruling, d, (c, before, current) -> {
            var prior = violation(c, commerceId);
            if (prior != null) {
                if (ruling.replays(recorded(prior))) {
                    return new Outcome(before, before, recorded(prior));
                }
                throw new NotAllowedException(prior.getRevokedMs() != 0
                        ? "合同 " + Long.toUnsignedString(commerceId) + " 的违约登记过又撤销了(" + revoked(prior) + ")，一张合同最多登记一次"
                        : "合同 " + Long.toUnsignedString(commerceId) + " 已登记过违约(" + recorded(prior) + ")，一张合同最多登记一次");
            }
            var after = before.toBuilder();
            if (current) {
                recompute(after.setViolationCount(before.getViolationCount() + 1));
            }
            if (execute) {
                CommerceStore.insert(c, "trade_seller_violation", TradeSellerViolationRow.newBuilder()
                        .setCommerceId(commerceId)
                        .setSellerPlayerId(seller.playerId())
                        .setSellerOwnerRevision(seller.ownerRevision())
                        .setSellerAccount(seller.account())
                        .setReason(ruling.reason())
                        .setRecordedMs(ruling.atMs())
                        .setOperator(ruling.operator())
                        .setApprover(ruling.approver())
                        .setApprovalId(ruling.approvalId())
                        .build());
                if (current) {
                    save(c, after);
                }
            }
            return new Outcome(before, after.build(), null);
        });
    }

    /**
     * 撤销登记错的那一次违约：凭证留着，标上撤销的依据；当初扣的是现任，就把那一次还给他。
     * 登记之后合同的卖家又改绑过（redirect）的，没有谁的分要还：改绑只在原来那名角色已换主、已删之后才做。
     */
    Outcome revokeViolation(long commerceId, Seller seller, Ruling ruling, boolean execute, Deadline d) throws SQLException {
        return applyRuling(seller, ruling, d, (c, before, current) -> {
            var violation = violation(c, commerceId);
            if (violation == null) {
                throw new NotAllowedException("合同 " + Long.toUnsignedString(commerceId) + " 没有登记过违约");
            }
            if (ruling.replays(revoked(violation))) {
                return new Outcome(before, before, revoked(violation));
            }
            if (violation.getRevokedMs() != 0) {
                throw new NotAllowedException("合同 " + Long.toUnsignedString(commerceId) + " 的违约已经撤销(" + revoked(violation) + ")");
            }
            boolean counted = current && before.getViolationCount() > 0 && seller.equals(new Seller(
                    violation.getSellerPlayerId(), violation.getSellerAccount(), violation.getSellerOwnerRevision()));
            var after = before.toBuilder();
            if (counted) {
                recompute(after.setViolationCount(before.getViolationCount() - 1));
            }
            if (execute) {
                // 条件里带 revoked_ms=0：合同的卖家改绑过时，两次撤销锁的可能不是同一名角色，靠它保证只有一次写得进去。
                if (CommerceStore.execute(c, "UPDATE trade_seller_violation SET revoke_reason=?,revoked_ms=?,revoke_operator=?,"
                                + "revoke_approver=?,revoke_approval_id=? WHERE commerce_id=? AND revoked_ms=0",
                        ruling.reason(), ruling.atMs(), ruling.operator(), ruling.approver(), ruling.approvalId(),
                        commerceId) != 1) {
                    throw new SQLException("seller violation was already revoked by another request, commerce_id=" + Long.toUnsignedString(commerceId));
                }
                if (counted) {
                    save(c, after);
                }
            }
            return new Outcome(before, after.build(), null);
        });
    }

    /**
     * 把误清的信用补回去，用在核实过这一任从头到尾是同一个人之后（换了设备又搬了家、运营商改了地址段）。清掉的成交、好评、中评加回现在的数目，
     * 信用分重新从 60 分的基准算，冷静期结束；原来的常用设备与网段也并回来，不然他一用回旧设备又会被清一次。差评与违约从没清过，不动。
     *
     * @param resetCount 操作人看过的清 0 次数：之后又清过一次，来的可能已经是别人，要重新核实
     */
    Outcome restoreClearedCredit(Seller seller, long resetCount, Ruling ruling, boolean execute, Deadline d)
            throws SQLException {
        return applyRuling(seller, ruling, d, (c, before, current) -> {
            String who = "卖家 " + Long.toUnsignedString(seller.playerId());
            if (!current) {
                throw new NotAllowedException(who + " 的角色在这张合同之后换过主人，请从现任主人卖出的合同发起");
            }
            var kept = cleared(before);
            if (ruling.replays(kept.lastRestore())) {
                return new Outcome(before, before, kept.lastRestore());
            }
            if (!before.getEnvCreditCleared()) {
                throw new NotAllowedException(who + " 的信用没有被清 0");
            }
            if (before.getEnvResetCount() != resetCount) {
                throw new VersionChangedException(who + " 的信用已被清 0 " + Long.toUnsignedString(before.getEnvResetCount())
                        + " 次，操作人核实的是第 " + Long.toUnsignedString(resetCount) + " 次");
            }
            var after = before.toBuilder()
                    .setCompletedOrders(before.getCompletedOrders() + kept.completedOrders())
                    .setPositiveReviews(before.getPositiveReviews() + kept.positiveReviews())
                    .setNeutralReviews(before.getNeutralReviews() + kept.neutralReviews())
                    .setKnownDevicesJson(json(mergeRecent(
                            kept.knownDevices(), strings(before.getKnownDevicesJson()), MAX_KNOWN_DEVICES)))
                    .setKnownNetworksJson(json(mergeRecent(
                            kept.knownNetworks(), strings(before.getKnownNetworksJson()), MAX_KNOWN_NETWORKS)))
                    .setEnvCreditCleared(false)
                    .setLastEnvChangedAtMs(0)
                    .setClearedCreditJson(json(new ClearedCredit(0, 0, 0, null, null, ruling)));
            recompute(after);
            if (execute) {
                save(c, after);
            }
            return new Outcome(before, after.build(), null);
        });
    }

    /** 不加锁读这名角色这一任被清 0 的次数，没有档案回 0。给操作人看，补回时要原样带回来。 */
    long envResetCount(long sellerPlayerId) throws SQLException {
        var stored = store.read(c -> profile(c, sellerPlayerId));
        return stored == null ? 0 : stored.getEnvResetCount();
    }

    @FunctionalInterface
    private interface RulingWork {
        /** @param current 卖出那张合同的人就是现任 */
        Outcome apply(Connection c, TradeSellerCreditRow before, boolean current) throws SQLException;
    }

    /** 三种人工改信用的共同外壳：锁住卖家，读出这名角色现任的档案，交给 work 判断、修改与保存。 */
    private Outcome applyRuling(Seller seller, Ruling ruling, Deadline d, RulingWork work) throws SQLException {
        if (!seller.complete() || ruling.atMs() == 0) {
            throw new Refusal(INVALID);
        }
        return store.transaction(d, c -> {
            lockLiveRoles(c, seller.playerId());
            var epoch = epochProfile(profile(c, seller.playerId()), seller, ruling.atMs());
            return work.apply(c, epoch.profile(), epoch.current());
        });
    }

    /** 信用事务的第一把锁。角色已删就拒绝：删角清理已经跑过，再写就把清掉的账号、IP、设备又写回去。 */
    private static void lockLiveRoles(Connection c, long... players) throws SQLException {
        var live = CommerceStore.lockRoles(c, players);
        for (long player : players) {
            if (!live.contains(player)) {
                throw new Refusal(CONFLICT);
            }
        }
    }

    /** {@code current=false}：档案属于更晚的一任，这件事是前任的，调用方不能改它。 */
    private record Epoch(TradeSellerCreditRow profile, boolean current) {}

    /** 给出 seller 这一任的档案。没有档案就按初始信用算一份，只算不写：档案在第一次改动时才落库，查看别人的信用不会给他建行。 */
    private static Epoch epochProfile(TradeSellerCreditRow stored, Seller seller, long nowMs) {
        if (stored == null) {
            return new Epoch(initialProfile(seller, seller.ownerRevision() != 1, nowMs), true);
        }
        int order = Long.compareUnsigned(stored.getOwnerRevision(), seller.ownerRevision());
        if (order > 0) {
            return new Epoch(stored, false);
        }
        // 换了人，从初始信用重新积累。修订号没变而账号变了是异常或后台修复，同样按换人处理。
        return new Epoch(order < 0 || !stored.getOwnerAccount().equals(seller.account())
                ? initialProfile(seller, true, nowMs) : stored, true);
    }

    private static TradeSellerCreditRow initialProfile(Seller seller, boolean ownershipChanged, long nowMs) {
        return TradeSellerCreditRow.newBuilder()
                .setSellerPlayerId(seller.playerId())
                .setOwnerAccount(seller.account())
                .setOwnerRevision(seller.ownerRevision())
                .setOwnershipChanged(ownershipChanged)
                .setOwnershipChangedAtMs(ownershipChanged ? nowMs : 0)
                .setEpochStartedAtMs(nowMs)
                .setCreditScore(INITIAL_SCORE)
                .setStarRatingTenths(INITIAL_STAR_TENTHS)
                .setRiskTier(RiskTier.NEW_OR_TRANSFERRED.wireName())
                .build();
    }

    private static void recompute(TradeSellerCreditRow.Builder p) {
        // 清过 0 的从 0 分重新攒，不回到 60。
        long score = (p.getEnvCreditCleared() ? 0 : INITIAL_SCORE) + p.getPositiveReviews() * POSITIVE_DELTA
                - p.getNegativeReviews() * NEGATIVE_PENALTY - p.getViolationCount() * VIOLATION_PENALTY;
        int credit = (int) Math.max(0, Math.min(100, score));
        long rated = p.getPositiveReviews() + p.getNeutralReviews() + p.getNegativeReviews();
        int positiveBps = rated == 0 ? 0 : (int) (p.getPositiveReviews() * 10000 / rated);
        boolean untouched = !p.getEnvCreditCleared() && rated == 0 && p.getViolationCount() == 0;
        long completed = p.getCompletedOrders();
        RiskTier tier;
        if (p.getViolationCount() > 0 || credit < 40) {
            tier = RiskTier.RESTRICTED;
        } else if (completed < 5 || (p.getOwnershipChanged() || p.getEnvCreditCleared()) && completed < 10) {
            tier = RiskTier.NEW_OR_TRANSFERRED;
        } else if (completed >= 20 && credit >= 85 && positiveBps >= 9500) {
            tier = RiskTier.TRUSTED;
        } else {
            tier = RiskTier.STANDARD;
        }
        p.setCreditScore(credit)
                .setPositiveRateBps(positiveBps)
                .setStarRatingTenths(untouched ? INITIAL_STAR_TENTHS : 10 + (credit * 40 + 50) / 100)
                .setRiskTier(tier.wireName());
    }

    /** 要保守对待的卖家：受限档，以及刚换过主人或刚被清 0、还没重新攒够成交的。 */
    static boolean guarded(TradeSellerCreditRow p) {
        return switch (RiskTier.fromWire(p.getRiskTier())) {
            case RESTRICTED -> true;
            case NEW_OR_TRANSFERRED -> p.getOwnershipChanged() || p.getEnvCreditCleared();
            default -> false;
        };
    }

    static boolean isTrusted(TradeSellerCreditRow p) {
        return RiskTier.fromWire(p.getRiskTier()) == RiskTier.TRUSTED;
    }

    private static TradeSellerCreditRow profile(Connection c, long sellerPlayerId) throws SQLException {
        return CommerceStore.one(c, TradeSellerCreditRow.getDefaultInstance(), PROFILE_TABLE, "seller_player_id=?",
                sellerPlayerId);
    }

    private void save(Connection c, TradeSellerCreditRow.Builder profile) throws SQLException {
        CommerceStore.upsert(c, PROFILE_TABLE, profile.setUpdatedMs(clock.getAsLong()).build());
    }

    private static TradeSellerViolationRow violation(Connection c, long commerceId) throws SQLException {
        return CommerceStore.one(c, TradeSellerViolationRow.getDefaultInstance(), "trade_seller_violation", "commerce_id=?",
                commerceId);
    }

    private static Ruling recorded(TradeSellerViolationRow v) {
        return new Ruling(v.getRecordedMs(), v.getOperator(), v.getReason(), v.getApprover(), v.getApprovalId());
    }

    private static Ruling revoked(TradeSellerViolationRow v) {
        return new Ruling(v.getRevokedMs(), v.getRevokeOperator(), v.getRevokeReason(), v.getRevokeApprover(),
                v.getRevokeApprovalId());
    }

    private static String normalize(String raw) {
        return raw == null ? "" : raw.strip().toLowerCase(Locale.ROOT);
    }

    /**
     * 来源地址所在的网段：IPv4 前 24 位，IPv6 前 48 位，认不出的回空。判「换没换地方」按网段比：家用宽带重拨、手机流量每次拿到的地址都不同，
     * 按完整地址比，卖家在家开一台新电脑就可能被清 0。
     */
    static String networkOf(String ip) {
        if (!IP_LITERAL.matcher(ip).matches()) {
            return ""; // 只收字面地址，InetAddress 不会为它们查 DNS
        }
        try {
            byte[] raw = InetAddress.getByName(ip).getAddress();
            int kept = raw.length == 4 ? 3 : 6;
            Arrays.fill(raw, kept, raw.length, (byte) 0);
            return InetAddress.getByAddress(raw).getHostAddress() + "/" + kept * 8;
        } catch (UnknownHostException invalid) {
            return "";
        }
    }

    /** 把 newer 依次接到 older 后面（已经有的挪到最后），超过 limit 时丢掉最久没用过的。 */
    private static List<String> mergeRecent(List<String> older, List<String> newer, int limit) {
        var merged = new LinkedHashSet<>(older);
        for (String value : newer) {
            merged.remove(value);
            merged.add(value);
        }
        var all = List.copyOf(merged);
        return all.subList(Math.max(0, all.size() - limit), all.size());
    }

    private static String json(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (JsonProcessingException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /** 解档案里存成 JSON 的列。解不开当成还没有记录：下一次来源重新记起，不因为坏数据把人清 0，也不让他的信用读不出来。 */
    private static <T> T decode(String raw, TypeReference<T> type, T empty) {
        try {
            T value = raw.isEmpty() ? empty : JSON.readValue(raw, type);
            return value == null ? empty : value;
        } catch (JsonProcessingException damaged) {
            return empty;
        }
    }

    private static List<String> strings(String raw) {
        return decode(raw, new TypeReference<List<String>>() {}, List.of());
    }

    private static ClearedCredit cleared(com.game.trade.store.pb.TradeSellerCreditRowOrBuilder p) {
        return decode(p.getClearedCreditJson(), new TypeReference<ClearedCredit>() {}, ClearedCredit.NONE);
    }

    /**
     * 从已结案（{@code SETTLED}）的官方托管合同提取卖家信用成交事实；
     * 仅统计固定价寄售（kind=3）、集市撮合子单（kind=4/side=0）、拍卖（kind=5）与非角色人民币寄售（kind=6）；
     * 刻意排除当面交易（kind=2，防熟人互刷）与角色过户（kind=6 且 character_player_id!=0，走过户清空链路）。
     */
    public static Optional<CompletedTradeFact> settledTradeFact(
            TradeCommerceRow row, TradeCommerceWorkflow workflow, long settledAtMs) {
        if (row == null || workflow == null || row.getStatus() != SETTLED || row.getSellerPlayerId() == 0) {
            return Optional.empty();
        }
        String orderId = "commerce:" + Long.toUnsignedString(row.getCommerceId());
        long buyerId;
        long amount;
        switch (row.getKind()) {
            case 3 -> {
                buyerId = row.getBuyerPlayerId();
                amount = row.getUnitPrice();
            }
            case 4 -> {
                if (row.getSide() != 0) {
                    return Optional.empty();
                }
                buyerId = row.getBuyerPlayerId();
                long qty = Integer.toUnsignedLong(row.getQuantity());
                if (qty > 0 && Long.compareUnsigned(row.getUnitPrice(), Long.divideUnsigned(-1L, qty)) > 0) {
                    amount = -1L;
                } else {
                    amount = row.getUnitPrice() * qty;
                }
            }
            case 5 -> {
                buyerId = workflow.getHighestBidder();
                amount = workflow.getHighestBid();
            }
            case 6 -> {
                if (!workflow.hasRmb() || workflow.getRmb().getCharacterPlayerId() != 0) {
                    return Optional.empty();
                }
                buyerId = row.getBuyerPlayerId();
                amount = workflow.getRmb().getPriceFen();
                if (!workflow.getRmb().getMallOrderId().isEmpty()) {
                    orderId = workflow.getRmb().getMallOrderId();
                }
            }
            default -> {
                return Optional.empty();
            }
        }
        if (buyerId == 0 || buyerId == row.getSellerPlayerId()) {
            return Optional.empty();
        }
        Seller seller = sellerOf(row, workflow);
        String buyerAcct = workflow.getBuyerIdentity().getAccount();
        if (row.getKind() == 6 && buyerAcct.isEmpty()) {
            buyerAcct = workflow.getRmb().getBuyerAccount();
        }
        if (!seller.complete() || !buyerAcct.isEmpty() && seller.account().equals(buyerAcct)) {
            return Optional.empty();
        }
        return Optional.of(new CompletedTradeFact(orderId, seller, buyerId, buyerAcct, amount, settledAtMs));
    }

    /** 合同的卖家与他建单时的账号、归属修订号；人民币寄售缺统一身份时取条款里冻结的那份。缺了的是空值，用 {@link Seller#complete} 判。 */
    static Seller sellerOf(TradeCommerceRow row, TradeCommerceWorkflow workflow) {
        String account = workflow.getSellerIdentity().getAccount();
        long revision = workflow.getSellerIdentity().getOwnerRevision();
        if (row.getKind() == 6) {
            if (account.isEmpty()) {
                account = workflow.getRmb().getSellerAccount();
            }
            if (revision == 0) {
                revision = workflow.getRmb().getSellerOwnerRevision();
            }
        }
        return new Seller(row.getSellerPlayerId(), account, revision);
    }

    /** 对外脱敏视图：不带账号、IP、设备与常用网段。 */
    public static SellerCreditView toView(TradeSellerCreditRow p) {
        return SellerCreditView.newBuilder()
                .setSellerPlayerId(p.getSellerPlayerId())
                .setOwnerRevision(p.getOwnerRevision())
                .setOwnershipChanged(p.getOwnershipChanged())
                .setOwnershipChangedAtMs(p.getOwnershipChangedAtMs())
                .setEpochStartedAtMs(p.getEpochStartedAtMs())
                .setCompletedOrders(p.getCompletedOrders())
                .setPositiveReviews(p.getPositiveReviews())
                .setNeutralReviews(p.getNeutralReviews())
                .setNegativeReviews(p.getNegativeReviews())
                .setViolationCount(p.getViolationCount())
                .setEnvCreditCleared(p.getEnvCreditCleared())
                .setEnvResetCount(p.getEnvResetCount())
                .setLastEnvChangedAtMs(p.getLastEnvChangedAtMs())
                .setCreditScore(p.getCreditScore())
                .setStarRatingTenths(p.getStarRatingTenths())
                .setPositiveRateBps(p.getPositiveRateBps())
                .setRiskTier(p.getRiskTier())
                .build();
    }

    /** 直读权威 {@code player} 表的角色持有者账号与 {@code owner_revision}。 */
    public static final class SqlRoleOwnershipLookup implements RoleOwnershipLookup {
        private static final String QUERY = "SELECT account, owner_revision FROM player WHERE player_id=?";
        private final DataSource source;

        public SqlRoleOwnershipLookup(DataSource source) {
            this.source = Objects.requireNonNull(source, "角色归属数据源未装配");
        }

        @Override
        public RoleOwnership lookup(long playerId) throws SQLException {
            if (playerId == 0) {
                throw new CommerceRules.Refusal(INVALID);
            }
            try (Connection c = source.getConnection();
                    PreparedStatement stmt = c.prepareStatement(QUERY)) {
                stmt.setQueryTimeout(2);
                stmt.setObject(1, com.game.common.player.PlayerRouteAuthority.u64(playerId));
                try (var rs = stmt.executeQuery()) {
                    if (!rs.next()) {
                        throw new CommerceRules.Refusal(COUNTERPARTY_UNKNOWN);
                    }
                    String account = rs.getString(1);
                    String rawRev = rs.getString(2);
                    long revision = rawRev == null ? 0L : Long.parseUnsignedLong(rawRev);
                    return new RoleOwnership(account == null ? "" : account, revision);
                }
            }
        }
    }
}
