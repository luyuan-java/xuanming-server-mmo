# 发布与部署手册（game-ops）

从「发一个版本」到「装上集群、开区、升级、回滚」的操作步骤，加上观测和审计日志回灌。集群本身、TiDB / Redis / Kafka、数据库控制账号、词库怎么准备见
[kubernetes.md](kubernetes.md)；为什么这样设计见 [ops-release-spec.md](../porting/ops-release-spec.md)。

> **现状（2026-12-25）**：命令、流水线与清单都写完了，还没有编译、没有跑过单测，也没有在任何集群上执行过。
> `.github/workflows/k8s.yml` 的 cluster 任务会在一次性的 kind 集群里把开区、逐台替换、关区真跑一遍；正式环境第一次用之前，先让它和一次 Release 运行变绿。

## 1. 准备

- 部署用的机器：JDK 21、git、kubectl、Helm 3.12 以上的 3.x（关区要用 `helm uninstall --cascade`；Helm 4 没有试过）。发版在 GitHub Actions 里做，这台机器不需要 Docker。
- 用 PowerShell 的话要 7.3 以上：Windows 自带的 5.1 传参时会吃掉引号，重定向出来的文件是 UTF-16。
- kubeconfig 里的身份要能在应用的 namespace 里装 chart、读写 Secret、建 Job、删 Pod、port-forward。game-data 的管理端口不用暴露到集群外，命令自己开隧道。
- 建一个**仓库外**的目录放环境文件，下文写作 `../game-prod/`：
  - `prod.yaml`：从 `deploy/helm/values/prod.example.yaml` 复制，换成真值；
  - `digests-v1.0.0.json`：发版产出的镜像清单（第 2 节）；
  - `secrets.env`：只在注入秘密时要，用完就移走（第 3 节）。
- 检出停在要部署的那个提交：`git checkout v1.0.0`。chart、区文件和各服务的 `application.yaml` 都从检出里取，与镜像清单不是同一个提交会被拒绝。

在仓库根目录打包，再定义几个简写。后面所有命令在两种 shell 里写法相同。

bash：

```bash
./mvnw -DskipTests -pl game-ops -am package
game-ops() { java -jar game-ops/target/game-ops-0.1.0-SNAPSHOT.jar "$@"; }
on="--context prod --namespace game-java"
me="--operator your.name"
chart="--values ../game-prod/prod.yaml --images ../game-prod/digests-v1.0.0.json"
```

PowerShell：

```powershell
.\mvnw.cmd -DskipTests -pl game-ops -am package
function game-ops { java -jar game-ops/target/game-ops-0.1.0-SNAPSHOT.jar @args }
$on = '--context', 'prod', '--namespace', 'game-java'
$me = '--operator', 'your.name'
$chart = '--values', '../game-prod/prod.yaml', '--images', '../game-prod/digests-v1.0.0.json'
```

- `--context` 与 `--namespace` 必填，命令不会用 kubectl 当前选中的集群。`game-java` 是 K8s 的 namespace，与 values 里的 `gameNamespace`（库名、Redis 键、Kafka 主题的前缀）是两回事。
- `--operator` 写进审计日志，只能用字母、数字和 `. _ @ -`。
- 每个写操作执行前先打印出来。加 `--dry-run` 只打印不执行；秘密的内容任何时候都不打印。
- 不带参数运行 `game-ops` 会列出全部命令与参数。

## 2. 发一个版本

1. 改 `CHANGELOG.md`：`## [Unreleased]` 改成 `## [1.0.0] - 2027-01-10`，上方再开一个空的 `## [Unreleased]`。推到 main，等 CI 与 Integration 变绿。
2. GitHub 上手动运行 **Release**，version 填 `v1.0.0`。它检查版本号与兼容性，把 CI 和 Integration 完整跑一遍，出 20 个镜像，用这批镜像跑整栈冒烟，最后打成制品 `java-release-v1.0.0`（留 30 天）。这一步不推镜像、不打 tag。
3. 手动运行 **Release push**，填 version 和上一步的运行编号。它核对制品后推到 `ghcr.io/<仓库属主>/<模块>:v1.0.0-<提交前 12 位>`，产出 `java-digests-v1.0.0`（留 90 天）。
   中断了直接重跑：推过且内容一致的跳过，同一个标签内容不同就拒绝。
