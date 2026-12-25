# Java 版架构

> 本仓库是 mmorpg（C++ 节点 + Go 微服务）的 Java 版，两版并行演进（mmorpg `AGENTS.md` §12）。
> 选型见 [tech-stack.md](tech-stack.md)，对账见根目录 `PARITY.md`。

## 1. 边界：什么必须兼容，什么按 Java 方式重做

**必须与 mmorpg 逐字节兼容的只有客户端契约**，这样同一个 UE 客户端和 Go robot 能连两个版本：

- 客户端 ↔ gate 的 TCP 帧格式与握手（§3）；
- `proto/` 里客户端可见的消息、`message_id.txt` 的消息号、tip 码；
- 配置表数据（导表器产物）；
- 客户端访问的 HTTP 接口（区服列表、分配 gate）的 JSON 形状。

这些都来自 mmorpg，由 `tools/ContractSync.java` 同步进来（记录源 commit 于 `contract/SOURCE.properties`），**不许手改**。

**Java 版的目录、模块、工具全部按 Java 标准做法自行组织，不对应 mmorpg 的目录结构**（用户 2026-09-29 定；mmorpg 之后也会整理目录）。
唯一例外是同步来的契约 proto 源文件：按源仓库相对路径原样存放（import 路径写在源文件里），视作第三方快照。
Java 代码不得依赖这套目录，具体做法：

- 生成类的 Java 包名只由 proto `package` 声明决定：无 package → `com.game.proto`；有 package → `com.game.proto.<package>`
  （去掉 Go 风格的 `pb` 后缀，`loginpb` → `com.game.proto.login`）。
- gate 的路由按服务语义决定：标了 `OptionIsPlayerService` 的客户端服务由 scene 处理；其余客户端服务查 gate 的显式路由表
  （服务名 → 后端，`MessageRoutes.SERVICE_BACKENDS`；首批只有 `ClientPlayerLogin` → login，现在是七个后端域：login / friend / chat / team / guild / trade / match，
  批次 6.4 接入 `MatchService` → match 之后契约里已没有未接入的客户端服务）；表里没有的回「暂不支持」，战斗服务 `BattleClientPlayer` 只走直连、在大厅连接上当场拒绝（§4.22）。

**服务端内部全部按 Java 惯用方式重做**：服务间 RPC 用 Dubbo，注册发现用 Nacos，存储用 MyBatis + Redisson，
节点间长连接用 Netty 自带的 protobuf 编解码。Java 版有自己的库表与 Redis 键空间，**不与 C++/Go 版混部、不共享存储**。

## 2. 进程与模块

| 模块 | 类型 | 职责 |
|---|---|---|
| `game-mall` | 进程（2026-10-15 首批） | 按 mall 固定版本独立适配的官方商城：商品、库存、订单、付款与退款意图，以及人民币寄售的订单与资金意图（2026-12-25 与 C++/Go 版逐项对齐）；本版 namespace 库及独立源码，不跨仓依赖 C++/Go 版 mall-game jar。只收带签名的服务请求，发货由 game-trade 做，收款由 game-payment 做。运行证据见 PARITY |
| `game-proto-codegen` | 库（编译期） | javac 注解处理器（对齐 C++ `protogen` 思想）：读 `contract.desc`、`message_id.txt`、`event_id.txt`，编译期生成 `ContractMessageIds`、`ContractEventIds`、`ContractNodeType`、`ContractRouteTable`、`ContractRpcMethod`、每服务 `<Service>Rpc` / `<Service>Handler` / `<Service>ContractDispatcher`；不进运行时，见 [proto-codegen.md](proto-codegen.md) |
| `game-proto` | 库（同步产物 + 生成物） | 客户端契约 proto；`MessageIdRegistry`（运行时描述符注册表）与 `game-proto-codegen` 编译期生成的静态路由表、消息/事件号常量、每服务处理器接口与零反射派发器 |
| `game-table` | 库 | 配置表：同步来的权威 schema（`cfg_*` option）与表数据；`com.game.table.ConfigTables` 与各表 `<Sheet>Rows` 编译期生成；手写运行时 `com.game.table.load`（manifest 校验、解析）。见 [config-tables.md](config-tables.md) |
| `game-table-codegen` | 库（编译期） | javac 注解处理器：读 protoc 描述符集，按 schema 生成类型安全的表访问代码；不进运行时 |
| `game-common` | 库 | 雪花 ID、节点号租约、gate 令牌签名与签发（`com.game.common.token.GateTokenIssuer`：普通令牌 + 批次 5.4 的跨 zone 重定向票据 `issueRedirect`，从 game-gateway 下沉，gateway 与 scene-manager 共用）、battle 直连票据签名（`BattleTickets`）、秘密清单与生产配置自检（`com.game.common.startup.{ServiceSecret,ProductionGate}`）、时间源、无符号数换算（`Unsigned`）等无框架公共件 |
| `game-net` | 库 | Netty：客户端帧编解码（兼容 C++ `ProtobufCodec`，逐帧分发，§3）、节点链路编解码；按消息号限频（`com.game.net.limit`，读 MessageLimiter 表，gate 与 battle 直连面共用） |
| `game-battle-engine` | 库（纯 Java） | 回合制战斗确定性引擎：开局、行动校验、出手序、普攻 / 防御 / 逃跑、技能、buff、道具、掉落、结算与快照，种子化 mt19937_64；战斗配表指纹。2026-11-06 补职业重数、职业执行、属性增减益和挂机选技，scene 已接真实持久重数、修习与快照，见 [场景技能链](../porting/class-skill-scene-20261106.md)。通用/职业/药品治疗与回蓝共用精确缺口计算。不依赖 Spring / Netty / Redis / 日志，每局由房间串行驱动。原规格 `docs/porting/battle-engine-spec.md` |
| `game-navigation` | 库（纯 Java） | 固定 UE MSET 读取与不可变几何、最近可行走点、地表 raycast、flags 过滤、A* 与走廊内路径拉直；服务器坐标边界提供落位、墙前回缩与路径换轴，每次调用独立有界工作区。2026-12-25 起 scene 的副本与镜像场景用它做落位、移动裁决和组队跟随的寻路；没有 off-mesh 跳跃。边界见 [服务器坐标](../porting/navigation-server-coordinates-20261106.md) 与 [路径](../porting/navigation-path-20261106.md) |
| `game-pbmysql` | 库（纯 JDBC） | proto → MySQL 表映射（用户自有 proto2mysql 的 Java 实现）：建表 DDL、只扩不缩的结构同步、按消息 CRUD（§7） |
| `game-api` | 库 | Dubbo 服务接口、调用方鉴权过滤器（§4.1）与内部 protobuf 消息（包 `game.api`，只在 Java 版内部使用）；按节点直连的通用 Dubbo 客户端 `com.game.api.rpc.NodeRpcClients<S>`（批次 6.3 的 battle → scene 先用到，§4.23）；批次 6.4 的匹配端口 `MatchTeamService` / `MatchInternalService`（消息在 `game/api/match_control.proto`）、跨进程时限常量 `com.game.api.match.MatchBudgets` 与预算附件 `MatchRpcAttachments`（§4.24） |
| `game-discovery` | 库 | Redis（Redisson）上的节点号租约、游戏节点在线目录、玩家在线目录与服务端推送（含同一会话按序的批量推送 `MessageBatch`，§4.3）；回合制战斗的 Redis 键、全部 Lua 与跨进程常量（`com.game.discovery.battle`：`BattleRedis`、`BattleLockReader`，scene 与 battle 共用，§4.23）；匹配的键名（`RedisKeys` 的 `match*` 一组，全部带 hash tag `{match}`；批次 6.5 加观战的两个键 `matchWatching` / `matchWatchable`）与节点类型 `NodeTypes.MATCH`（§4.24；匹配的 Lua 在 game-match 自己的包里）；批次 6.5 的 `com.game.discovery.battle.BattleRoutings`（在线目录 → 观众路由的 gate 部分，game-match 的 163 与 game-battle 的 dev 接口共用，§4.24.1）；批次 5.4 的 gate 目录读与选 gate `com.game.discovery.gate.{GateSource, RedisGateSource, GatePicker}`（从 game-gateway 下沉，gateway 与 scene-manager 共用；同一客户端地址只留最新启动的一条，§6）、合服映射的本进程缓存 `com.game.discovery.zone.MergedZoneCache`（§7「不停服合服的读侧」）、待落点写口 `PlayerLocationDirectory.awaitPlacementAsync`（§7） |
| `game-player-store` | 库 | 账号 / 玩家持久化（MyBatis）与玩家归属围栏（含跨节点换图的原子交出与探测，§7 第 6 步） |
| `game-gateway-store` | 库 | 区服目录 / 白名单 / 登录公告的库表与读写（MyBatis）：game-gateway 建表并读，game-data 运维接口写 |
| `game-audit` | 库 | 资产审计管线的共享件：Java 自有的流水消息格式（包 `game.audit`）、Kafka topic 规格（带代次后缀）与启动期核对（§4.5）；批次 6.4 起对局结果 topic 的规格件 `BattleResultTopics` 也放在这里（game-battle 生产、game-match 消费，§4.24） |
| `game-gateway` | 进程（Spring Boot Web + Dubbo 调用方） | 区服列表（区服目录 + 健康探测）、分配 gate 并签发 gate 令牌（区服准入）、HTTP 登录与刷新令牌（经 Dubbo 调 game-login）、登录公告；2026-11-06 接入 `POST /api/hotfix-check`，以不可变平台发布线提供建议/强制更新判断，配置键 `game.gateway.hotfix.platforms`，源码待编译测试，见 [热更检查移植](../porting/gateway-hotfix-20261106.md) |
| `game-login` | 进程（Spring Boot + Dubbo） | 登录（含 access / refresh 令牌、设备数上限）、建角（归属区取会话 zone）、进游戏（批次 5.4 起含持票者校验、按票据与位置记录定去向、登录期重定向 GO-5，§8.2）、离开 / 断线 |
| `game-friend` | 进程（Spring Boot + Dubbo） | 好友：申请 / 同意 / 拒绝 / 删除 / 列表 / 黑名单与好友事件推送（Dubbo group `friend`，端口 20883；四张表经 game-pbmysql，§4.13） |
| `game-inbox` | 进程（Spring Boot + Dubbo） | 玩家持久收件箱：按「玩家 + 业务域」有序、同一请求号只收一次的待办，scene 按落库进度来拉、执行完确认。现有三个域：GM 处置（封锁 / 解封货币与物品获取）、战斗结算、好友赠礼（到账 / 退款 / 撤回）；另管赠礼台账与退款发件、角色删除后的收尾、按玩家对账（Dubbo group `inbox`，端口 20918，管理端口 18118 上有带令牌的 `/admin/inbox/**`；设计见 [reliable-player-inbox-20261014.md](reliable-player-inbox-20261014.md)） |
| `game-chat` | 进程（Spring Boot + Dubbo） | 世界频道与私聊的SQL权威发言、永久成功收据、原会话授权与强读历史（Dubbo group `chat`，端口 20884；§4.14；本批源码待编译/真库验证） |
| `game-team` | 进程（Spring Boot + Dubbo） | 组队：建队 / 申请 / 邀请 / 离队 / 踢人 / 转让 / 解散、队伍快照与邀请推送（Dubbo group `team`，端口 20885；权威数据在全局库 TiDB，§4.16）；批次 6.4 起整队开战（211）持开战锁与编排，预检 / 建票 / 开局经 Dubbo 调 game-match 的 `MatchTeamService`（§4.24） |
| `game-guild` | 进程（Spring Boot + Dubbo） | 帮会核心：建 / 查 / 退 / 解散 / 公告 / 任免 / 踢人 / 转让 / 申请审批 / 推送 220 / 排行，帮会经济（§4.18），帮战、历练、灯会与团圆（[guild-settlement-and-recovery.md](guild-settlement-and-recovery.md)）。Dubbo group `guild`，端口 20886；表经 game-pbmysql，快照缓存与排行在 Redis（§4.17）。调用 game-match（开战、取消）、game-team（帮战名单里谁和谁一队）、game-friend（挂追杀令前核好友）、game-scene（资产指令、守旗阵快照）；后三家连不上时只挡住用到它的那一项 |
| `game-trade` | 进程（Spring Boot + Dubbo） | 交易：聚宝斋浏览与收藏、官方商城发货、当面交易、寄售、集市、竞拍、悬赏求书、人民币寄售、卖家信用（Dubbo group `trade`，端口 20887，管理端口 18111；9 张表经 game-pbmysql，§4.20）。涉及资产的部分各有开关，缺省全关 |
| `game-content-guard` | 进程（Spring Boot + Dubbo） | 内容安全微服务（对应 Go `content_guard`，Dubbo group `content-guard`，Triple 端口 20919，管理端口 18119）：无状态、本地 NFKD + 繁简映射（`t2s.txt`）+ 压平原始数组字典树（词库放 Redis，`LexiconAdmin` 发布后各副本几秒内热更新）+ 变体联系方式/外部引流识别 + 微信 `msgSecCheck` v2 / 抖音 `antidirt` 外部审核适配器（`CheckText` / `CheckPlatformText`），见 [content-guard.md](content-guard.md) |
| `game-match` | 进程（Spring Boot + Dubbo） | 匹配（批次 6.4）：排队 157 / 148 / 153、凑单、开局管线（备战 → 建房 → 置 ready，失败补偿）、战斗票据补签 179、评分与对局结果回流、切磋 152 / 151、帮会活动开战与整队开战的 match 侧（Dubbo group `match`，端口 20888，管理端口 18113（含 dev / test 管理口）；排队与票据、切磋、落点记录在 Redis（全部 `game:{match}:*`），评分两张表经 game-pbmysql，消费 Kafka 的对局结果 topic；是 game-scene `SceneBattleService` 与 game-battle `BattleNodeService` 的 Dubbo 调用方，§4.24）。批次 6.5 起补上观战的 match 侧：163 WatchBattle / 164 可观战列表、观战标记与可观战索引（同在 `game:{match}:*`）、开局前清退观众与开局后公开，按落点记录的地址直拨 game-battle 的 `addObserver` / `removeObserver`（§4.24.1）。全服赛季战队赛《群仙问道赛》与观战喝彩、观战发言也在这个进程，见 [season-team-tournament.md](season-team-tournament.md) |
| `game-scene-manager` | 进程（Spring Boot + Dubbo） | 场景分配（玩家该进哪个场景节点的哪个**主世界频道**，软预占；断线重连可回原实例）+ 每个 zone 的主世界频道计划（领导者维护，§4.19）+ 在线换图选跨节点目标（`selectSwitchTarget`，只选不铸 epoch，§8.1）+ 镜像 / 副本实例取号（`createInstance`，只发全服 scene_id、放置恒为发起节点，无状态，§4.21）+ 跨 zone 选 gate、签重定向票据（批次 5.4，`travel.TravelRouter`：`selectTravelTarget` 给 226、`redirectToZone` 给登录期重定向 GO-5；只选不铸 epoch、不写位置，必填 `GAME_GATE_TOKEN_SECRET`，§8.2） |
| `game-gate` | 进程（Spring Boot + Netty） | 客户端接入、会话、按消息号路由、下行推送（含按序批量推送，§4.3）；跨节点换图时按 scene 的改绑指令把会话改绑到目标节点（§4.2）；跨 zone 时按 scene 的重定向帧或 login 的 `RedirectToGate` 指令推 124、会话转 REDIRECTED 后限时收口（批次 5.4，§8.2）。不承载任何战斗上行（战斗走 battle 直连，§4.22） |
| `game-scene` | 进程（Spring Boot + Netty） | 场景与玩家逻辑（单线程拥有场景状态）；跨节点换图的源端（选目标、冻结、交出归属）与目标端（交出进场，§8.1）；跨 zone 传送 226 的源端（在队检查、选目标、交出并释放、待落点、重定向帧，批次 5.4，§8.2）；镜像 / 副本实例（节点自有：63 建镜像、空闲回收与级联、dev / test 管理口建 / 毁副本，§4.21）；回合制战斗的 scene 侧（批次 6.3：备战冻结与在途闸、结算应用与账本、进场恢复，Dubbo 提供方 `SceneBattleService`，§4.23） |
| `game-battle` | 进程（Spring Boot + Netty + Dubbo 提供方） | battle 节点（批次 6.2）：回合制战斗房间的生命周期（驱动 `game-battle-engine`）、客户端直连面（端口 12000）、票据签发与补签、推送出口（直连 / 经 gate 回落）、准入与停机、观战的房间侧；控制面 `BattleNodeService`（Dubbo group `battle-node`，端口 21200，按节点直连），管理端口 18112（含 dev / test 建房接口）；不用 MySQL（§4.22）。批次 6.3 起是 scene `SceneBattleService` 的 Dubbo 调用方：确认的传输、结算发件箱、活动结果通道（§4.23）。批次 6.4 起控制面的调用方是 game-match，对局结果经 Kafka 发布（`KafkaBattleResultSink`，topic `game-battle-result-g<代次>`，§4.22、§4.24） |
| `game-data` | 进程（Spring Boot Web + Dubbo 调用方） | 审计与运维数据服务：消费审计 topic、幂等落 MySQL；带令牌的运维接口：流水查询、GM 快照 / 差异、物品追溯、批量回收 dry-run（§4.5，批次 7.2a），运维作业框架、GM 回档与整区维护前快照（§4.5.1，批次 7.2b），全服产出封禁（§4.6），区服目录 / 白名单 / 登录公告（§7）。运维作业表经 game-pbmysql。玩家数据：平时只读（自有只读 Mapper）；回档时以运维身份夺取归属、带 `owner_epoch` 围栏写（复用 game-player-store 的 `PlayerStore` / `PlayerMapper`，§7 第 7 步）。回档的帮会资产检查是 `GuildInternalService` 的 Dubbo 调用方（编程式引用、只直连，写开关关闭时不起 Dubbo） |
| `game-gm-admin` | 进程（Spring Boot Web + Dubbo 调用方） | 运营后台：人用的唯一管理入口，只有 JSON 接口（端口 18128，管理端口 18129）。起草、另一人批准、执行都记进自己的两张流水表；下游是 mail、match、mall、trade、inbox、login、rank 与 game-data 的管理接口，开发、测试服还有玩家所在的 game-scene（[gm-admin.md](gm-admin.md)） |
| `game-ops` | 命令行（不是服务） | 发布流水线的各步，以及 K8s 上的注入秘密、部署前检查、开区关区、逐台替换、回滚、审计兜底日志回灌。只编排 `helm` / `kubectl` 与 game-data 的运维接口，不出镜像、不进 compose 与 chart；用法见 [docs/ops/release-and-deploy.md](../ops/release-and-deploy.md)，设计见 [ops-release-spec.md](../porting/ops-release-spec.md) §5.8–§5.11 |

依赖方向单向：进程模块 → `game-api` / `game-net` / `game-player-store` / `game-gateway-store` / `game-discovery` / `game-battle-engine` → `game-common` / `game-proto` / `game-table`。

本机切片（`tools/local/start-slice.sh`，local profile）缺省把脚本 `SERVICES` 里的 20 个进程模块各起一个实例。两个开关只多起实例、不多出模块：`GAME_SCENE_NODES=2` / `3` 在区 1 再起场景节点 `game-scene-2`、`game-scene-3`（§8.1）；
`GAME_ZONES=2`（批次 6.5）再起区 2 的一个场景节点 `game-scene-z2` 与一个 gate `game-gate-z2`，其余进程两个区共用——它们要么不分 zone（game-match、game-battle、社交与经济后端、game-data），要么按请求、会话或位置记录里的 zone 行事（game-gateway 按请求的区选 gate，game-login 按会话的区选 scene，game-scene-manager 对每个区各自维护频道计划，批次 5.4 起也给两个区之间的传送 / 重定向选 gate、签票）。端口与区 2 的区服状态见 §6。
批次 5.4 的跨 zone 传送与重定向要在这个形态上验证（§8.2），**写本段时还没有跑过**。

## 3. 客户端协议（兼容面）

与 C++ `cpp/libs/engine/core/network/codec/codec.{h,cpp}` 逐字节一致：

```
[int32 len][int32 nameLen][typeName(nameLen 字节, 末字节为终止符)][protobuf body][int32 adler32]
```

- 整数全部大端；`len = 4 + nameLen + bodyLen + 4`，合法范围 `[10, 65536]`；`nameLen` 合法范围 `[2, len-8]`。
- adler32 初值 1，覆盖 `nameLen` 字段 + typeName + body。
- 解码只剥掉 typeName 的**最后 1 字节**（Go robot 写的是空格，C++ 写的是 `\0`），剩下的按 protobuf **全名**查类型。
- 下发时 typeName 写全名 + `\0`。
- 任何非法帧：丢弃缓冲并关闭连接，不回包。
- **逐帧分发**（同 C++ `codec.cpp:164-191`，批次 6.2 起）：每次至多解一帧，交给处理器处理完（应答已写出）才解下一帧；
  会话已决定关闭时，剩余字节直接丢弃、不解析、不计非法帧（`ClientFrameDecoder` 的 `keepDecoding` 钩子）。所以同一次读里先到的
  合法帧照常处理、回包，后面的坏帧才导致断开。
- 大厅上行接受 `ClientTokenVerifyRequest`（首包握手）、`ClientHeartbeatRequest` 与 `ClientRequest`；下行是验签应答、心跳应答与 `MessageContent`。
  battle 直连面用同一套帧格式，上行只接受 `BattleTokenVerifyRequest` 与 `ClientRequest`，下行是 `BattleTokenVerifyResponse` 与 `MessageContent`（§4.22）。
- 握手签名：`HMAC-SHA256(gate_token_secret, GateTokenPayload 字节)` 的 **64 字节小写 hex ASCII**（不是 proto 注释里的 32 字节原值）。
- 大厅连接握手默认限时 10 秒，收到零碎字节不续期。验签成功通告 `heartbeat_interval_ms=10000`、`heartbeat_timeout_ms=30000`，
  从验签回包起按完整入站帧判活；连续 30 秒没有完整帧就关连接，交给原断线流程处理。每条连接只有一个空闲检查定时器，
  收包只更新时间，到检查点才在 Netty EventLoop 重新排期；检查迟到超过 2 秒时，握手与空闲判定都先宽限 1 秒，让积压输入先处理。
  心跳验签前强关；每 10 秒窗口最多回显 3 个 seq，超额静默并计非法包。`game.gate.client.heartbeat{result}` 是固定低基数指标。
  Java robot 在收到非零通告后立即首发，随后由连接的 EventLoop 按固定延迟发送，断开或移除 handler 时取消；回包不进入业务收件箱。
  未通告的 gate 不发心跳。robot 不做客户端侧的 gate 读超时判死，断线保留期间重连的端到端表现仍由集成冒烟验证。

实现：`game-net` 的 `ClientFrameDecoder` / `ClientFrameEncoder`，单测固化 golden bytes。

## 4. 服务间通信

### 4.1 Dubbo（请求 / 应答）

- 协议 Triple；接口在 `game-api`，**参数与返回值都是 protobuf 消息**，Triple 直接走 protobuf 序列化，不需要 Hessian。
- 客户端消息的转发统一用一个接口：`ClientMessageService.handle(ClientCall) -> ClientReply`。
  `ClientCall` 带消息号、请求体、会话上下文（gate 节点、session、已认证账号、已绑定玩家）；
  `ClientReply` 带应答体、传输层 tip 码，以及给 gate 的会话指令（绑定账号、进入场景、关闭会话、离开游戏；批次 5.4 加重定向 `RedirectToGate`；2026-12-24 加等归属 `EnterGameWaiting`）。
  后端内部按消息号派发到具体处理方法。
- **票据字段与重定向指令**（批次 5.4，§8.2）：`SessionContext` 加 `ticket_player_id = 8` / `ticket_target_zone_id = 9`——gate 在 `ClientTokenVerify` 通过后从令牌 payload 抄进会话（已验证的会话再次验票不覆盖），
  经 `ClientDispatcher.context` 带进**每一个**转 login 与转后端域的调用、断线通知与放弃归属（`sessionlessContext` 不带，只用于打日志）；gate 只存不判，持票者校验在 login（2011）。普通 gate 令牌的持票者为 0。
  `SessionDirective` 加 `redirect_to_gate = 5`（`RedirectToGate{ZoneRedirect redirect}`）：login 的登录期重定向 GO-5 用它，gate **先回 EnterGame 应答、再执行指令**（推 124、会话转 REDIRECTED），所以 26 恒先于 124；
  会话已断 / 正在断时迟到的指令什么都不发、计 `redirects{login, stale}`。
- **gate 调 login 的超时与 login 的预算**：gate 的 Dubbo 消费端超时 5 s（`dubbo.consumer.timeout`），到点回带请求 id 的信封 1003（2026-10-15 起，原为推 23 {1003}；mmorpg client-request-ordering.md §4.7）；**超时之后迟到的应答被 Dubbo 消费端直接丢弃，到不了 gate**（gate 的迟到处理只管「会话已断 / 正在断」时回来的应答）。
  所以 login 的 EnterGame 按 `game.login.enter-game-budget`（缺省 4 s，必须为正，批次 5.4）收紧整条链：等 scene-manager（签票、分配）的本地兜底取 `scene-assign-timeout` 与剩余预算中较小的，
  夺权截止取 `owner-claim-wait` 与预算截止中较早的，用完就不再调用（回 3023）、不再夺权（知道归属在谁手里就先受理、由 gate 接着等，不知道就回 2005），免得在 gate 放弃之后才夺到一个无人持有的归属（§7 第 4 步）。预算从 login 处理器开始算，不含派发层的排队时间。
- **等归属的进游戏**（2026-12-24；`SessionDirective.enter_game_waiting = 6`，C++/Go 版的同一件事见 mmorpg `location-release-binding.md` §19.9）：一次请求里等不到上一个写者释放时，
  login 回受理（`EnterGameResponse{player_id}`，不设 `error_message`）并附这条指令，应答照常发给客户端；gate 隔 1–2 s（login 每次随机给）把同一个 EnterGame 原样重发给 login，
  带 `SessionContext.waited_owner_epoch = 14`，直到等来进场 / 重定向，或被拒、调用失败、超过 35 s——后三种推 23 {3023}，与进场异步失败同形。重发的应答体不发给客户端。
  等待只占会话上的一个定时器，不占 login 的线程与在途闸门；其间会话没有绑定玩家，断线或客户端再发任何登录域请求即作废。
  **scene-manager 正在重启**时走同一条路（2026-12-25；mmorpg `infra-reconnect-overview.md` R26，那边用 `grpc.WaitForReady`）：分配或登录期重定向签票时一个连得上的提供者都没有，
  请求没发出去，login 先受理、由 gate 重发，玩家不用再点一次。发出去之后才失败的（超时、对端报错），以及方法被运维关停，照旧当场回 3023。
  只等第一次撞上的那个持有者：归属换过手（更新的一次进场先进去了）就不再等、也不去抢。35 s 盖住 30 s 租约，加上之后的进场仍短于客户端等 79 的 60 s（Go 版是 25 s，它的再入屏障是 20 s）。
  旧 gate 不认识 6 号分支，滚动升级先 gate、后 login。
- 失败分层（客户端契约）：**业务错误写进应答体自己的 `error_message`**（放在 `ClientReply.body` 里）；
  `ClientReply.tip_id` 只表示传输层失败（消息号不认识、请求体解析失败），gate 放进 `MessageContent.error_message`；
  调用本身失败（超时 / 后端不可用）：login 与 friend / chat / team / guild / trade / match 等后端域一样回带请求 id 的信封 1003（login 自 2026-10-15 起，原为推 23 `{1003}`）（同基线路由服 forwardlogic，客户端当场按信封错误处理，不必等自己的请求超时）。
- 是否回包由 gate 按契约里该方法的应答类型决定，不看 body 是否为空：非 `Empty` 应答一律回包（哪怕 0 字节），
  `Empty` 应答只在 `tip_id≠0` 时回包；会话指令无论回不回包都执行。
- 服务对服务的调用用各自的类型化接口（如 `SceneDirectoryService`——批次 5.4 加 `selectTravelTarget`（源 scene 给 226 调）与 `redirectToZone`（login 给 GO-5 调），都是异步、业务拒绝走 `tip_id`、基础设施失败以异常完成；`AccountLoginService`：game-gateway 的 HTTP 登录 / 刷新令牌调 game-login，
  参数与返回值直接用客户端契约里的 loginpb 消息，调用方不重试——刷新是一次性轮换，只在 login 的重放宽限窗口内（缺省 30s，可配成 0）
  对同一旧 refresh 回同一对，重试留给客户端）。
- `ClientMessageService.abandonEnter(AbandonedEnter)`：gate 确定一条 `PlayerEnter`（`EnterScene` 指令的登录进场，或跨节点换图的交出进场）
  从未写上链路（会话已在关闭、链路层已关、建链失败——会话已关闭 / 已从会话表释放也照样通知），或收到对不上会话绑定（或内容非法）的
  `PlayerTransfer`（§4.2）时通知 login，login 带 epoch 围栏释放这次的归属（见 §7），玩家不必等租约过期。
- **调用方鉴权（必需）**：Dubbo 把 `127.*` 视为无效绑定地址，`dubbo.protocol.host=127.0.0.1` 实际监听 `0.0.0.0`
  （`DUBBO_IP_TO_BIND` 也不接受回环地址），login（20881）/ scene-manager（20882）的端口**无法只绑本机**，
  而 `ClientMessageService` 完全信任调用方填的 `SessionContext`。所以 Java 版进程间的每次 Dubbo 调用都要带鉴权附件：
  共享密钥 `GAME_DUBBO_SECRET`（game-login / game-scene-manager / game-friend / game-chat / game-team / game-guild / game-trade / game-match / game-scene / game-gate / game-gateway / game-battle 必填，缺失即拒绝启动），
  调用方附 `game-auth-ts`（Unix 秒）与 `game-auth-mac = HMAC-SHA256(secret, "接口全名|方法名|ts")` 的 64 字节小写 hex，
  提供方常数时间比较 MAC、再验 ts 与本地时钟相差 ≤ 60s，不过即抛 `RpcException(AUTHORIZATION)`，不进入业务代码，
  对外原因只有一句「调用方鉴权失败」。算法唯一出处 `game-common` 的 `DubboCallAuth`，过滤器在 `game-api` 的
  `com.game.api.auth`（Dubbo SPI 自动激活，只管 `com.game.*` 接口；Dubbo 内置的元数据 / 健康检查服务不改业务状态，放行）。
  残余风险：MAC 不覆盖请求体，能截获内网流量的人可在 60s 窗口内把附件嫁接到别的请求上重放——传输安全仍靠内网隔离；
  生产用 `DUBBO_IP_TO_BIND` 绑内网网卡并配防火墙。
  不用 Dubbo 自带的 `TokenFilter`：它用 `String.equals` 比较；随机 token 要靠注册中心下发（注册中心可读即泄露）；
  直连时 token 要拼进 URL，会进配置与日志。

### 4.2 gate ↔ scene 节点链路（长连接、双向）

- gate 主动连每个 scene 节点，一条 TCP 长连接双向复用：gate 发玩家进出与客户端消息，scene 推下行消息。
- 编解码用 Netty 自带的 `ProtobufVarint32FrameDecoder` / `ProtobufVarint32LengthFieldPrepender`，
  帧内是 `game.api.NodeLinkFrame`（oneof 信封）。下行携带的是已序列化的 `MessageContent` 字节，gate 原样用客户端帧下发。
- 链路上第一帧是握手 `LinkHello`（带节点身份、zone 与 gate 节点号租约的防护代次 `lease_epoch`），不匹配即断开。
- **握手鉴权**：gate 与 scene 共享密钥（环境变量 `GAME_NODE_LINK_SECRET`，两个进程都必填，缺失即拒绝启动）。
  `LinkHello` 带 `auth_timestamp`（Unix 秒，每次建链现取）与
  `auth_mac = HMAC-SHA256(secret, "gate_node_id|gate_instance_id|zone_id|lease_epoch|auth_timestamp")` 的 64 字节小写 hex ASCII
  （实现唯一出处 `game-common` 的 `NodeLinkAuth`）。scene 先验 MAC（常数时间比较）、再验时间戳与本地时钟相差 ≤ 60s，
  任一不过回 `LinkHelloAck{accepted=false}` 并断开，对外原因只有一句「链路鉴权失败」。
  残余风险：链路不加密，60s 窗口内截获的握手可重放——这一层只挡不知道密钥的连接方，传输安全仍靠内网隔离
  （scene 链路端口默认只绑本机）。
- **同一 gate 节点号只保留一条链路**，新链路顶替旧链路（旧链路上的玩家按断线处理），前提是新链路的 `lease_epoch`
  **不低于**现有链路的；更低的是丢了节点号租约的旧 gate 进程，scene 回 `accepted=false`（「gate 节点号租约代次过期」）。
  gate 侧在租约无效（丢失或续期滞后，`NodeIdLease.isValid()` 为假）时不新建链路、建链时也不握手（§6）。
- **旧链路失效**：网络线程把收到的帧投给逻辑线程排队，所以链路被顶替、断开之后，队列里可能还有它更早收到的帧。
  `SceneLinkService.frameReceived` 每帧先查这条链路还在不在登记表（`GateLinks.isRegistered`），不在就整帧丢弃，进场、离开、客户端消息都一样。
  链路号每条连接各发一个、不复用，所以同一个 gate 进程断线重连也算换了链路：旧连接上晚到的 `PlayerLeave` 不会把已经从新连接进场的玩家移走。
  顶替与断开时，旧链路上的玩家在同一个逻辑任务里按断线处理（`SceneWorld.onLinkClosed`）。对应主仓 `muduo-rpc-channel.md` §22。
- **进场结果与踢出**：`PlayerEnterResult` 回显进场的 `owner_epoch`，gate 只认会话当前绑定的那次进场；
  `PlayerKicked`（scene → gate）表示 scene 已把会话上的玩家移出场景（归属被接管或本实例失去归属，该写回的已写回），
  gate 解绑场景（不再发 `PlayerLeave`）、推 23 `{2017}` 后关闭连接（本里程碑不发 34）。
- **跨节点换图改绑**（批次 5.2，§8.1）：`PlayerTransfer{session_id, player_id, from_epoch, to_epoch, target_scene_node_id, target_scene_id}`
  （scene → gate；字段 7 `redirect` 见下一条）表示源 scene 已提交交出（§7 第 6 步）、移除了实例。它走源节点到 gate 的**同一条链路**，
  与发给该会话的其余下行保持先后（交出之前的应答照常先到）。gate 在会话线程上核对（节点, 链路代次, 玩家, `from_epoch`）：
  对得上就改绑到（目标节点, `to_epoch`）——**不发** `PlayerLeave`（源节点已移除）、**不撤**在线目录——再向目标节点发
  `PlayerEnter{…, transfer = true}`；对不上（会话已关 / 正在关、绑定已变）或路由层已找不到会话，就 `abandonEnter(player, to_epoch)`
  由 login 释放（同一会话已绑在 `to_epoch` 上的重复帧只计过期、不放弃）；绑定对得上而内容非法（目标节点为 0、`to_epoch` 不大于 `from_epoch`）
  推 23 `{3023}` 后断开、保留旧绑定，`to_epoch` 更大时同样放弃它。`PlayerEnter.transfer = true` 让目标节点不拍 LOGIN 快照、
  计交出进场指标、进场后立即续约一次；交出进场失败时 gate 推 23 `{tip}` 后断开（不回「已登录、未进游戏」，§8 第 6 步只管登录进场）。
  改绑之后源节点迟到的 `ToClient` / `PlayerKicked{E}` 因绑定已变被丢弃。
- **跨 zone 重定向帧**（批次 5.4，§8.2）：`PlayerTransfer.redirect = 7`（`ZoneRedirect{target_zone_id, gate_node_id, gate_host, gate_port, token_payload, token_signature, token_deadline}`）——带它表示「请客户端改连别的 zone」，
  不是改绑：`target_scene_node_id = 0`、`target_scene_id = 0`、`to_epoch = E+1` 且**已释放**（交出并释放，§7 第 6 步）。源 scene 写完待落点（§7「玩家位置」）之后才发，经同一条链路、排在 226 的应答之后（`ClientSink.playerRedirect`，与改绑指令共用写帧与两条失败口，
  票据字节原样进帧）。gate 在 5.2 的判定之前按 `hasRedirect()` 分流（`ClientDispatcher.onTravelRedirect`）：会话已关 / 正在关或 (节点, 代次, 玩家, `from_epoch`) 对不上 → 只计 `redirects{travel, stale}`，**不 `abandonEnter`**（E+1 已释放）；
  内容非法（地址空、端口不在 1..65535、票据或签名为空、带了目标节点、`to_epoch` 不大于 `from_epoch`、没装配 124 的消息号）→ 解绑后推 23 {3027} 并断开；合法 → `unbindScene`（不发 `PlayerLeave`、撤在线目录）→ 会话 REDIRECTED（丢弃排队请求）→
  组 `RedirectToGateNotify` 以 `MessageContent{message_id = 124}`（不设 id）下发 → 挂收口定时器（`game.gate.redirect-linger`，缺省 60 s）。路由层找不到会话时只计 `redirects{travel, orphan}`。
  滚动升级先 gate 后 scene：不认识 7 号字段的旧 gate 会把它当成目标节点为 0 的非法改绑（推 23 {3023} 后断开；归属已释放，数据安全）。
- **gate 侧收帧规则**：`ToClient` / `PlayerEnterResult` / `PlayerKicked` / `PlayerTransfer` 只要这条链路**握手成功过**就投递（含刚被别的线程
  判死、通道还没关的那一刻），过期帧交给会话线程按绑定过滤——判死时若只丢下行而照常投递改绑，会话会丢掉 `PlayerTransfer` 之前的应答、
  改绑后在目标节点上继续跑。从没握手成功的链路上这四种帧一律丢弃（对端身份没验过）。
- **背压与缓冲上界**：scene 每条链路「已投递给逻辑线程、还没执行完」的帧数到 `game.scene.link-max-pending-frames`（默认 1 万）
  即暂停读这条链路（autoRead=false），降到一半恢复——逻辑线程的任务队列因此有界（链路数 × 上限），压力沿 TCP 传回 gate。
  两端链路 channel 的写缓冲水位是 8MB / 32MB：越过高水位说明对端长时间读不动，直接断链（其上玩家按断线处理、会话关闭），
  不丢单帧（丢 21 / 51 会让客户端场景状态永久错乱），也不让出站缓冲无限增长。

### 4.3 玩家在线目录与服务端推送（任意服务 → 在线玩家）

mmorpg 用 `player_locator` 会话键 + Kafka gate 命令 topic（`PushToPlayer` / `BroadcastToPlayers` / `KickPlayer`）；Java 版：

- **在线目录**（`game-discovery` 的 `PlayerPresenceDirectory`）：Redis `game:presence:{player_id}`，值 `game.discovery.PlayerPresence`
  （zone、gate 节点号与实例、会话号、上线时刻、这次进场的归属 epoch），**TTL 60s**。gate 是唯一写者：scene 确认进场（`PlayerEnterResult` 成功）后写，
  场景绑定结束（离开游戏、进场失败、被踢、链路断开、断线——都经 `ClientDispatcher.unbindScene`）时**值仍是自己写的才删**（Lua），
  在线期间每 20s 一批续期（值是自己的就延长；键丢了就补回；已被别的会话覆盖不动；每条一个异步脚本调用——
  不用 Redisson 批处理，它在运维 SCRIPT FLUSH 后遇到 NOSCRIPT 不会重载脚本）。同一玩家在同一 gate 上两次登录的确认可能乱序到达，
  gate 本地表以归属 epoch 更高者为准，旧登录的迟到确认不覆盖、旧会话被踢也不会撤掉新会话的条目；跨 gate 时旧登录迟到写入的条目
  会被它自己随后的撤销删掉，新会话的续期在 20s 内补回。gate 进程死掉后条目最多一个 TTL 消失，
  不会像基线无 TTL 的会话键那样永远停在 ONLINE。发往 Redis 的写没有执行次序的保证，`GatePresence` 为此做两件事（2026-10-06）：
  同一名玩家的写入与撤销排成一队、上一条有了结局才发下一条（进场后立刻断线时，撤销不会跑到写入前面变成空操作）；
  续期在途时下线或换了会话的条目，续期回来后按值再撤销一次（续期脚本对「键不在」会补回，可能把刚删的条目补回来）。
  此前这两种交错都会让已下线的玩家在目录里多留至多一个 TTL。仍可能多留的只剩 Redis 写失败（撤销没执行成）的情形，推送有玩家栅栏兜底。
  条目只表示「此刻在游戏里」，不承载断线租约 / 顶号（那些由归属协议负责，§7）。读者：任何服务（`find` / `findAll` 及异步版）。
- **推送**（`PlayerPushes`）：查在线目录 → 把 `game.discovery.GatePush{gate_instance_id, targets[(session_id, player_id)], message_content | kick_tip_id | message_batch}`
  发布到该 gate 的 pub/sub 频道 `game:gate-push:{zone}:{gate 节点号}`；多人推送按 gate 分组、每个 gate 一条。
  `message_batch`（批次 6.2，`pushAllToPlayer`）是同一会话按序下发的多条 `MessageContent`（battle 大厅公告 177 → 143）：一次查目录、一次发布；
  gate 先整批解析，空批或任一条损坏整条丢；对每个目标在会话 EventLoop 的**同一个任务**里逐条过玩家栅栏下发，第一条被拒就停
  （客户端只会收到从头开始的连续一段），每个目标只计一次。
  gate（`GatePushSubscriber`）在 Redisson 线程上只解析：实例不符（节点号被复用前的旧条目）整条丢；再投递到每个目标会话的 EventLoop，
  **玩家栅栏**：会话已确认进场、在游戏里的正是目标玩家、没在关闭，才下发 `MessageContent`（推送 id 为 0）或推 23 {tip} 后断开
  （断线流程照常：离场写回、通知 login）。基线 Kafka 版推送没有玩家栅栏（会话号复用 / 换角色时可能推错人）。
- **124 RedirectToGate 不走这条推送通道**（批次 5.4，§8.2）：传送的 124 经源 scene 的节点链路帧（§4.2）、登录期重定向的 124 经 login 应答里的会话指令（§4.1），都由 gate 在会话 EventLoop 上组包下发——
  经 pub/sub 推会与链路帧无序，失去「226 应答先于 124」与绑定核对。重定向进行中（两条腿之间）在线目录已撤，全局服务的推送照「玩家不在线」丢弃，同基线旅途窗口内推送会丢。
- **语义**：至多一次（玩家不在线不推；gate 掉线、频道抖动、玩家恰好下线都丢），业务方以客户端拉取兜底，推送失败不回传成业务失败——
  与基线一致。不选 Kafka：推送要求低延迟、按节点寻址、丢了可接受，Redis pub/sub（已用于 §7 的接管请求）足够；Kafka 留给需要持久与重放的审计 / 流水。

### 4.4 进场后的客户端请求：scene 侧按功能注册、GM 闸两道锁

- **gate 侧的场景请求车道**（2026-12-24 接线，[gate-scene-request-lane.md](gate-scene-request-lane.md)）：每个会话发往 scene 的请求一次只放一条，回来了才发下一条；
  scene 正在装载或交出玩家时回 `ClientForwardRetryLater`，gate 每 200 ms 重投、最多等 2 s；发出后 12 s 没有应答、链路断开、没进场景都回带请求 id 的信封 1003，不重投可能已执行的请求；
  玩家在另一个场景里点的请求带 `received_on_previous_route`，由 scene 决定能不能在新场景执行。移动等单向消息不等在途的请求。
- **分发**（`ClientRequestHandler`）：gate 转来的 `ClientForward` 先过会话 / player_id / 消息号 / 请求体校验，
  再过字段规模与负数校验（`RequestFieldCheck`，同基线 `ProtoFieldChecker`：任一 repeated / map 字段元素数 > 20、
  任一有符号整数为负，只递归进非 repeated 子消息）——不过的回带请求 id 的信封 1003（`Empty` 应答的静默丢）；然后按消息号找处理器。处理器由**功能模块**注册（`SceneFeature`：货币 `CurrencyFeature`、属性 `AttributeFeature`、背包 `BagFeature`、任务 `MissionFeature`、活动 `ActivityFeature`、放技能 `SkillFeature`、宝宝 `PetFeature`，以后的玩法同样各成一个），
  场景核心（移动、技能列表 77、换场景、场景信息）由 `ClientRequestHandler` 自己注册。注册时校验：方法在契约里、属于标了
  `OptionIsPlayerService` 的客户端服务、请求类型与契约一致、没有重复——任一不符启动即失败。所以 96–117 所在的 `SceneRollbackClientPlayer`
  （是玩家服务，但不是客户端协议服务）注册不了，伪造的 `ClientForward` 带这些号直接丢弃；这组 GM 指令的语义在 game-data 运维面实现（§4.5）。
  回归测试 gate `GmRollbackMessagesUnroutableTest`、scene `GmRollbackRpcNotRegisteredTest`（批次 7.2a）。
- **处理器契约**（`PlayerRequestHandler` + `PlayerCall`）：在场景逻辑线程上调用；经 `call.reply(...)` 回应答，`message_id` 同请求、
  `id` 回显请求号；每条请求至多回一次，应答类型必须与契约一致，`Empty` 应答的方法不能回。处理器没回、回错类型、抛异常
  （记 ERROR，逻辑线程继续）时由分发补回 `kFeatureUnavailable`(1006)，客户端不会卡在等应答上。没有处理器的方法同样回 1006
  （`Empty` 应答的方法静默忽略）。**延迟应答**（批次 5.4）：处理器可以 `call.defer()` 拿一个一次性的 `DeferredReply`，稍后在逻辑线程上回；已延迟的调用分发不补 1006
  （处理器在延迟之后又抛异常且还没人回时，经同一个 `DeferredReply` 补 1006）。用它的有宝宝改名（名字审核回来才回）与 226（在队检查读回来才回）；226 由 `SceneWorld` 保证必有一个、至多一个：正常在在队检查上限（`orTimeout`，缺省 2 s）内回；
  读结果的回调丢了时由 PRECHECK 槽过期兜底——槽期限是上限 + 1 s 宽限，过期后要等下一次 226 / 63 或每秒维护作废它时才回 3027，所以最坏约 4 s（§8.2「超时预算」）。
- **冻结策略**（批次 5.2，§8.1）：每个方法注册时声明 `FreezePolicy`（`SceneFeature.Registrar.on` 的六参数形式，与下一条的战斗策略一并声明；四参数形式两者都缺省 REJECT，
  以后新加而没声明的方法冻结中一律拒绝）。玩家处于跨节点换图的冻结中（FREEZING）时，分发入口在 GM 闸与找处理器之后、调用处理器之前裁决：
  ALLOW / READ_ONLY / GATED 照常进处理器（GATED 由服务闸回基线码），REJECT 回应答内 `error_message{1005}`（`Empty` 应答的静默丢），
  DROP 静默丢。DROP 只有场景核心的移动上行能声明：功能模块声明 DROP、有应答的方法声明 DROP 都启动即失败。选目标中（RESOLVING）不冻结、全部放行。
- **战斗策略**（批次 6.3，§4.23）：每个方法同时声明 `BattlePolicy`（ALLOW / GATED / DROP / STOP_ONLY / REJECT，缺省 REJECT）。不在交出冻结中而处于回合制战斗在途
  （`ScenePlayer.inBattle()`：备战或战斗中）时按它裁决：GATED 进处理器由服务闸回基线码，DROP / STOP_ONLY 只给移动上行，REJECT 回应答内 1005。两种冻结互斥，先判哪个不影响结果。
- **运行模式**（`game-common` 的 `RunMode`，环境变量 `GAME_RUN_MODE`，每个进程各读自己的）：`dev` / `test` 放行 GM 类客户端指令，
  其余（含未设、写错）一律按 `prod` 拒绝；取值大小写不敏感、去首尾空白，别名同基线（development / local / testing /
  production / release / live），写错的值启动时打 WARN。进程缺省 prod（部署链不设即拒绝）；`tools/local/start-slice.sh`
  缺省设 dev（同基线 `start_game.ps1`）。本机切片与 compose 只能用 dev / test（2026-12-25）：生产自检 `ProductionGate` 要整套生产配置
  （各服务自己的库账号、防沉迷、词库、后台单点登录、三副本的 Kafka 等），缺一样就拒启；生产配置对不对用 `game-ops deploy preflight` 查。
- **通告地址**（`game-common` 的 `AdvertiseHost`）：gate / scene / battle 把自己的地址写进 Redis 目录，别的机器照着来连。写目录之前先核对：空、`0.0.0.0`、`::` 一律拒绝启动，
  回环地址在 `prod` 下拒绝启动——登记了它们不会有任何报错，对方只是连到自己身上。不放进部署前检查 `ProductionGate`：gate 的入口地址要到容器启动时才由入口脚本算出来。
  其余服务不登记地址（调用方按配置里的 URL 找它们），停在 `127.0.0.1` 是对的。
- **GM 指令的判据**（`MessageMethod.gmCommand()`）：方法名以 `Gm` / `Debug` / `Test` 开头、紧跟一个大写字母。按名字而不是号表：
  新加的 GM 方法不需要任何人记得登记。
  - **第一道锁在 gate**（`ClientDispatcher`，排在体积与限频之后，被拒的包照样占限频额度）：回带请求 id 的信封 1006（2026-10-15 起，原为推 23 `{1006}`；mmorpg client-request-ordering.md O6）、计非法包（到阈值断开）、
    不转发；计入 `game_gate_client_requests_total{result="gm_rejected"}`，逐条只打 DEBUG（防日志放大）。
  - **第二道锁在 scene 分发入口**：GM 方法在 scene 的运行模式不放行时回应答内 `error_message{1006}`、不调处理器（打 WARN——
    走到这里说明 gate 与 scene 的运行模式不一致，或有人绕开了 gate）。
- **资产流水**（`AssetAudit`）：货币变动一律经 `CurrencyService`（唯一入口），成功后记一条（玩家、币种、增减、前后余额、原因）；
  生产实现 `OutboxAssetAudit` 把它排进这名玩家的审计发件箱队列、随他的下一笔存档提交（§4.5），`game.audit.enabled=false` 时只写本地日志 `game.audit.asset`。
- **玩法的加载钩子与连带推送**：`SceneWorld` 在玩家实例建好、进场景之前调用 `PlayerInitializer`（进场与接管旧实例都走；
  抛异常按进场失败处理并释放归属）——玩法在这里按配表规整恢复出来的状态、算派生值（属性系统：清掉表里已删的维度、按等级收敛超量分配、
  算二级属性）。处理器需要按顺序先推一条再回应答时用 `PlayerCall.push`（信封 id 0，客户端按推送处理），例如 GM 设等级先推 170 面板。
  配置表在 Spring 里是一份不可变快照（`ConfigTables` bean），各玩法的视图（`SceneTables`、`AttributeTables`）都从它构建。
- **属性加点**（`AttributeFeature` + `AttributeService`，规则同基线 `PlayerAttributeSystem`，纯规则在 `AttributeRules`）：
  方案与已分配点存 `player_state.attribute`（只存非 0；从没动过的不写）；点数总量按等级与表现算，二级属性
  不落库、每次加载重算；当前气血 / 法力落 `player_state.vitals`（满血满蓝不写），进场按新上限往下夹，阵亡或没有记录的回满（§4.10）。等级仍在 `player.level` 列，读存档时压回上限 85
  （`PlayerLevels`）。写操作成功回全量面板、拒绝只回 tip；170 只在等级变化后推（基线唯一的推送点）。

### 4.5 资产审计管线（scene 存档事务 → 发件箱 → Kafka → game-data → MySQL）

mmorpg：scene 的 `TransactionLogSystem` 发 Kafka `transaction_log_topic_g<N>`，go/data_service 攒批落全局库。Java 版有自己的格式、
topic 与存储（不与 Go 混部）：

- **格式与 topic**（`game-audit`）：Java 自有 proto `game.audit.TransactionLogRecord`（原因沿用 mmorpg TransactionType 的数值，
  Java 独有的从 1001 起；时间是毫秒；`kind` 区分货币 / 物品——币种 0 是金币，只看币种分不出来）。topic `<ns>-transaction-log-g<代次>`（`<ns>` = 部署命名空间，缺省即 `game-transaction-log-g<代次>`，§6.2），
  6 分区、保留 30 天且不限大小（显式声明，不继承 broker 默认）。代次 `GAME_AUDIT_TOPIC_GENERATION` 两端必须一致；分区数是契约，
  改分区数就升代次换新 topic，绝不原地扩（会让同一玩家的键换分区、打乱顺序）。分区键 = 扣减方玩家号，否则获得方（无符号十进制），
  同一玩家的流水进同一分区、按产生顺序。
- **启动期核对**（`AuditTopicInitializer`，只在 game-data）：缺就按规格建、存在就核对分区数，不符拒绝启动，并把保留策略校正到规格再读回。
  第一次核对在启动线程上同步做（契约不符才能拒绝启动）；Kafka 不可达（含地址解析不了）时最多等 `game.audit.init-timeout`（缺省 10s）后告警并照常启动，
  后台每 30 秒重试；核对通过前转发器只量积压、不发（broker 若开着自动建 topic，会建出默认分区数、契约永久失配），记录留在发件箱表里。
- **第三个 topic 不属于审计，但复用同一套规格件**（批次 6.4）：对局结果 `<ns>-battle-result-g<代次>`（缺省 `game-battle-result-g<代次>`；`BattleResultTopics`：3 分区、保留 7 天，key = battle_id，value = 契约 `BattleResultEvent`；
  代次 `GAME_BATTLE_RESULT_TOPIC_GENERATION` 与审计的代次各管各的）。game-battle 生产（§4.22）、game-match 消费后入评分（§4.24，topic 的主人）；两端的核对、「核对通过前不发」、兜底日志与
  「可恢复故障暂停不跳过」都照本节的模式。`AuditTopicInitializer.ensure` 为它加了一个带「代次环境变量名」的重载（报错文案指向正确的变量），旧签名的行为不变。
- **审计发件箱**（2026-12-25，设计与理由见 [player-audit-outbox.md](player-audit-outbox.md)）：流水与快照先按玩家排队（`PlayerAuditOutboxBuffer`，只在逻辑线程），
  在线存盘、最终登记、跨节点交出都把整队带上，由存储线程在**同一个事务**里写进 `player_audit_outbox`；提交确认才从队列里删，失败或结局不明就随下一笔再交。
  存档没提交，流水就不存在；存档提交了，流水一定在。场景不再连 Kafka。收不下的（没有恰好指名一名玩家 / 单条太大 / 每人 8 MiB 或 65536 条排满 / 发不出号）
  计 `game_scene_audit_outbox_dropped_total{reason}` 并把流水全文写进兜底日志 `game.audit.fallback`，可回灌；资产照改。
- **转发**（game-data `AuditOutboxRelay` + `AuditOutboxForwarder`）：64 片按成员表分工，从老到新读，`acks=all` 确认后按主键删；broker 不可达就退避，
  单独被拒的行越过去、留在表里 30 秒后再试，从不删没送出去的行。积压年龄 `game_player_store_audit_outbox_oldest_age_seconds`。
- **玩家快照**（`OutboxPlayerSnapshots`，同一个发件箱）：进场成功（回了进场结果之后）请求 LOGIN、当场触发一笔存盘，离场 / 停服请求 LOGOUT、随最终登记提交；
  失去归属的移除不写回、也不拍；跨节点换图的交出（源节点）与交出进场（目标节点）都不拍（不是登录 / 登出，冻结快照已在库里，§8.1）。
  内容取自**带走它的那份存档**，与库里的 `player_state` 字节相同。`game.audit.PlayerSnapshotRecord` 带快照号（同一个雪花）、触发原因、zone、owner_epoch、等级、
  场景、坐标和玩法数据原样字节，转发到 `<ns>-player-snapshot-g<代次>`（缺省 `game-player-snapshot-g<代次>`；3 分区，键 = 玩家号，保留同流水，单条上限 16 MiB）。
  整档超过 4 MiB 时丢掉这份快照、存档照写。开关与按玩家抽样：`game.scene.audit-snapshot.*`，缺省全开全量。周期存盘不拍。
- **game-data 消费**（`ConsumerLoop`，每个 topic 一条线程一个 KafkaConsumer）：一次拉取的记录在**一个**库事务里按位点顺序落库
  （`INSERT ... ON DUPLICATE KEY UPDATE` 主键幂等，不用 INSERT IGNORE——严格模式下它会把数据错误降成警告），落库成功才
  `commitSync` 位点，崩在两者之间只会重放。可恢复的库故障：暂停全部分区（继续 poll 保住组成员身份）、退避 1s→30s 原批次重试，
  不提交、不跳过——宁可积压不丢；数据错误（SQLState 22 / 23）逐行隔离。坏行与解不出 / 字段非法的记录先把原件写进死信主题 `<消费组>-dlq`，写成了才越过，
  写不进就停在原地重试（处置见 [Kafka 死信处置手册](../ops/kafka-dead-letter-runbook.md)）。提交过、但位点已不在日志里的分区停拉并告警，不自动跳。
  同一批按分区并行落库，每条循环至多（连接池 − 8）/ 2 路。重平衡收走了待落库批次的分区就整批作废（位点没提交，新主人会重新拿到）。可多实例（同组分摊分区）。
  快照落 `player_snapshot`（主键快照号、玩法数据 MEDIUMBLOB），单条可达约 1MB，所以拉取（50）与多行 INSERT 分块（10）都小。
- **保留期**：`game.data.retention.transaction-log`（缺省 180 天）/ `player-snapshot`（缺省 14 天，同主仓）/ `gm-snapshot`（缺省 0 = 永久）；每小时按 16 个桶抢库锁、分批 DELETE，几个副本不会删同一段。
  快照按原因分两类清（批次 7.2a）：`player-snapshot` 只清 LOGIN / LOGOUT / PERIODIC；`gm-snapshot` 清 PRE_MAINTENANCE / GM_MANUAL /
  PRE_ROLLBACK / PRE_GM_EDIT（运维与安全快照是撤销依据，缺省永久）；PRE_TRADE 和不认识的原因从不清。删行要求 `time_ms` 与 `ingested_at`
  都早于截止时刻。启动校验：流水保留期为 0，或者「上下线快照保留期不为 0 且流水保留期不短于它」，否则拒绝启动（回档 / 回收窗口内要能用流水解释差异）。
- **运维查询**（game-data 管理端口 18106，缺省只绑本机）：`GET /admin/transaction-log` 的参数有 `player`（可选）、`kind`、`currencyType`（0 = 金币有效）、
  `itemConfigId`、`itemUuid`、`reasons`（多值）、半开毫秒窗口 `since` / `until`、`limit ≤ 1000`、键集游标 `after=<timeMs>:<txId>`。下一页游标放在应答头
  `X-Game-Next-Cursor`，应答体仍是数组。结果按（时间、流水号）升序，不回总数。必须能走索引：不给玩家时要带 `itemUuid`、`kind + itemConfigId`
  或 `kind + currencyType` 之一，否则窗口不超过 `game.data.ops.max-window`（7 d）；玩家条件拆成 from / to 两条索引查询再归并。
  `GET /admin/player-snapshots?player=&since=&until=&limit=&cause=&order=` 给快照元数据（含 operator / note / 原因名）与玩法数据字节数（不回本体）。
  uint64 字段输出为十进制字符串。鉴权（过滤器只按容器规范化后的路径 `/admin/*` 生效，`/admin;x/`、`/%61dmin/` 之类绕不过）：
  共享令牌 `GAME_ADMIN_TOKEN`（请求头 `X-Game-Admin-Token`，常数时间比较，未配置一律 503）+ 必填
  操作人 `X-Game-Operator`（UTF-8，1–64 字符、不含控制字符）；每次调用（含处理中抛异常的，按 500 记）都记运维审计日志 `game.audit.admin`。本机切片脚本没设令牌时生成一个写进 `run/game-admin-token`。
- **GM 运维面**（规格 `docs/porting/data-ops-spec.md`；批次 7.2a 做了只读与不需要栅栏的部分，列在下面；批次 7.2b 的作业框架、离线栅栏、回档与整区维护前快照见 §4.5.1；
  批量回收 2026-12-25 补齐，欠款改走玩家收件箱；精确回收不做，见规格 §6.4）：对应基线 data_service 的运维 RPC，以及 scene 侧
  102–117 的空桩（Java 不在 scene 注册这组方法，§4.4，PARITY「scene 侧 GM 102–117」行）。都在 `/admin/**` 下、经同一个过滤器鉴权，
  出错时回 `{code, message}`（`OpsErrorAdvice`；code 取基线常量名去掉前缀，不是客户端契约）：
  - `POST /admin/player-snapshots`：手工快照（GM_MANUAL / PRE_MAINTENANCE），必须带 `Idempotency-Key` 与 reason。在一个事务里读 `player` 行与
    `player_state` 原字节、插快照（带 operator / note）、写一条终态作业行；不夺权、不踢人。`time_ms` = 内容所代表的时刻（`player_state.updated_at`），
    拍摄时刻记在 `ingested_at`，`owner_epoch` = `saved_epoch`。应答里的 `online` 表示仍有 scene 持有归属（未释放且租约未过期）；这时快照可能比内存落后最多一个存盘周期。
  - `GET /admin/player-snapshots/{id}?includeState=true`：详情，`player_state` 经 protobuf-java-util `JsonFormat` 转成 JSON，不认识的字段给出路径与原始字节。
  - `GET /admin/players/{player}/snapshot-diff?snapshot=<号>` 或 `?atMs=<毫秒>`：结构化差异。按时刻选源时只认 LOGIN / LOGOUT / PERIODIC / PRE_MAINTENANCE /
    GM_MANUAL；安全快照记录的是「被覆盖之前」的状态，只能按号显式选。「当前」= 已落盘状态。输出分块：player 行；货币与欠款；物品（按配置聚合，加逐实例）；
    宝宝；其余玩法段（protobuf 反射逐字段比较，至多 500 条）；转移证据（按 uuid 与转移类原因查快照之后的流水，`restorable` 只作提示）；
    资产通道账本差集（`LedgerDiff`）。快照早于流水保留期的下界时 `evidenceComplete=false`：只认正面证据，其余记为未知（null / INCOMPLETE）。
  - `GET /admin/items/{uuid}/trace`：物品追溯，按 `(item_uuid, time_ms)` 升序、游标翻页；最后一页给提示 HELD_BY / DESTROYED / MERGED（只是提示，不找当前持有者）。
  - `POST /admin/recalls`：批量回收。先试跑（`dryRun=true`，同步回应收、可收、缺口与计划摘要 `planDigest`），再带着同一个摘要执行（受理成作业，见 §4.5.1）。
    只匹配获得方的行，金币也能作目标，tx_id 去重。匹配超过 `game.data.recall.max-rows`（缺省 10000）就回 422 `result_truncated`，什么也不改，另写一条作业审计行。
  - **发号**（`OpsIds`）：快照号、作业号、回档的安全快照号与回档流水号、回收流水号必须与 scene 同取 `NodeTypes.SCENE_GUID` 全服租约池（§9）。
    租约由 `data-ops-ids` 线程在启动后后台申领、不挡启动（Redis 不可用时审计消费照常，每 10 s 重试）；租约无效时写接口回 503 `id_unavailable`；Web 服务器停下之后才交还。
  - **运维作业表**（库 `<ns>`，缺省 `game`，§6.2；由 game-pbmysql 按 `game-data/src/main/proto/game/data/ops_tables.proto` 在启动时建表，只扩不缩）：`ops_job`（主键 job_id，唯一键
    idem_key）、`ops_job_event`、`ops_job_player`、`ops_active`（全集群单飞槽）、`recall_source`（回收去重）、`audit_replay_line`。7.2a 只写 `ops_job`、
    `ops_job_event`（回收截断的审计）与 `audit_replay_line`；7.2b 起 `ops_active`、`ops_job_player` 启用，`ops_job` 加 `cancel_requested` 列
    （§4.5.1）；批量回收执行时写 `recall_source`。`transaction_log` 新加三条索引
    （`idx_txlog_item` / `idx_txlog_currency` / `idx_txlog_uuid`），`player_snapshot` 新加 operator / note 两列（db-migrations M8）；`player` 加 `idx_player_zone`（M9，7.2b）。
  - **玩家数据的读与写**：只读路径（快照、差异、回收 dry-run、回档计划）走 game-data 自己的只读 Mapper（`PersistedPlayerMapper`）。`PlayerStoreAutoConfiguration` 仍被排除；
    批次 7.2b 起 game-data 自己定义 `PlayerStore` bean、`@MapperScan` 补上 `PlayerMapper`，与本服务的 Mapper 共用同一个 `SqlSessionFactory` 与数据源——
    写玩家数据只有回档与批量回收两条路径，都必须先以运维身份夺到归属、带 epoch 围栏写（§4.5.1、§7 第 7 步）。Druid `max-active` 16。
  - **兜底日志回灌**：运维接口 `POST /admin/audit/replay`（`game-ops deploy audit-replay` 分批送日志，步骤见 `docs/ops/release-and-deploy.md`）把 scene 写进
    `game.audit.fallback` 的流水行补进 `transaction_log`。原号的行按主键幂等；`tx_id=0` 的行用本服务自己的 `SCENE_GUID` 号源发新号；每行登记到
    `audit_replay_line`，重复提交会跳过；快照兜底行只有元数据，不回灌。（2026-12-25 前是离线工具 `AuditFallbackReplay`：写库要一次性的写者授权，
    只发给登记过的 Pod，命令行拿不到，已删。）
  - **单玩家排障导出 / 本地复现**（2026-10-19）：离线工具 `com.game.data.tools.playerbundle.PlayerBundleExport`（只读：一个只读一致性快照里读该玩家的库行与流水 / 快照 / 运维记录，
    每把玩家级 Redis 键一条只读脚本，口令哈希与令牌键不出库，带归属判读与来源实例身份）与 `PlayerBundleImport`（只写本机：本机地址 + 实例身份闸门，
    三段写入以永不过期的占位租约保证中途失败时登录拿不到归属）。设计与使用手册见 [player-bundle-debug.md](player-bundle-debug.md)。

#### 4.5.1 运维作业框架、离线栅栏与回档（game-data，批次 7.2b）

mmorpg：data_service 的 `RollbackPlayer / Zone / All` 同步执行，先持跨服务离线栅栏、再写 STARTED 审计；栅栏在生产中从未接线，三个 RPC 恒回 16，
读写的也不是 scene 的权威数据。Java 版真正执行，对齐的是基线的安全门与设计意图；规格与逐条出处见 `docs/porting/data-ops-spec.md` §4 / §7.4 / §13
（有意差异 D1–D13、D18 见 PARITY「GM 回档」行）。客户端可见的只有两件既有行为：运维持有归属期间进游戏照常受理、79 要等作业释放之后才到（至多 35 s，§7 第 2 步）；被运维踢下线收 23 {2017}。

- **作业框架**（`com.game.data.ops`：`OpsJobService` 受理与查询、`OpsJobRunner` 执行、`JobContext`、`OpsJobStore`）：长操作不绑定 HTTP 请求。
  - **受理**（Tomcat 线程）：校验 → 必填的 `Idempotency-Key`（同键、同种类、同请求指纹回原作业，异参 409 `idempotency_conflict`）→ 发作业号 → **一个事务**插
    `ops_active` + `ops_job`（QUEUED）+ STARTED 事件，任一失败 503、零变更 → 202 `{jobId}`。STARTED 先于任何夺权、踢人、写数据。
  - **双人批准**（2026-12-25，`DualControl`）：回档、批量回收、取消作业、摘孤儿角色的请求体必须带第二个人的批准记录，发起人就是操作人、批准人必须是另一个人；
    回档与回收的批准单号就是 `Idempotency-Key`，一张批准单只执行一次。缺了或不合规 403 `approval_rejected`，核对排在口令之后、读库之前；试跑不要。没有绕过开关，本机联调也照带。
  - **单飞槽**：`ops_active` 只有一行（`slot = 1`），插入撞主键 = 全集群已有作业在跑 → 409 `ops_busy`（带在跑的作业号）。单飞在库里，不在进程里，多副本也只有一个作业。
  - **状态机**：QUEUED → RUNNING → SUCCEEDED / PARTIAL / REJECTED / FAILED / DIVERGED_AFTER_WRITE / CANCELLED / INTERRUPTED。开始执行先在一个事务里刷新心跳
    （槽必须仍属于它）并 QUEUED → RUNNING，不成立就一步也不执行。作业行一律按列、带 `status IN (QUEUED, RUNNING)` 条件更新：不覆盖别的副本写的取消标志，
    不把清扫器写的 INTERRUPTED 改回去；谁把作业行改成终态谁记结局指标。
  - **心跳**：`data-ops-fence` 线程每 5 s 更新 `ops_active.heartbeat_ms`（取 `GREATEST(旧值 + 1, now)`，`useAffectedRows=true` 下同毫秒也能数出 1 行）。
    更新不到行 = 槽已被收走：作业体在下一个检查点（阶段边界、等待中每 200 ms）自停，之后不再写任何玩家。
  - **清扫**：每个副本的 `data-ops-sweeper` 每 5 s 看一次；心跳超过 60 s 的槽在**一个事务**里按心跳值 CAS 删除 → 未终结的作业行改 INTERRUPTED → 追加 INTERRUPTED 事件，
    任一步失败整体回滚、下一拍重来。作业已终结、只是槽没让出的只收回槽。**不自动续跑**：由人看明细决定、用新幂等键重提。
  - **RESULT 与收尾**：RESULT 事件与终态作业行同一个事务，失败重试至多 30 s；写不进就停心跳、不让槽，交给清扫器。RESULT 之后才释放归属，最后让出单飞槽。
  - **取消**：`POST /admin/ops-jobs/{id}/cancel` 置 `ops_job.cancel_requested`（执行线程读库，请求可以落在别的副本上）；只在第一笔写之前生效，幂等。
  - **事件与审计**：`ops_job_event` 只追加（STARTED / PLANNED / CLAIMED / CHECK / ACCEPTED / WRITE / RECHECK / RESULT / INTERRUPTED），同时镜像到日志 `game.audit.ops`；
    逐玩家明细在 `ops_job_player`（PLANNED → 终态是条件更新，必须恰好改到 1 行）。
- **离线栅栏 = 归属夺权**（`com.game.data.ops.fence.AdminOwnership`）：不发明新协议，game-data 是归属协议里的又一个写者（§7 第 7 步）。
  `PlayerStore.claimOwnership` 只在「已释放或租约过期」时成功，判定原子，没有「先查在线再动手」的窗口。在线玩家缺省拒绝（`player_online`）；`ifOnline=kick` 时
  往 `game:owner-takeover` 发让出请求（`RedisTakeoverRequests`，与 login 顶号同一频道同一消息），持有者写回、释放、推 23 {2017} 后断开，game-data 退避重试
  （50 ms 起翻倍、封顶 800 ms，每次重发）。多人时分两轮：第一轮全部不踢地夺，把在线的一起发让出请求；第二轮逐个等，全轮共用一个 `claim-wait`（35 s，长于租约 30 s），
  夺不到记 `player_busy`。持有期间 `data-ops-fence` 每 10 s 批量续约，续不上的记失去、之后不写也不写墓碑。释放 = 先写位置墓碑、再带围栏释放；
  墓碑失败只告警（TTL 60 s 兜底），释放失败等租约过期。
- **回档**（`com.game.data.rollback`；`POST /admin/rollbacks`，对应基线 99 / 100 / 101 / 112）：
  - **请求**：`scope=players`（1–100 人；按 `snapshotId`（只限单人）或 `targetTimeMs`）或 `scope=zones`（区号或 `allZones`，只能按时刻）。不给 `sections` = FULL，
    给空列表 400。`reason` 必填；非 dry-run 要写开关 `game.data.ops.enabled`（缺省 false，关闭回 503 `ops_disabled`）。
  - **流程**（`RollbackJob`，`data-ops` 线程）：计划（逐人选快照并钉进明细，执行时不重选；按时刻选源不含安全快照）→ 夺权 → 账本差集 → 沉降（缺省 30 s）→ 帮会检查 →
    回收逆转检查 → 裁决（放行先写 ACCEPTED 事件，写不进零写入）→ 按 player_id 升序逐人写 → 等 10 s 后写后复查（持有归属期间）→ RESULT → 墓碑、释放。
    连续 3 人写失败或号源失效即停；写后复查发现新终结的帮会指令 → DIVERGED_AFTER_WRITE（告警，不自动撤销）。
  - **恢复范围**（`RestoreBuilder`，纯函数）：FULL 把等级、场景、坐标与整份 `player_state` 换成快照内容，只保留现档的 GM 封禁币种、
    物品获取封锁与收件箱账本（处罚与处置状态不是资产；收件箱里已终结的条目不会再投，账本退回去只会让存档落后于收件箱）；SECTIONS 以现档为底换选中的段，段名
    level / position / facing / attribute / vitals / mission / assets。`assets` 不可拆：按描述符取 `PlayerState` 里除 facing / attribute / mission / vitals 与上面两个保留段以外的全部字段
    （货币、背包、宝宝、资产通道账本、战斗结算账本，以及以后新加的段）——账本必须与资产同记录、同一次写；`mission` 必须与 `assets` 同选。
    SECTIONS 选了 `assets` 而两边顶层未知字段不同 → 这名玩家不写（`unknown_sections`）。
  - **写事务**（`RollbackWriter`，每人一个 MySQL 事务）：`selectOwnerForUpdate` 确认仍是我们的 epoch 且未释放 → 读现档与钉住的快照 → 插 PRE_ROLLBACK 安全快照
    （内容 = 被覆盖之前的已落盘状态）→ `PlayerStore.saveStateHeld` 带围栏覆盖写 → 插 TX_ROLLBACK_RESTORE（16）流水（每个变化的币种、每个变化的物品实例一行，关联号 = 作业号）→
    明细 PLANNED → RESTORED。四件事同生共死；MyBatis 与 pbmysql 用 Spring 事务绑定的同一条连接。撤销 = 以明细里的 `preSnapshotId` 再回档一次。
  - **三道资产分歧检查**（内联在 `RollbackJob`，都默认拒绝）：帮会检查（`GuildDivergenceGate`，经 Dubbo 问 game-guild 快照之后已终结为已应用的指令；只认 OK，
    没装配、非 OK、超时、超预算一律 `check_failed`、放行无效）；账本差集（`LedgerDiff`，快照与现档的资产通道账本逐流比较，立即可得）；回收逆转（`recall_source` 里
    快照之后被批量回收用掉的源流水：回档会把收走的东西还回去，而源流水不会再收第二次）。帮会 / 账本的分歧与不可证明可用 `acceptDivergence` 放行，回收逆转用 `acceptRecallReversal`。
  - **整区 / 全服**：目标 = `player.zone_id` 属于这些区的玩家（`idx_player_zone`）；每个区必须是 MAINTENANCE 或 CLOSED，否则 409 `zone_open`；一律 kick；
    任何一人夺不到 → 全部释放、零写入，REJECTED `zone_not_quiescent`；没有快照的玩家只报告（`no_snapshot` / `created_after_target`）；超过 10000 人 422 `plan_too_large`，不自动拆批。
  - **dry-run**（`dryRun=true`，同步 200，只读、不夺权、不要写开关）：给计划、按已落盘现档预演的恢复内容与账本差集；不做帮会检查，整区不校验维护态。
- **批量回收**（`com.game.data.recall`；`POST /admin/recalls`，对应基线 108 的 `BatchRecallItems`；规格 data-ops-spec §5）：
  - **计划冻结**：试跑按获得流水匹配，逐人汇总应收量，回计划摘要 `planDigest`；执行时先等窗口里的流水全部落库（存档 → 发件箱 → Kafka → 表，三段依次核对，不齐 409 `ingest_lagging`），
    再重新匹配，摘要不同就 409 `plan_digest_mismatch`——看过的是哪份计划，执行的就是哪份。
  - **逐人执行**（`RecallJob`，每批 50 人）：夺权、查战斗锁与回档同一套；一人一个事务（`RecallWriter`）：PRE_GM_EDIT 安全快照、带围栏覆盖写、TX_BATCH_RECALL(19) 流水、
    `recall_source`、明细终态一起提交。没处理的人（在线、战斗中、存档读不懂）源流水没用掉，下次还能收；处理过的，即使没收够也算用掉。
  - **缺口**：缺省只报告；`shortfall=debt` 把货币缺口挂成补缴欠款，以后这种币的收入先还它。物品缺口不挂欠款。
  - **与回档互斥**：共用单飞槽，不会同时跑。先收后回档，回档的「回收逆转」检查缺省拒绝；先回档后收，被回档撤销的获得按 `ops_job_player`（`restores_assets`、快照时刻、写回时刻）逐行排除，不会对同一笔扣两次。
- **整区维护前快照**（`ZoneSnapshotService`，`POST /admin/zone-snapshots`）：作业（统一审计与单飞），按区分批（每批 500 人一个事务）拍 PRE_MAINTENANCE 快照；
  不夺权、不踢人、不要写开关。
- **查询**：`GET /admin/ops-jobs?status=&kind=&limit=`、`GET /admin/ops-jobs/{id}`（含事件）、`GET /admin/ops-jobs/{id}/players?after=&limit=`。
- **帮会检查的调用方**（`DubboGuildInternalClient`）：编程式 `IsolatedDubboModule` 引用（同 game-scene / game-guild 的资产通道客户端，`retries = 0`），第一次检查时才建；
  只支持直连 `game.dubbo.guild-url`（为空 = 没装配），nacos 发现未接。写开关打开而缺 `GAME_DUBBO_SECRET` 拒绝启动。
- **配置**（环境变量）：`game.data.ops.enabled`（`GAME_DATA_OPS_ENABLED`）、`claim-wait` 35 s（`GAME_DATA_OPS_CLAIM_WAIT`）、`min-target-age` 5 min（`GAME_DATA_OPS_MIN_TARGET_AGE`）、
  `max-players-per-job` 10000、`job-timeout` 30 min、`heartbeat` 5 s、`stale-after` 60 s；`game.data.rollback.guild.settle` 30 s（`GAME_DATA_ROLLBACK_SETTLE`）、
  `recheck-delay` 10 s（`GAME_DATA_ROLLBACK_RECHECK_DELAY`）、`check-budget` / `recheck-budget` 120 s、`clock-skew-margin` 300 s、`call-timeout` 10 s；
  `game.dubbo.guild-url`（`GAME_DUBBO_GUILD_URL`，缺省 `tri://127.0.0.1:20886`）；`game.data.recall.ingest-slack` 6 min（`GAME_DATA_RECALL_INGEST_SLACK`，要长于 scene 的存盘周期）。
  本机切片脚本打开写开关并调小沉降、复查与回收的等待。
- **回档前查战斗锁**（批次 6.3 落地，`com.game.data.rollback.BattleLockGate`；data-ops-spec §13.3）：夺权挡不住战斗中的玩家——断线保留过后就写回并释放，战斗在 game-battle 继续，
  `reject` 也能夺到战斗锁仍在的离线玩家，`kick` 的顶号通路不看是否在战斗。所以两轮夺权之后、账本差集之前，对全部已夺到的玩家批量读一次 `game:battle:{pid}:lock`
  （game-discovery `BattleLockReader.existsAll`，每块 500 人、全程共用一个截止时刻 `game.data.ops.battle-lock-wait` 5 s）：锁在 → 逐玩家结局 `in_battle`（对应基线回档对战斗中玩家回 1005）；
  读不到 → `battle_lock_unknown`（fail-closed）。两种都不写、无条件（不走 `acceptDivergence`）；单人 / 多人里被挡的人当场释放、其余继续，整区有一人被挡即 `zone_not_quiescent`。
  dry-run 在请求线程上同样读一次并逐人标出。Redis 客户端每次读锁时才取，装配期不连接。它读的是咨询性的读路由，部署约束见 §6。

### 4.6 资产防护：全服产出封禁与获取异常检测

mmorpg：`GainBlockService` 的全服名单是 thread_local 集合、没有任何写入口（生产上不可用）；`AnomalyDetector` 阈值写死、告警发一个
没有消费者的 Kafka topic。Java 版把两者做成能用的：

- **全服产出封禁**（紧急止血：名单上的币种 / 物品所有人都不得再获得）：名单在 Redis Hash `game:gain-block:{currency|item}`（字段 = 币种号 / 物品配置号，值 =
  操作人 / 时刻 / 原因 JSON），全服一份、不分 zone。唯一写者是 game-data 运维接口：`GET /admin/gain-blocks`、
  `PUT /admin/gain-blocks/{currency|item}/{id}?reason=`（幂等）、`DELETE /admin/gain-blocks/{currency|item}/{id}?reason=`（幂等），鉴权同 §4.5，
  改动另记一行 `game.audit.admin`（带原因）。写完发 pub/sub `game:gain-block-changed`（尽力而为）。
  scene 的 `GainBlockSync` 在专用单线程 `scene-gain-block` 上读名单（阻塞 I/O 不上逻辑线程；单线程串行，旧快照盖不过新的），
  不可变快照 `GlobalGainBlocks` 投递到逻辑线程换进 `CurrencyService` 与 `BagService`。触发：启动时同步读一次（读不到拒绝启动；第一份在接受 gate
  链路之前排进逻辑线程）、收到通知就重读（重读期间的多次通知合并成一次）、`game.scene.gain-block-refresh`（缺省 10s）周期兜底
  （通知会丢）。重读失败沿用上次名单，计 `game_scene_gain_block_sync_failures_total`，`game_scene_gain_block_sync_age_seconds`
  随之增长（要告警）。判定顺序同基线 AddCurrency：参数（1005）→ 全服封禁 → 本人封禁（都是 27005）→ 入账；被全服名单拒绝的计
  `game_scene_gain_blocked_total`。game-data 的 Redis 客户端是懒加载的，不挡启动（批次 7.2a 起由发号线程在启动后后台连、连不上每 10 s 重试，§4.5）：Redis 不可用时这三个接口回 503，审计消费不受影响。
  物品被全服名单拒绝回 1005（基线物品口径，与币种的 27005 不同），判在入包规则之前（数量为 0 也回 1005）。
- **获取异常检测**（`GainAnomalyDetector`，只告警、不拦截）：每玩家 × 每币种 / 每物品配置一个滑动窗口（两类分开存；挂在场景内的玩家实例上，不持久化，
  离开 / 换实例即清空），成功加币 / 入包后记一次（量取请求数额）。阈值 `game.scene.anomaly.*`（缺省同基线：600 秒内超过 50 次或累计超过
  100000），可按币种 / 物品配置覆盖（`game.scene.anomaly.currency.<币种>.*`、`.item.<配置号>.*`；物品告警的 currency_type 填 none）；某一维填 0 只关这一维。越线时告警一次（日志 `game.audit.anomaly`
  带玩家号 + `game_scene_gain_anomalies_total{category, currency_type}` 不带玩家号），仍在线外的后续获取不重复告警，某次获取到来时窗口已回到线内（含过期清空）就重新武装。
  累计量饱和于 `Long.MAX_VALUE`（不回绕）。

### 4.7 背包（四个固定包、批量入包、整理、持久化）

mmorpg：`cpp/libs/modules/bag/*`（实例层 / 布局层 / 准入 / 淘汰，规划 → 预留 → 提交）+ `BagService` 编排 + `bag_marshal` 落盘。Java 版：

- **领域对象**（`com.game.scene.player`，只在逻辑线程上读写）：`PlayerBags` 持四个 `Bag`——人物背包（100）、仓库（200）、装备栏（10）、
  临时格（200），编号即协议 / 存档里的 bag_type。`Bag` 是实例（guid → 物品）+ 格子（格子号 → 物品）两层，实例数 ≤ 容量。
  扁平包 first-fit；装备栏按 `Item.equip_kind` ↔ `EquipSlot` 行分桶（同部位的几种配置共享槽位预算，槽号须小于容量），永不淘汰、永不重排；
  临时格满了按（入包序号, guid）淘汰最早的实例，先算到不动点（被挤掉的零头不能再并入）再动手。
- **写入口只有 `BagService`**（`com.game.scene.bag`）：冻结闸（跨节点换图冻结中回 1005，同基线，§8.1）→ 全服物品禁发（1005）→
  `Bag.add` 整批原子（规划 → 一次铸齐号 → 淘汰 → 并堆 → 切新实例；任何失败零写入）→ 每个配置一条入包流水 + 物品获取异常检测，
  每个被淘汰的实例一条销毁流水。战斗中禁止扣减之类的闸放在各玩法入口（基线 D48：结算在战斗标记还挂着时应用）。
  物品 guid 来自全服号源（`LeaseGatedSnowflake`，§9），一批要的号先一次铸齐，铸不出来回 6004。
- **整理**（192）：只允许人物背包与仓库；合并同配置零头、回收空实例（各记一条数量 0 的销毁流水）、按（配置升序、数量降序、入包先后）重铺到 0..n-1；
  已最优（按相邻格比较）时什么都不改、changed=false——狂点整理不刷流水、不触发存盘。回合制战斗在途时 192 回 1005（批次 6.3，闸在 `BagFeature.sortBag`、类型合法之后；`BagService` 本身不判战斗在途）。
- **战斗结算用的两个入口**（批次 6.3，§4.23）：`BagService.removeClamped`（每个配置按实际持有夹紧、扣不满不报错，按格子号升序抽取，每个被抽的实例记一条销毁流水）与
  `mergeOnly`（只合并不重排，同基线 `MergeAndCompact(kMergeOnly)`）。两者都不判战斗在途——结算要在战斗冻结还没摘时写背包。
- **持久化**：`player_state.bag`（`BagState` / `BagItemState`，Java 自有格式），按 (bag_type, 格子) 升序写出（周期存盘按值比对），
  容量只在不是缺省值时才存，各层不认识的字段原样带回。加载分两步：构造玩家实例时只原样收下（构造不能抛），进场景前
  `BagService.initializeOnLoad` 按配表规整——结构性损坏（guid 为 0 / 全 1 或重复、物品数超过容量）抛异常按进场失败处理（fail-closed，
  坏档不会被当成空包存回去），格子问题重新落位，不认识的 bag_type 原样隔离写回。与位置、货币同一份记录、同一次写（围栏写回）。

### 4.8 任务、条件与活动列表

mmorpg：`cpp/libs/modules/{mission,condition}/**` + `PlayerMissionSystem`（接取闸 / 回填 / 领奖）+ `PlayerActivityScheduleSystem` +
`player_feature_snapshot`（列表）。Java 版（`com.game.scene.mission`，只在逻辑线程上调用）：

- **配表视图 `MissionTables`**（不可变）：任务行、条件行、奖励（按基线 BuildRewardItems 合并成物品 → 数量）、活动排期。表快照不变，
  所以基线每次接取都要重算的**静态闸**在加载时一次算好：条件是否有事实来源（击杀 1 / 等级 6 / 完成任务 8，其余类别与有时效的条件 1003）、
  击杀条件有没有打得到的怪（副本 × 怪物表，空列表 = 任何可达怪物）、比较符 / 目标 / 计数方式是否合法（1002 / 1003）。只依赖玩家状态的判定
  留给服务，错误码先后同基线。表是同步来的契约，加载只对用不上的数据告警、不拒绝启动。
- **事实与推进**：事实是 `MissionFact(类别, 参数, 量, 只推进某任务)`（不复用同步来的 proto 类型）。来源：GM 175 成功后的等级事实
  （`AttributeFeature` 的等级连带，推 170 之后、回应答之前，等级没变也发）、接取回填、完成任务事实；击杀事实的入口
  `MissionService.onMonsterKilled` 由回合制战斗结算调用（批次 6.3，§4.23：结算里每只被击败的怪一条事实）。纯规则在 `ConditionRules`（比较符、参数匹配、累计封顶 / 持有覆盖）。
  玩家身上的派生索引（类别 → 关注它的进行中任务、被占用的类型）不持久化，加载时重建、接取 / 完成时维护。
- **完成后的连锁同步执行**：一次操作（接取 / 一条事实）开一个有界工作队列，在本次操作结束前排空：同一条事实按任务号升序扇出，
  本条事实完成的任务按任务号升序处理（腾出类型 → 记完成 → 有奖励置待领、自动领奖的立即领，失败保留待领 →「完成任务 X」事实与后续任务排队）；
  先排空全部事实再逐个走完整接取闸接后续任务（接取失败只记日志）——否则后续任务的接取回填与在途的完成事实会重复计数。
  基线把这三件事塞进事件队列而线上从不派发，Java 按设计意图做（PARITY 记为有意差异）。
- **领奖**：领奖闸只看资格（不看背包空间，同基线），物品经 `BagService` 整批进人物背包，流水原因 `QUEST_REWARD`（TX_QUEST_REWARD = 7，
  extra 带任务号），成功才清待领；失败（满包 6014、发不出号 6004、全服禁发 1005）保留领奖资格。
- **持久化**：`player_state.mission`（`MissionState`：进行中（每格进度、接取时间）/ 已完成 / 待领，都按任务号无符号升序写出），
  不认识的字段原样带回，从没接过任务的不写。存档不校验：格数与表不符的任务永不推进（同基线），表里删掉的任务照样显示（configured=false）、
  不占类型、不再推进。
- **客户端**：`MissionFeature`（193 / 194 / 195 都回完整列表，失败只回 tip）、`ActivityFeature`（190：任务类型 2 的行按排期算状态，
  窗口 `[start, end)` 按 uint64 无符号比较，开放时再跑接取闸决定能否参与）。列表每行都跑只读的接取 / 领奖闸，一次请求只读一次时钟。

### 4.9 放技能（校验链、施法阶段、冷却）

mmorpg：`combat/skill/system/skill.cpp`（ReleaseSkill → CheckSkillPrerequisites → 70 → 前摇定时器）+ 行为 / 战斗状态系统。Java 版（`com.game.scene.skill`，只在逻辑线程上调用）：

- **配表视图 `SkillTables`**：技能行（类型位、目标方式位、能否打断、前摇 / 后摇 / 引导时长换成纳秒、冷却组）、冷却组时长、
  行为互斥表、战斗状态表、技能许可表。表是同步来的契约，加载只告警。
- **运行态 `PlayerSkillState`**（挂在场景内的玩家实例上，不持久化，接管 / 重新进场即清空）：进行中的一次施法（阶段 + 截止时刻）、
  冷却组开始时刻、行为状态、战斗状态（只有实时 buff 会写，两版线上都恒空）。
- **`SkillService.release`**：顺序同基线（技能存在且能用 → 被动与回合制技能 7004 → 目标是别的玩家 7002 → 施法者在回合制战斗中 7004 →
  指定目标的技能没有目标 7001 → 冷却 → 施法阶段 → 技能许可 → 行为互斥 → 战斗状态互斥），
  纯规则在 `SkillRules`。阶段**不起定时器**：截止时刻存在玩家身上，下次放技能时按截止时刻顺次结算（前摇 → 引导 → 后摇，
  每段从上一段的截止时刻起算），阶段进行中时新技能可打断则推 33 并取消旧施法，否则 7000。冷却、后摇、引导都生效
  （C++ 2026-10-14 起也都生效）。70 / 33 发给施法者本人 + 看得见他的人（`SceneWorld.broadcastToSelfAndWatchers`），
  给施法者的顺序 33 → 70 → 84 应答。目标号查无此人时 70 里的 `target_entity` 填 0，不替客户端把这个号广播出去。
- **伤害**：纯公式 `com.game.common.combat.CombatDamageRules`（game-common，实时与回合制共用）已移植。
- **实时技能的命中效果（扣血、挂 buff、死亡、交手登记）有意不接**（2026-12-25 核定，与 C++ 不同）。C++ 这条链是通的，但 2026-12-24 起客户端
  能选的目标只剩自己和 NPC，两版场景里又都没有 NPC，所以 C++ 现在只剩一个看得见的结果：对自己放攻击技能会扣自己的血，扣到 0 以后进不了野外和
  普通副本，要重新登录才回满——场景里没有死亡状态、死亡通知和复活点。治疗技能不回血（实时侧没有治疗公式），职业 buff 挂上也不起作用
  （实时侧不认 10 / 11 / 13 型，带进战斗时比例是 0）。正式客户端没有入口，照搬只会多一条把自己打死的路。
  **什么时候接**：场景里有能打的 NPC，或者开放实时对战。两版一起做，一次做齐，不能只接扣血：
  1. 前摇到点时重判施法者与目标（冻结、换场景、下线、回合战斗中的整招作废），再按「扣血 → 挂 buff」的次序落地（C++ `HandleGeneralSkillSpell`）；
  2. 气血同步、死亡状态与通知、复活；
  3. 交手登记：`CombatEngagementTracker` 的 `onDamage / onHeal / onNpcHostileEngagement` 已写好，接在扣血、回血之后；
  4. buff：叠层、刷新、子项、下线保留在 `PlayerRealtimeBuffs` 里已写好，还缺免疫（8001 只在服务端内部用，C++ 也不发给客户端）、驱散、沉默、
     隐身（视野这边的 `ViewIndex.setStealth` 已写好，缺的是挂上 33 型 buff 时去调）、周期回血、脱战加成、下次普攻；
  5. C++ `docs/design/class-skills.md` §3.4 点名要先补的敌我判定、安全区、对人系数、实时冷却与耗蓝。
- **目标只能是自己**（2026-12-24，C++ `docs/design/class-skills.md` §3.4）：目标是别的玩家一律 7002，不分目标方式与场景——实时施法选得到别的玩家的话，
  改过的客户端能在主城把人打死。C++ 还能对 NPC，Java 场景里没有 NPC 实体，所以合法目标只剩自己；「目标在回合制战斗中」那一支随之删掉。
- **旧占位技能谁都放不了**（同日，§3.3）：`class_id = 0` 且 `battle_model = 0` 的 1～14 号不发、不生效，存着的条目原样携带；宝宝仍认自己种类带的那几个。

### 4.10 当前气血 / 法力与基础复活

- **存储**：`player_state.vitals`（`Vitals{health, mana}`，uint64）。满血满蓝时不写，读回来没有这段就按上限回满——上限没被调高时
  与写出结果一样，改表调高上限后满血玩家读档到新上限（基线保留旧绝对值，PARITY「死亡 / 复活」②）；新号与老存档也走这条；不满时写出。
  二级属性（上限）仍每次加载重算，不落库；成长属性不存：护甲 / 速度同基线每次重算（速度取二级属性），力量 / 抗性 / 暴击用到时由职业表即时算出。
- **加载**（`AttributeService.initializeOnLoad`）：存档值按新上限往下夹（旧上限视为 0，同基线 RescaleCurrent：活着的只夹不补），
  再套纯规则 `PlayerRevive.reviveIfDead`：气血 0（阵亡或没有记录）→ 按上限回满；活着（含残血）不动。
- **写入点**：属性重算（升级补增量、其余按比例），以及回合制战斗结算（批次 6.3，§4.23）：气血、法力取结算终值，各自在派生上限 > 0 时夹到上限，
  再套同一个 `PlayerRevive.reviveIfDead`（只在气血为 0 时回满）；不推 170 / 66（同基线）。备战时气血为 0 的玩家被拒（1006）。
  Java 没有实时伤害（§4.9），也就没有实时死亡状态。

### 4.11 宝宝

mmorpg：`player_pet.cpp`（PetSystem）+ `pet_rules.h` + `player_pet_handler.cpp`。Java 版：

- **领域对象** `com.game.scene.player.PlayerPets`（只在逻辑线程上读写）：实例按获得顺序（号、种类、名字、等级、已分配、资质、
  当前气血法力、获得时间）+ 出战号；存 `player_state.pets`，没有宝宝时整段省略。二级属性与点数总量不落库、不缓存，需要时现算
  （资质 + 已分配 + 等级是唯一真相）。
- **规则** `com.game.scene.pet`：纯规则 `PetRules`（等级跟随主人并受种类上限夹、维度值、二级属性按资质放大、成长率）；
  `PetTables`（Pet / PetRule + 宝宝池 owner_type=1 的维度，按维度号升序——资质槽位按这个顺序对应）；`PetService` 是宝宝的唯一写入口，
  点数总量 / 目标已分配校验 / 自动加点 / 按比例保持气血复用角色的 `AttributeRules`；`PetFeature` 注册 181–189。
- **主人等级连带**：`AttributeFeature` 的等级连带在推 170 之后先让 `PetFeature` 重算全部宝宝并推 184（没有宝宝也推空列表），
  再发任务等级事实，最后回 175 应答（同基线升级事件顺序）。
- **号与随机**：宝宝号用与物品同一个全服号源（§9）；资质随机数只在逻辑线程上用。写闸（`PetService.checkWritable`）：跨节点换图冻结中回 1005（批次 5.2，§8.1），
  回合制战斗在途回 26008（批次 6.3，六个写方法；自动加点 188 只给建议、不过闸）。
- **参战**（批次 6.3，§4.23）：`PetService.buildBattleSnapshot` 给出战宝宝拍快照（没有出战 / 气血 0 / 缺表行的不带；技能先种类后已学、不做可施放过滤，同基线）；
  `applyBattleSettlement` 回写气血法力（按现算上限夹，阵亡回满），有宝宝条目时推一次 184、先于 150。这两条不经写闸——应用结算时战斗冻结还没摘。

### 4.12 通用资产通道（scene 侧）

mmorpg：`asset_op_system.cpp` + `asset_op_ledger.cpp` + `asset_op_auth.cpp`（scene），调用方 go guild / trade。用途：别的服务给**在线**
玩家扣货币、发货币与物品，每条恰好生效一次。Java 版 scene 侧在 `com.game.scene.asset`，调用方帮会经济（4.5，§4.18）已接入、交易随写侧批次：

- **契约**（`game-api` `game.api.AssetOpRequest / AssetOpResponse`，Java 内部自有格式，字段语义与数值同基线）：请求带 (player_id, 流, 流纪元, seq)、
  关联号、流水原因、一包资产、调用方签名；应答是结局 APPLIED（partial）/ REJECTED / RETRY / NOT_HERE / UNKNOWN + 原因 tip + durable。
  调用方只在 APPLIED / REJECTED 且 durable 时终结这条 seq，否则用同一 seq 重查；RETRY / NOT_HERE / UNKNOWN 都没记账、不得终结：RETRY / NOT_HERE 稍后照常重投，UNKNOWN（信封畸形、验签失败、纪元过期、跳号过远、seq 滑出窗口）要告警转人工。
- **账本** `AssetOpLedger`（领域对象，存 `player_state.asset_ledger`，与资产同一份记录、同一次围栏写，不存在「资产落了账本没落」）：
  每条流 1024 位窗口（seen / applied 两组位）+ 拒绝原因环 + 部分发放名单，规则逐条同基线；加载时校验，不自洽就原样保留并让该玩家
  的通道 fail-closed（RETRY 27005），绝不把坏账本当空账本（那会把已应用的 seq 重新看成未见、二次扣款）。
- **验签** `AssetOpAuth`：每个调用方一把密钥、独占两条流（guild：1 / 2，trade：3 / 4；SYSTEM_CREDIT 没有合法调用方），密钥只从环境变量
  `GAME_ASSET_OP_SECRET_GUILD / _TRADE` 注入；规范串格式与基线逐字节相同。
- **流程** `AssetOpService.handle`（逻辑线程）：信封 / 流方向 / 流水原因白名单 → 验签 → 找人 → 账本损坏 → 分类（已见只读答复；滑出窗口 /
  跳号 / 旧纪元回 UNKNOWN 0 不猜结局；已见的 seq 在跨节点换图冻结中照常只读答复，但不触发补存）→ 归属围栏（owner_epoch 为 0，
  或玩家处于跨节点换图的冻结中，回 RETRY 27003，什么都不记——含中止占位；选目标中照常处理，§8.1）→ 中止占位 → 回合制战斗在途（批次 6.3，§4.23：扣款 / 发放回 RETRY 27002、不记账，
  调用方稍后重投；27003 优先，中止占位照常放行）→ 包内容（确定性失败记 REJECTED 27004）
  → 扣款（余额不足记 REJECTED 27000）/ 发放（货币预检 → 物品整批 → 货币）。闸只在这一层，不下沉到 `CurrencyService` / `BagService`。
- **durable**：只看最近一次确认落库的快照（`ScenePlayer.persistedState()`）里有没有这条结局，不另建水位；记账后立刻
  `SceneWorld.requestSave`，不在调用里等落盘；已见未 durable 的重查 500 ms 内至多补存一次（限频时刻挂在账本实例上，不持久化）。
- **入口** `AssetOpEndpoint`：任意线程调用，投递到逻辑线程、future 带回结局。
- **跨进程传输**（批次 4.5）：scene 在 `game.scene.asset-rpc-port`（缺省 21100）上以独立的 Dubbo 模块导出 `SceneAssetOpService`
  （debit / abortDebit / credit，group `scene-asset`，Triple，不注册、调用方按节点直连，`retries=0`），请求交逻辑线程处理、应答在
  `scene-asset-reply` 执行器上完成，在途上限 `game.scene.asset-op-max-inflight`（缺省 256，超出即回过载）；导出先于目录条目带上
  rpc_host / rpc_port，停服时先摘目录、写回玩家再撤导出。两层鉴权：请求体 HMAC（规范串的唯一出处是 game-api `AssetOpSignatures`）+
  Dubbo 调用方 MAC（`GAME_DUBBO_SECRET`，game-scene 从此必填）。调用方按 `game:location` 定位（只认 `o`；`l` / `x` / 缺失 → 本地 NOT_HERE）
  再查 scene 目录拿 rpc 地址（`SceneAssetLocator`）。已落盘账本的只读分类器在 game-player-store（`PersistedAssetLedger`），调用方离线读用它。
- **同一端口上的第二个服务**（批次 6.3，§4.23）：导出类改名 `com.game.scene.rpc.SceneRpcServer`——一个 `IsolatedDubboModule`、一个 `ProtocolConfig`、两个 `ServiceConfig`：
  资产通道 `SceneAssetOpService`（group `scene-asset`）与回合制战斗入口 `SceneBattleService`（group `scene-battle`，备战 / 取消 / 确认 / 结算四个方法），
  都是 `register = false`、调用方按节点目录直连、`retries = 0`。两个服务各有自己的在途上限（`asset-op-max-inflight` / `battle-rpc-max-inflight`，缺省都是 256），
  共用回写执行器 `scene-asset-reply`；任一个导出失败就把已导出的撤掉、整体失败。启停顺序不变（导出成功后才写目录；停服先摘目录、写回玩家、再撤导出）。
  配置键、Dubbo 应用名与回写执行器名都没改，运维配置与指标序列不变。
- **同一端口后来又加的服务**：收件箱提醒 `SceneInboxService`（group `scene-inbox`）、队伍提醒 `SceneTeamService`（`scene-team`）、托管角色落点
  `SceneHostedPlacementService`（`scene-hosted`）、后台对在线玩家的操作 `SceneGmCommandService`（`scene-gm`，只在 dev / test 运行模式执行，
  密钥 `MMORPG_GM_PLAYER_COMMAND_SECRET`，不配一律拒；流程见 [gm-admin.md](gm-admin.md)）。导出方式与上面两个相同。
- **接管守卫**（`SceneWorld` 进场）：本节点接管失去归属的旧实例时，库里仍是旧实例最近一次落库的样子才沿用旧内存，否则以库为准——
  别的节点期间写过库（含已回报 durable 的资产结局）时，沿用旧内存会把它们盖掉。
- **补缴欠款**（`Wallet.Debt`，休眠：没有挂欠款的入口，同基线）：加币时未冻结、未过期的欠款先抵 min(收入, 剩余)，还清即删；
  流水先记 +收入、再记 −抵扣（TX_DEFERRED_CLAWBACK），共用关联号、前后余额首尾相接。

### 4.13 好友服务（game-friend）

mmorpg：`go/friend`（go-zero gRPC，经 client_rpc_router 转发）。Java 版是独立进程 game-friend，规格与逐条出处见
[docs/porting/friend-spec.md](../porting/friend-spec.md)：

- **路由**：gate 按消息号所属服务 `ClientPlayerFriend` 经 Dubbo group `friend` 调 `ClientMessageService.handle`
  （`@DubboReference` 对 `handle` 显式 `retries = 0`：写路径不幂等）。gate 给每个后端域一条**按会话的在途队列**：
  同一会话的好友请求之间仍串行（写后读读到新值），但不占 login / scene 的在途位——好友最坏 5 s 的调用不会让移动等消息排满
  `max-pending-requests` 而断线（mmorpg 的 C++ gate 路由模式本来就不按会话串行）。
  〔2026-10-14 更正:按域各一条队列已改为 login 以外全部后端共用一条**会话后端 lane**(`ClientSession.backendQueue`),
  跨域同样按到达顺序逐条发出;仍不占 login / scene 的在途位。理由与 C++ 侧的对应改动见 mmorpg
  `docs/design/client-request-ordering.md`(O3,§10),对账见 PARITY「客户端请求按会话保序」行。〕
  〔2026-10-16 更正:后端调用以**结果未知**的错误结束(future 异常完成:断连、流重置、提供方重启,请求可能已到后端、handler 可能还在跑)时,
  回执照常立即给带 id 的信封 1003,但 lane 等到「发出 + 调用超时 5 s」(`ClientDispatcher.BACKEND_RESULT_UNKNOWN_HOLD_NANOS`,与
  `dubbo.consumer.timeout` 同值)才放行下一条,与超时路径一致;代理当场抛异常(「No provider available」,请求没发出)不等。断线撤销该定时器。〕
- **准入**（`FriendDispatcher`，按消息号）：10 个 C2S 方法放行；上行 235（`NotifyFriendEvent` 是服务端推送）与会话还没绑定玩家
  （`player_id = 0`）回信封 1003（基线是会话拦截器拒绝、路由服翻成信封 1003）；请求体解析失败回信封 1003；工作队列满 / 处理器异常回
  in-band 1003。「我」只取会话里的 `player_id`，入口挡住目标为 0 / 自己（否则落到存储层的非法玩家对、变成 1003 假告警）。
- **线程**：Dubbo 线程只投递；处理在 `friend-worker` 有界池上（阻塞 JDBC、限时等 Redis 结果），每个请求以受理时刻 + 3.5 s 为截止
  （须先于 gate 的 5 s Dubbo 超时：否则客户端看到失败而写已落库，重试撞「已申请」）。截止时刻一路传到 JDBC：每条语句的查询超时取剩余预算，
  预算用完不再发语句、不再重试，守卫事务提交前再查一次（过了就回滚）。gate 给后端队列里的请求带<b>入队时</b>的会话身份快照
  （排队期间离开游戏 / 换角色进游戏，不会把排着的好友请求算到新角色头上）。
- **存储**（`JdbcFriendStore`，四张表 `friend` / `friend_request` / `friend_capacity` / `friend_block` 由 Java 自有的
  `game/friend/friend_tables.proto` 经 game-pbmysql 建，形状同 mmorpg `friend_table.proto`，**没有唯一键**）：连接池会话级 READ COMMITTED；
  Add / Accept / Remove / Block 共用「守卫事务」——事务外按玩家号升序补容量行（权威边数 COUNT + ODKU，1213 整对重跑 ≤ 3 遍）→ RC 事务里
  第一把锁是升序的容量行 `FOR UPDATE`（缺行回滚重补 ≤ 3 遍，用尽 fail-closed）→ 之后只用完整主键的等值点查 / 点更新 → 业务拒绝回滚。
  这让同一对玩家的写路径两两互斥、跨玩家对不成环（测试钉住 16 并发的各类交错不出 1213、四条不变量成立）。
- **列表不缓存**：好友列表、入站申请、黑名单每次在核过角色身份的短事务里按索引读库（带 LIMIT），读库失败回 1003。
- **落地摘要**：写操作提交之后、推送之前，给「拉取结果会变的人」递增摘要的好友 1 / 申请 2 / 黑名单 3 号域（共用写者
  `com.game.discovery.presence.PlayerSyncDigestWriter`，客户端落地时只拉变了的域）。操作者本人也算；对被动方只按事务里报告的实际效果递增，
  否则拿任意编号反复拉黑，就能给任意编号造键。递增失败不影响应答，只记 WARN 与 `player_sync_bump_total{result="error"}`。
- **角色身份**：每个入口在事务的第一把锁里核会话的原账号与归属修订；自己或对方冻结、换主、已删角，九个关系入口都回 1006（业务拒绝，不算故障），推荐与在线目录回 1003。
- **删角清理**（内部接口 `purgeRemovedRole`，game-login 的注销执行器分批调）：确认 `player` 行已经不在，才删他在 `friend`、`friend_request`、
  `friend_block`、`friend_capacity` 里两侧的行；删好友边与给对方好友数减一在同一个事务，容量行按玩家号升序锁。一批满了就提交并回「还有剩」。
- **批量关系校验**（内部接口 `batchCheckSocialRelations`，匹配与[场景赠礼](friend-gift.md)调）：每侧 1–5 人；任一方向有拉黑即 `has_block`；
  给了最短时长时，两个方向的好友边都满时长才算 `all_are_friends`；角色不在就不是好友。
- **在线与资料**：好友在线态每次现取 `game:presence`（严格批量读：有一个条目读失败或损坏整体回 1003，「在线状态未知」不能当离线），
  `last_active_ms` 用 `online_since_ms`；展示资料（名字 / 等级 / 职业 / 性别 / 外观 / home zone）批量读 `game.player`（每批 64，
  失败只记日志、照常返回）。
- **推送**：只有发申请（推给对方 REQUEST_RECEIVED）与同意（推给原申请人 REQUEST_ACCEPTED），经 `PlayerPushes`（§4.3），
  至多一次、fire-and-forget；拒绝 / 删除 / 拉黑不推（不暴露拒绝方在线、被拉黑者不该知道）。
- **配额**：每人每分钟 10 次发申请（INCR + EXPIRE 一段 Lua，固定窗口）；Redis 出错放行（防刷不是防作弊，硬上限都在 MySQL 里）。
- **推荐**（RecommendFriends，`RecommendService`）：普通推荐两级——好友的好友（共同好友数降序、同数随机）→ 随机锚点兜底
  （在 friend 表真实的 MIN / MAX 之间取锚点，只看锚点起 1024 个去重玩家的窗口，不回绕）；两条 SQL 逐字照搬基线（`STRAIGHT_JOIN`、
  按方向拆开的 NOT EXISTS、`SEMIJOIN(FIRSTMATCH)` + `FORCE INDEX (PRIMARY)`），扫描量与全服 pending 数、「拉黑我的人数」无关；
  任一级出错回 1003、不做部分降级；在线态读不到就当离线。exclude 超过 64 条回 1005（不截断）。
- **在线目录**（`online_only`）：在一段只读 Lua 里 `SCAN game:presence:* COUNT 64`，每页至多 4 轮、单批 ≤ 1024 个键、键按字典序，
  游标 `v1:<scan>:<offset>`；条目存在、能解码、玩家号一致就算在线，资料与 home zone 取 player 表（名字为空、职业为 0、与调用者 home zone
  不同的不列）；每人每分钟 60 页（故障时拒绝）；先校验游标与 query 再计额度。不排除好友与拉黑关系（同基线）。
- **清理**（`FriendSweep`，缺省 `report_only` 只数不删）：终态好友申请（过保留期、`status IN (2,3)`）与零好友容量行，候选普通读后
  逐行按主键自动提交删（WHERE 复核条件），存在 `updated_ms = 0` 的终态行时只数不删；首轮随机抖动、固定延迟不叠轮、单轮预算 min(间隔, 30 s)。

### 4.14 聊天服务（game-chat）

mmorpg：`go/chat`（`internal/authority`、`internal/svc`、`etc/chat.yaml`）。Java 版是独立进程 game-chat（Dubbo group `chat`，端口 20884），gate 经同一套按会话的后端队列转发。
SQL 是唯一真相，与玩家归属在同一个 TiDB 域；Redis 只用来把世界消息与撤回通知发给在线玩家，丢了不影响发言和拉历史。2026-12-25 起旧的 Redis 列表实现已删（源码待编译、真库验证）。

- **表**（`game-chat/src/main/resources/db/chat-authority.sql`，由 `--migrate` 或 compose 装载，常驻进程只核对、不建表）：原件 `chat_send_authority`（主键 `(player_id, request_id)`）、
  撤回、举报、刷屏记录、新号私聊对象、平台补审的待办 / 认领 / 结局，另有策略原件 `chat_policy`。前 8 张表都有 `accepted_at`，由 TiDB 按 30 天到期删除
  （属性写在 `/*T![ttl] … */` 里，MySQL 与 H2 当普通注释），应用不删行。30 天是滥用举证要的期限，角色注销不提前清（`real-name-deletion-and-role-fence.md`）。
  `require-tidb` 为真时启动逐表核对到期删除开着没有：没开或读不到打 ERROR、不拒启。可见时长 `history-ttl` 最多配到 29 天，不会拉到已经被删的一段。
- **启动核对**：所有副本的内容规则、限速、历史、预算、词表与反刷屏参数拼成策略原件（`chat-sql-v3`）比对，不一致拒启；缺表、缺主键 / 索引、缺列拒启。
- **发言**（61）：
  1. 纯校验：会话 → 消息 → 频道 → 内容 ≤ 512 字节且去首尾空白后非空 → request_id ≤ 64 字节。发言人取会话，时刻由数据库盖，调用方带来的外观字段一律不进原件。
  2. 读发言人档案（等级、建号时刻、聊天气泡与分享卡底纹；`player` + `account` + `player_state` 一次查出，每副本按角色缓存 30 秒）。读不到就拒，不当成「没有限制」。
     等级读的是存盘后的值，所以升级要等一次存盘加最多 30 秒缓存才算数。世界频道不满 5 级回 18002，不送检。
  3. 内容审核（`ContentGuardService`，独立有界池）：打码的存打码文，拒的按类别回码，审核不可用回 `kChatContentCheckUnavailable`。没接审核时用本地词表打码（生产模式拒启）。
  4. 一个事务：按 meta → route → 发言人锁行核会话 → 同号收据重放 → 每秒 5 条 → 世界冷却 5 秒与反刷屏，或新号每日私聊人数 → 落原件 → 要补审的登记待办。
     被拒的不留收据，下个窗口同号可以再发；同号换内容、换账号或换归属修订一律拒。重放先于一切限制，只返回原来的决定。
  5. 提交之后世界消息才向在线玩家广播（`game:chat:world` 主题），并作废本副本的历史快照。
- **反刷屏**：正文归一化（全角折半角、去空白与标点、转小写）后 4 字以上才算。60 秒内同一个人发到第 3 次拒；另外已有 2 个人发过同样的 10 字以上内容时，第三个人拒。
  建号不满 24 小时的，每天最多私聊 10 个不同的人。
- **拉取**（28）：私聊在事务里核会话，按 `(stream_key, state, accepted_ms, player_id, request_id)` 索引倒序取最近 N 条（0 取 20，上限 50）。世界频道按发送者分 8 段流键写，
  读时每段各取 N 条、滤掉已撤回的再合并；每副本留一份 500 毫秒的近窗快照，过期后同时到来的拉取合并成一次重读。命中快照时不核会话归属（内容人人可见，身份仍来自网关绑定的会话）。
  最新一条离现在、或相邻两条之间隔满 7 天，就到此为止：过期的旧窗口不会被一条新消息带回来。
- **平台补审**：外部平台没及时答复的世界消息先放行，待办与消息同一个事务。每秒一轮，认领按行抢（租期 20 秒），一条最多送 3 次；判违规就撤回并广播 435。
  等重试的不占名额，挡不住后来的。积压时长看 `game.chat.world.platform.recheck.lag.seconds`，超过 3 分钟告警 `ChatPlatformRecheckLagging`。
- **举报**（433）只追加写。**撤回**（434）只追加写，不改原件；对内入口是 `ChatInternalService.retractWorldChat`（运营后台与补审都走它背后的同一个方法），首条新增才广播。
  **系统播报**经 `ChatInternalService.publishSystemWorldNotice`，按播报号去重后进世界历史。
- **错误语义同基线**：业务结果全部 in-band（tip 不带参数）；队伍 / 系统 / 未指定频道 1006；库故障 1003。

### 4.15 按方法热关停（运维止血阀）

mmorpg：`go/shared/killswitch`（etcd `/mmorpg/killswitch/<规则键>`，各 Go 服务的 gRPC 拦截器）。Java 版：

- **规则源**：Redis 哈希 `game:killswitch`（字段 = 规则键，值 = 规则），经 game-data 运维接口 `GET / PUT / DELETE /admin/killswitch` 读写（带令牌、进审计日志）。
  gate 与每个「提供内部接口、又连着 Redis」的服务都打开 `game.killswitch.enabled`（scene / battle / login / scene-manager / friend / chat / team / guild / trade / match / mail /
  inbox / content-guard；`KillSwitchCoverageTest` 按源码与配置核对），每秒全量读一次（`RedisKillSwitchSync`），
  整份替换进程内快照（`com.game.common.killswitch.KillSwitch`，原子引用，热路径只读）。排行 / 支付 / 商城不连 Redis，没处读规则：它们的客户端方法在 gate 上按全局规则关，
  要关内部方法只能停进程。字段名经 `KillSwitch.normalizePattern`
  去首尾空白与开头的斜杠（读规则、运维接口写 / 删都用它；几个原始字段规范化后同名时规范形字段胜出、记 ERROR；DELETE 把同名的原始字段全删）；
  值同基线：空 = 放行，JSON `{"deny":bool,"reason":"…","code":0–16}`（顶层值之后还有内容算写坏），或 true / 1 / on / deny / yes 与
  false / 0 / off / no / allow；写坏的值整条忽略、打 ERROR。
- **失联**：读失败保留上一份快照；距上次成功同步超过 `game.killswitch.stale-after`（缺省 60 s）整份作废、全放行（同基线 fail-open：止血阀不能变成停服开关）。
- **匹配**（同基线顺序，首个命中即定）：`pkg.Service/Method` → `Service/Method` → `pkg.Service/*` → `Service/*` → `*`；精确规则写 `deny=false` 可以把自己从通配里豁免。
- **受保护方法**（`KillSwitch.DEFAULT_PROTECTED_METHODS`，同基线 rpc-kill-switch.md §8）：会话与资源收尾、在途补偿与回执只认精确到方法的规则，`*`、`服务/*`、`feature/*` 关不掉。
  名单按全名匹配，写错一个字就等于没保护，`KillSwitchProviderFilterTest` 核对每个名字都真实存在（2026-12-25 之前有 9 个名字是仓库里没有的）。
- **节点级规则**：看的是处理这个请求的进程自己的身份——gate 只按 gate 判，scene 只按 scene 判。`type/<节点类型>/<目标>` 按 Spring 应用名认自己；
  `instance/<实例 UUID>/<目标>` 认占节点号时用的那个 UUID（`NodeIdLease` 占到号就调 `KillSwitch.registerProcessInstance`，早于开关装配也不丢；它同时写在租约与节点目录里，
  网关后台按它核对是否在线）。chat / mail / inbox / content-guard 不占节点号：后台收它们的类型规则，单实例规则直接拒绝（400），免得写成功了谁也不停；
  真要单停一个副本就停那个进程，或者给它配 `game.killswitch.instance-id` 后手工写规则。
- **四处检查**：
  - gate 按客户端方法查（`/friendpb.ClientPlayerFriend/AddFriend` 这种全名，由消息号路由表带出），位置在体积 / 限频 / GM 闸之后、转发之前，
    对 login / scene / friend / chat 全部客户端方法生效；命中回信封 1003、不计非法包、结果计 `killed`。
  - Dubbo 提供方过滤器（`KillSwitchProviderFilter`，在鉴权之前）按本仓库接口方法查（`com.game.api.SceneDirectoryService/assign`、
    `AccountLoginService/*`，方法名区分大小写），命中抛 `RpcException(FORBIDDEN)`、不进业务。gate 转发客户端消息的 `ClientMessageService.handle` 不按它自己的名字查
    （否则全局 `*` 会把已精确豁免的客户端方法再拦下来），按里面那条客户端方法、以本进程的身份再查一次，点名某类服务或某个实例的规则在这里生效。
  - scene 派发前按客户端方法查（`ClientRequestHandler`，2026-12-25 起，同基线 `scene_handler.cpp` 的内层判定）：客户端消息走场景链路、不经 Dubbo，点名场景类型或某个场景实例的
    规则只有这里认。排在冻结闸与战斗闸之后、现读与处理器之前；命中回应答内 `error_message{1003}`，应答是 `Empty` 的不回。运维主动关的不算服务端故障，不计 `rpc_inband_fault_total`。
  - battle 直连面按客户端方法查（`/BattleClientPlayer/SubmitBattleAction`，2026-12-25 起，同基线 rpc-kill-switch.md §7）：在体积 / 限频 / 白名单之后、解析请求体之前，
    命中回信封 1003、不计非法包、结果计 `killed`。gate 上的战斗号排在热关停之前就被拒，关战斗方法靠的是这一处。
- **指标**：`game_killswitch_rules`、`game_killswitch_sync_failures_total`、`game_killswitch_blocked_total{method}`（方法名来自路由表 / 接口定义，有界）。

### 4.16 组队服务（game-team）与场景跟随

mmorpg：`go/match/internal/team`（与匹配同进程）+ C++ scene `player_team`。Java 版是独立进程 game-team（Dubbo group `team`，端口 20885，
管理端口 18109），gate 经同一套按会话的后端队列转发 `ClientPlayerTeam` 的全部请求（`handle` 不重试）。规格与逐条出处见
`docs/porting/team-spec.md`：

- **数据在全局库（TiDB）**，七张表由 `TeamTables` 登记：队伍原件 `team_authority`（版本只增、解散留墓碑、`idle_expires_ms` 是闲置到期时刻）、
  每个角色唯一的归属 `team_member_authority`（成员关系版本 `epoch` 只增）、邀请与申请的索引、请求回执 `team_action`、整队开战原件
  `team_launch` 与占用 `team_launch_role`。scene 读归属经 `TeamMembershipReader` 直接读库。
  早先的 Redis 四类键与七段 Lua 已删（2026-12-25），用例改在内存数据库上跑同一套 SQL。
- **读 → 纯规则 → 按版本写**：`SqlTeamAuthority.mutate` 事务外预读（队伍 + 参与者名单）→ 事务里先按玩家号升序锁全部参与角色、核发起者会话，
  再锁队伍 → 版本或名单变了退回事务外重来（累计 3 次回 4029）→ `TeamRules`（纯函数，不读墙钟）→ 提交；请求回执写在同一个事务里，提交成功才有应答。
- **唯一时钟源是库时钟**：记录里的时间、过期、视图的 `server_time_ms` 都取它；客户端按 `(membership_epoch, version)` 排序视图。
- **合过服的两个区算同一个区**：记录里存原始区，同区判定与给客户端的 `zone_id` 按合服映射解析（§7「不停服合服的读侧」、team-spec §6.7）。
- **后台清扫**（`TeamMaintenance`）：闲置满 24 小时的队伍解散并通知全员，请求回执与办完的开战原件满 30 天删；各副本按 64 片分工，见
  `docs/porting/team-spec.md` 文首「闲置解散与回执清理」。
- **在线四态**：`game:presence` 在 → ONLINE；否则 `game:location` 的状态 `o` / `l`（重连租约）→ PRESENT；没有位置或 `x` → ABSENT；
  读失败 / 损坏 → UNKNOWN（逐成员 fail-closed）。只有 ABSENT 触发惰性转让队长（30 s 重连宽限内不转）。
- **展示资料与 home zone** 读 `game.player`（`PlayerProfiles`，好友共用）；team_id 由全服雪花租约（`NodeTypes.TEAM`）发。
- **推送**经 `PlayerPushes`：213 队伍快照（每个收件人一份视图：epoch 是收件人自己的、申请 / 邀请列表只给队长）、215 邀请、203 事件；
  调用者本人不收自己这次提交的快照（以回包为准）；推送在 `team-push` 执行器上按落盘顺序串行，整批预算 3 s，至多一次。
- **落地摘要**：提交之后、推送之前递增队伍 4 / 收到的邀请 5 号域（`TeamPushes.syncDigestTargets`，写者与好友共用）。队伍给新旧成员全集
  加调用者（他的回包可能在断线时丢）；邀请给新发、刷新、撤销、拒绝、接受、被挤掉的被邀请人。纯按时过期的清理不递增，客户端按
  `expire_at_ms` 自己算；开战结果等后台提交没有调用者。
- **错误语义同基线**：业务结果全部 in-band（team 段 tip，parameters 只放十进制玩家号）；会话没绑定玩家回 in-band 4001（不是信封 1003：
  客户端遇到信封错误会停用本连接的组队）；依赖故障 / 过载回 in-band 4030；请求体解析失败回信封 1003。整队开战（211）在 4.3 恒回 4027
  （没有副本开放组队）；批次 6.4 已换成真实端口，见下一条。
- **整队开战（211；team-spec §5.5，match-spec §7.3–§7.6）**：game-team 持有开战锁与编排，预检、建票、开局交给 game-match（§4.24）。`TeamBattlePort`（实现 `MatchTeamBattle`，
  引用装配在 `TeamDubboConfiguration`：group `match`、`retries = 0`、直连 `game.dubbo.match-url`）对应 `MatchTeamService`。流程：先按（发起人，请求号）找落库的开战原件，有就沿原件接着办（见「同号重放」）→
  队长与锁检查（4018 / 4023）→ `checkTeamMatch`（副本人数 4027 / 4028 与逐成员预检 4024 / 4025 / 4026 合成一次调用；非 0 结果带本轮读到的同源视图；应答里带开战锁时长）→
  一个事务里提交开战锁、开战原件 `team_launch` 与各人的占用 `team_launch_role`（版本变了整轮重来，至多 3 轮、耗尽 4029）→ `createTeamTickets`（票号由请求号推出，重放不变）→
  回 STARTING 视图、其余成员收 MATCH_STARTED（人数不满的对战进排队池，全员再收 MATCH_QUEUED）→ `runTeamGather`（长挂的异步 RPC，调用级超时 = 开战锁时长，不占工作线程）→
  结束后在有界执行器 `team-match-end`（`game.team.match-end-threads` 4、`match-end-queue-capacity` 1024）上清锁，全员收 MATCH_ENDED / MATCH_FAILED / MATCH_QUEUE_CANCELED。
  前几个方法在 `team-worker` 上阻塞，每跳超时 = min(3 s, 剩余请求预算)，同一个值经附件 `game-budget-ms` 下传；应答枚举首值 `UNSPECIFIED`，与传输失败同样处理。
  4025 只由 game-match 的预检读战斗锁给出，game-team 不另读（另读会改变「谁先被报出来」）。
  - **论剑赛季在结算就当场拒绝**：加锁的事务里读最新一季，不在进行中或已过截止回 16034，锁与原件都不写；否则成局要等新赛季，队伍会一直锁着。一季都还没有时放行（第一季由第一局成局时建）。
  - **清锁只认匹配落库的终局**：清锁事务里核对 `match_global_direct_intent` / `match_global_formation` / `match_global_queue_unit`，没有终局就一个字不写。锁没有自然过期。
    建票没得到确认、gather 的应答丢了、进程半路退出都是同一种处理：同步请求回 4030，锁与原件留着，**不退票**；由客户端同号重试，或后台 `TeamLaunchRecovery`（每秒一轮，按 64 片分工，重放还没办完的原件）接着办。
  - **同号重放**：匹配还没认下的再建一次票（同一批票号）；已成局或在排队的只回现状并带上意图；有终局的清锁、回结果；没成局就关掉的回 4029 带意图；原件属于角色过户前主人的回参数无效带意图（state 6）。
  - 指标 `game_team_matches_total`：同步拒绝按 tip 计；已受理的在清锁那次提交时按结局计，一局恰好一次，不管是谁清的。
- **内部接口**（`TeamInternalService`，不进客户端白名单）：注销删角后的清理（game-login 调）；一次读一批玩家此刻各自的队伍（game-guild 定帮战名单用，
  只读归属与队伍两张表，读不出来以异常完成，不回空结果）。
- **场景跟随**（game-scene `TeamFollowService`）：玩家进场 / 换场景之后，在逻辑线程外读一次成员关系（一次 SQL 快照：成员行 + 队伍投影），
  回到逻辑线程处理——不是队长且队长在本节点另一个场景实例 → 同步 `switchScene` 到队长所在实例；队长自己进场 → 对本节点其他成员各检查一次
  （只跟随、不再扇出）。跨节点 / 跨 zone 不跟随（同基线）；自己有在途的跨节点换图（选目标中或冻结中）时不跟随（`switching`，§8.1；经 `SceneWorld.switchInFlight` 判，
  过期的选目标槽当场作废、不再挡）。不发、不收 scene 刷新事件（scene 不缓存 TeamId，进场时现读）。
  **战斗守卫**（批次 6.3，§4.23）：读成员关系的同时并行发一条战斗锁的 EXISTS，两个结果一起回到逻辑线程；自己有战斗冻结（`in_battle`）、锁存在或读锁失败
  （`battle_lock`，fail-closed）都不跟随。冻结解除后由 `onBattleFreezeCleared` 补一次检查（只跟随、不扇出）：取消备战 / reaper 判废删掉锁之后，以及销账放掉锁之后；
  删锁 / 销账的结局回来时发起它的实例已经换掉（同 epoch 重进）的，只要锁确实是这一次删掉 / 放掉的，就补给现任实例（它没有战斗冻结时）。
- **队伍视图的 `in_battle`**（批次 6.3，收掉 team-spec D10）：`TeamDisplay` 对一次视图构建的全体成员、申请人、被邀请人、邀请人批量读战斗锁（`BattleLockReader.existsAll`，
  每人一条 EXISTS 并发发出，与在线读共用请求预算）。锁存在即为 true——备战中、战斗中、已结算待销账都算；任何一条读失败、超时、被中断，整批按 false，只记一行 WARN，
  不让 RPC 失败（同基线「MGET 失败 → 全 false」）。锁是 Hash：对它 `MGET` 回 nil 而不报错，照搬基线的 MGET 写法会让 `in_battle` 静默恒为 false，所以读者一律经 `BattleLockReader`。

### 4.17 帮会核心（game-guild）

mmorpg：`go/guild`。Java 版是独立进程 game-guild（Dubbo group `guild`，端口 20886，管理端口 18110），gate 把 `guildpb.GuildService` 的
全部 45 个方法经按会话的后端队列转过来（`handle` 不重试）。核心部分的规格与逐条出处见 `docs/porting/guild-spec.md`：

- **权威数据在 MySQL**（`game` 库；核心四张表 `guild` / `guild_player_state` / `guild_member` / `guild_application`，经济、活动、帮战、恩怨墙各有自己的表，Java 自有
  `game/guild/guild_tables.proto` 经 game-pbmysql 建表，DDL 与 Go proto2mysql 逐字节相同），业务 SQL 手写；连接会话级 RC、
  `innodb_lock_wait_timeout=1`、`useAffectedRows=true`。所有写走同一个事务基座 `GuildTx`：原始 JDBC 事务、按固定锁序（G → S → M → A，
  同表内按无符号 id 升序）`FOR UPDATE`，授权一律对锁住的行判；1213 整体重跑 ≤ 3 次、1205 / 子预算（1500 ms，解散 2500 ms）用完 /
  COMMIT 结果不明都归一为写冲突 14021；建帮与申请的「全局插入守卫」靠 `guild_player_state` 行与哨兵行 0。
- **Redis 只做缓存与排行**：帮会快照与玩家→帮会映射是版本化 cache-aside（代次 = UUID + Redis TIME，回填遇代次不符即放弃，按键单飞），
  提交之后先失效（失败的键后台按 100 / 400 / 1600 ms 重试）再推送；授权从不看缓存。排行 ZSET（各最终区 + 全服 + 区索引）
  是 MySQL `score` 列的读副本，玩家看到的就是它：写按 `score_version` 条件更新、解散立 24 h 墓碑，启动时按版本合并重建，合服后每 10 s 折叠一次旧区榜
  （`docs/porting/guild-spec.md` §5.9）。
- **前置顺序同基线**：会话 → 归属区（`player.zone_id`）→ 业务前置 → 事务；请求体里的 player_id / zone_id 一律忽略。
- **错误语义**：业务拒绝 in-band（帮会段 tip，parameters 是基线的英文原因串）；依赖故障 / 处理器异常回**信封 1003**（同基线：客户端随之隔离帮会模块）；
  过载（工作队列满、排队超预算）回 in-band 14021「帮会操作繁忙」（客户端遇到任何信封错误会停用帮会直到重登，暂时过载不能用信封）；
  上行 8（UpdateGuildScore）/ 220 / 494 回信封 1003。其余 42 个方法都有处理器，少接一个启动就失败。
- **推送 220**（`GuildChangedS2C{kind, guild_id, actor, target}`）经 `PlayerPushes`，失效缓存之后发，失败不影响回包；
  申请入帮通知帮主有 60 s 冷却（`SET NX`）。guild_id 由全服雪花租约（`NodeTypes.GUILD`）发，失败回 in-band 14008。
- **帮战、历练与恢复**：一局怎么结、战报处理不了怎么办、哪些后台在接断掉的活、旧行留多久，见 [guild-settlement-and-recovery.md](guild-settlement-and-recovery.md)。

### 4.18 帮会经济（捐献 / 升级 / 商店）与资产指令投递

mmorpg：`go/guild` 的 economy_* / asset_store + `go/shared/assetop`。规格与逐条出处见 `docs/porting/guild-economy-spec.md`：

- **资产指令账本在帮会库**（`game` 追加三张表：`guild_player_op_seq` 每人每流的下一个 seq、`guild_asset_op` 指令行（发件箱 + 结局）、
  `guild_daily_counter` 每日 / 每周用量，表定义同样在 `guild_tables.proto` 经 game-pbmysql）。捐献 / 兑换在一个事务里预留（扣次数、
  分配 seq、写 PENDING 行，周期键用 `GameDay` 且一个请求只取一次 now），提交后**同步投递**一次（预算 min(2500 ms, 剩余 − 1000 ms)，
  不足 300 ms 不投、交给循环）：定位玩家所在 scene → 签名 → 调 `SceneAssetOpService` → 只在 APPLIED / REJECTED 且 durable 时终结
  （帮会资金 / 帮贡 / 次数的对侧账在终结事务里一起记），RETRY / NOT_HERE 留给循环重投，UNKNOWN 粘性告警转人工。
  同步投递不占 guild-worker：Dubbo 异步调用 → 定时重查 → 在有界的 `guild-asset-settle` 执行器上落库 → 回 worker 装配应答。
- **重投循环** `AssetOpLoop`：每 2 s 认领到期行（租约令牌 + 10 s 租约），8 条 worker 并发投递，指数退避 ±20% 抖动、上限 60 s，
  没拿到答复的投递记成 RETRY，不冒充 scene 答的 UNKNOWN；反复失败且玩家离线时直读 MySQL 里已落盘的账本判定结局（E8）。载荷解不开的行推迟 1 h 再看，
  scene 一直答 UNKNOWN 的行等人工终结（`AssetOpFixMain` CLI：list / resolve，只认玩家已提交的账本）。清理任务按保留期删终态行与旧计数。离帮 / 被踢 / 解散时把该玩家未决捐献的截止提前。
- **升级**不经资产通道（只动帮会资金与等级）；**内部查询** `GuildInternalService.listAppliedAssetOpsSince` 给回档分歧检查用（批次 7.2b 已接入：game-data 的 `GuildDivergenceGate`，§4.5.1），
  错误用应答内结果码表达。推送：资金变化 9 / 升级 10 / 发放完成 13（只在循环终结时推，同步当场终结的以回包为准）。

### 4.19 场景实例与主世界频道（批次 5.1）

mmorpg：`go/scene_manager` 的 world_init / world_autoscale / world_rebalance / orphan_cleanup + C++ scene 的 CreateScene / DestroyScene /
BeginSceneDrain。规格与逐条出处见 `docs/porting/scene-channels-spec.md`：

- **频道计划是唯一权威**：每个 zone 一份，存 Redis（`game:world:{z:<zone>}:ch` 哈希，值是 `game.api.WorldChannel`：scene_id、地图、节点号、
  频道位、ACTIVE / DRAINING），配期望频道数、冷却与只增的版本号 `…:ver`。scene-manager 每个 zone 选一个领导者（`…:leader`，
  `SET NX PX 30 s`、专用线程每 10 s 续期、距上次成功续期不足 2/3 TTL 才算领导者），每 5 s 一拍：只读 Lua 取快照 + 读 scene 目录 →
  纯函数 `WorldChannelPlanner` 算出差量 → 一段「领导令牌 + 版本号 CAS」的 Lua 原子写入并推进版本号（新值 = max(旧值 + 1, 快照的 Redis TIME 毫秒)，Redis 丢了最后一次写入后重写也不会与丢失的那一版撞号；被围栏 / 冲突就放弃本拍）。
- **铺设**：缺省「每个在线节点每张主世界地图至少一个频道」（5.2 上线后仍是缺省：这样只带地图的 63 永远在本节点完成，跨节点只由显式 scene_id 触发，§8.1；
  按落点哈希的模式已实现、按配置启用）；
  期望频道数缺省 1、可按地图覆盖；自动扩缩容缺省关；节点离开目录 20 s 后它的频道转移 / 删除；排空超时回到 ACTIVE。
  scene_id 由领导者用 `NodeTypes.SCENE_MANAGER` 全服租约上的雪花发，租约无效时本拍不新建（批次 5.3 起发号租约是独立 bean `SceneIdAllocator`，
  每个副本都申领、与实例取号共用，`leader-eligible = false` 的副本也能发实例号；租约确认丢失时控制面让出领导锁）。
- **scene 节点拉计划**（不需要 scene-manager → scene 的调用）：`ChannelPlanFollower` 在 `scene-sched` 上每秒读版本号，变了才读整份，
  交逻辑线程 `applyChannelPlan`（建本节点该有的频道、标排空；同号重建保证节点重启后玩家位置里的 scene_id 仍有效），应用后立刻补发目录
  （`SceneEntry.draining`、`applied_plan_version`）。排空：逐个玩家改派到本节点同地图人数最少的 ACTIVE 频道，没有就改到默认主世界，
  再没有就留在原地；空了（且没有在途进场）才销毁。领导者看到节点已应用且目录里没了才删计划里的记录。
- **分配**（`SceneAssigner` / `ChannelSelector`）：只在目录里的 ACTIVE 频道里挑人数（目录人数 + 软预占）最少者；软预占是按频道的 ZSET
  （TTL 缺省 10 s，启动校验它不短于 login 的归属等待），进场成功或失败都释放；显式指定排空中的频道一律拒绝。
- **63（场景内换场景）**：只带当前地图时挑本节点该地图人数最少的 ACTIVE 频道（打平留在原地）；目标是排空中的频道回 3023；
  显式 scene_id 不在本节点时走跨节点换图（批次 5.2，§8.1）。组队跟随不把队员拉进排空中的频道；排空改派跳过冻结中的玩家
  （交出结局出来后实例要么已离开、要么解冻后再改派）。
- **只管主世界频道**（批次 5.3）：计划里只有 `kind = WORLD`；镜像 / 副本是节点自有的实例（§4.21），`ChannelKind` 的 MIRROR / DUNGEON
  只出现在目录与 `createInstance` 里，计划里出现一律拒绝。镜像与源同配置号，所以凡是「按地图挑频道」的地方——scene-manager 的 `ChannelSelector`
  （登录分配、按地图选跨节点目标、软预占）、节点的「计划外即排空」、`leastLoadedActive`（排空改派、进场重定向、只带地图的 63）——都只认主世界频道
  （唯一判法 `ChannelKinds.isWorldChannel`，UNSPECIFIED 按 WORLD 读，兼容旧节点）；身在实例里只带当前地图的 63 必去主世界频道、不留在实例。
  规划器每拍从目录推导镜像源（`DirectoryMirrorSources`：任一节点上有以它为源的镜像，含排空中的），缩容与再平衡跳过镜像源；`game_scene_channels` 只计主世界频道。
  滚动升级须先升 scene-manager、再升 scene（旧 scene-manager 没有种类过滤，会把登录分进新节点上的镜像）。

### 4.20 交易（game-trade）

mmorpg：`go/trade`。Java 版是独立进程 game-trade（Dubbo group `trade`，端口 20887，管理端口 18111），
gate 把 `ClientPlayerJubaozhai` 的 42 个消息号经按会话的后端队列转过来（`handle` 不重试）。
合同、资产指令、信用、表布局的现行做法见 `docs/porting/trade-spec.md` §12，转人工与卡死扣发的处置见 `docs/ops/trade-contract-runbook.md`。
下面几条是聚宝斋浏览与收藏（批次 4.7）以及各功能共用的准入：

- **存储**：`trade_listing` / `trade_favorite`，Java 自有 `game/trade/trade_tables.proto` 经 game-pbmysql 建（DDL 与 Go proto2mysql
  逐字节相同）；业务 SQL 逐字照搬 `listing_repo.go`。连接会话级 RC、`innodb_lock_wait_timeout=2`、`useAffectedRows=true`；每次调用的上限
  `min(2000 ms, 剩余预算)`，读语句带 `MAX_EXECUTION_TIME`，取连接有界。收藏写入用 `INSERT … ON DUPLICATE KEY UPDATE`（`INSERT IGNORE` 在 MySQL 8.4
  会与并发删除死锁，测试复现过 1213），撞 1213 / 1205 / 9007 时整条重跑一次（共 2 次）。**4.7 不新增任何业务 Redis 键**（Redis 只用于发号租约与热关停）。
- **规则同基线**：展示阶段（公示 / 寄售 / 已结束）与买家可见性（卖家豁免）、市场范围 zone / global（zone 下客户端的 `zone_filter` 被忽略）、
  搜索规范化（标题 LIKE 转义、纯数字按编号查）、分页（页码 0 视为 1、页长 0 取缺省、超长钳到上限、超过末页钳到末页、OFFSET 封顶）、排序与并列次序、
  收藏软上限 100（计数包括已看不见的收藏）、tip 码 20000 段且不带 parameters。归属区读 `player.zone_id`（game-common `PlayerHomeZones`，帮会 / 组队共用）。
- **准入与错误**（`TradeDispatcher`）：解析先于身份检查（同 grpc-go）；解析失败、会话没有玩家、上行 199 → 信封 1003；工作池（16 线程、队列 1024）满或排队
  超预算 → in-band 1003；存储 / 归属区故障 → in-band 1003；整请求预算 3500 ms（基线 Timeout − 500）。gate 调 trade 失败或超时回带请求号的信封 1003（§4.1）。
- **listing_id** 用全服雪花（`NodeTypes.TRADE`，作用域 0），租约在启动时申领、失败拒启。
- **dev 播种**：管理端口 `POST /admin/trade/seed-listing`（请求 / 应答是 protobuf 二进制 `SeedListingRequest / SeedListingResponse`，头 `X-Game-Admin-Token`
  常数时间比对、`X-Game-Operator` 必填、每次写审计行）；接口总注册，运行模式不是 dev / test 一律 403。gate 不收 199（经 gate 发来无回包）。
  robot `trade` 用它造四条不同阶段的商品做端到端。
- **写侧**（托管、撮合、支付后发货、退款）：每一步扣或发都先写一条资产指令，再投给玩家所在的 scene，只有玩家已落盘的账本能证明做成了；不敢自己下结论的合同转人工。细节见 trade-spec §12.4–§12.6。

### 4.21 镜像与副本实例（批次 5.3）

mmorpg：scene 的 63 镜像分支（`player_scene_handler.cpp`、`player_scene.cpp` RequestEnterMirrorScene、`sm_reply.cpp` 应答驱动的自动进场）+ `go/scene_manager` 的
createscenelogic（建实例）/ instance_lifecycle（空闲回收、级联）。客户端能走到的实例链路只有 63 镜像分支一条，副本（Dungeon 表）在 scene 侧只是 79 里的字段。
规格与逐条出处见 `docs/porting/dungeon-mirror-spec.md`（有意差异 D1–D19 见 PARITY「副本 / 镜像场景与实例空闲回收」行）：

- **节点自有 + 目录登记**：实例（`SceneKind` MIRROR / DUNGEON）是承载节点内存里的临时场景，不进 5.1 的频道计划、也不建 scene-manager 侧的 Redis 登记表，
  随进程消亡（节点重启不重建）。节点目录的 `SceneEntry` 带 `kind = 5`、`source_scene_id = 6`（镜像的源，同节点上的主世界频道），**目录就是唯一的登记**；
  建立 / 进入回收 / 复活 / 级联 / 销毁时立即补发（`SceneDirectoryPublisher.requestPublishNow` 单飞：标脏 + 至多一个发布任务，不加锁、不碰 Redis，逻辑线程上可直接调）。
  `mirror_config_id` / `dungeon_config_id` / `creators` 不进目录。实例的存在与人数以承载节点内存为准。
- **实例取号**（`SceneDirectoryService.createInstance`，scene-manager `InstanceIdIssuer`）：无状态，不读写 Redis（发号租约除外）、不调 scene；参数错回 3005，
  发起节点不接新实例回 3000（5.5 的钩子，现在恒接），放置恒为发起节点（镜像恒与源同节点），号来自 `NodeTypes.SCENE_MANAGER` 全服租约（§9）；租约无效以异常完成 future。
  scene 侧由 `SceneManagerSwitchTargets` 复用 5.2 的同一个 Dubbo 引用（`retries=0`、3 s，本地兜底 `switch-resolve-timeout` 4 s），结果投递回逻辑线程。
- **63 镜像分支**（逻辑线程）：准入顺序 3014 → 三个号全 0 3005 → `mirror_config_id ≠ 0 且 scene_id = 0` 进镜像分支 → 3008 → 去向（§8.1）。同步校验依次是
  当前场景不是主世界频道（镜像的镜像、副本作源）→ `mirror_config_id` 不在 Mirror 表（按 uint32 查）→ 源在排空 → 节点停止接客 → 本节点实例数达 `max-per-node`
  → 本人创建的实例数达 `max-per-creator`，一律回 3005。受理回 `{0}`，玩家进 5.2 的 RESOLVING 槽（`PlayerSwitch.mirrorCreate`，永不冻结；期间 63 回 3014、组队跟随跳过）取号。
  结果回来先按引用核对（实例已离开 / 令牌已换就丢弃，号作废，任何地方都不留幽灵镜像），再按同一单调时钟截止时间复核；已到 `switch-resolve-timeout + 1 s`
  的槽永久摘除，成功 / 拒绝 / 传输失败一律静默丢弃、计 `stale`。本地权威换图成功也永久取消原镜像槽；后来回源不复活，普通换图槽不受影响。
  有效完成的调用失败 / 超时 → 23 {3028}；拒绝 → 23 {3023}；号落在别的节点（5.3 不会出现）→ 23 {3023} + ERROR；复核不过（迟到确认已恢复战斗、
  玩家已不在源、源在排空、停止接客、达上限）或本地拒建 → 23 {3023}；成功 → `createInstance` → `switchScene`（源场景旁人 51、
  本人 79 / 21、有旁人时 47，同图保留坐标）。没装配取号时应答 `{0}` 后 23 {3028}。
- **建实例的唯一入口** `SceneWorld.createInstance(InstanceSpec)`：拒绝号为 0、本地重号（号全服唯一，重号即发号器坏了）、镜像的源不在本地 / 不是主世界频道 / 在排空、
  副本地图与 `Dungeon.scene_id` 不符、达上限、停止接客。79 / 31 的 `scene_info` 只由 `InstanceSpec.toInfo()` 构造：镜像 `{源 conf, 新号, mirror_config_id, 0, {创建者: true}}`，
  副本 `{Dungeon.scene_id, 新号, 0, dungeon_config_id, {}}`。`creators` 不做准入（同基线），任何人可按号加入：同节点同步换，别的节点走 §8.1 的交出。
- **空闲回收**（`maintainScenes`，挂在每秒一次的逻辑任务上：级联兜底 → 空闲判定 → 排空推进与销毁）：实例没人、也没有指向它的在途进场时，从变空那一刻起计时；
  满超时（镜像 `mirror-idle-timeout` 30 s，0 回落 `idle-timeout`；副本 `idle-timeout` 300 s，0 = 不自动回收）进入**回收宽限**（`DrainCause.IDLE`，`reclaim-grace` 30 s，
  目录报 draining）：scene-manager 不再把新玩家导向它，本地新进入一律不放行（63 回 3023、组队跟随跳过）；宽限内在途进场（登录重连、5.2 显式加入）到达即**复活**
  （玩家状态初始化成功之后才复活，初始化失败不给空实例续命）；宽限满且仍空、没有在途进场才销毁。宽限兜住跨节点的在途进场（5.2 最坏约 23 s，登录路径更短），
  超过宽限才到的进场照现有路径失败。人数、在途进场、销毁同在一个逻辑线程，不需要基线那套「人数为 0 才删」的 Lua CAS。
- **级联与显式销毁**：主世界频道在 `destroyScene` 里被销毁时，以它为源、还没在级联 / 显式销毁中的镜像（含回收宽限中的）转 `CASCADE`，同一次推进里居民改派到
  本节点同图主世界频道（坐标保留、无 tip），空了销毁；每秒再兜底检查一次「源不在本地或不是主世界频道」。显式销毁 `destroyInstance` 只经 dev 管理口：不在本地 3000、
  主世界频道或 0 → 3005、已在级联 / 显式销毁中 → 0，否则转 `ADMIN` 排空后销毁（镜像居民去同图主世界频道，副本居民去默认主世界出生点）。
  `Scene` 的 `DrainCause{NONE, PLAN, IDLE, CASCADE, ADMIN}` 只决定何时销毁与能否复活，`draining()` 语义不变。
- **副本与 dev 管理口**：副本没有客户端入口（同基线），scene 侧不刷怪、不计时、不校验队伍人数（PVE 在 battle 节点，§4.22）。只能经 scene 管理端口（缺省 18104）上
  dev / test 专用的接口建 / 毁：`POST /admin/scene/instance/create`（`CreateDungeonInstanceRequest{dungeon_config_id}` → `{tip_id, scene_id, scene_config_id, scene_node_id}`）与
  `POST /admin/scene/instance/destroy`（`DestroyInstanceRequest{scene_id}` → `{tip_id}`），protobuf 二进制（`game-api` 的 `scene_admin.proto`）。鉴权同 game-trade 播种
  （`SceneAdminAuthFilter`：`GAME_ADMIN_TOKEN` 常数时间比对、未配 503、错 401，`X-Game-Operator` 必填、每次写审计行），运行模式不是 dev / test 一律 403（先于解析请求体）。
  建副本的 HTTP 线程最多等 `switch-resolve-timeout` + 2 s，超时就撤掉结果：逻辑线程据此不取号、不建，或建好交不回去就当场销毁——不留没人知道号的副本。
  批次2.10增加`POST /admin/scene/player/teleport`：`TeleportPlayerRequest{player_id,x,y,z}` → `TeleportPlayerResponse{tip_id}`，同一鉴权与运行模式闸。
  HTTP线程只编解码并限时等待，`SceneNode.teleportPlayer`经`submitAdmin`投到逻辑线程；超时取消并回503，尚未执行的任务发现结果已取消即退出，结果恰好已定则照实返回。
  tip为成功0、非法玩家号/落点1005、本节点无人1004、冻结/战斗1006；保持朝向、130.reason=3。审计记录操作人、玩家号、坐标与tip，指标op=player_teleport。
  该入口只验证同场景瞬移：不夹持现有导航，操作者负责可走落点；生产归队由4.3b接入。任务已开始后才取消的极窄竞态可能已瞬移但HTTP回503，robot据503判失败。
- **重连与存盘**：`SceneAssigner` 的原实例分支种类无关——断线重连回到还在、且不在回收宽限 / 排空中的实例，否则按原地图（镜像的地图是源地图，落同图主世界频道；
  副本落默认主世界）。实例里存盘的 conf 就是实例的地图、坐标是当时位置，不新增持久化字段；同节点换入实例不涉及归属，`owner_epoch` 围栏不受影响。
- **配置**（`game.scene.instance.*`，绑定时校验、不满足拒启）：`mirror-idle-timeout` 30 s、`idle-timeout` 300 s、`reclaim-grace` 30 s（≥ 10 s，不短于软预占 TTL /
  login 归属等待）、`max-per-node` 200（1..10000）、`max-per-creator` 3（1..100）；前三项可用 `GAME_SCENE_MIRROR_IDLE_TIMEOUT` / `GAME_SCENE_INSTANCE_IDLE_TIMEOUT` /
  `GAME_SCENE_INSTANCE_RECLAIM_GRACE` 覆盖。本机切片为 robot 提速缺省把镜像空置超时调到 5 s、回收宽限调到 10 s（副本不动）。
- **目录发布窗口**：镜像建好之后要等一次补发才进目录（本机实测 25 ms 以上），窗口里别的节点按号加入回 23 {3023}，可重试（robot `cross-node` 对这一结局重试）。

### 4.22 battle 节点（批次 6.2）

mmorpg：`cpp/nodes/battle`（单 muduo loop：`BattleRoomManager` 房间、`BattleClientEdge` 客户端直连面、gRPC `BattleNode` 控制面、准入闸、Agones；直连之外的出站全走 Kafka）。
Java 版是独立进程 game-battle，规格与逐条出处见 `docs/porting/battle-node-spec.md`（有意差异 N1–N21、照搬的基线怪癖 B1–B9 见 PARITY「battle 节点」行）。
客户端可见的部分（帧、握手、闸门顺序、拒绝串、tip、时限、推送与线上顺序）与基线逐字节相同：

- **两条连接**：大厅连接（gate）承载登录、scene、match（含补签 179），只接收大厅公告 177 / 143 的回落，**不承载任何战斗上行**——gate 对 `BattleClientPlayer`
  的全部号一律回带请求 id 的信封 1003（2026-10-15 起，原为推 23 {1003}）、不计非法包、不断连（`MessageRoutes.SERVICE_BACKENDS` 永不加入它；批次 6.3 起由 `MessageRoute.directOnly` 在 GM 闸之后、
  热关停与待处理队列之前当场拒绝，回到基线的位置，§4.23）。battle 直连每局一条，参战与观战共用一个槽，承载握手、
  七条战斗 RPC（149 提交行动 / 140 拉状态 / 162 自动战斗 / 165 退出观战 / 479 投降 / 504 战前变阵 / 532 队内标点）与全部战斗帧（139 / 150 / 158 / 161 / 166 / 480 / 505 / 533）；
  没有活直连的战斗帧直接丢弃、不回落 gate。
- **线程**：一条 `battle-logic` 线程（单线程 `NioEventLoopGroup`）既是直连面唯一的 Netty I/O EventLoop，又独占全部房间、直连会话状态（是否已验证、限频器、
  非法包计数、握手定时器）与房间计时器——同基线单 loop，帧顺序与「应答之后才关」不需要跨线程排队。boss 线程 1 条只 accept；Dubbo 提供方线程只读准入闸（原子量）、
  占在途位后投递，future 在 `battle-rpc-reply` 上完成；管理 Tomcat（4 线程）上的 dev 接口做完 Redis 查询后走同一条投递路径。逻辑线程上不做阻塞 I/O，出站端口一律异步。
  批次 6.3 起另有一条 `battle-outbox` 线程独占两个发件箱（逻辑线程只把结算交给它），一条守护线程 `battle-scene-sweep` 清扫到 scene 的直连客户端缓存（§4.23、§5）。
  批次 6.4 起再加一条守护线程 `battle-result-out`：对局结果事件的序列化与 Kafka 发送只在它上面（见下「出站端口」）。
- **直连面**（`com.game.battle.edge`，端口 `game.battle.client-port` 12000，对客户端开放）：`EdgeInboundGuard` → game-net `ClientFrameDecoder`（只收握手、`ClientRequest`、
  心跳与两种测速帧，逐帧分发，§3；同一端口也接 WebSocket）→ 编码器 → `BattleEdgeHandler`（每连接一个 `DirectSession`：PENDING → VERIFIED → CLOSING）。
  - 握手前：连接数达 `max-connections`（缺省 4096，0 = 硬上限 65535，只许 dev / test）即关；10 s 内没握手、握手前发 `ClientRequest`、首帧是别的合法类型都直接关，不回包。
  - 握手：已验证的连接再握手回旧 battle_id（不看新票）→ 验签 → 解析 → 字段判定（身份 → 节点 → 实例 → 过期 → 角色，最便宜的先拒）→ 按票上角色查名单；
    拒绝回逐字照抄的拒绝串、FIN、0.1 s 后强关；成功先回应答，观众再推 161。重连顶替旧连接：旧的立即关、不发帧，它迟到的断开不摘新连接。
  - 已验证后：体积 1024 B（1010）→ 限频（MessageLimiter 表，1008）→ 白名单（1005）→ 热关停（1003，不计非法包）→ 体解析（1005），其余各计一次非法包，阈值 50（0 = 只计不断）；写缓冲越过 2 MiB 即关。
    处理器只返回应答，由直连面在处理器返回**之后**写出，所以处理中引发的推送（139 / 150 / 158 / 166）一定先于这次请求的应答。
  - 关闭：直连面自己发起的（握手被拒、非法帧 / 非法包、写缓冲满）当场进关闭中；房间发起的优雅关闭（终局、销毁 / 作废、165、清退观众）当场脱离房间，
    本次读处理完或排在当前任务之后才进关闭中（同一次读里后面的请求照常回包）。之后先空写、写完再 `shutdownOutput` 发 FIN（直接 `shutdownOutput` 会丢缓冲里的终局包），
    对端不读时 1 s 后强关兜底。
- **票据**（game-common `BattleTickets` + `BattleTicketIssuer`）：`BattleTicketPayload{battle_id, player_id, battle_node_id = 租约节点号, battle_instance_id = 进程 UUID,
  expire_at_ms = 房间期限, role}` 只序列化一次，同一份字节既拿去签名（HMAC-SHA256 的 64 字节小写 hex，密钥 `GAME_BATTLE_TOKEN_SECRET`）又放进下发的 `token_payload`；
  验签用原字节、常数时间、大小写敏感，补签出的票与开局票逐字节相同。密钥任何运行模式都必填；不足 32 字节或与别的信任域相同时
  prod 拒启、dev / test 只 WARN（启动自检 `ProductionGate`，全部服务同一份规则）。177 里的直连地址取 `game.battle.client-advertise-host`（空 = `game.advertise-host`）与 `advertise-port`（0 = 直连端口）。
  节点重启换 UUID，同号的新进程不接受旧票。
- **房间**（`com.game.battle.room`，只在逻辑线程）：`BattleRoomService` 是全部入口（建房、销毁、作废全部、补签、加减观众、七条上行、挂接 / 摘除直连），`RoomTable`
  是唯一增删口（hooks 维护房间数）。建房按基线顺序判定、拒绝即零副作用（不插表、不装计时器、不推送、不发确认），幂等命中不比较内容、不重推；插表后依次装整场期限、
  装第一回合（手动 25 s、首领试炼 18 s、全员就绪 3 s，之后每回合另加上一回合的演出时间；备战局先装变阵计时器，battle-node-spec §4.4），再按 player_id 无符号升序逐人「177 + 143 → 确认」，最后每 10 s 补发确认、共 17 次。计时器回调按 id 重查后
  再比房间对象身份（防 Destroy 后同 id 重建时打到新房间）；`resolveRound` 可能当场删房，应答在调用之前填好。整场期限强制 DRAW、没有终局 139。视角裁剪靠类型强制：
  推送与应答只接受 `ViewerState`，观众版回合帧每回合只序列化一次。观战每房 20 人、参战观战单槽互斥。
- **推送出口**（`com.game.battle.push`）：`PushPolicy` 同基线——战斗帧只走活直连、否则丢弃（按消息号采样日志）；大厅公告有活直连就直写，否则交 `PresenceLobbyAnnouncer`
  → `PlayerPushes.pushAllToPlayer`（按在线目录的**当前**会话、一条 `MessageBatch` 保 177 → 143 的顺序、经 gate 玩家栅栏，§4.3）。至多一次，丢了靠 6.3 的 144 → 客户端 179 补签兜底。
- **控制面**：`com.game.api.BattleNodeService`（createBattle / queryBattleCreation / destroyBattle / issueBattleTicket / addObserver / queryObserver / removeObserver /
  attachRelayGate / promoteSpectateBroadcast），`BattleRpcServer` 用编程式 `IsolatedDubboModule` 导出
  （group `battle-node`，`register = false`，端口 `game.battle.rpc-port` 21200；调用方按目录的 rpc 地址直连、`retries = 0`），参数与返回值直接用契约生成类。
  createBattle 回 `game.api.CreateBattleResult{admission, reason, response}`：`ADMITTED` 时 `response` 是契约 `CreateBattleResponse` 的字节；`NOT_ALLOCATABLE`（not_started /
  closed / overloaded 在 Dubbo 线程判，closed_in_loop 在逻辑线程复核）保证没建房、没推送、没发确认，调用方不发 destroy、换节点重试一次；`UNSPECIFIED` 读方按传输失败处理。
  在途上限 `rpc-max-inflight`（256）。其余方法的业务错误都在应答体里。调用方 MAC（`GAME_DUBBO_SECRET`，必填）与热关停过滤器照常生效（§4.1、§4.15）。
- **出站端口**（`com.game.battle.port`，逻辑线程只调接口，实现必须异步）：`SceneBattleEvents.confirm`（建房首发 + 补发）、`SettlementSink`（收尾时逐人排在本人 150 之后）、
  `ActivityResultSink` / `BattleResultSink`（只在真打完的局发）。前三个由 `SceneTransport` 实现（确认经 Dubbo 发往 scene、结算进发件箱、活动结果进持久通道，§4.23），
  `BattleResultSink` 的缺省实现是 Kafka 生产方 `KafkaBattleResultSink`（下一条）；测试提供同类型的 bean 时缺省实现让位（`@ConditionalOnMissingBean`）。
  发布端口带通道：`BattleResultSink.publish(event, Channel{PLAIN, ACTIVITY})`，普通局由逻辑线程发 PLAIN，活动局由 `battle-outbox` 首发并重发 ACTIVITY。
  dev 房间（`RoomOrigin.DEV`）永不投递结算与结果事件；`DEV_GATHER` 房间（快照来自 scene 的真实备战）照常确认、照常结算，只是不发结果事件；只有控制面建的房间（`RoomOrigin.MATCH`）真正打完才发结果事件。
- **对局结果的 Kafka 生产**（批次 6.4，`com.game.battle.port.kafka`；match-spec §5.4）：topic `game-battle-result-g<代次>`（规格件 game-audit `BattleResultTopics`：3 分区、保留 7 天），
  key = battle_id 的无符号十进制，value = 契约 `BattleResultEvent` 的字节；消费方是 game-match 的评分（§4.24），4.6 起 game-guild 用自己的消费组读活动局。模式同 scene 的审计管线（§4.5）：
  `publish` 任意线程可调（实际是 `battle-logic` 与 `battle-outbox` 两条），只把不可变的事件投进有界队列（1024），不阻塞、不抛；序列化与 `producer.send`（会因元数据或缓冲阻塞到 `max.block.ms`，
  所以不能在逻辑线程上调）只在 `battle-result-out` 上，单线程保证同一条发布线程交来的事件按次序发出；生产者幂等、`acks = all`。**核对通过之前不发**：建 bean 时在启动线程上同步核对一次 topic
  （battle 是生产方：缺就按规格建、存在只核对分区数；保留期由主人 game-match 校正），分区数不符拒绝启动，Kafka 不可达至多等 `init-timeout` 后照常启动；之后没有定时器，
  下一条事件到来且距上次核对满 30 s 才在发送线程上再核对一次。**不丢**：没被 Kafka 确认的每条事件（队列满、未核对、发送失败、投递失败、停机没发完）都把完整字节写进兜底日志
  `game.battle.result.fallback`（可回灌；回灌工具还没有），每次 `publish` 恰好计一次 `game_battle_result_events_total{result}`。活动局在 4.6 的消费方销账之前一局最多 31 条相同消息，消费方必须按 battle_id 幂等。
- **节点身份、目录与准入**：节点号租约 `NodeTypes.BATTLE`、作用域 0（基线 battle 是全局池，不分 zone），实例 id 是每次启动生成的 UUID；目录与租约丢失见 §6。
  准入闸 `NOT_STARTED → OPEN → CLOSED`（`AdmissionGate`，CLOSED 是终态）。
  - **启动**：门禁（票据密钥策略、`GAME_DUBBO_SECRET`、prod 下 `max-connections = 0`、指纹模式与握手期限取值）→ 加载七张战斗表与 `TableBattleData`、解析 7 个上行号与
    10 个下行号（缺号拒启）→ 占租约 → 起线程 → 导出 Dubbo → 绑直连端口 → 在逻辑线程开闸 → 首次发布目录 → 打「节点已就绪」。先开闸后进目录，基线「已发布、未开闸」的窗口不存在。
    actuator 的 health 比就绪早约 2.5 s 报 UP，本机切片等 21200 / 12000 端口、`game_battle_admission_phase = 1` 与就绪日志。
  - **停机**（只由 Spring 驱动：`BattleApplication` 设 `dubbo.shutdownHook.listenIgnore=true`，否则 Dubbo 自己的 JVM 钩子会在 SIGTERM 时抢先销毁控制面）：
    摘目录 → （配了 `planned-drain-budget` 时先关闸、等房间打完）→ 在逻辑线程的**同一个任务**里关闸并作废房间（观众收 166 SOURCE_LOST，参战者不收帧；
    等着终局提交的房间在 `shutdown-flush-timeout` 内继续补交）→ 停监听、有界等待优雅关闭的直连排空（`shutdown-flush-timeout` 1 s，
    修基线观众的 166 被强关吞掉）、强关剩余连接 → 撤 Dubbo 导出（期间进来的 createBattle 回 NOT_ALLOCATABLE）→ 停线程 → 交还租约。
    节点停完之后 Spring 才销毁 `SceneTransport`（批次 6.3）：结算发件箱有界等待在途的落库与首投（`outbox-drain-timeout`，缺省 3 s）→ 停 `battle-outbox` → 停清扫线程 →
    销毁到 scene 的直连客户端；内存里的重投名单丢弃，记录留在 Redis，由 scene 的 rescue / 进场恢复兜底。
    批次 6.4 起最后关 `KafkaBattleResultSink`：等发送队列发完、在途确认回来，至多 3 s，超出的事件写兜底日志（`SceneTransport` 的活动结果通道经它发布、依赖它，所以 `SceneTransport` 先销毁）。
- **dev / test 管理口**（管理端口 18112，`POST /admin/battle/dev/{create,destroy,issue-ticket,add-observer,remove-observer}`，请求 / 应答是契约 protobuf 二进制）：6.4 之前用它端到端验收；
  6.4 之后真排队由 game-match 建房（robot `battle-smoke`，§4.24），这组接口保留给不依赖匹配的房间与直连面用例（robot `battle` / `battle-edge`）。
  鉴权同 game-trade 播种（`BattleAdminAuthFilter`）；运行模式不是 dev / test 回 403（先于解析请求体），请求体坏 400，快照路由补不全 422（gate 字段取在线目录，scene 字段取
  位置记录（只认 `o`）+ scene 目录的实例 id），节点没在运行 / Redis 读失败 503，等结果超过 5 s 回 504。经它建的房间标 `DEV`。
  批次 6.3 加 `POST /admin/battle/dev/gather`（按 player_id 升序逐人经 `SceneBattleService` 真实备战、取 scene 出的快照；`CREATE` 模式再进程内建房，标 `DEV_GATHER`；
  任一人失败就对已备战和结局不明的人补发取消、回 422）与 `dev/cancel-prepare`，6.4 之前用它验收 scene 侧的冻结与结算（§4.23）。
  6.4 之后它仍保留：robot `battle-settle` 与两个 kill -9 故障变体要「只备战不建房」和可控的建房时机，继续经它开局；这类房间不发结果事件，不会进评分。
- **存储**：不用 MySQL，房间是纯内存的（节点崩溃 = 在打的战斗全部作废，由 scene 的 reaper 按期限解冻，已落库的结算由 scene 的 rescue / 进场恢复应用，§4.23）。
  Redis 写：租约与目录；批次 6.3 起另写待结算记录、「已被取代」时的已销账墓碑与活动结果的持久副本。Redis 读：在线目录（大厅回落）、位置记录与 scene 目录
  （结算 / 确认的定位、直连客户端缓存的清扫、dev 接口）、战斗锁（只在「已被取代」的判定脚本里读）。
  批次 6.4 起是 Kafka 的生产方（对局结果 topic，见上）；Kafka 不可达不影响建房与战斗，只是结果事件进兜底日志、评分不更新。
- **配置**（`game.battle.*`）：`client-port` 12000、`client-bind-host` 0.0.0.0、`advertise-port` 0、`client-advertise-host` 空、`rpc-port` 21200、`max-connections` 4096、
  `handshake-timeout` 10 s（客户端可见、不建议改，范围 (0, 60 s]）、`illegal-packet-threshold` 50、`table-fingerprint-mode` warn（off / warn / enforce，写错拒启）、
  `rpc-max-inflight` 256、`shutdown-flush-timeout` 1 s；批次 6.3 加 `scene-rpc-timeout` 5 s（确认 / 结算调用超时，必须大于 Redis 单条命令最坏耗时 4.2 s，否则拒启）与
  `outbox-drain-timeout` 3 s（停机时等在途落库与首投，0 = 不等），绑定在单独的 `SceneTransportProperties`；Redis 库 12。
  批次 6.4 加 `game.battle.result.{bootstrap-servers, topic-generation, replication-factor, init-timeout}`（`BattleResultProperties`；缺省 `${GAME_KAFKA_BOOTSTRAP_SERVERS:127.0.0.1:9092}` /
  `${GAME_BATTLE_RESULT_TOPIC_GENERATION:1}` / 1 / 10 s，非法值在绑定阶段拒启；代次必须与 game-match 的 `game.match.kafka.topic-generation` 一致，副本数只在创建 topic 时用，两边要配成相同）。

### 4.23 回合制战斗的 scene 侧：冻结、在途闸、结算与发件箱（批次 6.3）

> 全球匹配的局（`GLOBAL_MATCH_ENABLED=true`，prod 不开 scene 拒绝启动）不走本节后半的「battle 发件箱 → Redis 待结算记录 → 直投 scene」：battle 把终局提交给 match，个人结算经收件箱到 scene
> （`docs/design/reliable-player-inbox-20261014.md`）；2026-12-25 起 FIGHTING 冻结到期也改为向 match 查 SQL 终局。下文的 rescue、账本与发件箱几条是关着的装配（测试、本机切片）与旧局的路径。

mmorpg：scene 的 `battle/system/player_battle.{h,cpp}`（PrepareBattle / CancelBattlePrepare / ConfirmBattle / ApplySettlement、登录钩子、reaper）与结算账本，battle 的
`settlement_outbox.h`、`battle_room_manager.cpp` 的落库与重投、活动结果通道；battle ↔ scene 走 Kafka scene-cmd 与 gRPC `SceneNodeGrpc`。Java 版规格与逐条出处见
`docs/porting/scene-battle-spec.md`（有意差异 D1–D36、照搬的基线怪癖 B1–B17 见 PARITY「scene 侧战斗冻结与在途闸」「回合制战斗结算链路」「战斗活动结果持久通道」三行）。
客户端可见的部分——144 / 150 / 184 / 23 的消息与推送时机、各在途闸的码与判定次序、快照经 battle 进入 `BattleActorState` 的内容、结算落地后的面板数值——与基线相同。

- **根本前提与传输**：断线保留（25 s）与离线托管期间实例和冻结都还在（§8），过了、或者重连与顶号请他让出，就写回、释放、移除，从库新建实例（§7）。所以**战斗锁是承重的**，不只是咨询性的：
  备战时先把锁写成功再回 match，写失败就拒绝；锁独占，被别的局占着就拒绝。传输是 scene 在资产 RPC 端口上再导出的 `SceneBattleService`（§4.12；`prepareBattle` /
  `cancelBattlePrepare` / `confirmBattle` / `applySettlement`，另有两个只读方法：守旗阵抓拍 `captureGarrisonSnapshot` 与战书资格查询 `checkJianghuDuelEligibility`；信封 `SceneBattleCall{target_instance_id, player_id, body = 契约消息字节}`，应答状态 HANDLED / NOT_HERE / DEFERRED / OVERLOADED，
  结算另带 APPLIED / ALREADY_APPLIED / DISCARDED）。提供方 `SceneBattleProvider` 在 Dubbo 线程上占在途名额、核对实例、解析后投递逻辑线程，应答在 `scene-asset-reply` 上完成；
  要等异步 Redis 的分支最坏约 4.2 s（一条脚本的最坏耗时，§6），所以 battle 侧的调用超时缺省 5 s 并在启动时校验（game-match 的备战 / 取消调用按裁决保持 3 s，超时按结局不明补发取消，§4.24）。
- **状态模型**（`com.game.scene.battle`，只在逻辑线程读写，不持久化）：`PlayerBattle` 挂在 `ScenePlayer` 上——冻结 `BattleFreeze`（battle_id、battle 节点号、阶段 PREPARING / FIGHTING、
  两个期限、`preparedHere`「这一局的 144 不必再推」、写锁在途、延后的取消、续锁是否已确认、rescue 在途）、进场恢复状态（PENDING / READY / RETRY）、恢复代际、本实例已销账集合。
  唯一谓词 `ScenePlayer.inBattle()` = 有冻结；`frozen()` 仍只表示 5.2 的交出冻结。改冻结的唯一入口是 `PlayerBattleService.clearFreeze(player, LockAction)`
  （只删备战锁 / 不看阶段地删（reaper 判废专用）/ 保留锁）。所有异步回调先核对「实例仍是这个、冻结对象没换」再动状态。
- **备战 / 取消 / 确认**：备战按基线次序判定（参数为 0、期限已过或超出 7 天 1005 → 不在本节点 1004 → 正在离开本节点 → 换图在途 / 已有冻结 / 恢复未就绪或账本有未落盘条目 1006 → 各玩法的准入 → 气血 0 1006 → 会话与 gate 路由，
  逐条见规格 §7.5），拒绝即零痕迹；通过后组快照（`BattleSnapshots`，含出战宝宝与战斗配表指纹）、挂PREPARING冻结并停步（原本在动时旁观者当场收到零速133，66照旧）、写锁，**锁写成功才回快照**；
  被占回 1006，Redis 出错 / 超时回 1003 并尽力只删备战锁。取消：离线一段 Lua；在线 PREPARING 当场解冻、只删备战锁；已 FIGHTING 的拒绝（同基线）；写锁在途时延后到写锁完成。
  删锁与写锁都是异步的：这把备战锁从写上到删掉之间可能被一次进场恢复读到（同 epoch 重进最常见），所以本节点发出的「只删备战锁」有了结局时，现任实例上按这把锁重建出来的
  PREPARING 冻结一并摘掉（`dropPreparingRebuiltFromLock`），不留一把没有锁的冻结到备战期限。
  确认：PREPARING → FIGHTING 并把锁续到续冻上限；在线而没有冻结的「迟到确认」用一段 Lua 核对锁并标 F，据锁重建 FIGHTING。144 只在需要时推（重连 / 顶号 / 按锁重建），
  全部经 `pushReconnectOnce`，同一个冻结对象上恰好一次，PREPARING 永不推。
- **隔离入场、占住道具与战书费**（规格 §7.5）：切磋、生死状、首领试炼、护道救援、正式论剑、免费预设、帮战、瑞兽迎春、五行幻境与归元城演武 / 残局 / 奇谈，都以满血满蓝、不带道具的快照入场，场外残血或 0 血不挡开战；
  切磋、首领试炼与护道救援结算时也不回写场外的气血、法力与宝宝，备战与结算两头共用同一个判据（`BattleSettlementService.leavesFieldVitalsAlone`）。其余的局把快照里的道具记进 `BattleReservationBook` 占住，
  结算只从本局这一份里扣；生死状另占 1 张金帖或预扣战书银两（`JianghuService`）。锁写成功之后、回快照之前办，办不成就解冻拒绝；取消、作废或查明不会再有结算才放回、退还。
- **在途闸**：客户端入口按方法声明的 `BattlePolicy`（§4.4）裁决，码与次序照基线：63 → 3023（先于换图在途的 3014）；84 → 7004；属性六个写方法 25011；
  宝宝六个写方法 26008；192 → 1005；134 / 132 静默丢、131 只把速度清零；资产通道 RETRY 27002；没声明的新方法缺省 1005。只读查询、自动加点建议、GM 货币、任务照常（基线不闸，Java 也不加）。
  闸**不下沉**到 `CurrencyService` / `BagService` / `MissionService`：结算应用时冻结还没摘，下沉会把结算自己拦住。`InBattleGateMatrixTest` 遍历注册表钉住这张表，新方法不进表即失败。
- **与交出冻结、组队跟随的互斥**（两种冻结始终互斥）：备战拒绝换图在途的玩家（选目标中 / 冻结中；过了期限的选目标槽当场作废）；`SceneWorld.beginRemoteSwitch` 拒绝在途玩家，
  选目标结果回来时再复查（回 NONE、推 23 {3023}）；交出冻结期间到达的结算回 DEFERRED、零副作用，确认只标锁不挂冻结，销账结果不改账本；交出没提交、原地解冻之后**重跑完整的进场恢复**。
  排空 / 级联改派与帧外推都跳过在途玩家。组队跟随读锁与补跟随见 §4.16。
- **Redis 键**（全部经 `RedisKeys`；前三个共用 hash tag `{<pid>}`，销账、取代、落库三段 Lua 跨键同槽）：

  | 键 | 形态 | 写者 | TTL |
  |---|---|---|---|
  | `game:battle:{<pid>}:lock` | Hash：`b` battle_id、`n` battle 节点号、`s` 阶段 `P` / `F`、`d` 战斗期限、`p` 备战期限（锁与上下文合一，同生共死） | 只有 scene | 备战期：备战期限剩余 + 60 s；战斗期从确认起就是续冻上限（战斗期限 + 17 分钟）剩余 + 60 s；结算应用后至少 180 s |
  | `game:battle:{<pid>}:settlement` | Hash：每局一个字段（字段名 = battle_id 的无符号十进制），值 = 契约 `BattleSettlementEvent` 字节 | battle 落库；scene 只删字段 | 7 天，每次写刷新 |
  | `game:battle:{<pid>}:settled:<battle_id>` | String：这一局「已销账」的墓碑（Java 独有） | 销账的两段 Lua | 600 s |
  | `game:battle:activity-result:<battle_id>` | String：契约 `BattleResultEvent` 字节 | battle | 7 天（消费方 4.6 消费后删） |

- **脚本**（game-discovery `BattleRedis`：16 段 Lua、返回码与跨进程常量的唯一出处，scene 与 battle 共用，`ByteArrayCodec`）：scene 用 `PREPARE_LOCK`、`CONFIRM`、`CANCEL_OFFLINE`
  （兼「只删备战锁」）、`DELETE_IF_MATCH`（只给 reaper 解开到期的 FIGHTING）、`TOUCH`（重建复核）、`HOLD`（只延不缩）、`ACK`（销账与放锁同一段，并写墓碑）、`ENTER_READ`（锁与待结算记录同一时刻的快照）、
  `READ_IF_OURS`、`READ_LOCK_BATTLE`、`DELETE_SETTLEMENT_FIELD`；battle 用 `STORE_SETTLEMENT`、`PROBE_SETTLEMENT`、`ACK_IF_SUPERSEDED`、`STORE_ACTIVITY_RESULT`、`PROBE_ACTIVITY_RESULT`。
  纪律：每一次删锁 / 续锁 / 删记录都按 battle_id 条件执行；脚本只碰经 `KEYS` 传入的键。Redisson 配的是 `retryAttempts = 1`，超时的 EVAL 会被原样重发，而且两条各自发出的脚本
  谁先执行、回调谁先回来都没有保证，所以每段脚本都按「可被重放、可被重排」设计：同局且仍是 `P` 的 `PREPARE_LOCK` 按成功；`TOUCH` 单调（锁已是 `F` 时不降回 `P`、不缩 TTL，回 2）；
  取消与备战失败只删备战锁（已标 `F` 的不删）；销账之后才落地的落库被墓碑挡下（回 -1），不会把记录重新造出来。回整数的脚本得到空回复按异常处理——没问到结论不当成任何结论。
  **全部脚本以 `READ_WRITE` 执行（读主库）**：读到「没有锁」「没有记录」会直接驱动丢弃与判废。`BattleLockReader.exists / existsAll` 是另一类：咨询性的读，走普通读路由，
  给队伍视图、组队跟随、game-data 的回档闸与 game-match（排队、切磋、凑单校验、成员预检，§4.24）用（部署约束见 §6）。
- **账本与 durable 判据**：`BattleLedger` 存 `player_state.battle_ledger`（字段 9，§7），只登记「已应用、销账未确认」的局，与货币 / 背包 / 宝宝 / 任务同一次带围栏的写。
  两条判据分开：「这一局应用过没有」看内存账本；「可以销账」看最近一次确认落库的快照里有没有这一条（`ScenePlayer.persistedState()`，与资产通道同一条判据，§4.12）。
  销账的唯一入口 `PlayerBattleService.writeOff`：账本没有（判废或重复投递）→ 立即 `ACK`；有且已落盘 → `ACK`；有但没落盘 → `requestSave`，落盘回调再判。
  `ACK` 成功回来才从账本摘掉。加载校验失败（0 号、重复、超过 64 条）原样带回、fail-closed：该玩家的结算一律延后、备战回 1006，绝不当空账本用。
- **结算到达与应用**：实例不符或玩家不在 → NOT_HERE（battle 下一轮重新定位）；进场恢复未完成或在交出冻结中 → DEFERRED；冻结是别的局 → 丢弃并销账；没有冻结 → 读锁，
  锁是本局才应用，否则丢弃并销账。应用（`BattleSettlementService`，逻辑线程一个任务内同步完成，顺序同基线）：账本命中即返回 → **金币先行**（失败整笔延后，此前零副作用）→
  气血法力回写与复活（§4.10）→ 宝宝（§4.11）→ 消耗（按持有夹紧、格子号升序）→ 掉落（主包放不下进临时格，仍放不下丢失并 ERROR，不让整笔失败）→ 击杀事实（§4.8）→ 登记账本
  （金币一旦入账就一定登记）→ `requestSave`。四条应用路径（在线、按锁、进场、rescue）只有一个收口 `applyAndFinish`：把锁至少保持 180 s → 摘冻结、保留锁 → `writeOff` → 本次新应用才推 150。
- **进场恢复闸与代际**（登录 / 重连 / 顶号 / 交出进场都跑，挂在 `SceneWorld.onPlayerLoaded` 末尾）：新实例的恢复状态初值 PENDING，开新一代、发 `ENTER_READ`；
  待结算记录按结束时刻升序逐条应用（遇到延后的就停，坏字段只删该字段）；锁指向一场没有结算记录的在途局就按锁重建冻结并 `TOUCH` 复核（重建出 FIGHTING 的推 144，
  一定在 79 / 21 / 47 之后）；账本里其余条目进场即销账；然后 READY。READY 之前结算回 DEFERRED、备战回 1006（在途闸不受影响，只看冻结）。读失败或有延后的记录 → RETRY，由 reaper 重跑。
  过期读的两道防线：恢复读带**代际号**，回调只认最新一代；发出 `ACK` 的局记进**本实例已销账集合**（容量 64、先进先出），之后任何一份更早的读把它带回来都不再应用、不按锁重建——
  否则「快照早于销账、回调晚于账本摘除」会把已销账的局再发一次奖。同 epoch 沿用旧实例时冻结复制成新对象一并沿用（写锁在途的不沿用），旧实例的已销账集合也跟过来；
  `preparedHere` 在会话没变时照抄、会话变了才清掉，沿用时推不推 144 只看副本的这一位与阶段：已推过或本会话备战的不再推（同会话重复进场不多推一条，同基线），
  会话变了或还欠着一条的 FIGHTING 当场推，PREPARING 一律等确认升级。
- **reaper**（逻辑线程上的定时任务，缺省每 30 s，`game.scene.battle.reaper-interval` 只许调小）：PREPARING 过了备战期限只摘冻结、锁留到 TTL；FIGHTING 过了到期时刻（战斗期限 + 2 分钟）向 match 查这一局的 SQL 终局
  （`MatchTerminalReviewer`）：ABORT 或没有可裁决原件才解冻、放回道具、退还战书费；COMPLETE 未应用、终局未定或没问到都续冻一拍，最多到战斗期限 + 17 分钟，越过上限计 `cap_reached` 照常解冻。
  冻结先没了而道具预留或战书费还在的局，由同一次查询收尾，不设上限、超期告警。判定表、时刻与取舍见规格 §7.9「冻结到期查 SQL 终局」。
  没接终局复核的装配仍走旧规则 rescue——到期再加 10 s 宽限后读本局的待结算记录，有就应用，没有才判废删锁；读出错不判废，到期 + 60 s 才放弃。账本排空只对 READY 的玩家做，RETRY 的只重跑恢复。
- **battle 侧发件箱与重投**（game-battle `com.game.battle.outbox.SettlementOutbox`，独占 `battle-outbox` 线程）：**先落库、后投递**；落库失败或没有结论只投一次、不登记（`not_durable`，告警）；
  落库回 -1（墓碑在）按已销账处理。首投与重投都按位置记录 + scene 目录定位（`SceneAssetLocator`，只认 `o`），带实例 id 围栏。每 10 s 一轮：探测记录还在不在（不在 = scene 已销账，摘除）→
  还在就重投，12 次重投、第 13 轮用尽；本轮没有目标（玩家离线）时另判「已被取代」（`ACK_IF_SUPERSEDED`）；探测 / 定位出错不计次，登记超过 10 min 仍没结论按用尽摘除。
  投递应答只计数、不改名单：scene 应用之后要等落盘才能销账，「已应用」不等于「可以停止重投」。停机有界排空（§4.22）；节点崩溃名单丢失，由 scene 的 rescue（在线）与进场恢复（离线）兜底。
  到 scene 的直连客户端（`NodeRpcClients<SceneBattleService>`）按节点缓存，`SceneClientSweeper` 每 60 s 对照 scene 目录销毁已下线 / 换实例的节点的客户端。
- **确认的传输**（`DubboSceneBattleEvents`）：按快照路由查 scene 目录，实例相符就发往它；不符（备战节点已重启 / 下线）回落到定位器、发往玩家现在的实例，定位不到就不发。补发节奏仍是 6.2 的 17 次。
- **活动结果通道**（`ActivityResultOutbox`，同一条 `battle-outbox` 线程）：活动局的结果先 SET 持久副本、再经 `BattleResultSink` 以 ACTIVITY 通道发布，之后每 10 s 探测副本还在不在，
  没被消费就重发、30 次用尽。销账方是 4.6 的帮会活动消费方与巡检器，两版现在都不存在。批次 6.4 起发布走真实的 Kafka 传输（§4.22），game-match 也提供了活动开战的 match 侧与 dev / test 管理口（§4.24）：
  dev / test 环境里能开出活动局、事件真的进 topic，只是没有人销账，重发用尽后摘除（记一条 ERROR）、副本留到 TTL；生产上调用方（game-guild）还没有，整条通道仍不可达。
  4.6 的消费方必须按 battle_id 幂等，并把不认识的 (guild, activity) 当终态销账。
- **gate 拒绝战斗上行**（game-gate）：`MessageRoute.directOnly`（按服务裸名 `BattleClientPlayer` 置位）在 `ClientDispatcher` 里排在 GM 闸之后、热关停之前：当场回带请求 id 的信封 1003（2026-10-15 起，原为推 23 {1003}），
  不进待处理队列与后端队列、不计非法包、不断连，计 `result=battle_rejected`。闸序与基线逐段相同；被拒的战斗号照样占限频额度。
- **配置**：`game.scene.global-match.enabled`（`GLOBAL_MATCH_ENABLED`，与 game-match / game-battle 同一个开关，prod 必须开）与 `game.dubbo.match-url` 决定接不接终局复核，签名用 `MMORPG_INTERNAL_SECRET_SCENE`；
  `game.scene.battle-rpc-max-inflight` 256、`game.scene.battle.reaper-interval` 30 s（0 < 值 ≤ 30 s，本机切片调到 2 s）；`game.battle.scene-rpc-timeout` 5 s、`game.battle.outbox-drain-timeout` 3 s（§4.22）。
  跨进程数值（锁余量 60 s、应用后保持 180 s、重投 10 s × 12、宽限 10 s、墓碑 600 s、发件箱条目上限 10 min、账本容量 64）都是 `BattleRedis` 的代码常量，不开放配置，约束关系由单测钉住。
- **已知残余**（规格 §10.5）：账本满 64 被淘汰的局若再被投递会重复发奖（只在 Redis 长期不可用时）；旧直投路径上任一币种入账失败（封禁 / 溢出）让整笔延后，在线时多半最后被判废（收件箱路径只跳过被封的币种，其余照常入账）；
  Redis 丢数据会丢在途结算与锁（部署要求开 AOF）；咨询性读的主从约束见 §6。冻结侧另有几处有界的窄窗口（备战写锁晚到会把锁留到备战 TTL；确认事件的期限没有上界；
  同 epoch 沿用一个复核还在途的重建冻结时新实例不再复核），都由期限与 reaper 兜底。

### 4.24 匹配（game-match，批次 6.4）

mmorpg：`go/match`（排队 / 凑单 / gather / 补签 / 评分 / 切磋 / 帮会活动开战，与组队同进程；票据与队列在 Redis、评分在 Redis 两层幂等 Lua、结果事件走 Kafka `match-results`、推送走 Kafka gate-cmd）。
Java 版是独立进程 game-match，规格与逐条出处见 `docs/porting/match-spec.md`（有意差异 M1–M33、照搬的基线怪癖见 PARITY「匹配」「切磋」「战斗票据补签 179」「帮会活动开战」四行，
整队开战的 game-team 一侧见 §4.16 与 PARITY「组队」行）。客户端可见的部分——10 个消息号的应答形状、判定顺序、tip 码与 `parameters[0]` 的中文串、推送与顺序、可见时限、分队与站位顺序——与基线逐字节相同；
服务端内部（进程划分、传输、键空间、脚本形态、评分存储、线程模型）按 Java 方式重做。
观战的 match 侧（163 / 164、观战标记、可观战索引、开局前清退观众）与跨区 1V1 随批次 6.5 补上，单列在本节末的 §4.24.1；下面各条里标「6.5 起」的是它对 6.4 的改动。

- **进程与入口**：Spring Boot servlet 应用（Servlet 容器只挂 actuator 与 dev 管理口）+ Dubbo Triple 提供方，Dubbo 端口 20888（`GAME_MATCH_RPC_PORT`）、管理端口 18113（`SERVER_PORT`）。
  group `match` 上导出三个接口：`ClientMessageService`（gate 把 `MatchService` 的 10 个号 148 / 151 / 152 / 153 / 154 / 156 / 157 / 163 / 164 / 179 整体转来，`game.dubbo.match-url`，`handle` 不重试）、
  `MatchTeamService`（game-team 的整队开战端口，§4.16）、`MatchInternalService`（帮会活动开战，4.6 的 game-guild 调）。它自己是 game-scene `SceneBattleService`（备战 / 取消）与 game-battle
  `BattleNodeService`（建房 / 销毁 / 补签）的调用方，都按 Redis 节点目录直连、`retries = 0`，用到时才建引用——启动不依赖 game-scene / game-battle 在场。
- **派发与应答规则**（`dispatch.MatchDispatcher`，每个号一个 `MatchMethodHandler`，十个方法缺任何一个处理器拒启）：身份只取 `SessionContext.player_id`，请求体里的 player_id 一律忽略；
  Dubbo 线程解析后投递到有界工作池 `match-worker`，截止 = 受理时刻 + `request-budget`（4500 ms，含排队）；156 / 154 不涉及 I/O，当场回（6.4 期间 163 / 164 也是当场回的临时应答——in-band 1006 / 空列表；6.5 起换成真处理器，不再当场回）。
  处理器可以经 `MatchMethodHandler.executor()` 自带执行器（缺省 null = 共用 `match-worker`；6.5 的 163 用它跑在虚拟线程上，§4.24.1）：派发器每次派发读一次，执行器拒收与「轮到执行时预算已用完」都走该处理器的 `onOverload()`，与工作池满同一个口径。
  业务结果全部 in-band；148 的应答是 Empty，成功不回包；请求体解析失败、未知号、处理器抛未分类异常回信封 1003；工作池满（163 是在途已满）或排队超预算时 157 / 152 / 151 / 179 / 163 回 in-band 16004 `服务器繁忙,请稍后再试`，
  只能用信封的 148 / 153 / 164 回信封 1003。gate 调 game-match 失败或超时同样是带请求号的信封 1003。
- **Redis 键**（全部经 `RedisKeys`，共用一个 hash tag `{match}`：票据与队列同槽，入队、取消、弹组、回队首、切磋的发起与消费都各用一段 Lua 原子完成；只有 game-match 写这些键）：

  | 键 | 形态 | TTL |
  |---|---|---|
  | `game:{match}:index` | SET：活跃队列的注册集（成员 = 队列键全文，代替 SCAN） | — |
  | `game:{match}:queue:<mode>:<config>` | LIST：等待序，成员 = player_id；队尾入队、回队首用 LPUSH。`config` 不校验，每个值一条队列 | — |
  | `game:{match}:rank:<mode>:<config>` | ZSET：队列的评分镜像（分数 = 入队时评分 × 100），成员集合恒等于队列的 | — |
  | `game:{match}:lock:<mode>:<config>` | STRING：凑单锁（值 = 实例 id，按持有者释放）；只是效率手段，正确性靠弹组脚本 | 10 s |
  | `game:{match}:ticket:<pid>` | HASH：`ticket` / `mode` / `config` / `state` / `enqueued_at_ms` / `zone_id` / `queue_key` / `rating_centi`，另有 `team_id` / `battle_id` / `not_before_ms`；每人至多一张 | queued 6 h、matched 按人数 42–96 s、ready 60 s |
  | `game:{match}:pop:<token>`、`game:{match}:requeue:<token>` | STRING：弹组 / 回队首的重放标记（Java 独有） | 60 s |
  | `game:{match}:challenge:<id>`、`challenge-target:<pid>`、`challenge-done:<id>` | 切磋记录（HASH）、目标的待应答占坑（STRING）、消费墓碑（HASH，Java 独有） | 60 s |
  | `game:{match}:battle:<battle_id>` | HASH：战斗落点记录，`a` = 第几次尝试、`pb` = game-match 自有 proto `BattlePlacement`；6.5 起同时充当观战记录 | 3780 s（一局最长 3600 + 备战 120 + 收尾 60） |
  | `game:{match}:watching:<pid>` | STRING：观战标记（批次 6.5，§4.24.1），值 = 这次 AddObserver 的完整原件（`observer-v1:` 前缀），一律按值删 | 同落点记录 |
  | `game:{match}:watchable` | ZSET：可观战索引（批次 6.5，§4.24.1），成员 = battle_id 无符号十进制，分数 = 落点的 `created_at_ms` | —（读路径与清扫按分数判过期） |

  只读别人的键：在线目录 `game:presence:*`、位置记录 `game:location:*`、节点目录 `game:nodes:battle:0` 与 `game:nodes:scene:<zone>`、战斗锁（只经 `BattleLockReader` 做 EXISTS，咨询性读，权威在 scene 的备战写锁，§4.23）。
- **脚本与可重放**：票据与队列共 15 段 Lua（`ticket.TicketScripts`，由 `RedissonTicketStore` 执行）——`S_STATUS`、`S_HEAL`、`S_JOIN`、`S_CREATE_GROUP`、`S_CANCEL`、`S_SNAPSHOT`、`S_DROP`、`S_POP`、
  `S_READY`、`S_EXTEND`、`S_DEL`、`S_DEL_GROUP`、`S_REQUEUE`、`S_PRUNE`、`S_LOCK_RELEASE`；落点的 `S_PLACE` 在 `RedissonPlacementStore`，切磋的三段在 `ChallengeScripts`，观战的 11 段在 `spectate.SpectateScripts`（6.5，§4.24.1）。全部脚本（含只读的）读主库；
  脚本只碰经 `KEYS` 传入的键；时间一律取 Redis `TIME`（等待时长夹到 ≥ 0）。Redisson 超时会把 EVAL 原样重发（§6），每段可变脚本都按可重放设计：建票按票号认出「这就是我上次写的」；
  弹组与回队首按调用方给的 token 写标记——这两段的 CAS 条件在第一次执行之后还能重新成立（弹出的人会回队首、回了队首的人会再被弹出），只看票据状态认不出重放；其余各段靠 CAS 条件不再成立。
  所有票据写都带 ticket id 做 CAS；先判定（只读）后写，入队类脚本先写队列后写票。调用在发出之前截止已过时不发命令、直接抛，所以补偿路径上的票据调用一律给新的截止。
- **票据状态机**：`queued`（在队列里，6 h）→ 被弹组置 `matched`（TTL = `MatchBudgets.matchedTicketTtlSeconds(n)`：42 / 48 / 54 / 60 / 66 s，10 人 96 s，就是 scene 的备战期限）→ 开局成功置 `ready`
  并写 battle_id（60 s）→ 过期；开局失败时幸存者回 `queued`（回队首、`enqueued_at_ms` 不动）、肇事者删票。PVE_SOLO、整队、活动不入队，直接建 `matched` 票；切磋不建票。
  GetQueueStatus 把三态映射成 QUEUED / MATCHED / READY，没有票是 NOT_QUEUED。残留的 ready 票与「是 queued 却不在队列里」的孤儿票在下次排队 / 预检时按票号自愈。
- **排队 157 / 148 / 153**（`queue.QueueService`）：157 的判定顺序同基线（身份 → 模式与人数 → 战斗锁 → 票据自愈 → 位置 → 建票）；Java 另在读位置之后、建票之前加三道闸（发号租约已丢失、PVE_SOLO 且租约无效、
  PVE_SOLO 且开局许可为 0，都回 16004、不建票），不改变前面各步的先后；入队前经 `match-db` 读评分（失败回落 1500）。148 的各种结局对客户端都是成功；153 的 `queued_seconds` 用同一次读出的 Redis 时间算。
- **凑单**（`matcher.MatcherRunner` / `QueueMatcher` / `GroupPicker` / `Tolerance`）：单线程 `match-matcher` 每 500 ms 一轮（`scheduleWithFixedDelay`，每轮 `try/catch Throwable`）。
  每轮先判三种暂停（battle 目录里没有可分配的条目或读失败 / 发号租约无效 / 开局许可已满；暂停的一轮不读注册集、不抢锁），再读注册集，对每条队列抢锁（10 s）→ 读长度 →
  取前 256 人的快照与各人票据 → 按「锚点 + 评分容差」挑一组（至多 32 个有效锚点；候选是快照里除锚点外的全部成员，评分模式按分差升序稳定排序；容差 100 起、每等 5 s 加 100、封顶 1000、等满 90 s 不限）→
  `S_POP` 原子弹组（核对每人仍在队列、仍是 queued、票号相符、退避已到，全部满足才摘出并置 matched）→ **弹出之后第一句就是把计划交给开局管线**。校验时有战斗锁的删票出局，位置是重连租约的本轮跳过、
  登出或无记录的删票出局，无肇事者失败后带退避（`requeue-backoff` 2 s）回队首的票暂不参与。预算：一条队列的读与剔除共用一个等于锁 TTL 的截止，剩余不足十分之一时正常收手；
  弹组每次尝试 2.5 s 的独立预算，结局不明用同一个 token 重发一次，所以一条队列最坏耗时 = 锁 TTL + 5 s。凑不满且非空的队列每 30 s 做一次只看票据的残项清理。
  多实例按队列加锁并行，抢不到锁的实例把自己那份队列 gauge 置 0（看板按实例求和）。
- **开局管线**（`gather.GatherPipeline.run(GatherPlan)`，五个入口——凑单、PVE_SOLO、切磋、整队、活动——汇入同一条管线，失败策略由入口给：回队首 / 全删 / 没有票）：每次开局跑在一个**虚拟线程**上
  （`VirtualThreadGatherLauncher`，`match-gather-N`），代码写成直线式、每跳 `future.get(剩余预算)`，与基线逐段对照；全局在途上限 `gather-max-inflight`（256），拿不到许可即 `overloaded`、无副作用。
  步骤：发号（或用活动预发的号）→ 从节点目录随机挑一个可分配的 battle 节点，同一次 Redis 时钟读数定出战斗期限（+ 300 s，即 177 的 `expire_at_ms`）与备战期限（+ matched TTL）→ `GatherHooks.beforePrepare`
  （开局前清退观众；6.4 是空操作，6.5 起由 `SpectateGatherHooks` 实现，§4.24.1）→ 分队（5V5 重读评分蛇形分队，其余按下标）→ 按成员顺序**逐人串行**定位持有者并 `prepareBattle`（3 s）→ 配表指纹比对（`table-fingerprint-mode`）→ 种子与
  `created_at_ms` → **建房之前写落点记录**（写不进去不开局）→ `createBattle`（5 s；节点级拒绝 `NOT_ALLOCATABLE` 时按（节点号，实例）排除后换节点重试一次并改写落点）→ 全员 `S_READY` → 补写落点 →
  `GatherHooks.onStarted`（6.5 起：把这一场登记进可观战索引）。钩子抛异常只记日志、不影响开局，失败路径不调 `onStarted`。177 / 143 由 battle 发（§4.22），match 不发。
- **补偿**（`gather.Compensation`，固定次序：续期 matched 票 → 对「已冻结 ∪ 备战结局不明」的人逐个 `cancelBattlePrepare` → 按入口策略处置票据 → 删预写的落点记录）：备战的应答是 tip ≠ 0、`NOT_HERE`、`OVERLOADED`
  时该玩家是肇事者且不发取消（scene 保证零痕迹）；传输失败、超时等结局不明的同样判肇事者，但补发取消。取消发回备战时记下的那个节点，不按位置重新解析（人可能已经移出场景，重新解析会漏发）。
  建房的结局分四类：节点级拒绝与「已受理但明确拒绝」（`create_rejected`）不发销毁；**请求确定没有送达**（`RpcFailures` 判 `NOT_SENT` 且地址是本次目标，`create_not_sent`）不发销毁、直接按没建房补偿；
  其余（超时、应答残缺、连上之后断开）按「可能已建房」先 `destroyBattle`，成功才解冻，销毁也失败则不解冻、不动票据、保留落点记录（`create_failed_room_alive`，由备战期限与 matched TTL 自愈）。
  备战 / 取消的调用超时是 3 s，小于 scene 一条写锁脚本的最坏耗时 4.2 s——按裁决不加长：超时即结局不明、补发取消，scene 在写锁在途时收到的取消会延后到写锁完成再删锁（§4.23）。
- **出站与直连客户端缓存**（`port.NodeCalls` / `NodeClientCache`）：三份 `NodeRpcClients`——`scene-battle`（备战 / 取消）、`battle-node`（建房 / 销毁）、`battle-placement`（补签直拨专用，只按地址缓存）。
  拆开的原因：底层缓存的键只有地址，同一地址上实例号不同就销毁旧引用重建，被销毁的引用上在途的调用当场失败；补签拿落点记录里的旧实例号、开局拿目录里的新实例号，共用一份时 battle 原地址重启后
  两边会互相顶掉对方正在用的引用。补偿的取消与回滚的销毁带着「先前记下的目标」发，经 `callRemembered` 复用该地址上现有的引用。守护线程 `match-rpc-sweep` 每 60 s 清掉空闲 ≥ 360 s 的地址。
- **落点记录与补签 179**（`placement.*`、`reissue.BattleTicketReissue`）：落点记录比基线多存 battle 的实例号与 rpc 地址，`S_PLACE` 单调写（尝试号 ≥ 已存值才写），`created_at_ms` 取 Redis `TIME`、
  `player_names` 是角色名按成员顺序（6.5 的观战列表直接用；落点 HASH 的字段名与损坏判据在 `placement.PlacementRecords`，179 只看 `pb`，观战读路径另核对 `a` 字段）。补签在工作线程上按**记录里的地址**直拨 `issueBattleTicket`（至多 3 s），调通了原样透传 battle 的裁决；没有记录回 1005；
  判房间已死回 1005 要三条证据同时成立——直拨的请求确定没有送达、目录里同号节点已换实例、对原地址的 TCP 建连探测明确被拒绝 / 不可达（`TcpConnectProbe`，上限 300 ms）；其余没调通一律 1003。
  先直拨而不先查目录，是因为 battle 丢租约后停止发布目录但不作废在打的房间（§6）；超时不判死，是因为 1005 会让客户端永久放弃这一局。6.5 的观众 RPC 复用 `PlacementDialer`，并给它与 `BattleNodes.lookup` 各加了一个带硬截止（`Deadline`）的重载（§4.24.1）；179 仍走不带截止的旧重载，行为不变。
- **评分存储与对局结果流**（`rating.*`）：规则照搬基线（K = 32、队伍取平均分、平局 0.5、回合打满 30 按平局、只计 1V1 / 5V5、下限 0、两位小数、新号 1500）。存储是 MySQL 两张表（game-pbmysql 启动时自建，
  db-migrations M11）：`match_rating`（每人一行，评分 × 100 与局数）、`match_rating_applied`（每局一行的入账标记）。`RatingStore.apply` 一局一笔事务：先插入账标记（撞主键 = 已入账，回滚）→
  按玩家号升序补出缺失的行并 `SELECT … FOR UPDATE` → 算 Elo → 逐人更新 → 提交；死锁 / 锁等待超时整笔重跑至多 3 次。一局要么全员落账、要么都不落账。
  对局结果来自 Kafka topic `<ns>-battle-result-g<代次>`（缺省 `game-battle-result-g<代次>`；game-battle 生产，§4.22；主人是 game-match：缺就建 3 分区、核对分区数、把保留期校正到 7 天）。`BattleResultConsumer` 一条专用线程 `match-rating-consumer`，
  消费组 `<ns>-match-rating`（缺省 `game-match-rating`），从最早位点开始、关自动提交，逐条入账成功才 `commitSync`；可恢复的库故障暂停全部分区、1 s → 30 s 退避后重试原记录、不跳过（gauge `game_match_rating_consumer_paused`）；
  解不出的消息与被数据库判为数据错误的局写毒丸日志 `game.match.rating.poison` 后跳过（分别计 `decode_error` / `rejected`，任何增量都该告警）。入账标记保留 30 天（`RatingCleanup`，每小时分批清）：
  必须比结果消息在 topic 里的最长寿命（保留 7 天 + 滚段周期约 7 天）活得久，否则从最早位点重放时会重复入账——改 topic 的保留期或声明 `segment.ms` 时要一起重算。
  读评分（排队与 5V5 分队）经 `JdbcRatingReader` 在有界的 `match-db` 池上执行，任何失败回落 1500、永不抛；虚拟线程里不直接跑 JDBC。评分不下发客户端。
- **切磋 152 / 151**（`challenge.*`）：发起时只做咨询性检查、不冻结任何人；`S_CH_INVITE` 把「目标的待应答占坑 + 写记录」一次原子完成，156 经 `PlayerPushes` 推给目标，确认发出（`SENT`）才算成功；
  应答时 `S_CH_CONSUME` 一次性消费记录（带请求 nonce 的墓碑让重发原样返回），并发的两条接受只有一条成功；接受后先给双方各推 154 true 再开局（名单 [发起者, 应战者]，不带票据、不计分），
  开局失败在 `match-push` 上各补推一次 154 false——先等两条 true 都有了结局再发，保住先后。
- **整队开战与帮会活动开战**：两个入口共用逐成员预检 `precheck.MemberPrecheck`（每人依次 在线 → 战斗锁 → 位置 → 票据，首个失败即结果，各入口自己映射成 team 段 tip 或活动的拒绝枚举）与原子建全员票的
  `team.GroupTickets`（`S_CREATE_GROUP`：任一人已有别的票就一张都不建，返回名单序第一个冲突者；结局不明时用独立 3 s 预算按本次票号回滚）。`MatchTeamService`：`checkTeamMatch`（人数 + 预检，
  附开战锁时长）、`createTeamTickets`、`queryTeamMatchIntent`（按请求号查落库的开战意图）、`runTeamGather`（长挂，future 在开局结束时完成）；调用方把这一跳肯等多久经 Dubbo 附件 `game-budget-ms` 带上，提供方的本地截止不晚于它，
  到达时已过期就什么都不写（建票回 `EXPIRED`）。`MatchInternalService.startActivityBattle` 的业务拒绝都在应答的 `reject` 里，battle_id 预先发号、同步回给调用方，开局异步；调用方（game-guild）与活动结果的消费随 4.6。
- **启动门禁与停机**（`MatchConfiguration` / `lifecycle.MatchStartupChecks` / `MatchLifecycle`）：启动次序由 bean 依赖钉住——运行模式与 `game.match.*` 自身校验 → `GAME_DUBBO_SECRET` → 配置表
  （`pve-team-size-by-config-id` 的副本号必须在 Dungeon 表里）→ 预算断言（各跳超时不超过上限——备战 / 取消 / 销毁 / 补签 3 s、建房 5 s，matched TTL 表等于 42 / 48 / 54 / 60 / 66 / 96、5 人开战锁 ≤ 110 s、
  Redis 单条命令最坏耗时 ≤ 6100 ms）→ 占 `NodeTypes.MATCH` 发号租约 → 建评分表 → 导出 Dubbo → 起凑单 → 起观战清扫（6.5 起）→ 起评分消费（同步核对一次 topic：契约不符拒启，Kafka 不可达告警后照常启动、后台每 30 s 重试）。
  别的包的 bean 都是硬依赖，少装一包拒启。就绪日志「match 已就绪」是本机切片的就绪判据（脚本只认这个子串；6.5 起整句是「match 已就绪：Dubbo 已导出，凑单、观战清扫与评分消费已启动」）。停机：停凑单（等当前一轮）→ 撤 Dubbo 导出 → 排空 `match-worker`
  （6.5 起同时并行等在途的 163，至多 5 s）→ 停观战清扫（6.5 起，当场中断）→ 有界等待在途开局（10 s，超时放弃：
  票据按 matched TTL 自愈、scene 按备战期限解冻）→ 停评分消费 → 交还租约、关直连客户端。6.5 之后的次序与预算口径见 §4.24.1「停机」。启动的后两步在启动线程上、停机各步在关停线程上，两者可能同时在场：「判停机 → 起凑单」与「置停机 → 停凑单」经同一把锁串行，刚启动完就收到停机信号也不会留下一个还在弹组的凑单；
  评分消费的启动（要同步核对 topic）不放在锁里，起完发现停机已经走过就自己补停，这种情况下不打就绪日志。
- **发号租约的两种失效**（battle_id 与 challenge_id 取 `NodeTypes.MATCH` 上的雪花，§9）：**续期滞后**（Redis 抖动或中断）时发号失败、凑单暂停（`paused_no_lease`）、PVE_SOLO / 整队 / 活动在建票之前就拒，
  其余入口照常，恢复后自动继续；**真正丢失**（号被别的实例占走）不会自愈——存活探针失败、由 K8s 换进程（§6），在那之前健康组件 `matchLease` 报 DOWN（`/actuator/health` 503）、`game_match_lease_lost = 1`、一条 ERROR，派发层对 157 与 152 当场回 16004
  （不让票据入队后永不成局），凑单永久暂停，取消 / 查状态 / 补签照常；本机切片没有编排层，要手工重启。基线在这里是进程退出重启。
- **dev / test 管理口**（管理端口，Java 独有）：`GET /admin/match/dev/rating/{pid}`（robot 断言评分）与 `POST /admin/match/dev/activity-battle`（契约 protobuf 字节进出，与 Dubbo 提供方同一个实现，
  建的是正常房间）。鉴权同 game-trade 播种接口（`MatchAdminAuthFilter`：令牌没配 503 → 令牌不符 401 → 操作人不合法 400 → 运行模式不是 dev / test 403），每次调用写审计日志并计数。
- **配置**（`game.match.*`）：`worker.threads` 16 / `worker.queue` 1024、`request-budget` 4500 ms（须在 [500 ms, 4500 ms]，小于 gate 调它的 5 s）、`matcher.interval` 500 ms、`matcher.lock-ttl` 10 s、
  `ticket-ttl` 6 h（须大于 96 s）、`ready-ticket-ttl` 60 s、`challenge-ttl` 60 s、`rating.enabled` true、`rating.tolerance.*` 100 / 5 / 100 / 1000 / 90、回合上限不是配置，取副本表（`PlayModeCatalog.roundLimit`）、
  `rating.consumer-group` 缺省不配（yaml 里也不写），由代码 `KafkaNames.matchRatingGroup()` 给出 `<ns>-match-rating`（缺省命名空间下即 `game-match-rating`；显式配置的值原样用，不带 `<ns>-` 前缀时装配处 WARN）、`pve-team-size-by-config-id` `{1: 5}`、`table-fingerprint-mode` warn（off / warn / enforce，写错拒启）、`gather-max-inflight` 256、`requeue-backoff` 2 s（[0, 60 s]）、
  `kafka.{bootstrap-servers, topic-generation, replication-factor, init-timeout}`（`${GAME_KAFKA_BOOTSTRAP_SERVERS:127.0.0.1:9092}` / `${GAME_BATTLE_RESULT_TOPIC_GENERATION:1}` / 1 / 10 s）；
  6.5 的 `spectate.sweep-interval` 10 s（> 0 且是整毫秒）与 `spectate.max-inflight` 128（≥ 1），不合法拒启。
  各跳超时、matched TTL 公式、补偿续期、开战锁余量、落点记录 TTL 是 `MatchBudgets` 的代码常量，不开放配置——它们出现在跨进程不等式里（battle 的确认补发窗口、scene 的锁余量、game-team 的开战锁与收尾截止），
  改一处要连带核对，单测与启动断言直接引用。Redis 库 12，MySQL 库 `<ns>`（缺省 `game`）。
- **已知残余**（规格末尾「遗留与残余风险」）：179 在共用工作池上同步等直拨至多 3 s，battle「连得上但不应答」时并发补签能占满工作池；开局选 battle 节点时同步读目录、没有本地截止；
  157 建票结局不明后的回滚没有独立预算；非 SQL 的确定性异常会让评分消费所在分区停住；按兜底日志回灌超过 30 天的旧结果会重复入账；`RpcFailures` 的判定依赖 Dubbo 3.3.6 的异常形态（失效方向安全）；
  256 个在途开局没有压测。部署约束（后端重启后的重连、读路由、代次一致）见 §6。

#### 4.24.1 观战的 match 侧与跨区 1V1（批次 6.5）

> **已修订（2026-12-25）**：下面写的是批次 6.5 落地时的做法，之后改过四处，以这里为准。
>
> 1. 打开全球匹配（`game.match.global.enabled=true`）以后，观战标记、许可与恢复都在 SQL 里（`SqlSpectateStore`、`GlobalWatchAuthority`）；下面的 Redis 标记与脚本只在没打开时用。
> 2. 没打开时，标记的值是那次 AddObserver 的完整原件。重看、换场、开局前清退都拿原件去取消，拿到取消证明才删标记，拿不到就留着；同一场重看也先取消旧的。
>    见 [local-watch-original-20261027.md](../porting/local-watch-original-20261027.md)。
> 3. 落点、标记的 TTL 与过期分界都是 3780 秒。打完的局由 `GatherHooks.onEnded` 当场从列表与随机选场里摘掉，不等到期。
> 4. 164 组好的一页在每个副本留 1 秒；赛事局排最前，高段排位最多占半页（不少于 10 席），其余按开局先后。

mmorpg：`go/match/internal/logic/{watchbattlelogic,listwatchablebattleslogic,spectate}.go`（163 / 164、观战标记、可观战索引）、`gather.go` 里的两个观战钩子、挂在凑单上的兜底清理。
Java 版放在 game-match 的 `com.game.match.spectate` 包，不新增进程、不新增第三方依赖；规格与逐条出处见 `docs/porting/spectate-spec.md`（有意差异 W1–W20、X1–X8，照搬的基线怪癖 BW1–BW10 见 PARITY「观战」「跨区 1V1 匹配」两行）。
观战的房间侧——AddObserver / RemoveObserver、177(OBSERVER) / 161 / 158 / 166、165、每房 20 人——在 game-battle（§4.22）；match 侧只有两个客户端号 163 WatchBattle 与 164 ListWatchableBattles，加上开局前清退观众。
客户端可见的部分——163 的判定顺序、16004 / 16014–16019 与九条 `parameters[0]`、成功只回 `battle_id`、164 的条数收口 / 排序 / 懒剔除后不补齐、换场与「重看同一场」的区别、
「先观战后排队允许、先排队后观战拒绝」的不对称互斥、开局前清退推 166 REMOVED——与基线逐字节相同；基线靠「先查后写 + 事后复查」拼出来的几处改成单段 Lua，差别只在竞态、故障、过载或很窄的时间窗里可见。

- **键**（与票据、落点记录同在 `{match}` tag，见上面的键表）：观战标记 `game:{match}:watching:<pid>`——值带本次请求的 nonce（每次抢标记生成一个），删除一律按值，所以同一玩家的两条并发 163 不会删掉对方刚抢到的标记；
  它只是「可能在观战」的提示，TTL 360 s（≥ 战斗最长时限 300 s），同值重放不续期。可观战索引 `game:{match}:watchable`——全服一把、不分 zone，没有 TTL，过期分界 = Redis `TIME` − 360 s（分数严格小于分界才算过期），选场、列表、清扫同一口径。
  观战记录就是 6.4 的落点记录（只读，外加两种有条件的删除）。战斗锁不在 `{match}` slot（6.3 拥有），所以锁检查进不了脚本，靠登记之后的复查兜底。
- **脚本**（11 段 Lua，`SpectateScripts`，由 `RedissonSpectateStore` 执行；全部以读写模式执行 = 读主库，时间取 Redis `TIME`；玩家号、战斗号、成员在 Lua 里只当字符串）：
  `S_W_ENTRY`（一次往返读「有没有票据」与标记值）、`S_W_ACQUIRE`（票据存在 → queued；标记值相同 → ok，即重放；标记存在 → busy；否则 `SET PX 360000` → ok——把基线「先查票据、后 SETNX」合成一步）、
  `S_W_RELEASE`（值相符才删）、`S_W_MARKS`（批读一组玩家的标记，开局清退用）、`S_W_READ`（原子取「成员是否在索引里、落点的 `a` 与 `pb`、TIME」）、`S_W_RECORDS`（批读落点，164 用）、
  `S_W_PICK`（只在未过期区间里按 Java 侧给的随机数取一个：过期成员不可能被挑中）、`S_W_EVICT`（四种模式——`invalid` 只摘成员；`missing` 落点不存在才摘、**永不删落点**；`dead` 落点的 `a` 等于给定 attempt 才连落点一起删，被改写过就不动；
  `stale` 成员的分数过期才连落点一起删）、`S_W_PUBLISH`（落点的 `a` 等于这次开局的 attempt 才 ZADD）、`S_W_SWEEP`（按分数摘过期成员，不动落点）、`S_W_LIST`。唯一的普通命令是清扫采样用的 ZCARD。
  两条顺序不变量：先有最终落点、再进索引；读到落点缺失时只摘成员、不删落点（落点可能是读之后才预写的，删掉它 179 就失去定位）。可变脚本都能被 Redisson 原样重发；只有 `S_W_ACQUIRE` 挡不住「调用方放弃并释放之后才到的那一遍重发」——
  存储在放弃等待而命令还在路上时，等它有了结局再按值释放一次，这只是收窄，漏掉的标记留到 TTL。
- **163 的流程**（`WatchBattleService`，直线式代码与基线逐行对照；判定顺序本身就是客户端契约）：身份 → `S_W_ENTRY`（持票，任意状态 → 16014）→ 战斗锁（有 → 16015）→ 收拾旧标记：值非法就删；显式重看同一场只删标记、**不发** RemoveObserver
  （否则给仍活着的旧会话推一条假的 166，重推 177 / 首帧由 battle 的幂等分支负责）；换场或随机先**同步**对旧场 RemoveObserver、再删标记（迟到的 Remove 会把随机重挑到同一场的新登记摘掉）→ 在线目录严格读（没有条目 → 16019）→
  选场循环（指定一轮；随机两轮、每轮至多 3 挑）：`S_W_READ` → `S_W_ACQUIRE`（**先写标记、后登记**，之后才开始的开局一定读得到并清退）→ `addObserver`。结局：成功则复查票据与战斗锁（两条虚拟线程并行；读票失败按无票，读锁失败或等超时按有锁），
  命中就异步发 RemoveObserver、删标记、回 16014；battle 回「房间不存在」或直拨判死 → 删标记，这一场在建房窗口内（读落点的那一刻还没公开，且距 `created_at_ms` 不超过 22.2 s——开局从写落点到最后一次建房的最坏耗时）不剔除，
  窗口外按 attempt 守护剔除、随机换下一轮；其它拒绝与「确定没送达」删标记、回 16018；**结局不明时保留标记**（battle 可能已经登记了这名观众，留着它下一次开局清退才摘得到他），不补发 Remove。
  观众路由（`BattleRouting` 的 session / gate 节点号 / gate 实例 / zone）经 `BattleRoutings.gatePart` 全部取在线目录，与 battle 推 177 的目标一致；scene 字段留空。
- **观众 RPC：直拨与判死**（`ObserverDialer` / `DefaultObserverDialer`，包着 6.4 的 `PlacementDialer`，用补签直拨那一份客户端缓存）：按**落点记录里的地址**直拨 battle，不重试、永不抛，结局四分——`Replied`（调通了，按 battle 的 tip 处理）、
  `Dead`、`NotDelivered`（请求确定没送达、但判不了死）、`Unknown`（超时、连上之后断开、对端回了传输层错误）。判死与 179 共用三条证据：请求确定没有送达 + 节点目录里同号节点已换了实例 + 对原地址的 TCP 建连探测明确被拒绝 / 不可达；
  先直拨而不先查目录的理由同 179——battle 丢租约后停止发布目录但不作废在打的房间，照样能登记观众。带硬截止的重载 `dial(placement, timeout, hardStop, call)`：进来时截止已过不发调用，交给出站口的超时 = min(超时, 截止的剩余)，
  本地等待不再另加余量，没送达之后的目录读（`BattleNodes.lookup(…, Deadline)`，至多 min(1 s, 剩余)）与探测都夹在截止之内，**到点一律按「没调通、不判死」返回**——时间不够永远不会被当成「这一局没了」。
  夹不住的只有「发调用」这一步本身：它在调用线程上同步执行，靠出站口不阻塞的契约（`NodeClientCache` 清扫销毁空闲引用时短暂占着同一把锁，没有实测；「锁内摘表、锁外销毁」归 7.6）。
- **164**（`WatchableListService`，在 `match-worker` 上，只有 Redis 操作）：`S_W_LIST` → 先凭成员与分数判非法 / 过期 → 其余一次 `S_W_RECORDS` 批读落点 → 按索引次序组摘要（`BattleWatchSummary` 从 `BattlePlacement` 原样映射）→ 应答组好之后一批异步剔除。
  读索引失败回信封 1003；批读失败或某条落点损坏只是跳过、不剔除（列表变短，不回 1003）；剔除后不补齐条数；空列表照常回包。
- **开局钩子**（`SpectateGatherHooks`，实现 6.4 的 `GatherHooks`，跑在开局的虚拟线程上；五个入口都经过）：`beforePrepare` 先一次批读全员的观战标记（至多 1 s；读失败整次跳过清退、标记不删），再按名单逐人串行——读落点 → 在就 RemoveObserver → 按读到的原值删标记，
  每人一个 3 s 的截止由这三步共用（matched TTL 公式里每人 3 s 的那一项就是它），所以 `beforePrepare` 的总上限 = 1 s + 有标记的人数 × 3 s；任何异常都吞掉，**永不阻断开局**，开局随后失败也不恢复观战。
  管线在这一步之前就失败的（发号失败、没有可分配的 battle 节点）与拿不到在途许可的过载收尾不调钩子。`onStarted` 在全员置 ready、落点同值补写之后调，按 attempt 公开（至多 1 s，尽力而为、不重试）；失败的场次永远不进索引。
- **清扫**（`SpectateSweeper`，守护线程 `match-spectate-sweeper`，`scheduleWithFixedDelay`、每轮 `try/catch Throwable`）：每 `spectate.sweep-interval`（10 s）一轮，`S_W_SWEEP` 摘掉过期成员并用 ZCARD 采样 `game_match_watchable_battles`，两条命令各等至多 3 s；
  第一轮在一个间隔之后。读路径已按分数过滤，间隔只影响残留成员的数量（基线是每 500 ms 挂在凑单上）。多实例各跑各的、不抢锁，幂等。它自己不带生命周期，由 `MatchLifecycle` 启停。
- **线程与预算**：163 每个受理的请求一条虚拟线程（`SpectateExecutor`，全局在途上限 `spectate.max-inflight` 128）——163 最坏串两跳各 3 s 的 battle RPC，放在 16 线程的 `match-worker` 上，一个慢 battle 节点就能把排队与取消挤成过载。
  许可在 Dubbo 线程上当场试拿（不阻塞、不排队），拿不到即回 in-band 16004；拿到之后的任何出口都归还。整请求一个截止（受理时刻 + `request-budget` 4500 ms，小于 gate 调 match 的 5 s，保证 match 先给出 in-band 应答），每次 Redis 读写只等到它；
  两跳 battle RPC 各有更早的硬截止——换场的 Remove 是请求截止 − 1.2 s，登记的 Add 是请求截止 − 0.2 s，超时都取 min(3 s, 硬截止的剩余)；换场要发 Remove 而剩余不足 2.2 s、或登记前剩余不足 1 s 时不发一个注定超时的调用，直接回 16004。
  这两道门槛是代码常量，而 `request-budget` 的合法区间仍是 [500 ms, 4500 ms]：配到 2300 ms 以下启动时打一条 WARN（带旧标记的换场 / 随机观战会因预算不足回 16004，≤ 2200 ms 时恒回；低于 1100 ms 时凡走到登记的 163 都回 16004），不拒启。
  自我清退的 RemoveObserver 另起虚拟线程异步发出（固定 3 s，不占在途许可）；复查的两次读各一条虚拟线程。虚拟线程上不在 `synchronized` 里阻塞（一条集成用例用 JFR 的 `jdk.VirtualThreadPinned` 事件核对等 Redis 的路径不钉住载体线程）。线程表见 §5。
- **停机**（`MatchLifecycle`，日志「停机 n/6」）：停凑单 → 撤 Dubbo 导出 → **排空 `match-worker`（≤ 10 s）与等在途 163（≤ 5 s，辅助线程 `match-stop-watches`）并行** → 停观战清扫（当场中断手上那一轮：清扫是幂等的只删操作，做一半被打断无害）→
  等在途开局（≤ 10 s）→ 停评分消费 → 还租约。163 在自己的执行器上，工作池的排空管不到它，所以要单独等；并行与当场中断是为了加了观战之后第 3–5 步的设计预算仍是 20 s，与 6.4 相同。
  这 20 s 取值与 `spring.lifecycle.timeout-per-shutdown-phase` 相同，但它是设计预算，不是 Spring 的强制截断（Spring 不会打断同步的 `stop()`）；硬期限在进程外、从 SIGTERM 起算——本机切片是 `stop-slice.sh` 的 20 s，
  K8s 上是 75 s（下限按 ops-release-spec §5.4 的公式算，由 `tools/k8s-chart-check.py` 核），compose 整栈是 60 s。等不完的 163：已抢到的标记留到 TTL，客户端按 gate 的超时收到信封 1003。
- **跨区 1V1**：没有新的生产代码路径。排队池与 battle 池全局、zone 取位置记录（6.4）、确认与结算按 (zone, scene 节点号) 加实例或位置记录寻址（6.3）、大厅公告按带 zone 的在线目录寻址（6.2），组合起来就支持两个区的玩家凑成一局；
  game-match 全局部署、不按 zone 起，每个区的 gate 把 `MatchService` 转给同一组 game-match。Java 特有的坑是**同号节点**：scene / gate 的节点号按 zone 租约（§6），两个区的第一台都是 1 号，任何只按节点号查目录、拼频道、拼缓存键的代码都会把区 2 玩家的消息送到区 1 的同号节点，
  而实例过滤会把它丢掉而不是送错——症状是「锁停到 TTL」「公告丢失」。6.5 逐处核对了 6.2 / 6.3 / 6.4 的寻址代码（静态审计，没有发现只按节点号或会话号寻址的地方）并补了同号碰撞的测试钉；本机 `GAME_ZONES=2` 的切片有意让区 2 的 scene / gate 也是 1 号，
  robot `battle-cross-zone` 在这个形态上跑。三种 zone 不要混用：位置记录的 zone（排队、开局、结算）、在线目录的 zone（推送、观众路由）、归属区（建角、存盘、组队；1V1 不读）。
- **已知残余**（规格末尾「遗留与残余风险」）：开局成功后 60 s 的 ready 残留期间 163 回 16014、已结束的战斗留在列表里直到被点中或创建满 360 s（两处都照搬基线，登记为两版同改候选）；自我清退异步，并发开局秒败后立刻重看同一场时新登记可能被迟到的 Remove 摘掉；
  切磋的备战晚于复查时玩家同时是旧场观众与新局参战者（两版相同，客户端靠改连兜底）；AddObserver 超时后 177 仍可能晚到；不是合法 UTF-8 的脏标记按值删不掉、只能等 TTL；battle 整体不可达时 163 每请求一条 ERROR，日志没有限频；
  清扫第一轮在一个间隔之后，启动后头 10 s `game_match_watchable_battles` 读数为 0。

#### 4.24.2 全球结果日志的提交点（2026-10-16 续批）

全球开局带 `placement_operation_id`。房间算出最终回合或整场截止 DRAW 后，固定同一份 `BattleResultEvent`、首次 `finished_at_ms` 和终局帧，经 `BattleResultSink.publishConfirmed` 等到 Kafka 逐消息 `acks=all` 成功，才发送最终 139/150、观战终态、执行个人结算出口和删房。producer 入队或 Redis 写成功都不能完成这个确认。活动局在确认后才更新 Redis 补拉投影，投影失败不改写原结果。

结果未确认时，房间在原逻辑线程保留原事件与原字节，拒绝新行动；补拉与新观众只能看到上一份非终态快照。失败按 1、2、4 秒递增到 30 秒退避，继续重投原结果。UNKNOWN 不能变成另一个输赢或先宣布 ABORTED；显式销毁保留待提交房间，停机只断连、不承诺终局。创建收据的清理同时检查房间是否仍存活，原战斗期限已过也不能把待确认房间的收据清掉。

`BattleResultTopics.ensureDurable` 要求显式副本数至少 3，逐分区核对不同 broker 副本的最小数，topic 级 `min.insync.replicas` 至少 2 且 `unclean.leader.election.enable=false`。match 在装配阶段同步核对，早于 matcher 和 RPC 准入，关闭评分消费也不绕过；既有 RF1 topic 拒绝启用并要求人工迁副本。生产者只有通过核对才发送；无法核对时不会以兜底日志完成全球房间的确认。部署通过 `KAFKA_TOPIC_REPLICATION_FACTOR` 显式传入副本数，单 broker 本地兼容环境不能作为全球结果耐久验收。

这个提交点保护的是胜负、评级和帮会活动结果日志。消费者仍分别通过 TiDB 事务、原 battle_id 与原件摘要幂等落账，Kafka ACK 不代表跨服务同步提交。普通个人资产的完整耐久投递与玩家 SQL 收据闭环须另行实现和验收，不能据本节声称全部战斗资产已强一致到账。多区域真实进程故障与容量验证也不由本机回归替代。

**2026-10-16，R07 Phase A 完成来源归档**：全球房间的 `BattleResultEvent` 新增 `settlements=12` 与 `settlement_format_version=13`（1 为完整个人来源，0 为历史结果）。房间首次固定全体 `BattleSettlementData` 和同一份原始 Kafka 字节；未知确认后重投同字节，确认后 150 与既有 R07 发件箱复用其中的个人结算，不再重算。房间和生产者均拒绝超过 960 KiB 的完整来源，拒绝期间不承诺终局。旧的无确认发布口仍由发送线程序列化。

全球 match 在同一 TiDB 强会话池里用 `match_battle_completion` 与 `match_battle_player_completion` 归档收到的原始完整字节、SHA256、首个位点和全员个人来源，单笔事务提交后才允许 Kafka 位点推进；同 battle 的不同原字节即使解析语义相同也拒绝，完整重复不覆盖首个位点。格式 1 严格核对全体成员、队伍、battle_id、outcome 与 total_rounds；空原件、格式 0 夹带个人载荷、未知版本和超限原件均拒绝。非空历史格式 0 只走旧评分兼容，不补造来源。关闭评分仍运行全球来源消费；评分的 ignored 分支不能跳过归档。

本阶段只归档来源，不启动 SQL 补发、销账或新的资产应用任务；旧 R07 仍是唯一应用来源，Redis 失败、分步骤应用失败、玩家 SQL 收据、归属切换与源快照版本屏障仍是后续缺口，未填写假 owner_epoch/save_seq。上线必须先使所有同组消费者支持来源归档，再启用发格式 1 的 battle；旧消费者会忽略新增字段并提交位点，不能把这种混跑当作已完成归档。后续回灌或切换消费组需要独立迁移和去重方案。

**2026-10-17，重启后 Phase A 定向验收**：隔离副本从干净 `target` 执行 JDK 21、单线程 `clean install`，随后在同一份源码上补跑本机 TiDB 的随机库用例。完成来源 H2 11、真 TiDB 11、消费者 20、消费装配 20、Kafka 生产者 31、房间确认屏障 4，共 97 项实际通过，0 失败、错误或未运行；首轮未开启 TiDB 的报告另留，未计入最终通过数。969 份构建输入（原 968 份模块输入及根 pom）在主仓和隔离副本间 SHA256 全部相同，四个契约/战斗引擎/匹配/战斗 jar 与六类最终 XML 已封存于 `build/r07-source-20261016/java-r07-source-final-proof-20261017.json`。前批 4,282 项通过、313 项既有门控未运行的广测证据单列保留；其后仅 KafkaSink 延后旧发布口序列化的改动由本次定向回归覆盖，未宣称重跑广测。本轮 Java 验收仍不覆盖真实三 broker 完整战斗进程链、多区域故障、个人资产 SQL 收据或全球容量。

#### 4.24.3 评分来源至奖励邮件的真实整链（2026-10-17）

`game-rank` 的 `rank-mail-chain` 集成 profile 只在测试作用域依赖 `game-match`、`game-mail` 与 `game-guild` 的生产实现，专用测试源码位于 `src/test/rank-mail-chain`。普通构建仍使用 `src/test/java`；三个服务的主 jar 是带 `BOOT-INF` 的可执行包，因此集成命令固定为 `mvn -o -B -ntp -Prank-mail-chain -pl game-rank -am -Dtest=RankMailChainTiDbTest -Dsurefire.failIfNoSpecifiedTests=false clean test`，在 reactor 的 `classes` 上编译和运行，不把这些服务加进默认生产依赖。测试进程须显式设置 `MAIL_RANK_TEST_JDBC=jdbc:mysql://127.0.0.1:4000/` 与本机夹具专用 `GAME_DUBBO_SECRET`；缺失直接失败，不跳过。

真实 TiDB 随机库通过原有表登记/迁移入口建表，`RatingStore` 的同一评分事务生成 `RatingRankOutbox`，经真实 Triple `RankProvider` 连续提交游标。用例核对重复评分不重复产出、源未停止或游标未齐不能封榜、停代后后续评分整笔回滚、重复投榜与封榜不增加奖励，再由实际 `RankRewardWorker` 调用 `MailProvider`。故障包装仅扣住第一次已成功提交邮件的回复；重建榜存储和工作器后，原 `reward_id`、附件、到期时间及正文摘要重投，只回原 `mail_id`。邮件通过真实 Triple `MailClientProvider` 和生产 `DomainClientDispatch` 的玩家列表入口可见，其他玩家不可见；传输 HMAC 与领域签名拒绝均实际验证。在线提醒使用明确离线的定位替身，不参与耐久证明。

JDK 21、离线、单线程、两个处理器及 512 MiB 堆执行：集成 `clean test` 的 14 个 reactor 全部成功，整链 1/1 通过、0 失败/错误/跳过；另在未启用 profile 时运行默认 `clean verify`，9 个 reactor 成功、原榜 TiDB 用例 4/4 通过、0 跳过，确认普通打包没有服务测试依赖污染。2,324 份源码与 pom 输入在主仓和隔离副本间 SHA256 一致，报告及产物摘要见 `build/rank-mail-chain-20261017/java-rank-mail-chain-final-proof-20261017.json`。首轮 profile 依赖缺版本、首次夹具 protobuf 解析的受检异常编译失败均保留原日志，修正后才重跑，未修改生产逻辑或放宽门禁。

本机 Triple 虽配置 `127.0.0.1`，Dubbo 3.3.6 实际监听日志是 `0.0.0.0` 的两个随机端口，客户端地址也被框架改为本机网卡地址；不能把本次证据称为严格回环监听或跨主机进程验收。服务没有注册到外部 registry，测试结束关闭引用、服务及模型，独立探针确认自身随机库和两个端口均无残留。验收到邮件持久可见为止，`mail_asset_op` 仍为零；附件领取、scene 实际资产到账、归属切换、跨区域故障与全球容量均不由本用例替代。

## 5. 线程模型

- **gate**：Netty I/O 线程处理编解码与会话；同一会话的消息按到达顺序转发（会话绑定到 channel 的 EventLoop）。
  Dubbo 调用异步完成，回调通过 `channel.eventLoop().execute(...)` 回到会话所在线程。
  **按消息号限频**（C++ `MessageLimiter` 同义）：每个会话、每个消息号一个滑动窗口，上限取 MessageLimiter 表
  （`game.table-dir` 下的 `messagelimiter.pb`，与 mmorpg 同一份配表），表里没有的缺省每秒 3 条；超频回
  `MessageContent{message_id, id, error_message{1008 kRateLimitExceeded}}`、不转发、计非法包（到阈值断开）。
- **scene**：**一个逻辑线程拥有全部场景状态**（Netty `DefaultEventLoop`）。审计记录（资产流水、玩家快照）由逻辑线程攒在玩家身上、
  随下一次存档同一个事务写进发件箱，由 game-data 转发到 Kafka（§4.5），scene 不发。I/O 线程只做解码，把消息投递给逻辑线程
  （每条链路有积压上限，见 §4.2）；阻塞 I/O（MySQL / Redis）在有界的存储线程池上执行，结果再投递回逻辑线程。
  场景状态只在逻辑线程读写，不加锁。
- **scene 场景帧**（`SceneTicker` + `SceneWorld.step`）：20 FPS 定时任务同样跑在逻辑线程上，与客户端消息串行。
  固定步长累加器（夹 ±1s、每次最多补 5 帧，多出的整帧时间只扣不补），帧内异常只记日志、不让定时任务停掉。
  每帧顺序：兑现133待发（外推前，同实体输入合并）→ 外推（速度非零的`location += v × 0.05`，600帧无任何客户端消息停推）→
  视野刷新并发47 / 64、对新看到的移动目标补135 → 偶数帧66 → 帧号+1。移动上行当场裁决但只挂133待发，普通外推不挂不发133。
  仍留场景的挂机 / 备战 / 战斗或冻结停步 / 现有导航撞墙统一经haltMotion，原本在动才当场发零速133并清待发，不等下一帧。
  21 / 47创建带非null朝向，135只补新增移动目标；66收件人、频率、脏位与新观察者补发完全保留。133只读精确watchers，不按战斗/冻结过滤。
  同场景瞬移只在step之外执行，有帧内重入守卫；本人130→64旧差集→47新差集→135，旁人64→21，同步重建并重置锚点、清速、挂3s / 3m落位等待。
  视野索引（`ViewIndex`：20 m 方格 3×3 邻域 + 双向兴趣列表）每个场景一份、只归逻辑线程所有。
  重判节奏：静止的人位置一变（含刚停步、挂机停推）下一帧就按精确位置重判；移动中的人相对上次重判累计位移 ≥ 1 m 才重判，
  不足的留在待刷新名单里——进 / 出视野在移动中最多晚约 1 m 位移，换来人群里每人每帧一次 3×3 扫描降到约每走 1 m 一次。
  每次重判 O(3×3 格内人数 + 兴趣列表长度)，候选直接取格子里的兴趣状态（不按玩家查表），双方的表都满时连距离都不算。
  待刷新名单、候选缓冲、视野变化缓冲都复用，按条目取邻域走格子间的引用、不查表不装箱；帧内不新建集合，
  仅有的分配是集合迭代器与外推的新坐标（小对象）。没人移动、没有脏字段的帧只遍历一遍玩家、不发消息。
  出生点人群基准 `ViewCrowdBenchmarkTest`（默认跳过，`-Dgame.bench=true` 开启）：N 人全在出生点 15 m 内、1–9 m/s 随机走，
  2026-09-30 本机整帧均值 1000 人 42.7 ms → 4.2 ms（p99 8.8 ms）、2000 人 174.5 ms → 22.4 ms（p99 48.9 ms，
  其中偶数帧 66 扇出约 8 ms）；2000 人挤在 15 m 内的极端密度下尾延迟仍贴着 50 ms 预算，真要承载需分散出生点。
  帧里不做任何阻塞 I/O（写回 / 释放都交给存储线程池）。规则与客户端可见行为见
  `docs/reference/mmorpg-client-contract-{movement,aoi}.md`与PARITY「移动上行」「视野（AOI）」「属性同步66」「移动广播133」「同场景瞬移」各行。
  2026-10-26的2.10基准比较使用同机main `58e0296b`三轮，每轮200帧；以下单位ms，66均值只统计100个偶数帧，按全部帧折算应除2。

  | 轮次 | 人数 | 整帧均值 | p90 | p99 | view_changes均值 | attribute_sync均值（偶数帧） |
  |---|---:|---:|---:|---:|---:|---:|
  | 1 | 1000 | 4.10 | 6.11 | 6.76 | 0.07 | 2.72 |
  | 1 | 2000 | 15.51 | 20.12 | 29.43 | 0.13 | 6.23 |
  | 2 | 1000 | 4.15 | 6.51 | 8.41 | 0.06 | 2.81 |
  | 2 | 2000 | 15.36 | 19.11 | 24.28 | 0.11 | 6.12 |
  | 3 | 1000 | 7.60 | 11.35 | 17.38 | 0.11 | 5.40 |
  | 3 | 2000 | 28.19 | 38.23 | 58.56 | 0.22 | 11.87 |

  main尚无actor_move计时与deliveries，记不适用，不能视为实测零值。实现分支`batch-2.10-impl`也跑满三轮，测量期间五个相关Java源码的SHA256前后一致。
  下表单位ms，66均值仍只算偶数帧；135补发计入view_changes，进场与瞬移另属帧外。每轮100帧预热、200帧测量，与基线相同种子和上报节奏。

  | 轮次 | 人数 | 整帧均值 | p90 | p99 | view_changes均值 | actor_move均值 | attribute_sync均值（偶数帧） | 整帧减66估算均值 |
  |---|---:|---:|---:|---:|---:|---:|---:|---:|---:|
  | 1 | 1000 | 5.61 | 8.94 | 11.89 | 0.13 | 0.72 | 3.25 | 3.99 |
  | 1 | 2000 | 18.26 | 24.05 | 30.54 | 0.20 | 1.48 | 6.40 | 15.06 |
  | 2 | 1000 | 4.57 | 6.29 | 8.17 | 0.09 | 0.52 | 2.44 | 3.35 |
  | 2 | 2000 | 16.51 | 20.84 | 29.14 | 0.20 | 1.25 | 5.86 | 13.58 |
  | 3 | 1000 | 13.57 | 21.90 | 55.18 | 0.29 | 1.73 | 8.39 | 9.38 |
  | 3 | 2000 | 52.00 | 82.00 | 395.31 | 0.71 | 5.58 | 22.33 | 40.84 |

  三轮deliveries/s相同：1000人broadcast=399952.5、catch_up=5141.1；2000人broadcast=799929.2、catch_up=10805.9。
  单位为每模拟秒的(收件人,实体)对，扣除预热/进场，以200×0.05=10秒为分母，不是封包数。
  66关闭的估算只取逐帧减66段，不提供生产开关；第三轮2000人的该估算mean/p90/p99仍为40.84/67.42/316.05ms。
  六轮均成功且完整保留：两组第三轮均变慢，实现第三轮尤其明显；未采样CPU、GC或调度，不能归因某个进程，也不能将跨轮差值当新增功能成本。
  基线第三轮2000人p99=58.56ms，实现第三轮1000人p99=55.18ms、2000人均值=52.00ms/p99=395.31ms，均如实登记。
  数字仅记录、不改变66或广播设计，极端密度仍须分散出生点。原始证据在仓库外`D:\luyuan\tools\review210\implementation-evidence\`的
  `baseline-bench-{1,2,3}.log`、`implementation-bench-{1,2,3}.log`与`benchmark-summary.md`；无生产关66开关、无补跑挑选样本。
  主世界地图的导航由 `ConfigSceneTables` 在启动时从 `game.table-dir` 兄弟目录
  `navmesh/current_maps` 加载为不可变 `CurrentMapNavigation`；副本与镜像从旁边的 `navmesh/mset` 加载 Detour 网格
  （`MeshSceneNavigation`，2026-12-25）。路径不认识、文件缺失、摘要或出生点不符即拒启。
  运行线程仅查内存数据：上报经位移额度后检查整条线段，外推也走相同裁决；撞墙退至合法点并清速度。
  同图存档不在可走区域时回该图出生点；表里没写导航文件的场景保留原有坐标规则。
  地图合同通过 `ContractSync --scope current-maps` 更新（掩码与网格一起）；首批地图来源为 mmorpg `fea7f5e9`，
  原有协议及其他表仍保持 `360d56ae` 基线，两个来源分别记录在 `contract/SOURCE.properties`。
  `--mmorpg <原基线> --maps-source <地图来源> --check` 从两个提交重建全部期望产物；CI 逐字节比较，
  不把其他功能的协议回退到较旧的地图分支。Docker 镜像同时打包表和 `config-data/navmesh`。
  混合清单的 `version`、`generated_at`、`source_rev` 仍描述全局基线；本批地图以 `maps.source.commit`
  和重新计算的整份 `content_digest` 识别，不能单看清单版本 25 判断地图是否更新。
- **scene 停服**（`SceneNode.release`）：摘目录 → 停监听 → 停接管订阅与续约 → 断开全部 gate 链路（不再有新帧进来）→
  把「写回全部在场玩家」投递到逻辑线程，**用整个停服预算**（`game.scene.shutdown-save-timeout`）等它执行完 →
  写回都交给存储线程池之后、关池之前，先等在途的跨节点交出 / 探测的结局在逻辑线程上处理完（与落库同时进行、共用剩余预算；
  冻结中的玩家照常提交 `save(E)`，交出若在它之后提交，结局处理还要往池里提交「释放 E+1」，§8.1）；之后才关池，并用剩余预算等落库；
  预算用完写回还没开始执行就取消它并记一条 ERROR（带大致人数），交出结局没处理完也记 ERROR 照常关池，
  存储池没排空就 `shutdownNow` 并逐条记下被丢弃的写回（player_id / epoch / 场景 / 坐标）。实现与测试：`SceneShutdown`
  （交出与停服交错：`SceneShutdownHandOffTest`，真逻辑线程 + 真存储线程池 + 真仓库，按 `SceneNode` 的停服顺序）。
- **scene 实例**（批次 5.3，§4.21）：镜像 / 副本的建立、空闲回收、复活、级联、显式销毁全在逻辑线程（每秒一次的 `maintainScenes`），取号结果由 Dubbo 回调线程投递回来；
  目录补发只标脏、投到 `scene-sched`（单飞，至多占一条调度线程），逻辑线程不等 Redis。dev 管理口的 HTTP 线程只做鉴权与编解码，业务经 scene-manager future 与逻辑线程。
- **跨 zone 传送与重定向**（批次 5.4，§8.2）：scene 的 226 处理器、PRECHECK / RESOLVING / FREEZING 状态机、墓碑、延迟应答 `DeferredReply`、`travelFramesPending` 与发帧都在逻辑线程；
  在队检查（Redisson 线程完成）、选目标（`scene-switch-rpc` 连接线程完成）、写待落点（Redisson 线程完成）三个异步回调**只做投递**（只捕获玩家号），回到逻辑线程再碰 `ScenePlayer` 与墓碑表，恰好一次；
  投递被拒（逻辑线程已停）时什么都不做（归属已在库里定案）。交出 / 探测照 5.2 在存储线程池。gate 的票据字段、REDIRECTED、124 与收口定时器都在会话 EventLoop（定时器只捕获会话号、到点重新查表）；
  login 的 `redirectToZone` 异步调用完成后 `handleAsync` 回工作线程（同分配）；scene-manager 的两个选路方法在 Dubbo 业务线程上同步阻塞读 Redis（同 `SceneAssigner`）。
- **battle**（批次 6.2，§4.22）：一条 `battle-logic` 线程既是直连面唯一的 Netty I/O EventLoop，又独占全部房间、直连会话与房间计时器（同基线单 muduo loop）；
  boss 线程只 accept；Dubbo 提供方线程只读准入闸、投递，future 在 `battle-rpc-reply` 上完成；大厅公告经 Redisson 异步发布，结局只计数。逻辑线程上没有阻塞调用。
- **回合制战斗的 scene 侧与发件箱**（批次 6.3，§4.23）：
  - scene：`PlayerBattle` 与结算账本的全部读写、备战 / 取消 / 确认 / 结算应用 / 进场恢复都在逻辑线程；reaper 是逻辑线程上的定时任务（与场景帧串行）。Redis 脚本一律异步，
    Redisson 回调线程只把结果投递回逻辑线程，回来先核对实例与冻结对象；`SceneBattleService` 的 Dubbo 提供方线程只做在途名额、实例核对、解析与投递，
    应答在 `scene-asset-reply`（与资产通道共用）上完成。逻辑线程回调里的意外异常不许把状态卡住：进场恢复落到 RETRY，挂着应答的调用以异常完成。
  - battle：`battle-logic` 调出站端口只交任务、不阻塞；`battle-outbox`（单线程 `DefaultEventLoop`，守护线程）独占两个发件箱的名单与计时器，Redisson / Dubbo 的回调投递回它，
    活动局的结果也由它发布；`battle-scene-sweep`（守护线程，每 60 s）阻塞读 scene 节点目录、销毁已不在目录的节点的直连客户端——目录读是阻塞的，所以不放在发件箱或逻辑线程上；
    到 scene 的 Dubbo 引用在 `battle-scene-connect-*`（`NodeRpcClients` 自己的两条守护线程，建引用会同步建连、不能占调用线程）上建；dev gather 在管理 Tomcat 线程上做 Redis 查询与 Dubbo 调用，整体等待上限 10 s，不碰房间。
  - 读战斗锁的其它进程：game-team 的工作线程 / 推送线程在请求预算内限时等批量读；game-data 的回档前查锁由调用线程限时等（作业在 `data-ops`，dry-run 在 Tomcat 请求线程，§4.5.1）。
- **匹配**（批次 6.4，§4.24）：game-match 没有逻辑线程，也不碰任何场景状态（scene 的改动都在 scene 逻辑线程上，由 `SceneBattleService` 的提供方投递执行）。

  | 线程 | 做什么 | 不得做什么 |
  |---|---|---|
  | Dubbo 提供方线程 | 解析调用、身份检查、投递到 `match-worker` 或处理器自带的执行器（6.5 的 163：当场试拿在途许可，拿不到就回过载应答）；156 / 154 当场回（163 / 164 只在 6.4 期间当场回）；`runTeamGather` 只登记 future 就返回 | 阻塞 I/O |
  | `match-worker`（固定 16 线程，队列 1024，满了拒收） | 客户端请求（163 除外；164 在这里）、`MatchTeamService` 的前三个方法、`MatchInternalService`；可以同步等 Redisson / JDBC / 补签的直拨，整请求预算 4500 ms | — |
  | `match-spectate-N`（**虚拟线程**，每个受理的 163 一条；全局在途上限 `spectate.max-inflight` 128，批次 6.5） | 163 的直线式流程：每次 Redis 读写与两跳观众 RPC 都在 future 上限时等；许可在线程体的任何出口归还 | 在 `synchronized` 块内阻塞 |
  | `match-spectate-recheck-N` / `match-spectate-evict-N`（虚拟线程，不占 163 的在途许可） | 163 登记成功后的复查（读票据、读战斗锁各一条，只活到请求截止）/ 自我清退的异步 RemoveObserver（固定 3 s） | — |
  | `match-spectate-sweeper`（单线程，守护；固定间隔 10 s） | 摘可观战索引里的过期成员、采样索引大小；每轮 `try/catch Throwable`；由 `MatchLifecycle` 启停，停机时当场中断 | — |
  | `match-stop-watches`（平台线程，只在停机时存在） | 停机时等在途的 163（至多 5 s），与停机线程排空 `match-worker` 并行 | — |
  | `match-matcher`（单线程，固定间隔 500 ms） | 读注册集 → 逐条队列抢锁 → 弹组 → 把计划交给开局管线；每轮 `try/catch Throwable`（JDK 调度器遇到一次异常就永久停表） | 跑开局本身 |
  | `match-gather-N`（**虚拟线程**，每次开局一个；全局信号量 256） | 直线式的开局管线，每跳在异步调用的 future 上限时等；6.5 起开局前清退观众与开局后公开（`SpectateGatherHooks`）也在这条线程上 | 在 `synchronized` 块内阻塞（JDK 21 会钉住载体线程）；直接跑 JDBC（经 `match-db`） |
  | `match-db`（平台线程池，8 线程、队列 256） | 读评分（排队、5V5 分队） | — |
  | `match-rating-consumer`（单线程） | Kafka poll → 解码 → MySQL 一笔事务 → 提交位点 | — |
  | `match-push`（2 线程、队列 1024） | `PlayerPushes` 的回调与计数；切磋开局失败后补推 154 false | 阻塞 |
  | `match-rating-init` / `match-rating-cleanup` | topic 核对的后台重试（每 30 s）/ 入账标记的保留期清理（每小时） | — |
  | `match-lease`、`match-rpc-sweep`（守护线程，60 s 一轮） | 发号租约续期；清三份直连客户端缓存里空闲 ≥ 360 s 的地址 | — |
  | `match-scene-connect-N` / `match-battle-connect-N` / `match-placement-connect-N` | 三份 `NodeRpcClients` 各自的建连线程（建引用会同步建连，不能占调用线程；每份至多 2 条） | — |
  | 管理 Tomcat（至多 4 线程） | actuator；dev 读评分口；dev 活动开战口在它上面执行（截止 = `request-budget`） | — |

  为什么开局用虚拟线程：一次开局是最长约 90 s 的串行 RPC 链，用平台线程池时 scene 卡住会把池子堵满，排队等线程的时间还会吃掉 matched TTL 的预算（TTL 从建票时起算）；改写成
  `CompletableFuture` 链又会失去与基线逐段对照的可读性。这是虚拟线程第一次用在服务端进程里（此前只有 game-robot 探针与测试用过，tech-stack.md）。线程体的任何出口（含管线抛 `Error`）都恰好收场一次：还许可 → 记指标 → 完成 future。
  登记的两处例外（规格 §9.3）：开局选 battle 节点与凑单的目录概况经 `NodeDirectory.list` 走 Redisson 的同步读、没有本地截止（不持锁、不钉住，上界是 Redisson 自己的超时）；179 在共用的 `match-worker`
  上同步等直拨至多 3 s。
  **163：虚拟线程 + 在途上限；处理器可自带执行器**（批次 6.5，§4.24.1）。163 最坏要串两跳各 3 s 的 battle RPC（换场的 RemoveObserver、登记的 AddObserver），放在 16 线程的 `match-worker` 上，一个慢 battle 节点就能把 157 / 148 / 153 挤成过载；
  所以它与开局同一个执行模式：每个受理的请求一条虚拟线程、全局在途上限 128（`SpectateExecutor`）。接入方式是 `MatchMethodHandler.executor()`——缺省 null = 共用 `match-worker`，处理器返回自己的执行器时派发器把任务投给它；
  对执行器的约定是 `execute` 不阻塞 Dubbo 线程、受理不了（在途已满、已关闭）就抛 `RejectedExecutionException`（派发器据此调 `onOverload()`，与工作池满同一个口径）、受理了的任务恰好执行一次并由执行器自己归还许可；
  停机时「等在途任务」的手段由执行器的拥有者提供（163 是 `lifecycle.InflightWatches`），派发器与工作池的排空都不管它。截止、解析失败与未预期异常回信封 1003、请求计时都仍由派发器统一做；179 以后要挪出工作池可以用同一个钩子。
  连带的两处：game-team 加锁之后的收尾（清开战锁、退票、推结果）在有界执行器 `team-match-end`（4 线程、队列 1024）上，211 的前三跳在 `team-worker` 上阻塞等 game-match（每跳至多 3 s）；
  game-battle 的对局结果在守护线程 `battle-result-out` 上序列化并发往 Kafka，`battle-logic` 与 `battle-outbox` 只往它的有界队列里投（§4.22）。
- **game-data**（§4.5、§4.5.1）：没有 Netty 线程也没有逻辑线程，阻塞 JDBC / Redis 都在自己的专用线程上。每个审计 topic 一条消费线程；Tomcat 请求线程做鉴权、受理、
  同步只读查询与 dry-run；运维作业在单线程 `data-ops` 上执行（与全集群单飞一致，夺权、沉降等待、帮会 Dubbo 调用、逐人写事务都在这条线程上）；
  `data-ops-fence` 跑作业心跳与归属续约；`data-ops-sweeper` 清扫心跳过期的作业；`data-ops-ids` 申领与续期发号租约。四条 `data-ops*` 线程都是单线程、守护线程。
  持有表（玩家 → epoch）是并发表：夺权 / 释放在作业线程，续约在栅栏线程。
- 场景对象：普通 Java 领域对象，不用 ECS（实体 / 组件 / 系统）：玩家的各玩法状态是 `ScenePlayer` 持有的字段对象（`Wallet`、`PlayerAttributes` ……），
  规则在对应的服务类里（`AttributeService` 等），基线的 entt 组件 / 系统按「领域对象 + 服务」翻译，不照搬。

## 6. 服务发现与部署 profile

- **游戏节点在线目录放 Redis**（`game-discovery` 的 `NodeDirectory`）：gate / scene 每 5s 写一条 TTL 15s 的条目
  （`GateNodeInfo` / `SceneNodeInfo`，含人数、场景列表、链路地址）。gateway 按它挑 gate，scene-manager 按它分配场景，
  gate 按它连 scene。节点异常退出后最多一个 TTL 才从目录消失，读方必须把连接失败当作不可用处理。
  scene 的场景条目 `SceneEntry` 带种类（`kind`：WORLD / MIRROR / DUNGEON；不认识这个字段的旧节点写出 UNSPECIFIED，按 WORLD 读）与镜像的源（`source_scene_id`），
  镜像 / 副本只登记在这里（批次 5.3，§4.21）。
- **battle 节点目录**（批次 6.2，§4.22）：`game:nodes:battle:0`（作用域 0，全局池、不分 zone），每 5 s 写一条 TTL 15 s 的 `BattleNodeInfo{node_id, instance_id,
  rpc_host / rpc_port（Dubbo 导出成功后才写）, client_host / client_port（通告给客户端的直连地址）, accepting（准入闸开、租约有效，且直连数没到上限的九成）, room_count, connection_count,
  table_fingerprint}`。读方（game-match 的开局管线与凑单，§4.24；每次现读、不缓存）只从 `accepting = true` 且 rpc 地址合法的条目里挑；目录最多滞后 5 s，所以 NOT_ALLOCATABLE 后换节点重试一次仍要保留。
  battle 进程异常退出后条目最多留 15 s：这段时间选中它的开局，建房请求确定没有送达时按没建房补偿（不走「销毁也连不上 → 不解冻」），分不清的仍按可能已建房处理。
  **battle 丢了租约**（与 gate 不同）：在逻辑线程上关准入闸、停止发布并尽力删条目（只删仍带本实例 id 的），**不作废**在打的房间——battle 不持有权威数据，
  票据带实例 id，结算按玩家与 battle_id 寻址；房间按期限或胜负自然结束，这期间进程保持存活但不可分配；房间数归零时打「可安全重启」并让存活探针失败。
- **Nacos 只做 Dubbo 注册中心**（`nacos` profile）。Nacos namespace 不随部署命名空间自动变：缺省落在 public（现状不变）；多个部署共用一个 Nacos 时在
  `GAME_NACOS_ADDR` 里带 `?namespace=`（或 Dubbo 的配置项 `dubbo.registry.parameters.namespace`）显式配置，见 §6.2。`local` profile 下 Dubbo 用直连 URL，不需要 Nacos 服务端，
  本地开发与端到端测试用它。
- 节点号（gate 的 session 高位、雪花 worker）由 Redis 租约分配（`NodeIdLease`）：`SET NX PX` 占号，
  「值仍是本实例才续」的原子续期（每 TTL/3 一次）。续期失败超过一个 TTL 之后分两种（2026-12-25 改）：gate、battle（`acquire`）当场判丢失、停止接客；
  scene 与只拿它当雪花 worker 的 friend / guild / login / match / scene-manager / team / trade（`acquireRecoverable`）停发，Redis 恢复后续上原号，
  只有号已归别的实例才判丢失。判丢失的进程自己救不回来：把 Spring 存活状态置坏，`/actuator/health/liveness` 回 503，由 K8s 换一个进程重新占号
  （battle 等房间打完再报；scene 疏散后自己退出；game-data 的作业号就地重新申领，不重启）。本机切片与 compose 没人重启，要手工来。
- `NodeIdLease.isValid()` = 未丢失 **且** 距最近一次成功续期不足 2/3 TTL（单调时钟，时刻取续期命令**发出前**）。
  Redis 端键至少存活到「该时刻 + TTL」，所以 `isValid()` 为真时立即用号，号一定仍归本实例；余下 1/3 TTL（5s）
  吸收判定到用号之间的停顿与时钟速率偏差。发号方（game-login 的 `PlayerIdGenerator`）每次发号前检查它，
  为假即拒绝发号（续期恢复后自动恢复）。
- **防护代次**：每次占到号时 `INCR game:node-id-epoch:<type>:<zone>:<id>`（不过期，严格递增），`NodeIdLease.leaseEpoch()`。
  gate 把它放进 `LinkHello`（进 MAC），scene 拒绝代次更低的链路（§4.2）。领不到代次就放弃这个号并启动失败。
- **gate 丢了租约**（fail-closed）：停止接客、停止上报目录、不再新建 scene 链路，并关闭全部现有会话（会话号高位就是这个节点号，
  新持有者会发出同样的会话号）；各会话照常走断线流程，经仍然就绪的旧链路让 scene 放掉玩家（写回）并通知 login。
- 节点类型名（`gate` / `scene` / `login` / `battle` 等，Redis 键段）只有一个出处：`game-discovery` 的 `NodeTypes`。
- **gate 排空**（计划内缩容不卡玩家，同基线 gatedrain）：运维经 game-data `POST /admin/gates/drain` 给 gate 的**当前实例**打排空标记
  （`game:gate-draining:{z:<zone>}:<node>`，值 `Redis 服务器时间秒:实例 id`，必须带 TTL——打标记的人挂了容量不会永久蒸发；TTL 须长于
  gateway 的 deadline、至多 86400 s；打上之后本区没有接客的 gate 时不带 `force` 拒，这项检查与写在同一段 Lua 里）；
  game-gateway 读 gate 目录时一次 MGET 叠加标记（只认同实例的，读不到按没人在排空放行），`GatePicker` 剔除排空中的、全部排空时忽略标记
  （批次 5.4 起 `GateSource` / `RedisGateSource` / `GatePicker` 下沉到 game-discovery 的 `com.game.discovery.gate`，scene-manager 给跨 zone 重定向选 gate 用同一套规则；
  剔除连不上的条目之后、剔排空之前**同一客户端地址只留 `GateNodeInfo.started_at_ms` 最大的一条**——gate 进程启动时取定，缺字段当 0，并列最大都留下——
  崩溃重启换了节点号的 gate 的旧条目在 15 s 的 TTL 内不再被挑中，gateway 的分配与放行循环同时生效）；
  每个 gateway 每 5 s 跑一轮判定（时间取 Redis 的 TIME）：在线 ≤ 阈值（0）或从打标记起等满 deadline（25 min）就写
  `game:gate-drained:{z:<zone>}:<node>`（理由 below_threshold / deadline，TTL 不超过排空标记、只在标记仍是判定时那一份时写），
  不再满足时撤掉 drained，没在排空的清掉残留，旧实例留下的标记（节点号已被新实例复用）比较并删除。这一侧**只判定、不踢人**；
  在线的人由排空中的 gate 自己迁走（见下一条）；迁不走的（同区没有合格的 gate、客户端不跟随）等实例下线后重连改派。
  何时下线由运维看 drained 决定，下线后 `DELETE /admin/gates/drain/{zone}/{node}` 清标记。
- **gate 排空时迁走在线连接**（`GateDrainMigrator`，主仓 `docs/design/gate-drain-session-migration.md`）：gate 每 5 s 随目录上报读一次打给自己的排空标记，
  读到就每秒挑至多 20 个会话，替它们向 login 要一张同区别的 gate 的票（`RequestGateMigration`，客户端自己发来的一律不收），推 124 请客户端改连过去。
  只挑**闲着的**：已登录，没有任何请求排着或在途，不在进场、换节点途中；票回来时再判一次，期间又有了请求或换了角色就作废。没迁成的隔 10 s 再试，在途至多 40 个。
  推 124 之后**不解绑场景**：下行照收到最后一刻，旧连接断开按普通断线处理（非主动 `PlayerLeave`）；新连接进游戏时照平常的重连走，请原持有者写回让出，
  再回到原来的场景与位置。这之后旧会话被踢、链路断开、换图失败都直接关，不弹提示——「账号在别处登录」给被迁移的玩家看是误导。
  客户端不跟随的，收口时限（60 s）到点由 gate 关。与主仓不同的四处：
  1. **许可就是排空标记本身**：主仓由 login 读标记、经 Kafka 给 gate 发限时许可；这里 gate 自己读 Redis，读到续 15 s，读不到撑到到期。签票时 login 仍按标记现判。
  2. **停在选角界面的也迁，不等 5 分钟安静期**：主仓的进场后台链 gate 看不见，只能靠时间避让；这里进场每一步都在会话状态里。
  3. **节奏不做配置**（20 / s、在途 40）：应急只有 login 的 `game.login.gate-migration-enabled`，关掉后回 `DISABLED`，gate 停到下一次读到标记再问一次。
  4. **没有许可事件的指标**：没有许可消息可计。正在迁没有看 `game_gate_drain_migration_active`。
- **GM 签名停机**（同基线 Gate / Scene.GmGracefulShutdown）：gate / scene 管理端口上的 `GET /gm/identity`（回区、节点号、实例 id、
  方法名）与 `POST /gm/graceful-shutdown`，**只收本机来的请求**（`GAME_GM_ALLOW_REMOTE=true` 才放开）。签名信封与原因全在请求头里
  （`X-Game-Gm-Operator / Timestamp / Nonce / Signature / Reason`，原因百分号编码、至多 256 字符，没有请求体），HMAC-SHA256 签 canonical
  `方法名\n区:节点号:实例\n操作人\n时间戳\nnonce\n原因`（`GmRequestAuth` + `GmShutdownHandler`：密钥只从 `GAME_GM_ADMIN_SECRET` 读、
  没配一律拒；时间窗 300 s；nonce 2 × 窗口内去重、表满即拒；绑区与实例——Java 节点号按区分配、重启后复用，只绑节点号的签名能拿去停
  别的区同号节点或重启后的新进程）。通过回 `affected_count`（gate 会话数 / scene 在线人数），应答写出后走正常停机
  （gate：停接客 → 关会话；scene：摘目录 → 断链 → 写回全部玩家）；拒绝只打 ERROR、回 403 不带原因。签名工具
  `java tools/GmShutdown.java --url --operator [--reason] [--expect-node]`（先取身份再签）。
- **GM 查实体**（同基线 Scene.GmDescribeEntity，排障用、只读）：scene 管理端口上的 `POST /gm/describe-entity[?include_values=true]`，看一名在本节点上的
  玩家此刻内存里有哪些状态：归属代次、场景与坐标、在途的战斗与换图、是否断线保留，以及存档里已有内容的块名（`PlayerState` 顶层字段，对应基线的组件清单）；
  要值时每块另起一行，单块至多 4 KiB、整份至多 64 KiB（同基线）。鉴权与签名停机同一道（`GmShutdownHandler.refusal`），方法名是
  `Scene.GmDescribeEntity`，原因头就是 player_id 十进制——签名覆盖它，换个人要重签。人不在本节点回 200 + `player not on this node`，场景没应答回 503。
  值只出现在应答里，日志只记谁查了谁。没有专门的工具，在目标机器上：

  ```bash
  GAME_GM_ADMIN_SECRET=... python3 - http://127.0.0.1:18104 alice 1001 <<'PY'
  import hashlib, hmac, json, os, secrets, sys, time
  from urllib.request import Request, urlopen
  base, operator, player = sys.argv[1:]
  me = json.load(urlopen(base + "/gm/identity"))
  head = {"Operator": operator, "Timestamp": str(int(time.time())), "Nonce": secrets.token_hex(16), "Reason": player}
  text = "\n".join(["Scene.GmDescribeEntity", f"{me['zone_id']}:{me['node_id']}:{me['instance_id']}",
                    head["Operator"], head["Timestamp"], head["Nonce"], head["Reason"]])
  head["Signature"] = hmac.new(os.environ["GAME_GM_ADMIN_SECRET"].strip().encode(), text.encode(), hashlib.sha256).hexdigest()
  call = Request(base + "/gm/describe-entity?include_values=true", b"", {"X-Game-Gm-" + k: v for k, v in head.items()})
  print(json.load(urlopen(call))["description"])
  PY
  ```

- Redis 客户端超时（`game.redis.connect-timeout-ms` / `timeout-ms` / `retry-attempts` / `retry-delay-ms`，
  默认 2000 / 2000 / 1 / 200）：单条命令最坏阻塞 = (重试 + 1) × 响应超时 + 重试 × 间隔 = 4.2s，
  低于客户端 HTTP 超时 5s（Redisson 自带默认值下可达二十多秒）。超时的命令会被原样重发一次（第一次可能已经执行），
  所以可变的 Lua 都要按「可被重放」设计（回合制战斗的脚本逐段写明了重放语义，§4.23）；等一条 Redis 脚本结局的 RPC，调用方超时要大于 4.2 s
  （`game.battle.scene-rpc-timeout` 缺省 5 s，启动时与 `RedisProperties.worstCaseCommandMillis()` 比较）。
- Redis 客户端连接池（`game.redis.connection-pool-size` / `connection-minimum-idle-size` / `subscription-connection-pool-size`，
  默认 64 / 24 / 50，2026-10-16 mmorpg 全局单点 P0-E 第 3 批的 Java 对齐）：`RedisAutoConfiguration.configure` 写进 Redisson 单机配置，启动日志那一行带三个生效值与「最多占连接」（命令池 + 订阅池）。
  缺省值**与 Redisson 3.50.0 的库缺省逐个相同**（依赖 jar 的 `SingleServerConfig` 构造器核对，`RedisPropertiesTest` 钉住），所以现有行为不变；显式写出是为了让连接总账（§6.1）读配置值、
  不随库升级漂移。没有选更小的值：Redisson 一条命令从借到连接起占着它、应答回来才归还，池上限就是本进程同时在途的命令数上限，池满时命令排队、等不到即
  `RedisTimeoutException`（「Unable to acquire connection!」）；没有压测数据支撑收小，而总账在缺省值下离上限还远（§6.1）。最小空闲是建客户端时就建好的常驻连接，只影响总账的常驻值、不影响峰值。
  校验：两个池上限至少 1，最小空闲在 0 与池上限之间（只把池调到 24 以下时要一并设最小空闲，否则拒启）；订阅连接的最小空闲不开放（库缺省 1）。
  `game.redis.subscriptions-per-connection`（默认 5，同库缺省）是每条订阅连接承载的频道数，进程能同时订的频道数 = 订阅池上限 × 它；只有 game-gate 的 yaml 配成 500（按场订观战频道，50 × 500 = 25000，库缺省只够 250，到顶后新一场的观众当场收 `SOURCE_LOST`，指标 `game.gate.spectate.channel.failures`）。
  环境变量按 Spring 宽松绑定覆盖（如 `GAME_REDIS_CONNECTIONPOOLSIZE`）。只管经 `RedisAutoConfiguration` 建的客户端；另外自建 Redisson 的两处里，
  game-login 的 Sa-Token 客户端自设小池（命令池 = `worker-threads`，最小空闲 1，订阅池 1）；命令行工具里帮会的 assetopfix 仍用库缺省池，总账按库缺省记它（交易的那个不连 Redis）。
- **Redis 的部署约束**（回合制战斗落地后新增，批次 6.3）：
  - **现在是单机 Redis；上主从 / 集群之前有一件事必须先做**。驱动丢弃与判废的读（`BattleRedis` 的全部脚本）一律读主库；但 `BattleLockReader.exists / existsAll`
    是咨询性的读，走 Redisson 的普通读路由，主从部署下可能读到从库的旧值。队伍视图、组队跟随、game-match 的排队 / 切磋 / 凑单校验 / 成员预检读到旧值只是显示或排队判断晚一拍
    （读到「没有锁」而实际有锁时，该玩家在开局的备战一步被 scene 拒绝，不会串局）；
    **game-data 的回档闸（§4.5.1）是安全门**，读到从库的「没有锁」会放行一次本该拒绝的回档。二选一：把 Redisson 的 `readMode` 设成 `MASTER`，或给回档闸一个读主库的批量入口。
    同类的还有 battle 发件箱定位用的位置读（`PlayerLocationDirectory.findHolderAsync`，只读脚本）：读到过期位置最坏是多一轮 NOT_HERE 或无目标，下一轮纠正；
    全仓其余以只读方式执行的读届时一并审查。
  - 战斗锁、待结算记录、已销账墓碑三个键带同一个 `{<pid>}` hash tag，销账 / 取代 / 落库的跨键脚本在 Cluster 下同槽，不用改。
  - 同一个 zone 的控制域键（世界频道、节点目录、节点号租约、gate 排空标记、场景疏散标记）共用 `{z:<zone>}`：打疏散标记的脚本一次核标记、租约与退役原件，在 Cluster 下同槽。
    节点号代次计数器只做单键 `INCR`，不打标签、键名不变（目录不过期地记着旧的大代次，换键名从 1 重计，节点会进不了目录）。
    租约键 2026-12-25 起带了标签，新旧进程各占各的键会拿到同一个节点号：升到这一版要整套停下来再起，不能滚动混跑。
  - game-scene、game-battle、game-team、game-data、game-match 必须指向**同一个 Redis 实例与库**（缺省都是 DB 12）：队伍视图与回档闸读的是各自进程的客户端，配成不同的库时读到的是空键空间，
    会把所有人当成不在战，没有自检。game-match 另读在线目录、位置记录与 scene / battle 节点目录，同样要求同库。
  - Redis 要开 AOF（everysec；本地编排的 `infra.yaml` 已带 `--appendonly yes`）：实例丢数据会丢掉在途的结算记录与战斗锁，生产值随 7.6 的部署文档。
- **匹配的部署约束**（批次 6.4，§4.24）：
  - **读路由**：game-match 的全部脚本（含只读的；6.5 的 11 段观战脚本同此）读主库；走普通读路由的只有凑单读注册集（`SMEMBERS`）与队列长度（`LLEN`）两处，以及 6.5 清扫采样可观战索引大小的 `ZCARD`（只进 gauge），主从部署下读到旧值的后果是凑单晚一轮、队列深度的 gauge 不实时，
    与上面战斗锁的咨询性读一起，在上主从 / 集群之前审查。全部 match 键共用 hash tag `{match}`，多键脚本在 Cluster 下同槽，但这也意味着匹配只落在一个分片上（写 QPS 很低，可以接受）。要求 Redis ≥ 7。
  - **断开之后多久重连**：全部连接封顶 5 s，与 C++/Go 同口径。库的缺省值是给公网上大量客户端用的，集群内的依赖停了几分钟再回来，按缺省还要再等一分钟才去连，这段时间的调用都当场失败。

    | 连接 | 重连间隔 | 设在哪 |
    |---|---|---|
    | Dubbo 静态直连（gate / login / team 等 → 各后端） | 5 s，另有 5 s 心跳发现半开连接 | `DubboReconnectParameters`（缺省 60 s）；漏配由 `DubboReferenceReconnectTest` 拦 |
    | Dubbo 按节点目录直连 | 1 s；10 分钟没用过的引用在建下一个新地址时回收，滚动换下来的旧地址不会一直重连 | `NodeRpcClients`（资产通道的 `SceneAssetOpClients` 包着它） |
    | gate → scene 链路 | 0.5 s 翻倍、封顶 5 s、±25% 抖动 | `SceneLinkManager` |
    | Redis | 1–4 s 抖动 | `RedisAutoConfiguration` |
    | Kafka | 封顶 1 s，±20% 抖动 | kafka-clients 缺省 `reconnect.backoff.max.ms` |
    | Nacos | 每轮多等 0.1 s，封顶 5 s | nacos-client 2.5.1 自带 |

    超过 5 s 的退避都不是重连，是「同一件事做失败了，隔多久再做一次」，放短只会在依赖恢复那一刻叠加压力：Kafka 消费遇库故障重做同一批（30 s）、
    战斗终局重投（30 s）、gate 断线通知重投（30 s，同 C++ `kDisconnectRetryCap`）、资产待办重投（60 s，可配）。
    运行中单独重启某个后端（含 game-match 丢租约后的重启），后端回来之后最长约 5 s 内 gate 对它的号回信封 1003、211 回 4030，不用重启调用方。
    本机切片仍按「提供方先于调用方」启动，免得刚报「全部就绪」的头几秒里调用失败。
  - **停机先让调用方别再来，再停服务**（同 C++/Go 的「先注销、后停止接客」）：
    - 导出 Dubbo 服务的进程：先在每条连接上发 GOAWAY、不再收新连接，等 1 s，然后才逐个撤服务、停后台任务、关连接池（`game-api` 的 `GoAwayBeforeUnexport`，
      由 Dubbo 扩展点装上，新服务不用做任何事）。调用方收到就改用别的副本，已经发出的照样等到应答；只有一个副本时在调用方本地当场失败，不会发到正在退出的进程上。
      Dubbo 自己的第一步是从注册中心摘掉，直连没有注册中心，这一步是空的：它先撤服务、最后才断连接，一个进程有几个服务时，中间几秒打来的请求全部失败，每次滚动更新都来一遍。
    - scene / battle：先从节点目录摘掉自己，再写回玩家 / 结束对局，然后才撤服务。gate 不导出服务：先摘目录、关监听，再逐个断开玩家并等 login 收尾。
    - 剩下的空档：调用方正要发请求的那一瞬间收到 GOAWAY，这一次会失败。Dubbo 不会替调用方重发，重发也要先分清有没有执行过，不值得为它加一层。
  - **节点号被别的实例占走要靠重启**：不会自愈，`/actuator/health/liveness` 回 503，K8s 据此重启；没有编排层（本机切片、compose）要手工重启。哪些服务在 Redis 中断后自己恢复见上文「节点号」一条。
  - **对局结果 topic**：game-battle 与 game-match 的代次（`GAME_BATTLE_RESULT_TOPIC_GENERATION`）必须一致，不一致时结果发进没人消费的 topic、评分静默不更新；topic 由先启动的一方创建，
    副本数取它自己的配置（两边缺省都是 1，部署时配成相同）；分区数是契约，要改只能升代次、两个进程一起改。Kafka 不可达不拦这两个进程启动（各多等一个 `init-timeout`）。
  - **停机宽限**：game-match 最坏停机时长约为 Dubbo 停服等待（缺省 10 s）+ 工作池排空 + 在途开局的 10 s，可能超过本机切片给每个进程的 20 s 而被强制结束；后果自愈
    （票据按 matched TTL 过期、scene 按备战期限解冻、租约按 TTL 过期）。compose 整栈给 60 s，K8s 给 75 s，都够。
    批次 6.5 加了观战之后，`MatchLifecycle.stop()` 里「排空工作池 → 停观战清扫 → 等在途开局」这几步的**设计预算仍是 20 s**，与 6.4 相同：等在途 163（≤ 5 s）与排空（≤ 10 s）并行，清扫当场中断（§4.24.1）。
    这个 20 s 与 `spring.lifecycle.timeout-per-shutdown-phase` 取值相同，但 Spring 不会拿它截断同步的 `stop()`；硬期限在进程外、从 SIGTERM 起算，还包含停凑单与撤 Dubbo 导出——本机切片是 `stop-slice.sh` 的 20 s，
    K8s 上是 75 s，compose 整栈是 60 s。这几步要守住 20 s，加步骤之前先对一遍这三个数。
  - **观战的多副本口径**（批次 6.5）：`game_match_watchable_battles` 是每个实例各自采样同一把全服 ZSET，看板与告警取 `max`、不能求和；`game_match_spectate_inflight` 是每实例的真实在途数，求和才有意义；清扫器每个实例各跑各的，幂等、不抢锁。
- **本机双 zone 切片**（批次 6.5，`tools/local/start-slice.sh`；这一块按 zone-travel-spec §5.13 提前落地，不含 5.4 的任何生产代码）：`GAME_ZONES`（1 / 2，缺省 1，只有 `start-slice.sh` 读）= 2 时多起两个实例——
  `game-scene-z2`（`--game.zone-id=2`，链路 21010、资产通道 21110、管理端口 18115，排在区 1 的场景节点之后）与 `game-gate-z2`（`--game.zone-id=2`，客户端 11010、管理端口 18123，排在 game-gate 之后），其余进程两个区共用；
  单 zone 20 个进程、双 zone 22 个，可与 `GAME_SCENE_NODES` 同用（=3 时 24 个）。`game-gate-z2` 的 Dubbo 后端地址用缺省值，与区 1 的 gate 指向同一个 game-match。节点号按 zone 租约，**区 2 的 scene / gate 也是 1 号**——与区 1 同号是有意的，
  只按节点号寻址的代码在这个形态下会暴露（§4.24.1「跨区 1V1」）。区 2 在区服目录（`zone_config`）里的那一行由脚本经 game-data 的运维接口管，**状态跟随 `GAME_ZONES`**：=2 时置 OPEN（库里还没有就建出来），=1 时置维护（库里没有就什么都不做）——
  区 2 建过一次就留在库里，不这样做的话单 zone 切片上会留下一个没有 gate 的 OPEN 区；脚本等 `GET /api/server-list` 反映出来（=2 时要区 2 是 OPEN 并且带负载档，说明 gateway 的健康探测已看到它的 gate）才报「全部就绪」。
  game-gateway 的命令行两种形态下都不变。`stop-slice.sh` 不读 `GAME_ZONES`、只看 PID 文件，区 2 的两个实例紧挨区 1 的同类先停；故障变体脚本 `battle-crash-window.sh` 只在区 1 上做。
  整栈（compose）的两 zone 形态与双 zone 进 CI 留给 7.1b。批次 5.4 没有再改切片脚本（它早已要求并导出 `GAME_GATE_TOKEN_SECRET`，scene-manager 继承同一环境）；跨 zone 传送与重定向在双 zone 切片上的验证还没有做（zone-travel-spec §11.9）。
- **gate 令牌密钥的分发**（批次 5.4 起）：`GAME_GATE_TOKEN_SECRET` 由 game-gateway（签普通令牌）、game-scene-manager（签重定向票据）、game-gate（验票）三个进程共用，原值逐字节相同、不去空白，任一缺失或全空白拒启；
  game-login 也要同一把（2026-12-25 起，替排空中的 gate 签迁移票），缺失时照常启动、只是一张都不签；
  scene-manager 缺它起不来时 `assign` 也没了，连单 zone 的普通进游戏都会失败（回 3023）——部署模板与密钥表必须把它分给 scene-manager（`deploy/compose/env.example`、deploy-ci-spec §6.1、ops-release-spec §7.2）。

### 6.1 本地编排、镜像与 CI（批次 7.1）

规格 `docs/porting/deploy-ci-spec.md`。本机没有 Docker：compose 文件与镜像只在 CI 上执行，结论以 CI 为准（读法见规格 §11.5）。

- **依赖编排**（7.1a）：`deploy/compose/infra.yaml` 只起依赖：MySQL 8.4.11、Redis 8.10.2（AOF）、Kafka 4.3.1（KRaft 单节点），都钉 tag 加 index digest。
  项目名 `game-java`，不与基线 compose 混用；端口只发布到 127.0.0.1，缺省端口 = 各进程的缺省端口，所以起好之后照常用
  `tools/local/start-slice.sh` 在宿主上起 Java 进程，端口冲突时用 `GAME_*_HOST_PORT` 改开。Kafka 有两个监听：宿主连 `127.0.0.1:9092`，容器内连 `kafka:19092`。
  关掉自动建 topic，审计 topic 由进程自建并核对（§4.5）。MySQL 预建 `game`，服务器缺省排序规则 `utf8mb4_bin`、时区 `+00:00`（与开发机相同）。
  秘密只从环境变量或不入库的 `deploy/compose/.env` 读（模板 `env.example`），必填项写成 `${VAR:?}`，缺了 compose 在启动前就失败。
  重置时 MySQL 与 Redis 必须一起清（`down -v`）：单独清 Redis 会让 `game:node-id-epoch:*` 回退（§6「防护代次」），也会让只存在 Redis 里的权威数据（组队等）与 MySQL 对不上。
- **Redis 连接总账**（2026-10-16，mmorpg P0-E 第 3 批的 Java 对齐；按仓库当前值手算，未运行实测）。Java 没有 K8s 清单、没有部署脚本的总账闸，这里是唯一的一笔账，
  改池参数、加进程模块或 7.1b 的 `stack.yaml` 落地时同步改。
  - **口径**（每个 Redisson 客户端）：常驻 = 命令最小空闲 + 订阅最小空闲 = 24 + 1 = **25**；峰值 = 命令池上限 + 订阅池上限 = 64 + 50 = **114**（启动日志的「最多占连接」）。
    每个进程经 `RedisAutoConfiguration` 只有一个客户端（单例、懒创建）；game-data 只在运维接口里经 `ObjectProvider` 取用，第一次用到之前不连 Redis。
    game-gate 把 `subscriptions-per-connection` 配成 500 不改变这笔账：池上限还是 50，同样多的观战频道占的订阅连接反而更少（250 个频道从 50 条降到 1 条）。
  - **进程**（`tools/local/start-slice.sh`，宿主上起、连 compose 的那台 Redis）：单 zone 20 个里 17 个用 Redis，game-rank / game-mall / game-payment 的 main 代码不取 `RedissonClient`，不连；
    `GAME_SCENE_NODES=3` 加 game-scene-2 / game-scene-3，`GAME_ZONES=2` 加 game-scene-z2 / game-gate-z2，最多 21 个客户端。
  - **另算的客户端**：game-login 配了 `game.login.auth.satoken` 且它指向同一台 Redis 时多一个（缺省注释掉；常驻 2、峰值 17）；
    命令行工具 assetopfix 运行期间一个（库缺省池，常驻 25、峰值 114；玩家排障导出 / 导入运行期间各一个，自设小池、至多 3 条连接）；CI 的集成测试（`-Dgame.it.redis`）只在 CI 的 Redis 上。
  - **合计**（一个部署）：

    | 形态 | 客户端数 | 常驻 | 峰值 |
    |---|---|---|---|
    | 单 zone 切片 | 17 | 425 | 1938 |
    | 三 scene + 双 zone 切片 | 21 | 525 | 2394 |
    | 上一行 + Sa-Token + 两个工具同时在跑 | 24 | 577 | 2639 |

    多个部署共用一套 infra（§6.2，各取不同的 `GAME_NAMESPACE`）时按部署数相乘：两套最大形态峰值 4788、三套 7182。
  - **上限**：compose 的 redis 只有 `--appendonly yes`，`maxclients` 是 Redis 缺省 10000；Redis 启动时要把打开文件数升到 maxclients + 32，容器的 nofile 硬限更低时
    会把 maxclients 降下来（日志「maxclients has been reduced to …」），生效值取决于宿主 Docker 给容器的 nofile，部署后用 `redis-cli CONFIG GET maxclients` 核对。
    按 10000 算：一套最大形态峰值占 24%、两套 48%、三套 72%，都在 mmorpg 的 80% 告警线以下；常驻一套 5%、三套 16%。nofile 只有 1024（maxclients 约 992）的宿主上，
    单 zone 切片的峰值（1938）已超，表现为突发时池扩张的新连接收到 `ERR max number of clients reached`。
  - **compose 是否同批改由负责人定**（本批只列出，`infra.yaml` 未改）：
    ① 维持现状（依赖缺省 10000 与宿主 nofile，生效值可能被静默降低）；
    ② 显式 `--maxclients 10000` 并给 redis 服务 `ulimits.nofile` 不低于 10032，让缺省值不再被宿主压低、启动日志可核；
    ③ 与 mmorpg 同值 `--maxclients 40000`（`deploy/docker-compose.yml` 的 redis 段），`ulimits.nofile` 不低于 40032，两版运维口径一致。
    ②③ 都要先在 CI 的 `integration.yml` 上确认 compose 起得来（本机没有 Docker）。
- **镜像**（7.1a 落了 Dockerfile，首次构建随 7.1b）：一个参数化的 `deploy/docker/Dockerfile` 服务全部进程模块（`--build-arg MODULE=<模块>`）。
  jar 由宿主 Maven 一次打齐，镜像里只用 Spring Boot 的 `jarmode=tools` 分层解包。基础镜像 Temurin 21 JRE（Ubuntu noble）钉 digest；
  以非 root 运行（uid / gid 10001），home 是可写的 `/home/game`（Dubbo 往 `${user.home}/.dubbo` 写缓存）。表数据单独一层烤进镜像
  （`game.table-dir` 的缺省值相对 `/app`，运行时照样校验 manifest）。`JDK_JAVA_OPTIONS` 缺省按容器内存比例给堆，并用 G1、OOM 即退出。
  不写 `HEALTHCHECK`，由编排层负责。tag 用 `<sha12>`，从不打 `latest`；推送 registry 归 7.6。
- **构建信息**（7.1a）：根 pom 的 `build-info` 生成 `META-INF/build-info.properties`，内容是 `build.version` / `build.time`、40 位 `build.commit`
  与契约来源 `build.contract`。后两项由 CI 与镜像构建用 `-Dgame.build.commit` / `-Dgame.build.contract` 传入，本机构建是 `unknown`。
  镜像另有 OCI label 与 `/app/BUILD_INFO`。经 `/actuator/info` 暴露随 7.1b（§11）。
- **CI**（7.1a，GitHub Actions，`.github/workflows/`）：
  - `ci.yml`：构建 + 单测，加契约 `ContractSync --check`。
  - `integration.yml`：用 `infra.yaml` 起依赖跑 `-Dgame.it.*` 全量 verify，再用 `tools/TestReport.java --require-it-executed` 证明集成测试真的执行了（防止标志传错、全部静默跳过还是绿）。
  - `contract-drift.yml`：每天对比 mmorpg main，只报告，不判红。

  共同约定：runner 钉 ubuntu-24.04；权限只读；不用任何 repository secret（MySQL 口令每次随机生成）；官方 action 按 SHA 钉死。
  job 日志匿名读不到，所以每一种失败都转成 annotation（`::error`，`.github/maven-problem-matcher.json` 负责编译错误）。
- **7.1b**（2026-12-25 核对：除了标「待验证」的一条都已落地）：
  - `deploy/compose/stack.yaml`：include infra，加上全部 Java 进程，作为「容器」部署形态。
  - 各进程 `application.yaml`：加地址占位符（JDBC 主机端口、`GAME_REDIS_ADDRESS`、`GAME_ADVERTISE_HOST`、`GAME_SCENE_LINK_BIND_HOST`、Dubbo 直连 URL），
    打开 readiness / liveness 探针，暴露 `info`。
  - CI 的 stack job。
  - 通告地址与 Dubbo 绑定规则：规格 §2.6 认为通告地址设成非回环主机名后 Dubbo 只绑那个 IP，待验证。
  - 停机宽限期：compose 整栈都是 60 s；K8s 按服务给（`deploy/helm/game-lib/templates/_services.tpl`），下限由 `tools/k8s-chart-check.py` 按代码算。

  从 7.1b 起，新增进程模块的批次要同批登记 `stack.yaml`、`start-slice.sh` 与 `env.example`。
  批次 6.4 的 game-match 已登记后两处（`start-slice.sh` 里排在 game-chat 之后、game-team 之前，`stop-slice.sh` 最先停它；本机切片共 13 个服务进程，双 scene 时 14 个），`stack.yaml` 落地时一并补上。
  批次 6.5 没有新增进程模块；`start-slice.sh` 多了 `GAME_ZONES=2`（多起区 2 的 `game-scene-z2` / `game-gate-z2`，共 15 个进程，见 §6「本机双 zone 切片」），`stop-slice.sh`、`battle-crash-window.sh` 与 `env.example` 的说明同步；
  区 2 的五个端口只由脚本经命令行参数传入，game-robot 的 `SliceScriptsTest` 把各模块 `application*.yaml` 的缺省端口纳入它们的冲突检查——新模块的缺省端口撞上时测试会红。整栈的两 zone 形态（覆盖文件、gateway 两个区一起播种）随 7.1b。

### 6.2 部署命名空间（多个游戏共用一套中间件）

服务端要复用到别的游戏，或同一游戏起多套部署（测试服、体验服）时，常见做法是共用同一套 Redis / Kafka / MySQL（以及 Nacos）。
**部署命名空间** `game.namespace`（环境变量 `GAME_NAMESPACE`，缺省 `game`）是共享中间件里一切名字的租户段：各部署取不同的值就互不串数据。
缺省 `game` 时生成的每一个键名、频道、topic、消费组、client.id、库名都与引入它之前**逐字节相同**（金样测试钉住）。
缺省值下唯一的行为变化是新增的库名核对（下面「库名核对」一条；按规格部署的库名就是 `game`，照常通过）。

**「namespace」一词的四种含义**（同一份 .env / ConfigMap 里会并列出现，别填混）：

| 名字 | 是什么 | 取值示例 | 与部署命名空间的关系 |
|---|---|---|---|
| 部署命名空间 `GAME_NAMESPACE`（`game.namespace`，本节；文档记作 `<ns>`） | 共享中间件里名字的租户段 | `game`、`t1`、`xmtest` | — |
| K8s namespace（ops-release-spec 记作 `<k8s-ns>`，缺省 `game-java`） | 集群里放一个环境的工作负载 | `game-java`、`game-java-staging` | **一个部署命名空间对应一个 K8s 应用 namespace**（ops-release-spec §5.2 本来就是一个环境一个 namespace）；监控与告警靠 K8s namespace 区分部署（下面「可观测性与 ID」） |
| Nacos namespace（`GAME_NACOS_ADDR` 的 `?namespace=`，或 Dubbo 的 `dubbo.registry.parameters.namespace`） | 注册中心的隔离单元 | `public`、`t1`、控制台生成的 UUID | 不自动关联：缺省 `public`；多个部署共用一个 Nacos 时各自显式配置（建议取 `<ns>`，下面「Nacos」） |
| 镜像命名空间 `GAME_IMAGE_NAMESPACE` | 镜像仓库路径前缀 | `game-java`、`ghcr.io/luyuan-java` | 无关；填进 `GAME_NAMESPACE` 会被拒启（含 `-` 与 `/`） |

将来 Helm chart 的 values 键用 `gameNamespace`，不用 `namespace`（与 `.Release.Namespace` 混淆）。

- **取值与校验**（`game-common` 的 `GameNamespace`）：`[a-z][a-z0-9]{0,27}`（1–28 个字符），且不是 `mysql` / `sys`（MySQL 系统库）/ `public`（Nacos 缺省命名空间 ID）。
  上限 28 由本机与 compose 的 MySQL 账号名 `<ns>_app` 推出（MySQL 用户名上限 32，减去后缀 `_app`；K8s 上每个写库副本一个账号，前缀可另设，ops-release-spec §7.5），校验直接强制，超长的值启动即被拒，不会拖到 `CREATE USER` 才失败。
  不 trim、不转小写：空串、首尾空白、大写一律拒启（fail-closed）。这个字符集在 Redis 键、Kafka topic、MySQL 库名与账号名、K8s 标签值与 namespace 名、
  Nacos namespace ID 里都合法、不需要转义，`<ns>:` 与 `<ns>-` 两类前缀互不为前缀，不进 hash tag、不含 glob 元字符。
  MySQL 关键字（如 `select`）语法上合法，但运维 SQL 要加反引号，建议避开。
- **机制：注入式，没有进程级全局值**（同 Spring Session 的 `spring.session.redis.namespace`、Spring Cache 的 key-prefix 的做法）：
  - `GameNamespace` 是不可变的值类型（record，构造即校验）。名字类都是持有它的不可变实例：`RedisKeys`（game-discovery，`new RedisKeys(ns)`，方法名与语义
    与引入命名空间之前相同，只是从 static 变成实例方法，前缀由 `prefix()` 给出）、`KafkaNames`（game-common，topic 基名 / 消费组缺省值 / client.id）、
    由 `KafkaNames` 构造的 `AuditTopics` / `BattleResultTopics`（game-audit），以及 `GuildStartupChecks` 的锁名（实例字段）。
    同一个 JVM 里可以并存多个命名空间的实例。
  - **Spring 进程**：game-discovery 的 `GameNamespaceProperties`（`@ConfigurationProperties("game")` + `@Validated`，字段 `@DefaultValue("game") @NotNull
    @Pattern(regexp = GameNamespace.REGEX)`）在绑定时校验；非法值抛 `BindValidationException`，由 Spring Boot 自带的 `BindValidationFailureAnalyzer` 报
    `APPLICATION FAILED TO START`（`Property: game.namespace`、`Value`、`Origin`、`Reason`）。只有「没配」才取缺省 `game`：显式给的空串（`GAME_NAMESPACE=`）
    照样被 `@Pattern` 拒绝，不会被 `@DefaultValue` 换回 game。Bean Validation 的实现是 Hibernate Validator（spring-boot-starter-validation，tech-stack.md）。
    不写自定义 EnvironmentPostProcessor / FailureAnalyzer。
  - `GameNamespaceAutoConfiguration`（game-discovery 的 `AutoConfiguration.imports`）注册三个 bean——`GameNamespace`、`RedisKeys`、`KafkaNames`——经构造器 / bean 方法参数
    注入给各模块的使用方，都是非懒加载单例（懒取 Redis 的 game-data 也在启动时完成校验）。让路规则按 Spring Boot 自动配置的惯例：`RedisKeys` / `KafkaNames`
    加 `@ConditionalOnMissingBean`，使用方自己定义了同类型的 bean（测试换实现）就让路——main 代码里另行构造它们由 `NamespaceLiteralGuardTest` 的 R3 挡住，生产上
    只有这一个出处；`GameNamespace` **不让路**：它就是 `game.namespace` 绑定校验后的值，是命名空间的唯一来源（库名核对、JDBC URL 的占位符都跟着它），另定义一个
    `GameNamespace` bean 会在注入点以 `NoUniqueBeanDefinitionException` 拒启（报错列出两个 bean 名；`GameNamespaceAutoConfigurationTest` 钉住），要换命名空间就设属性。
    启动日志打一行「部署命名空间 game.namespace=<ns>（Redis 前缀 <ns>:，Kafka 前缀 <ns>-，MySQL 库 <ns>）」；Redisson 客户端创建时的日志带 `key_prefix=<ns>:`。
    13 个 Spring 进程都直接依赖 game-discovery（game-robot 的 `NamespaceLiteralGuardTest` 核对每个 `@SpringBootApplication` 模块的 pom），自动生效。
  - **校验先于一切连接**：Redisson 客户端依赖 `RedisKeys` bean，Redis 连接在校验之后；每个 DataSource 经 Spring Boot 自带的 `AbstractDependsOnBeanFactoryPostProcessor`
    depends-on `GameNamespace`——JDBC URL 里的 `${game.namespace:game}` 只在校验通过之后才拿去建连接（否则 `mysql`、或带 `?` / `&` 的值可能先拼进 URL，
    触发 `createDatabaseIfNotExist` 或建表）；Kafka 客户端都在注入了 `KafkaNames` 的模块 bean 里创建。
  - **命令行工具**：PasswordAdmin、assetopfix（帮会 `AssetOpFixMain`、交易 `TradeAssetOpFixMain` 各一个）等不起 Spring，一律经 game-discovery 的 `GameNamespaceBinder` 取命名空间——与服务进程**同一个**绑定类型
    `GameNamespaceProperties`、同一套宽松绑定：`-Dgame.namespace` 优先于环境变量 `GAME_NAMESPACE`（与 `StandardEnvironment` 同序），assetopfix 再到它 `-f` 读的 yaml；
    没配取 game，设了空串照样拒绝；生效的值连同来源（Spring Boot 的 Origin，如 `"GAME_NAMESPACE" from property source "systemEnvironment"`）打印出来，再自己 `new`
    名字类。非法值在连任何外部系统之前退出 2。（d21ec91 里 AuditFallbackReplay / PasswordAdmin 只认精确的环境变量，`-Dgame.namespace` 被静默忽略、回落到 game，
    已统一。）game-robot、game-ops 与 `tools/*.java` 不连共享中间件，不需要命名空间。
  - **运维约定**：一个部署的全部进程与工具必须同值。推荐经环境变量 `GAME_NAMESPACE` 给（一处给值，服务进程与工具都认），不写进 yaml；`-Dgame.namespace`
    （如 `JAVA_TOOL_OPTIONS`）服务进程与工具也都认。服务进程另认的命令行参数 `--game.namespace` 与 `SPRING_APPLICATION_JSON` 工具不读，不要用这两种给部署命名空间
    （三个连库的工具另有库名核对兜底）。
    模板里的缺省值写 `${GAME_NAMESPACE-game}`（不带冒号：只在没设时取 game，设了空串照原样交给进程拒启）；**共用中间件的整栈模板写 `${GAME_NAMESPACE:?}`**
    （缺省部署也显式写 `game`，漏设即失败，不静默落进缺省部署）；不要写 `${GAME_NAMESPACE:-game}`——它把空串也换成 game，`GAME_NAMESPACE=$TENANT` 而 `TENANT`
    恰好没设时，进程会以 game 加入另一个部署的键空间、节点号租约池与库。K8s / Helm 没有 shell 式缺省值，Helm 的 `default` 同样把空值当没设：values 的 `gameNamespace`
    必填（`required`），见 ops-release-spec §7.1。本机切片：`start-slice.sh` 起进程之前按同一套规则校验；本检出里已有切片在跑（`run/pids` 里有活进程）就拒绝启动、
    不碰记录与 PID 文件；生效的值记在 `run/game-namespace`，`battle-crash-window.sh` 重启进程时读回核对（不一致或两头都没有就拒绝，不回落 game），`stop-slice.sh`
    全部停完后删掉这条记录。
- **库名核对**（规格：**库名恒等于部署命名空间**）：JDBC URL 的库名段写 `${game.namespace:game}`，部署只给地址三个变量
  `GAME_MYSQL_HOST` / `GAME_MYSQL_PORT` / `GAME_MYSQL_SSL_MODE`，不许整串覆盖（会冲掉各服务自己的锁等待时限与隔离级别，deploy-ci-spec §2.2）。
  - 连库的服务进程：game-discovery 的 `NamespaceDatabaseVerifier`（BeanPostProcessor，由 `GameNamespaceAutoConfiguration` 登记）在每个 DataSource 初始化完成、交给任何使用者
    （表结构核对、MyBatis、业务存储）之前执行 `SELECT DATABASE()`，必须等于 `<ns>`，否则抛 `IllegalStateException` 拒启（Spring Boot 缺省流程报告），
    一张表都不建；连不上库同样拒启（报错只带 SQLState 与错误码，驱动消息里可能有连接串）。只核 MySQL 系，测试用的 H2 跳过。这些进程本来就在启动期连库
    （Druid `initial-size` ≥ 1），不新增启动依赖。防的是「命名空间与库分属两个部署」：例如把连接串写死成别的部署的库 `…/game`，`GAME_NAMESPACE=t1`
    的进程会拿 t1 的 Redis 与 Kafka 去配 game 的库，player 行、`owner_epoch` 围栏、运维表都写进另一个部署。
  - 命令行工具：assetopfix、PasswordAdmin 连上库后、写库 / 读口令之前做同一个核对（game-common 的 `NamespaceDatabaseCheck`），不一致退出 2、报错不带 URL。
  - **应急开关**（只给库名偏离规格的存量部署，放行时打 WARN）：服务进程 `game.mysql.expect-database`，与 `game.namespace` 同一种标准做法——game-discovery 的
    `GameMysqlProperties`（`@ConfigurationProperties("game.mysql")` + `@Validated`，`@Pattern("\S+")`）绑定校验，设了空值由 Spring Boot 的标准绑定校验报告
    （`APPLICATION FAILED TO START`，Property / Value / Origin / Reason）拒启；环境变量写 `GAME_MYSQL_EXPECT_DATABASE`（宽松绑定兼容的「横线换下划线」写法，文档沿用）
    或规范写法 `GAME_MYSQL_EXPECTDATABASE`，两种都认（`NamespaceDatabaseVerifierTest` 钉住）。工具 `--expect-database`（PasswordAdmin）/
    `-expect-database`（assetopfix）。用了它就意味着部署偏离规格，应安排按 db-migrations M13 迁到「库名 = 命名空间」。
- **跟命名空间走的**（共享中间件里的名字）：
  - Redis 键与 pub/sub 频道：前缀 `<ns>:`，唯一出处注入的 `RedisKeys` 实例（前缀在构造时定下，覆盖全部生成方法；Lua 里经 ARGV 拼的前缀与 SCAN 模式都由它推出）。
    Redisson 由对象名派生的内部键与频道（`redisson__timeout__set:{<ns>:…}`、`redisson_lock__channel:{<ns>:…}`）随之隔离——但它们**不以 `<ns>:` 开头**，
    按前缀批量改名 / 删除时要另外处理（db-migrations M13）。
    匹配票据的 `queue_key` 字段与 `{match}:index` 的成员里嵌着完整键名，同一命名空间内自洽；`parseMatchQueue` 把别的命名空间的队列键当坏成员。
    **不用 Redisson NameMapper**：它管不到 ARGV 前缀和 SCAN 模式，会静默读到别的部署。
  - Kafka：topic 基名、消费组缺省值、client.id 的前缀 `<ns>-`，唯一出处注入的 `KafkaNames` 实例（transactional.id / group.instance.id 现在没有，将来加也必须经它）。
    消费组的缺省值只在代码里（`KafkaNames.dataTransactionLogGroup()` / `dataPlayerSnapshotGroup()` / `matchRatingGroup()`），yaml 不写；显式覆盖的消费组不强制带前缀（装配处打 WARN）。
  - MySQL 库名：见上面「库名核对」。帮会建哨兵行的命名锁 `game_guild_insert_guard_init:<ns>`（GET_LOCK 的名字整个实例共用）。
    compose 的 infra 不读 `GAME_NAMESPACE`（共用的 infra 不属于任何部署）：第一次初始化时预建哪个库由独立变量 `GAME_MYSQL_INIT_DATABASE` 决定
    （`MYSQL_DATABASE: ${GAME_MYSQL_INIT_DATABASE-game}`：没设预建 game，设成某个部署的 `<ns>` 就预建它，空值什么都不预建）。
- **Nacos**（`nacos` profile）：**不由部署命名空间自动推导**，缺省落在 public（与以前相同）。多个部署共用一个 Nacos 时，各部署显式给（都是 Dubbo 自带的写法）：
  - **推荐**：在 `GAME_NACOS_ADDR` 里带 `?namespace=<ID>`（如 `GAME_NACOS_ADDR=127.0.0.1:8848?namespace=t1`，yaml 拼成 `nacos://127.0.0.1:8848?namespace=t1`）——
    只是一个环境变量，容器 / K8s 都好给；
  - 或 Dubbo 的配置项 `dubbo.registry.parameters.namespace`，但只能以**键名原样**的属性源给：`-D` 系统属性（如 `JAVA_TOOL_OPTIONS`）、`--` 命令行参数、
    `SPRING_APPLICATION_JSON`。
  - **不生效的写法**：环境变量 `DUBBO_REGISTRY_PARAMETERS_NAMESPACE` 与方括号写法 `dubbo.registry.parameters[namespace]`，服务都静默注册进 public。
    生产进程里 Dubbo 从两条路径拿配置，环境变量写法在两条上都进不了 `parameters`（Dubbo 3.3.6，2026-10-12 实测）：
    ① **Spring → Dubbo**：Dubbo 的 Spring 集成只把 Spring Environment 里键名以 `dubbo.` 开头的属性交给 Dubbo，环境变量名不以它开头，枚举时被滤掉；
    ② **Dubbo 自己读进程的环境变量**（`EnvironmentConfiguration`）：按 OS 风格键名能匹配到 `dubbo.registry` 下的 `parameters-namespace` / `PARAMETERS_NAMESPACE`，
    但取 Map 型的 `parameters` 子属性时第二层换算又补上 `DUBBO_` 前缀、对不上，得到空表——**Dubbo 不会把系统环境变量映射成 Map 型的 parameters**。
    方括号写法在 Spring → Dubbo 这条路径上被解析成空表。上面两种生效的写法下，注册中心与配置中心都落在 `namespace=t1`（d21ec91 用 game-chat 的 jar 起整个进程实测）。
    game-chat 的 `NacosRegistryNamespaceTest` 两条路径都钉：①在同一个 JVM 里照 Spring 集成的路径建 `RegistryConfig`；②起一个设了**真实**环境变量的子 JVM
    （`DubboRegistryEnvProbe`，同一个探针以 `-Ddubbo.registry.parameters.namespace` 启动作对照）。哪天 Dubbo 改了任一条路径，对应的用例会失败，届时同步改本节与 env.example。
  各 `application-nacos.yaml` 不配这个参数（`NamespaceLiteralGuardTest` 守着）。多注册中心写法（`dubbo.registries.*`）要逐个配置。
  **部署前置条件**：先在 Nacos 控制台或 OpenAPI 建好**命名空间 ID 恰好等于所配值**（建议取 `<ns>`）的 namespace（显示名随意），无论 Nacos 版本是否强制预建——
  控制台不填 ID 会生成 UUID，与配置的值对不上，服务也不会出现在你建的那个命名空间下。
  **待在真 Nacos 上核对**（PARITY「部署命名空间」行登记）：注册、元数据中心、配置中心三处落点。Dubbo 3.3.6 的字节码显示注册中心兼作元数据中心时
  `putIfAbsent` 继承这个参数、兼作配置中心时 `setNamespace(registry.group)`（没配 group 时为 null，跳过），推断三者都落在所配的 namespace，没有实测。
- **不跟命名空间走的**（代码身份与本机名字）：配置键前缀 `game.`、环境变量前缀 `GAME_`、Java 包 `com.game`、Maven 模块与 proto 包；指标名 `game_*`
  （部署之间靠 Prometheus 的目标标签区分，见「可观测性与 ID」）；HTTP 运维头 `X-Game-*`；Dubbo 鉴权附件键 `game-auth-ts` / `game-auth-mac`、`game-budget-ms` 与服务分组；
  HMAC 域分隔串 `game-login-queue`（租户之间靠不同的密钥隔离）；`spring.application.name`（注册层的隔离由 Nacos namespace 承担）；
  十个隔离 Dubbo 模块的应用名（不配注册中心、按节点直连）；实例 id / 租约持有者 / 作业执行者的值（`game-data-<uuid>` 等，是存进去的值不是名字）；
  键里前缀之后的结构（节点类型、hash tag、字段名）；Redis DB 号；Sa-Token 的外部键；pbmysql 的结构同步锁（已按 `DATABASE()` 区分）；表名；
  topic 的代次后缀与分区规格；本机的 `run/` 目录、compose 项目名、K8s namespace、镜像名。
- **可观测性与 ID**：指标名不带命名空间，部署之间靠抓取目标的标签区分——K8s 上按「一个部署命名空间 = 一个 K8s 应用 namespace」，Prometheus 重标加
  `namespace ← __meta_kubernetes_namespace`，告警规则的 `by (…)` 与 Alertmanager 的 `group_by` 都带上 `namespace`，Loki 本来就有 `namespace` 标签
  （ops-release-spec §5.2、§5.12、§5.13 的 2026-10-12 补记）。**`namespace` 标签只有一个取值域：K8s 应用 namespace 名**（`game-java`、`game-java-staging`……），
  看板、告警规则的单元测试、Loki 与指标的关联都按它写。compose / 静态目标也给同名标签、取同一个域：`namespace=<对应的 K8s 应用 namespace 名>`——compose 整栈
  就是它的项目名（缺省 `game-java`，与 K8s 的缺省同名；同一台主机的第二套整栈用 `-p` 换的项目名），**不填部署命名空间 `<ns>`**（`game`、`t1` 是另一个取值域，
  混填会让同一个标签在两种环境里对不上）。部署命名空间与 K8s 应用 namespace（或 compose 项目名）一一对应，对照写在各环境的部署清单（Helm values 的
  `gameNamespace` 与 release 所在的 namespace 就是一对）；要按 `<ns>` 查 Redis 键或库时按这张对照换算。NetworkPolicy 只认本 K8s namespace 的 Pod，
  按「谁调谁」逐端口放行，两套部署分属两个 K8s namespace 时互不相通（同一个 K8s namespace 里放两套部署是不支持的形态：互通只剩 HMAC 一道防线、告警按 zone 合并）。
  **ID 只在部署命名空间内唯一**：节点号租约池按命名空间分开，同一个 Redis 上两套部署会各自发出相同的 `player_id`、雪花号、作业号；跨部署检索日志、汇总数仓时
  必须带部署维度（K8s namespace 或 `<ns>`）。同一台主机起第二套 compose 整栈要换项目名（`docker compose -p …`）。
- **边界：这是命名隔离（防误串），不是安全边界**。Redis 只有口令（`game.redis.*` 没有 username），Kafka 没有 SASL / SSL 配置，按租户的 ACL 现在配不了；
  而且 Redis ACL 不过滤 SCAN 的结果。只有数据库做得到：K8s 上每个写库副本各有自己的账号，只有本部署那个库的权限（ops-release-spec §7.5）。后续项：给 `game.redis` 加 username 后按
  `~<ns>:* &<ns>:* ~redisson__*{<ns>:* &redisson_*{<ns>:*` 配 Redis 用户；给 Kafka 接入 SASL 后，**ACL** 按 PREFIXED `<ns>-` 授 Topic 与 Group（将来有事务时再加
  TransactionalId），**配额**按租户的 SASL principal（user 实体）配——Kafka 的配额只能按 user、(user, client-id)、client-id 的精确名或 `<default>` 配，没有前缀匹配，
  而 client.id 里还带节点地址等变量，按 client-id 配租户配额做不到。client.id 带 `<ns>-` 前缀的作用只是便于在 broker 日志与指标里辨认租户，不承载配额。
  各部署的密钥必须不同（`GAME_GATE_TOKEN_SECRET`、`GAME_DUBBO_SECRET`、`GAME_NODE_LINK_SECRET`、`GAME_BATTLE_TOKEN_SECRET`、`GAME_ASSET_OP_SECRET_GUILD` 等）：
  域分隔串与附件键不带命名空间，密钥相同时票据与调用可以在两个部署之间重放。**怎么选**：dev / CI / 演示可以按命名空间共用中间件；生产缺省各部署一套
  （物理隔离），要共用必须先落地 Redis username 与 Kafka SASL ACL（ops-release-spec Q54 的 2026-10-12 补记）。
- **风险与约束**：只支持单机 Redis（`useSingleServer`）；共用同一个 DB 时 SCAN（好友在线目录）会被别的部署的键稀释，可给各部署不同的 `game.redis.database`；
  将来共用 Redis Cluster 时 `{match}` / `{rank}` 等 hash tag 不带命名空间，多个部署的同类热点压到同一个槽。命名空间只保证本系统的部署之间不撞键，
  同一个 DB 里的别的应用要用不同的 DB 号或实例。各进程的命名空间不一致不会串数据，但表现为「彼此看不见」（gate 找不到 scene 目录、match 收不到对局结果）。
  命名空间定下后不能在线改：改了就是空的键空间、空库、新 topic 与新消费组位点（迁移见 db-migrations M13，不提供工具）。共用实例的资源争用（maxmemory、Kafka 吞吐、
  MySQL 连接数）不在命名能解决的范围内，要做容量规划。
- **测试与守卫**：测试直接构造实例——每个测试类一行 `new RedisKeys(GameNamespace.of("game"))` / `new KafkaNames(...)`，非缺省命名空间就另构造一个（同一个 JVM 里并存）；
  Spring 上下文测试用属性 `game.namespace=…`（`ApplicationContextRunner` 加 `AutoConfigurations.of(GameNamespaceAutoConfiguration.class)`）。不用系统属性钉值、
  不分 surefire 执行，main 里也不放缺省实例或静态工厂（那就是绕过注入的入口）。金样（`RedisKeysGoldenTest` 反射核对 74 个实例方法全有金样、各模块的 Kafka 金样、
  `GuildLockNameGoldenTest`）的期望字面量与引入命名空间之前一个字不差。守卫分三层：类型层（`RedisKeys` 的 public static 只剩 `GAIN_BLOCK_*`、`KafkaNames` 没有静态方法、
  `GameNamespace` 没有可变静态状态）；game-robot 的 `NamespaceLiteralGuardTest`（main 非注释行不出现 `game:`；`"game-…"` 字面量只能是按文件登记的代码身份；
  只有装配类与三个命令行工具能构造命名空间 / `RedisKeys` / `KafkaNames`；旧的全局机制、`@Tag("namespace")` 与 surefire 钉值不回来；9 条 JDBC URL 金样；nacos yaml
  不配 namespace；13 个进程都依赖 game-discovery；compose 预建库写 `-game`）；`SliceScriptsTest`（两个脚本的命名空间校验逐字相同、切片记录与读回核对）。
  三个 `-Dgame.it.*` 门控用例（`NamespaceRedisIsolationIntegrationTest`、`NamespaceKafkaTopicsIntegrationTest`、`NamespaceMysqlDatabaseIntegrationTest`）在同一个 JVM 里
  构造 game 与 nstest 两个实例连真中间件，验证的是名字层的隔离（Redis 键与节点号租约、topic 建立、库名），不是两套部署同时运行；CI integration job 执行。
- **验证同一套 infra 上的两个部署**（端到端，手工；CI 不覆盖）：`start-slice.sh` 的端口写死、`run/` 共用，同一个检出不能同时起两套；先 `GAME_NAMESPACE=t1 tools/local/start-slice.sh`
  跑 robot、停掉，确认 `t1:*` 键、`t1-*` topic、`t1` 库出现而 `game:*` 与库 `game` 不变，再用缺省值起一套；要并行就用两个检出或两台机器、共用 infra。
  用 nacos profile 验证时两套各在 `GAME_NACOS_ADDR` 里带自己的 `?namespace=`（先建好对应 ID 的 Nacos 命名空间）。

## 7. 存储

本文各节（不止本节）的键名、topic、消费组示例里的 `game:` / `game-` / 库 `game` 均指缺省部署命名空间（§6.2）：一般地是 `<ns>:` / `<ns>-` / 库 `<ns>`。

- MySQL 库 `<ns>`（部署命名空间，缺省 `game`；与 mmorpg 的库隔离）：`account`、`player`、`player_state`（各玩法的持久化数据，protobuf `game.storage.PlayerState`，与 `player` 行同事务、同围栏写入）；建表脚本在 `game-player-store/src/main/resources/db/game-player-schema.sql`
  （只 `CREATE TABLE IF NOT EXISTS`，存量库的结构变更按 [db-migrations.md](db-migrations.md) 手工迁移）。
- **区服目录 / 白名单 / 登录公告**（`zone_config`、`zone_whitelist`、`announcement`，同库）：建表脚本在
  `game-gateway-store/src/main/resources/db/game-gateway-schema.sql`，由 game-gateway 启动时执行并按 `game.gateway.seed-zones` 播种库里没有的区；
  运维经 game-data 的 `/admin/zones`、`/admin/whitelist`、`/admin/announcements` 改（令牌 + 操作人 + 审计，管理端口缺省只绑本机）。
  game-gateway 读：区服准入、HTTP 登录、区服列表走 `ZoneDirectory`（整表快照、1 s 过期，读失败也缓存 1 s，准入 fail-closed），
  区服列表的状态再叠加 `ZoneHealthProbe`（每 5 s 读 Redis 节点目录：无 gate DOWN、无 scene DEGRADED，负载档 = 在线 / capacity，
  快照 15 s 过期变 UNKNOWN）。时刻一律整数（开放 / 公告时刻 Unix 秒，创建 / 更新 Unix 毫秒）。
- 玩家名全服唯一且大小写 / 全半角不敏感：唯一索引 `uk_player_name_key` 建在 `name_key` 上，键只由 `PlayerStore.nameKey` 计算
  （NFKC → 去首尾空白 → `Locale.ROOT` 小写）。建角撞到主键（`player_id` 重号）是不变量被破坏，抛异常，不报「重名」。
- **proto 声明的表（game-pbmysql）**：行本身就是一条 protobuf message 的表（好友、邮件、帮会等社交服务，game-data 的运维作业表（§4.5），以及 game-match 的评分两张表
  `match_rating` / `match_rating_applied`（批次 6.4，§4.24；Java 自有 proto `game/match/match_tables.proto`，db-migrations M11）；
  mmorpg `proto/db`、`proto/friend/friend_table.proto`、`proto/guild/guild_db.proto` 里带 `OptionTableName` 的消息）
  不手写 DDL 与 Mapper，用 `com.game.pbmysql.PbMysql`（用户自有库 proto2mysql 的 Java 实现，对齐 Go v0.2.0）：
  1. **声明**：表名 / 主键 / 索引 / 唯一键 / 自增 / TiDB 选项写在 message option 上（本模块的 `proto2mysql/proto2mysql_option.proto`
     或 mmorpg 的 `proto/db/proto_option.proto`，按扩展字段号读，两套同号）；必要时注册时传 `TableOption` 覆盖。
     每个字段一列、列注释 `pb:N` 记字段号；标量按类型落列，子消息 / repeated / map 落 MEDIUMBLOB（wire 裸字节），
     Timestamp 落 `DATETIME(6)`（UTC、可空）；主键 / 唯一键里的 string / bytes 是 `VARCHAR(N) utf8mb4_0900_bin` / `VARBINARY(N)` 整列
     （默认 N = 191，`max_length` 可调）。真实 oneof、sint / fixed 类型、浮点主键、repeated Timestamp 在注册时就拒绝。
  2. **建表 / 升级**：服务启动时在一条自动提交的连接上 `syncAll`：表不存在就建；存在则**只扩不缩**——只 ADD 缺的列、索引、唯一键
     （以及线上完全没有的主键），从不 MODIFY / CHANGE / DROP。线上列比 proto 窄、缺 `pb:N` 注释、NULL / DEFAULT / 自增属性不同、
     同名索引或主键定义不同、按字段号认出的改名都抛 `SchemaDriftException`（列出差异与对齐所需语句，本表不执行任何 DDL），
     服务应当起不来、由人工迁移。整轮持 MySQL 咨询锁，多副本同时冷启动不会互相撞 DDL。字段号永不复用（删字段写 `reserved`），
     改名 / 改类型走 expand→migrate→contract。滚动发布期间旧副本重启只会看到「线上多出来的列 / 索引」，不会回退。
  3. **读写**：所有方法都接收调用方的 `Connection`，事务边界由业务代码掌握（同一事务里改多行、`findOneByPkForUpdate` 锁行）。
     语句全部显式列出列、参数绑定；读回按列名取值。`save` 是整行保存（备用唯一键撞上别的行时抛 `DuplicateKeyException`
     而不是改那一行），`upsert` 是单语句 ODKU（撞上别的行时静默不改），`insertIgnore` 只把 1062 解释成「已存在」。
     `updateByPk` 写整行（零值照写，与 Go 版只写已赋值字段的 `Update` 不同），只改部分列用 `updateFieldsByPk`。
  4. **注意**：`where` 参数是裸 SQL，取值一律走参数；uint64 / uint32 的大值（Java long / int 为负）作 `where` 参数时要用 `PbMysql.uint64(..)` / `PbMysql.uint32(..)` 换成无符号值
     （`findAllByKvIn` 知道列类型，自动换）。proto3 `optional` 的 presence 不落库（读回的 0 带 presence，与 Go 版相同）。
     阻塞 I/O：只能在存储线程池里调，不得在 Netty I/O 线程或场景逻辑线程上调（AGENTS.md §3 线程所有权）。
  `player` / `player_state`（归属围栏、按玩法拼装的状态载体）仍走 MyBatis + 手写脚本，不迁到 game-pbmysql。
- **`player_state` 的分段**（`game.storage.PlayerState`，每个玩法一个字段，字段号永不复用）：1 朝向、2 货币、3 属性加点、4 背包、5 任务、6 当前气血法力、7 宝宝、
  8 资产通道账本 `asset_ledger`（§4.12）、9 回合制战斗结算账本 `battle_ledger`（批次 6.3，§4.23：`BattleLedgerState{applied[]}`，每条 `{battle_id, applied_at_ms}`，
  按 battle_id 无符号升序写出；只登记「已应用、销账未确认」的局，稳态 0～1 条，上限 64）。两本账本都与资产在同一份记录里、随同一次带 `owner_epoch` 围栏的写落库——
  「这条指令 / 这一局已应用」与资产同生共死；各层不认识的字段原样带回，滚动升级或回滚期间旧版本不会把新段抹掉。加一段只登记字段号、不改表结构（db-migrations M10）。
  GM 回档把两本账本与货币 / 背包 / 宝宝一起算作不可拆的资产组（§4.5.1）。
- Redis：全部键带前缀 `<ns>:`（缺省 `game:`，§6.2），默认 DB 12（与 mmorpg 的开发数据隔离），键名只经 `com.game.discovery.RedisKeys` 生成；各类键在用到它的小节里说明。
  回合制战斗的四类键——战斗锁 `game:battle:{<pid>}:lock`、待结算记录 `game:battle:{<pid>}:settlement`、已销账墓碑 `game:battle:{<pid>}:settled:<battle_id>`、
  活动结果副本 `game:battle:activity-result:<battle_id>`——见 §4.23 的键表，部署约束见 §6。
  匹配的键（批次 6.4）全部以 `game:{match}:` 开头、共用一个 hash tag——队列注册集 `index`、队列 `queue:<mode>:<config>`、评分镜像 `rank:…`、凑单锁 `lock:…`、票据 `ticket:<pid>`、
  弹组 / 回队首的重放标记 `pop:<token>` / `requeue:<token>`、切磋的 `challenge:<id>` / `challenge-target:<pid>` / `challenge-done:<id>`、战斗落点记录 `battle:<battle_id>`——见 §4.24 的键表；
  只有 game-match 写它们，排队与票据的权威数据只在 Redis（评分在 MySQL）。
  观战的两类键（批次 6.5）同在这个 tag 下：观战标记 `game:{match}:watching:<pid>`（STRING，360 s）与可观战索引 `game:{match}:watchable`（ZSET，无 TTL，按分数判过期）——见 §4.24 的键表与 §4.24.1；
  它们只是提示与索引，丢了不影响战斗本身（标记丢了的后果是开局清退摘不到这名观众，索引丢了的后果是在打的场次不在列表里）。
- **每账号角色上限**（默认 5）由数据库保证：`PlayerStore.createPlayerWithinCap` 在一个事务里先 `SELECT ... FOR UPDATE`
  锁账号行（主键记录锁，无间隙锁）、再数角色、再逐个候选名插入。锁住之后才建立一致性读快照，所以一定看得到上一个持锁者
  已提交的插入；多个 login 实例并发建角也突破不了上限。每个事务只锁自己账号的一行，没有跨账号锁序，不引入死锁。
  login 进程内的 `accountsInFlight` 只用于快速回 2005。
- **归属区**（角色属于哪个区）就是 `player.zone_id`（`INT UNSIGNED NOT NULL`），与角色行同一条 INSERT 写入：批次 5.4（X16）起取**建角时会话所在的 zone**（gate 填进 `SessionContext.zone_id` 的它自己的 zone），
  不再取 login 进程的 `game.zone-id`——Java 的 login 一个服务全部 zone；会话 zone 为 0 回 14 {2060}（fail-closed）。读者：角色列表（48 / 14）、组队 / 帮会 / 聚宝斋的区内隔离（`PlayerHomeZones`）、好友资料、game-data 的整区快照与回档。
  写入之后不再改：**合服、跨 zone 传送与登录都不动它**（交出并释放的 `SET` 里没有它）；存盘不按归属区路由（全部 zone 共用一个库）。
  不要与另外三种 zone 混用：位置记录的 zone（所在 zone，GO-5 与落点用）、在线目录的 zone（gate 的 zone，推送寻址）、`SessionContext.zone_id`（入口 zone）。
  **没有按区的写入闸**：原来每区 64 行的合服围栏（表 `zone_merge_fence`，检查点 F1 / F2 / F4）2026-12-25 整个删除，C++/Go 版同样删了。合服不停服、只写映射，没有流程会去关它；
  留着只让同一个区写玩家的事务在 TiDB 上一笔一笔排队（没有共享的行锁）。要停写只有全局写闸 `route_meta.writable` 一种：写玩家的事务先核它，再按无符号升序锁涉及的玩家行（`PlayerRouteAuthority`）。
  `RedirectOnEnter` 不做：C++/Go 版同样缺省关着。
- **不停服合服的读侧**（2026-12-25，对齐 mmorpg `docs/ops/merge-zone-runbook.md`）：合服只往 `zone_merged_into` 写一行「源区 → 目标区」，玩家、帮会、商品一行都不改，**读的时候**把记录里的原始区解析成最终区。写侧、操作步骤与撤销见 [live-zone-merge.md](live-zone-merge.md)。
  - 解析器 `com.game.common.zone.MergedZoneResolver`：不可变的一份映射，`resolveFinalZone`（最多 16 跳；成环、超跳数、出现 0 号区时整份作废）、`sameFinalZone`（按区比较，两边都解析）、`memberZonesOf`（按区查表，`IN (全部原始区)`）。
  - 事务里要用就与业务读同一事务现读（`PlayerHomeZones` 即是，返回的已经是最终区）；高频或进程内的比较用 `com.game.discovery.zone.MergedZoneCache`：每 5 秒重读一次（单次 3 秒），读失败或映射不成立时**保留旧的一份**并计 `game_merged_zone_refreshes_total{result="error"}`；
    **启动时读不到就拒绝启动**——没有映射就会把同一个区的人判成两个区。因此读库故障期间不要重启已在跑的副本。合服与撤销都在约 5 秒内对新请求生效。
  - 一次判断只取一份（`current()` 取一次、两边用同一份解析）。**写库永远写原始区**，解析只在读时做；给客户端的是最终区。
  - **物理的区不解析**：gate、场景节点、玩家位置、在线目录、`BattleRouting.zone_id`、会话的入口区。所以免排队回场判断（会话 / 位置的区）、进场选场景都不受合服影响；从源区的 gate 建角照常，角色归属仍记源区，读出来是目标区。
  - login 已接：角色列表 48 / 14、按区数角色（`countZoneRoles`，数目标区名下全部原始区；0 号区与读库失败都报错，不回 0）、聚宝斋人民币寄售的卖家归属区（上架那一刻的最终区，写进合同后不再解析）。friend 的资料、推荐与在线目录也按最终区。
  - trade 已接（2026-12-25）：聚宝斋按区浏览带上合进来的全部原始区，详情、收藏的可见性两边都换算到最终区再比，回给客户端的区号是最终区。
    组队已接：同区判定（申请 / 审批 / 邀请 / 接受 / 开战那一刻）、队伍视图与推送；名册与开战原件里仍是原始区。聊天没有按区的规则，不涉及。
- **玩家数据归属协议**（`PlayerStore`，唯一出处；列 `owner_epoch` / `owner_released` / `owner_lease_until`）：
  1. **夺权**（login 进游戏，分配到场景之后）：只有上一个写者**已释放**（`owner_released = 1`，最终写回已落库）或它的
     **租约已过期**（`owner_lease_until < now`）时，`owner_epoch` 加一、`owner_released = 0`、租约 = 现在 + 30s；
     否则返回「仍被持有」。拿到新 epoch 的 scene 实例是该玩家数据的唯一写者，加载到的一定是上一个写者写回后的状态。
     不变量的一般形式是**「归属持有者是唯一写者」**：持有者通常是 scene 实例，批次 7.2b 起也可以是 game-data 的运维作业（第 7 步）。
  2. **仍被持有**：login 经 Redis pub/sub（`game:owner-takeover`，消息 `game.api.OwnerTakeover`）请持有者让出，
     在 `game.login.owner-claim-wait`（默认 3s）内退避重试（100ms 起翻倍、封顶 800ms，每次重试都重发请求）；
     等不到就先受理，由 gate 隔 1–2 s 重发接着等，至多 35 s，到头推 23 {3023}（§4.1「等归属的进游戏」）；所在 scene 被 `kill -9` 后立即重登走的就是这条路，
     客户端不会被退回选服。持有该 epoch 的 scene 实例写回并释放、给旧会话发 `PlayerKicked`（23 {2017} 后断开）；
     还在加载中的进场取消并释放。这就是 Java 版的顶号，也覆盖了「LeaveGame 后立即 EnterGame」「断线后立即重连」时
     上一次离场写回还没落库的情形。
     **旁人的画面不跟着换**（主仓 `player-connection-lost-hold.md` §5 第 3 步）：来接管的几乎都是他本人（断线重连、换 gate、换设备），
     所以让出时不发 51（正在走的先发一条停下的 133），实体号、样子和还显示着他的人留 5 秒（`SceneWorld.Departed`）。5 秒内他又进到本节点就沿用原实体号：
     回到原场景原位、样子没变，还看得见他的人什么也不收，客户端没显示着他的人收 21；换了场景或变了样子，原来的人收 51、看得见他的人收 21。
     5 秒还没回来就补 51，之后再进是新的实体号。与主仓不同的是内存实例照样重建，运行时状态来自刚写回的存档；跟随队形不带过来：
     客户端每次进场都会重报跟随，跟着他的队员在他进场后重新接上。
  3. **续约**：scene 每 10s（租约的 1/3）把内存里持有的归属批量续到现在 + 30s，每 50 人一笔事务（先按升序逐行锁再续，
     人多了先锁住的行会让存盘、交易等太久）；读到行、确认续不上的（epoch 已被夺走、已释放）
     立即移除实例（不写回——只会被围栏拒绝）并踢掉会话。库慢而没续成的那一批不算失去，下一轮再续。scene 死掉或与库失联超过 30s，别的会话可以强制夺权，
     代价是它自上次离场写回以来的增量丢失（首批只在离场时写回）。
  4. **释放**：玩家离开（主动 / 断线保留到点 / 停服 / 被接管）一律「最终写回并释放」（带 epoch 围栏）；
     没进成的进场（scene 拒绝、加载中离开、链路断开时还在加载、被同会话的新进场取代）scene 只释放；
     `PlayerEnter` 从未写上链路的（gate 会话已在关闭、链路层已关、建链失败）gate 调 `abandonEnter` 由 login 释放。
     都带 epoch 围栏：旧写者碰不到新 epoch。唯一只能等租约过期的是「gate 进程在收到 login 应答后、发出 PlayerEnter 前崩溃」
     与「PlayerEnter 已写出但链路随即断开、scene 没收到」。另一种同类情形是 **gate 调 login 已超时（5 s）、login 之后才夺到归属**：迟到的应答被 Dubbo 消费端丢弃、到不了 gate，
     那次夺到的 epoch 没人持有、也没人代为释放；批次 5.4 起由 login 的 `game.login.enter-game-budget`（4 s）挡住（预算用完就不再分配、不再夺权，§4.1），
     残余只剩派发层排队超过约 1 s 的过载情形（预算从处理器开始算）。
  5. 租约比较用各进程的墙钟（login 判过期、scene 续约）：两端时钟偏差必须远小于 30s（部署要求 NTP）。
  6. **交出**（跨节点换图，批次 5.2，§8.1；`PlayerStore.handOffOwnership`）：持有 E 的 scene 用**一笔事务**同时写回冻结快照、把归属交给下一代——
     `UPDATE player SET <快照>, owner_epoch = E+1, owner_released = 0, owner_lease_until = L_i
     WHERE player_id = ? AND owner_epoch = E AND owner_released = 0 AND owner_lease_until >= now_i + M`，同事务 upsert `player_state`
     （`saved_epoch = E`）。提交即证明源节点的最终状态已落库、从此只有 E+1 的持有者能写：旧 epoch 的迟到写（在线存盘、写回、续约、只释放）
     全被前面的围栏拒掉。E+1 在目标节点交出进场之前无人持有、也没人续约（gap）；目标节点加载时库里不是 E+1 就拒绝进场。
     - **安全边际 M**（`game.scene.transfer-lease-margin`，缺省 15 s；启动校验 续约周期 10 s < M < 30 s − 10 s）：每次尝试开始时 E 至少还剩 M 的租约，
       冻结中照常续约，所以从第一次尝试起 M 之内不可能有人夺到 E 的下一代。剩余不足回 `LeaseTooShort`（什么都没改，原地解冻、推 23 {3023}）。
     - **租约值作本次标识**：每次尝试现取 `now_i`，写 `L_i = now_i + 30 s` 并记下。存储层重试时得到「epoch 不是 E」而行是
       (E+1, 未释放, 租约 ∈ 之前某次的 L_j) 就改判为自己的提交（第一次已提交、应答丢了）；与本次的 L_i 相同或是别的值都不改判。
     - **结局不明时探测**（重试用尽、非瞬时故障、线程池拒绝；`PlayerStore.probeOwnership`）：`SELECT owner_epoch, owner_released, owner_lease_until … FOR UPDATE`
       加锁读——它会等仍持有行锁的在途交出事务结束，所以读到 (E, 未释放) 时那笔一定已回滚、不会再提交。(E, 未释放) → 没提交（原地解冻）；
       (E+1, 未释放, 租约 ∈ {L_i}) → 已交出；别人的租约、已释放、玩家不在，或到截止（第一次尝试 + M − 2 s）仍判定不了 → 失去（fail-closed：
       移除实例、不写回、推 23 {3023} 后断开）。读失败在截止前退避重试（封顶 1 s），至少读一次；交出任务根本没执行（被池拒）时不读库、直接判没提交。
     - **时限**：交出事务（不含提交）与探测读都受 `game.scene.transfer-probe-statement-timeout`（缺省 3 s，≥ 1 s 且小于 M）约束，经 Spring 事务超时逐次设置；
       行锁被占时尝试以超时失败（`QueryTimeoutException` 或 `TransactionTimedOutException`，事务已回滚），按瞬时故障重试 / 交给探测，而不是在冻结里一直等。
     - **冻结中的归属事件**：续约报失去 E、冻结前就在途的在线存盘回来被围栏拒，都不踢人（提交之后 E 当然续不上），由交出结局裁决；
       被请求让出 E（顶号）只记下，结局出来后处理。
     - **新 epoch 的租约** 30 s（同夺权）；目标节点交出进场成功后立即单独续约一次（`OwnerLeaseRenewer.renewSoon`），把余量拉回 20 s 以上。
     - **E+1 的释放方只有三个且互斥**：源节点（只在确知 `PlayerTransfer` 没发出时：冻结中会话离开 / 被顶号、实例已被停服写回等路径移出、
       链路已断或写失败、结局送不到逻辑线程）、gate 的 `abandonEnter`（只在确知 `PlayerEnter{E+1}` 没发出、或改绑指令对不上绑定 / 内容非法时）、目标节点（进场失败 / 离场）。
     - **残余**（都只能等 E+1 的租约过期，至多 30 s；库里是冻结快照，数据不丢）：
       R-J1 E+1 已提交、`PlayerTransfer` 已写进 socket，但 gate 进程随即崩溃（与第 4 步「PlayerEnter 已写出但链路随即断开」同级）；
       停服时在途交出 / 探测的结局在停服预算内没处理完（记 ERROR，§5「scene 停服」），或 `PlayerTransfer` 的异步写失败回调在存储线程池关闭之后才到（极少见）。
       R-J2 探测的锁等待一直超时（库端事务因网络分区迟迟不结束）→ 判失去、断开，可能误判一笔其实会回滚的交出（fail-closed，代价是玩家重登）。
       R-J3 gap 期间位置记录仍指向源节点（见下「玩家位置与短线重连」），资产通道多一次 NOT_HERE 重投。
       另外 M 与第 5 步同一前提：各进程墙钟偏差须远小于 M，启动校验只能约束配置、不能约束时钟。
     - **交出并释放**（批次 5.4 跨 zone 传送，§8.2；`PlayerStore.HandOffMode.RELEASE`，六参数 `handOffOwnership`）：同一笔事务，只是 `owner_released = 1`（`PlayerMapper.updateStateAndHandOff` 把这一列改成参数，
       判定条件不变；5.2 的同 zone 交出是 `HOLD`，五参数形式）。跨 zone 的第二条腿本来就是目标 zone 的一次登录，E+1 应当**无人持有**——第二条腿与「旅途失败后从任何入口重登」的夺权都立即成功（E+2），不用等 30 s 租约；
       推进一代而不是在 E 上释放，是因为最终写回 `updateStateAndRelease` 只判 `owner_epoch = E`、不要求未释放，在 E 上释放后 E 的迟到写回仍能落库。
       重试改判与探测按模式查表：RELEASE 下 (E+1, 已释放, 租约 ∈ {L_i}) → 已交出，读到 ≥ E+2 → `Superseded`（已交出且已被别的登录接管，源节点踢 2017；交出改判只在有过结局不明的更早尝试时这样判），
       其余 → 被围栏 / 失去；**RELEASE 下任何路径都不释放 E+1**（结局投递被拒时同样什么都不做）。两条腿之间别的设备登录会抢到 E+2，「后登录者赢」（与基线等待落点同义）。
  7. **运维夺权**（批次 7.2b，§4.5.1；`com.game.data.ops.fence.AdminOwnership`）：game-data 的回档作业以普通写者的身份走同一套协议，不另立栅栏。
     - **取得**：调同一个 `PlayerStore.claimOwnership`（将剩余维护预算交给 PlayerStore 自有事务，不套外层事务），条件仍是「已释放或租约过期」，所以在线的、交出在途的（E+1 被持有，第 6 步）都夺不到；
       与第 6 步的交出互斥：交出事务要求 E 持有、未释放、租约够长，运维夺到之后源节点迟到的交出被围栏拒绝。
     - **在线玩家**：缺省不动（结果 `player_online`）；运维显式要求时发与第 2 步相同的让出请求，持有者照顶号处理（写回、释放、23 {2017}）。
       game-data **不订阅**让出频道：运维持有期间玩家登录，login 发的让出请求没人处理，按第 2 步先受理、接着等：作业在 35 s 内释放就直接进场，否则推 23 {3023}——这是运维夺权唯一新增的客户端可见面。
     - **持有与写**：每 10 s 续约（同第 3 步）；写玩家数据的事务开头加锁读归属，确认仍是自己的 epoch 且未释放才写（`saveStateHeld`，带围栏）。续不上的玩家之后不再写。
       game-data 的 `PlayerStore` 用严格递增的毫秒时钟（`StrictClock`）：它的连接串带 `useAffectedRows=true`，同一毫秒内列值没变的写会数出 0 行、被误判为失去围栏。
     - **释放**：结果审计（RESULT）之后才释放；释放前先写位置墓碑（见下「玩家位置与短线重连」），再 `releaseOwnership`（带围栏）。释放失败等租约过期（≤ 30 s）。
       进程崩溃同样由租约兜底；每名玩家的写是单事务，不会半写。
- **写回失败**：scene 对可恢复的瞬时故障（取不到连接、连接断开、锁等待 / 查询超时）在 5s 预算内退避重试最多 3 次；
  最终失败、线程池拒绝、停服丢弃都记 ERROR（带 player_id / epoch / 场景 / 坐标，供人工修复）并计数。
  scene 的 JDBC URL 带 `connectTimeout=3000&socketTimeout=10000`（与 login 同口径），库卡死时存储线程不会被无限挂住。
  **在线周期存盘**（`game.scene.save-interval`，缺省 300s，同基线）：每秒一个槽，`player_id` 对周期取模等于槽号的玩家到期，
  与上次确认落库的快照相同就跳过，不同才写（带围栏、不释放；要求归属未释放，所以迟到的在线存盘盖不过最终写回）。
  进程被 kill 时丢的是最近一次在线存盘之后的增量。最终写回失败（重试用尽）时盘上至少是最近一次在线存盘的状态。

- **玩家位置与短线重连**（`PlayerLocationDirectory`，Redis `game:location:{player_id}`）：归属持有者是唯一写者（平时是持有归属的 scene；
  批次 7.2b 起运维夺权的 game-data 在释放前也写一次，见本段末），
  每次写带本次进场内单调递增的序号与完整的此刻状态，按 (epoch, 序号) 只收更新的写（Redisson 的命令会乱序）——进场 / 换场景写当前场景实例
  （TTL 60 s，在线与断线保留期间每 20 s 一槽续期）、断线保留到点写成 30 s 重连租约、LeaveGame 写成登出墓碑；被接管 / 失去归属 / 停服不动（新持有者覆盖或按 TTL 消失）。写都是异步的，不阻塞逻辑线程，
  写不上只退化成按首登落点。login 进游戏时读：有本 zone 的记录（在线顶号、断线保留期间与租约内重连）就请 scene-manager 送回原实例
  （还在就不看人数直接用，不在了按原地图），没有（首登、干净登出、租约过期）落默认主世界（World 表第一行）；记录在别的 zone、或是待落点时按 §8.2 的去向表（批次 5.4：GO-5 重定向 / 按待落点的地图 / 不牵引）；
  夺到归属后复查一次（LeaveGame 紧跟 EnterGame 时墓碑可能晚到）。gate 在 LeaveGame 在途 / 排队时断线也按主动离开通知 scene。
  基线在 zone 内只按 location 定 zone、落默认主世界，回原实例是 Java 的有意差异（PARITY「短线重连与落点」⑥）。
  重连不复用内存实例：旧实例最终写回并释放，新实例按新 epoch 从库重载（与基线「退出存盘在途时取消退出」不同，见 PARITY）；旁人看不出来（§7 第 2 步）。
  **跨节点换图期间**（§8.1，归属 gap）：交出提交后源节点移除实例时不写位置，记录仍是源节点的 `o`(E)，直到目标节点交出进场写入 `o`(E+1)
  （新实例的序号从 1 起，epoch 更高直接覆盖）。gap 内重连按它回源场景——库里的冻结快照就是源场景的地图与坐标，结果一致；
  资产通道定位到源节点得 NOT_HERE、调用方重投，目标节点写入后自愈（R-J3）。源节点只在两种情形以 (E, 序号 + 1) 补写一次：
  冻结中会话离开（按是否主动写登出墓碑或重连租约），以及 `PlayerTransfer` 确知没发出（重连租约）；与 `PlayerTransfer` 在链路上交叉到达的
  `PlayerLeave` 靠交出墓碑（`game.scene.transfer-tombstone-ttl`，缺省 30 s）同样补写一次。仍是「以自己写过的 epoch 写」，E+1 的写一定更新。
  不加「交出中」状态，也不写指向目标节点的提示（读者只有 login / 组队 / 资产通道三类，`o` / `l` / `x` 足够）。
  **跨 zone 传送期间**（批次 5.4，§8.2）：源节点交出并释放之后、发重定向帧之前写一条**待落点**——不是新状态，而是 `s = l` 加**节点号 0**：zone = 目标 zone、场景号 0、地图 = scene-manager 解析后的地图，
  用 (E, 序号 + 1) 写，TTL = 票据剩余（`token_deadline` 减本地墙钟，截到 [1 s, 300 s]，上限 `PlayerLocationDirectory.AWAIT_PLACEMENT_MAX_TTL`）；写完（或写失败）才发帧，第二条腿一定读得到目标地图。
  读者不改：login 按节点号 0 认出它（本 zone 的按记录的地图落、不带实例；别的 zone 的不牵引），资产通道与组队照旧读成重连租约（NOT_HERE 重投 / RECONNECT_LEASE）。
  之后源节点只在帧没写出、或与 `PlayerLeave` 交叉时再以 (E, 序号 + 2) 改回源场景的重连租约 / 墓碑——对上面「只补写一次」的扩展：至多两次、都用 E、序号来自同一个 `ScenePlayer.nextLocationSeq()`；
  目标 zone 进场以 E+2 写在线记录覆盖它们；旅途放弃、TTL 到期后记录消失，任意入口按首登。
  **运维夺权之后的墓碑**（批次 7.2b，§4.5.1）：被接管的 scene 不动位置记录，运维把在线玩家踢下线后会留下指向旧实例的 `o`(E)。game-data 在释放归属之前以自己的 epoch
  写一次登出墓碑 `removeAsync(player, E', 1)`（这个 epoch 只有它写位置记录，序号从 1 起）；E' 更大，按 (epoch, 序号) 一定盖过旧记录，之后旧实例迟到的写被忽略。
  墓碑是异步的：作业收尾时并发发出、一起等至多 2 s，失败只告警并计 `game_data_location_tombstones_total{result=error}`，由 TTL 60 s 兜底；续约已判失去的玩家不写墓碑。

## 8. 登录进场景调用链（首批竖切）

0. （可选，HTTP 登录路径）客户端 `POST /api/login` → `game-gateway` → Dubbo `AccountLoginService` → `game-login`：认证、取 / 建账号、
   签一对令牌、回角色列表（不绑会话、不查设备数）；令牌到期前 `POST /api/refresh-token` 轮换（不限流）。
1. 客户端 `POST /api/assign-gate` → `game-gateway`：区服准入（§7）→ 按 zone 取 gate 列表，按在线人数随机二选一（2026-10-18 起，此前选在线人数最少者；`GatePicker.pick`），签 `GateTokenPayload`（TTL 600s）。
   登录排队打开时（`game.gateway.queue.enabled`）：队列空且快速通道原子占位成功才直接签，否则回 100 + 排队令牌，客户端轮询
   `POST /api/queue-status` 直到 0（带 gate 令牌）；放行由拿到 Redis 选主锁的那个 gateway 每秒按「容量 − 在线 − 未过期占位」从队头放（移出队列与写放行槽同一段 Lua，按 50 个一段摊到各 gate；客户端取走放行槽后占位再留 15 s，等 gate 发布人数）。
   细则（2026-12-24）：① 轮询间隔按名次拉长（`Queueing.retryAfterMs`，前 2000 名按配置的 2 s，往后成正比，至多 30 s 且不超过放行有效期的一半）；
   ② 排队令牌有效 24 h，条目空闲多久算过期由 Redis 侧的 TTL 管（`entry-ttl`，轮询时续）；③ 取走放行槽后 15 s 内同一令牌再来还给同一个槽（应答丢了重试）；
   ④ 放行先判完、写好放行槽再移出队列，Redis 写满（noeviction）时条目原样留在队里；元数据已过期的死条目只清掉、不占空位；
   ⑤ 一个区的排队键共用 hash tag `{lq:<zone>}`（`<ns>:login-queue:{lq:<zone>}:waiting / admitted / admit:<id> / meta:<id>`），Cluster 下同槽。
   开服限流打开时（`game.gateway.rate-limit.enabled`，`/api/login` 与不带排队令牌的 assign-gate，在区服准入之后）：分波未开放 → 100；
   IP 令牌桶（IPv6 按 /64）空 → 429 `IP_RATE_LIMIT`；区令牌桶空 → 100（`queue_source="ratelimit"`、`retry_after_ms`，客户端过一会
   原样重发；IP 令牌退回，只留 `queue-retry-ip-cost-milli` 那一小份）；同一身份同一 IP 冷却中 → 429 `ACCOUNT_COOLDOWN`。
   一个桶一段 Lua（两个桶不同槽，Cluster 下不能同段判；先 IP 后区，区空再把 IP 令牌还回去），键在补满那一刻过期、时间取 Redis 的 TIME，
   冷却 `SET NX PX`（`game:rl:*`，全部 gateway 共享）；Redis 出错放行，之后 5 s 内不再碰 Redis。
2. 客户端 TCP 连 gate，首包 `ClientTokenVerifyRequest` → gate 本地验签（常数时间比较）。
3. `Login(48)` → gate → `game-login`：鉴权、账号锁、设备数上限（窗口内第 4 个连接 2024）、
   取 / 建账号、口令 / 三方登录签一对令牌（access token 登录不签），回角色列表；`ClientReply` 指示 gate 把账号绑到会话。
   鉴权按 `auth_type` 选（`LoginAuthenticator`，都在 login 工作线程上阻塞执行，任何失败回 2000）：
   - `""` / `password`：开发口令（`game.login.mode=dev`，共享密钥 + 账号前缀）与生产口令（`game.login.auth.password.enabled`，
     读 `account.password_hash` 的 Argon2id，KDF 并发槽限流、未知账号跑 dummy）二选一，同时打开拒绝启动，都没开 = 失败；
   - `access_token`：HTTP 登录或此前 TCP 登录签的 access token，账号取令牌里的；
   - `satoken` / `wechat` / `qq` / `netease`：`game.login.auth.*` 配了才注册，`auth_token` 换账号（Sa-Token 读它自己的 Redis；
     微信 / QQ 调开放平台，5 s 超时）。秘密只从环境变量读。口令账号由离线工具 `PasswordAdmin --create` 开通，已有账号由它补一次哈希，玩家不能自助注册。
   认证、签发、刷新及 HTTP 调 login 的失败日志只记录固定操作名和异常类型；不输出异常消息、异常链或调用参数。
   Redis 命令异常可能包含令牌键，Dubbo 失败文本也可能包含原请求；即使下层已有脱敏异常，接缝仍不能假定所有实现都已脱敏。
   设备数：同一账号「已绑定、没在游戏里」的连接至多 3 个（建角 / 进游戏前也续期，名单满回 2024），进场指令发出 / 会话结束时注销。
4. 角色为空时 `CreatePlayer(14)` → `game-login`：按配表生成名字与默认职业，写 `player` 表，回角色列表。
5. `EnterGame(26)` → `game-login`：（批次 5.4 起，排在 2018 之后的第一道）这条连接持的是重定向票据、持票者却不是请求的角色 → 2011；会话已绑定玩家（不论是不是同一角色）→ 2028（基线进游戏成功即删登录会话）；
   校验角色归属 → 读玩家位置记录（§7）→ 按去向表定去向（`EnterRoutes.resolveEnterRoute`，§8.2：本 zone 有记录回原实例、本 zone 的待落点按记录的地图、记录在别的 zone 的节点上且没被票据钉住时走登录期重定向 GO-5、其余落默认主世界）→
   落地路径（GO-5 不走这里，签票失败的回落走）`SceneDirectoryService` 选场景 → 夺取归属（§7：上一个写者没释放就请它让出并等待，等不到就先受理、由 gate 隔一会儿重发）→
   回 `EnterGameResponse`，并指示 gate「把会话绑定到该玩家并送进 (场景节点, 场景)」。整条链受 `game.login.enter-game-budget`（4 s）约束（§4.1）。
6. gate 通过节点链路发 `PlayerEnter` → scene 加载玩家（存储线程池）→ 逻辑线程建玩家、进场景 →
   下发 `NotifyEnterScene(79)` 等初始同步。**进场失败**（scene 回 3023、建链失败、链路层已关）：gate 推 23 {3023}，
   会话回到「已登录、未进游戏」（玩家与场景绑定都清掉），客户端可在同一连接上重试 EnterGame（任一角色）或回选角建角。
   （只对登录进场；跨节点换图的交出进场失败是推 23 后断开，见 §8.1。）
7. 进场后的客户端消息（如 `ListSkills(77)`）→ gate 按消息号路由到玩家所在 scene 节点 → scene 逻辑线程处理并回包。
8. 离开游戏：`LeaveGame(17)` → `game-login`：会话已绑定玩家时回会话指令 `UnbindPlayer`（不回包）→ gate 向玩家所在
   scene 发 `PlayerLeave{voluntary=true}`（scene 写回并释放归属、移除玩家），清掉会话上的玩家 / 场景绑定，**账号保留**，
   客户端可回选角再建角 / 进游戏。（与 mmorpg 的差异：mmorpg 的 LeaveGame 删除登录会话，之后 CreatePlayer / EnterGame
   回 2028 须重新 Login；robot 发完 LeaveGame 即断开，看不到这个差异。）紧接着的 EnterGame 若赶在离场写回落库之前，
   夺权会等它（§7 第 2 步），不会丢写回。
9. 断线：gate 通知 scene `PlayerLeave{voluntary=false}`（取进场时记下的玩家，不受关闭途中迟到的 UnbindPlayer 影响；
   scene 让他停下、立刻存一次盘，留在场景里 25 秒，月卡有效的转离线托管，到点再写回并释放、移除，规则见
   `docs/design/afk-follow-ws-and-clockcheck.md`）与 `game-login`（`sessionClosed`）。期间重连走第 10 步。
10. 顶号：同一角色从另一条连接 EnterGame → 夺权撞上仍被持有 → login 请持有者让出 → 旧实例写回释放、旧连接收到 23 {2017}
   后被关闭 → 新连接的夺权成功、正常进场。旁人看到的还是同一个人（§7 第 2 步）。
11. 跨节点换图：`EnterScene(63)` 指定的 scene_id 在别的 scene 节点上 → 源节点选目标、冻结、交出归属 → gate 改绑 → 目标节点交出进场，见 §8.1。
12. 跨 zone 传送与重定向（批次 5.4）：`TravelToZone(226)` → 源节点在队检查、选目标（scene-manager 选目标 zone 的 gate、签票）、冻结、交出并释放、写待落点 → gate 推 124、会话转 REDIRECTED →
    客户端连目标 gate 验票、在新连接上重跑 48 / 26（第二条腿：登录被票据钉在目标 zone，按待落点的地图落、夺权得 E+2）；登录期位置在别的 zone 时由 login 回 26 成功 + `RedirectToGate`（GO-5），见 §8.2。

### 8.1 跨节点换图与归属交接（批次 5.2）

mmorpg：scene 请 scene_manager `EnterScene` 两跳——第一跳回私有码 18（换手门）→ 源节点冻结、存盘、写 `player:{id}:handoff` 标记 → 第二跳 SM 在一段 Lua 里
复核标记、铸 epoch、写 location，再经 Kafka `RoutePlayerEvent` 让 gate 改绑；目标节点建实体前过 A2′，源节点取证裁决去留，冻结硬上限约 71 s。
Java 的归属与数据在同一行 MySQL 上，把「写回冻结快照」与「owner_epoch 加一」合成一笔事务（§7 第 6 步），scene-manager 只选目标、不进提交路径，
改绑经源节点的链路帧（§4.2）。规格与逐条出处见 `docs/porting/scene-handoff-spec.md`（有意差异 D1–D12 见 PARITY「跨节点换图与归属交接」行）。

```
client     gate G                       源 scene S                          scene-manager        MySQL                          目标 scene T
 63 ─────▶ 转发 ──ClientForward──────▶ 去向 Remote：回 {0}，进 RESOLVING
 ◀─63{0}──                              selectSwitchTarget ──Dubbo────────▶ 选 (T, t) + 软预占
                                        ◀──────────────────────────────────── {T, t}
                                        核对令牌 → 停下 → 冻结快照 → FREEZING
                                        HANDOFF ─────────────────────────────────────────────────▶ UPDATE … epoch = E+1, released = 0, lease = L_i
                                                                                                     WHERE epoch = E AND released = 0 AND lease ≥ now + M
                                        ◀─────────────────────────────────────────────────────── 已交出 (E+1)
                                        移除实例（S 旁人 51；不写回、不拍快照、不写位置）；留墓碑
           ◀── PlayerTransfer{E→E+1, T, t}（同一条链路，排在此前的下行之后）
 G：核对 (S, 代次, 玩家, E) → 改绑 (T, E+1)；不发 PlayerLeave、在线目录不撤
           ── PlayerEnter{t, E+1, transfer = true} ──────────────────────────────────────────────────────────────────────────────▶ 加载：库里 epoch == E+1 才进
 ◀──────── 79（scene_id = t）/ 21（新实体号）/ 47 ◀───────────────────────────────────────────────────────────────────────────── T 旁人 21；写位置 o(E+1)
           ◀── PlayerEnterResult{0, E+1} ──────────────────────────────────────────────────────────────────────────────────── 立即续约一次（renewSoon）
 G：在线目录按 E+1 重登
```

- **63 的去向**（`SceneWorld.resolveSwitchTarget` → `SwitchTarget{Local / Remote / Reject}`，Remote 不带节点号，节点由 scene-manager 定）：
  准入顺序同基线——在途换图（选目标中或冻结中，含建镜像取号中）3014 → 三个号全 0 3005 → 镜像分支（批次 5.3 起建镜像，§4.21）→ 就是当前场景 3008 → 去向。
  显式 scene_id 命中的可以是实例（镜像 / 副本）：本节点上的同步换（在回收宽限 / 排空中回 3023），别的节点上的照常走这里的交出；只带地图只认主世界频道（§4.19）。显式 scene_id 在本节点照旧同步换
  （§4.19，排空中 3023）；不在本节点 → Remote。只带地图时本节点有该图的 ACTIVE 频道就本地挑；没有而且是主世界地图才 Remote（per-node 覆盖下不会出现），
  不是主世界地图直接 3023。Remote 先回 `{0}`（「已受理」，与基线一致），玩家进 RESOLVING——**不冻结**，照常游玩，离场 / 断链 / 接管照现有逻辑处理。
- **选目标**（`SceneDirectoryService.selectSwitchTarget`，scene-manager `SwitchTargetSelector`）：显式 scene_id 在本 zone 的可用目录里找，找不到、
  在多个节点上重复、在排空都回 3000（`TIP_NO_SCENE`），指定的配置与该场景不符回 3005，**不回落**到按地图挑；只带地图时只认主世界地图，
  按「目录人数 + 软预占」挑、排除源场景。两种都写软预占（§4.19）；不铸 epoch、不写位置、不碰归属；目录 / 预占存储不可用时调用以异常完成。
  scene 侧 `SceneManagerSwitchTargets`：独立的 Dubbo 模块 + `ReferenceConfig`，直连 `game.scene.scene-manager-url`（缺省 `tri://127.0.0.1:20882`，
  本批不接 Nacos），`retries=0`、`check=false`、3 s 超时；建引用与调用都在它自己的守护线程上（逻辑线程不碰 Dubbo），结果投递回逻辑线程，
  本地兜底超时 `game.scene.switch-resolve-timeout`（缺省 4 s，须大于 3 s、不超过 30 s；也是 RESOLVING 的寿命，再加 1 s 兜底清槽）。
- **结果回到逻辑线程**先核对实例仍在、令牌仍是这一次（否则丢弃、计 `stale`）：调用失败 / 超时 / 应答残缺 → 23 {3028}；
  拒绝 → 玩家自己选线的三种原因原样给（线不可用 3029、满员 3006、冷却中 3030），其余 23 {3023}；
  落在本节点 → 本地换（就是当前场景什么都不发；本节点上却不在或在排空 → 23 {3023}，绝不交给自己）；别的节点 → **冻结**：
  停下（原本在动时旁人当场收到零速133，66照旧）→ `toSave()`拍冻结快照 → FREEZING → 存储线程池提交`HANDOFF`（§7第6步）。
- **冻结闸**（入口集中、缺省拒绝，只在 FREEZING 生效；批次 5.4 的跨 zone 传送冻结（`reason = TRAVEL`，§8.2）用同一套闸，`FreezeGateTest` 两种冻结各跑一遍）：
  - 客户端请求按注册时声明的 `FreezePolicy`（§4.4）：ALLOW = 63（自己回 3014）、226（批次 5.4，自己回 13000）、84（基线请求不拒、只在施法点 no-op；Java 施法运行态不持久化）；
    READ_ONLY = 43 / 77 / 54 / 167 / 191 / 193 / 190 / 181；GATED = 37 / 49 / 168 / 169 / 171 / 172 / 174 / 175 / 192 / 194 / 195 / 182 / 183 / 185–189，
    进处理器由服务闸回基线码（188 宝宝自动加点只算建议、不写，照常应答）；REJECT = 173 / 94 / 95 与以后没声明的方法，回应答内 1005；DROP = 134 / 132 / 131，静默丢。
  - 服务闸（纵深防御，按 `player.frozen()`）：`BagService` / `PetService` / `AttributeService` / `MissionService` 回 1005（任务事实丢弃），
    `CurrencyService` 加 / 扣 27003（参数校验之后、封禁检查之前，同基线顺序），GM 封禁 / 解封 1005。
  - 资产通道：未见的 seq 回 RETRY 27003、什么都不记（§4.12）；已见的照常只读答复，冻结中不补存。
  - 世界内部：在线周期存盘与 `requestSave` 按在途跳过；续约失去、在线存盘被围栏拒不踢人（§7 第 6 步）；组队跟随与排空改派跳过（`switching`）；
    冻结中的玩家不会被本地 `switchScene`（兜底记 ERROR）。
  - 事后检测：交出提交后比对 `toSave()` 与冻结快照，不同计 `game_scene_transfer_post_freeze_mutations_total`（应恒为 0，非 0 说明有入口漏了闸）。
- **与回合制战斗互斥**（批次 6.3，§4.23）：63 的准入先判战斗在途（3023）、再判换图在途（3014）；发起交出的入口拒绝在途玩家，选目标结果回来、进入冻结之前再复查一次；
  冻结期间到达的战斗确认只标锁、不挂战斗冻结，结算回 DEFERRED、零副作用，资产通道 27003 优先于 27002；交出没提交、原地解冻之后重跑一次完整的战斗进场恢复。
- **冻结中到达的事件**：`PlayerLeave`（断线 / LeaveGame）与所在链路断开只记下「离开」（先报主动离开、后报链路断开时保持主动），
  被请求让出 E 只记下「被顶号」，都不提交第二笔写；实例与旁人视野保持到结局回来。被请求让出 E+1 源节点不持有、忽略。
- **结局**（每次冻结恰好终结一次，计 `game_scene_transfers_total{result}`）：

| 结局 | 源节点 | 客户端 | `result` |
|---|---|---|---|
| 已交出，冻结中没有离开 / 顶号 | 移除实例（不写回、不拍快照）→ 留墓碑 → 发 `PlayerTransfer` | 旁人 51；本人 79 / 21 / 47 来自目标节点 | handed_off |
| 已交出，但链路已断 / 不可写（同步可知） | 释放 E+1、位置写重连租约（E, 序号 + 1） | 会话随链路断开关闭 | link_gone |
| 已交出，但 `PlayerTransfer` 交给链路后异步写失败 | 同上（`handed_off` 已计，改计 `game_scene_link_dropped_total{reason="write_failed"}`） | 同上 | handed_off |
| 已交出，但冻结中会话离开 | 释放 E+1；按是否主动写登出墓碑或重连租约（E, 序号 + 1） | — | left |
| 已交出，但冻结中被顶号 | 释放 E+1；踢旧会话 2017 | 旧连接 23 {2017} 后断开 | taken_over |
| 剩余租约不足（没提交） | 原地解冻；有离开 / 顶号时按现有流程写回并释放 | 23 {3023}，留在原地 | lease_too_short |
| 结局不明，探测确认没提交 | 同上 | 23 {3023}，留在原地 | aborted_in_place |
| 被围栏拒（归属已被夺） | 移除（不写回），同失去归属 | 23 {2017} 后断开 | fenced |
| 结局不明，探测判定不了 / 读到已失去 | 移除（不写回） | 23 {3023} 后断开（gate 记为 `kicked`） | lost_unknown |
| 停服 | 照常提交 `save(E)`：与交出谁先都安全（save 先 → 交出被围栏拒；交出先 → save 被拒、结局处理释放 E+1，停服等它处理完才关存储池） | 随停服断开 | 按实际结局（交出先提交 left；save 先 fenced） |

- **gate 改绑**（`ClientDispatcher`，会话 EventLoop 上；§4.2）：改绑后置 `transferEntering`。目标节点确认进场 → 显式按 E+1 重登在线目录
  （同一会话、epoch 更高者覆盖）；目标节点拒绝 → 推 23 {tip} 后断开；改绑后 `send` 返回 0 → `abandonEnter(E+1)`、推 23 {3023} 后断开；
  交出进场帧没能送到（建链失败 / 排队溢出）→ 一律 `abandonEnter`（会话已关闭 / 已释放也照样），会话仍在这次进场上时推 23 {3023} 后断开；
  改绑指令绑定对得上但内容非法（目标节点为 0、`to_epoch` 不大于 `from_epoch`）→ 推 23 {3023} 后断开、保留旧绑定让正常断线流程通知源节点
  （`to_epoch` 更大时同时放弃它）。这些断开计 `game_gate_disconnects_total{reason="transfer_failed"}`，不回大厅、不发 34；
  交出进场途中目标链路断开照现有逻辑关会话（`scene_link_down`，不推 tip）。改绑后的上行转发到目标节点，加载完成前目标节点按会话找不到玩家静默丢（带应答的请求收不到应答，与基线目标节点加载期同类）；
  断线 / LeaveGame 的 `PlayerLeave` 发往目标节点，加载中分支释放 E+1。
- **墓碑**（`TransferTombstone`，按会话记，`game.scene.transfer-tombstone-ttl` 缺省 30 s，每秒清过期、链路断开时丢弃）只服务「gate 在收到
  `PlayerTransfer` 之前已发出 `PlayerLeave`」：这条 leave 到源节点时实例已不在，查到墓碑就按是否主动以 (E, 序号 + 1) 补写一次位置；
  gate 随后把这次改绑当过期并 `abandonEnter(E+1)`。墓碑**绝不**用来释放 E+1（源节点不知道 gate 是否已改绑）。
- **目标节点**：沿用进场流程（库里 epoch 不是 E+1 就 3023）；`transfer = true` 时不拍 LOGIN 快照、计 `game_scene_transfer_enters_total`、
  进场后立即续约一次；落位用库里的配置号与坐标——同图保留坐标、换不同地图落出生点（与同节点换图、登录口径一致）；运行态（施法阶段、冷却、
  位移校验锚点、补存限频时刻、实体号）随新实例清空，同接管；照常写位置、触发组队跟随。
- **超时预算**：选目标 3 s（兜底 4 s）；交出写两次尝试之间 5 s 截止（至多 3 次）、单次事务 3 s 时限、提交受 socketTimeout 10 s；
  探测按「第一次尝试 + M − 2 s」截止（截止已过也至少读一次）；冻结总长正常情况下约一笔库事务（本机切片实测最长 243 ms），
  库故障时约 M（15 s）以内（取连接与提交不受事务时限约束，库网络分区时可更长，R-J2）；新 epoch 租约 30 s。从受理到出结论，除库网络分区外最坏约 37 s。
- **覆盖与测试**：per-node 覆盖保持缺省（§4.19），跨节点只由显式 scene_id 触发。本机切片 `GAME_SCENE_NODES=2 tools/local/start-slice.sh`
  起两个 scene（链路端口 21000 / 21001、资产端口 21100 / 21101、管理端口 18104 / 18114），robot `cross-node` 端到端（详见 PARITY）。
  movement / team 两个 robot 假定 A、B 在同一个场景实例，在双节点切片上会被登录分到不同节点，应在单节点切片上跑。

### 8.2 跨 zone 传送（226）与重定向（124）（批次 5.4）

> **状态**：代码已集成、全量单测通过；双 zone 本机切片、robot 端到端、真 Redis / MySQL 集成测试都还没有跑（PARITY「跨 zone 传送（226）与重定向（124）」行登记为「Java 进行中」）。

mmorpg：源 scene 冻结、存盘、写 handoff 标记后请 scene_manager `EnterScene{zone_id = 目标, gate_zone_id = 本 zone}`；SM 先判跨区、预检地图、查归属与合服、过换手门，挑目标 zone 的 gate 签 300 s 票据，
在一段 Lua 里把 epoch 推到 E+1、location 写成「等待落点」，经 Kafka gate-cmd 推 `RedirectToGateEvent`，gate 原样包成 124；客户端换连接、在新连接上完整重跑 48 / 26，第二条腿铸 E+2。
Java 在 §8.1 的交出事务上加一个 `RELEASE` 模式（§7 第 6 步「交出并释放」）：两条腿之间无人持有，第二条腿就是目标 zone 的一次普通 EnterGame；scene-manager 只做地图预检、选 gate、签票，不铸 epoch、不写位置；
124 经源节点的同一条链路帧（§4.2）或 login 的会话指令（§4.1）交给 gate，不经 Kafka。规格与逐条出处见 `docs/porting/zone-travel-spec.md`（有意差异 X1–X22 见 PARITY 那一行）。

```
client     gate G1(z1)                  源 scene S(z1)                      scene-manager           MySQL                       Redis
 226{2,c} ▶ 转发 ──ClientForward──────▶ 3024 / 3007 / 3025 / 在途 → PRECHECK，defer
                                        在队检查 ──────────────────────────────────────────────────▶ 组队表快照
                                        ◀── 不在队 → 回 {0}，RESOLVING
 ◀─226{0}──
                                        selectTravelTarget ──Dubbo──────────▶ 计划里有 (z2, c)？选 z2 的 gate（去重 / 剔排空）；签票
                                        ◀──────────────────────────────────── {conf = c, ZoneRedirect}
                                        停下 → 快照 → FREEZING → HANDOFF(RELEASE) ─────────────────────▶ epoch E→E+1，released = 1
                                        ◀──────────────────────────────────────────────────────────────── 已交出 (E+1)
                                        移除实例（旁人 51；不写回、不拍 LOGOUT）；墓碑；待落点 (E, q+1) ─────────────────────────────▶ l{z2, 节点 0, c}，TTL ≈ 300 s
                                        ◀── 写完
           ◀── PlayerTransfer{E→E+1, redirect}（同一条链路，排在 226 应答之后）
 G1：核对 (S, 代次, 玩家, E) → 解绑（不发 PlayerLeave、撤在线目录）→ REDIRECTED → 124 → 挂 60 s 收口
 ◀─124─────
 新连接 → gate G2(z2)：验票（gate 号、target_zone = z2、未过期；存持票者与目标 zone）→ 48 → 26
           login：持票者 = 请求的角色？钉在 z2；位置 = z2 的待落点 → assign(z2, preferred_conf = c) → 夺权（released = 1，一次拿到 E+2）→ 进场 79 / 21 / 47
```

- **226 的同步段与延迟应答**（`SceneWorld.requestTravel`，`ClientRequestHandler` 注册为 `FreezePolicy.ALLOW`、`BattlePolicy.GATED`）：3024（目标 zone 为 0 或本 zone）→ 3007（地图不在 World 表，表空不拦）→ 3025（战斗在途）→
  13000（TRAVEL 任一阶段或任何冻结在途）/ 3014（63 / 镜像取号在途）→ 没装配跨 zone 传送时同步 3027。之后应答转成延迟应答（`PlayerCall.defer()` → `DeferredReply`，至多回一次），占 `PlayerSwitch{reason = TRAVEL, phase = PRECHECK}` 槽，
  读成员关系（`TravelTeamChecks`，`orTimeout(game.scene.travel.team-check-timeout)`，缺省 2 s，启动校验 > 0 且 ≤ 5 s）：在队 3026、读失败 / 超时 3027、复查到战斗 3025，不在队回 `{0}`（受理）后进 RESOLVING。
  延迟应答因此正常晚约 2 s（回调丢失时最坏约 4 s，见本节「超时预算」），连发两条 226 时第二条的 13000 可能先于第一条的 `{0}`（客户端按信封 `id` 配对）。另一条启动校验：`team-check-timeout + switch-resolve-timeout + transfer-lease-margin + 5 s < 60 s`。
- **选目标**（`SceneDirectoryService.selectTravelTarget`，scene-manager `travel.TravelRouter`）：参数（3005）→ 地图预检（读目标 zone 的频道计划快照，有这张图的主世界频道 ACTIVE / DRAINING 就放行，否则 3000；读失败调用失败）→
  选 gate（`GatePicker`：剔除连不上的、同地址只留最新、剔排空但全部排空时忽略、按人数随机二选一（2026-10-18 起，此前按 (人数, 节点号) 取最小）；没有回内部码 3003）→ `GateTokenIssuer.issueRedirect`
  （`gate_node_id`、`zone_id` = gate 的 zone、300 s、持票者、`target_zone_id` = 目标，不带会话密钥）→ `{conf, ZoneRedirect}`，地址取 gate 的客户端通告地址、票据原字节。scene 侧 `SceneManagerSwitchTargets.selectTravel`
  与 63 共用引用与连接线程（3 s、retries 0、本地兜底 `game.scene.switch-resolve-timeout` 4 s），应答残缺（含 `target_zone_id` 对不上）按失败。失败 / 拒绝 / 残缺 → 23 {3027}、留原地；选中时在战斗 → 23 {3025}。
  RESOLVING 槽过期（结果回调丢了或迟到）由作废方推 23 {3027}，每秒维护也会作废它，受理之后一定有 124 或失败 tip。
- **交出与发帧**：选中复用 §8.1 的冻结（停下、拍快照、冻结闸），`repository.handOff(snapshot, RELEASE, …)`。结局：已交出 → 移除实例、留墓碑（`TransferTombstone.forRedirect`）、`travelFramesPending++`、写待落点（§7「玩家位置」）
  → 写完（或写失败，计 `travel.placements{failed}`、照发帧）回到逻辑线程后墓碑仍在才发重定向帧；墓碑已被交叉的 `PlayerLeave` 消费 → 不发帧、计 `travel.frames.withheld`；帧写不出 / 异步写失败 → (E, 序号 + 2) 写源场景重连租约、计 `link_gone`；
  没提交（租约不足 / 探测确认没提交）→ 原地解冻、23 {3027}；被围栏或 `Superseded` → 23 {2017} 后断开；探测判失去 → 23 {3027} 后断开（不发 34）；冻结中会话离开 / 被顶号按 §8.1 处理，但**不释放 E+1**。
  `SceneWorld.travelFramesPending()` 是给 5.5 停服 / 冲突疏散的收敛谓词用的读口。
- **gate**（§4.2 的重定向帧，§4.1 的 `RedirectToGate` 指令）：两条入口共用「内容校验 → 解绑 → REDIRECTED → 124 → 收口定时器」；绑定核对（节点、链路代次、玩家、from_epoch，对不上只计 `redirects{travel, stale}`、
  不 `abandonEnter`）只在 226 的重定向帧（`onTravelRedirect`）上做，login 的指令（`redirectByLogin`）没有场景绑定可核对，迟到 / 重复的由应答处理按会话已断、正在断或已 REDIRECTED 计 `redirects{login, stale}`；
  推 124 时还在排队的请求（login / scene 队列与后端 lane）逐条回带请求 id 的信封 1003（写在 124 之前），REDIRECTED 之后到达的请求同样回带 id 的 1003、不转发（未知消息号不回包），
  都计 `client_requests{redirected}`（2026-11-11 起，原为静默丢弃；mmorpg client-request-ordering.md O4 / O6 / O9，与 C++ 版 gate 路由 lane 同形）；再次握手静默丢弃、不计数，
  之前转出、之后回来的应答照常下发而其中的会话指令一律忽略；断线照常通知 login、不发 `PlayerLeave`；`game.gate.redirect-linger`（缺省 60 s，≥ 15 s）到点会话还在就关（原因 `redirect_linger`，不推 tip）。
  握手时把票据的持票者与目标 zone 存进会话，经 `SessionContext` 8 / 9 号字段交给 login；他区同号 gate 的票据按 `GateTokens.verify` 的验票顺序回 `token not for this zone`。
- **login 的去向**（`EnterRoutes.resolveEnterRoute(G, TP, TZ, L)`，纯函数；G = 入口 zone，TP / TZ = 票据的持票者与目标 zone，L = 位置记录；钉住 = `TP ≠ 0 ∧ TZ == G`，Java 普通令牌的 TP 恒为 0）：

| 位置记录 L | 钉住 | 未钉 | `enter_routes{route}` |
|---|---|---|---|
| 没有 / 登出墓碑 | 本 zone 首登（默认主世界） | 同左 | first |
| 本 zone、节点号 ≠ 0（在线 / 断线租约） | 回原实例 | 同左 | resume |
| 本 zone、节点号 = 0（待落点） | 按记录的地图落，不带实例 | 同左 | awaiting |
| 别的 zone、节点号 ≠ 0 | 本 zone 首登（票据优先，不再弹走） | **GO-5**：`redirectToZone` 在那个 zone 选 gate、签票 → 26 成功 + `RedirectToGate`，不夺权、不分配；签票失败退化为本 zone 首登 | pinned / redirect、redirect_fallback |
| 别的 zone、节点号 = 0（别处的待落点） | 本 zone 首登（不牵引） | 同左 | first |
| 读失败 | 按存档里的地图 | 同左 | location_error |

  `redirectToZone` 不查地图、不查围栏，目标 zone 没有可用 scene 节点回 3000（login 回落）。一次动作至多一跳：传送与 GO-5 的票据都钉了目标 zone，到达后必然命中「钉住」列。
  落地路径之后照 §8 第 5 步（F2 → 分配 → 夺权 → 复查位置）；复查只认本 zone 的记录，夺权后读到别 zone 的记录按首登在本 zone 重新分配一次，不再重定向。
- **超时预算**：226 应答最坏约 4 s（在队检查 2 s + 槽宽限 1 s + 每秒维护至多 1 s）；受理到 124 或失败 tip 约 25 s（选目标 4 s + 交出与探测 ≤ M 15 s + 写待落点约 4.2 s + 槽宽限），远小于客户端「已受理交接」的 75 s；
  login 一次 EnterGame 4 s（`enter-game-budget`）< gate 调 login 5 s（归属还被持有时由 gate 重发，合计至多 35 s，§4.1）；票据与待落点 300 s；REDIRECTED 收口 60 s。

## 9. ID

- **永久号一律「雪花原值 → 打散」**（2026-12-24）：原值 41 位毫秒 / 10 位 worker / 12 位序号决定唯一性，发出去之前再过一次 `Snowflake.mix`
  （与 C++ / Go 的 `MixID` 同一个 63 位一一对应函数，固定样例相同）。原因有两个：原值按时间递增，当聚簇主键时全服的新行都写在最后一个 Region；
  平时一毫秒发不到一个号，序号恒为 0，`id % 64` 全是 0，64 个后台分工片与 64 个哈希分区都只用到第 0 个。
  **由此号的大小不代表先后**：要按先后处理或展示的一律用时间列，号只用来在同一时刻内定次序。排查时用 `Snowflake.workerOf` 还原 worker。
  这个函数发出第一个正式号以后不能再改（`docs/design/launch-irreversible-parameters.md`）。
- `player_id`：雪花，worker 为 `game-login` 的节点号；只由 `game-login` 产生。
- `session_id`（uint32，仅服务端内部）：`[gate 节点号 15 位][序号 17 位]`，跳过 0 与在用号。
- 物品 uuid、资产流水号 `tx_id`、玩家快照号 `snapshot_id`、场景寄出的邮件请求号：雪花，共用一个租约门控的雪花（game-common `LeaseGatedSnowflake`），worker 取自场景节点占的**全服**号段租约（`NodeTypes.SCENE_GUID`，作用域 0；不论审计开不开都占）——
  场景节点自己的租约按 zone 分，两个 zone 的第一台 scene 会拿到同一个 worker、发出相同的号，落库按主键去重就会静默吞掉一条。
  停服时先发完审计队列再交还这个租约（反过来别的实例可能拿到同一个 worker 发重号）。
  game-data 运维面直写的快照号、作业号（`OpsIds`），以及兜底日志回灌工具新发的流水号，也从同一个池占 worker（批次 7.2a，§4.5）；
  批次 7.2b 起回档的 PRE_ROLLBACK 安全快照号、TX_ROLLBACK_RESTORE 流水号与整区维护前快照号同样取自它（§4.5.1；号源无效时这一笔不写，`id_unavailable`）。
  雪花号不含节点类型位，另开租约类型会与 scene 的 worker 重叠，撞号的行被主键 ODKU 静默吞掉。`SCENE_GUID` 这个名字不改：改名等于换键空间，只能停服切换。
- `team_id`、`guild_id`：雪花，worker 取各自服务的全服租约（`NodeTypes.TEAM` / `NodeTypes.GUILD`，作用域 0）。
- **不移植号段服务**（基线 data_service `AllocateIdSegment` + 各节点的号段客户端，盘点 id-segment-allocator / guid-segment-alloc）：
  Java 的永久号一律「雪花 + 节点号租约」——发号前检查租约仍有效、时钟回拨拒发，worker 不重叠由租约保证；
  客户端只要求这些号非 0、唯一（uint64），不依赖号段的值域（基线号段值域 < 2^55，与存量雪花号不相交——Java 没有存量号段号，无此约束）。
  场景内的临时 id（实体）用场景节点自己的雪花（`SceneWorld.nextId`）。
- `scene_id`（主世界频道的身份，批次 5.1 起）：由 scene-manager 的 zone 领导者从全服租约（`NodeTypes.SCENE_MANAGER`，作用域 0）上的雪花发，
  写进频道计划；频道终生绑定一个 (zone, 节点号)，换节点 = 新号。节点用同一个节点号重启会按计划把同号频道重新建出来，玩家位置里记的 scene_id
  因此跨节点重启仍然有效。镜像 / 副本的实例号（批次 5.3）同样从这个全服租约发（`createInstance`，§4.21），发号租约是独立 bean `SceneIdAllocator`、
  每个 scene-manager 副本都申领（worker 号段 1..1023 全服共享）；实例不进计划，节点重启后不重建，位置里记的实例号找不到就按原地图落点。
  scene 节点不自己给实例发号（`SCENE_GUID` 与 `SCENE_MANAGER` 的 worker 号段各自申领，同毫秒同 worker 会撞号）。
- battle 节点的实例 id 是每次进程启动生成的 UUID（进票据与目录，同号的新进程不接受旧票）；battle_id 由 game-match 发（批次 6.4），dev 管理口由调用方给。
  scene 进场恢复按**结束时刻**（`BattleSettlementData.finished_at_ms`，battle 冻结终局时盖）升序应用同一玩家的多条待结算记录，气血是终值，顺序就是语义（§4.23）；
  battle_id 是打散过的号，不能当局序。robot 用 dev 管理口时按「毫秒时间戳 × 1000 + 序号」取号。
- `battle_id`、`challenge_id`（批次 6.4，§4.24）：雪花，共用 game-match 的 `MatchIds`，worker 取全服租约 `NodeTypes.MATCH`（作用域 0，worker [0, 1023]，租约 TTL 15 s，不发布目录）。
  发号前检查租约：续期滞后或已丢失时不发号（开局、切磋发起、活动开战按内部错误回，凑单暂停）。帮会活动开战的 battle_id 在开局之前预先发号、同步回给调用方。
  基线这三个号（含 team_id）是 match 进程的同一个发号器；Java 的 team_id 归 game-team 的 `NodeTypes.TEAM`。
- 排队票号 `queue_ticket`：`UUID.randomUUID()` 的小写带连字符形式（同基线），客户端可见；整队开战的票号由 game-team 每人生成一个，活动开战由 game-match 生成。
  弹组 / 回队首的重放 token 与切磋应答的 nonce 也是随机 UUID，只在服务端内部用。

## 10. 首批不做（后续批次）

战斗的匹配（battle 节点已于 2026-10-05 补上，见 §4.22；scene 侧冻结 / 结算与结算发件箱已于 2026-10-06 补上，见 §4.23；匹配——排队、凑单、开局、补签、评分、切磋、整队开战与活动开战的 match 侧——已于 2026-10-08 补上，见 §4.24；观战的 match 侧与跨区 1V1 已于 2026-10-08 随批次 6.5 补上，见 §4.24.1）、Kafka 事件、GM 管理接口（远程停机与 game-data 运维面除外；GM 快照 / 差异 / 物品追溯 / 回收 dry-run 已于 2026-10-05 补上，见 §4.5；运维作业框架、回档与整区维护前快照已于 2026-10-05 补上，见 §4.5.1；回收执行、欠款、精确回收随 7.2c），
服务级限流 / 熔断（Sentinel）、TiDB 数据层。（周期存盘已于 2026-10-02 补上，短线重连已于 2026-10-04 补上，见 §7；货币与 GM 客户端指令闸见 §4.4；登录排队与开服限流见 §8；
  gate 排空与 GM 签名停机见 §6；同 zone 跨节点换图与归属交接已于 2026-10-05 补上，见 §7 第 6 步与 §8.1；跨 zone 传送 226 / 重定向 124 / 归属区路由的代码已于 2026-10-11 随批次 5.4 集成，见 §8.2（双 zone 切片验证待做）；不停服合服的读侧见 §7；
  镜像 / 副本实例与空闲回收已于 2026-10-05 补上，见 §4.21。）
（低基数运行指标全部进程都已接入，见 §11。）
顶号已按 §7 第 2 步实现（旧连接收 23 {2017} 后断开，不发 34）。进度逐项登记在 `PARITY.md`。

## 11. 可观测性（指标）

每个进程用 **Micrometer** 记指标，经 **Spring Boot Actuator** 以 Prometheus 文本格式导出（选型见 tech-stack.md）。
指标名与标签只在每个进程的一个类里定义，业务代码只调语义方法：gate `GateMetrics`、login `LoginMetrics`、
scene-manager `SceneDirectoryProvider`（跨 zone 选路的两个计时器在 `travel.TravelRouter`）、gateway `AssignGateMetrics`、scene `SceneMetrics`（回合制战斗的计数单列在 `SceneBattleMetrics`）、friend `FriendMetrics`、chat `ChatMetrics`、team `TeamMetrics`、guild `GuildMetrics`、trade `TradeMetrics`、data `DataMetrics`、battle `BattleMetrics`（两个发件箱在 `OutboxMetrics`）、match `MatchMetrics`（标签净化在 `MetricLabels`）。

| 进程 | 抓取地址（默认） | 说明 |
|---|---|---|
| game-gateway | `http://127.0.0.1:18105/actuator/prometheus` | 管理专用端口，默认只绑本机（`GAME_MANAGEMENT_ADDRESS`）；对外的 18081 只有 `/api` |
| game-login | `http://127.0.0.1:18101/actuator/prometheus` | 管理专用端口 |
| game-friend | `http://127.0.0.1:18107/actuator/prometheus` | 管理专用端口 |
| game-chat | `http://127.0.0.1:18108/actuator/prometheus` | 管理专用端口 |
| game-team | `http://127.0.0.1:18109/actuator/prometheus` | 管理专用端口 |
| game-guild | `http://127.0.0.1:18110/actuator/prometheus` | 管理专用端口 |
| game-trade | `http://127.0.0.1:18111/actuator/prometheus` | 管理专用端口；同一端口上还有 dev / test 专用的播种接口 `POST /admin/trade/seed-listing`（运维令牌，其他运行模式 403），以及转人工合同的处置接口 `POST /admin/trade/manual/list`、`/resolve`（缺省关；只收运营后台的签名，人从 game-gm-admin 进） |
| game-gm-admin | `http://127.0.0.1:18129/actuator/prometheus` | 管理专用端口；没有自己的业务指标，只有进程、连接池与 HTTP 请求的通用指标 |
| game-inbox | `http://127.0.0.1:18118/actuator/prometheus` | 管理专用端口；同一端口上还有收件箱运维接口 `/admin/inbox/**`（`GAME_INBOX_ADMIN_TOKEN`，三种写都要双人复核批准记录） |
| game-scene-manager | `http://127.0.0.1:18102/actuator/prometheus` | 管理专用端口 |
| game-gate | `http://127.0.0.1:18103/actuator/prometheus` | 管理专用端口 |
| game-scene | `http://127.0.0.1:18104/actuator/prometheus` | 管理专用端口；同机多个scene实例用SERVER_PORT错开；另有dev/test建毁副本`POST /admin/scene/instance/{create,destroy}`与同场景瞬移`POST /admin/scene/player/teleport`（运维令牌，其他模式403，§4.21） |
| game-data | `http://127.0.0.1:18106/actuator/prometheus` | Web 进程：同一端口上还有带令牌的运维接口 `/admin/**`（§4.5），默认只绑本机 |
| game-battle | `http://127.0.0.1:18112/actuator/prometheus` | 管理专用端口；同一端口上还有 dev / test 专用的建房接口 `POST /admin/battle/dev/*`（运维令牌，其他运行模式 403，§4.22）。业务端口：客户端直连 12000（对客户端开放）、控制面 Dubbo 21200 |
| game-match | `http://127.0.0.1:18113/actuator/prometheus` | 管理专用端口；同一端口上还有 dev / test 专用的 `GET /admin/match/dev/rating/{pid}` 与 `POST /admin/match/dev/activity-battle`（运维令牌 + 操作人，其他运行模式 403，§4.24）。业务端口：Dubbo 20888。`/actuator/health` 含组件 `matchLease`：发号租约真正丢失时报 DOWN（503），要重启进程 |

- **非 Web 进程的管理端口**：gate / login / friend / chat / team / guild / trade / match / scene-manager / scene / battle 的业务端口是 Netty / Dubbo，为管理端点另起一个只挂 actuator 的
  Tomcat（`web-application-type: servlet`，4 个线程，`shutdown: immediate`），这个端口上没有业务接口（trade / scene / battle / match 另有 dev / test 专用的管理接口，见上表）。
  scene 的建副本接口每次最多占一个 Tomcat 线程约 6 s（`switch-resolve-timeout` + 2 s），并发建副本可能暂时占满这 4 个线程（只在 dev / test；prod 在阻塞之前就回 403 / 503）。
  默认只绑 `127.0.0.1`（与 mmorpg 开发环境的 Prometheus 端口同口径），跨机抓取用 `GAME_MANAGEMENT_ADDRESS` 指定内网地址；
  端口用 `SERVER_PORT` 覆盖，Windows 上避开保留端口段 50060–50159。actuator 只暴露 `health` 与 `prometheus` 两个端点。
  构建信息从批次 7.1a 起已经写进各进程 jar 的 `META-INF/build-info.properties`（§6.1）；`info` 端点与 readiness / liveness 探针在 compose 整栈与 K8s 上打开，本机切片不开 `info`。
  gate / scene 的这个端口上另有 GM 签名停机的 `GET /gm/identity` 与 `POST /gm/graceful-shutdown`（§6）：它们只收本机来的请求，
  为跨机抓取放宽 `GAME_MANAGEMENT_ADDRESS` 不会把它们一起暴露（确需远程调用时另设 `GAME_GM_ALLOW_REMOTE=true`）。
- **公共标签**：`application=<进程名>`，gate 与 scene 另有 `release_track=stable|canary`（`MMORPG_RELEASE_TRACK`）。实例由 Prometheus 的抓取目标区分，不在进程里加实例标签；部署（部署命名空间）同样由抓取目标的 `namespace` 标签区分（§6.2「可观测性与 ID」）。
- **基数约束**（AGENTS.md §5）：不以 player_id / session_id / 账号 / IP / zone_id 作标签。消息维度只用 `服务.方法`
  （`MessageIdRegistry` 的客户端白名单，有界），不认识的消息号一律归 `unknown`——公网流量造不出新的时间序列；
  scene 的场景维度只用场景配置号 `scene_config`（频道按计划、镜像 / 副本按需建出，但取值仍受 BaseScene 表约束、有界；镜像居民计入源地图），
  不用场景实例号 / 实体号 / gate 节点号 / 链路号；battle 不用 battle_id / 会话 / IP / 节点号，消息维度只用 10 个下行与 7 个上行的方法名（白名单外的上行归 `other`）；
  match 不用玩家 / 战斗 / 切磋 / 队伍的号与 zone，并对客户端能控制的两个值做净化（`MetricLabels`）：`mode` 只取契约里已知的 `MatchMode` 枚举名（如 `MATCH_MODE_1V1`），其余记 `unknown`；
  `config` 只取 0 或 Dungeon 表里存在的副本号，其余记 `other`——`battle_config_id` 不校验（照搬基线，任何值都能开一条队列），但不能让它造出新的时间序列（基线这两个标签由客户端控制）；
  其余标签都是代码里的枚举（scene 管理口的 `status` 是 HTTP 状态码）。
- **延迟**：Timer 用固定的 SLO 桶（gate / login 5ms～10s 共 11 个，scene-manager 1ms～1s 共 8 个，scene 逻辑线程内
  0.1ms～1s 共 12 个、含一帧预算 50ms，scene 存储写 5ms～10s 共 11 个，scene 跨节点换图冻结时长 5ms～20s 共 13 个，battle 逻辑线程上的回合结算 0.1ms～1s 共 12 个、
  battle 控制面 1ms～1s 共 10 个，match 的客户端请求 5ms～10s 共 11 个、开局管线 10ms～120s 共 13 个——开局的耗时含失败后的补偿，可以到 90 s），不开百分位直方图。
- **scene 的线程所有权**（§5）：抓取线程不读场景状态。在线人数由逻辑线程在人数变化后推送绝对值；逻辑线程队列长度、
  gate 链路连接数、存储线程池状态由线程安全的计数（Netty 任务队列、`ChannelGroup`、`ThreadPoolExecutor`）直接读。
- **JVM / 进程 / Tomcat / HTTP 请求**等通用指标由 Actuator 自带（`jvm_*`、`process_*`、`http_server_requests_*` ……）。
- **告警读的数停更了**（同主仓 `docs/design/alert-reading-freshness.md`）：有些读数由后台循环隔一阵查一次库算出来，循环停了、没有副本当选或查库一直失败时，
  它停在旧值或 0 上，直接读它的告警从此不响。所以新加「告警直接拿值来比」的读数时先看它怎么来：
  - 能报时刻就报时刻，规则写 `time() - x`，停更之后自己会变老，别的什么都不用做；
  - 抓取时现算、状态一变就写的不会停更；
  - 后台隔一阵算一次的，用 `game-discovery` 的 `GaugeFreshness.expect(…)` 登记期限（算的间隔放宽几倍，不超过 10 分钟），算成功之后调 `refreshed()`；查库失败的那一轮不调。
    功能关着、不打算算时不要登记。各副本取最大值，没当选的副本一直报 0 不影响。
  - `game-robot` 的 `AlertReadingFreshnessTest` 逐条核告警直接读的读数归在哪一类，没归类就红。

业务指标（Prometheus 名；计数器带 `_total`，Timer 导出 `_seconds_count` / `_sum` / `_max` / `_bucket`）：

| 进程 | 指标 | 类型 | 标签 | 含义 |
|---|---|---|---|---|
| gate | `game_gate_sessions_active` | Gauge | — | 当前会话数（含未握手、正在收尾的） |
| gate | `game_gate_scene_links` | Gauge | — | 到各 scene 节点的链路数（建链中 + 就绪） |
| gate | `game_gate_handshakes_total` | Counter | `result`=ok / bad_signature / bad_payload / wrong_gate / wrong_zone / expired / timeout / missing | 令牌握手结果（missing = 没握手就发业务包） |
| gate | `game_gate_client_requests_total` | Counter | `route`=login / scene / 其余后端域（friend / chat / team / guild / trade / match）/ unsupported / unknown，`method`=服务.方法 / unknown，`result`=forwarded / not_in_scene / link_unavailable / unsupported / unknown_message / oversized / rate_limited / gm_rejected / battle_rejected / killed / overflow / lane_full / queue_expired / circuit_open / local / dropped / redirected | 已握手会话上每个请求在 gate 的最终去向，恰好计一次。lane_full / queue_expired = 会话的后端队列或场景请求车道（§4.4）排满（回 1008）/ 排队等满（回 1003），确定没有执行；circuit_open = 目标后端熔断中，回 1003；local = gate 自己处理（观战订阅）。redirected（批次 5.4）= 会话已推过 124（REDIRECTED）：转入时还在排队的请求逐条回带请求 id 的信封 1003（写在 124 之前），之后到达的请求同样回带 id 的 1003（未知消息号不回包），都不转发、不计非法包（2026-11-11 起，原为一律静默丢弃）。C++ 的「非法包」= unknown_message + oversized + rate_limited + gm_rejected；限频拒绝 = rate_limited。battle_rejected（批次 6.3）= 战斗服务 `BattleClientPlayer` 的 12 个号发到了大厅连接上，GM 闸之后当场回带请求 id 的信封 1003（2026-10-15 起，原为推 23 {1003}；`route`=unsupported、`method`=BattleClientPlayer.<方法名>；不计非法包、不断连，战斗上行不再计 unsupported）。这 12 条序列在装配时预建为 0，是请求计数器里唯一预建的一组；持续增长说明有旧客户端或误走大厅的战斗上行，要告警 |
| gate | `game_gate_client_invalid_frames_total` | Counter | `reason`=invalid_length / checksum / invalid_name_len / unknown_type / parse | 解码层非法帧（随即断开） |
| gate | `game_gate_disconnects_total` | Counter | `reason`=handshake_timeout / handshake_rejected / no_handshake / illegal_packets / pending_overflow / write_buffer_full / invalid_frame / session_id_exhausted / server_directive / kicked / scene_link_down / server_kick / transfer_failed / redirect_linger | gate 主动断开的连接（客户端自己断开、停服 / 丢租约的批量关闭不计）；transfer_failed = 跨节点换图改绑之后没能落到目标节点，或改绑指令内容非法（§8.1；源节点探测判失去时经 `PlayerKicked` 断开，计 kicked），批次 5.4 起也含重定向帧 / 重定向指令内容非法（推 23 {3027} 后断开）；redirect_linger（批次 5.4）= 已重定向的会话在 `game.gate.redirect-linger` 内没有自己断开、到点被关（不推 tip） |
| gate | `game_gate_redirects_total` | Counter | `source`=travel / login / drain，`result`=sent / invalid / stale / orphan | 重定向（推 124，批次 5.4，§8.2；drain = 本 gate 排空、迁往同区别的 gate，§6）的结局，3 × 4 全量预建，每条重定向帧 / 指令恰好计一次：sent（已推 124、会话转 REDIRECTED）/ invalid（内容非法，推 23 {3027} 后断开）/ stale（会话已关 / 正在关或绑定对不上；login 来源是迟到的应答或已重定向会话上又来的指令）/ orphan（路由层找不到会话，只出现在 travel）。不计进 `scene_transfers`。勾稽（zone-travel-spec §7.3）：scene `transfers{travel, handed_off}` ≈ travel 的四项之和 + `transfers{travel, link_gone}` + `travel_frames_withheld` + `travel_frames_pending`；login `enter_routes{redirect}` ≈ `{login, *}`（迟到应答除外） |
| gate | `game_gate_pushes_total` | Counter | `kind`=message / kick，`result`=delivered / no_session / not_bound / stale_instance / invalid | 服务端推送（§4.3）对每个目标会话的结局：已下发 / 会话号已不存在 / 会话不在游戏里或玩家对不上（栅栏）/ 指向别的 gate 实例 / 格式不对。按序批量推送（`MessageBatch`，批次 6.2）计 kind=message、每个目标只计一次：全部送出才算 delivered，空批或任一条损坏算 invalid |
| gate | `game_gate_backend_calls_seconds` | Timer | `backend`=login / friend / chat / team / guild / trade / match（`MessageRoutes.SERVICE_BACKENDS` 的后端域），`method`=handle / sessionClosed / abandonEnter（login 以外的后端只有 handle），`result`=ok / error | 对后端的 Dubbo 调用耗时（带 tip 的应答算 ok；超时 / 不可用算 error）。后端重启后约 5 s 的重连窗口里（§6）对应 `backend` 的 error 会持续增长 |
| gate | `game_gate_drain_migrations_total` | Counter | `result`=requested / offered / not_draining / disabled / no_target / failed / stale_reply | 排空迁移的要票：每次要票计 requested，应答回来再计其余之一。offered = 已推 124；not_draining / disabled = login 让本轮停；no_target = 同区没有合格的 gate；failed = 调用失败或签不出票；stale_reply = 票回来时会话已断、换了角色或又有请求在跑（后三种 10 s 后再试这个会话） |
| gate | `game_gate_drain_migration_active` / `game_gate_drain_migration_in_flight` | Gauge | — | 本 gate 正在迁走在线连接（0/1）/ 已发出还没回的要票数（至多 40） |
| gate | `game_gate_link_frames_total` | Counter | `direction`=out / in，`type`=链路帧类型（hello / player_enter / client_forward / to_client / player_transfer ……） | gate ↔ scene 链路帧（out = 已写上链路，排队中不算） |
| gate | `game_gate_link_dropped_total` | Counter | `reason`=lease_invalid / queue_full / link_failed / unavailable | 没发出去的链路帧 |
| gate | `game_gate_link_events_total` | Counter | `event`=connecting / ready / connect_failed / down | 链路状态变化 |
| gate | `game_gate_scene_lane_events_total` | Counter | `event`=held / hold_failed / in_flight_lost / late_dropped / sent_on_previous_route | 场景请求车道（§4.4）的事件：放回队头等重投 / 重投过但最后没发成（已回 1003）/ 发出后等不到应答（已回 1003，不重投）/ 迟到的应答或重投通知被丢弃 / 带旧路由标记发出。请求的最终去向仍看 `game_gate_client_requests_total{route="scene"}`，重投不重复计 |
| gate | `game_gate_scene_transfers_total` | Counter | `result`=rebound / stale / orphan / invalid / link_unavailable / undeliverable / entered / enter_failed | 跨节点换图改绑指令（scene 的 `PlayerTransfer`，§4.2 / §8.1）在 gate 的结局：每条指令恰好计 rebound（已改绑并发出交出进场）/ stale（会话线程判过期，放弃新 epoch）/ orphan（路由层找不到会话，放弃新 epoch）/ invalid（帧内容非法，断开）之一；每次 rebound 至多再计 entered / enter_failed / link_unavailable / undeliverable 之一（之间断线、离开游戏、目标链路断开的不计；undeliverable 也含会话已断开后才报未送达的）。勾稽：scene `transfers{handed_off}` − `link_dropped{write_failed}` ≈ rebound + stale + orphan + invalid |
| login | `game_login_requests_seconds` | Timer | `method`=Login / CreatePlayer / EnterGame / LeaveGame / Disconnect / unrouted，`result`=ok / business_error / internal_error / overloaded / bad_request / unsupported | 每个客户端请求的耗时与结果（含工作队列排队）；business_error = 应答体带 `error_message`，其中 Tip.xlsx 标了 fault 的码算 internal_error |
| login | `game_login_owner_claims_seconds` | Timer | `outcome`=claimed / waited / pending / timeout / not_found / error | EnterGame 夺取归属这一步（§7）：第一次夺到 / 请持有者让出后夺到（顶号、快速重进）/ 还在别人手里、先受理由 gate 接着等（gate 每重发一轮再计一次，持续偏高 = 有归属一直不释放）/ 没问到在谁手里预算就用完、或等的归属已换过手（回 2005）/ 角色已不存在 / 故障 |
| login | `game_login_owner_takeover_requests_total` | Counter | — | 请持有者让出的次数（每次重试都会再请一次） |
| login | `game_login_backend_calls_seconds` | Timer | `backend`=scene-manager，`method`=assign / redirectToZone（批次 5.4），`result`=ok / rejected / error | 场景分配与登录期重定向签票（GO-5）的调用耗时；`enter-game-budget` 用完而没有发起的调用按 error 计 |
| login | `game_login_players_created_total` | Counter | — | 新建成功的角色（应答丢失后的重试命中已建角色不计） |
| login | `game_login_abandoned_enters_total` | Counter | `result`=released / stale / failed / overloaded / invalid | gate 通知进场未送达后代为释放归属的结果（含跨节点换图的过期 / 孤儿改绑指令与交出进场未送达，§8.1） |
| login | `game_login_enter_routes_total` | Counter | `route`=first / resume / awaiting / pinned / redirect / redirect_fallback / location_error | EnterGame 的去向（批次 5.4，§8.2 的去向表），过了前置校验的每次进游戏计一次，全量预建；GO-5 等签票有了结局才计 redirect 或 redirect_fallback 之一（签票回来时工作队列已满、链以异常结束的那一次不计，计在 `requests{internal_error}`）；pinned 只在「钉住且记录在别的 zone 的节点上」时计 |
| login | `game_login_ticket_holder_rejected_total` | Counter | — | 持重定向票据、持票者却不是请求的角色而回 2011 的次数（批次 5.4） |
| login | `game_login_gate_migration_signs_total` | Counter | `result`=ok \| disabled \| no_secret \| no_identity \| not_logged_in \| not_draining \| no_target \| failed | 替排空中的 gate 签迁移票的结局；`no_target` 持续出现 = 本区没有能接人的 gate，`no_secret` = 没给 login 配 `GAME_GATE_TOKEN_SECRET` |
| login | `game_login_hosted_homings_total` | Counter | `result`=placed \| held \| no_scene \| outdated \| error | 没有节点负责的离线托管角色每查一次的结局（`docs/design/afk-follow-ws-and-clockcheck.md` §7）；平时恒为 0，scene 节点崩溃后几分钟内出现 `placed`，`no_scene` / `error` 持续增长 = 角色回不了世界 |
| login | `game_login_account_deletion_overdue` | Gauge | — | 冷静期满超过 24 小时还没删完的注销账号数；只有跑注销执行器的副本有，各副本数的是同一个库，告警取 max。大于 0 = 有角色一直删不掉或某个服务清不下去，看 `[account-deletion]` 日志 |
| login | `game_login_account_deletion_oldest_removal_age_seconds` | Gauge | — | 角色已删、各服务的数据还没清完的最老一条等了多久；没有为 0。持续增长 = 某个参与删角的服务不可达或一直清不完。这两个读数数不成时停在旧值，由 `game_loop_last_completed_epoch_seconds{service="login",loop="account_deletion"}` 看出来 |
| login | `executor_*{name="login-worker"}` | Micrometer 标准线程池指标 | — | 工作线程池排队 / 活跃 / 完成数（队列满见 `game_login_requests{result="overloaded"}`） |
| login / friend / trade | `game_merged_zone_refreshes_total` | Counter | `result`=ok \| error | 每 5 秒重读一次合服映射的结局（§7「不停服合服的读侧」）。error 持续出现 = 该副本一直在用旧映射，新合的区在它眼里还是两个区；此时不要重启它（启动读不到映射会拒绝启动） |
| friend | `game_friend_requests_seconds` | Timer | `method`=ClientPlayerFriend 的方法名 / unrouted，`result`=ok / business_error / internal_error / overloaded / bad_request / unauthenticated / forbidden / unsupported | 每个客户端请求的耗时与结果；internal_error = 应答体是 1003，forbidden = 上行 235，unauthenticated = 会话没绑定玩家 |
| friend | `game_friend_pushes_total` | Counter | `reason`=request_received / request_accepted，`outcome`=ok / offline / error | 好友事件推送的结局（6 个组合启动即注册；error 含没有订阅者的 gate） |
| friend | `game_friend_request_quota_total` | Counter | `outcome`=allowed / rejected / error | 发申请的每分钟配额；error = Redis 故障被放行（fail-open 的唯一信号，须配告警） |
| friend | `game_friend_online_lookups_total` | Counter | `outcome`=ok / offline / error | 好友列表的在线状态读，每个去重后的玩家计一次 |
| friend / team | `player_sync_bump_total` | Counter | `service`=friend / team，`result`=ok / error | 落地摘要递增，每名玩家计一次（与 C++/Go 同名）；error 只让对方晚到下次开面板才看到变化，不影响业务 |
| friend | `game_friend_guard_retries_total` | Counter | `kind`=missing_row / ensure_deadlock | 容量守卫的重试；正常运行时应恒为 0 |
| friend | `game_friend_count_underflows_total` | Counter | — | 好友计数减到 0 以下被拦截（计数与边数脱节，需人工排查） |
| friend | `game_friend_directory_quota_total` | Counter | `outcome`=allowed / rejected / error | 在线目录翻页的每分钟配额（error = Redis 故障被拒，fail-closed） |
| friend | `game_friend_sweep_pending_rows`、`game_friend_sweep_idle_capacity_rows` | Gauge | `mode`=report_only / delete | 清理看到的过期终态申请 / 零好友容量行（受 batch-limit 封顶；合法模式每轮都刷含 0，长期不变说明清理没在跑） |
| friend | `executor_*{name="friend-worker"}` | Micrometer 标准线程池指标 | — | 工作线程池状态（队列满见 `game_friend_requests{result="overloaded"}`） |
| chat | `game_chat_sends_total`、`game_chat_pulls_total` | Counter | `channel`=world / private / team / system / unspecified / unknown，`outcome`=ok / duplicate / in_flight / no_session / bad_request / channel_unavailable / too_long / rate_limited / storage_error | 发言 / 拉取的结局（同基线 chat_send_total / chat_pull_total，全部组合启动即注册） |
| chat | `game_chat_requests_seconds` | Timer | `method`=SendChat / PullChatHistory / unrouted，`result`=ok / business_error / internal_error / bad_request / unsupported | 每个客户端请求的耗时与结果 |
| team | `game_team_requests_seconds` | Timer | `method`=ClientPlayerTeam 的方法名 / unrouted，`result`=ok / business_error / internal_error（tip 4030）/ overloaded / bad_request / unauthenticated / forbidden / unsupported | 每个客户端请求的耗时与结果（基线 team_rpc_total） |
| team | `game_team_commit_retries_total` | Counter | `op`=方法名 | 版本冲突重算的次数 |
| team | `game_team_pushes_total` | Counter | `kind`=snapshot / invite / event，`outcome`=ok / offline / error | 推送结局（213 / 215 / 203） |
| team | `game_team_matches_total` | Counter | `outcome`=rejected / internal / unknown_code / success / gather_failed / queue_canceled | 整队开战的结局。同步拒绝按 tip 计 rejected（业务码）/ internal（4030，含 game-match 调不通、应答缺字段）/ unknown_code；已受理的一局在清锁提交时计一次 success / gather_failed / queue_canceled（队员或系统撤队）。建票没得到确认的不计，由后台恢复接着办 |
| team | `game_team_scene_refreshes_total` | Counter | `outcome`=ok / no_location / error | 队伍变动后通知玩家所在场景重读归属的结局；error 含节点找不到与调用失败，只让场景里的队伍排序提示晚到下次换场景 |
| team | `game_team_cross_zone_allowed` | Gauge | — | 是否允许跨区组队（多实例取值不一致时用它观察） |
| team | `game_team_maintenance_failures_total` | Counter | `task`=idle_disband / action_purge / launch_purge | 后台清扫失败的轮数：闲置解散 / 请求回执清理 / 开战原件清理；下一轮照常重试 |
| team | `executor_*{name="team-worker"}`、`{name="team-push"}`、`{name="team-match-end"}` | Micrometer 标准线程池指标 | — | 请求工作池 / 推送执行器 / 整队开战加锁之后的收尾池（批次 6.4；队列满时放弃这次收尾、记 ERROR，开战锁留给 `TeamLaunchRecovery` 清） |
| guild | `game_guild_requests_seconds` | Timer | `method`=GuildService 的方法名 / unrouted，`result`=ok / business_error / fault（in-band 14008 / 14045 / 历练或帮战服务繁忙，见 `GuildTips.FAULTS`）/ internal_error（信封 1003）/ overloaded / bad_request / unauthenticated / forbidden / unsupported（只有 unrouted 会有） | 每个客户端请求的耗时与结果（基线 serverbase 的 rpc_inband_* 与 rpc_duration_seconds） |
| guild | `game_guild_pushes_total` | Counter | `kind`=13 个变更种类的小写串 / other，`outcome`=ok / offline / error / session_error | 推送 220 按收件人计 |
| guild | `game_guild_tx_deadlocks_total`、`game_guild_tx_budget_exceeded_total`、`game_guild_tx_lock_wait_timeouts_total` | Counter | `op`=固定集合（create / set_role / kick / transfer / leave / apply / cancel / review / disband / announcement / verify_mapping / score / insert_guard / role_purge 及 4.5 / 4.6 预留） | 事务死锁重跑 / 子预算用完 / 1205 |
| guild | `game_guild_cache_invalidation_failures_total` | Counter | `op` | 提交后失效缓存，后台重试用尽 |
| guild | `game_guild_cache_total` | Counter | `cache`=snapshot / mapping，`result`=hit / miss / fill_skipped / fill_failed / error | 帮会快照与玩家→帮会映射缓存 |
| guild | `game_guild_profile_lookup_failures_total`、`game_guild_online_lookups_total{outcome}`、`game_guild_rank_ops_total{op,outcome}` | Counter | 见左 | 展示名读失败、在线批量读（ok / timeout / error）、排行写 / 删 / 重建（ok / lock_timeout / error） |
| guild | `executor_*{name="guild-worker"}` | Micrometer 标准线程池指标 | — | 请求工作池 |
| guild | `game_guild_economy_requests_seconds`、`game_guild_asset_sync_skipped_total`、`game_guild_asset_orphans_total`、`game_guild_asset_cleanup_deleted_total` | Timer / Counter | 见 `GuildMetrics`（method / result / kind 等固定枚举） | 经济五个 RPC；同步投递因预算不足跳过；终结时对侧行缺失；清理删行 |
| guild | `game_guild_assetop_*`（rpc / rpc_duration / requery / outcome_flip / unknown / partial / claim / reschedule / reschedule_lost / finalize / ledger_read / abandoned / abandon_skipped / wake / wake_subscribed_shards / store_errors / pending_oldest_age_seconds / pending_rows）、`game_guild_scene_resolve_total`、`game_guild_{trial_result_overdue,trial_owed_rows,war_credit_owed_rows,asset_emblem_refund_owed_rows}` | Counter / Timer / Gauge | `rpc`、`stream`、`outcome`、`origin`（sync / loop）等固定枚举，不含任何 id | 资产指令投递与重投循环（基线 assetop 指标）；定位 scene 的结局 |
| guild | `game_guild_internal_list_applied_total{result}`、`game_guild_internal_list_applied_rows` | Counter / 分布 | `result` | 内部查询 |
| inbox | `game_inbox_enqueue_total`、`game_inbox_fetch_total`、`game_inbox_ack_total`、`game_inbox_void_total` | Counter | 依次 `type`、`result`；`domain`、`fence`；`domain`、`result`；`domain`、`reason`、`path`=direct / directive / already / force。取值是契约枚举去前缀小写，确认另有 finalized_settled_unknown | 收件箱四个入口的结局。用到才注册：第一次出现时 `increase` 看不到，告警要补「窗口之前还没有这条序列」 |
| inbox | `game_inbox_cursor_ahead_total`、`game_inbox_cursor_behind_total`、`game_inbox_fence_regressed_total` | Counter | — | 收件箱库比存档旧 / 存档比收件箱旧 / 玩家表的归属代倒退；正常恒为 0 |
| inbox | `game_inbox_consumer_gate_total`、`game_inbox_notify_total` | Counter | `result` | 入箱写前门禁的结论（open / closed / error）；在线提醒的结局 |
| inbox | `game_inbox_gift_refund_relay_total`、`game_inbox_gift_revoke_relay_total`、`game_inbox_gift_item_rejected_by_scene_total` | Counter | 前两个 `result`；后一个 `type`=cosmetic_gift_refund / cosmetic_gift_revoke | 赠礼退款、撤回投给另一位玩家的结局；被场景拒收的退款与撤回（没有下一步会补上，非 0 即人工处理） |
| inbox | `game_inbox_open_items`、`game_inbox_oldest_open_age_seconds`、`game_inbox_delivered_unacked`、`game_inbox_delivered_unacked_oldest_seconds`、`game_inbox_delivered_unacked_stale`、`game_inbox_max_delivery_count`、`game_inbox_notify_backlog` | Gauge | — | 积压读数，只有领导者在写、卸任归零，一律取最大值；停更看 `game_gauge_refresh_*{reading="inbox.scan_gauges"}` |
| inbox | `game_inbox_table_rows`、`game_inbox_table_bytes`、`game_inbox_table_over_budget_total`、`game_inbox_payloads_cleared_total` | Gauge / Counter | `table`；超预算另有 `kind`=rows / bytes / avg_row_bytes | 各表的容量估数（领导者每小时读一次库的统计信息）与超预算次数；置空的到期载荷条数 |
| trade | `game_trade_requests_seconds` | Timer | `method`=BrowseListings / GetListingDetail / SetFavorite / GetMyShelf / unrouted，`result`=ok / business_error / internal_error / overloaded / bad_request / unauthenticated / forbidden / unsupported（启动时全部预建） | 每个客户端请求的耗时与结果（基线 grpcstats + serverbase 的 rpc_inband_*） |
| trade | `game_trade_home_zone_lookups_total` | Counter | `result`=ok / unmapped / error | 归属区查询（基线 `trade_home_zone_lookup_total`） |
| trade | `game_trade_seed_listings_total`、`game_trade_admin_requests_total` | Counter | 前者 `result`=ok / rejected / error；后者 `op`=seed_listing / other、`status` | dev 播种（基线 `trade_seed_listing_total`）；管理口审计 |
| trade | `game_trade_favorite_retries_total` | Counter | 无 | 收藏写入撞 1213 / 1205 / 9007 后整条重跑的次数（Java 增项） |
| trade | `game_trade_commerce_row_failures_total`、`game_trade_commerce_match_failures_total`、`game_trade_commerce_quarantined_total`、`game_trade_commerce_tick_truncated_total` | Counter | 前两个 `class`=retry / conflict / role_conflict / too_many_pending / owner_changed / corrupt | 合同这次没推成、撮合没成、转了人工、这一轮没推完（trade-spec §12.4）。以下 trade 各行取值启动时全部预建 |
| trade | `game_trade_assetop_unknown_total`、`game_trade_assetop_outcome_flip_total`、`game_trade_assetop_partial_total`、`game_trade_assetop_poison_total`、`game_trade_assetop_store_errors_total` | Counter | 前三个 `stream`=trade_debit / trade_credit / other；最后一个 `op` | 场景服答不出结局、先后答出相反的结局、只做了一部分、解不开、读写指令行失败。处置见 `docs/ops/trade-contract-runbook.md` |
| trade | `game_trade_assetop_pending_oldest_age_seconds` | Gauge | `stream` | 最老一条没结局的扣发有多久；停更看 `game_gauge_refresh_*` |
| trade | `game_trade_assetop_abandoned_total`、`game_trade_assetop_abandon_skipped_total`、`game_trade_assetop_cleanup_deleted_total` | Counter | 第一个 `stream`；第二个 `reason` | 半年没扣到而自动放弃的、够不上放弃条件的、终结满 30 天清掉的 |
| trade | `game_trade_assetop_wake_total`、`game_trade_assetop_wake_subscribed_shards` | Counter / Gauge | 前者 `result` | 玩家上线后的补投；本副本订阅到的片数，少于 64 只是补投变慢 |
| trade | `game_trade_seller_credit_cleared_total` | Counter | — | 卖家信用因陌生设备加陌生网段被清 0 的次数 |
| data | `game_data_kafka_records_total` | Counter | `consumer`=transaction_log / player_snapshot，`outcome`=inserted / duplicate / decode_error / invalid / rejected | 消费到的审计记录的结局，每条恰好计一次（§4.5；全部组合在登记消费者时注册） |
| data | `game_data_kafka_consumer_up`、`game_data_kafka_consumer_lag` | Gauge | `consumer` | 消费者是否在跑（topic 核对通过、轮询线程活着）；本实例分到的分区上还没落库的记录数之和（不是整个消费组的） |
| data | `game_data_kafka_consumer_held_partitions`、`game_data_kafka_dead_letter_errors_total` | Gauge / Counter | `consumer` | 已提交位点落在日志之外、停着等人处理的分区数；死信写不出去的次数（那一批不提交位点，一直重试）。处置见 `docs/ops/kafka-dead-letter-runbook.md` |
| data | `game_player_store_audit_outbox_oldest_age_seconds`、`game_player_store_audit_outbox_paused`、`game_player_store_audit_outbox_bad_rows_total` | Gauge / Gauge / Counter | — | 审计发件箱的转发（[player-audit-outbox.md](player-audit-outbox.md)）：本实例分到的片里最老一行的年龄；1 = 只量积压、不发（`game.audit.enabled=false`）；Kafka 单独拒掉的行（留在表里再试） |
| data | `game_data_db_insert_seconds`、`game_data_db_insert_errors_total` | Timer / Counter | `consumer` | 一次拉取的记录在一个事务里落库的耗时；落库失败的尝试（可恢复故障退避重试、不提交位点） |
| data | `game_data_retention_deleted_total` | Counter | `table`=transaction_log / player_snapshot / player_snapshot_gm | 保留期清理删掉的行；player_snapshot_gm = 运维与安全快照（PRE_MAINTENANCE / GM_MANUAL / PRE_ROLLBACK / PRE_GM_EDIT，批次 7.2a） |
| data | `game_data_retention_failures_total`、`game_data_retention_keep_seconds`、`game_data_retention_purged_until_unixtime` | Counter / Gauge / Gauge | `table` 同上 | 没清成的桶数；配置的保留期；这张表清到了哪一刻（报时刻不报年龄：清理停了，告警用 `time()` 减出来的年龄照样变大） |
| data | `game_data_admin_requests_total` | Counter | `op`=transaction_log / player_snapshots / players / items / recalls / rollbacks / zone_snapshots / ops_jobs（后三个批次 7.2b）/ killswitch / gain_blocks / zones / announcements / gates / whitelist / other，`result`=HTTP 状态码 | 运维接口请求，每次调用恰好计一次（含鉴权拒绝）；带路径参数的接口按前缀归类，任意路径不会变成标签值 |
| data | `game_data_snapshot_admin_total` | Counter | `cause`=gm_manual / pre_maintenance，`result`=ok / replayed / player_not_found / id_unavailable / idempotency_conflict / db_error | 运维直写快照的结局（批次 7.2a）；标签取值是固定集合，首次用到时才注册（不是启动时预建） |
| data | `game_data_ops_jobs_total`、`game_data_ops_job_seconds` | Counter / Timer | `kind`=rollback / recall / zone_snapshot（清扫时读不到作业行记 unknown）；Counter 另有 `outcome`=succeeded / partial / rejected / failed / diverged_after_write / cancelled / interrupted | 运维作业的结局与从开始执行到结局的耗时（批次 7.2b，§4.5.1）。谁把作业行改成终态谁记，同一作业只计一次（清扫器改的由清扫器记 interrupted）。首次用到时才注册。interrupted / diverged_after_write 增长要告警 |
| data | `game_data_ops_jobs_running`、`game_data_ops_fence_held` | Gauge | — | 本实例正在执行的作业数；此刻以运维身份持有归属的玩家数。装配时预注册，空闲应为 0。`fence_held` 持续不为 0 且超过 `job-timeout` = 作业卡住、玩家进不了游戏（要告警） |
| data | `game_data_ops_players_total` | Counter | `kind`=rollback，`outcome`=restored / player_online / player_busy / in_battle / battle_lock_unknown / player_not_found / snapshot_not_found / no_snapshot / created_after_target / snapshot_gone / state_invalid / unknown_sections / fence_lost / id_unavailable / failed / not_executed / rejected / cancelled（共 18 个） | 回档作业逐玩家的结局（即 `ops_job_player.outcome`，RESTORED 记作 restored）；取值是代码里的固定集合 `RollbackJob.PLAYER_OUTCOMES`，批次 6.3 起**装配时全部预建为 0**（game-data 其余计数仍是首次用到才注册）。in_battle / battle_lock_unknown 是回档前查战斗锁的两个结局（§4.5.1）：前者是规则拒绝，后者是读不到锁（Redis 故障，fail-closed），增长要告警。`kind`=recall（批量回收）同样预建，`outcome` 见 `RecallJob.PLAYER_OUTCOMES`（recalled / shortfall / plan_changed / version_skew …） |
| data | `game_data_ops_claims_total`、`game_data_ops_fence_lost_total` | Counter | 前者 `outcome`=claimed / kicked（这一次夺权调用里重发过让出请求之后才夺到）/ online（在线、没有踢）/ timeout / not_found / error；后者无标签 | 运维夺取归属的结局；持有期间续约失败的人数（之后不再对他写）。`timeout` 突增 = 有活着的写者不让出 |
| data | `game_data_rollback_divergence_check_total` | Counter | `source`=guild / ledger / recall；`result`：guild = clean / divergence / unprovable / check_failed / post_write_clean / post_write_diverged / post_write_failed，ledger = clean / divergence / unprovable，recall = clean / divergence | 回档的三道资产分歧检查，每个作业每道至多一次（写后复查另计一次）。`check_failed` 与 `post_write_*` 里的 diverged / failed 算故障，要告警；divergence / unprovable 是规则拒绝 |
| data | `game_data_rollback_divergence_rows_total`、`game_data_rollback_guild_check_seconds` | Counter / Timer | 前者 `source`=guild / ledger、`accepted`=true（只在带原因放行时累加）；后者无标签 | 被放行的分歧行数；一次帮会检查（含翻页）的耗时 |
| data | `game_data_location_tombstones_total` | Counter | `result`=ok / stale（已有更新的写）/ error | 运维释放归属前写的位置墓碑（§7「玩家位置与短线重连」） |
| scene | `game_scene_audit_outbox_dropped_total` | Counter | `reason`=no_single_player / entry_too_large / player_buffer_cap / no_id | 没进存档事务的审计记录：全文写进兜底日志 `game.audit.fallback`，可回灌；资产照改。正常恒为 0 |
| scene | `game_scene_asset_ops_total` | Counter | `rpc`=debit / abort_debit / credit，`outcome`=applied / rejected / retry / not_here / unknown / overloaded / error | 资产指令应答结局（全部组合启动即注册） |
| scene | `game_scene_asset_ops_inflight`、`executor_*{name="scene-asset-reply"}` | Gauge / 线程池 | — | 资产指令在途数与应答执行器 |
| scene-manager | `game_scene_manager_assign_seconds` | Timer | `result`=ok / no_scene / bad_request / rejected / error | 场景分配结果与耗时（error = 场景目录不可读） |
| scene-manager | `game_scene_manager_switch_seconds` | Timer | `result`=ok / not_found / draining / bad_request / error | 在线换图选跨节点目标（`selectSwitchTarget`，§8.1）的结果与耗时（含一次目录读与软预占；error = 目录 / 预占存储不可用，scene 推 23 {1003}）；五个结果启动即注册，桶同 assign |
| scene-manager | `game_scene_manager_travel_seconds` | Timer | `result`=ok / no_gate / no_map / bad_request / error | 跨 zone 传送选目标（`selectTravelTarget`，批次 5.4，§8.2）的结果与耗时（地图预检 + 选 gate + 签票）；error = 频道计划 / gate 目录读不到，scene 推 23 {3027}。Micrometer 名 `game.scene_manager.travel`，定义在 `travel.TravelRouter`，全量预注册，桶同 assign |
| scene-manager | `game_scene_manager_redirect_seconds` | Timer | `result`=ok / no_gate / no_scene / bad_request / error | 登录期重定向选目标（`redirectToZone`，GO-5）的结果与耗时（scene 节点预检 + 选 gate + 签票）；任何非 ok 时 login 回落为在入口 zone 首登 |
| scene-manager | `game_scene_manager_instance_seconds` | Timer | `kind`=mirror / dungeon / other（请求里的种类不合法），`result`=ok / bad_request / node_unavailable / no_lease / error | 镜像 / 副本实例取号（`createInstance`，§4.21）的结果与耗时（不碰 Redis，只发号）：node_unavailable = 发起节点不接新实例（5.5 钩子，现在不会出现）；no_lease = 发号租约无效、error = 意外异常（两者都以异常完成，scene 推 23 {1003}）；3 × 5 个组合启动即注册，桶同 assign |
| scene-manager | `game_scene_manager_world_leader_zones`、`game_scene_manager_world_ticks_total{result}`、`game_scene_manager_world_tick_seconds` | Gauge / Counter / Timer | `result`=ok / not_leader / fenced / conflict / no_lease / no_nodes / error | 本副本领导的 zone 数；频道计划每拍的结局与耗时（§4.19） |
| scene-manager | `game_scene_manager_world_channels{scene_config,state}`、`game_scene_manager_world_autoscale_total{action,outcome}`、`game_scene_manager_rebalance_pending{reason}`、`game_scene_manager_rebalance_migrations_total{reason,outcome}` | Gauge / Counter | `scene_config`=World 表地图号 / other；`state`=active / draining / missing；其余固定枚举 | 频道计划的规模与变动（不带 zone / 节点 / 场景号标签） |
| 用 Druid 连接池的进程 | `game_sql_pool_active`、`game_sql_pool_max`、`game_sql_pool_wait_seconds` | Gauge / Gauge / Timer（只有次数与总时长） | `pool`=连接池 bean 名 | 在用与上限；池里没有空闲连接时的每次等待。商城用 Hikari，看自带的 `hikaricp_*` |
| 连库的进程 | `game_sql_tx_rolled_back_total` | Counter | `cause`=1213（死锁）/ 1205（等锁超时）/ 9007（写冲突）/ aborted（提交前连接断开） | 经 `AuthorityJdbc` 的事务整笔没写进库的次数，重做成功的也计；好友服自己管事务、遇到了不重做，也计在这里。1213 正常是 0；帮会主库事务另见 `game_guild_tx_deadlocks_total` |
| 有后台循环的进程 | `game_loop_last_completed_epoch_seconds`、`game_loop_stall_threshold_seconds`、`game_loop_panic_total` | Gauge / Gauge / Counter | `service`、`loop` | 每条后台循环上次跑完一轮的时刻、多久没跑完算停摆（循环自己报）、单轮抛出未捕获异常的次数。scene、battle 的逻辑线程也在里面；告警 `GameLoopStalled`、`GameLoopPanic` |
| 有定期算出来的读数的进程 | `game_gauge_refresh_last_success_epoch_seconds`、`game_gauge_refresh_max_age_seconds` | Gauge | `reading`=读数名（第一段是服务名） | 这个读数上次算成功的时刻（进程起来时报 0）与停更期限；告警 `GameGaugeReadingStale`，见「告警读的数停更了」 |
| 开了热关停的进程 | `game_killswitch_rules` | Gauge | — | 当前生效的规则条数（快照作废后为 0） |
| 开了热关停的进程 | `game_killswitch_sync_failures_total` | Counter | — | 从 Redis 读规则失败的次数（§4.15） |
| 开了热关停的进程 | `game_killswitch_blocked_total` | Counter | `method`=被拒的方法（客户端方法：服务.方法；Dubbo：接口短名/方法） | 被热关停拒绝的调用 |
| gateway | `game_gateway_assign_gate_total` | Counter | `code`=0 / 100 / 400 / 404 / 410 / 429 / 500 / 503，`reason`=ok / queueing（登录排队）/ ratelimit（限流排队）/ 应答体 `error` 文案 | assign-gate 结局（含请求体不合法、未预期异常被兜底的路径）；16 个已知组合启动即注册（`game_gateway_queue_status_total` 同形，8 个） |
| gateway | `game_gateway_queue_admits_total` | Counter | — | 登录排队放行的人数（只有拿到选主锁的那个 gateway 在放行，见「登录排队」） |
| gateway | `game_gateway_queue_dispatcher_leader` | Gauge | — | 本副本是不是放行者（1 / 0，查不到锁算 0）。各副本相加应当恰好为 1，不是就告警 `GameQueueDispatcherNotExactlyOne`；排队关着时没有这条序列 |
| gateway | `game_gateway_zone_gate_problems` | Gauge | `problem`=no_gate / none_eligible / capacity_above_gates | 有这种毛病的开放区数，取最近一次区服探测：没有能连的 gate / 全在排空或到了 90% 水位 / 目录容量大于在接客的 gate 能接的人数。区号只进日志（`gate problems of open zones changed`） |
| gateway | `game_gateway_zone_health_snapshot_age_seconds` | Gauge | — | 本副本距上次成功探测区服多少秒；上一行的三个数在它变大时是旧的。这一组的告警规则在 `deploy/k8s/login-alerts.yaml` |
| gateway | `game_gateway_login_total` | Counter | `endpoint`=login / refresh，`code`=0 / 100 / 401 / 429 / 500 | HTTP 登录 / 刷新令牌的结局（应答体业务码；100 / 429 只有 login 会出现）；8 个已知组合启动即注册 |
| scene | `game_scene_players` | Gauge | `scene_config`=场景配置号 | 该配置下的在线玩家数（同配置各频道合计；加载中的进场不算）。建场景即注册、初值 0 |
| scene | `game_scene_logic_pending_tasks` | Gauge | — | 逻辑线程待执行的任务数（链路帧、存储回调、归属事件；不含定时的帧任务）。上界 ≈ gate 数 × `link-max-pending-frames` |
| scene | `game_scene_logic_task_wait_seconds` | Timer | — | 逻辑任务从投递到开始执行的排队等待（经 `SceneNode.runOnLogic` 投递的全部任务；同步的目录 / 归属快照不计） |
| scene | `game_scene_logic_task_run_seconds` | Timer | — | 逻辑任务的执行耗时（抛异常的也计） |
| scene | `game_scene_tick_seconds` | Timer | — | 一帧的耗时（外推 + 视野刷新 + 广播），20 FPS、每帧一次；超过 50ms 桶即超预算 |
| scene | `game_scene_broadcast_seconds` | Timer | `kind`=actor_move / view_changes / attribute_sync | actor_move=帧开头133兑现，每帧一次，不含当场停步；view_changes=47 / 64及135，每帧一次；attribute_sync=66，偶数帧一次；均为全部场景合计 |
| scene | `game_scene_moves_total` | Counter | `result`=accepted / clamped / corrected / invalid / frozen / in_battle / teleport_stale | 134 / 132 / 131每条恰好计一次；原样 / 额度或导航截断≤0.5m / 回137 / 非有限或世界越界 / 交出冻结 / 战斗在途 / 瞬移落位等待整条丢弃 |
| scene | `game_scene_actor_move_deliveries_total` | Counter | `kind`=broadcast / catch_up | broadcast=每条133×收件人数；catch_up=135移动条目×收件人数；按实体与收件人对数计，空收件人计0，含冻结中会话已离开的旧watcher |
| scene | `game_scene_teleports_total` | Counter | `reason`=team_regroup / admin，`result`=teleported / not_here / frozen / in_battle / invalid_target | 每次瞬移请求恰好一次，含管理口找人阶段拒绝；玩家号与坐标不进标签 |
| scene | `game_scene_teleport_settles_total` | Counter | `result`=settled / expired / voided | 近处落位 / 到期仍远 / 换场景或再次瞬移覆盖旧等待；离场随实例丢弃不计 |
| scene | `game_scene_skill_releases_total` | Counter | `result`=ok / unknown_skill / invalid_target / cooldown / uninterruptible / state_rejected / caster_in_battle | 放技能（84）的裁决，每条恰好计一次（§4.9）；不带技能号（客户端可控）与玩家号。最后一个取值（批次 6.3）是施法者在回合制战斗中 7004 |
| scene | `game_scene_skill_interrupts_total` | Counter | — | 放技能打断了进行中的施法（推了 33）的次数 |
| scene | `game_scene_aoi_changes_total` | Counter | `change`=enter / leave | 每个实际下发（观察者,目标）对计一次：进场21 / 47、帧内47 / 64、离场51；瞬移按本人64 / 47差集与旁人64 / 21条目计；离场本人静默清表不计 |
| scene | `game_scene_storage_writes_seconds` | Timer | `op`=save / release / progress / handoff / probe，`result`=released / saved / fenced / failed / rejected / handed_off / lease_too_short / not_committed / lost | 玩家数据写（写回并释放 / 只释放 / 在线存盘 / 交出 / 交出探测，§7 第 6 步）的结局与耗时（含瞬时故障重试），每个写任务恰好计一次：已落库并释放 / 已落库未释放（在线存盘）/ 围栏拒绝（不是故障）/ 重试用尽或非瞬时故障 / 存储线程池拒绝（耗时记 0）/ 已交出（含探测认出自己的提交）/ 剩余租约不足没提交 / 探测确认没提交 / 探测判定不了或读到已失去。只注册各 op 可能出现的组合：save / release = released / fenced / failed / rejected，progress = saved / fenced / failed / rejected，handoff = handed_off / lease_too_short / fenced / failed / rejected（failed / rejected 是结局不明、交给探测，不算写丢失），probe = handed_off / not_committed / lost / rejected。停服时 `shutdownNow` 丢弃的写只进 ERROR 日志 |
| scene | `game_scene_periodic_saves_total` | Counter | `result`=written / unchanged / in_flight / deferred | 周期存盘对每个到期玩家的处理，每人每次到期恰好计一次：有变化提交了在线存盘 / 与上次落库相同跳过 / 上一次还在途跳过 / 存储线程池积压（排队 ≥ 线程数 × 2）推到下个周期 |
| scene | `executor_*{name="scene-storage"}` | Micrometer 标准线程池指标 | — | 存储线程池排队（`executor_queued_tasks`）/ 剩余容量 / 活跃 / 完成数 |
| scene | `game_scene_gate_links` | Gauge | — | 接入本节点的 gate 链路连接数（含握手中） |
| scene | `game_scene_link_frames_total` | Counter | `direction`=in / out，`type`=链路帧类型 | gate ↔ scene 链路帧（in = 从链路收到，含握手帧；out = 已交给链路写出，含 hello_ack） |
| scene | `game_scene_aoi_load_step_utilization_percent`、`game_scene_aoi_load_pressure_percent`、`game_scene_aoi_load_trimmed_entries_total` | Gauge / Gauge / Counter | — | 一帧耗时占 50 ms 预算的百分比（平滑后）；由它算出的压力（0–100，10 档）；因压力上升从视野里裁掉的条目数。规则见[视野契约「压力裁表」](../reference/mmorpg-client-contract-aoi.md) |
| scene | `game_scene_hosted_roles_total` | Counter | `event`=started / expired / moved / move_refused / move_unknown | 离线托管角色的去留（[托管归位 §7.1](afk-follow-ws-and-clockcheck.md)）：开始托管 / 到期退出 / 搬走 / 目标没收下 / 目标没回话 |
| scene | `game_scene_team_follow_attached_total`、`game_scene_team_follow_events_total` | Counter | `placement`=snap / walk / teleport；`event`=intent / skipped / recheck / placed / restarted / await_leader_expired / detached / dissolved，`reason` 随 event | 服务器带着队员走时的加入落位与队形事件（[跟随流程 §8.6](afk-follow-ws-and-clockcheck.md)）；全部组合启动即注册 |
| scene | `game_scene_team_follow_total` | Counter | `result`=followed / same_scene / regrouped / regroup_rejected / leader_frozen / refreshed / not_in_team / projection_missing / not_member / leader_not_on_node / leader_scene_draining / switching / is_leader / stale / read_error / in_battle / battle_lock | 进场 / 换场景后的组队跟随检查（§4.16；基线只有 team_follow_skipped 日志行）。批次 6.3：in_battle = 自己有战斗冻结；battle_lock = 自己的战斗锁存在或读锁失败（fail-closed），都不跟随 |
| scene | `game_scene_channels{state}`、`game_scene_channel_plan_applies_total{result}`、`game_scene_channel_plan_poll_failures_total`、`game_scene_channel_relocations_total{result}` | Gauge / Counter | `state`=active / draining；`result`=applied / rejected / skipped_lease，或 same_map / default_world / blocked / enter_redirect / switching / in_battle | 本节点频道数（批次 5.3 起只计主世界频道，实例另见 `game_scene_instances`）、计划应用、拉计划失败、排空改派（§4.19；switching = 玩家在跨节点换图的冻结中，这次不改派；in_battle = 玩家在回合制战斗中，这次不改派、下次推进再看，§4.23） |
| scene | `game_scene_instances` | Gauge | `kind`=mirror / dungeon，`state`=active / reclaiming / draining | 本节点的镜像 / 副本实例数（§4.21）：承载中 / 回收宽限中 / 级联或显式销毁排空中；逻辑线程在变化后推绝对值，6 个组合启动即注册 |
| scene | `game_scene_instance_lifecycle_total` | Counter | `kind`=mirror / dungeon，`event`=created / rejected / reclaim_started / revived / cascade_started / destroyed_idle / destroyed_cascade / destroyed_admin | 实例生命周期事件：建好 / 建实例被拒（不建、记 ERROR）/ 空置满超时进入回收宽限 / 宽限中复活 / 源已销毁转级联 / 三种销毁。勾稽：每个 created 最终恰好对应一个 destroyed_*（或停服）；`mirror_resolves{created}` = `instance_lifecycle{kind="mirror",event="created"}` |
| scene | `game_scene_mirror_requests_total` | Counter | `result`=accepted / bad_source / bad_mirror_config / source_draining / not_accepting / node_cap / creator_cap | 63 镜像分支的同步结局，每条镜像请求恰好计一次（3014 / 全 0 在分支之前，不计）：受理回 `{0}`，其余各回 3005 |
| scene | `game_scene_mirror_resolves_total` | Counter | `result`=created / rejected / error / stale / wrong_node / source_moved / create_rejected | 镜像取号结果回到逻辑线程后的结局，每次受理恰好计一次：建好换入 / scene-manager 拒绝（23 {3023}）/ 调用失败、超时、租约无效、没装配（23 {1003}）/ 玩家已离开或在途已作废（丢弃，号作废）/ 号落在别的节点（23 {3023}，不该出现）/ 玩家已不在源、源已不在或在排空、停止接客、达上限（23 {3023}）/ 本地重号或建实例被拒（23 {3023}）。勾稽：`mirror_requests{accepted}` = Σ`mirror_resolves` + 在途数 |
| scene | `game_scene_admin_requests_total` | Counter | `op`=instance_create / instance_destroy / player_teleport / other，`status`=HTTP状态码 | scene管理端口/admin/**的建毁副本与同场景瞬移调用（§4.21），鉴权失败也计；首次用到才注册 |
| scene | `game_scene_switch_resolves_total` | Counter | `result`=local / remote / same / rejected / error / stale / in_battle | 63 远端去向经 scene-manager 选目标的结果（§8.1），每次恰好计一次（本节点直接解析掉的 63 不计）：落在本节点本地换 / 别的节点（冻结、交出）/ 就是当前场景 / 拒绝或指向本节点却不在、在排空（23 {3023}）/ 调用失败、兜底超时、应答残缺（23 {1003}）/ 回来时实例已离开或令牌不符（丢弃）/ 玩家在回合制战斗中（批次 6.3，§4.23）：选目标期间进了战斗（例如迟到的确认按锁重建了冻结），结果回来时中止换图、推 23 {3023}；发起交出的入口 `beginRemoteSwitch` 遇到在途玩家也计在这里（63 已先回 3023，那一支只是纵深防御） |
| scene | `game_scene_transfers_total` | Counter | `reason`=player / travel（批次 5.4），`result`=handed_off / lease_too_short / fenced / aborted_in_place / lost_unknown / left / taken_over / link_gone / superseded | 冻结交出的结局（§8.1 结局表），每次冻结恰好终结一次；reason × result 全量预注册，player = 63 的跨节点换图、travel = 226 的跨 zone 传送（§8.2）。勾稽：`switch_resolves{remote}` ≈ Σ`transfers{player}` + 在途的 63 冻结数——`transfers_in_flight` 不分 reason、含 226 的冻结（`freezeForTravel` 同样加一），没有跨 zone 冻结在途时才等于它；player 的 handed_off 在 `PlayerTransfer` 交给链路时就计，之后异步写失败另计 `link_dropped{write_failed}`。travel 下：handed_off 在交出提交、移除实例时就计（帧还没发，勾稽见 zone-travel-spec §7.3 第二条）；superseded = 交出 / 探测读到 ≥ E+2（踢 2017）；帧没写出的 link_gone 在 handed_off **之外另计**、不是终结结局；travel 的冻结时长同样记进 `transfer_freeze` |
| scene | `game_scene_travel_requests_total` | Counter | `result`=accepted / zone_invalid / map_invalid / in_battle / in_team / busy_transfer / busy_switch / team_read_error / unavailable | 226 在受理之前的结局（批次 5.4，§8.2），每条恰好计一次；team_read_error 含读失败、超时与 PRECHECK 槽过期由作废方回 3027；unavailable = 没装配跨 zone 传送、同步 3027 |
| scene | `game_scene_travel_resolves_total` | Counter | `result`=chosen / rejected / error / stale / in_battle | 226 受理之后选目标的结局，每次受理恰好计一次；error 含调用失败、本地兜底超时、应答残缺与 RESOLVING 槽过期（作废方推 23 {3027}）；in_battle = 选中时在战斗中（推 23 {3025}） |
| scene | `game_scene_travel_placements_total` | Counter | `result`=written / failed | 交出之后写待落点的结局（写失败照样发重定向帧，第二条腿落目标 zone 的默认主世界） |
| scene | `game_scene_travel_frames_pending` | Gauge | — | 已交出并移出世界、重定向帧还没定的旅客数（`SceneWorld.travelFramesPending()`，给 5.5 的收敛谓词）；应很快回到 0，长时间不归零要告警 |
| scene | `game_scene_travel_frames_withheld_total` | Counter | — | 帧发出之前墓碑已被交叉的离开消费、重定向帧不发的次数（帧发出之后才交叉的由 gate 计 `redirects{travel, stale / orphan}`）；进 `redirects` 那一行的勾稽 |
| scene | `game_scene_transfer_freeze_seconds` | Timer | — | 从冻结到交出结局处理完的时长（与 `transfers` 同时记）；桶 5ms～20s |
| scene | `game_scene_transfers_in_flight` | Gauge | — | 冻结中（交出在途）的玩家数，逻辑线程在变化后推绝对值；批次 5.4 起不分 reason，63 与 226 两种冻结都算在内 |
| scene | `game_scene_transfer_enters_total` | Counter | `result`=ok / failed | 目标节点上交出进场（`PlayerEnter.transfer = true`）的结果；failed = 回了失败的进场结果（场景不在、停止接客、epoch 不符、加载 / 初始化失败），被离开 / 断链 / 接管 / 停服取消的不计 |
| scene | `rpc_inband_fault_total` | Counter | `method`=客户端方法「服务短名/方法」，`code`=Tip.xlsx 标了 fault 的码 | 回给玩家的应答与 `SendTipToClient` 推送里是服务端内部故障的次数，与英文 ERROR 日志 `rpc_inband_fault` 一一对应；与 Go 的 serverbase、C++ 场景节点同名，一条查询覆盖三边。热关停回的 1003 由 gate 直接回、派发前丢弃的 1003 回执都不计 |
| scene | `game_scene_frozen_rejections_total` | Counter | `kind`=request / asset_op / move | 冻结闸在入口挡掉的操作（§8.1）：REJECT 回 1005 / 资产通道未见 seq 回 RETRY 27003 / 移动上行静默丢。GATED 方法由服务闸回的基线码不计 |
| scene | `game_scene_transfer_post_freeze_mutations_total` | Counter | — | 交出提交后发现冻结期间状态被改过（`toSave()` 与冻结快照不同）：**应恒为 0**，非 0 说明有入口漏了冻结闸，要告警 |
| scene | `game_scene_link_dropped_total` | Counter | `reason`=link_gone / write_buffer_full / write_failed | 没发出去的 scene → gate 链路帧：链路已注销 / 已断开；出站缓冲越过高水位（随即断链）；交给链路后异步写失败（目前只有 `PlayerTransfer` 挂了写结果，源节点据此释放新 epoch） |
| scene | `game_scene_link_backpressure_pauses_total` | Counter | — | 逻辑线程积压到 `link-max-pending-frames`、暂停读取某条链路的次数（§4.2 背压） |
| scene | `game_scene_gain_block_entries` | Gauge | — | 本节点当前生效的全服产出封禁条目数（§4.6） |
| scene | `game_scene_gain_block_sync_age_seconds` | Gauge | — | 距上次成功从 Redis 同步封禁名单的秒数；同步一直失败时持续增长（名单可能过时，要告警） |
| scene | `game_scene_gain_block_sync_failures_total` | Counter | — | 封禁名单同步失败次数（沿用上次的名单） |
| scene | `game_scene_gain_blocked_total` | Counter | `category`=currency | 被全服产出封禁拒绝的获取 |
| scene | `game_scene_gain_anomalies_total` | Counter | `category`=currency，`currency_type`=币种号 | 获取异常告警：滑动窗口内次数或累计量越线，每次越线计一次（玩家号只进日志 `game.audit.anomaly`） |
| scene | `game_scene_battle_prepares_total` | Counter | `result`=ok / invalid / not_here / switching / in_battle / not_ready / dead / lock_held / redis_error / stale / cancelled | 回合制战斗备战的结论（批次 6.3，§4.23；本行起到 `gate_rejects` 的 scene 战斗计数都在构造时预建全部组合）：invalid 含期限已过或超界、玩法准入与战书费预检不过；not_here 含正在离开本节点、没有会话、组快照取不到路由；四种 1006 分开计（换图在途 / 已有冻结 / 恢复未就绪·账本未落盘·账本损坏 / 气血 0）；lock_held = 锁被占；redis_error = 写锁出错或超时（1003）；stale = 写锁回来时实例已换；cancelled = 写锁在途时收到取消 |
| scene | `game_scene_battle_cancels_total` | Counter | `result`=cleared / idempotent / mismatch / rejected_fighting / deferred / offline_deleted / offline_rejected_fighting / offline_absent / offline_error | 取消备战的结论：在线解冻 / 在线没有冻结 / battle_id 不符或参数为 0 / 已 FIGHTING 拒绝 / 写锁在途延后；后四个是玩家不在本节点时那段 Lua 的结局 |
| scene | `game_scene_battle_confirms_total` | Counter | `result`=upgraded / idempotent / reextended / mismatch / rebuilt / frozen_extended / offline_extended / offline_miss / ledger_hit / invalid / error | 开局确认的结论。**不是每条确认恰好计一次**：error 既计确认脚本失败，也计升级 / 再续之后的续锁失败，后者与同一条确认已计的 upgraded / reextended 叠加。rebuilt = 迟到确认按锁重建；frozen_extended = 交出冻结中只标锁 |
| scene | `game_scene_battle_rebuilds_total` | Counter | `reason`=login / late_confirm / carried，`result`=rebuilt / reverted / ledger_hit / skipped_corrupt / skipped_pending / miss / error | 按锁重建冻结（进场恢复 / 迟到确认 / 同 epoch 沿用旧实例）。login 时锁指向的局已在待结算记录里就不重建，分三种：skipped_corrupt（坏字段）/ ledger_hit（本轮刚应用或账本命中——离线结算后登录的常态）/ skipped_pending（记录被延后或还没轮到）；reverted = 复核没命中而撤销，也计「按锁重建出备战冻结之后，那把备战锁被本节点在途的删除删掉、冻结一并摘掉」（一律记在 login 下，可与同一个冻结此前已计的 rebuilt 叠加）；error = 复核脚本失败（冻结保守保留） |
| scene | `game_scene_battle_reconnect_hints_total` | Counter | `trigger`=confirm / late_confirm / login / carried | 推 144（重连提示）的来由；同一个冻结对象上恰好一次。carried = 同 epoch 沿用旧冻结时当场推的：换了会话，或会话没变而这一局的 144 还没推过（按锁重建后复核还在途） |
| scene | `game_scene_battle_frozen` | Gauge | `state`=preparing / fighting | 当前战斗冻结中的玩家数（reaper 每轮数一遍）。fighting 长时间不降要告警 |
| scene | `game_scene_battle_freeze_expired_total`、`game_scene_battle_rescues_total` | Counter | 前者 `phase`=preparing / fighting；后者 `result`=applied / already_applied / deferred / miss / error / gave_up | reaper 按期限摘掉的冻结；FIGHTING 判废前读本局待结算记录（rescue）的结局，只在没接 match 终局复核的装配里走到：error = 读出错、下一轮再读，gave_up = 到期 + 60 s 仍读不到、直接判废 |
| scene | `game_scene_battle_freeze_events_total` | Counter | `event`=held_complete / held_pending / held_unknown / cap_reached / query_lost / item_hold_overdue / duel_fee_overdue | FIGHTING 冻结到期、道具预留与战书费向 match 复核 SQL 终局的事件（§4.23，与主仓 `scene_battle_freeze_events_total` 同名同义）：held_* = 续冻一拍；cap_reached = 续冻到上限仍没收到结算、照常解冻；query_lost = 一次查询没有回来；*_overdue = 冻结早已不在而两样还没收尾，每局每 10 分钟计一次。cap_reached 与两个 overdue 非 0 要告警（`deploy/k8s/scene-battle-alerts.yaml`） |
| scene | `game_scene_battle_terminal_query_unknown_total` | Counter | — | 向 match 查终局没问到（超时、签名不过、match 没读成、取值不认识）。持续增长 = 密钥不一致、`match-url` 配错或 match 不可用，到期的玩家会一直冻到上限 |
| scene | `game_scene_battle_recovery_total` | Counter | `result`=ready / retry / error | 进场恢复的结局：retry = 恢复读失败或有延后的待结算记录（由 reaper 重跑）；error = 读回来了、处理快照时出了意外异常（正常恒为 0，非 0 是代码缺陷，要告警） |
| scene | `game_scene_battle_rpc_total` | Counter | `method`=prepare / cancel / confirm / settlement / garrison_snapshot / duel_eligibility，`result`=handled / not_here / deferred / overloaded / error | `SceneBattleService` 提供方的结局（要等 Redis 的分支在结局出来时才计）；overloaded = 在途超限，保证没进逻辑线程 |
| scene | `game_scene_battle_settlements_total` | Counter | `path`=online / by_lock / login / rescue，`result`=applied / already_applied / discarded_invalid / discarded_mismatch / discarded_void / deferred_frozen / deferred_currency / deferred_recovering / deferred_lock_read / deferred_ledger / deferred_bag_full / not_here | 结算到达的结论，按四条应用路径分：在线冻结匹配 / 没有冻结按锁 / 进场恢复 / rescue。already_applied 含「本实例已销账的局被过期读带回来」。deferred_currency 持续出现 = 该玩家金币入账一直被拒、开不了下一局，要 GM 处置 |
| scene | `game_scene_battle_acks_total` | Counter | `trigger`=apply / persisted / reaper / login / discard，`result`=released / not_ours / deferred / error | 销账（`ACK` 脚本）：released = 删到了记录或锁；not_ours = 都不是本局；deferred = 还没落盘（压一次存盘）；error = 脚本失败（账本条目保留，之后重试） |
| scene | `game_scene_battle_items_total`、`game_scene_battle_ledger_evictions_total`、`game_scene_battle_pending_corrupt_total`、`game_scene_battle_exp_ignored_total`、`game_scene_battle_duel_fee_consumed_total`（结算已应用后残留的生死状待退银两按已消耗清掉，健康时恒 0） | Counter | 第一个 `kind`=consume_clamped / consume_rejected / drop_overflow / drop_lost / consume_config_missing / drop_config_missing / consume_clamped_unfrozen；其余无标签 | 结算道具的异常路径（消耗按持有夹紧 / 非战斗道具拒扣 / 掉落改投临时格 / 两处都放不下丢失 / 本节点查不到的消耗、掉落配置，整笔延后等热更 / 冻结放开之后才到、已经不够扣）；账本满 64 淘汰最旧项；待结算记录里的坏字段；结算里的经验（两版都没有经验系统，只记日志）。drop_lost、ledger_evictions、pending_corrupt 非 0 要告警 |
| scene | `game_scene_battle_gate_rejects_total` | Counter | `gate`=enter_scene / skill / attribute / pet / bag_sort / asset / move / default / zone_travel / equipment / mystery_merchant / season / trial_journal / spirit_shop / rewarded_ad / travel_pass / jianghu | 回合制战斗在途闸挡掉的操作（§4.23），每条被拒的请求恰好计一次、只计在自己的闸上：63 / 84（施法者与目标）/ 属性六写 / 宝宝六写 / 192 / 资产通道 debit·credit / 移动上行 / 缺省 REJECT / 226（zone_travel，批次 5.4：只在同步段计，`SceneWorld.requestTravel`；在队检查或选目标回来时复查到战斗只回 3025 / 推 23 {3025}，分别计 `travel_requests{in_battle}` / `travel_resolves{in_battle}`，不计本指标）。定义在 `SceneMetrics`（各服务闸共用） |
| scene | `game_scene_inbox_consumer_enabled`、`game_scene_inbox_registry_broken` | Gauge | — | 本节点的收件箱消费开关 / 执行器自检是否失败，1 或 0 |
| scene | `game_scene_inbox_halted_player_domains`、`game_scene_inbox_ledger_invalid_players` | Gauge | 前者 `reason`=停用原因 | 此刻停用的「玩家 × 域」数 / 账本校验不过的人数；实例离开就归零 |
| scene | `game_scene_inbox_events_total`、`game_scene_inbox_deferral_starts_total`、`game_scene_inbox_leave_ack_total` | Counter | `event`=unknown_type / replay_mismatch / ack_anomaly / battle_duplicate_request / stale_owner；`reason`=延后原因；`result`=sent / not_sent / not_durable / fetch_inflight / ack_inflight / delivered_undecided | 收件箱消费端的异常事件；延后原因变成这一种的次数（同一原因连续延后只计一次）；离开本节点时补发确认的结局 |
| scene | `game_scene_mail_outbox_stuck_total` | Counter | `reason`=no_sender / sign_failed / signature_rejected / mail_rejected | 待寄邮件寄不出去、重试也不会自己好的失败次数；邮箱满、邮件服务不可达、结果未知不计 |
| battle | `game_battle_rooms` | Gauge | — | 本节点的房间数（房间表 hooks 维护的原子量） |
| battle | `game_battle_room_creates_total` | Counter | `result`=ok / idempotent / invalid / fingerprint_reject / engine_reject / ticket_failed / not_allocatable | 建房结局，每次 createBattle 恰好计一次：新建 / 幂等命中 / 1005 / enforce 指纹不符 1006 / 引擎拒绝 1002 / 预签失败 1003 / 节点级拒绝（准入闸、在途超限，由控制面计） |
| battle | `game_battle_room_ends_total` | Counter | `reason`=finished / deadline / destroyed / aborted / outcome_abandoned | 房间结局，每间房移除时恰好计一次：分出胜负 / 整场期限强制平局 / DestroyBattle / 停机或权威作废 / 终局 30 小时问不出决定、本地放弃（非 0 要告警） |
| battle | `game_battle_sql_outcome_stuck_rooms` | Gauge | — | 终局提交 6 小时仍没有结论的房间数（battle-node-spec §4.6.1）；非 0 时节点排不空，要人工处理 |
| battle | `game_battle_settlement_source_failures_total` | Counter | `kind`=invalid | 结算原件超过 960 KiB、没法提交的局数（正常恒为 0） |
| battle | `game_battle_fingerprint_mismatch_total` | Counter | `mode`=warn / enforce | 战斗配表指纹不一致（warn 放行、enforce 拒绝；基线日志 battle_table_fingerprint_mismatch / reject） |
| battle | `game_battle_rounds_total` | Counter | `trigger`=timer / all_ready / auto_flip | 回合结算的触发方式：窗口到期 / 149 使全员就绪（含全自动房间里的合法提交）/ 162 开自动造成翻转 |
| battle | `game_battle_round_resolve_seconds` | Timer | — | 逻辑线程上一次「结算 + 广播」的耗时（桶 0.1ms～1s） |
| battle | `game_battle_direct_connections` | Gauge | — | 直连数（含未握手） |
| battle | `game_battle_handshakes_total` | Counter | `result`=ok / repeat / ticket_hmac_mismatch / ticket_payload_parse_failed / empty_identity / node_mismatch / instance_mismatch / expired / role_invalid / ticket_not_in_roster | 握手结局，每个握手包恰好计一次；repeat = 已验证的连接再握手（回旧 battle_id）；其余取值即基线采样日志的 reason |
| battle | `game_battle_client_requests_total` | Counter | `method`=SubmitBattleAction / GetBattleState / SetAutoBattle / StopWatchBattle / SurrenderBattle / UpdateBattlePrep / SendBattlePing / other，`result`=ok / business_error / oversized / rate_limited / not_allowed / killed / bad_body | 已验证直连上的每条 `ClientRequest` 恰好计一次：应答无错误码 / 应答体带业务 tip / 信封 1010 / 信封 1008 / 白名单外信封 1005 / 热关停信封 1003 / 体解析失败信封 1005（1010、1008、1005 同时计非法包） |
| battle | `game_battle_client_heartbeat_total` | Counter | `result`=tracked / answered / before_verify / excess / deferred / idle_closed | 直连应用层心跳与读空闲的结局（与 gate 同口径）：开始跟踪 / 已应答 / 握手前发心跳 / 一个窗口超过 3 条 / 本端线程迟到、推迟判定 / 30 s 无完整入站帧断开 |
| battle | `game_battle_websocket_handshakes_total`、`game_battle_websocket_protocol_closed_total` | Counter | 前者 `result`=accepted / rejected | 直连端口上的 WebSocket 升级握手；协议违规关闭 |
| battle | `game_battle_invalid_frames_total` | Counter | `reason`=invalid_length / checksum / invalid_name_len / unknown_type / parse | 解码层非法帧（随即断开，不回包；同 gate） |
| battle | `game_battle_disconnects_total` | Counter | `reason`=handshake_timeout / handshake_rejected / request_before_verify / illegal_packets / write_buffer_full / invalid_frame / at_capacity / replaced / battle_closed / client_idle / shutdown | 服务端主动断开的直连，每条连接至多计一次；replaced = 同一玩家的新直连顶替旧连接，battle_closed = 房间收尾 / 作废 / 退出观战 / 清退观众的优雅关闭 |
| battle | `game_battle_pushes_total` | Counter | `category`=lobby / battle_frame，`route`=direct / via_gate / dropped，`message`=NotifyBattleAssigned / NotifyBattleStart / NotifyTurnResult / NotifyBattleEnd / NotifySpectateState / NotifySpectateTurnResult / NotifySpectateEnd / NotifySurrenderVote / NotifyBattlePrepUpdate / NotifyBattlePing | 房间推送的出口，每个收件人每条消息恰好计一次：大厅公告走直连或经 gate 回落，战斗帧走直连或丢弃（基线 battle_frame_dropped_no_direct） |
| battle | `game_battle_lobby_push_outcomes_total` | Counter | `outcome`=sent / offline / gate_unreachable / error | 大厅公告经 gate 回落（`PlayerPushes.pushAllToPlayer`）的结局；error = Redis 故障、在线目录条目损坏等 |
| battle | `game_battle_tickets_total` | Counter | `path`=create / observer / reissue，`result`=ok / failed | 签票：建房预签 / 观众（含幂等重签）/ 补签 |
| battle | `game_battle_observer_reclaimed_total` | Counter | `reason`=attach_timeout / reconnect_timeout | 收回的观众席：登记后 30 s 没连上 / 断开后 30 s 没重连 |
| battle | `game_battle_spectate_relay_frames_total` | Counter | `result`=ok / failed | 观战中继帧发布到 Redis 的结局 |
| battle | `game_battle_scene_events_total` | Counter | `kind`=confirm / settlement，`result`=sent / rerouted / not_here / skipped / error | battle → scene 的确认事件与结算。确认每次必有一个计数结局——发往快照路由的实例计 sent，实例不符回落到定位器、发往玩家现在的实例计 rerouted，定位不到不发计 skipped；应答是 NOT_HERE 另计 not_here，传输失败 / 回调里的意外另计 error。结算 `result=sent` 表示房间把这份结算交给了发件箱（落库、投递、重投的结局看下面三行），dev 房间的结算计 skipped |
| battle | `game_battle_results_total` | Counter | `channel`=plain / activity，`result`=sent / error | 对局结果事件（只在真打完的局发），每次发布恰好计一次。批次 6.4 起发布端口是 Kafka 实现：sent = Kafka 已确认，error = 没能确认（完整字节已写进兜底日志 `game.battle.result.fallback`）。批次 6.3 起活动局的首发与每次重发计 `channel=activity`，plain 只统计普通局 |
| battle | `game_battle_result_events_total` | Counter | `result`=sent / fallback / not_verified | 对局结果事件在 Kafka 传输上的结局（批次 6.4，§4.22），每次发布恰好计一次、不分通道：sent 与上一行的 sent 相等，上一行的 error = fallback + not_verified。fallback = 队列满 / 发送失败 / 投递失败 / 停机没发完；not_verified = topic 还没核对通过（Kafka 不可达、分区契约不符）——持续增长说明一直没接上，评分不更新，要告警 |
| battle | `game_battle_settlement_outbox_total` | Counter | `event`=stored / not_durable / delivered / resend / skip_no_target / superseded / acked / exhausted / exhausted_offline / expired / probe_error / locate_error / serialize_failed / already_settled / fields_overflow（15 个，全部预建） | 结算发件箱（批次 6.3，§4.23）：stored 只在落库脚本真的写入时计；落库时这一局已销账（墓碑在）计 already_settled，两者互斥；delivered 是发出次数（首投 + 每次重投），首投数 = delivered − resend；acked = 探测到记录已不在（scene 已销账）；superseded = 玩家离线且锁已属于别的局；exhausted（有目标仍重投用尽）对 exhausted_offline（玩家离线的常态）；expired = 条目一直探测 / 定位出错、超过 10 min 摘除；fields_overflow = 落库后该玩家的待结算字段数超过 16（记录在堆积）。not_durable、exhausted、expired、fields_overflow 非 0 要告警 |
| battle | `game_battle_settlement_outbox_entries` | Gauge | — | 结算发件箱里登记的条目数（发件箱线程推绝对值） |
| battle | `game_battle_settlement_delivery_total` | Counter | `result`=applied / already_applied / discarded / deferred / not_here / overloaded / transport_error | 一次结算投递的应答；只计数、不改发件箱状态（销账以 scene 落盘为准） |
| battle | `game_battle_activity_result_outbox_total` | Counter | `event`=stored / not_durable / resend / acked / exhausted / expired / probe_error / serialize_failed | 活动结果持久通道（§4.23）；消费方两版都还没有，线上不可达 |
| battle | `game_battle_dev_gather_total` | Counter | `mode`=prepare_only / create / unknown，`result`=ok / prepare_failed / create_failed / forbidden / rejected | dev / test 管理接口 `dev/gather` 的结局（§4.22）：unknown = 解析请求体之前就被拒；forbidden = 运行模式不是 dev / test；rejected = 请求体非法或节点没在运行 |
| battle | `game_battle_pve_llm_requests_total`、`game_battle_pve_llm_inflight`、`game_battle_pve_llm_circuit_open` | Counter / Gauge | 前者 `result`=applied / stale / timeout / transport_error / parse_error / rate_limited / circuit_open / concurrency_full | PvE 慢脑请求的结局、在途数、熔断是否打开（1 = 怪物只用本地 AI）；缺省不开，恒 0 |
| battle | `game_battle_rpc_seconds` | Timer | `method`=createBattle / queryBattleCreation / destroyBattle / issueBattleTicket / addObserver / queryObserver / removeObserver / attachRelayGate / promoteSpectateBroadcast，`result`=ok / business_error / not_allocatable / error | 控制面提供方从收到到 future 完成的耗时（含逻辑线程排队，桶 1ms～1s）；error = 投递被拒、在途超限、处理中抛异常（future 异常完成） |
| battle | `game_battle_logic_pending_tasks` | Gauge | — | 逻辑线程（兼直连 I/O）的任务队列长度 |
| battle | `game_battle_admission_phase` | Gauge | — | 建房准入闸阶段：0 not_started / 1 open / 2 closed（本机切片据它等就绪） |
| battle | `game_battle_lease_lost_total` | Counter | — | 节点号租约丢失（关闸、停发布、不作废房间，§6） |
| match | `game_match_requests_seconds` | Timer | `method`=MatchService 的方法名 / unknown，`result`=ok / failed / overloaded / bad_request / unsupported / error | 每个客户端请求从受理到应答的耗时与结局（含工作队列排队；批次 6.4，§4.24；本行起 match 的常见标签组合都在启动时预建为 0）：ok = 处理器回了应答体（含 in-band 的业务拒绝与 in-band 16004）；failed = 处理器回了信封（148 / 153 的依赖故障，6.5 起还有 164 读索引失败）；overloaded = 工作池满或排队超预算（6.5 起 163 是在途已满或轮到执行时预算已用完）；bad_request = 请求体解析失败；unsupported = 不认识的号（`method`=unknown）；error = 处理器抛了未分类的异常。业务上的细分看下面各功能自己的计数 |
| match | `game_match_join_queue_total` | Counter | `mode`=`MatchMode` 枚举名 / unknown，`outcome`=ok / in_battle / already_queued / mode_not_open / no_team_size / not_in_scene / internal / overloaded | 排队 157 的出口（同基线 match_join_queue_total；overloaded 是 Java 新增，工作池过载时记 `mode`=unknown）。发号租约丢失时派发层的拒收计 internal |
| match | `game_match_queue_depth`、`game_match_starved_anchor_wait_seconds` | Gauge | `mode`，`config`=0 / Dungeon 表里的副本号 / other | 队列长度；本轮凑不到候选的锚点里等得最久的秒数（0 = 没有，持续上升 = 有人在饿）。只有持有凑单锁的实例写实值，抢不到锁的实例把自己那份置 0，看板按实例求和；凑单暂停的轮次不动它（暂停期间最后一次的读数会滞留） |
| match | `game_match_wait_seconds`、`game_match_group_rating_spread` | 分布（固定桶） | `mode` | 成组时锚点已等的秒数（桶 1 / 2 / 5 / 10 / 20 / 30 / 45 / 60 / 120 / 300）；评分模式成组时组内最高分与最低分之差，单位评分点（桶 25 / 50 / 100 / 200 / 300 / 500 / 800 / 1000 / 1600；基线最前面的 0 桶去掉了，Micrometer 不接受 ≤ 0 的桶边界） |
| match | `game_match_matcher_rounds_total` | Counter | `result`=ok / paused_no_battle / paused_no_lease / paused_saturated / error | 凑单每轮的结局：三种暂停都在抢锁之前判（battle 目录没有可分配的条目或读失败 / 发号租约无效 / 开局许可已满），队列原样保留；error = 注册集读失败、本轮有队列因故障提前结束或整轮抛了意外异常。paused_* 持续增长 = 这段时间排队的人都成不了局（进程日志每 10 s 告警一次） |
| match | `game_match_requeued_total`、`game_match_queue_dropped_total`、`game_match_queue_anomalies_total` | Counter | 依次 `reason`=gather_offender / gather_no_offender；invalid / in_battle / offline；missing_score / repick_exhausted | 开局失败后回队首的人数（有肇事者时的幸存者 / 无肇事者时的全员）；凑单剔出队列的成员数（票据无效 / 排队期间进了别的战斗 / 已登出，存储确认摘掉了才计；凑不满队列的残项清理也计 invalid）；队列数据异常（评分镜像缺分 / 弹组被拒后的重挑次数用完），长期非 0 要排查 |
| match | `game_match_gathers_total`、`game_match_gather_seconds` | Counter / Timer | `mode`，`outcome`=success / internal / overloaded / no_battle_node / no_location / prepare_failed / fingerprint_mismatch / index_failed / not_allocatable / create_rejected / create_not_sent / create_failed / create_failed_room_alive | 开局管线的结局与耗时（从启动到结束，失败的含补偿；同基线 match_gather_total，overloaded / create_rejected / create_not_sent 是 Java 新增）。no_location / prepare_failed / fingerprint_mismatch 有肇事者，其余没有。create_failed_room_alive = 建房结局不明且销毁也失败，全员冻结到备战期限（最坏的一支，出现就要排查）；create_not_sent 成串出现 = 有 battle 节点刚死、目录条目还没过期 |
| match | `game_match_gathers_inflight`、`game_match_battle_nodes` | Gauge | 前者无标签；后者 `state`=accepting / not_accepting | 在途的开局数（上限 `gather-max-inflight`，不含过载收尾的）；battle 节点目录概况（凑单每轮刷新，读失败时两个数都清零）。accepting 为 0 时凑单暂停 |
| match | `game_match_gather_zone_mix_total`、`game_match_table_fingerprint_mismatches_total` | Counter | 前者 `mode`、`mix`=single / cross；后者 `fp_mode`=warn / enforce | 一局的成员同区还是跨区；成员之间战斗配表指纹不一致的组数（任何非 0 都说明有 scene 节点跑着不同版本的战斗表） |
| match | `game_match_battle_ticket_reissues_total` | Counter | `result`=ok / rejected / not_found / no_session / internal / rpc_error / rpc_timeout / instance_changed | 补签 179 的出口：rejected = battle 核对名单后拒签（含它回的「房间不存在」）；not_found = 没有落点记录（1005）；instance_changed = 判死的三条证据都成立（1005）；rpc_timeout（超时、剩余预算不够拨号）与 rpc_error（其余没调通）回 1003；工作池过载不计 |
| match | `game_match_challenges_total` | Counter | `stage`=invite / respond；`result`：invite 取 ok / internal / self / self_busy / target_busy / target_offline / pending / push_failed / overloaded，respond 取 internal / expired / not_target / declined / challenger_busy / responder_busy / accepted / overloaded | 切磋 152 / 151 的各出口（同基线，overloaded 是 Java 新增） |
| match | `game_match_pushes_total` | Counter | `kind`=156 / 154，`outcome`=sent / offline / gate_unreachable / error | 切磋推送的结局（至多一次，sent 不代表客户端收到）；error = 推送的 stage 异常完成（Redis 故障、在线目录条目损坏） |
| match | `game_match_activity_battles_total` | Counter | `kind`=guild_trial / none / unknown，`result`=started / invalid / offline / in_battle / not_ready / internal / gather_ok / gather_failed | 帮会活动开战：每个请求恰好一个同步出口（前六个），started 之后异步开局的终态另计 gather_ok / gather_failed |
| match | `game_match_team_calls_total` | Counter | `method`=checkTeamMatch / createTeamTickets / runTeamGather；`result`：check 取 ok / dungeon_not_open / size_exceeded / member_offline / member_in_battle / member_not_ready / internal / overloaded，create 取 created / failed / expired / overloaded / error，gather 取 gather_ok / gather_failed | 整队开战端口各方法的结果（game-team 一侧的终态见 `game_team_matches_total`）。expired = 这次建票没有执行、什么都没写（到达时预算已过期、租约无效、参数不合法） |
| match | `game_match_rating_updates_total`、`game_match_rating_round_cap_draws_total` | Counter | 前者 `mode`、`outcome`=applied / duplicate / ignored / error / decode_error / rejected；后者 `mode` | 一条对局结果的入账结局（没有基线的 partial：一局一笔事务）；因回合打满被改按平局结算的计分局数。ignored = 不计分的局（PVE、切磋、活动局的每次重发）；error = 一次入账尝试失败，可恢复故障每次重试都计，本身不代表丢数据；**decode_error（解不出，`mode`=unknown）与 rejected（被数据库判为数据错误）是仅有的两种「一条结果被永久丢弃」，任何增量都该告警** |
| match | `game_match_rating_consumer_paused`、`game_match_lease_lost` | Gauge | — | 评分消费者因可恢复的库故障暂停中（1 = 暂停：评分整体停更，排队照常；持续为 1 要告警）；发号租约是否已真正丢失（1 = 不会自愈，开局类入口与排队一律拒，要重启进程） |
| match | `game_match_admin_requests_total` | Counter | `op`=rating / activity_battle / other，`status`=HTTP 状态码 | 管理端口 `/admin/**` 的调用（含鉴权失败），dev 管理口的审计计数 |
| match | `game_match_watch_battle_total` | Counter | `outcome`=ok / internal / queued / in_battle / already_watching / offline / no_battle / not_found / rejected / overloaded | 观战 163 的出口（批次 6.5，§4.24.1；同基线 watch_battle_total，overloaded 是 Java 新增；本行起六行的全部标签组合同样在启动时预建为 0）：进了处理流程的请求恰好记一个。internal = 16004（身份缺失、依赖故障、流程内剩余预算不够发下一跳）与未预期异常；overloaded = 在途已满或轮到执行时预算已用完（没进流程）；queued = 16014 的三个出口（入口持票、抢标记时发现有票、登记后复查命中票据或战斗锁）；already_watching **只计 16016**（基线把入口处收拾旧标记也算进去）；not_found / rejected 是 16018 的两种文案（「不存在或已结束」/「当前无法观战」）。请求体解析失败不计（只进 `game_match_requests_seconds{result="bad_request"}`） |
| match | `game_match_list_watchable_total` | Counter | `result`=ok / error / overloaded | 可观战列表 164 的出口：ok = 回了列表（含空列表与批读落点失败后变短的列表）；error = 读索引失败或未预期异常（信封 1003）；overloaded = 工作池满或排队超预算（信封 1003）。请求体解析失败不计 |
| match | `game_match_spectate_evictions_total` | Counter | `reason`=enter_gather / rewatch / concurrent_queue，`result`=removed / no_record / invalid_mark / read_failed / rpc_failed | 清退观众的结局，每处理一条观战标记记一个（基线只有日志）：enter_gather = 开局前清退；rewatch = 163 入口收拾旧标记（换场 / 随机 / 脏标记；显式重看同一场只删标记、不计）；concurrent_queue = 163 的自我清退（登记后复查命中，或重看同一场时抢标记发现已有票据），在异步 RemoveObserver 的结局回来时才记。removed = RemoveObserver 调通（battle 幂等，房间里没有这名观众也算）；no_record = 没有落点或直拨判死；invalid_mark = 标记值解析不了；read_failed = 读落点失败或损坏（不发 RPC）；rpc_failed = 没送达或结局不明（开局清退时标记照删） |
| match | `game_match_watchable_index_evictions_total`、`game_match_watchable_anomalies_total` | Counter | 前者 `reason`=room_missing / dead_node / stale / missing_record / invalid_member / sweep；后者 `reason`=corrupt_record / record_read_failed / publish_failed / mark_read_failed | 从可观战索引里摘掉的成员数：163 的同步剔除（room_missing / dead_node / missing_record / invalid_member）只在存储回报真的摘了时计，164 的异步剔除（invalid_member / stale / missing_record）按发出的条数计，sweep 按清扫脚本返回的条数计。观战数据异常：corrupt_record = 163 / 164 读到损坏的落点（跳过、不剔除）；record_read_failed = 164 批读落点失败；publish_failed = 开局后登记索引失败（抛异常，或落点不在 / 已不是这一次的 attempt）；mark_read_failed = 开局清退读全员标记失败（整次跳过清退）。长期非 0 要排查 |
| match | `game_match_observer_rpc_total` | Counter | `method`=add / remove，`result`=replied / dead / not_delivered / unknown | 发给 battle 的观众 RPC（`addObserver` / `removeObserver`）的结局，每次调用一个，异步的自我清退记在 remove：replied = 调通了（含 battle 的业务拒绝）；dead = 判死的三条证据都成立；not_delivered = 请求确定没送达但判不了死（含硬截止已到、超时 ≤ 0 时不发调用）；unknown = 超时、连上之后断开、对端回了传输层错误 |
| match | `game_match_watch_unproven_close_total`、`game_match_watch_requests_purged_total` | Counter | 前者 `reason`=formation_ended / instance_replaced；后者无标签 | 全球观战原件拿不到取消证明、因原实例已不在而关闭（实例崩溃时涨一波，平时持续增长要查 battle 为什么回不了 Remove）；观战请求历史按 7 天保留期删掉的行数 |
| match | `game_match_watchable_battles`、`game_match_spectate_inflight` | Gauge | — | 可观战索引的成员数（清扫每轮采样一次 ZCARD，全服模式改在 SQL 里数最近开打的一万场，含已结束不足 360 s 的场次；第一轮在一个间隔之后，所以启动后头 10 s 读数为 0，采样失败时停在上一次的读数。**每个实例各自采样同一把全服 ZSET，多实例时看板与告警取 max、不能求和**）；在途的 163 数（上限 `spectate.max-inflight`；每实例的真实值，求和才有意义） |
| match | `executor_*{name="match-worker"}`、`{name="match-db"}`、`{name="match-push"}` | Micrometer 标准线程池指标 | — | 请求工作池（队列满见 `game_match_requests_seconds{result="overloaded"}`）/ 读评分的池 / 推送回调执行器 |

### 2026-10-17 附件与交易实际到账、SQL 证明及归属围栏续批

本批保持 `PlayerStore` 的玩家行围栏与 `player_state` 资产、位图及托管回执为唯一 SQL 提交点，不建立第二条资产应用源，也不把存档内账本称为永久独立收据表。玩家写库与独立账本读取复用 `StrongTiDbConnectionPolicy`：生产必须使用 TiDB strict/leader 强读，每条物理连接安装策略，借出的证明连接再次复核；旧 MySQL 只允许明确 dev/test。

`PlayerSqlAuthorityAutoConfiguration` 独立于 Mapper 自动装配，`game-data` 手动创建 `PlayerStore`、邮件/交易/帮会排除原 Mapper 自动配置时仍经过同一连接策略。`game.player-store.require-tidb` 默认 `true`，明确 `game.run-mode=dev/test` 才允许关闭；现有本地 YAML 的旧 `3306` URL 必须由部署显式切到同一 TiDB 权威库，否则启动拒绝，不能把旧 MySQL 仍可连接当作全球强一致已切换。连接获取、强读会话两次核对、最终数据查询共享单调截止时刻，超预算不得出具终态证明。

验收使用真实 `SceneWorld`、`AssetOpService`、异步 `StoragePlayerRepository` 与 Spring 事务 `PlayerStore`，由实际邮件、交易工作器投递并读取 SQL 后推进终态，禁止注入资产位图或业务成功状态。覆盖提交后回复丢失、换主后旧 epoch 拒写、原操作重投、同 epoch 重建实例继承在途存盘的并发顺序。仅注入配置、号源、传输故障与调度，不伪造到账；真实跨区网络和容量另验。本批不修改客户端可见契约。

实现补齐两个实际接缝：同 epoch 重建玩家实例时承接旧实例的唯一在途写槽，旧回调只更新同 epoch 当前实例的持久化基准，失败后按最新脏状态重写；交易信用腿以完整原实例里的 GUID 为身份，兼容旧选择字段的交叉校验，不能要求正式 `transfer` 已清除的扣出选择字段。宝宝重复检测也按完整实例的 GUID 进行。

2026-10-17 的隔离输入 `build/asset-arrival-20261017/source-inputs-tidb-04.json`（SHA256 `901B54E48EB47EB296C0CF1AC31B7D0147D829E5F006835180A6C71793CEDF0C`，2371 文件事后复核无漂移），在 JDK 21.0.12.1、真实 TiDB 8.0.11-TiDB-v8.5.2 上执行 `mvn -o -B -ntp -T1 -Passet-arrival-chain -pl game-scene -am -Dtest=AssetArrivalTiDbTest -Dsurefire.failIfNoSpecifiedTests=false -DforkCount=0 test`：4 例、0 失败/错误/跳过，4 个随机库均正常清理，复查残留 0。邮件实际增加 500 货币与 2 个道具；寄售保留原 GUID/未知扩展字段并完成买卖双侧到账，SQL 后丢回复、换主和业务对象重建不重复应用；延迟真实存储任务验证同 epoch 重建期间新增 20 资产最终与先前 10 同存，余额 130；follower 会话不得出具证明。证据见 `evidence-tidb-04/summary.json`、JUnit XML 与清理记录。因本机资源限制使用同 JVM 运行，**不称作进程重启测试**；网络入口/定位使用测试端口，未覆盖真实 Dubbo、Redis 目录和跨区域网络。

身份补批 B 沿用现有 `AssetOpReceiptState` 字段，不变更 proto 或建立新表：所有流的应用、拒绝及中止占位与资产/位图同存请求摘要和关联号；ACK 只清 `snapshot_proto`，保留摘要，空快照明确表示仅身份。1024 窗口内摘要与位图一起剪枝，新纪元一起重置；滑出窗口仍是 UNKNOWN，不能称为全历史永久收据。快照总预算独立于有界摘要，副作用前按本次滑窗/换纪元后的预期状态核对，避免满额时阻止可释放旧条目的操作。

Java 内部请求指纹继续使用去除整个 `auth` 后确定性 protobuf 的 SHA-256，应用和中止沿用同一指纹，重签时间不影响身份；流的调用方白名单在查账之前校验（guild=1/2，trade=3/4，mail=5）。两版内部格式及数据库不混用，不拿 Java 指纹对拍 Go/C++ 规范串。在线重投、邮件/交易/帮会的 SQL 终结、交易 ACK 均须匹配原 digest/correlation。旧存档中缺摘要的已见 seq 保留原位图，只对该操作返回 UNKNOWN/待核对，禁止根据来包回填身份或重新应用；上线前应排空旧未决，无法排空的存量按原业务记录受控核对，不能用关闭验证继续结算。旧版本 ACK 会删除摘要，混部窗口须先升级读取与结算方并暂停发起/释放，再统一切 scene；旧写者退出后恢复，回滚也须先停新操作并核对未决，不能假定旧实例保留新语义。

B 补批隔离输入 `source-inputs-tidb-B-02.json`（SHA256 `BE8B9E8931204A3FBF0DA50579AF4381CD47A5A13D4D7C89C429C2607609A49E`）的 2371 文件与源码、快照两侧事后核对均无漂移。默认构建 `default-B-04.log` 的 16 模块 `verify` 成功，实际执行 13 套、255 例，0 失败/错误、4 个既有 H2 条件分支跳过；旧 A 的 4 例 XML 已从默认统计剔除并保留于明确的过期报告目录。普通 scene JAR 未混入集成测试和邮件/交易模块依赖。默认回归覆盖五流各 1025 条纯身份的窗口滑动、摘要/关联号冲突、legacy 未决、ACK 释放快照及同 epoch 旧回调成功/失败和不同 epoch 隔离。

最终真实库命令 `mvn -o -B -ntp -T1 -Passet-arrival-chain -pl game-scene,game-guild -am -Dtest=AssetArrivalTiDbTest,MailStoreTiDbTest,AssetOpSqlProofTiDbTest -Dsurefire.failIfNoSpecifiedTests=false -DforkCount=0 test` 在同一 TiDB 8.5.2 上 16 模块成功：4 个 scene 实际到账场景、10 个既有 SQL 证明与 Redis 通知用例，共 14 例、0 失败/错误/跳过。Redis 使用本机已有 16379 端口及随机测试命名空间，所有随机 SQL 库事后残留 0，未清空共享 Redis。首轮驱动发现与缺少 Redis 地址的夹具失败日志保留，显式加载既有 JDBC 驱动并指定现有 Redis 后完整重跑，未跳过断言。证据在 `build/asset-arrival-20261017/evidence-tidb-B-02/`；该同 JVM 验证不代表完整进程重启、真实跨区域网络或两千万在线容量已验证。

未覆盖（后续）：Dubbo 与 Redisson 自带指标未接入；scene 的进场加载（成功 / 失败 / 耗时）未单独计，进场失败目前只有 WARN 日志。

### 2026-10-18 维护夺权的预算与迟到写补验

> 2026-12-25：本节原来还有一条「恢复专用夺权」（维护人员给出独立审核过的旧纪元与账号修订上界，逐个玩家抬过去），已删除：没有入口能调它，C++/Go 仓同一套工具 2026-10-30 作废。整库退回某一刻的做法见 [数据库整体恢复手册](../ops/database-restore-runbook.md)，删除原因见其 §5。下面的测试数字是当时的运行记录。

实施状态：维护预算、多人回档调用点与 `PlayerStore` 事务已完成。当时完整 H2 回归为 OwnershipFence 17、RollbackJob 22、ZoneRollback 10，共 49 例、0 失败/错误/跳过；2328 个源码/契约/构建及配置输入前后复核 0 漂移。覆盖缺上界、范围、精确租约、外事务与恢复锁超时。真实 TiDB 对这三套再加 RollbackWriter 18 与实际资产到账/迟到 ACK 5，共 72 个唯一用例均取得通过证据，具体执行边界见下段与本轮 `PARITY.md`，不称一轮从未失败。

真实库首轮 `evidence-tidb-01` 的 72 例中 71 通过、1 失败、0 错误/跳过。Windows 系统事件证实执行期间因 System Idle 休眠约 16 小时，恢复后唯一 ZoneRollback 方法的启动事务报 TiDB schema lease 过期，等待作业终结超时；原始日志、XML、退出码 1 与电源/时间事件完整保留。主线强 SQL 健康复核后，不修改源码、断言或电源设置，仅在 `evidence-tidb-02` 精确复验该方法，10 reactor 成功、原生退出码 0、1 例且名称精确匹配、0 失败/错误/跳过。按唯一用例合并为 72 项通过覆盖；两轮间与各轮前后 2328 输入均 0 漂移。首轮 74 个、复验 1 个随机库均清理，本例关闭夹具实际 SQL 复核残留 0。证据汇总 `build/ownership-recovery-20261018/final-proof.json`；场景验证为同 JVM 换主与业务对象重建，未验证整 JVM/进程重启、真实跨区域网络或目标容量。

Java 全部 zone 共用独立的 `player` / `player_state` 权威 SQL 库，归属始终由 SQL 判定；不建立 Go/C++ 的 Redis 父屏障补种协议，也没有 `db_first` / Redis 权威路由切换。纪元是库里的自增计数，随库一起退：整库恢复之后会再发出 T 之后用过的号，靠「全部进程停掉、换新实例」保证没有旧写者拿着同一个号（恢复手册 §1）。正常业务快照回档只还业务数据，纪元照常自增，目录、合同、幂等收据不随业务快照回退。

运维夺权的 `wait` 同时约束每次 SQL 尝试与重试退避：每次尝试交给 `PlayerStore.claimOwnership(player, remaining)` 自己的带时限事务，不再套外层事务。取连接或行锁等待后预算已过时，提交前复核必须回滚；预算过期后不发起新的尝试。尚未观察到 owner 的 SQL 超时返回既有 `Claim.Failed`（固定原因「运维夺权超时」），已观察到持有者后等不到释放仍返回 `Claim.Busy`。期限之前已经开始的提交仍可能在期限后才收到结果，沿用存储层既有约定，不把已提交的成功强行改判超时。

故障补验从正式存储与资产入口观察结果：历史 SQL 原字节及完整实例未知字段保持；旧 ACK 存盘延迟到换主之后必须被拒，新 owner 只按原 digest/correlation 裁剪扣出快照，身份与位图保留。测试仍使用独立随机库和有限等待，不覆盖真实跨区域网络或容量；运行结果另附本轮 `PARITY.md` 记录。

### 7. 最终 SAVE 的 SQL 持久接管（2026-10-19 实现候选，尚未运行验收）

最终退出先在逻辑线程建立不可撤销的 `(player_id, owner_epoch)` 墓碑，冻结唯一 `PlayerSave`，取消同代在途进场；回调在提交实例前仍核原 PendingEnter 对象身份与墓碑。普通同代在线重建保留；开始最终退出后同代不再复活。SQL 加载在 player 行锁事务内检查未释放且无 PENDING，并用无 payload 的 OPEN 行绑定原 scene instance；OPEN 不阻塞正常租约超时后的新 epoch，从已确认 SQL 恢复的既有可用性语义不变。

TX1 `registerFinalSave` 在 player → intent 锁序下登记原 epoch、固定序号 1/协议版本 1、来源、完整标量、原 protobuf bytes 与版本化 SHA-256；它独立 COMMIT，不触碰 player_state，因此 player_state 点锁时仍可取得持久接管凭据。来源不属于内容摘要，但独立不可变等值认重。SQL 应答不明用原 key/source/原 bytes 重投，不改绑新 epoch。登记失败时保留冻结快照，拒绝同代玩法，不回成功；停服截止仍未确认则明确 unclean。登记前强杀只能从最近确认的 SQL 快照按 TTL 恢复，不承诺尚未确认的 RAM 零丢。

TX2 `completeFinalSave` 使用同一 player → intent → player_state 锁序，核原 epoch、完整摘要和原 bytes，原子写 player 标量及 player_state、saved_epoch、释放标志与 APPLIED，并把待办行里的存档字节清空（2026-12-25）：内容已在 player_state，收据只留标量与摘要；认重只比摘要，角色交易核对排空时拿 player_state 的实际字节重算摘要。再留一份，每名玩家就多存一份存档，收据每次续期还要把整行重写一遍。不能把两阶段并入外层事务。新进程在已有有界存储池补偿 SQL PENDING；每轮最多 16 键、不读整批 blob，每节点最多一个应用/终态探测任务读大 payload。金丝雀区的场景节点只应用自己登记的（2026-12-25）：替不在了的节点接手、清过期收据是全服的后台工作，只由稳定轨道承担（主仓 `release-track-gray-canary.md` §2.5），新版本写坏了也只坏金丝雀区。game-data 同主仓 data_service，不出金丝雀副本，它的消费组、清理与作业不看轨道。单次 SQL 有 2 秒预算，登记尝试按 200ms 起指数退避至 30s 并抖动；已登记应用失败持久延后 5–6s，不依靠线程 sleep，不因次数或永久错误删除 PENDING。定时器只投递任务并支持关闭取消。停止时先最终冻结、等交出结局、等 TX1 凭据，再关存储池；未登记数与在途交出分别进入停机结果。

所有 claim（含 login/运维）、在线写、旧最终写、bare release 与 handoff 都先持有 player 锁并遵守 PENDING。claim 可以在同一事务先完整应用待办再增 epoch，无法应用就保守 Held。旧 void scene save 明确失败，避免旧调用将冲突/丢失吞掉。旧 Store 兼容最终写不接受已有 OPEN/PENDING/APPLIED 凭据，也不能覆盖已释放终态。当前 E 的 APPLIED 凭据保留；仅已有更大 SQL epoch 且超过七天的旧 OPEN/APPLIED 可有界回收，PENDING 永不 TTL/按次数清除。损坏摘要/未知版本/不可解析 bytes 隔离保留，不自动改写。

TX1 接管凭据不是资产到账证明。既有 AssetOpService 与 PersistedAssetLedgerReader 仍只依据 player_state 中同操作的 SQL 收据确认 durable=true；不读取 intent 当资产账本，不以最终 SAVE 的接受回调提前确认交易/邮件附件。TX2 COMMIT 之后才可能由既有 SQL 读口确认到账。

部署采用 M14：先扩表，再排空全部旧写者、旧 claim 者及运维入口，最后统一启新二进制。新旧 writer 不可混跑；旧代码不会认识 PENDING，不能靠默认关闭功能提供虚假兼容。独立 PlayerSqlAuthorityAutoConfiguration 在所有玩家权威进程（含 game-data 自建 Store）校验 M14 的完整投影/类型/可空性、PK与索引。该候选未构建、未单测/真 TiDB/进程故障验收，不代表本机或生产已切换。

补充 SQL 门禁：OPEN/PENDING/APPLIED 的合法状态按 ASCII 字节精确识别，大小写、尾空格、NULL 和未知状态均不能被 collation 宽松比较当成合法终态；未知与异 E 阻塞记录同样留存，并在同 player 锁下拦全部归属/写入入口，门禁只读 epoch 键。补偿扫描、认重、调度和清理使用同口径。配置号的 JDBC int API 保留 uint32 位模式，六个 Mapper 写入口在 SQL 内安全转正，两个玩家读取入口显式完整投影转回 signed int 位模式；digest 和 intent 的 SQL 原值仍按 uint32 正值核验。高位真实 SQL 回归需 MySQL/TiDB，H2 的 INT UNSIGNED 有符号模拟不冒充该证明。

最终结果投递独立于SQL义务计数：先登记逻辑投递义务，再移除已持久接管/已围栏的RAM义务；拒绝、回调异常或截止仍未执行均保留未送达结果计数。停机等待覆盖已接入逻辑队列的结果，并在存储池drain后采样该独立计数，SQL已登记也不能因此伪称clean；SQL凭据不撤销，不为投递失败重写payload。ACCEPTED只登记小凭据，TX2应用统一由SQL due列表驱动；TX1应答丢失后的短间隔重认不会绕过已持久化的next_attempt_at，APPLIED只通知既有终态。


### 本批实现与验收边界（准备于 2026-10-19T09:04:38.793141+00:00）

本批最终SAVE、运维导入围栏与InboxHooks组合接缝由root在已授权范围统一接手；准备时为工作树实现候选，待root逐文件核SHA后正规apply。源码落地与运行验收分别记录，不以当前资源不足冒完成或回退实现。

- 已有真实证据：Store两夹具类26/26、0skip（C682622E…）；旧续建前13模块成功产物已封存，整体该次仍保留scene夹具首停原件。
- 最近剩余6模块在1809448KiB可用内存门禁停止，native_started=false，未执行Java/Maven/clean（1119636B…）；不是业务测试再次失败，旧8份失败XML不得算本次结果。
- 后续待验：剩余6模块正常clean install、新CLI3方法/原13方法共16条、Hook组合5条、当前155条严格真TiDB，以及实际宿主旧实例复活/延迟ACK故障链。默认H2/条件skip、编译/枚举与历史通过都不能替代它们。
- M14仅完成正式schema/迁移入口源码候选；本批未执行部署或实际库迁移，未启动基础设施。TX1耐久接管凭据仍不表示逐项资产durable=true；资产确认只按player_state实际SQL回执。
- InboxHooks原有接口/外部实现与CLI新增代码保留；生产SceneNode尚未装配InboxService的既有边界独立登记，World/Hook组合测试不能冒真实Inbox端到端验收。

### 2026-10-19 root 正式工作树落地补记（未完成运行验收）

统一37路径已由root正规git apply，check/apply均0；逐37最终字节SHA与已审候选相同，未修改InboxHooks接口，保留并行CLI/收件箱源。实际应用原件为C++/Go仓 `build/verification/java-canonical-37-apply-20261019T090438788234Z/root-canonical-application.json`，SHA `F03743014BE227D961CAD7F37DCA29470A2BDA42B5A238614ECFB7CEAB1930D7`。当前是工作树已实现、验收未完成；没有提交、部署、启动服务或执行M14真实库迁移。

后续直接为当前Java完整源建立新快照（含并行新增代码），先生成含新Mapper公开准入规则的当前Store Jar，再按实际依赖编译受影响模块并运行CLI全16/Hook5和当前155真TiDB。旧JG2464、D136 Store Jar及其26通过/13模块成功仅绑定旧输入，不能冒当前World合并与新CLI已运行；不强制先重复旧快照六模块再重测新代码。最后验收真实宿主故障，任何编译/枚举/H2结果均不替代它。

## 全类型节点弹性与渐进发布需求（2026-10-23，仅文档）

负责人要求所有实际部署节点具备平滑停机／缩容、水平扩展与灰度／金丝雀发布能力，本次明确先不改代码。统一需求、语义、现状差距与验收清单保存在相邻 C++/Go 仓的 [节点生命周期与发布需求](../../../xuanming-server-mmo-cpp/docs/design/node-lifecycle-elasticity-release-20261023.md)，本版按自己的 Netty、Dubbo 和存储协议实现，同一目标不要求照抄内部实现。

当前 Java `0.1.0-SNAPSHOT` 尚未完成全类型验收：`GateNode.stop()` 关闭全部会话，`SceneNode.release()` 关闭链路并最终写回，`BattleNode.release()` 关闭准入并作废房间；Gate 的 deadline 排空标记不能证明零连接。跨节点疏散、正式 K8s 发布编排仍有待做项（`docs/porting/roadmap.md` 5.5、7.6），已有多副本、注册发现与幂等不等于已有稳定业务分组、版本兼容闸和金丝雀观察／中止闭环。

后续须按各类型状态所有者明确“停新工作→完成或交接存量→证据确认排空→退出”，并分别验证计划维护、异常宕机和新旧版本并存。物理 TCP 不断与客户端自动恢复分别约定体验预算；超时不能伪报排空。当前只是需求记录，未修改代码或部署配置、未执行构建或测试，`PARITY.md` 按待实现／待整体验收登记。


## 旧Scene OPEN的受控SQL退休（2026-10-23，实现候选，待运行验收）

Java的准入身份是`player_final_save(player_id, owner_epoch)`中的完整原`RoleAdmissionIdentity`，不是可自行推进E的Redis holder。普通claim先持route/P锁并帮助完成原PENDING；旧最终登记也在同P锁核当前E。因此永久更高SQL E会拒绝旧E的新写。只有“E更高”仍不证明当前快照完整、待投已结束或交易已排空，维护工具不能只增E后删除OPEN，更不能将退休命名为EXACT_APPLIED。主Go/C++同admission可推进E的B5反例不能用Java这一保证替代；两版分别保存各自真实围栏原件。

`PlayerTradeStore.planOpenRecovery`默认只读计划；显式`applyOpenRecovery`复用原route→P→账号→listing→最终写锁序，重核原listing/player/account/revision、指定oldE/source及完整准入PB。当前E须严格高于oldE，并区分两种真实原件：已有当前准入时，必须已经释放，且原SCENE_ACK与当前APPLIED摘要、player标量及player_state原bytes/saved_epoch一致；仅claim未load时，允许released=false，但当前final必须实际不存在、真实player_state必须非NULL可解析且saved_epoch不超当前E、当前排空原件也为空。load两重载都在同P登记OPEN后才返回快照；若load先获P，当前OPEN会让该分支拒绝；若冻结先获P，迟到load被交易锁拒绝。任一PENDING/未知/超前最终意图、未终局资产或待投都拒绝，不改原待办。不得把租约过期、7天阈值、外部JSON自报成功或旧行ABSENT当本次排空证明；SQL_NO_ADMISSION只能由上述当前无准入原件在提交点复核形成，不得代替已有OPEN的Scene ACK。

计划固定实际数据库、route generation、listing/P/state/当前final/drain/旧OPEN的全列摘要，并固定除当前E与指定oldE外全部未APPLIED准入的原件集摘要、数量及last语义。提交重读必须逐项等同；同一SQL事务插入永久`player_trade_admission_recovery`原件再CAS删除唯一指定OPEN，任何失败一起回滚。状态固定为`RETIRED_BY_SQL_SUCCESSOR`，不更新玩家快照、不生成Scene ACK、不推进交易终局。SQL_NO_ADMISSION分支的较早退休不释放当前E；最后一条按固定计划复用sealUnadmitted，同事务写真实无准入封闭/释放与永久收据。永久原件显式保存proof_mode及v2 typed计划，返回的otherOpenAdmissions/unadmittedEpochSealed保持原操作结局，后续全排空不能重写较早收据。恢复UUID及(player_id,oldE)唯一，完整typed计划永久存SQL；重试或提交UNKNOWN只按同一原件读取永久收据，不能在行已消失时重新认定成功。收据形成后即使角色已换代/过户仍能只读认重，不能借新归属重写旧记录。

CLI `RecoverTradeAdmission`默认plan，apply要求完整计划文件与SHA、显式目标实例/数据库。沿用`GameNamespaceBinder`、`NamespaceDatabaseCheck`、`LocalTargets`及实际实例身份读取，连接与凭证只来自环境，库账号用人工修复专用的那个（`MMORPG_SQL_REPAIR_*`，2026-12-25起不再消费服务的写者启动授权）；计划/结果使用已有仓外原子不覆盖私有输出。每物理TiDB连接装配现强读策略；SQL事务内不访问Redis、远程Scene或文件。跨SQL/Redis不宣称ACID，也不恢复未登记RAM。原7天有界清理只删除已被更高E围栏的旧OPEN/APPLIED、永不删除PENDING；与本显式维护收据不同，不能拿既有清理的ABSENT补出恢复成功。

本节记录授权实现合同，不代表已构建、迁移、真TiDB或进程故障验证。部署须停旧写者并通过M19表形状门禁；计划漂移、缺行、失联及提交结果不明均保留原失败/原计划，禁止自动清锁或重生成更宽松计划。

## 2026-10-26 全局 SQL writer 与永久 publication cut（候选，未运行）

每个 NORMAL 物理连接使用真实独立 SQL 主体与一次性 BootGrant，强读当前 E 后只锁自身 ACTIVE writer 的一片，再复核 registry/meta；normal 不拥有注册、退休、DDL 或控制表写权限。fresh schema、registrar 和 operator 是独立入口。P0 的完整 Plan/Manifest、ACTIVE 目录与原 catalog revision 永久不改；P1 无 relay writer 与 P3 relay writer 仅在本轮实际闭合原件后 RETIRE。后续按连续 catalog revision、完整请求摘要和同 run RETIRE 收据有界折叠当前 ACTIVE，NORMAL P5 必须为空；空集冻结仍推进全局 E。

冻结票据绑定完整原请求、授权种类和时间窗。Freeze 请求固定 grant 之前已知的前序；永久 ticket 显式连接 grant，避免摘要循环。重试从 ABORTED_CLOSED 到 DRAINING，attempt 加一，保持原 P0 和 cut；沿永久链复用根/relay闭合，非 SQL 观察与票据仍需当前 attempt。正常 release 后新 boot 才可注册、关闭 source 准备消费者、取得实际 open ACK；旧 boot 永不复活。

Windows 私有控制原件由固定绝对路径和 SHA256 的无 SQL 权限 helper 完成完整 READ/CREATE_NEW/目录校验，Java不在校验后重新打开目标。helper 负责本地 NTFS、所有者/DACL、无 reparse 及祖先句柄固定；缺资格或 I/O 未明均拒绝。helper 源码与 Java descriptor-only POM 等必要补充已获497范围授权并写入隔离候选，未构建或执行；本节不是平台验收结论。

P9原件入口明确分为两种：Java HTTP返回固定prepared pins；Go文件ACK只允许同一固定前缀加唯一同目录`open-source.request`尾pin。控制器在锁外固定读取原bytes并核SHA，在锁内校验原请求完整身份、run/manifest/boot/role/request及清零结果字段；未知形状或任意额外pin拒绝。Go在open副作用前同样核请求pins与ready逐项一致。此为源码接缝检查，尚未执行跨语言流程。
