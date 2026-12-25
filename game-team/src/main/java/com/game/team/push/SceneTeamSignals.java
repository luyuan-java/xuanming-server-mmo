package com.game.team.push;

import com.game.common.deadline.Deadline;

/** 提交后的场景提示，运行在独立有界工作池；失败不能改变已提交的组队回包。 */
@FunctionalInterface
public interface SceneTeamSignals {
    SceneTeamSignals NONE = (player, follow, deadline) -> false;

    /**
     * @return false = 玩家不在任何场景里，不用通知
     * @throws Deadline.DependencyException 定位或调用失败、超出预算、目标实例没有接受
     */
    boolean refresh(long playerId, boolean follow, Deadline deadline);
}
