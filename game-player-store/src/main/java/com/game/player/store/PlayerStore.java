package com.game.player.store;

import com.game.player.store.audit.AuditOutboxEntry;
import com.game.player.store.state.PlayerState;
import com.game.common.player.SceneAdmissionAuthority;
import com.game.common.workshard.WorkShard;
import com.game.proto.common.base.RoleAdmissionIdentity;
import com.google.protobuf.InvalidProtocolBufferException;
import java.sql.SQLException;
import java.text.Normalizer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionTimedOutException;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 账号与玩家持久化的唯一入口。
 *
 * <p>不变量：
 * <ul>
 *   <li>玩家名全服唯一且<b>大小写不敏感</b>：唯一索引建在 {@code name_key} 上，键只由 {@link #nameKey} 计算
 *       （调用方传展示名，拿不到也填不了键）；重名以 {@link CreateResult#NAME_TAKEN} 返回，不抛异常；</li>
 *   <li>建角撞到名字以外的唯一约束（只可能是主键 {@code player_id}）是不变量被破坏（雪花发号重号），
 *       抛 {@link IllegalStateException}，绝不伪装成重名；</li>
 *   <li>每账号角色数上限由 {@link #createPlayerWithinCap} 在数据库事务里保证（账号行锁），多个 login 实例并发建角也突破不了；</li>
 *   <li><b>玩家数据归属</b>（{@code owner_epoch} 围栏 + 释放标记 + 租约）：见下。</li>
 * </ul>
 *
 * <p><b>归属协议</b>（architecture.md §7）：
 * <ol>
 *   <li>进游戏时 login 调 {@link #claimOwnership}：只有上一个写者<b>已释放</b>（最终写回落库）或它的<b>租约已过期</b>
 *       （写者进程死了 / 与库失联超过 {@link #OWNER_LEASE}）时，epoch 才加一并由新写者持有；否则返回
 *       {@link ClaimResult.Held}，调用方稍后重试。这样上一个写者的最终写回一定先于新写者的加载落库，
 *       不会被新 epoch 的围栏拒掉；</li>
 *   <li>持有期间写者（scene）每 {@link #OWNER_LEASE} 的 1/3 调一次 {@link #renewOwnerLeases} 续约；续不上的归属已被别人夺走，
 *       写者必须立刻丢弃内存实例（它的写回只会被围栏拒绝）；</li>
 *   <li>持有期间写者可用 {@link #saveStateHeld} 在线存盘（不释放）；离开时用 {@link #saveStateAndRelease} 写回并释放；
 *       没进成场景（进场失败 / 取消 / 从未送达）用
 *       {@link #releaseOwnership} 只释放。都带 epoch 围栏，旧写者碰不到新 epoch；</li>
 *   <li>跨节点换图时持有者用 {@link #handOffOwnership} <b>原子交出</b>：一笔事务里带围栏写回冻结快照、epoch 加一、保持未释放、
 *       给新租约。提交即同时证明「最终状态已落库」与「从此只有新 epoch 的持有者能写」，释放与夺权之间没有可被第三方夺走的窗口。
 *       任何时刻库里仍只有一个写者（交出之后、目标节点加载之前没有写者）。结局不明时用 {@link #probeOwnership} 加锁读探测。
 *       跨 zone 传送用同一笔事务的另一种模式 {@link HandOffMode#RELEASE}（批次 5.4）：新 epoch 同时释放，库里没有持有者，
 *       目标 zone 的 login 按第 1 步夺权立即成功。</li>
 * </ol>
 * 租约用各进程的墙钟（login 判过期、scene 续约、交出的安全边际）：各进程时钟偏差必须远小于 {@link #OWNER_LEASE} 与交出安全边际
 * （部署要求 NTP）。
 *
 * <p>所有方法都是阻塞 I/O，调用方不得在 Netty I/O 线程或场景逻辑线程上直接调用。
 */
public class PlayerStore {

    private static final Logger log = LoggerFactory.getLogger(PlayerStore.class);

    /** 写者归属租约的时长；写者每 1/3 续约一次。夺权时间窗与写者失联判定都以它为准，只有这一个出处。 */
    public static final Duration OWNER_LEASE = Duration.ofSeconds(30);
    /** 最终存档的收据（OPEN / APPLIED）保留多久；到点仍是当前归属代的再留一个周期。 */
    static final Duration FINAL_RECEIPT_RETENTION = Duration.ofDays(7);
    /** 一笔续约事务最多带多少人：要先一行一行锁住他们的玩家行，人越多，先锁住的那几行让别人等得越久。 */
    static final int RENEW_BATCH = 50;
    /** 一条 SQL 最多写多少行审计。 */
    private static final int AUDIT_INSERT_BATCH = 500;

    /** 名字唯一索引名（schema 里的 {@code uk_player_name_key}）；靠它从重键异常里认出「重名」。 */
    static final String NAME_KEY_INDEX = "uk_player_name_key";
    /** MySQL ER_DUP_ENTRY。 */
    private static final int MYSQL_DUPLICATE_ENTRY = 1062;
    private static final String DUPLICATE_KEY_MARKER = "for key '";

    private final PlayerMapper mapper;
    private final LongSupplier clockMs;
    /** 交出、探测与带时限的建角 / 夺权用编程式事务（带超时）；null = 本实例不支持这些（只用于不连库的单测）。 */
    private final PlatformTransactionManager transactions;
    /** 单调时钟（纳秒）：只用于带时限的建角 / 夺权在进事务时与提交前复核调用方截止。 */
    private final LongSupplier nanoClock;
    private final javax.sql.DataSource routeSource;

    /**
     * 不支持交出 / 探测 / 带时限的建角与夺权（{@link #handOffOwnership}、{@link #probeOwnership}、
     * 带 {@code timeout} 的 {@link #createPlayerWithinCap} / {@link #claimOwnership} 抛 {@link IllegalStateException}）；只用于不连库的单测。
     */
    public PlayerStore(PlayerMapper mapper, LongSupplier clockMs) {
        this(mapper, clockMs, null);
    }

    /**
     * @param transactions 与 {@code mapper} 同一数据源的事务管理器：交出、探测与带时限的建角 / 夺权要给事务设超时
     *                     （语句超时由 MyBatis 从事务剩余时间推出），注解式事务做不到按调用给时限
     */
    public PlayerStore(PlayerMapper mapper, LongSupplier clockMs, PlatformTransactionManager transactions) {
        this(mapper, clockMs, transactions, System::nanoTime);
    }

    /**
     * 同上；单调时钟可注入（测试用：让调用方截止在事务中途到点）。
     *
     * @param nanoClock 单调时钟（纳秒），只用于带时限的建角 / 夺权复核调用方截止
     */
    PlayerStore(PlayerMapper mapper, LongSupplier clockMs, PlatformTransactionManager transactions, LongSupplier nanoClock) {
        this.mapper = mapper;
        this.clockMs = clockMs;
        this.transactions = transactions;
        this.routeSource = transactions instanceof org.springframework.jdbc.datasource.DataSourceTransactionManager jdbc ? jdbc.getDataSource() : null;
        this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock");
    }

    /**
     * 名字唯一键：NFKC → 去首尾空白 → {@link Locale#ROOT} 小写。「Alice」「alice」「ＡＬＩＣＥ」得到同一个键。
     * 这是唯一键的唯一出处；比较「两个名字是否算同名」也必须用它。
     *
     * @throws IllegalArgumentException name 为 null
     */
    public static String nameKey(String name) {
        if (name == null) {
            throw new IllegalArgumentException("name 不能为 null");
        }
        return Normalizer.normalize(name, Normalizer.Form.NFKC).strip().toLowerCase(Locale.ROOT);
    }

    public void ensureAccount(String account) {
        mapper.insertAccountIfAbsent(account, clockMs.getAsLong());
    }

    public List<PlayerRow> listPlayers(String account) {
        return mapper.selectByAccount(account);
    }

    /** 账号的口令记录（生产口令认证用，只读）；账号不存在为空。 */
    public Optional<AccountPassword> findAccountPassword(String account) {
        return Optional.ofNullable(mapper.selectAccountPassword(account));
    }

    public int countPlayers(String account) {
        return mapper.countByAccount(account);
    }

    /**
     * 归属区在这几个区里的现有角色总数；一个合过服的区要传它的全部原始区（{@code MergedZoneResolver#memberZonesOf}）。
     * 注销删掉的角色不再计入（行已物理删除；mmorpg 数的是 {@code player_route}，删角不减）。
     */
    public long countByZones(Collection<Integer> zoneIds) {
        return mapper.countByZones(zoneIds.stream().map(Integer::toUnsignedLong).toList());
    }

    public Optional<PlayerRow> findPlayer(long playerId) {
        return Optional.ofNullable(mapper.selectById(playerId));
    }

    // ---------------------------------------------------------------- 实名认证、账号注销与渠道身份

    /** 注销冷却期上限（30 天，同权威主仓 {@code MaxDeletionCoolingOff}）。 */
    public static final Duration MAX_DELETION_COOLING_OFF = Duration.ofDays(30);
    /** 执行者单次认领上限。 */
    public static final int MAX_DELETION_CLAIM = 32;

    /** 注销申请 / 撤销的结果状态。 */
    public enum AccountDeletionStatus {
        OK,
        NOT_FOUND,
        BLOCKED,
        TOO_LATE,
        RETRY
    }

    /** 预检阻断条目。 */
    public record DeletionBlocker(long playerId, String reason) {
    }

    /** 申请或撤销注销的权威结果。 */
    public record AccountDeletionOutcome(
            AccountDeletionStatus status,
            AccountLifecycle lifecycle,
            List<DeletionBlocker> blockers) {
        public AccountDeletionOutcome {
            blockers = blockers == null ? List.of() : List.copyOf(blockers);
        }
    }

    /** 收尾注销的结果；{@code remainingRoles} 含角色已删、各服务的数据还没清完的。 */
    public record FinishDeletionOutcome(boolean done, int remainingRoles) {
    }

    /** 角色删除状态（供注销执行器逐角推进）。 */
    public enum RoleRemovalStatus {
        REMOVED,
        NOT_FOUND,
        NOT_OWNER,
        BUSY,
        BLOCKED
    }

    /**
     * 读取账号实名与注销生命周期；{@code createIfAbsent=true} 时若不存在则创建，且新建时顺带查询历史注销回执。
     * {@code createIfAbsent=false} 时不存在返回空（用于 {@code access_token} 路径，防止已注销账号被旧令牌复活）。
     */
    @Transactional
    public Optional<AccountLifecycle> readAccountLifecycle(String account, boolean createIfAbsent) {
        Objects.requireNonNull(account, "account");
        AccountLifecycle row = mapper.selectAccountLifecycle(account);
        boolean created = false;
        if (row == null) {
            if (!createIfAbsent) {
                return Optional.empty();
            }
            created = mapper.insertAccountIfAbsent(account, clockMs.getAsLong()) == 1;
            row = mapper.selectAccountLifecycle(account);
            if (row == null) {
                return Optional.empty();
            }
        }
        if (created) {
            Long prev = mapper.selectDeletionReceiptMs(accountDigest(account));
            if (prev != null && prev > 0) {
                return Optional.of(row.withPreviousDeletedMs(prev));
            }
        }
        return Optional.of(row);
    }

    /**
     * 一次性原子绑定实名 {@code pi}（只写空列）：成功或重放同一 {@code pi} 返回该 {@code pi}；
     * 已绑定其他 {@code pi} 返回库中已有 {@code pi}；账号不存在返回空串。
     */
    @Transactional
    public String setAccountRealName(String account, String pi) {
        if (account == null || account.isBlank() || pi == null || pi.isBlank()) {
            throw new IllegalArgumentException("account 与 pi 均不能为空");
        }
        AccountLifecycle locked = mapper.selectAccountLifecycleForUpdate(account);
        if (locked == null) {
            return "";
        }
        if (!locked.realNamePi().isEmpty()) {
            return locked.realNamePi();
        }
        mapper.setAccountRealNameIfEmpty(account, pi);
        AccountLifecycle after = mapper.selectAccountLifecycle(account);
        return after == null ? "" : after.realNamePi();
    }

    /** 客服重置实名；返回账号是否存在及重置前是否已实名。 */
    public record ResetRealNameOutcome(boolean found, boolean hadRealName) {
    }

    @Transactional
    public ResetRealNameOutcome resetAccountRealName(String account) {
        if (account == null || account.isBlank()) {
            return new ResetRealNameOutcome(false, false);
        }
        AccountLifecycle locked = mapper.selectAccountLifecycleForUpdate(account);
        if (locked == null) {
            return new ResetRealNameOutcome(false, false);
        }
        boolean had = !locked.realNamePi().isEmpty();
        if (had) {
            mapper.clearAccountRealName(account);
        }
        return new ResetRealNameOutcome(true, had);
    }

    /** 查询角色所属账号的实名 {@code pi}（未实名或角色不存在返回空串）。 */
    public String findRealNamePiByPlayerId(long playerId) {
        String pi = mapper.selectRealNamePiByPlayerId(playerId);
        return pi == null ? "" : pi;
    }

    /**
     * 记录账号的渠道身份档案；没变化时只有一次无锁读，登录路径不碰行锁。
     *
     * <p>要写时先锁账号行，账号已不在就不写：注销收尾（{@link #finishAccountDeletion}）在同一把锁里把账号行和这一行一起删，
     * 读过账号、还没写身份的登录落在收尾之后，不会给已注销的人留下一行没有主人的 open_id。
     */
    public void upsertAccountChannelIdentity(String account, String channel, String openId) {
        if (account == null || account.isBlank()) {
            return;
        }
        String loginChannel = channel == null ? "" : channel;
        String loginOpenId = openId == null ? "" : openId;
        AccountChannelIdentity stored = mapper.selectChannelIdentityByAccount(account);
        if (stored != null && stored.channel().equals(loginChannel)
                && (loginOpenId.isEmpty() || stored.openId().equals(loginOpenId))) {
            return;
        }
        transaction(Duration.ofSeconds(3)).executeWithoutResult(status -> {
            if (mapper.selectAccountLifecycleForUpdate(account) != null) {
                mapper.upsertAccountChannelIdentity(account, loginChannel, loginOpenId, clockMs.getAsLong());
            }
        });
    }

    /** 按角色号查询其所属账号最近一次登录的渠道身份。 */
    public Optional<AccountChannelIdentity> findPlayerChannelIdentity(long playerId) {
        return Optional.ofNullable(mapper.selectChannelIdentityByPlayerId(playerId));
    }

    /** 按账号名查询最近一次登录的渠道身份（建角阶段角色尚未发号时使用）。 */
    public Optional<AccountChannelIdentity> findAccountChannelIdentity(String account) {
        if (account == null || account.isEmpty()) {
            return Optional.empty();
        }
        return Optional.ofNullable(mapper.selectChannelIdentityByAccount(account));
    }

    /**
     * 申请账号注销：预检全部角色挂起后，在账号行锁内原子迁移 {@code 0 -> 1} 并记录冷静期截止时刻。
     * 重复申请原样返回当前状态与原到期时刻（不刷新冷静期）。
     */
    @Transactional
    public AccountDeletionOutcome requestAccountDeletion(String account, int source, Duration coolingOff,
                                                         RoleDeletionPrecheck precheck) {
        if (account == null || account.isBlank()
                || (source != AccountLifecycle.SOURCE_USER && source != AccountLifecycle.SOURCE_ADMIN)
                || coolingOff == null || coolingOff.isNegative() || coolingOff.compareTo(MAX_DELETION_COOLING_OFF) > 0) {
            throw new IllegalArgumentException("非法注销申请参数");
        }
        RoleDeletionPrecheck check = precheck == null ? RoleDeletionPrecheck.SQL_FULL : precheck;
        AccountLifecycle locked = mapper.selectAccountLifecycleForUpdate(account);
        if (locked == null) {
            return new AccountDeletionOutcome(AccountDeletionStatus.NOT_FOUND, null, List.of());
        }
        if (locked.deletionState() != AccountLifecycle.DELETION_NONE) {
            return new AccountDeletionOutcome(AccountDeletionStatus.OK, locked, List.of());
        }
        List<PlayerRow> roles = mapper.selectByAccount(account);
        boolean includeSelfService = source == AccountLifecycle.SOURCE_USER;
        List<DeletionBlocker> blockers = new ArrayList<>();
        for (PlayerRow role : roles) {
            long pid = role.getPlayerId();
            if (role.getTradeListingId() != 0) {
                blockers.add(new DeletionBlocker(pid, RoleDeletionPrecheck.BLOCKER_ROLE_LISTED));
                continue;
            }
            if (mapper.selectBlockingFinalEpoch(pid) != null) {
                blockers.add(new DeletionBlocker(pid, RoleDeletionPrecheck.BLOCKER_PENDING));
                continue;
            }
            List<String> extra = runPrecheck(check, pid, includeSelfService);
            if (extra == null) {
                return new AccountDeletionOutcome(AccountDeletionStatus.RETRY, null, List.of());
            }
            for (String reason : extra) {
                blockers.add(new DeletionBlocker(pid, (reason == null || reason.isBlank())
                        ? RoleDeletionPrecheck.BLOCKER_PENDING : reason));
            }
        }
        if (!blockers.isEmpty()) {
            return new AccountDeletionOutcome(AccountDeletionStatus.BLOCKED, locked, blockers);
        }
        long now = clockMs.getAsLong();
        long executeAfter = now + coolingOff.toMillis();
        mapper.markAccountDeletionPending(account, now, executeAfter, source);
        AccountLifecycle after = mapper.selectAccountLifecycle(account);
        return new AccountDeletionOutcome(AccountDeletionStatus.OK, after, List.of());
    }

    /** 撤销注销：冷静期（1）原子回滚至正常（0）；正常（0）幂等成功；执行中（2）拒绝 {@code TOO_LATE}。 */
    @Transactional
    public AccountDeletionOutcome cancelAccountDeletion(String account) {
        if (account == null || account.isBlank()) {
            return new AccountDeletionOutcome(AccountDeletionStatus.NOT_FOUND, null, List.of());
        }
        AccountLifecycle locked = mapper.selectAccountLifecycleForUpdate(account);
        if (locked == null) {
            return new AccountDeletionOutcome(AccountDeletionStatus.NOT_FOUND, null, List.of());
        }
        if (locked.deletionState() == AccountLifecycle.DELETION_DELETING) {
            return new AccountDeletionOutcome(AccountDeletionStatus.TOO_LATE, locked, List.of());
        }
        if (locked.deletionState() == AccountLifecycle.DELETION_PENDING) {
            mapper.cancelAccountDeletionPending(account);
        }
        AccountLifecycle after = mapper.selectAccountLifecycle(account);
        return new AccountDeletionOutcome(AccountDeletionStatus.OK, after, List.of());
    }

    /** 认领一批冷静期已满或执行租约过期的注销账号，将状态推进到 {@code DELETING(2)} 并写入新租约。 */
    @Transactional
    public List<String> claimDueAccountDeletions(int limit, Duration lease) {
        if (limit < 1 || limit > MAX_DELETION_CLAIM || lease == null || lease.isNegative() || lease.isZero()) {
            throw new IllegalArgumentException("非法认领参数");
        }
        long now = clockMs.getAsLong();
        long leaseUntil = now + lease.toMillis();
        List<String> due = mapper.selectDueDeletionAccounts(now, limit);
        List<String> claimed = new ArrayList<>(due.size());
        for (String account : due) {
            if (mapper.claimDeletionAccount(account, now, leaseUntil) == 1) {
                claimed.add(account);
            }
        }
        return claimed;
    }

    /**
     * 注销执行器逐角清理：在角色行锁事务内确认归属仍为该账号、无活跃写者（已释放或租约过期）、无交易冻结、
     * 无未决最终存档且通过跨域角色栅栏，然后写下待清名单（{@code account_role_removal}），
     * 再删除角色及其存档、最终存档快照与旧名保护记录。名单与删角色同一个事务：角色没了，名单就一定在。
     */
    @Transactional
    public RoleRemovalStatus removeRoleForDeletion(String account, long playerId, RoleDeletionPrecheck precheck) {
        RoleDeletionPrecheck check = precheck == null ? RoleDeletionPrecheck.SQL_FULL : precheck;
        OwnerState owner = lockedOwner(playerId);
        if (owner == null) {
            return RoleRemovalStatus.NOT_FOUND;
        }
        PlayerRow row = mapper.selectById(playerId);
        if (row == null) {
            return RoleRemovalStatus.NOT_FOUND;
        }
        if (!account.equals(row.getAccount())) {
            return RoleRemovalStatus.NOT_OWNER;
        }
        long now = clockMs.getAsLong();
        if (!owner.released() && owner.leaseUntil() >= now) {
            return RoleRemovalStatus.BUSY;
        }
        if (row.getTradeListingId() != 0 || mapper.selectBlockingFinalEpoch(playerId) != null) {
            return RoleRemovalStatus.BLOCKED;
        }
        List<String> extra = runPrecheck(check, playerId, false);
        if (extra == null || !extra.isEmpty()) {
            // 逾期没删掉时运维照这一行去对应的服务处理；null 是预检没查成
            log.info("role removal blocked player={} blockers={}", Long.toUnsignedString(playerId), extra);
            return RoleRemovalStatus.BLOCKED;
        }
        mapper.insertRoleRemoval(playerId, account, row.getOwnerRevision(), now);
        mapper.deletePlayerState(playerId);
        mapper.deletePlayerFinalSaves(playerId);
        mapper.deleteNameHoldsByOwner(playerId);
        if (mapper.deletePlayerForAccount(playerId, account) != 1) {
            throw new IllegalStateException("持角色行锁删角却没有删到，整笔回滚 player=" + Long.toUnsignedString(playerId));
        }
        return RoleRemovalStatus.REMOVED;
    }

    /** 账号名下已删、但各服务的数据还没清完的角色号（待清名单，见 {@link #removeRoleForDeletion}）。 */
    public List<Long> listUnsettledRemovals(String account) {
        return mapper.selectRoleRemovals(account);
    }

    /**
     * 待清名单里账号没在注销的角色号，最老的在前。运维摘孤儿角色也走 {@link #removeRoleForDeletion}，账号却照旧在用，
     * 注销执行器按账号认领轮不到它们，要单独取。
     */
    public List<Long> listRemovalsOutsideDeletion(int limit) {
        return mapper.selectRoleRemovalsOutsideDeletion(limit);
    }

    /** 这名已删角色在各服务的数据都清完了：从待清名单里去掉。重复调用无害。 */
    public void settleRemoval(long playerId) {
        mapper.deleteRoleRemoval(playerId);
    }

    /**
     * 注销积压的读数。
     *
     * @param overdueAccounts    冷静期满了很久还没删完的账号数，数到 1 万为止
     * @param oldestRemovalAgeMs 待清名单里最老一条等了多久（毫秒）；名单是空的为 0
     */
    public record DeletionBacklog(long overdueAccounts, long oldestRemovalAgeMs) {
    }

    /** 数一次注销积压；{@code overdueAfter} = 冷静期满多久还没删完才算逾期。 */
    public DeletionBacklog readDeletionBacklog(Duration overdueAfter) {
        long now = clockMs.getAsLong();
        Long oldestStart = mapper.selectOldestRoleRemovalStart();
        return new DeletionBacklog(mapper.countDeletionsDueBefore(now - overdueAfter.toMillis()),
                oldestStart == null ? 0L : Math.max(0L, now - oldestStart));
    }

    /**
     * 收尾注销：锁账号行，确认处于 {@code DELETING(2)}、名下已无任何角色且待清名单为空，写入只含账号 SHA-256 摘要的回执，
     * 并删除 {@code account}、{@code account_channel_identity}（open_id）与 {@code account_role_tradable_quota} 行。
     * 账号已不在则幂等返回 {@code done=true}。
     */
    @Transactional
    public FinishDeletionOutcome finishAccountDeletion(String account) {
        AccountLifecycle locked = mapper.selectAccountLifecycleForUpdate(account);
        if (locked == null) {
            return new FinishDeletionOutcome(true, 0);
        }
        if (locked.deletionState() != AccountLifecycle.DELETION_DELETING) {
            throw new IllegalStateException("账号不在 DELETING 状态，拒绝收尾: state=" + locked.deletionState());
        }
        // 先数角色、后数名单：删角在同一次提交里「角色少一名、名单多一行」，这个次序夹在中间也至少数到一边；反过来会两边都数不到。
        int remaining = mapper.countByAccount(account);
        remaining += mapper.selectRoleRemovals(account).size();
        if (remaining > 0) {
            return new FinishDeletionOutcome(false, remaining);
        }
        long now = clockMs.getAsLong();
        mapper.upsertDeletionReceipt(accountDigest(account), locked.deletionRequestedMs(), now, locked.deletionSource());
        mapper.deleteAccountChannelIdentity(account);
        mapper.deleteAccountRoleTradableQuota(account);
        mapper.deleteDeletingAccount(account);
        return new FinishDeletionOutcome(true, 0);
    }

    /** 阶段一跨角色终身可交易装备材料硬上限（删角不重置，与权威主仓 {@code Stage1TradableMaterialLifetimeLimit} 一致）。 */
    public static final int STAGE1_TRADABLE_MATERIAL_LIFETIME_LIMIT = 60;

    /** {@link #syncAccountStage1Tradable} 返回结果。 */
    public record Stage1TradableQuotaOutcome(boolean found, int confirmedCharTotal, int accountUsedTotal) {
        public static final Stage1TradableQuotaOutcome NOT_FOUND = new Stage1TradableQuotaOutcome(false, 0, 0);
    }

    /**
     * 在单事务内按账号行锁幂等确认本角色阶段一可交易装备材料份数，并累加至 {@code account.stage1_tradable_material_used}
     * （跨角色与删角重建共享终身 60 份硬上限）。
     */
    @Transactional
    public Stage1TradableQuotaOutcome syncAccountStage1Tradable(long playerId, int desiredCharTotal) {
        if (playerId == 0 || desiredCharTotal < 0 || desiredCharTotal > STAGE1_TRADABLE_MATERIAL_LIFETIME_LIMIT) {
            throw new IllegalArgumentException("非法阶段一可交易配额同步参数: playerId=" + playerId + " desired=" + desiredCharTotal);
        }
        String account = mapper.selectAccountByPlayerId(playerId);
        if (account == null || account.isBlank()) {
            return Stage1TradableQuotaOutcome.NOT_FOUND;
        }
        Integer usedObj = mapper.selectAccountStage1TradableUsedForUpdate(account);
        if (usedObj == null) {
            return Stage1TradableQuotaOutcome.NOT_FOUND;
        }
        int used = Math.min(Math.max(usedObj, 0), STAGE1_TRADABLE_MATERIAL_LIFETIME_LIMIT);
        Integer prevObj = mapper.selectRoleTradableQuotaForUpdate(account, playerId);
        int prevConfirmed = prevObj == null ? 0 : Math.min(Math.max(prevObj, 0), STAGE1_TRADABLE_MATERIAL_LIFETIME_LIMIT);
        int confirmedChar = prevConfirmed;
        int accountUsed = used;
        if (desiredCharTotal > prevConfirmed && used < STAGE1_TRADABLE_MATERIAL_LIFETIME_LIMIT) {
            int want = desiredCharTotal - prevConfirmed;
            int remaining = STAGE1_TRADABLE_MATERIAL_LIFETIME_LIMIT - used;
            int grant = Math.min(want, remaining);
            if (grant > 0) {
                confirmedChar = prevConfirmed + grant;
                accountUsed = used + grant;
                mapper.upsertRoleTradableQuota(account, playerId, confirmedChar, clockMs.getAsLong());
                mapper.updateAccountStage1TradableUsed(account, accountUsed);
            }
        }
        return new Stage1TradableQuotaOutcome(true, confirmedChar, accountUsed);
    }

    /** 查询该账号最近一次完成注销的回执时刻（Unix 毫秒，无记录返回 0）。 */
    public long findDeletionReceiptMs(String account) {
        if (account == null || account.isBlank()) {
            return 0L;
        }
        Long ms = mapper.selectDeletionReceiptMs(accountDigest(account));
        return ms == null ? 0L : ms;
    }

    /** 返回账号摘要（SHA-256 32 字节），与权威主仓 {@code accountDigest} 同口径。 */
    public static byte[] accountDigest(String account) {
        try {
            return java.security.MessageDigest.getInstance("SHA-256")
                    .digest(account.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private List<String> runPrecheck(RoleDeletionPrecheck check, long playerId, boolean includeSelfService) {
        if (check == RoleDeletionPrecheck.NONE) {
            return List.of();
        }
        if (routeSource == null) {
            try {
                return check.blockers(null, playerId, includeSelfService);
            } catch (SQLException e) {
                return null;
            }
        }
        var connection = org.springframework.jdbc.datasource.DataSourceUtils.getConnection(routeSource);
        try {
            return check.blockers(connection, playerId, includeSelfService);
        } catch (SQLException e) {
            return null;
        } finally {
            org.springframework.jdbc.datasource.DataSourceUtils.releaseConnection(connection, routeSource);
        }
    }

    /** 外层运维事务也必须在自身首个P锁之前调用；只使用与Mapper同一Spring绑定连接。 */
    public void lockRoutes(Collection<Long> players){
        if(transactions==null)return; // 明确无数据库的Mapper单测构造器，不是生产失败回退。
        if(routeSource==null||!TransactionSynchronizationManager.isActualTransactionActive())throw new IllegalStateException("玩家写入缺少同库路由事务");
        var connection=org.springframework.jdbc.datasource.DataSourceUtils.getConnection(routeSource);
        try{
            int timeout=3;Object resource=TransactionSynchronizationManager.getResource(routeSource);
            if(resource instanceof org.springframework.jdbc.datasource.ConnectionHolder holder&&holder.hasTimeout())timeout=Math.max(1,Math.min(timeout,holder.getTimeToLiveInSeconds()));
            com.game.common.player.PlayerRouteAuthority.lock(connection,players,timeout);
        }
        catch(java.sql.SQLException failure){if(failure instanceof java.sql.SQLTimeoutException||failure.getErrorCode()==1205)throw new QueryTimeoutException("锁玩家行的预算耗尽",failure);throw new IllegalStateException("玩家写事务被拒绝：全局写闸已关或归属区损坏",failure);}
        finally{org.springframework.jdbc.datasource.DataSourceUtils.releaseConnection(connection,routeSource);}
    }
    private OwnerState lockedOwner(long player){lockRoutes(List.of(player));return mapper.selectOwnerForUpdate(player);}

    public enum CreateResult {
        CREATED,
        NAME_TAKEN
    }

    /**
     * 插入新角色（{@code name_key} 由本方法按 {@link #nameKey} 计算）。不检查角色数上限，建角走 {@link #createPlayerWithinCap}。
     *
     * @return {@link CreateResult#NAME_TAKEN}：与已有角色同名（大小写 / 全半角不敏感）
     * @throws IllegalStateException 撞到名字以外的唯一约束（主键重复 = 发号不变量被破坏），或无法判定撞的是哪个约束
     */
    @Transactional
    public CreateResult createPlayer(PlayerRow row) {
        lockRoutes(List.of(row.getPlayerId()));
        long now = clockMs.getAsLong();
        row.setCreatedAt(now);
        row.setUpdatedAt(now);
        String key = nameKey(row.getName());
        NameHoldRow hold = mapper.selectNameHoldForUpdate(key);
        if (hold != null) {
            if (hold.heldUntilMs() > now) {
                return CreateResult.NAME_TAKEN;
            }
            mapper.deleteNameHold(key);
        }
        try {
            mapper.insertPlayer(row, key);
        } catch (DuplicateKeyException e) {
            String dupKey = duplicatedKeyName(e);
            if (NAME_KEY_INDEX.equals(dupKey)) {
                return CreateResult.NAME_TAKEN;
            }
            // fail-closed：主键重复说明雪花发号撞号，回「重名」会掩盖它、让客户端换名重试时继续撞。
            throw new IllegalStateException("建角撞到名字以外的唯一约束 key=" + dupKey
                    + " player_id=" + Long.toUnsignedString(row.getPlayerId()), e);
        }
        if (mapper.insertInitialState(row.getPlayerId(), PlayerState.getDefaultInstance().toByteArray(), now) != 1) {
            throw new IllegalStateException("建角初始存档必须恰好插入一行");
        }
        return CreateResult.CREATED;
    }

    /** 角色改名旧名保护表的一行。 */
    public record NameHoldRow(long ownerPlayerId, long heldUntilMs) {
    }

    /** {@link #renamePlayer} 的结果状态。 */
    public enum RenameStatus {
        OK,
        NAME_TAKEN,
        SAME_NAME,
        COOLDOWN,
        FROZEN,
        FENCED,
        NOT_FOUND,
        TIMED_OUT
    }

    /**
     * {@link #renamePlayer} 的权威结果。OK 与 SAME_NAME 带库里的展示名、改名时刻与下次可改时刻；COOLDOWN 带 nextAllowedMs。
     * 调用方重发一次没收到结局的改名时，SAME_NAME 就是「上一次其实已经提交」，按它带回的值收尾。
     */
    public record RenameOutcome(RenameStatus status, String name, long renamedMs, long nextAllowedMs) {
    }

    /** 原子角色改名（无显式时限，供测试或外层事务调用）。 */
    @Transactional
    public RenameOutcome renamePlayer(long playerId, long ownerEpoch, String newName,
                                      long cooldownMs, long oldNameHoldMs) {
        return renameInTransaction(playerId, ownerEpoch, newName, cooldownMs, oldNameHoldMs);
    }

    /**
     * 带时限与 {@code owner_epoch} 围栏的原子角色改名：单事务锁玩家行 → 校验归属/交易锁/同名/冷却 →
     * 检查目标名唯一与旧名保护表（本人可改回自己保护期旧名、他人不可抢注）→ 更新 {@code player} → 写入原名保护记录。
     */
    public RenameOutcome renamePlayer(long playerId, long ownerEpoch, String newName,
                                      long cooldownMs, long oldNameHoldMs, Duration timeout) {
        return withinDeadline(timeout,
                () -> renameInTransaction(playerId, ownerEpoch, newName, cooldownMs, oldNameHoldMs),
                new RenameOutcome(RenameStatus.TIMED_OUT, "", 0, 0));
    }

    private RenameOutcome renameInTransaction(long playerId, long ownerEpoch, String newName,
                                              long cooldownMs, long oldNameHoldMs) {
        if (newName == null || newName.isBlank() || cooldownMs < 0 || oldNameHoldMs < 0) {
            throw new IllegalArgumentException("角色改名参数非法");
        }
        OwnerState owner = lockedOwner(playerId);
        if (owner == null) {
            return new RenameOutcome(RenameStatus.NOT_FOUND, "", 0, 0);
        }
        if (owner.ownerEpoch() != ownerEpoch || owner.released()) {
            return new RenameOutcome(RenameStatus.FENCED, "", 0, 0);
        }
        if (tradeLocked(playerId)) {
            return new RenameOutcome(RenameStatus.FROZEN, "", 0, 0);
        }
        PlayerRow row = mapper.selectById(playerId);
        if (row == null) {
            return new RenameOutcome(RenameStatus.NOT_FOUND, "", 0, 0);
        }
        String newKey = nameKey(newName);
        String oldKey = row.getName() == null ? "" : nameKey(row.getName());
        // 从上一次改名算起的下次可改时刻；没改过名或没有冷却为 0
        long cooldownEndsMs = cooldownMs == 0 || row.getRenamedMs() <= 0 ? 0L
                : row.getRenamedMs() > Long.MAX_VALUE - cooldownMs ? Long.MAX_VALUE : row.getRenamedMs() + cooldownMs;
        if (newKey.equals(oldKey)) {
            return new RenameOutcome(RenameStatus.SAME_NAME, row.getName(), row.getRenamedMs(), cooldownEndsMs);
        }
        long now = clockMs.getAsLong();
        if (now < cooldownEndsMs) {
            return new RenameOutcome(RenameStatus.COOLDOWN, "", row.getRenamedMs(), cooldownEndsMs);
        }
        NameHoldRow hold = mapper.selectNameHoldForUpdate(newKey);
        if (hold != null) {
            if (hold.heldUntilMs() > now && hold.ownerPlayerId() != playerId) {
                return new RenameOutcome(RenameStatus.NAME_TAKEN, "", 0, 0);
            }
            mapper.deleteNameHold(newKey);
        }
        Long existingHolder = mapper.selectPlayerIdByNameKey(newKey);
        if (existingHolder != null && existingHolder != playerId) {
            return new RenameOutcome(RenameStatus.NAME_TAKEN, "", 0, 0);
        }
        int updated;
        try {
            updated = mapper.updatePlayerName(playerId, ownerEpoch, newName, newKey, now);
        } catch (DuplicateKeyException e) {
            String dupKey = duplicatedKeyName(e);
            if (NAME_KEY_INDEX.equals(dupKey) || dupKey == null) {
                return new RenameOutcome(RenameStatus.NAME_TAKEN, "", 0, 0);
            }
            throw e;
        }
        if (updated != 1) {
            return new RenameOutcome(RenameStatus.FENCED, "", 0, 0);
        }
        if (oldNameHoldMs > 0 && !oldKey.isEmpty()) {
            long heldUntil = now > Long.MAX_VALUE - oldNameHoldMs ? Long.MAX_VALUE : now + oldNameHoldMs;
            mapper.upsertNameHold(oldKey, playerId, heldUntil, now);
        }
        long nextAllowed = cooldownMs > 0
                ? (now > Long.MAX_VALUE - cooldownMs ? Long.MAX_VALUE : now + cooldownMs)
                : 0L;
        return new RenameOutcome(RenameStatus.OK, newName, now, nextAllowed);
    }

    /** {@link #createPlayerWithinCap} 的结果。 */
    public enum CreateStatus {
        /** 已插入（{@code row} 的名字是最终用上的那个候选名）。 */
        CREATED,
        /** 全部候选名都被占用。 */
        NAME_TAKEN,
        /** 账号下角色数已达上限。 */
        PLAYER_FULL,
        /** 账号行不存在（登录时 {@link #ensureAccount} 应已建好；这里 fail-closed）。 */
        ACCOUNT_MISSING,
        /** 账号处于注销冷静期或执行中，禁止新建角色。 */
        DELETION_PENDING,
        /**
         * 只有带时限的重载（{@link #createPlayerWithinCap(PlayerRow, int, List, Duration)}）会返回：事务没赶在调用方截止之前完成，
         * 已回滚、什么也没写（{@code existing} 为空）。
         */
        TIMED_OUT
    }

    /**
     * @param existing 插入前账号下的全部角色（按建角先后）；ACCOUNT_MISSING 时为空
     */
    public record CreateOutcome(CreateStatus status, List<PlayerRow> existing) {

        public CreateOutcome {
            existing = List.copyOf(existing);
        }
    }

    /**
     * 在上限内给账号建一个角色：数据库事务内「锁账号行 → 数现有角色 → 逐个候选名插入」，每账号上限由数据库保证，
     * 多个 login 实例并发建角也最多建到 {@code maxPlayers} 个。
     *
     * <p>锁与一致性（MySQL InnoDB，REPEATABLE READ）：
     * <ul>
     *   <li>第一条语句必须是账号行的 {@code SELECT ... FOR UPDATE}（主键记录锁，没有间隙锁）。它是加锁读，不建立一致性读快照；
     *       快照在随后第一条普通 {@code SELECT} 建立，此时已拿到锁，一定能看到上一个持锁者已提交的插入；</li>
     *   <li>不对 player 表做加锁读（避免 idx_player_account 上的间隙锁让不同账号的建角互相等待甚至死锁）；
     *       每个事务只锁自己账号的一行，没有跨账号的锁序，不引入死锁；</li>
     *   <li>持锁期间只有一次 SELECT 与最多 {@code nameCandidates.size()} 次 INSERT，受数据源 socketTimeout 约束；
     *       撞名在 InnoDB 里只回滚该条语句，事务继续试下一个候选名。</li>
     * </ul>
     *
     * @param row            待插入的行（player_id、账号、职业等已填好；名字由本方法依次填候选名）
     * @param nameCandidates 候选名（玩家指定的名字就只有一个；服务端生成的名字按顺序逐个试），至少一个
     * @throws IllegalStateException 撞到名字以外的唯一约束（见 {@link #createPlayer}），事务回滚
     */
    @Transactional
    public CreateOutcome createPlayerWithinCap(PlayerRow row, int maxPlayers, List<String> nameCandidates) {
        return insertWithinCap(row, maxPlayers, nameCandidates);
    }

    /**
     * 同 {@link #createPlayerWithinCap(PlayerRow, int, List)}，但事务带时限：login 建角用，gate 按超时放行同一会话的下一条请求之后
     * 不得再提交（mmorpg client-request-ordering.md §6.1）。时限语义见 {@link #withinDeadline}，结局多一种
     * {@link CreateStatus#TIMED_OUT}（已回滚、什么也没写）。不得在外层事务里调用（加入外层事务时时限不生效）。
     *
     * @param timeout 调用方剩余的预算，必须为正
     * @throws IllegalStateException 撞到名字以外的唯一约束（事务回滚），或本实例没有事务管理器
     */
    public CreateOutcome createPlayerWithinCap(PlayerRow row, int maxPlayers, List<String> nameCandidates,
                                               Duration timeout) {
        return withinDeadline(timeout, () -> insertWithinCap(row, maxPlayers, nameCandidates),
                new CreateOutcome(CreateStatus.TIMED_OUT, List.of()));
    }

    /** 建角事务的主体（锁与一致性见 {@link #createPlayerWithinCap(PlayerRow, int, List)}），必须在事务里调用。 */
    private CreateOutcome insertWithinCap(PlayerRow row, int maxPlayers, List<String> nameCandidates) {
        if (nameCandidates.isEmpty()) {
            throw new IllegalArgumentException("至少要有一个候选名");
        }
        lockRoutes(List.of(row.getPlayerId()));
        if (mapper.lockAccount(row.getAccount()) == null) {
            return new CreateOutcome(CreateStatus.ACCOUNT_MISSING, List.of());
        }
        Integer deletionState = mapper.selectAccountDeletionState(row.getAccount());
        if (deletionState != null && deletionState != AccountLifecycle.DELETION_NONE) {
            return new CreateOutcome(CreateStatus.DELETION_PENDING, List.of());
        }
        List<PlayerRow> existing = mapper.selectByAccount(row.getAccount());
        if (existing.size() >= maxPlayers) {
            return new CreateOutcome(CreateStatus.PLAYER_FULL, existing);
        }
        for (String candidate : nameCandidates) {
            row.setName(candidate);
            if (createPlayer(row) == CreateResult.CREATED) {
                return new CreateOutcome(CreateStatus.CREATED, existing);
            }
        }
        return new CreateOutcome(CreateStatus.NAME_TAKEN, existing);
    }


    /** SQL 持久接管和最终应用是两种不同结局；ACCEPTED 不能代替资产 durable。 */
    public enum FinalSaveStatus { ACCEPTED, APPLIED, FENCED, CONFLICT, TIMED_OUT, NOT_FOUND }
    public record FinalSaveReceipt(FinalSaveStatus status,long playerId,long ownerEpoch,long saveSeq,
                                   String sourceInstance,String payloadDigest) { }
    public record FinalSaveKey(long playerId,long ownerEpoch) { }
    public record SceneLoad(PlayerRow row,PlayerState state) { }
    /** 仅 SQL 行适配，玩法仍使用原 PlayerState 字节；OPEN 不含最终快照。 */
    public record FinalSaveRow(long playerId,long ownerEpoch,long saveSeq,int protocolVersion,String sourceInstance,
                               String status,Long level,Long sceneConfigId,Double posX,Double posY,Double posZ,
                               String appearanceId,Long afkPassExpiresAt,Long afkPassLastReqId,
                               byte[] data,byte[] payloadDigest) {
        public FinalSaveRow { data=data==null?null:data.clone();payloadDigest=payloadDigest==null?null:payloadDigest.clone(); }
        @Override public byte[] data(){return data==null?null:data.clone();}
        @Override public byte[] payloadDigest(){return payloadDigest==null?null:payloadDigest.clone();}
    }
    private static final int FINAL_SAVE_MAX_BYTES=16_777_215;

    private static void requireSource(String source) {
        if(source==null || !source.matches("[A-Za-z0-9_-]{1,64}")) throw new IllegalArgumentException("非法scene实例标识");
    }
    private static PlayerRow finalScalars(PlayerRow row) {
        if(row==null || row.getPlayerId()==0 || row.getOwnerEpoch()<=0 || row.getOwnerEpoch()==Long.MAX_VALUE || row.getLevel()<0
                || row.getLevel()>0xffff_ffffL || !Double.isFinite(row.getPosX())
                || !Double.isFinite(row.getPosY()) || !Double.isFinite(row.getPosZ())
                || row.getAppearanceId()==null || row.getAppearanceId().length()>64) {
            throw new IllegalArgumentException("非法最终玩家快照");
        }
        PlayerRow copy=new PlayerRow();copy.setPlayerId(row.getPlayerId());copy.setOwnerEpoch(row.getOwnerEpoch());
        copy.setLevel(row.getLevel());copy.setSceneConfigId(row.getSceneConfigId());copy.setPosX(row.getPosX());
        copy.setPosY(row.getPosY());copy.setPosZ(row.getPosZ());copy.setAppearanceId(row.getAppearanceId());
        copy.setAfkPassExpiresAt(row.getAfkPassExpiresAt());copy.setAfkPassLastReqId(row.getAfkPassLastReqId());return copy;
    }
    /** 内容摘要不包括传输来源；source_instance 单独不可变等值认重，不允许恢复者改绑。 */
    public static byte[] finalSaveDigest(PlayerRow row,byte[] bytes) {
        PlayerRow snapshot=finalScalars(row);
        if(bytes==null || bytes.length>FINAL_SAVE_MAX_BYTES) throw new IllegalArgumentException("最终玩法快照超界");
        try {
            byte[] appearance=snapshot.getAppearanceId().getBytes(java.nio.charset.StandardCharsets.UTF_8);
            var digest=java.security.MessageDigest.getInstance("SHA-256");
            digest.update("game-final-save/v2\0".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            digest.update(java.nio.ByteBuffer.allocate(9*Long.BYTES+Integer.BYTES+appearance.length+2*(1+Long.BYTES))
                    .putLong(snapshot.getPlayerId())
                    .putLong(snapshot.getOwnerEpoch()).putLong(1).putLong(snapshot.getLevel())
                    .putLong(Integer.toUnsignedLong(snapshot.getSceneConfigId()))
                    .putLong(Double.doubleToRawLongBits(snapshot.getPosX()))
                    .putLong(Double.doubleToRawLongBits(snapshot.getPosY()))
                    .putLong(Double.doubleToRawLongBits(snapshot.getPosZ()))
                    .putInt(appearance.length).put(appearance)
                    .put((byte)(snapshot.getAfkPassExpiresAt()!=null?1:0))
                    .putLong(snapshot.getAfkPassExpiresAt()!=null?snapshot.getAfkPassExpiresAt():0L)
                    .put((byte)(snapshot.getAfkPassLastReqId()!=null?1:0))
                    .putLong(snapshot.getAfkPassLastReqId()!=null?snapshot.getAfkPassLastReqId():0L)
                    .putLong(bytes.length).array());
            return digest.digest(bytes);
        } catch(java.security.NoSuchAlgorithmException impossible){throw new AssertionError(impossible);}
    }
    private static FinalSaveReceipt receipt(FinalSaveStatus status,long player,long epoch,String source,byte[] digest) {
        return new FinalSaveReceipt(status,player,epoch,1,source,
                digest==null?"":java.util.HexFormat.of().formatHex(digest));
    }
    private static FinalSaveReceipt receipt(FinalSaveStatus status,FinalSaveRow row) {
        return receipt(status,row.playerId(),row.ownerEpoch(),row.sourceInstance(),row.payloadDigest());
    }
    private static PlayerRow snapshotOf(FinalSaveRow row) {
        if(row.protocolVersion()!=1 || row.saveSeq()!=1 || row.level()==null || row.sceneConfigId()==null
                || row.sceneConfigId()<0 || row.sceneConfigId()>0xffff_ffffL || row.posX()==null
                || row.posY()==null || row.posZ()==null || row.appearanceId()==null)
            throw new IllegalArgumentException("最终SQL快照元数据损坏");
        PlayerRow snapshot=new PlayerRow();snapshot.setPlayerId(row.playerId());snapshot.setOwnerEpoch(row.ownerEpoch());
        snapshot.setLevel(row.level());snapshot.setSceneConfigId((int)(long)row.sceneConfigId());
        snapshot.setPosX(row.posX());snapshot.setPosY(row.posY());snapshot.setPosZ(row.posZ());
        snapshot.setAppearanceId(row.appearanceId());snapshot.setAfkPassExpiresAt(row.afkPassExpiresAt());
        snapshot.setAfkPassLastReqId(row.afkPassLastReqId());return finalScalars(snapshot);
    }
    private static boolean validFinal(FinalSaveRow row) {
        try {
            requireSource(row.sourceInstance());
            PlayerRow snapshot=snapshotOf(row);
            if(row.payloadDigest()==null) return false;
            // 应用过的行不再带存档字节，认重只凭摘要
            if("APPLIED".equals(row.status())) return true;
            byte[] bytes=row.data();
            if(bytes==null || !java.security.MessageDigest.isEqual(row.payloadDigest(),finalSaveDigest(snapshot,bytes))) return false;
            PlayerState.parseFrom(bytes);return true;
        } catch(IllegalArgumentException|InvalidProtocolBufferException error){return false;}
    }
    private static boolean sameFinal(FinalSaveRow old,PlayerRow row,byte[] digest,String source) {
        return validFinal(old) && old.sourceInstance().equals(source)
                && java.security.MessageDigest.isEqual(old.payloadDigest(),digest)
                && old.level()==row.getLevel() && old.sceneConfigId()==Integer.toUnsignedLong(row.getSceneConfigId())
                && Double.doubleToRawLongBits(old.posX())==Double.doubleToRawLongBits(row.getPosX())
                && Double.doubleToRawLongBits(old.posY())==Double.doubleToRawLongBits(row.getPosY())
                && Double.doubleToRawLongBits(old.posZ())==Double.doubleToRawLongBits(row.getPosZ())
                && Objects.equals(old.appearanceId(),row.getAppearanceId())
                && Objects.equals(old.afkPassExpiresAt(),row.getAfkPassExpiresAt())
                && Objects.equals(old.afkPassLastReqId(),row.getAfkPassLastReqId());
    }
    private static void independentFinalTransaction() {
        if(TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("最终意图登记/完成必须各自提交，禁止加入外层事务合并两阶段");
        }
    }

    /** 新场景加载只接受调用方固定的完整原件；登记与返回快照共用同P提交点。 */
    public Optional<SceneLoad> loadForScene(RoleAdmissionIdentity original, String expectedAccount, Duration timeout) {
        byte[] originalBytes = SceneAdmissionAuthority.original(original);
        if (expectedAccount == null || expectedAccount.isBlank()) throw new SecurityException("场景原账号未提供");
        long playerId = original.getPlayerId(), expectedEpoch = original.getOwnerEpoch();
        String source = original.getSceneInstanceId();
        requireSource(source);
        return withinDeadline(timeout, () -> {
            OwnerState owner = lockedOwner(playerId);
            if (owner == null || owner.ownerEpoch() != expectedEpoch || owner.released()
                    || tradeLocked(playerId) || mapper.countTradeSeals(playerId, expectedEpoch) != 0
                    || mapper.selectBlockingFinalEpoch(playerId) != null) return Optional.empty();
            PlayerRow row = mapper.selectById(playerId);
            if (row == null || row.getOwnerRevision() != original.getOwnerRevision()
                    || !expectedAccount.equals(row.getAccount())) return Optional.empty();
            FinalSaveRow admission = mapper.selectFinalSave(playerId, expectedEpoch);
            if (admission == null) {
                long now = clockMs.getAsLong();
                if (mapper.insertFinalAdmissionOriginal(playerId, expectedEpoch, WorkShard.shardOf(playerId), source, originalBytes,
                        now, receiptReviewAt(now)) != 1)
                    throw new IllegalStateException("完整场景准入未写入唯一行");
            } else if (!"OPEN".equals(admission.status()) || admission.protocolVersion() != 1 || admission.saveSeq() != 1
                    || !source.equals(admission.sourceInstance())
                    || !Arrays.equals(originalBytes, mapper.selectFinalAdmissionProto(playerId, expectedEpoch).orElse(null))) return Optional.empty();
            return Optional.of(new SceneLoad(row, loadState(playerId)));
        }, Optional.empty());
    }

    /** 存量同代加载兼容接缝；不登记完整原件，不能据此消费收件箱。生产scene走完整原件重载。 */
    public Optional<SceneLoad> loadForScene(long playerId,long expectedEpoch,String source,Duration timeout) {
        requireSource(source);
        return withinDeadline(timeout,()->{
            OwnerState owner=lockedOwner(playerId);
            if(owner==null || owner.ownerEpoch()!=expectedEpoch || owner.released()
                    || tradeLocked(playerId)
                    || mapper.countTradeSeals(playerId, expectedEpoch) != 0
                    || mapper.selectBlockingFinalEpoch(playerId)!=null) return Optional.empty();
            FinalSaveRow admission=mapper.selectFinalSave(playerId,expectedEpoch);
            if(admission==null) {
                long now=clockMs.getAsLong();
                if(mapper.insertFinalAdmission(playerId,expectedEpoch,WorkShard.shardOf(playerId),source,now,receiptReviewAt(now))!=1)
                    throw new IllegalStateException("加载准入没有写入唯一行");
            } else if(!"OPEN".equals(admission.status()) || admission.protocolVersion()!=1
                    || !admission.sourceInstance().equals(source)) return Optional.empty();
            PlayerRow row=mapper.selectById(playerId);
            return row==null?Optional.empty():Optional.of(new SceneLoad(row,loadState(playerId)));
        },Optional.empty());
    }

    /** TX1：只写完整意图，不碰 player_state。应答不明时必须以原key/digest/source重查或重投。 */
    public FinalSaveReceipt registerFinalSave(PlayerRow row,byte[] stateBytes,String source,Duration timeout) {
        return registerFinalSave(row,stateBytes,List.of(),source,timeout);
    }
    /** 同上，并把 {@code audit} 写进审计发件箱：只在首次登记的那一笔事务里写，重放认回原登记时不再写。 */
    public FinalSaveReceipt registerFinalSave(PlayerRow row,byte[] stateBytes,List<AuditOutboxEntry> audit,String source,Duration timeout) {
        independentFinalTransaction();requireSource(source);PlayerRow frozen=finalScalars(row);
        byte[] bytes=Objects.requireNonNull(stateBytes,"stateBytes").clone();byte[] digest=finalSaveDigest(frozen,bytes);
        try{PlayerState.parseFrom(bytes);}catch(InvalidProtocolBufferException error){throw new IllegalArgumentException("最终玩法快照损坏",error);}
        return withinDeadline(timeout,()->{
            OwnerState owner=lockedOwner(frozen.getPlayerId());
            if(owner==null) return receipt(FinalSaveStatus.NOT_FOUND,frozen.getPlayerId(),frozen.getOwnerEpoch(),source,digest);
            if(mapper.selectOtherBlockingFinalEpoch(frozen.getPlayerId(),frozen.getOwnerEpoch())!=null)
                return receipt(FinalSaveStatus.CONFLICT,frozen.getPlayerId(),frozen.getOwnerEpoch(),source,digest);
            FinalSaveRow old=mapper.selectFinalSave(frozen.getPlayerId(),frozen.getOwnerEpoch());
            if(old!=null && !"OPEN".equals(old.status())) {
                if(!"PENDING".equals(old.status()) && !"APPLIED".equals(old.status()))
                    return receipt(FinalSaveStatus.CONFLICT,old);
                if(!sameFinal(old,frozen,digest,source)) return receipt(FinalSaveStatus.CONFLICT,old);
                if("PENDING".equals(old.status()) && (owner.ownerEpoch()!=frozen.getOwnerEpoch() || owner.released()))
                    return receipt(FinalSaveStatus.CONFLICT,old);
                return receipt("APPLIED".equals(old.status())?FinalSaveStatus.APPLIED:FinalSaveStatus.ACCEPTED,old);
            }
            if(owner.ownerEpoch()!=frozen.getOwnerEpoch() || owner.released())
                return receipt(FinalSaveStatus.FENCED,frozen.getPlayerId(),frozen.getOwnerEpoch(),source,digest);
            if(mapper.selectBlockingFinalEpoch(frozen.getPlayerId())!=null || old!=null &&
                    (old.protocolVersion()!=1 || old.saveSeq()!=1 || !old.sourceInstance().equals(source)))
                return receipt(FinalSaveStatus.CONFLICT,frozen.getPlayerId(),frozen.getOwnerEpoch(),source,digest);
            long now=clockMs.getAsLong();
            int changed=old==null?mapper.insertFinalSave(frozen,WorkShard.shardOf(frozen.getPlayerId()),bytes,digest,source,now)
                    :mapper.registerOpenFinalSave(frozen,bytes,digest,source,now);
            if(changed!=1) throw new IllegalStateException("最终意图未写入唯一行");
            insertAudit(audit,now);
            return receipt(FinalSaveStatus.ACCEPTED,frozen.getPlayerId(),frozen.getOwnerEpoch(),source,digest);
        },receipt(FinalSaveStatus.TIMED_OUT,frozen.getPlayerId(),frozen.getOwnerEpoch(),source,digest));
    }

    /** 调用方已持有player锁；TX2与普通claim里的帮助完成共用该提交点。 */
    private FinalSaveReceipt completeFinalInTransaction(long playerId,long epoch,OwnerState owner) {
        FinalSaveRow row=mapper.selectFinalSave(playerId,epoch);
        if(row==null) return receipt(FinalSaveStatus.NOT_FOUND,playerId,epoch,"",null);
        if(mapper.selectOtherBlockingFinalEpoch(playerId,epoch)!=null)return receipt(FinalSaveStatus.CONFLICT,row);
        if("APPLIED".equals(row.status())) return receipt(validFinal(row)?FinalSaveStatus.APPLIED:FinalSaveStatus.CONFLICT,row);
        if(!"PENDING".equals(row.status()) || !validFinal(row)) return receipt(FinalSaveStatus.CONFLICT,row);
        if(owner==null || owner.ownerEpoch()!=epoch || owner.released()) return receipt(FinalSaveStatus.FENCED,row);
        PlayerRow frozen=snapshotOf(row);long now=clockMs.getAsLong();frozen.setUpdatedAt(now);
        if(mapper.updateStateAndRelease(frozen)!=1) throw new IllegalStateException("最终应用围栏未改到唯一行");
        mapper.upsertState(playerId,row.data(),epoch,now);
        if(mapper.markFinalApplied(playerId,epoch,row.payloadDigest(),now,receiptReviewAt(now))!=1)
            throw new IllegalStateException("最终应用收据未改到唯一行");
        return receipt(FinalSaveStatus.APPLIED,row);
    }
    public FinalSaveReceipt completeFinalSave(long playerId,long epoch,Duration timeout) {
        independentFinalTransaction();
        return withinDeadline(timeout,()->completeFinalInTransaction(playerId,epoch,lockedOwner(playerId)),
                receipt(FinalSaveStatus.TIMED_OUT,playerId,epoch,"",null));
    }
    public FinalSaveReceipt probeFinalSave(long playerId,long epoch,Duration timeout) {
        independentFinalTransaction();
        return withinDeadline(timeout,()->{
            lockedOwner(playerId);FinalSaveRow row=mapper.selectFinalSave(playerId,epoch);
            if(row==null) return receipt(FinalSaveStatus.NOT_FOUND,playerId,epoch,"",null);
            return receipt(validFinal(row)?("APPLIED".equals(row.status())?FinalSaveStatus.APPLIED:
                    "PENDING".equals(row.status())?FinalSaveStatus.ACCEPTED:FinalSaveStatus.CONFLICT):FinalSaveStatus.CONFLICT,row);
        },receipt(FinalSaveStatus.TIMED_OUT,playerId,epoch,"",null));
    }
    /** 一片（{@link WorkShard#shardOf}）里到点的待办。各场景分片看，不会都去抢全服最早的那几行。 */
    public List<FinalSaveKey> dueFinalSaves(int shard,long now,int limit) {
        if(limit<1 || limit>32) throw new IllegalArgumentException("最终补偿批次必须在1..32");
        return withinDeadline(Duration.ofSeconds(2),()->List.copyOf(mapper.selectDueFinalSaves(shard,now,limit)),List.of());
    }
    public void postponeFinalSave(long playerId,long epoch,long next,String code,Duration timeout) {
        if(code==null || !code.matches("[a-z_]{1,32}")) throw new IllegalArgumentException("非法最终补偿结果分类");
        withinDeadline(timeout,()->{lockedOwner(playerId);mapper.selectFinalSave(playerId,epoch);
            mapper.postponeFinalSave(playerId,epoch,next,code);return true;},false);
    }
    private static long receiptReviewAt(long now) {
        return now+FINAL_RECEIPT_RETENTION.toMillis();
    }
    /**
     * 回收一片里保留期满的 OPEN / APPLIED：已有新 E（或角色已删）才删；仍是当前 E 的认重收据再留一个周期；PENDING 永不删除。
     * 一行一笔事务，不同时锁住多名玩家；哪一行超时就停在哪，下轮接着看。
     */
    public int cleanRetiredFinalSaves(int shard,long now,int limit,Duration timeout) {
        if(limit<1 || limit>32)throw new IllegalArgumentException("最终收据清理批次必须在1..32");
        independentFinalTransaction();
        List<FinalSaveKey> expired=withinDeadline(timeout,()->mapper.selectExpiredFinalReceipts(shard,now,limit),List.of());
        int removed=0;
        for(var key:expired) {
            int deleted=withinDeadline(timeout,()->{
                OwnerState owner=lockedOwner(key.playerId());
                if(owner==null || owner.ownerEpoch()>key.ownerEpoch())
                    return mapper.deleteRetiredFinal(key.playerId(),key.ownerEpoch(),now);
                mapper.keepFinalReceipt(key.playerId(),key.ownerEpoch(),now,receiptReviewAt(now));
                return 0;
            },-1);
            if(deleted<0)break;
            removed+=deleted;
        }
        return removed;
    }
    private boolean completePendingForOwner(long playerId,OwnerState owner) {
        // 这里只读取epoch键；损坏/未知状态同PENDING一起隔离，不能按TTL越过。
        Long blocking=mapper.selectBlockingFinalEpoch(playerId);
        return blocking==null || owner!=null && blocking==owner.ownerEpoch()
                && completeFinalInTransaction(playerId,blocking,owner).status()==FinalSaveStatus.APPLIED
                && mapper.selectBlockingFinalEpoch(playerId)==null;
    }

    /** {@link #claimOwnership} 的结果。 */
    public sealed interface ClaimResult {

        /** 夺权成功，新写者持有 {@code ownerEpoch}。 */
        record Claimed(long ownerEpoch) implements ClaimResult {
        }

        /** 归属仍被 {@code ownerEpoch} 的写者持有（未释放、租约未过期），这次没有夺权。 */
        record Held(long ownerEpoch) implements ClaimResult {
        }

        /** 玩家不存在。 */
        record NotFound() implements ClaimResult {
        }

        /**
         * 带时限的夺权会返回：事务没赶在调用方截止之前完成，已回滚、什么也没改——没有夺权。
         * 不带时限的重载永远不会得到它。
         */
        record TimedOut() implements ClaimResult {
        }
    }

    /**
     * 进场景时夺取玩家数据归属：上一个写者已释放或租约已过期才成功（epoch 加一，新租约 {@link #OWNER_LEASE}）。
     * 规则见类注释「归属协议」。
     */
    @Transactional
    public ClaimResult claimOwnership(long playerId) {
        return claimInTransaction(playerId);
    }

    /**
     * 同 {@link #claimOwnership(long)}，但事务带时限：login 进游戏用，gate 按超时放行同一会话的下一条请求之后不得再夺权
     * （夺到的归属没人接，玩家要等租约过期；mmorpg client-request-ordering.md §6.1）。时限语义见 {@link #withinDeadline}，
     * 结局多一种 {@link ClaimResult.TimedOut}（已回滚、没有夺权）。不得在外层事务里调用（加入外层事务时时限不生效）。
     *
     * @param timeout 调用方剩余的预算，必须为正
     * @throws IllegalStateException 本实例没有事务管理器
     */
    public ClaimResult claimOwnership(long playerId, Duration timeout) {
        return withinDeadline(timeout, () -> claimInTransaction(playerId), new ClaimResult.TimedOut());
    }

    /** 登录提交点复核原账号及原修订，阻止过户前已受理的旧异步链取得新归属。 */
    public ClaimResult claimOwnership(long playerId, String expectedAccount, long expectedRevision, Duration timeout) {
        if (expectedAccount == null || expectedAccount.isEmpty() || expectedRevision <= 0) {
            throw new IllegalArgumentException("登录归属凭据缺失");
        }
        return withinDeadline(timeout, () -> claimInTransaction(playerId, expectedAccount, expectedRevision), new ClaimResult.TimedOut());
    }

    /** 夺权事务的主体，必须在事务里调用。 */
    private ClaimResult claimInTransaction(long playerId) {
        return claimInTransaction(playerId, null, 0);
    }

    private boolean tradeLocked(long playerId) {
        Long listing = mapper.selectTradeListingId(playerId);
        if (listing == null || listing < 0) throw new IllegalStateException("玩家交易锁原件缺失或损坏");
        return listing != 0;
    }

    private ClaimResult claimInTransaction(long playerId, String expectedAccount, long expectedRevision) {
        OwnerState owner=lockedOwner(playerId);
        if(owner==null) return new ClaimResult.NotFound();
        if (expectedAccount != null) {
            PlayerRow row = mapper.selectById(playerId);
            if (row == null || !expectedAccount.equals(row.getAccount()) || expectedRevision != row.getOwnerRevision()) {
                return new ClaimResult.NotFound();
            }
        }
        if (tradeLocked(playerId)) return new ClaimResult.Held(owner.ownerEpoch());
        if(!completePendingForOwner(playerId,owner)) return new ClaimResult.Held(owner.ownerEpoch());
        long now = clockMs.getAsLong();
        if (mapper.claimOwnerEpoch(playerId, now, now + OWNER_LEASE.toMillis()) == 1) {
            Long epoch = mapper.selectOwnerEpoch(playerId);
            if (epoch == null) {
                throw new IllegalStateException("夺权成功后读不到 owner_epoch player_id=" + Long.toUnsignedString(playerId));
            }
            return new ClaimResult.Claimed(epoch);
        }
        Long held = mapper.selectOwnerEpoch(playerId);
        return held == null ? new ClaimResult.NotFound() : new ClaimResult.Held(held);
    }

    /**
     * 写者离开：带围栏写回玩家状态（player 行的等级、所在场景、坐标 + {@code player_state} 玩法数据）并释放归属。
     * 一个事务：先更新 player 行（围栏 + 行锁），通过才写玩法数据，玩法数据写失败整体回滚。
     *
     * @return false 表示 epoch 已过期（被新的进场夺权）或玩家已不存在，本次写入被丢弃
     */
    @Transactional
    public boolean saveStateAndRelease(PlayerRow row, PlayerState state) {
        OwnerState owner=lockedOwner(row.getPlayerId());
        if(owner==null || owner.ownerEpoch()!=row.getOwnerEpoch()) return false;
        FinalSaveRow existing=mapper.selectFinalSave(row.getPlayerId(),row.getOwnerEpoch());
        if(existing!=null) {
            // 旧签名没有原source凭据：不能把它冒充原最终请求，尤其不能覆盖APPLIED。
            throw new IllegalStateException("兼容最终写缺少原持久接管凭据，必须走registerFinalSave");
        }
        if(owner.released())return false;
        if(mapper.selectBlockingFinalEpoch(row.getPlayerId())!=null) return false;
        row.setUpdatedAt(clockMs.getAsLong());
        if (mapper.updateStateAndRelease(row) != 1) {
            return false;
        }
        mapper.upsertState(row.getPlayerId(), state.toByteArray(), row.getOwnerEpoch(), row.getUpdatedAt());
        return true;
    }

    /**
     * 写者在线存盘：同 {@link #saveStateAndRelease}，但不释放归属；归属已释放（最终写回已提交）时也拒绝，
     * 所以迟到的在线存盘盖不过最终写回。
     *
     * @return false 表示 epoch 已过期、已释放或玩家已不存在，本次写入被丢弃
     */
    @Transactional
    public boolean saveStateHeld(PlayerRow row, PlayerState state) {
        return saveStateHeld(row, state, List.of());
    }

    /** 同上，并把 {@code audit} 写进审计发件箱：与存档同一事务，被围栏拒绝就一行都不写。 */
    @Transactional
    public boolean saveStateHeld(PlayerRow row, PlayerState state, List<AuditOutboxEntry> audit) {
        OwnerState owner=lockedOwner(row.getPlayerId());
        if(owner==null || owner.ownerEpoch()!=row.getOwnerEpoch() || owner.released()
                || mapper.selectBlockingFinalEpoch(row.getPlayerId())!=null) return false;
        row.setUpdatedAt(clockMs.getAsLong());
        if (mapper.updateStateHeld(row) != 1) {
            return false;
        }
        mapper.upsertState(row.getPlayerId(), state.toByteArray(), row.getOwnerEpoch(), row.getUpdatedAt());
        insertAudit(audit, row.getUpdatedAt());
        return true;
    }

    /** 在当前存档事务里写审计行；写不进去整笔回滚，由调用方重试整笔存档。 */
    private void insertAudit(List<AuditOutboxEntry> audit, long now) {
        for (int from = 0; from < audit.size(); from += AUDIT_INSERT_BATCH) {
            mapper.insertAuditOutbox(audit.subList(from, Math.min(from + AUDIT_INSERT_BATCH, audit.size())), now);
        }
    }

    /**
     * 读玩家玩法数据。建角已同事务写入合法空 protobuf；缺行或 null 是存档损坏，禁止读取补空。
     *
     * @throws IllegalStateException 存量字节解析失败（损坏）：调用方按加载失败处理，不让玩家带着丢了玩法数据的状态进场
     */
    public PlayerState loadState(long playerId) {
        PlayerStateRow row = mapper.selectState(playerId);
        byte[] data = row == null ? null : row.getData();
        if (data == null) {
            throw new IllegalStateException("player_state 缺行或数据为 null，拒绝作为初始状态加载");
        }
        try {
            return PlayerState.parseFrom(data);
        } catch (InvalidProtocolBufferException e) {
            throw new IllegalStateException("player_state 解析失败 player_id=" + Long.toUnsignedString(playerId), e);
        }
    }

    /**
     * 只释放归属、不写状态（进场失败 / 取消 / 从未送达）。带围栏：epoch 已变或已释放时什么也不做。
     *
     * @return true 表示这次确实释放了
     */
    @Transactional
    public boolean releaseOwnership(long playerId, long ownerEpoch) {
        OwnerState owner=lockedOwner(playerId);
        if(owner==null || owner.ownerEpoch()!=ownerEpoch || owner.released()
                || mapper.selectBlockingFinalEpoch(playerId)!=null || mapper.selectFinalSave(playerId,ownerEpoch)!=null) return false;
        return mapper.releaseOwner(playerId, ownerEpoch, clockMs.getAsLong()) == 1;
    }

    /** 加载失败只放弃同一原件的持有代；保留OPEN原收据，不给空原件补权。 */
    public boolean releaseSceneAdmission(RoleAdmissionIdentity original, String expectedAccount, Duration timeout) {
        byte[] originalBytes = SceneAdmissionAuthority.original(original);
        if (expectedAccount == null || expectedAccount.isBlank()) throw new SecurityException("场景原账号未提供");
        return withinDeadline(timeout, () -> {
            long playerId = original.getPlayerId(), epoch = original.getOwnerEpoch();
            OwnerState owner = lockedOwner(playerId);
            if (owner == null || owner.ownerEpoch() != epoch || owner.released() || tradeLocked(playerId)
                    || mapper.selectBlockingFinalEpoch(playerId) != null) return false;
            PlayerRow row = mapper.selectById(playerId);
            if (row == null || row.getOwnerRevision() != original.getOwnerRevision()
                    || !expectedAccount.equals(row.getAccount())) return false;
            FinalSaveRow admission = mapper.selectFinalSave(playerId, epoch);
            if (admission != null && (!"OPEN".equals(admission.status()) || admission.protocolVersion() != 1
                    || admission.saveSeq() != 1 || !original.getSceneInstanceId().equals(admission.sourceInstance())
                    || !Arrays.equals(originalBytes, mapper.selectFinalAdmissionProto(playerId, epoch).orElse(null)))) return false;
            return mapper.releaseOwner(playerId, epoch, clockMs.getAsLong()) == 1;
        }, false);
    }

    /**
     * 写者续约：把仍由对应 epoch 持有的归属的租约延到现在 + {@link #OWNER_LEASE}。
     *
     * <p>每 {@link #RENEW_BATCH} 人一笔事务。库慢、断线而没续成的那一批不算失去：记日志，下一轮再续，别的批照常续。
     *
     * @param leases 同一玩家至多一项（一个写者对一个玩家只持有一个 epoch）
     * @return 读到行、确认续不上的归属（epoch 已被夺走、已释放或玩家已不存在）：持有它们的内存实例必须丢弃
     * @throws IllegalArgumentException 同一玩家出现多次
     */
    public List<OwnerLease> renewOwnerLeases(Collection<OwnerLease> leases) {
        List<OwnerLease> all = List.copyOf(leases);
        Set<Long> distinct = new HashSet<>();
        for (OwnerLease lease : all) {
            if (!distinct.add(lease.playerId())) {
                throw new IllegalArgumentException("续约列表里同一玩家出现多次 player_id=" + Long.toUnsignedString(lease.playerId()));
            }
        }
        List<OwnerLease> lost = new ArrayList<>();
        long until = clockMs.getAsLong() + OWNER_LEASE.toMillis();
        for (int from = 0; from < all.size(); from += RENEW_BATCH) {
            List<OwnerLease> batch = all.subList(from, Math.min(all.size(), from + RENEW_BATCH));
            try {
                List<OwnerLease> gone = transactions == null ? renewBatch(batch, until)
                        : withinDeadline(Duration.ofSeconds(3), () -> renewBatch(batch, until), null);
                if (gone == null) throw new QueryTimeoutException("owner lease renewal ran out of time");
                lost.addAll(gone);
            } catch (RuntimeException failure) {
                log.warn("owner lease renewal failed, the next round retries: players={}", batch.size(), failure);
            }
        }
        return lost;
    }
    private List<OwnerLease> renewBatch(List<OwnerLease> batch,long until){
        lockRoutes(batch.stream().map(OwnerLease::playerId).toList());
        if(mapper.renewOwnerLeases(batch,until)>=batch.size())return List.of();
        Set<Long> held=new HashSet<>(mapper.selectStillHeld(batch));return batch.stream().filter(lease->!held.contains(lease.playerId())).toList();
    }

    /**
     * 交出之后新 epoch（E+1）由谁持有（{@link #handOffOwnership} 的最后一个参数）。两种模式只差提交时 {@code owner_released} 写 0 还是 1：
     * 判定条件（仍由 E 持有、未释放、剩余租约够）、写回的冻结快照、E → E+1、租约值都相同。
     */
    public enum HandOffMode {
        /**
         * 交出并保持（批次 5.2，跨节点换图）：E+1 <b>未释放</b>，租约 = {@code leaseUntil}，等同 zone 的目标节点收到交出通知后续约。
         * 目标节点没接住时要有人释放 E+1，否则只能等租约过期。
         */
        HOLD(0),
        /**
         * 交出并释放（批次 5.4，跨 zone 传送，zone-travel-spec §5.2）：E+1 <b>同时释放</b>，库里没有持有者——目标 zone 的 login
         * 夺权立即成功、得到 E+2，不必等租约。{@code leaseUntil} 照样写，但这时它对夺权没有语义（夺权先看释放标记），
         * 只当这次尝试的标识。提交之后 E 的一切写（在线存盘、最终写回、续约、释放）都被围栏拒；对 E+1 的释放是空操作。
         */
        RELEASE(1);

        /** 提交时写进 {@code owner_released} 的值。 */
        private final int released;

        HandOffMode(int released) {
            this.released = released;
        }
    }

    /** {@link #handOffOwnership} 的结果。 */
    public sealed interface HandOffResult {

        /**
         * 已交出：库里 epoch = {@code newEpoch}（交出前 + 1）、租约 = 传入的 {@code leaseUntil}；冻结快照已落库。
         * 释放标记随模式：{@link HandOffMode#HOLD} 未释放（由接手的节点持有），{@link HandOffMode#RELEASE} 已释放（没有持有者）。
         */
        record HandedOff(long newEpoch) implements HandOffResult {
        }

        /**
         * 没提交、什么也没改：仍由交出方的 epoch 持有、未释放，但剩余租约不足安全边际（续约近期在失败，交出不安全）。
         * {@code owner} 是同一事务里加锁读到的那一行。
         */
        record LeaseTooShort(OwnerState owner) implements HandOffResult {
        }

        /**
         * 没提交、什么也没改：epoch 已不是交出方的，或已释放（{@code owner} 是同一事务里加锁读到的那一行），
         * 或玩家不存在（{@code owner == null}）。注意：交出方自己更早一次已提交、只是应答丢了的交出，在这里也表现为
         * Fenced(epoch + 1, 未释放, 那次写下的租约)，由调用方按租约值认领（见 {@link #handOffOwnership}）。
         */
        record Fenced(OwnerState owner) implements HandOffResult {
        }
    }

    /**
     * 原子交出归属（跨节点换图，归属协议第 6 步）：一笔事务里带围栏写回冻结快照（player 行 + {@code player_state}，
     * {@code saved_epoch} 写交出方的 epoch E），并把 {@code owner_epoch} 加一到 E+1、保持未释放、租约置 {@code leaseUntil}。
     * 只有仍由 E 持有、尚未释放、且剩余租约 {@code owner_lease_until >= requireLeaseAtLeast} 时才提交；否则同一事务里加锁读出那一行，
     * 区分 {@link HandOffResult.LeaseTooShort} 与 {@link HandOffResult.Fenced}，什么也不改。
     *
     * <p><b>为什么要剩余租约下限与租约值</b>：调用方的瞬时故障重试会把「已提交、应答丢了」的交出再执行一遍，第二次读到 (E+1, 未释放)。
     * 别人能拿到 E 的下一代只有一种可能——E 的租约过期后夺权。调用方每次尝试取 {@code now_i}，传
     * {@code requireLeaseAtLeast = now_i + M}、{@code leaseUntil = L_i = now_i + 租约}：只要某次尝试提交了，那一刻 E 至少还有 M 的租约，
     * 而且 (E+1, 未释放, 租约 ∈ {L_i}) 只可能是自己写下的（目标节点拿到交出通知之前不会续 E+1）。
     *
     * <p>{@code timeout} 是这笔事务（不含提交）的时限：每条语句的 JDBC 查询超时取事务剩余时间（MyBatis 从 Spring 事务推出），
     * 行锁等待也受它约束；超时抛 {@link org.springframework.dao.QueryTimeoutException} 或
     * {@link org.springframework.transaction.TransactionTimedOutException}，事务回滚。提交本身只受连接的 socketTimeout 约束，
     * 提交中途断开就是「结局不明」，用 {@link #probeOwnership} 判定。
     *
     * @param frozen              冻结快照（{@code ownerEpoch} = 交出方持有的 E；{@code updatedAt} 由本方法填）
     * @param leaseUntil          E+1 的租约到期时刻（Unix 毫秒），同时是这次尝试的标识
     * @param requireLeaseAtLeast E 的剩余租约下限（Unix 毫秒）：{@code owner_lease_until} 小于它就不交出
     * @param timeout             事务时限，向上取整到秒，至少 1 秒
     * @throws IllegalStateException 提交后读到的 epoch 不是 E+1（不变量被破坏，事务回滚），或本实例没有事务管理器
     */
    public HandOffResult handOffOwnership(PlayerRow frozen, PlayerState state, long leaseUntil, long requireLeaseAtLeast,
                                          Duration timeout) {
        return handOffOwnership(frozen, state, leaseUntil, requireLeaseAtLeast, timeout, HandOffMode.HOLD);
    }

    /**
     * 原子交出归属，按 {@code mode} 决定 E+1 是否同时释放。{@link HandOffMode#HOLD} 就是上面五个参数的形式（跨节点换图）；
     * {@link HandOffMode#RELEASE}（跨 zone 传送）在同一笔事务里把 {@code owner_released} 置 1：提交即「冻结快照已落库、E 再也写不进来、
     * 库里没有持有者」，目标 zone 的 {@link #claimOwnership} 立即得到 E+2。
     *
     * <p>除释放标记外，两种模式的事务完全相同：同一个判定条件、同样写回 player 行与 {@code player_state}（{@code saved_epoch} = E）、
     * 同样的三种结果与时限语义，参数含义见五个参数的重载。没提交的两种结果（{@link HandOffResult.LeaseTooShort}、
     * {@link HandOffResult.Fenced}）不看模式——库里什么也没改。
     *
     * <p>RELEASE 下调用方的重试改判与探测要按另一张表判：「已提交、应答丢了」的那次尝试读回来是 (E+1, <b>已释放</b>, 那次写下的租约)，
     * 而不是 HOLD 的 (E+1, 未释放, …)；提交后别人立即就能夺到 E+2，所以读到 ≥ E+2 既可能是「本次已提交、随后被接手」，
     * 也可能是「本次没提交、E 是被别人夺走的」，不能当成已提交的证据。改判规则在调用方（game-scene 的存储适配），这里只负责把这一笔事务做对。
     *
     * @param mode 不能为 null
     * @throws IllegalStateException 提交后读到的 epoch 不是 E+1（不变量被破坏，事务回滚），或本实例没有事务管理器
     */
    public HandOffResult handOffOwnership(PlayerRow frozen, PlayerState state, long leaseUntil, long requireLeaseAtLeast,
                                          Duration timeout, HandOffMode mode) {
        return handOffOwnership(frozen, state, List.of(), leaseUntil, requireLeaseAtLeast, timeout, mode);
    }

    /** 同上，并把 {@code audit} 写进审计发件箱：交出提交才有，没提交的两种结果一行都不写。 */
    public HandOffResult handOffOwnership(PlayerRow frozen, PlayerState state, List<AuditOutboxEntry> audit, long leaseUntil,
                                          long requireLeaseAtLeast, Duration timeout, HandOffMode mode) {
        Objects.requireNonNull(mode, "mode");
        return transaction(timeout).execute(status -> {
            long playerId = frozen.getPlayerId();
            long epoch = frozen.getOwnerEpoch();
            OwnerState locked=lockedOwner(playerId);
            if (locked != null && tradeLocked(playerId)) throw new IllegalStateException("角色交易冻结中，禁止交出归属");
            if(!completePendingForOwner(playerId,locked))
                throw new IllegalStateException("最终意图未完成，禁止交出归属");
            long now = clockMs.getAsLong();
            frozen.setUpdatedAt(now);
            if (mapper.updateStateAndHandOff(frozen, leaseUntil, requireLeaseAtLeast, mode.released) == 1) {
                mapper.upsertState(playerId, state.toByteArray(), epoch, now);
                insertAudit(audit, now);
                Long next = mapper.selectOwnerEpoch(playerId);
                if (next == null || next != epoch + 1) {
                    // 行锁保证同一事务里读到的是本次自增的值；读不到 / 对不上说明表被外部改坏，回滚、不当成交出
                    throw new IllegalStateException("交出后 owner_epoch 不是 E+1 player_id=" + Long.toUnsignedString(playerId)
                            + " E=" + epoch + " 读到=" + next);
                }
                return new HandOffResult.HandedOff(next);
            }
            OwnerState owner = lockedOwner(playerId);
            if (owner != null && owner.ownerEpoch() == epoch && !owner.released()) {
                return new HandOffResult.LeaseTooShort(owner);
            }
            return new HandOffResult.Fenced(owner);
        });
    }

    /**
     * 交出结局不明之后的探测：加锁读归属三列。加锁读会等任何仍持有这一行行锁的在途交出事务结束，所以读到 (E, 未释放) 时
     * 那笔事务一定已回滚、不会再提交；读到 (E+1, 未释放, 自己写过的租约值) 就是自己的提交。
     *
     * @param timeout 事务时限（含行锁等待），向上取整到秒，至少 1 秒；超时抛 {@link org.springframework.dao.QueryTimeoutException}
     *                或 {@link org.springframework.transaction.TransactionTimedOutException}
     * @return 玩家不存在为空
     * @throws IllegalStateException 本实例没有事务管理器
     */
    public Optional<OwnerState> probeOwnership(long playerId, Duration timeout) {
        return Optional.ofNullable(transaction(timeout).execute(status -> lockedOwner(playerId)));
    }

    /**
     * 只拥有自己的新事务；业务语句共享调用方单调截止时刻和Spring原剩余预算。
     * TiDB每句按原剩余时间/原较小queryTimeout与SESSION上限收紧服务器工作预算；
     * JDBC查询与网络计时只为取消响应保留有界余量，每句恢复原值。业务截止和提交前拒绝不延后。
     * 响应/清理可能晚于业务截止；这不承诺任意网络故障时仍在timeout毫秒内返回。MySQL/H2原行为不变。
     * 仅纯业务段的确证超时回timedOut；控制、恢复、提交和回滚失败原样传播。
     * 提交开始后仍遵循原事务/连接的超时合同，不把未知提交结果伪装成TimedOut。
     */
    private <T> T withinDeadline(Duration timeout, Supplier<T> work, T timedOut) {
        TransactionTemplate template = transaction(timeout); // 参数与事务管理器先按原合同校验。
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("带时限玩家写入必须拥有独立的新事务，不能加入外层事务");
        }
        long deadline = nanoClock.getAsLong() + timeout.toNanos();
        return template.execute(status -> {
            if (!status.isNewTransaction()) throw new IllegalStateException("带时限玩家写入没有新事务");
            if (deadline - nanoClock.getAsLong() <= 0) {
                status.setRollbackOnly();
                return timedOut;
            }
            if (routeSource == null
                    || !(TransactionSynchronizationManager.getResource(routeSource)
                        instanceof org.springframework.jdbc.datasource.ConnectionHolder holder)
                    || !holder.hasTimeout()) {
                throw new IllegalStateException("带时限玩家写入缺少原Spring有界连接");
            }
            var connection = org.springframework.jdbc.datasource.DataSourceUtils.getConnection(routeSource);
            try {
                if (holder.getConnection() != connection
                        || !org.springframework.jdbc.datasource.DataSourceUtils.isConnectionTransactional(connection, routeSource)) {
                    throw new IllegalStateException("带时限玩家写入不是原Spring绑定连接");
                }
                java.util.function.LongSupplier remaining = () -> {
                    long mono = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(deadline - nanoClock.getAsLong());
                    if (mono < 1) return 0;
                    try { return Math.min(mono, holder.getTimeToLiveInMillis()); }
                    catch (TransactionTimedOutException expired) { return 0; }
                };
                try (var budget = com.game.discovery.sql.StrongTiDbConnectionPolicy
                        .openStatementDeadline(connection, remaining, nanoClock)) {
                    T result;
                    try { result = work.get(); }
                    catch (RuntimeException failure) {
                        boolean pureTypedTimeout = budget.pureWorkTimeoutAllowed(failure)
                                && (failure instanceof TransactionTimedOutException || failure instanceof QueryTimeoutException);
                        if (!(budget.businessTimedOut(failure) || pureTypedTimeout)) throw failure;
                        status.setRollbackOnly();
                        return timedOut;
                    }
                    if (deadline - nanoClock.getAsLong() <= 0) {
                        status.setRollbackOnly();
                        return timedOut;
                    }
                    return result;
                } // 恢复/隔离失败在业务超时catch之外；不能被折叠成TimedOut。
            } catch (SQLException controlOrRestoration) {
                throw new IllegalStateException("玩家语句预算初始化或恢复失败", controlOrRestoration);
            } finally {
                org.springframework.jdbc.datasource.DataSourceUtils.releaseConnection(connection, routeSource);
            }
        }); // commit/rollback及未知提交失败没有任何超时吞并catch。
    }

    /** 带时限的编程式事务（缺省传播 / 隔离级别）。 */
    private TransactionTemplate transaction(Duration timeout) {
        if (transactions == null) {
            throw new IllegalStateException("PlayerStore 没有事务管理器，不支持交出 / 探测 / 带时限的建角与夺权");
        }
        TransactionTemplate template = new TransactionTemplate(transactions);
        template.setTimeout(timeoutSeconds(timeout));
        return template;
    }

    /** 事务时限向上取整到秒（JDBC 查询超时的粒度），至少 1 秒。 */
    static int timeoutSeconds(Duration timeout) {
        if (timeout == null || timeout.isNegative() || timeout.isZero()) {
            throw new IllegalArgumentException("事务时限必须为正: " + timeout);
        }
        long seconds = timeout.plusMillis(999).toSeconds();
        return (int) Math.min(Integer.MAX_VALUE, Math.max(1, seconds));
    }

    /**
     * 从重键异常链里取出 MySQL 报告的索引名（去掉 8.0.19+ 带的表名前缀），取不到返回 null。
     * MySQL 的消息形如 {@code Duplicate entry 'x' for key 'player.uk_player_name_key'}；
     * 取<b>最后一个</b> {@code for key '}，因为被撞的值本身出现在它前面。
     */
    static String duplicatedKeyName(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (!(t instanceof SQLException sql) || sql.getErrorCode() != MYSQL_DUPLICATE_ENTRY || sql.getMessage() == null) {
                continue;
            }
            String message = sql.getMessage();
            int start = message.lastIndexOf(DUPLICATE_KEY_MARKER);
            if (start < 0) {
                continue;
            }
            start += DUPLICATE_KEY_MARKER.length();
            int end = message.indexOf('\'', start);
            if (end < 0) {
                continue;
            }
            String key = message.substring(start, end);
            int dot = key.lastIndexOf('.');
            return dot >= 0 ? key.substring(dot + 1) : key;
        }
        return null;
    }
}
