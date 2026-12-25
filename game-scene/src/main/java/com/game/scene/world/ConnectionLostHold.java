package com.game.scene.world;

/**
 * 断线保留与挂机月卡离线托管的常量与纯判定（主仓 {@code connection_lost_hold.h}、{@code docs/design/player-connection-lost-hold.md}）。
 *
 * <p>普通断线保留 25 秒，严格小于 login 的 30 秒断线租约：窗口外的重登不会撞上还没退出的旧实例。
 * 月卡有效的角色断线后转为离线托管，一直留到重连、月卡到期或可玩时段截止。
 *
 * <p>重连与顶号是同一条路：login 夺新的一代，本节点写回、让出，他带着新代重新加载。保留期间的意义是人还在场上、
 * 归属还在这里；旁人看不出他换过实例，见 {@link SceneWorld#onTakeoverRequested}。
 *
 * <p>月卡的事实源是本实体内存里的到期时刻（{@link ScenePlayer#afkPassExpiresAt()}），不读 Redis 里的投影：
 * 投影丢了，有月卡的人会被当成没有。
 */
public final class ConnectionLostHold {

    /** 普通断线保留窗口（秒）。 */
    public static final long HOLD_WINDOW_SECONDS = 25L;

    /** 托管在月卡到期前多少秒结束：扫描周期 1 秒 + 退出存盘余量 4 秒（主仓 {@code kHostingExitLead}）。 */
    public static final long HOSTING_EXIT_LEAD_SECONDS = 5L;

    /** 托管中没接上队长的队员，服务器多久替他重查一次跟随。 */
    public static final long HOSTED_FOLLOW_RECHECK_PERIOD_SECONDS = 15L;

    /** 托管中多久续一次在场心跳、重写一次归位信息；心跳活多久见 {@code HostedRoles.PRESENCE_TTL}。 */
    public static final long HOSTED_PRESENCE_HEARTBEAT_SECONDS = 20L;

    private ConnectionLostHold() {
    }

    /** 月卡还撑得起托管：离到期超过 {@link #HOSTING_EXIT_LEAD_SECONDS}，且没到可玩时段的截止时刻（0 = 不限）。 */
    static boolean passCoversHosting(long passExpiresAtSec, long minorPlayDeadlineMs, long nowUnixMs) {
        return !pastMinorDeadline(minorPlayDeadlineMs, nowUnixMs)
                && Math.floorDiv(nowUnixMs, 1000L) + HOSTING_EXIT_LEAD_SECONDS < passExpiresAtSec;
    }

    /** 该退出了：到了可玩时段的截止时刻，或不在托管中且满了普通窗口。 */
    static boolean shouldExit(long heldSeconds, boolean offlineHosted, long minorPlayDeadlineMs, long nowUnixMs) {
        return pastMinorDeadline(minorPlayDeadlineMs, nowUnixMs) || !offlineHosted && heldSeconds >= HOLD_WINDOW_SECONDS;
    }

    static boolean pastMinorDeadline(long minorPlayDeadlineMs, long nowUnixMs) {
        return minorPlayDeadlineMs > 0L && nowUnixMs >= minorPlayDeadlineMs;
    }

    /** 托管中错峰跟随重查槽位判定（每名玩家每 15 秒恰好命中 1 秒）。 */
    static boolean isHostedFollowRecheckDue(long playerId, long nowUnixSec) {
        return Long.remainderUnsigned(playerId + nowUnixSec, HOSTED_FOLLOW_RECHECK_PERIOD_SECONDS) == 0;
    }

    /** 挂在断线保留 / 离线托管玩家身上的纯内存运行态（不持久化，重连或退出即摘除）。 */
    public static final class State {
        private final long lostAtNanos;
        private final SessionKey lostSession;
        private boolean hostingStarted;
        private long lastProjectionRefreshSec;
        private long lastPresenceHeartbeatSec;

        State(long lostAtNanos, SessionKey lostSession) {
            this.lostAtNanos = lostAtNanos;
            this.lostSession = lostSession;
        }

        long lostAtNanos() {
            return lostAtNanos;
        }

        SessionKey lostSession() {
            return lostSession;
        }

        /** 托管开始过（月卡之后到期也不回头）；此刻还算不算托管中看 {@link ScenePlayer#offlineHosted}。 */
        public boolean hostingStarted() {
            return hostingStarted;
        }

        /** 开始那一刻心跳、归位信息与月卡投影都刚写过，从这里起算下一次。 */
        void startHosting(long nowUnixSec) {
            this.hostingStarted = true;
            this.lastPresenceHeartbeatSec = nowUnixSec;
            this.lastProjectionRefreshSec = nowUnixSec;
        }

        long lastProjectionRefreshSec() {
            return lastProjectionRefreshSec;
        }

        void setLastProjectionRefreshSec(long nowUnixSec) {
            this.lastProjectionRefreshSec = nowUnixSec;
        }

        long lastPresenceHeartbeatSec() {
            return lastPresenceHeartbeatSec;
        }

        void setLastPresenceHeartbeatSec(long nowUnixSec) {
            this.lastPresenceHeartbeatSec = nowUnixSec;
        }
    }
}
