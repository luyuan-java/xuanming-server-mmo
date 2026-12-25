package com.game.gm;

import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * 运维命令目录（同 mmorpg {@code GmOpsController} 的命令目录）：后台能起草哪些下游写命令、每条收哪些参数。
 * 目录外的命令与参数一律拒绝。操作人、原因、时刻、请求号与批准记录由服务端填，不在可收参数里。
 */
final class GmOpsCatalog {

    /**
     * @param fields    发起人能填的参数
     * @param retryable 结果未知后能不能用原申请重试：下游按请求号（就是批准号）判重，或重放收敛到同一终态的才能。起草时随申请冻结
     * @param preview   有没有只读演练
     */
    record Command(String target, String name, Set<String> fields, boolean retryable, boolean preview) {
    }

    static final List<String> TARGETS = List.of("mall", "trade", "account", "data", "inbox", "rank", "match");

    static final List<Command> COMMANDS = List.of(
            // 商城人工单与 SKU（game-mall /internal/admin/…）
            new Command("mall", "manual/orders/resolve", Set.of("orderId", "action"), true, false),
            new Command("mall", "manual/refunds/resolve",
                    Set.of("orderId", "channel", "paymentTransactionId", "action", "externalRefundId"), true, false),
            new Command("mall", "manual/consignments/resolve", Set.of("listingId", "action"), true, false),
            new Command("mall", "manual/incomes/dispute", Set.of("orderId", "action", "amountFen", "caseId"), true, false),
            new Command("mall", "skus/create", Set.of("skuId", "terms", "stock"), true, false),
            new Command("mall", "skus/update", Set.of("skuId", "expectedRevision", "terms"), true, false),
            new Command("mall", "skus/stock", Set.of("skuId", "expectedRevision", "delta"), true, false),
            // 转人工的交易合同（game-trade）；起草时先演练一遍，不可执行就不建申请
            new Command("trade", "ResolveManualContract", Set.of("commerceId", "action", "expectVersion", "expectTarget", "parts",
                    "party", "toPlayerId", "linkedCommerceId", "linkedVersion"), true, true),
            // 客服代办注销、重置实名（game-login）
            new Command("account", "ScheduleAccountDeletion", Set.of("playerId"), true, false),
            new Command("account", "ResetAccountRealName", Set.of("playerId", "account"), true, false),
            // 回收、回档、摘孤儿角色（game-data /admin/…）
            new Command("data", "recalls", Set.of("players", "kind", "currencyType", "itemConfigId", "sinceMs", "untilMs",
                    "reasons", "ifOnline", "shortfall", "planDigest"), true, true),
            new Command("data", "rollbacks", Set.of("scope", "players", "zones", "allZones", "snapshotId", "targetTimeMs",
                    "sections", "ifOnline", "acceptDivergence", "acceptRecallReversal"), true, true),
            new Command("data", "ops-jobs/cancel", Set.of("jobId"), true, false),
            new Command("data", "players/detach-orphan", Set.of("player"), true, false),
            // 处罚、作废条目、撤回赠礼（game-inbox）。作废重放会得到「已是终态」，分不清是不是自己做的，所以不能重试
            new Command("inbox", "GmSanctionPlayer", Set.of("playerId", "blockGain", "unblockGain", "attachDebt",
                    "blockItemGain", "unblockItemGain"), true, false),
            new Command("inbox", "VoidItem", Set.of("playerId", "domain", "seq", "reason", "mode"), false, false),
            new Command("inbox", "RevokeCosmeticGifts", Set.of("senderPlayerId", "issuedSinceMs", "issuedUntilMs", "giftIds",
                    "expectedPlanDigest"), true, true),
            // 删一条榜单成绩（game-rank）；整代删除影响一整期榜，不放进来
            new Command("rank", "RemoveRankEntry", Set.of("boardId", "generation", "entityId"), true, false),
            // 作废一局过了截止还没有终局的成局（game-match）；起草时先演练一遍。作废之后重放会得到「已有终局」，分不清是不是自己做的，所以不能重试
            new Command("match", "ResolveStrandedFormation", Set.of("battleId", "expectDigest", "expectTarget"), false, true));

    private GmOpsCatalog() {
    }

    static Optional<Command> find(String target, String name) {
        return COMMANDS.stream().filter(command -> command.target().equals(target) && command.name().equals(name)).findFirst();
    }

    static String permission(String target, String action) {
        return "gm:" + target + ":" + action;
    }
}
