# 挂机月卡、断线保留离线托管、服务器驱动组队跟随、小游戏同端口 WebSocket 与启动时钟核对设计

> 对齐权威 C++ / Go 仓 `xuanming-server-mmo-cpp` HEAD `5c0a518a6`：
> `java/server_startup/ClockCheck.java`、`docs/design/minigame-websocket-gate.md`（W1–W9）、
> `docs/design/afk-monthly-card.md`、`docs/design/player-connection-lost-hold.md`、
> `docs/design/team-follow-server-trail.md`，以及 `PARITY.md` 2026-11-20/22 安全与收口待做项。

## 1. 需求分析

1. **启动时钟核对（`ClockCheck`）**：
   - 移植主仓 `java/server_startup/ClockCheck.java` 到 `game-common`（`com.game.common.startup.ClockCheck`），纯 JDK 21 零第三方依赖。
   - 在 Kubernetes 环境内探测 API Server `GET /version` 的 `Date` 响应头，偏差超过 30 秒且 `MMORPG_CLOCK_CHECK_MODE != "warn"` 时拒启；非 K8s 或无法访问 API Server 时跳过不阻塞。
2. **小游戏同端口 WebSocket 入口与地址下发（W1–W9）**：
   - `game-gate` 与 `game-battle` 客户端端口同时接受原生 TCP 帧与明文 RFC 6455 WebSocket 升级握手（TLS 由前端边缘终止）：首字节为 `'G'` (`0x47`) 进入 HTTP 升级解析，其余字节直接走原 `ClientFrameDecoder`。
   - 一条 WebSocket 二进制消息承载现有客户端帧字节流，出站编码为 FIN=1 无掩码二进制帧；Ping 回 Pong 且不刷新业务活跃心跳；Close 先交付前面数据帧、回显 Close 后 100ms 短延迟强关；按 RFC 6455 严格校验 8 类违规帧并回 1002/1003/1009 关闭码。
   - `GateTokens.verify` 补齐普通登录票据 `zone_id != 0 && zone_id != selfZoneId` 拒签校验（2026-11-20 审计项 #1）。
   - `ClientWsUrls` 校验 `CLIENT_WS_BASE_URL`（仅 `ws://` / `wss://`、无查询串/片段、宿主机须 IPv4 字面量），经 `GateNodeInfo.client_ws_url` / `BattleNodeInfo.client_ws_url` / `ZoneRedirect.gate_ws_url` 下发到 `AssignGateResponse.gate_ws_url`、`RedirectToGateNotify.target_ws_url`、`BattleAssignedS2C.ws_url` 与 `NetworkProbeTarget.ws_url`。
3. **挂机月卡（`SceneAfkPassClientPlayer` 430–432）**：
   - `GetAfkPass`（430，只读查询）、`BuyAfkPass`（431，客户端幂等键去重、报价一致校验 `32000`、叠加天数上限 `32002`、扣货币 `32001`、受全局冻结与战斗闸保护 `32003`）、`GmSetAfkPass`（432，仅 dev/test 放行、上限 366 天、共用全局可写闸）。
   - 规则表 `AfkPassRule` 接入启动校验（不合法则 `BuyAfkPass` fail-closed 返 `32004`，GM 与托管不受影响）。
   - 权威到期时刻 `afk_pass_expires_at` 与幂等请求号 `afk_pass_last_req_id` 随 `player` 行与 `player_final_save` 同事务按 `owner_epoch` 围栏落盘；Redis 投影仅在确认写成功后标记已同步，失败的 SET/DEL 在后续存盘与 60s 心跳中自愈。
