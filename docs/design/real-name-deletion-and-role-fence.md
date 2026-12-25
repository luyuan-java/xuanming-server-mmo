# 实名认证、防沉迷、账号注销与角色栅栏（Java 独立版设计）

## 需求分析

对照权威主仓 `xuanming-server-mmo-cpp`（HEAD `5c0a518a6`）的实名防沉迷、账号注销、渠道身份记录与角色栅栏能力，Java 版需在不依赖任何 C++/Go 进程的前提下闭环以下客户端与运维契约：

1. **国家新闻出版署（NPPA）实名认证与防沉迷**：
   - `POST /api/real-name`（`game-gateway` → `game-login` `AccountLoginService.submitRealName`）：以 `access_token` 鉴权，姓名与身份证号只走本地 GB 11643 校验与 NPPA AES-128-GCM 加密报文，不落库明文、不进日志；支持实名通过（`AuthOK`）、48 小时待查（`AuthPending` + 登录自动回查 `resolvePending`）、不匹配（`AuthFailed`）、每日次数上限、全服 Redis GCRA 限流（Check 80/s burst 10、Query 240/s burst 20、Loginout 8/s）与 16 分片 Redis 上下线会话账本 + 1s 后台 `NppaReporter`。
   - 登录期防沉迷裁决（`AntiAddictionGate`）：对非平台托管渠道（`SelfManaged`）未实名账号拒绑会话（`kLoginRealNameRequired = 2042`），已实名未成年人按 `AntiAddictionRules.Calendar` 校验周五/六/日及法定节假日 20:00–21:00 可玩时段（非时段拒登 `kLoginMinorNotInPlayTime = 2048`；可玩时段返回 `play_deadline_ms`）。
   - `game-gate` 会话截止踢线：收到 `BindAccount{play_deadline_ms > 0}` 时在连接专属 Netty EventLoop 上定时到点推送 `kLoginMinorPlayTimeOver = 2049` 并关闭会话。
   - `game-payment` 实名联动：经 Dubbo `LoginAdminService.realNamePiOfPlayer` 查询玩家对应账号的 `real_name_pi`，使 `minor-spending-gate=realname` 闭环生效。
2. **账号注销全链路（申请、冷静期、撤销、执行、回执与客服代办）**：
   - `POST /api/account/delete`（需重新凭据认证，不收 `access_token`；Apple 账号可选先换票再提交冷静期后撤销授权）与 `POST /api/account/delete/cancel`（冷静期凭 `access_token` 撤销）。
   - 登录应答（`LoginResponse` / `HttpLoginResponse`）带回 `account_deletion_state`、`account_deletion_execute_after`、`previous_account_deleted_at` 与 `anti_addiction`；冷静期/执行中账号禁止建角与进游戏（`kLoginAccountDeletionPending = 2038`），已注销账号用旧 `access_token` 登录不复活账号行。
   - 后台执行器（`AccountDeletionExecutor`）：每 30s 按租约认领冷静期满或租约过期的账号 → 吊销全部令牌家族（`LoginTokens.revokeAll`）→ 经 `OwnerTakeovers` 踢线 → 逐角通过跨域角色栅栏校验并删除角色（同一事务写一行待清名单 `account_role_removal`）→ 各域（帮会、匹配、交易、收件箱、好友、邮件、组队）各自分批清完他的数据才删名单行（见文末「注销清单」）→ 没有角色也没有名单后写入只含账号 SHA-256 摘要的 `account_deletion_receipt` 并删除 `account` 行。
