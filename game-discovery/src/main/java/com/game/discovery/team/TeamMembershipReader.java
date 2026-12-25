package com.game.discovery.team;

import com.game.common.deadline.Deadline;
import com.game.common.player.PlayerRouteAuthority;
import com.game.discovery.proto.TeamInfo;
import com.game.discovery.sql.AuthorityJdbc;
import com.google.protobuf.InvalidProtocolBufferException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import javax.sql.DataSource;

/**
 * 读一个玩家此刻的组队成员关系：从 SQL 的一次快照读永久成员关系与队伍投影。JDBC 由有界的存储执行器承载，不阻塞调用线程；场景回调须自行投递回
 * 逻辑线程，并核对进场实例与成员 epoch。scene 的 TeamId 只是 AOI 排序提示，不是权限或玩法裁决的权威（4.3b）。
 *
 * <p>成员关系与队伍原件对不上（队伍已解散、没有投影、投影里没有这名成员）是数据损坏：返回的 future 异常完成，不降级成「无队」，
 * 调用方按读失败 fail-closed。
 */
public final class TeamMembershipReader {

    private static final long READ_BUDGET_MS = 3_000;

    private final AuthorityJdbc authority;
    private final Executor executor;

    public TeamMembershipReader(DataSource source, Executor executor) {
        this.authority = new AuthorityJdbc(source);
        this.executor = Objects.requireNonNull(executor);
    }

    /** 读 {@code playerId} 此刻的成员关系。存储故障 / 超时 / 执行器已满 / 数据损坏时异常完成（从不同步抛出）。 */
    public CompletableFuture<TeamMembership> readAsync(long playerId) {
        try {
            return CompletableFuture.supplyAsync(() -> read(playerId), executor);
        } catch (RuntimeException rejected) {
            return CompletableFuture.failedFuture(rejected);
        }
    }

    private TeamMembership read(long playerId) {
        try {
            return authority.snapshot(Deadline.after(READ_BUDGET_MS), sql -> {
                PlayerRouteAuthority.lock(sql.connection(), List.of(playerId), 3);
                TeamMembership found = sql.one("SELECT m.team_id,m.epoch,t.tombstone,t.projection_proto FROM team_member_authority m "
                        + "LEFT JOIN team_authority t ON t.team_id=m.team_id WHERE m.player_id=?", row -> membership(playerId, row),
                        AuthorityJdbc.u64(playerId));
                return found == null ? TeamMembership.KEY_MISSING : found;
            });
        } catch (SQLException failure) {
            throw new CompletionException(failure);
        }
    }

    private static TeamMembership membership(long playerId, ResultSet row) throws SQLException {
        long team = row.getLong(1);
        long epoch = row.getLong(2);
        if (team == 0) {
            return new TeamMembership(0, epoch, false, null);
        }
        byte[] raw = row.getBytes(4);
        if (row.getObject(3) == null || row.getBoolean(3) || raw == null || raw.length == 0) {
            throw new SQLException("team member row points at a missing or disbanded team");
        }
        TeamInfo info;
        try {
            info = TeamInfo.parseFrom(raw);
        } catch (InvalidProtocolBufferException invalid) {
            throw new SQLException("team projection cannot be parsed", invalid);
        }
        if (info.getTeamId() != team || !info.getMembersList().contains(playerId)) {
            throw new SQLException("team projection does not contain this member");
        }
        return new TeamMembership(team, epoch, false, info);
    }
}