4. **断线保留与离线托管（`ConnectionLostHold`）**：
   - 断线（非主动 `LeaveGame`）进入 25 秒保留窗口（严格小于 login 30 秒租约）：摘除活会话、停止手动移动、保留场景实体与归属。期间重连同顶号：旧实例写回让出，新实例从库载入，旁人的画面不动、实体号不变（`architecture.md` §7 第 2 步）；跟随由客户端进场后重报。
   - 断线那一刻月卡离到期超过 5 秒就转为离线托管（只看这一次，之后才开出来的月卡管下一次断线），挂起组队跟随意图（允许兜底 15s 错峰重查，跳过已确认队长与已确认无队墓碑），AOI 与移动广播静默跳过已摘会话的离线托管实体；到期前 5 秒（扫描周期 1 秒 + 存盘余量 4 秒）或到了可玩截止时刻就写回离场。
   - 月卡的事实源是角色实体内存里的到期时刻，不读 Redis 投影：投影是给别的服务看的，它丢了不能把有月卡的人当成没有。
5. **服务器驱动组队跟随（`TeamFollowC2S` / `NotifyTeamFollowState`）**：
   - 移植纯逻辑层 `TeamFollowTrail`（累计里程折线，队长原地折返时剪掉绕出去的那段）与 `TeamFollowFormation`（最多 4 随从、`(joinSeq, playerId)` 排序、间距、追赶速度、最大落后与广播节流）。首版的数值与回收规则和主仓不同，2026-12-25 已改成一致，现行数值与完整流程见 §8。
   - 接入 `SceneWorld` 逻辑帧（在 `integrate` 后运行）、`ClientRequestHandler` 注册 `TeamFollow`、`SceneWorld.applyMove` 丢弃被驱动队员的客户端移动上报、`SkillService.registerActionStateExitHook(STATE_TEAM_FOLLOW, ...)` 打断退跟、最后一名随从离开时立即回收空队形。

## 2. 设计分析

- **共享零依赖 Netty WebSocket 复用层（`game-net`）**：
  - `game-net` 仅依赖 `netty-handler`/`netty-codec`/`protobuf-java`（无 `netty-codec-http`）。实现紧凑的 `WebSocketMuxHandler`（`ByteToMessageDecoder`，首字节非 `'G'` 立即自移除，对原生 TCP 零运行时开销）+ `WebSocketBinaryCodec`（`ChannelDuplexHandler`，使用 JDK `MessageDigest("SHA-1")` + `Base64` 完成握手，零拷贝 `write(header)` + `write(payload)` 封装二进制帧）。
  - `game-gate` 的 `ClientPipeline.install` 与 `game-battle` 的 `BattleEdgeServer.initChannel` 共用同一份实现，通过 `WebSocketObserver` 回调分别上报 `gate_websocket_*` 与 `battle_websocket_*` Prometheus 指标。
- **`afk_pass_expires_at` 零冲突强一致持久化**：
  - 将 `afk_pass_expires_at` 与 `afk_pass_last_req_id` 作为可空 `Long` 落 `player` 表与 `player_final_save` 表（`COALESCE(#{afkPassExpiresAt}, afk_pass_expires_at)`），既与并行会话的 `player_state.proto` 持久台账完全解耦，又保证支持 GM 显式清零（传 `0L`）与全链路 `owner_epoch` 围栏原子性。
- **连接保留与离线托管的可开关装配**：
  - `SceneWorld` 默认关闭断线保留以兼容既有「断线立即移除」单测，`SceneNode` 生产装配固定打开，并在 1s 周期任务中驱动 `sweepConnectionLostHolds`：20s 续在场心跳与归位信息、60s 刷新月卡投影、15s 错峰重查跟随、到期退出。
- **服务器驱动跟随的 Java 化组织**：
  - `TeamFollowTrail` / `TeamFollowFormation` 保持纯数据与数学无状态耦合（便于单测）；`TeamFollowCoordinator` 挂载于 `SceneWorld`，负责队形生命周期、空队形立即回收、移动节流广播与 `NotifyTeamFollowState` 下发。流程见 §8。

## 3. 思想分析

- 保留 C++「按首字节单端口分流、帧编解码零分叉」「纯规则内核（`AfkPassRules`/`ConnectionLostHold`/`TeamFollowFormation`）与世界运行态解耦」的核心架构思想。
- 用 Java 21 + Netty 标准范式替代 C++ 线程局部连接指针表（`weak_ptr`）：Netty `ChannelPipeline` 天然以 Channel 实例为状态宿主、EventLoop 单线程独占且 Channel 关闭即随 GC 自动回收，根除悬垂指针与地址复用隐患。
- 贯彻 Ponytail 原则：不引入额外 HTTP/WS 第三方库、不增设无用配置开关、复用 `ClientRequestHandler` 既有统一冻结/战斗门禁与 `SkillService` 状态退出钩子。