3. **运维接口与角色栅栏 / 渠道身份档案 / 刷新令牌 IP 限流**：
   - `LoginAdminService`（Dubbo group `login`）：`resetAccountRealName`（426 语义，清 `real_name_pi` 与待查 Redis 键）、`scheduleAccountDeletion`（427 语义，跳过 `guild_leader` 自助拦阻，回执 `source=2`）、`realNamePiOfPlayer`。
     前两条是甲级后台命令（2026-12-25）：只收 `game-gm-admin` 的调用（`realNamePiOfPlayer` 只收 `game-payment`），请求必须带双人复核批准记录 `approval`，发起人等于请求里的 `operator`；没有请求号、重放收敛到同一个终态，所以不核批准号（同 Go `loginadmin/admin_approval.go`）。本机开发可用 `game.login.admin-allow-unapproved`（`GAME_LOGIN_ADMIN_ALLOW_UNAPPROVED`）放行不带记录的调用，每次计入 `game_admin_unapproved_accepted_total{service="login"}`，生产模式开着拒绝启动。
     Go 的第三条 `RemovePlayersFromAccounts`（摘孤儿角色）不在这里：Java 的角色行与初始存档在同一个事务里插入，正常流程不会有「有归属、没存档」的角色；库被人动过时用 `game-data` 管理口 `POST /admin/players/{player}/detach-orphan`，删法就是下面「谁来清」的删角事务，数据也照待清名单清。
   - `account_channel_identity` 表与 `upsertAccountChannelIdentity` / `findPlayerChannelIdentity`，登录落库渠道与 `open_id`。
   - 角色栅栏：在既有 `RolePendingFence` 基础上补齐 `RoleDeletionPrecheck`（检查寄售冻结 `role_listed`、最终存档阻塞、跨域挂起与帮主拦阻 `guild_leader`），两种冻结各自放行什么见文末「角色围栏」。
   - 顺带收口 `PARITY.md` 2026-11-20 登记项：`POST /api/refresh-token` 接入共享 IP 令牌桶（`RateLimiter.checkIpOnly`，跳过分波、区桶与账号冷却，超限回 HTTP 200 `code=429` `IP_RATE_LIMIT`）。

## 设计分析

### 1. 数据层权威（`game-player-store`）
沿用 Java 版单一事务权威库（`${game.namespace:game}`），零引入新进程：
- `account` 表新增 6 列：`real_name_pi VARCHAR(64) NOT NULL DEFAULT ''`、`deletion_state TINYINT UNSIGNED NOT NULL DEFAULT 0`、`deletion_requested_ms BIGINT NOT NULL DEFAULT 0`、`deletion_execute_after_ms BIGINT NOT NULL DEFAULT 0`、`deletion_lease_until_ms BIGINT NOT NULL DEFAULT 0`、`deletion_source TINYINT UNSIGNED NOT NULL DEFAULT 0`。
- 新增 `account_deletion_receipt`（`account_digest BINARY(32) PK`、`requested_ms`、`deleted_ms`、`source`）与 `account_channel_identity`（`account VARCHAR(64) PK`、`channel`、`open_id`、`updated_at`）；2026-12-22 加 `account_role_removal`（`player_id PK`、`account`、`owner_revision`、`started_ms`，按账号有索引）。
- `PlayerStore` 在 `account` 行锁事务内原子实现：`readAccountLifecycle`、`setRealName`（只写空列 CAS）、`resetRealName`、`findRealNamePiByPlayerId`、`requestAccountDeletion`、`cancelAccountDeletion`、`claimDueAccountDeletions`、`removeRoleForDeletion`、`finishAccountDeletion`；并在 `createPlayerWithinCap` 锁 `account` 行时直接拒绝 `deletion_state != 0`。

### 2. 令牌家族全量吊销与防沉迷组件（`game-login`）
- `LoginTokens` 新增 `revokeAll(String account)`，`RedisLoginTokens` 读取账号家族索引 ZSET 逐族调用既有 `REVOKE_SCRIPT` 并删除索引。
- `com.game.login.compliance` 包收敛全部合规逻辑：`NppaClient`（纯 JDK `HttpClient` + `Cipher("AES/GCM/NoPadding")` + SHA-256）、`NppaQuota`（Redis GCRA Lua）、`NppaLedger`（16 分片 `{nppa:<shard>}` Lua）、`NppaReporter`（1s `ScheduledExecutorService`）、`RealNameService`、`AntiAddictionGate`、`AccountDeletionService`、`AccountDeletionExecutor`（30s `ScheduledExecutorService`）、`LoginAdminRpcService`。
- `NppaRedisKeys` 通过构造器注入的 `RedisKeys.prefix()` 派生键名，遵守多租户命名空间约束且不产生硬编码 `game:`。

