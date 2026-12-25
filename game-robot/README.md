# game-robot：端到端探针客户端

纯 Java 客户端（Netty + JDK HttpClient + Jackson，不依赖 Spring 运行时），按客户端契约连 Java 版服务端，
跑固定场景并逐条断言，**退出码即结论**（与 Go robot 不同：Go robot 的退出码不反映登录链路结果）。

- 帧格式复用 `game-net` 的 `ClientFrameEncoder` / `ClientFrameDecoder`；消息号一律经 `MessageIdRegistry.requireId(服务, 方法)` 解析，不写死数字。
- 依据的契约：`docs/reference/mmorpg-client-contract-robot.md`（登录链路）、`...-scene.md`（进场）、`...-movement.md`（移动）、`...-aoi.md`（视野与 66）。
- 探针只是客户端：不启动、不停止任何服务端进程。

## 构建

2026-10-26 续移植探针（运行证据见 `docs/porting/cpp-continuation-20261026.md`）：

- `pve-team-size`：五个新号，经 157 / 148 / 153 的原请求 UUID 与真实网络探测，核对 0 默认 5、uint32 超限、人数档隔离、取消重排、两人四怪、单人两怪。需要全球 SQL 匹配、battle、Kafka、Redis 和配表 1 每人两怪；不用 dev 直接开战。
- `channel-smoke`：一个新号，以 43 / 31 验证目录、63 / 79 验证选线、稳定线号、当前线 3008、冷却中 3023 与过期切回。完整冷却验收需要至少两条可选世界线、冷却 10–60 秒（默认 10 秒），以及足够的网络观测窗口。以首次 63 发送至首次 79 到达后 3 秒作为冷却起算区间，等待首次写入有界完成后再探测拒绝，按原区间的固定截止切回，核对拒绝没有续期。短冷却、慢到达或切回过晚时明确 `SKIP` 对应子项，结果为 `cooldown=skipped`，不能当成完整冷却验收；0 秒为 `cooldown=disabled`。单线输出 `CHANNEL_SMOKE_SKIP`，不能作为切线已验收证据。
- `team --team-regroup-probe`：额外核对入队即归队、显式远距 / 高度不可见归队，以及近距、队长、无队者不移动。需要 `--expect-dev allow` 和指向当前单 scene 的 `--scene-admin-url`；令牌优先取 `GAME_ADMIN_TOKEN`，未设置时沿用本机切片的 `run/game-admin-token`。
- `guild` 追加活动全流程，缺少前提会失败：`game.guild.activity.enabled=true`、资产 worker、全球 match 与 Kafka / Redis；三类活动开放且最低帮会等级 1、`join_min_hours=0`、物品奖励非空。灯会 / 聚餐剩余次数须为 1–8，聚餐人数阈值不超过 5，试炼人数 2–5，配置副本须可被新号击败。邀请拒绝不得有 177 / 143；成功局核对直连终局、背包、个人贡献、帮会资金与占用解除。

全球匹配须启用 `GLOBAL_MATCH_ENABLED=true`，配置有效 `MATCH_PROBE_SECRET`，并提供至少一个可连接、已登记物理区域的 battle 探测端点。`pve-team-size` 的 PVE 配置 1 还要求组队上限为 5。帮会活动在默认生产模式须满足 TiDB 强读门禁；使用全球匹配时，结果 topic 必须至少三副本、minISR ≥ 2。普通单 Kafka 切片不能作为这套完整验收环境。

241 是活动视图、239 是灯会、240 是聚餐。242 / 243 的共享客户端协议没有请求 UUID 字段；不伪造字段。未知写应答不重发，本次探针明确失败；241 用于只读查询活动状态，本探针不自动恢复未知写操作。

```bash
./mvnw -B -f game-robot/pom.xml clean install        # 产物 game-robot/target/game-robot-0.1.0-SNAPSHOT.jar（可 java -jar）
```

单元测试（帧往返、assign-gate JSON 解析、收件箱、假 gate 上的握手与请求应答、移动断言辅助）不需要服务端。

## 对本地竖切运行

1. 按 `tools/local/start-slice.sh` 顶部注释导出环境变量并拉起本机切片（进程清单以脚本的 `SERVICES` 为准；MySQL / Redis / Kafka 先就绪）：

   ```bash
   export GAME_MYSQL_PASSWORD=... GAME_GATE_TOKEN_SECRET=... GAME_LOGIN_DEV_PASSWORD=... GAME_NODE_LINK_SECRET=... GAME_DUBBO_SECRET=...
   tools/local/start-slice.sh                      # 单 zone、单 scene：20 个进程
   GAME_SCENE_NODES=2 tools/local/start-slice.sh     # 区 1 再起一个 scene 节点 game-scene-2（cross-node 等场景用）；=3 再加 game-scene-3（evacuate、node-loss 用）
   GAME_ZONES=2 tools/local/start-slice.sh           # 再起区 2 的 game-scene-z2 与 game-gate-z2，共 22 个进程（battle-cross-zone、travel 与各场景的跨区步骤用）
   ```

   `GAME_ZONES`（1 / 2，缺省 1；只有 `start-slice.sh` 读，可与 `GAME_SCENE_NODES` 同用）= 2 时，在 `SERVICES` 的清单之外再起区 2 的两个实例：
   `game-scene-z2`（节点链路 21010、资产通道 21110、管理端口 18115）与 `game-gate-z2`（客户端 11010、管理端口 18123），其余进程两个区共用。
   区 2 的 scene / gate 节点号也是 1 号（节点号按区分配，与区 1 同号是有意的）。区 2 在区服列表里的状态由脚本跟着 `GAME_ZONES` 改——=2 时置为 OPEN（库里还没有就建出来），
   =1 时置为维护——脚本等 `GET /api/server-list` 反映出来才报「全部就绪（场景节点 N 个、区 M 个）」。所以回到单 zone 切片后区 2 显示 MAINTENANCE 是预期的；手工改过的区 2 状态下次启动会被覆盖。

2. 同一个 shell 里设置与game-login相同的 `GAME_LOGIN_DEV_PASSWORD`（不接受命令行口令）。movement瞬移段还需运维令牌 `GAME_ADMIN_TOKEN`，或从仓库根目录读取 `run/game-admin-token`；只在单scene节点切片运行：

   ```bash
   java -jar game-robot/target/game-robot-0.1.0-SNAPSHOT.jar smoke                       # 3 个账号 robot_java_0001..0003
   java -jar game-robot/target/game-robot-0.1.0-SNAPSHOT.jar smoke --count 10
   java -jar game-robot/target/game-robot-0.1.0-SNAPSHOT.jar smoke --zone 2              # 双 zone 切片（GAME_ZONES=2）：区 2 能登录、进场
   java -jar game-robot/target/game-robot-0.1.0-SNAPSHOT.jar movement                    # 每次新账号 robot_java_mv<时间标签>_a / _b
   java -jar game-robot/target/game-robot-0.1.0-SNAPSHOT.jar movement --expect-jump correct
   java -jar game-robot/target/game-robot-0.1.0-SNAPSHOT.jar --help
   ```

3. 停：`tools/local/stop-slice.sh`。

Windows 注意：

- 若报 `failed to open a new selector` / `Unable to establish loopback connection`，是 JDK 的 NIO 选择器在临时目录建 Unix 域套接字失败，
  加 `-Djdk.net.unixdomain.tmpdir=<一个短的纯 ASCII 目录>`（例如仓库的 `run/jtmp`），或经 `JAVA_TOOL_OPTIONS` 传入。
- Git Bash 里中文乱码时加 `-Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8`。

## 参数（命令行优先于环境变量）

| 选项 | 环境变量 | 缺省 | 说明 |
|---|---|---|---|
| `--gateway` | `GAME_ROBOT_GATEWAY` | `http://127.0.0.1:18081` | game-gateway 地址 |
| `--zone` | `GAME_ROBOT_ZONE` | `1` | assign-gate 的 `zone_id` |
| `--prefix` | `GAME_ROBOT_ACCOUNT_PREFIX` | `robot_java_` | 账号前缀，须在 game-login 的 `dev-account-prefixes` 白名单里（缺省 `robot_` / `dev_`） |
| `--count` | `GAME_ROBOT_COUNT` | `3` | smoke 账号数 |
| `--run-tag` | `GAME_ROBOT_RUN_TAG` | 当前时间（36 进制） | movement 账号标签；固定它可复用账号，但跳跃会移走 A 的存档位置，复用时 A、B 可能不再同处出生点 |
| `--connect-timeout-ms` | `GAME_ROBOT_CONNECT_TIMEOUT_MS` | `5000` | HTTP 与 TCP 建连 |
| `--request-timeout-ms` | `GAME_ROBOT_REQUEST_TIMEOUT_MS` | `15000` | 握手 / 48 / 14 / 26 / 77 各自等应答；movement 里 A 断开后等 51 |
| `--enter-scene-timeout-ms` | `GAME_ROBOT_ENTER_SCENE_TIMEOUT_MS` | `15000` | 发出 26 后等 79 |
| `--observe-timeout-ms` | `GAME_ROBOT_OBSERVE_TIMEOUT_MS` | `2000` | 每条移动输入后B收到133（66旁证），瞬移130、跳跃137与视野消息 |
| `--expect-jump` | `GAME_ROBOT_EXPECT_JUMP` | `auto` | `auto` 纠偏或 fail-open 都接受 / `correct` 必须回 137 / `accept` 必须原样接受 |

| `--scene-admin-url` | `GAME_ROBOT_SCENE_ADMIN_URL` | `http://127.0.0.1:18104` | A所在的game-scene节点管理端口；movement只在单节点切片运行 |
| `--expect-dev` | `GAME_ROBOT_EXPECT_DEV` | `allow` | movement瞬移段：allow完整执行，deny只核对403；两者均需运维令牌 |
| `--afk-probe` | `GAME_ROBOT_AFK_PROBE` | `false` | 另跑0.3m/s起步、静默约30s的挂机停推探针；可写开关或true/false |

上表只列 smoke / movement 用到的选项；其余子命令的选项（管理端口地址、`--expect-dev`、`--slow`、`--crash-*` 等）以 `--help` 为准，
battle-settle、battle-smoke / match-activity / match-5v5（`--match-admin-url`）、battle-cross-zone 与 travel（`--visit-zone`、`--dwell-ms`、`--travel-scene-config`）、
team / guild / reconnect 的跨区步骤（`--cross-zone`、`--team-cross-zone`）与 rollback 用到的在下面各自的小节里说明。

退出码：`0` 全部检查通过；`1` 有检查失败或流程中断；`2` 参数错误。

## 场景与断言

下面只展开其中几个场景；全部子命令的一行说明与前提以 `--help` 为准。

**smoke**（N 个账号并发，间隔 50ms）：assign-gate → TCP → 首帧握手 → Login(48) → 没角色就 CreatePlayer(14) → EnterGame(26) →
15s 内收到带 `scene_info`（配置号、场景号非 0）的 79 → ListSkills(77) 非空 → 关 TCP。
登录阶段按 `error_message` **是否存在**判失败（robot 契约 §3.4 第 3 条）；26 回的 `player_id` 必须等于请求；
进游戏撞上 2005（同一角色的另一次进游戏还在途）等 1s 重试，最多 4 次；归属还没释放时服务端先受理、替客户端等，表现为 79 晚到。逐账号打印各步耗时。

