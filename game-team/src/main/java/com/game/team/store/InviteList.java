package com.game.team.store;

import java.util.List;

/**
 * {@link TeamStore#listInvites} 的结果（基线 store.go 返回 {@code (nowMs, entries)}）。
 *
 * @param nowMs   本次读的数据库时钟（毫秒）：ListMyInvites 回包的 server_time_ms
 * @param entries 没过期的项，按截止时刻、队伍号升序；不可变
 */
public record InviteList(long nowMs, List<InviteIndexEntry> entries) {

    public InviteList {
        entries = entries == null ? List.of() : List.copyOf(entries);
    }
}
