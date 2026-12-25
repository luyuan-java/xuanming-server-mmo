# 移植路线图（mmorpg → Java 版）

> **2026-10-26 续移植复核**：4.3b、4.6b、5.6、6.6、7.2d 已完成本批实现与自动验证，见 [复核与实现记录](cpp-continuation-20261026.md)。当前 Java 已有 SQL 全球匹配人数分桶和帮会活动五入口，下面 2026-10-12 的占位描述不可作为重写依据。最终全量 clean verify：11190 项、0 失败、0 错误、1019 跳过；真服务端与客户端验收仍单列。

> **基线（2026-10-12 更新）**：mmorpg `73b852f3`（2026-10-10），完整克隆在 `D:\luyuan\xuanming-server-mmo-cpp`。mmorpg 的历史整理过，**旧基线 `26ceb70ca` 在它的历史里已不存在**；
> 代码等价点是 `e8e6ed1c2`（2026-09-30：消息号表与 0.3 之前的 `SOURCE.properties` 相同，5.5 规格引用的基线行号逐个吻合，且是 mmorpg 目录整理 `a8e9ffb1f` 的父提交），
> 增量 = `e8e6ed1c2..73b852f3`（67 个提交、55 个非合并，含 10-01 那条 10-08 才进主线的本机分支）。契约随批次 0.3 同步（`ef85727`），行为增量的盘点见
> [inventory/delta-20261010.md](inventory/delta-20261010.md)，由此新增 / 调整的批次标「2026-10-12」。下表其余各行写的 `26ceb70ca` 指旧基线，不再逐行改。
>
> 2026-10-02 按 mmorpg `26ceb70ca` 全量盘点（约 350 个功能点，明细见 [inventory/](inventory/)，盘点是参考快照，以代码为准）。
> 每一批 = 一次提交：编译通过、单测通过、PARITY.md 登记、提交并推送。批次按依赖排序；完成后在本表「状态」列打勾并写提交号。
> 规则：客户端契约逐字节兼容；服务端内部按 Java 惯用方式重做；第三方库优先 ≥2 万 star、同类取最高（tech-stack.md）。

## 阶段 0：基线

| 批次 | 内容 | 盘点 id | 状态 |
|---|---|---|---|
| 0.1 | 契约同步到 `26ceb70ca`；gate 独立通告端口 | contract-sync、agones-client-endpoint | ✅ `7ab4d9b` |
| 0.2 | 配置表工具重做：权威 schema + 编译期生成 `ConfigTables` + manifest / 外键校验；ContractSync `--check` | table-typed-access-codegen、table-load-validation、table-named-constants | ✅ `3a52935` |
| 0.3 | 契约同步到 `73b852f3` + 增量盘点（2026-10-12）：proto 改 10 个（全是追加）、消息号 244–249、tip 3028 / 14032–14041 / 28000–28010、GuildActivity 表与 GuildRule 8–10；`e8e6ed1c2..73b852f3` 的行为增量按五个领域盘点，新增 / 调整下表标「2026-10-12」的批次 | contract-sync；增量条目 `d10-*`（[inventory/delta-20261010.md](inventory/delta-20261010.md)） | ✅ 契约 `ef85727`（`clean install` 9891 条 0 失败）；盘点与路线图见 git log「批次 0.3：mmorpg 增量盘点」 |
| 0.4 | 契约再同步（2026-10-12 新增）：装备属性的导表产物（Item 7–14、EquipSlot 3 与 3–6 号槽、EquipAttribute / EquipAttributeCap / EquipAffixPool / EquipAffixRule 四张表）、equip_error 段文案、MessageLimiter 重导（帮会活动 239–243、装备号、GetBag 191 / SortBag 192）；顺带核对 ue5navmesh 子模块指针有没有动 tile 格式（d10-submodules） | d10-equip-tables、d10-messagelimiter-activity | **等 mmorpg**：mmorpg 先跑完 `equipment-attributes.md` §9 第 3–5 步（导表、全量 proto-gen、限流表）。Item 在战斗配表指纹里，同步后 scene 与 battle 要同批换表；reserved 改回字段后 game-table-codegen 自动生成新表的 Rows |

## 阶段 1：平台底座（后面几乎所有玩法都依赖）

| 批次 | 内容 | 盘点 id | 状态 |
|---|---|---|---|
| 1.1 | 玩家数据按玩法分段持久化（`player_state` 玩法数据 blob，带 owner_epoch 围栏）+ 在线周期存盘 + 脏比对跳过（「最终写回失败后持续重试直到成功」仍待做，见 PARITY） | player-persistent-data-model、player-data-record、periodic-dirty-save、periodic-autosave、save-failure-durability | ✅ `9103f78` |
| 1.2 | 玩家在线目录（player → gate / session / scene）+ 服务端向在线玩家推送通道（tip / 踢线 / 业务推送） | player-presence-directory、player-push-channel、gate-command-channel、sm-gate-command-channel、server-push-tip-kick-redirect、kick-player | ✅ `832c0a3`（场景 / 全服广播随首个用到的功能做） |
| 1.3 | 非 scene 客户端服务的后端路由（gate 路由表 → 各 Dubbo 服务）+ 按方法热关停 | other-backend-routing、social-backend-routing、contract-service-backend-routing、rpc-killswitch、killswitch | 后端路由并入 4.1 ✅；按方法热关停 ✅ `8a4726f` |
| 1.4 | 请求字段规模校验、客户端 GM 指令闸（gate + scene） | request-field-sanity-check、gm-client-message-gate、client-gm-gate | ✅ `a8ccc0d`（并入 2.1：GM 闸两道锁；字段规模与负数校验做在 scene 分发入口，对全部 scene 客户端请求生效） |
| 1.5 | 公共件：游戏日 / 游戏周切点、永久 GUID 号段、表达式列求值、表内 tip 引用校验 | game-day、game-day-periods、guid-segment-alloc、id-segment-allocator、table-expression-columns、table-tip-ref-validation | ✅（提交见 git log「批次 1.5」；号段不移植——Java 用雪花 + 节点号租约，PARITY「永久身份号段」行）|

## 阶段 2：角色成长（scene 内玩法）