**movement**（两个新账号，单scene节点；批次2.10，`movement-broadcast-spec.md` §11.6）：

前提是A、B同场景且相邻；`--scene-admin-url`必须指向A所在节点。需要运维令牌（`GAME_ADMIN_TOKEN`或仓库根下的 `run/game-admin-token`），
包括 `--expect-dev deny`。本机没有中间件时只能跑编解码与判定逻辑单测，不能把它们当作端到端验收。
当前Java已有导航裁决：测试行走路线、当前位置沿+x的50m瞬移目标以及目标附近1m必须可走；若被墙或地图边界裁决，报告会失败，不绕过导航。

1. **行走**：A每250ms发送MoveStart→MoveSync×3（最后30m/s）→MoveStop，B收到A场景实体号的133。
   按既有合并规则配回输入，逐位核对位置、FACING、截断到10m/s的速度、move_state和UTC毫秒；信封id=0。
   B的133条数不多于输入数，A不收自己的133/135，停止后1s无额外133。原66的配对、路径、朝向、停止静默与不回自己断言全部保留。
2. **重登**：A断开，B收旧实体51；A重登位置仍为停止点，A和B的新实体21都带FACING。静止目标1s内没有133/135补发。
3. **瞬移**：`allow`经 `POST /admin/scene/player/teleport` 把A挪到沿+x的50m处，核对A的130→含B的64、B含A的64。
   130的entity、逐位location、rotation、reason=3、input_seq=0、信封id=0都检查。收到130立即从旧位置发132，不应收到137；
   再从实际130落点+1m发131，不应收到137。返回B附近后A收130→47、B收带正确位置朝向的21，没有静止133/135；
   再从第二条130的实际location出发走一步，核对两条输入对应的133。robot始终记住130落点，后续上报从该点出发。
   `deny`只核对管理口403，跳过瞬移其余步骤；缺令牌、HTTP错误或tip失败会记失败并继续跳跃段。
   tip1004明确提示管理端口指错节点。单节点与可走点前提不满足时不把失败当成通过。
4. **跳跃**：从瞬移后停止点（瞬移跳过/失败则从重登21位置）发送起步、250ms后上报前跳200m。
   137需回显input_seq、水平偏差>0.5m、UTC毫秒与信封id=0；robot服从裁决发131，再重登核对落盘位置。
   Java有位移令牌桶与导航裁决，建议 `--expect-jump correct`；原有 `auto / accept` 模式保留。

可选 `--afk-probe` 在跳跃前另跑：A仅发一条0.3m/s起步后保持连接静默，B应只收到起步133和约30s（600帧）后速度为零的133，
停止位置约前进9m，期间未离开B视野，A不收自己的移动条目。这会多耗30多秒；当前Unity无新样本1s后会自己停画面外推，
**服务端第30s的停推必须以robot收包断言为准**，不能凭肉眼提前停止判断。

**cross-node**（批次 5.2 跨节点换图与归属交接，scene-handoff-spec §10.8；三个新账号 `前缀 + xn + 标签 + _1 / _2 / _3`）。
前提：两个 scene 节点、per-node 覆盖、每图每节点一个频道（本机切片缺省），这样「同图不同 `scene_id`」即不同节点：

```bash
GAME_SCENE_NODES=2 tools/local/start-slice.sh      # 第二个 scene：game-scene-2，链路 21001、资产通道 21101、管理端口 18114
java -jar game-robot/target/game-robot-0.1.0-SNAPSHOT.jar cross-node
```

1. 落位：账号 1、2 用 79 的 `scene_id` 判断是否同场景，同场景就让账号 2 发 LeaveGame 断开、等 6 s（节点目录 5 s 刷新）后重登，至多 4 次；
   再登账号 3，它与谁同场景谁当 A（它当留在 S_A 的观察者 C），另一个当 B（在 S_B）。
2. A 发 63 `{scene_id = S_B}`：应答 `{0}` 且先于 79；79 是 S_B，自己的 21 换了新实体号、同图保留坐标（D10），收到含 B 的 47；
   B 收到 A 的 21；C 收到 A 旧实体的 51；A 没收到 23。
3. A 在 S_B 上走两步，B 收到 A 的 66；A 发 77 有应答（源节点已移除实例，能答的只有目标节点）。
4. A 断开后立即重连，回到 S_B 原实例、原位置，实体号不变；B 没收到 A 的 51 和 21。
5. A 发 63 换回 S_A，断言同第 2 步（C 收 21、B 收 51）。
6. A 发 63 `{scene_id = 不存在}`：应答 `{0}` 后收到 23 `{3023}`，没有 79，A 留在原地、77 照常应答。
7. A 连发两条 63 `{S_B}`：第一条 `{0}`、第二条 3014，最终恰好一条 79。
8. 顶号：从另一条连接进 A，旧连接收到 23 `{2017}`（gate 必须已把会话的归属代次换成交出后的那一代），新连接回到 S_B 原实例。

**evacuate / evacuate-nowhere / evacuate-shutdown / node-loss**（场景节点疏散与丢失，scene-drain-spec §11.6；新账号 `前缀 + ev + 标签 + _1 … _4`）。
前提：同 cross-node，另要 game-data 与运维令牌（`GAME_ADMIN_TOKEN` 或 `run/game-admin-token`）。谁在哪个节点上按 `GET /admin/scenes/{区}` 的频道表认。
区里已经有节点在疏散（或留着旧标记）时整个不跑、什么都不写；自己打的标记在结束时（含中途失败、Ctrl-C）撤掉。

```bash
GAME_SCENE_NODES=2 tools/local/start-slice.sh
java -jar game-robot/target/game-robot-0.1.0-SNAPSHOT.jar evacuate
java -jar game-robot/target/game-robot-0.1.0-SNAPSHOT.jar evacuate-nowhere   # 期间全区没有接客的节点，不要与别的场景同时跑
tools/local/fault-drill.sh evacuate-shutdown                                 # 要停 / 要杀节点的两个由脚本编排，见下面「故障演练」
tools/local/fault-drill.sh node-loss
```

- `evacuate`：A、B 放到节点号最大的节点，C 放到第二大的、同一张图 → 打疏散标记 → A、B 在 10 s 内各收到一条不是自己发起的 79：同图、别的节点、新实体号、坐标不变，
  没有 23、没有断线，C 收到他们的 21 → A 走两步 C 收到 66，43 / 54 正常应答、63 指向当前场景回 3008 → 新号 D 不落那个节点、运维接口显示 `evacuated=true` →
  撤销后它拿回这张图的频道，D 换得过去。
- `evacuate-nowhere`：A 所在的节点最后疏散，不带 `force` 回 409、带 `force` 打上 → 8 s 内没有 79、没有 23、不断线，77 照常应答 → 全部撤销后有频道接客、新号照常进场。
- `evacuate-shutdown`：落好位往 `--crash-state` 写 `{"node_id":N}`，至多等 3 分钟外部把那个节点正常停掉；A、B 看到的同 `evacuate`。
- `node-loss`：同样写状态文件，等外部强杀；A、B 收到 23 `{1003}` 后被断开、C 不受影响；重登只点一次，40 s 内落到还在的节点的同一张图、原来的位置。

**battle-settle**（批次 6.3 scene 侧战斗冻结与结算应用，scene-battle-spec §13.8；两个新账号 `前缀 + bs + 标签 + _a / _b`：A 参战、B 同场景观察）。
它不经匹配：备战与建房经 game-battle 的 dev 接口 `POST /admin/battle/dev/gather` 走 scene 的真实备战（场景要「只备战不建房」和可控的建房时机；
这类房间不发对局结果、不进评分）。经真排队开局的端到端见下面的 battle-smoke（批次 6.4）。
前提：切片带 game-battle、game-team 与 game-scene，dev 运行模式，运维令牌（环境变量 `GAME_ADMIN_TOKEN`，或切片脚本生成的 `run/game-admin-token`——
所以要从仓库根目录运行）；读 `--table-dir` 的 World / Skill / Item 表。

```bash
java -jar game-robot/target/game-robot-0.1.0-SNAPSHOT.jar battle-settle
java -jar game-robot/target/game-robot-0.1.0-SNAPSHOT.jar battle-settle --slow
# 多 scene 切片（GAME_SCENE_NODES=2 tools/local/start-slice.sh）：在跑的节点的管理端口都给上（第三个是 18124）
java -jar game-robot/target/game-robot-0.1.0-SNAPSHOT.jar battle-settle --scene-metrics-url http://127.0.0.1:18104,http://127.0.0.1:18114
```

| 选项 | 环境变量 | 缺省 | 说明 |
|---|---|---|---|
| `--battle-admin-url` | `GAME_ROBOT_BATTLE_ADMIN_URL` | `http://127.0.0.1:18112` | game-battle 管理端口（dev 接口与指标） |
| `--scene-metrics-url` | `GAME_ROBOT_SCENE_METRICS_URL` | `http://127.0.0.1:18104` | game-scene 管理端口（抓指标）；可给逗号分隔的两个地址（双 scene 切片的两个节点），第 13 步按节点之和判定 |
| `--expect-dev` | `GAME_ROBOT_EXPECT_DEV` | `allow` | `deny`（game-battle 以 prod 运行）：只跑第 2 步，并核对 gather / 取消接口回 403 |
| `--slow` | `GAME_ROBOT_SLOW` | `false` | 另跑慢用例：第 5 步的备战到期（约 70 s）、第 9 步离线结算越过重投窗口（房间结束后再等 130 s）；写 `--slow` 即 true |
| `--crash-window` | `GAME_ROBOT_CRASH_WINDOW` | `none` | 故障变体：`scene-after-150` / `battle-after-store`，见下一小节 |
| `--crash-phase` | `GAME_ROBOT_CRASH_PHASE` | `arm` | 故障变体的阶段：`arm` / `verify` |
| `--crash-state` | `GAME_ROBOT_CRASH_STATE` | `run/battle-crash-window.state` | 故障变体的状态文件 |

步骤编号同规格 §13.8；实际执行次序是 1 → 2 → 3–4 → 5 → 12（前半）→ 11 → 6–7 → 8 → 9 → 10 → 13：

1. 准备：A、B 进同一场景；A 用 GM 187 领宝宝并 183 出战、194 接任务 12。
2. 大厅连接上发 149 / 140 / 162 / 165 → 每条回带请求 id 的信封 1003（2026-10-15 起，原为 23 `{1003}`），不断连。
3. 只备战：快照逐项核对；B 在备战那一刻收到 A 速度 0 的 66。
4. 在途闸（PREPARING）：63 → 3023、168 → 25011、185 / 187 → 26008、192 → 1005、84 → 7004、B 对 A 放 84 → 7002，173 与 194 照常，
   134 静默丢，再备战 → 1006。
