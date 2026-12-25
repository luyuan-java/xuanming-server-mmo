package com.game.match.precheck;

import com.game.common.deadline.Deadline;
import com.game.match.port.PlayerStatusReader;
import com.game.proto.BattlePlayerSnapshot;
import com.game.proto.match.MatchMode;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 挂机月卡离线托管放行与成局盖章（对齐 Go {@code playercontract.OfflineHostedAllowed} 与 {@code gather.go:stampOfflineHosting}）。
 */
public final class OfflineHostedRules {

    private static final Logger log = LoggerFactory.getLogger(OfflineHostedRules.class);

    private OfflineHostedRules() {
    }

    /** 首领一律不放；PVE 组队放行；单人/未指定不放；其余 PVP 看 {@code pvpEnabled}（默认 false）。 */
    public static boolean allowed(MatchMode mode, int bossTrialKind, boolean pvpEnabled) {
        if (bossTrialKind != 0 || mode == null) {
            return false;
        }
        return switch (mode) {
            case MATCH_MODE_PVE_TEAM -> true;
            case MATCH_MODE_PVE_SOLO, MATCH_MODE_UNSPECIFIED, UNRECOGNIZED -> false;
            default -> pvpEnabled;
        };
    }

    public static boolean allowed(int modeValue, int bossTrialKind, boolean pvpEnabled) {
        return allowed(MatchMode.forNumber(modeValue), bossTrialKind, pvpEnabled);
    }

    /**
     * 成局备战后盖章：放行就写入月卡到期毫秒，战斗服在他中途断开时据此接管（读取失败只关掉本场的中途托管，不拦开战）。
     *
     * @return 空 = 这一局不许托管，scene 却说他正托管着（预检之后才断线）：与不在线同口径，点名请他出去，其余的人回队列。
     *         必须在落建房原件之前拒：托管中的快照没有 gate 路由，写进原件会让战斗服拒掉整局，全队冻结到终局才放
     */
    public static Optional<BattlePlayerSnapshot> stamp(BattlePlayerSnapshot snapshot, int modeValue, int bossTrialKind,
                                                       boolean pvpEnabled, PlayerStatusReader players, Deadline d) {
        BattlePlayerSnapshot.Builder builder = snapshot.toBuilder().setAfkHostingUntilMs(0L);
        if (!allowed(modeValue, bossTrialKind, pvpEnabled)) {
            return snapshot.getOfflineHosted() ? Optional.empty() : Optional.of(builder.build());
        }
        if (players == null) {
            return Optional.of(builder.build());
        }
        try {
            long untilMs = players.afkPassExpiryMs(snapshot.getPlayerId(), d);
            if (untilMs != 0L) {
                builder.setAfkHostingUntilMs(untilMs);
            }
        } catch (RuntimeException e) {
            log.error("[match] 读挂机月卡失败，关闭本场中途断线托管 player={}",
                    Long.toUnsignedString(snapshot.getPlayerId()), e);
        }
        return Optional.of(builder.build());
    }
}