| 批次 | 内容 | 盘点 id | 状态 |
|---|---|---|---|
| 2.1 | 货币：加 / 扣 / 余额、列表与 GM 指令（54/37/49/94/95）、客户端 GM 闸（gate + scene，运行模式）、scene 请求分发改为按功能注册、获取封禁（属性洗点 / 方案要扣金币，所以货币在属性之前） | currency-core、currency-client-and-gm、currency-debt-clawback、gain-block | ✅ `a8ccc0d`（玩家级 GM 封禁已做；补缴债务 currency-debt-clawback 移到 2.9 资产通道（基线目前没有生产调用方挂债），全服产出封禁 gain-block 移到 2.3 与异常检测一起） |
| 2.2 | 属性：二级属性重算、属性面板（167/170）、加点 / 洗点 / 自动加点（168/172/173）、方案（174/171/169）、GM 设等级（175）、等级 | derived-attribute-recalc、attribute-panel、attribute-allocate-reset-auto、attribute-schemes、gm-set-player-level、player-level；robot attribute-smoke | ✅ `787f497`（行为互斥表 actor-action-state 移到 2.6、运行时属性重算位 actor-attribute-calculator 移到 2.7：当前表数据下两者都没有客户端可见效果；当前气血 / 法力持久化随 2.7；**跟改（2026-10-12）**：面板 `bonus` / `combat` 与装备加成的重算随 2.11） |
| 2.3 | 资产流水与审计（Kafka）、获取异常检测、全服产出封禁、玩家快照 | transaction-log、kafka-client-infra、kafka-audit-pipeline、anomaly-detector、gain-block、player-snapshot | 2.3a 资产流水管线 ✅ `c7939d2`；2.3b 玩家快照 ✅ `b9519f0`；2.3c 全服产出封禁 + 获取异常检测 ✅ `625f10a` |
| 2.4 | 背包：容器（堆叠 / 格子 / 四个包）、编排、持久化、读取 / 整理（191/192）、装备栏规则 | bag-core-container、bag-orchestration-service、bag-persistence、bag-client-get-sort、equip-slot-rules | ✅ `580e2cd`（**跟改（2026-10-12）**：191 对所有物品填 name / description / icon_key、装备 9–13 号字段与 `equip_slots`、物品实例的 equip 段与「带 equip 不堆叠」随 2.11；有意差异 ⑤「装备栏还原优先用存档格子」基线已同样做了，改为同基线） |
| 2.5 | 条件 + 奖励 + 任务（193/194/195）+ 活动列表（190）；robot features-smoke | condition-eval、mission-*、activity-list、activity-schedule-list | ✅ `3557267`（完成后的自动领奖 / 链式接取 / 完成事实同步执行，基线线上不派发——PARITY 有意差异；完成 / 领奖成功的端到端随 6.3 击杀来源——6.3 已接：战斗结算的击杀事实，端到端写进 robot `battle-settle`） |
| 2.6 | 技能：冷却、施法阶段与打断（33）、伤害结算、行为互斥表（放技能前的状态检查） | skill-cooldown、skill-cast-phases-interrupt、realtime-skill-damage、combat-damage-rules、actor-action-combat-state、actor-action-state | ✅ `a79a469`（冷却 / 后摇 / 引导按设计意图生效，基线线上只有前摇——PARITY 有意差异；伤害只移植纯公式 CombatDamageRules，实时技能命中不接（C++ 2026-10-14 起已接通，理由见 `docs/design/architecture.md` §4.9）；66 combat_state_flags 随 2.7） |
| 2.7 | buff 核心与效果、运行时属性重算位与战斗状态（66 combat_state_flags）、死亡 / 复活、新号初始化与登录回满（当前气血 / 法力持久化） | realtime-buff-core、realtime-buff-effects、actor-attribute-calculator、death-revive、new-player-init-and-revive | ✅ `f368901`（当前气血 / 法力落 player_state.vitals、加载复活；实时 buff / 属性重算位 / 66 combat_state_flags 当时基线线上不可达、登记不移植（实时 buff 现状见 `docs/design/architecture.md` §4.9）；结算复活与 0 血拒绝开战随 6.3——6.3 已做） |
| 2.8 | 宝宝系统；robot pet-smoke | pet-system-core | ✅ `6ff0e34`（写闸随 5.2 / 6.3，战斗接缝随 6.3——写闸（交出冻结 1005、战斗在途 26008）与战斗接缝都已随 5.2 / 6.3 接上；交易原语随聚宝斋资产托管） |
| 2.9 | 通用资产通道（跨服务发放 / 扣除，幂等账本）、补缴债务（加币先抵扣） | asset-channel、asset-op-channel、asset-op-ledger-read、currency-debt-clawback | ✅ `eab1952`（scene 侧：账本 / 验签 / 扣发 / durable / 进程内入口、接管守卫；补缴欠款两版都休眠。跨进程传输与调用方 asset-channel、已落盘账本查询 asset-op-ledger-read 随 4.5 帮会经济） |
| 2.10 | 移动133输入帧开头合并，服务器挂机 / 战斗 / 冻结 / 当前三图导航撞墙由动变停当场发；精确watchers收件人、不含本人，entity为场景网络号。21 / 47带朝向，47后补新增移动目标135，66完全保留。服务器同场景瞬移130、同步可见性重建（本人只差集、旁人64→21）、MoveGuard重置、3s / 3m落位等待与帧内重入守卫；dev瞬移管理口，robot movement四段与可选AFK探针。详见movement-broadcast-spec | d10-move-broadcast-133、d10-teleport-within-scene | **Java进行中**：S0–S3与robot代码已落地；定向单测scene1755项/robot653项通过，全量clean verify 11018项、0失败0错误、1011跳过，main与分支基准各3轮完成；robot movement与双Unity验收未运行。已复核客户端9ccb99c51、C++275f9c5c0；不再作为待开工的下一批。4.3b可基于原语继续，验收状态按PARITY保留。 |
| 2.11 | 装备属性系统 scene 侧（2026-10-12 新增）：物品实例 equip 段（`BagItemState` 加段、保留 presence；存档 / 5.2 交接 / 5.4 / 7.2 快照都靠它）、新铸时掷蓝 / 粉 / 黄属性（掉落、任务、资产通道、GM 全部入口；还原与搬运不重掷）、带 equip 不堆叠、搬运原语；穿 249 / 脱 246 / GM 发物 247（拒绝码用 equip_error 段：战斗中 28007、冻结中 28008——在途闸与交出冻结闸要显式声明）；191 展示字段与 `equip_slots`；属性面板 `bonus` / `combat` 与重算（装备加成现算不落库、穿脱按比例保持气血 / 法力、速度镜像含装备）；robot `equip`（对照基线 equip-smoke 9 步） | d10-equip-instance-bag、d10-equip-rpcs、d10-equip-attribute-panel | 待做；**前置 0.4**（基线导表与全量 proto-gen），与 6.7 同批或紧随。基线 `10cca6b66` 整批未编译、未导表、没有任何测试证据；不要照搬基线残余（equipment-attributes.md §8：重登窗口内可穿脱回血、入包整份信任 equip 段、Item 行被删的装备卡在槽里） |

