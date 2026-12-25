# 运营后台（`game-gm-admin`）

运营和客服改游戏数据的唯一人用入口：发邮件、处置在线玩家、审核战斗剧本、处置商城与交易的人工单、回收与回档、收件箱处罚与撤回赠礼、删榜、代办注销。
它只有 JSON 接口，没有网页，也没有对外入口；怎么连、怎么开各条通道见 [kubernetes.md](../ops/kubernetes.md) 第 4 节「运营后台」。

对照的是 mmorpg 的 `java/gm_admin` 与 `docs/design/admin-identity-and-dual-control.md`。2026-12-25 补齐运维命令之后的口径如下，代码未编译、未运行。

## 需求分析

- **人只面对一个入口。** 各服务的管理接口、网关的 `/admin/**` 都是它的下游，密钥只发给它，不发给人。
- **高风险动作要两个人。** 一个人起草，另一个人批准，才能执行。下游自己再核一遍批准记录，后台配错了也放不过去。
- **做过什么要查得到。** 谁起草、谁批准、参数是什么、每次执行什么结果，都先落库再往下走。
- **结果不明时不许乱重发。** 断线、超时之后，只有下游能认出「这条我做过」的命令才给重试。

| 类别 | 内容 | 入口 | 要不要两个人 |
|---|---|---|---|
| 邮件 | 个人邮件、全服邮件、按名单的活动邮件 | `/gm/mail`、`/gm/system-mail`、`/gm/mail-campaigns` | 要 |
| 在线玩家处置 | 加 / 扣 / 封 / 解货币、改等级、发宝宝、发物品，共七种 | `/gm/player-commands` | 要 |
| 运维命令 | 目录里的 19 条，见下文 | `/gm/ops` | 要 |
| 网关管理写操作 | 区服目录、注册闸口、白名单、公告、热关停 | `/gm/gateway/admin` | 不要，一个人就能做 |
| 战斗剧本审核 | 列待审、通过或驳回 | `/gm/battle-scripts` | 不要 |

在线玩家处置只给开发服和测试服用：场景服跑在正式模式时一律回 1006，什么都不做，这一点和 C++ 版相同。正式环境封禁货币与物品获取、挂欠款走收件箱的处罚命令（`GmSanctionPlayer`），玩家不在线也能执行。

## 设计分析

### 登录与权限

- 请求头带 `Authorization: Bearer <身份提供方签发的 JWT>`。验签名（RS256 / ES256 / EdDSA）、`iss`、`aud`、`exp`、`nbf`，签发超过 12 小时一律重新登录。
- 操作人就是令牌里的 `sub`，只收 `[A-Za-z0-9._@-]`、最长 64 个字符。它原样进流水、审计和下游的批准记录；不另建账号绑定表，免得同一个人换个本地账号就成了「另一个人」。
- 权限只看令牌里的分组（`groups` / `roles`），按 `game.gm.oidc.role-mapping` 映射到三个写死在代码里的角色，每次请求重算。映射写错角色名就拒绝启动。
- 验签公钥一小时内复用；过期或碰到不认识的 kid 才重取，一分钟最多一次；取不到时手上那份最多再用一天，之后回 503，不放行。
- 本地口令表（`game.gm.operators`）只在开发、测试环境认。生产没配身份提供方就拒绝启动。

| 角色 | 能做什么 |
|---|---|
| `gm_operator` | 看；起草并执行各类命令；网关管理写操作；审核战斗剧本 |
| `gm_approver` | 看；批准或驳回各类命令；网关管理写操作 |
| `gm_auditor` | 只看 |

运维命令按下游分权限：`gm:<下游>:read`、`gm:<下游>:prepare`、`gm:<下游>:approve`。批准时按这条命令自己的类别查权限，能批邮件的人不能顺带批退款。

### 一条命令怎么走

```
起草 ─> DRAFT ──另一人批准──> APPROVED ──发起人执行──> SENDING ──> EXECUTED / DELIVERED   做完了
          │                                               ├──────> REJECTED               下游明确没执行
          ├──另一人驳回──> REJECTED_APPROVAL              └──────> UNKNOWN                没拿到定论
          └──发起人撤回──> WITHDRAWN                                  └──能重试的用原申请再执行──> SENDING
```

