package com.game.guild.asset;

/**
 * 一次终结是谁触发的（E9：代替基线挂在 ctx 上的 syncDeliveryKey，economy_logic.go:169-185；guild-economy-spec §5）。
 * 终结后的回调据此决定要不要告诉本人：{@link #SYNC} 时他已在回包里看到，只推给别的成员（{@code EconomyAssetEffects}）。
 */
public enum DeliveryOrigin {
    /** 请求路径提交后的同步投递：调用方自己拿着回包，不再推给本人。 */
    SYNC,
    /** 后台重投循环。 */
    LOOP,
    /** 人工终结（assetopfix）：不推送（基线 OnFinalized 为 nil）。 */
    MANUAL
}