4. 下载 `digests-v1.0.0.json`，存到长期保管的地方。以后部署、改配置、换秘密都要用它。
5. 负责人打 tag，命令写在 Release 的运行摘要里。流水线和 AI 都不打 tag。

同一个版本号只发一次。发出去才发现有错，就发下一个修订号。

GHCR 的包缺省是私有的：在应用的 namespace 里建一个拉取凭据，把名字写进 `prod.yaml` 的 `imagePullSecrets`，例如 `imagePullSecrets: [ghcr]`。

## 3. 第一次部署

前提：集群、TiDB、Redis、Kafka、数据库控制账号都已按 [kubernetes.md](kubernetes.md) 准备好，敏感词的词文件也在手边。

**1. 写 `secrets.env`。** 只写别人给的和你自己定的，其余由命令生成：

```
# KEY=值；多行的值（PEM 证书）用双引号括起来
GAME_REDIS_PASSWORD=
MMORPG_SQL_SCHEMA_PASSWORD=
MMORPG_SQL_OPERATOR_PASSWORD=
MMORPG_SQL_GRANTER_PASSWORD=
NPPA_SECRET_KEY=
```

登录渠道与支付渠道的密钥，开了哪个就补哪个。完整清单在 `game-common/src/main/java/com/game/common/startup/ServiceSecret.java`，`ISSUED` 类都是平台发的。
服务之间的共享密钥、gate 会话身份的密钥对、每个写库槽位的口令不用写。

用不着的键整行删掉，不要留空：空值表示从集群里撤掉它（见第 8 节），必须有的键留空会报错。

除了 `game-ops` 自己要用的 `GAME_ADMIN_TOKEN`，其余管理入口缺省关着（GM 签名停机、收件箱运维、gateway 管理接口、通行证回调等）：命令不替你生成它们的口令，跑完会把没配的列在 `not set (optional)` 里。要开哪个，就在这里给它一个值（`openssl rand -base64 48`；通行证回调要与通行证后台里填的一致）。

**2. 注入秘密。** 缺哪个键命令会点名，有一个不合格就一个都不写；重跑不会换掉已有的值。

```
game-ops deploy secrets $on $chart --env-file ../game-prod/secrets.env
```

写完把 `secrets.env` 移进密码库，别留在磁盘上。支付与登录渠道的密钥丢了要找平台重发。

**3. 检查。** 只读：每个服务按它在集群里的真实配置过一遍生产自检，再核对服务之间的一致性。有 `FAIL` 就先改，`WARN` 逐条看过。

```
game-ops deploy preflight $on $chart
```

**4. 装全局服务。** 先跑数据库迁移，再起 18 个全局服务，全部就绪才算完。
第一次装时还没有敏感词库，content-guard 一直不就绪，命令会停在那里等：等待期间另开一个终端把词库发上去，见 [kubernetes.md](kubernetes.md) 第 6 节。

```
game-ops deploy platform-up $on $chart
```

**5. 开第一个区。** 装好 gate 与 scene、都进了节点目录之后才放人。

```
game-ops deploy zone-open $on $chart $me --zone 1 --name 一区 --capacity 5000
```

**6. 看状态。**

```
game-ops deploy status $on $me
```

## 4. 升级

在新版本的检出上重新打包 `game-ops`，把 `chart` 换成新的镜像清单，然后：

```
game-ops deploy secrets $on $chart
game-ops deploy platform-up $on $chart
```

再逐个区执行（先挑人少的区）：

```
game-ops deploy zone-apply $on $chart $me --zone 1
game-ops deploy gate-roll $on $me --zone 1
game-ops deploy scene-roll $on $me --zone 1
```

- `secrets` 用来补上新版本新增的键，没有新增时什么都不改；新增的键要由平台发放时，它会点名，用 `--env-file` 补。
- `zone-apply` 只改配置，不重启 gate 与 scene；真正换程序的是后两条，做法见第 6 节。
- **先 gate 后 scene**：scene 会给 gate 下指令，旧 gate 遇到不认识的指令会断开玩家。哪个版本要换顺序，`CHANGELOG.md` 会写明。
- battle 在 `platform-up` 里逐台换，每台停止接新对局、等手上的打完，至多 6 分钟。副本多时把 `--timeout-minutes`（缺省 30）调到「副本数 × 6」以上。
- 只改了配置（`prod.yaml` 或区文件）也走同样的步骤，镜像清单不变。
- 想先拿一个区试一天再换其余的：见 [kubernetes.md](kubernetes.md) 第 4 节「先拿一个区试新版本」，监控会拿它和其他区比。