## 4. 漏洞分析

1. **普通登录票据跨区重放**：原 `GateTokens.verify` 仅校验 `target_zone_id`，若外部签发 `zone_id=1, target_zone_id=0` 会被 zone 2 同号 gate 放行。本次强制补充 `zone_id != 0 && zone_id != selfZoneId -> WRONG_ZONE`。
2. **WebSocket 慢速发头与半关未认证连接占用槽位**：握手头硬上限 8192 字节，超限/非法/版本不符即写 400/426 后标记 `closing=true` 丢弃后续入站字节，并在写完或 100ms 后强关；整个握手过程共享现有 10s 未认证连接超时。
3. **WebSocket 违规帧与 Ping 伪造活跃**：非掩码客户端帧、RSV 非 0、控制帧分片或 >125B、文本帧、超大帧均发标准关闭码（1002/1003/1009）并短延迟断开；Ping 只回 Pong 不刷新 `lastInboundNanos`，防止后台空心保活。
4. **`BuyAfkPass` 重试重复扣费与价格热更错价**：强校验 `client_request_id != 0` 与内存+持久幂等记录；报价（币种+价格）与 `AfkPassRule` 不一致直接返 `32000` 不扣费；受全局冻结闸与战斗闸拦截。
5. **离线托管大规模场景广播风暴与空队形泄漏**：`SceneWorld` 所有面向玩家的下行封装统一跳过 `session == null`（断线保留/托管中）实体；最后一名随从离开时立即移除队长空队形，防止 0 随从队长持续 20Hz 更新轨迹。
6. **并发单测与零冲突**：`player.afk_pass_expires_at` 不触碰 `player_state.proto`，不修改并行会话未提交文件。

## 5. 步骤分析

1. **`game-common`**：新增 `ClockCheck`、`ClientWsUrls`；修复 `GateTokens` `zone_id` 校验；补齐单测。
2. **`game-net`**：新增 `WebSocketMuxHandler`、`WebSocketBinaryCodec`、`WebSocketObserver` 与全套 RFC 6455 单测（`WebSocketMuxTest`）。
3. **`game-api`**：在 `GateNodeInfo`、`BattleNodeInfo`、`ZoneRedirect` 追加 `ws_url` 字段并安装。
4. **`game-gate` / `game-battle` / `game-gateway` / `game-scene-manager` / `game-match`**：接入同端口 WebSocket 处理器、指标计数与 `ws_url` 全链路透传；补齐测试。
5. **`game-player-store`**：`player` 与 `player_final_save` 表新增 `afk_pass_expires_at`/`afk_pass_last_req_id` 列及 `PlayerRow`/`PlayerMapper`/`PlayerStore` 支持。
6. **`game-scene`**：实现 `AfkPassRules`/`AfkPassTables`/`AfkPassService`/`AfkPassFeature`（430–432）、`ConnectionLostHold` 断线保留与离线托管、`TeamFollowTrail`/`TeamFollowFormation`/`TeamFollowCoordinator` 服务器驱动组队跟随，接入 `SceneWorld`/`ClientRequestHandler`/`SceneNode` 并补齐单测。
7. **验证与对账**：运行所有受影响模块 Maven `install` 与 `game-robot` 门禁测试，更新 `PARITY.md`，精准暂存提交并推送 `origin/main`。

## 6. 执行步骤

