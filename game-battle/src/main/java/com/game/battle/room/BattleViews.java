package com.game.battle.room;

import com.game.proto.BattleActorState;
import com.game.proto.BattleAutoCommand;
import com.game.proto.BattleItemEntry;
import com.game.proto.BattlePrepPetOption;
import com.game.proto.BattlePrepState;
import com.game.proto.BattleStateS2C;
import com.game.proto.BattleSurrenderVoteState;
import com.game.proto.BattleTacticalPing;
import com.game.battle.engine.TurnBattleEngine;
import java.util.List;
import java.util.function.Consumer;

/**
 * 视角裁剪（基线 {@code RedactStateForViewer} / {@code FillSelfItems}，{@code room.cpp:1250-1281}；battle-node-spec §5.6）。纯函数，
 * 对拷贝进行，不改引擎产出的对象。
 *
 * <ul>
 *   <li>先清 {@code self_items}（不依赖「引擎快照恰好不填它」这一外部事实）；</li>
 *   <li>所有单位的 {@code combat} 一律清除，包括本人；装备概率仅在引擎全知状态保留；</li>
 *   <li>「自己的单位」= {@code viewer ≠ 0} 且（{@code actor_id == viewer} 或 {@code owner_player_id == viewer}），不是自己的单位清
 *       {@code skill_cooldown_rounds}、{@code runtime_skills}（被动 / 追击 / 开场技能清单）与 {@code skill_ranks}（配装强度）；
 *       <b>buff 不裁剪</b>；</li>
 *   <li>逐技能禁用原因 {@code skill_block_reasons} 一律先清，再由引擎只给本人与本人宝宝回填；</li>
 *   <li>参战者再填本人的 {@code self_items}（引擎 {@code selfItems}，按 id 升序）与 {@code self_auto_commands}（别人看得到就等于知道他下一手出什么）；
 *       观众（viewer = 0）全清冷却、两样都不填。</li>
 * </ul>
 * 开局 143、每回合 139、补拉 140、观战 161 / 158 都必须经这里（漏掉任何一处都会泄露对手的冷却和道具，{@code combat.md:231}）。
 */
final class BattleViews {

    private BattleViews() {
    }

    /**
     * 参战者视角：只保留本人与本人宝宝的冷却，填本人道具余量、本人自动指令、己方投降票、备战态、己方标点与临阵唤灵备选。
     *
     * @param full              引擎全知快照（已回填 battle_id 与各时刻）
     * @param viewer            收信参战者的 player_id（0 时按观众处理：不留任何冷却、不填道具，同基线）
     * @param selfItems         引擎 {@code selfItems(viewer)}
     * @param selfAutoCommands  引擎 {@code autoCommands(viewer)}
     * @param surrenderVote     引擎 {@code surrenderVoteForViewer(viewer)}，没有要展示的票为 null
     * @param prepState         引擎 {@code prepStateForViewer(viewer, …)}，不在备战期为 null
     * @param skillCastStateFill 引擎 {@code fillSkillCastStateForViewer(state, viewer)}：给本人与本人宝宝回填逐技能禁用原因
     */
    static ViewerState forParticipant(BattleStateS2C full, long viewer, List<BattleItemEntry> selfItems,
                                      List<BattleAutoCommand> selfAutoCommands, BattleSurrenderVoteState surrenderVote, BattlePrepState prepState,
                                      List<BattleTacticalPing> teamPings,
                                      List<BattlePrepPetOption> selfStandbyPets, int selfSummonPetRemaining,
                                      Consumer<BattleStateS2C.Builder> skillCastStateFill) {
        BattleStateS2C.Builder state = redact(full, viewer);
        if (viewer != 0) {
            state.addAllSelfItems(selfItems).addAllSelfAutoCommands(selfAutoCommands);
            if (surrenderVote != null) {
                state.setSurrenderVote(surrenderVote);
            }
            if (prepState != null) {
                state.setPrepState(prepState);
            }
            if (teamPings != null && !teamPings.isEmpty()) {
                state.addAllTeamPings(teamPings);
            }
            if (selfSummonPetRemaining > 0) {
                state.setSelfSummonPetRemaining(selfSummonPetRemaining);
                if (selfStandbyPets != null && !selfStandbyPets.isEmpty()) {
                    state.addAllSelfStandbyPets(selfStandbyPets);
                }
            }
            skillCastStateFill.accept(state);
        }
        return new ViewerState(state.build());
    }

    /** 观众视角：全员冷却清空，不带任何人的道具余量与队伍投降态。 */
    static ViewerState forObserver(BattleStateS2C full) {
        return forObserver(full, null);
    }

    /** 观众视角（带战前变阵倒计时脱敏态）：仅允许挂载引擎已脱敏的观众倒计时 {@code prep_state}。 */
    static ViewerState forObserver(BattleStateS2C full, BattlePrepState observerPrepState) {
        BattleStateS2C.Builder state = redact(full, 0);
        if (observerPrepState != null) {
            state.setPrepState(observerPrepState);
        }
        return new ViewerState(state.build());
    }

    private static BattleStateS2C.Builder redact(BattleStateS2C full, long viewer) {
        BattleStateS2C.Builder state = full.toBuilder()
                .clearSelfItems().clearSelfAutoCommands().clearSurrenderVote().clearPrepState().clearTeamPings()
                .clearSelfStandbyPets().clearSelfSummonPetRemaining();
        TurnBattleEngine.stripEngineOnlyState(state);
        for (BattleActorState.Builder actor : state.getActorsBuilderList()) {
            boolean own = viewer != 0 && (actor.getActorId() == viewer || actor.getOwnerPlayerId() == viewer);
            if (viewer == 0 || actor.getActorId() != viewer) actor.clearSupportEffects();
            if (!own) {
                actor.clearSkillCooldownRounds().clearRuntimeSkills().clearSkillRanks();
            }
            actor.clearSkillBlockReasons();
        }
        return state;
    }
}
