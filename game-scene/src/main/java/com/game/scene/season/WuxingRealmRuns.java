package com.game.scene.season;

import static com.game.battle.engine.WuxingRealmRules.BRANCH_ELITE;
import static com.game.battle.engine.WuxingRealmRules.BRANCH_SPECIAL;
import static com.game.battle.engine.WuxingRealmRules.EVENT_ENCOUNTER;
import static com.game.battle.engine.WuxingRealmRules.EVENT_NONE;
import static com.game.battle.engine.WuxingRealmRules.EVENT_REST;
import static com.game.battle.engine.WuxingRealmRules.MAX_NODES;
import static com.game.battle.engine.WuxingRealmRules.NODE_ELITE;
import static com.game.battle.engine.WuxingRealmRules.NODE_EVENT;
import static com.game.battle.engine.WuxingRealmRules.NODE_NEED_BRANCH;
import static com.game.battle.engine.WuxingRealmRules.NODE_NORMAL;
import static com.game.battle.engine.WuxingRealmRules.NODE_REST;

import com.game.battle.engine.WuxingExpansionRules;
import com.game.battle.engine.WuxingRealmRules;
import com.game.player.store.state.WuxingTowerState;
import com.game.proto.AbandonWuxingTowerRunRequest;
import com.game.proto.ChooseWuxingRealmBranchRequest;
import com.game.proto.PickWuxingTowerSigilRequest;
import com.game.proto.RankedPresetSelection;
import com.game.proto.ResolveWuxingRealmEventRequest;
import com.game.proto.StartWuxingTowerRunRequest;
import com.game.proto.WuxingTowerBattleContext;
import com.game.proto.WuxingTowerLeaderboardEntry;
import com.game.proto.WuxingTowerSettlementEcho;
import com.game.proto.WuxingTowerStateSnapshot;
import com.game.scene.rewardedad.RewardedAdService;
import com.game.table.CommonErrorTip.common_error;
import com.game.table.SeasonErrorTip.season_error;
import java.util.List;

/**
 * 五行幻境一轮的推进规则（对齐 C++ {@code player_season.cpp}）：6 关分岔、奇策三选一、第 2 关奇遇、第 4 关休整。
 *
 * <p>都是纯函数：读旧的 {@link WuxingTowerState}，给出新的；写回与回包由 {@link SeasonService} 做。
 * 换周不清在途局：进行中的一轮按开局那周的周键抽策，完局后只记个人历史最快，不上新一周的榜。
 */
final class WuxingRealmRuns {

    private static final int INVALID_PARAMETER = common_error.kInvalidParameter_VALUE;
    private static final int FEATURE_UNAVAILABLE = common_error.kFeatureUnavailable_VALUE;

    /** 一步操作的结论：{@code tip} 不为 0 时 {@code state} 就是原状态。 */
    record Step(int tip, WuxingTowerState state, int grantedBoonId) {
    }

    private WuxingRealmRuns() {
    }

    static boolean isV2(WuxingTowerState tower) {
        return tower.getRealmVersion() >= WuxingRealmRules.VERSION;
    }

    private static int maxFloors(WuxingTowerState tower) {
        return isV2(tower) ? MAX_NODES : WuxingExpansionRules.TOWER_MAX_FLOORS;
    }

    private static int runWeekKey(WuxingTowerState tower) {
        return tower.getRunWeekKey() != 0 ? tower.getRunWeekKey() : tower.getWeekKey();
    }

    private static Step rejected(WuxingTowerState current, int tip) {
        return new Step(tip, current, 0);
    }

    private static Step done(WuxingTowerState.Builder next, int grantedBoonId) {
        return new Step(0, bumpRevision(next).build(), grantedBoonId);
    }

    private static WuxingTowerState.Builder bumpRevision(WuxingTowerState.Builder next) {
        return next.getRevision() == -1L ? next : next.setRevision(next.getRevision() + 1);
    }

