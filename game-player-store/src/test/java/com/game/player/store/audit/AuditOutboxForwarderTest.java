package com.game.player.store.audit;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.common.workshard.WorkShard;
import com.game.player.store.PlayerMapper;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.LocalCacheScope;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.defaults.DefaultSqlSessionFactory;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

/** 审计发件箱转发器：生产建表脚本与生产 Mapper 跑在 H2 的 MySQL 兼容模式上，下游用假的。 */
class AuditOutboxForwarderTest {

    private static final int TX = AuditOutboxEntry.KIND_TRANSACTION;
    private static final int SNAPSHOT = AuditOutboxEntry.KIND_SNAPSHOT;
    private static final long START = 1_800_000_000_000L;

    private final AtomicLong clock = new AtomicLong(START);
    private final List<Long> sent = new ArrayList<>();
    private final Set<Long> refused = new HashSet<>();
    private boolean brokerDown;

    private JdbcTemplate jdbc;
    private SqlSession session;
    private PlayerMapper mapper;

    @BeforeEach
    void setUp() {
        JdbcDataSource h2 = new JdbcDataSource();
        h2.setURL("jdbc:h2:mem:audit_outbox_" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        h2.setUser("sa");
        h2.setPassword("");
        new ResourceDatabasePopulator(new ClassPathResource("db/game-player-schema.sql")).execute(h2);
        jdbc = new JdbcTemplate(h2);
        Configuration configuration = new Configuration(new Environment("test", new JdbcTransactionFactory(), h2));
        // 生产里每次调用各开一个会话；这里共用一个，关掉会话内缓存才读得到最新的行
        configuration.setLocalCacheScope(LocalCacheScope.STATEMENT);
        configuration.addMapper(PlayerMapper.class);
        session = new DefaultSqlSessionFactory(configuration).openSession(true);
        mapper = session.getMapper(PlayerMapper.class);
    }

    @AfterEach
    void tearDown() {
        session.close();
        jdbc.execute("SHUTDOWN");
    }

    private AuditOutboxForwarder forwarder(WorkShard.Membership membership) {
        return new AuditOutboxForwarder(mapper, (kind, rows) -> {
            if (brokerDown) {
                throw new IllegalStateException("broker down");
            }
            boolean[] acked = new boolean[rows.size()];
            for (int i = 0; i < acked.length; i++) {
                acked[i] = !refused.contains(rows.get(i).recordId());
                if (acked[i]) {
                    sent.add(rows.get(i).recordId());
                }
            }
            return acked;
        }, membership, clock::get);
    }

    private void insert(long createdMs, int kind, long playerId, long... recordIds) {
        List<AuditOutboxEntry> entries = new ArrayList<>();
        for (long id : recordIds) {
            entries.add(new AuditOutboxEntry(kind, playerId, id, new byte[] {1}));
        }
        mapper.insertAuditOutbox(entries, createdMs);
    }

    private List<Long> left() {
        return jdbc.queryForList("SELECT record_id FROM player_audit_outbox ORDER BY record_id", Long.class);
    }

    @Test
    void 片号先打散再取模_金样_同余的玩家号铺满64片() {
        assertThat(AuditOutboxEntry.shardOf(1)).isEqualTo(37);
        assertThat(AuditOutboxEntry.shardOf(64)).isEqualTo(19);
        assertThat(AuditOutboxEntry.shardOf(1001)).isEqualTo(3);
        assertThat(AuditOutboxEntry.shardOf(-1)).as("按无符号取模").isEqualTo(59);
        Set<Integer> shards = new HashSet<>();
        for (long k = 1; k < 2000; k++) {
            shards.add(AuditOutboxEntry.shardOf(64 * k));
        }
        assertThat(shards).hasSize(WorkShard.SHARDS);
    }

    @Test
    void 同一条记录重复写入不报错也不多一行() {
        insert(START, TX, 7, 1, 2);
        insert(START, TX, 7, 1, 2);
        assertThat(left()).containsExactly(1L, 2L);
    }

    @Test
    void 暂停只量年龄_整批失败一行不删_恢复后从老到新发完并删掉() {
        insert(START - 9_000, TX, 7, 3);
        insert(START - 8_000, TX, 7, 1, 2);
        insert(START - 7_000, SNAPSHOT, 7, 4);
        AuditOutboxForwarder forwarder = forwarder(new WorkShard.Membership());

        forwarder.setPaused(true);
        assertThat(forwarder.runOnce()).isEqualTo(AuditOutboxForwarder.IDLE_DELAY_MS);
        assertThat(forwarder.oldestBacklogAgeSeconds()).isEqualTo(9);
        assertThat(sent).isEmpty();

        forwarder.setPaused(false);
        brokerDown = true;
        assertThat(forwarder.runOnce()).isBetween(500L, 1_000L);
        assertThat(forwarder.runOnce()).as("连续失败退避翻倍").isBetween(1_000L, 2_000L);
        clock.addAndGet(5_000);
        assertThat(forwarder.oldestBacklogAgeSeconds()).as("没送出去就一直变老").isEqualTo(14);
        assertThat(left()).hasSize(4);

        brokerDown = false;
        forwarder.runOnce();
        forwarder.runOnce();
        assertThat(sent.stream().filter(id -> id != 4)).as("同一片同一种类按入箱时刻、再按主键").containsExactly(3L, 1L, 2L);
        assertThat(left()).isEmpty();
        assertThat(forwarder.oldestBacklogAgeSeconds()).isZero();
    }

    @Test
    void 读库失败_没有积压时年龄信不过_看得见积压就照样变老() {
        AuditOutboxForwarder forwarder = forwarder(new WorkShard.Membership());
        assertThat(forwarder.backlogAgeKnown()).as("一轮都没跑过").isFalse();
        forwarder.runOnce();
        assertThat(forwarder.backlogAgeKnown()).isTrue();

        jdbc.execute("ALTER TABLE player_audit_outbox RENAME TO moved_away");
        forwarder.runOnce();
        assertThat(forwarder.backlogAgeKnown()).as("此刻的 0 不代表没有积压").isFalse();
        jdbc.execute("ALTER TABLE moved_away RENAME TO player_audit_outbox");

        insert(START, TX, 7, 1);
        brokerDown = true;
        forwarder.runOnce();
        assertThat(forwarder.backlogAgeKnown()).as("发不出去，但积压看得见").isTrue();
    }

    @Test
    void 单行被拒不挡后面的行_留在表里隔一段再试() {
        // 都早于「现在 − 余量」：游标会越过被拒的行，之后只有从头扫才再看到它
        long old = START - AuditOutboxForwarder.VISIBILITY_MARGIN_MS - 1_000;
        insert(old, TX, 7, 1);
        insert(old + 1, TX, 7, 2, 3);
        refused.add(1L);
        AuditOutboxForwarder forwarder = forwarder(new WorkShard.Membership());

        assertThat(forwarder.runOnce()).as("别的行送成了，不退避").isEqualTo(AuditOutboxForwarder.IDLE_DELAY_MS);
        assertThat(sent).containsExactly(2L, 3L);
        assertThat(left()).containsExactly(1L);
        assertThat(forwarder.refusedRows()).isEqualTo(1);
        assertThat(forwarder.oldestBacklogAgeSeconds()).as("被拒的行仍算积压").isEqualTo(121);

        forwarder.runOnce();
        assertThat(forwarder.refusedRows()).as("没到重试时刻不再发它").isEqualTo(1);

        clock.addAndGet(AuditOutboxForwarder.REFUSED_RETRY_MS);
        assertThat(forwarder.runOnce()).as("一行都没送成按故障退避").isLessThanOrEqualTo(1_000L);
        assertThat(forwarder.refusedRows()).isEqualTo(2);

        refused.clear();
        clock.addAndGet(AuditOutboxForwarder.REFUSED_RETRY_MS);
        forwarder.runOnce();
        assertThat(left()).isEmpty();
        assertThat(forwarder.oldestBacklogAgeSeconds()).isZero();
    }

    @Test
    void 晚提交的行_余量之内下一轮就读到_更晚的等从头扫() {
        AuditOutboxForwarder forwarder = forwarder(new WorkShard.Membership());
        forwarder.runOnce();
        insert(START - AuditOutboxForwarder.VISIBILITY_MARGIN_MS, TX, 7, 1);
        insert(START - AuditOutboxForwarder.VISIBILITY_MARGIN_MS - 1, TX, 7, 2);

        forwarder.runOnce();
        assertThat(sent).containsExactly(1L);

        clock.addAndGet(AuditOutboxForwarder.FULL_SCAN_MS);
        forwarder.runOnce();
        assertThat(sent).containsExactly(1L, 2L);
    }

    @Test
    void 一个单元一轮有上限_没发完的下一轮立刻接着() {
        long[] ids = new long[AuditOutboxForwarder.SNAPSHOT_BATCH * AuditOutboxForwarder.MAX_BATCHES_PER_UNIT + 1];
        for (int i = 0; i < ids.length; i++) {
            ids[i] = i + 1;
        }
        insert(START, SNAPSHOT, 7, ids);
        AuditOutboxForwarder forwarder = forwarder(new WorkShard.Membership());

        assertThat(forwarder.runOnce()).isZero();
        assertThat(left()).hasSize(1);
        assertThat(forwarder.runOnce()).isEqualTo(AuditOutboxForwarder.IDLE_DELAY_MS);
        assertThat(left()).isEmpty();
    }

    @Test
    void 两个副本按片分工_各发各的_合起来一条不漏() {
        for (long player = 1; player <= 300; player++) {
            insert(START, TX, player, player);
        }
        AuditOutboxForwarder a = forwarder(membership("data-a"));
        AuditOutboxForwarder b = forwarder(membership("data-b"));

        a.runOnce();
        int byA = sent.size();
        assertThat(byA).isPositive().isLessThan(300);
        b.runOnce();
        assertThat(sent).hasSize(300).doesNotHaveDuplicates();
        assertThat(left()).isEmpty();
    }

    private WorkShard.Membership membership(String self) {
        WorkShard.Membership membership = new WorkShard.Membership(WorkShard.DEFAULT_STALE_AFTER_MS, clock::get);
        membership.setSelf(self);
        membership.updateMembers(List.of("data-a", "data-b"));
        return membership;
    }
}
