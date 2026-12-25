package com.game.data.admin;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.game.data.DataProperties;
import com.game.data.ops.OrphanPlayerDetacher;
import com.game.data.query.TransactionLogQueryService;
import com.game.data.recall.RecallService;
import com.game.data.snapshot.SnapshotAdminService;
import com.game.data.snapshot.SnapshotAdminService.CreateRequest;
import com.game.data.snapshot.SnapshotAdminService.Created;
import com.game.data.snapshot.SnapshotDiffService;
import com.game.data.store.TransactionLogEntry;
import com.game.data.store.TransactionLogMapper;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** 批次 7.2a 新接口的参数绑定与结果码（服务层用替身；SQL 与业务规则在各自的 *SqlTest 里）。 */
class OpsAdminControllersTest {

    private final SnapshotAdminService snapshots = mock(SnapshotAdminService.class);
    private final SnapshotDiffService diff = mock(SnapshotDiffService.class);
    private final OrphanPlayerDetacher orphans = mock(OrphanPlayerDetacher.class);
    private final RecallService recalls = mock(RecallService.class);
    private final TransactionLogMapper txlog = mock(TransactionLogMapper.class);
    private final MockMvc mvc = mvc(true);

    private MockMvc mvc(boolean opsEnabled) {
        DataProperties props = new Binder(new MapConfigurationPropertySource(Map.of("game.data.ops.enabled",
                Boolean.toString(opsEnabled)))).bindOrCreate("game.data", DataProperties.class);
        return MockMvcBuilders.standaloneSetup(new SnapshotAdminController(snapshots),
                        new PlayerOpsAdminController(diff, orphans, props),
                        new ItemAdminController(new TransactionLogQueryService(txlog, Duration.ofDays(7))),
                        new RecallAdminController(recalls))
                .setControllerAdvice(new OpsErrorAdvice()).build();
    }

