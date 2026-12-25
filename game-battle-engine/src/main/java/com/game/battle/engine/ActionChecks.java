package com.game.battle.engine;

import com.game.common.combat.CombatDamageRules;
import com.game.proto.BattleAction;
import com.game.proto.eBattleActionType;
import com.game.proto.eBattleSkillBlockReason;
import com.game.table.BagErrorTip;
import com.game.table.BuffTable;
import com.game.table.CommonErrorTip;
import com.game.table.ItemTable;
import com.game.table.SkillErrorTip;
import com.game.table.SkillPermissionTable;
import com.game.table.SkillTable;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 行动校验链（基线 {@code CheckActionPrerequisites} 及其各步，{@code engine.cpp:386-602}；规格 §2.5、§4.2–§4.6、§6.1）。
 *
 * <p>提交期（{@code submitAction} / {@code validateAction}）与出手期（技能重验、道具重验）共用这一份代码：
 * 两处判据一旦分叉，就会出现「客户端收到成功、实际没落账」或「提交时说行、出手时落空」（{@code engine.h:43-46}）。
 * 全部零副作用、不耗随机数。返回 1000 或 tip 码（与节点 error_message.id 同域）。
 *
 * <p>技能「此刻能不能放」只有 {@link #checkSkillCastable} 一条判定链：提交校验、出手重验、混乱选技、挂机选技与逐技能禁用原因的
 * 回填都走它（C++ 仓 {@code docs/design/battle-skill-cast-verdict.md}），原因与 tip 同一次判定得出，不会互相矛盾。
 *
 * <p>不复用 game-scene 的 {@code SkillRules}：缺许可行时的回码（这里 1002，实时侧 1001）、状态集合、目标语义都不同，
 * 而且引擎是纯库（规格 §11.3 第 11 条）。
 */
final class ActionChecks {

    static final int SUCCESS = CommonErrorTip.common_error.kSuccess_VALUE;
    static final int INVALID_TABLE_ID = CommonErrorTip.common_error.kInvalidTableId_VALUE;
    static final int INVALID_TABLE_DATA = CommonErrorTip.common_error.kInvalidTableData_VALUE;
    static final int INVALID_PARAMETER = CommonErrorTip.common_error.kInvalidParameter_VALUE;
    static final int FEATURE_UNAVAILABLE = CommonErrorTip.common_error.kFeatureUnavailable_VALUE;
    static final int RATE_LIMIT_EXCEEDED = CommonErrorTip.common_error.kRateLimitExceeded_VALUE;
    static final int ENTITY_INVALID = CommonErrorTip.common_error.kThisEntityIsInvalid_VALUE;
    static final int BAG_INSUFFICIENT_ITEMS = BagErrorTip.bag_error.kBagInsufficientItems_VALUE;
    static final int SKILL_INVALID_TARGET_ID = SkillErrorTip.skill_error.kSkillInvalidTargetId_VALUE;
    static final int SKILL_INVALID_TARGET = SkillErrorTip.skill_error.kSkillInvalidTarget_VALUE;
    static final int SKILL_COOLDOWN_NOT_READY = SkillErrorTip.skill_error.kSkillCooldownNotReady_VALUE;
    /** 「当前状态不可施放」；法力不足也借用这个码（基线 tip 表没有专用码，{@code engine.cpp:497-501}）。 */
    static final int SKILL_CANNOT_CAST_IN_STATE = SkillErrorTip.skill_error.kSkillCannotBeCastInCurrentState_VALUE;
    static final int SKILL_STUN_RESTRICTION = SkillErrorTip.skill_error.kSkillCannotBeCastStunRestriction_VALUE;
    static final int SKILL_BANNED_IN_BATTLE = SkillErrorTip.skill_error.kSkillBannedInBattle_VALUE;

    /** {@code Skill.action_tags} 的物攻 / 法攻位。 */
    private static final int ACTION_TAG_PHYSICAL = 1;
    private static final int ACTION_TAG_MAGIC = 2;

    private final BattleContext ctx;
    private final ItemLedger ledger;
    private com.game.proto.CreateBattleRequest captureRequest = com.game.proto.CreateBattleRequest.getDefaultInstance();
    private java.util.function.BiFunction<BattleUnit, Long, Integer> summonPetChecker;

    void setCaptureRequest(com.game.proto.CreateBattleRequest request) { captureRequest = request; }

    void setSummonPetChecker(java.util.function.BiFunction<BattleUnit, Long, Integer> checker) {
        summonPetChecker = checker;
    }

    ActionChecks(BattleContext ctx, ItemLedger ledger) {
        this.ctx = ctx;
        this.ledger = ledger;
    }

    /**
     * 校验链顶层（{@code engine.cpp:386-440}）：先 {@link #checkState}，再按 action_type 的 <strong>int 值</strong>分派
     * （未知值走 default，与 C++ 的开放枚举一致）。ATTACK / DEFEND 不校验目标（普攻目标失效、甚至指向队友，都由结算期重选）；
     * FLEE 只在 PVE 可用；ITEM 走 {@link #checkItemUse}；SKILL 走技能链；NONE 与未知值 1005。
     */
    int checkActionPrerequisites(BattleUnit actor, BattleAction action) {
        int stateResult = checkState(actor);
        if (stateResult != SUCCESS) {
            return stateResult;
        }
        if (actor.isPet() && action.getActionType() != eBattleActionType.BATTLE_ACTION_ATTACK &&
                action.getActionType() != eBattleActionType.BATTLE_ACTION_SKILL && action.getActionType() != eBattleActionType.BATTLE_ACTION_DEFEND) return INVALID_PARAMETER;
        switch (action.getActionTypeValue()) {
            case eBattleActionType.BATTLE_ACTION_ATTACK_VALUE -> {
                return ctx.configured.isPhysicalSealed(actor) ? SKILL_CANNOT_CAST_IN_STATE : SUCCESS;
            }
            case eBattleActionType.BATTLE_ACTION_RECALL_PET_VALUE -> {
                BattleUnit pet = ctx.findActor(action.getTargetId());
                return pet != null && pet.isPet() && actor.isPlayer() && pet.ownerPlayerId() == actor.actorId()
                        && pet.fled() && !pet.isDead() && pet.state().getWithdrawUntilRound() != 0
                        && ctx.roundIndex() >= pet.state().getWithdrawUntilRound() ? SUCCESS : INVALID_PARAMETER;
            }
            case eBattleActionType.BATTLE_ACTION_SUMMON_PET_VALUE -> {
                return summonPetChecker != null
                        ? summonPetChecker.apply(actor, action.getSummonPetId())
                        : FEATURE_UNAVAILABLE;
            }
            case eBattleActionType.BATTLE_ACTION_DEFEND_VALUE -> {
                return SUCCESS;
            }
            case eBattleActionType.BATTLE_ACTION_CAPTURE_VALUE -> {
                return checkCapture(actor, action.getTargetId());
            }
            case eBattleActionType.BATTLE_ACTION_FLEE_VALUE -> {
                return ctx.isPve() ? SUCCESS : INVALID_PARAMETER;
            }
            case eBattleActionType.BATTLE_ACTION_ITEM_VALUE -> {
                return checkItemUse(actor, action);
            }
            case eBattleActionType.BATTLE_ACTION_SKILL_VALUE -> {
                SkillTable row = ctx.data().skill(action.getSkillTableId()).orElse(null);
                if (row == null) {
                    return INVALID_TABLE_ID;
                }
                // 快照携带的技能列表即战斗内可用技能全集（线性查找）
                if (!actor.state().getSkillTableIdsList().contains(action.getSkillTableId())) {
                    return INVALID_PARAMETER;
                }
                SkillVerdict verdict = checkSkillCastable(actor, row);
                return verdict.castable() ? validateSkillCastTarget(actor, row, action.getTargetId()) : verdict.tip();
            }
            default -> {
                return INVALID_PARAMETER;
            }
        }
    }

    int checkCapture(BattleUnit actor, long targetId) {
        if (ctx.encounter.isFestivalBeast()) return INVALID_PARAMETER;
        BattleUnit target = ctx.findActor(targetId);
        if (!ctx.isPve() || !actor.isPlayer() || actor.teamIndex() != 0 || target == null ||
                target.state().getActorType() != com.game.proto.eBattleActorType.BATTLE_ACTOR_TYPE_MONSTER ||
                target.teamIndex() == actor.teamIndex() || !target.isActive() ||
                target.state().getCapturePetTableId() == 0 ||
                Integer.compareUnsigned(actor.level(), target.state().getCaptureMinLevel()) < 0) return INVALID_PARAMETER;
        var settlement = ctx.settlements().get(actor.actorId());
        int count = settlement == null ? 0 : settlement.getCapturedPetTableIdsCount();
        for (var snapshot : captureRequest.getPlayersList()) {
            if (snapshot.getPlayerId() == actor.actorId())
                return Integer.compareUnsigned(count, snapshot.getPetCaptureSlots()) < 0 ? SUCCESS : INVALID_PARAMETER;
        }
        return INVALID_PARAMETER;
    }

    /** 一个技能此刻能不能放：reason 给客户端展示，tip 给提交应答。 */
    record SkillVerdict(eBattleSkillBlockReason reason, int tip) {
        private static final SkillVerdict CASTABLE = new SkillVerdict(eBattleSkillBlockReason.BATTLE_SKILL_BLOCK_NONE, SUCCESS);

        boolean castable() {
            return reason == eBattleSkillBlockReason.BATTLE_SKILL_BLOCK_NONE;
        }
    }

    private static SkillVerdict blocked(eBattleSkillBlockReason reason) {
        return new SkillVerdict(reason, SKILL_CANNOT_CAST_IN_STATE);
    }

    /**
     * 技能判定链（C++ {@code CheckSkillCastable}），不看目标，顺序固定、命中第一条即返回：
     * 不能主动施放的类型 → 切磋 / 誓约禁控 → 战前禁招 7028 → 生效等级为 0（职业技能 1005）→ 沉默（1002 或格值）→ 封灵 → 封物 / 封法 →
     * 蓄力中再起蓄力 → 冷却 7003 → 等级 → 本场次数用完 → 付气血不够 → 法力不够；没写码的一律 7004。
     */
    SkillVerdict checkSkillCastable(BattleUnit actor, SkillTable row) {
        boolean configured = row.getBattleModel() == 1;
        boolean classSkill = !configured && BattleRules.isClassSkill(row);
        // 第二道闸：开局已剔除不可施放的类型，这里防有人绕过 skill_table_ids
        if (!BattleRules.isTurnBattleCastableSkill(row)) {
            return blocked(eBattleSkillBlockReason.BATTLE_SKILL_BLOCK_UNAVAILABLE);
        }
        if (ctx.isControlBannedForActor(actor) && ctx.isControlSkill(row)) {
            return blocked(ctx.isControlBannedByCustomDuel() ? eBattleSkillBlockReason.BATTLE_SKILL_BLOCK_DUEL_RULE_NO_CONTROL
                    : eBattleSkillBlockReason.BATTLE_SKILL_BLOCK_TRIAL_VOW_NO_CONTROL);
        }
        if (ctx.isSkillBanned(row.getId())) {
            return new SkillVerdict(eBattleSkillBlockReason.BATTLE_SKILL_BLOCK_BANNED, SKILL_BANNED_IN_BATTLE);
        }
        if (configured && ConfiguredBattle.configuredRank(actor, row) == 0) {
            return blocked(eBattleSkillBlockReason.BATTLE_SKILL_BLOCK_UNAVAILABLE);
        }
        if (classSkill && ClassSkillExecution.rank(actor, row) == 0) {
            return new SkillVerdict(eBattleSkillBlockReason.BATTLE_SKILL_BLOCK_UNAVAILABLE, INVALID_PARAMETER);
        }
        int silenced = checkBuff(actor, row);
        if (silenced != SUCCESS) {
            return new SkillVerdict(eBattleSkillBlockReason.BATTLE_SKILL_BLOCK_SILENCED, silenced);
        }
        // 封印对三种技能模型一视同仁：公共技能看 action_tags；职业技能与旧技能没有标签，按伤害类型折算成物攻 / 法攻，
        // 职业的治疗与增益不受封物、封法影响（只受封灵）
        if (ctx.configured.hasState(actor, BattleEffect.SEAL_ACTIVE)) {
            return blocked(eBattleSkillBlockReason.BATTLE_SKILL_BLOCK_SEALED_ACTIVE);
        }
        int attackTags = row.getActionTags() & (ACTION_TAG_PHYSICAL | ACTION_TAG_MAGIC);
        if (!configured && (!classSkill || row.getTargetTeam() == ClassSkillExecution.ENEMY)) {
            attackTags = row.getDamageType() == CombatDamageRules.PHYSICAL_DAMAGE ? ACTION_TAG_PHYSICAL : ACTION_TAG_MAGIC;
        }
        if ((attackTags & ACTION_TAG_PHYSICAL) != 0 && ctx.configured.isPhysicalSealed(actor)) {
            return blocked(eBattleSkillBlockReason.BATTLE_SKILL_BLOCK_SEALED_PHYSICAL);
        }
        if ((attackTags & ACTION_TAG_MAGIC) != 0 && ctx.configured.isMagicSealed(actor)) {
            return blocked(eBattleSkillBlockReason.BATTLE_SKILL_BLOCK_SEALED_MAGIC);
        }
        if (configured && actor.state().getChargingSkillId() != 0) {
            for (int effectId : row.getEffectList()) {
                BuffTable effect = ctx.configured.row(effectId);
                if (effect != null && effect.getBattleOp() == BattleEffect.PREPARE_CAST) {
                    return blocked(eBattleSkillBlockReason.BATTLE_SKILL_BLOCK_CHARGING);
                }
            }
        }
        if (configured ? actor.state().getSkillCooldownRoundsOrDefault(row.getId(), 0) != 0 : checkCooldown(actor, row) != SUCCESS) {
            return new SkillVerdict(eBattleSkillBlockReason.BATTLE_SKILL_BLOCK_COOLDOWN, SKILL_COOLDOWN_NOT_READY);
        }
        int level = checkPlayerLevel(actor, row);
        if (level != SUCCESS) {
            return new SkillVerdict(eBattleSkillBlockReason.BATTLE_SKILL_BLOCK_UNAVAILABLE, level);
        }
        if (configured && row.getMaxBattleUses() != 0 && Integer.compareUnsigned(
                actor.state().getAbilityUseCountsOrDefault(row.getId(), 0), row.getMaxBattleUses()) >= 0) {
            return blocked(eBattleSkillBlockReason.BATTLE_SKILL_BLOCK_USES_EXHAUSTED);
        }
        if (configured && row.getHealthCostMode() == 1 && Long.compareUnsigned(actor.health(), 1) <= 0) {
            return blocked(eBattleSkillBlockReason.BATTLE_SKILL_BLOCK_HEALTH);
        }
        // 法力不足没有专用 tip，借用「当前状态不可施放」
        if (Long.compareUnsigned(ctx.configured.equipment.manaCost(actor, row), actor.mana()) > 0) {
            return blocked(eBattleSkillBlockReason.BATTLE_SKILL_BLOCK_MANA);
        }
        return SkillVerdict.CASTABLE;
    }

    /** 目标校验（C++ {@code ValidateSkillCastTarget}）：公共技能按配表阵营与状态，职业技能按阵营，旧技能按 targeting_mode；目标 0 = 由引擎选。 */
    int validateSkillCastTarget(BattleUnit actor, SkillTable row, long targetId) {
        if (row.getBattleModel() == 1) {
            BattleUnit target = targetId == 0 ? null : ctx.findActor(targetId);
            boolean valid = targetId == 0 ? ctx.configured.hasValidTarget(actor, row)
                    : target != null && ctx.configured.targetAllowed(actor, target, row);
            return valid ? SUCCESS : SKILL_INVALID_TARGET;
        }
        return BattleRules.isClassSkill(row) ? ClassSkillExecution.validateTarget(ctx, actor, row, targetId)
                : validateSkillTarget(row, targetId);
    }

    /**
     * 道具校验（{@code CheckItemUse}，{@code engine.cpp:442-480}；规格 §6.1），调用前已过 {@link #checkState}：
     * 表行缺失 1001 → 不能在战斗中使用 1005 → 回血回蓝两列都是 0 1005 → 本人副本没有余量 6007 → PVP 已用满 5 次 1005 →
     * 目标（非 0、非自己时）不存在或已死 / 已逃 7001、是敌方 7002。沉默不限制道具；目标可以是同队的玩家或宝宝。
     */
    int checkItemUse(BattleUnit actor, BattleAction action) {
        if (ctx.encounter.isFestivalBeast()) {
            return INVALID_PARAMETER;
        }
        Optional<ItemTable> itemRow = ctx.data().item(action.getItemTableId());
        if (itemRow.isEmpty()) {
            return INVALID_TABLE_ID;
        }
        ItemTable row = itemRow.get();
        if (row.getBattleUsable() == 0) {
            return INVALID_PARAMETER;
        }
        if (row.getBattleHealHp() == 0 && row.getBattleHealMp() == 0) {
            return INVALID_PARAMETER;
        }
        if (ledger.findItemEntry(actor.actorId(), action.getItemTableId()) == null) {
            return BAG_INSUFFICIENT_ITEMS;
        }
        if (!ctx.isPve() && ledger.reachedPvpUseLimit(actor.actorId())) {
            return INVALID_PARAMETER;
        }
        long targetId = action.getTargetId();
        if (targetId != 0 && targetId != actor.actorId()) {
            BattleUnit target = ctx.findActor(targetId);
            if (target == null || !target.isActive()) {
                return SKILL_INVALID_TARGET_ID;
            }
            if (target.teamIndex() != actor.teamIndex()) {
                return SKILL_INVALID_TARGET;
            }
        }
        return SUCCESS;
    }

    /** 已死或已逃 1009；身上有眩晕(30) 或冰冻(52) 类型的 buff 7006（{@code CheckState}，{@code engine.cpp:593-602}）。 */
    int checkState(BattleUnit actor) {
        if (ctx.configured.hasState(actor,BattleEffect.FREEZE) || ctx.configured.hasState(actor,BattleEffect.SLEEP)) return SKILL_STUN_RESTRICTION;
        if (actor.isDead() || actor.fled()) {
            return ENTITY_INVALID;
        }
        if (ctx.actorHasBuffOfType(actor, BattleConstants.BUFF_TYPE_STUN)
                || ctx.actorHasBuffOfType(actor, BattleConstants.BUFF_TYPE_FREEZE)) {
            return SKILL_STUN_RESTRICTION;
        }
        return SUCCESS;
    }

    /**
     * 目标校验（{@code ValidateSkillTarget}，{@code engine.cpp:505-533}；规格 §4.3）：
     * <ol>
     *   <li>零目标闸：targeting_mode 非空且目标为 0 → 7001（无目标技能、AOE 技能也会被拦）；</li>
     *   <li>按 targeting_mode 的顺序逐个处理位号（{@code mode = 1 << 位号}）：无目标(1) / AOE(4) 立即通过、<strong>不查目标</strong>；
     *       不是指向性(2) 跳过；指向性：目标不存在或已死 / 已逃 → 7001，否则通过（不查阵营，也不禁止选自己）；</li>
     *   <li>所有位号都认不出：通过。</li>
     * </ol>
     * 只看<strong>第一个认得出的位号</strong>，与出手期按「任一位号是 AOE」判群攻不同源（真表技能 1 的 [1, 2]，规格 §11.1 第 4 条）。
     * 位号 ≥ 32 时 C++ {@code 1u << bit} 是未定义行为，x86 与 Java 都按低 5 位移位，结果一致。
     */
    private int validateSkillTarget(SkillTable row, long targetId) {
        List<Integer> modes = row.getTargetingModeList();
        if (!modes.isEmpty() && targetId == 0) {
            return SKILL_INVALID_TARGET_ID;
        }
        for (int modeBit : modes) {
            int targetingMode = 1 << modeBit;
            if (targetingMode == BattleConstants.TARGETING_NO_TARGET_REQUIRED
                    || targetingMode == BattleConstants.TARGETING_AREA_OF_EFFECT) {
                return SUCCESS;
            }
            if (targetingMode != BattleConstants.TARGETING_TARGETED_SKILL) {
                continue;
            }
            BattleUnit target = ctx.findActor(targetId);
            if (target == null || !target.isActive()) {
                return SKILL_INVALID_TARGET_ID;
            }
            return SUCCESS;
        }
        return SUCCESS;
    }

    /**
     * 冷却（{@code CheckCooldown}，{@code engine.cpp:535-550}；规格 §4.4）：冷却 map 里任一项同时满足「剩余回合 ≠ 0、该技能有表行、
     * 其 cooldown_id 等于待施放技能的 cooldown_id」→ 7003。职业技能只看自己的 id，且不参与通用技能的共享冷却组。
     * 结果只是「存在与否」，与遍历顺序无关。
     */
    private int checkCooldown(BattleUnit actor, SkillTable row) {
        if (BattleRules.isClassSkill(row)) {
            return actor.state().getSkillCooldownRoundsOrDefault(row.getId(), 0) == 0 ? SUCCESS : SKILL_COOLDOWN_NOT_READY;
        }
        for (Map.Entry<Integer, Integer> cooling : actor.state().getSkillCooldownRoundsMap().entrySet()) {
            if (cooling.getValue() == 0) {
                continue;
            }
            Optional<SkillTable> coolingRow = ctx.data().skill(cooling.getKey());
            if (coolingRow.isPresent() && !BattleRules.isClassSkill(coolingRow.get())
                    && coolingRow.get().getCooldownId() == row.getCooldownId()) {
                return SKILL_COOLDOWN_NOT_READY;
            }
        }
        return SUCCESS;
    }

    /** 等级校验：恒通过（桩，与实时侧同口径，{@code engine.cpp:552-558}；规格 §11.1 第 10 条）。 */
    private int checkPlayerLevel(BattleUnit actor, SkillTable row) {
        return SUCCESS;
    }

    /**
     * 沉默许可（{@code CheckBuff}，{@code engine.cpp:560-591}；规格 §4.5）：
     * <ol>
     *   <li>身上没有沉默(31) 类型的 buff → 通过；</li>
     *   <li>SkillPermission 第 1 行（沉默）缺失 → 1002；</li>
     *   <li>对技能的每个 skill_type 位号依次：位号 ≥ 行宽 → 1002；格值 0（没填）→ 1002；格值不是 1000 → 原样返回格值；</li>
     *   <li>全部通过或 skill_type 为空 → 1000。</li>
     * </ol>
     * 有意差异 D5：C++ 把位号 {@code static_cast<int32_t>} 后当下标，≥ 2^31 时是负下标（未定义行为）；Java 按无符号比较判 1002，
     * 与 game-scene 一致。
     */
    private int checkBuff(BattleUnit actor, SkillTable row) {
        if (!ctx.actorHasBuffOfType(actor, BattleConstants.BUFF_TYPE_SILENCE)) {
            return SUCCESS;
        }
        Optional<SkillPermissionTable> permissionRow = ctx.data().skillPermission(BattleConstants.COMBAT_STATE_SILENCE);
        if (permissionRow.isEmpty()) {
            return INVALID_TABLE_DATA;
        }
        SkillPermissionTable permission = permissionRow.get();
        for (int skillTypeBit : row.getSkillTypeList()) {
            if (Integer.compareUnsigned(skillTypeBit, permission.getSkillTypeCount()) >= 0) {
                return INVALID_TABLE_DATA;
            }
            int cell = permission.getSkillType(skillTypeBit);
            // 0 是「这格没填」而不是任何 tip 码；原样回 0 会让客户端读成成功却没落账，坏表按坏表报
            if (cell == 0) {
                return INVALID_TABLE_DATA;
            }
            if (cell != SUCCESS) {
                return cell;
            }
        }
        return SUCCESS;
    }
}