5. 取消：闸立即解除、再取消幂等、再备战成功后取消；`--slow` 另跑备战到期（reaper 只摘冻结，锁留到备战 TTL）。
6. 完整一局：dev gather 建房 → 大厅 177 后 143 → 直连握手 → 断开大厅重登收到 144 且 63 仍 3023 → 补签重连直连 → 162 挂机打完 → 直连 150；
   大厅随后 184（有宝宝条目时）先于 150，大厅 150 与直连那份逐字段相同。
7. 结算效果：各币种增量 = 结算条目（银两按大厅 150 的 silver_gain，且赢了必有经验与银两）、背包按掉落 / 消耗变化、气血、宝宝气血、任务 12 可领并领取、重复领取被拒；闸解除，锁已放（2 s 内再备战成功）。
8. 重登不重发：金币、背包、任务原样，10 s 内没有第二条 150。
9. 离线结算：开局挂机后立即断开大厅与直连，等房间打完（`--slow` 再等过重投窗口）→ 登录收到 150、金币只增一次。
10. 确认后销毁：FIGHTING 拒绝取消、销毁后没有 150、63 一直 3023，直到期限 + 10 s 宽限后 reaper 判废。
11. 与跨节点换图互斥——**只在双 scene 切片上跑**：PREPARING 时 63 指向另一节点上的同图频道 → 应答就是 3023（不是 3014），A 留在原地；
    取消后同一条 63 跨节点成功。目标取 B 登录时所在的频道；`--scene-metrics-url` 给了两个地址（= 声明双 scene 切片）而 A、B 恰好同频道时，
    另用探针账号 `_c` 落位。找不到另一个节点上的频道：声明了双 scene 判失败，否则跳过并写一条观察记录。
12. 队伍视图——**需要 game-team**：A 建单人队，`in_battle` 备战前 false → 只备战后 true → 取消后 false；第 6 步确认之后 true、
    第 7 步销账放锁之后变回 false（后两次嵌在第 6–7 步里采样，失败记在第 12 步名下）。
13. 指标：scene 的结算应用 / 销账放锁有增长，在途闸 enter_scene / attribute / pet / bag_sort / skill / move 逐个有增长；battle 发件箱
    `acked` 有增长、`exhausted` 不变。**双 scene 切片要把两个节点的管理端口都给 `--scene-metrics-url`**：A 落在哪个节点不确定，
    第 11 步之后还会换到另一个节点；只给一个地址而增量不达标时，记一条写明原因的失败。scene 指标开头或结尾没抓到时这几组不判，只写观察记录。

结尾在观察记录里写一行汇总：全部通过是 `BATTLE_SETTLE_OK battle_id=… gold=… mission=… relogin=… offline=…`（后两项取 `ok` / `skip`），
否则是 `BATTLE_SETTLE_FAIL step=…`——失败的步骤名，逗号分隔，按第一次失败的先后（`1`、`2`、`3-4`、`5`、`5-slow`、`6-7`、`8`–`13`、
`prod-403`，流程中断记 `流程`）。退出码照常是 0 / 1 / 2。

**battle-settle 故障变体**（scene-battle-spec §13.8「故障变体」）：kill -9 的两个崩溃窗口，各用一个新账号。robot 只做客户端的两段——
`--crash-phase arm` 打到断点、在断点处原子地写出状态文件，`--crash-phase verify` 在进程重启之后读状态文件、重登核对；
杀进程与重启由 `tools/local/battle-crash-window.sh` 编排，一般不直接调 robot。在仓库根目录执行：

```bash
tools/local/battle-crash-window.sh scene-after-150      # 大厅收到 150 之后立即 kill -9 game-scene → 重启 → 重登核对
tools/local/battle-crash-window.sh battle-after-store   # 结算落库之后、大厅 150 之前 kill -9 game-battle → 等 scene 的 rescue → 重启 → 重登核对
tools/local/battle-crash-window.sh scene-after-150 --with-scene-manager   # 同一断点把 game-scene-manager 也 kill -9，重启时先起它
tools/local/battle-crash-window.sh <变体> --dry-run     # 只检查前置、打印将要做的事；不跑 robot、不杀进程
tools/local/battle-crash-window.sh <变体> --no-restart  # 杀掉之后不重启、不跑 verify（之后要自己把切片整片重启）
tools/local/battle-crash-window.sh <变体> -- --run-tag t1   # 「--」之后的参数原样传给 robot 的两次调用
```

前置（缺一样就在动手之前以退出码 2 退出，什么都不杀）：

- 切片是 `start-slice.sh` 起的、正在跑，dev / test 运行模式；scene 的 reaper 间隔是切片缺省的 2 s（battle-after-store 等的就是它）。
- 在启动切片的同一个 shell 里执行，或导出同一组环境变量：重启出来的进程读的是脚本的环境。切片脚本生成的四个秘密从 `run/` 下的文件读回。
- 已执行 `./mvnw -DskipTests install`。game-robot 的旧包会被拒绝：帮助里要认 `--crash-window`，帮助里报的判定版本 `[crash-window-rev=N]`
  要等于脚本的 `ROBOT_CRASH_REVISION`，jar 不能比 game-robot 的源码 / pom 旧。
- `scene-after-150` 只支持单 scene 切片（`GAME_SCENE_NODES=1`）；`battle-after-store` 哪种切片都行，不止一个 scene 节点在跑时脚本把它们的
  管理端口都传给 `--scene-metrics-url`。
- 要重启的写库进程（`scene-after-150` 的 game-scene、`--with-scene-manager` 的 game-scene-manager）的启动授权没用过：每次启动要一份新的，
  先换好 `$MMORPG_SQL_BOOT_CATALOG_DIR/<实例名>.env`；用过了的在动手之前就拒绝。
- 双 zone 切片（`GAME_ZONES=2`）上两个变体照常能做，但只在区 1 上做：robot 必须登录区 1（缺省）；「--」之后给了 `--zone`、或设了 `GAME_ROBOT_ZONE` 而取值不是 1 的，同样在动手之前拒绝。
  区 2 的两个实例（`game-scene-z2`、`game-gate-z2`）脚本不杀、不重启、不检查。

脚本的退出码：`0` 两个阶段都通过；`1` 有检查失败或流程中断；`2` 用法错误或前置不满足。robot 的输出在
`run/logs/battle-crash-window-{arm,verify}.log`，被杀进程的日志归档到 `run/logs/archive/<脚本启动时刻>/<实例名>.log`。robot 没到断点就退出、
或等断点超时（300 s）时，脚本不杀任何进程。

robot 每个阶段结尾写一行 `BATTLE_CRASH_OK variant=… phase=… battle_id=… outcome=…` 或 `BATTLE_CRASH_FAIL variant=… phase=… step=…`。
`outcome` 写明这一次落在了哪一种（没有结局可写的阶段是 `-`）：

| 变体 | outcome | 含义 |
|---|---|---|
| `scene-after-150` | `recovered` | kill 落在「已应用、还没落盘」：重登后进场恢复按待结算记录重放，恰好一条 150 |
| `scene-after-150` | `durable` | kill 落在落盘之后：重登不重发 |
| `battle-after-store` | `rescued` | 大厅 150 不早于期限 + 10 s 到达：scene 的 reaper 读到待结算记录并应用。只有它算通过 |
| `battle-after-store` | `early` / `missing` | 150 在期限 + 10 s 之前就到了 / 一直没等到：arm 阶段自己失败，verify 读到这样的状态文件停在 `state` 步，不会写 OK |

`scene-after-150` 落在哪一种由时序决定，脚本只保证尽快杀；两种都要求金币恰好增一次，重登后收到 ≥ 2 条本局的 150 判失败（重复应用）。
`battle-after-store` 的「落库之后、投递之前」在 battle 进程里只有几毫秒，从进程外杀不中：robot 先用 GM 94 封禁自己的金币获取，让首投被 scene
延后（零副作用），把「已落库、未应用」的状态撑到 battle 被杀，然后用 95 解封，等 reaper 在期限 + 10 s 时应用。
两个变体都拿金币当「恰好一次」的见证：这一局必须打赢且结算里有银两，否则 arm 停在 `fight` 步、不写状态文件，脚本不杀任何进程。

**故障演练**（`tools/local/fault-drill.sh`；前三项对应 mmorpg `tools/scripts/fault_drill_*.ps1`）：强杀或正常停一个服务再补起，看玩家能不能接着玩。
前三项的客户端用 mmorpg 仓的 Go 机器人（`robot/` 的 `mode: fault-drill`，客户端契约两版相同，脚本自己编译）；后两项用本模块的同名子命令。在仓库根目录、启动切片的同一个 shell 里执行：

```bash
tools/local/fault-drill.sh scene-restart       # 强杀玩家所在的场景节点；切片用 GAME_SCENE_NODES=2 起
tools/local/fault-drill.sh gate-orphan-lease   # 强杀 gate
tools/local/fault-drill.sh battle-crash        # 建房前 / 中 / 后 × 是否同时重启 match，六格；--points、--match-restart 只跑其中几格
tools/local/fault-drill.sh node-loss           # 强杀一个场景节点、先不补起；切片至少两个场景节点
tools/local/fault-drill.sh evacuate-shutdown   # 正常停一个场景节点（Windows 上用签名停机，别处 SIGTERM）；切片至少两个场景节点
```

| 演练 | 要看到的 | 走不到就不算（退出码 2） |
|---|---|---|
| `scene-restart` | gate 断开留在线上的连接；玩家重登只发一次 EnterGame 就进场，没有「进场失败」提示，login 没有拒绝行 | login 没有替玩家等过归属：被杀节点 30 秒的租约已经到期 |
| `gate-orphan-lease` | 场景服把玩家放进断线保留；玩家经补起的 gate 一次进场 | login 没有等过：场景服 25 秒的保留窗口已过，自己先让出了 |
| `battle-crash` | 被击中的那一局因 `INSTANCE_GONE` 作废（补起就绪后 75 秒内；建房中又重启 match 的再加 120 秒工作租约），玩家 60 秒内重新开出一局并打完，开过的局没有冻着的 | — |
| `node-loss` | 节点上的 A、B 收到 23 {1003} 后被断开，别的节点上的 C 不受影响；A、B 重登只点一次，40 秒内落到还在的节点的同一张图、原来的位置 | — |
| `evacuate-shutdown` | A、B 不断线、没有 23，各收到一条不是自己发起的 79 换到别的节点，接着走动 C 看得见；进程随后自己退出 | — |

退出码 0 通过、1 不符合期望或环境没备好、2 没走到要演练的路径。最后一行 `FAULT_DRILL_PASS|FAIL|INCONCLUSIVE …`，日志与机器人的阶段文件在 `run/fault-drill/<演练>-<时刻>/`。
前置（Go、mmorpg 仓的位置、强杀写库进程前要备好的启动授权）与和 mmorpg 不同的地方写在脚本文件头；判定在 `tools/local/lib/fault-drill-verdicts.sh`，
只吃日志文本，用例 `tools/local/tests/fault-drill-verdicts.sh`（`SliceScriptsTest` 带起来，不起服）。

