package com.game.login.compliance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.game.common.GameNamespace;
import com.game.discovery.RedisKeys;
import java.sql.SQLException;
import javax.sql.DataSource;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.redisson.api.RMap;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;

class CraftProxyStallPurgeTest {

    private static final RedisKeys KEYS = new RedisKeys(GameNamespace.of("game"));

    private final RedissonClient redis = mock(RedissonClient.class);

    @Test
    void 区服目录里每个区的摊位条目与没回账的口碑都摘掉_关着的区也摘() throws Exception {
        RMap<Object, Object> stalls1 = hash(KEYS.craftProxyStalls(1));
        RMap<Object, Object> stalls7 = hash(KEYS.craftProxyStalls(7));
        RMap<Object, Object> reputation1 = hash(KEYS.craftProxyReputation(1));
        RMap<Object, Object> reputation7 = hash(KEYS.craftProxyReputation(7));

        JdbcDataSource zones = new JdbcDataSource();
        zones.setURL("jdbc:h2:mem:craft_proxy_stall_purge");
        try (var open = zones.getConnection(); var sql = open.createStatement()) { // 内存库随最后一条连接消失
            sql.execute("CREATE TABLE zone_config(zone_id BIGINT PRIMARY KEY, manual_status INT NOT NULL)");
            sql.execute("INSERT INTO zone_config VALUES (1, 0), (7, 2)"); // 2 = 已关闭
            // 玩家号按无符号十进制写，和 scene 写目录时的字段名一致
            assertThat(new CraftProxyStallPurge(zones, redis, KEYS).test(-1L)).isTrue();
        }

        String id = "18446744073709551615";
        verify(stalls1).fastRemove(id);
        verify(stalls7).fastRemove(id);
        verify(reputation1).fastRemove(id + ":o", id + ":s", id + ":r", id + ":g", id + ":b");
        verify(reputation7).fastRemove(id + ":o", id + ":s", id + ":r", id + ":g", id + ":b");
    }

    @Test
    void 读不到区服目录时抛异常_不能当成摘完了() throws Exception {
        DataSource broken = mock(DataSource.class);
        when(broken.getConnection()).thenThrow(new SQLException("database down"));
        assertThatThrownBy(() -> new CraftProxyStallPurge(broken, redis, KEYS).test(9L)).hasRootCauseMessage("database down");
        verifyNoInteractions(redis);
    }

    @SuppressWarnings("unchecked")
    private RMap<Object, Object> hash(String key) {
        RMap<Object, Object> map = mock(RMap.class);
        doReturn(map).when(redis).getMap(key, StringCodec.INSTANCE);
        return map;
    }
}