- **起草即冻结。** 参数、操作人、原因、请求号、时刻一次写死，之后只能按命令号执行。请求号就是批准号，也是下游判重用的号，重试多少次都不变。同一个 `clientRequestId` 原样再来，回原来那张；换了内容回 409。
- **两个人不同判两遍。** 代码里先比一次，更新语句的条件里再比一次。批准人只记第一次。
- **有效期。** 起草后 24 小时内没执行就作废，要重新起草；在线玩家处置只有 5 分钟。已经执行过一次、结果未知的不看有效期，可以一直重试到有定论。
- **调下游不在数据库事务里。** 先提交「正在发送」，再调下游，最后写结果与审计。
- **发到一半进程没了**：状态停在 SENDING。能重试的命令 60 秒后（活动邮件 120 秒）可以接着执行；不能重试的停在那里等人核对。
- **重试被下游拒绝，仍记 UNKNOWN。** 拒绝只说明这一次没执行，前一次到底做没做还是不知道。

下游的答复按三种收：拿到成功答复是做完了；400 / 401 / 403 / 404 / 409 / 413 / 422 或带提示码的答复是明确没执行；断线、超时、其他状态码、读不懂的答复是结果未知。收件箱与榜单的「存储不可用」、登录服的「注销繁忙」也算结果未知：写库出错时它们自己也不知道写没写进去。

### 运维命令目录

写在 `GmOpsCatalog`，目录外的命令和参数一律拒绝。操作人、原因、时刻、请求号、批准记录由服务端填，不在可填参数里。

| 下游 | 命令 | 结果未知后能重试 | 有预览 |
|---|---|---|---|
| mall | `manual/orders/resolve`、`manual/refunds/resolve`、`manual/consignments/resolve`、`manual/incomes/dispute`、`skus/create`、`skus/update`、`skus/stock` | 能 | 无 |
| trade | `ResolveManualContract` | 能 | 有。起草时自动演练一遍，判定不可执行就不建申请 |
| account | `ScheduleAccountDeletion`、`ResetAccountRealName` | 能 | 无 |
| data | `recalls`、`rollbacks` | 能 | 有。回收执行时必须带预览给出的 `planDigest` |
| data | `ops-jobs/cancel`、`players/detach-orphan` | 能 | 无 |
| inbox | `GmSanctionPlayer` | 能 | 无 |
| inbox | `RevokeCosmeticGifts` | 能 | 有。执行时必须带 `expectedPlanDigest` |
| inbox | `VoidItem` | **不能**。重放会得到「已是终态」，分不清是不是自己做的 | 无 |
| rank | `RemoveRankEntry` | 能 | 无 |
| match | `ResolveStrandedFormation` | **不能**。作废过的局再来一次只会答「已有终局」，分不清是不是自己做的 | 有。起草时自动演练一遍，判定不可执行就不建申请 |

- 预览只读，只要该下游的 `read` 权限，不进流水。`POST /gm/ops/preview` 在起草之前用；`POST /gm/ops/commands/{id}/preview` 按冻结的参数再演练一遍，给批准人看现在的结果。
- 处置之前要看的现状：`/gm/ops/mall/manual`、`/mall/orders/{订单号}`、`/mall/skus`、`/trade/contracts`、`/trade/contracts/{合同号}`、`/match/formations`、`/match/formations/{局号}`、`/data/jobs/{作业号}`。
- `GET /gm/ops/catalog` 列出当前登录人看得到的下游、通道开没开、每条命令收哪些参数。

### 下游怎么连

