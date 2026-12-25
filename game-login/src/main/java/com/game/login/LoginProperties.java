package com.game.login;

import com.game.login.handler.EnterGameHandler;
import com.game.login.token.RedisLoginTokens;
import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

/**
 * game-login 业务配置（{@code game.login.*}）。缺省值按 fail-closed 取：不写 {@code mode} 即 {@code prod}（关闭开发口令）。
 *
 * @param mode                  {@code dev} 启用开发口令认证；{@code prod} 关闭开发口令（生产 Argon2id 口令另由 {@code game.login.auth.password.enabled} 打开，都没开时口令登录一律失败）
 * @param devAccountPrefixes    开发口令认证允许的账号前缀
 * @param maxPlayersPerAccount  每账号角色上限（mmorpg 默认 5）
 * @param workerThreads         阻塞工作线程数（MySQL 等阻塞 I/O 都在这组线程上跑，不占 Dubbo 线程）
 * @param workerQueueCapacity   工作队列上限；满了直接拒绝（回「服务不可用」），不无限堆积
 * @param sceneAssignTimeout    进游戏时等 scene-manager 分配结果的兜底上限；登录期重定向（GO-5）等签票也用它；
 *                              再按 {@code enterGameBudget} 的剩余收紧
 * @param ownerClaimWait        进游戏夺取玩家数据归属时，归属仍被上一个写者持有，一次请求里最多等它释放多久（期间退避重试），
 *                              之后先受理、由 gate 隔一会儿重发接着等（{@code EnterGameHandler} 类注释「等归属」）；
 *                              截止不晚于 {@code enterGameBudget}
 * @param enterGameBudget       一次 EnterGame 从 login 受理这条请求开始算（含工作队列排队）的时间预算：等 scene-manager（签票、分配）按剩余预算收紧，
 *                              用完就不再发起调用、不再夺权。必须小于 gate 调 login 的 Dubbo 超时（game-gate
 *                              {@code dubbo.consumer.timeout}，5s）：gate 到点回 1003 之后迟到的应答被丢弃，那时夺到的归属没人接，
 *                              玩家要等租约（30s）过期才能再进
 * @param accessTokenTtl        access token 有效期（基线 2h）
 * @param refreshTokenTtl       refresh token 有效期（基线 720h）
 * @param maxDevicesPerAccount  每账号处于「已登录、未进游戏」窗口的连接上限（基线 3，超出回 2024）
 * @param deviceSessionTtl      一次设备登记的有效期（基线 SessionExpireMin = 30 分钟；没注销干净的按它自愈）
 * @param refreshReuseGrace     旧 refresh token 被轮换后仍可重放的宽限窗口（基线 TokenConfig.RefreshReuseGrace，缺省 30s）：
 *                              窗口内同一旧 token 再来，返回同一对新令牌；0 = 严格一次性；上限
 *                              {@link RedisLoginTokens#MAX_REFRESH_REUSE_GRACE}、整毫秒，越界拒绝启动
 * @param refreshReuseRevoke    已轮换的旧 refresh 再次出现（窗口外，或窗口内而它的后继已被轮换走）时吊销它所在的令牌家族
 *                              （基线 TokenConfig.RefreshReuseRevoke，缺省 true）；
 *                              false = 只观测（照常检测、记日志，不吊销）。refresh 有效期不得短于 access：家族记录跟着 refresh 走，
 *                              家族结束后它签出的 access 会被提前判无效
 */
