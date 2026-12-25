package com.game.audit;

/**
 * 流水附加信息里的收款玩家：这笔钱进了另一名玩家的口袋，却没走资产通道（名匠代打、好友赠礼都在付款方的场景本地扣）。
 * 付款方单独回档时钱会退回来，对方那份还在；game-data 按这一段在流水里找出这样的付款，要运维接受才回档。
 */
public final class PaidTo {

    /** 附加信息里有这一段就是付给别人的；game-data 拿它在库里筛。 */
    public static final String MARKER = "\"paid_to\":";

    private PaidTo() {
    }

    /**
     * {@code {"operation":"…","paid_to":"玩家号","paid_amount":"数额"}}；两个 uint64 写成字符串，免得 JavaScript 读成浮点丢精度。
     *
     * @param amount 对方到手的数额（代打是扣掉抽成之后的净额，可能小于这条流水的扣款）
     */
    public static String extra(String operation, long playerId, long amount) {
        return "{\"operation\":\"" + operation + "\"," + MARKER + "\"" + Long.toUnsignedString(playerId)
                + "\",\"paid_amount\":\"" + Long.toUnsignedString(amount) + "\"}";
    }
}
