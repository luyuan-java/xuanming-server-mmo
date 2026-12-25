package com.game.data.ops;

import com.game.data.ops.pb.AuditReplayLineRow;
import com.game.data.ops.pb.OpsActiveRow;
import com.game.data.ops.pb.OpsJobEventRow;
import com.game.data.ops.pb.OpsJobPlayerRow;
import com.game.data.ops.pb.OpsJobRow;
import com.game.data.ops.pb.RecallSourceRow;
import com.game.pbmysql.PbMysql;
import com.google.protobuf.Message;
import java.util.List;

/** 运维作业表的登记（{@code game/data/ops_tables.proto}，data-ops-spec §7.3）；建表与启动核对都由 DataConfiguration 取这一份。 */
public final class OpsTables {

    public static final String OPS_JOB = "ops_job";
    public static final String OPS_ACTIVE = "ops_active";
    public static final String OPS_JOB_PLAYER = "ops_job_player";
    public static final String OPS_JOB_EVENT = "ops_job_event";
    public static final String RECALL_SOURCE = "recall_source";
    public static final String AUDIT_REPLAY_LINE = "audit_replay_line";

    /** 表名，与 {@link #PROTOTYPES} 一一对应（{@code DataMysqlIntegrationTest} 拿它核对建出来的表）。 */
    public static final List<String> NAMES = List.of(OPS_JOB, OPS_ACTIVE, OPS_JOB_PLAYER, OPS_JOB_EVENT, RECALL_SOURCE,
            AUDIT_REPLAY_LINE);

    public static final List<Message> PROTOTYPES = List.of(OpsJobRow.getDefaultInstance(),
            OpsActiveRow.getDefaultInstance(), OpsJobPlayerRow.getDefaultInstance(), OpsJobEventRow.getDefaultInstance(),
            RecallSourceRow.getDefaultInstance(), AuditReplayLineRow.getDefaultInstance());

    private OpsTables() {
    }

    /** 登记了全部运维表的 pbmysql 实例（不碰库）。 */
    public static PbMysql registry() {
        PbMysql db = new PbMysql();
        for (Message prototype : PROTOTYPES) {
            db.register(prototype);
        }
        return db;
    }
}
