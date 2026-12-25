package com.game.data.ops;

import com.game.common.zone.MergedZoneResolver;
import com.game.gateway.store.GatewayStore;
import com.game.gateway.store.ZoneManualStatus;
import com.game.gateway.store.ZoneRow;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 整区作业（回档、维护前快照）的区范围。合服只写一行映射，角色一直记在原来的区名下（{@code player.zone_id}）、人却在最终区里玩，
 * 所以「全服有哪些区」和「区停了没有」都不能只看区服目录。
 */
public final class ZoneScope {

    private static final int READ_TIMEOUT_SECONDS = 3;

    private final GatewayStore directory;
    private final JdbcTemplate sql;

    public ZoneScope(GatewayStore directory, JdbcTemplate sql) {
        this.directory = directory;
        this.sql = sql;
    }

    /** 区服目录的全部行。 */
    public List<ZoneRow> directory() {
        return directory.zones();
    }

    /** 全服：目录里的每个区，加上已经合走的区（下线之后目录里可能已经删了它，角色还记在它名下）。无符号升序。目录是空的回 404。 */
    public List<Integer> all() {
        Set<Integer> zones = new TreeSet<>(Integer::compareUnsigned);
        for (ZoneRow row : directory.zones()) {
            zones.add(row.zoneId());
        }
        if (zones.isEmpty()) {
            throw new OpsException(HttpStatus.NOT_FOUND, OpsException.ZONE_NOT_FOUND, "区服目录是空的");
        }
        zones.addAll(mergedZones().rawMappings().keySet());
        return List.copyOf(zones);
    }

    /**
     * 这些区都要停着（MAINTENANCE / CLOSED），否则 409 {@code zone_open}。合走的区连同它的最终区一起看：人都在那边玩；
     * 它自己那一行已经从目录里删掉的，只看最终区。目录里没有的区回 404。
     */
    public void requireStopped(Collection<Integer> zones) {
        Map<Integer, ZoneRow> rows = new HashMap<>();
        for (ZoneRow row : directory.zones()) {
            rows.put(row.zoneId(), row);
        }
        MergedZoneResolver merged = mergedZones();
        Set<Long> open = new LinkedHashSet<>();
        for (int zone : zones) {
            int playedIn = merged.resolveFinalZone(zone);
            if (!rows.containsKey(playedIn)) {
                throw new OpsException(HttpStatus.NOT_FOUND, OpsException.ZONE_NOT_FOUND,
                        "区服目录里没有区 " + Integer.toUnsignedString(playedIn));
            }
            for (int each : List.of(zone, playedIn)) {
                ZoneRow row = rows.get(each);
                if (row != null && row.status() != ZoneManualStatus.MAINTENANCE && row.status() != ZoneManualStatus.CLOSED) {
                    open.add(Integer.toUnsignedLong(each));
                }
            }
        }
        if (!open.isEmpty()) {
            throw new OpsException(HttpStatus.CONFLICT, OpsException.ZONE_OPEN,
                    "整区回档要求区服先进维护态（MAINTENANCE / CLOSED）", Map.of("openZones", open), null);
        }
    }

    private MergedZoneResolver mergedZones() {
        return sql.execute((ConnectionCallback<MergedZoneResolver>) connection ->
                MergedZoneResolver.read(connection, READ_TIMEOUT_SECONDS));
    }
}
