package com.game.data.ops;

import com.game.player.store.PlayerMapper;
import com.game.player.store.PlayerRow;
import com.game.player.store.PlayerStore;
import com.game.player.store.PlayerStore.RoleRemovalStatus;
import com.game.player.store.RoleDeletionPrecheck;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 摘除孤儿角色：只剩归属行、没有存档，而且没人持有。建角时两行一起提交，所以只有库被人动过才会出现这种角色。
 *
 * <p>删法与注销删角是同一条（{@link PlayerStore#removeRoleForDeletion}）：名下还有没结案的买卖、邮件、对局、最终存档就不删；
 * 删掉的同一个事务里写待清名单，他留在帮会、好友、邮件等处的数据由 game-login 的注销执行器照名单清完。
 */
public final class OrphanPlayerDetacher {

    private static final Logger audit = LoggerFactory.getLogger("game.audit.ops");

    private final PlayerStore store;
    private final PlayerMapper players;
    private final TransactionTemplate tx;
    private final Clock clock;

    public OrphanPlayerDetacher(PlayerStore store, PlayerMapper players, TransactionTemplate tx, Clock clock) {
        this.store = store;
        this.players = players;
        this.tx = tx;
        this.clock = clock;
    }

    /** 证明不了是孤儿的一律 409 {@code player_not_orphan}：删掉就撤不回。重复调用无害。 */
    public Map<String, Object> detach(long playerId, String operator, String reason) {
        if (playerId == 0L) {
            throw OpsException.badRequest("playerId 不能为 0");
        }
        boolean removed = Boolean.TRUE.equals(tx.execute(status -> removeOrphan(playerId)));
        audit.info("orphan player detached player={} deleted={} operator={} reason={}",
                Long.toUnsignedString(playerId), removed, operator, reason);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("player", Long.toUnsignedString(playerId));
        out.put("detached", true);
        out.put("deletedPlayerRows", removed ? 1 : 0);
        out.put("operator", operator);
        out.put("atMs", clock.millis());
        return out;
    }

    /** @return 这一次删了没有；角色本来就不在回 {@code false} */
    private boolean removeOrphan(long playerId) {
        store.lockRoutes(List.of(playerId)); // 先锁角色行再看有没有存档：锁住之后不会有人再写进来
        PlayerRow row = players.selectById(playerId);
        if (row == null) {
            return false;
        }
        if (!players.selectOwnerForUpdate(playerId).released()) {
            throw notOrphan(playerId, "it is still owned");
        }
        if (players.selectState(playerId) != null) {
            throw notOrphan(playerId, "it has a saved state");
        }
        RoleRemovalStatus outcome = store.removeRoleForDeletion(row.getAccount(), playerId, RoleDeletionPrecheck.SQL_FULL);
        if (outcome != RoleRemovalStatus.REMOVED) {
            throw notOrphan(playerId, "trades, mail, matches or a final save are still open, or could not be checked");
        }
        return true;
    }

    private static OpsException notOrphan(long playerId, String why) {
        return new OpsException(HttpStatus.CONFLICT, OpsException.PLAYER_NOT_ORPHAN, "role not removed: " + why,
                Map.of("player", Long.toUnsignedString(playerId)), null);
    }
}