## 阶段 3：登录与网关补全

| 批次 | 内容 | 盘点 id | 状态 |
|---|---|---|---|
| 3.1 | access / refresh token、HTTP `/api/login`、`/api/refresh-token`、设备数上限 | login-access-refresh-token、http-login、gateway-http-login、gateway-refresh-token、login-device-limit；robot e2e-http | ✅ `6922bc4`（robot `token` 覆盖 e2e-http 链路；登录限流排队随 3.4） |
| 3.2 | 生产口令认证（Argon2id）与第三方认证 | login-production-password、login-third-party-auth、satoken-auth-service | ✅ `5294cc1`（另含存量口令迁移工具 PasswordAdmin；satoken-auth-service（基线 java/springboot_satoken_auth_starter）本身就是 Java 进程，Java 版当外部组件复用、只读它写的 Redis，不另行移植） |
| 3.3 | 短线重连：30s 断线租约、回原节点复用实体、租约到期收口 | short-reconnect-lease、reconnect-resume、lease-expired-zombie-close | ✅ `ff1797b`（玩家位置记录 + 30 s 重连租约；不复用内存实例、租约到期无收口动作——PARITY 有意差异；首登改为同基线落默认主世界；更正参考契约里基线「重连回原场景」的错误描述）|
| 3.4 | 登录排队、开服限流、区服目录 / 健康探测 / 运维接口 / 公告 / 白名单 | login-queue、login-queue-dispatcher、gateway-rate-limit、gateway-zone-*、admin-api-auth、gateway-announcement | 3.4a 区服目录 / 健康探测 / 运维接口 / 公告 / 白名单 ✅ `46e65ec`（运维接口放在 game-data 的运维面）；3.4b 登录排队 ✅ `554405f`（弹出与放行同一段 Lua、取走后占位再留 15 s、放行摊到各 gate——PARITY 有意差异）；3.4c 开服限流 ✅ `cf9fb96`（Redis Lua 令牌桶、先 IP 桶后区桶、冷却按身份哈希 + IP、IPv6 按 /64——PARITY 有意差异）|
| 3.5 | GM 签名停机、gate 排空与滚动替换 | gm-graceful-shutdown、gm-graceful-shutdown-rpc、gate-drain、gate-drain-ops | ✅ `3f7ec8f`（签名绑「区:节点号:实例」、只收本机；排空标记绑实例、运维入口在 game-data——PARITY 有意差异；K8s 滚动替换编排随部署批次）|

## 阶段 4：社交服务（每个服务一个 Spring Boot 进程模块）

> 存储约定（2026-10-03 用户要求）：从这一阶段起凡是新增的、形状由 proto 消息决定的 MySQL 表（好友 / 邮件 / 帮会 / 交易等），
> 接 pbmysql——用户自有的 proto2mysql（Go 版 `luyuan-cpp/proto2mysql`，mmorpg go/db 用它从 proto 描述推导表结构、upsert 落库）的 Java 实现，
> 不手写逐表 DDL 与 Mapper；首次接入时把选择写进 tech-stack.md（自有库，不受 star 门槛约束）。玩家主记录目前是 `player` 行 + `player_state` blob，
> 是否改走 pbmysql 在 7.x 数据层批次一并评估。

