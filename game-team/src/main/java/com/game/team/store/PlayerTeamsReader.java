package com.game.team.store;

import com.game.api.proto.PlayerTeam;
import com.game.common.deadline.Deadline;
import com.game.discovery.sql.AuthorityJdbc;
import com.game.team.proto.TeamRecord;
import com.game.team.rules.TeamRules;
import com.google.protobuf.InvalidProtocolBufferException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;

/**
 * 一次读一批玩家此刻各自的队伍（同 mmorpg {@code go/match/internal/authority/jianghu_duel.go} 的 TeamsOfPlayers）。只读、不加锁：帮会拿它定帮战的
 * 参战名单，真开战时撮合还会逐人再核。
 */
public final class PlayerTeamsReader {

    static final int MAX_PLAYERS = 64;

    private final AuthorityJdbc sql;

    public PlayerTeamsReader(DataSource source) {
        this.sql = new AuthorityJdbc(source);
    }

    /**
     * 没有队伍的人不在结果里。
     *
     * @throws IllegalArgumentException 一个人都没给、超过 {@link #MAX_PLAYERS} 个，或含 0
     * @throws SQLException             读不出来，或队伍原件损坏；不当成「没有队伍」
     */
    public Map<Long, PlayerTeam> read(List<Long> playerIds, Deadline budget) throws SQLException {
        if (playerIds.isEmpty() || playerIds.size() > MAX_PLAYERS || playerIds.contains(0L)) {
            throw new IllegalArgumentException("player teams need 1 to " + MAX_PLAYERS + " non-zero player ids, got " + playerIds.size());
        }
        List<Map.Entry<Long, PlayerTeam>> rows = sql.read(budget, c -> c.list(
                "SELECT m.player_id,t.record_proto FROM team_member_authority m JOIN team_authority t ON t.team_id=m.team_id WHERE m.player_id IN ("
                        + String.join(",", Collections.nCopies(playerIds.size(), "?")) + ") AND t.tombstone=0",
                row -> Map.entry(AuthorityJdbc.u64(row, 1), teamOf(row)), playerIds.stream().map(id -> AuthorityJdbc.u64(id)).toArray()));
        Map<Long, PlayerTeam> teams = new HashMap<>();
        rows.forEach(row -> teams.put(row.getKey(), row.getValue()));
        return teams;
    }

    private static PlayerTeam teamOf(ResultSet row) throws SQLException {
        try {
            TeamRecord record = TeamRecord.parseFrom(row.getBytes(2));
            return PlayerTeam.newBuilder().setLeaderId(record.getLeaderId()).addAllMemberIds(TeamRules.memberIds(record)).build();
        } catch (InvalidProtocolBufferException e) {
            throw new SQLException("stored team record is unreadable", e);
        }
    }
}