- [x] 核对权威 C++ 源码（`ClockCheck`、`minigame-websocket-gate.md`、`afk_pass*`、`connection_lost_hold.h`、`team_follow_*`）与 Java 现状。
- [ ] 阶段 1：`game-common` + `game-net` + `game-api` 实现与单测通过。
- [ ] 阶段 2：`game-gate` + `game-battle` + `game-gateway` + `game-scene-manager` + `game-match` WebSocket 与 `ws_url` 接线与单测通过。
- [ ] 阶段 3：`game-player-store` + `game-scene` 挂机月卡、断线保留离线托管与服务器驱动组队跟随实现与单测通过。
- [ ] 阶段 4：全量回归验证、更新 `PARITY.md`、选择性暂存提交并推送。

## 7. 托管归位：角色掉出世界后放回去（2026-12-25）

对齐主仓 `docs/design/player-connection-lost-hold.md` §4.5。托管中的角色可能没有任何节点持有：托管他的节点崩溃、排空改派没成、落点没建出来。数据在库里，但开了月卡就该留在世界里。

**共享状态**（`game-discovery` `presence/HostedRoles`，键都在 `RedisKeys`）：

| 键 | 写者 | 内容 |
|---|---|---|
| `player:hosted_presence:{id}` | 此刻对他负责的 scene 节点，每 20 秒 | 在场心跳，60 秒过期 |
| `player:hosted_homing:{id}` | 托管着他的 scene 节点，随心跳重写 | 归位信息：区、归属代、归属修订、断开那次登录的会话号与代次、月卡到期、可玩截止；活到月卡到期 |
| `player:hosted_homing_due` | scene 写归位信息时加入；login 取走时推后 300 秒 | ZSET，每名角色下一次该查的时刻；多个 login 副本靠它分工 |

**谁来放回去**：`game-login` `hosted/HostedHomingReconciler`，每个副本每 5 秒取一批到点的角色。归位信息还在、心跳没了，就向 scene-manager 要所在区（已经并进别的区就取并入的区）的场景（存档里的那张图）、夺权、直连目标 scene 的 `SceneHostedPlacementService`（group `scene-hosted`，`PlayerEnter.hosted_placement = true`，没有 gate 会话）。

**与主仓的不同**：

- 主仓由会话服务给断线会话续租时顺带对账。Java 不保存断线会话，所以改成 login 定时查；一名角色的节拍同为 300 秒。`RenewSession` 只为在线连接发，2026-12-25 前挂在它上面的对账永远不会触发，已删。
- 主仓靠 `keep_held` 让仍持有角色的节点不动。Java 的归属有 30 秒数据库租约，持有者活着就夺不到，不需要这个探测。
- 主仓比会话代次；Java 比归属代：每次登录必然加一，所以库里的归属代不等于归位信息里的，就说明玩家之后又登录过，这条作废。跨节点搬迁托管角色时，源节点要把归位信息推到新的一代。

**不会放回去的**：又登录过、已过户、在寄售、注销冷静期内、月卡剩不到 60 秒、未成年人过了可玩截止时刻。所在区正在合服或没有场景时等下一轮。

落点请求没有回音时不释放归属（目标可能已经在用），等租约过期、下一轮再判。

### 7.1 scene 这一半：谁写、谁删、怎么搬

**记录的生命周期**（`SceneWorld` → `HostedPlacements`，生产实现 `transfer/RemoteHostedPlacements`）：

| 发生了什么 | 心跳与归位信息 |
|---|---|
| 托管开始（断线且有月卡，或作为托管落点进场） | 都写，归位信息带这一代归属 |
| 托管中每 20 秒 | 都重写 |
| 交出已提交、正在请别的节点收下他 | 归位信息改成新的一代，再发落点请求 |
| 玩家重连、月卡到期、到了可玩截止、被新的登录接管、要过户 | 都删：之后不该再替他归位 |
| 节点停服、失去归属租约、进程崩溃 | 留着：心跳 60 秒后过期，归位对账把他放回世界 |

**搬去别的节点**（跟随队长、节点排空、离队回主城）：离线托管角色没有 gate 连接可以改绑，其余与玩家自己换图走同一条链路。