| 批次 | 内容 | 盘点 id | 状态 |
|---|---|---|---|
| 4.0 | game-pbmysql：proto2mysql 的 Java 实现（建表 DDL、只扩不缩同步、按消息 CRUD） | — | ✅ `0fae75f`（DDL 与 Go 逐字节相同；updateByPk 写整行——PARITY 有意差异）|
| 4.1 | 好友（申请 / 同意 / 删除 / 列表 / 黑名单 / 推荐 / 在线目录 / 推送）；robot friend-smoke | friend-* | ✅ 4.1a `85f7aef`（核心与推送）、4.1b `c0b3cd1`（推荐 / 在线目录 / 清理）；规格 docs/porting/friend-spec.md，有意差异见 PARITY「好友」行；**跟改（2026-10-12）**：推荐两条 SQL 随基线改版，见 4.1c |
| 4.1c | 好友推荐跟改（2026-10-12 新增）：RecommendByMutual 先按共同好友数排名截前 W = 1024（派生表里算一次 RAND()）、外层只对窗口内候选做完整主键 NOT EXISTS（读数上界 3R + 6W + 3）；随机兜底的候选带真实共同好友数（相关标量子查询，m2 主键前缀必须是候选；外层 ORDER BY 不依赖 mutual）；补读数上界与计划守卫的真库用例；改 friend-spec §5.1 | d10-friend-recommend-window、d10-friend-anchor-mutual | 待做；不依赖别的批次。基线 `2fc9cd8e5` 只有构建证据、`ef14c98e6` 只过了 gofmt，真库用例都没跑——宜等 mmorpg 真库证据再做，或做时按 Java 自己的真库用例定稿 |
| 4.2 | 聊天（世界 / 私聊、历史、限速）；robot chat-smoke | chat-send、chat-history | ✅ `dd7b80b`（独立进程 game-chat；处理全程异步——PARITY「聊天」行）|
| 4.3 | 组队（名册 / 申请邀请 / 推送 / 场景投影与跟随）；robot team-smoke | team-roster、team-apply-invite、team-notify、team-scene-follow | ✅ `05ffdf9`（独立进程 game-team；在线四态取 presence + location、跟随走本节点内存、整队开战恒回 4027 待 6.4——PARITY「组队」行）；**跟改（2026-10-12）**：入队即跟随与同场景归队见 4.3b；整队开战 EndMatch 兜底截止跟随锁时长（mmorpg 工作区 10-12 的改动，还没提交）等 mmorpg 提交拿到 commit 号后补登 |
| 4.3b | 组队跟随 v1.1：提交后 scene 提示、SQL 强读成员与战斗锁、显式 regroup、同场景距离大于8米或不可见时原因5瞬移；队友 AOI 可挤普通目标且上限100 | d10-team-follow-v11 | **实现与自动验证完成，实环境待验收**。依赖2.10；关闭旧D8；客户端基线9ccb99c51已含走路跟随。详见[续移植记录](cpp-continuation-20261026.md) §2。 |
| 4.4 | 帮会核心（建 / 查 / 退 / 解散 / 公告 / 任免 / 踢人 / 申请审批 / 推送 220 / 排行）；robot guild-smoke | guild-* 核心段 | ✅（提交见 git log「批次 4.4」；独立进程 game-guild、过载回 in-band 14021、经济 / 活动号暂回 1006——PARITY「帮会核心」行；2026-10-12：客户端已接入活动页（mmorpg-client `de41479f`），guild-spec D13「客户端不调用活动号」的依据不再成立，活动号的 1006 随 4.6 换掉）|
| 4.5 | 帮会经济（资产指令账本与投递、捐献、升级、商店）；robot guild-economy | guild-asset-*、guild-donate、guild-upgrade、guild-shop | ✅（提交见 git log「批次 4.5」；资产通道跨进程传输 scene Dubbo 提供方、离线读已落盘账本——PARITY「帮会经济」行；也补上了 2.9 留下的 asset-channel 传输与 asset-op-ledger-read；**跟改（2026-10-12）**：终态指令清理水位见 7.2d；E8「离线读已落盘账本」基线已接线（`636f4cf70`），改为同基线）|
| 4.6 | 帮会活动五入口与SQL幂等结算；当前消息号239活动视图、240灯会、241聚餐、242/243历练 | guild-activity-*、guild-lantern、guild-reunion、guild-trial | **当前基线已有实现**，不是1006占位。本轮补终局证明、恢复与robot验收，见4.6b及[续移植记录](cpp-continuation-20261026.md) §3。 |
| 4.6a | 活动公共底座、列表、灯会、聚餐、进度与资产发奖 | d10-guild-activity-b6a、d10-guild-db-trial-tables（P） | 当前基线已有SQL实现；本轮补解散进度清理和robot活动全流程，真服务验收单列。 |
| 4.6b | 历练邀请、SQL launch、活动结果消费与幂等发奖；本轮先证实真实终局/原始绑定/完整名单再poison，取消证据不可与COMPLETE矛盾，逐条延后巡检防首项饥饿；逃跑排除、阵亡仍领奖 | d10-guild-trial-b6b、d10-guild-db-trial-tables（T / W）、d10-robot-guild-activity | **实现与自动验证完成，实环境待验收**。6.6明确活动不缩放；详见[续移植记录](cpp-continuation-20261026.md) §3。 |
| 4.7 | 聚宝斋只读面（浏览 / 详情 / 收藏 / 货架）；robot trade-smoke | trade-browse-listings、trade-listing-detail、trade-favorite、trade-my-shelf | ✅（提交见 git log「批次 4.7」；独立进程 game-trade、dev 播种走管理口 HTTP、listing_id 用雪花——PARITY「聚宝斋只读面」行）|
| 4.8 | 聚宝斋写侧（上架托管、下单、支付、交付、回退；trade 侧资产托管通道 P2 与 P3–P6 同批） | trade-asset-escrow-channel、trade-p3-orders-payment、trade-merge-zone-rewrite | 等 mmorpg 定下 P3 契约（消息号 / tip / proto）后两版同批做（trade-spec §4.6） |

## 阶段 5：场景拓扑

