package com.game.team.store;

import com.game.team.proto.TeamRecord;

/**
 * 一次读的结果：玩家索引与某队记录出自同一个数据库快照（基线 store.go；视图同源的前提，team-spec §4.1）。
 * 所有 id、epoch、ver、时间都是无符号 64 位。
 *
 * @param playerId         读的是谁的索引
 * @param playerTeamId     玩家索引当前 tid；0 = 无队（含索引缺失）
 * @param playerEpoch      玩家索引的 epoch；从没进过队为 0
 * @param teamId           本次读的队伍
 * @param version          记录的 ver；0 = 从没有过这支队伍（解散后留着墓碑，ver 不归零）
 * @param record           记录；不存在或已解散为 null
 * @param recordTtlSeconds 离闲置解散还剩多少秒（向上取整，0 = 已到期）；-2 = 没有这支队伍
 * @param nowMs            数据库时钟（毫秒）：规则层的 now
 */
public record Snapshot(long playerId, long playerTeamId, long playerEpoch, long teamId, long version, TeamRecord record,
                       long recordTtlSeconds, long nowMs) {
}
