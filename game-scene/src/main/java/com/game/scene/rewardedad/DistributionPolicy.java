package com.game.scene.rewardedad;

import java.util.Locale;

/**
 * Batch B5 M-8 渠道分发功能门控矩阵（对齐 Go payment / Unity ClientDistributionPolicy / Python）。
 *
 * <p>一票否决合规硬红线：
 * <ul>
 *   <li>国内无版号微信/抖音小游戏严禁任何内购、赠礼与 DLC；仅开放合规激励视频广告；</li>
 *   <li>Steam PC 端隐藏全部激励视频广告，允许原生 DLC 与官方灵石消费；</li>
 *   <li>全渠道永久禁止任何外链/收款码/绕过官方通道切支付（{@code allowExternalPayment == false}）。</li>
 * </ul>
 */
public record DistributionPolicy(
        String channel,
        boolean allowIap,
        boolean allowGifting,
        boolean allowRewardedAds,
        boolean allowSteamDlc,
        boolean allowExternalPayment) {

    public static DistributionPolicy resolve(String rawChannel) {
        String norm = rawChannel == null ? "" : rawChannel.trim().toLowerCase(Locale.ROOT);
        return switch (norm) {
            case "wechat_minigame_unlicensed", "douyin_minigame_unlicensed" ->
                    new DistributionPolicy(norm, false, false, true, false, false);
            case "wechat_minigame_licensed", "douyin_minigame_licensed",
                 "ios_app_store", "google_play", "cn_android" ->
                    new DistributionPolicy(norm, true, true, true, false, false);
            case "steam_pc" ->
                    new DistributionPolicy(norm, true, true, false, true, false);
            default ->
                    new DistributionPolicy(norm.isEmpty() ? "unknown" : norm, false, false, false, false, false);
        };
    }
}