    /** 本周统计换周归零；在途局与历史最快不动。 */
    private static void rotateWeekly(WuxingTowerState.Builder tower, int weekKey) {
        if (tower.getWeekKey() != weekKey) {
            tower.setWeekKey(weekKey).setWeeklyClearedMask(0)
                    .setWeeklyBestFloor(0).setWeeklyBestRounds(0)
                    .setWeeklyBestFloorPreset(0).setWeeklyBestRoundsPreset(0);
        }
    }

    private static void enterNode(WuxingTowerState.Builder next, int floor) {
        next.setCurrentFloor(floor).setCurrentNodeKind(WuxingRealmRules.defaultNodeKind(floor));
    }

    static Step start(WuxingTowerState current, StartWuxingTowerRunRequest request, int weekKey) {
        int character = 0;
        int pet = 0;
        if (request.getUseFreePreset()) {
            character = request.getCharacterPresetId() == 0
                    ? WuxingRealmRules.DEFAULT_FAIR_CHAR_PRESET_ID : request.getCharacterPresetId();
            pet = request.getPetPresetId() == 0
                    ? WuxingRealmRules.DEFAULT_FAIR_PET_PRESET_ID : request.getPetPresetId();
            if (!WuxingRealmRules.isValidFairCharPresetId(character) || !WuxingRealmRules.isValidFairPetPresetId(pet)) {
                return rejected(current, INVALID_PARAMETER);
            }
        }
        WuxingTowerState.Builder next = current.toBuilder();
        rotateWeekly(next, weekKey);
        enterNode(next, 1);
        next.setRealmVersion(WuxingRealmRules.VERSION).setRunWeekKey(weekKey)
                .setRunActive(true).setRunId(current.getRunId() + 1)
                .setPendingEventKind(EVENT_NONE).setEventRerollCount(0).setRouteChoiceMask(0)
                .setUseFreePreset(request.getUseFreePreset()).setCharacterPresetId(character).setPetPresetId(pet)
                .setRunTotalRounds(0).clearActiveSigilIds().clearPendingOfferSigilIds();
        return done(next, 0);
    }

    static Step pick(WuxingTowerState current, PickWuxingTowerSigilRequest request) {
        int sigilId = request.getSigilId();
        if (!current.getRunActive() || request.getExpectedRunId() != current.getRunId()
                || !WuxingRealmRules.isValidTowerOrBoonId(sigilId)
                || !current.getPendingOfferSigilIdsList().contains(sigilId)) {
            return rejected(current, INVALID_PARAMETER);
        }
        WuxingTowerState.Builder next = current.toBuilder().addActiveSigilIds(sigilId).clearPendingOfferSigilIds();
        int floor = current.getCurrentFloor();
        if (floor < maxFloors(current)) {
            next.setCurrentFloor(floor + 1);
            if (isV2(current)) {
                enterNode(next, floor + 1);
            }
        }
        return done(next, 0);
    }

    static Step abandon(WuxingTowerState current, AbandonWuxingTowerRunRequest request) {
        if (request.getExpectedRunId() != 0 && request.getExpectedRunId() != current.getRunId()) {
            return rejected(current, INVALID_PARAMETER);
        }
        WuxingTowerState.Builder next = current.toBuilder();
        enterNode(next, 1);
        next.setRunActive(false).setPendingEventKind(EVENT_NONE).setRouteChoiceMask(0).setEventRerollCount(0)
                .setRunTotalRounds(0).clearActiveSigilIds().clearPendingOfferSigilIds();
        return done(next, 0);
    }