**压测对比**（`tools/local/stress-report.sh`；对应 mmorpg `stress_snap.ps1` + `stress_summarize.ps1`，指标名换成 Java 的）：抓各进程的 `/actuator/prometheus`，
把改动前后两次压测排成「改前 / 改后」两列。没有这张表，不要说性能变好了。压力用 mmorpg 仓的 Go 机器人给（客户端契约两版相同，本模块不另写压测机器人）：

```bash
GAME_GATEWAY_RATE_LIMIT_ENABLED=false tools/local/start-slice.sh   # 网关按 IP 限流，一台机器起几百个号会被挡住
# mmorpg 仓 robot/ 目录：把 etc/robot.stress-200.yaml 复制一份、gateway_addr 改成 http://127.0.0.1:18081，go run . -c <那一份>；Ctrl-C 结束
tools/local/stress-report.sh snap run/stress/before                # 人都进来、压力稳定后抓一次；中间隔几分钟再抓；结束前抓最后一次
tools/local/stress-report.sh snap run/stress/after                 # 改完重起切片，同一份配置、同样时长再来一遍
tools/local/stress-report.sh compare run/stress/before run/stress/after
```

每秒、均值、p99 都是一次压测里最后一次快照减第一次，中途重启过的进程算不出来（退出码 2）；`n/a` 是没有这条序列，不是 0。
Go 机器人的 `stress` 档只放技能和换场景，不走动，压不到视野与移动广播。

**battle-smoke**（批次 6.4 匹配端到端 + 批次 6.5 观战段，match-spec §15.5、spectate-spec §10.7；对应基线 `robot/battle_smoke_scenario.go`——匹配段是它的 A 侧，
观战段是它的 B 侧——另加排队语义、补签、1V1 评分、切磋，以及重看、观众补签、观战中排队、开局清退）。匹配段三个新账号 `前缀 + bm + 标签 + _a / _b / _c`（A / B / C），
观战段另用四个 `_w / _x / _y / _z`（SA 参战、SB 指定观战、SC 列表与随机观战、SD 第二局参战），两段互不牵连。全程经 gate → game-match 真排队，不用 dev 建房接口；评分与指标经 game-match 的管理端口读。
前提：切片带 game-match、game-battle 与 game-scene，Kafka 就绪（评分靠 game-battle 发的对局结果），dev 运行模式，运维令牌（同 battle-settle：环境变量
`GAME_ADMIN_TOKEN` 或切片脚本生成的 `run/game-admin-token`，所以要从仓库根目录运行）。单 zone 切片即可；双 zone 切片上照常在区 1 跑。

```bash
java -jar game-robot/target/game-robot-0.1.0-SNAPSHOT.jar battle-smoke
java -jar game-robot/target/game-robot-0.1.0-SNAPSHOT.jar battle-smoke --match-admin-url http://127.0.0.1:18113
```

| 选项 | 环境变量 | 缺省 | 说明 |
|---|---|---|---|
| `--match-admin-url` | `GAME_ROBOT_MATCH_ADMIN_URL` | `http://127.0.0.1:18113` | game-match 管理端口：dev 接口 `GET /admin/match/dev/rating/{pid}`、`POST /admin/match/dev/activity-battle` 与指标；battle-smoke / battle-cross-zone / match-activity / match-5v5 共用 |

两套步骤编号不合并：观战段用 S0–S13，匹配段沿用 6.4 的第 1–12 步（原第 10 步——6.4 期间 163 / 164 的临时应答——已随观战落地删除）。实际执行次序：
第 1 步前半（核对运维令牌、抓 game-match 指标作基数）→ 观战段 S0–S11 → 第 1 步后半（A、B、C 登录）→ 第 2–9 步（S12 的两半都在第 9 步里）→ 第 11 步 → S13。
结果行里的步骤名一律小写（括号里的就是）。

观战段（四个号在这一段结束时就 LeaveGame 下线）：

- S0（`s0-login`、`s0-list`、`s0-preclean`）：SC 发 164 `{limit = 0}` → 条数 ≤ 20、`created_at_ms` 不增、都没过期（创建不到 360 s；对 robot 本机时钟两头各留 5 s）。
  随后**预清理**（只记观察、不参与判定）：已结束的战斗会在列表里留到创建满 360 s，前几遍留下的残留场会让 S8 的随机观战一再扑空——每轮发一条 164 `{limit = 50}` 加一条 163(0)（每次扑空都会懒剔除残留场），
  直到列表空了为止，至多 30 轮；挑中别人的活战斗就 165 退出并停止清理。
- S1（`s1-queued-watch`）：SA 发 157 `{mode = 4 PVE_SOLO, config = 1}` → 战斗 X → 直连、**不开自动**（屏障：X 靠 25 s 的回合超时活着，直到 S9 放行）；SA 自己发 163(X) → `{16014, 匹配中无法观战}`（持票，票据检查先于战斗锁）。
- S2（`s2-list`）：SC 发 164 `{limit = 50}`，X 在列表里（开局公告先于登记进索引，不在时每 1 s 重试、上限 5 s）：`mode = 4`、`battle_config_id = 1`、`player_names` = [SA 的角色名]、`created_at_ms` 落在发 157 到收到 177 之间（±5 s）；再发 `{limit = 1}` → 至多一条。
- S3（`s3-watch`）：SB 发 163(X) → 应答 `battle_id = X`、没有 `error_message`；大厅收到 177 `{role = 2}`，期限同 SA 的票、签名是 64 位小写 hex；直连上握手应答之后**紧跟** 161 `{observer_count = 1}`（冷却全空、没有 `self_items`）。
- S4（`s4-rewatch`）：SB 再发 163(X)（重看同一场）→ 成功；重推的 177 经**直连**到达（有活直连时大厅公告直写），与第一条逐字节相同，随后再一条 161；大厅上 1 s 内没有新的 177，直连上没有 166、连接没有被关。
- S5（`s5-reissue`）：SB 发 179(X) → assignment 与 177 逐字节相同（role 2）。
- S6（`s6-queue-watching`）：观战中的 SB 排一条凑不成局的 1V1（config = 900000 + 标签的低 16 位，本轮独有）→ 受理，直连上 1 s 内没有 166（只排队不清退）；再发 163(0) → 16014；发 148(该票) 之后 153 → NOT_QUEUED。
- S7（`s7-ghost`）：SC 发 163(不存在的 id) → `{16018, 该战斗不存在或已结束}`。
- S8（`s8-random`）：SC 发 163(0)（随机；16017 每 1 s 重试、上限 10 s）→ 成功、`battle_id ≠ 0` → 177 `{role = 2}` → 直连 161（挑中的是 X 时 `observer_count = 2`）→ 在直连上发 165：应答成功 → FIN，**没有** 166。
- S9（`s9-finish`）：放行屏障，SA 开自动打到 150；SB 的直连上 ≥ 1 条 158 → 166 `{FINISHED, outcome 同 SA 的 150}` → FIN；SB 的大厅连接上 139 / 158 / 161 / 166 都是 0 条（战斗帧只走直连）。
- S10（`s10-ended`）：SB 再发 163(X) → `{16018, 该战斗不存在或已结束}`；SC 的 164 里没有 X（上一条 163 已把它从索引里剔除）。
- S11（`s11-evict`）开局清退：SD 开 PVE 战斗 Z、直连不开自动；SB 观战 Z（直连收到 161）后去排 PVE_SOLO → Z 的直连上 10 s 内收到 166 `{ONGOING, REMOVED}` 后 FIN，大厅收到新战斗 W 的 177 `{role = 1}` / 143（清退不阻断开局）；
  之后 SD、SB 都开自动打完各自的局。四个号下线之前再等这两局的**大厅 150**（结算落到 scene 才推；上限是最后一条直连 150 之后 25 s，等不到只记观察）——否则参战者在结算应用之前离场，game-battle 要对着离线玩家重投约两分钟才放弃。
- S12 在匹配段第 9 步里，分两半：`s12-ready-residue`——**切磋开局之前**每 1 s 发一条 153，把 A 上一局 1V1 的 ready 票（开局成功后留 60 s；它在时 163 一律回 16014）等掉，直到 NOT_QUEUED；
  过了「第 8 步收到 177 的时刻 + 62 s」仍是 READY、或是 QUEUED / MATCHED 记一条失败后继续。`s12-in-battle`——切磋局里（A、B 开自动之前）A **只发一次** 163(0)，必须是 `{16015, 战斗尚未结束,无法观战}`，再见 16014 直接失败。
  不在切磋局里等 ready 票过期：切磋双方带着上一局 1V1 的结算血量进场，不开自动的切磋局可以只有 1 回合（25 s）。
- S13（`s13-metrics`，场景末尾）：game-match 指标本轮的增量——`game_match_watch_battle_total` 的 `outcome="ok"` ≥ 4（S3、S4、S8、S11）、`not_found` ≥ 2（S7、S10）、`queued` ≥ 2（S1、S6）、`in_battle` ≥ 1（S12）；
  `game_match_spectate_evictions_total{reason="enter_gather",result="removed"}` ≥ 1。

**屏障期的时间预算**：从 SA 收到 X 的 177 起，S1–S8 合计预算 30 s（正常约 6 s）。新号单人 PVE（Dungeon 1）最少打 7 回合，不开自动的 X 至少活 7 × 25 s = 175 s，预算比它短一个回合以上，脚本慢了先报的是超预算而不是「X 提前结束」。
第一次超出记一条 `step=s<n>-budget` 的失败，之后照常往下跑；S2–S9 每步开始前看 SA 的直连，X 已经出了 150 或连接已关 → `step=s<n>-x-ended-early` 并中止观战段（匹配段照常跑）。
等观众票 177 与 161 各 15 s，等收尾 166 300 s（一局的最长时长）。不在 robot 里验的：16016（只在真并发下出现）、16017 的「全服没有可观战战斗」、16019，由 game-match 的组件测试覆盖。

匹配段：

1. 登录（`1-login`）：A、B、C 进场；A 发 153 → NOT_QUEUED，两个秒数都是 0。
2. 拒绝码（`2-reject-codes`）：157 `{mode = 2}` → 16002、`{mode = 5, config = 2}` → 16003；`error_code == error_message.id`、`parameters[0]` 逐字节、不带票号。
3. 排队与取消（`3-queue-cancel`）：1V1 入队拿到票 T → 再排 16001 且带 T → 153 QUEUED → 148(`"stale"`) 1 s 内无回包、仍 QUEUED → 148(T) 无回包、153 → NOT_QUEUED。
4. PVE_SOLO（`4-pve-solo`）：157 `{mode = 4, config = 1}` 受理 → 大厅**先 177 后 143**、同一 battle_id、票据签名形状、`expire_at_ms` ≈ 发起时刻 + 300 s（±5 s，对 robot 本机时钟）→ 153 是 MATCHED 或 READY。
5. 补签（`5-reissue`）：A 发 179 → assignment 与 177 逐字节相同；非成员 C 发同一局 → 1005、无票；不存在的局 → 1005 `该战斗不存在或已结束`。
6. 直连（`6-direct-fight`）：A 凭补签的票直连 → 战斗中再排 → 16000 → 开挂机（162 的应答必须无错误）打到 150：SIDE_A_WIN、settlement 指向本局本人、回合数 ≥ 1 → FIN。
7. 再排（`7-requeue`）：A 立即再排 PVE_SOLO——结算落地之前的 16000 按过渡态重试，**不得**出现 16001（ready 残留必须已自愈）→ 第二局同样直连、开挂机打到 150 后 FIN；旧局的 179 → 1005。
   **第二局只要求「打完」，不断言胜负**：150 的外层与 settlement 一致、是胜 / 负 / 平之一、指向本局本人、回合数 ≥ 1。血量随上一局的结算带进下一局、种子每局随机，同一个号的第二局阵亡是合法结果
   （阵亡后 scene 在结算时原地复活，后面的步骤不受影响）；基线 robot 也只对第一局断言胜利。