| 批次 | 内容 | 盘点 id | 状态 |
|---|---|---|---|
| 5.1 | 场景实例登记、主世界多频道与自动扩缩容 | scene-instance-registry、world-channels-from-tables、sm-world-channel-* | ✅（提交见 git log「批次 5.1」；频道计划在 Redis、scene-manager 分 zone 领导者维护、scene 节点拉取收敛，缺省每节点每图一个频道、自动扩缩容缺省关；跨节点改派随 5.2 / 5.5——PARITY「场景实例与主世界频道」行）|
| 5.2 | 跨节点换图 + 归属交接 | scene-switch-cross-node、ownership-handoff、sm-cross-node-scene-switch、sm-player-location | ✅（提交见 git log「批次 5.2」；一笔 MySQL 交出事务（写回冻结快照 + epoch 加一，剩余租约安全边际 + 加锁读探测）、scene-manager 只选目标、gate 经链路帧 PlayerTransfer 改绑、冻结闸集中在入口缺省拒绝；per-node 覆盖保持缺省，本机双 scene 切片 + robot cross-node——PARITY「跨节点换图与归属交接」行；**跟改（2026-10-12）**：D12 选目标调用失败推的 1003 基线改为 3028（`d970a050f`），随 5.6）|
| 5.3 | 副本（Dungeon 表）与镜像场景、空闲回收 | dungeon-instance、mirror-scene、sm-mirror-instance、sm-instance-lifecycle | ✅（提交见 git log「批次 5.3」，契约与 scene-manager 部分随 `db585b4`；实例由承载节点自有、节点目录是唯一登记，scene-manager 只发全服 scene_id、镜像恒与源同节点；空闲回收按精确变空时刻 + 30 s 宽限（宽限内在途进场复活）、级联在节点本地同图改派；选频道 / 改派只认主世界频道；副本只有 dev / test 管理口入口；有意差异 D1–D19——规格 docs/porting/dungeon-mirror-spec.md §13，PARITY「副本 / 镜像场景与实例空闲回收」行；**跟改（2026-10-12）**：D9 镜像取号调用失败推的 1003 基线改为 3028，随 5.6）|
| 5.4 | 跨 zone 传送（226）与重定向（124）、归属区路由；robot travel-smoke | zone-travel、cross-zone-redirect、sm-cross-zone-redirect、home-zone-mapping、sm-home-zone-routing | 进行中：**代码已集成、全量单测通过；双 zone 切片验证待做**（提交 `0765a18`、`9a81db3`、`ffb6168` … `e7ff9a2`，见 git log「批次 5.4」：X16 建角取会话 zone → 先行件 a / b / c 与 robot 先行件 → 六个工作包（scene 适配层、scene 226 状态机、scene-manager 选 gate 签票、gate 重定向收口、login 持票者与 GO-5、robot travel）各自评审修正 → 合并后五个视角的跨模块评审与修正 → 文档与登记。一笔「交出并释放」的 MySQL 事务（`HandOffMode.RELEASE`，E→E+1 且 `owner_released = 1`）、待落点复用 `s = l` + 节点号 0、scene-manager 只选 gate 签票、124 经源节点链路帧或 login 会话指令、gate 的 REDIRECTED 收口、login 的去向表 / 2011 / GO-5 / `enter-game-budget`、gate 目录同地址去重、合服围栏检查点 F1 / F2 / F4 恒放行；有意差异 X1–X22。本机离线 `clean install` 27 个模块 9760 条用例 0 失败（796 跳过：没有 Redis / MySQL / Kafka，集成测试都没跑）；**没有做的**：双 zone 切片上的 MZ1–MZ18、robot `travel` 三个子命令与 team / guild / reconnect 跨区步骤的端到端、Go robot `travel_smoke` 跨实现验收、5.4 新写的真 Redis / MySQL 集成测试——做完改 ✅。规格 docs/porting/zone-travel-spec.md 末尾「实现记录（2026-10-11）」，PARITY「跨 zone 传送（226）与重定向（124）」「归属区映射」「合服围栏与合服」行；双 zone 切片脚本与 `--visit-zone` 由 6.5 提前落地；**基线复核（2026-10-12，`73b852f3`）**：226 / 124 / GO-5 / 2011 主链路零行为改动，GO-2 只改了告警表达式与注释，CPP-3 不碰 226 / 124——Java 不需要跟改，只在收尾时按 zone-travel-spec 末尾「基线后续修正」更新基线路径、锚点与行号）|
| 5.5 | 场景排空 / 节点疏散、死节点判定与接管 | scene-drain-relocate、sm-dead-node-recovery、scene-node-loss-handling；d10-cpp3-*、d10-drain-spec-anchors、d10-dead-node-unchanged | 待做（规格 docs/porting/scene-drain-spec.md）。**2026-10-12 基线复核**（该稿文首）：基线 CPP-3（`05f91f4b2` / `d49739faa` / `dacec28b1`，未编译）把疏散 / 排空改派从「发完即忘」改成「登记 → 确认 → 收口」，失败出口变成核实后 23 {3023} + 34 断线，B1 / B3 基线已修，失去身份的节点最长约 30 s 才退出；Java 的交出前失败原地留下的设计不变、不移植待确认表，但 §5.11 / §9.1 E3 要改登记为客户端可见的有意差异；死节点判定、再入屏障、gate 侧节点丢失没有改动，只有行号漂移。开工前先按文首复核改规格 |
| 5.6 | 稳定线号持久在计划中；manager独立发布带围栏的短TTL目录；43按开关异步读31目录；63显式世界手动选线统一只读预检（含本节点），成功后全局冷却；客户端调用失败3028；robot channel-smoke | d10-channel-switch-sm、d10-channel-switch-scene、d10-channel-switch-tools、d10-enter-scene-busy-3028 | **实现与自动验证完成，实环境待验收**。目录与准入权威分开；不改变原SQL登录身份与跨节点交接。详见[续移植记录](cpp-continuation-20261026.md) §4。 |

## 阶段 6：匹配与回合制战斗

