# 集群准备与日常运维

装 Java 版服务端之前要备好什么，以及装好之后怎么扩缩、维护节点、查问题。发版、部署、开关区、升级、回滚、换秘密的命令在
[发布与部署手册](release-and-deploy.md)；为什么这样设计见 [ops-release-spec.md](../porting/ops-release-spec.md) §5 与 §7。

> **现状（2026-12-25）**：清单、守卫脚本和 CI 工作流都写完了，但还没有用真的 Helm 渲染过，也没有在任何集群上装过，相关的 Java 代码没有编译。
> 正式环境第一次用之前，先让 `.github/workflows/k8s.yml` 的两个任务变绿（第 10 节）。

## 1. 要做的事在哪

| 要做什么 | 命令在哪 | 动手之前 |
|---|---|---|
| 第一次装 | 发布手册 §3 | 先做完本页第 2–6 节 |
| 升级、改配置 | 发布手册 §4 | 先全局服务，再逐个区；区里先 gate 后 scene |
| 开区 | 发布手册 §5 | 写好区文件（第 4 节）；用负载均衡的，先让域名通（第 5 节） |
| 关区 | 发布手册 §5 | 提前发登录公告；重新开区后负载均衡地址会变 |
| 扩容、缩容 | 本页第 7 节 | gate、scene、battle 只能人工扩缩 |
| 只换一台 gate 或 scene | 发布手册 §6，加 `--ordinal` | 这个区至少还有另一台在接人 |
| 只换一台别的服务 | 本页第 8 节 | 副本数至少 2 |
| 维护节点 | 本页第 8 节 | 先把那台节点上的 gate 换走 |
| 回滚 | 发布手册 §7 | 与升级相反：先各个区、后全局服务；区里先 scene 后 gate |
| 整个数据库退回某一刻 | [数据库整体恢复手册](database-restore-runbook.md) | 全部停服 |

命令里的 `$on`、`$me`、`$chart` 在发布手册 §1 定义；`$on` 也能给 kubectl 用。

## 2. 集群