    /** 第 2 / 4 关选路：左路打精英；右路第 2 关是奇遇、第 4 关是休整。 */
    static Step chooseBranch(WuxingTowerState current, ChooseWuxingRealmBranchRequest request) {
        int branch = request.getBranch();
        if (!current.getRunActive() || !isV2(current) || request.getExpectedRunId() != current.getRunId()
                || current.getCurrentNodeKind() != NODE_NEED_BRANCH
                || current.getPendingOfferSigilIdsCount() != 0 || current.getPendingEventKind() != EVENT_NONE
                || (branch != BRANCH_ELITE && branch != BRANCH_SPECIAL)) {
            return rejected(current, INVALID_PARAMETER);
        }
        WuxingTowerState.Builder next = current.toBuilder();
        if (branch == BRANCH_ELITE) {
            next.setCurrentNodeKind(NODE_ELITE);
        } else if (current.getCurrentFloor() <= 2) {
            next.setRouteChoiceMask(next.getRouteChoiceMask() | 1)
                    .setCurrentNodeKind(NODE_EVENT).setPendingEventKind(EVENT_ENCOUNTER);
        } else {
            next.setRouteChoiceMask(next.getRouteChoiceMask() | 2)
                    .setCurrentNodeKind(NODE_REST).setPendingEventKind(EVENT_REST);
        }
        return done(next, 0);
    }

    /**
     * 奇遇：1 = 直接得一枚灵品并进下一关，2 = 三选一。休整：1 = 把一枚奇策升品并进下一关（升不了就赠一枚），
     * 2 = 偏向主五行的三选一。
     */
    static Step resolveEvent(WuxingTowerState current, ResolveWuxingRealmEventRequest request, int currentWeekKey) {
        int event = current.getPendingEventKind();
        int option = request.getOptionIndex();
        if (!current.getRunActive() || !isV2(current) || request.getExpectedRunId() != current.getRunId()
                || current.getPendingOfferSigilIdsCount() != 0
                || (event != EVENT_ENCOUNTER && event != EVENT_REST) || (option != 1 && option != 2)) {
            return rejected(current, INVALID_PARAMETER);
        }
        int weekKey = runWeekKey(current);
        int floor = current.getCurrentFloor();
        List<Integer> owned = current.getActiveSigilIdsList();
        WuxingTowerState.Builder next = current.toBuilder().setPendingEventKind(EVENT_NONE);
        if (weekKey == currentWeekKey && floor >= 1 && floor <= MAX_NODES) {
            rotateWeekly(next, currentWeekKey);
            next.setWeeklyClearedMask(next.getWeeklyClearedMask() | 1 << (floor - 1));
        }
        if (option == 2) {
            int salt = current.getEventRerollCount();
            if (event == EVENT_REST) {
                next.setEventRerollCount(++salt);
            }
            next.addAllPendingOfferSigilIds(event == EVENT_REST
                    ? WuxingRealmRules.rollBoonOffer(weekKey, current.getRunId(), floor, NODE_ELITE, salt, owned,
                            WuxingRealmRules.dominantElement(owned))
                    : WuxingRealmRules.rollBoonOffer(weekKey, current.getRunId(), floor, NODE_NORMAL, salt, owned, 0));
            return done(next, 0);
        }
        int granted = event == EVENT_REST ? upgradeOne(next, owned, request.getTargetBoonId()) : 0;
        if (granted == 0) {
            granted = WuxingRealmRules.rollEncounterBoon(weekKey, current.getRunId(), owned);
            if (granted != 0) {
                next.addActiveSigilIds(granted);
            }
        }
        enterNode(next, Math.min(MAX_NODES, floor + 1));
        return done(next, granted);
    }

    /** 先升玩家指定的那枚，升不了再升第一枚能升的；返回升成的奇策，都升不了返回 0。 */
    private static int upgradeOne(WuxingTowerState.Builder next, List<Integer> owned, int targetBoonId) {
        int index = owned.indexOf(targetBoonId);
        int upgraded = index < 0 ? 0 : WuxingRealmRules.nextUpgradeBoonId(targetBoonId, owned);
        for (int i = 0; upgraded == 0 && i < owned.size(); i++) {
            index = i;
            upgraded = WuxingRealmRules.nextUpgradeBoonId(owned.get(i), owned);
        }
        if (upgraded != 0) {
            next.setActiveSigilIds(index, upgraded);
        }
        return upgraded;
    }

