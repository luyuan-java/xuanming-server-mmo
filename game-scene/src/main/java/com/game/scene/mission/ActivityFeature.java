package com.game.scene.mission;

import static com.game.scene.world.SceneMessageIds.tip;

import com.game.localization.ServerTextIds;
import com.game.proto.ClaimActivityVitalityRewardRequest;
import com.game.proto.GetActivityListRequest;
import com.game.proto.GetActivityListResponse;
import com.game.proto.PlayerActivityEntryKind;
import com.game.proto.PlayerActivityInfo;
import com.game.proto.PlayerActivityRewardType;
import com.game.scene.mission.MissionTables.ItemDisplay;
import com.game.scene.mission.MissionTables.MissionDef;
import com.game.scene.mission.MissionTables.RewardDef;
import com.game.scene.world.BattlePolicy;
import com.game.scene.world.FreezePolicy;
import com.game.scene.world.PlayerCall;
import com.game.scene.world.SceneFeature;
import com.game.scene.world.ScenePlayer;
import com.game.table.ActivityScheduleTable;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.TreeSet;

/**
 * 活动列表（{@code SceneActivityClientPlayer} 190 GetActivityList；基线 player_activity_handler + PlayerActivityScheduleSystem）。
 * 活动就是任务类型 2 的任务行：每行按排期算状态与窗口，开放时再跑一遍接取闸决定能否参与；连同节日兽、行卷条目一起按活动号升序。
 * 参与走 194 接取（同一个任务号）。名字与说明下发排期表单元格的令牌（混源字段，客户端没有自己的行可查），表里留空就不下发。
 */
public final class ActivityFeature implements SceneFeature {

    private static final String SERVICE = "SceneActivityClientPlayer";
    static final String REASON_SEE_MISSIONS = ServerTextIds.encode(ServerTextIds.SERVER_ACTIVITY_CHECK_MISSION_PAGE);
    static final String REASON_TYPE_OCCUPIED = ServerTextIds.encode(ServerTextIds.SERVER_ACTIVITY_FINISH_SAME_TYPE_MISSION);
    static final String REASON_NOT_PARTICIPATABLE = ServerTextIds.encode(ServerTextIds.SERVER_ACTIVITY_CONDITION_NOT_MET);
    static final String REASON_REWARD_INVALID = ServerTextIds.encode(ServerTextIds.SERVER_ACTIVITY_REWARD_CONFIG_INVALID);
    static final String PERIOD_ONCE_PER_CHARACTER = ServerTextIds.encode(ServerTextIds.SERVER_ACTIVITY_PERIOD_ONCE_PER_CHAR);

    private final MissionService missions;
    private com.game.scene.festivalbeast.FestivalBeastService festivalBeastService;
    private com.game.scene.travelpass.TravelPassService travelPassService;
    private com.game.scene.appearance.AppearanceService appearanceService;
    private com.game.scene.spiritshop.SpiritShopService spiritShopService;

    public ActivityFeature(MissionService missions) {
        this.missions = missions;
    }

    public ActivityFeature withFestivalBeastService(com.game.scene.festivalbeast.FestivalBeastService festivalBeastService) {
        this.festivalBeastService = festivalBeastService;
        return this;
    }

    public ActivityFeature withTravelPassCatalog(com.game.scene.travelpass.TravelPassService travelPassService,
                                                 com.game.scene.appearance.AppearanceService appearanceService,
                                                 com.game.scene.spiritshop.SpiritShopService spiritShopService) {
        this.travelPassService = travelPassService;
        this.appearanceService = appearanceService;
        this.spiritShopService = spiritShopService;
        return this;
    }

    /** 冻结策略（scene-handoff-spec §5.9）：190 只读；348 领奖幂等重放优先，未重放的新领奖在业务层判冻结/战斗回 1006。 */
    @Override
    public void register(Registrar r) {
        r.on(SERVICE, "GetActivityList", GetActivityListRequest.class, FreezePolicy.READ_ONLY, BattlePolicy.ALLOW,
                (call, request) -> call.reply(list(call.player(), missions.nowMillis())));
        r.on(SERVICE, "ClaimActivityVitalityReward", ClaimActivityVitalityRewardRequest.class,
                FreezePolicy.GATED, BattlePolicy.ALLOW,
                (call, request) -> call.reply(missions.vitality().claim(call.player(), request, missions.nowMillis())));
    }

