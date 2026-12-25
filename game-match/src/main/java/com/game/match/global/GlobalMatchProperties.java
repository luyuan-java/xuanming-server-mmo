package com.game.match.global;

import com.game.match.ranked.PlayModeCatalog;
import com.game.match.support.MatchModes;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

/**
 * 全服匹配（{@code game.match.global}）。漏配一律取与 Go {@code GlobalMatchConf} 相同的缺省值，越界拒启。
 *
 * @param waitSeconds         跨机房前每个人至少要等多久
 * @param scopeGroupSeconds   等满这么久可以与同大区的人成局
 * @param scopeGlobalSeconds  等满这么久可以与全服的人成局，不小于上一项
 * @param poolPageSize        一段一次读多少张票
 * @param gatherSlots         本副本同时备战的成局数
 * @param subPoolMergeSeconds 拆了子池时，等满这么久回到整个机房一起撮合
 * @param subPools            只有压测证明单个机房的一条队列由一个副本撮合不过来时才配
 */
@ConfigurationProperties("game.match.global")
public record GlobalMatchProperties(boolean requireTiDb, Integer waitSeconds, Integer hardLatencyMs,
                                    Integer profileTtlSeconds, String probeSecret, Integer scopeGroupSeconds, Integer scopeGlobalSeconds,
                                    Integer poolPageSize, Integer gatherSlots, Integer subPoolMergeSeconds, List<SubPool> subPools) {

    /** 一条模板在每个机房里拆成几个子池，见 {@link PoolSegmentPlanner}。 */
    public record SubPool(int mode, int configId, int count) {
    }

    /** 子池按入队时刻取模过滤索引项，拆得越多每份扫过的无关项越多。 */
    static final int MAX_SUB_POOLS = 64;

    @ConstructorBinding
    public GlobalMatchProperties {
        waitSeconds = waitSeconds == null ? 30 : waitSeconds;
        hardLatencyMs = hardLatencyMs == null ? 180 : hardLatencyMs;
        profileTtlSeconds = profileTtlSeconds == null ? 120 : profileTtlSeconds;
        probeSecret = probeSecret == null ? "" : probeSecret;
        scopeGroupSeconds = scopeGroupSeconds == null ? 10 : scopeGroupSeconds;
        scopeGlobalSeconds = scopeGlobalSeconds == null ? 20 : scopeGlobalSeconds;
        poolPageSize = poolPageSize == null ? 512 : poolPageSize;
        gatherSlots = gatherSlots == null ? 256 : gatherSlots;
        subPoolMergeSeconds = subPoolMergeSeconds == null ? 5 : subPoolMergeSeconds;
        subPools = subPools == null ? List.of() : List.copyOf(subPools);
        if (probeSecret.getBytes(java.nio.charset.StandardCharsets.UTF_8).length < 32)
            throw new IllegalArgumentException("MATCH_PROBE_SECRET must be set and at least 32 bytes long");
        if (waitSeconds < 1 || hardLatencyMs < 20 || hardLatencyMs > 1000 || profileTtlSeconds < 30 || profileTtlSeconds > 600)
            throw new IllegalArgumentException("game.match.global: wait-seconds must be positive, hard-latency-ms within 20..1000, profile-ttl-seconds within 30..600");
        if (scopeGroupSeconds < 0 || scopeGroupSeconds > scopeGlobalSeconds)
            throw new IllegalArgumentException("game.match.global.scope-group-seconds must be within 0..scope-global-seconds: widen to the zone group first, then to all servers");
        if (poolPageSize < 1 || poolPageSize > 2048 || gatherSlots < 1)
            throw new IllegalArgumentException("game.match.global.pool-page-size must be within 1..2048 and gather-slots must be positive");
        checkSubPools(subPools, subPoolMergeSeconds, waitSeconds);
    }

    public GlobalMatchProperties(boolean requireTiDb, Integer waitSeconds, Integer hardLatencyMs,
                                 Integer profileTtlSeconds, String probeSecret) {
        this(requireTiDb, waitSeconds, hardLatencyMs, profileTtlSeconds, probeSecret, null, null, null, null, null, null);
    }

    private static void checkSubPools(List<SubPool> subPools, int mergeSeconds, int crossSeconds) {
        Set<Long> seen = new HashSet<>();
        for (SubPool row : subPools) {
            if (!MatchModes.queued(row.mode())) {
                throw new IllegalArgumentException("game.match.global.sub-pools: mode " + row.mode() + " has no multi-player queue to split");
            }
            if (row.count() < 1 || row.count() > MAX_SUB_POOLS) {
                throw new IllegalArgumentException("game.match.global.sub-pools: count must be within 1.." + MAX_SUB_POOLS + ", got " + row.count());
            }
            if (!seen.add((long) row.mode() << 32 | Integer.toUnsignedLong(row.configId()))) {
                throw new IllegalArgumentException("game.match.global.sub-pools: mode " + row.mode() + " config " + row.configId() + " is listed twice");
            }
        }
        if (subPools.stream().anyMatch(row -> row.count() > 1) && (mergeSeconds < 1 || mergeSeconds >= crossSeconds)) {
            throw new IllegalArgumentException("game.match.global.sub-pool-merge-seconds must be at least 1 and less than wait-seconds(" + crossSeconds + ")");
        }
    }

    /** 这条队列在每个机房里拆成几个子池；没配是 1（不拆）。 */
    int subPools(PlayModeCatalog.Pool pool) {
        return subPools.stream().filter(row -> row.mode() == pool.mode() && row.configId() == pool.configId()).mapToInt(SubPool::count).findFirst().orElse(1);
    }
}