    /** 开战上下文；{@code out} 只在返回 0 时有效。 */
    static int prepareContext(WuxingTowerState tower, int battleConfigId, WuxingTowerBattleContext.Builder out) {
        boolean v2 = isV2(tower);
        int floor = tower.getCurrentFloor();
        int nodeKind = v2 ? tower.getCurrentNodeKind() : NODE_NORMAL;
        if (!tower.getRunActive() || tower.getRunId() == 0 || floor < 1 || floor > maxFloors(tower)
                || tower.getPendingOfferSigilIdsCount() != 0 || tower.getPendingEventKind() != EVENT_NONE
                || !WuxingRealmRules.isCombatNodeKind(nodeKind)) {
            return FEATURE_UNAVAILABLE;
        }
        if (battleConfigId != dungeonId(v2, floor, nodeKind)) {
            return INVALID_PARAMETER;
        }
        int weekKey = runWeekKey(tower);
        out.clear().setWeekKey(weekKey).setRunId(tower.getRunId()).setFloor(floor)
                .setLeylineElement(WuxingExpansionRules.toLeylineEnum(
                        WuxingExpansionRules.towerFloorLeylineElement(weekKey, floor)))
                .setRealmVersion(v2 ? tower.getRealmVersion() : 1).setNodeKind(nodeKind)
                .setUseFreePreset(tower.getUseFreePreset());
        for (int id : tower.getActiveSigilIdsList()) {
            if (WuxingRealmRules.isValidTowerOrBoonId(id)) {
                out.addActiveSigilIds(id);
            }
        }
        if (v2) {
            out.setActiveResonanceElement(WuxingRealmRules.activeResonanceElement(out.getActiveSigilIdsList()));
        }
        return 0;
    }

    /** 公平试炼开局时选的角色 / 灵宠预设；存的号不合法就用默认那套。 */
    static RankedPresetSelection fairPresets(WuxingTowerState tower) {
        int character = tower.getCharacterPresetId();
        int pet = tower.getPetPresetId();
        return RankedPresetSelection.newBuilder()
                .setCharacterPresetId(WuxingRealmRules.isValidFairCharPresetId(character)
                        ? character : WuxingRealmRules.DEFAULT_FAIR_CHAR_PRESET_ID)
                .setPetPresetId(WuxingRealmRules.isValidFairPetPresetId(pet)
                        ? pet : WuxingRealmRules.DEFAULT_FAIR_PET_PRESET_ID)
                .build();
    }

    private static int dungeonId(boolean v2, int floor, int nodeKind) {
        return v2 ? WuxingRealmRules.nodeDungeonId(floor, nodeKind) : WuxingExpansionRules.towerFloorDungeonId(floor);
    }