## 5. 开区与关区

**加一个区**：照 `deploy/helm/zones/zone-1.yaml` 写一份 `zone-<区号>.yaml`，字段说明见 [kubernetes.md](kubernetes.md)。放进检出就能用，另外要提交到 main，否则下一个版本里没有它。

```
game-ops deploy secrets $on $chart
game-ops deploy zone-open $on $chart $me --zone 2 --name 二区 --capacity 5000
```

**预告开区**：加 `--open-at`（UTC）。区列表显示「即将开放」，到点**不会自己开**，那时去掉 `--open-at` 再跑一次。

```
game-ops deploy zone-open $on $chart $me --zone 2 --name 二区 --open-at 2027-01-10T04:00:00Z
```

每台 gate 走各自的负载均衡和域名时，第一次开区也先这样装好、不放人，域名都解析到了再开，见 [kubernetes.md](kubernetes.md) 第 5 节。

**关区**：先用登录公告（game-data 的 `POST /admin/announcements`）告诉玩家时间，再执行：

```
game-ops deploy zone-close $on $me --zone 2 --message 维护到中午十二点
```

它依次把区置为维护、停 gate（此时玩家断线）、等 scene 上的人存完盘、停 scene、收回写库账号、卸载，最后确认节点目录里没有这个区的 scene。
玩家数据和区目录都留着，`zone-open` 就能重新开。长期不开的区加 `--closed`，区列表显示「已关闭」。

中途停下就重跑同一条命令。报「did not retire every writer slot」时区已经停了、只是没卸载，等一两分钟重跑；一直不过，按提示看那个 Job 的日志。

## 6. 逐台替换 gate 与 scene

```
game-ops deploy gate-roll $on $me --zone 1
game-ops deploy scene-roll $on $me --zone 1
```

从序号最大的旧 Pod 开始，一次一台：打上「不再进人」的标记，等上面的玩家挪走（scene 把人疏散到别的 scene，gate 让客户端改连别的 gate），
删掉 Pod，等旧进程离开节点目录、新的接上，再换下一台。每台最多等 30 分钟。已经是新版本的不动，所以全换完再跑一次什么都不做。

| 情况 | 怎么办 |
|---|---|
| 命令中断、断网、关了窗口 | 重跑同一条命令，从断的地方接着做 |
| 只想重启一台 | 加 `--ordinal <序号>`，已经是新版本也会重启 |
| 30 分钟还有人没走 | 什么都没删。重跑接着等；不换了就执行 `game-ops deploy clear-mark $on $me --zone 1 --role gate --node <节点号>`，让它重新进人 |
| 提示「is the last … that takes players」 | 先在区文件里加副本再 `zone-apply`；实在不行加 `--force-last`，上面的人会直接断线 |
| 新 Pod 5 分钟没起来 | 剩下的不会再动。用 `kubectl describe pod` 看原因，修好后重跑 |
| 缩容 | 改区文件里的 `replicas` 再 `zone-apply`，它先把多出来的几台排空再缩 |

标记一小时后自动失效，忘了清也不会让一台机器一直不进人。

## 7. 回滚

只换回旧程序。**库结构只增不减，秘密不跟着回去，玩家数据不动**。旧程序认得新的表；存档字段只许追加（发版时检查），旧程序会原样保留它不认识的新字段。

先查要退回的修订号：

```
helm history game-zone-1 --namespace game-java --kube-context prod
helm history game-platform --namespace game-java --kube-context prod
```

先退各个区，再退全局服务；区里的顺序与升级相反，**先 scene 后 gate**：

```
game-ops deploy rollback $on $me --zone 1 --revision 3
game-ops deploy scene-roll $on $me --zone 1
game-ops deploy gate-roll $on $me --zone 1
game-ops deploy rollback $on $me --revision 7
```

回滚后 `prod.yaml` 与镜像清单还是新版本的：下次改配置之前，先把检出和镜像清单换回正在跑的那个版本，不然 `platform-up` 又会装上新的。

玩家数据要退回某个时刻是另一回事，用后台的快照回档，不走这里。

## 8. 换秘密