| 项 | 要求 |
|---|---|
| K8s 版本 | 1.31 以上：迁移任务用到 Job 的 `podFailurePolicy`，从这一版起稳定（[来源](https://kubernetes.io/blog/2024/08/19/kubernetes-1-31-pod-failure-policy-for-jobs-goes-ga/)）。CI 用 kind 自带的节点镜像 |
| 网络插件 | 要真的执行 NetworkPolicy。不执行的插件照样收下策略，但内部端口对全集群敞开 |
| 节点间加密 | 打开 Cilium 或 Calico 的 WireGuard：内部 RPC 是明文，只有签名 |
| metrics-server | 自动扩缩靠它读 CPU |
| 节点 | 至少三台，分在不同可用区；同一个服务的副本会尽量摊开 |
| 时钟 | 节点要对时。与 API server 差 30 秒以上，进程拒绝启动（应急：环境变量 `MMORPG_CLOCK_CHECK_MODE=warn`） |
| 打开文件数 | 容器运行时给的硬上限至少 9096（gate 要这么多），不够拒绝启动（应急：`NODE_OPEN_FILE_LIMIT_MODE=warn`） |
| Ingress 控制器 | gateway 与 payment 用；玩家的长连接不经过它 |

**容量**（request 合计，按 `prod.example.yaml`，不含监控与 TiDB / Redis / Kafka）：全局服务 19.5 核、28.5 GiB，全部扩到上限是 47.5 核、71 GiB；每个区 4 核、6 GiB。

建应用的 namespace：

```
kubectl --context prod create namespace game-java
kubectl --context prod label namespace game-java pod-security.kubernetes.io/enforce=restricted
```

- 一个环境一个 namespace。同一个 namespace 里不能放两套：两边的 Pod 会互通，告警和日志也分不开。
- 部署用的身份绑上 K8s 内置的 `admin` 角色就够，只在这个 namespace 里：

  ```
  kubectl --context prod --namespace game-java create rolebinding game-deployer --clusterrole admin --user <部署身份>
  ```

- Ingress 要用的 TLS 证书、拉私有镜像的凭据，都建成这个 namespace 里的 Secret，名字写进环境文件（`ingress.tlsSecret`、`imagePullSecrets`）。

装完全局服务之后核一遍加密和网络策略（会在 `default` 里起一个用完就删的 Pod）：

```
pwsh tools/k8s-netpol-wg-check.ps1 -Context prod -Namespace game-java -ProbeLive
```

## 3. TiDB、Redis、Kafka

三样都由外部提供。`deploy/helm/game-infra` 只给开发和 CI：单副本、没有备份。

| | 要求 | 还不支持 |
|---|---|---|
| TiDB | 8.5（CI 用 8.5.8）；至少三台 TiKV，跨故障域；开时间点恢复；单行上限调到 32 MiB（见 3.1） | 私有 CA 签的证书：只能用 `sslMode: REQUIRED`，只加密、不验对方是谁 |
| Redis | 一个高可用地址，设口令，开 AOF，淘汰策略 `noeviction`，`maxclients` 40000 | Cluster；用户名（只用 `default` 账号）；私有 CA |
| Kafka | 至少三个 broker，跨故障域；关掉自动建主题，主题由服务启动时自己建 | SASL 与 TLS，所以要放在可信网络里 |

Redis 里有租约、防护代次和锁：数据丢了或被淘汰，会发出重复的号。生产不要与别的环境共用 Redis 或 Kafka，它们之间没有权限隔离。

### 3.1 库、控制账号与参数

每套 TiDB 由管理员做一次。下面以 `gameNamespace: game` 为例，别的名字照着换；设了 `sqlAccountPrefix` 的，账号名用它开头。
口令是 32–128 位的字母、数字、`-`、`_`，例如 `openssl rand -hex 24`。

```sql
CREATE DATABASE game CHARACTER SET utf8mb4 COLLATE utf8mb4_bin;

CREATE USER 'game_sc'@'%'     IDENTIFIED BY '<建表账号的口令>';
CREATE USER 'game_op'@'%'     IDENTIFIED BY '<登记账号的口令>';
CREATE USER 'game_gr'@'%'     IDENTIFIED BY '<授权账号的口令>';
CREATE USER 'game_maint'@'%'  IDENTIFIED BY '<维护账号的口令>';
CREATE USER 'game_repair'@'%' IDENTIFIED BY '<修复账号的口令>' ACCOUNT LOCK;

GRANT ALL PRIVILEGES ON game.* TO 'game_sc'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON game.* TO 'game_gr'@'%' WITH GRANT OPTION;
GRANT SELECT ON mysql.tables_priv TO 'game_gr'@'%';
GRANT CREATE USER ON *.* TO 'game_gr'@'%';

SET GLOBAL tidb_txn_mode = 'pessimistic';
SET GLOBAL tidb_txn_entry_size_limit = 33554432;
SET GLOBAL tidb_enable_check_constraint = ON;
```

- 库必须是空的。表，`game_op`、`game_maint`、`game_repair` 的权限，各服务自己的账号，都由部署时的库步骤建。
- `tidb_enable_check_constraint` 要在建表之前打开，以后不要关：TiDB 缺省不执行 `CHECK`，闸门槽号、商城金额平衡这些约束会被悄悄忽略。
  集群第一次初始化时 `new_collations_enabled_on_first_bootstrap` 保持缺省的 `true`，之后改不了。库步骤和每个服务的迁移都会先查这两项，不对就一张表都不建。
- 前三个口令写进 `secrets.env`（发布手册 §3）。后两个不进集群，收进密码库：`game_maint` 停服合服时才用；`game_repair` 给人工修复工具用，
  平时锁着，要用时再解锁（9.1 节）。
- TiKV 的配置里还要写 `raftstore.raft-entry-max-size = "32MB"`。玩家存档一行最大 16 MiB，而缺省 TiDB 只收 6 MiB、TiKV 只收 8 MiB（[来源](https://docs.pingcap.com/tidb/stable/tidb-configuration-file/)），
  不调的话存档长大以后每次写都失败。TiDB 那一项库步骤会查，不够就停下；TiKV 那一项要自己看：

  ```sql
  SHOW CONFIG WHERE type = 'tikv' AND name = 'raftstore.raft-entry-max-size';
  ```

### 3.2 环境文件里的两个摘要

**`physicalAuthoritySha256`**：这套 TiDB 的身份。`openssl rand -hex 32` 随机生成一次，以后不变。换了一套 TiDB（包括从备份恢复出来的）就换一个新值；改了它，全部写库的 Pod 都会换一遍。

**`lockQualificationSha256`**：锁行为鉴定报告的 SHA-256。每套 TiDB 做一次，升级 TiDB 大版本后重做。要证明的是「只有读权限的账号也锁得住一行」，写库的围栏靠它：

1. 管理员建一张表、放一行，再建一个只有 `SELECT` 权限的账号：

   ```sql
   CREATE TABLE test.lock_probe (id INT PRIMARY KEY, v INT);
   INSERT INTO test.lock_probe VALUES (1, 0);
   CREATE USER 'lock_reader'@'%' IDENTIFIED BY '<临时口令>';
   GRANT SELECT ON test.lock_probe TO 'lock_reader'@'%';
   ```

2. 用 `lock_reader` 开会话 A，执行 `BEGIN PESSIMISTIC; SELECT * FROM test.lock_probe WHERE id = 1 FOR UPDATE;`，先不提交。
3. 用管理员开会话 B，执行 `UPDATE test.lock_probe SET v = v + 1 WHERE id = 1;`。它必须一直等着；A 执行 `COMMIT` 之后才返回。没有等就是不合格，这套库不能用。
4. 把两个会话的全过程和 `SELECT tidb_version();` 的输出存成一个文件归档，算它的 SHA-256（`sha256sum <文件>`，要小写）。做完删掉这张表和这个账号。

## 4. 环境文件与区文件

环境文件从 `deploy/helm/values/prod.example.yaml` 复制，放在仓库外；区文件是仓库里的 `deploy/helm/zones/zone-<区号>.yaml`，一个区一份。
叠放次序是环境文件、镜像清单、区文件，后面的盖前面的；`env` 按变量逐个合并。写错键名或缺必填项，渲染当场失败；全部字段见 `deploy/helm/game-platform/values.schema.json`。

样例里的注释说明了每一项是什么。改的时候要知道这些：

| 字段 | 要知道的 |
|---|---|
| `gameNamespace` | 库名、Redis 键、Kafka 主题的前缀，有了玩家数据就不能改 |
| `writerSlots` | 每个写库的服务预备几个数据库账号，就是副本数的上限。只能加大；加大后先跑 `deploy secrets`，再 `platform-up` |
| `startupSeconds` | 一个进程最多多久要起来，超过就重启它。只要盖得住冷启动 |
| `serviceDefaults` | 对全部服务生效；`services.<服务>` 再单独盖 |
| `services.<服务>` | 能写 `replicas`、`maxReplicas`、`autoscale`、`cpu`、`memory`、`env`、`clientHost`、`clientAddresses`、`nodePortBase`、`ingress`。端口、探针、停机时间不在这里，跟着代码走 |

区文件只写这个区与别的区不同的：

```yaml
zoneId: 2                  # 与文件名里的区号相同
services:
  game-gate:
    replicas: 2
    nodePortBase: 30120    # 只有 hostIP 与 publicHost 要；占用 30120 起的几个端口，各区与 battle 不能重叠
  game-scene:
    replicas: 2
```

支付各渠道、角色交易、人民币寄售、赠礼的开关缺省全关，拿到版号、逐项验收之前不要写成 `true`。

**先拿一个区试新版本**

`platform-up` 之后，挑人最少、但不是空的那个区，在它的区文件里加上这一段，再照常 `zone-apply`、`gate-roll`、`scene-roll`：

```yaml
serviceDefaults:
  env:
    MMORPG_RELEASE_TRACK: canary    # 试验轨道，不写就是 stable；只能写在区文件里
```

- 监控会拿这个区的 gate 与其他区的同一时段比：请求失败率高出一倍多，响 `ReleaseTrackCanaryForwardErrorsHigh`；p99 耗时高出一半，响 `ReleaseTrackCanaryForwardLatencyHigh`。
- 看满 24 小时，要包含一次晚高峰和一次跨天。这两条响了，或者别的告警只在这个区响，就 `rollback --zone <区号> --revision <上一版>`。
- 没事就换其余的区。全部换完后删掉这一段，对这个区再跑一遍那三条命令。
- 至少留一个没标的区：替已经不在的 scene 补写最终存盘，只有没标的区会做。所以只有一个区时不能这样试。
- 这样试的只有 gate 与 scene，全局服务和 battle 在 `platform-up` 时已经全部换掉了，见第 11 节。

**运营后台（gm-admin）**

- 生产必须接一个 OIDC 身份提供方：照样例写四个 `GAME_GM_OIDC_*`，不写就拒绝启动。
- 它只有 JSON 接口，没有网页，也没有对外入口（不要给它建 Ingress）。先 `kubectl $on port-forward service/game-gm-admin 18128`，
  再调 `http://127.0.0.1:18128/gm/…`，请求头带 `Authorization: Bearer <身份提供方发的令牌>`。`GET /gm/ops/catalog` 列出能发哪些命令、哪条通道开着。
- 回收和回档照样例装好就能用（game-data 的 `GAME_DATA_OPS_ENABLED`）。其余缺省关着，关着的不接命令：

  | 要开什么 | 怎么开 |
  |---|---|
  | 发邮件、审核战斗剧本、代办注销与重置实名、删榜单成绩 | 环境文件里对应的开关写成 `"true"`，跑 `deploy secrets`（口令自动生成），再 `platform-up` |
  | 处置商城订单、上下架商品 | `secrets.env` 里给 `GAME_MALL_ADMIN_SECRET`（`openssl rand -base64 48`），跑 `deploy secrets --env-file`，再 `platform-up` |
  | 收件箱的处罚、作废、撤回赠礼 | 同上，键是 `GAME_INBOX_ADMIN_TOKEN` |
  | 处置在线玩家（加扣货币、发物品等七种） | 正式环境开了也没用，场景服只在开发、测试模式执行；封禁与扣款用收件箱的处罚 |
  | 处置转人工的交易合同 | 环境文件里给 trade 写 `GAME_TRADE_MANUAL_RESOLUTION_ENABLED: "true"` 与 `GAME_TRADE_MANUAL_RESOLUTION_ENVIRONMENT: prod`，跑 `deploy secrets`，再 `platform-up`。怎么处置见 [trade-contract-runbook.md](trade-contract-runbook.md) |
  | 作废滞留的对局 | 环境文件里给 match 写 `GAME_MATCH_MANUAL_RESOLUTION_ENVIRONMENT: prod`，给 gm-admin 写 `GAME_GM_MATCHOPSENABLED: "true"`，跑 `deploy secrets`，再 `platform-up`。怎么处置见 [match-stranded-formation-runbook.md](match-stranded-formation-runbook.md) |

**官方通行证（Casdoor）**

通行证是单独的一套，清单与安装步骤在 C++ 仓 `deploy/k8s/passport/README.md`。要接它：

- 环境文件给 game-login 写 `GAME_LOGIN_AUTH_PASSPORT_ISSUER`、`GAME_LOGIN_AUTH_PASSPORT_CLIENTID`、`GAME_LOGIN_AUTH_PASSPORT_ENDPOINT`、`GAME_LOGIN_AUTH_PASSPORT_ADMINCLIENTID`（填什么见那份说明第 6 步），`secrets.env` 里给 `GAME_PASSPORT_ADMIN_CLIENT_SECRET`。
- 改密、封禁要当场踢下线，再配回调：通行证那边的 `-WebhookUrl` 填 `http://game-gateway.<namespace>.svc.cluster.local:18081/internal/passport/events`，`secrets.env` 里给 `GAME_GATEWAY_PASSPORT_WEBHOOK_SECRET`，两边用同一个值，至少 32 字节。不配的话，要到下次登录或刷新令牌时才生效。
- 回调只在集群内走，不要为它给 Ingress 加路径。

写完跑 `deploy secrets --env-file`，再 `platform-up`。

## 5. 客户端入口怎么选

玩家直接连 gate 和 battle，每个副本都要有自己的地址。`clientAccess.mode` 决定地址怎么来（各模式的细节见规格 §5.5）：

| 你的环境 | 选 | 要准备 |
|---|---|---|
| 云上，每个副本给一个四层负载均衡 | `loadBalancer` | `clientHost` 写成带 `{ordinal}` 的域名。装了 external-dns 就照样例写 `clientAccess.annotations`，域名会自动指过去；没装要手工加解析 |
| 前面只有一个四层负载均衡 | `publicHost` | 它把一整段端口（`nodePortBase` 起）转给任意节点；`clientHost` 写它的地址。看不到玩家的真实 IP，后果见第 11 节 |
| 玩家能直接连到节点 | `hostIP` | 节点登记的地址玩家能到，防火墙放行 `nodePortBase` 起的端口 |
| CI、集群内的机器人 | `podIP` | 外面连不上，正式环境不能用 |

- **要上小游戏（WebSocket）**：只能选 `hostIP`，或者 `publicHost` 且 `clientHost` 直接写 IPv4，再填 `clientAccess.webSocketBaseUrl`。按路径转发到各节点的边缘代理要自己搭，仓库里没有。
- **`loadBalancer` 模式第一次开区**：负载均衡和域名要几分钟才通，直接开的话先进来的玩家连不上。先装好、不放人，域名都解析到了再开：

  ```
  game-ops deploy zone-open $on $chart $me --zone 2 --name 二区 --open-at 2027-01-10T04:00:00Z
  kubectl $on get services --selector game/zone=2
  game-ops deploy zone-open $on $chart $me --zone 2 --name 二区
  ```

- **关区会删掉这个区的负载均衡**，重新开区后地址会变。手工加解析的要跟着改。
- 这些 Service 不要删掉重建：地址会变，已经发给玩家的就失效了。

## 6. 第一次装：发布敏感词库

生产要求有词库才放行文本。词库在 Redis 里，第一次装时是空的，所以 content-guard 会一直不就绪，`platform-up` 也一直等着它（缺省最多 30 分钟）。
**等待期间**另开一个终端，把词库发上去，`platform-up` 就会自己往下走。超时了也没关系，发完重跑一次。

词文件每行一个词，由运营保管，不进 git。Windows 上用 PowerShell 跑，Git Bash 会改写 `/app/…` 这样的路径；`cp` 的本地文件用相对路径。

```
kubectl $on cp politics.txt game-content-guard-0:/tmp/politics.txt -c game-content-guard
kubectl $on cp allow.txt game-content-guard-0:/tmp/allow.txt -c game-content-guard
kubectl $on exec game-content-guard-0 -c game-content-guard -- env JDK_JAVA_OPTIONS=-Xmx160m java -cp '/app/app.jar:/app/lib/*' com.game.contentguard.tools.LexiconAdmin publish --by your.name --deny politics=/tmp/politics.txt --allow /tmp/allow.txt --dry-run
```

`--dry-run` 只检查不写；没有报错就去掉它再跑一次。类别有 `politics`、`porn`、`abuse`、`ad`、`impersonation`、`other`，一类一个 `--deny`，一条命令里全写上：每次发布都整份替换。
几秒内全部副本换上新的一版。以后加词、删词、退回旧版见 [content-guard.md](../design/content-guard.md) §3.3。

## 7. 扩容与缩容

| 服务 | 怎么扩 | 怎么缩 |
|---|---|---|
| 16 个无会话的 | 自动：CPU 超过 request 的 70% 就加，到 `maxReplicas` 为止 | 自动：连续 10 分钟用不上才缩，每 2 分钟最多一台，到 `replicas` 为止 |
| gm-admin | 固定 2 个，一般不用动 | 同左 |
| battle | 改环境文件的 `replicas`，`platform-up` | 同左。缩掉的那台不再接新对局，等手上的打完再退，至多 6 分钟 |
| gate、scene | 改区文件的 `replicas`，`zone-apply` | 同左。命令先把多出来的几台排空，玩家全部挪走之后才缩 |

有会话的三个不自动扩缩：缩一台之前要先把上面的人挪走，自动扩缩不会做这一步。

**什么时候该加**：gate 看告警 `GateConnectionsNearCapacity`，scene 看 `GameScenePlayersHigh` 与 `GameSceneTickOverBudget`，battle 看 `BattleConnectionsNearCapacity` 与 `MatchNoBattleNode`。
两条 `NearCapacity` 在连接数到上限的 80% 时响：到 90%，新登录的人会改分到别的 gate；battle 则不再接新对局，新加的一台起来后约 5 秒就能分到。全部 battle 都到线时，排队的人只能一直等。
加了 gate 只对新登录的人有用，已经在线的不会挪过去；加了 scene，频道会自己分一部分过去。

**加 gate 或 battle（`loadBalancer` 模式）分两步**，因为新的一台一起来就会被分到人，而它的负载均衡要几分钟才通：

1. 只把 `clientAddresses`（建几个地址）调到新的副本数，`zone-apply` 或 `platform-up`，等新地址解析得到；
2. 再把 `replicas` 调上去，同样的命令再跑一次。

样例里 battle 是 3 个副本、4 个地址，平时就多备一个，急用时直接做第 2 步。

**缩 battle 时**，`clientAddresses` 先留在原来的数，等那台 Pod 没了再减。一起减的话，还在打的玩家会断线，也连不回来。

**改无会话服务的上下限**：改环境文件的 `replicas`（下限）与 `maxReplicas`（上限），再 `platform-up`。上限超过 `writerSlots` 要先加大它（第 4 节）。
调用方手里的地址表按上限列，所以改上限会让调用它的服务也逐台换一遍；gate 与 scene 还要每个区跑 `zone-apply`、`gate-roll`、`scene-roll`，才会用上新加的几台。
上限一开始就留够，平时就不用动它。

三个坑：

- **不要用 `kubectl scale` 改有自动扩缩的服务**。改成 0 之后自动扩缩就停了，`platform-up` 也拉不回来；已经这样了，用 `kubectl $on scale statefulset/<服务> --replicas=2` 拉回来。
- **给正在跑的服务打开 `autoscale`** 时，副本数会先掉到 1，再由自动扩缩拉回下限。挑没人的时候做。
- **不要用 `kubectl scale` 缩 gate 和 scene**：绕过了排空。gate 上的人会直接断线，scene 只有停机时的 15 秒来疏散。

## 8. 换一台与维护节点

**换一台 gate 或 scene**：`game-ops deploy gate-roll $on $me --zone 1 --ordinal 0`，scene 用 `scene-roll`。

**换一台别的**：直接删 Pod，StatefulSet 会按同一个序号重建。battle 也这样换，它会等手上的对局打完。不要加 `--grace-period` 或 `--force`。

```
kubectl $on delete pod game-login-0
```

**维护节点**：

1. `kubectl --context prod cordon <节点>`，不再往上面放新 Pod。
2. 看上面有哪几台 gate 和 scene：`kubectl $on get pods -o wide --field-selector spec.nodeName=<节点>`，逐台 `gate-roll --ordinal`、`scene-roll --ordinal`。
3. `kubectl --context prod drain <节点> --ignore-daemonsets --delete-emptydir-data --timeout=30m`，剩下的会自己挪走；battle 要等对局打完。
4. 修完 `kubectl --context prod uncordon <节点>`。

gate 不许被驱逐（PDB 是 0），跳过第 2 步的话第 3 步会一直卡住。节点自动缩容组件同理：gate 所在的节点它缩不掉。

## 9. 查问题

先看状态，再看是哪一项不健康、为什么：

```
game-ops deploy status $on $me
kubectl $on get pods
kubectl $on exec game-match-0 -c game-match -- curl -s localhost:18113/actuator/health
```

各服务的管理端口在 `deploy/helm/game-lib/templates/_services.tpl` 的 `managementPort`。拒绝启动的进程会在日志的第一条 ERROR 里写明缺什么。

| 看到什么 | 怎么回事 | 怎么办 |
|---|---|---|
| `platform-up`、`zone-apply` 报 `pre-install` 或 `pre-upgrade` 钩子失败 | 库步骤没过，一个 Pod 都还没换 | `kubectl $on logs job/game-database --all-containers`（区的叫 `game-database-z<区号>`），按下面几行处理，修好重跑 |
| · `the database has tables but no route authority`，或第一次装到一半断过 | 只能从空库开始建 | 确认里面没有玩家数据，删库重建，再跑 |
| · `… must be a SHA-256 in lowercase hex …` | 环境文件里的两个摘要还是样例的全 0 | 第 3.2 节 |
| · `TiDB accepts rows of up to …` | 单行上限没调 | 第 3.1 节 |
| · `item(s) that need manual work` | 表结构差异不能自动改 | 日志里逐条列了，按 [db-migrations.md](../design/db-migrations.md) 手工做 |
| · 连不上库 | 口令、地址或网络不对 | 改好 `secrets.env` 后 `deploy secrets --env-file` |
| Pod 停在 `CreateContainerConfigError` | Secret 里缺键 | `kubectl $on describe pod <名字>` 看缺哪个，跑 `deploy secrets` |
| Pod 停在 `Init:Error` | 没领到写库的槽位 | `kubectl $on logs <名字> -c register-writer-slot` |
| 日志说 `this pod already used its writer grant`，退出码 78 | 写库的进程重启过。一份授权只能用一次，要换整个 Pod | 等一分钟，定时任务 `game-sql-pod-reaper` 会换掉它。没换就看它最近一次的日志；也可以自己删 Pod |
| 告警 `GameSqlCronJobFailing` | 换 Pod 或收回槽位的定时任务在失败 | `kubectl $on get jobs`，看失败那个的日志 |
| content-guard 不就绪，`reason` 是 `lexicon_not_loaded` | 没有词库 | 第 6 节 |
| gate 一起重启、玩家全部掉线 | Redis 断了 15 秒以上，节点号的租约丢了，这是有意的 | 先修 Redis。反复起不来的 Pod 重试间隔会拉长到 5 分钟，Redis 好了之后删掉它们可以立刻重试 |
| battle 在 Redis 断过之后重启 | 同上，但它会等手上的对局打完 | 不用管 |
| scene 或 battle 单台重启，存活探针失败 | 逻辑线程 30 秒没跑完一拍，被当成卡死 | 重启前的日志：`kubectl $on logs <名字> --previous`，在 Loki 里看也行 |
| `drain` 卡住 | 上面有 gate | 第 8 节第 2 步 |
| 玩家排空很慢 | 每台 gate 每秒迁 20 人，4500 人大约 4 分钟 | 正常，等 |

### 9.1 跑人工修复工具

这几个命令行工具直接连库，平时用不到：

| 要做什么 | 主类 | 复制哪个 Pod | 怎么用 |
|---|---|---|---|
| 终结卡死的帮会资产指令 | `com.game.guild.asset.fix.AssetOpFixMain` | `game-guild-0` | [guild-economy-spec.md](../porting/guild-economy-spec.md) §2.12 |
| 终结卡死的交易扣发 | `com.game.trade.commerce.TradeAssetOpFixMain` | `game-trade-0` | [trade-contract-runbook.md](trade-contract-runbook.md) §5 |
| 开通口令账号，给老账号补口令 | `com.game.login.tools.PasswordAdmin` | `game-login-0` | 类注释 |
| 退休一条旧的入场登记 | `com.game.data.tools.playerbundle.RecoverTradeAdmission` | `game-data-0` | [db-migrations.md](../design/db-migrations.md) M20 |
| 导出一个玩家的数据来排障（只读） | `com.game.data.tools.playerbundle.PlayerBundleExport` | `game-data-0` | [player-bundle-debug.md](../design/player-bundle-debug.md) |

它们用修复账号 `game_repair`，用不了服务的账号：服务的写库授权只发给登记过的 Pod，一份只能用一次。

1. 管理员解锁：`ALTER USER 'game_repair'@'%' ACCOUNT UNLOCK;`
2. 照那个服务的 Pod 复制一个出来。镜像、配置、密钥都一样，但不接流量、不做探活，也不去登记写库的槽位：

   ```
   kubectl $on debug game-guild-0 -it --copy-to=repair --container=game-guild --profile=restricted --keep-init-containers=false -- bash
   ```

   不要 `exec` 进服务自己的 Pod 里跑：两个 JVM 共用一份内存上限，会把服务挤掉。
3. 在里面给出账号，再跑工具。口令不回显，也不会留在命令历史里：

   ```bash
   export MMORPG_SQL_REPAIR_USER=game_repair MMORPG_SQL_REPAIR_PRINCIPAL='game_repair@%'
   read -rsp 'password: ' MMORPG_SQL_REPAIR_PASSWORD; export MMORPG_SQL_REPAIR_PASSWORD
   java -cp /app/app.jar com.game.guild.asset.fix.AssetOpFixMain list
   ```

   后三个工具的连接串各有自己的环境变量，照它们的用法给；库地址就是里面的 `$GAME_MYSQL_HOST:$GAME_MYSQL_PORT`。
4. 做完 `exit`，再 `kubectl $on delete pod repair`，把账号锁回去：`ALTER USER 'game_repair'@'%' ACCOUNT LOCK;`

停服维护把全库写入冻结之后，这些工具能查、不能改。`kubectl debug` 的参数见[官方说明](https://kubernetes.io/docs/reference/kubectl/generated/kubectl_debug/)；这一节还没有在真集群上走过。

## 10. 怎么检查这套清单

| 检查 | 什么时候跑、谁跑 | 查什么 |
|---|---|---|
| `python tools/k8s-chart-check.py` | 每次推送与 PR，k8s.yml 的「清单与代码一致」任务。改了 chart、端口、环境变量或停机时间，提交前自己先跑：只要 Python 和 PyYAML，几秒 | 每个可部署模块都有清单；端口、变量、秘密、停机时间、谁调谁，与代码、compose 逐项对得上 |
| `bash deploy/helm/check.sh charts` | 同一个任务。本机要有 Helm，并先打过 game-ops 的包 | 上一条，加上用真的 Helm 渲染两套环境，再让生产样例过一遍部署前检查 |
| `bash deploy/helm/check.sh cluster` | 手动：GitHub 上 Actions → K8s → Run workflow，约两小时。**每次发版之前**，以及改了 `deploy/helm`、`game-ops deploy`、停机流程之后 | 在一次性的 kind 集群里真装一遍、跑机器人、逐台换、弄崩一个进程、缩容、关区重开 |

红了怎么办：

- **守卫报错**：每条都写了哪个服务的哪一项、代码里是多少。先判断哪边是对的：代码改了端口或停机时间，就改 `deploy/helm/game-lib/templates/_services.tpl`；清单写错了就改清单。不要改守卫去迁就。
- **`charts` 任务**：失败那一步的输出在制品 `k8s-charts` 里，一步一个文件。
- **`cluster` 任务**：失败原因和没就绪的 Pod 会直接标在运行页面上；全过程在制品 `k8s-cluster` 里，先看 `objects.txt` 与 `events.txt`。
  - 停在 `rolling game-login`：逐台换的时候有登录失败，是真缺陷，不要重跑了事。
  - 有 Pod 是 `OOMKilled` 或 `Evicted`：先看 `memory.txt`，多半是那台机器内存不够。
- 修好再合并。发版前 `cluster` 任务是红的，就不发。

## 11. 已知限制

| 限制 | 影响 | 现在怎么办 |
|---|---|---|
| `publicHost` 模式看不到玩家的真实 IP | gate 与 battle 看到的是节点的内网地址，而内网来源一律不限流，所以按来源限流不起作用；也认不出同一个网络的玩家 | 优先选 `loadBalancer` 或 `hostIP`；只能用它时，在前面的负载均衡上按来源限流 |
| Redis 没有用户名，Kafka 没有 SASL 与 TLS | 同一套中间件里分不开环境 | 生产各用各的，放在可信网络里 |
| 不支持私有 CA | 证书要由公共 CA 签发 | TiDB 可以先用 `REQUIRED`；Redis 用公共 CA 的证书 |
| WebSocket 的边缘代理不在仓库里 | 小游戏上线前要自己搭 | 第 5 节 |
| 全局服务与 battle 不能只拿几个副本试新版本 | 新版本有问题，影响的是全部玩家 | 先在预发环境跑；`platform-up` 逐台换，哪台起不来就停在那台，用 `rollback` 退回 |
| 锁行为鉴定要手工做 | 每套 TiDB 一次 | 第 3.2 节 |