    /** 打赢当前关的结算；对不上在途局（旧轮次、别的关、重复到达）返回原对象。 */
    static WuxingTowerState settle(WuxingTowerState current, WuxingTowerSettlementEcho echo, int currentWeekKey) {
        int floor = echo.getFloor();
        int maxFloors = maxFloors(current);
        int weekKey = runWeekKey(current);
        if (!current.getRunActive() || weekKey != echo.getWeekKey() || current.getRunId() != echo.getRunId()
                || current.getCurrentFloor() != floor || floor < 1 || floor > maxFloors
                || current.getPendingOfferSigilIdsCount() != 0 || current.getPendingEventKind() != EVENT_NONE) {
            return current;
        }
        boolean preset = current.getUseFreePreset();
        boolean finished = floor == maxFloors;
        int rounds = current.getRunTotalRounds() + Math.max(1, echo.getTotalRounds());
        WuxingTowerState.Builder next = current.toBuilder().setRunTotalRounds(rounds);
        if (weekKey == currentWeekKey) {
            rotateWeekly(next, currentWeekKey);
            next.setWeeklyClearedMask(next.getWeeklyClearedMask() | 1 << (floor - 1));
            int bestFloor = preset ? next.getWeeklyBestFloorPreset() : next.getWeeklyBestFloor();
            int bestRounds = preset ? next.getWeeklyBestRoundsPreset() : next.getWeeklyBestRounds();
            if (finished) {
                // 打到更高的末关（旧版 10 关对新版 6 关）时，低关留下的最快回合作废
                bestRounds = faster(rounds, floor > bestFloor ? 0 : bestRounds);
            }
            bestFloor = Math.max(floor, bestFloor);
            if (preset) {
                next.setWeeklyBestFloorPreset(bestFloor).setWeeklyBestRoundsPreset(bestRounds);
            } else {
                next.setWeeklyBestFloor(bestFloor).setWeeklyBestRounds(bestRounds);
            }
        }
        if (!finished) {
            next.addAllPendingOfferSigilIds(isV2(current)
                    ? WuxingRealmRules.rollBoonOffer(weekKey, current.getRunId(), floor, current.getCurrentNodeKind(),
                            current.getEventRerollCount(), current.getActiveSigilIdsList(), 0)
                    : WuxingExpansionRules.rollTowerSigilOffer(weekKey, current.getRunId(), floor,
                            current.getActiveSigilIdsList()));
        } else if (preset) {
            next.setRunActive(false).setBestRoundsPreset(faster(rounds, next.getBestRoundsPreset()));
        } else {
            next.setRunActive(false).setBestRoundsSelf(faster(rounds, next.getBestRoundsSelf()));
        }
        return bumpRevision(next).build();
    }

    private static int faster(int rounds, int best) {
        return best == 0 ? rounds : Math.min(rounds, best);
    }

    /**
     * 刚结算完的这一轮该上榜的条目；不该上返回 null：换周后完局的旧轮次、没打到自己的周最高关、通关但比周最快慢。
     * 低关重开局因此不会盖掉高关成绩当时的奇策构筑。
     */
    static WuxingTowerLeaderboardEntry leaderboardEntry(WuxingTowerState tower, int weekKey, long playerId,
                                                        String playerName, int formationId) {
        boolean preset = tower.getUseFreePreset();
        int bestFloor = preset ? tower.getWeeklyBestFloorPreset() : tower.getWeeklyBestFloor();
        int bestRounds = preset ? tower.getWeeklyBestRoundsPreset() : tower.getWeeklyBestRounds();
        if (tower.getWeekKey() != weekKey || runWeekKey(tower) != weekKey
                || bestFloor == 0 || tower.getCurrentFloor() < bestFloor
                || (tower.getCurrentFloor() == maxFloors(tower) && bestRounds > 0
                        && tower.getRunTotalRounds() > bestRounds)) {
            return null;
        }
        return WuxingTowerLeaderboardEntry.newBuilder().setPlayerId(playerId).setPlayerName(playerName)
                .setBestFloor(bestFloor).setBestRounds(bestRounds).setFormationId(formationId).setUseFreePreset(preset)
                .setResonanceElement(WuxingRealmRules.activeResonanceElement(tower.getActiveSigilIdsList()))
                .addAllSigilIds(tower.getActiveSigilIdsList()).build();
    }