| 换什么 | 停服吗 | 步骤 |
|---|---|---|
| gate 会话身份密钥 | 不停 | 见下 |
| 平台发的密钥（微信、支付渠道等） | 不停 | 新值写进 `secrets.env`，`deploy secrets --env-file`，再 `platform-up` |
| `GAME_ADMIN_TOKEN` | 不停 | 同上，再对每个区 `zone-apply` 与 `scene-roll`；还没换到的进程不认新令牌，这期间运维接口会报 401 |
| 其他服务之间的共享密钥 | **停** | 没有新旧并存期：每个区 `zone-close` → 新值写进 `secrets.env`（`openssl rand -base64 48`）→ `deploy secrets --env-file` → `platform-up` → 每个区 `zone-open` |
| Redis 口令 | 不停 | 在 Redis 上给账号加第二个口令（`ACL SETUSER <账号> ><新口令>`）→ 注入新值 → `platform-up` 与每个区的 `zone-apply`、`gate-roll`、`scene-roll` → 删掉旧口令 |
| 开或关一个可选的入口（管理接口、不再用的渠道） | 不停 | 开：在 `secrets.env` 里给它一个值。关：写成空值（`KEY=`），集群里那份会被删掉；只把这一行删去不算，没写的键一律保留。然后 `deploy secrets --env-file`，再 `platform-up`。`GAME_GM_ADMIN_SECRET` 在 gate 与 scene 上，还要每个区 `zone-apply`、`gate-roll`、`scene-roll` |
| 写库槽位的口令 | **停** | 每个区 `zone-close` → 删掉 `<工作负载>-sql-slots` 这个 Secret → `deploy secrets` 重新生成 → `platform-up` → 每个区 `zone-open`。口令一改，旧进程的连接池就连不上了，所以不能带着玩家换 |
| 数据库控制账号 | 不停 | 先在 TiDB 上改口令，再 `deploy secrets --env-file`。只有迁移和定时收尾任务用它们，下一次启动就是新值；中间那几分钟收尾任务会失败一两次，不影响玩家 |

换完用 `deploy status` 看：还写着 `secrets changed since the last deploy` 的工作负载没有用上新值。

gate 会话身份分三步，每一步之间要把受影响的进程滚完；顺序错了会被拒绝，每一步都能重跑：

1. `game-ops deploy secrets $on $chart --rotate-gate-identity add`：两把公钥同时认。然后 `platform-up`，每个区 `zone-apply` 与 `gate-roll`。
2. `game-ops deploy secrets $on $chart --rotate-gate-identity switch`：gate 改用新私钥。然后每个区 `zone-apply` 与 `gate-roll`。
3. `game-ops deploy secrets $on $chart --rotate-gate-identity finish`：去掉旧公钥，下一次 `platform-up` 生效。

## 9. 退不回去的操作

- `gameNamespace`：库名、Redis 键、Kafka 主题都带着它，有了玩家数据就不能改。
- `writerSlots`：只能加大。
- 数据库迁移：只往前。
- 发过的版本号：不能用同一个号换内容。

`game-ops` 没有删除玩家数据的命令。

## 10. 观测

日志、链路、指标抓取和看板都在 `deploy/observability/`，告警规则在 `deploy/k8s/`。命名空间固定叫 `observability`。

**1. 装 kube-prometheus-stack。** Helm release 必须就叫 `kube-prometheus-stack`：它只认带这个名字标签的规则和抓取配置，名字不对时一条告警都不会加载。
先写一份 `../game-prod/monitoring.yaml`；不写 `storageSpec` 的话指标存在临时盘上，Pod 一重建就没了。

```yaml
prometheus:
  prometheusSpec:
    retention: 15d
    storageSpec:
      volumeClaimTemplate:
        spec: {accessModes: [ReadWriteOnce], resources: {requests: {storage: 100Gi}}}
grafana:
  admin: {existingSecret: grafana-admin}   # 自己建，键是 admin-user 与 admin-password
```

```
kubectl --context prod create namespace observability
helm repo add prometheus-community https://prometheus-community.github.io/helm-charts
helm upgrade --install kube-prometheus-stack prometheus-community/kube-prometheus-stack --kube-context prod --namespace observability --values ../game-prod/monitoring.yaml --wait
```

告警发到哪里（Alertmanager 的接收人）仓库里没有配，按自己的渠道写在同一份 `monitoring.yaml` 的 `alertmanager.config` 里。

**2. 建对象存储的 Secret。** Loki 与 Tempo 各要一个桶。在 `../game-prod/s3.env` 里写 `S3_ENDPOINT`、`S3_REGION`、`S3_INSECURE`（`true` 或 `false`）、`S3_ACCESS_KEY_ID`、
`S3_SECRET_ACCESS_KEY`、`LOKI_S3_BUCKET`、`TEMPO_S3_BUCKET`，再执行：

