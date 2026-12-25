package com.game.guild.rank;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletionStage;

/**
 * {@link GuildRanks} 需要的 Redis 操作（生产实现 {@link RedissonGuildRankRedis}；单测可换成内存假实现制造故障）。
 *
 * <p>键全部由调用方经 {@code RedisKeys#guildRank*} 生成并显式传入（脚本里不拼键名：Cluster 下键必须出现在 KEYS 里；
 * 排行的键共用 hash tag {@code {rank}}，多键脚本同槽）。成员是帮会号的无符号十进制，分数是 int64 的十进制
 * （Redis 按 strtod 取最近的 double，与基线 {@code float64(score)} 相同）。
 *
 * <p>实现必须：异步返回、不阻塞调用线程，失败以异常完成的 stage 表达；三个写操作各是一段原子脚本，重复执行结果不变。
 */
public interface GuildRankRedis {

    /**
     * 抢维护锁：键缺失 → 写入令牌（PX）返回 true；已是本令牌 → 续上 PX 返回 true（Redisson 重发同一段脚本时不会误判没抢到）；
     * 别人持有 → false。
     */
    CompletionStage<Boolean> tryLock(String lockKey, String token, long ttlMillis);

    /** 续期：令牌相符才 PEXPIRE，返回是否仍持有。 */
    CompletionStage<Boolean> renewLock(String lockKey, String token, long ttlMillis);

    /** 释放：令牌相符才 DEL，返回是否删了。 */
    CompletionStage<Boolean> unlock(String lockKey, String token);

    /**
     * 按版本条件写分（对齐主仓第 23 条）：清理过期墓碑 → 成员有墓碑（已解散）则不写 → 已记的 {@code score_version} 更大则不写 →
     * 记下版本并 {@code ZADD} 全服榜；{@code zone} 非 null 时再 {@code ZADD} 区榜、{@code SADD} 区索引。
     *
     * @return 是否写了
     */
    CompletionStage<Boolean> writeVersioned(String verKey, String tombKey, String allKey, String zonesKey, ZoneRank zone,
                                            long nowMs, long scoreVersion, String score, String member);

    /**
     * 立墓碑并摘榜：清理过期墓碑 → 立墓碑并刷新墓碑键的 TTL → 删版本记录 → 从全服榜与 {@code zones} 里的每个区榜 {@code ZREM}。
     * 空掉的区榜（键由 Redis 自己删）同时从区索引里去掉。
     */
    CompletionStage<Boolean> tombstoneRemove(String verKey, String tombKey, String allKey, String zonesKey, List<ZoneRank> zones,
                                             long nowMs, long expireMs, long tombTtlMs, String member);

    /**
     * 从一张区榜按版本摘除：已记版本大于 {@code maxVersion} 就不动（读库之后又写进来的新分，留给下一轮）。空掉的区榜同时从区索引里去掉。
     *
     * @return 是否允许摘（不在榜上也算）
     */
    CompletionStage<Boolean> removeZoneIfVersionAtMost(String verKey, String zonesKey, ZoneRank zone, long maxVersion, String member);

    /** 一张榜上的全部成员（无序）；榜不存在得空集。 */
    CompletionStage<Set<String>> allMembers(String rankKey);

    /** {@code SMEMBERS}。 */
    CompletionStage<Set<String>> members(String setKey);

    /**
     * 一页排行（只读，一段脚本）：{@code ZCARD key}；{@code size > 0} 且 {@code start < total} 时再
     * {@code ZREVRANGE key start min(start+size−1, total−1) WITHSCORES}。
     *
     * @param start 起始下标（无符号十进制，可以远大于榜长）
     */
    CompletionStage<RawPage> page(String key, String start, long size);

    /** 单帮名次（只读，一段脚本同时取 {@code ZREVRANK} 与 {@code ZSCORE}）；不在榜上为 null。 */
    CompletionStage<RawRank> rank(String key, String member);

    /** 一张区榜：榜键、它在区索引里的成员（zone_id 无符号十进制）。 */
    record ZoneRank(String key, String indexMember) {
    }

    /** 一页的原始结果：{@code members.get(i)} 与 {@code scores.get(i)} 一一对应（Redis 回的原串）。 */
    record RawPage(long total, List<String> members, List<String> scores) {

        public RawPage {
            members = List.copyOf(members);
            scores = List.copyOf(scores);
            if (members.size() != scores.size()) {
                throw new IllegalArgumentException("rank page has " + members.size() + " members but " + scores.size() + " scores");
            }
        }
    }

    /** 单帮名次的原始结果：{@code index} 是 ZREVRANK（0 起），{@code score} 是 ZSCORE 的原串。 */
    record RawRank(long index, String score) {
    }
}