    /** 激励视频重抽当前三选一：每轮至多一次；{@code tip} 为 0 时新候选在 {@code state} 的待选里。 */
    static Step rerollByAd(WuxingTowerState current, int expectedRunIdLow32, int currentWeekKey) {
        if (!current.getRunActive() || current.getRunId() == 0 || current.getPendingOfferSigilIdsCount() == 0
                || (expectedRunIdLow32 != 0 && (int) current.getRunId() != expectedRunIdLow32)) {
            return rejected(current, INVALID_PARAMETER);
        }
        if (current.getAdRerollUsedRunId() == current.getRunId()) {
            return rejected(current, RewardedAdService.DAILY_LIMIT_REACHED);
        }
        int weekKey = runWeekKey(current) != 0 ? runWeekKey(current) : currentWeekKey;
        int floor = Math.max(1, current.getCurrentFloor());
        int nodeKind = current.getCurrentNodeKind() != 0
                ? current.getCurrentNodeKind() : WuxingRealmRules.defaultNodeKind(floor);
        int salt = current.getEventRerollCount() + 1;
        List<Integer> offers = WuxingRealmRules.rollBoonOffer(weekKey, current.getRunId(), floor, nodeKind, salt,
                current.getActiveSigilIdsList(), 0);
        if (offers.isEmpty()) {
            return rejected(current, season_error.kSeasonUnavailable_VALUE);
        }
        return done(current.toBuilder().setEventRerollCount(salt).setAdRerollUsedRunId(current.getRunId())
                .clearPendingOfferSigilIds().addAllPendingOfferSigilIds(offers), 0);
    }

    /** 下发给客户端的状态（不含两张周榜）；没有在途局时给第 1 关的预览。 */
    static WuxingTowerStateSnapshot.Builder snapshot(WuxingTowerState tower, int weekKey) {
        WuxingTowerStateSnapshot.Builder out = WuxingTowerStateSnapshot.newBuilder()
                .setWeekKey(weekKey).setRevision(tower.getRevision())
                .setBestRoundsSelf(tower.getBestRoundsSelf()).setBestRoundsPreset(tower.getBestRoundsPreset());
        if (tower.getWeekKey() == weekKey) {
            out.setWeeklyClearedMask(tower.getWeeklyClearedMask())
                    .setWeeklyBestFloor(tower.getWeeklyBestFloor()).setWeeklyBestRounds(tower.getWeeklyBestRounds())
                    .setWeeklyBestFloorPreset(tower.getWeeklyBestFloorPreset())
                    .setWeeklyBestRoundsPreset(tower.getWeeklyBestRoundsPreset());
        }
        boolean v2 = !tower.getRunActive() || isV2(tower);
        int floor = 1;
        int nodeKind = NODE_NORMAL;
        int runWeekKey = weekKey;
        if (tower.getRunActive()) {
            floor = tower.getCurrentFloor() >= 1 && tower.getCurrentFloor() <= maxFloors(tower) ? tower.getCurrentFloor() : 1;
            nodeKind = v2 ? tower.getCurrentNodeKind() : NODE_NORMAL;
            runWeekKey = runWeekKey(tower);
            out.setRunActive(true).setRunId(tower.getRunId()).setRunWeekKey(runWeekKey)
                    .setUseFreePreset(tower.getUseFreePreset())
                    .setCharacterPresetId(tower.getCharacterPresetId()).setPetPresetId(tower.getPetPresetId())
                    .setCurrentNodeKind(nodeKind).setPendingEventKind(tower.getPendingEventKind())
                    .setRouteChoiceMask(tower.getRouteChoiceMask()).setRunTotalRounds(tower.getRunTotalRounds())
                    .addAllActiveSigilIds(tower.getActiveSigilIdsList())
                    .addAllPendingOfferSigilIds(tower.getPendingOfferSigilIdsList());
            if (v2) {
                out.setActiveResonanceElement(WuxingRealmRules.activeResonanceElement(tower.getActiveSigilIdsList()));
            }
        }
        return out.setRealmVersion(!v2 ? 1 : tower.getRunActive() ? tower.getRealmVersion() : WuxingRealmRules.VERSION)
                .setMaxFloors(v2 ? MAX_NODES : WuxingExpansionRules.TOWER_MAX_FLOORS)
                .setCurrentFloor(floor).setCurrentFloorDungeonId(dungeonId(v2, floor, nodeKind))
                .setCurrentFloorLeylineElement(WuxingExpansionRules.towerFloorLeylineElement(runWeekKey, floor));
    }
}
