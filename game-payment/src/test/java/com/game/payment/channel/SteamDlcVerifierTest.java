package com.game.payment.channel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.game.payment.channel.ChannelTypes.ChannelException;
import com.sun.net.httpserver.HttpServer;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** Steam 透明支持者 DLC 核验与 M-8 发行渠道门禁矩阵单测（对齐 Go {@code steam_dlc_test.go}）。 */
class SteamDlcVerifierTest {

    @Test
    void verifyOwnership_grantAndRefundRevocation() throws Exception {
        AtomicBoolean owned = new AtomicBoolean(true);
        AtomicReference<String> customBody = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/ISteamUser/CheckAppOwnership/v3/", exchange -> {
            String query = exchange.getRequestURI().getRawQuery();
            if (query == null || !query.contains("key=secret-publisher-key") || !query.contains("appid=3100001")) {
                exchange.sendResponseHeaders(403, -1);
                exchange.close();
                return;
            }
            String body = customBody.get();
            if (body == null) {
                body = owned.get()
                        ? "{\"appownership\":{\"ownsapp\":true,\"permanent\":true,\"timestamp\":\"2026-11-27T10:00:00Z\",\"result\":\"OK\"}}"
                        : "{\"appownership\":{\"ownsapp\":false,\"permanent\":false,\"result\":\"OK\"}}";
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            Instant fixedNow = Instant.parse("2026-11-28T00:00:00Z");
            SteamDlcVerifier verifier = new SteamDlcVerifier(new SteamDlcVerifier.Config(
                    baseUrl, "secret-publisher-key", 3100001, null, Clock.fixed(fixedNow, ZoneOffset.UTC)));

            // 1. 首次核验通过：映射「留灯院创始支持者典藏包」90天季享卡 + 3×3402 + CosmeticShowcase#13 + 称谓
            SteamDlcVerifier.Ownership res = verifier.verifyOwnership("76561198012345678", 3100001, false);
            assertThat(res.owned()).isTrue();
            assertThat(res.permanent()).isTrue();
            assertThat(res.revoked()).isFalse();
            assertThat(res.purchasedAt()).isEqualTo(Instant.parse("2026-11-27T10:00:00Z"));
            assertThat(res.bundle().lightCardSeasonDays()).isEqualTo(90);
            assertThat(res.bundle().appearanceCardItemId()).isEqualTo(3402);
            assertThat(res.bundle().appearanceCardCount()).isEqualTo(3);
            assertThat(res.bundle().showcaseCosmeticId()).isEqualTo(13);
            assertThat(res.bundle().founderTitleKey()).isEqualTo("title_founder_lamp");

            SteamDlcVerifier.Projection granted = res.toPaymentOrRevocation(99001L, fixedNow);
            assertThat(granted.granted()).isTrue();
            assertThat(granted.revocation()).isNull();
            assertThat(granted.payment().transactionId()).isEqualTo("steam-dlc:3100001:76561198012345678");
            assertThat(granted.payment().orderId()).isEqualTo("steam-dlc:3100001:76561198012345678:99001");
            assertThat(granted.payment().productId()).isEqualTo(SteamDlcVerifier.FOUNDER_SUPPORTER_DLC_SKU);
            assertThat(granted.payment().amountMinor()).isEqualTo(4800L);
            assertThat(granted.payment().currency()).isEqualTo("CNY");
            assertThat(granted.payment().storePriced()).isTrue();

            // 2. 退款后复查（previouslyGranted=true 且 ownsapp=false）触发撤回钩子
            owned.set(false);
            SteamDlcVerifier.Ownership revRes = verifier.verifyOwnership("76561198012345678", 3100001, true);
            assertThat(revRes.owned()).isFalse();
            assertThat(revRes.revoked()).isTrue();
            SteamDlcVerifier.Projection revoked = revRes.toPaymentOrRevocation(99001L, fixedNow);
            assertThat(revoked.granted()).isFalse();
            assertThat(revoked.payment()).isNull();
            assertThat(revoked.revocation()).isNotNull();
            assertThat(revoked.revocation().revoked()).isTrue();
            assertThat(revoked.revocation().transactionId()).isEqualTo("steam-dlc:3100001:76561198012345678");
            assertThat(revoked.revocation().detail()).isEqualTo("steam_dlc_ownership_revoked");

            // 3. 异常入参、未知 appid 与非 OK 结果 fail-closed
            assertThatThrownBy(() -> verifier.verifyOwnership("not-a-steam-id", 3100001, false))
                    .isInstanceOf(ChannelException.class);
            assertThatThrownBy(() -> verifier.verifyOwnership("76561198012345678", 9999999, false))
                    .isInstanceOf(ChannelException.class);
            customBody.set("{\"appownership\":{\"result\":\"FAIL\"}}");
            assertThatThrownBy(() -> verifier.verifyOwnership("76561198012345678", 3100001, false))
                    .isInstanceOf(ChannelException.class)
                    .hasMessageContaining("FAIL");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void distributionPolicy_m8ComplianceMatrix() {
        // 国内无版号小游戏：严禁露出任何 IAP / 赠礼 / DLC / 外链支付
        for (String ch : new String[] {
                SteamDlcVerifier.DIST_WECHAT_MINIGAME_UNLICENSED,
                SteamDlcVerifier.DIST_DOUYIN_MINIGAME_UNLICENSED
        }) {
            SteamDlcVerifier.DistributionPolicy p = SteamDlcVerifier.resolveDistributionPolicy(ch);
            assertThat(p.iapEnabled()).isFalse();
            assertThat(p.giftingEnabled()).isFalse();
            assertThat(p.steamDlcEnabled()).isFalse();
            assertThat(p.externalPaymentAllowed()).isFalse();
            assertThat(p.rewardedAdAllowed()).isTrue();
        }
        // Steam PC：允许 IAP / 赠礼 / 透明 DLC，物理禁激励视频、禁外链支付
        SteamDlcVerifier.DistributionPolicy steam =
                SteamDlcVerifier.resolveDistributionPolicy(SteamDlcVerifier.DIST_STEAM_PC);
        assertThat(steam.iapEnabled()).isTrue();
        assertThat(steam.giftingEnabled()).isTrue();
        assertThat(steam.steamDlcEnabled()).isTrue();
        assertThat(steam.rewardedAdAllowed()).isFalse();
        assertThat(steam.externalPaymentAllowed()).isFalse();

        // 海外 iOS / Android：允许官方商店 IAP / 赠礼，禁 Steam DLC 与外链支付
        for (String ch : new String[] {
                SteamDlcVerifier.DIST_GLOBAL_IOS,
                SteamDlcVerifier.DIST_GLOBAL_ANDROID
        }) {
            SteamDlcVerifier.DistributionPolicy p = SteamDlcVerifier.resolveDistributionPolicy(ch);
            assertThat(p.iapEnabled()).isTrue();
            assertThat(p.giftingEnabled()).isTrue();
            assertThat(p.steamDlcEnabled()).isFalse();
            assertThat(p.rewardedAdAllowed()).isTrue();
            assertThat(p.externalPaymentAllowed()).isFalse();
        }

        // 未知发行渠道 fail-closed 全关闭
        SteamDlcVerifier.DistributionPolicy unknown = SteamDlcVerifier.resolveDistributionPolicy("unknown_channel");
        assertThat(unknown.iapEnabled()).isFalse();
        assertThat(unknown.giftingEnabled()).isFalse();
        assertThat(unknown.steamDlcEnabled()).isFalse();
        assertThat(unknown.rewardedAdAllowed()).isFalse();
        assertThat(unknown.externalPaymentAllowed()).isFalse();

        // 硬红线：禁止构造允许外链支付的策略
        assertThatThrownBy(() -> new SteamDlcVerifier.DistributionPolicy("steam_pc", true, true, true, false, true))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
