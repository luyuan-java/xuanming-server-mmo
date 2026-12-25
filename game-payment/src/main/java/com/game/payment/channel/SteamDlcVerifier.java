package com.game.payment.channel;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.game.common.deadline.Deadline;
import com.game.payment.channel.ChannelTypes.ChannelException;
import com.game.payment.channel.ChannelTypes.Payment;
import com.game.payment.channel.ChannelTypes.Revocation;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.Map;

/**
 * Batch B5：Steam 透明支持者 DLC 权益核验与 M-8 渠道发行形态门禁矩阵（对齐 Go {@code payment/internal/channel/steam_dlc.go}）。
 *
 * <ol>
 *   <li>{@code SteamDlcVerifier}：调用 Steam Partner Web API {@code ISteamUser/CheckAppOwnership/v3/}
 *       核验玩家对「留灯院创始支持者典藏包」等透明 DLC 的归属权与退款撤回状态；
 *       单次发放完全复用 90 天仙途季享卡 + 3×3402 形象卡 + {@code CosmeticShowcase#13} 阵纹 + 称谓（0 战力加成），
 *       并由 {@code steam-dlc:<app_id>:<steam_id>} 确定性单号保证幂等发放与退款撤销。</li>
 *   <li>{@link DistributionPolicy}（M-8 零拒审红线）：
 *       国内无版号小游戏物理关闭全部 IAP/赠礼/DLC 仅留受控流量主 IAA；
 *       Steam PC 允许官方 IAP/赠礼/透明 DLC 并物理禁用全部激励视频；
 *       海外 iOS/Android 允许官方商店 IAP/赠礼并禁用 Steam DLC；
 *       全渠道永久禁止任何外链切支付/个人收款码，未知渠道一律 fail-closed 全关闭。</li>
 * </ol>
 *
 * <p>两版都还没有生产调用方：要先有海外 / Steam 开发者账号。接线时发放的幂等键必须是交易号（同一 Steam 账号换角色只能领一次），
 * 撤回与重新购买要带只增的修订号（mmorpg {@code docs/design/fair-monetization-v2-asset-seams.md} §3）。
 */
public final class SteamDlcVerifier {

    public static final String NAME_STEAM_DLC = "steam_dlc";

    /** 对应「留灯院创始支持者典藏包」透明支持者 DLC（0 战力加成）。 */
    public static final String FOUNDER_SUPPORTER_DLC_SKU = "sku_steam_founder_lamp_pack";

    public static final String DIST_WECHAT_MINIGAME_UNLICENSED = "wechat_minigame_unlicensed";
    public static final String DIST_DOUYIN_MINIGAME_UNLICENSED = "douyin_minigame_unlicensed";
    public static final String DIST_GLOBAL_IOS = "global_ios";
    public static final String DIST_GLOBAL_ANDROID = "global_android";
    public static final String DIST_STEAM_PC = "steam_pc";

    private static final String DEFAULT_BASE_URL = "https://partner.steam-api.com";
    private static final long REQUEST_BUDGET_MILLIS = 5_000L;
    private static final ObjectMapper JSON = new ObjectMapper();

    /** 单个透明 DLC 的固定绑定发放清单（纯外观/便利，0 数值加成）。 */
    public record GrantBundle(
            String sku,
            int dlcAppId,
            int lightCardSeasonDays,
            int appearanceCardItemId,
            int appearanceCardCount,
            int showcaseCosmeticId,
            String founderTitleKey,
            long priceMinorCny,
            long priceMinorUsd) {}

    /** 返回现役 Steam 透明 DLC 清单。 */
    public static Map<Integer, GrantBundle> defaultCatalog(int founderDlcAppId) {
        if (founderDlcAppId <= 0) {
            return Map.of();
        }
        return Map.of(
                founderDlcAppId,
                new GrantBundle(
                        FOUNDER_SUPPORTER_DLC_SKU,
                        founderDlcAppId,
                        90,
                        3402,
                        3,
                        13,
                        "title_founder_lamp",
                        4800L,
                        699L));
    }

    public record Config(
            String baseUrl,
            String publisherApiKey,
            int founderDlcAppId,
            HttpClient httpClient,
            Clock clock) {}

    /** 统一支付 / 撤回事件投影，供 payment/mall 核心消费。 */
    public record Projection(Payment payment, Revocation revocation, boolean granted) {}

    public record Ownership(
            String steamId,
            int dlcAppId,
            boolean owned,
            boolean permanent,
            Instant purchasedAt,
            String transactionId,
            GrantBundle bundle,
            boolean revoked) {

        /** 将 Steam DLC 核验结果转成统一支付或撤回事件。 */
        public Projection toPaymentOrRevocation(long playerId, Instant observedAt) {
            if (revoked) {
                Revocation rev = new Revocation(
                        transactionId,
                        "",
                        "",
                        true,
                        observedAt,
                        "steam_dlc_ownership_revoked",
                        null);
                return new Projection(null, rev, false);
            }
            if (!owned) {
                return new Projection(null, null, false);
            }
            Payment payment = new Payment(
                    transactionId,
                    "",
                    transactionId + ":" + Long.toUnsignedString(playerId),
                    bundle.priceMinorCny(),
                    "CNY",
                    purchasedAt,
                    bundle.sku(),
                    true,
                    0L,
                    "",
                    "",
                    "",
                    false,
                    false,
                    "",
                    "");
            return new Projection(payment, null, true);
        }
    }

