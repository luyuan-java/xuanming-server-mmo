package com.game.player.store;

import com.game.common.inbox.InboxShards;
import com.game.common.sql.testing.AuthoritySqlFixture;
import com.game.common.workshard.WorkShard;
import com.game.discovery.sql.AuthorityDataSourcePolicy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.alibaba.druid.pool.DruidDataSource;
import com.game.discovery.sql.StrongTiDbConnectionPolicy;
import com.game.player.store.PlayerStore.ClaimResult;
import com.game.player.store.PlayerStore.FinalSaveReceipt;
import com.game.player.store.PlayerStore.FinalSaveStatus;
import com.game.player.store.PlayerStore.HandOffMode;
import com.game.player.store.PlayerStore.HandOffResult;
import com.game.player.store.audit.AuditOutboxEntry;
import com.game.player.store.state.BattleLedgerEntry;
import com.game.player.store.state.BattleLedgerState;
import com.game.player.store.state.Facing;
import com.game.player.store.state.PlayerState;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import javax.sql.DataSource;
import org.apache.ibatis.session.SqlSessionFactory;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.mapper.MapperFactoryBean;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 真实 SQL（缺省 H2 的 MySQL 兼容模式；{@code -Dgame.it.mysql=...} 时连真 MySQL）+ 生产建表脚本 + 生产 Mapper + Spring 事务代理。
 * 覆盖归属协议（夺权 / 释放 / 续约 / 租约过期）与建角上限在并发事务下的行为。
 *
 * <p>H2 的重键错误码与 MySQL 不同（PlayerStore 按 MySQL 1062 认索引名），所以「撞名」分支只在 {@link PlayerStoreTest} 里测。
 */
class PlayerStoreSqlTest {

    private static final String ACCOUNT = "robot_0001";
    private static final AtomicLong CLOCK = new AtomicLong();
    private static final long RETENTION_MS = PlayerStore.FINAL_RECEIPT_RETENTION.toMillis();
    /**
     * 设了 {@code -Dgame.it.mysql=jdbc:mysql://127.0.0.1:3306} 就改跑真 MySQL（用户 {@code game.it.mysql.user}，缺省 root；
     * 口令取环境变量 GAME_MYSQL_PASSWORD），否则用 H2 的 MySQL 兼容模式。
     */
    private static final String MYSQL_URL = System.getProperty("game.it.mysql");
    private static final boolean REQUIRE_TIDB = Boolean.getBoolean("game.it.require-tidb");

    private AnnotationConfigApplicationContext context;
    private PlayerStore store;
    private PlayerMapper mapper;
    private TransactionTemplate tx;

    @BeforeEach
    void setUp() {
        CLOCK.set(1_000_000L);
        context = new AnnotationConfigApplicationContext(Config.class);
        store = context.getBean(PlayerStore.class);
        mapper = context.getBean(PlayerMapper.class);
        tx = new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
        store.ensureAccount(ACCOUNT);
    }

    @AfterEach
    void tearDown() {
        if(context!=null)context.close();
    }

    private long newPlayer(long playerId, String name) {
        PlayerRow row = new PlayerRow();
        row.setPlayerId(playerId);
        row.setAccount(ACCOUNT);
        row.setZoneId(1);
        row.setClassId(1);
        row.setGender(1);
        assertThat(store.createPlayerWithinCap(row, 5, List.of(name)).status()).isEqualTo(PlayerStore.CreateStatus.CREATED);
        return playerId;
    }

    private static PlayerRow save(long playerId, long epoch, int sceneConfigId, double x) {
        PlayerRow row = new PlayerRow();
        row.setPlayerId(playerId);
        row.setOwnerEpoch(epoch);
        row.setLevel(3);
        row.setSceneConfigId(sceneConfigId);
        row.setPosX(x);
        return row;
    }

    @Test
    void 账号级阶段一可交易60份配额跨角色与删角不重置_幂等封顶() {
        long p1 = newPlayer(99101, "配额主号");
        long p2 = newPlayer(99102, "配额小号");

        // 主号占满 45 份，幂等重调不重复扣减
        var r1 = store.syncAccountStage1Tradable(p1, 45);
        assertThat(r1).isEqualTo(new PlayerStore.Stage1TradableQuotaOutcome(true, 45, 45));
        var r1Again = store.syncAccountStage1Tradable(p1, 45);
        assertThat(r1Again).isEqualTo(new PlayerStore.Stage1TradableQuotaOutcome(true, 45, 45));

        // 模拟删角（仅删除 player 行与角色配额行）：账号累计 stage1_tradable_material_used 保持 45 绝不清零
        jdbc().update("DELETE FROM player WHERE player_id=?", p1);
        jdbc().update("DELETE FROM account_role_tradable_quota WHERE player_id=?", p1);

        // 同账号小号申请 25 份，只能批到剩余 15 份，账号累计封顶 60
        var r2 = store.syncAccountStage1Tradable(p2, 25);
        assertThat(r2).isEqualTo(new PlayerStore.Stage1TradableQuotaOutcome(true, 15, 60));

        // 第三角色再建角申请 10 份 -> 0 份，账号仍锁定 60/60
        long p3 = newPlayer(99103, "配额三号");
        var r3 = store.syncAccountStage1Tradable(p3, 10);
        assertThat(r3).isEqualTo(new PlayerStore.Stage1TradableQuotaOutcome(true, 0, 60));
    }

    // ================================================================ 归属协议

    @Test
    void 登录夺权在实际player锁内复核账号与原修订_旧账号和ABA旧修订均拒绝() {
        long p = newPlayer(9001, "提交归属闸");
        store.ensureAccount("new_owner");
        schemaJdbc().update("UPDATE player SET account='new_owner',owner_revision=2 WHERE player_id=?", p);
        assertThat(store.claimOwnership(p, ACCOUNT, 1, Duration.ofSeconds(3))).isInstanceOf(ClaimResult.NotFound.class);
        schemaJdbc().update("UPDATE player SET account=?,owner_revision=3 WHERE player_id=?", ACCOUNT, p);
        assertThat(store.claimOwnership(p, ACCOUNT, 1, Duration.ofSeconds(3))).isInstanceOf(ClaimResult.NotFound.class);
        assertThat(store.findPlayer(p).orElseThrow().getOwnerEpoch()).isZero();
        assertThat(store.claimOwnership(p, ACCOUNT, 3, Duration.ofSeconds(3))).isEqualTo(new ClaimResult.Claimed(1));
    }

    @Test
    void 持久交易锁阻止新加载准入和所有夺权_不留下OPEN或改变玩法字节() {
        long p = newPlayer(9002, "交易加载闸");
        var initialState = jdbc().queryForMap("SELECT data,saved_epoch,updated_at FROM player_state WHERE player_id=?", p);
        assertThat((byte[]) initialState.get("data")).isNotNull().isEmpty();
        assertThat(store.claimOwnership(p, ACCOUNT, 1, Duration.ofSeconds(3))).isEqualTo(new ClaimResult.Claimed(1));
        schemaJdbc().update("UPDATE player SET trade_listing_id=101 WHERE player_id=?", p);
        CLOCK.addAndGet(PlayerStore.OWNER_LEASE.toMillis() * 2);
        assertThat(store.claimOwnership(p, Duration.ofSeconds(3))).isEqualTo(new ClaimResult.Held(1));
        assertThat(store.loadForScene(p, 1, FINAL_SOURCE, Duration.ofSeconds(3))).isEmpty();
        assertThat(jdbc().queryForObject("SELECT COUNT(*) FROM player_final_save WHERE player_id=?", Long.class, p)).isZero();
        assertThat(jdbc().queryForObject("SELECT COUNT(*) FROM player_state WHERE player_id=?", Long.class, p)).isEqualTo(1);
        assertThat(jdbc().queryForObject("SELECT data FROM player_state WHERE player_id=?", byte[].class, p))
                .isEqualTo((byte[]) initialState.get("data"));
        assertThat(jdbc().queryForObject("SELECT saved_epoch FROM player_state WHERE player_id=?", Long.class, p))
                .isEqualTo(((Number) initialState.get("saved_epoch")).longValue());
        assertThat(jdbc().queryForObject("SELECT updated_at FROM player_state WHERE player_id=?", Long.class, p))
                .isEqualTo(((Number) initialState.get("updated_at")).longValue());
        assertThat(store.findPlayer(p).orElseThrow().getTradeListingId()).isEqualTo(101);
    }

    private static final String FINAL_SOURCE = "00000000-0000-0000-0000-000000000001";

    @Test
    void 完整场景准入只在首次同P加载登记_重放不能更改原件或给空原件补权() {
        long p = newPlayer(9004, "场景原件登记");
        assertThat(store.claimOwnership(p, ACCOUNT, 1, TX_TIMEOUT)).isEqualTo(new ClaimResult.Claimed(1));
        var original = com.game.proto.common.base.RoleAdmissionIdentity.newBuilder()
                .setPlayerId(p).setOwnerEpoch(1).setOwnerRevision(1).setSceneInstanceId(FINAL_SOURCE)
                .setGeneration(7).setSceneNodeId("scene-original").setSceneId(41).setZoneId(1)
                .setSessionId(2).setLoginGeneration(3).build();
        assertThat(store.loadForScene(original, "other-account", TX_TIMEOUT)).isEmpty();
        assertThat(jdbc().queryForObject("SELECT COUNT(*) FROM player_final_save WHERE player_id=?", Long.class, p)).isZero();
        assertThat(store.loadForScene(original, ACCOUNT, TX_TIMEOUT)).isPresent();
        assertThat(store.loadForScene(original, ACCOUNT, TX_TIMEOUT)).isPresent();
        assertThat(store.loadForScene(original.toBuilder().setGeneration(8).build(), ACCOUNT, TX_TIMEOUT)).isEmpty();
        assertThat(store.loadForScene(original.toBuilder().setOwnerRevision(2).build(), ACCOUNT, TX_TIMEOUT)).isEmpty();
        assertThat(jdbc().queryForObject("SELECT admission_proto FROM player_final_save WHERE player_id=? AND owner_epoch=1",
                byte[].class, p)).isEqualTo(com.game.common.player.SceneAdmissionAuthority.original(original));
        schemaJdbc().update("UPDATE player_final_save SET admission_proto=NULL WHERE player_id=?", p);
        assertThat(store.loadForScene(original, ACCOUNT, TX_TIMEOUT)).isEmpty();
    }

    @Test
    void 场景取消只释放完整相同原件并永久保留准入收据() {
        long p = newPlayer(9005, "取消原件范围");
        assertThat(store.claimOwnership(p, ACCOUNT, 1, TX_TIMEOUT)).isEqualTo(new ClaimResult.Claimed(1));
        var original = com.game.proto.common.base.RoleAdmissionIdentity.newBuilder()
                .setPlayerId(p).setOwnerEpoch(1).setOwnerRevision(1).setSceneInstanceId(FINAL_SOURCE)
                .setGeneration(1).setSceneNodeId("scene-original").setSceneId(41).setZoneId(1)
                .setSessionId(2).setLoginGeneration(1).build();
        assertThat(store.loadForScene(original, ACCOUNT, TX_TIMEOUT)).isPresent();
        assertThat(store.releaseSceneAdmission(original.toBuilder().setSceneInstanceId(OTHER_SOURCE).build(), ACCOUNT, TX_TIMEOUT)).isFalse();
        assertThat(store.releaseSceneAdmission(original, "other-account", TX_TIMEOUT)).isFalse();
        assertThat(store.releaseSceneAdmission(original.toBuilder().setGeneration(2).build(), ACCOUNT, TX_TIMEOUT)).isFalse();
        assertThat(store.releaseSceneAdmission(original, ACCOUNT, TX_TIMEOUT)).isTrue();
        assertThat(store.releaseSceneAdmission(original, ACCOUNT, TX_TIMEOUT)).isFalse();
        assertThat(jdbc().queryForObject("SELECT admission_proto FROM player_final_save WHERE player_id=? AND owner_epoch=1", byte[].class, p))
                .isEqualTo(com.game.common.player.SceneAdmissionAuthority.original(original));
    }
    private static final String OTHER_SOURCE = "00000000-0000-0000-0000-000000000002";

    private long finalSavePlayer(long id, String name) {
        long p = newPlayer(id, name);
        assertThat(store.claimOwnership(p)).isEqualTo(new ClaimResult.Claimed(1));
        assertThat(store.loadForScene(p, 1, FINAL_SOURCE, TX_TIMEOUT)).isPresent();
        assertThat(store.saveStateHeld(save(p, 1, 1, 1), facing(0.1))).isTrue();
        return p;
    }

    private String finalStatus(long playerId, long epoch) {
        return jdbc().queryForObject("SELECT status FROM player_final_save WHERE player_id = ? AND owner_epoch = ?",
                String.class, playerId, epoch);
    }

    private byte[] stateBytes(long playerId) {
        return jdbc().queryForObject("SELECT data FROM player_state WHERE player_id = ?",
                (rs, ignored) -> rs.getBytes(1), playerId);
    }

    private FinalSaveReceipt registerFinal(long playerId) {
        return store.registerFinalSave(save(playerId, 1, 2, 42.5), facing(0.9).toByteArray(), FINAL_SOURCE, TX_TIMEOUT);
    }

    @Test
    void 最终登记先独立提交完整待办_不提前改玩法状态或冒APPLIED() {
        long p = finalSavePlayer(1901, "终存甲");
        FinalSaveReceipt accepted = registerFinal(p);

        assertThat(accepted.status()).isEqualTo(FinalSaveStatus.ACCEPTED);
        assertThat(accepted.playerId()).isEqualTo(p);
        assertThat(accepted.ownerEpoch()).isEqualTo(1);
        assertThat(accepted.saveSeq()).isEqualTo(1);
        assertThat(accepted.sourceInstance()).isEqualTo(FINAL_SOURCE);
        assertThat(accepted.payloadDigest()).hasSize(64);
        assertThat(finalStatus(p, 1)).isEqualTo("PENDING");
        assertThat(store.loadState(p)).as("TX1 只是接管，尚未到账 player_state").isEqualTo(facing(0.1));
        assertThat(store.findPlayer(p).orElseThrow().getPosX()).isEqualTo(1);
        assertThat(owner(p).released()).isFalse();

        assertThat(store.completeFinalSave(p, 1, TX_TIMEOUT).status()).isEqualTo(FinalSaveStatus.APPLIED);
        assertThat(finalStatus(p, 1)).isEqualTo("APPLIED");
        assertThat(store.loadState(p)).isEqualTo(facing(0.9));
        assertThat(store.findPlayer(p).orElseThrow().getPosX()).isEqualTo(42.5);
        assertThat(savedEpoch(p)).isEqualTo(1);
        assertThat(owner(p).released()).isTrue();
        var receipt = jdbc().queryForMap("SELECT data, payload_digest FROM player_final_save WHERE player_id = ? AND owner_epoch = 1", p);
        assertThat(receipt.get("data")).as("内容已在 player_state，收据不再多存一份").isNull();
        assertThat(receipt.get("payload_digest")).isNotNull();
        assertThat(registerFinal(p)).as("只凭摘要照样认回同一次登记").isEqualTo(store.probeFinalSave(p, 1, TX_TIMEOUT));
        assertThat(store.registerFinalSave(save(p, 1, 2, 42.5), facing(8).toByteArray(), FINAL_SOURCE, TX_TIMEOUT).status())
                .as("内容不同的重投仍是冲突").isEqualTo(FinalSaveStatus.CONFLICT);
    }

    @Test
    void state点锁不阻最终登记_TX2等待期间SQL待办已能被独立连接读到() throws Exception {
        long p = finalSavePlayer(1902, "终存乙");
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CompletableFuture<Void> holder = holdRowLock(() -> jdbc().queryForObject(
                "SELECT player_id FROM player_state WHERE player_id = ? FOR UPDATE", Long.class, p), locked, release, false);
        assertThat(locked.await(5, TimeUnit.SECONDS)).isTrue();
        CompletableFuture<FinalSaveReceipt> applying = null;
        try {
            assertThat(registerFinal(p).status()).as("TX1 不接触被点锁的 player_state").isEqualTo(FinalSaveStatus.ACCEPTED);
            applying = CompletableFuture.supplyAsync(() -> store.completeFinalSave(p, 1, Duration.ofSeconds(10)));
            CompletableFuture<FinalSaveReceipt> waiting = applying;
            assertThatThrownBy(() -> waiting.get(250, TimeUnit.MILLISECONDS))
                    .as("完成事务受第二表锁阻挡，不能在第一表 ACK 后冒成功")
                    .isInstanceOf(java.util.concurrent.TimeoutException.class);
            assertThat(finalStatus(p, 1)).isEqualTo("PENDING");
            assertThat(stateBytes(p)).containsExactly(facing(0.1).toByteArray());
        } finally {
            release.countDown();
            holder.get(15, TimeUnit.SECONDS);
            if (applying != null) {
                assertThat(applying.get(15, TimeUnit.SECONDS).status()).isEqualTo(FinalSaveStatus.APPLIED);
            }
        }
        assertThat(stateBytes(p)).containsExactly(facing(0.9).toByteArray());
        assertThat(owner(p).released()).isTrue();
    }