| 批次 | 内容 | 盘点 id | 状态 |
|---|---|---|---|
| 6.1 | 回合制战斗引擎（纯库：回合、技能、buff、道具、掉落） | turn-battle-engine-core、turn-battle-skills-buffs、turn-battle-items-drops-rewards、battle-table-fingerprint | ✅（提交见 git log「批次 6.1」；新纯库模块 game-battle-engine，逐位照搬基线、有意差异 D1–D8；跨语言金样待 mmorpg——PARITY「回合制战斗确定性引擎」「战斗配表指纹」行；**跟改（2026-10-12）**：怪物只数随参战人数成倍（活动局豁免）随 6.6，战斗类属性随 6.7）|
| 6.2 | battle 节点：房间生命周期、客户端直连、票据、推送、准入；观战的房间侧（规格 Q1 并入） | battle-room-lifecycle、battle-direct-connect-edge、battle-ticket-assignment、battle-client-actions-push、battle-node-admission-ops、battle-spectate（房间侧） | ✅ `db585b4`（评审修复 `3deff9b`；独立进程 game-battle：单逻辑线程兼直连面 EventLoop、Dubbo 控制面按节点直连、大厅公告经 `PlayerPushes` 一条 `MessageBatch` 保序、dev / test 管理口建房；确认 / 结算 / 对局结果只定义出站端口、缺省只记日志，传输随 6.3 / 6.4；观战房间侧（AddObserver / RemoveObserver、161 / 158 / 166、165）已做，match 侧留给 6.5（2026-10-08 已落地，见 6.5 行）；限频器挪到 game-net、解码改逐帧分发；有意差异 N1–N21——PARITY「battle 节点」行；**跟改（2026-10-12）**：全自动回合间隔 max(2000, 出手单位数 × 250) ms 随 6.6，出站状态清 combat 随 6.7）|
| 6.3 | scene 侧战斗冻结与结算应用、结算 outbox | scene-battle-freeze、scene-battle-settlement-apply、battle-settlement-outbox、in-battle-gates、pet-battle-integration | ✅ `4f3f345`（主代码最早随 `7dff75c` 入库，之后经审计 → 修复 → 补测试 → 评审，第一轮的修复与测试在 `4f3f345`，CI 上的一处测试竞态修在 `d6b6b1e`；第二轮修正与文档见其后的提交，git log「批次 6.3 收尾」；scene 在资产 RPC 端口上再导出 `SceneBattleService`（备战 / 取消 / 确认 / 结算，Dubbo 按节点直连）；战斗锁是承重的：一个 Hash、独占、写成功才回 match，全部 Lua 在 `BattleRedis`；在途闸按方法声明 `BattlePolicy`、缺省拒绝，与 5.2 的交出冻结始终互斥；结算链路：battle 发件箱先落库后投递、未销账就 10 s × 12 重投（每局一个字段），scene 幂等应用，账本 `player_state.battle_ledger = 9` 与资产同一次围栏写，落盘后销账并留已销账墓碑；进场恢复闸（代际 + 本实例已销账集合）、reaper 判废前 10 s 宽限 + rescue；活动结果持久通道做了 battle 侧（两版都不可达）；宝宝参战快照与结算回写；gate 的战斗上行回到基线位置当场拒绝、game-team 的 `in_battle` 与组队跟随读锁、game-data 回档前查战斗锁一并收口；dev / test 管理口 `dev/gather` + robot `battle-settle` 与两个故障变体供 6.4 之前验收；有意差异 D1–D36、照搬的基线怪癖 B1–B17；match 的调用方、对局结果的传输与整队开战预检留给 6.4——规格 docs/porting/scene-battle-spec.md 末尾两段实现记录（运行结论见其中「最终验证」），PARITY「scene 侧战斗冻结与在途闸」「回合制战斗结算链路」「战斗活动结果持久通道」行）|
| 6.4 | 匹配：排队、凑单、开局、评分、切磋、帮会活动开战、整队开战；robot battle-smoke | match-*、team-match | ✅（提交见 git log「批次 6.4」：先行件 → 十个工作包 → 集成 → 八路评审与修正；新进程模块 game-match（Dubbo 20888 / 管理 18113，group `match`）：全部 match 键共用一个 hash tag `{match}`，票据与队列 15 段可重放的 Lua；凑单按队列加锁、锚点 + 评分容差、原子弹组；开局管线每次一个虚拟线程，步骤、补偿矩阵、各跳超时与 matched TTL 公式同基线，建房之前写落点记录；补签 179 先直拨落点地址、三条证据才判房间已死；评分落 MySQL 两张表、一局一笔事务，对局结果走 Kafka `game-battle-result-g<代次>`（game-battle 生产、game-match 消费）；切磋的发起与消费原子；帮会活动开战做了 match 侧与 dev 管理口，调用方与结果消费随 4.6；整队开战 211 由 game-team 经 `MatchTeamService` 接上（team-spec D11 关闭）；gate 把 `MatchService` 的 10 个号路由到 game-match；发号租约真正丢失时健康检查 DOWN、拒收排队与切磋发起；robot `battle-smoke` / `match-activity` / `match-5v5` 与 `team` 的开战段（S7 / S8），本机切片 13 个服务进程；有意差异 M1–M33；观战的 match 侧（6.4 期间 163 / 164 回 1006 / 空列表）与跨区 1V1 留给 6.5（2026-10-08 已落地，见 6.5 行），后端重启后约 60 s 的重连恢复留给 7.6——规格 docs/porting/match-spec.md 末尾「实现记录」（运行结论见其中「最终验证」），PARITY「匹配」「切磋」「战斗票据补签 179」「帮会活动开战」行与「组队」「battle 节点」行的 6.4 段；**跟改（2026-10-12）**：PVE 人数档（判档、档位队列键、凑满人数来源、指标标签、空的不可凑局队列出注册集）随 6.6；帮会活动开战的调用方随 4.6b）|
| 6.5 | 观战的 match 侧（163 / 164、观战索引、开局前清退观众；房间侧已在 6.2）；跨区 1V1 | battle-spectate（match 侧）、match-spectate；robot battle-smoke-cross-zone | ✅（提交见 git log「批次 6.5」：先行件 → 六个工作包 → 集成 → 六路评审与修正；battle-spectate 的房间侧（AddObserver / RemoveObserver、161 / 158 / 166、165）已在 6.2，本批只做 match 侧，代码在 game-match 的 `com.game.match.spectate` 包，没有新进程、没有新依赖；163 / 164 换成真实现，6.4 的临时应答 M22 关闭；两个新键——观战标记 `game:{match}:watching:<pid>`（值带 nonce、按值删）与可观战索引 `game:{match}:watchable`——与票据、落点记录同在 `{match}` tag，观战记录复用 6.4 的落点记录，11 段读主库的 Lua，抢标记与查票据原子完成；163 的判定顺序、16004 / 16014–16019 与九条 `parameters[0]` 同基线，跑在处理器自带的执行器上（每请求一条虚拟线程、在途上限 128、4.5 s 预算，`MatchMethodHandler.executor()`）；观众 RPC 按落点记录的地址直拨 battle，判死与 179 共用三条证据，带硬截止的重载到点不判死；164 在工作池上，懒剔除不补齐；开局钩子 `SpectateGatherHooks`（开局前逐人清退、每人至多 3 s、永不阻断开局，开局后按 attempt 公开）；清扫 10 s 一轮；停机时并行等在途 163、当场中断清扫，第 3–5 步的设计预算仍是 20 s；跨区 1V1 没有新的生产代码路径，交付的是不变量 Z1–Z12 的对照与组件层的测试钉（Z1–Z3、Z5–Z7、Z11、Z12）、同号节点跨 zone 碰撞的寻址审计、双 zone 本机切片 `GAME_ZONES=2`（区 2 的 `game-scene-z2` / `game-gate-z2`，共 15 个进程，区 2 的区服状态跟随 `GAME_ZONES`）与 robot 新场景 `battle-cross-zone`（`--visit-zone`）——这两样原是 5.4 的交付物，由本批提前落地，不含 5.4 的任何生产代码；robot `battle-smoke` 加观战段（S0–S13），同号第二局 PVE 不再断言胜负；有意差异 W1–W20、X1–X8，照搬的基线怪癖 BW1–BW10，两版同改候选 C1 / C2（ready 残留自愈、已结束的战斗及时出索引）没有做；双 zone 进 CI 与 Go robot 跨版本验收留给 7.1b 之后，game-match 多副本与连接治理留给 7.6——规格 docs/porting/spectate-spec.md 末尾「实现记录」（运行结论见其中「最终验证」），PARITY「观战」「跨区 1V1 匹配」行与「匹配」「battle 节点」「战斗票据补签 179」行的 6.5 段）|
| 6.6 | 全球SQL匹配已有人数分桶；补超限/未配置拒绝与人数档指标；普通PVE怪组按队伍0玩家数循环、上限10、不耗额外RNG、活动不缩放；自动回合max(2000,上一回合行动数×250)ms；robot pve-team-size真实网络探测与原请求UUID | d10-pve-team-size | **实现与自动验证完成，实环境待验收**。最终全量11190项、0失败0错误、1019跳过；battle-engine2261项、0失败0错误、1跳过。旧dev/test队列不支持的非满员显式档明确拒绝。详见[续移植记录](cpp-continuation-20261026.md) §5。 |
| 6.7 | 战斗类属性进回合引擎（2026-10-12 新增，装备属性系统的战斗侧）：scene 战斗快照带 `combat`；引擎必杀率 / 抗性分物理与法术、连击（1 段、50%）、反击、反震（50%）、抗异常与 `BATTLE_EVENT_RESIST`、`hit_kind`，`CalculateFinalDamage` 加伤害类型；掷骰顺序逐位照搬（首段必杀 → 首段反震 → 连击判定 → 连击段必杀 → 连击段反震 → 反击判定 → 反击必杀，反击另起事件组）；概率为 0 不耗随机数（属性全 0 时事件流逐位不变，用现有回放基线验证），必杀率满 100 时仍要掷骰；game-battle 的所有出站状态清 `combat`（开战包、回合结果、补拉、观战首帧，不分视角） | d10-equip-combat-engine | 待做；**前置 0.4**，与 2.11 同批或紧随。基线 `10cca6b66` 未编译、未测试；战斗配表指纹随 Item 表变化 |