### 3. 网关与门服对接（`game-api` / `game-gateway` / `game-gate` / `game-payment`）
- `game-api`：`AccountLoginService` 新增 `submitRealName`、`requestAccountDeletion`、`cancelAccountDeletion` 默认方法；新增 `LoginAdminService`；`client_call.proto` 的 `BindAccount` 追加 `uint64 play_deadline_ms = 2`。
- `game-gateway`：`HttpLoginResponse` 追加可空字段（零值省略，保持存量 JSON 单测逐字节兼容）；`LoginController` 增加 `/api/real-name` 并为 `/api/refresh-token` 接入 `RateLimiter.checkIpOnly`；新增 `AccountDeletionController`（`/api/account/delete`、`/api/account/delete/cancel`）；`RateLimiter.Scope` 新增 `REAL_NAME("real-name")`。
- `game-gate`：`ClientSession` 增加 `playDeadlineTask`，`ClientDispatcher.applyDirectives` 处理 `BindAccount.play_deadline_ms` 挂上 EventLoop 定时器并在断线时取消。
- `game-payment`：`PaymentConfiguration` 通过可选 `@DubboReference` 接入 `LoginAdminService` 暴露 `RealNameReader` bean，开启 `minor-spending-gate=realname` 时自动生效。

## 思想分析

- **单一真相与最小增量**：Java 版所有业务域已共用同一事务权威 SQL 库与 `RolePendingFence`，因此账号注销预检、角色墓碑删除、实名绑定直接复用 `PlayerStore` 的行锁事务与 `RolePendingFence`，不另起类似 Go `data_service` 的冗余代理进程。
- **Java 标准并发与生命周期**：NPPA 加密/签名全部用 JDK 21 标准 JCA/JCE 与 `java.net.http.HttpClient`；`NppaReporter` 与 `AccountDeletionExecutor` 使用平台守护线程 `ScheduledExecutorService` + Spring `SmartLifecycle` 优雅停机；`game-gate` 未成年人到点踢线直接挂在连接所属 Netty `EventLoop`，零跨线程竞态。
- **配置默认安全与向后兼容**：默认 `game.login.anti-addiction.enabled=false` 保持存量开发/机器人切片零破坏；开启时强制校验 `NPPA_SECRET_KEY`（32 位 hex）与日历配置，缺失即 fail-fast 拒启。

## 漏洞分析

1. **隐私泄露风险（PII / 凭据进日志或堆栈）**：姓名、身份证号、口令、`access_token`、`authorization_code` 绝不进日志与 DTO `toString()`；`account_deletion_receipt` 只保存账号的 `SHA-256` 32 字节摘要。
2. **并发越权建角 / 复活已注销账号**：
   - 建角事务 `createPlayerWithinCap` 必须在锁住 `account` 行后复查 `deletion_state == 0`，防止注销提交与并发建角竞态。
   - `access_token` 路径调用 `readAccountLifecycle(account, create=false)`，避免注销完成后凭旧缓存/旧令牌自动重建账号行。
3. **重放与抢绑实名**：`setRealName` 采用条件更新 `WHERE account = ? AND real_name_pi = ''`，同一 `pi` 重放幂等成功，不同 `pi` 返回库中已有 `pi` 并回 `kLoginRealNameAlreadyBound (2046)`。
4. **重复申请刷新冷静期 / 执行中误撤销**：`requestAccountDeletion` 对 `PENDING/DELETING` 原样返回既有 `execute_after_ms` 不刷新倒计时；`cancelAccountDeletion` 在 `DELETING` 状态严格回 `TOO_LATE (2040)`。
5. **未成年人边界与时钟回拨**：`game-gate` 若收到 `play_deadline_ms <= now` 直接安排 0ms 延迟在发送完应答后踢线；NPPA 上报严格过滤超过 150s 的旧事件避免整批被拒绝，配额不足时先放回待发队列而非丢弃。
6. **IP 限流误伤正常续期**：`/api/refresh-token` 仅过 `checkIpOnly`（共享 IP 桶 + fail-open），绝不经过波次、区桶与账号冷却。

## 步骤分析