    @Test
    void state点锁导致TX2预算耗尽_原待办保持PENDING_释放锁后新事务完成() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(MYSQL_URL != null,
                "H2 行锁等待不遵守 JDBC 查询超时，本例需要真实 MySQL/TiDB");
        long p = finalSavePlayer(1903, "终存丙");
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CompletableFuture<Void> holder = holdRowLock(() -> jdbc().queryForObject(
                "SELECT player_id FROM player_state WHERE player_id = ? FOR UPDATE", Long.class, p), locked, release, false);
        assertThat(locked.await(5, TimeUnit.SECONDS)).isTrue();
        try {
            assertThat(registerFinal(p).status()).isEqualTo(FinalSaveStatus.ACCEPTED);
            assertThat(store.completeFinalSave(p, 1, Duration.ofSeconds(1)).status()).isEqualTo(FinalSaveStatus.TIMED_OUT);
            assertThat(finalStatus(p, 1)).isEqualTo("PENDING");
            assertThat(owner(p).released()).isFalse();
            assertThat(stateBytes(p)).containsExactly(facing(0.1).toByteArray());
        } finally {
            release.countDown();
            holder.get(15, TimeUnit.SECONDS);
        }
        assertThat(store.completeFinalSave(p, 1, TX_TIMEOUT).status()).isEqualTo(FinalSaveStatus.APPLIED);
        assertThat(stateBytes(p)).containsExactly(facing(0.9).toByteArray());
    }

    @Test
    void 登记提交后丢弃应答_独立Store按原键与来源认回同一凭据_只留一条待办() {
        long p = finalSavePlayer(1904, "终存丁");
        registerFinal(p); // 模拟调用者没有收到这个事务的结果；不冒网络故障或真进程重启。
        PlayerStore other = new PlayerStore(mapper, CLOCK::get, context.getBean(PlatformTransactionManager.class));
        FinalSaveReceipt probed = other.probeFinalSave(p, 1, TX_TIMEOUT);
        FinalSaveReceipt retried = other.registerFinalSave(save(p, 1, 2, 42.5), facing(0.9).toByteArray(),
                FINAL_SOURCE, TX_TIMEOUT);

        assertThat(probed.status()).isEqualTo(FinalSaveStatus.ACCEPTED);
        assertThat(retried).isEqualTo(probed);
        assertThat(jdbc().queryForObject("SELECT COUNT(*) FROM player_final_save WHERE player_id = ?", Long.class, p))
                .isEqualTo(1);
        assertThat(other.completeFinalSave(p, 1, TX_TIMEOUT).status()).isEqualTo(FinalSaveStatus.APPLIED);
        assertThat(other.completeFinalSave(p, 1, TX_TIMEOUT).status()).isEqualTo(FinalSaveStatus.APPLIED);
        assertThat(other.probeFinalSave(p, 1, TX_TIMEOUT).payloadDigest()).isEqualTo(probed.payloadDigest());
    }

    @Test
    void 同一最终键不同bytes或标量或来源明确冲突_不覆盖原凭据() {
        long p = finalSavePlayer(1905, "终存戊");
        FinalSaveReceipt original = registerFinal(p);
        assertThat(store.registerFinalSave(save(p, 1, 2, 42.5), facing(8).toByteArray(), FINAL_SOURCE, TX_TIMEOUT).status())
                .isEqualTo(FinalSaveStatus.CONFLICT);
        assertThat(store.registerFinalSave(save(p, 1, 2, 42.6), facing(0.9).toByteArray(), FINAL_SOURCE, TX_TIMEOUT).status())
                .isEqualTo(FinalSaveStatus.CONFLICT);
        assertThat(store.registerFinalSave(save(p, 1, 2, 42.5), facing(0.9).toByteArray(), OTHER_SOURCE, TX_TIMEOUT).status())
                .isEqualTo(FinalSaveStatus.CONFLICT);
        assertThat(store.probeFinalSave(p, 1, TX_TIMEOUT)).isEqualTo(original);
        assertThat(store.completeFinalSave(p, 1, TX_TIMEOUT).status()).isEqualTo(FinalSaveStatus.APPLIED);
        assertThat(store.loadState(p)).isEqualTo(facing(0.9));
    }

    @Test
    void 最终应用保留未知字段原bytes_重复应用不再次修改更新时间() throws Exception {
        long p = finalSavePlayer(1906, "终存己");
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        bytes.write(facing(0.9).toByteArray());
        com.google.protobuf.CodedOutputStream coded = com.google.protobuf.CodedOutputStream.newInstance(bytes);
        coded.writeUInt64(18_001, 77);
        coded.flush();
        byte[] frozen = bytes.toByteArray();
        assertThat(store.registerFinalSave(save(p, 1, 2, 42.5), frozen, FINAL_SOURCE, TX_TIMEOUT).status())
                .isEqualTo(FinalSaveStatus.ACCEPTED);
        assertThat(store.completeFinalSave(p, 1, TX_TIMEOUT).status()).isEqualTo(FinalSaveStatus.APPLIED);
        long updatedAt = store.findPlayer(p).orElseThrow().getUpdatedAt();
        CLOCK.addAndGet(17);
        assertThat(store.completeFinalSave(p, 1, TX_TIMEOUT).status()).isEqualTo(FinalSaveStatus.APPLIED);
        assertThat(stateBytes(p)).as("直接复制冻结原字节，不能 parse/reserialize 丢掉未来字段").containsExactly(frozen);
        assertThat(store.loadState(p).getUnknownFields().hasField(18_001)).isTrue();
        assertThat(store.findPlayer(p).orElseThrow().getUpdatedAt()).isEqualTo(updatedAt);
    }

    @Test
    void PENDING门禁拒绝在线写裸释放与handoff_普通claim不能读旧态() {
        long p = finalSavePlayer(1907, "终存庚");
        registerFinal(p);
        assertThat(store.saveStateHeld(save(p, 1, 9, 99), facing(9))).isFalse();
        assertThatThrownBy(() -> store.saveStateAndRelease(save(p, 1, 9, 99), facing(9)))
                .isInstanceOf(IllegalStateException.class);
        assertThat(store.releaseOwnership(p, 1)).isFalse();
        CLOCK.addAndGet(PlayerStore.OWNER_LEASE.toMillis() + 1);
        assertThat(owner(p).ownerEpoch()).isEqualTo(1);
        ClaimResult result = store.claimOwnership(p);
        if (result instanceof ClaimResult.Claimed claimed) {
            assertThat(claimed.ownerEpoch()).isEqualTo(2);
            assertThat(store.loadState(p)).isEqualTo(facing(0.9));
            assertThat(finalStatus(p, 1)).isEqualTo("APPLIED");
        } else {
            assertThat(result).isEqualTo(new ClaimResult.Held(1));
            assertThat(finalStatus(p, 1)).isEqualTo("PENDING");
        }
    }

    @Test
    void PENDING的handoff可先完成原终态但不得用迟到快照交出新代() {
        for (HandOffMode mode : HandOffMode.values()) {
            long p = finalSavePlayer(1920 + mode.ordinal(), "终交" + mode.ordinal());
            registerFinal(p);
            assertThat(handOff(p, 1, 9, 99, facing(9), mode)).isNotInstanceOf(HandOffResult.HandedOff.class);
            assertThat(owner(p).ownerEpoch()).isEqualTo(1);
            if (finalStatus(p, 1).equals("APPLIED")) {
                assertThat(store.loadState(p)).isEqualTo(facing(0.9));
            } else {
                assertThat(finalStatus(p, 1)).isEqualTo("PENDING");
                assertThat(store.loadState(p)).isEqualTo(facing(0.1));
            }
        }
    }

    @Test
    void 无意图的兼容最终写已经释放后_迟到同E不同payload不能再覆盖() {
        long p=newPlayer(1980,"旧签名终态");
        assertThat(store.claimOwnership(p)).isEqualTo(new ClaimResult.Claimed(1));
        assertThat(store.saveStateAndRelease(save(p,1,2,42.5),facing(0.9))).isTrue();
        assertThat(store.saveStateAndRelease(save(p,1,3,99),facing(0.2))).isFalse();
        assertThat(stateBytes(p)).containsExactly(facing(0.9).toByteArray());
        assertThat(owner(p).released()).isTrue();
    }

    @Test
    void APPLIED后同E迟到兼容最终写不能盖掉终态_同payload无来源也不能冒原请求() {
        long p = finalSavePlayer(1908, "终存辛");
        FinalSaveReceipt accepted = registerFinal(p);
        store.completeFinalSave(p, 1, TX_TIMEOUT);
        List<Object> before = everything(p);
        assertThatThrownBy(() -> store.saveStateAndRelease(save(p, 1, 9, 99), facing(9)))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> store.saveStateAndRelease(save(p, 1, 2, 42.5), facing(0.9)))
                .isInstanceOf(IllegalStateException.class);
        assertThat(store.saveStateHeld(save(p, 1, 9, 99), facing(9))).isFalse();
        assertThat(store.registerFinalSave(save(p, 1, 2, 42.5), facing(0.9).toByteArray(), OTHER_SOURCE, TX_TIMEOUT).status())
                .isEqualTo(FinalSaveStatus.CONFLICT);
        assertThat(everything(p)).isEqualTo(before);
        assertThat(store.probeFinalSave(p, 1, TX_TIMEOUT).payloadDigest()).isEqualTo(accepted.payloadDigest());
    }

    @Test
    void OPEN绑定本实例且不释放_跨实例同E加载拒绝_无最终意图仍保留原TTL接管() {
        long p = finalSavePlayer(1909, "终存壬");
        assertThat(finalStatus(p, 1)).isEqualTo("OPEN");
        assertThat(store.loadForScene(p, 1, FINAL_SOURCE, TX_TIMEOUT)).isPresent();
        assertThat(store.loadForScene(p, 1, OTHER_SOURCE, TX_TIMEOUT)).isEmpty();
        assertThat(store.releaseOwnership(p, 1)).as("已准入实例不能被迟到login裸释放").isFalse();
        CLOCK.addAndGet(PlayerStore.OWNER_LEASE.toMillis());
        assertThat(store.claimOwnership(p)).as("恰好租约到期仍持有").isEqualTo(new ClaimResult.Held(1));
        CLOCK.incrementAndGet();
        assertThat(store.claimOwnership(p)).isEqualTo(new ClaimResult.Claimed(2));
        assertThat(store.loadForScene(p, 1, FINAL_SOURCE, TX_TIMEOUT)).isEmpty();
        assertThat(store.loadForScene(p, 2, OTHER_SOURCE, TX_TIMEOUT)).isPresent();
        assertThat(registerFinal(p).status()).isEqualTo(FinalSaveStatus.FENCED);
        assertThat(owner(p).ownerEpoch()).isEqualTo(2);
    }

    @Test
    void PENDING与APPLIED及释放后的同E均不能重新加载_新E照常准入() {
        long p = finalSavePlayer(1910, "终存癸");
        registerFinal(p);
        assertThat(store.loadForScene(p, 1, FINAL_SOURCE, TX_TIMEOUT)).isEmpty();
        store.completeFinalSave(p, 1, TX_TIMEOUT);
        assertThat(store.loadForScene(p, 1, FINAL_SOURCE, TX_TIMEOUT)).isEmpty();
        assertThat(store.claimOwnership(p)).isEqualTo(new ClaimResult.Claimed(2));
        var loaded = store.loadForScene(p, 2, OTHER_SOURCE, TX_TIMEOUT).orElseThrow();
        assertThat(loaded.row().getOwnerEpoch()).isEqualTo(2);
        assertThat(loaded.row().getPosX()).isEqualTo(42.5);
        assertThat(loaded.state()).isEqualTo(facing(0.9));
    }

    @Test
    void 最终存盘完整保留外观与挂机月卡标量_篡改月卡列摘要冲突且显式清零生效() {
        long p = finalSavePlayer(19101, "终存外观月卡");
        PlayerRow firstFinal = save(p, 1, 2, 42.5);
        firstFinal.setAppearanceId("skin_lotus_01");
        firstFinal.setAfkPassExpiresAt(1_900_000_000L);
        firstFinal.setAfkPassLastReqId(88001L);
        byte[] stateBytes = facing(0.9).toByteArray();
        var accepted = store.registerFinalSave(firstFinal, stateBytes, FINAL_SOURCE, TX_TIMEOUT);
        assertThat(accepted.status()).isEqualTo(FinalSaveStatus.ACCEPTED);

        // 篡改 player_final_save 的月卡到期列后必须按摘要冲突拦截，绝不静默落库。
        schemaJdbc().update("UPDATE player_final_save SET afk_pass_expires_at = ? WHERE player_id = ? AND owner_epoch = 1",
                1_900_000_999L, p);
        assertThat(store.completeFinalSave(p, 1, TX_TIMEOUT).status()).isEqualTo(FinalSaveStatus.CONFLICT);
        schemaJdbc().update("UPDATE player_final_save SET afk_pass_expires_at = ? WHERE player_id = ? AND owner_epoch = 1",
                1_900_000_000L, p);

        assertThat(store.completeFinalSave(p, 1, TX_TIMEOUT).status()).isEqualTo(FinalSaveStatus.APPLIED);
        PlayerRow afterFirst = store.findPlayer(p).orElseThrow();
        assertThat(afterFirst.getAppearanceId()).isEqualTo("skin_lotus_01");
        assertThat(afterFirst.getAfkPassExpiresAt()).isEqualTo(1_900_000_000L);
        assertThat(afterFirst.getAfkPassLastReqId()).isEqualTo(88001L);

        // 下一代 GM 显式清零（0L）经最终存盘必须覆盖库内旧到期时间；外观为空串则沿用库内旧外观。
        assertThat(store.claimOwnership(p)).isEqualTo(new ClaimResult.Claimed(2));
        assertThat(store.loadForScene(p, 2, OTHER_SOURCE, TX_TIMEOUT)).isPresent();
        PlayerRow clearFinal = save(p, 2, 2, 43.0);
        clearFinal.setAfkPassExpiresAt(0L);
        clearFinal.setAfkPassLastReqId(88001L);
        assertThat(store.registerFinalSave(clearFinal, facing(1.2).toByteArray(), OTHER_SOURCE, TX_TIMEOUT).status())
                .isEqualTo(FinalSaveStatus.ACCEPTED);
        assertThat(store.completeFinalSave(p, 2, TX_TIMEOUT).status()).isEqualTo(FinalSaveStatus.APPLIED);
        PlayerRow afterClear = store.findPlayer(p).orElseThrow();
        assertThat(afterClear.getAppearanceId()).isEqualTo("skin_lotus_01");
        assertThat(afterClear.getAfkPassExpiresAt()).isZero();
        assertThat(afterClear.getAfkPassLastReqId()).isEqualTo(88001L);
    }

    @Test
    void 损坏或原epoch已被外部改动的PENDING不删除不改绑也不写回() {
        long p = finalSavePlayer(1911, "终存子");
        registerFinal(p);
        schemaJdbc().update("UPDATE player_final_save SET data = ? WHERE player_id = ? AND owner_epoch = 1", facing(8).toByteArray(), p);
        assertThat(store.completeFinalSave(p, 1, TX_TIMEOUT).status()).isEqualTo(FinalSaveStatus.CONFLICT);
        assertThat(finalStatus(p, 1)).isEqualTo("PENDING");
        assertThat(store.loadState(p)).isEqualTo(facing(0.1));
        schemaJdbc().update("UPDATE player_final_save SET data = ? WHERE player_id = ? AND owner_epoch = 1", facing(0.9).toByteArray(), p);
        schemaJdbc().update("UPDATE player SET owner_epoch = 2 WHERE player_id = ?", p);
        assertThat(store.completeFinalSave(p, 1, TX_TIMEOUT).status()).isEqualTo(FinalSaveStatus.FENCED);
        assertThat(finalStatus(p, 1)).isEqualTo("PENDING");
        assertThat(jdbc().queryForObject("SELECT source_instance FROM player_final_save WHERE player_id = ? AND owner_epoch = 1",
                String.class, p)).isEqualTo(FINAL_SOURCE);
        assertThat(store.loadState(p)).isEqualTo(facing(0.1));
    }

    @Test
    void 没有意图的精确探测返回NOT_FOUND_不能捏造持久凭据() {
        long p = newPlayer(1912, "终存丑");
        assertThat(store.probeFinalSave(p, 1, TX_TIMEOUT).status()).isEqualTo(FinalSaveStatus.NOT_FOUND);
        assertThat(store.completeFinalSave(p, 1, TX_TIMEOUT).status()).isEqualTo(FinalSaveStatus.NOT_FOUND);
        assertThat(store.claimOwnership(p)).isEqualTo(new ClaimResult.Claimed(1));
    }

    @Test
    void OPEN只存准入身份_不伪造最终快照或摘要() {
        long p = finalSavePlayer(1913, "终存寅");
        var admission = jdbc().queryForMap("SELECT status, source_instance, data, payload_digest FROM player_final_save "
                + "WHERE player_id = ? AND owner_epoch = 1", p);
        assertThat(admission.get("status")).isEqualTo("OPEN");
        assertThat(admission.get("source_instance")).isEqualTo(FINAL_SOURCE);
        assertThat(admission.get("data")).isNull();
        assertThat(admission.get("payload_digest")).isNull();
        assertThat(store.probeFinalSave(p, 1, TX_TIMEOUT).status()).as("OPEN 不能认成已登记最终态")
                .isNotIn(FinalSaveStatus.ACCEPTED, FinalSaveStatus.APPLIED);
    }

    @Test
    void 两个补偿事务竞争同一最终键_最终只应用同一份原始快照() throws Exception {
        long p = finalSavePlayer(1914, "终存卯");
        FinalSaveReceipt accepted = registerFinal(p);
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            java.util.concurrent.CyclicBarrier start = new java.util.concurrent.CyclicBarrier(2);
            java.util.concurrent.Future<FinalSaveReceipt> first = pool.submit(() -> {
                start.await();
                return store.completeFinalSave(p, 1, TX_TIMEOUT);
            });
            java.util.concurrent.Future<FinalSaveReceipt> second = pool.submit(() -> {
                start.await();
                return store.completeFinalSave(p, 1, TX_TIMEOUT);
            });
            assertThat(first.get(15, TimeUnit.SECONDS).status()).isEqualTo(FinalSaveStatus.APPLIED);
            assertThat(second.get(15, TimeUnit.SECONDS).status()).isEqualTo(FinalSaveStatus.APPLIED);
            assertThat(store.probeFinalSave(p, 1, TX_TIMEOUT).payloadDigest()).isEqualTo(accepted.payloadDigest());
            assertThat(stateBytes(p)).containsExactly(facing(0.9).toByteArray());
            assertThat(savedEpoch(p)).isEqualTo(1);
            assertThat(store.claimOwnership(p)).isEqualTo(new ClaimResult.Claimed(2));
        } finally {
            pool.shutdownNow();
            assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void 登记语句已执行但调用截止已到_整个TX1回滚_OPEN仍不是持久最终凭据() {
        long p = finalSavePlayer(1915, "终存辰");
        AtomicLong nanos = new AtomicLong();
        PlayerMapper delayed = observed(method -> {
            if (method.equals("registerOpenFinalSave")) {
                nanos.addAndGet(BUDGET.toNanos());
            }
        });
        PlayerStore timed = timedStore(delayed, nanos);
        assertThat(timed.registerFinalSave(save(p, 1, 2, 42.5), facing(0.9).toByteArray(), FINAL_SOURCE, BUDGET).status())
                .isEqualTo(FinalSaveStatus.TIMED_OUT);
        assertThat(finalStatus(p, 1)).isEqualTo("OPEN");
        assertThat(store.probeFinalSave(p, 1, TX_TIMEOUT).status()).isNotIn(FinalSaveStatus.ACCEPTED, FinalSaveStatus.APPLIED);
        assertThat(stateBytes(p)).containsExactly(facing(0.1).toByteArray());
        assertThat(owner(p).released()).isFalse();
    }

    @Test
    void 登记与完成不许加入调用者外层事务_避免把两阶段重新合成一次提交() {
        long p = finalSavePlayer(1916, "终存巳");
        assertThatThrownBy(() -> tx.executeWithoutResult(ignored -> registerFinal(p)))
                .isInstanceOf(IllegalStateException.class);
        assertThat(finalStatus(p, 1)).isEqualTo("OPEN");
        registerFinal(p);
        assertThatThrownBy(() -> tx.executeWithoutResult(ignored -> store.completeFinalSave(p, 1, TX_TIMEOUT)))
                .isInstanceOf(IllegalStateException.class);
        assertThat(finalStatus(p, 1)).isEqualTo("PENDING");
        assertThat(owner(p).released()).isFalse();
    }

    @Test
    void 补偿延后只改调度元数据_不能删除待办改绑来源或让OPEN混入扫描() {
        // 相差 64 的号在同一片，另一片的待办不该混进来
        long first = finalSavePlayer(1917, "终存午");
        long second = finalSavePlayer(1917 + 64, "终存未");
        long open = finalSavePlayer(1917 + 128, "终存申");
        long elsewhere = finalSavePlayer(1918, "终存酉二");
        int shard = WorkShard.shardOf(first);
        FinalSaveReceipt original = registerFinal(first);
        registerFinal(second);
        registerFinal(elsewhere);
        assertThat(store.dueFinalSaves(WorkShard.shardOf(elsewhere), CLOCK.get(), 32))
                .containsExactly(new PlayerStore.FinalSaveKey(elsewhere, 1));
        assertThat(store.dueFinalSaves(shard, CLOCK.get(), 1))
                .containsExactly(new PlayerStore.FinalSaveKey(first, 1));
        store.postponeFinalSave(first, 1, CLOCK.get() + 100, "sql_timeout", TX_TIMEOUT);
        assertThat(store.dueFinalSaves(shard, CLOCK.get(), 32))
                .containsExactly(new PlayerStore.FinalSaveKey(second, 1));
        assertThat(store.probeFinalSave(first, 1, TX_TIMEOUT)).isEqualTo(original);
        assertThat(finalStatus(first, 1)).isEqualTo("PENDING");
        assertThat(finalStatus(open, 1)).isEqualTo("OPEN");
        assertThat(jdbc().queryForObject("SELECT attempt_count FROM player_final_save WHERE player_id = ? AND owner_epoch = 1",
                Long.class, first)).isEqualTo(1);
        CLOCK.addAndGet(100);
        assertThat(store.dueFinalSaves(shard, CLOCK.get(), 32))
                .containsExactly(new PlayerStore.FinalSaveKey(second, 1), new PlayerStore.FinalSaveKey(first, 1));
        assertThatThrownBy(() -> store.dueFinalSaves(shard, CLOCK.get(), 33)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void 未知NULL或宽松等值状态逐字节隔离_不能按TTL夺权恢复在线写或加载() {
        long p=finalSavePlayer(1940,"隔离状态甲");
        registerFinal(p);
        // 故意破坏存量结构；启动M14本会拒启，这里证明已运行实例也不能把NULL当合法终态。
        schemaJdbc().execute(MYSQL_URL==null
                ? "ALTER TABLE player_final_save ALTER COLUMN status DROP NOT NULL"
                : "ALTER TABLE player_final_save MODIFY status VARCHAR(16) NULL");
        CLOCK.addAndGet(PlayerStore.OWNER_LEASE.toMillis()+1);
        byte[] before=stateBytes(p);
        for(String broken:java.util.Arrays.asList("BROKEN","pending","PENDING ","open","OPEN ","applied","APPLIED ",null)) {
            schemaJdbc().update("UPDATE player_final_save SET status=? WHERE player_id=? AND owner_epoch=1",broken,p);
            assertThat(store.claimOwnership(p)).as("状态="+broken).isEqualTo(new ClaimResult.Held(1));
            assertThat(store.claimOwnership(p,TX_TIMEOUT)).isEqualTo(new ClaimResult.Held(1));
            assertThat(store.loadForScene(p,1,FINAL_SOURCE,TX_TIMEOUT)).isEmpty();
            assertThat(store.saveStateHeld(save(p,1,2,99),facing(9))).isFalse();
            assertThat(store.releaseOwnership(p,1)).isFalse();
            assertThatThrownBy(()->store.saveStateAndRelease(save(p,1,2,99),facing(9)))
                    .isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(()->handOff(p,1,2,99,facing(9))).isInstanceOf(IllegalStateException.class);
            assertThat(registerFinal(p).status()).isEqualTo(FinalSaveStatus.CONFLICT);
            assertThat(store.completeFinalSave(p,1,TX_TIMEOUT).status()).isEqualTo(FinalSaveStatus.CONFLICT);
            assertThat(store.probeFinalSave(p,1,TX_TIMEOUT).status()).isEqualTo(FinalSaveStatus.CONFLICT);
            assertThat(store.dueFinalSaves(WorkShard.shardOf(p),CLOCK.get(),32)).isEmpty();
            assertThat(finalStatus(p,1)).isEqualTo(broken);
            assertThat(owner(p).ownerEpoch()).isEqualTo(1);
            assertThat(owner(p).released()).isFalse();
            assertThat(stateBytes(p)).containsExactly(before);
        }
    }

    @Test
    void 异E未知意图也阻断全部入口_大小写尾空格不能被旧终态清理删除() {
        long p=finalSavePlayer(1941,"隔离状态乙");registerFinal(p);
        schemaJdbc().update("UPDATE player SET owner_epoch=2,owner_released=1,owner_lease_until=0 WHERE player_id=?",p);
        CLOCK.addAndGet(100_000);
        byte[] before=stateBytes(p);
        for(String broken:List.of("BROKEN","open","OPEN ","applied","APPLIED ")) {
            schemaJdbc().update("UPDATE player_final_save SET status=?,applied_at=1 WHERE player_id=? AND owner_epoch=1",broken,p);
            assertThat(store.claimOwnership(p,TX_TIMEOUT)).isEqualTo(new ClaimResult.Held(2));
            assertThat(store.loadForScene(p,2,OTHER_SOURCE,TX_TIMEOUT)).isEmpty();
            assertThat(store.saveStateHeld(save(p,2,2,99),facing(9))).isFalse();
            assertThat(store.saveStateAndRelease(save(p,2,2,99),facing(9))).isFalse();
            assertThat(store.releaseOwnership(p,2)).isFalse();
            assertThatThrownBy(()->handOff(p,2,2,99,facing(9))).isInstanceOf(IllegalStateException.class);
            assertThat(store.registerFinalSave(save(p,2,2,99),facing(9).toByteArray(),OTHER_SOURCE,TX_TIMEOUT).status())
                    .isEqualTo(FinalSaveStatus.CONFLICT);
            assertThat(store.cleanRetiredFinalSaves(WorkShard.shardOf(p),CLOCK.get(),32,TX_TIMEOUT)).isZero();
            assertThat(finalStatus(p,1)).isEqualTo(broken);
            assertThat(owner(p).ownerEpoch()).isEqualTo(2);
            assertThat(stateBytes(p)).containsExactly(before);
        }
    }

    @Test
    void 当前E合法PENDING也不能帮助完成后绕过另一代未知意图() {
        long p=finalSavePlayer(1942,"隔离状态丙");registerFinal(p);
        assertThat(store.completeFinalSave(p,1,TX_TIMEOUT).status()).isEqualTo(FinalSaveStatus.APPLIED);
        assertThat(store.claimOwnership(p)).isEqualTo(new ClaimResult.Claimed(2));
        byte[] later=facing(2).toByteArray();
        assertThat(store.registerFinalSave(save(p,2,2,99),later,OTHER_SOURCE,TX_TIMEOUT).status()).isEqualTo(FinalSaveStatus.ACCEPTED);
        // 故障注入一个更大E的损坏记录，让合法PENDING在按epoch排序时排在前面。
        schemaJdbc().update("UPDATE player_final_save SET owner_epoch=3,status='BROKEN' WHERE player_id=? AND owner_epoch=1",p);
        assertThat(store.claimOwnership(p,TX_TIMEOUT)).isEqualTo(new ClaimResult.Held(2));
        assertThat(store.completeFinalSave(p,2,TX_TIMEOUT).status()).isEqualTo(FinalSaveStatus.CONFLICT);
        assertThat(finalStatus(p,2)).isEqualTo("PENDING");
        assertThat(finalStatus(p,3)).isEqualTo("BROKEN");
        assertThat(owner(p).ownerEpoch()).isEqualTo(2);
        assertThat(stateBytes(p)).containsExactly(facing(0.9).toByteArray());
    }

    @Test
    void 真SQL_uint32高位配置完整写入读回_独立接管摘要与最终原bytes一致() {
        org.junit.jupiter.api.Assumptions.assumeTrue(MYSQL_URL!=null,"H2的INT UNSIGNED按有符号INT处理；高位边界须真MySQL或TiDB");
        int offset=0;
        for(int config:new int[]{Integer.MIN_VALUE,-1}) {
            long p=1950+offset++;
            PlayerRow created=freshRow(p);created.setSceneConfigId(config);
            assertThat(store.createPlayerWithinCap(created,5,List.of("高位配置"+p)).status()).isEqualTo(PlayerStore.CreateStatus.CREATED);
            assertThat(store.findPlayer(p).orElseThrow().getSceneConfigId()).isEqualTo(config);
            assertThat(store.listPlayers(ACCOUNT).stream().filter(row->row.getPlayerId()==p).findFirst().orElseThrow().getSceneConfigId()).isEqualTo(config);
            assertThat(store.claimOwnership(p)).isEqualTo(new ClaimResult.Claimed(1));
            if(config==Integer.MIN_VALUE)assertThat(store.loadForScene(p,1,FINAL_SOURCE,TX_TIMEOUT)).isPresent();
            PlayerRow frozen=save(p,1,config,42.5);byte[] bytes=facing(0.9).toByteArray();
            assertThat(store.saveStateHeld(frozen,facing(0.1))).isTrue();
            var accepted=store.registerFinalSave(frozen,bytes,FINAL_SOURCE,TX_TIMEOUT);
            assertThat(accepted.status()).isEqualTo(FinalSaveStatus.ACCEPTED);
            assertThat(jdbc().queryForObject("SELECT scene_config_id FROM player_final_save WHERE player_id=? AND owner_epoch=1",Long.class,p))
                    .isEqualTo(Integer.toUnsignedLong(config));
            PlayerStore independent=new PlayerStore(mapper,CLOCK::get,context.getBean(PlatformTransactionManager.class));
            assertThat(independent.registerFinalSave(frozen,bytes,FINAL_SOURCE,TX_TIMEOUT)).isEqualTo(accepted);
            assertThat(accepted.payloadDigest()).isEqualTo(java.util.HexFormat.of().formatHex(PlayerStore.finalSaveDigest(frozen,bytes)));
            assertThat(independent.completeFinalSave(p,1,TX_TIMEOUT).status()).isEqualTo(FinalSaveStatus.APPLIED);
            assertThat(stateBytes(p)).containsExactly(bytes);
            assertThat(jdbc().queryForObject("SELECT scene_config_id FROM player WHERE player_id=?",Long.class,p))
                    .isEqualTo(Integer.toUnsignedLong(config));
            assertThat(store.findPlayer(p).orElseThrow().getSceneConfigId()).isEqualTo(config);
            assertThat(store.claimOwnership(p)).isEqualTo(new ClaimResult.Claimed(2));
            assertThat(store.handOffOwnership(save(p,2,config,50),facing(1),CLOCK.get()+60_000,CLOCK.get(),TX_TIMEOUT))
                    .isInstanceOf(HandOffResult.HandedOff.class);
            assertThat(store.saveStateAndRelease(save(p,3,config,51),facing(2))).isTrue();
            assertThat(store.findPlayer(p).orElseThrow().getSceneConfigId()).isEqualTo(config);
            assertThat(jdbc().queryForObject("SELECT scene_config_id FROM player WHERE player_id=?",Long.class,p))
                    .isEqualTo(Integer.toUnsignedLong(config));
        }
    }

    @Test
    void SQL意图状态或来源损坏不被原payload重投冒认为持久接管成功() {
        long p = finalSavePlayer(1922, "终存酉");
        registerFinal(p);
        schemaJdbc().update("UPDATE player_final_save SET status = 'BROKEN' WHERE player_id = ? AND owner_epoch = 1", p);
        assertThat(registerFinal(p).status()).isEqualTo(FinalSaveStatus.CONFLICT);
        assertThat(store.probeFinalSave(p, 1, TX_TIMEOUT).status()).isEqualTo(FinalSaveStatus.CONFLICT);
        assertThat(store.completeFinalSave(p, 1, TX_TIMEOUT).status()).isEqualTo(FinalSaveStatus.CONFLICT);
        assertThat(stateBytes(p)).containsExactly(facing(0.1).toByteArray());
        schemaJdbc().update("UPDATE player_final_save SET status = 'PENDING', source_instance = 'bad source' "
                + "WHERE player_id = ? AND owner_epoch = 1", p);
        assertThat(store.completeFinalSave(p, 1, TX_TIMEOUT).status()).isEqualTo(FinalSaveStatus.CONFLICT);
        assertThat(finalStatus(p, 1)).isEqualTo("PENDING");
        assertThat(stateBytes(p)).containsExactly(facing(0.1).toByteArray());
        assertThat(owner(p).released()).isFalse();
    }

    @Test
    void 意图版本或seq被外部改坏_保留原行并冲突不能降级认重() {
        long p = finalSavePlayer(1923, "终存戌");
        registerFinal(p);
        schemaJdbc().update("UPDATE player_final_save SET save_seq = 2 WHERE player_id = ? AND owner_epoch = 1", p);
        assertThat(registerFinal(p).status()).isEqualTo(FinalSaveStatus.CONFLICT);
        assertThat(store.completeFinalSave(p, 1, TX_TIMEOUT).status()).isEqualTo(FinalSaveStatus.CONFLICT);
        schemaJdbc().update("UPDATE player_final_save SET save_seq = 1, protocol_version = 2 WHERE player_id = ? AND owner_epoch = 1", p);
        assertThat(registerFinal(p).status()).isEqualTo(FinalSaveStatus.CONFLICT);
        assertThat(store.completeFinalSave(p, 1, TX_TIMEOUT).status()).isEqualTo(FinalSaveStatus.CONFLICT);
        assertThat(finalStatus(p, 1)).isEqualTo("PENDING");
        assertThat(stateBytes(p)).containsExactly(facing(0.1).toByteArray());
        assertThat(owner(p).released()).isFalse();
    }

    @Test
    void 新E已提交新状态后旧APPLIED凭据仍可核对_重探重投不重新执行旧快照() {
        long p = finalSavePlayer(1924, "终存亥");
        FinalSaveReceipt original = registerFinal(p);
        store.completeFinalSave(p, 1, TX_TIMEOUT);
        assertThat(store.claimOwnership(p)).isEqualTo(new ClaimResult.Claimed(2));
        assertThat(store.loadForScene(p, 2, OTHER_SOURCE, TX_TIMEOUT)).isPresent();
        assertThat(store.saveStateHeld(save(p, 2, 5, 99), facing(5))).isTrue();
        List<Object> newer = everything(p);
        FinalSaveReceipt recognized = registerFinal(p);
        assertThat(recognized.status()).isEqualTo(FinalSaveStatus.APPLIED);
        assertThat(recognized.payloadDigest()).isEqualTo(original.payloadDigest());
        assertThat(store.completeFinalSave(p, 1, TX_TIMEOUT)).isEqualTo(recognized);
        assertThat(everything(p)).as("旧凭据只作认重，不再写回新一代状态").isEqualTo(newer);
        assertThat(savedEpoch(p)).isEqualTo(2);
    }

    @Test
    void M14共同schema门禁接受正式脚本且缺表明确拒启() throws Exception {
        try (var connection = context.getBean(DataSource.class).getConnection()) {
            PlayerSqlAuthorityAutoConfiguration.verifyFinalSaveSchema(connection);
            schemaJdbc().execute("DROP TABLE player_final_save");
            assertThatThrownBy(() -> PlayerSqlAuthorityAutoConfiguration.verifyFinalSaveSchema(connection))
                    .isInstanceOf(java.sql.SQLException.class);
        }
    }

    @Test
    void M14不能只认同名索引_游标完整列序与复合主键必须准确() throws Exception {
        recreateFinalTable(sql -> sql.replace("KEY idx_final_save_due (work_shard, status, next_attempt_at, player_id, owner_epoch)",
                "KEY idx_final_save_due (status, next_attempt_at, player_id, owner_epoch)"));
        try (var connection = context.getBean(DataSource.class).getConnection()) {
            assertThatThrownBy(() -> PlayerSqlAuthorityAutoConfiguration.verifyFinalSaveSchema(connection))
                    .isInstanceOf(IllegalStateException.class);
        }
        recreateFinalTable(sql -> sql.replace("PRIMARY KEY (player_id, owner_epoch)",
                "PRIMARY KEY (owner_epoch, player_id)"));
        try (var connection = context.getBean(DataSource.class).getConnection()) {
            assertThatThrownBy(() -> PlayerSqlAuthorityAutoConfiguration.verifyFinalSaveSchema(connection))
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void M14必须容纳OPEN空payload且摘要长度和来源宽度不能伪兼容() throws Exception {
        List<java.util.function.UnaryOperator<String>> incompatible = List.of(
                sql -> sql.replaceFirst("\\bdata\\s+MEDIUMBLOB\\s+NULL", "data MEDIUMBLOB NOT NULL"),
                sql -> sql.replace("BINARY(32) NULL", "BINARY(16) NULL"),
                sql -> sql.replace("source_instance    VARCHAR(64)", "source_instance    VARCHAR(8)"),
                sql -> sql.replace("appearance_id      VARCHAR(64)", "appearance_id      VARCHAR(8)"),
                sql -> sql.replace("afk_pass_expires_at BIGINT UNSIGNED NULL", "afk_pass_expires_at INT NULL"),
                sql -> sql.replace("next_attempt_at    BIGINT", "next_attempt_at    INT"),
                sql -> sql.replace("pos_x              DOUBLE", "pos_x              VARCHAR(64)"));
        for (var change : incompatible) {
            recreateFinalTable(change);
            try (var connection = context.getBean(DataSource.class).getConnection()) {
                assertThatThrownBy(() -> PlayerSqlAuthorityAutoConfiguration.verifyFinalSaveSchema(connection))
                        .isInstanceOf(IllegalStateException.class);
            }
        }
    }

    @Test
    void 最终收据清理永不删除PENDING以及当前E的OPEN或APPLIED_看过的再留一个周期() {
        long pending = finalSavePlayer(1930, "清理甲");
        registerFinal(pending);
        long applied = finalSavePlayer(1930 + 64, "清理乙");
        registerFinal(applied);
        store.completeFinalSave(applied, 1, TX_TIMEOUT);
        long open = finalSavePlayer(1930 + 128, "清理丙");
        CLOCK.addAndGet(RETENTION_MS);

        assertThat(store.cleanRetiredFinalSaves(WorkShard.shardOf(pending), CLOCK.get(), 32, TX_TIMEOUT)).isZero();
        assertThat(finalStatus(pending, 1)).isEqualTo("PENDING");
        assertThat(finalStatus(applied, 1)).isEqualTo("APPLIED");
        assertThat(finalStatus(open, 1)).isEqualTo("OPEN");
        assertThat(jdbc().queryForList("SELECT next_attempt_at FROM player_final_save WHERE status <> 'PENDING'", Long.class))
                .as("当前代的收据永远不删，不往后推就每轮都要重读").containsExactly(CLOCK.get() + RETENTION_MS, CLOCK.get() + RETENTION_MS);
        assertThat(store.loadState(pending)).isEqualTo(facing(0.1));
        assertThat(store.loadState(applied)).isEqualTo(facing(0.9));
    }

    @Test
    void 旧OPEN和APPLIED只在新E成立后按批清理_清理后旧E重放被围栏拒绝() {
        long oldOpen = finalSavePlayer(1933, "清理丁");
        CLOCK.addAndGet(PlayerStore.OWNER_LEASE.toMillis() + 1);
        assertThat(store.claimOwnership(oldOpen)).isEqualTo(new ClaimResult.Claimed(2));
        assertThat(store.loadForScene(oldOpen, 2, OTHER_SOURCE, TX_TIMEOUT)).isPresent();
        long oldApplied = finalSavePlayer(1933 + 64, "清理戊");
        registerFinal(oldApplied);
        store.completeFinalSave(oldApplied, 1, TX_TIMEOUT);
        assertThat(store.claimOwnership(oldApplied)).isEqualTo(new ClaimResult.Claimed(2));
        assertThat(store.loadForScene(oldApplied, 2, OTHER_SOURCE, TX_TIMEOUT)).isPresent();
        long now = CLOCK.get() + RETENTION_MS;

        int removed = 0;
        for (int round = 0; round < 4; round++) {
            removed += store.cleanRetiredFinalSaves(WorkShard.shardOf(oldOpen), now, 1, TX_TIMEOUT);
        }
        assertThat(removed).as("新旧两代共四行，一轮看一行：看过的不是删掉就是往后推，四轮看完").isEqualTo(2);
        assertThat(jdbc().queryForObject("SELECT COUNT(*) FROM player_final_save WHERE owner_epoch = 1", Long.class)).isZero();
        assertThat(finalStatus(oldOpen, 2)).isEqualTo("OPEN");
        assertThat(finalStatus(oldApplied, 2)).isEqualTo("OPEN");
        assertThat(registerFinal(oldOpen).status()).isEqualTo(FinalSaveStatus.FENCED);
        assertThat(registerFinal(oldApplied).status()).isEqualTo(FinalSaveStatus.FENCED);
        assertThat(owner(oldOpen).ownerEpoch()).isEqualTo(2);
        assertThat(owner(oldApplied).ownerEpoch()).isEqualTo(2);
        assertThat(jdbc().queryForObject("SELECT COUNT(*) FROM player_final_save WHERE status = 'PENDING'", Long.class)).isZero();
    }

    @Test
    void 已应用收据从应用那一刻起留满保留期才清理_差一毫秒也不清() {
        long p = finalSavePlayer(1935, "清理己");
        registerFinal(p);
        CLOCK.addAndGet(100);
        store.completeFinalSave(p, 1, TX_TIMEOUT);
        assertThat(store.claimOwnership(p)).isEqualTo(new ClaimResult.Claimed(2));
        long due = CLOCK.get() + RETENTION_MS;
        assertThat(store.cleanRetiredFinalSaves(WorkShard.shardOf(p), due - 1, 32, TX_TIMEOUT)).isZero();
        assertThat(finalStatus(p, 1)).isEqualTo("APPLIED");
        assertThat(store.cleanRetiredFinalSaves(WorkShard.shardOf(p), due, 32, TX_TIMEOUT)).isEqualTo(1);
        assertThat(store.probeFinalSave(p, 1, TX_TIMEOUT).status()).isEqualTo(FinalSaveStatus.NOT_FOUND);
        assertThat(store.loadState(p)).isEqualTo(facing(0.9));
    }

    /** 故意损坏从正式入口读出的单表DDL，避免另写一套能与生产漂移的测试schema。 */
    private void recreateFinalTable(java.util.function.UnaryOperator<String> incompatible) throws java.io.IOException {
        String schema;
        try (var input = new ClassPathResource("db/game-player-schema.sql").getInputStream()) {
            schema = new String(input.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
        int from = schema.indexOf("CREATE TABLE IF NOT EXISTS player_final_save");
        assertThat(from).isGreaterThanOrEqualTo(0);
        String finalTable = schema.substring(from);
        String changed = incompatible.apply(finalTable);
        assertThat(changed).as("每个负向案例必须真的改变正式DDL").isNotEqualTo(finalTable);
        schemaJdbc().execute("DROP TABLE player_final_save");
        new ResourceDatabasePopulator(new org.springframework.core.io.ByteArrayResource(
                changed.getBytes(java.nio.charset.StandardCharsets.UTF_8))).execute(schemaSource());
    }


    @Test
    void 口令记录_新账号没有口令_写入后读回规范账号与哈希_不存在的账号为空() {
        assertThat(store.findAccountPassword(ACCOUNT)).contains(new AccountPassword(ACCOUNT, null));
        schemaJdbc()
                .update("UPDATE account SET password_hash = ? WHERE account = ?", "$argon2id$v=19$x", ACCOUNT);
        assertThat(store.findAccountPassword(ACCOUNT)).contains(new AccountPassword(ACCOUNT, "$argon2id$v=19$x"));
        assertThat(store.findAccountPassword("robot_9999")).isEmpty();
        assertThat(store.findAccountPassword("ROBOT_0001")).as("utf8mb4_bin：大小写敏感").isEmpty();
    }
    @Test
    void 新角色可直接夺权_持有期间再夺回Held_最终写回释放后才能再夺且读到写回的状态() {
        long p = newPlayer(1001, "甲");

        assertThat(store.claimOwnership(p)).isEqualTo(new ClaimResult.Claimed(1));
        assertThat(store.claimOwnership(p)).as("上一个写者没释放、租约没过期").isEqualTo(new ClaimResult.Held(1));

        assertThat(store.saveStateAndRelease(save(p, 1, 2, 42.5), PlayerState.getDefaultInstance())).isTrue();
        assertThat(store.claimOwnership(p)).isEqualTo(new ClaimResult.Claimed(2));
        PlayerRow loaded = store.findPlayer(p).orElseThrow();
        assertThat(loaded.getOwnerEpoch()).isEqualTo(2);
        assertThat(loaded.getSceneConfigId()).as("新写者加载到的是上一个写者的最终写回").isEqualTo(2);
        assertThat(loaded.getPosX()).isEqualTo(42.5);

        assertThat(store.saveStateAndRelease(save(p, 1, 9, 0), PlayerState.getDefaultInstance())).as("旧 epoch 的写回被围栏拒绝").isFalse();
        assertThat(store.findPlayer(p).orElseThrow().getSceneConfigId()).isEqualTo(2);
    }

    private static PlayerState facing(double x) {
        return PlayerState.newBuilder().setFacing(Facing.newBuilder().setX(x).setY(1).setZ(2)).build();
    }

    @Test
    void 等级列存了超出int的无符号值_照样读出来不让整行加载失败() {
        // Connector/J 读 INT UNSIGNED 进 int 时超出 int 会抛 NumberOutOfRange（H2 不复现，只在真 MySQL 上跑）
        org.junit.jupiter.api.Assumptions.assumeTrue(MYSQL_URL != null, "需要 -Dgame.it.mysql");
        long p = newPlayer(1201, "戊");
        schemaJdbc().update("UPDATE player SET level = 4294967295 WHERE player_id = ?", p);

        assertThat(store.findPlayer(p).orElseThrow().getLevel()).isEqualTo(4294967295L);
    }

    @Test
    void 建角提交即有非null空protobuf初始存档() {
        long p = newPlayer(88001, "初始存档");
        assertThat(jdbc().queryForObject("SELECT COUNT(*) FROM player_state WHERE player_id=?", Long.class, p)).isEqualTo(1L);
        assertThat(jdbc().queryForObject("SELECT data FROM player_state WHERE player_id=?", byte[].class, p)).isEmpty();
        assertThat(jdbc().queryForObject("SELECT saved_epoch FROM player_state WHERE player_id=?", Long.class, p)).isZero();
        assertThat(store.loadState(p)).isEqualTo(PlayerState.getDefaultInstance());
    }

    @Test
    void 历史存档单行丢失_加载拒绝且不补写() {
        long p = newPlayer(88002, "历史存档");
        assertThat(store.claimOwnership(p)).isEqualTo(new ClaimResult.Claimed(1));
        assertThat(store.saveStateHeld(save(p, 1, 2, 7), facing(0.5))).isTrue();
        schemaJdbc().update("DELETE FROM player_state WHERE player_id=?", p);
        var directory = jdbc().queryForMap("SELECT * FROM player WHERE player_id=?", p);
        assertThatThrownBy(() -> store.loadState(p)).isInstanceOf(IllegalStateException.class);
        assertThat(jdbc().queryForObject("SELECT COUNT(*) FROM player_state WHERE player_id=?", Long.class, p)).isZero();
        assertThat(jdbc().queryForMap("SELECT * FROM player WHERE player_id=?", p)).isEqualTo(directory);
    }

    @Test
    void 初始存档冲突_目录插入同事务回滚且孤儿原件不变() {
        long p = 88003;
        byte[] original = facing(0.75).toByteArray();
        schemaJdbc().update("INSERT INTO player_state(player_id,data,saved_epoch,updated_at) VALUES(?,?,7,123)", p, original);
        PlayerRow row = new PlayerRow();row.setPlayerId(p);row.setAccount(ACCOUNT);row.setZoneId(1);
        assertThatThrownBy(() -> store.createPlayerWithinCap(row, 5, List.of("孤儿冲突"))).isInstanceOf(RuntimeException.class);
        assertThat(store.findPlayer(p)).isEmpty();
        assertThat(jdbc().queryForObject("SELECT data FROM player_state WHERE player_id=?", byte[].class, p)).isEqualTo(original);
        assertThat(jdbc().queryForObject("SELECT saved_epoch FROM player_state WHERE player_id=?", Long.class, p)).isEqualTo(7L);
        assertThat(jdbc().queryForObject("SELECT updated_at FROM player_state WHERE player_id=?", Long.class, p)).isEqualTo(123L);
    }

    @Test
    void 按区数角色_传几个区就一起数_行删了就不计() {
        newPlayer(1091, "一区角色");
        for (int zone : new int[]{7, 9}) {
            PlayerRow row = freshRow(1092 + zone);
            row.setZoneId(zone);
            assertThat(store.createPlayerWithinCap(row, 5, List.of("区" + zone + "角色")).status()).isEqualTo(PlayerStore.CreateStatus.CREATED);
        }
        assertThat(store.countByZones(List.of(7))).isEqualTo(1);
        assertThat(store.countByZones(List.of(1, 7, 11))).isEqualTo(2);
        assertThat(store.countByZones(List.of(11))).isZero();
        jdbc().update("DELETE FROM player WHERE player_id=1091");
        assertThat(store.countByZones(List.of(1, 7, 11))).isEqualTo(1);
    }

    @Test
    void 从未写过玩法数据时读到默认实例() {
        long p = newPlayer(1101, "丁");
        assertThat(store.loadState(p)).isEqualTo(PlayerState.getDefaultInstance());
    }

    @Test
    void 在线存盘不释放_最终写回后玩法数据与player行一起落库() {
        long p = newPlayer(1102, "戊");
        assertThat(store.claimOwnership(p)).isEqualTo(new ClaimResult.Claimed(1));

        assertThat(store.saveStateHeld(save(p, 1, 2, 10), facing(0.5))).isTrue();
        assertThat(store.loadState(p)).isEqualTo(facing(0.5));
        assertThat(store.findPlayer(p).orElseThrow().getPosX()).isEqualTo(10);
        assertThat(store.claimOwnership(p)).as("在线存盘不释放归属").isEqualTo(new ClaimResult.Held(1));

        assertThat(store.saveStateAndRelease(save(p, 1, 2, 20), facing(0.75))).isTrue();
        assertThat(store.loadState(p)).isEqualTo(facing(0.75));
        assertThat(store.findPlayer(p).orElseThrow().getPosX()).isEqualTo(20);
    }

    @Test
    void 迟到的在线存盘盖不过已提交的最终写回() {
        long p = newPlayer(1103, "己");
        store.claimOwnership(p);
        assertThat(store.saveStateAndRelease(save(p, 1, 2, 20), facing(0.75))).isTrue();

        assertThat(store.saveStateHeld(save(p, 1, 2, 99), facing(9))).as("同 epoch，但已释放").isFalse();
        assertThat(store.loadState(p)).isEqualTo(facing(0.75));
        assertThat(store.findPlayer(p).orElseThrow().getPosX()).isEqualTo(20);
    }

    @Test
    void 旧epoch的在线存盘被围栏拒绝_玩法数据不变() {
        long p = newPlayer(1104, "庚");
        store.claimOwnership(p);
        store.saveStateAndRelease(save(p, 1, 2, 20), facing(0.75));
        assertThat(store.claimOwnership(p)).isEqualTo(new ClaimResult.Claimed(2));

        assertThat(store.saveStateHeld(save(p, 1, 2, 99), facing(9))).isFalse();
        assertThat(store.saveStateAndRelease(save(p, 1, 2, 99), facing(9))).isFalse();
        assertThat(store.loadState(p)).isEqualTo(facing(0.75));

        assertThat(store.saveStateHeld(save(p, 2, 2, 30), facing(1))).isTrue();
        assertThat(store.loadState(p)).isEqualTo(facing(1));
    }

    @Test
    void 夺权不存在的玩家回NotFound() {
        assertThat(store.claimOwnership(424242)).isEqualTo(new ClaimResult.NotFound());
    }

    @Test
    void 租约过期可强制夺权_旧epoch释放不了新归属() {
        long p = newPlayer(1001, "甲");
        assertThat(store.claimOwnership(p)).isEqualTo(new ClaimResult.Claimed(1));

        CLOCK.addAndGet(PlayerStore.OWNER_LEASE.toMillis());
        assertThat(store.claimOwnership(p)).as("恰好到期还不算过期").isEqualTo(new ClaimResult.Held(1));
        CLOCK.incrementAndGet();
        assertThat(store.claimOwnership(p)).isEqualTo(new ClaimResult.Claimed(2));

        assertThat(store.releaseOwnership(p, 1)).isFalse();
        assertThat(store.claimOwnership(p)).isEqualTo(new ClaimResult.Held(2));
        assertThat(store.releaseOwnership(p, 2)).isTrue();
        assertThat(store.releaseOwnership(p, 2)).as("已释放的不重复释放").isFalse();
        assertThat(store.claimOwnership(p)).isEqualTo(new ClaimResult.Claimed(3));
    }

    @Test
    void 续约推迟到期_续不上的归属报出来() {
        long a = newPlayer(1001, "甲");
        long b = newPlayer(1002, "乙");
        assertThat(store.claimOwnership(a)).isEqualTo(new ClaimResult.Claimed(1));
        assertThat(store.claimOwnership(b)).isEqualTo(new ClaimResult.Claimed(1));

        CLOCK.addAndGet(20_000);
        assertThat(store.renewOwnerLeases(List.of(new OwnerLease(a, 1), new OwnerLease(b, 1)))).isEmpty();
        CLOCK.addAndGet(20_000);
        assertThat(store.claimOwnership(a)).as("续约后到期推迟到续约时刻 + 租约").isEqualTo(new ClaimResult.Held(1));

        assertThat(store.releaseOwnership(b, 1)).isTrue();
        assertThat(store.renewOwnerLeases(List.of(new OwnerLease(a, 1), new OwnerLease(b, 1))))
                .as("已释放的续不上").containsExactly(new OwnerLease(b, 1));
        assertThat(store.renewOwnerLeases(List.of(new OwnerLease(a, 7))))
                .as("epoch 不是当前值的续不上").containsExactly(new OwnerLease(a, 7));
        assertThat(store.claimOwnership(a)).as("续不上的那次没有动到真正持有者的租约").isEqualTo(new ClaimResult.Held(1));
    }

    @Test
    void 续约有一批超时_不算失去归属_别的批照常续() {
        List<OwnerLease> leases = new ArrayList<>();
        for (int i = 0; i <= PlayerStore.RENEW_BATCH; i++) {
            assertThat(store.createPlayerWithinCap(freshRow(4301 + i), 100, List.of("续约" + i)).status())
                    .isEqualTo(PlayerStore.CreateStatus.CREATED);
            store.claimOwnership(4301 + i);
            leases.add(new OwnerLease(4301 + i, 1));
        }
        OwnerState before = owner(4301);
        CLOCK.addAndGet(10_000);
        AtomicLong nanos = new AtomicLong();
        AtomicLong batches = new AtomicLong();
        PlayerStore slow = timedStore(observed(method -> {
            if (method.equals("renewOwnerLeases") && batches.incrementAndGet() == 1) {
                nanos.addAndGet(Duration.ofSeconds(3).toNanos());
            }
        }), nanos);

        assertThat(slow.renewOwnerLeases(leases)).as("库慢时没读到归属换了人，不能把人当成失去归属踢下线").isEmpty();
        assertThat(owner(4301)).as("超时的那一批整笔回滚").isEqualTo(before);
        assertThat(owner(4301 + PlayerStore.RENEW_BATCH)).as("后面那一批照常续")
                .isEqualTo(new OwnerState(1, false, CLOCK.get() + PlayerStore.OWNER_LEASE.toMillis()));
    }

    // ================================================================ 交出（跨节点换图，归属协议第 6 步）

    /** 夺权后的租约到期时刻（CLOCK 起点 + 30 s）。 */
    private static final long CLAIMED_LEASE = 1_000_000L + PlayerStore.OWNER_LEASE.toMillis();
    private static final long MARGIN_MS = 15_000;
    private static final Duration TX_TIMEOUT = Duration.ofSeconds(5);

    /** 按「现在」取一次交出尝试：新租约 now + 30 s，剩余租约下限 now + 15 s。 */
    private HandOffResult handOff(long playerId, long epoch, int sceneConfigId, double x, PlayerState state) {
        long now = CLOCK.get();
        return store.handOffOwnership(save(playerId, epoch, sceneConfigId, x), state,
                now + PlayerStore.OWNER_LEASE.toMillis(), now + MARGIN_MS, TX_TIMEOUT);
    }

    private DataSource schemaSource() {
        var fixture=context.getBean(Config.class).fixture;
        return fixture==null?context.getBean(Config.class).memory:fixture.schemaDataSource();
    }
    private JdbcTemplate schemaJdbc() {return new JdbcTemplate(schemaSource());}
    private JdbcTemplate jdbc() {
        return new JdbcTemplate(context.getBean(DataSource.class));
    }

    private OwnerState owner(long playerId) {
        return jdbc().queryForObject("SELECT owner_epoch, owner_released, owner_lease_until FROM player WHERE player_id = ?",
                (rs, i) -> new OwnerState(rs.getLong(1), rs.getInt(2) != 0, rs.getLong(3)), playerId);
    }

    private long savedEpoch(long playerId) {
        return jdbc().queryForObject("SELECT saved_epoch FROM player_state WHERE player_id = ?", Long.class, playerId);
    }

    /** player 行全部列 + player_state（玩法数据与写入 epoch）：用于断言「什么也没改」。 */
    private List<Object> everything(long playerId) {
        List<java.util.Map<String, Object>> state = jdbc().queryForList(
                "SELECT saved_epoch, updated_at FROM player_state WHERE player_id = ?", playerId);
        return List.of(jdbc().queryForMap("SELECT * FROM player WHERE player_id = ?", playerId), state, store.loadState(playerId));
    }

    @Test
    void 交出成功_epoch加一未释放_租约是传入值_快照与玩法数据落库_saved_epoch是交出方() {
        long p = newPlayer(1301, "交出甲");
        assertThat(store.claimOwnership(p)).isEqualTo(new ClaimResult.Claimed(1));
        assertThat(store.saveStateHeld(save(p, 1, 2, 10), facing(0.5))).isTrue();
        CLOCK.addAndGet(5_000);

        assertThat(handOff(p, 1, 5, 77.5, facing(3))).isEqualTo(new HandOffResult.HandedOff(2));

        assertThat(owner(p)).isEqualTo(new OwnerState(2, false, CLOCK.get() + PlayerStore.OWNER_LEASE.toMillis()));
        PlayerRow row = store.findPlayer(p).orElseThrow();
        assertThat(row.getSceneConfigId()).isEqualTo(5);
        assertThat(row.getPosX()).isEqualTo(77.5);
        assertThat(row.getLevel()).isEqualTo(3);
        assertThat(row.getUpdatedAt()).isEqualTo(CLOCK.get());
        assertThat(store.loadState(p)).isEqualTo(facing(3));
        assertThat(savedEpoch(p)).as("玩法数据由交出方 E 写入").isEqualTo(1);
    }

    @Test
    void 交出没提交的四种情况各回对应结局且什么也不改() {
        long stale = newPlayer(1311, "交出乙");
        store.claimOwnership(stale);
        List<Object> before = everything(stale);
        assertThat(handOff(stale, 7, 5, 1, facing(9))).as("epoch 不是 E")
                .isEqualTo(new HandOffResult.Fenced(new OwnerState(1, false, CLAIMED_LEASE)));
        assertThat(everything(stale)).isEqualTo(before);

        long released = newPlayer(1312, "交出丙");
        store.claimOwnership(released);
        assertThat(store.saveStateAndRelease(save(released, 1, 2, 20), facing(0.75))).isTrue();
        before = everything(released);
        assertThat(handOff(released, 1, 5, 1, facing(9))).as("已释放")
                .isEqualTo(new HandOffResult.Fenced(new OwnerState(1, true, CLAIMED_LEASE)));
        assertThat(everything(released)).isEqualTo(before);

        long shortLease = newPlayer(1313, "交出丁");
        store.claimOwnership(shortLease);
        before = everything(shortLease);
        CLOCK.addAndGet(PlayerStore.OWNER_LEASE.toMillis() - MARGIN_MS + 1);
        assertThat(handOff(shortLease, 1, 5, 1, facing(9))).as("剩余租约比安全边际少 1 ms")
                .isEqualTo(new HandOffResult.LeaseTooShort(new OwnerState(1, false, CLAIMED_LEASE)));
        assertThat(everything(shortLease)).isEqualTo(before);
        CLOCK.decrementAndGet();
        assertThat(handOff(shortLease, 1, 5, 1, facing(9))).as("剩余租约恰好等于安全边际可以交出")
                .isEqualTo(new HandOffResult.HandedOff(2));

        assertThat(handOff(424242, 1, 5, 1, facing(9))).as("玩家不存在").isEqualTo(new HandOffResult.Fenced(null));
    }

    @Test
    void 交出之后旧epoch的写全被拒_夺权回Held直到新租约过期才夺到下一代() {
        long p = newPlayer(1321, "交出戊");
        store.claimOwnership(p);
        assertThat(handOff(p, 1, 5, 77.5, facing(3))).isEqualTo(new HandOffResult.HandedOff(2));
        List<Object> handedOff = everything(p);

        assertThat(store.saveStateHeld(save(p, 1, 9, 99), facing(9))).isFalse();
        assertThat(store.saveStateAndRelease(save(p, 1, 9, 99), facing(9))).isFalse();
        assertThat(store.renewOwnerLeases(List.of(new OwnerLease(p, 1)))).containsExactly(new OwnerLease(p, 1));
        assertThat(store.releaseOwnership(p, 1)).isFalse();
        assertThat(handOff(p, 1, 9, 99, facing(9))).isInstanceOf(HandOffResult.Fenced.class);
        assertThat(everything(p)).as("旧 epoch 的迟到写碰不到交出后的行").isEqualTo(handedOff);

        assertThat(store.claimOwnership(p)).as("E+1 未释放、租约未过期").isEqualTo(new ClaimResult.Held(2));
        CLOCK.addAndGet(PlayerStore.OWNER_LEASE.toMillis() + 1);
        assertThat(store.claimOwnership(p)).as("E+1 无人续约，租约过期后夺到下一代").isEqualTo(new ClaimResult.Claimed(3));
        PlayerRow loaded = store.findPlayer(p).orElseThrow();
        assertThat(loaded.getSceneConfigId()).as("夺到的是冻结快照").isEqualTo(5);
        assertThat(store.loadState(p)).isEqualTo(facing(3));
    }

    @Test
    void 交出之后新epoch可以释放_释放后立即可夺权_也能被新epoch写回() {
        long p = newPlayer(1322, "交出己");
        store.claimOwnership(p);
        assertThat(handOff(p, 1, 5, 77.5, facing(3))).isEqualTo(new HandOffResult.HandedOff(2));

        assertThat(store.saveStateHeld(save(p, 2, 6, 1), facing(4))).as("目标节点以 E+1 在线存盘").isTrue();
        assertThat(store.renewOwnerLeases(List.of(new OwnerLease(p, 2)))).isEmpty();
        assertThat(store.releaseOwnership(p, 2)).isTrue();
        assertThat(store.claimOwnership(p)).isEqualTo(new ClaimResult.Claimed(3));
    }

    // ---------------------------------------------------------------- 交出并释放（跨 zone 传送，批次 5.4，zone-travel-spec §5.2、§11.2）
    // 本节钉存储原语在库里的行为：提交即 (E+1, 已释放, L_i)、立即夺到 E+2、旧 epoch 的写全被拒、没提交的不改任何列、
    // 重试 / 探测读到的那一行（改判与探测的分类在 game-scene 的 StoragePlayerRepository，按这里读到的行查表）、并发下结论确定。

    /** 按「现在」取一次给定模式的交出尝试：新租约 now + 30 s，剩余租约下限 now + 15 s。 */
    private HandOffResult handOff(long playerId, long epoch, int sceneConfigId, double x, PlayerState state, HandOffMode mode) {
        long now = CLOCK.get();
        return store.handOffOwnership(save(playerId, epoch, sceneConfigId, x), state,
                now + PlayerStore.OWNER_LEASE.toMillis(), now + MARGIN_MS, TX_TIMEOUT, mode);
    }

    @Test
    void 交出并释放_提交后是E加1且已释放_租约是传入值_不等租约立即夺到E加2且读到冻结快照() {
        long p = newPlayer(1381, "释放甲");
        assertThat(store.claimOwnership(p)).isEqualTo(new ClaimResult.Claimed(1));
        assertThat(store.saveStateHeld(save(p, 1, 2, 10), facing(0.5))).isTrue();
        CLOCK.addAndGet(5_000);
        long lease = CLOCK.get() + PlayerStore.OWNER_LEASE.toMillis();

        HandOffResult result = store.handOffOwnership(save(p, 1, 5, 77.5), facing(3), lease, CLOCK.get() + MARGIN_MS,
                TX_TIMEOUT, HandOffMode.RELEASE);

        assertThat(result).isEqualTo(new HandOffResult.HandedOff(2));
        assertThat(owner(p)).as("(E+1, 已释放, 这次尝试的租约值)").isEqualTo(new OwnerState(2, true, lease));
        PlayerRow row = store.findPlayer(p).orElseThrow();
        assertThat(row.getSceneConfigId()).isEqualTo(5);
        assertThat(row.getPosX()).isEqualTo(77.5);
        assertThat(row.getLevel()).isEqualTo(3);
        assertThat(row.getUpdatedAt()).isEqualTo(CLOCK.get());
        assertThat(row.getZoneId()).as("交出不动归属区").isEqualTo(1);
        assertThat(store.loadState(p)).isEqualTo(facing(3));
        assertThat(savedEpoch(p)).as("玩法数据由交出方 E 写入").isEqualTo(1);

        // 时钟没有再走：E+1 的租约还有整整 30 s，这次夺权成功只能是因为已释放
        assertThat(store.claimOwnership(p)).as("第二条腿：目标 zone 的登录立即夺到 E+2").isEqualTo(new ClaimResult.Claimed(3));
        PlayerRow loaded = store.findPlayer(p).orElseThrow();
        assertThat(loaded.getOwnerEpoch()).isEqualTo(3);
        assertThat(loaded.getSceneConfigId()).as("夺到的是冻结快照").isEqualTo(5);
        assertThat(loaded.getPosX()).isEqualTo(77.5);
        assertThat(store.loadState(p)).isEqualTo(facing(3));
        assertThat(owner(p).released()).as("E+2 由新的持有者持有").isFalse();
    }

    @Test
    void 六参数形式传HOLD等于五参数形式_E加1未释放_同一时刻夺权回Held_模式为null在动库之前就拒() {
        long p = newPlayer(1382, "释放乙");
        store.claimOwnership(p);
        List<Object> before = everything(p);
        long lease = CLOCK.get() + PlayerStore.OWNER_LEASE.toMillis();

        assertThatThrownBy(() -> store.handOffOwnership(save(p, 1, 5, 77.5), facing(3), lease, CLOCK.get() + MARGIN_MS,
                TX_TIMEOUT, null)).isInstanceOf(NullPointerException.class);
        assertThat(everything(p)).isEqualTo(before);

        assertThat(store.handOffOwnership(save(p, 1, 5, 77.5), facing(3), lease, CLOCK.get() + MARGIN_MS, TX_TIMEOUT,
                HandOffMode.HOLD)).isEqualTo(new HandOffResult.HandedOff(2));
        assertThat(owner(p)).isEqualTo(new OwnerState(2, false, lease));
        assertThat(store.claimOwnership(p)).as("与交出并释放的唯一区别：E+1 有人持有，要等它释放或租约过期")
                .isEqualTo(new ClaimResult.Held(2));
    }

    @Test
    void 交出并释放之后旧epoch的写全被拒_对E加1的释放与续约都是空操作_什么也不改_随后立即夺到E加2() {
        long p = newPlayer(1383, "释放丙");
        store.claimOwnership(p);
        long lease = CLOCK.get() + PlayerStore.OWNER_LEASE.toMillis();
        assertThat(handOff(p, 1, 5, 77.5, facing(3), HandOffMode.RELEASE)).isEqualTo(new HandOffResult.HandedOff(2));
        List<Object> handedOff = everything(p);

        assertThat(store.saveStateAndRelease(save(p, 1, 9, 99), facing(9))).as("停服 / 离场的最终写回(E)").isFalse();
        assertThat(store.saveStateHeld(save(p, 1, 9, 99), facing(9))).as("迟到的在线存盘(E)").isFalse();
        assertThat(store.renewOwnerLeases(List.of(new OwnerLease(p, 1)))).as("续约(E)").containsExactly(new OwnerLease(p, 1));
        assertThat(store.releaseOwnership(p, 1)).as("释放(E)").isFalse();
        assertThat(handOff(p, 1, 9, 99, facing(9), HandOffMode.RELEASE)).as("再交出(E)").isInstanceOf(HandOffResult.Fenced.class);
        assertThat(handOff(p, 1, 9, 99, facing(9), HandOffMode.HOLD)).isInstanceOf(HandOffResult.Fenced.class);
        assertThat(store.releaseOwnership(p, 2)).as("E+1 提交时已释放：对它的释放是空操作").isFalse();
        assertThat(store.renewOwnerLeases(List.of(new OwnerLease(p, 2)))).as("E+1 没有持有者，续不上")
                .containsExactly(new OwnerLease(p, 2));
        assertThat(everything(p)).as("迟到的写碰不到交出并释放之后的行").isEqualTo(handedOff);
        assertThat(owner(p)).isEqualTo(new OwnerState(2, true, lease));

        assertThat(store.claimOwnership(p)).as("不等租约：已释放即可夺权").isEqualTo(new ClaimResult.Claimed(3));
        assertThat(store.findPlayer(p).orElseThrow().getSceneConfigId()).as("夺到的是冻结快照").isEqualTo(5);
        assertThat(store.loadState(p)).isEqualTo(facing(3));
    }

    /** 归属区（zone-travel-spec §3.2、§3.4）：建角写调用方给的 zone（login 传会话 zone）；去程交出并释放、目标 zone 夺权都不动它。 */
    @Test
    void 建角写入传入的zone_交出并释放与目标zone的夺权都不动归属区() {
        PlayerRow row = new PlayerRow();
        row.setPlayerId(1385);
        row.setAccount(ACCOUNT);
        row.setZoneId(2);
        row.setClassId(1);
        row.setGender(1);
        assertThat(store.createPlayerWithinCap(row, 5, List.of("归属乙")).status()).isEqualTo(PlayerStore.CreateStatus.CREATED);
        assertThat(store.findPlayer(1385).orElseThrow().getZoneId()).isEqualTo(2);

        store.claimOwnership(1385);
        assertThat(handOff(1385, 1, 5, 77.5, facing(3), HandOffMode.RELEASE)).isEqualTo(new HandOffResult.HandedOff(2));
        assertThat(store.claimOwnership(1385)).isEqualTo(new ClaimResult.Claimed(3));
        assertThat(store.findPlayer(1385).orElseThrow().getZoneId()).as("传送不改归属区").isEqualTo(2);
    }

    /** 没提交的三种情况（epoch 不是 E、已释放、剩余租约不足）两种模式各试一遍：结果相同、库里什么也不改。 */
    @Test
    void 交出没提交的三种情况_两种模式都回对应结局且什么也不改() {
        long stale = newPlayer(1391, "未提交甲");
        store.claimOwnership(stale);
        long released = newPlayer(1392, "未提交乙");
        store.claimOwnership(released);
        assertThat(store.saveStateAndRelease(save(released, 1, 2, 20), facing(0.75))).isTrue();
        long shortLease = newPlayer(1393, "未提交丙");
        store.claimOwnership(shortLease);
        List<Object> staleBefore = everything(stale);
        List<Object> releasedBefore = everything(released);
        List<Object> shortBefore = everything(shortLease);

        for (HandOffMode mode : HandOffMode.values()) {
            CLOCK.set(1_000_000L);
            assertThat(handOff(stale, 7, 5, 1, facing(9), mode)).as("%s：epoch 不是 E", mode)
                    .isEqualTo(new HandOffResult.Fenced(new OwnerState(1, false, CLAIMED_LEASE)));
            assertThat(handOff(released, 1, 5, 1, facing(9), mode)).as("%s：已释放", mode)
                    .isEqualTo(new HandOffResult.Fenced(new OwnerState(1, true, CLAIMED_LEASE)));
            CLOCK.addAndGet(PlayerStore.OWNER_LEASE.toMillis() - MARGIN_MS + 1);
            assertThat(handOff(shortLease, 1, 5, 1, facing(9), mode)).as("%s：剩余租约比安全边际少 1 ms", mode)
                    .isEqualTo(new HandOffResult.LeaseTooShort(new OwnerState(1, false, CLAIMED_LEASE)));
            assertThat(handOff(424242, 1, 5, 1, facing(9), mode)).as("%s：玩家不存在", mode)
                    .isEqualTo(new HandOffResult.Fenced(null));

            assertThat(everything(stale)).isEqualTo(staleBefore);
            assertThat(everything(released)).isEqualTo(releasedBefore);
            assertThat(everything(shortLease)).isEqualTo(shortBefore);
        }
    }

    /**
     * 重试改判要读到的行（分类在 game-scene 的 StoragePlayerRepository）：已提交的交出并释放再执行一次，回 Fenced 且带着
     * (E+1, <b>已释放</b>, 上一次写下的租约值)——不是 HOLD 的「未释放」；随后被别的登录接管，再重试读到 (E+2, 未释放, 新持有者的租约)。
     */
    @Test
    void 交出并释放已提交后再执行一次_读到E加1已释放与上一次的租约值_被接管后读到E加2() {
        long p = newPlayer(1384, "释放丁");
        store.claimOwnership(p);
        long firstLease = CLOCK.get() + PlayerStore.OWNER_LEASE.toMillis();
        assertThat(handOff(p, 1, 5, 77.5, facing(3), HandOffMode.RELEASE)).isEqualTo(new HandOffResult.HandedOff(2));

        CLOCK.addAndGet(400);
        assertThat(handOff(p, 1, 5, 77.5, facing(3), HandOffMode.RELEASE)).as("应答丢失后的重试")
                .isEqualTo(new HandOffResult.Fenced(new OwnerState(2, true, firstLease)));
        assertThat(owner(p).leaseUntil()).as("重试没有改动租约").isEqualTo(firstLease);

        assertThat(store.claimOwnership(p)).isEqualTo(new ClaimResult.Claimed(3));
        long claimedLease = CLOCK.get() + PlayerStore.OWNER_LEASE.toMillis();
        CLOCK.addAndGet(400);
        assertThat(handOff(p, 1, 5, 77.5, facing(3), HandOffMode.RELEASE)).as("被第二条腿接管之后的重试")
                .isEqualTo(new HandOffResult.Fenced(new OwnerState(3, false, claimedLease)));
        assertThat(store.probeOwnership(p, TX_TIMEOUT)).as("探测读到同一行").contains(new OwnerState(3, false, claimedLease));
    }

    @Test
    void 交出并释放与最终写回同时发起_恰好一个成功_库里是同一份快照() throws Exception {
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < 5; i++) {
                long p = newPlayer(1440 + i, "释放并发" + i);
                store.claimOwnership(p);
                java.util.concurrent.CyclicBarrier start = new java.util.concurrent.CyclicBarrier(2);
                java.util.concurrent.Future<HandOffResult> handOff = pool.submit(() -> {
                    start.await();
                    return handOff(p, 1, 7, 33.5, facing(4), HandOffMode.RELEASE);
                });
                java.util.concurrent.Future<Boolean> finalSave = pool.submit(() -> {
                    start.await();
                    return store.saveStateAndRelease(save(p, 1, 7, 33.5), facing(4));
                });
                HandOffResult handOffResult = handOff.get(15, TimeUnit.SECONDS);
                boolean saved = finalSave.get(15, TimeUnit.SECONDS);

                boolean handedOff = handOffResult instanceof HandOffResult.HandedOff;
                assertThat(handedOff ^ saved).as("第 %d 轮恰好一个成功：交出=%s 写回=%s", i, handOffResult, saved).isTrue();
                assertThat(owner(p)).as("两种结局都没有持有者").isEqualTo(handedOff
                        ? new OwnerState(2, true, CLOCK.get() + PlayerStore.OWNER_LEASE.toMillis())
                        : new OwnerState(1, true, CLAIMED_LEASE));
                if (!handedOff) {
                    assertThat(handOffResult).isEqualTo(new HandOffResult.Fenced(new OwnerState(1, true, CLAIMED_LEASE)));
                }
                PlayerRow row = store.findPlayer(p).orElseThrow();
                assertThat(row.getSceneConfigId()).isEqualTo(7);
                assertThat(row.getPosX()).isEqualTo(33.5);
                assertThat(store.loadState(p)).isEqualTo(facing(4));
                assertThat(savedEpoch(p)).isEqualTo(1);
                assertThat(store.claimOwnership(p)).as("无论谁赢，下一次夺权都立即成功")
                        .isEqualTo(new ClaimResult.Claimed(handedOff ? 3 : 2));
            }
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * 交出并释放与别的登录夺权同时发起（第二条腿 / 回家重登 / 另一台设备）：E 的租约没到期，夺权只能在交出提交之后成功。
     * 结论确定：交出恒成功；夺权要么拿到 E+2（库里由它持有），要么回 Held（库里是 (E+1, 已释放)，没有持有者，下一次夺权立即成功）。
     */
    @Test
    void 交出并释放与夺权同时发起_结论确定_库里至多一个持有者() throws Exception {
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < 5; i++) {
                long p = newPlayer(1450 + i, "夺权并发" + i);
                store.claimOwnership(p);
                java.util.concurrent.CyclicBarrier start = new java.util.concurrent.CyclicBarrier(2);
                java.util.concurrent.Future<HandOffResult> handOff = pool.submit(() -> {
                    start.await();
                    return handOff(p, 1, 7, 33.5, facing(4), HandOffMode.RELEASE);
                });
                java.util.concurrent.Future<ClaimResult> claim = pool.submit(() -> {
                    start.await();
                    return store.claimOwnership(p);
                });
                HandOffResult handOffResult = handOff.get(15, TimeUnit.SECONDS);
                ClaimResult claimResult = claim.get(15, TimeUnit.SECONDS);

                assertThat(handOffResult).as("第 %d 轮：E 的租约没到期，夺权不可能先于交出成功", i)
                        .isEqualTo(new HandOffResult.HandedOff(2));
                if (claimResult instanceof ClaimResult.Claimed claimed) {
                    assertThat(claimed.ownerEpoch()).isEqualTo(3);
                    assertThat(owner(p)).isEqualTo(new OwnerState(3, false, CLOCK.get() + PlayerStore.OWNER_LEASE.toMillis()));
                } else {
                    assertThat(claimResult).as("第 %d 轮", i).isInstanceOf(ClaimResult.Held.class);
                    assertThat(owner(p)).isEqualTo(new OwnerState(2, true, CLOCK.get() + PlayerStore.OWNER_LEASE.toMillis()));
                    assertThat(store.claimOwnership(p)).isEqualTo(new ClaimResult.Claimed(3));
                }
                assertThat(store.findPlayer(p).orElseThrow().getPosX()).as("夺到的是冻结快照").isEqualTo(33.5);
                assertThat(store.saveStateAndRelease(save(p, 1, 9, 99), facing(9))).as("E 的迟到写回被拒").isFalse();
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void 已提交的交出再执行一次_读到Fenced且带着上一次写下的租约值_供调用方认领() {
        long p = newPlayer(1331, "交出庚");
        store.claimOwnership(p);
        long firstLease = CLOCK.get() + PlayerStore.OWNER_LEASE.toMillis();
        assertThat(handOff(p, 1, 5, 77.5, facing(3))).isEqualTo(new HandOffResult.HandedOff(2));

        CLOCK.addAndGet(400);
        assertThat(handOff(p, 1, 5, 77.5, facing(3))).as("应答丢失后的重试")
                .isEqualTo(new HandOffResult.Fenced(new OwnerState(2, false, firstLease)));
        assertThat(owner(p).leaseUntil()).as("重试没有改动租约（这次尝试的租约值不会出现在库里）").isEqualTo(firstLease);
    }

    @Test
    void 在线存盘先提交则交出覆盖它_交出先提交则迟到的在线存盘被拒() {
        long p = newPlayer(1341, "交出辛");
        store.claimOwnership(p);
        assertThat(store.saveStateHeld(save(p, 1, 2, 10), facing(1))).isTrue();
        assertThat(handOff(p, 1, 5, 20, facing(2))).isEqualTo(new HandOffResult.HandedOff(2));
        assertThat(store.findPlayer(p).orElseThrow().getPosX()).isEqualTo(20);
        assertThat(store.loadState(p)).isEqualTo(facing(2));

        assertThat(store.saveStateHeld(save(p, 1, 2, 99), facing(9))).isFalse();
        assertThat(store.findPlayer(p).orElseThrow().getPosX()).isEqualTo(20);
        assertThat(store.loadState(p)).isEqualTo(facing(2));
    }

    /** 另一个连接：在自己的事务里执行 {@code body}（拿到行锁）后停住，{@code release} 后提交或回滚。 */
    private CompletableFuture<Void> holdRowLock(Runnable body, CountDownLatch locked, CountDownLatch release, boolean commit) {
        return CompletableFuture.runAsync(() -> tx.executeWithoutResult(status -> {
            body.run();
            locked.countDown();
            await(release);
            if (!commit) {
                status.setRollbackOnly();
            }
        }));
    }

    private static PlayerRow stamped(PlayerRow row) {
        row.setUpdatedAt(CLOCK.get());
        return row;
    }

    @Test
    void 交出持锁时最终写回等待_交出提交后最终写回被拒() throws Exception {
        long p = newPlayer(1351, "交出壬");
        store.claimOwnership(p);
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        long lease = CLOCK.get() + PlayerStore.OWNER_LEASE.toMillis();
        CompletableFuture<Void> holder = holdRowLock(() -> {
            assertThat(mapper.updateStateAndHandOff(stamped(save(p, 1, 5, 20)), lease, CLOCK.get() + MARGIN_MS, 0)).isEqualTo(1);
            mapper.upsertState(p, facing(2).toByteArray(), 1, CLOCK.get());
        }, locked, release, true);
        assertThat(locked.await(5, TimeUnit.SECONDS)).isTrue();

        CompletableFuture<Boolean> finalSave =
                CompletableFuture.supplyAsync(() -> store.saveStateAndRelease(save(p, 1, 9, 99), facing(9)));
        Thread.sleep(300);
        assertThat(finalSave).as("最终写回在行锁上等交出").isNotDone();

        release.countDown();
        holder.get(10, TimeUnit.SECONDS);
        assertThat(finalSave.get(10, TimeUnit.SECONDS)).isFalse();
        assertThat(owner(p)).isEqualTo(new OwnerState(2, false, lease));
        assertThat(store.loadState(p)).isEqualTo(facing(2));
    }

    @Test
    void 最终写回持锁时交出等待_写回提交后交出回Fenced且什么也不改() throws Exception {
        long p = newPlayer(1352, "交出癸");
        store.claimOwnership(p);
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CompletableFuture<Void> holder = holdRowLock(() -> {
            assertThat(mapper.updateStateAndRelease(stamped(save(p, 1, 2, 20)))).isEqualTo(1);
            mapper.upsertState(p, facing(0.75).toByteArray(), 1, CLOCK.get());
        }, locked, release, true);
        assertThat(locked.await(5, TimeUnit.SECONDS)).isTrue();

        CompletableFuture<HandOffResult> handOff = CompletableFuture.supplyAsync(() -> handOff(p, 1, 5, 77.5, facing(3)));
        Thread.sleep(300);
        assertThat(handOff).as("交出在行锁上等最终写回").isNotDone();

        release.countDown();
        holder.get(10, TimeUnit.SECONDS);
        assertThat(handOff.get(10, TimeUnit.SECONDS)).isEqualTo(new HandOffResult.Fenced(new OwnerState(1, true, CLAIMED_LEASE)));
        assertThat(store.findPlayer(p).orElseThrow().getPosX()).isEqualTo(20);
        assertThat(store.loadState(p)).isEqualTo(facing(0.75));
    }

    @Test
    void 交出与最终写回同时发起_恰好一个成功_库里是同一份快照() throws Exception {
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < 5; i++) {
                long p = newPlayer(1360 + i, "并发" + i);
                store.claimOwnership(p);
                java.util.concurrent.CyclicBarrier start = new java.util.concurrent.CyclicBarrier(2);
                java.util.concurrent.Future<HandOffResult> handOff = pool.submit(() -> {
                    start.await();
                    return handOff(p, 1, 7, 33.5, facing(4));
                });
                java.util.concurrent.Future<Boolean> finalSave = pool.submit(() -> {
                    start.await();
                    return store.saveStateAndRelease(save(p, 1, 7, 33.5), facing(4));
                });
                HandOffResult handOffResult = handOff.get(15, TimeUnit.SECONDS);
                boolean saved = finalSave.get(15, TimeUnit.SECONDS);

                boolean handedOff = handOffResult instanceof HandOffResult.HandedOff;
                assertThat(handedOff ^ saved).as("第 %d 轮恰好一个成功：交出=%s 写回=%s", i, handOffResult, saved).isTrue();
                assertThat(owner(p)).isEqualTo(handedOff ? new OwnerState(2, false, CLOCK.get() + PlayerStore.OWNER_LEASE.toMillis())
                        : new OwnerState(1, true, CLAIMED_LEASE));
                if (!handedOff) {
                    assertThat(handOffResult).isEqualTo(new HandOffResult.Fenced(new OwnerState(1, true, CLAIMED_LEASE)));
                }
                PlayerRow row = store.findPlayer(p).orElseThrow();
                assertThat(row.getSceneConfigId()).isEqualTo(7);
                assertThat(row.getPosX()).isEqualTo(33.5);
                assertThat(store.loadState(p)).isEqualTo(facing(4));
                assertThat(savedEpoch(p)).isEqualTo(1);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    // ---------------------------------------------------------------- 探测（结局不明之后的加锁读）

    @Test
    void 探测_没人持锁时读到当前归属_玩家不存在为空() {
        long p = newPlayer(1371, "探测甲");
        store.claimOwnership(p);
        assertThat(store.probeOwnership(p, TX_TIMEOUT)).contains(new OwnerState(1, false, CLAIMED_LEASE));
        assertThat(store.probeOwnership(424242, TX_TIMEOUT)).isEmpty();
    }

    @Test
    void 探测_另一连接持有未提交的交出时阻塞_提交后读到新epoch与它写下的租约() throws Exception {
        assertProbeWaitsForInFlightHandOff(1372, true);
    }

    @Test
    void 探测_另一连接持有未提交的交出时阻塞_回滚后读到原epoch() throws Exception {
        assertProbeWaitsForInFlightHandOff(1373, false);
    }

    @Test
    void 探测_另一连接持有未提交的交出并释放时阻塞_提交后读到E加1已释放与它写下的租约() throws Exception {
        assertProbeWaitsForInFlightHandOff(1376, true, HandOffMode.RELEASE);
    }

    @Test
    void 探测_另一连接持有未提交的交出并释放时阻塞_回滚后读到原epoch未释放() throws Exception {
        assertProbeWaitsForInFlightHandOff(1377, false, HandOffMode.RELEASE);
    }

    /** 交出并释放提交后、探测之前又被别的登录夺权：探测读到 E+2（game-scene 据此判 Superseded，按被接管踢 2017）。 */
    @Test
    void 探测_交出并释放提交后又被另一连接夺权_读到E加2未释放() throws Exception {
        long p = newPlayer(1378, "探测丙");
        store.claimOwnership(p);
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        long lease = CLOCK.get() + PlayerStore.OWNER_LEASE.toMillis();
        CompletableFuture<Void> holder = holdRowLock(() -> assertThat(mapper.updateStateAndHandOff(
                stamped(save(p, 1, 5, 20)), lease, CLOCK.get() + MARGIN_MS, 1)).isEqualTo(1), locked, release, true);
        assertThat(locked.await(5, TimeUnit.SECONDS)).isTrue();
        release.countDown();
        holder.get(10, TimeUnit.SECONDS);

        CLOCK.addAndGet(1_000);
        assertThat(store.claimOwnership(p)).as("另一连接（第二条腿）立即夺到 E+2").isEqualTo(new ClaimResult.Claimed(3));
        assertThat(store.probeOwnership(p, TX_TIMEOUT))
                .contains(new OwnerState(3, false, CLOCK.get() + PlayerStore.OWNER_LEASE.toMillis()));
    }

    private void assertProbeWaitsForInFlightHandOff(long playerId, boolean commit) throws Exception {
        assertProbeWaitsForInFlightHandOff(playerId, commit, HandOffMode.HOLD);
    }

    /** 另一个连接按 {@code mode} 执行交出的那条 UPDATE、拿住行锁不提交：探测必须等它结束，再按提交 / 回滚读到确定的行。 */
    private void assertProbeWaitsForInFlightHandOff(long playerId, boolean commit, HandOffMode mode) throws Exception {
        long p = newPlayer(playerId, "探测" + playerId);
        store.claimOwnership(p);
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        long lease = CLOCK.get() + PlayerStore.OWNER_LEASE.toMillis();
        boolean releasedOnCommit = mode == HandOffMode.RELEASE;
        CompletableFuture<Void> holder = holdRowLock(() -> assertThat(mapper.updateStateAndHandOff(
                stamped(save(p, 1, 5, 20)), lease, CLOCK.get() + MARGIN_MS, releasedOnCommit ? 1 : 0)).isEqualTo(1),
                locked, release, commit);
        assertThat(locked.await(5, TimeUnit.SECONDS)).isTrue();

        CompletableFuture<java.util.Optional<OwnerState>> probe =
                CompletableFuture.supplyAsync(() -> store.probeOwnership(p, TX_TIMEOUT));
        Thread.sleep(300);
        assertThat(probe).as("加锁读等在途事务结束").isNotDone();

        release.countDown();
        holder.get(10, TimeUnit.SECONDS);
        assertThat(probe.get(10, TimeUnit.SECONDS)).contains(commit
                ? new OwnerState(2, releasedOnCommit, lease) : new OwnerState(1, false, CLAIMED_LEASE));
    }

    @Test
    void 探测_行锁被占超过时限_探测失败而不是给出结论() throws Exception {
        long p = newPlayer(1374, "探测乙");
        store.claimOwnership(p);
        assertTimesOutOnHeldLock(p, () -> store.probeOwnership(p, Duration.ofSeconds(1)));
    }

    @Test
    void 交出_行锁被占超过时限_抛超时且什么也没改() throws Exception {
        long p = newPlayer(1375, "交出子");
        store.claimOwnership(p);
        List<Object> before = everything(p);
        assertTimesOutOnHeldLock(p, () -> store.handOffOwnership(save(p, 1, 5, 20), facing(2),
                CLOCK.get() + PlayerStore.OWNER_LEASE.toMillis(), CLOCK.get() + MARGIN_MS, Duration.ofSeconds(1)));
        assertThat(everything(p)).isEqualTo(before);
    }

    /**
     * 另一个连接加锁读住这一行、一直不放：{@code call} 必须在事务时限（1 s）附近以超时失败——不能等到锁释放后给出结论。
     * 真 MySQL 上由 JDBC 查询超时（KILL QUERY）打断行锁等待；H2 的行锁等待只认 LOCK_TIMEOUT，不受查询超时约束，
     * 所以只在真 MySQL 上跑（{@code -Dgame.it.mysql}）。
     */
    private void assertTimesOutOnHeldLock(long playerId, Runnable call) throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(MYSQL_URL != null, "H2 的行锁等待不受查询超时约束，需要 -Dgame.it.mysql");
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CompletableFuture<Void> holder = holdRowLock(() -> mapper.selectOwnerForUpdate(playerId), locked, release, false);
        assertThat(locked.await(5, TimeUnit.SECONDS)).isTrue();
        long started = System.nanoTime();
        try {
            org.assertj.core.api.Assertions.assertThatThrownBy(call::run).isInstanceOfAny(
                    org.springframework.dao.TransientDataAccessException.class,
                    org.springframework.transaction.TransactionTimedOutException.class);
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            assertThat(elapsedMs).as("由事务时限打断，而不是 innodb_lock_wait_timeout").isBetween(900L, 4_000L);
        } finally {
            release.countDown();
            holder.get(15, TimeUnit.SECONDS);
        }
    }

    // ================================================================ 回合制战斗结算账本（scene-battle-spec §13.3；player_state.battle_ledger）

    /** 一局的应用时刻（账本条目的 applied_at_ms）：按 battle_id 定，方便核对。 */
    private static long appliedAt(long battleId) {
        return 1_700_000_000_000L + (battleId & 0xFFFF);
    }

    /** 只带战斗结算账本的玩法数据：按给定顺序各一条（scene 写出时已按 battle_id 无符号升序，这里原样存、原样取）。 */
    private static PlayerState ledger(long... battleIds) {
        BattleLedgerState.Builder ledger = BattleLedgerState.newBuilder();
        for (long battleId : battleIds) {
            ledger.addApplied(BattleLedgerEntry.newBuilder().setBattleId(battleId).setAppliedAtMs(appliedAt(battleId)));
        }
        return PlayerState.newBuilder().setBattleLedger(ledger).build();
    }

    private static List<Long> ledgerIds(PlayerState state) {
        return state.getBattleLedger().getAppliedList().stream().map(BattleLedgerEntry::getBattleId).toList();
    }

    /**
     * 账本是 {@code player_state} 的一部分：在线存盘、最终写回都整份带上，读回来逐字节等价——条目顺序不变、battle_id 超过 2^63 不走样、
     * 应用时刻在、各层的未知字段（新版本 scene 写的、旧版本读到）原样保留。每次写是<b>整份覆盖</b>：scene 销账后摘掉的条目随下一次存盘从库里消失。
     */
    @Test
    void 战斗账本随player_state往返_在线存盘与最终写回都带_条目顺序与未知字段原样_整份覆盖() {
        long p = newPlayer(1401, "账本甲");
        assertThat(store.claimOwnership(p)).isEqualTo(new ClaimResult.Claimed(1));
        long big = 0x8000_0000_0000_0001L;
        com.google.protobuf.UnknownFieldSet extra = com.google.protobuf.UnknownFieldSet.newBuilder()
                .addField(99, com.google.protobuf.UnknownFieldSet.Field.newBuilder().addVarint(5).build()).build();
        PlayerState state = PlayerState.newBuilder().setFacing(Facing.newBuilder().setX(0.5).setY(1).setZ(2))
                .setBattleLedger(BattleLedgerState.newBuilder()
                        .addApplied(BattleLedgerEntry.newBuilder().setBattleId(7).setAppliedAtMs(appliedAt(7)))
                        .addApplied(BattleLedgerEntry.newBuilder().setBattleId(big).setAppliedAtMs(appliedAt(big)).setUnknownFields(extra))
                        .setUnknownFields(extra))
                .build();

        assertThat(store.saveStateHeld(save(p, 1, 2, 10), state)).isTrue();

        PlayerState loaded = store.loadState(p);
        assertThat(loaded).as("整份玩法数据逐字段相等（含未知字段）").isEqualTo(state);
        assertThat(loaded.toByteString()).isEqualTo(state.toByteString());
        assertThat(ledgerIds(loaded)).as("顺序原样、超过 2^63 的 battle_id 不走样").containsExactly(7L, big);
        assertThat(loaded.getBattleLedger().getApplied(1).getAppliedAtMs()).isEqualTo(appliedAt(big));
        assertThat(loaded.getBattleLedger().getApplied(1).getUnknownFields()).isEqualTo(extra);
        assertThat(loaded.getBattleLedger().getUnknownFields()).isEqualTo(extra);
        assertThat(loaded.getFacing().getX()).as("账本与别的玩法数据在同一份里").isEqualTo(0.5);
        assertThat(savedEpoch(p)).isEqualTo(1);

        // 销账后摘掉 7：下一次在线存盘整份覆盖，库里不再有它
        assertThat(store.saveStateHeld(save(p, 1, 2, 11), ledger(big))).isTrue();
        assertThat(ledgerIds(store.loadState(p))).containsExactly(big);

        // 最终写回并释放；下一个写者夺权后加载到的就是这份账本
        assertThat(store.saveStateAndRelease(save(p, 1, 2, 20), ledger(big, 9))).isTrue();
        assertThat(store.claimOwnership(p)).isEqualTo(new ClaimResult.Claimed(2));
        assertThat(store.loadState(p)).isEqualTo(ledger(big, 9));

        // 账本清空也落得下去（空账本 ≠ 保留旧账本）
        assertThat(store.saveStateHeld(save(p, 2, 2, 21), PlayerState.getDefaultInstance())).isTrue();
        assertThat(store.loadState(p).hasBattleLedger()).isFalse();
    }

    /**
     * 被围栏拒绝的写不落账本——scene 的销账以「条目已落库」为前提（{@code onProgressSaved(SAVED)} 之后才 ACK），
     * 被拒的写要是留下了账本条目，就会出现「库里有条目、奖励却没落库」。旧 epoch 的在线存盘 / 最终写回、已释放之后的在线存盘都不行。
     */
    @Test
    void 被围栏拒绝的写不落账本_旧epoch的在线存盘与最终写回_已释放后的在线存盘() {
        long p = newPlayer(1402, "账本乙");
        assertThat(store.claimOwnership(p)).isEqualTo(new ClaimResult.Claimed(1));
        assertThat(store.saveStateAndRelease(save(p, 1, 2, 20), ledger(7))).isTrue();
        assertThat(store.claimOwnership(p)).isEqualTo(new ClaimResult.Claimed(2));
        List<Object> before = everything(p);

        // 旧写者（epoch 1）迟到的写：带着「又应用了一局 8」的账本
        assertThat(store.saveStateHeld(save(p, 1, 2, 99), ledger(7, 8))).isFalse();
        assertThat(store.saveStateAndRelease(save(p, 1, 2, 99), ledger(7, 8))).isFalse();

        assertThat(store.loadState(p)).as("8 没有落库").isEqualTo(ledger(7));
        assertThat(savedEpoch(p)).isEqualTo(1);
        assertThat(everything(p)).as("被拒的写什么也没改").isEqualTo(before);

        // 当前写者（epoch 2）最终写回并释放之后，它自己迟到的在线存盘同样被拒
        assertThat(store.saveStateAndRelease(save(p, 2, 2, 30), ledger(7))).isTrue();
        before = everything(p);
        assertThat(store.saveStateHeld(save(p, 2, 2, 99), ledger(7, 9))).as("同 epoch，但已释放").isFalse();
        assertThat(store.loadState(p)).isEqualTo(ledger(7));
        assertThat(everything(p)).isEqualTo(before);

        // 对照：持有者的写照常落账本
        assertThat(store.claimOwnership(p)).isEqualTo(new ClaimResult.Claimed(3));
        assertThat(store.saveStateHeld(save(p, 3, 2, 31), ledger(7, 9))).isTrue();
        assertThat(store.loadState(p)).isEqualTo(ledger(7, 9));
        assertThat(savedEpoch(p)).isEqualTo(3);
    }

    /**
     * 交出事务（跨节点换图，handoff-spec §5.2）把冻结快照里的账本一并带过去：提交后库里就是它（由交出方 E 写入），目标节点以 E+1 加载到，
     * 进场即判 durable、即销账。没提交的交出（剩余租约不足、被围栏拒绝）不落账本。
     */
    @Test
    void 交出事务把账本带过去_新epoch加载到冻结快照里的账本_没提交的交出不落账本() {
        long p = newPlayer(1403, "账本丙");
        assertThat(store.claimOwnership(p)).isEqualTo(new ClaimResult.Claimed(1));
        assertThat(store.saveStateHeld(save(p, 1, 2, 10), ledger(7))).isTrue();

        // 没提交：剩余租约比安全边际少 1 ms
        CLOCK.addAndGet(PlayerStore.OWNER_LEASE.toMillis() - MARGIN_MS + 1);
        List<Object> before = everything(p);
        assertThat(handOff(p, 1, 5, 77.5, ledger(7, 8))).isInstanceOf(HandOffResult.LeaseTooShort.class);
        assertThat(store.loadState(p)).as("没提交的交出不落账本").isEqualTo(ledger(7));
        assertThat(everything(p)).isEqualTo(before);

        CLOCK.decrementAndGet();
        assertThat(handOff(p, 1, 5, 77.5, ledger(7, 8))).isEqualTo(new HandOffResult.HandedOff(2));

        assertThat(store.loadState(p)).as("冻结快照里的账本随交出落库").isEqualTo(ledger(7, 8));
        assertThat(savedEpoch(p)).as("由交出方 E 写入").isEqualTo(1);
        assertThat(owner(p).ownerEpoch()).isEqualTo(2);
        assertThat(owner(p).released()).isFalse();

        // 交出方（旧 epoch）之后的任何写都碰不到这份账本
        before = everything(p);
        assertThat(handOff(p, 1, 5, 1, ledger(7, 8, 9))).isInstanceOf(HandOffResult.Fenced.class);
        assertThat(store.saveStateHeld(save(p, 1, 9, 99), ledger(7, 8, 9))).isFalse();
        assertThat(store.saveStateAndRelease(save(p, 1, 9, 99), PlayerState.getDefaultInstance())).isFalse();
        assertThat(store.loadState(p)).isEqualTo(ledger(7, 8));
        assertThat(everything(p)).isEqualTo(before);

        // 目标节点（E+1）销账后摘掉 7，在线存盘
        assertThat(store.saveStateHeld(save(p, 2, 6, 1), ledger(8))).isTrue();
        assertThat(store.loadState(p)).isEqualTo(ledger(8));
        assertThat(savedEpoch(p)).isEqualTo(2);
    }

    /** 角色名（战斗快照里的 {@code name} 取自它）随 player 行读出；在线存盘、交出、最终写回都不动它。 */
    @Test
    void 角色名随player行读出_写回与交出都不改名() {
        long p = newPlayer(1404, "账本丁");
        assertThat(store.findPlayer(p).orElseThrow().getName()).isEqualTo("账本丁");
        assertThat(store.claimOwnership(p)).isEqualTo(new ClaimResult.Claimed(1));

        assertThat(store.saveStateHeld(save(p, 1, 2, 10), ledger(7))).isTrue();
        assertThat(store.findPlayer(p).orElseThrow().getName()).isEqualTo("账本丁");
        assertThat(handOff(p, 1, 5, 77.5, ledger(7))).isEqualTo(new HandOffResult.HandedOff(2));
        assertThat(store.findPlayer(p).orElseThrow().getName()).isEqualTo("账本丁");
        assertThat(store.saveStateAndRelease(save(p, 2, 5, 80), ledger())).isTrue();

        PlayerRow row = store.findPlayer(p).orElseThrow();
        assertThat(row.getName()).isEqualTo("账本丁");
        assertThat(row.getPosX()).as("（对照）这几次写确实落库了").isEqualTo(80);
    }

    // ================================================================ 建角上限

    @Test
    void 交易原实例与收据同事务落库_新读取者恢复_旧owner拒写不覆盖_ACK只清快照() {
        long p=newPlayer(6011,"交易持久化");
        assertThat(store.claimOwnership(p)).isEqualTo(new ClaimResult.Claimed(1));
        var unknown=com.google.protobuf.UnknownFieldSet.newBuilder().addField(900,com.google.protobuf.UnknownFieldSet.Field.newBuilder().addVarint(123).build()).build();
        var pet=com.game.player.store.state.PetEntry.newBuilder().setPetId(800).setPetTableId(6).setName("原宝宝").setLevel(30).putAllocated(1,17).setUnknownFields(unknown).build();
        var item=com.game.player.store.state.BagItemState.newBuilder().setItemUuid(700).setConfigId(1).setStackSize(1).setUnknownFields(unknown).build();
        var receipt=com.game.player.store.state.AssetOpReceiptState.newBuilder().setSeq(1).setCorrelationId(999).setRequestDigest(com.google.protobuf.ByteString.copyFrom(new byte[32])).setSnapshotProto(item.toByteString()).build();
        var stream=com.game.player.store.state.AssetOpStreamLedgerState.newBuilder().setStream(3).setStreamEpoch(1).setMaxSeq(1).addReceipts(receipt);
        for(int word=0;word<com.game.player.store.asset.AssetLedgerRules.WINDOW_WORDS;word++){stream.addSeenBits(word==0?1:0).addAppliedBits(word==0?1:0);}
        var state=PlayerState.newBuilder().setBag(com.game.player.store.state.BagState.newBuilder().addItems(item)).setPets(com.game.player.store.state.PetState.newBuilder().addPets(pet)).setAssetLedger(com.game.player.store.state.AssetOpLedgerState.newBuilder().addStreams(stream)).build();
        assertThat(store.saveStateAndRelease(save(p,1,1,20),state)).isTrue();
        // 新的仓储对象不读scene内存，直接从生产Mapper/SQL恢复完整未知字段及同一收据。
        PlayerStore restarted=new PlayerStore(mapper,CLOCK::get,context.getBean(PlatformTransactionManager.class));
        assertThat(restarted.loadState(p)).isEqualTo(state);
        assertThat(store.claimOwnership(p)).isEqualTo(new ClaimResult.Claimed(2));
        assertThat(store.saveStateHeld(save(p,1,9,0),PlayerState.getDefaultInstance())).isFalse();
        assertThat(restarted.loadState(p)).isEqualTo(state);
        var acked=state.toBuilder().setAssetLedger(state.getAssetLedger().toBuilder().setStreams(0,
                stream.setReceipts(0,receipt.toBuilder().clearSnapshotProto()))).build();
        assertThat(store.saveStateHeld(save(p,2,1,21),acked)).isTrue();
        assertThat(restarted.loadState(p)).isEqualTo(acked);
        assertThat(restarted.loadState(p).getPets().getPets(0)).isEqualTo(pet);
        assertThat(restarted.loadState(p).getAssetLedger().getStreams(0).getReceipts(0).getRequestDigest()).hasSize(32);
    }

    @Test
    void 两个实例并发建第5个和第6个角色_账号行锁让后者看到前者提交的插入_恰好一个成功() throws Exception {
        for (int i = 0; i < 4; i++) {
            newPlayer(2000 + i, "角色" + i);
        }
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        // 「实例 A」：在自己的事务里拿到账号锁后停住，再插第 5 个并提交。
        CompletableFuture<Void> first = CompletableFuture.runAsync(() -> tx.executeWithoutResult(status -> {
            store.lockRoutes(List.of(3000L));
            assertThat(mapper.lockAccount(ACCOUNT)).isEqualTo(ACCOUNT);
            locked.countDown();
            await(release);
            PlayerRow row = new PlayerRow();
            row.setPlayerId(3000);
            row.setAccount(ACCOUNT);
            row.setZoneId(1);
            row.setName("第五个");
            row.setCreatedAt(CLOCK.get());
            row.setUpdatedAt(CLOCK.get());
            mapper.insertPlayer(row, PlayerStore.nameKey(row.getName()));
        }));
        assertThat(locked.await(5, TimeUnit.SECONDS)).isTrue();

        // 「实例 B」：同账号建第 6 个，必须等 A 提交。
        PlayerRow sixth = new PlayerRow();
        sixth.setPlayerId(3001);
        sixth.setAccount(ACCOUNT);
        sixth.setZoneId(1);
        CompletableFuture<PlayerStore.CreateOutcome> second =
                CompletableFuture.supplyAsync(() -> store.createPlayerWithinCap(sixth, 5, List.of("第六个")));
        Thread.sleep(300);
        assertThat(second).as("B 等 A 手里的账号行锁").isNotDone();

        release.countDown();
        first.get(10, TimeUnit.SECONDS);
        PlayerStore.CreateOutcome outcome = second.get(10, TimeUnit.SECONDS);

        assertThat(outcome.status()).isEqualTo(PlayerStore.CreateStatus.PLAYER_FULL);
        assertThat(store.countPlayers(ACCOUNT)).isEqualTo(5);
    }

    @Test
    void 账号行不存在时建角失败() {
        PlayerRow row = new PlayerRow();
        row.setPlayerId(9);
        row.setAccount("robot_nobody");
        row.setZoneId(1);
        assertThat(store.createPlayerWithinCap(row, 5, List.of("无主")).status())
                .isEqualTo(PlayerStore.CreateStatus.ACCOUNT_MISSING);
        assertThat(store.countPlayers("robot_nobody")).isZero();
    }


    @Test
    void 逐语句预算_重算剩余值且保原较小非零上限_每句恢复同物理连接() throws Exception {
        try (var fixture = new StatementBudgetFixture(750, 0, 5000);
             var scope = StrongTiDbConnectionPolicy.openStatementDeadline(fixture.pooled, fixture.remaining::get, fixture.nanos::get)) {
            fixture.execute();
            fixture.remaining.set(300);
            fixture.execute();
            assertThat(fixture.seen).hasSize(2);
            assertThat(fixture.seen.get(0)).containsExactly(750, 1000, 2000, 2);
            assertThat(fixture.seen.get(1)).containsExactly(300, 300, 1300, 2);
            assertThat(fixture.caps).containsExactly(750, 0);
            assertThat(fixture.network.get()).isEqualTo(5000);
            assertThat(scope.healthy()).isTrue();
        }
    }

    @Test
    void 逐语句预算_只认同作用域真实业务3024_不认伪造码或suppressed() throws Exception {
        try (var fixture = new StatementBudgetFixture(0, 0, 0);
             var scope = StrongTiDbConnectionPolicy.openStatementDeadline(fixture.pooled, fixture.remaining::get, fixture.nanos::get)) {
            var business = new java.sql.SQLException("原业务delegate", "HY000", 3024);
            fixture.businessFailure = business;
            assertThatThrownBy(fixture::execute).isSameAs(business);
            assertThat(scope.businessTimedOut(new IllegalStateException("原包装", business))).isTrue();
            assertThat(scope.businessTimedOut(new java.sql.SQLException("另一个错误", "HY000", 3024))).isFalse();
            var suppressedOnly = new IllegalStateException("无关错误");
            suppressedOnly.addSuppressed(business);
            assertThat(scope.businessTimedOut(suppressedOnly)).isFalse();
            business.addSuppressed(new java.sql.SQLException("另一个真实关闭错误"));
            assertThat(scope.businessTimedOut(new IllegalStateException("原超时外还关闭失败", business))).isFalse();
            assertThat(fixture.caps).containsExactly(0, 0);
        }
    }

    @Test
    void 逐语句预算_控制读写或坏读回不能变业务超时_被吞以后关闭仍拒绝() throws Exception {
        for (int phase : List.of(1, 2, 3, 4, 5, 6)) {
            try (var fixture = new StatementBudgetFixture(0, 0, 0)) {
                var scope = StrongTiDbConnectionPolicy.openStatementDeadline(fixture.pooled, fixture.remaining::get, fixture.nanos::get);
                fixture.failControlAt = phase < 4 ? phase : 0;
                fixture.driftReadback = phase == 4;
                fixture.failQueryProjection = phase == 5;
                fixture.queryReadDriftAt = phase == 6 ? 2 : 0;
                try { fixture.execute(); throw new AssertionError("控制错误必须传播"); }
                catch (java.sql.SQLException control) {
                    assertThat(scope.businessTimedOut(new IllegalStateException("包装", control))).isFalse();
                    assertThat(scope.healthy()).isFalse();
                }
                assertThat(fixture.delegateCalls).isZero();
                assertThat(fixture.caps).containsExactly(0, 0);
                assertThat(fixture.network.get()).isZero();
                assertThatThrownBy(scope::close).isInstanceOf(java.sql.SQLNonTransientConnectionException.class)
                        .hasMessageContaining("拒绝提交");
            }
        }
    }

    @Test
    void 逐语句预算_恢复3024覆盖业务超时并隔离原holder_禁止回池() throws Exception {
        try (var fixture = new StatementBudgetFixture(0, 0, 0)) {
            var scope = StrongTiDbConnectionPolicy.openStatementDeadline(fixture.pooled, fixture.remaining::get, fixture.nanos::get);
            fixture.businessFailure = new java.sql.SQLException("原业务超时", "HY000", 3024);
            fixture.failRestoration = true;
            try { fixture.execute(); throw new AssertionError("恢复失败必须传播"); }
            catch (java.sql.SQLException restoration) {
                assertThat((Throwable) restoration).isInstanceOf(java.sql.SQLNonTransientConnectionException.class)
                        .hasMessageContaining("禁止回池");
                assertThat(scope.businessTimedOut(restoration)).isFalse();
                assertThat(restoration.getSuppressed()).contains(fixture.businessFailure);
            }
            assertThat(fixture.holder.isDiscard()).isTrue();
            assertThat(fixture.pooled.isDisable()).isTrue();
            assertThat(fixture.pooled.getConnectionHolder()).isNull();
            assertThat(fixture.physicalClosed.get()).isTrue();
            assertThatThrownBy(scope::close).isInstanceOf(java.sql.SQLNonTransientConnectionException.class);
        }
    }

    @Test
    void 逐语句预算_换物理连接或预算已尽均不发业务_只有纯预算耗尽认超时() throws Exception {
        try (var fixture = new StatementBudgetFixture(0, 0, 0)) {
            var scope = StrongTiDbConnectionPolicy.openStatementDeadline(fixture.pooled, fixture.remaining::get, fixture.nanos::get);
            fixture.remaining.set(0);
            try { fixture.execute(); throw new AssertionError("没有预算不能发业务"); }
            catch (java.sql.SQLException expired) { assertThat(scope.businessTimedOut(expired)).isTrue(); }
            assertThat(fixture.delegateCalls).isZero();
            assertThat(fixture.writes).isZero();
            scope.close();
        }
        try (var fixture = new StatementBudgetFixture(0, 0, 0)) {
            var scope = StrongTiDbConnectionPolicy.openStatementDeadline(fixture.pooled, fixture.remaining::get, fixture.nanos::get);
            var other = org.mockito.Mockito.mock(com.alibaba.druid.proxy.jdbc.ConnectionProxy.class);
            org.mockito.Mockito.when(other.getRawObject()).thenReturn(org.mockito.Mockito.mock(java.sql.Connection.class));
            org.mockito.Mockito.when(fixture.statement.getConnectionProxy()).thenReturn(other);
            assertThatThrownBy(fixture::execute).isInstanceOf(java.sql.SQLNonTransientConnectionException.class);
            assertThat(fixture.delegateCalls).isZero();
            assertThat(scope.healthy()).isFalse();
            assertThatThrownBy(scope::close).isInstanceOf(java.sql.SQLNonTransientConnectionException.class);
        }
    }

    @Test
    void 带时限写入_拒绝加入外层事务_不改变既有数据() {
        long player = newPlayer(4031, "外层甲");
        tx.executeWithoutResult(ignored ->
                assertThatThrownBy(() -> store.claimOwnership(player, BUDGET))
                        .isInstanceOf(IllegalStateException.class).hasMessageContaining("外层事务"));
        assertThat(store.claimOwnership(player)).isEqualTo(new ClaimResult.Claimed(1));
    }

    @Test
    void 带时限写入_提交和回滚超时仍传播_不能伪装TimedOut() {
        DataSource source = context.getBean(DataSource.class);
        var commitFailure = new org.springframework.dao.QueryTimeoutException("真实提交错误的替身");
        var commitManager = new DataSourceTransactionManager(source) {
            @Override protected void doCommit(org.springframework.transaction.support.DefaultTransactionStatus status) {
                super.doCommit(status);
                throw commitFailure;
            }
        };
        var commitStore = new PlayerStore(mapper, CLOCK::get, commitManager, System::nanoTime);
        assertThatThrownBy(() -> commitStore.claimOwnership(424244, BUDGET)).isSameAs(commitFailure);

        var rollbackFailure = new org.springframework.dao.QueryTimeoutException("真实回滚错误的替身");
        var rollbackManager = new DataSourceTransactionManager(source) {
            @Override protected void doRollback(org.springframework.transaction.support.DefaultTransactionStatus status) {
                super.doRollback(status);
                throw rollbackFailure;
            }
        };
        AtomicLong nanos = new AtomicLong();
        PlayerMapper timedMapper = observed(method -> nanos.addAndGet(BUDGET.toNanos()));
        var rollbackStore = new PlayerStore(timedMapper, CLOCK::get, rollbackManager, nanos::get);
        assertThatThrownBy(() -> rollbackStore.claimOwnership(424245, BUDGET)).isSameAs(rollbackFailure);
    }

    @Test
    void 语句预算_MySQL和H2不发送TiDB变量() throws Exception {
        for (String product : List.of("MySQL", "H2")) {
            var connection = org.mockito.Mockito.mock(java.sql.Connection.class);
            var metadata = org.mockito.Mockito.mock(java.sql.DatabaseMetaData.class);
            org.mockito.Mockito.when(connection.getMetaData()).thenReturn(metadata);
            org.mockito.Mockito.when(metadata.getDatabaseProductName()).thenReturn(product);
            org.mockito.Mockito.when(metadata.getDatabaseProductVersion()).thenReturn("8.4.13");
            try (var scope = StrongTiDbConnectionPolicy.openStatementDeadline(connection, () -> 1000, System::nanoTime)) {
                assertThat(scope.tiDb()).isFalse();
                assertThat(scope.healthy()).isTrue();
            }
            org.mockito.Mockito.verify(connection, org.mockito.Mockito.never()).createStatement();
            org.mockito.Mockito.verify(connection, org.mockito.Mockito.never()).setNetworkTimeout(
                    org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyInt());
        }
    }


    @Test
    void 逐句预算_控制往返后取消响应计时跟随server上限_原截止耗尽不再发业务() throws Exception {
        try (var fixture = new StatementBudgetFixture(0, 0, 10000);
             var scope = StrongTiDbConnectionPolicy.openStatementDeadline(
                     fixture.pooled, fixture.remaining::get, fixture.nanos::get)) {
            fixture.controlDelayMillis = 600;
            fixture.execute();
            assertThat(fixture.seen.get(0)).containsExactly(1000, 1000, 2000, 2);
            assertThat(fixture.remaining.get()).isEqualTo(400);
            assertThat(fixture.nanos.get()).isEqualTo(TimeUnit.MILLISECONDS.toNanos(600));
            assertThat(fixture.caps).containsExactly(0, 0);
            assertThat(fixture.querySeconds.get()).isZero();
            assertThat(fixture.network.get()).isEqualTo(10000);
        }
        try (var fixture = new StatementBudgetFixture(0, 0, 10000);
             var scope = StrongTiDbConnectionPolicy.openStatementDeadline(
                     fixture.pooled, fixture.remaining::get, fixture.nanos::get)) {
            fixture.controlDelayMillis = 1000;
            try { fixture.execute(); throw new AssertionError("控制往返已耗尽原预算"); }
            catch (java.sql.SQLException exhausted) { assertThat(scope.businessTimedOut(exhausted)).isTrue(); }
            assertThat(fixture.delegateCalls).isZero();
            assertThat(fixture.queryWrites).isZero();
            assertThat(fixture.caps).containsExactly(0, 0);
        }
    }

    @Test
    void 逐句预算_原较小query上限纳入server工作预算_每句恢复原query值() throws Exception {
        try (var fixture = new StatementBudgetFixture(70, 0, 5000);
             var scope = StrongTiDbConnectionPolicy.openStatementDeadline(
                     fixture.pooled, fixture.remaining::get, fixture.nanos::get)) {
            fixture.remaining.set(5000);
            fixture.querySeconds.set(1);
            fixture.execute();
            assertThat(fixture.seen.get(0)).containsExactly(70, 1000, 2000, 2);
            assertThat(fixture.caps).containsExactly(70, 0);
            assertThat(fixture.querySeconds.get()).isEqualTo(1);
            assertThat(fixture.network.get()).isEqualTo(5000);
        }
    }

    @Test
    void 逐句预算_原更小外部socket不扩大_未知取消隔离不能伪装TimedOut() throws Exception {
        try (var fixture = new StatementBudgetFixture(0, 0, 120)) {
            var scope = StrongTiDbConnectionPolicy.openStatementDeadline(
                    fixture.pooled, fixture.remaining::get, fixture.nanos::get);
            fixture.businessFailure = new java.sql.SQLTimeoutException("原外部传输guard先到", "08S01", 0);
            try { fixture.execute(); throw new AssertionError("未知取消必须传播"); }
            catch (java.sql.SQLException unknown) {
                assertThat(scope.businessTimedOut(unknown)).isFalse();
                assertThat(scope.pureWorkTimeoutAllowed(new org.springframework.dao.QueryTimeoutException("包装", unknown))).isFalse();
            }
            assertThat(fixture.seen.get(0)).containsExactly(1000, 1000, 120, 2);
            assertThat(fixture.networkHistory).allMatch(value -> value <= 120);
            assertThat(fixture.holder.isDiscard()).isTrue();
            assertThat(fixture.pooled.isDisable()).isTrue();
            assertThat(fixture.physicalClosed.get()).isTrue();
            assertThatThrownBy(scope::close).isInstanceOf(java.sql.SQLNonTransientConnectionException.class);
        }
    }

    @Test
    void 逐句预算_query恢复写入或读回失败必须隔离_不吞业务错误() throws Exception {
        for (boolean badReadback : List.of(false, true)) {
            try (var fixture = new StatementBudgetFixture(0, 0, 5000)) {
                var scope = StrongTiDbConnectionPolicy.openStatementDeadline(
                        fixture.pooled, fixture.remaining::get, fixture.nanos::get);
                fixture.failQueryRestore = !badReadback;
                fixture.queryReadDriftAt = badReadback ? 3 : 0;
                fixture.businessFailure = new java.sql.SQLException("原业务deadline", "HY000", 3024);
                try { fixture.execute(); throw new AssertionError("原queryTimeout未恢复不能回TimedOut"); }
                catch (java.sql.SQLException failure) {
                    assertThat(scope.businessTimedOut(failure)).isFalse();
                    assertThat(failure.getSuppressed()).contains(fixture.businessFailure);
                }
                assertThat(fixture.holder.isDiscard()).isTrue();
                assertThat(fixture.pooled.isDisable()).isTrue();
                assertThat(fixture.physicalClosed.get()).isTrue();
                assertThatThrownBy(scope::close).isInstanceOf(java.sql.SQLNonTransientConnectionException.class);
            }
        }
    }

    @Test
    void 逐句预算_取消与restore共用原窗口_两次控制往返不会重赠一秒() throws Exception {
        try (var fixture = new StatementBudgetFixture(0, 0, 5000);
             var scope = StrongTiDbConnectionPolicy.openStatementDeadline(
                     fixture.pooled, fixture.remaining::get, fixture.nanos::get)) {
            fixture.businessElapsedMillis = 1000;
            fixture.restorationDelays = new long[] {600, 300};
            fixture.businessFailure = new java.sql.SQLException("服务端业务deadline", "HY000", 3024);
            try { fixture.execute(); throw new AssertionError("应保留原业务错误交调用者分类"); }
            catch (java.sql.SQLException server) { assertThat(scope.businessTimedOut(server)).isTrue(); }
            assertThat(fixture.networkHistory).containsSubsequence(1000, 400, 5000);
            assertThat(fixture.nanos.get()).isEqualTo(TimeUnit.MILLISECONDS.toNanos(1900));
            assertThat(fixture.querySeconds.get()).isZero();
            assertThat(fixture.caps).containsExactly(0, 0);
        }
        try (var fixture = new StatementBudgetFixture(0, 0, 5000)) {
            var scope = StrongTiDbConnectionPolicy.openStatementDeadline(
                    fixture.pooled, fixture.remaining::get, fixture.nanos::get);
            fixture.businessElapsedMillis = 1900;
            fixture.restorationDelays = new long[] {120, 0};
            try { fixture.execute(); throw new AssertionError("共享响应窗口已耗尽不能再读回"); }
            catch (java.sql.SQLException failure) { assertThat(scope.businessTimedOut(failure)).isFalse(); }
            assertThat(fixture.controlOperations).isEqualTo(4);
            assertThat(fixture.holder.isDiscard()).isTrue();
            assertThat(fixture.physicalClosed.get()).isTrue();
            assertThatThrownBy(scope::close).isInstanceOf(java.sql.SQLNonTransientConnectionException.class);
        }
    }

    @Test
    void 带时限写入_保原纯工作段QueryTimeout路径_已记录未知SQL不能借typed包装变超时() throws Exception {
        long player = newPlayer(4032, "纯预算甲");
        PlayerStore pureTimeout = timedStore(observed(method -> {
            throw new org.springframework.dao.QueryTimeoutException("原路由纯截止",
                    new java.sql.SQLTimeoutException("路由剩余预算已用尽"));
        }), new AtomicLong());
        assertThat(pureTimeout.claimOwnership(player, BUDGET)).isEqualTo(new ClaimResult.TimedOut());
        assertThat(store.claimOwnership(player)).isEqualTo(new ClaimResult.Claimed(1));

        try (var fixture = new StatementBudgetFixture(0, 0, 5000);
             var scope = StrongTiDbConnectionPolicy.openStatementDeadline(
                     fixture.pooled, fixture.remaining::get, fixture.nanos::get)) {
            var unknown = new java.sql.SQLException("真实永久SQL错误", "42000", 1235);
            fixture.businessFailure = unknown;
            assertThatThrownBy(fixture::execute).isSameAs(unknown);
            var typed = new org.springframework.dao.QueryTimeoutException("不能用此包装改变来源", unknown);
            assertThat(scope.businessTimedOut(typed)).isFalse();
            assertThat(scope.pureWorkTimeoutAllowed(typed)).isFalse();
            var pure = new org.springframework.dao.QueryTimeoutException("另一个真正纯预算",
                    new java.sql.SQLTimeoutException("没有delegate的路由截止"));
            assertThat(scope.pureWorkTimeoutAllowed(pure)).isTrue();
        }
    }

    @Test
    void 固定Druid的large入口继承JDBC显式拒绝_不调用原driver() throws Exception {
        for (Class<?> type : List.of(com.alibaba.druid.pool.DruidPooledPreparedStatement.class,
                com.alibaba.druid.proxy.jdbc.PreparedStatementProxyImpl.class)) {
            assertThat(type.getMethod("executeLargeUpdate").getDeclaringClass()).isEqualTo(java.sql.PreparedStatement.class);
            assertThat(type.getMethod("executeLargeBatch").getDeclaringClass()).isEqualTo(java.sql.Statement.class);
            assertThat(type.getMethod("executeLargeUpdate", String.class).getDeclaringClass()).isEqualTo(java.sql.Statement.class);
            assertThat(type.getMethod("executeLargeUpdate", String.class, int.class).getDeclaringClass()).isEqualTo(java.sql.Statement.class);
            assertThat(type.getMethod("executeLargeUpdate", String.class, int[].class).getDeclaringClass()).isEqualTo(java.sql.Statement.class);
            assertThat(type.getMethod("executeLargeUpdate", String.class, String[].class).getDeclaringClass()).isEqualTo(java.sql.Statement.class);
        }
        var driver = org.mockito.Mockito.mock(java.sql.PreparedStatement.class);
        var connection = org.mockito.Mockito.mock(com.alibaba.druid.proxy.jdbc.ConnectionProxy.class);
        var statement = new com.alibaba.druid.proxy.jdbc.PreparedStatementProxyImpl(connection, driver, "SELECT 1", 1);
        assertThatThrownBy(statement::executeLargeUpdate).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(statement::executeLargeBatch).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> statement.executeLargeUpdate("UPDATE player SET level=1"))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> statement.executeLargeUpdate("UPDATE player SET level=1", 1))
                .isInstanceOf(java.sql.SQLFeatureNotSupportedException.class);
        assertThatThrownBy(() -> statement.executeLargeUpdate("UPDATE player SET level=1", new int[] {1}))
                .isInstanceOf(java.sql.SQLFeatureNotSupportedException.class);
        assertThatThrownBy(() -> statement.executeLargeUpdate("UPDATE player SET level=1", new String[] {"player_id"}))
                .isInstanceOf(java.sql.SQLFeatureNotSupportedException.class);
        org.mockito.Mockito.verifyNoInteractions(driver);
    }

    /** 通过现有Druid/Filter接口替换数据库往返；不复制PlayerStore的业务规则。 */
    private static final class StatementBudgetFixture implements AutoCloseable {
        final DruidDataSource pool = new DruidDataSource();
        final java.sql.Connection raw = org.mockito.Mockito.mock(java.sql.Connection.class);
        final com.alibaba.druid.proxy.jdbc.ConnectionProxy proxy =
                org.mockito.Mockito.mock(com.alibaba.druid.proxy.jdbc.ConnectionProxy.class);
        final com.alibaba.druid.proxy.jdbc.PreparedStatementProxy statement =
                org.mockito.Mockito.mock(com.alibaba.druid.proxy.jdbc.PreparedStatementProxy.class);
        final com.alibaba.druid.filter.FilterChain chain = org.mockito.Mockito.mock(com.alibaba.druid.filter.FilterChain.class);
        final com.alibaba.druid.pool.DruidConnectionHolder holder;
        final com.alibaba.druid.pool.DruidPooledConnection pooled;
        final com.alibaba.druid.filter.Filter filter;
        final AtomicLong remaining = new AtomicLong(1000);
        final AtomicLong nanos = new AtomicLong();
        final java.util.concurrent.atomic.AtomicInteger querySeconds = new java.util.concurrent.atomic.AtomicInteger();
        final java.util.List<Integer> networkHistory = new java.util.ArrayList<>();
        final java.util.concurrent.atomic.AtomicInteger network;
        final java.util.concurrent.atomic.AtomicBoolean physicalClosed = new java.util.concurrent.atomic.AtomicBoolean();
        final long[] caps;
        final java.util.List<long[]> seen = new java.util.ArrayList<>();
        java.sql.SQLException businessFailure;
        int failControlAt;
        int controlOperations;
        boolean driftReadback;
        boolean failRestoration;
        int writes;
        int delegateCalls;
        int queryReads;
        int queryWrites;
        int queryReadDriftAt;
        boolean failQueryProjection;
        boolean failQueryRestore;
        long controlDelayMillis;
        long businessElapsedMillis;
        long[] restorationDelays = new long[] {0, 0};

        StatementBudgetFixture(long select, long dml, int networkMillis) throws Exception {
            caps = new long[] {select, dml};
            network = new java.util.concurrent.atomic.AtomicInteger(networkMillis);
            var metadata = org.mockito.Mockito.mock(java.sql.DatabaseMetaData.class);
            org.mockito.Mockito.when(metadata.getDatabaseProductName()).thenReturn("MySQL");
            org.mockito.Mockito.when(metadata.getDatabaseProductVersion()).thenReturn("5.7.25-TiDB-v8.5.4");
            org.mockito.Mockito.when(proxy.getMetaData()).thenReturn(metadata);
            org.mockito.Mockito.when(proxy.getRawObject()).thenReturn(raw);
            org.mockito.Mockito.when(raw.getAutoCommit()).thenReturn(false);
            org.mockito.Mockito.when(raw.isClosed()).thenAnswer(call -> physicalClosed.get());
            org.mockito.Mockito.when(raw.getNetworkTimeout()).thenAnswer(call -> network.get());
            org.mockito.Mockito.doAnswer(call -> {
                        int value = call.getArgument(1); network.set(value); networkHistory.add(value); return null;
                    })
                    .when(raw).setNetworkTimeout(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyInt());
            org.mockito.Mockito.doAnswer(call -> { physicalClosed.set(true); return null; })
                    .when(raw).abort(org.mockito.ArgumentMatchers.any());
            org.mockito.Mockito.doAnswer(call -> { physicalClosed.set(true); return null; }).when(proxy).close();
            new StrongTiDbConnectionPolicy("player", true).postProcessBeforeInitialization(pool, "fixture");
            assertThat(pool.getProxyFilters()).hasSize(1);
            filter = pool.getProxyFilters().get(0);
            holder = new com.alibaba.druid.pool.DruidConnectionHolder(pool, proxy, 0);
            pooled = new com.alibaba.druid.pool.DruidPooledConnection(holder);
            org.mockito.Mockito.when(statement.getConnectionProxy()).thenReturn(proxy);
            org.mockito.Mockito.when(statement.getQueryTimeout()).thenAnswer(call -> {
                queryReads++; return querySeconds.get() + (queryReads == queryReadDriftAt ? 1 : 0);
            });
            org.mockito.Mockito.doAnswer(call -> {
                queryWrites++;
                if ((failQueryProjection && queryWrites == 1) || (failQueryRestore && queryWrites == 2))
                    throw new java.sql.SQLException("queryTimeout控制错误", "HY000", 3024);
                querySeconds.set(call.getArgument(0)); return null;
            }).when(statement).setQueryTimeout(org.mockito.ArgumentMatchers.anyInt());
            org.mockito.Mockito.when(raw.createStatement()).thenAnswer(call -> {
                var control = org.mockito.Mockito.mock(java.sql.Statement.class);
                org.mockito.Mockito.when(control.executeQuery(org.mockito.ArgumentMatchers.anyString())).thenAnswer(query -> {
                    controlOperations++; advanceControl();
                    if (controlOperations == failControlAt) throw new java.sql.SQLException("原控制SELECT", "HY000", 3024);
                    var rows = org.mockito.Mockito.mock(java.sql.ResultSet.class);
                    long[] snapshot = caps.clone();
                    if (driftReadback && controlOperations == 3) snapshot[0]++;
                    org.mockito.Mockito.when(rows.next()).thenReturn(true, false);
                    org.mockito.Mockito.when(rows.getLong(org.mockito.ArgumentMatchers.anyInt()))
                            .thenAnswer(read -> snapshot[(int) read.getArgument(0) - 1]);
                    return rows;
                });
                org.mockito.Mockito.when(control.execute(org.mockito.ArgumentMatchers.anyString())).thenAnswer(write -> {
                    writes++; controlOperations++; advanceControl();
                    if (failRestoration && writes == 2) throw new java.sql.SQLException("原恢复SET", "HY000", 3024);
                    String sql = write.getArgument(0);
                    var matcher = java.util.regex.Pattern.compile(
                            "SET SESSION max_execution_time=([0-9]+),tidb_dml_max_execution_time=([0-9]+)").matcher(sql);
                    if (!matcher.matches()) throw new AssertionError("测试没有登记此控制SQL");
                    caps[0] = Long.parseLong(matcher.group(1));
                    caps[1] = Long.parseLong(matcher.group(2));
                    if (controlOperations == failControlAt) throw new java.sql.SQLException("原SET可能已生效", "HY000", 3024);
                    return false;
                });
                return control;
            });
            org.mockito.Mockito.when(chain.preparedStatement_executeUpdate(statement)).thenAnswer(call -> {
                delegateCalls++;
                seen.add(new long[] {caps[0], caps[1], network.get(), querySeconds.get()});
                advance(businessElapsedMillis);
                if (businessFailure != null) throw businessFailure;
                return 1;
            });
        }
        private void advance(long millis) {
            remaining.addAndGet(-millis);
            nanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(millis));
        }
        private void advanceControl() {
            if (controlOperations == 3) advance(controlDelayMillis);
            if (controlOperations == 4 || controlOperations == 5) advance(restorationDelays[controlOperations - 4]);
        }
        int execute() throws java.sql.SQLException { return filter.preparedStatement_executeUpdate(chain, statement); }
        @Override public void close() { pool.close(); }
    }

    // ================================================================ 带时限的建角 / 夺权（mmorpg client-request-ordering.md §6.1）

    /** 调用方剩余的预算；测试里的单调时钟只在钩子里拨动，预算本身不会自己耗完。 */
    private static final Duration BUDGET = Duration.ofMillis(1500);

    private static PlayerRow freshRow(long playerId) {
        PlayerRow row = new PlayerRow();
        row.setPlayerId(playerId);
        row.setAccount(ACCOUNT);
        row.setZoneId(1);
        row.setClassId(1);
        row.setGender(1);
        return row;
    }

    /** 在真 Mapper 外包一层：每个方法执行完（语句已在事务里发出）之后，把方法名交给 {@code afterEach}。 */
    private PlayerMapper observed(java.util.function.Consumer<String> afterEach) {
        return (PlayerMapper) java.lang.reflect.Proxy.newProxyInstance(PlayerMapper.class.getClassLoader(),
                new Class<?>[] {PlayerMapper.class}, (proxy, method, args) -> {
                    Object result;
                    try {
                        result = method.invoke(mapper, args);
                    } catch (java.lang.reflect.InvocationTargetException e) {
                        throw e.getCause();
                    }
                    afterEach.accept(method.getName());
                    return result;
                });
    }

    /** 与 Config 里同一个事务管理器、同一个数据源，只把单调时钟换成可拨动的 {@code nanos}。 */
    private PlayerStore timedStore(PlayerMapper playerMapper, AtomicLong nanos) {
        return new PlayerStore(playerMapper, CLOCK::get, context.getBean(PlatformTransactionManager.class), nanos::get);
    }

    @Test
    void 带时限建角_插入已发出后调用方截止到点_回滚不提交_回TIMED_OUT_名字没被占() {
        AtomicLong nanos = new AtomicLong();
        PlayerStore timed = timedStore(observed(method -> {
            if (method.equals("insertPlayer")) {
                nanos.addAndGet(BUDGET.toNanos());
            }
        }), nanos);

        PlayerStore.CreateOutcome outcome = timed.createPlayerWithinCap(freshRow(4001), 5, List.of("超时甲"), BUDGET);

        assertThat(outcome).isEqualTo(new PlayerStore.CreateOutcome(PlayerStore.CreateStatus.TIMED_OUT, List.of()));
        assertThat(store.findPlayer(4001)).as("插入随事务回滚").isEmpty();
        assertThat(store.countPlayers(ACCOUNT)).isZero();
        assertThat(store.createPlayerWithinCap(freshRow(4002), 5, List.of("超时甲")).status())
                .as("名字与账号行锁都没留下").isEqualTo(PlayerStore.CreateStatus.CREATED);
    }

    @Test
    void 带时限建角与夺权_拿到连接时截止已到_一条语句都不发() {
        AtomicLong nanos = new AtomicLong();
        List<String> calls = new java.util.concurrent.CopyOnWriteArrayList<>();
        DataSourceTransactionManager slowBegin = new DataSourceTransactionManager(context.getBean(DataSource.class)) {
            @Override
            protected void doBegin(Object transaction, org.springframework.transaction.TransactionDefinition definition) {
                super.doBegin(transaction, definition);
                nanos.addAndGet(BUDGET.toNanos());   // 取连接耗完了预算（连接池最多等 3 s）
            }
        };
        PlayerStore timed = new PlayerStore(observed(calls::add), CLOCK::get, slowBegin, nanos::get);

        assertThat(timed.createPlayerWithinCap(freshRow(4003), 5, List.of("超时乙"), BUDGET).status())
                .isEqualTo(PlayerStore.CreateStatus.TIMED_OUT);
        assertThat(timed.claimOwnership(4003, BUDGET)).isEqualTo(new ClaimResult.TimedOut());
        assertThat(calls).as("不锁账号行、不碰 player 行").isEmpty();
        assertThat(store.countPlayers(ACCOUNT)).isZero();
    }

    @Test
    void 带时限建角_预算内照常提交() {
        PlayerStore timed = timedStore(observed(method -> { }), new AtomicLong());

        assertThat(timed.createPlayerWithinCap(freshRow(4004), 5, List.of("准时甲"), BUDGET).status())
                .isEqualTo(PlayerStore.CreateStatus.CREATED);
        assertThat(store.findPlayer(4004)).map(PlayerRow::getName).contains("准时甲");
    }

    @Test
    void 带时限夺权_夺权语句已发出后调用方截止到点_回滚_epoch不变_下一次夺权仍得第一代() {
        long p = newPlayer(4011, "超时丙");
        AtomicLong nanos = new AtomicLong();
        PlayerStore timed = timedStore(observed(method -> {
            if (method.equals("claimOwnerEpoch")) {
                nanos.addAndGet(BUDGET.toNanos());
            }
        }), nanos);

        assertThat(timed.claimOwnership(p, BUDGET)).isEqualTo(new ClaimResult.TimedOut());

        assertThat(store.findPlayer(p).orElseThrow().getOwnerEpoch()).as("epoch 自增随事务回滚").isZero();
        assertThat(store.claimOwnership(p)).isEqualTo(new ClaimResult.Claimed(1));
    }

    @Test
    void 带时限夺权_预算内照常夺权_仍被持有照常回Held_不存在回NotFound() {
        long p = newPlayer(4012, "准时乙");
        PlayerStore timed = timedStore(observed(method -> { }), new AtomicLong());

        assertThat(timed.claimOwnership(p, BUDGET)).isEqualTo(new ClaimResult.Claimed(1));
        assertThat(timed.claimOwnership(p, BUDGET)).isEqualTo(new ClaimResult.Held(1));
        assertThat(timed.claimOwnership(424243, BUDGET)).isEqualTo(new ClaimResult.NotFound());
    }

    @Test
    void 带时限建角_账号行锁被占超过时限_回TIMED_OUT不抛异常_什么也没写() throws Exception {
        assertTimedOutOnHeldLock(() -> mapper.lockAccount(ACCOUNT),
                () -> store.createPlayerWithinCap(freshRow(4021), 5, List.of("锁等甲"), Duration.ofSeconds(1)),
                new PlayerStore.CreateOutcome(PlayerStore.CreateStatus.TIMED_OUT, List.of()));
        assertThat(store.countPlayers(ACCOUNT)).isZero();
    }

    @Test
    void 带时限夺权_行锁被占超过时限_回TimedOut不抛异常_没有夺权() throws Exception {
        long p = newPlayer(4022, "锁等乙");
        assertTimedOutOnHeldLock(() -> mapper.selectOwnerForUpdate(p), () -> store.claimOwnership(p, Duration.ofSeconds(1)),
                new ClaimResult.TimedOut());
        assertThat(store.claimOwnership(p)).isEqualTo(new ClaimResult.Claimed(1));
    }

    /**
     * 同 {@link #assertTimesOutOnHeldLock}，但带时限的建角 / 夺权把语句超时折成结果：{@code call} 在事务时限（1 s）附近返回
     * {@code timedOut}，不抛异常。只在真 MySQL 上跑，理由同上。
     */
    private <T> void assertTimedOutOnHeldLock(Runnable lock, java.util.function.Supplier<T> call, T timedOut)
            throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(MYSQL_URL != null, "H2 的行锁等待不受查询超时约束，需要 -Dgame.it.mysql");
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CompletableFuture<Void> holder = holdRowLock(lock, locked, release, false);
        assertThat(locked.await(5, TimeUnit.SECONDS)).isTrue();
        long started = System.nanoTime();
        try {
            assertThat(call.get()).isEqualTo(timedOut);
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            assertThat(elapsedMs).as("由事务时限打断，而不是 innodb_lock_wait_timeout").isBetween(900L, 4_000L);
        } finally {
            release.countDown();
            holder.get(15, TimeUnit.SECONDS);
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("等待超时");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    // ================================================================ 审计发件箱：与存档同一事务

    private static AuditOutboxEntry flow(long playerId, long txId) {
        return new AuditOutboxEntry(AuditOutboxEntry.KIND_TRANSACTION, playerId, txId, new byte[] {1});
    }

    private List<Long> auditRecordIds() {
        return jdbc().queryForList("SELECT record_id FROM player_audit_outbox ORDER BY created_ms, record_id", Long.class);
    }

    @Test
    void 审计行随在线存盘一起提交_被围栏拒绝或整笔回滚时一行不留() {
        long p = newPlayer(2101, "出箱甲");
        store.claimOwnership(p);
        assertThat(store.saveStateHeld(save(p, 1, 2, 10), facing(0.5), List.of(flow(p, 11), flow(p, 12)))).isTrue();
        assertThat(auditRecordIds()).containsExactly(11L, 12L);
        assertThat(jdbc().queryForObject("SELECT created_ms FROM player_audit_outbox WHERE record_id = 11", Long.class))
                .isEqualTo(CLOCK.get());

        assertThat(store.saveStateHeld(save(p, 9, 2, 20), facing(0.6), List.of(flow(p, 13)))).as("旧代").isFalse();
        tx.executeWithoutResult(status -> {
            assertThat(store.saveStateHeld(save(p, 1, 2, 30), facing(0.7), List.of(flow(p, 14)))).isTrue();
            status.setRollbackOnly();
        });
        assertThat(auditRecordIds()).containsExactly(11L, 12L);
        assertThat(store.loadState(p)).isEqualTo(facing(0.5));
    }

    @Test
    void 最终登记带的审计行只写一次_重放认回原登记不再写() {
        long p = finalSavePlayer(2102, "出箱乙");
        List<AuditOutboxEntry> audit = List.of(flow(p, 21),
                new AuditOutboxEntry(AuditOutboxEntry.KIND_SNAPSHOT, p, 22, new byte[] {2}));
        for (int i = 0; i < 2; i++) {
            assertThat(store.registerFinalSave(save(p, 1, 2, 42.5), facing(0.9).toByteArray(), audit, FINAL_SOURCE, TX_TIMEOUT)
                    .status()).isEqualTo(FinalSaveStatus.ACCEPTED);
            CLOCK.addAndGet(1_000);
        }
        assertThat(auditRecordIds()).containsExactly(21L, 22L);
    }

    @Test
    void 交出提交才写审计行_没交出的一行不写() {
        long p = newPlayer(2103, "出箱丙");
        store.claimOwnership(p);
        long lease = CLOCK.get() + PlayerStore.OWNER_LEASE.toMillis();
        assertThat(store.handOffOwnership(save(p, 1, 5, 77.5), facing(3), List.of(flow(p, 31)), lease,
                CLOCK.get() + MARGIN_MS, TX_TIMEOUT, HandOffMode.HOLD)).isEqualTo(new HandOffResult.HandedOff(2));
        assertThat(store.handOffOwnership(save(p, 1, 5, 80), facing(4), List.of(flow(p, 32)), lease,
                CLOCK.get() + MARGIN_MS, TX_TIMEOUT, HandOffMode.HOLD)).isInstanceOf(HandOffResult.Fenced.class);
        assertThat(auditRecordIds()).containsExactly(31L);
    }

    @Test
    void 发件箱里还有谁的行_按片与种类各查各的_到上限就停() {
        long p = newPlayer(2104, "出箱丁");
        store.claimOwnership(p);
        assertThat(store.saveStateHeld(save(p, 1, 2, 10), facing(0.5), List.of(flow(p, 41), flow(p, 42)))).isTrue();
        int shard = AuditOutboxEntry.shardOf(p);

        assertThat(mapper.selectAuditOutboxPlayers(shard, AuditOutboxEntry.KIND_TRANSACTION, 100)).containsExactly(p, p);
        assertThat(mapper.selectAuditOutboxPlayers(shard, AuditOutboxEntry.KIND_TRANSACTION, 1)).containsExactly(p);
        assertThat(mapper.selectAuditOutboxPlayers(shard, AuditOutboxEntry.KIND_SNAPSHOT, 100)).isEmpty();
        assertThat(mapper.selectAuditOutboxPlayers((shard + 1) % InboxShards.SHARD_COUNT, AuditOutboxEntry.KIND_TRANSACTION, 100))
                .isEmpty();
    }

    /** 与生产相同的装配要素：建表脚本、Mapper、列名下划线转驼峰、Spring 事务（@Transactional 经代理生效）。 */
    @Configuration(proxyBeanMethods = false)
    @EnableTransactionManagement
    static class Config implements org.springframework.beans.factory.DisposableBean {
        private AuthoritySqlFixture fixture;
        private DruidDataSource normalPool;
        private JdbcDataSource memory;
        private PlayerTradeStoreTest.H2Authority h2Authority;
        @Override public void destroy() throws Exception {
            // 配置实例拥有本用例夹具；不跨用例排空全局队列，失败初始化亦由Spring销毁已创建单例。
            if(normalPool!=null)normalPool.close();
            if(fixture!=null)fixture.close();
            if(h2Authority!=null)h2Authority.seal();
            if(memory!=null)new JdbcTemplate(memory).execute("SHUTDOWN");
        }

        @Bean
        DataSource dataSource() throws Exception {
            if(REQUIRE_TIDB&&MYSQL_URL==null)throw new IllegalStateException("强TiDB回归缺显式测试端点");
            if(MYSQL_URL!=null){
                fixture=AuthoritySqlFixture.prepare(AuthoritySqlFixture.Options.fromEnvironment(MYSQL_URL,
                        System.getProperty("game.it.mysql.user","root"),System.getenv().getOrDefault("GAME_MYSQL_PASSWORD",""),
                        "game_player",!REQUIRE_TIDB),(connection,principal)->{
                    new ResourceDatabasePopulator(new ClassPathResource("db/game-player-schema.sql"),
                            new ClassPathResource("db/role-pending-fence-fixture.sql")).populate(connection);
                });
                var pool=new DruidDataSource();normalPool=pool;
                try{
                    pool.setUrl(fixture.jdbcUrl("?useSSL=false&allowPublicKeyRetrieval=true&connectTimeout=3000&socketTimeout=10000&sessionVariables=transaction_isolation='READ-COMMITTED'"));
                    pool.setUsername(fixture.normalUser());pool.setPassword(fixture.normalPassword());
                    pool.setMaxActive(12);pool.setMaxWait(1000);
                    pool.setDefaultTransactionIsolation(java.sql.Connection.TRANSACTION_READ_COMMITTED);
                    AuthorityDataSourcePolicy.protectDruid(pool,fixture.writerBoot(),REQUIRE_TIDB);
                    try(var connection=pool.getConnection()){StrongTiDbConnectionPolicy.verify(connection,REQUIRE_TIDB);}
                    return pool;
                }catch(Exception|Error failure){pool.close();try{fixture.close();}catch(Exception cleanup){failure.addSuppressed(cleanup);}throw failure;}
            }
            var h2=new JdbcDataSource();h2.setUser("sa");h2.setPassword("");memory=h2;
            h2.setURL("jdbc:h2:mem:game_it_"+UUID.randomUUID()+";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000");
            new ResourceDatabasePopulator(new ClassPathResource("db/game-route-authority-schema.sql"),new ClassPathResource("db/game-player-schema.sql"),
                    new ClassPathResource("db/role-pending-fence-fixture.sql")).execute(h2);
            try(var connection=h2.getConnection();var statement=connection.createStatement();var identity=statement.executeQuery("SELECT CURRENT_USER()")){
                if(!identity.next())throw new java.sql.SQLException("H2 schema主体缺失");
                com.game.common.player.RouteAuthorityInitializer.initialize(connection,UUID.randomUUID().toString(),identity.getString(1));
            }
            h2Authority=new PlayerTradeStoreTest.H2Authority(h2);
            return h2Authority.normalSource();
        }

        @Bean
        SqlSessionFactory sqlSessionFactory(DataSource dataSource) throws Exception {
            SqlSessionFactoryBean factory = new SqlSessionFactoryBean();
            factory.setDataSource(dataSource);
            org.apache.ibatis.session.Configuration configuration = new org.apache.ibatis.session.Configuration();
            configuration.setMapUnderscoreToCamelCase(true);
            factory.setConfiguration(configuration);
            return factory.getObject();
        }

        @Bean
        MapperFactoryBean<PlayerMapper> playerMapper(SqlSessionFactory sqlSessionFactory) {
            MapperFactoryBean<PlayerMapper> bean = new MapperFactoryBean<>(PlayerMapper.class);
            bean.setSqlSessionFactory(sqlSessionFactory);
            return bean;
        }

        @Bean
        PlatformTransactionManager transactionManager(DataSource dataSource) {
            return new DataSourceTransactionManager(dataSource);
        }

        @Bean
        PlayerStore playerStore(PlayerMapper playerMapper, PlatformTransactionManager transactionManager) {
            return new PlayerStore(playerMapper, CLOCK::get, transactionManager);
        }
    }
}
