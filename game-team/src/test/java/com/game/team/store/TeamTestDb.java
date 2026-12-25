package com.game.team.store;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.api.proto.SessionContext;
import com.game.common.deadline.Deadline;
import com.game.common.player.RouteAuthorityInitializer;
import com.game.common.sql.AuthorityDataSource;
import com.game.common.sql.WriterAuthority;
import com.game.discovery.sql.AuthorityJdbc;
import com.game.proto.team.CreateTeamRequest;
import com.game.proto.team.InviteToTeamRequest;
import com.game.proto.team.RespondInviteRequest;
import com.game.team.rules.Op;
import com.game.team.rules.RuleConfig;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import javax.sql.DataSource;
import org.h2.jdbcx.JdbcDataSource;
import org.mockito.Mockito;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.support.EncodedResource;
import org.springframework.jdbc.datasource.init.ScriptUtils;

/**
 * 组队用例共用的内存库：组队自己的表按生产建表语句建，另有本服务借读的角色、匹配、观战与帮会几张表；路由元数据与全区策略已写好。
 * 玩家号、队伍号用小号：借读的几张表在 H2 里是有符号列。
 */
public final class TeamTestDb {

    /** 与 {@code createDb(0)} 写进库里的全区策略一致：不跨区、评分差不限。 */
    public static final RuleConfig RULES = new RuleConfig(false, 0);

    /**
     * @param raw    直连：用例造数和断言用
     * @param normal 业务代码用的受管连接
     */
    public record TestDb(JdbcDataSource raw, DataSource normal) {

        public int update(String sql, Object... args) {
            try (Connection c = raw.getConnection(); PreparedStatement s = c.prepareStatement(sql)) {
                for (int i = 0; i < args.length; i++) {
                    s.setObject(i + 1, args[i]);
                }
                return s.executeUpdate();
            } catch (SQLException e) {
                throw new AssertionError(sql, e);
            }
        }
    }

    private TeamTestDb() {
    }

    public static String h2Ddl(String ddl) {
        return ddl.replace(" bigint unsigned ", " NUMERIC(20) ").replace(" int unsigned ", " BIGINT ")
                .replaceAll(" CHARACTER SET [^ ]+ COLLATE [^ ]+", "")
                .replaceAll("\\) ENGINE=InnoDB[^\\n]*;\\s*$", ");");
    }

    private static void initRouteAuthority(Connection c, String principal) throws Exception {
        String sql;
        try (var input = new ClassPathResource("db/game-route-authority-schema.sql").getInputStream()) {
            sql = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
        sql = sql.replaceAll("(?i)ENGINE\\s*=\\s*InnoDB[^;]*", "");
        ScriptUtils.executeSqlScript(c, new EncodedResource(new ByteArrayResource(sql.getBytes(StandardCharsets.UTF_8))));
        RouteAuthorityInitializer.initialize(c, UUID.randomUUID().toString(), principal);
    }

    private static DataSource wrapAuthority(String url) throws Exception {
        byte[] instance = ByteBuffer.allocate(16)
                .putLong(UUID.randomUUID().getMostSignificantBits())
                .putLong(UUID.randomUUID().getLeastSignificantBits()).array();
        WriterAuthority boot = Mockito.mock(WriterAuthority.class, inv -> {
            String name = inv.getMethod().getName();
            if ("begin".equals(name)) {
                ((Connection) inv.getArgument(0)).setAutoCommit(false);
                return null;
            }
            if ("verifyPhysical".equals(name) || "seal".equals(name)) return null;
            if ("isSealed".equals(name)) return false;
            if ("instanceId".equals(name)) return instance.clone();
            return Mockito.RETURNS_DEFAULTS.answer(inv);
        });
        Properties creds = new Properties();
        creds.setProperty("user", "sa");
        creds.setProperty("password", "");
        return new AuthorityDataSource(url, creds, boot, false, List.of());
    }

    public static TestDb createDb(int pvpRatingGapMax) throws Exception {
        String url = "jdbc:h2:mem:team_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL(url);
        ds.setUser("sa");
        try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
            String principal;
            try (var rs = s.executeQuery("SELECT CURRENT_USER()")) {
                rs.next();
                principal = rs.getString(1);
            }
            for (var table : TeamTables.registry().tables()) {
                s.execute(h2Ddl(table.createTableSql()));
            }
            s.execute("CREATE DOMAIN UNSIGNED AS BIGINT");
            s.execute("CREATE TABLE player(player_id BIGINT PRIMARY KEY,account VARCHAR(191) NOT NULL,owner_revision BIGINT NOT NULL,trade_listing_id BIGINT NOT NULL DEFAULT 0,zone_id INT NOT NULL DEFAULT 1)");
            s.execute("CREATE TABLE match_rating(player_id BIGINT PRIMARY KEY,rating_centi BIGINT NOT NULL,games BIGINT NOT NULL DEFAULT 0,updated_at_ms BIGINT NOT NULL DEFAULT 0)");
            s.execute("CREATE TABLE match_ranked_season(season_id BIGINT PRIMARY KEY,state INT,end_ms BIGINT)");
            s.execute("CREATE TABLE match_global_ticket(player_id BIGINT PRIMARY KEY,state INT)");
            s.execute("CREATE TABLE match_global_watching(player_id BIGINT PRIMARY KEY,operation_id VARCHAR(36),owner_account VARCHAR(191),owner_revision BIGINT,state INT,add_request BLOB)");
            s.execute("CREATE TABLE match_global_watch_head(player_id BIGINT PRIMARY KEY,request_id VARCHAR(36))");
            s.execute("CREATE TABLE match_global_watch_request(player_id BIGINT,request_id VARCHAR(36),owner_account VARCHAR(191),owner_revision BIGINT,cancelled INT,original_add BLOB,PRIMARY KEY(player_id,request_id))");
            s.execute("CREATE TABLE match_global_direct_intent(kind INT,owner_id BIGINT,request_high NUMERIC(20),request_low NUMERIC(20),payload BLOB,battle_id BIGINT,cancelled INT,owner_account VARCHAR(191),owner_revision BIGINT,PRIMARY KEY(kind,owner_id,request_high,request_low))");
            s.execute("CREATE TABLE match_global_queue_unit(unit_id VARCHAR(80) PRIMARY KEY,state INT,mode INT,config_id INT,target_size INT,enqueued_ms BIGINT,launch_original BLOB,team_id BIGINT,battle_id BIGINT,end_reason INT,ended_by BIGINT)");
            s.execute("CREATE TABLE match_global_formation(battle_id BIGINT PRIMARY KEY,state INT)");
            s.execute("CREATE TABLE guild_trial_launch_role(player_id BIGINT,request_id BIGINT,state INT)");
            s.execute("CREATE TABLE guild_trial_launch(request_id BIGINT PRIMARY KEY,state INT)");
            s.execute("CREATE TABLE guild_activity_slot(player_id BIGINT PRIMARY KEY,lobby_id BIGINT,expires_ms BIGINT)");
            s.execute("CREATE TABLE guild_trial_lobby(lobby_id BIGINT PRIMARY KEY,state INT,view_proto BLOB,guild_id BIGINT,activity_id INT)");
            initRouteAuthority(c, principal);
        }
        TeamTables.ensurePolicy(ds, false, pvpRatingGapMax);
        return new TestDb(ds, wrapAuthority(url));
    }

