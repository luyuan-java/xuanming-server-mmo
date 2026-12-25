package com.game.discovery.asset;

import com.game.api.proto.AssetOutcome;
import java.util.Locale;

/**
 * 一条未决资产指令为什么还没终结（Go {@code go/shared/assetop/audit.go ClassifyPending}）；帮会、交易、邮件共用，也是未决行数与最老年龄
 * 两组读数的 {@code class} 标签。「卡住了」的告警只看 {@link #ONLINE_RETRY}：发给离线玩家的指令本来就会放很多天，混在一起那条告警永远在响。
 * Go 另有「已够自动放弃的年龄」一类，这里不分：放弃与跳过各有计数，在线玩家身上挂了那么久的行更该算卡住。
 */
public enum PendingClass {
    /** 正常重投：还没投过、没拿到答复，或 scene 让再试。 */
    ONLINE_RETRY,
    /** 最近一次没发出去：玩家不在线，或一时找不到持有他的节点。 */
    OFFLINE,
    /** 投过之后 scene 说不清结局，或流号、载荷解不开：要人看。 */
    ALERT;

    public String label() {
        return name().toLowerCase(Locale.ROOT);
    }

    /**
     * 归类的 SQL 表达式，值是类的次序号（{@code values()[n]} 换回来），先判到哪类算哪类；用到的三列在各家指令表里同名。
     * scene 自己答「不在我这」一律带原因码，本地合成的不带（或带粘着的「部分到账」），靠这个分开「在换图、在加载」与「不在线」。
     *
     * @param playerNotHereReason 提示码 {@code kAssetPlayerNotHere}
     */
    public static String sqlCase(int playerNotHereReason) {
        return "CASE WHEN attempts>0 AND last_outcome=" + AssetOutcome.ASSET_OUTCOME_UNKNOWN_VALUE + " THEN " + ALERT.ordinal()
                + " WHEN last_outcome=" + AssetOutcome.ASSET_OUTCOME_NOT_HERE_VALUE + " AND last_reason<>" + playerNotHereReason
                + " THEN " + OFFLINE.ordinal() + " ELSE " + ONLINE_RETRY.ordinal() + " END";
    }
}
