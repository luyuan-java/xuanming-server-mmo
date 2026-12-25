package com.game.scene.mission;

import com.game.localization.ServerTextIds;
import com.game.proto.PlayerActivityCategory;
import com.game.proto.PlayerActivityStatus;
import com.game.scene.mission.MissionTables.MissionDef;
import com.game.table.ActivityScheduleTable;

/**
 * 活动排期（基线 PlayerActivityScheduleSystem）：活动 = 任务类型 2 的任务行，排期表按任务号给一个绝对的单窗口
 * {@code [start, end)}（UTC 毫秒，uint64 按无符号比较），没有日 / 周循环与重置。
 */
final class ActivitySchedules {

    static final String REASON_INVALID = ServerTextIds.encode(ServerTextIds.SERVER_ACTIVITY_CONFIG_INVALID);
    static final String REASON_UNSCHEDULED = ServerTextIds.encode(ServerTextIds.SERVER_ACTIVITY_UNSCHEDULED);
    static final String REASON_UPCOMING = ServerTextIds.encode(ServerTextIds.SERVER_ACTIVITY_UPCOMING);
    static final String REASON_ENDED = ServerTextIds.encode(ServerTextIds.SERVER_ACTIVITY_ENDED);

    /**
     * 一个活动的排期结果（基线 BuildInfo）。配置非法时全部清零（活动号 0、状态未排期），{@code tip} 为 1002。
     * 未排期（没有排期行或未启用）时不带窗口，不把停用行的旧窗口露给客户端。
     */
    record Info(int tip, int activityId, int missionId, int rewardId, PlayerActivityStatus status, long startsAtMs,
                long endsAtMs, String reason) {

        boolean open() {
            return tip == MissionTables.OK && status == PlayerActivityStatus.PLAYER_ACTIVITY_OPEN;
        }
    }

    private ActivitySchedules() {
    }

    /**
     * 排期行不可用（停用的行也校验，同基线）：分类超出枚举；给活跃度却没有内容身份（开放后会吞掉唯一一次完成贡献，所以接取前就拦）；
     * 有窗口但起点为 0 或终点不晚于起点；启用了却没有窗口。
     */
    static boolean scheduleInvalid(ActivityScheduleTable schedule) {
        long start = schedule.getBaselineStartAtMs();
        long end = schedule.getBaselineEndAtMs();
        boolean empty = start == 0 && end == 0;
        return PlayerActivityCategory.forNumber(schedule.getCategory()) == null
                || (schedule.getVitalityPoints() != 0
                        && (schedule.getDefinitionKey().isEmpty() || schedule.getConfigurationRevision() == 0))
                || (!empty && (start == 0 || Long.compareUnsigned(end, start) <= 0))
                || (schedule.getEnabled() && empty);
    }

    static Info build(MissionDef def, long nowMs) {
        ActivityScheduleTable schedule = def.schedule();
        if (def.id() == 0 || !def.activity() || (schedule != null && schedule.getId() != def.id())
                || (schedule != null && scheduleInvalid(schedule))) {
            return new Info(MissionTables.INVALID_TABLE_DATA, 0, 0, 0, PlayerActivityStatus.PLAYER_ACTIVITY_UNSCHEDULED,
                    0, 0, REASON_INVALID);
        }
        if (schedule == null || !schedule.getEnabled()) {
            return new Info(MissionTables.OK, def.id(), def.id(), def.rewardId(),
                    PlayerActivityStatus.PLAYER_ACTIVITY_UNSCHEDULED, 0, 0, REASON_UNSCHEDULED);
        }
        long start = schedule.getBaselineStartAtMs();
        long end = schedule.getBaselineEndAtMs();
        PlayerActivityStatus status;
        String reason;
        if (Long.compareUnsigned(nowMs, start) < 0) {
            status = PlayerActivityStatus.PLAYER_ACTIVITY_UPCOMING;
            reason = REASON_UPCOMING;
        } else if (Long.compareUnsigned(nowMs, end) >= 0) {
            status = PlayerActivityStatus.PLAYER_ACTIVITY_ENDED;
            reason = REASON_ENDED;
        } else {
            status = PlayerActivityStatus.PLAYER_ACTIVITY_OPEN;
            reason = "";
        }
        return new Info(MissionTables.OK, def.id(), def.id(), def.rewardId(), status, start, end, reason);
    }

    /** 接取闸里的活动窗口（基线 CheckOpen）：配置非法 1002，不在开放窗口内 1006。 */
    static int checkOpen(MissionDef def, long nowMs) {
        Info info = build(def, nowMs);
        if (info.tip() != MissionTables.OK) {
            return info.tip();
        }
        return info.open() ? MissionTables.OK : MissionService.FEATURE_UNAVAILABLE;
    }
}