@ConfigurationProperties("game.login")
public record LoginProperties(
        String mode,
        List<String> devAccountPrefixes,
        Integer maxPlayersPerAccount,
        Integer workerThreads,
        Integer workerQueueCapacity,
        Duration sceneAssignTimeout,
        Duration ownerClaimWait,
        Duration enterGameBudget,
        Duration accessTokenTtl,
        Duration refreshTokenTtl,
        Integer maxDevicesPerAccount,
        Duration deviceSessionTtl,
        Duration refreshReuseGrace,
        Boolean refreshReuseRevoke) {

    public static final String MODE_DEV = "dev";
    public static final String MODE_PROD = "prod";

    @ConstructorBinding
    public LoginProperties {
        mode = mode == null || mode.isBlank() ? MODE_PROD : mode.strip();
        if (!MODE_DEV.equals(mode) && !MODE_PROD.equals(mode)) {
            throw new IllegalArgumentException("game.login.mode 只能是 dev 或 prod: " + mode);
        }
        devAccountPrefixes = devAccountPrefixes == null || devAccountPrefixes.isEmpty()
                ? List.of("robot_", "dev_")
                : List.copyOf(devAccountPrefixes);
        maxPlayersPerAccount = positiveOr(maxPlayersPerAccount, 5, "max-players-per-account");
        workerThreads = positiveOr(workerThreads, 16, "worker-threads");
        workerQueueCapacity = positiveOr(workerQueueCapacity, 1024, "worker-queue-capacity");
        if (sceneAssignTimeout == null) {
            sceneAssignTimeout = Duration.ofSeconds(5);
        } else if (sceneAssignTimeout.isNegative() || sceneAssignTimeout.isZero()) {
            throw new IllegalArgumentException("game.login.scene-assign-timeout 必须为正: " + sceneAssignTimeout);
        }
        if (ownerClaimWait == null) {
            ownerClaimWait = Duration.ofSeconds(3);
        } else if (ownerClaimWait.isNegative()) {
            throw new IllegalArgumentException("game.login.owner-claim-wait 不能为负: " + ownerClaimWait);
        }
        enterGameBudget = positiveOr(enterGameBudget, EnterGameHandler.DEFAULT_ENTER_BUDGET, "enter-game-budget");
        accessTokenTtl = positiveOr(accessTokenTtl, Duration.ofHours(2), "access-token-ttl");
        refreshTokenTtl = positiveOr(refreshTokenTtl, Duration.ofHours(720), "refresh-token-ttl");
        if (refreshTokenTtl.compareTo(accessTokenTtl) < 0) {
            throw new IllegalArgumentException("game.login.refresh-token-ttl 不得短于 access-token-ttl: "
                    + refreshTokenTtl + " < " + accessTokenTtl);
        }
        maxDevicesPerAccount = positiveOr(maxDevicesPerAccount, 3, "max-devices-per-account");
        deviceSessionTtl = positiveOr(deviceSessionTtl, Duration.ofMinutes(30), "device-session-ttl");
        if (refreshReuseGrace == null) {
            refreshReuseGrace = Duration.ofSeconds(30);
        } else if (refreshReuseGrace.isNegative() || refreshReuseGrace.compareTo(RedisLoginTokens.MAX_REFRESH_REUSE_GRACE) > 0) {
            throw new IllegalArgumentException("game.login.refresh-reuse-grace 必须在 [0, "
                    + RedisLoginTokens.MAX_REFRESH_REUSE_GRACE + "] 内: " + refreshReuseGrace);
        } else if (refreshReuseGrace.toNanos() % 1_000_000L != 0) {
            throw new IllegalArgumentException("game.login.refresh-reuse-grace 必须是整毫秒: " + refreshReuseGrace);
        }
        if (refreshReuseRevoke == null) {
            refreshReuseRevoke = Boolean.TRUE;
        }
    }

    /** 保留现有显式构造调用（宽限窗口与重用吊销取缺省）；生产 Spring 只绑定完整构造器。 */
    public LoginProperties(String mode, List<String> devAccountPrefixes, Integer maxPlayersPerAccount, Integer workerThreads,
                           Integer workerQueueCapacity, Duration sceneAssignTimeout, Duration ownerClaimWait,
                           Duration enterGameBudget, Duration accessTokenTtl, Duration refreshTokenTtl,
                           Integer maxDevicesPerAccount, Duration deviceSessionTtl) {
        this(mode, devAccountPrefixes, maxPlayersPerAccount, workerThreads, workerQueueCapacity, sceneAssignTimeout,
                ownerClaimWait, enterGameBudget, accessTokenTtl, refreshTokenTtl, maxDevicesPerAccount, deviceSessionTtl, null);
    }

    /** 保留现有显式构造调用（重用吊销取缺省）。 */
    public LoginProperties(String mode, List<String> devAccountPrefixes, Integer maxPlayersPerAccount, Integer workerThreads,
                           Integer workerQueueCapacity, Duration sceneAssignTimeout, Duration ownerClaimWait,
                           Duration enterGameBudget, Duration accessTokenTtl, Duration refreshTokenTtl,
                           Integer maxDevicesPerAccount, Duration deviceSessionTtl, Duration refreshReuseGrace) {
        this(mode, devAccountPrefixes, maxPlayersPerAccount, workerThreads, workerQueueCapacity, sceneAssignTimeout,
                ownerClaimWait, enterGameBudget, accessTokenTtl, refreshTokenTtl, maxDevicesPerAccount, deviceSessionTtl,
                refreshReuseGrace, null);
    }

    public boolean devMode() {
        return MODE_DEV.equals(mode);
    }

    private static Duration positiveOr(Duration value, Duration fallback, String name) {
        if (value == null) {
            return fallback;
        }
        if (value.isNegative() || value.isZero()) {
            throw new IllegalArgumentException("game.login." + name + " 必须为正: " + value);
        }
        return value;
    }

    private static int positiveOr(Integer value, int fallback, String name) {
        if (value == null) {
            return fallback;
        }
        if (value <= 0) {
            throw new IllegalArgumentException("game.login." + name + " 必须为正: " + value);
        }
        return value;
    }
}