```
kubectl --context prod --namespace observability create secret generic observability-s3 --from-env-file=../game-prod/s3.env
```

以后换了里面的值，要重启才生效：`kubectl --context prod --namespace observability rollout restart statefulset/loki statefulset/tempo`。

**3. 装采集、看板与告警。** 以后改了配置也是重跑这两条；`deploy/k8s/` 里只有告警规则。

```
kubectl --context prod apply -k deploy/observability
kubectl --context prod --namespace observability apply -f deploy/k8s
```

**4. 让游戏服务把链路发过来。** `prod.yaml` 里保留样例的 `monitoringNamespace: observability` 和 `OTEL_EXPORTER_OTLP_ENDPOINT` 两项，前者还放行 Prometheus 来抓指标。

用的时候：

- Grafana 里从「游戏 · 总览」看起，`$namespace` 选应用的 namespace。日志在「游戏 · 日志」，点 `trace_id` 能跳到那条链路。
- 日志一行一个 JSON，一般日志留 7 天，审计日志留 30 天。要在 Pod 里直接看文本，把那个服务的环境变量 `GAME_LOG_FORMAT` 置空。
- `GameLogsDropped` / `GameLogsNotDelivered` 响了，说明日志没进 Loki，这时别拿「日志里没有」当证据。第一次安装时 Loki 还没起来，`GameLogsDropped` 可能响一次。
- 消费组的积压、停滞与保留期缺口（`KafkaConsumerGroup*`、`DataAudit*`）由各服务自己的探针报，不用装 kafka-exporter。

## 11. 审计兜底日志回灌

scene 发不出去的审计流水会完整写进日志 `game.audit.fallback`。告警 `AuditOutboxBadRowOrSceneDrop` 带着 `player_buffer_cap`、`entry_too_large`、`no_single_player` 或 `no_id`
时就要把它们补回数据库。审计日志在 Loki 里留 30 天，过期就补不了。

**1. 从 Loki 导出**（工具是 [logcli](https://grafana.com/docs/loki/latest/query/logcli/)）。时间写成 UTC，两头各多取几分钟，多取没有坏处：

```
kubectl --context prod --namespace observability port-forward svc/loki 3100:3100
```

```
logcli query --addr=http://127.0.0.1:3100 --output=raw --quiet --limit=0 --from=2027-01-10T04:00:00Z --to=2027-01-10T05:00:00Z '{namespace="game-java", stream_class="audit"} |= "game.audit.fallback"' > ../game-prod/audit.log
```

**2. 先试解析，再写入：**

```
game-ops deploy audit-replay $on $me --file ../game-prod/audit.log --dry-run
game-ops deploy audit-replay $on $me --file ../game-prod/audit.log
```

- 重跑、时间段重叠都安全：写过的行会认出来，计入 `already_replayed` 或 `duplicate`。
- 解析不了的行会列出行号与原因，计入 `malformed`，退出码是 1；其余的行照常写入。
- 快照行计入 `snapshots_skipped`，本来就不写：玩家下次存盘时会有更新的一份。
- 报没有号段（id lease）时没有写坏东西，过一会儿重跑。

**没有集群、日志在本机文件里时**，直接调 game-data 的运维接口。请求头写进文件，令牌不会留在命令历史里：

```
curl -H @headers.txt -H "Content-Type: text/plain" --data-binary @audit.log http://127.0.0.1:18106/admin/audit/replay
```

`headers.txt` 两行：`X-Game-Admin-Token: <令牌>` 与 `X-Game-Operator: <你的名字>`。一次最多 16 MB；先加 `?dry_run=true` 试解析。文本格式的日志按「整份内容 + 行号」去重，
所以只交已经轮转、不再增长的文件，重跑时交同一份。

## 12. 退出码

| 退出码 | 意思 | 接下来 |
|---|---|---|
| 0 | 做完了 | 看输出里的 `next:`，有就照做 |
| 1 | 做到一半停下，或条件不满足 | 最后一行写了停在哪、要不要先处理什么；处理完**重跑同一条命令** |
| 2 | 参数或环境不对，还没开始做；带一大段堆栈的是工具自己的缺陷 | 按提示改参数；有堆栈就连同命令一起交给开发 |

别的程序返回的错误（helm、kubectl）会原样带在最后一行里。