```
scene-manager 选目标 → 冻结并在同一事务里存档、归属 E→E+1 → 本节点移除实体
  → 按节点目录直连目标 scene 的 SceneHostedPlacementService（带目标实例号）
       收下（目标已进逻辑线程）→ 结束
       没收下（目录里没有它、实例换了、队列满、在停服）→ 释放 E+1，请归位对账提前来看
       没回话 → 不释放（目标可能已经在用 E+1），请归位对账提前来看
目标节点收下之后载不出来 → 目标释放 E+1，也请归位对账提前来看
```

源节点和目标节点都不自己重试。「提前来看」是把 `player:hosted_homing_due` 里他的时刻改到 65 秒后（心跳 60 秒过期 + 5 秒），login 每 5 秒取一次，所以搬迁失败的角色约 65–70 秒后回到世界，而不是等满 300 秒。

**与主仓的不同**：主仓 §4.3 / §4.4 在目标端按 5 / 20 / 60 秒重试、源端按 5 / 20 秒补发，再由 300 秒一轮的对账兜底。Java 只留归位对账一条路：它本来就要核对归属代、过户、月卡、可玩截止，重试再做一遍只会多出两份状态。代价是失败后最快约 65 秒恢复，主仓最快 5 秒。

**节点排空的收敛条件**（`SceneWorld.nodeEvacuated`）包含「落点请求都有了结局」：没有结局之前关掉进程，就没人释放 E+1，只能等租约过期。

**跨节点跟随**：队员在本节点找不到队长时读队长的位置记录（断线保留与离线托管中的队长也有这条记录），同 zone 就请 scene-manager 选那个场景，满员、排空、预占位置都由它判。服务器发起的换图失败不给玩家提示，也不占他的手动换线冷却。没有月卡的 25 秒断线保留不跟着换场景。

**指标**：`game_scene_hosted_roles_total{event}`，取值 `started` 开始托管、`expired` 到期退出、`moved` 搬走、`move_refused` 目标没收下、`move_unknown` 没回话。

## 8. 服务器带着队员走：完整流程（2026-12-25 与主仓对齐）

规则出自主仓 `docs/design/team-follow-server-trail.md` 与 `docs/design/approach-pathfinding-nearest-walkable.md`。代码分三层：

| 类 | 管什么 |
|---|---|
| `TeamFollowTrail` | 队长走过的路：一条按里程寻址的折线 |
| `TeamFollowFormation` | 第几名此刻该站在路上哪一点。不碰导航、网络和时钟，用例与期望值照主仓那一套 |
| `TeamFollowCoordinator` | 接上、落位、写位置、发包、摘掉 |

谁该跟谁由 `TeamFollowService` 读队伍权威决定，队员不在队长的场景时先换过去；到了同一场景才轮到上面三层。

### 8.1 数值

| 规则 | 值 |
|---|---|
| 人数与间距 | 队长之外最多 4 人；第 k 名（从 1 起）落后队长 k × 3 米。五行、雁行另有横向展开 |
| 追赶速度 | 至多 10.8 米/秒（客户端基础移速 9 的 1.2 倍） |
| 落后太远 | 超过 24 米不再沿路追，也不再为他保留旧路；能动时直接放进槽位 |
| 移动广播 | 起步、停步、转向超过约 20°、速度变化超过 15% 当场发，其余每 5 帧（250 毫秒）一条 |
| 队长折返 | 回到头部 4 米以内、自己刚走过的路旁（0.6 米以内），直连比绕路至少近 0.05 米就剪掉绕出去的那段；不剪最前面那名队员还没走完的路 |

队员只进不退：队长往回走时他们站着等。

### 8.2 一帧里做什么

`SceneWorld.step()`：发上一帧收到的移动 → 外推 → **组队跟随** → 视野刷新 → 属性同步。跟随放在外推之后，读到的是队长这一帧的最终位置。

被带着走的人**不参加外推**，位置每帧只由队形写一次；速度照写，给旁人平滑用。他的客户端这段时间的移动上报整条丢弃。

每个队形依次：

