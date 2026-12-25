package com.game.team.store;

import com.game.team.proto.TeamRecord;
import java.util.Map;

/**
 * {@link TeamStore#readMembers} 的结果：记录与每名成员的索引出自同一个数据库快照（基线 store.go MembersSnapshot）。
 *
 * @param teamId  读的队伍
 * @param version 记录的 ver；0 = 记录不存在
 * @param record  记录；不存在或已解散为 null
 * @param nowMs   数据库时钟（毫秒）
 * @param indexes 记录里每名成员的 {@code (tid, epoch)}（不可变；记录不存在时为空）。推送的视图用这里的 epoch
 */
public record MembersSnapshot(long teamId, long version, TeamRecord record, long nowMs, Map<Long, IndexEntry> indexes) {
}
