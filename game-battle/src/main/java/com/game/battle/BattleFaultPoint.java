package com.game.battle;

import com.game.common.RunMode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 战斗服故障点：点名开启的「到这一步就让进程立即退出」开关，给故障演练制造确定的崩溃时点（基线 {@code cpp/nodes/battle/battle_fault_point.h}，
 * 用途见 C++ 仓 {@code docs/design/smoke-only-defect-gates.md} 第 7 节 C「建房中」）。建房从收到请求到回应答只有几毫秒，从外面杀进程卡不准。
 *
 * <p>安全边界（fail-closed，同基线）：只在 dev / test 运行模式下生效，生产点了名也不开、打 ERROR 后照常启动；认不出的名字不开、打 ERROR；
 * 只在启动时读一次 {@value #PROPERTY}，运行期没有开关入口。
 */
public enum BattleFaultPoint {
    NONE("none"),
    /** 建房成功、应答还没回给 match 时退出：房间与计时器已建，开局公告与确认已交给出站口，match 等不到应答。 */
    CRASH_BEFORE_CREATE_BATTLE_REPLY("crash_before_create_battle_reply");

    /** 点名故障点的配置键（环境变量 {@code GAME_BATTLE_FAULT_POINT}）；没设或全是空白 = 不开。 */
    public static final String PROPERTY = "game.battle.fault-point";
    /** 触发时的进程退出码（同基线）：不和常见退出码重，事后从退出码也认得出。 */
    static final int EXIT_CODE = 86;

    private static final Logger log = LoggerFactory.getLogger(BattleFaultPoint.class);

    private final String wireName;

    BattleFaultPoint(String wireName) {
        this.wireName = wireName;
    }

    /** 先判运行模式、再认名字：生产模式下点了什么都不开。名字逐字比对，不猜。 */
    public static BattleFaultPoint resolve(String raw, RunMode mode) {
        String name = raw == null ? "" : raw.strip();
        if (name.isEmpty()) {
            return NONE;
        }
        if (mode == RunMode.PROD) {
            log.error("[FaultPoint] {} is set but game.run-mode is not dev or test; fault points stay disabled", PROPERTY);
            return NONE;
        }
        if (name.equals(CRASH_BEFORE_CREATE_BATTLE_REPLY.wireName)) {
            return CRASH_BEFORE_CREATE_BATTLE_REPLY;
        }
        log.error("[FaultPoint] unknown fault point name in {}; fault points stay disabled", PROPERTY);
        return NONE;
    }

    /** 开启时打 WARN，另往 stderr 直写同一行：演练脚本认的是 stderr 这一行（基线原文，改了要同步）。 */
    void announceArmed() {
        String line = "[FaultPoint] armed: " + wireName + " -- this process exits on purpose when the point is reached (fault drill only)";
        log.warn(line);
        System.err.println(line);
    }

    /** 触发：往 stderr 写一行后立即退出，不跑关机钩子、不刷日志缓冲（就是要像崩溃）。 */
    void exitProcessNow(long battleId) {
        System.err.println(firedLine(battleId));
        System.err.flush();
        Runtime.getRuntime().halt(EXIT_CODE);
    }

    /** 触发行：演练脚本认的原文（同基线，改了要同步）。 */
    String firedLine(long battleId) {
        return "[FaultPoint] " + wireName + " fired: battle_id=" + Long.toUnsignedString(battleId)
                + "; exiting the process now to simulate a crash";
    }
}