8. 1V1 与评分（`8-pvp-rating`）：A 的受理应答回来之后 B 再排（A 是锚点）→ 两人同一 battle_id、A 在 0 队 B 在 1 队 → 都挂机打到 150 → 10 s 内经 dev 评分接口查到 games 各 + 1；
   胜负且不满 30 回合时两人的增量互为相反数、|Δ| = 16，平局或打满 30 回合时都是 0。
9. 切磋（`9-challenge`）：挑战自己 16007 → A 挑 B，B 收到 156（发起者、账号名、过期时刻 ≈ 现在 + 60 s）→ C 挑 B 16011 → C 应答别人的邀请 16013（不消费）→ B 拒绝，只有 A 收到 154 false →
   B 再应答同一条 16012 →（S12 前半：先用 153 把 A 的 ready 票等掉）→ A 再挑、B 接受 → 双方 154 true 与同一局的 177 / 143 → 开自动之前 C 挑 A → 16009、A 发一次 163(0) → 16015（S12 后半）→ 打完 → C 下线后 A 挑 C：越过过渡态 16010 直到 16008。
10. （已删除：6.4 期间这里断言 163 → in-band 1006、164 → 空列表的临时应答；观战的 match 侧随 6.5 落地，改由上面的观战段覆盖。）
11. 指标（`11-metrics`）：抓 game-match 的 `/actuator/prometheus`，按**本轮的增量、带标签**断言——`game_match_gathers_total{outcome="success"}` 按模式 PVE_SOLO ≥ 2、1V1 ≥ 1、PVP_CHALLENGE ≥ 1；
    `game_match_battle_ticket_reissues_total{result="ok"}` ≥ 1；`game_match_challenges_total` 的 invite / ok ≥ 2、respond / declined ≥ 1、respond / accepted ≥ 1；`game_match_rating_updates_total{outcome="applied"}` ≥ 1。

结尾在报告之后写一行汇总（第 12 步）：全部通过是
`BATTLE_SMOKE_OK battle_id=… a_turns=… a_direct_turns=… pvp_battle_id=… challenge_battle_id=… spectate_battle_id=… b_spectate_turns=… b_direct_spectate_turns=… removed_ok=1 s12_ready_residue=0|1`，
否则是 `BATTLE_SMOKE_FAIL step=<第一条失败检查所在的步骤> reason=<检查名：细节>`（步骤名小写：`s3-watch`、`s5-budget`、`7-requeue`……）。退出码照常是 0 / 1 / 2。
后五个字段是观战段的：`spectate_battle_id` 是战斗 X；`b_spectate_turns` / `b_direct_spectate_turns` 是 SB 在 X 上收到的观众回合帧数（观战帧只走直连，两个数相同；字段名同基线）；
`removed_ok` 是 S11 的开局清退是否按预期发生；`s12_ready_residue` 是「切磋开局之前的 153 见到过 READY」（A 上一局 1V1 的 ready 票那时还没过期），0 与 1 都正常，只是观察值。

节奏与注意（match-activity、match-5v5 与 team 的开战段同样适用）：

- gate 对 match 的十个号都按缺省每秒 3 条限频，同一会话相邻请求隔 400 ms；过渡态（157 的 16000、152 的 16010 / 16009、211 的 4025 / 4026）每 1 s 重试、上限 20 s；等开战 30 s、等终局 300 s（一局的最长时长）。
  一次全失败的 battle-smoke 可能要几分钟才出结果。观战段让一遍正常的 battle-smoke 多出约 2–4 分钟（X 要靠回合超时活过 S1–S8、S11 另打两局单人 PVE、S12 前半可能等 ready 票过期至多几十秒），外层脚本对单个场景设了时限的要放宽。
- 各阶段独立：前一阶段中断时记失败并继续后面的阶段；收尾时给还连着的排队者各发一条 148(`""`)，免得中断的那一步把 6 小时的排队票留在队列里。
- 1V1 / 5V5 的 config 0 队列全服共享：切片上同时有别的排队者时，第 3 / 8 步或 match-5v5 会失败。battle-smoke 里只有第 6 步（新号的第一局 PVE）断言 SIDE_A_WIN，数值表调整后可能要放宽；
  第 7 步的第二局只要求打完（见上）。可观战索引也是全服共享的：切片上有别人的活战斗时，S8 的随机观战可能挑中别人的局（照常通过，只是 `observer_count` 不按 X 核对）。
- 场景的单元测试跑在按规格手写的本机假服务端（`FakeMatchWorld`）上，它不依赖 game-match，不是服务端行为的证明；服务端行为的证据是活切片上的运行。

**battle-cross-zone**（批次 6.5 跨区 1V1，spectate-spec §10.8；对应基线 `robot/battle_smoke_cross_zone_scenario.go`，补上它的几处弱点并加跨区观众与第二局；
三个新账号 `前缀 + xz + 标签 + _a / _b / _c`）。A 经 `--zone` 的 gate 登录，B 与观众 C 经 `--visit-zone` 的 gate 登录；game-match 与 game-battle 不分区，两个区的 gate 把匹配请求转给同一组 game-match。
前提：**`GAME_ZONES=2` 的切片**（两个区各有 gate 与 scene，并且都在 gateway 的区服列表里显示 OPEN——切片脚本报「全部就绪」时已经满足），切片带 game-match、game-battle，Kafka 就绪，
dev 运行模式，运维令牌（同 battle-smoke，从仓库根目录运行）。

```bash
GAME_ZONES=2 tools/local/start-slice.sh
java -jar game-robot/target/game-robot-0.1.0-SNAPSHOT.jar battle-cross-zone --zone 1 --visit-zone 2
java -jar game-robot/target/game-robot-0.1.0-SNAPSHOT.jar battle-cross-zone --zone 2 --visit-zone 1    # 反过来：A 在区 2，B、C 在区 1
```

| 选项 | 环境变量 | 缺省 | 说明 |
|---|---|---|---|
| `--zone` | `GAME_ROBOT_ZONE` | `1` | A 登录的区 |
| `--visit-zone` | `GAME_ROBOT_VISIT_ZONE` | `2` | 另一个区（≥ 1）：B 与观众 C 登录的区。battle-cross-zone 与 travel 三个子命令要求它与 `--zone` 不同（相同是参数错误、退出码 2）；team / guild / reconnect 的跨区步骤也用它（见下面的「跨区步骤」） |
| `--match-admin-url` | `GAME_ROBOT_MATCH_ADMIN_URL` | `http://127.0.0.1:18113` | game-match 管理端口（评分与指标），同 battle-smoke |

步骤（括号里是结果行用的步骤名，一律小写）：

- Z0（`preflight`）：`GET /api/server-list` 里 `--zone` 与 `--visit-zone` 两个区都是 OPEN，否则失败、不跳过（原因多半是切片没有用 `GAME_ZONES=2` 起）。没有运维令牌同样在登录之前就失败（`z8-admin-token`），不白打一局。
- Z1（`z1-login`）：A、B、C 顺序登录进场；两个区 assign-gate 给的 gate 端点不同（切片上是 11000 / 11010）。
- Z2（`z2-baseline`）：抓 game-match 指标与 A、B 的评分作基数。
- Z3（`z3-queue`）：A 发 157 `{mode = 3 1V1, config = 1}`，**A 的回包到了** B 才发（A 一定是锚点）；两个回包都受理、票号是 UUID。
- Z4（`z4-announce`）：两侧大厅上 177 都在 143 之前、同一个非 0 的 battle_id；两张票的 `host:port`、签发节点与实例相同，`player_id` 各是自己；143 里 A 在 0 队、B 在 1 队。
- Z5（`z5-direct-watch`）：A、B 各自直连（握手的 battle_id 一致、补拉 140 成功），都不开自动；`--visit-zone` 的 C 发 163(该局) → 1V1 是计分局，可见性闸拒绝 → `{16018, 该战斗不存在或已结束}`。
- Z6（`z6-fight`）：A、B 开自动打到 150：两侧同一个终局（胜 / 负 / 平之一，不断言谁赢）、`total_rounds` 相同、直连回合数 ≥ 1、大厅上没有 139。
- Z7（`z7-lobby-end`）：两侧各等**大厅**上这一局的 150（scene 应用结算之后才推，证明结算回到了各自所在区的 scene），上限是直连 150 之后 25 s。
- Z8（`z8-rating`）：收到 150 后 10 s 内经 game-match 的 dev 评分接口查到 games 各 + 1；胜负且不满 30 回合时两人的增量互为相反数、绝对值 16，平局或打满 30 回合都是 0（新号都从 1500 起）。
- Z9（`z9-second-queue` / `-announce` / `-direct` / `-fight` / `-lobby-end` / `-rating` / `-battle`）：立即再排打第二局（16000 按过渡态每 1 s 重试、上限 20 s，**不得**出现 16001），重复 Z4、Z6、Z7 与评分，不带观众；
  第二局的 battle_id 与第一局不同、games 再各 + 1。它覆盖「连续对局」的三处：0 血带入下一局、ready 残留挡住再排、把上一局迟到的 150 当成本局的。
- 公开局的跨区观战（`z5-public-watch`，第二局之后）：A 排 PVE_SOLO 并直连；`--visit-zone` 的 C 发 163(该局) → 成功 → 177 `{role = 2}` 经那个区的 gate 到达 → 直连 → 161 `{observer_count = 1}`；A 开自动打完，C 收到 ≥ 1 条 158，然后 166 `{FINISHED, 同一个终局}` 后 FIN。结果行的 `c_spectate_turns` 取这一局。
- Z10（`z10-metrics`）：game-match 指标本轮的增量——`game_match_gather_zone_mix_total{mix="cross"}`（对 `mode` 求和）≥ 2、`game_match_watch_battle_total{outcome="ok"}` ≥ 1。
- Z11（`z11-leave`）：三人 LeaveGame。收尾（含失败路径）给 A、B 各发一条 148(`""`)，免得把排队票留在全服共享的队列里凑走下一遍的 A。

结果行：全部通过是
`CROSS_ZONE_MATCH_OK battle_id=… zone_a=… zone_b=… a_turns=… b_turns=… a_direct_turns=… b_direct_turns=… observer_zone=… c_spectate_turns=… second_battle_id=…`
（前七个字段与基线同名同序；回合帧只走直连，所以 `*_turns` 与 `*_direct_turns` 相同），否则是 `CROSS_ZONE_MATCH_FAIL step=… reason=…`。除纯核对之外各步都是「不通过即中止」。