    /** M-8 发行渠道功能门禁策略；{@code externalPaymentAllowed} 恒为 {@code false}（零外链切支付红线）。 */
    public record DistributionPolicy(
            String channel,
            boolean iapEnabled,
            boolean giftingEnabled,
            boolean steamDlcEnabled,
            boolean rewardedAdAllowed,
            boolean externalPaymentAllowed) {

        public DistributionPolicy {
            channel = channel == null ? "" : channel;
            if (externalPaymentAllowed) {
                throw new IllegalArgumentException("external payment is permanently forbidden");
            }
        }
    }

    /** 返回各发行形态的权威功能开关；未知渠道一律 fail-closed 全关闭。 */
    public static DistributionPolicy resolveDistributionPolicy(String channel) {
        String normalized = channel == null ? "" : channel.trim();
        return switch (normalized) {
            case DIST_WECHAT_MINIGAME_UNLICENSED, DIST_DOUYIN_MINIGAME_UNLICENSED ->
                    new DistributionPolicy(normalized, false, false, false, true, false);
            case DIST_STEAM_PC ->
                    new DistributionPolicy(normalized, true, true, true, false, false);
            case DIST_GLOBAL_IOS, DIST_GLOBAL_ANDROID ->
                    new DistributionPolicy(normalized, true, true, false, true, false);
            default ->
                    new DistributionPolicy(normalized, false, false, false, false, false);
        };
    }

    private final String baseUrl;
    private final String apiKey;
    private final Map<Integer, GrantBundle> catalog;
    private final HttpClient httpClient;
    private final Clock clock;

    public SteamDlcVerifier(Config cfg) {
        if (cfg == null || cfg.publisherApiKey() == null || cfg.publisherApiKey().isBlank()) {
            throw new IllegalArgumentException("steam_dlc: publisher api key is required");
        }
        if (cfg.founderDlcAppId() <= 0) {
            throw new IllegalArgumentException("steam_dlc: founder dlc app id is required");
        }
        String base = cfg.baseUrl() == null ? "" : cfg.baseUrl().trim().replaceAll("/+$", "");
        this.baseUrl = base.isEmpty() ? DEFAULT_BASE_URL : base;
        this.apiKey = cfg.publisherApiKey().trim();
        this.catalog = defaultCatalog(cfg.founderDlcAppId());
        this.httpClient = cfg.httpClient() != null ? cfg.httpClient() : ChannelCrypto.newHttpClient();
        this.clock = cfg.clock() != null ? cfg.clock() : Clock.systemUTC();
    }

    /**
     * 向 Steam Partner API 核验指定 SteamID 是否仍持有该 DLC；
     * {@code previouslyGranted=true} 且 Steam 返回 {@code ownsapp=false} 时标记 {@code revoked=true}，驱动退款回收链路。
     */
    public Ownership verifyOwnership(String rawSteamId, int dlcAppId, boolean previouslyGranted)
            throws ChannelException {
        String steamId = rawSteamId == null ? "" : rawSteamId.trim();
        if (!ChannelCrypto.allDigits(steamId)) {
            throw new ChannelException(ChannelException.Kind.OTHER, "steam_dlc: steam_id must be numeric");
        }
        GrantBundle bundle = catalog.get(dlcAppId);
        if (bundle == null) {
            throw new ChannelException(ChannelException.Kind.OTHER, "steam_dlc: unknown dlc app id " + dlcAppId);
        }
        String query = "key=" + URLEncoder.encode(apiKey, StandardCharsets.UTF_8)
                + "&steamid=" + steamId
                + "&appid=" + Integer.toUnsignedString(dlcAppId);
        URI uri = URI.create(baseUrl + "/ISteamUser/CheckAppOwnership/v3/?" + query);
        HttpRequest req = HttpRequest.newBuilder(uri)
                .GET()
                .build();
        ChannelCrypto.HttpResult resp = ChannelCrypto.send(httpClient, req, Deadline.after(REQUEST_BUDGET_MILLIS));
        if (resp.status() != 200) {
            throw new ChannelException(NAME_STEAM_DLC, "CheckAppOwnership", resp.status(), Integer.toString(resp.status()));
        }
        JsonNode root;
        try {
            root = JSON.readTree(resp.body());
        } catch (IOException e) {
            throw new ChannelException(ChannelException.Kind.OTHER, "steam_dlc: invalid json", e);
        }
        if (root == null || !root.isObject() || !root.path("appownership").isObject()) {
            throw new ChannelException(ChannelException.Kind.OTHER, "steam_dlc: invalid json");
        }
        JsonNode ownership = root.path("appownership");
        String result = ownership.path("result").asText("");
        if (!result.isEmpty() && !"OK".equalsIgnoreCase(result)) {
            throw new ChannelException(NAME_STEAM_DLC, "CheckAppOwnership", resp.status(), result);
        }
        boolean ownsApp = ownership.path("ownsapp").asBoolean(false);
        boolean permanent = ownership.path("permanent").asBoolean(false);
        Instant purchasedAt = parseTimestamp(ownership.path("timestamp").asText(""));
        if (purchasedAt == null && ownsApp) {
            purchasedAt = clock.instant();
        }
        String txId = "steam-dlc:" + Integer.toUnsignedString(dlcAppId) + ":" + steamId;
        boolean revoked = previouslyGranted && !ownsApp;
        return new Ownership(steamId, dlcAppId, ownsApp, permanent, purchasedAt, txId, bundle, revoked);
    }

    private static Instant parseTimestamp(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return OffsetDateTime.parse(raw.trim()).toInstant();
        } catch (DateTimeParseException ignored) {
            return null;
        }
    }
}
