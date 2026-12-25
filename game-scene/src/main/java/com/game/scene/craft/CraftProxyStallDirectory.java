package com.game.scene.craft;

import com.game.player.store.state.PlayerCraftState;
import com.game.proto.CraftProxyStallInfo;
import com.game.scene.equip.EquipCraftQualityRules;
import com.game.scene.world.ScenePlayer;
import com.game.scene.world.SwitchPhase;
import com.google.protobuf.InvalidProtocolBufferException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import java.util.function.LongFunction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 跨节点/离线名匠代打共享摊位目录与口碑/24h 极品热榜原子账本（场景逻辑线程持有本地镜像，Redis Hash 异步读写）：
 * 宗师开启营业摊位或登录后即同步入共享目录；下线后摊位继续保留，买家可在任意场景节点 24 小时查看并下单，
 * 离线成交的口碑、极品/稀世统计、净银两与新解锁雅号通过原子 Lua HMGET+HDEL 在宗师登录/刷新时单次安全回账（对齐 C++ r2-craft#4）。
 *
 * <p>摊位目录是宗师存档的投影（mmorpg {@code docs/design/craft-proxy-offline-and-support-enhance.md} §7、§8）：每次发布都等 Redis 确认，
 * 没确认的每个刷新周期重发，整表读回后再按本节点在线的宗师实体对账；本地镜像只用来出摊位列表，成交只认 {@link #resolve}。
 */
public final class CraftProxyStallDirectory {

    private static final Logger log = LoggerFactory.getLogger(CraftProxyStallDirectory.class);

    /** 西市近 24 小时热榜窗口小时数（当前 UTC 小时 + 前 23 个 UTC 小时）。 */
    public static final int HOT_WINDOW_HOURS = 24;
    /** 每小时热榜桶 TTL（秒）：25 小时，覆盖整 24 小时滑窗并留 1 小时时钟/刷新余量。 */
    public static final long HOT_BUCKET_TTL_SECONDS = 25L * 3600L;

    /**
     * 原子取走待回账口碑并删除原字段（与 C++ {@code kTakeProxyReputationLua} 逐字节对齐）：
     * 仅取走 {@code <id>:o/s/r/g/b}；热榜已独立按 UTC 小时分桶，待回账表不再写入 {@code :24o/:24s}。
     */
    public static final String TAKE_REPUTATION_LUA =
            "local k=KEYS[1] local p=ARGV[1] "
                    + "local v=redis.call('HMGET',k,p..':o',p..':s',p..':r',p..':g',p..':b') "
                    + "redis.call('HDEL',k,p..':o',p..':s',p..':r',p..':g',p..':b') "
                    + "return v";

    /**
     * 原子累加单个 UTC 小时热榜桶并刷新 25 小时过期时间：
     * {@code KEYS[1]=craft-proxy-hot:<utcHour>}，{@code ARGV={masterId, ordersDelta, supremeDelta, ttlSeconds}}。
     */
    public static final String INCR_HOT_BUCKET_LUA =
            "local k=KEYS[1] local p=ARGV[1] local od=tonumber(ARGV[2]) local sd=tonumber(ARGV[3]) local ttl=tonumber(ARGV[4]) "
                    + "if od>0 then redis.call('HINCRBY',k,p..':o',od) end "
                    + "if sd>0 then redis.call('HINCRBY',k,p..':s',sd) end "
                    + "redis.call('EXPIRE',k,ttl) return 1";

    /**
     * 同槽只读 Lua：汇总当前 UTC 小时与前 23 个小时（共 24 个同槽桶）的热榜订单与极品计数，
     * 返回平坦数组 {@code [field, sumString, ...]}，field 形如 {@code <mid>:o} 或 {@code <mid>:s}。
     */
    public static final String SUM_HOT_24H_LUA =
            "local totals={} "
                    + "for i=1,#KEYS do "
                    + "  local kv=redis.call('HGETALL',KEYS[i]) "
                    + "  for j=1,#kv,2 do "
                    + "    local f=kv[j] local v=tonumber(kv[j+1]) or 0 "
                    + "    if v>0 then totals[f]=(totals[f] or 0)+v end "
                    + "  end "
                    + "end "
                    + "local out={} "
                    + "for f,v in pairs(totals) do out[#out+1]=f out[#out+1]=tostring(v) end "
                    + "return out";

    /** 计算指定毫秒时间戳对应的 UTC 小时桶编号（{@code utcSec / 3600}）。 */
    public static long utcHourOfMillis(long epochMillis) {
        return Math.floorDiv(epochMillis, 3_600_000L);
    }

    /** 解析 {@link #SUM_HOT_24H_LUA} 返回的平坦 {@code [field, count, ...]} 列表。 */
    public static Map<String, String> parseHot24hLuaReply(List<?> reply) {
        if (reply == null || reply.size() < 2) {
            return Map.of();
        }
        Map<String, String> out = new HashMap<>(reply.size() / 2);
        for (int i = 0; i + 1 < reply.size(); i += 2) {
            Object fk = reply.get(i);
            Object fv = reply.get(i + 1);
            String key = fk instanceof byte[] b ? new String(b, java.nio.charset.StandardCharsets.UTF_8)
                    : (fk == null ? null : fk.toString());
            String val = fv instanceof byte[] b ? new String(b, java.nio.charset.StandardCharsets.UTF_8)
                    : (fv == null ? null : fv.toString());
            if (key != null && val != null) {
                out.put(key, val);
            }
        }
        return out;
    }

    /** 单次原子取走的待回账口碑数额（与 C++ {@code TakenProxyReputation} 同构）。 */
    public record TakenReputation(int orders, int supreme, int rare, long netGold, String lastBuyer) {
        public static final TakenReputation EMPTY = new TakenReputation(0, 0, 0, 0L, "");

        public boolean isEmpty() {
            return orders == 0 && supreme == 0 && rare == 0 && netGold == 0L;
        }
    }

    /** 解析 {@link #TAKE_REPUTATION_LUA} 的 5 元数组返回；形状不符返回 empty（结果未知，不入账）。 */
    public static Optional<TakenReputation> parseTakenReputation(List<?> reply) {
        if (reply == null || reply.size() != 5) {
            return Optional.empty();
        }
        String[] values = new String[5];
        for (int i = 0; i < 5; i++) {
            Object el = reply.get(i);
            if (el == null) {
                values[i] = "";
            } else if (el instanceof String s) {
                values[i] = s;
            } else if (el instanceof byte[] b) {
                values[i] = new String(b, java.nio.charset.StandardCharsets.UTF_8);
            } else {
                return Optional.empty();
            }
        }
        int orders = clampU32(parseNonNegativeLong(values[0]));
        int supreme = clampU32(parseNonNegativeLong(values[1]));
        int rare = clampU32(parseNonNegativeLong(values[2]));
        long netGold = parseNonNegativeLong(values[3]);
        String buyer = values[4] == null ? "" : values[4];
        return Optional.of(new TakenReputation(orders, supreme, rare, netGold, buyer));
    }

    private static long parseNonNegativeLong(String text) {
        if (text == null || text.isEmpty()) {
            return 0L;
        }
        try {
            long v = Long.parseLong(text);
            return Math.max(0L, v);
        } catch (NumberFormatException ignored) {
            return 0L;
        }
    }

    /** 异步底层存储接口（生产接 Redisson Hash + Lua）。 */
    public interface BackingStore {

        /** 写下一名宗师的摊位。正常完成 = 存储确认写下；没发出去、结果未知、被拒绝一律异常完成，不许吞掉（没确认的要重发）。 */
        CompletionStage<Void> putAsync(long masterPlayerId, byte[] payload);

        /** 删掉一名宗师的摊位；完成的含义同 {@link #putAsync}。 */
        CompletionStage<Void> removeAsync(long masterPlayerId);

        /** 现读一名宗师的条目；目录里没有他为 null，没读到结论异常完成。 */
        CompletionStage<byte[]> readAsync(long masterPlayerId);

        default CompletionStage<Void> incrReputationAsync(long masterPlayerId, String fieldSuffix, long delta) {
            return CompletableFuture.completedFuture(null);
        }

        /** 向指定 UTC 小时热榜桶写入增量并续期 25 小时 TTL（不写待回账口碑 Hash）。 */
        default CompletionStage<Void> incrHotBucketAsync(long utcHour, long masterPlayerId, int ordersDelta, int supremeDelta) {
            return CompletableFuture.completedFuture(null);
        }

        default CompletionStage<Void> setLastBuyerAsync(long masterPlayerId, String buyerName) {
            return CompletableFuture.completedFuture(null);
        }

        /** 是否挂载远端共享口碑账本（生产 Redis 为 true，本地内存单测为 false）。 */
        default boolean hasRemoteReputationLedger() {
            return false;
        }

        /** 原子执行 {@link #TAKE_REPUTATION_LUA} 取走并删除该宗师待回账口碑；返回 empty 表示结果未知。 */
        default CompletionStage<Optional<TakenReputation>> takeReputationAsync(long masterPlayerId) {
            return CompletableFuture.completedFuture(Optional.empty());
        }
    }

    private static final class PendingReputation {
        int orders;
        int supreme;
        int rare;
        long netGold;
        String lastBuyer = "";

        boolean isEmpty() {
            return orders == 0 && supreme == 0 && rare == 0 && netGold == 0L;
        }
    }

    private static final class HotCounters {
        int orders24h;
        int supreme24h;
    }

    /**
     * 还没被 Redis 确认的一次目录发布。
     *
     * @param token 发布序号：确认只认最新那次，旧发布迟到的确认不摘掉后来的
     * @param stall 目录里这名宗师该是什么；null = 该删掉
     */
    private record UnconfirmedPublish(long token, CraftProxyStallInfo stall) {
    }

    private final BackingStore store;
    private final Executor logic;
    private com.game.scene.world.SceneClock clock = com.game.scene.world.SceneClock.SYSTEM;
    private final Map<Long, CraftProxyStallInfo> stalls = new HashMap<>();
    private final Map<Long, UnconfirmedPublish> unconfirmedPublishes = new HashMap<>();
    /** 连续几个刷新周期开头都还有没确认的发布；只用来给日志限频。 */
    private int unconfirmedRounds;
    private final Map<Long, PendingReputation> pendingReputation = new HashMap<>();
    /** 远端 24h 小时分桶聚合快照（由同槽只读 Lua 汇总当前小时 + 前 23 小时填入）。 */
    private final Map<Long, HotCounters> remoteHot24h = new HashMap<>();
    /** 本地按 UTC 小时分桶的热榜计数（本地单测与本节点在途期间使用，自动淘汰 24 小时之前的旧桶）。 */
    private final Map<Long, Map<Long, HotCounters>> localHourlyHot = new HashMap<>();
    private final Map<Long, Long> localReputationMutationSeq = new HashMap<>();
    private final Set<Long> takesInFlight = new HashSet<>();
    private LongFunction<ScenePlayer> playerLookup;
    private Consumer<ScenePlayer> onReputationDrained;
    private long nextSeq;

    public CraftProxyStallDirectory(BackingStore store, Executor logic) {
        this.store = Objects.requireNonNull(store, "store");
        this.logic = Objects.requireNonNull(logic, "logic");
    }

    /** 注入时钟（单测用于跨小时推进验证近 24 小时滑窗自动淘汰旧桶）。 */
    public CraftProxyStallDirectory withClock(com.game.scene.world.SceneClock clock) {
        this.clock = Objects.requireNonNull(clock, "clock");
        return this;
    }

    /** 装配远端异步取走回账后的在线宗师查找器与关键进度存盘回调（仅在逻辑线程执行）。 */
    public CraftProxyStallDirectory withReputationCallbacks(LongFunction<ScenePlayer> playerLookup,
                                                            Consumer<ScenePlayer> onReputationDrained) {
        this.playerLookup = playerLookup;
        this.onReputationDrained = onReputationDrained;
        return this;
    }

    /** 依据角色当前手艺与摊位状态构造合法的共享目录快照；不具备营业资格时返回 null。 */
    public static CraftProxyStallInfo buildStallInfo(ScenePlayer master) {
        if (master == null || master.playerId() == 0L) {
            return null;
        }
        PlayerCraftState craft = master.craft().state();
        if (!craft.getProxyStallOpen()) {
            return null;
        }
        int forgeTier = EquipCraftQualityRules.masteryTierForExp(craft.getForgeMasteryExp());
        int scrollTier = EquipCraftQualityRules.masteryTierForExp(craft.getScrollMasteryExp());
        boolean forgeReady = forgeTier >= EquipCraftQualityRules.MASTERY_MASTER
                && EquipCraftQualityRules.validProxyFee(craft.getProxyForgeFeeGold());
        boolean scrollReady = scrollTier >= EquipCraftQualityRules.MASTERY_MASTER
                && EquipCraftQualityRules.validProxyFee(craft.getProxyScrollFeeGold());
        if (!forgeReady && !scrollReady) {
            return null;
        }
        return CraftProxyStallInfo.newBuilder()
                .setMasterPlayerId(master.playerId())
                .setMasterName(master.name())
                .setForgeMasteryTier(forgeTier)
                .setScrollMasteryTier(scrollTier)
                .setTopQualityRateBps(EquipCraftQualityRules.forgeTopQualityRateBps(forgeTier))
                .setScrollBonusRateBps(EquipCraftQualityRules.scrollBonusFragmentRateBps(scrollTier))
                .setProxyForgeFeeGold(forgeReady ? craft.getProxyForgeFeeGold() : 0L)
                .setProxyScrollFeeGold(scrollReady ? craft.getProxyScrollFeeGold() : 0L)
                .setProxyOrdersCompleted(craft.getProxyOrdersCompleted())
                .setSupremeForgedCount(craft.getSupremeForgedCount())
                .setRareBooksCraftedCount(craft.getRareBooksCraftedCount())
                .setMasterShowcaseTag(Integer.compareUnsigned(craft.getMasterShowcaseTag(),
                        EquipCraftQualityRules.MAX_MASTER_SHOWCASE_TAG) <= 0 ? craft.getMasterShowcaseTag() : 0)
                .setEquippedCraftTitleId(EquipCraftQualityRules.activeCraftTitleId(craft))
                .setTeamFreeProxy(craft.getTeamFreeProxy())
                .build();
    }

    /** 实体上的摊位此刻算不算数：冻结、交出途中的不算，归属可能已经到了别的节点。 */
    private static boolean mutable(ScenePlayer player) {
        return !player.frozen() && player.switchPhase() == SwitchPhase.NONE;
    }

    public static boolean isValidStall(CraftProxyStallInfo info) {
        if (info == null || info.getMasterPlayerId() == 0L) {
            return false;
        }
        boolean forgeReady = info.getForgeMasteryTier() >= EquipCraftQualityRules.MASTERY_MASTER
                && EquipCraftQualityRules.validProxyFee(info.getProxyForgeFeeGold());
        boolean scrollReady = info.getScrollMasteryTier() >= EquipCraftQualityRules.MASTERY_MASTER
                && EquipCraftQualityRules.validProxyFee(info.getProxyScrollFeeGold());
        return forgeReady || scrollReady;
    }

    /** 将玩家当前摊位营业状态同步到本地镜像与底层共享目录（开摊/改价/关摊/登录加载调用）。 */
    public void syncPlayer(ScenePlayer player) {
        if (player == null || player.playerId() == 0L) {
            return;
        }
        long masterId = player.playerId();
        CraftProxyStallInfo info = buildStallInfo(player);
        if (info != null) {
            stalls.put(masterId, info);
        } else {
            stalls.remove(masterId);
        }
        publishUntilConfirmed(masterId, info);
    }

    /**
     * 记下「目录里这名宗师该是什么」（null = 该删掉）并发出去，Redis 确认写下才摘掉；同一名宗师只留最新的一次。
     * 丢一次不补，别的节点就一直看不到这次改价、关「同队免费」、收摊。
     */
    private void publishUntilConfirmed(long masterId, CraftProxyStallInfo stall) {
        unconfirmedPublishes.put(masterId, new UnconfirmedPublish(++nextSeq, stall));
        sendUnconfirmedPublish(masterId);
    }

    /** 把这名宗师眼下没确认的那次发布发出去；没发出去就留着，等下一个刷新周期。 */
    private void sendUnconfirmedPublish(long masterId) {
        UnconfirmedPublish publish = unconfirmedPublishes.get(masterId);
        CompletionStage<Void> written;
        try {
            written = publish.stall() != null
                    ? store.putAsync(masterId, publish.stall().toByteArray()) : store.removeAsync(masterId);
        } catch (RuntimeException e) {
            log.debug("craft_proxy_stall_publish_not_sent master_id={}", Long.toUnsignedString(masterId), e);
            return;
        }
        written.whenComplete((ignored, failure) -> {
            if (failure != null) {
                log.debug("craft_proxy_stall_publish_failed master_id={}", Long.toUnsignedString(masterId), failure);
                return;
            }
            try {
                logic.execute(() -> unconfirmedPublishes.remove(masterId, publish));
            } catch (java.util.concurrent.RejectedExecutionException stopped) {
                // 节点停服后丢弃迟到回调
            }
        });
    }

    /** 每个刷新周期、读整表之前调：把还没确认的发布重发一遍，宗师已经离开本节点也照发。 */
    public void resendUnconfirmedPublishes() {
        if (unconfirmedPublishes.isEmpty()) {
            unconfirmedRounds = 0;
            return;
        }
        // 连续第二个周期还没确认才记（刚发出、确认还在路上的不算），之后每 12 个周期（一分钟）一行
        if (++unconfirmedRounds % 12 == 2) {
            log.warn("metric=craft_proxy_stall_publish_unconfirmed count={}; resending (other nodes keep the old stall terms until it lands)",
                    unconfirmedPublishes.size());
        }
        // 先抄下宗师号：存储可能当场确认并摘掉记录
        List.copyOf(unconfirmedPublishes.keySet()).forEach(this::sendUnconfirmedPublish);
    }

    /**
     * 记录一笔名匠代打/代制成单的口碑、极品/稀世统计、净银两与近期热度：
     * 若宗师在本节点在线且可写，直接合入其 PlayerCraftState 并返回该宗师（由调用方触发关键进度存盘）；
     * 若宗师离线或在其他节点，写入伴生共享口碑账本（本地待回账 + Redis HINCRBY）并返回 null。
     */
    public ScenePlayer recordOrderReputation(long masterPlayerId, int supremeDelta, int rareDelta,
                                             long netGold, String buyerName, ScenePlayer onlineMaster) {
        if (masterPlayerId == 0L) {
            return null;
        }
        String safeBuyer = buyerName == null ? "" : buyerName;
        long utcHour = utcHourOfMillis(clock.epochMillis());
        pruneExpiredLocalHotBuckets(utcHour);
        HotCounters bucket = localHourlyHot
                .computeIfAbsent(utcHour, h -> new HashMap<>())
                .computeIfAbsent(masterPlayerId, k -> new HotCounters());
        bucket.orders24h = satAddU32(bucket.orders24h, 1);
        if (supremeDelta > 0) {
            bucket.supreme24h = satAddU32(bucket.supreme24h, supremeDelta);
        }
        long repSeq = ++nextSeq;
        localReputationMutationSeq.put(masterPlayerId, repSeq);
        List<CompletionStage<Void>> stages = new ArrayList<>(6);
        // 近 24 小时热榜改走独立 UTC 小时桶（25 小时 TTL），待回账表停写 :24o / :24s。
        stages.add(store.incrHotBucketAsync(utcHour, masterPlayerId, 1, Math.max(0, supremeDelta)));

        if (onlineMaster != null && onlineMaster.playerId() == masterPlayerId && mutable(onlineMaster)) {
            applyReputationToPlayer(onlineMaster, 1, supremeDelta, rareDelta, netGold, safeBuyer);
            if (onlineMaster.craft().state().getProxyStallOpen()) {
                syncPlayer(onlineMaster);
            }
            finishLocalReputationStages(masterPlayerId, repSeq, stages);
            return onlineMaster;
        }

        PendingReputation pending = pendingReputation.computeIfAbsent(masterPlayerId, k -> new PendingReputation());
        pending.orders = satAddU32(pending.orders, 1);
        pending.supreme = satAddU32(pending.supreme, supremeDelta);
        pending.rare = satAddU32(pending.rare, rareDelta);
        pending.netGold = satAddU64(pending.netGold, netGold);
        if (!safeBuyer.isEmpty()) {
            pending.lastBuyer = safeBuyer;
        }
        stages.add(store.incrReputationAsync(masterPlayerId, "o", 1L));
        if (supremeDelta > 0) {
            stages.add(store.incrReputationAsync(masterPlayerId, "s", supremeDelta));
        }
        if (rareDelta > 0) {
            stages.add(store.incrReputationAsync(masterPlayerId, "r", rareDelta));
        }
        if (netGold > 0L) {
            stages.add(store.incrReputationAsync(masterPlayerId, "g", netGold));
        }
        if (!safeBuyer.isEmpty()) {
            stages.add(store.setLastBuyerAsync(masterPlayerId, safeBuyer));
        }
        finishLocalReputationStages(masterPlayerId, repSeq, stages);
        return null;
    }

    /**
     * 将挂在共享伴生账本中的离线/跨线待回账口碑合入在线可写宗师存档：
     * <ul>
     *   <li>生产远端 Redis 模式：本地镜像仅作「可能有待回账」提示，发单飞原子 Lua {@link #TAKE_REPUTATION_LUA} 取走并删除；
     *       只按实际取走数额入账并触发 {@code onReputationDrained} 落盘；若宗师离场/冻结或落盘排队异常则原样还回 Redis（对齐 C++ r2-craft#4）。</li>
     *   <li>本地内存单测：直接原子摘除本地待回账并同步入账返回 true。</li>
     * </ul>
     */
    public boolean drainPendingReputation(ScenePlayer player) {
        if (player == null || player.playerId() == 0L || !mutable(player)) {
            return false;
        }
        long masterId = player.playerId();
        PendingReputation pending = pendingReputation.get(masterId);
        if (pending == null || pending.isEmpty()) {
            pendingReputation.remove(masterId);
            return false;
        }
        if (!store.hasRemoteReputationLedger()) {
            int orders = pending.orders;
            int supreme = pending.supreme;
            int rare = pending.rare;
            long netGold = pending.netGold;
            String lastBuyer = pending.lastBuyer;
            applyReputationToPlayer(player, orders, supreme, rare, netGold, lastBuyer);
            pendingReputation.remove(masterId);
            if (player.craft().state().getProxyStallOpen()) {
                syncPlayer(player);
            }
            return true;
        }
        if (!takesInFlight.add(masterId)) {
            return false;
        }
        long repSeq = ++nextSeq;
        localReputationMutationSeq.put(masterId, repSeq);
        CompletionStage<Optional<TakenReputation>> stage;
        try {
            stage = store.takeReputationAsync(masterId);
        } catch (RuntimeException e) {
            takesInFlight.remove(masterId);
            clearLocalReputationSeqIfMatch(masterId, repSeq);
            log.warn("craft_proxy_reputation_take_dispatch_failed master_id={}", Long.toUnsignedString(masterId), e);
            return false;
        }
        stage.whenComplete((takenOpt, err) -> {
            try {
                logic.execute(() -> onReputationTaken(masterId, repSeq, takenOpt, err));
            } catch (java.util.concurrent.RejectedExecutionException ignored) {
                // 节点停服后丢弃迟到回调
            }
        });
        return false;
    }

    private void onReputationTaken(long masterId, long repSeq, Optional<TakenReputation> takenOpt, Throwable err) {
        takesInFlight.remove(masterId);
        clearLocalReputationSeqIfMatch(masterId, repSeq);
        if (err != null || takenOpt == null || takenOpt.isEmpty()) {
            log.warn("craft_proxy_reputation_take_unknown master_id={} err={}",
                    Long.toUnsignedString(masterId), err == null ? "malformed_reply" : err.getMessage());
            return;
        }
        TakenReputation taken = takenOpt.get();
        if (taken.isEmpty()) {
            // 别的节点已取走或本地镜像陈旧：无更新本地写覆盖时清除旧提示，严禁重复入账。
            if (!localReputationMutationSeq.containsKey(masterId)) {
                pendingReputation.remove(masterId);
            }
            return;
        }
        ScenePlayer current = playerLookup != null ? playerLookup.apply(masterId) : null;
        if (current == null || !mutable(current)) {
            giveBackReputation(masterId, taken);
            return;
        }
        PlayerCraftState before = current.craft().state();
        applyReputationToPlayer(current, taken.orders(), taken.supreme(), taken.rare(), taken.netGold(), taken.lastBuyer());
        try {
            if (onReputationDrained != null) {
                onReputationDrained.accept(current);
            }
        } catch (RuntimeException e) {
            current.craft().replace(before);
            giveBackReputation(masterId, taken);
            log.warn("craft_proxy_reputation_apply_failed_gave_back master_id={}",
                    Long.toUnsignedString(masterId), e);
            return;
        }
        // 仅扣减本次取走部分，保留在途期间本节点新记增量；全部扣净后移除镜像提示。
        PendingReputation mirror = pendingReputation.get(masterId);
        if (mirror != null) {
            mirror.orders = Integer.compareUnsigned(mirror.orders, taken.orders()) > 0
                    ? mirror.orders - taken.orders() : 0;
            mirror.supreme = Integer.compareUnsigned(mirror.supreme, taken.supreme()) > 0
                    ? mirror.supreme - taken.supreme() : 0;
            mirror.rare = Integer.compareUnsigned(mirror.rare, taken.rare()) > 0
                    ? mirror.rare - taken.rare() : 0;
            mirror.netGold = Long.compareUnsigned(mirror.netGold, taken.netGold()) > 0
                    ? mirror.netGold - taken.netGold() : 0L;
            if (mirror.isEmpty()) {
                pendingReputation.remove(masterId);
            }
        }
        if (current.craft().state().getProxyStallOpen()) {
            syncPlayer(current);
        }
    }

    private void giveBackReputation(long masterId, TakenReputation taken) {
        long repSeq = ++nextSeq;
        localReputationMutationSeq.put(masterId, repSeq);
        PendingReputation pending = pendingReputation.computeIfAbsent(masterId, k -> new PendingReputation());
        pending.orders = satAddU32(pending.orders, taken.orders());
        pending.supreme = satAddU32(pending.supreme, taken.supreme());
        pending.rare = satAddU32(pending.rare, taken.rare());
        pending.netGold = satAddU64(pending.netGold, taken.netGold());
        if (taken.lastBuyer() != null && !taken.lastBuyer().isEmpty()) {
            pending.lastBuyer = taken.lastBuyer();
        }
        List<CompletionStage<Void>> stages = new ArrayList<>(5);
        if (taken.orders() != 0) {
            stages.add(store.incrReputationAsync(masterId, "o", Integer.toUnsignedLong(taken.orders())));
        }
        if (taken.supreme() != 0) {
            stages.add(store.incrReputationAsync(masterId, "s", Integer.toUnsignedLong(taken.supreme())));
        }
        if (taken.rare() != 0) {
            stages.add(store.incrReputationAsync(masterId, "r", Integer.toUnsignedLong(taken.rare())));
        }
        if (taken.netGold() > 0L) {
            stages.add(store.incrReputationAsync(masterId, "g", taken.netGold()));
        }
        if (taken.lastBuyer() != null && !taken.lastBuyer().isEmpty()) {
            stages.add(store.setLastBuyerAsync(masterId, taken.lastBuyer()));
        }
        if (!stages.isEmpty()) {
            finishLocalReputationStages(masterId, repSeq, stages);
        } else {
            clearLocalReputationSeqIfMatch(masterId, repSeq);
        }
    }

    private void clearLocalReputationSeqIfMatch(long masterId, long seq) {
        Long current = localReputationMutationSeq.get(masterId);
        if (current != null && current == seq) {
            localReputationMutationSeq.remove(masterId);
        }
    }

    /** 目录里的一条；没有、解析不了、不合法都是 null（目录确实答了，只是答的不是一份能成交的摊位）。 */
    private static CraftProxyStallInfo parseStall(byte[] payload) {
        if (payload == null) {
            return null;
        }
        try {
            CraftProxyStallInfo stall = CraftProxyStallInfo.parseFrom(payload);
            return isValidStall(stall) ? stall : null;
        } catch (InvalidProtocolBufferException damaged) {
            return null;
        }
    }

    /**
     * 一次整表读回的落地（逻辑线程）：本节点在线、可写的宗师以实体为准，目录里他的条目和实体此刻的摊位对不上就照实体再发布一次，
     * 然后整表换掉本地镜像。确认过的写入也会对不上：宗师换节点前后两边的写入到达顺序反了、Redis 主从切换丢了已确认的写入、
     * 离开的宗师那次迟到的重发盖掉了他在新节点的发布；实体变了却没有发布的字段（改名、自己打出极品）也在这里补上。
     */
    public void applyRemoteSnapshot(Map<String, byte[]> rawEntries, Collection<ScenePlayer> onlinePlayers) {
        Map<Long, CraftProxyStallInfo> directory = new HashMap<>();
        for (byte[] payload : rawEntries.values()) {
            CraftProxyStallInfo stall = parseStall(payload);
            if (stall != null) {
                directory.put(stall.getMasterPlayerId(), stall);
            }
        }
        // 还没确认的发布盖在读回来的上面：写与整表读走连接池里不同的连接，先发的写不保证已经在这次读里
        unconfirmedPublishes.forEach((masterId, publish) -> {
            if (publish.stall() != null) {
                directory.put(masterId, publish.stall());
            } else {
                directory.remove(masterId);
            }
        });
        int republished = 0;
        int removed = 0;
        for (ScenePlayer player : onlinePlayers) {
            long masterId = player.playerId();
            CraftProxyStallInfo published = directory.get(masterId);
            // 绝大多数玩家：没开摊，目录里也没有他
            if ((published == null && !player.craft().state().getProxyStallOpen()) || !mutable(player)) {
                continue;
            }
            CraftProxyStallInfo live = buildStallInfo(player);
            if (live != null) {
                if (!live.equals(published)) {
                    directory.put(masterId, live);
                    publishUntilConfirmed(masterId, live);
                    republished++;
                }
            } else if (published != null) {
                directory.remove(masterId);
                publishUntilConfirmed(masterId, null);
                removed++;
            }
        }
        if (republished != 0 || removed != 0) {
            log.info("metric=craft_proxy_stall_reconciled republished={} removed={}", republished, removed);
        }
        stalls.clear();
        stalls.putAll(directory);
    }

    /** 逻辑线程合并远端待回账口碑 Redis Hash（字段格式 {@code <mid>:o/:s/:r/:g/:b}；热榜已独立按小时分桶）。 */
    public void applyRemoteReputationSnapshot(Map<String, String> rawEntries) {
        Map<Long, PendingReputation> parsedPending = new HashMap<>();
        if (rawEntries != null) {
            for (Map.Entry<String, String> entry : rawEntries.entrySet()) {
                String key = entry.getKey();
                String val = entry.getValue();
                if (key == null || val == null) {
                    continue;
                }
                int colon = key.indexOf(':');
                if (colon <= 0 || colon + 1 >= key.length()) {
                    continue;
                }
                long masterId;
                try {
                    masterId = Long.parseUnsignedLong(key.substring(0, colon));
                } catch (NumberFormatException ignored) {
                    continue;
                }
                if (masterId == 0L || localReputationMutationSeq.containsKey(masterId)) {
                    continue;
                }
                String suffix = key.substring(colon + 1);
                if ("b".equals(suffix)) {
                    parsedPending.computeIfAbsent(masterId, k -> new PendingReputation()).lastBuyer = val;
                    continue;
                }
                long signedVal;
                try {
                    signedVal = Long.parseLong(val);
                } catch (NumberFormatException ignored) {
                    continue;
                }
                if (signedVal <= 0L) {
                    continue;
                }
                switch (suffix) {
                    case "o" -> parsedPending.computeIfAbsent(masterId, k -> new PendingReputation()).orders = clampU32(signedVal);
                    case "s" -> parsedPending.computeIfAbsent(masterId, k -> new PendingReputation()).supreme = clampU32(signedVal);
                    case "r" -> parsedPending.computeIfAbsent(masterId, k -> new PendingReputation()).rare = clampU32(signedVal);
                    case "g" -> parsedPending.computeIfAbsent(masterId, k -> new PendingReputation()).netGold = signedVal;
                    default -> {
                    }
                }
            }
        }
        pendingReputation.keySet().removeIf(id -> !localReputationMutationSeq.containsKey(id));
        for (Map.Entry<Long, PendingReputation> e : parsedPending.entrySet()) {
            if (!e.getValue().isEmpty()) {
                pendingReputation.put(e.getKey(), e.getValue());
            }
        }
    }

    /**
     * 逻辑线程合并远端 24 小时热榜分桶 Lua 汇总快照（字段格式 {@code <mid>:o} / {@code <mid>:s}，
     * 由 {@link #SUM_HOT_24H_LUA} 对当前 UTC 小时 + 前 23 个小时求和得到）。
     */
    public void applyRemoteHot24hSnapshot(Map<String, String> summedEntries) {
        Map<Long, HotCounters> parsedHot = new HashMap<>();
        if (summedEntries != null) {
            for (Map.Entry<String, String> entry : summedEntries.entrySet()) {
                String key = entry.getKey();
                String val = entry.getValue();
                if (key == null || val == null) {
                    continue;
                }
                int colon = key.indexOf(':');
                if (colon <= 0 || colon + 1 >= key.length()) {
                    continue;
                }
                long masterId;
                try {
                    masterId = Long.parseUnsignedLong(key.substring(0, colon));
                } catch (NumberFormatException ignored) {
                    continue;
                }
                if (masterId == 0L || localReputationMutationSeq.containsKey(masterId)) {
                    continue;
                }
                long signedVal;
                try {
                    signedVal = Long.parseLong(val);
                } catch (NumberFormatException ignored) {
                    continue;
                }
                if (signedVal <= 0L) {
                    continue;
                }
                String suffix = key.substring(colon + 1);
                if ("o".equals(suffix)) {
                    parsedHot.computeIfAbsent(masterId, k -> new HotCounters()).orders24h = clampU32(signedVal);
                } else if ("s".equals(suffix)) {
                    parsedHot.computeIfAbsent(masterId, k -> new HotCounters()).supreme24h = clampU32(signedVal);
                }
            }
        }
        remoteHot24h.keySet().removeIf(id -> !localReputationMutationSeq.containsKey(id));
        remoteHot24h.putAll(parsedHot);
    }

    private void pruneExpiredLocalHotBuckets(long currentUtcHour) {
        long minHour = currentUtcHour - (HOT_WINDOW_HOURS - 1L);
        localHourlyHot.keySet().removeIf(h -> h < minHour);
    }

    private HotCounters resolveHot24h(long masterId, long currentUtcHour) {
        if (store.hasRemoteReputationLedger() && !localReputationMutationSeq.containsKey(masterId)) {
            return remoteHot24h.get(masterId);
        }
        long minHour = currentUtcHour - (HOT_WINDOW_HOURS - 1L);
        int orders = 0;
        int supreme = 0;
        for (Map.Entry<Long, Map<Long, HotCounters>> e : localHourlyHot.entrySet()) {
            long h = e.getKey();
            if (h < minHour || h > currentUtcHour) {
                continue;
            }
            HotCounters c = e.getValue().get(masterId);
            if (c != null) {
                orders = satAddU32(orders, c.orders24h);
                supreme = satAddU32(supreme, c.supreme24h);
            }
        }
        if (store.hasRemoteReputationLedger()) {
            HotCounters remote = remoteHot24h.get(masterId);
            if (remote != null) {
                orders = Integer.compareUnsigned(remote.orders24h, orders) > 0 ? remote.orders24h : orders;
                supreme = Integer.compareUnsigned(remote.supreme24h, supreme) > 0 ? remote.supreme24h : supreme;
            }
        }
        if (orders == 0 && supreme == 0) {
            return null;
        }
        HotCounters merged = new HotCounters();
        merged.orders24h = orders;
        merged.supreme24h = supreme;
        return merged;
    }

    /** 现读目录里一名宗师的摊位（可在任意线程完成）；他没有摊位为 null，没读到结论异常完成。挂在别人名下的条目按没有摊位算。 */
    CompletionStage<CraftProxyStallInfo> readStall(long masterPlayerId) {
        return store.readAsync(masterPlayerId).thenApply(payload -> {
            CraftProxyStallInfo stall = parseStall(payload);
            return stall != null && stall.getMasterPlayerId() == masterPlayerId ? stall : null;
        });
    }

    /**
     * 这一单按哪份摊位条款成交（C++ {@code ResolveSharedProxyStall}）。宗师就在本节点时认实体此刻的摊位；不在时只认为这条请求现读的
     * 目录条目，不认刷新周期一次的本地镜像：镜像里的条款可能是宗师几秒前已经改掉的，按它成交就是替他按旧价、旧的免费开关、已经收掉的
     * 摊位接单。结果顺带写回镜像：买家被拒之后刷新列表，看到的就是刚认定的那一份。
     *
     * @param localMaster 本节点上的宗师，没有为 null
     * @return null = 摊位此刻不可用；调用方还要核自己那一项（铸器 / 制卷）的档位与手工费
     */
    public CraftProxyStallInfo resolve(long buyerId, long masterId, ScenePlayer localMaster, ProxyOrderReads reads) {
        if (masterId == 0L || masterId == buyerId) {
            return null;
        }
        CraftProxyStallInfo stall;
        if (localMaster != null) {
            if (!mutable(localMaster)) {
                return null;
            }
            stall = buildStallInfo(localMaster);
        } else {
            ProxyOrderReads.StallAnswer answer = reads.stallAnswer();
            if (answer == null || answer.masterId() != masterId) {
                return null;
            }
            stall = answer.stall();
        }
        if (stall != null) {
            stalls.put(masterId, stall);
        } else {
            stalls.remove(masterId);
        }
        return stall;
    }

    /** 摊位列表：本地镜像并上本节点在线宗师此刻的摊位；「你可以免费」只认为这条请求现读的名单，与下单时的定价一致。 */
    public List<CraftProxyStallInfo> listStalls(Collection<ScenePlayer> onlinePlayers, ProxyOrderReads reads) {
        long currentUtcHour = utcHourOfMillis(clock.epochMillis());
        pruneExpiredLocalHotBuckets(currentUtcHour);
        Map<Long, CraftProxyStallInfo> merged = new HashMap<>(stalls);
        for (ScenePlayer player : onlinePlayers) {
            CraftProxyStallInfo live = mutable(player) ? buildStallInfo(player) : null;
            if (live != null) {
                merged.put(player.playerId(), live);
            } else {
                merged.remove(player.playerId());
            }
        }
        List<CraftProxyStallInfo.Builder> builders = new ArrayList<>();
        for (CraftProxyStallInfo info : merged.values()) {
            CraftProxyStallInfo.Builder b = info.toBuilder();
            long masterId = info.getMasterPlayerId();
            b.setViewerGetsFreeProxy(info.getTeamFreeProxy() && reads.isTeammate(masterId));
            PendingReputation pending = pendingReputation.get(masterId);
            if (pending != null && !pending.isEmpty()) {
                b.setProxyOrdersCompleted(satAddU32(b.getProxyOrdersCompleted(), pending.orders));
                b.setSupremeForgedCount(satAddU32(b.getSupremeForgedCount(), pending.supreme));
                b.setRareBooksCraftedCount(satAddU32(b.getRareBooksCraftedCount(), pending.rare));
            }
            HotCounters hot = resolveHot24h(masterId, currentUtcHour);
            int orders24h = hot != null ? hot.orders24h : 0;
            int supreme24h = hot != null ? hot.supreme24h : 0;
            b.setRecent24HOrders(orders24h);
            b.setRecent24HSupreme(supreme24h);
            b.setHotRank(0);
            builders.add(b);
        }
        builders.sort(Comparator.comparing(CraftProxyStallInfo.Builder::getMasterPlayerId, Long::compareUnsigned));

        // 计算全区 24h 极品热榜 Top 3（与 C++ equip_craft_quality_rules.h / player_craft.cpp 排序规则完全一致）。
        List<Integer> rankedIndices = new ArrayList<>();
        for (int i = 0; i < builders.size(); i++) {
            CraftProxyStallInfo.Builder b = builders.get(i);
            if (b.getRecent24HOrders() != 0 || b.getProxyOrdersCompleted() != 0 || b.getSupremeForgedCount() != 0) {
                rankedIndices.add(i);
            }
        }
        rankedIndices.sort((ia, ib) -> {
            CraftProxyStallInfo.Builder a = builders.get(ia);
            CraftProxyStallInfo.Builder b = builders.get(ib);
            long scoreA = EquipCraftQualityRules.hotRankScore(a.getRecent24HOrders(), a.getRecent24HSupreme());
            long scoreB = EquipCraftQualityRules.hotRankScore(b.getRecent24HOrders(), b.getRecent24HSupreme());
            int cmp = Long.compareUnsigned(scoreB, scoreA);
            if (cmp != 0) return cmp;
            cmp = Integer.compareUnsigned(b.getRecent24HSupreme(), a.getRecent24HSupreme());
            if (cmp != 0) return cmp;
            cmp = Integer.compareUnsigned(b.getSupremeForgedCount(), a.getSupremeForgedCount());
            if (cmp != 0) return cmp;
            cmp = Integer.compareUnsigned(b.getProxyOrdersCompleted(), a.getProxyOrdersCompleted());
            if (cmp != 0) return cmp;
            return Long.compareUnsigned(a.getMasterPlayerId(), b.getMasterPlayerId());
        });
        for (int r = 0; r < rankedIndices.size() && r < EquipCraftQualityRules.HOT_RANK_TOP_LIMIT; r++) {
            builders.get(rankedIndices.get(r)).setHotRank(r + 1);
        }

        List<CraftProxyStallInfo> out = new ArrayList<>(builders.size());
        for (CraftProxyStallInfo.Builder b : builders) {
            out.add(b.build());
        }
        return out;
    }

    private static void applyReputationToPlayer(ScenePlayer player, int orders, int supreme, int rare,
                                                long netGold, String lastBuyer) {
        PlayerCraftState before = player.craft().state();
        int beforeMask = EquipCraftQualityRules.unlockedCraftTitleMask(
                before.getForgeMasteryExp(), before.getScrollMasteryExp(),
                before.getSupremeForgedCount(), before.getRareBooksCraftedCount(),
                before.getProxyOrdersCompleted());
        int nextOrders = satAddU32(before.getProxyOrdersCompleted(), orders);
        int nextSupreme = satAddU32(before.getSupremeForgedCount(), supreme);
        int nextRare = satAddU32(before.getRareBooksCraftedCount(), rare);
        int afterMask = EquipCraftQualityRules.unlockedCraftTitleMask(
                before.getForgeMasteryExp(), before.getScrollMasteryExp(),
                nextSupreme, nextRare, nextOrders);
        int newlyUnlocked = EquipCraftQualityRules.newlyUnlockedCraftTitleMask(beforeMask, afterMask);

        PlayerCraftState.Builder next = before.toBuilder()
                .setProxyOrdersCompleted(nextOrders)
                .setSupremeForgedCount(nextSupreme)
                .setRareBooksCraftedCount(nextRare)
                .setUnreadProxyDigestOrders(satAddU32(before.getUnreadProxyDigestOrders(), orders))
                .setUnreadProxyDigestSupreme(satAddU32(before.getUnreadProxyDigestSupreme(), supreme))
                .setUnreadProxyDigestRare(satAddU32(before.getUnreadProxyDigestRare(), rare))
                .setUnreadProxyDigestNetGold(satAddU64(before.getUnreadProxyDigestNetGold(), netGold))
                .setUnreadProxyDigestNewTitlesMask(before.getUnreadProxyDigestNewTitlesMask() | newlyUnlocked);
        if (lastBuyer != null && !lastBuyer.isEmpty()) {
            next.setUnreadProxyDigestLastBuyer(lastBuyer);
        }
        player.craft().replace(next.build());
    }

    private static int satAddU32(int current, int delta) {
        long sum = Integer.toUnsignedLong(current) + Integer.toUnsignedLong(delta);
        return sum >= 0xFFFF_FFFFL ? -1 : (int) sum;
    }

    private static long satAddU64(long current, long delta) {
        if (delta == 0L) {
            return current;
        }
        if (Long.compareUnsigned(current, -1L - delta) > 0) {
            return -1L;
        }
        return current + delta;
    }

    private static int clampU32(long v) {
        return v >= 0xFFFF_FFFFL ? -1 : (int) v;
    }

    private void finishLocalReputationStages(long masterId, long seq, List<CompletionStage<Void>> stages) {
        CompletableFuture<?>[] futures = new CompletableFuture<?>[stages.size()];
        for (int i = 0; i < stages.size(); i++) {
            futures[i] = stages.get(i).toCompletableFuture();
        }
        CompletableFuture.allOf(futures).whenComplete((v, err) -> {
            try {
                logic.execute(() -> {
                    Long current = localReputationMutationSeq.get(masterId);
                    if (current != null && current == seq) {
                        localReputationMutationSeq.remove(masterId);
                    }
                });
            } catch (java.util.concurrent.RejectedExecutionException ignored) {
                // 节点停服后丢弃迟到回调
            }
        });
    }
}