    @Test
    void 手工快照_必带幂等键与原因_原因缺省GM_MANUAL_操作人取请求头() throws Exception {
        when(snapshots.create(any(), anyString(), anyString())).thenReturn(new Created(Map.of("snapshotId", "9"), false));
        String body = "{\"player\":\"1001\",\"note\":\"事件:补偿\",\"reason\":\"客诉\"}";

        mvc.perform(post("/admin/player-snapshots").contentType(MediaType.APPLICATION_JSON).content(body)
                        .header(AdminAuthFilter.OPERATOR_HEADER, "ops"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("invalid_request"));
        mvc.perform(post("/admin/player-snapshots").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"player\":\"1001\"}").header("Idempotency-Key", "k1")
                        .header(AdminAuthFilter.OPERATOR_HEADER, "ops"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/admin/player-snapshots").contentType(MediaType.APPLICATION_JSON).content(body)
                        .header("Idempotency-Key", "bad key").header(AdminAuthFilter.OPERATOR_HEADER, "ops"))
                .andExpect(status().isBadRequest());
        verify(snapshots, never()).create(any(), any(), any());

        mvc.perform(post("/admin/player-snapshots").contentType(MediaType.APPLICATION_JSON).content(body)
                        .header("Idempotency-Key", "k1").header(AdminAuthFilter.OPERATOR_HEADER, "ops"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.snapshotId").value("9"));
        verify(snapshots).create(new CreateRequest(1001, 6, "事件:补偿", "客诉"), "ops", "k1");
    }

    @Test
    void 快照详情与差异的参数() throws Exception {
        when(snapshots.detail(-1L, true)).thenReturn(Map.of("snapshotId", "18446744073709551615"));
        when(diff.diff(eq(1001L), eq(5L), eq(null))).thenReturn(Map.of("a", 1));
        when(diff.diff(eq(1001L), eq(null), eq(300L))).thenReturn(Map.of("b", 2));

        mvc.perform(get("/admin/player-snapshots/18446744073709551615").param("includeState", "true"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.snapshotId").value("18446744073709551615"));
        mvc.perform(get("/admin/players/1001/snapshot-diff").param("snapshot", "5")).andExpect(jsonPath("$.a").value(1));
        mvc.perform(get("/admin/players/1001/snapshot-diff").param("atMs", "300")).andExpect(jsonPath("$.b").value(2));
        mvc.perform(get("/admin/players/x/snapshot-diff").param("atMs", "300")).andExpect(status().isBadRequest());
    }

    private static TransactionLogEntry hop(long txId, long timeMs, long from, long to, int reason, int qty) {
        TransactionLogEntry e = new TransactionLogEntry();
        e.setTxId(txId);
        e.setTimeMs(timeMs);
        e.setFromPlayer(from);
        e.setToPlayer(to);
        e.setReason(reason);
        e.setKind(2);
        e.setItemUuid(77);
        e.setItemQuantity(qty);
        return e;
    }

    @Test
    void 物品追溯_末跳提示_获得为持有_销毁数量0为合并_交出去没人接为在途_还有下一页时不给提示() throws Exception {
        when(txlog.query(any())).thenReturn(List.of(hop(1, 100, 0, 7, 8, 1), hop(2, 200, 7, 8, 1, 1)));
        mvc.perform(get("/admin/items/77/trace")).andExpect(status().isOk())
                .andExpect(jsonPath("$.hops.length()").value(2))
                .andExpect(jsonPath("$.hint").value("HELD_BY"))
                .andExpect(jsonPath("$.holder").value("8"))
                .andExpect(jsonPath("$.nextCursor").doesNotExist());

        when(txlog.query(any())).thenReturn(List.of(hop(1, 100, 0, 7, 8, 1), hop(3, 300, 7, 0, 13, 0)));
        mvc.perform(get("/admin/items/77/trace")).andExpect(jsonPath("$.hint").value("MERGED"));

        when(txlog.query(any())).thenReturn(List.of(hop(1, 100, 0, 7, 8, 1), hop(3, 300, 7, 0, 10, 1)));
        mvc.perform(get("/admin/items/77/trace")).andExpect(jsonPath("$.hint").value("DESTROYED"));

        // 挂上拍卖行：从卖家背包扣掉、还没人接，不是销毁
        when(txlog.query(any())).thenReturn(List.of(hop(1, 100, 0, 7, 8, 1), hop(3, 300, 7, 0, 3, 1)));
        mvc.perform(get("/admin/items/77/trace")).andExpect(jsonPath("$.hint").value("IN_TRANSFER"))
                .andExpect(jsonPath("$.holder").doesNotExist());

        when(txlog.query(any())).thenReturn(List.of(hop(1, 100, 0, 7, 8, 1), hop(2, 200, 7, 8, 1, 1)));
        mvc.perform(get("/admin/items/77/trace").param("limit", "1"))
                .andExpect(jsonPath("$.nextCursor").value("100:1"))
                .andExpect(jsonPath("$.hint").doesNotExist());
        mvc.perform(get("/admin/items/0/trace")).andExpect(status().isBadRequest());
    }

    @Test
    void 回收_预览回200_执行回202_操作人与幂等键取请求头() throws Exception {
        String base = "\"kind\":\"currency\",\"currencyType\":0,\"sinceMs\":0,\"untilMs\":1000,\"players\":[\"7\"]";
        when(recalls.handle(any(), eq("ops"), eq(null))).thenReturn(Map.of("dryRun", true));
        when(recalls.handle(any(), eq("ops"), eq("101"))).thenReturn(Map.of("jobId", "9"));

        mvc.perform(post("/admin/recalls").contentType(MediaType.APPLICATION_JSON).content("{" + base + "}")
                        .header(AdminAuthFilter.OPERATOR_HEADER, "ops"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.dryRun").value(true));
        verify(recalls).handle(new RecallService.Body(List.of("7"), "currency", 0L, null, 0L, 1000L, null, null, null, null,
                null, null, null), "ops", null);
        // 预览不要求批准记录；带了就照样核两个人，只是单号不用等于幂等键
        mvc.perform(post("/admin/recalls").contentType(MediaType.APPLICATION_JSON)
                        .content("{" + base + "," + approval("5", "ops", "ops") + "}").header(AdminAuthFilter.OPERATOR_HEADER, "ops"))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("approval_rejected"));
        mvc.perform(post("/admin/recalls").contentType(MediaType.APPLICATION_JSON)
                        .content("{" + base + "," + approval("5", "ops", "lead") + "}").header(AdminAuthFilter.OPERATOR_HEADER, "ops"))
                .andExpect(status().isOk());

        mvc.perform(post("/admin/recalls").contentType(MediaType.APPLICATION_JSON)
                        .content("{" + base + ",\"dryRun\":false,\"planDigest\":\"d\"," + approval("101", "ops", "lead") + "}")
                        .header("Idempotency-Key", "101").header(AdminAuthFilter.OPERATOR_HEADER, "ops"))
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.jobId").value("9"));
    }

    @Test
    void 摘孤儿角色_原因必填_操作人取请求头() throws Exception {
        when(orphans.detach(1001L, "ops", "r")).thenReturn(Map.of("detached", true));

        mvc.perform(post("/admin/players/1001/detach-orphan").contentType(MediaType.APPLICATION_JSON)
                        .content("{" + approval("101", "ops", "lead") + "}").header(AdminAuthFilter.OPERATOR_HEADER, "ops"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("invalid_request"));
        mvc.perform(post("/admin/players/1001/detach-orphan").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"r\"," + approval("101", "ops", "lead") + "}")
                        .header(AdminAuthFilter.OPERATOR_HEADER, "ops"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.detached").value(true));
    }

    @Test
    void 甲级命令_批准记录缺失_自批_冒名_单号不是幂等键_一律403且不进业务() throws Exception {
        String recall = "\"kind\":\"currency\",\"currencyType\":0,\"sinceMs\":0,\"untilMs\":1000,\"dryRun\":false,"
                + "\"planDigest\":\"d\"";
        for (String bad : List.of("", "," + approval("101", "ops", "ops"), "," + approval("101", "someone", "lead"),
                "," + approval("102", "ops", "lead"), ",\"approval\":{\"approvalId\":\"101\",\"proposer\":\"ops\",\"approver\":\"lead\"}")) {
            mvc.perform(post("/admin/recalls").contentType(MediaType.APPLICATION_JSON).content("{" + recall + bad + "}")
                            .header("Idempotency-Key", "101").header(AdminAuthFilter.OPERATOR_HEADER, "ops"))
                    .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("approval_rejected"));
        }
        verify(recalls, never()).handle(any(), any(), any());

        mvc.perform(post("/admin/players/1001/detach-orphan").header(AdminAuthFilter.OPERATOR_HEADER, "ops"))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("approval_rejected"));
        // 批准齐了，写开关没开也不删
        mvc(false).perform(post("/admin/players/1001/detach-orphan").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"r\"," + approval("7", "ops", "lead") + "}")
                        .header(AdminAuthFilter.OPERATOR_HEADER, "ops"))
                .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("ops_disabled"));
        verify(orphans, never()).detach(anyLong(), any(), any());
    }

    /** 请求体里的批准记录（{@code "approval":{…}}）。 */
    static String approval(String id, String proposer, String approver) {
        return "\"approval\":{\"approvalId\":\"" + id + "\",\"proposer\":\"" + proposer + "\",\"approver\":\"" + approver
                + "\",\"approvedAtMs\":1700000000000}";
    }
}
