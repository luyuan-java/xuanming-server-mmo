package com.game.data.admin;

import com.game.data.DataProperties;
import com.game.data.ops.OpsException;
import com.game.data.ops.OpsRequests;
import com.game.data.ops.OrphanPlayerDetacher;
import com.game.data.snapshot.SnapshotDiffService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 运维：玩家维度的接口（data-ops-spec §3.6，L958 孤儿角色摘除）。鉴权见 {@link AdminAuthFilter}。
 */
@RestController
public class PlayerOpsAdminController {

    public static final String PATH = "/admin/players";

    public record DetachOrphanBody(String reason, OpsRequests.Approval approval) {}

    private final SnapshotDiffService diff;
    private final OrphanPlayerDetacher orphans;
    private final DataProperties props;

    public PlayerOpsAdminController(SnapshotDiffService diff, OrphanPlayerDetacher orphans, DataProperties props) {
        this.diff = diff;
        this.orphans = orphans;
        this.props = props;
    }

    /**
     * 某玩家的一份快照与已落盘当前状态的结构化差异。{@code snapshot}（快照号）与 {@code atMs}（取该时刻之前最近的一份，
     * 不含安全快照）二选一。
     */
    @GetMapping(PATH + "/{player}/snapshot-diff")
    public Map<String, Object> snapshotDiff(@PathVariable("player") String player,
                                            @RequestParam(name = "snapshot", required = false) String snapshot,
                                            @RequestParam(name = "atMs", required = false) Long atMs) {
        return diff.diff(OpsRequests.u64("player", player),
                snapshot == null ? null : OpsRequests.u64("snapshot", snapshot), atMs);
    }

    /** 摘除无写权行/无存档行的离线孤儿角色（经 {@link AdminAuthFilter} 鉴权，另要双人复核：删掉的行撤不回）。 */
    @PostMapping(PATH + "/{player}/detach-orphan")
    public Map<String, Object> detachOrphan(@PathVariable("player") String player,
                                            @RequestBody(required = false) DetachOrphanBody body,
                                            HttpServletRequest request) {
        String operator = AdminAuthFilter.operator(request.getHeader(AdminAuthFilter.OPERATOR_HEADER));
        DualControl.require("detach_orphan", player, body == null ? null : body.approval(), operator, null);
        if (!props.ops().enabled()) {
            throw new OpsException(HttpStatus.SERVICE_UNAVAILABLE, OpsException.OPS_DISABLED,
                    "ops writes are disabled (game.data.ops.enabled=false)");
        }
        String reason = OpsRequests.reason(body.reason());
        return orphans.detach(OpsRequests.u64("player", player), operator, reason);
    }
}