## 阶段 7：运维、数据与工具

| 批次 | 内容 | 盘点 id | 状态 |
|---|---|---|---|
| 7.1 | 本地编排（docker compose）、镜像构建、CI（构建 + 单测 + 契约 `--check`） | deploy-local-compose、deploy-container-images、ci-workflows、container-image-build | 7.1a ✅（提交见 git log「批次 7.1a」；三个 workflow、`deploy/compose/infra.yaml`、`tools/TestReport.java`、mvnw 可执行位，另把 build-info 与 Dockerfile 提前做了；compose / 镜像只在 CI 上执行，结论以首轮 CI run 为准——规格 docs/porting/deploy-ci-spec.md §12，PARITY「本地编排」「服务镜像与构建信息」「CI 门禁」行）；7.1b 待做（整栈 `stack.yaml`、各进程地址占位符与探针 / info、CI stack job）；2026-10-12：跨实现验收（5.4 的 Go robot travel_smoke、6.5 的 Go robot 跨版本验收与 7.1b 之后的各项）暂时没有对端——按 mmorpg 10-08 的记录它本机还进不了游戏（Docker 起不来、gate / scene / battle 没有完整编译），Java 登记里「待跨实现验收」的状态不变 |
| 7.2 | 流水 / 快照落库、GM 快照差异、回档、批量回收 | txlog-ingest、player-snapshot-ingest、gm-snapshot-diff、gm-rollback、gm-batch-recall | 7.2a ✅（提交见 git log「批次 7.2a」；流水筛选查询与三条索引、物品追溯、快照新原因与读路径、手工快照 / 详情 / 结构化差异、回收 dry-run、保留期按原因分、兜底日志回灌、运维作业表（pbmysql）、102–117 回归测试——规格 docs/porting/data-ops-spec.md §2.4 / §3 / §5.4 / §6（该稿 §13 只有 7.2b 的实现记录），architecture.md §4.5，PARITY「GM 快照与差异」等行）；7.2b ✅ `7dff75c`（与 6.3 主代码同一提交；作业框架：202 + jobId、全集群单飞 `ops_active`、心跳 / 清扫 / 幂等键 / 取消，不自动续跑；离线栅栏 = 归属夺权 `AdminOwnership`：缺省拒绝在线、显式 kick 走顶号通路、续约、释放前写位置墓碑；回档 `POST /admin/rollbacks`：单人 / 多人 / 整区 / 全服，FULL / SECTIONS，每人一个事务写安全快照 + 覆盖写 + TX_ROLLBACK_RESTORE 流水 + 明细；三道资产分歧检查：帮会（Dubbo）、账本差集、回收逆转（查 `recall_source`）；整区维护前快照 `POST /admin/zone-snapshots`；`idx_player_zone`（db-migrations M9）；robot `rollback` 10 项；回档前查战斗锁已随 6.3 落地（`4f3f345`；夺权之后批量读锁，锁在记 `in_battle`、读不到记 `battle_lock_unknown`，都无条件不写），同一轮补齐了 7.2b 登记时留下的测试缺口、robot `rollback` 的检查项扩到 19 项（运行结论见规格 §13.4「最终验证」）——规格 docs/porting/data-ops-spec.md §13.1–§13.4，PARITY「GM 回档」行）；7.2c 代码写完（2026-12-25，未编译未跑测试：批量回收的执行、两人复核、摘孤儿角色；欠款改走玩家收件箱、精确回收不做——规格 §5 / §6.3 / §6.4 / §13.5）；7.2d 见下一行 |
| 7.2d | 回档钳位重查cutoff+900s；删终态前只增永久清理水位；查询下界取配置与水位+1h较大值；recheck-budget≥check-budget；COMMIT未知纳入独立写后复查且保留已提交明细 | d10-b5d-clamp-slack、d10-b5d-cleanup-watermark、d10-b5d-recheck-budget、d10-b5d-recheck-scope | **实现与自动验证完成，实环境待验收**。E8旧差异已关闭；真Redis/MySQL/TiDB证据单列。详见[续移植记录](cpp-continuation-20261026.md) §6。 |
| 7.3 | 合服（围栏、玩家数据、跨系统步骤、预检 / 审计 / 撤销、合服后提示） | merge-* | **方案已换（2026-12-25）**：不停服合服，只写映射、读时解析（docs/design/live-zone-merge.md）；docs/porting/zone-merge-spec.md 作废。以下为换方案前的记录：**批次 5.4 留下的输入**（zone-travel-spec §3.5、§3.6）：围栏接口 `ZoneMergeFence` 与检查点 F1（建角）/ F2（进游戏落地路径）/ F4（226 选目标）已接线、恒放行，7.3 换成读 Redis 的实现（建议键 `game:merge-fence:{zone}`，只看键在不在、读失败封锁、zone 0 放行；帮会 `MergeFence` 改为适配它），**F4 必须同批改判 `SelectTravelTargetRequest.home_zone_id`（5 号字段）并把 0 当读不到**，否则静默放行；`RedirectOnEnter`（基线缺省关，合服后把仍从源区登录的玩家送去目标区；login 去向表「没有记录、未钉」一格的分支，复用 `redirectToZone`）随本批做。**合服作业的写侧约束**：① 先立 src、dst 两个围栏；② 等宽限（> login 建角最长在途时间）；③ 预检两区没有 `o` / `l` 位置记录、该区玩家全部 `owner_released = 1`；④ `UPDATE player SET zone_id = dst WHERE zone_id = src`；⑤ 复核 `COUNT(*) WHERE zone_id = src` 为 0（堵「围栏前已过 F1、围栏后才提交」的建角）；⑥ 撤围栏。PARITY「合服围栏与合服」行。**2026-10-12 补**：5.6 落地后 Java 会新增持久的线号与分线目录（基线 `tools/merge_zone/scene_hot_state.go` 清 `world_channel_lineno` 与 `world_channel_directory` 两类键，线号表没有 TTL），退役源区时要一起清，否则永久残留——zone-merge-spec §4 与 Δ 表补一行 |
| 7.4 | 一致性巡检、存盘压测、玩家数据排障工具、压测机器人 AI | data-consistency-check、data-stress-verifier、player-data-debug-tools、robot-stress-ai |
| 7.5 | 契约变更报告与兼容性闸；导航网格查询 | contract-change-report、navmesh-bake-and-query、navmesh-queries | 待做。2026-10-12 登记核对项：mmorpg 10-08 同步的子模块指针在 HEAD 被每小时自动保存回退（ue5navmesh 净变化 bea0cedd6 → 2f9cfda5a，远端同步值是 a9276bcef），等 mmorpg 定下最终指针后核对 tile 头、段布局与 dtReal 有没有变（d10-submodules）；本增量里导航数据产物没变。2026-10-26补充：当前三图保守位图导航已经接入；2.10把现存撞墙清速统一经haltMotion当帧发133（66不变），以后新增导航后端必须沿用该路径；其它导航与契约闸按本批规格继续验收。 |
| 7.6 | K8s 开区编排、发布制品与门禁、日志 / 告警 | deploy-k8s-zone-orchestration、release-packaging、release-preflight、observability-logs-alerts；d10-deploy-gate-method-timeouts、d10-kafka-multi-broker、d10-data-service-replicas、d10-redis-ha-wip、d10-sm-alerts、d10-ops-constraints | 待做。**2026-10-12 规格复议项**（ops-release-spec）：基线 data_service 已改 2 副本 + 迁移 Job（`1bc9d4899`），Q25 / H15 / H9「game-data 生产 1 副本 + Recreate、不设迁移 Job」要复议，并逐个核对 game-data 后台环节能否多副本；Kafka 可配 ≥ 3 broker、topic 副本数成为部署级契约（多 broker 时 min.insync.replicas = 2，已存在 topic 副本数不够就拒绝）——§1.2 / §1.10 B7 / B10 按新基线改写，**先行件**：game-audit `AuditTopicInitializer` 读回已存在 topic 的副本数、低于配置就拒启（可以提前单独做）；部署门禁改为逐条核对 MethodTimeouts（§1.1、§1.9 文字）；告警表达式并入 plan_error（§4.2 第 16 条）；Redis HA 清单是 WIP、未接线（只登记）；运维约束五条见 delta §7 d10-ops-constraints。db 多实例（`be6b4ab1d`）不适用 |