| 下游 | 走什么 | 凭据 | 不配会怎样 |
|---|---|---|---|
| game-data（区服目录、回收、回档） | HTTP，`game.gm.gateway-url` | `GAME_ADMIN_TOKEN` | data 通道关 |
| game-mall | HTTP，`game.gm.ops.mall-url` | `GAME_MALL_ADMIN_SECRET`，按完整路径、时刻、随机数、正文摘要签名 | mall 通道关 |
| game-inbox | HTTP 管理口，`game.gm.ops.inbox-url` | `GAME_INBOX_ADMIN_TOKEN` | inbox 通道关 |
| game-trade | HTTP 管理口，`game.gm.ops.trade-url` | `GAME_ADMIN_TOKEN` 加 `GAME_TRADE_MANUAL_SECRET` 签名 | trade 通道关 |
| game-login | Dubbo，`game.gm.ops.account-enabled` | 只认 `game-gm-admin` 这个调用方 | account 通道关 |
| game-rank | Dubbo，`game.gm.ops.rank-enabled` | `RANK_PRODUCER_SECRET_ADMIN` 签名 | rank 通道关 |
| game-mail | Dubbo，`game.gm.mail-enabled` | `MAIL_PRODUCER_SECRET_ADMIN` 签名 | 邮件入口回 503 |
| game-match | Dubbo，`game.gm.match-ops-enabled` | 剧本审核用 `MMORPG_MATCH_OPS_SECRET` 签名，处置滞留成局用 `MMORPG_MATCH_MANUAL_RESOLUTION_SECRET` 签名 | 剧本审核回 503；match 通道关 |
| game-scene（玩家此刻所在的节点） | Dubbo 按节点目录直连，`game.gm.player-commands-enabled` | `MMORPG_GM_PLAYER_COMMAND_SECRET` 签名，场景服也要配同一个值 | 后台没配回 503；只有场景服没配，命令被拒 |

签名密钥不足 32 字节按没配算。HTTP 只收 HTTPS；明文只给本机回环，或显式打开 `game.gm.allow-insecure-internal-gateway` 的集群内网。不跟随重定向，答复最多 4 MiB，一次调用有总期限。

### 在线玩家处置怎么送到

1. 起草时查玩家在不在线，不在线不建单。
2. 执行时重新查一遍玩家在哪个节点、会话号、归属代次（`owner_epoch`），连同冻结的参数一起签名，直连那个节点，只发一次。
3. 场景服验签：是发给本节点的、从起草到现在不超过 5 分钟、这个命令号没来过。不过就拒绝，不碰玩家。
4. 进场景逻辑线程再核一遍：玩家在、有会话、不在交出途中、不在战斗里，会话号与归属代次还是后台查到的那一次。有一项不符回 1006。
5. 和客户端 GM 指令走同一批服务改数据。宝宝列表和属性面板靠推送刷新。

发出去没拿到答复，记 UNKNOWN，不能重试。命令只在内存里改过、还没落盘时场景服挂掉，也是这个结果，要人登录看一眼。

### 网关管理写操作

`POST /gm/gateway/admin`，正文 `{method, path, body?, ifMatch?}`。只转发名单里的方法与路径（区服建改删、维护与开放、建角开关与上限、白名单、公告、热关停），其余一律 400。口令留在服务端，操作人取登录身份。下游的状态码与正文原样带回。改整个区服要核对版本号，用 `ifMatch` 带过去。

不在名单里的单人写接口（全服产出封禁、gate 排空、场景撤离、审计重放、快照）照旧由 `game-ops` 或直接调 game-data 的接口做，C++ 版的名单里也没有它们。

### 和 C++ 版不一样的地方

| 项 | C++ 版 | Java 版 | 为什么 |
|---|---|---|---|
| 执行 | 批准即执行 | 批准之后由发起人执行 | 前一版就是这样分的两步，下游看到的批准记录一样 |
| 登录 | 后台自带登录页，走授权码换令牌 | 只收令牌，不带登录页 | 没有网页。令牌由身份提供方或放在前面的登录代理给 |
| 重试被拒绝 | 改记 REJECTED | 仍记 UNKNOWN | C++ 的记法会把「做过一次、第二次被拒」写成没执行过 |
| 处罚的签发时刻 | 算进「同一请求号」的比较，原样重放回 409 | 不算 | 时刻是服务端填的，不该让原样重放失败 |
| 回收单张操作的人工了结、登记已核 | 有 | 没有 | game-data 没有对应接口 |
| 在线玩家处置核对的代次 | 登录代次 | 归属代次 | 每次登录、每次换节点都会变，比只认登录更严 |
| 在线玩家处置重复到达 | 回上次的结果 | 验签时拒绝 | 命令号就是签名里的随机数，后台也从不重发 |
| 从账号名单里摘角色 | 按账号摘 | `players/detach-orphan`，只摘已经没有主的角色 | game-data 的做法 |

## 思想分析

