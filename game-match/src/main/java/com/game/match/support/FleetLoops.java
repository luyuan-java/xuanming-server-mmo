package com.game.match.support;

import com.game.common.release.ReleaseTrack;
import com.game.common.workshard.LoopLiveness;

/** 全服只该由稳定轨道做、又没有按 64 片分工的后台循环（主仓 {@code docs/design/release-track-gray-canary.md} §2.5）。 */
public final class FleetLoops {

    private FleetLoops() {
    }

    /** 这些循环在这个副本上跑不跑。金丝雀副本不跑，活性读数一并摘掉，免得被当成停摆；没接活性的传 null。 */
    public static boolean runHere(LoopLiveness... loops) {
        return runHere(ReleaseTrack.fromEnv(), loops);
    }

    static boolean runHere(ReleaseTrack track, LoopLiveness... loops) {
        if (track.runsGlobalBackgroundWork()) {
            return true;
        }
        for (LoopLiveness loop : loops) {
            if (loop != null) {
                loop.close();
            }
        }
        return false;
    }
}