注意：

- 1V1 的 1 号配置队列全服共享（Unity 客户端的 1V1 也排它）：切片上同时有别的客户端或 robot 在排它时，A 或 B 会被凑走，场景在 Z4 失败。它与 battle-smoke 的 1V1（config 0）分开，两个场景并行不会互相凑走对手。
- 区 2 的 scene / gate 节点号与区 1 一样是 1 号——这正是场景要验的形态：只按节点号寻址的代码会把区 2 玩家的公告、确认、结算送到区 1 的同号节点（被实例过滤丢掉），表现为等不到 177 / 大厅 150。
  失败时先看 `run/logs/game-gate-z2.log`、`game-scene-z2.log`、`game-battle.log`、`game-match.log` 的 ERROR。
- 角色的归属区：批次 5.4 起建角取会话 zone（X16），从区 2 进来的新号归属区是 2；1V1 不读归属区，本场景对「角色列表里的 zone_id」不断言（travel 与各场景的跨区步骤断言它）。
- 节奏与时限同 battle-smoke（相邻请求隔 400 ms、等开战 30 s、等终局 300 s、等观众票与 161 各 15 s）；场景的单元测试同样跑在 `FakeMatchWorld`（补了第二个区）上，不是服务端行为的证明。

**travel / travel-abandon / travel-long**（批次 5.4 跨 zone 传送 226 与重定向 124，zone-travel-spec §11.11；对应基线 `robot/travel_smoke_scenario.go`，
另加 GO-5 重连、持票者绑定 2011、他区票据被拒、连发 226 按 `id` 配对、拿到 124 不跟随与断线久等。账号 `前缀 + tv + 标签 + _a / _b`，每轮新号、首登即在 `--zone` 建角，
所以归属区一定是 `--zone`，没有上一轮的残留）。

前置：

- **`GAME_ZONES=2` 的切片**：两个区各有 gate 与 scene，并且**两个区的 gate 都在 gateway 的区服列表里显示 OPEN**（切片脚本报「全部就绪（…区 2 个）」时已经满足）。
  缺区时场景在第一步就失败（`step=preflight`，写明「需要 GAME_ZONES=2」），不跳过。
- **dev 运行模式**（GM 37 加金币当「不回档」的见证；prod 下 37 被 gate 拒、场景在 T1 失败）。game-team 在跑（T3 在队即拒）。
- 服务端要有 5.4：226 处理器、124 两条入口、GO-5、建角取会话 zone（X16）、scene-manager 的 `GAME_GATE_TOKEN_SECRET`。

```bash
GAME_ZONES=2 tools/local/start-slice.sh
java -jar game-robot/target/game-robot-0.1.0-SNAPSHOT.jar travel --zone 1 --visit-zone 2
java -jar game-robot/target/game-robot-0.1.0-SNAPSHOT.jar travel --zone 1 --visit-zone 2 --travel-scene-config 2 --dwell-ms 0   # 去程指定地图、不停留
java -jar game-robot/target/game-robot-0.1.0-SNAPSHOT.jar travel --zone 2 --visit-zone 1    # 反过来：从区 2 出发
java -jar game-robot/target/game-robot-0.1.0-SNAPSHOT.jar travel-abandon
java -jar game-robot/target/game-robot-0.1.0-SNAPSHOT.jar travel-long
```

| 选项 | 环境变量 | 缺省 | 说明 |
|---|---|---|---|
| `--zone` | `GAME_ROBOT_ZONE` | `1` | 出发区（也是新号的归属区） |
| `--visit-zone` | `GAME_ROBOT_VISIT_ZONE` | `2` | 访客区；必须与 `--zone` 不同（相同是参数错误、退出码 2） |
| `--dwell-ms` | `GAME_ROBOT_TRAVEL_DWELL_MS` | `35000` | travel：到访客区之后停留多久（0–600000，可以是 0）；缺省越过 30 s 的重连租约，停留期间不该被踢、不该再收到 124 |
| `--travel-scene-config` | `GAME_ROBOT_TRAVEL_SCENE_CONFIG` | `0` | 去程 226 指定的地图（World 表的 `scene_config_id`）；0 = 由目标区挑默认主世界。非 0 时 T5 断言落在这张图上。travel-abandon 为 0 时取 `--table-dir` 里 World 表的第二张世界地图（要分得清「落在请求的地图」与「首登落默认主世界」） |
| `--enter-scene-timeout-ms` | `GAME_ROBOT_ENTER_SCENE_TIMEOUT_MS` | `15000` | travel 三个子命令里等 79 的上限至少按一跳 60 s 算（取它与 60 s 中较大的） |

`travel` 的步骤（括号里是结果行用的步骤名）。A 是旅客，B 是同场景的旁观者兼 T8 的冒用者；tip 一律取生成的表枚举、消息号按名字解析；
同一条连接上相邻请求隔 1.1 s（避开 gate 按消息号每秒 3 条的限频）；226 的同步应答等 10 s、一跳（受理 → 124、跟随后等 79）60 s：

- T0（`preflight`）：区服列表里两个区都是 OPEN。
- T1（`t1-login`）：A、B 经 `--zone` 登录（B 与 A 不同场景就登出、等 6 s 重登，至多 3 次；还不同只跳过 T5 的 51 检查）；A 的角色列表 `zone_id == --zone`（X16）；
  登录窗口内 0 条 124；A GM +11 后读回得出发值 G0（非 0、刚变过）。
- T2（`t2-sync-reject`）：226 `{0}`、`{--zone}`、`{--visit-zone, 4000000000}` 依次回 3024、3024、3007；没有 124；金币不变。
- T3（`t3-in-team`）：A 建一人队 → 226 `{--visit-zone}` → 3026（延迟的同步应答，≤ 2 s）→ 解散；没有 124。
- T4（`t4-unknown-zone`）：226 `{U}`（U = 9000 + 运行标签散列 % 1000，没部署的区）→ 应答 `{0}`（字节恰好 `0a 00`），10 s 内 23 `{3027}` 且在应答之后；
  77 照常应答、没有 79 与自己的 21（实例没动）、B 没收到 A 的 51；没有 124。
- T5（`t5-travel`）：226 `{--visit-zone, --travel-scene-config}` → 应答 `{0}`（`0a 00`）**先于** 124；B 收到 A 的 51；124 本地可用，票据 `player_id == A`、
  `target_zone_id == zone_id == --visit-zone`、到期 ∈ (now, now + 305] 且等于 `token_deadline`、不带会话密钥；跟随（握手成功后**晚 3 s** 关旧连接）→
  严格重登（角色列表必须有 A、**绝不建角**）：新连接连的是 124 给的 gate、角色列表里 A 的 `zone_id` 仍是 `--zone`、79 晚于 124；旧连接上恰好一条 124；金币 == G0，GM +7 → G0 + 7。
- T5a（`t5a-old-connection`）：晚关的那 3 s 里在旧连接上发 77：恰好回一条带请求 id 的信封 1003（没有执行）、没有 23（会话已 REDIRECTED；2026-11-11 起，原为不回包）。
- T6（`t6-dwell`）：停留 `--dwell-ms`：没有 23 / 34 / 124，连接仍在；金币 G0 + 7。
- T7（`t7-reconnect-home`）GO-5：记下访客区的场景与坐标 → 直接关 TCP（不发 17）→ assign-gate(`--zone`) → 握手 → 48 → 26：26 无错、**26 的应答先于** 124，
  恰好一条 124（目标 `--visit-zone`、持票者 A）→ 跟随（握手成功即关旧连接）→ 回到原实例、坐标误差 < 1 m、金币 G0 + 7。
- T7b（`t7b-reconnect-visit`）：再关 TCP → assign-gate(`--visit-zone`) 直连：没有 124、原实例。随后在访客区做一次移动探针（134 + 131 到地图外，等 137；同基线 `probeMove`，只记观察）。
- T8（`t8-ticket-holder`）：拿 T7 那张票据（300 s 内）开新连接到访客区的 gate 验票（票据不是一次性的）→ 48 以 B 登录 → 26 进 B 的角色 → **2011**（持票者是 A）。
- T8b（`t8b-wrong-zone`）：同一张票据交给出发区的 gate（切片上两个区的第一台 gate 都是 1 号）→ 握手 `success = false`、`token not for this zone`、连接被服务端关闭。
- T9（`t9-double-travel`）：连发两条 226 `{--zone, 0}`（间隔 < 2 s）：**按信封 `id` 配对**，第一条 `{0}`、第二条 13000（13000 可能先到，X21）→ 一条 124 →
  跟随（**先关旧连接再握手**，真实客户端的次序）→ 回到出发区、金币 G0 + 7（不回档）。
- T10（`t10-leave-enter-visit`）：17 登出 → 等 3 s → 经 `--visit-zone` 的入口登录：没有 124（79 之后再等 3 s），落在访客区；最后 17。
  先等是因为离场是异步的（gate → login → 出发区 scene 的逻辑线程处理离场 → 写登出墓碑）：墓碑落下之前访客区的 login 读到的仍是出发区的在线记录，
  按规格走 GO-5（回 26 再推 124，不夺权、不复查位置）——那是正确行为，不是 R5 的反例。等过 3 s 仍收到 124，失败详情会写明这种可能。
- T11（`t11-summary`）留底：场景打开过的每条连接按到达时刻合成一条时间线（连接序号、消息号、包体），124 共 3 条（T5、T7、T9）、每个窗口恰好一条、窗口里的 79 都在 124 之后。

三跳用了三种关旧连接的次序（T5 晚关、T7 握手成功即关、T9 握手前就关），服务端两种次序都要支持。结果行：全部通过是
`TRAVEL_SMOKE_OK player_id=… home_zone=… visit_zone=… home_gate=… visit_gate=… back_gate=… gold_home=… gold_back=… move_ack=… ticket_binding=… reject_tip=… reject_map_tip=… hops=… reconnect_gate=…`
（`hops` 之前与基线 robot 同名同序；`move_ack` 是移动探针收没收到 137，`ticket_binding` 是三张票据的各项是否都对得上），否则是 `TRAVEL_SMOKE_FAIL step=… reason=…`。

子模式（各用自己的新号，可单独跑）：

- `travel-abandon`（R6 / R7）：A 发 226 拿到 124 后**不跟随**、直接关旧连接 → 经 `--zone` 的入口严格重登：直接进场、没有 124（别处的待落点不牵引；
  经出发区的入口直接进场就是落在出发区——出发区有不止一台 gate 时重登可能换一台，只记观察、不判 gate 端点相等）、金币 == 出发值；
  B 同样不跟随 → 经 `--visit-zone` 的入口严格重登：落在 226 请求的那张地图（待落点记的目标图）。结果行 `TRAVEL_ABANDON_OK player_a=… player_b=… home_zone=… visit_zone=… pending_scene_config=… gold_home=…`。
- `travel-long`（R4）：传送到访客区后直接关 TCP，等 31 s（越过 30 s 的重连租约）→ 经 `--zone` 的入口严格重登：直接进场、没有 124、落在出发区、金币 == 出发值。
  结果行 `TRAVEL_LONG_OK player_id=… home_zone=… visit_zone=… visit_gate=… back_gate=… waited_ms=…`。