- **流水先于动作。** 数据库里有「正在发送」才会真的发，所以不存在「做了但没人知道」。代价是会留下结果未知的单子，由人核对。
- **能不能重试由下游决定，不由后台猜。** 下游按批准号判重，或重放会收敛到同一个终态，目录里才写能重试；写在目录里、起草时冻结，后来改目录不影响旧单子。
- **一次把目录做全。** 每个下游都要批准记录，后台少一条命令，那条处置在生产就没人能做。
- **不做通用转发。** 网关写操作用固定名单，运维命令用固定目录；加一条要改代码，换来的是「后台能做什么」一眼看完。

## 漏洞分析

| 风险 | 怎么挡 |
|---|---|
| 一个人用两个名字自己批自己 | 名字取身份提供方的 `sub`，本地不能改绑；两处比较都按字节 |
| 批准了 A 执行 B | 参数起草时冻结，执行只收命令号；批准人可以按冻结参数当场再演练 |
| 跳过后台直接调下游 | 下游都要批准记录，密钥只挂给后台这个进程 |
| 借后台打内网 | 下游地址启动时核对；路径里的号码只收正整数；网关转发只认名单；不跟随重定向 |
| 用重复键或多余字段绕过核对 | 重复键、多余内容、未知字段、超长正文一律拒绝 |
| 名字或原因带换行，拆坏请求头或签名串 | 名字限字符集；原因不许有控制字符，最多 191 字节（交易那边的上限） |
| 身份提供方换钥、短时不可用 | 不认识的 kid 会重取；取不到时旧公钥最多用一天 |
| 有人拿乱写的 kid 反复来问 | 一分钟最多重取一次 |

还没有挡住的：

- **数据库管理员能改流水。** 每条事件提交后另打一行 `game.audit.gm` 日志，可以对出来，但不能阻止。
- **批准了还没执行的单子撤不掉。** 只能等 24 小时过期。见文末「可选改进」。

## 步骤分析

1. 登录：`GmAdminAuth`（角色与权限）、`OidcJwtVerifier`（验令牌）、`OidcKeySource`（公钥取用）。
2. 流水：`GmCommandJournal`，两张表 `gm_command`、`gm_command_audit`（`db/gm-schema.sql`）。
3. 入口：`GmController`（邮件、剧本、网关转发、批准 / 驳回 / 撤回）、`GmPlayerCommandController`、`GmOpsController`，共用 `GmRestSupport` 的解析与错误映射。
4. 出口：`DubboGmGamePort`（邮件、剧本、在线玩家）、`GmOpsDownstream`（运维命令）、`GmHttp`（HTTP 的几条界限）。
5. 部署：chart 与 compose 里下游地址和密钥的登记，`ServiceSecret` 里各密钥归哪个服务。

## 执行步骤

- 加一条运维命令：先确认下游要批准记录并按请求号判重，再在 `GmOpsCatalog` 加一行、在 `GmOpsDownstream` 拼请求，最后在 `GmOpsControllerTest` 加一条走完起草、批准、执行的用例。
- 加一个下游：另外加地址与密钥两项配置，在 `GmOpsDownstream.enabled` 写明什么算没配，chart、compose 与 `ServiceSecret` 一起改。
- 跑用例：`game-gm-admin` 全部单测（内存库加本机回环，不需要外部服务）。运行结果以主窗口登记的为准。
- 本机登录：启动 `tools/local/start-slice.sh` 之前导出下面这一行，之后请求头带 `X-Gm-Token: smoke-a`。给两个人，是因为起草的人不能批准自己。

  ```bash
  export SPRING_APPLICATION_JSON='{"game":{"gm":{"operators":{"smoke-a":{"username":"alice","permissions":["*"]},"smoke-b":{"username":"bob","permissions":["*"]}}}}}'
  ```
- 本机的切片脚本只接好了商城这一条下游。别的下游照「下游怎么连」一节导出地址、开关与密钥，`GET /gm/ops/catalog` 里 `enabled` 变成 `true` 就是通了。

## 可选改进（负责人没有提过，未做）

- **批准之后还能反悔。** 让发起人或任一有批准权限的人把 APPROVED 的单子作废。现在批错了只能等它过期。
- **待批提醒。** 有新申请时推到运营的即时通讯群，批准人不用自己来翻。
- **世界频道撤回。** `game-chat` 已经有撤回一条公开发言的内部接口，C++ 版后台的目录里没有这条命令，加进来是一行目录加一个调用。