    GetActivityListResponse list(ScenePlayer player, long nowMs) {
        List<PlayerActivityInfo> activities = new ArrayList<>();
        for (MissionDef def : missions.tables().missions()) {
            if (def.activity()) {
                activities.add(entry(player, def, nowMs));
            }
        }
        if (festivalBeastService != null) {
            PlayerActivityInfo festivalEntry = festivalBeastService.buildCatalogEntry(player, nowMs);
            if (festivalEntry != null) {
                activities.add(festivalEntry);
            }
        }
        if (travelPassService != null) {
            travelPassService.appendActivityCatalogEntries(player, nowMs, appearanceService, spiritShopService, activities);
        }
        activities.sort(Comparator.comparing(PlayerActivityInfo::getActivityId, Integer::compareUnsigned));
        return GetActivityListResponse.newBuilder()
                .setErrorMessage(tip(MissionService.OK))
                .addAllActivities(activities)
                .setServerTimeMs(nowMs)
                .setVitality(missions.vitality().buildSnapshot(player, nowMs))
                .build();
    }

    private PlayerActivityInfo entry(ScenePlayer player, MissionDef def, long nowMs) {
        ActivitySchedules.Info schedule = ActivitySchedules.build(def, nowMs);
        // 配置坏了也留着活动号：界面要能说明是哪个活动异常
        PlayerActivityInfo.Builder out = PlayerActivityInfo.newBuilder()
                .setActivityId(def.id())
                .setMissionId(def.id())
                .setUnavailableReason(schedule.reason());
        if (schedule.tip() != MissionService.OK) {
            return out.build();
        }
        out.setRewardId(schedule.rewardId())
                .setStatus(schedule.status())
                .setStartsAtMs(schedule.startsAtMs())
                .setEndsAtMs(schedule.endsAtMs())
                .setEntryKind(PlayerActivityEntryKind.PLAYER_ACTIVITY_ENTRY_MISSION)
                // 活动任务不可重复接取，次数是每角色终身一次，不是每日目标计数
                .setCompletionCountKnown(true)
                .setCompletedCount(player.missions().isComplete(def.id()) ? 1 : 0)
                .setCompletionLimit(1)
                .setCompletionPeriod(PERIOD_ONCE_PER_CHARACTER);
        ActivityScheduleTable row = def.schedule();
        if (row != null) {
            out.setDefinitionKey(row.getDefinitionKey())
                    .setConfigurationRevision(row.getConfigurationRevision())
                    .setCategoryValue(row.getCategory())
                    .setIconKey(row.getIconKey())
                    .setVitalityPoints(row.getVitalityPoints());
            if (!row.getName().isEmpty()) {
                out.setName(ServerTextIds.encodeTable("ActivitySchedule", row.getId(), "name"));
            }
            if (!row.getDescription().isEmpty()) {
                out.setDescription(ServerTextIds.encodeTable("ActivitySchedule", row.getId(), "description"));
            }
        }
        RewardDef reward = missions.tables().reward(def.rewardId());
        if (reward.tip() != MissionService.OK) {
            return out.setUnavailableReason(REASON_REWARD_INVALID).build();
        }
        out.addAllRewards(missions.vitality().rewardItems(reward));
        TreeSet<PlayerActivityRewardType> rewardTypes = new TreeSet<>();
        for (int itemId : reward.items().keySet()) {
            ItemDisplay item = missions.tables().itemDisplay(itemId);
            rewardTypes.add(item != null && item.equipKind() > 0
                    ? PlayerActivityRewardType.PLAYER_ACTIVITY_REWARD_EQUIPMENT
                    : PlayerActivityRewardType.PLAYER_ACTIVITY_REWARD_ITEM);
        }
        out.addAllRewardTypes(rewardTypes);
        if (schedule.open()) {
            int accept = missions.checkAccept(player, 0, def.id(), nowMs);
            if (accept == MissionService.OK) {
                out.setCanParticipate(true);
            } else if (accept == MissionService.ALREADY_ACCEPTED || accept == MissionService.ALREADY_COMPLETED) {
                out.setUnavailableReason(REASON_SEE_MISSIONS);
            } else if (accept == MissionService.TYPE_ALREADY_EXISTS) {
                out.setUnavailableReason(REASON_TYPE_OCCUPIED);
            } else {
                out.setUnavailableReason(REASON_NOT_PARTICIPATABLE);
            }
        }
        return out.build();
    }
}