1. **`game-player-store`**：升级 `game-player-schema.sql`、`PlayerMapper`、`RoleDeletionPrecheck` 与 `PlayerStore`（实名、注销全状态机、渠道身份、建角注销门禁），补充 H2 事务回归测试。
2. **`game-api`**：扩展 `client_call.proto`（`BindAccount.play_deadline_ms`）、`AccountLoginService`，新增 `LoginAdminService`，编译验证并安装。
3. **`game-login`**：实现 `LoginTokens.revokeAll`、`com.game.login.compliance.*`（`NppaClient`/`NppaQuota`/`NppaLedger`/`NppaReporter`/`RealNameService`/`AntiAddictionGate`/`AccountDeletionService`/`AccountDeletionExecutor`/`LoginAdminRpcService`/`ComplianceProperties`），接入 `AccountLogin`/`LoginHandler`/`CreatePlayerHandler`/`EnterGameHandler`/`LoginAccountService`/`LoginClientMessageService`/`LoginConfiguration`，补充单测。
4. **`game-gateway`**：扩展 `HttpLoginResponse`、`LoginController`（`/api/real-name`、`/api/refresh-token` IP 限流）、`RateLimiter.checkIpOnly`、`LoginHttpService`、`AccountDeletionController` 及 DTO，补充单测。
5. **`game-gate` & `game-payment`**：`game-gate` 实现 `BindAccount.play_deadline_ms` 定时踢线（2049）并补单测；`game-payment` 接入可选 `LoginAdminService` 作为 `RealNameReader` 并验证。
6. **全链路回归与收口**：按依赖顺序 `mvn -o -B install` 并运行全部目标模块测试，更新 `PARITY.md` 后提交推送。

## 执行步骤

1. 落盘设计文档 `docs/design/real-name-deletion-and-role-fence.md`。
2. 改造 `game-player-store` 并通过单测与本地安装。
3. 改造 `game-api` 并通过单测与本地安装。
4. 改造 `game-login`、`game-gateway`、`game-gate`、`game-payment` 并逐模块运行全量回归测试。
5. 更新 `PARITY.md`，精确暂存本批文件与对账段落，中文提交并推送 `origin/main`。

## 角色围栏（2026-12-24）

`RolePendingFence` 在同一个事务里（调用方已锁住玩家行）查这个角色还有没有没办完的跨域事务，查到就挡。三个入口，挡的范围不同：

| 入口 | 谁用 | 已完赛、只等他本人结算的一局 | 收件箱里没执行的战斗结算与好友赠礼 | 欠他的赠礼退款 |
|---|---|---|---|---|
| `blockedForRemoval` | 注销：申请时试探、执行时删角（`RoleDeletionPrecheck.SQL_FULL`） | 放行 | 放行 | 放行 |
| `blockedForTransfer` | 角色买卖过户冻结（`PlayerTradeStore.beginFreeze`） | 挡 | 挡 | 挡 |
| `blocked` | 其余：冻结中的寄售补一份新的过户凭据前的复核、本机角色导入工具 | 挡 | 挡 | 挡 |

- 删角为什么放行：冷静期和执行期里他进不了游戏，这几样只有他上线才会执行，挡住就永远注销不掉。它们只改他自己的存档，角色删掉之后由各域收尾作废（见下面的注销清单）。
- 「已完赛」要两个条件都成立：票 `match_global_ticket.state=3`，且这一局 `match_battle_completion.terminal_decision=1`。票在建房成功时就是 3，只看票会把还在打的局也放过去。
- 过户为什么连在途的个人结算也挡：结算原件上写着原主的账号与修订号，换主之后收件箱核不过归属，这笔结算就永远投不出去。对应 C++ 的 `match_battle_settlement_source.dispatch_state=1`，Java 是 `match_battle_player_completion.applied=0` 且 `owner_revision<>0`（`owner_revision=0` 是没有原主的旧归档，不挡）。
- 过户被挡时先当场记账一次：收件箱里已经执行、只是匹配后台还没来得及标记的（一次最多 8 笔），在冻结事务里标成已入账，票随之释放，再判一遍。没执行的照旧挡。
- 空值与认不出的状态，三个入口都挡；查询失败或超时按抛异常处理，不当成「没有」。
- 没结案的交易合同，三个入口都挡，买、卖两侧各查一次（各走自己的「当事人 + 状态」索引；合成一条 `OR` 就要读完他的全部历史合同）。例外只有一种：官方商城合同的买家身份已经不可逆地不是现在的主人（角色现在的修订号更大，或相同而账号不同）。引擎每一步都先核合同里的原身份，对不上一条腿都不发，所以放行不会丢东西；不放行的话，前主人的订单被渠道拒付之后合同停在人工，现主人的角色就再也卖不掉、删不掉。在途的资产指令不在例外里，仍由资产指令那一条挡住。
- 一个角色作为买家最多核对 256 张没结案的合同，超过就算挂起：不能只看一截就说没有。对应 C++ 的 `role_authority.go`（`officialContractOfFormerOwner`、`rolePendingCommerce`）。

