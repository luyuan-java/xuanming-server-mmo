package com.game.inbox.store;

import static com.game.inbox.store.InboxSql.FORCE_STATE_INDEX;
import static com.game.inbox.store.InboxSql.ITEM_COLUMNS;
import static com.game.inbox.store.InboxSql.ITEM_PK;
import static com.game.inbox.store.InboxSql.ITEM_TABLE;
import static com.game.inbox.store.InboxSql.PENDING;
import static com.game.inbox.store.InboxSql.STREAM_TABLE;
import static com.game.inbox.store.InboxSql.u32;
import static com.game.inbox.store.InboxSql.u64;

import com.game.common.deadline.Deadline;
import com.game.common.inbox.InboxShards;
import com.game.discovery.sql.AuthorityJdbc;
import com.game.proto.player_inbox.PlayerInboxDomain;
import com.game.proto.player_inbox.PlayerInboxFinalizer;
import com.game.proto.player_inbox.PlayerInboxItemState;
import com.game.proto.player_inbox.player_inbox_item_row;
import java.sql.SQLException;
import java.util.List;
import java.util.Objects;
import java.util.function.LongSupplier;

/**
 * 收件箱的删角收尾（mmorpg {@code role_fence_purge.go}，设计 account-deletion §6.2）：玩家行已从权威库删掉之后才跑，之后没有任何入箱、消费、
 * 运维写入进得来（都要先锁到玩家行）。一批一个事务，提交了还有剩就回 true，由注销清理接着调；重复调用幂等。玩家行还在、库出错都抛出，一行不动。
 * <ol>
 *   <li>删他的流行；</li>
 *   <li>Battle 结算与赠礼两个域里还没终结的条目改 VOIDED（finalized_by = ROLE_REMOVAL）：没送到的赠礼到账同一事务记退款给送礼方，退给他本人的灵石、
 *       他自己的战斗结算随角色作废，不再投；</li>
 *   <li>清掉条目里的个人内容（载荷、操作者、备注、原账号）。</li>
 * </ol>
 * 条目行、唯一键、seq、摘要与终态永久留着：生产方在角色删除之后重投，凭它答「早已收下 / 已作废」，不会把送达过的东西再退一次。运维审计保留。
 */
public final class InboxRolePurge {

    /** 一批作废的条目数：每条至多两条语句（改终态、记退款）。 */
    static final int VOID_BATCH = 100;
    /** 一批清个人内容的行数。 */
    static final int CLEAR_BATCH = 500;

    private final AuthorityJdbc jdbc;
    private final LongSupplier nowMs;

    public InboxRolePurge(AuthorityJdbc jdbc, LongSupplier nowMs) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
        this.nowMs = Objects.requireNonNull(nowMs, "nowMs");
    }

    /** 清一批并提交；true = 还有剩。 */
    public boolean purge(Deadline budget, long playerId) throws SQLException {
        return purge(budget, playerId, VOID_BATCH, CLEAR_BATCH);
    }

    boolean purge(Deadline budget, long playerId, int voidBatch, int clearBatch) throws SQLException {
        int shard = InboxShards.rowShard(playerId);
        Object player = u64(playerId);
        return jdbc.tx(budget, s -> {
            if (s.count("SELECT COUNT(*) FROM player WHERE player_id = ?", player) != 0) {
                throw new IllegalStateException("role row still exists, inbox purge refused player=" + Long.toUnsignedString(playerId));
            }
            s.update("DELETE FROM " + STREAM_TABLE + " WHERE `shard` = ? AND `player_id` = ?", shard, player);
            List<player_inbox_item_row> open = s.list("SELECT " + ITEM_COLUMNS + " FROM " + ITEM_TABLE + FORCE_STATE_INDEX
                            + " WHERE `shard` = ? AND `player_id` = ? AND `state` = ? AND `domain` IN (?, ?) LIMIT ?", InboxSql::item, shard, player,
                    PENDING, PlayerInboxDomain.PLAYER_INBOX_DOMAIN_SCENE_BATTLE_SETTLEMENT_VALUE,
                    PlayerInboxDomain.PLAYER_INBOX_DOMAIN_SCENE_COSMETIC_GIFT_VALUE, voidBatch);
            long now = nowMs.getAsLong();
            for (player_inbox_item_row row : open) {
                InboxStore.requireOne(s.update("UPDATE " + ITEM_TABLE + " SET `state` = ?, `finalized_by` = ?, `updated_ms` = ? WHERE " + ITEM_PK
                                + " AND `state` = ?", PlayerInboxItemState.PLAYER_INBOX_ITEM_VOIDED_VALUE,
                        PlayerInboxFinalizer.PLAYER_INBOX_FINALIZER_ROLE_REMOVAL_VALUE, u64(now), shard, player, u32(row.getDomain()),
                        u64(row.getSeq()), PENDING), "void item of a removed role");
                InboxGiftStore.recordRefundOwed(s, row, InboxGiftStore.REFUND_RECIPIENT_REMOVED, now);
            }
            if (open.size() == voidBatch) {
                return true; // 全作废完才清载荷：记退款要读它
            }
            // 不改 updated_ms：它是终结时刻，存档或收件箱库整体恢复过之后按它圈定受影响的玩家
            return s.update("UPDATE " + ITEM_TABLE + " SET `payload` = ?, `operator_name` = '', `note` = '', `owner_account` = ''"
                    + " WHERE `shard` = ? AND `player_id` = ? AND (OCTET_LENGTH(`payload`) > 0 OR `operator_name` <> '' OR `note` <> ''"
                    + " OR `owner_account` <> '') LIMIT ?", new byte[0], shard, player, clearBatch) == clearBatch;
        });
    }
}