注意：

- 重跑卫生：每轮新号，一般不用等；固定了 `--run-tag` 又死在途中时，等位置记录过期（在线 60 s / 租约 30 s / 待落点 ≤ 300 s）再跑，否则 T1 会被 GO-5 的 124 送走。
- 不为「停在交接窗口」在服务端加后门：交出窗口里的时序由 game-scene 的单元测试覆盖；故障注入（停 scene-manager、停目标 gate）只在 IT / 手工做，不在本场景里。
- mmorpg 的 Go robot `travel_smoke` 也可以对着 Java 切片跑（zone-travel-spec §11.10，不改它的代码）。
- 场景的单元测试跑在按规格手写的本机假服务端（`FakeTravelWorld`：两个区各一台假 gate）上，钉的是探针这一侧的判定（124 先于 79、恰好一条 124、2011、`token not for this zone`、连发 226 按 `id` 配对……），
  不是服务端行为的证明；服务端行为的证据是双 zone 切片上的运行。

**跨区步骤**（批次 5.4 解锁，zone-travel-spec §5.13「顺带解锁」、§11.12）：team 的 X1 / X2、guild 的第 4 步、reconnect 的跨区重连在有第二个区时执行。
跑不跑由 `--cross-zone` 定（`GAME_ROBOT_CROSS_ZONE`）：`auto`（缺省：`--visit-zone` 与 `--zone` 不同、且它在区服列表里是 OPEN 才跑，否则跳过并在报告里写明原因）、
`require`（验收用：跑不了即失败；两个区相同是参数错误）、`skip`（不跑）。另一个号经 `--visit-zone` 登录时先核对它的角色列表 `zone_id` 就是那个区（X16），不是就记一条失败、不往下断言。

```bash
GAME_ZONES=2 tools/local/start-slice.sh
java -jar game-robot/target/game-robot-0.1.0-SNAPSHOT.jar team --cross-zone require
java -jar game-robot/target/game-robot-0.1.0-SNAPSHOT.jar guild --cross-zone require
java -jar game-robot/target/game-robot-0.1.0-SNAPSHOT.jar reconnect --cross-zone require
```

- team（新号 C = `前缀 + tm + 标签 + _c`，放在 S6 之后、开战段之前）：按 `--team-cross-zone`（`GAME_ROBOT_TEAM_CROSS_ZONE`，缺省 `deny`；**须与 game-team 的
  `game.team.allow-cross-zone` 一致**）走一支——`deny`：X1 C 申请 A 的队 → 4020、A 邀请 C → 4020、A 的视图里没有 C；`allow`：X2 C 申请 → A 同意 → 三人跨区同队，
  A 换图时同区的 B 跟进、别区的 C 2 s 内没有 79（跨 zone 不跟随），随后 C 离队。结果行末尾多一个 `cross_zone=run|skip|fail`。
- guild（新号 C = `前缀 + gd + 标签 + _c`，第 3 步之后）：别区的 C 查 A 的帮（60）→ 14001、查名次 → 14007、C 那个区的榜里没有 A 的帮、申请 → 14001、同名建帮 → 14010（帮名全服唯一）。
- reconnect（顶号之后、干净登出之前）：A 断开后经 `--visit-zone` 的入口严格重登 → 26 无错、随后一条 124 送回本区（GO-5，票据钉本区、持票者 A）→ 跟随 → 回到原实例、原位置；全程恰好一条 124。
- 各段自成一体：中断（谁的请求等不到应答、跟随时握手被拒……）只记一条失败，后面的步骤照常跑——team 先确认 C 不在 A 的队伍里（在就让 C 离队，
  确认不了才中止，因为开战段与 S9 无从验证）；reconnect 中断后经本区入口重新进游戏，接着跑干净登出那一步。
- trade 的跨区步骤还没有接（auto / skip 下只写观察记录），不在 5.4 的范围里；`trade --cross-zone require` 是参数错误（退出码 2），免得「该跑的没跑」看起来是绿的。

**guild 第 11 步**（过期的 expected_guild_id，mmorpg client-request-ordering.md O14 / §6.4 批次 E2，guild-spec §3.19；对应 Go `guild_smoke_scenario.go` 第 11 步）：
第 10 步解散之后，A 另建临时帮 H、B 申请并获批；B 带第 1 步那个帮（已退出、已解散）的 id 作 `expected_guild_id` 退帮 → 14002（`GuildTip.NOT_IN_EXPECTED_GUILD`），
B 仍是 H 的普通成员、H 仍 2 人；对照：B 带 H 的 id 退帮受理、随后查自己的帮会 14002；A 解散 H。需要 game-guild 带批次 E2（不带时第 11 步回 0，失败细节里写明）。

**ordering-smoke**（客户端请求按会话保序，mmorpg client-request-ordering.md §12 批次 R，对应 Go robot `mode: ordering-smoke` 的 O1–O7；六个新号
`前缀 + od + 标签 + _q / _gl / _ga / _fa / _fr / _lg`）。前提：切片带 game-guild、game-friend、game-match；环境里没有别人在排 1V1（不要与 battle-smoke 同时跑）。

```bash
java -jar game-robot/target/game-robot-0.1.0-SNAPSHOT.jar ordering-smoke
```

每组每轮都是不等回包连发两条有依赖的请求、等回包，再查权威状态，与「后发的那条最后执行」应得的状态比较：

1. O5 帮会（5 轮）：帮主建临时帮；申请人连发 218 → 219，帮主侧 221 里没有申请人 = 按序；撤回回 14018 且仍在名单、或任一条回 14xxx 忙（并发撞锁）= 乱序，补一次撤回收尾；最后解散临时帮。
2. O6 好友（5 轮）：申请方先 234 拿 request_id；接收方连发 238 → 11，双方 12 都看不到对方 = 按序；互为好友 = 乱序，补一次删除收尾；只一方看得到 = 单边残留，立即失败。
3. O7 登录（3 轮）：先完整登录一次拿 player_id 并断开；每轮隔 2 s 新开连接，连发 48 → 26（带已知 player_id）：26 回 2007（未登录）= 乱序；26 回 2005 隔 1 s 重发（至多 4 次）；受理后等到 79。
4. O1 主机器人进场；O2 153 必须 NOT_QUEUED（残留不自动取消）；O3（20 轮）连发 157 `{1V1, config = 0}` → 148（不带票号），再发 153：仍 QUEUED = 乱序，带 157 回包里的票号补一次 148 收尾。

各组与 O3 的乱序全部跑完后汇总成一行 `ORDERING_SMOKE_FAIL step=O5-order,…,O3-order reason=…`；登录、清场、业务拒绝、信封拒绝、超时、状态对不上任何一种执行顺序立即
`ORDERING_SMOKE_FAIL step=<那一步>`；全过 `ORDERING_SMOKE_OK player_id=… rounds=20`。与 Go robot 的差异：148 的应答是 Empty，Java gate 受理即不回包，所以 O3 不等 148 的回包、
只在它回了信封时失败；O7 的 2005 按 PlayerFlow 的约定重发（2005 只在会话已登录之后回，说明 26 已在 48 之后执行）。限频：每个机器人同号任意 1.1 s 内至多 3 条、
每轮之前隔 1.1 s；帮会 / 好友申请每人每分钟 10 次，同一 `--run-tag` 一分钟内最多连跑两次。判定在 `OrderingChecks`（`OrderingChecksTest` 钉住）。

**match-activity**（批次 6.4 帮会活动开战的 dev 入口，match-spec §15.5、§7.1–§7.2；账号 `前缀 + ma + 标签 + _a / _b / _c`）。真正的调用方 game-guild 随批次 4.6 接入，
这里由 robot 经 game-match 的 dev 管理口 `POST /admin/match/dev/activity-battle`（`--match-admin-url`）调同一个实现。前提：切片带 game-match、game-battle，dev 运行模式（prod 下这个口回 403，
robot 不切运行模式，403 由 game-match 自己的测试覆盖），运维令牌。

```bash
java -jar game-robot/target/game-robot-0.1.0-SNAPSHOT.jar match-activity
```

1. 登录（`1-login`）：C **最先**进场并立即 LeaveGame 断开（它的下线要先于第 3 步在 Redis 里生效，A、B 随后的两次进场是留给它的时间余量，不是确定性保证），然后 A、B 进场并保持在线。
2. `2-invalid-argument`：名单 [A, B]、上下文的发起人 = B → `INVALID_ARGUMENT`，offender = 0、不发 battle_id。
3. `3-member-offline`：名单 [A, C] → `MEMBER_OFFLINE`，offender = C。
4. `4-start`：名单 [A, B]、上下文合法 → 受理，`battle_id ≠ 0`；A、B 在大厅收到这一局的 177 / 143（PVE：两人都在 0 队）。
5. `5-member-in-battle`：两人已直连、未开自动时再发同样的请求 → `MEMBER_IN_BATTLE`，offender = A。
6. `6-fight`：两人直连挂机打到 150。

`guild_id` / `activity_id` 用**不存在的值**：dev 口建的是正常房间，打完照常结算、照常发活动结果事件；消费方（4.6）还没有，game-battle 把这条结果重发到上限后摘除并记一条 ERROR——
这是预期内的。结果行 `MATCH_ACTIVITY_OK battle_id=… player_a=… player_b=…` / `MATCH_ACTIVITY_FAIL step=… reason=…`。

**match-5v5**（批次 6.4，可选；5V5 排队成局与蛇形分队，match-spec §15.5、§2.9；十个新账号 `前缀 + m5 + 标签 + _0 … _9`）。前提同 battle-smoke。

```bash
java -jar game-robot/target/game-robot-0.1.0-SNAPSHOT.jar match-5v5
```

1. 登录（`1-login`）。
2. 排队（`2-queue`）：十人按次序逐个发 157 `{mode = 1, config = 0}`，上一个人的受理应答回来之后才发下一个（入队次序 = 账号次序）；第十人入队后十人在大厅收到**同一个** battle_id 的 177 / 143。
3. 分队（`3-teams`）：十个新号评分都是 1500，开局时重读评分、按弹出序稳定排序后蛇形分队，按入队次序的队号是 `0,1,1,0,0,1,1,0,0,1`。
4. 打完（`4-fight`）：全员直连、开挂机，都收到 150。
5. 评分（`5-rating`）：10 s 内每人 games + 1；胜负且不满 30 回合时胜方每人 + 16、负方每人 − 16，平局或打满都是 0。

结果行 `MATCH_5V5_OK battle_id=… outcome=<枚举数值> rounds=…` / `MATCH_5V5_FAIL step=… reason=…`。5V5 / config 0 的队列全服共享，切片里同时有别人在排时弹出的十个人不全是本场景的账号，第 2 步会失败并写明。

**team 的开战段**（批次 6.4 整队开战，match-spec §15.5、team-spec §5.5；账号 `前缀 + tm + 标签 + …`）。`team` 场景在 S6（换图跟随）之后、S9（解散）之前加了三步，需要切片带 game-match、
game-battle 与 game-scene；原来「211 回 4027」的断言随之换掉：