代码：`game-player-store` 的 `RolePendingFence`，用例 `RolePendingFenceTest`、`PlayerTradeEligibilityTest`；`match_battle_player_completion` 为这条查询加了索引 `(player_id, applied, battle_id)`。C++ 对照：`docs/design/account-deletion.md` §6.2「已完赛、只等结算的一局」。

## 注销清单（2026-12-22）

规则（同 C++ 仓 `docs/design/account-deletion.md` §6.2）：一张表只要有一列像玩家号、账号、名字、第三方标识、IP 或设备号，表名就要用反引号写进这一节，说清楚是删、去标识还是保留，以及理由。`game-login` 的 `AccountDeletionInventoryTest` 扫全仓的表声明守着，漏写就红。「只有玩家号、没有账号」可以是保留的理由（账号行删掉之后它还原不出人），「忘了」「量小」不是。

### 谁来清，清不完怎么办

1. 删角事务（`PlayerStore.removeRoleForDeletion`）先写一行 `account_role_removal`（玩家号、账号、修订号），再删角色自己的四张表，一起提交。
2. `AccountDeletionService` 每轮照库里的名单，逐个角色调各参与者的 `purgeRemovedRole(playerId)`：回 `true` 是没有剩的了；回 `false` 是这一批已提交、还有剩，接着要下一批；失败按异常回，留到下一轮。每个账号每轮最多 10 秒。参与者七家：帮会、匹配、交易、收件箱、好友、邮件、组队（收件箱沿用契约的 `PurgeRemovedRoleRequest`，`retry=true` 当作还有剩）。还有一步不走内部接口：代工摊位目录只在 Redis 里，由登录进程自己逐区摘（`CraftProxyStallPurge`，2026-12-25 补）。
3. 参与者全部清完才删名单那一行。名单还有行，账号就走不到「注销完成」；进程重启、换副本都照库里的名单接着清。
   运维单独摘掉的孤儿角色也在名单里，账号却没在注销，按账号认领轮不到：执行器每轮另外取最老的 8 行这样的名单来清（`listRemovalsOutsideDeletion`，2026-12-25），账号照旧能用。
4. 角色和名单都空了，`PlayerStore.finishAccountDeletion` 在一个事务里删账号的三张表、写只含摘要的回执。
5. 卡住了看两个读数：`game.login.account.deletion.overdue`（冷静期满超过 24 小时还没删完的账号数）、`game.login.account.deletion.oldest.removal.age`（待清名单最老一条等了多少秒）。

加一个参与者：在 `game-api` 的内部接口上加 `purgeRemovedRole`，登进 `KillSwitch.DEFAULT_PROTECTED_METHODS`，加进 `LoginConfiguration.accountDeletionService`（后两步漏了，`AccountDeletionInventoryTest` 会红）。提供方要先上：接了却没有提供方，所有注销都会停在「清理中」。

一批发几条语句，不能跟着全服共有的表（赛季、活动）的行数涨：那种表只增不减，照着它一行一行地发，开服久了一批必定超时，整批回滚、下一轮还是一样多，账号就永远注销不掉。一条语句带上全部编号，或者先挑出他有数据的再分批（同 C++ 仓 `docs/design/account-deletion.md` §6.1 末尾，2026-12-25）。

### 逐表归类