    public static SessionContext actor(long pid) {
        return SessionContext.newBuilder().setPlayerId(pid).setAccount("acc-" + pid).setOwnerRevision(1).build();
    }

    /** 在 1 区建这些角色，归属与 {@link #actor} 一致。 */
    public static void seedPlayers(JdbcDataSource ds, long... pids) throws SQLException {
        try (Connection c = ds.getConnection();
             var ps = c.prepareStatement("INSERT INTO player(player_id,account,owner_revision,trade_listing_id,zone_id) VALUES(?,?,1,0,1)")) {
            for (long pid : pids) {
                ps.setLong(1, pid);
                ps.setString(2, "acc-" + pid);
                ps.executeUpdate();
            }
        }
    }

    public static TeamStore createParty(DataSource ds, long teamId, RuleConfig cfg, long... members) {
        return createParty(new TeamStore(ds, RuleConfig.DEFAULT::zones), teamId, cfg, members);
    }

    public static TeamStore createParty(TeamStore base, long teamId, RuleConfig cfg, long... members) {
        Deadline d = Deadline.after(5000);
        long leader = members[0];
        var createReq = CreateTeamRequest.newBuilder().setRequestId(UUID.randomUUID().toString()).build();
        assertThat(base.forActor(actor(leader), "CreateTeam", createReq)
                .mutate(Bind.create(leader, teamId), Op.create(leader, teamId, 1), SessionLoader.NONE, cfg, d).outcome())
                .isEqualTo(Outcome.COMMITTED);
        for (int i = 1; i < members.length; i++) {
            long target = members[i];
            var invReq = InviteToTeamRequest.newBuilder()
                    .setExpectedTeamId(teamId).setTargetPlayerId(target).setRequestId(UUID.randomUUID().toString()).build();
            assertThat(base.forActor(actor(leader), "InviteToTeam", invReq)
                    .mutate(Bind.caller(leader, teamId), Op.invite(leader, target, 1), SessionLoader.NONE, cfg, d).outcome())
                    .isEqualTo(Outcome.COMMITTED);
            var accReq = RespondInviteRequest.newBuilder()
                    .setTeamId(teamId).setAccept(true).setRequestId(UUID.randomUUID().toString()).build();
            assertThat(base.forActor(actor(target), "RespondInvite", accReq)
                    .mutate(Bind.target(target, teamId), Op.respondInvite(target, true), SessionLoader.NONE, cfg, d).outcome())
                    .isEqualTo(Outcome.COMMITTED);
        }
        return base;
    }

    /**
     * 匹配已落库的终局：组队只凭它清开战锁。
     *
     * @param request 建票时带过去的原请求字节
     * @param state   4 = 已建房，5 = 已中止
     */
    public static void endFormation(TestDb db, SessionContext caller, String requestId, byte[] request, long battleId, int state) {
        UUID id = UUID.fromString(requestId);
        db.update("INSERT INTO match_global_direct_intent(kind,owner_id,request_high,request_low,payload,battle_id,cancelled,owner_account,owner_revision)"
                        + " VALUES(1,?,?,?,?,?,0,?,?)",
                caller.getPlayerId(), AuthorityJdbc.u64(id.getMostSignificantBits()), AuthorityJdbc.u64(id.getLeastSignificantBits()),
                request, battleId, caller.getAccount(), caller.getOwnerRevision());
        db.update("INSERT INTO match_global_formation(battle_id,state) VALUES(?,?)", battleId, state);
    }
}