```bash
java -jar game-robot/target/game-robot-0.1.0-SNAPSHOT.jar team
```

- `match-rejects`：非队长 B 发 211 → 4018；队长 A 发 211(2)（未配置组队人数的副本）→ 4027 且视图 IDLE；B 持 1V1 排队票时 A 发 211(1) → 4026[B] 且 IDLE，随后 B 发 148 取消并用 153 确认 NOT_QUEUED。
- `s7-team-battle`（S7）：A 发 211(1) → 回包是 STARTING 视图；B 收到 213 MATCH_STARTED（发起人 A 不收）；两人收到同一个 battle_id 的 177 / 143 → 都直连挂机打到 150 → 两人都收到 213 MATCH_ENDED。
  遇到 4025 / 4026 的过渡态在时限内重试。
- `s8-member-in-battle`（S8）：B 单人 PVE 开战、尚未出手（持有战斗锁）时 A 发 211 → 4025，`parameters[0]` = B。S8 有固有的竞态（同基线 Go robot 的做法）。

结尾写 `TEAM_SMOKE_OK team_id=… zone=… player_a=… player_b=… player_d=… battle_id=… cross_zone=…` 或 `TEAM_SMOKE_FAIL step=… reason=…`
（`cross_zone` 之前同基线 Go robot 的结果行；`cross_zone=run|skip|fail` 是批次 5.4 加的，说明跨区步骤 X1 / X2 跑没跑，见上面的「跨区步骤」）。

**craft-proxy-smoke**（找宗师代制技能书，对应 Go robot `mode: craft-proxy-smoke`，流程见 `docs/design/craft-proxy-orders.md`；两个新账号
`前缀 + cp + 标签 + _m / _b`）。需要 dev 运行模式（GM 发残页与银两），约 30 秒：

```bash
java -jar game-robot/target/game-robot-0.1.0-SNAPSHOT.jar craft-proxy-smoke
```

1. `1-login`：宗师号 M、买家号 B 登录；从服务端回的卷宗目录里挑第一本能随机拓印的常规卷宗（价钱都读目录，不写死）。
2. `2-no-stall` / `2-unknown-master`：找没开摊的 M、找不存在的玩家号 → 28030。
3. `3-master` / `4-open` / `5-list`：M 自己制书到宗师档（每本熟练度正好 +1）→ 开摊，制书费 60 → B 的列表里有他。
4. `6-online-fee-cap`：M 在线，B 最多只肯付 59 → 28039（条款取自 M 的实体）。
5. `7-master-leave` / `7-offline-fee-cap`：M 发 17、**等到回包**再断开，B 重发直到 28039：M 已不在 scene，这个答复只能来自这条请求现读到的 Redis 目录条目。
   直接断开不行（断线保留期间实体照常可写，走的是实体那一支）；20 秒内一直是 28030 = 实体没离场完，或目录里没有他的条目。
6. `8-trade` / `9-replay`：B 肯付 60 → 成交，书上署的是 M、银两正好少「制书价 + 60」；同一条请求原样重发 → `replayed`、银两不再变。
7. `10-close` / `10-closed-stall`：M 重登（角色号不变）收摊 → B 再下单 28030。中途失败也会尽量把摊位收掉，免得留在开发区的列表里。

**tournament-registration-smoke / tournament-season-smoke / tournament-bracket-smoke**（群仙问道赛，对应 Go robot 的三个同名 `mode`，玩法见 mmorpg
`docs/planning/season-team-tournament-v1.md` §9、服务端设计见 `docs/design/season-team-tournament.md`；每次都用一组新账号 `前缀 + tr / ts / tb + 标签 + _序号`，观众或队长是 0 号）：

```bash
java -jar game-robot/target/game-robot-0.1.0-SNAPSHOT.jar tournament-registration-smoke   # 约 1 分钟，单场 3 人时 4 个号
java -jar game-robot/target/game-robot-0.1.0-SNAPSHOT.jar tournament-season-smoke         # 6–12 分钟，7 个号
java -jar game-robot/target/game-robot-0.1.0-SNAPSHOT.jar tournament-bracket-smoke        # 6–12 分钟，16 个号
```

共用前提：game-gate、game-scene、game-match 都在 dev / test 运行模式（GM 升级与 GM 推进赛季只在那里放行）。后两个场景真打，还要 game-battle、Kafka
与 game-mail，game-match 里 `game.match.mail.enabled=true`（领奖把附件发成邮件，没打开时在领奖那一步失败；本机切片、compose 整栈和 chart 都已打开）；
整季场景另用观战助威的 Redis。
人数、等级、场次都读服务端规则，不写死。赛季是全服的：**同一套环境一次只跑一个赛事场景**，跑的时候别人也别动赛季；每跑一次留下一组账号和一两个打完的赛季。

- **报名**（`t1`–`t10`）：不在报名期就用 GM 推到报名期 → 1 级号建队、接受邀请都回 16079 → 队员升到参赛等级（等 scene 存盘，match 看存过盘的等级）→
  建队、入队、排首发、锁定报名 → 队长的总览里是这支已报名的战队，1 级号不在任何队里。
- **整季**（`s1`–`s14`）：推到一个全新赛季，两支队报名，观众助威 → 海选打满保底场次 → 两强决赛逐局打：第 1 局两队队长就绪、第 2 局谁都不点等局间换阵到点自动开、
  第 3 局局间提前就绪；第 1 局打完之前观众喝彩（冷却里的第二次 16058）并说一句话 → 决赛开打后不再收助威 → **赛季由 match 的定时推进自己结算** →
  冠军 / 亚军 / 助威三档领奖、预测按冠军结算 → GM 推到下一季报名期。
- **对阵树**（`b1`–`b13`）：五支队海选打一个环（每队两场）→ 8 强对阵：前三号种子轮空、八进四 4 号对 5 号、季军战预建 → 观众预测两场，只有 5 号种子就绪 →
  GM 推到结算，各轮同一批到期裁决 → 名次按种子号是 1、2、3、5、4，五档奖励各归各队，观众领助威档与竞猜纪念礼。

结果行 `TOURNAMENT_REGISTRATION_SMOKE_OK squad_id=… season=… members=… elapsed=…s`、
`TOURNAMENT_SEASON_SMOKE_OK season=… champion_squad=… qualifier_battles=… final_games=… auto_launched_games=… rewards_claimed=… next_season=… elapsed=…s`、
`TOURNAMENT_BRACKET_SMOKE_OK season=… champion_squad=… qualifier_battles=5 bracket=8 rewards_claimed=… next_season=… elapsed=…s`，失败是
`TOURNAMENT_…_SMOKE_FAIL step=… reason=…`。推进赛季时报「本季还有对局已就绪或在打」，是上一轮中途失败留下的对局：等它打完或到期限作废再跑。

**rollback**（批次 7.2b GM 回档，data-ops-spec §12.6；一个新账号 `前缀 + rb + 标签`）。经 game-data 的运维接口（`--data-url`，缺省
`http://127.0.0.1:18106`；带运维令牌、操作人与幂等键）回档。前提：dev / test 运行模式（GM 加币）、game-data 打开写开关
（`GAME_DATA_OPS_ENABLED=true`，本机切片缺省打开，并把沉降与目标时刻下限调小）、game-guild 在跑（帮会检查）、Kafka 审计链路在跑
（第 6 步的 LOGOUT 快照）、运维令牌。

检查项现为 29 条，加 `--slow` 再多 2 条（以 `RollbackScenario` 为准）：

1. 加钻石 1000 → LeaveGame → 拍手工快照 S（GM_MANUAL）：归属已释放、内容是已落盘状态。
2. 再加 500 → 下线 → 离线回档到 S（`ifOnline=reject`）：作业 SUCCEEDED、明细 RESTORED 带安全快照号；同一个幂等键重提回同一个作业；
   回档后差异接口没有资产差异。
3. 重登钻石 = 1000；在线再加 300 → `reject` 回档：作业 REJECTED `player_online`、余额不变、连接仍在；`kick` 回档：旧连接收到
   23 `{2017}`，作业 SUCCEEDED。
4. 重登钻石 = 1000；`PRE_ROLLBACK` 安全快照里是被覆盖之前的 1300；流水有 `TX_ROLLBACK_RESTORE`（1300 → 1000，关联号 = 作业号）。
5. 撤销：下线后以 kick 回档的 `preSnapshotId` 再回档一次 → 作业 SUCCEEDED 且差异接口没有资产差异；重登钻石回到 1300。
6. 按时刻选源：LeaveGame → scene 发的 LOGOUT 快照经 Kafka 落库（内容 1300）→ 再加 250、下线 → 以那份快照的内容时刻作 `targetTimeMs` 预演，
   选中的就是它。
7. 运维持有归属期间进游戏：上一步的作业出现 CLAIMED 事件之后立刻进游戏，先回受理，作业收尾释放之后才收到 79（比受理应答晚至少 1 s）；随后作业 SUCCEEDED、
   写回的就是那份 LOGOUT 快照，差异接口没有资产差异，钻石 = 1300。

8. 帮会联动：建帮、GM 加银两、下线拍快照 → 再进场捐献一次并等入账 → 回档到那份快照：作业 REJECTED `rollback_guild_divergence`、银两没动；
   请求带 `acceptDivergence=true` 再来一次：作业 SUCCEEDED、有 ACCEPTED 事件；重登银两回到捐献之前，帮会资金不退。最后解散帮会。
9. 批量回收：再发 400 钻石、下线 → 等流水落齐后试跑 `POST /admin/recalls`，选中的只有刚发的那笔 → 带试跑摘要执行：作业 SUCCEEDED、明细 RECALLED，
   重登钻石少了那 400 → 同一笔再收一次回 422 `empty_recall_plan` → 回档到收之前的安全快照：作业 REJECTED `recall_reversal`。
   要 `GAME_DATA_RECALL_INGEST_SLACK` 调小（本机切片 5 s，生产缺省 6 分钟）。
10. 整区维护前快照：`POST /admin/zone-snapshots` 作业 SUCCEEDED，本人那份 PRE_MAINTENANCE 与已落盘状态没有资产差异、备注以 `job:<作业号>` 结尾；
   以作业收尾时刻预演整区回档，列出计划人数与区服状态；区服没进维护时真跑回 409 `zone_open`。
11. （只在 `--slow` 时跑）整区回档：再加钻石 200 → 下线 → 本区置维护 → 回到第 10 步那批快照 → 重新开放 → 重登钻石不含那 200。

第 11 步会把本区置维护、踢下全部在线玩家并逐个重写存档，别和别的场景同时跑；结束（含失败、Ctrl-C）时把区服重新开放。本区已经不是开放态时第 10、11 步
直接记失败、不动它。

第 8–11 步是 2026-12-25 追加的，还没跑过。第 5–7 步与第 2 步的差异核对是
2026-10-06 追加的，当天在本机单 scene 与双 scene 切片上各跑过一遍、19 项全部通过（记录在 docs/porting/data-ops-spec.md §13.4 的
「最终验证」）。第 7 步 2026-12-24 由「第一条应答是 2005」改成现在的写法（登录服先受理、替客户端等归属），改后还没跑过。