| 归谁 | 处置 | 表与理由 |
|---|---|---|
| 登录：角色 | 删 | `player`、`player_state`、`player_final_save`、`player_name_hold`；名单行 `account_role_removal` 清完就删 |
| 登录：账号 | 删 | `account`、第三方渠道与 open_id `account_channel_identity`、可交易额度 `account_role_tradable_quota` |
| 帮会 | 删 | `guild_member`（他是帮主就让位，只剩他一人就解散）、`guild_player_state`、`guild_application`、`guild_player_op_seq`、`guild_daily_counter`、`guild_client_request`；帮战个人行 `guild_war_garrison`、`guild_war_player_state`、`guild_war_credit_owed`；帮徽买断的待退款 `guild_emblem_refund_owed`（有欠款时挡住删角，正常轮不到这里删）。离帮单独一批，他自己的行一次至多 500 行 |
| 帮会 | 保留 | `guild`：帮主只记玩家号。终态的 `guild_asset_op`：资产审计。历练原件 `guild_trial_lobby`、`guild_trial_battle`、`guild_trial_launch_role`（含成员账号串）：别的成员共有的活动历史。`guild_activity_slot`、`guild_activity_reward_owed`：没结束、没发完时挡住删角，之后只剩玩家号与编号。`guild_war_weekly_progress`、`guild_war_bounty`：只记玩家号，旧周与终态行到期清。帮派恩怨墙 `guild_jianghu_grudge_record`（含双方队长名）：两个帮共有，每帮只留最近 20 场；`guild_jianghu_rival_summary` 只有帮名 |
| 匹配 | 删 | `match_rating`、`match_player_battle_report`（随之给共享战报减引用）、`match_battle_script`、`match_battle_script_loadout`、`match_ranked_player_prefs`、`match_ranked_player_season`、`match_ranked_reward`、`match_ranked_battle`、本人侧的 `match_ranked_rivalry`、`match_grudge_relation`、`match_grudge_log`、`match_jianghu_duel_cooldown`、`match_trial_challenge_card`、`match_tactical_puzzle`（连同别人在上面的闯关记录）、`match_tactical_puzzle_clear`；网络画像 `match_global_profile`（含账号串）；走完的入队意图 `match_global_join_intent`、观战 `match_global_watching` 与观战请求头 `match_global_watch_head`（还没收完的观战本来就挡住删角）；问道赛的助威 `match_tournament_cheer`、竞猜 `match_tournament_prediction` 与 `match_tournament_predictor`、奖励 `match_tournament_reward`、收到的邀请 `match_tournament_invite`；摘评级榜的过程行 `match_rank_removal`，摘完就删。代码是 `RemovedRolePurge`，赛事那几张在它调的 `TournamentPurge` |
| 匹配 | 只清名字 | `match_ranked_featured_build`；论剑赛季榜首 `match_ranked_season`；对手那一侧的 `match_ranked_rivalry` 与 `match_grudge_relation`；问道赛的队员行 `match_tournament_member`、对局 MVP `match_tournament_match`、冠军名册与总决赛 MVP `match_tournament_season`：战绩是全队、全服共有的 |
| 匹配 | 保留 | 匹配票、切磋、点名开局与个人结算的原件 `match_global_ticket`、`match_global_challenge`、`match_global_direct_intent`、`match_battle_player_completion`、`match_jianghu_duel_invitation`：双方或全场共有，含账号串；他停在「已完赛、只等结算」的那张票改成已释放。`match_manual_resolution`：人工作废一局的审计，操作人是运维，处置前的票原样存着（全场的，含账号串），一局一行，只在出事故时才有。`match_battle_script_review`：审核流水，留 180 天。`match_tournament_squad`：队名是全队的，队长只记玩家号；他在的草稿队按退队处理，已报名的队把队长交给队友 |
| 匹配 | 到期清 | `match_global_ticket_region`：排队期间的索引行，出队就删。`match_global_watch_request`：观战请求回执，满 7 天删 |
| 组队 | 删 | 请求回执 `team_action`（含账号串）、已过期的邀请与申请 `team_invite_authority`、`team_application_authority`（没过期就挡住删角） |
| 组队 | 只清账号串 | `team_member_authority`：行要留着保住 epoch |
| 组队 | 到期清 | 整队开战原件 `team_launch`、`team_launch_role`：全队共有，含账号串；办完满 30 天连同它的点名意图一起删 |
| 好友 | 删 | `friend`、`friend_request`、`friend_block`、`friend_capacity`：他在哪一侧的行都删；删好友边的同一个事务给对方的好友数减一 |
| 聊天 | 到期删 | `chat_send_authority`、`chat_world_retraction`、`chat_report`、`chat_repeat_event`、`chat_private_daily_target`、`chat_platform_recheck`、`chat_platform_recheck_claim`、`chat_platform_recheck_done`：不接清理接口，由库按 30 天到期删（滥用举证要用，隐私政策写明），见 `architecture.md` §4.14 |
| 收件箱 | 删 | `player_inbox_stream`。欠他的赠礼退款 `player_inbox_gift_refund` 不在收尾里删：退款循环投递时发现角色已删，当场删行 |
| 收件箱 | 去标识 | `player_inbox_item`：赠礼与战斗结算里还没执行的先作废（赠礼同一事务记退款给送礼方），再抹掉载荷、操作者、备注与原账号；行、唯一键、序号与终态留着，生产方重投时凭它分清收过没收过 |
| 收件箱 | 保留 | `player_inbox_audit`：运维审计。赠礼台账 `player_inbox_gift_ledger`：付款可能在注销之后才被撤销，撤回要按送礼方查，只有编号与金额 |
| 邮件 | 删 | `mail_box`、`mail_message`（他是收件人的个人邮件）、`mail_state`、`mail_player_op_seq`、`mail_campaign_recipient`：先锁邮箱行再分批删，邮箱行最后删。还在导入的活动名单里他那一行留着，删了整份名单封不上，封存之后同一轮清理会再来 |
| 邮件 | 保留 | 终态的 `mail_asset_op`：资产审计，满 30 天由清理循环删；没终结的挡住删角。运营审计 `mail_request_receipt`、`mail_campaign` 只有操作人 |
| 交易 | 删 | `trade_favorite`、卖家信用档案 `trade_seller_credit`（账号、最近来源地址、常用设备与网段） |
| 交易 | 去标识 | `trade_seller_review`：他作为买家写过的评价抹掉账号、IP、设备与评语，订单号与评分留着 |
| 交易 | 保留 | 终态的 `trade_listing`、`trade_commerce`、`trade_asset_op` 与核实过的违约 `trade_seller_violation`：与交易对手共有，防欺诈与对账。`trade_player_op_seq`：序号行永不删除，只是计数。角色买卖的过程与收据 `player_trade_freeze`、`player_trade_drain`、`player_trade_transfer`、`player_trade_admission_recovery`：同上，含双方账号串 |
| 支付、商城 | 保留 | 法定保留（税务、退款争议）：`payment_intent`、`payment_txn`、`oms_order`、`commerce_delivery_intent`、`commerce_buyer_guard`、`commerce_official_owner`、`commerce_consignment`、`commerce_consignment_order`、`commerce_seller_income`、`commerce_seller_guard`、`commerce_withdrawal` |
| 榜单 | 摘榜 | `rank_score` 删分，`rank_removed_entry` 立墓碑挡迟到的批次。封榜结算的凭证 `rank_snapshot`、`rank_mail_reward` 只有玩家号与名次，保留 |
| 代工（Redis，不是表） | 删 | 摊位目录 `RedisKeys.craftProxyStalls` 里他的条目（带角色名，没有有效期，会一直公开展示并照常接单）与没回账的口碑 `craftProxyReputation`：逐区摘。热榜小时桶 25 小时自己过期。别人存档里的署名（他代制的技能书、代打的装备）与「最近一位下单侠士」的名字留着：是别人的东西 |
| 数据、运维 | 保留 | `player_snapshot`（上下线快照缺省 14 天；运维快照缺省不过期，是回档的撤销依据）、`transaction_log`（缺省 180 天）。`player_audit_outbox`：投到 Kafka 就删。回档与回收明细 `ops_job_player`、`recall_source`：撤销和举证要用。`gm_command`、`gm_command_audit`、`zone_merge_history`：运维操作审计，名字是操作人的 |

### 只在同步来的契约里、Java 不建的表

`account_directory`、`account_role`、`account_role_admission`、`account_role_ref`、`account_role_rename`、`account_role_trade`、`account_role_transfer_receipt`、`guild_trial_lobby_slot`、`guild_trial_reward_owed`、`match_authority_ticket`、`match_battle_settlement_source`、`match_challenge_invitation`、`match_direct_intent`、`match_join_intent`、`match_network_profile`、`match_role_occupancy`、`match_spectator`、`match_spectator_head`、`match_spectator_intent`、`team_action_receipt`、`team_application_index`、`team_invite_index`、`team_membership`。哪一张开始用了，用例会红，挪进上面的表里再归类。
