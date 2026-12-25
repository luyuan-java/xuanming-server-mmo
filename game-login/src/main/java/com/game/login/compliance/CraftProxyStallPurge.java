package com.game.login.compliance;

import com.game.discovery.RedisKeys;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.LongPredicate;
import javax.sql.DataSource;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;

/**
 * 删角收尾：摘掉他在代工摊位目录里的条目与没回账的口碑。目录是 scene 投影到 Redis 的公开展示数据，带着角色名、没有有效期，
 * 平时只有宗师自己上线才会改它；角色删掉之后没有别人会来摘，摊位会一直挂着他的名字照常接单（docs/design/craft-proxy-orders.md §4）。
 *
 * <p>他去别的区做客时在那边也登记过，所以逐区摘。库或 Redis 出错抛异常，执行器下一轮再来；重复摘没有副作用。
 */
public final class CraftProxyStallPurge implements LongPredicate {

    private static final int READ_TIMEOUT_SECONDS = 3;

    private final DataSource source;
    private final RedissonClient redis;
    private final RedisKeys keys;

    public CraftProxyStallPurge(DataSource source, RedissonClient redis, RedisKeys keys) {
        this.source = Objects.requireNonNull(source, "source");
        this.redis = Objects.requireNonNull(redis, "redis");
        this.keys = Objects.requireNonNull(keys, "keys");
    }

    /** @return 恒为 {@code true}：一次就摘完，没有「还有剩」 */
    @Override
    public boolean test(long playerId) {
        String master = Long.toUnsignedString(playerId);
        for (int zoneId : zoneIds()) {
            redis.<String, String>getMap(keys.craftProxyStalls(zoneId), StringCodec.INSTANCE).fastRemove(master);
            redis.<String, String>getMap(keys.craftProxyReputation(zoneId), StringCodec.INSTANCE)
                    .fastRemove(master + ":o", master + ":s", master + ":r", master + ":g", master + ":b");
        }
        return true;
    }

    /** 取自区服目录，不取 {@code game:world:zones}：关区会把区号移出那份名单，摊位目录却留着，重开之后照常接单。 */
    private List<Integer> zoneIds() {
        List<Integer> zoneIds = new ArrayList<>();
        try (Connection connection = source.getConnection();
             PreparedStatement statement = connection.prepareStatement("SELECT zone_id FROM zone_config")) {
            statement.setQueryTimeout(READ_TIMEOUT_SECONDS);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    zoneIds.add((int) rows.getLong(1)); // INT UNSIGNED
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("cannot read the zone directory", e);
        }
        return zoneIds;
    }
}