1. 队长不在了、正在离开本节点、换了场景、换了队、自己成了别人的随从 → 解散。
2. 队长在战斗里 → 整队原地不动，战后接着走。
3. 逐个查队员：暂离、正在离开本节点、换了队、换了场景 → 摘掉。最后一人离开时队形一起回收。
4. 队长一帧挪了超过 4 米 → 他不是走过去的（被瞬移、被拉回）。轨迹从他的新位置重来，全体按下一节重新落位。
5. 否则把队长的新位置接到轨迹上，每个队员沿路走一步。战斗中的队员原地留着名次，打完再赶；已经落后太远的直接放进槽位。
6. 同一队形这一帧的移动合成一批发，每个接收者只收一条。

一步走位在矩形掩码地图上要再验一次；横向展开的点被挡就退回队长走过的中心点，仍被挡就摘掉他。网格地图不再验：轨迹本来可走，网格在转角有舍入误差会误报撞墙。

帧内平时禁止同场景瞬移，因为会改动正在遍历的视野集合；组队跟随这一段没有人在遍历，单独放开。

### 8.3 加入时站哪

按顺序取第一个成立的：

| 落位 | 条件 | 做法 |
|---|---|---|
| `snap` | 离队长走过的路不超过 0.75 米 | 原地接上，不挪人 |
| `walk` | 与队长相距不超过 24 米且互相看得见；寻路到队尾的路不超过 48 米，终点离队尾不超过 0.5 米 | 把这段路接在轨迹尾部，自己走过去 |
| `teleport` | 以上都不成 | 直接放进槽位 |

队长被瞬移后重新落位时，`walk` 只要求两人相距不超过 24 米。没有声明跟随的旧客户端不接进队形，离队长超过 24 米或互相看不见时照旧瞬移到队长脚下。

### 8.4 摘掉时交还控制权

顺序固定：停步（旁人手里最后一条还在走时补一条停） → 清「组队跟随」动作状态 → **位移校验的锚点改到此刻的位置，带走期间挂着的瞬移落位等待作废** → 推 `NotifyTeamFollowState{driven=false, reason}`。

锚点这一步不能省：带走期间他的上报都被丢弃，锚点还停在接上之前的地方，不改的话他自己走第一步就会被拉回老位置。

### 8.5 队长正在离开本节点

队长进入冻结（换节点、跨区、改派）时队形以 `LEADER_GONE` 解散，随从记下在等谁，最多 90 秒；队长还在选目标时不解散，多半没成或者就在本节点。每帧看一次：

- 队长不在本节点了 → 重新检查跟随，读到他的新位置就跟过去；
- 队长没走成、原地解冻 → 重新检查跟随，原地接上；
- 等满 90 秒还冻结着 → 不等了，计 `await_leader_expired`。

跨节点的位置记录由新节点在队长载入后才写，刚交出去的那一两秒读到的仍是「他在本节点」。记录指着本节点、人却不在，就按没读成处理，按 1、2、4… 秒重读，不当成「队长不在线」放弃。

### 8.6 指标与日志

| 指标 | 标签 |
|---|---|
| `game_scene_team_follow_total{result}` | 每次检查跟随的结论 |
| `game_scene_team_follow_attached_total{placement}` | `snap` / `walk` / `teleport` |
| `game_scene_team_follow_events_total{event,reason}` | `intent`（客户端声明、暂离、离线托管）、`detached` 与 `dissolved`（原因同下发给客户端的那个）、`placed`、`restarted`、`skipped`（队形满）、`recheck`（托管心跳、队长有了结论）、`await_leader_expired` |

日志行 `[TeamFollow] metric=team_follow_*` 与主仓同名，另带玩家号，用来追单个人。`placed` 或 `teleport` 占比突然升高，多半是寻路或轨迹出了问题。

### 8.7 与主仓的不同

- 寻路：主仓先走 Detour，矩形掩码地图上路线擦到障碍格时再做栅格搜索。Java 的掩码地图直接用栅格 A\*（`CurrentMapNavigation.findPath`），副本与镜像用网格路径查询（`MeshSceneNavigation.findPath`）。两边都要求走得到队尾，走不到就直接放进槽位。
- 等队长有结论：两版都是每帧看一次。Java 首版由各个出口发通知，已改成同一种做法：出口多，漏掉一个，队员就一直等不到。