## 建议顺序（2026-10-26 续移植复核）

当前独立分支先完成 4.3b、4.6b 差额、5.6、6.6 与 7.2d 的源码、全量构建和审查报告；不将旧基线上的「待做」自动视为当前缺口。

之后按最新 C++ / Go 与 Java 源码复核 4.1c、装备 0.4 / 2.11 / 6.7、5.5、7.1b、7.2c、7.4–7.6，再确定下一批。全球匹配、全球帮会、合服已有后续实现，需要从实际剩余行为出发，避免重写现有 SQL 权威链。机器人真服务、双 Unity 与跨实现验收独立登记，不以单元测试替代。

## 不移植（及原因）

- 导表主流程与客户端各语言表产物：表数据是两版共享的契约，只在 mmorpg 导出一次，Java 消费同一份产物。
- 消息号 / 事件号发号：契约在 mmorpg 定，Java 只同步。
- C++ ECS 组件生成、C++/Go 内部 proto 产物、仓库卫生补丁：Java 没有对应物。
- 战斗美术程序化生成（battle_art_gen）：客户端资源工具，与服务端无关。
- 存储落点多库路由 / 在线搬库、跨区 KV 代理：mmorpg 的 TiDB 分库方案；Java 版存储方案另行设计，到合服 / 扩容批次时再定。
- 会话级消息签名密钥、遗留 gate RPC、心跳：mmorpg 未启用或已废弃。
- 存档写库进程 db 的多实例（重试收据按实例归属 + 租约回收，基线 `be6b4ab1d`，2026-10-12 登记）：Java 不经 Kafka 落库（scene 持 owner_epoch 同步写回 MySQL），没有重试收据队列与 db 进程；
  将来若给 db-task-retry-dlq 补持久化的重写队列，按「收据按实例归属 + 租约回收 + 停机归还」设计。
- 基线 CPP-3 的改派待确认表（2026-10-12 登记）：Java 5.5 走 5.2 交出事务改派、交出前失败原地留下，不存在「先销毁实体再改派」的哑会话，失败出口的差异作为有意差异登记（scene-drain-spec 文首）。
